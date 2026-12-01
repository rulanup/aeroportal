package com.aeroportal.frame;

import com.aeroportal.compat.SableCompat;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.Pose;
import java.util.Optional;

/**
 * 世界坐标系恒等；子层级端点交给 {@link SableCompat}。
 *
 * <p>没装 Sable 时 {@code poseOfSubLevel} 返回 empty，调用方按恒等姿态降级——
 * 于是"船载门"在缺少依赖时不会崩，只是不会跟着船动。这样上层不需要为依赖是否在场写分支。
 */
public final class WorldFrameProvider implements PortalFrameProvider {

    @Override
    public Optional<Pose> poseOf(FrameSpace space) {
        if (space instanceof FrameSpace.World) {
            return Optional.of(Pose.IDENTITY);
        }
        if (space instanceof FrameSpace.SubLevel subLevel) {
            return SableCompat.poseOfSubLevel(subLevel.id());
        }
        return Optional.empty();
    }
}
