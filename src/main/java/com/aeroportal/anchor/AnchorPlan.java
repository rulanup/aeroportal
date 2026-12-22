package com.aeroportal.anchor;

import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.registry.ModDataComponents;
import com.mojang.serialization.Codec;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/** Immutable per-stack draft. All three points on one side share the same coordinate space. */
public record AnchorPlan(UUID revision, Mode mode, Side first, Side work, Pick pick) {
    public enum Mode {
        CREATE, QUICK, FRAME, MOVE, COPY, REMOVE;
        public boolean constructs() { return this == CREATE || this == QUICK || this == FRAME; }
        public String key() { return "anchor.aeroportal.mode." + name().toLowerCase(java.util.Locale.ROOT); }
        public Mode next() { return values()[(ordinal() + 1) % values().length]; }
    }

    public static final UUID NONE = new UUID(0, 0);
    public static final AnchorPlan EMPTY = new AnchorPlan(NONE, Mode.CREATE, null, null, null);

    /** Width and height are offsets from origin, never absolute world coordinates. */
    public record Side(ResourceKey<Level> dimension, UUID frame, Vec3 origin, Vec3 width, Vec3 height,
                       Vec3 normal, BlockPos corner, boolean obsidian, Vec3 pickedOrigin) {
        public Side(ResourceKey<Level> dimension, UUID frame, Vec3 origin, Vec3 width, Vec3 height,
                    Vec3 normal, BlockPos corner, boolean obsidian) {
            this(dimension, frame, origin, width, height, normal, corner, obsidian, null);
        }
        public static Side start(ResourceKey<Level> dim, UUID frame, Vec3 p) {
            return new Side(dim, frame, p, null, null, null, null, false);
        }

        public Side shape(Vec3 w, Vec3 h) {
            return new Side(dimension, frame, origin, w, h, normal, corner, obsidian);
        }

        public Mode kind() {
            if (corner != null || obsidian) return Mode.FRAME;
            return normal == null ? Mode.CREATE : Mode.QUICK;
        }

        public boolean complete() { return width != null && height != null; }
        public Vec3 center() { return origin.add(width.add(height).scale(.5)); }
        public Vec3 facing() { return width.cross(height).normalize(); }
        public Side undo() {
            if (pickedOrigin != null) {
                return new Side(dimension, frame, pickedOrigin, width, height, normal, corner, obsidian).undo();
            }
            if (obsidian) return null;
            if (corner != null) return complete()
                    ? new Side(dimension, frame, Vec3.atCenterOf(corner), null, null, null, corner, false) : null;
            if (normal != null) return complete()
                    ? new Side(dimension, frame, origin, null, null, normal, null, false) : null;
            if (height != null) return shape(width, null);
            return width == null ? null : shape(null, null);
        }

        public PortalEndpoint endpoint() {
            var space = frame == null ? FrameSpace.World.INSTANCE : new FrameSpace.SubLevel(frame);
            return new PortalEndpoint(space, vector(origin), vector(width.normalize()), vector(height.normalize()),
                    width.length(), height.length());
        }

        public static Side of(ResourceKey<Level> dim, PortalEndpoint endpoint) {
            UUID id = endpoint.space() instanceof FrameSpace.SubLevel ship ? ship.id() : null;
            return start(dim, id, vec(endpoint.localOrigin())).shape(vec(endpoint.axisW()).scale(endpoint.width()),
                    vec(endpoint.axisH()).scale(endpoint.height()));
        }

        public static Side of(PortalDoorGeometry door) {
            return start(door.dimension(), null, vec(door.origin())).shape(vec(door.axisW()).scale(door.width()),
                    vec(door.axisH()).scale(door.height()));
        }

        private CompoundTag save() {
            var tag = new CompoundTag();
            tag.putString("dim", dimension.location().toString());
            if (frame != null) tag.putUUID("frame", frame);
            put(tag, "o", origin);
            put(tag, "u", width);
            put(tag, "v", height);
            put(tag, "n", normal);
            put(tag, "picked", pickedOrigin);
            if (corner != null) tag.putLong("corner", corner.asLong());
            if (obsidian) tag.putBoolean("obsidian", true);
            return tag;
        }

        private static Side read(CompoundTag tag) {
            if (tag.isEmpty()) return null;
            ResourceLocation dim = ResourceLocation.tryParse(tag.getString("dim"));
            Vec3 o = get(tag, "o");
            if (dim == null || o == null) throw new IllegalArgumentException("Missing anchor origin");
            return new Side(ResourceKey.create(Registries.DIMENSION, dim),
                    tag.hasUUID("frame") ? tag.getUUID("frame") : null,
                    o, get(tag, "u"), get(tag, "v"), get(tag, "n"),
                    tag.contains("corner") ? BlockPos.of(tag.getLong("corner")) : null, tag.getBoolean("obsidian"),
                    get(tag, "picked"));
        }
    }

    public record Pick(UUID link, Side source, Vec3 grab, Vec3 axis) {}

    public static Vector3d vector(Vec3 v) { return new Vector3d(v.x, v.y, v.z); }
    public static Vec3 vec(Vector3d v) { return new Vec3(v.x, v.y, v.z); }

    public AnchorPlan committed() { return new AnchorPlan(UUID.randomUUID(), mode, first, work, pick); }
    public AnchorPlan clear() { return new AnchorPlan(revision, mode, null, null, null); }
    public AnchorPlan cycle() { return new AnchorPlan(revision, mode.next(), first, work, null); }
    public AnchorPlan select(Pick target) { return new AnchorPlan(revision, mode, first, work, target); }

    public boolean suspended() {
        return work != null && !work.complete() && work.kind() != mode;
    }

    public AnchorPlan undo() {
        if (pick != null) return select(null);
        if (work != null) return new AnchorPlan(revision, work.kind(), first, work.undo(), null);
        if (first != null) return new AnchorPlan(revision, first.kind(), null, first.undo(), null);
        return this;
    }

    public int stage() {
        if (pick != null) return 1;
        if (!mode.constructs() || suspended()) return 0;
        if (work != null && work.complete()) return 6;
        int count = first == null ? 0 : 3;
        if (work != null) count += work.width == null ? 1 : 2;
        return count;
    }

    public static AnchorPlan of(ItemStack stack) {
        var plan = stack.get(ModDataComponents.ANCHOR_PLAN.get());
        return plan != null ? plan : migrate(PortalConnectorItem.stateOf(stack));
    }

    public static AnchorPlan migrate(PortalConnectorState old) {
        if (old.isEmpty()) return EMPTY;
        Side a = old.awaiting() == null ? null : Side.of(old.awaiting());
        Side b = old.fresh() == null ? null : Side.of(old.fresh());
        if (b == null && old.cornerA() != null) {
            b = new Side(old.cornerDimension(), null, Vec3.atCenterOf(old.cornerA()), null, null, null, old.cornerA(), false);
        } else if (b == null && old.pending() != null) {
            var pending = old.pending();
            var plane = pending.plane();
            Vec3 o = pending.firstPoint() != null ? vec(pending.firstPoint()) : vec(plane.origin());
            // V2 could move the origin to the second click and negate axisW to make height
            // point upwards. Recover the edge from the *actual* first click to the other end.
            Vec3 edge = null;
            if (plane != null) {
                Vec3 storedOrigin = vec(plane.origin());
                edge = o.distanceToSqr(storedOrigin) < 1e-8
                        ? vec(plane.axisW()).scale(plane.width()) : storedOrigin.subtract(o);
            }
            b = new Side(pending.dimension(), null, o, edge,
                    null, pending.hasLockedDrag() ? vec(pending.normal()) : null, null, false);
        }
        return new AnchorPlan(NONE, b == null || b.complete() ? Mode.CREATE : b.kind(), a, b, null);
    }

    private static void put(CompoundTag tag, String key, Vec3 v) {
        if (v == null) return;
        tag.putDouble(key + "x", v.x);
        tag.putDouble(key + "y", v.y);
        tag.putDouble(key + "z", v.z);
    }

    private static Vec3 get(CompoundTag tag, String key) {
        if (!tag.contains(key + "x")) return null;
        return new Vec3(tag.getDouble(key + "x"), tag.getDouble(key + "y"), tag.getDouble(key + "z"));
    }

    public CompoundTag save() {
        var tag = new CompoundTag();
        tag.putUUID("revision", revision);
        tag.putString("mode", mode.name());
        if (first != null) tag.put("a", first.save());
        if (work != null) tag.put("work", work.save());
        if (pick != null) {
            tag.putUUID("target", pick.link);
            tag.put("source", pick.source.save());
            put(tag, "grab", pick.grab);
            put(tag, "axis", pick.axis);
        }
        return tag;
    }

    public static AnchorPlan read(CompoundTag tag) {
        try {
            Mode mode = Mode.valueOf(tag.getString("mode"));
            Side first = Side.read(tag.getCompound("a")), work = Side.read(tag.getCompound("work"));
            if ((first != null && !AnchorMath.valid(first)) || (work != null && !AnchorMath.validPartial(work))) return EMPTY;
            Pick pick = null;
            if (tag.hasUUID("target")) {
                Side source = Side.read(tag.getCompound("source"));
                Vec3 grab = get(tag, "grab"), axis = get(tag, "axis");
                if (AnchorMath.valid(source) && AnchorMath.finite(grab) && AnchorMath.unit(axis)) {
                    pick = new Pick(tag.getUUID("target"), source, grab, axis);
                }
            }
            return new AnchorPlan(tag.getUUID("revision"), mode, first, work, pick);
        } catch (IllegalArgumentException | NullPointerException broken) {
            return EMPTY;
        }
    }

    public static final Codec<AnchorPlan> CODEC = CompoundTag.CODEC.xmap(AnchorPlan::read, AnchorPlan::save);
    public static final StreamCodec<RegistryFriendlyByteBuf, AnchorPlan> STREAM_CODEC =
            StreamCodec.of((buf, plan) -> buf.writeNbt(plan.save()), buf -> {
                CompoundTag tag = buf.readNbt();
                return tag == null ? EMPTY : read(tag);
            });
}
