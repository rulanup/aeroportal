package com.aeroportal.portal;

import net.minecraft.nbt.CompoundTag;
import org.joml.Vector3d;

/**
 * 门的一侧：在 {@link FrameSpace} 里的一块矩形。
 *
 * <p>{@code localOrigin} 是相对该坐标系原点的位置；{@code axisW}/{@code axisH} 也在该坐标系内。
 */
public record PortalEndpoint(FrameSpace space, Vector3d localOrigin, Vector3d axisW, Vector3d axisH,
                             double width, double height) {

    public PortalEndpoint {
        localOrigin = new Vector3d(localOrigin);
        axisW = new Vector3d(axisW);
        axisH = new Vector3d(axisH);
    }

    public static PortalEndpoint world(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height) {
        return new PortalEndpoint(FrameSpace.World.INSTANCE, origin, axisW, axisH, width, height);
    }

    public static PortalEndpoint onSubLevel(java.util.UUID id, Vector3d origin, Vector3d axisW, Vector3d axisH,
                                            double width, double height) {
        return new PortalEndpoint(new FrameSpace.SubLevel(id), origin, axisW, axisH, width, height);
    }

    /** 解析成世界几何。坐标系缺失时按恒等姿态处理（M1 的降级路径）。 */
    public PortalGeometry resolve(PortalFrameProvider provider) {
        Pose pose = provider.poseOf(space).orElse(Pose.IDENTITY);
        return new PortalGeometry(pose.transform(localOrigin), pose.rotate(axisW), pose.rotate(axisH), width, height);
    }

    /**
     * 严格解析：子层级姿态缺失时返回 empty，而不是把局部 plot 坐标当世界坐标。
     *
     * <p>传送/渲染必须使用这个入口。{@link #resolve} 的恒等降级只适用于 World 端点
     * 或无 Sable 的历史兼容路径；对 SubLevel 静默降级会把几百万格的 plot 坐标直接
     * 交给 {@code teleportTo}，实机表现为玩家被扔进远端虚空。
     */
    public java.util.Optional<PortalGeometry> resolveOrEmpty(PortalFrameProvider provider) {
        // World 端点的恒等姿态是定义，不依赖 provider 是否返回 Pose。
        if (space instanceof FrameSpace.World) {
            return java.util.Optional.of(new PortalGeometry(new Vector3d(localOrigin),
                    new Vector3d(axisW), new Vector3d(axisH), width, height));
        }
        if (provider == null) {
            return java.util.Optional.empty();
        }
        java.util.Optional<Pose> pose = provider.poseOf(space);
        if (pose.isEmpty()) {
            return java.util.Optional.empty();
        }
        Pose resolved = pose.get();
        return java.util.Optional.of(new PortalGeometry(resolved.transform(localOrigin),
                resolved.rotate(axisW), resolved.rotate(axisH), width, height));
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        if (space instanceof FrameSpace.SubLevel sl) {
            tag.putString("space", "sublevel");
            tag.putUUID("subLevelId", sl.id());
        } else {
            tag.putString("space", "world");
        }
        tag.putDouble("ox", localOrigin.x);
        tag.putDouble("oy", localOrigin.y);
        tag.putDouble("oz", localOrigin.z);
        tag.putDouble("wx", axisW.x);
        tag.putDouble("wy", axisW.y);
        tag.putDouble("wz", axisW.z);
        tag.putDouble("hx", axisH.x);
        tag.putDouble("hy", axisH.y);
        tag.putDouble("hz", axisH.z);
        tag.putDouble("width", width);
        tag.putDouble("height", height);
        return tag;
    }

    public static PortalEndpoint fromTag(CompoundTag tag) {
        FrameSpace space = "sublevel".equals(tag.getString("space"))
                ? new FrameSpace.SubLevel(tag.getUUID("subLevelId"))
                : FrameSpace.World.INSTANCE;
        return new PortalEndpoint(space,
                new Vector3d(tag.getDouble("ox"), tag.getDouble("oy"), tag.getDouble("oz")),
                new Vector3d(tag.getDouble("wx"), tag.getDouble("wy"), tag.getDouble("wz")),
                new Vector3d(tag.getDouble("hx"), tag.getDouble("hy"), tag.getDouble("hz")),
                tag.getDouble("width"), tag.getDouble("height"));
    }
}
