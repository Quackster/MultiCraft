package net.alexfromau.multicraft.tick;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.alexfromau.multicraft.engine.TickEngine;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;

/**
 * Seam between the mixins and the parallel model.
 *
 * <p>Each method answers one question: may the calling thread do this right now? A yes means the
 * thread is the exclusive owner of the data involved. A no means the operation was parked and will
 * be replayed on the server thread at the next phase barrier, still inside the same game tick, or
 * answered with the neutral value vanilla uses for "not there".
 *
 * <p>Nothing here blocks. A parallel tick that could only make progress by waiting would inherit
 * every deadlock in the codebase, and vanilla world code reenters itself far too much for lock
 * ordering to be provable. The single deliberate exception is {@link SpawnAccounting}.
 */
public final class Guards {
	private Guards() {
	}

	/**
	 * Gate for a block level write such as {@code setBlock}, {@code destroyBlock} or an explosion.
	 *
	 * @return true when the caller may continue; false when the write was parked and the caller
	 * 	   should return its neutral value
	 */
	public static boolean guardBlockWrite(Level level, int x, int z, Runnable replay) {
		TickContext context = TickContext.get();

		if (context.phase() == Phase.NONE) {
			return true;
		}

		LevelState state = context.state();

		if (state == null) {
			return true;
		}

		if (context.coversBlock(x, z)) {
			// This thread owns the chunk, but a foreign reader still needs to see the chunk as it
			// looked before the first write, so take the copy on the way in.
			state.snapshots.beforeFirstWrite(state.chunkIndex, x >> 4, z >> 4);
			return true;
		}

		state.inlineGuardHits++;
		context.defer(replay);
		return false;
	}

	/**
	 * Gate for getting a live block entity, which is mutable state owned by whichever unit is
	 * ticking that chunk. A block entity outside this thread's envelope is answered with null, the
	 * same answer vanilla gives when the chunk is not loaded, so every caller already handles it.
	 *
	 * @return true when the caller may return the real block entity
	 */
	public static boolean foreignBlockEntity(BlockPos pos) {
		TickContext context = TickContext.get();

		if (context.phase() == Phase.NONE || context.covers(pos)) {
			return true;
		}

		LevelState state = context.state();

		if (state != null) {
			state.inlineGuardHits++;
		}

		return false;
	}

	/**
	 * Serves a block read that falls outside this thread's envelope.
	 *
	 * @return the block state from the phase start snapshot, or null when the live chunk is safe to
	 * 	   read directly
	 */
	@Nullable
	public static BlockState foreignBlockRead(int x, int y, int z) {
		TickContext context = TickContext.get();

		if (context.phase() == Phase.NONE || context.coversBlock(x, z)) {
			return null;
		}

		LevelState state = context.state();

		if (state == null || !state.chunkIndex.isReady()) {
			return null;
		}

		context.foreignReads++;
		return state.snapshots.foreignRead(ChunkPos.pack(x >> 4, z >> 4), x, y, z);
	}

	/** Parks an entity section index edit; the frozen cache is what other threads read meanwhile. */
	public static void parkIndexSync(IndexSyncable target) {
		TickContext.get().pendingIndexSync.add(target);
	}

	/** True when index edits should be parked rather than applied to live containers. */
	public static boolean parkingIndexEdits() {
		return TickContext.active();
	}

	/**
	 * Routes work that could not run inline to whoever owes it: the current unit's queue during a
	 * phase, or the cross dimension queue while the level window is open.
	 */
	public static void defer(Runnable replay) {
		TickContext context = TickContext.get();

		if (context.phase() != Phase.NONE) {
			context.defer(replay);
			return;
		}

		// Outside a phase the caller may still be inside a batch: the dimension loop keeps the engine
		// busy after the window flag is cleared, and the submitting thread works on batches too.
		// Anything structural waits for the end of the level barrier instead of racing another thread.
		if (LevelWindow.isOpen() || TickEngine.sharesWork()) {
			LevelWindow.deferGlobal(replay);
			LevelState state = context.tickingState();

			if (state != null) {
				state.deferredOps++;
			}
		}
	}

	/**
	 * True when the caller should park instead of touching a shared structure.
	 *
	 * <p>The engine fact at the bottom is the reliable one. The window flag is cleared on purpose
	 * before the dimensions are dispatched, and the submitting thread runs units of a batch it did
	 * not start, so neither of the two obvious signals covers every thread that can be in a
	 * dimension at a given instant.
	 */
	public static boolean shouldPark() {
		return TickContext.active() || LevelWindow.isOpen() || TickEngine.sharesWork();
	}

	/** The phase the calling thread is running, for mixins that only act inside one. */
	public static Phase currentPhase() {
		return TickContext.currentPhase();
	}
}
