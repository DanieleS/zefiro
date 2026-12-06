package com.limelight.binding.video;

/**
 * One second's worth of streaming statistics, as measured by
 * {@link MediaCodecDecoderRenderer}.
 *
 * They travel unformatted: the stream HUD judges its health dot on them and the companion
 * surface lays them out its own way, and neither could do that from a sentence.
 */
public class PerfStats {

    /** Bandwidth is unavailable on platforms where TrafficStats is unsupported, and on the first sample. */
    public static final float BANDWIDTH_UNAVAILABLE = -1;

    public final int width;
    public final int height;
    public final String decoder;

    public final float totalFps;
    public final float receivedFps;
    public final float renderedFps;

    /** Percentage of frames dropped by the network, 0-100. */
    public final float networkDropsPercent;
    /** Kilobytes per second across both directions, or {@link #BANDWIDTH_UNAVAILABLE}. */
    public final float bandwidthKbps;

    public final int networkLatencyMs;
    public final int networkLatencyVarianceMs;
    public final float decodeTimeMs;

    /** Host processing latencies are only reported by some hosts; false means the three fields are unset. */
    public final boolean hasHostProcessingLatency;
    public final float minHostProcessingLatencyMs;
    public final float maxHostProcessingLatencyMs;
    public final float avgHostProcessingLatencyMs;

    /** Frames the decoder dropped over a full queue in the window: not network loss, never in the figure above. */
    public final int decoderDrops;

    /**
     * Capture-to-display latency, set only when the host stamps frames with their capture time
     * (null otherwise, and no surface shows a row). See {@link #withCaptureLatency}.
     */
    private CaptureLatencyTracker.Stats captureLatency;

    /** Attaches the capture latency before the snapshot is published; returns this. */
    public PerfStats withCaptureLatency(CaptureLatencyTracker.Stats captureLatency) {
        this.captureLatency = captureLatency;
        return this;
    }

    /** True when capture timing is negotiated: the stats then carry a row, possibly without samples yet. */
    public boolean hasCaptureLatency() {
        return captureLatency != null;
    }

    public CaptureLatencyTracker.Stats getCaptureLatency() {
        return captureLatency;
    }

    public PerfStats(int width, int height, String decoder,
                     float totalFps, float receivedFps, float renderedFps,
                     float networkDropsPercent, float bandwidthKbps,
                     int networkLatencyMs, int networkLatencyVarianceMs, float decodeTimeMs,
                     boolean hasHostProcessingLatency,
                     float minHostProcessingLatencyMs,
                     float maxHostProcessingLatencyMs,
                     float avgHostProcessingLatencyMs) {
        this(width, height, decoder, totalFps, receivedFps, renderedFps, networkDropsPercent, 0,
                bandwidthKbps, networkLatencyMs, networkLatencyVarianceMs, decodeTimeMs,
                hasHostProcessingLatency, minHostProcessingLatencyMs, maxHostProcessingLatencyMs,
                avgHostProcessingLatencyMs);
    }

    public PerfStats(int width, int height, String decoder,
                     float totalFps, float receivedFps, float renderedFps,
                     float networkDropsPercent, int decoderDrops, float bandwidthKbps,
                     int networkLatencyMs, int networkLatencyVarianceMs, float decodeTimeMs,
                     boolean hasHostProcessingLatency,
                     float minHostProcessingLatencyMs,
                     float maxHostProcessingLatencyMs,
                     float avgHostProcessingLatencyMs) {
        this.decoderDrops = decoderDrops;
        this.width = width;
        this.height = height;
        this.decoder = decoder;
        this.totalFps = totalFps;
        this.receivedFps = receivedFps;
        this.renderedFps = renderedFps;
        this.networkDropsPercent = networkDropsPercent;
        this.bandwidthKbps = bandwidthKbps;
        this.networkLatencyMs = networkLatencyMs;
        this.networkLatencyVarianceMs = networkLatencyVarianceMs;
        this.decodeTimeMs = decodeTimeMs;
        this.hasHostProcessingLatency = hasHostProcessingLatency;
        this.minHostProcessingLatencyMs = minHostProcessingLatencyMs;
        this.maxHostProcessingLatencyMs = maxHostProcessingLatencyMs;
        this.avgHostProcessingLatencyMs = avgHostProcessingLatencyMs;
    }

    public boolean hasBandwidth() {
        return bandwidthKbps != BANDWIDTH_UNAVAILABLE;
    }
}
