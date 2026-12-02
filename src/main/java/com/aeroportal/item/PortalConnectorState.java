package com.aeroportal.item;

import com.aeroportal.portal.DoorPlane;
import com.aeroportal.portal.PortalDoorGeometry;
import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/**
 * 一把传送门连接器当前记住了什么。
 *
 * <p>字段就是状态机，装载位置在<b>物品自己身上</b>（数据组件），不是服务端静态表：
 * <ul>
 *   <li>{@code cornerA} + {@code cornerDimension}：门框方块路径里"已登记、还差一个对角点"的角点；</li>
 *   <li>{@code awaiting}：较早完成、等待配对的那扇门；</li>
 *   <li>{@code fresh}：较晚完成、等着玩家潜行右键确认的那扇门；</li>
 *   <li>{@code pending}：自由点路径正在选的那一侧（第 1 点，或"已定平面、等第三点定高"）；</li>
 *   <li>{@code allowSameDimension}：在 {@code awaiting != null && fresh == null} 时，是否允许下一扇同维度门与 {@code awaiting} 配对（否则覆盖 {@code awaiting}）。</li>
 * </ul>
 *
 * <h2>为什么两条选点路径各留一份半成品状态</h2>
 * <p>门框路径的半成品是<b>一个方块坐标</b>（第二个角点要按方块内腔算，必须有 BlockPos 语义），
 * 自由点路径的半成品是<b>连续坐标 + 一个已定平面</b>。两者的推进规则完全不同
 * （前者一个点就有意义，后者要点满三个），把其中一种硬塞进另一种的字段里，
 * 只会让"这个字段现在表示什么"取决于某个隐含的模式标志。分成两个互斥字段、
 * 并规定「开始一种选段就清掉另一种」（见 {@link #withCorner} / {@link #withPending}），
 * 读代码的人不需要再心算模式。
 *
 * <h2>为什么整条状态都不可变</h2>
 * <p>每次都返回新实例，写回时整份 {@code set} 进 stack。这样不存在「改了对象却忘了写回」
 * 的中间态——那种 bug 在共享引用的旧实现里不可能出现，换了存储方式反而最容易漏。
 *
 * <h2>为什么这里允许「宽容解析」</h2>
 * <p>{@link #fromTag} 永远不会抛异常：组件数据可能来自旧存档、被数据包改坏、
 * 或被玩家用 NBT 编辑器瞎改。坏数据只应该让这把连接器「忘掉选点」，
 * 不应该在加载存档时崩掉整个玩家背包解析。
 */
public record PortalConnectorState(BlockPos cornerA, ResourceKey<Level> cornerDimension,
                                   PortalDoorGeometry awaiting, PortalDoorGeometry fresh,
                                   PendingSide pending, boolean allowSameDimension) {

    /** 什么都没记住。所有「空」判断都以它为准，不再散落 null 检查。 */
    public static final PortalConnectorState EMPTY =
            new PortalConnectorState(null, null, null, null, null, false);

    private static final String CORNER_A = "corner_a";
    private static final String CORNER_DIMENSION = "corner_dim";
    private static final String AWAITING = "awaiting";
    private static final String FRESH = "fresh";
    private static final String PENDING = "pending";
    private static final String ALLOW_SAME_DIMENSION = "allow_same_dim";

    public PortalConnectorState {
        // 角点与它的维度必须同生同灭：只留下半个（有坐标没维度）会让"选点属于哪个维度"变成猜谜。
        // 在这里做归一化，读取方就永远不必写 "cornerA != null && cornerDimension != null"。
        if (cornerA == null) {
            cornerDimension = null;
        }
        // 半成品自由点同理：点属于哪个维度是它存在的前提，没有维度就当它不存在
        if (pending != null && pending.dimension() == null) {
            pending = null;
        }
        // 同维配对开关只在「已锁定第一扇门、尚未完成第二扇门」时有意义；
        // 没有门 A 或两扇门都已就绪时强制归零，避免残留标志污染后续选门
        if (awaiting == null || fresh != null) {
            allowSameDimension = false;
        }
    }

    /** 不显式指定 {@code allowSameDimension} 时默认为 {@code false}。 */
    public PortalConnectorState(BlockPos cornerA, ResourceKey<Level> cornerDimension,
                                PortalDoorGeometry awaiting, PortalDoorGeometry fresh,
                                PendingSide pending) {
        this(cornerA, cornerDimension, awaiting, fresh, pending, false);
    }

    /**
     * 自由点路径的半成品选点。
     *
     * <p>{@code firstPoint} 是这一侧已经点下的第一个点；{@code plane} 在第二个点落下后才有值。
     * 为什么定了平面还要留着第一个点：撤销（左键）要能退回"只点了第一个点"的状态，
     * 而平面本身记的是矩形原点，未必等于第一个点（符号归一时原点会被换到另一端）。
     */
    public record PendingSide(ResourceKey<Level> dimension, Vector3d firstPoint, DoorPlane plane, Vector3d normal) {

        private static final String DIMENSION = "dim";
        private static final String FIRST_POINT = "p1";
        private static final String PLANE = "plane";
        private static final String NORMAL = "n";

        public PendingSide {
            if (firstPoint != null) {
                firstPoint = new Vector3d(firstPoint);
            }
            if (normal != null) {
                normal = new Vector3d(normal);
            }
        }

        public PendingSide(ResourceKey<Level> dimension, Vector3d firstPoint, DoorPlane plane) {
            this(dimension, firstPoint, plane, null);
        }

        /** 是否处于平面锁定两点拉框的中间态（已锁起点与锁定法向量）。 */
        public boolean hasLockedDrag() {
            return firstPoint != null && normal != null && plane == null;
        }

        /** 只剩第一个点（撤销掉平面）；第一个点也可能没有，就退化成"这一个点保留"。 */
        public PendingSide withoutPlane() {
            return new PendingSide(dimension, firstPoint, null, normal);
        }

        public PendingSide withPlane(DoorPlane newPlane) {
            return new PendingSide(dimension, firstPoint, newPlane, normal);
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putString(DIMENSION, dimension.location().toString());
            if (firstPoint != null) {
                tag.putDouble(FIRST_POINT + "x", firstPoint.x);
                tag.putDouble(FIRST_POINT + "y", firstPoint.y);
                tag.putDouble(FIRST_POINT + "z", firstPoint.z);
            }
            if (plane != null) {
                tag.put(PLANE, plane.toTag());
            }
            if (normal != null) {
                tag.putDouble(NORMAL + "x", normal.x);
                tag.putDouble(NORMAL + "y", normal.y);
                tag.putDouble(NORMAL + "z", normal.z);
            }
            return tag;
        }

        /** 从 NBT 还原；维度解析不了或几何坏掉都返回 {@code null}（= 这一侧没在选）。 */
        public static PendingSide fromTag(CompoundTag tag) {
            ResourceLocation dimensionId = ResourceLocation.tryParse(tag.getString(DIMENSION));
            if (dimensionId == null) {
                return null;
            }
            ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION, dimensionId);
            Vector3d firstPoint = null;
            if (tag.contains(FIRST_POINT + "x")) {
                firstPoint = new Vector3d(tag.getDouble(FIRST_POINT + "x"),
                        tag.getDouble(FIRST_POINT + "y"), tag.getDouble(FIRST_POINT + "z"));
            }
            DoorPlane plane = null;
            CompoundTag planeTag = tag.getCompound(PLANE);
            if (!planeTag.isEmpty()) {
                try {
                    plane = DoorPlane.fromTag(planeTag);
                } catch (RuntimeException broken) {
                    // 坏几何直接降级成"还没有平面"：玩家顶多重选一次，总比留一扇进不去的门好
                    plane = null;
                }
            }
            Vector3d normal = null;
            if (tag.contains(NORMAL + "x")) {
                normal = new Vector3d(tag.getDouble(NORMAL + "x"),
                        tag.getDouble(NORMAL + "y"), tag.getDouble(NORMAL + "z"));
            }
            if (firstPoint == null && plane == null) {
                return null;
            }
            return new PendingSide(dimension, firstPoint, plane, normal);
        }
    }

    /** 没有任何选点：既没在选，也没有待配对的门。 */
    public boolean isEmpty() {
        return cornerA == null && awaiting == null && fresh == null && pending == null && !allowSameDimension;
    }

    /** 两扇门都齐了，可以潜行右键建门。 */
    public boolean readyToPair() {
        return awaiting != null && fresh != null;
    }

    /**
     * 登记一个门框角点。
     *
     * <p>顺手清掉自由点半成品：一次选段只能属于一种模式。留着另一条路径的半成品，
     * 下一次右键该走哪条规则就得靠玩家猜（"我上一步点的是方块还是空气？"）。
     */
    public PortalConnectorState withCorner(ResourceKey<Level> dimension, BlockPos pos) {
        // immutable()：BlockPos 默认可能指向方块内部的某个可变坐标对象，进组件后会被长期持有
        return new PortalConnectorState(pos.immutable(), dimension, awaiting, fresh, null, allowSameDimension);
    }

    /** 丢掉正在选的门框角点，保留已完成的门与自由点半成品。 */
    public PortalConnectorState withoutCorner() {
        return new PortalConnectorState(null, null, awaiting, fresh, pending, allowSameDimension);
    }

    /**
     * 登记/推进自由点路径的半成品选点。
     *
     * <p>与 {@link #withCorner} 对称：进入自由点模式就作废门框角点。
     */
    public PortalConnectorState withPending(PendingSide side) {
        return new PortalConnectorState(null, null, awaiting, fresh, side, allowSameDimension);
    }

    /** 丢掉自由点半成品（门框角点与已完成的门不动）。 */
    public PortalConnectorState withoutPending() {
        return new PortalConnectorState(cornerA, cornerDimension, awaiting, fresh, null, allowSameDimension);
    }

    /**
     * 在「已锁定门 A、尚未完成门 B」状态下切换同维配对开关。
     *
     * <p>其他状态下开关没有意义，原样返回 {@code this}。
     */
    public PortalConnectorState withToggledSameDimension() {
        if (awaiting == null || fresh != null) {
            return this;
        }
        return new PortalConnectorState(cornerA, cornerDimension, awaiting, null, pending, !allowSameDimension);
    }

    /**
     * 记下一扇刚完成的门，并把"选了一半"的内容清掉（角点与自由点都清）。
     *
     * <ul>
     *   <li>{@code awaiting == null} 或 {@code fresh != null}（已满两门再建新门）：
     *       重置为 {@code (null, null, door, null, null, false)}，作废旧状态。</li>
     *   <li>{@code awaiting != null && fresh == null}：若新门与 {@code awaiting} 异维度，
     *       或同维度且 {@code allowSameDimension == true}，进入 {@code (null, null, awaiting, door, null, false)}；
     *       否则同维默认覆盖为 {@code (null, null, door, null, null, false)}。</li>
     * </ul>
     *
     * <p>半成品在这里清掉：门已经完成，留着半截选点只会让下一记右键接在同一扇门上。
     */
    public PortalConnectorState withCompletedDoor(PortalDoorGeometry door) {
        if (awaiting == null || fresh != null) {
            return new PortalConnectorState(null, null, door, null, null, false);
        }
        boolean differentDimension = !awaiting.dimension().equals(door.dimension());
        if (differentDimension || allowSameDimension) {
            return new PortalConnectorState(null, null, awaiting, door, null, false);
        }
        return new PortalConnectorState(null, null, door, null, null, false);
    }

    /**
     * 撤销最近一步选点；已经空了就返回 {@link #EMPTY}。
     *
     * <p>顺序按"最近做的先撤"：半成品自由点（先退平面、再退第一个点）→ 门框角点 →
     * 较晚完成的那扇门 → 较早完成的那扇门。这样左键可以一步步把状态退回去，
     * 而不是只能整把清空——清空是潜行左键（{@code EMPTY}）。
     */
    public PortalConnectorState undo() {
        if (pending != null) {
            if (pending.plane() != null) {
                // 只退掉"平面已定"这一步，第一个点还在
                return new PortalConnectorState(cornerA, cornerDimension, awaiting, fresh,
                        pending.withoutPlane(), allowSameDimension);
            }
            return new PortalConnectorState(cornerA, cornerDimension, awaiting, fresh, null, allowSameDimension);
        }
        if (cornerA != null) {
            return withoutCorner();
        }
        if (fresh != null) {
            return new PortalConnectorState(cornerA, cornerDimension, awaiting, null, null, false);
        }
        if (awaiting != null) {
            return new PortalConnectorState(cornerA, cornerDimension, null, null, null, false);
        }
        return EMPTY;
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        if (cornerA != null) {
            tag.putIntArray(CORNER_A, new int[]{cornerA.getX(), cornerA.getY(), cornerA.getZ()});
            tag.putString(CORNER_DIMENSION, cornerDimension.location().toString());
        }
        if (awaiting != null) {
            tag.put(AWAITING, awaiting.toTag());
        }
        if (fresh != null) {
            tag.put(FRESH, fresh.toTag());
        }
        if (pending != null) {
            tag.put(PENDING, pending.toTag());
        }
        if (allowSameDimension) {
            tag.putBoolean(ALLOW_SAME_DIMENSION, true);
        }
        return tag;
    }

    /** 从 NBT 还原；任何看不懂的部分都降级成「没有」，绝不抛异常（理由见类注释）。 */
    public static PortalConnectorState fromTag(CompoundTag tag) {
        BlockPos corner = null;
        ResourceKey<Level> dimension = null;
        int[] xyz = tag.getIntArray(CORNER_A);
        ResourceLocation dimensionId = ResourceLocation.tryParse(tag.getString(CORNER_DIMENSION));
        if (xyz.length == 3 && dimensionId != null) {
            corner = new BlockPos(xyz[0], xyz[1], xyz[2]);
            dimension = ResourceKey.create(Registries.DIMENSION, dimensionId);
        }
        return new PortalConnectorState(corner, dimension,
                door(tag, AWAITING), door(tag, FRESH), pending(tag),
                tag.getBoolean(ALLOW_SAME_DIMENSION));
    }

    /**
     * 读一扇门框；缺失或坏掉都返回 {@code null}（= 这一侧没记录）。
     *
     * <p>只 catch {@link RuntimeException}：维度 id 坏、几何字段缺失都属于这一类。
     * {@link Error}（OOM 等）不该被吞掉。
     */
    private static PortalDoorGeometry door(CompoundTag tag, String key) {
        CompoundTag door = tag.getCompound(key);
        if (door.isEmpty()) {
            return null;
        }
        try {
            return PortalDoorGeometry.fromTag(door);
        } catch (RuntimeException broken) {
            return null;
        }
    }

    /** 读自由点半成品；与 {@link #door} 同样的宽容策略。 */
    private static PendingSide pending(CompoundTag tag) {
        CompoundTag pending = tag.getCompound(PENDING);
        if (pending.isEmpty()) {
            return null;
        }
        try {
            return PendingSide.fromTag(pending);
        } catch (RuntimeException broken) {
            return null;
        }
    }

    /**
     * 存档用的 Codec：直接以「一个 NBT 复合标签」为中间表示。
     *
     * <p>没有用 {@code RecordCodecBuilder} 拼字段，是因为这份数据的字段一半是可空的嵌套几何，
     * 用字段级 codec 拼出来的 schema 与 {@link #toTag} 会变成两份需要同步维护的格式；
     * 而 NBT 是我们真正落盘的东西，让它成为唯一格式，就只有一个地方会写错。
     */
    public static final Codec<PortalConnectorState> CODEC =
            CompoundTag.CODEC.xmap(PortalConnectorState::fromTag, PortalConnectorState::toTag);

    /**
     * 网络同步用的 StreamCodec。
     *
     * <p>组件要不要同步？要：物品在客户端也要能显示（将来加 tooltip/HUD 时不必再改协议），
     * 而且 creative 栏里取出/放回会走组件补丁的往返，不同步的组件在这一路上会丢。
     */
    public static final StreamCodec<RegistryFriendlyByteBuf, PortalConnectorState> STREAM_CODEC =
            StreamCodec.of(
                    (RegistryFriendlyByteBuf buffer, PortalConnectorState state) -> buffer.writeNbt(state.toTag()),
                    (RegistryFriendlyByteBuf buffer) -> {
                        CompoundTag tag = buffer.readNbt();
                        return tag == null ? EMPTY : fromTag(tag);
                    });
}
