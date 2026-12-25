package com.aeroportal.teleport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import java.util.Optional;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 钉住 PortalPredictionSampler 预解析 nowDoor 包级重载与公开 observe 的逐值等价性，
 * 以及内部字段直读不破坏公开 Sample 防御拷贝契约。纯 JOML/门几何，无 Minecraft 类加载。
 */
class Agent5PortalPredictionSamplerTest {

    private static void assertEquivalentOptional(Optional<PortalPredictionSampler.Sweep> expected,
                                                 Optional<PortalPredictionSampler.Sweep> actual) {
        assertEquals(expected.isPresent(), actual.isPresent(), "sweep 是否存在必须一致");
        if (expected.isPresent()) {
            assertEquals(expected.get().crossing().t(), actual.get().crossing().t(), 0.0, "t 必须逐值一致");
            assertEquals(expected.get().crossing().point().x, actual.get().crossing().point().x, 0.0);
            assertEquals(expected.get().crossing().point().y, actual.get().crossing().point().y, 0.0);
            assertEquals(expected.get().crossing().point().z, actual.get().crossing().point().z, 0.0);
            assertEquals(expected.get().previous().time(), actual.get().previous().time(), 0.0);
            assertEquals(expected.get().current().time(), actual.get().current().time(), 0.0);
        }
    }

    @Test
    void worldDoorPreResolvedOverloadMatchesPublicObserveTickByTick() {
        PortalEndpoint door = PortalEndpoint.world(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry currentDoor = door.resolve(space -> Optional.of(Pose.IDENTITY));
        double[] offsets = {0.5, 0.2, 0.0, -0.2, -0.3, 0.1, 0.6, -0.05, -20.0, -19.5, 0.4, -0.3};
        boolean[] enabled = {true, true, true, true, true, false, true, true, true, true, true, true};

        PortalPredictionSampler reference = new PortalPredictionSampler();
        PortalPredictionSampler optimized = new PortalPredictionSampler();
        for (int i = 0; i < offsets.length; i++) {
            PortalPredictionSampler.Sample sample = new PortalPredictionSampler.Sample(
                    new Vector3d(1.0, 0.4, offsets[i]), Pose.IDENTITY, i);
            assertEquivalentOptional(
                    reference.observe(door, sample, 0.6, 1.8, enabled[i]),
                    optimized.observe(door, currentDoor, sample, 0.6, 1.8, enabled[i]));
        }
    }

    @Test
    void movingSubLevelDoorPreResolvedOverloadMatchesPublicObserveWhenPosesPair() {
        UUID ship = UUID.fromString("22222222-3333-4444-5555-666666666666");
        PortalEndpoint door = PortalEndpoint.onSubLevel(ship, new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // 门局部 origin (0,0,0) 经 position 平移到世界 z = p.z：feet 世界坐标围绕门面 z 平面上下跨越。
        Pose pose0 = new Pose(new Vector3d(10, 0, 0), new Quaterniond());
        Pose pose1 = new Pose(new Vector3d(10, 0, 0.1), new Quaterniond());
        Pose pose2 = new Pose(new Vector3d(10, 0, 0.3), new Quaterniond());
        Pose[] poses = {pose0, pose0, pose1, pose1, pose2, pose2};
        double[] localD = {0.4, 0.3, 0.2, -0.05, -0.12, -0.15};

        PortalPredictionSampler reference = new PortalPredictionSampler();
        PortalPredictionSampler optimized = new PortalPredictionSampler();
        for (int i = 0; i < poses.length; i++) {
            Pose p = poses[i];
            PortalGeometry nowDoor = door.resolve(space -> Optional.of(p));
            Vector3d feet = new Vector3d(11.0, 0.4, p.position().z + localD[i]);
            PortalPredictionSampler.Sample sample = new PortalPredictionSampler.Sample(feet, p, i);
            assertEquivalentOptional(
                    reference.observe(door, sample, 0.6, 1.8, true),
                    optimized.observe(door, nowDoor, sample, 0.6, 1.8, true));
        }
    }

    @Test
    void horizontalFloorPreResolvedOverloadMatchesPublicObserve() {
        PortalEndpoint floor = PortalEndpoint.world(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalGeometry currentDoor = floor.resolve(space -> Optional.of(Pose.IDENTITY));
        PortalPredictionSampler reference = new PortalPredictionSampler();
        PortalPredictionSampler optimized = new PortalPredictionSampler();
        double[] ys = {64.3, 64.2, 64.05, 63.9, 63.5, 63.8, 64.4};
        for (int i = 0; i < ys.length; i++) {
            PortalPredictionSampler.Sample sample = new PortalPredictionSampler.Sample(
                    new Vector3d(1.0, ys[i], -0.8), Pose.IDENTITY, i);
            assertEquivalentOptional(
                    reference.observe(floor, sample, 0.6, 1.8, true),
                    optimized.observe(floor, currentDoor, sample, 0.6, 1.8, true));
        }
    }

    @Test
    void publicSampleAccessorsRemainDefensiveCopies() {
        Vector3d input = new Vector3d(1, 2, 3);
        PortalPredictionSampler.Sample sample = new PortalPredictionSampler.Sample(input, Pose.IDENTITY, 7.0);
        input.x = 99.0;
        assertEquals(1.0, sample.feet().x, 0.0, "构造器必须拷贝输入 Vector3d");

        Vector3d returned = sample.feet();
        returned.x = 77.0;
        assertEquals(1.0, sample.feet().x, 0.0, "feet() 访问器必须返回副本而非内部字段");

        Pose returnedPose = sample.pose();
        returnedPose.position().x = 55.0;
        assertEquals(0.0, sample.pose().position().x, 0.0, "pose() 访问器必须返回副本");
        assertTrue(sample.time() == 7.0);
    }
}
