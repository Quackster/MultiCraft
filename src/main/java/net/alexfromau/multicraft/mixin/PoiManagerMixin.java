package net.alexfromau.multicraft.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.alexfromau.multicraft.tick.PoiLocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.util.debug.DebugPoiInfo;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;

/**
 * The per dimension point of interest store.
 *
 * <p>{@code PoiManager} and its {@code SectionTracker} are reached from every entity and spawning
 * worker at once: village goals ask how far a section is from a village, villager goals take and
 * release tickets, and the level itself walks the same maps in {@code PoiManager.tick}. The distance
 * tracker's flood fill is the worst of them - its priority queue is a fastutil linked hash set that
 * rebuilds on removal while other workers are adding to it, which is how a server ended up throwing
 * index -1 out of {@code rehash}.
 *
 * <p>Each entry point therefore runs under the store's stripe; see {@link PoiLocks}. Queries that
 * return a stream are materialised under the stripe and handed back as a plain stream, because the
 * walking happens later in the caller, and the caller is another entity worker.
 */
@Mixin(PoiManager.class)
public abstract class PoiManagerMixin {
	/** The path the crash came in on: a mob's village check draining the tracker queue. */
	@WrapMethod(method = "sectionsToVillage")
	private int multicraft$sectionsToVillageLocked(final SectionPos sectionPos, final Operation<Integer> original) {
		PoiLocks.enter(this);
		try {
			return original.call(sectionPos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** The level's own pass over the dirty sections and the tracker queue. */
	@WrapMethod(method = "tick")
	private void multicraft$tickLocked(final BooleanSupplier haveTime, final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(haveTime);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** Any POI change, including a villager taking or releasing a ticket, feeds the tracker. */
	@WrapMethod(method = "setDirty")
	private void multicraft$setDirtyLocked(final long sectionPos, final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(sectionPos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** Unpacking a section registers its sources with the tracker. */
	@WrapMethod(method = "onSectionLoad(Lnet/minecraft/world/entity/ai/village/poi/PoiSection;J)V")
	private void multicraft$onSectionLoadLocked(final PoiSection section, final long sectionPos,
	                                            final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(section, sectionPos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	@WrapMethod(method = "add")
	private PoiRecord multicraft$addLocked(final BlockPos pos, final Holder<PoiType> type,
	                                       final Operation<PoiRecord> original) {
		PoiLocks.enter(this);
		try {
			return original.call(pos, type);
		} finally {
			PoiLocks.leave(this);
		}
	}

	@WrapMethod(method = "remove")
	private void multicraft$removeLocked(final BlockPos pos, final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(pos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** Taking a ticket writes the record and marks its section dirty. */
	@WrapMethod(method = "take")
	private Optional<BlockPos> multicraft$takeLocked(
		final Predicate<Holder<PoiType>> predicate, final BiPredicate<Holder<PoiType>, BlockPos> filter,
		final BlockPos center, final int radius, final Operation<Optional<BlockPos>> original
	) {
		PoiLocks.enter(this);
		try {
			return original.call(predicate, filter, center, radius);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** Releasing a ticket writes the record and marks its section dirty. */
	@WrapMethod(method = "release")
	private boolean multicraft$releaseLocked(final BlockPos pos, final Operation<Boolean> original) {
		PoiLocks.enter(this);
		try {
			return original.call(pos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	@WrapMethod(method = "exists")
	private boolean multicraft$existsLocked(final BlockPos pos, final Predicate<Holder<PoiType>> predicate,
	                                        final Operation<Boolean> original) {
		PoiLocks.enter(this);
		try {
			return original.call(pos, predicate);
		} finally {
			PoiLocks.leave(this);
		}
	}

	@WrapMethod(method = "getType")
	private Optional<Holder<PoiType>> multicraft$getTypeLocked(final BlockPos pos,
	                                                           final Operation<Optional<Holder<PoiType>>> original) {
		PoiLocks.enter(this);
		try {
			return original.call(pos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	@WrapMethod(method = "getDebugPoiInfo")
	private DebugPoiInfo multicraft$getDebugPoiInfoLocked(final BlockPos pos, final Operation<DebugPoiInfo> original) {
		PoiLocks.enter(this);
		try {
			return original.call(pos);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/**
	 * The source every ranged query is built on: {@code getInSquare}, {@code getInRange},
	 * {@code findAll}, {@code find}, {@code findClosest}, {@code getCountInRange} and
	 * {@code getRandom} all end up here, and so do the AI goals that walk the stream themselves. The
	 * records are collected under the stripe; walking a snapshot afterwards touches nothing shared.
	 */
	@WrapMethod(method = "getInChunk")
	private Stream<PoiRecord> multicraft$getInChunkLocked(
		final Predicate<Holder<PoiType>> predicate, final ChunkPos chunkPos, final PoiManager.Occupancy occupancy,
		final Operation<Stream<PoiRecord>> original
	) {
		List<PoiRecord> snapshot;

		PoiLocks.enter(this);
		try {
			snapshot = original.call(predicate, chunkPos, occupancy).toList();
		} finally {
			PoiLocks.leave(this);
		}

		return snapshot.stream();
	}

	/** Rewrites a section's records from the block section it was loaded from. */
	@WrapMethod(method = "checkConsistencyWithBlocks")
	private void multicraft$checkConsistencyLocked(final SectionPos sectionPos, final LevelChunkSection blockSection,
	                                               final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(sectionPos, blockSection);
		} finally {
			PoiLocks.leave(this);
		}
	}

	/** Portal travel loads the POI sections around the destination as it searches for a portal. */
	@WrapMethod(method = "ensureLoadedAndValid")
	private void multicraft$ensureLoadedLocked(final LevelReader reader, final BlockPos center, final int radius,
	                                           final Operation<Void> original) {
		PoiLocks.enter(this);
		try {
			original.call(reader, center, radius);
		} finally {
			PoiLocks.leave(this);
		}
	}
}
