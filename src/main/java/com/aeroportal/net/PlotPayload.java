package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import java.util.UUID;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** One plot section per packet. Movement never carries block data or block entity NBT. */
public record PlotPayload(ResourceLocation dimension, UUID id, Update update) implements CustomPacketPayload {
    public static final Type<PlotPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "plot_view"));

    public sealed interface Update permits Motion, Section, Remove {}
    public record Motion(long tick, Vector3d position, Quaterniond rotation, Vector3d pivot) implements Update {
        public Motion {
            if (!position.isFinite() || !pivot.isFinite() || !rotation.isFinite()
                    || Math.abs(rotation.lengthSquared() - 1) > 0.001) {
                throw new IllegalArgumentException("Invalid plot transform");
            }
        }
    }
    // Empty array drops just this section. Local index is y * 256 + z * 16 + x.
    public record Section(SectionPos pos, int[] states) implements Update {
        public Section {
            if (states.length != 0 && states.length != 4096) throw new IllegalArgumentException("Bad section size");
        }
    }
    public record Remove() implements Update {}

    @Override public Type<PlotPayload> type() { return TYPE; }

    public static final StreamCodec<FriendlyByteBuf, PlotPayload> CODEC = new StreamCodec<>() {
        @Override public void encode(FriendlyByteBuf out, PlotPayload packet) {
            out.writeResourceLocation(packet.dimension);
            out.writeUUID(packet.id);
            switch (packet.update) {
                case Remove ignored -> out.writeByte(0);
                case Motion m -> {
                    out.writeByte(1);
                    out.writeLong(m.tick);
                    vector(out, m.position);
                    var q = m.rotation;
                    out.writeDouble(q.x).writeDouble(q.y).writeDouble(q.z).writeDouble(q.w);
                    vector(out, m.pivot);
                }
                case Section s -> {
                    out.writeByte(2);
                    out.writeLong(s.pos.asLong());
                    out.writeVarIntArray(s.states);
                }
            }
        }
        @Override public PlotPayload decode(FriendlyByteBuf in) {
            var dim = in.readResourceLocation();
            var id = in.readUUID();
            Update update = switch (in.readUnsignedByte()) {
                case 0 -> new Remove();
                case 1 -> new Motion(in.readLong(), vector(in), new Quaterniond(in.readDouble(),
                        in.readDouble(), in.readDouble(), in.readDouble()), vector(in));
                case 2 -> new Section(SectionPos.of(in.readLong()), in.readVarIntArray(4096));
                default -> throw new IllegalArgumentException("Unknown plot operation");
            };
            return new PlotPayload(dim, id, update);
        }
        private void vector(FriendlyByteBuf out, Vector3d p) {
            out.writeDouble(p.x).writeDouble(p.y).writeDouble(p.z);
        }
        private Vector3d vector(FriendlyByteBuf in) {
            return new Vector3d(in.readDouble(), in.readDouble(), in.readDouble());
        }
    };
}
