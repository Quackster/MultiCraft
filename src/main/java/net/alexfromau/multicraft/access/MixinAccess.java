package net.alexfromau.multicraft.access;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.alexfromau.multicraft.mixin.EntitySectionStorageAccessor;
import net.alexfromau.multicraft.mixin.LevelChunkSectionAccessor;
import net.alexfromau.multicraft.mixin.PersistentEntitySectionManagerAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

/**
 * Narrow casting seam for the mixin accessors.
 *
 * <p>This lives outside the mixin package on purpose: a package declared in a mixin config may not
 * hold ordinary classes, so the accessors stay in {@code ...multicraft.mixin} and the code that
 * calls them through an instance cast lives here.
 *
 * <p>Mixin accessors are instance methods, so reaching one from the caches means casting the
 * target object. Keeping the casts here means a field rename in a future mapping shows up in one
 * file instead of scattered through the tick code.
 */
public final class MixinAccess {
	private MixinAccess() {
	}

	public static PalettedContainer<BlockState> sectionStates(LevelChunkSection section) {
		return ((LevelChunkSectionAccessor) section).multicraft$states();
	}

	@SuppressWarnings("unchecked")
	public static Long2ObjectMap<EntitySection<net.minecraft.world.entity.Entity>> sections(
		EntitySectionStorage<?> storage
	) {
		return (Long2ObjectMap<EntitySection<net.minecraft.world.entity.Entity>>) (Object)
			((EntitySectionStorageAccessor) storage).multicraft$sections();
	}

	/** The live section map behind an entity getter, used to refill the frozen cache. */
	public static Long2ObjectMap<EntitySection<net.minecraft.world.entity.Entity>> sectionsOf(
		PersistentEntitySectionManager<net.minecraft.world.entity.Entity> manager
	) {
		return sections(((PersistentEntitySectionManagerAccessor) manager).multicraft$sectionStorage());
	}

	@SuppressWarnings("unchecked")
	public static EntitySectionStorage<net.minecraft.world.entity.Entity> storageOf(
		PersistentEntitySectionManager<net.minecraft.world.entity.Entity> manager
	) {
		return (EntitySectionStorage<net.minecraft.world.entity.Entity>)
			((PersistentEntitySectionManagerAccessor) manager).multicraft$sectionStorage();
	}
}
