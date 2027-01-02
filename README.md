# MultiCraft

MultiCraft is a Fabric mod that spreads Minecraft's server tick across worker threads, so the tick
no longer grinds on a single core. Entity ticking, random chunk ticking, block entities, scheduled
ticks and natural spawning all run in parallel, while dimensions tick concurrently with each other.

Each of vanilla's sequential tick loops is wrapped, split into disjoint buckets, and handed to a
worker pool. The code that actually runs is vanilla's own and stays unmodified, just on whichever
thread claimed the bucket.

## Features

* Parallel entity ticking, with vehicles and their riders always pinned to one thread.
* Parallel random chunk ticking and precipitation.
* Parallel block entity (tile entity) ticking.
* Parallel scheduled block and fluid tick queues.
* Parallel natural mob spawning and thunder checks.
* Dimensions ticked concurrently with each other.
* Every phase keeps vanilla's exact ordering, so a tick produces the same result on every run.
* Per-subsystem switches, so any single phase can be dropped back to vanilla behaviour at runtime.
* A work-stealing engine where the submitting thread joins the batch, so nested batches cannot
  deadlock and tiny batches stay cheap.
* Live inspection and tuning through `/multicraft`, no restart needed.

## Version Support

MultiCraft is built for Minecraft `26.4.1` on Fabric Loader `0.20.1` and requires Java 25. It targets
the unobfuscated 26.x line, which ships with official names, so no mappings step is involved.

The mod hooks into vanilla internals through Mixins and is written against a specific Minecraft
version. There is no compatibility layer, so running it on another version is expected to fail
outright.

By default only dedicated servers are taken over. The integrated (singleplayer) server is left
sequential unless `takeOverIntegratedServer=true`.

## Parallelised Subsystems

Each of these is a separate switch, and each has its own name in the config file and in
`/multicraft phase`:

| Phase | Config key | Command name | What it covers |
| --------------- | ------------------------ | ---------------- | ---------------------------------------------- |
| Entities | `parallelEntities` | `entities` | The entity tick loop of a level |
| Chunk ticks | `parallelChunkTicks` | `chunks` | Random ticks and precipitation in player-ticketed chunks |
| Block entities | `parallelBlockEntities` | `blockentities` | Ticking block entities |
| Scheduled ticks | `parallelScheduledTicks` | `scheduled` | Deferred block and fluid tick queues |
| Spawning | `parallelSpawning` | `spawning` | Natural mob spawning and thunder checks per chunk |
| Levels | `parallelLevels` | `levels` | Whole-dimension ticks alongside each other |

## Configuration

The mod writes `config/multicraft.properties` on first run:

```properties
enabled=true
parallelEntities=true
parallelChunkTicks=true
parallelBlockEntities=true
parallelScheduledTicks=true
parallelSpawning=true
parallelLevels=true
workerThreads=0
maxWorkerThreads=16
entitiesPerTask=16
workerSpinNanos=8000
slowPhaseWarnMillis=25.0
metricsIntervalTicks=0
commandsEnabled=true
takeOverIntegratedServer=false
```

| Key | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master kill switch. When false, every phase runs exactly like vanilla. |
| `parallelEntities` | `true` | Tick a level's entities in parallel. |
| `parallelChunkTicks` | `true` | Random block/fluid ticking of chunks in parallel. |
| `parallelBlockEntities` | `true` | Block entity ticking in parallel. |
| `parallelScheduledTicks` | `true` | Deferred block and fluid tick queues in parallel. |
| `parallelSpawning` | `true` | Natural mob spawning and thunder checks in parallel. |
| `parallelLevels` | `true` | Tick dimensions concurrently with each other. |
| `workerThreads` | `0` | Worker count. `0` resolves to `availableProcessors() - 1`. |
| `maxWorkerThreads` | `16` | Hard ceiling on workers regardless of `workerThreads`. |
| `entitiesPerTask` | `16` | Entities packed into one work unit before a chunk bucket is split. |
| `workerSpinNanos` | `8000` | Nanoseconds a worker spins before parking after finishing a batch. |
| `slowPhaseWarnMillis` | `25.0` | Log a warning when a phase waits longer than this on stragglers. |
| `metricsIntervalTicks` | `0` | Emit a per-phase timing breakdown every N ticks as DEBUG log lines. `0` disables it. Nothing is written unless the mod's logger is also at debug level. |
| `commandsEnabled` | `true` | Register the `/multicraft` command. |
| `takeOverIntegratedServer` | `false` | Also drive the singleplayer integrated server. |

The metrics line and the container open/close trace are DEBUG logs. To see them, raise the
`net.alexfromau.multicraft` logger to debug level (for example in `log4j2.xml`), and for the
metrics line also set `metricsIntervalTicks` above 0.

## Commands

Game master permission level is required.

```
/multicraft status
/multicraft levels
/multicraft on | off
/multicraft threads <count>
/multicraft phase <phase> <true|false>
```

`status` reports the engine's worker count, cumulative batches and work units, and which phases are
on. `levels` breaks the same numbers down per dimension: chunk cache size, entity cache state, an
estimate of chunk view memory, per-tick counts for each phase, plus deferred operations, guard hits
and straddling buckets. `threads` restarts the engine with a new worker count immediately, and
`phase` toggles a single subsystem without a restart.

## How It Works

1. Workers are started when the server starts and shut down when it stops. Nothing is spawned at
   class load, so a client that never ticks a level never pays for the pool.
2. Before a phase runs, the mod takes a frozen index of visible chunks and, when the phase needs
   entity queries, of entity sections. That snapshot is what lets workers read world state without
   touching live structures.
3. Items are bucketed by the chunk they belong to, then chunks are coloured on a 3x3 lattice. Two
   chunks sharing a colour are at least three chunks apart, so their one-chunk haloes cannot
   overlap. Every unit in a wave therefore touches a disjoint set of chunks, and the wave needs no
   locks or atomics on the world itself.
4. Each wave is one barrier-delimited batch, so nine waves per phase reproduce vanilla's ordering
   exactly. Entities grouped with a vehicle always tick on one thread; a group that straddles a
   chunk border cannot be coloured and is parked in a trailing serial wave.
5. Work is claimed dynamically from a shared cursor. A straggler task cannot stall the barrier while
   other threads sit idle, and a thread waiting on its own batch drains other open batches first,
   which is what makes a dimension batch that submits entity batches deadlock-free.
6. Some work cannot be confined to one chunk's own area, so it never runs on a worker. The examples
   are a block write outside the current halo, an entity crossing a portal, a ticker being
   registered, and a chunk ticket changing hands. Each one is parked and replayed on the server
   thread at the next barrier, still inside the same tick. Locks along that path are taken
   non-blockingly, and a thread that fails to get one defers instead of waiting, so no lock-ordering
   cycle can form.
7. Three pieces of state do block. Mob spawn accounting - spawn caps and the local mob counter - is
   shared by every spawning chunk and carries no position, so the colour waves cannot split it, and
   it sits under one blocking stripe. A dimension's scheduled tick queues are the same story: the
   queues are one set of maps per dimension, not per chunk, and every block in a wave that schedules
   a tick writes them, so the queues take one stripe per queue and the level's own collect and
   cleanup take it too. So is a dimension's point of interest store, which every village goal reads
   and every villager tick writes and whose distance tracker is a priority queue no chunk owns. All
   three are safe only because the guarded methods are leaves: they update a counter, put into a map
   or drain a queue and let go without touching chunks, entities or another lock.

## Benchmark

Measured on the machine this was built on: 24 logical cores, Linux, JDK 25, Minecraft 26.4.1, 16
worker helpers (the default: cores - 1, capped by `maxWorkerThreads`). Both columns are the same
world and the same load, switched with `/multicraft on` and `/multicraft off` between runs. Tick
time is vanilla's own 100-tick rolling average as reported by `/tick query`, not a number the mod
computes. CPU is the server JVM's user plus system time from `/proc/<pid>/stat` over the sample
window, divided by wall time.

| Load | Sequential | Parallel | Speed-up | Parallel CPU |
| --- | --- | --- | --- | --- |
| Light: one player, ~1,300 loaded chunks, ~300 entities | 5.32 ms/tick | 4.22 ms/tick | 1.26x | - |
| Extreme: 1,024 force-loaded chunks, a 128x128 platform, 1,500 AI mobs, 2,000 item stacks | 35.17 / 47.52 ms/tick | 16.55 / 23.61 ms/tick | 2.13x / 2.01x | 15.6-15.8 cores |

## Development

The mod is written in Java against the Fabric mod loader and Mixins, on Gradle with Fabric Loom.
No Gradle wrapper is committed, so use your own Gradle install (the project is built with 9.9.x).

```bash
gradle build
```

The jar lands in `build/libs/`. `gradle runServer` starts a throwaway dev server in `run/`, which is
gitignored.

## Installation

1. Install Fabric Loader for Minecraft 26.4.1 on a Java 25 runtime.
2. Place Fabric API and the generated `multicraft-<version>.jar` into your server's `mods` folder.
3. Start the server. The config file is written and the engine comes online with the world.

## Notes

* Thread count is capped by `maxWorkerThreads` and by the machine's core count; asking for more
  workers than cores helps nothing.
* The mod spreads the existing tick over more cores and leaves the amount of work alone, so a world
  that is already too heavy for one core can still be too heavy afterwards.
* The speedup shows up when a single tick loop already saturates a core. On a small world the cost of
  splitting can outweigh the win, so each phase has its own switch. Turn the switches off one at a
  time to find where it stops paying.
* A phase failing on a worker is rethrown on the server thread once the barrier completes, carrying
  the first failure, so crashes still report the vanilla cause.
* The integrated server is left sequential by default, since a client usually has fewer spare cores
  than a dedicated server.

## License

AGPL-3.0-only-or-later, as declared in `fabric.mod.json`. No `LICENSE` file is committed yet.

---

Developed for use with Minecraft servers running the Fabric mod loader.
