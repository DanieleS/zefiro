package com.limelight.preferences;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class EvenStreamResolutionTest {
    @Test
    public void anOddSideIsRoundedDown() {
        assertEquals(2852, PreferenceConfiguration.evenSide(2853));
        assertEquals(2006, PreferenceConfiguration.evenSide(2007));
    }

    @Test
    public void anEvenSideStaysAndNeverGoesBelowTwo() {
        assertEquals(1920, PreferenceConfiguration.evenSide(1920));
        assertEquals(2, PreferenceConfiguration.evenSide(1));
        assertEquals(2, PreferenceConfiguration.evenSide(0));
    }
}
