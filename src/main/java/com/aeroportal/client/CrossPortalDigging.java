package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.DigPhase;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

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
 * <h2>为什么 {@code FINISH} 要重发（{@link #finishing}）</h2>
 * <p>两端各用各的 {@code getDestroyProgress} 估时长，而 {@code Player#getDigSpeed} 在
 * {@code !onGround()} 时直接除以 5——两端 {@code onGround} 差一个 tick，估算就能差 5 倍。
 * 服务端 {@code finish()} 的时间闸是 {@code elapsed + 1 < session.breakTicks()} 时
 * <b>只丢包、保留会话</b>（等下一个包）。若客户端"发一次就收摊"，服务端永远等不到那第二个包：
 * 裂纹满格、方块不碎、玩家按住期间毫无反馈。所以达到估算线之后不立刻清账，
 * 而是进入"收尾中"，每 {@link #FINISH_RETRY_INTERVAL_TICKS} tick 重发一次
 * （{@link #send} 里序号自增，服务端 {@code accepts} 是 {@code >=}，重发一定被接受），
 * 直到远端那一格真的变空或超时。
 *
 * <h2>为什么敲击音与挥手必须自己补</h2>
 * <p>原版"按住左键"的视听反馈全在 {@code Minecraft#continueAttack} 那条链上：
 * 每 tick 挥手（{@code :1641}），每 4 tick 播一次 {@code SoundType#getHitSound()}
 * （{@code MultiPlayerGameMode#continueDestroyBlock:223-236}）。我们在 {@code HEAD} 把
 * {@code continueAttack} 整个取消，于是裂纹有了、声音和手臂动作却全没了——
 * 玩家的体感是"左键坏了"。两者都在客户端本地补：挥手直接 {@code player.swing}，
 * 敲击音走 {@code level.playLocalSound}（原版这条音效本来就只在客户端播，服务端不参与）。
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
     * 收尾阶段重发 {@code FINISH} 的间隔（tick）。
     *
     * <p>为什么要重发：服务端 {@code finish()} 的时间闸
     * （{@code elapsed + 1 < session.breakTicks()} → 只丢包、<b>保留会话</b>）比的是
     * <b>服务端自己</b>估出来的时长，而客户端发 {@code FINISH} 的时机比的是自己那份；
     * 两份估算天生会差（{@code getDigSpeed} 里的 {@code onGround} 除数就是 5 倍）。
     * 取 4 与 {@link #PROGRESS_INTERVAL_TICKS} 同量级：几十 tick 的估算差也能被覆盖，
     * 又不会在服务端已经明确拒绝（领地保护）时刷包。
     */
    private static final int FINISH_RETRY_INTERVAL_TICKS = 4;

    /**
     * 收尾阶段的最长等待余量（tick）：超过 {@code breakTicks + 它} 就放弃重发。
     *
     * <p>为什么必须有上限：服务端可能<b>永远</b>不会破坏这一格（{@code destroyBlock} 被保护
     * 模组拒了、方块被别的东西顶替、门在挖掘途中被拆）。没有兜底的话 {@link #finishing}
     * 会一直为真，玩家松手之前这一格就再也挖不动了。40 tick = 2 秒：比任何合理的
     * 网络/估算偏差都长，又短到玩家不会察觉"卡住了"。
     */
    private static final int FINISH_GIVEUP_GRACE_TICKS = 40;

    /**
     * 目标连续缺失/变化多少个 tick 才判定"真的换目标了"。
     *
     * <p>为什么不是 1：{@link CrossPortalPick} 的目标是<b>几何派生</b>的，
     * 准星贴着方块棱边时 {@code remote-miss} / {@code out-of-reach} 会单 tick 抖动。
     * 立刻 {@code abort()} 会让服务端丢掉会话（裂纹归零），下一 tick 补登记时
     * {@link #startTick} 又归零——抖几次就永远走不到 {@link #breakTicks}。
     * 2 tick 足以吃掉这类抖动，又不会让"真的把准星移开"多挖一格。
     */
    private static final int LOST_TOLERANCE_TICKS = 2;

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

    /**
     * 敲击音间隔（tick），必须与原版 {@code MultiPlayerGameMode#continueDestroyBlock} 一致。
     *
     * <p>原版在 {@code destroyTicks % 4 == 0} 时播一次 {@code SoundType#getHitSound()}，
     * 这是玩家判断"挖动没挖动"的唯一听觉反馈。我们取消了 {@code continueAttack}，
     * 这条链路整个消失——隔门挖掘于是变成"只有裂纹、没有声音"的静默挖掘。
     * 取同一个 4 而不是更密/更疏：间隔一变，手感立刻不像原版。
     */
    private static final int HIT_SOUND_INTERVAL_TICKS = 4;

    /**
     * 诊断开关：{@code -Daeroportal.crossPortalDebug=true}。
     *
     * <p>与 {@code CrossPortalDiggingService} 的开关同名同义：排查"隔门挖不动"时必须能同时看到
     * 客户端这边的会话生命周期（何时开、估了多长、为什么收摊）与服务端那边的各道闸，
     * 否则只能猜是哪一端的问题。常态关闭——这条链路的进出在真实游玩里极其频繁。
     */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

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
     * 收尾阶段重发 {@code FINISH} 同样依赖它——同一个序号重发会被 {@code accepts}
     * 的 {@code >=} 放过，但自增更省事，也让"哪一包先发"在日志里可读。
     */
    private static int sequence;

    /** 会话起始的游戏刻（{@code mc.level.getGameTime()}），不是系统时间：暂停时它不走。 */
    private static long startTick;

    /** 估算的整段挖掘时长（tick），见类注释。 */
    private static int breakTicks;

    private static long lastProgressTick;

    /**
     * 是否处于"已到估算线、正在等对方确认"的收尾阶段。
     *
     * <p>这个阶段里会话仍然 {@link #active}（原版挖掘继续被吞、右键继续让路），
     * 但不再发 {@code PROGRESS} 心跳，也不再因为准星抖动而 {@code ABORT}——
     * 方块可能<b>已经被服务端挖掉了</b>，此时补发 ABORT 只会把它那边刚建立的
     * "破坏已完成"的语义抹掉（并让裂纹收回 {@code -1}）。
     */
    private static boolean finishing;

    /** 最近一次发出 {@code FINISH} 的游戏刻，用于节流重发与超时兜底。 */
    private static long finishSentTick;
    /** 进入收尾态的那一 tick。<b>重发不刷新它</b>——它是放弃判据的唯一基准。 */
    private static long finishingStartedTick;

    /** 目标连续缺失/变化的 tick 数，见 {@link #LOST_TOLERANCE_TICKS}。 */
    private static int lostTicks;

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
    /** 抑制同时要记住是哪一侧：双向门对的两条记录可以映射到同一格。 */
    private static boolean finishedSideA;
    /**
     * 历史遗留：命中面<b>不再</b>参与"是不是刚挖完的那一格"的判定。
     *
     * <p>保留字段只是为了让 {@link #rememberFinished()} 依旧完整记录一次收尾的身份，
     * 便于将来诊断打印；任何比较都不该再读它，理由见 {@link #sameTarget}。
     */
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
        // 先把拾取结果更新到"此刻"：本方法由 handleKeybinds 在 Minecraft#tick 内部调用，
        // 而 CrossPortalPick.tick 挂在 Minecraft#tick 的 RETURN 上，按下那一 tick 读到的是
        // **上一 tick** 的缓存，往往还是空的（玩家刚转身/刚走到门前）。缓存为空就会在这里
        // 干净地交还原版，而原版对着门后的本地空气走 MISS 分支、置 missTime=10 ——
        // 表现为"隔门挖第一下没反应，得等半秒再按一次"。右键路径
        // CrossPortalInteraction#onUseItem 出于同样的理由也先重算一次。
        CrossPortalPick.tick(mc);
        CrossPortalPick.Target target = currentTarget();
        if (target == null) {
            return false;
        }
        // 眼前先有东西就交还原版。
        //
        // <p>{@link CrossPortalPick} 用的是 {@code ClipContext.Block.OUTLINE}，只会返回 BLOCK 或 MISS，
        // <b>永远看不到实体</b>。于是准星压在门口那只生物身上时，穿门射线照样穿过门洞命中对侧方块，
        // 我们就 cancel 掉原版 {@code startAttack} —— 原版 ENTITY 分支（{@code gameMode.attack}）不执行，
        // 表现是「挥手了、生物不掉血，门对面反而开始裂」。
        //
        // <p>判据用 {@code minecraft.hitResult} 与到门面的距离做比较：任何比门面更近的命中
        // （实体或方块）都说明玩家真实意图是眼前那个东西。这与右键路径
        // {@code CrossPortalInteraction#vanillaPickIsCloser} 是同一条让位规则。
        // **流体不是可挖目标。**
        //
        // `CrossPortalPick` 现在会在手持空桶时用 `ClipContext.Fluid.SOURCE_ONLY` 拾取液体源
        // （舀水需要它），而原版 `Minecraft#pick` 用的是 `NONE`——水永远不是左键目标。
        // 不加这道守卫的话，「手持空桶 + 隔着门瞄水源 + 左键」会登记一次挖掘会话：
        // `estimateBreakTicks` 会因 `LiquidBlock` 的硬度被夹到上限（永远挖不完），
        // 裂纹层还会尝试给水画破坏贴图。
        //
        // 判据必须是「这一格**本身是液体方块**」，不能写成 `getFluidState().isEmpty()`：
        // 含水台阶/楼梯（WATERLOGGED）与海带/海草/珊瑚的 `getFluidState()` 都返回水源，
        // 那样会把「隔门挖含水台阶」一并禁掉——而它们本来就是合法可挖的方块。
        if (target.remoteState().getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
            return false;
        }
        if (vanillaPickIsCloser(mc, target)) {
            return false;
        }
        if (active && sameTarget(target)) {
            // 同一次按键可能被原版重复消费（按住左键的自动连点）：沿用既有会话，
            // 不能重开——重开会把 startTick 归零，进度永远走不到 FINISH。
            // 收尾中同理：这里若重开，就会把"等服务端过闸"的那条会话换掉。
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
     * <p>六件事：中断清理、完成判定、收尾重发、进度心跳、每 tick 挥手与敲击音、
     * 以及"按住左键走进门口"的自动重开。
     * 判定以 {@link CrossPortalPick#current()} 的<b>实时</b>结果为准——准星移开、门被拆掉、
     * 玩家过门换维度，都表现为"目标变了/没了"；但只容忍单 tick 抖动
     * （见 {@link #LOST_TOLERANCE_TICKS}），连续两 tick 才算真换目标。
     */
    public static void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        boolean down = attackDown(mc);
        if (active) {
            if (!down) {
                // 松手：原版也会在这一刻停挖。
                if (finishing) {
                    // 收尾中松手**不发 ABORT**：服务端可能已经（或马上就要）把方块挖掉了，
                    // ABORT 会把它的会话与裂纹提前抹掉，等于白挖。只记下抑制目标。
                    finishQuietly();
                } else {
                    abort();
                }
                return;
            }
            if (mc.player == null || mc.level == null) {
                // 断线/换世界：会话已经没有意义，但也不要发 ABORT（连接可能已断）
                clear();
                return;
            }
            if (mc.screen != null) {
                // 打开了背包/聊天框：原版 setScreen 会 releaseAll 松开按键，但那是"可能"，
                // 这里显式收尾，避免会话在 UI 后面继续累计进度、回头突然掉一块方块。
                // 收尾中与松手同样处理（不发 ABORT），理由见上。
                if (finishing) {
                    finishQuietly();
                } else {
                    abort();
                }
                return;
            }
            CrossPortalPick.Target target = currentTarget();
            boolean matches = target != null && sameTarget(target);
            if (finishing) {
                tickFinishing(mc, matches);
                return;
            }
            if (!matches) {
                // 准星抖动容错：单 tick 的 remote-miss / out-of-reach 不该打碎服务端会话，
                // 连续两 tick 才认为玩家真的换了目标/走了。
                if (++lostTicks < LOST_TOLERANCE_TICKS) {
                    return;
                }
                lostTicks = 0;
                // 准星移开或门消失：中断清理，绝不让服务端在无人瞄准时继续累计破坏
                abort();
                return;
            }
            lostTicks = 0;
            long now = mc.level.getGameTime();
            // 每 tick 挥手 + 每 4 tick 敲击音：原版这两件事都长在
            // Minecraft#continueAttack:1641 / MultiPlayerGameMode#continueDestroyBlock:223-236 里，
            // 而我们整段取消了 continueAttack。只挥手不出声时，玩家听到的是一片死寂，
            // 会以为左键根本没生效（服务端那边的破坏其实在正常推进）。
            swing(mc);
            playHitSound(mc, target, now);
            if (now - startTick >= breakTicks) {
                // 到达估算线：**不清账**，转入收尾。清账会让服务端等不到它需要的第二个
                // FINISH（时间闸只保留会话、不发拒绝），方块于是永远不碎。
                finishing = true;
                finishSentTick = now;
                finishingStartedTick = now;
                send(DigPhase.FINISH);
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

    /**
     * 收尾阶段每 tick 的推进：重发 {@code FINISH}，并在方块消失或超时后收摊。
     *
     * <p>为什么这个阶段里不看"目标是否仍然完全相同"：方块被挖掉的那一刻，
     * 远端视图那一格变空，{@link CrossPortalPick} 会给出 {@code remote-air} 而不是"同一格"，
     * 这正是<b>收尾成功的信号</b>——所以目标为空是退出条件，不是中断条件。
     *
     * @param matches 本 tick 的准星是否仍然落在同一个目标上
     */
    private static void tickFinishing(Minecraft mc, boolean matches) {
        long now = mc.level.getGameTime();
        if (!matches) {
            // 单 tick 抖动同样容忍：服务端刚破坏完的那一 tick，远端更新与准星拾取
            // 未必同拍落地，一次瞬时的空目标不该让我们提前停止重发。
            if (++lostTicks < LOST_TOLERANCE_TICKS) {
                return;
            }
            // 方块真的没了（或玩家换了目标）：收尾完成，记下抑制目标防止下一 tick 重开。
            finishQuietly();
            return;
        }
        lostTicks = 0;
        // 放弃判据必须用**进入收尾态**的那一 tick，而不是最后一次重发的 tick：
        // finishSentTick 每 4 tick 就被刷新一次，拿它做基准的话 now-finishSentTick 永远只到 5，
        // 这个超时分支成了死代码——服务端始终不破坏时（被保护拒绝/方块被顶替），
        // 玩家会一直卡在收尾态：裂纹恒满、每 4 tick 一个 FINISH 包，只能靠松手退出。
        //
        // 窗口取 max(breakTicks*5, breakTicks+40)：两端唯一的系统性偏差是
        // Player#getDigSpeed 里那条 `!onGround() → /5`，服务端判悬空时估算会是客户端的 5 倍。
        // 只给 40 tick 的固定余量时，breakTicks>10 的方块会「客户端算 20、服务端要 100」，
        // 重发先耗尽、时间闸永远不过——这正是「有的方块隔门怎么都挖不碎」的一条成因。
        long giveUpAfter = Math.max((long) breakTicks * 5L, (long) breakTicks + FINISH_GIVEUP_GRACE_TICKS);
        if (now - finishingStartedTick > giveUpAfter) {
            // 服务端始终没破坏这一格（被保护模组拒绝/方块被顶替）：放弃重发。
            // 同样不发 ABORT——会话留着让服务端自己超时，比现在抹掉更不容易误伤。
            finishQuietly();
            return;
        }
        if (now - finishSentTick >= FINISH_RETRY_INTERVAL_TICKS) {
            finishSentTick = now;
            send(DigPhase.FINISH);
        }
    }

    /** 世界切换/断线时整体清账（{@code ClientPlayerNetworkEvent.LoggingOut} 等入口调用）。 */
    public static void reset() {
        if (active && !finishing) {
            // 收尾中不发 ABORT：见 {@link #finishing} 的注释，那一格可能已经碎了。
            send(DigPhase.ABORT);
        }
        clear();
        clearFinished();
    }

    /**
     * 当前是否有进行中的跨门挖掘会话。
     *
     * <p>给右键拦截用：原版 {@code handleKeybinds} 在同一 tick 里先 {@code startAttack} 再
     * {@code startUseItem}，所以「按住左键再点右键」会让 START 与 INTERACT 同 tick 发出。
     * 后果很具体：隔门放下的方块会被同一 tick 开始的挖掘在 FINISH 时挖掉，
     * 对着箱子则是「边开边裂」。挖掘进行中就让右键退回原版。
     *
     * <p>收尾阶段也算"进行中"（{@link #finishing} 时 {@link #active} 仍为真）：
     * 那时方块正在被拆，任何右键都不该插进来。
     */
    public static boolean isActive() {
        return active;
    }

    /**
     * 当前会话的估算进度，0..10（10 = 已到 FINISH 判定线）。
     *
     * <p>只为调试与自动化断言提供读数：真正的破坏由服务端判定，
     * 这里刻意不暴露 0..1 的浮点，避免调用方把它当成"真实进度"去驱动 UI。
     *
     * <p>收尾阶段直接返回 10：估算线已过，而 {@code breakTicks} 可能小到 1（创造模式），
     * 按 {@code elapsed * 10 / breakTicks} 算出来的值会一路上涨，让调用方每次都自己夹一次。
     */
    public static int progressPercent() {
        if (!active) {
            return 0;
        }
        Minecraft mc = Minecraft.getInstance();
        long elapsed = 0L;
        if (mc != null && mc.level != null) {
            elapsed = mc.level.getGameTime() - startTick;
        }
        return percent(elapsed, breakTicks, finishing);
    }

    /**
     * 进度读数的纯函数内核：把"已挖多久"折算成 0..10。
     *
     * <p>为什么单独抽出来：这段夹取逻辑（0 下界、10 上界、收尾态恒 10）是<b>唯一</b>
     * 值得断言的部分，但它原先藏在 {@link #progressPercent()} 里，而要拿到
     * {@code elapsed} 就必须有一个活的 {@code Minecraft} 实例——单测只能整段跳过。
     * 抽成"时间进、数字出"之后，0..10 的边界与夹取都能直接喂参数覆盖。
     *
     * <p>{@code finishing} 时恒返回 10 而不是继续按公式涨：估算线已过，而 {@code breakTicks}
     * 可能小到 1（创造模式），按公式算出来的值会突破 10，让每个调用方自己夹一次。
     *
     * @param elapsed    已持续的游戏刻；{@code <= 0} 视为"刚开始"
     * @param breakTicks 估算的整段时长；{@code <= 0} 说明没有有效会话
     * @param finishing  是否处于收尾态
     */
    static int percent(long elapsed, int breakTicks, boolean finishing) {
        if (breakTicks <= 0) {
            return 0;
        }
        if (finishing) {
            return 10;
        }
        if (elapsed <= 0L) {
            return 0;
        }
        // 先乘 10 再整除：整数运算不会像浮点那样在 0.999 时给出 9.999999 的四舍五入噪声
        long tenths = elapsed * 10L / breakTicks;
        return (int) Math.min(10L, Math.max(0L, tenths));
    }

    /**
     * 当前会话已持续的游戏刻，仅供诊断日志使用。
     *
     * <p>取 {@code Minecraft.getInstance()} 而不是要求调用方传 {@code mc}：
     * {@link #abort()} / {@link #finishQuietly()} 的所有调用点都在客户端主线程上，
     * 但签名里没有 {@code mc}，为了一行日志给整条链路加参数不值得。
     * 拿不到 {@code level} 时返回 0——日志里出现 {@code elapsed=0} 只表示"读数不可用"。
     */
    private static long elapsedTicks() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return 0L;
        }
        return mc.level.getGameTime() - startTick;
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
        finishing = false;
        finishSentTick = 0L;
        lostTicks = 0;
        // 创造模式没有"进度"这回事：原版 startDestroyBlock 直接 destroyBlock
        // （MultiPlayerGameMode:142-150），而 getDestroyProgress 里没有任何创造捷径
        // （Player#getDigSpeed 不看 isCreative），照生存公式算出来是 150 tick ——
        // 创造玩家本能是"点一下"，下一 tick 就松手，永远等不到 FINISH。
        // 置 1 之后 now - startTick >= 1 在下一 tick 成立，直接进收尾重发路径。
        breakTicks = mc.player != null && mc.player.hasInfiniteMaterials()
                ? 1
                : estimateBreakTicks(mc, target);
        clearFinished();
        send(DigPhase.START);
        swing(mc);
        debug("cross-portal dig start: pos={} face={} breakTicks={} creative={}",
                pos, face, breakTicks, mc.player != null && mc.player.hasInfiniteMaterials());
    }

    /** 发 {@code ABORT} 后清账；顺序不能反——清了字段就再也拼不出这个包。 */
    private static void abort() {
        // 日志放在 send/clear 之前：clear() 会把 pos 抹掉，之后就再也拼不出这行
        debug("cross-portal dig abort: pos={} elapsed={} breakTicks={} finishing={}",
                pos, elapsedTicks(), breakTicks, finishing);
        send(DigPhase.ABORT);
        clear();
    }

    /**
     * 收尾结束：记下"刚挖完"的抑制目标并清账，<b>不发 ABORT</b>。
     *
     * <p>顺序不能反：{@link #rememberFinished()} 要读 {@code portalId}/{@code pos} 等字段，
     * 而 {@link #clear()} 会把它们抹掉。不发 ABORT 的理由见 {@link #finishing} 的注释。
     */
    private static void finishQuietly() {
        // 同样必须在 rememberFinished/clear 之前打：clear() 之后 pos 与 startTick 都没了。
        // sinceFinishingStart 是区分「方块已碎（很快退出收尾）」与「等超时放弃（拖满余量）」
        // 的唯一读数——两者都走这个出口，光看 elapsed 分不出来。
        long sinceFinishingStart = finishingStartedTick == 0L ? -1L : elapsedTicks() - finishingStartedTick;
        debug("cross-portal dig finish: pos={} elapsed={} breakTicks={} finishing={} sinceFinishingStart={}",
                pos, elapsedTicks(), breakTicks, finishing, sinceFinishingStart);
        rememberFinished();
        finishing = false;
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
        finishing = false;
        finishSentTick = 0L;
        finishingStartedTick = 0L;
        lostTicks = 0;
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
        // 必须与 sameTarget 用同一套身份（门 id + 进入侧 + 坐标），否则「门 A 看过去」
        // 与「门 B 看回来」若映射到同一格，会互相把对方当成「刚挖完」，表现为松手前
        // 那一侧再也挖不动。命中面同样不参与：见 sameTarget 的注释。
        return finishedPos != null
                && finishedPos.equals(target.remotePos())
                && finishedPortalId != null
                && finishedPortalId.equals(target.portalId())
                && finishedSideA == target.fromSideA();
    }

    /**
     * 本 tick 的拾取结果是否仍是"同一次挖掘"。
     *
     * <p>身份 = {@code portalId + fromSideA + pos}，<b>不含命中面</b>。
     * 命中面是 {@code ClipContext} 打出来的几何量：准星贴着方块棱边时，
     * 视线在几个面之间来回翻只需要零点几像素的鼠标抖动，而玩家意图（"我要挖这一格"）
     * 一点没变。把面算进身份，代价是 {@code abort()} → 下一 tick 补登记 →
     * {@code startTick} 归零，抖几次就永远到不了估算线。
     *
     * <p>服务端那边也不按面做区分：{@code Session.accepts} 只比 {@code pos} 与序号。
     */
    private static boolean sameTarget(CrossPortalPick.Target target) {
        return portalId != null
                && pos != null
                && portalId.equals(target.portalId())
                && fromSideA == target.fromSideA()
                && pos.equals(target.remotePos());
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
            var connection = Minecraft.getInstance().getConnection();
            if (connection == null || !connection.hasChannel(CrossPortalDigPayload.TYPE)) return;
            AeroPortalsNetwork.sendCrossPortalDig(
                    new CrossPortalDigPayload(portalId, fromSideA, pos, face, phase, ++sequence));
        } catch (RuntimeException ignored) {
            // 见方法注释：网络异常在挖掘链路里只该降级，不该崩溃
        }
    }

    /**
     * 每 {@value #HIT_SOUND_INTERVAL_TICKS} tick 播一次目标方块的敲击音。
     *
     * <p>为什么必须<b>本地</b>播（{@code playLocalSound}）而不是发个包让服务端播：
     * 原版这条音效是纯客户端的——{@code MultiPlayerGameMode#continueDestroyBlock} 在客户端
     * 直接 {@code soundManager.play(...)}，服务端根本不参与。我们取消 {@code continueAttack}
     * 之后没有任何东西替它播，隔门挖掘就彻底静音了。
     *
     * <p>三个参数逐字照抄原版 :225-236：{@code (volume + 1) / 8} 与 {@code pitch * 0.5}。
     * 这两个缩放不是随手取的——挖掘音比放置音/破坏音轻一半、低一个八度，改掉任何一个，
     * "挖"和"放"在听感上就分不出来了。
     *
     * <p>位置取<b>门面上离玩家最近的点</b>，不用 {@code highlightPos}：那是映射到门后的
     * 出口坐标（离玩家 {@code exitDistance} 格），声音会明显地飘到门外去，
     * 而玩家耳朵里"我在敲眼前这扇门"才是对的。
     *
     * <p>取 {@code getSoundType()} 的<b>无参</b>重载：NeoForge 把它标了 {@code @Deprecated}
     * （推荐带位置的 {@code getSoundType(LevelReader, BlockPos, Entity)}），但那一版要一个
     * {@code LevelReader}——我们手上只有远端视图 {@link RemoteBlockView}（{@code BlockAndTintGetter}），
     * 拿本地 {@code mc.level} 去问又会问到门后的空气（那是另一个方块）。
     * 而带位置版对没有覆写它的方块就是返回无参版的值，两者等价，故此处按等价取用。
     */
    private static void playHitSound(Minecraft mc, CrossPortalPick.Target target, long now) {
        if (mc == null || mc.level == null || mc.player == null || target == null
                || target.srcGeometry() == null) {
            return;
        }
        if ((now - startTick) % HIT_SOUND_INTERVAL_TICKS != 0L) {
            return;
        }
        try {
            SoundType soundType = target.remoteState().getSoundType();
            Vec3 eye = mc.player.getEyePosition();
            Vector3d at = ClientPortalEffects.closestPointOnFace(
                    target.srcGeometry(), new Vector3d(eye.x, eye.y, eye.z));
            mc.level.playLocalSound(at.x, at.y, at.z, soundType.getHitSound(), SoundSource.BLOCKS,
                    (soundType.getVolume() + 1.0F) / 8.0F, soundType.getPitch() * 0.5F, false);
        } catch (RuntimeException ignored) {
            // 与 swing 同一条纪律：音效链路上的异常（远端状态没同步、音效表缺项）只该降级，
            // 绝不能从 Minecraft#tick 冒出去变成崩溃。
        }
    }

    /**
     * 诊断日志的唯一出口：只有 {@link #DEBUG} 打开时才写。
     *
     * <p>用 {@code info} 而不是 {@code debug}：日志级别归玩家的日志配置管，排查时常被别的模组
     * 淹没；这个开关要的是"一开就只剩跨门挖掘这一条链路"。开关关着时不做字符串拼接。
     */
    private static void debug(String format, Object... args) {
        if (DEBUG) {
            AeroPortals.LOGGER.info(format, args);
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
     *
     * <p>创造模式不走进这里：见 {@link #begin} 里那段判断。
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
    /**
     * 原版拾取是否比门面更近（实体或方块都算）。
     *
     * <p>缺失/非有限距离一律视为「不比门近」并放行穿门分支：坏数据不该让玩家在门前彻底失去
     * 挖掘能力，而服务端仍会复核可达性。
     */
    private static boolean vanillaPickIsCloser(Minecraft mc, CrossPortalPick.Target target) {
        if (mc == null || mc.player == null || target == null) {
            return false;
        }
        HitResult pick = mc.hitResult;
        if (pick == null || pick.getType() == HitResult.Type.MISS) {
            return false;
        }
        double entry = target.entryDistance();
        Vec3 location = pick.getLocation();
        if (location == null || !Double.isFinite(entry)) {
            return false;
        }
        return mc.player.getEyePosition().distanceTo(location) < entry;
    }

    private static CrossPortalPick.Target currentTarget() {
        try {
            return CrossPortalPick.current().orElse(null);
        } catch (RuntimeException broken) {
            return null;
        }
    }
}
