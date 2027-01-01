package net.alexfromau.multicraft.tick;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.alexfromau.multicraft.cache.ChunkIndex;
import net.alexfromau.multicraft.cache.ChunkSnapshots;
import net.alexfromau.multicraft.cache.EntityIndex;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Everything MultiCraft keeps per dimension: the frozen caches a phase runs against, the deferred
 * queues that carry work back to the server thread, and the counters behind {@code /multicraft}.
 */
public final class LevelState {
	/**
	 * Deferred work is sharded by worker slot so a barrier does not make every thread's queue
	 * contend, and so replaying one slot's work cannot disturb another's.
	 */
	private static final int SLOT_CAPACITY = 64;

	public final ServerLevel level;
	public final ChunkIndex chunkIndex = new ChunkIndex();
	public final EntityIndex entityIndex = new EntityIndex();
	public final ChunkSnapshots snapshots = new ChunkSnapshots();

	/** Groups vehicles, riders and leashed mobs into one indivisible bucket. */
	public final EntityGroups groups = new EntityGroups();

	/** Section edits parked by worker threads, replayed on the server thread at the barrier. */
	public final ConcurrentLinkedQueue<IndexSyncable> pendingIndexSync = new ConcurrentLinkedQueue<>();

	// The shuffled spawning candidates captured for this tick. Vanilla walks them one at a time, so
	// the whole batch is taken on the first call, dispatched, and the rest of the loop is skipped.
	public final List<LevelChunk> spawnBatch = new ArrayList<>(256);

	/** True once this tick's spawning batch has been spread over the engine. */
	public boolean spawnDispatched;

	/** The game time the caches were built for, so they are rebuilt at most once a tick. */
	public long tickId = Long.MIN_VALUE;

	// Counters surfaced by the debug command and the metrics line.
	public long entitiesTicked;
	public long chunksTicked;
	public long blockEntitiesTicked;
	public long scheduledTicksRun;
	public long spawnChunksTicked;
	public long deferredOps;
	public long inlineGuardHits;
	public long serialRetries;
	public long foreignReads;

	/** Times an entity query inside a phase had to walk vanilla's live sections, which it should not. */
	public long queryFallbacks;

	/** Times a thread inside parallel work reached vanilla's main-thread chunk lookup. Must stay 0. */
	public long funnelBypasses;

	@SuppressWarnings("unchecked")
	private final ArrayList<Runnable>[] deferredBySlot = new ArrayList[SLOT_CAPACITY];

	public LevelState(ServerLevel level) {
		this.level = level;

		for (int i = 0; i < SLOT_CAPACITY; i++) {
			this.deferredBySlot[i] = new ArrayList<>(8);
		}
	}

	public void defer(int slot, Runnable action) {
		this.deferredBySlot[slot % SLOT_CAPACITY].add(action);
		this.deferredOps++;
	}

	/** Replays parked entity section edits. Cheap: usually a handful of movers per wave. */
	public void runIndexSync() {
		IndexSyncable target;

		while ((target = this.pendingIndexSync.poll()) != null) {
			target.multicraft$replayIndex();
		}
	}

	public void runDeferred() {
		for (int slot = 0; slot < SLOT_CAPACITY; slot++) {
			ArrayList<Runnable> queue = this.deferredBySlot[slot];

			if (queue.isEmpty()) {
				continue;
			}

			// Deferred work may itself defer more work, so drain until quiet.
			for (int pass = 0; pass < 32 && !queue.isEmpty(); pass++) {
				ArrayList<Runnable> batch = new ArrayList<>(queue);
				queue.clear();

				for (Runnable action : batch) {
					action.run();
				}
			}
		}
	}

	public boolean hasDeferred() {
		for (int slot = 0; slot < SLOT_CAPACITY; slot++) {
			if (!this.deferredBySlot[slot].isEmpty()) {
				return true;
			}
		}

		return false;
	}

	public void beginTick(long tickId) {
		this.tickId = tickId;
		this.chunkIndex.clear();
		this.entityIndex.clear();
		this.snapshots.endPhase();
	}

	public void endPhase() {
		this.snapshots.endPhase();
	}

	/** Everything the barriers owe the world, in one call. */
	public void flushBarriers() {
		this.runIndexSync();
		this.runDeferred();
	}
}
