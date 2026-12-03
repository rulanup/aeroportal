package com.aeroportal.mixin.client;

import com.aeroportal.client.ClientPortalTeleportPrediction;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Native position transactions always supersede an older optimistic portal transaction. */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Inject(method="handleMovePlayer",at=@At("RETURN"))
    private void aeroportal$nativePositionCompleted(ClientboundPlayerPositionPacket packet,CallbackInfo ci) {
        ClientPortalTeleportPrediction.onAuthoritativePosition(packet.getId());
    }
}
