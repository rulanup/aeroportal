package com.aeroportal.portal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 子层级端点解析成世界几何：建门（存局部坐标）与渲染/传送（要世界几何）之间的接缝。
 *
 * <p>为什么这条接缝值得单独测：{@code PortalEndpoint} 对 SubLevel 存的是**局部**原点，
 * 玩家在船上点出来的却可能是 plot 坐标。存错一次，门就跑到几百万格之外；
 * 而两边各自单独看都"没报错"。
 */
class SubLevelEndpointResolveTest {

    private static final UUID SHIP = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    /** 用一张表冒充 frame provider：只有指定 id 有姿态。 */
    private static PortalFrameProvider framesWith(Map<FrameSpace, Pose> poses) {
        return space -> Optional.ofNullable(poses.get(space));
    }

    private static PortalEndpoint shipDoor(Vector3d localOrigin) {
        return PortalEndpoint.onSubLevel(SHIP, localOrigin,
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
    }

    @Test
    void subLevelEndpointIsResolvedThroughTheShipPose() {
        // 船在 (100, 64, -20) 且绕 Y 转了 90°。局部原点 (1,0,0) 旋转后是 (0,0,-1)。
        Quaterniond yaw = new Quaterniond().rotateY(Math.toRadians(90));
        Map<FrameSpace, Pose> poses = new HashMap<>();
        poses.put(new FrameSpace.SubLevel(SHIP),
                new Pose(new Vector3d(100, 64, -20), yaw));

        PortalGeometry resolved = shipDoor(new Vector3d(1, 0, 0)).resolve(framesWith(poses));

        assertEquals(100, resolved.origin().x, 1e-12);
        assertEquals(64, resolved.origin().y, 1e-12);
        assertEquals(-21, resolved.origin().z, 1e-12, "局部 (1,0,0) 绕 Y 转 90° 后应是 (0,0,-1)");

        // 轴也要跟着转：axisW 原本是世界 +X，船转 90° 后应指向世界 -Z
        assertEquals(0, resolved.axisW().x, 1e-12);
        assertEquals(-1, resolved.axisW().z, 1e-12);
        // 尺寸不受姿态影响
        assertEquals(2.0, resolved.width(), 0.0);
        assertEquals(3.0, resolved.height(), 0.0);
    }

    @Test
    void missingPoseDegradesToIdentityInsteadOfThrowing() {
        // provider 里没有这艘船（还没加载/已被销毁）：按恒等姿态处理，门停在局部坐标处
        PortalGeometry resolved = shipDoor(new Vector3d(5, 1, 2)).resolve(framesWith(new HashMap<>()));
        assertEquals(5, resolved.origin().x, 1e-12);
        assertEquals(1, resolved.origin().y, 1e-12);
        assertEquals(2, resolved.origin().z, 1e-12);
    }

    @Test
    void worldEndpointIgnoresShipPosesEntirely() {
        // 世界门不能被任何子层级姿态影响：它本来就活在"世界坐标系"里
        Map<FrameSpace, Pose> poses = new HashMap<>();
        poses.put(new FrameSpace.SubLevel(SHIP), new Pose(new Vector3d(999, 999, 999), new Quaterniond()));
        PortalEndpoint world = PortalEndpoint.world(new Vector3d(3, 70, 4),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalGeometry resolved = world.resolve(framesWith(poses));
        assertEquals(3, resolved.origin().x, 1e-12);
        assertEquals(70, resolved.origin().y, 1e-12);
        assertEquals(4, resolved.origin().z, 1e-12);
    }

    @Test
    void movingTheShipMovesTheResolvedPortal() {
        // 同一扇门，船从 (0,64,0) 开到 (10,64,0)：解析出的世界几何必须跟着走。
        // 这是"门跟着船动"的最小证据——渲染与传送都依赖它。
        Vector3d localOrigin = new Vector3d(1, 0, 0);
        PortalEndpoint door = shipDoor(localOrigin);

        Map<FrameSpace, Pose> before = new HashMap<>();
        before.put(new FrameSpace.SubLevel(SHIP),
                new Pose(new Vector3d(0, 64, 0), new Quaterniond()));
        Map<FrameSpace, Pose> after = new HashMap<>();
        after.put(new FrameSpace.SubLevel(SHIP),
                new Pose(new Vector3d(10, 64, 0), new Quaterniond()));

        double x0 = door.resolve(framesWith(before)).origin().x;
        double x1 = door.resolve(framesWith(after)).origin().x;
        assertEquals(1.0, x0, 1e-12);
        assertEquals(11.0, x1, 1e-12);
        assertEquals(10.0, x1 - x0, 1e-12, "位移应当与船的位移一致");
    }

    @Test
    void rotatedShipAlsoRotatesThePortalNormal() {
        // 法向是 axisW × axisH。船转 180° 后，法向必须整体反号——
        // 否则"从哪一侧进入"会被判反，传送方向与渲染朝向都会错。
        PortalEndpoint door = shipDoor(new Vector3d(0, 0, 0));
        Map<FrameSpace, Pose> poses = new HashMap<>();
        poses.put(new FrameSpace.SubLevel(SHIP),
                new Pose(new Vector3d(0, 64, 0), new Quaterniond().rotateY(Math.toRadians(180))));
        PortalGeometry resolved = door.resolve(framesWith(poses));
        Vector3d normal = resolved.normal();
        // 原始法向是 +Z（axisW=+X, axisH=+Y），转 180° 后是 -Z
        assertEquals(0, normal.x, 1e-12);
        assertEquals(-1, normal.z, 1e-12);
    }

    @Test
    void zeroSizeEndpointIsRejectedAtResolveTimeNotAtConstruction() {
        // 记录当前分层：数据层允许 0 尺寸（存档里可能有），但几何层必须拒绝。
        // 这样"存档能读出来、用到时才报错"是刻意设计，不是漏检。
        PortalEndpoint zero = assertDoesNotThrow(
                () -> PortalEndpoint.onSubLevel(SHIP, new Vector3d(),
                        new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 0.0, 3.0),
                "构造阶段必须允许 0 尺寸：存档里已经存着这种记录，读档时不能炸");
        assertThrows(IllegalArgumentException.class,
                () -> zero.resolve(framesWith(new HashMap<>())),
                "几何层必须拒绝 0 尺寸，否则会算出退化的变换矩阵");
    }
}