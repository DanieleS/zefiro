package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VsyncTimelineTest {
    private static final long INTERVAL = 10_000_000L;
    private static final long FRAME_TIME = 1_000_000_000L;

    @Test
    public void theAnchorIsTheLatestVsyncOnTheTimelineThatHasHappened() {
        assertEquals(995_000_000L, VsyncTimeline.anchorNs(1_025_000_000L, FRAME_TIME, INTERVAL));
        assertEquals("a presentation exactly on the frame time", FRAME_TIME,
                VsyncTimeline.anchorNs(FRAME_TIME, FRAME_TIME, INTERVAL));
        assertEquals(FRAME_TIME, VsyncTimeline.anchorNs(1_020_000_000L, FRAME_TIME, INTERVAL));
    }

    @Test
    public void valuesThatCannotBeATimelineGiveNoAnchor() {
        assertEquals("presented before it started", 0, VsyncTimeline.anchorNs(FRAME_TIME - 1, FRAME_TIME, INTERVAL));
        assertEquals(0, VsyncTimeline.anchorNs(1_025_000_000L, FRAME_TIME, 0));
        assertEquals(0, VsyncTimeline.anchorNs(0, FRAME_TIME, INTERVAL));
        assertEquals(0, VsyncTimeline.anchorNs(1_025_000_000L, 0, INTERVAL));
    }

    @Test
    public void theLeadIsTheExpectedPresentationLessTheDeadline() {
        assertEquals(5_000_000L, VsyncTimeline.deadlineLeadNs(1_025_000_000L, 1_020_000_000L, INTERVAL));
        assertEquals("a deadline after its vsync", -1,
                VsyncTimeline.deadlineLeadNs(1_025_000_000L, 1_026_000_000L, INTERVAL));
        assertEquals("more than three refreshes", -1,
                VsyncTimeline.deadlineLeadNs(1_025_000_000L, 990_000_000L, INTERVAL));
        assertEquals(30_000_000L, VsyncTimeline.deadlineLeadNs(1_025_000_000L, 995_000_000L, INTERVAL));
        assertEquals(-1, VsyncTimeline.deadlineLeadNs(1_025_000_000L, 0, INTERVAL));
        assertEquals(-1, VsyncTimeline.deadlineLeadNs(1_025_000_000L, 1_020_000_000L, 0));
    }

    @Test
    public void aLeadIsLoggedAgainOnlyWhenItMovedByAMillisecond() {
        assertTrue(VsyncTimeline.worthLogging(-1, 5_000_000L));
        assertFalse(VsyncTimeline.worthLogging(5_000_000L, 5_400_000L));
        assertTrue(VsyncTimeline.worthLogging(5_000_000L, 6_000_000L));
        assertTrue(VsyncTimeline.worthLogging(5_000_000L, 4_000_000L));
    }

    @Test
    public void aSampleIsFreshAtThePanelRateWhenTheStreamHasTheSameRateAndTheSampleIsRecent() {
        long interval = 8_333_333L;
        assertTrue(VsyncTimeline.freshAtPanelRate(FRAME_TIME + 3_000_000L, FRAME_TIME, interval, 2_000_000L, interval));
        assertFalse("a stream at half the rate", VsyncTimeline.freshAtPanelRate(
                FRAME_TIME + 3_000_000L, FRAME_TIME, interval, 2_000_000L, 2 * interval));
        assertFalse("a sample from long ago", VsyncTimeline.freshAtPanelRate(
                FRAME_TIME + 3 * interval, FRAME_TIME, interval, 2_000_000L, interval));
        assertFalse("released before the sample", VsyncTimeline.freshAtPanelRate(
                FRAME_TIME - 1, FRAME_TIME, interval, 2_000_000L, interval));
        assertFalse("no live deadline", VsyncTimeline.freshAtPanelRate(
                FRAME_TIME + 3_000_000L, FRAME_TIME, interval, 0, interval));
    }

    @Test
    public void aHealthyStreamAtThePanelRateNeverStartsARecovery() {
        VsyncTimeline.LatchConflicts conflicts = new VsyncTimeline.LatchConflicts();
        for (int i = 0; i < 300; i++) {
            long anchor = FRAME_TIME + i * INTERVAL;
            assertEquals(0, conflicts.recoveryLeadNs(anchor + 3_000_000L, anchor, INTERVAL, 2_000_000L, INTERVAL));
        }
    }

    @Test
    public void aStaleSampleOrADifferentRateKeepsReleasingImmediately() {
        VsyncTimeline.LatchConflicts conflicts = new VsyncTimeline.LatchConflicts();
        assertEquals(0, conflicts.recoveryLeadNs(FRAME_TIME + 100_000_000L, FRAME_TIME, INTERVAL, 2_000_000L, INTERVAL));
        assertEquals(0, conflicts.recoveryLeadNs(FRAME_TIME + 3_000_000L, FRAME_TIME, INTERVAL, 2_000_000L, 2 * INTERVAL));
    }
}
