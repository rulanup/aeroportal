package com.aeroportal.compat.pipe.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.fluids.pump.PumpBlock;
import com.simibubi.create.content.fluids.pump.PumpBlockEntity;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import mekanism.api.Action;
import mekanism.api.AutomationType;
import mekanism.api.chemical.ChemicalStack;
import mekanism.common.content.network.transmitter.*;
import mekanism.common.lib.transmitter.ConnectionType;
import mekanism.common.registries.MekanismBlocks;
import mekanism.common.registries.MekanismChemicals;
import mekanism.common.tile.transmitter.TileEntityTransmitter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public final class PipeGameTest {
    private static final TicketType<ChunkPos> TICKET = TicketType.create("ap_pipe_test",
            java.util.Comparator.comparingLong(ChunkPos::toLong), 2400);

    @GameTest(template = "portal_platform", batch = "pipe_buffers", timeoutTicks = 600)
    public static void mekNetworksCrossFacingPorts(GameTestHelper helper) {
        new Rig(helper, false, false) {
            double cold;
            boolean moved;
            void build() {
                line(0, MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState());
                line(1, MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState());
                line(2, MekanismBlocks.BASIC_PRESSURIZED_TUBE.defaultState());
                line(3, MekanismBlocks.BASIC_THERMODYNAMIC_CONDUCTOR.defaultState());
            }
            boolean check(int t) {
                var f = ((MechanicalPipe) tx(a, in(0))).getTransmitterNetwork().fluidTank;
                var g = ((MechanicalPipe) tx(b, out(0))).getTransmitterNetwork().fluidTank;
                var e = ((UniversalCable) tx(a, in(1))).getTransmitterNetwork().energyContainer;
                var h = ((UniversalCable) tx(b, out(1))).getTransmitterNetwork().energyContainer;
                var c = ((PressurizedTube) tx(a, in(2))).getTransmitterNetwork().chemicalTank;
                var d = ((PressurizedTube) tx(b, out(2))).getTransmitterNetwork().chemicalTank;
                var hot = (ThermodynamicConductor) tx(a, in(3));
                var cool = (ThermodynamicConductor) tx(b, out(3));
                if (t == 20) {
                    f.insert(new FluidStack(Fluids.WATER, 800), Action.EXECUTE, AutomationType.INTERNAL);
                    e.insert(420, Action.EXECUTE, AutomationType.INTERNAL);
                    c.insert(new ChemicalStack(MekanismChemicals.HYDROGEN, 600), Action.EXECUTE, AutomationType.INTERNAL);
                    cold = cool.buffer.getTemperature();
                    hot.buffer.handleHeat(100000);
                }
                if (t < 48) return false;
                helper.assertTrue(g.getFluidAmount() > 0 && f.getFluidAmount() + g.getFluidAmount() == 800,
                        "water must cross and be conserved: " + f.getFluidAmount() + "/" + g.getFluidAmount());
                helper.assertTrue(h.getEnergy() > 0 && e.getEnergy() + h.getEnergy() == 420, "energy transfer lost");
                helper.assertTrue(d.getStored() > 0 && c.getStored() + d.getStored() == 600, "chemical transfer lost");
                helper.assertTrue(cool.buffer.getTemperature() > cold, "heat did not cross");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_items", timeoutTicks = 600)
    public static void transporterDeliversOnce(GameTestHelper helper) {
        new Rig(helper, true, false) {
            void build() {
                line(0, MekanismBlocks.BASIC_LOGISTICAL_TRANSPORTER.defaultState());
                put(a, in(0).south(), Blocks.BARREL.defaultBlockState());
                put(b, out(0).north(), Blocks.BARREL.defaultBlockState());
            }
            boolean check(int t) {
                var from = (Container) a.getBlockEntity(in(0).south());
                var to = (Container) b.getBlockEntity(out(0).north());
                if (t == 20) {
                    var transport = tx(a, in(0));
                    transport.setConnectionTypeRaw(Direction.SOUTH, ConnectionType.PULL);
                    transport.refreshConnections();
                    from.setItem(0, new ItemStack(Items.EMERALD, 2));
                }
                if (t < 180) return false;
                helper.assertTrue(from.isEmpty() && to.countItem(Items.EMERALD) == 2,
                        "expected two delivered emeralds, source=" + from.countItem(Items.EMERALD) + " target=" + to.countItem(Items.EMERALD));
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_create", timeoutTicks = 600)
    public static void mechanicalPumpAcrossDoor(GameTestHelper helper) {
        new Rig(helper, true, false) {
            void build() {
                line(0, AllBlocks.FLUID_PIPE.getDefaultState()
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.NORTH, true)
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SOUTH, true));
                drive();
                put(b, out(0).north(), AllBlocks.FLUID_TANK.getDefaultState());
            }
            boolean check(int t) {
                var from = a.getCapability(Capabilities.FluidHandler.BLOCK, in(0).south(2), Direction.NORTH);
                var to = b.getCapability(Capabilities.FluidHandler.BLOCK, out(0).north(), Direction.SOUTH);
                var pump = (PumpBlockEntity) a.getBlockEntity(in(0).south());
                if (t == 20) {
                    helper.assertTrue(from != null && to != null, "missing tank");
                    from.fill(new FluidStack(Fluids.WATER, 2000), IFluidHandler.FluidAction.EXECUTE);
                    helper.assertTrue(pump.getSpeed() != 0, "creative drive must power pump");
                }
                if (t < 120) return false;
                int remaining = from.getFluidInTank(0).getAmount(), delivered = to.getFluidInTank(0).getAmount();
                helper.assertTrue(delivered == 2000 && remaining == 0,
                        "expected water transfer, got " + remaining + "/" + delivered + " speed=" + pump.getSpeed());
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_mek_chain", timeoutTicks = 2500)
    public static void fiveMekLinesThroughTwoDimensions(GameTestHelper helper) {
        new Rig(helper, true, true) {
            // Four adjacent channels, then reuse the item channel for thermal testing.
            final BlockState[] materials = {
                MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState(),
                MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState(),
                MekanismBlocks.BASIC_PRESSURIZED_TUBE.defaultState(),
                MekanismBlocks.BASIC_LOGISTICAL_TRANSPORTER.defaultState()
            };
            double temperature;

            void build() {
                throughTurn();
                for (int lane = 0; lane < 4; lane++) buildLane(lane, materials[lane]);
                put(a, in(3).south(), Blocks.BARREL.defaultBlockState());
                put(a, last(3).west(), Blocks.BARREL.defaultBlockState());
            }

            void buildLane(int lane, BlockState pipe) {
                line(lane, pipe);
                put(b, out(lane).north(), pipe);
                put(b, out(lane).north(2), pipe);
                put(a, last(lane), pipe);
            }

            boolean check(int t) {
                if (t == 30) {
                    var from = (Container) a.getBlockEntity(in(3).south());
                    var transport = tx(a, in(3));
                    transport.setConnectionTypeRaw(Direction.SOUTH, ConnectionType.PULL);
                    transport.refreshConnections();
                    from.setItem(0, new ItemStack(Items.EMERALD, 2));
                    water(a, in(0)).insert(new FluidStack(Fluids.WATER, 1200), Action.EXECUTE, AutomationType.INTERNAL);
                    cable(a, in(1)).insert(900, Action.EXECUTE, AutomationType.INTERNAL);
                    tube(a, in(2)).insert(new ChemicalStack(MekanismChemicals.HYDROGEN, 630), Action.EXECUTE, AutomationType.INTERNAL);
                }
                if (t == 300) {
                    int stored = water(a, in(0)).getFluidAmount() + water(b, out(0)).getFluidAmount();
                    int delivered = water(a, last(0)).getFluidAmount();
                    helper.assertTrue(delivered > 0 && stored + delivered == 1200, "chained fluid " + stored + "/" + delivered);
                    long power = cable(a, last(1)).getEnergy();
                    helper.assertTrue(power > 0 && cable(a, in(1)).getEnergy() + cable(b, out(1)).getEnergy() + power == 900,
                            "chained power " + power);
                    long gas = tube(a, last(2)).getStored();
                    helper.assertTrue(gas > 0 && tube(a, in(2)).getStored() + tube(b, out(2)).getStored() + gas == 630,
                            "chained hydrogen " + gas);
                    var from = (Container) a.getBlockEntity(in(3).south());
                    var to = (Container) a.getBlockEntity(last(3).west());
                    helper.assertTrue(from.isEmpty() && to.countItem(Items.EMERALD) == 2,
                            "chained items " + from.countItem(Items.EMERALD) + "/" + to.countItem(Items.EMERALD));
                    buildLane(3, MekanismBlocks.BASIC_THERMODYNAMIC_CONDUCTOR.defaultState());
                }
                if (t == 325) {
                    temperature = heat(a, last(3)).getTemperature();
                    heat(a, in(3)).handleHeat(1000000);
                }
                if (t < 380) return false;
                helper.assertTrue(heat(a, last(3)).getTemperature() > temperature + .001, "no heat beyond second gate");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_undo", timeoutTicks = 300)
    public static void anchorUndoReconnectsCable(GameTestHelper helper) {
        new Rig(helper, false, false) {
            Runnable undo;
            void build() { line(0, MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState()); }
            boolean check(int t) {
                if (t == 20) cable(a,in(0)).insert(1200, Action.EXECUTE, AutomationType.INTERNAL);
                if (t == 40) {
                    helper.assertTrue(!cable(b,out(0)).isEmpty(), "initial cable edge");
                    undo = com.aeroportal.anchor.DeletionGameTest.disconnect(helper,pair);
                    cable(b,out(0)).setEmpty();
                }
                if (t == 62) {
                    helper.assertTrue(cable(b,out(0)).isEmpty() && tx(a,in(0)).getConnectionType(Direction.NORTH)
                            == ConnectionType.NONE, "removed cable edge remained active");
                    undo.run();
                }
                if (t < 86) return false;
                helper.assertTrue(!cable(b,out(0)).isEmpty(), "restored cable edge not conducting");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_cut", timeoutTicks = 600)
    public static void modeBreakAndRelink(GameTestHelper helper) {
        new Rig(helper, false, false) {
            void build() {
                line(0, MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState());
                put(a, in(1), MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState());
                put(b, out(1), MekanismBlocks.BASIC_PRESSURIZED_TUBE.defaultState());
            }
            boolean check(int t) {
                var src = tx(a, in(0));
                if (t == 20) {
                    helper.assertTrue(tx(a, in(1)).getConnectionType(Direction.NORTH) == ConnectionType.NONE,
                            "fluid and chemical pipes must not connect");
                    src.setConnectionTypeRaw(Direction.NORTH, ConnectionType.NONE);
                    src.refreshConnections();
                    cable(a, in(0)).insert(900, Action.EXECUTE, AutomationType.INTERNAL);
                }
                if (t == 36) {
                    helper.assertTrue(cable(b, out(0)).isEmpty(), "closed face leaked power");
                    src.setConnectionTypeRaw(Direction.NORTH, ConnectionType.NORMAL);
                    src.refreshConnections();
                }
                if (t == 63) {
                    helper.assertTrue(!cable(b, out(0)).isEmpty(), "reopened face did not connect");
                    AeroPortals.links().removePair(pair);
                    cable(b, out(0)).setEmpty();
                }
                if (t == 85) {
                    helper.assertTrue(cable(b, out(0)).isEmpty() && src.getConnectionType(Direction.NORTH) == ConnectionType.NONE,
                            "stale cable edge after portal removal");
                    link(a, mouth(start, 1), b, mouth(end, -1));
                }
                if (t < 106) return false;
                helper.assertTrue(!cable(b, out(0)).isEmpty(), "existing pipes did not reconnect after new portal");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_create_chain", timeoutTicks = 2500)
    public static void createPumpAcrossTwoGates(GameTestHelper helper) {
        new Rig(helper, false, true) {
            void build() {
                throughTurn();
                drive();
                line(0, straight());
                put(b, out(0).north(), straight());
                put(b, out(0).north(2), straight());
                put(a, last(0), AllBlocks.FLUID_PIPE.getDefaultState()
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.EAST, true)
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WEST, true));
                put(a, last(0).west(), AllBlocks.FLUID_TANK.getDefaultState());
            }
            boolean check(int t) {
                var source = tank(a, in(0).south(2), Direction.NORTH);
                var dest = tank(a, last(0).west(), Direction.EAST);
                if (t == 20) source.fill(new FluidStack(Fluids.WATER, 1600), IFluidHandler.FluidAction.EXECUTE);
                if (t == 125) {
                    helper.assertTrue(dest.getFluidInTank(0).getAmount() == 1600 && source.getFluidInTank(0).isEmpty(),
                            "turned remote route did not fill the destination: " + dest.getFluidInTank(0));
                    var pump = in(0).south();
                    a.setBlockAndUpdate(pump, a.getBlockState(pump).setValue(PumpBlock.FACING, Direction.SOUTH));
                    ((PumpBlockEntity)a.getBlockEntity(pump)).updatePressureChange();
                }
                if (t < 240) return false;
                helper.assertTrue(source.getFluidInTank(0).getAmount() == 1600 && dest.getFluidInTank(0).isEmpty(),
                        "reverse pump did not bring back all water: " + source.getFluidInTank(0));
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_mixed", timeoutTicks = 2500)
    public static void createToMechanicalPipe(GameTestHelper helper) {
        new Rig(helper, true, true) {
            void build() {
                drive();
                put(a, in(0), straight());
                put(b, out(0), MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState());
                put(b, out(0).north(), AllBlocks.FLUID_TANK.getDefaultState());
            }
            boolean check(int t) {
                var source = tank(a, in(0).south(2), Direction.NORTH);
                var dest = tank(b, out(0).north(), Direction.SOUTH);
                if (t == 20) source.fill(new FluidStack(Fluids.WATER, 1200), IFluidHandler.FluidAction.EXECUTE);
                if (t < 130) return false;
                helper.assertTrue(dest.getFluidInTank(0).getAmount() == 1200 && source.getFluidInTank(0).isEmpty(),
                        "Create -> Mekanism tank delivery " + source.getFluidInTank(0) + " / " + dest.getFluidInTank(0));
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_mixed_reverse", timeoutTicks = 2500)
    public static void mechanicalPipeFeedsCreateAndDisconnects(GameTestHelper helper) {
        new Rig(helper, false, true) {
            void build() {
                put(a, in(0), MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState());
                put(b, out(0), straight());
                put(b, out(0).north(), AllBlocks.FLUID_TANK.getDefaultState());
            }
            boolean check(int t) {
                var source = water(a, in(0));
                var dest = tank(b, out(0).north(), Direction.SOUTH);
                if (t == 20 || t == 54) source.insert(new FluidStack(Fluids.WATER, 600), Action.EXECUTE, AutomationType.INTERNAL);
                if (t == 45) {
                    helper.assertTrue(dest.getFluidInTank(0).getAmount() == 600 && source.isEmpty(),
                            "Mek to Create delivery failed " + dest.getFluidInTank(0));
                    b.setBlockAndUpdate(out(0), Blocks.AIR.defaultBlockState());
                }
                if (t == 72) {
                    helper.assertTrue(dest.getFluidInTank(0).getAmount() == 600 && source.getFluidAmount() == 600,
                            "a removed pipe must not pass fluid");
                    b.setBlockAndUpdate(out(0), straight());
                }
                if (t < 104) return false;
                helper.assertTrue(dest.getFluidInTank(0).getAmount() == 1200 && source.isEmpty(),
                        "replacement pipe did not restore mixed delivery");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_spout", timeoutTicks = 600)
    public static void pumpIntoOpenEndBeyondPortal(GameTestHelper helper) {
        new Rig(helper, true, false) {
            void build() {
                drive();
                line(0, straight());
                var basin = out(0).north();
                for (var side : Direction.values()) {
                    if (side != Direction.SOUTH && side != Direction.UP) put(b, basin.relative(side), Blocks.STONE.defaultBlockState());
                }
                put(b, basin, Blocks.AIR.defaultBlockState());
            }
            boolean check(int t) {
                var source = tank(a, in(0).south(2), Direction.NORTH);
                if (t == 20) source.fill(new FluidStack(Fluids.WATER, 1000), IFluidHandler.FluidAction.EXECUTE);
                if (t < 100) return false;
                helper.assertTrue(source.getFluidInTank(0).isEmpty() && b.getFluidState(out(0).north()).isSource()
                                && a.getFluidState(in(0).north()).isEmpty(),
                        "expected water at remote outlet; source=" + source.getFluidInTank(0)
                                + " local=" + a.getFluidState(in(0).north()) + " remote=" + b.getFluidState(out(0).north())
                                + " state=" + b.getBlockState(out(0)));
                return true;
            }
        }.tick();
    }

    private static mekanism.api.fluid.IExtendedFluidTank water(ServerLevel world, BlockPos pos) {
        return ((MechanicalPipe) tx(world, pos)).getTransmitterNetwork().fluidTank;
    }

    private static mekanism.api.energy.IEnergyContainer cable(ServerLevel world, BlockPos pos) {
        return ((UniversalCable) tx(world, pos)).getTransmitterNetwork().energyContainer;
    }

    private static mekanism.api.chemical.IChemicalTank tube(ServerLevel world, BlockPos pos) {
        return ((PressurizedTube) tx(world, pos)).getTransmitterNetwork().chemicalTank;
    }

    private static mekanism.api.heat.IHeatCapacitor heat(ServerLevel world, BlockPos pos) {
        return ((ThermodynamicConductor) tx(world, pos)).buffer;
    }

    private static BlockState straight() {
        return AllBlocks.FLUID_PIPE.getDefaultState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.NORTH, true)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SOUTH, true);
    }

    private static IFluidHandler tank(ServerLevel level, BlockPos pos, Direction side) {
        return level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
    }

    @GameTest(template = "portal_platform", batch = "pipe_remote_loading", timeoutTicks = 3400)
    public static void playerAtFirstMouthWakesFarEndOfChain(GameTestHelper helper) {
        // GameTest force-loads its own template. Start outside those chunks so
        // the first cable has no player or permanent ticket before the observer joins.
        new Rig(helper, true, true, 1024) {
            final BlockPos far = start.east(4096);
            int waiting = -1;
            void build() {
                var pipe = MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState();
                warm(a, far);
                a.getChunkAt(far);
                link(b, mouth(end.north(2), 1), a, mouth(far, -1));
                line(0, pipe);
                put(b, end.north(), pipe);
                put(b, end.north(2), pipe);
                put(a, far, pipe);
            }

            boolean check(int t) {
                if (t == 20) {
                    var chunk = new ChunkPos(far);
                    a.getChunkSource().removeRegionTicket(TICKET, chunk, 3, chunk);
                }
                if (waiting < 0) {
                    if (t >= 1100) helper.fail("far end never unloaded, ticket="
                            + a.getChunkSource().getChunkDebugData(new ChunkPos(far)).replace('\n', ' ')
                            + " forced=" + a.getForcedChunks().contains(ChunkPos.asLong(start)));
                    if (t < 100 || a.hasChunkAt(far)) return false;
                    waiting = t;
                    observer(a, start.south(6));
                    cable(a, start).insert(800, Action.EXECUTE, AutomationType.INTERNAL);
                }
                helper.assertTrue(t - waiting < 1250, "last cable never woke up, loaded=" + a.hasChunkAt(far));
                if (!a.isPositionEntityTicking(far) || !(a.getBlockEntity(far) instanceof TileEntityTransmitter tile)
                        || !tile.getTransmitter().hasTransmitterNetwork()) return false;
                return cable(a, far).getEnergy() > 0;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_conservation", timeoutTicks = 600)
    public static void incompatibleBuffersAndOneWayModes(GameTestHelper helper) {
        new Rig(helper, true, false) {
            void build() {
                line(0, MekanismBlocks.BASIC_MECHANICAL_PIPE.defaultState());
                line(1, MekanismBlocks.BASIC_PRESSURIZED_TUBE.defaultState());
                line(2, MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState());
            }
            boolean check(int t) {
                if (t == 20) {
                    water(a, in(0)).insert(new FluidStack(Fluids.WATER, 400), Action.EXECUTE, AutomationType.INTERNAL);
                    water(b, out(0)).insert(new FluidStack(Fluids.LAVA, 60), Action.EXECUTE, AutomationType.INTERNAL);
                    tube(a, in(1)).insert(new ChemicalStack(MekanismChemicals.HYDROGEN, 350), Action.EXECUTE, AutomationType.INTERNAL);
                    tube(b, out(1)).insert(new ChemicalStack(MekanismChemicals.OXYGEN, 30), Action.EXECUTE, AutomationType.INTERNAL);
                    tx(a, in(2)).setConnectionTypeRaw(Direction.NORTH, ConnectionType.PUSH);
                    tx(a, in(2)).refreshConnections();
                    cable(b, out(2)).insert(40, Action.EXECUTE, AutomationType.INTERNAL);
                }
                if (t == 38) {
                    helper.assertTrue(cable(a, in(2)).isEmpty(), "push-only connection took energy");
                    cable(a, in(2)).insert(250, Action.EXECUTE, AutomationType.INTERNAL);
                }
                if (t < 60) return false;
                helper.assertTrue(cable(b, out(2)).getEnergy() == 290 && cable(a, in(2)).isEmpty(), "directed energy transfer");
                helper.assertTrue(water(a, in(0)).getFluidAmount() == 400 && water(b, out(0)).getFluidAmount() == 60,
                        "water and lava must stay separate");
                helper.assertTrue(tube(a, in(1)).getStored() == 350 && tube(b, out(1)).getStored() == 30,
                        "oxygen and hydrogen must stay separate");
                return true;
            }
        }.tick();
    }

    @GameTest(template = "portal_platform", batch = "pipe_mek_outputs", timeoutTicks = 2500)
    public static void mekNetworksSupplyRealConsumers(GameTestHelper helper) {
        new Rig(helper, false, true) {
            void build() {
                line(0, MekanismBlocks.BASIC_UNIVERSAL_CABLE.defaultState());
                line(2, MekanismBlocks.BASIC_PRESSURIZED_TUBE.defaultState());
                // Both machines eject at the front. Face north so the south face
                // touched by the incoming pipe is an input.
                put(b, out(0).north(), input(MekanismBlocks.BASIC_ENERGY_CUBE.defaultState()));
                put(b, out(2).north(), input(MekanismBlocks.BASIC_CHEMICAL_TANK.defaultState()));
            }
            void configure(BlockPos pos, mekanism.common.lib.transmitter.TransmissionType type) {
                var machine = (mekanism.common.tile.prefab.TileEntityConfigurableMachine) b.getBlockEntity(pos);
                var face = mekanism.api.RelativeSide.BACK;
                var config = machine.getConfig();
                config.getConfig(type).setDataType(mekanism.common.tile.component.config.DataType.INPUT, face);
                config.sideChanged(type, face);
            }
            BlockState input(BlockState state) {
                var horizontal = net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING;
                var all = net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING;
                return state.setValue(state.hasProperty(horizontal) ? horizontal : all, Direction.NORTH);
            }
            boolean check(int t) {
                if (t == 36) {
                    // Raw setBlock does not apply the item components with Mekanism's
                    // default side configuration. Enable the input as a player would.
                    configure(out(0).north(), mekanism.common.lib.transmitter.TransmissionType.ENERGY);
                    configure(out(2).north(), mekanism.common.lib.transmitter.TransmissionType.CHEMICAL);
                }
                if (t == 20) {
                    cable(a, in(0)).insert(400, Action.EXECUTE, AutomationType.INTERNAL);
                    tube(a, in(2)).insert(new ChemicalStack(MekanismChemicals.HYDROGEN, 500),
                            Action.EXECUTE, AutomationType.INTERNAL);
                }
                if (t < 85) return false;
                var cube = (mekanism.common.tile.TileEntityEnergyCube) b.getBlockEntity(out(0).north());
                var tank = (mekanism.common.tile.TileEntityChemicalTank) b.getBlockEntity(out(2).north());
                helper.assertTrue(cube.getEnergyContainer().getEnergy() == 400 && cable(a, in(0)).isEmpty()
                                && cable(b, out(0)).isEmpty(), "energy cube: " + cube.getEnergyContainer().getEnergy()
                                + " facing=" + cube.getDirection() + " cables=" + cable(a,in(0)).getEnergy() + "/"
                                + cable(b,out(0)).getEnergy() + " gas=" + tank.getChemicalTank().getStored()
                                + " acceptors=" + tx(b,out(0)).getTransmitterNetwork().getAcceptorCount());
                helper.assertTrue(tank.getChemicalTank().getStored() == 500 && tube(a, in(2)).isEmpty()
                                && tube(b, out(2)).isEmpty(), "chemical tank: " + tank.getChemicalTank().getStored());
                return true;
            }
        }.tick();
    }

    private static Transmitter<?, ?, ?> tx(ServerLevel level, BlockPos pos) {
        return ((TileEntityTransmitter) level.getBlockEntity(pos)).getTransmitter();
    }

    private abstract static class Rig {
        final GameTestHelper helper;
        final ServerLevel a, b;
        final BlockPos start, end;
        final boolean inside;
        final List<Runnable> cleanup = new ArrayList<>();
        int step;
        UUID pair;
        BlockPos last(int lane) { return start.east(12).above(lane).west(inside ? 0 : 1); }
        void throughTurn() {
            var pos = start.east(12);
            var turn = PortalEndpoint.world(new Vector3d(pos.getX() + .5, pos.getY(), pos.getZ() - 1),
                    new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 3, 4);
            link(b, mouth(out(0).north(inside ? 2 : 3), 1), a, turn);
        }
        void drive() {
            put(a, in(0).south(), AllBlocks.MECHANICAL_PUMP.getDefaultState().setValue(PumpBlock.FACING, Direction.NORTH));
            var gear = in(0).south().west();
            put(a, gear, AllBlocks.COGWHEEL.getDefaultState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS, Direction.Axis.Z));
            put(a, gear.south(), AllBlocks.CREATIVE_MOTOR.getDefaultState()
                    .setValue(com.simibubi.create.content.kinetics.motor.CreativeMotorBlock.FACING, Direction.NORTH));
            ((com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity)
                    a.getBlockEntity(gear.south())).generatedSpeed.setValue(64);
            put(a, in(0).south(2), AllBlocks.FLUID_TANK.getDefaultState());
        }

        Rig(GameTestHelper helper, boolean inside, boolean nether) {
            this(helper, inside, nether, 0);
        }

        Rig(GameTestHelper helper, boolean inside, boolean nether, int offset) {
            this.helper = helper;
            this.inside = inside;
            a = helper.getLevel();
            b = nether ? a.getServer().getLevel(Level.NETHER) : a;
            start = helper.absolutePos(new BlockPos(2, 110, 2)).east(offset);
            end = nether ? new BlockPos(328, 175, 328) : start.offset(12, 0, -8);
            warm(a, start);
            warm(b, end);
            warm(a, start.east(12));
            a.getChunkAt(start);
            a.getChunkAt(start.east(12));
            if (a == b) b.getChunkAt(end);
            if (nether) {
                var center = new ChunkPos(end);
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++)
                    b.getChunk(center.x + x, center.z + z);
            }
        }

        void observer(ServerLevel level, BlockPos pos) {
            var profile = new com.mojang.authlib.GameProfile(UUID.randomUUID(), "PipeObserver");
            var player = new net.minecraft.server.level.ServerPlayer(level.getServer(), level, profile,
                    net.minecraft.server.level.ClientInformation.createDefault());
            var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND) {
                @Override public void send(net.minecraft.network.protocol.Packet<?> packet,
                                           net.minecraft.network.PacketSendListener listener, boolean flush) {}
            };
            var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
            net.neoforged.neoforge.network.registration.NetworkRegistry.configureMockConnection(connection);
            new net.minecraft.server.network.ServerGamePacketListenerImpl(level.getServer(), connection, player,
                    net.minecraft.server.network.CommonListenerCookie.createInitial(profile, false));
            player.setPos(net.minecraft.world.phys.Vec3.atCenterOf(pos));
            player.setNoGravity(true);
            level.addNewPlayer(player);
            cleanup.add(() -> {
                player.discard();
                player.getTextFilter().leave();
                channel.finishAndReleaseAll();
            });
        }

        void warm(ServerLevel level, BlockPos pos) {
            var chunk = new ChunkPos(pos);
            level.getChunkSource().addRegionTicket(TICKET, chunk, 3, chunk);
            cleanup.add(() -> level.getChunkSource().removeRegionTicket(TICKET, chunk, 3, chunk));
        }

        BlockPos in(int lane) { return start.above(lane).south(inside ? 0 : 1); }
        BlockPos out(int lane) { return end.above(lane).north(inside ? 0 : 1); }
        void line(int lane, BlockState pipe) {
            put(a, in(lane), pipe);
            put(b, out(lane), pipe);
        }
        void put(ServerLevel level, BlockPos pos, BlockState state) {
            var old = level.getBlockState(pos);
            cleanup.add(() -> level.setBlockAndUpdate(pos, old));
            level.setBlockAndUpdate(pos, state);
        }
        PortalEndpoint mouth(BlockPos p, int sign) {
            return PortalEndpoint.world(new Vector3d(p.getX() + (sign > 0 ? -1 : 2), p.getY(), p.getZ() + .5),
                    new Vector3d(sign, 0, 0), new Vector3d(0, 1, 0), 3, 4);
        }
        UUID link(ServerLevel left, PortalEndpoint x, ServerLevel right, PortalEndpoint y) {
            var id = AeroPortals.links().createPair(x, y, left.dimension(), right.dimension()).pairId();
            cleanup.add(() -> AeroPortals.links().removePair(id));
            return id;
        }
        void tick() {
            try {
                if (b != a) b.resetEmptyTime();
                if (!a.isPositionEntityTicking(start.east(12)) || !a.isPositionEntityTicking(start) || !b.isPositionEntityTicking(end)) {
                    helper.runAfterDelay(1, this::tick);
                    return;
                }
                if (step == 0) {
                    pair = link(a, mouth(start, 1), b, mouth(end, -1));
                    build();
                }
                if (step >= 20 && check(step)) {
                    close();
                    helper.succeed();
                } else {
                    step++;
                    helper.runAfterDelay(1, this::tick);
                }
            } catch (RuntimeException | AssertionError e) {
                close();
                throw e;
            }
        }
        void close() { cleanup.reversed().forEach(Runnable::run); cleanup.clear(); }
        abstract void build();
        abstract boolean check(int t);
    }
}
