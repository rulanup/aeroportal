package com.aeroportal.client.anchor;

import com.aeroportal.client.anchor.AnchorMotion.Frame;
import com.aeroportal.client.anchor.AnchorMotion.Mode;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.item.PortalConnectorState.PendingSide;
import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalPlaneMath;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AnchorMotionTest {
    private static final PortalConnectorState EMPTY = PortalConnectorState.EMPTY;

    @Test
    void synchronizedSelectionIsTheSourceOfProgress() {
        var first = new PendingSide(Level.OVERWORLD, new Vector3d(), null);
        var plane = PortalPlaneMath.fromTwoPoints(new Vector3d(), new Vector3d(2, 0, 0),
                new Vector3d(0, 0, 1)).orElseThrow();
        var second = EMPTY.withPending(first.withPlane(plane));
        var drag = new PendingSide(Level.OVERWORLD, new Vector3d(), null, new Vector3d(0, 0, 1));
        assertEquals(Mode.DRAG, Mode.from(EMPTY.withPending(drag), Level.OVERWORLD));
        assertEquals(Mode.SECOND, Mode.from(PortalConnectorState.fromTag(second.toTag()), Level.OVERWORLD));
        assertEquals(Mode.FIRST, Mode.from(second.undo(), Level.OVERWORLD));
        assertEquals(Mode.IDLE, Mode.from(second.undo().undo(), Level.OVERWORLD));
        assertEquals(Mode.IDLE, Mode.from(second, Level.NETHER));
        var corner = second.withCorner(Level.OVERWORLD, BlockPos.ZERO);
        assertEquals(Mode.CORNER, Mode.from(corner, Level.OVERWORLD));
        assertEquals(Mode.IDLE, Mode.from(corner, Level.NETHER));
        var door = PortalDoorGeometry.fromPlane(Level.OVERWORLD, plane);
        var locked = corner.withCompletedDoor(door);
        assertEquals(Mode.LOCKED, Mode.from(locked, Level.OVERWORLD));
        var enabled = locked.withToggledSameDimension();
        assertEquals(Mode.SAME_DIMENSION, Mode.from(enabled, Level.OVERWORLD));
        var b = enabled.withCorner(Level.OVERWORLD, BlockPos.ZERO);
        assertEquals(Mode.SECOND_CORNER, Mode.from(b, Level.OVERWORLD));
        assertEquals(Mode.SAME_DIMENSION, Mode.from(b, Level.NETHER));
        assertEquals(Mode.READY, Mode.from(b.withCompletedDoor(door), Level.OVERWORLD));
    }

    @Test
    void idlePeriodAndIndependentHands() {
        AnchorMotion a = new AnchorMotion(Mode.IDLE), b = new AnchorMotion(Mode.IDLE);
        a.play(Pulse.THIRD_LINK);
        Frame f = new Frame();
        for (int n = 0; n < 140; n++) {
            a.tick(Mode.SECOND);
            b.tick(Mode.IDLE);
            b.sample(1, f);
            assertEquals(0, f.success);
            assertEquals(0, f.charge);
            assertEquals(0, f.open);
            assertArrayEquals(new float[3], f.lamps);
            assertTrue(Math.abs(f.bob) <= .19001);
        }
        assertEquals(0, Math.IEEEremainder(f.angle, 360), .001);
        assertEquals(2, a.speed());
        assertEquals(1, b.speed());
    }

    @Test
    void clearedStackStillShowsThirdThenLinkAndRecovery() {
        AnchorMotion motion = new AnchorMotion(Mode.SECOND);
        motion.play(Pulse.THIRD_LINK);
        Frame f = advance(motion, Mode.IDLE, AnchorMotion.CHARGE_TICKS);
        assertEquals(9, f.row);
        assertEquals(3, motion.speed(), .01);
        assertTrue(f.open < -1.8);
        assertArrayEquals(new float[]{1, 1, 1}, f.lamps, .01f);
        f = advance(motion, Mode.IDLE, 4);
        assertEquals(10, f.row);
        assertTrue(f.success > .4 && f.open > 3);
        f = advance(motion, Mode.IDLE, 30);
        assertEquals(0, f.success);
        assertEquals(0, f.row);
        assertEquals(0, f.open);
        assertEquals(1, motion.speed());
    }

    @Test
    void failureDoesNotEraseSelectionAndUndoFades() {
        var m = new AnchorMotion(Mode.SECOND);
        m.play(Pulse.REJECT);
        var f = advance(m, Mode.SECOND, 5);
        assertTrue(f.failure > .4);
        assertTrue(m.speed() < 1);
        assertEquals(11, f.row);
        assertArrayEquals(new float[]{1, 1, 0}, f.lamps);
        f = advance(m, Mode.SECOND, 27);
        assertEquals(0, f.failure);
        assertEquals(2, m.speed());
        f = advance(m, Mode.FIRST, 1);
        assertTrue(f.lamps[1] > 0 && f.lamps[1] < 1);
        f = advance(m, Mode.FIRST, 16);
        assertEquals(1.4f, m.speed());
        assertArrayEquals(new float[]{1, 0, 0}, f.lamps);
        f = advance(m, Mode.IDLE, 20);
        assertArrayEquals(new float[3], f.lamps);
    }

    @Test
    void angularPhaseIsContinuousAcrossWrapRapidEventsAndExtraRenders() {
        AnchorMotion m = new AnchorMotion(Mode.IDLE);
        Frame previous = new Frame(), now = new Frame();
        m.sample(1, previous);
        for (int i = 0; i < 5000; i++) {
            if (i % 13 == 0) m.play(Pulse.values()[(i / 13) % Pulse.values().length]);
            m.tick(Mode.values()[(i / 9) % Mode.values().length]);
            m.sample(0, now);
            assertEquals(0, Math.IEEEremainder(now.angle - previous.angle, 360), .0001);
            assertEquals(previous.bob, now.bob, .00001f);
            for (int frame = 0; frame <= i % 17; frame++) m.sample(frame / 17f, now);
            m.sample(1, now);
            double step = Math.IEEEremainder(now.angle - previous.angle, 360);
            assertTrue(step > 0 && step < 10);
            assertTrue(now.open >= -2 && now.open <= 4.5);
            assertTrue(now.row >= 0 && now.row < 13 && now.column >= 0 && now.column < 16);
            m.sample(1, previous);
            assertEquals(now.angle, previous.angle);
        }
    }

    @Test
    void pulseCodecPacksSelectionAndOutcomeIntoOneByte() {
        var buffer = Unpooled.buffer();
        try {
            for (int slot : new int[]{0, 8, Inventory.SLOT_OFFHAND}) {
                for (Pulse p : Pulse.values()) {
                    for (int state = 0; state < 32; state++) {
                        if ((state & 7) > 4) continue;
                        var event = new AnchorPulsePayload(123456, slot, p, state);
                        AnchorPulsePayload.STREAM_CODEC.encode(buffer, event);
                        assertEquals(6, buffer.readableBytes());
                        assertEquals(event, AnchorPulsePayload.STREAM_CODEC.decode(buffer));
                        assertFalse(buffer.isReadable());
                    }
                }
            }
        } finally {
            buffer.release();
        }
    }

    @Test
    void matchingKeyDistinguishesRejectedProgressFromUndoAndFrameStates() {
        var first = new PendingSide(Level.OVERWORLD, new Vector3d(), null);
        var drag = new PendingSide(Level.OVERWORLD, new Vector3d(), null, new Vector3d(0, 0, 1));
        var plane = PortalPlaneMath.fromTwoPoints(new Vector3d(), new Vector3d(2, 0, 0),
                new Vector3d(0, 0, 1)).orElseThrow();
        var door = PortalDoorGeometry.fromPlane(Level.OVERWORLD, plane);
        var locked = EMPTY.withCompletedDoor(door);
        var enabled = locked.withToggledSameDimension();
        var keys = new java.util.HashSet<Integer>();
        for (var parent : java.util.List.of(EMPTY, locked, enabled, enabled.withCompletedDoor(door))) {
            for (var state : java.util.List.of(parent, parent.withCorner(Level.OVERWORLD, BlockPos.ZERO),
                    parent.withPending(first), parent.withPending(first.withPlane(plane)), parent.withPending(drag))) {
                int key = AnchorPulsePayload.selectionKey(state);
                assertTrue(keys.add(key));
                assertEquals(key, AnchorPulsePayload.selectionKey(PortalConnectorState.fromTag(state.toTag())));
            }
        }
        assertEquals(20, keys.size());
    }

    @Test
    void malformedPulseCannotSelectAnInvalidSlotOrEvent() {
        var buf = Unpooled.buffer();
        try {
            for (int bad : new int[]{0x0900, 0x0007, 0x0038}) {
                buf.clear().writeInt(1).writeShort(bad);
                assertThrows(io.netty.handler.codec.DecoderException.class,
                        () -> AnchorPulsePayload.STREAM_CODEC.decode(buf));
            }
        } finally {
            buf.release();
        }
    }

    private static Frame advance(AnchorMotion m, Mode mode, int ticks) {
        for (int i = 0; i < ticks; i++) m.tick(mode);
        Frame frame = new Frame();
        m.sample(1, frame);
        return frame;
    }
}
