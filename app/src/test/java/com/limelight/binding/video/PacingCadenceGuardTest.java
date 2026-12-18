package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PacingCadenceGuardTest {
    private static final long MS = 1_000_000L;
    private static final long FRAME_60 = 16_666_667L;
    // A 90 Hz panel under a 60 fps stream: no whole multiple
    private static final long REFRESH_90 = 11_111_111L;

    @Test
    public void aRefreshIsMismatchedUnlessItIsAWholeMultipleOrDivisorOfTheStream() {
        assertFalse(PacingCadenceGuard.isMismatchedRefresh(60_000, 16_666_667L));
        assertFalse("120 Hz under 60 fps", PacingCadenceGuard.isMismatchedRefresh(60_000, 8_333_333L));
        assertFalse("60 Hz under 120 fps", PacingCadenceGuard.isMismatchedRefresh(120_000, 16_666_667L));
        assertFalse("59.94 under 60", PacingCadenceGuard.isMismatchedRefresh(60_000, 16_683_350L));
        assertTrue("90 Hz under 60 fps", PacingCadenceGuard.isMismatchedRefresh(60_000, REFRESH_90));
        assertTrue("144 Hz under 60 fps", PacingCadenceGuard.isMismatchedRefresh(60_000, 6_944_444L));
        assertFalse("unknown rate", PacingCadenceGuard.isMismatchedRefresh(0, REFRESH_90));
        assertFalse("unknown refresh", PacingCadenceGuard.isMismatchedRefresh(60_000, 0));
    }

    @Test
    public void theResidencyBudgetIsTwoFramesMatchedAndTighterWhenMismatched() {
        assertEquals(2 * FRAME_60, PacingCadenceGuard.residencyBudgetNs(FRAME_60, REFRESH_90, false));
        assertEquals("a frame and half a refresh", FRAME_60 + REFRESH_90 / 2,
                PacingCadenceGuard.residencyBudgetNs(FRAME_60, REFRESH_90, true));
        assertEquals("a slow panel cannot loosen the cap", FRAME_60 + FRAME_60 / 2,
                PacingCadenceGuard.residencyBudgetNs(FRAME_60, 100 * MS, true));
        assertEquals(FRAME_60 + 2 * MS, PacingCadenceGuard.residencyBudgetNs(FRAME_60, 4 * MS, true));
        assertEquals(0, PacingCadenceGuard.residencyBudgetNs(0, REFRESH_90, true));
    }

    @Test
    public void aCadenceShiftArmsOneFlush() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        assertFalse("the first report is a baseline", guard.onStreamOrDisplayCadence(60_000, FRAME_60));
        assertFalse(guard.consumePendingFlush());
        assertFalse("within 1.5%", guard.onStreamOrDisplayCadence(60_500, 16_700_000L));
        assertTrue("the panel went 60 to 120 Hz", guard.onStreamOrDisplayCadence(60_000, 8_333_333L));
        assertTrue(guard.consumePendingFlush());
        assertFalse("one-shot", guard.consumePendingFlush());
        assertTrue("the stream went 60 to 120 fps", guard.onStreamOrDisplayCadence(120_000, 8_333_333L));
        assertTrue(guard.consumePendingFlush());
    }

    @Test
    public void aReconnectArmsAFlushThatAResetClears() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onReconnect();
        guard.onFlushOrReset();
        assertFalse(guard.consumePendingFlush());
        guard.onReconnect();
        assertTrue(guard.consumePendingFlush());
    }

    @Test
    public void aPendingFlushIsReportedInsteadOfAnEvaluation() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onReconnect();
        assertEquals(PacingCadenceGuard.Action.FLUSH_STALE_CADENCE,
                guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true));
        assertEquals(PacingCadenceGuard.Action.HOLD, guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true));
    }

    @Test
    public void aMatchedRefreshAndOtherModesNeverTrim() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onStreamOrDisplayCadence(60_000, FRAME_60);
        for (int i = 0; i < 100; i++) {
            assertEquals(PacingCadenceGuard.Action.HOLD,
                    guard.evaluateResidency(i == 0 ? 5 * MS : 80 * MS, FRAME_60, FRAME_60, 3, true));
        }
        PacingCadenceGuard other = new PacingCadenceGuard();
        other.onStreamOrDisplayCadence(60_000, REFRESH_90);
        for (int i = 0; i < 100; i++) {
            assertEquals(PacingCadenceGuard.Action.HOLD,
                    other.evaluateResidency(i == 0 ? 5 * MS : 80 * MS, FRAME_60, REFRESH_90, 3, false));
        }
        assertEquals(0, guard.totalTrims() + other.totalTrims());
    }

    @Test
    public void sustainedResidencyOnAMismatchedRefreshTrimsOneFrame() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onStreamOrDisplayCadence(60_000, REFRESH_90);
        assertEquals(PacingCadenceGuard.Action.HOLD, guard.evaluateResidency(5 * MS, FRAME_60, REFRESH_90, 2, true));
        for (int i = 1; i < PacingCadenceGuard.SUSTAINED_RESIDENCY_FRAMES; i++) {
            assertEquals(PacingCadenceGuard.Action.HOLD, guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true));
        }
        assertEquals(PacingCadenceGuard.Action.TRIM_ONE_FRAME,
                guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true));
        assertEquals(1, guard.totalTrims());
        assertEquals(40 * MS, guard.peakResidencyNs());
        assertTrue(guard.isLastMismatchedRefresh());
    }

    @Test
    public void nothingBehindMeansNothingToTrim() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onStreamOrDisplayCadence(60_000, REFRESH_90);
        guard.evaluateResidency(5 * MS, FRAME_60, REFRESH_90, 0, true);
        for (int i = 0; i < 50; i++) {
            assertEquals(PacingCadenceGuard.Action.HOLD, guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 0, true));
        }
        assertEquals(0, guard.totalTrims());
    }

    @Test
    public void aTrimThatDoesNotShortenResidencyRaisesTheBaseline() {
        PacingCadenceGuard guard = new PacingCadenceGuard();
        guard.onStreamOrDisplayCadence(60_000, REFRESH_90);
        guard.evaluateResidency(5 * MS, FRAME_60, REFRESH_90, 2, true);
        PacingCadenceGuard.Action action = PacingCadenceGuard.Action.HOLD;
        for (int i = 0; i < PacingCadenceGuard.SUSTAINED_RESIDENCY_FRAMES && action == PacingCadenceGuard.Action.HOLD; i++) {
            action = guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true);
        }
        assertEquals(PacingCadenceGuard.Action.TRIM_ONE_FRAME, action);
        // The pipeline floor rose: residency stays at 40 ms after the trim, so it is the new normal
        for (int i = 0; i < 200; i++) {
            assertEquals(PacingCadenceGuard.Action.HOLD, guard.evaluateResidency(40 * MS, FRAME_60, REFRESH_90, 2, true));
        }
        assertEquals(1, guard.totalTrims());
    }
}
