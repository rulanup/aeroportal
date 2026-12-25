package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.manager.ManagerProtocol;
import com.aeroportal.manager.ManagerServer;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.net.AnchorRequest.Action;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.registry.ModBlocks;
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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.aeroportal.manager.ManagerProtocol.Action.*;

@GameTestHolder(AeroPortals.MODID)
@PrefixGameTestTemplate(false)
public final class DeletionGameTest {
    private static final String SITE = "portalremovalgametest.portal_platform";
    private static int sequence;

    private static ServerPlayer user(GameTestHelper h) {
        var level = h.getLevel();
        var p = new ServerPlayer(level.getServer(),level,new GameProfile(UUID.randomUUID(),"AnchorDelete"),
                ClientInformation.createDefault());
        var stack = new ItemStack(ModItems.PORTAL_CONNECTOR.get());
        stack.set(ModDataComponents.ANCHOR_PLAN.get(),
                new AnchorPlan(UUID.randomUUID(), AnchorPlan.Mode.REMOVE,null,null,null));
        p.setItemInHand(InteractionHand.MAIN_HAND, stack);
        p.setPos(Vec3.atCenterOf(h.absolutePos(new BlockPos(3,22,3))));
        p.setXRot(-90);
        return p;
    }

    private static PortalLinkManager.PortalPair pair(ServerPlayer p, boolean cross) {
        var links = AeroPortals.links();
        var a = Side.start(p.level().dimension(),null,p.position().add(0,0,2))
                .shape(new Vec3(2,0,0),new Vec3(0,2,0));
        var b = Side.start(cross ? Level.NETHER : a.dimension(),null,
                cross ? new Vec3(a.origin().x, 105, a.origin().z) : a.origin().add(0,0,4))
                .shape(new Vec3(0,0,2),new Vec3(0,2,0));
        var pair = links.createPair(a.endpoint(),b.endpoint(),a.dimension(),b.dimension());
        links.data().setOwner(pair.forward().id(),p.getUUID());
        links.data().setOwner(pair.reverse().id(),p.getUUID());
        return pair;
    }

    private static void act(GameTestHelper h, ServerPlayer p, PortalLink link, Action action, Issue expected) {
        p.setShiftKeyDown(action == Action.RESTORE || action == Action.REMOVE_ONE);
        if (action == Action.RESTORE) {
            var hit = p.pick(p.blockInteractionRange(),1,false);
            h.assertTrue(p.isShiftKeyDown() && hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS,
                    "expected a sneaking air gesture, got " + hit + " shift=" + p.isShiftKeyDown());
        }
        var plan = AnchorPlan.of(p.getMainHandItem());
        var aim = link == null ? Aim.EMPTY : new Aim(Side.of(link.dimA(),link.a()).center(),
                new Vec3(0,0,1),null,null,Direction.UP,link.id());
        var req = new AnchorRequest(++sequence,0,plan.revision(),p.level().dimension(),action,aim);
        var reply = AnchorServer.apply(p,req);
        h.assertTrue(reply.issue() == expected, action + " returned " + reply.issue() + " expected " + expected);
        h.assertTrue(AnchorServer.apply(p,req).issue() == Issue.STALE, "replay accepted");
    }

    private static void remove(GameTestHelper h, ServerPlayer p, PortalLink link, Action action) {
        act(h,p,link,action,Issue.OK);
        h.assertTrue(AeroPortals.links().get(link.id()).isPresent(),"deleted without confirmation");
        act(h,p,link,action,Issue.OK);
        h.assertTrue(AeroPortals.links().get(link.id()).isEmpty(),"selected entrance survived");
    }

    private static ManagerProtocol.Reply manage(ServerPlayer player, ManagerProtocol.Action action, UUID id,
                                                String name, UUID token) {
        return ManagerServer.apply(player, new ManagerProtocol.Request(++sequence, action, id, name, token,
                "", ManagerProtocol.Filter.ALL, 0, 6));
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void managerEnforcesOwnershipAndPreview(GameTestHelper h) {
        var owner = user(h);
        var stranger = user(h);
        var pair = pair(owner, false);
        var links = AeroPortals.links();
        var id = pair.forward().id();
        var peer = pair.reverse().id();
        try {
            var named = manage(owner, RENAME, id, "码头", null);
            h.assertTrue(named.total() == 2 && named.entries().getFirst().name().equals("码头"), "rename missing");
            for (var action : java.util.List.of(LIST, LOCATE, RENAME, PREVIEW_ONE, PREVIEW_PAIR)) {
                var reply = manage(stranger, action, id, "Other", null);
                h.assertTrue(reply.total() == 0 && reply.entries().isEmpty() && reply.target() == null
                        && reply.token() == null, "private information in " + action);
            }
            h.assertTrue(links.data().name(id).equals("码头"), "stranger renamed entrance");
            var preview = manage(owner, PREVIEW_PAIR, id, "", null);
            h.assertTrue(preview.token() != null && peer.equals(preview.target().peer()), "missing pair preview");
            manage(stranger, CONFIRM, id, "", preview.token());
            h.assertTrue(links.get(id).isPresent(), "confirmation crossed users");
            links.data().setOwner(peer, stranger.getUUID());
            var refused = manage(owner, CONFIRM, id, "", preview.token());
            h.assertTrue(refused.total() == 0 && links.get(id).isPresent() && links.get(peer).isPresent(),
                    "stale preview modified a mixed-owner group");
            links.data().setOwner(peer, owner.getUUID());
            manage(owner, CONFIRM, id, "", preview.token());
            h.assertTrue(links.get(id).isPresent(), "previously rejected preview replayed");
            var one = manage(owner, PREVIEW_ONE, id, "", null);
            var deleted = manage(owner, CONFIRM, id, "", one.token());
            h.assertTrue(deleted.canUndo() && deleted.total() == 1 && deleted.entries().getFirst().peer() == null,
                    "expected a single return direction");
            manage(stranger, UNDO, null, "", null);
            h.assertTrue(links.get(id).isEmpty(), "stranger restored a private deletion");
            var restored = manage(owner, UNDO, null, "", null);
            h.assertTrue(!restored.canUndo() && restored.total() == 2 && links.data().name(id).equals("码头"),
                    "manager did not restore original pair and label");
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void managerRechecksImpactWhenSharedExitChanges(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p, false);
        var links = AeroPortals.links();
        var target = pair.forward();
        var entrance = Side.start(target.dimA(), null, p.position().add(5, 0, 2))
                .shape(new Vec3(2, 0, 0), new Vec3(0, 2, 0));
        var copy = links.create(entrance.endpoint(), target.b(), target.dimA(), target.dimB());
        links.data().setOwner(copy.id(), p.getUUID());
        try {
            var preview = manage(p, PREVIEW_PAIR, target.id(), "", null);
            h.assertTrue(preview.cavities() == ManagerProtocol.Cavities.SOURCE, "shared exit should be protected");
            links.removeLinks(java.util.List.of(copy.id()));
            var stale = manage(p, CONFIRM, target.id(), "", preview.token());
            h.assertTrue(stale.message().equals(Issue.STALE.key()) && links.get(target.id()).isPresent(),
                    "deletion went ahead after exposure of a previously shared exit");
            var latest = manage(p, PREVIEW_PAIR, target.id(), "", null);
            h.assertTrue(latest.cavities() == ManagerProtocol.Cavities.BOTH, "both openings now at risk");
        } finally {
            links.removePair(copy.id());
            links.removePair(pair.pairId());
        }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void managerAndAnchorShareUndoAcrossDimensions(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p, true);
        var links = AeroPortals.links();
        var id = pair.forward().id();
        try {
            var before = p.position();
            var here = manage(p, LOCATE, id, "", null);
            var far = manage(p, LOCATE, pair.reverse().id(), "", null);
            h.assertTrue(here.target() != null && far.target() == null && p.position().equals(before)
                    && p.level() == h.getLevel(), "locator must stay in the player's dimension");
            var preview = manage(p, PREVIEW_PAIR, id, "", null);
            var removed = manage(p, CONFIRM, id, "", preview.token());
            h.assertTrue(removed.total() == 0 && removed.canUndo(), "pair survived confirmed removal");
            act(h, p, null, Action.RESTORE, Issue.OK);
            manage(p, CONFIRM, id, "", preview.token());
            h.assertTrue(links.get(id).isPresent(), "confirmation survived an undo");
            remove(h, p, pair.forward(), Action.CONFIRM);
            h.assertTrue(manage(p, UNDO, null, "", null).total() == 2, "anchor undo inaccessible in manager");
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    /** Shared by optional bridge fixtures. Use the same server transaction as the editor. */
    public static Runnable disconnect(GameTestHelper h, UUID pairId) {
        var player = user(h);
        var links = AeroPortals.links();
        var records = links.all().stream().filter(l -> l.pairId().equals(pairId)).toList();
        h.assertTrue(records.size() == 2, "integration fixture must be paired");
        for (var link : records) links.data().setOwner(link.id(),player.getUUID());
        Issue issue = DeletionHistory.remove(player,links,records.getFirst(),false);
        h.assertTrue(issue == Issue.OK, "bridge disconnect " + issue);
        return () -> {
            Issue restored = DeletionHistory.restore(player, links);
            h.assertTrue(restored == Issue.OK && links.all().containsAll(records),"bridge restore " + restored);
        };
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void crossDimensionPairAndUndo(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p,true);
        var links = AeroPortals.links();
        try {
            remove(h,p,pair.forward(),Action.CONFIRM);
            h.assertTrue(links.get(pair.reverse().id()).isEmpty(),"missed opposite dimension");
            act(h,user(h),null,Action.RESTORE,Issue.NO_DELETION);
            act(h,p,null,Action.RESTORE,Issue.OK);
            for (var original : java.util.List.of(pair.forward(),pair.reverse())) {
                h.assertTrue(links.get(original.id()).orElseThrow().equals(original)
                        && links.data().editable(original.id(),p.getUUID(),false),"lost ID, pose, owner or dimension");
            }
            act(h,p,null,Action.RESTORE,Issue.NO_DELETION);
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void singleThenLastAndTimeout(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p,false);
        var links = AeroPortals.links();
        try {
            remove(h,p,pair.forward(),Action.REMOVE_ONE);
            h.assertTrue(links.get(pair.reverse().id()).orElseThrow().equals(pair.reverse()),"return lost");
            act(h,p,null,Action.RESTORE,Issue.OK);
            remove(h,p,pair.forward(),Action.REMOVE_ONE);
            remove(h,p,pair.reverse(),Action.CONFIRM);
            act(h,p,null,Action.RESTORE,Issue.OK);
            h.assertTrue(links.get(pair.forward().id()).isEmpty(),"older deletion also undone");
            remove(h,p,pair.reverse(),Action.CONFIRM);
            DeletionHistory.expire(p.server.overworld().getGameTime()+DeletionHistory.TTL);
            act(h,p,null,Action.RESTORE,Issue.NO_DELETION);
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void restoreIsAtomicAndRetryable(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p,false);
        var links = AeroPortals.links();
        var pos = BlockPos.containing(AnchorPlan.vec(pair.forward().b().localOrigin()));
        try {
            remove(h,p,pair.forward(),Action.CONFIRM);
            h.getLevel().setBlock(pos,Blocks.STONE.defaultBlockState(),3);
            act(h,p,null,Action.RESTORE,Issue.OCCUPIED);
            h.assertTrue(links.get(pair.forward().id()).isEmpty() && links.get(pair.reverse().id()).isEmpty(),"partial restore");
            h.getLevel().removeBlock(pos,false);
            var other = links.create(pair.forward().a(),pair.forward().b(),pair.forward().dimA(),pair.forward().dimB());
            try {
                act(h,p,null,Action.RESTORE,Issue.OVERLAP);
                h.assertTrue(links.get(other.id()).isPresent() && links.get(pair.forward().id()).isEmpty(),"new link overwritten");
            } finally { links.removePair(other.id()); }
            p.getAbilities().mayBuild = false;
            act(h,p,null,Action.RESTORE,Issue.DENIED);
            p.getAbilities().mayBuild = true;
            act(h,p,null,Action.RESTORE,Issue.OK);
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void missingShipAndBatchCollision(GameTestHelper h) {
        var p = user(h);
        var links = AeroPortals.links();
        var dim = p.level().dimension();
        var ship = Side.start(dim,UUID.randomUUID(),p.position()).shape(new Vec3(2,0,0),new Vec3(0,2,0));
        var site = new PortalFootprint(ship,java.util.Map.of(),java.util.Map.of(),java.util.Set.of());
        h.assertTrue(site.validate(p,links,UUID.randomUUID()) == Issue.MISSING_SUPPORT,
                "missing ship became a static endpoint");
        var exit = Side.start(dim,null,p.position().add(0,0,5)).shape(ship.width(),ship.height());
        var pair = links.createPair(ship.endpoint(),exit.endpoint(),dim,dim);
        try {
            links.data().setOwner(pair.forward().id(),p.getUUID());
            var a = links.data().snapshot(pair.forward());
            var b = links.data().snapshot(pair.reverse());
            var batch = java.util.List.of(a,b);
            links.removeLinks(java.util.List.of(pair.forward().id()));
            h.assertTrue(!links.restore(batch) && links.get(pair.forward().id()).isEmpty(),"partial batch on ID collision");
            links.removePair(pair.pairId());
            // Exercise the storage layer independently of the missing-ship admission check above.
            h.assertTrue(links.restore(batch), "failed to install original endpoint records");
            for (var record : batch) {
                var restored = links.get(record.link().id()).orElseThrow();
                h.assertTrue(links.data().snapshot(restored).equals(record),"lost sublevel, local axes, ID or legacy owner");
            }
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void independentPlayersAndAirOnly(GameTestHelper h) {
        var p = user(h);
        var q = user(h);
        q.setPos(q.position().add(0,10,0));
        var first = pair(p,false);
        var second = pair(q,false);
        var links = AeroPortals.links();
        try {
            remove(h,p,first.forward(),Action.CONFIRM);
            remove(h,q,second.forward(),Action.CONFIRM);
            var stack = p.getMainHandItem();
            var ceiling = BlockPos.containing(p.getEyePosition()).above(2);
            h.getLevel().setBlock(ceiling,Blocks.STONE.defaultBlockState(),3);
            var req = new AnchorRequest(++sequence,0,AnchorPlan.of(stack).revision(),p.level().dimension(),Action.RESTORE,Aim.EMPTY);
            p.setShiftKeyDown(true);
            h.assertTrue(AnchorServer.apply(p,req).issue() == Issue.INVALID,"block hit accepted as air");
            h.getLevel().removeBlock(ceiling,false);
            act(h,p,null,Action.RESTORE,Issue.OK);
            h.assertTrue(links.get(first.forward().id()).isPresent() && links.get(second.forward().id()).isEmpty(),
                    "player histories crossed");
            act(h,q,null,Action.RESTORE,Issue.OK);
        } finally {
            links.removePair(first.pairId());
            links.removePair(second.pairId());
        }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void permissionAndPeerChanges(GameTestHelper h) {
        var p = user(h);
        var pair = pair(p,false);
        var links = AeroPortals.links();
        try {
            links.data().setOwner(pair.reverse().id(),UUID.randomUUID());
            act(h,p,pair.forward(),Action.CONFIRM,Issue.OK);
            act(h,p,pair.forward(),Action.CONFIRM,Issue.DENIED);
            h.assertTrue(links.get(pair.forward().id()).isPresent(),"denied delete mutated pair");
            act(h,p,pair.forward(),Action.REMOVE_ONE,Issue.OK);
            links.data().setOwner(pair.reverse().id(),p.getUUID());
            act(h,p,null,Action.RESTORE,Issue.STALE);
            links.removePair(pair.pairId());
            act(h,p,null,Action.RESTORE,Issue.STALE);
        } finally { links.removePair(pair.pairId()); }
        h.succeed();
    }

    @GameTest(template = SITE, batch = "anchor_delete")
    public static void frameBreakAndSharedCoordinates(GameTestHelper h) {
        var p = user(h);
        var links = AeroPortals.links();
        var a = BlockPos.containing(p.position()).south(2);
        var b = a.south(4);
        for (var base : java.util.List.of(a,b)) for (int x=-1;x<=2;x++) for (int y=-1;y<=2;y++) {
            if (x==-1 || x==2 || y==-1 || y==2)
                h.getLevel().setBlock(base.offset(x,y,0),ModBlocks.PORTAL_FRAME.get().defaultBlockState(),3);
        }
        var dim = p.level().dimension();
        var u = new Vec3(2,0,0);
        var v = new Vec3(0,2,0);
        var first = Side.start(dim,null,Vec3.atLowerCornerOf(a.south())).shape(u,v);
        var second = Side.start(dim,null,Vec3.atLowerCornerOf(b.south())).shape(u,v);
        var pair = links.createPair(first.endpoint(),second.endpoint(),dim,dim);
        links.data().setOwner(pair.forward().id(),p.getUUID());
        links.data().setOwner(pair.reverse().id(),p.getUUID());
        var copy = links.create(first.endpoint(),second.endpoint(),dim,dim);
        try {
            remove(h,p,pair.forward(),Action.REMOVE_ONE);
            h.assertTrue(links.get(copy.id()).isPresent(),"unrelated ID at same coordinates removed");
            act(h,p,null,Action.RESTORE,Issue.OK);
            links.removePair(copy.id());
            remove(h,p,pair.forward(),Action.CONFIRM);
            h.getLevel().removeBlock(b.west(),false);
            act(h,p,null,Action.RESTORE,Issue.MISSING_SUPPORT);
            h.getLevel().setBlock(b.west(),ModBlocks.PORTAL_FRAME.get().defaultBlockState(),3);
            act(h,p,null,Action.RESTORE,Issue.OK);
            h.getLevel().removeBlock(a.west(),false);
            h.assertTrue(links.get(pair.forward().id()).isEmpty() && links.get(pair.reverse().id()).isEmpty(),"frame cascade failed");
        } finally { links.removePair(pair.pairId()); links.removePair(copy.id()); }
        h.succeed();
    }
}
