package com.aeroportal.portal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RemoteEntityPolicy} 三条判据的<b>纯函数单测</b>：
 * {@link RemoteEntityPolicy#shouldDrawMirror}、{@link RemoteEntityPolicy#shouldTrack}、
 * {@link RemoteEntityPolicy#isStale}。
 *
 * <h2>为什么这些判据值得逐条钉死</h2>
 * <p>三条判据的错法全部是<b>静默</b>的：不抛异常、不打日志，只表现为门里"多出一只""少了一只"
 * 或"一只站着不动"。它们在实机里只能靠盯着门洞看，无法归因——尤其是下面这两条：
 * <ul>
 *   <li><b>同维度近距离重影</b>：{@code sameDimension && presentInLocalLevel} 时若没有提前返回，
 *       原版实体循环已经用<b>同一个实体对象、同一套 view/projection</b> 画过一遍，
 *       再画一次不是"轻微错位"，而是<b>像素级完全重合的两次绘制</b>——半透明层（史莱姆、
 *       光灵箭、附魔光效）明显加深，深度测试下还会闪烁。这条去重是 {@link #sameDimensionDedupIsCore()}
 *       唯一钉住的东西。</li>
 *   <li><b>幻影快照</b>：{@code isStale} 的"时钟倒退"分支若写成 {@code true}，
 *       服务端 {@code gameTime} 与客户端 {@code gameTime} 只要差几个 tick，
 *       每一条刚到的快照都会在到达的那一帧被判死，门内实体疯狂闪烁。</li>
 * </ul>
 *
 * <h2>为什么是纯 JUnit 而不是 GameTest</h2>
 * <p>三条判据全是无状态布尔表达式，不碰 {@code ClientLevel}、不读网络包、不做射线。
 * GameTest 里跑它们只能顺带证明"服务端 tick 下结果相同"，代价是一整套模板/批次/时序约束
 * （每个方法唯一 batch、断言必须抛 {@code GameTestAssertException} 而非 {@code AssertionError}），
 * 而收益为零。判据的正确性不依赖世界状态，放在 {@code src/test} 里跑得最快、失败信息最准。
 *
 * <p><b>参数顺序是判据的一部分</b>：三个方法都有一串同类型 {@code boolean}，
 * 传反了编译器不会报错。本类每个断言都把"为什么这组入参指向这条分支"写进消息，
 * 避免日后重构签名时整片静默错位。
 */
class RemoteEntityPolicyTest {

    /** 与地形层共用的半径口径：视距减 4 个区块、下限 32 格。这里取一个具体值即可，判据只做比较。 */
    private static final double REACH = 64.0D;

    // ================================================================
    // 1. shouldDrawMirror —— 去重核心（同维度近距离不重影）
    // ================================================================

    /**
     * <b>核心钉子</b>：同维度 + 本地 {@code ClientLevel} 里已有它 ⇒ <b>不画</b>。
     *
     * <p>这正是"同维度近距离不重影"的判据。中近距离门对时，门对侧的区块往往就在本地世界里，
     * 只是落在主相机 {@code ViewArea} 之外；原版 {@code LevelRenderer#renderLevel} 的
     * {@code entitiesForRendering()} 在离屏通道里已经把它画过一遍。此时若再画一次，
     * 得到的是像素级完全重合的两次绘制，不是错位重影。
     *
     * <p>断言里刻意把距离取遍 {@code 0}、中距、<b>恰好等于上限</b>、<b>超出上限</b>四档：
     * 去重必须<b>先于</b>距离判据生效，四档结果必须一致是 {@code false}——
     * 只要其中一档变成 {@code true}，就说明去重被写到了距离判断之后（或被写成 {@code ||}）。
     */
    @Test
    void sameDimensionDedupIsCore() {
        // 前置：同样这组入参、只把 presentInLocalLevel 翻成 false，结果必须是 true。
        // 否则下面的 false 可能来自视锥/距离/NaN 等别的原因，钉不住"去重"这一条。
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(true, false, true, 8.0D, REACH),
                "前置：同维度但本地没有它 ⇒ 必须镜像（否则跨区块的门里会一只实体都看不到）");

        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, true, true, 0.0D, REACH),
                "距离 0（实体就在虚拟相机脚下）：同维度 + 本地已有 ⇒ 不画，"
                        + "否则半透明层像素级加深、深度测试下闪烁");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, true, true, 8.0D, REACH),
                "中距 8 格：同维度 + 本地已有 ⇒ 不画（这是中近距离门对最常见的形态）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, true, true, REACH, REACH),
                "距离恰好等于上限：去重仍必须生效（去重先于距离判据，等号不能成为例外）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, true, true, REACH * 2.0D, REACH),
                "距离超出上限：同维度 + 本地已有 ⇒ 不画（这条本来就该被距离挡掉，"
                        + "但它同时证明去重没被写成「距离近才查本地」）");
    }

    /**
     * 同维度但本地世界里<b>没有</b>它 ⇒ 必须镜像。
     *
     * <p>门对侧超出原版实体追踪距离（或区块未加载）时，本地 {@code ClientLevel} 里确实没有这个实体，
     * 原版循环没画过它，离屏通道是唯一能画出它的地方。这里把距离一路压到<b>恰好等于上限</b>，
     * 钉住"等号算在范围内"：地形层画到 {@code remoteReachBlocks} 为止，实体必须同步画到那里，
     * 否则边界上一圈实体会凭空消失。
     */
    @Test
    void sameDimensionAbsentLocallyIsMirrored() {
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(true, false, true, 8.0D, REACH),
                "同维度、本地没有、视锥内、距离 8 格 ⇒ 必须画");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(true, false, true, REACH, REACH),
                "距离<b>恰好等于</b>上限 ⇒ 必须画（等号算在范围内，与地形层同一口径）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, false, true, REACH + 0.001D, REACH),
                "距离刚超过上限 0.001 格 ⇒ 不画（地形层没画那片方块，实体照画就是站在虚空里）");
    }

    /**
     * 跨维度时，本地实体表里有没有同 id 的实体<b>都不影响</b>镜像。
     *
     * <p>客户端只有一个 {@code ClientLevel}，跨维度时本地那个 UUID 要么是<b>另一个人</b>，
     * 要么本地根本没有目标维度的实体——两种情况都<b>不能</b>拿它当去重依据。
     * 若判据写成 {@code presentInLocalLevel → 不画}（漏掉 {@code sameDimension} 这个与条件），
     * 一个和本地某实体撞号的远端实体会被无辜跳过，门里平白少一只。
     */
    @Test
    void crossDimensionIgnoresLocalLevelPresence() {
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, true, true, 8.0D, REACH),
                "跨维度 + 本地有同 id 实体 ⇒ 仍必须画（本地那个是另一个人，不能当去重依据）");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, false, true, 8.0D, REACH),
                "跨维度 + 本地没有 ⇒ 必须画（基线，证明上面那条不是碰巧）");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, true, true, REACH, REACH),
                "跨维度 + 本地有同 id + 距离恰好等于上限 ⇒ 必须画（跨维度路径同样吃等号）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, true, true, REACH + 1.0D, REACH),
                "跨维度 + 本地有同 id 但超出距离上限 ⇒ 不画（距离判据在跨维度路径上同样生效）");
    }

    // ================================================================
    // 2. shouldDrawMirror —— 视锥 / 距离 / NaN
    // ================================================================

    /**
     * 视锥外<b>恒不画</b>，与维度、本地是否存在、距离全部无关。
     *
     * <p>离屏通道只画门洞里那一片。不判视锥的话，门洞外的实体会被画进 FBO 边缘，
     * 合成时贴在门框外沿成为悬空残影——这类残影看起来像"门框上的污点"，实机里极难归因到实体。
     */
    @Test
    void outsideFrustumIsNeverDrawn() {
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, false, false, 0.0D, REACH),
                "视锥外 + 同维度 + 本地没有 ⇒ 不画（门框外悬空残影的来源）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, false, 0.0D, REACH),
                "视锥外 + 跨维度 + 本地没有 ⇒ 不画");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, true, false, 0.0D, REACH),
                "视锥外 + 跨维度 + 本地有同 id ⇒ 不画");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, false, false, REACH, REACH),
                "视锥外 + 距离恰好等于上限 ⇒ 不画（视锥判据先于距离，等号不构成例外）");
    }

    /**
     * 距离判据：{@code distance <= max}，<b>等号算在范围内</b>。
     *
     * <p>取等号这一档与地形层对齐：地形层画到 {@code remoteReachBlocks} 为止，实体若在等号处
     * 被判掉，边界上会出现"地形在、实体不在"的断层。
     */
    @Test
    void distanceBoundaryIsInclusive() {
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, false, true, 0.0D, 0.0D),
                "距离 0、上限 0 ⇒ 画（0 <= 0，等号成立）");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, false, true, 0.0D, REACH),
                "距离 0 ⇒ 画（实体正对虚拟相机）");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, false, true, REACH, REACH),
                "距离 == 上限 ⇒ 画");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, true, REACH + 1.0E-9D, REACH),
                "距离 == 上限 + 1e-9 ⇒ 不画（差一点点也必须判掉，避免「等于」被写成「约等于」）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, true, REACH * 10.0D, REACH),
                "距离远大于上限 ⇒ 不画");
        assertTrue(RemoteEntityPolicy.shouldDrawMirror(false, false, true, Double.POSITIVE_INFINITY,
                Double.POSITIVE_INFINITY),
                "距离与上限同为 +∞ ⇒ 画（+∞ <= +∞ 成立；这里只钉住比较本身没有额外守卫）");
    }

    /**
     * 距离为 {@code NaN} 时<b>恒不画</b>，哪怕视锥内、跨维度、本地没有。
     *
     * <p>{@code NaN <= x} 本身是 {@code false}，看似天然安全；但若判据被改写成
     * {@code !(distance > max)}（一个很自然的"取反"重构），{@code NaN} 会翻成 {@code true}，
     * 于是坐标算错（除零、未初始化）的实体会被画到门里的随机位置。这条断言专门钉住那个重构。
     */
    @Test
    void nanDistanceIsNeverDrawn() {
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, true, Double.NaN, REACH),
                "距离 NaN + 视锥内 + 跨维度 ⇒ 不画（无法证明在范围内就不画）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, false, true, Double.NaN, REACH),
                "距离 NaN + 同维度 + 本地没有 ⇒ 不画");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(true, true, true, Double.NaN, REACH),
                "距离 NaN + 同维度 + 本地已有 ⇒ 不画（去重与 NaN 两条都成立）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, true, 8.0D, Double.NaN),
                "上限为 NaN ⇒ 不画（8 <= NaN 为 false；上限算错时不能画）");
        assertFalse(RemoteEntityPolicy.shouldDrawMirror(false, false, true, Double.NaN, Double.NaN),
                "距离与上限都是 NaN ⇒ 不画（NaN <= NaN 为 false）");
    }

    // ================================================================
    // 3. shouldTrack —— 五个条件逐个取反
    // ================================================================

    /**
     * 基线：五个条件全部满足、距离在上限内 ⇒ 发。
     *
     * <p>下面每个"取反"用例都以此为对照，避免某个 {@code false} 其实来自距离或 NaN。
     */
    @Test
    void plainEntityInsideRangeIsTracked() {
        assertTrue(RemoteEntityPolicy.shouldTrack(false, false, false, false, 10.0D, 32.0D),
                "基线：非旁观、非隐身、未移除、非本人、距离 10 格 ⇒ 必须发");
        assertTrue(RemoteEntityPolicy.shouldTrack(false, false, false, false, 32.0D, 32.0D),
                "距离<b>恰好等于</b>上限 ⇒ 必须发（等号算在范围内，与渲染侧同一半径）");
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, false, false, 32.001D, 32.0D),
                "距离刚超过上限 0.001 格 ⇒ 不发（发得比画得远，就是每 tick 白白编码解码）");
    }

    /** 旁观者模式不发：他自己都穿不过方块，出现在门内镜像里是错的。 */
    @Test
    void spectatorIsNotTracked() {
        assertFalse(RemoteEntityPolicy.shouldTrack(true, false, false, false, 10.0D, 32.0D),
                "旁观者 ⇒ 不发（只有 isSpectator 为 true，其余四条全部满足）");
    }

    /** 隐身不发：原版客户端对隐身实体本来就不画，发过去只多一个"看不见但占位置"的东西。 */
    @Test
    void invisibleIsNotTracked() {
        assertFalse(RemoteEntityPolicy.shouldTrack(false, true, false, false, 10.0D, 32.0D),
                "隐身 ⇒ 不发（名牌/影子/碰撞错觉都来自这条漏判）");
    }

    /** 已移除不发：再发就是一条永远收不到 remove 的幽灵。 */
    @Test
    void removedIsNotTracked() {
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, true, false, 10.0D, 32.0D),
                "已移除 ⇒ 不发（否则客户端永远等不到 remove，门里留下幽灵）");
    }

    /** 订阅者本人不发：第三人称下门里会多出"另一个我"，还会跟着本地预测一起抖。 */
    @Test
    void selfIsNotTracked() {
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, false, true, 10.0D, 32.0D),
                "订阅者本人 ⇒ 不发（第三人称下门里多出「另一个我」，且随预测抖动像分身）");
    }

    /** 距离为 {@code NaN} 不发：与渲染侧同理，无法证明在范围内就不发。 */
    @Test
    void nanDistanceIsNotTracked() {
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, false, false, Double.NaN, 32.0D),
                "距离 NaN ⇒ 不发（坐标算错时不能往客户端灌位置）");
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, false, false, 10.0D, Double.NaN),
                "上限 NaN ⇒ 不发（10 <= NaN 为 false）");
    }

    /**
     * 任意一条不满足就整体拒绝，多条同时不满足也不改变结论（判据是纯 {@code ||} 短路，无优先级）。
     */
    @Test
    void anySingleSuppressionIsEnough() {
        assertFalse(RemoteEntityPolicy.shouldTrack(true, true, false, false, 10.0D, 32.0D),
                "旁观 + 隐身 ⇒ 不发");
        assertFalse(RemoteEntityPolicy.shouldTrack(false, false, true, true, 10.0D, 32.0D),
                "已移除 + 本人 ⇒ 不发");
        assertFalse(RemoteEntityPolicy.shouldTrack(true, true, true, true, 0.0D, 32.0D),
                "四条全中、距离 0 ⇒ 不发（距离再近也救不回来）");
        assertFalse(RemoteEntityPolicy.shouldTrack(true, true, true, true, Double.NaN, 32.0D),
                "四条全中 + NaN ⇒ 不发");
    }

    // ================================================================
    // 4. isStale —— 时间戳 / 超时 / 时钟倒退
    // ================================================================

    /**
     * 非正时间戳（含 0 这个"没有时间戳"的哨兵）⇒ 立即过期。
     *
     * <p>一个没有时间戳的快照无法证明自己新鲜，只能靠下一帧的完整快照重建。
     * 这里把 {@code nowTick} 与 {@code timeoutTicks} 都取到极大值，证明过期结论来自时间戳本身、
     * 与时间差无关。
     */
    @Test
    void nonPositiveTimestampIsStale() {
        assertTrue(RemoteEntityPolicy.isStale(0L, 1L, 20),
                "时间戳 0（哨兵：从未更新过）⇒ 过期");
        assertTrue(RemoteEntityPolicy.isStale(0L, Long.MAX_VALUE, Integer.MAX_VALUE),
                "时间戳 0 + 极大 now/timeout ⇒ 仍过期（结论来自时间戳，不来自时间差）");
        assertTrue(RemoteEntityPolicy.isStale(-1L, 1L, 20),
                "时间戳 -1 ⇒ 过期（非正数一律视为没有时间戳）");
        assertTrue(RemoteEntityPolicy.isStale(-100L, -100L, 20),
                "时间戳与 now 都是 -100（差为 0）⇒ 仍过期（先判时间戳，不进入时间差分支）");
        assertTrue(RemoteEntityPolicy.isStale(Long.MIN_VALUE, Long.MIN_VALUE, Integer.MAX_VALUE),
                "时间戳 Long.MIN_VALUE ⇒ 过期");
    }

    /**
     * 时间差在上限内（含<b>恰好等于</b>上限）⇒ 未过期。
     *
     * <p>等号这一档是刻意选的：{@code now - last == timeout} 表示"刚好沉默了 timeout 个 tick"，
     * 判据用 {@code >} 而不是 {@code >=}，所以这一帧仍然保留。若写成 {@code >=}，
     * 每一条快照都会在上限那一刻被提前一 tick 判死，门内实体出现规律性闪一下。
     */
    @Test
    void freshWithinTimeoutIsNotStale() {
        assertFalse(RemoteEntityPolicy.isStale(100L, 100L, 20),
                "差 0 tick ⇒ 未过期（本帧刚更新）");
        assertFalse(RemoteEntityPolicy.isStale(100L, 110L, 20),
                "差 10 < 20 ⇒ 未过期");
        assertFalse(RemoteEntityPolicy.isStale(100L, 120L, 20),
                "差<b>恰好等于</b> 20 ⇒ 未过期（判据是 >，等号保留）");
        assertFalse(RemoteEntityPolicy.isStale(1L, 1L + 999_999L, 999_999),
                "差恰好等于大 timeout ⇒ 未过期（等号与数值大小无关）");
    }

    /** 时间差超过上限 ⇒ 过期：服务端漏发 remove 时的兜底，否则门里留一只原地不动的僵尸。 */
    @Test
    void silenceBeyondTimeoutIsStale() {
        assertTrue(RemoteEntityPolicy.isStale(100L, 121L, 20),
                "差 21 > 20 ⇒ 过期（多一个 tick 就判死，等号属于上面那条）");
        assertTrue(RemoteEntityPolicy.isStale(1L, 1_000_000L, 20),
                "差远大于 timeout ⇒ 过期");
        assertTrue(RemoteEntityPolicy.isStale(1L, 2L, 0),
                "timeout 0：差 1 tick ⇒ 过期（非正 timeout 表示「下一个 tick 就算过期」）");
    }

    /**
     * <b>时钟倒退（{@code now < last}）刻意不算过期</b>。
     *
     * <p>服务端 {@code gameTime} 与客户端 {@code gameTime} 允许有若干 tick 的偏差
     * （客户端时间由 {@code ClientboundSetTimePacket} 同步）。若把负差当成过期，
     * 每一条刚到的快照都会在到达的那一帧被判死，表现为门内实体<b>疯狂闪烁</b>。
     * 这条断言就是防止后人"顺手"改成 {@code Math.abs(now - last) > timeout} 或 {@code != }。
     */
    @Test
    void clockGoingBackwardsIsNotStale() {
        assertFalse(RemoteEntityPolicy.isStale(200L, 150L, 20),
                "now 比 last 早 50 tick ⇒ 未过期（负差不判过期，否则门内实体疯狂闪烁）");
        assertFalse(RemoteEntityPolicy.isStale(200L, 199L, 0),
                "倒退 1 tick + timeout 0 ⇒ 未过期（负差 -1 不大于 0）");
        assertFalse(RemoteEntityPolicy.isStale(1_000_000L, 1L, 20),
                "倒退近一百万 tick ⇒ 未过期（任何负差都走这条，不做绝对值）");
        assertFalse(RemoteEntityPolicy.isStale(200L, 150L, -5),
                "倒退 50 tick + 负 timeout ⇒ 未过期（-50 不大于 -5）");
    }

    /**
     * 时间差用补码减法，在 {@code long} 回绕处仍然得到正确的小差值。
     *
     * <p>{@code last = Long.MAX_VALUE - 5}、{@code now = Long.MIN_VALUE + 5} 时，
     * 两者相差 {@code -2^64 + 11}，按 2^64 取模正是 {@code 11}——也就是说回绕只跨了 11 个 tick。
     * 若判据改成比较绝对大小（{@code now <= last}），这里会被判成"倒退"或"过期"，
     * 回绕瞬间全部快照一起误判。
     */
    @Test
    void wraparoundDifferenceIsTwosComplement() {
        long last = Long.MAX_VALUE - 5L;
        long now = Long.MIN_VALUE + 5L;

        // 前置：钉住"差就是 11"，防止日后有人换掉减法实现却让下面的断言碰巧还过
        assertTrue(now - last == 11L,
                "前置：跨 long 回绕的差必须是 11（-2^64 + 11 按 2^64 取模）");

        assertFalse(RemoteEntityPolicy.isStale(last, now, 20),
                "回绕后差 11 <= 20 ⇒ 未过期（不能因为 now 看起来更小就判过期）");
        assertTrue(RemoteEntityPolicy.isStale(last, now, 10),
                "回绕后差 11 > 10 ⇒ 过期（与上一条同一次减法，只是 timeout 更小）");
    }
}
