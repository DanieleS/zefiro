package com.limelight.binding.input;

import android.view.KeyEvent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class KeyboardTranslatorTest {
    // Physical keyboards can report keycodes above getMaxKeyCode() or below zero.
    @Test
    public void keyboardMappingIgnoresOutOfBoundsDeviceKeyCodesWithoutCrashing() {
        int maxKeyCode = 315;
        KeyboardTranslator.KeyboardMapping mapping = new KeyboardTranslator.KeyboardMapping(null, maxKeyCode, loc -> {
            if (loc == KeyEvent.KEYCODE_Q) return KeyEvent.KEYCODE_A;
            if (loc == KeyEvent.KEYCODE_A) return KeyEvent.KEYCODE_Q;
            if (loc == KeyEvent.KEYCODE_W) return maxKeyCode + 1;
            if (loc == KeyEvent.KEYCODE_E) return 10000;
            if (loc == KeyEvent.KEYCODE_R) return -1;
            if (loc == KeyEvent.KEYCODE_T) return maxKeyCode;
            return KeyEvent.KEYCODE_UNKNOWN;
        });

        assertEquals(KeyEvent.KEYCODE_Q, mapping.getQwertyKeyCodeForDeviceKeyCode(KeyEvent.KEYCODE_A));
        assertEquals(KeyEvent.KEYCODE_A, mapping.getQwertyKeyCodeForDeviceKeyCode(KeyEvent.KEYCODE_Q));
        assertEquals(KeyEvent.KEYCODE_T, mapping.getQwertyKeyCodeForDeviceKeyCode(maxKeyCode));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(KeyEvent.KEYCODE_UNKNOWN));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(maxKeyCode + 1));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(10000));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(-1));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(Integer.MIN_VALUE));
        assertEquals(KeyEvent.KEYCODE_UNKNOWN, mapping.getQwertyKeyCodeForDeviceKeyCode(Integer.MAX_VALUE));
    }
}
