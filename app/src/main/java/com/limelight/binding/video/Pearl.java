package com.limelight.binding.video;

import android.content.Context;
import android.opengl.GLES31;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pearl, the neural upscaler mode: igv's pretrained FSRCNNX_x2_8-0-4-1, run from its own mpv shader file (assets/fsrcnnx,
 * LGPL-3.0, see NOTICE-FSRCNNX.txt) on the stream's luma. Every pass of that file is a convolution written out as
 * {@code res = bias + Σ weight * TEX_texOff(offset)} with an optional PReLU; they are turned into GLES 3.1 fragment shaders
 * at start (one texel per fragment) and run at the stream's size into RGBA16F textures. The last pass ({@link #COMBINE})
 * replaces the file's aggregation: it reads the 2x luma from the four sub-pixel channels with bilinear weights at the
 * target's own size and adds the luma difference to the bilinear colour, as SGSR 1 does with its correction.
 */
final class Pearl {
    static final String ASSET = "fsrcnnx/FSRCNNX_x2_8-0-4-1.glsl";

    private static final String VERTEX = "#version 310 es\n" +
            "out highp vec2 uv; void main(){ vec2 p=vec2(float(gl_VertexID&1),float(gl_VertexID>>1));" +
            "gl_Position=vec4(p*2.0-1.0,0,1); uv=p; }";

    /** BT.709 luma of the resolved stream picture, the network's input. */
    private static final String LUMA = "#version 310 es\nprecision highp float; uniform highp sampler2D source; out vec4 o;" +
            "void main(){ vec3 c=texelFetch(source,ivec2(gl_FragCoord.xy),0).rgb; o=vec4(dot(c,vec3(.2126,.7152,.0722)),0,0,1); }";

    /**
     * Pearl's own sharpening, not a setting: a bounded cross filter at a fixed 50 %, on the network's luma at the target's
     * pixel spacing.
     */
    static final float OWN_SHARPNESS = 0.5f;

    /**
     * The target pixel's 2x luma, bilinear over the 2x grid whose sample (2i+x, 2j+y) is channel x*2+y of the last pass's texel
     * (i, j), sharpened by {@link #OWN_SHARPNESS}; the colour comes from the stream picture, bilinear, and takes the luma
     * difference.
     */
    private static final String COMBINE = "#version 310 es\nprecision highp float; in highp vec2 uv;" +
            "uniform highp sampler2D sub; uniform highp sampler2D source; uniform highp vec2 lowSize; uniform highp vec2 outSize;" +
            " out vec4 o;" +
            "float at(ivec2 q){ ivec2 hi=ivec2(lowSize)*2-1; q=clamp(q,ivec2(0),hi); vec4 s=texelFetch(sub,q/2,0);" +
            " int k=(q.x&1)*2+(q.y&1); return k==0?s.x:k==1?s.y:k==2?s.z:s.w; }" +
            "float luma(vec2 t){ vec2 p=t*lowSize*2.0-0.5; vec2 f=fract(p); ivec2 b=ivec2(floor(p));" +
            " return mix(mix(at(b),at(b+ivec2(1,0)),f.x),mix(at(b+ivec2(0,1)),at(b+ivec2(1,1)),f.x),f.y); }" +
            "void main(){ vec2 d=1.0/outSize; float y=luma(uv);" +
            " float l=luma(uv-vec2(d.x,0)), r=luma(uv+vec2(d.x,0)), u=luma(uv-vec2(0,d.y)), w=luma(uv+vec2(0,d.y));" +
            " float lo=min(y,min(min(l,r),min(u,w))), hi=max(y,max(max(l,r),max(u,w))); float lim=min(0.06,(hi-lo)*0.25);" +
            " y+=clamp((y-(l+r+u+w)*0.25)*" + (OWN_SHARPNESS * 0.375f) + ",-lim,lim);" +
            " vec4 c=texture(source,uv); float yl=dot(c.rgb,vec3(.2126,.7152,.0722));" +
            " o=vec4(clamp(c.rgb+(y-yl),0.0,1.0),1.0); }";

    /** One draw: one pass of the file, or two passes that read the same textures, drawn together into two targets. */
    private static final class Pass {
        final String[] saves;
        final String[] binds;
        final int program;
        final int[] samplers;
        Pass(String[] saves, String[] binds, int program) {
            this.saves = saves; this.binds = binds; this.program = program;
            samplers = new int[binds.length];
            for (int i = 0; i < binds.length; i++) samplers[i] = GLES31.glGetUniformLocation(program, binds[i]);
        }
    }

    private final List<Pass> passes = new ArrayList<>();
    private final Map<String, Integer> textures = new LinkedHashMap<>();
    private final int lumaProgram, lumaSource;
    private final int combineProgram, combineSub, combineSource, combineLowSize, combineOutSize;
    private final int framebuffer;
    private int width, height;

    Pearl(Context app) throws IOException {
        String file;
        try (InputStream input = app.getAssets().open(ASSET); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) > 0; ) bytes.write(buffer, 0, n);
            file = bytes.toString(StandardCharsets.UTF_8.name());
        }
        List<String> saves = new ArrayList<>(), hooks = new ArrayList<>();
        List<List<String>> bindLists = new ArrayList<>();
        for (String block : file.split("//!HOOK")) {
            Matcher save = Pattern.compile("//!SAVE (\\w+)").matcher(block);
            if (!save.find() || !block.contains("vec4 hook()")) continue;
            List<String> binds = new ArrayList<>();
            Matcher bind = Pattern.compile("//!BIND (\\w+)").matcher(block);
            while (bind.find()) binds.add(bind.group(1));
            saves.add(save.group(1));
            bindLists.add(binds);
            hooks.add(block.substring(block.indexOf("vec4 hook()")));
            textures.put(save.group(1), 0);
        }
        // The file splits every 8-channel layer into two 4-channel passes over the same inputs: drawn as one, the
        // compiler shares their texture reads
        for (int i = 0; i < saves.size(); ) {
            boolean pair = i + 1 < saves.size() && bindLists.get(i).equals(bindLists.get(i + 1));
            List<String> group = pair ? hooks.subList(i, i + 2) : hooks.subList(i, i + 1);
            String[] groupSaves = (pair ? saves.subList(i, i + 2) : saves.subList(i, i + 1)).toArray(new String[0]);
            passes.add(new Pass(groupSaves, bindLists.get(i).toArray(new String[0]),
                    GlesUpscaler.program(VERTEX, fragment(bindLists.get(i), group))));
            i += group.size();
        }
        Pass last = passes.isEmpty() ? null : passes.get(passes.size() - 1);
        if (last == null || !"SUBCONV1".equals(last.saves[last.saves.length - 1]))
            throw new IllegalStateException("FSRCNNX shader layout");
        lumaProgram = GlesUpscaler.program(VERTEX, LUMA);
        lumaSource = GLES31.glGetUniformLocation(lumaProgram, "source");
        combineProgram = GlesUpscaler.program(VERTEX, COMBINE);
        combineSub = GLES31.glGetUniformLocation(combineProgram, "sub");
        combineSource = GLES31.glGetUniformLocation(combineProgram, "source");
        combineLowSize = GLES31.glGetUniformLocation(combineProgram, "lowSize");
        combineOutSize = GLES31.glGetUniformLocation(combineProgram, "outSize");
        textures.put("LUMA", 0);
        int[] id = new int[1];
        GLES31.glGenFramebuffers(1, id, 0);
        framebuffer = id[0];
    }

    /**
     * Passes of the mpv file as one fragment shader with an output per pass: their textures by name, texOff as a
     * textureOffset (the edge clamp is the textures' own), half-float arithmetic like the stored feature maps.
     */
    static String fragment(List<String> binds, List<String> hooks) {
        StringBuilder s = new StringBuilder("#version 310 es\nprecision mediump float; in highp vec2 uv;\n");
        for (int i = 0; i < hooks.size(); i++) s.append("layout(location=").append(i).append(") out vec4 o").append(i).append(";\n");
        for (String b : binds) s.append("uniform mediump sampler2D ").append(b).append(";\n");
        for (int i = 0; i < hooks.size(); i++) {
            s.append(hooks.get(i).replace("vec4 hook()", "vec4 hook" + i + "()")
                    .replaceAll("(\\w+)_texOff\\(vec2\\(([-0-9.]+),\\s*([-0-9.]+)\\)\\)", "textureOffset($1,uv,ivec2(int($2),int($3)))")
                    .replaceAll("(\\w+)_texOff\\(([-0-9.]+)\\)", "texture($1,uv)")
                    // The luma texture holds one channel: float(<read of LUMA>) is its red
                    .replaceAll("float\\((texture(?:Offset)?\\(LUMA,uv(?:,ivec2\\([^)]*\\)\\))?)\\)\\)", "$1).r")).append('\n');
        }
        s.append("void main(){");
        for (int i = 0; i < hooks.size(); i++) s.append(" o").append(i).append("=hook").append(i).append("();");
        return s.append(" }\n").toString();
    }

    private void ensureTextures(int w, int h) {
        if (w == width && h == height) return;
        width = w; height = h;
        for (Map.Entry<String, Integer> e : textures.entrySet()) {
            int id = e.getValue();
            if (id == 0) {
                int[] t = new int[1];
                GLES31.glGenTextures(1, t, 0);
                id = t[0];
                e.setValue(id);
            }
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, id);
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_NEAREST);
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_NEAREST);
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE);
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE);
            boolean luma = e.getKey().equals("LUMA");
            GLES31.glTexImage2D(GLES31.GL_TEXTURE_2D, 0, luma ? GLES31.GL_R16F : GLES31.GL_RGBA16F, w, h, 0,
                    luma ? GLES31.GL_RED : GLES31.GL_RGBA, GLES31.GL_HALF_FLOAT, null);
        }
    }

    private static final int[] ONE_TARGET = {GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_NONE};
    private static final int[] TWO_TARGETS = {GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_COLOR_ATTACHMENT1};

    private void target(String[] saves, int w, int h) {
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, framebuffer);
        GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, textures.get(saves[0]), 0);
        GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT1, GLES31.GL_TEXTURE_2D,
                saves.length > 1 ? textures.get(saves[1]) : 0, 0);
        GLES31.glDrawBuffers(2, saves.length > 1 ? TWO_TARGETS : ONE_TARGET, 0);
        GLES31.glViewport(0, 0, w, h);
    }

    private static final Pattern ES_VERSION = Pattern.compile("OpenGL ES (\\d+)\\.(\\d+)");

    /** Whether a GL_VERSION string is OpenGL ES 3.1 or newer, which the shaders' version line needs. */
    static boolean supportsEs31(String glVersion) {
        return esAtLeast(glVersion, 1);
    }

    /** Whether the context can render into the RGBA16F feature maps: OpenGL ES 3.2, or a float colour buffer extension. */
    static boolean rendersToFloat(String glVersion, String extensions) {
        return esAtLeast(glVersion, 2) || (extensions != null && (extensions.contains("GL_EXT_color_buffer_float")
                || extensions.contains("GL_EXT_color_buffer_half_float")));
    }

    private static boolean esAtLeast(String glVersion, int minor3) {
        if (glVersion == null) return false;
        Matcher m = ES_VERSION.matcher(glVersion);
        if (!m.find()) return false;
        int major = Integer.parseInt(m.group(1)), minor = Integer.parseInt(m.group(2));
        return major > 3 || (major == 3 && minor >= minor3);
    }

    /**
     * Upscales the stream picture {@code source} ({@code w} x {@code h}) into the framebuffer {@code outputFramebuffer},
     * to the rectangle {@code outX}, {@code outY}, {@code outW} x {@code outH}.
     */
    void render(int source, int w, int h, int outputFramebuffer, int outX, int outY, int outW, int outH) {
        ensureTextures(w, h);
        GLES31.glDisable(GLES31.GL_BLEND);
        target(new String[]{"LUMA"}, w, h);
        GLES31.glUseProgram(lumaProgram);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, source);
        GLES31.glUniform1i(lumaSource, 0);
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4);
        for (Pass pass : passes) {
            target(pass.saves, w, h);
            GLES31.glUseProgram(pass.program);
            for (int i = 0; i < pass.binds.length; i++) {
                GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + i);
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures.get(pass.binds[i]));
                GLES31.glUniform1i(pass.samplers[i], i);
            }
            GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4);
        }
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, outputFramebuffer);
        GLES31.glViewport(outX, outY, outW, outH);
        GLES31.glUseProgram(combineProgram);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures.get("SUBCONV1"));
        GLES31.glUniform1i(combineSub, 0);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE1);
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, source);
        GLES31.glUniform1i(combineSource, 1);
        GLES31.glUniform2f(combineLowSize, w, h);
        GLES31.glUniform2f(combineOutSize, outW, outH);
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4);
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0);
    }

    void release() {
        for (Pass pass : passes) GLES31.glDeleteProgram(pass.program);
        GLES31.glDeleteProgram(lumaProgram);
        GLES31.glDeleteProgram(combineProgram);
        for (int id : textures.values()) if (id != 0) GLES31.glDeleteTextures(1, new int[]{id}, 0);
        GLES31.glDeleteFramebuffers(1, new int[]{framebuffer}, 0);
    }
}
