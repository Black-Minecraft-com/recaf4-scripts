// ==Metadata==
// @name Find scheduler tasks
// @description Lists all BukkitScheduler task calls; delayed ones (large tick delay) in a separate section.
// @version 1.1.0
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
class FindDelayedTasks {
	private static final Logger logger = Logging.get("find-delayed-tasks");

	private static final long DELAYED_MIN_TICKS = 1200L;

	private static final String CLASS_PREFIX = "";

	private final WorkspaceManager workspaceManager;

	@Inject
	FindDelayedTasks(WorkspaceManager workspaceManager) {
		this.workspaceManager = workspaceManager;
	}

	public void run() {
		if (!workspaceManager.hasCurrentWorkspace()) {
			logger.warn("No workspace open.");
			return;
		}

		Workspace workspace = workspaceManager.getCurrent();
		final List<TaskHit> all = new ArrayList<TaskHit>();

		workspace.jvmClassesStream(false).forEach(path -> {
			Object val = path.getValue();
			if (!(val instanceof JvmClassInfo)) {
				return;
			}
			JvmClassInfo info = (JvmClassInfo) val;
			String className = info.getName();
			if (!CLASS_PREFIX.isEmpty() && !className.startsWith(CLASS_PREFIX)) {
				return;
			}

			try {
				ClassReader cr = new ClassReader(info.getBytecode());
				cr.accept(new ClassVisitor(Opcodes.ASM9) {
					@Override
					public MethodVisitor visitMethod(int access, String mname, String desc,
							String signature, String[] exceptions) {
						return new DelayScanVisitor(className, mname, desc, all);
					}
				}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			} catch (Throwable t) {
				logger.debug("Skip {}: {}", className, t.getMessage());
			}
		});

		List<TaskHit> delayed = new ArrayList<TaskHit>();
		List<TaskHit> other = new ArrayList<TaskHit>();
		for (TaskHit hit : all) {
			if (hit.isDelayed(DELAYED_MIN_TICKS)) {
				delayed.add(hit);
			} else {
				other.add(hit);
			}
		}

		Comparator<TaskHit> byLocation = new Comparator<TaskHit>() {
			@Override
			public int compare(TaskHit a, TaskHit b) {
				return a.location.compareTo(b.location);
			}
		};
		Collections.sort(delayed, byLocation);
		Collections.sort(other, byLocation);

		logger.info("=== Scheduler scan: {} call(s) total ===", all.size());
		logger.info("--- DELAYED (>= {} ticks / {}) ---", DELAYED_MIN_TICKS, formatTicks(DELAYED_MIN_TICKS));
		if (delayed.isEmpty()) {
			logger.info("(none)");
		} else {
			for (TaskHit hit : delayed) {
				logger.info(hit.format());
			}
		}

		logger.info("--- OTHER (immediate / short / unknown delay) ---");
		if (other.isEmpty()) {
			logger.info("(none)");
		} else {
			for (TaskHit hit : other) {
				logger.info(hit.format());
			}
		}

		logger.info("=== Done: {} delayed, {} other ===", delayed.size(), other.size());
	}

	static final class TaskHit {
		final String location;
		final String call;
		final boolean hasDelayParam;
		final DelayEstimate estimate;

		TaskHit(String className, String methodName, String methodDesc,
				String owner, String name, boolean hasDelayParam, DelayEstimate estimate) {
			this.location = className + "." + methodName + methodDesc;
			this.call = owner.replace('/', '.') + "." + name;
			this.hasDelayParam = hasDelayParam;
			this.estimate = estimate;
		}

		boolean isDelayed(long minTicks) {
			if (!hasDelayParam) {
				return false;
			}
			if (estimate == null) {
				return false;
			}
			return estimate.minTicks >= minTicks;
		}

		String format() {
			String delay;
			if (!hasDelayParam) {
				delay = "immediate (no delay arg)";
			} else if (estimate == null) {
				delay = "delay: unknown";
			} else if (estimate.minTicks == estimate.maxTicks) {
				delay = estimate.summary;
			} else {
				delay = estimate.summary;
			}
			String hint = estimate != null ? estimate.constantsHint : "";
			if (hint.isEmpty()) {
				return location + " -> " + call + " | " + delay;
			}
			return location + " -> " + call + " | " + delay + " | " + hint;
		}
	}

	static final class DelayScanVisitor extends MethodVisitor {
		private static final int EV_INT = 1;
		private static final int EV_LONG = 2;
		private static final int EV_IMUL = 3;
		private static final int EV_LMUL = 4;
		private static final int EV_INVOKE = 5;

		private final String className;
		private final String methodName;
		private final String methodDesc;
		private final List<TaskHit> out;

		private final List<int[]> events = new ArrayList<int[]>();

		DelayScanVisitor(String className, String methodName, String methodDesc, List<TaskHit> out) {
			super(Opcodes.ASM9);
			this.className = className;
			this.methodName = methodName;
			this.methodDesc = methodDesc;
			this.out = out;
		}

		private void pushInt(int v) {
			events.add(new int[] {EV_INT, v});
			trim();
		}

		private void pushLong(long v) {
			events.add(new int[] {EV_LONG, (int) v, (int) (v >>> 32)});
			trim();
		}

		private void trim() {
			while (events.size() > 32) {
				events.remove(0);
			}
		}

		@Override
		public void visitIntInsn(int opcode, int operand) {
			if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
				pushInt(operand);
			}
			super.visitIntInsn(opcode, operand);
		}

		@Override
		public void visitLdcInsn(Object value) {
			if (value instanceof Integer) {
				pushInt((Integer) value);
			} else if (value instanceof Long) {
				pushLong((Long) value);
			}
			super.visitLdcInsn(value);
		}

		@Override
		public void visitInsn(int opcode) {
			if (opcode == Opcodes.IMUL) {
				events.add(new int[] {EV_IMUL, 0});
				trim();
			} else if (opcode == Opcodes.LMUL) {
				events.add(new int[] {EV_LMUL, 0});
				trim();
			} else if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
				pushInt(iconstValue(opcode));
			} else if (opcode >= Opcodes.LCONST_0 && opcode <= Opcodes.LCONST_1) {
				pushLong(opcode == Opcodes.LCONST_0 ? 0L : 1L);
			}
			super.visitInsn(opcode);
		}

		@Override
		public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
			if (!isSchedulerTaskCall(owner, name)) {
				events.add(new int[] {EV_INVOKE, 0});
				trim();
				super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
				return;
			}

			boolean hasDelay = hasDelayParameter(name, descriptor);
			DelayEstimate est = hasDelay ? estimateDelay() : null;
			out.add(new TaskHit(className, methodName, methodDesc, owner, name, hasDelay, est));

			events.clear();
			super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
		}

		private DelayEstimate estimateDelay() {
			List<Integer> ints = new ArrayList<Integer>();
			List<Long> longs = new ArrayList<Long>();
			boolean hasImul = false;
			boolean hasLmul = false;
			int randMin = -1;
			int randMax = -1;

			for (int i = 0; i < events.size(); i++) {
				int[] ev = events.get(i);
				if (ev[0] == EV_INT) {
					ints.add(ev[1]);
				} else if (ev[0] == EV_LONG) {
					longs.add(((long) ev[2] << 32) | (ev[1] & 0xFFFFFFFFL));
				} else if (ev[0] == EV_IMUL) {
					hasImul = true;
				} else if (ev[0] == EV_LMUL) {
					hasLmul = true;
				} else if (ev[0] == EV_INVOKE && ints.size() >= 2) {
					int a = ints.get(ints.size() - 2);
					int b = ints.get(ints.size() - 1);
					if (a < b && a >= 0 && b < 200000) {
						randMin = a;
						randMax = b;
					}
				}
			}

			if (hasImul && ints.size() >= 3) {
				int base = ints.get(ints.size() - 3);
				int lo = ints.get(ints.size() - 2);
				int hi = ints.get(ints.size() - 1);
				if (lo < hi && lo >= 0 && base > 0) {
					long minT = (long) base * lo;
					long maxT = (long) base * hi;
					return new DelayEstimate(minT, maxT,
							base + " * rand(" + lo + ".." + hi + ") => "
									+ formatTicks(minT) + " .. " + formatTicks(maxT),
							"ints=" + ints);
				}
			}

			if (hasImul && randMin >= 0 && randMax > randMin) {
				int base = 1;
				for (int v : ints) {
					if (v >= 10) {
						base = v;
					}
				}
				long minT = (long) base * randMin;
				long maxT = (long) base * randMax;
				return new DelayEstimate(minT, maxT,
						base + " * rand(" + randMin + ".." + randMax + ") => "
								+ formatTicks(minT) + " .. " + formatTicks(maxT),
						"ints=" + ints);
			}

			if (hasLmul && !longs.isEmpty() && !ints.isEmpty()) {
				long l = longs.get(longs.size() - 1);
				int m = ints.get(ints.size() - 1);
				long ticks = l * m;
				return new DelayEstimate(ticks, ticks,
						l + " * " + m + " => " + formatTicks(ticks) + " (" + ticks + " ticks)",
						"longs=" + longs + " ints=" + ints);
			}

			if (hasImul && ints.size() >= 2) {
				int a = ints.get(ints.size() - 2);
				int b = ints.get(ints.size() - 1);
				long ticks = (long) a * b;
				return new DelayEstimate(ticks, ticks,
						a + " * " + b + " => " + formatTicks(ticks) + " (" + ticks + " ticks)",
						"ints=" + ints);
			}

			for (int i = longs.size() - 1; i >= 0; i--) {
				long t = longs.get(i);
				if (t >= 0) {
					return new DelayEstimate(t, t,
							"fixed " + formatTicks(t) + " (" + t + " ticks)",
							"long=" + t);
				}
			}

			for (int i = ints.size() - 1; i >= 0; i--) {
				int t = ints.get(i);
				if (t >= 0) {
					return new DelayEstimate(t, t,
							"fixed " + formatTicks(t) + " (" + t + " ticks)",
							"int=" + t);
				}
			}

			if (!ints.isEmpty() || !longs.isEmpty()) {
				return new DelayEstimate(-1, -1, "delay: unknown",
						"ints=" + ints + " longs=" + longs);
			}
			return new DelayEstimate(0, 0, "fixed 0 ticks (next tick?)", "");
		}

		private static boolean isSchedulerTaskCall(String owner, String name) {
			if (!owner.contains("BukkitScheduler")) {
				return false;
			}
			return name.startsWith("runTask")
					|| name.startsWith("schedule")
					|| "scheduleSyncDelayedTask".equals(name);
		}

		private static boolean hasDelayParameter(String name, String desc) {
			if (name.startsWith("runTaskLater") || "scheduleSyncDelayedTask".equals(name)) {
				return true;
			}
			if (name.startsWith("runTaskTimer")) {
				return true;
			}
			return desc != null && desc.indexOf('J') >= 0
					&& (name.contains("Later") || name.contains("Timer") || name.contains("Delayed"));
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

	static final class DelayEstimate {
		final long minTicks;
		final long maxTicks;
		final String summary;
		final String constantsHint;

		DelayEstimate(long minTicks, long maxTicks, String summary, String constantsHint) {
			this.minTicks = minTicks;
			this.maxTicks = maxTicks;
			this.summary = summary;
			this.constantsHint = constantsHint;
		}
	}

	static String formatTicks(long ticks) {
		if (ticks < 0) {
			return "?";
		}
		double sec = ticks / 20.0;
		if (sec < 90.0) {
			return String.format("%.0f sec", sec);
		}
		if (sec < 5400.0) {
			return String.format("%.1f min", sec / 60.0);
		}
		return String.format("%.1f h", sec / 3600.0);
	}
}
