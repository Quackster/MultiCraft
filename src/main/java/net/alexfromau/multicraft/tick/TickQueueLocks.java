package net.alexfromau.multicraft.tick;

import net.alexfromau.multicraft.engine.WorldLocks;

/**
 * One dimension's scheduled tick queues, held under a stripe while a worker or the level itself
 * touches them.
 *
 * <p>{@code LevelTicks} keeps its bookkeeping per dimension, not per chunk: one map of every chunk's
 * container, one map of the next due tick per container, and one dedup set. Every block in a wave that
 * schedules a tick - a repeater arming, a leaf decaying, a fluid spreading - goes through
 * {@code LevelTicks.schedule} and writes those maps. Colour waves cannot split that: the keys are
 * chunk positions but the maps themselves carry none, so several workers in one wave end up inside
 * the same fastutil open hash map. A {@code put} that rehashes while another thread is iterating
 * leaves that iterator walking off the end of the key array, which is what surfaced as a null pointer
 * on {@code wrapped} in {@code Long2LongOpenHashMap$MapIterator} inside
 * {@code LevelTicks.sortContainersToTick}.
 *
 * <p>So every entry point that touches those queues takes one stripe per {@code LevelTicks} instance,
 * and the level's own collect and cleanup take the same stripe so no worker can be inside the maps
 * while they are being walked. Blocking is safe here for the same reason it is in
 * {@link SpawnAccounting}: the guarded methods are leaves. They insert into a queue and put into a
 * map, nothing more, so a thread waiting on the stripe never holds one another thread is waiting for.
 * The stripe is dropped before any tick body runs, so it is never held across a barrier.
 *
 * <p>See {@link WorldLocks#enterShared(Object)} for the stripe itself.
 */
public final class TickQueueLocks {
	private TickQueueLocks() {
	}

	/**
	 * Takes the stripe for one {@code LevelTicks} instance.
	 *
	 * @param owner the {@code LevelTicks} whose queues the caller is about to touch; the stripe is
	 * 	   derived from its identity, so the block and fluid queues of a dimension do not contend
	 */
	public static void enter(Object owner) {
		WorldLocks.enterShared(owner);
	}

	public static void leave(Object owner) {
		WorldLocks.leaveShared(owner);
	}

	/** Takes both stripes for a copy between two dimensions' queues. */
	public static void enterBoth(Object first, Object second) {
		WorldLocks.enterBothShared(first, second);
	}

	public static void leaveBoth(Object first, Object second) {
		WorldLocks.leaveBothShared(first, second);
	}
}
