package com.aeroportal.client;

import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * 只读的「远端区块视图」：把 {@link RemoteChunkStorage} 里解码后的方块喂给方块渲染器。
 *
 * <p>实现 {@link BlockAndTintGetter} 而不是造一个 {@code ClientLevel}：原版
 * {@code BlockRenderDispatcher#renderBatched} 只要求这个接口，而造 ClientLevel 需要
 * {@code ClientPacketListener}，并且会让远端区块进入原版的区块/实体/光照系统——正是要避免的污染。
 *
 * <p>光照取服务端下发的 SkyLight/BlockLight；缺数据时按天空 15 处理，宁可偏亮也不要整片全黑。
 * 生物群系染色取目标位置已加载的群系或远端 NBT 群系；缺数据时使用平原，不能让草木保留灰度贴图。
 */
class RemoteBlockView implements BlockAndTintGetter {

    private final Map<Long, RemoteChunkData> chunks;
    private final net.minecraft.world.level.Level local;
    private final RegistryAccess registryAccess;
    private final RemoteDimensionState dimensionState;
    private final int minY;
    private final int maxY;

    RemoteBlockView(Map<Long, RemoteChunkData> chunks, int minY, int maxY) {
        this(chunks, null, minY, maxY);
    }

    /**
     * @param local 客户端真实世界。中远距离门对的出口区块往往**已经在本地**，
     *              只是落在主相机 ViewArea 之外画不出来；这种区块直接读真实世界，
     *              方块状态与光照都是最新的，不必干等网络包。
     */
    // 这个视图所代表的维度有没有天空光（下界/末地没有）。决定 missingLight 的缺省值。
    //
    // 原实现只在 dimensionState != null 时才看 hasSkyLight()，而同维度视图的 dimensionState
    // 恒为 null（见下面第一个构造器），于是「同维度 + 下界 + 中远距离」这一组合会把缺失的
    // 天空光当成 15 —— 地下房间在门内被画成惨白。
    private final boolean hasSkyLight;

    RemoteBlockView(Map<Long, RemoteChunkData> chunks, net.minecraft.world.level.Level local,
                    int minY, int maxY) {
        this.chunks = chunks;
        this.local = local;
        this.registryAccess = local == null ? null : local.registryAccess();
        this.dimensionState = null;
        // 同维度视图：直接问本地维度的维度类型。拿不到 Level 时保守按「有天空光」——
        // 那是主世界的常态，也保留了改造前的行为。
        this.hasSkyLight = local == null || local.dimensionType().hasSkyLight();
        this.minY = minY;
        this.maxY = maxY;
    }

    /** 远端维度专用视图：只读已解码区块和共享注册表，不持有当前客户端 Level。 */
    RemoteBlockView(Map<Long, RemoteChunkData> chunks, RegistryAccess registryAccess,
                    RemoteDimensionState dimensionState) {
        this.chunks = chunks;
        this.local = null;
        this.registryAccess = registryAccess;
        this.dimensionState = dimensionState;
        this.hasSkyLight = dimensionState == null || dimensionState.hasSkyLight();
        this.minY = dimensionState.minBuildHeight();
        this.maxY = dimensionState.minBuildHeight() + dimensionState.height();
    }

    private boolean localLoaded(BlockPos pos) {
        return local != null && loaded(local, pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** ClientLevel.hasChunk always returns true on 1.21.1, including the empty placeholder. */
    static boolean loaded(net.minecraft.world.level.Level level, int cx, int cz) {
        return level.getChunkSource().getChunkNow(cx, cz) != null;
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    // 单槽最近列缓存（含未命中的 null 负缓存）：视图实例每次 pass/拾取单独构造且只读不可变快照 Map，
    // 烘焙一列时相邻数千次查询命中同一列，消掉绝大部分 Long 装箱与 HashMap 查找。
    private int cachedChunkX;
    private int cachedChunkZ;
    private RemoteChunkData cachedChunk;
    private boolean hasCachedChunk;

    private RemoteChunkData chunkAt(int chunkX, int chunkZ) {
        if (hasCachedChunk && cachedChunkX == chunkX && cachedChunkZ == chunkZ) {
            return cachedChunk;
        }
        RemoteChunkData found = chunks.get(key(chunkX, chunkZ));
        cachedChunkX = chunkX;
        cachedChunkZ = chunkZ;
        cachedChunk = found;
        hasCachedChunk = true;
        return found;
    }

    /** 本地已加载 LevelChunk 实例身份：区块卸载重载产生新实例时必不相等，防实例内 revision 从 0 撞车。 */
    Object localChunkIdentity(int chunkX, int chunkZ) {
        if (local == null) {
            return null;
        }
        return local.getChunkSource().getChunkNow(chunkX, chunkZ);
    }

    /** 本地已加载列的变更 revision（用于本地网格按实际变更失效而非固定 40 tick 盲烘）；不可用返回哨兵。 */
    long localChunkRevision(int chunkX, int chunkZ) {
        if (local == null) {
            return Long.MIN_VALUE;
        }
        var chunk = local.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk instanceof com.aeroportal.compat.SablePlots.Revision revision) {
            return revision.aeroportal$plotRevision();
        }
        return Long.MIN_VALUE;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        if (pos.getY() < minY || pos.getY() >= maxY) {
            return Blocks.AIR.defaultBlockState();
        }
        if (localLoaded(pos)) {
            return local.getBlockState(pos);
        }
        RemoteChunkData chunk = chunkAt(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return Blocks.AIR.defaultBlockState();
        }
        return chunk.stateAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    /**
     * 方块渲染路径不查询光照引擎（亮度走 {@link #getBrightness}），远端视图也没有真正的光照引擎，
     * 因此返回 {@code null}；任何调用方都必须先判空。
     */
    @Override
    public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
        return null;
    }

    @Override
    public int getHeight() {
        return maxY - minY;
    }

    @Override
    public int getMinBuildHeight() {
        return minY;
    }

    @Override
    public float getShade(Direction direction, boolean shade) {
        if (shade && com.aeroportal.compat.iris.IrisPortal.inView()
                && IrisMaterials.disableDirectionalShading()) return 1.0F;
        return shade ? switch (direction) {
            case DOWN -> 0.5F;
            case UP -> 1.0F;
            case NORTH, SOUTH -> 0.8F;
            case EAST, WEST -> 0.6F;
        } : 1.0F;
    }

    @Override
    public int getBrightness(LightLayer layer, BlockPos pos) {
        if (layer == LightLayer.SKY && dimensionState != null && !dimensionState.hasSkyLight()) {
            return 0;
        }
        if (localLoaded(pos)) {
            return local.getBrightness(layer, pos);
        }
        RemoteChunkData chunk = chunkAt(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return missingLight(layer);
        }
        int value = layer == LightLayer.SKY
                ? chunk.skyLightAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15)
                : chunk.blockLightAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
        if (value < 0) {
            return missingLight(layer);
        }
        return value;
    }

    @Override
    public int getRawBrightness(BlockPos pos, int amount) {
        return Math.max(getBrightness(LightLayer.SKY, pos) - amount, getBrightness(LightLayer.BLOCK, pos));
    }

    @Override
    public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
        Biome biome = null;
        if (localLoaded(pos)) {
            biome = local.getBiome(pos).value();
        } else if (registryAccess != null) {
            var registry = registryAccess.registryOrThrow(Registries.BIOME);
            RemoteChunkData chunk = chunkAt(pos.getX() >> 4, pos.getZ() >> 4);
            var id = chunk == null ? null : chunk.biomeAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
            biome = id == null ? null : registry.get(id);
            if (biome == null) {
                biome = registry.get(Biomes.PLAINS);
            }
        }
        return colorResolver.getColor(biome != null ? biome : PlainsFallback.BIOME, pos.getX(), pos.getZ());
    }

    Biome biomeAt(BlockPos pos) {
        if (registryAccess != null) {
            var registry = registryAccess.registryOrThrow(Registries.BIOME);
            if (localLoaded(pos)) {
                return local.getBiome(pos).value();
            }
            RemoteChunkData chunk = chunkAt(pos.getX() >> 4, pos.getZ() >> 4);
            var id = chunk == null ? null : chunk.biomeAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
            Biome biome = id == null ? null : registry.get(id);
            if (biome != null) {
                return biome;
            }
            biome = registry.get(Biomes.PLAINS);
            if (biome != null) {
                return biome;
            }
        }
        return PlainsFallback.BIOME;
    }

    private int missingLight(LightLayer layer) {
        // 缺省值必须跟着「这个维度有没有天空光」走：
        // 有 → 15（没下发光照的区段按露天处理）；没有 → 0（下界/末地本来就没有天空光）。
        return layer == LightLayer.SKY && hasSkyLight ? 15 : 0;
    }

    /** 无 Level/群系注册表时也能尊重草、树叶、水各自的 resolver；颜色为原版平原色。 */
    private static final class PlainsFallback {
        private static final Biome BIOME = new Biome.BiomeBuilder()
                .temperature(0.8F).downfall(0.4F)
                .specialEffects(new BiomeSpecialEffects.Builder()
                        .fogColor(0xC0D8FF).skyColor(0x78A7FF)
                        .waterColor(0x3F76E4).waterFogColor(0x050533)
                        .grassColorOverride(0x91BD59).foliageColorOverride(0x77AB2F).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY)
                .build();
    }

    @Override
    public int getLightEmission(BlockPos pos) {
        return getBlockState(pos).getLightEmission();
    }

}
