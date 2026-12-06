package com.aeroportal.portal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3d;

/**
 * 闭合黑曜石门框泛洪扫描器（参考 Immersive Portals {@code NetherPortalGeneration} / {@code BlockPortalShape}）。
 *
 * <p>从玩家右键的黑曜石方块出发，在相邻空气腔内沿三个正交平面尝试扫描闭合矩形内孔：
 * <ul>
 *   <li>内部空腔满足整数矩形且可通行（空气/可替换方块）；</li>
 *   <li>四条内孔边缘紧贴黑曜石方块；</li>
 *   <li>生成严格居中于 1 格厚黑曜石方框正中心（法向坐标 {@code nCoord + 0.5}）、宽高对齐整数内孔边界的
 *       {@link PortalDoorGeometry}，消除方块边缘偏移与单向视角漏渲染。</li>
 * </ul>
 */
public final class ObsidianFrameScanner {

    public static final int MIN_VERTICAL_WIDTH = 1;
    public static final int MIN_VERTICAL_HEIGHT = 2;
    public static final int MIN_HORIZONTAL_SPAN = 1;
    public static final int MAX_FRAME_SPAN = 21;

    @FunctionalInterface
    public interface BlockClassifier {
        boolean isFrame(BlockPos pos);

        default boolean isOpen(BlockPos pos) {
            return !isFrame(pos);
        }
    }

    public interface FullClassifier extends BlockClassifier {
        @Override
        boolean isOpen(BlockPos pos);
    }

    public record FrameMatch(PortalDoorGeometry door, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    }

    private ObsidianFrameScanner() {
    }

    /** 从世界中指定黑曜石方块与点击面扫描闭合门框。 */
    public static Optional<FrameMatch> scan(BlockGetter level,
                                            ResourceKey<Level> dimension,
                                            BlockPos clickedPos,
                                            Direction clickedFace,
                                            Vector3d playerPos,
                                            Vector3d lookDir) {
        if (level == null || dimension == null || clickedPos == null) {
            return Optional.empty();
        }
        if (!level.getBlockState(clickedPos).is(Blocks.OBSIDIAN)) {
            return Optional.empty();
        }
        FullClassifier classifier = new FullClassifier() {
            @Override
            public boolean isFrame(BlockPos pos) {
                return level.getBlockState(pos).is(Blocks.OBSIDIAN);
            }

            @Override
            public boolean isOpen(BlockPos pos) {
                BlockState state = level.getBlockState(pos);
                return !state.is(Blocks.OBSIDIAN) && (state.isAir() || state.canBeReplaced());
            }
        };
        return scan(classifier, dimension, clickedPos, clickedFace, playerPos, lookDir);
    }

    /** 纯函数扫描入口：供单测脱离注册表直接验证矩形扫描与整数内孔对齐。 */
    public static Optional<FrameMatch> scan(FullClassifier classifier,
                                            ResourceKey<Level> dimension,
                                            BlockPos clickedPos,
                                            Direction clickedFace,
                                            Vector3d playerPos,
                                            Vector3d lookDir) {
        if (classifier == null || dimension == null || clickedPos == null || !classifier.isFrame(clickedPos)) {
            return Optional.empty();
        }

        List<BlockPos> seeds = new ArrayList<>(6);
        if (clickedFace != null) {
            BlockPos primary = clickedPos.relative(clickedFace);
            if (classifier.isOpen(primary)) {
                seeds.add(primary);
            }
        }
        List<Direction> remaining = new ArrayList<>();
        for (Direction dir : Direction.values()) {
            if (dir != clickedFace) {
                remaining.add(dir);
            }
        }
        if (lookDir != null && lookDir.lengthSquared() > 1e-6) {
            remaining.sort(Comparator.comparingDouble(
                    d -> -(d.getStepX() * lookDir.x + d.getStepY() * lookDir.y + d.getStepZ() * lookDir.z)));
        }
        for (Direction dir : remaining) {
            BlockPos candidate = clickedPos.relative(dir);
            if (classifier.isOpen(candidate)) {
                seeds.add(candidate);
            }
        }
        if (seeds.isEmpty()) {
            return Optional.empty();
        }

        List<Direction.Axis> axisOrder = orderedAxes(clickedFace, lookDir);
        for (BlockPos seed : seeds) {
            for (Direction.Axis normalAxis : axisOrder) {
                Optional<FrameMatch> match = tryScanPlane(
                        classifier, dimension, clickedPos, seed, normalAxis, playerPos);
                if (match.isPresent()) {
                    return match;
                }
            }
        }
        return Optional.empty();
    }

    private static List<Direction.Axis> orderedAxes(Direction clickedFace, Vector3d lookDir) {
        List<Direction.Axis> axes = new ArrayList<>(3);
        if (lookDir != null && lookDir.lengthSquared() > 1e-6) {
            double ax = Math.abs(lookDir.x);
            double ay = Math.abs(lookDir.y);
            double az = Math.abs(lookDir.z);
            if (ay > 0.85 && clickedFace != null && clickedFace.getAxis() == Direction.Axis.Y) {
                axes.add(Direction.Axis.Y);
            }
            if (az >= ax) {
                if (!axes.contains(Direction.Axis.Z)) axes.add(Direction.Axis.Z);
                if (!axes.contains(Direction.Axis.X)) axes.add(Direction.Axis.X);
            } else {
                if (!axes.contains(Direction.Axis.X)) axes.add(Direction.Axis.X);
                if (!axes.contains(Direction.Axis.Z)) axes.add(Direction.Axis.Z);
            }
            if (!axes.contains(Direction.Axis.Y)) {
                axes.add(Direction.Axis.Y);
            }
            return axes;
        }
        axes.add(Direction.Axis.Z);
        axes.add(Direction.Axis.X);
        axes.add(Direction.Axis.Y);
        return axes;
    }

    private static Optional<FrameMatch> tryScanPlane(FullClassifier classifier,
                                                     ResourceKey<Level> dimension,
                                                     BlockPos clickedPos,
                                                     BlockPos seed,
                                                     Direction.Axis normalAxis,
                                                     Vector3d playerPos) {
        Direction.Axis uAxis;
        Direction.Axis vAxis;
        switch (normalAxis) {
            case Z -> {
                uAxis = Direction.Axis.X;
                vAxis = Direction.Axis.Y;
            }
            case X -> {
                uAxis = Direction.Axis.Z;
                vAxis = Direction.Axis.Y;
            }
            case Y -> {
                uAxis = Direction.Axis.X;
                vAxis = Direction.Axis.Z;
            }
            default -> {
                return Optional.empty();
            }
        }

        int nCoord = seed.get(normalAxis);
        if (clickedPos.get(normalAxis) != nCoord) {
            return Optional.empty();
        }

        int seedU = seed.get(uAxis);
        int seedV = seed.get(vAxis);

        Integer minU = scanToBorder(classifier, normalAxis, nCoord, uAxis, seedU, vAxis, seedV, -1);
        Integer maxU = scanToBorder(classifier, normalAxis, nCoord, uAxis, seedU, vAxis, seedV, +1);
        Integer minV = scanToBorder(classifier, normalAxis, nCoord, vAxis, seedV, uAxis, seedU, -1);
        Integer maxV = scanToBorder(classifier, normalAxis, nCoord, vAxis, seedV, uAxis, seedU, +1);
        if (minU == null || maxU == null || minV == null || maxV == null) {
            return Optional.empty();
        }

        int width = maxU - minU + 1;
        int height = maxV - minV + 1;
        int minH = normalAxis == Direction.Axis.Y ? MIN_HORIZONTAL_SPAN : MIN_VERTICAL_HEIGHT;
        if (width < MIN_VERTICAL_WIDTH || width > MAX_FRAME_SPAN || height < minH || height > MAX_FRAME_SPAN) {
            return Optional.empty();
        }

        // 确保被点击的黑曜石属于这个闭合门框外圈（含 4 个可选外角）
        int clickU = clickedPos.get(uAxis);
        int clickV = clickedPos.get(vAxis);
        boolean onOuterBox = clickU >= minU - 1 && clickU <= maxU + 1 && clickV >= minV - 1 && clickV <= maxV + 1;
        boolean insideHole = clickU >= minU && clickU <= maxU && clickV >= minV && clickV <= maxV;
        if (!onOuterBox || insideHole) {
            return Optional.empty();
        }

        // 校验内部矩形全为可通行空腔
        for (int u = minU; u <= maxU; u++) {
            for (int v = minV; v <= maxV; v++) {
                if (!classifier.isOpen(at(normalAxis, nCoord, uAxis, u, vAxis, v))) {
                    return Optional.empty();
                }
            }
        }

        // 校验四条门框边全为黑曜石
        for (int v = minV; v <= maxV; v++) {
            if (!classifier.isFrame(at(normalAxis, nCoord, uAxis, minU - 1, vAxis, v))
                    || !classifier.isFrame(at(normalAxis, nCoord, uAxis, maxU + 1, vAxis, v))) {
                return Optional.empty();
            }
        }
        for (int u = minU; u <= maxU; u++) {
            if (!classifier.isFrame(at(normalAxis, nCoord, uAxis, u, vAxis, minV - 1))
                    || !classifier.isFrame(at(normalAxis, nCoord, uAxis, u, vAxis, maxV + 1))) {
                return Optional.empty();
            }
        }

        PortalDoorGeometry door = buildCenteredGeometry(
                dimension, normalAxis, nCoord, uAxis, minU, maxU, vAxis, minV, maxV, playerPos);
        int minX = Math.min(at(normalAxis, nCoord, uAxis, minU, vAxis, minV).getX(),
                at(normalAxis, nCoord, uAxis, maxU, vAxis, maxV).getX());
        int minY = Math.min(at(normalAxis, nCoord, uAxis, minU, vAxis, minV).getY(),
                at(normalAxis, nCoord, uAxis, maxU, vAxis, maxV).getY());
        int minZ = Math.min(at(normalAxis, nCoord, uAxis, minU, vAxis, minV).getZ(),
                at(normalAxis, nCoord, uAxis, maxU, vAxis, maxV).getZ());
        int maxX = minX + (normalAxis == Direction.Axis.X ? 0 : width - 1);
        int maxY = minY + (normalAxis == Direction.Axis.Y ? 0 : height - 1);
        int maxZ = minZ + (normalAxis == Direction.Axis.Z ? 0 : (normalAxis == Direction.Axis.X ? width - 1 : height - 1));
        return Optional.of(new FrameMatch(door, minX, minY, minZ, maxX, maxY, maxZ));
    }

    private static Integer scanToBorder(FullClassifier classifier,
                                        Direction.Axis normalAxis, int nCoord,
                                        Direction.Axis scanAxis, int startScan,
                                        Direction.Axis fixedAxis, int fixedCoord,
                                        int step) {
        int current = startScan;
        for (int dist = 0; dist <= MAX_FRAME_SPAN; dist++) {
            BlockPos next = at(normalAxis, nCoord, scanAxis, current + step, fixedAxis, fixedCoord);
            if (classifier.isFrame(next)) {
                return current;
            }
            if (!classifier.isOpen(next)) {
                return null;
            }
            current += step;
        }
        return null;
    }

    private static BlockPos at(Direction.Axis normalAxis, int nVal,
                               Direction.Axis uAxis, int uVal,
                               Direction.Axis vAxis, int vVal) {
        int x = 0;
        int y = 0;
        int z = 0;
        switch (normalAxis) {
            case X -> x = nVal;
            case Y -> y = nVal;
            case Z -> z = nVal;
        }
        switch (uAxis) {
            case X -> x = uVal;
            case Y -> y = uVal;
            case Z -> z = uVal;
        }
        switch (vAxis) {
            case X -> x = vVal;
            case Y -> y = vVal;
            case Z -> z = vVal;
        }
        return new BlockPos(x, y, z);
    }

    private static PortalDoorGeometry buildCenteredGeometry(ResourceKey<Level> dimension,
                                                            Direction.Axis normalAxis, int nCoord,
                                                            Direction.Axis uAxis, int minU, int maxU,
                                                            Direction.Axis vAxis, int minV, int maxV,
                                                            Vector3d playerPos) {
        double width = (double) (maxU - minU + 1);
        double height = (double) (maxV - minV + 1);
        // 竖直墙门：门面落在 1 格厚门框的正中心（nCoord + 0.5），两侧各占 [-0.5, +0.5]，
        // 与正反双面自适应渲染配合。
        //
        // 水平门（法向竖直）：中心面会把门面埋进方块层内部半格。地板门的可行走面是
        // 该层<b>顶面</b>（nCoord + 1），天花板门的接近面是<b>底面</b>（nCoord）——
        // 用中心面时玩家站在地板上脚位恒比平面高 0.5 格，永远够不到平面。
        // 实机证据（2026-12-06 10:59）：门面 -59.5、黑曜石层顶面 -59.0、玩家脚位 -59.0，
        // 511 个采样 signedDistance 恒为 +0.5、crossing 恒为 false。
        double planeCoord;
        if (normalAxis == Direction.Axis.Y) {
            boolean upperFace = playerPos == null || playerPos.y >= nCoord + 0.5;
            planeCoord = upperFace ? nCoord + 1.0 : nCoord;
        } else {
            planeCoord = nCoord + 0.5;
        }

        Vector3d origin;
        Vector3d axisW;
        Vector3d axisH;
        switch (normalAxis) {
            case Z -> {
                origin = new Vector3d(minU, minV, planeCoord);
                axisW = new Vector3d(1.0, 0.0, 0.0);
                axisH = new Vector3d(0.0, 1.0, 0.0);
            }
            case X -> {
                origin = new Vector3d(planeCoord, minV, minU + width);
                axisW = new Vector3d(0.0, 0.0, -1.0);
                axisH = new Vector3d(0.0, 1.0, 0.0);
            }
            case Y -> {
                origin = new Vector3d(minU, planeCoord, minV + height);
                axisW = new Vector3d(1.0, 0.0, 0.0);
                axisH = new Vector3d(0.0, 0.0, -1.0);
            }
            default -> throw new IllegalStateException("Unexpected axis: " + normalAxis);
        }

        Vector3d normal = new Vector3d(axisW).cross(axisH).normalize();
        Vector3d center = new Vector3d(origin).fma(width * 0.5, axisW).fma(height * 0.5, axisH);
        if (playerPos != null && normal.dot(new Vector3d(playerPos).sub(center)) < 0.0) {
            origin = new Vector3d(origin).fma(width, axisW);
            axisW.negate();
        }

        BlockPos minFramePos = at(normalAxis, nCoord, uAxis, minU - 1, vAxis, minV - 1);
        BlockPos maxFramePos = at(normalAxis, nCoord, uAxis, maxU + 1, vAxis, maxV + 1);
        return new PortalDoorGeometry(dimension, minFramePos, maxFramePos, origin, axisW, axisH, width, height);
    }
}
