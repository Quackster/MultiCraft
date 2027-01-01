package net.alexfromau.multicraft.cache;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/**
 * Our own chunk handle cache.
 *
 * <p>Vanilla reaches a ticking chunk through a holder map and then through a
 * {@code CompletableFuture} on that holder, and {@code ServerChunkCache.getChunk} funnels every
 * lookup from a thread that is not the server thread back onto the server thread and waits for it.
 * While a dimension is spread over workers that wait is a deadlock, so this cache is what the
 * workers read instead: the answer is frozen once per tick into a primitive key map that any number
 * of threads can read without synchronisation.
 *
 * <p>Publication is copy on write. A new map is filled and only then handed over with one volatile
 * write, so a worker either sees the whole of last tick's map or none of it, never a map that
 * another thread is mid-way through rebuilding. The map a worker is holding is never mutated
 * underneath it, it is simply dropped when the next one takes over.
 *
 * <p>A tiny direct mapped memo sits in front of it: ticking an entity samples the same two or three
 * chunks over and over, and the memo turns that into an array read. Each memo slot is a single
 * reference holding key and chunk together, so a reader can never pair one thread's key with
 * another thread's chunk.
 *
 * <p>Memory is spent deliberately: one map sized to the loaded view plus a small memo table per
 * level, rebuilt once a tick rather than synchronised on every access.
 */
public final class ChunkIndex {
	private static final int MEMO_BITS = 8;
	private static final int MEMO_SIZE = 1 << MEMO_BITS;
	private static final int MEMO_MASK = MEMO_SIZE - 1;

	private static final Long2ObjectOpenHashMap<LevelChunk> EMPTY_MAP = new Long2ObjectOpenHashMap<>(1);

	static {
		EMPTY_MAP.defaultReturnValue(null);
	}

	private volatile Long2ObjectOpenHashMap<LevelChunk> byKey = EMPTY_MAP;
	private final Entry[] memo = new Entry[MEMO_SIZE];
	private volatile boolean ready;
	private volatile int size;

	/** Cached so the stand-in chunk for a missing lookup does not hit the registry every time. */
	private volatile @Nullable Holder<Biome> defaultBiome;

	/**
	 * Rebuilds the index. Must run on the thread that owns the dimension between phases.
	 *
	 * <p>Every holder that has a full chunk is indexed, ticking or not, because that is what
	 * {@code ServerChunkCache.getChunkNow} answers with: the holder map carries every chunk at
	 * {@code FullChunkStatus.FULL} or better, and vanilla hands out whichever of them has one.
	 * Taking only {@code getTickingChunk()} left the outer loaded ring out of the cache, so a read
	 * into the chunk just past the ticking range came back as void, or null, on a worker where the
	 * server thread would have got the real blocks. Nothing ticks in that ring, but the haloes of
	 * its neighbours, entity pathfinding, item transport and game event dispatch all reach into it.
	 */
	public void build(Iterable<ChunkHolder> holders) {
		Long2ObjectOpenHashMap<LevelChunk> next = new Long2ObjectOpenHashMap<>(Math.max(512, this.size * 2));
		next.defaultReturnValue(null);

		for (ChunkHolder holder : holders) {
			if (holder.getChunkIfPresent(ChunkStatus.FULL) instanceof LevelChunk chunk) {
				next.put(chunk.getPos().pack(), chunk);
			}
		}

		this.size = next.size();
		// The volatile write is the publish barrier: everything put above is visible to any thread
		// that sees the new map.
		this.byKey = next;
		this.ready = true;
		java.util.Arrays.fill(this.memo, null);
	}

	public void clear() {
		this.ready = false;
		this.byKey = EMPTY_MAP;
		this.size = 0;
		java.util.Arrays.fill(this.memo, null);
	}

	public boolean isReady() {
		return this.ready;
	}

	public int size() {
		return this.size;
	}

	/**
	 * Answers a chunk lookup on behalf of a worker thread.
	 *
	 * <p>This exists so that vanilla code reached from a ticking entity or chunk never falls through
	 * to {@code ServerChunkCache.getChunk}, which would hand the lookup to the server thread and
	 * block; the server thread is parked on the very barrier waiting for this thread, so blocking
	 * there stops the server dead. A chunk the index does not know about is answered the way vanilla
	 * answers "outside the loaded world" rather than by generating anything.
	 */
	public ChunkAccess serve(Level level, int chunkX, int chunkZ, boolean create) {
		LevelChunk chunk = this.ready ? lookup(ChunkPos.pack(chunkX, chunkZ)) : null;

		if (chunk != null) {
			return chunk;
		}

		if (!create) {
			return null;
		}

		return missing(level, chunkX, chunkZ);
	}

	/** Lock free read path used by worker threads. */
	@Nullable
	public LevelChunk lookup(long packedChunkPos) {
		int slot = index(packedChunkPos);
		Entry entry = this.memo[slot];

		if (entry != null && entry.key == packedChunkPos) {
			return entry.chunk;
		}

		LevelChunk chunk = this.byKey.get(packedChunkPos);

		if (chunk != null) {
			this.memo[slot] = new Entry(packedChunkPos, chunk);
		}

		return chunk;
	}

	@Nullable
	public LevelChunk lookup(int chunkX, int chunkZ) {
		return lookup(ChunkPos.pack(chunkX, chunkZ));
	}

	/**
	 * The stand-in for a chunk vanilla would have generated on the spot. Ticking code is not allowed
	 * to make new chunks appear while a dimension is spread over threads, and this is the same
	 * answer vanilla gives when something asks for a position outside the world: solid void, one
	 * plain biome, nothing to tick.
	 */
	private ChunkAccess missing(Level level, int chunkX, int chunkZ) {
		long key = ChunkPos.pack(chunkX, chunkZ);
		int slot = index(key);
		Entry entry = this.memo[slot];

		if (entry != null && entry.key == key && entry.chunk instanceof EmptyLevelChunk empty) {
			return empty;
		}

		EmptyLevelChunk empty = new EmptyLevelChunk(level, new ChunkPos(chunkX, chunkZ), this.defaultBiome(level));
		this.memo[slot] = new Entry(key, empty);
		return empty;
	}

	private Holder<Biome> defaultBiome(Level level) {
		Holder<Biome> biome = this.defaultBiome;

		if (biome == null) {
			biome = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
			this.defaultBiome = biome;
		}

		return biome;
	}

	private static int index(long key) {
		long h = key * 0x9E3779B97F4A7C15L;
		return (int) ((h ^ (h >>> 32)) & MEMO_MASK);
	}

	/** Key and chunk travel together so a memo hit can never be torn. */
	private record Entry(long key, LevelChunk chunk) {
	}
}
