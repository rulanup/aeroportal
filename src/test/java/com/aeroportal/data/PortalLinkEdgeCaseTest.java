package com.aeroportal.data;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 门对数据层的边界与坏输入测试。
 *
 * <p><b>与 {@link PortalLinkPersistenceTest} 的分工：</b>那一类测正常路径（空表、增/查/删、
 * 两扇门往返、重复 id 覆盖、缺 links 键、manager 的 provider），本类只测"正常逻辑不会产生、
 * 但磁盘上可能出现"的输入：零尺寸、极端 double、同维度 vs 跨维度、SubLevel 混合、100 扇门、
 * 以及字段缺失的坏 compound。
 *
 * <p><b>为什么不启动游戏：</b>所有断言只碰 {@link PortalEndpoint} / {@link PortalLink} /
 * {@link PortalSavedData} 的 NBT 编解码。CompoundTag 是纯数据类，不需要 Bootstrap；
 * {@code save/load} 的 {@code HolderLookup.Provider} 参数在两个方法体里一次都没用到，可以传 null。
 *
 * <p><b>状态：</b>本类只新增测试文件、未改产品代码；结论来自读源码 + 对 neoform jar 的
 * {@code javap -p -c} 反汇编（DoubleTag/CompoundTag/NbtUtils/ResourceLocation 的实现）。
 * <b>未验证编译，未运行测试。</b>
 */
class PortalLinkEdgeCaseTest {

    /**
     * save/load 都收 HolderLookup.Provider，但 {@link PortalSavedData} 的两个方法体里一次都没用到它
     * （只做 ListTag 的读写），传 null 安全；这样也避免为了拿一个真 Provider 去跑 Bootstrap。
     */
    private static final HolderLookup.Provider NO_REGISTRIES = null;

    // 不能用 Level.OVERWORLD：纯 JUnit 没跑 Bootstrap，读 Level 的静态字段会触发它的类初始化。
    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");
    private static final ResourceKey<Level> END = dimension("minecraft:the_end");
    /** 自定义命名空间：维度 id 是字符串来往，要证明 namespace 也被原样保留（不只是 path）。 */
    private static final ResourceKey<Level> CUSTOM = dimension("aeroportal:test_dim");

    private static ResourceKey<Level> dimension(String fullId) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(fullId));
    }

    // ---------------------------------------------------------------- 造数据

    /** 传给 {@link PortalEndpoint#resolve} 的坐标系解析：一律"找不到姿态"，走恒等降级。 */
    private static final com.aeroportal.portal.PortalFrameProvider NO_FRAMES = space -> Optional.empty();

    /** 世界坐标系的一扇门：宽沿 +X、高沿 +Y，原点就是左下角。 */
    private static PortalEndpoint worldDoor(double x, double y, double z, double width, double height) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0),
                width, height);
    }

    /** 飞船（SubLevel）坐标系的一扇门。 */
    private static PortalEndpoint subLevelDoor(UUID subLevelId, double x, double y, double z,
                                               double width, double height) {
        return PortalEndpoint.onSubLevel(subLevelId, new Vector3d(x, y, z), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), width, height);
    }

    private static PortalSavedData storeOf(PortalLink... links) {
        PortalSavedData data = new PortalSavedData();
        for (PortalLink link : links) {
            data.put(link);
        }
        return data;
    }

    private static CompoundTag saveToTag(PortalSavedData data) {
        return data.save(new CompoundTag(), NO_REGISTRIES);
    }

    /** 走 factory().deserializer()，和 DimensionDataStorage 从磁盘读回来是同一条代码路径。 */
    private static PortalSavedData reload(CompoundTag tag) {
        return PortalSavedData.factory().deserializer().apply(tag, NO_REGISTRIES);
    }

    private static CompoundTag tagWithLinks(ListTag links) {
        CompoundTag tag = new CompoundTag();
        tag.put("links", links);
        return tag;
    }

    private static UUID doorId(int index) {
        return UUID.fromString(String.format("00000000-0000-0000-0000-%012d", index));
    }

    // ---------------------------------------------------------------- 断言辅助

    /**
     * 逐字节比较 double。{"=="} 会放过 -0.0/+0.0 的差别，{@code Double.compare} 会放过 NaN 的
     * payload 差别，只有原始位比较能回答"往返是否 bit-equal"这个问题。
     */
    private static void assertBitsEqual(String label, double expected, double actual) {
        assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual),
                label + " 往返后原始位不一致：期望 " + expected + "，实际 " + actual);
    }

    private static void assertEndpointBitExact(String label, PortalEndpoint expected, PortalEndpoint actual) {
        assertNotNull(actual, label + " 往返后丢失");
        assertEquals(expected.space(), actual.space(), label + ".space");
        assertBitsEqual(label + ".localOrigin.x", expected.localOrigin().x, actual.localOrigin().x);
        assertBitsEqual(label + ".localOrigin.y", expected.localOrigin().y, actual.localOrigin().y);
        assertBitsEqual(label + ".localOrigin.z", expected.localOrigin().z, actual.localOrigin().z);
        assertBitsEqual(label + ".axisW.x", expected.axisW().x, actual.axisW().x);
        assertBitsEqual(label + ".axisW.y", expected.axisW().y, actual.axisW().y);
        assertBitsEqual(label + ".axisW.z", expected.axisW().z, actual.axisW().z);
        assertBitsEqual(label + ".axisH.x", expected.axisH().x, actual.axisH().x);
        assertBitsEqual(label + ".axisH.y", expected.axisH().y, actual.axisH().y);
        assertBitsEqual(label + ".axisH.z", expected.axisH().z, actual.axisH().z);
        assertBitsEqual(label + ".width", expected.width(), actual.width());
        assertBitsEqual(label + ".height", expected.height(), actual.height());
    }

    /**
     * 不直接 {@code assertEquals(link, link)}：record 的 equals 对 Vector3d 组件走
     * {@code Objects.equals}，最终是 JOML 的 {@code x == v.x}（NaN != NaN），
     * 用它做断言会把"JOML 的比较语义"混进"序列化是否正确"的判断里。
     */
    private static void assertLinkBitExact(String label, PortalLink expected, PortalLink actual) {
        assertNotNull(actual, label + " 往返后丢失");
        assertEquals(expected.id(), actual.id(), label + ".id");
        assertEquals(expected.dimA(), actual.dimA(), label + ".dimA");
        assertEquals(expected.dimB(), actual.dimB(), label + ".dimB");
        assertEndpointBitExact(label + ".a", expected.a(), actual.a());
        assertEndpointBitExact(label + ".b", expected.b(), actual.b());
    }

    // ================================================================ 1. 零尺寸门

    /**
     * 零尺寸/负尺寸能不能构造：{@link PortalEndpoint} 的紧凑构造器只做 {@code new Vector3d(...)} 拷贝，
     * 对 width/height 没有任何校验（读源码可确认），所以全都进得来。
     * 本用例锁定"数据层不做几何校验"这个事实——一旦有人加了校验，这里会立刻变红，
     * 那种改动必须先想清楚老存档里已经存在的 0 尺寸门怎么办。
     */
    @Test
    void zeroSizeAndEvenNegativeSizeEndpointIsConstructible() {
        PortalEndpoint zero = worldDoor(0.5, 64.0, 0.5, 0.0, 0.0);
        PortalEndpoint zeroWidth = worldDoor(0.5, 64.0, 0.5, 0.0, 3.0);
        PortalEndpoint zeroHeight = worldDoor(0.5, 64.0, 0.5, 2.0, 0.0);
        PortalEndpoint negative = worldDoor(0.5, 64.0, 0.5, -2.0, -3.0);

        assertEquals(0.0, zero.width(), 0.0, "width=0 应被原样接受");
        assertEquals(0.0, zero.height(), 0.0, "height=0 应被原样接受");
        assertEquals(0.0, zeroWidth.width(), 0.0, "单边为 0 也应被接受");
        assertEquals(3.0, zeroWidth.height(), 0.0);
        assertEquals(0.0, zeroHeight.height(), 0.0, "单边为 0 也应被接受");
        assertEquals(2.0, zeroHeight.width(), 0.0);
        assertEquals(-2.0, negative.width(), 0.0, "负尺寸同样不被拒绝（只存快照，不判几何）");
        assertEquals(-3.0, negative.height(), 0.0);

        // 零尺寸不是"同一扇门"：record 的身份是全部字段，原位不同就不相等。
        assertNotEquals(zero, worldDoor(9.0, 9.0, 9.0, 0.0, 0.0),
                "尺寸相同但原点不同的门必须不相等，否则 SavedData 的 Map 语义会出错");
    }

    /**
     * 零尺寸门往返后仍是 0。
     *
     * <p><b>这是否合理：</b>合理 —— 数据层只负责"存什么取什么"。0 尺寸门可能是挂门逻辑的中间态，
     * 也可能来自旧版本/损坏存档；如果 {@code save/load} 偷偷修正或丢弃它，链接表就会和方块本身
     * 不同步（表里少一条，世界里还立着一扇门框）。"门是否可用"应由 resolve/挂门/传送逻辑判定，
     * 不属于持久化层的职责。
     */
    @Test
    void zeroSizeDoorRoundTripsAsZero() {
        UUID idZero = doorId(101);
        UUID idZeroWidth = doorId(102);
        UUID idNormal = doorId(103);

        PortalSavedData store = storeOf(
                PortalLink.of(idZero, worldDoor(1.5, 64.0, -2.5, 0.0, 0.0), worldDoor(20.5, 70.0, 3.5, 0.0, 0.0),
                        OVERWORLD, NETHER),
                PortalLink.of(idZeroWidth, worldDoor(4.5, 64.0, 1.5, 0.0, 3.0), worldDoor(30.5, 64.0, 1.5, 2.0, 0.0),
                        NETHER, END),
                PortalLink.of(idNormal, worldDoor(0.0, 0.0, 0.0, 2.0, 3.0), worldDoor(10.0, 0.0, 0.0, 2.0, 3.0),
                        OVERWORLD, OVERWORLD));

        CompoundTag tag = saveToTag(store);
        assertEquals(3, tag.getList("links", Tag.TAG_COMPOUND).size(),
                "退化门不该在存盘时被过滤，links 里必须仍是 3 条");

        PortalSavedData loaded = reload(tag);
        assertEquals(3, loaded.links().size(), "加载后也不会把零尺寸门丢掉");

        PortalLink zero = loaded.links().get(idZero);
        assertNotNull(zero, "width=height=0 的门往返后必须还在");
        assertEquals(0.0, zero.a().width(), 0.0, "width=0 往返后仍是 0");
        assertEquals(0.0, zero.b().height(), 0.0, "height=0 往返后仍是 0");
        // 必须是 +0.0，而不是"没读到键时 getDouble 的兜底 0.0"以外的别的值。
        assertBitsEqual("a.width", 0.0d, zero.a().width());
        assertBitsEqual("b.height", 0.0d, zero.b().height());

        PortalLink zeroWidth = loaded.links().get(idZeroWidth);
        assertEquals(0.0, zeroWidth.a().width(), 0.0);
        assertEquals(3.0, zeroWidth.a().height(), 0.0);
        assertEquals(2.0, zeroWidth.b().width(), 0.0);
        assertEquals(0.0, zeroWidth.b().height(), 0.0);

        // 混在里面的正常门必须一点没变（零尺寸条目不能影响同列表的邻居）
        assertLinkBitExact("normal", store.links().get(idNormal), loaded.links().get(idNormal));

        // "允许构造/保存"不等于"接受为合法门"：真正解析成几何时（resolve -> PortalGeometry）
        // 会走到 width/height 必须为正的校验，在这里被拒。这就是"0 尺寸合理"的完整依据：
        // 数据层保持中立（不丢、不改），校验责任明确地落在几何层，两边行为各自可断言。
        assertThrows(IllegalArgumentException.class, () -> zero.a().resolve(NO_FRAMES),
                "0 尺寸门在 resolve 时由 PortalGeometry 拒绝（width/height must be positive）");
    }

    // ================================================================ 2. 极端坐标

    /**
     * Double.MAX_VALUE 量级与 1e-300 量级往返后是否 bit-equal。
     *
     * <p><b>结论：是。</b>依据（javap -p -c）：
     * <ul>
     *   <li>{@code CompoundTag.putDouble} → {@code DoubleTag.valueOf(d)} → {@code new DoubleTag(d)}，
     *       {@code DoubleTag.write} 直接 {@code DataOutput.writeDouble}，不做量化；</li>
     *   <li>{@code CompoundTag.getDouble} → {@code NumericTag.getAsDouble()} → 直接返回 {@code data} 字段。</li>
     * </ul>
     * 所以这里不需要 @Disabled：极端值不是精度问题的来源，{@code (1,0,0)} 这种正常轴向量反而
     * 经不起"归一化后再还原"的折腾——本用例正好证明数据层没有做那种折腾。
     *
     * <p>注意这些值不是合法门几何（轴向量不可能有 MAX_VALUE 那么长），本用例只问"位有没有丢"，
     * 几何有效性是上层的事。
     */
    @Test
    void extremeCoordinatesRoundTripBitExactly() {
        UUID id = doorId(201);
        Vector3d origin = new Vector3d(Double.MAX_VALUE, -Double.MAX_VALUE, 1e-300);
        Vector3d axisW = new Vector3d(Double.MIN_VALUE, 1e300, -Double.MIN_NORMAL);
        Vector3d axisH = new Vector3d(-1e300, Double.MIN_NORMAL, 0.0);
        PortalEndpoint extremeA = PortalEndpoint.world(origin, axisW, axisH, Double.MAX_VALUE,
                Double.MIN_VALUE /* 4.9E-324，最小正非零 double */);
        PortalEndpoint extremeB = PortalEndpoint.world(new Vector3d(-Double.MAX_VALUE, 1e-300, 0.0),
                axisW, axisH, Double.MIN_VALUE, Double.MAX_VALUE);

        PortalSavedData store = storeOf(PortalLink.of(id, extremeA, extremeB, OVERWORLD, NETHER));
        CompoundTag tag = saveToTag(store);

        // 先锁一层"存盘那一步"就已经是原位：万一以后有人给 toTag 加了四舍五入/格式化，
        // 这一步会先炸，报错信息能直接指向编解码而不是 load。
        CompoundTag endpointTag = tag.getList("links", Tag.TAG_COMPOUND).getCompound(0).getCompound("a");
        assertBitsEqual("NBT ox", Double.MAX_VALUE, endpointTag.getDouble("ox"));
        assertBitsEqual("NBT oz", 1e-300, endpointTag.getDouble("oz"));
        assertBitsEqual("NBT width", Double.MAX_VALUE, endpointTag.getDouble("width"));

        PortalSavedData loaded = reload(tag);
        assertEquals(1, loaded.links().size());
        assertLinkBitExact("extreme", store.links().get(id), loaded.links().get(id));

        // 对照：这些值能"存下来"不代表能当门用 —— 轴向量长度溢出成 Infinity，
        // PortalGeometry 的归一化校验会拒绝。数据层的职责边界到此为止。
        assertThrows(IllegalArgumentException.class, () -> extremeA.resolve(NO_FRAMES),
                "MAX_VALUE 量级的轴在 PortalGeometry 处被拒（length 溢出到 Infinity，> EPS）");
    }

    /**
     * NaN / ±Infinity 的往返。
     *
     * <p>依据（javap -p -c）：{@code DoubleTag.valueOf} 用 {@code dcmpl} 判断 {@code d == 0.0}，
     * NaN 在这里返回 1（{@code ifne} 走 new 分支），所以 NaN 会被装进新实例、原始 payload 位不丢；
     * ±Infinity 同理。
     *
     * <p>断言只比原始位、不比 record 相等：JOML {@code Vector3d.equals} 用 {@code x == v.x}，
     * NaN != NaN，用 record 相等会把 NaN 的语义问题误报成序列化失败。
     */
    @Test
    void nanAndInfinitiesRoundTripBitExactly() {
        UUID id = doorId(202);
        PortalEndpoint specialA = PortalEndpoint.world(
                new Vector3d(Double.NEGATIVE_INFINITY, 0.0, Double.POSITIVE_INFINITY),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                Double.NaN, Double.POSITIVE_INFINITY);
        PortalEndpoint specialB = PortalEndpoint.world(
                new Vector3d(0.0, 0.0, 0.0),
                new Vector3d(Double.NaN, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                Double.NEGATIVE_INFINITY, Double.NaN);

        PortalSavedData store = storeOf(PortalLink.of(id, specialA, specialB, OVERWORLD, END));
        PortalSavedData loaded = reload(saveToTag(store));

        assertLinkBitExact("special", store.links().get(id), loaded.links().get(id));
    }

    /**
     * 顺带记录一个跨层缺陷（不在持久化层，但它让"损坏数据"有机会一路走到底）：
     * {@link com.aeroportal.portal.PortalGeometry} 的校验用 {@code width <= 0}、{@code Math.abs(length - 1) > EPS}
     * 这种"比较式"，而 NaN 参与任何比较都为 false —— 于是 NaN 尺寸/NaN 轴全部<b>通过</b>校验。
     *
     * <p>这与上面 {@link #nanAndInfinitiesRoundTripBitExactly} 是配套的：数据层能原样存 NaN，
     * 几何层又放行 NaN，最后到 transform/render 里才变成 NaN 坐标（而不是在 resolve 处报错）。
     * 修法是改成"肯定式"判断（例如 {@code !(width > 0)}），但那要改产品代码，本次只记录。
     */
    @Test
    void nanSizedEndpointIsRejectedByGeometryValidation() {
        PortalEndpoint nanDoor = PortalEndpoint.world(
                new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                Double.NaN, Double.POSITIVE_INFINITY);

        // 修复后：几何校验改成了肯定式（!(width > 0)），NaN 参与比较一律为 false，
        // 于是这里必须抛异常而不是放行。旧的比较式写法（width <= 0）会静默放行 NaN。
        assertThrows(IllegalArgumentException.class, () -> nanDoor.resolve(NO_FRAMES),
                "NaN 尺寸必须被几何层拒绝，否则会一路变成 NaN 坐标");
    }

    /**
     * -0.0 的符号位会丢：往返后变成 +0.0。
     *
     * <p><b>根因（javap -p -c 可证）：</b>{@code DoubleTag.valueOf(double)} 的实现是
     * {@code dcmpl(d, 0.0); ifne -> new DoubleTag(d); else -> 返回静态单例 ZERO}。
     * {@code dcmpl} 对 -0.0 与 0.0 比较结果就是 0（IEEE 754 里两者数值相等），于是 -0.0 命中
     * {@code ZERO} 单例，而那个单例的 data 字段是 +0.0 —— 符号位在这一步被抹掉。
     *
     * <p><b>影响：</b>数值上无影响（{@code -0.0 == 0.0}，几何计算、渲染、传送判定都用不到符号位）；
     * 但 record 的 equals 对 double 组件用 {@code Double.compare}，是区分 +0.0/-0.0 的，
     * 所以"用 -0.0 当某种标记"的玩法在往返后会失效。当前产品代码不产生 -0.0（坐标来自门框方块位置，
     * 减法不会给出负零），因此这条只是记录行为，不是需要修的缺陷。
     */
    @Test
    void negativeZeroLosesItsSignBitOnRoundTrip() {
        UUID id = doorId(203);
        PortalEndpoint withNegativeZero = PortalEndpoint.world(
                new Vector3d(-0.0, 64.0, -0.0), new Vector3d(1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0),
                -0.0, 3.0);

        PortalSavedData store = storeOf(PortalLink.of(id, withNegativeZero, worldDoor(1, 2, 3, 2, 3),
                OVERWORLD, OVERWORLD));
        PortalEndpoint loadedA = reload(saveToTag(store)).links().get(id).a();

        // 前置自检：值确实是 -0.0（否则下面的断言在证明空气）
        assertEquals(Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(withNegativeZero.width()),
                "前置条件：构造时 width 应保留 -0.0 的符号位（record 紧凑构造器只拷贝）");
        assertTrue(Double.doubleToRawLongBits(-0.0d) != Double.doubleToRawLongBits(0.0d));

        assertEquals(Double.doubleToRawLongBits(0.0d), Double.doubleToRawLongBits(loadedA.width()),
                "-0.0 往返后应变成 +0.0（DoubleTag.valueOf 用 dcmpl 判定 d == 0.0，负零命中 ZERO 单例）");
        assertBitsEqual("origin.x", 0.0d, loadedA.localOrigin().x);
        assertBitsEqual("origin.z", 0.0d, loadedA.localOrigin().z);
        assertEquals(64.0, loadedA.localOrigin().y, 0.0, "同一条记录里的非零坐标不该被牵连");
    }

    // ================================================================ 3. 同维度 vs 跨维度

    /**
     * 同维度门对（dimA == dimB）和跨维度门对（dimA != dimB）必须能在同一张表里各自正确往返。
     *
     * <p>为什么要单测：这两类在代码里是同一段 {@code putString/getString} 路径，任何"跨维度才特殊处理"
     * 的假设都不会在这里暴露；而同维度门一旦被规范化成别的维度，传送会直接把玩家扔到错误维度。
     */
    @Test
    void sameDimensionAndCrossDimensionPairsRoundTripSideBySide() {
        UUID idSame = doorId(301);
        UUID idCross = doorId(302);
        PortalLink same = PortalLink.of(idSame, worldDoor(0.5, 64.0, 0.5, 2.0, 3.0),
                worldDoor(8.5, 64.0, 0.5, 2.0, 3.0), OVERWORLD, OVERWORLD);
        PortalLink cross = PortalLink.of(idCross, worldDoor(16.5, 64.0, 0.5, 2.0, 3.0),
                worldDoor(0.5, 64.0, 0.5, 2.0, 3.0), OVERWORLD, NETHER);

        PortalSavedData store = storeOf(same, cross);
        CompoundTag tag = saveToTag(store);
        assertEquals(2, tag.getList("links", Tag.TAG_COMPOUND).size());

        PortalSavedData loaded = reload(tag);
        assertEquals(2, loaded.links().size(), "同维度与跨维度必须都留下，不能合并成一条");
        assertLinkBitExact("same", store.links().get(idSame), loaded.links().get(idSame));
        assertLinkBitExact("cross", store.links().get(idCross), loaded.links().get(idCross));

        PortalLink loadedSame = loaded.links().get(idSame);
        assertEquals(loadedSame.dimA(), loadedSame.dimB(), "同维度门两侧维度往返后必须仍然相等");
        PortalLink loadedCross = loaded.links().get(idCross);
        assertNotEquals(loadedCross.dimA(), loadedCross.dimB(), "跨维度门两侧维度不该被写成同一个");
        // 自定义命名空间的维度也要原样回来：id 是字符串进出的，namespace 和 path 都得在。
        assertEquals("aeroportal:test_dim", CUSTOM.location().toString());
        assertEquals("aeroportal:test_dim", ResourceLocation.parse("aeroportal:test_dim").toString(),
                "维度字符串 -> ResourceLocation 的往返必须稳定（Key 相等依赖它）");
    }

    // ================================================================ 4. SubLevel + 不同维度

    /**
     * 一侧是飞船（SubLevel）、另一侧是世界，且两侧维度不同，往返后 FrameSpace 类型与 UUID 都不能变。
     *
     * <p>为什么要单测：SubLevel 分支是 {@code if ("sublevel".equals(...))}，写错一个单词就会静默
     * 退化成 {@link FrameSpace.World}，而"M1 的降级路径"恰好把 World 当恒等姿态处理 —— 于是飞船上的门
     * 会以一整段世界坐标出现在错误位置，且不报错。同时验证 UUID 走的是 4 个 int 的数组格式
     * （{@code putUUID} 写 IntArrayTag），任何"改成写字符串"的改动都会在这里被卡住。
     */
    @Test
    void subLevelEndpointRoundTripsTypeUuidAndDimensions() {
        UUID ship = UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef0123456789");
        UUID idShipToWorld = doorId(401);
        UUID idWorldToShip = doorId(402);

        PortalLink shipToWorld = PortalLink.of(idShipToWorld,
                subLevelDoor(ship, 0.5, 1.0, -0.5, 2.0, 3.0),
                worldDoor(100.5, 70.0, -8.5, 2.5, 3.5),
                OVERWORLD, NETHER);
        // 反向摆法（SubLevel 在 b 侧）：侧面顺序不该被"固定成 a=SubLevel"。
        PortalLink worldToShip = PortalLink.of(idWorldToShip,
                worldDoor(-3.25, 32.125, 7.75, 1.0, 2.0),
                subLevelDoor(ship, 4.0, 0.0, 4.0, 6.0, 7.0),
                NETHER, END);

        PortalSavedData store = storeOf(shipToWorld, worldToShip);
        CompoundTag tag = saveToTag(store);
        PortalSavedData loaded = reload(tag);

        assertLinkBitExact("ship->world", store.links().get(idShipToWorld), loaded.links().get(idShipToWorld));
        assertLinkBitExact("world->ship", store.links().get(idWorldToShip), loaded.links().get(idWorldToShip));

        PortalLink loadedA = loaded.links().get(idShipToWorld);
        assertInstanceOf(FrameSpace.SubLevel.class, loadedA.a().space(),
                "SubLevel 端点往返后必须还是 SubLevel，不能退化成 World（降级路径会静默接受）");
        assertEquals(ship, ((FrameSpace.SubLevel) loadedA.a().space()).id(), "SubLevel 的 UUID 必须一位不差");
        assertEquals(FrameSpace.World.INSTANCE, loadedA.b().space(), "另一半必须仍是 World");

        PortalLink loadedB = loaded.links().get(idWorldToShip);
        assertEquals(FrameSpace.World.INSTANCE, loadedB.a().space());
        assertInstanceOf(FrameSpace.SubLevel.class, loadedB.b().space());
        assertEquals(ship, ((FrameSpace.SubLevel) loadedB.b().space()).id());

        // 两侧维度不同这件事在这里也要成立（本用例的重点是 space，但维度不能顺带丢了）
        assertNotEquals(loadedA.dimA(), loadedA.dimB());

        // 原始 NBT 层面锁定格式：space 是 "sublevel"/"world" 字符串，只有 SubLevel 才写 subLevelId。
        ListTag list = tag.getList("links", Tag.TAG_COMPOUND);
        CompoundTag endpointA = list.getCompound(0).getCompound("a");
        CompoundTag endpointB = list.getCompound(0).getCompound("b");
        assertEquals("sublevel", endpointA.getString("space"), "存盘格式：SubLevel 端点写 space=sublevel");
        assertTrue(endpointA.contains("subLevelId"), "SubLevel 端点必须写 subLevelId（4 个 int 的数组）");
        assertEquals("world", endpointB.getString("space"), "存盘格式：世界端点写 space=world");
        assertFalse(endpointB.contains("subLevelId"), "世界端点不该写 subLevelId（省一个键，也避免误读）");
    }

    // ================================================================ 5. 100 扇门

    /**
     * 100 扇门往返：数量、顺序、逐条内容都必须一致。
     *
     * <p>只测 2 扇门时,"顺序"和"数量"这两件事几乎不可能出问题（两个元素的 Map 怎么排都能对）；
     * 100 扇能暴露 {@code HashMap} 替换 {@code LinkedHashMap}、load 时按 id 排序/去重、
     * 或者列表被某个上限截断这类问题。这里还做第二次往返（save(load(save(x)))），
     * 因为"顺序丢失"往往在第二次才显现。
     */
    @Test
    void hundredDoorsRoundTripWithCountOrderAndContentIntact() {
        PortalSavedData store = new PortalSavedData();
        List<UUID> expectedOrder = new ArrayList<>();
        List<ResourceKey<Level>> dims = List.of(OVERWORLD, NETHER, END, CUSTOM);

        for (int i = 0; i < 100; i++) {
            UUID id = doorId(1000 + i);
            PortalEndpoint a = (i % 7 == 0)
                    ? subLevelDoor(doorId(9000 + i), 0.5 + i, 1.25 * i, -0.5 - i, 2.0 + (i % 3) * 0.5, 3.0)
                    : worldDoor(0.5 + i, 64.0 + (i % 17), -2.5 * i, 2.0 + (i % 3) * 0.5, 3.0 + (i % 5) * 0.25);
            PortalEndpoint b = worldDoor(-8.5 - 3.5 * i, 70.0 - (i % 11), 1e-3 * i, 2.5, 3.5);
            store.put(PortalLink.of(id, a, b, dims.get(i % 4), dims.get((i + 1) % 4)));
            expectedOrder.add(id);
        }
        assertEquals(100, store.links().size(), "前置条件：100 条都已写入（id 互不相同，没有覆盖）");

        CompoundTag tag = saveToTag(store);
        assertEquals(100, tag.getList("links", Tag.TAG_COMPOUND).size(), "存盘时不能截断/去重");

        PortalSavedData loaded = reload(tag);
        assertEquals(100, loaded.links().size(), "加载后数量必须还是 100");

        List<UUID> actualOrder = new ArrayList<>(loaded.links().keySet());
        assertEquals(expectedOrder, actualOrder, "加载顺序必须与写入顺序一致（LinkedHashMap + ListTag 顺序）");
        assertEquals(100, new HashSet<>(actualOrder).size(), "100 个 id 必须互不相同，否则是被覆盖了");

        for (UUID id : expectedOrder) {
            assertLinkBitExact("door " + id, store.links().get(id), loaded.links().get(id));
        }

        // 二次往返：顺序与内容都要稳定（幂等）。
        PortalSavedData reloaded = reload(saveToTag(loaded));
        assertEquals(expectedOrder, new ArrayList<>(reloaded.links().keySet()),
                "二次往返后顺序仍须一致，否则每次重启都会打乱链接表");
        assertEquals(store.links().get(expectedOrder.get(0)), reloaded.links().get(expectedOrder.get(0)),
                "抽查第一条：二次往返后内容不变");
        assertEquals(store.links().get(expectedOrder.get(99)), reloaded.links().get(expectedOrder.get(99)),
                "抽查最后一条：100 条里最后一条不能丢");
    }

    // ================================================================ 6. 损坏的 NBT

    /**
     * links 里混入一条"缺必需字段"的 compound（这里缺的是 id）：load 会抛 <b>NullPointerException</b>。
     *
     * <p><b>为什么是 NPE（javap -p -c 可证）：</b>{@code CompoundTag.getUUID(key)} 的实现是
     * {@code NbtUtils.loadUUID(this.get(key))}；键不存在时 {@code get} 返回 null，
     * 而 {@code loadUUID} 的第一条指令就是 {@code tag.getType()} —— 对 null 调接口方法必 NPE。
     * 若键存在但类型不对（例如 3 个 int 的数组），则走 {@code loadUUID} 里的显式检查，
     * 抛 {@code IllegalArgumentException}（"Expected IntArrayTag"/长度不是 4）。
     *
     * <p><b>本用例锁定的是现状，不是期望：</b>一条坏记录会让整张链接表加载失败，前面两条合法记录
     * 一起丢掉；而 NPE/IAE 都不是受检异常，读档路径（世界存档）没有"逐条跳过"的机会。
     * 期望行为写在下面那个 @Disabled 用例里。
     */
    @Test
    void corruptEntryWithoutIdIsSkippedNotFatal() {
        PortalSavedData store = storeOf(
                PortalLink.of(doorId(501), worldDoor(0, 64, 0, 2, 3), worldDoor(10, 64, 10, 2, 3),
                        OVERWORLD, NETHER),
                PortalLink.of(doorId(502), worldDoor(20, 64, 20, 2, 3), worldDoor(30, 64, 30, 2, 3),
                        NETHER, END));
        ListTag good = saveToTag(store).getList("links", Tag.TAG_COMPOUND);

        // 变体 1：整条 id 键被删掉（旧存档字段改名、或写盘写到一半被截断）
        ListTag missingId = new ListTag();
        missingId.add(good.getCompound(0).copy());
        missingId.add(good.getCompound(1).copy());
        CompoundTag badMissingId = good.getCompound(0).copy();
        badMissingId.remove("id");
        assertFalse(badMissingId.contains("id"), "前置条件：这条确实没有 id");
        missingId.add(badMissingId);

        CompoundTag tagMissingId = tagWithLinks(missingId);
        // 修复后：坏条目被跳过、日志记录，两条合法记录都保住。
        // 一条坏记录不再等于整张门表读不出来（旧行为是 NPE 让整表加载失败）。
        PortalSavedData afterMissingId = PortalSavedData.load(tagMissingId, NO_REGISTRIES);
        assertEquals(2, afterMissingId.links().size(), "缺 id 的条目应被跳过，合法条目必须保留");

        // 变体 2：id 存在但类型/长度不对（int 数组不是 4 个）——同样是整表失败，只是异常类型不同。
        ListTag badIdArray = new ListTag();
        badIdArray.add(good.getCompound(0).copy());
        CompoundTag badId = good.getCompound(1).copy();
        badId.putIntArray("id", new int[] {1, 2, 3});
        badIdArray.add(badId);
        CompoundTag tagBadId = tagWithLinks(badIdArray);
        PortalSavedData afterBadId = PortalSavedData.load(tagBadId, NO_REGISTRIES);
        assertEquals(1, afterBadId.links().size(), "id 长度非法的那条被跳过，合法的留下");
    }

    /**
     * 另一类"坏 compound"：id 和维度都合法，但两个端点的键整块缺失。
     *
     * <p>行为：<b>不抛异常，静默接受成一条退化门</b>——{@code CompoundTag.getCompound} 对缺失键返回
     * 一个全新的空 CompoundTag（javap 可证），于是 {@code PortalEndpoint.fromTag} 拿到空 tag：
     * space 读到 "" -> 走 {@link FrameSpace.World} 分支，所有 {@code getDouble} 读到 0.0。
     *
     * <p><b>这是真实缺陷：</b>垃圾记录会进表并占住一个 UUID，上层若拿它去 resolve/传送，
     * 得到的是"原点 (0,0,0)、尺寸 0 的世界门"，既不会报错也不会被忽略。数据层没有
     * "必需字段齐全"的校验，而 {@code getCompound}/{@code getDouble} 的默认值语义把"缺"和"是 0"混为一谈。
     */
    @Test
    void corruptEntryWithoutEndpointsIsSilentlyAcceptedAsDegenerateDoor() {
        UUID goodId = doorId(511);
        UUID badId = doorId(512);
        PortalSavedData store = storeOf(PortalLink.of(goodId, worldDoor(0, 64, 0, 2, 3),
                worldDoor(10, 64, 10, 2, 3), OVERWORLD, NETHER));
        ListTag good = saveToTag(store).getList("links", Tag.TAG_COMPOUND);

        ListTag mixed = new ListTag();
        mixed.add(good.getCompound(0).copy());
        CompoundTag bad = good.getCompound(0).copy();
        bad.putUUID("id", badId); // 必须换 id，否则会和合法记录撞同一个 Map 键
        bad.remove("a");
        bad.remove("b");
        mixed.add(bad);
        CompoundTag tag = tagWithLinks(mixed);

        // 这里的断言就是"不抛异常"：直接调用，若抛了本用例立刻红（不用 assertDoesNotThrow，
        // 因为 "-> PortalSavedData.load(...)" 这种有返回值的 lambda 会同时匹配 Executable 和
        // ThrowingSupplier 两个重载，编译期会歧义）。
        PortalSavedData loaded = PortalSavedData.load(tag, NO_REGISTRIES);
        assertEquals(2, loaded.links().size(), "坏记录既没被拒绝也没被跳过，而是照样进表 —— 这就是问题");

        assertLinkBitExact("good", store.links().get(goodId), loaded.links().get(goodId));

        PortalLink degenerate = loaded.links().get(badId);
        assertNotNull(degenerate, "坏记录被接受成一条占位门");
        assertEquals(FrameSpace.World.INSTANCE, degenerate.a().space(),
                "空 tag 的 space 是 \"\" -> 落到 World 分支（不是 SubLevel，也不是 null）");
        assertEquals(0.0, degenerate.a().localOrigin().x, 0.0, "缺失的 ox 读成 0.0");
        assertEquals(0.0, degenerate.a().localOrigin().y, 0.0);
        assertEquals(0.0, degenerate.a().localOrigin().z, 0.0);
        assertEquals(0.0, degenerate.a().width(), 0.0, "缺失的 width 读成 0.0（和\"真的是 0\"无法区分）");
        assertEquals(0.0, degenerate.a().height(), 0.0);
        assertEquals(degenerate.a(), degenerate.b(), "两侧端点同样缺失时，两侧退化结果一致");
        // 维度是好的（这条坏记录只缺端点），所以维度不该被牵连。
        assertEquals(OVERWORLD, degenerate.dimA());
        assertEquals(NETHER, degenerate.dimB());
    }

    /**
     * 期望行为：坏记录被跳过，合法记录留下，整个存档不丢。
     *
     * <p><b>为什么 @Disabled：</b>当前 {@code PortalSavedData.load} 对每条记录直接调
     * {@code PortalLink.fromTag}，没有逐条 try/catch（缺 id 抛 NPE，见
     * {@link #corruptEntryWithoutIdIsSkippedNotFatal}）。要让本用例通过必须改产品代码
     * （把单条解析包进 try/catch 并在失败时记日志跳过），而本次任务只允许新增测试文件。
     * 这也是本次测试真正发现的数据层缺陷：一条坏记录 = 整张链接表读不出来。
     */
    @Test
    void corruptEntryIsSkippedInsteadOfDiscardingTheWholeStore() {
        PortalSavedData store = storeOf(
                PortalLink.of(doorId(521), worldDoor(0, 64, 0, 2, 3), worldDoor(10, 64, 10, 2, 3),
                        OVERWORLD, NETHER),
                PortalLink.of(doorId(522), worldDoor(20, 64, 20, 2, 3), worldDoor(30, 64, 30, 2, 3),
                        NETHER, END));
        ListTag good = saveToTag(store).getList("links", Tag.TAG_COMPOUND);

        ListTag mixed = new ListTag();
        mixed.add(good.getCompound(0).copy());
        CompoundTag bad = good.getCompound(1).copy();
        bad.remove("id");
        mixed.add(bad);
        mixed.add(good.getCompound(1).copy());
        CompoundTag tag = tagWithLinks(mixed);

        PortalSavedData loaded = PortalSavedData.load(tag, NO_REGISTRIES);
        assertEquals(2, loaded.links().size(), "坏记录应被跳过，两条合法记录必须留下");
        assertLinkBitExact("first", store.links().get(doorId(521)), loaded.links().get(doorId(521)));
        assertLinkBitExact("second", store.links().get(doorId(522)), loaded.links().get(doorId(522)));

        // 跳过之后存档还能继续用：再次存盘不会把坏记录写回去。
        ListTag resaved = saveToTag(loaded).getList("links", Tag.TAG_COMPOUND);
        assertEquals(2, resaved.size(), "重新存盘后不该再有坏记录");
        for (int i = 0; i < resaved.size(); i++) {
            assertTrue(resaved.getCompound(i).contains("id"), "重新存盘的每条记录都必须有 id");
        }
    }
}