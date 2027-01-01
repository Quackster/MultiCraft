package net.alexfromau.multicraft.tick;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;

/**
 * Per-thread bookkeeping for the work unit a thread is currently executing.
 *
 * <p>The heart of the design is the {@code envelope}: the inclusive chunk rectangle a unit is
 * allowed to touch. Work is partitioned so that no two units running at the same time have
 * overlapping envelopes, which makes everything inside the envelope safe to touch without locks.
 * Anything a unit tries to do outside its envelope has to be guarded or deferred, and this context
 * is what those guards consult.
 */
public final class TickContext {
	private static final int MAX_DEPTH = 8;
	private static final ThreadLocal<TickContext> TLS = ThreadLocal.withInitial(TickContext::new);

	private final Phase[] phaseStack = new Phase[MAX_DEPTH];
	private final int[] boundsStack = new int[MAX_DEPTH * 4];
	private int depth;

	private Phase phase = Phase.NONE;
	private LevelState state;
	private LevelState tickingState;
	private int minCX;
	private int maxCX;
	private int minCZ;
	private int maxCZ;

	/** Mutations this thread could not perform inline; replayed serially at the phase barrier. */
	public final ArrayList<Runnable> deferred = new ArrayList<>();

	/**
	 * Entity section edits skipped while this unit ran. Identity keyed, so an entity that walks
	 * six sections in one bucket is replayed once instead of six times.
	 */
	public final ReferenceOpenHashSet<IndexSyncable> pendingIndexSync = new ReferenceOpenHashSet<>();
	public long deferredOps;
	public long foreignReads;

	public static TickContext get() {
		return TLS.get();
	}

	/** True when the calling thread is executing parallel tick work. */
	public static boolean active() {
		return get().phase != Phase.NONE;
	}

	public static Phase currentPhase() {
		return get().phase;
	}

	public Phase phase() {
		return this.phase;
	}

	/** Marks the start and end of one {@code ServerLevel.tick}, on whichever thread runs it. */
	public void beginLevel(LevelState state) {
		this.tickingState = state;
	}

	public void endLevel() {
		this.tickingState = null;
	}

	/** The level this thread is ticking, set for the whole level tick, not just a work unit. */
	public LevelState tickingState() {
		return this.tickingState;
	}

	public LevelState state() {
		return this.state;
	}

	public void enter(LevelState state, Phase newPhase, int minCX, int maxCX, int minCZ, int maxCZ, int halo) {
		if (this.depth == MAX_DEPTH) {
			throw new IllegalStateException("Tick context nesting too deep");
		}

		int base = this.depth * 4;
		this.phaseStack[this.depth] = this.phase;
		this.boundsStack[base] = this.minCX;
		this.boundsStack[base + 1] = this.maxCX;
		this.boundsStack[base + 2] = this.minCZ;
		this.boundsStack[base + 3] = this.maxCZ;
		this.depth++;

		this.state = state;
		this.phase = newPhase;
		this.minCX = minCX - halo;
		this.maxCX = maxCX + halo;
		this.minCZ = minCZ - halo;
		this.maxCZ = maxCZ + halo;
	}

	public void exit() {
		if (this.depth == 0) {
			throw new IllegalStateException("Tick context exit without enter");
		}

		this.depth--;
		int base = this.depth * 4;
		this.phase = this.phaseStack[this.depth];
		this.phaseStack[this.depth] = null;
		this.minCX = this.boundsStack[base];
		this.maxCX = this.boundsStack[base + 1];
		this.minCZ = this.boundsStack[base + 2];
		this.maxCZ = this.boundsStack[base + 3];

		if (this.depth == 0) {
			this.state = null;
		}
	}

	public boolean coversChunk(int chunkX, int chunkZ) {
		return chunkX >= this.minCX && chunkX <= this.maxCX && chunkZ >= this.minCZ && chunkZ <= this.maxCZ;
	}

	public boolean coversBlock(int x, int z) {
		return coversChunk(x >> 4, z >> 4);
	}

	public boolean covers(BlockPos pos) {
		return coversBlock(pos.getX(), pos.getZ());
	}

	public boolean coversEntity(Entity entity) {
		return coversBlock(entity.getBlockX(), entity.getBlockZ());
	}

	public void defer(Runnable action) {
		this.deferred.add(action);
		this.deferredOps++;
	}
}
