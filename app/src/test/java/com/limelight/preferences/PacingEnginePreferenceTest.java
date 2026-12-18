package com.limelight.preferences;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PacingEnginePreferenceTest {
    @Test
    public void theCurrentPacingIsTheDefaultAndTheKeyIsStable() {
        assertEquals("list_pacing_engine", PreferenceConfiguration.PACING_ENGINE_PREF_STRING);
        assertEquals("current", PreferenceConfiguration.DEFAULT_PACING_ENGINE);
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT,
                PreferenceConfiguration.pacingEngineOf(PreferenceConfiguration.DEFAULT_PACING_ENGINE));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, new PreferenceConfiguration().pacingEngine);
    }

    @Test
    public void eachStoredValueSelectsItsEngine() {
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, PreferenceConfiguration.pacingEngineOf("current"));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_SMOOTHEST, PreferenceConfiguration.pacingEngineOf("smoothest"));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_LOWEST_LATENCY,
                PreferenceConfiguration.pacingEngineOf("lowest-latency"));
    }

    @Test
    public void anythingUnknownKeepsTheCurrentPacing() {
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, PreferenceConfiguration.pacingEngineOf(null));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, PreferenceConfiguration.pacingEngineOf(""));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, PreferenceConfiguration.pacingEngineOf("Smoothest"));
        assertEquals(PreferenceConfiguration.PACING_ENGINE_CURRENT, PreferenceConfiguration.pacingEngineOf("2"));
    }
}
