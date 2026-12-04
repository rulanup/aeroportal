package com.aeroportal.item;

import com.aeroportal.portal.DoorPlane;
import com.aeroportal.portal.PortalDoorGeometry;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.connection.ConnectionType;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连接器选点状态：存进 {@code ItemStack} 数据组件之后的行为契约。
 *
 * <h2>为什么这些断言值得存在</h2>
 * <p>本测试的核心是最后一条：<b>两个 ItemStack 互不影响</b>。它直接钉住用户报的那个 bug
 * ——旧实现把状态按玩家 UUID 存进静态表，于是同一个人的两把连接器共用一份选点。
 * 只要状态真的落在 stack 自己身上，这条就不可能失败；一旦有人把它改回某个静态缓存
 * （哪怕只是"为性能加一层 memo"），这条会立刻红。
 *
 * <h2>为什么读/写要经过 {@link PortalConnectorItem#read}/{@link PortalConnectorItem#write} 的显式类型重载</h2>
 * <p>生产用的组件类型 {@code ModDataComponents.CONNECTOR_STATE} 是一个 {@code DeferredHolder}：
 * 纯 JUnit 里 mod 的注册事件不会跑，取不到它的值。所以测试自建一个<b>同类型</b>的
 * {@code DataComponentType} 重新走一遍生产代码。若测试自己另写一遍 set/get，
 * 那测到的就只是"ItemStack 能存东西"这个众所周知的事实。
 *
 * <h2>为什么载体用 {@code Items.STICK}</h2>
 * <p>测试环境的注册表已经 bootstrap 并冻结（实测 {@code new Item(...)} 会抛
 * "Registry is already frozen"），所以只能拿一个已经注册好的原版物品当载体。
 * 载体是谁与协议无关：组件是按类型查的，不是按物品。
 */
class PortalConnectorStateTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");
    private static final ResourceKey<Level> END = dimension("minecraft:the_end");

    /**
     * 测试自己的组件类型，语义与生产一致（persistent + networkSynchronized 都给）。
     *
     * <p>不给 {@code networkSynchronized} 也能编译，但那样一来生产里"同步时组件被丢掉"这类问题
     * 在本测试里就复现不出来——而且 StreamCodec 的往返测试也跑不了。
     */
    private static final DataComponentType<PortalConnectorState> TYPE =
            DataComponentType.<PortalConnectorState>builder()
                    .persistent(PortalConnectorState.CODEC)
                    .networkSynchronized(PortalConnectorState.STREAM_CODEC)
                    .build();

    private static ResourceKey<Level> dimension(String id) {
        // 用 ResourceKey.create 现造，不碰 Level.OVERWORLD：后者会触发注册表静态初始化
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }

    private static ItemStack newStack() {
        return new ItemStack(Items.STICK);
    }

    /** 造一扇门框；几何数值固定，断言失败时可直接比对。 */
    private static PortalDoorGeometry door(ResourceKey<Level> dimension, BlockPos cornerA) {
        return new PortalDoorGeometry(dimension, cornerA, cornerA.offset(2, 3, 0),
                new Vector3d(cornerA.getX() + 1.0, cornerA.getY() + 1.0, cornerA.getZ() + 0.5),
                new Vector3d(1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0);
    }

    // ---------------------------------------------------------------- 组件读写

    @Test
    void emptyStackReadsAsEmptyState() {
        ItemStack stack = newStack();

        PortalConnectorState state = PortalConnectorItem.read(stack, TYPE);

        // 从未写过组件的物品必须读成"空"，而不是 null：调用方不该到处判空
        assertNotNull(state);
        assertTrue(state.isEmpty());
        assertNull(state.cornerA());
        assertFalse(stack.has(TYPE), "读取不该顺手在物品上创建组件");
    }

    @Test
    void writtenStateReadsBackUnchanged() {
        // 形态一：只有正在选的角点。注意角点和门框互斥（完成门框时角点会被清掉），
        // 所以两种形态分开验，不能塞进同一个状态里
        ItemStack stack = newStack();
        PortalConnectorState original = PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(10, 64, -3));

        PortalConnectorItem.write(stack, TYPE, original);
        PortalConnectorState readBack = PortalConnectorItem.read(stack, TYPE);

        // 整条 record 相等：角点 + 维度都在这一个断言里
        assertEquals(original, readBack);
        assertEquals(new BlockPos(10, 64, -3), readBack.cornerA());
        assertEquals(OVERWORLD, readBack.cornerDimension());

        // 形态二：一扇已完成的门框（几何参数是这一形态里最容易写丢的部分）
        ItemStack doorStack = newStack();
        PortalDoorGeometry door = door(NETHER, new BlockPos(1, 70, 1));
        PortalConnectorState withDoor = PortalConnectorState.EMPTY.withCompletedDoor(door);

        PortalConnectorItem.write(doorStack, TYPE, withDoor);
        PortalConnectorState doorBack = PortalConnectorItem.read(doorStack, TYPE);

        assertEquals(withDoor, doorBack);
        assertEquals(door, doorBack.awaiting());
        assertNull(doorBack.cornerA());
        assertEquals(NETHER, doorBack.awaiting().dimension());
        assertEquals(2.0, doorBack.awaiting().width());
        assertEquals(3.0, doorBack.awaiting().height());
        // 几何里的向量是可变对象：写读之后仍是同样的值（防御性拷贝没有把引用漏出去）
        assertEquals(new Vector3d(1.0, 0.0, 0.0), doorBack.awaiting().axisW());
    }

    @Test
    void clearingRemovesTheComponentEntirely() {
        ItemStack stack = newStack();
        PortalConnectorItem.write(stack, TYPE, PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(0, 64, 0)));
        assertTrue(stack.has(TYPE));

        PortalConnectorItem.write(stack, TYPE, PortalConnectorState.EMPTY);

        assertTrue(PortalConnectorItem.read(stack, TYPE).isEmpty());
        // 必须是"删掉组件"，不是"存一个空状态"：后者会让物品 NBT 永远挂着一个空标签，
        // 也会让"用过的空连接器"和全新的在 isSameItemSameComponents 下被判成不同
        assertFalse(stack.has(TYPE), "清空后物品上不该还留着这个组件");
    }

    /**
     * 直接钉住用户报的第一个问题：两把连接器必须各记各的。
     */
    @Test
    void twoStacksDoNotShareState() {
        ItemStack first = newStack();
        ItemStack second = newStack();

        PortalConnectorItem.write(first, TYPE, PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(5, 64, 5)));

        // 写了第一把之后，第二把必须完全没有状态（旧实现在这里是"同玩家 → 同一份"）
        assertTrue(PortalConnectorItem.read(second, TYPE).isEmpty(),
                "另一把连接器读到了不属于它的选点");
        assertFalse(second.has(TYPE));

        PortalConnectorItem.write(second, TYPE, PortalConnectorState.EMPTY
                .withCorner(NETHER, new BlockPos(-7, 32, 9)));

        // 两把各自保留自己的角点与维度，互不覆盖
        assertEquals(new BlockPos(5, 64, 5), PortalConnectorItem.read(first, TYPE).cornerA());
        assertEquals(OVERWORLD, PortalConnectorItem.read(first, TYPE).cornerDimension());
        assertEquals(new BlockPos(-7, 32, 9), PortalConnectorItem.read(second, TYPE).cornerA());
        assertEquals(NETHER, PortalConnectorItem.read(second, TYPE).cornerDimension());

        // 清空其中一把不能波及另一把
        PortalConnectorItem.write(first, TYPE, PortalConnectorState.EMPTY);
        assertTrue(PortalConnectorItem.read(first, TYPE).isEmpty());
        assertFalse(PortalConnectorItem.read(second, TYPE).isEmpty(),
                "清空一把连接器时把另一把也清了");
    }

    // ---------------------------------------------------------------- 状态机

    @Test
    void firstCompletedDoorWaitsForPairing() {
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(0, 64, 0))
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)));

        assertNotNull(state.awaiting());
        assertNull(state.fresh());
        assertFalse(state.readyToPair(), "只有一扇门时不该认为可以建门");
        // 角点交接给门框之后必须清掉，否则下一记右键会被当成同一扇门的第三个角点
        assertNull(state.cornerA());
        assertNull(state.cornerDimension());
    }

    @Test
    void sameDimensionCompletionReplacesAwaitingAndDropsFresh() {
        PortalConnectorState paired = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withCompletedDoor(door(NETHER, new BlockPos(0, 64, 0)));
        assertTrue(paired.readyToPair());

        PortalDoorGeometry reselected = door(OVERWORLD, new BlockPos(20, 64, 20));
        PortalConnectorState after = paired.withCompletedDoor(reselected);

        // 同维度重选 = 覆盖 awaiting，并把 fresh 一起作废：
        // 留着 fresh，下次潜行就会把刚建的新门和一张过期的旧门配到一起，玩家无从察觉
        assertEquals(reselected, after.awaiting());
        assertNull(after.fresh());
        assertFalse(after.readyToPair());
    }

    @Test
    void otherDimensionCompletionFillsFresh() {
        PortalDoorGeometry first = door(OVERWORLD, new BlockPos(0, 64, 0));
        PortalDoorGeometry second = door(NETHER, new BlockPos(8, 70, 8));

        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCompletedDoor(first)
                .withCompletedDoor(second);

        assertEquals(first, state.awaiting());
        assertEquals(second, state.fresh());
        assertTrue(state.readyToPair());
    }

    // ---------------------------------------------------------------- 序列化

    @Test
    void nbtRoundTripKeepsEveryField() {
        PortalDoorGeometry never = door(NETHER, new BlockPos(-4, 40, 12));
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(1, 2, 3))
                .withCompletedDoor(never);

        CompoundTag tag = state.toTag();
        PortalConnectorState decoded = PortalConnectorState.fromTag(tag);

        // 存档靠这条路径：一个字段丢了就是"重启之后选点不见了一半"
        assertEquals(state, decoded);
        assertEquals(new Vector3d(never.origin()), decoded.awaiting().origin());
        assertEquals(never.width(), decoded.awaiting().width());
        assertEquals(never.height(), decoded.awaiting().height());
        assertEquals(never.a(), decoded.awaiting().a());
        assertEquals(never.b(), decoded.awaiting().b());
    }

    @Test
    void emptyStateRoundTripsToEmptyTag() {
        CompoundTag tag = PortalConnectorState.EMPTY.toTag();

        // 空状态不该写出任何键：用了就丢的物品不该在存档里留垃圾
        assertTrue(tag.isEmpty());
        assertTrue(PortalConnectorState.fromTag(tag).isEmpty());
    }

    @Test
    void brokenDataDecodesToEmptyInsteadOfThrowing() {
        // 组件数据可能来自旧存档、被数据包改坏、被 NBT 编辑器手改。
        // 坏数据只应该让这把连接器"忘掉选点"，不该在加载玩家背包时抛异常。
        CompoundTag badDimension = new CompoundTag();
        badDimension.putIntArray("corner_a", new int[]{1, 2, 3});
        badDimension.putString("corner_dim", "not a resource location");
        assertTrue(PortalConnectorState.fromTag(badDimension).isEmpty());

        CompoundTag shortCorner = new CompoundTag();
        shortCorner.putIntArray("corner_a", new int[]{1, 2}); // 少一个坐标
        shortCorner.putString("corner_dim", "minecraft:overworld");
        assertNull(PortalConnectorState.fromTag(shortCorner).cornerA());

        CompoundTag brokenDoor = new CompoundTag();
        CompoundTag awaiting = new CompoundTag();
        awaiting.putString("dim", "not a resource location");
        brokenDoor.put("awaiting", awaiting);
        PortalConnectorState decoded = PortalConnectorState.fromTag(brokenDoor);
        assertNull(decoded.awaiting(), "坏掉的门框应该降级成'没有'，而不是留下半个几何");
    }

    @Test
    void codecRoundTripsThroughNbtOps() {
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCorner(OVERWORLD, new BlockPos(3, 4, 5));

        // 走组件真正使用的 Codec（persistent 就是它），而不是只测手写的 toTag/fromTag
        var encoded = PortalConnectorState.CODEC.encodeStart(NbtOps.INSTANCE, state);
        assertTrue(encoded.result().isPresent(), "encode 失败：" + encoded);

        var decoded = PortalConnectorState.CODEC.parse(NbtOps.INSTANCE, encoded.result().get());
        assertTrue(decoded.result().isPresent(), "decode 失败：" + decoded);
        assertEquals(state, decoded.result().get());
    }

    // ------------------------------------------------ 自由点（三点）选段

    /** 一扇"已定平面、等第三点"的半成品；几何值固定，断言失败时可直接比对。 */
    private static PortalConnectorState.PendingSide pendingPlane(ResourceKey<Level> dimension) {
        DoorPlane plane = new DoorPlane(new Vector3d(1.0, 64.0, 2.0),
                new Vector3d(1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 2.0, 2.0);
        return new PortalConnectorState.PendingSide(dimension, new Vector3d(1.0, 64.0, 2.0), plane);
    }

    @Test
    void pendingPlaneRoundTripsThroughNbt() {
        PortalConnectorState state = PortalConnectorState.EMPTY.withPending(pendingPlane(NETHER));

        PortalConnectorState decoded = PortalConnectorState.fromTag(state.toTag());

        // 选中的三点状态要跨存档：丢了它玩家就得从第一个点重选
        assertEquals(state, decoded);
        assertNotNull(decoded.pending());
        assertEquals(NETHER, decoded.pending().dimension());
        assertEquals(new Vector3d(1.0, 64.0, 2.0), decoded.pending().firstPoint());
        assertEquals(2.0, decoded.pending().plane().width());
        assertEquals(new Vector3d(0.0, 1.0, 0.0), decoded.pending().plane().axisH());
    }

    @Test
    void pendingFirstPointRoundTripsWithoutPlane() {
        PortalConnectorState state = PortalConnectorState.EMPTY.withPending(
                new PortalConnectorState.PendingSide(OVERWORLD, new Vector3d(0.5, 64.0, -0.5), null));

        PortalConnectorState decoded = PortalConnectorState.fromTag(state.toTag());

        assertEquals(state, decoded);
        assertNull(decoded.pending().plane(), "只点了一个点时不该凭空长出一个平面");
    }

    @Test
    void completedDoorClearsPendingPoints() {
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withPending(pendingPlane(OVERWORLD))
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)));

        // 门已经完成，留着半截选点只会让下一次点击接在同一扇门上
        assertNull(state.pending(), "完成一扇门之后半成品选点必须清掉");
        assertNotNull(state.awaiting());
    }

    @Test
    void cornerAndPendingAreMutuallyExclusive() {
        // 一次选段只能属于一种模式：否则"下一次右键走哪条规则"要靠玩家猜
        PortalConnectorState withPending = PortalConnectorState.EMPTY.withCorner(OVERWORLD, new BlockPos(1, 64, 1))
                .withPending(pendingPlane(OVERWORLD));
        assertNull(withPending.cornerA(), "开始自由点选段必须作废门框角点");
        assertNotNull(withPending.pending());

        PortalConnectorState withCorner = PortalConnectorState.EMPTY.withPending(pendingPlane(OVERWORLD))
                .withCorner(OVERWORLD, new BlockPos(2, 64, 2));
        assertNull(withCorner.pending(), "开始门框选段必须作废自由点半成品");
        assertEquals(new BlockPos(2, 64, 2), withCorner.cornerA());
    }

    @Test
    void undoTakesBackOneStepAtATime() {
        // 半成品自由点 → 先退平面（回到"只点了第一个点"），再退第一个点
        PortalConnectorState withPlane = PortalConnectorState.EMPTY.withPending(pendingPlane(OVERWORLD));
        PortalConnectorState withoutPlane = withPlane.undo();
        assertNotNull(withoutPlane.pending(), "退平面不该连第一个点一起丢");
        assertNull(withoutPlane.pending().plane());
        assertEquals(new Vector3d(1.0, 64.0, 2.0), withoutPlane.pending().firstPoint());

        PortalConnectorState empty = withoutPlane.undo();
        assertNull(empty.pending());
        assertTrue(empty.isEmpty());

        // 门框角点 → 退掉即空
        PortalConnectorState corner = PortalConnectorState.EMPTY.withCorner(OVERWORLD, new BlockPos(0, 64, 0));
        assertTrue(corner.undo().isEmpty());

        // 两扇已完成的门 → 先退较晚的那扇，再退较早的那扇
        PortalConnectorState paired = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withCompletedDoor(door(NETHER, new BlockPos(0, 64, 0)));
        PortalConnectorState onlyAwaiting = paired.undo();
        assertNotNull(onlyAwaiting.awaiting(), "较早那扇门不该被一起退掉");
        assertNull(onlyAwaiting.fresh());
        assertTrue(onlyAwaiting.undo().isEmpty());
    }

    @Test
    void brokenPendingDecodesToNothing() {
        // 平面被手改成非单位轴：只应该丢掉这个半成品，不该在加载背包时抛异常
        CompoundTag tag = new CompoundTag();
        CompoundTag pending = new CompoundTag();
        pending.putString("dim", "minecraft:overworld");
        CompoundTag plane = new CompoundTag();
        plane.putDouble("wx", 3.0); // 非单位轴
        plane.putDouble("wy", 0.0);
        plane.putDouble("wz", 0.0);
        plane.putDouble("hx", 0.0);
        plane.putDouble("hy", 1.0);
        plane.putDouble("hz", 0.0);
        plane.putDouble("width", 2.0);
        plane.putDouble("height", 2.0);
        pending.put("plane", plane);
        tag.put("pending", pending);

        assertNull(PortalConnectorState.fromTag(tag).pending(), "坏掉的平面必须降级成'没有平面'");
    }

    @Test
    void sameDimensionDefaultOverwritesAwaiting() {
        PortalDoorGeometry first = door(OVERWORLD, new BlockPos(0, 64, 0));
        PortalDoorGeometry second = door(OVERWORLD, new BlockPos(20, 64, 20));

        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCompletedDoor(first)
                .withCompletedDoor(second);

        assertFalse(state.allowSameDimension());
        assertEquals(second, state.awaiting());
        assertNull(state.fresh());
        assertFalse(state.readyToPair());
    }

    @Test
    void sameDimensionPairsWhenSwitchIsEnabled() {
        PortalDoorGeometry first = door(OVERWORLD, new BlockPos(0, 64, 0));
        PortalDoorGeometry second = door(OVERWORLD, new BlockPos(20, 64, 20));

        PortalConnectorState awaiting = PortalConnectorState.EMPTY.withCompletedDoor(first);
        assertFalse(awaiting.allowSameDimension());

        PortalConnectorState enabled = awaiting.withToggledSameDimension();
        assertTrue(enabled.allowSameDimension());
        assertEquals(first, enabled.awaiting());
        assertNull(enabled.fresh());

        // 开始为第二扇门选角点或自由点时，开关必须保留到门完成那一刻
        PortalConnectorState withSecondCorner = enabled.withCorner(OVERWORLD, new BlockPos(20, 64, 20));
        assertTrue(withSecondCorner.allowSameDimension());
        PortalConnectorState withSecondPending = enabled.withPending(pendingPlane(OVERWORLD));
        assertTrue(withSecondPending.allowSameDimension());

        PortalConnectorState paired = withSecondPending.withCompletedDoor(second);
        assertEquals(first, paired.awaiting());
        assertEquals(second, paired.fresh());
        assertTrue(paired.readyToPair());
        assertFalse(paired.allowSameDimension(), "配对进入 fresh 后开关应复位为 false");
        assertNull(paired.pending());
        assertNull(paired.cornerA());
    }

    @Test
    void sameDimensionToggleOnlyWorksWhileOnlyAwaitingIsPresent() {
        // 空状态或已满两门时，切换开关应是空操作
        assertFalse(PortalConnectorState.EMPTY.withToggledSameDimension().allowSameDimension());

        PortalConnectorState awaiting = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)));
        PortalConnectorState toggledOn = awaiting.withToggledSameDimension();
        assertTrue(toggledOn.allowSameDimension());
        PortalConnectorState toggledOff = toggledOn.withToggledSameDimension();
        assertFalse(toggledOff.allowSameDimension());

        PortalConnectorState paired = toggledOn.withCompletedDoor(door(OVERWORLD, new BlockPos(10, 64, 10)));
        assertTrue(paired.readyToPair());
        assertFalse(paired.withToggledSameDimension().allowSameDimension());
    }

    @Test
    void completedDoorWhenAlreadyPairedResetsOldStateEvenAcrossDimensions() {
        PortalConnectorState paired = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withCompletedDoor(door(NETHER, new BlockPos(0, 64, 0)));
        assertTrue(paired.readyToPair());

        // 第三扇门无论同维度还是异维度（例如末地），都必须作废旧的两扇门、重置为新 awaiting
        PortalDoorGeometry third = door(END, new BlockPos(4, 64, 4));
        PortalConnectorState reset = paired.withCompletedDoor(third);

        assertEquals(third, reset.awaiting());
        assertNull(reset.fresh());
        assertFalse(reset.readyToPair());
        assertFalse(reset.allowSameDimension());
    }

    @Test
    void streamCodecAndNbtRoundTripAllowSameDimension() {
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withToggledSameDimension();
        assertTrue(state.allowSameDimension());

        PortalConnectorState fromNbt = PortalConnectorState.fromTag(state.toTag());
        assertEquals(state, fromNbt);
        assertTrue(fromNbt.allowSameDimension());

        var encoded = PortalConnectorState.CODEC.encodeStart(NbtOps.INSTANCE, state);
        assertTrue(encoded.result().isPresent());
        var decoded = PortalConnectorState.CODEC.parse(NbtOps.INSTANCE, encoded.result().get());
        assertEquals(state, decoded.result().orElseThrow());

        RegistryFriendlyByteBuf buffer =
                new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY, ConnectionType.NEOFORGE);
        try {
            PortalConnectorState.STREAM_CODEC.encode(buffer, state);
            PortalConnectorState wireDecoded = PortalConnectorState.STREAM_CODEC.decode(buffer);
            assertEquals(state, wireDecoded);
            assertTrue(wireDecoded.allowSameDimension());
        } finally {
            buffer.release();
        }
    }

    @Test
    void undoClearsAllowSameDimensionWhenDroppingAwaiting() {
        PortalConnectorState awaiting = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withToggledSameDimension();
        PortalConnectorState afterUndo = awaiting.undo();
        assertTrue(afterUndo.isEmpty());
        assertFalse(afterUndo.allowSameDimension());
    }

    @Test
    void streamCodecRoundTripsOverTheWire() {
        PortalConnectorState state = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)))
                .withCompletedDoor(door(NETHER, new BlockPos(0, 64, 0)));

        // 三参构造是 NeoForge 现在推荐的写法：两参版本已标记过时（它假定连接类型为 NEOFORGE）
        RegistryFriendlyByteBuf buffer =
                new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY, ConnectionType.NEOFORGE);
        try {
            PortalConnectorState.STREAM_CODEC.encode(buffer, state);
            // 同步路径上一次读错就会把整把连接器的状态读成垃圾；registryAccess 不参与编解码
            assertEquals(state, PortalConnectorState.STREAM_CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
    }

    // ------------------------------------------------ 动态 Tooltip

    private static List<String> tooltipKeys(PortalConnectorState state) {
        List<Component> lines = new ArrayList<>();
        PortalConnectorItem.appendTooltip(state, lines);
        List<String> keys = new ArrayList<>();
        for (Component line : lines) {
            if (line.getContents() instanceof TranslatableContents translatable) {
                keys.add(translatable.getKey());
            } else {
                keys.add(line.getString());
            }
        }
        return keys;
    }

    @Test
    void tooltipShowsStatusAndEveryGestureAcrossAllStates() {
        // 顺序即玩家看到的顺序：拆门手势紧跟"潜行右键"（同一按键的两个语义），
        // 放在这里而不是列表末尾，是为了让"同一个键做两件事"在 tooltip 上相邻可读。
        List<String> expectedGestures = List.of(
                "tooltip.aeroportal.connector.hint.right_click",
                "tooltip.aeroportal.connector.hint.sneak_right_click",
                "tooltip.aeroportal.connector.hint.remove",
                "tooltip.aeroportal.connector.hint.left_click",
                "tooltip.aeroportal.connector.hint.sneak_left_click",
                "tooltip.aeroportal.connector.hint.frame_block"
        );

        // 空置
        List<String> emptyKeys = tooltipKeys(PortalConnectorState.EMPTY);
        assertEquals("tooltip.aeroportal.connector.status.empty", emptyKeys.get(0));
        assertEquals(expectedGestures, emptyKeys.subList(1, emptyKeys.size()));

        // 已选 1 点（自由点）
        PortalConnectorState point1 = PortalConnectorState.EMPTY.withPending(
                new PortalConnectorState.PendingSide(OVERWORLD, new Vector3d(1.0, 64.0, 2.0), null));
        List<String> point1Keys = tooltipKeys(point1);
        assertEquals("tooltip.aeroportal.connector.status.point_one", point1Keys.get(0));
        assertEquals(expectedGestures, point1Keys.subList(1, point1Keys.size()));

        // 已选 2 点（自由点）
        PortalConnectorState point2 = PortalConnectorState.EMPTY.withPending(pendingPlane(OVERWORLD));
        List<String> point2Keys = tooltipKeys(point2);
        assertEquals("tooltip.aeroportal.connector.status.point_two", point2Keys.get(0));
        assertEquals(expectedGestures, point2Keys.subList(1, point2Keys.size()));

        // 已锁定门 A（默认同维重选覆盖模式）
        PortalConnectorState awaitingOverwrite = PortalConnectorState.EMPTY
                .withCompletedDoor(door(OVERWORLD, new BlockPos(0, 64, 0)));
        List<String> overwriteKeys = tooltipKeys(awaitingOverwrite);
        assertEquals(List.of(
                "tooltip.aeroportal.connector.status.awaiting",
                "tooltip.aeroportal.connector.mode.same_dim_overwrite"
        ), overwriteKeys.subList(0, 2));
        assertEquals(expectedGestures, overwriteKeys.subList(2, overwriteKeys.size()));

        // 已锁定门 A（同维配对模式）
        PortalConnectorState awaitingPair = awaitingOverwrite.withToggledSameDimension();
        List<String> pairModeKeys = tooltipKeys(awaitingPair);
        assertEquals(List.of(
                "tooltip.aeroportal.connector.status.awaiting",
                "tooltip.aeroportal.connector.mode.same_dim_pair"
        ), pairModeKeys.subList(0, 2));
        assertEquals(expectedGestures, pairModeKeys.subList(2, pairModeKeys.size()));

        // 两扇门已就绪
        PortalConnectorState ready = awaitingPair
                .withCompletedDoor(door(OVERWORLD, new BlockPos(12, 64, 0)));
        List<String> readyKeys = tooltipKeys(ready);
        assertEquals("tooltip.aeroportal.connector.status.ready", readyKeys.get(0));
        assertEquals(expectedGestures, readyKeys.subList(1, readyKeys.size()));
    }
}
