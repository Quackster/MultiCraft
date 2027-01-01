package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.tick.Guards;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps datapack command functions off parallel tick threads.
 *
 * <p>Advancement rewards are executed straight from the trigger, and several triggers fire inside
 * a level tick: {@code minecraft:tick} from {@code ServerPlayer.tick}, and
 * {@code minecraft:entity_hurt_player} from damage taken during entity ticking. A datapack that
 * hangs commands off one of those triggers therefore runs its whole function on whichever worker
 * happened to tick the player, inside that unit's envelope.
 *
 * <p>That breaks the function in ways the datapack cannot see. Entity selectors are answered from
 * the frozen entity index built at the start of the phase, so anything the function itself just
 * summoned or dropped is invisible to its later selectors. Entity additions, block writes outside
 * the unit and scoreboard/storage edits run inline or are parked, so a function that is supposed
 * to be one atomic sequence sees a half applied world. Vanilla only ever runs these functions on
 * the server thread between phases, so the fix is to hand them to the barrier instead: the call is
 * queued in the same deferred queue as the entity additions that preceded it and replayed on the
 * server thread in order, still inside the same tick.
 */
@Mixin(ServerFunctionManager.class)
public abstract class ServerFunctionManagerMixin {
	@Inject(
		method = "execute(Lnet/minecraft/commands/functions/CommandFunction;Lnet/minecraft/commands/CommandSourceStack;)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private static void multicraft$deferFunctionExecution(
		final CommandFunction<CommandSourceStack> function, final CommandSourceStack sender,
		final CallbackInfo ci
	) {
		if (!Guards.shouldPark()) {
			return;
		}

		Guards.defer(() -> ServerFunctionManager.execute(function, sender));
		ci.cancel();
	}
}
