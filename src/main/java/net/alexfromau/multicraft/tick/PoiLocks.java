package net.alexfromau.multicraft.tick;

import net.alexfromau.multicraft.engine.WorldLocks;

/**
 * One dimension's point of interest store, held under a stripe while a worker or the level itself
 * touches it.
 *
 * <p>{@code PoiManager} is everything a village knows about itself, and all of it is one blob of per
 * dimension state: the village distance tracker with its priority queue and level maps, the section
 * store behind it, and each section's records with their free tickets. Mobs read and write it from
 * every entity worker at once - a zombie's {@code MoveThroughVillageGoal} asks how far a section is
 * from a village, a villager's {@code AcquirePoi} takes a job site, a bed released in
 * {@code ValidateNearbyPoi} frees a ticket - and the level walks the same structures in
 * {@code PoiManager.tick}. None of it is positionally confined: the tracker's flood fill touches
 * whatever sections sit next to a source, and its maps are keyed by section but carry no owner.
 *
 * <p>Two workers draining that queue at once is what ended a server in
 * {@code LongLinkedOpenHashSet.rehash} with index -1, and the damage outlived the crash - the same
 * corrupted queue threw again out of {@code PoiManager.tick} during shutdown and the watchdog had to
 * finish the job.
 *
 * <p>So every entry point takes one stripe per {@code PoiManager} instance, as a leaf: the guarded
 * methods read or write the store and let go, without touching chunks, entities or another lock, and
 * the stripe is dropped before any tick body runs. Queries that hand back a stream materialise it
 * under the stripe, because the walking happens later, in the caller, which is another entity worker.
 * Blocking is safe for the same reason it is in {@link SpawnAccounting}. See
 * {@link WorldLocks#enterShared(Object)} for the stripe itself.
 */
public final class PoiLocks {
	private PoiLocks() {
	}

	/**
	 * @param owner the {@code PoiManager} whose store the caller is about to touch; the stripe is
	 * 	   derived from its identity, so the dimensions do not contend
	 */
	public static void enter(Object owner) {
		WorldLocks.enterShared(owner);
	}

	public static void leave(Object owner) {
		WorldLocks.leaveShared(owner);
	}
}
