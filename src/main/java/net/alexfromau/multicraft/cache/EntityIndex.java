package net.alexfromau.multicraft.cache;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.Arrays;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

/**
 * Our own entity spatial cache.
 *
 * <p>Vanilla keeps entities in a section map backed by a hash map plus a sorted set, and every
 * entity that walks across a section border edits both. While ticking is sequential that is free;
 * once entities tick in parallel it is a data race on live containers that can corrupt the sorted
 * set outright.
 *
 * <p>Instead of locking every query, the index is frozen once per tick: buckets are copied into
 * flat arrays that nobody writes to during a phase, so entity queries from any number of workers
 * are plain array reads with no contention and no barriers. Structural edits that entities try to
 * make during a phase are parked and replayed at the barrier, which keeps the frozen view valid
 * for the whole phase.
 *
 * <p>Because a moved entity stays in its old bucket for the rest of the tick, queries pad their
 * box by one section in every direction. Vanilla already pads by two blocks for the same reason;
 * this just widens the margin to cover a full tick of movement.
 */
public final class EntityIndex {
	private static final int PAD_SECTIONS = 1;

	private Bucket[] buckets = new Bucket[0];
	private long[] keys = new long[0];
	private int entityCount;
	private boolean ready;
	private long rebuilds;

	/**
	 * Rebuilds from the live section storage. Server thread only, called between phases, so reading
	 * the unsynchronised section map here is safe.
	 */
	public void build(Long2ObjectMap<EntitySection<Entity>> sections) {
		int bucketCount = 0;

		for (EntitySection<Entity> section : sections.values()) {
			if (!section.isEmpty() && section.getStatus().isAccessible()) {
				bucketCount++;
			}
		}

		if (bucketCount > this.buckets.length) {
			this.buckets = new Bucket[bucketCount + 16];
		}

		int used = 0;
		int total = 0;

		for (Long2ObjectMap.Entry<EntitySection<Entity>> entry : sections.long2ObjectEntrySet()) {
			EntitySection<Entity> section = entry.getValue();

			if (section.isEmpty() || !section.getStatus().isAccessible()) {
				continue;
			}

			java.util.ArrayList<Entity> collected = new java.util.ArrayList<>(4);
			section.getEntities(new AABB(-1.0E9, -1.0E9, -1.0E9, 1.0E9, 1.0E9, 1.0E9), entity -> {
				collected.add(entity);
				return net.minecraft.util.Continuation.CONTINUE;
			});

			if (collected.isEmpty()) {
				continue;
			}

			Bucket bucket = this.buckets[used] == null ? new Bucket() : this.buckets[used];
			bucket.key = entry.getLongKey();
			bucket.entities = collected.toArray(new Entity[0]);
			this.buckets[used] = bucket;
			used++;
			total += bucket.entities.length;
		}

		Arrays.sort(this.buckets, 0, used, (a, b) -> Long.compare(a.key, b.key));

		if (this.keys.length < used) {
			this.keys = new long[used + 16];
		}

		for (int i = 0; i < used; i++) {
			this.keys[i] = this.buckets[i].key;
		}

		this.entityCount = total;
		this.usedBuckets = used;
		this.ready = true;
		this.rebuilds++;
	}

	private int usedBuckets;

	public void clear() {
		this.usedBuckets = 0;
		this.entityCount = 0;
		this.ready = false;
	}

	public boolean isReady() {
		return this.ready;
	}

	public int entityCount() {
		return this.entityCount;
	}

	public long rebuildCount() {
		return this.rebuilds;
	}

	/** Box query, served entirely from frozen arrays. */
	public void get(AABB box, AbortableIterationConsumer<Entity> consumer) {
		get(EntityTypeTest.forClass(Entity.class), box, consumer);
	}

	public <U extends Entity> void get(EntityTypeTest<Entity, U> type, AABB box, AbortableIterationConsumer<U> consumer) {
		int xMin = SectionPos.posToSectionCoord(box.minX - 2.0 - PAD_SECTIONS * 16.0);
		int yMin = SectionPos.posToSectionCoord(box.minY - 4.0 - PAD_SECTIONS * 16.0);
		int zMin = SectionPos.posToSectionCoord(box.minZ - 2.0 - PAD_SECTIONS * 16.0);
		int xMax = SectionPos.posToSectionCoord(box.maxX + 2.0 + PAD_SECTIONS * 16.0);
		int yMax = SectionPos.posToSectionCoord(box.maxY + PAD_SECTIONS * 16.0);
		int zMax = SectionPos.posToSectionCoord(box.maxZ + 2.0 + PAD_SECTIONS * 16.0);

		for (int x = xMin; x <= xMax; x++) {
			long from = SectionPos.asLong(x, 0, 0);
			long to = SectionPos.asLong(x, -1, -1);
			int lo = lowerBound(from);
			int hi = upperBound(to);

			for (int i = lo; i < hi; i++) {
				Bucket bucket = this.buckets[i];
				int y = SectionPos.y(bucket.key);
				int z = SectionPos.z(bucket.key);

				if (y < yMin || y > yMax || z < zMin || z > zMax) {
					continue;
				}

				for (Entity entity : bucket.entities) {
					if (!entity.getBoundingBox().intersects(box)) {
						continue;
					}

					U match = type.tryCast(entity);

					if (match != null && consumer.accept(match).shouldAbort()) {
						return;
					}
				}
			}
		}
	}

	public <U extends Entity> void get(EntityTypeTest<Entity, U> type, AbortableIterationConsumer<U> consumer) {
		for (int i = 0; i < this.usedBuckets; i++) {
			for (Entity entity : this.buckets[i].entities) {
				U match = type.tryCast(entity);

				if (match != null && consumer.accept(match).shouldAbort()) {
					return;
				}
			}
		}
	}

	private int lowerBound(long key) {
		int lo = 0;
		int hi = this.usedBuckets;

		while (lo < hi) {
			int mid = (lo + hi) >>> 1;

			if (this.keys[mid] < key) {
				lo = mid + 1;
			} else {
				hi = mid;
			}
		}

		return lo;
	}

	private int upperBound(long key) {
		int lo = 0;
		int hi = this.usedBuckets;

		while (lo < hi) {
			int mid = (lo + hi) >>> 1;

			if (this.keys[mid] <= key) {
				lo = mid + 1;
			} else {
				hi = mid;
			}
		}

		return lo;
	}

	private static final class Bucket {
		long key;
		Entity[] entities = new Entity[0];
	}
}
