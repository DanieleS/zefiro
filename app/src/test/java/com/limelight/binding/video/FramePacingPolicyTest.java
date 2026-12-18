package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FramePacingPolicyTest {
    private static final long INTERVAL = 8_333_333L;
    private static final long VSYNC = 1_000_000_000L;
    private static final long DEADLINE = 2_000_000L;

    @Test
    public void frameIntervalFollowsTheRateAndRejectsABogusOne() {
        assertEquals(16_666_666L, FramePacingPolicy.frameIntervalNs(60_000));
        assertEquals(8_333_333L, FramePacingPolicy.frameIntervalNs(120_000));
        assertThrows(IllegalArgumentException.class, () -> FramePacingPolicy.frameIntervalNs(0));
        assertThrows(IllegalArgumentException.class, () -> FramePacingPolicy.frameIntervalNs(2_000_000));
    }

    @Test
    public void aStreamFasterThanTheReportedRefreshExceedsIt() {
        assertTrue(FramePacingPolicy.streamExceedsDisplayRefresh(120_000, 16_666_667L));
        assertFalse(FramePacingPolicy.streamExceedsDisplayRefresh(60_000, 16_666_667L));
        assertFalse("61 fps on 60 Hz is within the 2%", FramePacingPolicy.streamExceedsDisplayRefresh(61_000, 16_666_667L));
        assertFalse("no refresh known", FramePacingPolicy.streamExceedsDisplayRefresh(60_000, 0));
        assertFalse("no rate known", FramePacingPolicy.streamExceedsDisplayRefresh(0, 16_666_667L));
    }

    @Test
    public void refreshSlotsApplyAtTheSameRateWithin2Percent() {
        assertTrue(FramePacingPolicy.refreshSlotsApply(16_666_667L, 16_666_667L));
        assertTrue("60 on 59.94", FramePacingPolicy.refreshSlotsApply(16_666_667L, 16_683_350L));
        assertFalse("60 on 120", FramePacingPolicy.refreshSlotsApply(16_666_667L, 8_333_333L));
        assertFalse(FramePacingPolicy.refreshSlotsApply(0, 8_333_333L));
        assertFalse(FramePacingPolicy.refreshSlotsApply(8_333_333L, 0));
    }

    @Test
    public void firstVsyncIsTheNextOneAfterTheLeadAndNeverTheOneBehind() {
        assertEquals(VSYNC + INTERVAL, FramePacingPolicy.firstVsyncNs(VSYNC - 500_000, VSYNC, INTERVAL, 0));
        assertEquals(VSYNC + INTERVAL, FramePacingPolicy.firstVsyncNs(VSYNC + 1_000, VSYNC, INTERVAL, DEADLINE));
        assertEquals("a frame ready 7 ms in has 2 ms to make the next vsync",
                VSYNC + 2 * INTERVAL, FramePacingPolicy.firstVsyncNs(VSYNC + 7_000_000L, VSYNC, INTERVAL, DEADLINE));
        assertEquals("no grid yet", 0, FramePacingPolicy.firstVsyncNs(VSYNC, 0, INTERVAL, DEADLINE));
        assertEquals(0, FramePacingPolicy.firstVsyncNs(VSYNC, VSYNC, 0, DEADLINE));
    }

    @Test
    public void nextVsyncTimeIsNowBeforeTheFirstSample() {
        assertEquals(VSYNC + 1_000, FramePacingPolicy.nextVsyncTimeNs(VSYNC + 1_000, 0, INTERVAL, DEADLINE));
        assertEquals(VSYNC + INTERVAL, FramePacingPolicy.nextVsyncTimeNs(VSYNC + 1_000, VSYNC, INTERVAL, DEADLINE));
    }

    @Test
    public void latchSlackIsTheTimeToTheNextLatchEvenAcrossNewerCallbacks() {
        assertEquals(-1, FramePacingPolicy.latchSlackNs(VSYNC + 1_000, 0, INTERVAL, DEADLINE));
        for (int advance = 0; advance <= 3; advance++) {
            long latest = VSYNC + advance * 10_000_000L;
            assertEquals(3_000_000L, FramePacingPolicy.latchSlackNs(VSYNC + 5_000_000L, latest, 10_000_000L, DEADLINE));
            assertEquals(10_000_000L, FramePacingPolicy.latchSlackNs(VSYNC + 8_000_000L, latest, 10_000_000L, DEADLINE));
        }
    }

    @Test
    public void aHeldFrameKeepsItsRefreshesAndAFreshOneStartsAtTheEarliest() {
        long last = VSYNC + 10 * INTERVAL;
        long earliest = last + 6 * INTERVAL;
        assertEquals(last + 2 * INTERVAL,
                FramePacingPolicy.heldTargetNs(last + INTERVAL, last + 3_000, VSYNC, INTERVAL, 2, false));
        assertEquals("no hold", earliest, FramePacingPolicy.heldTargetNs(earliest, last, VSYNC, INTERVAL, 1, false));
        assertEquals("nothing held before", earliest, FramePacingPolicy.heldTargetNs(earliest, 0, VSYNC, INTERVAL, 2, false));

        long a = FramePacingPolicy.heldTargetNs(earliest, last, VSYNC, INTERVAL, 2, false);
        long b = FramePacingPolicy.heldTargetNs(earliest, a, VSYNC, INTERVAL, 2, false);
        long c = FramePacingPolicy.heldTargetNs(earliest, b, VSYNC, INTERVAL, 2, false);
        assertEquals(earliest, a);
        assertEquals(earliest + INTERVAL, b);
        assertEquals(earliest + INTERVAL, c);

        long ea = FramePacingPolicy.heldTargetNs(earliest, last, VSYNC, INTERVAL, 2, true);
        long eb = FramePacingPolicy.heldTargetNs(earliest, ea, VSYNC, INTERVAL, 2, true);
        long ec = FramePacingPolicy.heldTargetNs(earliest, eb, VSYNC, INTERVAL, 2, true);
        assertEquals(earliest, ea);
        assertEquals(earliest + 2 * INTERVAL, eb);
        assertEquals(earliest + 2 * INTERVAL, ec);
    }

    @Test
    public void aFrameAimedARefreshAndTheSpareTooEarlyIsEarly() {
        assertTrue(FramePacingPolicy.earlyForTurn(83_000_000L, 100_000_000L, INTERVAL, 5_000_000L));
        assertFalse(FramePacingPolicy.earlyForTurn(84_000_000L, 100_000_000L, INTERVAL, 5_000_000L));
        assertFalse(FramePacingPolicy.earlyForTurn(0, 100_000_000L, 0, 0));
    }

    @Test
    public void wholeMultiplesHoldAFrameThatManyRefreshes() {
        assertEquals(2, FramePacingPolicy.refreshesPerFrame(120.0, 60.0, true));
        assertEquals(3, FramePacingPolicy.refreshesPerFrame(120.0, 40.0, true));
        assertEquals(4, FramePacingPolicy.refreshesPerFrame(120.0, 30.0, true));
        assertEquals(4, FramePacingPolicy.refreshesPerFrame(240.0, 60.0, true));
        assertEquals("the display's own rate", 1, FramePacingPolicy.refreshesPerFrame(120.0, 120.0, true));
        assertEquals(2, FramePacingPolicy.refreshesPerFrame(119.88, 59.94, true));
        assertEquals(2, FramePacingPolicy.refreshesPerFrame(143.9, 72.0, true));
    }

    @Test
    public void noMultipleOrNoRateShowsEachFrameAtTheNextRefresh() {
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(75.0, 60.0, true));
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(144.0, 60.0, true));
        assertEquals("more than 4 refreshes a frame", 1, FramePacingPolicy.refreshesPerFrame(240.0, 50.0, true));
        assertEquals("fractional off", 1, FramePacingPolicy.refreshesPerFrame(120.0, 60.0, false));
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(0.0, 60.0, true));
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(120.0, 0.0, true));
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(Double.NaN, 60.0, true));
        assertEquals(1, FramePacingPolicy.refreshesPerFrame(121.5, 60.0, true));
    }

    @Test
    public void lowestLatencyDrainsEveryOlderOutputUpToTheLimit() {
        assertTrue(FramePacingPolicy.shouldDrainOutput(true, 0, 1_000, 60_000, 0));
        assertTrue(FramePacingPolicy.shouldDrainOutput(true, 0, 1_000, 60_000, FramePacingPolicy.MAX_OUTPUT_DRAIN - 1));
        assertFalse(FramePacingPolicy.shouldDrainOutput(true, 0, 1_000, 60_000, FramePacingPolicy.MAX_OUTPUT_DRAIN));
    }

    @Test
    public void smoothestOnlyCatchesUpPastAFrameThatWaitedTooLong() {
        long enqueue = 1_000_000_000L;
        assertFalse("unknown enqueue time", FramePacingPolicy.shouldDrainOutput(false, 0, enqueue + 500_000_000L, 60_000, 0));
        assertFalse("one frame old", FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 16_000_000L, 60_000, 0));
        assertFalse("high rates keep the 20 ms floor", FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 19_000_000L, 240_000, 0));
        assertTrue(FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 25_000_000L, 240_000, 0));
        assertTrue(FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 40_000_000L, 60_000, 0));
        assertTrue("a slow stream is capped at 250 ms", FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 300_000_000L, 1_000, 0));
        assertFalse(FramePacingPolicy.shouldDrainOutput(false, enqueue, enqueue + 300_000_000L, 60_000, FramePacingPolicy.MAX_OUTPUT_DRAIN));
    }

    @Test
    public void aCatchUpTurnNeverTakesLessThanFourMilliseconds() {
        assertTrue(FramePacingPolicy.hasOutputDrainTimeRemaining(10_000_000L, 60_000));
        assertFalse(FramePacingPolicy.hasOutputDrainTimeRemaining(20_000_000L, 60_000));
        assertTrue(FramePacingPolicy.hasOutputDrainTimeRemaining(3_000_000L, 1_000_000));
        assertFalse(FramePacingPolicy.hasOutputDrainTimeRemaining(5_000_000L, 1_000_000));
        assertFalse(FramePacingPolicy.hasOutputDrainTimeRemaining(-1, 60_000));
    }

    @Test
    public void holdStampStaysOnWithoutAHoldOrAGrid() {
        FramePacingPolicy.HoldStamp stamp = new FramePacingPolicy.HoldStamp();
        assertEquals(0, stamp.step(VSYNC, VSYNC, INTERVAL, DEADLINE, 1, true));
        assertEquals(0, stamp.step(VSYNC, 0, INTERVAL, DEADLINE, 2, true));
        assertEquals(0, stamp.step(VSYNC, VSYNC, 0, DEADLINE, 2, true));
        assertEquals(1, stamp.heldAnchorRefreshes);
    }

    @Test
    public void holdStampGivesEachFrameItsOwnTurnTwoRefreshesApart() {
        FramePacingPolicy.HoldStamp stamp = new FramePacingPolicy.HoldStamp();
        long first = stamp.step(VSYNC + 1_000_000L, VSYNC, INTERVAL, DEADLINE, 2, true);
        assertEquals(VSYNC + INTERVAL - INTERVAL / 2, first);
        assertEquals(2, stamp.heldAnchorRefreshes);
        long second = stamp.step(VSYNC + 9_000_000L, VSYNC, INTERVAL, DEADLINE, 2, true);
        assertEquals(2 * INTERVAL, second - first);
        // Back to one refresh forgets the cadence
        assertEquals(0, stamp.step(VSYNC + 20_000_000L, VSYNC, INTERVAL, DEADLINE, 1, true));
        assertEquals(1, stamp.heldAnchorRefreshes);
        assertEquals(0, stamp.heldTargetNs);
    }
}
