package net.alexfromau.multicraft.mixin;

import java.util.List;
import java.util.Queue;
import java.util.Set;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The three queues {@code LevelTicks} keeps for one tick, which the parallel scheduler has to keep
 * consistent while it moves the work off the server thread.
 */
@Mixin(LevelTicks.class)
public interface LevelTicksAccessor<T> {
	@Accessor("toRunThisTick")
	Queue<ScheduledTick<T>> multicraft$toRunThisTick();

	@Accessor("alreadyRunThisTick")
	List<ScheduledTick<T>> multicraft$alreadyRunThisTick();

	@Accessor("toRunThisTickSet")
	Set<ScheduledTick<?>> multicraft$toRunThisTickSet();
}
