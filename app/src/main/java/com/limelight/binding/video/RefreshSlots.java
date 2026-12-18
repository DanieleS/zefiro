package com.limelight.binding.video;

/**
 * Gives each decoded frame of a stream at the panel's own rate the next display refresh nobody has
 * claimed, so two outputs that land close together take two refreshes instead of one replacing
 * the other. A frame that finds the next refresh taken after all shares the one already claimed.
 *
 * Ported from nightjar_policy::video_pacing::RefreshSlots. Not thread safe: {@link VsyncPacer}
 * calls it under its lock.
 */
final class RefreshSlots {
    /**
     * Longest continuous one-refresh hold before the latched offset is shed back onto the earliest
     * refresh. A short burst keeps consecutive refreshes, but a hold that never ends (a slow clock
     * drift crossing a latch edge) would add a refresh of latency for the rest of the stream.
     */
    static final long SUSTAINED_HOLD_NS = 300_000_000L;

    /** The refresh a frame was given and the time to release it for. */
    static final class Slot {
        long vsyncNs;
        long targetNs;
        boolean shared;
        long holdNs;

        void clear() {
            vsyncNs = 0;
            targetNs = 0;
            shared = false;
            holdNs = 0;
        }
    }

    private long lastVsyncNs;
    private long intervalNs;
    private boolean held;
    private long heldSinceNs;
    private long planned;
    private long shared;

    /** Forgets the grid on a new mode or stream; the counters stay. */
    void reset() {
        lastVsyncNs = 0;
        intervalNs = 0;
        held = false;
        heldSinceNs = 0;
    }

    private long nextClaimedVsync(long vsyncNs, long iv) {
        long off = lastVsyncNs + iv - vsyncNs + iv / 2;
        return vsyncNs + Math.floorDiv(off, iv) * iv;
    }

    /** Whether the earliest refresh a frame ready at releaseNs can make is already claimed. */
    boolean earliestClaimed(long releaseNs, long vsyncNs, long iv, long leadNs) {
        if (vsyncNs <= 0 || iv <= 0 || lastVsyncNs == 0 || iv != intervalNs) {
            return false;
        }
        long earliest = FramePacingPolicy.firstVsyncNs(releaseNs, vsyncNs, iv, leadNs);
        return nextClaimedVsync(vsyncNs, iv) - iv >= earliest;
    }

    /** Plans a frame ready at releaseNs into out; out.vsyncNs is 0 when there is no grid. */
    void plan(long releaseNs, long vsyncNs, long iv, long leadNs, Slot out) {
        if (vsyncNs <= 0 || iv <= 0) {
            reset();
            out.clear();
            return;
        }
        if (iv != intervalNs) {
            lastVsyncNs = 0;
            intervalNs = iv;
            held = false;
        }
        long earliest = FramePacingPolicy.firstVsyncNs(releaseNs, vsyncNs, iv, leadNs);
        long claimed;
        long vsync;
        if (lastVsyncNs == 0) {
            claimed = 0;
            vsync = earliest;
        } else {
            long next = nextClaimedVsync(vsyncNs, iv);
            claimed = next - iv;
            vsync = Math.max(earliest, next);
        }
        if (lastVsyncNs != 0 && vsync - earliest >= 2 * iv) {
            // Two refreshes behind: share the one already claimed rather than run further ahead
            long holdNs = Math.max(claimed - earliest, 0L);
            if (holdNs > 0) {
                if (!held) {
                    held = true;
                    heldSinceNs = earliest;
                }
            } else {
                held = false;
            }
            lastVsyncNs = claimed;
            shared++;
            set(out, claimed, claimed - iv / 2, true, holdNs);
            return;
        }
        long holdNs = Math.max(vsync - earliest, 0L);
        if (holdNs > 0) {
            if (!held) {
                held = true;
                heldSinceNs = earliest;
            } else if (earliest < heldSinceNs) {
                heldSinceNs = earliest;
            } else if (earliest - heldSinceNs >= SUSTAINED_HOLD_NS) {
                lastVsyncNs = earliest;
                held = false;
                shared++;
                set(out, earliest, earliest - iv / 2, true, 0);
                return;
            }
        } else {
            held = false;
        }
        lastVsyncNs = vsync;
        planned++;
        set(out, vsync, vsync - iv / 2, false, holdNs);
    }

    long planned() {
        return planned;
    }

    long shared() {
        return shared;
    }

    private static void set(Slot out, long vsyncNs, long targetNs, boolean shared, long holdNs) {
        out.vsyncNs = vsyncNs;
        out.targetNs = targetNs;
        out.shared = shared;
        out.holdNs = holdNs;
    }
}
