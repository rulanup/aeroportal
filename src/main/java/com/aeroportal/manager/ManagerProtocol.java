package com.aeroportal.manager;

import com.aeroportal.AeroPortals;
import io.netty.handler.codec.DecoderException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Only the server supplies geometry. No owner IDs, arbitrary tags or client-provided link data. */
public final class ManagerProtocol {
    public static final int MAX_ROWS = 12;
    public static final int MAX_SEARCH = 48;

    private ManagerProtocol() {}

    public enum Filter { ALL, HERE, PAIRED, ONE_WAY, MOVING, CROSS_DIMENSION }
    public enum Action { LIST, RENAME, LOCATE, PREVIEW_ONE, PREVIEW_PAIR, CONFIRM, UNDO }
    public enum Cavities { NONE, SOURCE, DESTINATION, BOTH }

    public record End(String dimension, double x, double y, double z, double width, double height,
                      UUID frame, boolean resolved) {
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeUtf(dimension);
            buf.writeDouble(x);
            buf.writeDouble(y);
            buf.writeDouble(z);
            buf.writeDouble(width);
            buf.writeDouble(height);
            uuid(buf, frame);
            buf.writeBoolean(resolved);
        }

        private static End read(RegistryFriendlyByteBuf buf) {
            return new End(buf.readUtf(), buf.readDouble(), buf.readDouble(), buf.readDouble(),
                    buf.readDouble(), buf.readDouble(), uuid(buf), buf.readBoolean());
        }
    }

    public record Entry(UUID id, String name, End source, End destination, UUID peer, String peerName) {
        public String label() { return name.isEmpty() ? id.toString().substring(0, 8) : name; }

        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeUUID(id);
            buf.writeUtf(name, PortalNames.LIMIT);
            source.write(buf);
            destination.write(buf);
            uuid(buf, peer);
            if (peer != null) buf.writeUtf(peerName, PortalNames.LIMIT);
        }

        private static Entry read(RegistryFriendlyByteBuf buf) {
            var id = buf.readUUID();
            var name = buf.readUtf(PortalNames.LIMIT);
            var source = End.read(buf);
            var destination = End.read(buf);
            var peer = uuid(buf);
            return new Entry(id, name, source, destination, peer, peer == null ? "" : buf.readUtf(PortalNames.LIMIT));
        }
    }

    public record Request(int serial, Action action, UUID id, String name, UUID token, String search,
                          Filter filter, int page, int size) implements CustomPacketPayload {
        public static final Type<Request> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "manager_request"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC = StreamCodec.of((buf, r) -> {
            buf.writeVarInt(r.serial);
            buf.writeEnum(r.action);
            uuid(buf, r.id);
            buf.writeUtf(r.name, PortalNames.LIMIT);
            uuid(buf, r.token);
            buf.writeUtf(r.search, MAX_SEARCH);
            buf.writeEnum(r.filter);
            buf.writeVarInt(r.page);
            buf.writeVarInt(r.size);
        }, buf -> new Request(buf.readVarInt(), buf.readEnum(Action.class), uuid(buf), buf.readUtf(PortalNames.LIMIT),
                uuid(buf), buf.readUtf(MAX_SEARCH), buf.readEnum(Filter.class), buf.readVarInt(), buf.readVarInt()));

        @Override public Type<Request> type() { return TYPE; }
    }

    public record Reply(int serial, Action action, String message, int page, int total, boolean canUndo,
                        List<Entry> entries, UUID token, Entry target, Cavities cavities) implements CustomPacketPayload {
        public static final Type<Reply> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "manager_reply"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, r) -> {
            buf.writeVarInt(r.serial);
            buf.writeEnum(r.action);
            buf.writeUtf(r.message, 96);
            buf.writeVarInt(r.page);
            buf.writeVarInt(r.total);
            buf.writeBoolean(r.canUndo);
            buf.writeVarInt(r.entries.size());
            for (var entry : r.entries) entry.write(buf);
            uuid(buf, r.token);
            if (r.token != null) buf.writeEnum(r.cavities);
            buf.writeBoolean(r.target != null);
            if (r.target != null) r.target.write(buf);
        }, buf -> {
            int serial = buf.readVarInt();
            var action = buf.readEnum(Action.class);
            var message = buf.readUtf(96);
            int page = buf.readVarInt(), total = buf.readVarInt();
            boolean undo = buf.readBoolean();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_ROWS || page < 0 || total < count) throw new DecoderException("Invalid portal page");
            var rows = new ArrayList<Entry>(count);
            for (int i = 0; i < count; i++) rows.add(Entry.read(buf));
            var token = uuid(buf);
            var cavities = token == null ? Cavities.NONE : buf.readEnum(Cavities.class);
            return new Reply(serial, action, message, page, total, undo, List.copyOf(rows), token,
                    buf.readBoolean() ? Entry.read(buf) : null, cavities);
        });

        @Override public Type<Reply> type() { return TYPE; }
    }

    private static void uuid(RegistryFriendlyByteBuf buf, UUID id) {
        buf.writeBoolean(id != null);
        if (id != null) buf.writeUUID(id);
    }

    private static UUID uuid(RegistryFriendlyByteBuf buf) {
        return buf.readBoolean() ? buf.readUUID() : null;
    }
}
