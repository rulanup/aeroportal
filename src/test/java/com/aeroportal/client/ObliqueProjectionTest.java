package com.aeroportal.client;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ObliqueProjectionTest {

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1000.0f);
    }

    private static float ndcZ(Matrix4f m, float z) {
        Vector4f clip = m.transform(new Vector4f(0.0f, 0.0f, z, 1.0f));
        return clip.z / clip.w;
    }

    @Test
    void testPointInFrontSurvives() {
        // 裁剪平面 z = -1，保留 z <= -1 的一侧（相机朝 -Z 看）
        Matrix4f m = ObliqueProjection.apply(perspective(), new Vector4f(0, 0, -1, -1));
        float z = ndcZ(m, -2.0f);
        assertTrue(Math.abs(z) <= 1.0f + 1e-3f, "expected in-range ndcZ, got " + z);
    }

    @Test
    void testPointBehindIsClipped() {
        Matrix4f m = ObliqueProjection.apply(perspective(), new Vector4f(0, 0, -1, -1));
        float z = ndcZ(m, -0.5f);
        assertTrue(Math.abs(z) > 1.0f, "expected out-of-range ndcZ, got " + z);
    }

    @Test
    void testUntouchedWhenPlaneIsDegenerate() {
        Matrix4f original = perspective();
        Matrix4f m = ObliqueProjection.apply(new Matrix4f(original), new Vector4f(0, 0, -1, 0));
        // 退化时不应修改矩阵（m20/m21 与原点相同）
        assertEquals(original.m20(), m.m20(), 1e-6f);
        assertEquals(original.m21(), m.m21(), 1e-6f);
    }
}
