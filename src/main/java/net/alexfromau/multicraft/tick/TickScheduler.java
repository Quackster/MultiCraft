package net.alexfromau.multicraft.tick;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.alexfromau.multicraft.MultiCraftConfig;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.mixin.ChunkMapAccessor;
import net.alexfromau.multicraft.access.MixinAccess;
import net.alexfromau.multicraft.mixin.ServerChunkCacheAccessor;
import net.alexfromau.multicraft.mixin.ServerLevelAccessor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.ticks.ScheduledTick;

/**
 * Entry points the mixins call, one per vanilla tick loop.
 *
 * <p>Each entry point either hands the loop to the wave scheduler or, when the subsystem is
 * disabled, runs vanilla's own body inline so turning a phase off costs nothing beyond the check.
 */
public final class TickScheduler {
	private TickScheduler() {
	}

	public interface ChunkBody {
		void run(LevelChunk chunk, int tickSpeed) throws Throwable;
	}

	/** The frozen chunk cache, and the frozen entity cache when the phase needs entity queries. */
	public static void ensureIndex(LevelState state, boolean withEntities) {
		long gameTime = state.level.getGameTime();

		if (state.tickId == gameTime && state.chunkIndex.isReady()
			&& (!withEntities || state.entityIndex.isReady())) {
			return;
		}

		boolean keepTickId = state.tickId == gameTime;
		boolean keepEntities = keepTickId && state.entityIndex.isReady();

		if (!keepTickId) {
			state.beginTick(gameTime);
		} else if (!keepEntities) {
			state.chunkIndex.clear();
		}

		var chunkMap = ((ServerChunkCacheAccessor) state.level.getChunkSource()).multicraft$chunkMap();
		state.chunkIndex.build(((ChunkMapAccessor) chunkMap).multicraft$visibleChunkMap().values());

		if (withEntities && !keepEntities) {
			state.entityIndex.build(MixinAccess.sectionsOf(((ServerLevelAccessor) state.level).multicraft$entityManager()));
		}
	}

	/**
	 * Replaces the body of {@code EntityTickList.forEach}: the entity loop of a level.
	 *
	 * <p>The consumer passed in is vanilla's own lambda from {@code ServerLevel.tick}, so despawn
	 * checks, the entity ticking range test, riding cleanup and the crash guard all still run,
	 * unchanged, just on whichever thread claimed the bucket.
	 */
	public static void entityTick(LevelState state, List<Entity> snapshot, Consumer<Entity> vanilla) {
		MultiCraftConfig config = MultiCraftMod.config();

		if (!config.enabled || !config.parallelEntities || MultiCraftMod.engine().slotCount() <= 1) {
			for (Entity entity : snapshot) {
				vanilla.accept(entity);
			}

			return;
		}

		ensureIndex(state, true);
		state.entitiesTicked += snapshot.size();

		EntityGroups groups = state.groups;
		groups.reset(snapshot);

		for (Entity entity : snapshot) {
			groups.link(entity);
		}

		// Bucket by group so a vehicle and its riders always tick on one thread, then merge groups
		// that live in the same chunk: same chunk means same colour, so merging cannot overlap.
		Int2ObjectOpenHashMap<Group> byRoot = new Int2ObjectOpenHashMap<>();
		byRoot.defaultReturnValue(null);

		for (Entity entity : snapshot) {
			int root = groups.find(entity.getId());
			Group group = byRoot.get(root);

			if (group == null) {
				group = new Group();
				byRoot.put(root, group);
			}

			int cx = entity.getBlockX() >> 4;
			int cz = entity.getBlockZ() >> 4;

			if (group.items.isEmpty()) {
				group.minCX = group.maxCX = cx;
				group.minCZ = group.maxCZ = cz;
			} else {
				group.minCX = Math.min(group.minCX, cx);
				group.maxCX = Math.max(group.maxCX, cx);
				group.minCZ = Math.min(group.minCZ, cz);
				group.maxCZ = Math.max(group.maxCZ, cz);
			}

			group.items.add(entity);
		}

		List<Entity> parallel = new ArrayList<>(snapshot.size());
		List<Entity> straddling = new ArrayList<>(4);

		for (Int2ObjectMap.Entry<Group> entry : byRoot.int2ObjectEntrySet()) {
			Group group = entry.getValue();

			if (ChunkWaves.spansSingleChunk(group.minCX, group.maxCX, group.minCZ, group.maxCZ)) {
				parallel.addAll(group.items);
			} else {
				straddling.addAll(group.items);
			}
		}

		// Groups that straddle a chunk border have no colour, so they tick alone afterwards.
		ParallelPhases.runWaves(
			state, Phase.ENTITIES, parallel, TickScheduler::chunkKeyOf, 1, vanilla::accept
		);

		if (!straddling.isEmpty()) {
			state.serialRetries += straddling.size();
			ParallelPhases.runSerial(state, straddling, vanilla::accept);
		}

		state.flushBarriers();
	}

	public static void chunkTick(LevelState state, List<LevelChunk> chunks, int tickSpeed, ChunkBody body) {
		MultiCraftConfig config = MultiCraftMod.config();

		if (!config.enabled || !config.parallelChunkTicks || MultiCraftMod.engine().slotCount() <= 1) {
			for (LevelChunk chunk : chunks) {
				try {
					body.run(chunk, tickSpeed);
				} catch (Throwable t) {
					throw new net.alexfromau.multicraft.engine.TickEngine.TickPhaseFailure("CHUNK_TICKS", t);
				}
			}

			return;
		}

		// The entity index is built here too even though chunk ticking does not iterate entities:
		// a random tick can ask "what is near this block" (trampling, trampled farmland, a cactus
		// pushing an entity out), and answering that from vanilla's live sections while another
		// thread is in the same section is a data race on the lazy per class cache.
		ensureIndex(state, true);
		state.chunksTicked += chunks.size();
		ParallelPhases.runWaves(state, Phase.CHUNK_TICKS, chunks, chunk -> chunk.getPos().pack(), 1,
			chunk -> body.run(chunk, tickSpeed));
	}

	public static void blockEntityTick(LevelState state, List<TickingBlockEntity> tickers,
	                                   ParallelPhases.Body<TickingBlockEntity> body) {
		MultiCraftConfig config = MultiCraftMod.config();

		if (!config.enabled || !config.parallelBlockEntities || MultiCraftMod.engine().slotCount() <= 1) {
			ParallelPhases.runSerial(state, tickers, body);
			return;
		}

		ensureIndex(state, true);
		state.blockEntitiesTicked += tickers.size();
		ParallelPhases.runWaves(state, Phase.BLOCK_ENTITIES, tickers,
			ticker -> ChunkPos.pack(ticker.getPos().getX() >> 4, ticker.getPos().getZ() >> 4), 1, body);
	}

	public static <T> void scheduledTicks(LevelState state, List<ScheduledTick<T>> ticks,
	                                      ParallelPhases.Body<ScheduledTick<T>> body) {
		MultiCraftConfig config = MultiCraftMod.config();

		if (!config.enabled || !config.parallelScheduledTicks || MultiCraftMod.engine().slotCount() <= 1) {
			ParallelPhases.runSerial(state, ticks, body);
			return;
		}

		ensureIndex(state, true);
		state.scheduledTicksRun += ticks.size();
		ParallelPhases.runWaves(state, Phase.SCHEDULED_TICKS, ticks,
			tick -> ChunkPos.pack(tick.pos().getX() >> 4, tick.pos().getZ() >> 4), 1, body);
	}

	public static void spawnTick(LevelState state, List<LevelChunk> chunks, int tickSpeed, ChunkBody body) {
		MultiCraftConfig config = MultiCraftMod.config();

		if (!config.enabled || !config.parallelSpawning || MultiCraftMod.engine().slotCount() <= 1) {
			for (LevelChunk chunk : chunks) {
				try {
					body.run(chunk, tickSpeed);
				} catch (Throwable t) {
					throw new net.alexfromau.multicraft.engine.TickEngine.TickPhaseFailure("SPAWNING", t);
				}
			}

			return;
		}

		ensureIndex(state, true);
		state.spawnChunksTicked += chunks.size();
		ParallelPhases.runWaves(state, Phase.SPAWNING, chunks, chunk -> chunk.getPos().pack(), 1,
			chunk -> body.run(chunk, tickSpeed));
	}

	private static long chunkKeyOf(Entity entity) {
		return ChunkPos.pack(entity.getBlockX() >> 4, entity.getBlockZ() >> 4);
	}

	private static final class Group {
		final List<Entity> items = new ArrayList<>(2);
		int minCX;
		int maxCX;
		int minCZ;
		int maxCZ;
	}

	/** Resets per level scratch state that must not survive a world unload. */
	public static void discard(LevelState state) {
		state.chunkIndex.clear();
		state.entityIndex.clear();
	}
}
