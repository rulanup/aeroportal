package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.Locale;
import org.joml.Vector3d;
import org.joml.Vector4f;

/**
 * 单帧渲染诊断快照（纯数据 + 纯格式化）。
 *
 * <p><b>为什么需要它：</b>V3 的三个缺陷（门内孤岛蓝天、源侧门框阶梯锯齿、嵌套门纯黑）都属于
 * "看得到现象、看不到中间量"的一类。没有快照时只能靠改代码试；有了快照，每个可疑环节
 * （虚拟相机姿态、离屏视锥基准、区块可见性计数、斜裁剪是否生效、外框裁剪状态、嵌套回退次数）
 * 都变成一行可读的数字，判断依据从猜测变成读数。
 *
 * <p><b>为什么格式化放在这里而不是写文件那侧：</b>它是纯函数，可以在没有客户端、没有 GL 的
 * JUnit 里断言字段是否齐全、数值是否按固定精度输出。写文件、限频、聊天栏摘要都属于副作用，
 * 放在 {@link PortalRenderDebugLogger}。两者分开之后，"快照内容对不对"和"文件写没写"可以分别回归。
 *
 * <p>字段命名与 {@code docs/} 里的诊断说明保持一致，改字段请同步改
 * {@code PortalRenderDebugTest}（它逐段断言输出里出现过哪些键）。
 */
public record PortalRenderDebug(
        long frame,
        /** 门内递归层数：0 = 主画面，>=1 = 离屏通道。 */
        int portalDepth,
        /** 本帧实际做的离屏透视门数量。 */
        int renderedPortals,
        /** 本帧因达到最大递归层数而跳过重入的嵌套门数量。 */
        int nestedSkipped,
        /** 嵌套回退使用的填充色模式（none / fog）。 */
        String nestedFallback,
        String sourceGeometry,
        String destinationGeometry,
        String mainCamera,
        String virtualCamera,
        boolean poseExact,
        /** 离屏通道实际使用的视锥基准坐标（虚拟相机眼位）。 */
        String frustumOrigin,
        int loadedChunks,
        int viewAreaSections,
        int sectionsInFrustum,
        /** 通过视锥检测的区段里，"已经编译过网格"的数量（未编译的会被 renderSectionLayer 跳过）。 */
        int sectionsCompiled,
        boolean sectionUpdateCalled,
        boolean frustumApplied,
        boolean obliqueApplied,
        String clipPlane,
        double clipForwardOffset,
        boolean outerClippingEnabled,
        int outerOccluders,
        /**
         * 虚拟相机是否落在 {@code ViewArea} 的区段网格覆盖范围内。
         *
         * <p><b>必须由虚拟相机判定，不能由主相机判定。</b>主相机按定义永远在网格中心附近，
         * 用它去问"在不在网格内"恒为 true —— 一个恒真的字段等于没有字段，还会把
         * "门对面超出渲染距离"这条最可能的归因永久排除掉。早期版本正是踩了这个坑。
         */
        boolean virtualCamInViewArea,
        /** 斜裁剪实际采用的远平面安全缩放系数（1.0 = 未缩放；越小说明远平面被推得越远）。 */
        double farScale,
        /** 沿虚拟相机视线 20 格处的裁剪空间 z_ndc；> 1 表示该距离外的几何会被远平面切掉。 */
        double zNdcAt20,
        /** 沿虚拟相机视线 65 格处的裁剪空间 z_ndc。 */
        double zNdcAt65,
        /** 客户端第三方地形/渲染引擎的存在性摘要（决定区块可见性该走哪条路径）。 */
        String environment,
        /**
         * 进视锥且<b>真有实体层编译网格</b>的区段数（收集期）。
         *
         * <p>与 {@code sectionsCompiled}（非脏）并列：后者会被 {@code compileSections} 的
         * {@code setNotDirty()} 提前置位，前者才是能画的。两者之差 = 排了队还没编译完。
         */
        int sectionsDrawable,
        /** 绘制期：{@code renderSectionLayer(solid)} 那一刻 {@code visibleSections} 的长度（-1 = 未采样）。 */
        int visibleAtDraw,
        /** 绘制期：真正满足提交条件（实体层有网格）的区段数（-1 = 未采样）。 */
        int drawnSections,
        /** 绘制期：可绘制区段的包围盒中心（世界坐标；无则 none）。 */
        String drawnCenter,
        /** 本次离屏通道是否拦住了原版 {@code applyFrustum} 对 visibleSections 的清空重填。 */
        boolean applyFrustumBlocked,
        String note) {

    private static final double EPS = 1e-9;

    /** 门的几何摘要：原点、法向、宽高。 */
    public static String geometry(PortalGeometry g) {
        if (g == null) {
            return "none";
        }
        Vector3d o = g.origin();
        Vector3d n = g.normal();
        return String.format(Locale.ROOT, "origin=(%.3f,%.3f,%.3f) normal=(%.3f,%.3f,%.3f) size=%.2fx%.2f",
                o.x, o.y, o.z, n.x, n.y, n.z, g.width(), g.height());
    }

    /** 相机摘要：位置 + yaw/pitch/roll + fov。角度单位是度。 */
    public static String camera(Vector3d pos, float yaw, float pitch, float roll, double fovDegrees) {
        if (pos == null) {
            return "none";
        }
        return String.format(Locale.ROOT, "pos=(%.3f,%.3f,%.3f) yaw=%.2f pitch=%.2f roll=%.2f fov=%.2f",
                pos.x, pos.y, pos.z, yaw, pitch, roll, fovDegrees);
    }

    /** 视图空间裁剪平面方程 {@code A x + B y + C z + D = 0}（保留 {@code >= 0} 的一侧）。 */
    public static String plane(Vector4f p) {
        if (p == null) {
            return "none";
        }
        return String.format(Locale.ROOT, "A=%.5f B=%.5f C=%.5f D=%.5f", p.x, p.y, p.z, p.w);
    }

    /**
     * 源侧门框外框遮挡检测：门平面沿法向"越过多少格"算遮挡。
     *
     * <p>{@code ObsidianFrameScanner} 把门面放在 1 格厚黑曜石层的正中心，于是门框方块跨平面
     * 两侧各 0.5 格——朝观察者那一侧的半格就是"阶梯锯齿"的来源。这条函数把那个几何事实
     * 变成一个可断言的数：门面坐标沿法向轴是半整数 → 0.5；是整数（门框整体在背面）→ 0。
     *
     * @return 观察者一侧被门框占据的厚度（格），0 表示门框不越过门平面
     */
    public static double frameHalfThickness(PortalGeometry g) {
        if (g == null) {
            return 0.0;
        }
        Vector3d n = g.normal();
        // 取法向的主轴，用该轴上的平面坐标判断"平面落在方块中心还是方块边界"
        double ax = Math.abs(n.x);
        double ay = Math.abs(n.y);
        double az = Math.abs(n.z);
        double coord;
        if (ax >= ay && ax >= az) {
            coord = g.origin().x;
        } else if (ay >= az) {
            coord = g.origin().y;
        } else {
            coord = g.origin().z;
        }
        double fractional = Math.abs(coord - Math.round(coord));
        return Math.abs(fractional - 0.5) <= EPS ? 0.5 : 0.0;
    }

    /** 单帧快照的完整文本（一段，多行）。 */
    public String format() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("frame=").append(frame)
                .append(" depth=").append(portalDepth)
                .append(" rendered=").append(renderedPortals)
                .append(" nestedSkipped=").append(nestedSkipped)
                .append(" nestedFallback=").append(nestedFallback).append('\n');
        sb.append("  source:      ").append(sourceGeometry).append('\n');
        sb.append("  destination: ").append(destinationGeometry).append('\n');
        sb.append("  mainCamera:  ").append(mainCamera).append('\n');
        sb.append("  virtualCam:  ").append(virtualCamera)
                .append(" poseExact=").append(poseExact).append('\n');
        sb.append("  frustum:     origin=").append(frustumOrigin)
                .append(" loadedChunks=").append(loadedChunks)
                .append(" viewAreaSections=").append(viewAreaSections)
                .append(" inFrustum=").append(sectionsInFrustum)
                .append(" compiled=").append(sectionsCompiled)
                .append(" sectionUpdate=").append(sectionUpdateCalled)
                .append(" frustumApplied=").append(frustumApplied)
                .append(" virtualCamInside=").append(virtualCamInViewArea)
                .append(" drawable=").append(sectionsDrawable).append('\n');
        sb.append("  draw:        visibleAtDraw=").append(visibleAtDraw)
                .append(" drawn=").append(drawnSections)
                .append(" center=").append(drawnCenter)
                .append(" applyFrustumBlocked=").append(applyFrustumBlocked).append('\n');
        sb.append("  oblique:     applied=").append(obliqueApplied)
                .append(" plane(").append(clipPlane).append(')')
                .append(" forwardOffset=").append(String.format(Locale.ROOT, "%.2f", clipForwardOffset))
                .append(" farScale=").append(String.format(Locale.ROOT, "%.4f", farScale))
                .append(" zNdc20=").append(String.format(Locale.ROOT, "%.4f", zNdcAt20))
                .append(" zNdc65=").append(String.format(Locale.ROOT, "%.4f", zNdcAt65))
                .append('\n');
        sb.append("  env:         ").append(environment).append('\n');
        sb.append("  outerClip:   enabled=").append(outerClippingEnabled)
                .append(" occluders=").append(outerOccluders).append('\n');
        if (note != null && !note.isEmpty()) {
            sb.append("  note:        ").append(note).append('\n');
        }
        return sb.toString();
    }

    /** 聊天栏一行摘要：只放"一眼能判断这帧是否正常"的字段。 */
    public String summary() {
        return String.format(Locale.ROOT,
                "depth=%d rendered=%d nestedSkipped=%d poseExact=%s oblique=%s farScale=%.3f "
                        + "inFrustum=%d/%d compiled=%d drawable=%d drawn=%d virtualCamInside=%s "
                        + "outerClip=%s occluders=%d",
                portalDepth, renderedPortals, nestedSkipped, poseExact, obliqueApplied, farScale,
                sectionsInFrustum, viewAreaSections, sectionsCompiled, sectionsDrawable, drawnSections,
                virtualCamInViewArea, outerClippingEnabled, outerOccluders);
    }
}
