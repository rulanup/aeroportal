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
     * <p>Sable 的 {@code Pose3dc} 就是这个语义：{@code p' = pos + R*(p - rp) + rp}，
     * 即绕 {@code rotationPoint} 旋转。而本类定义的是 {@code p' = R*p + position}。
     * 两者等价的充要条件是 {@code position = pos + rp - R*rp}——把 pivot 折进平移量。
     *
     * <p>多数载具的 pivot 是零，直接取 {@code position()} 也看不出问题；
     * 但绕非原点自转的载具会整体错位，而这个错误在静态测试里完全看不出来。
     */
    public static Pose fromRotatedAbout(Vector3d position, Quaterniond rotation, Vector3d rotationPoint) {
        Quaterniond r = new Quaterniond(rotation);
        Vector3d rp = new Vector3d(rotationPoint);
        Vector3d shifted = new Vector3d(position)
                .add(rp)
                .sub(r.transform(new Vector3d(rp)));
        return new Pose(shifted, r);
    }

    public Vector3d rotate(Vector3d v) {
        return new Quaterniond(rotation).transform(new Vector3d(v));
    }

    public Vector3d transform(Vector3d v) {
        return rotate(v).add(position);
    }
}