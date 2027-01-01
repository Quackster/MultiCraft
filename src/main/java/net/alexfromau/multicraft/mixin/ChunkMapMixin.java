package net.alexfromau.multicraft.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.alexfromau.multicraft.tick.Guards;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The eager save set behind {@code LevelChunk.markUnsaved}.
 *
 * <p>Every block entity that calls {@code setChanged}, and every block state change, ends up in
 * {@code ChunkMap.setChunkUnsaved}, which adds to a plain {@code LongLinkedOpenHashSet}. Vanilla
 * only ever reaches it from the thread that owns the dimension, so the set has no synchronisation
 * at all. Parallel block entity and chunk ticking put that add on several threads at once: two
 * additions landing together corrupt the linked order table, and the next add throws
 * {@code ArrayIndexOutOfBoundsException: Index -1} out of {@code LongLinkedOpenHashSet.add} (or out
 * of {@code fixPointers} during the eager save walk), which takes the server down.
 *
 * <p>Inside parallel work the add is therefore parked and replayed on the owning thread at the next
 * barrier, the same as the other per-dimension bookkeeping in {@code ServerChunkCache}. The set
 * only marks chunks to save soon, so landing in it at the barrier keeps the work inside the same
 * tick.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
	@Inject(method = "setChunkUnsaved", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkUnsavedMark(final ChunkPos pos, final CallbackInfo ci) {
		if (!Guards.shouldPark()) {
			return;
		}

		LongSet eager = ((ChunkMapAccessor) (Object) this).multicraft$chunksToEagerlySave();
		long key = pos.pack();
		Guards.defer(() -> eager.add(key));
		ci.cancel();
	}
}
