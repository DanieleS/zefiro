package com.limelight.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The rules of the launch curtain (control message 0x5548), after Nightjar's
 * {@code policy/launch_curtain.rs}: while a game starts on the PC, the connection scene stays over
 * the stream that already runs behind it, until the host says the game's window is in front.
 * <p>
 * Plain Java with the clock passed in, so it is tested off the device; Game owns the scene, the
 * timer and the input. The curtain always lifts: on the host's lifting phases, at once when the
 * host did not offer it, {@link #QUIET_MS} after the first picture without a word from the host,
 * {@link #LIMIT_MS} after the launch, or when the player chooses Show PC screen.
 * <p>
 * Not thread safe: call it from one thread (Game's main thread).
 */
public final class LaunchCurtainController {

    /** The curtain lifts once the picture has run this long without a word from the host. */
    public static final long QUIET_MS = 10_000;
    /** It lifts in any case this long after the launch; the host gives up at 45 s. */
    public static final long LIMIT_MS = 60_000;

    // Phases of the frame, 0..4 keep the curtain down.
    static final int PHASE_PREPARING = 0;
    static final int PHASE_STARTING_APP = 1;
    static final int PHASE_WAITING_WINDOW = 2;
    static final int PHASE_FOCUSING_WINDOW = 3;
    static final int PHASE_ATTENTION_NEEDED = 4;
    static final int PHASE_READY = 5;
    static final int PHASE_DISMISSED = 6;
    static final int PHASE_TIMED_OUT = 7;
    static final int PHASE_FAILED = 8;

    // Prompt kinds of the frame; an unknown one reads as OTHER.
    static final int PROMPT_NONE = 0;
    static final int PROMPT_UPDATE = 1;
    static final int PROMPT_SIGN_IN = 2;
    static final int PROMPT_OTHER = 3;
    static final int PROMPT_UAC = 4;

    /** How the curtain lifted. */
    public enum Lift {
        /** The game's window is in front, or the launch has no game window to wait for. */
        READY,
        /** The player chose Show PC screen. */
        DISMISSED,
        /** The PC gave up waiting for the game's window. */
        TIMED_OUT,
        /** The start failed on the PC. */
        FAILED,
        /** The stream does not carry the curtain: the host's setting is off, or it is older. */
        NOT_OFFERED,
        /** The picture ran for {@link #QUIET_MS} without a word from the host, or past {@link #LIMIT_MS}. */
        QUIET
    }

    /** The stage word of a phase the curtain stays down in. */
    public enum Stage { PREPARING, STARTING, OPENING, FOCUSING }

    /** The card's line, by what wants the player; the named ones take the launcher's name. */
    public enum Line {
        UPDATING(true), UPDATING_ANY(false),
        SIGN_IN(true), SIGN_IN_ANY(false),
        WAITING(true), WAITING_ANY(false),
        UAC(false);

        public final boolean named;

        Line(boolean named) {
            this.named = named;
        }
    }

    /** What the curtain shows while it is down. */
    public static final class View {
        /** The stage word; null before the host's first state, while the scene's own words show. */
        @Nullable public final Stage stage;
        /** The card while a launcher or Windows wants the player; null for none. */
        @Nullable public final Line attention;
        /** The launcher's name to fill into a named line; null for one this version does not know. */
        @Nullable public final String launcher;
        /** The waiting window's title, or empty. */
        @NonNull public final String windowTitle;
        /** Whether Show PC screen is offered: once the picture runs. */
        public final boolean dismissible;

        View(@Nullable Stage stage, @Nullable Line attention, @Nullable String launcher,
             @NonNull String windowTitle, boolean dismissible) {
            this.stage = stage;
            this.attention = attention;
            this.launcher = launcher;
            this.windowTitle = windowTitle;
            this.dismissible = dismissible;
        }
    }

    private final long startedMs;
    private boolean hasState;
    private long lastSequence;
    private int phase;
    private int promptKind;
    private String launcherId = "";
    private String title = "";
    private long heardMs = -1;
    private long pictureMs = -1;
    @Nullable
    private Lift lifted;
    @NonNull
    private String liftReason = "";

    /** The curtain of a launch that asked for it, started at {@code nowMs} (any monotonic clock). */
    public LaunchCurtainController(long nowMs) {
        this.startedMs = nowMs;
    }

    /**
     * Whether the stream's DESCRIBE offered 0x5548; without it the curtain lifts at once.
     *
     * @return the lift if it happened now, else null
     */
    @Nullable
    public Lift offered(boolean offered) {
        return offered ? null : lift(Lift.NOT_OFFERED, "");
    }

    /**
     * A state from the host. A frame whose sequence is not greater than the newest kept only counts
     * as a word from the host; a lifting phase (5..8, and any unknown value) lifts whatever its
     * sequence.
     *
     * @return the lift if it happened now, else null
     */
    @Nullable
    public Lift heard(long nowMs, int phase, int promptKind, long sequence,
                      @Nullable String launcher, @Nullable String title, @Nullable String reason) {
        if (lifted != null) {
            return null;
        }
        heardMs = nowMs;
        // An unknown phase never keeps a player behind the curtain
        int kind = phase < PHASE_PREPARING || phase > PHASE_FAILED ? PHASE_READY : phase;
        boolean stale = hasState && sequence <= lastSequence;
        if (stale && !isLifting(kind)) {
            return null;
        }
        if (!stale) {
            hasState = true;
            lastSequence = sequence;
            this.phase = kind;
            this.promptKind = promptKind < PROMPT_NONE || promptKind > PROMPT_UAC ? PROMPT_OTHER : promptKind;
            this.launcherId = launcher != null ? launcher : "";
            this.title = title != null ? title : "";
        }
        String why = reason != null ? reason : "";
        switch (kind) {
            case PHASE_READY:
                return lift(Lift.READY, "");
            case PHASE_DISMISSED:
                return lift(Lift.DISMISSED, "");
            case PHASE_TIMED_OUT:
                return lift(Lift.TIMED_OUT, why);
            case PHASE_FAILED:
                return lift(Lift.FAILED, why);
            default:
                return null;
        }
    }

    private static boolean isLifting(int phase) {
        return phase >= PHASE_READY;
    }

    /** The stream's first picture; the quiet watch starts here. */
    public void picture(long nowMs) {
        if (pictureMs < 0) {
            pictureMs = nowMs;
        }
    }

    /**
     * Lifts the curtain when the host went quiet or the launch passed the limit.
     *
     * @return the lift if it happened now, else null
     */
    @Nullable
    public Lift tick(long nowMs) {
        long due = dueMs();
        return due >= 0 && nowMs >= due ? lift(Lift.QUIET, "") : null;
    }

    /** When {@link #tick} lifts the curtain unless the host speaks first (same clock), or -1 once lifted. */
    public long dueMs() {
        if (lifted != null) {
            return -1;
        }
        long limit = startedMs + LIMIT_MS;
        if (pictureMs < 0) {
            return limit;
        }
        long last = Math.max(heardMs, pictureMs);
        return Math.min(last + QUIET_MS, limit);
    }

    /** The player chose Show PC screen: the curtain lifts at once, without the host. */
    @Nullable
    public Lift dismiss() {
        return lift(Lift.DISMISSED, "");
    }

    public boolean isDown() {
        return lifted == null;
    }

    @Nullable
    public Lift lifted() {
        return lifted;
    }

    /** The host's own words for a timeout or a failure; empty when it gave none. */
    @NonNull
    public String reason() {
        return liftReason;
    }

    /** What the curtain shows while it is down. */
    @NonNull
    public View view() {
        Stage stage = null;
        Line attention = null;
        String launcher = null;
        String windowTitle = "";
        if (hasState) {
            switch (phase) {
                case PHASE_PREPARING:
                    stage = Stage.PREPARING;
                    break;
                case PHASE_STARTING_APP:
                case PHASE_ATTENTION_NEEDED:
                    // The card keeps the start's word under it
                    stage = Stage.STARTING;
                    break;
                case PHASE_WAITING_WINDOW:
                    stage = Stage.OPENING;
                    break;
                case PHASE_FOCUSING_WINDOW:
                    stage = Stage.FOCUSING;
                    break;
                default:
                    break;
            }
            if (phase == PHASE_ATTENTION_NEEDED) {
                launcher = launcherName(launcherId);
                Line named;
                Line any;
                switch (promptKind) {
                    case PROMPT_UAC:
                        named = Line.UAC;
                        any = Line.UAC;
                        break;
                    case PROMPT_UPDATE:
                        named = Line.UPDATING;
                        any = Line.UPDATING_ANY;
                        break;
                    case PROMPT_SIGN_IN:
                        named = Line.SIGN_IN;
                        any = Line.SIGN_IN_ANY;
                        break;
                    default:
                        named = Line.WAITING;
                        any = Line.WAITING_ANY;
                        break;
                }
                attention = launcher != null || !named.named ? named : any;
                if (!attention.named) {
                    launcher = null;
                }
                windowTitle = title;
            }
        }
        return new View(stage, attention, launcher, windowTitle, pictureMs >= 0);
    }

    /** A launcher's name from the host's id; null for one this version does not know. */
    @Nullable
    public static String launcherName(@Nullable String id) {
        if (id == null) {
            return null;
        }
        switch (id) {
            case "steam": return "Steam";
            case "epic": return "Epic Games";
            case "ea": return "EA app";
            case "ubisoft": return "Ubisoft Connect";
            case "xbox": return "Xbox app";
            case "battlenet": return "Battle.net";
            case "gog": return "GOG Galaxy";
            case "riot": return "Riot Client";
            case "windows": return "Windows";
            default: return null;
        }
    }

    @Nullable
    private Lift lift(@NonNull Lift how, @NonNull String reason) {
        if (lifted != null) {
            return null;
        }
        lifted = how;
        liftReason = reason;
        return how;
    }
}
