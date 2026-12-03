package com.aeroportal.mixin;

import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read-only guard: a portal confirmation must not overwrite an unrelated pending vanilla teleport. */
@Mixin(ServerGamePacketListenerImpl.class)
public interface ServerGamePacketListenerAccessor {
    @Accessor("awaitingPositionFromClient")
    Vec3 aeroportal$getAwaitingPositionFromClient();

    @Accessor("awaitingTeleport")
    int aeroportal$getAwaitingTeleport();

    @Accessor("firstGoodX") double aeroportal$getFirstGoodX();
    @Accessor("firstGoodY") double aeroportal$getFirstGoodY();
    @Accessor("firstGoodZ") double aeroportal$getFirstGoodZ();
    @Accessor("lastGoodX") double aeroportal$getLastGoodX();
    @Accessor("lastGoodY") double aeroportal$getLastGoodY();
    @Accessor("lastGoodZ") double aeroportal$getLastGoodZ();
}
