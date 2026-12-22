package com.aeroportal.client.anchor;

import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.anchor.AnchorSteps;
import com.aeroportal.anchor.AnchorMath;
import com.aeroportal.client.compat.YsmGrip;
import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.client.PortalSurfaceRenderer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AnchorV3Test {
    @Test void sixStagesDriveTheInstrumentAndOnlyAnOutcomeCanShowLink() {
        AnchorPlan p=AnchorPlan.EMPTY;
        var motion=new AnchorMotion(AnchorMotion.Mode.IDLE);
        var f=new AnchorMotion.Frame();
        int i=0;
        int[] rows={1,2,15,13,14,0};
        for (Vec3 pos:new Vec3[]{Vec3.ZERO,new Vec3(3,0,0),new Vec3(0,3,0),
                new Vec3(0,0,4),new Vec3(3,0,4),new Vec3(0,3,4)}) {
            p=AnchorSteps.advance(p,AnchorMath.propose(p,Level.OVERWORLD,null,pos,new Vec3(0,0,1)));
            motion.tick(AnchorMotion.Mode.from(p,Level.OVERWORLD),true);
            motion.sample(1,f);
            assertEquals(rows[i++],f.scope);
            assertEquals(0,f.success);
            assertTrue(AnchorPulsePayload.selectionKey(p)<32);
        }
        motion.play(Pulse.THIRD_LINK);
        for (i=0;i<6;i++) motion.tick(AnchorMotion.Mode.IDLE,true);
        motion.sample(1,f);
        assertEquals(9,f.scope);
        assertTrue(f.lamps[2]>.95);
        for (i=0;i<5;i++) motion.tick(AnchorMotion.Mode.IDLE,false);
        motion.sample(1,f);
        assertEquals(10,f.scope);
        assertTrue(f.success>0);
    }

    @Test void noOptionalBinaryReferencesInGripOrProtocol() throws IOException {
        for (var type : java.util.List.of(YsmGrip.class,AnchorPlan.class,AnchorPulsePayload.class,AnchorModel.class)) {
            try(var bytes=type.getResourceAsStream(type.getSimpleName()+".class")){
                assertNotNull(bytes);
                String pool=new String(bytes.readAllBytes(),StandardCharsets.ISO_8859_1);
                assertFalse(pool.contains("com/elfmcys/yesstevemodel"));
                if(type==AnchorPlan.class||type==AnchorPulsePayload.class) assertFalse(pool.contains("net/minecraft/client/"));
            }
        }
    }
}
