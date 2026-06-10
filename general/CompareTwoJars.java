// ==Metadata==
// @name Compare two archives
// @description Compares two JAR/ZIP files: open/recent workspaces first, otherwise file picker.
// @version 1.3.0
// @author b0b0b0
// ==/Metadata==

import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.services.window.WindowManager;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.ui.config.RecentFilesConfig;
import software.coley.recaf.util.FileChooserBuilder;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@Dependent
class CompareTwoJars {
	private static final Logger logger = Logging.get("compare-archives");

	private static final int MAX_LIST = 500;

	private final WindowManager windowManager;
	private final WorkspaceManager workspaceManager;
	private final RecentFilesConfig recentFilesConfig;

	@Inject
	CompareTwoJars(WindowManager windowManager, WorkspaceManager workspaceManager,
			RecentFilesConfig recentFilesConfig) {
		this.windowManager = windowManager;
		this.workspaceManager = workspaceManager;
		this.recentFilesConfig = recentFilesConfig;
	}

	public void run() {
		Platform.runLater(new Runnable() {
			@Override
			public void run() {
				try {
					runGui();
				} catch (Throwable t) {
					logger.error("Ошибка сравнения: {}", t.getMessage(), t);
				}
			}
		});
	}

	void runGui() {
		final javafx.stage.Window owner = windowManager.getMainWindow();
		if (owner == null) {
			logger.warn("Главное окно Recaf не найдено.");
			return;
		}

		List<File> detected = detectArchiveFiles();
		File fileA = null;
		File fileB = null;
		String source = null;

		if (detected.size() == 2) {
			fileA = detected.get(0);
			fileB = detected.get(1);
			source = "авто (2 архива в Recaf / недавних)";
			logger.info("Найдено 2 архива: {} и {}", fileA.getName(), fileB.getName());
		} else if (detected.size() > 2) {
			List<File> picked = pickTwoFromList(owner, detected);
			if (picked == null) {
				return;
			}
			fileA = picked.get(0);
			fileB = picked.get(1);
			source = "выбор из списка открытых/недавних";
		} else if (detected.size() == 1) {
			fileA = detected.get(0);
			logger.info("Один архив в Recaf: {} — выберите второй", fileA.getName());
			fileB = pickArchive(owner, "Файл B (второй)", fileA.getParentFile());
			source = "A из Recaf, B вручную";
		}

		if (fileA == null) {
			fileA = pickArchive(owner, "Файл A (первый)", null);
		}
		if (fileA == null) {
			return;
		}
		if (fileB == null) {
			fileB = pickArchive(owner, "Файл B (второй)", fileA.getParentFile());
		}
		if (fileB == null) {
			return;
		}
		if (source == null) {
			source = "выбор вручную";
		}

		if (fileA.getAbsolutePath().equals(fileB.getAbsolutePath())) {
			showInfo(owner, "Один и тот же файл", "Выберите два разных архива.");
			return;
		}

		final File fa = fileA;
		final File fb = fileB;
		final String src = source;
		logger.info("Сравнение ({}): {} ↔ {}", src, fa.getName(), fb.getName());

		Thread worker = new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					final String report = buildReport(fa, fb, src);
					logReport(report);
					Platform.runLater(new Runnable() {
						@Override
						public void run() {
							showReportWindow(owner, fa, fb, report);
						}
					});
				} catch (final Exception e) {
					logger.error("Ошибка сравнения: {}", e.getMessage(), e);
					Platform.runLater(new Runnable() {
						@Override
						public void run() {
							showError(owner, e);
						}
					});
				}
			}
		}, "compare-archives-worker");
		worker.setDaemon(true);
		worker.start();
	}

	List<File> detectArchiveFiles() {
		Set<String> seen = new LinkedHashSet<String>();
		List<File> out = new ArrayList<File>();

		if (workspaceManager.hasCurrentWorkspace()) {
			Workspace ws = workspaceManager.getCurrent();
			addResourceArchive(out, seen, ws.getPrimaryResource());
			for (WorkspaceResource r : ws.getSupportingResources()) {
				addResourceArchive(out, seen, r);
			}
			for (WorkspaceResource r : ws.getAllResources(false)) {
				addResourceArchive(out, seen, r);
			}
		}

		try {
			List<RecentFilesConfig.WorkspaceModel> recent =
					recentFilesConfig.getRecentWorkspaces().getValue();
			if (recent != null) {
				for (RecentFilesConfig.WorkspaceModel wm : recent) {
					if (wm == null || !wm.canLoadWorkspace()) {
						continue;
					}
					addPathArchive(out, seen, wm.primary().path());
					if (wm.libraries() != null) {
						for (RecentFilesConfig.ResourceModel lib : wm.libraries()) {
							if (lib != null) {
								addPathArchive(out, seen, lib.path());
							}
						}
					}
				}
			}
		} catch (Throwable t) {
			logger.debug("Не удалось прочитать недавние файлы: {}", t.getMessage());
		}

		return out;
	}

	static void addResourceArchive(List<File> out, Set<String> seen, WorkspaceResource resource) {
		if (resource == null) {
			return;
		}
		try {
			if (!RecentFilesConfig.ResourceModel.isSupported(resource)) {
				return;
			}
			RecentFilesConfig.ResourceModel model = RecentFilesConfig.ResourceModel.from(resource);
			if (model != null) {
				addPathArchive(out, seen, model.path());
			}
		} catch (Throwable ignored) {
		}
	}

	static void addPathArchive(List<File> out, Set<String> seen, String path) {
		if (path == null || path.isEmpty()) {
			return;
		}
		File f = new File(path);
		if (!isArchiveFile(f)) {
			return;
		}
		String key = f.getAbsolutePath();
		if (seen.add(key)) {
			out.add(f);
		}
	}

	static boolean isArchiveFile(File f) {
		if (!f.isFile()) {
			return false;
		}
		String n = f.getName().toLowerCase();
		return n.endsWith(".jar") || n.endsWith(".zip") || n.endsWith(".war") || n.endsWith(".apk");
	}

	static List<File> pickTwoFromList(javafx.stage.Window owner, List<File> files) {
		List<String> labels = new ArrayList<String>();
		for (File f : files) {
			labels.add(f.getName() + "  —  " + f.getAbsolutePath());
		}

		ChoiceDialog<String> d1 = new ChoiceDialog<String>(labels.get(0), labels);
		d1.initOwner(owner);
		d1.setTitle("Сравнение архивов");
		d1.setHeaderText("Найдено архивов: " + files.size());
		d1.setContentText("Файл A:");
		Optional<String> r1 = d1.showAndWait();
		if (!r1.isPresent()) {
			return null;
		}

		String defaultB = labels.size() > 1 ? labels.get(1) : labels.get(0);
		ChoiceDialog<String> d2 = new ChoiceDialog<String>(defaultB, labels);
		d2.initOwner(owner);
		d2.setTitle("Сравнение архивов");
		d2.setContentText("Файл B:");
		Optional<String> r2 = d2.showAndWait();
		if (!r2.isPresent()) {
			return null;
		}

		File a = files.get(labels.indexOf(r1.get()));
		File b = files.get(labels.indexOf(r2.get()));
		List<File> pair = new ArrayList<File>();
		pair.add(a);
		pair.add(b);
		return pair;
	}

	static void showInfo(javafx.stage.Window owner, String title, String message) {
		Alert alert = new Alert(Alert.AlertType.INFORMATION, message, ButtonType.OK);
		alert.initOwner(owner);
		alert.setTitle(title);
		alert.showAndWait();
	}

	static File pickArchive(javafx.stage.Window owner, String title, File initialDir) {
		FileChooserBuilder builder = new FileChooserBuilder()
				.setTitle(title)
				.setFileExtensionFilter("Архивы", "jar", "zip", "war", "apk")
				.setFileExtensionFilter("Все файлы", "*");
		if (initialDir != null && initialDir.isDirectory()) {
			builder.setInitialDirectory(initialDir);
		}
		return builder.open(owner);
	}

	static void showReportWindow(javafx.stage.Window owner, File fileA, File fileB, String report) {
		TextArea text = new TextArea(report);
		text.setEditable(false);
		text.setWrapText(false);
		text.setStyle("-fx-font-family: 'Consolas', 'Courier New', monospace; -fx-font-size: 12px;");

		Label header = new Label(fileA.getName() + "  ↔  " + fileB.getName());
		header.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");

		Button closeBtn = new Button("Закрыть");
		Button copyBtn = new Button("Копировать всё");
		copyBtn.setOnAction(e -> {
			javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
			content.putString(report);
			javafx.scene.input.Clipboard.getSystemClipboard().setContent(content);
		});
		closeBtn.setOnAction(e -> ((Stage) closeBtn.getScene().getWindow()).close());

		BorderPane root = new BorderPane();
		VBox top = new VBox(6, header);
		top.setPadding(new Insets(10, 10, 0, 10));
		root.setTop(top);
		root.setCenter(text);
		BorderPane bottom = new BorderPane();
		BorderPane.setMargin(copyBtn, new Insets(8));
		BorderPane.setMargin(closeBtn, new Insets(8));
		bottom.setLeft(copyBtn);
		bottom.setRight(closeBtn);
		root.setBottom(bottom);
		BorderPane.setMargin(text, new Insets(8));

		Stage stage = new Stage();
		stage.initOwner(owner);
		stage.initModality(Modality.NONE);
		stage.setTitle("Сравнение архивов");
		stage.setScene(new Scene(root, 960, 680));
		stage.show();
	}

	static void showError(javafx.stage.Window owner, Exception e) {
		Stage stage = new Stage();
		stage.initOwner(owner);
		stage.setTitle("Ошибка");
		TextArea text = new TextArea(String.valueOf(e));
		text.setEditable(false);
		stage.setScene(new Scene(new BorderPane(text), 600, 200));
		stage.show();
	}

	static void logReport(String report) {
		for (String line : report.split("\n")) {
			logger.info(line);
		}
	}

	static String buildReport(File fileA, File fileB, String source) throws Exception {
		Map<String, byte[]> mapA = readZip(fileA);
		Map<String, byte[]> mapB = readZip(fileB);

		Set<String> namesA = mapA.keySet();
		Set<String> namesB = mapB.keySet();
		Set<String> onlyA = new HashSet<String>(namesA);
		onlyA.removeAll(namesB);
		Set<String> onlyB = new HashSet<String>(namesB);
		onlyB.removeAll(namesA);

		List<String> diffSameName = new ArrayList<String>();
		List<String> diffClasses = new ArrayList<String>();
		List<String> diffOther = new ArrayList<String>();

		for (String name : namesA) {
			if (!namesB.contains(name)) {
				continue;
			}
			if (!MessageDigest.isEqual(mapA.get(name), mapB.get(name))) {
				diffSameName.add(name);
				if (name.endsWith(".class")) {
					diffClasses.add(name);
				} else {
					diffOther.add(name);
				}
			}
		}
		Collections.sort(diffSameName);
		Collections.sort(diffClasses);
		Collections.sort(diffOther);

		int classesA = countSuffix(namesA, ".class");
		int classesB = countSuffix(namesB, ".class");

		StringBuilder sb = new StringBuilder();
		sb.append("=== Сравнение архивов ===\n");
		sb.append("Источник: ").append(source).append('\n');
		sb.append("A: ").append(fileA.getAbsolutePath()).append('\n');
		sb.append("   ").append(fileA.length()).append(" байт, ")
				.append(namesA.size()).append(" записей, ").append(classesA).append(" .class\n");
		sb.append("B: ").append(fileB.getAbsolutePath()).append('\n');
		sb.append("   ").append(fileB.length()).append(" байт, ")
				.append(namesB.size()).append(" записей, ").append(classesB).append(" .class\n");
		sb.append('\n');
		sb.append("Только в A: ").append(onlyA.size()).append('\n');
		sb.append("Только в B: ").append(onlyB.size()).append('\n');
		sb.append("Одинаковый путь, разные байты: ").append(diffSameName.size());
		sb.append(" ( .class: ").append(diffClasses.size());
		sb.append(", прочее: ").append(diffOther.size()).append(" )\n");

		if (onlyA.isEmpty() && onlyB.isEmpty() && diffSameName.isEmpty()) {
			sb.append("\n=== Архивы идентичны ===\n");
			return sb.toString();
		}

		sb.append('\n');
		appendSet(sb, "--- Только в A ---", onlyA);
		appendSet(sb, "--- Только в B ---", onlyB);
		appendList(sb, "--- Разные .class ---", diffClasses);
		appendList(sb, "--- Разное (не .class) ---", diffOther);

		if (diffSameName.isEmpty() && (!onlyA.isEmpty() || !onlyB.isEmpty())) {
			sb.append("=== Общие файлы совпадают; отличия только добавление/удаление ===\n");
		}

		return sb.toString();
	}

	static void appendSet(StringBuilder sb, String title, Set<String> set) {
		if (set.isEmpty()) {
			return;
		}
		List<String> list = new ArrayList<String>(set);
		Collections.sort(list);
		sb.append(title).append(" (").append(list.size()).append(")\n");
		appendLines(sb, list);
		sb.append('\n');
	}

	static void appendList(StringBuilder sb, String title, List<String> list) {
		if (list.isEmpty()) {
			return;
		}
		sb.append(title).append(" (").append(list.size()).append(")\n");
		appendLines(sb, list);
		sb.append('\n');
	}

	static void appendLines(StringBuilder sb, List<String> list) {
		int n = 0;
		for (String s : list) {
			sb.append("  ").append(s).append('\n');
			if (++n >= MAX_LIST) {
				sb.append("  ... ещё ").append(list.size() - MAX_LIST).append("\n");
				break;
			}
		}
	}

	static Map<String, byte[]> readZip(File file) throws Exception {
		Map<String, byte[]> out = new HashMap<String, byte[]>();
		ZipFile zip = new ZipFile(file);
		try {
			java.util.Enumeration<? extends ZipEntry> en = zip.entries();
			while (en.hasMoreElements()) {
				ZipEntry entry = en.nextElement();
				if (entry.isDirectory()) {
					continue;
				}
				InputStream in = zip.getInputStream(entry);
				try {
					out.put(entry.getName(), readAll(in));
				} finally {
					in.close();
				}
			}
		} finally {
			zip.close();
		}
		return out;
	}

	static byte[] readAll(InputStream in) throws Exception {
		java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
		byte[] tmp = new byte[8192];
		int n;
		while ((n = in.read(tmp)) >= 0) {
			buf.write(tmp, 0, n);
		}
		return buf.toByteArray();
	}

	static int countSuffix(Set<String> names, String suffix) {
		int c = 0;
		for (String n : names) {
			if (n.endsWith(suffix)) {
				c++;
			}
		}
		return c;
	}
}
