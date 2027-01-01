package net.alexfromau.multicraft.engine;

import com.mojang.logging.LogUtils;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;

/**
 * A work stealing executor shaped specifically for the server tick loop.
 *
 * <p>The submitting thread always joins the batch instead of idling, which keeps small batches
 * cheap and means a batch still finishes when every helper thread is already busy elsewhere.
 * Threads waiting on their own batch help drain other open batches first, so nested batches
 * (a dimension batch whose tasks submit entity batches) can never deadlock: every thread in the
 * system is always making progress on somebody's queue.
 *
 * <p>A batch is a barrier. Vanilla ticking is sequential, so each phase is turned into a barrier
 * delimited batch to keep the observable order of phases identical to vanilla.
 */
public final class TickEngine implements AutoCloseable {
	private static final Logger LOGGER = LogUtils.getLogger();

	/** Slot 0 belongs to whichever thread submitted the batch (the server thread, usually). */
	static final ThreadLocal<Integer> WORKER_SLOT = ThreadLocal.withInitial(() -> 0);

	/**
	 * Set on a thread that is inside a batch it submitted. Slot 0 cannot answer that question,
	 * because the submitting thread keeps slot 0 while still running units of its own batch, and any
	 * other batch it helps with while it waits.
	 */
	private static final ThreadLocal<Boolean> SUBMITTING = ThreadLocal.withInitial(() -> Boolean.FALSE);

	private static final int IDLE_SPIN_STEPS = 3000;
	private static final long IDLE_PARK_NANOS = 250_000L;

	/**
	 * How long after the last dispatch the engine still counts as busy. Inside this window an idle
	 * helper stays on the CPU: the next wave is microseconds away and waking a parked thread for it
	 * costs more than the spin does. Measured on a 35 ms/tick load: helpers allowed to sleep between
	 * waves took 34.6 ms/tick, the same load with helpers kept hot took 16.6 ms/tick. Ticks are fifty
	 * milliseconds apart, so the window matches the tick period; outside it (no players, or the mod
	 * switched off) helpers sleep until a dispatch unparks them.
	 */
	private static final long HOT_NANOS = 50_000_000L;

	/** How long a barrier waits before assuming something is stuck and dumping every thread. */
	private static final long STALL_NANOS = 15_000_000_000L;
	private static final int MAX_STALL_REPORTS = 4;

	private final Helper[] helpers;
	private final int slots;
	private final ConcurrentLinkedQueue<Batch> open = new ConcurrentLinkedQueue<>();
	private volatile boolean stopped;
	private volatile int spinNanos = 8000;
	private volatile long lastDispatchNanos = System.nanoTime();

	private long batches;
	private long units;

	/**
	 * A pool with no helpers, used whenever the mod is not driving the tick. It runs every batch on
	 * the submitting thread, so it behaves like vanilla with no threads and no log line.
	 */
	public static TickEngine idle() {
		return new TickEngine(0, 0, false);
	}

	public TickEngine(int helperCount, int spinNanos) {
		this(helperCount, spinNanos, true);
	}

	private TickEngine(int helperCount, int spinNanos, boolean announce) {
		this.spinNanos = Math.max(0, spinNanos);
		this.slots = Math.max(1, helperCount) + 1;
		this.helpers = new Helper[Math.max(0, helperCount)];

		for (int i = 0; i < this.helpers.length; i++) {
			Helper helper = new Helper(i + 1);
			this.helpers[i] = helper;
			Thread thread = new Thread(helper, "MultiCraft Worker #" + (i + 1));
			thread.setDaemon(true);
			thread.setPriority(Thread.NORM_PRIORITY);
			helper.thread = thread;
			thread.start();
		}

		if (announce) {
			LOGGER.info("[MultiCraft] Tick engine online with {} helper thread(s) ({} slots incl. submitter)",
				this.helpers.length, this.slots);
		}
	}

	public int slotCount() {
		return this.slots;
	}

	public static int currentSlot() {
		return WORKER_SLOT.get();
	}

	/**
	 * True when this thread may be running part of a parallel tick right now, including the thread
	 * that submitted the batch. Anything vanilla only ever touches from one thread but our units
	 * touch from several has to branch on this: slot alone is not enough, because the submitting
	 * thread keeps slot 0 while it works through the batch.
	 */
	public static boolean sharesWork() {
		return WORKER_SLOT.get() != 0 || SUBMITTING.get();
	}

	public void setSpinNanos(int nanos) {
		this.spinNanos = Math.max(0, nanos);
	}

	public long batchCount() {
		return this.batches;
	}

	public long unitCount() {
		return this.units;
	}

	/**
	 * Runs every unit, blocking until the whole batch is done. Work is claimed dynamically, so a
	 * straggler task can never stall the barrier while other threads sit idle.
	 */
	public void dispatch(String phase, List<WorkUnit> units) {
		int size = units.size();

		if (size == 0) {
			return;
		}

		this.batches++;
		this.units += size;
		this.lastDispatchNanos = System.nanoTime();

		if (this.helpers.length == 0) {
			for (WorkUnit unit : units) {
				runUnit(phase, unit);
			}

			units.clear();
			return;
		}

		Batch batch = new Batch(phase, units.toArray(new WorkUnit[0]));
		this.open.add(batch);
		wakeHelpers();

		boolean outerBatch = SUBMITTING.get();
		SUBMITTING.set(Boolean.TRUE);

		// The submitting thread does the work itself first: for tiny batches that is the only
		// way to beat the cost of waking anybody.
		batch.drain();

		batch.waiter = Thread.currentThread();

		try {
			awaitBatch(batch);
		} finally {
			batch.waiter = null;
			this.open.remove(batch);
			SUBMITTING.set(outerBatch);
		}

		units.clear();

		Throwable failure = batch.failure.get();

		if (failure != null) {
			throw new TickPhaseFailure(phase, failure);
		}
	}

	/**
	 * Waits for the barrier, helping with any other batch that still has unclaimed units meanwhile.
	 *
	 * <p>Waiting costs nothing when there is nothing to take: a batch whose units are all claimed
	 * offers no work, and discovering that must not touch shared memory repeatedly. A thread with
	 * genuinely nothing to claim parks until the last unit of some batch finishes and unparks it, so
	 * an in-flight barrier never turns into a spin that steals the memory bandwidth the workers need.
	 */
	private void awaitBatch(Batch batch) {
		long deadline = System.nanoTime() + STALL_NANOS;
		int reports = 0;

		while (batch.remaining.get() > 0) {
			boolean helped = false;

			for (Batch other : this.open) {
				if (other != batch && other.claimable()) {
					helped |= other.drain();
				}
			}

			if (helped) {
				deadline = System.nanoTime() + STALL_NANOS;
				continue;
			}

			LockSupport.parkNanos(IDLE_PARK_NANOS);

			long now = System.nanoTime();

			if (now - deadline >= 0 && reports < MAX_STALL_REPORTS) {
				reports++;
				reportStall(batch, reports);
				deadline = now + STALL_NANOS;
			}
		}
	}

	/**
	 * Prints what every thread in the process is doing. A barrier that does not close is a bug in
	 * this mod or in a vanilla path it spread out, and without the stacks it is simply a frozen
	 * server with a silent log.
	 */
	private void reportStall(Batch batch, int report) {
		StringBuilder message = new StringBuilder(4096);
		message.append("\n[MultiCraft] Barrier '")
			.append(batch.phase)
			.append("' has not closed for ")
			.append(STALL_NANOS / 1_000_000_000L)
			.append("s (report ")
			.append(report)
			.append('/').append(MAX_STALL_REPORTS).append(')')
			.append(", units=").append(batch.units.length)
			.append(" claimed=").append(batch.cursor.get())
			.append(" remaining=").append(batch.remaining.get())
			.append(". Threads:\n");

		try {
			ThreadMXBean bean = ManagementFactory.getThreadMXBean();

			for (ThreadInfo info : bean.dumpAllThreads(false, false)) {
				if (info == null) {
					continue;
				}

				message.append('"').append(info.getThreadName()).append("\" ").append(info.getThreadState());

				if (info.getLockName() != null) {
					message.append(" on ").append(info.getLockName());

					if (info.getLockOwnerName() != null) {
						message.append(" held by \"").append(info.getLockOwnerName()).append('"');
					}
				}

				message.append('\n');

				for (StackTraceElement element : info.getStackTrace()) {
					message.append("    at ").append(element).append('\n');
				}
			}
		} catch (Throwable t) {
			message.append("(thread dump unavailable: ").append(t).append(')');
		}

		LOGGER.error(message.toString());
	}

	private static void runUnit(String phase, WorkUnit unit) {
		try {
			unit.run();
		} catch (Throwable t) {
			throw new TickPhaseFailure(phase, t);
		}
	}

	private void wakeHelpers() {
		for (Helper helper : this.helpers) {
			LockSupport.unpark(helper.thread);
		}
	}

	private void wakeWaiters() {
		for (Batch batch : this.open) {
			Thread waiter = batch.waiter;

			if (waiter != null) {
				LockSupport.unpark(waiter);
			}
		}
	}

	private Batch findWork() {
		for (Batch batch : this.open) {
			if (batch.claimable()) {
				return batch;
			}
		}

		return null;
	}

	private final class Helper implements Runnable {
		private final int slot;
		Thread thread;

		Helper(int slot) {
			this.slot = slot;
		}

		@Override
		public void run() {
			WORKER_SLOT.set(this.slot);

			while (!TickEngine.this.stopped) {
				Batch batch = findWork();

				if (batch != null && batch.drain()) {
					continue;
				}

				// Spin briefly to catch a batch that is about to arrive. If the engine is busy the
				// helper then keeps spinning: the next wave is microseconds away and waking a
				// parked thread for it costs more than the spin. Once nothing has been dispatched
				// for HOT_NANOS the engine is idle (no players, or the mod is switched off) and the
				// helper sleeps until a dispatch unparks it. Sleeping with no timeout is safe
				// because dispatch unparks every helper and LockSupport permits are sticky, so a
				// wakeup that lands before the park still counts. Waking on a short timer instead
				// meant every idle helper polled four thousand times a second for as long as the
				// server ran, which cost several cores doing nothing.
				for (int i = 0; i < IDLE_SPIN_STEPS && !TickEngine.this.stopped; i++) {
					if (TickEngine.this.hasOpenWork()) {
						break;
					}

					Thread.onSpinWait();
				}

				if (!TickEngine.this.stopped && !TickEngine.this.hasOpenWork()) {
					if (System.nanoTime() - TickEngine.this.lastDispatchNanos < HOT_NANOS) {
						Thread.onSpinWait();
					} else {
						LockSupport.park();
					}
				}
			}
		}
	}

	private boolean hasOpenWork() {
		for (Batch batch : this.open) {
			if (batch.claimable()) {
				return true;
			}
		}

		return false;
	}

	@Override
	public void close() {
		this.stopped = true;
		wakeHelpers();
		wakeWaiters();

		for (Helper helper : this.helpers) {
			helper.thread.interrupt();
		}
	}

	private static final class Batch {
		final WorkUnit[] units;
		final AtomicInteger cursor = new AtomicInteger();
		final AtomicInteger remaining;
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		final String phase;

		/** The thread blocked on this barrier, unparked when the last unit finishes. */
		volatile Thread waiter;

		Batch(String phase, WorkUnit[] units) {
			this.phase = phase;
			this.units = units;
			this.remaining = new AtomicInteger(units.length);
		}

		/**
		 * True while at least one unit has not been claimed yet. Distinct from {@code remaining},
		 * which counts units that have not finished: a fully claimed batch still running its last
		 * unit has nothing left to hand out, and must read as idle so nobody hammers the cursor.
		 *
		 * <p>Units are claimed even after one has failed, because every unit decrements
		 * {@code remaining} and the barrier may only close once it reaches zero.
		 */
		boolean claimable() {
			return this.cursor.get() < this.units.length;
		}

		/**
		 * Claims and runs units until none are left.
		 *
		 * @return true when this call ran at least one unit
		 */
		boolean drain() {
			WorkUnit[] tasks = this.units;
			int total = tasks.length;
			boolean ran = false;

			for (;;) {
				int index = this.cursor.get();

				// Compare and set only ever advances the cursor while work remains, so it can never
				// pass the end of the array and wrap around into negative indices.
				if (index >= total || !this.cursor.compareAndSet(index, index + 1)) {
					if (index >= total) {
						return ran;
					}

					continue;
				}

				ran = true;

				try {
					tasks[index].run();
				} catch (Throwable t) {
					this.failure.compareAndSet(null, t);
				} finally {
					if (this.remaining.decrementAndGet() <= 0) {
						Thread waiter = this.waiter;

						if (waiter != null) {
							LockSupport.unpark(waiter);
						}
					}
				}
			}
		}
	}

	/** Raised on the submitting thread once the barrier completed; carries the first task failure. */
	public static final class TickPhaseFailure extends RuntimeException {
		public TickPhaseFailure(String phase, Throwable cause) {
			super("Tick phase '" + phase + "' failed", cause);
		}
	}
}
