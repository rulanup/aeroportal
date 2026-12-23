package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Visual deltas only. No inventories, interaction lists, capabilities or arbitrary BE tags. */
public record PlotDrive(ResourceLocation dimension, UUID ship, BlockPos pos, Sample sample)
        implements CustomPacketPayload {
    public static final Type<PlotDrive> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "plot_drive"));

    public interface Source {
        Sample aeroportal$sample();
        void aeroportal$apply(Sample sample);
    }

    public interface ArmSource {
        Arm aeroportal$arm();
        void aeroportal$animate(Arm arm);
    }

    public record Sample(int state, float speed, Arm arm) {
        public Sample {
            if (state < 0 || !Float.isFinite(speed)) throw new IllegalArgumentException("Invalid drive");
        }
    }

    public record Arm(float progress, float base, float lower, float upper, float head,
                      boolean targeted, boolean dancing, boolean goggles, int item) {
        public Arm {
            if (!(progress >= 0 && progress <= 1) || !Float.isFinite(base) || !Float.isFinite(lower)
                    || !Float.isFinite(upper) || !Float.isFinite(head) || item < 0)
                throw new IllegalArgumentException("Invalid arm pose");
        }
    }

    @Override public Type<PlotDrive> type() { return TYPE; }

    public static final StreamCodec<FriendlyByteBuf, PlotDrive> CODEC = new StreamCodec<>() {
        @Override public void encode(FriendlyByteBuf out, PlotDrive p) {
            out.writeResourceLocation(p.dimension);
            out.writeUUID(p.ship);
            out.writeBlockPos(p.pos);
            out.writeBoolean(p.sample != null);
            if (p.sample == null) return;
            out.writeVarInt(p.sample.state);
            out.writeFloat(p.sample.speed);
            Arm a = p.sample.arm;
            out.writeBoolean(a != null);
            if (a == null) return;
            out.writeFloat(a.progress).writeFloat(a.base).writeFloat(a.lower).writeFloat(a.upper).writeFloat(a.head);
            out.writeBoolean(a.targeted).writeBoolean(a.dancing).writeBoolean(a.goggles);
            out.writeVarInt(a.item);
        }

        @Override public PlotDrive decode(FriendlyByteBuf in) {
            var dim = in.readResourceLocation();
            var id = in.readUUID();
            var pos = in.readBlockPos();
            if (!in.readBoolean()) return new PlotDrive(dim, id, pos, null);
            int state = in.readVarInt();
            float speed = in.readFloat();
            Arm arm = in.readBoolean() ? new Arm(in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(),
                    in.readFloat(), in.readBoolean(), in.readBoolean(), in.readBoolean(), in.readVarInt()) : null;
            return new PlotDrive(dim, id, pos, new Sample(state, speed, arm));
        }
    };
}
