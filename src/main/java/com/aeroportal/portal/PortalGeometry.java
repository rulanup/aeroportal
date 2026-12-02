package com.aeroportal.portal;

import org.joml.Vector3d;

/**
 * 门的一侧在世界（或某个刚体坐标系）中的矩形几何。
 *
 * <p>局部坐标定义为 {@code (u, v, d)}：{@code u} 沿 {@code axisW}，{@code v} 沿 {@code axisH}，
 * {@code d} 为沿法向的有符号距离。法向 {@code axisW × axisH} 指向"进入侧"。
 *
 * <p>不变量：{@code axisW} 与 {@code axisH} 必须已归一化且互相垂直；{@code width}/{@code height} 为正。
 */
public record PortalGeometry(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height) {

    private static final double EPS = 1e-6;

    public PortalGeometry {
        // 全部写成**肯定式**（!(x <= EPS) 而不是 x > EPS）：NaN 参与任何比较都是 false，
        // 用 ">" 时 NaN 会让校验整体放行 —— 本仓库实测过 NaN 尺寸/NaN 轴能一路通过校验。
        if (!(Math.abs(axisW.length() - 1.0) <= EPS)) {
            throw new IllegalArgumentException("axisW must be normalized, got length " + axisW.length());
        }
        if (!(Math.abs(axisH.length() - 1.0) <= EPS)) {
            throw new IllegalArgumentException("axisH must be normalized, got length " + axisH.length());
        }
        if (!(Math.abs(axisW.dot(axisH)) <= EPS)) {
            throw new IllegalArgumentException("axisW and axisH must be orthogonal, got dot " + axisW.dot(axisH));
        }
        if (!(width > 0) || !(height > 0)) {
            throw new IllegalArgumentException("width/height must be positive");
        }
        // 防御性拷贝：记录组件是可变对象
        origin = new Vector3d(origin);
        axisW = new Vector3d(axisW);
        axisH = new Vector3d(axisH);
    }

    /** 单位法向，指向进入侧。每次返回新对象，避免调用方改动内部状态。 */
    public Vector3d normal() {
        return new Vector3d(axisW).cross(axisH, new Vector3d()).normalize();
    }

    /** 点沿法向的有符号距离：进入侧为正，背面为负。 */
    public double signedDistance(Vector3d p) {
        return new Vector3d(p).sub(origin).dot(normal());
    }

    /** 世界点 → 局部坐标 {@code (u, v, d)}。 */
    public Vector3d toLocal(Vector3d p) {
        Vector3d rel = new Vector3d(p).sub(origin);
        return new Vector3d(rel.dot(axisW), rel.dot(axisH), rel.dot(normal()));
    }

    /** 局部坐标 {@code (u, v, d)} → 世界点。 */
    public Vector3d fromLocal(Vector3d local) {
        return new Vector3d(origin)
                .fma(local.x, axisW)
                .fma(local.y, axisH)
                .fma(local.z, normal());
    }

    /**
     * 浮点容差：门被旋转后 {@code toLocal} 的点积会有 ~1e-16 量级的误差，
     * 精确比较会把"正好落在边界上"的点判成框外。方块尺度下 1e-12 完全可忽略。
     */
    private static final double BOUNDS_EPSILON = 1e-12;

    /** 局部 {@code (u, v)} 是否落在门面矩形内（含边界，容差 {@link #BOUNDS_EPSILON}）。 */
    public boolean containsLocal(double u, double v) {
        return u >= -BOUNDS_EPSILON && u <= width + BOUNDS_EPSILON
                && v >= -BOUNDS_EPSILON && v <= height + BOUNDS_EPSILON;
    }

    /**
     * 返回同一物理矩形但法向翻转 180°（指向原背面）的等效门面几何，
     * 供双面自适应渲染在背面观察时保持正面绕序与正确的进入侧朝向。
     */
    public PortalGeometry flipped() {
        return new PortalGeometry(
                new Vector3d(origin).fma(width, axisW),
                new Vector3d(axisW).negate(),
                axisH,
                width,
                height);
    }

    /**
     * 双面自适应：根据观察者位置处于门面的正侧还是背侧，返回法向朝向观察者的等效门面。
     */
    public PortalGeometry facing(Vector3d observerPos) {
        if (observerPos == null || signedDistance(observerPos) >= 0.0) {
            return this;
        }
        return flipped();
    }
}