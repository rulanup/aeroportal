package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.client.PortalRemovalCleanup;
import com.aeroportal.client.RemoteChunkStorage;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalRemovalService;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 传送门清除的服务端全链路：单门清除、双向解绑、拆门框联动、共享远端区块的引用计数释放。
 *
 * <p><b>为什么这些必须是 GameTest 而不是纯 JUnit：</b>清除的副作用全都挂在真实服务端状态上——
 * {@code PortalSavedData} 的脏标记与持久化、{@code PortalChunkWarmer} 的票据、门列表广播，
 * 纯 JUnit 只能测到"该删哪几条 id"这一层。真正会出问题的是"删完之后世界还认不认这扇门"。
 *
 * <p><b>为什么不重新加载存档验证持久化：</b>GameTest 跑在同一个服务端实例里，
 * 没有"重启后读档"这一步。这里改为直接读 {@code PortalSavedData.links()} 并断言脏标记，
 * 覆盖的是同一段状态；真正的落盘由 {@code SavedData#setDirty} 的契约保证，
 * 存档往返格式由 {@code PortalRemovalPersistenceTest} 用 NBT 单独钉住。
 *
 * <p><b>模板：</b>{@code @GameTest(template = "portal_platform")} 会被 NeoForge 按类名加上前缀，
 * 解析成 {@code aeroportal:portalremovalgametest.portal_platform}，所以资源目录里必须有同名的 nbt
 * （与其余三个 GameTest 类一致：每类一份自己的结构副本）。少了它会直接
 * {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class PortalRemovalGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static PortalEndpoint door(Vector3d origin) {
        return PortalEndpoint.world(origin, AXIS_W, AXIS_H, 2.0, 3.0);
    }

    private static PortalLinkManager links(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        return links;
    }

    /** 单门清除：只删目标门自己的记录，对侧保留为单向通道。 */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSingleGateRemovalUnbindsThePair(GameTestHelper helper) {
        PortalLinkManager links = links(helper);
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());
        ResourceKey<Level> dim = helper.getLevel().dimension();

        PortalLinkManager.PortalPair pair = links.createPair(door(aOrigin), door(bOrigin), dim, dim);
        try {
            PortalRemovalService.Outcome outcome = PortalRemovalService.remove(
                    helper.getLevel().getServer(), links, pair.forward().id(), false);

            helper.assertTrue(outcome.removedCount() == 1,
                    "解绑应只删一条记录，实际 " + outcome.removedCount());
            helper.assertTrue(outcome.unboundCounterpart(), "对侧记录仍在 → 必须报告为留下单向通道");
            helper.assertTrue(links.get(pair.forward().id()).isEmpty(), "目标门记录必须从管理器里消失");
            helper.assertTrue(links.get(pair.reverse().id()).isPresent(), "对侧记录必须保留");
            helper.assertTrue(links.data().links().containsKey(pair.reverse().id()),
                    "对侧记录必须留在 SavedData 里（不只是内存视图）");
            helper.assertTrue(links.data().isDirty(), "删记录必须标脏，否则重启后门又回来了");
        } finally {
            // 双向门只删了一半：剩下的那条必须在测试结束前清掉，否则它会在同一服务端的后续测试里继续生效
            links.removePair(pair.pairId());
        }
        helper.succeed();
    }

    /** 级联清除：整组双向门一起消失，且不影响无关门。 */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testCascadeRemovalClearsBothDirections(GameTestHelper helper) {
        PortalLinkManager links = links(helper);
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());
        Vector3d otherOrigin = new Vector3d(base.getX() + 32.0, base.getY(), base.getZ());
        ResourceKey<Level> dim = helper.getLevel().dimension();

        PortalLinkManager.PortalPair pair = links.createPair(door(aOrigin), door(bOrigin), dim, dim);
        PortalLinkManager.PortalPair unrelated = links.createPair(door(otherOrigin),
                door(new Vector3d(otherOrigin).fma(8.0, AXIS_W)), dim, dim);
        try {
            PortalRemovalService.Outcome outcome = PortalRemovalService.remove(
                    helper.getLevel().getServer(), links, pair.forward().id(), true);

            helper.assertTrue(outcome.removedCount() == 2,
                    "级联必须删掉整组两条记录，实际 " + outcome.removedCount());
            helper.assertTrue(links.get(pair.forward().id()).isEmpty(), "A 侧记录必须消失");
            helper.assertTrue(links.get(pair.reverse().id()).isEmpty(), "B 侧记录必须消失");
            helper.assertTrue(links.get(unrelated.forward().id()).isPresent(),
                    "级联只按 pairId 展开，不能波及无关门");
            helper.assertTrue(links.get(unrelated.reverse().id()).isPresent(), "无关门的反向记录必须保留");
        } finally {
            links.removePair(pair.pairId());
            links.removePair(unrelated.pairId());
        }
        helper.succeed();
    }

    /**
     * 拆门框方块 → 联动注销整组门。
     *
     * <p>直接调用 {@link PortalRemovalService#removeTouching}（{@code PortalFrameBlock#playerWillDestroy}
     * 的实现就是这一行）：GameTest 里没有真实玩家去触发 {@code playerWillDestroy}，
     * 而这里要验证的是"方块坐标能对上哪扇门、对上之后删整组"这段判定，不是原版事件分发。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testBreakingTheFrameBlockDeregistersThePortal(GameTestHelper helper) {
        PortalLinkManager links = links(helper);
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());
        ResourceKey<Level> dim = helper.getLevel().dimension();

        helper.setBlock(new BlockPos(1, 1, 1),
                com.aeroportal.registry.ModBlocks.PORTAL_FRAME.get());
        PortalLinkManager.PortalPair pair = links.createPair(door(aOrigin), door(bOrigin), dim, dim);
        try {
            int removed = PortalRemovalService.removeTouching(helper.getLevel(), base);
            helper.assertTrue(removed == 1, "拆掉门框方块应注销这一扇门，实际 " + removed);
            helper.assertTrue(links.get(pair.forward().id()).isEmpty(), "A 侧记录必须消失");
            helper.assertTrue(links.get(pair.reverse().id()).isEmpty(),
                    "拆门框必须整组注销，不能留下通往空气的单向通道");

            // 远离门的方块不能误伤任何门
            PortalLinkManager.PortalPair survivor = links.createPair(door(aOrigin), door(bOrigin), dim, dim);
            try {
                int untouched = PortalRemovalService.removeTouching(helper.getLevel(),
                        base.offset(20, 0, 20));
                helper.assertTrue(untouched == 0, "20 格外的方块与门无关，不能删门");
                helper.assertTrue(links.get(survivor.forward().id()).isPresent(), "存活门的记录必须保留");
            } finally {
                links.removePair(survivor.pairId());
            }
        } finally {
            links.removePair(pair.pairId());
            helper.setBlock(new BlockPos(1, 1, 1), Blocks.AIR);
        }
        helper.succeed();
    }

    /**
     * 共享远端区块的引用计数安全释放。
     *
     * <p>用真实的 {@link RemoteChunkStorage}（不是仿制品）与真实区块 NBT：先由服务端序列化一块
     * 真实区块，再喂进客户端缓存。判定的是"删一扇门之后，另一扇门仍在使用的区块还在不在"。
     *
     * <p>两扇门的出口故意放在相邻区块：半径 1 时它们的覆盖区域重叠，正好覆盖"共享"这条路径。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testSharedRemoteChunksSurviveOnePortalRemoval(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ResourceKey<Level> dim = level.dimension();
        PortalFrameProvider frames = links(helper).frameProvider();

        ChunkAccess chunk = level.getChunk(0, 0);
        CompoundTag snapshot = ChunkSerializer.write(level, chunk);
        RemoteChunkStorage.clear();
        try {
            RemoteChunkStorage.put(dim, 0, 0, snapshot);
            RemoteChunkStorage.put(dim, 1, 0, snapshot);
            RemoteChunkStorage.put(dim, 40, 40, snapshot);
            helper.assertTrue(RemoteChunkStorage.size(dim) == 3, "测试前提：三块远端区块已入缓存");

            PortalLink removed = PortalLink.of(UUID.randomUUID(), UUID.randomUUID(),
                    door(new Vector3d(0, 64, 0)), door(new Vector3d(0.5, 64, 0.5)), dim, dim);
            PortalLink remaining = PortalLink.of(UUID.randomUUID(), UUID.randomUUID(),
                    door(new Vector3d(0, 64, 0)), door(new Vector3d(16.5, 64, 0.5)), dim, dim);

            int released = PortalRemovalCleanup.releaseRemoteData(List.of(removed), List.of(remaining),
                    frames, 1);

            helper.assertTrue(released == 1, "只应释放那块没人用的 (40,40)，实际 " + released);
            helper.assertTrue(RemoteChunkStorage.get(dim, 0, 0) != null,
                    "另一扇门仍在使用 (0,0)，共享区块不能被释放");
            helper.assertTrue(RemoteChunkStorage.get(dim, 1, 0) != null,
                    "另一扇门仍在使用 (1,0)，共享区块不能被释放");
            helper.assertTrue(RemoteChunkStorage.get(dim, 40, 40) == null,
                    "只有被删的门用到的区块必须释放");

            // 再删最后一扇门：这片维度就该彻底空了
            PortalRemovalCleanup.releaseRemoteData(List.of(remaining), List.of(), frames, 1);
            helper.assertTrue(RemoteChunkStorage.size(dim) == 0,
                    "没有门再指向这个维度时，远端区块必须全部释放，实际剩 " + RemoteChunkStorage.size(dim));
        } finally {
            RemoteChunkStorage.clear();
        }
        helper.succeed();
    }
}
