package com.aeroportal.portal;

import java.util.Optional;

/**
 * 把 {@link FrameSpace} 解析成世界姿态。
 *
 * <p>M1 只有世界坐标系（恒等姿态）。M2 会在这里接入 Sable 的 {@code SubLevel.logicalPose()}。
 * 找不到姿态时返回 {@link Optional#empty()}，调用方按恒等处理。
 */
public interface PortalFrameProvider {

    Optional<Pose> poseOf(FrameSpace space);
}
