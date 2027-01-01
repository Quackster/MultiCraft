package net.alexfromau.multicraft.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
	/**
	 * The holder map is already copy on write in vanilla, so reading it between phases is safe and
	 * gives us the exact set of chunks the ticket system considers live.
	 */
	@Accessor("visibleChunkMap")
	Long2ObjectLinkedOpenHashMap<ChunkHolder> multicraft$visibleChunkMap();

	/**
	 * Chunks flagged for an eager save by {@code LevelChunk.markUnsaved}. A plain
	 * {@code LongLinkedOpenHashSet} that vanilla only ever touches from the thread owning the
	 * dimension, so parallel units hand their adds to the barrier instead of touching it.
	 */
	@Accessor("chunksToEagerlySave")
	LongSet multicraft$chunksToEagerlySave();
}
