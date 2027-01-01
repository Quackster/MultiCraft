package net.alexfromau.multicraft.tick;

/**
 * Spatial partitioning of tick work.
 *
 * <p>Chunks are coloured on a 3x3 lattice. Two chunks that share a colour are at least three
 * chunks apart, so their one chunk haloes cannot overlap. That turns "which chunks may tick at the
 * same time" into a wave index, and lets a phase run fully parallel with no locks, no atomics and
 * no contention on the world itself: every unit in a wave provably touches a disjoint set of
 * chunks.
 *
 * <p>The cost is nine barriers per phase instead of one, which is negligible next to the work each
 * wave carries, and the ordering stays fixed, so a given tick produces the same result on every
 * run on the same machine.
 */
public final class ChunkWaves {
	public static final int WAVE_COUNT = 9;
	public static final int SERIAL_WAVE = WAVE_COUNT;

	private ChunkWaves() {
	}

	private static int mod3(int value) {
		int m = value % 3;
		return m < 0 ? m + 3 : m;
	}

	public static int waveOf(int chunkX, int chunkZ) {
		return mod3(chunkX) * 3 + mod3(chunkZ);
	}

	/**
	 * True when a bucket spans more than one chunk. Such a bucket cannot be given a colour without
	 * risking overlap with a neighbour, so it is parked in the trailing serial wave instead. These
	 * are rare: they are entities or block entities sitting right on a chunk border.
	 */
	public static boolean spansSingleChunk(int minCX, int maxCX, int minCZ, int maxCZ) {
		return minCX == maxCX && minCZ == maxCZ;
	}
}
