package com.limelight.binding.input;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * User-defined button remapping for one controller model. Keys and values are Android key codes;
 * {@link #DISABLED} swallows the button. Kept free of android.view so it runs on the JVM.
 */
public final class ControllerButtonMap {
    private static final String PREFERENCES = "ControllerButtonMaps";

    public static final int UNMAPPED = Integer.MIN_VALUE;
    public static final int DISABLED = 0; // KeyEvent.KEYCODE_UNKNOWN

    // KeyEvent constants, kept literal so this class stays testable on the JVM
    public static final int BUTTON_A = 96, BUTTON_B = 97, BUTTON_X = 99, BUTTON_Y = 100,
            BUTTON_L1 = 102, BUTTON_R1 = 103, BUTTON_THUMBL = 106, BUTTON_THUMBR = 107,
            BUTTON_START = 108, BUTTON_SELECT = 109, BUTTON_MODE = 110;

    /** Buttons that can be remapped and that a mapping may send, in display order. */
    public static final int[] TARGETS = {
            BUTTON_A, BUTTON_B, BUTTON_X, BUTTON_Y, BUTTON_L1, BUTTON_R1,
            BUTTON_THUMBL, BUTTON_THUMBR, BUTTON_START, BUTTON_SELECT, BUTTON_MODE,
            DISABLED
    };

    private final TreeMap<Integer, Integer> mappings = new TreeMap<>();

    /**
     * Digital buttons only. D-pad and trigger keys are left alone because their hat/axis
     * events would still arrive alongside a remapped key event.
     */
    public static boolean isRemappableSource(int keyCode) {
        for (int button : TARGETS) {
            if (button != DISABLED && button == keyCode) {
                return true;
            }
        }
        return false;
    }

    public static boolean isTarget(int keyCode) {
        for (int target : TARGETS) {
            if (target == keyCode) {
                return true;
            }
        }
        return false;
    }

    /** Groups identical controller models; falls back to the device name when IDs are missing. */
    public static String deviceKey(int vendorId, int productId, String name) {
        if (vendorId != 0 || productId != 0) {
            return String.format(Locale.ROOT, "usb:%04x:%04x", vendorId & 0xFFFF, productId & 0xFFFF);
        }
        return "name:" + (name == null ? "" : name.trim());
    }

    /** What {@code keyCode} is sent as, or {@link #UNMAPPED} when it has no mapping. */
    public int map(int keyCode) {
        Integer target = mappings.get(keyCode);
        return target == null ? UNMAPPED : target;
    }

    /** Sends {@code source} as {@code target}; mapping a button to itself clears it. */
    public void set(int source, int target) {
        if (!isRemappableSource(source) || !isTarget(target)) {
            return;
        }
        if (source == target) {
            mappings.remove(source);
        } else {
            mappings.put(source, target);
        }
    }

    public void clear(int source) {
        mappings.remove(source);
    }

    public void clearAll() {
        mappings.clear();
    }

    public boolean isEmpty() {
        return mappings.isEmpty();
    }

    /** {@code source:target,source:target}, in key order. */
    public String serialize() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<Integer, Integer> entry : mappings.entrySet()) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(entry.getKey()).append(':').append(entry.getValue());
        }
        return out.toString();
    }

    /** Reads {@link #serialize()}'s form, skipping entries that are malformed or not valid. */
    public static ControllerButtonMap parse(String text) {
        ControllerButtonMap map = new ControllerButtonMap();
        if (text == null || text.isEmpty()) {
            return map;
        }
        for (String entry : text.split(",")) {
            String[] parts = entry.split(":");
            if (parts.length != 2) {
                continue;
            }
            try {
                map.set(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException ignored) {
                // A damaged entry only loses itself
            }
        }
        return map;
    }

    public static ControllerButtonMap load(Context context, String deviceKey) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return parse(prefs.getString(deviceKey, null));
    }

    public void save(Context context, String deviceKey) {
        SharedPreferences.Editor editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit();
        if (mappings.isEmpty()) {
            editor.remove(deviceKey);
        } else {
            editor.putString(deviceKey, serialize());
        }
        editor.apply();
    }
}
