package com.aeroportal.portal;

import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * 门两侧之间的刚体变换。
 *
 * <p>约定：{@code (u, v, d) -> (width - u, v, -d)}，即绕 {@code axisH} 旋转 180°。
 * 行列式为 +1（刚体旋转），不是镜像；这一点由 {@code testRotationIsProper} 锁死。
 */
public final class PortalTransform {

    /**
     * 实体传送出口安全净距（格）：沿出口穿过方向推离门平面至少该距离，
     * 防止贴门/斜擦门角时落点贴死在 {@code d=0} 表面或嵌入出口门框柱体导致即刻反弹重穿。
     */
    public static final double DEFAULT_EXIT_CLEARANCE = 0.28;

    /** 默认水平半宽安全内缩（格）：普通玩家宽 0.6 格，半宽 0.30 + 0.02 碰撞余量 = 0.32 格，防止落点碰撞箱嵌进门柱被挤出门外。 */
    public static final double DEFAULT_EXIT_HORIZONTAL_MARGIN = 0.32;

    /** 实体碰撞箱半宽之外额外保留的防嵌墙安全间隙（格）。 */
    public static final double ENTITY_COLLISION_SKIN = 0.02;

    private PortalTransform() {
    }

    /**
     * Radius of a world-vertical, axis-aligned entity box projected onto a unit direction.
     * The box width contributes along world X/Z and its height along world Y.
     */
    public static double verticalAabbSupport(Vector3d unitAxis, double entityWidth, double entityHeight) {
        double halfWidth = Double.isFinite(entityWidth) && entityWidth > 0.0 ? entityWidth * 0.5 : 0.0;
        double halfHeight = Double.isFinite(entityHeight) && entityHeight > 0.0 ? entityHeight * 0.5 : 0.0;
        return halfWidth * (Math.abs(unitAxis.x) + Math.abs(unitAxis.z))
                + halfHeight * Math.abs(unitAxis.y);
    }

    /**
     * Map a player using its eye as the rigid anchor while keeping its collision box world-vertical.
     *
     * <p><b>这是眼位连续性契约，不是"脚位刚体映射"</b>：眼位严格落在 {@link #mapPosition} 上，
     * 脚位再由眼位沿<b>世界竖直</b>轴下移 {@code eyeHeight} 得到。渲染侧虚拟相机用的正是映射后的眼位，
     * 两者一旦不是同一个点，穿门瞬间画面就会跳。
     *
     * <p><b>由此产生的"竖直偏移"是设计后果，不要当成 bug 修掉</b>：对法向竖直的门（地板/天花板）
     * {@code R(up)} 与世界 up 反向，眼位映射后位于目标平面另一侧，脚位因此比"脚位刚体映射"
     * 多出 {@code 2·eyeHeight}（=3.24 格）的竖直距离。该行为由
     * {@code PortalExitPlacementTest#playerFeetMappedViaEyePreserveEyeAcrossWallFloorAndCeiling} 与
     * {@code PortalEndpointMappingTest#horizontalDestinationKeepsMappedEyeExactAtEveryRenderPhase} 钉死。
     * 若将来要改成脚位锚定，必须同时改渲染侧的虚拟眼位，否则"位置对、朝向反"。
     *
     * <p>墙↔墙（{@code R(up) == up}）时它与 {@code mapPosition(feet)} 逐位相同；往返仍是恒等。
     */
    public static Vector3d mapPlayerFeetViaEye(PortalGeometry src, PortalGeometry dst, Vector3d sourceFeet,
                                               double eyeHeight) {
        Vector3d eye = new Vector3d(sourceFeet).add(0.0, eyeHeight, 0.0);
        return mapPosition(src, dst, eye).sub(0.0, eyeHeight, 0.0);
    }

    /**
     * 位置映射：{@code p} 经门 {@code src} 进、从门 {@code dst} 出。
     *
     * <p><b>它与 {@link #rotationBetween} 是同一个刚体变换</b>，这一点是整个渲染链路的地基：
     * 把局部坐标写成列向量后有
     * <pre>
     *   T(p) = R·(p − src.origin) + dst.origin + dst.width·W′
     *   R    = [−W′ H′ −N′]·[W H N]ᵀ = rotationBetween(src, dst)
     * </pre>
     * 平移量 {@code dst.origin + dst.width·W′ − R·src.origin} 与 {@code p} 无关，
     * 所以 {@code mapPosition} 就是"R 加一个常数平移"。宽度不同的门对也成立
     * （{@code w − u} 只是把 {@code u} 的系数取 −1，仍是刚体）。
     *
     * <p><b>为什么必须成立</b>：渲染侧拿 {@code mapPosition} 算虚拟眼位、拿 {@code rotationBetween}
     * 算虚拟相机旋转。两者一旦不是同一个变换（转置、共轭方向反了、{@code (u,v,-d)} 少了
     * {@code w − u}），虚拟相机就会"位置对、朝向反"，门内画面在主相机转动时朝反方向漂。
     * 钉住这条的是 {@code PortalTransformRotationTest#mapPositionIsTheRigidTransformOfRotationBetween}
     * 与 {@code PortalRigidViewInvarianceTest}（前者查代数一致性，后者查屏幕上的后果）。
     *
     * <p>注意 {@code w − u} 不能省成 {@code u}：那样线性部分行列式变成 −1，是镜像反射，
     * 玩家过门后左右手互换，而且 {@code rotationBetween} 的 R 再也解释不了位置映射。
     */
    public static Vector3d mapPosition(PortalGeometry src, PortalGeometry dst, Vector3d p) {
        Vector3d so = src.origin(), sw = src.axisW(), sh = src.axisH(), sn = src.normalRef();
        double dx = p.x - so.x, dy = p.y - so.y, dz = p.z - so.z;
        double u = sw.dot(dx, dy, dz), v = sh.dot(dx, dy, dz), w = sn.dot(dx, dy, dz);
        Vector3d out = new Vector3d(dst.origin());
        return out.fma(dst.width() - u, dst.axisW()).fma(v, dst.axisH()).fma(-w, dst.normalRef());
    }

    /** 批量映射重载：写入调用方 dest，零分配；数学表达式与 3 参版本逐位一致。 */
    public static Vector3d mapPosition(PortalGeometry src, PortalGeometry dst, Vector3d p, Vector3d dest) {
        Vector3d so = src.origin(), sw = src.axisW(), sh = src.axisH(), sn = src.normalRef();
        double dx = p.x - so.x, dy = p.y - so.y, dz = p.z - so.z;
        double u = sw.dot(dx, dy, dz), v = sh.dot(dx, dy, dz), w = sn.dot(dx, dy, dz);
        return dest.set(dst.origin()).fma(dst.width() - u, dst.axisW()).fma(v, dst.axisH()).fma(-w, dst.normalRef());
    }

    /**
     * 判定传送出口方向符号（+1 沿 {@code dst.normal()} 正侧，-1 沿负侧）：
     * 优先取刚穿过源门时的 {@code -d_src} 符号；若恰好落在 {@code d=0} 平面上则按旋转后相对速度在出口法向上的投影兜底。
     */
    public static double exitSign(PortalGeometry src, PortalGeometry dst, Vector3d sourcePos, Vector3d exitVelocity) {
        double dSrc = src.signedDistance(sourcePos);
        if (Math.abs(dSrc) > 1.0e-9) {
            return dSrc < 0.0 ? 1.0 : -1.0;
        }
        if (exitVelocity != null) {
            double vDot = exitVelocity.dot(dst.normal());
            if (Math.abs(vDot) > 1.0e-9) {
                return vDot >= 0.0 ? 1.0 : -1.0;
            }
        }
        return 1.0;
    }

    /**
     * 按<b>穿越方向</b>判定出口侧：从源门正面穿入 → 落在目标门正面（+N′）。
     *
     * <p><b>为什么不能沿用 {@link #exitSign} 的点判定：</b>它按"当前点落在源门哪一侧"取符号。
     * 水平地板门的穿越是<b>脚位锚定</b>的，检测到穿越的那一 tick，脚位往往还在门面上方
     * （{@code d_src > 0}），于是被判成"从背面进"→ 出口符号取反 → 玩家被送到目标竖直门的
     * <b>背面</b>（草方块一侧）。速度方向没有这个歧义：沿法向分量为负就是正面进。
     *
     * <p><b>水平门的"坑底姿势"优先于速度判定</b>：脚位落在源门面下方 {@code [-deep, 0)} 区间
     * （{@link PortalCrossingDetector#RESTING_SURFACE_DEEP_EPS}，典型是地板门嵌在平地里、框底比
     * 门面低半格，人站在坑底 {@code d = -0.5}）时，人<b>已经站在门洞里</b>，跨面只是离开这个开口，
     * 方向一律算"从正面进入"（{@code +1}）。若仍按速度判，坑底起跳的向上速度经 {@code R}（{@code N→-N′}）
     * 映射后 {@code v′·N′ < 0}，会被判成"从背面进"，玩家被送到目标竖门的<b>背面</b>（草方块一侧）——
     * 这是 {@code f485a5f} 部署后仍复现的实机缺陷。这条规则放在速度判据之前，正是为了让
     * "站进坑里"这一物理事实压过"这一 tick 往哪边动"。
     *
     * @param exitVelocity 已映射到目标侧的速度；{@code null} 或近零时退回点判定
     */
    public static double exitSignForCrossing(PortalGeometry src, PortalGeometry dst,
                                             Vector3d sourcePos, Vector3d exitVelocity) {
        if (src != null && sourcePos != null && PortalCrossingDetector.isHorizontalDoor(src)) {
            double pitDepth = src.signedDistance(sourcePos);
            if (pitDepth < 0.0 && pitDepth >= -PortalCrossingDetector.RESTING_SURFACE_DEEP_EPS) {
                return 1.0;
            }
        }
        if (exitVelocity != null) {
            // 源门法向与目标侧速度的点积：正面穿入时相对源门的运动沿 -N，
            // 经 R（N→-N′）映射后沿 +N′，因此 v′·N′ > 0 即"从正面进"。
            double mappedInto = exitVelocity.dot(dst.normal());
            if (Math.abs(mappedInto) > 1.0e-9) {
                return mappedInto >= 0.0 ? 1.0 : -1.0;
            }
        }
        return exitSign(src, dst, sourcePos, exitVelocity);
    }

    /**
     * 水平↔竖直门对允许的最大出口俯仰（度）。
     *
     * <p>这类门对之间是 90° 旋转：低头跳进地板门，刚性映射会把视线转成水平甚至翻到万向节附近，
     * 实机表现是"穿门瞬间被硬掰头"。这里把俯仰钳在一个温和范围内，朝向由出口法向决定。
     */
    public static final float MIXED_DOOR_MAX_PITCH = 45.0F;

    /**
     * 穿门后的视角映射。
     *
     * <p>墙↔墙：与 {@link #mapYawPitch} 完全相同（严格刚体，既有行为不变）。
     *
     * <p>水平↔竖直：不直接采用刚性 yaw（俯视/仰视经 90° 旋转后会落到任意水平朝向，
     * 甚至贴着万向节抖动），而是<b>面向目标门出口的外法向</b>，俯仰取刚性结果的钳制值。
     * 这样穿门后玩家自然面向出口前方，不会出现 180° 甩头。
     */
    public static YawPitch mapViewAcross(PortalGeometry src, PortalGeometry dst,
                                         float yaw, float pitch, float fallbackYaw) {
        boolean mixed = PortalCrossingDetector.isHorizontalDoor(src)
                != PortalCrossingDetector.isHorizontalDoor(dst);
        YawPitch rigid = mapYawPitch(src, dst, yaw, pitch, fallbackYaw);
        if (!mixed) {
            return rigid;
        }
        Vector3d outward = new Vector3d(dst.normal());
        outward.y = 0.0;
        float outwardYaw = outward.lengthSquared() > 1.0e-9
                ? lookAngles(outward, fallbackYaw).yaw()
                : rigid.yaw();
        float clampedPitch = Math.max(-MIXED_DOOR_MAX_PITCH, Math.min(MIXED_DOOR_MAX_PITCH, rigid.pitch()));
        return new YawPitch(unwrapYawNear(fallbackYaw, outwardYaw), clampedPitch);
    }

    /**
     * 传送专用安全落点映射（不改变渲染链 {@link #mapPosition} 的严格刚体语义）：
     * <ul>
     *   <li>当传入实体宽高尺寸时，将横向坐标按 {@code max(0.32, bbWidth * 0.5 + 0.02)} 安全内缩到
     *       {@code [marginU, width - marginU]}（门洞窄于 {@code 2 * marginU} 时居中到 {@code width * 0.5}），
     *       并将纵向脚位钳制到 {@code [0, height - marginV]}，彻底避免边缘穿门后碰撞箱嵌进门框被挤出门外；</li>
     *   <li>沿出口穿过方向推离门平面至少 {@code exitClearance} 格（避免刚过门就因碰撞抖动触发二次反穿）。</li>
     * </ul>
     */
    public static Vector3d mapExitPosition(PortalGeometry src, PortalGeometry dst, Vector3d sourcePos,
                                           double fallbackExitSign, double exitClearance,
                                           double entityWidth, double entityHeight) {
        Vector3d local = src.toLocal(sourcePos);
        double marginU = safeHorizontalMargin(entityWidth);
        double marginV = entityHeight > 0.0 && Double.isFinite(entityHeight)
                ? Math.min(dst.height(), entityHeight)
                : 0.0;
        double u = marginU * 2.0 >= dst.width()
                ? dst.width() * 0.5
                : Math.max(marginU, Math.min(dst.width() - marginU, dst.width() - local.x));
        double maxV = Math.max(0.0, dst.height() - marginV);
        double v = Math.max(0.0, Math.min(maxV, local.y));
        double mappedD = -local.z;
        double sign = Math.abs(mappedD) > 1.0e-9
                ? Math.signum(mappedD)
                : (fallbackExitSign >= 0.0 ? 1.0 : -1.0);
        double clearance = Math.max(0.0, exitClearance);
        if (entityWidth > 0.0 && Double.isFinite(entityWidth)) {
            // AABB 的世界轴支撑半径投影到出口法向；门可倾斜，不能只取 width/2。
            Vector3d normal = dst.normal();
            double horizontalSupport = entityWidth * 0.5
                    * (Math.abs(normal.x) + Math.abs(normal.z));
            double verticalSupport = Math.max(0.0, -sign * normal.y * Math.max(0.0, entityHeight));
            clearance = Math.max(clearance, horizontalSupport + verticalSupport + ENTITY_COLLISION_SKIN);
        }
        double d = sign * Math.max(Math.abs(mappedD), clearance);
        return dst.fromLocal(new Vector3d(u, v, d));
    }

    public static Vector3d mapExitPosition(PortalGeometry src, PortalGeometry dst, Vector3d sourcePos,
                                           double fallbackExitSign, double exitClearance) {
        return mapExitPosition(src, dst, sourcePos, fallbackExitSign, exitClearance, 0.0, 0.0);
    }

    public static Vector3d mapExitPosition(PortalGeometry src, PortalGeometry dst, Vector3d sourcePos) {
        return mapExitPosition(src, dst, sourcePos, 1.0, DEFAULT_EXIT_CLEARANCE, 0.0, 0.0);
    }

    /** 根据实体碰撞箱宽度计算出口水平边界安全内缩（格）。 */
    public static double safeHorizontalMargin(double entityWidth) {
        if (!(entityWidth > 0.0) || !Double.isFinite(entityWidth)) {
            return 0.0;
        }
        return Math.max(DEFAULT_EXIT_HORIZONTAL_MARGIN, entityWidth * 0.5 + ENTITY_COLLISION_SKIN);
    }

    /**
     * src 基底 → dst 基底的旋转：W→-W', H→H', N→-N'。
     *
     * <p>基底矩阵<b>显式按列</b>构造：把基向量作为列写进 {@code S = [W H N]}、{@code D = [-W' H' -N']}，
     * 于是 R·S = D ⇒ R = D·Sᵀ。不要用 9 参构造器那种"按参数顺序"的写法——JOML 的字段是
     * m&lt;col&gt;&lt;row&gt;，一旦把"向量分量连续"误当成行，就会得到转置矩阵；轴对齐门两侧基底都是
     * 对角阵、转置是空操作，所以这种错误只在旋转门上暴露（本项目曾真的踩过）。
     */
    public static Quaterniond rotationBetween(PortalGeometry src, PortalGeometry dst) {
        Matrix3d s = basis(src);
        Matrix3d d = new Matrix3d()
                .setColumn(0, new Vector3d(dst.axisW()).negate())
                .setColumn(1, dst.axisH())
                .setColumn(2, new Vector3d(dst.normal()).negate());
        Matrix3d r = d.mul(s.transpose());
        return new Quaterniond().setFromNormalized(r);
    }

    public static Vector3d rotateDirection(PortalGeometry src, PortalGeometry dst, Vector3d v) {
        return rotationBetween(src, dst).transform(new Vector3d(v));
    }

    /**
     * 速度映射：先扣除出发侧参考系速度，旋转到目标侧，再叠加目标侧参考系速度。
     *
     * <p>静止门（两侧 {@link FrameVelocity#ZERO}）时退化为纯旋转，模长不变。
     *
     * <p><b>入参 {@code v} 的语义是「世界系真实速度」</b>：本方法会主动减掉 {@code srcFrame.at(p)}，
     * 所以调用方必须传"已经含参考系拖带"的速度。{@code Entity#getDeltaMovement()} <b>不是</b>这个值——
     * Sable 用改写位置的方式携带实体（{@code EntitySubLevelUtil#setOldPosNoMovement} 把
     * xOld/xo/yOld/yo/zOld/zo 全设成同一个位置值，位移被抹平），实体的 deltaMovement 因此停在
     * "相对载具"的数值上，世界速度 = deltaMovement + 参考系速度。传错时参考系速度被<b>扣两次</b>、
     * 目标侧又<b>加一次</b>；两侧在同一艘船上时误差恒等于 {@code v_src - R·v_src}（{@code R} 为两门间旋转），
     * 而正确值是 0。需要"相对进、相对出"语义时用 {@link #mapRelativeVelocity}。
     */
    public static Vector3d mapVelocity(PortalGeometry src, PortalGeometry dst, Vector3d p, Vector3d v,
                                       FrameVelocity srcFrame, FrameVelocity dstFrame) {
        Vector3d relative = new Vector3d(v).sub(srcFrame.at(p));
        Vector3d mapped = rotateDirection(src, dst, relative);
        return mapped.add(dstFrame.at(mapPosition(src, dst, p)));
    }

    /*
     * 相对速度映射：把「实体相对出发侧参考系的速度」旋转成「相对目标侧参考系的速度」。
     *
     * <p>这是船载门场景下该用的速度映射。它与 {@link #mapVelocity} 的差别不在算法，而在
     * <b>参考系速度由谁负责</b>：这里一项都不出现，因为它们在正确的入/出约定下恒等相消。
     *
     * <h2>为什么参考系速度会整项消掉</h2>
     * <p>设 {@code d} 为实体的 {@code deltaMovement}，{@code v_s}/{@code v_d} 为两侧参考系在相应点的速度。
     * 按 Sable 的携带方式（改写位置、不给加速度）有：
     * <pre>
     *   世界速度        w  = d + v_s                （载具把实体抬着走，d 是它自己的位移）
     *   过门后应有      w' = R·(w - v_s) + v_d       （相对速度按两门间的旋转 R 搬过去）
     *   deltaMovement   d' = w' - v_d
     * </pre>
     * 两式相消得 {@code d' = R·d}。所以本函数既不需要 {@link FrameVelocity} 参数，
     * 也就不会踩"该在哪个点采样参考系速度"这个坑。
     *
     * <h2>已知取舍（知情选择，不是 bug）</h2>
     * <p>本语义保证<b>相对参考系的轨迹连续</b>，不保证<b>世界动量连续</b>：
     * <ul>
     *   <li>两侧同一艘船、{@code d = 0} → 输出 0，人稳稳站在甲板上；</li>
     *   <li>目标侧静止、{@code d = 0} → 输出 0，人<b>不会</b>带着船速飞出去。这与
     *       {@code PortalTransformTest#testSourceFrameVelocityIsSubtracted} 里
     *       "随船运动过门后应静止"的既有期望同向。</li>
     * </ul>
     * <p>若将来要的是世界动量连续（船上的人穿过静止门后被以船速抛出），公式得改成
     * {@code R·(d + v_s) - v_d}；但那样"同船静止"就不再是 0。两者不可兼得，
     * 除非 {@code R} 恰好把 {@code v_s} 映回自己。
     *
     * @param relative 实体<b>相对出发侧参考系</b>的速度，即 {@code Entity#getDeltaMovement()} 原值；
     *                 世界轴、单位「每 tick 格」，与 deltaMovement 同制
     * @return 相对目标侧参考系的速度，可直接交给 {@code Entity#setDeltaMovement}
     */
    public record YawPitch(float yaw, float pitch) { }

    /** Minecraft yaw/pitch view direction in world axes. */
    public static Vector3d lookVector(float yaw, float pitch) {
        double yawRadians = Math.toRadians(yaw);
        double pitchRadians = Math.toRadians(pitch);
        return new Vector3d(-Math.sin(yawRadians) * Math.cos(pitchRadians),
                -Math.sin(pitchRadians), Math.cos(yawRadians) * Math.cos(pitchRadians));
    }

    /** Map a view vector through the portal rotation and recover stable Minecraft yaw/pitch angles. */
    public static YawPitch mapYawPitch(PortalGeometry src, PortalGeometry dst,
                                       float yaw, float pitch, float fallbackYaw) {
        return lookAngles(rotateDirection(src, dst, lookVector(yaw, pitch)), fallbackYaw);
    }

    /** Recover Minecraft yaw/pitch from a look vector; preserve fallback yaw at the vertical pole. */
    public static YawPitch lookAngles(Vector3d look, float fallbackYaw) {
        Vector3d normalized = new Vector3d(look).normalize();
        double horizontal = Math.hypot(normalized.x, normalized.z);
        float yaw = horizontal > 1.0e-7
                ? (float) Math.toDegrees(Math.atan2(-normalized.x, normalized.z))
                : fallbackYaw;
        yaw = unwrapYawNear(fallbackYaw, yaw);
        float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, normalized.y))));
        return new YawPitch(yaw, pitch);
    }

    /** Choose the equivalent yaw nearest a stable previous yaw value. */
    public static float unwrapYawNear(float referenceYaw, float yaw) {
        float delta = (yaw - referenceYaw) % 360.0F;
        if (delta >= 180.0F) delta -= 360.0F;
        if (delta < -180.0F) delta += 360.0F;
        return referenceYaw + delta;
    }

    /** Map relative velocity through the same rigid rotation used by positions and look vectors. */
    public static Vector3d mapRelativeVelocity(PortalGeometry src, PortalGeometry dst, Vector3d relative) {
        // 只剩一次旋转。用 rotateDirection 而不是在这里另算一遍矩阵，是为了让"速度映射与位置映射
        // 共用同一个 R"这件事只有一处实现（rotationBetween）——两套旋转各说各话是这类 bug 的温床。
        return rotateDirection(src, dst, relative);
    }

    /**
     * 混合朝向门对（水平↔竖直）的水平速度系数。
     *
     * <p><b>现在是 1.0（不做衰减）。</b>历史上取 0.35 是为了"不炮弹式甩飞"，但它削掉的正是
     * 设计上要保留的那一份：地板→竖门这对门里，映射后的 {@code mapped.z} <b>就是</b>旋转后的
     * 下落速度，乘 0.35 等于把"向下动能转成竖门前方水平速度"砍掉 65%。实机复现的定量结果：
     * 入射 {@code (0.3, -0.6, 0)} 刚体旋转应得 {@code (-0.30, 0, +0.60)}（模长 0.6708），
     * 经 0.35 阻尼后只剩 {@code (-0.105, 0, +0.210)}（模长 0.2348，35%）。
     *
     * <p>实机要求是"抛物线穿过水平门时入射速度矢量按门对旋转矩阵完整保留"，所以这里改成恒等，
     * 只保留 {@link #MIXED_DOOR_MAX_HORIZONTAL_SPEED} 作为安全阀：正常跳跃/小跳的竖直速度远低于
     * 该阈值，因此正常抛物线逐位守恒。
     */
    public static final double MIXED_DOOR_HORIZONTAL_DAMPING = 1.0;

    /**
     * 混合朝向门对允许的最大出口水平速度（格/tick）。
     *
     * <p><b>从 0.32 抬到 1.5 的理由：</b>0.32（≈6.4 m/s）只比冲刺略高，换算过来是
     * {@code |vy| > 0.914} 就开始截平——而玩家从 1 格高跳下就有 0.6~0.9 格/tick、从 3 格高
     * 就有 1.5 以上，正常抛物线会被整段削掉。1.5 格/tick（≈30 m/s）高于任何"玩家自己跳出来的"
     * 抛物线，只用来挡住终端速度（3.92 格/tick）坠落、鞘翅俯冲这类极端输入，
     * 避免把出口门当弹射器。
     */
    public static final double MIXED_DOOR_MAX_HORIZONTAL_SPEED = 1.5;

    /**
     * 穿门用的相对速度映射：<b>只对混合朝向门对</b>追加水平阻尼与水平限速，
     * 其余门对逐位等同 {@link #mapRelativeVelocity}。
     *
     * <p><b>为什么只对混合门对生效：</b>墙↔墙（绕竖直轴 180°）与地板↔地板（绕水平轴 180°）的
     * 旋转都保持"竖直分量还是竖直、水平分量还在水平面内"这一直觉，映射后速度模长不变、玩家手感正常，
     * 没有任何理由动它——而且这两个路径已被测试逐位钉死，改动即回归。
     * 混合门对则是 90° 旋转：{@code R(up)} 与世界 up 不共线，跳进地板门的<b>下落速度会 1:1 变成</b>
     * 竖门的水平速度，等于凭空把重力势能转成横向动能，实机表现为被甩飞。
     * 所以判定口径直接复用 {@link PortalCrossingDetector#isHorizontalDoor}，与
     * {@link #mapViewAcross} 的混合门对判定保持同一处来源，避免两套"算不算混合"各说各话。
     *
     * <p><b>为什么保留 y 分量：</b>出口是竖直墙门时，y 就是玩家预期的"跳/落"分量，
     * 由重力积分继续接管；把它一起缩会让从地板门出来的玩家像被铅块拽住一样掉不动。
     * 只削水平分量，语义上正好是"削掉那部分由旋转凭空造出来的水平动能"，而不是削玩家真实的下落。
     *
     * <p><b>为什么需要限速而不是只阻尼：</b>阻尼是线性的，输入越大输出越大；从高空坠落砸进地板门时
     * 单靠 0.35 仍可能给出远超正常移动的水平速度，因此再加一道"等比缩到上限"的硬顶，
     * 保证出口速度落在一个玩家能理解的量级内。
     *
     * <p><b>契约：</b>非混合门对、以及输入含 NaN/非有限值时，都<b>原样返回</b>
     * {@link #mapRelativeVelocity} 的结果（同一个对象，逐位相等），不做任何重算。
     * 本方法不改变 {@link #mapRelativeVelocity} 与 {@link #mapVelocity} 的既有语义，只是多一个入口供调用方选择。
     *
     * @param relative 实体<b>相对出发侧参考系</b>的速度，单位「每 tick 格」，与 {@code Entity#getDeltaMovement()} 同制
     * @return 相对目标侧参考系的速度，可直接交给 {@code Entity#setDeltaMovement}
     */
    public static Vector3d mapRelativeVelocityForCrossing(PortalGeometry src, PortalGeometry dst,
                                                          Vector3d relative) {
        // 先走既有唯一旋转实现，保证非混合路径"逐位不变"是白拿的，而不是再抄一遍旋转公式。
        Vector3d mapped = mapRelativeVelocity(src, dst, relative);
        boolean mixed = PortalCrossingDetector.isHorizontalDoor(src)
                != PortalCrossingDetector.isHorizontalDoor(dst);
        // 非有限输入下 mapped 也是脏数据，任何缩放都无意义：直接交回 mapped，让上游按既有方式处理。
        if (!mixed
                || !Double.isFinite(relative.x)
                || !Double.isFinite(relative.y)
                || !Double.isFinite(relative.z)) {
            return mapped;
        }
        // 阻尼现在是恒等（=1.0）：入射动量按刚体旋转完整保留，只保留下面的安全阀。
        double x = mapped.x * MIXED_DOOR_HORIZONTAL_DAMPING;
        double z = mapped.z * MIXED_DOOR_HORIZONTAL_DAMPING;
        double horizontal = Math.hypot(x, z);
        if (horizontal > MIXED_DOOR_MAX_HORIZONTAL_SPEED) {
            // 等比缩：保留方向（玩家看到的仍是"朝出口前方冲"），只压模长。
            double scale = MIXED_DOOR_MAX_HORIZONTAL_SPEED / horizontal;
            x *= scale;
            z *= scale;
        }
        // y 原样取自 mapped：重力分量不参与本次削峰。
        return new Vector3d(x, mapped.y, z);
    }

    public static Quaterniond mapRotation(PortalGeometry src, PortalGeometry dst, Quaterniond q) {
        return rotationBetween(src, dst).mul(new Quaterniond(q), new Quaterniond());
    }

    /** 基底矩阵按列构造：列 0/1/2 分别是 W/H/N。 */
    private static Matrix3d basis(PortalGeometry g) {
        return new Matrix3d()
                .setColumn(0, g.axisW())
                .setColumn(1, g.axisH())
                .setColumn(2, g.normal());
    }
}
