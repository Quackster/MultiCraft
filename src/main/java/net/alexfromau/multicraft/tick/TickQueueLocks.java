package net.alexfromau.multicraft.tick;

import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.engine.WorldLocks;

/**
 * The second deliberately blocking section in the parallel tick: one dimension's scheduled tick queues.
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
 * <p>Outside a parallel tick the calls fall straight through, so sequential ticking pays nothing.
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
		if (TickEngine.sharesWork()) {
			WorldLocks.lock(System.identityHashCode(owner));
		}
	}

	public static void leave(Object owner) {
		if (TickEngine.sharesWork()) {
			WorldLocks.unlock(System.identityHashCode(owner));
		}
	}

	/**
	 * Takes both stripes when two queue instances are touched at once, always in identity order so
	 * two threads copying ticks in opposite directions between the same pair cannot deadlock.
	 */
	public static void enterBoth(Object first, Object second) {
		if (!TickEngine.sharesWork() || first == second) {
			return;
		}

		if (System.identityHashCode(first) <= System.identityHashCode(second)) {
			enter(first);
			enter(second);
		} else {
			enter(second);
			enter(first);
		}
	}

	/** Releases both, newest first. */
	public static void leaveBoth(Object first, Object second) {
		if (!TickEngine.sharesWork() || first == second) {
			return;
		}

		if (System.identityHashCode(first) <= System.identityHashCode(second)) {
			leave(second);
			leave(first);
		} else {
			leave(first);
			leave(second);
		}
	}
}
