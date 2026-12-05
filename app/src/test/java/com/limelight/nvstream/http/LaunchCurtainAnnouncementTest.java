package com.limelight.nvstream.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.limelight.nvstream.ConnectionContext;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

// /serverinfo's LaunchCurtainVersion and the rlLaunchCurtain launch parameter: asked only of a host
// that announced it, on /launch and never on /resume.
// Robolectric for Android's XmlPullParser.
@Config(sdk = {33})
@RunWith(RobolectricTestRunner.class)
public class LaunchCurtainAnnouncementTest {

    private static boolean supported(String body) throws Exception {
        return NvHTTP.parseLaunchCurtainSupported("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<root status_code=\"200\">"
                + body + "</root>");
    }

    @Test
    public void aHostThatListsVersionOneOrMoreSupportsIt() throws Exception {
        assertTrue(supported("<LaunchCurtainVersion>1</LaunchCurtainVersion>"));
        assertTrue(supported("<LaunchCurtainVersion> 2 </LaunchCurtainVersion>"));
    }

    @Test
    public void everyOtherHostDoesNot() throws Exception {
        assertFalse(supported(""));
        assertFalse(supported("<LaunchCurtainVersion>0</LaunchCurtainVersion>"));
        assertFalse(supported("<LaunchCurtainVersion>-1</LaunchCurtainVersion>"));
        assertFalse(supported("<LaunchCurtainVersion>yes</LaunchCurtainVersion>"));
        assertFalse(supported("<LaunchCurtainVersion></LaunchCurtainVersion>"));
    }

    @Test
    public void theLaunchAsksOnlyWhenTheContextDoes() {
        ConnectionContext context = new ConnectionContext();
        assertEquals("", NvHTTP.launchCurtainQuery("launch", context));
        context.launchCurtainAsked = true;
        assertEquals("&rlLaunchCurtain=1", NvHTTP.launchCurtainQuery("launch", context));
    }

    @Test
    public void aResumeNeverAsks() {
        ConnectionContext context = new ConnectionContext();
        context.launchCurtainAsked = true;
        assertEquals("", NvHTTP.launchCurtainQuery("resume", context));
    }
}
