package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalPredictionClock;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Both vanilla and NeoForge's custom time payload set game time here, before setting day time. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelTimeMixin implements PortalPredictionClock {
    @Unique private long aeroportal$serverTick = Long.MIN_VALUE;
    @Unique private long aeroportal$receivedAt;

    @Inject(method = "setGameTime(J)V", at = @At("HEAD"))
    private void aeroportal$observeClock(long time, CallbackInfo ci) {
        // The local tickTime call always increments by one. An indistinguishable packet
        // can safely be ignored too. Never use an ordinary client tick as a new sync.
        if (time == ((ClientLevel) (Object) this).getGameTime() + 1) return;
        aeroportal$serverTick = time;
        aeroportal$receivedAt = System.nanoTime();
    }

    @Override
    public double aeroportal$clockLead(double visualTick) {
        var rate = ((ClientLevel) (Object) this).tickRateManager();
        if (!rate.runsNormally()) return 0;
        return PortalPredictionClock.lead(visualTick, aeroportal$serverTick,
                System.nanoTime() - aeroportal$receivedAt, rate.nanosecondsPerTick());
    }
}
