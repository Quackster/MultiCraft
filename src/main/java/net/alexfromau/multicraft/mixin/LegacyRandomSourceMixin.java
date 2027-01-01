package net.alexfromau.multicraft.mixin;

import java.util.concurrent.atomic.AtomicLong;
import net.alexfromau.multicraft.engine.TickEngine;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets the shared world random survive being used by several threads at once.
 *
 * <p>{@code LegacyRandomSource} keeps its seed in an {@code AtomicLong} and already updates it with
 * a compare and set, so it is genuinely atomic. What it does not do is retry: a thread that loses
 * the race throws {@code Accessing LegacyRandomSource from multiple threads} and takes the server
 * down with it. Vanilla can afford that because only the server thread ever draws from it, and
 * random ticking draws from it several times per chunk, so spreading chunks over workers guarantees
 * two threads draw in the same instant.
 *
 * <p>Retrying is the same operation with the answer vanilla would have had on an idle server: the
 * seed moves forward once per draw no matter which thread won, so the stream stays a valid
 * multiplicative congruential sequence. Only the order of the values differs, exactly as it does
 * when the tick order changes for any other reason. Outside our own threads the check is left
 * completely in place, so a different mod breaking vanilla's single threaded rule still finds out.
 *
 * <p>The retry must not have a cap. Spawning draws from the shared world random for every candidate
 * position in every chunk at once, so with a full wave of workers hammering one seed a thread can
 * lose the compare and set many times in a row; a bounded loop eventually fell through to vanilla
 * and crashed the server with "Accessing LegacyRandomSource from multiple threads". Losing a race
 * always means another thread made progress, so an unbounded loop makes progress too.
 */
@Mixin(LegacyRandomSource.class)
public abstract class LegacyRandomSourceMixin {
	@Shadow
	@Final
	private AtomicLong seed;

	@Shadow
	@Final
	private MarsagliaPolarGaussian gaussianSource;

	@Inject(method = "next", at = @At("HEAD"), cancellable = true)
	private void multicraft$drawWithRetry(final int bits, final CallbackInfoReturnable<Integer> cir) {
		if (!TickEngine.sharesWork()) {
			return;
		}

		for (int attempt = 0; ; attempt++) {
			long current = this.seed.get();
			long updated = current * 25214903917L + 11L & 281474976710655L;

			if (this.seed.compareAndSet(current, updated)) {
				cir.setReturnValue((int)(updated >> 48 - bits));
				return;
			}

			if ((attempt & 63) == 63) {
				Thread.onSpinWait();
			}
		}
	}

	@Inject(method = "setSeed", at = @At("HEAD"), cancellable = true)
	private void multicraft$setSeedDirectly(final long seed, final CallbackInfo ci) {
		if (!TickEngine.sharesWork()) {
			return;
		}

		this.seed.set((seed ^ 25214903917L) & 281474976710655L);
		this.gaussianSource.reset();
		ci.cancel();
	}
}
