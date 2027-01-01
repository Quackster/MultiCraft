package net.alexfromau.multicraft.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.TickContext;
import net.alexfromau.multicraft.tick.TickScheduler;
import net.minecraft.core.BlockPos;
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
}
