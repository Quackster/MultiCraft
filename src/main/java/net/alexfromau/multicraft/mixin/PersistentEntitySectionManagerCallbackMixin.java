package net.alexfromau.multicraft.mixin;

import net.alexfromau.multicraft.tick.Guards;
import net.alexfromau.multicraft.tick.IndexSyncable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Entity.RemovalReason;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The per entity section callback, which is how an entity reports that it moved or was removed.
 *
 * <p>This is the single hottest writer of the entity section index: every entity that walks across a
 * section border takes it out of one bucket and puts it in another. Doing that from several threads
 * at once would corrupt the sorted set inside the bucket, and the index the other threads are
 * reading is frozen for the phase anyway, so the edit is parked here and replayed once on the server
 * thread at the barrier.
 *
 * <p>The replay re-enters vanilla's own method rather than reimplementing it, because the callback
 * also owns the tracking and ticking transitions that go with a section change. At replay time no
 * phase is open, so the guard below falls through and vanilla runs in full.
 */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
public abstract class PersistentEntitySectionManagerCallbackMixin<T extends EntityAccess> implements IndexSyncable {
	@Unique
	private @Nullable RemovalReason multicraft$removalReason;

	@Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkMove(final CallbackInfo ci) {
		if (!Guards.parkingIndexEdits()) {
			return;
		}

		Guards.parkIndexSync(this);
		ci.cancel();
	}

	@Inject(method = "onRemove", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkRemove(final RemovalReason reason, final CallbackInfo ci) {
		if (!Guards.parkingIndexEdits()) {
			return;
		}

		// A removal outranks any move parked for the same entity, and is remembered on the callback
		// itself, so an entity that is removed twice in one phase still only comes off once.
		if (this.multicraft$removalReason == null) {
			this.multicraft$removalReason = reason;
		}

		Guards.parkIndexSync(this);
		ci.cancel();
	}

	@Override
	public void multicraft$replayIndex() {
		RemovalReason reason = this.multicraft$removalReason;
		this.multicraft$removalReason = null;
		EntityInLevelCallback callback = (EntityInLevelCallback) (Object) this;

		if (reason != null) {
			callback.onRemove(reason);
		} else {
			callback.onMove();
		}
	}
}
