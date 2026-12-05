package com.limelight.binding.input;

import com.limelight.utils.Vector2d;

import org.junit.Test;

import static org.junit.Assert.*;

public class StickOuterDeadzoneTest {
    private static Vector2d apply(float x, float y, float outer) {
        Vector2d v = new Vector2d();
        v.initialize(x, y);
        ControllerHandler.applyStickOuterDeadzone(v, outer);
        return v;
    }

    @Test
    public void zeroLeavesTheStickUntouched() {
        Vector2d v = apply(0.3f, 0.4f, 0f);
        assertEquals(0.3f, v.getX(), 1e-6);
        assertEquals(0.4f, v.getY(), 1e-6);
    }

    @Test
    public void saturatesBeforeThePhysicalEdgeAndKeepsTheDirection() {
        Vector2d v = apply(0.48f, -0.64f, 0.2f);
        assertEquals(0.6f, v.getX(), 1e-5);
        assertEquals(-0.8f, v.getY(), 1e-5);
        Vector2d beyond = apply(0.9f, 0f, 0.2f);
        assertEquals(1f, beyond.getX(), 1e-5);
    }

    @Test
    public void centreStaysAtZero() {
        Vector2d v = apply(0f, 0f, 0.3f);
        assertEquals(0f, v.getX(), 0);
        assertEquals(0f, v.getY(), 0);
    }
}
