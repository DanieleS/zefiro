package com.limelight.binding.video;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Choreographer;
import android.view.Surface;

import com.limelight.LimeLog;
import com.limelight.nvstream.jni.MoonBridge;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;

final class GlesUpscaler implements AutoCloseable, SurfaceTexture.OnFrameAvailableListener {
    private final HandlerThread thread = new HandlerThread("Video - Upscaling", Process.THREAD_PRIORITY_DISPLAY);
    private final Handler handler;
    private final UpscalingPolicy policy;
    private final UpscalingPolicy.Mode mode;
    private final Packed444 packing;
    private final boolean tenBit;
    private final boolean stretch;
    private boolean hdr;
    private byte[] hdrMetadata;
    private final UpscalingFrameQueue frames = new UpscalingFrameQueue();
    private final long[] frame = new long[4];
    private final float[] transform = new float[16];
    private final int[] size = new int[2];
    private final Runnable pollCompletion = this::pollCompletion;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface inputSurface;
    private int sourceTexture, intermediateTexture, framebuffer;
    // Pearl's network passes, null in the other modes
    private Pearl pearl;
    private int upscaleProgram, rcasProgram, transformUniform;
    private int surfaceWidth, surfaceHeight;
    private int[] viewport;
    private long fence;
    private volatile long workStartNs;
    private int pendingDrops;
    private boolean frameAvailable;
    private volatile boolean closed;
    // Frame Warp: the picture drawn without upscaling, shifted by warp.frag. The fields below are the GL thread's.
    private final boolean frameWarp;
    private final int pictureWidth, pictureHeight;
    private final float[] warpOut = new float[MoonBridge.FRAME_WARP_FLOATS];
    private final float[] lensTerms = new float[FrameWarpLens.TERMS];
    private final int[] maskSize = new int[2];
    private byte[] maskCells = new byte[0];
    private ByteBuffer maskUpload;
    private int warpUniform, lensUniform, maskTexture;
    private int maskGeneration = -1;
    // The frame number of the picture on screen (-1 before one), and the shift it was last drawn with, picture px.
    private long shownFrameNumber = -1;
    private float drawnShiftX, drawnShiftY;
    // Whether that draw's shift was active (the host's model locked, or fading out after it unlocked)
    private boolean drawnActive;
    private Choreographer choreographer;
    private boolean refreshPosted;
    private final Choreographer.FrameCallback warpRefresh = this::onRefresh;
    // A redraw between pictures moves the shift by at least this much, picture px.
    static final float REDRAW_SHIFT_PX = 0.25f;
    // Frame generation (FrameGenerator): frames shown per frame of the game that the setting asked for (1 = off), the display's
    // nominal refresh period, and whether this presenter can run it (SDR, no Frame Warp, no packed chroma). The fields below are
    // the GL thread's, but the generator, which the statistics read.
    private final int frameGenMultiplier;
    private final long nominalPeriodNs;
    private final boolean frameGenWanted;
    private volatile FrameGenerator generator;
    // The decoded picture as a plain texture at its own size, for the generator, and the program that draws it there
    private int generationSource, generationFramebuffer, copyProgram, copyTransformUniform;
    // The presenting program reading a plain texture instead of the decoder's external one
    private int upscaleProgram2D, transform2DUniform;
    private final float[] identity = new float[16];
    private boolean generationScheduled, skipRecord;
    private final Choreographer.FrameCallback generationTick = this::onGenerationTick;
    // The display's refresh period as the frame callbacks show it (smoothed), the vsync of the previous callback, and when the
    // picture on screen was (or will be) shown
    private long periodNs, lastTickVsyncNs, lastPresentTargetNs;
    private long generationLogFrames, generationLate, generationBusy;
    // The previous reading of takeFrameGenRates
    private FrameGenerator rateGenerator;
    private long rateAtNs, ratePictures, rateGenerated;

    GlesUpscaler(Context context, Surface output, UpscalingPolicy.Mode mode, int width, int height,
                 boolean stretch, int sharpness, UpscalingPolicy policy) {
        this(context, output, mode, width, height, stretch, sharpness, policy, null, false, null);
    }

    GlesUpscaler(Context context, Surface output, UpscalingPolicy.Mode mode, int width, int height,
                 boolean stretch, int sharpness, UpscalingPolicy policy, Packed444 packing,
                 boolean tenBit, byte[] hdrMetadata) {
        this(context, output, mode, width, height, stretch, sharpness, policy, packing, tenBit, hdrMetadata, false);
    }

    /** With {@code frameWarp}, an SDR presenter that draws Frame Warp with bilinear sampling and no upscaling. */
    GlesUpscaler(Context context, Surface output, UpscalingPolicy.Mode mode, int width, int height,
                 boolean stretch, int sharpness, UpscalingPolicy policy, Packed444 packing,
                 boolean tenBit, byte[] hdrMetadata, boolean frameWarp) {
        this(context, output, mode, width, height, stretch, sharpness, policy, packing, tenBit, hdrMetadata, frameWarp,
                1, 0);
    }

    /**
     * With {@code frameGeneration} above 1 (the setting's frames per game frame), an SDR presenter that fills the display's
     * refreshes ({@code panelHz}) between the pictures of the game with frames the GPU driver predicts. It stays as it is where the
     * driver lacks the extension.
     */
    GlesUpscaler(Context context, Surface output, UpscalingPolicy.Mode mode, int width, int height,
                 boolean stretch, int sharpness, UpscalingPolicy policy, Packed444 packing,
                 boolean tenBit, byte[] hdrMetadata, boolean frameWarp, int frameGeneration, double panelHz) {
        this.frameWarp = frameWarp && packing == null && !tenBit;
        this.frameGenMultiplier = Math.max(1, Math.min(4, frameGeneration));
        this.frameGenWanted = frameGenMultiplier > 1 && !this.frameWarp && packing == null && !tenBit && panelHz > 1;
        this.nominalPeriodNs = panelHz > 1 ? (long) (1_000_000_000L / panelHz) : 0L;
        this.periodNs = nominalPeriodNs;
        identity[0] = identity[5] = identity[10] = identity[15] = 1f;
        this.pictureWidth = width;
        this.pictureHeight = height;
        this.mode = this.frameWarp ? UpscalingPolicy.Mode.BILINEAR : mode;
        this.policy = policy;
        this.packing = packing;
        this.tenBit = tenBit;
        this.hdr = tenBit;
        this.stretch = stretch;
        this.hdrMetadata = hdrMetadata == null ? null : hdrMetadata.clone();
        thread.start();
        handler = new Handler(thread.getLooper());
        CountDownLatch ready = new CountDownLatch(1);
        handler.post(() -> {
            try {
                initialize(context, output, width, height, stretch, sharpness);
            } catch (IOException | RuntimeException e) {
                LimeLog.warning("Upscaling initialization failed: " + e);
                policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
            } finally {
                ready.countDown();
            }
        });
        boolean interrupted = false;
        while (true) {
            try {
                ready.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    long releaseFrame(long targetNs) {
        return frames.release(System.nanoTime(), targetNs);
    }

    /** As releaseFrame(long), with the host's number of the frame for Frame Warp. */
    long releaseFrame(long targetNs, long frameNumber) {
        return frames.release(System.nanoTime(), targetNs, frameNumber);
    }

    /** Whether this presenter fills the refreshes between the game's pictures (asked for, and the GPU driver can). */
    boolean generatesFrames() {
        return generator != null;
    }

    /** Whether this presenter draws Frame Warp. */
    boolean drawsFrameWarp() {
        return frameWarp;
    }

    void setFrameRate(int fps) {
        // Keep hysteresis updates on the thread that records completed GPU work.
        handler.post(() -> policy.setFrameRate(fps));
    }

    void checkHealth() {
        long nowNs = System.nanoTime();
        long startNs = workStartNs;
        if (startNs != 0) policy.checkStall(nowNs - startNs);
        long oldestNs = frames.oldestReleaseNs();
        if (oldestNs != 0) policy.checkStall(nowNs - oldestNs);
    }

    private void initialize(Context context, Surface output, int width, int height,
                            boolean stretch, int sharpness) throws IOException {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        require(display != EGL14.EGL_NO_DISPLAY, "EGL display");
        require(EGL14.eglInitialize(display, size, 0, size, 1), "EGL initialize");
        String eglExtensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
        if (eglExtensions == null || !eglExtensions.contains("EGL_ANDROID_presentation_time")) {
            policy.fail(UpscalingPolicy.Reason.UNSUPPORTED);
            return;
        }
        int[] attributes = {
                EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, tenBit ? 10 : 8, EGL14.EGL_GREEN_SIZE, tenBit ? 10 : 8, EGL14.EGL_BLUE_SIZE, tenBit ? 10 : 8,
                EGL14.EGL_ALPHA_SIZE, 0, EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        require(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, size, 0) && size[0] != 0,
                "GLES 3 config");
        if (tenBit) for (int channel : new int[] {EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE}) {
            require(EGL14.eglGetConfigAttrib(display, configs[0], channel, size, 0) && size[0] >= 10,
                    "10-bit HDR color buffer");
        }
        eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        require(eglContext != EGL14.EGL_NO_CONTEXT, "GLES 3 context");
        if (tenBit) require(eglExtensions.contains("EGL_EXT_gl_colorspace_bt2020_pq"), "BT.2020/PQ surface");
        window = EGL14.eglCreateWindowSurface(display, configs[0], output,
                tenBit ? new int[] {0x309D, 0x3340, EGL14.EGL_NONE} : new int[] {EGL14.EGL_NONE}, 0);
        require(window != EGL14.EGL_NO_SURFACE, "EGL window");
        require(EGL14.eglMakeCurrent(display, window, window, eglContext), "EGL make current");
        String extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS);
        if (extensions == null || !extensions.contains("GL_OES_EGL_image_external_essl3")) {
            policy.fail(UpscalingPolicy.Reason.UNSUPPORTED);
            return;
        }
        if (packing != null) require(extensions.contains("GL_EXT_YUV_target"), "raw YUV sampling");
        require(EGL14.eglSwapInterval(display, 0), "EGL swap interval");
        querySurfaceSize();
        surfaceWidth = size[0];
        surfaceHeight = size[1];
        viewport = UpscalingPolicy.viewport(packing == null ? width : packing.width,
                packing == null ? height : packing.height, surfaceWidth, surfaceHeight, stretch);
        // Frame Warp draws at any size: it shifts the picture rather than upscaling it.
        // Frame generation presents at any size too, with the chosen mode (bilinear when upscaling is off)
        if (packing == null && !frameWarp && !frameGenWanted) policy.fail(UpscalingPolicy.unavailableReason(mode, width, height,
                viewport[2], viewport[3], false, false, true));
        if (policy.getReason() != UpscalingPolicy.Reason.NONE) return;

        String vertex = shaderSource(context, "upscale.vert");
        upscaleProgram = program(vertex, shaderSource(context, frameWarp ? "warp.frag" :
                packing != null ? "packed444.frag" : mode == UpscalingPolicy.Mode.FSR1 ? "easu.frag" :
                        mode == UpscalingPolicy.Mode.SGSR1 ? "sgsr.frag" : "bilinear.frag"));
        GLES30.glUseProgram(upscaleProgram);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(upscaleProgram, "source"), 0);
        transformUniform = GLES30.glGetUniformLocation(upscaleProgram, "textureTransform");
        if (frameWarp) initializeFrameWarp();
        if (packing != null) {
            GLES30.glUniform4i(GLES30.glGetUniformLocation(upscaleProgram, "picture"),
                    packing.width, packing.height, packing.paddedWidth, packing.paddedHeight);
            updateHdr();
        }
        setModeUniforms(upscaleProgram, width, height, sharpness);
        if (mode == UpscalingPolicy.Mode.FSR1) {
            rcasProgram = program(vertex, shaderSource(context, "rcas.frag"));
            GLES30.glUseProgram(rcasProgram);
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rcasProgram, "source"), 0);
            GLES30.glUniform1f(GLES30.glGetUniformLocation(rcasProgram, "sharpness"), FsrConstants.rcas(sharpness));
            GLES30.glGenTextures(1, size, 0);
            intermediateTexture = size[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, intermediateTexture);
            textureParameters(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST);
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, viewport[2], viewport[3]);
            GLES30.glGenFramebuffers(1, size, 0);
            framebuffer = size[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, intermediateTexture, 0);
            require(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE,
                    "EASU framebuffer");
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        } else if (mode == UpscalingPolicy.Mode.PEARL) {
            // The network's shaders are GLES 3.1 and write half-float feature maps
            String version = GLES30.glGetString(GLES30.GL_VERSION);
            if (!Pearl.supportsEs31(version) || !Pearl.rendersToFloat(version, extensions)) {
                policy.fail(UpscalingPolicy.Reason.UNSUPPORTED);
                return;
            }
            pearl = new Pearl(context);
            // The decoder's picture, copied into a plain texture at its own size for the network to read
            GLES30.glGenTextures(1, size, 0);
            intermediateTexture = size[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, intermediateTexture);
            textureParameters(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR);
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height);
            GLES30.glGenFramebuffers(1, size, 0);
            framebuffer = size[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, intermediateTexture, 0);
            require(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE,
                    "Pearl framebuffer");
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }
        GLES30.glGenTextures(1, size, 0);
        sourceTexture = size[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sourceTexture);
        textureParameters(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                packing != null || mode == UpscalingPolicy.Mode.FSR1 ? GLES30.GL_NEAREST : GLES30.GL_LINEAR);
        texture = new SurfaceTexture(sourceTexture);
        texture.setDefaultBufferSize(width, height);
        texture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(texture);
        GLES30.glDisable(GLES30.GL_DITHER);
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        require(GLES30.glGetError() == GLES30.GL_NO_ERROR, "GLES setup");
        // This thread's looper: the redraws between pictures run here, with the draws. The first picture
        // drawn with a locked model asks for the first refresh (applyWarp()).
        if (frameWarp) choreographer = Choreographer.getInstance();
        if (frameGenWanted) {
            // Without it the stream is presented as before
            try {
                initializeFrameGeneration(context, extensions, width, height, sharpness);
            } catch (IOException | RuntimeException e) {
                LimeLog.warning("Frame generation unavailable: " + e);
                FrameGenerator failed = generator;
                generator = null;
                if (failed != null) failed.close();
                while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* only the generation's setup failed */ }
            }
        }
    }

    /** The mode's constants on [program] (EASU's, SGSR's); it is left in use. */
    private void setModeUniforms(int program, int width, int height, int sharpness) {
        GLES30.glUseProgram(program);
        if (mode == UpscalingPolicy.Mode.FSR1) {
            float[] constants = FsrConstants.easu(width, height, width, height, viewport[2], viewport[3]);
            for (int i = 0; i < 4; i++) {
                GLES30.glUniform4fv(GLES30.glGetUniformLocation(program, "con" + i), 1, constants, i * 4);
            }
        } else if (mode == UpscalingPolicy.Mode.SGSR1) {
            GLES30.glUniform4fv(GLES30.glGetUniformLocation(program, "viewportInfo"), 1,
                    SgsrConstants.viewport(width, height), 0);
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "edgeSharpness"),
                    SgsrConstants.edgeSharpness(sharpness));
        }
    }

    /**
     * Frame generation, when the driver offers GL_QCOM_frame_extrapolation (otherwise the stream is shown as it is, with a line in
     * the log): the decoded picture is also drawn into a plain texture, which the generator compares and extrapolates, and the
     * first pass of the presenting program is made again to read a plain texture, for the generated frames.
     */
    private void initializeFrameGeneration(Context context, String extensions, int width, int height, int sharpness)
            throws IOException {
        if (!Pearl.supportsEs31(GLES30.glGetString(GLES30.GL_VERSION)) || !extensions.contains("GL_QCOM_frame_extrapolation")) {
            LimeLog.info("Frame generation unavailable: the GPU driver has no frame extrapolation (GL_QCOM_frame_extrapolation)");
            return;
        }
        FrameGenerator created = FrameGenerator.create(frameGenMultiplier);
        if (created == null) {
            LimeLog.info("Frame generation unavailable: the frame extrapolation entry point did not load");
            return;
        }
        String vertex = shaderSource(context, "upscale.vert");
        copyProgram = program(vertex, shaderSource(context, "bilinear.frag"));
        GLES30.glUseProgram(copyProgram);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(copyProgram, "source"), 0);
        copyTransformUniform = GLES30.glGetUniformLocation(copyProgram, "textureTransform");
        // The same fragment shader reading a plain texture
        String fragment = shaderSource(context, mode == UpscalingPolicy.Mode.FSR1 ? "easu.frag" :
                mode == UpscalingPolicy.Mode.SGSR1 ? "sgsr.frag" : "bilinear.frag")
                .replace("#extension GL_OES_EGL_image_external_essl3 : require", "")
                .replace("samplerExternalOES", "sampler2D");
        upscaleProgram2D = program(vertex, fragment);
        GLES30.glUseProgram(upscaleProgram2D);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(upscaleProgram2D, "source"), 0);
        transform2DUniform = GLES30.glGetUniformLocation(upscaleProgram2D, "textureTransform");
        setModeUniforms(upscaleProgram2D, width, height, sharpness);
        GLES30.glGenTextures(1, size, 0);
        generationSource = size[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, generationSource);
        textureParameters(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, pictureWidth, pictureHeight);
        GLES30.glGenFramebuffers(1, size, 0);
        generationFramebuffer = size[0];
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, generationFramebuffer);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, generationSource, 0);
        require(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE,
                "Frame generation framebuffer");
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        require(GLES30.glGetError() == GLES30.GL_NO_ERROR, "Frame generation setup");
        if (choreographer == null) choreographer = Choreographer.getInstance();
        generator = created;
        LimeLog.info("Frame generation on: up to " + frameGenMultiplier + " frames per game frame, display "
                + (1e9 / nominalPeriodNs) + " Hz");
    }

    /** Frame generation must never take the stream down: it stops, the pictures keep coming. */
    private void stopFrameGeneration(RuntimeException e) {
        LimeLog.warning("Frame generation stopped: " + e);
        FrameGenerator stopped = generator;
        generator = null;
        if (choreographer != null) choreographer.removeFrameCallback(generationTick);
        generationScheduled = false;
        if (stopped != null) stopped.close();
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* the generator's leftovers are not the presenter's */ }
    }

    /**
     * The game's own frame rate (new pictures, without repeated frames) and the rate shown with the generated frames, per second
     * since the previous call; null while frame generation is not running or on its first reading. Called by the statistics.
     */
    float[] takeFrameGenRates() {
        FrameGenerator current = generator;
        long now = System.nanoTime();
        if (current == null) {
            rateGenerator = null;
            return null;
        }
        long pictures = current.pictures(), generated = current.generated();
        float[] rates = null;
        if (current == rateGenerator && now > rateAtNs) {
            float seconds = (now - rateAtNs) / 1e9f;
            float game = (pictures - ratePictures) / seconds;
            rates = new float[] {game, game + (generated - rateGenerated) / seconds};
        }
        rateGenerator = current;
        rateAtNs = now;
        ratePictures = pictures;
        rateGenerated = generated;
        return rates;
    }

    /** The HUD mask texture on unit 1, empty until the host sends one. */
    private void initializeFrameWarp() {
        warpUniform = GLES30.glGetUniformLocation(upscaleProgram, "warp");
        lensUniform = GLES30.glGetUniformLocation(upscaleProgram, "lens");
        GLES30.glUniform1i(GLES30.glGetUniformLocation(upscaleProgram, "hudMask"), 1);
        GLES30.glUniform3f(warpUniform, 0f, 0f, 0f);
        // A flat picture's lens terms
        GLES30.glUniform4f(lensUniform, 0f, 0f, 1f, 1f);
        GLES30.glGenTextures(1, size, 0);
        maskTexture = size[0];
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTexture);
        textureParameters(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST);
        uploadMask(1, 1, ByteBuffer.allocateDirect(1));
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
    }

    // To the texture bound on unit 1, which keeps the mask bound.
    private static void uploadMask(int width, int height, ByteBuffer cells) {
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, width, height, 0, GLES30.GL_RED,
                GLES30.GL_UNSIGNED_BYTE, cells);
    }

    /** Takes a newer HUD mask, if the host sent one, onto the mask texture. */
    private void refreshMask() {
        int generation = MoonBridge.frameWarpMask(maskGeneration, maskSize, maskCells);
        if (generation == MoonBridge.FRAME_WARP_MASK_TOO_SMALL && maskSize[0] > 0 && maskSize[1] > 0) {
            maskCells = new byte[maskSize[0] * maskSize[1]];
            generation = MoonBridge.frameWarpMask(maskGeneration, maskSize, maskCells);
        }
        if (generation == MoonBridge.FRAME_WARP_MASK_CLEARED) {
            maskGeneration = -1;
        } else if (generation >= 0) {
            int count = maskSize[0] * maskSize[1];
            if (maskUpload == null || maskUpload.capacity() < count) maskUpload = ByteBuffer.allocateDirect(count);
            maskUpload.clear();
            maskUpload.put(maskCells, 0, count);
            maskUpload.flip();
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTexture);
            uploadMask(maskSize[0], maskSize[1], maskUpload);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            maskGeneration = generation;
        }
    }

    /**
     * Sets the shift for the picture with host frame number {@code frameNumber}, drawn now, and the lens terms the
     * rest of it is turned through; the program is in use.
     */
    private void applyWarp(long frameNumber) {
        int generation = MoonBridge.frameWarpShift(frameNumber, warpOut);
        boolean active = generation != MoonBridge.FRAME_WARP_INACTIVE && warpOut[3] > 0f && warpOut[4] > 0f;
        // The mask only when this shift keeps one in place that the texture does not hold yet
        if (active && generation != maskGeneration) refreshMask();
        drawnShiftX = active ? warpOut[0] : 0f;
        drawnShiftY = active ? warpOut[1] : 0f;
        drawnActive = active;
        if (active) {
            FrameWarpLens.terms(warpOut[0], warpOut[1], warpOut[3], warpOut[4], warpOut[2], lensTerms);
        }
        GLES30.glUniform3f(warpUniform, active ? lensTerms[0] : 0f, active ? lensTerms[1] : 0f,
                active && generation == maskGeneration ? 1f : 0f);
        // As the PC gave them, y down: warp.frag turns the picture in those coordinates
        GLES30.glUniform4f(lensUniform, active ? lensTerms[2] : 0f, active ? lensTerms[3] : 0f,
                active ? lensTerms[4] : 1f, active ? lensTerms[5] : 1f);
        // Redraws between pictures follow a locked model, or the fade after one
        if (active) postRefresh();
    }

    private void postRefresh() {
        if (refreshPosted || choreographer == null) return;
        choreographer.postFrameCallback(warpRefresh);
        refreshPosted = true;
    }

    /** Whether a shift that moved from the one on screen to (x, y), picture px, needs drawing again. */
    static boolean needsRedraw(float drawnX, float drawnY, float x, float y) {
        return Math.hypot(x - drawnX, y - drawnY) >= REDRAW_SHIFT_PX;
    }

    /**
     * Each refresh between pictures: draws the picture on screen again when its shift moved, so a turn shows on every
     * refresh and not only on the host's frames. Asked for after each picture drawn with a shift, and again only
     * while one is on screen, so an unlocked model costs no refresh callbacks. Never while a draw is pending or a new
     * picture is on its way.
     */
    private void onRefresh(long frameTimeNanos) {
        refreshPosted = false;
        if (closed || policy.getReason() != UpscalingPolicy.Reason.NONE || shownFrameNumber < 0 || !drawnActive) return;
        postRefresh();
        if (fence != 0 || frameAvailable || frames.oldestReleaseNs() != 0) return;
        try {
            // The library counts a frame once, so asking again for the picture on screen does not skew its numbers
            int generation = MoonBridge.frameWarpShift(shownFrameNumber, warpOut);
            boolean active = generation != MoonBridge.FRAME_WARP_INACTIVE;
            if (!needsRedraw(drawnShiftX, drawnShiftY, active ? warpOut[0] : 0f, active ? warpOut[1] : 0f)) return;
            long nowNs = System.nanoTime();
            workStartNs = nowNs;
            pendingDrops = 0;
            render(shownFrameNumber, nowNs);
        } catch (RuntimeException e) {
            LimeLog.warning("Frame Warp redraw failed: " + e);
            policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
        }
    }

    static String shaderSource(Context context, String name) throws IOException {
        try (InputStream stream = context.getAssets().open("shaders/" + name)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static void textureParameters(int target, int filter) {
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, filter);
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, filter);
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
    }

    private static int shader(int type, String source) {
        int shader = GLES30.glCreateShader(type);
        GLES30.glShaderSource(shader, source);
        GLES30.glCompileShader(shader);
        int[] status = new int[1];
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(shader);
            GLES30.glDeleteShader(shader);
            throw new IllegalStateException("Upscaling shader: " + log);
        }
        return shader;
    }

    static int program(String vertexSource, String fragmentSource) {
        int vertex = shader(GLES30.GL_VERTEX_SHADER, vertexSource);
        int fragment = 0;
        int program = 0;
        try {
            fragment = shader(GLES30.GL_FRAGMENT_SHADER, fragmentSource);
            program = GLES30.glCreateProgram();
            GLES30.glAttachShader(program, vertex);
            GLES30.glAttachShader(program, fragment);
            GLES30.glLinkProgram(program);
            int[] status = new int[1];
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0);
            if (status[0] == 0) throw new IllegalStateException("Upscaling link: " + GLES30.glGetProgramInfoLog(program));
            return program;
        } catch (RuntimeException e) {
            if (program != 0) GLES30.glDeleteProgram(program);
            throw e;
        } finally {
            GLES30.glDeleteShader(vertex);
            if (fragment != 0) GLES30.glDeleteShader(fragment);
        }
    }

    private static void require(boolean success, String operation) {
        if (!success) throw new IllegalStateException(operation + " failed");
    }

    private void querySurfaceSize() {
        require(EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0), "EGL width");
        require(EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1), "EGL height");
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (closed || policy.getReason() != UpscalingPolicy.Reason.NONE) return;
        frameAvailable = true;
        try {
            handler.removeCallbacks(pollCompletion);
            pollCompletion();
            if (fence != 0 || !frameAvailable || policy.getReason() != UpscalingPolicy.Reason.NONE) return;
            drawFrame();
        } catch (RuntimeException e) {
            LimeLog.warning("Upscaling frame failed: " + e);
            policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
        }
    }

    private void drawFrame() {
        try {
            frameAvailable = false;
            texture.updateTexImage();
            if (!frames.consume(texture.getTimestamp(), frame)) return;
            workStartNs = frame[0];
            pendingDrops = (int) frame[2];
            querySurfaceSize();
            if (size[0] != surfaceWidth || size[1] != surfaceHeight) {
                if (packing == null && !frameWarp) {
                    policy.fail(UpscalingPolicy.Reason.SIZE_CHANGED);
                    return;
                }
                surfaceWidth = size[0];
                surfaceHeight = size[1];
                viewport = UpscalingPolicy.viewport(packing != null ? packing.width : pictureWidth,
                        packing != null ? packing.height : pictureHeight, surfaceWidth, surfaceHeight, stretch);
            }
            texture.getTransformMatrix(transform);
            long presentNs = frame[1];
            if (frameWarp) {
                shownFrameNumber = frame[3];
                // With the host's model locked, shown at the next refresh rather than at a later one the pacing asked
                // for: the shift is taken as it is drawn, and would miss the turn until then
                if (drawnActive) presentNs = Math.min(presentNs, System.nanoTime());
            }
            if (generator != null) {
                int kind = analyseForGeneration();
                FrameGenerator current = generator;
                if (kind != FrameGenerator.NEW_PICTURE && current != null && current.paired()) {
                    // A repeat of the game's previous picture gives its refresh to the next generated step; one with changed
                    // details is shown when no step takes it
                    if (current.hasStep()) scheduleGeneration();
                    if (current.hasStep() || kind != FrameGenerator.UPDATE) {
                        workStartNs = 0;
                        return;
                    }
                }
            }
            render(frame[3], presentNs);
            if (generator != null && generator.hasStep()) scheduleGeneration();
        } catch (RuntimeException e) {
            LimeLog.warning("Upscaling frame failed: " + e);
            policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
        }
    }

    /**
     * The latched picture into the generator's plain texture, and what the generator makes of it: a new picture of the game, a
     * repeat, or a repeat with changed details. A generator that fails stops, and the picture is a new one.
     */
    private int analyseForGeneration() {
        FrameGenerator current = generator;
        try {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sourceTexture);
            GLES30.glUseProgram(copyProgram);
            GLES30.glUniformMatrix4fv(copyTransformUniform, 1, false, transform, 0);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, generationFramebuffer);
            GLES30.glViewport(0, 0, pictureWidth, pictureHeight);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            int kind = current.onRealFrame(generationSource, pictureWidth, pictureHeight, frame[0], periodNs);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            int error = GLES30.glGetError();
            if (error != GLES30.GL_NO_ERROR) throw new IllegalStateException("GL error 0x" + Integer.toHexString(error));
            if (++generationLogFrames % 600 == 0) {
                LimeLog.info("Frame generation: " + current.generated() + " generated (" + generationLate + " late, "
                        + generationBusy + " GPU busy), " + current.repeats() + " repeated frames of " + generationLogFrames
                        + "; changed cells " + current.recentChangedCells() + "; " + current.summary() + ", display "
                        + Math.round(1e11 / periodNs) / 100f + " Hz");
            }
            return kind;
        } catch (RuntimeException e) {
            stopFrameGeneration(e);
            return FrameGenerator.NEW_PICTURE;
        }
    }

    private void scheduleGeneration() {
        if (!generationScheduled && choreographer != null) {
            generationScheduled = true;
            choreographer.postFrameCallback(generationTick);
        }
    }

    /**
     * Every refresh between two pictures of the game: the step whose refresh this is (FrameGenerator.nextOffset), counted in display
     * refreshes after the picture's display time. A refresh already gone, a draw in flight or a picture on its way drops a step (the
     * display keeps the last image). The callbacks also give the display's real refresh period.
     */
    private void onGenerationTick(long frameTimeNanos) {
        generationScheduled = false;
        FrameGenerator current = generator;
        if (closed || current == null || policy.getReason() != UpscalingPolicy.Reason.NONE) return;
        long delta = frameTimeNanos - lastTickVsyncNs;
        // Consecutive callbacks only: one the looper missed says nothing about the period
        if (lastTickVsyncNs > 0 && periodNs > 0 && delta > periodNs / 2 && delta < periodNs * 3 / 2) {
            periodNs = (periodNs * 15 + delta) / 16;
        }
        lastTickVsyncNs = frameTimeNanos;
        if (!current.hasStep()) return;
        long period = periodNs;
        long nowNs = System.nanoTime();
        while (current.hasStep() && lastPresentTargetNs + current.nextOffset() * period < nowNs) {
            current.skipStep();
            generationLate++;
        }
        if (!current.hasStep()) return;
        // A step goes out with its own display time, queued up to two and a half refreshes ahead
        if (lastPresentTargetNs + current.nextOffset() * period - frameTimeNanos > period * 5 / 2) {
            scheduleGeneration();
            return;
        }
        if (fence != 0 || frameAvailable || frames.oldestReleaseNs() != 0) {
            current.skipStep();
            generationBusy++;
            if (current.hasStep()) scheduleGeneration();
            return;
        }
        long targetNs = lastPresentTargetNs + current.nextOffset() * period;
        try {
            int image = current.generate();
            workStartNs = nowNs;
            pendingDrops = 0;
            // The generated frames' cost is not the stream's added latency, which the policy watches
            skipRecord = true;
            render(-1, targetNs, image);
            current.countPresented();
        } catch (RuntimeException e) {
            skipRecord = false;
            workStartNs = 0;
            stopFrameGeneration(e);
            return;
        }
        if (current.hasStep()) scheduleGeneration();
    }

    /** Draws the latched picture and presents it at presentNs; frameNumber is its host number, for Frame Warp. */
    private void render(long frameNumber, long presentNs) {
        render(frameNumber, presentNs, 0);
    }

    /**
     * As render(long, long), or with [image] (a plain texture the generator made) instead of the decoder's picture when it is not
     * 0: the same passes read it, and what they present is not the picture on screen.
     */
    private void render(long frameNumber, long presentNs, int image) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        if (image != 0) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, image);
            textureParameters(GLES30.GL_TEXTURE_2D, mode == UpscalingPolicy.Mode.FSR1 ? GLES30.GL_NEAREST : GLES30.GL_LINEAR);
            GLES30.glUseProgram(upscaleProgram2D);
            GLES30.glUniformMatrix4fv(transform2DUniform, 1, false, identity, 0);
        } else {
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sourceTexture);
            GLES30.glUseProgram(upscaleProgram);
            GLES30.glUniformMatrix4fv(transformUniform, 1, false, transform, 0);
            // Generated frames follow this picture's display time
            if (generator != null) lastPresentTargetNs = Math.max(presentNs, System.nanoTime());
        }
        if (frameWarp) applyWarp(frameNumber);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
        if (mode == UpscalingPolicy.Mode.FSR1) {
            GLES30.glViewport(0, 0, viewport[2], viewport[3]);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            GLES30.glUseProgram(rcasProgram);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, intermediateTexture);
        }
        if (pearl != null) {
            GLES30.glViewport(0, 0, pictureWidth, pictureHeight);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            pearl.render(intermediateTexture, pictureWidth, pictureHeight, 0,
                    viewport[0], viewport[1], viewport[2], viewport[3]);
        } else {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            GLES30.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        }
        require(GLES30.glGetError() == GLES30.GL_NO_ERROR, "Upscaling draw");
        fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        require(fence != 0, "GPU completion fence");
        require(EGLExt.eglPresentationTimeANDROID(display, window, presentNs), "EGL presentation time");
        require(EGL14.eglSwapBuffers(display, window), "EGL swap");
        GLES30.glFlush();
        pollCompletion();
    }

    private void pollCompletion() {
        if (closed || fence == 0 || policy.getReason() != UpscalingPolicy.Reason.NONE) return;
        int status = GLES30.glClientWaitSync(fence, 0, 0);
        long elapsed = System.nanoTime() - workStartNs;
        if (status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED) {
            GLES30.glDeleteSync(fence);
            fence = 0;
            workStartNs = 0;
            // Includes handoff, GPU work, swap blocking and up to one polling interval.
            // This is a conservative frame-time estimate, not a scanout timestamp.
            if (!skipRecord) policy.recordFrame(elapsed, pendingDrops);
            skipRecord = false;
            // Latch the newest waiting texture only after the previous draw has completed.
            if (frameAvailable && policy.getReason() == UpscalingPolicy.Reason.NONE) drawFrame();
        } else if (status == GLES30.GL_WAIT_FAILED) {
            policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
        } else {
            policy.checkStall(elapsed);
            if (policy.getReason() == UpscalingPolicy.Reason.NONE) handler.postDelayed(pollCompletion, 1);
        }
    }

    void setHdrMode(boolean enabled, byte[] metadata) {
        byte[] copy = metadata == null ? null : metadata.clone();
        handler.post(() -> {
            try {
                hdr = enabled;
                hdrMetadata = copy;
                updateHdr();
            } catch (RuntimeException e) {
                LimeLog.warning("Packed chroma HDR output failed: " + e);
                policy.fail(UpscalingPolicy.Reason.GPU_ERROR);
            }
        });
    }

    private void updateHdr() {
        require(!hdr || tenBit, "10-bit HDR output");
        GLES30.glUseProgram(upscaleProgram);
        GLES30.glUniform4i(GLES30.glGetUniformLocation(upscaleProgram, "colorimetry"),
                tenBit ? 1 : 0, packing.colorRange, hdr ? 2 : packing.colorSpace, hdr ? 1 : 0);
        if (!tenBit) return;
        String extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
        ByteBuffer metadata = hdr && hdrMetadata != null && hdrMetadata.length >= 24 ?
                ByteBuffer.wrap(hdrMetadata).order(ByteOrder.LITTLE_ENDIAN) : null;
        if (extensions.contains("EGL_EXT_surface_SMPTE2086_metadata")) {
            for (int i = 0; i < 10; i++) {
                int value = -1; // EGL_DONT_CARE is absent from Android's EGL14 bindings.
                if (metadata != null) {
                    value = metadata.getShort(i * 2) & 0xffff;
                    // Control metadata stores maximum luminance in nits and minimum in 0.0001 nits.
                    if (i == 8) value *= 50000;
                    if (i == 9) value *= 5;
                }
                require(EGL14.eglSurfaceAttrib(display, window, 0x3341 + i, value), "HDR mastering metadata");
            }
        }
        if (extensions.contains("EGL_EXT_surface_CTA861_3_metadata")) {
            for (int i = 0; i < 2; i++) require(EGL14.eglSurfaceAttrib(display, window, 0x3360 + i,
                    metadata == null ? -1 : (metadata.getShort(20 + i * 2) & 0xffff) * 50000),
                    "HDR content metadata");
        }
    }

    @Override
    public void close() {
        closed = true;
        handler.post(() -> {
            handler.removeCallbacksAndMessages(null);
            if (choreographer != null) {
                choreographer.removeFrameCallback(warpRefresh);
                choreographer.removeFrameCallback(generationTick);
            }
            FrameGenerator stopped = generator;
            generator = null;
            // While the context is still current
            if (stopped != null && display != EGL14.EGL_NO_DISPLAY) stopped.close();
            if (inputSurface != null) inputSurface.release();
            if (texture != null) texture.release();
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (fence != 0) GLES30.glDeleteSync(fence);
                // The context owns the programs, textures and framebuffer.
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext);
                EGL14.eglTerminate(display);
                EGL14.eglReleaseThread();
            }
            thread.quit();
        });
        boolean interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
