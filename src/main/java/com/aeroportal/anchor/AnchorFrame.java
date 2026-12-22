package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.compat.SableCompat;
import com.aeroportal.portal.Pose;
import java.util.UUID;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;

import static com.aeroportal.anchor.AnchorPlan.*;

/** Keep drafts in the local chart of their support. A missing chart is never an identity transform. */
public record AnchorFrame(UUID id, Pose pose) {
    public static final AnchorFrame WORLD = new AnchorFrame(null, Pose.IDENTITY);

    public static AnchorFrame resolve(UUID id) {
        if (id == null) return WORLD;
        return SableCompat.poseOfSubLevel(id).map(pose -> new AnchorFrame(id, pose)).orElse(null);
    }

    public static AnchorFrame support(Level level, Vec3 blockCenter) {
        return resolve(SableCompat.subLevelAt(level, vector(blockCenter)).orElse(null));
    }

    public Vec3 world(Vec3 p) { return id == null ? p : vec(pose.transform(vector(p))); }
    public Vec3 local(Vec3 p) {
        if (id == null) return p;
        return vec(new Quaterniond(pose.rotation()).invert().transform(vector(p).sub(pose.position())));
    }

    public Vec3 rotate(Vec3 v) { return id == null || v == null ? v : vec(pose.rotate(vector(v))); }

    public Side world(Side side) {
        if (id == null) return side;
        return new Side(side.dimension(), null, world(side.origin()), rotate(side.width()), rotate(side.height()),
                rotate(side.normal()), side.corner(), side.obsidian());
    }
}
