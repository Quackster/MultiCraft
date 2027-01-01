package net.alexfromau.multicraft.tick;

/**
 * Implemented by the entity section callbacks so a parked index edit can be replayed later.
 *
 * <p>The callbacks are reached through an interface because the replay happens in the tick code,
 * outside the class that owns the private containers it needs to edit. The mixin that implements
 * this lives inside that class, so it can reach them, and it can also re-enter the vanilla method
 * it parked.
 */
public interface IndexSyncable {
	/**
	 * Replays whatever section edit was skipped while a parallel phase was open. A removal
	 * supersedes moves, so one entry carries at most one outcome.
	 */
	void multicraft$replayIndex();
}
