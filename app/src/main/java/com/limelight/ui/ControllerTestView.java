package com.limelight.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.SparseBooleanArray;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.color.MaterialColors;
import com.limelight.binding.input.ControllerButtonMap;
import com.limelight.binding.input.DeadzonePreview;

/**
 * A hand-drawn gamepad that shows a controller's live input: both sticks with the dead zones of
 * Settings (raw reading hollow, what a game would receive filled), both triggers, the buttons and
 * the D-pad. A tap on a button or a stick click asks the owner to remap it.
 */
public class ControllerTestView extends View {
    public interface Listener {
        /** The user tapped the button with this Android key code. */
        void onButtonTapped(int keyCode);
    }

    private static final String[] LABELS = new String[111];
    static {
        LABELS[ControllerButtonMap.BUTTON_A] = "A";
        LABELS[ControllerButtonMap.BUTTON_B] = "B";
        LABELS[ControllerButtonMap.BUTTON_X] = "X";
        LABELS[ControllerButtonMap.BUTTON_Y] = "Y";
        LABELS[ControllerButtonMap.BUTTON_L1] = "LB";
        LABELS[ControllerButtonMap.BUTTON_R1] = "RB";
        LABELS[ControllerButtonMap.BUTTON_THUMBL] = "L3";
        LABELS[ControllerButtonMap.BUTTON_THUMBR] = "R3";
        LABELS[ControllerButtonMap.BUTTON_START] = "Start";
        LABELS[ControllerButtonMap.BUTTON_SELECT] = "Select";
        LABELS[ControllerButtonMap.BUTTON_MODE] = "Mode";
    }

    /** Short name of a button or target, for the map's arrows and the remap dialog. */
    @NonNull
    public static String labelFor(int keyCode) {
        if (keyCode >= 0 && keyCode < LABELS.length && LABELS[keyCode] != null) {
            return LABELS[keyCode];
        }
        return "";
    }

    // A tappable circle in the view's layout space (fractions of the width and the height)
    private static final class Spot {
        final int keyCode;
        final float cx, cy, radius; // radius is a fraction of the smaller side
        Spot(int keyCode, float cx, float cy, float radius) {
            this.keyCode = keyCode;
            this.cx = cx;
            this.cy = cy;
            this.radius = radius;
        }
    }

    private static final float BUTTON_RADIUS = 0.07f, STICK_RADIUS = 0.15f;
    private static final Spot[] SPOTS = {
            new Spot(ControllerButtonMap.BUTTON_THUMBL, 0.27f, 0.47f, STICK_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_THUMBR, 0.60f, 0.78f, STICK_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_Y, 0.82f, 0.30f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_A, 0.82f, 0.62f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_X, 0.73f, 0.46f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_B, 0.91f, 0.46f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_L1, 0.20f, 0.12f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_R1, 0.80f, 0.12f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_SELECT, 0.40f, 0.30f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_MODE, 0.50f, 0.18f, BUTTON_RADIUS),
            new Spot(ControllerButtonMap.BUTTON_START, 0.60f, 0.30f, BUTTON_RADIUS),
    };
    private static final float LEFT_STICK_X = 0.27f, LEFT_STICK_Y = 0.47f;
    private static final float RIGHT_STICK_X = 0.60f, RIGHT_STICK_Y = 0.78f;

    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final SparseBooleanArray pressed = new SparseBooleanArray();

    private final int onSurface, accent, muted, warning;

    private float leftX, leftY, rightX, rightY, leftTrigger, rightTrigger;
    private int hatX, hatY;
    private float innerDeadzone, outerDeadzone, triggerDeadzone;
    private ControllerButtonMap map = new ControllerButtonMap();
    @Nullable
    private Listener listener;

    public ControllerTestView(Context context) {
        this(context, null);
    }

    public ControllerTestView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface);
        accent = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary);
        muted = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline);
        warning = MaterialColors.getColor(this, com.google.android.material.R.attr.colorError);
        float density = context.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2 * density);
        fill.setStyle(Paint.Style.FILL);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(12 * density);
        setFocusable(false);
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    /** The dead zones as fractions, as the settings store them divided by 100. */
    public void setDeadzones(float inner, float outer, float trigger) {
        innerDeadzone = inner;
        outerDeadzone = outer;
        triggerDeadzone = trigger;
        invalidate();
    }

    public void setButtonMap(@NonNull ControllerButtonMap map) {
        this.map = map;
        invalidate();
    }

    public void setSticks(float lx, float ly, float rx, float ry) {
        leftX = lx;
        leftY = ly;
        rightX = rx;
        rightY = ry;
        invalidate();
    }

    public void setTriggers(float left, float right) {
        leftTrigger = left;
        rightTrigger = right;
        invalidate();
    }

    public void setHat(int x, int y) {
        hatX = x;
        hatY = y;
        invalidate();
    }

    public void setPressed(int keyCode, boolean down) {
        pressed.put(keyCode, down);
        invalidate();
    }

    /** Forgets every reading, for a controller that went away. */
    public void clearInput() {
        pressed.clear();
        leftX = leftY = rightX = rightY = leftTrigger = rightTrigger = 0;
        hatX = hatY = 0;
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        float w = getWidth(), h = getHeight(), side = Math.min(w, h);
        drawStick(canvas, LEFT_STICK_X * w, LEFT_STICK_Y * h, STICK_RADIUS * side, leftX, leftY,
                pressed.get(ControllerButtonMap.BUTTON_THUMBL), ControllerButtonMap.BUTTON_THUMBL);
        drawStick(canvas, RIGHT_STICK_X * w, RIGHT_STICK_Y * h, STICK_RADIUS * side, rightX, rightY,
                pressed.get(ControllerButtonMap.BUTTON_THUMBR), ControllerButtonMap.BUTTON_THUMBR);
        drawTrigger(canvas, 0.04f * w, 0.05f * h, 0.07f * w, 0.5f * h, leftTrigger);
        drawTrigger(canvas, 0.89f * w, 0.05f * h, 0.07f * w, 0.5f * h, rightTrigger);
        drawDpad(canvas, 0.12f * w, 0.78f * h, 0.07f * side);
        for (Spot spot : SPOTS) {
            if (spot.keyCode == ControllerButtonMap.BUTTON_THUMBL || spot.keyCode == ControllerButtonMap.BUTTON_THUMBR) {
                continue;
            }
            drawButton(canvas, spot, w, h, side);
        }
    }

    private void drawStick(Canvas canvas, float cx, float cy, float r, float x, float y,
                           boolean clicked, int keyCode) {
        stroke.setColor(muted);
        if (clicked) {
            fill.setColor(accent);
            fill.setAlpha(60);
            canvas.drawCircle(cx, cy, r, fill);
        }
        canvas.drawCircle(cx, cy, r, stroke);
        // Inner dead zone radius, and where the outer dead zone starts
        if (innerDeadzone > 0) {
            stroke.setColor(warning);
            canvas.drawCircle(cx, cy, r * Math.min(1f, innerDeadzone), stroke);
        }
        if (outerDeadzone > 0) {
            stroke.setColor(warning);
            canvas.drawCircle(cx, cy, r * (1f - Math.min(0.5f, outerDeadzone)), stroke);
        }
        float[] sent = DeadzonePreview.stick(x, y, innerDeadzone, outerDeadzone);
        float[] raw = clampToCircle(x, y);
        float[] out = clampToCircle(sent[0], sent[1]);
        float dot = r * 0.14f;
        stroke.setColor(onSurface);
        canvas.drawCircle(cx + raw[0] * r, cy + raw[1] * r, dot, stroke);
        fill.setColor(accent);
        fill.setAlpha(255);
        canvas.drawCircle(cx + out[0] * r, cy + out[1] * r, dot * 0.7f, fill);

        text.setColor(onSurface);
        text.setTextSize(r * 0.22f);
        canvas.drawText(String.format(java.util.Locale.US, "%+.2f %+.2f", x, y), cx, cy + r + text.getTextSize() * 1.3f, text);
        drawRemapNote(canvas, keyCode, cx, cy - r - text.getTextSize() * 0.4f);
    }

    private static float[] clampToCircle(float x, float y) {
        double magnitude = Math.hypot(x, y);
        if (magnitude > 1) {
            return new float[] {(float) (x / magnitude), (float) (y / magnitude)};
        }
        return new float[] {x, y};
    }

    private void drawTrigger(Canvas canvas, float left, float top, float width, float height, float value) {
        rect.set(left, top, left + width, top + height);
        stroke.setColor(muted);
        canvas.drawRoundRect(rect, width / 4, width / 4, stroke);
        float clamped = Math.max(0f, Math.min(1f, value));
        float sent = DeadzonePreview.trigger(clamped, triggerDeadzone);
        // Raw travel dimmed, what a game receives in full
        fill.setColor(accent);
        fill.setAlpha(80);
        canvas.drawRect(left, top + height * (1 - clamped), left + width, top + height, fill);
        fill.setAlpha(255);
        canvas.drawRect(left, top + height * (1 - sent), left + width, top + height, fill);
        if (triggerDeadzone > 0) {
            stroke.setColor(warning);
            float y = top + height * (1 - Math.min(1f, triggerDeadzone));
            canvas.drawLine(left, y, left + width, y, stroke);
        }
        text.setColor(onSurface);
        text.setTextSize(width * 0.28f);
        canvas.drawText(String.format(java.util.Locale.US, "%.2f", value), left + width / 2, top + height + text.getTextSize() * 1.4f, text);
    }

    private void drawDpad(Canvas canvas, float cx, float cy, float arm) {
        drawPadArm(canvas, cx, cy - arm, arm, hatY < 0);
        drawPadArm(canvas, cx, cy + arm, arm, hatY > 0);
        drawPadArm(canvas, cx - arm, cy, arm, hatX < 0);
        drawPadArm(canvas, cx + arm, cy, arm, hatX > 0);
    }

    private void drawPadArm(Canvas canvas, float cx, float cy, float size, boolean lit) {
        rect.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2);
        if (lit) {
            fill.setColor(accent);
            fill.setAlpha(255);
            canvas.drawRoundRect(rect, size / 5, size / 5, fill);
        }
        stroke.setColor(muted);
        canvas.drawRoundRect(rect, size / 5, size / 5, stroke);
    }

    private void drawButton(Canvas canvas, Spot spot, float w, float h, float side) {
        float cx = spot.cx * w, cy = spot.cy * h, r = spot.radius * side;
        boolean down = pressed.get(spot.keyCode);
        if (down) {
            fill.setColor(accent);
            fill.setAlpha(255);
            canvas.drawCircle(cx, cy, r, fill);
        }
        stroke.setColor(map.map(spot.keyCode) == ControllerButtonMap.UNMAPPED ? muted : accent);
        canvas.drawCircle(cx, cy, r, stroke);
        text.setColor(down ? MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimary) : onSurface);
        text.setTextSize(r * 0.6f);
        canvas.drawText(labelFor(spot.keyCode), cx, cy + text.getTextSize() * 0.35f, text);
        text.setColor(onSurface);
        text.setTextSize(r * 0.5f);
        drawRemapNote(canvas, spot.keyCode, cx, cy + r + text.getTextSize() * 1.2f);
    }

    // "-> B" under a remapped button, "-> off" under a disabled one
    private void drawRemapNote(Canvas canvas, int keyCode, float cx, float y) {
        int target = map.map(keyCode);
        if (target == ControllerButtonMap.UNMAPPED) {
            return;
        }
        text.setColor(accent);
        canvas.drawText("→ " + (target == ControllerButtonMap.DISABLED ? "off" : labelFor(target)), cx, y, text);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            return true;
        }
        if (event.getActionMasked() != MotionEvent.ACTION_UP) {
            return super.onTouchEvent(event);
        }
        int hit = hitTest(event.getX(), event.getY());
        if (hit == ControllerButtonMap.DISABLED) {
            return true;
        }
        performClick();
        if (listener != null) {
            listener.onButtonTapped(hit);
        }
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    /** The button under a point, or DISABLED (0) when there is none. Buttons win over the sticks. */
    private int hitTest(float x, float y) {
        float w = getWidth(), h = getHeight(), side = Math.min(w, h);
        int best = ControllerButtonMap.DISABLED;
        float bestDistance = Float.MAX_VALUE;
        for (Spot spot : SPOTS) {
            float distance = (float) Math.hypot(x - spot.cx * w, y - spot.cy * h);
            // A button counts a little beyond its edge so it is easy to hit with a finger
            if (distance <= spot.radius * side * 1.25f && distance < bestDistance) {
                best = spot.keyCode;
                bestDistance = distance;
            }
        }
        return best;
    }
}
