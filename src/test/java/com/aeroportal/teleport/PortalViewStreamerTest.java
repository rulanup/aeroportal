package com.aeroportal.teleport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 远端区块流式推送的触发判定。
 *
 * <p>判定写错不会崩：写宽了每 tick 重发、写窄了永远不发，两种都只在实机里表现为
 * "透视没地形"或"网络卡"，因此把它抽成纯函数钉在单测里。
 */
class PortalViewStreamerTest {

    /** 跨维度入口与出口坐标重合时，目标区块仍须走隔离流式通道。 */
    @Test
    void crossDimensionCoordinatesDoNotSuppressStreaming() {
        assertTrue(PortalViewStreamer.needsRemoteStreaming(8.0, 8.0, 12, 0, 0, true));
    }

    /** 同维度近出口继续交给原版区块同步。 */
    @Test
    void sameDimensionNearExitStillUsesVanillaChunks() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(8.0, 8.0, 12, 0, 0, false));
    }

    /** 玩家脚下区块：出口就在自己身边，原版会正常同步，不需要旁路。 */
    @Test
    void exitInThePlayersOwnChunkNeedsNoStreaming() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(8.0, 8.0, 2, 0, 0));
    }

    /** 中远距离（实机日志里的 200~260 格）：区块虽在视距内，但 ViewArea 边缘会切掉出口，必须提前推送。 */
    @Test
    void midRangeExitIsStreamedBeforeItLeavesTheViewDistance() {
        // 视距 12 → 安全半径 128 格；出口区块中心 248 格，属于"区块已同步但画不出来"的区间
        assertTrue(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 12, 15, 0));
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 12, 2, 0));
    }

    /**
     * 视距内：仍然交给原版。
     *
     * <p>安全半径现在是 {@code max(32, (viewDistance - 4) * 16)}（与渲染侧同一口径），
     * 所以"近"的判据也跟着变：视距 12 时 40 格外仍算近；视距 2 时下限 32 格，隔壁区块不推送。
     */
    @Test
    void exitInsideClientViewDistanceNeedsNoStreaming() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 12, 2, 0));
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 2, 1, 0));
    }

    /** 超出视距：必须走流式旁路。 */
    @Test
    void exitBeyondClientViewDistanceIsStreamed() {
        assertTrue(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 8, 200, 0));
        assertTrue(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 2, 4, 0));
    }

    /** 视距 0（极小视距客户端）时，隔壁区块也要走旁路。 */
    @Test
    void zeroViewDistanceStillStreamsNeighbourChunks() {
        assertTrue(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 0, 2, 0));
    }

    /** 推送半径必须覆盖 64~80 格视锥纵深：半径 2 只够看到门口一小片，实机会是虚空。 */
    @Test
    void streamingRadiusCoversThePortalViewDepth() {
        assertTrue(PortalViewStreamer.STREAM_RADIUS_CHUNKS >= 4,
                "radius " + PortalViewStreamer.STREAM_RADIUS_CHUNKS + " is too small for a 64-80 block view depth");
        // 半径 4 → 9×9 = 81 个区块 = 144×144 格
        assertEquals(81, PortalViewStreamer.orderedChunks(0, 0, PortalViewStreamer.STREAM_RADIUS_CHUNKS).size());
    }

    /** 由近及远：第一个必须是出口区块本身，且距离单调不减。 */
    @Test
    void orderedChunksStartsAtTheExitChunkAndGrowsOutwards() {
        var ordered = PortalViewStreamer.orderedChunks(10, -20, 3);
        assertEquals(49, ordered.size(), "radius 3 must cover 7x7 chunks");
        assertEquals(10, ordered.get(0).x, "the exit chunk itself must be streamed first");
        assertEquals(-20, ordered.get(0).z, "the exit chunk itself must be streamed first");
        int previous = -1;
        for (var pos : ordered) {
            int dx = pos.x - 10;
            int dz = pos.z + 20;
            int distance = dx * dx + dz * dz;
            assertTrue(distance >= previous, "chunk order is not nearest-first at " + pos);
            previous = distance;
        }
        // 最后一个必须是半径 3 的某个角（|dx| + |dz| = 6）
        var last = ordered.get(ordered.size() - 1);
        assertEquals(6, Math.abs(last.x - 10) + Math.abs(last.z + 20),
                "the farthest chunk must be a corner of the radius");
    }

    /** 同一圈内的顺序必须稳定（可回归），否则每次推送顺序漂移会让断言时红时绿。 */
    @Test
    void equalDistanceChunksKeepADeterministicOrder() {
        var first = PortalViewStreamer.orderedChunks(0, 0, 2);
        var second = PortalViewStreamer.orderedChunks(0, 0, 2);
        assertEquals(first, second);
    }

    /** 非有限坐标不能触发推送（否则会朝 NaN 区块发包）。 */
    @Test
    void nonFinitePlayerPositionNeverStreams() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(Double.NaN, 0.0, 2, 500, 500));
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, Double.POSITIVE_INFINITY, 2, 500, 500));
    }
}
