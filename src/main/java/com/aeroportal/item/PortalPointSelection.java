package com.aeroportal.item;

import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.portal.DoorPlane;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalLinkBuilder;
import com.aeroportal.portal.PortalPlaneMath;
import net.minecraft.ChatFormatting;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 自由点建门的服务端状态机：不依赖门框方块，也不依赖"竖直平面"。
 *
 * <h2>三次点击</h2>
 * <pre>
 * 第 1 点 → 记下这个点（这一侧相当于"左下"）
 * 第 2 点 → 与第 1 点一起定出宽、以及门面所在的平面（法向取玩家此刻的视线，理由见 PortalPlaneMath）
 * 第 3 点 → 只定高度（沿 axisH 投影）
 * </pre>
 *
 * <h2>为什么服务端不自己算命中点</h2>
 * <p>命中点来自客户端射线（见 {@code PortalSelectPointPayload} 的注释）：右键空气时服务端根本
 * 不知道准星指向哪儿。所以这里只做「信任但有边界」的校验：
 * 距离离谱的点直接丢弃（正常一次点击不会超过交互距离太多），
 * 至于"这个点合不合法"（尺寸、视线平行等）由 {@link PortalPlaneMath} 判定并给出原因。
 *
 * <h2>为什么这里要自己发提示、而不是返回一个结果让调用方发</h2>
 * <p>调用方是网络包处理器，它没有"交互结果"这个概念（不经过原版的
 * {@code InteractionResult} 流程）。把提示与状态推进放在一起，网络包那边就只剩三行转发，
 * 不会出现"某条失败分支忘了告诉玩家"的静默失败。
 */
public final class PortalPointSelection {

    /**
     * 单次点击到玩家眼睛的最大距离（格）。
     *
     * <p>交互距离是 5 格左右（创造模式 5、生存 4.5），自由点还会落在"射线尽头"，
     * 所以留出余量到 32。这一条不是安全边界（客户端本来就是自己算完发过来的），
     * 而是坏包与旧版本客户端的兜底：真收到一个十万格外的点，几何会大得离谱。
     */
    private static final double MAX_CLICK_DISTANCE = 32.0;

    /** 两个点近到这个程度就当作同一个点：连按两下或预测重放不该被算成两步。 */
    private static final double SAME_POINT = 1.0e-3;

    private PortalPointSelection() {
    }

    /** 处理一次"选点"（非确认）。 */
    public static void selectPoint(ServerPlayer player, ItemStack stack, Vector3d point) {
        Vec3 eye = player.getEyePosition();
        double distanceSq = new Vector3d(eye.x, eye.y, eye.z).distanceSquared(point);
        if (!(distanceSq <= MAX_CLICK_DISTANCE * MAX_CLICK_DISTANCE)) {
            AnchorPulsePayload.reject(player, stack);
            // 静默丢弃：这不是玩家能理解的操作错误，提示只会让人困惑；
            // 但也不能当它没发生——日志里留一条，排查"点了没反应"时有据可查
            com.aeroportal.AeroPortals.LOGGER.warn(
                    "{} dropped a portal point {} for {}: too far from the player",
                    com.aeroportal.AeroPortals.MODID, point, player.getGameProfile().getName());
            return;
        }

        PortalConnectorState state = PortalConnectorItem.stateOf(stack);
        ResourceKey<Level> dimension = player.level().dimension();
        PortalConnectorState.PendingSide pending = state.pending();

        // 换了维度：这一侧的点必须重来。已完成的门保留——跨维度配对正是靠它。
        if (pending != null && !dimension.equals(pending.dimension())) {
            pending = null;
        }

        if (pending == null || (pending.firstPoint() == null && pending.plane() == null)) {
            // 本侧还没有任何点：这一下是第 1 点。
            // withPending 会顺手清掉门框路径的角点（一次选段只能属于一种模式）。
            PortalConnectorItem.setState(stack, state.withPending(
                    new PortalConnectorState.PendingSide(dimension, point, null)));
            PortalLinkBuilder.tell(player, ChatFormatting.YELLOW, "message.aeroportal.point.first",
                    coordinates(point));
            return;
        }

        if (pending.plane() == null) {
            Vector3d first = pending.firstPoint();
            if (first == null) {
                // 理论上到不了（上面的分支已经处理），但坏数据不该走到 NullPointerException
                PortalConnectorItem.setState(stack, state.withPending(
                        new PortalConnectorState.PendingSide(dimension, point, null)));
                PortalLinkBuilder.tell(player, ChatFormatting.YELLOW, "message.aeroportal.point.first",
                        coordinates(point));
                return;
            }
            if (first.distance(point) < SAME_POINT) {
                AnchorPulsePayload.reject(player, stack);
                // 同一个点被点了两次（手抖、或者 startPrediction 重放了一次包）：
                // 不推进状态，只提醒。直接报"宽度不合法"会让玩家以为是自己尺寸算错了。
                PortalLinkBuilder.tell(player, ChatFormatting.RED, "message.aeroportal.point.same");
                return;
            }
            // 平面在"第二次点击"这一刻定下：此刻玩家正对着想建的那面，视线方向才有意义。
            // 放到第三点才取视线会把墙算成地板（点上方时玩家必然抬头）。
            // 但当玩家正对竖直墙面点击门框底部两个水平角点时（俯仰角在 ±45° 内且两点等高），
            // 眼睛高于地面会产生约 20~35° 俯角；若直接把带 Y 分量的视线当法向会让整扇门向后斜仰切进门框顶梁。
            // 因此水平墙边在合理平视范围内先把视线投影到水平面，保持轴竖直；低头看地面/斜点仍走完整 3D 推导。
            Vec3 look = player.getLookAngle();
            Vector3d adjustedLook = resolveWallAwareLook(
                    first, point, new Vector3d(look.x, look.y, look.z));
            PortalPlaneMath.Attempt attempt = PortalPlaneMath.fromTwoPointsDetailed(
                    first, point, adjustedLook);
            if (!attempt.ok()) {
                // 失败保留第 1 点：玩家换个位置/角度再点第二下即可，不需要从头来
                tellReject(player, stack, attempt.reason());
                return;
            }
            DoorPlane plane = attempt.plane();
            PortalConnectorItem.setState(stack, state.withPending(pending.withPlane(plane)));
            PortalLinkBuilder.tell(player, ChatFormatting.YELLOW, "message.aeroportal.point.second",
                    PortalPlaneMath.format(plane.width()));
            return;
        }

        PortalPlaneMath.Attempt attempt = PortalPlaneMath.withTopPointDetailed(pending.plane(), point);
        if (!attempt.ok()) {
            tellReject(player, stack, attempt.reason());
            return;
        }
        DoorPlane plane = attempt.plane();
        PortalDoorGeometry door = PortalDoorGeometry.fromPlane(dimension, plane);
        // 自由三点路径无需任何黑曜石框架即可建门；第 1 扇锁定为门 A，第 2 扇直接自动双向配对（含同维）。
        PortalLinkBuilder.recordFramelessDoor(player.getServer(), player, stack, state, door);
    }

    /** 平面锁定两点拉框第 1 步：锁定起点与点击表面法向量。 */
    public static void startDrag(ServerPlayer player, ItemStack stack, Vector3d firstPoint, Vector3d lockedNormal) {
        Vec3 eye = player.getEyePosition();
        if (!(new Vector3d(eye.x, eye.y, eye.z).distanceSquared(firstPoint) <= MAX_CLICK_DISTANCE * MAX_CLICK_DISTANCE)) {
            AnchorPulsePayload.reject(player, stack);
            return;
        }
        if (lockedNormal == null || lockedNormal.lengthSquared() < 1.0e-6) {
            AnchorPulsePayload.reject(player, stack);
            return;
        }
        Vector3d unitNormal = new Vector3d(lockedNormal).normalize();
        PortalConnectorState state = PortalConnectorItem.stateOf(stack);
        ResourceKey<Level> dimension = player.level().dimension();
        PortalConnectorItem.setState(stack, state.withPending(
                new PortalConnectorState.PendingSide(dimension, firstPoint, null, unitNormal)));
        PortalLinkBuilder.tellActionBar(player, ChatFormatting.YELLOW,
                "message.aeroportal.drag.started", coordinates(firstPoint));
    }

    /** 平面锁定两点拉框第 2 步：在锁定平面内按对角两点生成共面门面并推进连接器状态。 */
    public static void commitDrag(ServerPlayer player, ItemStack stack, Vector3d secondPoint) {
        Vec3 eye = player.getEyePosition();
        if (!(new Vector3d(eye.x, eye.y, eye.z).distanceSquared(secondPoint) <= 64.0 * 64.0)) {
            AnchorPulsePayload.reject(player, stack);
            return;
        }
        PortalConnectorState state = PortalConnectorItem.stateOf(stack);
        ResourceKey<Level> dimension = player.level().dimension();
        PortalConnectorState.PendingSide pending = state.pending();
        if (pending == null || !dimension.equals(pending.dimension()) || !pending.hasLockedDrag()) {
            // 若旧状态没有锁定法向，退回标准选点流程
            selectPoint(player, stack, secondPoint);
            return;
        }
        if (pending.firstPoint().distance(secondPoint) < SAME_POINT) {
            AnchorPulsePayload.reject(player, stack);
            PortalLinkBuilder.tellActionBar(player, ChatFormatting.RED, "message.aeroportal.point.same");
            return;
        }
        PortalPlaneMath.Attempt attempt = PortalPlaneMath.fromDiagonalOnPlane(
                pending.firstPoint(), secondPoint, pending.normal());
        if (!attempt.ok()) {
            tellReject(player, stack, attempt.reason());
            return;
        }
        DoorPlane plane = attempt.plane();
        PortalDoorGeometry door = PortalDoorGeometry.fromPlane(dimension, plane);
        PortalLinkBuilder.recordFramelessDoor(player.getServer(), player, stack, state, door);
    }

    /** 把失败原因翻译成玩家的操作提示。 */
    private static void tellReject(ServerPlayer player, ItemStack stack, PortalPlaneMath.Reason reason) {
        AnchorPulsePayload.reject(player, stack);
        // 失败时 Attempt 里没有门面（plane == null），所以这里不敢打印"你算出来的尺寸是 X"，
        // 只报允许范围——那才是玩家接下来真正需要的信息。
        switch (reason) {
            case POINTS_TOO_CLOSE -> PortalLinkBuilder.tell(player, ChatFormatting.RED,
                    "message.aeroportal.point.too_close");
            case GAZE_PARALLEL_TO_LINE -> PortalLinkBuilder.tell(player, ChatFormatting.RED,
                    "message.aeroportal.point.parallel");
            case WIDTH_OUT_OF_RANGE -> PortalLinkBuilder.tell(player, ChatFormatting.RED,
                    "message.aeroportal.point.width_out_of_range",
                    PortalPlaneMath.format(PortalPlaneMath.MIN_SPAN),
                    PortalPlaneMath.format(PortalPlaneMath.MAX_SPAN));
            case HEIGHT_OUT_OF_RANGE -> PortalLinkBuilder.tell(player, ChatFormatting.RED,
                    "message.aeroportal.point.height_out_of_range",
                    PortalPlaneMath.format(PortalPlaneMath.MIN_SPAN),
                    PortalPlaneMath.format(PortalPlaneMath.MAX_SPAN));
            case TOP_NOT_ABOVE_LINE -> PortalLinkBuilder.tell(player, ChatFormatting.RED,
                    "message.aeroportal.point.top_not_above");
            case OK -> {
                // 成功不该走到这里；真走到了说明调用方漏判，别静默吞掉
                com.aeroportal.AeroPortals.LOGGER.warn("{} rejected a valid door plane", com.aeroportal.AeroPortals.MODID);
            }
        }
    }

    /**
     * 当两点近似水平且视线未超过 ±45° 仰俯角时，将视线压平为纯水平方向，
     * 避免玩家低头点地面角点时将竖直门框算成向后倾斜的斜面。
     */
    public static Vector3d resolveWallAwareLook(Vector3d first, Vector3d second, Vector3d rawLook) {
        if (first == null || second == null || rawLook == null) {
            return rawLook == null ? new Vector3d() : new Vector3d(rawLook);
        }
        if (Math.abs(second.y - first.y) <= 1.0e-4 && Math.abs(rawLook.y) < 0.70710678) {
            Vector3d horiz = new Vector3d(rawLook.x, 0.0, rawLook.z);
            double horizLenSq = horiz.lengthSquared();
            Vector3d edge = new Vector3d(second).sub(first);
            double edgeLenSq = edge.lengthSquared();
            if (horizLenSq > 1.0e-6 && edgeLenSq > 1.0e-6) {
                horiz.div(Math.sqrt(horizLenSq));
                edge.div(Math.sqrt(edgeLenSq));
                Vector3d perp = new Vector3d(horiz).fma(-horiz.dot(edge), edge);
                if (perp.lengthSquared() > 1.0e-6) {
                    return horiz;
                }
            }
        }
        return new Vector3d(rawLook);
    }

    /** 聊天里给人看的坐标：半格对齐后仍可能是 .5，所以不取整。 */
    private static String coordinates(Vector3d point) {
        return "(" + PortalPlaneMath.format(point.x) + ", "
                + PortalPlaneMath.format(point.y) + ", "
                + PortalPlaneMath.format(point.z) + ")";
    }
}
