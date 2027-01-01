package net.alexfromau.multicraft;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Runtime knobs for the parallel tick pipeline.
 *
 * <p>Everything defaults to the configuration that this mod was verified with; the serial
 * switches exist so a single subsystem can be dropped back to vanilla behaviour without
 * restarting the server.
 */
public final class MultiCraftConfig {
	public static final String MOD_ID = "multicraft";

	/** Master kill switch. When false every phase runs exactly like vanilla. */
	public boolean enabled = true;
	/** Ticking entities of a level in parallel. */
	public boolean parallelEntities = true;
	/** Random block/fluid ticking of chunks in parallel. */
	public boolean parallelChunkTicks = true;
	/** Block entity (tile entity) ticking in parallel. */
	public boolean parallelBlockEntities = true;
	/** Deferred block and fluid tick queues in parallel. */
	public boolean parallelScheduledTicks = true;
	/** Natural mob spawning and thunder checks in parallel. */
	public boolean parallelSpawning = true;
	/** Tick dimensions concurrently with each other. */
	public boolean parallelLevels = true;
	/** 0 resolves to {@code availableProcessors() - 1}. */
	public int workerThreads = 0;
	/** Hard ceiling on workers regardless of {@link #workerThreads}. */
	public int maxWorkerThreads = 16;
	/** Entities packed into a single work unit before splitting a chunk bucket. */
	public int entitiesPerTask = 16;
	/** Milliseconds a worker keeps spinning before parking after finishing a batch. */
	public int workerSpinNanos = 8000;
	/** Emit per-phase timing breakdown once every N ticks. */
	public int metricsIntervalTicks = 0;
	/** Enable the /multicraft command. */
	public boolean commandsEnabled = true;
	/** Also take over the integrated (singleplayer) server, not just dedicated servers. */
	public boolean takeOverIntegratedServer = false;

	public MultiCraftConfig() {
	}

	public static MultiCraftConfig load(Path file) {
		MultiCraftConfig config = new MultiCraftConfig();
		Properties props = new Properties();

		if (Files.exists(file)) {
			try (InputStream in = Files.newInputStream(file)) {
				props.load(in);
			} catch (IOException e) {
				System.err.println("[MultiCraft] Could not read " + file + ": " + e.getMessage());
			}
		} else {
			config.write(file, props);
		}

		config.enabled = bool(props, "enabled", config.enabled);
		config.parallelEntities = bool(props, "parallelEntities", config.parallelEntities);
		config.parallelChunkTicks = bool(props, "parallelChunkTicks", config.parallelChunkTicks);
		config.parallelBlockEntities = bool(props, "parallelBlockEntities", config.parallelBlockEntities);
		config.parallelScheduledTicks = bool(props, "parallelScheduledTicks", config.parallelScheduledTicks);
		config.parallelSpawning = bool(props, "parallelSpawning", config.parallelSpawning);
		config.parallelLevels = bool(props, "parallelLevels", config.parallelLevels);
		config.workerThreads = integer(props, "workerThreads", config.workerThreads);
		config.maxWorkerThreads = integer(props, "maxWorkerThreads", config.maxWorkerThreads);
		config.entitiesPerTask = integer(props, "entitiesPerTask", config.entitiesPerTask);
		config.workerSpinNanos = integer(props, "workerSpinNanos", config.workerSpinNanos);
		config.metricsIntervalTicks = integer(props, "metricsIntervalTicks", config.metricsIntervalTicks);
		config.commandsEnabled = bool(props, "commandsEnabled", config.commandsEnabled);
		config.takeOverIntegratedServer = bool(props, "takeOverIntegratedServer", config.takeOverIntegratedServer);

		if (config.workerThreads < 0) {
			config.workerThreads = 0;
		}

		if (config.maxWorkerThreads < 1) {
			config.maxWorkerThreads = 1;
		}

		if (config.entitiesPerTask < 1) {
			config.entitiesPerTask = 1;
		}

		return config;
	}

	private void write(Path file, Properties props) {
		props.setProperty("enabled", Boolean.toString(this.enabled));
		props.setProperty("parallelEntities", Boolean.toString(this.parallelEntities));
		props.setProperty("parallelChunkTicks", Boolean.toString(this.parallelChunkTicks));
		props.setProperty("parallelBlockEntities", Boolean.toString(this.parallelBlockEntities));
		props.setProperty("parallelScheduledTicks", Boolean.toString(this.parallelScheduledTicks));
		props.setProperty("parallelSpawning", Boolean.toString(this.parallelSpawning));
		props.setProperty("parallelLevels", Boolean.toString(this.parallelLevels));
		props.setProperty("workerThreads", Integer.toString(this.workerThreads));
		props.setProperty("maxWorkerThreads", Integer.toString(this.maxWorkerThreads));
		props.setProperty("entitiesPerTask", Integer.toString(this.entitiesPerTask));
		props.setProperty("workerSpinNanos", Integer.toString(this.workerSpinNanos));
		props.setProperty("metricsIntervalTicks", Integer.toString(this.metricsIntervalTicks));
		props.setProperty("commandsEnabled", Boolean.toString(this.commandsEnabled));
		props.setProperty("takeOverIntegratedServer", Boolean.toString(this.takeOverIntegratedServer));

		try {
			Files.createDirectories(file.getParent());
			try (OutputStream out = Files.newOutputStream(file)) {
				props.store(out, "MultiCraft - entity, chunk and block entity tick parallelism");
			}
		} catch (IOException e) {
			System.err.println("[MultiCraft] Could not write " + file + ": " + e.getMessage());
		}
	}

	public int resolvedWorkerCount() {
		int available = Runtime.getRuntime().availableProcessors() - 1;
		int wanted = this.workerThreads > 0 ? this.workerThreads : available;
		return Math.max(1, Math.min(wanted, Math.min(this.maxWorkerThreads, available)));
	}

	private static boolean bool(Properties props, String key, boolean fallback) {
		String value = props.getProperty(key);
		return value == null ? fallback : Boolean.parseBoolean(value.trim());
	}

	private static int integer(Properties props, String key, int fallback) {
		try {
			String value = props.getProperty(key);
			return value == null ? fallback : Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}
}
