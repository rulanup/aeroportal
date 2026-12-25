package com.aeroportal.teleport;

import com.aeroportal.compat.SablePlots;
import com.mojang.serialization.Codec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.core.Holder;

/**
 * 远端视图专用的精简区块快照序列化器。
 *
 * <p><b>为什么不用 {@code ChunkSerializer.write}：</b>原版写盘方法会在服务端主线程序列化
 * {@code entities}（整块实体完整存档 NBT）、{@code block_entities}（全部方块实体完整 NBT）、
 * chunk attachments、刻计划、结构引用与高度图等；而客户端远端快照解码器
 * （{@code RemoteChunkData#decode}）只读 {@code sections} 中的 {@code Y}、{@code block_states}、
 * {@code biomes}、{@code BlockLight}、{@code SkyLight}。这里用与原版 {@code ChunkSerializer.write}
 * <b>完全相同</b>的 section 编码 codec 与循环条件直接构造精简 tag，不碰 {@code entities}/
 * {@code block_entities}/附件等键，二进制协议（{@code PortalChunkPayload} 的 {@code CompoundTag}
 * 字段）完全不变。
 *
 * <p><b>线程与不可变约定：</b>所有产出的 {@link CompoundTag} 在构造完成后视为只读——
 * 网络编码（{@code NbtIo.writeAnyTag}）只读不改 tag。光照字节数组在构造时复制一份
 * （原版 {@code ByteArrayTag(byte[])} 不克隆，直接持有传入数组），保证 {@link #writeCached}
 * 缓存的 tag 不会随后续光照引擎原地写 {@code DataLayer} 而被串改。
 */
public final class RemoteChunkSnapshotWriter {

    /** 客户端远端快照解码额外读取的高度基准键（可选，老包没有则走原回退逻辑）。 */
    public static final String MIN_Y_KEY = "aeroportalMinY";
    public static final String HEIGHT_KEY = "aeroportalHeight";

    /** 客户端 section 解码消费的 section 内键集合（供测试核对精简筛选不丢键）。 */
    public static final List<String> CONSUMED_SECTION_KEYS =
            List.of("Y", "block_states", "biomes", "SkyLight", "BlockLight");

    /** 与原版 {@code ChunkSerializer.BLOCK_STATE_CODEC} 完全同一 codec 构造参数。 */
    private static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC =
            PalettedContainer.codecRW(
                    Block.BLOCK_STATE_REGISTRY,
                    BlockState.CODEC,
                    PalettedContainer.Strategy.SECTION_STATES,
                    Blocks.AIR.defaultBlockState());

    /** 同一游戏 tick 内共享同版本编码结果的小容量 LRU（跨 tick 不复用，光照变化最迟下一 tick 必刷新）。 */
    private static final int MAX_CACHE_ENTRIES = 256;

    private record CacheKey(ResourceKey<net.minecraft.world.level.Level> dimension, long chunkKey) {
    }

    private record CachedSnapshot(long tick, long revision, boolean lightOn, CompoundTag tag) {
    }

    private static final Map<CacheKey, CachedSnapshot> CACHE = new LinkedHashMap<>(128, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CacheKey, CachedSnapshot> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };

    private RemoteChunkSnapshotWriter() {
    }

    /**
     * 直接从区块的 section 与光照引擎构造精简快照（编码格式与原版 section 完全一致）。
     */
    public static CompoundTag write(ServerLevel level, ChunkAccess chunk) {
        ChunkPos chunkPos = chunk.getPos();
        CompoundTag tag = NbtUtils.addCurrentDataVersion(new CompoundTag());
        tag.putInt("xPos", chunkPos.x);
        tag.putInt("yPos", chunk.getMinSection());
        tag.putInt("zPos", chunkPos.z);
        tag.putString("Status", BuiltInRegistries.CHUNK_STATUS.getKey(chunk.getPersistedStatus()).toString());

        LevelChunkSection[] sections = chunk.getSections();
        ListTag listTag = new ListTag();
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        Registry<Biome> registry = level.registryAccess().registryOrThrow(Registries.BIOME);
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec = makeBiomeCodec(registry);
        boolean lightCorrect = chunk.isLightCorrect();

        for (int sectionY = lightEngine.getMinLightSection(); sectionY < lightEngine.getMaxLightSection(); sectionY++) {
            int index = chunk.getSectionIndexFromSectionY(sectionY);
            boolean hasSection = index >= 0 && index < sections.length;
            DataLayer blockLayer = lightEngine.getLayerListener(LightLayer.BLOCK)
                    .getDataLayerData(SectionPos.of(chunkPos, sectionY));
            DataLayer skyLayer = lightEngine.getLayerListener(LightLayer.SKY)
                    .getDataLayerData(SectionPos.of(chunkPos, sectionY));
            if (hasSection || blockLayer != null || skyLayer != null) {
                CompoundTag sectionTag = new CompoundTag();
                if (hasSection) {
                    LevelChunkSection section = sections[index];
                    sectionTag.put("block_states", BLOCK_STATE_CODEC.encodeStart(NbtOps.INSTANCE,
                            section.getStates()).getOrThrow());
                    sectionTag.put("biomes", biomeCodec.encodeStart(NbtOps.INSTANCE,
                            section.getBiomes()).getOrThrow());
                }
                if (blockLayer != null && !blockLayer.isEmpty()) {
                    // 复制字节：防止缓存 tag 的 ByteArrayTag 共享 DataLayer 内部可变数组
                    sectionTag.putByteArray("BlockLight", blockLayer.getData().clone());
                }
                if (skyLayer != null && !skyLayer.isEmpty()) {
                    sectionTag.putByteArray("SkyLight", skyLayer.getData().clone());
                }
                if (!sectionTag.isEmpty()) {
                    sectionTag.putByte("Y", (byte) sectionY);
                    listTag.add(sectionTag);
                }
            }
        }

        tag.put("sections", listTag);
        if (lightCorrect) {
            tag.putBoolean("isLightOn", true);
        }
        tag.putInt(MIN_Y_KEY, chunk.getMinBuildHeight());
        tag.putInt(HEIGHT_KEY, chunk.getHeight());
        return tag;
    }

    /**
     * 同一服务端 tick、同一方块 revision、同一光照就绪标记下共享编码结果的只读 tag。
     * 跨 tick 或 revision 改变立即重新编码，绝不把旧方块/旧光照发给后来的玩家。
     */
    public static CompoundTag writeCached(ServerLevel level, ChunkAccess chunk) {
        long nowTick = level.getServer().getTickCount();
        long revision = blockRevisionOf(chunk);
        boolean lightOn = chunk.isLightCorrect();
        long key = ((long) chunk.getPos().x << 32) ^ (chunk.getPos().z & 0xFFFFFFFFL);
        CacheKey cacheKey = new CacheKey(chunk.getLevel().dimension(), key);
        synchronized (CACHE) {
            CachedSnapshot cached = CACHE.get(cacheKey);
            if (cached != null && cached.tick() == nowTick && cached.revision() == revision
                    && cached.lightOn() == lightOn) {
                return cached.tag();
            }
        }
        // 在锁外做昂贵的编码，避免多个服务器任务争锁（服务端正常只在主线程调用）
        CompoundTag encoded = write(level, chunk);
        synchronized (CACHE) {
            // 编码期间若同键已有同版本条目则直接复用已有实例（保证并发同版本收敛）
            CachedSnapshot existing = CACHE.get(cacheKey);
            if (existing != null && existing.tick() == nowTick && existing.revision() == revision
                    && existing.lightOn() == lightOn) {
                return existing.tag();
            }
            CACHE.put(cacheKey, new CachedSnapshot(nowTick, revision, lightOn, encoded));
        }
        return encoded;
    }

    /**
     * 纯函数：从已有的完整区块 NBT 中筛出客户端远端解码消费的键，不修改传入 tag。
     * 主要用于测试与校验精简键集合；生产热路径用 {@link #write} 直接跳过冗余序列化。
     */
    public static CompoundTag slimSectionsOnly(CompoundTag fullTag) {
        CompoundTag slim = new CompoundTag();
        if (fullTag == null) {
            return slim;
        }
        copyTagIfPresent(fullTag, slim, "DataVersion");
        copyTagIfPresent(fullTag, slim, "xPos");
        copyTagIfPresent(fullTag, slim, "yPos");
        copyTagIfPresent(fullTag, slim, "zPos");
        copyTagIfPresent(fullTag, slim, "Status");
        copyTagIfPresent(fullTag, slim, "sections");
        copyTagIfPresent(fullTag, slim, "isLightOn");
        copyTagIfPresent(fullTag, slim, MIN_Y_KEY);
        copyTagIfPresent(fullTag, slim, HEIGHT_KEY);
        return slim;
    }

    /** 当前短时缓存条目数（诊断/测试用）。 */
    public static int cachedEntries() {
        synchronized (CACHE) {
            return CACHE.size();
        }
    }

    /** 服务端停止/测试复位时清空共享缓存。 */
    public static void clearCache() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    /** 方块 revision（与 {@code LevelChunkBlockChangeMixin} 的 revision 同源；取不到时退 0）。 */
    public static long blockRevisionOf(ChunkAccess chunk) {
        if (chunk instanceof SablePlots.Revision revision) {
            return revision.aeroportal$plotRevision();
        }
        return chunk.getInhabitedTime();
    }

    private static void copyTagIfPresent(CompoundTag source, CompoundTag target, String key) {
        Tag value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }

    private static Codec<PalettedContainerRO<Holder<Biome>>> makeBiomeCodec(Registry<Biome> registry) {
        return PalettedContainer.codecRO(
                registry.asHolderIdMap(),
                registry.holderByNameCodec(),
                PalettedContainer.Strategy.SECTION_BIOMES,
                registry.getHolderOrThrow(Biomes.PLAINS));
    }
}
