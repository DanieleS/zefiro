package com.limelight.stream;

import com.limelight.R;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The Quick Suspend bookkeeping: what the menu may offer, and the one request in flight. */
public class QuickSuspendControllerTest {

    private static final int QUERY = 1;
    private static final int SUSPEND = 2;
    private static final int RESUME = 3;

    private boolean negotiated;
    private int nextId;
    private int sendResult;
    private final List<Integer> sent = new ArrayList<>();
    private final List<Integer> messages = new ArrayList<>();
    private final List<Integer> timeouts = new ArrayList<>();
    private int changes;
    private QuickSuspendController controller;

    @Before
    public void setUp() {
        negotiated = true;
        nextId = 7;
        sendResult = 0;
        controller = new QuickSuspendController(new QuickSuspendController.Link() {
            @Override
            public boolean negotiated() {
                return negotiated;
            }

            @Override
            public int send(int op) {
                sent.add(op);
                return sendResult != 0 ? sendResult : nextId++;
            }
        }, new QuickSuspendController.Events() {
            @Override
            public void scheduleTimeout(int requestId, long delayMs) {
                assertEquals(QuickSuspendController.ANSWER_TIMEOUT_MS, delayMs);
                timeouts.add(requestId);
            }

            @Override
            public void message(int res) {
                messages.add(res);
            }

            @Override
            public void stateChanged() {
                changes++;
            }
        });
    }

    /** The menu opened and the host answered that its game is in this state. */
    private void hostSays(int state) {
        controller.onMenuOpened();
        controller.onState(nextId - 1, state, 0);
    }

    @Test
    public void aHostThatDidNotOfferItIsNeverAskedAndShowsNothing() {
        negotiated = false;
        controller.onMenuOpened();
        controller.suspend();
        controller.resume();
        assertTrue(sent.isEmpty());
        assertEquals(QuickSuspendController.STATE_NONE, controller.shownState());
        // A report out of nowhere is dropped
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        assertEquals(QuickSuspendController.STATE_NONE, controller.shownState());
    }

    @Test
    public void theMenuAsksOnceEachTimeItOpens() {
        controller.onMenuOpened();
        assertEquals(1, sent.size());
        assertEquals(QUERY, (int) sent.get(0));
        // Still waiting: no second query
        controller.onMenuOpened();
        assertEquals(1, sent.size());
        controller.onState(7, QuickSuspendController.STATE_READY, 0);
        controller.onMenuOpened();
        assertEquals(2, sent.size());
    }

    @Test
    public void theAnswerSetsTheStateAndTellsTheMenuOnlyWhenTheEntryChanges() {
        hostSays(QuickSuspendController.STATE_READY);
        assertEquals(QuickSuspendController.STATE_READY, controller.shownState());
        assertEquals(1, changes);
        // Same entry again
        hostSays(QuickSuspendController.STATE_READY);
        assertEquals(1, changes);
        // Suspended and resuming both read as Resume
        hostSays(QuickSuspendController.STATE_SUSPENDED);
        assertEquals(2, changes);
        controller.onState(0, QuickSuspendController.STATE_RESUMING, 0);
        assertEquals(2, changes);
    }

    @Test
    public void suspendAndResumeOnlyAskWhenTheStateAllowsIt() {
        controller.suspend();
        assertTrue(sent.isEmpty());

        hostSays(QuickSuspendController.STATE_READY);
        sent.clear();
        controller.resume();
        assertTrue(sent.isEmpty());
        controller.suspend();
        assertEquals(1, sent.size());
        assertEquals(SUSPEND, (int) sent.get(0));

        controller.onState(nextId - 1, QuickSuspendController.STATE_SUSPENDED, 0);
        sent.clear();
        controller.suspend();
        assertTrue(sent.isEmpty());
        controller.resume();
        assertEquals(RESUME, (int) sent.get(0));
    }

    @Test
    public void onlyOneRequestIsOutAtATime() {
        hostSays(QuickSuspendController.STATE_READY);
        sent.clear();
        controller.suspend();
        controller.suspend();
        assertEquals(1, sent.size());
    }

    @Test
    public void anAnswerWithAnotherIdIsIgnored() {
        controller.onMenuOpened();
        controller.onState(99, QuickSuspendController.STATE_READY, 0);
        assertEquals(QuickSuspendController.STATE_NONE, controller.shownState());
    }

    @Test
    public void aRefusalSaysWhyKeepsTheStateAndAsksAgain() {
        hostSays(QuickSuspendController.STATE_READY);
        sent.clear();
        controller.suspend();
        controller.onState(nextId - 1, QuickSuspendController.STATE_REFUSED, 3);

        assertEquals(R.string.quick_suspend_refused_anti_cheat, (int) messages.get(0));
        assertEquals(QuickSuspendController.STATE_READY, controller.shownState());
        // The suspend, then the query that resyncs
        assertEquals(2, sent.size());
        assertEquals(QUERY, (int) sent.get(1));
    }

    @Test
    public void everyRefusalReasonHasItsWordsAndAnUnknownOneReadsAsAFailure() {
        assertEquals(R.string.quick_suspend_refused_disabled, QuickSuspendController.refusalText(1));
        assertEquals(R.string.quick_suspend_refused_no_process, QuickSuspendController.refusalText(2));
        assertEquals(R.string.quick_suspend_refused_anti_cheat, QuickSuspendController.refusalText(3));
        assertEquals(R.string.quick_suspend_refused_protected, QuickSuspendController.refusalText(4));
        assertEquals(R.string.quick_suspend_refused_denylisted, QuickSuspendController.refusalText(5));
        assertEquals(R.string.quick_suspend_refused_guests, QuickSuspendController.refusalText(6));
        assertEquals(R.string.quick_suspend_refused_coop, QuickSuspendController.refusalText(7));
        assertEquals(R.string.quick_suspend_refused_not_owner, QuickSuspendController.refusalText(8));
        assertEquals(R.string.quick_suspend_refused_busy, QuickSuspendController.refusalText(9));
        assertEquals(R.string.quick_suspend_refused_no_game, QuickSuspendController.refusalText(10));
        assertEquals(R.string.quick_suspend_refused_failure, QuickSuspendController.refusalText(11));
        assertEquals(R.string.quick_suspend_refused_failure, QuickSuspendController.refusalText(200));
    }

    @Test
    public void anAnswerThatNeverComesIsDroppedAfterTheTimeoutAndTheNextRequestGoes() {
        hostSays(QuickSuspendController.STATE_READY);
        controller.suspend();
        int id = timeouts.get(timeouts.size() - 1);
        controller.onTimeout(id);
        assertEquals(R.string.quick_suspend_no_answer, (int) messages.get(0));

        // Free again, and the late answer is ignored
        sent.clear();
        controller.onState(id, QuickSuspendController.STATE_SUSPENDED, 0);
        assertEquals(QuickSuspendController.STATE_READY, controller.shownState());
        controller.suspend();
        assertEquals(1, sent.size());
    }

    @Test
    public void aTimeoutAfterTheAnswerSaysNothing() {
        controller.onMenuOpened();
        controller.onState(7, QuickSuspendController.STATE_READY, 0);
        controller.onTimeout(7);
        assertTrue(messages.isEmpty());
    }

    @Test
    public void aRequestThatCouldNotBeSentSaysSoButAFailedQueryIsSilent() {
        sendResult = -1;
        controller.onMenuOpened();
        assertTrue(messages.isEmpty());

        negotiated = true;
        sendResult = 0;
        hostSays(QuickSuspendController.STATE_READY);
        sendResult = -1;
        controller.suspend();
        assertEquals(R.string.quick_suspend_no_answer, (int) messages.get(0));
        // Nothing is in flight, so the user can press again
        sendResult = 0;
        sent.clear();
        controller.suspend();
        assertEquals(1, sent.size());
    }

    @Test
    public void aPushSaysSoWhenTheGameFreezesOrThaws() {
        hostSays(QuickSuspendController.STATE_READY);
        controller.onState(0, QuickSuspendController.STATE_SUSPENDED, 0);
        assertEquals(R.string.quick_suspend_toast_suspended, (int) messages.get(0));
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        assertEquals(R.string.quick_suspend_toast_resumed, (int) messages.get(1));
        // No change, no message
        controller.onState(0, QuickSuspendController.STATE_READY, 0);
        assertEquals(2, messages.size());
    }

    @Test
    public void aPushedRefusalChangesNothing() {
        hostSays(QuickSuspendController.STATE_SUSPENDED);
        sent.clear();
        controller.onState(0, QuickSuspendController.STATE_REFUSED, 9);
        assertEquals(QuickSuspendController.STATE_SUSPENDED, controller.shownState());
        assertTrue(messages.isEmpty());
        assertTrue(sent.isEmpty());
    }

    @Test
    public void anUnknownStateOffersNothing() {
        hostSays(QuickSuspendController.STATE_READY);
        controller.onState(0, 42, 0);
        assertEquals(QuickSuspendController.STATE_UNAVAILABLE, controller.shownState());
    }

    @Test
    public void aNewConnectionStartsFromNothing() {
        hostSays(QuickSuspendController.STATE_SUSPENDED);
        controller.reset();
        assertEquals(QuickSuspendController.STATE_NONE, controller.shownState());
    }
}
