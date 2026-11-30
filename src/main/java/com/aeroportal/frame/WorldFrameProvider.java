package com.aeroportal.frame;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.Pose;
import java.util.Optional;

/** 只有世界坐标系；子层级端点返回空（M1 的降级路径）。 */
public final class WorldFrameProvider implements PortalFrameProvider {

    @Override
    public Optional<Pose> poseOf(FrameSpace space) {
        return space instanceof FrameSpace.World ? Optional.of(Pose.IDENTITY) : Optional.empty();
    }
}
