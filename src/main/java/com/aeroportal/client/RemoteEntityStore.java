package com.aeroportal.client;

import com.aeroportal.net.RemoteEntityRemovePayload;
import com.aeroportal.net.RemoteEntitySpawnPayload;
import com.aeroportal.net.RemoteEntityUpdatePayload;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * 外来维度的实体镜像：<b>服务端流式下发、客户端本地造出来的「影子实体」</b>。
 *
 * <p>它<b>不是</b> {@code ClientLevel} 实体表的一部分，也从不写回原版实体存储：
 * 与 {@link RemoteChunkStorage} 对区块的做法完全对称——只服务于「透过门看远处」这条链路。
 *
 * <h2>为什么必须有这一层</h2>
 * <p>原版的实体同步是<b>追踪式</b>的：{@code ChunkMap} 只把实体发给「与该区块同一维度的观察者」，
 * 且入口处被 {@code isChunkTracked} 挡住（{@code ChunkMap:1306}、{@code :227-229}），而
 * {@code applyChunkTrackingView} 还有一道 {@code player.level() == this.level} 的守卫
 * （{@code ChunkMap:1047}）。于是跨维度时——以及同维度但相距超过视距时——服务端
 * <b>一个实体包都不会发</b>。门洞内那侧因此永远空着，只能靠自建一条旁路：
 * 服务端按门的邻近关系算出"这个玩家该看见谁"，用 {@code PacketDistributor#sendToPlayer} 直发，
 * 客户端把收到的状态存在这里，渲染时按门内的虚拟相机自己去画。
 *
 * <h2>为什么不能把这些实体塞进 {@code ClientLevel}</h2>
 * <p>看起来更省事——塞进去就能复用原版渲染循环——但四件事会同时坏掉：
 * <ol>
 *   <li><b>{@code ClientLevel} 是单维度的</b>：它的实体表按<b>当前维度</b>的坐标语义解释，
 *       塞进去等于向整个客户端断言"目标维度的实体就在我这个世界里"。</li>
 *   <li><b>会被 tick 打散</b>：进入 {@code level.entityStorage} 的实体每 tick 都会被
 *       {@code ClientLevel#tickEntities} 走一遍 {@code tick()}——重力、碰撞、{@code aiStep} 全都会跑。
 *       我们手里只有离散的位置快照，没有任何权威的物理量，跑一遍 tick 等于让实体自己漂走。</li>
 *   <li><b>会在主画面出现幽灵实体</b>：进了实体表就会被主 {@code LevelRenderer} 的实体段遍历到
 *       （{@code LevelRenderer:1002} 走 {@code this.level.entitiesForRendering()}）。远端实体本该
 *       <b>只出现在门洞内</b>，而主画面的相机、裁剪、光照全是源维度的，画出来就是一具
 *       悬浮在本世界里的残影。</li>
 *   <li><b>会和原版 id 空间混用</b>：{@code ClientLevel} 的 {@code EntityLookup} 用 {@code int} id 去重，
 *       远端镜像一旦进了这张表，就会与真实实体争用同一个 id 桶，并让 {@code getEntity(int)}、
 *       {@code CrossPortalPick} 之类的查询拿到不该出现的对象。</li>
 * </ol>
 * <p>代价是渲染侧要自己遍历（{@link #entities(String)}）并自己算光照——这正是
 * {@link RemoteBlockView} 存在的理由。收益是远端实体对原版<b>完全不可见</b>，删掉本类也不会在
 * 原版状态里留下任何残留。
 *
 * <h2>线程模型</h2>
 * <p>包在 netty 线程上解码写入，渲染线程按帧读取。外层维度表与内层 id 表都用
 * {@link ConcurrentHashMap}，{@link RemoteEntity} 的可变标量字段一律 {@code volatile}：
 * 位置/朝向是六个 {@code double}/{@code float}，不保证原子快照，但渲染最坏只是某一帧
 * 坐标新旧混用（肉眼不可辨），远比"渲染线程阻塞等锁"划算。
 *
 * <h2>插值模型</h2>
 * <p>与 {@code RemoteChunkStorage} 一样，这里只保存"最近一次网络状态"和"上一次网络状态"：
 * 位置与 yaw/pitch/head yaw 在每个非暂停 tick 一起步进，并把上一帧保存在 {@code *O} 字段，
 * 渲染侧用 {@link RemoteEntity#lerpX(float)} 之类按 {@code partialTick} 取值。
 * 渲染侧以 {@code partialTick} 插值相邻客户端 tick 的姿态，包的节流保持在服务端。
 * 暂停时客户端时钟与姿态均冻结，避免单人暂停造成过期清理或画面自行漂移。
 */
public final class RemoteEntityStore {

    /**
     * 超过这个 tick 数没收到任何更新就当作过期。
     *
     * <p>服务端的 remove 是"尽力而为"：玩家瞬移、维度切换、客户端短暂卡顿都可能让 remove 丢在
     * 半路，而一条漏发的 remove 会让门内永久挂着一具残影。100 tick（5 秒）远大于正常的
     * 更新间隔（实体只在移动/状态变化时才发包，静止实体可能几十 tick 才有一条），
     * 不会误杀；又短到玩家能察觉"残影自己消失了"。
     */
    private static final int EXPIRE_TICKS = 100;

    private static final Map<String, Map<Integer, RemoteEntity>> ENTITIES = new ConcurrentHashMap<>();

    /** 自己的 tick 计数：不借 {@code level.getGameTime()}，世界卸载瞬间它会是 0 或跨维度跳变。 */
    private static volatile long tickCounter;

    private RemoteEntityStore() {
    }

    /**
     * 维度字符串归一化。空串是 {@code RemoteBlockUpdatePayload} 约定的"维度未知"哨兵，
     * 与 null 一样丢弃：宁可少画一个实体，也不要把它塞进一个永远读不到的桶里。
     */
    private static String dimensionKey(String dimension) {
        if (dimension == null) {
            return null;
        }
        String trimmed = dimension.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 服务端 → 客户端：目标维度里出现了一个实体。
     *
     * <p>同 id 再次 spawn 时<b>复用旧的 {@link RemoteEntity} 实例</b>，只刷新字段：
     * 实体对象（尤其 {@code RemotePlayer}，构造要建属性表、背包、{@code entityData}）很贵，
     * 而服务端在区块重进视野时会重新发一次 spawn。每帧重建等于把 GC 压力挂在渲染路径上。
     */
    public static void onSpawn(RemoteEntitySpawnPayload p) {
        if (p == null) {
            return;
        }
        String dimension = dimensionKey(p.dimension());
        if (dimension == null || p.uuid() == null) {
            return;
        }
        Map<Integer, RemoteEntity> bucket = ENTITIES.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        RemoteEntity existing = bucket.get(p.entityId());
        if (existing != null) {
            existing.shiftTo(p.x(), p.y(), p.z(), p.yRot(), p.xRot(), p.yHeadRot(), p.yBodyRot(), tickCounter);
            existing.pose = p.pose();
            existing.flags = p.flags();
            existing.livingFlags = p.livingFlags();
            existing.health = p.health();
            existing.lastUpdateTick = tickCounter;
            RemoteEntityFactory.applyState(existing.entity, p.pose(), p.flags(), p.livingFlags(), p.health());
            RemoteEntityFactory.applyEquipment(existing.entity, p.equipment());
            existing.syncEntity();
            return;
        }
        Entity entity = RemoteEntityFactory.create(p.typeId(), p.uuid(), p.name(), p.equipment());
        if (entity == null) {
            // 造不出来（未知类型、源世界正在卸载、构造抛异常）就整条跳过，绝不半成品入表：
            // 半成品会在渲染侧变成"没有渲染器的实体"，把每一帧都变成一次异常。
            return;
        }
        // 必须显式设 id：客户端 new 出来的镜像会从 Entity 构造器领到一个全新的 id，
        // 与服务端 id 不一致时，remove/update 按 id 就再也找不回来，去重与调试也全失效。
        entity.setId(p.entityId());
        RemoteEntity remote = new RemoteEntity(dimension, p.entityId(), p.uuid(), entity);
        remote.pose = p.pose();
        remote.flags = p.flags();
        remote.livingFlags = p.livingFlags();
        remote.health = p.health();
        // 首次没有"上一次"，xo 直接取当前值：否则第一帧会从 (0,0,0) 插值到目标位置，
        // 表现为一具残影从世界原点划过屏幕。
        remote.initializeMotion(p.x(), p.y(), p.z(), p.yRot(), p.xRot(), p.yHeadRot(), p.yBodyRot(), tickCounter);
        remote.lastUpdateTick = tickCounter;
        RemoteEntityFactory.applyState(entity, p.pose(), p.flags(), p.livingFlags(), p.health());
        remote.syncEntity();
        bucket.put(p.entityId(), remote);
    }

    /**
     * 服务端 → 客户端：实体的位置/朝向/状态变了。
     *
     * <p>找不到就<b>整条丢弃</b>，不做"部分修复"（比如凭空补一个 spawn）：服务端发 update 的前提是
     * 它认为我们已经 spawn 过，此时缺条目只可能是我们自己刚清过维度桶或包乱序。
     * 补一个没有类型的实体既画不出来，又会在下次 spawn 时被当成"已存在"而跳过真正的构造，
     * 把一次可恢复的丢包变成永久残影。
     */
    public static void onUpdate(RemoteEntityUpdatePayload p) {
        if (p == null) {
            return;
        }
        String dimension = dimensionKey(p.dimension());
        if (dimension == null) {
            return;
        }
        Map<Integer, RemoteEntity> bucket = ENTITIES.get(dimension);
        RemoteEntity remote = bucket == null ? null : bucket.get(p.entityId());
        if (remote == null) {
            return;
        }
        // 收包只替换目标；*O/current 在后续每个客户端 tick 一起步进，避免网络回调突变角度。
        remote.shiftTo(p.x(), p.y(), p.z(), p.yRot(), p.xRot(), p.yHeadRot(), p.yBodyRot(), tickCounter);
        remote.pose = p.pose();
        remote.flags = p.flags();
        remote.livingFlags = p.livingFlags();
        remote.health = p.health();
        remote.lastUpdateTick = tickCounter;
        RemoteEntityFactory.applyState(remote.entity, p.pose(), p.flags(), p.livingFlags(), p.health());
        remote.syncEntity();
    }

    /** 服务端 → 客户端：实体离开视野/被移除/死亡。维度桶空了就一起删，避免留一堆空 Map。 */
    public static void onRemove(RemoteEntityRemovePayload p) {
        if (p == null) {
            return;
        }
        String dimension = dimensionKey(p.dimension());
        if (dimension == null) {
            return;
        }
        Map<Integer, RemoteEntity> bucket = ENTITIES.get(dimension);
        if (bucket == null) {
            return;
        }
        // RemovePayload 带的是一批 id（int[]），不是单个——服务端会把同一维度里
        // 同一 tick 内消失的实体合并成一条包，所以这里必须遍历。
        for (int id : p.entityIds()) {
            bucket.remove(id);
        }
        if (bucket.isEmpty()) {
            ENTITIES.remove(dimension, bucket);
        }
    }

    /**
     * 每客户端 tick：过期清理 + 把实体对象对齐到最近一次网络状态。
     *
     * <p>为什么清理放在 tick 而不是按帧：过期判定用的是 tick 数，按帧跑会让高帧率玩家
     * 更快地"看见残影消失"，行为随帧率变化；tick 是稳定的 20Hz。
     */
    public static void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        boolean paused = mc.isPaused();
        tickCounter = RemoteEntitySyncPolicy.advanceTick(tickCounter, paused);
        if (paused) {
            // PauseScreen freezes the integrated server (and its heartbeats); freeze local expiry and motion too.
            return;
        }
        long now = tickCounter;
        if (mc.level == null) {
            // 世界卸载/切换途中：实体对象挂在已经要废弃的 ClientLevel 上，挪坐标没有意义。
            // 数据本身留着，交给 disconnect 清理链（clearAll）统一收。
            return;
        }
        if (ENTITIES.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Map<Integer, RemoteEntity>> dimension : ENTITIES.entrySet()) {
            Map<Integer, RemoteEntity> bucket = dimension.getValue();
            for (RemoteEntity remote : bucket.values()) {
                if (RemoteEntitySyncPolicy.isStale(remote.lastUpdateTick, now, EXPIRE_TICKS)) {
                    bucket.remove(remote.entityId);
                    continue;
                }
                remote.step();
                remote.syncEntity();
            }
            if (bucket.isEmpty()) {
                ENTITIES.remove(dimension.getKey(), bucket);
            }
        }
    }

    /**
     * 按维度取当前所有镜像（只读快照，渲染用）。
     *
     * <p>返回拷贝而不是活视图：渲染循环会遍历它，而 netty 线程随时可能增删条目；
     * 活视图会在遍历中抛 {@code ConcurrentModificationException}，把一次网络写入变成一次渲染崩溃。
     * 每帧一次小数组拷贝（通常个位数到几十个实体）远比这个风险便宜。
     */
    public static Collection<RemoteEntity> entities(String dimension) {
        String key = dimensionKey(dimension);
        if (key == null) {
            return List.of();
        }
        Map<Integer, RemoteEntity> bucket = ENTITIES.get(key);
        if (bucket == null || bucket.isEmpty()) {
            return List.of();
        }
        return List.copyOf(bucket.values());
    }

    /** 清掉一个维度的全部镜像：门解链/离开门口/订阅撤销时由清理链调用。 */
    public static void clearDimension(String dimension) {
        String key = dimensionKey(dimension);
        if (key == null) {
            return;
        }
        ENTITIES.remove(key);
    }

    /** 断开连接/换世界时全清：镜像全部挂在旧的 {@code ClientLevel} 上，留着只会渲染到已销毁的世界。 */
    public static void clearAll() {
        ENTITIES.clear();
    }

    /** 当前镜像总数（全部维度合计），供冒烟 harness 与诊断使用。 */
    public static int size() {
        int total = 0;
        for (Map<Integer, RemoteEntity> bucket : ENTITIES.values()) {
            total += bucket.size();
        }
        return total;
    }

    /**
     * 单个远端实体的客户端镜像。
     *
     * <p>它同时是两件事：<b>渲染要用的实体对象</b>（{@link #entity}）和<b>网络状态</b>
     * （位置/朝向/姿势/血量）。两者分开是因为渲染器只认 {@code Entity}，
     * 而"上一次网络状态"这种东西 {@code Entity} 自己的 {@code xo} 字段语义是"上一 tick"，
     * 拿来存网络快照会被原版任何一次 {@code tick()} 覆盖掉。
     */
    public static final class RemoteEntity {

        /** 目标维度 id（{@code ResourceLocation} 文本形式，与其它远端缓存同一套 key）。 */
        public final String dimension;

        /** 服务端实体 id。镜像上被 {@code setId} 强制对齐，因此可直接用于 update/remove 查找。 */
        public final int entityId;

        public final UUID uuid;

        /** 用于渲染的实例（玩家是 {@code RemotePlayer}）。构造后不再替换，只改字段。 */
        public final Entity entity;

        // 上一次网络状态（插值起点）。volatile：netty 写、渲染线程读。
        public volatile double xo;
        public volatile double yo;
        public volatile double zo;
        // 最近一次网络状态（插值终点）。
        public volatile double x;
        public volatile double y;
        public volatile double z;

        public volatile float yRotO;
        public volatile float yRot;
        public volatile float xRotO;
        public volatile float xRot;
        public volatile float yHeadRotO;
        public volatile float yHeadRot;
        public volatile float yBodyRotO;
        public volatile float yBodyRot;

        private double targetX;
        private double targetY;
        private double targetZ;
        private float targetYRot;
        private float targetXRot;
        private float targetYHeadRot;
        private float targetYBodyRot;
        private long lastSnapshotTick;
        private int remainingSteps;

        /** {@code Pose#id()}：姿势没有直接的 setter 语义，按 id 存、由工厂翻译回枚举。 */
        public volatile int pose;
        /** 共享 flags 位掩码（0=着火 1=潜行 3=疾跑 4=游泳 5=隐身 6=发光 7=鞘翅）。 */
        public volatile byte flags;
        /** {@code LivingEntity} 的 flags 位掩码（1=使用中 2=副手 4=旋转攻击）。 */
        public volatile byte livingFlags;
        public volatile float health;

        public volatile long lastUpdateTick;

        RemoteEntity(String dimension, int entityId, UUID uuid, Entity entity) {
            this.dimension = dimension;
            this.entityId = entityId;
            this.uuid = uuid;
            this.entity = entity;
        }

        /** 设置网络目标值；当前值和 {@code *O} 由每客户端 tick 维护。 */
        void shiftTo(double nx, double ny, double nz, float nyRot, float nxRot, float nyHeadRot,
                     float nyBodyRot, long nowTick) {
            this.targetX = nx;
            this.targetY = ny;
            this.targetZ = nz;
            this.targetYRot = nyRot;
            this.targetXRot = nxRot;
            this.targetYHeadRot = nyHeadRot;
            this.targetYBodyRot = nyBodyRot;
            this.remainingSteps = RemoteEntitySyncPolicy.interpolationSteps(nowTick, lastSnapshotTick);
            this.lastSnapshotTick = nowTick;
        }

        void initializeMotion(double px, double py, double pz, float yaw, float pitch, float headYaw,
                              float bodyYaw, long nowTick) {
            this.xo = this.x = this.targetX = px;
            this.yo = this.y = this.targetY = py;
            this.zo = this.z = this.targetZ = pz;
            this.yRotO = this.yRot = this.targetYRot = yaw;
            this.xRotO = this.xRot = this.targetXRot = pitch;
            this.yHeadRotO = this.yHeadRot = this.targetYHeadRot = headYaw;
            this.yBodyRotO = this.yBodyRot = this.targetYBodyRot = bodyYaw;
            this.lastSnapshotTick = nowTick;
            this.remainingSteps = 0;
        }

        void step() {
            if (remainingSteps <= 0) {
                return;
            }
            int steps = remainingSteps;
            this.xo = this.x;
            this.yo = this.y;
            this.zo = this.z;
            this.yRotO = this.yRot;
            this.xRotO = this.xRot;
            this.yHeadRotO = this.yHeadRot;
            this.yBodyRotO = this.yBodyRot;
            this.x = RemoteEntitySyncPolicy.advanceValue(this.x, targetX, steps);
            this.y = RemoteEntitySyncPolicy.advanceValue(this.y, targetY, steps);
            this.z = RemoteEntitySyncPolicy.advanceValue(this.z, targetZ, steps);
            this.yRot = RemoteEntitySyncPolicy.advanceAngle(this.yRot, targetYRot, steps);
            this.xRot = RemoteEntitySyncPolicy.advanceLinearAngle(this.xRot, targetXRot, steps);
            this.yHeadRot = RemoteEntitySyncPolicy.advanceAngle(this.yHeadRot, targetYHeadRot, steps);
            this.yBodyRot = RemoteEntitySyncPolicy.advanceAngle(this.yBodyRot, targetYBodyRot, steps);
            this.remainingSteps--;
        }

        /**
         * 把实体对象对齐到最近一次网络状态。
         *
         * <p>对齐的是<b>当前</b>（插值终点）而不是 {@code partialTick=0} 处的起点：渲染侧会把
         * {@link #lerpX(float)} 算出的坐标作为绝对平移传给 {@code EntityRenderDispatcher#render}，
         * 实体自身位置只被渲染器用来做"相对自己"的偏移（名字牌、阴影、眼睛高度）。
         * 两者取同一个终点，误差是一帧内的插值量，肉眼不可见；取起点则会与传入坐标差出整整一个包间隔。
         *
         * <p>同时把 {@code entity.xo/…} 也写成我们的插值源：某些渲染器会直接调
         * {@code entity.getPosition(partialTick)}，那条路径必须与我们给出同一个答案。
         */
        void syncEntity() {
            entity.setPos(x, y, z);
            entity.setYRot(yRot);
            entity.setXRot(xRot);
            entity.setYHeadRot(yHeadRot);
            entity.xo = xo;
            entity.yo = yo;
            entity.zo = zo;
            entity.yRotO = yRotO;
            entity.xRotO = xRotO;
            if (entity instanceof LivingEntity living) {
                living.yHeadRotO = yHeadRotO;
                living.yBodyRot = yBodyRot;
                living.yBodyRotO = yBodyRotO;
            }
        }

        /** 渲染用：按 {@code partialTick} 插值后的坐标与朝向。 */
        public double lerpX(float pt) {
            return Mth.lerp((double) pt, xo, x);
        }

        public double lerpY(float pt) {
            return Mth.lerp((double) pt, yo, y);
        }

        public double lerpZ(float pt) {
            return Mth.lerp((double) pt, zo, z);
        }

        /** 偏航角必须走 {@code rotLerp}：直接从 359° 插到 1° 会绕一整圈。 */
        public float lerpYRot(float pt) {
            return Mth.rotLerp(pt, yRotO, yRot);
        }

        public float lerpXRot(float pt) {
            return Mth.lerp(pt, xRotO, xRot);
        }

        public float yHeadRot() {
            return yHeadRot;
        }

        public float lerpYHeadRot(float pt) {
            return RemoteEntitySyncPolicy.lerpAngle(yHeadRotO, yHeadRot, pt);
        }

        public float lerpYBodyRot(float pt) {
            return RemoteEntitySyncPolicy.lerpAngle(yBodyRotO, yBodyRot, pt);
        }
    }
}
