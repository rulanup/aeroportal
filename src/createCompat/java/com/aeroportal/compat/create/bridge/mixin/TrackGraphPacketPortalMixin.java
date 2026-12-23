package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.PortalEdge;
import com.aeroportal.compat.create.bridge.PortalGraphPacket;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.network.FriendlyByteBuf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Create's full graph sync and incremental additions both rebuild edges from bare node ids. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraphSyncPacket", remap = false)
abstract class TrackGraphPacketPortalMixin implements PortalGraphPacket {
    @Unique private Set<Long> aeroportal$edges;

    @Unique
    private static long aeroportal$key(int from, int to) {
        return ((long) from << 32) | Integer.toUnsignedLong(to);
    }

    @Override
    public void aeroportal$remember(TrackEdge edge) {
        long key = aeroportal$key(edge.node1.getNetId(), edge.node2.getNetId());
        if (PortalEdge.virtual(edge)) {
            if (aeroportal$edges == null) {
                aeroportal$edges = new HashSet<>();
            }
            aeroportal$edges.add(key);
        } else if (aeroportal$edges != null) {
            aeroportal$edges.remove(key);
        }
    }

    @Override
    public boolean aeroportal$virtual(int from, int to) {
        return aeroportal$edges != null && aeroportal$edges.contains(aeroportal$key(from, to));
    }

    @Inject(method = "syncEdgeData", at = @At("HEAD"))
    private void aeroportal$full(TrackNode a, TrackNode b, TrackEdge edge, CallbackInfo ci) {
        aeroportal$remember(edge);
    }

    // The NeoForge payload is length-delimited. Ordinary graphs retain Create's original bytes.
    @Inject(method = "write", at = @At("RETURN"))
    private void aeroportal$encode(FriendlyByteBuf buf, CallbackInfo ci) {
        if (aeroportal$edges != null && !aeroportal$edges.isEmpty()) {
            buf.writeInt(0x41505231);
            buf.writeVarInt(aeroportal$edges.size());
            aeroportal$edges.forEach(buf::writeLong);
        }
    }

    @Inject(method = "<init>(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("RETURN"))
    private void aeroportal$decode(FriendlyByteBuf buf, CallbackInfo ci) {
        if (buf.readableBytes() >= 5 && buf.getInt(buf.readerIndex()) == 0x41505231) {
            buf.skipBytes(4);
            int count = buf.readVarInt();
            if (count < 0 || count > buf.readableBytes() / Long.BYTES) {
                throw new IllegalArgumentException("Invalid portal edge count");
            }
            aeroportal$edges = new HashSet<>();
            for (int i = 0; i < count; i++) {
                aeroportal$edges.add(buf.readLong());
            }
        }
    }

    @WrapOperation(method = "handle", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/trains/graph/TrackGraph;putConnection(Lcom/simibubi/create/content/trains/graph/TrackNode;Lcom/simibubi/create/content/trains/graph/TrackNode;Lcom/simibubi/create/content/trains/graph/TrackEdge;)Z"))
    private boolean aeroportal$restore(TrackGraph graph, TrackNode from, TrackNode to, TrackEdge edge,
                                        Operation<Boolean> original) {
        if (aeroportal$virtual(from.getNetId(), to.getNetId())) {
            ((PortalEdge) edge).aeroportal$markVirtual();
        }
        return original.call(graph, from, to, edge);
    }
}
