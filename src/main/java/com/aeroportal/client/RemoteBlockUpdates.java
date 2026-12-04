package com.aeroportal.client;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 客户端：把服务端下发的<b>单个方块变更</b>写进远端区块缓存。
 *
 * <p><b>为什么不能就地改 {@link RemoteChunkData}：</b>网格缓存
 * （{@link RemoteMeshCache}）的失效判据是<b>对象身份</b>（{@code existing.source() == chunk}）。
 * 就地改字段等于"数据变了但身份没变"，门内那片地形会一直停在改动前那一帧；
 * 因此这里走 {@link RemoteChunkData#withBlockState} 产出新实例，再由
 * {@link RemoteChunkStorage#putDecoded} 换进缓存。
 *
 * <p><b>为什么区块不在缓存里就什么都不做：</b>远端缓存是"玩家正透过某扇门看到的出口区域"，
 * 收到一个不在其中的方块更新，说明这条更新对应的订阅已经结束（玩家走开 / 门被清除），
 * 或者包比区块本身先到。这两种情况都不该凭空造一个区块——造出来的区块缺光照与群系，
 * 会画出错误的染色与亮度。
 */
public final class RemoteBlockUpdates {

    /** 已成功应用的更新条数，供冒烟 harness 与诊断使用（判断这条链路有没有真的在跑）。 */
    private static int appliedCount;

    private RemoteBlockUpdates() {
    }

    /**
     * 应用一条远端方块更新。
     *
     * @param dimension    目标维度（包里的维度字符串还原而来）
     * @param x            方块世界坐标 X
     * @param y            方块世界坐标 Y
     * @param z            方块世界坐标 Z
     * @param blockStateId 全局方块状态 id（{@link Block#getId(BlockState)} 的逆运算）
     */
    public static void apply(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        if (dimension == null) {
            return;
        }
        RemoteChunkData chunk = RemoteChunkStorage.get(dimension, x >> 4, z >> 4);
        if (chunk == null) {
            return;
        }
        BlockState state = Block.stateById(blockStateId);
        RemoteChunkData updated = chunk.withBlockState(x & 15, y, z & 15, state);
        if (updated == chunk) {
            // 越界或状态没变：withBlockState 原样返回 this。此时绝不能写回缓存——
            // 写回会自增 revision 并换实例，让同一片区域每收到一条重复包就重烘焙一次。
            return;
        }
        RemoteChunkStorage.putDecoded(dimension, updated);
        appliedCount++;
    }

    /** 诊断/测试：累计应用了多少条更新。 */
    public static int applied() {
        return appliedCount;
    }

    /** 诊断/测试：清零计数（客户端每次连接/断开时调用，避免跨会话串数）。 */
    public static void reset() {
        appliedCount = 0;
    }
}
