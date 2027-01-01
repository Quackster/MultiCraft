package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.engine.WorldLocks;
import net.alexfromau.multicraft.tick.Guards;
import net.alexfromau.multicraft.tick.Phase;
import net.alexfromau.multicraft.tick.TickContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Damage, which is the one thing an entity does to another entity far away.
 *
 * <p>Colour waves keep two units from touching the same chunk, but an arrow, a splash potion, a
 * lightning bolt or a mob attacking across a chunk border reaches whichever entity it likes. So the
 * victim's own stripe is held across the whole of {@code hurtServer}: the entity being damaged can
 * only be modified by one thread at a time, and the thread that cannot get it hands the hit to the
 * barrier instead of waiting, which is what keeps the phase free of lock ordering entirely.
 *
 * <p>Concurrent damage from two sources within one tick is therefore rare but not impossible even in
 * vanilla, and the order in which two such hits land may differ. Nothing deadlocks, and no hit is
 * lost.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {
	/**
	 * Nested hits on the same entity are safe to count here: only the thread that holds this
	 * entity's stripe ever increments it, so the field is confined by the lock it counts.
	 */
	@Unique
	private int multicraft$hurtGuards;

	@Inject(method = "hurtServer", at = @At("HEAD"), cancellable = true)
	private void multicraft$guardHurt(
		final ServerLevel level, final DamageSource source, final float damage,
		final CallbackInfoReturnable<Boolean> cir
	) {
		if (TickContext.currentPhase() == Phase.NONE) {
			return;
		}

		LivingEntity self = (LivingEntity) (Object) this;

		if (WorldLocks.tryLock(self.getId())) {
			this.multicraft$hurtGuards++;
			return;
		}

		Guards.defer(() -> self.hurtServer(level, source, damage));
		cir.setReturnValue(false);
	}

	@Inject(method = "hurtServer", at = @At("RETURN"))
	private void multicraft$releaseHurt(
		final ServerLevel level, final DamageSource source, final float damage,
		final CallbackInfoReturnable<Boolean> cir
	) {
		if (this.multicraft$hurtGuards > 0) {
			this.multicraft$hurtGuards--;
			WorldLocks.release(1);
		}
	}
}
