package net.alexfromau.multicraft;

import com.mojang.logging.LogUtils;
import net.alexfromau.multicraft.command.MultiCraftCommand;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.tick.LevelStateHolder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;

/**
 * Mod entry point: owns the tick engine lifetime and the runtime configuration.
 *
 * <p>Workers exist only while a server runs. Starting them at class load would leave threads
 * spinning on a client that never ticks a level, and would make the singleplayer integrated server
 * inherit the dedicated server's thread budget.
 */
public final class MultiCraftMod implements ModInitializer {
	public static final String MOD_ID = "multicraft";

	private static final Logger LOGGER = LogUtils.getLogger();

	private static MultiCraftConfig config = new MultiCraftConfig();
	private static TickEngine engine = TickEngine.idle();
	private static boolean engineStarted;
	private static long lastBatchCount;

	@Override
	public void onInitialize() {
		config = MultiCraftConfig.load(FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".properties"));

		LOGGER.info("[MultiCraft] Loaded. enabled={} workers={} entities={} chunks={} blockEntities={} scheduled={} spawning={} levels={}",
			config.enabled,
			config.resolvedWorkerCount(),
			config.parallelEntities,
			config.parallelChunkTicks,
			config.parallelBlockEntities,
			config.parallelScheduledTicks,
			config.parallelSpawning,
			config.parallelLevels);

		if (config.commandsEnabled) {
			MultiCraftCommand.register();
		}

		ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
		ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);

		if (config.metricsIntervalTicks > 0) {
			ServerTickEvents.END_SERVER_TICK.register(this::onTickEnd);
		}
	}

	private void onServerStarted(MinecraftServer server) {
		if (!config.enabled || engineStarted) {
			return;
		}

		if (!server.isDedicatedServer() && !config.takeOverIntegratedServer) {
			LOGGER.info("[MultiCraft] Integrated server detected; leaving ticking sequential "
				+ "(set takeOverIntegratedServer=true to opt in)");
			return;
		}

		engine = new TickEngine(config.resolvedWorkerCount(), config.workerSpinNanos);
		engineStarted = true;
	}

	private void onServerStopping(MinecraftServer server) {
		// A dimension window left open by an interrupted tick must not outlive the server that
		// opened it, or the next world would start with level ticks queued to nobody.
		net.alexfromau.multicraft.tick.LevelWindow.reset();

		if (!engineStarted) {
			return;
		}

		engineStarted = false;
		engine.close();
		engine = TickEngine.idle();

		for (ServerLevel level : server.getAllLevels()) {
			if (level instanceof LevelStateHolder holder && holder.multicraft$state() != null) {
				holder.multicraft$state().chunkIndex.clear();
				holder.multicraft$state().entityIndex.clear();
				holder.multicraft$setState(null);
			}
		}
	}

	/**
	 * Periodic one line summary of what the parallel pipeline actually did. Off by default: it only
	 * runs when {@code metricsIntervalTicks} is set, and only writes when the mod's logger is at
	 * debug level, so it never lands in a normal server log. The numbers are cumulative counters,
	 * so the interesting part is that they keep climbing while the server ticks.
	 */
	private void onTickEnd(MinecraftServer server) {
		if (server.getTickCount() % config.metricsIntervalTicks != 0 || !LOGGER.isDebugEnabled()) {
			return;
		}

		long batches = engine.batchCount();
		long delta = batches - lastBatchCount;
		lastBatchCount = batches;
		LOGGER.debug("[MultiCraft] tick={} mspt={} batches+={} batches={} units={} workers={} levelWindows={}"
				+ " crossLevelOps={}",
			server.getTickCount(),
			String.format("%.2f", server.getAverageTickTimeNanos() / 1_000_000.0),
			delta, batches, engine.unitCount(), engine.slotCount() - 1,
			net.alexfromau.multicraft.tick.LevelWindow.windowCount(),
			net.alexfromau.multicraft.tick.LevelWindow.crossLevelOpCount());

		for (ServerLevel level : server.getAllLevels()) {
			if (!(level instanceof LevelStateHolder holder) || holder.multicraft$state() == null) {
				continue;
			}

			var state = holder.multicraft$state();
			LOGGER.debug("[MultiCraft]   {} chunkCache={} entityCache={} entities={} chunkTicks={} blockEntities={}"
					+ " scheduled={} spawnChunks={} deferred={} guards={} straddling={} chunkViews={}"
					+ " viewsCopied={} foreignReads={} queryFallbacks={} funnelBypasses={}",
				level.dimension().identifier(),
				state.chunkIndex.size(),
				state.entityIndex.entityCount(),
				state.entitiesTicked,
				state.chunksTicked,
				state.blockEntitiesTicked,
				state.scheduledTicksRun,
				state.spawnChunksTicked,
				state.deferredOps,
				state.inlineGuardHits,
				state.serialRetries,
				state.snapshots.viewCount(),
				state.snapshots.copyCount(),
				state.foreignReads,
				state.queryFallbacks,
				state.funnelBypasses);
		}
	}

	public static MultiCraftConfig config() {
		return config;
	}

	public static TickEngine engine() {
		return engine;
	}

	/** True when the parallel engine is actually running. */
	public static boolean running() {
		return engineStarted;
	}

	/**
	 * Swaps the engine at runtime, used by {@code /multicraft threads}. The old pool is shut down
	 * only after the replacement is published, so a batch that is mid flight still has its workers.
	 */
	public static void replaceEngine(TickEngine replacement) {
		TickEngine previous = engine;
		engine = replacement;
		previous.close();
	}
}
