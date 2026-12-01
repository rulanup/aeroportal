package com.aeroportal.client;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订阅时机的单元测试。
 *
 * <p>测的是纯函数 {@link ClientPortalSubscription#newIds}：哪些门"这一帧才出现、需要发包订阅"。
 * 选这条路是因为订阅逻辑写错了不会崩——要么每 tick 重复发包把服务端打满，
 * 要么新门永远不订阅、透视一直是空的，两种都只能靠人肉观察发现。
 */
class ClientPortalSubscriptionTest {

    private static final UUID GATE_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID GATE_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID GATE_C = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    @Test
    void emptyToSinglePortalSubscribes() {
        // 首次同步到一扇门：必须返回它，否则普通玩家永远拿不到目标侧数据
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(), List.of(GATE_A));
        assertEquals(List.of(GATE_A), fresh);
    }

    @Test
    void samePortalIsNotResubscribed() {
        // 同一扇门持续存在：不返回，避免每 tick 刷包
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A), List.of(GATE_A));
        assertTrue(fresh.isEmpty(), "同一扇门不应重复订阅，实际: " + fresh);
    }

    @Test
    void onlyTheAddedPortalIsReturned() {
        // 已有一扇，又来一扇：只订阅新的那扇
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A), List.of(GATE_A, GATE_B));
        assertEquals(List.of(GATE_B), fresh);
    }

    @Test
    void removedPortalIsNotReturned() {
        // 门被删除（服务端全量同步后消失）：当前集合里没有它，不该订阅；
        // 也不能因为"上一帧有、这一帧没有"就误发
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A, GATE_B), List.of(GATE_A));
        assertTrue(fresh.isEmpty(), "删掉的门不应被订阅，实际: " + fresh);
        // 反过来：全删光（空集合）也必须是空的
        assertTrue(ClientPortalSubscription.newIds(Set.of(GATE_A), List.of()).isEmpty());
    }

    @Test
    void currentOrderIsPreservedAndDuplicatesCollapse() {
        // 同一帧里出现重复 id（理论上不该有）只算一条；顺序按当前列表，便于日志比对
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(), List.of(GATE_B, GATE_A, GATE_B));
        assertEquals(List.of(GATE_B, GATE_A), fresh);
    }

    @Test
    void nullInputsAreTolerated() {
        // tick 里任何一处 NPE 都会打断整帧；纯函数对 null 宽容，行为退化为"没有新门"
        assertTrue(ClientPortalSubscription.newIds(null, null).isEmpty());
        assertTrue(ClientPortalSubscription.newIds(null, List.of()).isEmpty());
        assertEquals(List.of(GATE_C), ClientPortalSubscription.newIds(null, List.of(GATE_C)));
    }
}
