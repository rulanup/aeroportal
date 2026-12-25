package com.aeroportal.portal;

import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.compat.create.PortalKineticIndex;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.Container;
import org.joml.Matrix3d;
import org.joml.Vector3d;

/**
 * 门洞实际占据方块格的**双向镜像**：两扇门的内腔被当作同一块空间。
 *
 * <h2>为什么不需要 SavedData</h2>
 *
 * <p>镜像关系是<b>完全派生</b>的：给定一对 link 与一个格子，对端格子由几何唯一决定，
 * 而且两侧写入的状态互为镜像（{@code mirror(mirror(s)) == s}）。也就是说"两侧都有这个方块"
 * 是系统的不变式，不需要额外记一份"哪些格子被镜像过"——多一份状态就多一处会与事实脱节的地方。
 *
 * <p>真正保证<b>只掉 1 份</b>的是删除方式：对侧用 {@code Level#setBlock(..., AIR, ...)} 静默清除，
 * 它<b>不产生掉落物</b>；玩家挖的那一侧由原版照常掉 1 份。全程没有任何一处调用
 * {@code destroyBlock} / {@code dropResources}，所以不存在"两边各掉一次"的路径。
 *
 * <h2>安全过滤</h2>
 *
 * <p>反射不是旋转：带朝向的方块在镜像后可能变成另一个合法状态，也可能根本不存在对应状态。
 * 所以只镜像"形状安全"的方块：门、床、高草这类<b>多格方块</b>直接拒绝；
 * 落地后如果对侧生成了 {@link Container}（箱子、熔炉…），立刻回滚成空气——容器一旦被复制，
 * 里面的物品就是真正的刷物品漏洞。
 */
public final class CavityMirror {

    /** 防重入：镜像写入本身会再次触发 {@code LevelChunk#setBlockState}。 */
    private static final ThreadLocal<Boolean> APPLYING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 可用 {@code -Daeroportal.cavityMirror=false} 同时关闭镜像和拆门清理。 */
    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("aeroportal.cavityMirror", "true"));

    static boolean enabled() { return ENABLED; }

    private CavityMirror() {
    }

    /**
     * 方块变更后的镜像入口，由 {@code LevelChunkBlockChangeMixin} 在服务端调用。
     *
     * <p>热路径：绝大多数方块都不在门洞里，第一次 {@code lookup} 就是一次哈希查表。
     */
    public static void onBlockChanged(ServerLevel level, BlockPos pos, BlockState newState) {
        if (!ENABLED) {
            return;
        }
        // 零门时 PortalKineticIndex 不可能有任何配对格（索引完全由 manager.all() 派生），O(1) 直接退出。
        PortalLinkManager manager = com.aeroportal.AeroPortals.links();
        if (manager == null || manager.isEmpty()) {
            return;
        }
        if (APPLYING.get()) {
            return;
        }
        PortalKineticIndex.Coupling coupling = PortalKineticIndex.lookup(level, pos);
        if (coupling == null) {
            return;
        }
        BlockPos partner = coupling.partner();
        // 对侧区块没加载时直接放弃：setBlock 会静默失败，硬写只会制造"一侧有、一侧没有"的错觉。
        // 这是 v1 已知边界，见 docs/CREATE-KINETICS.md。
        if (!level.isLoaded(partner)) {
            return;
        }
        if (CreateCompat.protectsRail(level, pos) || CreateCompat.protectsRail(level, partner)) return;
        BlockState current = level.getBlockState(partner);

        if (newState.isAir()) {
            if (!current.isAir()) {
                setSilently(level, partner, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                CreateCompat.onCavityChanged(level, pos, partner);
            }
            return;
        }
        if (!mirrorable(newState)) {
            return;
        }

        BlockState mirrored = mirrorState(newState, coupling.rotation());
        if (mirrored == current) {
            return;
        }
        setSilently(level, partner, mirrored);

        // 容器一旦被复制就是刷物品：落地后立刻回滚
        BlockEntity created = level.getBlockEntity(partner);
        if (created instanceof Container) {
            setSilently(level, partner, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        } else {
            CreateCompat.onCavityChanged(level, pos, partner);
        }
    }

    /**
     * 拆门时清空这条 link 两侧的内腔。
     *
     * <p>用几何直接枚举格子，不依赖任何历史记录——门已经不存在了，但格子还在。
     */
    public static void clearCavity(ServerLevel level, PortalGeometry geometry) {
        if (!ENABLED) {
            return;
        }
        int width = (int) Math.round(geometry.width());
        int height = (int) Math.round(geometry.height());
        Set<BlockPos> cells = new HashSet<>();
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                cells.add(PortalApertureCells.blockAt(geometry, u, v));
            }
        }
        for (BlockPos pos : cells) {
            if (!level.isLoaded(pos)) {
                continue;
            }
            if (!CreateCompat.protectsRail(level, pos) && !level.getBlockState(pos).isAir()) {
                setSilently(level, pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            }
        }
    }

    /** 静默写入：{@code setBlock} 不产生掉落物，这是"只掉 1 份"的全部依据。 */
    private static void setSilently(ServerLevel level, BlockPos pos, BlockState state) {
        boolean previous = APPLYING.get();
        APPLYING.set(Boolean.TRUE);
        try {
            level.setBlock(pos, state, Block.UPDATE_ALL);
        } finally {
            APPLYING.set(previous);
        }
    }

    /** 多格方块不镜像：镜像一半会留下无法解释的残骸。 */
    private static boolean mirrorable(BlockState state) {
        Block block = state.getBlock();
        return !(block instanceof DoorBlock)
                && !(block instanceof BedBlock)
                && !(block instanceof DoublePlantBlock);
    }

    /**
     * 把方块状态按反射矩阵镜像：只处理 {@link DirectionProperty}，其余属性原样保留。
     *
     * <p>轴属性（{@code AXIS}）不需要改：反射把 X 映到 -X，但轴是无符号的，值不变。
     */
    static BlockState mirrorState(BlockState state, Matrix3d reflection) {
        BlockState result = state;
        for (Property<?> property : state.getProperties()) {
            if (property instanceof DirectionProperty directionProperty) {
                Direction mirrored = mirrorDirection(reflection, state.getValue(directionProperty));
                if (result.hasProperty(directionProperty)) {
                    result = result.setValue(directionProperty, mirrored);
                }
            }
        }
        return result;
    }

    static Direction mirrorDirection(Matrix3d reflection, Direction direction) {
        Vector3d vector = new Vector3d(direction.getStepX(), direction.getStepY(), direction.getStepZ());
        reflection.transform(vector);
        return Direction.getNearest(vector.x, vector.y, vector.z);
    }
}
