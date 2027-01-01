package net.alexfromau.multicraft.mixin;

import com.mojang.logging.LogUtils;
import java.util.OptionalInt;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.tick.TickContext;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Traces container menus being opened and closed.
 *
 * <p>A container screen that closes the instant it opens means the server sent a close packet, and
 * vanilla only sends one from two places: {@code openMenu} replacing the previous menu, or the
 * per tick {@code stillValid} check failing. Which of the two it is decides whether the bug is in
 * the tick model or in the open sequence, so both are logged with the caller and the thread they
 * ran on. Kept because a silent container close is otherwise invisible from the server side.
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
	private static final Logger LOGGER = LogUtils.getLogger();

	@Inject(method = "openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;", at = @At("RETURN"))
	private void multicraft$logMenuOpen(final MenuProvider provider, final CallbackInfoReturnable<OptionalInt> cir) {
		if (!LOGGER.isDebugEnabled()) {
			return;
		}

		ServerPlayer self = (ServerPlayer) (Object) this;
		LOGGER.debug("[MultiCraft] menu open provider={} result={} menu={} phase={} slot={}",
			provider.getClass().getSimpleName(), cir.getReturnValue(), self.containerMenu.getClass().getSimpleName(),
			TickContext.currentPhase(), TickEngine.currentSlot());
	}

	@Inject(method = "closeContainer", at = @At("HEAD"))
	private void multicraft$logMenuClose(final CallbackInfo ci) {
		if (!LOGGER.isDebugEnabled()) {
			return;
		}

		ServerPlayer self = (ServerPlayer) (Object) this;
		LOGGER.debug("[MultiCraft] menu close menu={} phase={} slot={} caller={}",
			self.containerMenu.getClass().getSimpleName(), TickContext.currentPhase(), TickEngine.currentSlot(),
			multicraft$caller());
	}

	private static String multicraft$caller() {
		StackTraceElement[] frames = Thread.currentThread().getStackTrace();
		StringBuilder chain = new StringBuilder();

		for (int i = 2; i < frames.length && i < 10; i++) {
			if (chain.length() > 0) {
				chain.append(" <- ");
			}

			chain.append(frames[i].getClassName().replace("net.minecraft.", "")).append('.')
				.append(frames[i].getMethodName()).append(':').append(frames[i].getLineNumber());
		}

		return chain.toString();
	}
}
