package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RefreshSlotsTest {
    private static final long INTERVAL = 16_666_667L;
    private static final long VSYNC = 1_000_000_000L;
    private static final long LEAD = 8_000_000L;

    private final RefreshSlots slots = new RefreshSlots();
    private final RefreshSlots.Slot slot = new RefreshSlots.Slot();

    @Test
    public void withoutAGridThereIsNoSlot() {
        slot.vsyncNs = 5;
        slots.plan(VSYNC, 0, INTERVAL, LEAD, slot);
        assertEquals(0, slot.vsyncNs);
        slots.plan(VSYNC, VSYNC, 0, LEAD, slot);
        assertEquals(0, slot.vsyncNs);
    }

    @Test
    public void theFirstFrameTakesTheEarliestRefreshHalfAnIntervalAhead() {
        slots.plan(VSYNC + 1_000_000L, VSYNC, INTERVAL, LEAD, slot);
        assertEquals(VSYNC + INTERVAL, slot.vsyncNs);
        assertEquals(VSYNC + INTERVAL - INTERVAL / 2, slot.targetNs);
        assertFalse(slot.shared);
        assertEquals(0, slot.holdNs);
        assertEquals(1, slots.planned());
    }

    @Test
    public void aBurstIsSpreadOverRefreshesAndASurplusFrameSharesOne() {
        slots.plan(VSYNC + 1_000_000L, VSYNC, INTERVAL, LEAD, slot);
        long first = slot.vsyncNs;

        slots.plan(VSYNC + 2_000_000L, VSYNC, INTERVAL, LEAD, slot);
        assertEquals("the next free refresh", first + INTERVAL, slot.vsyncNs);
        assertFalse(slot.shared);
        assertEquals(INTERVAL, slot.holdNs);

        slots.plan(VSYNC + 3_000_000L, VSYNC, INTERVAL, LEAD, slot);
        assertTrue("two refreshes behind: the one already claimed", slot.shared);
        assertEquals(first + INTERVAL, slot.vsyncNs);
        assertEquals(1, slots.shared());
        assertEquals(2, slots.planned());
    }

    @Test
    public void frameAtTheirOwnRateEachTakeTheirOwnRefresh() {
        long previous = 0;
        for (int i = 0; i < 20; i++) {
            long vsync = VSYNC + i * INTERVAL;
            slots.plan(vsync + 1_000_000L, vsync, INTERVAL, LEAD, slot);
            assertFalse(slot.shared);
            assertEquals(0, slot.holdNs);
            if (previous != 0) {
                assertEquals(INTERVAL, slot.vsyncNs - previous);
            }
            previous = slot.vsyncNs;
        }
    }

    @Test
    public void earliestClaimedSaysWhetherTheNextRefreshIsTaken() {
        assertFalse("nothing planned yet", slots.earliestClaimed(VSYNC + 1_000_000L, VSYNC, INTERVAL, LEAD));
        slots.plan(VSYNC + 1_000_000L, VSYNC, INTERVAL, LEAD, slot);
        assertTrue(slots.earliestClaimed(VSYNC + 2_000_000L, VSYNC, INTERVAL, LEAD));
        assertFalse("a frame ready a refresh later finds its refresh free",
                slots.earliestClaimed(VSYNC + 1_000_000L + INTERVAL, VSYNC, INTERVAL, LEAD));
    }

    @Test
    public void aNewIntervalAndAResetForgetTheGrid() {
        slots.plan(VSYNC + 1_000_000L, VSYNC, INTERVAL, LEAD, slot);
        slots.plan(VSYNC + 2_000_000L, VSYNC, 8_333_333L, LEAD, slot);
        assertFalse("a new interval starts over, no claim", slot.shared);
        assertEquals(0, slot.holdNs);

        slots.reset();
        assertFalse(slots.earliestClaimed(VSYNC + 2_000_000L, VSYNC, 8_333_333L, LEAD));
    }

    @Test
    public void aHoldThatNeverEndsIsShedAfterThreeHundredMilliseconds() {
        // Frames at twice the refresh rate: each finds its refresh taken by the one before. A hold
        // of a refresh that is never released would keep that latency for the rest of the stream.
        long firstHoldReadyNs = 0;
        long shedReadyNs = 0;
        for (int i = 0; i < 200 && shedReadyNs == 0; i++) {
            long ready = VSYNC + 1_000_000L + i * (INTERVAL / 2);
            slots.plan(ready, VSYNC, INTERVAL, LEAD, slot);
            if (slot.holdNs > 0 && firstHoldReadyNs == 0) {
                firstHoldReadyNs = ready;
            }
            if (firstHoldReadyNs != 0 && slot.shared && slot.holdNs == 0) {
                shedReadyNs = ready;
            }
        }
        assertTrue("the hold was shed", shedReadyNs != 0);
        assertTrue("not before the hold lasted 250 ms", shedReadyNs - firstHoldReadyNs >= 250_000_000L);
    }
}
