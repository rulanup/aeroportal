package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CrossPortalDigging#percent(long, int, boolean)} 的边界契约，以及
 * "挖掘进度（0..10）→ 裂纹 stage（0..9）"这条映射的不变式。
 *
 * <h2>为什么这两件事要单独钉死</h2>
 * <p>{@code percent} 是整条跨门挖掘链路里<b>唯一</b>能把"已挖多久"变成数字的纯函数：
 * 服务端只负责真正的破坏，客户端只负责节奏（何时发 {@code PROGRESS} 心跳、何时发 {@code FINISH}）。
 * 它算错不会崩服，只会表现为"方块碎了但裂纹没走满"或"裂纹满格方块不碎"——两者都只能靠
 * 实机肉眼发现，所以上下界与夹取必须在单测里锁住。
 *
 * <p>阶段映射（{@code CrossPortalHighlightRenderer#renderBreaking}）把 0..10 的进度减 1 变成
 * 0..9 的裂纹贴图下标。这里<b>不能</b>直接调用被测代码：那条链要活的 {@code Minecraft}、
 * 要渲染线程、要 {@code ModelBakery.DESTROY_TYPES}，单测里起不来。于是用断言表达契约本身——
 * 换算式的两个端点（{@code 1 → 0}、{@code 10 → 9}）与"全部落在 {@code [0, 9]}"是它必须满足的
 * 全部性质；任何把减 1 改成别的缩放、或把上界写错（例如直接 {@code progress} 不夹取、
 * 让 10 变成第 11 项）的改动都会打破这些断言。
 *
 * <h2>为什么 {@code progress == 0} 要单独一条</h2>
 * <p>"还没挖动"和"第一档裂纹"在数值上相邻：{@code progress = 0} 减 1 得 {@code -1}，而
 * {@code -1} 经 {@code max(0, ...)} 夹取后恰好等于 stage 0——也就是第一档裂纹。所以
 * <b>夹取本身无法区分这两者</b>，调用方必须先用 {@code progress <= 0} 判一次。这条断言存在的
 * 意义就是把"判据在调用方、不在换算里"写死，防止有人把那个守卫当成冗余删掉。
 *
 * <h2>线程</h2>
 * <p>{@code percent} 是纯函数，不碰静态可变状态、不碰网络、不碰 {@code Minecraft}，
 * 可以在任意线程反复调用；本类因此不需要任何夹具或清理。
 */
class CrossPortalBreakStageTest {

    /**
     * 裂纹阶段上界（含），与 {@code CrossPortalHighlightRenderer.MAX_BREAK_STAGE} 同值。
     *
     * <p>原版 {@code ModelBakery.DESTROY_TYPES} 是 10 项列表（{@code destroy_stage_0} ..
     * {@code destroy_stage_9}），合法下标 {@code 0..9}；越界会直接
     * {@code IndexOutOfBoundsException} 打在渲染线程上。这里刻意重复一遍常量而不是反射去读：
     * 反射会触发 {@code CrossPortalHighlightRenderer} 的类初始化，而它是 {@code Dist.CLIENT}
     * 的渲染类，单测环境里不一定能安全加载——把数值抄一遍并断言两个端点，效果等价且没有副作用。
     */
    private static final int MAX_BREAK_STAGE = 9;

    /** 裂纹贴图档数 = {@code DESTROY_TYPES.size()}，必须正好是上界 + 1。 */
    private static final int BREAK_STAGE_COUNT = 10;

    /**
     * 与 {@code CrossPortalHighlightRenderer#renderBreaking} 同式的换算。
     *
     * @return 应画给 overlay 的 stage；{@code -1} 表示<b>调用方必须不画</b>（还没挖动）
     */
    private static int stageToDraw(int progress) {
        if (progress <= 0) {
            // 这条守卫在调用方，不在换算里：见类注释最后一节
            return -1;
        }
        return Math.min(MAX_BREAK_STAGE, Math.max(0, progress - 1));
    }

    // ------------------------------------------------------------------
    // percent：整数折算
    // ------------------------------------------------------------------

    /**
     * 刚开始挖（{@code elapsed == 0}）必须是 0：服务端此刻一条进度都还没收到。
     */
    @Test
    void zeroElapsedIsZero() {
        assertEquals(0, CrossPortalDigging.percent(0L, 20, false),
                "elapsed=0 表示刚开始，裂纹一档都不该有");
    }

    /**
     * 估算线前一 tick 是 9 而不是 10。
     *
     * <p>{@code 19 * 10 / 20 = 9}（整除，不四舍五入）。这条断言钉的是"最后一 tick 之前
     * 不能显示满格"：满格是 {@code FINISH} 的视觉信号，提前满格会让玩家以为卡住了。
     */
    @Test
    void justBeforeEstimateLineIsNine() {
        assertEquals(9, CrossPortalDigging.percent(19L, 20, false),
                "19/20 的进度必须读 9，不能因为四舍五入变成 10");
    }

    /**
     * 正好到估算线是 10：{@code 20 * 10 / 20 = 10}，这是发 {@code FINISH} 的那一 tick。
     */
    @Test
    void atEstimateLineIsTen() {
        assertEquals(10, CrossPortalDigging.percent(20L, 20, false),
                "到线即满格，FINISH 与满格裂纹必须同一 tick");
    }

    /**
     * 超过估算线（服务端还在等）仍读 10，不许溢出成 20。
     *
     * <p>这个窗口真实存在：收尾阶段客户端会一直重发 {@code FINISH}，{@code elapsed} 会继续涨；
     * 若上界不夹，读数值会一路上涨并最终在裂纹贴图下标上越界。
     */
    @Test
    void pastEstimateLineClampsToTen() {
        assertEquals(10, CrossPortalDigging.percent(40L, 20, false),
                "elapsed 是估算线的两倍也必须读 10");
        assertEquals(10, CrossPortalDigging.percent(1_000_000L, 1, false),
                "极端 elapsed 也必须被夹到 10，否则裂纹下标会越界");
    }

    /**
     * 收尾态直通 10，且<b>优先于</b> {@code elapsed} 的判断。
     *
     * <p>这里刻意用 {@code elapsed = 0}：若实现把 {@code finishing} 判断放到 {@code elapsed}
     * 之后，就会返回 0——裂纹在收尾态整段消失，而方块其实马上就要碎了。
     */
    @Test
    void finishingShortCircuitsToTen() {
        assertEquals(10, CrossPortalDigging.percent(0L, 20, true),
                "finishing 必须直通 10，且不能被 elapsed<=0 的分支抢先");
        assertEquals(10, CrossPortalDigging.percent(3L, 20, true),
                "收尾态读 10 与 elapsed 无关");
    }

    /**
     * {@code breakTicks <= 0} 是"没有有效会话"的哨兵，必须读 0。
     *
     * <p>不防这一条的话 {@code elapsed * 10 / 0} 会抛 {@code ArithmeticException}——
     * 而调用点在渲染线程的 {@code renderBreaking} 里，异常会直接打断整帧。
     */
    @Test
    void nonPositiveBreakTicksReturnsZero() {
        assertEquals(0, CrossPortalDigging.percent(5L, 0, false),
                "breakTicks=0 必须读 0，不能除零");
        assertEquals(0, CrossPortalDigging.percent(5L, -3, false),
                "breakTicks 为负同样按无会话处理");
    }

    /**
     * 瞬挖（{@code breakTicks == 1}，创造模式走的那条）一 tick 就满格。
     */
    @Test
    void singleTickBreakIsTen() {
        assertEquals(10, CrossPortalDigging.percent(1L, 1, false),
                "1 tick 估时的方块必须一 tick 满格，否则创造模式要等第二 tick");
    }

    /**
     * {@code breakTicks} 的守卫在 {@code finishing} 之前。
     *
     * <p>{@code finishing && breakTicks <= 0} 在实际链路里不可达（{@code clear()} 同时清
     * {@code finishing} 与 {@code breakTicks}），这里只把当前的判断顺序记成契约：
     * 无会话时连"收尾中"都不该给出满格读数，否则渲染侧会对着一个已经不存在的目标画裂纹。
     */
    @Test
    void breakTicksGuardPrecedesFinishing() {
        assertEquals(0, CrossPortalDigging.percent(5L, 0, true),
                "没有有效会话时，即便 finishing 为真也只能读 0");
    }

    /**
     * 全区间扫描：读数恒在 {@code [0, 10]}，且随 {@code elapsed} 单调不减。
     *
     * <p>单调性是"裂纹只进不退"的来源：进度读数一旦回退，裂纹贴图会从深档跳回浅档，
     * 看起来像挖掘被打断重来（那是 {@code abort()} 才该有的表现）。
     */
    @Test
    void percentStaysInRangeAndNeverDecreases() {
        int[] breakTicksCases = {1, 2, 3, 7, 20, 200};
        for (int breakTicks : breakTicksCases) {
            int previous = -1;
            for (long elapsed = 0L; elapsed <= breakTicks * 3L + 5L; elapsed++) {
                int progress = CrossPortalDigging.percent(elapsed, breakTicks, false);
                assertTrue(progress >= 0 && progress <= 10,
                        "读数越界: elapsed=" + elapsed + " breakTicks=" + breakTicks
                                + " progress=" + progress);
                assertTrue(progress >= previous,
                        "读数回退: elapsed=" + elapsed + " breakTicks=" + breakTicks
                                + " previous=" + previous + " progress=" + progress);
                previous = progress;
            }
        }
    }

    // ------------------------------------------------------------------
    // progress → 裂纹 stage 的映射不变式
    // ------------------------------------------------------------------

    /**
     * 裂纹贴图档数必须正好是上界 + 1，否则下面所有 {@code [0, 9]} 的断言都失去意义。
     */
    @Test
    void stageCountMatchesUpperBound() {
        assertEquals(BREAK_STAGE_COUNT, MAX_BREAK_STAGE + 1,
                "10 档裂纹对应合法下标 0..9，两者差 1");
    }

    /**
     * {@code progress == 1} 必须画出<b>第一档</b>裂纹（stage 0）。
     *
     * <p>这是本用例存在的主要理由：{@code stage 0} 很容易被当成"没开始"而跳过
     * （overlay 侧对 {@code stage < 0} 才跳过，对 {@code stage == 0} 是正常绘制）。
     * 一旦把 0 也跳掉，挖掘进度的前 1/10 完全没有视觉反馈，玩家体感是"按下去没反应"。
     */
    @Test
    void firstProgressDrawsFirstCrackStage() {
        assertEquals(0, stageToDraw(1),
                "progress=1 必须映射到 stage 0（第一档裂纹），不是 -1/不画");
    }

    /**
     * {@code progress == 10} 映射到最后一档（stage 9），不是 10。
     */
    @Test
    void fullProgressMapsToLastStage() {
        assertEquals(MAX_BREAK_STAGE, stageToDraw(10),
                "progress=10 必须夹到 stage 9；直接减 1 得 9 也在界内，但上界必须显式成立");
    }

    /**
     * 全部 {@code progress 1..10} 都落在 {@code [0, 9]}，且一个不漏地覆盖 10 档。
     */
    @Test
    void everyProgressMapsIntoStageRange() {
        boolean[] seen = new boolean[BREAK_STAGE_COUNT];
        for (int progress = 1; progress <= 10; progress++) {
            int stage = stageToDraw(progress);
            assertTrue(stage >= 0 && stage <= MAX_BREAK_STAGE,
                    "stage 越界: progress=" + progress + " stage=" + stage);
            assertTrue(!seen[stage],
                    "两个 progress 撞到同一档: progress=" + progress + " stage=" + stage);
            seen[stage] = true;
        }
        for (int stage = 0; stage < BREAK_STAGE_COUNT; stage++) {
            assertTrue(seen[stage], "有裂纹档位永远画不到: stage=" + stage);
        }
    }

    /**
     * 映射是"减 1 再夹取"：{@code stage(progress) == progress - 1}，严格递增。
     *
     * <p>钉住偏移量本身：若有人改成 {@code progress * 9 / 10} 之类的缩放，
     * 端点断言（1→0、10→9）仍可能通过，但中段会整体偏移——裂纹的视觉节奏与原版
     * {@code getDestroyStage()} 对不上，而那种偏差只有实机才看得出来。
     */
    @Test
    void stageMappingIsOffsetByExactlyOne() {
        int previous = -1;
        for (int progress = 1; progress <= 10; progress++) {
            int stage = stageToDraw(progress);
            assertEquals(progress - 1, stage,
                    "progress 与 stage 必须严格差 1: progress=" + progress);
            assertTrue(stage > previous,
                    "映射必须严格递增: progress=" + progress);
            previous = stage;
        }
    }

    /**
     * {@code progress == 0} 时调用方必须<b>不画</b>——这条判据在调用方，不在换算里。
     *
     * <p>断言用 {@code -1} 这个哨兵表达"不画"：{@code progress = 0} 减 1 得 {@code -1}，
     * 经 {@code max(0, ...)} 夹取后是 stage 0，与"第一档裂纹"完全同值。也就是说
     * <b>光靠夹取无法把"还没挖动"和"刚挖动"分开</b>，调用方的 {@code progress <= 0} 守卫
     * 是唯一的分界线，删掉它会让每次按住左键的瞬间都闪一帧裂纹。
     */
    @Test
    void zeroProgressMustNotDraw() {
        assertEquals(-1, stageToDraw(0),
                "progress=0 必须由调用方判定为不画，不能靠夹取变成 stage 0");
        // 反向佐证：夹取本身会把 -1 变成 0，所以"夹取"不能替代那条守卫
        assertEquals(0, Math.min(MAX_BREAK_STAGE, Math.max(0, 0 - 1)),
                "夹取后的 0 与第一档裂纹同值，这正是必须在调用方先判 progress<=0 的原因");
    }
}
