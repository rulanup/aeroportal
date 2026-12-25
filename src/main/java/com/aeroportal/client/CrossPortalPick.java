package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.PortalViewSubscribePayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.CrossPortalUsePolicy;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/**
 * 客户端「穿门准星拾取」：把准星从源门这一侧延伸到门后的远端世界，并缓存命中的那一格。
 *
 * <h2>为什么要缓存，而不是谁用谁算</h2>
 * <p>同一份判定被三方同时消费：{@code MinecraftMixin}（决定这次右键/左键发给服务端还是原版）、
 * {@link CrossPortalHighlightRenderer}（画选框）、以及调试输出。渲染帧率与 tick 率不同，
 * 每帧重算一次射线还会让"这一帧的选框"与"这次点击的目标"不是同一格。因此：
 * 每客户端 tick 只算一次（{@link #tick(Minecraft)}），消费方只读（{@link #current()}）。
 *
 * <h2>与近处实心方块的遮挡关系</h2>
 * <p>门面是零厚度薄片，原版拾取完全看不见它，于是"门正前方 1 格立着一堵墙"时，
 * 跨门射线照样会穿过门打到门后的方块——玩家会发现自己隔着一堵墙在挖东西。
 * 这里额外跑一次原版 {@code player.pick}：若它命中的方块<b>比门面更近</b>，说明视线先撞上了实体方块，
 * 直接放弃跨门目标，把这一击交还给原版。
 *
 * <h2>为什么「空桶」要单独换流体模式</h2>
 * <p>远端 clip 的流体模式取自手里那件物品（见 {@link #isEmptyBucket(ItemStack)}）：空桶按原版
 * {@code BucketItem#use} 的做法换成 {@code ClipContext.Fluid.SOURCE_ONLY}，其余物品一律 {@code NONE}。
 * 这不是可选项——{@code ClipContext.Fluid.NONE} 的谓词恒为 {@code false}，
 * {@code ClipContext#getFluidShape} 因此永远返回 {@code Shapes.empty()}，射线会直接穿过水面打到水底。
 * 表现为「隔着门舀水完全没反应」，而且看起来像服务端拒了，实际是客户端压根没把水面算作目标。
 *
 * <h2>为什么两侧几何都要按观察者归一化</h2>
 * <p>{@link PortalGeometry#normal()} 是 {@code axisW × axisH}，符号完全取决于建门时 {@code axisW}
 * 取的是门框的哪一条边——同一扇门换一条建门路径（{@code ObsidianFrameScanner} 与
 * {@code PortalFrameBlock#deriveDoor}）就可能整体反过来。渲染侧因此每帧都归一化一次：
 * {@code PortalRenderHook} 在 {@code signedDistance(camera) < 0} 时把<b>两侧</b>几何一起
 * {@code flipped()}。本类必须与它用<b>同一套约定</b>：{@link Target} 里的几何会被选框、裂纹、
 * 命中音三条链路消费，其中几条要读 {@code normal()}/{@code signedDistance()}（
 * {@code CrossPortalBreakOverlay} 判"镜像点在门的哪一侧"、{@code CrossPortalDigging} 求门面
 * 最近点）。位置映射本身不受翻转影响（见下段），但"进入侧"的语义必须与屏幕上那幅画一致，
 * 否则同一扇门在不同消费者眼里会朝相反方向。
 *
 * <p>翻转本身是安全的：{@link PortalGeometry#flipped()} 把 {@code origin} 平移到门框另一端、
 * 并把 {@code axisW} 取反，于是同一个物理点的新局部坐标是 {@code (width - u, v, -d)}；
 * 而 {@link PortalTransform#mapPosition} 的映射恰好就是 {@code (u, v, d) -> (width - u, v, -d)}，
 * 两次取反相消，所以 {@code mapPosition} 与 {@code rotationBetween} 对<b>整对</b>翻转前后给出
 * 同一个结果（两侧等宽时严格相等；不等宽的门对 {@code PortalLinkBuilder} 本来就只警告，
 * 那种映射也不是双射）。这也是 {@link CrossPortalRay} 用原始几何算出的
 * {@code exitPoint()}/{@code exitDirection()} 仍然可以直接用的原因——不必重算。
 *
 * <p>但翻转<b>必须由同一个判据驱动、同时作用于两侧</b>。{@code dstGeometry.facing(eye)} 看起来
 * 对称，实际是拿<b>源世界</b>的眼位去问<b>另一个坐标系</b>里的门平面：那个符号与
 * {@code srcGeometry} 在哪一侧毫无关系，于是经常只翻一侧。只翻一侧时上面那对取反不再相消——
 * {@code u} 变成 {@code width - u} 却没有配对的 {@code d -> -d}，镜像点会横向翻到门洞的另一半，
 * 并且落到眼睛与门平面之间（画出来是浮在玩家眼前的框，而不是门洞里的框）。
 *
 * <h2>「远端没有方块」与「远端数据还没到」是两件事</h2>
 * <p>两种情况在调用方眼里长得一模一样：{@code clip} 没命中 → 没有目标 →
 * {@code CrossPortalInteraction} 把这次右键整条吞掉。但修法完全相反：前者是"那里真的没有方块"
 * （准星该空），后者只是出口区块还没下发到客户端，等一会儿、或者主动补要一次就会好。
 * 合用一个 {@code remote-miss} 时，日志里看到的永远是"没打中"，真正的原因（区块缺失）无从判断。
 * 所以这里额外查一次 {@link RemoteChunkStorage#get}：出口门所在区块根本没有 →
 * {@code remote-data-pending}。同维度门对不参与这个判定——它们的出口区块本来就该从真实
 * {@code Level} 读（见 {@link RemoteViewFactory} 的第一优先级），远端缓存里没有它是<b>正常</b>的。
 *
 * <h2>数据没到时主动补要</h2>
 * <p>服务端只在玩家靠近门口时按区块票据推数据（{@code PortalViewStreamer}/{@code PortalChunkWarmer}），
 * 票据到期或玩家还没走近时，出口区块可能一直不来，准星就一直空着。{@link #requestRemoteData()}
 * 是这条兜底：在 {@code remote-data-pending} 状态下向服务端要一次半径
 * {@value #REQUEST_RADIUS_CHUNKS} 区块的订阅。节流到 {@value #REQUEST_INTERVAL_TICKS} 次计数一次，
 * 因为服务端处理一次订阅要同步生成一整片区块，每 tick 发一次会把主线程打满。
 *
 * <h2>失败即清空</h2>
 * <p>候选门列表来自网络，几何解析可能抛（子层级姿态缺失、坏存档），远端方块视图也可能缺数据。
 * 这些都不是"部分可用"的情形：拿一半数据去画选框只会画在错的地方。全部 {@code return null}，
 * 并且异常一律就地吞掉——这条路径每 tick 都在跑，异常冒出去就是整局崩。
 */
public final class CrossPortalPick {

    /**
     * 一次穿门拾取的完整结果。
     *
     * @param portalId        命中的有向门记录 id（服务端要用它复核玩家确实站在这扇门的一端）
     * @param fromSideA       {@code true} 表示玩家在 {@code link.a()} 一侧
     * @param remoteDimension 目标方块所在维度（= 出口门所在维度）
     * @param remotePos       远端命中的方块坐标（<b>远端世界的坐标</b>，不是源世界的镜像坐标）
     * @param remoteFace      远端命中面（远端世界坐标系）
     * @param remoteHitLocation 远端射线与方块形状的交点（远端世界坐标）
     * @param remoteState     远端方块状态（持空桶时可能是水/岩浆这类<b>流体方块</b>，见 {@link #isEmptyBucket(ItemStack)}）
     * @param srcGeometry     玩家这一侧（进入侧）的门几何，<b>已按观察者归一化</b>：{@code normal()} 指向眼睛
     * @param dstGeometry     出口侧的门几何，与 {@code srcGeometry} 由同一个判据一起翻转（见类注释）
     * @param entryDistance   眼睛到源门面的距离（格）
     * @param exitDistance    出口门面到目标方块中心的距离（格）
     * @param totalDistance   {@code entryDistance + exitDistance}（格）
     * @param highlightPos    目标方块在<b>源世界</b>里的镜像坐标，供选框渲染使用
     * @param highlightFace   目标命中面经旋转后在<b>源世界</b>里的等价朝向
     */
    public record Target(UUID portalId, boolean fromSideA, ResourceKey<Level> remoteDimension,
                         BlockPos remotePos, Direction remoteFace, Vec3 remoteHitLocation, BlockState remoteState,
                         PortalGeometry srcGeometry, PortalGeometry dstGeometry,
                         double entryDistance, double exitDistance, double totalDistance,
                         BlockPos highlightPos, Direction highlightFace) {
    }

    /** 远端射线长度的退化阈值：短于它就没有"方向"，clip 只会返回起点那一格。 */
    private static final double MIN_RAY_LENGTH = 1.0e-6;

    /**
     * 出口门所在区块不在本地缓存里时用的失败原因（新增；其余 fail reason 名称全部保持不变）。
     *
     * <p>它同时是 {@link #requestRemoteData()} 的唯一触发条件：把"要不要补要数据"写成对原因字符串
     * 的判断，而不是再加一个布尔开关，是为了让调试行、日志与行为三者永远说同一句话。
     */
    private static final String REASON_REMOTE_DATA_PENDING = "remote-data-pending";

    /**
     * 按需订阅的半径（区块）。4 → 9×9 = 81 块，覆盖出口门周围的可见范围；
     * 再大就变成"准星扫过门口就把一片地形同步生成出来"，服务端主线程会明显卡顿。
     */
    private static final int REQUEST_RADIUS_CHUNKS = 4;

    /**
     * 两次按需订阅之间的最小间隔（{@link #tickCounter} 的计数差）。
     *
     * <p>用内部计数而不是 {@code level.getGameTime()}：{@link #tick(Minecraft)} 每帧可能被
     * {@code MinecraftMixin}、右键拦截、挖掘状态机各调一次，内部计数天然按"调用次数"走，
     * 不会因为世界时间停走（单机暂停/时间不推进）而永久卡住节流。
     */
    private static final int REQUEST_INTERVAL_TICKS = 20;

    /** 每 tick 重算的结果；渲染线程只读。 */
    private static volatile Target cached;

    /**
     * 最近一次 {@link #tick(Minecraft)} 未产出目标的原因（诊断用，稳定英文短标识）。
     *
     * <p>没有它时，"准星没反应"与"根本没进到计算"在日志里长得一样。
     */
    private static volatile String lastReason = "not-ticked";

    /** {@link #tick(Minecraft)} 的调用计数，只服务于 {@link #requestRemoteData()} 的节流。 */
    private static long tickCounter;

    /** 上一次发出按需订阅时的 {@link #tickCounter}；初值让首次请求无需等待。 */
    private static long lastRequestTick = -REQUEST_INTERVAL_TICKS;

    /**
     * 最近一次请求补要数据的门 id。
     *
     * <p>节流判据是 tick 差（见 {@link #REQUEST_INTERVAL_TICKS}），这个字段只用来让日志与调试行
     * 说清"在等哪扇门的数据"——换门<b>不</b>加快请求，否则准星扫过一排门就会连着刷包。
     */
    private static volatile UUID lastRequestPortalId;

    /** 最近一次以 {@link #REASON_REMOTE_DATA_PENDING} 失败的门 id；{@code null} 表示没有待补数据。 */
    private static volatile UUID pendingPortalId;

    private CrossPortalPick() {
    }

    /** 当前缓存的穿门目标；不在门前的绝大多数 tick 都是空。 */
    public static Optional<Target> current() {
        return Optional.ofNullable(cached);
    }

    /**
     * 每客户端 tick 重算一次。由 {@code MinecraftMixin} 在 {@code Minecraft#tick} 末尾调用。
     *
     * <p>刻意把整个计算包在 {@code try/catch (RuntimeException)} 里：这条路径每 tick 都跑，
     * 一次几何解析失败就让异常冒到 tick 里，代价是整局崩溃——而"这一次准星没拾到"完全可以接受。
     *
     * <p>重算之后顺手跑一次 {@link #requestRemoteData()}：这条兜底必须挂在每 tick 都会执行的位置上，
     * 否则"远端数据没来"这个状态可能一直等不到人来补要。该方法是幂等的（非
     * {@code remote-data-pending} 状态直接返回，且自带节流），外部再调一次也不会多发。
     */
    public static void tick(Minecraft mc) {
        tickCounter++;
        try {
            cached = compute(mc);
        } catch (RuntimeException broken) {
            cached = null;
            lastReason = "exception:" + broken.getClass().getSimpleName();
        }
        requestRemoteData();
    }

    /** 作废缓存（门被移除、维度切换、玩家重生等"上一帧的结论已经无意义"的时刻调用）。 */
    public static void invalidate() {
        cached = null;
        pendingPortalId = null;
        lastReason = "invalidated";
    }

    /** 与 {@link #invalidate()} 同义，额外清掉诊断原因；供客户端世界卸载/断线时整体重置。 */
    public static void reset() {
        cached = null;
        pendingPortalId = null;
        lastReason = "reset";
    }

    /** 最近一次未产出目标的原因，供 {@code /aeroportal debug} 与冒烟断言读取。 */
    public static String lastReason() {
        return lastReason;
    }

    /**
     * 远端数据没到时，向服务端补要一次出口门周围的区块（仅客户端）。
     *
     * <p>为什么需要它：出口区块的常规来源是服务端按门口票据的主动推送
     * （{@code PortalViewStreamer}），而票据只在玩家靠近门口时存在。票据空窗、玩家刚切维度、
     * 或者推送包在网络上丢了，客户端就会长期停在 {@code remote-data-pending}——表现是
     * "门内画面正常、准星却始终不出框、右键也全被吞掉"。这里主动要一次，把"等推送"变成
     * "按需拉取"。
     *
     * <p>三重前置条件，缺一不可：<b>确实处于 {@code remote-data-pending}</b>（否则每次 tick 都会
     * 朝服务端要 81 个区块）、<b>知道是哪扇门</b>（服务端按门 id 反查出口端点，猜不出来）、
     * <b>还没到下一次节流窗口</b>。连接为空时不发（登出中的一帧里发包会打空，甚至抛异常）。
     *
     * <p>服务端侧的处理在 {@code AeroPortalsNetwork#handleSubscribe}：它按门 id 反查出口端点、
     * 以<b>世界几何</b>取区块中心再逐个序列化下发，所以这里只需要给门 id 与半径。
     */
    public static void requestRemoteData() {
        UUID portalId = pendingPortalId;
        if (portalId == null || !REASON_REMOTE_DATA_PENDING.equals(lastReason)) {
            return;
        }
        if (tickCounter - lastRequestTick < REQUEST_INTERVAL_TICKS) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.getConnection() == null) {
            // 连接已断但 level 字段还没清：这时候发出去的包没有去处。
            return;
        }
        if (!minecraft.getConnection().hasChannel(PortalViewSubscribePayload.TYPE)) return;
        // 先记节流戳再发：发送失败也不该让下一个 tick 立刻重试。
        UUID previous = lastRequestPortalId;
        lastRequestTick = tickCounter;
        lastRequestPortalId = portalId;
        try {
            PacketDistributor.sendToServer(new PortalViewSubscribePayload(portalId, REQUEST_RADIUS_CHUNKS));
            AeroPortals.LOGGER.debug(
                    "cross-portal remote data pending for {} (previous {}); requested {} chunk radius",
                    portalId, previous, REQUEST_RADIUS_CHUNKS);
        } catch (RuntimeException broken) {
            // 网络层异常（通道未协商、连接正在关闭）只该降级成"这一次没要到"：
            // 这条路径在 tick 里跑，异常冒出去就是整局崩。
            AeroPortals.LOGGER.debug("cross-portal remote data request for {} failed: {}",
                    portalId, broken.toString());
        }
    }

    /**
     * 某维度已缓存的远端区块数，供调试行读取（{@code null} 视为 0）。
     *
     * <p>为什么要从本类转一手：调试行已经拿着 {@link Target#remoteDimension()}，
     * 让它自己去 {@link RemoteChunkStorage} 取数会把"哪一维度是远端"这条知识复制到第二个地方。
     */
    public static int remoteChunkCount(ResourceKey<Level> dimension) {
        return dimension == null ? 0 : RemoteChunkStorage.size(dimension);
    }

    private static Target compute(Minecraft mc) {
        LocalPlayer player = mc.player;
        Level level = mc.level;
        if (player == null || level == null) {
            return fail("no-world");
        }
        // 与服务端同一把尺子：那边用的是 CrossPortalReach.clampLimit(blockInteractionRange())。
        // 两边不夹同一个上界时，带触及修饰符（reach > 8）的玩家会在边界格上出现
        // 「客户端算出的出口射线更长、选中 A 格，服务端复核命中 B 格」→ 静默拒绝。
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        if (!(reach > 0.0) || !Double.isFinite(reach)) {
            return fail("bad-reach");
        }
        Vec3 eyeVec = player.getEyePosition(1.0F);
        Vec3 lookVec = player.getLookAngle();
        Vector3d eye = new Vector3d(eyeVec.x, eyeVec.y, eyeVec.z);
        Vector3d look = new Vector3d(lookVec.x, lookVec.y, lookVec.z);

        Optional<CrossPortalRay.Hit> maybeHit = CrossPortalRay.nearest(
                ClientPortalCache.links(), PortalRenderHook.frameProvider(), level.dimension(),
                eye, look, reach);
        if (maybeHit.isEmpty()) {
            return fail("no-portal-hit");
        }
        CrossPortalRay.Hit hit = maybeHit.get();
        if (hit.entryPoint() == null || hit.exitPoint() == null || hit.exitDirection() == null) {
            return fail("degenerate-hit");
        }

        // 近门遮挡：原版拾取看不见零厚度门面，所以"门前方先有实心方块"只能在这里补判。
        // 用眼到命中点的直线距离与 entryDistance 比大小——两者量的是同一段视线。
        HitResult vanilla = player.pick(reach, 1.0F, false);
        if (vanilla != null && vanilla.getType() == HitResult.Type.BLOCK
                && eyeVec.distanceTo(vanilla.getLocation()) < hit.entryDistance()) {
            // 只有**遮挡性**方块才算挡住门：地毯、雪层、藤蔓、告示牌、铁轨的 outline 比门面更近，
            // 但它们根本挡不住视线。不判 canOcclude 的话，门口铺一层地毯就会让整扇门失效，
            // 而玩家看到的画面里门内明明一切正常——这类「看得见却交互不了」最难排查。
            BlockState nearState = level.getBlockState(((BlockHitResult) vanilla).getBlockPos());
            if (nearState.canOcclude()) {
                return fail("occluded-by-block");
            }
        }

        PortalLink link = hit.link();
        boolean fromSideA = hit.fromSideA();
        ResourceKey<Level> remoteDimension = fromSideA ? link.dimB() : link.dimA();
        if (remoteDimension == null) {
            return fail("missing-remote-dimension");
        }

        PortalGeometry srcGeometry;
        PortalGeometry dstGeometry;
        try {
            PortalGeometry a = link.a().resolve(PortalRenderHook.frameProvider());
            PortalGeometry b = link.b().resolve(PortalRenderHook.frameProvider());
            srcGeometry = fromSideA ? a : b;
            dstGeometry = fromSideA ? b : a;
        } catch (RuntimeException broken) {
            return fail("unresolvable-geometry");
        }
        if (srcGeometry == null || dstGeometry == null) {
            return fail("missing-geometry");
        }

        // 门面朝向归一化（理由见类注释「为什么两侧几何都要按观察者归一化」）。
        // 判据只有一个：眼睛在**源门面**的哪一侧——这正是 PortalGeometry#facing(eye) 内部那一步
        // （signedDistance(eye) < 0 才翻转），这里把它显式取出来，是为了让同一个布尔值也能作用到
        // dstGeometry：dst 平面在另一个坐标系里，拿源世界的眼位去问它得到的符号没有意义，
        // 只翻一侧会让 (width-u, v, -d) 的两次取反不相消，镜像点横向错位并落到玩家眼前。
        if (srcGeometry.signedDistance(eye) < 0.0) {
            srcGeometry = srcGeometry.flipped();
            dstGeometry = dstGeometry.flipped();
        }

        double remaining = hit.remainingReach();
        if (!(remaining > MIN_RAY_LENGTH) || !Double.isFinite(remaining)) {
            return fail("no-remaining-reach");
        }
        // 远端射线：从出口门面的映射点出发，沿旋转后的视线走完剩余额度。
        // 这里必须用 view（而不是真实 Level）来 clip：目标区块可能压根没在本地加载。
        // exitPoint/exitDirection 是 CrossPortalRay 用**原始**几何算出来的，可以照用：
        // 整对翻转不改变 mapPosition/rotationBetween 的结果（类注释里有推导）。
        RemoteBlockView view = RemoteViewFactory.create(remoteDimension);
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(remaining));
        // 流体模式必须跟着「这次点击真正会用到的那件物品」走（理由见 isEmptyBucket / stackInUseHand）：
        // 玩家透过门能看见什么，本来就取决于手里那件物品——空桶看得见水面，方块看不见。
        // 后续的 remote-air 判定不受影响：液体源本身就是方块（water/lava），isAir() 为 false。
        ClipContext.Fluid fluidMode = isEmptyBucket(stackInUseHand(player))
                ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE;
        BlockHitResult clip = view.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                fluidMode, player));
        if (clip == null || clip.getType() != HitResult.Type.BLOCK) {
            // 两种"没打中"必须分开归因（理由见类注释）：出口区块压根没在本地缓存里 → 数据还没到，
            // 值得等/值得补要；区块在、只是这一格是空气 → 真的没打中。
            if (remoteDataPending(level, remoteDimension, from)) {
                pendingPortalId = link.id();
                return fail(REASON_REMOTE_DATA_PENDING);
            }
            return fail("remote-miss");
        }
        BlockPos remotePos = clip.getBlockPos();
        Direction remoteFace = clip.getDirection();
        if (remotePos == null || remoteFace == null) {
            return fail("remote-hit-without-face");
        }
        BlockState remoteState = view.getBlockState(remotePos);
        if (remoteState == null || remoteState.isAir()) {
            return fail("remote-air");
        }
        Vec3 remoteHitLocation = clip.getLocation();

        // 触及预算：两段各自的局部上界 + 两段之和的全局上界（见 CrossPortalReach 的类注释）。
        // 中心点取方块中心而不是命中点：玩家感受到的"手能伸多远"是对着方块量的。
        Vector3d targetCenter = new Vector3d(remotePos.getX() + 0.5, remotePos.getY() + 0.5, remotePos.getZ() + 0.5);
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                eye, hit.entryPoint(), hit.exitPoint(), targetCenter, reach);
        if (!budget.ok()) {
            return fail("out-of-reach");
        }

        // 镜像坐标/朝向：选框画在源世界，必须用与地形渲染同一条反向映射
        // （出口侧坐标 → 源侧坐标 = mapPosition(dst, src, p)），否则选框会与门内的方块错位。
        // 这里用的就是上面归一化后的那一对几何，与渲染侧（PortalRenderHook 的候选循环）同一套约定。
        Vector3d mapped = PortalTransform.mapPosition(dstGeometry, srcGeometry,
                new Vector3d(remoteHitLocation.x, remoteHitLocation.y, remoteHitLocation.z));
        if (mapped == null || !isFinite(mapped)) {
            return fail("unmappable-hit");
        }
        BlockPos highlightPos = BlockPos.containing(mapped.x, mapped.y, mapped.z);
        Vector3d faceNormal = new Vector3d(remoteFace.getStepX(), remoteFace.getStepY(), remoteFace.getStepZ());
        Vector3d mappedNormal = PortalTransform.rotateDirection(dstGeometry, srcGeometry, faceNormal);
        if (mappedNormal == null || !isFinite(mappedNormal)) {
            return fail("unmappable-face");
        }
        Direction highlightFace = Direction.getNearest(mappedNormal.x, mappedNormal.y, mappedNormal.z);

        lastReason = "ok";
        pendingPortalId = null;
        return new Target(link.id(), fromSideA, remoteDimension, remotePos.immutable(), remoteFace,
                remoteHitLocation, remoteState, srcGeometry, dstGeometry,
                budget.entryDistance(), budget.exitDistance(), budget.total(),
                highlightPos, highlightFace);
    }

    /**
     * 手里这件物品是不是<b>空桶</b>（1.21.1 里「往里装液体」的那一支）。
     *
     * <h2>为什么判据是 {@code content == Fluids.EMPTY}</h2>
     * <p>原版 {@code BucketItem#use} 自己就是拿这个字段分流的：
     * {@code getPlayerPOVHitResult(level, player, this.content == Fluids.EMPTY
     * ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE)}——空桶要「舀」、装过的桶要「倒」，
     * 两者对射线的要求正好相反。只判 {@code instanceof BucketItem} 会把水桶/岩浆桶/鱼桶一并算进来，
     * 于是拿着水桶瞄门内水面时远端射线会停在液体源上，而服务端 {@code emptyContents} 只肯往
     * 空气/可替换格倒，结果是「准星锁住了水面、右键却什么都没发生」。
     *
     * <p>牛奶桶不会被误判：1.21.1 的 {@code MilkBucketItem} 直接继承 {@code Item}，不是 {@code BucketItem}；
     * 鱼桶 {@code MobBucketItem} 虽然继承 {@code BucketItem}，但 {@code content} 是 {@code Fluids.WATER}。
     *
     * <h2>为什么放在本类，而不是放进 {@code CrossPortalUsePolicy}</h2>
     * <p>这是<b>拾取</b>自己的需求（只决定远端 clip 的流体模式），与「这次右键该不该接管」的策略判断
     * 是两个职责，混在一起会让策略层被迫依赖拾取层的细节。现实约束是这两个文件正在被并行改动，
     * 任何跨文件引用都会让两侧都无法单独编译通过。两条改动合并后，这个方法可以整体上移进 policy 复用。
     */
    private static boolean isEmptyBucket(ItemStack stack) {
        return stack != null && stack.getItem() instanceof BucketItem bucket && bucket.content == Fluids.EMPTY;
    }

    /**
     * 这次点击真正会用到的那件物品（主手优先，主手空才看副手）。
     *
     * <p>为什么必须在这里重算一次「用哪只手」：远端射线只有一条，它得按<b>点击那一刻会被拿去执行
     * 的那件物品</b>选流体模式，否则「主手拿方块 + 副手空桶」会按空桶的模式算出「命中了水面」，
     * 再拿方块去处理这个水面命中——而原版此时走的是方块那条路，射线本该穿过水打到水底。
     * 反过来漏判也一样糟：主手空桶、副手方块时若只认副手，水面又会被射线穿过去。
     *
     * <p>判据<b>必须</b>与 {@code CrossPortalInteraction#onUseItem} 取手的那一段是同一个来源，
     * 所以这里直接转调 {@link CrossPortalUsePolicy#firstHand(boolean, boolean)}（主手非空就主手；
     * 主手空、副手非空才副手；两手都空仍报主手＝空手，于是退化成 {@code Fluid.NONE}）。
     * 自己再写一份"主手优先"看似等价，但那条规则已经因为双手段循环改动过一次——
     * 两份拷贝漂移的后果是「射线按副手算、发包按主手发」，而它不会有任何异常，只表现为
     * 「拿着空桶瞄水面，准星亮着却什么都没发生」。
     *
     * <p>刻意只返回 {@code ItemStack}：本类不需要知道是哪只手，只需要知道「哪件物品」。
     */
    private static ItemStack stackInUseHand(LocalPlayer player) {
        InteractionHand hand = CrossPortalUsePolicy.firstHand(
                !player.getMainHandItem().isEmpty(), !player.getOffhandItem().isEmpty());
        return player.getItemInHand(hand);
    }

    /**
     * 出口门所在区块是不是压根没在本地缓存里。
     *
     * <p>同维度门对直接返回 {@code false}：那种情况下 {@link RemoteViewFactory} 会走"读真实
     * {@code Level}"的分支，远端缓存里没有这一块是<b>正常</b>的，把它判成"数据没到"会让每一扇
     * 同维度的门在瞄空时都去订阅一遍区块。
     *
     * <p>区块坐标必须与 {@link RemoteChunkStorage} 的键口径一致：{@code Mth.floor(x) >> 4}
     * （负数向下取整后再算术右移），照抄 {@code AeroPortalsNetwork#handleSubscribe} 里取门中心
     * 区块的写法，两处口径不同会让"明明有这个区块"被判成缺失。
     */
    private static boolean remoteDataPending(Level level, ResourceKey<Level> remoteDimension, Vec3 exitPoint) {
        if (level != null && remoteDimension.equals(level.dimension())) {
            return false;
        }
        int chunkX = Mth.floor(exitPoint.x) >> 4;
        int chunkZ = Mth.floor(exitPoint.z) >> 4;
        return RemoteChunkStorage.get(remoteDimension, chunkX, chunkZ) == null;
    }

    private static Target fail(String reason) {
        lastReason = reason;
        return null;
    }

    private static Vec3 toVec(Vector3d v) {
        return new Vec3(v.x, v.y, v.z);
    }

    private static boolean isFinite(Vector3d v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }
}
