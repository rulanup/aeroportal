package com.aeroportal.portal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * Sable 姿态 -&gt; 我们 Pose 的换算。
 *
 * <p>为什么值得专门测：两者的变换公式不同，而"pivot 为零"的载具上两种写法结果完全一样，
 * 所以绝大多数手工验证看不出差别；只有绕非原点自转的载具才会整体错位。
 *
 * <p>这里不去复述实现的推导，而是直接用 Sable 的原始公式
 * {@code p' = pos + R*(p - rp) + rp} 作为独立参照——实现一旦改错，二者就会分叉。
 */
class PoseSableConversionTest {

    /** Sable 的原始定义，作为独立参照实现（刻意不调用被测代码）。 */
    private static Vector3d sableTransform(Vector3d pos, Quaterniond rot, Vector3d pivot, Vector3d point) {
        Vector3d relative = new Vector3d(point).sub(pivot);
        return rot.transform(relative).add(pivot).add(pos);
    }

    private static void assertPoseMatchesSable(Vector3d pos, Quaterniond rot, Vector3d pivot, double tol) {
        Pose pose = Pose.fromRotatedAbout(pos, rot, pivot);
        double[][] points = {
                {0, 0, 0}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {-3, 7, 2}, {12.5, -0.25, 100},
        };
        for (double[] c : points) {
            Vector3d point = new Vector3d(c[0], c[1], c[2]);
            Vector3d expected = sableTransform(pos, rot, pivot, point);
            Vector3d actual = pose.transform(new Vector3d(point));
            assertEquals(expected.x, actual.x, tol, "x @" + point);
            assertEquals(expected.y, actual.y, tol, "y @" + point);
            assertEquals(expected.z, actual.z, tol, "z @" + point);
        }
    }

    @Test
    void zeroPivotReducesToPlainTransformedPosition() {
        // pivot 为零是最常见的情形，也是"直接取 position() 也看不出问题"的那种
        Vector3d pos = new Vector3d(3, -2, 7);
        Quaterniond rot = new Quaterniond().rotateY(Math.toRadians(37));
        assertPoseMatchesSable(pos, rot, new Vector3d(), 1e-12);

        // 退化情形必须与"旋转后加平移"完全一致
        Pose pose = Pose.fromRotatedAbout(pos, rot, new Vector3d());
        assertEquals(pos.x, pose.position().x, 1e-12);
        assertEquals(pos.y, pose.position().y, 1e-12);
        assertEquals(pos.z, pose.position().z, 1e-12);
    }

    @Test
    void nonZeroPivotIsFoldedIntoTheTranslation() {
        // 关键用例：pivot 不为零且确实在旋转。若实现漏掉 -R*rp 这一项，这里必然分叉
        Vector3d pos = new Vector3d(10, 64, -5);
        Quaterniond rot = new Quaterniond().rotateY(Math.toRadians(90));
        Vector3d pivot = new Vector3d(2, 1, -3);
        assertPoseMatchesSable(pos, rot, pivot, 1e-12);

        // 手算一次，钉住具体数值。
        // rotateY(90°) 把 (x,y,z) 映到 (z, y, -x)，所以 R*rp = (-3, 1, -2)。
        // position = pos + rp - R*rp = (10+2+3, 64+1-1, -5-3+2) = (15, 64, -6)
        Pose pose = Pose.fromRotatedAbout(pos, rot, pivot);
        assertEquals(15, pose.position().x, 1e-12);
        assertEquals(64, pose.position().y, 1e-12);
        assertEquals(-6, pose.position().z, 1e-12);
    }

    @Test
    void identityRotationWithPivotIsAPureTranslation() {
        // 不旋转时"绕某点旋转"就是纯平移：p' = p + pos
        Vector3d pos = new Vector3d(1, 2, 3);
        Vector3d pivot = new Vector3d(50, -20, 8);
        assertPoseMatchesSable(pos, new Quaterniond(), pivot, 1e-12);
    }

    @Test
    void pivotOffTheRotationAxisChangesTheResult() {
        // 验证 pivot 变化确实会改变结果（否则前面几条是空断言）。
        // 注意 pivot 必须**不在旋转轴上**：绕 Y 轴旋转时 pivot 取 (5,0,0) 会退化成无差别，
        // 因为 R*pivot == pivot。这里取 Y 轴外的点。
        Quaterniond rot = new Quaterniond().rotateY(Math.toRadians(45));
        Vector3d pos = new Vector3d();
        Pose a = Pose.fromRotatedAbout(pos, rot, new Vector3d());
        Pose b = Pose.fromRotatedAbout(pos, rot, new Vector3d(5, 0, 0));
        Vector3d point = new Vector3d(1, 1, 1);
        Vector3d ta = a.transform(new Vector3d(point));
        Vector3d tb = b.transform(new Vector3d(point));
        org.junit.jupiter.api.Assertions.assertTrue(ta.distance(tb) > 1e-9,
                "pivot 应当改变结果；若相等说明 -R*rp 这一项被漏掉了");
    }
}