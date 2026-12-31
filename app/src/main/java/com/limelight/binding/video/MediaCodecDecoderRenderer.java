package com.limelight.binding.video;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import org.jcodec.codecs.h264.H264Utils;
import org.jcodec.codecs.h264.io.model.SeqParameterSet;
import org.jcodec.codecs.h264.io.model.VUIParameters;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.benchmark.BenchmarkTypes;
import com.limelight.benchmark.PresentHistogram;
import com.limelight.bitrate.AdaptiveBitrateController;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.utils.Stereo3DRenderer;
import com.limelight.utils.TrafficStatsHelper;

import android.annotation.SuppressLint;
import android.util.LongSparseArray;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.os.Bundle;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaCodec.BufferInfo;
import android.media.MediaCodec.CodecException;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Range;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;

public class MediaCodecDecoderRenderer extends VideoDecoderRenderer implements Choreographer.FrameCallback {
    // Latency profile: favor minimal end-to-end delay over absolute smoothness, within the
    // frame pacing mode the user picked.
    private boolean preferLowerDelays = false;


    // Force tight thresholds regardless of device refresh (use vsyncPeriodNs always)
    private volatile boolean forceTightThresholds = false;
    /** Toggle tight frame pacing thresholds globally. */
    public void setForceTightThresholds(boolean v) { this.forceTightThresholds = v; }
    // Toggle at runtime if needed
    // Decode latency tracking: map PTS(us) -> enqueue time (ns).
    // Written by the thread feeding the decoder (the native depacketizer with direct submit),
    // read and pruned by the renderer thread. LongSparseArray is not thread-safe, so every
    // access holds its monitor.
    private final LongSparseArray<Long> enqueueNsByPtsUs = new LongSparseArray<>();

    // Capture-to-display latency of frames the host stamped with their capture time, by PTS.
    // Only ever fed while the connection negotiated capture timing.
    private volatile CaptureLatencyTracker captureLatency = new CaptureLatencyTracker(false);
    private long pendingCaptureStartNs; // submitting thread only; 0 when the frame has none

    // Host-clock (VRR) pacing, null when off: RTP time of each queued frame, by its MediaCodec
    // PTS. Same locking rule as enqueueNsByPtsUs.
    private volatile VrrPacing vrrPacing;
    private final LongSparseArray<Long> rtpNsByPtsUs = new LongSparseArray<>();
    private long pendingRtpNs = -1; // submitting thread only

    // Timeout (µs) for the blocking output dequeue; at least 250 µs when preferLowerDelays=true.
    private volatile int preferLowerDelaysTimeoutUs = 2000;
    public void setPreferLowerDelaysTimeoutUs(int us) { this.preferLowerDelaysTimeoutUs = Math.max(0, us); }


    // Vsync-targeted presentation (opt-in): aim each release at a specific display vsync. The
    // cadence comes from the Choreographer callbacks of the BALANCED pacing mode; in the other
    // modes no period is ever observed and the original target is used unchanged.
    private final VsyncTargeter vsyncTargeter = new VsyncTargeter();
    private static final int PTS_BY_BUFFER_INDEX_SLOTS = 64;
    private final long[] ptsUsByBufferIndex = new long[PTS_BY_BUFFER_INDEX_SLOTS];

    // Frame Warp: this stream's renderer (the GLES presenter, or PyroWave's) draws the shift. False with the
    // setting off or declined, and then none of the Frame Warp code below runs.
    private volatile boolean frameWarp;
    private boolean frameWarpNoticeShown;
    // The host frame number each queued input carried, by presentation time, for the GLES presenter
    private final FrameWarpFrames frameWarpFrames = new FrameWarpFrames();

    private long frameWarpFrameNumber(int index) {
        return index >= 0 && index < PTS_BY_BUFFER_INDEX_SLOTS ?
                frameWarpFrames.frameFor(ptsUsByBufferIndex[index]) : FrameWarpFrames.UNKNOWN;
    }

    private void notePtsForBuffer(int bufferIndex, long presentationTimeUs) {
        if (bufferIndex >= 0 && bufferIndex < PTS_BY_BUFFER_INDEX_SLOTS) {
            ptsUsByBufferIndex[bufferIndex] = presentationTimeUs;
        }
        recordResolutionOutput(bufferIndex, presentationTimeUs);
    }

    // --- Live resolution change (see ResolutionSwitchController) ---
    //
    // The decoder is restarted at the new size, in place on the same surface, through the codec
    // recovery that all its threads take part in. The change counts as done only when a frame of
    // exactly the new size, out of that restarted decoder, has been handed to the display.

    /** Told once, from a decoder thread, when the frame that proves a resolution change was shown. */
    public interface ResolutionListener {
        void onResolutionPresented(int width, int height);
    }

    private static final class PendingResolutionFrame {
        final ResolutionFrameTracker tracker;
        final ResolutionListener listener;

        PendingResolutionFrame(ResolutionFrameTracker tracker, ResolutionListener listener) {
            this.tracker = tracker;
            this.listener = listener;
        }
    }

    private volatile PendingResolutionFrame pendingResolutionFrame;
    // The size the codec is to be restarted at by the next recovery, or null
    private volatile int[] pendingResize;
    // One per configuration of the codec: a frame of an earlier one can never confirm a change
    private volatile Object decoderGeneration = new Object();
    // The PTS of the output buffer at each index, from its dequeue to its release
    private final long[] resolutionPtsByIndex = new long[256];

    /**
     * Whether the decoder can take a new size in place. Not PyroWave, which presents natively, nor
     * packed full-chroma, whose shader is tied to the size, nor a stream that turned the picture
     * to portrait.
     */
    public boolean supportsLiveResolutionChange() {
        return !pyroWave && packing == null && !invertResolution && videoDecoder != null && !stopping;
    }

    /** Calls the listener once a frame of this size has been shown. Replaces any earlier wait. */
    public void awaitResolutionFrame(int width, int height, ResolutionListener listener) {
        pendingResolutionFrame = new PendingResolutionFrame(new ResolutionFrameTracker(width, height), listener);
    }

    public void cancelResolutionFrameWait() {
        pendingResolutionFrame = null;
    }

    /**
     * Restarts the decoder at this size, the host having reported it as the size of the frames
     * from now on. It happens on the decoder threads, at their next buffer; the frames of the old
     * size still arriving are dropped, and the first one of the new size is an IDR.
     */
    public void changeResolution(int width, int height) {
        if (!supportsLiveResolutionChange()) {
            return;
        }
        LimeLog.info("Decoder: restarting for a resolution change to " + width + "x" + height);
        synchronized (codecRecoveryMonitor) {
            if (stopping) {
                return;
            }
            pendingResize = new int[] { width, height };
            // An expected "recovery", as for an HDR change
            codecRecoveryAttempts = 0;
            if (!codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
                codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART);
            }
        }
    }

    // With every decoder thread quiesced: the codec is about to be restarted, so it takes the
    // new size. Also what a later reset or a rebuilt decoder then starts from.
    private void applyPendingResize() {
        int[] size = pendingResize;
        if (size == null) {
            return;
        }
        pendingResize = null;
        initialWidth = size[0];
        initialHeight = size[1];
        decoderGeneration = new Object();
        outputFormat = null;
        MediaFormat format = configuredFormat;
        if (format != null) {
            format.setInteger(MediaFormat.KEY_WIDTH, initialWidth);
            format.setInteger(MediaFormat.KEY_HEIGHT, initialHeight);
            if (adaptivePlayback) {
                format.setInteger(MediaFormat.KEY_MAX_WIDTH, initialWidth);
                format.setInteger(MediaFormat.KEY_MAX_HEIGHT, initialHeight);
            }
        }
        if (upscaler != null) {
            // Built for the old size: the picture goes direct from here on
            upscalingPolicy.fail(UpscalingPolicy.Reason.SIZE_CHANGED);
        }
    }

    private static int[] decodedSize(MediaFormat format) {
        try {
            int width = format.containsKey("crop-right") && format.containsKey("crop-left")
                    ? format.getInteger("crop-right") - format.getInteger("crop-left") + 1
                    : format.getInteger(MediaFormat.KEY_WIDTH);
            int height = format.containsKey("crop-bottom") && format.containsKey("crop-top")
                    ? format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
                    : format.getInteger(MediaFormat.KEY_HEIGHT);
            return new int[] { width, height };
        } catch (RuntimeException e) {
            return null;
        }
    }

    // A frame came out of the decoder: at what size
    private void recordResolutionOutput(int bufferIndex, long presentationTimeUs) {
        PendingResolutionFrame pending = pendingResolutionFrame;
        MediaCodec codec = videoDecoder;
        if (pending == null || codec == null || bufferIndex < 0) {
            return;
        }
        resolutionPtsByIndex[bufferIndex & 0xFF] = presentationTimeUs;
        try {
            int[] size = decodedSize(codec.getOutputFormat(bufferIndex));
            if (size != null) {
                pending.tracker.decoded(decoderGeneration, presentationTimeUs, size[0], size[1]);
            }
        } catch (RuntimeException e) {
            // A codec that cannot say what it decoded never confirms: the change times out
        }
    }

    // A frame went to the display
    private void resolutionFramePresented(int bufferIndex) {
        PendingResolutionFrame pending = pendingResolutionFrame;
        if (pending == null || bufferIndex < 0) {
            return;
        }
        if (pending.tracker.presented(decoderGeneration, resolutionPtsByIndex[bufferIndex & 0xFF])) {
            if (pendingResolutionFrame == pending) {
                pendingResolutionFrame = null;
            }
            pending.listener.onResolutionPresented(pending.tracker.width, pending.tracker.height);
        }
    }

    // Helper: release with low-latency policy (immediate only when very near to now)
    private void releaseWithPolicy(int bufferIndex, long frameTimeNanos) {
        if (upscaler != null) {
            // The GPU path presents at the target time itself; "now" means as soon as possible
            releaseOutputFrame(bufferIndex, frameTimeNanos);
            return;
        }
        try {
            long now = System.nanoTime();
            boolean immediate = preferLowerDelays && (frameTimeNanos <= now + 300_000L);
            if (immediate) {
                videoDecoder.releaseOutputBuffer(bufferIndex, true);
                benchmarkPresented(bufferIndex, now);
            } else if (prefs != null && prefs.vsyncTargetPresent) {
                long target = vsyncTargeter.targetFor(frameTimeNanos, now);
                // Recorded before the release: the render callback can fire before it returns
                if (bufferIndex >= 0 && bufferIndex < PTS_BY_BUFFER_INDEX_SLOTS) {
                    vsyncTargeter.noteTarget(ptsUsByBufferIndex[bufferIndex], target);
                }
                videoDecoder.releaseOutputBuffer(bufferIndex, target);
                benchmarkPresented(bufferIndex, target);
            } else {
                videoDecoder.releaseOutputBuffer(bufferIndex, frameTimeNanos);
                benchmarkPresented(bufferIndex, frameTimeNanos);
            }
        } catch (Throwable t) {
            try {
                // Fallback to immediate if timestamped release fails for any reason
                videoDecoder.releaseOutputBuffer(bufferIndex, true);
            } catch (Throwable ignored) {}
        }
    }
    private int getOutputDequeueTimeoutUs(){ return preferLowerDelays ? Math.max(250, preferLowerDelaysTimeoutUs) : preferLowerDelaysTimeoutUs; }

    // Update stats using real decode time: enqueue->dequeue, instead of uptime - PTS
    private void updateDecodeLatencyStats(long presentationTimeUs) {
        CaptureLatencyTracker capture = captureLatency;
        if (!capture.usesDisplayEvents()) {
            // No display event on this path: the buffer's release is the nearest thing
            capture.noteDisplayed(presentationTimeUs, System.nanoTime());
        }
        Long enqNs;
        synchronized (enqueueNsByPtsUs) {
            enqNs = enqueueNsByPtsUs.get(presentationTimeUs);
            // Frames come out in PTS order, so anything older than this one was dropped without
            // being looked up and never will be. Without pruning them the map grew all session.
            while (enqueueNsByPtsUs.size() > 0 && enqueueNsByPtsUs.keyAt(0) <= presentationTimeUs) {
                enqueueNsByPtsUs.removeAt(0);
            }
        }
        if (enqNs != null) {
            long decNs = System.nanoTime() - enqNs;
            if (decNs >= 0 && decNs < 1_000_000_000L) {
                synchronized (benchLock) {
                    benchDecodeSumUs += decNs / 1000;
                    benchDecodedFrames++;
                }
            }
            long decMs = (System.nanoTime() - enqNs) / 1_000_000L;
            if (decMs >= 0 && decMs < 1000) {
                activeWindowVideoStats.decoderTimeMs += decMs;
                if (!USE_FRAME_RENDER_TIME) {
                    activeWindowVideoStats.totalTimeMs += decMs;
                }
            }
        }
    }

    public void setPreferLowerDelays(boolean v) { this.preferLowerDelays = v; }

    // Benchmark (com.limelight.benchmark): whole-session sums, published once per stats window as
    // an immutable snapshot that Game reads from the UI thread. VideoStats counts in whole
    // milliseconds, which is too coarse for a decode or a queue time, so these keep microseconds.
    private final Object benchLock = new Object();
    private final long[] benchDequeueNs = new long[256]; // by output buffer index
    private long benchDecodeSumUs;
    private long benchDecodedFrames;
    private long benchQueueSumUs;
    private long benchReceiveSumUs;
    private double benchRttSumMs;
    private double benchRttVarianceSumMs;
    private long benchRttSamples;
    private long benchLastPresentNs;
    private final PresentHistogram benchPresents = new PresentHistogram();
    private volatile BenchmarkTypes.RawStats benchPublished;

    /** Benchmark: an output buffer just came out of the decoder. */
    private void benchmarkDequeued(int bufferIndex) {
        synchronized (benchLock) {
            benchDequeueNs[bufferIndex & 0xFF] = System.nanoTime();
        }
    }

    /**
     * Benchmark: a frame handed to SurfaceFlinger to appear at targetNs. The time from its dequeue
     * to that target is what pacing adds on this device (a vsync wait, the learned delay for VRR
     * pacing), and the time between two targets is the interval the viewer sees. A target already
     * behind us means "as soon as possible", so the present is now. Every path that presents a
     * frame must call this.
     */
    private void benchmarkPresented(int bufferIndex, long targetNs) {
        long presentNs = Math.max(targetNs, System.nanoTime());
        synchronized (benchLock) {
            long dequeuedNs = benchDequeueNs[bufferIndex & 0xFF];
            if (dequeuedNs > 0 && presentNs >= dequeuedNs && presentNs - dequeuedNs < 1_000_000_000L) {
                benchQueueSumUs += (presentNs - dequeuedNs) / 1000;
            }
            long deltaNs = presentNs - benchLastPresentNs;
            // Ignore pathological intervals (stream pauses, codec recovery)
            if (benchLastPresentNs > 0 && deltaNs > 0 && deltaNs < 1_000_000_000L) {
                benchPresents.record(deltaNs / 1_000_000.0);
            }
            benchLastPresentNs = presentNs;
        }
        resolutionFramePresented(bufferIndex);
    }

    private void publishBenchmarkStats() {
        long rttInfo = MoonBridge.getEstimatedRttInfo();
        BenchmarkTypes.RawStats stats = new BenchmarkTypes.RawStats();
        synchronized (benchLock) {
            if (rttInfo != -1) {
                benchRttSumMs += rttInfo >> 32;
                benchRttVarianceSumMs += rttInfo & 0xFFFFFFFFL;
                benchRttSamples++;
            }
            stats.decodeSumUs = benchDecodeSumUs;
            stats.framesDecoded = benchDecodedFrames;
            stats.queueSumUs = benchQueueSumUs;
            stats.receiveSumUs = benchReceiveSumUs;
            stats.rttSumMs = benchRttSumMs;
            stats.rttVarianceSumMs = benchRttVarianceSumMs;
            stats.rttSamples = benchRttSamples;
            stats.presents = new PresentHistogram(benchPresents);
        }
        // A clock: runs subtract two of them
        stats.elapsedUs = System.nanoTime() / 1000.0;
        stats.framesTotal = globalVideoStats.totalFrames;
        stats.framesNetworkLost = globalVideoStats.framesLost;
        stats.framesReceived = globalVideoStats.totalFramesReceived;
        stats.framesRendered = globalVideoStats.totalFramesRendered;
        stats.hostLatencySum = globalVideoStats.totalHostProcessingLatency;
        stats.hostLatencyFrames = globalVideoStats.framesWithHostProcessingLatency;
        benchPublished = stats;
    }

    /**
     * Benchmark: everything measured since the stream started, as of the last stats window (about
     * once a second); null before the first one. Any thread.
     */
    public BenchmarkTypes.RawStats snapshotBenchmarkStats() {
        return benchPublished;
    }


    private static final boolean USE_FRAME_RENDER_TIME = false;
    private static final boolean FRAME_RENDER_TIME_ONLY = USE_FRAME_RENDER_TIME && false;

    // Used on versions < 5.0
    private ByteBuffer[] legacyInputBuffers;

    private MediaCodecInfo avcDecoder;
    private MediaCodecInfo hevcDecoder;
    private MediaCodecInfo av1Decoder;

    private final ArrayList<byte[]> vpsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> spsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> ppsBuffers = new ArrayList<>();
    private boolean submittedCsd;
    private volatile byte[] currentHdrMetadata;
    // The host's last HDR-mode message; only read for packed full-chroma streams
    private Boolean currentHdrMode;
    // The stream was asked for as 10-bit SDR: SDR colour keys, and no HDR assumed before the PC reports
    private volatile boolean sdr10;
    // Direct output of HDR10+ dynamic metadata (API 29+, plain surface only): the display takes
    // HDR10+, so each frame's T.35 metadata goes to the decoder as PARAMETER_KEY_HDR10_PLUS_INFO.
    // A decoder that refuses it keeps the in-band metadata, as without this path.
    private boolean directHdr10Plus, directHdr10PlusRefused;
    private byte[] directHdr10PlusNoted;
    // Packed full chroma (see Packed444): the logical size and the modes the probe verified,
    // both set by preparePacked444Modes() before the connection, and the active geometry once
    // the host took it
    private int packedWidth, packedHeight, packedModes;
    private Packed444 packing;
    private boolean packingFailed;

    private int nextInputBufferIndex = -1;
    private ByteBuffer nextInputBuffer;

    private Context context;
    private Activity activity;
    private PerformanceBoostManager perfBoostManager;
    private MediaCodec videoDecoder;
    private Thread rendererThread;
    private boolean needsSpsBitstreamFixup, isExynos4;
    private boolean adaptivePlayback, directSubmit, fusedIdrFrame;
    private boolean constrainedHighProfile;
    private boolean refFrameInvalidationAvc, refFrameInvalidationHevc, refFrameInvalidationAv1;
    private byte optimalSlicesPerFrame;
    private boolean refFrameInvalidationActive;
    private int initialWidth, initialHeight;
    private boolean invertResolution;
    private int videoFormat;
    private Surface renderTarget;
    private int renderWidth, renderHeight;
    // Client-side upscaling (see GlesUpscaler): the decoder renders into the upscaler's input
    // surface and the GPU scales each frame into renderTarget. Null while frames go direct.
    private volatile GlesUpscaler upscaler;
    private volatile UpscalingPolicy upscalingPolicy;
    // A PyroWave session decodes and presents natively (jni/pyrowave-renderer): MediaCodec and
    // the Java render threads are not used, and decode units never reach submitDecodeUnit().
    private boolean pyroWave;
    // Feeds the perf overlay for a PyroWave session, which submitDecodeUnit() never sees
    private Thread pyroWaveStatsThread;
    private volatile boolean stopping;
    // While Game reconnects, cleanup() parks the codec here instead of releasing it, and setup()
    // takes it back (see DecoderParking). Null outside a reconnect.
    private volatile DecoderParking decoderParking;
    private String configuredCodecName;
    private CrashListener crashListener;
    private boolean reportedCrash;
    private int consecutiveCrashCount;
    private String glRenderer;
    private boolean foreground = true;
    private PerfOverlayListener perfListener;

    /**
     * Whether anyone is displaying the stats. Seeded from the perf overlay preference, but Game
     * settles it right after construction: the companion panel wants them on its own account,
     * and the in-game menu toggles the HUD.
     */
    private boolean perfStatsRequested;
    /** Fed each second's loss, round trip and decode time while the bitrate adapts; null otherwise. */
    private volatile AdaptiveBitrateController.SampleListener bitrateSampleListener;

    private static final int CR_MAX_TRIES = 10;
    private static final int CR_RECOVERY_TYPE_NONE = 0;
    private static final int CR_RECOVERY_TYPE_FLUSH = 1;
    private static final int CR_RECOVERY_TYPE_RESTART = 2;
    private static final int CR_RECOVERY_TYPE_RESET = 3;
    private AtomicInteger codecRecoveryType = new AtomicInteger(CR_RECOVERY_TYPE_NONE);
    private final Object codecRecoveryMonitor = new Object();

    // Each thread that touches the MediaCodec object or any associated buffers must have a flag
    // here and must call doCodecRecoveryIfRequired() on a regular basis.
    private static final int CR_FLAG_INPUT_THREAD = 0x1;
    private static final int CR_FLAG_RENDER_THREAD = 0x2;
    private static final int CR_FLAG_CHOREOGRAPHER = 0x4;
    private static final int CR_FLAG_ALL = CR_FLAG_INPUT_THREAD | CR_FLAG_RENDER_THREAD | CR_FLAG_CHOREOGRAPHER;
    private int codecRecoveryThreadQuiescedFlags = 0;
    private int codecRecoveryAttempts = 0;
    // Recoveries in a row that bring no frame wait longer each time, then end the stream
    private final DecoderRecoveryBackoff recoveryBackoff = new DecoderRecoveryBackoff();
    // Why the decoder was given up and the stream ended, or null while it has not been
    private volatile String decoderFailure;

    private MediaFormat inputFormat;
    private MediaFormat outputFormat;
    private MediaFormat configuredFormat;

    private boolean needsBaselineSpsHack;
    private SeqParameterSet savedSps;

    private RendererException initialException;
    private long initialExceptionTimestamp;
    private static final int EXCEPTION_REPORT_DELAY_MS = 3000;

    private VideoStats activeWindowVideoStats;
    private VideoStats lastWindowVideoStats;
    private VideoStats globalVideoStats;

    private long lastTimestampUs;
    private int lastFrameNumber;
    // The engine's decoder drop count (MoonBridge.getDecoderDrops) at the last frame-number gap.
    private long lastDecoderDrops;
    // Network queueing delay from frame arrival against the host's capture time.
    private final QueueDelayTracker queueDelay = new QueueDelayTracker();
    private int refreshRate;
    private PreferenceConfiguration prefs;

    private float minDecodeTime = Float.MAX_VALUE;
    private String minDecodeTimeFullLog = "";

    private long lastNetDataNum;
    // When lastNetDataNum was read, so the traffic is divided by the time it took: a window
    // flips on a frame's arrival, and a still screen sends few, stretching one over seconds.
    private long lastNetDataUptimeMs;
    private final LinkedBlockingQueue<Integer> outputBufferQueue = new LinkedBlockingQueue<>();
    private static final int OUTPUT_BUFFER_QUEUE_LIMIT = 2;
    private long lastRenderedFrameTimeNanos;
    private HandlerThread choreographerHandlerThread;
    private Handler choreographerHandler;

    // The vsync timeline pacing engine (Smoothest or Lowest latency), null when the frame pacing mode
    // presents as ever. It replaces the mode for the frames of a stream shown straight to the display;
    // host-clock pacing, PyroWave and the GPU upscaler keep their own timing.
    private volatile VsyncPacer enginePacer;
    private final PacingCadenceGuard cadenceGuard = new PacingCadenceGuard();
    private DisplayManager.DisplayListener engineDisplayListener;
    // Android 13 and newer: the vsync callback that carries SurfaceFlinger's frame timeline
    private Object frameTimelineCallback;
    private volatile long engineAppVsyncOffsetNs;

    private int numSpsIn;
    private int numPpsIn;
    private int numVpsIn;
    private int numFramesIn;
    private int numFramesOut;

    private int targetFps = 0;

    private MediaCodecInfo findAvcDecoder() {
        MediaCodecInfo decoder = MediaCodecHelper.findProbableSafeDecoder("video/avc", MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        if (decoder == null) {
            decoder = MediaCodecHelper.findFirstDecoder("video/avc");
        }
        return decoder;
    }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    private boolean decoderCanMeetPerformancePoint(MediaCodecInfo.VideoCapabilities caps, PreferenceConfiguration prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaCodecInfo.VideoCapabilities.PerformancePoint targetPerfPoint = new MediaCodecInfo.VideoCapabilities.PerformancePoint(initialWidth, initialHeight, Math.round(prefs.fps));
            List<MediaCodecInfo.VideoCapabilities.PerformancePoint> perfPoints = caps.getSupportedPerformancePoints();
            if (perfPoints != null) {
                for (MediaCodecInfo.VideoCapabilities.PerformancePoint perfPoint : perfPoints) {
                    // If we find a performance point that covers our target, we're good to go
                    if (perfPoint.covers(targetPerfPoint)) {
                        return true;
                    }
                }

                // We had performance point data but none met the specified streaming settings
                return false;
            }

            // Fall-through to try the Android M API if there's no performance point data
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                // We'll ask the decoder what it can do for us at this resolution and see if our
                // requested frame rate falls below or inside the range of achievable frame rates.
                Range<Double> fpsRange = caps.getAchievableFrameRatesFor(initialWidth, initialHeight);
                if (fpsRange != null) {
                    return prefs.fps <= fpsRange.getUpper();
                }

                // Fall-through to try the Android L API if there's no performance point data
            } catch (IllegalArgumentException e) {
                // Video size not supported at any frame rate
                return false;
            }
        }

        // As a last resort, we will use areSizeAndRateSupported() which is explicitly NOT a
        // performance metric, but it can work at least for the purpose of determining if
        // the codec is going to die when given a stream with the specified settings.
        return caps.areSizeAndRateSupported(initialWidth, initialHeight, prefs.fps);
    }

    private boolean decoderCanMeetPerformancePointWithHevcAndNotAvc(MediaCodecInfo hevcDecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
            MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

            return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(hevcCaps, prefs);
        }
        else {
            // No performance data
            return false;
        }
    }

    private boolean decoderCanMeetPerformancePointWithAv1AndNotHevc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo hevcDecoderInfo, PreferenceConfiguration prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();
            MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

            return !decoderCanMeetPerformancePoint(hevcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
        }
        else {
            // No performance data
            return false;
        }
    }

    private boolean decoderCanMeetPerformancePointWithAv1AndNotAvc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
            MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();

            return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
        }
        else {
            // No performance data
            return false;
        }
    }

    private MediaCodecInfo findHevcDecoder(PreferenceConfiguration prefs, boolean meteredNetwork, boolean requestedHdr) {
        // Don't return anything if H.264 is forced
        if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_H264) {
            return null;
        }

        // We don't try the first HEVC decoder. We'd rather fall back to hardware accelerated AVC instead
        //
        // We need HEVC Main profile, so we could pass that constant to findProbableSafeDecoder, however
        // some decoders (at least Qualcomm's Snapdragon 805) don't properly report support
        // for even required levels of HEVC.
        MediaCodecInfo hevcDecoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/hevc", -1);
        if (hevcDecoderInfo != null) {
            if (!MediaCodecHelper.decoderIsWhitelistedForHevc(hevcDecoderInfo)) {
                LimeLog.info("Found HEVC decoder, but it's not whitelisted - "+hevcDecoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_HEVC) {
                    LimeLog.info("Forcing HEVC enabled despite non-whitelisted decoder");
                }
                // HDR implies HEVC forced on, since HEVCMain10HDR10 is required for HDR.
                else if (requestedHdr) {
                    LimeLog.info("Forcing HEVC enabled for HDR streaming");
                }
                // > 4K streaming also requires HEVC, so force it on there too.
                else if (initialWidth > 4096 || initialHeight > 4096) {
                    LimeLog.info("Forcing HEVC enabled for over 4K streaming");
                }
                // Use HEVC if the H.264 decoder is unable to meet the performance point
                else if (avcDecoder != null && decoderCanMeetPerformancePointWithHevcAndNotAvc(hevcDecoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted HEVC decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return hevcDecoderInfo;
    }

    private MediaCodecInfo findAv1Decoder(PreferenceConfiguration prefs) {
        // For now, don't use AV1 unless explicitly requested
        if (prefs.videoFormat != PreferenceConfiguration.FormatOption.FORCE_AV1) {
            return null;
        }

        MediaCodecInfo decoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/av01", -1);
        if (decoderInfo != null) {
            if (!MediaCodecHelper.isDecoderWhitelistedForAv1(decoderInfo)) {
                LimeLog.info("Found AV1 decoder, but it's not whitelisted - "+decoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_AV1) {
                    LimeLog.info("Forcing AV1 enabled despite non-whitelisted decoder");
                }
                // Use AV1 if the HEVC decoder is unable to meet the performance point
                else if (hevcDecoder != null && decoderCanMeetPerformancePointWithAv1AndNotHevc(decoderInfo, hevcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                // Use AV1 if the H.264 decoder is unable to meet the performance point and we have no HEVC decoder
                else if (hevcDecoder == null && decoderCanMeetPerformancePointWithAv1AndNotAvc(decoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return decoderInfo;
    }

    public void setDecoderParking(DecoderParking decoderParking) {
        this.decoderParking = decoderParking;
    }

    public void setRenderTarget(Surface renderTarget, int width, int height) {
        this.renderTarget = renderTarget;
        renderWidth = width;
        renderHeight = height;
    }

    private void setupUpscaling() {
        Display display = activity.getWindowManager().getDefaultDisplay();
        float panelHz = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                display.getMode().getRefreshRate() : display.getRefreshRate();
        upscalingPolicy = new UpscalingPolicy(Math.max(1, Math.min(refreshRate, Math.round(panelHz))));
        frameWarp = false;
        // PyroWave's renderer takes Frame Warp once it has started (setup()). Only with the setting on, so a
        // stream without it never touches the native Frame Warp code.
        if (prefs.frameWarp && !pyroWave && MoonBridge.isFrameWarpStream()) {
            if (packing != null) {
                declineFrameWarp(R.string.frame_warp_reason_full_chroma);
            } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 ||
                    Boolean.TRUE.equals(currentHdrMode)) {
                declineFrameWarp(R.string.frame_warp_reason_hdr);
            } else if (renderTarget == null || prefs.renderMode != 0 ||
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                declineFrameWarp(R.string.frame_warp_reason_renderer);
            } else {
                // Drawn without upscaling: the GLES presenter shifts the picture instead, at any size
                frameWarp = true;
                if (prefs.upscalingMode != UpscalingPolicy.Mode.OFF) {
                    notifyFrameWarp(context.getString(R.string.frame_warp_replaces_upscaling));
                }
                upscaler = new GlesUpscaler(context, renderTarget, UpscalingPolicy.Mode.BILINEAR, initialWidth,
                        initialHeight, prefs.videoScaleMode == PreferenceConfiguration.ScaleMode.STRETCH, 0,
                        upscalingPolicy, null, false, null, true);
                if (upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) closeUpscaler();
                return;
            }
        }
        if (packing != null) {
            // Packed full chroma always goes through the GL path: it rebuilds the picture
            if (renderTarget == null) {
                upscalingPolicy.fail(UpscalingPolicy.Reason.UNSUPPORTED);
                return;
            }
            upscaler = new GlesUpscaler(context, renderTarget, UpscalingPolicy.Mode.BILINEAR,
                    initialWidth, initialHeight, prefs.videoScaleMode == PreferenceConfiguration.ScaleMode.STRETCH,
                    0, upscalingPolicy, packing, (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0,
                    currentHdrMetadata);
            if (currentHdrMode != null) upscaler.setHdrMode(currentHdrMode, currentHdrMetadata);
            return;
        }
        // Frame generation presents through the same GPU path, bilinear when upscaling is off, in SDR only
        int frameGeneration = prefs.frameGeneration > 1 && renderTarget != null && panelHz > 1 &&
                (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) == 0 && !Boolean.TRUE.equals(currentHdrMode) &&
                !PyroWaveSupport.isPyroWave(videoFormat) ? prefs.frameGeneration : 1;
        if ((prefs.upscalingMode == UpscalingPolicy.Mode.OFF && frameGeneration <= 1) || prefs.renderMode != 0 ||
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // The 3D render modes hand the decoder a surface of their own, which stays direct
            upscalingPolicy.fail(UpscalingPolicy.Reason.DISABLED);
            return;
        }
        if (frameGeneration <= 1 && (renderWidth <= 0 || renderHeight <= 0 || renderTarget == null)) {
            upscalingPolicy.fail(UpscalingPolicy.Reason.NO_UPSCALE);
            return;
        }
        boolean stretch = prefs.videoScaleMode == PreferenceConfiguration.ScaleMode.STRETCH;
        UpscalingPolicy.Mode mode = prefs.upscalingMode == UpscalingPolicy.Mode.OFF ?
                UpscalingPolicy.Mode.BILINEAR : prefs.upscalingMode;
        UpscalingPolicy.Reason reason = UpscalingPolicy.Reason.NO_UPSCALE;
        if (renderWidth > 0 && renderHeight > 0) {
            int[] viewport = UpscalingPolicy.viewport(initialWidth, initialHeight, renderWidth, renderHeight, stretch);
            reason = UpscalingPolicy.unavailableReason(mode,
                    initialWidth, initialHeight, viewport[2], viewport[3],
                    (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0,
                    PyroWaveSupport.isPyroWave(videoFormat), true);
        }
        if (frameGeneration > 1 && reason == UpscalingPolicy.Reason.NO_UPSCALE) {
            // Nothing to upscale, but the frames between are still made: the picture is drawn plainly
            mode = UpscalingPolicy.Mode.BILINEAR;
            reason = UpscalingPolicy.Reason.NONE;
        }
        upscalingPolicy.fail(reason);
        if (reason == UpscalingPolicy.Reason.NONE) {
            upscaler = new GlesUpscaler(context, renderTarget, mode, initialWidth, initialHeight,
                    stretch, prefs.upscalingSharpness, upscalingPolicy, null, false, null, false,
                    frameGeneration, panelHz);
            if (upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) {
                closeUpscaler();
            } else if (prefs.upscalingMode == UpscalingPolicy.Mode.OFF && !upscaler.generatesFrames()) {
                // Only frame generation asked for this path and the GPU cannot do it: the stream stays direct
                LimeLog.info("Frame generation unavailable on this GPU; the stream stays direct");
                GlesUpscaler unused = upscaler;
                upscaler = null;
                unused.close();
                upscalingPolicy.fail(UpscalingPolicy.Reason.DISABLED);
            }
        } else {
            notifyUpscalingFallback();
        }
    }

    // A packed stream has no direct output, so a decoder restart gets a fresh upscaler (and
    // input surface) instead of falling back
    private void restartPackedUpscaler() {
        if (packing != null && upscalingPolicy.getReason() == UpscalingPolicy.Reason.NONE) {
            closeUpscaler();
            setupUpscaling();
        }
    }

    private void closeUpscaler() {
        GlesUpscaler current = upscaler;
        if (current != null) {
            upscaler = null;
            boolean warp = current.drawsFrameWarp();
            current.close();
            if (warp) {
                declineFrameWarp(upscalingPolicy.getReason() == UpscalingPolicy.Reason.HDR ?
                        R.string.frame_warp_reason_hdr : R.string.frame_warp_reason_renderer);
            } else {
                notifyUpscalingFallback();
            }
        }
    }

    private void notifyFrameWarp(String message) {
        LimeLog.warning("Frame Warp: " + message);
        if (frameWarpNoticeShown) return;
        frameWarpNoticeShown = true;
        activity.runOnUiThread(() -> {
            if (!stopping) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        });
    }

    /** The stream offers Frame Warp but this renderer cannot draw it: the host stops its work, and the user is told. */
    private void declineFrameWarp(int reason) {
        frameWarp = false;
        MoonBridge.declineFrameWarp();
        notifyFrameWarp(context.getString(R.string.frame_warp_unavailable, context.getString(reason)));
    }

    // The overlay's Frame Warp line, or null with the setting off
    private String frameWarpStats() {
        if (!prefs.frameWarp) return null;
        float[] numbers = new float[MoonBridge.FRAME_WARP_STATUS_FLOATS];
        switch (MoonBridge.frameWarpStatusNumbers(numbers)) {
            case MoonBridge.FRAME_WARP_NOT_OFFERED:
                return context.getString(R.string.frame_warp_overlay_not_offered);
            case MoonBridge.FRAME_WARP_OFF_FOR_STREAM:
                return context.getString(R.string.frame_warp_overlay_off);
            case MoonBridge.FRAME_WARP_LEARNING:
                return context.getString(R.string.frame_warp_overlay_learning);
            case MoonBridge.FRAME_WARP_LOCKED:
                int locks = (int) numbers[MoonBridge.FRAME_WARP_STATUS_LOCKS];
                int lock = locks == (MoonBridge.FRAME_WARP_LOCK_MOUSE | MoonBridge.FRAME_WARP_LOCK_STICK) ?
                        R.string.frame_warp_lock_both : (locks & MoonBridge.FRAME_WARP_LOCK_STICK) != 0 ?
                        R.string.frame_warp_lock_stick : R.string.frame_warp_lock_mouse;
                java.util.Locale us = java.util.Locale.US;
                return context.getString(R.string.frame_warp_overlay_locked, context.getString(lock),
                        String.format(us, "%.1f", numbers[MoonBridge.FRAME_WARP_STATUS_LAG_MS]),
                        String.format(us, "%.0f", numbers[MoonBridge.FRAME_WARP_STATUS_FIT] * 100f),
                        String.format(us, "%.1f", numbers[MoonBridge.FRAME_WARP_STATUS_SHIFT_X]),
                        String.format(us, "%.1f", numbers[MoonBridge.FRAME_WARP_STATUS_SHIFT_Y]),
                        (int) numbers[MoonBridge.FRAME_WARP_STATUS_SHIFTED],
                        (int) numbers[MoonBridge.FRAME_WARP_STATUS_EXTRAPOLATED],
                        (int) numbers[MoonBridge.FRAME_WARP_STATUS_UNTAGGED]);
            default:
                return null;
        }
    }

    private void notifyUpscalingFallback() {
        UpscalingPolicy.Reason reason = upscalingPolicy.getReason();
        if (reason != UpscalingPolicy.Reason.NONE && reason != UpscalingPolicy.Reason.DISABLED &&
                reason != UpscalingPolicy.Reason.NO_UPSCALE) {
            String message = context.getString(R.string.upscaling_fallback, upscalingReason(reason));
            LimeLog.info(message);
            activity.runOnUiThread(() -> {
                if (!stopping) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
            });
        }
    }

    private String upscalingReason(UpscalingPolicy.Reason reason) {
        switch (reason) {
            case HDR: return context.getString(R.string.upscaling_hdr);
            case PYROWAVE: return context.getString(R.string.upscaling_pyrowave);
            case NO_UPSCALE: return context.getString(R.string.upscaling_native);
            case UNSUPPORTED: return context.getString(R.string.upscaling_unsupported);
            case GPU_ERROR: return context.getString(R.string.upscaling_gpu_error);
            case SLOW: return context.getString(R.string.upscaling_slow);
            case DROPPED: return context.getString(R.string.upscaling_dropped);
            case SIZE_CHANGED: return context.getString(R.string.upscaling_size_changed);
            default: return "";
        }
    }

    // The perf log's upscaling lines, or an empty string when the setting is off
    private String upscalingStats() {
        String generation = frameGenerationStats();
        String upscaling = upscalingModeStats();
        return upscaling.isEmpty() ? generation : generation.isEmpty() ? upscaling : upscaling + '\n' + generation;
    }

    // The overlay's frame generation line while it runs: the game's own rate and the rate shown, or empty
    private String frameGenerationStats() {
        GlesUpscaler presenter = upscaler;
        float[] rates = presenter != null ? presenter.takeFrameGenRates() : null;
        if (rates == null) return "";
        java.util.Locale us = java.util.Locale.US;
        return context.getString(R.string.perf_overlay_frame_generation,
                String.format(us, "%.0f", rates[0]), String.format(us, "%.0f", rates[1]));
    }

    private String upscalingModeStats() {
        UpscalingPolicy policy = upscalingPolicy;
        if (packing != null) {
            return "Packed full chroma (GPU reconstruction, coded " + initialWidth + "x" + initialHeight + ")";
        }
        GlesUpscaler presenter = upscaler;
        if (presenter != null && presenter.drawsFrameWarp()) {
            // Frame Warp's own presenter replaced the upscaler: only its line (formatPerfLog) says more
            return "";
        }
        if (prefs.upscalingMode == UpscalingPolicy.Mode.OFF || policy == null) return "";
        boolean active = upscaler != null;
        String mode = active ? context.getResources().getStringArray(R.array.upscaling_names)[prefs.upscalingMode.ordinal()] :
                context.getString(R.string.upscaling_direct);
        float addedMs = policy.getAddedMs();
        String text = context.getString(R.string.perf_overlay_upscaling, mode,
                String.format(java.util.Locale.US, "%.2f ms", active ? Math.max(addedMs, 0) : 0f));
        if (active) text += '\n' + context.getString(R.string.upscaling_timing_estimate);
        else if (addedMs >= 0) text += '\n' + context.getString(R.string.upscaling_last_timing,
                String.format(java.util.Locale.US, "%.2f ms", addedMs));
        String reason = upscalingReason(policy.getReason());
        if (!reason.isEmpty()) text += '\n' + reason;
        return text;
    }

    // Called from the render thread. A fallback needs the decoder pointed at the real surface,
    // which only a restart does.
    private void checkUpscaling() {
        GlesUpscaler current = upscaler;
        if (current == null || stopping) return;
        if (packing != null && (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 &&
                !packedHdrAvailable()) {
            upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
        }
        current.checkHealth();
        if (upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) {
            if (packing != null) {
                // There is no direct output for a packed picture: the stream cannot go on
                if (!packingFailed) {
                    packingFailed = true;
                    String message = "Packed full-chroma presentation stopped: " +
                            upscalingReason(upscalingPolicy.getReason());
                    LimeLog.warning(message);
                    activity.runOnUiThread(() -> {
                        if (!stopping) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                    });
                    MoonBridge.bridgeClConnectionTerminated(-1);
                }
                return;
            }
            synchronized (codecRecoveryMonitor) {
                if (stopping) return;
                codecRecoveryAttempts = 0;
                if (!codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
                    codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART);
                }
            }
        }
    }

    // Presents a decoded frame. On the GPU path the decoder renders at once into the upscaler's
    // texture and targetNs is the time the upscaled frame goes to the display.
    private void releaseOutputFrame(int index, long targetNs) {
        GlesUpscaler current = upscaler;
        if (current == null) {
            videoDecoder.releaseOutputBuffer(index, targetNs);
            benchmarkPresented(index, targetNs);
        } else if (upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) {
            // Falling back: drop frames until the restart points the decoder at the display
            videoDecoder.releaseOutputBuffer(index, false);
        } else {
            videoDecoder.releaseOutputBuffer(index, current.drawsFrameWarp() ?
                    current.releaseFrame(targetNs, frameWarpFrameNumber(index)) : current.releaseFrame(targetNs));
            benchmarkPresented(index, targetNs);
        }
    }

    private void checkUpscalingOutputFormat() {
        if (upscaler == null || outputFormat == null) return;
        if (packing != null) {
            // The decoder's colour tags and 10-bit buffers are expected here: only the picture
            // geometry may not change, since the shader indexes the packed regions by it
            int width = outputFormat.getInteger(MediaFormat.KEY_WIDTH);
            int height = outputFormat.getInteger(MediaFormat.KEY_HEIGHT);
            if (outputFormat.containsKey("crop-right")) width = outputFormat.getInteger("crop-right") + 1;
            if (outputFormat.containsKey("crop-bottom")) height = outputFormat.getInteger("crop-bottom") + 1;
            if (width != initialWidth || height != initialHeight ||
                    (outputFormat.containsKey("crop-left") && outputFormat.getInteger("crop-left") != 0) ||
                    (outputFormat.containsKey("crop-top") && outputFormat.getInteger("crop-top") != 0)) {
                upscalingPolicy.fail(UpscalingPolicy.Reason.SIZE_CHANGED);
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && outputFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            int transfer = outputFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER);
            if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
                upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
            }
        }
        if (outputFormat.containsKey(MediaFormat.KEY_COLOR_FORMAT) &&
                outputFormat.getInteger(MediaFormat.KEY_COLOR_FORMAT) == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010) {
            upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
        }
        int width = outputFormat.getInteger(MediaFormat.KEY_WIDTH);
        int height = outputFormat.getInteger(MediaFormat.KEY_HEIGHT);
        if (outputFormat.containsKey("crop-right") && outputFormat.containsKey("crop-left")) {
            width = outputFormat.getInteger("crop-right") - outputFormat.getInteger("crop-left") + 1;
        }
        if (outputFormat.containsKey("crop-bottom") && outputFormat.containsKey("crop-top")) {
            height = outputFormat.getInteger("crop-bottom") - outputFormat.getInteger("crop-top") + 1;
        }
        if (width != initialWidth || height != initialHeight) upscalingPolicy.fail(UpscalingPolicy.Reason.SIZE_CHANGED);
    }

    public MediaCodecDecoderRenderer(Activity activity, PreferenceConfiguration prefs,
                                     CrashListener crashListener, int consecutiveCrashCount,
                                     boolean meteredData, boolean requestedHdr, boolean invertResolution,
                                     String glRenderer, PerfOverlayListener perfListener) {
        //dumpDecoders();

        this.context = activity;
        this.activity = activity;
        this.prefs = prefs;
        this.crashListener = crashListener;
        this.consecutiveCrashCount = consecutiveCrashCount;
        this.glRenderer = glRenderer;
        this.perfListener = perfListener;
        this.perfStatsRequested = prefs.enablePerfOverlay;
        this.invertResolution = invertResolution;

        this.activeWindowVideoStats = new VideoStats();
        this.lastWindowVideoStats = new VideoStats();
        this.globalVideoStats = new VideoStats();

        avcDecoder = findAvcDecoder();
        if (avcDecoder != null) {
            LimeLog.info("Selected AVC decoder: "+avcDecoder.getName());
        }
        else {
            LimeLog.warning("No AVC decoder found");
        }

        hevcDecoder = findHevcDecoder(prefs, meteredData, requestedHdr);
        if (hevcDecoder != null) {
            LimeLog.info("Selected HEVC decoder: "+hevcDecoder.getName());
        }
        else {
            LimeLog.info("No HEVC decoder found");
        }

        av1Decoder = findAv1Decoder(prefs);
        if (av1Decoder != null) {
            LimeLog.info("Selected AV1 decoder: "+av1Decoder.getName());
        }
        else {
            LimeLog.info("No AV1 decoder found");
        }

        // Set attributes that are queried in getCapabilities(). This must be done here
        // because getCapabilities() may be called before setup() in current versions of the common
        // library. The limitation of this is that we don't know whether we're using HEVC or AVC.
        int avcOptimalSlicesPerFrame = 0;
        int hevcOptimalSlicesPerFrame = 0;
        if (avcDecoder != null) {
            directSubmit = MediaCodecHelper.decoderCanDirectSubmit(avcDecoder.getName());
            refFrameInvalidationAvc = MediaCodecHelper.decoderSupportsRefFrameInvalidationAvc(avcDecoder.getName(), initialHeight);
            avcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(avcDecoder.getName());

            if (directSubmit) {
                LimeLog.info("Decoder "+avcDecoder.getName()+" will use direct submit");
            }
            if (refFrameInvalidationAvc) {
                LimeLog.info("Decoder "+avcDecoder.getName()+" will use reference frame invalidation for AVC");
            }
            LimeLog.info("Decoder "+avcDecoder.getName()+" wants "+avcOptimalSlicesPerFrame+" slices per frame");
        }

        if (hevcDecoder != null) {
            refFrameInvalidationHevc = MediaCodecHelper.decoderSupportsRefFrameInvalidationHevc(hevcDecoder);
            hevcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(hevcDecoder.getName());

            if (refFrameInvalidationHevc) {
                LimeLog.info("Decoder "+hevcDecoder.getName()+" will use reference frame invalidation for HEVC");
            }

            LimeLog.info("Decoder "+hevcDecoder.getName()+" wants "+hevcOptimalSlicesPerFrame+" slices per frame");
        }

        if (av1Decoder != null) {
            refFrameInvalidationAv1 = MediaCodecHelper.decoderSupportsRefFrameInvalidationAv1(av1Decoder);

            if (refFrameInvalidationAv1) {
                LimeLog.info("Decoder "+av1Decoder.getName()+" will use reference frame invalidation for AV1");
            }
        }

        // Use the larger of the two slices per frame preferences
        optimalSlicesPerFrame = (byte)Math.max(avcOptimalSlicesPerFrame, hevcOptimalSlicesPerFrame);
        LimeLog.info("Requesting "+optimalSlicesPerFrame+" slices per frame");

        if (consecutiveCrashCount % 2 == 1) {
            refFrameInvalidationAvc = refFrameInvalidationHevc = false;
            LimeLog.warning("Disabling RFI due to previous crash");
        }
    }

    public boolean isHevcSupported() {
        return hevcDecoder != null;
    }

    public boolean isAvcSupported() {
        return avcDecoder != null;
    }

    public boolean isHevcMain10Hdr10Supported() {
        if (hevcDecoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : hevcDecoder.getCapabilitiesForType("video/hevc").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
                LimeLog.info("HEVC decoder "+hevcDecoder.getName()+" supports HEVC Main10 HDR10");
                return true;
            }
        }

        return false;
    }

    /** A Main10 profile, HDR10 ones included: enough to decode 10-bit SDR. */
    public boolean isHevcMain10Supported() {
        return supportsProfile(hevcDecoder, "video/hevc", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus);
    }

    public boolean isAv1Main10SdrSupported() {
        return supportsProfile(av1Decoder, "video/av01", MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus);
    }

    private static boolean supportsProfile(MediaCodecInfo decoder, String mime, int... profiles) {
        if (decoder == null) {
            return false;
        }
        try {
            for (MediaCodecInfo.CodecProfileLevel profileLevel : decoder.getCapabilitiesForType(mime).profileLevels) {
                for (int profile : profiles) {
                    if (profileLevel.profile == profile) {
                        return true;
                    }
                }
            }
        } catch (RuntimeException e) {
            LimeLog.warning("Cannot query decoder profiles: " + e);
        }
        return false;
    }

    /** Streaming 10-bit SDR: the 10-bit formats were offered without asking for HDR. */
    public void setSdr10Requested(boolean sdr10) {
        this.sdr10 = sdr10;
    }

    /** Whether the running stream is 10-bit SDR: asked for as such, and the PC sent no HDR metadata. */
    public boolean isSdr10Stream() {
        return sdr10 && (getActiveVideoFormat() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 &&
                currentHdrMetadata == null;
    }

    public boolean isAv1Supported() {
        return av1Decoder != null;
    }

    public boolean isAv1Main10Supported() {
        if (av1Decoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : av1Decoder.getCapabilitiesForType("video/av01").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10) {
                LimeLog.info("AV1 decoder "+av1Decoder.getName()+" supports AV1 Main 10 HDR10");
                return true;
            }
        }

        return false;
    }

    // The packed 4:4:4 modes (bit 0 HEVC 8-bit, 1 HEVC 10-bit, 2 AV1 8-bit, 3 AV1 10-bit, as in
    // STREAM_CONFIGURATION.packed444Modes) this device has verified it can rebuild for a
    // logical width x height stream: a hardware decoder that takes the coded size and rate, and a
    // lossless probe frame that comes back bit-exact through the decoder and the GL pipeline.
    // 10-bit also needs the display to report HDR10 and the 10-bit formats to be on offer, which
    // Game does only when HDR is on. 0 when the setting is off or nothing passes. Runs the probe
    // (up to a few seconds), so call it off the main thread.
    @Override
    public int preparePacked444Modes(int formats, int width, int height, int fps) {
        packedModes = 0;
        if (!prefs.experimentalPacked444) return 0;
        String reason = null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) reason = "it needs Android 10 or later";
        else if (prefs.renderMode != 0 || invertResolution || renderTarget == null) reason = "it needs the standard video surface";
        else if (width < 64 || height < 64 || width > 16384 || height > 8192) reason = "the stream size is not supported";
        if (reason != null) {
            LimeLog.info("Experimental full chroma unavailable: " + reason);
            notifyPackedUnavailable(reason);
            return 0;
        }
        Packed444 geometry = new Packed444(width, height, 0, 0);
        MediaCodecInfo[] decoders = {hevcDecoder, av1Decoder};
        int[] formatBits = {MoonBridge.VIDEO_FORMAT_H265, MoonBridge.VIDEO_FORMAT_H265_MAIN10,
                MoonBridge.VIDEO_FORMAT_AV1_MAIN8, MoonBridge.VIDEO_FORMAT_AV1_MAIN10};
        int modes = 0;
        for (int codec = 0; codec < 2; codec++) {
            MediaCodecInfo decoder = decoders[codec];
            if (decoder == null || !decoder.isHardwareAccelerated() || decoder.isSoftwareOnly()) continue;
            String mime = codec == 0 ? "video/hevc" : "video/av01";
            try {
                MediaCodecInfo.VideoCapabilities caps = decoder.getCapabilitiesForType(mime).getVideoCapabilities();
                if (!caps.areSizeAndRateSupported(geometry.paddedWidth, geometry.paddedHeight * 2, fps)) continue;
                for (int depth = 0; depth < 2; depth++) {
                    int bit = codec * 2 + depth;
                    if ((formats & formatBits[bit]) == 0 || (depth == 1 && !packedHdrAvailable())) continue;
                    if (Packed444.verifySampling(context, decoder.getName(), codec == 0 ? "hevc" : "av1", depth == 1)) {
                        modes |= 1 << bit;
                    }
                }
            } catch (IllegalArgumentException e) {
                LimeLog.warning("Packed chroma decoder geometry is unsupported: " + e);
            }
        }
        if (modes == 0) {
            notifyPackedUnavailable("no hardware decoder passed the raw 4:4:4 sampling check at this size and rate");
        }
        packedWidth = width;
        packedHeight = height;
        packedModes = modes;
        return modes;
    }

    private void notifyPackedUnavailable(String reason) {
        activity.runOnUiThread(() -> Toast.makeText(context,
                "Experimental full chroma unavailable: " + reason + ". Streaming normally.",
                Toast.LENGTH_LONG).show());
    }

    private boolean packedHdrAvailable() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        Display display = activity.getWindowManager().getDefaultDisplay();
        Display.HdrCapabilities capabilities = display.getHdrCapabilities();
        if (capabilities != null) {
            for (int type : capabilities.getSupportedHdrTypes()) {
                if (type == Display.HdrCapabilities.HDR_TYPE_HDR10) return true;
            }
        }
        return false;
    }

    private boolean displayReportsHdr10Plus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        try {
            Display display = activity.getWindowManager().getDefaultDisplay();
            Display.HdrCapabilities capabilities = display.getHdrCapabilities();
            if (capabilities != null) {
                for (int type : capabilities.getSupportedHdrTypes()) {
                    if (type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS) return true;
                }
            }
        } catch (RuntimeException e) {
            LimeLog.warning("Cannot query display HDR types: " + e);
        }
        return false;
    }

    /**
     * Hands the frame's HDR10+ dynamic metadata to the decoder when it changed since the last one.
     * Any failure leaves the stream decoding with the in-band metadata, as before.
     */
    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private void noteDirectHdr10Plus(byte[] data, int length) {
        if (!directHdr10Plus || directHdr10PlusRefused || stopping) {
            return;
        }
        byte[] t35 = (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0 ?
                Hdr10PlusSei.av1(data, length) : Hdr10PlusSei.hevc(data, length);
        if (t35 == null || Arrays.equals(t35, directHdr10PlusNoted)) {
            return;
        }
        if (directHdr10PlusNoted == null) {
            LimeLog.info("Direct HDR10+ metadata in the stream (" + t35.length + " bytes)");
        }
        directHdr10PlusNoted = t35;
        MediaCodec decoder = videoDecoder;
        if (decoder == null) {
            return;
        }
        Bundle params = new Bundle();
        params.putByteArray(MediaCodec.PARAMETER_KEY_HDR10_PLUS_INFO, t35);
        try {
            decoder.setParameters(params);
        } catch (UnsupportedOperationException | IllegalStateException | IllegalArgumentException e) {
            directHdr10PlusRefused = true;
            LimeLog.warning("Decoder refused runtime HDR10+ parameter (" + e + "); keeping in-band metadata");
        }
    }

    public int getPreferredColorSpace() {
        // Default to Rec 709 which is probably better supported on modern devices.
        //
        // We are sticking to Rec 601 on older devices unless the device has an HEVC decoder
        // to avoid possible regressions (and they are < 5% of installed devices). If we have
        // an HEVC decoder, we will use Rec 709 (even for H.264) since we can't choose a
        // colorspace by codec (and it's probably safe to say a SoC with HEVC decoding is
        // plenty modern enough to handle H.264 VUI colorspace info).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || hevcDecoder != null || av1Decoder != null) {
            return MoonBridge.COLORSPACE_REC_709;
        }
        else {
            return MoonBridge.COLORSPACE_REC_601;
        }
    }

    public int getPreferredColorRange() {
        if (prefs.fullRange) {
            return MoonBridge.COLOR_RANGE_FULL;
        }
        else {
            return MoonBridge.COLOR_RANGE_LIMITED;
        }
    }

    public void notifyVideoForeground() {
        foreground = true;
    }

    public void notifyVideoBackground() {
        foreground = false;
    }

    public int getActiveVideoFormat() {
        return this.videoFormat;
    }

    private MediaFormat createBaseMediaFormat(String mimeType) {
        MediaFormat videoFormat = MediaFormat.createVideoFormat(mimeType, initialWidth, initialHeight);

        // Avoid setting KEY_FRAME_RATE on Lollipop and earlier to reduce compatibility risk
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, refreshRate);
        }

        // Let the codec discard frames that are already late instead of queueing delay. Not in the
        // modes that promise to never drop a frame. With the vsync timeline engine its mode decides.
        VsyncPacer engine = enginePacer;
        boolean neverDrop = engine != null ? engine.isSmoothest() :
                prefs.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS
                        || prefs.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !neverDrop) {
            videoFormat.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 1);
        }

        // Populate keys for adaptive playback
        if (adaptivePlayback) {
            videoFormat.setInteger(MediaFormat.KEY_MAX_WIDTH, initialWidth);
            videoFormat.setInteger(MediaFormat.KEY_MAX_HEIGHT, initialHeight);
        }

        // Android 7.0 adds color options to the MediaFormat
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE,
                    getPreferredColorRange() == MoonBridge.COLOR_RANGE_FULL ?
                            MediaFormat.COLOR_RANGE_FULL : MediaFormat.COLOR_RANGE_LIMITED);

            // If the stream is HDR-capable, the decoder will detect transitions in color standards
            // rather than us hardcoding them into the MediaFormat.
            // A 10-bit SDR stream is not taken for HDR until the PC sends HDR metadata.
            boolean tenBit = (getActiveVideoFormat() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0;
            if (!tenBit || (sdr10 && currentHdrMetadata == null)) {
                // Set color format keys when not in HDR mode, since we know they won't change
                videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                switch (getPreferredColorSpace()) {
                    case MoonBridge.COLORSPACE_REC_601:
                        videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
                        break;
                    case MoonBridge.COLORSPACE_REC_709:
                        videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                        break;
                    case MoonBridge.COLORSPACE_REC_2020:
                        videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                        break;
                }
            }
        }

        return videoFormat;
    }

    private void configureAndStartDecoder(MediaFormat format) {
        // Set HDR metadata if present
        if (packing != null) {
            // The decoder hands over raw samples at both depths: no colour tags, no HDR metadata
            Packed444.sampleDataFormat(format);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                format.removeKey(MediaFormat.KEY_HDR_STATIC_INFO);
            }
            if (upscaler == null || upscaler.getInputSurface() == null ||
                    upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) {
                throw new IllegalStateException("Packed full-chroma reconstruction is unavailable");
            }
        }
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (currentHdrMetadata != null) {
                ByteBuffer hdrStaticInfo = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer hdrMetadata = ByteBuffer.wrap(currentHdrMetadata).order(ByteOrder.LITTLE_ENDIAN);

                // Create a HDMI Dynamic Range and Mastering InfoFrame as defined by CTA-861.3
                hdrStaticInfo.put((byte) 0); // Metadata type
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // RX
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // RY
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // GX
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // GY
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // BX
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // BY
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // White X
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // White Y
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max mastering luminance
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // Min mastering luminance
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max content luminance
                hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max frame average luminance

                hdrStaticInfo.rewind();
                format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo);
            }
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                format.removeKey(MediaFormat.KEY_HDR_STATIC_INFO);
            }
        }

        LimeLog.info("Configuring with format: "+format);

        if (upscaler != null && packing == null) {
            if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 || currentHdrMetadata != null) {
                upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
            }
            if (upscalingPolicy.getReason() != UpscalingPolicy.Reason.NONE) closeUpscaler();
        }
        if (upscaler != null) {
            try {
                videoDecoder.configure(format, upscaler.getInputSurface(), null, 0);
            } catch (IllegalArgumentException | IllegalStateException e) {
                LimeLog.warning("Decoder rejected upscaling surface: " + e);
                upscalingPolicy.fail(UpscalingPolicy.Reason.GPU_ERROR);
                videoDecoder.reset();
                closeUpscaler();
                configureAndStartDecoder(format);
                return;
            }
        } else {
            videoDecoder.configure(format, renderTarget, null, 0);
        }

        // NB: the frame rate hint for this surface is issued by Game.surfaceCreated() with
        // FRAME_RATE_COMPATIBILITY_FIXED_SOURCE + CHANGE_FRAME_RATE_ALWAYS. Don't re-issue it
        // here: the two-argument overload means CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS, and a
        // 60 -> 120 Hz switch isn't seamless on most panels, so this weaker hint replaced the
        // working one and kept the display at 60 Hz.

        try {
            MediaCodecInfo __info = (android.os.Build.VERSION.SDK_INT >= 21) ? videoDecoder.getCodecInfo() : null;
            String __name = (__info != null) ? __info.getName() : "<unknown>";
            LimeLog.info("Decoder name: " + __name);
        } catch (Throwable t) {
            LimeLog.info("Decoder name: <unavailable>");
        }


        configuredFormat = format;

        // After reconfiguration, we must resubmit CSD buffers
        submittedCsd = false;
        vpsBuffers.clear();
        spsBuffers.clear();
        ppsBuffers.clear();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            // This will contain the actual accepted input format attributes
            inputFormat = videoDecoder.getInputFormat();
            LimeLog.info("Input format: "+inputFormat);
        }

        videoDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);

        directHdr10Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                upscaler == null && packing == null &&
                (videoFormat & (MoonBridge.VIDEO_FORMAT_MASK_H265 | MoonBridge.VIDEO_FORMAT_MASK_AV1)) != 0 &&
                (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 &&
                (!sdr10 || currentHdrMetadata != null) &&
                displayReportsHdr10Plus();
        directHdr10PlusRefused = false;
        directHdr10PlusNoted = null;

        // Start the decoder
        videoDecoder.start();

// Diagnostics: dump negotiated input/output formats and check vendor keys acceptance
        try {
            MediaFormat __inF = videoDecoder.getInputFormat();
            MediaFormat __outF = videoDecoder.getOutputFormat();
            LimeLog.info("Decoder input format: " + (__inF != null ? __inF.toString() : "<null>"));
            LimeLog.info("Decoder output format: " + (__outF != null ? __outF.toString() : "<null>"));
        } catch (Throwable t) {
            LimeLog.info("Decoder formats unavailable after start");
        }


        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            legacyInputBuffers = videoDecoder.getInputBuffers();
        }
    }

    private boolean tryConfigureDecoder(MediaCodecInfo selectedDecoderInfo, MediaFormat format, boolean throwOnCodecError) {
        // Reconnecting: carry on with the codec the previous connection left on the surface. It is
        // already configured and started, only flushed, so it needs nothing but the new stream's
        // parameter sets, which the first IDR frame brings.
        DecoderParking parking = decoderParking;
        if (parking != null && upscaler == null) {
            DecoderParking.Taken kept = parking.take(selectedDecoderInfo.getName(), initialWidth, initialHeight, videoFormat, renderTarget);
            if (kept != null) {
                videoDecoder = kept.codec;
                configuredFormat = kept.configuredFormat;
                configuredCodecName = selectedDecoderInfo.getName();
                // The codec carries the HDR metadata it was configured with. Knowing it, the host
                // sending the same metadata again on the new connection changes nothing, instead
                // of restarting the codec (and blanking the screen) to apply it.
                if (currentHdrMetadata == null) {
                    currentHdrMetadata = kept.hdrMetadata;
                }
                submittedCsd = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    inputFormat = videoDecoder.getInputFormat();
                }
                return true;
            }
        }

        boolean configured = false;
        try {
            videoDecoder = MediaCodec.createByCodecName(selectedDecoderInfo.getName());
            configureAndStartDecoder(format);
            LimeLog.info("Using codec " + selectedDecoderInfo.getName() + " for hardware decoding " + format.getString(MediaFormat.KEY_MIME));
            configuredCodecName = selectedDecoderInfo.getName();
            configured = true;
        } catch (IllegalArgumentException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IllegalStateException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IOException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw new RuntimeException(e);
            }
        } finally {
            if (!configured && videoDecoder != null) {
                videoDecoder.release();
                videoDecoder = null;
            }
        }
        return configured;
    }

    public int initializeDecoder(boolean throwOnCodecError) {
        String mimeType;
        MediaCodecInfo selectedDecoderInfo;

        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
            mimeType = "video/avc";
            selectedDecoderInfo = avcDecoder;

            if (avcDecoder == null) {
                LimeLog.severe("No available AVC decoder!");
                return -1;
            }

            if (initialWidth > 4096 || initialHeight > 4096) {
                LimeLog.severe("> 4K streaming only supported on HEVC");
                return -1;
            }

            // These fixups only apply to H264 decoders
            needsSpsBitstreamFixup = MediaCodecHelper.decoderNeedsSpsBitstreamRestrictions(selectedDecoderInfo.getName());
            needsBaselineSpsHack = MediaCodecHelper.decoderNeedsBaselineSpsHack(selectedDecoderInfo.getName());
            constrainedHighProfile = MediaCodecHelper.decoderNeedsConstrainedHighProfile(selectedDecoderInfo.getName());
            isExynos4 = MediaCodecHelper.isExynos4Device();
            if (needsSpsBitstreamFixup) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs SPS bitstream restrictions fixup");
            }
            if (needsBaselineSpsHack) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs baseline SPS hack");
            }
            if (constrainedHighProfile) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs constrained high profile");
            }
            if (isExynos4) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" is on Exynos 4");
            }

            refFrameInvalidationActive = refFrameInvalidationAvc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
            mimeType = "video/hevc";
            selectedDecoderInfo = hevcDecoder;

            if (hevcDecoder == null) {
                LimeLog.severe("No available HEVC decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationHevc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
            mimeType = "video/av01";
            selectedDecoderInfo = av1Decoder;

            if (av1Decoder == null) {
                LimeLog.severe("No available AV1 decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationAv1;
        }
        else {
            // Unknown format
            LimeLog.severe("Unknown format");
            return -3;
        }
        adaptivePlayback = MediaCodecHelper.decoderSupportsAdaptivePlayback(selectedDecoderInfo, mimeType);
        fusedIdrFrame = MediaCodecHelper.decoderSupportsFusedIdrFrame(selectedDecoderInfo, mimeType);

        for (int tryNumber = 0;; tryNumber++) {
            LimeLog.info("Decoder configuration try: "+tryNumber);

            MediaFormat mediaFormat = createBaseMediaFormat(mimeType);
            // This will try low latency options until we find one that works (or we give up).
            boolean newFormat = MediaCodecHelper.setDecoderLowLatencyOptions(mediaFormat, selectedDecoderInfo, prefs.enableUltraLowLatency, tryNumber);
            //todo 色彩格式
//            MediaCodecInfo.CodecCapabilities codecCapabilities = selectedDecoderInfo.getCapabilitiesForType(mimeType);
//            int[] colorFormats=codecCapabilities.colorFormats;
//            for (int colorFormat : colorFormats) {
//                LimeLog.info("Decoder configuration colorFormats: "+colorFormat);
//            }
            // Throw the underlying codec exception on the last attempt if the caller requested it
            if (tryConfigureDecoder(selectedDecoderInfo, mediaFormat, !newFormat && throwOnCodecError)) {
                // Success!
                break;
            }

            if (!newFormat) {
                // We couldn't even configure a decoder without any low latency options
                return -5;
            }
        }

        // MediaCodec's callback on the GPU path refers to the intermediate texture, not the display
        boolean renderedListener = (USE_FRAME_RENDER_TIME || prefs.vsyncTargetPresent) && upscaler == null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
        // Capture latency closes with the display event when there is one, else at the release
        if (captureLatency.usesDisplayEvents() != renderedListener) {
            captureLatency = new CaptureLatencyTracker(renderedListener);
        }
        if (renderedListener) {
            videoDecoder.setOnFrameRenderedListener(new MediaCodec.OnFrameRenderedListener() {
                @Override
                public void onFrameRendered(MediaCodec mediaCodec, long presentationTimeUs, long renderTimeNanos) {
                    captureLatency.noteDisplayed(presentationTimeUs, renderTimeNanos);

                    // Where the frame landed against where we aimed; both on the nanoTime clock
                    vsyncTargeter.noteRendered(presentationTimeUs, renderTimeNanos);

                    long delta = (renderTimeNanos / 1000000L) - (presentationTimeUs / 1000);
                    if (delta >= 0 && delta < 1000) {
                        if (USE_FRAME_RENDER_TIME) {
                            activeWindowVideoStats.totalTimeMs += delta;
                        }
                    }
                }
            }, null);
        }

        return 0;
    }

    @Override
    public int setup(int format, int width, int height, int redrawRate) {
        this.targetFps = (redrawRate > 0 ? redrawRate : 60);
        this.initialWidth = invertResolution ? height : width;
        this.initialHeight = invertResolution ? width : height;
        this.videoFormat = format;
        this.refreshRate = redrawRate;

        packing = null;
        packingFailed = false;
        if (MoonBridge.getNegotiatedChromaPacking() == 1) {
            // setup() gets the coded size: the logical one was kept by preparePacked444Modes()
            Packed444 geometry = new Packed444(packedWidth, packedHeight, getPreferredColorSpace(),
                    getPreferredColorRange() == MoonBridge.COLOR_RANGE_FULL ? 1 : 0);
            if (packedModes == 0 || invertResolution || prefs.renderMode != 0 ||
                    width != geometry.paddedWidth || height != geometry.paddedHeight * 2) {
                LimeLog.severe("Packed full chroma was negotiated but cannot be shown at " + width + "x" + height);
                return -1;
            }
            packing = geometry;
            this.initialWidth = width;
            this.initialHeight = height;
        }
        else if (packedModes != 0) {
            // The user asked for it and the decoder can do it, but the host did not take it
            LimeLog.info("Experimental full chroma unavailable: the host does not offer a matching mode");
            activity.runOnUiThread(() -> Toast.makeText(context,
                    "Experimental full chroma unavailable: the host does not offer a matching mode. Streaming normally.",
                    Toast.LENGTH_LONG).show());
        }

        if (PyroWaveSupport.isPyroWave(format)) {
            pyroWave = true;
            setupUpscaling();
            LimeLog.info("Starting the PyroWave renderer: " + width + "x" + height);
            // NB: no frame rate hint here. Game.surfaceCreated() issues the one for this surface
            // (FRAME_RATE_COMPATIBILITY_FIXED_SOURCE + CHANGE_FRAME_RATE_ALWAYS), and a second,
            // weaker one would replace it and can keep the panel at 60 Hz (see fix/frame-pacing).
            int err = MoonBridge.pyroWaveStart(renderTarget, format, width, height,
                    getPreferredColorSpace(), getPreferredColorRange());
            if (err != 0) {
                // The probe passed but the swapchain or surface did not: stop offering PyroWave,
                // so the next stream uses MediaCodec instead of failing the same way
                LimeLog.severe("The PyroWave renderer failed to start: " + err);
                PyroWaveSupport.recordStartFailure();
            } else if (prefs.frameWarp && MoonBridge.isFrameWarpStream()) {
                // Its renderer was made before this point; it shifts each picture itself, upscaled or not
                if (MoonBridge.pyroWaveSetFrameWarp()) {
                    frameWarp = true;
                } else {
                    declineFrameWarp(R.string.frame_warp_reason_renderer);
                }
            }
            return err;
        }

        // PyroWave returned above: its native renderer presents on its own.
        if (prefs != null && prefs.enableVrrPacing) {
            vrrPacing = new VrrPacing(targetFps, prefs.vrrPacingMode);
            LimeLog.info("Host-clock pacing: frames shown at their RTP time plus a learned delay (profile " + prefs.vrrPacingMode + ")");
        } else {
            vrrPacing = null;
        }

        setupUpscaling();
        setupPacingEngine();
        return initializeDecoder(false);
    }

    // Turns the vsync timeline pacing engine on for this stream when the user picked one and nothing
    // that paces by itself is in the way
    private void setupPacingEngine() {
        enginePacer = null;
        if (prefs == null || prefs.pacingEngine == PreferenceConfiguration.PACING_ENGINE_CURRENT) {
            return;
        }
        if (vrrPacing != null) {
            LimeLog.info("Vsync timeline pacing is off: host-clock pacing paces this stream");
            return;
        }
        if (upscaler != null) {
            LimeLog.info("Vsync timeline pacing is off: the upscaler presents this stream");
            return;
        }
        boolean smoothest = prefs.pacingEngine == PreferenceConfiguration.PACING_ENGINE_SMOOTHEST;
        enginePacer = new VsyncPacer(smoothest, targetFps * 1000);
        LimeLog.info("Vsync timeline pacing: " + (smoothest ? "Smoothest" : "Lowest latency"));
    }

    // The display's refresh and presentation deadline, for the pacing engine. Choreographer thread.
    private void updateEngineDisplayTiming() {
        VsyncPacer pacer = enginePacer;
        if (pacer == null) {
            return;
        }
        Display display = activity.getWindowManager().getDefaultDisplay();
        float refreshHz = display.getRefreshRate();
        long intervalNs = refreshHz > 1f ? (long) (1000000000.0 / refreshHz) : 0;
        engineAppVsyncOffsetNs = display.getAppVsyncOffsetNanos();
        pacer.setDisplayTiming(intervalNs, display.getPresentationDeadlineNanos());
        cadenceGuard.onStreamOrDisplayCadence(targetFps * 1000, intervalNs);
    }

    // Everything the pacing engine planned is stale after the codec was flushed or restarted
    private void resetEnginePacing() {
        VsyncPacer pacer = enginePacer;
        if (pacer != null) {
            pacer.onCodecReset();
        }
        cadenceGuard.onFlushOrReset();
    }

    // All threads that interact with the MediaCodec instance must call this function regularly!
    private boolean doCodecRecoveryIfRequired(int quiescenceFlag) {
        // NB: We cannot check 'stopping' here because we could end up bailing in a partially
        // quiesced state that will cause the quiesced threads to never wake up.
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            // Common case
            return false;
        }

        // We need some sort of recovery, so quiesce all threads before starting that
        synchronized (codecRecoveryMonitor) {
            if (choreographerHandlerThread == null) {
                // If we have no choreographer thread, we can just mark that as quiesced right now.
                codecRecoveryThreadQuiescedFlags |= CR_FLAG_CHOREOGRAPHER;
            }

            codecRecoveryThreadQuiescedFlags |= quiescenceFlag;

            // This is the final thread to quiesce, so let's perform the codec recovery now.
            if (codecRecoveryThreadQuiescedFlags == CR_FLAG_ALL) {
                if (upscaler != null) {
                    // A flush can strand frames in the texture queue. Restart onto direct output,
                    // or onto a fresh upscaler for a packed stream, which has no direct output.
                    if (packing == null) upscalingPolicy.fail(UpscalingPolicy.Reason.GPU_ERROR);
                    codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART);
                }
                // Input and output buffers are invalidated by stop() and reset().
                nextInputBuffer = null;
                nextInputBufferIndex = -1;
                synchronized (outputBufferQueue) {
                    outputBufferQueue.clear();
                }

                // A resolution change restarts the codec at the new size
                applyPendingResize();

                // If we just need a flush, do so now with all threads quiesced.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_FLUSH) {
                    LimeLog.warning("Flushing decoder");
                    try {
                        videoDecoder.flush();
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the restart, let's use a bigger hammer
                        // and try a reset instead.
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESTART);
                    }
                }

                // Recoveries in a row that bring no frame back off, then give the decoder up.
                if (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE && !backOffBeforeRecovery()) {
                    return true;
                }

                // We don't count flushes as codec recovery attempts
                if (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                    codecRecoveryAttempts++;
                    LimeLog.info("Codec recovery attempt: "+codecRecoveryAttempts);
                }

                // For "recoverable" exceptions, we can just stop, reconfigure, and restart.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESTART) {
                    LimeLog.warning("Trying to restart decoder after CodecException");
                    try {
                        videoDecoder.stop();
                        restartPackedUpscaler();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the restart, let's use a bigger hammer
                        // and try a reset instead.
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESET);
                    }
                }

                // For "non-recoverable" exceptions on L+, we can call reset() to recover
                // without having to recreate the entire decoder again.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    LimeLog.warning("Trying to reset decoder after CodecException");
                    try {
                        videoDecoder.reset();
                        restartPackedUpscaler();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the reset, we'll have to resort to
                        // releasing and recreating the decoder now.
                    }
                }

                // If we _still_ haven't managed to recover, go for the nuclear option and just
                // throw away the old decoder and reinitialize a new one from scratch.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    LimeLog.warning("Trying to recreate decoder after CodecException");
                    videoDecoder.release();

                    try {
                        int err = initializeDecoder(true);
                        if (err != 0) {
                            throw new IllegalStateException("Decoder reset failed: " + err);
                        }
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        // Not even a decoder set up from scratch works: end the stream.
                        e.printStackTrace();
                        failDecoder(decoderName() + " could not be set up again after it failed (" + e + ")", e);
                        return true;
                    }
                }

                resetEnginePacing();

                // Wake all quiesced threads and allow them to begin work again
                codecRecoveryThreadQuiescedFlags = 0;
                codecRecoveryMonitor.notifyAll();
            }
            else {
                // If we haven't quiesced all threads yet, wait to be signalled after recovery.
                // The final thread to be quiesced will handle the codec recovery.
                //
                // A finished recovery clears our flag, and that has to end the wait even if the type
                // is set again. A new recovery can be requested before we wake, and waiting for it
                // here would hang every codec thread, because our flag would never be set for it.
                while (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE
                        && (codecRecoveryThreadQuiescedFlags & quiescenceFlag) != 0) {
                    try {
                        LimeLog.info("Waiting to quiesce decoder threads: "+codecRecoveryThreadQuiescedFlags);
                        codecRecoveryMonitor.wait(1000);
                    } catch (InterruptedException e) {
                        e.printStackTrace();

                        // InterruptedException clears the thread's interrupt status. Since we can't
                        // handle that here, we will re-interrupt the thread to set the interrupt
                        // status back to true.
                        Thread.currentThread().interrupt();

                        break;
                    }
                }
            }
        }

        return true;
    }

    /** Why the decoder was given up, or null while it has not been. */
    public String getDecoderFailure() {
        return decoderFailure;
    }

    // The decoder cannot go on: recoveries keep failing, or it stopped taking input. Throwing here
    // crashed the app (a renderer thread) or froze the picture (the engine drops the exception),
    // so the stream ends and says what happened. Every thread then leaves the codec alone.
    // cause: the exception for the crash report, or null to report the reason itself.
    private void failDecoder(String reason, Exception cause) {
        synchronized (codecRecoveryMonitor) {
            if (decoderFailure != null) return;
            ActivityManager.MemoryInfo memory = lowMemory();
            if (memory != null) {
                reason += "; this device is low on memory (" + memory.availMem / (1024 * 1024) + " MB free)";
            }
            decoderFailure = reason;
            stopping = true;
            // Wake any thread waiting for a recovery that will not come.
            codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
            codecRecoveryThreadQuiescedFlags = 0;
            codecRecoveryMonitor.notifyAll();
        }
        LimeLog.severe("Decoder failed, ending the stream: " + reason);
        if (!reportedCrash) {
            reportedCrash = true;
            if (crashListener != null) {
                crashListener.notifyCrash(new RendererException(this, cause != null ? cause : new IllegalStateException(reason)));
            }
        }
        MoonBridge.bridgeClConnectionTerminated(MoonBridge.CLIENT_ERROR_DECODER);
    }

    private ActivityManager.MemoryInfo lowMemory() {
        ActivityManager am = context != null ? (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE) : null;
        if (am == null) return null;
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(memory);
        return memory.lowMemory ? memory : null;
    }

    private String decoderName() {
        String name = configuredCodecName;
        return name != null ? name : "The decoder";
    }

    // With every thread quiesced: waits before a recovery that follows others without a frame, or
    // gives the decoder up after too many (a decoder out of memory fails each reset at once).
    // False when the stream is ending instead; the quiesced threads have been woken then.
    private boolean backOffBeforeRecovery() {
        long delayMs = recoveryBackoff.beforeRecovery(numFramesOut);
        if (delayMs < 0) {
            failDecoder(decoderName() + " failed again after " + (recoveryBackoff.recoveriesWithoutFrame() - 1) +
                    " recoveries in a row without a frame at " + initialWidth + "x" + initialHeight +
                    " (out of memory, or no free decoder)", null);
            return false;
        }
        if (delayMs > 0) {
            LimeLog.warning("Decoder failed again without a frame; waiting " + delayMs + " ms before recovery " +
                    recoveryBackoff.recoveriesWithoutFrame());
            long deadlineNs = System.nanoTime() + delayMs * 1_000_000L;
            try {
                // wait() lets prepareForStop() in; it ends the recovery.
                for (long left = delayMs; left > 0 && !stopping; left = (deadlineNs - System.nanoTime()) / 1_000_000L) {
                    codecRecoveryMonitor.wait(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (stopping || Thread.currentThread().isInterrupted()) {
                codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                codecRecoveryThreadQuiescedFlags = 0;
                codecRecoveryMonitor.notifyAll();
                return false;
            }
        }
        return true;
    }

    // Returns true if the exception is transient
    private boolean handleDecoderException(IllegalStateException e) {
        // Eat decoder exceptions if we're in the process of stopping
        if (stopping) {
            return false;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && e instanceof CodecException) {
            CodecException codecExc = (CodecException) e;

            if (codecExc.isTransient()) {
                // We'll let transient exceptions go
                LimeLog.warning(codecExc.getDiagnosticInfo());
                return true;
            }

            LimeLog.severe(codecExc.getDiagnosticInfo());

            // We can attempt a recovery or reset at this stage to try to start decoding again
            if (codecRecoveryAttempts < CR_MAX_TRIES) {
                // If the exception is non-recoverable or we already require a reset, perform a reset.
                // If we have no prior unrecoverable failure, we will try a restart instead.
                if (codecExc.isRecoverable()) {
                    if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
                        LimeLog.info("Decoder requires restart for recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART)) {
                        LimeLog.info("Decoder flush promoted to restart for recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET && codecRecoveryType.get() != CR_RECOVERY_TYPE_RESTART) {
                        throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                    }
                }
                else if (!codecExc.isRecoverable()) {
                    if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder requires reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder flush promoted to reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_RESTART, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder restart promoted to reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET) {
                        throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                    }
                }

                // The recovery will take place when all threads reach doCodecRecoveryIfRequired().
                return false;
            }
        }
        else {
            // IllegalStateException was primarily used prior to the introduction of CodecException.
            // Recovery from this requires a full decoder reset.
            //
            // NB: CodecException is an IllegalStateException, so we must check for it first.
            if (codecRecoveryAttempts < CR_MAX_TRIES) {
                if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder requires reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder flush promoted to reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_RESTART, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder restart promoted to reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET) {
                    throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                }

                return false;
            }
        }

        // Only throw if we're not in the middle of codec recovery
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            //
            // There seems to be a race condition with decoder/surface teardown causing some
            // decoders to to throw IllegalStateExceptions even before 'stopping' is set.
            // To workaround this while allowing real exceptions to propagate, we will eat the
            // first exception. If we are still receiving exceptions 3 seconds later, we will
            // throw the original exception again.
            //
            if (initialException != null) {
                // This isn't the first time we've had an exception processing video
                if (SystemClock.uptimeMillis() - initialExceptionTimestamp >= EXCEPTION_REPORT_DELAY_MS) {
                    // It's been over 3 seconds and we're still getting exceptions: end the stream.
                    // Throwing crashed the app here, as the codec may be released by now.
                    Exception first = (Exception) initialException.getCause();
                    failDecoder(decoderName() + " kept failing after " + codecRecoveryAttempts + " recoveries (" +
                            first + ")", first);
                }
            }
            else {
                // This is the first exception we've hit
                initialException = new RendererException(this, e);
                initialExceptionTimestamp = SystemClock.uptimeMillis();
            }
        }

        // Not transient
        return false;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        // Do nothing if we're stopping
        if (stopping) {
            return;
        }

        // Learn the display cadence from the callbacks we already get
        vsyncTargeter.noteVsync(frameTimeNanos);

        // The pacing engine presents from the renderer thread: this callback only tracks the display
        VsyncPacer pacer = enginePacer;
        if (pacer != null && upscaler == null) {
            pacer.onVsync(frameTimeNanos, engineAppVsyncOffsetNs);
            doCodecRecoveryIfRequired(CR_FLAG_CHOREOGRAPHER);
            postVsyncCallback();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            frameTimeNanos -= activity.getWindowManager().getDefaultDisplay().getAppVsyncOffsetNanos();
        }

        // Don't render unless a new frame is due. This prevents microstutter when streaming
        // at a frame rate that doesn't match the display (such as 60 FPS on 120 Hz).
        long actualFrameTimeDeltaNs = frameTimeNanos - lastRenderedFrameTimeNanos;
        long expectedFrameTimeDeltaNs = 800000000 / refreshRate; // within 80% of the next frame
        if (actualFrameTimeDeltaNs >= expectedFrameTimeDeltaNs) {
            // Render up to one frame when in frame pacing mode.
            //
            // NB: Since the queue limit is 2, we won't starve the decoder of output buffers
            // by holding onto them for too long. This also ensures we will have that 1 extra
            // frame of buffer to smooth over network/rendering jitter.
            Integer nextOutputBuffer;
            java.util.ArrayList<Integer> staleOutputBuffers = null;
            synchronized (outputBufferQueue) {
                nextOutputBuffer = outputBufferQueue.poll();
                if (preferLowerDelays) {
                    // "Prefer lower delays": show the newest decoded frame and drop any older ones
                    // queued in front of it, giving up Balanced's extra frame of buffering for latency.
                    Integer newerOutputBuffer;
                    while (nextOutputBuffer != null && (newerOutputBuffer = outputBufferQueue.poll()) != null) {
                        if (staleOutputBuffers == null) {
                            staleOutputBuffers = new java.util.ArrayList<>();
                        }
                        staleOutputBuffers.add(nextOutputBuffer);
                        nextOutputBuffer = newerOutputBuffer;
                    }
                }
            }
            if (staleOutputBuffers != null) {
                for (Integer stale : staleOutputBuffers) {
                    try {
                        videoDecoder.releaseOutputBuffer(stale, false);
                    } catch (IllegalStateException ignored) {
                        // The release of the newest one below will surface a codec failure
                    }
                }
            }
            if (nextOutputBuffer != null) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        if (preferLowerDelays) {
                            // ULL: present at next VSYNC (no scheduling)
                            releaseWithPolicy(nextOutputBuffer, System.nanoTime());} else {
                            // Smooth/Balanced: keep timestamp scheduling
                            releaseOutputFrame(nextOutputBuffer, frameTimeNanos);
                        }

                    }
                    else {
                        if (android.os.Build.VERSION.SDK_INT >= 21) {
                            long __ts = System.nanoTime();
                            releaseWithPolicy(nextOutputBuffer, System.nanoTime());} else {
                            if (android.os.Build.VERSION.SDK_INT >= 21) {
                                long __ts = System.nanoTime();
                                releaseWithPolicy(nextOutputBuffer, frameTimeNanos);} else {
                                releaseWithPolicy(nextOutputBuffer, frameTimeNanos);}
                        }
                    }

                    lastRenderedFrameTimeNanos = frameTimeNanos;
                    activeWindowVideoStats.totalFramesRendered++;
                } catch (IllegalStateException ignored) {
                    try {
                        // Try to avoid leaking the output buffer by releasing it without rendering
                        videoDecoder.releaseOutputBuffer(nextOutputBuffer, false);
                    } catch (IllegalStateException e) {
                        // This will leak nextOutputBuffer, but there's really nothing else we can do
                        e.printStackTrace();
                        handleDecoderException(e);
                    }
                }
            }
        }

        // Attempt codec recovery even if we have nothing to render right now. Recovery can still
        // be required even if the codec died before giving any output.
        doCodecRecoveryIfRequired(CR_FLAG_CHOREOGRAPHER);

        // Request another callback for next frame
        postVsyncCallback();
    }

    /**
     * Android 13 and newer: the vsync with SurfaceFlinger's own timeline for it, which the pacing
     * engine takes the grid and the latch deadline from instead of the display's fixed values.
     */
    private void onFrameTimeline(long frameTimeNanos, long expectedPresentNs, long deadlineNs) {
        if (stopping) {
            return;
        }
        VsyncPacer pacer = enginePacer;
        if (pacer == null || upscaler != null) {
            doFrame(frameTimeNanos);
            return;
        }
        vsyncTargeter.noteVsync(frameTimeNanos);
        pacer.onFrameTimeline(frameTimeNanos, expectedPresentNs, deadlineNs, engineAppVsyncOffsetNs);
        doCodecRecoveryIfRequired(CR_FLAG_CHOREOGRAPHER);
        postVsyncCallback();
    }

    /** Asks for the next vsync, with its frame timeline on Android 13 and newer. Choreographer thread only. */
    private void postVsyncCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && enginePacer != null) {
            if (frameTimelineCallback == null) {
                frameTimelineCallback = FrameTimelineCallback.create(this);
            }
            FrameTimelineCallback.post(frameTimelineCallback);
        } else {
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    /** Cancels the vsync request. Choreographer thread only. */
    private void removeVsyncCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && frameTimelineCallback != null) {
            FrameTimelineCallback.remove(frameTimelineCallback);
        }
        Choreographer.getInstance().removeFrameCallback(this);
    }

    /** Android 13's vsync callback, kept apart so older versions never load its types. */
    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private static final class FrameTimelineCallback implements Choreographer.VsyncCallback {
        private final MediaCodecDecoderRenderer renderer;

        private FrameTimelineCallback(MediaCodecDecoderRenderer renderer) {
            this.renderer = renderer;
        }

        static Object create(MediaCodecDecoderRenderer renderer) {
            return new FrameTimelineCallback(renderer);
        }

        static void post(Object callback) {
            Choreographer.getInstance().postVsyncCallback((FrameTimelineCallback) callback);
        }

        static void remove(Object callback) {
            Choreographer.getInstance().removeVsyncCallback((FrameTimelineCallback) callback);
        }

        @Override
        public void onVsync(Choreographer.FrameData data) {
            Choreographer.FrameTimeline timeline = data.getPreferredFrameTimeline();
            renderer.onFrameTimeline(data.getFrameTimeNanos(), timeline.getExpectedPresentationTimeNanos(),
                    timeline.getDeadlineNanos());
        }
    }

    /**
     * One step of host-clock pacing: hand the next decoded frame to SurfaceFlinger with the time
     * it should appear at (its RTP time + learned delay), so the panel shows frames at the game's
     * cadence rather than whenever each one finished arriving and decoding.
     */
    private void renderVrrPaced(VrrPacing pacing, BufferInfo info) {
        try {
            int outIndex = videoDecoder.dequeueOutputBuffer(info, getOutputDequeueTimeoutUs());
            if (outIndex >= 0) {
                benchmarkDequeued(outIndex);
                notePtsForBuffer(outIndex, info.presentationTimeUs);
                numFramesOut++;
                long nowNs = System.nanoTime();
                Long rtpNs;
                synchronized (rtpNsByPtsUs) {
                    rtpNs = rtpNsByPtsUs.get(info.presentationTimeUs);
                    while (rtpNsByPtsUs.size() > 0 && rtpNsByPtsUs.keyAt(0) <= info.presentationTimeUs) {
                        rtpNsByPtsUs.removeAt(0);
                    }
                }

                long targetNs = rtpNs != null ? pacing.targetFor(rtpNs, nowNs) : nowNs;
                if (rtpNs != null && pacing.shouldDrop(targetNs, nowNs)) {
                    videoDecoder.releaseOutputBuffer(outIndex, false);
                } else {
                    // A target already behind us means "as soon as possible"
                    releaseOutputFrame(outIndex, Math.max(targetNs, nowNs));
                    activeWindowVideoStats.totalFramesRendered++;
                }
                updateDecodeLatencyStats(info.presentationTimeUs);

                PerformanceBoostManager boost = perfBoostManager;
                if (boost != null) {
                    boost.reportActualWorkDuration(System.nanoTime() - nowNs);
                }
            }
            else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                LimeLog.info("Output format changed");
                outputFormat = videoDecoder.getOutputFormat();
                LimeLog.info("New output format: " + outputFormat);
                checkUpscalingOutputFormat();
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
        } finally {
            checkUpscaling();
            doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
        }
    }

    /**
     * One step of the vsync timeline pacing engine: takes the next decoded output and hands it to
     * SurfaceFlinger at the time the engine gives it. Lowest latency shows the newest output ready
     * at once; Smoothest shows every frame in order, each at its turn, and only catches up past a
     * frame that has waited far too long or a queue that sustained residency says is behind.
     */
    private void renderEnginePaced(VsyncPacer pacer, BufferInfo info) {
        try {
            int outIndex = videoDecoder.dequeueOutputBuffer(info, getOutputDequeueTimeoutUs());
            if (outIndex >= 0) {
                final long workStartNs = System.nanoTime();
                final boolean smoothest = pacer.isSmoothest();
                final int fpsMilliHz = targetFps * 1000;
                long ptsUs = info.presentationTimeUs;
                benchmarkDequeued(outIndex);
                notePtsForBuffer(outIndex, ptsUs);
                numFramesOut++;

                if (cadenceGuard.consumePendingFlush()) {
                    pacer.onCodecReset();
                }

                int lastIndex = outIndex;
                int drained = 0;
                // Whatever is still queued behind this output is older than a newer one; each mode
                // decides whether that is worth skipping
                while (!stopping && codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE
                        && FramePacingPolicy.hasOutputDrainTimeRemaining(System.nanoTime() - workStartNs, fpsMilliHz)
                        && FramePacingPolicy.shouldDrainOutput(!smoothest, enqueueNsOf(ptsUs),
                                System.nanoTime(), fpsMilliHz, drained)) {
                    int newer = videoDecoder.dequeueOutputBuffer(info, 0);
                    if (newer == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        engineOutputFormatChanged();
                        break;
                    }
                    if (newer < 0) {
                        break;
                    }
                    videoDecoder.releaseOutputBuffer(lastIndex, false);
                    lastIndex = newer;
                    ptsUs = info.presentationTimeUs;
                    benchmarkDequeued(lastIndex);
                    notePtsForBuffer(lastIndex, ptsUs);
                    numFramesOut++;
                    drained++;
                }

                long nowNs = System.nanoTime();
                if (smoothest && drained == 0) {
                    // On a refresh that is no whole multiple of the stream's rate, sustained
                    // residency is bled one frame at a time. A frame is behind this one if more
                    // went in than came out, less the one still in the decoder.
                    long enqueueNs = enqueueNsOf(ptsUs);
                    PacingCadenceGuard.Action action = cadenceGuard.evaluateResidency(
                            enqueueNs > 0 ? nowNs - enqueueNs : 0, FramePacingPolicy.frameIntervalNs(fpsMilliHz),
                            pacer.intervalNs(), Math.max(0, numFramesIn - numFramesOut - 1), true);
                    if (action == PacingCadenceGuard.Action.FLUSH_STALE_CADENCE) {
                        pacer.onCodecReset();
                    } else if (action == PacingCadenceGuard.Action.TRIM_ONE_FRAME) {
                        videoDecoder.releaseOutputBuffer(lastIndex, false);
                        return;
                    }
                }

                long displayAtNs = pacer.displayNs(nowNs);
                if (displayAtNs == 0L && upscaler == null) {
                    // No grid to aim at: release as ever. Not a zero timestamp, which some
                    // decoders take for an epoch-0 time and then report no render events.
                    videoDecoder.releaseOutputBuffer(lastIndex, true);
                    benchmarkPresented(lastIndex, nowNs);
                } else {
                    releaseOutputFrame(lastIndex, displayAtNs == 0L ? nowNs : displayAtNs);
                }
                activeWindowVideoStats.totalFramesRendered++;
                updateDecodeLatencyStats(ptsUs);

                PerformanceBoostManager boost = perfBoostManager;
                if (boost != null) {
                    boost.reportActualWorkDuration(System.nanoTime() - workStartNs);
                }
            }
            else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                engineOutputFormatChanged();
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
        } finally {
            checkUpscaling();
            doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
        }
    }

    private void engineOutputFormatChanged() {
        LimeLog.info("Output format changed");
        outputFormat = videoDecoder.getOutputFormat();
        LimeLog.info("New output format: " + outputFormat);
        checkUpscalingOutputFormat();
    }

    // When the frame with this PTS went into the decoder, 0 when it is not known (or was pruned)
    private long enqueueNsOf(long ptsUs) {
        synchronized (enqueueNsByPtsUs) {
            Long enqueueNs = enqueueNsByPtsUs.get(ptsUs);
            return enqueueNs != null ? enqueueNs : 0L;
        }
    }

    private void startChoreographerThread() {
        final boolean engine = enginePacer != null;
        if (!engine && (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED || vrrPacing != null)) {
            // Not using Choreographer in this pacing mode
            return;
        }

        // We use a separate thread to avoid any main thread delays from delaying rendering
        choreographerHandlerThread = new HandlerThread("Video - Choreographer", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        choreographerHandlerThread.start();

        // Start the frame callbacks
        final Handler handler = new Handler(choreographerHandlerThread.getLooper());
        choreographerHandler = handler;
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (engine) {
                    // The engine follows the display's mode changes as well as its vsync
                    engineDisplayListener = new DisplayManager.DisplayListener() {
                        @Override public void onDisplayAdded(int displayId) { }
                        @Override public void onDisplayRemoved(int displayId) { }
                        @Override public void onDisplayChanged(int displayId) {
                            if (activity.getWindowManager().getDefaultDisplay().getDisplayId() == displayId) {
                                updateEngineDisplayTiming();
                            }
                        }
                    };
                    ((DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE))
                            .registerDisplayListener(engineDisplayListener, handler);
                    updateEngineDisplayTiming();
                }
                postVsyncCallback();
            }
        });
    }

    private void startRendererThread()
    {
        rendererThread = new Thread() {
            @Override
            public void run() {
                // Boost thread priority to reduce decoding latency
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);

                boolean isC2Decoder = false;
                try {
                    String decName = videoDecoder.getName();
                    if (decName != null) {
                        isC2Decoder = decName.toLowerCase(java.util.Locale.US).startsWith("c2.");
                    }
                } catch (Throwable ignored) {}

                int    tryAgainStreak          = 0;

                // Tell the system the renderer thread's real per-frame load
                final PerformanceBoostManager boost = perfBoostManager;
                if (boost != null) {
                    boost.createHintSession(refreshRate);
                }

                BufferInfo info = new BufferInfo();
                long lastOutputNs = System.nanoTime();
                while (!stopping) {
                    final VrrPacing vrr = vrrPacing;
                    if (vrr != null) {
                        renderVrrPaced(vrr, info);
                        continue;
                    }
                    final VsyncPacer engine = enginePacer;
                    if (engine != null && upscaler == null) {
                        renderEnginePaced(engine, info);
                        continue;
                    }

                    // NB: no "latest-only" drain here. Draining every ready output buffer and
                    // presenting only the newest bypassed the pacing mode entirely, and turned any
                    // momentary hiccup into a self-sustaining ~50% frame loss: once two buffers were
                    // ready per pass it binned one every pass and never recovered. It also ran only
                    // when "prefer lower delays" was OFF. Frames go through the pacing mode below.


                    try {
                        // Try to output a frame
                        int outIndex = videoDecoder.dequeueOutputBuffer(info, getOutputDequeueTimeoutUs());

                        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            // reduced backoff 0–500 µs
                            tryAgainStreak++;
                            int backoffUs = (tryAgainStreak <= 2) ? 250 : 500;
                            outIndex = videoDecoder.dequeueOutputBuffer(info, backoffUs);
                        } else {
                            tryAgainStreak = 0;
                        }

                        if (outIndex >= 0) {
                            final long workStartNs = System.nanoTime();
                            // --- flags per gestire le statistiche in modo robusto ---
                            boolean statsUpdated = false;
                            boolean frameDropped = false;

                            long presentationTimeUs = info.presentationTimeUs;
                            int lastIndex = outIndex;
                            notePtsForBuffer(outIndex, presentationTimeUs);
                            benchmarkDequeued(outIndex);

                            numFramesOut++;

                            // Render the latest frame now if frame pacing isn't in balanced mode
                            if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
                                // Get the last output buffer in the queue. Only take what is ready now:
                                // waiting here for a buffer that isn't coming held every frame back by
                                // the dequeue timeout (2 ms) before it was presented.
                                while ((outIndex = videoDecoder.dequeueOutputBuffer(info, 0)) >= 0) {
                                    videoDecoder.releaseOutputBuffer(lastIndex, false);
                                    frameDropped = true; // we're discarding the oldest one

                                    numFramesOut++;
                                    lastIndex = outIndex;
                                    presentationTimeUs = info.presentationTimeUs;
                                    notePtsForBuffer(lastIndex, presentationTimeUs);
                                    benchmarkDequeued(lastIndex);
                                }

                                // NB: no frame age based drops here. They discarded the newest decoded
                                // frame and left an older one on screen, which added latency rather than
                                // removing it, and in Smoothness / Cap FPS nothing stopped them from
                                // dropping every frame once decode took about a frame period. Release the
                                // newest frame and let the PTS decide, as upstream Moonlight does.
                                if (prefs.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS ||
                                        prefs.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS) {
                                    // In max smoothness or cap FPS mode, we want to never drop frames
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                        // Use a PTS that will cause this frame to never be dropped
                                        releaseOutputFrame(lastIndex, 0);
                                    }
                                    else {
                                        videoDecoder.releaseOutputBuffer(lastIndex, true);
                                    }
                                }
                                else {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                        // Use a PTS that will cause this frame to be dropped if another comes in within
                                        // the same V-sync period. With "prefer lower delays" it is presented at the
                                        // next V-sync without scheduling.
                                        releaseWithPolicy(lastIndex, System.nanoTime());
                                    }
                                    else {
                                        videoDecoder.releaseOutputBuffer(lastIndex, true);
                                    }
                                }

                                // [STATS] update subito dopo il present
                                updateDecodeLatencyStats(presentationTimeUs);
                                statsUpdated = true;

                                activeWindowVideoStats.totalFramesRendered++;
                            }
                            else {
                                // For balanced frame pacing case, the Choreographer callback will handle rendering.
                                // We just put all frames into the output buffer queue and let it handle things.

                                // Discard the oldest buffer if we've exceeded our limit.
                                //
                                // NB: We have to do this on the producer side because the consumer may not
                                // run for a while (if there is a huge mismatch between stream FPS and display
                                // refresh rate).
                                //
                                // The check, the removal and the add are atomic with respect to the
                                // display thread's poll(), so it never sees a stale size or an empty
                                // queue while the replacement frame is not yet published.
                                Integer discardedIndex = null;
                                synchronized (outputBufferQueue) {
                                    if (outputBufferQueue.size() >= OUTPUT_BUFFER_QUEUE_LIMIT) {
                                        discardedIndex = outputBufferQueue.poll();
                                    }
                                    outputBufferQueue.add(lastIndex);
                                }
                                if (discardedIndex != null) {
                                    // Release outside the lock so a slow codec call can't block display
                                    videoDecoder.releaseOutputBuffer(discardedIndex, false);
                                    frameDropped = true;
                                }
                                // NB: in BALANCED non presentiamo qui; lasciamo il fallback stats sotto
                            }

                            // --- Fallback stats update ---
                            // If we didn't update the stats in-branch and the frame wasn't dropped,
                            if (!statsUpdated && !frameDropped) {
                                updateDecodeLatencyStats(presentationTimeUs);
                            }

                            if (boost != null) {
                                boost.reportActualWorkDuration(System.nanoTime() - workStartNs);
                            }

                        } else {
                            switch (outIndex) {
                                case MediaCodec.INFO_TRY_AGAIN_LATER:
                                    break;
                                case MediaCodec.INFO_OUTPUT_FORMAT_CHANGED:
                                    LimeLog.info("Output format changed");
                                    outputFormat = videoDecoder.getOutputFormat();
                                    LimeLog.info("New output format: " + outputFormat);
                                    checkUpscalingOutputFormat();
                                    break;
                                default:
                                    break;
                            }
                        }
                    } catch (IllegalStateException e) {
                        handleDecoderException(e);
                    } finally {
                        checkUpscaling();
                        doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
                    }
                }

                /* WATCHDOG_C2_SLEEP */
                try {
                    final long __nowNs = System.nanoTime();
                    if (__nowNs - lastOutputNs > 1_200_000_000L) { // ~1.2s without output → likely C2 sleep
                        LimeLog.warning("Decoder watchdog: no output >1.2s, flushing codec to recover...");
                        try {
                            videoDecoder.flush();
                        } catch (Throwable ignored) {}
                        try {
                            android.os.Bundle __poke = new android.os.Bundle();
                            __poke.putInt("priority", 0);
                            videoDecoder.setParameters(__poke);
                        } catch (Throwable ignored) {}
                        lastOutputNs = __nowNs;
                    }
                } catch (Throwable ignored) {}
            }
        };
        rendererThread.setName("Video - Renderer (MediaCodec)");
        rendererThread.setPriority(Thread.NORM_PRIORITY + 2);
        rendererThread.start();
    }
    private boolean fetchNextInputBuffer() {
        long startTime;
        boolean codecRecovered;

        if (nextInputBuffer != null) {
            // We already have an input buffer
            return true;
        }

        startTime = SystemClock.uptimeMillis();

        try {
            // If we don't have an input buffer index yet, fetch one now
            while (nextInputBufferIndex < 0 && !stopping) {
                nextInputBufferIndex = videoDecoder.dequeueInputBuffer(10000);
            }

            // Get the backing ByteBuffer for the input buffer index
            if (nextInputBufferIndex >= 0) {
                // Using the new getInputBuffer() API on Lollipop allows
                // the framework to do some performance optimizations for us
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    nextInputBuffer = videoDecoder.getInputBuffer(nextInputBufferIndex);
                    if (nextInputBuffer == null) {
                        // According to the Android docs, getInputBuffer() can return null "if the
                        // index is not a dequeued input buffer". I don't think this ever should
                        // happen but if it does, let's try to get a new input buffer next time.
                        nextInputBufferIndex = -1;
                    }
                }
                else {
                    nextInputBuffer = legacyInputBuffers[nextInputBufferIndex];

                    // Clear old input data pre-Lollipop
                    nextInputBuffer.clear();
                }
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        int deltaMs = (int)(SystemClock.uptimeMillis() - startTime);

        if (deltaMs >= 20) {
            LimeLog.warning("Dequeue input buffer ran long: " + deltaMs + " ms");
        }

        if (nextInputBuffer == null) {
            // We've been hung for 5 seconds and no other exception was reported,
            // so generate a decoder hung exception
            if (deltaMs >= 5000 && initialException == null) {
                // The engine drops an exception thrown here, which left the picture frozen.
                failDecoder(decoderName() + " took no input for " + deltaMs + " ms", new DecoderHungException(deltaMs));
            }

            return false;
        }

        return true;
    }

    @Override
    public void start() {
        if (pyroWave) {
            // The native renderer started its own thread in setup()
            startPyroWaveStatsThread();
            return;
        }
        if (perfBoostManager == null) {
            perfBoostManager = new PerformanceBoostManager(context);
            perfBoostManager.startThermalMonitoring(status ->
                    LimeLog.warning("Severe thermal throttling (status " + status
                            + "): the decoder may drop frames"));
        }
        startRendererThread();
        startChoreographerThread();
    }

    // !!! May be called even if setup()/start() fails !!!
    public void prepareForStop() {
        // Let the decoding code know to ignore codec exceptions now
        stopping = true;
        pendingResolutionFrame = null;
        pendingResize = null;

        if (pyroWave) {
            // Called from surfaceDestroyed(): the native renderer must stop presenting to the
            // Surface before it returns. Frames that still arrive are dropped natively.
            stopPyroWaveStatsThread();
            MoonBridge.pyroWaveStop();
            return;
        }

        // Halt the rendering thread
        if (rendererThread != null) {
            rendererThread.interrupt();
        }

        // Stop any active codec recovery operations
        if (decoderFailure != null || Looper.myLooper() == Looper.getMainLooper()) {
            // A reset holds the monitor inside MediaCodec: for seconds (the restart an HDR change
            // asks for, a big AV1 decoder's) or for good (one that hung). The UI must not wait for
            // it (ANR). Waiting threads look at the type again within a second, and stop() repeats
            // this with the wake-up on the shutdown worker.
            codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
        } else {
            synchronized (codecRecoveryMonitor) {
                codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                codecRecoveryMonitor.notifyAll();
            }
        }

        // Post a quit message to the Choreographer looper (if we have one)
        if (choreographerHandler != null) {
            choreographerHandler.post(new Runnable() {
                @Override
                public void run() {
                    // Don't allow any further messages to be queued
                    choreographerHandlerThread.quit();

                    DisplayManager.DisplayListener displayListener = engineDisplayListener;
                    if (displayListener != null) {
                        engineDisplayListener = null;
                        ((DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE))
                                .unregisterDisplayListener(displayListener);
                    }

                    // Deregister the frame callback (if registered)
                    removeVsyncCallback();
                }
            });
        }
    }

    @Override
    public void stop() {
        if (pyroWave) {
            // Usually stopped in prepareForStop() already; stopping twice is harmless
            stopping = true;
            stopPyroWaveStatsThread();
            MoonBridge.pyroWaveStop();
            return;
        }

        // May be called already, but we'll call it now to be safe
        prepareForStop();

        // Wait for the Choreographer looper to shut down (if we have one)
        if (choreographerHandlerThread != null) {
            try {
                choreographerHandlerThread.join();
            } catch (InterruptedException e) {
                e.printStackTrace();

                // InterruptedException clears the thread's interrupt status. Since we can't
                // handle that here, we will re-interrupt the thread to set the interrupt
                // status back to true.
                Thread.currentThread().interrupt();
            }
        }

        // Wait for the renderer thread to shut down
        try {
            rendererThread.join();
        } catch (InterruptedException e) {
            e.printStackTrace();

            // InterruptedException clears the thread's interrupt status. Since we can't
            // handle that here, we will re-interrupt the thread to set the interrupt
            // status back to true.
            Thread.currentThread().interrupt();
        }

        // The renderer thread is gone: release the hint session and the thermal listener
        PerformanceBoostManager boost = perfBoostManager;
        perfBoostManager = null;
        if (boost != null) {
            boost.close();
        }
    }

    @Override
    public void cleanup() {
        if (pyroWave) {
            // Stopped in stop() already; stopping twice is harmless
            MoonBridge.pyroWaveStop();
            return;
        }
        // Queued indices die with this stream; don't offer them to a late callback.
        synchronized (outputBufferQueue) {
            outputBufferQueue.clear();
        }

        // Reconnecting: keep the codec, and with it the last frame on the surface, for the next
        // connection. Its pending buffers belong to the dead stream, so flush them first. A codec
        // that renders into the upscaler cannot be kept: the upscaler goes with this connection.
        DecoderParking parking = decoderParking;
        if (parking != null && configuredCodecName != null && upscaler == null) {
            try {
                videoDecoder.flush();
                if (parking.park(videoDecoder, configuredCodecName, initialWidth, initialHeight, videoFormat,
                        renderTarget, configuredFormat, currentHdrMetadata)) {
                    videoDecoder = null;
                    return;
                }
            } catch (RuntimeException e) {
                LimeLog.warning("Decoder could not be kept for reconnect: " + e);
            }
        }

        videoDecoder.release();
        closeUpscaler();
    }

    @Override
    public void setHdrMode(boolean enabled, byte[] hdrMetadata) {
        if (pyroWave) {
            // Only 8-bit PyroWave is offered, which the host always sends in SDR
            return;
        }
        if (packing != null) {
            // The packed shader follows the host's flag: whether the codes in a 10-bit stream are
            // HDR10 or SDR. The decoder is never restarted for it, and it never sees the metadata.
            // An 8-bit packed stream ignores it.
            if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) == 0) return;
            currentHdrMode = enabled;
            currentHdrMetadata = enabled && hdrMetadata != null ? hdrMetadata.clone() : null;
            GlesUpscaler current = upscaler;
            if (current != null) {
                if (enabled && !packedHdrAvailable()) upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
                else current.setHdrMode(enabled, currentHdrMetadata);
            }
            return;
        }
        // HDR metadata is only supported in Android 7.0 and later, so don't bother
        // restarting the codec on anything earlier than that.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (enabled && upscaler != null) upscalingPolicy.fail(UpscalingPolicy.Reason.HDR);
            // Wait out any recovery in progress. It may already have read the old metadata, and it
            // clears the recovery type when it finishes, so a change made meanwhile would be lost.
            synchronized (codecRecoveryMonitor) {
                if (stopping) {
                    // The codec threads are exiting, so a new recovery could wait forever for them
                    return;
                }

                if (currentHdrMetadata != null && (!enabled || hdrMetadata == null)) {
                    currentHdrMetadata = null;
                }
                else if (enabled && hdrMetadata != null && !Arrays.equals(currentHdrMetadata, hdrMetadata)) {
                    currentHdrMetadata = hdrMetadata;
                }
                else {
                    // Nothing to do
                    return;
                }

                // If we reach this point, we need to restart the MediaCodec instance to
                // pick up the HDR metadata change. This will happen on the next input
                // or output buffer.

                // HACK: Reset codec recovery attempt counter, since this is an expected "recovery"
                codecRecoveryAttempts = 0;

                // Promote None/Flush to Restart and leave Reset alone
                if (!codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
                    codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART);
                }
            }
        }
    }

    private boolean queueNextInputBuffer(long timestampUs, int codecFlags) {
        boolean codecRecovered;

        try {
            videoDecoder.queueInputBuffer(nextInputBufferIndex,
                    0, nextInputBuffer.position(),
                    timestampUs, codecFlags);

            // Track enqueue time for this PTS
            synchronized (enqueueNsByPtsUs) {
                enqueueNsByPtsUs.put(timestampUs, System.nanoTime());
            }
            if (pendingCaptureStartNs > 0 && (codecFlags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                captureLatency.noteCapture(timestampUs, pendingCaptureStartNs);
            }
            pendingCaptureStartNs = 0;
            if (vrrPacing != null && pendingRtpNs >= 0 && (codecFlags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                synchronized (rtpNsByPtsUs) {
                    rtpNsByPtsUs.put(timestampUs, pendingRtpNs);
                }
                pendingRtpNs = -1;
            }

            // We need a new buffer now
            nextInputBufferIndex = -1;
            nextInputBuffer = null;
        } catch (IllegalStateException e) {
            if (handleDecoderException(e)) {
                // We encountered a transient error. In this case, just hold onto the buffer
                // (to avoid leaking it), clear it, and keep it for the next frame. We'll return
                // false to trigger an IDR frame to recover.
                nextInputBuffer.clear();
            }
            else {
                // We encountered a non-transient error. In this case, we will simply leak the
                // buffer because we cannot be sure we will ever succeed in queuing it.
                nextInputBufferIndex = -1;
                nextInputBuffer = null;
            }
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        // Fetch a new input buffer now while we have some time between frames
        // to have it ready immediately when the next frame arrives.
        //
        // We must propagate the return value here in order to properly handle
        // codec recovery happening in fetchNextInputBuffer(). If we don't, we'll
        // never get an IDR frame to complete the recovery process.
        return fetchNextInputBuffer();
    }

    private void doProfileSpecificSpsPatching(SeqParameterSet sps) {
        // Some devices benefit from setting constraint flags 4 & 5 to make this Constrained
        // High Profile which allows the decoder to assume there will be no B-frames and
        // reduce delay and buffering accordingly. Some devices (Marvell, Exynos 4) don't
        // like it so we only set them on devices that are confirmed to benefit from it.
        if (sps.profileIdc == 100 && constrainedHighProfile) {
            LimeLog.info("Setting constraint set flags for constrained high profile");
            sps.constraintSet4Flag = true;
            sps.constraintSet5Flag = true;
        }
        else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Force the constraints unset otherwise (some may be set by default)
            sps.constraintSet4Flag = false;
            sps.constraintSet5Flag = false;
        }
    }

    /**
     * Hands one stats window to the listener, and keeps the best window for the perf log. Shared
     * by the MediaCodec path and the PyroWave one, which measure the same things in different
     * places.
     *
     * The listener gets the numbers alone: every surface that shows them (the stream HUD, the
     * companion panel) lays them out itself. Only the perf log still wants them as prose, so the
     * text is built only while that setting is on.
     */
    private void publishPerfStats(String decoder, float totalFps, float receivedFps, float renderedFps,
                                  float netDropsPercent, int decoderDrops, float decodeTimeMs,
                                  boolean hasHostLatency,
                                  float minHostLatencyMs, float maxHostLatencyMs, float avgHostLatencyMs) {
        long rttInfo = MoonBridge.getEstimatedRttInfo();

        // Sampled once per window whoever reads it: reading it twice would advance
        // lastNetDataNum and halve the reported rate.
        float bandwidthKbps = sampleBandwidthKbps();

        if (perfStatsRequested) {
            PerfStats perfStats = new PerfStats(
                    initialWidth, initialHeight, decoder,
                    totalFps, receivedFps, renderedFps,
                    netDropsPercent, decoderDrops,
                    bandwidthKbps,
                    (int)(rttInfo >> 32), (int)rttInfo, decodeTimeMs,
                    hasHostLatency, minHostLatencyMs, maxHostLatencyMs, avgHostLatencyMs);
            // The PyroWave renderer never submits through Java, so it has no figure to show
            if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_PYROWAVE) == 0 && MoonBridge.isCaptureTimingEnabled()) {
                perfStats.withCaptureLatency(captureLatency.snapshot(System.nanoTime(),
                        MoonBridge.getCaptureClockUncertaintyUs()));
            }
            perfListener.onPerfUpdate(perfStats);
        }

        if (!prefs.enablePerfLogging) {
            return;
        }
        // Best latency is only met at requested highest fps, rest can be ignored
        boolean targetFpsMatched = ((int) totalFps == (int) prefs.fps);
        if (minDecodeTime > decodeTimeMs && targetFpsMatched) {
            minDecodeTime = decodeTimeMs;
            minDecodeTimeFullLog = formatPerfLog(decoder, totalFps, receivedFps, renderedFps,
                    netDropsPercent, decodeTimeMs, bandwidthKbps, rttInfo, hasHostLatency,
                    minHostLatencyMs, maxHostLatencyMs, avgHostLatencyMs);
        }
    }

    /**
     * Counts gap frames that never reached this renderer. When the engine's decode queue overflowed
     * since the last gap (decoderOverflowed), the whole gap is the overflow's: the overflowing frame
     * and the frames dropped until the key frame it asked for. Those are decoder drops, this device's,
     * and stay out of framesLost, which the loss figure and the bitrate logic read as network loss.
     */
    static void recordFrameGap(VideoStats window, int gap, boolean decoderOverflowed) {
        window.totalFrames += gap;
        if (decoderOverflowed) {
            window.decoderDrops += gap;
        } else {
            window.framesLost += gap;
            window.frameLossEvents++;
        }
    }

    /** One stats window as the prose the perf log stores alongside its best decode time. */
    private String formatPerfLog(String decoder, float totalFps, float receivedFps, float renderedFps,
                                 float netDropsPercent, float decodeTimeMs, float bandwidthKbps,
                                 long rttInfo, boolean hasHostLatency,
                                 float minHostLatencyMs, float maxHostLatencyMs, float avgHostLatencyMs) {
        StringBuilder sb = new StringBuilder();
        sb.append(context.getString(R.string.perf_overlay_streamdetails,
                packing != null ? packing.width + "x" + packing.height : initialWidth + "x" + initialHeight, totalFps));
        if (Stereo3DRenderer.isActive) {
            sb.append('\n');
            sb.append(" ");
            sb.append(context.getString(R.string.perf_overlay_ai_fps));
            sb.append(" ");
            sb.append(Stereo3DRenderer.threeDFps);
            sb.append(" ");
            sb.append(context.getString(R.string.perf_overlay_ai_delegate));
            sb.append(" ");
            sb.append(Stereo3DRenderer.renderer);
            sb.append(" ");
            sb.append(context.getString(R.string.perf_overlay_drawdelay, Stereo3DRenderer.drawDelay));
        }
        sb.append('\n');
        sb.append(context.getString(R.string.perf_overlay_decoder, decoder)).append('\n');
        sb.append(context.getString(R.string.perf_overlay_incomingfps, receivedFps)).append('\n');
        sb.append(context.getString(R.string.perf_overlay_renderingfps, renderedFps)).append('\n');
        sb.append(context.getString(R.string.perf_overlay_netdrops,
                netDropsPercent)).append('\n');
        if (bandwidthKbps != PerfStats.BANDWIDTH_UNAVAILABLE) {
            sb.append(context.getString(R.string.perf_overlay_lite_bandwidth) + ": ");
            if (bandwidthKbps >= 1000) {
                sb.append(String.format("%.2f", bandwidthKbps / 1024f) + "M/s\n");
            } else {
                sb.append(String.format("%.2f", bandwidthKbps) + "K/s\n");
            }
        }
        sb.append(context.getString(R.string.perf_overlay_netlatency,
                (int)(rttInfo >> 32), (int)rttInfo)).append('\n');
        if (hasHostLatency) {
            sb.append(context.getString(R.string.perf_overlay_hostprocessinglatency,
                    minHostLatencyMs, maxHostLatencyMs, avgHostLatencyMs)).append('\n');
        }
        sb.append(context.getString(R.string.perf_overlay_dectime, decodeTimeMs));
        String upscaling = upscalingStats();
        if (!upscaling.isEmpty()) sb.append('\n').append(upscaling);
        String warp = frameWarpStats();
        if (warp != null) sb.append('\n').append(warp);
        return sb.toString();
    }

    /**
     * Once a second, the PyroWave renderer's stats in the same overlay as a MediaCodec stream's.
     * The native renderer counts frames as they arrive and are presented, and times PyroWave's
     * own GPU passes: their sum is the decode time.
     */
    private void startPyroWaveStatsThread() {
        pyroWaveStatsThread = new Thread(() -> {
            double[] window = new double[MoonBridge.PYROWAVE_STATS_COUNT];
            long windowStart = SystemClock.uptimeMillis();
            // The first call only starts a window
            MoonBridge.pyroWaveTakeStats(window);
            while (!stopping && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                String gpu = MoonBridge.pyroWaveTakeStats(window);
                long now = SystemClock.uptimeMillis();
                float seconds = Math.max(now - windowStart, 1) / 1000f;
                windowStart = now;
                if (gpu == null || stopping || !(perfStatsRequested || prefs.enablePerfLogging)) {
                    continue;
                }

                double received = window[MoonBridge.PYROWAVE_STATS_RECEIVED];
                double lost = window[MoonBridge.PYROWAVE_STATS_LOST];
                double total = received + lost;
                // Frames that arrived too damaged to decode were lost to the network as much as
                // the ones that never arrived
                double networkDrops = lost + window[MoonBridge.PYROWAVE_STATS_DROPPED];
                double hostFrames = window[MoonBridge.PYROWAVE_STATS_HOST_LATENCY_FRAMES];
                boolean hasHostLatency = hostFrames > 0;
                double gpuMs = window[MoonBridge.PYROWAVE_STATS_GPU_DECODE_MS];
                publishPerfStats("PyroWave (Vulkan, " + gpu + ")",
                        (float) (total / seconds),
                        (float) (received / seconds),
                        (float) (window[MoonBridge.PYROWAVE_STATS_PRESENTED] / seconds),
                        total > 0 ? (float) (networkDrops / total * 100) : 0, 0,
                        gpuMs > 0 ? (float) gpuMs : 0,
                        hasHostLatency,
                        hasHostLatency ? (float) window[MoonBridge.PYROWAVE_STATS_HOST_LATENCY_MIN] / 10 : 0,
                        hasHostLatency ? (float) window[MoonBridge.PYROWAVE_STATS_HOST_LATENCY_MAX] / 10 : 0,
                        hasHostLatency ? (float) (window[MoonBridge.PYROWAVE_STATS_HOST_LATENCY_TOTAL] / 10 / hostFrames) : 0);
            }
        }, "PyroWave stats");
        pyroWaveStatsThread.setDaemon(true);
        pyroWaveStatsThread.start();
    }

    private void stopPyroWaveStatsThread() {
        Thread thread = pyroWaveStatsThread;
        pyroWaveStatsThread = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** Starts or stops feeding the adaptive bitrate controller; null stops. */
    public void setBitrateSampleListener(AdaptiveBitrateController.SampleListener listener) {
        this.bitrateSampleListener = listener;
    }

    /** Stops or resumes the once-a-second {@link PerfOverlayListener#onPerfUpdate} callbacks. */
    public void setPerfStatsRequested(boolean requested) {
        this.perfStatsRequested = requested;
    }

    /**
     * Traffic since the previous call, in KB/s. Advances {@code lastNetDataNum}, so it must be
     * called exactly once per stats window.
     *
     * @return {@link PerfStats#BANDWIDTH_UNAVAILABLE} where TrafficStats is unsupported, and on
     *         the first sample, which has no predecessor to subtract.
     */
    private float sampleBandwidthKbps() {
        if (TrafficStatsHelper.getPackageRxBytes(Process.myUid()) == TrafficStats.UNSUPPORTED) {
            return PerfStats.BANDWIDTH_UNAVAILABLE;
        }

        long netData = TrafficStatsHelper.getPackageRxBytes(Process.myUid())
                + TrafficStatsHelper.getPackageTxBytes(Process.myUid());
        long previous = lastNetDataNum;
        long previousUptimeMs = lastNetDataUptimeMs;
        long nowMs = SystemClock.uptimeMillis();
        lastNetDataNum = netData;
        lastNetDataUptimeMs = nowMs;

        if (previous == 0 || nowMs <= previousUptimeMs) {
            return PerfStats.BANDWIDTH_UNAVAILABLE;
        }
        return (netData - previous) / 1024f / ((nowMs - previousUptimeMs) / 1000f);
    }

    @SuppressWarnings("deprecation")
    @Override
    public int submitDecodeUnit(byte[] decodeUnitData, int decodeUnitLength, int decodeUnitType,
                                int frameNumber, int frameType, char frameHostProcessingLatency,
                                long receiveTimeUs, long enqueueTimeUs, long presentationTimeUs,
                                long captureStartUs) {
        if (stopping) {
            // Don't bother if we're stopping
            return MoonBridge.DR_OK;
        }

        // A resolution change is waiting for this thread: restart the codec now, before this unit
        // is taken, rather than in the middle of an IDR frame. Only the first unit of an IDR frame
        // can go on into the fresh codec; any other is of a frame the codec no longer has the
        // start of.
        if (pendingResize != null && doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD)
                && !startsIdrFrame(decodeUnitType, frameType)) {
            return MoonBridge.DR_NEED_IDR;
        }

        // The decode unit's presentation time is the host's RTP capture time. Parameter sets come
        // in their own calls ahead of the picture; only the picture counts. Arrival is the first
        // packet's receive time, already on the nanoTime clock.
        if (decodeUnitType == MoonBridge.BUFFER_TYPE_PICDATA) {
            pendingCaptureStartNs = captureStartUs > 0 ? captureStartUs * 1000L : 0;
        }
        VrrPacing vrr = vrrPacing;
        if (vrr != null && decodeUnitType == MoonBridge.BUFFER_TYPE_PICDATA) {
            pendingRtpNs = vrr.onArrival(presentationTimeUs, receiveTimeUs * 1000L);
        }

        if (lastFrameNumber == 0) {
            activeWindowVideoStats.measurementStartTimestamp = SystemClock.uptimeMillis();
            lastDecoderDrops = MoonBridge.getDecoderDrops();

            if (!VideoStats.isOnMonotonicClock(enqueueTimeUs, System.nanoTime() / 1000)) {
                LimeLog.severe("Decode unit timestamp " + enqueueTimeUs + " us is not on CLOCK_MONOTONIC; frame pacing will misjudge frame age");
            }
        } else if (frameNumber != lastFrameNumber && frameNumber != lastFrameNumber + 1) {
            // We can receive the same "frame" multiple times if it's an IDR frame.
            // In that case, each frame start NALU is submitted independently.
            long decoderDrops = MoonBridge.getDecoderDrops();
            recordFrameGap(activeWindowVideoStats, frameNumber - lastFrameNumber - 1, decoderDrops != lastDecoderDrops);
            lastDecoderDrops = decoderDrops;
        }

        // Reset CSD data for each IDR frame
        if (lastFrameNumber != frameNumber && frameType == MoonBridge.FRAME_TYPE_IDR) {
            vpsBuffers.clear();
            spsBuffers.clear();
            ppsBuffers.clear();
        }

        if (frameNumber != lastFrameNumber) {
            queueDelay.onFrame(receiveTimeUs, presentationTimeUs);
        }
        lastFrameNumber = frameNumber;

        // Flip stats windows roughly every second
        if (SystemClock.uptimeMillis() >= activeWindowVideoStats.measurementStartTimestamp + 1000) {
            if (perfStatsRequested || prefs.enablePerfLogging) {
                VideoStats lastTwo = new VideoStats();
                lastTwo.add(lastWindowVideoStats);
                lastTwo.add(activeWindowVideoStats);
                VideoStatsFps fps = lastTwo.getFps();
                String decoder;

                if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                    decoder = avcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
                    decoder = hevcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
                    decoder = av1Decoder.getName();
                } else {
                    decoder = "(unknown)";
                }

                float decodeTimeMs = (float)lastTwo.decoderTimeMs / lastTwo.totalFramesReceived;
                boolean hasHostLatency = lastTwo.framesWithHostProcessingLatency > 0;
                publishPerfStats(decoder, fps.totalFps, fps.receivedFps, fps.renderedFps,
                        (float)lastTwo.framesLost / lastTwo.totalFrames * 100, fps.decoderDrops, decodeTimeMs,
                        hasHostLatency,
                        hasHostLatency ? (float)lastTwo.minHostProcessingLatency / 10 : 0,
                        hasHostLatency ? (float)lastTwo.maxHostProcessingLatency / 10 : 0,
                        hasHostLatency ? (float)lastTwo.totalHostProcessingLatency / 10 / lastTwo.framesWithHostProcessingLatency : 0);
            }
            // Taken every window so the tracker's minimums keep rolling, listener or not.
            float queueDelayMs = queueDelay.takeWindowMs();
            AdaptiveBitrateController.SampleListener sampleListener = bitrateSampleListener;
            if (sampleListener != null && activeWindowVideoStats.totalFrames > 0) {
                // The one second just ended, not the two the overlay averages over, so each sample
                // stands alone; the controller keeps its own two-second view of loss.
                VideoStats window = activeWindowVideoStats;
                sampleListener.onSample(new AdaptiveBitrateController.Sample(
                        (float) window.framesLost / window.totalFrames * 100,
                        (int) (MoonBridge.getEstimatedRttInfo() >> 32),
                        window.totalFramesReceived > 0
                                ? (float) window.decoderTimeMs / window.totalFramesReceived : 0,
                        queueDelayMs));
            }
            globalVideoStats.add(activeWindowVideoStats);
            publishBenchmarkStats();
            lastWindowVideoStats.copy(activeWindowVideoStats);
            activeWindowVideoStats.clear();
            activeWindowVideoStats.measurementStartTimestamp = SystemClock.uptimeMillis();
        }

        boolean csdSubmittedForThisFrame = false;

        // IDR frames require special handling for CSD buffer submission
        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            // H264 SPS
            if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS && (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                numSpsIn++;

                ByteBuffer spsBuf = ByteBuffer.wrap(decodeUnitData);
                int startSeqLen = decodeUnitData[2] == 0x01 ? 3 : 4;

                // Skip to the start of the NALU data
                spsBuf.position(startSeqLen + 1);

                // The H264Utils.readSPS function safely handles
                // Annex B NALUs (including NALUs with escape sequences)
                SeqParameterSet sps = H264Utils.readSPS(spsBuf);

                // Some decoders rely on H264 level to decide how many buffers are needed
                // Since we only need one frame buffered, we'll set the level as low as we can
                // for known resolution combinations. Reference frame invalidation may need
                // these, so leave them be for those decoders.
                if (!refFrameInvalidationActive && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    if (initialWidth <= 720 && initialHeight <= 480 && refreshRate <= 60) {
                        // Max 5 buffered frames at 720x480x60
                        LimeLog.info("Patching level_idc to 31");
                        sps.levelIdc = 31;
                    }
                    else if (initialWidth <= 1280 && initialHeight <= 720 && refreshRate <= 60) {
                        // Max 5 buffered frames at 1280x720x60
                        LimeLog.info("Patching level_idc to 32");
                        sps.levelIdc = 32;
                    }
                    else if (initialWidth <= 1920 && initialHeight <= 1080 && refreshRate <= 60) {
                        // Max 4 buffered frames at 1920x1080x64
                        LimeLog.info("Patching level_idc to 42");
                        sps.levelIdc = 42;
                    }
                    else {
                        // Leave the profile alone (currently 5.0)
                    }
                }

                // TI OMAP4 requires a reference frame count of 1 to decode successfully. Exynos 4
                // also requires this fixup.
                //
                // I'm doing this fixup for all devices because I haven't seen any devices that
                // this causes issues for. At worst, it seems to do nothing and at best it fixes
                // issues with video lag, hangs, and crashes.
                //
                // It does break reference frame invalidation, so we will not do that for decoders
                // where we've enabled reference frame invalidation.
                if (!refFrameInvalidationActive) {
                    LimeLog.info("Patching num_ref_frames in SPS");
                    sps.numRefFrames = 1;
                }

                // GFE 2.5.11 changed the SPS to add additional extensions. Some devices don't like these
                // so we remove them here on old devices unless these devices also support HEVC.
                // See getPreferredColorSpace() for further information.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O &&
                        sps.vuiParams != null &&
                        hevcDecoder == null &&
                        av1Decoder == null) {
                    sps.vuiParams.videoSignalTypePresentFlag = false;
                    sps.vuiParams.colourDescriptionPresentFlag = false;
                    sps.vuiParams.chromaLocInfoPresentFlag = false;
                }

                // Some older devices used to choke on a bitstream restrictions, so we won't provide them
                // unless explicitly whitelisted. For newer devices, leave the bitstream restrictions present.
                if (needsSpsBitstreamFixup || isExynos4 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // The SPS that comes in the current H264 bytestream doesn't set bitstream_restriction_flag
                    // or max_dec_frame_buffering which increases decoding latency on Tegra.

                    // If the encoder didn't include VUI parameters in the SPS, add them now
                    if (sps.vuiParams == null) {
                        LimeLog.info("Adding VUI parameters");
                        sps.vuiParams = new VUIParameters();
                    }

                    // GFE 2.5.11 started sending bitstream restrictions
                    if (sps.vuiParams.bitstreamRestriction == null) {
                        LimeLog.info("Adding bitstream restrictions");
                        sps.vuiParams.bitstreamRestriction = new VUIParameters.BitstreamRestriction();
                        sps.vuiParams.bitstreamRestriction.motionVectorsOverPicBoundariesFlag = true;
                        sps.vuiParams.bitstreamRestriction.maxBytesPerPicDenom = 2;
                        sps.vuiParams.bitstreamRestriction.maxBitsPerMbDenom = 1;
                        sps.vuiParams.bitstreamRestriction.log2MaxMvLengthHorizontal = 16;
                        sps.vuiParams.bitstreamRestriction.log2MaxMvLengthVertical = 16;
                        sps.vuiParams.bitstreamRestriction.numReorderFrames = 0;
                    }
                    else {
                        LimeLog.info("Patching bitstream restrictions");
                    }

                    // Some devices throw errors if maxDecFrameBuffering < numRefFrames
                    sps.vuiParams.bitstreamRestriction.maxDecFrameBuffering = sps.numRefFrames;

                    // These values are the defaults for the fields, but they are more aggressive
                    // than what GFE sends in 2.5.11, but it doesn't seem to cause picture problems.
                    // We'll leave these alone for "modern" devices just in case they care.
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        sps.vuiParams.bitstreamRestriction.maxBytesPerPicDenom = 2;
                        sps.vuiParams.bitstreamRestriction.maxBitsPerMbDenom = 1;
                    }

                    // log2_max_mv_length_horizontal and log2_max_mv_length_vertical are set to more
                    // conservative values by GFE 2.5.11. We'll let those values stand.
                }
                else if (sps.vuiParams != null) {
                    // Devices that didn't/couldn't get bitstream restrictions before GFE 2.5.11
                    // will continue to not receive them now
                    sps.vuiParams.bitstreamRestriction = null;
                }

                // If we need to hack this SPS to say we're baseline, do so now
                if (needsBaselineSpsHack) {
                    LimeLog.info("Hacking SPS to baseline");
                    sps.profileIdc = 66;
                    savedSps = sps;
                }

                // Patch the SPS constraint flags
                doProfileSpecificSpsPatching(sps);

                // The H264Utils.writeSPS function safely handles
                // Annex B NALUs (including NALUs with escape sequences)
                ByteBuffer escapedNalu = H264Utils.writeSPS(sps, decodeUnitLength);

                // Construct the patched SPS
                byte[] naluBuffer = new byte[startSeqLen + 1 + escapedNalu.limit()];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, startSeqLen + 1);
                escapedNalu.get(naluBuffer, startSeqLen + 1, escapedNalu.limit());

                // Batch this to submit together with other CSD per AOSP docs
                spsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_VPS) {
                numVpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                vpsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            // Only the HEVC SPS hits this path (H.264 is handled above)
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS) {
                numSpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                spsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_PPS) {
                numPpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                ppsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if ((videoFormat & (MoonBridge.VIDEO_FORMAT_MASK_H264 | MoonBridge.VIDEO_FORMAT_MASK_H265)) != 0) {
                // If this is the first CSD blob or we aren't supporting fused IDR frames, we will
                // submit the CSD blob in a separate input buffer for each IDR frame.
                if (!submittedCsd || !fusedIdrFrame) {
                    if (!fetchNextInputBuffer()) {
                        return MoonBridge.DR_NEED_IDR;
                    }

                    // Submit all CSD when we receive the first non-CSD blob in an IDR frame
                    for (byte[] vpsBuffer : vpsBuffers) {
                        nextInputBuffer.put(vpsBuffer);
                    }
                    for (byte[] spsBuffer : spsBuffers) {
                        nextInputBuffer.put(spsBuffer);
                    }
                    for (byte[] ppsBuffer : ppsBuffers) {
                        nextInputBuffer.put(ppsBuffer);
                    }

                    if (!queueNextInputBuffer(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                        return MoonBridge.DR_NEED_IDR;
                    }

                    // Remember that we already submitted CSD for this frame, so we don't do it
                    // again in the fused IDR case below.
                    csdSubmittedForThisFrame = true;

                    // Remember that we submitted CSD globally for this MediaCodec instance
                    submittedCsd = true;

                    if (needsBaselineSpsHack) {
                        needsBaselineSpsHack = false;

                        if (!replaySps()) {
                            return MoonBridge.DR_NEED_IDR;
                        }

                        LimeLog.info("SPS replay complete");
                    }
                }
            }
        }

        if (frameHostProcessingLatency != 0) {
            if (activeWindowVideoStats.minHostProcessingLatency != 0) {
                activeWindowVideoStats.minHostProcessingLatency = (char) Math.min(activeWindowVideoStats.minHostProcessingLatency, frameHostProcessingLatency);
            } else {
                activeWindowVideoStats.minHostProcessingLatency = frameHostProcessingLatency;
            }
            activeWindowVideoStats.framesWithHostProcessingLatency += 1;
        }
        activeWindowVideoStats.maxHostProcessingLatency = (char) Math.max(activeWindowVideoStats.maxHostProcessingLatency, frameHostProcessingLatency);
        activeWindowVideoStats.totalHostProcessingLatency += frameHostProcessingLatency;

        activeWindowVideoStats.totalFramesReceived++;
        activeWindowVideoStats.totalFrames++;

        if (!FRAME_RENDER_TIME_ONLY) {
            // Count time from first packet received to enqueue time as receive time
            // We will count DU queue time as part of decoding, because it is directly
            // caused by a slow decoder.
            activeWindowVideoStats.totalTimeMs += VideoStats.receiveTimeMs(receiveTimeUs, enqueueTimeUs);
        }
        synchronized (benchLock) {
            benchReceiveSumUs += Math.max(0, enqueueTimeUs - receiveTimeUs);
        }

        if (!fetchNextInputBuffer()) {
            return MoonBridge.DR_NEED_IDR;
        }

        int codecFlags = 0;

        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            codecFlags |= MediaCodec.BUFFER_FLAG_SYNC_FRAME;

            // If we are using fused IDR frames, submit the CSD with each IDR frame
            if (fusedIdrFrame && !csdSubmittedForThisFrame) {
                for (byte[] vpsBuffer : vpsBuffers) {
                    nextInputBuffer.put(vpsBuffer);
                }
                for (byte[] spsBuffer : spsBuffers) {
                    nextInputBuffer.put(spsBuffer);
                }
                for (byte[] ppsBuffer : ppsBuffers) {
                    nextInputBuffer.put(ppsBuffer);
                }
            }
        }

        // The JNI glue rebases enqueue times onto CLOCK_MONOTONIC, so the timestamp stays
        // comparable with System.nanoTime() in the frame pacing code.
        long timestampUs = enqueueTimeUs;
        if (timestampUs <= lastTimestampUs) {
            // We can't submit multiple buffers with the same timestamp
            // so bump it up by one before queuing
            timestampUs = lastTimestampUs + 1;
        }
        lastTimestampUs = timestampUs;

        numFramesIn++;

        // Frame Warp finds each picture's tag by its frame number, which comes back with this time
        if (frameWarp) frameWarpFrames.note(timestampUs, frameNumber);

        if (decodeUnitLength > nextInputBuffer.limit() - nextInputBuffer.position()) {
            IllegalArgumentException exception = new IllegalArgumentException(
                    "Decode unit length "+decodeUnitLength+" too large for input buffer "+nextInputBuffer.limit());
            failDecoder(decoderName() + " takes no frame this large: " + exception.getMessage(), exception);
            return MoonBridge.DR_NEED_IDR;
        }

        // Copy data from our buffer list into the input buffer
        nextInputBuffer.put(decodeUnitData, 0, decodeUnitLength);

        if (directHdr10Plus && decodeUnitType == MoonBridge.BUFFER_TYPE_PICDATA) {
            noteDirectHdr10Plus(decodeUnitData, decodeUnitLength);
        }

        if (!queueNextInputBuffer(timestampUs, codecFlags)) {
            return MoonBridge.DR_NEED_IDR;
        }

        return MoonBridge.DR_OK;
    }

    // Whether this decode unit is the first of an IDR frame: the VPS of HEVC, the SPS of H.264, the
    // frame itself for AV1, which carries its sequence header in-band
    private boolean startsIdrFrame(int decodeUnitType, int frameType) {
        if (frameType != MoonBridge.FRAME_TYPE_IDR) {
            return false;
        }
        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
            return decodeUnitType == MoonBridge.BUFFER_TYPE_VPS;
        }
        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
            return decodeUnitType == MoonBridge.BUFFER_TYPE_SPS;
        }
        return decodeUnitType == MoonBridge.BUFFER_TYPE_PICDATA;
    }

    private boolean replaySps() {
        if (!fetchNextInputBuffer()) {
            return false;
        }

        // Write the Annex B header
        nextInputBuffer.put(new byte[]{0x00, 0x00, 0x00, 0x01, 0x67});

        // Switch the H264 profile back to high
        savedSps.profileIdc = 100;

        // Patch the SPS constraint flags
        doProfileSpecificSpsPatching(savedSps);

        // The H264Utils.writeSPS function safely handles
        // Annex B NALUs (including NALUs with escape sequences)
        ByteBuffer escapedNalu = H264Utils.writeSPS(savedSps, 128);
        nextInputBuffer.put(escapedNalu);

        // No need for the SPS anymore
        savedSps = null;

        // Queue the new SPS
        return queueNextInputBuffer(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
    }

    @Override
    public int getCapabilities() {
        int capabilities = 0;

        // Request the optimal number of slices per frame for this decoder
        capabilities |= MoonBridge.CAPABILITY_SLICES_PER_FRAME(optimalSlicesPerFrame);

        // Enable reference frame invalidation on supported hardware
        if (refFrameInvalidationAvc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AVC;
        }
        if (refFrameInvalidationHevc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_HEVC;
        }
        if (refFrameInvalidationAv1) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AV1;
        }

        // Enable direct submit on supported hardware
        if (directSubmit) {
            capabilities |= MoonBridge.CAPABILITY_DIRECT_SUBMIT;
        }

        // Opt in to host-side Intra Refresh when the user asked for it
        if (prefs.intraRefresh) {
            capabilities |= MoonBridge.CAPABILITY_INTRA_REFRESH;
        }

        return capabilities;
    }

    public int getAverageEndToEndLatency() {
        if (globalVideoStats.totalFramesReceived == 0) {
            return 0;
        }
        return (int)(globalVideoStats.totalTimeMs / globalVideoStats.totalFramesReceived);
    }

    public int getAverageDecoderLatency() {
        if (globalVideoStats.totalFramesReceived == 0) {
            return 0;
        }
        return (int)(globalVideoStats.decoderTimeMs / globalVideoStats.totalFramesReceived);
    }

    public Boolean performanceWasTracked() {
        return minDecodeTime < Float.MAX_VALUE;
    }

    /** Frames received this session. Read at session end, once the receive thread is joined. */
    public int getTotalFramesReceived() {
        return globalVideoStats.totalFramesReceived;
    }

    /** Frames the host produced that never arrived, counted from gaps in the frame numbers. */
    public int getTotalFramesLost() {
        return globalVideoStats.framesLost;
    }

    @SuppressLint("DefaultLocale")
    public String getMinDecoderLatency() {
        return String.format("%1$.2f", minDecodeTime);
    }

    public String getMinDecoderLatencyFullLog() {
        return minDecodeTimeFullLog;
    }

    static class DecoderHungException extends RuntimeException {
        private int hangTimeMs;

        DecoderHungException(int hangTimeMs) {
            this.hangTimeMs = hangTimeMs;
        }

        public String toString() {
            String str = "";

            str += "Hang time: "+hangTimeMs+" ms"+ RendererException.DELIMITER;
            str += super.toString();

            return str;
        }
    }

    static class RendererException extends RuntimeException {
        private static final long serialVersionUID = 8985937536997012406L;
        protected static final String DELIMITER = BuildConfig.DEBUG ? "\n" : " | ";

        private String text;

        RendererException(MediaCodecDecoderRenderer renderer, Exception e) {
            this.text = generateText(renderer, e);
        }

        public String toString() {
            return text;
        }

        private String generateText(MediaCodecDecoderRenderer renderer, Exception originalException) {
            String str;

            if (renderer.numVpsIn == 0 && renderer.numSpsIn == 0 && renderer.numPpsIn == 0) {
                str = "PreSPSError";
            }
            else if (renderer.numSpsIn > 0 && renderer.numPpsIn == 0) {
                str = "PrePPSError";
            }
            else if (renderer.numPpsIn > 0 && renderer.numFramesIn == 0) {
                str = "PreIFrameError";
            }
            else if (renderer.numFramesIn > 0 && renderer.outputFormat == null) {
                str = "PreOutputConfigError";
            }
            else if (renderer.outputFormat != null && renderer.numFramesOut == 0) {
                str = "PreOutputError";
            }
            else if (renderer.numFramesOut <= renderer.refreshRate * 30) {
                str = "EarlyOutputError";
            }
            else {
                str = "ErrorWhileStreaming";
            }

            str += "Format: "+String.format("%x", renderer.videoFormat)+DELIMITER;
            str += "AVC Decoder: "+((renderer.avcDecoder != null) ? renderer.avcDecoder.getName():"(none)")+DELIMITER;
            str += "HEVC Decoder: "+((renderer.hevcDecoder != null) ? renderer.hevcDecoder.getName():"(none)")+DELIMITER;
            str += "AV1 Decoder: "+((renderer.av1Decoder != null) ? renderer.av1Decoder.getName():"(none)")+DELIMITER;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && renderer.avcDecoder != null) {
                Range<Integer> avcWidthRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getSupportedWidths();
                str += "AVC supported width range: "+avcWidthRange+DELIMITER;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        Range<Double> avcFpsRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                        str += "AVC achievable FPS range: "+avcFpsRange+DELIMITER;
                    } catch (IllegalArgumentException e) {
                        str += "AVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && renderer.hevcDecoder != null) {
                Range<Integer> hevcWidthRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getSupportedWidths();
                str += "HEVC supported width range: "+hevcWidthRange+DELIMITER;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        Range<Double> hevcFpsRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                        str += "HEVC achievable FPS range: " + hevcFpsRange + DELIMITER;
                    } catch (IllegalArgumentException e) {
                        str += "HEVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && renderer.av1Decoder != null) {
                Range<Integer> av1WidthRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getSupportedWidths();
                str += "AV1 supported width range: "+av1WidthRange+DELIMITER;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        Range<Double> av1FpsRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                        str += "AV1 achievable FPS range: " + av1FpsRange + DELIMITER;
                    } catch (IllegalArgumentException e) {
                        str += "AV1 achievable FPS range: UNSUPPORTED!"+DELIMITER;
                    }
                }
            }
            str += "Configured format: "+renderer.configuredFormat+DELIMITER;
            str += "Input format: "+renderer.inputFormat+DELIMITER;
            str += "Output format: "+renderer.outputFormat+DELIMITER;
            str += "Adaptive playback: "+renderer.adaptivePlayback+DELIMITER;
            str += "GL Renderer: "+renderer.glRenderer+DELIMITER;
            //str += "Build fingerprint: "+Build.FINGERPRINT+DELIMITER;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                str += "SOC: "+Build.SOC_MANUFACTURER+" - "+Build.SOC_MODEL+DELIMITER;
                str += "Performance class: "+Build.VERSION.MEDIA_PERFORMANCE_CLASS+DELIMITER;
                /*str += "Vendor params: ";
                List<String> params = renderer.videoDecoder.getSupportedVendorParameters();
                if (params.isEmpty()) {
                    str += "NONE";
                }
                else {
                    for (String param : params) {
                        str += param + " ";
                    }
                }
                str += DELIMITER;*/
            }
            str += "Consecutive crashes: "+renderer.consecutiveCrashCount+DELIMITER;
            str += "RFI active: "+renderer.refFrameInvalidationActive+DELIMITER;
            str += "Using modern SPS patching: "+(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)+DELIMITER;
            str += "Fused IDR frames: "+renderer.fusedIdrFrame+DELIMITER;
            str += "Video dimensions: "+renderer.initialWidth+"x"+renderer.initialHeight+DELIMITER;
            str += "FPS target: "+renderer.refreshRate+DELIMITER;
            str += "Bitrate: "+renderer.prefs.bitrate+" Kbps"+DELIMITER;
            str += "CSD stats: "+renderer.numVpsIn+", "+renderer.numSpsIn+", "+renderer.numPpsIn+DELIMITER;
            str += "Frames in-out: "+renderer.numFramesIn+", "+renderer.numFramesOut+DELIMITER;
            str += "Total frames received: "+renderer.globalVideoStats.totalFramesReceived+DELIMITER;
            str += "Total frames rendered: "+renderer.globalVideoStats.totalFramesRendered+DELIMITER;
            str += "Frame losses: "+renderer.globalVideoStats.framesLost+" in "+renderer.globalVideoStats.frameLossEvents+" loss events"+DELIMITER;
            str += "Average end-to-end client latency: "+renderer.getAverageEndToEndLatency()+"ms"+DELIMITER;
            str += "Average hardware decoder latency: "+renderer.getAverageDecoderLatency()+"ms"+DELIMITER;
            str += "Frame pacing mode: "+renderer.prefs.framePacing+DELIMITER;
            VsyncPacer pacingEngine = renderer.enginePacer;
            if (pacingEngine != null) {
                str += "Vsync timeline pacing: "+(pacingEngine.isSmoothest() ? "Smoothest" : "Lowest latency")+DELIMITER;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (originalException instanceof CodecException) {
                    CodecException ce = (CodecException) originalException;

                    str += "Diagnostic Info: "+ce.getDiagnosticInfo()+DELIMITER;
                    str += "Recoverable: "+ce.isRecoverable()+DELIMITER;
                    str += "Transient: "+ce.isTransient()+DELIMITER;

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        str += "Codec Error Code: "+ce.getErrorCode()+DELIMITER;
                    }
                }
            }

            str += originalException.toString();

            return str;
        }
    }




    private boolean isMTKDecoderName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.startsWith("c2.mtk") || n.startsWith("omx.mtk");
    }

}