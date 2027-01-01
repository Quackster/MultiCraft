package net.alexfromau.multicraft.tick;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToLongFunction;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.engine.WorkUnit;
import net.minecraft.world.level.ChunkPos;

/**
 * Turns each of vanilla's sequential tick loops into colour waved batches.
 *
 * <p>Every loop in the tick pipeline has the same shape: walk a list of things that each belong to
 * a chunk, and run vanilla's body for that thing. This class takes that shape once, partitions it,
 * and hands the waves to the tick engine. The bodies come in as callbacks from the mixins, so the
 * code that actually runs is vanilla's own, unmodified.
 */
public final class ParallelPhases {
	private ParallelPhases() {
	}

	/** Vanilla body of a work unit, already bound to whatever private method the mixin wrapped. */
	public interface Body<T> {
		void run(T item) throws Throwable;
	}

	/** Runs the body for items outside any parallel context, on the calling thread. */
	public static <T> void runSerial(LevelState state, List<T> items, Body<T> body) {
		for (T item : items) {
			try {
				body.run(item);
			} catch (Throwable t) {
				throw new TickEngine.TickPhaseFailure("serial", t);
			}
		}
	}

	/**
	 * Partitions {@code items} by chunk, groups chunks into the nine colour waves plus a trailing
	 * serial wave, and runs each wave as one parallel batch.
	 *
	 * @param halo how many chunks around an item's own chunk the body is allowed to touch
	 */
	public static <T> void runWaves(
		LevelState state,
		Phase phase,
		List<T> items,
		ToLongFunction<T> chunkPosOf,
		int halo,
		Body<T> body
	) {
		if (items.isEmpty()) {
			return;
		}

		TickEngine engine = MultiCraftMod.engine();
		Long2ObjectOpenHashMap<ArrayList<T>> buckets = new Long2ObjectOpenHashMap<>(Math.max(16, items.size() / 4));
		buckets.defaultReturnValue(null);

		for (T item : items) {
			long key = chunkPosOf.applyAsLong(item);
			ArrayList<T> bucket = buckets.get(key);

			if (bucket == null) {
				bucket = new ArrayList<>(4);
				buckets.put(key, bucket);
			}

			bucket.add(item);
		}

		@SuppressWarnings("unchecked")
		ArrayList<Bucket<T>>[] waveBuckets = new ArrayList[ChunkWaves.WAVE_COUNT + 1];

		for (int i = 0; i < waveBuckets.length; i++) {
			waveBuckets[i] = new ArrayList<>();
		}

		for (ArrayList<T> bucket : buckets.values()) {
			int minCX = Integer.MAX_VALUE;
			int maxCX = Integer.MIN_VALUE;
			int minCZ = Integer.MAX_VALUE;
			int maxCZ = Integer.MIN_VALUE;

			for (T item : bucket) {
				long key = chunkPosOf.applyAsLong(item);
				int cx = ChunkPos.getX(key);
				int cz = ChunkPos.getZ(key);
				minCX = Math.min(minCX, cx);
				maxCX = Math.max(maxCX, cx);
				minCZ = Math.min(minCZ, cz);
				maxCZ = Math.max(maxCZ, cz);
			}

			int wave = ChunkWaves.spansSingleChunk(minCX, maxCX, minCZ, maxCZ)
				? ChunkWaves.waveOf(minCX, minCZ)
				: ChunkWaves.SERIAL_WAVE;

			waveBuckets[wave].add(new Bucket<>(bucket, minCX, maxCX, minCZ, maxCZ));
		}

		items.clear();

		int parallelWaves = 0;

		for (int wave = 0; wave < ChunkWaves.WAVE_COUNT; wave++) {
			ArrayList<Bucket<T>> waveList = waveBuckets[wave];

			if (waveList.isEmpty()) {
				continue;
			}

			List<WorkUnit> units = new ArrayList<>(waveList.size());

			for (Bucket<T> bucket : waveList) {
				units.add(unit(state, phase, bucket, halo, body));
			}

			if (units.size() == 1) {
				// A wave with a single bucket gains nothing from the engine; run it right here.
				try {
					units.get(0).run();
				} catch (Throwable t) {
					throw new TickEngine.TickPhaseFailure(phase.name(), t);
				}
			} else {
				parallelWaves++;
				engine.dispatch(phase.name() + "-w" + wave, units);
			}

			state.flushBarriers();
		}

		// Buckets that straddle chunk borders tick last, alone, on the server thread.
		for (Bucket<T> bucket : waveBuckets[ChunkWaves.SERIAL_WAVE]) {
			state.serialRetries += bucket.size();

			try {
				runBucket(state, phase, bucket, halo, body);
			} catch (Throwable t) {
				throw new TickEngine.TickPhaseFailure(phase.name() + "-serial", t);
			}

			state.flushBarriers();
		}

		if (parallelWaves > 0) {
			state.endPhase();
		}
	}

	private static <T> WorkUnit unit(LevelState state, Phase phase, Bucket<T> bucket, int halo, Body<T> body) {
		return () -> runBucket(state, phase, bucket, halo, body);
	}

	private static <T> void runBucket(LevelState state, Phase phase, Bucket<T> bucket, int halo, Body<T> body)
		throws Throwable {
		TickContext context = TickContext.get();
		context.enter(state, phase, bucket.minCX, bucket.maxCX, bucket.minCZ, bucket.maxCZ, halo);

		try {
			for (T item : bucket) {
				body.run(item);
			}
		} finally {
			context.exit();

			// Leak guard: a vanilla path that unwinds halfway through a guarded section must never
			// strand a stripe, or the next wave waits on a lock nobody holds.
			net.alexfromau.multicraft.engine.WorldLocks.releaseAll();

			// The context is shared by this thread, so hand the queued items over rather than
			// closing over the collections themselves.
			if (!context.deferred.isEmpty()) {
				int slot = TickEngine.currentSlot();

				for (Runnable action : context.deferred) {
					state.defer(slot, action);
				}

				context.deferred.clear();
			}

			if (!context.pendingIndexSync.isEmpty()) {
				state.pendingIndexSync.addAll(context.pendingIndexSync);
				context.pendingIndexSync.clear();
			}

			state.foreignReads += context.foreignReads;
			context.foreignReads = 0;
		}
	}

	private static final class Bucket<T> extends ArrayList<T> {
		final int minCX;
		final int maxCX;
		final int minCZ;
		final int maxCZ;

		Bucket(List<T> items, int minCX, int maxCX, int minCZ, int maxCZ) {
			super(items);
			this.minCX = minCX;
			this.maxCX = maxCX;
			this.minCZ = minCZ;
			this.maxCZ = maxCZ;
		}
	}
}
