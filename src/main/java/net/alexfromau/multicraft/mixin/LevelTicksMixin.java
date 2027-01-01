package net.alexfromau.multicraft.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.TickContext;
import net.alexfromau.multicraft.tick.TickQueueLocks;
import net.alexfromau.multicraft.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The deferred block and fluid tick queues.
 *
 * <p>{@code LevelTicks.tick} collects everything due this tick into one queue and then walks it.
 * Wrapping the walk gives a list with a fixed membership, which is what the scheduler needs: the
 * queue itself is never touched from a worker, so vanilla's own truncation, container bookkeeping
 * and dedup set all still behave.
 *
 * <p>The two side tables are updated up front, on the server thread, exactly as vanilla does one at
 * a time while walking: every collected tick is marked as run, and dropped from the dedup set so a
 * tick scheduled again during the run is still allowed through.
 *
 * <p>Those tables are also the one piece of a level that is not partitioned by chunk: the maps are
 * keyed by chunk position but shared by every chunk a wave ticks, so a block that schedules a tick
 * writes state another worker in the same wave is writing too. Everything that touches them runs
 * under the queue's stripe instead, including the level's own collect and cleanup; see
 * {@link TickQueueLocks}.
 */
@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> {
	@WrapOperation(
		method = "tick(JILjava/util/function/BiConsumer;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/ticks/LevelTicks;runCollectedTicks(Ljava/util/function/BiConsumer;)V")
	)
	private void multicraft$parallelRun(
		final LevelTicks<T> self, final BiConsumer<BlockPos, T> output, final Operation<Void> original
	) {
		LevelState state = TickContext.get().tickingState();
		LevelTicksAccessor<T> access = (LevelTicksAccessor<T>) (Object) this;
		List<ScheduledTick<T>> pending = new ArrayList<>(access.multicraft$toRunThisTick());

		if (state == null || pending.size() < 2 || !MultiCraftMod.config().parallelScheduledTicks) {
			original.call(self, output);
			return;
		}

		access.multicraft$toRunThisTick().clear();
		access.multicraft$alreadyRunThisTick().addAll(pending);

		if (!access.multicraft$toRunThisTickSet().isEmpty()) {
			access.multicraft$toRunThisTickSet().removeAll(pending);
		}

		TickScheduler.scheduledTicks(state, pending, tick -> output.accept(tick.pos(), tick.type()));
	}

	/** Collecting walks the per container due time map, so no worker may write to it meanwhile. */
	@WrapMethod(method = "collectTicks")
	private void multicraft$collectLocked(final long currentTick, final int maxTicks, final ProfilerFiller profiler,
	                                      final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call(currentTick, maxTicks, profiler);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	/** The cleanup clears the very containers and dedup set a worker would be racing against. */
	@WrapMethod(method = "cleanupAfterTick")
	private void multicraft$cleanupLocked(final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call();
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	/** The one write path a worker takes: a block tick arming the next one. */
	@WrapMethod(method = "schedule")
	private void multicraft$scheduleLocked(final ScheduledTick<T> tick, final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call(tick);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	@WrapMethod(method = "addContainer")
	private void multicraft$addContainerLocked(final ChunkPos pos, final LevelChunkTicks<T> container,
	                                           final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call(pos, container);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	@WrapMethod(method = "removeContainer")
	private void multicraft$removeContainerLocked(final ChunkPos pos, final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call(pos);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	@WrapMethod(method = "hasScheduledTick")
	private boolean multicraft$hasScheduledTickLocked(final BlockPos pos, final Object block,
	                                                  final Operation<Boolean> original) {
		TickQueueLocks.enter(this);
		try {
			return original.call(pos, block);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	/** Also rebuilds the dedup set, which is only sound while nobody else is reading it. */
	@WrapMethod(method = "willTickThisTick")
	private boolean multicraft$willTickThisTickLocked(final BlockPos pos, final Object type,
	                                                  final Operation<Boolean> original) {
		TickQueueLocks.enter(this);
		try {
			return original.call(pos, type);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	@WrapMethod(method = "clearArea")
	private void multicraft$clearAreaLocked(final BoundingBox area, final Operation<Void> original) {
		TickQueueLocks.enter(this);
		try {
			original.call(area);
		} finally {
			TickQueueLocks.leave(this);
		}
	}

	@WrapMethod(method = "copyAreaFrom")
	private void multicraft$copyAreaFromLocked(final LevelTicks<T> source, final BoundingBox area, final Vec3i offset,
	                                           final Operation<Void> original) {
		TickQueueLocks.enterBoth(this, source);
		try {
			original.call(source, area, offset);
		} finally {
			TickQueueLocks.leaveBoth(this, source);
		}
	}

	@WrapMethod(method = "count")
	private int multicraft$countLocked(final Operation<Integer> original) {
		TickQueueLocks.enter(this);
		try {
			return original.call();
		} finally {
			TickQueueLocks.leave(this);
		}
	}
}
