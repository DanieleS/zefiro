package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VsyncPacerTest {
    private static final long INTERVAL_120 = 8_333_333L;
    private static final long DEADLINE = 2_000_000L;
    private static final long VSYNC = 1_000_000_000L;
    private static final long MS = 1_000_000L;

    private static VsyncPacer pacer(boolean smoothest, int fpsMilliHz, long intervalNs) {
        VsyncPacer pacer = new VsyncPacer(smoothest, fpsMilliHz);
        pacer.setDisplayTiming(intervalNs, DEADLINE);
        return pacer;
    }

    @Test
    public void withoutAVsyncSampleSmoothestReleasesUntimedAndLowestLatencyAtOnce() {
        assertEquals(0, pacer(true, 60_000, INTERVAL_120).displayNs(VSYNC));
        assertEquals(0, pacer(true, 120_000, INTERVAL_120).displayNs(VSYNC));
        assertEquals(VSYNC, pacer(false, 120_000, INTERVAL_120).displayNs(VSYNC));
        assertFalse(pacer(true, 60_000, INTERVAL_120).hasGrid());
    }

    @Test
    public void smoothestHoldsEachFrameOfASixtyFpsStreamTwoRefreshesOn120Hz() {
        VsyncPacer pacer = pacer(true, 60_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);
        assertTrue(pacer.hasGrid());

        long first = pacer.displayNs(VSYNC + 1 * MS);
        assertEquals("the next refresh, half an interval ahead", VSYNC + INTERVAL_120 - INTERVAL_120 / 2, first);
        long second = pacer.displayNs(VSYNC + 9 * MS);
        assertEquals("one frame later: two refreshes on", 2 * INTERVAL_120, second - first);
        long third = pacer.displayNs(VSYNC + 17 * MS);
        assertEquals(2 * INTERVAL_120, third - second);
    }

    @Test
    public void smoothestGivesBurstOutputsOfAOneToOneStreamTheirOwnRefresh() {
        VsyncPacer pacer = pacer(true, 120_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);

        long first = pacer.displayNs(VSYNC + 1 * MS);
        long second = pacer.displayNs(VSYNC + 2 * MS);
        assertEquals(VSYNC + INTERVAL_120 - INTERVAL_120 / 2, first);
        assertEquals("the next free refresh, not the same one", INTERVAL_120, second - first);
    }

    @Test
    public void smoothestLeavesAStreamThatFitsNoGridUntimed() {
        // 60 fps on a 90 Hz panel: no whole multiple and not the panel's own rate
        VsyncPacer pacer = pacer(true, 60_000, 11_111_111L);
        pacer.onVsync(VSYNC, 0);
        assertEquals(0, pacer.displayNs(VSYNC + 1 * MS));
        assertEquals(0, pacer.displayNs(VSYNC + 2 * MS));
    }

    @Test
    public void aDisplayModeChangeWaitsForAFreshVsync() {
        VsyncPacer pacer = pacer(true, 120_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);
        assertTrue(pacer.hasGrid());
        pacer.setDisplayTiming(16_666_667L, DEADLINE);
        assertFalse(pacer.hasGrid());
        assertEquals(0, pacer.displayNs(VSYNC + 1 * MS));
        assertEquals(16_666_667L, pacer.intervalNs());
    }

    @Test
    public void aCodecResetForgetsThePlannedTurns() {
        VsyncPacer pacer = pacer(true, 120_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);
        long first = pacer.displayNs(VSYNC + 1 * MS);
        pacer.displayNs(VSYNC + 2 * MS);
        pacer.onCodecReset();
        assertEquals("starts over at the earliest refresh", first, pacer.displayNs(VSYNC + 1 * MS));
    }

    @Test
    public void lowestLatencyPresentsAtOnceWithoutALiveTimeline() {
        VsyncPacer pacer = pacer(false, 120_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);
        for (int i = 0; i < 100; i++) {
            long release = VSYNC + i * INTERVAL_120 + 3 * MS;
            assertEquals(release, pacer.displayNs(release));
        }
    }

    @Test
    public void lowestLatencyKeepsAnOnTimeFrameImmediateWithALiveTimeline() {
        VsyncPacer pacer = pacer(false, 120_000, INTERVAL_120);
        // Android 13: the frame at VSYNC is presented 2 refreshes on and is due 5 ms ahead of that
        long expected = VSYNC + 2 * INTERVAL_120;
        pacer.onFrameTimeline(VSYNC, expected, expected - 5 * MS, 0);
        long release = VSYNC + 1 * MS;
        assertEquals(release, pacer.displayNs(release));
    }

    @Test
    public void aTimelineThatCannotBeRightKeepsTheFixedValues() {
        VsyncPacer pacer = pacer(false, 120_000, INTERVAL_120);
        // Presented before the frame time: no anchor, the callback time less the offset is used
        pacer.onFrameTimeline(VSYNC, VSYNC - 1, VSYNC - 1 - 5 * MS, 0);
        assertTrue(pacer.hasGrid());
        long release = VSYNC + 3 * MS;
        assertEquals(release, pacer.displayNs(release));
    }

    @Test
    public void theFrameRateCanChangeMidStream() {
        VsyncPacer pacer = pacer(true, 60_000, INTERVAL_120);
        pacer.onVsync(VSYNC, 0);
        long first = pacer.displayNs(VSYNC + 1 * MS);
        long second = pacer.displayNs(VSYNC + 9 * MS);
        assertEquals(2 * INTERVAL_120, second - first);

        pacer.setFrameRateMilliHz(120_000);
        pacer.onCodecReset();
        long a = pacer.displayNs(VSYNC + 20 * MS);
        long b = pacer.displayNs(VSYNC + 21 * MS);
        assertEquals("every refresh now", INTERVAL_120, b - a);
    }
}
