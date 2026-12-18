package com.limelight.binding.video;

/**
 * The arithmetic of the vsync pacing engine (the Smoothest and Lowest latency engines): the
 * display refresh grid, fractional V-Sync holds and how far a queued frame may age. Plain Java with
 * no Android dependency, so it can be unit tested on the JVM.
 *
 * Ported from Nightjar's FramePacingPolicy and nightjar_policy::vsync / video_pacing, where it is
 * Rust behind JNI; here it is Java.
 */
public final class FramePacingPolicy {
    private FramePacingPolicy() {
    }

    /** Keeps one renderer turn finite even if decoder output keeps arriving while it catches up. */
    static final int MAX_OUTPUT_DRAIN = 64;

    /** Floor on the age at which Smoothest catches up, so a healthy high-rate stream is never cut. */
    static final long MIN_SMOOTH_DRAIN_AGE_NS = 20_000_000L;

    /** Cap on the age of a queued frame before Smoothest catches up. */
    static final long MAX_QUEUED_FRAME_NS = 250_000_000L;

    static final int MIN_FPS_MILLI_HZ = 1_000;
    static final int MAX_FPS_MILLI_HZ = 1_000_000;

    /** Minimum time a catch-up turn may spend draining, so very fast streams do not starve the decoder. */
    static final long MIN_OUTPUT_DRAIN_BUDGET_NS = 4_000_000L;

    /** How far a refresh may be from a whole multiple of the stream's rate, per multiple. */
    static final double RATE_TOLERANCE_HZ = 0.5;
    /** The most refreshes fractional V-Sync holds a frame for. */
    static final int MAX_HELD_REFRESHES = 4;

    /** How far the frame interval may be from the refresh interval for one-frame-per-refresh slots, in percent. */
    static final long REFRESH_SLOT_RATE_TOLERANCE_PERCENT = 2;

    static final long EARLY_FOR_NS = 2_000_000_000L;
    static final long EARLY_SPARE_NS = 3_000_000L;

    /** The interval of a stream frame rate given in milli-Hz; an unusable rate throws. */
    static long frameIntervalNs(int fpsMilliHz) {
        if (fpsMilliHz >= MIN_FPS_MILLI_HZ && fpsMilliHz <= MAX_FPS_MILLI_HZ) {
            return 1_000_000_000_000L / fpsMilliHz;
        }
        throw new IllegalArgumentException("Invalid stream frame rate");
    }

    static boolean validFrameRate(int fpsMilliHz) {
        return fpsMilliHz >= MIN_FPS_MILLI_HZ && fpsMilliHz <= MAX_FPS_MILLI_HZ;
    }

    /** Whether the stream runs more than 2% faster than the display's reported refresh. */
    static boolean streamExceedsDisplayRefresh(int fpsMilliHz, long vsyncIntervalNs) {
        if (vsyncIntervalNs <= 0 || vsyncIntervalNs > 1_000_000_000L || !validFrameRate(fpsMilliHz)) {
            return false;
        }
        long frameIv = 1_000_000_000_000L / fpsMilliHz;
        return frameIv * 100L < vsyncIntervalNs * 98L;
    }

    /** Whether the stream and the refresh are close enough for one frame to take one refresh. */
    static boolean refreshSlotsApply(long frameIntervalNs, long refreshIntervalNs) {
        return frameIntervalNs > 0 && refreshIntervalNs > 0
                && Math.abs(frameIntervalNs - refreshIntervalNs) * 100L
                <= refreshIntervalNs * REFRESH_SLOT_RATE_TOLERANCE_PERCENT;
    }

    /**
     * The first vsync on the grid a frame ready at readyNs can make, with leadNs the time before a
     * vsync that a buffer has to be queued by. Returns 0 before the first vsync sample.
     */
    static long firstVsyncNs(long readyNs, long vsyncNs, long intervalNs, long leadNs) {
        if (vsyncNs <= 0 || intervalNs <= 0) {
            return 0;
        }
        long diff = readyNs + Math.max(leadNs, 0L) - vsyncNs;
        long intervals = Math.max(Math.floorDiv(diff, intervalNs) + 1, 1L);
        return vsyncNs + intervals * intervalNs;
    }

    /** {@link #firstVsyncNs}, or nowNs when there is no display phase to align to yet. */
    static long nextVsyncTimeNs(long nowNs, long vsyncNs, long intervalNs, long deadlineNs) {
        if (vsyncNs == 0 || intervalNs <= 0) {
            return nowNs;
        }
        return firstVsyncNs(nowNs, vsyncNs, intervalNs, deadlineNs);
    }

    /**
     * Time from a frame ready at readyNs to the next latch, even if a newer display callback
     * arrived meanwhile: a measurement can refer to a refresh before the latest callback.
     * Returns -1 without a grid.
     */
    static long latchSlackNs(long readyNs, long vsyncNs, long intervalNs, long deadlineNs) {
        if (vsyncNs == 0 || intervalNs <= 0) {
            return -1L;
        }
        long since = readyNs + Math.max(0L, deadlineNs) - vsyncNs;
        return intervalNs - Math.floorMod(since, intervalNs);
    }

    /** Whether a frame released at releaseNs is aimed a whole refresh and the spare time too early. */
    static boolean earlyForTurn(long releaseNs, long turnNs, long intervalNs, long deadlineNs) {
        return intervalNs > 0 && turnNs - intervalNs - deadlineNs - releaseNs >= EARLY_SPARE_NS;
    }

    /**
     * The target of a frame held for several refreshes: the refresh after the previous held frame's
     * for as many refreshes as it stays, snapped to the grid and kept between the earliest refresh
     * the frame can make and a few refreshes after it.
     */
    static long heldTargetNs(long earliestNs, long lastTargetNs, long vsyncNs, long intervalNs,
                             int refreshes, boolean everyFrame) {
        if (refreshes <= 1 || intervalNs <= 0 || lastTargetNs == 0) {
            return earliestNs;
        }
        long offset = lastTargetNs + refreshes * intervalNs - vsyncNs;
        long snapped = vsyncNs + Math.floorDiv(offset + intervalNs / 2, intervalNs) * intervalNs;
        long span = everyFrame ? refreshes : refreshes - 1;
        long latest = earliestNs + span * intervalNs;
        return Math.max(Math.min(snapped, latest), earliestNs);
    }

    /**
     * The multiple of fps that refreshHz is (1 for the same rate, 2 for twice it, up to 4), or 0
     * when it is none of them.
     */
    static int rateMultiple(double refreshHz, double fps) {
        if (Double.isNaN(fps) || Double.isNaN(refreshHz) || fps <= 0.0 || refreshHz <= 0.0) {
            return 0;
        }
        for (int k = 1; k <= MAX_HELD_REFRESHES; k++) {
            if (Math.abs(refreshHz - fps * k) <= RATE_TOLERANCE_HZ * k) {
                return k;
            }
        }
        return 0;
    }

    /**
     * The refreshes each frame is shown for: the multiple the display's refresh is of the stream's
     * rate with fractional V-Sync (60 fps on 120 Hz: 2), else 1. A refresh that is no whole multiple
     * (75 Hz for 60 fps) takes 1 too.
     */
    static int refreshesPerFrame(double refreshHz, double fps, boolean fractional) {
        if (!fractional) {
            return 1;
        }
        int multiple = rateMultiple(refreshHz, fps);
        return multiple > 0 ? multiple : 1;
    }

    /**
     * Whether Smoothest catches up past a frame: the one at the output has waited longer than a
     * frame interval (at least {@link #MIN_SMOOTH_DRAIN_AGE_NS}, at most {@link #MAX_QUEUED_FRAME_NS}).
     * With dropQueued (Lowest latency) every older output is skipped.
     */
    static boolean shouldDrainOutput(boolean dropQueued, long enqueueNs, long nowNs, int fpsMilliHz, int drained) {
        if (drained >= MAX_OUTPUT_DRAIN) {
            return false;
        }
        if (dropQueued) {
            return true;
        }
        long maxAge = Math.min(Math.max(frameIntervalNs(fpsMilliHz), MIN_SMOOTH_DRAIN_AGE_NS), MAX_QUEUED_FRAME_NS);
        return enqueueNs > 0 && nowNs > enqueueNs && nowNs - enqueueNs > maxAge;
    }

    /** Whether a catch-up turn has time left; it never takes less than {@link #MIN_OUTPUT_DRAIN_BUDGET_NS}. */
    static boolean hasOutputDrainTimeRemaining(long elapsedNs, int fpsMilliHz) {
        if (elapsedNs < 0) {
            return false;
        }
        return elapsedNs < Math.max(frameIntervalNs(fpsMilliHz), MIN_OUTPUT_DRAIN_BUDGET_NS);
    }

    /**
     * Fractional V-Sync hold state: stamps the time each frame of a stream that is a whole
     * fraction of the refresh is released for. Used from one thread (the one that releases).
     */
    static final class HoldStamp {
        long heldTargetNs;
        long heldEarlySinceNs;
        long heldAnchorNs;
        int heldAnchorRefreshes = 1;

        void reset() {
            heldTargetNs = 0;
            heldEarlySinceNs = 0;
            heldAnchorRefreshes = 1;
        }

        /**
         * The time to release a frame ready at releaseNs for, or 0 when it is not held (one refresh,
         * or no grid yet).
         */
        long step(long releaseNs, long vsyncNs, long intervalNs, long deadlineNs, int refreshes,
                  boolean everyFrame) {
            if (refreshes <= 1 || vsyncNs == 0 || intervalNs <= 0) {
                reset();
                return 0;
            }
            long earliestNs = nextVsyncTimeNs(releaseNs, vsyncNs, intervalNs, deadlineNs);
            long targetNs = heldTargetNs(earliestNs, heldTargetNs, vsyncNs, intervalNs, refreshes, everyFrame);
            if (earlyForTurn(releaseNs, targetNs, intervalNs, deadlineNs)) {
                if (heldEarlySinceNs == 0) {
                    heldEarlySinceNs = releaseNs;
                } else if (releaseNs - heldEarlySinceNs >= EARLY_FOR_NS) {
                    // Always early for two seconds: the grid is a refresh off, step back onto it
                    targetNs -= intervalNs;
                    heldEarlySinceNs = 0;
                }
            } else {
                heldEarlySinceNs = 0;
            }
            heldTargetNs = targetNs;
            heldAnchorNs = targetNs;
            heldAnchorRefreshes = refreshes;
            return targetNs - intervalNs / 2;
        }
    }
}
