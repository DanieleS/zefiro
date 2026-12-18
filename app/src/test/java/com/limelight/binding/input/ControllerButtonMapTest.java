package com.limelight.binding.input;

import org.junit.Test;

import static org.junit.Assert.*;

public class ControllerButtonMapTest {
    @Test
    public void anUnmappedButtonReportsUnmapped() {
        assertEquals(ControllerButtonMap.UNMAPPED, new ControllerButtonMap().map(ControllerButtonMap.BUTTON_A));
    }

    @Test
    public void aMappingSendsTheTarget() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(ControllerButtonMap.BUTTON_A, ControllerButtonMap.BUTTON_X);
        assertEquals(ControllerButtonMap.BUTTON_X, map.map(ControllerButtonMap.BUTTON_A));
    }

    @Test
    public void mappingAButtonToItselfClearsIt() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(ControllerButtonMap.BUTTON_A, ControllerButtonMap.BUTTON_X);
        map.set(ControllerButtonMap.BUTTON_A, ControllerButtonMap.BUTTON_A);
        assertTrue(map.isEmpty());
    }

    @Test
    public void disabledSwallowsTheButton() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(ControllerButtonMap.BUTTON_Y, ControllerButtonMap.DISABLED);
        assertEquals(ControllerButtonMap.DISABLED, map.map(ControllerButtonMap.BUTTON_Y));
    }

    @Test
    public void dpadAndTriggerKeysCannotBeRemapped() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(19, ControllerButtonMap.BUTTON_A); // DPAD_UP
        map.set(104, ControllerButtonMap.BUTTON_A); // BUTTON_L2
        assertTrue(map.isEmpty());
    }

    @Test
    public void aTargetThatIsNotAButtonIsRefused() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(ControllerButtonMap.BUTTON_A, 19);
        assertTrue(map.isEmpty());
    }

    @Test
    public void serializeAndParseRoundTrip() {
        ControllerButtonMap map = new ControllerButtonMap();
        map.set(ControllerButtonMap.BUTTON_A, ControllerButtonMap.BUTTON_B);
        map.set(ControllerButtonMap.BUTTON_START, ControllerButtonMap.DISABLED);
        ControllerButtonMap copy = ControllerButtonMap.parse(map.serialize());
        assertEquals(ControllerButtonMap.BUTTON_B, copy.map(ControllerButtonMap.BUTTON_A));
        assertEquals(ControllerButtonMap.DISABLED, copy.map(ControllerButtonMap.BUTTON_START));
        assertEquals(map.serialize(), copy.serialize());
    }

    @Test
    public void parseSkipsDamagedEntries() {
        ControllerButtonMap map = ControllerButtonMap.parse("96:97,junk,99:,x:y,100:99");
        assertEquals(ControllerButtonMap.BUTTON_B, map.map(ControllerButtonMap.BUTTON_A));
        assertEquals(ControllerButtonMap.BUTTON_X, map.map(ControllerButtonMap.BUTTON_Y));
        assertEquals(ControllerButtonMap.UNMAPPED, map.map(ControllerButtonMap.BUTTON_X));
    }

    @Test
    public void parseOfNothingIsEmpty() {
        assertTrue(ControllerButtonMap.parse(null).isEmpty());
        assertTrue(ControllerButtonMap.parse("").isEmpty());
    }

    @Test
    public void deviceKeyUsesIdsThenName() {
        assertEquals("usb:054c:09cc", ControllerButtonMap.deviceKey(0x054c, 0x09cc, "Pad"));
        assertEquals("name:Pad", ControllerButtonMap.deviceKey(0, 0, " Pad "));
        assertEquals("name:", ControllerButtonMap.deviceKey(0, 0, null));
    }
}
