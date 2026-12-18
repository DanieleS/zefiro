package com.limelight.binding.video;

import android.opengl.GLES31;
import android.opengl.GLES32;

import com.limelight.LimeLog;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Client-side frame generation: between two pictures of the game, GlesUpscaler shows frames the Adreno driver predicts from the two
 * newest ones (GL_QCOM_frame_extrapolation), so a 30 fps game fills a 60 or 120 Hz display without waiting for the picture that
 * follows (an interpolation would show every picture one step late).
 * <p>
 * The pace is the game's, not the stream's: a decoded frame that repeats the previous one (a 30 fps game in a 60 fps stream), or
 * refines it on fast motion, is recognised on a 64 × 36 grid and left out of the pair, and a generated frame takes its refresh. Every
 * step comes from the same pair, at t = offset / refreshes of the game's frame interval, spread evenly over its refreshes (at most
 * the chosen multiplier per game frame); a generated frame is never fed back in. GL thread only (GlesUpscaler's), with its context
 * current.
 */
final class FrameGenerator implements AutoCloseable {
    // The difference grid: cells of 4 × 4 samples each
    private static final int CELLS_X = FrameGenerationDecisions.CELLS_X, CELLS_Y = FrameGenerationDecisions.CELLS_Y;

    private static final String FULLSCREEN = "#version 310 es\n" +
            "void main(){ vec2 p=vec2(float(gl_VertexID&1),float(gl_VertexID>>1)); gl_Position=vec4(p*2.0-1.0,0,1); }";
    // Per cell: R the largest difference (×8, the repeat test), G the mean difference (×4, the size of the motion)
    private static final String DIFF = "#version 310 es\n" +
            "precision highp float; uniform sampler2D a; uniform sampler2D b; out vec4 color;\n" +
            "void main(){ vec2 cells=vec2(" + CELLS_X + ".0," + CELLS_Y + ".0); vec2 cell=floor(gl_FragCoord.xy); float d=0.0; float s=0.0;\n" +
            " for(int j=0;j<4;j++) for(int i=0;i<4;i++){ vec2 uv=(cell+(vec2(i,j)+0.5)/4.0)/cells;\n" +
            "  vec3 e=abs(texture(a,uv).rgb-texture(b,uv).rgb); float m=max(e.r,max(e.g,e.b)); d=max(d,m); s+=m; }\n" +
            " color=vec4(min(d*8.0,1.0),min(s/16.0*4.0,1.0),0.0,1.0); }";

    /** [onRealFrame] results: a new picture of the game, an identical repeat, or the same picture with changed details. */
    static final int NEW_PICTURE = 0, REPEAT = 1, UPDATE = 2;

    private final int[] ring = new int[2];
    private int output;
    private int newest = -1;
    private int frames;
    private int width, height, internalFormat;
    private long newestTimestampNs;
    // The smoothed game interval that plans the steps, and the newest pair's own interval (FrameGenerationDecisions.smoothInterval)
    private long intervalNs, lastIntervalNs;
    private int steps, nextStep, refreshes;
    private final int[] query = new int[1];
    private volatile int multiplier;
    // The latest difference test: changed cells and the summed mean difference
    private int diffChanged, diffError;
    private int lastPictureCells;
    // How far the last two pairs moved (summed difference): a pair that moved much less than the one before (a camera slowing to a
    // stop) is extrapolated less, so the stop does not overshoot and snap back
    private int pairError, previousPairError;
    private float damping = 1f;
    private long dampedPairs;
    // Whether the previous decoded frame repeated or refined its picture
    private boolean lastWasRepeat;
    // For the log. Volatile: the statistics read them from other threads
    private volatile long generated, repeats, refinements, pictures;
    private final int[] recentChanged = new int[12];
    private int recentCount;
    private final int[] intervalRefreshes = new int[7];
    private int framebuffer, diffProgram, diffTexture;
    private final ByteBuffer diffPixels = ByteBuffer.allocateDirect(CELLS_X * CELLS_Y * 4).order(ByteOrder.nativeOrder());
    private final FrameGenerationDecisions.Difference difference = new FrameGenerationDecisions.Difference();

    private FrameGenerator(int multiplier) {
        this.multiplier = multiplier;
    }

    /** A generator when the driver offers frame extrapolation in the current context, null otherwise. */
    static FrameGenerator create(int multiplier) {
        try {
            System.loadLibrary("moonlight-core");
            return nativeInit() ? new FrameGenerator(multiplier) : null;
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    void setMultiplier(int multiplier) { this.multiplier = multiplier; }

    int multiplier() { return multiplier; }

    /** Generated frames presented so far ([countPresented]). */
    long generated() { return generated; }

    /** Decoded frames recognised as repeats of the previous one so far. */
    long repeats() { return repeats; }

    /** New pictures of the game so far (decoded frames that were neither repeats nor refinements). */
    long pictures() { return pictures; }

    /**
     * A decoded frame was drawn into [source] ([w] × [h]). A new picture becomes the newest of the pair and the steps until the next
     * one are planned from the interval to the previous picture and the display refresh ([periodNs]). A repeat changes no plan:
     * when it differs at all (a refinement on fast motion, a small HUD change on a still scene) it replaces the newest picture and
     * returns [UPDATE] (to be shown when no generated step takes its refresh), an identical one returns [REPEAT].
     */
    int onRealFrame(int source, int w, int h, long timestampNs, long periodNs) {
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, source);
        GLES31.glGetTexLevelParameteriv(GLES31.GL_TEXTURE_2D, 0, GLES31.GL_TEXTURE_INTERNAL_FORMAT, query, 0);
        final int format = query[0];
        if (w != width || h != height || format != internalFormat || ring[0] == 0) allocate(w, h, format);
        if (frames > 0) {
            diff(source, ring[newest]);
            final int changed = diffChanged, holdError = diffError;
            recentChanged[recentCount++ % recentChanged.length] = changed;
            // A refinement directly follows its picture: after a repeat the next frame is the game's next picture, however little
            // it moved (a slowing camera, a small object on a still scene)
            boolean refinement = FrameGenerationDecisions.refinement(changed, lastWasRepeat, lastPictureCells);
            if (FrameGenerationDecisions.repeated(changed, refinement)) {
                repeats++;
                lastWasRepeat = true;
                if (changed == 0) return REPEAT;
                // The same picture with changed details: it replaces the newest of the pair, so a detail that changed is never
                // held back until the next picture
                if (refinement) refinements++;
                GLES32.glCopyImageSubData(source, GLES31.GL_TEXTURE_2D, 0, 0, 0, 0, ring[newest], GLES31.GL_TEXTURE_2D, 0, 0, 0, 0, w, h, 1);
                return UPDATE;
            }
            lastPictureCells = changed;
            previousPairError = pairError;
            pairError = holdError;
            damping = FrameGenerationDecisions.damping(pairError, previousPairError);
            if (damping < 1f) dampedPairs++;
        }
        lastWasRepeat = false;
        int slot = newest < 0 ? 0 : 1 - newest;
        GLES32.glCopyImageSubData(source, GLES31.GL_TEXTURE_2D, 0, 0, 0, 0, ring[slot], GLES31.GL_TEXTURE_2D, 0, 0, 0, 0, w, h, 1);
        long interval = frames > 0 ? timestampNs - newestTimestampNs : 0;
        newest = slot;
        newestTimestampNs = timestampNs;
        steps = refreshes = nextStep = 1;
        if (FrameGenerationDecisions.validPair(frames, interval, periodNs, intervalNs)) {
            intervalNs = FrameGenerationDecisions.smoothInterval(intervalNs, interval, lastIntervalNs);
            lastIntervalNs = interval;
            // The smoothed interval: arrival jitter must not change the plan (and t) from one game frame to the next
            refreshes = FrameGenerationDecisions.refreshes(intervalNs, periodNs);
            steps = FrameGenerationDecisions.steps(refreshes, multiplier);
            frames++;
            intervalRefreshes[Math.min(refreshes, intervalRefreshes.length - 1)]++;
        } else {
            // The first frame, or one after a gap: no pair to extrapolate from yet
            frames = 1;
            intervalNs = lastIntervalNs = 0;
        }
        pictures++;
        return NEW_PICTURE;
    }

    /** Whether a generated frame belongs before the next picture. */
    boolean hasStep() { return frames >= 2 && nextStep < steps; }

    /** Whether there is a pair to extrapolate from (a repeat of its newest picture adds nothing to show then). */
    boolean paired() { return frames >= 2; }

    /**
     * The refresh after the newest picture that the next step is shown on: the steps spread evenly over the refreshes of one game
     * frame interval (1 .. refreshes − 1).
     */
    int nextOffset() { return FrameGenerationDecisions.offset(nextStep, refreshes, steps); }

    /** The next step is not shown (a decoded frame or a busy GPU came first, or its refresh has passed). */
    void skipStep() { nextStep++; }

    /** Generates the next step into the output texture and returns it; a driver error is returned as an exception. */
    int generate() {
        float t = nextOffset() / (float) refreshes * damping;
        nextStep++;
        int error = nativeExtrapolate(ring[1 - newest], ring[newest], output, t);
        if (error != 0) throw new IllegalStateException("glExtrapolateTex2DQCOM error 0x" + Integer.toHexString(error));
        return output;
    }

    /** A generated frame reached the display queue: only these count, not frames drawn and then dropped. */
    void countPresented() { generated++; }

    /** For the log: what the repeat test and the plan saw, and the game's frame intervals in refreshes. */
    String summary() {
        StringBuilder out = new StringBuilder("refinements ").append(refinements).append(", damped pairs ")
                .append(dampedPairs).append(", intervals");
        for (int i = 1; i < intervalRefreshes.length; i++) out.append(' ').append(i).append(':').append(intervalRefreshes[i]);
        return out.append(", format 0x").append(Integer.toHexString(internalFormat)).toString();
    }

    /** The changed cells of the latest repeat tests, oldest first (for the log). */
    String recentChangedCells() {
        StringBuilder out = new StringBuilder();
        int n = Math.min(recentCount, recentChanged.length);
        for (int i = recentCount - n; i < recentCount; i++) out.append(i > recentCount - n ? " " : "").append(recentChanged[i % recentChanged.length]);
        return out.toString();
    }

    /** Forgets the pair (a new stream size): the next decoded frame starts over. */
    void reset() {
        frames = 0;
        newest = -1;
        intervalNs = lastIntervalNs = 0;
        steps = refreshes = nextStep = 1;
    }

    /**
     * Compares [a] and [b] on a 64 × 36 grid drawn on the GPU and read back (about 9 KB, one short wait for this pass): [diffChanged]
     * the cells that changed, [diffError] the summed mean difference.
     */
    private void diff(int a, int b) {
        if (diffProgram == 0) {
            diffProgram = GlesUpscaler.program(FULLSCREEN, DIFF);
            diffTexture = texture(GLES31.GL_RGBA8, CELLS_X, CELLS_Y);
        }
        bindTarget(diffTexture, CELLS_X, CELLS_Y);
        GLES31.glUseProgram(diffProgram);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, a);
        GLES31.glUniform1i(GLES31.glGetUniformLocation(diffProgram, "a"), 0);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE1);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, b);
        GLES31.glUniform1i(GLES31.glGetUniformLocation(diffProgram, "b"), 1);
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0);
        diffPixels.clear();
        GLES31.glReadPixels(0, 0, CELLS_X, CELLS_Y, GLES31.GL_RGBA, GLES31.GL_UNSIGNED_BYTE, diffPixels);
        difference.read(diffPixels);
        diffChanged = difference.changed;
        diffError = difference.error;
    }

    /** Draws into [texture] ([w] × [h]) through the generator's own framebuffer. */
    private void bindTarget(int texture, int w, int h) {
        if (framebuffer == 0) {
            int[] id = new int[1];
            GLES31.glGenFramebuffers(1, id, 0);
            framebuffer = id[0];
        }
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, framebuffer);
        GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, texture, 0);
        GLES31.glViewport(0, 0, w, h);
    }

    private static int texture(int format, int w, int h) {
        int[] id = new int[1];
        GLES31.glGenTextures(1, id, 0);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, id[0]);
        GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, format, w, h);
        GlesUpscaler.textureParameters(GLES31.GL_TEXTURE_2D, GLES31.GL_LINEAR);
        return id[0];
    }

    private void allocate(int w, int h, int format) {
        deleteFrames();
        ring[0] = texture(format, w, h);
        ring[1] = texture(format, w, h);
        output = texture(format, w, h);
        width = w;
        height = h;
        internalFormat = format;
        reset();
        LimeLog.info("Frame generation: pictures " + w + "x" + h + ", format 0x" + Integer.toHexString(format));
    }

    private void deleteFrames() {
        if (ring[0] != 0) GLES31.glDeleteTextures(3, new int[]{ring[0], ring[1], output}, 0);
        ring[0] = ring[1] = output = 0;
    }

    @Override
    public void close() {
        deleteFrames();
        if (diffProgram != 0) GLES31.glDeleteProgram(diffProgram);
        if (diffTexture != 0) GLES31.glDeleteTextures(1, new int[]{diffTexture}, 0);
        if (framebuffer != 0) GLES31.glDeleteFramebuffers(1, new int[]{framebuffer}, 0);
        diffProgram = diffTexture = framebuffer = 0;
    }

    private static native boolean nativeInit();
    private static native int nativeExtrapolate(int older, int newer, int output, float scale);
}

/** CPU decisions shared by the renderer and deterministic JVM tests; no GL context or native library. */
final class FrameGenerationDecisions {
    static final int CELLS_X = 64, CELLS_Y = 36;
    static final int MOVING_PAIR_CELLS = 60;
    private static final int CHANGED_LEVEL = 24, MAX_CHANGED_CELLS = CELLS_X * CELLS_Y / 200, REFINE_PERCENT = 35;
    private static final int MAX_GAP_INTERVALS = 3;

    static final class Difference {
        int changed, error;

        void read(ByteBuffer pixels) {
            changed = error = 0;
            for (int i = 0; i < CELLS_X * CELLS_Y; i++) {
                if ((pixels.get(i * 4) & 0xFF) > CHANGED_LEVEL) changed++;
                error += pixels.get(i * 4 + 1) & 0xFF;
            }
        }
    }

    /**
     * A frame that repeats the previous picture with at most [MAX_CHANGED_CELLS] cells changed is re-encoding noise; right after a
     * picture that moved, fewer than [REFINE_PERCENT] % of the cells that picture changed is the encoder sending the repeat as a
     * refinement of the same picture on fast motion, not a new one.
     */
    static boolean refinement(int changed, boolean lastWasRepeat, int lastPictureCells) {
        return !lastWasRepeat && changed > MAX_CHANGED_CELLS && lastPictureCells >= MOVING_PAIR_CELLS
                && changed * 100 < lastPictureCells * REFINE_PERCENT;
    }

    static boolean repeated(int changed, boolean refinement) {
        return changed <= MAX_CHANGED_CELLS || refinement;
    }

    /**
     * Shortens a pair's steps when its picture difference fell to under half of the previous pair's: motion that is stopping. The
     * difference follows texture as much as speed, so camera motion with a varying speed (stick, mouse) must not trigger it often.
     * From the full way at half the previous difference down to 60 % of the way when the picture stops changing.
     */
    static float damping(int error, int previousError) {
        return previousError > 0 && error * 2 < previousError ? .6f + .8f * error / previousError : 1f;
    }

    static boolean validPair(int frames, long interval, long period, long previousInterval) {
        return frames > 0 && interval > 0 && period > 0 && (previousInterval == 0 || interval <= previousInterval * MAX_GAP_INTERVALS);
    }

    /**
     * The game interval that plans the steps: the smoothed one updated with the newest pair's [interval]. A 30 fps game misses its
     * frame now and then (a picture one stream frame late), and arrival jitter is large against a 60 fps interval. An interval more
     * than a quarter off the smoothed one is such a late or early picture and is left out, so it does not plan the next game frames
     * for 5 refreshes instead of 4 (uneven steps and gaps). Two such intervals in a row on the same side that agree with each other
     * ([previousInterval], the pair before) are the game's new rate (30 to 60, after a menu, the first pairs): the plan follows them
     * at once.
     */
    static long smoothInterval(long smoothed, long interval, long previousInterval) {
        if (smoothed == 0) return interval;
        final int side = side(interval, smoothed);
        if (side == 0) return (smoothed * 3 + interval) / 4;
        return previousInterval > 0 && side(previousInterval, smoothed) == side && side(interval, previousInterval) == 0 ? interval : smoothed;
    }

    /** -1, 0 or 1: [interval] more than a quarter shorter than [reference], within a quarter of it, more than a quarter longer. */
    private static int side(long interval, long reference) {
        return interval * 4 > reference * 5 ? 1 : interval * 4 < reference * 3 ? -1 : 0;
    }

    static int refreshes(long interval, long period) {
        return Math.max(1, Math.round(interval / (float) period));
    }

    /**
     * Frames per game frame: the multiplier, capped by the refreshes the game frame spans, and lowered to the largest count that
     * spreads evenly over them when there is one above 1: 3x of a 30 fps game on a 120 Hz panel would show its frames at refreshes
     * 0, 1, 3, a hold and a double jump every game frame, so it shows 2x (0, 2) instead.
     */
    static int steps(int refreshes, int multiplier) {
        int most = Math.min(refreshes, multiplier);
        for (int even = most; even > 1; even--) if (refreshes % even == 0) return even;
        return most;
    }

    static int offset(int nextStep, int refreshes, int steps) {
        return Math.round(nextStep * refreshes / (float) steps);
    }
}
