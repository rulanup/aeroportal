package com.aeroportal.mixin;

import com.aeroportal.portal.CavityMirror;
import com.aeroportal.teleport.RemoteViewBlockWatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 远端视区的方块变更源头：在 {@code LevelChunk#setBlockState} 的 RETURN 处抓"改成了什么"。
 *
 * <p><b>为什么注入 {@code LevelChunk} 而不是 {@code Level#setBlock}：</b>服务端所有真正的
 * 方块落定最终都要经过 {@code LevelChunk#setBlockState}（{@code Level#setBlock}、
 * 区块生成后的装饰、结构写入、爆炸都是），而 {@code Level#setBlock} 还带着"没变就不写"的
 * 短路与方块快照（{@code captureBlockSnapshots}）的延迟提交。挂在最底层这一步，
 * 才能保证"方块真的变了"就一定会被看到，且不会因为一次 {@code setBlock} 产生重复通知。
 *
 * <p><b>为什么必须取实际状态而不是返回值：</b>{@code setBlockState} 的返回值是<b>旧</b>状态
 * （无变化时返回 {@code null}），把它当成新状态发出去会让客户端把方块改回原样。
 * 所以这里在 RETURN 之后回读 {@code getBlockState(pos)}。
 *
 * <p><b>为什么先判 {@code ServerLevel}：</b>客户端的 {@code LevelChunk} 走的是同一个方法
 * （原版 {@code ClientboundBlockUpdatePacket} 的处理链路）。不判的话，客户端每收到一条
 * 方块更新就会在本地再触发一次广播，纯属空转。
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkBlockChangeMixin implements com.aeroportal.compat.SablePlots.Revision {
    @org.spongepowered.asm.mixin.Unique private long aeroportal$revision;
    @Override public long aeroportal$plotRevision() { return aeroportal$revision; }

    /**
     * 描述符必须写全：{@code setBlockState} 在 {@code LevelChunk} 与 {@code ChunkAccess}
     * 上都有同名方法，只给名字会让 Mixin 在解析阶段报歧义/找不到。
     */
    @Inject(
            method = "setBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Z)"
                    + "Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"))
    private void aeroportal$onBlockChanged(BlockPos pos, BlockState state, boolean isMoving,
                                           CallbackInfoReturnable<BlockState> cir) {
        LevelChunk chunk = (LevelChunk) (Object) this;
        if (cir.getReturnValue() != null && cir.getReturnValue() != state) aeroportal$revision++;
        Level level = chunk.getLevel();
        if (!(level instanceof ServerLevel)) {
            return;
        }
        // 原版用 null 表示"这次没有真的改到方块"（写入同状态、或往全空区段写空气）：
        // 这种情形不必再回读，也不必进暂存表。
        if (cir.getReturnValue() == null) {
            return;
        }
        // 把**旧状态**也传下去：光照刷新要判「这次变更是否动了发光/透光属性」，
        // 只有新旧对比才判得准（只看新状态无法识别「把火把挖掉」这种变暗）。
        // 原版 `setBlockState` 的返回值就是旧状态（null 已在上面跳过）。
        RemoteViewBlockWatcher.onBlockChanged(level, pos, cir.getReturnValue(), chunk.getBlockState(pos));
        // 门洞内腔的双向镜像：挂在这一层是因为它覆盖玩家放置、破坏、爆炸、活塞推动等所有落定路径
        // 传参数里的 state：它是"本次要写入的新状态"，而 RETURN 时回读 chunk 可能还是旧状态
        CavityMirror.onBlockChanged((ServerLevel) level, pos, state);
        com.aeroportal.compat.pipe.PipeLinks.changed((ServerLevel) level, pos);
    }
}
