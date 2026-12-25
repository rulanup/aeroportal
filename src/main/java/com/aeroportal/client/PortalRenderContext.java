package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * 传送门离屏渲染上下文（参考 Immersive Portals {@code PortalRendering} / {@code CrossPortalEntityRenderer}）。
 *
 * <p>在重入 {@code LevelRenderer#renderLevel} 渲染离屏 FBO 期间维护当前激活的门侧几何与虚拟相机位置，
 * 用于在 {@code EntityRenderDispatcherMixin} 中：
 * <ul>
 *   <li>放行本地玩家（{@link LocalPlayer}）第三人称模型渲染（虚拟相机距玩家真实眼位超过
 *       {@value #MIN_LOCAL_PLAYER_DISTANCE} 格且不在玩家碰撞盒内时才画，防止贴脸穿帮）；</li>
 *   <li>裁剪完全落在目的地门面背面的实体，消除斜裁剪平面边缘闪烁；</li>
 *   <li>在主画面通道保持 100% 不介入，确保第一人称视角与手臂渲染完全不受影响。</li>
 * </ul>
 */
public final class PortalRenderContext {

    /** 虚拟相机到玩家真实眼位的最小放行距离（格）：仅极端贴脸（<= 0.15 格）遮挡镜头时才隐藏，消除 1.0 格附近抖动闪烁。 */
    public static final double MIN_LOCAL_PLAYER_DISTANCE = 0.15;

    /** 目的地门面背侧实体裁剪容差（格），仅完全落在平面后方超过该值时才剔除，防止贴面实体闪烁。 */
    public static final double BACKSIDE_ENTITY_CULL_EPSILON = 0.05;

    /** 离屏通道本地玩家模型的背侧容差（格），防止贴门/跨越门面时包围盒微越界闪烁消失。 */
    public static final double LOCAL_PLAYER_BACKSIDE_CULL_EPSILON = 0.50;

    /** 离屏标准视锥裁剪时的实体包围盒外扩容差（格），防止边界擦碰视锥边缘产生间歇消失。 */
    public static final double ENTITY_FRUSTUM_INFLATE = 0.25;

    public record Layer(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                        Frustum standardFrustum, Matrix4f standardProjection,
                        PortalScreenBounds.Bounds scissorBounds,
                        AtomicBoolean localPlayerRendered, boolean sameDimension) {
        public Layer(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                     Frustum standardFrustum, Matrix4f standardProjection,
                     PortalScreenBounds.Bounds scissorBounds) {
            this(source, destination, virtualCameraPos, standardFrustum, standardProjection,
                    scissorBounds, new AtomicBoolean(false), true);
        }
    }

    /** 离屏通道中针对本地玩家（LocalPlayer）各裁剪分支的逐项判定结果，供渲染与诊断快照复用。 */
    public record LocalPlayerDecision(
            boolean shouldRender,
            boolean defaultOk,
            boolean normallyOk,
            boolean inSource,
            boolean inDestination,
            boolean frustumOk,
            double virtualCameraDistance,
            double sourceSignedDistance,
            double destinationSignedDistance) {
    }

    /** 单帧最外层离屏通道（depth=1）采样到的本地玩家过滤状态快照。 */
    public record LocalPlayerProbe(boolean sampled, LocalPlayerDecision decision, boolean sectionCompiled) {
        public static final LocalPlayerProbe NONE = new LocalPlayerProbe(false, null, false);
    }

    private static final Deque<Layer> STACK = new ArrayDeque<>();
    private static volatile LocalPlayerProbe outerLocalPlayerProbe = LocalPlayerProbe.NONE;

    private PortalRenderContext() {
    }

    /** 当前是否正在离屏渲染传送门内部视野。 */
    public static boolean isRendering() {
        return !STACK.isEmpty();
    }

    /**
     * 仅在离屏传送门渲染通道（{@code renderDepth >= 1}）中强制 {@code Camera#isDetached()} 返回 {@code true}，
     * 放开原版对第一人称 {@code LocalPlayer} 的自剔除，同时完全不污染主画面第一人称与手臂渲染。
     */
    public static boolean shouldForceDetachedCamera() {
        return isRendering();
    }

    public static Layer current() {
        return STACK.peek();
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos) {
        push(source, destination, virtualCameraPos, null, null, null);
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                            Frustum standardFrustum, Matrix4f standardProjection) {
        push(source, destination, virtualCameraPos, standardFrustum, standardProjection, null);
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                            Frustum standardFrustum, Matrix4f standardProjection,
                            PortalScreenBounds.Bounds scissorBounds) {
        push(source, destination, virtualCameraPos, standardFrustum, standardProjection,
                scissorBounds, true);
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                            Frustum standardFrustum, Matrix4f standardProjection,
                            PortalScreenBounds.Bounds scissorBounds, boolean sameDimension) {
        invalidateLocalPlayerDecisionCache();
        STACK.push(new Layer(source, destination, virtualCameraPos, standardFrustum,
                standardProjection == null ? null : new Matrix4f(standardProjection), scissorBounds,
                new AtomicBoolean(false), sameDimension));
    }

    /** 当前离屏通道受到的外层门洞屏幕裁剪窗口（无外层约束时返回 {@code null}）。 */
    public static PortalScreenBounds.Bounds currentScissorBounds() {
        Layer layer = current();
        return layer == null ? null : layer.scissorBounds();
    }

    /** 当前离屏通道未经斜裁剪收窄的标准透视视锥（缺失时返回 {@code null}）。 */
    public static Frustum standardFrustum() {
        Layer layer = current();
        return layer == null ? null : layer.standardFrustum();
    }

    /** 当前离屏通道的虚拟相机眼位（缺失时返回 {@code null}）。 */
    public static Vec3 virtualCameraPos() {
        Layer layer = current();
        return layer == null ? null : layer.virtualCameraPos();
    }

    /**
     * 当前离屏通道的标准对称投影矩阵（嵌套通道复用，避免把斜裁剪投影再传进视锥构造）。
     *
     * <p>{@code push} 时已经做过一次防御性 {@link Matrix4f} 拷贝存入 {@link Layer}，栈内实例只读；
     * 这里直接返回该只读引用，避免每次调用（含三元式判空后的二次调用）重复分配矩阵。
     */
    public static Matrix4f standardProjection() {
        Layer layer = current();
        return layer == null ? null : layer.standardProjection();
    }

    public static void pop() {
        invalidateLocalPlayerDecisionCache();
        if (!STACK.isEmpty()) {
            STACK.pop();
        }
    }

    /** 清空残留栈帧（仅异常兜底）。 */
    public static void clear() {
        invalidateLocalPlayerDecisionCache();
        STACK.clear();
    }

    /**
     * 判断离屏渲染期间是否具备渲染本地玩家第三人称模型的基本前提（参考 {@code shouldRenderPlayerDefault}）。
     */
    public static boolean shouldRenderPlayerDefault(boolean renderingPortal, boolean sameLevel, boolean isSpectator) {
        return renderingPortal && sameLevel && !isSpectator;
    }

    /**
     * 判断本地玩家模型是否不会贴脸遮挡虚拟相机：
     * 仅在第一人称且虚拟相机距玩家眼位极端贴脸（&le; {@value #MIN_LOCAL_PLAYER_DISTANCE} 格）时隐藏，
     * 移除旧的 1.0 格与宽松碰撞盒截断，保证 0.3m ~ 3.0m 连续走动稳定渲染不闪烁。
     */
    public static boolean shouldRenderPlayerNormally(boolean isFirstPerson,
                                                   Vec3 playerEyePos,
                                                   AABB playerBox,
                                                   Vec3 virtualCameraPos) {
        if (!isFirstPerson) {
            return true;
        }
        if (virtualCameraPos == null || playerEyePos == null) {
            return false;
        }
        return playerEyePos.distanceTo(virtualCameraPos) > MIN_LOCAL_PLAYER_DISTANCE;
    }

    /**
     * 判断跨门场景下某实体是否位于出口门面的可见前方（含跨越门面的实体），
     * 仅将完全落在出口背面的实体剔除，防止斜裁剪边缘出现实体闪烁。
     */
    public static boolean shouldRenderEntityInPortal(PortalGeometry destination, AABB entityBox, Vec3 entityPos) {
        return shouldRenderEntityWithEpsilon(destination, entityBox, entityPos, BACKSIDE_ENTITY_CULL_EPSILON);
    }

    /** 使用放宽后的背侧容差 {@value #LOCAL_PLAYER_BACKSIDE_CULL_EPSILON} 判定本地玩家是否在门前可见。 */
    public static boolean shouldRenderLocalPlayerInPortal(PortalGeometry destination, AABB entityBox, Vec3 entityPos) {
        return shouldRenderEntityWithEpsilon(destination, entityBox, entityPos, LOCAL_PLAYER_BACKSIDE_CULL_EPSILON);
    }

    /**
     * 距阈值 {@code -epsilon} 的精确回退带：支撑点公式与旧 8 角循环数学上严格等价，
     * 带外两者的差值远小于本带宽（最坏浮点舍入差 ~1e-7 量级，即便坐标到 ±3e7 也远小于 1e-4）；
     * 落入窄带的极少数情况直接走原始 8 角公式，保证保留/剔除布尔判定 100% 与旧实现一致。
     */
    private static final double PLANE_BOUNDARY_SLAB = 1.0e-4;

    static boolean shouldRenderEntityWithEpsilon(PortalGeometry destination,
                                                 AABB entityBox,
                                                 Vec3 entityPos,
                                                 double epsilon) {
        if (destination == null) {
            return true;
        }
        // 法向只求一次（旧实现 8 个角每角重算一次 normal()/cross/sqrt），单点距离与 signedDistance 同源。
        Vector3d normal = destination.normal();
        Vector3d origin = destination.origin();
        double bound = -epsilon;
        if (entityBox != null) {
            // 线性函数在 AABB 上的最大值必在支撑角 (n.x>=0?maxX:minX, ...) 取得。
            double px = normal.x >= 0.0 ? entityBox.maxX : entityBox.minX;
            double py = normal.y >= 0.0 ? entityBox.maxY : entityBox.minY;
            double pz = normal.z >= 0.0 ? entityBox.maxZ : entityBox.minZ;
            double maxSigned = signedDistanceScalars(px, py, pz, origin, normal);
            if (Math.abs(maxSigned - bound) <= PLANE_BOUNDARY_SLAB) {
                return referenceShouldRenderEntityWithEpsilon(destination, entityBox, entityPos, epsilon);
            }
            if (maxSigned >= bound) {
                return true;
            }
        }
        if (entityPos != null) {
            double posDistance = signedDistanceScalars(entityPos.x, entityPos.y, entityPos.z, origin, normal);
            if (Math.abs(posDistance - bound) <= PLANE_BOUNDARY_SLAB) {
                return referenceShouldRenderEntityWithEpsilon(destination, entityBox, entityPos, epsilon);
            }
            return posDistance >= bound;
        }
        return false;
    }

    /** 与 {@code new Vector3d(x,y,z).sub(origin).dot(normal)} 完全相同的 JOML dot 求值顺序（JOML 1.10 用两次 fma）。 */
    private static double signedDistanceScalars(double x, double y, double z, Vector3d origin, Vector3d normal) {
        double dx = x - origin.x;
        double dy = y - origin.y;
        double dz = z - origin.z;
        return org.joml.Math.fma(dx, normal.x, org.joml.Math.fma(dy, normal.y, dz * normal.z));
    }

    /** 基线原版 8 角判定公式原样保留，供极窄边界带回退与单测对拍共用。 */
    private static boolean referenceShouldRenderEntityWithEpsilon(PortalGeometry destination,
                                                                  AABB entityBox,
                                                                  Vec3 entityPos,
                                                                  double epsilon) {
        if (entityBox != null) {
            double maxSigned = Double.NEGATIVE_INFINITY;
            for (int ix = 0; ix <= 1; ix++) {
                double x = ix == 0 ? entityBox.minX : entityBox.maxX;
                for (int iy = 0; iy <= 1; iy++) {
                    double y = iy == 0 ? entityBox.minY : entityBox.maxY;
                    for (int iz = 0; iz <= 1; iz++) {
                        double z = iz == 0 ? entityBox.minZ : entityBox.maxZ;
                        double d = destination.signedDistance(new Vector3d(x, y, z));
                        if (d > maxSigned) {
                            maxSigned = d;
                        }
                    }
                }
            }
            if (maxSigned >= -epsilon) {
                return true;
            }
        }
        if (entityPos != null) {
            return destination.signedDistance(new Vector3d(entityPos.x, entityPos.y, entityPos.z)) >= -epsilon;
        }
        return false;
    }

    /**
     * 离屏通道实体视锥剔除：严禁拿斜投影修改过近平面的 {@code cullingFrustum} 裁剪，
     * 统一使用当前层未斜切的 {@link #standardFrustum()} 并将包围盒外扩 {@value #ENTITY_FRUSTUM_INFLATE} 格。
     */
    public static boolean shouldPassOffscreenFrustum(Frustum activeFrustum, AABB cullingBox, boolean noCulling) {
        if (noCulling || activeFrustum == null || cullingBox == null) {
            return true;
        }
        return activeFrustum.isVisible(cullingBox.inflate(ENTITY_FRUSTUM_INFLATE));
    }

    /** 重置本帧最外层离屏通道的本地玩家判定探针（每帧主画面入口调用）。 */
    public static void resetLocalPlayerProbe() {
        outerLocalPlayerProbe = LocalPlayerProbe.NONE;
    }

    /** 记录最外层离屏通道（depth=1）里 {@code EntityRenderDispatcher#shouldRender} 对本地玩家的完整分支结果。 */
    public static void recordOuterLocalPlayerProbe(LocalPlayerDecision decision, boolean sectionCompiled) {
        if (decision == null) {
            return;
        }
        outerLocalPlayerProbe = new LocalPlayerProbe(true, decision, sectionCompiled);
    }

    /** 记录最近一次采样到的本地玩家过滤诊断探针。 */
    public static LocalPlayerProbe outerLocalPlayerProbe() {
        return outerLocalPlayerProbe;
    }

    /** 标记当前离屏通道（栈顶 {@link Layer}）已在 {@code LevelRenderer#renderLevel} 实体循环中完成 {@code LocalPlayer} 渲染，避免补画产生重影。 */
    public static void markCurrentLayerLocalPlayerRendered() {
        Layer layer = current();
        if (layer != null) {
            layer.localPlayerRendered().set(true);
        }
    }

    /** 查询当前离屏通道是否已渲染过 {@code LocalPlayer}。 */
    public static boolean wasCurrentLayerLocalPlayerRendered() {
        Layer layer = current();
        return layer != null && layer.localPlayerRendered().get();
    }

    /**
     * 离屏显式补画守卫（纯逻辑）：仅当主循环未能画出 {@code LocalPlayer}、
     * 且当前层判定允许渲染时返回 {@code true}，确保零消失且零重影。
     */
    public static boolean shouldSupplementOffscreenLocalPlayer(boolean alreadyRenderedInPass,
                                                                LocalPlayerDecision decision) {
        return !alreadyRenderedInPass && decision != null && decision.shouldRender();
    }

    /**
     * 离屏通道本地玩家综合判定（纯逻辑，供运行期 Mixin 与单测共用）：
     * <ul>
     *   <li>必须满足同维度且非旁观者（{@link #shouldRenderPlayerDefault}）；</li>
     *   <li>满足非极端贴脸（{@link #shouldRenderPlayerNormally}，> {@value #MIN_LOCAL_PLAYER_DISTANCE} 格）；</li>
     *   <li>只要实体物理上处于<b>入口门前</b>（{@code source}）<b>或</b><b>出口门前</b>（{@code destination}）
     *       即放行空间半空间检查（不再因仅偏重某侧导致直视/跨门消失）；</li>
     *   <li>视锥检验使用未斜切的 {@code standardFrustum}（外扩 {@value #ENTITY_FRUSTUM_INFLATE} 格）。</li>
     * </ul>
     */
    public static LocalPlayerDecision evaluateLocalPlayerOffscreen(
            PortalGeometry source,
            PortalGeometry destination,
            Frustum standardFrustum,
            Vec3 virtualCameraPos,
            boolean sameLevel,
            boolean isSpectator,
            boolean isFirstPerson,
            Vec3 eyePos,
            AABB localPlayerBox,
            AABB cullingBox,
            Vec3 entityPos,
            boolean noCulling) {
        boolean defaultOk = shouldRenderPlayerDefault(true, sameLevel, isSpectator);
        boolean normallyOk = shouldRenderPlayerNormally(isFirstPerson, eyePos, localPlayerBox, virtualCameraPos);
        boolean inSource = source == null || shouldRenderLocalPlayerInPortal(source, cullingBox, entityPos);
        boolean inDest = destination == null || shouldRenderLocalPlayerInPortal(destination, cullingBox, entityPos);
        boolean frustumOk = shouldPassOffscreenFrustum(standardFrustum, cullingBox, noCulling);
        double virtCamDist = (eyePos != null && virtualCameraPos != null)
                ? eyePos.distanceTo(virtualCameraPos)
                : Double.NaN;
        double srcSigned = (source != null && entityPos != null)
                ? source.signedDistance(new Vector3d(entityPos.x, entityPos.y, entityPos.z))
                : Double.NaN;
        double dstSigned = (destination != null && entityPos != null)
                ? destination.signedDistance(new Vector3d(entityPos.x, entityPos.y, entityPos.z))
                : Double.NaN;
        boolean apertureVisible = (source != null && inSource) || (destination != null && inDest)
                || (source == null && destination == null);
        boolean shouldRender = defaultOk && normallyOk && apertureVisible && frustumOk;
        return new LocalPlayerDecision(
                shouldRender, defaultOk, normallyOk, inSource, inDest, frustumOk,
                virtCamDist, srcSigned, dstSigned);
    }

    /** 仅在当前 {@link Layer} 内有效的 LocalPlayer 判定缓存（渲染线程专用；push/pop/clear 时失效）。 */
    private static Layer cachedLocalPlayerLayer;
    private static Entity cachedLocalPlayerEntity;
    private static LocalPlayerDecision cachedLocalPlayerDecision;

    private static void invalidateLocalPlayerDecisionCache() {
        cachedLocalPlayerLayer = null;
        cachedLocalPlayerEntity = null;
        cachedLocalPlayerDecision = null;
    }

    /**
     * 带当前层缓存的 {@link #evaluateCurrentLocalPlayer(Entity)}：
     * 供同一离屏 pass 内 {@code EntityRenderDispatcher#shouldRender} 与层末补画共用一次计算，
     * 避免同一层重复做两次半空间与视锥判定并分配两份 {@link LocalPlayerDecision}。
     * 仅对当前栈顶 LocalPlayer 走缓存；其它实体或未进入离屏通道时直接委托原方法（返回 null 语义不变）。
     */
    public static LocalPlayerDecision evaluateCurrentLocalPlayerCached(Entity entity) {
        Layer layer = current();
        Minecraft minecraft = Minecraft.getInstance();
        if (layer == null || entity == null || entity != minecraft.player) {
            return evaluateCurrentLocalPlayer(entity);
        }
        if (cachedLocalPlayerLayer != layer || cachedLocalPlayerEntity != entity) {
            LocalPlayerDecision decision = evaluateCurrentLocalPlayer(entity);
            cachedLocalPlayerDecision = decision;
            cachedLocalPlayerEntity = entity;
            cachedLocalPlayerLayer = layer;
        }
        return cachedLocalPlayerDecision;
    }

    /** 评估当前离屏通道栈顶下的本地玩家过滤判定（运行期便捷入口）。 */
    public static LocalPlayerDecision evaluateCurrentLocalPlayer(Entity entity) {
        Layer layer = current();
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer localPlayer = minecraft.player;
        if (layer == null || entity == null || entity != localPlayer) {
            return null;
        }
        boolean sameLevel = minecraft.level != null && minecraft.level == localPlayer.level();
        boolean isFirstPerson = minecraft.options.getCameraType().isFirstPerson();
        float partialTick = minecraft.getTimer().getGameTimeDeltaPartialTick(false);
        Vec3 eyePos = localPlayer.getEyePosition(partialTick);
        return evaluateLocalPlayerOffscreen(
                layer.source(),
                layer.destination(),
                layer.standardFrustum(),
                layer.virtualCameraPos(),
                sameLevel,
                localPlayer.isSpectator(),
                isFirstPerson,
                eyePos,
                localPlayer.getBoundingBox(),
                entity.getBoundingBoxForCulling(),
                entity.position(),
                entity.noCulling);
    }

    /**
     * 客户端实体裁剪总入口：仅在 {@link #isRendering()} 为 {@code true} 时参与判定。
     */
    public static boolean shouldRenderClientEntity(Entity entity) {
        Layer layer = current();
        if (layer == null || entity == null) {
            return true;
        }
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer localPlayer = minecraft.player;
        if (entity == localPlayer) {
            LocalPlayerDecision decision = evaluateCurrentLocalPlayer(entity);
            return decision == null
                    || (decision.defaultOk() && decision.normallyOk()
                            && ((layer.source() != null && decision.inSource())
                                    || (layer.destination() != null && decision.inDestination())
                                    || (layer.source() == null && layer.destination() == null)));
        }
        return shouldRenderEntityInPortal(layer.destination(), entity.getBoundingBoxForCulling(), entity.position());
    }
}
