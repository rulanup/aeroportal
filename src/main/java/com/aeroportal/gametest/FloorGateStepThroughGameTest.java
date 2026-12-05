package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 平地嵌入的水平地板门：脚底踩到孔径平面即传送。
 *
 * <h2>这条用例守的是什么</h2>
 * 水平门（法向竖直）的孔径平面是水平的：玩家站在门面上时<b>脚在平面上、眼在平面上方 1.62 格</b>，
 * 眼位永远等不到符号变化。只做 eye-aperture sweep 的实现对这类门<b>结构性不触发</b>，
 * 实机表现就是"像踩在实心玻璃上，不下落也不传送"。
 *
 * <p>同一条链路上还有第二个坑：{@code mapPlayerFeetViaEye} 若减去<b>世界竖直</b>的 eyeHeight，
 * 对法向竖直的门会多出 {@code 2·eyeHeight = 3.24} 格的竖直误差，落点被埋进地板，
 * 放置校验恒假、传送静默失败。两个坑都只在实机/GameTest 里暴露，纯 JUnit 覆盖不到。
 *
 * <h2>为什么独占 batch</h2>
 * 门表 {@code AeroPortals.links()} 是<b>进程级静态状态</b>，同一 batch 内的 GameTest 是<b>并行 tick</b> 的。
 * 共用 batch 会让门表互相污染，历史上就是这么稳定翻车的。本类只有一个用例，
 * batch 前缀 {@code floorgate} 在本仓库内唯一。
 *
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀解析成
 * {@code aeroportal:floorgatestepthrough.portal_platform}。
 */
@GameTestHolder("aeroportal")
public final class FloorGateStepThroughGameTest {

    /** 入口地板门：axisW=(1,0,0) × axisH=(0,0,-1) ⇒ 法向 (0,1,0)，进入侧朝上。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 0, -1);
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 2.0;

    private FloorGateStepThroughGameTest() {
    }

    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "floorgate1")
    public static void steppingOntoAFlatFloorGateTeleports(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        // 入口：门平面与"地面顶面"齐平，正下方一格是实心方块 —— 复现实机形态。
        Vector3d entry = new Vector3d(base.getX() + 1, base.getY() + 2, base.getZ() + 1);
        // 出口：同基底地板门，抬高 6 格保证落点有净空，且出射方向朝上便于断言。
        Vector3d exit = new Vector3d(base.getX() + 7, base.getY() + 8, base.getZ() + 1);
        ResourceKey<Level> dimension = helper.getLevel().dimension();
        PortalLink link = links.create(
                PortalEndpoint.world(entry, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(exit, AXIS_W, AXIS_H, WIDTH, HEIGHT), dimension, dimension);

        ServerLevel level = helper.getLevel();
        for (int x = -1; x <= 12; x++) {
            for (int y = -2; y <= 12; y++) {
                for (int z = -4; z <= 4; z++) {
                    BlockPos pos = new BlockPos(base.getX() + x, base.getY() + y, base.getZ() + z);
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }
        // 门平面正下方的实心支撑格：玩家的脚就是被它顶在 d == 0 上。
        level.setBlockAndUpdate(BlockPos.containing(entry.x, entry.y - 0.5, entry.z),
                Blocks.DIRT.defaultBlockState());
        level.getChunk(BlockPos.containing(entry.x, entry.y, entry.z));
        level.getChunk(BlockPos.containing(exit.x, exit.y, exit.z));

        ItemEntity item = helper.spawnItem(Items.STONE, .5f, .5f, .5f);
        // 起始点：同一平面上，但在孔径之外（v = -0.6）；随后滑入孔径（v 由负转正）。
        item.setPos(entry.x + 1.0, entry.y, entry.z + 0.6);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -0.2);
        UUID id = item.getUUID();
        helper.onEachTick(() -> {
            ItemEntity current = item.isRemoved() ? null : item;
            if (current == null) {
                throw new net.minecraft.gametest.framework.GameTestAssertException(
                        "floor gate entity was removed before the teleport; uuid=" + id);
            }
            // 持续给一点水平速度，模拟"走上去"，也抵消物品的摩擦衰减。
            current.setDeltaMovement(0, 0, -0.2);
        });

        helper.succeedWhen(() -> {
            helper.assertTrue(item.getX() > base.getX() + 4.0,
                    "stepping onto a flat floor gate must teleport: " + item.position());
            helper.assertTrue(item.getY() > entry.y + 3.0,
                    "the exit must be lifted by the rigid mapping, not buried under the plane: "
                            + item.position() + " entry.y=" + entry.y);
            helper.assertTrue(level.noCollision(item, item.getBoundingBox()),
                    "the exit must not leave the entity embedded in blocks: " + item.position());
            links.remove(link.id());
        });
    }

    /**
     * 门下挖坑：自由落体掉进门洞必须传送，不能穿过门面继续掉到坑底。
     *
     * <p>这条用例对应旧判据的漏判点：{@code |d_feet| <= 1e-4} 的"窄缝接触"要求脚恰好停在平面上，
     * 而自由落体每 tick 位移约 0.5 格，两端都落在窄缝之外，检测层直接漏判。
     * 这里刻意用每 tick {@code -0.5} 的竖直速度复现"一帧跌穿"，验证按轨迹扫掠取交点。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 120, batch = "floorgate2")
    public static void fallingThroughAPitGateTeleportsInsteadOfHittingThePitFloor(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d entry = new Vector3d(base.getX() + 1, base.getY() + 2, base.getZ() + 1);
        Vector3d exit = new Vector3d(base.getX() + 7, base.getY() + 8, base.getZ() + 1);
        ResourceKey<Level> dimension = helper.getLevel().dimension();
        PortalLink link = links.create(
                PortalEndpoint.world(entry, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(exit, AXIS_W, AXIS_H, WIDTH, HEIGHT), dimension, dimension);

        ServerLevel level = helper.getLevel();
        // 挖空：门平面下方整片清空，形成"坑"，脚不会被任何方块顶在 d == 0 上。
        for (int x = -1; x <= 12; x++) {
            for (int y = -8; y <= 12; y++) {
                for (int z = -4; z <= 4; z++) {
                    BlockPos pos = new BlockPos(base.getX() + x, base.getY() + y, base.getZ() + z);
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }
        level.getChunk(BlockPos.containing(entry.x, entry.y, entry.z));
        level.getChunk(BlockPos.containing(exit.x, exit.y, exit.z));

        ItemEntity item = helper.spawnItem(Items.STONE, .5f, .5f, .5f);
        // 起点：门平面上方 0.6 格、孔径正中，随后自由落体（一帧约 -0.5 格）穿过门面。
        item.setPos(entry.x + 1.0, entry.y + 0.6, entry.z - 1.0);
        item.setNoGravity(true);
        UUID id = item.getUUID();
        helper.onEachTick(() -> {
            if (item.isRemoved()) {
                throw new net.minecraft.gametest.framework.GameTestAssertException(
                        "pit gate entity was removed before the teleport; uuid=" + id);
            }
            item.setDeltaMovement(0, -0.5, 0);
        });

        helper.succeedWhen(() -> {
            helper.assertTrue(item.getX() > base.getX() + 4.0,
                    "falling through a pit gate must teleport instead of dropping to the pit floor: "
                            + item.position() + " entry=" + entry);
            helper.assertTrue(item.getY() > entry.y + 3.0,
                    "the exit must be on the destination side of the mapped plane: " + item.position());
            helper.assertTrue(level.noCollision(item, item.getBoundingBox()),
                    "the exit must not leave the entity embedded in blocks: " + item.position());
            links.remove(link.id());
        });
    }
}
