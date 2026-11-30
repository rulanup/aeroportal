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

    public Vector3d rotate(Vector3d v) {
        return new Quaterniond(rotation).transform(new Vector3d(v));
    }

    public Vector3d transform(Vector3d v) {
        return rotate(v).add(position);
    }
}
