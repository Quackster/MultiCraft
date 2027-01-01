package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.tick.SpawnAccounting;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The spawn cookie vanilla hands to a whole batch of spawning chunks.
 *
 * <p>It carries the mob counts for the dimension, the spawn energy, and the local cap calculator, all
 * of which every chunk in the batch reads and the successful ones write. Each of the four methods
 * here is a leaf, so they take the one blocking stripe in the design and hold it only for the length
 * of a counter update.
 *
 * <p>One visible consequence: {@code lastCharge} is written by {@code canSpawn} and read back by
 * {@code afterSpawn}, and two chunks can interleave between those calls, so the charge applied for a
 * spawn is occasionally the one another chunk just measured. Spawn density over a whole world is
 * unaffected; the energy budget for an individual mob may differ very slightly.
 */
@Mixin(NaturalSpawner.SpawnState.class)
public abstract class NaturalSpawnerSpawnStateMixin {
	@Inject(method = "canSpawn", at = @At("HEAD"))
	private void multicraft$lockCanSpawn(
		final EntityType<?> type, final Level level, final BlockPos testPos, final ChunkAccess chunk,
		final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.enter();
	}

	@Inject(method = "canSpawn", at = @At("RETURN"))
	private void multicraft$unlockCanSpawn(
		final EntityType<?> type, final Level level, final BlockPos testPos, final ChunkAccess chunk,
		final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.leave();
	}

	@Inject(method = "afterSpawn", at = @At("HEAD"))
	private void multicraft$lockAfterSpawn(final Mob mob, final ChunkAccess chunk, final CallbackInfo ci) {
		SpawnAccounting.enter();
	}

	@Inject(method = "afterSpawn", at = @At("RETURN"))
	private void multicraft$unlockAfterSpawn(final Mob mob, final ChunkAccess chunk, final CallbackInfo ci) {
		SpawnAccounting.leave();
	}

	@Inject(method = "canSpawnForCategoryGlobal", at = @At("HEAD"))
	private void multicraft$lockGlobalCap(final MobCategory category, final CallbackInfoReturnable<Boolean> cir) {
		SpawnAccounting.enter();
	}

	@Inject(method = "canSpawnForCategoryGlobal", at = @At("RETURN"))
	private void multicraft$unlockGlobalCap(final MobCategory category, final CallbackInfoReturnable<Boolean> cir) {
		SpawnAccounting.leave();
	}

	@Inject(method = "canSpawnForCategoryLocal", at = @At("HEAD"))
	private void multicraft$lockLocalCap(
		final MobCategory category, final ChunkPos pos, final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.enter();
	}

	@Inject(method = "canSpawnForCategoryLocal", at = @At("RETURN"))
	private void multicraft$unlockLocalCap(
		final MobCategory category, final ChunkPos pos, final CallbackInfoReturnable<Boolean> cir
	) {
		SpawnAccounting.leave();
	}
}
