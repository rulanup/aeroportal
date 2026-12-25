package com.aeroportal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * handleSubscribe 订阅去抖与近端侧判定的纯逻辑测试（手造 ResourceKey 与 World 端点，不触发 MC Bootstrap）。
 */
class Agent5SubscribeDebounceAndSideTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));
    private static final PortalFrameProvider IDENTITY_FRAMES =
            space -> Optional.of(Pose.IDENTITY);

    @Test
    void debounceNeverBlocksFirstRequestAndRespectsWindowAndScope() {
        Map<AeroPortalsNetwork.SubscribeKey, Long> lastTicks = new HashMap<>();
        UUID player = UUID.randomUUID();
        UUID linkA = UUID.randomUUID();
        UUID linkB = UUID.randomUUID();
        AeroPortalsNetwork.SubscribeKey key = new AeroPortalsNetwork.SubscribeKey(player, linkA);

        assertFalse(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 1000L, 10L),
                "首次请求（表中无记录）绝不能被去抖拦截");
        lastTicks.put(key, 1000L);

        assertTrue(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 1001L, 10L));
        assertTrue(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 1009L, 10L));
        assertFalse(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 1010L, 10L),
                "达到窗口长度后必须放行");
        // 同 tick 重复请求 now == prev（差为 0 < 10）应去抖：
        assertTrue(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 1000L, 10L));

        // 时钟回退不去抖（防世界重载/异常时钟把订阅永久卡死）
        assertFalse(AeroPortalsNetwork.isSubscribeDebounced(lastTicks, key, 500L, 10L));

        // 不同 link 或不同玩家互不影响
        assertFalse(AeroPortalsNetwork.isSubscribeDebounced(lastTicks,
                new AeroPortalsNetwork.SubscribeKey(player, linkB), 1002L, 10L));
        assertFalse(AeroPortalsNetwork.isSubscribeDebounced(lastTicks,
                new AeroPortalsNetwork.SubscribeKey(UUID.randomUUID(), linkA), 1002L, 10L));
    }

    @Test
    void crossDimensionFarSideFollowsPlayerDimension() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(0, 64, 20),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalLink cross = new PortalLink(UUID.randomUUID(), a, b, OVERWORLD, NETHER);

        // 玩家在主世界（link.dimA）→ fromSideA=true → 远端为 link.b()/dimB
        assertTrue(AeroPortalsNetwork.resolveSubscribeFromSideA(cross, OVERWORLD,
                new Vector3d(1, 65, -3), new Vector3d(0, 0, 1), 4.5, IDENTITY_FRAMES));
        // 玩家在下界（link.dimB）→ fromSideA=false → 远端为 link.a()/dimA
        assertFalse(AeroPortalsNetwork.resolveSubscribeFromSideA(cross, NETHER,
                new Vector3d(1, 65, 23), new Vector3d(0, 0, -1), 4.5, IDENTITY_FRAMES));
    }

    @Test
    void singleSameDimensionLinkAtBSideChoosesLinkAAsFarInsteadOfOwnPosition() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(0, 64, 20),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // links.create 单向记录：pairId == id
        PortalLink oneWay = new PortalLink(UUID.randomUUID(), a, b, OVERWORLD, OVERWORLD);

        // 玩家站在 B（z=20，normal +Z 指向 +Z）外侧 z=23 朝 -Z 看 B：
        assertFalse(AeroPortalsNetwork.resolveSubscribeFromSideA(oneWay, OVERWORLD,
                new Vector3d(1.0, 65.4, 23.0), new Vector3d(0, 0, -1), 4.5, IDENTITY_FRAMES),
                "同维单向门玩家在 B 侧时必须从 b 侧进、远端取 link.a()");

        // 玩家站在 A（z=0）外侧 z=-3 朝 +Z 看 A：
        assertTrue(AeroPortalsNetwork.resolveSubscribeFromSideA(oneWay, OVERWORLD,
                new Vector3d(1.0, 65.4, -3.0), new Vector3d(0, 0, 1), 4.5, IDENTITY_FRAMES),
                "玩家在 A 侧时必须远端取 link.b()");
    }

    @Test
    void pairedSameDimensionLinkKeepsBAsFarForEntranceOrientedRecord() {
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(0, 64, 20),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        UUID pairId = UUID.randomUUID();
        // 成对记录 R：a=B(z20), b=A(z0)，pairId != id
        PortalLink reverse = new PortalLink(UUID.randomUUID(), pairId, b, a, OVERWORLD, OVERWORLD);
        assertTrue(reverse.pairId().equals(pairId) && !reverse.pairId().equals(reverse.id()));

        // 玩家站在 B(z=20) 外侧朝 -Z 看：link.a() 为 B 入口 → fromSideA=true → 远端 link.b()=A(z=0)
        assertTrue(AeroPortalsNetwork.resolveSubscribeFromSideA(reverse, OVERWORLD,
                new Vector3d(1.0, 65.4, 23.0), new Vector3d(0, 0, -1), 4.5, IDENTITY_FRAMES));
    }
}
