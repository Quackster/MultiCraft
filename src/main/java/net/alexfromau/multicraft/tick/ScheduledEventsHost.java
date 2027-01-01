package net.alexfromau.multicraft.tick;

/**
 * Implemented by {@code ServerLevel} so the server tick can move the overworld's scheduled event
 * queue onto the server thread before the dimension window opens.
 *
 * <p>Vanilla ticks {@code /schedule} events from the overworld's {@code ServerLevel.tickTime}, but
 * inside the level window that tick runs on a worker. A worker's structural edits are parked until
 * the window closes, so a command function that summons an entity and queries it back with a
 * selector in the very next command found nothing, which is how datapacks such as Timber break.
 * Running the queue before any dimension is dispatched keeps those commands on the server thread
 * with nothing else ticking, exactly as vanilla runs them.
 */
public interface ScheduledEventsHost {
	/**
	 * Runs the level's {@code tickTime} on the calling thread and suppresses the call the level's
	 * own tick would otherwise make. A no-op when ticking is frozen.
	 */
	void multicraft$tickScheduledEventsOnMainThread();
}
