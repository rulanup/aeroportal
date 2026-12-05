package com.aeroportal.client;

import com.mojang.authlib.GameProfile;
import java.util.List;
import java.util.UUID;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把一条 {@code RemoteEntitySpawnPayload} 变成<b>能交给原版渲染器</b>的实体对象。
 *
 * <p>{@link RemoteEntityStore} 负责存状态，本类只负责"造实例 + 把状态按到实例上"。
 * 分开的理由很实际：造实例会碰注册表、构造器、异常，而状态刷新每 tick 都在跑；
 * 把这两件事混在一个方法里，读代码的人就分不清"哪一段可能失败、失败后要不要丢条目"。
 *
 * <h2>为什么 {@code level} 传的是<b>源维度</b>的 {@code ClientLevel}</h2>
 * <p>{@code Entity} 的构造器必须挂一个 {@code Level}（{@code entityData} 定义、属性、
 * {@code level()} 调用都要它），而我们手上只有 {@code Minecraft.getInstance().level}——
 * 目标维度的 {@code ClientLevel} 在客户端根本不存在（原版只保留玩家真正所在的那一个）。
 * 所以这里传源世界，只满足两件事：<b>构造</b>与<b>渲染器查询</b>（{@code EntityRenderDispatcher#getRenderer}
 * 只看 {@code EntityType}）。
 *
 * <p>由此带来的三条铁律，渲染侧必须遵守：
 * <ol>
 *   <li>实体的坐标是<b>远端世界坐标</b>，与这个 {@code level} 的坐标系无关——绝不能用
 *       {@code entity.level().getBlockState(entity.blockPosition())} 去取方块，那取到的是源维度
 *       同坐标的方块。</li>
 *   <li>光照必须由渲染侧用 {@link RemoteBlockView} 自算后作为 {@code packedLight} 传进
 *       {@code EntityRenderDispatcher#render}；渲染器内部若自行取光（发光眼睛之类）会读到源维度。</li>
 *   <li>这些实体<b>绝不能</b>进 {@code ClientLevel} 的实体表——理由见 {@link RemoteEntityStore} 的类注释。</li>
 * </ol>
 *
 * <h2>玩家为什么用 {@code RemotePlayer}，且<b>不造</b> {@code PlayerInfo}</h2>
 * <p>{@code RemotePlayer} / {@code AbstractClientPlayer} 的构造器吃的是 {@code GameProfile}
 * 而不是 {@code PlayerInfo}（{@code AbstractClientPlayer.java:30}、{@code RemotePlayer.java:18}），
 * 底层 {@code Player(Level, BlockPos, float, GameProfile)} 会 {@code setUUID(profile.getId())}
 * （{@code Player.java:202-210}），所以 profile 为 null 就是 NPE——必须自己用 {@code uuid + name} 造一个。
 *
 * <p>于是"会不会污染 Tab 列表"这个问题<b>根本不存在</b>：{@code PlayerInfo} 只是皮肤与游戏模式的来源，
 * 不塞进 {@code connection.getPlayerInfoMap()} 就不会出现在 Tab 里；而我们连 {@code PlayerInfo}
 * 都不造，压根没有可被污染的对象。这是本轮的一个设计收益，值得写死在这里：
 * 任何"顺手造个 PlayerInfo 好让皮肤正确"的改动都会把干净的旁路重新接回原版的玩家表。
 *
 * <h2>已知限制：皮肤会退化成默认皮</h2>
 * <p>{@code AbstractClientPlayer#getSkin()} 在 {@code playerInfo == null} 时走
 * {@code DefaultPlayerSkin.get(getUUID())}（{@code :66-69}）——18 张默认皮按 uuid 哈希取一张。
 * 门内看到的人因此<b>不是他的真皮</b>，但至少每个玩家稳定对应同一张默认皮，不会闪烁。
 *
 * <p>后续要真皮，代价是三步一起做，缺一不可：
 * ① spawn 包带上 {@code textures} 属性的 {@code value} 与 {@code signature}；
 * ② 客户端据此造一个 {@code PlayerInfo(profile, true)}（{@code secure} 必须为 true，
 * 否则 {@code SkinManager:114} 直接走默认皮）；
 * ③ 一个 mixin 让 {@code AbstractClientPlayer#getPlayerInfo()} 先查我们自建的表。
 * 第 ③ 步意味着要碰原版玩家渲染的取皮路径，属于"为了皮肤把旁路重新接回原版"，
 * 本轮明确不做。
 */
public final class RemoteEntityFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    /**
     * 装备槽的<b>线序</b>：与 spawn 包里 {@code List<ItemStack>} 的下标一一对应。
     *
     * <p>刻意手写而不是用 {@code EquipmentSlot.values()}：数组下标就是协议，枚举顺序一旦被
     * 上游调整（历史上 {@code BODY} 就是后来插进去的），线序会静默错位——头盔穿到脚上、
     * 主手武器跑到副手，而且不会报错。手写这张表让"协议"显式可见，改协议必须改这里。
     */
    private static final EquipmentSlot[] SLOT_ORDER = {
        EquipmentSlot.MAINHAND,
        EquipmentSlot.OFFHAND,
        EquipmentSlot.FEET,
        EquipmentSlot.LEGS,
        EquipmentSlot.CHEST,
        EquipmentSlot.HEAD,
        EquipmentSlot.BODY
    };

    /** {@code Pose#id()} 反查表：由枚举自己填，不依赖 {@code Pose.BY_ID} 的内部布局。 */
    private static final Pose[] POSES_BY_ID = buildPoseLookup();

    /** GameProfile 的名字不能为空，且原版只认 16 字符。 */
    private static final String FALLBACK_NAME = "remote";

    private RemoteEntityFactory() {
    }

    /**
     * 造一个用于渲染的实体实例；任何一步失败都返回 {@code null}，由上层整条跳过。
     *
     * <p>返回 null 而不是抛异常：这是网络路径，畸形包（未知 typeId、空 uuid）与
     * "世界正在卸载"都是常态，一次失败只该让门内少画一个实体，不该断连或崩帧。
     *
     * <p>注意<b>不</b>在这里设实体 id：{@code setId} 属于"与网络状态对齐"的一步，
     * 由 {@link RemoteEntityStore#onSpawn} 统一做，避免两处各设一次、以后改一处漏一处。
     *
     * @param typeId    实体类型 id 文本（{@code minecraft:player} 走玩家分支）
     * @param uuid      服务端 uuid；玩家分支用它造 {@code GameProfile}，为 null 直接失败
     * @param name      玩家名；空/超长在这里兜底
     * @param equipment 装备槽快照，可为 null/空
     */
    @Nullable
    public static Entity create(@Nullable String typeId, @Nullable UUID uuid, @Nullable String name,
                                @Nullable List<ItemStack> equipment) {
        if (uuid == null) {
            return null;
        }
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            // 世界卸载/切换的瞬间：没有可挂靠的 ClientLevel，构造 RemotePlayer 会在
            // getSharedSpawnPos() 上直接 NPE。等下一次 spawn 再来。
            return null;
        }
        EntityType<?> type = resolveType(typeId);
        if (type == null) {
            return null;
        }
        Entity entity;
        try {
            if (type == EntityType.PLAYER) {
                entity = new RemotePlayer(level, profile(uuid, name));
            } else {
                // 1.21.1 的可用重载是单参 create(Level)（javap 核对：另有
                // create(CompoundTag, Level) 静态方法与 ServerLevel 的刷怪重载，都不是我们要的）。
                entity = type.create(level);
            }
        } catch (RuntimeException broken) {
            // 单个实体造不出来只丢这一个：某些模组实体的构造器会依赖自己的维度/存档，
            // 让它冒到渲染或网络路径上会整帧崩，而远端实体本来是可选的。
            LOGGER.warn("skipping uncreatable remote entity type {}", typeId, broken);
            return null;
        }
        if (entity == null) {
            // EntityType.create 在工厂缺失时会返回 null（例如只有客户端注册的占位类型）。
            return null;
        }
        entity.setUUID(uuid);
        applyEquipment(entity, equipment);
        return entity;
    }

    /**
     * 把一条状态更新按到实体对象上：姿势、共享 flags、血量、装备。
     *
     * <h2>哪些位能设、哪些设不了（1.21.1 的真实边界）</h2>
     * <p>{@code Entity#setSharedFlag(int, boolean)} 与 {@code LivingEntity#setLivingEntityFlag(int, boolean)}
     * 都是 {@code protected}（{@code Entity.java} / {@code LivingEntity.java:3105}），包外无法调用。
     * 能用的只有原版自己暴露的那几个公开包装：{@code setSharedFlagOnFire}、{@code setShiftKeyDown}、
     * {@code setSprinting}、{@code setSwimming}、{@code setInvisible}、{@code setGlowingTag}。
     *
     * <p>因此有<b>两处已知限制</b>，都是"少一个动画"而不是"画错"：
     * <ul>
     *   <li>{@code FALL_FLYING}（bit 7）：没有公开 setter，鞘翅姿态只能靠 {@code Pose.FALL_FLYING} 近似，
     *       {@code PlayerRenderer} 选模型时读的仍是 {@code isFallFlying()}，所以门内滑翔的玩家会站直。</li>
     *   <li>{@code livingFlags}（使用中/副手/旋转攻击）：同样没有公开 setter，且
     *       {@code startUsingItem} 在客户端<b>故意不设位</b>（{@code LivingEntity.java:3123} 的
     *       {@code if (!this.level().isClientSide)}），所以门内看不到吃东西/举盾的手臂动作。
     *       手上物品本身照常渲染。</li>
     * </ul>
     * <p>要补齐这两处，需要一对 {@code @Accessor} mixin（或一个 {@code LivingEntityAccessor} 接口）暴露
     * {@code setSharedFlag}/{@code setLivingEntityFlag}；那是新增文件的事，本类只把边界写清楚。
     */
    public static void applyState(@Nullable Entity entity, int poseId, byte flags, byte livingFlags, float health) {
        if (entity == null) {
            return;
        }
        entity.setPose(poseOf(poseId));
        // setPose 只改字段，不重算包围盒：游泳/爬行姿态若不刷新，实体会保留站立尺寸的
        // bbox 与眼睛高度，表现为门内那个人的阴影偏大、剔除边界偏松。这里补一次即可（纯客户端计算，很便宜）。
        entity.refreshDimensions();
        entity.setSharedFlagOnFire(bit(flags, 0));
        entity.setShiftKeyDown(bit(flags, 1));
        entity.setSprinting(bit(flags, 3));
        entity.setSwimming(bit(flags, 4));
        entity.setInvisible(bit(flags, 5));
        entity.setGlowingTag(bit(flags, 6));
        // bit 7（FALL_FLYING）与 livingFlags 见方法注释：1.21.1 无公开 setter。
        if (entity instanceof LivingEntity living && health > 0.0F && Float.isFinite(health)) {
            // health <= 0 不写：LivingEntity#isDeadOrDying() 会据此让渲染器跳过绘制，
            // 一条"死亡但还没 remove"的包会变成门内凭空少一个人。
            living.setHealth(health);
        }
    }

    /**
     * 按线序把装备按到实体上。
     *
     * <p>只对 {@code LivingEntity} 生效（{@code ItemEntity} 之类没有槽位）。
     * 多出来的槽位一律忽略：协议里槽位数是常量，多出来的只可能是版本错配或畸形包。
     */
    public static void applyEquipment(@Nullable Entity entity, @Nullable List<ItemStack> equipment) {
        if (entity == null || equipment == null || equipment.isEmpty()) {
            return;
        }
        if (!(entity instanceof LivingEntity living)) {
            return;
        }
        int count = Math.min(equipment.size(), SLOT_ORDER.length);
        for (int i = 0; i < count; i++) {
            ItemStack stack = equipment.get(i);
            // 空槽也要写：复用实例时上一轮的武器必须被显式清掉，否则会出现"换了手持物但旧物品还在"。
            living.setItemSlot(SLOT_ORDER[i], stack == null ? ItemStack.EMPTY : stack);
        }
    }

    /**
     * 类型 id → {@code EntityType}。
     *
     * <p>刻意不走 {@code DefaultedRegistry#get}：{@code BuiltInRegistries.ENTITY_TYPE} 是
     * {@code DefaultedRegistry}，未知 id 会<b>静默返回默认值（猪）</b>，于是门内会出现一群
     * "所有未知实体都变成猪"的诡异画面。先 {@code containsKey} 再取，未知就是未知。
     */
    @Nullable
    private static EntityType<?> resolveType(@Nullable String typeId) {
        if (typeId == null || typeId.isEmpty()) {
            return null;
        }
        ResourceLocation id = ResourceLocation.tryParse(typeId);
        if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
            return null;
        }
        return BuiltInRegistries.ENTITY_TYPE.get(id);
    }

    /** 名字兜底：{@code GameProfile} 不允许空名，原版也只认 16 字符。 */
    private static GameProfile profile(UUID uuid, @Nullable String name) {
        String safe = name == null || name.isBlank() ? FALLBACK_NAME : name.trim();
        if (safe.length() > 16) {
            safe = safe.substring(0, 16);
        }
        return new GameProfile(uuid, safe);
    }

    private static boolean bit(byte flags, int index) {
        return (flags & (1 << index)) != 0;
    }

    /** 由 {@code Pose.values()} 自建 id→枚举表：不依赖 {@code Pose.BY_ID} 的内部布局与越界行为。 */
    private static Pose[] buildPoseLookup() {
        Pose[] byId = new Pose[0];
        for (Pose pose : Pose.values()) {
            if (pose.id() >= byId.length) {
                byId = java.util.Arrays.copyOf(byId, pose.id() + 1);
            }
            byId[pose.id()] = pose;
        }
        return byId;
    }

    /** 越界/空洞一律回落到 {@code STANDING}：畸形包只该让姿势退化成站立，不该抛异常。 */
    private static Pose poseOf(int poseId) {
        if (poseId < 0 || poseId >= POSES_BY_ID.length) {
            return Pose.STANDING;
        }
        Pose pose = POSES_BY_ID[poseId];
        return pose == null ? Pose.STANDING : pose;
    }
}
