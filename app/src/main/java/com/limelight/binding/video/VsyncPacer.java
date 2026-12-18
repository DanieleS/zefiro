package com.limelight.binding.video;

import java.util.Locale;

import com.limelight.LimeLog;

/**
 * The vsync timeline and the release times of the Smoothest and Lowest latency pacing engines.
 *
 * The display thread feeds it every vsync ({@link #onVsync}, with SurfaceFlinger's own frame
 * timeline on Android 13 and newer, see {@link VsyncTimeline}), and the thread that releases decoded
 * frames asks it when each one should reach the screen ({@link #displayNs}):
 *
 * <ul>
 * <li>Smoothest gives every frame its own turn. On a display that is a whole multiple of the stream's
 * rate each frame stays that many refreshes (fractional V-Sync); at the panel's own rate each takes the
 * next refresh nobody has claimed ({@link RefreshSlots}), so a burst of outputs is spread over refreshes
 * instead of the later ones replacing the earlier. It returns 0 (release as ever) where there is no grid.</li>
 * <li>Lowest latency presents at once and does not move for a short conflict at the latch. Only when
 * releases keep landing on the same side of the latch ({@link VsyncTimeline.LatchConflicts}) does it
 * give them separate refreshes, and it goes back to immediate when they stop.</li>
 * </ul>
 *
 * Ported from Nightjar's MediaCodecVsyncPacer without its host phase lock, the display queue watch
 * and the scheduled release of host frame times, none of which Zefiro has. Plain Java with no Android
 * dependency, so it can be unit tested on the JVM. All state is guarded by one lock.
 */
final class VsyncPacer {
    private final Object lock = new Object();
    private final boolean smoothest;
    private volatile int fpsMilliHz;

    // The display timeline
    private long vsyncTimeNs;
    private long intervalNs;
    /** How long before its vsync a buffer must be queued: the display's fixed value, or the live timeline's. */
    private long deadlineNs;
    /** The display's fixed presentation deadline, kept for the log line of the live timeline. */
    private long reportedDeadlineNs;
    private boolean liveDeadline;
    private long timelineSampleNs;
    private long loggedDeadlineLeadNs = -1;

    // Lowest latency recovery
    private final VsyncTimeline.LatchConflicts latchConflicts = new VsyncTimeline.LatchConflicts();
    private long previousFastReleaseNs;

    // Refresh slots and fractional holds
    private final RefreshSlots refreshSlots = new RefreshSlots();
    private final RefreshSlots.Slot refreshSlot = new RefreshSlots.Slot();
    private boolean refreshSlotsActive;
    private final FramePacingPolicy.HoldStamp holdStamp = new FramePacingPolicy.HoldStamp();
    private boolean holdStampActive;
    private int smoothHoldLogged = 1;
    private boolean slotPlateauLogged;
    private boolean slotSharedLogged;

    // The held refreshes by the rates they were worked out for
    private long cachedRefreshesIntervalNs;
    private int cachedRefreshesFpsMilliHz;
    private int cachedRefreshes = 1;

    VsyncPacer(boolean smoothest, int fpsMilliHz) {
        this.smoothest = smoothest;
        this.fpsMilliHz = fpsMilliHz;
    }

    boolean isSmoothest() {
        return smoothest;
    }

    void setFrameRateMilliHz(int fpsMilliHz) {
        this.fpsMilliHz = fpsMilliHz;
    }

    /** The display's mode, or its deadline, changed: wait for a sample from the new one. */
    void setDisplayTiming(long refreshIntervalNs, long presentationDeadlineNs) {
        synchronized (lock) {
            intervalNs = refreshIntervalNs;
            deadlineNs = presentationDeadlineNs;
            reportedDeadlineNs = presentationDeadlineNs;
            vsyncTimeNs = 0;
            liveDeadline = false;
            resetLatencySamples();
            forgetSlots();
        }
    }

    long intervalNs() {
        synchronized (lock) {
            return intervalNs;
        }
    }

    /** Whether the pacer has a refresh grid to aim at yet. */
    boolean hasGrid() {
        synchronized (lock) {
            return vsyncTimeNs != 0 && intervalNs > 0;
        }
    }

    /** The codec was flushed or restarted: nothing planned before it still holds. */
    void onCodecReset() {
        synchronized (lock) {
            resetLatencySamples();
            forgetSlots();
            holdStamp.reset();
            holdStampActive = false;
        }
    }

    /** Android 13 and newer: a vsync with SurfaceFlinger's own timeline for it. */
    void onFrameTimeline(long frameTimeNanos, long expectedPresentNs, long deadlineNanos, long appVsyncOffsetNs) {
        long interval = intervalNs();
        long anchorNs = VsyncTimeline.anchorNs(expectedPresentNs, frameTimeNanos, interval);
        // A presentation time that cannot be right says nothing about the deadline either.
        long leadNs = anchorNs > 0 ? VsyncTimeline.deadlineLeadNs(expectedPresentNs, deadlineNanos, interval) : -1;
        onVsync(frameTimeNanos, appVsyncOffsetNs, anchorNs, leadNs);
    }

    /** Older Android: a vsync from Choreographer's frame callback, with the display's fixed offsets. */
    void onVsync(long frameTimeNanos, long appVsyncOffsetNs) {
        onVsync(frameTimeNanos, appVsyncOffsetNs, 0, -1);
    }

    /** One vsync: anchorNs (0 = frameTime - appVsyncOffset), deadlineLeadNs (< 0 = keep the fixed one). */
    private void onVsync(long frameTimeNanos, long appVsyncOffsetNs, long anchorNs, long deadlineLeadNs) {
        long reportedNs;
        synchronized (lock) {
            // Keep the cadence monotonic even when VsyncTimeline.anchorNs steps by a refresh.
            long callbackVsyncNs = frameTimeNanos - appVsyncOffsetNs;
            vsyncTimeNs = anchorNs > 0 ? anchorNs : callbackVsyncNs;
            liveDeadline = anchorNs > 0 && deadlineLeadNs > 0;
            timelineSampleNs = frameTimeNanos;
            if (!liveDeadline || Math.abs(deadlineLeadNs - deadlineNs) > intervalNs / 2) {
                resetLatencySamples();
            }
            if (deadlineLeadNs >= 0) {
                deadlineNs = deadlineLeadNs;
            }
            reportedNs = reportedDeadlineNs;
            if (deadlineLeadNs < 0 || !VsyncTimeline.worthLogging(loggedDeadlineLeadNs, deadlineLeadNs)) {
                return;
            }
            loggedDeadlineLeadNs = deadlineLeadNs;
        }
        LimeLog.info(String.format(Locale.US,
                "Vsync timeline: buffers due %.2f ms before their vsync (the display reports %.2f ms)",
                deadlineLeadNs / 1e6, reportedNs / 1e6));
    }

    /**
     * When to release a frame that is ready at releaseNs for, on the System.nanoTime() clock; 0 means
     * release it untimed (as soon as possible, no grid to aim at).
     */
    long displayNs(long releaseNs) {
        synchronized (lock) {
            return smoothest ? smoothDisplayNs(releaseNs) : latencyDisplayNs(releaseNs);
        }
    }

    // Guarded by lock. A new timeline must not inherit a pending turn.
    private void resetLatencySamples() {
        previousFastReleaseNs = 0;
        latchConflicts.reset();
    }

    private void forgetSlots() {
        if (refreshSlotsActive || refreshSlot.vsyncNs != 0) {
            refreshSlots.reset();
            refreshSlotsActive = false;
            refreshSlot.vsyncNs = 0;
        }
    }

    // --- Lowest latency ---

    private long latencyDisplayNs(long releaseNs) {
        int fps = fpsMilliHz;
        long vsync = vsyncTimeNs;
        long interval = intervalNs;
        long recoveryLeadNs = 0;
        boolean fast = false;
        boolean restart = false;
        if (liveDeadline && FramePacingPolicy.validFrameRate(fps)) {
            long frameNs = FramePacingPolicy.frameIntervalNs(fps);
            long leadNs = deadlineNs;
            // The grid anchor can be nearly a refresh older than the callback it came from.
            // Age the sample by its frame time instead.
            if (interval <= VsyncTimeline.MAX_SHORT_TURN_NS && releaseNs >= vsync
                    && VsyncTimeline.freshAtPanelRate(releaseNs, timelineSampleNs, interval, leadNs, frameNs)) {
                // Track the turn of immediate outputs too. Waiting for a run of
                // collisions loses the first frame of every short crossing.
                fast = true;
                long spacingNs = releaseNs - previousFastReleaseNs;
                restart = previousFastReleaseNs == 0 || spacingNs < interval / 4 || spacingNs > 2 * interval;
                previousFastReleaseNs = releaseNs;
                // A half-millisecond safety margin can move an on-time release
                // across the latch. Allow 1% of a turn for the codec handoff.
                recoveryLeadNs = leadNs + interval / 100;
            } else {
                previousFastReleaseNs = 0;
                recoveryLeadNs = latchConflicts.recoveryLeadNs(releaseNs, vsync, interval, leadNs, frameNs);
            }
        } else {
            resetLatencySamples();
        }
        if (recoveryLeadNs != 0) {
            if (holdStampActive) {
                holdStampNs(releaseNs, 1, false);
            }
            if (fast) {
                return fastDisplayNs(releaseNs, vsync, interval, recoveryLeadNs, restart);
            }
            return stampRefreshSlot(releaseNs, vsync, interval, recoveryLeadNs, refreshSlot);
        }
        forgetSlots();
        return releaseNs;
    }

    private long fastDisplayNs(long releaseNs, long vsync, long interval, long leadNs, boolean restart) {
        long previousTurnNs = restart ? 0 : refreshSlot.vsyncNs;
        long previousTargetNs = refreshSlot.vsyncNs != 0 ? refreshSlot.targetNs : 0;
        long slackNs = FramePacingPolicy.latchSlackNs(releaseNs, vsync, interval, leadNs);
        // A frame arriving early can still take its predecessor's turn. Keep the
        // claim across jitter, letting the planner shed a sustained offset.
        if (restart) {
            forgetSlots();
        }
        refreshSlotsActive = true;
        refreshSlots.plan(releaseNs, vsync, interval, leadNs, refreshSlot);
        if (refreshSlot.vsyncNs == 0) {
            return releaseNs;
        }
        // A shorter live deadline can move the earliest reachable refresh back
        // under an existing claim. Never hold for two refreshes to preserve it.
        if (refreshSlot.holdNs > interval) {
            forgetSlots();
            return releaseNs;
        }

        // A release just past the predicted latch can still replace the previous
        // buffer. Make its own turn explicit without adding another refresh.
        boolean atEdge = previousTurnNs != 0 && slackNs > interval - interval / 16
                && Math.abs(refreshSlot.vsyncNs - previousTurnNs - interval) < interval / 2;
        if (refreshSlot.holdNs == 0 && !atEdge) {
            // Return to immediate timestamps without reversing a pending pair,
            // including when a tight burst restarts right after a held frame.
            refreshSlot.targetNs = Math.max(releaseNs, previousTargetNs + 1);
        }
        return refreshSlot.targetNs;
    }

    // --- Smoothest ---

    private long smoothDisplayNs(long releaseNs) {
        int refreshes = heldRefreshes();
        // A 1:1 stream has no fractional hold. Untimed releases in a burst could then
        // land on the same refresh and leave the next one empty. Give each output a
        // turn on the next refresh nobody has claimed.
        if (refreshes == 1) {
            // Forget a previous fractional cadence when the display changes modes.
            if (holdStampActive) {
                holdStampNs(releaseNs, 1, true);
            }
            long target = planRefreshSlot(releaseNs, refreshSlot);
            // Without a usable grid keep MediaCodec's untimed release.
            return refreshSlot.vsyncNs != 0 ? target : 0;
        }
        forgetSlots();
        return holdStampNs(releaseNs, refreshes, true);
    }

    private int heldRefreshes() {
        long interval = intervalNs;
        if (interval <= 0) {
            return 1;
        }
        int fps = fpsMilliHz;
        if (interval == cachedRefreshesIntervalNs && fps == cachedRefreshesFpsMilliHz) {
            return cachedRefreshes;
        }
        cachedRefreshes = FramePacingPolicy.refreshesPerFrame(1e9 / interval, fps / 1000.0, true);
        cachedRefreshesIntervalNs = interval;
        cachedRefreshesFpsMilliHz = fps;
        return cachedRefreshes;
    }

    private long holdStampNs(long releaseNs, int refreshes, boolean everyFrame) {
        boolean canHold = refreshes > 1 && vsyncTimeNs != 0 && intervalNs > 0;
        if (!canHold && !holdStampActive) {
            return 0;
        }
        if (everyFrame && canHold && refreshes != smoothHoldLogged) {
            smoothHoldLogged = refreshes;
            LimeLog.info(String.format(Locale.US,
                    "Smooth pacing: each frame waits for its turn, %d refreshes of %.2f ms", refreshes, intervalNs / 1e6));
        }
        long stampNs = holdStamp.step(releaseNs, vsyncTimeNs, intervalNs, deadlineNs, refreshes, everyFrame);
        holdStampActive = stampNs != 0;
        return stampNs;
    }

    private long planRefreshSlot(long releaseNs, RefreshSlots.Slot slot) {
        long frameNs = FramePacingPolicy.validFrameRate(fpsMilliHz) ? FramePacingPolicy.frameIntervalNs(fpsMilliHz) : 0;
        if (vsyncTimeNs == 0 || intervalNs <= 0 || !FramePacingPolicy.refreshSlotsApply(frameNs, intervalNs)) {
            forgetSlots();
            slot.clear();
            return releaseNs;
        }
        return stampRefreshSlot(releaseNs, vsyncTimeNs, intervalNs, deadlineNs, slot);
    }

    private long stampRefreshSlot(long releaseNs, long vsync, long interval, long leadNs, RefreshSlots.Slot slot) {
        refreshSlotsActive = true;
        refreshSlots.plan(releaseNs, vsync, interval, leadNs, slot);
        if (!slotPlateauLogged) {
            slotPlateauLogged = true;
            LimeLog.info(String.format(Locale.US,
                    "Frame pacing: each output takes the next free refresh, one per refresh (%.2f ms)", interval / 1e6));
        }
        if (slot.shared && !slotSharedLogged) {
            slotSharedLogged = true;
            LimeLog.info("Frame pacing: a surplus output shares the refresh already claimed, replacing the older buffer there");
        }
        return slot.targetNs;
    }
}
