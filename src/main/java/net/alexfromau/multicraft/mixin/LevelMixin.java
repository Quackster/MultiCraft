package net.alexfromau.multicraft.mixin;

import java.util.ArrayList;
import java.util.List;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.tick.Guards;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.Phase;
import net.alexfromau.multicraft.tick.TickContext;
import net.alexfromau.multicraft.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Block entity ticking, plus the write gates that keep parallel chunks honest.
 *
 * <p>{@code Level.tickBlockEntities} is the {@code for tileEntity in world.tileEntities} loop. The
 * body is vanilla's own {@code TickingBlockEntity.tick()}, so hoppers, furnaces, chests, beacons
 * and every modded block entity behave exactly as they do sequentially; only which thread runs
 * them changes.
 */
@Mixin(Level.class)
public abstract class LevelMixin {
	@Shadow
	protected List<TickingBlockEntity> blockEntityTickers;

	@Shadow
	@Final
	private List<TickingBlockEntity> pendingBlockEntityTickers;

	@Shadow
	private boolean tickingBlockEntities;

	@Shadow
	public boolean shouldTickBlocksAt(final BlockPos pos) {
		throw new IllegalStateException("shadowed target absent");
	}

	@Inject(method = "tickBlockEntities", at = @At("HEAD"), cancellable = true)
	private void multicraft$parallelBlockEntities(final CallbackInfo ci) {
		if (!MultiCraftMod.running() || !MultiCraftMod.config().parallelBlockEntities) {
			return;
		}

		LevelState state = TickContext.get().tickingState();

		if (state == null) {
			return;
		}

		Level self = (Level) (Object) this;
		this.tickingBlockEntities = true;

		try {
			if (!this.pendingBlockEntityTickers.isEmpty()) {
				this.blockEntityTickers.addAll(this.pendingBlockEntityTickers);
				this.pendingBlockEntityTickers.clear();
			}

			List<TickingBlockEntity> snapshot = new ArrayList<>(this.blockEntityTickers);
			boolean runsNormally = self.tickRateManager().runsNormally();

			TickScheduler.blockEntityTick(state, snapshot, ticker -> {
				if (ticker.isRemoved()) {
					return;
				}

				if (runsNormally && !this.shouldTickBlocksAt(ticker.getPos())) {
					return;
				}

				ticker.tick();
			});

			// Vanilla prunes as it walks; the live list is only ever edited here on the server thread.
			this.blockEntityTickers.removeIf(TickingBlockEntity::isRemoved);
		} finally {
			// Leaving this flag set would send every later ticker into the pending list, which is
			// only ever merged here, so block entities would silently stop ticking.
			this.tickingBlockEntities = false;
		}

		ci.cancel();
	}

	@Inject(method = "addBlockEntityTicker", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkTickerAdd(final TickingBlockEntity ticker, final CallbackInfo ci) {
		if (!Guards.shouldPark()) {
			return;
		}

		Level self = (Level) (Object) this;
		Guards.defer(() -> self.addBlockEntityTicker(ticker));
		ci.cancel();
	}

	@Inject(
		method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
		at = @At("HEAD"),
		cancellable = true
	)
	private void multicraft$guardSetBlock(
		final BlockPos pos, final BlockState blockState, final int flags, final int updateLimit,
		final CallbackInfoReturnable<Boolean> cir
	) {
		Level self = (Level) (Object) this;

		if (!Guards.guardBlockWrite(self, pos.getX(), pos.getZ(), () -> self.setBlock(pos, blockState, flags, updateLimit))) {
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "setBlockEntity", at = @At("HEAD"), cancellable = true)
	private void multicraft$guardSetBlockEntity(final BlockEntity blockEntity, final CallbackInfo ci) {
		Level self = (Level) (Object) this;
		BlockPos pos = blockEntity.getBlockPos();

		if (!Guards.guardBlockWrite(self, pos.getX(), pos.getZ(), () -> self.setBlockEntity(blockEntity))) {
			ci.cancel();
		}
	}

	/**
	 * Block entity lookups on a thread that is allowed to be ticking.
	 *
	 * <p>Vanilla's own {@code Level.getBlockEntity} answers null to every thread but the one that
	 * constructed the level: {@code Thread.currentThread() != this.thread ? null : ...}. On the
	 * server thread that is a debugging tripwire, but for us it is fatal to anything that reads a
	 * block entity from a worker, and the first thing it broke was containers. A chest menu checks
	 * {@code level.getBlockEntity(pos) == this} every tick to decide whether it is still valid, so
	 * on a worker every open container was declared gone on the next tick and closed itself the
	 * instant it opened.
	 *
	 * <p>So inside our own phases the lookup is done here: a block entity inside this unit's
	 * envelope is handed out (the chunk is ours, so the read is safe), one outside it is hidden, the
	 * same as it is for block states with no snapshot. Between phases on the server thread vanilla's
	 * own path is untouched, so the tripwire still fires for any other mod that goes off thread.
	 */
	@Inject(method = "getBlockEntity", at = @At("HEAD"), cancellable = true)
	private void multicraft$blockEntity(final BlockPos pos, final CallbackInfoReturnable<BlockEntity> cir) {
		if (!MultiCraftMod.running() || !MultiCraftMod.config().enabled) {
			return;
		}

		// Server thread with no phase running is vanilla's own case, including its thread check.
		if (TickContext.currentPhase() == Phase.NONE && TickEngine.currentSlot() == 0) {
			return;
		}

		if (!Guards.foreignBlockEntity(pos)) {
			cir.setReturnValue(null);
			return;
		}

		Level self = (Level) (Object) this;
		cir.setReturnValue(self.isInValidBounds(pos)
			? self.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.IMMEDIATE)
			: null);
	}

	/**
	 * Foreign reads are answered from the phase start view when another unit is actively editing
	 * that chunk, so a distant observer never sees a half applied piston or a structure in two
	 * states at once.
	 */
	@Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
	private void multicraft$snapshotBlockState(final BlockPos pos, final CallbackInfoReturnable<BlockState> cir) {
		BlockState view = Guards.foreignBlockRead(pos.getX(), pos.getY(), pos.getZ());

		if (view != null) {
			cir.setReturnValue(view);
		}
	}
}
