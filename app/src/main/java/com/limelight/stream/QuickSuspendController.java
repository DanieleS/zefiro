package com.limelight.stream;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;

import com.limelight.R;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * The client's side of Quick Suspend: what the host last said about its game, and the one request
 * in flight. Pure bookkeeping (no Context, no Handler, no JNI), so the rules are checked off the
 * device; {@link Link} reaches the connection and {@link Events} reaches the screen.
 *
 * <p>The host only answers what is asked and pushes after a first request, so the controller
 * asks once each time the stream menu opens ({@link #onMenuOpened}). One request at a time: a
 * press while one is out is ignored, and an answer that never comes is dropped after
 * {@link #ANSWER_TIMEOUT_MS} with a "no answer" message. A refusal leaves the game as it was, so
 * the state shown is the one before it and the controller asks again to be sure.
 *
 * <p>Main thread only; the connection's callback thread hands its answers over first.
 */
public final class QuickSuspendController {

    /** How long a request waits for its answer. */
    public static final long ANSWER_TIMEOUT_MS = 5000;

    // The host's states (the wire's numbers), see LI_QUICK_SUSPEND_STATE_*.
    public static final int STATE_UNAVAILABLE = 0;
    public static final int STATE_READY = 1;
    public static final int STATE_SUSPENDED = 2;
    public static final int STATE_RESUMING = 3;
    public static final int STATE_REFUSED = 4;

    /** {@link #shownState}: the feature is not on offer, or the host has not said anything yet. */
    public static final int STATE_NONE = -1;

    /** The connection, as far as the controller needs it. */
    public interface Link {
        /** Whether the host offered Quick Suspend for this stream. */
        boolean negotiated();

        /** Sends the request: its id (at least 1), or a negative error. */
        int send(int op);
    }

    /** The screen's side. */
    public interface Events {
        /** Asks to be told through {@link #onTimeout} once the time is up. */
        void scheduleTimeout(int requestId, long delayMs);

        /** A short message for the user. */
        void message(@StringRes int res);

        /** What the menu offers changed; an open menu is built again. */
        void stateChanged();
    }

    private final Link link;
    private final Events events;

    private int state = STATE_NONE;
    private int pendingId;

    public QuickSuspendController(@NonNull Link link, @NonNull Events events) {
        this.link = link;
        this.events = events;
    }

    /**
     * What the menu builds its entry from: {@link #STATE_READY}, {@link #STATE_SUSPENDED},
     * {@link #STATE_RESUMING} or {@link #STATE_UNAVAILABLE} as the host last said, and
     * {@link #STATE_NONE} when the host does not offer the feature. Never {@link #STATE_REFUSED}.
     */
    public int shownState() {
        return link.negotiated() ? state : STATE_NONE;
    }

    /** The stream menu opened: ask the host where its game stands. */
    public void onMenuOpened() {
        if (link.negotiated() && pendingId == 0) {
            send(MoonBridge.QUICK_SUSPEND_OP_QUERY);
        }
    }

    /** The menu's Suspend entry. */
    public void suspend() {
        if (shownState() == STATE_READY) {
            send(MoonBridge.QUICK_SUSPEND_OP_SUSPEND);
        }
    }

    /** The menu's Resume entry; retryable while the host says it is resuming. */
    public void resume() {
        if (shownState() == STATE_SUSPENDED || shownState() == STATE_RESUMING) {
            send(MoonBridge.QUICK_SUSPEND_OP_RESUME);
        }
    }

    /** The host's report: the answer to the request in flight, or a push (id 0). */
    public void onState(int requestId, int newState, int reason) {
        if (!link.negotiated()) {
            return;
        }
        if (requestId != 0) {
            if (requestId != pendingId) {
                // Late (it timed out) or not ours
                return;
            }
            pendingId = 0;
        }
        if (newState == STATE_REFUSED) {
            if (requestId != 0) {
                events.message(refusalText(reason));
                // The game is as it was; ask again so the menu agrees with the host
                send(MoonBridge.QUICK_SUSPEND_OP_QUERY);
            }
            return;
        }
        if (newState < STATE_UNAVAILABLE || newState > STATE_RESUMING) {
            // A state this client does not know is no state to offer anything from
            newState = STATE_UNAVAILABLE;
        }
        int before = state;
        state = newState;
        boolean wasSuspended = before == STATE_SUSPENDED || before == STATE_RESUMING;
        if (newState == STATE_SUSPENDED && before != STATE_SUSPENDED) {
            events.message(R.string.quick_suspend_toast_suspended);
        } else if (newState == STATE_READY && wasSuspended) {
            events.message(R.string.quick_suspend_toast_resumed);
        }
        if (entryOf(before) != entryOf(newState)) {
            events.stateChanged();
        }
    }

    /** {@link Events#scheduleTimeout}'s time is up. */
    public void onTimeout(int requestId) {
        if (requestId != 0 && requestId == pendingId) {
            pendingId = 0;
            events.message(R.string.quick_suspend_no_answer);
        }
    }

    /** The stream ended: nothing known about the next host, nothing in flight. */
    public void reset() {
        state = STATE_NONE;
        pendingId = 0;
    }

    private void send(int op) {
        if (pendingId != 0) {
            return;
        }
        int id = link.send(op);
        if (id > 0) {
            pendingId = id;
            events.scheduleTimeout(id, ANSWER_TIMEOUT_MS);
        } else if (op != MoonBridge.QUICK_SUSPEND_OP_QUERY) {
            events.message(R.string.quick_suspend_no_answer);
        }
    }

    /** Which entry the menu shows for a state: 0 none, 1 Suspend, 2 Resume. */
    private static int entryOf(int state) {
        switch (state) {
            case STATE_READY:
                return 1;
            case STATE_SUSPENDED:
            case STATE_RESUMING:
                return 2;
            default:
                return 0;
        }
    }

    /** The words for a refusal's reason (the wire's numbers; an unknown one reads as a failure). */
    @StringRes
    public static int refusalText(int reason) {
        switch (reason) {
            case 1:
                return R.string.quick_suspend_refused_disabled;
            case 2:
                return R.string.quick_suspend_refused_no_process;
            case 3:
                return R.string.quick_suspend_refused_anti_cheat;
            case 4:
                return R.string.quick_suspend_refused_protected;
            case 5:
                return R.string.quick_suspend_refused_denylisted;
            case 6:
                return R.string.quick_suspend_refused_guests;
            case 7:
                return R.string.quick_suspend_refused_coop;
            case 8:
                return R.string.quick_suspend_refused_not_owner;
            case 9:
                return R.string.quick_suspend_refused_busy;
            case 10:
                return R.string.quick_suspend_refused_no_game;
            default:
                return R.string.quick_suspend_refused_failure;
        }
    }
}
