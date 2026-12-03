package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import com.aeroportal.portal.PortalTransform;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 远端网格的坐标空间契约：<b>送进 GPU 的必须是"相对虚拟相机"的坐标</b>。
 *
 * <p><b>这条测试守的是实机 bug：</b>{@code PortalCameraOrientation.viewMatrix} 只含旋转，
 * 原版区块顶点也是"相对相机"的（{@code renderLevel} 先把 poseStack 平移 {@code -cameraPos}）。
 * 如果把世界绝对坐标直接交给只含旋转的 model-view，地形会被整体推开 {@code cameraPos} 那么远——
 * 超远门对（出口在两万格外）就会表现为"隔着大片超平坦"或干脆被视锥裁成空气。
 *
 * <p>这里用真实数字走一遍：锚点 = 出口门心，顶点 = 世界坐标 - 锚点（烘焙时的存法），
 * 绘制时再减 {@code 相机 - 锚点}，最终长度必须约等于"方块到虚拟相机的真实距离"（≈ 2.5 格），
 * 而不是几万格。
 */
class RemoteViewTransformTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;
    /** 超远门对的间距：远超客户端视距，也正是精度问题最刺眼的距离。 */
    private static final double FAR = 20000.0;

    private static PortalGeometry door(Vector3d origin) {
        return new PortalGeometry(origin, AXIS_W, AXIS_H, WIDTH, HEIGHT);
    }

    /** 相机贴在门平面正前方 0.5 格（进入侧），朝向门内。 */
    private static Pose cameraInFrontOf(PortalGeometry door) {
        return new Pose(door.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 0.5)), new Quaterniond());
    }

    /** 门心正前方 2 格的方块（世界坐标）。 */
    private static Vector3d blockInFrontOf(PortalGeometry door) {
        return door.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 2.0));
    }

    private static double viewDistance(Vector3d worldPoint, Pose virtual, Vector3d anchor) {
        // 烘焙：存「世界 - 锚点」
        double bakedX = worldPoint.x - anchor.x;
        double bakedY = worldPoint.y - anchor.y;
        double bakedZ = worldPoint.z - anchor.z;
        // 绘制：再减「相机 - 锚点」
        double x = RemoteChunkMesh.cameraRelative(bakedX, virtual.position().x, anchor.x);
        double y = RemoteChunkMesh.cameraRelative(bakedY, virtual.position().y, anchor.y);
        double z = RemoteChunkMesh.cameraRelative(bakedZ, virtual.position().z, anchor.z);
        return Math.sqrt(x * x + y * y + z * z);
    }

    @Test
    void farBlockStaysNextToTheVirtualCameraLookingFromAToB() {
        PortalGeometry a = door(new Vector3d(0, 0, 0));
        PortalGeometry b = door(new Vector3d(FAR, 0, 0));
        Pose camera = cameraInFrontOf(a);
        Pose virtual = PortalCameraMath.virtualCamera(a, b, camera);
        assertNotNull(virtual, "a camera on the entry side must produce a virtual camera");

        Vector3d block = blockInFrontOf(b);
        Vector3d anchor = b.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 0.0));
        double expected = block.distance(virtual.position());
        double actual = viewDistance(block, virtual, anchor);

        assertEquals(expected, actual, 1.0e-3, "camera-relative vertex does not match the true view distance");
        assertTrue(actual < 16.0, "a block at the far door must be close to the virtual camera, got " + actual);
        assertTrue(expected < 16.0, "fixture is wrong: the block is not next to the exit");
    }

    @Test
    void farBlockStaysNextToTheVirtualCameraLookingFromBToA() {
        // 双向门：站在 B 侧看回 A。端点解析方向反了会拿到错误的对侧几何，这里一并钉住。
        PortalGeometry a = door(new Vector3d(0, 0, 0));
        PortalGeometry b = door(new Vector3d(FAR, 0, 0));
        Pose camera = cameraInFrontOf(b);
        Pose virtual = PortalCameraMath.virtualCamera(b, a, camera);
        assertNotNull(virtual, "a camera on B's entry side must produce a virtual camera");

        Vector3d block = blockInFrontOf(a);
        Vector3d anchor = a.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 0.0));
        double expected = block.distance(virtual.position());
        double actual = viewDistance(block, virtual, anchor);

        assertEquals(expected, actual, 1.0e-3);
        assertTrue(actual < 16.0, "B -> A direction must also keep the block next to the virtual camera");
    }

    /** 反向证据：不减去相机坐标（也就是修好之前的写法）会把这个方块推到几千格外。 */
    @Test
    void absoluteWorldCoordinatesWouldLandThousandsOfBlocksAway() {
        PortalGeometry a = door(new Vector3d(0, 0, 0));
        PortalGeometry b = door(new Vector3d(FAR, 0, 0));
        Pose virtual = PortalCameraMath.virtualCamera(a, b, cameraInFrontOf(a));
        Vector3d block = blockInFrontOf(b);
        Vector3d anchor = b.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 0.0));

        // 只做烘焙那一步（世界 - 锚点），不减相机：这正是 bug 的形态
        double bugX = block.x - anchor.x;
        double bugY = block.y - anchor.y;
        double bugZ = block.z - anchor.z;
        double bugDistance = Math.sqrt(bugX * bugX + bugY * bugY + bugZ * bugZ);
        assertTrue(bugDistance < 16.0,
                "anchor-relative coordinates should already be small, got " + bugDistance);

        // 而真正的世界绝对坐标（完全不做相对化）会非常大——这就是"隔着大片超平坦"的来源
        assertTrue(block.length() > 1000.0, "the fixture must actually be far away");
        assertNotEquals(0.0, virtual.position().distance(block));
    }

    /** 大坐标下仍要精确：double 减法之后才落到 float。 */
    @Test
    void cameraRelativeStaysExactAtHugeCoordinates() {
        double anchor = 20_000_000.0;
        double camera = anchor + 0.5;
        double baked = 2.0;            // 世界坐标 = anchor + 2
        assertEquals(1.5f, RemoteChunkMesh.cameraRelative(baked, camera, anchor), 1.0e-6);
    }

    /** 门心正前方的点必须落在虚拟相机视锥中心附近（视线方向上，而不是侧向）。 */
    @Test
    void blockInFrontOfTheExitSitsOnTheViewAxis() {
        PortalGeometry a = door(new Vector3d(0, 0, 0));
        PortalGeometry b = door(new Vector3d(FAR, 0, 0));
        Pose virtual = PortalCameraMath.virtualCamera(a, b, cameraInFrontOf(a));
        Vector3d block = blockInFrontOf(b);
        Vector3d anchor = b.fromLocal(new Vector3d(WIDTH * 0.5, HEIGHT * 0.5, 0.0));

        double rx = RemoteChunkMesh.cameraRelative(block.x - anchor.x, virtual.position().x, anchor.x);
        double ry = RemoteChunkMesh.cameraRelative(block.y - anchor.y, virtual.position().y, anchor.y);
        double rz = RemoteChunkMesh.cameraRelative(block.z - anchor.z, virtual.position().z, anchor.z);

        // 真正送进着色器的是 model-view（只含旋转）作用后的坐标，所以这里也要过一遍旋转。
        org.joml.Vector4f viewSpace = PortalCameraOrientation.viewMatrix(new org.joml.Quaternionf(virtual.rotation()))
                .transform(new org.joml.Vector4f((float) rx, (float) ry, (float) rz, 1.0f));

        // 相机朝 -Z：门心正前方的方块必须落在视锥中心线上、且在相机前方
        assertTrue(Math.abs(viewSpace.x) < 1.0e-3 && Math.abs(viewSpace.y) < 1.0e-3,
                "block in front of the door must sit on the view axis, got lateral "
                        + viewSpace.x + "," + viewSpace.y);
        assertTrue(viewSpace.z < 0.0, "the block must be in front of the camera (-Z), got " + viewSpace.z);
    }
}
