package com.limelight.utils;

import android.os.Build;
import android.view.InputDevice;
import android.view.View;

/**
 * Input at once instead of with the display's next refresh. Android holds moves back until then (sticks, analog triggers, a D-pad reported as
 * an axis, pointers), which adds half a refresh on average.
 *
 * Ask in {@code Activity.onAttachedToWindow()}, never in {@code onCreate()}: before Android 14 a request made before the window exists stays on
 * the view and never reaches the window (AOSP b2a805df9f), so sticks waited although it had been asked for.
 */
public final class UnbufferedInput {
    private static final int EVERYTHING =
            InputDevice.SOURCE_CLASS_BUTTON | // Keyboards
            InputDevice.SOURCE_CLASS_JOYSTICK | // Gamepads
            InputDevice.SOURCE_CLASS_POINTER | // Touchscreens and mice (w/o pointer capture)
            InputDevice.SOURCE_CLASS_POSITION | // Touchpads
            InputDevice.SOURCE_CLASS_TRACKBALL; // Mice (pointer capture)

    private UnbufferedInput() {
    }

    /** For each of [views], which is attached. The same value a second time is ignored by the system, so it is taken back first. */
    public static void request(View... views) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        for (View view : views) {
            if (view == null) continue;
            view.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_NONE);
            view.requestUnbufferedDispatch(EVERYTHING);
        }
    }
}
