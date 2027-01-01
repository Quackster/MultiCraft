package net.alexfromau.multicraft.command;

import com.mojang.brigadier.CommandDispatcher;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.commands.arguments.StringArgument;
import net.alexfromau.multicraft.MultiCraftConfig;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.access.MixinAccess;
import net.alexfromau.multicraft.cache.EntityIndex;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.LevelStateHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

/** {@code /multicraft}: inspect, tune and switch off the parallel ticker without a restart. */
public final class MultiCraftCommand {
	private MultiCraftCommand() {
	}

	public static void register() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
			register(dispatcher));
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("multicraft")
			.requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS))
			.then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
			.then(Commands.literal("levels").executes(ctx -> levels(ctx.getSource())))
			.then(Commands.literal("parity")
				.executes(ctx -> parity(ctx.getSource(), 500))
				.then(Commands.argument("samples", IntegerArgument.integer(1, 20000))
					.executes(ctx -> parity(ctx.getSource(), IntegerArgument.getInteger(ctx, "samples")))))
			.then(Commands.literal("menutest")
				.then(Commands.argument("pos", BlockPosArgument.blockPos())
					.executes(ctx -> menuTest(ctx.getSource(), BlockPosArgument.getBlockPos(ctx, "pos")))))
			.then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource(), true)))
			.then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource(), false)))
			.then(Commands.literal("threads")
				.then(Commands.argument("count", IntegerArgument.integer(0, 64))
					.executes(ctx -> threads(ctx.getSource(), IntegerArgument.getInteger(ctx, "count")))))
			.then(Commands.literal("phase")
				.then(Commands.argument("phase", StringArgument.word())
					.then(Commands.argument("enabled", BooleanArgument.bool())
						.executes(ctx -> phase(ctx.getSource(),
							StringArgument.getString(ctx, "phase"),
							BooleanArgument.getBool(ctx, "enabled")))))));
	}

	private static int status(CommandSourceStack source) {
		MultiCraftConfig config = MultiCraftMod.config();
		TickEngine engine = MultiCraftMod.engine();

		source.sendSuccess(() -> Component.literal("MultiCraft").withStyle(ChatFormatting.GOLD), false);
		line(source, "enabled", Boolean.toString(config.enabled));

		// Vanilla's own 100 tick rolling average, so this is the same number a viewer of the debug
		// screen sees, not a number measured by this mod.
		double mspt = source.getServer().getAverageTickTimeNanos() / 1_000_000.0;
		line(source, "average tick time", String.format(java.util.Locale.ROOT, "%.2f ms (%.2f TPS)",
			mspt, mspt <= 0.0 ? 20.0 : Math.min(20.0, 1000.0 / mspt)));
		line(source, "worker helpers", Integer.toString(engine.slotCount() - 1));
		line(source, "batches run", Long.toString(engine.batchCount()));
		line(source, "work units run", Long.toString(engine.unitCount()));
		line(source, "entities", Boolean.toString(config.parallelEntities));
		line(source, "chunk ticks", Boolean.toString(config.parallelChunkTicks));
		line(source, "block entities", Boolean.toString(config.parallelBlockEntities));
		line(source, "scheduled ticks", Boolean.toString(config.parallelScheduledTicks));
		line(source, "spawning", Boolean.toString(config.parallelSpawning));
		line(source, "levels", Boolean.toString(config.parallelLevels));
		return 1;
	}

	private static int levels(CommandSourceStack source) {
		for (ServerLevel level : source.getServer().getAllLevels()) {
			if (!(level instanceof LevelStateHolder holder) || holder.multicraft$state() == null) {
				continue;
			}

			LevelState state = holder.multicraft$state();
			source.sendSuccess(() -> Component.literal(level.dimension().identifier().toString())
				.withStyle(ChatFormatting.AQUA), false);
			line(source, "chunk cache", Integer.toString(state.chunkIndex.size()));
			line(source, "entity cache", state.entityIndex.isReady()
				? state.entityIndex.entityCount() + " in " + state.entityIndex.rebuildCount() + " rebuilds"
				: "cold");
			line(source, "chunk views (MB est.)", String.format(
				"%.1f", state.snapshots.viewCount() * 0.02));
			line(source, "ticked e/c/be/tick/spawn",
				state.entitiesTicked + "/" + state.chunksTicked + "/" + state.blockEntitiesTicked
					+ "/" + state.scheduledTicksRun + "/" + state.spawnChunksTicked);
			line(source, "deferred ops", Long.toString(state.deferredOps));
			line(source, "guard hits", Long.toString(state.inlineGuardHits));
			line(source, "straddling buckets", Long.toString(state.serialRetries));
			line(source, "foreign chunk reads", Long.toString(state.foreignReads));
			line(source, "chunk funnel bypasses", Long.toString(state.funnelBypasses));
		}

		return 1;
	}

	/**
	 * Opens a container for the player without a client, then reports what the server thinks.
	 *
	 * <p>Run as {@code execute as @p at @s run multicraft menutest ~ ~3 ~}. The open goes through the
	 * same {@code Player.openMenu} a right click does, so if the server is going to close the menu on
	 * the next tick, it will close it here too and the log line from the player mixin names the
	 * caller.
	 */
	private static int menuTest(CommandSourceStack source, BlockPos pos) {
		net.minecraft.server.level.ServerPlayer player = source.getPlayer();

		if (player == null) {
			source.sendFailure(Component.literal("menutest has to run as a player: execute as @p at @s run ..."));
			return 0;
		}

		net.minecraft.world.level.block.entity.BlockEntity blockEntity = source.getLevel().getBlockEntity(pos);

		if (!(blockEntity instanceof net.minecraft.world.MenuProvider provider)) {
			source.sendFailure(Component.literal("no menu provider at " + pos.toShortString() + " (found " + blockEntity + ")"));
			return 0;
		}

		java.util.OptionalInt id = player.openMenu(provider);
		String state = player.containerMenu.getClass().getSimpleName()
			+ " valid=" + player.containerMenu.stillValid(player);
		source.sendSuccess(() -> Component.literal("openMenu -> " + id + ", containerMenu now " + state), true);
		return 1;
	}

	/**
	 * Compares what the frozen entity cache answers with what vanilla's live section storage answers,
	 * for the same boxes, right now.
	 *
	 * <p>Every mob decision — a zombie picking a villager, a villager running away, an arrow hitting
	 * something — is a box query, so if the cache drops or adds an entity, mobs go quietly blind
	 * without any error. A fresh cache is rebuilt here and compared box by box; the cache the workers
	 * actually use is compared too, which is expected to differ by however far things moved since the
	 * tick it was built for.
	 */
	private static int parity(CommandSourceStack source, int samples) {
		ServerLevel level = source.getLevel();

		if (!(level instanceof LevelStateHolder holder) || holder.multicraft$state() == null) {
			source.sendFailure(Component.literal("MultiCraft has no state for this level yet"));
			return 0;
		}

		LevelState state = holder.multicraft$state();
		net.minecraft.world.level.entity.PersistentEntitySectionManager<Entity> manager =
			((net.alexfromau.multicraft.mixin.ServerLevelAccessor) level).multicraft$entityManager();
		net.minecraft.world.level.entity.EntitySectionStorage<Entity> storage = MixinAccess.storageOf(manager);

		List<Entity> everything = new ArrayList<>();
		storage.getEntities(new AABB(-1.0E7, -1.0E7, -1.0E7, 1.0E7, 1.0E7, 1.0E7), entity -> {
			if (everything.size() >= 50000) {
				return net.minecraft.util.Continuation.ABORT;
			}

			everything.add(entity);
			return net.minecraft.util.Continuation.CONTINUE;
		});

		EntityIndex fresh = new EntityIndex();
		fresh.build(MixinAccess.sectionsOf(manager));

		EntityTypeTest<Entity, LivingEntity> mobTest = EntityTypeTest.forClass(LivingEntity.class);
		int stride = Math.max(1, everything.size() / samples);
		int boxes = 0;
		Report freshReport = new Report();
		Report liveReport = new Report();
		Report typedReport = new Report();

		for (int i = 0; i < everything.size() && boxes < samples; i += stride) {
			Entity entity = everything.get(i);
			boxes++;

			AABB box = entity.getBoundingBox().inflate(4.0);
			freshReport.add("fresh", box, idsOf(storage, box), idsOf(fresh, box));
			typedReport.add("typed", box, idsOf(storage, mobTest, box), idsOf(fresh, mobTest, box));

			if (state.entityIndex.isReady()) {
				liveReport.add("tick", box, idsOf(storage, box), idsOf(state.entityIndex, box));
			}
		}

		line(source, "level", level.dimension().identifier().toString());
		line(source, "entities in level", Integer.toString(everything.size()));
		line(source, "boxes tested", Integer.toString(boxes));
		line(source, "fresh cache", freshReport.describe());
		line(source, "fresh cache (mobs only)", typedReport.describe());
		line(source, "cache workers read", liveReport.describe() + " (built for tick " + state.tickId + ")");

		for (String example : freshReport.examples) {
			line(source, "  mismatch", example);
		}

		return 1;
	}

	private static it.unimi.dsi.fastutil.ints.IntSet idsOf(
		net.minecraft.world.level.entity.EntitySectionStorage<Entity> storage, AABB box
	) {
		it.unimi.dsi.fastutil.ints.IntOpenHashSet found = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
		storage.getEntities(box, entity -> {
			found.add(entity.getId());
			return net.minecraft.util.Continuation.CONTINUE;
		});
		return found;
	}

	private static <U extends Entity> it.unimi.dsi.fastutil.ints.IntSet idsOf(
		net.minecraft.world.level.entity.EntitySectionStorage<Entity> storage, EntityTypeTest<Entity, U> test, AABB box
	) {
		it.unimi.dsi.fastutil.ints.IntOpenHashSet found = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
		storage.getEntities(test, box, entity -> {
			found.add(entity.getId());
			return net.minecraft.util.Continuation.CONTINUE;
		});
		return found;
	}

	private static it.unimi.dsi.fastutil.ints.IntSet idsOf(EntityIndex index, AABB box) {
		it.unimi.dsi.fastutil.ints.IntOpenHashSet found = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
		index.get(box, entity -> {
			found.add(entity.getId());
			return net.minecraft.util.Continuation.CONTINUE;
		});
		return found;
	}

	private static <U extends Entity> it.unimi.dsi.fastutil.ints.IntSet idsOf(
		EntityIndex index, EntityTypeTest<Entity, U> test, AABB box
	) {
		it.unimi.dsi.fastutil.ints.IntOpenHashSet found = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
		index.get(test, box, entity -> {
			found.add(entity.getId());
			return net.minecraft.util.Continuation.CONTINUE;
		});
		return found;
	}

	/** One box's worth of differences, summarised across all boxes. */
	private static final class Report {
		private int boxesDiffer;
		private int missing;
		private int extra;
		private final List<String> examples = new ArrayList<>();

		void add(String kind, AABB box, it.unimi.dsi.fastutil.ints.IntSet live, it.unimi.dsi.fastutil.ints.IntSet cached) {
			int lost = 0;
			int gained = 0;

			for (int id : live) {
				if (!cached.contains(id)) {
					lost++;
				}
			}

			for (int id : cached) {
				if (!live.contains(id)) {
					gained++;
				}
			}

			if (lost + gained == 0) {
				return;
			}

			this.boxesDiffer++;
			this.missing += lost;
			this.extra += gained;

			if (this.examples.size() < 3) {
				this.examples.add("at " + String.format(java.util.Locale.ROOT, "%.1f %.1f %.1f: missing %d, extra %d",
					box.minX, box.minY, box.minZ, lost, gained));
			}
		}

		String describe() {
			return this.boxesDiffer + " of boxes differ (missing " + this.missing + ", extra " + this.extra + ")";
		}
	}

	private static int setEnabled(CommandSourceStack source, boolean enabled) {
		MultiCraftMod.config().enabled = enabled;
		source.sendSuccess(() -> Component.literal("MultiCraft enabled = " + enabled), true);
		return 1;
	}

	private static int phase(CommandSourceStack source, String phase, boolean enabled) {
		MultiCraftConfig config = MultiCraftMod.config();
		boolean known = true;

		switch (phase.toLowerCase(java.util.Locale.ROOT)) {
			case "entities" -> config.parallelEntities = enabled;
			case "chunks" -> config.parallelChunkTicks = enabled;
			case "blockentities" -> config.parallelBlockEntities = enabled;
			case "scheduled" -> config.parallelScheduledTicks = enabled;
			case "spawning" -> config.parallelSpawning = enabled;
			case "levels" -> config.parallelLevels = enabled;
			default -> known = false;
		}

		if (!known) {
			source.sendFailure(Component.literal("Unknown phase '" + phase
				+ "'. Try entities, chunks, blockentities, scheduled, spawning or levels."));
			return 0;
		}

		source.sendSuccess(() -> Component.literal("MultiCraft phase '" + phase + "' = " + enabled), true);
		return 1;
	}

	private static int threads(CommandSourceStack source, int count) {
		MultiCraftConfig config = MultiCraftMod.config();
		config.workerThreads = count;

		if (!MultiCraftMod.running()) {
			source.sendSuccess(() -> Component.literal("Stored workerThreads = " + count
				+ " (engine not running yet, it will pick this up on world load)"), true);
			return 1;
		}

		MultiCraftMod.engine().close();
		replaceEngine(new TickEngine(Math.max(0, count), config.workerSpinNanos));

		source.sendSuccess(() -> Component.literal("MultiCraft engine restarted with " + count + " helper threads"),
			true);
		return 1;
	}

	private static void replaceEngine(TickEngine replacement) {
		MultiCraftMod.replaceEngine(replacement);
	}

	private static void line(CommandSourceStack source, String key, String value) {
		source.sendSuccess(() -> Component.literal("  " + key + ": ").withStyle(ChatFormatting.GRAY)
			.append(Component.literal(value).withStyle(ChatFormatting.WHITE)), false);
	}
}
