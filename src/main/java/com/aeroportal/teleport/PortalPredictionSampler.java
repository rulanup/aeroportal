package com.aeroportal.teleport;

import com.aeroportal.portal.*;
import java.util.Optional;
import org.joml.Vector3d;

/** Per-door continuity, shared by simulation and render observations through separate instances. */
public final class PortalPredictionSampler {
    public record Sample(Vector3d feet, Pose pose, double time) {
        public Sample { feet = new Vector3d(feet); pose = new Pose(pose.position(), pose.rotation()); }
        @Override public Vector3d feet() { return new Vector3d(feet); }
        @Override public Pose pose() { return new Pose(pose.position(), pose.rotation()); }
    }
    public record Sweep(Sample previous, Sample current, PortalCrossingDetector.Crossing crossing) { }
    private Sample previous;
    private double lastObservedTime = Double.NaN;

    public Optional<Sweep> observe(PortalEndpoint door, Sample current, double width, double height, boolean enabled) {
        return observe(door,current,width,height,0.0,enabled);
    }
    private double previousEyeHeight = Double.NaN;
    public Optional<Sweep> observe(PortalEndpoint door, Sample current, double width, double height,
                                    double eyeHeight, boolean enabled) {
        Pose currentPose = current.pose;
        return observeResolved(door, door.resolve(space -> Optional.of(currentPose)),
                current, width, height, eyeHeight, enabled);
    }

    /** 包级复用入口：调用方每 tick 每侧只解析一次当前门面几何供该侧所有实体共享（眼睛高度 0 的传送采样路径）。 */
    Optional<Sweep> observe(PortalEndpoint door, PortalGeometry currentDoor, Sample current,
                            double width, double height, boolean enabled) {
        return observeResolved(door, currentDoor, current, width, height, 0.0, enabled);
    }

    private Optional<Sweep> observeResolved(PortalEndpoint door, PortalGeometry nowDoor, Sample current,
                                            double width, double height, double eyeHeight, boolean enabled) {
        if (eyeHeight != previousEyeHeight) { clear(); previousEyeHeight=eyeHeight; }
        // 同一外层类内直接读 record 私有字段，避免访问器每次 new Vector3d / new Pose 防御拷贝；公开访问器契约不变。
        if (!finite(current.feet) || !Double.isFinite(current.time)) { clear(); return Optional.empty(); }
        Sample before = previous;
        double currentTime = current.time;
        double observedGap = currentTime - lastObservedTime;
        if (currentTime == lastObservedTime) return Optional.empty();
        lastObservedTime = currentTime;
        if (!enabled || before == null || !(observedGap > 0.0) || observedGap > 1.000001
                || currentTime - before.time > 3.000001
                || before.feet.distance(current.feet) > PortalTeleportService.MAX_CONTINUOUS_STEP * Math.max(1.0,currentTime-before.time)) {
            previous = current;
            return Optional.empty();
        }
        Pose beforePose = before.pose;
        Pose currentPose = current.pose;
        // 门在两次采样之间未动（或 World 恒等坐标系）时 beforeDoor 与 nowDoor 逐值相同，复用免第二次 resolve。
        PortalGeometry beforeDoor = beforePose.equals(currentPose)
                ? nowDoor : door.resolve(space -> Optional.of(beforePose));
        // 水平门（法向竖直）的穿越锚点是脚：眼位平面守卫在这里既没有意义，又会在"脚压在平面上"
        // 时把 previous 冻住，使接触判据永远看不到"进入前"的样本。竖直墙门保持原语义不变。
        if (!PortalCrossingDetector.isHorizontalDoor(nowDoor)) {
            double d0 = beforeDoor.signedDistance(new Vector3d(before.feet).add(0,eyeHeight,0));
            double d1 = nowDoor.signedDistance(new Vector3d(current.feet).add(0,eyeHeight,0));
            if (Math.abs(d1) <= 1e-7 && Math.abs(d0) > 1e-7) {
                // Preserve the whole nonzero-side observation, including its old pose/time.
                // lastObservedTime alone tracks that the intervening plane observation was continuous.
                return Optional.empty();
            }
        }
        previous = current;
        return PortalCrossingDetector.detectEyeApertureCrossing(beforeDoor,nowDoor,
                before.feet,current.feet,eyeHeight,width,height).map(hit -> new Sweep(before,current,hit));
    }
    private static boolean finite(Vector3d v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }
    /** Defensive diagnostic snapshot of the anchor the next sweep will actually use. */
    public Optional<Sample> previousSample() {
        return previous == null ? Optional.empty() : Optional.of(new Sample(previous.feet(), previous.pose(), previous.time()));
    }

    public void clear() { previous = null; lastObservedTime = Double.NaN; }
}
