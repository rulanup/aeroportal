package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.net.RemoteEntityRemovePayload;
import com.aeroportal.net.RemoteEntitySpawnPayload;
import com.aeroportal.net.RemoteEntityUpdatePayload;
import com.mojang.authlib.GameProfile;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 服务端：把远端视区里的<b>实体</b>同步给正在透过门看那片世界的玩家。
 *
 * <p><b>为什么必须自建一套 seenBy：</b>原版实体同步完全依赖 {@code ChunkMap} 的
 * 「这个区块被谁追踪」集合（{@code isChunkTracked}），而该集合由
 * {@code ChunkMap#applyChunkTrackingView} 维护，那里有一条
 * {@code player.level() == this.level} 的守卫。跨维度时远端维度的 {@code ChunkMap}
 * 面对的玩家永远属于另一个维度，守卫恒 false ⇒ <b>一个实体包都不会发</b>；
 * 同维度但出口远到视距外时，那片区块也不在玩家的追踪集合里，同样是零发包。
 * 更上游还有一层：{@code LevelRenderer} 遍历的是 {@code this.level.entitiesForRendering()}，
 * 而 {@code this.level} 就是 {@code minecraft.level}（源维度），远端维度根本没有被渲染，
 * 门内那一段画面里也就永远没有实体。所以这里不试图"借用"原版通道，
 * 而是自己算「谁在看哪片区域」，再用 {@link PacketDistributor#sendToPlayer} 直发。
 *
 * <p><b>为什么订阅来源复用 {@link PortalViewStreamer#subscriptions()}：</b>门内能看到的
 * 地形与门内能看到的实体必须是<b>同一片区域</b>。两处各算一套半径/中心，
 * 迟早会出现"地形画到了、实体没跟上"或反之的错位；共用同一份快照则天然一致。
 * 早退条件也照 {@link RemoteViewBlockWatcher} 的范式：没有订阅时这条链路没有任何产出，
 * 连扫描都不该做。
 *
 * <p><b>为什么是差分而不是每 tick 全量：</b>一个 9×9 区块的视区里站着几十个实体，
 * 每 tick 全量重发既吃带宽又会在主线程上序列化一遍；而实体绝大多数 tick 是静止的。
 * 因此这里只发三类事件：新出现的（spawn，带完整装备）、超过阈值的（update，只带位姿/状态）、
 * 消失的（remove，按维度批量合并）。
 *
 * <p><b>为什么镜像实体在客户端必须 {@code setId(serverId)}：</b>客户端 {@code new} 出来的
 * 实体实例会领到一个<b>全新的</b>全局 id（{@code Entity} 构造器里自增），与服务器那个 id 无关；
 * 而服务端 entityId 在同一 JVM 内全局递增、跨维度不撞号，正好可以当作客户端
 * {@code ClientLevel} 的 byId 索引键。两边都用服务器 id，才能让 update/remove 命中同一个镜像。
 *
 * <p><b>为什么阈值取 0.02 格 / 1 度：</b>0.02 格是原版 {@code ServerEntity} 判定
 * 「需要重发位置」的同一量级——比它更细的抖动在门内那几个像素的投影上根本看不出来，
 * 却会让每个走动的实体每 tick 都产生一条包。角度同理：门内实体的朝向投影尺度很小，
 * 1 度以内的转动不可见。
 *
 * <p><b>为什么位置更新按 2 tick 节流、而姿态/状态变化不节流：</b>节流对齐原版
 * {@code ServerEntity} 的 {@code updateInterval = 2}，位置抖动属于"连续量"，晚 1 tick
 * 只是插值更粗糙；而 pose/flags/health 是<b>离散事件</b>（抬手、潜行、受击、开盾），
 * 晚 1 tick 就会表现为"动作做完了才看到"。两者的取舍方向相反，因此分成两条闸。
 *
 * <p><b>为什么 remove 之前还要查一遍"别的门是否仍在看它"：</b>同一位玩家可能同时看着
 * 两扇门，而两扇门在<b>同一个远端维度</b>里且视区重叠。此时同一个 entityId 同时登记在两条
 * 订阅下，而客户端的镜像只按 (维度, entityId) 存一份。若第一扇门关掉时无条件 remove，
 * 另一条订阅仍认为该实体"已存在"、不会补发 spawn ⇒ 实体在门内<b>永久消失</b>。
 * 因此所有 remove 都先过 {@link #trackedElsewhere}。
 *
 * <p>线程模型：全部状态（{@link #TRACKED}）只在服务端主线程读写，
 * 与 {@link PortalViewStreamer} / {@link RemoteViewBlockWatcher} 相同，不加锁。
 */
public final class RemoteEntityStreamer {

    /** 与 {@code CrossPortalDiggingService} / {@code CrossPortalInteractionService} 同一开关。 */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    /**
     * 每 tick 每个订阅最多发多少条 spawn。
     *
     * <p><b>为什么要有上限：</b>玩家刚走到门口的那一 tick，视区里可能同时出现几十个实体
     * （村庄、刷怪笼、牧场）。一次性全发会在主线程上序列化几十条带完整装备的包，表现为
     * "走到门口卡一下"。超额的实体<b>不丢弃</b>——本 tick 不入表，下一 tick 自然又被判为
     * "新出现"，继续发，几 tick 内铺满。
     */
    static final int SPAWNS_PER_TICK = 32;

    /** 位置/角度更新的最小间隔（tick），对齐原版 {@code ServerEntity#updateInterval}。 */
    static final int UPDATE_INTERVAL_TICKS = 2;

    /** 静止实体的心跳间隔（tick）。必须显著小于客户端 RemoteEntityStore 的过期阈值。 */
    static final int HEARTBEAT_INTERVAL_TICKS = 40;

    /** Complete spawn snapshots periodically repair a lost client mirror or an update received for an unknown id. */
    static final int RESPAWN_INTERVAL_TICKS = 80;

    /** 位置变化阈值（平方）：0.02 格。 */
    static final double POSITION_EPSILON_SQR = 0.02 * 0.02;

    /** 角度变化阈值（度）。 */
    static final float ROTATION_EPSILON_DEGREES = 1.0F;

    /** 一条 remove 包最多合并多少个 id：太小会拆成很多包，太大单包会顶到帧上限。 */
    static final int REMOVE_BATCH = 256;

    /**
     * 追踪条目总数上限。
     *
     * <p><b>为什么需要它：</b>一个被刷怪塔灌满的视区里可能有几千个实体，全表会一直涨到
     * 内存与带宽都撑不住。超出时按「离视区中心最远」淘汰并发 remove——门内真正看得到的
     * 只有中心那一片，远处的实体本来就缩成几个像素。
     *
     * <p>淘汰后这些实体下一 tick 会被重新扫到，但因为候选是按距离升序处理的，
     * 中心区域先占额度，被反复淘汰的始终是最外圈那一小撮，不会形成全表 churn。
     */
    static final int MAX_TRACKED = 1024;

    /** 装备下发顺序：客户端按下标还原到同一个槽位，顺序是协议的一部分。 */
    private static final EquipmentSlot[] EQUIPMENT_ORDER = {
            EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND, EquipmentSlot.FEET,
            EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD};

    // 共享标志位（原版 metadata 索引 0，Entity.DATA_SHARED_FLAGS_ID 的位定义）。
    private static final int FLAG_ON_FIRE = 1;
    private static final int FLAG_SHIFT_KEY_DOWN = 1 << 1;
    private static final int FLAG_SPRINTING = 1 << 3;
    private static final int FLAG_SWIMMING = 1 << 4;
    private static final int FLAG_INVISIBLE = 1 << 5;
    private static final int FLAG_GLOWING = 1 << 6;
    private static final int FLAG_FALL_FLYING = 1 << 7;

    // 生物标志位（原版 metadata 索引 8，LivingEntity.DATA_LIVING_ENTITY_FLAGS 的值定义）。
    private static final int LIVING_USING_ITEM = 1;
    private static final int LIVING_OFF_HAND = 2;
    private static final int LIVING_SPIN_ATTACK = 4;

    /** 「玩家 × 物理视区」：与 {@link PortalViewStreamer} 合并后的物理视区一致，避免同一区域重复扫实体/重复发包。 */
    private record Key(UUID player, String dimension, int centerChunkX, int centerChunkZ) {
    }

    /**
     * 某个实体<b>最后一次发给客户端</b>的样子。
     *
     * <p>差分必须对着「已发送」而不是「实体当前」做：被节流挡下的那次移动如果记进快照，
     * 下一次就再也比不出差异，实体在门内会永久停在旧位置。
     */
    private record Snapshot(UUID uuid, double x, double y, double z,
                            float yRot, float xRot, float yHeadRot, float yBodyRot,
                            int pose, byte flags, byte livingFlags, float health,
                            int equipmentHash, long lastSentTick, long lastSpawnTick) {
    }

    /**
     * 一条订阅的追踪区：往哪儿发（玩家）、发的包该写哪个维度、中心在哪（距离排序与淘汰用）、
     * 以及这个区里已经在客户端存在的实体。
     *
     * <p><b>为什么把玩家与维度一起存进追踪表：</b>订阅消失（玩家走开、门被清除）时，
     * 必须给<b>那位玩家</b>补一条 remove，否则客户端会留下永远不动的幽灵实体。
     * 而按 UUID 回查 {@code PlayerList} 会丢掉 GameTest 夹具里的玩家（他们只挂在 level 上），
     * 所以只能把 {@link ServerPlayer} 引用一并留在表里——理由与
     * {@link PortalViewStreamer.Subscription} 完全相同。
     */
    private record Region(ServerPlayer player, String dimension, int centerChunkX, int centerChunkZ,
                          Int2ObjectOpenHashMap<Snapshot> entities) {
    }

    /** 淘汰候选：按离中心最远排序用。 */
    private record Candidate(Key key, int entityId, double distanceSq) {
    }

    /** 注册名文本缓存（EntityType 单例 identity key）：避免每实体每 tick 重复 ResourceLocation.toString() 分配。 */
    private static final Map<net.minecraft.world.entity.EntityType<?>, String> TYPE_ID_CACHE =
            new IdentityHashMap<>();

    /** 键的插入顺序无关紧要，但用 {@link LinkedHashMap} 让诊断输出与淘汰顺序可复现。 */
    private static final Map<Key, Region> TRACKED = new LinkedHashMap<>();

    private RemoteEntityStreamer() {
    }

    /**
     * 每 tick 调一次（{@code ServerTickEvent.Post}）。
     *
     * <p>整段包一层 {@code catch RuntimeException}：实体同步是<b>增强项</b>，
     * 任何一条脏数据（半死的实体、被外部模组改坏的 metadata）都不该把服务端 tick 打断。
     * 失败时只落 debug，下一 tick 的差分自会重新对齐。
     */
    public static void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        try {
            stream(server);
        } catch (RuntimeException broken) {
            AeroPortals.LOGGER.debug("{} remote entity stream failed: {}",
                    AeroPortals.MODID, broken.toString());
        }
    }

    private static void stream(MinecraftServer server) {
        List<PortalViewStreamer.Subscription> subscriptions = PortalViewStreamer.subscriptions();
        if (subscriptions.isEmpty()) {
            // 没有任何订阅：客户端那边不可能还留着镜像（订阅消失时已补 remove），
            // 这里只需把服务端的表清干净，避免它跨会话/跨存档一直攒着。
            int removed = TRACKED.isEmpty() ? 0 : dropAll();
            debug(0, 0, 0, 0, removed);
            return;
        }
        long now = server.getTickCount();
        Set<Key> live = new HashSet<>(subscriptions.size() * 2);
        int scanned = 0;
        int spawned = 0;
        int updated = 0;
        int removed = 0;
        for (PortalViewStreamer.Subscription subscription : subscriptions) {
            if (!AeroPortalsNetwork.accepts(subscription.player(), RemoteEntitySpawnPayload.TYPE)) continue;
            boolean canUpdate = AeroPortalsNetwork.accepts(subscription.player(), RemoteEntityUpdatePayload.TYPE);
            String dimension = subscription.dimension().location().toString();
            Key key = new Key(subscription.playerId(), dimension, subscription.centerChunkX(), subscription.centerChunkZ());
            // 同一物理视区本轮只扫一次、只发一份（同玩家同区域正反向 link 合并）
            if (!live.add(key)) {
                continue;
            }
            ServerLevel level = server.getLevel(subscription.dimension());
            if (level == null) {
                Region stale = TRACKED.remove(key);
                if (stale != null) {
                    removed += removeAll(stale);
                }
                continue;
            }
            List<Entity> found = new ArrayList<>(level.getEntities(
                    EntityTypeTest.forClass(Entity.class), box(level, subscription),
                    entity -> visible(entity, subscription)));
            scanned += found.size();
            double centerX = subscription.centerChunkX() * 16.0 + 8.0;
            double centerZ = subscription.centerChunkZ() * 16.0 + 8.0;
            found.sort(Comparator.comparingDouble(entity -> horizontalDistanceSq(entity, centerX, centerZ)));
            // Key 含维度与中心区块：同一 Key 的维度必然相同，直接复用差分表。
            Region previousRegion = TRACKED.get(key);
            Int2ObjectOpenHashMap<Snapshot> entries = previousRegion == null
                    ? new Int2ObjectOpenHashMap<>() : previousRegion.entities();
            Region region = new Region(subscription.player(), dimension, subscription.centerChunkX(),
                    subscription.centerChunkZ(), entries);
            TRACKED.put(key, region);
            IntOpenHashSet seen = new IntOpenHashSet(Math.max(16, entries.size() * 2));
            int budget = SPAWNS_PER_TICK;
            for (Entity entity : found) {
                int entityId = entity.getId();
                // 先记 seen 再判额度：被额度挡下的实体本 tick 不算"消失"，
                // 下一 tick 它仍是"新出现"，继续排队，不会丢。
                seen.add(entityId);
                String typeId = null;
                int pose = entity.getPose().id();
                byte flags = flags(entity);
                byte livingFlags = livingFlags(entity);
                float health = entity instanceof LivingEntity living ? living.getHealth() : 0.0F;
                int equipmentHash = equipmentHash(entity);
                Snapshot previous = entries.get(entityId);
                if (previous == null || previous.equipmentHash() != equipmentHash) {
                    // 新实体或装备变化才解析 typeId；纯位置 update 包不需要类型字符串。
                    typeId = cachedTypeId(entity);
                    if (typeId == null) {
                        continue;
                    }
                    if (budget <= 0) {
                        continue;
                    }
                    budget--;
                    PacketDistributor.sendToPlayer(subscription.player(), new RemoteEntitySpawnPayload(
                            dimension, entityId, entity.getUUID(), name(entity), typeId,
                            entity.getX(), entity.getY(), entity.getZ(),
                            entity.getYRot(), entity.getXRot(), entity.getYHeadRot(), bodyRot(entity),
                            pose, flags, livingFlags, health, equipment(entity)));
                    entries.put(entityId, snapshot(entity, pose, flags, livingFlags, health, equipmentHash, now, now));
                    spawned++;
                    continue;
                }
                boolean critical = previous.pose() != pose
                        || previous.flags() != flags
                        || previous.livingFlags() != livingFlags
                        || Float.compare(previous.health(), health) != 0;
                double dx = entity.getX() - previous.x();
                double dy = entity.getY() - previous.y();
                double dz = entity.getZ() - previous.z();
                boolean moved = dx * dx + dy * dy + dz * dz > POSITION_EPSILON_SQR
                        || rotationDelta(entity.getYRot(), previous.yRot()) > ROTATION_EPSILON_DEGREES
                        || Math.abs(entity.getXRot() - previous.xRot()) > ROTATION_EPSILON_DEGREES
                        || rotationDelta(entity.getYHeadRot(), previous.yHeadRot()) > ROTATION_EPSILON_DEGREES
                        || rotationDelta(bodyRot(entity), previous.yBodyRot()) > ROTATION_EPSILON_DEGREES;
                // **心跳**：静止且状态不变的实体也要定期发一次。
                //
                // 客户端的镜像表有 100 tick 过期清理（服务端漏发 remove 时的兜底）。
                // 若这里只在"变化时"发包，一个站着不动的玩家 5 秒后就会从门里消失——
                // 而且不会自愈，因为服务端认为"已经发过了"、不会重发 spawn。
                // 40 tick 远小于 100，留足两次丢包余量。
                if (now - previous.lastSpawnTick() >= RESPAWN_INTERVAL_TICKS) {
                    typeId = cachedTypeId(entity);
                    if (typeId == null) {
                        continue;
                    }
                    if (budget <= 0) {
                        continue;
                    }
                    budget--;
                    PacketDistributor.sendToPlayer(subscription.player(), new RemoteEntitySpawnPayload(
                            dimension, entityId, entity.getUUID(), name(entity), typeId,
                            entity.getX(), entity.getY(), entity.getZ(),
                            entity.getYRot(), entity.getXRot(), entity.getYHeadRot(), bodyRot(entity),
                            pose, flags, livingFlags, health, equipment(entity)));
                    entries.put(entityId, snapshot(entity, pose, flags, livingFlags, health, equipmentHash, now, now));
                    spawned++;
                    continue;
                }
                boolean heartbeat = now - previous.lastSentTick() >= HEARTBEAT_INTERVAL_TICKS;
                if (!canUpdate || (!critical && !moved && !heartbeat)) {
                    continue;
                }
                // 离散状态（抬手/潜行/受击）立即发；只有"连续量"吃节流。
                if (!critical && now - previous.lastSentTick() < UPDATE_INTERVAL_TICKS) {
                    continue;
                }
                PacketDistributor.sendToPlayer(subscription.player(), new RemoteEntityUpdatePayload(
                        dimension, entityId, entity.getX(), entity.getY(), entity.getZ(),
                        entity.getYRot(), entity.getXRot(), entity.getYHeadRot(), bodyRot(entity),
                        pose, flags, livingFlags, health));
                entries.put(entityId, snapshot(entity, pose, flags, livingFlags, health, equipmentHash, now,
                        previous.lastSpawnTick()));
                updated++;
            }
            if (!entries.isEmpty()) {
                List<Integer> gone = new ArrayList<>();
                for (IntIterator it = entries.keySet().iterator(); it.hasNext();) {
                    int entityId = it.nextInt();
                    if (!seen.contains(entityId)) {
                        gone.add(entityId);
                    }
                }
                if (!gone.isEmpty()) {
                    removed += sendRemoves(region, gone);
                    for (int i = 0; i < gone.size(); i++) {
                        entries.remove(gone.get(i).intValue());
                    }
                }
            }
        }
        // 订阅消失（玩家走开 / 换侧 / 门被清除）：把该区残留的实体 remove 掉再删表。
        for (Key key : new ArrayList<>(TRACKED.keySet())) {
            if (live.contains(key)) {
                continue;
            }
            Region gone = TRACKED.remove(key);
            if (gone != null) {
                removed += removeAll(gone);
            }
        }
        // 低水位回滞淘汰：超上限时一次多腾一点余量（至低水位），避免每 tick 差一两条就全表重排淘汰的外圈振荡
        int totalTracked = tracked();
        int lowWater = MAX_TRACKED - Math.min(128, MAX_TRACKED / 8);
        if (totalTracked > MAX_TRACKED) {
            removed += evictFarthest(totalTracked - lowWater);
        }
        debug(subscriptions.size(), scanned, spawned, updated, removed);
    }

    /**
     * 视区盒子。
     *
     * <p>范围必须与 {@link PortalViewStreamer#orderedChunks} 下发的区块集合<b>逐区块相等</b>：
     * 那里是 {@code [center - r, center + r]} 的对称区间（{@code RemoteViewBlockWatcher#match}
     * 用的也是 {@code abs(dx) <= radius}）。如果这里只往 +X/+Z 方向铺，
     * 门内左半边与上半边就永远没有实体——地形画得出来、实体却只出现在一侧。
     */
    private static AABB box(ServerLevel level, PortalViewStreamer.Subscription subscription) {
        int radius = Math.max(0, subscription.radiusChunks());
        double minX = (double) (subscription.centerChunkX() - radius) * 16.0;
        double minZ = (double) (subscription.centerChunkZ() - radius) * 16.0;
        double maxX = (double) (subscription.centerChunkX() + radius) * 16.0 + 16.0;
        double maxZ = (double) (subscription.centerChunkZ() + radius) * 16.0 + 16.0;
        return new AABB(minX, level.getMinBuildHeight(), minZ, maxX, level.getMaxBuildHeight(), maxZ);
    }

    /**
     * 该实体是否该出现在这位订阅者的门内。
     *
     * <p>跳过订阅者本人是必须的：同维度远距时，玩家自己就站在那片区块里（服务端视角），
     * 不跳过会在门内看到"另一个自己"——一个不会跟随操作、只会原地抽搐的镜像。
     */
    private static boolean visible(Entity entity, PortalViewStreamer.Subscription subscription) {
        if (entity.isRemoved() || entity.isSpectator() || entity.isInvisible()) {
            return false;
        }
        // 可选模组实体镜像过滤（无 Create 时恒 true）：返回 false 的实体不进 found，
        // 若此前已给该玩家 spawn 过，其 id 不在 seen 中 -> 自动落入既有 gone/remove 清理分支，不留幽灵实体。
        if (!CreateCompat.shouldStreamEntityMirror(entity)) {
            return false;
        }
        return !entity.getUUID().equals(subscription.playerId());
    }

    private static double horizontalDistanceSq(Entity entity, double centerX, double centerZ) {
        double dx = entity.getX() - centerX;
        double dz = entity.getZ() - centerZ;
        return dx * dx + dz * dz;
    }

    /**
     * 缓存的实体类型注册名（仅 spawn 分支懒调用，普通 update 不查注册表、不拼字符串）。
     *
     * @return 未注册时返回 {@code null}，调用方跳过该实体
     */
    private static String cachedTypeId(Entity entity) {
        net.minecraft.world.entity.EntityType<?> type = entity.getType();
        String cached = TYPE_ID_CACHE.get(type);
        if (cached == null) {
            ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            cached = id == null ? "" : id.toString();
            TYPE_ID_CACHE.put(type, cached);
        }
        return cached.isEmpty() ? null : cached;
    }

    /**
     * 客户端创建镜像时用的名字。
     *
     * <p>玩家优先取 {@link GameProfile} 的名字（客户端要拿它去拉皮肤），但<b>不能</b>因为
     * profile 为 null 就跳过发包：假人（Carpet 之类）是真正的 {@code ServerPlayer}，
     * 它们的 profile 可能为空、connection 也可能不是标准实现，跳过就等于"假人完全不显示"。
     * 退化成实体显示名即可，皮肤缺失是外观问题，不是功能问题。
     */
    private static String name(Entity entity) {
        if (entity instanceof ServerPlayer player) {
            GameProfile profile = player.getGameProfile();
            if (profile != null && profile.getName() != null) {
                return profile.getName();
            }
        }
        Component component = entity.getName();
        return component == null ? "" : component.getString();
    }

    /**
     * 共享标志位（metadata 索引 0）。
     *
     * <p>用公开 getter 逐位拼，而不是去读 {@code SynchedEntityData}：那些
     * {@code DataItem} 字段都是 protected 的，为此加一个 accessor 只为读一个字节不值当，
     * 而下面这些 getter 读的<b>就是同一份</b>同步数据，位定义与 {@code Entity} 内部完全一致。
     */
    private static byte flags(Entity entity) {
        int bits = 0;
        if (entity.isOnFire()) {
            bits |= FLAG_ON_FIRE;
        }
        if (entity.isShiftKeyDown()) {
            bits |= FLAG_SHIFT_KEY_DOWN;
        }
        if (entity.isSprinting()) {
            bits |= FLAG_SPRINTING;
        }
        if (entity.isSwimming()) {
            bits |= FLAG_SWIMMING;
        }
        // 隐形实体已被 {@link #visible} 挡掉，这一位目前恒为 0；
        // 保留是为了让标志字节与实体的真实 metadata 保持同构，日后放宽过滤时不会静默丢位。
        if (entity.isInvisible()) {
            bits |= FLAG_INVISIBLE;
        }
        if (entity.isCurrentlyGlowing()) {
            bits |= FLAG_GLOWING;
        }
        if (entity instanceof LivingEntity living && living.isFallFlying()) {
            bits |= FLAG_FALL_FLYING;
        }
        return (byte) bits;
    }

    /** 生物标志位（metadata 索引 8）：抬手 / 副手 / 旋转攻击。 */
    private static byte livingFlags(Entity entity) {
        if (!(entity instanceof LivingEntity living)) {
            return 0;
        }
        int bits = 0;
        if (living.isUsingItem()) {
            bits |= LIVING_USING_ITEM;
            if (living.getUsedItemHand() == InteractionHand.OFF_HAND) {
                bits |= LIVING_OFF_HAND;
            }
        }
        if (living.isAutoSpinAttack()) {
            bits |= LIVING_SPIN_ATTACK;
        }
        return (byte) bits;
    }

    /**
     * 六个槽的装备快照（顺序见 {@link #EQUIPMENT_ORDER}）。
     *
     * <p>用 {@code copy()} 复制非空栈：编码若经 Netty 管线异步执行，快照与实体后续换装互不撕裂；
     * spawn 本身受 {@link #SPAWNS_PER_TICK} 限频，六个槽开销可忽略。
     */
    private static List<ItemStack> equipment(Entity entity) {
        if (!(entity instanceof LivingEntity living)) {
            return List.of();
        }
        List<ItemStack> stacks = new ArrayList<>(EQUIPMENT_ORDER.length);
        for (EquipmentSlot slot : EQUIPMENT_ORDER) {
            ItemStack stack = living.getItemBySlot(slot);
            stacks.add(stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
        }
        return List.copyOf(stacks);
    }

    /**
     * 装备指纹，只用来判"要不要重发 spawn"。
     *
     * <p>不直接 {@code List.hashCode()}：{@link ItemStack} 没有覆写 {@code hashCode}，
     * 那样算出来的是对象身份，每 tick 都在变。{@link ItemStack#hashItemAndComponents}
     * 才是按「物品 + 数量 + 组件」算的稳定值（附魔、自定义名、耐久都算在内）。
     *
     * <p>非生物返回 0，与「六个槽全空」的哈希不会撞（后者从 1 起算，不可能为 0）。
     */
    private static int equipmentHash(Entity entity) {
        if (!(entity instanceof LivingEntity living)) {
            return 0;
        }
        int hash = 1;
        for (EquipmentSlot slot : EQUIPMENT_ORDER) {
            ItemStack stack = living.getItemBySlot(slot);
            hash = 31 * hash + (stack == null || stack.isEmpty() ? 0 : ItemStack.hashItemAndComponents(stack));
        }
        return hash;
    }

    private static float bodyRot(Entity entity) {
        return entity instanceof LivingEntity living ? living.yBodyRot : entity.getYRot();
    }

    private static double rotationDelta(float current, float previous) {
        float delta = (current - previous) % 360.0F;
        if (delta >= 180.0F) {
            delta -= 360.0F;
        } else if (delta < -180.0F) {
            delta += 360.0F;
        }
        return Math.abs(delta);
    }

    private static Snapshot snapshot(Entity entity, int pose, byte flags, byte livingFlags, float health,
                                     int equipmentHash, long tick, long lastSpawnTick) {
        return new Snapshot(entity.getUUID(), entity.getX(), entity.getY(), entity.getZ(),
                entity.getYRot(), entity.getXRot(), entity.getYHeadRot(), bodyRot(entity),
                pose, flags, livingFlags, health, equipmentHash, tick, lastSpawnTick);
    }

    /**
     * 一条 remove 包最多 {@link #REMOVE_BATCH} 个 id：同一维度一次清掉一整片，省得逐条发。
     *
     * <p>发之前先剔除「本玩家的另一条订阅仍在看」的 id，理由见类 Javadoc。
     *
     * @return 实际下发的 id 条数（被剔除的不计）
     */
    private static int sendRemoves(Region region, List<Integer> entityIds) {
        if (entityIds.isEmpty() || !AeroPortalsNetwork.accepts(region.player(), RemoteEntityRemovePayload.TYPE)) {
            return 0;
        }
        List<Integer> removable = new ArrayList<>(entityIds.size());
        for (Integer entityId : entityIds) {
            if (!trackedElsewhere(region, entityId)) {
                removable.add(entityId);
            }
        }
        for (int from = 0; from < removable.size(); from += REMOVE_BATCH) {
            List<Integer> batch = List.copyOf(
                    removable.subList(from, Math.min(from + REMOVE_BATCH, removable.size())));
            PacketDistributor.sendToPlayer(region.player(),
                    new RemoteEntityRemovePayload(region.dimension(),
                            batch.stream().mapToInt(Integer::intValue).toArray()));
        }
        return removable.size();
    }

    /**
     * 同一个客户端镜像是否还有别的订阅在维护。
     *
     * <p>判据是 (玩家, 维度, entityId) 三元组：客户端的远端实体缓存按维度分区、按服务器 id 索引，
     * 所以只有这三者都相同才是"同一个镜像"。
     */
    private static boolean trackedElsewhere(Region region, int entityId) {
        for (Region other : TRACKED.values()) {
            if (other == region) {
                continue;
            }
            if (!other.dimension().equals(region.dimension())) {
                continue;
            }
            if (!other.player().getUUID().equals(region.player().getUUID())) {
                continue;
            }
            if (other.entities().containsKey(entityId)) {
                return true;
            }
        }
        return false;
    }

    private static int removeAll(Region region) {
        return sendRemoves(region, new ArrayList<>(region.entities().keySet()));
    }

    /**
     * 清空整表并逐区 remove。
     *
     * <p><b>必须先清表再发包：</b>{@link #sendRemoves} 会剔除「别的订阅仍在看」的 id，
     * 而这里正是"全都不看了"的场合——若表还在，同一玩家两条重叠订阅共享的实体就会被跳过，
     * 客户端于是留下一批永远不动的幽灵实体。
     *
     * <p>逐区 try/catch：一个玩家发不出去（断线中的半死连接）不该让其余玩家留着幽灵实体。
     *
     * @return 实际下发的 id 条数
     */
    private static int dropAll() {
        List<Region> regions = new ArrayList<>(TRACKED.values());
        TRACKED.clear();
        int removed = 0;
        for (Region region : regions) {
            try {
                removed += removeAll(region);
            } catch (RuntimeException broken) {
                AeroPortals.LOGGER.debug("{} remote entity remove failed for {}: {}",
                        AeroPortals.MODID, region.dimension(), broken.toString());
            }
        }
        return removed;
    }

    /**
     * 超上限时淘汰离各自视区中心最远的若干条，并发 remove。
     *
     * <p>先整体收集再按距离倒序取前 {@code overflow} 条：逐条找最大值是 O(n²)，
     * 在"刚走进一个满员刷怪场"的那一 tick 是实打实的主线程尖峰。
     */
    private static int evictFarthest(int overflow) {
        if (overflow <= 0) {
            return 0;
        }
        List<Candidate> candidates = new ArrayList<>(tracked());
        for (Map.Entry<Key, Region> entry : TRACKED.entrySet()) {
            Region region = entry.getValue();
            double centerX = region.centerChunkX() * 16.0 + 8.0;
            double centerZ = region.centerChunkZ() * 16.0 + 8.0;
            for (var tracked : region.entities().int2ObjectEntrySet()) {
                Snapshot snapshot = tracked.getValue();
                double dx = snapshot.x() - centerX;
                double dz = snapshot.z() - centerZ;
                candidates.add(new Candidate(entry.getKey(), tracked.getIntKey(), dx * dx + dz * dz));
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::distanceSq).reversed());
        Map<Key, List<Integer>> perRegion = new LinkedHashMap<>();
        int evicted = 0;
        for (int i = 0; i < candidates.size() && evicted < overflow; i++) {
            Candidate candidate = candidates.get(i);
            perRegion.computeIfAbsent(candidate.key(), ignored -> new ArrayList<>()).add(candidate.entityId());
            evicted++;
        }
        for (Map.Entry<Key, List<Integer>> entry : perRegion.entrySet()) {
            Region region = TRACKED.get(entry.getKey());
            if (region == null) {
                continue;
            }
            sendRemoves(region, entry.getValue());
            for (Integer entityId : entry.getValue()) {
                region.entities().remove(entityId.intValue());
            }
        }
        return evicted;
    }

    private static void debug(int subscriptions, int scanned, int spawned, int updated, int removed) {
        if (!DEBUG) {
            return;
        }
        // INFO 而不是 DEBUG：这个开关本身就是"我要看"，再套一层日志级别只会让人打开开关却看不到东西。
        AeroPortals.LOGGER.info(
                "{} remote entities: subscriptions={} scanned={} spawned={} updated={} removed={} tracked={}",
                AeroPortals.MODID, subscriptions, scanned, spawned, updated, removed, tracked());
    }

    /** 诊断/测试：当前追踪的实体条目总数（跨所有「玩家 × 门」）。 */
    public static int tracked() {
        int total = 0;
        for (Region region : TRACKED.values()) {
            total += region.entities().size();
        }
        return total;
    }

    /** 服务端停止/测试复位时清空追踪表（与 {@link PortalViewStreamer#reset()} 一起调用）。 */
    static void forget(ServerPlayer player) {
        TRACKED.entrySet().removeIf(entry -> entry.getValue().player() == player);
    }

    public static void reset() {
        TRACKED.clear();
        TYPE_ID_CACHE.clear();
    }
}
