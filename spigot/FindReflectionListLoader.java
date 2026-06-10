// ==Metadata==
// @name Find reflection list loader
// @description Finds methods like bcb.zs(): ArrayList + obf toString + Class.forName + read lines into List.
// @version 1.0.0
// @author b0b0b0
// ==/Metadata==

import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

@Dependent
class FindReflectionListLoader {
	private static final Logger logger = Logging.get("find-reflection-list");

	private static final int MIN_SCORE = 8;

	private final WorkspaceManager workspaceManager;

	@Inject
	FindReflectionListLoader(WorkspaceManager workspaceManager) {
		this.workspaceManager = workspaceManager;
	}

	public void run() {
		if (!workspaceManager.hasCurrentWorkspace()) {
			logger.warn("No workspace open.");
			return;
		}

		Workspace workspace = workspaceManager.getCurrent();
		final List<Hit> hits = new ArrayList<Hit>();

		workspace.jvmClassesStream(false).forEach(path -> {
			Object val = path.getValue();
			if (!(val instanceof JvmClassInfo)) {
				return;
			}
			JvmClassInfo info = (JvmClassInfo) val;
			final String className = info.getName();
			try {
				ClassReader cr = new ClassReader(info.getBytecode());
				cr.accept(new ClassVisitor(Opcodes.ASM9) {
					@Override
					public MethodVisitor visitMethod(int access, String mname, String desc,
							String signature, String[] exceptions) {
						if (!desc.endsWith("Ljava/util/List;")) {
							return null;
						}
						return new ZsPatternScanner(className, mname, desc, hits);
					}
				}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			} catch (Throwable t) {
				logger.debug("Skip {}: {}", className, t.getMessage());
			}
		});

		Collections.sort(hits, new Comparator<Hit>() {
			@Override
			public int compare(Hit a, Hit b) {
				int c = Integer.compare(b.score, a.score);
				if (c != 0) {
					return c;
				}
				return (a.className + "#" + a.methodName).compareTo(b.className + "#" + b.methodName);
			}
		});

		logger.info("=== Reflection list loaders (zs-style) ===");
		if (hits.isEmpty()) {
			logger.info("Nothing matched (score >= {}).", MIN_SCORE);
			return;
		}

		for (Hit hit : hits) {
			logger.info("{}#{}(){} score={} | arrayList={} toString={} forName={} getDeclMethod={} invoke={} listAdd={} listRemove={} patched={}",
					hit.className, hit.methodName, hit.methodDesc, hit.score,
					hit.arrayList, hit.toStringCalls, hit.forName, hit.getDeclaredMethod,
					hit.invoke, hit.listAdd, hit.listRemove, hit.patched ? "yes" : "no");
		}
		logger.info("=== {} hit(s). Open class -> method in assembler (patch before final areturn). ===", hits.size());
	}

	static final class ZsPatternScanner extends MethodVisitor {
		private final Hit hit;
		private final List<Hit> out;
		private int lastLdcOne;

		ZsPatternScanner(String className, String methodName, String methodDesc, List<Hit> out) {
			super(Opcodes.ASM9);
			this.hit = new Hit(className, methodName, methodDesc);
			this.out = out;
		}

		@Override
		public void visitTypeInsn(int opcode, String type) {
			if (opcode == Opcodes.NEW && "java/util/ArrayList".equals(type)) {
				hit.arrayList++;
			}
		}

		@Override
		public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
			if (opcode == Opcodes.INVOKEVIRTUAL && "toString".equals(name) && "()Ljava/lang/String;".equals(desc)) {
				hit.toStringCalls++;
			} else if (opcode == Opcodes.INVOKESTATIC && "java/lang/Class".equals(owner) && "forName".equals(name)) {
				hit.forName++;
			} else if (opcode == Opcodes.INVOKEVIRTUAL && "java/lang/Class".equals(owner)
					&& ("getDeclaredMethod".equals(name) || "getMethod".equals(name))) {
				hit.getDeclaredMethod++;
			} else if (opcode == Opcodes.INVOKEVIRTUAL && "java/lang/reflect/Method".equals(owner)
					&& "invoke".equals(name)) {
				hit.invoke++;
			} else if (opcode == Opcodes.INVOKEINTERFACE && itf && "java/util/List".equals(owner)
					&& "add".equals(name)) {
				hit.listAdd++;
			} else if (opcode == Opcodes.INVOKEINTERFACE && itf && "java/util/List".equals(owner)
					&& "remove".equals(name) && lastLdcOne == 1) {
				hit.listRemove++;
				hit.patched = true;
			}
		}

		@Override
		public void visitLdcInsn(Object value) {
			lastLdcOne = (value instanceof String && "1".equals(value)) ? 1 : 0;
		}

		@Override
		public void visitEnd() {
			hit.score = score(hit);
			if (hit.score >= MIN_SCORE) {
				out.add(hit);
			}
		}

		static int score(Hit h) {
			int s = 0;
			if (h.arrayList >= 1) {
				s += 2;
			}
			if (h.toStringCalls >= 4) {
				s += 2;
			} else if (h.toStringCalls >= 2) {
				s += 1;
			}
			if (h.forName >= 2) {
				s += 2;
			} else if (h.forName >= 1) {
				s += 1;
			}
			if (h.getDeclaredMethod >= 2) {
				s += 2;
			} else if (h.getDeclaredMethod >= 1) {
				s += 1;
			}
			if (h.invoke >= 3) {
				s += 2;
			} else if (h.invoke >= 1) {
				s += 1;
			}
			if (h.listAdd >= 1) {
				s += 2;
			}
			return s;
		}
	}

	static final class Hit {
		final String className;
		final String methodName;
		final String methodDesc;
		int score;
		int arrayList;
		int toStringCalls;
		int forName;
		int getDeclaredMethod;
		int invoke;
		int listAdd;
		int listRemove;
		boolean patched;

		Hit(String className, String methodName, String methodDesc) {
			this.className = className;
			this.methodName = methodName;
			this.methodDesc = methodDesc;
		}
	}
}
