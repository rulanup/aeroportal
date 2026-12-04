package com.aeroportal.client;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.function.LongPredicate;
import net.minecraft.client.Minecraft;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 隔门挖掘的「敲击音节奏」与「挥手 / 进度读数」契约（纯 JUnit，无客户端实例）。
 *
 * <h2>为什么这些断言必须存在</h2>
 * <p>{@link CrossPortalDigging} 在 {@code Minecraft#continueAttack} 的 HEAD 把原版整段取消，
 * 而玩家的视听反馈全挂在那条链上：每 tick 挥手（{@code Minecraft#continueAttack:1641}）、
 * 每 4 tick 播一次 {@code SoundType#getHitSound()}
 * （{@code MultiPlayerGameMode#continueDestroyBlock:223-236}）。这两件事改由本类补播，
 * 于是「间隔是几 tick」「节奏怎么算」变成了<b>手感契约</b>而不是实现细节：
 * 间隔从 4 改成 3 或 5，单测外的一切都照常工作，只有玩家觉得"挖起来不像原版"。
 * 这类回归没有任何运行时错误可抓，只能靠把判据钉在测试里。
 *
 * <h2>为什么这里可以直接调客户端类</h2>
 * <p>本测试在纯 JUnit（无 {@code Minecraft} 实例）下运行：{@code Minecraft.getInstance()} 为
 * {@code null}，而 {@code progressPercent()} 对这条路径做了显式兜底（{@code elapsed} 退化为 0）。
 * 正是这个兜底让挖掘状态机可以在 GameTest / 单测里被安全读取，所以它本身也必须被断言住。
 */
class CrossPortalDigFeedbackTest {

    /**
     * 原版 {@code MultiPlayerGameMode#continueDestroyBlock} 的敲击音间隔：
     * {@code destroyTicks % 4 == 0} 时播一次 {@code SoundType#getHitSound()}。
     *
     * <p>这里单独留一份"原版基准值"而不是直接引用被测常量：两者一旦分叉（有人把实现改成 3
     * 或 5），{@code hitSoundIntervalIsFourTicksLikeVanilla} 才会红。只比对常量自己等于自己
     * 是恒真的空断言。
     */
    private static final int VANILLA_HIT_SOUND_INTERVAL_TICKS = 4;

    /**
     * 节奏判据：{@code elapsed % 4 == 0} 的那一 tick 播一次敲击音。
     *
     * <p><b>本 lambda 与 {@link CrossPortalDigging#playHitSound} 里的那一行必须同步</b>。
     * 实现里的原文是：
     * <pre>{@code
     * if ((now - startTick) % HIT_SOUND_INTERVAL_TICKS != 0L) {
     *     return;
     * }
     * }</pre>
     * 也就是 {@code elapsed = now - startTick} 满足 {@code elapsed % 4 == 0} 时才播。
     * 任一侧改动都必须同时改另一侧——两边不同步的后果是单测永远绿、实机手感却偏离原版。
     *
     * <p>{@code elapsed = 0} 在<b>判据</b>上必须为真：原版第一次走到
     * {@code continueDestroyBlock} 的"同一目标"分支时 {@code destroyTicks} 正是 0。
     * 但这里只钉判据、不钉<b>相位</b>——{@link CrossPortalDigging#begin} 目前只
     * {@code swing}、不调 {@code playHitSound}，而 {@code Minecraft#tick} 里
     * {@code handleKeybinds} 之后 {@code level.tick} 会把 {@code gameTime} 加 1，
     * 于是本行第一次被调用时 {@code elapsed} 已经是 1。也就是说 {@code elapsed == 0}
     * 这条分支在实机里<b>够不到</b>，第一声实际落在 {@code elapsed == 4}，比原版
     * （按下的下一 tick）晚约 2 tick。相位属于实机手感，单测不越界断言。
     */
    private static final LongPredicate HIT_SOUND_TICK = elapsed -> elapsed % 4L == 0L;

    // ------------------------------------------------------------------
    // 1. 间隔常量
    // ------------------------------------------------------------------

    @Test
    void hitSoundIntervalIsFourTicksLikeVanilla() throws ReflectiveOperationException {
        Field field = staticField("HIT_SOUND_INTERVAL_TICKS");
        int interval = field.getInt(null);

        assertEquals(VANILLA_HIT_SOUND_INTERVAL_TICKS, interval,
                "敲击音间隔必须与原版 continueDestroyBlock 的 destroyTicks % 4 一致（改成 3/5 会立刻改变手感）");
        assertEquals(4, interval, "敲击音间隔常量必须是 4 tick");
    }

    @Test
    void hitSoundIntervalIsAStaticFinalIntConstant() throws ReflectiveOperationException {
        // 必须保持 "private static final int"：它是编译期常量，才配得上"与原版同一个 4"这种契约；
        // 一旦有人把它变成实例字段或可变字段，节奏就可能在运行期被改掉。
        Field field = staticField("HIT_SOUND_INTERVAL_TICKS");
        int modifiers = field.getModifiers();
        assertTrue(Modifier.isStatic(modifiers), "HIT_SOUND_INTERVAL_TICKS 必须是 static");
        assertTrue(Modifier.isFinal(modifiers), "HIT_SOUND_INTERVAL_TICKS 必须是 final（节奏不许运行期改）");
        assertTrue(Modifier.isPrivate(modifiers), "HIT_SOUND_INTERVAL_TICKS 必须是 private（只是实现细节）");
        assertEquals(int.class, field.getType(), "HIT_SOUND_INTERVAL_TICKS 必须是 int（与 % 运算的类型对齐）");
    }

    // ------------------------------------------------------------------
    // 2. 节奏判据
    // ------------------------------------------------------------------

    @Test
    void hitSoundPlaysOnTicksZeroFourEightTwelve() {
        for (long elapsed : new long[]{0L, 4L, 8L, 12L}) {
            assertTrue(HIT_SOUND_TICK.test(elapsed),
                    "elapsed=" + elapsed + " 是 4 的整数倍，必须播敲击音（0 是按下第一 tick）");
        }
    }

    @Test
    void hitSoundStaysSilentOnOtherTicks() {
        for (long elapsed : new long[]{1L, 2L, 3L, 5L, 6L, 7L}) {
            assertFalse(HIT_SOUND_TICK.test(elapsed),
                    "elapsed=" + elapsed + " 不是 4 的整数倍，必须保持静音（否则间隔就变密了）");
        }
    }

    @Test
    void hitSoundRingsExactlyFiveTimesPerSecond() {
        // 20 tick = 1 秒：每 4 tick 一次恰好 5 声。这条把"间隔"翻译成人耳可判的密度，
        // 也顺带保证节奏不是"每 4 tick 响两次"之类的算错。
        int plays = 0;
        for (long tick = 0L; tick < 20L; tick++) {
            if (HIT_SOUND_TICK.test(tick)) {
                plays++;
            }
        }
        assertEquals(5, plays, "一秒 20 tick 内必须恰好响 5 声（20 / 4）");
    }

    @Test
    void rhythmPredicateStaysInSyncWithReflectedInterval() throws ReflectiveOperationException {
        // 把第 1 条（常量 == 4）与第 2 条（lambda 写死 4）焊在一起：
        // 只要有人改了常量却没改 lambda（或反过来），这里第一个 tick 就会红。
        int interval = staticField("HIT_SOUND_INTERVAL_TICKS").getInt(null);
        for (long elapsed = 0L; elapsed < 64L; elapsed++) {
            boolean expected = elapsed % interval == 0L;
            assertEquals(expected, HIT_SOUND_TICK.test(elapsed),
                    "elapsed=" + elapsed + " 的节奏判据与 HIT_SOUND_INTERVAL_TICKS=" + interval
                            + " 不一致：lambda 与 playHitSound 里那一行已经不同步");
        }
    }

    // ------------------------------------------------------------------
    // 3. 无客户端时的读数安全
    // ------------------------------------------------------------------

    @Test
    void progressPercentIsZeroWithoutClient() {
        requireNoClient();
        assertFalse(CrossPortalDigging.isActive(), "前置：纯 JUnit 下不应存在进行中的会话");

        int percent = assertDoesNotThrow(CrossPortalDigging::progressPercent,
                "无会话/无客户端时读进度绝不能抛异常（它由渲染与调试入口调用）");
        assertEquals(0, percent, "无会话时进度读数必须是 0");
    }

    @Test
    void progressPercentSurvivesLiveSessionWithoutClient() throws ReflectiveOperationException {
        requireNoClient();
        Field active = staticField("active");
        Field breakTicks = staticField("breakTicks");
        try {
            // 造一个"会话已开"的静态状态：这样 progressPercent 才会真的走到
            // Minecraft.getInstance() 那一行，把 mc == null 的兜底分支覆盖掉。
            active.setBoolean(null, true);
            breakTicks.setInt(null, 20);
            assertTrue(CrossPortalDigging.isActive(), "前置：会话已就绪");

            int percent = assertDoesNotThrow(CrossPortalDigging::progressPercent,
                    "Minecraft.getInstance()==null 时必须退化为 elapsed=0，而不是 NPE");
            assertEquals(0, percent, "拿不到 level 时 elapsed 退化为 0，进度必须是 0（而不是崩）");
        } finally {
            // 静态状态机是进程级单例：无论如何都要清账，否则会污染同 JVM 的其它用例。
            // 此时 portalId/pos/face 仍为 null，reset() 内部的 send(ABORT) 会提前返回，不会发包。
            CrossPortalDigging.reset();
        }
        assertFalse(CrossPortalDigging.isActive(), "reset() 之后必须回到未激活状态");
    }

    // ------------------------------------------------------------------
    // 4. isActive 与 percent 解耦
    // ------------------------------------------------------------------

    @Test
    void isActiveIsFalseBeforeBegin() {
        assertFalse(CrossPortalDigging.isActive(), "未 begin 时 isActive 必须为 false");
        // 纯读：重复调用不得改变状态（它被右键拦截每 tick 调用）
        assertFalse(CrossPortalDigging.isActive(), "isActive 必须是纯读，不能有副作用");
        assertFalse(CrossPortalDigging.isActive());
    }

    @Test
    void percentIsPureAndIndependentOfActive() {
        // percent 是"时间进、数字出"的纯函数内核：它<b>不读</b> active。
        // 这正是它能在无客户端环境里被完整覆盖的前提——若哪天有人把 active 判断塞进去，
        // 下面每一条都会立刻变成 0，本用例就会红。
        assertFalse(CrossPortalDigging.isActive(), "前置：没有进行中的会话");

        assertEquals(0, CrossPortalDigging.percent(0L, 20, false), "刚开始（elapsed=0）必须是 0");
        assertEquals(5, CrossPortalDigging.percent(10L, 20, false), "挖到一半必须是 5/10");
        assertEquals(10, CrossPortalDigging.percent(20L, 20, false), "到达估算线必须是 10");
        assertEquals(10, CrossPortalDigging.percent(1000L, 20, false), "超出估算线必须夹到 10（不许溢出）");
        assertEquals(0, CrossPortalDigging.percent(-5L, 20, false), "负 elapsed 视为刚开始，必须是 0");
        assertEquals(0, CrossPortalDigging.percent(10L, 0, false), "breakTicks<=0 说明没有有效会话");
        assertEquals(0, CrossPortalDigging.percent(10L, -3, false), "负 breakTicks 同样是无效会话");
        assertEquals(10, CrossPortalDigging.percent(10L, 20, true), "收尾态恒为 10");
        assertEquals(10, CrossPortalDigging.percent(0L, 20, true), "收尾态恒为 10（连 elapsed=0 也是 10）");
        assertEquals(0, CrossPortalDigging.percent(0L, 0, true), "breakTicks 无效时连收尾态也返回 0");

        // 关键对照：percent 已经给出非零读数，而 isActive() 仍然为 false —— 两者互不依赖。
        assertEquals(5, CrossPortalDigging.percent(10L, 20, false));
        assertFalse(CrossPortalDigging.isActive(), "percent 不得反向影响 active 状态");
    }

    @Test
    void progressPercentGatesOnActiveWhilePercentDoesNot() {
        // 分工要写死：percent 是纯函数（给数），progressPercent 才是"没有会话就报 0"的闸门。
        // 混为一谈的后果是有人拿 percent 当"当前是否在挖"的判据，结果永远为真。
        assertEquals(5, CrossPortalDigging.percent(10L, 20, false), "percent 不看 active");
        assertEquals(0, CrossPortalDigging.progressPercent(), "progressPercent 在无会话时必须报 0");
        assertFalse(CrossPortalDigging.isActive());
    }

    // ------------------------------------------------------------------
    // 挥手 / 接管入口的空客户端契约
    // ------------------------------------------------------------------

    @Test
    void entryPointsAreNullSafeAndYieldToVanillaWhenIdle() {
        // 三个入口由 MinecraftAttackMixin 注入，启动未就绪 / 断线窗口里 mc 可能为 null。
        // 返回值语义就是"挥手契约"：
        //  - onContinueAttack 返回 false → 原版 Minecraft#continueAttack:1641 的每 tick 挥手照跑；
        //    返回 true 才是我们接管、并由 CrossPortalDigging 自己 swing。没有会话时必须放行，
        //    否则玩家在门前就"手不动"了。
        assertFalse(CrossPortalDigging.onContinueAttack(null),
                "无会话时必须放行原版 continueAttack（挥手交还原版）");
        assertFalse(CrossPortalDigging.onStartAttack(null),
                "无客户端时必须交还原版 startAttack，不能接管");
        assertDoesNotThrow(() -> CrossPortalDigging.tick(null),
                "tick(null) 必须是无操作：它挂在 Minecraft#tick 尾部，抛异常就是客户端崩溃");
        assertFalse(CrossPortalDigging.isActive(), "空客户端入口不得留下会话");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 断言当前测试 JVM 里没有 {@code Minecraft} 实例。
     *
     * <p>这是上面几条"无客户端"断言的语义前提：有实例时 {@code progressPercent} 会走另一条分支
     * （读 {@code mc.level.getGameTime()}），断言 0 就可能只是因为 level 为 null 而侥幸通过，
     * 覆盖的路径已经不是我们想测的那条了。若这里变红，说明测试环境变了，需要重新设计用例。
     */
    private static void requireNoClient() {
        assertNull(Minecraft.getInstance(),
                "纯 JUnit 下不应存在 Minecraft 实例；若这里不为 null，说明测试 JVM 被塞进了客户端环境");
    }

    private static Field staticField(String name) throws NoSuchFieldException {
        Field field = CrossPortalDigging.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
