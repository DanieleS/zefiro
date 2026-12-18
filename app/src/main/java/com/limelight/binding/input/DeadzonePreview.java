package com.limelight.binding.input;

/**
 * The stick and trigger dead zones of Settings, applied to a reading the way ControllerHandler
 * applies them before sending it, so the controller tester shows what a game would receive.
 */
public final class DeadzonePreview {
    private DeadzonePreview() {
    }

    /**
     * @param inner the stick dead zone setting as a fraction: above 0 cuts a radius, below 0 rescales
     * @param outer the outer dead zone as a fraction, 0 for none
     * @return the stick as sent, {x, y}
     */
    public static float[] stick(float x, float y, float inner, float outer) {
        double magnitude = Math.hypot(x, y);
        if (inner > 0) {
            if (magnitude <= inner) {
                return new float[] {0, 0};
            }
        } else {
            if (magnitude < 0.01) {
                return new float[] {0, 0};
            }
            double normalized = -inner + magnitude * (1 + inner);
            if (normalized < 1) {
                double scale = normalized / magnitude;
                x = (float) (x * scale);
                y = (float) (y * scale);
                magnitude = Math.hypot(x, y);
            }
        }

        float clampedOuter = Math.max(0f, Math.min(0.5f, outer));
        if (clampedOuter > 0f && magnitude > 0) {
            double scale = Math.min(1.0, magnitude / (1.0 - clampedOuter)) / magnitude;
            x = (float) (x * scale);
            y = (float) (y * scale);
        }
        return new float[] {x, y};
    }

    public static float trigger(float value, float deadzone) {
        return value <= deadzone ? 0 : value;
    }
}
