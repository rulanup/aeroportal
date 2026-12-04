package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 客户端 → 服务端：连接器扩展交互动作（黑曜石门框一键激活、平面锁定两点拉框、空中左键撤销/清空）。
 */
public record PortalConnectorActionPayload(
        Action action,
        boolean offhand,
        double x, double y, double z,
        double nx, double ny, double nz,
        BlockPos blockPos,
        Direction face) implements CustomPacketPayload {

    public enum Action {
        START_DRAG,
        COMMIT_DRAG,
        ACTIVATE_OBSIDIAN,
        UNDO,
        CLEAR,
        /**
         * 拆掉准星/脚下那扇门。
         *
         * <p><b>必须追加在末尾：</b>线上格式是 {@code ordinal()} 单字节，插在中间会让旧客户端
         * 的 START_DRAG 被新服务端读成别的动作（同一条通道上按 ordinal 解释）。
         * 解码端对越界 ordinal 回落到 UNDO，所以新旧混装只会退化成"撤销一步"，不会误删门。
         */
        REMOVE_TARGET
    }

    public static final Type<PortalConnectorActionPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "connector_action"));

    public static final StreamCodec<ByteBuf, PortalConnectorActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeByte(p.action().ordinal());
                buf.writeBoolean(p.offhand());
                buf.writeDouble(p.x());
                buf.writeDouble(p.y());
                buf.writeDouble(p.z());
                buf.writeDouble(p.nx());
                buf.writeDouble(p.ny());
                buf.writeDouble(p.nz());
                buf.writeLong(p.blockPos().asLong());
                buf.writeByte(p.face().get3DDataValue());
            },
            buf -> {
                int ord = buf.readUnsignedByte();
                Action[] values = Action.values();
                Action act = ord < values.length ? values[ord] : Action.UNDO;
                boolean off = buf.readBoolean();
                double x = buf.readDouble();
                double y = buf.readDouble();
                double z = buf.readDouble();
                double nx = buf.readDouble();
                double ny = buf.readDouble();
                double nz = buf.readDouble();
                BlockPos pos = BlockPos.of(buf.readLong());
                Direction face = Direction.from3DDataValue(buf.readUnsignedByte());
                return new PortalConnectorActionPayload(act, off, x, y, z, nx, ny, nz, pos, face);
            });

    public static PortalConnectorActionPayload startDrag(boolean offhand, double x, double y, double z,
                                                         double nx, double ny, double nz) {
        return new PortalConnectorActionPayload(
                Action.START_DRAG, offhand, x, y, z, nx, ny, nz, BlockPos.ZERO, Direction.NORTH);
    }

    public static PortalConnectorActionPayload commitDrag(boolean offhand, double x, double y, double z) {
        return new PortalConnectorActionPayload(
                Action.COMMIT_DRAG, offhand, x, y, z, 0, 0, 1, BlockPos.ZERO, Direction.NORTH);
    }

    public static PortalConnectorActionPayload activateObsidian(boolean offhand, BlockPos pos, Direction face) {
        return new PortalConnectorActionPayload(
                Action.ACTIVATE_OBSIDIAN, offhand, 0, 0, 0, 0, 0, 1, pos.immutable(), face);
    }

    /** 拆门请求：不带坐标——服务端用自己的眼位/视线重新瞄准，客户端上报的点不参与判定。 */
    public static PortalConnectorActionPayload removeTarget(boolean offhand) {
        return new PortalConnectorActionPayload(
                Action.REMOVE_TARGET, offhand, 0, 0, 0, 0, 0, 1, BlockPos.ZERO, Direction.NORTH);
    }

    public static PortalConnectorActionPayload undo(boolean offhand, boolean clearAll) {
        return new PortalConnectorActionPayload(
                clearAll ? Action.CLEAR : Action.UNDO, offhand, 0, 0, 0, 0, 0, 1, BlockPos.ZERO, Direction.NORTH);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
