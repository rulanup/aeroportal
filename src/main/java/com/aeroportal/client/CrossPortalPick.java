package com.aeroportal.client;

import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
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
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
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
     * @param remoteState     远端方块状态
     * @param srcGeometry     玩家这一侧（进入侧）的门几何
     * @param dstGeometry     出口侧的门几何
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

    /** 每 tick 重算的结果；渲染线程只读。 */
    private static volatile Target cached;

    /**
     * 最近一次 {@link #tick(Minecraft)} 未产出目标的原因（诊断用，稳定英文短标识）。
     *
     * <p>没有它时，"准星没反应"与"根本没进到计算"在日志里长得一样。
     */
    private static volatile String lastReason = "not-ticked";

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
     */
    public static void tick(Minecraft mc) {
        try {
            cached = compute(mc);
        } catch (RuntimeException broken) {
            cached = null;
            lastReason = "exception:" + broken.getClass().getSimpleName();
        }
    }

    /** 作废缓存（门被移除、维度切换、玩家重生等"上一帧的结论已经无意义"的时刻调用）。 */
    public static void invalidate() {
        cached = null;
        lastReason = "invalidated";
    }

    /** 与 {@link #invalidate()} 同义，额外清掉诊断原因；供客户端世界卸载/断线时整体重置。 */
    public static void reset() {
        cached = null;
        lastReason = "reset";
    }

    /** 最近一次未产出目标的原因，供 {@code /aeroportal debug} 与冒烟断言读取。 */
    public static String lastReason() {
        return lastReason;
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

        double remaining = hit.remainingReach();
        if (!(remaining > MIN_RAY_LENGTH) || !Double.isFinite(remaining)) {
            return fail("no-remaining-reach");
        }
        // 远端射线：从出口门面的映射点出发，沿旋转后的视线走完剩余额度。
        // 这里必须用 view（而不是真实 Level）来 clip：目标区块可能压根没在本地加载。
        RemoteBlockView view = RemoteViewFactory.create(remoteDimension);
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(remaining));
        BlockHitResult clip = view.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        if (clip == null || clip.getType() != HitResult.Type.BLOCK) {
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
        return new Target(link.id(), fromSideA, remoteDimension, remotePos.immutable(), remoteFace,
                remoteHitLocation, remoteState, srcGeometry, dstGeometry,
                budget.entryDistance(), budget.exitDistance(), budget.total(),
                highlightPos, highlightFace);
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
