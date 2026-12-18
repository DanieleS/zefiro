package com.limelight.binding.input;

import org.junit.Test;

import static org.junit.Assert.*;

public class DeadzonePreviewTest {
    @Test
    public void aStickInsideTheDeadzoneReadsAsCentered() {
        float[] out = DeadzonePreview.stick(0.04f, 0.03f, 0.05f, 0f);
        assertEquals(0f, out[0], 0);
        assertEquals(0f, out[1], 0);
    }

    @Test
    public void aStickOutsideAPositiveDeadzoneIsPassedRaw() {
        float[] out = DeadzonePreview.stick(0.5f, 0f, 0.05f, 0f);
        assertEquals(0.5f, out[0], 1e-6f);
        assertEquals(0f, out[1], 1e-6f);
    }

    @Test
    public void aNegativeDeadzoneRescalesAndKeepsDirection() {
        float[] out = DeadzonePreview.stick(0.5f, 0.5f, -0.2f, 0f);
        assertTrue(out[0] > 0.5f);
        assertEquals(out[0], out[1], 1e-6f);
    }

    @Test
    public void theOuterDeadzoneReachesFullDeflectionEarly() {
        float[] out = DeadzonePreview.stick(0.9f, 0f, 0f, 0.1f);
        assertEquals(1f, out[0], 1e-6f);
    }

    @Test
    public void triggersBelowTheDeadzoneReadAsReleased() {
        assertEquals(0f, DeadzonePreview.trigger(0.02f, 0.02f), 0);
        assertEquals(0.5f, DeadzonePreview.trigger(0.5f, 0.02f), 0);
    }
}
