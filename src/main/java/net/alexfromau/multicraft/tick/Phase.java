package net.alexfromau.multicraft.tick;

/**
 * The vanilla tick phases that this mod turns into parallel batches. Phases keep exactly the
 * vanilla ordering; only the work inside a single loop is spread out.
 */
public enum Phase {
	/** Not inside a parallel phase: plain sequential ticking. */
	NONE,
	/** The whole {@code ServerLevel.tick} of one dimension. */
	LEVEL,
	/** Deferred block and fluid tick queues. */
	SCHEDULED_TICKS,
	/** Chunks holding a player ticket: random ticks and precipitation. */
	CHUNK_TICKS,
	/** Natural mob spawning and thunder checks per spawning chunk. */
	SPAWNING,
	/** Block entity (tile entity) ticking. */
	BLOCK_ENTITIES,
	/** Entity ticking. */
	ENTITIES;
}
