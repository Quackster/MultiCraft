package net.alexfromau.multicraft.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.BooleanSupplier;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.tick.LevelWindow;
import net.alexfromau.multicraft.tick.ScheduledEventsHost;
import net.alexfromau.multicraft.tick.TickContext;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opens and closes the window in which dimensions tick at the same time.
 *
 * <p>Vanilla's dimension loop is a plain for loop, and the work of one dimension is already spread
 * over the whole engine inside it. Overlapping dimensions is therefore about filling the gaps the
 * per phase barriers leave behind, not about adding a second stream of heavy work: the batches are
 * submitted in vanilla's order and drained by the same pool of helpers, so a dimension that is
 * waiting on a barrier simply lets another dimension use the idle threads.
 *
 * <p>The window is opened after the respawn data is refreshed and closed before anything that
 * reads world state afterwards, so from the point of view of the rest of the tick the dimensions
 * still finish together, in one place.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
	@Inject(
		method = "tickChildren",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;updateEffectiveRespawnData()V", shift = At.Shift.AFTER)
	)
	private void multicraft$openLevelWindow(final BooleanSupplier haveTime, final CallbackInfo ci) {
		if (multicraft$levelsParallel()) {
			MinecraftServer self = (MinecraftServer) (Object) this;
			ServerLevel overworld = self.overworld();

			if (overworld instanceof ScheduledEventsHost host) {
				host.multicraft$tickScheduledEventsOnMainThread();
			}

			LevelWindow.open();
		}
	}

	/**
	 * Hands one {@code ServerLevel.tick} to the window. The operation is vanilla's own method, so
	 * every phase inside it still runs in vanilla's order on whichever thread claims it.
	 */
	@WrapOperation(
		method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;tick(Ljava/util/function/BooleanSupplier;)V")
	)
	private void multicraft$submitLevelTick(
		final ServerLevel level, final BooleanSupplier haveTime, final Operation<Void> original
	) {
		if (!LevelWindow.isOpen()) {
			original.call(level, haveTime);
			return;
		}

		LevelWindow.submit(() -> {
			try {
				original.call(level, haveTime);
			} catch (Throwable t) {
				// Vanilla wraps a dimension tick that dies in crash report clothing; running the
				// tick on another thread moves the call out of vanilla's own try block, so the same
				// wrapper is applied here and the report is handed back to the server unchanged.
				CrashReport report = CrashReport.forThrowable(t, "Exception ticking world");
				level.fillReportDetails(report);
				throw new ReportedException(report);
			}
		});
	}

	@Inject(
		method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V", shift = At.Shift.BEFORE)
	)
	private void multicraft$closeLevelWindow(final BooleanSupplier haveTime, final CallbackInfo ci) {
		if (LevelWindow.isOpen()) {
			LevelWindow.await();
		}
	}

	/** Belt and braces: the window must never outlive the tick that opened it. */
	@Inject(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V", at = @At("TAIL"))
	private void multicraft$awaitLevelWindowTail(final BooleanSupplier haveTime, final CallbackInfo ci) {
		if (LevelWindow.isOpen()) {
			LevelWindow.await();
		}
	}

	private static boolean multicraft$levelsParallel() {
		return MultiCraftMod.running()
			&& MultiCraftMod.config().enabled
			&& MultiCraftMod.config().parallelLevels
			&& MultiCraftMod.engine().slotCount() > 1
			&& !TickContext.active();
	}
}
