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

    /** 玩家脚下区块：出口就在自己身边，原版会正常同步，不需要旁路。 */
    @Test
    void exitInThePlayersOwnChunkNeedsNoStreaming() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(8.0, 8.0, 2, 0, 0));
    }

    /** 视距内（含边缘余量）：仍然交给原版。 */
    @Test
    void exitInsideClientViewDistanceNeedsNoStreaming() {
        // 视距 2 区块 → 覆盖 (2+1)*16 = 48 格；出口区块中心在 40 格外
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, 0.0, 2, 2, 0));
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

    /** 非有限坐标不能触发推送（否则会朝 NaN 区块发包）。 */
    @Test
    void nonFinitePlayerPositionNeverStreams() {
        assertFalse(PortalViewStreamer.needsRemoteStreaming(Double.NaN, 0.0, 2, 500, 500));
        assertFalse(PortalViewStreamer.needsRemoteStreaming(0.0, Double.POSITIVE_INFINITY, 2, 500, 500));
    }
}
