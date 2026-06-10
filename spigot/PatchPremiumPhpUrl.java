// ==Metadata==
// @name Patch Spigot premium.php URL
// @description Replaces ldc strings containing api.spigotmc.org/legacy/premium.php
// @version 1.0.3
// @author b0b0b0
// ==/Metadata==

import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;

@Dependent
class PatchPremiumPhpUrl {
	private static final Logger logger = Logging.get("patch-premium-url");

	private static final String MATCH = "api.spigotmc.org/legacy/premium.php";
	private static final String REPLACEMENT =
			"https://api.spigotmc.org/legacy/premium.php?user_id=%%%%%%&resource_id=%%%%%&nonce=9379992";

	private final WorkspaceManager workspaceManager;

	@Inject
	PatchPremiumPhpUrl(WorkspaceManager workspaceManager) {
		this.workspaceManager = workspaceManager;
	}

	public void run() {
		if (!workspaceManager.hasCurrentWorkspace()) {
			logger.warn("No workspace open.");
			return;
		}

		Workspace workspace = workspaceManager.getCurrent();
		JvmClassBundle bundle = workspace.getPrimaryResource().getJvmClassBundle();
		final int[] count = {0};

		logger.info("=== Patch premium.php ===");
		logger.info("Replace with: {}", REPLACEMENT);

		workspace.jvmClassesStream(false).forEach(path -> {
			Object val = path.getValue();
			if (!(val instanceof JvmClassInfo)) {
				return;
			}
			JvmClassInfo info = (JvmClassInfo) val;

			String oldUrl = null;
			for (String s : info.getStringConstants()) {
				if (s != null && s.contains(MATCH)) {
					oldUrl = s;
					break;
				}
			}
			if (oldUrl == null) {
				return;
			}

			byte[] in = info.getBytecode();
			ClassReader reader = new ClassReader(in);
			ClassWriter writer = new ClassWriter(reader, 0);
			reader.accept(new LdcReplaceClassVisitor(writer), 0);
			byte[] out = writer.toByteArray();

			JvmClassInfo updated = info.toJvmClassBuilder().adaptFrom(out).build();
			bundle.put(updated.getName(), updated);
			count[0]++;
			logger.info("Patched {} | was: {}", info.getName(), oldUrl);
		});

		if (count[0] == 0) {
			logger.info("Nothing found for: {}", MATCH);
		} else {
			logger.info("=== Done: {} class(es). Export JAR to save. ===", count[0]);
		}
	}

	static final class LdcReplaceClassVisitor extends ClassVisitor {
		LdcReplaceClassVisitor(ClassVisitor next) {
			super(Opcodes.ASM9, next);
		}

		@Override
		public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
			MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
			return new MethodVisitor(Opcodes.ASM9, mv) {
				@Override
				public void visitLdcInsn(Object value) {
					if (value instanceof String) {
						String s = (String) value;
						if (s.contains(MATCH)) {
							value = REPLACEMENT;
						}
					}
					super.visitLdcInsn(value);
				}
			};
		}
	}
}
