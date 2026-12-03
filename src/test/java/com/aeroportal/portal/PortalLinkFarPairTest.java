package com.aeroportal.portal;

import com.aeroportal.frame.WorldFrameProvider;
import com.aeroportal.net.PortalLinkSyncPayload;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 超远门对（相距 1000+ 格、目标区块平时不在内存里）的元数据契约。
 *
 * <p><b>为什么需要这一组：</b>穿门链路里唯一允许依赖"门对自身几何"的地方就是这里。
 * 一旦哪一步开始依赖目标区块已加载（读方块、查高度、算碰撞），超远门对就会静默失效；
 * 把"链接包自带完整几何、纯数学即可映射落点"钉成契约，比在 GameTest 里碰运气稳定得多。
 *
 * <p>断言一律用精确相等：这些量是刚体变换的输入，差一个 ULP 就可能在远端放大成落点偏移。
 */
class PortalLinkFarPairTest {

    // 纯 JUnit 没有跑 Bootstrap，不能直接引用 Level.OVERWORLD（会触发静态初始化）
    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    /** 门对间距：1536 格，远超默认模拟距离（10 区块）与常见视距（12 区块）。 */
    private static final double FAR = 1536.25;

    private static final UUID LINK_ID = UUID.fromString("00000000-0000-0000-0000-0000000f4a01");
    private static final UUID PAIR_ID = UUID.fromString("00000000-0000-0000-0000-0000000f4a02");

    /** 门对旋转 37°：法向不落在世界轴上，才能证明"几何随链接走"而不是轴对齐特例。 */
    private static PortalLink farPair() {
        double yaw = Math.toRadians(37.0);
        Vector3d axisW = new Vector3d(Math.cos(yaw), 0.0, Math.sin(yaw));
        Vector3d axisH = new Vector3d(0.0, 1.0, 0.0);
        Vector3d aOrigin = new Vector3d(0.5, 70.25, -0.5);
        Vector3d bOrigin = new Vector3d(aOrigin).add(FAR, 8.0, -FAR * 0.5);
        return PortalLink.of(LINK_ID, PAIR_ID,
                PortalEndpoint.world(aOrigin, axisW, axisH, 2.0, 3.0),
                PortalEndpoint.world(bOrigin, axisW, axisH, 2.0, 3.0),
                OVERWORLD, OVERWORLD);
    }

    private static void assertSameEndpoint(PortalEndpoint expected, PortalEndpoint actual, String label) {
        assertEquals(expected.space(), actual.space(), label + " space");
        assertEquals(expected.localOrigin(), actual.localOrigin(), label + " origin");
        assertEquals(expected.axisW(), actual.axisW(), label + " axisW");
        assertEquals(expected.axisH(), actual.axisH(), label + " axisH");
        assertEquals(expected.width(), actual.width(), label + " width");
        assertEquals(expected.height(), actual.height(), label + " height");
    }

    @Test
    void farPairKeepsExactGeometryThroughSavedData() {
        PortalLink link = farPair();
        PortalLink restored = PortalLink.fromTag(link.toTag());
        assertEquals(link.id(), restored.id());
        assertEquals(link.pairId(), restored.pairId());
        assertSameEndpoint(link.a(), restored.a(), "a");
        assertSameEndpoint(link.b(), restored.b(), "b");
        assertEquals(OVERWORLD, restored.dimA());
        assertEquals(OVERWORLD, restored.dimB());
        // 间距本身必须原样保留：远端坐标一旦被取整，落点就会偏出门洞。
        assertEquals(FAR, restored.b().localOrigin().x - restored.a().localOrigin().x, 0.0);
    }

    @Test
    void farPairKeepsExactGeometryThroughClientSync() {
        PortalLink link = farPair();
        ByteBuf buf = Unpooled.buffer();
        try {
            PortalLinkSyncPayload.STREAM_CODEC.encode(buf, new PortalLinkSyncPayload(List.of(link)));
            PortalLinkSyncPayload decoded = PortalLinkSyncPayload.STREAM_CODEC.decode(buf);
            assertFalse(buf.isReadable(), "link sync decoder left unread bytes");
            assertEquals(1, decoded.links().size());
            PortalLink restored = decoded.links().get(0);
            assertEquals(link.id(), restored.id());
            assertEquals(link.pairId(), restored.pairId());
            assertSameEndpoint(link.a(), restored.a(), "a");
            assertSameEndpoint(link.b(), restored.b(), "b");
            assertEquals(OVERWORLD, restored.dimA());
            assertEquals(OVERWORLD, restored.dimB());
        } finally {
            buf.release();
        }
    }

    /**
     * 客户端在目标区块从未加载时，仍然能只靠链接几何算出落点。
     *
     * <p>这里刻意不构造任何 {@code Level}：{@code WorldFrameProvider} 对世界坐标系返回恒等姿态，
     * 所以几何解析与映射是纯数学。这正是客户端预测不再因为 {@code hasChunkAt} 而放弃的依据。
     */
    @Test
    void clientMapsTheFarExitFromTheLinkAlone() {
        PortalLink link = farPair();
        WorldFrameProvider frames = new WorldFrameProvider();
        PortalGeometry src = link.a().resolve(frames);
        PortalGeometry dst = link.b().resolve(frames);
        assertEquals(link.a().localOrigin(), src.origin());
        assertEquals(link.b().localOrigin(), dst.origin());

        // 玩家从 A 的 (u=1, v=0, d=+0.3) 穿到 (u=1, v=0, d=-0.2)
        Vector3d previous = src.fromLocal(new Vector3d(1.0, 0.0, 0.3));
        Vector3d current = src.fromLocal(new Vector3d(1.0, 0.0, -0.2));
        Vector3d mapped = PortalTransform.mapPosition(src, dst, current);
        // 刚体映射 (u,v,d) -> (W-u, v, -d)
        Vector3d expected = dst.fromLocal(new Vector3d(link.b().width() - 1.0, 0.0, 0.2));
        assertEquals(expected.x, mapped.x, 1.0e-12);
        assertEquals(expected.y, mapped.y, 1.0e-12);
        assertEquals(expected.z, mapped.z, 1.0e-12);
        // 远端落点必须真的落在另一扇门附近（间距 1536 格），否则"映射成功"是空断言。
        assertTrue(mapped.distance(dst.origin()) < 4.0, "mapped exit is not at the far door: " + mapped);
        assertTrue(mapped.distance(previous) > FAR * 0.9,
                "the far pair must actually be far apart: " + mapped.distance(previous));
    }

    /**
     * 目标区块未加载时，客户端无法判定净空；此时"不做碰撞修正的刚体映射"就是服务端在净空成立时
     * 采用的落点。把这条等价关系钉住，客户端预测的 claim 才会被服务端接受。
     */
    @Test
    void unloadedExitKeepsTheRigidMappingSoTheClientClaimMatchesTheServer() {
        PortalLink link = farPair();
        WorldFrameProvider frames = new WorldFrameProvider();
        PortalGeometry src = link.a().resolve(frames);
        PortalGeometry dst = link.b().resolve(frames);
        Vector3d current = src.fromLocal(new Vector3d(1.0, 0.0, -0.2));
        Vector3d mapped = PortalTransform.mapPosition(src, dst, current);
        // 区块未加载 ⇔ 没有碰撞信息可查；谓词恒真代表"没有发现碰撞"。
        var placed = PortalExitPlacement.resolveMapped(dst, mapped, 1.0, 0.6, 1.8, point -> true);
        assertTrue(placed.isPresent(), "a clear exit must always resolve");
        assertEquals(mapped, placed.get());
    }
}
