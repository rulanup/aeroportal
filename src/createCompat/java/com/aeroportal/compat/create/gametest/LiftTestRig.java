package com.aeroportal.compat.create.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.PortalLiftPath;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.server.CrossPortalPlaceContext;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity;
import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlock;
import com.simibubi.create.content.redstone.contact.RedstoneContactBlock;
import com.simibubi.create.content.redstone.contact.RedstoneContactItem;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/** Shared by the server tests and the opt-in single-player ride. Only for disposable test worlds. */
final class LiftTestRig implements AutoCloseable {
    enum Floors { NAMED, UPPER_ONLY, EMPTY, SAVED }

    static final BlockPos CONTROLS = new BlockPos(1, 1, -1);
    static final BlockPos SEAT = new BlockPos(1, 1, 0);
    static final Vec3 FEET = new Vec3(1.5, 1, 1.5);
    final ServerLevel source;
    final ServerLevel target;
    final BlockPos motor;
    final BlockPos home;
    final BlockPos upper;
    final BlockPos lower;
    final BlockPos bottom;
    final BlockPos exit;
    final PortalLinkManager.PortalPair pair;
    final PortalLiftPath path;
    final ElevatorPulleyBlockEntity pulley;

    LiftTestRig(ServerLevel level, BlockPos motor) {
        this(level, motor, level, null);
    }

    LiftTestRig(ServerLevel source, BlockPos motor, ServerLevel target, BlockPos exit) {
        this(source, motor, target, exit, false);
    }

    LiftTestRig(ServerLevel source, BlockPos motor, ServerLevel target, BlockPos exit, boolean reload) {
        this(source, motor, target, exit, reload ? Floors.SAVED : Floors.NAMED);
    }

    LiftTestRig(ServerLevel source, BlockPos motor, ServerLevel target, BlockPos exit, Floors floors) {
        this.source = source;
        this.target = target;
        this.motor = motor;
        this.exit = exit == null ? motor.below(8) : exit;
        home = motor.below(3);
        upper = home.east(2);
        lower = exit == null ? upper.below(10) : exit.below(5).south(2);
        bottom = lower.below(4);
        if (floors == Floors.SAVED) {
            // Observe the saved installation without placing any blocks or rebuilding the link.
            pair = null;
            path = PortalLiftPath.find(AeroPortals.links().all(), source.dimension(), motor).orElseThrow();
            pulley = (ElevatorPulleyBlockEntity) source.getBlockEntity(motor);
            return;
        }
        pair = exit == null ? null : AeroPortals.links().createPair(opening(motor.below(8), false), opening(exit, true),
                source.dimension(), target.dimension());
        path = pair == null ? null : PortalLiftPath.find(List.of(pair.forward(), pair.reverse()), source.dimension(), motor).orElseThrow();

        // The contact on the car is at the edge of the glued footprint. The fixed
        // buttons are outside it, so no landing is pulled into the moving structure.
        for (BlockPos pos : BlockPos.betweenClosed(home.offset(-1, 0, -1), home.offset(1, 0, 1))) {
            source.setBlockAndUpdate(pos, Blocks.OAK_PLANKS.defaultBlockState());
        }
        // A second plank below the rider guards against picking the underside as a floor.
        source.setBlockAndUpdate(home.offset(1, -1, 1), Blocks.OAK_PLANKS.defaultBlockState());
        source.setBlockAndUpdate(home.east(), AllBlocks.REDSTONE_CONTACT.getDefaultState()
                .setValue(RedstoneContactBlock.FACING, Direction.EAST));
        source.setBlockAndUpdate(home.offset(CONTROLS), AllBlocks.CONTRAPTION_CONTROLS.getDefaultState()
                .setValue(ContraptionControlsBlock.FACING, Direction.SOUTH));
        source.setBlockAndUpdate(home.offset(SEAT), AllBlocks.SEATS.get(DyeColor.WHITE).getDefaultState());
        source.addFreshEntity(new SuperGlueEntity(source, SuperGlueEntity.span(
                home.offset(-1, -1, -1), home.offset(1, 1, 1))));
        if (floors == Floors.NAMED || floors == Floors.UPPER_ONLY) {
            addFloor(source, upper, Direction.WEST, "2");
        }
        if (floors == Floors.NAMED) {
            // A contact in the unused continuation of the original shaft must not
            // masquerade as floor 1 in the destination dimension.
            if (source != target) addFloor(source, upper.below(10), Direction.WEST, "X");
            Direction face = path == null ? Direction.WEST : Direction.NORTH;
            addFloor(target, lower, face, "1");
            addFloor(target, bottom, face, "B");
        }
        source.setBlockAndUpdate(motor, AllBlocks.ELEVATOR_PULLEY.getDefaultState()
                .setValue(ElevatorPulleyBlock.HORIZONTAL_FACING, Direction.NORTH));
        source.setBlockAndUpdate(motor.east(), AllBlocks.CREATIVE_MOTOR.getDefaultState()
                .setValue(CreativeMotorBlock.FACING, Direction.WEST));
        pulley = (ElevatorPulleyBlockEntity) source.getBlockEntity(motor);
    }

    static PortalEndpoint opening(BlockPos center, boolean exit) {
        return PortalEndpoint.world(new Vector3d(center.getX() - 2, center.getY() + .5, center.getZ() + 3),
                exit ? new Vector3d(0, 0, -1) : new Vector3d(1, 0, 0),
                exit ? new Vector3d(1, 0, 0) : new Vector3d(0, 0, -1), 5, 5);
    }

    private static void addFloor(ServerLevel level, BlockPos pos, Direction face, String name) {
        level.setBlockAndUpdate(pos, AllBlocks.ELEVATOR_CONTACT.getDefaultState()
                .setValue(RedstoneContactBlock.FACING, face));
        var contact = (ElevatorContactBlockEntity) level.getBlockEntity(pos);
        contact.initialize();
        contact.updateName(name, "Floor " + name);
    }

    // Exercise Create's actual redstone contact item against an UP hit, with the player's
    // look already transformed into the rotated shaft. No synthetic elevator block or BE.
    InteractionResult placeThroughPortal(ServerPlayer player, BlockPos pos) {
        var support = pos.below();
        target.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        try {
            var stack = AllBlocks.REDSTONE_CONTACT.asStack();
            var hit = new BlockHitResult(Vec3.atBottomCenterOf(pos), Direction.UP, support, false);
            var context = new CrossPortalPlaceContext(target, player, InteractionHand.MAIN_HAND,
                    stack, hit, new Vector3d(0, -.2, 1));
            return ((RedstoneContactItem) stack.getItem()).place(context);
        } finally {
            target.setBlockAndUpdate(support, Blocks.AIR.defaultBlockState());
        }
    }

    ControlledContraptionEntity car() {
        return (ControlledContraptionEntity) pulley.movedContraption;
    }

    int logical(BlockPos floor) {
        return path == null || floor.equals(upper) ? floor.getY() : path.logicalY(floor.getY());
    }

    BlockPos landing(BlockPos floor) {
        return path == null || floor.equals(upper) ? floor.west(2) : floor.north(2);
    }

    @Override
    public void close() {
        source.setBlockAndUpdate(motor, Blocks.AIR.defaultBlockState());
        source.setBlockAndUpdate(motor.east(), Blocks.AIR.defaultBlockState());
        if (pair != null) AeroPortals.links().removePair(pair.pairId());
        source.setBlockAndUpdate(upper, Blocks.AIR.defaultBlockState());
        if (source != target) {
            source.setBlockAndUpdate(upper.below(10).south(), Blocks.AIR.defaultBlockState());
            source.setBlockAndUpdate(upper.below(10), Blocks.AIR.defaultBlockState());
        }
        for (BlockPos pos : List.of(lower, bottom, lower.south())) {
            target.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        for (BlockPos pos : BlockPos.betweenClosed(home.offset(-1, -1, -1), home.offset(1, 1, 1))) {
            source.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }
}
