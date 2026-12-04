package com.aeroportal.client;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.IntBinaryOperator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CrossDimensionSmokePixelsTest {

    private static final int WIDTH = 32;
    private static final int HEIGHT = 48;
    // GL bounds are at the top of this screenshot after Screenshot.takeScreenshot flips Y.
    private static final PortalScreenBounds.Bounds APERTURE = new PortalScreenBounds.Bounds(8, 34, 8, 10);
    private static final int CYAN = rgba(21, 119, 136);

    @Test
    void visibleTargetBlocksProduceCountedEvidenceFromTheFinalScreenshot() throws Throwable {
        int[][] pixels = screenshot();
        paintTarget(pixels, CYAN);

        String evidence = evaluate(pixels);

        assertTrue(evidence.contains("crossDimPixelsInside=36"), evidence);
        assertTrue(evidence.contains("crossDimPixelsOutside=0"), evidence);
    }

    @Test
    void sameDimensionMagentaCannotPassWhenItHidesTheTargetAperture() {
        int[][] pixels = screenshot();
        paintTarget(pixels, rgba(169, 48, 159));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> evaluate(pixels));

        assertTrue(failure.getMessage().contains("inside=0"), failure.getMessage());
    }

    @Test
    void targetPixelsOutsideTheApertureFailEvenWhenEnoughAreVisibleInside() {
        int[][] pixels = screenshot();
        paintTarget(pixels, CYAN);
        pixels[6][2] = CYAN;

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> evaluate(pixels));

        assertTrue(failure.getMessage().contains("outside=1"), failure.getMessage());
    }

    @Test
    void verticallyMirroredLeakIsOutsideRatherThanAcceptedAsASecondAperture() {
        int[][] pixels = screenshot();
        paintTarget(pixels, CYAN);
        pixels[36][10] = CYAN;

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> evaluate(pixels));

        assertTrue(failure.getMessage().contains("outside=1"), failure.getMessage());
    }

    @Test
    void dimTargetConcreteCountsButOverworldSkyAndFoliageDoNot() throws Throwable {
        int[][] pixels = screenshot();
        paintTarget(pixels, rgba(12, 65, 74));
        pixels[0][0] = rgba(100, 170, 240);
        pixels[0][1] = rgba(60, 120, 40);
        pixels[0][2] = rgba(190, 230, 220);

        String evidence = evaluate(pixels);

        assertTrue(evidence.contains("crossDimPixelsInside=36"), evidence);
        assertTrue(evidence.contains("crossDimPixelsOutside=0"), evidence);
    }

    private static String evaluate(int[][] pixels) throws Throwable {
        Method method;
        try {
            method = ClientSmokeHarness.class.getDeclaredMethod("assertCrossDimensionPixels",
                    int.class, int.class, PortalScreenBounds.Bounds.class, IntBinaryOperator.class);
        } catch (NoSuchMethodException missing) {
            return fail("cross-dimension smoke has no final-frame target pixel assertion", missing);
        }
        method.setAccessible(true);
        try {
            return (String) method.invoke(null, WIDTH, HEIGHT, APERTURE,
                    (IntBinaryOperator) (x, y) -> pixels[y][x]);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static int[][] screenshot() {
        return new int[HEIGHT][WIDTH];
    }

    private static void paintTarget(int[][] pixels, int color) {
        for (int y = 6; y < 12; y++) {
            for (int x = 10; x < 16; x++) {
                pixels[y][x] = color;
            }
        }
    }

    private static int rgba(int r, int g, int b) {
        return 0xFF000000 | b << 16 | g << 8 | r;
    }
}
