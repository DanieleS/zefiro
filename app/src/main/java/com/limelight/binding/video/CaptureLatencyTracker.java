package com.limelight.binding.video;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.TreeMap;

/**
 * Capture-to-display latency of the frames the host stamped with their capture time.
 *
 * The capture time of each frame arrives already on the System.nanoTime() clock and is kept by the
 * frame's MediaCodec presentation time until the frame is shown. The caller closes it with the
 * display event if it has one, or with the output-buffer release time, which is only an estimate:
 * one tracker is only ever fed by one of the two. The figure is a statistic and paces nothing.
 */
public class CaptureLatencyTracker {
    /** Samples older than this stop counting. */
    static final long WINDOW_NS = 5_000_000_000L;
    // Frames that never reach the display leave their entry behind until a later frame prunes it;
    // this only bounds a decoder that stops presenting altogether.
    private static final int MAX_PENDING = 256;
    private static final int MAX_SAMPLES = 1024;

    /** The figure for one stats window. */
    public static final class Stats {
        /** False until a frame has been measured: the row then reads "unavailable". */
        public final boolean hasSamples;
        public final long medianUs;
        public final long p95Us;
        public final long uncertaintyUs;
        /** True when the frames were closed by a display event, false for the submission estimate. */
        public final boolean displayed;

        public Stats(boolean hasSamples, long medianUs, long p95Us, long uncertaintyUs, boolean displayed) {
            this.hasSamples = hasSamples;
            this.medianUs = medianUs;
            this.p95Us = p95Us;
            this.uncertaintyUs = uncertaintyUs;
            this.displayed = displayed;
        }

        public float medianMs() {
            return medianUs / 1000f;
        }

        public float p95Ms() {
            return p95Us / 1000f;
        }

        public float uncertaintyMs() {
            return uncertaintyUs / 1000f;
        }
    }

    private final TreeMap<Long, Long> captureNsByPtsUs = new TreeMap<>();
    private final ArrayDeque<long[]> samples = new ArrayDeque<>(); // {closedAtNs, latencyUs}
    private final boolean displayEvents;

    public CaptureLatencyTracker(boolean displayEvents) {
        this.displayEvents = displayEvents;
    }

    /** Remembers the capture time of a frame submitted to the decoder. */
    public synchronized void noteCapture(long presentationTimeUs, long captureStartNs) {
        if (captureStartNs <= 0) {
            return;
        }
        if (captureNsByPtsUs.size() >= MAX_PENDING) {
            captureNsByPtsUs.pollFirstEntry();
        }
        captureNsByPtsUs.put(presentationTimeUs, captureStartNs);
    }

    /**
     * Closes a frame at displayNs. Frames come out in presentation order, so any older entry was
     * dropped without being shown and is pruned.
     */
    public synchronized void noteDisplayed(long presentationTimeUs, long displayNs) {
        Long captureNs = captureNsByPtsUs.get(presentationTimeUs);
        captureNsByPtsUs.headMap(presentationTimeUs, true).clear();
        if (captureNs == null || displayNs < captureNs) {
            return;
        }
        samples.addLast(new long[] {displayNs, (displayNs - captureNs) / 1000L});
        if (samples.size() > MAX_SAMPLES) {
            samples.removeFirst();
        }
    }

    /** The window ending at nowNs; clockUncertaintyUs is the current clock offset's, or -1. */
    public synchronized Stats snapshot(long nowNs, long clockUncertaintyUs) {
        while (!samples.isEmpty() && nowNs - samples.peekFirst()[0] >= WINDOW_NS) {
            samples.removeFirst();
        }
        if (samples.isEmpty()) {
            return new Stats(false, 0, 0, Math.max(0, clockUncertaintyUs), displayEvents);
        }
        long[] sorted = new long[samples.size()];
        int i = 0;
        for (long[] sample : samples) {
            sorted[i++] = sample[1];
        }
        Arrays.sort(sorted);
        int n = sorted.length;
        return new Stats(true, sorted[(n - 1) / 2], sorted[(int) Math.ceil(n * 0.95) - 1],
                Math.max(0, clockUncertaintyUs), displayEvents);
    }

    public boolean usesDisplayEvents() {
        return displayEvents;
    }
}
