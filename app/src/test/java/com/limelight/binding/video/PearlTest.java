package com.limelight.binding.video;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class PearlTest {
    @Test
    public void needsOpenGlEs31() {
        assertFalse(Pearl.supportsEs31(null));
        assertFalse(Pearl.supportsEs31("OpenGL ES 3.0 V@0502.0"));
        assertFalse(Pearl.supportsEs31("garbage"));
        assertTrue(Pearl.supportsEs31("OpenGL ES 3.1 Mesa 24.0"));
        assertTrue(Pearl.supportsEs31("OpenGL ES 3.2 V@0615.0"));
    }

    @Test
    public void needsFloatRenderTargets() {
        assertFalse(Pearl.rendersToFloat("OpenGL ES 3.1", "GL_OES_texture_float"));
        assertFalse(Pearl.rendersToFloat(null, null));
        assertTrue(Pearl.rendersToFloat("OpenGL ES 3.1", "GL_EXT_color_buffer_float GL_OES_foo"));
        assertTrue(Pearl.rendersToFloat("OpenGL ES 3.2 V@0615.0", ""));
    }

    @Test
    public void networkFileTurnsIntoGles31Passes() throws Exception {
        String file = new String(Files.readAllBytes(Paths.get("src/main/assets/fsrcnnx/FSRCNNX_x2_8-0-4-1.glsl")), StandardCharsets.UTF_8);
        assertTrue(file.contains("//!SAVE SUBCONV1"));
        String hook = file.substring(file.indexOf("vec4 hook()"), file.indexOf("//!HOOK", file.indexOf("vec4 hook()")));
        String shader = Pearl.fragment(Arrays.asList("LUMA"), Collections.singletonList(hook));
        assertTrue(shader.startsWith("#version 310 es"));
        assertTrue(shader.contains("uniform mediump sampler2D LUMA;"));
        assertTrue(shader.contains("textureOffset(LUMA,uv,ivec2("));
        assertFalse(shader.contains("_texOff"));
    }
}
