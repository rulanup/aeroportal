package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出口门槛前方地面的 {@code zNdc} 校验。
 *
 * <h2>它守的是什么</h2>
 * <p>前向射线（5m/20m/65m）取的是<b>相机视线</b>上的点。微俯视时视线落在地面上，
 * 但门槛正后方那几格草地比视线更低——斜近平面把它们推到 {@code z_ndc < -0.95} 时前向采样
 * 依然全部合格，玩家看到的却是"门槛后面被切出一道空带"。这组用例把这条盲区钉住。
 */
class ObliqueProjectionGroundTest {

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);
    }

    private static PortalGeometry uprightDoor() {
        return new PortalGeometry(new Vector3d(0, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void thresholdSamplesSitJustBelowTheLowestCornerAndInFrontOfTheDoor() {
        List<Vector3d> samples = ObliqueProjection.thresholdGroundSamples(uprightDoor());
        assertEquals(5, samples.size(), "0.5/1/2/4/8 五档距离");
        for (Vector3d sample : samples) {
            assertEquals(64.0 - ObliqueProjection.THRESHOLD_GROUND_DROP, sample.y, 1e-9,
                    "采样高度必须是「最低角点 − 0.05」，不是 origin.y");
        }
        // 门法向 +Z（进入侧），门槛前方就是 +Z 方向
        assertEquals(ObliqueProjection.THRESHOLD_GROUND_MIN_DISTANCE, samples.get(0).z, 1e-9);
        assertEquals(ObliqueProjection.THRESHOLD_GROUND_MAX_DISTANCE, samples.get(4).z, 1e-9);
    }

    @Test
    void horizontalDoorHasNoThresholdDirection() {
        // 地板门：法向竖直，没有"门槛前方"可言，必须返回空列表而不是一组无意义的点
        PortalGeometry floorDoor = new PortalGeometry(
                new Vector3d(0, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 0, 1), 2, 2);
        assertTrue(ObliqueProjection.thresholdGroundSamples(floorDoor).isEmpty());
        assertTrue(ObliqueProjection.thresholdGroundSamples(null).isEmpty());
    }

    @Test
    void groundSampleBehindTheCameraIsSkippedNotRejected() {
        Quaternionf identity = new Quaternionf();
        // 相机背后的点被近平面裁掉是正确行为，不能因此判定斜投影退化
        assertTrue(ObliqueProjection.isGroundDepthValid(perspective(), identity, new Vector3d(),
                List.of(new Vector3d(0, -1.6, 5.0))));
    }

    @Test
    void emptyOrMissingSamplesSkipTheCheck() {
        Quaternionf identity = new Quaternionf();
        assertTrue(ObliqueProjection.isGroundDepthValid(perspective(), identity, new Vector3d(), List.of()));
        assertTrue(ObliqueProjection.isGroundDepthValid(perspective(), identity, new Vector3d(), null));
        assertFalse(ObliqueProjection.isGroundDepthValid(perspective(), null, new Vector3d(),
                List.of(new Vector3d(0, -1.6, -3.0))), "缺视图旋转时必须 fail-closed");
    }

    @Test
    void thresholdGroundBeyondTheNearPlaneFallsBackToSymmetricPerspective() {
        // 近平面推到 10 格的平行斜裁剪面：前向射线全部合格（5m 点不在保留侧，下界自动跳过）
        Matrix4f base = perspective();
        Vector4f plane = new Vector4f(0f, 0f, -1f, -10f);
        Quaternionf identity = new Quaternionf();
        Vector3d eye = new Vector3d();

        Matrix4f forwardOnly = ObliqueProjection.applyValidatedOrNull(base, plane);
        assertNotNull(forwardOnly, "前提：这个裁剪面只靠前向射线是判定为合法的");

        // 门槛正后方 0.05 格（保留侧最前沿）→ 被压到 z_ndc < -0.95，必须回退
        assertNull(ObliqueProjection.applyValidatedOrNull(base, plane, identity, eye,
                        List.of(new Vector3d(0, -1.6, -10.05))),
                "门槛前方地面越界时必须返回 null（回退标准对称透视），否则门槛后会被切出一道空带");

        // 同一裁剪面下，正常 20 格处的地面仍应被接受（不许"一律回退"）
        assertNotNull(ObliqueProjection.applyValidatedOrNull(base, plane, identity, eye,
                        List.of(new Vector3d(0, -1.6, -20.0))),
                "正常视距内的地面不得被误判退化");
    }

    @Test
    void groundCheckRejectsNonFiniteSamples() {
        Quaternionf identity = new Quaternionf();
        assertFalse(ObliqueProjection.isGroundDepthValid(perspective(), identity, new Vector3d(),
                List.of(new Vector3d(Double.NaN, 0, -3))));
        // List.of 不接受 null 元素，这里用 Arrays.asList 才能真的把 null 传进去
        assertFalse(ObliqueProjection.isGroundDepthValid(perspective(), identity, new Vector3d(),
                java.util.Arrays.asList((Vector3d) null)));
    }
}
