// ==Metadata==
// @name Decode obfuscated strings
// @description Decodes hidden strings: int>>>shift OR direct new byte[]{...} -> String (any class/method).
// @version 3.1.0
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

@Dependent
class DecodeIntShiftStrings {
	private static final Logger logger = Logging.get("decode-strings");

	private static final int MIN_BYTES = 4;

	private final WorkspaceManager workspaceManager;

	@Inject
	DecodeIntShiftStrings(WorkspaceManager workspaceManager) {
		this.workspaceManager = workspaceManager;
	}

	public void run() {
		if (!workspaceManager.hasCurrentWorkspace()) {
			logger.warn("No workspace open.");
			return;
		}

		Workspace workspace = workspaceManager.getCurrent();
		final List<StringHit> shiftHits = new ArrayList<StringHit>();
		final List<StringHit> byteHits = new ArrayList<StringHit>();

		workspace.jvmClassesStream(false).forEach(path -> {
			Object val = path.getValue();
			if (!(val instanceof JvmClassInfo)) {
				return;
			}
			JvmClassInfo info = (JvmClassInfo) val;
			String className = info.getName();

			try {
				ClassReader cr = new ClassReader(info.getBytecode());
				cr.accept(new ClassVisitor(Opcodes.ASM9) {
					@Override
					public MethodVisitor visitMethod(int access, String mname, String desc,
							String signature, String[] exceptions) {
						return new ObfStringVisitor(className, mname, shiftHits, byteHits);
					}
				}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			} catch (Throwable t) {
				logger.debug("Skip {}: {}", className, t.getMessage());
			}
		});

		Comparator<StringHit> sort = new Comparator<StringHit>() {
			@Override
			public int compare(StringHit a, StringHit b) {
				return a.location.compareTo(b.location);
			}
		};
		Collections.sort(shiftHits, sort);
		Collections.sort(byteHits, sort);

		logger.info("=== Obfuscated strings ===");

		logger.info("--- INT-SHIFT (int >>> shift -> byte[] -> String) ---");
		printHits(shiftHits);

		logger.info("--- BYTE-BUILD (new byte[]{...} -> String, no shift) ---");
		printHits(byteHits);

		logger.info("=== Done: {} shift, {} byte-build ===", shiftHits.size(), byteHits.size());
	}

	private static void printHits(List<StringHit> hits) {
		if (hits.isEmpty()) {
			logger.info("(none)");
			return;
		}
		for (StringHit h : hits) {
			logger.info(h.format());
		}
	}

	static final class StringHit {
		final String location;
		final String kind;
		final String value;
		final int ops;

		StringHit(String className, String methodName, String kind, String value, int ops) {
			this.location = className + "#" + methodName + "()";
			this.kind = kind;
			this.value = value;
			this.ops = ops;
		}

		String format() {
			String preview = value.length() <= 120 ? value : value.substring(0, 117) + "...";
			return location + " [" + kind + ", " + ops + " bytes] => " + preview;
		}
	}

	static final class ByteBlock {
		final List<Integer> bytes = new ArrayList<Integer>();
		final List<int[]> shiftEvents = new ArrayList<int[]>();
		int iushrCount;
		boolean active;

		void reset() {
			bytes.clear();
			shiftEvents.clear();
			iushrCount = 0;
			active = false;
		}
	}

	static final class ObfStringVisitor extends MethodVisitor {
		private static final int EV_INT = 1;
		private static final int EV_IUSHR = 2;
		private static final int EV_PUTFIELD = 3;

		private final String className;
		private final String methodName;
		private final List<StringHit> shiftHits;
		private final List<StringHit> byteHits;

		private final ByteBlock block = new ByteBlock();
		private final List<Integer> recentInts = new ArrayList<Integer>();
		private int blockIndex;

		ObfStringVisitor(String className, String methodName,
				List<StringHit> shiftHits, List<StringHit> byteHits) {
			super(Opcodes.ASM9);
			this.className = className;
			this.methodName = methodName;
			this.shiftHits = shiftHits;
			this.byteHits = byteHits;
		}

		private void pushInt(int v) {
			block.shiftEvents.add(new int[] {EV_INT, v});
			recentInts.add(v);
			if (recentInts.size() > 16) {
				recentInts.remove(0);
			}
		}

		@Override
		public void visitIntInsn(int opcode, int operand) {
			if (opcode == Opcodes.NEWARRAY && operand == Opcodes.T_BYTE) {
				block.reset();
				block.active = true;
			} else if (block.active && (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH)) {
				pushInt(operand);
			}
			super.visitIntInsn(opcode, operand);
		}

		@Override
		public void visitLdcInsn(Object value) {
			if (block.active && value instanceof Integer) {
				pushInt((Integer) value);
			}
			super.visitLdcInsn(value);
		}

		@Override
		public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
			if (block.active && opcode == Opcodes.PUTFIELD) {
				block.shiftEvents.add(new int[] {EV_PUTFIELD, 0});
			}
			super.visitFieldInsn(opcode, owner, name, descriptor);
		}

		@Override
		public void visitInsn(int opcode) {
			if (block.active) {
				if (opcode == Opcodes.BASTORE) {
					captureDirectByte();
				} else if (opcode == Opcodes.IUSHR) {
					block.iushrCount++;
					block.shiftEvents.add(new int[] {EV_IUSHR, 0});
				} else if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
					pushInt(iconstValue(opcode));
				}
			}
			super.visitInsn(opcode);
		}

		private void captureDirectByte() {
			for (int i = recentInts.size() - 1; i >= 0; i--) {
				int v = recentInts.get(i);
				if (v >= 0 && v <= 255) {
					block.bytes.add(v);
					return;
				}
			}
		}

		@Override
		public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
			if (isStringFromBytesInit(owner, name, descriptor)) {
				flushBlock();
			}
			super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
		}

		private static boolean isStringFromBytesInit(String owner, String name, String descriptor) {
			return "java/lang/String".equals(owner)
					&& "<init>".equals(name)
					&& "([B)V".equals(descriptor);
		}

		private void flushBlock() {
			if (!block.active) {
				return;
			}
			blockIndex++;

			if (block.iushrCount >= MIN_BYTES) {
				List<int[]> pairs = extractShiftPairs(block.shiftEvents);
				if (pairs.size() >= MIN_BYTES) {
					byte[] raw = new byte[pairs.size()];
					for (int i = 0; i < pairs.size(); i++) {
						int v = pairs.get(i)[0];
						int shift = pairs.get(i)[1];
						raw[i] = (byte) ((v & 0xFFFFFFFF) >>> shift);
					}
					String decoded = new String(raw, StandardCharsets.UTF_8);
					if (isPrintable(decoded)) {
						shiftHits.add(new StringHit(className, methodName + "#" + blockIndex,
								"INT-SHIFT", decoded, pairs.size()));
					}
				}
			} else if (block.bytes.size() >= MIN_BYTES) {
				String decoded = bytesToString(block.bytes);
				if (isPrintable(decoded)) {
					byteHits.add(new StringHit(className, methodName + "#" + blockIndex,
							"BYTE-BUILD", decoded, block.bytes.size()));
				}
			}

			block.reset();
		}

		private static List<int[]> extractShiftPairs(List<int[]> events) {
			List<int[]> pairs = new ArrayList<int[]>();
			for (int i = 0; i < events.size(); i++) {
				if (events.get(i)[0] != EV_IUSHR) {
					continue;
				}
				Integer shift = null;
				Integer value = null;
				for (int j = i - 1; j >= 0 && j >= i - 16; j--) {
					int[] ev = events.get(j);
					if (shift == null) {
						if (ev[0] == EV_INT && ev[1] >= 0 && ev[1] <= 31) {
							shift = ev[1];
						}
						continue;
					}
					if (value == null && ev[0] == EV_PUTFIELD) {
						for (int k = j - 1; k >= 0 && k >= j - 3; k--) {
							if (events.get(k)[0] == EV_INT) {
								value = events.get(k)[1];
								break;
							}
						}
						break;
					}
				}
				if (shift != null && value != null) {
					pairs.add(new int[] {value.intValue(), shift.intValue()});
				}
			}
			return pairs;
		}

		private static String bytesToString(List<Integer> bytes) {
			byte[] raw = new byte[bytes.size()];
			for (int i = 0; i < bytes.size(); i++) {
				raw[i] = (byte) bytes.get(i).intValue();
			}
			return new String(raw, StandardCharsets.UTF_8);
		}

		private static boolean isPrintable(String s) {
			if (s == null || s.isEmpty()) {
				return false;
			}
			int bad = 0;
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				if (c < 32 && c != '\t') {
					bad++;
				}
			}
			return bad < s.length() / 3;
		}

		private static int iconstValue(int opcode) {
			switch (opcode) {
				case Opcodes.ICONST_M1: return -1;
				case Opcodes.ICONST_0: return 0;
				case Opcodes.ICONST_1: return 1;
				case Opcodes.ICONST_2: return 2;
				case Opcodes.ICONST_3: return 3;
				case Opcodes.ICONST_4: return 4;
				case Opcodes.ICONST_5: return 5;
				default: return 0;
			}
		}
	}
}
