package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.data.PortalSavedData;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalPlaneMath;
import com.aeroportal.portal.Pose;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.connection.ConnectionType;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AnchorPlanTest {
    private static final Vec3 X = new Vec3(1, 0, 0);
    private static final Vec3 Y = new Vec3(0, 1, 0);
    private static final Vec3 Z = new Vec3(0, 0, 1);

    private static AnchorPlan click(AnchorPlan plan, Vec3 point) {
        var trial = AnchorMath.propose(plan, Level.OVERWORLD, null, point, Z);
        assertTrue(trial.ok(), trial.toString());
        return AnchorSteps.advance(plan, trial);
    }

    @Test void sixClicksAndEveryUndoPreserveTheExactPrefix() {
        var p = AnchorPlan.EMPTY;
        var points = new Vec3[]{Vec3.ZERO, X.scale(3), new Vec3(1,4,0), Z.scale(8), new Vec3(1,0,8), new Vec3(2,1,8)};
        var history = new AnchorPlan[6];
        for (int i=0; i<6; i++) {
            history[i] = p;
            assertEquals(i, p.stage());
            assertEquals(p, AnchorPlan.read(p.save()));
            var step = AnchorMath.propose(p, Level.OVERWORLD, null, points[i], Z);
            assertTrue(step.ok());
            if (i==5) {
                assertEquals(3,step.side().width().length(),1e-8);
                assertEquals(4,step.side().height().length(),1e-8);
                assertEquals(Z,step.side().facing());
            }
            p = AnchorSteps.advance(p, step);
            if(i<5) assertEquals(history[i], p.undo());
        }
        assertEquals(AnchorPlan.EMPTY,p);
        p=history[5];
        for (int i=4;i>=0;i--) {
            p=p.undo();
            assertEquals(history[i],p);
        }
        assertSame(p,p.undo());
    }

    @Test void theThirdPointNotTheCameraDeterminesOrientation() {
        var p=click(click(AnchorPlan.EMPTY,Vec3.ZERO), X.scale(2));
        assertNull(p.work().height());
        assertEquals(Z,click(p,Y).first().facing());
        assertEquals(0,click(p,Z).first().facing().distanceTo(Y.reverse()),1e-10);
        Side inclined=click(p,new Vec3(-4,2,3)).first();
        assertEquals(0, inclined.width().dot(inclined.height()),1e-9);
        assertEquals(Math.sqrt(13),inclined.height().length(),1e-9);
        assertEquals(0,inclined.facing().distanceTo(new Vec3(0,-3,2).normalize()),1e-9);
    }

    @Test void badClicksLeaveDraftIntact() {
        var p=click(AnchorPlan.EMPTY, Vec3.ZERO);
        for (double value : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, .1, 32.01, 0}) {
            var t=AnchorMath.propose(p,Level.OVERWORLD,null,X.scale(value),Z);
            assertFalse(t.ok());
            assertSame(p,AnchorSteps.advance(p,t));
        }
        var q=click(p,X.scale(4));
        assertEquals(Issue.PARALLEL,AnchorMath.propose(q,Level.OVERWORLD,null,X.scale(-5),Z).issue());
        assertEquals(Issue.HEIGHT,AnchorMath.propose(q,Level.OVERWORLD,null,Y.scale(45),Z).issue());
        assertEquals(Issue.DIMENSION,AnchorMath.propose(q,Level.NETHER,null,Y,Z).issue());
        assertEquals(Issue.FRAME,AnchorMath.propose(q,Level.OVERWORLD,UUID.randomUUID(),Y,Z).issue());
        assertFalse(AnchorMath.valid(q.work().shape(X,Y.add(X.scale(-.001)))));
    }

    @Test void destinationMaySwitchDimensionsOnlyAtTheBoundary() {
        AnchorPlan plan=click(click(click(AnchorPlan.EMPTY,Vec3.ZERO),X),Y.scale(3));
        for (Vec3 p : new Vec3[]{Vec3.ZERO,X.scale(2),Y}) {
            var trial=AnchorMath.propose(plan,Level.NETHER,null,p,Z);
            assertTrue(trial.ok());
            if (trial.side().complete()) {
                assertEquals(Level.NETHER,trial.side().dimension());
                assertEquals(3,trial.side().height().length());
            }
            plan=AnchorSteps.advance(plan,trial);
        }
        assertEquals(0,plan.stage());
    }

    @Test void snapSlabsEdgesAndFarNegativeCoordinates() {
        var slab=new AABB(-14000001,40,-3,-14000000,40.5,-2);
        Vec3 near=new Vec3(-14000000.97,40.49,-2.03);
        assertEquals(new Vec3(-14000001,40.5,-2),AnchorMath.surface(near,slab,2));
        assertSame(near,AnchorMath.surface(near,slab,0));
        assertEquals(new Vec3(-14000000.25,40.5,-2.25),
                AnchorMath.surface(new Vec3(-14000000.23,40.5,-2.28),slab,4));
        assertEquals(-.5,AnchorMath.snap(-.46,2));
        assertEquals(.015625,AnchorMath.snap(.014,64));
        assertEquals(new Vec3(0,2,3),AnchorMath.onPlane(X,Y,Vec3.ZERO,X,new Vec3(1,2,3)));
    }

    @Test void rectanglesUseAllFourSeparatingAxes() {
        Side a=Side.start(Level.OVERWORLD,null,Vec3.ZERO).shape(X.scale(2),Y.scale(2));
        Side rotated=Side.start(Level.OVERWORLD,null,new Vec3(2.2,.6,0))
                .shape(new Vec3(1,1,0),new Vec3(-1,1,0));
        assertTrue(AnchorMath.overlaps(a,rotated));
        Side b=Side.start(Level.OVERWORLD,null,X.scale(2)).shape(X,Y);
        assertFalse(AnchorMath.overlaps(a,b));
        assertFalse(AnchorMath.overlaps(a,Side.start(Level.OVERWORLD,null,Z).shape(X,Y)));
        assertEquals(Issue.SIZE,AnchorMath.checked(a,b,Vec3.ZERO).issue());
    }

    @Test void movingSupportKeepsLocalPointsAndRotatesTheNormal() {
        UUID id=UUID.randomUUID();
        var start=new AnchorFrame(id,new Pose(new Vector3d(10,20,30),new Quaterniond().rotateZ(.17)));
        var end=new AnchorFrame(id,new Pose(new Vector3d(-50,10,11),new Quaterniond().rotateY(Math.PI/2)));
        Vec3 point=new Vec3(2,0,1);
        assertEquals(0,start.local(start.world(point)).distanceTo(point),1e-8);
        Side side=Side.start(Level.OVERWORLD,id,point).shape(X,Y);
        assertEquals(0,end.world(side).facing().distanceTo(X),1e-8);
        var resolved=side.endpoint().resolveOrEmpty(space->java.util.Optional.of(end.pose())).orElseThrow();
        assertEquals(0,AnchorPlan.vec(resolved.origin()).distanceTo(end.world(point)),1e-8);
        assertTrue(side.endpoint().resolveOrEmpty(space->java.util.Optional.empty()).isEmpty());
    }

    @Test void snapshotSurvivesSaveAndRollback() {
        var legacy=PortalConnectorState.EMPTY.withPending(new PortalConnectorState.PendingSide(Level.OVERWORLD,
                new Vector3d(),PortalPlaneMath.fromTwoPoints(new Vector3d(),new Vector3d(2,0,0),new Vector3d(0,0,1)).orElseThrow()));
        var p=AnchorPlan.migrate(legacy);
        assertEquals(2,p.stage());
        var mounted=new Side(Level.OVERWORLD,null,Z.scale(.5),X.scale(2),Y,null,null,false,Vec3.ZERO);
        var done=new AnchorPlan(UUID.randomUUID(),Mode.CREATE,mounted,null,null);
        assertEquals(p.work(),AnchorPlan.read(done.save()).undo().work());
        assertEquals(Mode.QUICK,done.cycle().mode());
        assertEquals(done.first(),done.cycle().first());
    }

    @Test void sequenceRejectsDuplicatesAndReordering() {
        var seq=new AnchorServer.Sequence();
        assertFalse(seq.accept(0));
        assertTrue(seq.accept(1));
        assertFalse(seq.accept(1));
        assertTrue(seq.accept(3));
        assertFalse(seq.accept(2));
        assertFalse(AnchorServer.inReach(Vec3.ZERO,new Vec3(Double.NaN,0,0)));
        assertFalse(AnchorServer.inReach(Vec3.ZERO,Z.scale(64.1)));
        assertTrue(AnchorServer.inReach(Vec3.ZERO,Z.scale(64)));
    }

    @Test void ownerSurvivesSaveButNotRemoval() {
        var side=Side.start(Level.OVERWORLD,null,Vec3.ZERO).shape(X,Y);
        var store=new PortalSavedData();
        UUID owner=UUID.randomUUID(), id=UUID.randomUUID();
        var link=new PortalLink(id,id,side.endpoint(),side.endpoint(),Level.OVERWORLD,Level.NETHER);
        store.put(link);
        assertFalse(store.editable(id,owner,false));
        assertTrue(store.editable(id,owner,true));
        store.setOwner(id,owner);
        var copy=PortalSavedData.load(store.save(new net.minecraft.nbt.CompoundTag(),RegistryAccess.EMPTY),RegistryAccess.EMPTY);
        assertTrue(copy.editable(id,owner,false));
        assertFalse(copy.editable(id,UUID.randomUUID(),false));
        copy.removeByPairId(id);
        copy.put(link);
        assertFalse(copy.editable(id,owner,false));
    }

    @Test void requestWireAndComponentRoundTrip() {
        var buf=new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY, ConnectionType.NEOFORGE);
        try {
            var aim=new AnchorRequest.Aim(X,Y,UUID.randomUUID(),new BlockPos(-12,42,9), Direction.WEST,UUID.randomUUID());
            var request=new AnchorRequest(78,40,UUID.randomUUID(),Level.NETHER,AnchorRequest.Action.CONFIRM,aim);
            AnchorRequest.CODEC.encode(buf,request);
            assertEquals(request, AnchorRequest.CODEC.decode(buf));
            for (var action : java.util.List.of(AnchorRequest.Action.REMOVE_ONE,AnchorRequest.Action.RESTORE)) {
                var edit=new AnchorRequest(79,40,UUID.randomUUID(),Level.NETHER,action,action.aimed()?aim:AnchorRequest.Aim.EMPTY);
                AnchorRequest.CODEC.encode(buf,edit);
                assertEquals(edit,AnchorRequest.CODEC.decode(buf));
            }
            var plan=click(AnchorPlan.EMPTY,X).committed();
            AnchorPlan.STREAM_CODEC.encode(buf,plan);
            assertEquals(plan,AnchorPlan.STREAM_CODEC.decode(buf));
            assertFalse(buf.isReadable());
        } finally { buf.release(); }
    }
}
