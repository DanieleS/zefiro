package com.limelight.preferences;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FrameGenerationPreferenceTest {
    @Test
    public void frameGenerationIsOffByDefault() {
        assertEquals("list_frame_generation", PreferenceConfiguration.FRAME_GENERATION_PREF_STRING);
        assertEquals(1, new PreferenceConfiguration().frameGeneration);
    }

    @Test
    public void onlyTwoToFourTurnItOn() {
        assertEquals(1, PreferenceConfiguration.parseFrameGeneration("1"));
        assertEquals(2, PreferenceConfiguration.parseFrameGeneration("2"));
        assertEquals(3, PreferenceConfiguration.parseFrameGeneration("3"));
        assertEquals(4, PreferenceConfiguration.parseFrameGeneration("4"));
        assertEquals(1, PreferenceConfiguration.parseFrameGeneration("5"));
        assertEquals(1, PreferenceConfiguration.parseFrameGeneration("0"));
        assertEquals(1, PreferenceConfiguration.parseFrameGeneration("off"));
        assertEquals(1, PreferenceConfiguration.parseFrameGeneration(null));
    }
}
