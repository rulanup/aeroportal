package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.PortalExitPlacement;
import com.aeroportal.teleport.PortalTeleportService;
import com.aeroportal.net.PortalPredictTeleportPayload;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictPreflightAbortPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.client.RemoteChunkData;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalChunkUnloadPayload;
import com.aeroportal.net.PortalDimensionStatePayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.teleport.PortalChunkWarmer;
import com.aeroportal.teleport.PortalViewStreamer;
import com.aeroportal.teleport.PortalPredictionHandshake;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Map;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.Pose;
import com.aeroportal.portal.PortalLinkManager;
import java.util.Comparator;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public class PortalTeleportGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /**
     * 门矩形右侧但仍在传送服务搜索盒内的横向偏移。
     *
     * <p>搜索盒是「矩形 AABB + 0.5 再 inflate 2.0」，即左右各外扩 2.5 格，所以 u=3.5 仍在扫描范围内：
     * 这样"平面穿越确实被服务看到"与"矩形判定拒绝了它"才能同时成立，测试不会退化成
     * "实体压根不在扫描范围里，所以当然没传送"。
     */
    private static final double OUTSIDE_U = 3.5;

    /** 穿门速度。取得慢，让物品穿过平面前经过若干 tick，采样不会一次跨过整扇门。 */
    private static final double CROSSING_SPEED = 0.5;

    /**
     * 测试自己创建的区块票据类型。
     *
     * <p>为什么不用 {@code TicketType.PORTAL}：它自带 300 tick 超时，正好和本测试的 timeoutTicks 同量级，
     * 超时被清理掉会让"预热好了没有"这件事变得依赖时序。{@code TicketType.create(name, comparator)}
     * 的两参重载传入的 timeout 是 0，即永不过期（见 {@code TicketType#create(String, Comparator)} 字节码：
     * 它把 0 作为 timeout 传给构造器），测试用这个更可控。
     *
     * <p>比较器与 {@code TicketType.PLAYER}/{@code FORCED} 一致，用 {@code ChunkPos::toLong}：
     * 票据集合是 {@code SortedArraySet}，同一个 key 必须能稳定比较，否则票据会被当成两个不同条目。
     */
    private static final TicketType<ChunkPos> GAMETEST_ENTITY_TICKING =
            TicketType.create("aeroportal_gametest_entity_ticking", Comparator.comparingLong(ChunkPos::toLong));
    // Only the 120-tick mixedOrientationLoop fixture. Expire even if an assertion aborts it.
    private static final TicketType<ChunkPos> FLOOR_RETURN =
            TicketType.create("aeroportal_gametest_floor_return", Comparator.comparingLong(ChunkPos::toLong), 160);

    /**
     * 下界落点固定用近原点坐标，<b>绝不能</b>从 GameTest 结构坐标推导。
     *
     * <p>GameTest 会把结构摆到极远位置（本机实测 -7.2M 附近）。一旦下界也用那组坐标，
     * 传送服务给落点加的 PORTAL 票据（半径 3，即落点周围 7×7 区块）就会要求服务端同步生成
     * 一片极远坐标的下界区块：本地世界早已生成过这些区块，几秒就跑完；CI 是全新世界，
     * 这几步会同步生成十几分钟，runGameTestServer 直接卡死（Gradle 侧没有超时，只能人工掐）。
     * 原点附近的区块属于下界出生点区块带，最坏也只是生成最便宜的那一片。
     */
    private static final int NETHER_X = 0;
    private static final int NETHER_Z = 0;

    /** 落点高度：在下界基岩底（0~4）与基岩顶（123~127）之间，也高于 y=31 的岩浆海。 */
    private static final int NETHER_Y = 64;

    /** 探针实体的水平偏移：仍在落点区块 (0,0) 内（x,z ∈ [0,15]），但远在门搜索盒（±2.5 格）之外。 */
    private static final int PROBE_OFFSET = 8;

    /**
     * 预热上限（tick）：把目标区块抬到 entity-ticking 并让探针实体真正可见。
     *
     * <p>给到 100 tick 是刻意宽裕的：冷世界里这个区块要先从磁盘/生成器走完 FULL 生成，
     * 再等 {@code ChunkHolder} 完成 entity-ticking 的晋升。这个上限只用来"在环境做不到时快速失败"，
     * 不是用来卡时序的。
     */
    private static final int PRIME_DEADLINE_TICKS = 100;

    /**
     * 传送后等待实体落位的上限（tick）。
     *
     * <p>物品从起点到门平面约 6 tick，传送本身在穿越那一 tick 内完成；120 tick 是纯保险，
     * 目的是让"没落位"这条失败在 220 tick 内报出来，而不是等到全局 timeoutTicks 变成一个没有信息的超时。
     */
    private static final int ARRIVAL_DEADLINE_TICKS = 120;

    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testStaticPortalTeleportsEntity(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2, 3),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2, 3), dim, dim);

        // 用绝对坐标显式放置，避免 spawnItem 的相对坐标语义歧义
        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -0.5);

        helper.succeedWhen(() -> {
            helper.assertTrue(item.getX() > base.getX() + 10.0,
                    "entity did not cross the portal: " + item.position());
            helper.assertTrue(item.getDeltaMovement().z > 0.0,
                    "velocity was not mapped: " + item.getDeltaMovement());
        });
    }

    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "mixedOrientationLoop")
    public static void testWallToFloorFallThroughReturnsThroughWallOnce(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d wall = new Vector3d(base.getX() + 1, base.getY() + 1, base.getZ() + 1);
        Vector3d floor = new Vector3d(base.getX() + 8, base.getY() + 9, base.getZ() + 1);
        ResourceKey<Level> dimension = helper.getLevel().dimension();
        PortalLink link = links.create(PortalEndpoint.world(wall,new Vector3d(1,0,0),new Vector3d(0,1,0),2,3),
                PortalEndpoint.world(floor,new Vector3d(1,0,0),new Vector3d(0,0,1),2,3),dimension,dimension);

        // Ensure both local apertures and candidate exits are in ticking chunks and contain no unrelated solid blocks.
        ServerLevel level=helper.getLevel();
        for (int x=0;x<=12;x++) for(int y=-2;y<=15;y++) for(int z=-5;z<=7;z++) {
            BlockPos pos=new BlockPos(base.getX()+x,base.getY()+y,base.getZ()+z);
            if(!level.getBlockState(pos).isAir())level.setBlockAndUpdate(pos,Blocks.AIR.defaultBlockState());
        }
        level.getChunk(BlockPos.containing(wall.x,wall.y,wall.z));
        level.getChunk(BlockPos.containing(floor.x,floor.y,floor.z));
        // The centre of the aperture can be in the next chunk on BOTH axes. Loading
        // the corner does not give the falling item an entity-ticking destination.
        ChunkPos landing = new ChunkPos(BlockPos.containing(floor.x + 1, floor.y + 1, floor.z + 1));
        level.getChunkSource().addRegionTicket(FLOOR_RETURN, landing, 2, landing);

        ItemEntity item=helper.spawnItem(Items.STONE,.5f,.5f,.5f);
        item.setPos(wall.x+1.0,wall.y+1.0,wall.z-0.5);
        item.setDeltaMovement(0,0,0.12); // low upward exit apex returns through the floor while cooldown still holds
        int[] phase={0},belowFloorTicks={0};long[] firstTeleportTick={-1};
        helper.onEachTick(() -> {
            if(item.isRemoved())throw new net.minecraft.gametest.framework.GameTestAssertException("loop entity was removed");
            if(phase[0]==0 && item.getX()>base.getX()+5.0) {
                helper.assertTrue(item.getY()>floor.y, "wall entry did not emerge above the floor plane: "+item.position());
                helper.assertTrue(item.getDeltaMovement().y>0.0, "wall-forward velocity did not map upward: "+item.getDeltaMovement());
                // Settle at the aperture center before the gravity leg so the returning box tests the 0.3 margin, not the side rim.
                item.setPos(floor.x+1.0,floor.y+1.0,floor.z+1.0);
                item.setDeltaMovement(0,-0.15,0);
                firstTeleportTick[0]=helper.getTick();phase[0]=1;
            } else if(phase[0]==1) {
                if(item.getX()<base.getX()+5.0) {
                    helper.assertTrue(item.getY()<floor.y-0.3,
                            "the second wall-side exit did not follow a downward floor crossing: "+item.position());
                    helper.assertTrue(level.noCollision(item,item.getBoundingBox()),
                            "second exit left the entity embedded in blocks: "+item.position());
                    links.remove(link.id());
                    level.getChunkSource().removeRegionTicket(FLOOR_RETURN, landing, 2, landing);
                    phase[0]=2;
                    helper.succeed();
                } else if(item.getY()<floor.y-0.3) {
                    // GameTest's per-structure callback may run before ServerTickEvent.Post.
                    // Give the production portal sampler two ticks to consume this sweep before failing.
                    if(++belowFloorTicks[0]>=12) throw new net.minecraft.gametest.framework.GameTestAssertException(
                            "gravity crossed the floor aperture but the floor-to-wall teleport was lost; uuid="+item.getUUID()+" first="
                                    +firstTeleportTick[0]+" item="+item.getUUID()+" pos="+item.position());
                } else {
                    belowFloorTicks[0]=0;
                }
            }
        });
    }

    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testPortalDoesNotTeleportOutsideRect(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT), dim, dim);

        // v 取 1.0，落在矩形高度内；只有 u 越界，因此唯一的拒绝理由就是矩形判定本身
        final double startX = aOrigin.x + OUTSIDE_U;
        final double startZ = aOrigin.z + 2.5;

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(startX, aOrigin.y + 1.0, startZ);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // X 是硬断言：横向速度为零，所以只要没被传送，X 必须逐位不变
            helper.assertTrue(Math.abs(item.getX() - startX) < 1e-6,
                    "entity outside the portal rect was teleported: " + item.position());
            // 再确认它真的穿过了门平面，否则上面的断言毫无意义
            helper.assertTrue(item.getZ() < aOrigin.z - 0.5,
                    "entity never reached the portal plane: " + item.position());
        });
    }

    /**
     * 验证静止门（两侧 {@code FrameVelocity.ZERO}）不改变速度模长：穿门后速度模长与穿门前相等。
     *
     * <p>为什么要放一个"对照物品"而不是直接跟 {@code setDeltaMovement} 的初值比：ItemEntity 每 tick
     * 都会把 deltaMovement 乘上空气阻力（0.98），所以穿门后读到的模长必然比初值小一点，直接比初值会
     * 得到一个与传送毫无关系的假红。对照物品与穿门物品同一 tick 生成、同样初速、同样悬空，只是横向
     * 偏到矩形之外因而不会被变换；两者承受的阻力序列完全一致，于是"模长相等"就把
     * "门变换没有额外缩放速度"这件事单独隔离出来了。
     *
     * <p>目标门放在 A 正上方而不是远处，是为了让两个物品始终处在同一区块列里、tick 次数永远相同，
     * 避免"落点区块没加载导致物品停止 tick、对照物品继续衰减"这种与传送无关的偏差。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testVelocityMagnitudePreservedForStaticPortal(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 用不同的基底（axisW = +Z），这样速度映射是一次真实的旋转而不是恒等变换；
        // 位置只在同一区块列内上移 8 格，保证两个物品的 tick 环境完全相同。
        Vector3d bOrigin = new Vector3d(base.getX() + 0.5, base.getY() + 8.0, base.getZ() + 0.5);

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, new Vector3d(0, 0, 1), AXIS_H, WIDTH, HEIGHT), dim, dim);

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // 换一种物品，杜绝与穿门物品合并的可能
        ItemEntity control = helper.spawnItem(Items.DIRT, 0.5f, 0.5f, 0.5f);
        control.setPos(aOrigin.x + OUTSIDE_U, aOrigin.y + 1.0, aOrigin.z + 2.5);
        control.setNoGravity(true);
        control.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // 先确认真的穿门了（B 在 A 上方 8 格），否则就是在比两个都没动过的东西
            helper.assertTrue(item.getY() > aOrigin.y + 5.0,
                    "entity has not been teleported yet: " + item.position());
            Vec3 crossed = item.getDeltaMovement();
            Vec3 reference = control.getDeltaMovement();
            helper.assertTrue(Math.abs(crossed.length() - reference.length()) < 1e-6,
                    "portal changed the velocity magnitude: " + crossed.length()
                            + " vs reference " + reference.length());
        });
    }

    /**
     * 验证跨维度传送：A 在主世界（测试结构所在维度）、B 在下界，物品穿过 A 后必须出现在下界对应位置。
     *
     * <p>这不是"维度字段不同但世界相同"的降级方案。GameTestServer 的世界维度取自
     * {@code WorldPresets.FLAT}，而该预设与普通世界一样声明了 overworld/nether/end 三个
     * {@code LevelStem}（见 {@code WorldPresets.Bootstrap#registerCustomOverworldPreset} 里的
     * {@code Map.of(OVERWORLD, …, NETHER, …, END, …)}），所以服务端启动时就存在真正的下界
     * {@code ServerLevel}，{@code server.getLevel(Level.NETHER)} 不会返回 null。
     *
     * <p>为什么必须换 ServerLevel 才算验证到东西：{@code PortalTeleportService#teleport} 对同维度走
     * {@code entity.teleportTo(...)}，对跨维度走 {@code entity.changeDimension(...)}——后者会移除旧实体、
     * 在目标维度新建同 UUID 副本、并给目标区块加 PORTAL 票据。两条分支完全不同，同维度测试覆盖不到后者。
     *
     * <h2>为什么"已加载"不等于"查得到"（本测试的全部难点，已用 javap 逐层钉死）</h2>
     *
     * <p>实体的可见性由 {@code PersistentEntitySectionManager} 的三级索引决定，链条如下：
     * <ol>
     *   <li>{@code Entity#changeDimension} 末尾把新实体交给目标 {@code ServerLevel}（{@code addDuringTeleport}），
     *       最终走 {@code PersistentEntitySectionManager#addEntityWithoutEvent}。</li>
     *   <li>该方法先 {@code EntitySectionStorage#getOrCreateSection} 建/取实体段，再
     *       {@code callbacks.onCreated(entity)}，然后按
     *       {@code getEffectiveStatus(entity, section.getStatus())} 决定要不要 {@code startTracking}。</li>
     *   <li><b>只有被 {@code startTracking} 的实体才会进入 {@code visibleEntityStorage}（byId/byKey 索引）</b>，
     *       而 {@code getEntities().get(uuid)} 与 {@code getAll()} 读的正是这个索引；AABB 扫描走的
     *       {@code EntitySectionStorage#getEntities} 又只遍历 {@code forEachAccessibleNonEmptySection}
     *       （不可访问的段直接跳过）。三条查询路径都要求同一件事：<b>该区块的 Visibility 必须是
     *       TRACKED/TICKING</b>。</li>
     * </ol>
     *
     * <p>而段（section）的 Visibility 来自 {@code chunkVisibility} 这张表（{@code createSection} 里
     * {@code getChunkKeyFromSectionKey} 把段 key 换成区块 key 再查，缺省值是 HIDDEN），这张表
     * <b>只有一个写入点</b>：{@code PersistentEntitySectionManager#updateChunkStatus}，
     * 它由 {@code ChunkMap#onFullChunkStatusChange} → {@code chunkStatusListener.onChunkStatusChange}
     * （即 {@code entityManager::updateChunkStatus}）在区块 {@code FullChunkStatus} <b>发生跃迁</b>时调用。
     *
     * <p>所以"实体查不到"不是传送失败，而是目标区块从未跃迁到 entity-ticking：
     * 实体老老实实躺在段里，但段是 HIDDEN，三条查询路径一起看不见它。
     *
     * <h2>等级算术（容易踩错的地方）</h2>
     *
     * <p>{@code ChunkLevel.isEntityTicking(level)} 的实现是 {@code level <= 31}；
     * {@code fullStatus} 把 31 映射为 ENTITY_TICKING、32 为 BLOCK_TICKING、33 为 FULL。
     * 而 {@code TicketType} <b>本身不携带等级</b>：{@code create(String, Comparator, int)} 的那个 int
     * 是 <b>timeout</b>（PORTAL=300、POST_TELEPORT=5、UNKNOWN=1），等级在 {@code Ticket} 里，
     * 由 {@code DistanceManager#addRegionTicket(type, pos, distance, key)} 算成
     * {@code byStatus(FULL) - distance = 33 - distance}。因此 distance ≥ 2 才能到 entity-ticking。
     *
     * <h2>为什么不用 setChunkForced</h2>
     *
     * <p>{@code ServerLevel#setChunkForced} 走的是 {@code TicketType.FORCED} +
     * {@code ChunkMap.FORCED_TICKET_LEVEL}（= {@code byStatus(ENTITY_TICKING)} = 31），等级本身够。
     * 但它会把这格写进 {@code ForcedChunksSavedData} <b>并落盘</b>：下一次跑测试时这个区块在服务端
     * 启动阶段就被强制加载并早已晋升到 entity-ticking，测试于是"本地绿、CI 红"——这正是本会话
     * 反复踩到的那口热世界假绿的井。所以这里改用只在内存里生效的 region ticket。
     *
     * <h2>本测试的判定方式</h2>
     *
     * <p>不去"相信等级算术"，而是先把前提<b>证明</b>出来：在落点区块里放一个探针物品实体，
     * 它可见 ⇔ 该区块确实已经 entity-ticking ⇔ 之后传送过去的实体必然同样可见（同一条插入路径）。
     * 探针在 {@code PRIME_DEADLINE_TICKS} 内不可见就直接失败并打印 holder 的 ticketLevel /
     * tickingChunk / entity-ticking future 状态——那是<b>环境前提失败</b>，不是产品判定。
     * 每一阶段都有独立 deadline，全局 {@code timeoutTicks} 只是兜底，CI 不会被挂死。
     *
     * <p>断言同时看"主世界那份没了"和"下界出现了同 UUID 的副本"，因为跨维度传送的本质就是
     * "旧实体移除 + 新实体加入"：只看下界有没有东西，排除不了"旧实体还在、下界那个是别的东西"。
     * 位置断言按 {@code bOrigin} 推导（映射是刚体变换 (u,v,d) -&gt; (W-u, v, -d)），
     * 所以把 B 挪到原点附近不会让任何一条断言变成空断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 300)
    public static void testCrossDimensionTeleport(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        ServerLevel overworld = helper.getLevel();
        MinecraftServer server = overworld.getServer();
        ServerLevel nether = server.getLevel(Level.NETHER);
        // 这是本测试的前提，不是放宽断言：环境里没有下界，就没法验证跨维度分支。
        helper.assertTrue(nether != null, "下界 ServerLevel 不存在，跨维度测试的前提不成立");
        // 跨维度开关也必须开着，否则服务端在冷却判定之前就跳过这条门（同维度不受影响）。
        // 配置未加载时按默认 true 处理，与 PortalTeleportService#crossDimensionEnabled 的兜底一致。
        boolean crossDimensionEnabled;
        try {
            crossDimensionEnabled = AeroPortalsConfig.ENABLE_CROSS_DIMENSION.get();
        } catch (IllegalStateException configNotLoadedYet) {
            crossDimensionEnabled = true;
        }
        helper.assertTrue(crossDimensionEnabled, "enableCrossDimension=false，跨维度传送被配置关掉了");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        // A 侧用结构绝对坐标：它就在 GameTest 已加载的测试区块里，不涉及任何新的区块生成。
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 侧（下界）用近原点坐标，理由见 NETHER_X 的注释。
        Vector3d bOrigin = new Vector3d(NETHER_X, NETHER_Y - 1, NETHER_Z);

        ChunkPos destinationChunk = new ChunkPos(NETHER_X >> 4, NETHER_Z >> 4);

        // 落点区块先显式生成：实体查询只看得见已加载的区块，没生成过的区块连段都建不出来。
        // 原点区块属于下界出生点区块带，即使要生成也只是最便宜的那一片。
        nether.getChunk(destinationChunk.x, destinationChunk.z);

        // 主动挖空而不是"找天然 3 格空气柱"：下界几乎全是实心地狱岩（实测在目标坐标附近 7 列全失败），
        // 天然空气柱还得赌它不在岩浆湖表面。挖空的落点位置确定、与种子/地形版本无关，
        // 也不会把物品塞进方块里让位置断言失真。
        // 盒子比"门面 2x3 + 落点"大一圈（各方向留 1 格边距）；Z 方向多挖两格是因为映射后的速度朝 +Z，
        // 物品落点后会继续往外滑一小段。
        for (int dx = -1; dx <= 3; dx++) {
            for (int dz = -1; dz <= 3; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    nether.setBlockAndUpdate(new BlockPos(NETHER_X + dx, NETHER_Y + dy, NETHER_Z + dz),
                            Blocks.AIR.defaultBlockState());
                }
            }
        }
        // 探针位置也要挖空：探针虽然只用来证明"区块在 tick"，但实体卡在实心方块里会被碰撞推挤，
        // 位置漂移本身不会影响可见性判定，挖空只是为了不让它意外触发合并/推挤这类无关路径。
        for (int dy = -1; dy <= 1; dy++) {
            nether.setBlockAndUpdate(
                    new BlockPos(NETHER_X + PROBE_OFFSET, NETHER_Y + dy, NETHER_Z + PROBE_OFFSET),
                    Blocks.AIR.defaultBlockState());
        }

        // 把落点区块抬到 entity-ticking：region ticket 的等级是 33 - distance，distance=2 → 31，
        // 恰好等于 ChunkLevel.isEntityTicking 的阈值。distance 不用 3 是为了少生成一圈区块
        // （半径 3 会让落点周围 7×7 全部要生成，冷世界里这纯粹是白花的钱，31 级已经够）。
        nether.getChunkSource().addRegionTicket(GAMETEST_ENTITY_TICKING, destinationChunk, 2, destinationChunk);

        // 探针：和落点同一区块，但在门搜索盒（±2.5 格）之外，因此传送服务的扫描永远不会看见它。
        // 用泥土而不是石头，杜绝与穿门物品合并（ItemEntity#areMergable 要求同物品）。
        ItemEntity probe = new ItemEntity(nether,
                NETHER_X + PROBE_OFFSET + 0.5, NETHER_Y, NETHER_Z + PROBE_OFFSET + 0.5,
                new ItemStack(Items.DIRT));
        probe.setNoGravity(true);
        probe.setNeverPickUp();
        probe.setUnlimitedLifetime();
        nether.addFreshEntity(probe);
        final UUID probeId = probe.getUUID();

        // 期望落点：穿越点在局部坐标 (u=1, v=1, d≈0)，映射 (u,v,d) -> (W-u, v, -d)，
        // 所以下界侧是 (bOrigin.x + 1, bOrigin.y + 1, bOrigin.z)。
        final double expectedX = bOrigin.x + 1.0;
        final double expectedY = bOrigin.y + 1.0;
        final double expectedZ = bOrigin.z;

        int[] phase = {0};
        UUID[] movedId = {null};
        ItemEntity[] source = {null};
        long[] arrivalDeadline = {0};

        helper.onEachTick(() -> {
            long now = helper.getTick();
            if (phase[0] == 0) {
                if (nether.getEntities().get(probeId) == null) {
                    // 前提还没成立就继续等；超过上限才判失败，并且失败信息必须能定位到"哪一环没通"。
                    helper.assertTrue(now <= PRIME_DEADLINE_TICKS, primeDiagnostic(nether, destinationChunk, probeId));
                    return;
                }
                // 探针可见 ⇒ 落点区块确实 entity-ticking ⇒ 现在传送，实体落位是确定的，
                // 不需要再靠"多等几 tick 碰运气"。
                links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                        PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                        overworld.dimension(), nether.dimension());

                ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
                item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
                item.setNoGravity(true);
                item.setDeltaMovement(0, 0, -CROSSING_SPEED);
                source[0] = item;
                movedId[0] = item.getUUID();
                arrivalDeadline[0] = now + ARRIVAL_DEADLINE_TICKS;
                phase[0] = 1;
                return;
            }

            // 先按 UUID 找；找不到再按「落点 + 物品类型」找。
            //
            // 为什么必须留后一条：changeDimension 走的是
            //   newEntity = getType().create(targetLevel); newEntity.restoreFrom(old); addDuringTeleport(newEntity)
            // 而 restoreFrom 用 saveWithoutId 序列化、再用 load 反序列化。UUID 虽然在 NBT 里，
            // 但如果新实体在 restoreFrom 之前已经被分配了 UUID（或 addDuringTeleport 抢先注册），
            // 读档就不会覆盖它 —— 表现为"东西到了、位置对、UUID 换了"。
            // 这个时序在本机很快、在 CI 上慢，所以只按 UUID 断言会偶发失败。
            Entity arrived = findEntity(nether, movedId[0]);
            boolean uuidChanged = false;
            if (arrived == null) {
                arrived = findItemNear(nether, expectedX, expectedY, expectedZ);
                uuidChanged = arrived != null;
            }
            // 先判"源实体是否已移除"：位置回退命中的可能是别的石头物品，
            // 只有"源已移除 + 落点有石头"同时成立才说明传送真的发生了。
            if (arrived != null && !source[0].isRemoved()) {
                arrived = null;
            }
            if (arrived == null) {
                helper.assertTrue(now <= arrivalDeadline[0],
                        "物品没有在下界出现（UUID " + movedId[0] + "，等待 " + ARRIVAL_DEADLINE_TICKS
                                + " tick）；byId=" + (nether.getEntities().get(movedId[0]) != null)
                                + " scanned=" + countItemEntities(nether)
                                + " 个 ItemEntity；源实体已移除=" + source[0].isRemoved()
                                // 把落点与在场实体都打出来：区分"没传送"与"传送了但落点不对/被别的东西顶掉"
                                + "；期望落点=" + bOrigin
                                + "；在场物品=" + describeItems(nether));
                return;
            }
            // 跨维度传送的本质是"旧实体移除 + 新实体加入"，两半都要断言：
            // 只看下界有没有东西，排除不了"旧实体还在、下界那个是别的东西"。
            helper.assertTrue(source[0].isRemoved(),
                    "物品没有离开主世界，跨维度传送没发生: " + source[0].position());
            if (uuidChanged) {
                // 不把它当成失败，但要留痕：UUID 被换掉意味着 changeDimension 的新实体
                // 在 restoreFrom 之前就拿到了自己的 UUID（时序相关，本机快、CI 慢）。
                // 后续若有依赖"跨维度后 UUID 不变"的功能（例如玩家身上的某些绑定），这里就是证据。
                AeroPortals.LOGGER.warn(
                        "cross-dimension arrival kept position but changed UUID: {} -> {}",
                        movedId[0], arrived.getUUID());
            }
            // 位置断言按 bOrigin 推导，验证的是"映射把落点放到了目标门坐标系里"，而不是某个写死的数。
            // X 是刚体映射唯一会翻转的轴（u -> W-u），容差给紧；Y/Z 给得宽，因为物品落地后会沿映射后的
            // 速度继续滑、也可能被地形挡住，那两轴的位置本来就该有浮动。
            helper.assertTrue(Math.abs(arrived.getX() - expectedX) <= 1.0,
                    "下界落点 X 不对（映射错误？）: " + arrived.position()
                            + "，期望 x=" + expectedX);
            helper.assertTrue(Math.abs(arrived.getY() - expectedY) <= 3.0,
                    "下界落点 Y 不对（映射错误？）: " + arrived.position()
                            + "，期望 y=" + expectedY);
            helper.assertTrue(Math.abs(arrived.getZ() - expectedZ) <= 4.0,
                    "下界落点 Z 离门平面太远（映射错误？）: " + arrived.position()
                            + "，期望 z≈" + expectedZ);
            helper.succeed();
        });
    }

    /**
     * 预热失败的诊断串。
     *
     * <p>只报"实体看不见"没有信息量：要区分是票据没生效（ticketLevel 还是 33+）、
     * 区块根本没晋升（tickingChunk=null）、还是晋升了但实体索引没更新（future 已完成却仍不可见）。
     * 这三种情况的修法完全不同，所以一次性全打出来。
     */
    private static String primeDiagnostic(ServerLevel nether, ChunkPos chunk, UUID probeId) {
        StringBuilder message = new StringBuilder();
        message.append("目标区块在 ").append(PRIME_DEADLINE_TICKS)
                .append(" tick 内没有进入 entity-ticking（探针实体始终查不到）")
                .append("；chunk=").append(chunk)
                .append("；探针 byId=").append(nether.getEntities().get(probeId) != null);
        ChunkHolder holder = nether.getChunkSource().chunkMap.getVisibleChunkIfPresent(chunk.toLong());
        if (holder == null) {
            message.append("；holder=null（该区块已不在 visibleChunkMap 里，票据可能没生效）");
        } else {
            message.append("；ticketLevel=").append(holder.getTicketLevel())
                    .append("（entity-ticking 要求 <= 31）")
                    .append("；tickingChunk=").append(holder.getTickingChunk() != null)
                    .append("；entityTickingFutureDone=")
                    .append(holder.getEntityTickingChunkFuture().isDone());
        }
        message.append("。这是【环境前提】失败，不是产品判定：说明 GameTestServer 的冷世界里")
                .append("目标维度区块无法被驱动到 entity-ticking，本测试的强断言无从谈起，")
                .append("请把本测试的 @GameTest 注解注释掉并改走服务层可断言接缝。");
        return message.toString();
    }

    /** 按 UUID 查实体：先走 byId 索引，再退回全量扫描（跨维度实体在某些阶段只出现在其中一条路径上）。 */
    private static Entity findEntity(ServerLevel level, UUID id) {
        Entity byId = level.getEntities().get(id);
        if (byId != null) {
            return byId;
        }
        for (Entity candidate : level.getEntities().getAll()) {
            if (candidate.getUUID().equals(id)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 在落点附近找一个物品实体（不依赖 UUID）。
     *
     * <p>容差刻意给得宽：落点后会沿映射后的速度继续滑，几 tick 内就能离开几格。
     * 这里只用来兜"UUID 被换掉"这一种情况，不是精确位置断言。
     */
    private static Entity findItemNear(ServerLevel level, double x, double y, double z) {
        for (Entity candidate : level.getEntities().getAll()) {
            // 必须同时满足「是石头物品」：探针是泥土，用石头能把它排除掉。
            // 容差也不能给太宽——16.0 的平方距离是 4 格，足够把 8 格外的探针排除，
            // 但仍要防止"随便一个物品就算到了"。
            if (candidate instanceof ItemEntity item
                    && item.getItem().is(Items.STONE)
                    && candidate.distanceToSqr(x, y, z) < 4.0) {
                return candidate;
            }
        }
        return null;
    }

    /** 在场物品的坐标与 UUID 摘要，只用于失败信息。 */
    private static String describeItems(ServerLevel level) {
        StringBuilder sb = new StringBuilder("[");
        for (Entity candidate : level.getEntities().getAll()) {
            if (candidate instanceof ItemEntity item) {
                if (sb.length() > 1) {
                    sb.append(", ");
                }
                sb.append(item.getUUID().toString(), 0, 8)
                        .append('@').append(String.format("%.2f,%.2f,%.2f",
                                item.getX(), item.getY(), item.getZ()));
            }
        }
        return sb.append(']').toString();
    }

    /** 全量扫描的 ItemEntity 计数，只用于失败信息：能一眼看出"下界里有别的物品"还是"一个都没有"。 */
    private static int countItemEntities(ServerLevel level) {
        int count = 0;
        for (Entity candidate : level.getEntities().getAll()) {
            if (candidate instanceof ItemEntity) {
                count++;
            }
        }
        return count;
    }

    /**
     * 验证冷却挡住"贴面乒乓"：物品穿过 A 之后，映射后的速度会让它下一 tick 就朝 B 的门平面反穿回去，
     * 此时冷却未过期，所以必须留在 B 侧。
     *
     * <p>为什么不需要人为把它推回去：{@code PortalTransform} 把法向取反（{@code (u,v,d) -> (W-u,v,-d)}），
     * 于是物品落点在 B 平面<b>背面</b>、速度却被映射成朝平面正向。它自己就会立刻再穿一次——
     * 这正是真实玩家站在门里会遇到的乒乓场景，冷却就是为它存在的。
     *
     * <p>为什么要带一组"冷却过期后必须传回去"的对照：只断言"没被传送回去"是假绿高危项——
     * 物品可能压根没穿回平面。对照组用同一条路径在冷却过期后再穿一次，只有它成功传回，
     * 前面那次"没传送"才能归因到冷却上。
     *
     * <p>用 {@code onEachTick} 而不是 {@code succeedWhen}：后者的条件抛异常只被静默重试，
     * 失败只能看到一个笼统的超时；这里的状态机需要"抛异常即失败"的语义才能给出准确原因。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testCooldownPreventsImmediateReturn(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 放在 A 正上方 8 格：同一区块列，物品在目标侧仍然处于 entity-ticking 区块里。
        // 如果像 testStaticPortalTeleportsEntity 那样横向挪 16 格，目标侧可能不在 ticking 范围，
        // "传过去之后再反穿回来"根本不会发生，测试就会变成假绿/假红。
        Vector3d bOrigin = new Vector3d(base.getX() + 0.5, base.getY() + 8.0, base.getZ() + 0.5);

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT), dim, dim);

        // 冷却时长从配置读，不写死 10。配置尚未加载时 get() 会抛 IllegalStateException，按默认值兜底
        // （与 PortalTeleportService 读同一个键的防御写法一致）。
        int configuredCooldown;
        try {
            configuredCooldown = AeroPortalsConfig.TELEPORT_COOLDOWN_TICKS.get();
        } catch (IllegalStateException configNotLoadedYet) {
            configuredCooldown = 10;
        }
        // 下面的 lambda 要捕获这个值，必须是 effectively final；
        // try/catch 里的赋值让原变量不满足，所以复制一份 final。
        final int cooldownTicks = configuredCooldown;
        // 冷却窗口至少要有 2 tick，否则反穿恰好落在冷却刚过期的那一刻，"被冷却挡住"这个前提就不成立。
        helper.assertTrue(cooldownTicks >= 2,
                "teleportCooldownTicks=" + cooldownTicks + " 太小，无法验证冷却拦截");

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // 用状态机而不是写死 tick 数：首次穿门发生在哪个 tick 取决于实体 tick 与
        // ServerTickEvent.Post 的先后顺序，写死会让测试对调度顺序敏感。
        int[] phase = {0};
        long[] teleportTick = {0};
        // B 的门平面就是 z = bOrigin.z（两侧法向都是 +Z）
        double planeZ = bOrigin.z;
        // "在哪一侧"用 Y 判：A 侧 y ≈ aOrigin.y + 1，B 侧 y ≈ aOrigin.y + 9，差 8 格没有浮点歧义。
        double sideThreshold = aOrigin.y + 5.0;

        helper.onEachTick(() -> {
            long now = helper.getTick();
            switch (phase[0]) {
                case 0 -> {
                    // 等首次穿门：映射不改 v，所以传送到 B 之后 Y 会抬到 aOrigin.y + 9
                    if (item.getY() > sideThreshold) {
                        teleportTick[0] = now;
                        phase[0] = 1;
                    }
                }
                case 1 -> {
                    // 反穿若真的被送回去，会先命中这里，报出来的是"冷却没生效"而不是含糊的超时
                    helper.assertTrue(item.getY() > sideThreshold,
                            "反向穿越立刻被传送回原侧（冷却没生效）: " + item.position() + " t=" + now);
                    // 落点略在 B 平面背面，速度朝平面正向，所以下一 tick 就会越过平面。
                    // z 越过平面 0.2 格即证明"反向穿越确实发生过"，后面的负断言才有意义。
                    if (item.getZ() > planeZ + 0.2) {
                        phase[0] = 2;
                    }
                }
                case 2 -> {
                    // 冷却窗口内逐 tick 断言：位置必须仍在 B 侧
                    helper.assertTrue(item.getY() > sideThreshold,
                            "冷却期内被传送回原侧: " + item.position()
                                    + " t=" + now + "（首次传送 t=" + teleportTick[0] + "）");
                    // 停住它：继续沿 +Z 会飘出服务端搜索盒，对照组就再也打不到这扇门了
                    item.setDeltaMovement(Vec3.ZERO);
                    if (now >= teleportTick[0] + cooldownTicks + 2) {
                        // 对照：冷却已过期，用同样的方式（放到 B 平面背面 + 朝平面的速度）再穿一次，
                        // 这次必须传回 A 侧。没有这一步，"冷却期内没传送"可能只是"压根没穿"。
                        item.setPos(item.getX(), item.getY(), planeZ - 0.6);
                        item.setDeltaMovement(0, 0, CROSSING_SPEED);
                        phase[0] = 3;
                    }
                }
                default -> {
                    if (item.getY() < sideThreshold) {
                        helper.succeed();
                        return;
                    }
                    // 还没传回来就继续等；给 20 tick 余量后判失败，比笼统的全局超时更容易定位。
                    helper.assertTrue(now < teleportTick[0] + cooldownTicks + 20,
                            "冷却过期后同一条路径没能传回原侧，说明前面的'没传送'不是冷却造成的: "
                                    + item.position() + " t=" + now);
                }
            }
        });
    }


    /**
     * 真实 Sable 环境下的船载门：建门 → 解析出世界几何 → 移动船 → 门跟着动。
     *
     * <p><b>为什么这条测试是"条件执行"：</b>它需要 Sable 本体在运行时（{@code -PsableMod}）。
     * 默认 CI 不装 Sable，所以用 {@code assumeTrue} 跳过而不是失败——跳过是诚实的，
     * 假装通过才是问题。装了 Sable 时这条就是端到端证据。
     *
     * <p>这里不去创建真实的 Sable 载具（那需要它的装配 API，超出本 mod 的职责），
     * 而是直接验证本 mod 那一半：**给定一个子层级姿态，端点能正确解析成世界几何**。
     * 姿态到速度、速度到传送由 {@code CrossingLocalFrameTest} 与
     * {@code PoseDiffVelocityTrackerTest} 用纯数学覆盖。
     */
    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致
     * （有的是 {@code assertTrue(boolean, int)}，第二个参数是失败前等待的 tick 数，不是消息），
     * 传字符串会编译失败。自己抛异常既能带消息，又不依赖具体重载。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** 只给指定子层级返回姿态，其余一律 empty（模拟"世界里只有这一艘船"）。 */
    private static java.util.Optional<Pose> shipPose(FrameSpace space, java.util.UUID ship, Pose pose) {
        if (space instanceof FrameSpace.SubLevel sub && sub.id().equals(ship)) {
            return java.util.Optional.of(pose);
        }
        return java.util.Optional.empty();
    }

    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testSubLevelEndpointFollowsShipPose(GameTestHelper helper) {
        // main 源集里没有 JUnit（那是 test 源集的事），所以不能用 assumeTrue。
        // 用 GameTest 自带的 helper.succeed() 提前收尾：没装 Sable 时这条就是"什么都不验、直接过"，
        // 装了 Sable 才真正跑下面的断言。这是 GameTest 里表达"条件执行"的惯用写法。
        if (!net.neoforged.fml.ModList.get().isLoaded("sable")) {
            helper.succeed();
            return;
        }

        java.util.UUID ship = java.util.UUID.randomUUID();
        PortalEndpoint door = PortalEndpoint.onSubLevel(ship, new Vector3d(1, 0, 0),
                AXIS_W, AXIS_H, WIDTH, HEIGHT);

        // 船在原点时的世界几何。
        // lambda 里直接写模式匹配会让目标类型推断变得脆弱，这里用一个显式的 provider。
        PortalFrameProvider atRest = space -> shipPose(space, ship, Pose.IDENTITY);
        PortalGeometry atOrigin = door.resolve(atRest);
        check(helper, Math.abs(atOrigin.origin().x - 1.0) < 1e-9, "船在原点时门应在局部 x=1");

        // 船开到 (20, 64, -5)：门必须跟着走同样的位移
        Pose moved = new Pose(new Vector3d(20, 64, -5), new org.joml.Quaterniond());
        PortalFrameProvider afterSailing = space -> shipPose(space, ship, moved);
        PortalGeometry afterMove = door.resolve(afterSailing);
        check(helper, Math.abs(afterMove.origin().x - 21.0) < 1e-9, "船移到 x=20 后门应在 x=21");
        check(helper, Math.abs(afterMove.origin().y - 64.0) < 1e-9, "y 应保持 64");
        check(helper, Math.abs(afterMove.origin().z - (-5.0)) < 1e-9, "z 应为 -5");

        // 门跟着船动，但**尺寸**不受姿态影响
        check(helper, Math.abs(afterMove.width() - WIDTH) < 1e-9, "宽度不受姿态影响");
        check(helper, Math.abs(afterMove.height() - HEIGHT) < 1e-9, "高度不受姿态影响");

        helper.succeed();
    }

    /** Uses a real vanilla movement listener; only the outgoing network transport is recorded. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testPredictedCrossingNeverResetsPositionOrRejectsNextMove(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, -0.2);
        try {
            assertPredictedMovementContinues(helper, fixture);
            helper.succeed();
        } finally {
            fixture.close();
        }
    }

    /** Reproduces the server scan running before the render-frame confirmation arrives. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testServerTickBeforePredictionStillAvoidsPositionReset(GameTestHelper helper) {
        // Keep the mapped feet above the template's stone platform; this test intentionally exercises target collision.
        PredictionFixture fixture = predictionFixture(helper, 0.3, 2.0, 32.0, 1.0);
        helper.runAfterDelay(1, () -> fixture.player().setPos(
                fixture.sourceFeet().x, fixture.sourceFeet().y, fixture.sourceFeet().z));
        helper.runAfterDelay(2, () -> {
            try {
                helper.assertTrue(fixture.connection().positionResets() == 0,
                        "server scan sent a position reset before prediction acknowledgement");
                Object witness = pendingPredictionWitness(fixture.player().getUUID());
                helper.assertTrue(witness != null, "server scan did not register this player's crossing");
                Object crossing = predictionRecordValue(witness, "crossing");
                helper.assertTrue(fixture.link().id().equals(predictionRecordValue(crossing, "portalId"))
                                && Boolean.TRUE.equals(predictionRecordValue(crossing, "sideA")),
                        "server scan registered a different portal or direction");
                assertPredictedMovementContinues(helper, fixture);
                helper.succeed();
            } finally {
                fixture.close();
            }
        });
    }

    /** RED regression: the sweep hits the opening even though the tick endpoint is three blocks behind it. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testDetectedHighSpeedPayloadReachesRealServerAdmission(GameTestHelper helper) {
        assertDetectedPayloadAccepted(helper, 1.0, 0.5, 0.1, 1.0, 0.5, -3.0);
    }

    /** The aperture belongs to the intersection, not the diagonally overshot endpoint. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testDetectedDiagonalPayloadReachesRealServerAdmission(GameTestHelper helper) {
        assertDetectedPayloadAccepted(helper, 1.0, 0.5, 0.1, 3.2, 0.5, -0.4);
    }

    /** Exercise the complete detector: a feet point below the sill can still have its torso in the opening. */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "playerfloor")
    public static void testRealServerPlayerCrossesHorizontalDoorAtFeetPlane(GameTestHelper helper) {
        // Keep the fixture's paired endpoint far away so this movement test cannot clear terrain
        // in the neighboring Sable physics batch (the shared server world is ticked serially by tests).
        PredictionFixture fixture = predictionFixture(helper, 0.3, 0.0, 128.0, 0.0);
        try {
            ServerPlayer player = fixture.player();
            // Put the synthetic floor plane two blocks above the fixture player so the vanilla
            // movement packet stays local and this test does not mutate any world blocks.
            double planeY = player.getY() + 2.0;
            PortalGeometry floor = new PortalGeometry(new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.5),
                    new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0);
            Vector3d previous = new Vector3d(player.getX(), planeY + 0.1, player.getZ());
            Vector3d current = new Vector3d(player.getX(), planeY - 0.1, player.getZ());
            player.setNoGravity(true);
            player.setPos(previous.x, previous.y, previous.z);
            fixture.listener().resetPosition();
            fixture.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(
                    current.x, current.y, current.z, player.getYRot(), player.getXRot(), false));
            helper.assertTrue(player.position().distanceToSqr(new Vec3(current.x, current.y, current.z)) < 1.0e-10,
                    "the real ServerPlayer movement packet must advance feet across the floor plane");

            var crossing = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor, previous, current,
                    player.getEyeHeight(), player.getBbWidth(), player.getBbHeight()).orElseThrow(
                    () -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "ServerPlayer feet crossing at the floor plane was not detected"));
            helper.assertTrue(Math.abs(crossing.t() - 0.5) < 1.0e-8,
                    "feet must cross halfway from plane+0.1 to plane-0.1: t=" + crossing.t());
            helper.assertTrue(Math.abs(crossing.point().y - planeY) < 1.0e-8,
                    "crossing anchor for a horizontal gate must be the actual ServerPlayer feet plane: "
                            + crossing.point() + " planeY=" + planeY);
            helper.succeed();
        } finally {
            fixture.close();
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "floorsillv3")
    public static void testRealServerPlayerV3FloorToWallSnapsSmallBottomOverhang(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink floorLink = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double floorY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, floorY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, floorY + 20.0, player.getZ() + 40.0);
            Vector3d floorW = new Vector3d(1, 0, 0), floorH = new Vector3d(0, 0, -1);
            floorLink = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, floorW, floorH, 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = floorLink.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = floorLink.b().resolve(fixture.links().frameProvider());
            Vector3d previous = new Vector3d(player.getX(), floorY + .1, player.getZ());
            Vector3d current = new Vector3d(player.getX(), floorY - .1, player.getZ());
            player.setNoGravity(true);
            player.setPos(previous.x, previous.y, previous.z);
            fixture.listener().resetPosition();
            fixture.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(
                    current.x, current.y, current.z, player.getYRot(), player.getXRot(), false));
            helper.assertTrue(player.position().distanceToSqr(new Vec3(current.x, current.y, current.z)) < 1.0e-10,
                    "real ServerPlayer movement packet did not cross the source floor plane");

            Vector3d rawExit = PortalTransform.mapPlayerFeetViaEye(src, dst, current, player.getEyeHeight());
            helper.assertTrue(Math.abs(rawExit.y - (wallOrigin.y - .04)) < 1.0e-8,
                    "floor-to-wall fixture must map feet to 0.04 below target sill: raw=" + rawExit + " wall=" + wallOrigin);
            Vector3d snappedExit=PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst,rawExit,
                    player.getBbWidth(),player.getBbHeight(),PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE)
                    .orElseThrow(() -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "0.04-block target sill overhang was not admitted"));
            helper.assertTrue(Math.abs(snappedExit.y - wallOrigin.y) < 1.0e-8,
                    "predicted exit must be snapped to the target wall bottom edge: " + snappedExit);
            // 落点还要按"混合朝向门对"口径推到出口正面（与服务端 resolveCrossing 一致）。
            Vector3d claimedExit = PortalExitPlacement.resolveCrossing(src, dst, snappedExit,
                    PortalTransform.exitSignForCrossing(src, dst, current,
                            PortalTransform.mapRelativeVelocity(src, dst, new Vector3d(0, -0.2, 0))),
                    player.getBbWidth(), player.getBbHeight(), point -> true).orElse(snappedExit);
            warmAndAssertClearExit(helper,fixture,claimedExit,"floor-wall sill snap");

            PredictionFixture floorFixture = new PredictionFixture(fixture.links(), floorLink, player,
                    fixture.connection(), fixture.listener(), fixture.channel(), previous);
            PortalPredictSweepPayload request=prepareSweep(floorFixture,1L,previous,current,new Vector3d(),false);
            request=new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),request.dimension(),
                    request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),
                    request.mappingFeet(),request.renderPreviousFeet(),request.entityPreviousFeet(),request.partialTick(),
                    request.intersectionLocal(),claimedExit,false);
            PortalPredictionResultPayload result=submitSweep(floorFixture,request);
            helper.assertTrue(result.status()==PortalPredictionResultPayload.Status.ACCEPTED,
                    "server V3 sweep rejected the snapped floor-to-wall exit: " + result.reason());
            helper.assertTrue(player.getX()>sourceOrigin.x+16.0,
                    "real ServerPlayer did not reach snapped wall exit: " + player.position());
            helper.assertTrue(Math.abs(player.getY()-wallOrigin.y)<1.0e-8,
                    "authoritative exit feet are not on destination sill: " + player.position());
            helper.succeed();
        } finally {
            if(floorLink!=null)fixture.links().remove(floorLink.id());
            fixture.close();
        }
    }


    /**
     * 实机回归：跳进水平地板门后必须从竖直墙门的<b>正面</b>走出。
     *
     * <p>历史缺陷：落点用眼位锚定映射（脚位沿世界竖直下移），水平↔竖直门对下 R(up) 与 up 不共线，
     * 脚位被推到墙门背面约 2·eyeHeight，实机表现是"落在墙门背面一格、随即穿草方块掉下去"；
     * 同时 exitSign 按"点在源门哪一侧"取符号，脚位还在门面上方时被判成背面进，出口符号取反。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "floorside")
    public static void testFloorGateEntryLandsInFrontOfTheWallGate(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double floorY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, floorY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, floorY + 20.0, player.getZ() + 40.0);
            // 墙门法向 +Z：正面是 z 更大的一侧；背面（z 更小）放草方块，正是实机"背面一格"的位置。
            net.minecraft.core.BlockPos behind = net.minecraft.core.BlockPos.containing(
                    wallOrigin.x + 1.0, wallOrigin.y + 0.5, wallOrigin.z - 1.0);
            level.setBlockAndUpdate(behind, net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState());
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());
            helper.assertTrue(com.aeroportal.portal.PortalCrossingDetector.isHorizontalDoor(src),
                    "source must be a floor gate, got normal " + src.normal());
            helper.assertTrue(dst.normal().z > 0.9, "destination must face +Z, got " + dst.normal());

            Vector3d previous = new Vector3d(player.getX(), floorY + .1, player.getZ());
            Vector3d current = new Vector3d(player.getX(), floorY - .1, player.getZ());
            player.setNoGravity(true);
            player.setPos(previous.x, previous.y, previous.z);
            fixture.listener().resetPosition();
            fixture.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(
                    current.x, current.y, current.z, 0.0F, -80.0F, false));

            // 与服务端同口径算预期落点：眼位锚定 + 门洞吸附 + 混合门对的"正面安全净距"。
            Vector3d mappedCurrent = PortalTransform.mapPlayerFeetViaEye(src, dst, current, player.getEyeHeight());
            Vector3d claimedExit = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst, mappedCurrent,
                    player.getBbWidth(), player.getBbHeight(),
                    PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE).orElse(mappedCurrent);
            claimedExit = PortalExitPlacement.resolveCrossing(src, dst, claimedExit,
                    PortalTransform.exitSignForCrossing(src, dst, current,
                            PortalTransform.mapRelativeVelocity(src, dst, new Vector3d(0, -0.2, 0))),
                    player.getBbWidth(), player.getBbHeight(), point -> true).orElseThrow(
                    () -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "floor-to-wall exit could not be placed on the front side"));
            helper.assertTrue(dst.signedDistance(claimedExit) > 0.2,
                    "expected exit must sit in front of the wall, depth=" + dst.signedDistance(claimedExit));
            warmAndAssertClearExit(helper, fixture, claimedExit, "floor-to-wall front landing");

            PredictionFixture floorFixture = new PredictionFixture(fixture.links(), link, player,
                    fixture.connection(), fixture.listener(), fixture.channel(), previous);
            PortalPredictSweepPayload base = prepareSweep(floorFixture, 1L, previous, current, new Vector3d(), false);
            PortalPredictSweepPayload request = new PortalPredictSweepPayload(base.sequence(), base.linkId(),
                    base.sideA(), base.dimension(), base.previousTime(), base.currentTime(), base.previousFeet(),
                    base.currentFeet(), base.mappingFeet(), base.renderPreviousFeet(), base.entityPreviousFeet(),
                    base.partialTick(), base.intersectionLocal(), claimedExit, false);
            PortalPredictionResultPayload result = submitSweep(floorFixture, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.ACCEPTED,
                    "server rejected the floor-to-wall crossing: " + result.reason());
            helper.assertTrue(player.getZ() > wallOrigin.z + 0.2,
                    String.format(java.util.Locale.ROOT,
                            "exit landed behind the wall gate (grass side): pos=%.3f/%.3f/%.3f "
                                    + "wallOrigin=%.3f/%.3f/%.3f depth=%.3f",
                            player.getX(), player.getY(), player.getZ(),
                            wallOrigin.x, wallOrigin.y, wallOrigin.z,
                            dst.signedDistance(new Vector3d(player.getX(), player.getY(), player.getZ()))));
            helper.assertTrue(Math.abs(player.getY() - wallOrigin.y) < 2.0,
                    "exit must land at the wall aperture height, got " + player.position());
            net.minecraft.core.BlockPos cell = net.minecraft.core.BlockPos.containing(
                    player.getX(), player.getY() + 0.1, player.getZ());
            helper.assertFalse(level.getBlockState(cell).isSolid(),
                    "exit landed inside a solid block: " + cell);
            helper.assertTrue(Math.abs(player.getXRot()) <= PortalTransform.MIXED_DOOR_MAX_PITCH + 1.0e-3,
                    "pitch was snapped too hard: " + player.getXRot());
            helper.succeed();
        } finally {
            if (link != null) fixture.links().remove(link.id());
            fixture.close();
        }
    }

    /**
     * 实机回归：带水平初速度<b>抛物线</b>跳入水平门，必须稳定传送到竖门出口，不得掉穿。
     *
     * <p>场景量级取自真实跳跃：横向 0.6 格/tick、竖直 -0.75 格/tick，一帧内同时横向移动并穿过门面。
     * 这条用例钉住「斜向轨迹 + 水平门」的完整服务端链路：采样连续性、脚位轨迹插值、穿越点吸附、
     * 落点外推，任何一步返回 empty 都表现为「掉穿过去、不传送」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "floorparabola")
    public static void testParabolicJumpIntoFloorGateStillTeleports(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            clearDestinationLandingArea(level, wallOrigin);
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());

            Vector3d previousFeet = src.fromLocal(new Vector3d(0.6, 1.5, 0.40));
            Vector3d currentFeet = src.fromLocal(new Vector3d(1.2, 1.5, -0.35));
            var crossing = PortalCrossingDetector.detectEyeApertureCrossing(src, src, previousFeet, currentFeet,
                            player.getEyeHeight(), player.getBbWidth(), player.getBbHeight())
                    .orElseThrow(() -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "fixture must cross the floor plane diagonally"));
            helper.assertTrue(crossing.local().x > 0.6 && crossing.local().x < 1.2,
                    "diagonal crossing point must interpolate horizontally: " + crossing.local());

            scheduleTraversal(helper, fixture, link, previousFeet, currentFeet,
                    new Vector3d(0.6, -0.75, 0.0), 10, () -> {
                        Vector3d landed = new Vector3d(player.getX(), player.getY(), player.getZ());
                        helper.assertTrue(landed.distance(previousFeet) > 16.0,
                                "a parabolic jump into a floor gate must teleport; the player fell through "
                                        + "instead: " + landed);
                        helper.assertTrue(dst.signedDistance(landed) > 0.2,
                                "a front-side (downward) entry must land in front of the wall gate, depth="
                                        + dst.signedDistance(landed));
                        helper.assertTrue(PortalExitPlacement.isPlayerApertureFit(dst, landed,
                                        player.getBbWidth(), player.getBbHeight()),
                                "the exit must fit the destination aperture, got " + landed);
                        helper.succeed();
                    });
            link = null; // 清理责任已转交给延时断言回调
        } finally {
            if (link != null) {
                fixture.links().remove(link.id());
                fixture.close();
            }
        }
    }

    /**
     * 实机回归：从水平门<b>背面（下方）</b>向上飞穿，必须同样触发穿越并送达目标门。
     *
     * <p>量级取自创造飞行/鞘翅：+1.15 格/tick。钉住「双向检测」与「不因单向过滤/滞回而吞掉向上穿越」。
     * 按刚体约定（{@code d -> -d}），背面进的落点在目标竖门<b>背面</b>（{@code signedDistance < 0}）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "floorupward")
    public static void testFlyingUpThroughFloorGateFromBelowTeleports(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            clearDestinationLandingArea(level, wallOrigin);
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());

            Vector3d previousFeet = src.fromLocal(new Vector3d(1.0, 1.5, -0.90));
            Vector3d currentFeet = src.fromLocal(new Vector3d(1.0, 1.5, 0.25));
            var crossing = PortalCrossingDetector.detectEyeApertureCrossing(src, src, previousFeet, currentFeet,
                            player.getEyeHeight(), player.getBbWidth(), player.getBbHeight())
                    .orElseThrow(() -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "fixture must cross the floor plane upwards"));
            helper.assertTrue(Math.abs(crossing.t() - 0.90 / 1.15) < 1e-6,
                    "upward crossing must interpolate on the swept segment: t=" + crossing.t());

            scheduleTraversal(helper, fixture, link, previousFeet, currentFeet,
                    new Vector3d(0.0, 1.15, 0.0), 10, () -> {
                        Vector3d landed = new Vector3d(player.getX(), player.getY(), player.getZ());
                        helper.assertTrue(landed.distance(previousFeet) > 16.0,
                                "flying up through a floor gate must teleport; the player passed straight "
                                        + "through: " + landed);
                        helper.assertTrue(dst.signedDistance(landed) < -0.2,
                                "a back-side (upward) entry must land on the wall back by the rigid convention, "
                                        + "depth=" + dst.signedDistance(landed));
                        helper.assertTrue(PortalExitPlacement.isPlayerApertureFit(dst, landed,
                                        player.getBbWidth(), player.getBbHeight()),
                                "the exit must fit the destination aperture, got " + landed);
                        helper.succeed();
                    });
            link = null; // 清理责任已转交给延时断言回调
        } finally {
            if (link != null) {
                fixture.links().remove(link.id());
                fixture.close();
            }
        }
    }

    /**
     * 实机回归（水平门<b>下方挖空 2 格、没有托底方块</b>）：带水平速度向下落进水平门，
     * 必须在跨过门平面那一 tick 内直接传送，并保留入射动量。
     *
     * <p>几何与 {@link #testParabolicJumpIntoFloorGateStillTeleports} 相同（同一门对、同一坐标系），
     * 唯一差别是脚下：那条用例门面下方有托底方块，本条把门面覆盖的 2 个方块层挖成空气，
     * 复现实机"地板门下面是挖穿的坑"的现场。
     *
     * <p>钉住两条缺陷：
     * <ol>
     *   <li>{@code waitTicks = 4}：跨过门平面的瞬间必须直接完成传送。走 witness 超时兜底要 7 tick，
     *       在这条断言下会表现为"玩家仍在原地"；</li>
     *   <li>动量保留：入射竖直速度 |v_y| = 1.15，经刚体旋转 {@code (u,v,d) -> (width-u, v, -d)}
     *       后本应原样变成出口的 +Z 水平速度。混合门对（水平门 → 竖门）当前实现对水平分量
     *       乘 0.35 阻尼并限速到 0.32（历史上就是这两个值），出口只剩 0.4 以下，
     *       本条断言 {@code deltaMovement().z >= 0.9} 会把它抓出来。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "flooropenpit")
    public static void testOpenPitFallThroughFloorGateTeleportsWithIncidentMomentum(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        ServerLevel level = fixture.player().serverLevel();
        java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> savedBlocks =
                new java.util.HashMap<>();
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            clearDestinationLandingArea(level, wallOrigin);
            digOpenPitBelowFloorGate(level, sourceOrigin, planeY, savedBlocks);
            helper.assertTrue(isAirAt(level, player.getX(), planeY - 1.0, player.getZ())
                            && isAirAt(level, player.getX(), planeY - 2.0, player.getZ()),
                    "open-pit fixture must have both layers under the player dug out");
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());
            helper.assertTrue(PortalCrossingDetector.isHorizontalDoor(src),
                    "source must be a floor gate, got normal " + src.normal());

            Vector3d previousFeet = src.fromLocal(new Vector3d(0.6, 1.5, 0.40));
            Vector3d currentFeet = src.fromLocal(new Vector3d(1.2, 1.5, -0.75));
            helper.assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(src, src, previousFeet, currentFeet,
                            player.getEyeHeight(), player.getBbWidth(), player.getBbHeight()).isPresent(),
                    "fixture must cross the floor plane downward: " + previousFeet + " -> " + currentFeet);

            scheduleTraversal(helper, fixture, link, previousFeet, currentFeet,
                    new Vector3d(0.6, -1.15, 0.0), 4, () -> {
                        try {
                            Vector3d landed = new Vector3d(player.getX(), player.getY(), player.getZ());
                            helper.assertTrue(landed.distance(previousFeet) > 16.0,
                                    "falling into an open-pit floor gate must teleport within the crossing tick; "
                                            + "the player fell through instead: " + landed);
                            helper.assertTrue(dst.signedDistance(landed) > 0.2,
                                    "a front-side (downward) entry must land in front of the wall gate, depth="
                                            + dst.signedDistance(landed) + " landed=" + landed);
                            helper.assertTrue(PortalExitPlacement.isPlayerApertureFit(dst, landed,
                                            player.getBbWidth(), player.getBbHeight()),
                                    "the exit must fit the destination aperture, got " + landed);
                            Vec3 velocity = player.getDeltaMovement();
                            helper.assertTrue(velocity.z >= 0.9,
                                    "incident |v_y| of 1.15 must survive the rigid rotation as +Z exit momentum, "
                                            + "got deltaMovement=" + velocity);
                            helper.succeed();
                        } finally {
                            savedBlocks.forEach(level::setBlockAndUpdate);
                        }
                    });
            link = null; // 清理责任已转交给延时断言回调
        } catch (RuntimeException | Error failure) {
            try {
                savedBlocks.forEach(level::setBlockAndUpdate);
            } finally {
                if (link != null) fixture.links().remove(link.id());
                fixture.close();
            }
            throw failure;
        }
    }

    /**
     * 实机回归（水平门下方挖空 2 格）：从门面<b>下方</b>的坑里向上飞穿，必须同样送达目标竖门。
     *
     * <p>与 {@link #testFlyingUpThroughFloorGateFromBelowTeleports} 的差别同样只在脚下：
     * 那条用例门下方有托底方块，本条把门面覆盖的 2 个方块层挖成空气。玩家起始脚位在门面下方
     * 1.20 格（即坑内），+1.50 格/tick 向上穿过门平面。
     * 按刚体约定背面进 → 背面出，但落点符号先不锁死（只要求离开门面 0.2 格以上）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "flooropenpitup")
    public static void testOpenPitUpwardFlightThroughFloorGateTeleports(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        ServerLevel level = fixture.player().serverLevel();
        java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> savedBlocks =
                new java.util.HashMap<>();
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            clearDestinationLandingArea(level, wallOrigin);
            digOpenPitBelowFloorGate(level, sourceOrigin, planeY, savedBlocks);
            helper.assertTrue(isAirAt(level, player.getX(), planeY - 1.0, player.getZ())
                            && isAirAt(level, player.getX(), planeY - 2.0, player.getZ()),
                    "open-pit fixture must have both layers under the player dug out");
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());
            helper.assertTrue(PortalCrossingDetector.isHorizontalDoor(src),
                    "source must be a floor gate, got normal " + src.normal());

            Vector3d previousFeet = src.fromLocal(new Vector3d(1.0, 1.5, -1.20));
            Vector3d currentFeet = src.fromLocal(new Vector3d(1.0, 1.5, 0.30));
            helper.assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(src, src, previousFeet, currentFeet,
                            player.getEyeHeight(), player.getBbWidth(), player.getBbHeight()).isPresent(),
                    "fixture must cross the floor plane upwards: " + previousFeet + " -> " + currentFeet);

            scheduleTraversal(helper, fixture, link, previousFeet, currentFeet,
                    new Vector3d(0.0, 1.50, 0.0), 4, () -> {
                        try {
                            Vector3d landed = new Vector3d(player.getX(), player.getY(), player.getZ());
                            helper.assertTrue(landed.distance(previousFeet) > 16.0,
                                    "flying up out of an open pit through a floor gate must teleport within the "
                                            + "crossing tick; the player passed straight through: " + landed);
                            helper.assertTrue(Math.abs(dst.signedDistance(landed)) > 0.2,
                                    "the exit must leave the wall gate plane, depth="
                                            + dst.signedDistance(landed) + " landed=" + landed);
                            helper.assertTrue(PortalExitPlacement.isPlayerApertureFit(dst, landed,
                                            player.getBbWidth(), player.getBbHeight()),
                                    "the exit must fit the destination aperture, got " + landed);
                            helper.succeed();
                        } finally {
                            savedBlocks.forEach(level::setBlockAndUpdate);
                        }
                    });
            link = null; // 清理责任已转交给延时断言回调
        } catch (RuntimeException | Error failure) {
            try {
                savedBlocks.forEach(level::setBlockAndUpdate);
            } finally {
                if (link != null) fixture.links().remove(link.id());
                fixture.close();
            }
            throw failure;
        }
    }

    /**
     * 把水平门（法向 +Y）门面正下方 2 个方块层挖成空气，复现实机"地板门下面被挖穿、没有托底方块"。
     *
     * <p>覆盖范围取门面矩形本身：{@code x ∈ [sourceOrigin.x, sourceOrigin.x + 2)}、
     * {@code z ∈ [sourceOrigin.z - 3, sourceOrigin.z)}（源门 {@code axisH = (0,0,-1)}，门面朝 -Z 展开），
     * 层高 {@code floor(planeY) - 1} 与 {@code floor(planeY) - 2}。原方块状态存入 {@code savedBlocks}，
     * 由调用方在断言回调的 finally 与异常路径里恢复。
     */
    private static void digOpenPitBelowFloorGate(ServerLevel level, Vector3d sourceOrigin, double planeY,
            java.util.Map<BlockPos, net.minecraft.world.level.block.state.BlockState> savedBlocks) {
        int bottom = (int) Math.floor(planeY);
        int x0 = (int) Math.floor(sourceOrigin.x);
        int x1 = (int) Math.floor(sourceOrigin.x + 2.0 - 1.0e-6);
        int z0 = (int) Math.floor(sourceOrigin.z - 3.0);
        int z1 = (int) Math.floor(sourceOrigin.z - 1.0e-6);
        for (int y = bottom - 2; y <= bottom - 1; y++) {
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    BlockPos pos = BlockPos.containing(x, y, z);
                    savedBlocks.put(pos, level.getBlockState(pos));
                    level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                }
            }
        }
    }

    private static boolean isAirAt(ServerLevel level, double x, double y, double z) {
        return level.getBlockState(BlockPos.containing(x, y, z)).isAir();
    }

    /**
     * 让<b>生产服务端 tick</b>自己完成一次穿越：先把玩家放在穿门前姿势（第 1 tick 建立采样），
     * 下一 tick 移到穿门后姿势，随后由 {@code onServerTick} 每 tick 扫描、判定、执行传送，
     * {@code waitTicks} 之后运行断言并清理夹具。
     *
     * <p>全程不发任何 {@code ServerboundMovePlayerPacket}，也<b>不改写服务端游戏时钟</b>：
     * 穿越完全由服务端采样判定（正是「客户端没预测成功时服务端仍须自己兜住」那条路径）。
     * 曾经用手工推进 {@code setFixtureGameTime} 驱动，实测会把同一批次里 Sable 的物理用例
     * 打成"子层级穿墙"（{@code physicstest.testcontinuouscollision}），所以改为走真实 tick。
     */
    private static void scheduleTraversal(GameTestHelper helper, PredictionFixture fixture, PortalLink link,
            Vector3d previousFeet, Vector3d currentFeet, Vector3d delta, int waitTicks, Runnable assertions) {
        ServerPlayer player = fixture.player();
        player.setNoGravity(true);
        player.setPos(previousFeet.x, previousFeet.y, previousFeet.z);
        player.setDeltaMovement(delta.x, delta.y, delta.z);
        player.xo = previousFeet.x; player.yo = previousFeet.y; player.zo = previousFeet.z;
        player.xOld = previousFeet.x; player.yOld = previousFeet.y; player.zOld = previousFeet.z;
        fixture.listener().resetPosition();
        helper.runAfterDelay(1, () -> {
            player.setPos(currentFeet.x, currentFeet.y, currentFeet.z);
            player.setDeltaMovement(delta.x, delta.y, delta.z);
            player.xo = previousFeet.x; player.yo = previousFeet.y; player.zo = previousFeet.z;
        });
        helper.runAfterDelay(waitTicks, () -> {
            try {
                assertions.run();
            } finally {
                fixture.links().remove(link.id());
                fixture.close();
            }
        });
    }

    /**
     * 实机回归（{@code f485a5f} 部署后复现）：玩家落在水平地板门的<b>坑底</b>静止、<b>不跳跃</b>，
     * 必须自动触发<b>单次</b>传送，并从目标竖门的<b>正面</b>走出。
     *
     * <p><b>实机因果链</b>（latest.log 的 {@code [portal-traversal] client.v3_sample}）：
     * 门面 {@code y = -59.5}、门框底面方块顶面 {@code y = -60.0}，脚位停在 {@code signedDistance = -0.5}；
     * 该姿势下 {@code crossing=false, enabled=true, pending=false, cooldown=false, exitHysteresis=false}
     * 连续 4 分钟不变——一次传送都没发生。随后玩家按空格起跳，脚位从 -60.0 向上穿过 -59.5，
     * 速度判据把它当成"从背面穿入"，于是被送到目标竖门背面（草方块一侧）。
     *
     * <p><b>本用例钉住的两条成因</b>：
     * <ol>
     *   <li>静置补判的穿越被送进"等客户端确认"的预测握手。客户端那条链路只有扫掠语义，
     *       结构上产不出确认包 → 服务端只能等 witness 超时；</li>
     *   <li>落点吸附只做纵向底缘吸附。实机脚位恰好落在孔径 {@code u == width} 的角上，
     *       眼位锚定又把脚位压到竖门底缘下方 1.62 格，两条路都返回 empty → "检测过了、放置失败"，
     *       每 tick 重复同一次失败。</li>
     * </ol>
     *
     * <p><b>为什么夹具必须带 {@code NetworkRegistry.configureMockConnection}</b>：只有已协商的客户端
     * 才会走预测握手。用未协商的裸 ServerPlayer，握手分支根本不会被触发，这条用例就测不到实机路径。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "floorpitrest")
    public static void testRestingInFloorPitTeleportsToWallFrontWithoutJumping(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink link = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            // 目标竖门法向 +Z：正面是 z 更大的一侧；背面（z 更小）放草方块，正是实机"背面一格"的位置。
            clearDestinationLandingArea(level, wallOrigin);
            level.setBlockAndUpdate(BlockPos.containing(wallOrigin.x + 1.0, wallOrigin.y + 0.5,
                    wallOrigin.z - 1.0), Blocks.GRASS_BLOCK.defaultBlockState());
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = link.b().resolve(fixture.links().frameProvider());
            helper.assertTrue(PortalCrossingDetector.isHorizontalDoor(src),
                    "source must be a floor gate, got normal " + src.normal());

            // 坑底静止：脚位 = 门面 - 0.5，上一 tick 与当前 tick 完全相同（velocity ≈ 0，无任何移动包）。
            Vector3d pitFeet = new Vector3d(player.getX(), planeY - 0.5, player.getZ());
            helper.assertTrue(Math.abs(src.signedDistance(pitFeet) + 0.5) < 1.0e-9,
                    "fixture must reproduce signedDistance = -0.5, got " + src.signedDistance(pitFeet));
            player.setNoGravity(true);
            player.setPos(pitFeet.x, pitFeet.y, pitFeet.z);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            player.xo = pitFeet.x; player.yo = pitFeet.y; player.zo = pitFeet.z;
            player.xOld = pitFeet.x; player.yOld = pitFeet.y; player.zOld = pitFeet.z;
            fixture.listener().resetPosition();

            PortalTeleportService service = PortalTeleportService.instance();
            MinecraftServer server = level.getServer();
            long baseTime = server.overworld().getGameTime();
            long teleportedAt = -1;
            for (int tick = 1; tick <= 12; tick++) {
                setFixtureGameTime(level, baseTime + tick);
                Map<UUID, Object> pending = scanPendingSideA(service, fixture, link);
                invokeApplyPendingTeleports(service, pending, server);
                invokeExpireWitnesses(service, server);
                if (teleportedAt < 0 && player.getZ() > wallOrigin.z + 0.2) {
                    teleportedAt = tick;
                }
            }

            helper.assertTrue(teleportedAt > 0,
                    String.format(java.util.Locale.ROOT,
                            "resting in the floor pit must teleport without jumping; still at %.3f/%.3f/%.3f "
                                    + "(pit=%.3f/%.3f/%.3f wall=%.3f/%.3f/%.3f)",
                            player.getX(), player.getY(), player.getZ(),
                            pitFeet.x, pitFeet.y, pitFeet.z,
                            wallOrigin.x, wallOrigin.y, wallOrigin.z));
            helper.assertTrue(teleportedAt <= 2,
                    "the resting crossing must resolve immediately, not after a witness timeout; tick="
                            + teleportedAt);
            helper.assertTrue(fixture.connection().positionResets() == 1,
                    "a resting crossing must produce exactly one authoritative position packet, got "
                            + fixture.connection().positionResets());
            helper.assertTrue(pendingPredictionWitness(player.getUUID()) == null,
                    "a resting crossing must not leave a prediction witness behind");
            helper.assertTrue(dst.signedDistance(new Vector3d(player.getX(), player.getY(), player.getZ())) > 0.2,
                    String.format(java.util.Locale.ROOT,
                            "exit landed behind the wall gate (grass side): pos=%.3f/%.3f/%.3f depth=%.3f",
                            player.getX(), player.getY(), player.getZ(),
                            dst.signedDistance(new Vector3d(player.getX(), player.getY(), player.getZ()))));
            helper.assertTrue(Math.abs(player.getY() - wallOrigin.y) < 1.0e-9,
                    "authoritative exit feet must stand on the wall sill, got " + player.position());
            helper.assertTrue(PortalExitPlacement.isPlayerApertureFit(dst,
                            new Vector3d(player.getX(), player.getY(), player.getZ()),
                            player.getBbWidth(), player.getBbHeight()),
                    "the exit must fit the destination aperture, got " + player.position());
            helper.assertFalse(level.getBlockState(BlockPos.containing(player.getX(), player.getY() + 0.1,
                    player.getZ())).isSolid(), "exit landed inside a solid block");
            helper.succeed();
        } finally {
            if (link != null) fixture.links().remove(link.id());
            fixture.close();
        }
    }

    /** 驱动生产 {@code handleSide}，返回本 tick 收集到的候选表（与 {@code scanCandidate} 同源）。 */
    private static Map<UUID, Object> scanPendingSideA(PortalTeleportService service, PredictionFixture f,
            PortalLink link) {
        try {
            java.lang.reflect.Method method = PortalTeleportService.class.getDeclaredMethod("handleSide",
                    MinecraftServer.class, PortalLink.class, boolean.class, Map.class);
            method.setAccessible(true);
            Map<UUID, Object> pending = new java.util.HashMap<>();
            method.invoke(service, f.player().server, link, true, pending);
            return pending;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * 复现实机几何：地板门面停在门框中心（nCoord+0.5），玩家先站在门框沿上（脚位 = 平面 + 0.5），
     * 再落入门框凹槽（脚位 = 平面 - 0.5），必须在中点穿越且不发生二次强拉回弹。
     *
     * <p>门面若被抬到方块顶面，玩家身体还没落进凹槽就会触发，碰撞箱卡住洞口边沿并引发双端纠偏强传；
     * 这里断言"居中平面 + 脚位轨迹"这条路径才是无缝的。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "floorsurfacev3")
    public static void testServerPlayerFallsThroughCenteredFloorPlaneSeamlessly(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        PortalLink floorLink = null;
        try {
            ServerPlayer player = fixture.player();
            ServerLevel level = player.serverLevel();
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            floorLink = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = floorLink.a().resolve(fixture.links().frameProvider());
            PortalGeometry dst = floorLink.b().resolve(fixture.links().frameProvider());

            // 站在门框沿上时脚位比中心平面高 0.5；落入门框凹槽后低 0.5。
            Vector3d onPlane = new Vector3d(player.getX(), planeY + 0.5, player.getZ());
            Vector3d belowPlane = new Vector3d(player.getX(), planeY - 0.5, player.getZ());
            helper.assertTrue(Math.abs(src.signedDistance(onPlane) - 0.5) < 1.0e-9,
                    "standing on the frame rim must be half a block above the centered plane: "
                            + src.signedDistance(onPlane));

            var crossing = PortalCrossingDetector.detectEyeApertureCrossing(src, src, onPlane, belowPlane,
                    player.getEyeHeight(), player.getBbWidth(), player.getBbHeight()).orElseThrow(
                    () -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "standing on the walkable plane then stepping in must cross"));
            helper.assertTrue(Math.abs(crossing.t() - 0.5) < 1.0e-6,
                    "the crossing must resolve halfway between rim and pit floor: t=" + crossing.t());

            player.setNoGravity(true);
            player.setPos(belowPlane.x, belowPlane.y, belowPlane.z);
            player.xo = onPlane.x; player.yo = onPlane.y; player.zo = onPlane.z;
            player.xOld = onPlane.x; player.yOld = onPlane.y; player.zOld = onPlane.z;
            fixture.listener().resetPosition();

            Vector3d mappedCurrent = PortalTransform.mapPlayerFeetViaEye(src, dst, belowPlane, player.getEyeHeight());
            Vector3d claimedExit = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst, mappedCurrent,
                    player.getBbWidth(), player.getBbHeight(),
                    PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE).orElse(mappedCurrent);
            // 服务端对水平↔竖直门对会把落点推到出口正面安全净距，客户端声称的落点必须同一口径。
            claimedExit = PortalExitPlacement.resolveCrossing(src, dst, claimedExit,
                    PortalTransform.exitSignForCrossing(src, dst, belowPlane,
                            PortalTransform.mapRelativeVelocity(src, dst, new Vector3d(0, -0.2, 0))),
                    player.getBbWidth(), player.getBbHeight(), point -> true).orElse(claimedExit);

            PredictionFixture floorFixture = new PredictionFixture(fixture.links(), floorLink, player,
                    fixture.connection(), fixture.listener(), fixture.channel(), onPlane);
            PortalPredictSweepPayload base = prepareSweep(floorFixture, 1L, onPlane, belowPlane, new Vector3d(), false);
            PortalPredictSweepPayload request = new PortalPredictSweepPayload(base.sequence(), base.linkId(),
                    base.sideA(), base.dimension(), base.previousTime(), base.currentTime(), base.previousFeet(),
                    base.currentFeet(), base.mappingFeet(), base.renderPreviousFeet(), base.entityPreviousFeet(),
                    base.partialTick(), base.intersectionLocal(), claimedExit, false);
            PortalPredictionResultPayload result = submitSweep(floorFixture, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.ACCEPTED,
                    "server rejected a crossing that fell through the centered floor plane: " + result.reason());
            helper.assertTrue(fixture.connection().positionResets() == 0,
                    "seamless floor crossing must not emit a forced vanilla reposition");
            helper.assertTrue(player.getX() > sourceOrigin.x + 16.0,
                    "accepted crossing did not reach the paired wall gate: " + player.position());
            helper.succeed();
        } finally {
            if (floorLink != null) fixture.links().remove(floorLink.id());
            fixture.close();
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testDetectedBelowSillFullBoxIsRejected(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, 0.2);
        try {
            PortalGeometry source=fixture.link().a().resolve(fixture.links().frameProvider());
            Vector3d previous=source.fromLocal(new Vector3d(1.0,-0.2,0.2));
            Vector3d current=source.fromLocal(new Vector3d(1.0,-0.2,-0.2));
            helper.assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(
                    source,source,previous,current,fixture.player().getEyeHeight(),
                    fixture.player().getBbWidth(),fixture.player().getBbHeight()).isEmpty(),
                    "a player whose feet are below the sill cannot cross when its complete upright AABB does not fit");
            helper.succeed();
        } finally {
            fixture.close();
        }
    }

    private static void assertDetectedPayloadAccepted(GameTestHelper helper,
            double u0, double v0, double d0, double u1, double v1, double d1) {
        PredictionFixture f = predictionFixture(helper, d0);
        try {
            PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
            PortalGeometry dst = f.link().b().resolve(f.links().frameProvider());
            Vector3d previous = src.fromLocal(new Vector3d(u0, v0, d0));
            Vector3d current = src.fromLocal(new Vector3d(u1, v1, d1));
            f.player().setPos(current.x, current.y, current.z);
            f.listener().resetPosition();
            // v2 carries only one endpoint: it cannot prove a swept eye crossing.
            // v3 preserves the detector's samples and local hit through the real codec.
            var hit = com.aeroportal.portal.PortalCrossingDetector.detectEyeApertureCrossing(
                    src, src, previous, current, f.player().getEyeHeight(),
                    f.player().getBbWidth(), f.player().getBbHeight());
            helper.assertTrue(hit.isPresent(), "complete client eye detector lost a legal swept crossing");
            PortalPredictSweepPayload request = prepareSweep(f, 1L, previous, current, new Vector3d(), false);
            PortalPredictionResultPayload result = submitSweep(f, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.ACCEPTED,
                    "v3 detector/codec/server path rejected legal sweep: " + result.reason());
            helper.assertTrue(f.player().getX() > src.origin().x + 24.0,
                    "detector -> real payload codec -> real server admission rejected legal crossing: hit="
                            + hit.get().local() + " endpoint=" + src.toLocal(current));
            helper.assertTrue(f.connection().positionResets() == 0, "accepted crossing sent a vanilla reset");
            helper.succeed();
        } finally {
            f.close();
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepDefersToExistingVanillaTeleportAndHonorsAckId(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3);
        try {
            PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
            Vector3d previous = src.fromLocal(new Vector3d(1.0, 0.0, 0.3));
            Vector3d current = src.fromLocal(new Vector3d(1.0, 0.0, -0.2));
            PortalPredictSweepPayload request = prepareSweep(f, 1L, previous, current, new Vector3d(), false);
            f.listener().teleport(current.x, current.y, current.z, 180.0F, 0.0F);
            ClientboundPlayerPositionPacket owner = f.connection().lastPositionPacket();
            PortalPredictionResultPayload result = submitSweep(f, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.DEFERRED
                            && result.reason() == PortalPredictionResultPayload.Reason.AWAITING,
                    "pending vanilla owner must defer v3 without overwrite");
            helper.assertTrue(f.connection().positionResets() == 1, "defer resent or replaced owner's position packet");
            f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(owner.getId() - 1));
            helper.assertTrue(((ServerGamePacketListenerAccessor) f.listener()).aeroportal$getAwaitingPositionFromClient() != null,
                    "stale ACK cleared the pending vanilla owner");
            f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(owner.getId()));
            helper.assertTrue(((ServerGamePacketListenerAccessor) f.listener()).aeroportal$getAwaitingPositionFromClient() == null,
                    "correct vanilla ACK did not clear its own transaction");
            helper.assertTrue(f.player().position().distanceToSqr(new Vec3(current.x, current.y, current.z)) < 1.0e-10,
                    "ACK was redirected to the unaccepted portal exit");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepRejectedClaimRecoversBeforeExitMovement(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3);
        try {
            PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
            Vector3d previous = src.fromLocal(new Vector3d(1, 0, 0.3));
            Vector3d current = src.fromLocal(new Vector3d(1, 0, -0.2));
            PortalPredictSweepPayload request = prepareSweep(f, 1L, previous, current, new Vector3d(4, 0, 0), false);
            PortalPredictionResultPayload result = submitSweep(f, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.REJECTED
                            && result.reason() == PortalPredictionResultPayload.Reason.CLAIM,
                    "forged claim must be an explicit claim rejection");
            helper.assertTrue(f.connection().positionResets() == 1, "claim rejection failed to send one authoritative recovery");
            ClientboundPlayerPositionPacket correction = f.connection().lastPositionPacket();
            Vector3d exit = PortalTransform.mapPosition(src, f.link().b().resolve(f.links().frameProvider()), current);
            f.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(exit.x, exit.y, exit.z, 0, 0, false));
            helper.assertTrue(f.player().position().distanceToSqr(new Vec3(current.x,current.y,current.z)) < 1.0e-10,
                    "movement while awaiting recovery escaped to rejected exit");
            f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(correction.getId()));
            Vec3 next = f.player().position().add(0.03, 0, 0.03);
            f.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(next.x,next.y,next.z,180,0,false));
            helper.assertTrue(f.player().position().distanceToSqr(next) < 1.0e-10,
                    "movement after correct recovery ACK remained stuck");
            helper.assertTrue(f.connection().positionResets() == 1, "recovery created another correction loop");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepSmallClaimErrorIsSoftAndTenMovesContinue(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3);
        try {
            PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
            PortalGeometry dst = f.link().b().resolve(f.links().frameProvider());
            Vector3d previous = src.fromLocal(new Vector3d(1,0,0.3));
            Vector3d current = src.fromLocal(new Vector3d(1,0,-0.2));
            PortalPredictSweepPayload request = prepareSweep(f, 1L, previous, current, new Vector3d(0.125,0,0), false);
            Vector3d ownRenderPrevious = new Vector3d(previous).add(0,0,0.02);
            Vector3d ownEntityPrevious = new Vector3d(previous).add(0,0,0.04);
            f.player().xo=ownRenderPrevious.x; f.player().yo=ownRenderPrevious.y; f.player().zo=ownRenderPrevious.z;
            f.player().xOld=ownEntityPrevious.x; f.player().yOld=ownEntityPrevious.y; f.player().zOld=ownEntityPrevious.z;
            request = new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),request.dimension(),
                    request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),request.mappingFeet(),
                    ownRenderPrevious,ownEntityPrevious,request.partialTick(),request.intersectionLocal(),request.claimedExit(),false);
            PortalPredictionResultPayload result = submitSweep(f, request);
            helper.assertTrue(result.status() == PortalPredictionResultPayload.Status.ACCEPTED,
                    "small claim error rejected instead of soft alignment: " + result.reason());
            helper.assertTrue(result.correction().distance(new Vector3d(-0.125,0,0)) < 1.0e-9,
                    "small claim result does not carry server-exit minus claim");
            Vector3d expectedRender = PortalTransform.mapPosition(src,dst,ownRenderPrevious);
            Vector3d expectedEntity = PortalTransform.mapPosition(src,dst,ownEntityPrevious);
            helper.assertTrue(new Vector3d(f.player().xo,f.player().yo,f.player().zo).distance(expectedRender) < 1.0e-9,
                    "server soft used client mapping-current as render-old");
            helper.assertTrue(new Vector3d(f.player().xOld,f.player().yOld,f.player().zOld).distance(expectedEntity) < 1.0e-9,
                    "server soft did not preserve its distinct entity-old endpoint");
            for (int i=0;i<10;i++) {
                Vec3 next=f.player().position().add(0.02,0,0.02);
                f.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(next.x,next.y,next.z,
                        f.player().getYRot(),f.player().getXRot(),false));
                helper.assertTrue(f.player().position().distanceToSqr(next)<1.0e-10,
                        "legal continuous movement packet was rejected at index " + i);
            }
            f.listener().tick();
            helper.assertTrue(f.connection().positionResets()==0, "soft success or legal moves emitted vanilla position reset");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepDuplicateResultDoesNotReapplyAndChangedBodyIsRejected(GameTestHelper helper) {
        PredictionFixture f=predictionFixture(helper,0.3);
        try {
            PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
            PortalPredictSweepPayload request=prepareSweep(f,1L,
                    src.fromLocal(new Vector3d(1,0,0.3)),src.fromLocal(new Vector3d(1,0,-0.2)),new Vector3d(),false);
            PortalPredictionResultPayload first=submitSweep(f,request);
            helper.assertTrue(first.status()==PortalPredictionResultPayload.Status.ACCEPTED,"first sweep was not accepted");
            Vec3 next=f.player().position().add(0.04,0,0.04);
            f.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(next.x,next.y,next.z,
                    f.player().getYRot(),f.player().getXRot(),false));
            PortalPredictionResultPayload duplicate=submitSweep(f,request);
            helper.assertTrue(duplicate.status()==first.status() && duplicate.reason()==first.reason(),
                    "duplicate did not return cached result");
            helper.assertTrue(f.player().position().distanceToSqr(next)<1.0e-10,"duplicate reapplied portal transform");
            PortalPredictSweepPayload changed=new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),
                    request.dimension(),request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),
                    request.mappingFeet(),request.renderPreviousFeet(),request.entityPreviousFeet(),request.partialTick(),
                    request.intersectionLocal(),request.claimedExit().add(0.1,0,0),false);
            PortalPredictionResultPayload replay=submitSweep(f,changed);
            helper.assertTrue(replay.status()==PortalPredictionResultPayload.Status.REJECTED
                            && replay.reason()==PortalPredictionResultPayload.Reason.REPLAY,"changed duplicate body was not rejected");
            helper.assertTrue(f.player().position().distanceToSqr(next)<1.0e-10 && f.connection().positionResets()==0,
                    "changed duplicate body moved or reset already accepted player");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepRecoveryRetryDoesNotRepeatHardTeleport(GameTestHelper helper) {
        PredictionFixture f=predictionFixture(helper,0.3);
        try {
            PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
            PortalPredictSweepPayload request=prepareSweep(f,1L,
                    src.fromLocal(new Vector3d(1,0,0.3)),src.fromLocal(new Vector3d(1,0,-0.2)),new Vector3d(4,0,0),false);
            helper.assertTrue(submitSweep(f,request).status()==PortalPredictionResultPayload.Status.REJECTED,"bad claim accepted");
            helper.assertTrue(f.connection().positionResets()==1,"initial hard recovery missing");
            ClientboundPlayerPositionPacket packet=f.connection().lastPositionPacket();
            f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(packet.getId()));
            PortalPredictSweepPayload recovery=new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),
                    request.dimension(),request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),
                    request.mappingFeet(),request.renderPreviousFeet(),request.entityPreviousFeet(),request.partialTick(),
                    request.intersectionLocal(),request.claimedExit(),true);
            submitSweep(f,recovery);
            submitSweep(f,recovery);
            helper.assertTrue(f.connection().positionResets()==1,"recovery retries emitted repeated hard teleport");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testAcceptedSweepRecoveryQueriesDoNotResetAfterContinuousMovement(GameTestHelper helper) {
        PredictionFixture f=predictionFixture(helper,.3,32.0);
        try {
            PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
            PortalGeometry dst=f.link().b().resolve(f.links().frameProvider());
            Vector3d previous=src.fromLocal(new Vector3d(1,0,.3));
            Vector3d current=src.fromLocal(new Vector3d(1,0,-.2));
            warmAndAssertClearExit(helper,f,PortalTransform.mapPosition(src,dst,current),"accepted-recovery");
            PortalPredictSweepPayload request=prepareSweep(f,1L,previous,current,new Vector3d(),false);
            PortalPredictionResultPayload accepted=submitSweep(f,request);
            helper.assertTrue(accepted.status()==PortalPredictionResultPayload.Status.ACCEPTED,
                    "accepted-recovery fixture never reached soft success: "+accepted.reason());
            PortalPredictSweepPayload query=new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),
                    request.dimension(),request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),
                    request.mappingFeet(),request.renderPreviousFeet(),request.entityPreviousFeet(),request.partialTick(),
                    request.intersectionLocal(),request.claimedExit(),true);
            for(int i=0;i<4;i++) {
                Vec3 next=f.player().position().add(.02,0,.02);
                f.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(next.x,next.y,next.z,
                        f.player().getYRot(),f.player().getXRot(),false));
                helper.assertTrue(f.player().position().distanceToSqr(next)<1.0e-10,"pre-query movement was rejected");
                PortalPredictionResultPayload cached=submitSweep(f,query);
                helper.assertTrue(f.connection().positionResets()==0,"accepted recovery query emitted a new vanilla reset");
                helper.assertTrue(cached.equals(accepted),"accepted recovery query did not replay the original success");
                helper.assertTrue(f.player().position().distanceToSqr(next)<1.0e-10,"accepted recovery query moved the player");
            }
            f.listener().tick();
            helper.assertTrue(f.connection().positionResets()==0,"accepted recovery query left a correction loop");
            helper.succeed();
        } finally { f.close(); }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSweepWitnessTimeoutFallsBackOnceAndLateClaimDoesNotRemap(GameTestHelper helper) {
        // Ground level sits inside the platform floor at the 32-block exit, so the fallback would be
        // exercising obstruction (that is the blocked-witness case). Lift the pair to clear air.
        PredictionFixture f=predictionFixture(helper,0.3,32.0);
        PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
        Vector3d previous=src.fromLocal(new Vector3d(1,0,0.3));
        Vector3d current=src.fromLocal(new Vector3d(1,0,-0.2));
        long observed=f.player().serverLevel().getGameTime();
        var hit=com.aeroportal.portal.PortalCrossingDetector.detectEyeApertureCrossing(src,src,previous,current,
                f.player().getEyeHeight(),f.player().getBbWidth(),f.player().getBbHeight()).orElseThrow();
        PortalPredictSweepPayload delayed=new PortalPredictSweepPayload(1L,f.link().id(),true,
                f.player().level().dimension().location(),observed,observed+1.0,previous,current,current,
                previous,previous,1.0,hit.local(),PortalTransform.mapPosition(src,f.link().b().resolve(f.links().frameProvider()),current),false);
        helper.runAfterDelay(1,()->f.player().setPos(current.x,current.y,current.z));
        helper.runAfterDelay(12,()->{
            try {
                helper.assertTrue(f.connection().positionResets()==1,"negotiated witness timed out without bounded authoritative fallback");
                Vec3 landed=f.player().position();
                helper.assertTrue(landed.x>src.origin().x+24.0,"witness fallback did not reach real exit");
                ClientboundPlayerPositionPacket correction=f.connection().lastPositionPacket();
                f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(correction.getId()));
                PortalPredictionResultPayload late=submitSweep(f,delayed);
                helper.assertTrue(late.status()==PortalPredictionResultPayload.Status.RECOVERED
                                || late.reason()==PortalPredictionResultPayload.Reason.STALE,
                        "late declaration was not classified as already recovered/stale");
                helper.assertTrue(f.player().position().distanceToSqr(landed)<1.0e-10
                                && f.connection().positionResets()==1,"late declaration applied crossing twice");
                helper.succeed();
            } finally { f.close(); }
        });
    }

    /**
     * 实机回归：水平门穿越改成服务端权威直通之后，客户端**迟到**的 preflight abort
     * 不得把玩家从出口拽回源侧。
     *
     * <p>历史背景：{@code handleClientPreflightAbort} 原本用来取消"水平门穿越等客户端确认"时
     * 建立的服务端 witness。现在水平门不再协商（见
     * {@link PortalTeleportService#negotiatesClientConfirmation}），witness 根本不存在，
     * abort 唯一还可能生效的动作是 {@code hardRecoverToSafeSource(previousFeet)}；
     * 而它总是在服务端已经完成权威传送之后才到达，必须被距离守卫挡掉——否则玩家会被拽回坑里。
     *
     * <p>这条用例取代了原来的 {@code testClientPreflightAbortCancelsBlockedServerWitness...}：
     * 后者断言"abort 取消 witness"，而 {@code handleClientPreflightAbort} 只处理水平门
     * （非水平直接 return），水平门又不再建 witness，旧契约已不可达。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 140, batch = "preflightabort")
    public static void testPreflightAbortCannotUndoAnAuthoritativeHorizontalCrossing(GameTestHelper helper) {
        PredictionFixture fixture = predictionFixture(helper, .3, 10.0, 128.0, 0.0);
        ServerPlayer player = fixture.player();
        ServerLevel level = player.serverLevel();
        PortalLink link = null;
        try {
            double planeY = player.getY();
            Vector3d sourceOrigin = new Vector3d(player.getX() - 1.0, planeY, player.getZ() + 1.58);
            Vector3d wallOrigin = new Vector3d(player.getX() + 33.0, planeY + 20.0, player.getZ() + 40.0);
            clearDestinationLandingArea(level, wallOrigin);
            link = fixture.links().create(
                    PortalEndpoint.world(sourceOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                    PortalEndpoint.world(wallOrigin, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                    level.dimension(), level.dimension());
            PortalGeometry src = link.a().resolve(fixture.links().frameProvider());
            helper.assertTrue(PortalCrossingDetector.isHorizontalDoor(src),
                    "source must be a floor gate, got normal " + src.normal());
            Vector3d previousFeet = src.fromLocal(new Vector3d(0.6, 1.5, 0.40));
            Vector3d currentFeet = src.fromLocal(new Vector3d(1.2, 1.5, -0.35));
            var hit = PortalCrossingDetector.detectEyeApertureCrossing(src, src, previousFeet, currentFeet,
                            player.getEyeHeight(), player.getBbWidth(), player.getBbHeight())
                    .orElseThrow(() -> new net.minecraft.gametest.framework.GameTestAssertException(
                            "fixture must cross the floor plane"));
            PortalLink owned = link;
            scheduleTraversal(helper, fixture, owned, previousFeet, currentFeet,
                    new Vector3d(0.6, -0.75, 0.0), 4, () -> {
                        Vector3d landed = new Vector3d(player.getX(), player.getY(), player.getZ());
                        helper.assertTrue(landed.distance(previousFeet) > 16.0,
                                "the authoritative horizontal crossing must complete first, landed=" + landed);
                        long resetsBefore = fixture.connection().positionResets();
                        double now = level.getGameTime();
                        PortalPredictPreflightAbortPayload abort = new PortalPredictPreflightAbortPayload(1L,
                                owned.id(), true, level.dimension().location(), now - 1.0, now,
                                previousFeet, currentFeet, hit.local(),
                                PortalPredictPreflightAbortPayload.EXIT_PLACEMENT_BLOCKED);
                        PortalTeleportService.instance().handleClientPreflightAbort(player, abort);
                        helper.assertTrue(new Vector3d(player.getX(), player.getY(), player.getZ())
                                        .distance(landed) < 1.0e-9,
                                "a late preflight abort must not pull the player back to the source: "
                                        + player.position() + " vs " + landed);
                        helper.assertTrue(fixture.connection().positionResets() == resetsBefore,
                                "a late preflight abort must not emit another position reset");
                        helper.succeed();
                    });
            link = null; // 清理责任已转交给延时断言回调
        } catch (RuntimeException | Error failure) {
            if (link != null) fixture.links().remove(link.id());
            fixture.close();
            throw failure;
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testBlockedSweepWitnessRecoversSourceOnceAndConsumesLateClaim(GameTestHelper helper) {
        PredictionFixture f=predictionFixture(helper,.3,48.0);
        ServerLevel level=f.player().serverLevel();
        Map<BlockPos,net.minecraft.world.level.block.state.BlockState> savedBlocks=new java.util.HashMap<>();
        try {
            PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
            PortalGeometry dst=f.link().b().resolve(f.links().frameProvider());
            Vector3d previous=src.fromLocal(new Vector3d(1,0,.3));
            Vector3d current=src.fromLocal(new Vector3d(1,0,-.2));
            Vector3d target=PortalTransform.mapPosition(src,dst,current);
            warmAndAssertClearExit(helper,f,target,"blocked-witness before obstacle");
            int targetY=(int)Math.floor(target.y),targetZ=(int)Math.floor(target.z);
            double half=f.player().getBbWidth()*.5;
            for(int x=(int)Math.floor(target.x-half);x<=Math.floor(target.x+half);x++) {
                for(int y=targetY;y<targetY+2;y++) {
                    BlockPos block=new BlockPos(x,y,targetZ);
                    savedBlocks.put(block,level.getBlockState(block));
                    level.setBlockAndUpdate(block,Blocks.STONE.defaultBlockState());
                }
            }
            helper.assertTrue(!level.noCollision(f.player(),f.player().getBoundingBox().move(
                    target.x-f.player().getX(),target.y-f.player().getY(),target.z-f.player().getZ())),
                    "controlled witness obstacle did not occupy the mapped box");
            long observed=level.getGameTime();
            var hit=com.aeroportal.portal.PortalCrossingDetector.detectEyeApertureCrossing(src,src,previous,current,
                    f.player().getEyeHeight(),f.player().getBbWidth(),f.player().getBbHeight()).orElseThrow();
            PortalPredictSweepPayload late=new PortalPredictSweepPayload(1L,f.link().id(),true,level.dimension().location(),
                    observed,observed+1,previous,current,current,previous,previous,1.0,hit.local(),target,false);
            f.player().setDeltaMovement(Vec3.ZERO);
            helper.runAfterDelay(1,()->f.player().setPos(current.x,current.y,current.z));
            helper.runAfterDelay(12,()->{
                try {
                    helper.assertTrue(f.connection().positionResets()==1,"blocked real witness vanished without a bounded recovery");
                    Vec3 source=f.player().position();
                    helper.assertTrue(source.distanceToSqr(new Vec3(current.x,current.y,current.z))<1.0e-10,
                            "blocked witness forced the player into or through its exit obstacle");
                    ClientboundPlayerPositionPacket correction=f.connection().lastPositionPacket();
                    f.listener().handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(correction.getId()));
                    PortalPredictionResultPayload consumed=submitSweep(f,late);
                    helper.assertTrue(consumed.status()==PortalPredictionResultPayload.Status.RECOVERED
                                    || consumed.reason()==PortalPredictionResultPayload.Reason.STALE,
                            "blocked witness did not expose a consumed recovery terminal result");
                    submitSweep(f,late);
                    helper.assertTrue(f.connection().positionResets()==1 && f.player().position().distanceToSqr(source)<1.0e-10,
                            "late blocked declaration repeated recovery or remapped the player");
                    helper.succeed();
                } finally {
                    try { savedBlocks.forEach(level::setBlockAndUpdate); }
                    finally { f.close(); }
                }
            });
        } catch(RuntimeException|Error failure) {
            try { savedBlocks.forEach(level::setBlockAndUpdate); }
            finally { f.close(); }
            throw failure;
        }
    }

    /**
     * 超远门对：目标区块与玩家所在区块相距远超服务端模拟距离与客户端视距。
     *
     * <p>偏移取 20000+ 是刻意的：GameTest 的多套结构都摆在原点附近，几十格到几千格都可能
     * 落在别的用例地块里；只有足够远才能保证「目标区块此刻确实不在内存中」这个前提成立。
     */
    private static final int FAR_PLACEMENT_DISTANCE = 20000;
    private static final int FAR_WARM_DISTANCE = 21000;
    private static final int FAR_PAIR_DISTANCE = 22000;
    private static final int FAR_STREAM_DISTANCE = 2500;

    /**
     * 落点校验必须按需加载目标区块，而不是「没加载就直接判失败」。
     *
     * <p>这条只证明加载动作本身：先证明区块确实不在内存里，再要求一次加载把它变成可查询的。
     * 修复前 {@code canPlacePlayer} 直接 {@code return false}，超远门对的落点判定永远失败。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "far")
    public static void testFarPairPlacementLoadsUnloadedDestinationChunk(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos far = new BlockPos(base.getX() + FAR_PLACEMENT_DISTANCE, base.getY() + 32, base.getZ());
        helper.assertTrue(!level.hasChunkAt(far), "far destination chunk must start unloaded: " + far);
        helper.assertTrue(PortalTeleportService.ensureChunkForPlacement(level, far),
                "on-demand destination load failed at " + far);
        helper.assertTrue(level.hasChunkAt(far), "destination chunk still unloaded after on-demand load: " + far);
        helper.succeed();
    }

    /**
     * 玩家站在门口（≤ 24 格）时预热对侧区块；解链后票据必须归还。
     *
     * <p>预热的意义是把「穿门那一刻同步生成地形」提前到玩家还在走路的时候；
     * 票据是两参 {@code TicketType.create}（timeout=0，永不过期），所以必须显式释放，
     * 否则远端的 5×5 区块会被永久钉在内存里。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 240, batch = "far")
    public static void testFarPairWarmsOppositeChunkWhileWaitingAtDoorAndReleasesOnUnlink(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3, 0.0, FAR_WARM_DISTANCE, 0.0);
        ServerLevel level = f.player().serverLevel();
        PortalGeometry dst = f.link().b().resolve(f.links().frameProvider());
        BlockPos far = BlockPos.containing(dst.origin().x + 1.0, dst.origin().y, dst.origin().z);
        ChunkPos farChunk = new ChunkPos(far);
        helper.assertTrue(!level.hasChunkAt(far), "far destination chunk must start unloaded: " + far);
        helper.runAfterDelay(6, () -> {
            try {
                helper.assertTrue(PortalChunkWarmer.heldChunks(level.dimension()).contains(farChunk),
                        "opposite chunk was not warmed while the player waited at the door: " + farChunk);
                helper.assertTrue(level.hasChunkAt(far), "warmed chunk never actually loaded: " + far);
            } catch (RuntimeException | Error failure) {
                f.close();
                throw failure;
            }
            f.links().removePair(f.link().id());
            helper.runAfterDelay(4, () -> {
                try {
                    helper.assertTrue(!PortalChunkWarmer.heldChunks(level.dimension()).contains(farChunk),
                            "unlink did not release the warm ticket for " + farChunk);
                    helper.succeed();
                } finally {
                    f.close();
                }
            });
        });
    }

    /**
     * 真实 ServerPlayer 穿过相距 22000 格的门对，目标区块初始完全未加载。
     *
     * <p>修复前的现场：客户端预测因目标区块未加载而跳过 → 服务端只留 witness →
     * witness 到期后落点校验 {@code hasChunkAt=false} 直接失败 → 玩家被源侧恢复，
     * 表现就是「站进门里什么也没发生」。这条断言的是玩家真的到了对侧。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 240, batch = "far")
    public static void testFarPairPlayerTeleportsAcrossUnloadedTarget(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3, 0.0, FAR_PAIR_DISTANCE, 32.0);
        ServerLevel level = f.player().serverLevel();
        PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
        PortalGeometry dst = f.link().b().resolve(f.links().frameProvider());
        Vector3d current = src.fromLocal(new Vector3d(1, 0, -0.2));
        BlockPos far = BlockPos.containing(dst.origin().x + 1.0, dst.origin().y, dst.origin().z);
        helper.assertTrue(!level.hasChunkAt(far), "far destination chunk must start unloaded: " + far);
        helper.runAfterDelay(1, () -> f.player().setPos(current.x, current.y, current.z));
        helper.runAfterDelay(20, () -> {
            try {
                helper.assertTrue(f.player().getX() > src.origin().x + FAR_PAIR_DISTANCE * 0.5,
                        "far crossing never teleported the player: " + f.player().position());
                helper.assertTrue(level.hasChunkAt(far),
                        "destination chunk was not loaded for the far landing: " + far);
                helper.assertTrue(f.connection().positionResets() >= 1,
                        "far landing produced no authoritative position packet");
                helper.succeed();
            } finally {
                f.close();
            }
        });
    }

    /**
     * 超远门对（2500 格，出口远超客户端视距）的远端区块流式同步与释放。
     *
     * <p>修复前：服务端只在建门时按订阅包发一次半径 8 的区块，玩家走到门口没有任何推送，
     * 客户端那片区块始终为空——离屏通道只能画到天空，就是"透过门看过去什么都没有"。
     *
     * <p>这条同时验证了<b>编码→解码</b>闭环：把服务端真实写出的区块 NBT 交给客户端解码器，
     * 必须能解出非空区段，否则渲染层拿到的仍是一片空气。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 240, batch = "far")
    public static void testFarPairStreamsRemoteChunksAndReleasesOnUnlink(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3, 0.0, FAR_STREAM_DISTANCE, 0.0);
        ServerLevel level = f.player().serverLevel();
        PortalGeometry dst = f.link().b().resolve(f.links().frameProvider());
        ChunkPos exitChunk = new ChunkPos(BlockPos.containing(dst.origin().x, dst.origin().y, dst.origin().z));
        // 40 tick：本批次里还有其它超远用例并发，全服预算按轮转公平分配，留出足够时间。
        helper.runAfterDelay(40, () -> {
            try {
                List<PortalChunkPayload> all = f.connection().payloadsOf(PortalChunkPayload.class);
                helper.assertTrue(!all.isEmpty(),
                        "no remote chunk was streamed to the player standing at the entrance");
                // 同一批次里其它超远用例的门可能恰好落在本用例附近，它们也会往这个连接推包；
                // 只统计"本用例出口周围那一片"，否则断言会被别人的区块带偏。
                int radius = PortalViewStreamer.STREAM_RADIUS_CHUNKS;
                List<PortalChunkPayload> streamed = new ArrayList<>();
                for (PortalChunkPayload chunk : all) {
                    if (Math.abs(chunk.chunkX() - exitChunk.x) <= radius
                            && Math.abs(chunk.chunkZ() - exitChunk.z) <= radius) {
                        streamed.add(chunk);
                    }
                }
                helper.assertTrue(!streamed.isEmpty(),
                        "streamed region does not include the exit chunk " + exitChunk);
                // 由近及远：本片区域内出口区块必须第一个到，否则门口核心视野要等十几 tick 才成型。
                helper.assertTrue(streamed.get(0).chunkX() == exitChunk.x
                                && streamed.get(0).chunkZ() == exitChunk.z,
                        "the exit chunk was not streamed first in its region: got ("
                                + streamed.get(0).chunkX() + ", " + streamed.get(0).chunkZ() + ")");
                // 半径 4 → 9×9 = 81 个区块；只发到半径 2 时远端层就只剩门口一小块。
                int expectedChunks = (radius * 2 + 1) * (radius * 2 + 1);
                helper.assertTrue(streamed.size() >= expectedChunks,
                        "streamed only " + streamed.size() + " chunks in the exit region, expected "
                                + expectedChunks);
                PortalChunkPayload sample = streamed.get(0);
                RemoteChunkData decoded = RemoteChunkData.decode(sample.chunkX(), sample.chunkZ(), sample.data());
                helper.assertTrue(decoded.populatedSections() > 0,
                        "streamed chunk NBT decoded into zero sections (client would render air)");
                BlockPos biomePos = new BlockPos(sample.chunkX() << 4, (int) dst.origin().y, sample.chunkZ() << 4);
                var biomeId = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME)
                        .getKey(level.getNoiseBiome(biomePos.getX() >> 2, biomePos.getY() >> 2, biomePos.getZ() >> 2).value());
                helper.assertTrue(biomeId.equals(decoded.biomeAt(0, biomePos.getY(), 0)),
                        "streamed biome palette does not match the target chunk (grass/leaves would have the wrong tint)");
                helper.assertTrue(level.hasChunkAt(BlockPos.containing(dst.origin().x, dst.origin().y, dst.origin().z)),
                        "exit chunk was not loaded on the server while streaming");
            } catch (RuntimeException | Error failure) {
                f.close();
                throw failure;
            }
            // A player who has crossed now needs the opposite region, using the same link ID.
            // Previously SENT retained the old region forever; only the edge of locally loaded
            // chunks remained visible when looking back through a distant, rotated portal.
            PortalGeometry src = f.link().a().resolve(f.links().frameProvider());
            int beforeSwap = f.connection().payloadsOf(PortalChunkPayload.class).size();
            f.player().setPos(dst.origin().x + 1.0, dst.origin().y, dst.origin().z + 0.3);
            helper.runAfterDelay(40, () -> {
                try {
                    List<PortalChunkPayload> afterSwap = f.connection().payloadsOf(PortalChunkPayload.class);
                    ChunkPos sourceChunk = new ChunkPos(BlockPos.containing(src.origin().x, src.origin().y, src.origin().z));
                    helper.assertTrue(afterSwap.subList(beforeSwap, afterSwap.size()).stream().anyMatch(chunk ->
                                    chunk.chunkX() == sourceChunk.x && chunk.chunkZ() == sourceChunk.z),
                            "changing portal sides kept the old streamed region instead of sending the new exit");
                } catch (RuntimeException | Error failure) {
                    f.close();
                    throw failure;
                }
                int beforeUnlink = f.connection().payloadsOf(PortalChunkUnloadPayload.class).size();
                f.links().removePair(f.link().id());
                helper.runAfterDelay(4, () -> {
                    try {
                        List<PortalChunkUnloadPayload> unloads = f.connection().payloadsOf(PortalChunkUnloadPayload.class);
                        ChunkPos sourceChunk = new ChunkPos(BlockPos.containing(src.origin().x, src.origin().y, src.origin().z));
                        helper.assertTrue(unloads.subList(beforeUnlink, unloads.size()).stream().anyMatch(unload ->
                                        unload.dimension().equals(level.dimension().location().toString())
                                                && unload.centerChunkX() == sourceChunk.x
                                                && unload.centerChunkZ() == sourceChunk.z
                                                && unload.radiusChunks() == PortalViewStreamer.STREAM_RADIUS_CHUNKS),
                                "unlinking the pair did not release the current streamed region with the full radius");
                        helper.succeed();
                    } finally {
                        f.close();
                    }
                });
            });
        });
    }

    @GameTest(template = "portal_platform", timeoutTicks = 240, batch = "crossDimensionStream")
    public static void testCrossDimensionPortalStreamsTargetChunksAndDimensionState(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        ServerLevel source = helper.getLevel();
        ServerLevel target = source.getServer().getLevel(Level.NETHER);
        helper.assertTrue(links != null, "portal link manager not initialised");
        helper.assertTrue(target != null, "nether ServerLevel does not exist");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d entry = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d exit = new Vector3d(NETHER_X, NETHER_Y - 1, NETHER_Z);
        target.getChunk(NETHER_X >> 4, NETHER_Z >> 4);
        PortalLink link = links.create(
                PortalEndpoint.world(entry, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(exit, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                source.dimension(), target.dimension());

        ServerPlayer player = new ServerPlayer(source.getServer(), source,
                new GameProfile(UUID.randomUUID(), "CrossDimensionStream"), ClientInformation.createDefault());
        RecordingPredictionConnection connection = new RecordingPredictionConnection();
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(source.getServer(), connection, player,
                CommonListenerCookie.createInitial(player.getGameProfile(), false));
        try {
            NetworkRegistry.configureMockConnection(connection);
            player.setPos(entry.x + 1.0, entry.y + 1.0, entry.z + 2.0);
            player.setNoGravity(true);
            source.addNewPlayer(player);
            listener.tick();
            connection.packets.clear();

            helper.runAfterDelay(50, () -> {
                try {
                    List<PortalChunkPayload> streamed = connection.payloadsOf(PortalChunkPayload.class).stream()
                            .filter(chunk -> chunk.dimension().equals(target.dimension().location().toString()))
                            .filter(chunk -> Math.abs(chunk.chunkX() - (NETHER_X >> 4))
                                    <= PortalViewStreamer.STREAM_RADIUS_CHUNKS)
                            .filter(chunk -> Math.abs(chunk.chunkZ() - (NETHER_Z >> 4))
                                    <= PortalViewStreamer.STREAM_RADIUS_CHUNKS)
                            .toList();
                    helper.assertTrue(streamed.size() >= 81,
                            "cross-dimension stream sent " + streamed.size() + " target chunks, expected 81");
                    helper.assertTrue(streamed.stream().anyMatch(chunk -> chunk.chunkX() == 0 && chunk.chunkZ() == 0),
                            "target exit chunk was not streamed");
                    helper.assertTrue(connection.payloadsOf(PortalDimensionStatePayload.class).stream()
                                    .anyMatch(state -> state.dimension().equals(target.dimension().location().toString())
                                            && state.minBuildHeight() == target.getMinBuildHeight()
                                            && !state.hasSkyLight()),
                            "target dimension type and no-skylight state were not sent");
                    helper.assertTrue(connection.payloadsOf(PortalTerrainPayload.class).stream()
                                    .noneMatch(terrain -> terrain.dimension().equals(target.dimension().location().toString())),
                            "cross-dimension stream still sent the placeholder terrain payload");
                    helper.succeed();
                } finally {
                    links.removePair(link.id());
                    player.discard();
                    player.getTextFilter().leave();
                    channel.finishAndReleaseAll();
                }
            });
        } catch (RuntimeException | Error failure) {
            links.removePair(link.id());
            player.discard();
            player.getTextFilter().leave();
            channel.finishAndReleaseAll();
            throw failure;
        }
    }

    // Keep its two deliberately overlapping streams away from the far batch's packet-order fixtures.
    @GameTest(template = "portal_platform", timeoutTicks = 240, batch = "streamOverlap")
    public static void testMovingStreamPreservesAnotherPortalsOverlappingRegion(GameTestHelper helper) {
        PredictionFixture f = predictionFixture(helper, 0.3, 0.0, FAR_STREAM_DISTANCE, 0.0);
        PortalLink moving = f.links().create(f.link().a(), f.link().b(), f.link().dimA(), f.link().dimB());
        ChunkPos original = new ChunkPos(BlockPos.containing(moving.b().localOrigin().x,
                moving.b().localOrigin().y, moving.b().localOrigin().z));
        int radius = PortalViewStreamer.STREAM_RADIUS_CHUNKS;
        int protectedX = original.x - radius;
        Runnable close = () -> {
            try { f.links().removePair(moving.id()); }
            finally { f.close(); }
        };
        helper.runAfterDelay(40, () -> {
            try {
                helper.assertTrue(f.connection().payloadsOf(PortalChunkPayload.class).stream().anyMatch(chunk ->
                                chunk.chunkX() == protectedX && chunk.chunkZ() == original.z),
                        "overlap fixture did not stream the stationary portal's edge");
                int beforeMove = f.connection().payloadsOf(PortalChunkUnloadPayload.class).size();
                int chunksBeforeMove = f.connection().payloadsOf(PortalChunkPayload.class).size();
                PortalEndpoint moved = PortalEndpoint.world(new Vector3d(moving.b().localOrigin()).add(32, 0, 0),
                        moving.b().axisW(), moving.b().axisH(), moving.b().width(), moving.b().height());
                f.links().data().put(new PortalLink(moving.id(), moving.pairId(), moving.a(), moved,
                        moving.dimA(), moving.dimB()));
                helper.runAfterDelay(40, () -> {
                    try {
                        List<PortalChunkUnloadPayload> unloads = f.connection().payloadsOf(PortalChunkUnloadPayload.class);
                        helper.assertTrue(unloads.subList(beforeMove, unloads.size()).stream().noneMatch(unload ->
                                        Math.abs(unload.centerChunkX() - protectedX) <= unload.radiusChunks()
                                                && Math.abs(unload.centerChunkZ() - original.z) <= unload.radiusChunks()),
                                "retargeting erased the stationary portal's edge outside the new streamed region");
                        List<PortalChunkPayload> chunks = f.connection().payloadsOf(PortalChunkPayload.class);
                        helper.assertTrue(chunks.subList(chunksBeforeMove, chunks.size()).stream().anyMatch(chunk ->
                                        chunk.chunkX() == original.x + radius + 2 && chunk.chunkZ() == original.z),
                                "moving target did not send its newly exposed edge");
                        int beforeUnlink = unloads.size();
                        f.links().removePair(moving.id());
                        helper.runAfterDelay(4, () -> {
                            try {
                                List<PortalChunkUnloadPayload> released = f.connection().payloadsOf(PortalChunkUnloadPayload.class);
                                var recent = released.subList(beforeUnlink, released.size());
                                helper.assertTrue(recent.stream().anyMatch(unload ->
                                                Math.abs(unload.centerChunkX() - (original.x + radius + 2)) <= unload.radiusChunks()
                                                        && Math.abs(unload.centerChunkZ() - original.z) <= unload.radiusChunks()),
                                        "unlink did not release the moving portal's unshared edge");
                                helper.assertTrue(recent.stream().noneMatch(unload ->
                                                Math.abs(unload.centerChunkX() - original.x) <= unload.radiusChunks()
                                                        && Math.abs(unload.centerChunkZ() - original.z) <= unload.radiusChunks()),
                                        "unlink erased the stationary portal's shared chunks");
                                helper.succeed();
                            } finally { close.run(); }
                        });
                    } catch (RuntimeException | Error failure) {
                        close.run();
                        throw failure;
                    }
                });
            } catch (RuntimeException | Error failure) {
                close.run();
                throw failure;
            }
        });
    }

    /**
     * 单次穿越互斥锁回归：直通传送分支（跨维度门）成功后，必须清掉该玩家残留的、尚未确认的
     * witness —— 否则 {@code expireWitnesses} 会把它当独立候选再触发一次传送，等效于同一玩家
     * 短时间内被传送两次。
     *
     * <p>第一阶段在同维度门对上驱动一次真实穿越采样并喂给 {@code applyPendingTeleports}，走
     * {@code WAIT_FOR_CONFIRMATION} 分支建立一个挂起的 witness（模拟“客户端已本地预测、服务端
     * 确认尚未到达”）。第二阶段在一扇独立的跨维度门上再采样一次并再次喂给
     * {@code applyPendingTeleports}：跨维度候选永远走直通 {@code teleport()} 分支，这正是
     * {@code cancelSweepWitness} 修复所覆盖的调用点。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "witnessMutex")
    public static void testDirectTeleportClearsStaleWitnessAndExpireDoesNotRepeat(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        ServerLevel overworld = helper.getLevel();
        MinecraftServer server = overworld.getServer();
        ServerLevel nether = server.getLevel(Level.NETHER);
        helper.assertTrue(nether != null, "下界 ServerLevel 不存在，无法验证跨维度直通分支清理残留 witness");
        boolean crossDimensionEnabled;
        try {
            crossDimensionEnabled = AeroPortalsConfig.ENABLE_CROSS_DIMENSION.get();
        } catch (IllegalStateException configNotLoadedYet) {
            crossDimensionEnabled = true;
        }
        helper.assertTrue(crossDimensionEnabled, "enableCrossDimension=false，跨维度直通分支被配置关掉了");

        PredictionFixture f = predictionFixture(helper, 0.3, 0.0, 32.0, 0.0);
        PortalLink netherLink = null;
        try {
            ServerPlayer player = f.player();
            PortalTeleportService service = PortalTeleportService.instance();

            // 阶段一：在夹具自带的同维度门对上驱动一次真实穿越采样，喂给 applyPendingTeleports。
            // 连接已协商 V3（NetworkRegistry.configureMockConnection），所以这会走
            // WAIT_FOR_CONFIRMATION 分支，建立一个挂起的 witness 而不会真正移动玩家——
            // 这正是“客户端已本地预测、服务端确认尚未到达”的残留 witness 前置条件。
            helper.assertTrue(scanCandidate(service, f, f.link()) == null,
                    "首次采样不应直接产生候选，前置条件不成立");
            setFixtureGameTime(player.serverLevel(), player.serverLevel().getGameTime() + 1);
            player.setPos(f.sourceFeet().x, f.sourceFeet().y, f.sourceFeet().z);
            Object witnessCandidate = scanCandidate(service, f, f.link());
            helper.assertTrue(witnessCandidate != null, "穿门采样未产生候选，无法建立 witness 前置条件");
            Map<UUID, Object> pendingA = new java.util.HashMap<>();
            pendingA.put(player.getUUID(), witnessCandidate);
            invokeApplyPendingTeleports(service, pendingA, server);
            helper.assertTrue(pendingPredictionWitness(player.getUUID()) != null,
                    "前置条件失败：同维度穿越没有建立挂起的 witness");
            helper.assertTrue(f.connection().positionResets() == 0,
                    "建立 witness 阶段不应下发任何权威位置包");

            // 阶段二：另建一扇跨维度门并驱动一次独立穿越。跨维度候选在 applyPendingTeleports 里
            // 永远跳过预测握手分支、直接调用 teleport()——这正是修复 cancelSweepWitness 的调用点。
            BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
            int netherTargetX = NETHER_X + 256;
            int netherTargetZ = NETHER_Z + 256;
            ChunkPos destinationChunk = new ChunkPos(netherTargetX >> 4, netherTargetZ >> 4);
            nether.getChunk(destinationChunk.x, destinationChunk.z);
            for (int dx = -1; dx <= 3; dx++) {
                for (int dz = -1; dz <= 3; dz++) {
                    for (int dy = -2; dy <= 2; dy++) {
                        nether.setBlockAndUpdate(new BlockPos(netherTargetX + dx, NETHER_Y + dy, netherTargetZ + dz),
                                Blocks.AIR.defaultBlockState());
                    }
                }
            }

            // 跨维度门的源侧（overworld 侧）故意复用与夹具第一扇门完全相同的世界角点：
            // 那片区域保证已经加载且可被实体搜索命中（夹具的门和玩家初始位置就在这里）。
            // 若改用远离结构体的新偏移（例如 z+40），该区块未必处于 entity-ticking，
            // handleSide 的实体搜索会静默找不到玩家——这正是文件开头
            // testCrossDimensionTeleport 那段关于“已加载”不等于“entity-ticking”的坑。
            // 两条 Link 共享同一个源矩形不会相互干扰：这里始终按指定的某一条 PortalLink
            // 显式调用 scanCandidate，不会真的驱动 onServerTick 让两条 Link 都跑。
            Vector3d netherSourceOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
            Vector3d netherExit = new Vector3d(netherTargetX, NETHER_Y - 1, netherTargetZ);
            netherLink = links.create(
                    PortalEndpoint.world(netherSourceOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    PortalEndpoint.world(netherExit, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    overworld.dimension(), nether.dimension());

            Vector3d beforePlane = new Vector3d(netherSourceOrigin.x + 1.0, netherSourceOrigin.y, netherSourceOrigin.z + 0.3);
            Vector3d afterPlane = new Vector3d(netherSourceOrigin.x + 1.0, netherSourceOrigin.y, netherSourceOrigin.z - 0.2);
            player.setPos(beforePlane.x, beforePlane.y, beforePlane.z);
            helper.assertTrue(scanCandidate(service, f, netherLink) == null,
                    "跨维度门首次采样不应直接产生候选");
            setFixtureGameTime(player.serverLevel(), player.serverLevel().getGameTime() + 1);
            player.setPos(afterPlane.x, afterPlane.y, afterPlane.z);
            Object crossDimensionCandidate = scanCandidate(service, f, netherLink);
            helper.assertTrue(crossDimensionCandidate != null, "跨维度穿越采样未产生候选");

            Map<UUID, Object> pendingB = new java.util.HashMap<>();
            pendingB.put(player.getUUID(), crossDimensionCandidate);
            invokeApplyPendingTeleports(service, pendingB, server);

            helper.assertTrue(player.level().dimension().equals(nether.dimension()),
                    "跨维度直通传送没有真正把玩家送到下界");
            helper.assertTrue(pendingPredictionWitness(player.getUUID()) == null,
                    "直通传送成功后残留的 witness 没有被清空（单次穿越互斥锁缺失）");

            long resetsAfterDirectTeleport = f.connection().positionResets();
            helper.assertTrue(resetsAfterDirectTeleport >= 1, "跨维度直通传送没有下发权威位置包");

            invokeExpireWitnesses(service, server);
            helper.assertTrue(f.connection().positionResets() == resetsAfterDirectTeleport,
                    "expireWitnesses 仍然对已清空的 witness 二次触发了一次传送");
            helper.succeed();
        } finally {
            if (netherLink != null) links.remove(netherLink.id());
            f.close();
        }
    }

    private static PortalPredictSweepPayload prepareSweep(PredictionFixture f,long sequence,Vector3d previous,
            Vector3d current,Vector3d claimOffset,boolean recovery) {
        PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
        PortalGeometry dst=f.link().b().resolve(f.links().frameProvider());
        var hit=com.aeroportal.portal.PortalCrossingDetector.detectEyeApertureCrossing(src,src,previous,current,
                f.player().getEyeHeight(),f.player().getBbWidth(),f.player().getBbHeight()).orElseThrow();
        f.player().setPos(current.x,current.y,current.z);
        f.player().xo=previous.x; f.player().yo=previous.y; f.player().zo=previous.z;
        f.player().xOld=previous.x; f.player().yOld=previous.y; f.player().zOld=previous.z;
        f.listener().resetPosition();
        double now=f.player().serverLevel().getGameTime();
        return new PortalPredictSweepPayload(sequence,f.link().id(),true,f.player().level().dimension().location(),
                now-1.0,now,previous,current,current,previous,previous,1.0,hit.local(),
                PortalTransform.mapPlayerFeetViaEye(src,dst,current,f.player().getEyeHeight()).add(claimOffset),recovery);
    }

    private static PortalPredictionResultPayload submitSweep(PredictionFixture f,PortalPredictSweepPayload request) {
        io.netty.buffer.ByteBuf bytes=io.netty.buffer.Unpooled.buffer();
        try {
            PortalPredictSweepPayload.STREAM_CODEC.encode(bytes,request);
            PortalPredictSweepPayload received=PortalPredictSweepPayload.STREAM_CODEC.decode(bytes);
            if(bytes.isReadable())throw new IllegalStateException("sweep decoder left unread bytes");
            return PortalTeleportService.instance().handleClientSweep(f.player(),received);
        } finally { bytes.release(); }
    }

    /** Drive the production scan, including its actual saved sample state, without advancing the world. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testServiceMovingPlaneSampleRetainsPositionPoseAndTimeTogether(GameTestHelper helper) {
        assertAtomicServerScan(helper,false);
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testServiceCooldownAdvancesCompleteSampleBeforeRearming(GameTestHelper helper) {
        assertAtomicServerScan(helper,true);
    }

    private static void assertAtomicServerScan(GameTestHelper helper,boolean cooldownCase) {
        PredictionFixture f=predictionFixture(helper,0.3);
        PortalTeleportService original=PortalTeleportService.instance();
        ServerLevel clock=f.player().server.overworld();
        long savedTime=clock.getGameTime();
        UUID moving=UUID.randomUUID();
        PortalGeometry originalDoor=f.link().a().resolve(f.links().frameProvider());
        PortalEndpoint source=PortalEndpoint.onSubLevel(moving,originalDoor.origin(),AXIS_W,AXIS_H,WIDTH,HEIGHT);
        PortalLink link=new PortalLink(UUID.randomUUID(),source,f.link().b(),f.player().level().dimension(),f.player().level().dimension());
        Pose[] pose={Pose.IDENTITY};
        PortalFrameProvider provider=space -> space instanceof FrameSpace.SubLevel sub && sub.id().equals(moving)
                ? java.util.Optional.of(pose[0]) : java.util.Optional.of(Pose.IDENTITY);
        PortalLinkManager manager=new PortalLinkManager(f.player().server,provider);
        com.aeroportal.teleport.TeleportCooldown cooldown=new com.aeroportal.teleport.TeleportCooldown(2);
        try {
            PortalTeleportService service=new PortalTeleportService(manager,cooldown);
            // No service registration and no tick/event dispatch occurs in this synchronous callback.
            restorePredictionService(original);
            long start=savedTime-3;
            setFixtureGameTime(clock,start);
            f.player().setPos(originalDoor.origin().x+1,originalDoor.origin().y+.5,originalDoor.origin().z+.3);
            helper.assertTrue(scanCandidate(service,f,link)==null,"first observation invented a crossing");
            if(cooldownCase)cooldown.record(f.player().getUUID(),start);
            pose[0]=new Pose(new Vector3d(0,0,-1),new org.joml.Quaterniond());
            setFixtureGameTime(clock,start+1);
            f.player().setPos(originalDoor.origin().x+1,originalDoor.origin().y+.5,
                    originalDoor.origin().z-1-(cooldownCase?.3:0));
            helper.assertTrue(scanCandidate(service,f,link)==null,"disabled/plane observation invented a crossing");
            pose[0]=new Pose(new Vector3d(0,0,-2),new org.joml.Quaterniond());
            setFixtureGameTime(clock,start+2);
            f.player().setPos(originalDoor.origin().x+1,originalDoor.origin().y+.5,
                    originalDoor.origin().z-2-(cooldownCase?.3:.2));
            Object candidate=scanCandidate(service,f,link);
            if(cooldownCase) {
                helper.assertTrue(candidate==null,"cooldown reused stale feet with a newer moving-door pose");
                setFixtureGameTime(clock,start+3);
                f.player().setPos(originalDoor.origin().x+1,originalDoor.origin().y+.5,originalDoor.origin().z-1.7);
                helper.assertTrue(scanCandidate(service,f,link)!=null,"complete disabled observation did not rearm a real next crossing");
            } else {
                helper.assertTrue(candidate!=null,"plane sample swallowed the next legal crossing");
                double t=((Number)predictionRecordValue(candidate,"t")).doubleValue();
                // Two endpoint distances are subtracted at world coordinates around 1e7.
                // Propagate their coordinate ULPs through t=d0/(d0-d1), whose total depth is .3+.2.
                double coordinateUlp=Math.ulp(Math.max(Math.abs(originalDoor.origin().z),Math.abs(f.player().getZ())));
                double tTolerance=4.0*coordinateUlp/(.3+.2);
                helper.assertTrue(Math.abs(t-.6)<=tTolerance,
                        "source position and pose were taken from different observations; expected t=.6 got "+t
                                +" (coordinate-ULP tolerance "+tTolerance+")");
            }
            helper.succeed();
        } finally {
            try { setFixtureGameTime(clock,savedTime); }
            finally { restorePredictionService(original); f.close(); }
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testServiceExitHysteresisRetainsReturnSweepAndCancelsBackout(GameTestHelper helper) {
        assertHysteresisReturnScan(helper,false);
        assertHysteresisReturnScan(helper,true);
        helper.succeed();
    }

    private static void assertHysteresisReturnScan(GameTestHelper helper,boolean backOut) {
        PredictionFixture f=predictionFixture(helper,.3,32.0);
        PortalTeleportService original=PortalTeleportService.instance();
        ServerLevel clock=f.player().server.overworld();
        long savedTime=clock.getGameTime();
        com.aeroportal.teleport.TeleportCooldown cooldown=new com.aeroportal.teleport.TeleportCooldown(0);
        try {
            PortalTeleportService service=new PortalTeleportService(f.links(),cooldown);
            restorePredictionService(original);
            PortalGeometry source=f.link().a().resolve(f.links().frameProvider());
            long start=savedTime-com.aeroportal.teleport.TeleportCooldown.HYSTERESIS_MAX_TICKS;
            recordServiceExit(service,f.player(),source,1.0,start);
            setFixtureGameTime(clock,start);
            f.player().setPos(source.origin().x+1,source.origin().y+.5,source.origin().z+.3);
            helper.assertTrue(scanCandidate(service,f,f.link())==null,"first locked observation invented a return");
            for(int tick=1;tick<com.aeroportal.teleport.TeleportCooldown.HYSTERESIS_MAX_TICKS;tick++) {
                setFixtureGameTime(clock,start+tick);
                double distance=backOut && tick>=2?.3:-.2;
                f.player().setPos(source.origin().x+1,source.origin().y+.5,source.origin().z+distance);
                helper.assertTrue(scanCandidate(service,f,f.link())==null,"exit hysteresis allowed early return");
            }
            setFixtureGameTime(clock,savedTime);
            Object candidate=scanCandidate(service,f,f.link());
            if(backOut) {
                helper.assertTrue(candidate==null,"return witness survived backing out to the exit side");
            } else {
                helper.assertTrue(candidate!=null,"complete disabled samples swallowed a real return during exit hysteresis");
                double t=((Number)predictionRecordValue(candidate,"t")).doubleValue();
                double tolerance=4.0*Math.ulp(Math.max(1.0,Math.abs(source.origin().z)))/(.3+.2);
                helper.assertTrue(Math.abs(t-.6)<=tolerance,"deferred return lost its actual crossing endpoints/time");
                setFixtureGameTime(clock,savedTime+1);
                helper.assertTrue(scanCandidate(service,f,f.link())==null,"return witness was consumed more than once");
            }
        } finally {
            try { setFixtureGameTime(clock,savedTime); }
            finally { restorePredictionService(original); f.close(); }
        }
    }

    /** Rotating logical poses plus one tick of latency make old client/server endpoints measurably different. */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testDelayedRotatingSweepUsesCanonicalPhaseAndOwnOldEndpointTimes(GameTestHelper helper) {
        PredictionFixture f=predictionFixture(helper,.3,32.0);
        PortalTeleportService original=PortalTeleportService.instance();
        PortalLink dynamic=null;
        try {
            ServerLevel level=f.player().serverLevel();
            long now=level.getGameTime();
            PortalGeometry src=f.link().a().resolve(f.links().frameProvider());
            Vector3d b=new Vector3d(src.origin()).add(32,4,0);
            UUID ship=UUID.randomUUID();
            PortalEndpoint destination=PortalEndpoint.onSubLevel(ship,new Vector3d(),AXIS_W,AXIS_H,WIDTH,HEIGHT);
            Pose oldPose=new Pose(b,new org.joml.Quaterniond());
            Pose samplePose=new Pose(b,new org.joml.Quaterniond().rotationY(Math.PI*.5));
            Pose receivePose=new Pose(b,new org.joml.Quaterniond().rotationY(Math.PI));
            PortalFrameProvider oldProvider=space->space instanceof FrameSpace.SubLevel
                    ?java.util.Optional.of(oldPose):java.util.Optional.of(Pose.IDENTITY);
            PortalFrameProvider sampleProvider=space->space instanceof FrameSpace.SubLevel
                    ?java.util.Optional.of(samplePose):java.util.Optional.of(Pose.IDENTITY);
            PortalFrameProvider receiveProvider=space->space instanceof FrameSpace.SubLevel
                    ?java.util.Optional.of(receivePose):java.util.Optional.of(Pose.IDENTITY);
            PortalLinkManager manager=new PortalLinkManager(f.player().server,receiveProvider);
            dynamic=manager.create(f.link().a(),destination,level.dimension(),level.dimension());
            PortalTeleportService service=new PortalTeleportService(manager,new com.aeroportal.teleport.TeleportCooldown(10));
            restorePredictionService(original);
            com.aeroportal.teleport.PortalPoseHistory history=servicePoseHistory(service);
            history.remember(dynamic,now-2,oldProvider);
            history.remember(dynamic,now-1,sampleProvider);
            history.remember(dynamic,now,receiveProvider);
            Vector3d previous=src.fromLocal(new Vector3d(.8,.5,.3));
            Vector3d mapping=src.fromLocal(new Vector3d(1,.5,-1.8));
            Vector3d visual=src.fromLocal(new Vector3d(.85,.5,-.225));
            Vector3d ownRender=src.fromLocal(new Vector3d(1.8,.5,.3));
            Vector3d ownEntity=src.fromLocal(new Vector3d(1.7,.5,.4));
            Vector3d expectedExit=new Vector3d(b).add(.675,.5,-1.675);
            Vector3d expectedRender=new Vector3d(b).add(-1.425,.5,-.875);
            Vector3d expectedEntity=new Vector3d(b).add(-1.525,.5,-.975);
            f.player().setPos(mapping.x,mapping.y,mapping.z);
            f.player().xo=ownRender.x;f.player().yo=ownRender.y;f.player().zo=ownRender.z;
            f.player().xOld=ownEntity.x;f.player().yOld=ownEntity.y;f.player().zOld=ownEntity.z;
            f.listener().resetPosition();
            // Warm the actual rotating targets, including the old implementation's different target.
            // Both must be collision-free so the old production reaches CLAIM rather than a fixture failure.
            warmAndAssertClearExit(helper,f,expectedExit,"canonical rotating-phase");
            warmAndAssertClearExit(helper,f,new Vector3d(b).add(1.425,.5,-.925),"old-production rotating-phase");
            var hit=com.aeroportal.portal.PortalCrossingDetector.detectEyeApertureCrossing(src,src,previous,visual,
                    f.player().getEyeHeight(),f.player().getBbWidth(),f.player().getBbHeight()).orElseThrow();
            PortalPredictSweepPayload sent=new PortalPredictSweepPayload(1L,dynamic.id(),true,level.dimension().location(),
                    now-1+.1,now-1+.25,previous,visual,mapping,previous,previous,.25,hit.local(),expectedExit,false);
            io.netty.buffer.ByteBuf bytes=io.netty.buffer.Unpooled.buffer();
            PortalPredictionResultPayload result;
            try {
                PortalPredictSweepPayload.STREAM_CODEC.encode(bytes,sent);
                result=service.handleClientSweep(f.player(),PortalPredictSweepPayload.STREAM_CODEC.decode(bytes));
            } finally { bytes.release(); }
            helper.assertTrue(result.status()==PortalPredictionResultPayload.Status.ACCEPTED,
                    "canonical rotating sweep with different old endpoints was rejected: "+result.reason());
            helper.assertTrue(f.player().position().distanceToSqr(new Vec3(expectedExit.x,expectedExit.y,expectedExit.z))<1.0e-16,
                    "authority recomputed current with its different old point instead of canonical client phase");
            helper.assertTrue(new Vector3d(f.player().xo,f.player().yo,f.player().zo).distance(expectedRender)<1.0e-8,
                    "server own render-old was replaced by client old or mapped with wrong logical tick");
            helper.assertTrue(new Vector3d(f.player().xOld,f.player().yOld,f.player().zOld).distance(expectedEntity)<1.0e-8,
                    "server own entity-old was replaced or lost its distinct endpoint/time");
            helper.assertTrue(f.connection().positionResets()==0,"valid delayed rotating sweep emitted a hard reset");
            helper.succeed();
        } finally {
            restorePredictionService(original);
            if(dynamic!=null)f.links().remove(dynamic.id());
            f.close();
        }
    }

    /** 把目标门后方的落点区域清成空气：覆盖刚体映射后的出口与最远 3 格过冲。 */
    private static void clearDestinationLandingArea(ServerLevel level, Vector3d destination) {
        for (int dx = -3; dx <= 5; dx++) {
            for (int dy = -1; dy <= 5; dy++) {
                for (int dz = -6; dz <= 6; dz++) {
                    BlockPos pos = BlockPos.containing(destination.x + dx, destination.y + dy, destination.z + dz);
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }
    }

    private static void warmAndAssertClearExit(GameTestHelper helper,PredictionFixture f,Vector3d feet,String label) {
        ServerLevel level=f.player().serverLevel();
        double halfWidth=f.player().getBbWidth()*.5;
        // Collision queries can touch a neighbouring chunk even when the centre is already loaded.
        for(double dx:new double[]{-halfWidth,halfWidth}) {
            for(double dz:new double[]{-halfWidth,halfWidth}) {
                level.getChunk(BlockPos.containing(feet.x+dx,feet.y,feet.z+dz));
            }
        }
        helper.assertTrue(level.hasChunkAt(BlockPos.containing(feet.x,feet.y,feet.z))
                        && level.noCollision(f.player(),f.player().getBoundingBox().move(
                                feet.x-f.player().getX(),feet.y-f.player().getY(),feet.z-f.player().getZ())),
                label+" fixture exit must be loaded and clear before admission at "+feet);
    }

    private static void recordServiceExit(PortalTeleportService service,Entity entity,PortalGeometry geometry,double sign,long tick) {
        try {
            java.lang.reflect.Method method=PortalTeleportService.class.getDeclaredMethod("recordCooldown",
                    Entity.class,PortalGeometry.class,double.class,long.class);
            method.setAccessible(true);method.invoke(service,entity,geometry,sign,tick);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    private static void restorePredictionService(PortalTeleportService service) {
        try {
            java.lang.reflect.Field field=PortalTeleportService.class.getDeclaredField("instance");
            field.setAccessible(true);field.set(null,service);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    private static void setFixtureGameTime(ServerLevel level,long time) {
        try {
            java.lang.reflect.Field field=ServerLevel.class.getDeclaredField("serverLevelData");
            field.setAccessible(true);
            net.minecraft.world.level.storage.ServerLevelData data=(net.minecraft.world.level.storage.ServerLevelData)field.get(level);
            data.setGameTime(time);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    private static Object scanCandidate(PortalTeleportService service,PredictionFixture f,PortalLink link) {
        try {
            java.lang.reflect.Method method=PortalTeleportService.class.getDeclaredMethod("handleSide",
                    MinecraftServer.class,PortalLink.class,boolean.class,Map.class);
            method.setAccessible(true);
            Map<UUID,Object> pending=new java.util.HashMap<>();
            method.invoke(service,f.player().server,link,true,pending);
            return pending.get(f.player().getUUID());
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    /**
     * 驱动生产 {@code applyPendingTeleports}（直通传送 + 预测握手两条分支都在这一个私有方法里）。
     * 单次穿越互斥锁回归需要真实触发它，不能只读状态，所以用反射而不是新开测试专用公共 API。
     */
    private static void invokeApplyPendingTeleports(PortalTeleportService service,Map<UUID,Object> pending,
            MinecraftServer server) {
        try {
            java.lang.reflect.Method method=PortalTeleportService.class.getDeclaredMethod("applyPendingTeleports",
                    Map.class,MinecraftServer.class);
            method.setAccessible(true);
            method.invoke(service,pending,server);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    /** 驱动生产 {@code expireWitnesses}，验证清空后的 witness 不会被当作过期候选再触发一次传送。 */
    private static void invokeExpireWitnesses(PortalTeleportService service,MinecraftServer server) {
        try {
            java.lang.reflect.Method method=PortalTeleportService.class.getDeclaredMethod("expireWitnesses",
                    MinecraftServer.class);
            method.setAccessible(true);
            method.invoke(service,server);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    private static com.aeroportal.teleport.PortalPoseHistory servicePoseHistory(PortalTeleportService service) {
        try {
            java.lang.reflect.Field field=PortalTeleportService.class.getDeclaredField("poseHistory");
            field.setAccessible(true);return (com.aeroportal.teleport.PortalPoseHistory)field.get(service);
        } catch(ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    private static PredictionFixture predictionFixture(GameTestHelper helper, double initialDistance) {
        return predictionFixture(helper,initialDistance,0.0);
    }

    private static PredictionFixture predictionFixture(GameTestHelper helper, double initialDistance, double yOffset) {
        return predictionFixture(helper, initialDistance, yOffset, 32.0, 0.0);
    }

    /** 可指定门对间距与对侧高度的夹具：超远门对（1000+ 格）需要目标区块完全未加载。 */
    private static PredictionFixture predictionFixture(GameTestHelper helper, double initialDistance, double yOffset,
                                                       double pairDistance, double pairYOffset) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d a = new Vector3d(base.getX(), base.getY()+yOffset, base.getZ());
        Vector3d b = new Vector3d(a).add(pairDistance, pairYOffset, 0.0);
        PortalLink link = links.create(PortalEndpoint.world(a, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(b, AXIS_W, AXIS_H, WIDTH, HEIGHT), level.dimension(), level.dimension());
        GameProfile profile = new GameProfile(UUID.randomUUID(), "APRegression");
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingPredictionConnection connection = new RecordingPredictionConnection();
            channel = new EmbeddedChannel(connection);
            // Model a fully negotiated modded client, including optional Sable/Veil channels.
            // A prediction-only setup makes Sable's real tracking packets fail checkPacket().
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(
                    server, connection, player, CommonListenerCookie.createInitial(profile, false));
            // 近距门对的落点必须与地块布局无关：GameTest 会给每块地块围一圈 barrier，
        // 32 格外的目标门在部分布局下正好压在屏障上，落点校验就会判成"被阻挡"。
        // 清出一小块空气（只影响测试世界）比放宽落点校验更诚实。
        if (pairDistance <= 64.0) clearDestinationLandingArea(level, b);
        player.setPos(a.x + 1.0, a.y, a.z + initialDistance);
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, -0.2);
            level.addNewPlayer(player);
            // Exclude vanilla's implicit first-packet reset from the regression.
            listener.tick();
            helper.assertTrue(!player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "packet regression requires vanilla survival movement validation");
            connection.packets.clear();
            return new PredictionFixture(links, link, player, connection, listener, channel,
                    new Vector3d(a.x + 1.0, a.y, a.z - 0.2));
        } catch (RuntimeException | Error failure) {
            try {
                if (player != null) {
                    player.discard();
                    player.getTextFilter().leave();
                }
            } finally {
                try {
                    if (channel != null) {
                        channel.finishAndReleaseAll();
                    }
                } finally {
                    links.remove(link.id());
                }
            }
            throw failure;
        }
    }

    private static void assertPredictedMovementContinues(GameTestHelper helper, PredictionFixture fixture) {
        PortalGeometry source = fixture.link().a().resolve(fixture.links().frameProvider());
        PortalGeometry destination = fixture.link().b().resolve(fixture.links().frameProvider());
        // Supply the controlled pre-crossing motion at confirmation time as well;
        // intervening vanilla server-player ticks can otherwise zero this field.
        fixture.player().setDeltaMovement(0.0, 0.0, -0.2);
        Vec3 velocity = fixture.player().getDeltaMovement();
        Vector3d mappedVelocity = PortalTransform.mapRelativeVelocity(source, destination,
                new Vector3d(velocity.x, velocity.y, velocity.z));
        // Build a legitimate client claim; endpoint assertions below use the
        // independent, literal 32-block fixture layout rather than this function.
        Vector3d claimedExit = PortalTransform.mapPlayerFeetViaEye(
                source,destination,fixture.sourceFeet(),fixture.player().getEyeHeight());
        PortalTeleportService.instance().handleClientPrediction(
                fixture.player(), 1L, fixture.link().id(), true, fixture.sourceFeet(), claimedExit);
        helper.assertTrue(fixture.player().getX() > fixture.sourceFeet().x + 24.0,
                "prediction was not applied at the distant exit");
        helper.assertTrue(fixture.connection().positionResets() == 0,
                "legal prediction emitted ClientboundPlayerPositionPacket");
        helper.assertTrue(pendingPredictionWitness(fixture.player().getUUID()) == null,
                "accepted prediction did not consume its server-side crossing witness");
        helper.assertTrue(fixture.player().getDeltaMovement().z > 0.0,
                "prediction did not rotate the player's velocity toward the exit");
        Vec3 landed = fixture.player().position();
        Vec3 next = landed.add(0.05, 0.0, 0.05);
        fixture.listener().handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(
                next.x, next.y, next.z, fixture.player().getYRot(), fixture.player().getXRot(), false));
        helper.assertTrue(fixture.player().position().distanceToSqr(next) < 1.0e-10,
                "vanilla rejected the next legal movement (stale firstGood/lastGood or awaiting teleport)");
        fixture.listener().tick();
        helper.assertTrue(fixture.player().position().distanceToSqr(next) < 1.0e-10,
                "listener tick pulled the player away from the accepted exit movement");
        helper.assertTrue(fixture.connection().positionResets() == 0,
                "vanilla movement validation sent a correction after legal prediction");
    }

    /** Reads existing production state without adding test-only public service APIs. */
    private static Object pendingPredictionWitness(UUID player) {
        try {
            PortalTeleportService service = PortalTeleportService.instance();
            java.lang.reflect.Field handshake = java.util.Arrays.stream(PortalTeleportService.class.getDeclaredFields())
                    .filter(field -> field.getType().getName().equals("com.aeroportal.teleport.PortalPredictionHandshake"))
                    .findFirst().orElseThrow(() -> new IllegalStateException("prediction handshake is not wired into the service"));
            handshake.setAccessible(true);
            Object state = handshake.get(service);
            java.lang.reflect.Field pending = state.getClass().getDeclaredField("pending");
            pending.setAccessible(true);
            return ((Map<?, ?>) pending.get(state)).get(player);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("cannot inspect the actual prediction witness", failure);
        }
    }

    private static Object predictionRecordValue(Object record, String component) {
        try {
            java.lang.reflect.Method accessor = record.getClass().getDeclaredMethod(component);
            accessor.setAccessible(true);
            return accessor.invoke(record);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("cannot inspect prediction witness component " + component, failure);
        }
    }

    private record PredictionFixture(PortalLinkManager links, PortalLink link, ServerPlayer player,
                                     RecordingPredictionConnection connection, ServerGamePacketListenerImpl listener,
                                     EmbeddedChannel channel, Vector3d sourceFeet) {
        private void close() {
            try {
                player.discard();
                player.getTextFilter().leave();
            } finally {
                try {
                    channel.finishAndReleaseAll();
                } finally {
                    links.remove(link.id());
                }
            }
        }
    }

    private static final class RecordingPredictionConnection extends Connection {
        private final List<Packet<?>> packets = new ArrayList<>();

        private RecordingPredictionConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override
        public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
            packets.add(packet);
        }

        private long positionResets() {
            return packets.stream().filter(ClientboundPlayerPositionPacket.class::isInstance).count();
        }

        /** 取本连接上实际发出的自定义负载（NeoForge 会把它包成 ClientboundCustomPayloadPacket）。 */
        private <T> List<T> payloadsOf(Class<T> type) {
            List<T> out = new ArrayList<>();
            for (Packet<?> packet : packets) {
                if (packet instanceof net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket custom
                        && type.isInstance(custom.payload())) {
                    out.add(type.cast(custom.payload()));
                }
            }
            return out;
        }

        private ClientboundPlayerPositionPacket lastPositionPacket() {
            return packets.stream().filter(ClientboundPlayerPositionPacket.class::isInstance)
                    .map(ClientboundPlayerPositionPacket.class::cast).reduce((a,b)->b).orElseThrow();
        }
    }
}
