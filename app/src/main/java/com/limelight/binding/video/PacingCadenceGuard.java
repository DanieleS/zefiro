package com.limelight.binding.video;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates the zero-debt flush after a stream or display cadence shift or a decoder reset, and
 * the bounded residency of Smoothest on a refresh that is not a whole multiple of the stream's
 * rate, for the vsync pacing engine. Ported from Nightjar's PacingCadenceGuard without its
 * decoder debt and display queue parts, which Zefiro does not have.
 */
public final class PacingCadenceGuard {
    /** Consecutive frames exceeding the mismatched-refresh residency budget before trimming one frame. */
    public static final int SUSTAINED_RESIDENCY_FRAMES = 8;
    /** Post-trim verification window used to confirm a trim actually lowered residency. */
    public static final int TRIM_VERIFY_FRAMES = 4;
    /** Minimum residency drop (fraction of frame interval) expected after an effective trim. */
    static final long MIN_TRIM_IMPROVEMENT_DIVISOR = 4;
    /** Maximum residency multiplier allowed on a matched refresh in Smoothest before warning/trim. */
    static final long MATCHED_RESIDENCY_NUMERATOR = 2;
    /** Relative cadence change threshold (1.5%) that marks a stream or display cadence shift. */
    static final double CADENCE_SHIFT_TOLERANCE = 0.015;
    /** Relative error threshold (1.5%) for considering display refresh an integer multiple/divisor of stream FPS. */
    static final double INTEGER_MULTIPLE_TOLERANCE = 0.015;

    public enum Action {
        /** Residency is within budget; present normally. */
        HOLD,
        /** Drop one stale decoded frame to bleed sustained queue debt on a mismatched refresh. */
        TRIM_ONE_FRAME,
        /** A reconnect or cadence shift occurred; clear debt/residency accumulators before presenting. */
        FLUSH_STALE_CADENCE
    }

    private final AtomicBoolean pendingFlush = new AtomicBoolean(false);
    private int lastStreamMilliHz;
    private long lastDisplayRefreshNs;
    private int consecutiveOverBudget;
    private int totalTrims;
    private long peakResidencyNs;
    private long baselineResidencyNs;
    private long preTrimResidencyNs;
    private long postTrimMinResidencyNs;
    private int framesSinceLastTrim;
    private boolean lastMismatchedRefresh;

    /**
     * Marks that the stream reconnected or resumed and any pre-reconnect decoder/display queue
     * debt or presentation timestamps must be flushed before presenting new frames.
     */
    public synchronized void onReconnect() {
        pendingFlush.set(true);
        resetResidencyTrackingLocked();
    }

    /**
     * Records a new stream setup or dynamic stream/display rate change. Triggers a pending
     * zero-debt flush when the stream or panel cadence shifted meaningfully.
     */
    public synchronized boolean onStreamOrDisplayCadence(int streamFrameRateMilliHz, long displayRefreshNs) {
        boolean shifted = isSignificantCadenceShift(lastStreamMilliHz, streamFrameRateMilliHz)
                || isSignificantIntervalShift(lastDisplayRefreshNs, displayRefreshNs);
        if (shifted) {
            pendingFlush.set(true);
            resetResidencyTrackingLocked();
        }
        if (streamFrameRateMilliHz > 0) {
            lastStreamMilliHz = streamFrameRateMilliHz;
        }
        if (displayRefreshNs > 0) {
            lastDisplayRefreshNs = displayRefreshNs;
        }
        lastMismatchedRefresh = isMismatchedRefresh(lastStreamMilliHz, lastDisplayRefreshNs);
        return shifted;
    }

    /** Consumes the one-shot pending zero-debt flush flag. */
    public boolean consumePendingFlush() {
        return pendingFlush.getAndSet(false);
    }

    /** Resets transient residency state after a MediaCodec flush, restart, or reset. */
    public synchronized void onFlushOrReset() {
        pendingFlush.set(false);
        resetResidencyTrackingLocked();
    }

    private void resetResidencyTrackingLocked() {
        consecutiveOverBudget = 0;
        peakResidencyNs = 0;
        baselineResidencyNs = 0;
        preTrimResidencyNs = 0;
        postTrimMinResidencyNs = 0;
        framesSinceLastTrim = 0;
    }

    /**
     * Whether the display refresh period is NOT a clean integer multiple or divisor of the stream
     * frame rate (e.g. 60 fps on 90/144 Hz, or dynamic MIUI/LTPO refresh shifts).
     */
    public static boolean isMismatchedRefresh(int streamFrameRateMilliHz, long displayRefreshNs) {
        if (streamFrameRateMilliHz <= 0 || displayRefreshNs <= 0) {
            return false;
        }
        double streamHz = streamFrameRateMilliHz / 1000.0;
        double displayHz = 1_000_000_000.0 / displayRefreshNs;
        if (streamHz <= 0.0 || displayHz <= 0.0) {
            return false;
        }
        double ratio = displayHz >= streamHz ? (displayHz / streamHz) : (streamHz / displayHz);
        double nearest = Math.max(1.0, Math.rint(ratio));
        double relError = Math.abs(ratio - nearest) / nearest;
        return relError > INTEGER_MULTIPLE_TOLERANCE;
    }

    /**
     * Computes the maximum allowed decoder residency before sustained queue debt should be trimmed.
     * Mismatched refresh rates tighten the cap to 1.5 frame intervals so Smoothest never accumulates
     * multi-frame latency drift while still absorbing one cadence beat.
     */
    public static long residencyBudgetNs(long frameIntervalNs, long displayRefreshNs, boolean mismatchedRefresh) {
        if (frameIntervalNs <= 0) {
            return 0;
        }
        if (!mismatchedRefresh) {
            return frameIntervalNs * MATCHED_RESIDENCY_NUMERATOR;
        }
        long oneAndHalf = frameIntervalNs + (frameIntervalNs / 2);
        long withHalfRefresh = displayRefreshNs > 0 ? frameIntervalNs + (displayRefreshNs / 2) : oneAndHalf;
        return Math.min(oneAndHalf, Math.max(frameIntervalNs, withHalfRefresh));
    }

    /**
     * Evaluates one decoded frame's excess residency above observed minimum baseline in Smoothest
     * pacing on mismatched refresh rates. Requires {@code framesBehind >= 1} and
     * {@link #SUSTAINED_RESIDENCY_FRAMES} consecutive over-budget frames before requesting a
     * single-frame trim, and re-anchors the baseline if trimming does not shorten residency.
     */
    public synchronized Action evaluateResidency(long inputToOutputNs, long frameIntervalNs,
                                                 long displayRefreshNs, int framesBehind,
                                                 boolean smoothestMode) {
        if (pendingFlush.getAndSet(false)) {
            resetResidencyTrackingLocked();
            return Action.FLUSH_STALE_CADENCE;
        }
        if (!smoothestMode || inputToOutputNs <= 0 || frameIntervalNs <= 0) {
            consecutiveOverBudget = 0;
            return Action.HOLD;
        }
        if (inputToOutputNs > peakResidencyNs) {
            peakResidencyNs = inputToOutputNs;
        }
        if (baselineResidencyNs == 0 || inputToOutputNs < baselineResidencyNs) {
            baselineResidencyNs = inputToOutputNs;
        }
        if (preTrimResidencyNs > 0) {
            postTrimMinResidencyNs = postTrimMinResidencyNs == 0
                    ? inputToOutputNs
                    : Math.min(postTrimMinResidencyNs, inputToOutputNs);
            framesSinceLastTrim++;
            if (framesSinceLastTrim >= TRIM_VERIFY_FRAMES) {
                long minDrop = Math.max(1L, frameIntervalNs / MIN_TRIM_IMPROVEMENT_DIVISOR);
                if (preTrimResidencyNs - postTrimMinResidencyNs < minDrop) {
                    // Trimming did not shorten residency (e.g. steady decode pipeline floor rose):
                    // re-anchor baseline to avoid permanent ineffective frame drops.
                    baselineResidencyNs = Math.max(baselineResidencyNs, postTrimMinResidencyNs);
                    consecutiveOverBudget = 0;
                }
                preTrimResidencyNs = 0;
                postTrimMinResidencyNs = 0;
                framesSinceLastTrim = 0;
            }
        }
        boolean mismatched = lastStreamMilliHz > 0
                ? isMismatchedRefresh(lastStreamMilliHz, displayRefreshNs)
                : isMismatchedRefresh((int) Math.round(1_000_000_000_000.0 / frameIntervalNs), displayRefreshNs);
        lastMismatchedRefresh = mismatched;
        // Never trim when no queued frame sits behind this output.
        if (!mismatched || framesBehind < 1) {
            consecutiveOverBudget = 0;
            return Action.HOLD;
        }
        long budgetNs = residencyBudgetNs(frameIntervalNs, displayRefreshNs, true);
        long excessNs = inputToOutputNs - baselineResidencyNs;
        if (excessNs > budgetNs) {
            consecutiveOverBudget++;
            if (consecutiveOverBudget >= SUSTAINED_RESIDENCY_FRAMES) {
                consecutiveOverBudget = 0;
                totalTrims++;
                preTrimResidencyNs = inputToOutputNs;
                postTrimMinResidencyNs = 0;
                framesSinceLastTrim = 0;
                return Action.TRIM_ONE_FRAME;
            }
        } else {
            consecutiveOverBudget = 0;
        }
        return Action.HOLD;
    }

    public synchronized int totalTrims() {
        return totalTrims;
    }

    public synchronized long peakResidencyNs() {
        return peakResidencyNs;
    }

    public synchronized boolean isLastMismatchedRefresh() {
        return lastMismatchedRefresh;
    }

    private static boolean isSignificantCadenceShift(int oldMilliHz, int newMilliHz) {
        if (oldMilliHz <= 0 || newMilliHz <= 0) {
            return false;
        }
        return Math.abs(newMilliHz - oldMilliHz) > oldMilliHz * CADENCE_SHIFT_TOLERANCE;
    }

    private static boolean isSignificantIntervalShift(long oldNs, long newNs) {
        if (oldNs <= 0 || newNs <= 0) {
            return false;
        }
        return Math.abs(newNs - oldNs) > oldNs * CADENCE_SHIFT_TOLERANCE;
    }
}
