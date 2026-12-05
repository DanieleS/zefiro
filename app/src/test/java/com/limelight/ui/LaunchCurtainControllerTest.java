package com.limelight.ui;

import com.limelight.ui.LaunchCurtainController.Lift;
import com.limelight.ui.LaunchCurtainController.Line;
import com.limelight.ui.LaunchCurtainController.Stage;
import com.limelight.ui.LaunchCurtainController.View;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The launch curtain's rules: when it lifts, how, and what it shows while it is down. */
public class LaunchCurtainControllerTest {

    private static LaunchCurtainController started() {
        return new LaunchCurtainController(1_000);
    }

    @Test
    public void liftsAtOnceWhenTheHostDidNotOfferIt() {
        LaunchCurtainController c = started();
        assertEquals(Lift.NOT_OFFERED, c.offered(false));
        assertFalse(c.isDown());
        assertEquals(-1, c.dueMs());
    }

    @Test
    public void staysDownWhenOffered() {
        LaunchCurtainController c = started();
        assertNull(c.offered(true));
        assertTrue(c.isDown());
    }

    @Test
    public void readyLifts() {
        LaunchCurtainController c = started();
        assertNull(c.heard(2_000, 1, 0, 1, "", "", ""));
        assertEquals(Lift.READY, c.heard(3_000, 5, 0, 2, "", "", ""));
        assertFalse(c.isDown());
        assertEquals(Lift.READY, c.lifted());
    }

    @Test
    public void unknownPhaseReadsAsReady() {
        LaunchCurtainController c = started();
        assertEquals(Lift.READY, c.heard(2_000, 99, 0, 1, "", "", ""));
    }

    @Test
    public void timedOutAndFailedKeepTheHostsReason() {
        LaunchCurtainController timedOut = started();
        assertEquals(Lift.TIMED_OUT, timedOut.heard(2_000, 7, 0, 1, "", "", "The game is still starting."));
        assertEquals("The game is still starting.", timedOut.reason());

        LaunchCurtainController failed = started();
        assertEquals(Lift.FAILED, failed.heard(2_000, 8, 0, 1, "", "", "It closed."));
        assertEquals("It closed.", failed.reason());
    }

    @Test
    public void dismissedFrameLifts() {
        assertEquals(Lift.DISMISSED, started().heard(2_000, 6, 0, 1, "", "", ""));
    }

    @Test
    public void anOlderSequenceChangesNothingButCountsAsHeard() {
        LaunchCurtainController c = started();
        c.picture(2_000);
        c.heard(2_000, 3, 0, 5, "", "", "");
        assertEquals(Stage.FOCUSING, c.view().stage);
        // Older and equal sequences: the state stays, the quiet timer restarts
        assertNull(c.heard(9_000, 1, 0, 4, "", "", ""));
        assertNull(c.heard(9_500, 1, 0, 5, "", "", ""));
        assertEquals(Stage.FOCUSING, c.view().stage);
        assertEquals(9_500 + LaunchCurtainController.QUIET_MS, c.dueMs());
    }

    @Test
    public void aLiftingFrameLiftsWhateverItsSequence() {
        LaunchCurtainController c = started();
        c.heard(2_000, 2, 0, 10, "", "", "");
        assertEquals(Lift.READY, c.heard(2_500, 5, 0, 3, "", "", ""));
    }

    @Test
    public void quietLiftsTenSecondsAfterThePictureWithoutAWord() {
        LaunchCurtainController c = started();
        c.picture(5_000);
        assertEquals(15_000, c.dueMs());
        assertNull(c.tick(14_999));
        assertEquals(Lift.QUIET, c.tick(15_000));
        assertFalse(c.isDown());
    }

    @Test
    public void aWordFromTheHostPostponesTheQuietLift() {
        LaunchCurtainController c = started();
        c.picture(5_000);
        c.heard(12_000, 2, 0, 1, "", "", "");
        assertEquals(22_000, c.dueMs());
        assertNull(c.tick(15_000));
    }

    @Test
    public void limitLiftsSixtySecondsAfterTheLaunchEvenWhileTheHostTalks() {
        LaunchCurtainController c = started();
        // No picture yet: only the limit applies
        assertEquals(1_000 + LaunchCurtainController.LIMIT_MS, c.dueMs());
        c.picture(2_000);
        c.heard(60_000, 2, 0, 1, "", "", "");
        assertEquals(61_000, c.dueMs());
        assertEquals(Lift.QUIET, c.tick(61_000));
    }

    @Test
    public void nothingHappensAfterItLifted() {
        LaunchCurtainController c = started();
        c.dismiss();
        assertNull(c.heard(2_000, 7, 0, 1, "", "", "late"));
        assertNull(c.tick(1_000_000));
        assertNull(c.dismiss());
        assertEquals(Lift.DISMISSED, c.lifted());
        assertEquals("", c.reason());
    }

    @Test
    public void stageWordsFollowThePhase() {
        LaunchCurtainController c = started();
        assertNull(c.view().stage);
        c.heard(2_000, 0, 0, 1, "", "", "");
        assertEquals(Stage.PREPARING, c.view().stage);
        c.heard(2_100, 1, 0, 2, "", "", "");
        assertEquals(Stage.STARTING, c.view().stage);
        c.heard(2_200, 2, 0, 3, "", "", "");
        assertEquals(Stage.OPENING, c.view().stage);
        c.heard(2_300, 3, 0, 4, "", "", "");
        assertEquals(Stage.FOCUSING, c.view().stage);
        assertNull(c.view().attention);
    }

    @Test
    public void showPcScreenIsOfferedOnceThePictureRuns() {
        LaunchCurtainController c = started();
        c.heard(2_000, 1, 0, 1, "", "", "");
        assertFalse(c.view().dismissible);
        c.picture(2_500);
        assertTrue(c.view().dismissible);
    }

    @Test
    public void theCardNamesTheLauncherAndKeepsTheStartWord() {
        LaunchCurtainController c = started();
        c.heard(2_000, 4, 2, 1, "steam", "Steam Guard - Computer Authorization Required", "");
        View v = c.view();
        assertEquals(Stage.STARTING, v.stage);
        assertEquals(Line.SIGN_IN, v.attention);
        assertEquals("Steam", v.launcher);
        assertEquals("Steam Guard - Computer Authorization Required", v.windowTitle);
    }

    @Test
    public void theCardFallsBackToTheGenericLineForAnUnknownLauncher() {
        LaunchCurtainController c = started();
        c.heard(2_000, 4, 1, 1, "mystery", "", "");
        assertEquals(Line.UPDATING_ANY, c.view().attention);
        assertNull(c.view().launcher);
    }

    @Test
    public void otherAndUnknownPromptKindsAreWaiting() {
        LaunchCurtainController other = started();
        other.heard(2_000, 4, 3, 1, "epic", "", "");
        assertEquals(Line.WAITING, other.view().attention);
        assertEquals("Epic Games", other.view().launcher);

        LaunchCurtainController unknown = started();
        unknown.heard(2_000, 4, 42, 1, "", "", "");
        assertEquals(Line.WAITING_ANY, unknown.view().attention);

        LaunchCurtainController none = started();
        none.heard(2_000, 4, 0, 1, "", "", "");
        assertEquals(Line.WAITING_ANY, none.view().attention);
    }

    @Test
    public void theUacCardNeedsNoLauncher() {
        LaunchCurtainController c = started();
        c.heard(2_000, 4, 4, 1, "windows", "", "");
        assertEquals(Line.UAC, c.view().attention);
        assertNull(c.view().launcher);
    }

    @Test
    public void launcherNamesCoverEveryKnownId() {
        assertEquals("Steam", LaunchCurtainController.launcherName("steam"));
        assertEquals("Epic Games", LaunchCurtainController.launcherName("epic"));
        assertEquals("EA app", LaunchCurtainController.launcherName("ea"));
        assertEquals("Ubisoft Connect", LaunchCurtainController.launcherName("ubisoft"));
        assertEquals("Xbox app", LaunchCurtainController.launcherName("xbox"));
        assertEquals("Battle.net", LaunchCurtainController.launcherName("battlenet"));
        assertEquals("GOG Galaxy", LaunchCurtainController.launcherName("gog"));
        assertEquals("Riot Client", LaunchCurtainController.launcherName("riot"));
        assertEquals("Windows", LaunchCurtainController.launcherName("windows"));
        assertNull(LaunchCurtainController.launcherName(""));
        assertNull(LaunchCurtainController.launcherName(null));
    }
}
