package net.alexfromau.multicraft.tick;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.List;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.engine.TickEngine;
import net.minecraft.ReportedException;
import net.alexfromau.multicraft.engine.WorkUnit;
import org.slf4j.Logger;

/**
 * The window during which dimensions are allowed to tick at the same time.
 *
 * <p>Vanilla ticks one dimension after another inside a single tick. {@code MinecraftServerMixin}
 * opens this window just before the dimension loop and closes it as soon as every level is done,
 * and {@code ServerLevelMixin.tick} hands its whole body over rather than running while the window
 * is open. Phase order inside each dimension is untouched; dimensions simply overlap.
 *
 * <p>Two dimensions do share state, so anything structural is parked rather than applied while the
 * window is open: an entity crossing a portal, a ticker being registered, a ticket changing hands.
 * That work lands on {@link #deferGlobal}, replayed here on the server thread once the window is
 * shut, which is still inside the same game tick.
 */
public final class LevelWindow {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final Object LOCK = new Object();
	private static final ArrayList<WorkUnit> pending = new ArrayList<>(4);
	private static final ArrayList<Runnable> globalDeferred = new ArrayList<>();

	private static volatile boolean open;
	private static long windows;
	private static long crossLevelOps;

	private LevelWindow() {
	}

	/** Called on the server thread immediately before the dimension loop. */
	public static void open() {
		recover();

		synchronized (LOCK) {
			pending.clear();
		}

		open = true;
		windows++;
	}

	/**
	 * Replays anything a previous tick left behind.
	 *
	 * <p>When a dimension throws, {@code tickChildren} unwinds past both close points, so parked
	 * work is still queued here. Dropping it is not an option: an entity addition or chunk ticket
	 * that never replays leaves an entity that never appears or a chunk that is never sent, which is
	 * how a player ends up stuck on the joining screen. It runs on the server thread with the window
	 * shut, exactly as it would have at the end of its own tick.
	 */
	private static void recover() {
		List<WorkUnit> levels;
		List<Runnable> deferred;

		synchronized (LOCK) {
			levels = new ArrayList<>(pending);
			deferred = new ArrayList<>(globalDeferred);
			pending.clear();
			globalDeferred.clear();
		}

		if (levels.isEmpty() && deferred.isEmpty()) {
			return;
		}

		LOGGER.error("[MultiCraft] Replaying {} parked dimension tick(s) and {} parked operation(s) left by a tick that did not close",
			levels.size(), deferred.size());

		open = false;

		for (WorkUnit unit : levels) {
			try {
				unit.run();
			} catch (Throwable t) {
				// The crash that stranded this work is already on its way to the crash screen; a
				// second one from the replay must not replace it.
				LOGGER.error("[MultiCraft] Parked dimension tick failed on replay", t);
			}
		}

		drainGlobal();
	}

	public static boolean isOpen() {
		return open;
	}

	/**
	 * Takes over one {@code ServerLevel.tick}.
	 *
	 * @return true when the window claimed this level tick and the caller must not run it itself
	 */
	public static boolean submit(Runnable levelTick) {
		if (!open) {
			return false;
		}

		synchronized (LOCK) {
			pending.add(levelTick::run);
		}

		return true;
	}

	/** Runs everything the window is holding, then shuts it. Safe to call more than once. */
	public static void await() {
		List<WorkUnit> batch;

		synchronized (LOCK) {
			batch = new ArrayList<>(pending);
			pending.clear();
		}

		// Close before dispatching: work replayed at a dimension barrier must run for real rather
		// than being parked again behind a window that is already finished.
		open = false;

		if (batch.isEmpty()) {
			drainGlobal();
			return;
		}

		if (batch.size() == 1) {
			runUnit(batch.get(0));
		} else {
			TickEngine engine = MultiCraftMod.engine();

			if (engine.slotCount() <= 1) {
				for (WorkUnit unit : batch) {
					runUnit(unit);
				}
			} else {
				try {
					engine.dispatch("LEVELS", batch);
				} catch (TickEngine.TickPhaseFailure failure) {
					throw unwrap(failure);
				}
			}
		}

		drainGlobal();
	}

	private static void runUnit(WorkUnit unit) {
		try {
			unit.run();
		} catch (Throwable t) {
			throw unwrap(t);
		}
	}

	/**
	 * A dimension that dies takes a crash report with it, and the server only writes a useful crash
	 * screen if that report arrives at the top. The engine wraps whatever a worker threw, so the
	 * report is lifted back out of the wrapper here.
	 */
	private static RuntimeException unwrap(Throwable t) {
		Throwable cause = t.getCause();
		return cause instanceof ReportedException report ? report
			: t instanceof RuntimeException runtime ? runtime
			: new TickEngine.TickPhaseFailure("LEVELS", t);
	}

	/** Parks a mutation that reaches into another dimension, replayed once the window is shut. */
	public static void deferGlobal(Runnable action) {
		synchronized (LOCK) {
			globalDeferred.add(action);
		}

		crossLevelOps++;
	}

	private static void drainGlobal() {
		for (int pass = 0; pass < 32; pass++) {
			List<Runnable> batch;

			synchronized (LOCK) {
				if (globalDeferred.isEmpty()) {
					return;
				}

				batch = new ArrayList<>(globalDeferred);
				globalDeferred.clear();
			}

			for (Runnable action : batch) {
				action.run();
			}
		}

		synchronized (LOCK) {
			LOGGER.error("[MultiCraft] Parked operations are still being re-parked after 32 passes; {} dropped",
				globalDeferred.size());
			globalDeferred.clear();
		}
	}

	public static long windowCount() {
		return windows;
	}

	public static long crossLevelOpCount() {
		return crossLevelOps;
	}

	/** Clears anything left over if the server stops mid tick. */
	public static void reset() {
		open = false;

		synchronized (LOCK) {
			pending.clear();
			globalDeferred.clear();
		}
	}
}
