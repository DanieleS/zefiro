package com.limelight.preferences;

import android.os.Bundle;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.limelight.R;
import com.limelight.binding.input.ControllerButtonMap;
import com.limelight.ui.ControllerTestView;
import com.limelight.utils.UiHelper;

/**
 * Shows a connected controller's input live, with the dead zones of Settings applied, and lets the
 * user remap a button by tapping it. Nothing is sent to a host: this runs without a stream.
 * A remapping is saved for the controller model and applies in every stream.
 */
public class ControllerTestActivity extends AppCompatActivity implements ControllerTestView.Listener {
    private ControllerTestView padView;
    private TextView deviceText;
    private MaterialButton resetButton;

    private InputDevice activeDevice;
    private String deviceKey;
    private ControllerButtonMap buttonMap = new ControllerButtonMap();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildLayout();
        UiHelper.notifyNewRootView(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Settings may have changed since the last time this was shown
        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(this);
        padView.setDeadzones(prefs.deadzonePercentage / 100f, prefs.stickOuterDeadzonePercentage / 100f,
                prefs.triggerDeadzonePercentage / 100f);
    }

    private void buildLayout() {
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.title_controller_tester);
        title.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        deviceText = new TextView(this);
        deviceText.setText(R.string.controller_tester_waiting);
        root.addView(deviceText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        padView = new ControllerTestView(this);
        padView.setListener(this);
        root.addView(padView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);

        resetButton = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        resetButton.setText(R.string.controller_tester_reset);
        resetButton.setOnClickListener(v -> resetMapping());
        resetButton.setEnabled(false);
        actions.addView(resetButton);

        MaterialButton close = new MaterialButton(this);
        close.setText(R.string.controller_tester_close);
        close.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeParams.setMarginStart(pad / 2);
        actions.addView(close, closeParams);

        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private static boolean isGamepad(InputDevice device) {
        if (device == null) {
            return false;
        }
        int sources = device.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    // The controller the readings come from: the last one that sent input
    private void trackDevice(InputDevice device) {
        if (device == null || device == activeDevice) {
            return;
        }
        String key = ControllerButtonMap.deviceKey(device.getVendorId(), device.getProductId(), device.getName());
        if (!key.equals(deviceKey)) {
            padView.clearInput();
            deviceKey = key;
            buttonMap = ControllerButtonMap.load(this, key);
            padView.setButtonMap(buttonMap);
            resetButton.setEnabled(!buttonMap.isEmpty());
        }
        activeDevice = device;
        deviceText.setText(getString(R.string.controller_tester_device, device.getName()));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        InputDevice device = event.getDevice();
        if (keyCode == KeyEvent.KEYCODE_BACK || !isGamepad(device)
                || !(KeyEvent.isGamepadButton(keyCode) || isDpadKey(keyCode))) {
            return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE) {
            return true;
        }
        trackDevice(device);
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (isDpadKey(keyCode)) {
            padView.setHat(down ? hatX(keyCode) : 0, down ? hatY(keyCode) : 0);
        } else {
            padView.setPressed(keyCode, down);
        }
        return true;
    }

    private static boolean isDpadKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private static int hatX(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
    }

    private static int hatY(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        InputDevice device = event.getDevice();
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                || event.getAction() != MotionEvent.ACTION_MOVE || device == null) {
            return super.dispatchGenericMotionEvent(event);
        }
        trackDevice(device);

        // A second stick is Z/RZ on most pads and RX/RY on others, as ControllerHandler finds it
        boolean zStick = hasAxis(device, MotionEvent.AXIS_Z) && hasAxis(device, MotionEvent.AXIS_RZ);
        int rightXAxis = zStick ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RX;
        int rightYAxis = zStick ? MotionEvent.AXIS_RZ : MotionEvent.AXIS_RY;
        padView.setSticks(
                event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y),
                event.getAxisValue(rightXAxis), event.getAxisValue(rightYAxis));

        float left, right;
        if (hasAxis(device, MotionEvent.AXIS_LTRIGGER) && hasAxis(device, MotionEvent.AXIS_RTRIGGER)) {
            left = event.getAxisValue(MotionEvent.AXIS_LTRIGGER);
            right = event.getAxisValue(MotionEvent.AXIS_RTRIGGER);
        } else if (hasAxis(device, MotionEvent.AXIS_BRAKE) && hasAxis(device, MotionEvent.AXIS_GAS)) {
            left = event.getAxisValue(MotionEvent.AXIS_BRAKE);
            right = event.getAxisValue(MotionEvent.AXIS_GAS);
        } else if (!zStick && hasAxis(device, MotionEvent.AXIS_Z) && hasAxis(device, MotionEvent.AXIS_RZ)) {
            left = event.getAxisValue(MotionEvent.AXIS_Z);
            right = event.getAxisValue(MotionEvent.AXIS_RZ);
        } else {
            left = right = 0;
        }
        padView.setTriggers(left, right);

        padView.setHat(Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X)),
                Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y)));
        return true;
    }

    private static boolean hasAxis(InputDevice device, int axis) {
        return device.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK) != null;
    }

    @Override
    public void onButtonTapped(int keyCode) {
        if (deviceKey == null) {
            deviceText.setText(R.string.controller_tester_need_input);
            return;
        }
        final int[] targets = ControllerButtonMap.TARGETS;
        // The first row puts the button back to its own function
        String[] items = new String[targets.length + 1];
        items[0] = getString(R.string.controller_tester_default);
        for (int i = 0; i < targets.length; i++) {
            items[i + 1] = targets[i] == ControllerButtonMap.DISABLED
                    ? getString(R.string.controller_tester_disabled)
                    : ControllerTestView.labelFor(targets[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.controller_tester_remap_title, ControllerTestView.labelFor(keyCode)))
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        buttonMap.clear(keyCode);
                    } else {
                        buttonMap.set(keyCode, targets[which - 1]);
                    }
                    saveMapping();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void resetMapping() {
        buttonMap.clearAll();
        saveMapping();
    }

    private void saveMapping() {
        buttonMap.save(this, deviceKey);
        padView.setButtonMap(buttonMap);
        resetButton.setEnabled(!buttonMap.isEmpty());
    }
}
