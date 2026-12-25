package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.CrossPortalUsePolicy;
import com.aeroportal.portal.PortalLink;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 隔门右键：把"透过门看到的对侧方块"变成一次真正的交互 / 放置请求。
 *
 * <h2>为什么必须在客户端拦截，而不是等原版发包</h2>
 * <p>原版 {@code Minecraft#startUseItem} 只认 {@code hitResult}——那是同一维度里的拾取结果。
 * 玩家站在门前瞄准门洞时，原版拾取会穿过门面继续往后找，命中的是<b>本维度门后那堵墙</b>；
 * 若门后什么都没有则是 MISS。两种结果都不是玩家看到的东西（门里显示的是对侧世界的方块），
 * 于是"右键门内那块石头"要么去点了本维度的墙，要么变成空挥。
 * 服务端也不能自己发现这件事：它拿不到玩家的视线，只有客户端知道"视线先穿过哪扇门"。
 *
 * <h2>为什么这里只负责"决定 + 上报"，不负责"执行"</h2>
 * <p>真正的方块修改必须发生在目标方块所在的维度里，而那个维度不一定在当前客户端世界里
 * （甚至可能根本没加载）。因此客户端只做三件事：判定意图（交互还是放置）、
 * 决定用哪只手、把<b>命中点</b>一起发出去；几何是否可达、目标是否仍然有效，
 * 由服务端 {@code CrossPortalInteractionService} 用同一份 {@code CrossPortalRay} /
 * {@code CrossPortalReach} 数学独立复核。客户端算错最多"这次交互被拒绝"，
 * 不会变成"隔门刷方块"。
 *
 * <h2>为什么 {@code place} 由客户端算</h2>
 * <p>原版服务端的 {@code ServerPlayerGameMode#useItemOn} 一条路里同时藏着"使用方块"与
 * "贴面放置"两种结局，而两者校验的目标不同：交互看被点方块，放置看相邻空位
 * （门后可能是未加载区块，能不能放要单独判）。客户端此刻手上有对侧方块的 BlockState，
 * 是唯一能廉价判断"这是不是个能放东西的位置"的一方；把结论发过去，
 * 服务端就只需跑其中一条分支，不会出现"两端各判一次、结论不同"的静默分歧。
 *
 * <h2>为什么节流必须与目标无关</h2>
 * <p>旧实现把 {@code pos} 与 {@code place} 一起塞进"是否重复"的比较键，间隔只给 2 tick。
 * 这等于给「目标刚刚变化」发了一张绕过节流的通行证，而目标恰恰在放置成功后的那一两 tick
 * 最容易变化：远端方块视图刚被刷新（空气 → 刚放下的方块），或瞄准点在格与格之间微动，
 * 比较键立刻不同 → 判定"不是重复" → 又发一包，于是退化成每 tick 一包（20 包/秒）。
 * <p>后果是可复现的：短促点击（人手 80~160ms ≈ 2~4 tick）会连发两个放置包，
 * 第二个包到达时目标格已经实心，服务端 {@code BlockPlaceContext} 的 {@code replaceClicked}
 * 为 {@code false}，落点退到 {@code pos.relative(face)} —— <b>真的多放一块，还往前一格</b>。
 * <p>所以节流只看时间，不看目标：一个 tick 内只允许发一次（原版 {@code handleKeybinds}
 * 在按下的那一 tick 会从 {@code while (keyUse.consumeClick())} 与
 * {@code keyUse.isDown() && rightClickDelay == 0} 两条路径各调一次 {@code startUseItem}），
 * 且发包后无条件静默 {@code MIN_SEND_INTERVAL_TICKS}（4，与原版 {@code rightClickDelay} 同节奏）tick。
 * 目标是谁、是放置还是使用，一概不参与。
 *
 * <h2>为什么"本地对自己用"必须绕过这道闸</h2>
 * <p>食物/药水/弓/盾牌/望远镜这类物品的 {@code Item#use} 只改玩家自己，不读写世界，
 * 因此它们不需要跨维度执行，也不需要发包——但节流的静默期是 4 tick 且不看目标，
 * 若让它们排队过闸，"吃完一口马上再点"就会莫名失灵。所以这类物品在节流之前就分流到
 * {@link #startLocalUse}：既发不出跨门包，也不消耗 {@link #lastSendTick}。
 */
public final class CrossPortalInteraction {

    /**
     * 两次发包之间的无条件静默期（tick）。
     *
     * <p>为什么需要它：本类在 {@code startUseItem} 的 HEAD 处取消原版流程，
     * 而原版是靠方法体第一行的 {@code rightClickDelay = 4} 限制重复触发的——
     * 那行代码随方法体一起被取消掉，按住右键就变成每 tick 触发一次。
     * 这里用 tick 间隔把速率拉回来，既不必去 {@code @Shadow} 一个私有字段
     * （字段名一旦不符就是客户端启动崩溃），也能覆盖原版没有的"换目标"场景。
     *
     * <p>为什么取 4：让静默期与原版 {@code rightClickDelay} 完全重合。{@code Minecraft#tick}
     * 先递减 {@code rightClickDelay} 再走 {@code handleKeybinds}，所以置 4 之后原版到第 4 tick
     * 才重新放行 {@code startUseItem}，本闸也恰好在 {@code delta == 4} 时放行：静默期内
     * {@code keyUse.isDown() && rightClickDelay == 0} 那条路径压根到不了本方法，不会出现
     * "本闸还在静默、原版已经在问"的空档（那种空档表现为按住右键时有几 tick 什么都没发生）。
     *
     * <p>这个数<b>不看目标</b>：目标变化不是缩短静默期的理由，恰恰是必须继续静默的理由
     * （见类注释"为什么节流必须与目标无关"）。
     */
    private static final int MIN_SEND_INTERVAL_TICKS = 4;

    /** 距离比较容差：浮点误差不该让"恰好贴着门面"的方块在两条分支间抖动。 */
    private static final double DISTANCE_EPS = 1.0e-4;

    /**
     * 诊断开关：{@code -Daeroportal.crossPortalDebug=true}。
     *
     * <p>刻意与 {@code CrossPortalDiggingService} 用同一个属性名：一次隔门操作会同时留下
     * 服务端的 {@code place dropped} / {@code place deduped} 与客户端的"右键为什么被吞"，
     * 两个开关不同名就得分别开、分别看，排查时最容易漏掉其中一半。
     *
     * <p>常态关闭：这些结论在真实游玩里每按一次右键都会产生一条（空手乱点、瞄歪、
     * 远端区块还没下发），全打出来就是刷屏。
     */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    /**
     * {@code remote-miss} 诊断的限流间隔（tick）。
     *
     * <p>为什么不复用 {@link #MIN_SEND_INTERVAL_TICKS}：{@code remote-miss} 不是"一次点击的结论"，
     * 而是一<b>整段时间</b>的状态（远端区块还没下发、门后正好是天空），玩家这段时间会一直按右键。
     * 100 tick ≈ 5 秒一条，足够看出"是不是一直没数据"，又不会把日志刷满。
     */
    private static final long DEBUG_LOG_INTERVAL_TICKS = 100L;

    /**
     * 上一次真正发出交互包的游戏刻（{@code mc.level.getGameTime()}）。
     *
     * <p>刻意只记这一个数：一旦把坐标/朝向/放置语义也记下来做比较键，就等于允许
     * "目标变化"绕过节流。{@link Long#MIN_VALUE} 表示本进程还没发过包。
     */
    private static long lastSendTick = Long.MIN_VALUE;

    /**
     * 上一次 {@code remote-miss} 诊断落盘的游戏刻；语义只有"限流"，不参与任何判定。
     *
     * <p>{@link Long#MIN_VALUE} 表示本进程还没打过：首次必然放行，且相减会溢出成负数，
     * 与 {@link #throttled(long)} 一样由"delta 为负则放行"兜住换世界后的 tick 回退。
     */
    private static long lastDebugTick = Long.MIN_VALUE;

    private CrossPortalInteraction() {
    }

    /**
     * 尝试接管一次右键。
     *
     * @return {@code true} 表示"已经处理过"，调用方必须取消原版 {@code startUseItem}；
     *         {@code false} 表示交还给原版
     */
    public static boolean onUseItem(Minecraft mc) {
        if (mc == null || mc.player == null || mc.gameMode == null || mc.level == null) {
            return false;
        }
        // 跨门挖掘进行中：**吞掉**这次右键，而不是交还原版。
        //
        // <p>交还原版是错的：原版 {@code startUseItem} 用的是 {@code minecraft.hitResult}，
        // 而零厚度门面不参与原版拾取——它指向的是<b>本维度门后</b>那堵墙/箱子/按钮。
        // 于是「按住左键隔门挖的时候点一下右键」会在本维度开箱、放块或按按钮，
        // 正是本类注释要消灭的「看的是对侧、动的是本维」。
        // 代价是挖掘期间右键无反应，这对一次挖掘来说是合理取舍。
        //
        // <p>另外它还顺带挡住「START 与 INTERACT 同 tick 发出」：原版 handleKeybinds 在同
        // 一 tick 里先 startAttack 再 startUseItem，隔门放下的方块会被同一 tick 开始的挖掘
        // 在 FINISH 时挖掉，对着箱子则是「边开边裂」。
        if (CrossPortalDigging.isActive()) {
            return true;
        }
        // 原版 startUseItem 自己的两道前置闸门：正在使用物品（吃/喝/拉弓）、正在挖掘时它什么都不做。
        // 这里必须跟着一起退让，否则"边吃边右键"会额外冒出一串交互包。
        if (mc.player.isUsingItem() || mc.gameMode.isDestroying()) {
            return false;
        }
        // PacketDistributor.sendToServer 在无连接时会抛异常：加载期/断线后的余帧不该炸客户端。
        if (mc.getConnection() == null) {
            return false;
        }
        // 节流必须排在重算拾取之前：按下那一 tick 本方法会被调用两次（原版 handleKeybinds
        // 的两条路径各调一次 startUseItem），而 CrossPortalPick.tick 要跑一次源门射线 +
        // 一次远端 clip，排在后面就等于"被节流掉的点击也白算一遍"——按住右键时那是一帧几十次。
        long now = mc.level.getGameTime();
        // 手与 stack 必须提到节流之前：下面那道"本地对自己用"的分流要**绕过节流**
        // （理由见 startLocalUse 的注释），而它得先知道手里是什么。取手 + 取 stack 只是
        // 两次数组下标，与一次源门射线 + 一次远端 clip 相比可忽略，不会让被节流掉的点击变贵。
        InteractionHand hand = CrossPortalUsePolicy.firstHand(
                !mc.player.getMainHandItem().isEmpty(), !mc.player.getOffhandItem().isEmpty());
        ItemStack stack = mc.player.getItemInHand(hand);
        // 本地对自己用（吃/喝/拉弓/举盾/望远镜）在**节流之前**就分流走，理由见 startLocalUse。
        //
        // <p>前置条件刻意只读上一 tick 的缓存（与 looksLikeCrossPortalClick 同源，不重算射线）：
        // 玩家没在瞄门里时这条必须不成立，否则"拿着食物右键拉杆/按钮/箱子"会变成就地吃东西——
        // 原版那时会先跑 useItemOn 把方块交互消费掉，我们提前分流就等于抢走了方块交互。
        if (looksLikeCrossPortalClick(mc) && localUseEligible(stack,
                CrossPortalPick.current().map(CrossPortalPick.Target::remoteState).orElse(null))) {
            return startLocalUse(mc, hand, stack);
        }
        if (throttled(now)) {
            // 被节流时不能无条件交还原版：原版 handleKeybinds 里 while (keyUse.consumeClick())
            // startUseItem(); 那条路径根本不看 rightClickDelay，一次 80~160ms 的连点照样会走进
            // startUseItem，而它手上的 hitResult 指向本维度门后那堵墙——交还原版只是把"多放一块"
            // 从对侧搬到了本侧。但也不能无条件吞掉：玩家没在瞄门里时右键必须照常可用。
            // 判据只读上一 tick 的缓存（MinecraftAttackMixin 在 Minecraft#tick 的 RETURN 处
            // 每 tick 重算一次），不重算射线——被节流掉的那一次不该白跑一遍远端 clip。
            return looksLikeCrossPortalClick(mc);
        }
        // 让拾取结果跟上"此刻"的视线。CrossPortalPick 是在 tick 末尾重算的，而一次右键
        // 可能发生在随后的鼠标微调之后；这里重算一次还有第二个好处：下面那句"原版拾取是否更近"
        // 用的是每帧都在更新的 mc.hitResult，两边若取自不同时刻，遮挡判定会在边界上来回翻。
        // 重算失败时 tick 内部已经把缓存置空，于是这次右键干净地交还原版。
        CrossPortalPick.tick(mc);
        Optional<CrossPortalPick.Target> picked = CrossPortalPick.current();
        if (picked == null || picked.isEmpty()) {
            // 射线确实穿过了门、只是远端链路没走通（对侧天空/区块未下发/超距）时，
            // 必须**吞掉**这次右键而不是交还原版：原版拿到的是本维度门后那堵墙的 hitResult，
            // 交出去就会在玩家看不见的地方真放一块。
            return aimingThroughPortal(mc);
        }
        CrossPortalPick.Target target = picked.get();
        if (target == null || target.remotePos() == null || target.remoteFace() == null
                || target.remoteState() == null || target.remoteHitLocation() == null) {
            return aimingThroughPortal(mc);
        }
        // 门前面就有实体/方块挡着时，原版拾取更近——那说明玩家瞄的不是门里的东西，交还原版。
        if (vanillaPickIsCloser(mc, target)) {
            return false;
        }
        // 手与 stack 已在节流之前定好（见上）：payload 里的 offhand 与 place 因此始终描述
        // 同一只手的同一件物品，否则服务端会"用副手物品 + 主手的放置意图"去做事。
        //
        // <p>判据本体（{@code isAir() || canBeReplaced()}，且**绝不能**改成 {@code !canOcclude()}）
        // 已移到 {@link CrossPortalUsePolicy#isPlacement}，与服务端共用同一份结论。
        boolean place = CrossPortalUsePolicy.isPlacement(stack, target.remoteState());
        // 兜底分流：上一 tick 的缓存还空着（玩家刚把准星转进门内就按下）时，上面那道快速分流
        // 没能命中。这里的 place 已是本 tick 的新鲜结论，本地对自己用的物品绝不该变成一个交互包：
        // 服务端 useItemOn 对它只会返回 PASS，而我们在 HEAD 取消了整个 startUseItem，
        // 原版那条 useItem 兜底也不存在——这一下点击就这么白丢了。
        if (!place && localUseEligible(stack, target.remoteState())) {
            return startLocalUse(mc, hand, stack);
        }
        BlockPos pos = target.remotePos();
        Vec3 hit = target.remoteHitLocation();
        float hitX = relativeHit(hit.x, pos.getX());
        float hitY = relativeHit(hit.y, pos.getY());
        float hitZ = relativeHit(hit.z, pos.getZ());
        // A remote click must not fall through to the block behind the local portal.
        if (!mc.getConnection().hasChannel(CrossPortalInteractPayload.TYPE)) return true;
        remember(now);
        AeroPortalsNetwork.sendCrossPortalInteract(new CrossPortalInteractPayload(
                target.portalId(), target.fromSideA(), pos, target.remoteFace(),
                hitX, hitY, hitZ, hand == InteractionHand.OFF_HAND, place));
        // 挥手是纯客户端表现：服务端那边由它自己的 useItemOn 决定要不要再广播，
        // 这里不挥手就会出现"右键门里的方块完全没反馈"的观感缺陷。
        mc.player.swing(hand);
        // 放置音只在**同维度**门对时本地补（理由见 playPlaceSound 的注释）；交互音由服务端转发。
        //
        // 跨维度时绝不能补：服务端 {@code BlockItem#place} 的 playSound 会在目标维度抛
        // {@code PlayLevelSoundEvent.AtPosition}，由 {@code CrossPortalSoundForwarder} 映射回
        // 源侧定向发给我们——位置/增益/音高全等，同相叠加会听成「闷响」或「突然大一截」。
        if (place && (target.remoteDimension() == null || mc.level == null
                || target.remoteDimension().equals(mc.level.dimension()))) {
            playPlaceSound(mc, stack, target);
        } else if (!place) {
            // 非放置的交互（空手右键、非方块物品）**刻意什么都不播**：
            // 拉杆/按钮/箱子/门的音效必须由目标维度那一侧发出（服务端转发，另一个子代理负责），
            // 客户端若在这里乱补一声，实机上就是"两个声音叠在一起"或"音色对不上"。
            // 这里只留一条 debug：实机"右键门内没反应"时，先要能区分"根本没发包"与"发了但服务端拒了"。
            debug("cross-portal use (no place) remote={} state={} stack={}",
                    pos, target.remoteState(), stack.getItem());
        }
        return true;
    }

    /**
     * 手里这件东西是否属于"对自己用、完全不碰世界"的一类。
     *
     * <p>白名单本体在 {@link CrossPortalUsePolicy#startsLocalUse}（与原版双手段循环、
     * 服务端分支共用同一份表）。这里另加两道<b>不依赖白名单实现细节</b>的防御：
     * <ul>
     *   <li>空栈一律不算：空手右键是"使用方块"，必须交还原版，不能被当成一次本地使用；</li>
     *   <li>{@link BlockItem} 一律不算：这就是上游 {@code !place} 条件在"本 tick 还没有拾取结果"
     *       那个位置上的等价物——{@code isPlacement} 对非 {@code BlockItem} 恒 {@code false}。
     *       少了这一行，白名单哪天被扩进一个方块物品，放置就会被整条吞掉。</li>
     * </ul>
     */
    private static boolean localUseEligible(ItemStack stack, BlockState remoteState) {
        if (stack == null || stack.isEmpty() || stack.getItem() instanceof BlockItem) {
            return false;
        }
        // 远端是方块实体（箱子/熔炉/漏斗/告示牌…）时**不能**本地分流：
        // 它的右键必然触发方块交互，提前吃掉就等于「瞄着门内箱子拿食物 → 吃了食物、箱子打不开」。
        return CrossPortalUsePolicy.allowsLocalUseFallback(remoteState)
                && CrossPortalUsePolicy.startsLocalUse(stack);
    }

    /**
     * 把这次右键交还给原版的"对自己用"：直接调 {@code gameMode.useItem}，而不是 {@code return false}。
     *
     * <h2>为什么这类物品可以本地执行</h2>
     * <p>吃/喝/拉弓/举盾/望远镜的 {@code Item#use} 只改玩家自己（消耗物品、置使用状态、
     * 给副手盾牌打使用标记），既不读也不写世界，客户端先跑一遍不会在本维度留下任何痕迹，
     * 也就不会出现本类注释里那种"看的是对侧、动的是本维"。真正的物品消耗由服务端在
     * {@code ServerboundUseItemPacket} 里再做一次并广播，客户端这一遍只是原版的预测。
     *
     * <h2>为什么不 {@code return false} 把整次右键交还原版 {@code startUseItem}</h2>
     * <p>交还回去，原版会先跑 {@code useItemOn(mc.hitResult)}——而 {@code hitResult} 是
     * <b>本维度</b>的拾取结果（零厚度门面不参与原版拾取，它指向门后那堵墙）。于是"隔着门举盾"
     * 会先去按本维度门后的按钮、开本维度的箱子，正是本类要消灭的错位。
     * 直接调 {@code useItem} 跳过 {@code useItemOn}，语义与"对着空气使用该物品"完全一致。
     *
     * <h2>为什么必须在节流之前</h2>
     * <p>节流的静默期是 {@link #MIN_SEND_INTERVAL_TICKS} tick 且<b>不看目标</b>。吃东西、
     * 连续投掷、拉弓前的点按都是"一次使用刚结束就马上再点"，若排队过闸就会出现
     * "连点没反应、第 4 tick 才生效"。本地使用既不发跨门包也不碰世界，没有节流要防的
     * 重复发包问题，所以整段绕过节流；也正因如此这里<b>不调用 {@link #remember(long)}</b>——
     * 那会把隔门交互的发包静默期一并消耗掉，等于"吃一口食物让隔门右键失效 4 tick"。
     *
     * <h2>为什么不再额外发包</h2>
     * <p>{@code MultiPlayerGameMode#useItem} 自己就 {@code startPrediction} 发
     * {@code ServerboundUseItemPacket} 并在客户端预测执行 {@code ItemStack#use}
     * （{@code MultiPlayerGameMode.java:365-402}）。我们再发一次
     * {@code CrossPortalInteractPayload} 就是把同一个动作做两遍。
     *
     * @return 恒 {@code true}：调用方（{@code MinecraftUseItemMixin}）必须取消原版
     *         {@code startUseItem}，并照原版把 {@code rightClickDelay} 补回 4
     */
    private static boolean startLocalUse(Minecraft mc, InteractionHand hand, ItemStack stack) {
        debug("cross-portal local-use item={} hand={}", stack.getItem(), hand);
        mc.gameMode.useItem(mc.player, hand);
        return true;
    }

    /**
     * 原版拾取命中的东西是否比"透过门看到的目标"更近。
     *
     * <p>为什么需要这一条：{@code CrossPortalPick} 判断的是"视线是否先穿过门面"，
     * 而原版拾取是另一套独立结果（它不看门）。当门前面横着一堵墙或一只生物时，
     * 两条链路会同时给出"有目标"，此时玩家的真实意图是眼前那个东西——
     * 用眼睛到命中点的欧氏距离做一次比较，就能把这种情况干净地交还原版。
     *
     * <p>缺失/非有限的距离一律视为"不比门近"（放行穿门分支）：
     * 坏数据不该让玩家在门前彻底失去交互能力，而服务端仍会复核可达性。
     */
    /**
     * 本 tick 的视线是否**确实穿过了一扇门**（与远端链路是否走通无关）。
     *
     * <p>这是「要不要吞掉这次右键」的唯一判据：只要射线穿过了门，原版的 hitResult 就一定是
     * 本维度门后那堵墙（零厚度门面不参与原版拾取），把右键交还给它等于在玩家看不见的地方放方块。
     * 反过来，{@code no-portal-hit} / {@code occluded-by-block} 这类「根本没瞄门」的原因必须放行，
     * 否则玩家在门旁边的普通右键会全部失效。
     *
     * <h2>为什么 {@code remote-miss} 必须吞掉，却又必须留一条日志</h2>
     * <p>{@code remote-miss} 是"视线确实穿过了门、但远端那条射线什么都没打到"——两种成因在客户端
     * <b>长得一模一样</b>：门后真的是天空（打空，正确），或者对侧区块还没下发、
     * {@code RemoteBlockView} 只能返回空气（数据未就绪，玩家的感受是"门里的方块明明就在那，右键却毫无反应"）。
     * <p>放行原版是绝对错误的：此刻 {@code mc.hitResult} 指向本维度门后那堵墙，交出去就会在玩家
     * 看不见的地方真放一块。而彻底静默又会让实机排查无从下手——所以这里吞掉，但按
     * {@link #DEBUG_LOG_INTERVAL_TICKS} 限流打一条带 {@code RemoteChunkStorage.size(exit)} 的 debug：
     * 缓存数是 0 就说明是数据没到（等 {@code PortalChunkWarmer} 的票据生效），不是逻辑错。
     *
     * <h2>为什么"真打空"也不能交还原版</h2>
     * <p>{@code remote-air}（射线打到了方块但状态是空气）、{@code remote-hit-without-face}、
     * {@code unmappable-*}（映射失败）都说明玩家<b>确实瞄着门内</b>，只是那一格没法交互。
     * 这类情况交还原版同样会误伤本维度门后的方块，所以一并吞掉；代价只是"这一次右键没反应"，
     * 而玩家看到的目标本来也不是本维度的东西。
     */
    private static boolean aimingThroughPortal(Minecraft mc) {
        String reason = CrossPortalPick.lastReason();
        if (reason == null) {
            return false;
        }
        return switch (reason) {
            // 这些原因的共同点是"视线压根没进到门里"：没世界/触及非法/没打中门/命中退化/
            // 门前方有实心方块遮挡/本 tick 还没算过/缓存被作废。此时原版拾取就是玩家的真实意图。
            case "no-world", "bad-reach", "no-portal-hit", "degenerate-hit",
                    "occluded-by-block", "not-ticked", "invalidated", "reset" -> false;
            // 唯一需要留痕的分支：吞掉 + 限流 debug（见上方"为什么 remote-miss 必须吞掉"）。
            case "remote-miss" -> {
                logRemoteMiss(mc);
                yield true;
            }
            // 其余全部吞掉：out-of-reach / remote-air / remote-hit-without-face / unmappable-* /
            // missing-remote-dimension / unresolvable-geometry / missing-geometry /
            // no-remaining-reach / exception:*。
            // 它们都意味着"门内那条链路走不通"，而不是"玩家没在瞄门"。
            default -> true;
        };
    }

    /**
     * 在<b>源世界</b>的镜像位置补一次放置音。
     *
     * <h2>为什么必须客户端自己补</h2>
     * <p>原版放置音走 {@code BlockItem#place} → {@code Level#playSound} → {@code ServerLevel#playSeededSound}
     * → {@code PlayerList#broadcast}，而那条广播<b>按维度过滤且排除传入的 player</b>——
     * 声音在目标维度播放，源维度里的玩家永远收不到。原版单人流程里玩家能听到，靠的是
     * {@code MultiPlayerGameMode#performUseItemOn} 在客户端把 {@code place} 真跑一遍的预测；
     * 我们在 HEAD 取消了那次预测（它会把方块预测到本维度的墙上），预测音也就一起没了。
     * 结果是"隔门放置成功但完全没声音"。
     *
     * <h2>为什么用物品的方块，而不是 {@code target.remoteState()}</h2>
     * <p>{@code place == true} 的前提就是那一格是空气/可替换（见 {@link CrossPortalUsePolicy#isPlacement}），
     * 所以 {@code remoteState} 的 {@code SoundType} 必然是 {@code SoundType.EMPTY}——
     * 用它播出来是<b>彻底的静音</b>，看起来像"补了但没用"。真正决定音色的是手里那块方块。
     *
     * <h2>为什么参数照抄 {@code BlockItem:85-93}</h2>
     * <p>音量 {@code (volume + 1) / 2}、音高 {@code pitch * 0.8} 是原版的固定配方；自己另编一套
     * 会让石头、木头、羊毛的音色关系整体偏移，听起来"像 mod 的声音"而不是原版。
     * {@code distanceDelay = false}：镜像点就在玩家眼前几格，走原版的"远处延迟"分支只会让
     * 按下与听到错开一帧以上。
     *
     * <h2>为什么吞异常</h2>
     * <p>这是一条纯表现链路：任何异常（音效注册表未就绪、方块被别的模组换成 null 音效）
     * 都不该让一次已经发出去的交互在客户端炸掉。
     */
    private static void playPlaceSound(Minecraft mc, ItemStack stack, CrossPortalPick.Target target) {
        try {
            Level level = mc.level;
            if (level == null || !(stack.getItem() instanceof BlockItem blockItem)) {
                return;
            }
            Block placed = blockItem.getBlock();
            SoundType st = placed.defaultBlockState().getSoundType();
            Vec3 at = Vec3.atCenterOf(target.highlightPos());
            level.playLocalSound(at.x, at.y, at.z, st.getPlaceSound(), SoundSource.BLOCKS,
                    (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.8F, false);
        } catch (RuntimeException broken) {
            debug("place sound failed: {}", broken.toString());
        }
    }

    /**
     * {@code remote-miss} 的限流诊断：一条里同时给出"哪个维度"和"那个维度缓存了几个区块"。
     *
     * <p>为什么要带维度：{@code RemoteChunkStorage.size()} 的全量数字会把别的门缓存的区块也算进来，
     * "别的门有数据"会把"这扇门的出口没数据"掩盖掉，读日志的人就会去查错方向。
     *
     * <p>为什么出口维度要重新算一次：{@link CrossPortalPick} 失败时只暴露一个原因字符串，
     * 不暴露它这一 tick 命中的是哪条门记录（那需要改 {@code CrossPortalPick} 的公开面，
     * 不在本次改动范围内）。这里只在"确实要打日志"时补一次 {@code CrossPortalRay.nearest}——
     * 它只做门面求交、不碰远端区块，代价可忽略，且被 {@link #DEBUG_LOG_INTERVAL_TICKS} 限流到
     * 最多 5 秒一次；拿不到就退化成全量数字，绝不让诊断本身抛异常。
     */
    private static void logRemoteMiss(Minecraft mc) {
        if (!DEBUG) {
            return;
        }
        long tick = mc.level == null ? 0L : mc.level.getGameTime();
        if (!shouldLog(tick)) {
            return;
        }
        ResourceKey<Level> exit = aimExitDimension(mc);
        if (exit != null) {
            debug("cross-portal remote-miss swallowed: exit={} remoteChunks={}",
                    exit.location(), RemoteChunkStorage.size(exit));
        } else {
            debug("cross-portal remote-miss swallowed: exit=unknown remoteChunks={}",
                    RemoteChunkStorage.size());
        }
    }

    /**
     * 本 tick 视线穿过的那扇门，其出口维度（诊断用；拿不到就返回 {@code null}）。
     *
     * <p>与 {@link CrossPortalPick} 用同一套输入（同一个 {@code clampLimit}、同一份门列表、
     * 同一个 {@code frameProvider}）：两边算出的门若不一致，日志里的维度就会指向错误的出口，
     * 比没有日志更误导。
     */
    private static ResourceKey<Level> aimExitDimension(Minecraft mc) {
        try {
            Level level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) {
                return null;
            }
            double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
            if (!(reach > 0.0) || !Double.isFinite(reach)) {
                return null;
            }
            Vec3 eye = player.getEyePosition(1.0F);
            Vec3 look = player.getLookAngle();
            Optional<CrossPortalRay.Hit> hit = CrossPortalRay.nearest(
                    ClientPortalCache.links(), PortalRenderHook.frameProvider(), level.dimension(),
                    new Vector3d(eye.x, eye.y, eye.z), new Vector3d(look.x, look.y, look.z), reach);
            if (hit.isEmpty()) {
                return null;
            }
            PortalLink link = hit.get().link();
            if (link == null) {
                return null;
            }
            return hit.get().fromSideA() ? link.dimB() : link.dimA();
        } catch (RuntimeException broken) {
            return null;
        }
    }

    /**
     * 诊断日志的唯一出口：只有 {@link #DEBUG} 打开时才真正写 info。
     *
     * <p>与 {@code CrossPortalDiggingService#debug} 同一套做法：用系统属性而不是 {@code LOGGER.debug}，
     * 因为日志级别归玩家的日志配置管，排查时常常被别的模组一起淹没；
     * 参数是 {@code Object...} 而非预拼字符串——开关关着时不做任何字符串拼接。
     */
    private static void debug(String format, Object... args) {
        if (DEBUG) {
            AeroPortals.LOGGER.info(format, args);
        }
    }

    /**
     * 限流闸：距上次落盘不足 {@link #DEBUG_LOG_INTERVAL_TICKS} tick 就闭嘴。
     *
     * <p>{@code delta < 0} 单独放行，理由与 {@link #throttled(long)} 完全一致：换世界/换维度后
     * {@code gameTime} 从头计时，上一个世界留下的较大 tick 不该让新世界的第一条诊断被永久吞掉。
     * {@link Long#MIN_VALUE} 表示还没打过，首次必然放行。
     */
    private static boolean shouldLog(long tick) {
        if (lastDebugTick != Long.MIN_VALUE) {
            long delta = tick - lastDebugTick;
            if (delta >= 0L && delta < DEBUG_LOG_INTERVAL_TICKS) {
                return false;
            }
        }
        lastDebugTick = tick;
        return true;
    }

    private static boolean vanillaPickIsCloser(Minecraft mc, CrossPortalPick.Target target) {
        HitResult pick = mc.hitResult;
        if (pick == null || pick.getType() == HitResult.Type.MISS) {
            return false;
        }
        // 实体一律让位：穿门链路只做方块 clip，根本看不到实体（它用 ClipContext.Block.OUTLINE）。
        // 玩家准星压在门口的生物身上时，原版意图是打它，不是挖它背后的方块。
        if (pick.getType() == HitResult.Type.ENTITY) {
            return true;
        }
        double entry = target.entryDistance();
        Vec3 location = pick.getLocation();
        if (!Double.isFinite(entry) || location == null) {
            return false;
        }
        double vanilla = mc.player.getEyePosition().distanceTo(location);
        if (!Double.isFinite(vanilla) || vanilla >= entry - DISTANCE_EPS) {
            return false;
        }
        // 只让位给**遮挡性**方块：与 CrossPortalPick#compute 的判据保持一致。
        // 门前方一格地毯/铁轨/告示牌的 outline 比门面更近，但它们挡不住视线——
        // 两边判据不一致时会出现「准星有框、右键却漏给原版」，然后在本侧地毯上放了一块。
        BlockState near = mc.level.getBlockState(((BlockHitResult) pick).getBlockPos());
        return near.canOcclude();
    }

    /**
     * 命中点在方块内的相对坐标，夹到 {@code [0,1]}。
     *
     * <p>NaN 会先被 {@code !(local > 0.0)} 拦下（NaN 的比较恒为 false），
     * 因为它能一路穿过 {@code Math.max/Math.min} 流进服务端的
     * {@code BlockPos.containing}，抛出的异常极难定位。
     */
    private static float relativeHit(double coordinate, int origin) {
        double local = coordinate - origin;
        if (!(local > 0.0)) {
            return 0.0F;
        }
        return local >= 1.0 ? 1.0F : (float) local;
    }

    /**
     * 现在是否该被节流挡下。两层闸职责不同，都<b>只看时间</b>。
     *
     * <ol>
     *   <li><b>本 tick 只允许一次</b>：原版 {@code handleKeybinds} 在按下的那一 tick 会从
     *       {@code while (keyUse.consumeClick())} 与 {@code keyUse.isDown() && rightClickDelay == 0}
     *       两条路径各调一次 {@code startUseItem}；原版靠刚置的 4 挡掉第二条，而那个赋值随
     *       {@code ci.cancel()} 一起没了，只能在这里补：同刻相等即已发过。</li>
     *   <li><b>无条件静默期</b>：{@link #MIN_SEND_INTERVAL_TICKS} tick 内一律不发，
     *       与目标无关。这一层才是压住"放置成功后远端视图刷新 → 每 tick 一包"的关键。</li>
     * </ol>
     *
     * <p>{@code delta < 0} 单独放行：换世界/换维度后 {@code gameTime} 从头计时，
     * 若不判符号，上一个世界留下的较大 tick 会让新世界的第一次交互被误判成"刚发过"而静默丢失。
     * 首次发包前 {@code lastSendTick == Long.MIN_VALUE}，相减会溢出成负数，也由这条兜住。
     */
    private static boolean throttled(long tick) {
        if (lastSendTick == Long.MIN_VALUE) {
            return false;
        }
        // 第一层：本 tick 已经发过（按下那一 tick 的第二条路径）。
        if (tick == lastSendTick) {
            return true;
        }
        long delta = tick - lastSendTick;
        if (delta < 0L) {
            return false;
        }
        // 第二层：静默期。目标变了也不缩短。
        return delta < MIN_SEND_INTERVAL_TICKS;
    }

    /**
     * 被节流挡下的这次点击，是否<b>本来会是</b>一次隔门点击（决定"吃掉输入"还是"交还原版"）。
     *
     * <p>为什么需要这个判断：节流的两个分支返回值不同。吞掉（{@code true}）能保证原版不碰
     * 门后那堵墙，但玩家若根本没在瞄门里，吞掉就是"右键偶尔没反应"；交还原版（{@code false}）
     * 保住了普通交互，却会让连点顺着原版 {@code consumeClick} 路径真的作用在本维度。
     * 两种代价都不可接受，所以按"这次点击像不像隔门点击"来分。
     *
     * <p>判据刻意<b>只读缓存</b>：{@link CrossPortalPick#current()} 由
     * {@code MinecraftAttackMixin} 在每 tick 的 {@code Minecraft#tick} 末尾重算，陈旧度不超过 1 tick，
     * 对"是不是在瞄门里"这种二值判断完全够用。这里绝不再调 {@link CrossPortalPick#tick}——
     * 那样等于让被节流掉的点击又白跑一次射线 + 远端 clip，正是这次重构要去掉的开销。
     *
     * <p>缓存里的目标还要再过一次 {@link #vanillaPickIsCloser}：门前面横着一堵墙/一只生物时，
     * 原版拾取更近，那次点击本来就该归原版，不能被节流顺手吞掉。
     */
    private static boolean looksLikeCrossPortalClick(Minecraft mc) {
        CrossPortalPick.Target cached = CrossPortalPick.current().orElse(null);
        return cached != null && !vanillaPickIsCloser(mc, cached);
    }

    /** 记录本次发包的游戏刻；语义就是"从现在起静默 {@link #MIN_SEND_INTERVAL_TICKS} tick"。 */
    private static void remember(long tick) {
        lastSendTick = tick;
    }
}
