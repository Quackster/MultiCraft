package net.alexfromau.multicraft.mixin;

import java.util.function.Consumer;
import net.alexfromau.multicraft.cache.EntityIndex;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.Phase;
import net.alexfromau.multicraft.tick.TickContext;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Entity queries during a parallel phase.
 *
 * <p>Every entity query in the game ends up here, which makes it the one place that can redirect
 * them onto the frozen entity cache. Off phase, vanilla's live section storage is used unchanged.
 */
@Mixin(LevelEntityGetterAdapter.class)
public abstract class LevelEntityGetterAdapterMixin<T extends Entity> {
	@Inject(method = "get(Lnet/minecraft/world/phys/AABB;Ljava/util/function/Consumer;)V", at = @At("HEAD"), cancellable = true)
	private void multicraft$box(final AABB box, final Consumer<T> output, final CallbackInfo ci) {
		EntityIndex index = this.multicraft$cache();

		if (index == null) {
			return;
		}

		index.get(box, entity -> {
			output.accept((T) entity);
			return Continuation.CONTINUE;
		});
		ci.cancel();
	}

	@Inject(
		method = "get(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private <U extends T> void multicraft$typeBox(
		final EntityTypeTest<T, U> type, final AABB box, final AbortableIterationConsumer<U> consumer,
		final CallbackInfo ci
	) {
		EntityIndex index = this.multicraft$cache();

		if (index == null) {
			return;
		}

		index.get((EntityTypeTest<Entity, U>) (EntityTypeTest<?, ?>) type, box, consumer);
		ci.cancel();
	}

	@Inject(
		method = "get(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/util/AbortableIterationConsumer;)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private <U extends T> void multicraft$typeAll(
		final EntityTypeTest<T, U> type, final AbortableIterationConsumer<U> consumer, final CallbackInfo ci
	) {
		EntityIndex index = this.multicraft$cache();

		if (index == null) {
			return;
		}

		index.get((EntityTypeTest<Entity, U>) (EntityTypeTest<?, ?>) type, consumer);
		ci.cancel();
	}

	/**
	 * The frozen cache this thread must use, or null when the live storage is safe to walk.
	 *
	 * <p>The unit's own state comes first: a worker draining an entity bucket is not the thread that
	 * entered {@code ServerLevel.tick}, so the level marker alone would leave every helper thread on
	 * the live section storage, where two threads landing in the same section trip
	 * {@code ConcurrentModificationException} in vanilla's lazy per class cache. The level marker is
	 * still the answer for code that runs between units, such as the barrier replay.
	 */
	@Unique
	@Nullable
	private EntityIndex multicraft$cache() {
		TickContext context = TickContext.get();

		if (context.phase() == Phase.NONE) {
			return null;
		}

		LevelState state = context.state();

		if (state == null) {
			state = context.tickingState();
		}

		if (state == null) {
			return null;
		}

		if (!state.entityIndex.isReady()) {
			state.queryFallbacks++;
			return null;
		}

		return state.entityIndex;
	}
}
