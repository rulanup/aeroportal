package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：这些远端镜像该消失了（离开视区、死亡、换维度、被卸载）。
 *
 * <h2>为什么不用原版 {@code ClientboundRemoveEntitiesPacket}</h2>
 * <p>原版那条包不带维度，接收端按 {@code ClientLevel#getEntity(id)} 在当前世界里找实体并移除。
 * 远端镜像不在当前世界的实体表里，原版包要么什么都删不掉（远端镜像变成永远留在门里的残影），
 * 要么误删一个 id 撞上的本地实体。它同样受原版追踪链路约束——跨维度时
 * {@code applyChunkTrackingView} 的 {@code player.level() == this.level} 守卫让原版<b>一个包都不发</b>，
 * 而镜像正是我们自己建出来的，必须由我们自己收。所以本包带 {@code dimension}，按
 * 「维度 + id」两级键定位。
 *
 * <h2>为什么是批量 + 上限 256</h2>
 * <p>最典型的删除不是单只生物走开，而是<b>整片视区失效</b>：玩家转头、门被拆、切换链接、
 * 目标区块被卸载。这些时刻一次要收掉几十上百个镜像，逐条发包会把同一 tick 的连接挤满。
 * 批量包把 N 条压成一条，代价只是一个数组。
 *
 * <p>256 是"够用且不至于让解码端被撑爆"的折中：客户端会按计数预分配 {@code int[]}，
 * 照抄被改大的计数就能让畸形包一次性申请巨量内存。超出上限的<b>截断</b>（不是拒收整包），
 * 因为剩下的镜像会在下一次全量清理时被收走——少删一帧远比断连温和。
 *
 * <h2>为什么 id 用 {@code VAR_INT}</h2>
 * <p>服务端 id 从 1 开始递增，绝大多数落在 1-2 字节；256 个 id 的定长写法要多花约 3 倍字节。
 * 本包是全仓唯一"高频且条目多"的包，值得为它单独选变长。
 */
public record RemoteEntityRemovePayload(String dimension, int[] entityIds) implements CustomPacketPayload {

    /** 单包条目上限，见类注释第二段。 */
    public static final int MAX_ENTITY_IDS = 256;

    public static final Type<RemoteEntityRemovePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "remote_entity_remove"));

    public static final StreamCodec<ByteBuf, RemoteEntityRemovePayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                int count = Math.min(payload.entityIds().length, MAX_ENTITY_IDS);
                ByteBufCodecs.VAR_INT.encode(buf, count);
                for (int i = 0; i < count; i++) {
                    ByteBufCodecs.VAR_INT.encode(buf, payload.entityIds()[i]);
                }
            },
            buf -> {
                // 读取顺序必须与写入顺序严格一致：维度在前，计数与 id 在后。
                String dimension = ByteBufCodecs.STRING_UTF8.decode(buf);
                // 双重夹取：负数（畸形 varint）夹到 0，否则 int[] 的分配会直接抛异常；
                // 超过上限的按 encode 侧同样截断，保证两端读到的条目数一致。
                int count = Math.min(Math.max(ByteBufCodecs.VAR_INT.decode(buf), 0), MAX_ENTITY_IDS);
                int[] entityIds = new int[count];
                for (int i = 0; i < count; i++) {
                    entityIds[i] = ByteBufCodecs.VAR_INT.decode(buf);
                }
                return new RemoteEntityRemovePayload(dimension, entityIds);
            });

    /**
     * 归一空引用：维度 null → 空串（解码端当"未知维度"丢弃），数组 null → 空数组。
     *
     * <p>空数组是合法的"什么也不用删"，客户端会直接返回；这比让调用方到处判空更安全。
     */
    public RemoteEntityRemovePayload {
        dimension = dimension == null ? "" : dimension;
        entityIds = entityIds == null ? new int[0] : entityIds;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
