package com.aeroportal.portal;

import org.joml.Vector3d;

/**
 * 门的一侧在世界（或某个刚体坐标系）中的矩形几何。
 *
 * <p>由 record 改为等价 final class（保持相同的组件访问器、equals/hashCode/toString 语义），
 * 以便在构造时缓存一次单位法向 {@code normal}（与 {@code axisW × axisH} 归一化逐位一致）。
 */
public final class PortalGeometry {

    private static final double EPS = 1e-6;
    private static final double BOUNDS_EPSILON = 1e-12;

    private final Vector3d origin;
    private final Vector3d axisW;
    private final Vector3d axisH;
    private final double width;
    private final double height;
    private final Vector3d normal;

    public PortalGeometry(Vector3d origin, Vector3d axisW, Vector3d axisH, double width, double height) {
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
        this.origin = new Vector3d(origin);
        this.axisW = new Vector3d(axisW);
        this.axisH = new Vector3d(axisH);
        this.width = width;
        this.height = height;
        this.normal = new Vector3d(this.axisW).cross(this.axisH, new Vector3d()).normalize();
    }

    public Vector3d origin() { return origin; }
    public Vector3d axisW() { return axisW; }
    public Vector3d axisH() { return axisH; }
    public double width() { return width; }
    public double height() { return height; }

    @Override
    public int hashCode() {
        int h = origin.hashCode();
        h = 31 * h + axisW.hashCode();
        h = 31 * h + axisH.hashCode();
        long wb = Double.doubleToLongBits(width);
        h = 31 * h + (int) (wb ^ (wb >>> 32));
        long hb = Double.doubleToLongBits(height);
        h = 31 * h + (int) (hb ^ (hb >>> 32));
        return h;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof PortalGeometry other)) return false;
        return width == other.width && height == other.height
                && origin.equals(other.origin) && axisW.equals(other.axisW) && axisH.equals(other.axisH);
    }

    @Override
    public String toString() {
        return "PortalGeometry[origin=" + origin + ", axisW=" + axisW + ", axisH=" + axisH
                + ", width=" + width + ", height=" + height + "]";
    }

    public Vector3d normal() {
        return new Vector3d(normal);
    }

    public Vector3d normalInto(Vector3d dest) {
        return dest.set(normal);
    }

    /** 包内只读视图：仅供 com.aeroportal.portal 内部计算读取，调用方严禁修改。 */
    Vector3d normalRef() {
        return normal;
    }

    public double signedDistance(Vector3d p) {
        return normal.dot(p.x - origin.x, p.y - origin.y, p.z - origin.z);
    }

    public Vector3d toLocal(Vector3d p) {
        return toLocal(p, new Vector3d());
    }

    public Vector3d toLocal(Vector3d p, Vector3d dest) {
        double dx = p.x - origin.x, dy = p.y - origin.y, dz = p.z - origin.z;
        return dest.set(axisW.dot(dx, dy, dz), axisH.dot(dx, dy, dz), normal.dot(dx, dy, dz));
    }

    public Vector3d fromLocal(Vector3d local) {
        return new Vector3d(origin).fma(local.x, axisW).fma(local.y, axisH).fma(local.z, normal);
    }

    public Vector3d fromLocal(Vector3d local, Vector3d dest) {
        return dest.set(origin).fma(local.x, axisW).fma(local.y, axisH).fma(local.z, normal);
    }

    public Vector3d fromLocal(double u, double v, double d) {
        return new Vector3d(origin).fma(u, axisW).fma(v, axisH).fma(d, normal);
    }

    public Vector3d fromLocal(double u, double v, double d, Vector3d dest) {
        return dest.set(origin).fma(u, axisW).fma(v, axisH).fma(d, normal);
    }

    public boolean containsLocal(double u, double v) {
        return u >= -BOUNDS_EPSILON && u <= width + BOUNDS_EPSILON
                && v >= -BOUNDS_EPSILON && v <= height + BOUNDS_EPSILON;
    }

    public PortalGeometry flipped() {
        return new PortalGeometry(
                new Vector3d(origin).fma(width, axisW),
                new Vector3d(axisW).negate(),
                axisH,
                width,
                height);
    }

    public PortalGeometry facing(Vector3d observerPos) {
        if (observerPos == null || signedDistance(observerPos) >= 0.0) {
            return this;
        }
        return flipped();
    }
}
