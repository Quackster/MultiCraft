package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.tick.Guards;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Registration of a new entity into the level's section index.
 *
 * <p>Every entity that spawns during ticking lands here, and the index is the one structure that
 * spans the whole dimension: the section map is edited whenever anything crosses a section border,
 * so it cannot be partitioned by position the way chunk work can. Since the parallel phases read a
 * frozen copy of the index anyway, the edit is parked and replayed on the server thread at the next
 * barrier, still inside the same tick. The caller is told the entity was added, which is true by the
 * time anything else goes looking for it.
 *
 * <p>Removal is not here: vanilla routes it through the per entity level callback, so
 * {@code PersistentEntitySectionManagerCallbackMixin} parks that.
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin<T extends EntityAccess> {
	@Inject(method = "addNewEntity", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkAdd(final T entity, final CallbackInfoReturnable<Boolean> cir) {
		if (!Guards.shouldPark()) {
			return;
		}

		PersistentEntitySectionManager<T> self = (PersistentEntitySectionManager<T>) (Object) this;
		Guards.defer(() -> self.addNewEntity(entity));
		cir.setReturnValue(true);
	}
}
