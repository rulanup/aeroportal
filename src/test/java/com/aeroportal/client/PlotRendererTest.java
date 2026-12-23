package com.aeroportal.client;

import com.aeroportal.net.PlotPayload;
import com.aeroportal.net.PlotPayload.Motion;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlotRendererTest {
    private static final Vector3d PIVOT = new Vector3d(20481032.5, 128.5, 20481032.5);
    private static Motion motion(long tick, double x, double angle) {
        return new Motion(tick, new Vector3d(x, 65, 4), new Quaterniond().rotateY(angle), PIVOT);
    }

    @Test void pivotStaysOnTrajectoryDuringRotation() {
        var a = motion(7, 1, 0);
        var b = motion(8, 3, Math.PI/2);
        var middle = PlotRenderer.interpolate(a, b, .5f);
        assertEquals(2, middle.position().x, 1e-9);
        var point = middle.rotation().transform(new Vector3d(PIVOT).add(1, 0, 0).sub(middle.pivot()))
                .add(middle.position());
        assertEquals(2 + Math.sqrt(.5), point.x, 1e-8);
        assertEquals(4 - Math.sqrt(.5), point.z, 1e-8);
        assertSame(b, PlotRenderer.interpolate(motion(5, 100, 1), b, .5f));
    }

    @Test void cullingBoxContainsAllRotatedCorners() {
        var s = SectionPos.of(1280065, 8, 1280066);
        var m = motion(1, 0, .77);
        m.rotation().rotateX(.27).rotateZ(-.5);
        var box = PlotRenderer.bounds(m, s).inflate(1e-7);
        for (int i = 0; i < 8; i++) {
            var corner = new Vector3d(s.minBlockX() + (i&1)*16, s.minBlockY() + (i&2)*8,
                    s.minBlockZ() + (i&4)*4);
            m.rotation().transform(corner.sub(PIVOT)).add(m.position());
            assertTrue(box.contains(corner.x, corner.y, corner.z));
        }
    }

    @Test void sectionMotionAndUnloadRoundTrip() {
        var pos = SectionPos.of(1280065, 8, 1280066);
        var states = new int[4096];
        states[4095] = 123456;
        var section = new PlotPayload.Section(pos, states);
        for (var update : new PlotPayload.Update[]{section, motion(2, -5, .45),
                new PlotPayload.Section(pos, new int[0]), new PlotPayload.Remove()}) {
            var original = new PlotPayload(ResourceLocation.withDefaultNamespace("the_end"), UUID.randomUUID(), update);
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                PlotPayload.CODEC.encode(buf, original);
                var copy = PlotPayload.CODEC.decode(buf);
                assertEquals(original.id(), copy.id());
                assertEquals(original.dimension(), copy.dimension());
                if (update instanceof PlotPayload.Section part) {
                    var result = (PlotPayload.Section)copy.update();
                    assertEquals(part.pos(), result.pos());
                    assertArrayEquals(part.states(), result.states());
                } else assertEquals(update, copy.update());
                assertEquals(0, buf.readableBytes());
            } finally { buf.release(); }
        }
        assertThrows(IllegalArgumentException.class, () -> new PlotPayload.Section(pos, new int[4097]));
        assertThrows(IllegalArgumentException.class, () -> motion(1, Double.NaN, 0));
    }
}
