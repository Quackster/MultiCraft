package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.tick.SpawnAccounting;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The per chunk mob counters, read for the chunk being spawned in and written for the mob that just
 * appeared in it. Same shared blob as the spawn cookie, same leaf lock.
 */
@Mixin(LocalMobCapCalculator.class)
public abstract class LocalMobCapCalculatorMixin {
	@Inject(method = "canSpawn", at = @At("HEAD"))
	private void multicraft$lockCanSpawn(
		final MobCategory category, final ChunkPos pos, final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.enter();
	}

	@Inject(method = "canSpawn", at = @At("RETURN"))
	private void multicraft$unlockCanSpawn(
		final MobCategory category, final ChunkPos pos, final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.leave();
	}

	@Inject(method = "addMob", at = @At("HEAD"))
	private void multicraft$lockAddMob(final ChunkPos pos, final MobCategory category, final CallbackInfo ci) {
		SpawnAccounting.enter();
	}

	@Inject(method = "addMob", at = @At("RETURN"))
	private void multicraft$unlockAddMob(final ChunkPos pos, final MobCategory category, final CallbackInfo ci) {
		SpawnAccounting.leave();
	}
}
