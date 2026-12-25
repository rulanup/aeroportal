package com.aeroportal.teleport;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 纯无头 JUnit：验证 markExternallySent 背后的版本标记去重与失效规则（不实例化 ServerPlayer、不碰网络/GL）。 */
class Agent3ExternallySentMarkTest {

    private static final ResourceKey<Level> OVERWORLD = key("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = key("minecraft:the_nether");

    @AfterEach
    void clean() {
        PortalViewStreamer.ExternalMarks.clear();
    }

    @Test
    void matchingVersionConsumedOnceAndRemoved() {
        UUID player = UUID.randomUUID();
        PortalViewStreamer.ExternalMarks.clear();
        PortalViewStreamer.ExternalMarks.record(player, OVERWORLD, chunkKey(3, -4), 42L);
        assertTrue(PortalViewStreamer.ExternalMarks.contains(player, OVERWORLD, chunkKey(3, -4)));
        // 同版本：第一次允许跳过重复快照并消费标记
        assertTrue(PortalViewStreamer.ExternalMarks.consumeIfMatches(player, OVERWORLD, chunkKey(3, -4), 42L));
        assertFalse(PortalViewStreamer.ExternalMarks.contains(player, OVERWORLD, chunkKey(3, -4)));
        // 第二次没有未消费标记，不得继续跳过
        assertFalse(PortalViewStreamer.ExternalMarks.consumeIfMatches(player, OVERWORLD, chunkKey(3, -4), 42L));
    }

    @Test
    void changedRevisionNeverSkippedAndClearsStaleMark() {
        UUID player = UUID.randomUUID();
        long key = chunkKey(10, 20);
        PortalViewStreamer.ExternalMarks.record(player, OVERWORLD, key, 100L);
        // 真实方块修改后 revision 变化：绝不能跳过重发，且陈旧标记被清掉
        assertFalse(PortalViewStreamer.ExternalMarks.consumeIfMatches(player, OVERWORLD, key, 101L));
        assertFalse(PortalViewStreamer.ExternalMarks.contains(player, OVERWORLD, key));
    }

    @Test
    void dimensionsAndPlayersAreIsolatedAndCleanedUp() {
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();
        PortalViewStreamer.ExternalMarks.record(playerA, OVERWORLD, 1L, 1L);
        PortalViewStreamer.ExternalMarks.record(playerA, NETHER, 1L, 1L);
        PortalViewStreamer.ExternalMarks.record(playerB, OVERWORLD, 1L, 1L);
        assertEquals(3, PortalViewStreamer.ExternalMarks.size());

        PortalViewStreamer.ExternalMarks.removeDimension(playerA, OVERWORLD);
        assertEquals(2, PortalViewStreamer.ExternalMarks.size());
        assertFalse(PortalViewStreamer.ExternalMarks.contains(playerA, OVERWORLD, 1L));
        assertTrue(PortalViewStreamer.ExternalMarks.contains(playerA, NETHER, 1L));

        PortalViewStreamer.ExternalMarks.forget(playerA);
        assertEquals(1, PortalViewStreamer.ExternalMarks.size());
        assertTrue(PortalViewStreamer.ExternalMarks.contains(playerB, OVERWORLD, 1L));
    }

    @Test
    void publicEntryPointsGuardNullAndEmptyWithoutTouchingServerOrAllocatingRefs() {
        // 空参数/空集安全返回；标记表内不存任何 ServerPlayer 强引用（键为纯值记录）
        PortalViewStreamer.markExternallySent(null, OVERWORLD, List.of(new ChunkPos(0, 0)));
        PortalViewStreamer.markExternallySent(null, null, null);
        assertEquals(0, PortalViewStreamer.ExternalMarks.size());
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private static ResourceKey<Level> key(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }
}
