package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 诊断快照的格式化与几何判据。
 *
 * <p>探针的价值全在"字段齐全且数值可信"上：少一个字段，排查时就会以为那一环没问题；
 * 数值判据写错，快照会指着错的地方。这里把两件事都钉住——输出里必须出现每个约定的键，
 * 门框半格厚度判据必须在半整数/整数两种平面位置下给出 0.5 / 0。
 */
class PortalRenderDebugTest {

    private static PortalGeometry portal(double originZ, double originY) {
        return new PortalGeometry(new Vector3d(0, originY, originZ),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static PortalRenderDebug sample() {
        return new PortalRenderDebug(
                7L, 1, 2, 1, "fog",
                PortalRenderDebug.geometry(portal(0, 0)),
                PortalRenderDebug.geometry(portal(10, 0)),
                PortalRenderDebug.camera(new Vector3d(1, 2, 3), 10f, -20f, 0f, 70.0),
                PortalRenderDebug.camera(new Vector3d(4, 5, 6), 30f, 15f, 5f, 70.0),
                true,
                "(4.000,5.000,6.000)",
                1234, 200, 180, 170, true, true,
                true, PortalRenderDebug.plane(new Vector4f(0, 0, -1, -3.5f)), 0.56,
                true, 1,
                true, 0.42, 0.9134, 1.0027,
                "sodium=absent embeddium=absent",
                168, 180, 12, "(120.0,70.0,-340.0)",
                true,
                "lastFailure=null");
    }

    @Test
    void testFormatContainsEveryDiagnosticKey() {
        String text = sample().format();
        // 每个键都对应排查时的一个具体问题，缺一个就少一条线索
        for (String key : new String[]{
                "frame=", "depth=", "rendered=", "nestedSkipped=", "nestedFallback=",
                "source:", "destination:", "mainCamera:", "virtualCam:", "poseExact=",
                "frustum:", "origin=", "loadedChunks=", "viewAreaSections=", "inFrustum=",
                "compiled=", "drawable=", "sectionUpdate=", "frustumApplied=", "virtualCamInside=",
                "draw:", "visibleAtDraw=", "drawn=", "center=", "applyFrustumBlocked=",
                "oblique:", "applied=", "plane(", "forwardOffset=", "farScale=", "zNdc20=", "zNdc65=",
                "env:", "sodium=", "embeddium=",
                "outerClip:", "enabled=", "occluders="}) {
            assertTrue(text.contains(key), "快照缺少字段 " + key + "，实际输出：\n" + text);
        }
    }

    @Test
    void testSummaryStaysOnOneLineAndCarriesTheDecisiveNumbers() {
        String summary = sample().summary();
        assertFalse(summary.contains("\n"), "摘要必须是一行，否则聊天栏会被刷屏");
        assertTrue(summary.contains("inFrustum=180/200"), "摘要要能一眼看出视锥剔掉了多少: " + summary);
        assertTrue(summary.contains("oblique=true"), "摘要要能一眼看出斜裁剪有没有生效: " + summary);
        assertTrue(summary.contains("compiled=170"), "摘要要能区分被剔掉与没编译: " + summary);
        // 虚拟相机是否在网格内：这是"超出渲染距离"与"被视锥剔除"的唯一分界，摘要里必须能直接看到
        assertTrue(summary.contains("virtualCamInside=true"), "摘要要能一眼看出虚拟相机是否还在网格内: " + summary);
        // farScale 是"远平面被斜裁剪带偏了多少"的直接量，远景缺口的第一判据
        assertTrue(summary.contains("farScale=0.420"), "摘要要能一眼看出远平面缩放系数: " + summary);
        // drawable / drawn 是"进列表"与"真画出来"的分界：compiled 会被 compileSections 的
        // setNotDirty 提前置位而虚高，只有这两个数能说明区段到底有没有提交给 GPU
        assertTrue(summary.contains("drawable=168"), "摘要要能看出有网格的区段数: " + summary);
        assertTrue(summary.contains("drawn=12"), "摘要要能看出实际画了几个区段: " + summary);
    }

    /**
     * {@code virtualCamInViewArea} 的取值必须来自虚拟相机，而不是主相机。
     *
     * <p>这条断言钉的是一个已经踩过的坑：主相机永远在网格中心附近，用它去问
     * "在不在网格内"恒为 true，字段就退化成恒真常量，反而把最可能的归因排除掉。
     * 记录层无法知道"传进来的是谁的坐标"，所以这里钉住"false 能被如实表达"这一半，
     * 另一半（用虚拟相机坐标）由 {@code PortalRenderHook} 的调用点保证。
     */
    @Test
    void testVirtualCameraOutOfGridIsRepresentable() {
        PortalRenderDebug outside = new PortalRenderDebug(
                1L, 1, 1, 0, "none", "src", "dst", "main", "virt", true, "origin",
                10, 100, 0, 0, true, true,
                false, PortalRenderDebug.plane(null), 0.56,
                false, 0,
                false, 1.0, Double.NaN, Double.NaN, "sodium=absent",
                0, -1, -1, "none",
                false,
                "");
        String text = outside.format();
        assertTrue(text.contains("virtualCamInside=false"), "虚拟相机在网格外必须能如实表达: " + text);
        assertFalse(outside.summary().contains("virtualCamInside=true"), "摘要不得把网格外写成 true");
        // NaN 必须按可读形式输出，而不是 "NaN" 之外的异常或空白
        assertTrue(text.contains("zNdc20=NaN"), "退化采样要显式写出 NaN: " + text);
    }

    @Test
    void testFrameHalfThicknessDetectsCenteredVersusBoundaryPlane() {
        // ObsidianFrameScanner：门面在 1 格厚黑曜石层正中心 → 半整数坐标 → 门框跨平面 ±0.5
        assertEquals(0.5, PortalRenderDebug.frameHalfThickness(portal(0.5, 64.5)), 1e-9,
                "半整数平面坐标意味着门框跨平面两侧各 0.5 格");
        // PortalFrameBlock：门面在方块边界 → 整数坐标 → 门框整体在背面
        assertEquals(0.0, PortalRenderDebug.frameHalfThickness(portal(5.0, 65.0)), 1e-9,
                "整数平面坐标意味着门框不越过门平面");
        assertEquals(0.0, PortalRenderDebug.frameHalfThickness(null), 1e-9);
    }

    @Test
    void testNullGeometryAndPlaneFormatAsNone() {
        assertEquals("none", PortalRenderDebug.geometry(null));
        assertEquals("none", PortalRenderDebug.plane(null));
        assertEquals("none", PortalRenderDebug.camera(null, 0f, 0f, 0f, 0.0));
    }
}
