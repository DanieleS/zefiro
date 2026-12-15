package com.limelight.binding.input;

import android.app.Activity;
import android.content.ComponentName;
import android.util.SparseArray;

import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.ControllerPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.shadows.ShadowMoonBridge;
import com.limelight.ui.GameGestures;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.lang.reflect.Field;

import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.robolectric.Shadows.shadowOf;

/**
 * Mouse emulation (A = left click, B = right click): a click held when the pad disconnects or
 * emulation is turned off must be released on the host.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {33}, shadows = {ShadowMoonBridge.class})
@LooperMode(LooperMode.Mode.PAUSED)
public class ControllerMouseEmulationReleaseTest {
    private static final int DEVICE_ID = 7;

    private NvConnection conn;
    private ControllerHandler handler;
    private ControllerHandler.InputDeviceContext pad;

    @Before
    public void setUp() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        // The SHIELD controller service is not there to bind to
        shadowOf(activity.getApplication()).declareComponentUnbindable(new ComponentName(
                "com.nvidia.blakepairing", "com.nvidia.blakepairing.AccessoryService"));
        conn = mock(NvConnection.class);
        PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(activity);
        handler = new ControllerHandler(activity, conn, mock(GameGestures.class), prefs);

        // Register the default context as a connected pad so that the test can disconnect it
        Field defaultField = ControllerHandler.class.getDeclaredField("defaultContext");
        defaultField.setAccessible(true);
        pad = (ControllerHandler.InputDeviceContext) defaultField.get(handler);
        Field contextsField = ControllerHandler.class.getDeclaredField("inputDeviceContexts");
        contextsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        SparseArray<ControllerHandler.InputDeviceContext> contexts =
                (SparseArray<ControllerHandler.InputDeviceContext>) contextsField.get(handler);
        contexts.put(DEVICE_ID, pad);
        pad.toggleMouseEmulation();
    }

    @After
    public void tearDown() {
        pad.destroy();
    }

    @Test
    public void heldClickIsReleasedWhenThePadDisconnects() {
        pad.mouseEmulationLastInputMap = ControllerPacket.A_FLAG;
        handler.onInputDeviceRemoved(DEVICE_ID);
        verify(conn, times(1)).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        verify(conn, never()).sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
    }

    @Test
    public void heldClicksAreReleasedWhenEmulationTurnsOff() {
        pad.mouseEmulationLastInputMap = ControllerPacket.A_FLAG | ControllerPacket.B_FLAG;
        pad.toggleMouseEmulation();
        verify(conn, times(1)).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        verify(conn, times(1)).sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
    }

    @Test
    public void nothingIsReleasedWhenNoClickIsHeld() {
        handler.onInputDeviceRemoved(DEVICE_ID);
        verify(conn, never()).sendMouseButtonUp(anyByte());
    }
}
