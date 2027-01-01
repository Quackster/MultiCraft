package net.alexfromau.multicraft.mixin;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;
import net.alexfromau.multicraft.engine.TickEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives every thread its own neighbour update chain.
 *
 * <p>{@code CollectingNeighborUpdater} is one object per dimension holding a stack of pending
 * updates, the updates found on the layer being walked, and a chain depth counter. Chained updates
 * push onto that stack and pop it as they unwind, which is only sound while one thread is doing all
 * the block changing. With two threads in a dimension both pop the same {@code ArrayDeque} and the
 * loser gets {@code NoSuchElementException} out of an empty stack.
 *
 * <p>Each thread therefore runs its own chain against the same level. Updates are still applied as
 * they happen, on the thread that caused them, in vanilla's own order within that chain; what no
 * longer happens is one thread's chain picking up another thread's update that happened to land in
 * the same instant. That is already the normal outcome for two chunks ticked one after the other.
 *
 * <p>The four public entry points are what gets redirected, because they are the only callers of
 * the private collector method and its parameter type is private to the class. Nested updates are
 * redirected the same way: an update running on the thread's own chain calls back into
 * {@code Level.neighborUpdater}, which is the shared instance, not the chain it is running on.
 * Those nested calls have to land on the own chain too, or they add themselves to the shared
 * stack while another thread is walking it. A call made on an own chain instance is the own
 * chain's own body running, and is the one case left to vanilla.
 */
@Mixin(CollectingNeighborUpdater.class)
public abstract class CollectingNeighborUpdaterMixin {
	/** Chains belonging to this thread, one per dimension's shared updater. */
	@Unique
	private static final ThreadLocal<IdentityHashMap<CollectingNeighborUpdater, CollectingNeighborUpdater>> multicraft$chains =
		ThreadLocal.withInitial(IdentityHashMap::new);

	/** The chains this thread owns, i.e. the values of {@link #multicraft$chains}. */
	@Unique
	private static final ThreadLocal<Set<CollectingNeighborUpdater>> multicraft$own =
		ThreadLocal.withInitial(() -> Collections.newSetFromMap(new IdentityHashMap<>()));

	@Shadow
	@Final
	private Level level;

	@Shadow
	@Final
	private int maxChainedNeighborUpdates;

	@Inject(method = "shapeUpdate", at = @At("HEAD"), cancellable = true)
	private void multicraft$shapeUpdate(
		final Direction direction, final BlockState neighborState, final BlockPos pos, final BlockPos neighborPos,
		final int updateFlags, final int updateLimit, final CallbackInfo ci
	) {
		if (this.multicraft$onOwnChain(own -> own.shapeUpdate(direction, neighborState, pos, neighborPos, updateFlags, updateLimit))) {
			ci.cancel();
		}
	}

	@Inject(method = "neighborChanged(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;)V", at = @At("HEAD"), cancellable = true)
	private void multicraft$neighborChanged(
		final BlockPos pos, final Block block, final Orientation orientation, final CallbackInfo ci
	) {
		if (this.multicraft$onOwnChain(own -> own.neighborChanged(pos, block, orientation))) {
			ci.cancel();
		}
	}

	@Inject(
		method = "neighborChanged(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;Z)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private void multicraft$fullNeighborChanged(
		final BlockState state, final BlockPos pos, final Block block, final Orientation orientation,
		final boolean movedByPiston, final CallbackInfo ci
	) {
		if (this.multicraft$onOwnChain(own -> own.neighborChanged(state, pos, block, orientation, movedByPiston))) {
			ci.cancel();
		}
	}

	@Inject(method = "updateNeighborsAtExceptFromFacing", at = @At("HEAD"), cancellable = true)
	private void multicraft$neighborChain(
		final BlockPos pos, final Block block, final Direction skipDirection, final Orientation orientation,
		final CallbackInfo ci
	) {
		if (this.multicraft$onOwnChain(own -> own.updateNeighborsAtExceptFromFacing(pos, block, skipDirection, orientation))) {
			ci.cancel();
		}
	}

	/**
	 * Runs one entry point on this thread's own chain.
	 *
	 * @return true when the call was taken over, so the caller must not run vanilla's version too
	 */
	@Unique
	private boolean multicraft$onOwnChain(final Consumer<CollectingNeighborUpdater> call) {
		CollectingNeighborUpdater own = this.multicraft$ownChain();

		if (own == null) {
			return false;
		}

		call.accept(own);
		return true;
	}

	/**
	 * @return the chain this thread should run the call on, or null when vanilla's body has to run
	 * 	   on the receiver: about to run on the main thread outside a batch, or a call made on this
	 * 	   thread's own chain, which is how the own chain's body is entered
	 */
	@Unique
	@Nullable
	private CollectingNeighborUpdater multicraft$ownChain() {
		if (!TickEngine.sharesWork()) {
			return null;
		}

		CollectingNeighborUpdater self = (CollectingNeighborUpdater) (Object) this;

		// A call made on this thread's own chain is that chain's own body, reached through the
		// redirect below. It has to run on the instance that holds the stack.
		if (multicraft$own.get().contains(self)) {
			return null;
		}

		IdentityHashMap<CollectingNeighborUpdater, CollectingNeighborUpdater> chains = multicraft$chains.get();
		CollectingNeighborUpdater own = chains.get(self);

		if (own == null) {
			own = new CollectingNeighborUpdater(this.level, this.maxChainedNeighborUpdates);
			chains.put(self, own);
			multicraft$own.get().add(own);
		}

		return own;
	}
}
