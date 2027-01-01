package net.alexfromau.multicraft.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.alexfromau.multicraft.MultiCraftMod;
import net.alexfromau.multicraft.engine.TickEngine;
import net.alexfromau.multicraft.tick.Guards;
import net.alexfromau.multicraft.tick.LevelState;
import net.alexfromau.multicraft.tick.LevelStateHolder;
import net.alexfromau.multicraft.tick.Phase;
import net.alexfromau.multicraft.tick.TickContext;
import net.alexfromau.multicraft.tick.TickScheduler;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The chunk loop of {@code ServerChunkCache.tickChunks}, which is the
 * {@code for chunk in world.loadedchunks} loop, plus the spawning loop next to it.
 *
 * <p>The chunk loop is a single {@code forEachBlockTickingChunk} call. Wrapping it means vanilla's
 * own chunk selection runs unchanged to fill a list, and only the body, {@code level.tickChunk},
 * moves onto worker threads.
 *
 * <p>The spawning loop is per chunk with no single call to wrap, so the shuffled candidate list is
 * captured once, dispatched, and the per chunk call is then skipped for that tick.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {
	private static final Logger LOGGER = LogUtils.getLogger();

	@Shadow
	public ServerLevel level;

	@Shadow
	public ChunkMap chunkMap;

	@Shadow
	@Final
	private List<LevelChunk> spawningChunks;

	@WrapOperation(
		method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V")
	)
	private void multicraft$chunkEnvironment(
		final ChunkMap owner, final Consumer<LevelChunk> vanillaBody, final Operation<Void> original
	) {
		LevelState state = this.multicraft$levelState();

		if (state == null || !MultiCraftMod.config().parallelChunkTicks) {
			original.call(owner, vanillaBody);
			return;
		}

		// Reuse vanilla's own selection walk, but collect instead of ticking.
		List<LevelChunk> chunks = new ArrayList<>(512);
		this.chunkMap.forEachBlockTickingChunk(chunks::add);
		int tickSpeed = this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
		TickScheduler.chunkTick(state, chunks, tickSpeed, (chunk, speed) -> this.level.tickChunk(chunk, speed));
	}

	/**
	 * The candidate list is gathered once a tick, which makes it the natural place to reopen the
	 * batch: whatever the previous tick did with its list is forgotten here, so a tick that skips
	 * spawning altogether can never be left stuck behind a stale "already dispatched" marker.
	 */
	@WrapOperation(
		method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;collectSpawningChunks(Ljava/util/List;)V")
	)
	private void multicraft$reopenSpawnBatch(
		final ChunkMap owner, final List<LevelChunk> collected, final Operation<Void> original
	) {
		original.call(owner, collected);
		LevelState state = this.multicraft$levelState();

		if (state != null) {
			state.spawnBatch.clear();
			state.spawnDispatched = false;
		}
	}

	@WrapOperation(
		method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;shuffle(Ljava/util/List;Lnet/minecraft/util/RandomSource;)V")
	)
	private void multicraft$captureSpawnBatch(
		final List<LevelChunk> list, final net.minecraft.util.RandomSource random, final Operation<Void> original
	) {
		original.call(list, random);
		LevelState state = this.multicraft$levelState();

		if (state == null || !MultiCraftMod.config().parallelSpawning || list.isEmpty()) {
			return;
		}

		state.spawnBatch.clear();
		state.spawnBatch.addAll(list);
	}

	@WrapOperation(
		method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/server/level/ServerChunkCache;tickSpawningChunk(Lnet/minecraft/world/level/chunk/LevelChunk;Ljava/util/List;Lnet/minecraft/world/level/NaturalSpawner$SpawnState;)V")
	)
	private void multicraft$spawning(
		final ServerChunkCache self, final LevelChunk chunk, final List<MobCategory> categories,
		final NaturalSpawner.SpawnState spawnState, final Operation<Void> original
	) {
		LevelState state = this.multicraft$levelState();

		if (state == null || !MultiCraftMod.config().parallelSpawning) {
			original.call(self, chunk, categories, spawnState);
			return;
		}

		// The whole batch went out on the first call of this tick, so the rest of vanilla's loop has
		// to be skipped rather than run again; a chunk would otherwise spawn twice in one tick.
		if (state.spawnDispatched) {
			return;
		}

		if (state.spawnBatch.isEmpty()) {
			original.call(self, chunk, categories, spawnState);
			return;
		}

		state.spawnDispatched = true;
		List<LevelChunk> batch = new ArrayList<>(state.spawnBatch);
		state.spawnBatch.clear();
		TickScheduler.spawnTick(state, batch, 0,
			(spawnChunk, ignored) -> original.call(self, spawnChunk, categories, spawnState));
	}

	/**
	 * Keeps threads inside parallel tick work off vanilla's blocking chunk lookup.
	 *
	 * <p>{@code ServerChunkCache.getChunk} starts with
	 * {@code if (Thread.currentThread() != this.mainThread) return CompletableFuture.supplyAsync(..., mainThreadProcessor).join();}.
	 * Off the server thread that hands the lookup to the server thread and waits for it to run, and
	 * during a parallel phase the server thread is parked on the barrier waiting for the very thread
	 * that is waiting. Nothing else unblocks it: the barrier never closes and the server freezes with
	 * a client sitting on the joining screen. This was found by dumping the threads of a stalled
	 * barrier, not by reading the code, because vanilla only ever calls this from its own thread.
	 *
	 * <p>The other half is the main-thread path itself, which the submitting thread used to fall
	 * into while it was working through a batch. There the lookup does not block, it fails: bringing
	 * in an unloaded chunk needs a ticket add, ticket adds are parked for the barrier while parallel
	 * work is in progress, so the holder never appears and vanilla throws
	 * {@code No chunk holder after ticket has been added}. See {@link #multicraft$readerIsWorker()}.
	 */
	@Inject(
		method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
		at = @At("HEAD"),
		cancellable = true
	)
	private void multicraft$serveChunkFromCache(
		final int x, final int z, final ChunkStatus status, final boolean create,
		final CallbackInfoReturnable<ChunkAccess> cir
	) {
		if (!this.multicraft$readerIsWorker()) {
			return;
		}

		LevelState state = this.multicraft$ownLevelState();

		// A worker is answered here no matter what, including with null for a chunk that is simply
		// not loaded: falling through to vanilla is the deadlock this injection exists to prevent.
		cir.setReturnValue(state == null ? null : state.chunkIndex.serve(this.level, x, z, create));
	}

	/**
	 * {@code getChunkNow} is the second main-thread-only lookup, and unlike {@code getChunk} it
	 * silently answers null instead of waiting. Vanilla uses it for "give me the chunk if it is
	 * already loaded, never generate one", which is exactly what pathfinding asks:
	 * {@code PathNavigationRegion} fills its whole chunk grid this way and
	 * {@code GroundPathNavigation.createPath} returns null outright when it gets nothing.
	 *
	 * <p>Off the server thread that null is not "not loaded", it is "wrong thread", so mobs on a
	 * worker could not build a path, could not pick a stroll target, saw an empty world through the
	 * navigation region, and so stood perfectly still. Every mob goal is behind one of those two
	 * calls, which is why mobs did not merely move badly but did not move at all, and why nothing in
	 * the log complained about it. Game event dispatch and vibration listeners look chunks up the same
	 * way and were equally blind.
	 */
	@Inject(method = "getChunkNow(II)Lnet/minecraft/world/level/chunk/LevelChunk;", at = @At("HEAD"), cancellable = true)
	private void multicraft$serveChunkNowFromCache(
		final int x, final int z, final CallbackInfoReturnable<LevelChunk> cir
	) {
		if (!this.multicraft$readerIsWorker()) {
			return;
		}

		LevelState state = this.multicraft$ownLevelState();
		cir.setReturnValue(state == null ? null : state.chunkIndex.lookup(x, z));
	}

	/** The same wait, one level down: off-thread callers join the future this hands back. */
	@Inject(
		method = "getChunkFuture(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Ljava/util/concurrent/CompletableFuture;",
		at = @At("HEAD"),
		cancellable = true
	)
	private void multicraft$serveChunkFutureFromCache(
		final int x, final int z, final ChunkStatus status, final boolean create,
		final CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir
	) {
		if (!this.multicraft$readerIsWorker()) {
			return;
		}

		LevelState state = this.multicraft$ownLevelState();
		ChunkAccess cached = state == null
			? null
			: (create ? state.chunkIndex.serve(this.level, x, z, true) : state.chunkIndex.lookup(x, z));

		if (cached == null) {
			// Handing back a chunk that does not exist would be worse than the vanilla answer for a
			// chunk that is still on its way: callers expect either a chunk or a failure.
			cir.setReturnValue(CompletableFuture.completedFuture(
				ChunkResult.<ChunkAccess>error("Chunk not cached for a parallel tick")));
			return;
		}

		cir.setReturnValue(CompletableFuture.completedFuture(ChunkResult.of(cached)));
	}

	/**
	 * True when the calling thread is taking part in parallel tick work.
	 *
	 * <p>Slot 0 belongs to whoever submitted a batch, which is the server thread, and the submitting
	 * thread does not sit out its own batch: it drains units itself and, while it waits on its
	 * barrier, helps drain any other open batch. So slot 0 does not mean "the server thread between
	 * ticks". While it is inside a batch it is ticking a dimension exactly like a helper, and it is
	 * not the thread vanilla's chunk futures are completed by.
	 *
	 * <p>Falling through to vanilla from there is what crashed the server: {@code getChunk} adds a
	 * load ticket and waits for the holder, the ticket add is parked for the barrier because parallel
	 * work is in progress, so the holder never appears, and vanilla throws
	 * {@code No chunk holder after ticket has been added} out of a villager's bed check. The thread
	 * is also on the wrong side of the barrier to run the chunk generation that future waits on.
	 *
	 * <p>The test is therefore whether this thread is inside our tick work at all: a non-zero slot,
	 * a thread inside {@code dispatch} (the submitter, or a helper draining someone else's batch),
	 * or a unit running inline on the dimension's own thread. This covers the gaps between phases
	 * too, where a helper thread owns the whole dimension tick and the submitter is ticking a level
	 * of its own. A thread outside all of them is the server thread in its ordinary tick and keeps
	 * vanilla's behaviour exactly.
	 */
	private boolean multicraft$readerIsWorker() {
		return MultiCraftMod.running()
			&& MultiCraftMod.config().enabled
			&& multicraft$insideParallelWork();
	}

	/**
	 * True when this thread is taking part in parallel tick work right now, without asking whether
	 * the mod is switched on.
	 *
	 * <p>The interceptions above only hand out cache answers while the mod is running and enabled,
	 * which is right for behaviour: with the mod off there is no parallel work to protect. The
	 * funnel tripwire wants the bare fact instead, because a gate that stopped matching is exactly
	 * one of the ways the funnel can end up bypassed.
	 */
	private static boolean multicraft$insideParallelWork() {
		return TickContext.active() || TickEngine.sharesWork();
	}

	/**
	 * Tripwire for the chunk funnel.
	 *
	 * <p>{@code getChunkFutureMainThread} is vanilla's main-thread chunk lookup, the one that adds a
	 * load ticket, runs distance manager updates and waits on the holder. Both vanilla entry points,
	 * {@code getChunk} and {@code getChunkFuture}, are answered from the frozen chunk index before
	 * they can reach it for any thread that is inside our parallel tick work. A thread inside that
	 * work arriving here therefore means an interception was missed: a new vanilla call path, a
	 * narrowed worker test, or the config gates disagreeing with a batch that is still running.
	 *
	 * <p>Continuing is what the villager crash looked like: the load ticket vanilla adds is parked
	 * for the barrier, so no holder ever appears and vanilla throws {@code No chunk holder after
	 * ticket has been added} from inside whatever was ticking. When the holder does exist it is
	 * worse, because the worker then polls the main thread executor and the same lookup cache on
	 * the chunk source is rewritten from several threads at once. So the bypass is counted on the
	 * level, logged with the calling stack, and stopped here under a message that names the
	 * invariant instead of being continued into a less diagnosable failure.
	 */
	@Inject(
		method = "getChunkFutureMainThread(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Ljava/util/concurrent/CompletableFuture;",
		at = @At("HEAD")
	)
	private void multicraft$tripwireChunkLookup(
		final int x, final int z, final ChunkStatus status, final boolean loadOrGenerate,
		final CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir
	) {
		if (!multicraft$insideParallelWork()) {
			return;
		}

		LevelState state = this.multicraft$ownLevelState();

		if (state != null) {
			state.funnelBypasses++;
		}

		String message = "MultiCraft chunk funnel bypassed: " + Thread.currentThread().getName()
			+ " reached vanilla's main-thread chunk lookup for chunk (" + x + ", " + z + ") at " + status
			+ " (load=" + loadOrGenerate + ") while taking part in parallel tick work; "
			+ "this thread should have been served from the frozen chunk index";
		LOGGER.error(message, new Throwable("Chunk funnel bypass call stack"));
		throw new IllegalStateException(message);
	}

	/**
	 * The state of the dimension this chunk source belongs to, which is not necessarily the one this
	 * thread is ticking: an entity walking into a portal reads the other dimension's chunks.
	 */
	private @Nullable LevelState multicraft$ownLevelState() {
		return this.level instanceof LevelStateHolder holder ? holder.multicraft$state() : null;
	}

	/**
	 * Parks the "this block changed, tell the players" bookkeeping.
	 *
	 * <p>{@code chunkHoldersToBroadcast} is a plain {@code ReferenceOpenHashSet} per dimension that
	 * vanilla walks at the end of the chunk loop. It only ever adds to it from the server thread, so
	 * with two threads in the same dimension one of them adds while the other is mid iteration and
	 * the iterator throws. The add is only bookkeeping for a client packet, so replaying it at the
	 * barrier keeps it inside the same tick.
	 */
	@Inject(method = "blockChanged(Lnet/minecraft/core/BlockPos;)V", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkBlockChanged(final net.minecraft.core.BlockPos pos, final CallbackInfo ci) {
		if (!TickEngine.sharesWork()) {
			return;
		}

		ServerChunkCache self = (ServerChunkCache) (Object) this;
		net.minecraft.core.BlockPos copy = pos.immutable();
		Guards.defer(() -> self.blockChanged(copy));
		ci.cancel();
	}

	/**
	 * Light updates land on the same set. Vanilla already hands these to the server thread, but that
	 * can still be while a worker is walking the set, so they wait for the barrier like everything
	 * else here.
	 */
	@Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkLightUpdate(
		final net.minecraft.world.level.LightLayer layer, final net.minecraft.core.SectionPos pos,
		final CallbackInfo ci
	) {
		if (!TickEngine.sharesWork()) {
			return;
		}

		ServerChunkCache self = (ServerChunkCache) (Object) this;
		Guards.defer(() -> self.onLightUpdate(layer, pos));
		ci.cancel();
	}

	@Inject(method = "addTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkTicketAdd(final Ticket ticket, final ChunkPos pos, final CallbackInfo ci) {
		if (!Guards.shouldPark()) {
			return;
		}

		ServerChunkCache self = (ServerChunkCache) (Object) this;
		Guards.defer(() -> self.addTicket(ticket, pos));
		ci.cancel();
	}

	@Inject(method = "addTicketWithRadius", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkTicketRadiusAdd(
		final net.minecraft.server.level.TicketType type, final ChunkPos pos, final int radius, final CallbackInfo ci
	) {
		if (!Guards.shouldPark()) {
			return;
		}

		ServerChunkCache self = (ServerChunkCache) (Object) this;
		Guards.defer(() -> self.addTicketWithRadius(type, pos, radius));
		ci.cancel();
	}

	@Inject(method = "removeTicketWithRadius", at = @At("HEAD"), cancellable = true)
	private void multicraft$parkTicketRadiusRemove(
		final net.minecraft.server.level.TicketType type, final ChunkPos pos, final int radius, final CallbackInfo ci
	) {
		if (!Guards.shouldPark()) {
			return;
		}

		ServerChunkCache self = (ServerChunkCache) (Object) this;
		Guards.defer(() -> self.removeTicketWithRadius(type, pos, radius));
		ci.cancel();
	}

	private LevelState multicraft$levelState() {
		if (!MultiCraftMod.running() || !MultiCraftMod.config().enabled) {
			return null;
		}

		return TickContext.get().tickingState();
	}
}
