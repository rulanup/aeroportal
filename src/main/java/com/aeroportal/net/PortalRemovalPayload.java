package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：这些门已经从存档里删掉了。
 *
 * <h2>为什么已经有一条"全量门列表"同步包，还要再加一条移除包</h2>
 * <p>两者语义不同，缺一不可：
 * <ul>
 *   <li>{@link PortalLinkSyncPayload} 是<b>状态</b>——"现在有哪些门"，客户端整体替换即可；</li>
 *   <li>本包是<b>事件</b>——"这些门刚刚没了"。客户端必须知道"没的是哪些"，才能按引用计数
 *       决定哪些远端区块/网格/维度状态可以释放。只靠全量列表的差分做不到：
 *       客户端从没见过某个门的远端数据（例如刚连上就有人 clear）时，差分为空，
 *       但那些数据其实还在缓存里。</li>
 * </ul>
 *
 * <p>只带 id，不带几何：客户端手里已经有被删门的完整记录（全量同步过），
 * 重复编码几何既浪费带宽，又给了"两处几何不一致"的机会。
 */
public record PortalRemovalPayload(List<UUID> linkIds) implements CustomPacketPayload {

    public static final Type<PortalRemovalPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_removed"));

    public static final StreamCodec<ByteBuf, PortalRemovalPayload> STREAM_CODEC =
            new StreamCodec<>() {
                @Override
                public PortalRemovalPayload decode(ByteBuf buf) {
                    int count = ByteBufCodecs.VAR_INT.decode(buf);
                    // 上限防御：畸形包里的超大计数会让客户端在解码阶段就分配巨量内存
                    int safe = Math.max(0, Math.min(count, 4096));
                    List<UUID> ids = new ArrayList<>(safe);
                    for (int i = 0; i < safe; i++) {
                        ids.add(new UUID(buf.readLong(), buf.readLong()));
                    }
                    return new PortalRemovalPayload(ids);
                }

                @Override
                public void encode(ByteBuf buf, PortalRemovalPayload payload) {
                    List<UUID> ids = payload.linkIds() == null ? List.of() : payload.linkIds();
                    ByteBufCodecs.VAR_INT.encode(buf, ids.size());
                    for (UUID id : ids) {
                        buf.writeLong(id.getMostSignificantBits());
                        buf.writeLong(id.getLeastSignificantBits());
                    }
                }
            };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
