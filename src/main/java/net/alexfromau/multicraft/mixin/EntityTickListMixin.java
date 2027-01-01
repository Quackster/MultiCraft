package net.alexfromau.multicraft.mixin;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.tick.Guards;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.TickContext;
import net.alexfromau.multicraft.tick.TickScheduler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The entity loop.
 *
 * <p>{@code EntityTickList.forEach} is exactly the {@code for entity in world.entities} loop of
 * vanilla ticking, and it is only called from {@code ServerLevel.tick}. Replacing it here means the
 * whole entity phase is spread across the engine while vanilla's own per entity lambda, including
 * its despawn check, ticking range test, riding cleanup and crash guard, still runs untouched.
 *
 * <p>The list itself is snapshotted first. That is what lets structural edits be parked for the
 * barrier rather than racing the iteration, and it also removes vanilla's own copy on write swap
 * that {@code add} performs while the list is being walked.
 */
@Mixin(EntityTickList.class)
public abstract class EntityTickListMixin {
	@Inject(method = "forEach", at = @At("HEAD"), cancellable = true)
	private void multicraft$parallelForEach(final Consumer<Entity> output, final CallbackInfo ci) {
		if (!MultiCraftMod.running() || !MultiCraftMod.config().parallelEntities) {
			return;
		}

		LevelState state = TickContext.get().tickingState();

		if (state == null) {
			return;
		}

		EntityTickList self = (EntityTickList) (Object) this;
		Int2ObjectMap<Entity> active = ((EntityTickListAccessor) self).multicraft$active();

		if (active.isEmpty()) {
			ci.cancel();
			return;
		}

		List<Entity> snapshot = new ArrayList<>(active.size());

		for (Entity entity : active.values()) {
			snapshot.add(entity);
		}

		TickScheduler.entityTick(state, snapshot, output);
		ci.cancel();
	}

	@Inject(method = "add", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkAdd(final Entity entity, final CallbackInfo ci) {
		if (!Guards.shouldPark()) {
			return;
		}

		EntityTickList self = (EntityTickList) (Object) this;
		Guards.defer(() -> self.add(entity));
		ci.cancel();
	}

	@Inject(method = "remove", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkRemove(final Entity entity, final CallbackInfo ci) {
		if (!Guards.shouldPark()) {
			return;
		}

		EntityTickList self = (EntityTickList) (Object) this;
		Guards.defer(() -> self.remove(entity));
		ci.cancel();
	}
}
