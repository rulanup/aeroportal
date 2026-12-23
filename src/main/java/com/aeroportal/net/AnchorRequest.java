package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorMath.Issue;
import io.netty.handler.codec.DecoderException;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** A single edit, not a client-supplied portal. Revision and slot bind the action to the observed stack. */
public record AnchorRequest(int sequence, int slot, UUID revision, ResourceKey<Level> dimension,
                            Action action, Aim aim) implements CustomPacketPayload {
    public enum Action { CONFIRM, UNDO, CYCLE, CLEAR, REMOVE_ONE, RESTORE;
        public boolean aimed() { return this == CONFIRM || this == REMOVE_ONE; }
    }

    public record Aim(Vec3 point, Vec3 normal, UUID frame, BlockPos block, Direction face, UUID target) {
        public static final Aim EMPTY = new Aim(Vec3.ZERO, Vec3.ZERO, null, null, Direction.UP, null);
        public Aim at(Vec3 resolved) { return new Aim(resolved, normal, frame, block, face, target); }
    }

    public static final Type<AnchorRequest> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "anchor_edit"));
    public static final StreamCodec<RegistryFriendlyByteBuf, AnchorRequest> CODEC =
            StreamCodec.of((buf, req) -> {
                buf.writeVarInt(req.sequence);
                buf.writeByte(req.slot);
                buf.writeUUID(req.revision);
                buf.writeResourceKey(req.dimension);
                buf.writeEnum(req.action);
                if (req.action.aimed()) {
                    var a = req.aim;
                    buf.writeVec3(a.point);
                    buf.writeVec3(a.normal);
                    int flags = (a.frame != null ? 1 : 0) | (a.block != null ? 2 : 0) | (a.target != null ? 4 : 0);
                    buf.writeByte(flags);
                    if (a.frame != null) buf.writeUUID(a.frame);
                    if (a.block != null) {
                        buf.writeBlockPos(a.block);
                        buf.writeEnum(a.face);
                    }
                    if (a.target != null) buf.writeUUID(a.target);
                }
            }, buf -> {
                int seq = buf.readVarInt(), slot = buf.readUnsignedByte();
                var stamp = buf.readUUID();
                var dim = buf.readResourceKey(Registries.DIMENSION);
                Action op = buf.readEnum(Action.class);
                Aim aim = Aim.EMPTY;
                if (op.aimed()) {
                    Vec3 p = buf.readVec3(), normal = buf.readVec3();
                    int flags = buf.readUnsignedByte();
                    if (flags > 7) throw new DecoderException("Invalid anchor flags");
                    aim = new Aim(p, normal, (flags & 1) != 0 ? buf.readUUID() : null,
                            (flags & 2) != 0 ? buf.readBlockPos() : null,
                            (flags & 2) != 0 ? buf.readEnum(Direction.class) : Direction.UP,
                            (flags & 4) != 0 ? buf.readUUID() : null);
                }
                return new AnchorRequest(seq, slot, stamp, dim, op, aim);
            });

    @Override public Type<AnchorRequest> type() { return TYPE; }

    public record Reply(int sequence, UUID revision, Issue issue) implements CustomPacketPayload {
        public static final Type<Reply> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "anchor_reply"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC =
                StreamCodec.of((buf, r) -> {
                    buf.writeVarInt(r.sequence);
                    buf.writeUUID(r.revision);
                    buf.writeEnum(r.issue);
                }, buf -> new Reply(buf.readVarInt(), buf.readUUID(), buf.readEnum(Issue.class)));
        @Override public Type<Reply> type() { return TYPE; }
    }
}
