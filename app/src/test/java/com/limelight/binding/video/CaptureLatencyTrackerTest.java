package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CaptureLatencyTrackerTest {
    private static final long MS = 1_000_000L;

    @Test
    public void noSamplesReadsUnavailable() {
        CaptureLatencyTracker tracker = new CaptureLatencyTracker(true);
        CaptureLatencyTracker.Stats stats = tracker.snapshot(10 * MS, -1);
        assertFalse(stats.hasSamples);
        assertTrue(stats.displayed);
        assertEquals(0, stats.uncertaintyUs);
    }

    @Test
    public void medianAndP95FollowTheSortedIndexes() {
        CaptureLatencyTracker tracker = new CaptureLatencyTracker(false);
        // 20 frames captured at 1 s, shown 1..20 ms later
        for (int i = 1; i <= 20; i++) {
            tracker.noteCapture(i, 1000 * MS);
            tracker.noteDisplayed(i, 1000 * MS + i * MS);
        }
        CaptureLatencyTracker.Stats stats = tracker.snapshot(1001 * MS, 250);
        assertTrue(stats.hasSamples);
        assertFalse(stats.displayed);
        // (n-1)/2 = 9 -> 10 ms; ceil(20*0.95)-1 = 18 -> 19 ms
        assertEquals(10_000, stats.medianUs);
        assertEquals(19_000, stats.p95Us);
        assertEquals(250, stats.uncertaintyUs);
    }

    @Test
    public void samplesOlderThanTheWindowDrop() {
        CaptureLatencyTracker tracker = new CaptureLatencyTracker(true);
        tracker.noteCapture(1, 100 * MS);
        tracker.noteDisplayed(1, 130 * MS);
        assertTrue(tracker.snapshot(131 * MS, 0).hasSamples);
        assertFalse(tracker.snapshot(130 * MS + CaptureLatencyTracker.WINDOW_NS, 0).hasSamples);
    }

    @Test
    public void aFrameShownPrunesTheOnesBeforeIt() {
        CaptureLatencyTracker tracker = new CaptureLatencyTracker(true);
        tracker.noteCapture(1, 100 * MS);
        tracker.noteCapture(2, 110 * MS);
        tracker.noteCapture(3, 120 * MS);
        tracker.noteDisplayed(2, 140 * MS);
        // Frame 1 was dropped: showing it later finds nothing; frame 3 is still pending
        tracker.noteDisplayed(1, 150 * MS);
        tracker.noteDisplayed(3, 150 * MS);
        CaptureLatencyTracker.Stats stats = tracker.snapshot(151 * MS, 0);
        // 30 ms (frame 2) and 30 ms (frame 3)
        assertEquals(30_000, stats.medianUs);
        assertEquals(30_000, stats.p95Us);
    }

    @Test
    public void impossibleMappingsAreIgnored() {
        CaptureLatencyTracker tracker = new CaptureLatencyTracker(false);
        tracker.noteCapture(1, 0);
        tracker.noteDisplayed(1, 10 * MS);
        // Shown before it was captured
        tracker.noteCapture(2, 50 * MS);
        tracker.noteDisplayed(2, 40 * MS);
        assertFalse(tracker.snapshot(60 * MS, 0).hasSamples);
    }
}
