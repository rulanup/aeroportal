package com.aeroportal.client;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.CrossPortalInteractPayload;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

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
     * 上一次真正发出交互包的游戏刻（{@code mc.level.getGameTime()}）。
     *
     * <p>刻意只记这一个数：一旦把坐标/朝向/放置语义也记下来做比较键，就等于允许
     * "目标变化"绕过节流。{@link Long#MIN_VALUE} 表示本进程还没发过包。
     */
    private static long lastSendTick = Long.MIN_VALUE;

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
            return aimingThroughPortal();
        }
        CrossPortalPick.Target target = picked.get();
        if (target == null || target.remotePos() == null || target.remoteFace() == null
                || target.remoteState() == null || target.remoteHitLocation() == null) {
            return aimingThroughPortal();
        }
        // 门前面就有实体/方块挡着时，原版拾取更近——那说明玩家瞄的不是门里的东西，交还原版。
        if (vanillaPickIsCloser(mc, target)) {
            return false;
        }
        // 手必须先定，再据此取 stack：payload 里的 offhand 与 place 必须描述同一只手的同一件物品，
        // 否则服务端会"用副手物品 + 主手的放置意图"去做事。
        InteractionHand hand = chooseHand(mc);
        ItemStack stack = mc.player.getItemInHand(hand);
        boolean place = isPlacement(stack, target.remoteState());
        BlockPos pos = target.remotePos();
        Vec3 hit = target.remoteHitLocation();
        float hitX = relativeHit(hit.x, pos.getX());
        float hitY = relativeHit(hit.y, pos.getY());
        float hitZ = relativeHit(hit.z, pos.getZ());
        remember(now);
        AeroPortalsNetwork.sendCrossPortalInteract(new CrossPortalInteractPayload(
                target.portalId(), target.fromSideA(), pos, target.remoteFace(),
                hitX, hitY, hitZ, hand == InteractionHand.OFF_HAND, place));
        // 挥手是纯客户端表现：服务端那边由它自己的 useItemOn 决定要不要再广播，
        // 这里不挥手就会出现"右键门里的方块完全没反馈"的观感缺陷。
        mc.player.swing(hand);
        return true;
    }

    /**
     * 选一只"原版会先试"的手。
     *
     * <p>与原版 {@code startUseItem} 的遍历顺序对齐：主手非空就先用主手；
     * 主手空、副手也空时仍报主手（空手右键＝使用方块，原版同样先试主手）；
     * 只有"主手空 + 副手非空"才落到副手（盾牌、副手食物这类玩法）。
     */
    private static InteractionHand chooseHand(Minecraft mc) {
        boolean mainHas = !mc.player.getMainHandItem().isEmpty();
        boolean offHas = !mc.player.getOffhandItem().isEmpty();
        return mainHas || !offHas ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
    }

    /**
     * 这次右键的语义是"放置"还是"使用方块"。
     *
     * <p>判据只看两件事：手里是不是方块物品、对侧那一格能不能被替换。
     * 刻意<b>不</b>构造 {@code BlockPlaceContext} 来问"能不能放在这"：
     * 那个构造器会顺着视线枚举相邻位置并可能触碰世界状态，在一帧里被调用几十次
     * （按住右键）纯属浪费；而"空位 / 不可遮挡"这两个条件已经覆盖了
     * 放置的全部合法入口——真正能不能放，服务端还会自己再判一次。
     */
    private static boolean isPlacement(ItemStack stack, BlockState state) {
        if (stack == null || !(stack.getItem() instanceof BlockItem)) {
            return false;
        }
        // 判据只有「这一格能不能被我这一块替换掉」，写成 `isAir() || canBeReplaced()`。
        //
        // <p><b>不能用 `!canOcclude()`。</b>那会把一大批「不遮挡但可交互」的方块判成放置目标：
        // 拉杆/按钮/告示牌（noCollission）、门/活板门/漏斗/酿造台/炼药锅（noOcclusion）——
        // 它们 canOcclude() 都是 false。判成 place=true 后服务端整段跳过 useItemOn/useWithoutItem
        // 直接走放置，于是「手拿方块隔门右键拉杆/按钮/漏斗」表现为目标完全没反应、旁边反而多一块。
        //
        // <p>「贴着玻璃板/铁栏杆的面放一块」不靠这条：那时 place=false 走交互，
        // useItemOn 与 useWithoutItem 都返回 PASS，第 4 步的 useOn 会把它放到相邻格，与原版一致。
        return state.isAir() || state.canBeReplaced();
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
     */
    private static boolean aimingThroughPortal() {
        String reason = CrossPortalPick.lastReason();
        if (reason == null) {
            return false;
        }
        return switch (reason) {
            case "no-world", "bad-reach", "no-portal-hit", "degenerate-hit",
                    "occluded-by-block", "not-ticked", "invalidated", "reset" -> false;
            default -> true;
        };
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
