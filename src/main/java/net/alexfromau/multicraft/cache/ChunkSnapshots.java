package net.alexfromau.multicraft.cache;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Copy on write chunk views, the read side of the parallel chunk pipeline.
 *
 * <p>Work is partitioned so that a chunk can only ever be written by one unit inside a phase, so
 * the writer needs no lock. The problem is the reader on the other side: an entity far away doing
 * a line of sight test, or a mob scanning terrain it will walk to next, can read a chunk that a
 * different thread is mid-way through modifying. Reads of a {@link PalettedContainer} never tear,
 * but a multi block operation such as a piston can be observed half applied.
 *
 * <p>So before the first write to a chunk in a phase, the chunk's block containers are copied into
 * a private view (a few kilobytes each, palettes stay shared), and every foreign read of that chunk
 * for the rest of the phase is served from the copy. Chunks nobody wrote are read live and cost
 * nothing. The store is cleared at the phase barrier, which bounds memory by how many chunks the
 * phase actually modified rather than by the size of the world.
 */
public final class ChunkSnapshots {
	private final ConcurrentHashMap<Long, View> views = new ConcurrentHashMap<>();

	/**
	 * Chunks already handled this phase, so the copy is taken once. Concurrent because every unit
	 * that writes a chunk calls here while the others are doing the same for theirs: a plain hash
	 * set lost that race on rehash under load and threw ArrayIndexOutOfBoundsException out of
	 * {@code add}, which took the whole tick down.
	 */
	private final Set<Long> touched = ConcurrentHashMap.newKeySet();
	private long copies;
	private long foreignReads;
	private int budgetChunks = 512;

	public void setBudgetChunks(int budget) {
		this.budgetChunks = Math.max(0, budget);
	}

	/**
	 * Called by the owning unit right before it writes into {@code chunk} for the first time this
	 * phase. Only the owner of a chunk ever calls this for that chunk, but owners of other chunks
	 * call it at the same instant, so the bookkeeping below is the concurrent kind.
	 */
	public void beforeFirstWrite(ChunkIndex index, int chunkX, int chunkZ) {
		long key = net.minecraft.world.level.ChunkPos.pack(chunkX, chunkZ);

		if (!this.touched.add(key)) {
			return;
		}

		if (this.views.size() >= this.budgetChunks) {
			return;
		}

		LevelChunk chunk = index.lookup(key);

		if (chunk == null) {
			return;
		}

		LevelChunkSection[] sections = chunk.getSections();
		@SuppressWarnings("unchecked")
		PalettedContainer<BlockState>[] copy = new PalettedContainer[sections.length];

		for (int i = 0; i < sections.length; i++) {
			copy[i] = sectionStates(sections[i]).copy();
		}

		this.views.put(key, new View(copy, chunk.getMinSectionY()));
		this.copies++;
	}

	/**
	 * Serves a foreign read of a chunk another unit owns.
	 *
	 * @return the block state as the chunk looked when that unit started writing it, or null when
	 * 	   no copy exists and the live chunk can be read directly
	 */
	@Nullable
	public BlockState foreignRead(long chunkKey, int x, int y, int z) {
		View view = this.views.get(chunkKey);

		if (view == null) {
			return null;
		}

		int sectionIndex = SectionPos.blockToSectionCoord(y) - view.minSectionY;

		if (sectionIndex < 0 || sectionIndex >= view.sections.length) {
			return null;
		}

		this.foreignReads++;
		return view.sections[sectionIndex].get(x & 15, y & 15, z & 15);
	}

	/** A phase start view of one chunk, with the section base it was captured against. */
	private record View(PalettedContainer<BlockState>[] sections, int minSectionY) {
	}

	public void endPhase() {
		this.views.clear();
		this.touched.clear();
	}

	public long copyCount() {
		return this.copies;
	}

	public long foreignReadCount() {
		return this.foreignReads;
	}

	public int viewCount() {
		return this.views.size();
	}

	private static PalettedContainer<BlockState> sectionStates(LevelChunkSection section) {
		return net.alexfromau.multicraft.access.MixinAccess.sectionStates(section);
	}
}
