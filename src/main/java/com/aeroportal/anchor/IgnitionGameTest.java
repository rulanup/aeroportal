package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.FrameGlow;
import com.aeroportal.registry.ModBlocks;
import com.aeroportal.registry.ModItems;
import com.mojang.authlib.GameProfile;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder(AeroPortals.MODID)
@PrefixGameTestTemplate(false)
public final class IgnitionGameTest {
    private static final String PLATFORM = "portalremovalgametest.portal_platform";
    private static final int AFTER = FrameGlow.TRACE + FrameGlow.OPEN + 3;

    private static ServerPlayer user(ServerLevel level, UUID id) {
        var p = new ServerPlayer(level.getServer(), level, new GameProfile(id, "Igniter"),
                ClientInformation.createDefault());
        p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.FLINT_AND_STEEL));
        return p;
    }

    private static BlockPos frame(ServerLevel level, BlockPos base, int width) {
        for (int x = 0; x <= width+1; x++) for (int y = 0; y < 5; y++) {
            var block = x == 0 || x == width+1 || y == 0 || y == 4 ? ModBlocks.PORTAL_FRAME.get() : Blocks.AIR;
            level.setBlock(base.offset(x,y,0), block.defaultBlockState(), 3);
        }
        return base;
    }

    private static boolean click(ServerPlayer p, BlockPos pos, Direction face) {
        p.setPos(Vec3.atCenterOf(pos).add(1,-1,2));
        var hit = new BlockHitResult(Vec3.atCenterOf(pos).relative(face,.5), face, pos, false);
        var event = new PlayerInteractEvent.RightClickBlock(p, InteractionHand.MAIN_HAND, pos, hit);
        NeoForge.EVENT_BUS.post(event);
        return event.isCanceled();
    }

    private static void ignite(GameTestHelper h, ServerPlayer p, BlockPos base, int expected) {
        h.assertTrue(click(p, base.above(), Direction.EAST), "flint event fell through");
        h.assertTrue(p.getMainHandItem().getDamageValue() == expected,
                "unexpected flint damage at " + base + " expected " + expected);
    }

    private static int owned(ServerPlayer p) {
        var links = AeroPortals.links();
        return (int)links.all().stream().filter(l -> links.data().editable(l.id(), p.getUUID(), false)).count();
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void independentPairsAndRemoval(GameTestHelper h) {
        var l = h.getLevel();
        var a = frame(l, h.absolutePos(new BlockPos(1,2,1)), 2);
        var b = frame(l, a.south(4), 2);
        var c = frame(l, a.east(5), 2);
        var d = frame(l, b.east(5), 2);
        var one = user(l, UUID.randomUUID());
        var two = user(l, UUID.randomUUID());
        two.getAbilities().instabuild = true;
        ignite(h, one, a, 1);
        ignite(h, two, a, 0);
        ignite(h, two, c, 0);
        ignite(h, one, b, 1);
        click(two, d.east(), Direction.UP);
        h.assertTrue(owned(one) == 0 && owned(two) == 0, "portal opened before sweep");
        h.runAfterDelay(AFTER, () -> {
            h.assertTrue(owned(one) == 2 && owned(two) == 2, "independent pairs missing");
            h.assertTrue(two.getMainHandItem().getDamageValue() == 0, "creative consumed durability");
            ignite(h, one, a, 2);
            l.removeBlock(a.above(4), false);
            h.assertTrue(owned(one) == 0 && owned(two) == 2, "incorrect cascade");
            l.removeBlock(d, false);
            h.assertTrue(owned(two) == 0, "second pair still live");
            h.succeed();
        });
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void crossDimension(GameTestHelper h) {
        var l = h.getLevel();
        var nether = l.getServer().getLevel(Level.NETHER);
        var a = frame(l, h.absolutePos(new BlockPos(2,2,2)), 2);
        var b = frame(nether, new BlockPos(a.getX(), 100, a.getZ()), 2);
        UUID id = UUID.randomUUID();
        var first = user(l, id);
        var second = user(nether, id);
        ignite(h, first, a, 1);
        ignite(h, second, b, 0);
        h.runAfterDelay(AFTER, () -> {
            var links = AeroPortals.links();
            var pair = links.all().stream().filter(link -> links.data().editable(link.id(), id, false)).toList();
            h.assertTrue(pair.size() == 2 && pair.getFirst().pairId().equals(pair.getLast().pairId())
                    && pair.stream().anyMatch(p -> p.dimA().equals(l.dimension()) && p.dimB().equals(Level.NETHER))
                    && pair.stream().anyMatch(p -> p.dimB().equals(l.dimension()) && p.dimA().equals(Level.NETHER)),
                    "expected inverse cross-dimension links");
            h.assertTrue(second.getMainHandItem().getDamageValue() == 1, "second ignition cost");
            nether.removeBlock(b.above(), false);
            h.assertTrue(owned(first) == 0, "cross-dimension removal");
            h.succeed();
        });
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void invalidAndCancelled(GameTestHelper h) {
        var l = h.getLevel();
        var a = frame(l, h.absolutePos(new BlockPos(1,2,1)), 2);
        var b = frame(l, a.south(4), 3);
        var p = user(l, UUID.randomUUID());
        l.setBlock(a, Blocks.OBSIDIAN.defaultBlockState(), 3);
        h.assertTrue(!click(p, a, Direction.UP), "obsidian intercepted");
        ignite(h, p, a, 0);
        frame(l, a, 2);
        l.setBlock(a.east(2).above(2), Blocks.STONE.defaultBlockState(), 3);
        ignite(h, p, a, 0);
        l.removeBlock(a.east(2).above(2), false);
        p.getAbilities().mayBuild = false;
        ignite(h, p, a, 0);
        p.getAbilities().mayBuild = true;
        click(p, a.above(), Direction.SOUTH);
        ignite(h, p, a, 1);
        ignite(h, p, a, 1);
        ignite(h, p, b, 1);
        p.setShiftKeyDown(true);
        ignite(h, p, a, 1);
        p.setShiftKeyDown(false);
        ignite(h, p, b, 2);
        l.removeBlock(b, false);
        ignite(h, p, a, 3);
        l.removeBlock(a, false);
        h.assertTrue(owned(p) == 0, "invalid pairing succeeded");
        h.succeed();
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void interruptedSweep(GameTestHelper h) {
        var l = h.getLevel();
        var a = frame(l, h.absolutePos(new BlockPos(1,2,1)), 2);
        var b = frame(l, a.south(4), 2);
        var p = user(l, UUID.randomUUID());
        ignite(h, p, a, 1);
        ignite(h, p, b, 1);
        l.setBlock(a.east().above(2), Blocks.STONE.defaultBlockState(), 3);
        h.runAfterDelay(AFTER, () -> {
            h.assertTrue(owned(p) == 0 && p.getMainHandItem().getDamageValue() == 1, "blocked during sweep");
            h.succeed();
        });
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void offhandTimeoutAndWireFormat(GameTestHelper h) {
        var l = h.getLevel();
        BlockPos a = frame(l, h.absolutePos(new BlockPos(1,2,1)), 2);
        var p = user(l, UUID.randomUUID());
        var tool = p.getMainHandItem();
        p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        p.setItemInHand(InteractionHand.OFF_HAND, tool);
        var hit = new BlockHitResult(Vec3.atCenterOf(a.above()).add(.5,0,0), Direction.EAST, a.above(), false);
        var event = new PlayerInteractEvent.RightClickBlock(p, InteractionHand.OFF_HAND, a.above(), hit);
        NeoForge.EVENT_BUS.post(event);
        h.assertTrue(event.isCanceled() && tool.getDamageValue() == 1, "offhand ignition");
        long until = l.getServer().overworld().getGameTime() + FrameIgnition.TIMEOUT;
        var next = user(l, UUID.randomUUID());
        FrameIgnition.expire(l.getServer(), p.getUUID(), until - 1);
        ignite(h, next, a, 0);
        FrameIgnition.expire(l.getServer(), p.getUUID(), until);
        ignite(h, next, a, 1);

        var end = IgnitionFrame.scan(next, a.above(), Direction.EAST).frame().side().endpoint();
        var packet = new FrameGlow(next.getUUID(), l.dimension().location(), end, FrameGlow.Phase.OPENING);
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            FrameGlow.CODEC.encode(buffer, packet);
            h.assertTrue(packet.equals(FrameGlow.CODEC.decode(buffer)) && !buffer.isReadable(), "light codec");
        } finally {
            buffer.release();
        }
        l.removeBlock(a, false);
        h.succeed();
    }

    @GameTest(template = PLATFORM, batch = "ignition")
    public static void survivalRecipes(GameTestHelper h) {
        var l = h.getLevel();
        var a = Items.AMETHYST_SHARD;
        var n = Items.NETHERITE_INGOT;
        var i = Items.IRON_INGOT;
        var grid = CraftingInput.of(3, 3, List.of(a,Items.ENDER_EYE,a,n,Items.NETHER_STAR,n,a,Items.ECHO_SHARD,a)
                .stream().map(ItemStack::new).toList());
        var result = l.getRecipeManager().getRecipeFor(RecipeType.CRAFTING, grid, l).orElseThrow()
                .value().assemble(grid, l.registryAccess());
        h.assertTrue(result.is(ModItems.PORTAL_CONNECTOR.get()) && result.getCount() == 1, "anchor recipe");
        var early = CraftingInput.of(3, 3, List.of(i,i,i,i,Items.ENDER_PEARL,i,i,i,i)
                .stream().map(ItemStack::new).toList());
        var frames = l.getRecipeManager().getRecipeFor(RecipeType.CRAFTING, early, l).orElseThrow()
                .value().assemble(early, l.registryAccess());
        h.assertTrue(frames.is(ModItems.PORTAL_FRAME.get()) && frames.getCount() == 8, "frame recipe");
        h.succeed();
    }
}
