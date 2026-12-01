package com.aeroportal.item;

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

/**
 * 一把传送门连接器当前记住了什么。
 *
 * <p>字段就是原来的状态机，只是装载位置从「服务端 {@code Map<UUID, ...>}」搬到了<b>物品自己身上</b>：
 * <ul>
 *   <li>{@code cornerA} + {@code cornerDimension}：当前维度里已经登记、还差一个对角点的那个角点；</li>
 *   <li>{@code awaiting}：较早完成、等待配对的那扇门框；</li>
 *   <li>{@code fresh}：较晚完成、等着玩家潜行右键确认的那扇门框。</li>
 * </ul>
 *
 * <h2>为什么搬（原方案的问题）</h2>
 * <p>旧实现按玩家 UUID 存一张静态表，于是「玩家」是状态的键，而不是「物品」。
 * 玩家手里有两把连接器时，两把共用同一份选点——这正是用户报的第一个问题。
 * 存进 {@code ItemStack} 的数据组件之后，键变成物品实例本身：两把连接器、主副手、
 * 甚至两个玩家互相传递的连接器，各自记各自的。
 *
 * <h2>为什么整条状态都不可变</h2>
 * <p>每次都返回新实例，写回时整份 {@code set} 进 stack。这样不存在「改了对象却忘了写回」
 * 的中间态——那种 bug 在旧实现里不可能出现（共享引用），换了存储方式反而最容易漏。
 *
 * <h2>为什么这里允许「宽容解析」</h2>
 * <p>{@link #fromTag} 永远不会抛异常：组件数据可能来自旧存档、被数据包改坏、
 * 或被玩家用 NBT 编辑器瞎改。坏数据只应该让这把连接器「忘掉选点」，
 * 不应该在加载存档时崩掉整个玩家背包解析。
 */
public record PortalConnectorState(BlockPos cornerA, ResourceKey<Level> cornerDimension,
                                   PortalDoorGeometry awaiting, PortalDoorGeometry fresh) {

    /** 什么都没记住。所有「空」判断都以它为准，不再散落 null 检查。 */
    public static final PortalConnectorState EMPTY =
            new PortalConnectorState(null, null, null, null);

    private static final String CORNER_A = "corner_a";
    private static final String CORNER_DIMENSION = "corner_dim";
    private static final String AWAITING = "awaiting";
    private static final String FRESH = "fresh";

    public PortalConnectorState {
        // 角点与它的维度必须同生同灭：只留下半个（有坐标没维度）会让"选点属于哪个维度"变成猜谜。
        // 在这里做归一化，读取方就永远不必写 "cornerA != null && cornerDimension != null"。
        if (cornerA == null) {
            cornerDimension = null;
        }
    }

    /** 没有任何选点：既没在选角点，也没有待配对的门框。 */
    public boolean isEmpty() {
        return cornerA == null && awaiting == null && fresh == null;
    }

    /** 两扇门框都齐了，可以潜行右键建门。 */
    public boolean readyToPair() {
        return awaiting != null && fresh != null;
    }

    /**
     * 登记一个角点。
     *
     * <p>不做「换维度就清空」的判断——那是状态机的规则，留在 {@code PortalFrameBlock#selectCorner} 里，
     * 这里只做纯粹的数据替换，免得同一个规则在两层各写一遍。
     */
    public PortalConnectorState withCorner(ResourceKey<Level> dimension, BlockPos pos) {
        // immutable()：BlockPos 默认可能指向方块内部的某个可变坐标对象，进组件后会被长期持有
        return new PortalConnectorState(pos.immutable(), dimension, awaiting, fresh);
    }

    /** 丢掉正在选的那个角点，保留已完成的门框。 */
    public PortalConnectorState withoutCorner() {
        return new PortalConnectorState(null, null, awaiting, fresh);
    }

    /**
     * 记下一扇刚完成的门框，并把「选了一半」的角点清掉。
     *
     * <p>两条规则与旧实现完全一致：
     * <ul>
     *   <li>没有更早的门，或新门与它<b>同维度</b> → 新门成为 {@code awaiting}，同时作废 {@code fresh}。
     *       同维度重选必须连 {@code fresh} 一起丢：留着它，下次潜行就会把刚建的新门和一张过期的旧门
     *       配到一起，玩家完全无从察觉。</li>
     *   <li>新门在另一个维度 → 成为 {@code fresh}，等玩家潜行确认。</li>
     * </ul>
     *
     * <p>角点在这里清掉，否则下一记右键会被当成同一扇门的第三个角点。
     */
    public PortalConnectorState withCompletedDoor(PortalDoorGeometry door) {
        if (awaiting == null || awaiting.dimension().equals(door.dimension())) {
            return new PortalConnectorState(null, null, door, null);
        }
        return new PortalConnectorState(null, null, awaiting, door);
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
        return new PortalConnectorState(corner, dimension, door(tag, AWAITING), door(tag, FRESH));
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
     * 而且creative 栏里取出/放回会走组件补丁的往返，不同步的组件在这一路上会丢。
     */
    public static final StreamCodec<RegistryFriendlyByteBuf, PortalConnectorState> STREAM_CODEC =
            StreamCodec.of(
                    (RegistryFriendlyByteBuf buffer, PortalConnectorState state) -> buffer.writeNbt(state.toTag()),
                    (RegistryFriendlyByteBuf buffer) -> {
                        CompoundTag tag = buffer.readNbt();
                        return tag == null ? EMPTY : fromTag(tag);
                    });
}
