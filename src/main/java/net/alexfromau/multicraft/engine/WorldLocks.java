package net.alexfromau.multicraft.engine;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Striped lock pool used for the handful of level-wide structures that cannot be made
 * positionally confined: the entity section index, the block entity ticker list, chunk tickets,
 * and cross-bucket entity interactions.
 *
 * <p>Acquisition is deliberately non-blocking. Callers ask for a lock, and when they do not get it
 * they hand the work to the deferred queue instead of waiting. That keeps the tick free of
 * lock-ordering deadlocks: no thread ever blocks while holding another lock, so no cycle can form.
 *
 * <p>Stripes already held by the current thread are treated as acquired without touching the
 * lock, which makes the guards reentrant for free (vanilla code re-enters world mutation paths
 * constantly, e.g. a block update placing another block).
 */
public final class WorldLocks {
	/**
	 * Stripe key for the level wide mob spawn accounting. Spawn caps, spawn energy and the local mob
	 * counter are one blob of state shared by every spawning chunk, with no position attached, so
	 * colour waves cannot split them and they take the one deliberately blocking lock in the design.
	 */
	public static final long SPAWN_ACCOUNTING = -77_777L;

	private static final int STRIPE_COUNT = 1 << 14;
	private static final int STRIPE_MASK = STRIPE_COUNT - 1;

	private static final ReentrantLock[] STRIPES = new ReentrantLock[STRIPE_COUNT];
	private static final ThreadLocal<Holder> HELD = ThreadLocal.withInitial(Holder::new);

	static {
		for (int i = 0; i < STRIPE_COUNT; i++) {
			STRIPES[i] = new ReentrantLock();
		}
	}

	private WorldLocks() {
	}

	private static int stripeOf(long key) {
		// Spread both chunk coordinates (packed into the high/low halves) and small ints such as
		// entity ids across the stripe space.
		long h = key ^ (key >>> 21) ^ (key >>> 42);
		h *= 0x9E3779B97F4A7C15L;
		return (int) ((h ^ (h >>> 32)) & STRIPE_MASK);
	}

	/**
	 * Tries to take the stripe for {@code key}.
	 *
	 * @return true when the stripe is now conceptually held by this thread (possibly already held)
	 */
	public static boolean tryLock(long key) {
		int stripe = stripeOf(key);
		Holder holder = HELD.get();

		if (holder.contains(stripe)) {
			holder.push(Holder.ALREADY_HELD);
			return true;
		}

		if (STRIPES[stripe].tryLock()) {
			holder.push(stripe);
			return true;
		}

		return false;
	}

	/**
	 * Takes the stripe belonging to one shared object for the duration of a leaf section.
	 *
	 * <p>For the per dimension structures that have no position to colour by: a level's scheduled
	 * tick queues and a level's point of interest store. The stripe comes from the object's identity,
	 * so two dimensions never contend and neither do two stores of the same dimension. Outside
	 * parallel tick work this falls straight through, so sequential ticking pays nothing.
	 */
	public static void enterShared(Object owner) {
		if (TickEngine.sharesWork()) {
			lock(System.identityHashCode(owner));
		}
	}

	public static void leaveShared(Object owner) {
		if (TickEngine.sharesWork()) {
			unlock(System.identityHashCode(owner));
		}
	}

	/**
	 * Takes both stripes when two shared objects are touched at once, always in identity order so
	 * two threads working between the same pair in opposite directions cannot deadlock.
	 */
	public static void enterBothShared(Object first, Object second) {
		if (!TickEngine.sharesWork() || first == second) {
			return;
		}

		if (System.identityHashCode(first) <= System.identityHashCode(second)) {
			enterShared(first);
			enterShared(second);
		} else {
			enterShared(second);
			enterShared(first);
		}
	}

	public static void leaveBothShared(Object first, Object second) {
		if (!TickEngine.sharesWork() || first == second) {
			return;
		}

		if (System.identityHashCode(first) <= System.identityHashCode(second)) {
			leaveShared(second);
			leaveShared(first);
		} else {
			leaveShared(first);
			leaveShared(second);
		}
	}

	/** Blocks until the stripe is available. Only ever called for a leaf lock that holds nothing else. */
	public static void lock(long key) {
		int stripe = stripeOf(key);
		STRIPES[stripe].lock();
		HELD.get().push(stripe);
	}

	public static void unlock(long key) {
		int stripe = stripeOf(key);
		Holder holder = HELD.get();

		// Keep the thread's held stack in step so the leak guard at the end of a work unit can see
		// a blocking lock that unwound without reaching its return.
		if (holder.size > 0 && holder.data[holder.size - 1] == stripe) {
			holder.pop();
		}

		STRIPES[stripe].unlock();
	}

	/** Releases the last {@code count} successful {@link #tryLock(long)} calls, newest first. */
	public static void release(int count) {
		Holder holder = HELD.get();

		for (int i = 0; i < count; i++) {
			int stripe = holder.pop();

			if (stripe != Holder.ALREADY_HELD) {
				STRIPES[stripe].unlock();
			}
		}
	}

	/**
	 * Drops everything this thread took. Called at the end of every work unit so a vanilla code
	 * path that throws halfway through a guarded section cannot strand a stripe.
	 */
	public static void releaseAll() {
		release(HELD.get().size);
	}

	private static final class Holder {
		static final int ALREADY_HELD = -1;
		int[] data = new int[8];
		int size;

		boolean contains(int stripe) {
			for (int i = 0; i < this.size; i++) {
				if (this.data[i] == stripe) {
					return true;
				}
			}

			return false;
		}

		void push(int stripe) {
			if (this.size == this.data.length) {
				int[] grown = new int[this.size << 1];
				System.arraycopy(this.data, 0, grown, 0, this.size);
				this.data = grown;
			}

			this.data[this.size++] = stripe;
		}

		int pop() {
			return this.data[--this.size];
		}
	}
}
