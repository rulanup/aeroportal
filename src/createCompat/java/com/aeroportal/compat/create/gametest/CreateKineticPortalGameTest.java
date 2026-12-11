package com.aeroportal.compat.create.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.RotationPropagator;
import com.simibubi.create.content.kinetics.KineticNetwork;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlock;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 跨传送门动能耦合的实机验收（<b>只在装了 Create 时编译与运行</b>）。
 *
 * <p>模板沿用 {@code portal_platform}，NeoForge 会按类名补前缀，因此资源目录里必须有
 * {@code createkineticportalgametest.portal_platform.nbt}（与其余 GameTest 类一致）。
 *
 * <p><b>这个包不会进发布 jar</b>（见 build.gradle 的 {@code jar { exclude ... }}）：它 import 了 Create 类型，
 * 而发布 jar 必须能在没装 Create 的客户端上正常加载。GameTest 扫描是反射式全类加载，
 * 方法体里的 {@code if (ModList.isLoaded)} 守卫救不了——类一加载就会去解析 {@code KineticBlockEntity}。
 * 因此只能在「装了 Create 的 dev 环境」里跑。
 *
 * <p><b>为什么断言 {@code isConnected} 而不是转速：</b>
 * {@code isConnected(from, to)} 就是 Create 自己判断"这两格是不是一条边"的函数，它内部走
 * {@code getRotationSpeedModifier}——正是本兼容层注入的那一处。转速的符号与倍率已由
 * {@code PortalKineticIndexTest} 用纯几何钉死（±1 / 0），这里再放一个创造马达去跑完整传播，
 * 反而会踩 Create 的冲突销毁逻辑（新放的源在邻居速度为 0 时会走 else 分支把方块拆掉），
 * 与兼容层无关。边存在 ⇒ Create 的 {@code getConveyedSpeed} 必然按该倍率传递，这是它的既有语义。
 */
@GameTestHolder("aeroportal")
public class CreateKineticPortalGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static PortalLinkManager links(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        return links;
    }

    // 注意：这里**不要**用 level.getChunk(...) 预加载。GameTest 的 farpair 系列断言
    // "远端区块一开始必须是未加载的"，主动生成区块会把它提前加载，导致那两个与本体无关的用例失败。

    private static void placeShaft(ServerLevel level, BlockPos pos, Direction.Axis axis) {
        Block shaft = AllBlocks.SHAFT.get();
        BlockState state = shaft.defaultBlockState().setValue(BlockStateProperties.AXIS, axis);
        level.setBlockAndUpdate(pos, state);
    }

    private static KineticBlockEntity kinetic(ServerLevel level, BlockPos pos) {
        return level.getBlockEntity(pos) instanceof KineticBlockEntity be ? be : null;
    }

    /** 同向门：A 门前格 ↔ B 门洞格，Create 侧必须认作一条边。 */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testShaftsCoupleAcrossPortal(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX(), base.getY(), base.getZ() + 16.0);
        var dim = level.dimension();

        // v2：两侧都放在门洞内腔（d = -0.5 那一层）
        BlockPos shaftAPos = new BlockPos(base.getX(), base.getY(), base.getZ() - 1);
        BlockPos shaftBPos = new BlockPos(base.getX() + 1, base.getY(), base.getZ() + 15);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2.0, 3.0), dim, dim);

        try {
            placeShaft(level, shaftAPos, Direction.Axis.Z);
            placeShaft(level, shaftBPos, Direction.Axis.Z);

            KineticBlockEntity a = kinetic(level, shaftAPos);
            KineticBlockEntity b = kinetic(level, shaftBPos);
            helper.assertTrue(a != null && b != null, "kinetic block entities missing, A="
                    + level.getBlockState(shaftAPos) + " B=" + level.getBlockState(shaftBPos));

            // 先确认索引这一层：位置配对错了，后面的 Create 判定一定失败，但错误信息会误导
            com.aeroportal.compat.create.PortalKineticIndex.Coupling coupling =
                    com.aeroportal.compat.create.PortalKineticIndex.lookup(level, shaftAPos);
            helper.assertTrue(coupling != null, "index has no coupling for " + shaftAPos);
            helper.assertTrue(shaftBPos.equals(coupling.partner()),
                    "index partner mismatch: expected " + shaftBPos + " got " + coupling.partner());

            helper.assertTrue(RotationPropagator.isConnected(a, b), "shafts did not connect across the portal");
            helper.assertTrue(RotationPropagator.isConnected(b, a), "portal edge must be bidirectional");
            helper.succeed();
        } finally {
            links(helper).removePair(pair.pairId());
        }
    }

    /**
     * 内腔共用之后，"两侧轴向不同"已经<b>构造不出来</b>：镜像会把对侧写成同一块方块。
     * 所以这里验的是新的不变式——只在一侧放轴，对侧自动出现同轴轴，并且两者连通。
     * （轴向不匹配的拒绝逻辑仍由 {@code PortalKineticIndexTest} 的纯几何用例守着，
     *  它覆盖"对侧区块未加载导致镜像被跳过"这种残留情形。）
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testMirrorForcesSameAxisAndCouples(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX(), base.getY(), base.getZ() + 16.0);
        var dim = level.dimension();

        BlockPos shaftAPos = new BlockPos(base.getX(), base.getY(), base.getZ() - 1);
        BlockPos shaftBPos = new BlockPos(base.getX() + 1, base.getY(), base.getZ() + 15);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2.0, 3.0), dim, dim);

        try {
            placeShaft(level, shaftAPos, Direction.Axis.Z);

            KineticBlockEntity a = kinetic(level, shaftAPos);
            KineticBlockEntity b = kinetic(level, shaftBPos);
            helper.assertTrue(b != null, "mirror did not create the opposite shaft, B="
                    + level.getBlockState(shaftBPos));
            helper.assertTrue(level.getBlockState(shaftBPos).getValue(BlockStateProperties.AXIS)
                            == Direction.Axis.Z,
                    "mirrored shaft must keep the axis, got " + level.getBlockState(shaftBPos));
            helper.assertTrue(a != null, "source shaft vanished");
            helper.assertTrue(RotationPropagator.isConnected(a, b), "mirrored shafts must couple");
            helper.succeed();
        } finally {
            links(helper).removePair(pair.pairId());
        }
    }

    /** 真实玩家放置入口触发镜像后，下一 tick 两侧 BE 重挂，马达经门洞轴驱动对侧负载。 */
    @GameTest(template = "portal_platform", timeoutTicks = 120)
    public static void testPlayerPlacedCenteredApertureShaftTransmitsMotorStress(GameTestHelper helper) {
        helper.assertTrue(CreateCompat.present(), "Create kinetic bridge was not installed by its Mixin plugin");
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        var dim = level.dimension();
        BlockPos shaftAPos = base.above();
        BlockPos motorPos = shaftAPos.north();
        BlockPos shaftBPos = shaftAPos.offset(0, 0, 16);
        BlockPos fanPos = shaftBPos.south();
        level.getChunk(shaftBPos.getX() >> 4, shaftBPos.getZ() >> 4);
        level.setBlockAndUpdate(shaftAPos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(shaftBPos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(fanPos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(new Vector3d(base.getX(), base.getY(), base.getZ() + 0.5),
                        AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(new Vector3d(base.getX() + 2.0, base.getY(),
                                base.getZ() + 16.5),
                new Vector3d(-1, 0, 0), AXIS_H, 2.0, 3.0),
                dim, dim);

        level.setBlockAndUpdate(motorPos, AllBlocks.CREATIVE_MOTOR.get().defaultBlockState()
                .setValue(CreativeMotorBlock.FACING, Direction.SOUTH));
        level.setBlockAndUpdate(fanPos, AllBlocks.ENCASED_FAN.get().defaultBlockState()
                .setValue(com.simibubi.create.content.kinetics.base.DirectionalKineticBlock.FACING,
                        Direction.SOUTH));

        var player = helper.makeMockPlayer(GameType.CREATIVE);
        player.moveTo(base.getX() + 5.0, base.getY() + 4.0, base.getZ() + 5.0);
        ItemStack shaftStack = new ItemStack(AllBlocks.SHAFT.get());
        player.setItemInHand(InteractionHand.MAIN_HAND, shaftStack);
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(motorPos), Direction.SOUTH, motorPos, false);
        InteractionHand hand = InteractionHand.MAIN_HAND;
        BlockPlaceContext context = new BlockPlaceContext(level, player, hand, shaftStack, hit);
        helper.assertTrue(context.canPlace(), "mock-player shaft placement context is not placeable at "
                + context.getClickedPos());
        var placementResult = ((BlockItem) shaftStack.getItem()).place(context);
        helper.assertTrue(level.getBlockState(shaftAPos).is(AllBlocks.SHAFT.get()),
                "mock-player BlockItem placement did not place the source shaft: result=" + placementResult
                        + " context=" + context.getClickedPos() + " stack=" + shaftStack);
        helper.assertTrue(level.getBlockState(shaftBPos).is(AllBlocks.SHAFT.get()),
                "CavityMirror did not mirror the mock-player shaft placement into the centered partner");
        helper.assertTrue(shaftBPos.equals(CreateCompat.partnerOf(level, shaftAPos)),
                "Create bridge partner lookup missed the centered destination shaft");
        helper.assertTrue(CreateCompat.modifier(level, shaftAPos, shaftBPos) != 0.0F,
                "Create bridge returned zero for the centered opposite-facing shaft pair");

        helper.assertTrue(level.getBlockState(motorPos).is(AllBlocks.CREATIVE_MOTOR.get()),
                "creative motor placement failed at " + motorPos + ": " + level.getBlockState(motorPos));

        helper.succeedWhen(() -> {
            KineticBlockEntity sourceShaft = kinetic(level, shaftAPos);
            KineticBlockEntity mirroredShaft = kinetic(level, shaftBPos);
            helper.assertTrue(sourceShaft != null && mirroredShaft != null,
                    "player placement must create both aperture kinetic block entities; result="
                            + placementResult
                            + " clicked=" + context.getClickedPos()
                            + " A=" + level.getBlockState(shaftAPos) + " B=" + level.getBlockState(shaftBPos));
            helper.assertTrue(level.getBlockState(shaftBPos).is(AllBlocks.SHAFT.get()),
                    "CavityMirror did not copy the placed shaft to the centered partner cell");
            helper.assertTrue(RotationPropagator.isConnected(sourceShaft, mirroredShaft),
                    "mirrored shaft cells must form the virtual Create edge");

            KineticBlockEntity motor = kinetic(level, motorPos);
            helper.assertTrue(motor instanceof CreativeMotorBlockEntity,
                    "creative motor block entity missing at " + motorPos + ": state="
                            + level.getBlockState(motorPos) + " entity=" + level.getBlockEntity(motorPos));
            helper.assertTrue(kinetic(level, fanPos) != null,
                    "opposite encased-fan load block entity missing");
            helper.assertTrue(sourceShaft.getSpeed() != 0.0F && mirroredShaft.getSpeed() != 0.0F,
                    "motor rotation did not propagate through the mirrored portal shaft: A="
                            + sourceShaft.getSpeed() + " B=" + mirroredShaft.getSpeed());
            helper.assertTrue(kinetic(level, fanPos).getSpeed() != 0.0F,
                    "portal-transmitted rotation did not reach the opposite stress load");
            KineticNetwork network = mirroredShaft.getOrCreateNetwork();
            helper.assertTrue(network.calculateStress() > 0.0F,
                    "opposite load stress was not included in the motor network");
            links(helper).removePair(pair.pairId());
        });
    }

    /**
     * 拆门：内腔必须被静默清空（不掉落），旧连接随之断开。
     *
     * <p>这是防刷物品的关键一环：拆门若用 {@code destroyBlock} 清理，两侧各掉一份就是刷物品。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testRemovingPortalBreaksTheNetwork(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX(), base.getY(), base.getZ() + 16.0);
        var dim = level.dimension();

        BlockPos shaftAPos = new BlockPos(base.getX(), base.getY(), base.getZ() - 1);
        BlockPos shaftBPos = new BlockPos(base.getX() + 1, base.getY(), base.getZ() + 15);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2.0, 3.0), dim, dim);

        placeShaft(level, shaftAPos, Direction.Axis.Z);
        placeShaft(level, shaftBPos, Direction.Axis.Z);

        KineticBlockEntity a = kinetic(level, shaftAPos);
        KineticBlockEntity b = kinetic(level, shaftBPos);
        helper.assertTrue(a != null && b != null, "kinetic block entities missing, A="
                + level.getBlockState(shaftAPos) + " B=" + level.getBlockState(shaftBPos));
        helper.assertTrue(RotationPropagator.isConnected(a, b), "portal link should be established first");

        AABB around = new AABB(shaftAPos).minmax(new AABB(shaftBPos)).inflate(4.0);
        int itemsBefore = level.getEntitiesOfClass(ItemEntity.class, around).size();

        links(helper).removePair(pair.pairId());

        helper.assertTrue(level.getBlockState(shaftAPos).isAir(),
                "source cavity must be cleared on unlink, got " + level.getBlockState(shaftAPos));
        helper.assertTrue(level.getBlockState(shaftBPos).isAir(),
                "mirror cavity must be cleared on unlink, got " + level.getBlockState(shaftBPos));
        int itemsAfter = level.getEntitiesOfClass(ItemEntity.class, around).size();
        helper.assertTrue(itemsAfter == itemsBefore,
                "unlink must not drop items, got " + (itemsAfter - itemsBefore));
        helper.succeed();
    }
}
