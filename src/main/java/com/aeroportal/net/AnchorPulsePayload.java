package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.item.PortalConnectorState;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

/** Only transient outcomes. Selection geometry stays on the synchronized ItemStack. */
public record AnchorPulsePayload(int entityId, int slot, Pulse pulse, int selection) implements CustomPacketPayload {
    public enum Pulse {
        THIRD, LINK, THIRD_LINK, REJECT, RELEASE
    }

    public static final Type<AnchorPulsePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "anchor_pulse"));

    // Last byte: A/B latch (2 bits), pending stage (3), one-shot outcome (3).
    public static final StreamCodec<ByteBuf, AnchorPulsePayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> buf.writeInt(p.entityId).writeByte(p.slot).writeByte(p.selection << 3 | p.pulse.ordinal()),
            buf -> {
                int entity = buf.readInt(), slot = buf.readUnsignedByte(), flags = buf.readUnsignedByte();
                int id = flags & 7;
                if (id >= Pulse.values().length || ((flags >> 3) & 7) > 4
                        || (slot > 8 && slot != Inventory.SLOT_OFFHAND)) {
                    throw new DecoderException("Invalid spatial anchor pulse");
                }
                return new AnchorPulsePayload(entity, slot, Pulse.values()[id], flags >> 3);
            });

    /** Correlate an outcome with vanilla slot sync without copying coordinates or changing the stack. */
    public static int selectionKey(AnchorPlan plan) {
        int stage = plan.stage();
        return stage <= 2 ? stage : stage == 6 ? 24 : 8 | (stage - 3);
    }

    public static int selectionKey(PortalConnectorState state) {
        int latch = state.readyToPair() ? 3 : state.allowSameDimension() ? 2 : state.awaiting() != null ? 1 : 0;
        var pending = state.pending();
        int stage = pending != null ? (pending.hasLockedDrag() ? 3 : pending.plane() != null ? 2 : 1)
                : state.cornerA() != null ? 4 : 0;
        return latch << 3 | stage;
    }

    @Override
    public Type<AnchorPulsePayload> type() {
        return TYPE;
    }

    public static void reject(ServerPlayer player, ItemStack stack) {
        send(player, stack, Pulse.REJECT);
    }

    public static void send(ServerPlayer player, ItemStack stack, Pulse pulse) {
        if (player == null || player.connection == null) return;
        int slot;
        if (stack == player.getMainHandItem()) slot = player.getInventory().selected;
        else if (stack == player.getOffhandItem()) slot = Inventory.SLOT_OFFHAND;
        else return;
        var event = new AnchorPulsePayload(player.getId(), slot, pulse, selectionKey(AnchorPlan.of(stack)));
        event.deliver(player);
        for (var viewer : player.serverLevel().getChunkSource().chunkMap.getPlayersWatching(player)) {
            event.deliver(viewer);
        }
    }

    private void deliver(ServerPlayer viewer) {
        // A FakePlayer may have a listener but no Netty channel. Its real observers still need the pulse.
        var listener = viewer.connection;
        if (listener != null && listener.getConnection().isConnected() && listener.hasChannel(TYPE)) {
            PacketDistributor.sendToPlayer(viewer, this);
        }
    }
}
