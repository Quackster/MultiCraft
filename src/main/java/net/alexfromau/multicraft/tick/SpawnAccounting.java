package net.alexfromau.multicraft.tick;

import net.alexfromau.multicraft.engine.WorldLocks;

/**
 * The one deliberately blocking section in the parallel tick: mob spawn accounting.
 *
 * <p>Spawn caps, spawn energy and the local mob counter are shared by every chunk that is spawning
 * at once and carry no position, so the colour waves cannot split them. Rather than drop the whole
 * spawning phase back to one thread, the counters are held under a single stripe. That is only safe
 * because the guarded methods are leaves: they update a counter and let go without touching chunks,
 * entities or any other lock, so no thread ever waits while holding something else and no cycle can
 * form.
 *
 * <p>Outside a parallel phase the calls fall straight through, so sequential ticking pays nothing.
 */
public final class SpawnAccounting {
	private SpawnAccounting() {
	}

	public static void enter() {
		if (TickContext.currentPhase() != Phase.NONE) {
			WorldLocks.lock(WorldLocks.SPAWN_ACCOUNTING);
		}
	}

	public static void leave() {
		if (TickContext.currentPhase() != Phase.NONE) {
			WorldLocks.unlock(WorldLocks.SPAWN_ACCOUNTING);
		}
	}
}
