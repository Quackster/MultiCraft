package net.alexfromau.multicraft.mixin;

import java.util.function.BooleanSupplier;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.LevelStateHolder;
import net.alexfromau.multicraft.tick.ScheduledEventsHost;
import net.alexfromau.multicraft.tick.TickContext;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Publishes the per dimension state and marks which level this thread is ticking, which is how the
 * loop mixins find the caches without threading a level reference through vanilla's call chain.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin implements LevelStateHolder, ScheduledEventsHost {
	@Unique
	@Nullable
	private LevelState multicraft$state;

	/** True once this tick's scheduled event queue was ticked early on the server thread. */
	@Unique
	private volatile boolean multicraft$scheduledEventsTicked;

	/** True while the early call itself runs, which must not be cancelled by the skip below. */
	@Unique
	private boolean multicraft$runningScheduledEvents;

	@Shadow
	protected abstract void tickTime();

	@Override
	@Nullable
	public LevelState multicraft$state() {
		return this.multicraft$state;
	}

	@Override
	public void multicraft$setState(@Nullable LevelState state) {
		this.multicraft$state = state;
	}

	/**
	 * Ticks this level's scheduled event queue from the server thread, before the dimension window
	 * opens. Only the overworld carries the queue, so this is called on it alone.
	 */
	@Override
	public void multicraft$tickScheduledEventsOnMainThread() {
		ServerLevel self = (ServerLevel) (Object) this;

		if (!self.tickRateManager().runsNormally()) {
			return;
		}

		this.multicraft$scheduledEventsTicked = true;
		this.multicraft$runningScheduledEvents = true;

		try {
			this.tickTime();
		} finally {
			this.multicraft$runningScheduledEvents = false;
		}
	}

	/**
	 * The scheduled event queue already ran on the server thread before this tick was dispatched.
	 * Skipping here keeps the game time and the scheduled functions from being processed twice,
	 * and keeps command functions off the worker threads, where entity additions would be parked
	 * until the window closes and selectors in the same function would not see what it summoned.
	 */
	@Inject(method = "tickTime", at = @At("HEAD"), cancellable = true)
	private void multicraft$skipEarlyTickTime(final CallbackInfo ci) {
		if (this.multicraft$scheduledEventsTicked && !this.multicraft$runningScheduledEvents) {
			this.multicraft$scheduledEventsTicked = false;
			ci.cancel();
		}
	}

	/**
	 * Publishes which dimension the calling thread is ticking.
	 *
	 * <p>This runs on whichever thread actually owns the dimension tick, which is what lets every
	 * loop mixin below find the right caches without threading a level reference through vanilla's
	 * call chain. The {@code finally} in {@code MinecraftServerMixin} guarantees the marker is
	 * dropped even when a tick unwinds through a crash report.
	 */
	@Inject(method = "tick", at = @At("HEAD"))
	private void multicraft$beginLevelTick(BooleanSupplier haveTime, CallbackInfo ci) {
		if (!MultiCraftMod.running() || !MultiCraftMod.config().enabled) {
			return;
		}

		ServerLevel self = (ServerLevel) (Object) this;
		LevelState state = this.multicraft$state;

		if (state == null) {
			state = new LevelState(self);
			this.multicraft$state = state;
		}

		TickContext.get().beginLevel(state);
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void multicraft$endLevelTick(BooleanSupplier haveTime, CallbackInfo ci) {
		this.multicraft$scheduledEventsTicked = false;
		TickContext.get().endLevel();
	}
}
