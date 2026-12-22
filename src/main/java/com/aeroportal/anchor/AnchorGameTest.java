package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.net.AnchorRequest.Action;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.registry.ModDataComponents;
import com.aeroportal.registry.ModItems;
import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Exercises the same command processor as the network, with real server worlds and registered items. */
@GameTestHolder(AeroPortals.MODID)
@PrefixGameTestTemplate(false)
public final class AnchorGameTest {
    private AnchorGameTest() {}

    @GameTest(template = "portalremovalgametest.portal_platform", batch = "anchor_editor", timeoutTicks = 80)
    public static void validatesCursorAndOwner(GameTestHelper h) {
        var links = AeroPortals.links();
        int seq = 1;
        var base = Vec3.atCenterOf(h.absolutePos(new BlockPos(2, 4, 2)));
        ServerPlayer author = user(h, "AnchorAuthor", base.add(0,0,-2));
        ServerPlayer other = user(h, "AnchorOther", base.add(0,0,-2));
        var start = request(author, 1, base, null);
        h.assertTrue(AnchorServer.apply(author, start).issue() == AnchorMath.Issue.OK, "first rejected");
        h.assertTrue(AnchorServer.apply(author, start).issue() == AnchorMath.Issue.STALE, "duplicate progressed");
        var rev = AnchorPlan.of(author.getMainHandItem()).revision();
        for (var p : new Vec3[]{base, base.add(0, 0, 80), new Vec3(Double.NaN, 0, 0), base.add(34, 0, 0)}) {
            var trial = request(author, ++seq, p, null);
            h.assertTrue(AnchorServer.apply(author, trial).issue() != AnchorMath.Issue.OK, "bad coordinate accepted");
            h.assertTrue(AnchorPlan.of(author.getMainHandItem()).revision().equals(rev), "failure discarded progress");
        }
        var previous = request(author, ++seq, base.add(1,0,0), null);
        var wrong = new AnchorRequest(++seq, 0, rev, Level.NETHER, Action.CONFIRM, previous.aim());
        h.assertTrue(AnchorServer.apply(author, wrong).issue() == AnchorMath.Issue.STALE, "wrong dimension accepted");
        h.assertTrue(AnchorServer.apply(author, previous).issue() == AnchorMath.Issue.STALE, "reordered packet accepted");
        int n = links.all().size();
        for (var p : new Vec3[]{base.add(2,0,0),base.add(0,2,0),base.add(4,0,0),base.add(5,0,0),base.add(4,1,0)}) {
            var result = AnchorServer.apply(author, request(author, ++seq, p, null));
            h.assertTrue(result.issue() == AnchorMath.Issue.OK, "six clicks failed at "+p+" "+result.issue());
        }
        h.assertTrue(links.all().size()==n+2, "expected one pair");
        var pair = links.all().stream().filter(l -> links.data().editable(l.id(),author.getUUID(),false)).toList();
        h.assertTrue(pair.size()==2, "pair not owned by creator");
        try {
            var link=pair.getFirst();
            h.assertTrue(Math.abs(link.b().width()-2)<1e-6 && Math.abs(link.b().height()-2)<1e-6,"B not constrained");
            for (var mode : new AnchorPlan.Mode[]{AnchorPlan.Mode.MOVE,AnchorPlan.Mode.COPY,AnchorPlan.Mode.REMOVE}) {
                other.getMainHandItem().set(ModDataComponents.ANCHOR_PLAN.get(),
                        new AnchorPlan(UUID.randomUUID(), mode, null, null, null));
                var rejected = AnchorServer.apply(other, request(other,++seq,base,link.id()));
                h.assertTrue(rejected.issue()==AnchorMath.Issue.DENIED, "foreign edit "+mode+" returned "+rejected.issue());
            }
            h.assertTrue(links.all().size()==n+2, "rejected edit changed the world");
        } finally {
            links.removePair(pair.getFirst().pairId());
        }
        h.succeed();
    }

    private static ServerPlayer user(GameTestHelper h, String name, Vec3 pos) {
        var player = new ServerPlayer(h.getLevel().getServer(), h.getLevel(), new GameProfile(UUID.randomUUID(),name),
                ClientInformation.createDefault());
        player.setPos(pos);
        player.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(ModItems.PORTAL_CONNECTOR.get()));
        return player;
    }

    private static AnchorRequest request(ServerPlayer player, int id, Vec3 p, UUID target) {
        return new AnchorRequest(id, player.getInventory().selected, AnchorPlan.of(player.getMainHandItem()).revision(),
                player.level().dimension(), Action.CONFIRM, new Aim(p, new Vec3(0,0,1), null, null, Direction.UP, target));
    }
}
