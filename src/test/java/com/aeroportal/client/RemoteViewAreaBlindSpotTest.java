package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 中远距离门对的 {@code ViewArea} 盲区判定。
 *
 * <p><b>实机证据：</b>门对相距约 200~260 格时，出口区块其实已经在 {@code ClientChunkCache} 里，
 * 但虚拟相机（{@code virtDist=239.666}）落在以**主相机**为中心的 {@code LevelRenderer.viewArea}
 * 之外（{@code virtualCamInside=false}）。原版通道只能取到网格边缘的区段，虚拟相机前方 0~150 格
 * 全是空的——这就是"透过门看过去只有远处一条地形"。
 *
 * <p>所以判定不能只看"区块在不在本地"，必须同时看 ViewArea 与安全半径。
 */
class RemoteViewAreaBlindSpotTest {

    /** 实机日志里的那一帧：区块在本地，但虚拟相机在 ViewArea 之外。 */
    @Test
    void midRangeExitInsideChunkCacheButOutsideViewAreaStillNeedsRemote() {
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(true, false, 239.666, 12),
                "a virtual camera outside the main ViewArea must use the remote layer");
    }

    /** 即使虚拟相机还在网格内，超过"视距 - 4 区块"也要走远端层（网格边缘随时会切掉出口）。 */
    @Test
    void exitBeyondSafeReachNeedsRemoteEvenInsideTheGrid() {
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(true, true, 239.666, 12));
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(true, true, 130.0, 12));
    }

    /** 近门对仍然走原版通道，不能被远端层抢走。 */
    @Test
    void nearExitKeepsTheVanillaPath() {
        assertFalse(RemoteTerrainRenderer.needsRemoteTerrain(true, true, 40.0, 12));
        assertFalse(RemoteTerrainRenderer.needsRemoteTerrain(true, true, 0.0, 12));
    }

    /** 出口区块压根不在本地：无条件远端层。 */
    @Test
    void missingExitChunkAlwaysNeedsRemote() {
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(false, true, 1.0, 32));
    }

    /** 安全半径随视距缩放，且下限 32 格（极小视距的客户端也要能用）。 */
    @Test
    void safeReachScalesWithRenderDistance() {
        assertEquals(128.0, RemoteTerrainRenderer.remoteReachBlocks(12), 1.0e-9);
        assertEquals(448.0, RemoteTerrainRenderer.remoteReachBlocks(32), 1.0e-9);
        assertEquals(32.0, RemoteTerrainRenderer.remoteReachBlocks(4), 1.0e-9);
        assertEquals(32.0, RemoteTerrainRenderer.remoteReachBlocks(0), 1.0e-9);
    }

    /** 距离算不出来（相机缺失/NaN）时宁可走远端层，也不要赌原版能画出来。 */
    @Test
    void unknownDistanceFallsBackToRemote() {
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(true, true, Double.NaN, 12));
        assertTrue(RemoteTerrainRenderer.needsRemoteTerrain(true, true, Double.POSITIVE_INFINITY, 12));
    }
}
