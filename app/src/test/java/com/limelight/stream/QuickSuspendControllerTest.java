package com.limelight.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.limelight.R;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.stream.StreamCapabilities.QuickSuspendTile;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Quick Suspend's entry per state, one request at a time, refusals, pushes and the 5 s answer timeout. */
public class QuickSuspendControllerTest {

    private static final int NONE = 0;

    private static final class FakeHost implements QuickSuspendController.Host {
        boolean negotiated = true;
        int nextId = 1;
        int sendResult = 0; // 0: the next id; negative: that error
        final List<Integer> ops = new ArrayList<>();
        final List<Integer> said = new ArrayList<>();
        int changed;
        Runnable timeout;
        long timeoutMs;

        @Override public boolean negotiated() { return negotiated; }

        @Override public int send(int op) {
            ops.add(op);
            return sendResult < 0 ? sendResult : nextId++;
        }

        @Override public void say(int text) { said.add(text); }

        @Override public void changed() { changed++; }

        @Override public Runnable postDelayed(Runnable task, long delayMs) {
            timeout = task;
            timeoutMs = delayMs;
            return () -> { if (timeout == task) timeout = null; };
        }
    }

    private final FakeHost host = new FakeHost();
    private final QuickSuspendController controller = new QuickSuspendController(host);

    @Test
    public void theEntryFollowsTheState() {
        assertEquals(QuickSuspendTile.NONE, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_UNKNOWN));
        assertEquals(QuickSuspendTile.NONE, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_UNAVAILABLE));
        assertEquals(QuickSuspendTile.SUSPEND, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_READY));
        assertEquals(QuickSuspendTile.RESUME, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_SUSPENDED));
        // Always retryable while resuming
        assertEquals(QuickSuspendTile.RESUME, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_RESUMING));
        assertEquals(QuickSuspendTile.NONE, QuickSuspendController.tileFor(true, QuickSuspendController.STATE_REFUSED));
        assertEquals(QuickSuspendTile.NONE, QuickSuspendController.tileFor(true, 77));
        // A host that did not announce it never gets an entry
        assertEquals(QuickSuspendTile.NONE, QuickSuspendController.tileFor(false, QuickSuspendController.STATE_READY));
    }

    @Test
    public void nothingIsSentToAHostThatDidNotAnnounceIt() {
        host.negotiated = false;
        controller.query();
        controller.request(true);
        controller.onState(0, QuickSuspendController.STATE_SUSPENDED, 0);
        assertTrue(host.ops.isEmpty());
        assertTrue(host.said.isEmpty());
        assertEquals(QuickSuspendTile.NONE, controller.tile());
    }

    @Test
    public void openingTheControlsQueriesAndTheAnswerOffersTheEntry() {
        controller.query();
        assertEquals(Collections.singletonList(MoonBridge.LI_QUICK_SUSPEND_OP_QUERY), host.ops);
        assertEquals(QuickSuspendTile.NONE, controller.tile());

        controller.onState(1, QuickSuspendController.STATE_READY, 0);
        assertEquals(QuickSuspendTile.SUSPEND, controller.tile());
        assertEquals(1, host.changed);
        assertTrue("a query says nothing", host.said.isEmpty());
        assertNull("answered: the timeout is gone", host.timeout);
    }

    @Test
    public void oneRequestAtATime() {
        controller.request(true);
        controller.request(false);
        controller.query();
        assertEquals(Collections.singletonList(MoonBridge.LI_QUICK_SUSPEND_OP_SUSPEND), host.ops);
        assertEquals(5000, host.timeoutMs);

        controller.onState(1, QuickSuspendController.STATE_SUSPENDED, 0);
        controller.request(false);
        assertEquals(Arrays.asList(MoonBridge.LI_QUICK_SUSPEND_OP_SUSPEND,
                MoonBridge.LI_QUICK_SUSPEND_OP_RESUME), host.ops);
    }

    @Test
    public void aRefusalSaysWhyKeepsTheStateAndReadsItAgain() {
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        host.said.clear();

        controller.request(true);
        controller.onState(1, QuickSuspendController.STATE_REFUSED, 3);
        assertEquals(Collections.singletonList(R.string.quick_suspend_refused_anti_cheat), host.said);
        assertEquals(QuickSuspendTile.SUSPEND, controller.tile());
        assertEquals(Arrays.asList(MoonBridge.LI_QUICK_SUSPEND_OP_SUSPEND,
                MoonBridge.LI_QUICK_SUSPEND_OP_QUERY), host.ops);
    }

    @Test
    public void aSuspendThenAResumeAreSaid() {
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        host.said.clear();

        controller.request(true);
        controller.onState(1, QuickSuspendController.STATE_SUSPENDED, 0);
        assertEquals(QuickSuspendTile.RESUME, controller.tile());
        assertEquals(Collections.singletonList(R.string.quick_suspend_paused), host.said);

        controller.request(false);
        controller.onState(2, QuickSuspendController.STATE_RESUMING, 0);
        assertEquals(QuickSuspendTile.RESUME, controller.tile());
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        assertEquals(QuickSuspendTile.SUSPEND, controller.tile());
        assertEquals(Arrays.asList(R.string.quick_suspend_paused, R.string.quick_suspend_resumed), host.said);
    }

    @Test
    public void aPushIsOnlySpokenWhileTheControlsAreClosed() {
        controller.onState(0, QuickSuspendController.STATE_READY, 0);

        controller.setControlsOpen(true);
        controller.onState(0, QuickSuspendController.STATE_SUSPENDED, 0);
        assertTrue(host.said.isEmpty());
        assertEquals(QuickSuspendTile.RESUME, controller.tile());

        controller.setControlsOpen(false);
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        assertEquals(Collections.singletonList(R.string.quick_suspend_resumed), host.said);
        controller.onState(0, QuickSuspendController.STATE_SUSPENDED, 0);
        assertEquals(Arrays.asList(R.string.quick_suspend_resumed, R.string.quick_suspend_paused), host.said);
    }

    @Test
    public void aRefusalNobodyAskedForChangesNothing() {
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        host.said.clear();
        controller.onState(0, QuickSuspendController.STATE_REFUSED, 3);
        assertTrue(host.said.isEmpty());
        assertEquals(QuickSuspendTile.SUSPEND, controller.tile());
    }

    @Test
    public void aRequestWithoutAnAnswerSaysSoAndCanBeRetried() {
        controller.request(true);
        assertNotNull(host.timeout);
        host.timeout.run();
        assertEquals(Collections.singletonList(R.string.quick_suspend_no_answer), host.said);

        controller.request(true);
        assertEquals(2, host.ops.size());

        // The late answer to the first is still taken as the state, without a line of its own
        host.said.clear();
        controller.onState(1, QuickSuspendController.STATE_READY, 0);
        assertEquals(QuickSuspendTile.SUSPEND, controller.tile());
        assertTrue(host.said.isEmpty());
    }

    @Test
    public void aQueryWithoutAnswerIsSilent() {
        controller.query();
        host.timeout.run();
        assertTrue(host.said.isEmpty());
        controller.query();
        assertEquals(2, host.ops.size());
    }

    @Test
    public void aSendThatFailsSaysSoOnlyWhenAsked() {
        host.sendResult = MoonBridge.LI_ERR_UNSUPPORTED;
        controller.query();
        assertTrue(host.said.isEmpty());
        controller.request(true);
        assertEquals(Collections.singletonList(R.string.quick_suspend_refused_failed), host.said);
        assertNull(host.timeout);
    }

    @Test
    public void everyReasonHasWordsAndAnUnknownOneReadsAsAFailure() {
        int[][] reasons = {
                {1, R.string.quick_suspend_refused_disabled}, {2, R.string.quick_suspend_refused_nothing},
                {3, R.string.quick_suspend_refused_anti_cheat}, {4, R.string.quick_suspend_refused_protected},
                {5, R.string.quick_suspend_refused_protected}, {6, R.string.quick_suspend_refused_others},
                {7, R.string.quick_suspend_refused_others}, {8, R.string.quick_suspend_refused_not_owner},
                {9, R.string.quick_suspend_refused_busy}, {10, R.string.quick_suspend_refused_nothing},
                {11, R.string.quick_suspend_refused_failed}, {NONE, R.string.quick_suspend_refused_failed},
                {200, R.string.quick_suspend_refused_failed},
        };
        for (int[] reason : reasons) {
            assertEquals("reason " + reason[0], reason[1], QuickSuspendController.refusal(reason[0]));
        }
    }
}
