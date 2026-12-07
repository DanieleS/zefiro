package com.limelight.stream;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;

import com.limelight.R;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * Quick Suspend's client side (control message 0x554B): what the host last said about the running
 * game, the one request in flight and its answer. Pure: the stream, the toasts and the clock come
 * in through {@link Host}, so the rules are checked off the device. Main thread only.
 *
 * <p>Nothing is ever sent unless the host announced the feature ({@link Host#negotiated}), so on any
 * other host this stays empty and the controls show nothing new.
 *
 * <ul>
 *   <li>One request at a time; a request left unanswered for {@link #ANSWER_TIMEOUT_MS} says so.</li>
 *   <li>A refusal says why and leaves the state as it was; the state is then read again.</li>
 *   <li>The state is read each time the controls open ({@link #query}).</li>
 *   <li>A push (request id 0: another device, the game exiting, an auto-resume) updates the state
 *       and, while the controls are closed, says that the game was suspended or resumed, so a
 *       frozen picture is understood.</li>
 * </ul>
 */
public final class QuickSuspendController {

    public static final long ANSWER_TIMEOUT_MS = 5000;

    // The host's states (wire format of 0x554B). -1: not heard yet.
    public static final int STATE_UNKNOWN = -1;
    public static final int STATE_UNAVAILABLE = 0;
    public static final int STATE_READY = 1;
    public static final int STATE_SUSPENDED = 2;
    public static final int STATE_RESUMING = 3;
    public static final int STATE_REFUSED = 4;

    /** What the stream gives the controller. */
    public interface Host {
        /** The host announced Quick Suspend and the encrypted control stream is in use. */
        boolean negotiated();

        /** Sends a request ({@code MoonBridge.LI_QUICK_SUSPEND_OP_*}); the id (at least 1) or an error (negative). */
        int send(int op);

        /** A line over the stream. */
        void say(@StringRes int text);

        /** The state changed: open controls may need another entry. */
        void changed();

        /** Runs {@code task} after {@code delayMs}; the returned handle cancels it. */
        Runnable postDelayed(@NonNull Runnable task, long delayMs);
    }

    private final Host host;
    private int state = STATE_UNKNOWN;
    private boolean controlsOpen;
    // The request in flight: its id (0 for none), and whether the user asked for it.
    private int pendingId;
    private boolean pendingAsked;
    private Runnable cancelTimeout;

    public QuickSuspendController(@NonNull Host host) {
        this.host = host;
    }

    /**
     * The entry the host's last state offers: Suspend game while it is ready, Resume game while it
     * is suspended or resuming (always retryable), nothing when it is unavailable or not heard yet,
     * or when the host did not announce the feature.
     */
    @NonNull
    public static StreamCapabilities.QuickSuspendTile tileFor(boolean negotiated, int state) {
        if (!negotiated) {
            return StreamCapabilities.QuickSuspendTile.NONE;
        }
        switch (state) {
            case STATE_READY:
                return StreamCapabilities.QuickSuspendTile.SUSPEND;
            case STATE_SUSPENDED:
            case STATE_RESUMING:
                return StreamCapabilities.QuickSuspendTile.RESUME;
            default:
                return StreamCapabilities.QuickSuspendTile.NONE;
        }
    }

    @NonNull
    public StreamCapabilities.QuickSuspendTile tile() {
        return tileFor(host.negotiated(), state);
    }

    /** The controls opened or closed; a push is only spoken while they are closed. */
    public void setControlsOpen(boolean open) {
        controlsOpen = open;
    }

    /** Reads the host's state; called each time the controls open. Nothing if one is in flight. */
    public void query() {
        if (!host.negotiated() || pendingId != 0) {
            return;
        }
        send(MoonBridge.LI_QUICK_SUSPEND_OP_QUERY, false);
    }

    /** Suspend game or Resume game was chosen. One request at a time. */
    public void request(boolean suspend) {
        if (!host.negotiated() || pendingId != 0) {
            return;
        }
        send(suspend ? MoonBridge.LI_QUICK_SUSPEND_OP_SUSPEND : MoonBridge.LI_QUICK_SUSPEND_OP_RESUME,
                true);
    }

    private void send(int op, boolean asked) {
        int id = host.send(op);
        if (id <= 0) {
            if (asked) {
                host.say(R.string.quick_suspend_refused_failed);
            }
            return;
        }
        pendingId = id;
        pendingAsked = asked;
        cancelTimeout = host.postDelayed(this::onTimeout, ANSWER_TIMEOUT_MS);
    }

    private void onTimeout() {
        cancelTimeout = null;
        boolean asked = pendingAsked;
        pendingId = 0;
        if (asked) {
            host.say(R.string.quick_suspend_no_answer);
        }
    }

    /** The connection is over: whatever was in flight is dropped. */
    public void stop() {
        clearPending();
        state = STATE_UNKNOWN;
    }

    private void clearPending() {
        if (cancelTimeout != null) {
            cancelTimeout.run();
            cancelTimeout = null;
        }
        pendingId = 0;
    }

    /** One report of the host. A report nobody negotiated is dropped. */
    public void onState(int requestId, int newState, int reason) {
        if (!host.negotiated()) {
            return;
        }
        if (requestId != 0 && requestId == pendingId) {
            boolean asked = pendingAsked;
            clearPending();
            if (newState == STATE_REFUSED) {
                if (asked) {
                    host.say(refusal(reason));
                }
                // The game is as it was; read it again to be sure.
                query();
                return;
            }
            update(newState, asked);
            return;
        }
        if (newState == STATE_REFUSED) {
            // Not ours, or answered after the timeout: the game's state is unchanged.
            return;
        }
        // A push, or the late answer to a request already given up on.
        update(newState, requestId == 0 && !controlsOpen);
    }

    private void update(int newState, boolean speak) {
        int before = state;
        state = newState;
        if (speak && before != STATE_UNKNOWN) {
            boolean wasPaused = before == STATE_SUSPENDED || before == STATE_RESUMING;
            boolean paused = newState == STATE_SUSPENDED;
            if (paused && before != STATE_SUSPENDED) {
                host.say(R.string.quick_suspend_paused);
            } else if (wasPaused && newState == STATE_READY) {
                host.say(R.string.quick_suspend_resumed);
            }
        }
        if (tileFor(true, before) != tileFor(true, newState)) {
            host.changed();
        }
    }

    /** The words for a refusal by its reason number (wire format of 0x554B); unknown ones read as a failure. */
    @StringRes
    public static int refusal(int reason) {
        switch (reason) {
            case 1:
                return R.string.quick_suspend_refused_disabled;
            case 2:
            case 10:
                return R.string.quick_suspend_refused_nothing;
            case 3:
                return R.string.quick_suspend_refused_anti_cheat;
            case 4:
            case 5:
                return R.string.quick_suspend_refused_protected;
            case 6:
            case 7:
                return R.string.quick_suspend_refused_others;
            case 8:
                return R.string.quick_suspend_refused_not_owner;
            case 9:
                return R.string.quick_suspend_refused_busy;
            default:
                return R.string.quick_suspend_refused_failed;
        }
    }
}
