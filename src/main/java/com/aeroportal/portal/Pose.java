package com.aeroportal.portal;

import org.joml.Quaterniond;
import org.joml.Vector3d;

/** 一个刚体的姿态：位置 + 旋转。不可变（构造时拷贝）。 */
public record Pose(Vector3d position, Quaterniond rotation) {

    public static final Pose IDENTITY = new Pose(new Vector3d(), new Quaterniond());

    public Pose {
        position = new Vector3d(position);
        rotation = new Quaterniond(rotation);
    }

    /**
     * 由「绕 pivot 旋转」的姿态构造。
     *
     * <p>Sable 1.2.2 的 {@code Pose3dc#transformPosition} 实际公式是
     * {@code p' = pos + R*(p - rp)}（companion 1.6.0 字节码，末尾没有 {@code +rp}）。
     * 本类定义的是 {@code p' = R*p + position}，因此等价平移量是
     * {@code position = pos - R*rp}，不是 {@code pos + rp - R*rp}。
     *
     * <p>多数载具的 pivot 是零，直接取 {@code position()} 也看不出问题；
     * 但绕非原点自转的载具会整体错位，而这个错误在静态测试里完全看不出来。
     */
    public static Pose fromRotatedAbout(Vector3d position, Quaterniond rotation, Vector3d rotationPoint) {
        Quaterniond r = new Quaterniond(rotation);
        Vector3d rp = new Vector3d(rotationPoint);
        Vector3d shifted = new Vector3d(position).sub(r.transform(new Vector3d(rp)));
        return new Pose(shifted, r);
    }

    public Vector3d rotate(Vector3d v) {
        return rotation.transform(new Vector3d(v));
    }

    public Vector3d transform(Vector3d v) {
        return rotation.transform(new Vector3d(v)).add(position);
    }

    public Vector3d transformInto(Vector3d v, Vector3d dest) {
        dest.set(v);
        rotation.transform(dest);
        return dest.add(position);
    }
}
