package com.aeroportal.block;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PortalFrameBlock#trimToCapacity} 的纯数据测试。
 *
 * <p>为什么只测这一小块：选择状态机（选角点、跨维度配对、建门）每一步都要真玩家、真世界、真维度，
 * 属于 GameTest 的地盘；而"容量兜底"是纯数据结构操作，把它和世界状态解耦之后才能在这里廉价地钉死契约。
 * 这类"正常永远不触发、触发时又不能出错"的兜底逻辑，恰恰最容易被后续改动悄悄弄坏
 * （例如把容器换回无序 Map，编译与运行都不会报错，只是丢的不再是最旧的）。
 *
 * <p>这里刻意不构造 {@code BlockState}/{@code Level}/{@code Player}：本仓库的纯 JUnit 不跑
 * {@code Bootstrap}（见 {@code PortalLinkSerializationTest} 里关于 {@code Level.OVERWORLD} 的注释），
 * 触碰那些类会把测试变成"能不能加载注册表"的赌博。
 *
 * <p>注意调用 {@link PortalFrameBlock} 的静态方法会连带初始化父类 {@code Block}，
 * 所以表的值用 {@code String} 而不是私有的 {@code CornerSelection}（测试够不着那个类型，
 * 而且裁剪本来就不该关心值的类型）。{@code Block} 的静态初始化只建缓存、日志器与一个空 IdMapper，
 * 不查注册表——这是本测试能跑的前提；将来若它开始依赖 {@code Bootstrap}，
 * 正确的做法是把裁剪逻辑挪进一个不继承 {@code Block} 的纯工具类，而不是给这个测试加 {@code @Disabled}。
 */
class PortalFrameSelectionTest {

    /** 造一张插入有序的表；value 只要可区分就够，裁剪函数不关心它是什么。 */
    private static LinkedHashMap<UUID, String> table(int size) {
        LinkedHashMap<UUID, String> selections = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            selections.put(key(i), "player-" + i);
        }
        return selections;
    }

    /** 固定 UUID 而非 randomUUID：断言失败时输出可直接比对，"第几条被删了"一眼能看出来。 */
    private static UUID key(int index) {
        return new UUID(0L, index);
    }

    private static List<UUID> insertionOrder(Map<UUID, ?> selections) {
        return new ArrayList<>(selections.keySet());
    }

    @Test
    void doesNotTouchTableBelowCapacity() {
        LinkedHashMap<UUID, String> selections = table(3);

        assertEquals(0, PortalFrameBlock.trimToCapacity(selections, 256));

        // 未超限时连顺序都不该变：裁剪不是"重排"，任何移动都可能让真正的插入顺序失真
        assertEquals(3, selections.size());
        assertEquals(List.of(key(0), key(1), key(2)), insertionOrder(selections));
    }

    @Test
    void dropsOldestFirstWhenOverCapacity() {
        LinkedHashMap<UUID, String> selections = table(5);

        assertEquals(2, PortalFrameBlock.trimToCapacity(selections, 3));

        assertEquals(3, selections.size());
        // 留下的必须是最新插入的三条：丢表头，而不是随机丢或丢表尾
        assertEquals(List.of(key(2), key(3), key(4)), insertionOrder(selections));
    }

    @Test
    void keepsInsertionOrderOfSurvivors() {
        LinkedHashMap<UUID, String> selections = table(6);

        PortalFrameBlock.trimToCapacity(selections, 4);
        assertEquals(List.of(key(2), key(3), key(4), key(5)), insertionOrder(selections));

        // 再裁一次：已经在上限内，必须一条都不动（幂等，不能"每次调用都再丢一条"）
        assertEquals(0, PortalFrameBlock.trimToCapacity(selections, 4));
        assertEquals(List.of(key(2), key(3), key(4), key(5)), insertionOrder(selections));
        // 值与键成对留下，没有因为迭代器删除而变成 null
        assertEquals("player-5", selections.get(key(5)));
    }

    @Test
    void doesNotDropWhenSizeEqualsCapacityExactly() {
        // 边界：size == capacity 不是"超限"。写成 size > capacity 才对，写成 >= 就会白白丢一条
        LinkedHashMap<UUID, String> selections = table(256);

        assertEquals(0, PortalFrameBlock.trimToCapacity(selections, 256));

        assertEquals(256, selections.size());
        assertEquals(key(0), insertionOrder(selections).get(0));
    }

    @Test
    void removesOnlyTheExcessNotTheWholeTable() {
        LinkedHashMap<UUID, String> selections = table(300);

        assertEquals(300 - 256, PortalFrameBlock.trimToCapacity(selections, 256));

        assertEquals(256, selections.size());
        // 正好丢掉最旧的 44 条，剩下的表头是第 44 条
        assertEquals(key(44), insertionOrder(selections).get(0));
    }

    @Test
    void newestEntrySurvivesItsOwnTrim() {
        // 模拟 PortalFrameBlock#selectionFor 的真实顺序：先建条目，再裁剪。
        // 若裁剪把刚建的那条自己删掉，玩家会"选了但服务端不认"——这是最隐蔽的一种回归
        LinkedHashMap<UUID, String> selections = table(256);
        UUID newest = key(999);
        selections.put(newest, "just-now");
        assertEquals(257, selections.size());

        PortalFrameBlock.trimToCapacity(selections, 256);

        assertTrue(selections.containsKey(newest));
        assertEquals(256, selections.size());
        assertFalse(selections.containsKey(key(0)));
    }

    @Test
    void zeroCapacityEmptiesTheTable() {
        // capacity <= 0 的语义是"一条都不留"（文档里写明，不做特殊拒绝）；
        // 这里锁住它，免得将来有人把它改成"负值当作无限"却没人发现
        LinkedHashMap<UUID, String> selections = table(4);

        assertEquals(4, PortalFrameBlock.trimToCapacity(selections, 0));

        assertTrue(selections.isEmpty());
    }

    @Test
    void capacityLimitIsUsable() {
        // 上限 <= 0 会让每次右键都把全表清空（见上一个测试的语义），属于配置性回归
        assertTrue(PortalFrameBlock.MAX_SELECTIONS > 0,
                "MAX_SELECTIONS 必须为正，否则每次选点都会清空所有人的状态");
    }
}
