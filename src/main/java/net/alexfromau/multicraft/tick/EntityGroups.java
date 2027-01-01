package net.alexfromau.multicraft.tick;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;

/**
 * Groups entities that must tick as one indivisible unit.
 *
 * <p>Vanilla ticks a vehicle and then its passengers back to back, and the passenger reads the
 * position the vehicle just moved to. Splitting those across threads would change what the rider
 * sees mid tick, and lead, boat and saddoured animal chains would visibly shear apart. So the
 * partitioner unions anything structurally attached and treats the result as a single bucket.
 *
 * <p>A group that spans more than one chunk cannot be assigned a colour safely, so the caller
 * parks those in the trailing serial wave. In practice that is a handful of entities per tick.
 */
public final class EntityGroups {
	private final Int2IntOpenHashMap parent = new Int2IntOpenHashMap();
	private final Int2IntOpenHashMap rank = new Int2IntOpenHashMap();

	public EntityGroups() {
		this.parent.defaultReturnValue(-1);
		this.rank.defaultReturnValue(0);
	}

	public void reset(List<Entity> entities) {
		this.parent.clear();
		this.rank.clear();

		for (Entity entity : entities) {
			this.parent.put(entity.getId(), entity.getId());
		}
	}

	public int find(int id) {
		int current = this.parent.get(id);

		if (current < 0) {
			return id;
		}

		if (current == id) {
			return id;
		}

		// Path halving; group sizes are two or three, this is really just a guard against chains.
		while (true) {
			int next = this.parent.get(current);

			if (next < 0 || next == current) {
				break;
			}

			this.parent.put(id, next);
			id = current;
			current = next;
		}

		return current;
	}

	public void union(int a, int b) {
		int rootA = find(a);
		int rootB = find(b);

		if (rootA == rootB) {
			return;
		}

		int rankA = this.rank.get(rootA);
		int rankB = this.rank.get(rootB);

		if (rankA < rankB) {
			this.parent.put(rootA, rootB);
		} else if (rankA > rankB) {
			this.parent.put(rootB, rootA);
		} else {
			this.parent.put(rootB, rootA);
			this.rank.put(rootA, rankA + 1);
		}
	}

	/** Links an entity to everything it is structurally bound to, within the ticking set only. */
	public void link(Entity entity) {
		int id = entity.getId();

		Entity vehicle = entity.getVehicle();

		if (vehicle != null && this.parent.containsKey(vehicle.getId())) {
			union(id, vehicle.getId());
		}

		for (Entity passenger : entity.getPassengers()) {
			if (this.parent.containsKey(passenger.getId())) {
				union(id, passenger.getId());
			}
		}

		if (entity instanceof Leashable leashable) {
			Leashable.LeashData data = leashable.getLeashData();

			if (data != null && data.leashHolder != null && this.parent.containsKey(data.leashHolder.getId())) {
				union(id, data.leashHolder.getId());
			}
		}
	}
}
