package com.aeroportal.data;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 门对索引的增删查 + 存档往返。
 *
 * <p><b>为什么直接测 PortalSavedData 而不是 PortalLinkManager 的 CRUD：</b>
 * {@link PortalLinkManager} 只持有一个 MinecraftServer，每个方法都先走
 * {@code data() -> server.overworld().getDataStorage().computeIfAbsent(...)}。纯 JUnit 里
 * 既不能传 null（立刻 NPE），也造不出假服务器：MinecraftServer 是 {@code public abstract class}，
 * 而且 {@code overworld()} 是 {@code final}（不能覆写），构造器还要
 * WorldStem / LevelStorageAccess / PackRepository / DataFixer，这些必须先 Bootstrap 造注册表——
 * 与"单元测试不启动游戏"的前提冲突。所以 manager 的 create/get/all/remove 在本类里<b>跳过</b>，
 * 改为测它所委托的存储层，二者是一一对应关系：
 * <pre>
 *   manager.all()       -> data().links().values()
 *   manager.get(id)     -> data().links().get(id)      （包成 Optional.ofNullable）
 *   manager.create(a,b) -> data().put(new PortalLink(UUID.randomUUID(), ...))
 *   manager.remove(id)  -> data().remove(id)
 * </pre>
 * 即"增删查的语义"被覆盖到，"manager 转发给 SavedData"这一层没覆盖（它只有 4 行转发代码，
 * 唯一能测且不碰世界的部分是本类最后一个用例 {@code frameProvider()}）。
 */
class PortalLinkPersistenceTest {

    // 不能用 Level.OVERWORLD：纯 JUnit 没跑 Bootstrap，读 Level 的静态字段会触发它的类初始化。
    private static final ResourceKey<Level> OVERWORLD = dimension("overworld");
    private static final ResourceKey<Level> NETHER = dimension("the_nether");
    private static final ResourceKey<Level> END = dimension("the_end");

    /**
     * save/load 都收 HolderLookup.Provider，但 {@link PortalSavedData} 的两个方法体里一次都没用到它
     * （只做 ListTag 的读写），所以传 null 安全；这样也避免为了拿一个真 Provider 去跑 Bootstrap。
     */
    private static final HolderLookup.Provider NO_REGISTRIES = null;

    private static ResourceKey<Level> dimension(String path) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:" + path));
    }

    /** 造一扇世界坐标系里的门：宽沿 +X、高沿 +Y，原点就是左下角。 */
    private static PortalEndpoint worldDoor(double x, double y, double z, double width, double height) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), width, height);
    }

    private static CompoundTag saveToTag(PortalSavedData data) {
        return data.save(new CompoundTag(), NO_REGISTRIES);
    }

    @Test
    void privateNamesFollowEachDirectionThroughRebindReloadRemovalAndUndo() {
        var a = worldDoor(0, 64, 0, 3, 4);
        var b = worldDoor(10, 30, 20, 3, 4);
        var pair = UUID.randomUUID();
        var owner = UUID.randomUUID();
        var forward = new PortalLink(UUID.randomUUID(), pair, a, b, OVERWORLD, NETHER);
        var reverse = new PortalLink(UUID.randomUUID(), pair, b, a, NETHER, OVERWORLD);
        var data = new PortalSavedData();
        data.put(forward);
        data.put(reverse);
        data.setOwner(forward.id(), owner);
        assertEquals("", data.name(forward.id()));
        assertTrue(data.rename(forward.id(), "基地北门"));
        assertTrue(data.rename(reverse.id(), "Nether return"));
        assertFalse(forward.toTag().contains("portalName"));
        var moved = PortalLinkManager.rebindLink(forward, a, worldDoor(3, 64, 0, 3, 4));
        data.put(moved);
        var loaded = PortalSavedData.load(saveToTag(data), NO_REGISTRIES);
        assertEquals("基地北门", loaded.name(forward.id()));
        assertEquals("Nether return", loaded.name(reverse.id()));
        var batch = List.of(loaded.snapshot(moved), loaded.snapshot(reverse));
        assertTrue(loaded.remove(forward.id()));
        assertEquals("", loaded.name(forward.id()));
        assertFalse(loaded.restore(batch)); // Reverse link still exists, no partial restore.
        assertFalse(loaded.links().containsKey(forward.id()));
        assertEquals("Nether return", loaded.name(reverse.id()));
        assertEquals(1, loaded.removeByPairId(pair));
        assertEquals("", loaded.name(reverse.id()));
        assertTrue(loaded.restore(batch));
        assertEquals(batch, List.of(loaded.snapshot(moved), loaded.snapshot(reverse)));
        assertTrue(loaded.editable(moved.id(), owner, false));
        assertFalse(loaded.editable(reverse.id(), owner, false));
    }

    @Test
    void badNamesDoNotInvalidateGeometryOrPersistAsClientText() {
        var link = PortalLink.of(UUID.randomUUID(), worldDoor(0, 64, 0, 2, 3),
                worldDoor(10, 64, 10, 2, 3), OVERWORLD, OVERWORLD);
        var data = new PortalSavedData();
        assertFalse(data.rename(link.id(), "Unknown"));
        data.put(link);
        var loaded = PortalSavedData.load(saveToTag(data), NO_REGISTRIES);
        assertEquals("", loaded.name(link.id()));
        assertTrue(loaded.rename(link.id(), "Spawn"));
        assertTrue(loaded.isDirty());
        loaded.setDirty(false);
        assertTrue(loaded.rename(link.id(), "Spawn"));
        for (var invalid : List.of("", "\n", "a\tb", "x".repeat(33))) {
            assertFalse(loaded.rename(link.id(), invalid));
        }
        assertFalse(loaded.isDirty());
        assertEquals("Spawn", loaded.name(link.id()));
        var tag = saveToTag(loaded);
        tag.getList("links", Tag.TAG_COMPOUND).getCompound(0).putString("portalName", "bad\nname");
        var recovered = PortalSavedData.load(tag, NO_REGISTRIES);
        assertEquals("", recovered.name(link.id()));
        assertEquals(link, recovered.links().get(link.id()));
    }

    @Test
    void legacyPairStaysLockedUntilExplicitAssignmentAndSurvivesReload() {
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), pair = UUID.randomUUID();
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
        var a = worldDoor(0, 64, 0, 3, 4);
        var b = worldDoor(10, 30, 20, 3, 4);
        var legacy = new PortalSavedData();
        legacy.put(new PortalLink(first, pair, a, b, OVERWORLD, NETHER));
        legacy.put(new PortalLink(second, pair, b, a, NETHER, OVERWORLD));
        var data = PortalSavedData.load(saveToTag(legacy), NO_REGISTRIES);
        assertFalse(data.editable(first, owner, false));
        assertTrue(data.editable(first, owner, true));
        assertEquals(0, data.assignUnowned(UUID.randomUUID(), owner));
        assertEquals(2, data.assignUnowned(second, owner));
        var restored = PortalSavedData.load(saveToTag(data), NO_REGISTRIES);
        assertTrue(restored.editable(first, owner, false));
        assertTrue(restored.editable(second, owner, false));
        assertFalse(restored.editable(first, other, false));
        assertEquals(0, restored.assignUnowned(first, other));
        legacy.setOwner(second, owner);
        assertEquals(0, legacy.assignUnowned(first, other));
        assertFalse(legacy.editable(first, other, false));
    }

    // ---- 1. 空表 ----

    @Test
    void emptyStoreHasNoLinks() {
        PortalSavedData data = new PortalSavedData();
        assertTrue(data.links().isEmpty(), "新建的存档对象不该自带门对");
        assertEquals(0, data.links().values().size());
        // 对应 manager.get(未知 id) -> Optional.empty()
        assertNull(data.links().get(UUID.randomUUID()), "未知 id 必须查不到");
    }

    // ---- 2. 增 + 查 ----

    @Test
    void putThenGetReturnsSameLink() {
        PortalSavedData data = new PortalSavedData();
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000101");
        PortalEndpoint a = worldDoor(0.5, 64.0, 0.5, 2.0, 3.0);
        PortalEndpoint b = worldDoor(100.5, 70.0, -8.5, 2.5, 3.5);
        PortalLink link = PortalLink.of(id, a, b, OVERWORLD, NETHER);

        data.put(link);

        assertEquals(1, data.links().size(), "put 之后数量应 +1");
        PortalLink got = data.links().get(id);
        assertNotNull(got, "刚写进去的 id 必须能取回");
        assertEquals(link, got, "record 相等 = 全字段相等");
        // 再逐字段对一遍：万一 record equals 挂了，失败信息能直接指出是哪个字段
        assertEquals(id, got.id());
        assertEquals(a, got.a());
        assertEquals(b, got.b());
        assertEquals(OVERWORLD, got.dimA());
        assertEquals(NETHER, got.dimB());
        assertEquals(2.5, got.b().width());
        assertEquals(3.5, got.b().height());
        assertEquals(100.5, got.b().localOrigin().x);
        assertEquals(70.0, got.b().localOrigin().y);
        assertEquals(-8.5, got.b().localOrigin().z);
    }

    // ---- 3. 删 ----

    @Test
    void removeDeletesLink() {
        PortalSavedData data = new PortalSavedData();
        PortalLink link = PortalLink.of(UUID.fromString("00000000-0000-0000-0000-000000000201"),
                worldDoor(0, 64, 0, 2, 3), worldDoor(10, 64, 10, 2, 3), OVERWORLD, OVERWORLD);
        data.put(link);

        assertTrue(data.remove(link.id()), "删存在的 id 应返回 true");
        assertNull(data.links().get(link.id()), "删完必须查不到");
        assertEquals(0, data.links().size(), "数量应 -1");
        assertFalse(data.remove(link.id()), "重复删同一个 id 应返回 false（manager.remove 的返回值语义）");
    }

    /**
     * 删一个不存在的 id 不该把存档标脏：setDirty 会触发落盘，
     * 每次空删都置脏等于每 tick 白写一次世界存档。
     */
    @Test
    void removeUnknownIdDoesNotDirtyStore() {
        PortalSavedData data = new PortalSavedData();
        assertFalse(data.isDirty(), "刚构造时不该是脏的");

        assertFalse(data.remove(UUID.randomUUID()));
        assertFalse(data.isDirty(), "空删不该置脏");

        // 对照组：真写/真删都要置脏，否则改了不落盘
        PortalLink link = PortalLink.of(UUID.fromString("00000000-0000-0000-0000-000000000202"),
                worldDoor(0, 64, 0, 2, 3), worldDoor(5, 64, 5, 2, 3), OVERWORLD, OVERWORLD);
        data.put(link);
        assertTrue(data.isDirty(), "put 之后应置脏");

        data.setDirty(false);
        assertTrue(data.remove(link.id()));
        assertTrue(data.isDirty(), "成功删除之后应置脏");
    }

    // ---- 4. 存档往返 ----

    /**
     * 建两扇门 -> save 到 CompoundTag -> load 回来 -> 全字段比对。
     * 反序列化走的是 {@code factory().deserializer()}，和 DimensionDataStorage
     * 从磁盘读回来是同一条代码路径（不是另调一个只给测试用的入口）。
     */
    @Test
    void saveLoadRoundTripPreservesTwoDoors() {
        UUID idA = UUID.fromString("00000000-0000-0000-0000-000000000301");
        UUID idB = UUID.fromString("00000000-0000-0000-0000-000000000302");
        PortalLink linkA = PortalLink.of(idA,
                worldDoor(0.5, 64.0, 0.5, 2.0, 3.0),
                worldDoor(100.5, 70.0, -8.5, 2.5, 3.5),
                OVERWORLD, NETHER);
        PortalLink linkB = PortalLink.of(idB,
                worldDoor(-3.25, 32.125, 7.75, 1.0, 2.0),
                worldDoor(0.0, 127.0, 0.0, 4.0, 5.0),
                NETHER, END);

        PortalSavedData original = new PortalSavedData();
        original.put(linkA);
        original.put(linkB);

        CompoundTag tag = saveToTag(original);
        // 顺手锁定存盘格式：键名是 "links"，值是 TAG_COMPOUND 列表
        assertEquals(2, tag.getList("links", Tag.TAG_COMPOUND).size(), "save 应把两扇门都写进 links 列表");

        SavedData.Factory<PortalSavedData> factory = PortalSavedData.factory();
        PortalSavedData loaded = factory.deserializer().apply(tag, NO_REGISTRIES);

        assertEquals(2, loaded.links().size(), "往返后数量必须一致");
        assertLinkEquals(linkA, loaded.links().get(idA));
        assertLinkEquals(linkB, loaded.links().get(idB));
        // 维度是字符串进、ResourceKey 出，单独再断言一次，防止只比 record 时被 equals 掩盖
        assertEquals(OVERWORLD, loaded.links().get(idA).dimA());
        assertEquals(NETHER, loaded.links().get(idA).dimB());
        assertEquals(NETHER, loaded.links().get(idB).dimA());
        assertEquals(END, loaded.links().get(idB).dimB());
    }

    // ---- 5. 同一 UUID 重复写 ----

    /**
     * 当前约定：存储层就是 {@code Map<UUID, PortalLink>}，同 id 再 put 是<b>覆盖</b>（后写胜出），
     * 既不追加也不拒绝。manager.create() 每次都 UUID.randomUUID()，正常路径撞不到 id；
     * 这条用例锁定的是"万一撞了"时的行为，避免以后有人改成抛异常/静默忽略而没人发现。
     */
    @Test
    void duplicateIdOverwritesInsteadOfRejecting() {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000401");
        PortalLink first = PortalLink.of(id,
                worldDoor(0, 64, 0, 2, 3), worldDoor(10, 64, 10, 2, 3), OVERWORLD, NETHER);
        PortalLink second = PortalLink.of(id,
                worldDoor(50, 40, 50, 6, 7), worldDoor(60, 40, 60, 6, 7), END, OVERWORLD);

        PortalSavedData data = new PortalSavedData();
        data.put(first);
        data.put(second);

        assertEquals(1, data.links().size(), "同 id 是覆盖，不是追加");
        assertEquals(second, data.links().get(id), "覆盖后应是后写的那条");

        // 往返之后也只能剩一条，且仍是后写的那条（load 同样按 id 放进 Map）
        PortalSavedData loaded = PortalSavedData.load(saveToTag(data), NO_REGISTRIES);
        assertEquals(1, loaded.links().size());
        assertEquals(second, loaded.links().get(id));
    }

    // ---- 6. 缺键容错 ----

    /**
     * 老存档或全新存档可能根本没有 links 键；getList 对缺失键返回空列表，
     * 所以 load 不该抛异常——否则升级后第一次进世界就崩在加载阶段。
     */
    @Test
    void loadWithoutLinksKeyYieldsEmptyStore() {
        PortalSavedData loaded = PortalSavedData.load(new CompoundTag(), NO_REGISTRIES);
        assertTrue(loaded.links().isEmpty());
        assertNull(loaded.links().get(UUID.randomUUID()));
    }

    // ---- 7. manager 里唯一不依赖世界的部分 ----

    /**
     * manager 只测这一处：构造 + frameProvider() 不碰 server。
     * 任何走到 data() 的调用都会 server.overworld()，server == null 时必然 NPE，
     * 所以 CRUD 部分见类注释里的跳过说明。
     */
    @Test
    void managerExposesFrameProviderWithoutTouchingWorld() {
        PortalFrameProvider provider = space -> Optional.empty();
        PortalLinkManager manager = new PortalLinkManager(null, provider);

        assertSame(provider, manager.frameProvider(), "构造时传进来的 provider 应原样暴露（解析端点的姿态要靠它）");
    }

    // ---- 断言辅助 ----

    private static void assertLinkEquals(PortalLink expected, PortalLink actual) {
        assertNotNull(actual, "id " + expected.id() + " 往返后没取回来");
        assertEquals(expected.id(), actual.id(), "id");
        assertEquals(expected.dimA(), actual.dimA(), "dimA");
        assertEquals(expected.dimB(), actual.dimB(), "dimB");
        assertEndpointEquals("a", expected.a(), actual.a());
        assertEndpointEquals("b", expected.b(), actual.b());
        assertEquals(expected, actual, "整条 record 应该相等");
    }

    /** 逐字段比对，比 record.equals 的失败信息更有指向性。 */
    private static void assertEndpointEquals(String label, PortalEndpoint expected, PortalEndpoint actual) {
        assertNotNull(actual, label + " 往返后丢失");
        assertEquals(expected.space(), actual.space(), label + ".space");
        assertEquals(expected.localOrigin(), actual.localOrigin(), label + ".localOrigin");
        assertEquals(expected.axisW(), actual.axisW(), label + ".axisW");
        assertEquals(expected.axisH(), actual.axisH(), label + ".axisH");
        assertEquals(expected.width(), actual.width(), label + ".width");
        assertEquals(expected.height(), actual.height(), label + ".height");
    }
}
