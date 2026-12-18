package com.limelight.binding.video;

import org.junit.Test;
import java.nio.ByteBuffer;
import static org.junit.Assert.*;

public class FrameGenerationDecisionsTest {
    @Test public void gridUsesUnsignedLargestDifferenceStrictThresholdAndMeanError() {
        ByteBuffer grid = ByteBuffer.allocate(64 * 36 * 4);
        grid.put(0, (byte) 24); grid.put(1, (byte) 255);
        grid.put(4, (byte) 25); grid.put(5, (byte) 128);
        grid.put(8, (byte) 255); grid.put(9, (byte) 1);
        grid.put(grid.capacity() - 4, (byte) 25);
        grid.position(grid.capacity()); // Absolute access must not depend on the readback cursor.
        FrameGenerationDecisions.Difference diff = new FrameGenerationDecisions.Difference();
        diff.read(grid);
        assertEquals(3, diff.changed);
        assertEquals(384, diff.error);
        diff.read(ByteBuffer.allocate(grid.capacity()));
        assertEquals(0, diff.changed); assertEquals(0, diff.error);
    }

    @Test public void noiseAndRefinementBoundariesDoNotHideTheNextGamePicture() {
        assertTrue(FrameGenerationDecisions.repeated(0, false));
        assertTrue(FrameGenerationDecisions.repeated(11, false));
        assertFalse(FrameGenerationDecisions.repeated(12, false));
        assertTrue(FrameGenerationDecisions.refinement(34, false, 100));
        assertFalse(FrameGenerationDecisions.refinement(35, false, 100));
        assertFalse(FrameGenerationDecisions.refinement(12, false, 59));
        assertTrue(FrameGenerationDecisions.refinement(20, false, 60));
        assertFalse(FrameGenerationDecisions.refinement(20, true, 60));
        assertFalse(FrameGenerationDecisions.refinement(11, false, 100));
        assertTrue(FrameGenerationDecisions.repeated(34, true));
    }

    @Test public void plansRequireTwoIncreasingPicturesAndResetAfterHitches() {
        assertFalse(FrameGenerationDecisions.validPair(0, 33, 8, 0));
        assertFalse(FrameGenerationDecisions.validPair(1, 0, 8, 33));
        assertFalse(FrameGenerationDecisions.validPair(1, -1, 8, 33));
        assertFalse(FrameGenerationDecisions.validPair(1, 33, 0, 33));
        assertFalse(FrameGenerationDecisions.validPair(1, 33, -1, 33));
        assertTrue(FrameGenerationDecisions.validPair(1, 33, 8, 0));
        assertTrue(FrameGenerationDecisions.validPair(2, 99, 8, 33));
        assertFalse(FrameGenerationDecisions.validPair(2, 100, 8, 33));
        assertEquals(32, FrameGenerationDecisions.smoothInterval(0, 32, 0));
        assertEquals(33, FrameGenerationDecisions.smoothInterval(32, 36, 0));
        assertEquals(4, FrameGenerationDecisions.refreshes(33_333_333, 8_333_333));
        assertEquals(2, FrameGenerationDecisions.refreshes(33_333_333, 16_666_667));
        assertEquals(1, FrameGenerationDecisions.refreshes(1, 100));
    }

    private static final long PERIOD_120_HZ = 8_333_333;

    /** The refreshes planned per pair, as FrameGenerator.onRealFrame plans them, for picture intervals in microseconds. */
    private static int[] plannedRefreshes(long... intervalsUs) {
        int frames = 1;
        long smoothed = 0, last = 0;
        int[] planned = new int[intervalsUs.length];
        for (int i = 0; i < intervalsUs.length; i++) {
            long interval = intervalsUs[i] * 1000;
            assertTrue(FrameGenerationDecisions.validPair(frames, interval, PERIOD_120_HZ, smoothed));
            smoothed = FrameGenerationDecisions.smoothInterval(smoothed, interval, last);
            last = interval;
            frames++;
            planned[i] = FrameGenerationDecisions.refreshes(smoothed, PERIOD_120_HZ);
        }
        return planned;
    }

    private static void assertEvenPlans(int expected, int[] planned, int from) {
        for (int i = from; i < planned.length; i++) assertEquals("pair " + i, expected, planned[i]);
    }

    @Test public void aThirtyFpsGameThatMissesAFrameKeepsItsEvenPlan() {
        // A 30 fps game in a 60 fps stream: pictures 33 ms apart with arrival jitter, one 50 ms late
        int[] planned = plannedRefreshes(32012, 34062, 33587, 32755, 32940, 32712, 34233, 34208, 32682, 33444, 33118, 50407,
                32645, 34197, 33498, 32394, 34285, 32858, 33108, 33344, 34056, 33382, 32859, 33243, 34154);
        assertEvenPlans(4, planned, 0);
        // 4 refreshes: 2x and 4x show at every second or every refresh, evenly
        assertEquals(2, FrameGenerationDecisions.steps(4, 2));
        assertEquals(2, FrameGenerationDecisions.offset(1, 4, 2));
        assertEquals(4, FrameGenerationDecisions.steps(4, 4));
        for (int step = 1; step < 4; step++) assertEquals(step, FrameGenerationDecisions.offset(step, 4, 4));
    }

    @Test public void sixtyFpsArrivalJitterAndBurstsDoNotChangeThePlan() {
        // A 60 fps game: alternating arrival jitter, then a late picture followed by a burst
        assertEvenPlans(2, plannedRefreshes(16158, 16659, 21305, 11979, 21112, 12157, 16705, 16232, 18239, 15822, 15953, 16686), 0);
        assertEvenPlans(2, plannedRefreshes(16640, 20422, 19399, 10530, 37253, 2577, 9316, 17285, 16467, 17605, 15830, 20369,
                13813), 0);
    }

    @Test public void aNewRateIsFollowedAfterTwoAgreeingIntervals() {
        // The first pair after a pause spans the pause (625 ms): the plan is even again from the third pair
        int[] planned = plannedRefreshes(625281, 15994, 17655, 16433, 16150, 22218, 11034, 17364);
        assertEquals(75, planned[0]);
        assertEquals(75, planned[1]);
        assertEvenPlans(2, planned, 2);
        // 30 fps to 60 and back: one interval of the new rate is a hitch, the second one is the new rate
        planned = plannedRefreshes(33333, 33333, 33333, 16667, 16667, 16667, 33333, 33333, 33333);
        assertArrayEquals(new int[] {4, 4, 4, 4, 2, 2, 2, 4, 4}, planned);
    }

    @Test public void multiplierCapsCountButStepsRemainSpreadAcrossTheGameInterval() {
        for (int refreshes = 1; refreshes <= 8; refreshes++) {
            for (int multiplier = 1; multiplier <= 4; multiplier++) {
                int steps = FrameGenerationDecisions.steps(refreshes, multiplier);
                assertTrue(steps <= Math.min(refreshes, multiplier));
                int previous = 0;
                for (int step = 1; step < steps; step++) {
                    int offset = FrameGenerationDecisions.offset(step, refreshes, steps);
                    assertTrue(offset > previous); assertTrue(offset < refreshes);
                    previous = offset;
                }
            }
        }
        assertEquals(2, FrameGenerationDecisions.offset(1, 4, 2));
        assertEquals(1, FrameGenerationDecisions.offset(1, 4, 3));
        assertEquals(3, FrameGenerationDecisions.offset(2, 4, 3));
        assertEquals(0, FrameGenerationDecisions.steps(4, 0));
        // 30 fps on 120 Hz: 3x would be uneven (0, 1, 3), so it runs evenly as 2x; 2x and 4x stay
        assertEquals(2, FrameGenerationDecisions.steps(4, 3));
        assertEquals(2, FrameGenerationDecisions.steps(4, 2));
        assertEquals(4, FrameGenerationDecisions.steps(4, 4));
        // 40 fps on 120 Hz has no even count above 1: the multiplier stays as it was
        assertEquals(2, FrameGenerationDecisions.steps(3, 2));
        assertEquals(3, FrameGenerationDecisions.steps(6, 4));
    }

    @Test public void onlyMotionThatIsStoppingDampsExtrapolationAndNeverBelowSixtyPercent() {
        assertEquals(1f, FrameGenerationDecisions.damping(0, 0), 0f);
        // A camera turn whose speed varies keeps its full steps
        assertEquals(1f, FrameGenerationDecisions.damping(60, 100), 0f);
        assertEquals(1f, FrameGenerationDecisions.damping(50, 100), 0f);
        assertEquals(.92f, FrameGenerationDecisions.damping(40, 100), .0001f);
        assertEquals(.6f, FrameGenerationDecisions.damping(0, 100), 0f);
        assertEquals(1f, FrameGenerationDecisions.damping(120, 100), 0f);
    }
}
