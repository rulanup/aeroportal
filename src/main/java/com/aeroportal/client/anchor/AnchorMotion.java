package com.aeroportal.client.anchor;

import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * One oscillator per equipped connector. The simulation takes a fixed 20 Hz step;
 * sampling is read-only and may happen many times (including portal views) per tick.
 */
final class AnchorMotion {
    enum Mode {
        // Bit 0 is the first lamp. Amber indicates the frame / A-B latch instead of a third point.
        IDLE(0, 1, 0, 0), FIRST(1, 1.4f, .34f, 1), SECOND(3, 2, .72f, 2),
        DRAG(1, 1.4f, .34f, 3), CORNER(1, 1.4f, .34f, 4), SECOND_CORNER(3, 1.7f, .55f, 5),
        LOCKED(2, 1.55f, .46f, 6), SAME_DIMENSION(2, 1.55f, .46f, 7), READY(5, 2, .72f, 8),
        B_FIRST(1, 1.4f, .43f, 13), B_SECOND(3, 2, .8f, 14), ARMED(7, 1.4f, .40f, 15);

        final int mask;
        final float speed;
        final float energy;
        final int row;

        Mode(int mask, float speed, float energy, int row) {
            this.mask = mask;
            this.speed = speed;
            this.energy = energy;
            this.row = row;
        }

        static Mode from(PortalConnectorState state, ResourceKey<Level> dimension) {
            var pending = state.pending();
            if (pending != null && pending.dimension().equals(dimension)) {
                if (pending.hasLockedDrag()) return DRAG;
                if (pending.plane() != null) return SECOND;
                if (pending.firstPoint() != null) return FIRST;
            }
            if (state.cornerA() != null && dimension.equals(state.cornerDimension())) {
                return state.awaiting() == null ? CORNER : SECOND_CORNER;
            }
            if (state.readyToPair()) return READY;
            if (state.awaiting() != null) return state.allowSameDimension() ? SAME_DIMENSION : LOCKED;
            return IDLE;
        }

        static Mode from(AnchorPlan plan, ResourceKey<Level> dimension) {
            if (!plan.mode().constructs()) return plan.pick() == null ? IDLE : LOCKED;
            if (plan.suspended()) return IDLE;
            var step = plan.work();
            if (step != null && step.dimension().equals(dimension)) {
                if (step.complete()) return READY;
                if (step.corner() != null) return plan.first() == null ? CORNER : SECOND_CORNER;
                if (plan.first() != null) return step.width() == null ? B_FIRST : B_SECOND;
                if (step.normal() != null) return DRAG;
                return step.width() == null ? FIRST : SECOND;
            }
            if (plan.first() == null) return IDLE;
            return plan.first().kind() == AnchorPlan.Mode.CREATE ? ARMED : LOCKED;
        }

        boolean amber() {
            return switch (this) {
                case CORNER, SECOND_CORNER, LOCKED, SAME_DIMENSION, READY -> true;
                default -> false;
            };
        }
    }

    static final int CHARGE_TICKS = 9;
    static final int LINK_TICKS = 18;
    static final int ERROR_TICKS = 15;
    private static final float DEGREES_PER_TICK = 360f / 140;
    private static final double TAU = 2 * Math.PI;
    private Mode mode;
    private Pulse pulse;
    private int age;
    private int ticks;
    private float angle;
    private float step;
    private float speed;
    private final Frame previous = new Frame();
    private final Frame current = new Frame();

    AnchorMotion(Mode initial) {
        mode = initial;
        speed = mode.speed;
        step = speed * DEGREES_PER_TICK;
        current.energy = initial.energy;
        current.scope = initial.row;
        current.row = initial.row < 13 ? initial.row : initial == Mode.ARMED ? 7 : initial == Mode.B_FIRST ? 1 : 2;
        current.open = initial == Mode.IDLE ? 0 : 3.25f;
        current.amber = initial.amber() ? 1 : 0;
        for (int i = 0; i < 3; i++) current.lamps[i] = (mode.mask >> i) & 1;
        previous.interpolate(current, current, 1);
    }

    void play(Pulse event) {
        pulse = event;
        age = 0;
    }

    void tick(Mode selection) { tick(selection, false); }

    void tick(Mode selection, boolean aiming) {
        previous.interpolate(current, current, 1);
        mode = selection;
        ticks = (ticks + 1) % 1120; // common multiple of bob, sweep and scope cycles
        boolean triple = pulse == Pulse.THIRD || pulse == Pulse.THIRD_LINK;
        boolean link = pulse == Pulse.LINK || pulse == Pulse.THIRD_LINK;
        int lead = triple ? CHARGE_TICKS : link ? 4 : 0;
        int time = age - lead;
        boolean charge = time < 0;
        boolean success = link && time >= 0 && time < LINK_TICKS;
        boolean reject = pulse == Pulse.REJECT && age < ERROR_TICKS;
        boolean release = pulse == Pulse.RELEASE && age < 10;
        float targetSpeed = charge ? 3 : success ? 1 + 2.6f * (1 - time / (float) LINK_TICKS)
                : reject ? .35f : mode.speed;
        float before = speed;
        speed = approach(speed, targetSpeed, .44f);
        step = (before + speed) * .5f * DEGREES_PER_TICK;
        angle = (angle + step) % 360;
        current.charge = approach(previous.charge, charge ? 1 : 0, .52f);
        current.success = success ? flash(time, LINK_TICKS) : 0;
        current.failure = reject ? flash(age, ERROR_TICKS) : 0;
        current.release = release ? flash(age, 10) : 0;
        current.energy = approach(previous.energy, charge || success ? 1 : mode.energy + (aiming ? .1f : 0), .35f);
        current.destination = approach(previous.destination,
                (mode == Mode.B_FIRST || mode == Mode.B_SECOND || mode == Mode.ARMED) && !charge ? 1 : 0, .48f);
        current.amber = approach(previous.amber, mode.amber() && !charge ? 1 : 0, .5f);
        float opening = mode == Mode.IDLE ? 0 : 3.25f;
        if (charge) opening = -2.0f;
        else if (success && time < 4) opening = 4.5f;
        current.open = approach(previous.open, opening, .45f);
        for (int i = 0; i < 3; i++) {
            float target = charge && triple ? 1 : ((mode.mask >> i) & 1);
            current.lamps[i] = approach(previous.lamps[i], target, .58f);
        }
        current.scope = reject ? 11 : success ? 10 : charge && triple ? 9 : release ? 12 : mode.row;
        // The original 13 logical states remain stable. A separate bank tints the B-side waveforms.
        current.row = current.scope < 13 ? current.scope : mode == Mode.ARMED ? 7 : mode == Mode.B_FIRST ? 1 : 2;
        current.column = success ? time * 16 / LINK_TICKS : reject ? age * 16 / ERROR_TICKS : (ticks / 2) & 15;
        if (pulse != null && ++age >= lead + (link ? LINK_TICKS : reject ? ERROR_TICKS : release ? 10 : 0)) {
            pulse = null;
        }
    }

    private static float flash(int t, int length) {
        double phase = t / (double) length;
        return (float) ((.72 + .28 * Math.cos(TAU * 2 * phase)) * Math.min(1, (length - t) / 4.0));
    }

    private static float approach(float from, float to, float fraction) {
        return Math.abs(from - to) < .001f ? to : from + (to - from) * fraction;
    }

    void sample(float partial, Frame out) {
        out.interpolate(previous, current, partial);
        out.angle = angle - step * (1 - partial);
        float t = ticks - 1 + partial;
        out.bob = (float) (.19 * Math.sin(TAU * t / 56));
        out.breath = (float) Math.sin(TAU * t / 40);
        out.flow = (float) (-TAU * t / 112);
    }

    float speed() {
        return speed;
    }

    static final class Frame {
        final float[] lamps = new float[3];
        float angle, bob, breath, flow;
        float energy, destination, open, amber, charge, success, failure, release;
        int row, column, scope;

        private void interpolate(Frame a, Frame b, float t) {
            energy = mix(a.energy, b.energy, t);
            destination = mix(a.destination, b.destination, t);
            open = mix(a.open, b.open, t);
            amber = mix(a.amber, b.amber, t);
            charge = mix(a.charge, b.charge, t);
            success = mix(a.success, b.success, t);
            failure = mix(a.failure, b.failure, t);
            release = mix(a.release, b.release, t);
            for (int i = 0; i < 3; i++) lamps[i] = mix(a.lamps[i], b.lamps[i], t);
            row = b.row;
            scope = b.scope;
            column = b.column;
        }

        private static float mix(float a, float b, float t) {
            return a + (b - a) * t;
        }
    }
}
