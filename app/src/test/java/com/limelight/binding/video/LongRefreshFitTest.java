package com.limelight.binding.video;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;

public class LongRefreshFitTest {
    @Test
    public void findsTheRateOverALongStretchDespiteNoisyVsyncs() {
        Random random = new Random(3);
        double period = 1e9 / 119.97;
        long start = 987_654_321_000L;
        LongRefreshFit fit = new LongRefreshFit(120);
        for (int second = 0; second <= 90; second++) {
            long vsyncs = Math.round(second * 1e9 / period);
            long jitter = (long) ((random.nextDouble() * 2 - 1) * 200_000);
            fit.add(start + Math.round(vsyncs * period) + jitter);
        }
        assertEquals(119.97, fit.hz(), 0.002);
    }

    @Test
    public void givesNothingBeforeThirtySeconds() {
        double period = 1e9 / 120.0;
        LongRefreshFit fit = new LongRefreshFit(120);
        for (int second = 0; second <= 10; second++) {
            fit.add(Math.round(second * 120 * period));
        }
        assertEquals(0, fit.hz(), 0);
    }
}
