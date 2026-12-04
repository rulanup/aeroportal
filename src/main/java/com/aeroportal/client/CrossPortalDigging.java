package com.aeroportal.client;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.DigPhase;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 客户端「隔着门按住左键挖对侧方块」的状态机。
 *
 * <h2>为什么必须由客户端自己记账、并且要能<b>吞掉</b>原版挖掘</h2>
 * <p>原版 {@code Minecraft#startAttack}/{@code #continueAttack} 只会对
 * {@code minecraft.hitResult} 指向的<b>本地</b>方块动手：目标方块在门的另一侧维度里，
 * 原版 {@code MultiPlayerGameMode#continueDestroyBlock} 拿到的是"本地同一坐标"的方块——
 * 那通常是门后的空气或门框，于是玩家看到的是"门后墙上被挖出进度裂纹、方块却永远不碎"，
 * 更糟的是原版还会对着本地空气反复发 {@code START_DESTROY_BLOCK}。
 * 因此这里在 {@code HEAD} 接管：一旦准星穿门命中了对侧方块，就由本状态机发自己的挖掘包，
 * 并把原版那一次调用整个取消。
 *
 * <h2>为什么进度只在客户端"估算"、破坏仍由服务端落地</h2>
 * <p>客户端的 {@link BlockState#getDestroyProgress} 用的是<b>本地</b>方块与本地玩家状态，
 * 对侧方块的硬度未必相同（例如主世界挖的是下界的黑曜石），所以 {@link #breakTicks} 只是
 * <b>节奏</b>：它决定何时发 {@link DigPhase#PROGRESS} 心跳、何时发 {@link DigPhase#FINISH}。
 * 真正的方块破坏、耐久扣减与掉落全部由服务端的
 * {@code CrossPortalDiggingService} 独立判定——客户端算错只表现为"早一点/晚一点收尾"，
 * 不会变成"隔门凭空拆方块"。
 *
 * <h2>为什么状态机全静态</h2>
 * <p>一个客户端进程只有一个本地玩家，挖掘会话天然是单例；用静态字段可以避免
 * {@code Minecraft} 对象生命周期带来的持有问题（重开世界时 {@code Minecraft} 实例不变，
 * 但它内部的 {@code level}/{@code player} 会整体换掉——那时必须靠 {@link #reset()} 清账）。
 *
 * <h2>线程</h2>
 * <p>所有入口都由 {@code MinecraftAttackMixin} 在主线程的 {@code Minecraft#tick}/
 * {@code startAttack}/{@code continueAttack} 内调用，不跨线程；发包本身是线程安全的。
 */
public final class CrossPortalDigging {

    /** 进度心跳间隔（tick）：每 2 tick 一次，与原版 {@code continueDestroyBlock} 的节奏对齐。 */
    private static final int PROGRESS_INTERVAL_TICKS = 2;

    /**
     * 单次挖掘的最长估算时长（tick）。
     *
     * <p>200 tick = 10 秒，比原版任何可破坏方块都长（黑曜石徒手约 250 tick 但那种情况
     * 玩家本来就该放弃）。它同时是"挖不动"（基岩、硬度 -1）的兜底：没有它，
     * {@code getDestroyProgress} 返回 0 会让 {@code 1/0} 变成无穷大 tick，会话永远不结束。
     */
    private static final int MAX_BREAK_TICKS = 200;

    /** {@code 1/progress} 的进度下限，避免 progress 极小时 {@code ceil} 溢出 int。 */
    private static final float MIN_PROGRESS = 1.0e-4F;

    private static boolean active;
    private static UUID portalId;
    private static boolean fromSideA;
    private static BlockPos pos;
    private static Direction face;

    /**
     * 挖掘包序号，全局单调递增。
     *
     * <p>服务端按它丢弃乱序/重发的旧包（见 {@link CrossPortalDigPayload} 的类注释）。
     * 这里刻意<b>每发一个包就自增</b>而不是"每次会话自增一次"：同一次会话里的
     * {@code PROGRESS} 心跳若共用同一个序号，服务端那种"严格递增才接受"的判据
     * 会把后续心跳全部当成旧包丢掉，表现为进度永远停在 0。
     */
    private static int sequence;

    /** 会话起始的游戏刻（{@code mc.level.getGameTime()}），不是系统时间：暂停时它不走。 */
    private static long startTick;

    /** 估算的整段挖掘时长（tick），见类注释。 */
    private static int breakTicks;

    private static long lastProgressTick;

    /**
     * 刚 {@code FINISH} 的目标。
     *
     * <p>为什么需要它：{@code FINISH} 之后会话被清空，但玩家往往还按着左键、准星也还对着
     * 同一个方块（服务端还没来得及把方块换成空气并下发更新）。若不加抑制，
     * {@link #tick} 的"按住左键自动重开"分支会每 tick 重开一次会话，
     * 一口气刷出成百上千个 {@code START}。抑制条件很窄：<b>同一个门 + 同一个坐标</b>，
     * 松手或换目标立刻解除。
     */
    private static UUID finishedPortalId;
    private static BlockPos finishedPos;
    /** 抑制同时要记住是哪一侧、哪一面：双向门对的两条记录可以映射到同一格。 */
    private static boolean finishedSideA;
    private static net.minecraft.core.Direction finishedFace;

    private CrossPortalDigging() {
    }

    /**
     * 接管 {@code Minecraft#startAttack()}：准星穿门命中对侧方块时登记一次新会话。
     *
     * @return {@code true} 表示已接管，调用方必须把原版返回值改成 {@code true} 并跳过原版逻辑
     */
    public static boolean onStartAttack(Minecraft mc) {
        if (!canSend(mc)) {
            return false;
        }
        CrossPortalPick.Target target = currentTarget();
        if (target == null) {
            return false;
        }
        if (active && sameTarget(target)) {
            // 同一次按键可能被原版重复消费（按住左键的自动连点）：沿用既有会话，
            // 不能重开——重开会把 startTick 归零，进度永远走不到 FINISH。
            return true;
        }
        if (active) {
            // 换门/换面：先把旧会话按"中断"结束，否则服务端会留着一条永远收不到 FINISH 的进度表项，
            // 表现为"再挖同坐标的方块，进度条从一半开始"。
            abort();
        }
        begin(mc, target);
        return true;
    }

    /**
     * 接管 {@code Minecraft#continueAttack(boolean)}。
     *
     * @return {@code true} 表示本次调用应被取消（会话进行中），否则放行给原版
     */
    public static boolean onContinueAttack(Minecraft mc) {
        return active;
    }

    /**
     * 每客户端 tick 推进状态机（由 {@code Minecraft#tick()} 尾部注入调用）。
     *
     * <p>四件事：中断清理、完成判定、进度心跳、以及"按住左键走进门口"的自动重开。
     * 全部判定都以 {@link CrossPortalPick#current()} 的<b>实时</b>结果为准——
     * 准星移开、门被拆掉、玩家过门换维度，都表现为"目标变了/没了"，统一走 {@code ABORT}。
     */
    public static void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        boolean down = attackDown(mc);
        if (active) {
            if (!down) {
                // 松手：原版也会在这一刻停挖，这里同步告诉服务端丢弃进度
                abort();
                return;
            }
            if (mc.player == null || mc.level == null) {
                // 断线/换世界：会话已经没有意义，但也不要发 ABORT（连接可能已断）
                clear();
                return;
            }
            if (mc.screen != null) {
                // 打开了背包/聊天框：原版 setScreen 会 releaseAll 松开按键，但那是"可能"，
                // 这里显式收尾，避免会话在 UI 后面继续累计进度、回头突然掉一块方块
                abort();
                return;
            }
            CrossPortalPick.Target target = currentTarget();
            if (target == null || !sameTarget(target)) {
                // 准星移开或门消失：中断清理，绝不让服务端在无人瞄准时继续累计破坏
                abort();
                return;
            }
            long now = mc.level.getGameTime();
            if (now - startTick >= breakTicks) {
                send(DigPhase.FINISH);
                rememberFinished();
                clear();
                return;
            }
            if (now - lastProgressTick >= PROGRESS_INTERVAL_TICKS) {
                lastProgressTick = now;
                send(DigPhase.PROGRESS);
            }
            return;
        }
        if (!down) {
            // 松手后解除 FINISH 抑制：下一次按键是全新的挖掘意图
            clearFinished();
            return;
        }
        if (mc.screen != null) {
            // 打开背包/聊天框时左键是 UI 操作，不该顺手挖门后的方块
            return;
        }
        CrossPortalPick.Target target = currentTarget();
        if (target == null) {
            clearFinished();
            return;
        }
        if (isFinishedTarget(target)) {
            // 刚挖完的同一个方块，等服务端把方块更新下来；否则会每 tick 重开一次会话
            return;
        }
        // 覆盖「先按住左键、再走进门洞」：那一刻没有 startAttack 按键沿，只有这里的补登记
        onStartAttack(mc);
    }

    /** 世界切换/断线时整体清账（{@code ClientPlayerNetworkEvent.LoggingOut} 等入口调用）。 */
    public static void reset() {
        if (active) {
            send(DigPhase.ABORT);
        }
        clear();
        clearFinished();
    }

    /**
     * 当前会话的估算进度，0..10（10 = 已到 FINISH 判定线）。
     *
     * <p>只为调试与自动化断言提供读数：真正的破坏由服务端判定，
     * 这里刻意不暴露 0..1 的浮点，避免调用方把它当成"真实进度"去驱动 UI。
     */
    /**
     * 当前是否有进行中的跨门挖掘会话。
     *
     * <p>给右键拦截用：原版 {@code handleKeybinds} 在同一 tick 里先 {@code startAttack} 再
     * {@code startUseItem}，所以「按住左键再点右键」会让 START 与 INTERACT 同 tick 发出。
     * 后果很具体：隔门放下的方块会被同一 tick 开始的挖掘在 FINISH 时挖掉，
     * 对着箱子则是「边开边裂」。挖掘进行中就让右键退回原版。
     */
    public static boolean isActive() {
        return active;
    }

    public static int progressPercent() {
        if (!active || breakTicks <= 0) {
            return 0;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return 0;
        }
        long elapsed = mc.level.getGameTime() - startTick;
        if (elapsed <= 0L) {
            return 0;
        }
        // 先乘 10 再整除：整数运算不会像浮点那样在 0.999 时给出 9.999999 的四舍五入噪声
        long tenths = elapsed * 10L / breakTicks;
        return (int) Math.min(10L, Math.max(0L, tenths));
    }

    // ------------------------------------------------------------------
    // 会话生命周期
    // ------------------------------------------------------------------

    private static void begin(Minecraft mc, CrossPortalPick.Target target) {
        portalId = target.portalId();
        fromSideA = target.fromSideA();
        pos = target.remotePos().immutable();
        face = target.remoteFace();
        active = true;
        startTick = mc.level.getGameTime();
        lastProgressTick = startTick;
        breakTicks = estimateBreakTicks(mc, target);
        clearFinished();
        send(DigPhase.START);
        swing(mc);
    }

    /** 发 {@code ABORT} 后清账；顺序不能反——清了字段就再也拼不出这个包。 */
    private static void abort() {
        send(DigPhase.ABORT);
        clear();
    }

    private static void clear() {
        active = false;
        portalId = null;
        pos = null;
        face = null;
        fromSideA = false;
        startTick = 0L;
        lastProgressTick = 0L;
        breakTicks = 0;
    }

    private static void rememberFinished() {
        finishedPortalId = portalId;
        finishedPos = pos;
        finishedSideA = fromSideA;
        finishedFace = face;
    }

    private static void clearFinished() {
        finishedPortalId = null;
        finishedPos = null;
        finishedSideA = false;
        finishedFace = null;
    }

    private static boolean isFinishedTarget(CrossPortalPick.Target target) {
        // 必须与 sameTarget 用同一套身份：少比 fromSideA/face 时，
        // 「门 A 看过去」与「门 B 看回来」若映射到同一格，会互相把对方当成「刚挖完」，
        // 表现为松手前那一侧再也挖不动。
        return finishedPos != null
                && finishedPos.equals(target.remotePos())
                && finishedPortalId != null
                && finishedPortalId.equals(target.portalId())
                && finishedSideA == target.fromSideA()
                && finishedFace == target.remoteFace();
    }

    private static boolean sameTarget(CrossPortalPick.Target target) {
        return portalId != null
                && pos != null
                && portalId.equals(target.portalId())
                && fromSideA == target.fromSideA()
                && pos.equals(target.remotePos())
                && face == target.remoteFace();
    }

    // ------------------------------------------------------------------
    // 发包与估算
    // ------------------------------------------------------------------

    /**
     * 发一个阶段包。
     *
     * <p>吞掉 {@link RuntimeException}：发包走的是 NeoForge 的 {@code PacketDistributor}，
     * 在"刚断线但客户端 tick 还没停"的窗口里会抛。挖掘会话是纯客户端预测，
     * 丢一个包最多让服务端提前超时丢弃进度，绝不能让异常从 {@code Minecraft#tick} 冒出去——
     * 那会直接把客户端 tick 打成崩溃。
     */
    private static void send(DigPhase phase) {
        if (portalId == null || pos == null || face == null) {
            return;
        }
        try {
            AeroPortalsNetwork.sendCrossPortalDig(
                    new CrossPortalDigPayload(portalId, fromSideA, pos, face, phase, ++sequence));
        } catch (RuntimeException ignored) {
            // 见方法注释：网络异常在挖掘链路里只该降级，不该崩溃
        }
    }

    private static void swing(Minecraft mc) {
        if (mc.player == null) {
            return;
        }
        try {
            // 原版 startAttack 被我们取消了，手臂动画要自己补：否则"挖得到但手不动"，
            // 玩家会以为左键没生效。
            mc.player.swing(InteractionHand.MAIN_HAND);
        } catch (RuntimeException ignored) {
            // 动画失败不影响挖掘语义
        }
    }

    /**
     * 估算整段挖掘需要的 tick 数。
     *
     * <p>公式来自原版 {@code Player#getDestroySpeed} 与 {@code BlockState#getDestroyProgress}
     * 的关系：一次 {@code continueDestroyBlock} 累计 {@code getDestroyProgress} 的进度，
     * 累计到 1.0 即破坏，因此所需 tick ≈ {@code ceil(1/progress)}。
     *
     * <p>与"照抄原版进度"的差别：{@code progress >= 1.0} 视为 1 tick（瞬间可破坏），
     * {@code progress} 为 {@code NaN}/负数（坏方块实体、异常方块类）时退回
     * {@link #MAX_BREAK_TICKS}——若按公式直接算，{@code (int)Math.ceil(1/NaN)} 是 0，
     * 会被夹到 1，结果是"一按就 FINISH"，对一块石头而言明显是错的。
     */
    private static int estimateBreakTicks(Minecraft mc, CrossPortalPick.Target target) {
        if (mc.player == null || mc.level == null || target == null) {
            return MAX_BREAK_TICKS;
        }
        try {
            // 必须从**远端视图**取方块状态，不能用 mc.level。
            // 目标在对侧维度时，mc.level 在同一个 BlockPos 上几乎必然是空气：
            // 空气的 getDestroyProgress 是 +Infinity → 估算出 1 tick → 下一 tick 就发 FINISH，
            // 表现为「隔着门挖黑曜石，一按就碎」。同维度但出口区块未加载时同样命中这个坑。
            // 远端视图与准星拾取、选框渲染用的是同一份数据，三者对同一格的说法才一致。
            RemoteBlockView view = RemoteViewFactory.create(target.remoteDimension());
            BlockState state = view.getBlockState(target.remotePos());
            float progress = state.getDestroyProgress(mc.player, view, target.remotePos());
            if (Float.isNaN(progress) || progress < 0.0F) {
                return MAX_BREAK_TICKS;
            }
            if (progress >= 1.0F) {
                return 1;
            }
            return Mth.clamp((int) Math.ceil(1.0 / Math.max(MIN_PROGRESS, progress)), 1, MAX_BREAK_TICKS);
        } catch (RuntimeException broken) {
            // 远端方块可能还没同步下来（Impl-8 的 RemoteBlockUpdates 还在路上），
            // 或者方块类在本地没有注册。估算失败不该让左键完全失效，退回最长时长。
            return MAX_BREAK_TICKS;
        }
    }

    // ------------------------------------------------------------------
    // 输入与目标读取
    // ------------------------------------------------------------------

    private static boolean canSend(Minecraft mc) {
        return mc != null
                && mc.player != null
                && mc.level != null
                && mc.options != null
                && mc.getConnection() != null;
    }

    private static boolean attackDown(Minecraft mc) {
        return mc.options != null && mc.options.keyAttack.isDown();
    }

    /**
     * 读一次穿门目标。
     *
     * <p>就地吞掉异常：{@link CrossPortalPick#current()} 内部要解析两侧门的几何，
     * 子层级卸载/坏存档会抛 {@link RuntimeException}。它被 {@code Minecraft#tick} 每 tick 调用，
     * 一次未捕获异常就是客户端崩溃——而"门数据坏了"本身不该有这种代价。
     */
    private static CrossPortalPick.Target currentTarget() {
        try {
            return CrossPortalPick.current().orElse(null);
        } catch (RuntimeException broken) {
            return null;
        }
    }
}
