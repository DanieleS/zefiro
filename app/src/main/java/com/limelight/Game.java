package com.limelight;


import static com.limelight.StartExternalDisplayControlReceiver.requestFocusToExternalDisplayControl;
import static com.limelight.binding.input.KeyboardTranslator.getModifier;
import static com.limelight.utils.ExternalDisplayControlActivity.SECONDARY_SCREEN_NOTIFICATION_ID;
import static com.limelight.utils.ExternalDisplayControlActivity.closeExternalDisplayControl;
import static com.limelight.utils.ServerHelper.getActiveDisplay;
import static com.limelight.utils.ServerHelper.getSecondaryDisplay;

import com.limelight.benchmark.BenchmarkGameRun;
import com.limelight.benchmark.BenchmarkSettings;
import com.limelight.benchmark.BenchmarkTypes;
import com.limelight.binding.PlatformBinding;
import com.limelight.binding.audio.AndroidAudioRenderer;
import com.limelight.binding.input.ControllerHandler;
import com.limelight.binding.input.GameInputDevice;
import com.limelight.binding.input.HeldMouseButtons;
import com.limelight.binding.input.KeyboardTranslator;
import com.limelight.binding.input.StaleGestures;
import com.limelight.binding.input.capture.InputCaptureManager;
import com.limelight.binding.input.capture.InputCaptureProvider;
import com.limelight.binding.input.touch.AbsoluteTouchContext;
import com.limelight.binding.input.touch.RelativeTouchContext;
import com.limelight.binding.input.driver.UsbDriverService;
import com.limelight.binding.input.evdev.EvdevListener;
import com.limelight.binding.input.touch.TouchContext;
import com.limelight.binding.input.touch.TrackpadContext;
import com.limelight.binding.input.virtual_controller.VirtualController;
import com.limelight.binding.input.virtual_controller.keyboard.KeyBoardController;
import com.limelight.binding.input.virtual_controller.keyboard.KeyBoardLayoutController;
import com.limelight.binding.video.CrashListener;
import com.limelight.binding.video.DisplayRefreshMeter;
import com.limelight.binding.video.DisplayRefreshTracker;
import com.limelight.binding.video.DecoderParking;
import com.limelight.binding.video.UpscalingPolicy;
import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.binding.video.MediaCodecHelper;
import com.limelight.binding.video.PerfOverlayListener;
import com.limelight.binding.video.PerfStats;
import com.limelight.binding.video.PyroWaveSupport;
import com.limelight.binding.video.Sdr10Policy;
import com.limelight.binding.video.StagedStreamExit;
import com.limelight.bitrate.BitrateSteps;
import com.limelight.bitrate.LiveBitrate;
import com.limelight.companion.CompanionAppLauncher;
import com.limelight.companion.CompanionDisplayManager;
import com.limelight.companion.CompanionState;
import com.limelight.companion.DisplayTargets;
import com.limelight.companion.TelemetryController;
import com.limelight.companion.TelemetryGate;
import com.limelight.nvstream.http.Achievement;
import com.limelight.stats.AchievementToast;
import com.limelight.stats.AchievementWatcher;
import com.limelight.stats.HostSession;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.NvConnectionListener;
import com.limelight.nvstream.ReconnectPolicy;
import com.limelight.nvstream.RoamingNetworkWatch;
import com.limelight.library.LibraryIntents;
import com.limelight.nvstream.StreamConfiguration;
import com.limelight.nvstream.StreamResumeLimit;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.GlPreferences;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.profiles.ProfilesManager;
import com.limelight.ui.ConnectionOverlay;
import com.limelight.ui.ExternalControllerView;
import com.limelight.ui.GameGestures;
import com.limelight.ui.LaunchCurtainController;
import com.limelight.stream.ControlsInputRouter;
import com.limelight.stream.ControlsSurface;
import com.limelight.stream.EdgeHandleView;
import com.limelight.stream.EdgeSwipe;
import com.limelight.stream.QuickSuspendController;
import com.limelight.stream.StreamCapabilities;
import com.limelight.stream.StreamControlsPanel;
import com.limelight.stream.StreamHud;
import com.limelight.stream.StreamResolutions;
import com.limelight.ui.ResolutionTransitionOverlay;
import com.limelight.ui.StreamContainer;
import com.limelight.ui.TextFocusKeyboard;
import com.limelight.utils.CacheHelper;
import com.limelight.utils.Dialog;
import com.limelight.utils.ExternalDisplayControlActivity;
import com.limelight.utils.LinkHealthSummary;
import com.limelight.utils.PanZoomHandler;
import com.limelight.utils.PerformanceDataTracker;
import com.limelight.utils.ServerHelper;
import com.limelight.utils.ShortcutHelper;
import com.limelight.utils.SpinnerDialog;
import com.limelight.utils.UiHelper;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.ActivityManager;
import android.app.PictureInPictureParams;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Outline;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Rational;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.View.OnGenericMotionListener;
import android.view.View.OnSystemUiVisibilityChangeListener;
import android.view.View.OnTouchListener;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.Window;
import android.view.RoundedCorner;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;
import android.widget.ImageButton;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import androidx.core.app.NotificationManagerCompat;
import androidx.preference.PreferenceManager;

import android.os.Looper;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Queue;
import java.util.ArrayDeque;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import android.view.SurfaceView;
import android.view.ViewGroup;


public class Game extends AppCompatActivity implements SurfaceHolder.Callback,
        OnGenericMotionListener, OnTouchListener, NvConnectionListener, EvdevListener,
        OnSystemUiVisibilityChangeListener, GameGestures, StreamContainer.InputCallbacks,
        ExternalControllerView.InputCallbacks,
        PerfOverlayListener, UsbDriverService.UsbDriverStateListener, View.OnKeyListener {
    public static Game instance;

    private int lastButtonState = 0;
    /**
     * Host mouse buttons held down outside lastButtonState: a stylus or eraser touching (left or
     * right), and a mouse's right button that Android reports as a Back key. As a
     * {@link HeldMouseButtons} set, so opening the controls can let go of them. Main thread only.
     */
    private int heldPointerButtons;
    /**
     * The touchscreen's, touchpad's or stylus's gesture under way as the controls opened was let
     * go of at the host; the rest of it is dropped until a new one starts, so the host never sees
     * a contact move or lift that it was told is gone. Main thread only.
     */
    private final StaleGestures staleGestures = new StaleGestures();
    /**
     * Mouse buttons sent down through mouseButtonEvent (the on-screen keyboard's, and the
     * root-only evdev mouse's on its own thread), as a {@link HeldMouseButtons} set, so opening
     * the controls can let go of them. Under sideInputLock.
     */
    private int heldSideMouseButtons;
    /**
     * Taken by the input that reaches the host outside the activity's paths (mouseButtonEvent,
     * keyboardEvent) to check the controls are shut and send a press as one step, and by the open
     * to let go of what they hold: a press either lands before that release or is not sent.
     */
    private final Object sideInputLock = new Object();
    // Touch or pen events went to the host as such, so it may have contacts down there
    private boolean hostTouchesSent;

    // Only 2 touches are supported
    private final TouchContext[] touchContextMap = new TouchContext[2];
    private final TouchContext[] trackpadContextMap = new TouchContext[2];
    private PanZoomHandler panZoomHandler;
    private long threeFingerDownTime = 0;
    private long fourFingerDownTime = 0;
    private long fiveFingerDownTime = 0;

    private static final int REFERENCE_HORIZ_RES = 1280;
    private static final int REFERENCE_VERT_RES = 720;

    private static final int STYLUS_DOWN_DEAD_ZONE_DELAY = 100;
    private static final int STYLUS_DOWN_DEAD_ZONE_RADIUS = 20;

    private static final int STYLUS_UP_DEAD_ZONE_DELAY = 150;
    private static final int STYLUS_UP_DEAD_ZONE_RADIUS = 50;

    private static final int THREE_FINGER_TAP_THRESHOLD = 300;
    private static final int FOUR_FINGER_TAP_THRESHOLD = 300;
    private static final int FIVE_FINGER_TAP_THRESHOLD = 300;

    private Handler timerHandler;

    private ControllerHandler controllerHandler;
    private KeyboardTranslator keyboardTranslator;
    private VirtualController virtualController;

    private KeyBoardController keyBoardController;

    private KeyBoardLayoutController keyBoardLayoutController;

    private PreferenceConfiguration prefConfig;
    private SharedPreferences tombstonePrefs;

    private int displayWidth;
    private int displayHeight;
    private int currentOrientation;

    public NvConnection conn;
    private ConnectionOverlay connectionOverlay;
    // The keys whose press the connection scene took, so their release is taken too.
    private final Set<Integer> connectionSceneKeys = new HashSet<>();
    /**
     * The phone's stream controls, drawn inside this window over the stream, and the edge pill
     * that opens them. GameMenu draws on the panel; the handle is hidden where the panel is not
     * the surface (an external display) and in picture-in-picture.
     */
    private StreamControlsPanel controlsPanel;
    private EdgeHandleView controlsHandle;
    /** The swipe in from anywhere along the right edge, the handle's own band aside. */
    private EdgeSwipe edgeSwipe;
    /**
     * While any in-stream controls surface is open (the side panel, the companion panel's sheet,
     * the external display's sheet), the pad and the keys go to it through this and never reach
     * the host. Asked first in every key and joystick path.
     */
    private ControlsInputRouter controlsInput;
    /**
     * Whether any controls surface is open, for the USB driver's pads: they report on their own
     * threads and never pass through controlsInput, so ControllerHandler asks this instead.
     * Written on the main thread, read on any.
     */
    private volatile boolean controlsOpenForPads;
    /**
     * The launch curtain (see LaunchCurtainController): the connection scene stays over the running
     * stream until the host says the game's window is in front. Nothing reaches the host while it
     * is down. Held and down are the same state; down is the volatile copy the pads' threads read.
     */
    private LaunchCurtainController launchCurtain;
    private boolean launchCurtainHeld;
    private volatile boolean launchCurtainDown;
    private final Handler launchCurtainHandler = new Handler(Looper.getMainLooper());
    private final Runnable launchCurtainWatchdog = this::onLaunchCurtainDue;
    // Suspend game / Resume game in the stream controls, on a host that announced Quick Suspend.
    private final Handler quickSuspendHandler = new Handler(Looper.getMainLooper());
    // Rebuilds the open controls (whichever GameMenu has them up) when the state changes; null while none is.
    private Runnable quickSuspendMenuRefresh;
    private final QuickSuspendController quickSuspend = new QuickSuspendController(
            new QuickSuspendController.Host() {
                @Override
                public boolean negotiated() {
                    return connected && conn != null && conn.isQuickSuspendNegotiated();
                }

                @Override
                public int send(int op) {
                    return conn != null ? conn.sendQuickSuspendRequest(op) : MoonBridge.LI_ERR_UNSUPPORTED;
                }

                @Override
                public void say(int text) {
                    if (!isFinishing()) {
                        Toast.makeText(Game.this, text, Toast.LENGTH_LONG).show();
                    }
                }

                @Override
                public void changed() {
                    Runnable refresh = quickSuspendMenuRefresh;
                    if (refresh != null) {
                        refresh.run();
                    }
                }

                @Override
                public Runnable postDelayed(Runnable task, long delayMs) {
                    quickSuspendHandler.postDelayed(task, delayMs);
                    return () -> quickSuspendHandler.removeCallbacks(task);
                }
            });
    // Carries those pads' navs to the main thread.
    private final Handler padNavHandler = new Handler(Looper.getMainLooper());
    /**
     * The host's keyboard keys we have sent down and not yet up, so opening the controls can
     * let go of them: their own key-ups will go to the controls instead. Any thread: the
     * root-only evdev keyboard reports on its own.
     */
    private final Set<Short> heldHostKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private boolean displayedFailureDialog = false;
    // The stream was stopped because something covered it (Home, a Google Play services prompt,
    // screen off) rather than ended here, so the session is picked back up when this shows again.
    private boolean resumeOnStart;
    // The resume went to ShortcutTrampoline, which starts a new Game: this one only finishes.
    private boolean handedOver;
    // Across instances: each resume is a new Game, and the cap has to outlive it
    private static final StreamResumeLimit resumeLimit = new StreamResumeLimit();
    private boolean connecting = false;
    public boolean connected = false;
    private boolean autoEnterPip = false;
    private boolean surfaceCreated = false;
    private boolean attemptedConnection = false;
    // When the stream started, for the end-of-session link health report. UI thread only.
    private long streamStartUptimeMs;
    private int suppressPipRefCount = 0;
    private String pcName;
    private String appName;
    private NvApp app;
    private float desiredRefreshRate;
    private StreamConfiguration streamConfig;
    private DisplayRefreshMeter refreshMeter;
    // Measures the display's refresh rate over the stream, for the next one (DisplayRefreshRates)
    private DisplayRefreshTracker refreshTracker;
    private Display streamRefreshDisplay;
    // Asking whether to stream at a frame rate that doesn't divide the refresh rate
    private AlertDialog refreshMismatchDialog;
    private boolean measureRefreshRate;

    private InputCaptureProvider inputCaptureProvider;
    private int modifierFlags = 0;
    private boolean grabbedInput = true;
    private boolean cursorVisible = false;
    private boolean isPanZoomMode = false;
    private boolean synthClickPending = false;
    private boolean pointerSwiping = false;
    private boolean waitingForAllModifiersUp = false;
    private int specialKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private StreamContainer streamContainer;
    private long synthTouchDownTime = 0;

    private boolean pendingDrag = false;
    private boolean isDragging = false;
    private float lastTouchDownX, lastTouchDownY;

    private long lastAbsTouchUpTime = 0;
    private long lastAbsTouchDownTime = 0;
    private float lastAbsTouchUpX, lastAbsTouchUpY;
    private float lastAbsTouchDownX, lastAbsTouchDownY;

    private boolean quitOnStop = false;
    // Set when BenchmarkActivity started this stream as one of its runs
    private BenchmarkGameRun benchmarkRun;
    // The launch was cancelled: once the connection is stopped, the game is quit on the host if
    // this launch is the one that started it (NvConnection#quitLaunchedApp).
    private boolean quitLaunchOnStop = false;
    private boolean overlayToggleZoomButtonShown;
    /**
     * The one line over the stream: the numbers when {@link #hudVisible}, the reconnect status
     * whenever there is one, and a health dot fed by both the numbers and the host's poor
     * connection reports. See {@link StreamHud} for which input wins.
     */
    private StreamHud streamHud;

    /**
     * Whether the user wants the HUD's numbers over the stream: the perf overlay setting at
     * start, then the Overlay tile. Only the HUD; the companion panel gets the stats regardless
     * (see {@link #perfStatsWanted()}).
     */
    private boolean hudVisible;

    /**
     * Whether this session has a companion panel that could show the stats: the panel switched on
     * in settings and a second display for it, whatever its power state or owner right now. The
     * same session-long question {@link TelemetryGate} asks, for the same reason: the panel can
     * be hidden, borrowed by a companion app or blanked, and come back, and the decoder must
     * still be measuring when it does.
     */
    private boolean hasCompanionPanel() {
        return TelemetryGate.shouldStart(CompanionDisplayManager.isConfigured(this),
                DisplayTargets.findCompanionHardwareId(this));
    }

    /**
     * Whether the decoder should measure at all: for the HUD, and independently for the companion
     * panel, so on a two-screen device the top screen can show the HUD while the bottom shows the
     * stats at the same time.
     */
    private boolean perfStatsWanted() {
        // Also while the side panel is open, for the numbers in its header.
        return hudVisible || hasCompanionPanel() || (controlsPanel != null && controlsPanel.isOpen());
    }

    private MediaCodecDecoderRenderer decoderRenderer;
    private boolean reportedCrash;
    // What the decoder was built with in onCreate, so a reconnect attempt builds the same one
    private boolean decoderNetworkMetered;
    private boolean decoderWillStreamHdr;
    // 10-bit formats offered for 10-bit SDR (the setting), without asking the PC for HDR.
    private boolean streamSdr10;
    private boolean decoderInvertResolution;
    private String decoderGlRenderer;

    private WifiManager.WifiLock highPerfWifiLock;
    private WifiManager.WifiLock lowLatencyWifiLock;

    private boolean connectedToUsbDriverService = false;
    private ServiceConnection usbDriverServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
            UsbDriverService.UsbDriverBinder binder = (UsbDriverService.UsbDriverBinder) iBinder;
            binder.setListener(controllerHandler);
            binder.setStateListener(Game.this);
            binder.start();
            connectedToUsbDriverService = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            connectedToUsbDriverService = false;
        }
    };

    public static final String EXTRA_HOST = "Host";
    public static final String EXTRA_PORT = "Port";
    public static final String EXTRA_HTTPS_PORT = "HttpsPort";
    public static final String EXTRA_APP_NAME = "AppName";
    public static final String EXTRA_APP_UUID = "AppUUID";
    public static final String EXTRA_APP_ID = "AppId";
    public static final String EXTRA_UNIQUEID = "UniqueId";
    public static final String EXTRA_PC_UUID = "UUID";
    public static final String EXTRA_PC_NAME = "PcName";
    public static final String EXTRA_APP_HDR = "HDR";
    public static final String EXTRA_SERVER_CERT = "ServerCert";
    public static final String EXTRA_VDISPLAY = "VirtualDisplay";
    public static final String EXTRA_SERVER_COMMANDS = "ServerCommands";
    public static final String EXTRA_DISPLAY_ID = "DisplayID";

    public static final String CLIPBOARD_IDENTIFIER = "ArtemisStreaming";

    private String appUUID;
    private String host;
    private int port;
    private int httpsPort;
    private int appId;
    private String uniqueId;
    private X509Certificate serverCert;
    private boolean vDisplay;
    private ArrayList<String> serverCommands;

    private ViewParent rootView;
    private ClipboardManager clipboardManager;
    private boolean clipboardSyncRunning = false;

    private NvHTTP httpConn;
    /** Follows the host's game telemetry for as long as this stream lasts. Null when not streaming. */
    private TelemetryController telemetryController;

    // Follows SuccessStory's unlocks for the "achievement unlocked" toast while the stream runs.
    private AchievementWatcher achievementWatcher;
    private HostSession achievementSession;

    /**
     * The bitrate the stream was started with: the settings', or the metered one, or the PyroWave
     * budget when PyroWave was offered.
     */
    private int streamBitrateKbps;
    /**
     * The bitrate moonlight-common-c switches to when PyroWave was offered but not negotiated
     * (the settings' or the metered one), or 0 when PyroWave was not offered.
     */
    private int pyroWaveFallbackBitrateKbps;
    /** Changes the bitrate mid-stream, by hand or adaptively, on hosts that allow it. Null when not streaming. */
    private LiveBitrate liveBitrate;

    public interface GameMenuCallbacks {
        void showMenu(GameInputDevice devic);
        void hideMenu();
        boolean isMenuOpen();
        /** Steer the open menu; returns whether it took the input. */
        boolean onNav(ControlsSurface.Nav nav);
        /** The companion panel came or went: move open controls to where they now belong. */
        void onPanelShowingChanged(boolean showing);
    }

    public GameMenuCallbacks gameMenuCallbacks;

    public boolean isInputOnly = true;
    public boolean allowChangeMouseMode = true;
    // The mouse mode last applied (an index in R.array.mouse_mode_names), for the controls'
    // check mark; -1 until initMouseMode has run.
    private int mouseModeIndex = -1;
    private boolean onExternelDisplay = false;
    private ImageButton overlayToggleButton;
    private static final float CLICK_ACTION_THRESHOLD = 5;

    // Zoom button drag state
    private float zoomButtonDX, zoomButtonDY;
    private boolean isZoomButtonMoving = false;
    private float zoomButtonStartX, zoomButtonStartY;

    // Queue for batching commitText payloads
    private static final int UTF8_CHUNK_SIZE = 512;
    private final Queue<String> commitTextQueue = new ArrayDeque<>();
    private final Handler commitTextHandler = new Handler(Looper.getMainLooper());

    // The keyboard raised when the host reports a focused text field. Main thread only.
    private TextFocusKeyboard textFocusKeyboard;
    private final Handler textFocusHandler = new Handler(Looper.getMainLooper());
    // Below API 30 the IME's visibility can't be read back, so remember whether it is up
    private boolean mainImeRaised;
    // When we last toggled it up. Toggling again while it is still coming up would close it.
    private long mainImeRaisedAt;
    private static final long MAIN_IME_SETTLE_MS = 500;
    // The host reports focus as soon as its control stream is up, which can be before the
    // stream is; the last report is kept until then
    private byte pendingTextFocus = TextFocusKeyboard.FOCUS_NONE;

    // Focus passes through a non-text element when clicking from one field to the next, so the
    // keyboard waits a moment before going away rather than dropping and coming straight back.
    private static final long TEXT_FOCUS_DISMISS_DELAY_MS = 150;
    private final Runnable dismissTextFocusKeyboard = () -> {
        if (textFocusKeyboard != null) {
            textFocusKeyboard.onFocus(TextFocusKeyboard.FOCUS_NONE);
        }
    };

    private final Runnable flushCommitTextQueue = new Runnable() {
        @Override
        public void run() {
            if (commitTextQueue.isEmpty()) {
                return;
            }
            String chunk = commitTextQueue.poll();
            if (conn != null) {
                conn.sendUtf8Text(chunk);
            }
            if (!commitTextQueue.isEmpty()) {
                commitTextHandler.postDelayed(this, 15);
            }
        }
    };

    private final Runnable backgroundPing = () -> {
        if (connected) {
            timerHandler.postDelayed(Game.this.backgroundPing, 20);
            MoonBridge.sendEmptyPayload();
        }
    };

    // Builds the video decoder: once in onCreate, and again for every reconnect attempt, since a
    // renderer that has been stopped cannot be started again.
    private MediaCodecDecoderRenderer createDecoderRenderer() {
        MediaCodecDecoderRenderer renderer = new MediaCodecDecoderRenderer(
                this,
                prefConfig,
                new CrashListener() {
                    @Override
                    public void notifyCrash(Exception e) {
                        // The MediaCodec instance is going down due to a crash
                        // let's tell the user something when they open the app again

                        // We must use commit because the app will crash when we return from this function
                        tombstonePrefs.edit().putInt("CrashCount", tombstonePrefs.getInt("CrashCount", 0) + 1).commit();
                        reportedCrash = true;
                    }
                },
                tombstonePrefs.getInt("CrashCount", 0),
                decoderNetworkMetered,
                decoderWillStreamHdr,
                decoderInvertResolution,
                decoderGlRenderer,
                this);

        // The renderer seeds itself from the perf overlay preference, which says nothing about
        // the companion. Tell it who is really watching.
        renderer.setPerfStatsRequested(perfStatsWanted());
        renderer.setSdr10Requested(streamSdr10);

// --- Force tight thresholds (prefConfig.forceTightThresholds) ---
        try {
            boolean forceTight = false;
            if (prefConfig != null) {
                try {
                    java.lang.reflect.Field f = prefConfig.getClass().getDeclaredField("forceTightThresholds");
                    f.setAccessible(true);
                    Object v = f.get(prefConfig);
                    if (v instanceof Boolean) forceTight = (Boolean) v;
                } catch (Throwable ignored) {}
            }
            try { renderer.setForceTightThresholds(forceTight); } catch (Throwable ignored) {}
            if (forceTight) {
                LimeLog.info("ForceTightThresholds enabled: using vsync-based thresholds on all devices");
            }
        } catch (Throwable ignored) {}

// --- latency profile selection ---
        // NB: this must not touch prefConfig.framePacing. Forcing BALANCED sent every stream
        // through the Choreographer path, which renders at most one frame per vsync callback
        // (some devices deliver those at 60 Hz on a 120 Hz panel), and made the frame pacing
        // setting a no-op. "Prefer lower delays" tunes the mode the user picked instead.
        try {
            if (prefConfig != null && prefConfig.preferLowerDelays) {
                // Intermediate: more responsive than Balanced but not 0 µs
                renderer.setPreferLowerDelays(true);
                renderer.setPreferLowerDelaysTimeoutUs(500);  // 0.5 ms
                LimeLog.info("PreferLowerDelays: preferLowerDelays=true, timeout=500us, pacing=" + prefConfig.framePacing);
            } else {
                renderer.setPreferLowerDelays(false);
                renderer.setPreferLowerDelaysTimeoutUs(2000); // 2 ms
                LimeLog.info("PreferLowerDelays: preferLowerDelays=false, timeout=2000us, pacing=" + prefConfig.framePacing);
            }
        } catch (Throwable ignored) {}

        return renderer;
    }

    @SuppressLint({"MissingInflatedId", "ClickableViewAccessibility"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        instance = this;
        timerHandler = new Handler(Looper.getMainLooper());

        UiHelper.setLocale(this);

        // We don't want a title bar
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        // Read the stream preferences
        prefConfig = PreferenceConfiguration.readPreferences(this);
        tombstonePrefs = Game.this.getSharedPreferences("DecoderTombstone", 0);

        // A benchmark run changes the settings of this stream only, in memory
        benchmarkRun = BenchmarkGameRun.fromIntent(getIntent());
        if (benchmarkRun != null) {
            benchmarkRun.applyTo(prefConfig);
        }

        if (prefConfig.fullScreen) {
            // Full-screen
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

            // If we're going to use immersive mode, we want to have
            // the entire screen
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);

        // Listen for UI visibility events
        getWindow().getDecorView().setOnSystemUiVisibilityChangeListener(this);

        // Change volume button behavior
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        // Inflate the content
        setContentView(R.layout.activity_game);

        clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);

        // Bring up the connection scene. It is filled in with the game's cover and name
        // once the intent extras are read below. Its Cancel, and the panel's, give the launch up.
        connectionOverlay = new ConnectionOverlay(findViewById(R.id.connectionOverlay), this,
                findViewById(R.id.streamContainer), this::cancelLaunch);
        CompanionDisplayManager.setLaunchCancelListener(launchCancel);


        Display currentDisplay = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            int displayId = getIntent().getIntExtra(EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY);
            currentDisplay = getSystemService(DisplayManager.class).getDisplay(displayId);
        }

        if (currentDisplay == null) {
            currentDisplay = getWindowManager().getDefaultDisplay();
        }

        onExternelDisplay = currentDisplay.getDisplayId() != Display.DEFAULT_DISPLAY;

        boolean shouldInvertDecoderResolution = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && onExternelDisplay
                && prefConfig.renderMode == 0 // For 3D we want to maintain configured resolution
        ) {
            Display.Mode currentMode = currentDisplay.getMode();
            displayWidth = currentMode.getPhysicalWidth();
            displayHeight = currentMode.getPhysicalHeight();
            prefConfig.width = displayWidth;
            prefConfig.height = displayHeight;
            prefConfig.fps = currentMode.getRefreshRate();
            prefConfig.videoScaleMode = PreferenceConfiguration.ScaleMode.STRETCH;
            prefConfig.showOverlayZoomToggleButton = false;
            prefConfig.enablePip = false;
            currentOrientation = Configuration.ORIENTATION_LANDSCAPE;
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE);
        } else {
            if (prefConfig.renderMode != 0) {
                prefConfig.videoScaleMode = PreferenceConfiguration.ScaleMode.STRETCH;
            }

            if (prefConfig.autoOrientation) {
                currentOrientation = getResources().getConfiguration().orientation;
            } else {
                currentOrientation = Configuration.ORIENTATION_LANDSCAPE;
            }

            boolean portraitMode = currentOrientation == Configuration.ORIENTATION_PORTRAIT;
            shouldInvertDecoderResolution = portraitMode && prefConfig.autoInvertVideoResolution;

            displayWidth = shouldInvertDecoderResolution ? prefConfig.height : prefConfig.width;
            displayHeight = shouldInvertDecoderResolution ? prefConfig.width : prefConfig.height;

            // Enter landscape unless we're on a square screen
            setPreferredOrientationForActivity();
        }


        // The window runs under the cutout, edge to edge: the stream view is fitted to the
        // stream's aspect and centred in the whole screen. Kept out of the cutout, a landscape
        // window with one on its long edge lost a band that the video then sat below, off
        // centre. The side panel and the overlays keep clear of the cutout themselves.
        // The one exception is "Native, clear of the cutout": a size of the screen less the
        // cutout's band, which fills the window only while the window leaves that band out.
        // Centred in the whole screen, half the band it was made to avoid would fall under
        // the notch.
        // Safe fit also runs under the cutout, and keeps the stream view clear of it, of the
        // rounded corners and of the gesture strip by margins (keepStreamClearOfCorners).
        if (prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.STRETCH
                || prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.SAFE_FIT
                || !isCutoutFreeResolution(displayWidth, displayHeight)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            }
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                getWindow().getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
        }

        //光标是否显示
        cursorVisible = prefConfig.enableMouseLocalCursor;

        // Listen for non-touch events on the game surface
        streamContainer = findViewById(R.id.streamContainer);
        streamContainer.init(this, prefConfig);
        streamContainer.setOnGenericMotionListener(this);
        streamContainer.setOnKeyListener(this);
        streamContainer.setInputCallbacks(this);
        streamContainer.setCommitTextEnabled(prefConfig.enableCommitText);

        rootView = streamContainer.getParent();

        if (prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.SAFE_FIT) {
            keepStreamClearOfCorners(streamContainer);
        }

        //串流画面 顶部居中显示
        if(prefConfig.alignDisplayTopCenter){
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) streamContainer.getLayoutParams();
            params.gravity = Gravity.CENTER_HORIZONTAL|Gravity.TOP;
        }
        // Listen for touch events on the background touch view to enable trackpad mode
        // to work on areas outside of the StreamView itself. We use a separate View
        // for this rather than just handling it at the Activity level, because that
        // allows proper touch splitting, which the OSC relies upon.
        View backgroundTouchView = findViewById(R.id.backgroundTouchView);
        backgroundTouchView.setOnTouchListener(this);


        panZoomHandler = new PanZoomHandler(
                getApplicationContext(),
                this,
                streamContainer.getSurfaceView(),
                streamContainer,
                prefConfig
        );

        // Restore previous zoom & pan if enabled and saved
        if (prefConfig.rememberZoomPan) {
            streamContainer.post(() -> panZoomHandler.setInitialZoomAndPan(
                    prefConfig.zoomScale,
                    prefConfig.panOffsetX,
                    prefConfig.panOffsetY
            ));
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Request unbuffered input event dispatching for all input classes we handle here.
            // Without this, input events are buffered to be delivered in lock-step with VBlank,
            // artificially increasing input latency while streaming.
            streamContainer.requestUnbufferedDispatch(
                    InputDevice.SOURCE_CLASS_BUTTON | // Keyboards
                            InputDevice.SOURCE_CLASS_JOYSTICK | // Gamepads
                            InputDevice.SOURCE_CLASS_POINTER | // Touchscreens and mice (w/o pointer capture)
                            InputDevice.SOURCE_CLASS_POSITION | // Touchpads
                            InputDevice.SOURCE_CLASS_TRACKBALL // Mice (pointer capture)
            );
            backgroundTouchView.requestUnbufferedDispatch(
                    InputDevice.SOURCE_CLASS_BUTTON | // Keyboards
                            InputDevice.SOURCE_CLASS_JOYSTICK | // Gamepads
                            InputDevice.SOURCE_CLASS_POINTER | // Touchscreens and mice (w/o pointer capture)
                            InputDevice.SOURCE_CLASS_POSITION | // Touchpads
                            InputDevice.SOURCE_CLASS_TRACKBALL // Mice (pointer capture)
            );
        }

        streamHud = findViewById(R.id.streamHud);
        controlsPanel = findViewById(R.id.controlsPanel);
        controlsHandle = findViewById(R.id.controlsHandle);
        // As wide as the handle's touch zone, and as far as the handle's own swipe goes.
        edgeSwipe = new EdgeSwipe(UiHelper.dpToPx(this, 24), UiHelper.dpToPx(this, 16));
        // The window runs under the cutout; the overlays on it must not sit under the notch.
        keepClearOfCutout(streamHud, true, true, false);
        keepClearOfCutout(controlsHandle, false, false, true);
        keepClearOfCutout(findViewById(R.id.overlayToggleZoomButton), false, true, false);

        inputCaptureProvider = InputCaptureManager.getInputCaptureProvider(this, this);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            streamContainer.setOnCapturedPointerListener(new View.OnCapturedPointerListener() {
                @Override
                public boolean onCapturedPointer(View view, MotionEvent motionEvent) {
//                    LimeLog.info("onCapturedPointer="+motionEvent.toString());
//                    LimeLog.info("onCapturedPointer-Device="+motionEvent.getDevice().toString());
                    // A capture asked for before the controls opened can still land under them:
                    // resumeHostInput's recapture runs 500 ms late, and a quick close and reopen
                    // beats it. The mouse could then neither reach the panel nor stop reaching
                    // the host, so let it go again and send nothing.
                    if (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
                        view.releasePointerCapture();
                        return true;
                    }
                    return handleMotionEvent(view, motionEvent);
                }
            });
        }

        // Warn the user if they're on a metered connection
        ConnectivityManager connMgr = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean isMetered = connMgr.isActiveNetworkMetered();
        if (isMetered) {
            displayTransientMessage(getResources().getString(R.string.conn_metered));
        }

        // Make sure Wi-Fi is fully powered up
        WifiManager wifiMgr = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        try {
            highPerfWifiLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Moonlight High Perf Lock");
            highPerfWifiLock.setReferenceCounted(false);
            highPerfWifiLock.acquire();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !breaksInLowLatencyMode(wifiMgr)) {
                lowLatencyWifiLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Moonlight Low Latency Lock");
                lowLatencyWifiLock.setReferenceCounted(false);
                lowLatencyWifiLock.acquire();
            }
        } catch (SecurityException e) {
            // Some Samsung Galaxy S10+/S10e devices throw a SecurityException from
            // WifiLock.acquire() even though we have android.permission.WAKE_LOCK in our manifest.
            e.printStackTrace();
        }

        appName = Game.this.getIntent().getStringExtra(EXTRA_APP_NAME);
        pcName = Game.this.getIntent().getStringExtra(EXTRA_PC_NAME);

        host = Game.this.getIntent().getStringExtra(EXTRA_HOST);
        port = Game.this.getIntent().getIntExtra(EXTRA_PORT, NvHTTP.DEFAULT_HTTP_PORT);
        httpsPort = Game.this.getIntent().getIntExtra(EXTRA_HTTPS_PORT, 0); // 0 is treated as unknown
        appUUID = Game.this.getIntent().getStringExtra(EXTRA_APP_UUID);
        appId = Game.this.getIntent().getIntExtra(EXTRA_APP_ID, StreamConfiguration.INVALID_APP_ID);
        if (appName == null || appName.isEmpty()) {
            // A launch that named the game by its ids alone (a PC shortcut rejoining it, a link):
            // the PC's cached list knows the name, and every surface titles the stream by it,
            // the PC's name staying the subtitle. Without it the controls fell back to a
            // generic title and the stats to the PC alone, flipping between runs.
            appName = ServerHelper.cachedAppName(this, getIntent().getStringExtra(EXTRA_PC_UUID),
                    appUUID, appId);
        }
        controlsPanel.setSession(appName, pcName);
        uniqueId = Game.this.getIntent().getStringExtra(EXTRA_UNIQUEID);
        vDisplay = Game.this.getIntent().getBooleanExtra(EXTRA_VDISPLAY, false);
        serverCommands = Game.this.getIntent().getStringArrayListExtra(EXTRA_SERVER_COMMANDS);
        boolean appSupportsHdr = Game.this.getIntent().getBooleanExtra(EXTRA_APP_HDR, false);
        byte[] derCertData = Game.this.getIntent().getByteArrayExtra(EXTRA_SERVER_CERT);

        app = new NvApp(appName != null ? appName : "app", appUUID, appId, appSupportsHdr);

        try {
            if (derCertData != null) {
                serverCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(derCertData));

                httpConn = new NvHTTP(new ComputerDetails.AddressTuple(host, port), httpsPort, uniqueId, serverCert, PlatformBinding.getCryptoProvider(this));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        // Now that the game is known, dress the connection scene: its cover (the same file
        // the library caches) and its name, with the host underneath. A launch that skipped the
        // library may find nothing cached, so the scene may ask the host for the art itself.
        String pcUuid = getIntent().getStringExtra(EXTRA_PC_UUID);
        File boxArt = pcUuid != null
                ? CacheHelper.openPath(false, getCacheDir(), "boxart", pcUuid, appId + ".png")
                : null;
        final NvHTTP coverConn = httpConn;
        final NvApp coverApp = app;
        connectionOverlay.bind(boxArt,
                coverConn != null && appId != StreamConfiguration.INVALID_APP_ID
                        ? () -> coverConn.getBoxArt(coverApp)
                        : null,
                appName, pcName);
        // Behind it, the game's background art when the host's metadata (the library's copy on
        // disk) says it has one, and the game's history for the companion panel.
        final int backgroundAppId = appId;
        connectionOverlay.loadHostArt(getCacheDir(), pcUuid, appUUID,
                coverConn != null && appId != StreamConfiguration.INVALID_APP_ID
                        ? () -> coverConn.getBackgroundArt(backgroundAppId)
                        : null);
        // The same cover, small, beside the title in the side panel's header.
        controlsPanel.setCover(boxArt);

        if (appId == StreamConfiguration.INVALID_APP_ID) {
            finish();
            return;
        }

        // Initialize the MediaCodec helper before creating the decoder
        GlPreferences glPrefs = GlPreferences.readPreferences(this);
        MediaCodecHelper.initialize(this, glPrefs.glRenderer);

        // Check if the user has enabled HDR
        boolean willStreamHdr = false;
        if (prefConfig.enableHdr) {
            if (onExternelDisplay) {
                // Enforce HDR on unsupported hardware can still enable 10bit streaming for better quality
                willStreamHdr = true;
            } else {
                // Start our HDR checklist
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    Display.HdrCapabilities hdrCaps = currentDisplay.getHdrCapabilities();

                    // We must now ensure our display is compatible with HDR10
                    if (hdrCaps != null) {
                        // getHdrCapabilities() returns null on Lenovo Lenovo Mirage Solo (vega), Android 8.0
                        for (int hdrType : hdrCaps.getSupportedHdrTypes()) {
                            if (hdrType == Display.HdrCapabilities.HDR_TYPE_HDR10) {
                                willStreamHdr = true;
                                break;
                            }
                        }
                    }

                    if (!willStreamHdr) {
                        // Nope, no HDR for us :(
                        Toast.makeText(this, "Display does not support HDR10", Toast.LENGTH_LONG).show();
                    }
                }
                else {
                    Toast.makeText(this, "HDR requires Android 7.0 or later", Toast.LENGTH_LONG).show();
                }
            }
        }

        // Settled before the decoder is built below, which asks perfStatsWanted() at once.
        hudVisible = prefConfig.enablePerfOverlay;
        streamHud.setStatsShown(hudVisible);

        // Kept for createDecoderRenderer(), which also builds the decoder of each reconnect attempt
        decoderNetworkMetered = connMgr.isActiveNetworkMetered();
        decoderWillStreamHdr = willStreamHdr;
        decoderInvertResolution = shouldInvertDecoderResolution;
        decoderGlRenderer = glPrefs.glRenderer;
        decoderRenderer = createDecoderRenderer();

// Don't stream HDR if the decoder can't support it
        if (willStreamHdr && !decoderRenderer.isHevcMain10Hdr10Supported() && !decoderRenderer.isAv1Main10Supported()) {
            willStreamHdr = false;
            Toast.makeText(this, "Decoder does not support HDR10 profile", Toast.LENGTH_LONG).show();
        }
        // Display a message to the user if HEVC was forced on but we still didn't find a decoder
        if (prefConfig.videoFormat == PreferenceConfiguration.FormatOption.FORCE_HEVC && !decoderRenderer.isHevcSupported()) {
            Toast.makeText(this, "No HEVC decoder found", Toast.LENGTH_LONG).show();
        }

        // Display a message to the user if AV1 was forced on but we still didn't find a decoder
        if (prefConfig.videoFormat == PreferenceConfiguration.FormatOption.FORCE_AV1 && !decoderRenderer.isAv1Supported()) {
            Toast.makeText(this, "No AV1 decoder found", Toast.LENGTH_LONG).show();
        }

        // H.264 is always supported
        int supportedVideoFormats = MoonBridge.VIDEO_FORMAT_H264;
        if (decoderRenderer.isHevcSupported()) {
            supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_H265;
            if (willStreamHdr && decoderRenderer.isHevcMain10Hdr10Supported()) {
                supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_H265_MAIN10;
            }
        }
        if (decoderRenderer.isAv1Supported()) {
            supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_AV1_MAIN8;
            if (willStreamHdr && decoderRenderer.isAv1Main10Supported()) {
                supportedVideoFormats |= MoonBridge.VIDEO_FORMAT_AV1_MAIN10;
            }
        }

        // 10-bit SDR: the 10-bit formats without HDR. HDR, when granted, wins.
        boolean sdr10Hevc = decoderRenderer.isHevcMain10Supported();
        boolean sdr10Av1 = decoderRenderer.isAv1Main10SdrSupported();
        Sdr10Policy.Refusal sdr10Refusal = Sdr10Policy.refusal(prefConfig.enableSdr10Bit, willStreamHdr,
                sdr10Hevc, sdr10Av1, prefConfig.experimentalPacked444);
        int sdr10Formats = Sdr10Policy.formats(sdr10Refusal, sdr10Hevc, sdr10Av1);
        streamSdr10 = sdr10Formats != 0;
        decoderRenderer.setSdr10Requested(streamSdr10);
        supportedVideoFormats |= sdr10Formats;
        if (Sdr10Policy.worthSaying(sdr10Refusal)) {
            LimeLog.warning("10-bit SDR enabled but not used: " + sdr10Refusal);
            Toast.makeText(this, getString(R.string.stream_sdr10_unavailable, getString(
                    sdr10Refusal == Sdr10Policy.Refusal.PACKED_444 ? R.string.stream_sdr10_reason_packed :
                            R.string.stream_sdr10_reason_decoder)), Toast.LENGTH_LONG).show();
        }

        int bitrate = isMetered ? prefConfig.meteredBitrate : prefConfig.bitrate;
        int pyroWaveFallbackBitrate = 0;

        // PyroWave is opt-in: it trades hundreds of Mbps for its latency. It goes on top of the
        // formats above, which stay as the fallback for hosts without it (or with another
        // PyroWave revision). The Vulkan probe only runs when it is enabled.
        if (prefConfig.enablePyroWave && prefConfig.experimentalPacked444) {
            // Provisional: packed full chroma needs the 10-bit formats PyroWave would strip, and
            // the two never combine, so the option wins while it is on
            LimeLog.info("PyroWave is not offered while experimental full chroma is on");
        }
        else if (prefConfig.enablePyroWave) {
            boolean pyroWaveSupported = false;
            if (prefConfig.renderMode != 0) {
                // The 3D modes render through a GL SurfaceTexture, not a Surface Vulkan can own
                LimeLog.info("PyroWave is not offered in the 3D render modes");
            }
            else if (isMetered) {
                LimeLog.info("PyroWave is not offered on a metered network");
            }
            else if (PyroWaveSupport.hasStartFailed()) {
                Toast.makeText(this, getString(R.string.toast_pyrowave_start_failed), Toast.LENGTH_LONG).show();
            }
            else {
                // Normally cached already: the app probes in the background at start and when
                // the setting is switched on
                pyroWaveSupported = PyroWaveSupport.isCandidateDevice(this) &&
                        MoonBridge.pyroWaveIsSupported();
                if (!pyroWaveSupported) {
                    Toast.makeText(this, getString(R.string.toast_pyrowave_unsupported), Toast.LENGTH_LONG).show();
                }
            }
            supportedVideoFormats = PyroWaveSupport.addPyroWave(supportedVideoFormats, true, pyroWaveSupported);
            if (pyroWaveSupported) {
                // The PyroWave budget is far above a sensible AV1/HEVC/H.264 bitrate, so
                // moonlight-common-c switches back to the regular one if PyroWave is not negotiated
                pyroWaveFallbackBitrate = bitrate;
                bitrate = PyroWaveSupport.bitrateKbps(prefConfig.pyroWaveBitrate,
                        displayWidth, displayHeight, prefConfig.fps);
                LimeLog.info("Offering PyroWave at " + bitrate / 1000 + " Mbps (it looks clean from " +
                        PyroWaveSupport.cleanBitrateKbps(displayWidth, displayHeight, prefConfig.fps) / 1000 +
                        " Mbps at this resolution and frame rate), or " + pyroWaveFallbackBitrate / 1000 +
                        " Mbps for another codec");
            }
        }

        int gamepadMask = ControllerHandler.getAttachedControllerMask(this);
        if (!prefConfig.multiController) {
            // Always set gamepad 1 present for when multi-controller is
            // disabled for games that don't properly support detection
            // of gamepads removed and replugged at runtime.
            gamepadMask = 1;
        }
        if (prefConfig.onscreenController) {
            // If we're using OSC, always set at least gamepad 1.
            gamepadMask |= 1;
        }

        // Set to the optimal mode for streaming
        float displayRefreshRate = prepareDisplayForRendering(currentDisplay);
        LimeLog.info("Display refresh rate: "+displayRefreshRate);

        // If the user requested frame pacing using a capped FPS, we will need to change our
        // desired FPS setting here in accordance with the active display refresh rate.
        int roundedRefreshRate = Math.round(displayRefreshRate);
        float chosenFrameRate = prefConfig.fps;
        if (prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS) {
            if (prefConfig.fps >= roundedRefreshRate) {
                if (prefConfig.fps > roundedRefreshRate + 3) {
                    // Use frame drops when rendering above the screen frame rate
                    prefConfig.framePacing = PreferenceConfiguration.FRAME_PACING_BALANCED;
                    LimeLog.info("Using drop mode for FPS > Hz");
                } else if (roundedRefreshRate <= 49) {
                    // Let's avoid clearly bogus refresh rates and fall back to legacy rendering
                    prefConfig.framePacing = PreferenceConfiguration.FRAME_PACING_BALANCED;
                    LimeLog.info("Bogus refresh rate: " + roundedRefreshRate);
                }
                else {
                    chosenFrameRate = roundedRefreshRate - 1;
                    LimeLog.info("Adjusting FPS target for screen to " + chosenFrameRate);
                }
            }
        }

        if (prefConfig.framePacingWarpFactor > 0) {
            chosenFrameRate *= prefConfig.framePacingWarpFactor;
        }

        // Vibepollo captures and encodes at exactly clientRefreshRateX100 when it rounds to the
        // requested FPS, so send the rate that lines up with our vsyncs, or none. This uses the
        // nominal refresh rate; it's replaced by a measured one before the connection starts.
        int requestedFps = chosenFrameRate == (int) chosenFrameRate ? (int) chosenFrameRate : 0;
        int clientRefreshRateX100 = DisplayRefreshMeter.clientRefreshRateX100(displayRefreshRate, requestedFps);
        // Worth measuring when the refresh rate we asked for (the panel may not be there yet)
        // lines up with the stream. The main thread's vsyncs are the primary display's, so a
        // stream on an external display keeps the nominal rate.
        measureRefreshRate = !onExternelDisplay &&
                DisplayRefreshMeter.clientRefreshRateX100(desiredRefreshRate, requestedFps) > 0;

        // The bitrate the stream starts with: the PyroWave budget when PyroWave is offered, and
        // the one it falls back to otherwise
        streamBitrateKbps = bitrate;
        pyroWaveFallbackBitrateKbps = pyroWaveFallbackBitrate;
        StreamConfiguration config = new StreamConfiguration.Builder()
                .setResolution(
                        displayWidth,
                        displayHeight
                )
                .setLaunchRefreshRate(prefConfig.fps)
                .setRefreshRate(chosenFrameRate)
                .setVirtualDisplay(vDisplay)
                .setResolutionScaleFactor(prefConfig.resolutionScaleFactor)
                .setApp(app)
                .setEnableUltraLowLatency(prefConfig.enableUltraLowLatency)
                .setEnableTextFocusHints(prefConfig.textFocusKeyboard)
                .setBitrate(bitrate)
                .setPyroWaveFallbackBitrate(pyroWaveFallbackBitrate)
                .setEnableSops(prefConfig.enableSops)
                .enableLocalAudioPlayback(prefConfig.playHostAudio)
                .setMaxPacketSize(1392)
                .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_AUTO) // NvConnection will perform LAN and VPN detection
                .setSupportedVideoFormats(supportedVideoFormats)
                .setSdr10Bit(streamSdr10)
                .setPacked444(prefConfig.experimentalPacked444)
                .setAttachedGamepadMask(gamepadMask)
                .setClientRefreshRateX100(clientRefreshRateX100)
                .setAudioConfiguration(prefConfig.audioConfiguration)
                .setColorSpace(decoderRenderer.getPreferredColorSpace())
                .setColorRange(decoderRenderer.getPreferredColorRange())
                .setVideoFec(prefConfig.videoFecMode, prefConfig.videoFecPercentage)
                .setPersistGamepadsAfterDisconnect(!prefConfig.multiController)
                // With auto-reconnect on, a silent connection is held as long as the user asked
                // before it counts as lost (by default about as long as a stock host holds it, so
                // the reconnect starts once the host has let go); otherwise moonlight-common-c's
                // default of 10 s applies
                .setControlPeerTimeoutMs(prefConfig.autoReconnect ? prefConfig.networkTimeoutSeconds * 1000 : 0)
                .setClientRoaming(prefConfig.clientRoaming, prefConfig.clientRoamingMobileData)
                // Frame Warp shifts the video, so a stream that shows none never asks for it. The tracked
                // controller is the first attached gamepad (the Thor's own controls count), else the first
                // one to connect, which takes number 0.
                .setFrameWarp(prefConfig.frameWarp && !NvApp.isRemoteInputUuid(appUUID),
                        (gamepadMask & 0xFFFF) != 0 ? Integer.numberOfTrailingZeros(gamepadMask & 0xFFFF) : 0)
                // The scene can be held over the stream; the launch asks the host for it only when
                // the host announces it, and never in input-only mode
                .setLaunchCurtain(!NvApp.isRemoteInputUuid(appUUID))
                .build();
        streamConfig = config;

        // What the stream asks for, for the companion panel's "This session": what the host
        // grants is only known once it is live.
        if (connectionOverlay != null) {
            connectionOverlay.setStreamFacts(
                    getString(R.string.conn_value_resolution, displayWidth, displayHeight,
                            Math.round(prefConfig.fps)),
                    requestedVideoLabel(willStreamHdr, bitrate),
                    getString(vDisplay ? R.string.conn_value_virtual_display
                            : R.string.conn_value_host_display));
        }

        // Initialize the connection
        conn = new NvConnection(getApplicationContext(),
                new ComputerDetails.AddressTuple(host, port),
                httpsPort, uniqueId, config,
                PlatformBinding.getCryptoProvider(this), serverCert);
        conn.setHdrLuminanceSource(currentDisplay,
                prefConfig.hdrPeakOverrideEnabled ? prefConfig.hdrPeakOverrideNits : 0);
        controllerHandler = new ControllerHandler(this, conn, this, prefConfig);
        keyboardTranslator = new KeyboardTranslator(prefConfig);

        InputManager inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        inputManager.registerInputDeviceListener(keyboardTranslator, null);

        // Initialize trackpad contexts
        for (int i = 0; i < trackpadContextMap.length; i++) {
            trackpadContextMap[i] = new TrackpadContext(conn, i, prefConfig.trackpadSwapAxis, prefConfig.trackpadSensitivityX, prefConfig.trackpadSensitivityY);
        }

        if (NvApp.isRemoteInputUuid(appUUID)) {
            // Force trackpad mode since we won't see anything on the screen
            isInputOnly = true;
            allowChangeMouseMode = false;
            applyMouseMode(2);
        } else {
            if (prefConfig.enableFullExDisplay && onExternelDisplay) {
                requestFocusToExternalDisplayControl(this);
                listenForExternalDisplayRemoval();
            }

            // Initialize touch contexts based on preferences
            // The mouse mode preference is also read in PreferenceConfiguration to set the boolean flags
            initMouseMode();
        }

        if (prefConfig.onscreenController) {
            // create virtual onscreen controller
            if (prefConfig.hideOSCWhenHasGamepad) {
                if (!controllerHandler.hasController()) {
                    initVirtualController();
                }
            } else {
                initVirtualController();
            }
        }

        //特殊按键屏幕布局
        if(prefConfig.enableKeyboard){
            initKeyboardController();
        }

        if (!decoderRenderer.isAvcSupported()) {
            if (connectionOverlay != null) {
                connectionOverlay.dismiss();
                connectionOverlay = null;
            }

            // If we can't find an AVC decoder, we can't proceed
            Dialog.displayDialog(this, getResources().getString(R.string.conn_error_title),
                    "This device or ROM doesn't support hardware accelerated H.264 playback.", true);
            return;
        }

        // The connection will be started when the surface gets created
        //streamContainer.getHolder().addCallback(this);

        final Display streamDisplay = currentDisplay;
        streamRefreshDisplay = streamDisplay;
        // In the AI 3D render modes this is called on the GLSurfaceView's GL thread, which has no
        // Looper for the refresh meter's Choreographer. Hop to the main thread, which also keeps
        // attemptedConnection and refreshMeter in step with surfaceDestroyed().
        streamContainer.setOnSurfaceAvailable(() -> runOnUiThread(() -> {
            // The surface may have gone again before we got here (only 2D clears it). It calls
            // back when it's back.
            if (!attemptedConnection && streamContainer.getSurface() != null) {
                attemptedConnection = true;
                streamStartUptimeMs = SystemClock.uptimeMillis();
                controlsPanel.setStreamStart(streamStartUptimeMs);

                // Measure the display's actual refresh rate first, now that its mode is set, so the
                // host can be asked for a frame rate that lines up with our vsyncs
                if (measureRefreshRate) {
                    LimeLog.info("Surface is available, measuring the display refresh rate...");
                    refreshMeter = DisplayRefreshMeter.measure(this, streamDisplay, desiredRefreshRate, refreshHz -> {
                        refreshMeter = null;
                        confirmRefreshRateThenConnect(streamDisplay, refreshHz);
                    });
                }
                else {
                    confirmRefreshRateThenConnect(streamDisplay, 0);
                }
            }
        }));

        gameMenuCallbacks = new GameMenu(this);
        controlsInput = new ControlsInputRouter(new ControlsInputRouter.Target() {
            @Override
            public boolean isOpen() {
                return isHostInputBlocked();
            }

            @Override
            public boolean onNav(@NonNull ControlsSurface.Nav nav) {
                // Only this window's surfaces are driven from here: the external display's sheet
                // walks its own rows, and the keys are just kept from the host while it is up.
                if (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
                    navControls(nav);
                }
                return true;
            }
        });

        // The companion panel's own menu button raises the same in-game menu.
        CompanionDisplayManager.setMenuRequestListener(() -> showGameMenu(null));
        // The panel's menu is driven from here (its window takes no focus): make sure the pad
        // reaches us while it is up, and take the host's input back once it is gone, however it
        // went (the panel can close it on its own).
        CompanionDisplayManager.setMenuOpenedListener(this::reclaimGamepadFocus);
        CompanionDisplayManager.setMenuClosedListener(this::onControlsClosed);
        // The panel can come and go mid-stream (powered off, hidden, borrowed by an app); the
        // edge handle follows it, so the controls are offered in exactly one place, and controls
        // open at that moment move across on the page they were on.
        CompanionDisplayManager.panelShowing().observe(this, showing -> {
            updateControlsHandle();
            if (gameMenuCallbacks != null) {
                gameMenuCallbacks.onPanelShowingChanged(Boolean.TRUE.equals(showing));
            }
        });

        textFocusKeyboard = new TextFocusKeyboard(new TextFocusKeyboard.Keyboards() {
            @Override
            public boolean isCompanionShowing() {
                return CompanionDisplayManager.isShowing();
            }

            @Override
            public boolean isControlScreenShowing() {
                return isOnExternalDisplay() && ExternalDisplayControlActivity.instance != null;
            }

            @Override
            public boolean show(TextFocusKeyboard.Target target, byte focusType) {
                switch (target) {
                    case COMPANION:
                        return CompanionDisplayManager.showTextKeyboard();
                    case CONTROL_SCREEN:
                        return ExternalDisplayControlActivity.showTextKeyboard();
                    case MAIN:
                    default:
                        return showMainSoftKeyboard();
                }
            }

            @Override
            public void hide(TextFocusKeyboard.Target target) {
                switch (target) {
                    case COMPANION:
                        CompanionDisplayManager.hideTextKeyboard();
                        break;
                    case CONTROL_SCREEN:
                        ExternalDisplayControlActivity.hideTextKeyboard();
                        break;
                    case MAIN:
                    default:
                        hideMainSoftKeyboard();
                        break;
                }
            }
        });
        // Closing the panel's keyboard by hand hands it to the user, like any other manual use
        CompanionDisplayManager.setTextKeyboardDismissedListener(this::onManualKeyboardUse);

        controlsHandle.setOnOpenListener(() -> showGameMenu(null));
        updateControlsHandle();

        overlayToggleButton = findViewById(R.id.overlayToggleZoomButton);
        setupOverlayToggleButton();

        //fixed size + pacing without back-pressure on MTK
        try {
            View root = findViewById(android.R.id.content);
            // Niente getIdentifier: troviamo la prima SurfaceView nel layout
            SurfaceView streamSurfaceView = findFirstSurfaceViewFrom(root);

            if (streamSurfaceView != null) {
                // Avoid resizes/glitches that break the compositor
                int vw = (prefConfig != null && prefConfig.width > 0) ? prefConfig.width : displayWidth;
                int vh = (prefConfig != null && prefConfig.height > 0) ? prefConfig.height : displayHeight;
                // Upscaling needs a surface of the output size: the GPU scales the stream into it
                if (prefConfig.upscalingMode == UpscalingPolicy.Mode.OFF) {
                    try { streamSurfaceView.getHolder().setFixedSize(vw, vh); } catch (Throwable ignored) {}
                }
                try { streamSurfaceView.setZOrderOnTop(false); } catch (Throwable ignored) {}
                try { streamSurfaceView.setZOrderMediaOverlay(false); } catch (Throwable ignored) {}

                // NB: no setFrameRate() here. SurfaceView has no such public method (the
                // reflection lookup this used to do always threw), and the rate it passed was
                // clamped to the refresh rate read before the mode switch settled, i.e. 60 Hz.
                // The frame rate hint is issued once, from surfaceCreated().
            }
        } catch (Throwable ignored) {}
    }

    // A stream whose frame rate doesn't divide the display's refresh rate (60 fps at 144 Hz, or
    // 120 fps at 90 Hz) can't be paced evenly: frames stay on screen for different numbers of
    // vsyncs, or are dropped. Asks whether to go ahead anyway before connecting. Rates within 2%
    // of a whole number of vsyncs count as dividing it. Input-only sessions show nothing, so
    // they aren't asked.
    /**
     * Whether the connection breaks when the low-latency Wi-Fi mode turns on: on Wi-Fi 7 it can move the radio away from links in use
     * (AYN Odin 2 on a multi-link network lost over half of its packets and no stream started; without the mode it lost none).
     */
    @SuppressLint("MissingPermission")
    private static boolean breaksInLowLatencyMode(WifiManager wifiMgr) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false; // Wi-Fi 7 came with Android 13
        WifiInfo info = wifiMgr.getConnectionInfo();
        return info != null && info.getWifiStandard() >= ScanResult.WIFI_STANDARD_11BE;
    }

    private void confirmRefreshRateThenConnect(Display display, double measuredRefreshHz) {
        double refreshHz = measuredRefreshHz > 0 ? measuredRefreshHz : display.getRefreshRate();
        int streamFps = streamConfig.getRefreshRate();
        if (isFinishing() || NvApp.isRemoteInputUuid(appUUID) || streamFps <= 0 || refreshHz <= 0 ||
                DisplayRefreshMeter.clientRefreshRateX100(refreshHz, streamFps) > 0) {
            startConnection(measuredRefreshHz);
            return;
        }

        LimeLog.warning(String.format(Locale.ROOT, "%d FPS stream doesn't divide the %.2f Hz display", streamFps, refreshHz));
        refreshMismatchDialog = new MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Zefiro_MaterialAlertDialog)
                .setTitle(R.string.refresh_mismatch_title)
                .setMessage(getString(R.string.refresh_mismatch_msg, streamFps, (float) refreshHz))
                .setCancelable(false)
                .setPositiveButton(R.string.refresh_mismatch_continue, (dialog, which) -> {
                    refreshMismatchDialog = null;
                    startConnection(measuredRefreshHz);
                })
                .setNegativeButton(R.string.refresh_mismatch_stop, (dialog, which) -> {
                    refreshMismatchDialog = null;
                    finish();
                })
                .show();
    }

    private void startConnection(double measuredRefreshHz) {
        if (isFinishing() || conn == null) {
            return;
        }

        if (measuredRefreshHz > 0) {
            int requestedFps = streamConfig.getRefreshRate();
            int measuredX100 = DisplayRefreshMeter.clientRefreshRateX100(measuredRefreshHz, requestedFps);
            if (measuredX100 > 0) {
                streamConfig.setClientRefreshRateX100(measuredX100);
            }
        }
        LimeLog.info("Surface is available, starting connection with clientRefreshRateX100=" +
                streamConfig.getClientRefreshRateX100());

        // Der Decoder erhält die jeweils aktive Oberfläche vom Container
        decoderRenderer.setRenderTarget(streamContainer.getSurface(),
                streamContainer.getSurfaceView().getWidth(), streamContainer.getSurfaceView().getHeight());

        // Starten Sie die NvConnection. From here leaving must stop it (stopConnection), and a
        // cancelled launch must quit what it started.
        connecting = true;
        conn.start(new AndroidAudioRenderer(Game.this, prefConfig.playHostAudio),
                decoderRenderer, Game.this);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupOverlayToggleButton() {
        if (overlayToggleButton != null) {
            if (prefConfig.showOverlayZoomToggleButton) {
                overlayToggleButton.setVisibility(View.VISIBLE);

                // Set initial appearance based on current state
                updateZoomButtonAppearance();

                // Touch listener for drag and click
                overlayToggleButton.setOnTouchListener((view, event) -> {
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            zoomButtonStartX = event.getRawX();
                            zoomButtonStartY = event.getRawY();
                            zoomButtonDX = view.getX() - event.getRawX();
                            zoomButtonDY = view.getY() - event.getRawY();
                            isZoomButtonMoving = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float newX = event.getRawX() + zoomButtonDX;
                            float newY = event.getRawY() + zoomButtonDY;

                            // Check if it's a move or just a tap
                            if (Math.abs(event.getRawX() - zoomButtonStartX) > CLICK_ACTION_THRESHOLD ||
                                    Math.abs(event.getRawY() - zoomButtonStartY) > CLICK_ACTION_THRESHOLD) {
                                isZoomButtonMoving = true;
                            }

                            // Ensure the button stays within screen bounds
                            if (newX < 0) newX = 0;
                            if (newY < 0) newY = 0;

                            int maxOffsetX = getWindow().getDecorView().getWidth() - view.getWidth();
                            if (newX > maxOffsetX) {
                                newX = maxOffsetX;
                            }

                            int maxOffsetY = getWindow().getDecorView().getHeight() - view.getHeight();
                            if (newY > maxOffsetY) {
                                newY = maxOffsetY;
                            }

                            view.setX(newX);
                            view.setY(newY);
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!isZoomButtonMoving) {
                                // It's a click event, toggle zoom mode
                                toggleZoomMode();
                                updateZoomButtonAppearance();
                            }
                            isZoomButtonMoving = false;
                            return true;
                        default:
                            return false;
                    }
                });
            } else {
                overlayToggleButton.setVisibility(View.GONE);
            }
        }
    }

    private void updateZoomButtonAppearance() {
        if (overlayToggleButton != null) {
            // Change background based on pan/zoom mode state
            overlayToggleButton.setBackgroundResource(isPanZoomMode ?
                    R.drawable.floating_menu_button_active : R.drawable.floating_menu_button);
            // No need for alpha changes since the color indicates the state
            overlayToggleButton.setAlpha(1.0f);
        }
    }

    private void listenForExternalDisplayRemoval() {
        DisplayManager displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        displayManager.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
                if (getSecondaryDisplay(getBaseContext()) == null) {
                    handleDisplayRemoved();
                    finish();
                }
            }

            @Override
            public void onDisplayChanged(int displayId) {
            }
        }, null);
    }

    private void handleDisplayRemoved() {
        NotificationManagerCompat.from(getBaseContext()).cancel(SECONDARY_SCREEN_NOTIFICATION_ID);
        closeExternalDisplayControl();
    }

    private void initKeyboardController(){
        keyBoardController = new KeyBoardController(conn,(FrameLayout)rootView, this);
        keyBoardController.refreshLayout();
        keyBoardController.show();
    }

    public Boolean isKeyboardLayoutVisible() {
        return keyBoardLayoutController != null && keyBoardLayoutController.shown;
    }

    private void initVirtualController(){
        virtualController = new VirtualController(controllerHandler, (FrameLayout)rootView, this);
        virtualController.refreshLayout();
        virtualController.show();
    }

    private void initkeyBoardLayoutController(){
        keyBoardLayoutController = new KeyBoardLayoutController((FrameLayout)rootView, this, prefConfig);
        keyBoardLayoutController.refreshLayout();
        keyBoardLayoutController.show();
    }

    //显示隐藏虚拟特殊按键
    public void toggleKeyboardController(){
        if (keyBoardController==null) {
            initKeyboardController();
            return;
        }
        keyBoardController.toggleVisibility();
    }

    public void toggleFullKeyboard() {
        onManualKeyboardUse();
        if (isOnExternalDisplay()) {
            ExternalDisplayControlActivity.toggleFullKeyboard();
            return;
        }
        if (keyBoardLayoutController == null) {
            initkeyBoardLayoutController();
            return;
        }
        keyBoardLayoutController.toggleVisibility();
    }

    //显示隐藏虚拟手柄控制器
    public void toggleVirtualController(){
        if (virtualController==null) {
            initVirtualController();
            prefConfig.onscreenController=true;
            return;
        }
        prefConfig.onscreenController= virtualController.switchShowHide() != 0;
    }

    private void setPreferredOrientationForActivity() {
        Display display = getActiveDisplay(Game.this, prefConfig);

        // For semi-square displays, we use more complex logic to determine which orientation to use (if any)
        if (PreferenceConfiguration.isSquarishScreen(display)) {
            int desiredOrientation = Configuration.ORIENTATION_UNDEFINED;

            // OSC doesn't properly support portrait displays, so don't use it in portrait mode by default
            if (prefConfig.onscreenController) {
                desiredOrientation = Configuration.ORIENTATION_LANDSCAPE;
            }

            // For native resolution, we will lock the orientation to the one that matches the specified resolution
            if (PreferenceConfiguration.isNativeResolution(prefConfig.width, prefConfig.height)) {
                if (displayWidth > displayHeight) {
                    desiredOrientation = Configuration.ORIENTATION_LANDSCAPE;
                }
                else {
                    desiredOrientation = Configuration.ORIENTATION_PORTRAIT;
                }
            }

            if (desiredOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                setRequestedOrientation(landscapeOrientation());
            }
            else if (desiredOrientation == Configuration.ORIENTATION_PORTRAIT) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT);
            }
            else {
                // If we don't have a reason to lock to portrait or landscape, allow any orientation
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
            }
        }
        else {
            // Lock to current orientation
            if (currentOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                setRequestedOrientation(landscapeOrientation());
            } else {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT);
            }
        }
    }

    /**
     * The landscape the window asks for: the one the system rotation lock allows, or with
     * "Landscape on either side" both, following the sensor even while rotation is locked.
     */
    private int landscapeOrientation() {
        return prefConfig != null && prefConfig.landscapeEitherSide
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        // Set requested orientation for possible new screen size
        setPreferredOrientationForActivity();

        // A new window shape (a rotation, a resize, the Thor's screen swapped for a phone's)
        // reaches here instead of relaunching us, which would end the stream: fit the stream
        // view to the new window, centred, and hide the bars the change may have brought back.
        if (streamContainer != null) {
            streamContainer.requestLayout();
        }
        if (connectionOverlay != null) {
            connectionOverlay.applyWindow(newConfig);
        }
        hideSystemUi(50);

        if (virtualController != null) {
            // Refresh layout of OSC for possible new screen size
            virtualController.refreshLayout();
        }

        if(keyBoardController != null){
            keyBoardController.refreshLayout();
        }

        if(keyBoardLayoutController != null){
            keyBoardLayoutController.refreshLayout();
        }

        // Hide on-screen overlays in PiP mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (isInPictureInPictureMode()) {
                overlayToggleZoomButtonShown = overlayToggleButton != null && overlayToggleButton.isShown();

                if (overlayToggleZoomButtonShown) {
                    overlayToggleButton.setVisibility(View.GONE);
                }

                if (virtualController != null) {
                    virtualController.hide();
                }

                if (keyBoardController != null && keyBoardController.shown) {
                    keyBoardController.hide(true);
                }

                if (keyBoardLayoutController!=null && keyBoardLayoutController.shown) {
                    keyBoardLayoutController.hide(true);
                }

                // The window is the game alone: no controls, and no handle to open them with.
                hideGameMenu();
                updateControlsHandle();

                streamHud.setSuppressed(true);

                // Disable sensors while in PiP mode
                if (controllerHandler != null) {
                    controllerHandler.disableSensors();
                }

                // Update GameManager state to indicate we're in PiP (still gaming, but interruptible)
                UiHelper.notifyStreamEnteringPiP(this);
            }
            else {
                if (overlayToggleZoomButtonShown) {
                    overlayToggleButton.setVisibility(View.VISIBLE);
                }

                // Restore overlays to previous state when leaving PiP

                if (virtualController != null) {
                    virtualController.show();
                }

                if (keyBoardController != null && keyBoardController.shown) {
                    keyBoardController.show();
                }

                if(keyBoardLayoutController!=null && keyBoardLayoutController.shown){
                    keyBoardLayoutController.show();
                }

                streamHud.setSuppressed(false);
                updateControlsHandle();

                // Enable sensors again after exiting PiP
                if (controllerHandler != null) {
                    controllerHandler.enableSensors();
                }

                // Update GameManager state to indicate we're out of PiP (gaming, non-interruptible)
                UiHelper.notifyStreamExitingPiP(this);
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    private PictureInPictureParams getPictureInPictureParams(boolean autoEnter) {
        View view;
        Rect hint;
        if ((prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.FIT
                || prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.SAFE_FIT) && streamContainer.getScaleX() == 1) {
            view = streamContainer;
        } else {
            view = (View)rootView;
        }

        int[] viewLocation = new int[2];

        view.getLocationOnScreen(viewLocation);

        int left = viewLocation[0];
        int top = viewLocation[1];
        int width = view.getWidth();
        int height = view.getHeight();
        Rational aspectRatio = new Rational(width, height);
        hint = new Rect(left, top, left + width, top + height);

        PictureInPictureParams.Builder builder =
                new PictureInPictureParams.Builder()
                        .setAspectRatio(aspectRatio)
                        .setSourceRectHint(hint);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter);
            builder.setSeamlessResizeEnabled(true);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (appName != null) {
                builder.setTitle(appName);
                if (pcName != null) {
                    builder.setSubtitle(pcName);
                }
            }
            else if (pcName != null) {
                builder.setTitle(pcName);
            }
        }

        return builder.build();
    }

    public void updatePipAutoEnter() {
        if (!prefConfig.enablePip || isOnExternalDisplay() || isFinishing() || isDestroyed()) {
            return;
        }

        boolean autoEnter = connected && suppressPipRefCount == 0;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                setPictureInPictureParams(getPictureInPictureParams(autoEnter));
            } catch (IllegalArgumentException ignored) {}
        }
        else {
            autoEnterPip = autoEnter;
        }
    }

    public void setMetaKeyCaptureState(boolean enabled) {
        // Android 16.1 adds a public, window-scoped capture API. Reflect on it so we
        // keep compiling against the base API 36 SDK; older devices use the Samsung
        // fallback below.
        if (Build.VERSION.SDK_INT >= 36) {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            try {
                Method capture = WindowManager.LayoutParams.class.getMethod(
                        "setKeyboardCaptureEnabled", boolean.class);
                capture.invoke(attributes, enabled);
                getWindow().setAttributes(attributes);
                return;
            } catch (NoSuchMethodException e) {
                // This minor Android release doesn't support native capture.
            } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
                LimeLog.warning("Native keyboard capture unavailable: " + e);
            }
        }

        // This uses custom APIs present on some Samsung devices to allow capture of
        // meta key events while streaming.
        try {
            Class<?> semWindowManager = Class.forName("com.samsung.android.view.SemWindowManager");
            Method getInstanceMethod = semWindowManager.getMethod("getInstance");
            Object manager = getInstanceMethod.invoke(null);

            if (manager != null) {
                Class<?>[] parameterTypes = new Class<?>[2];
                parameterTypes[0] = ComponentName.class;
                parameterTypes[1] = boolean.class;
                Method requestMetaKeyEventMethod = semWindowManager.getDeclaredMethod("requestMetaKeyEvent", parameterTypes);
                requestMetaKeyEventMethod.invoke(manager, this.getComponentName(), enabled);
            }
            else {
                LimeLog.warning("SemWindowManager.getInstance() returned null");
            }
        } catch (ClassNotFoundException | NoSuchMethodException | InvocationTargetException |
                 IllegalAccessException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void onUserLeaveHint() {
        super.onUserLeaveHint();

        // PiP is only supported on Oreo and later, and we don't need to manually enter PiP on
        // Android S and later. On Android R, we will use onPictureInPictureRequested() instead.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (autoEnterPip && !isOnExternalDisplay()) {
                try {
                    // This has thrown all sorts of weird exceptions on Samsung devices
                    // running Oreo. Just eat them and close gracefully on leave, rather
                    // than crashing.
                    enterPictureInPictureMode(getPictureInPictureParams(false));
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    @Override
    @TargetApi(Build.VERSION_CODES.R)
    public boolean onPictureInPictureRequested() {
        // Enter PiP when requested unless we're on Android 12 which supports auto-enter.
        if (autoEnterPip && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            enterPictureInPictureMode(getPictureInPictureParams(false));
        }
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // Rumble and the motion sensors follow the window's focus alone, not the controls
        if (controllerHandler != null) {
            controllerHandler.setInputEnabled(hasFocus);
        }
        if (hasFocus) {
            resumeHostInput();
        } else {
            suspendHostInput();
        }
    }

    /**
     * Our input stops reaching the host for a while: the window lost focus, or the controls are
     * open over the stream (which keeps the focus, so it must be done by hand). Main thread only.
     */
    private void suspendHostInput() {
        // We can't guarantee the state of modifiers keys which may have
        // lifted while focus was not on us. Clear the modifier state.
        this.modifierFlags = 0;

        // With Android native pointer capture, capture is lost when focus is lost,
        // so it must be requested again when focus is regained.
        inputCaptureProvider.onWindowFocusChanged(false);
    }

    /**
     * Our input reaches the host again. Not while the side panel is open: the window has the
     * focus throughout, and a pointer captured under the panel could not reach its rows.
     * Main thread only.
     */
    private void resumeHostInput() {
        if (controlsPanel != null && controlsPanel.isOpen()) {
            return;
        }
        this.modifierFlags = 0;
        inputCaptureProvider.onWindowFocusChanged(true);
    }

    /**
     * Let go, at the host, of whatever is held right now: the keyboard keys sent down, the mouse
     * buttons, the touches, and every pad's buttons and sticks. Their releases will go to the
     * controls instead, so without this a key held as the controls opened would stay down in the
     * game. Main thread only.
     */
    private void releaseHostInput() {
        synchronized (sideInputLock) {
            if (conn != null) {
                for (short key : heldHostKeys) {
                    conn.sendKeyboardInput(key, KeyboardPacket.KEY_UP, (byte) 0, (byte) 0);
                }
            }
            heldHostKeys.clear();
        }
        releaseHostPointer();
        if (controllerHandler != null) {
            controllerHandler.sendNeutralState();
        }
    }

    /**
     * The pointer's part of releaseHostInput. The gesture under way is cut off where it stands:
     * the touch contexts drop it, along with a flick still moving or scrolling the mouse and a
     * tap's release still to come (sent now); the host lets go of its touches; and the buttons a
     * mouse or stylus holds are released. Its remaining events, still bound for the stream view
     * under the controls, are dropped by handleMotionEvent while they are open and, for a touch,
     * until the next one starts after the close. Main thread only.
     */
    private void releaseHostPointer() {
        for (TouchContext context : touchContextMap) {
            if (context != null) {
                context.cancelTouch();
                context.setPointerCount(0);
            }
        }
        for (TouchContext context : trackpadContextMap) {
            if (context != null) {
                context.cancelTouch();
                context.setPointerCount(0);
            }
        }
        staleGestures.cutOff();
        pointerSwiping = false;

        if (conn != null) {
            if (hostTouchesSent) {
                conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, 0,
                        0, 0, 0, 0, 0,
                        MoonBridge.LI_ROT_UNKNOWN);
                conn.sendPenEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, MoonBridge.LI_TOOL_TYPE_UNKNOWN, (byte) 0,
                        0, 0, 0, 0, 0,
                        MoonBridge.LI_ROT_UNKNOWN, MoonBridge.LI_TILT_UNKNOWN);
            }
            int held = HeldMouseButtons.fromButtonState(lastButtonState, prefConfig.mouseNavButtons)
                    | heldPointerButtons;
            if (isDragging) {
                held |= HeldMouseButtons.of(MouseButtonPacket.BUTTON_LEFT);
            }
            synchronized (sideInputLock) {
                HeldMouseButtons.release(conn, held | heldSideMouseButtons);
                heldSideMouseButtons = 0;
            }
        }
        hostTouchesSent = false;
        // A button still held after the close is pressed again by its next event
        lastButtonState = 0;
        heldPointerButtons = 0;
        isDragging = false;
        pendingDrag = false;
        synthClickPending = false;
    }

    /**
     * Whether input must be kept from the host: some controls surface is open. That is this
     * window's (GameMenu's) or the external display's, whose menu is a GameMenu of its own seen
     * here only through onControlsOpened. It stays so until the close's next pass, where the
     * pads are handed back. Main thread; other threads read controlsOpenForPads.
     */
    private boolean isHostInputBlocked() {
        return controlsOpenForPads || (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen());
    }

    /**
     * GameMenu put a controls surface up. The pad and keys now go to it (controlsInput); the
     * host is let go of, and the mouse freed so it can point at the side panel. Main thread only.
     */
    public void onControlsOpened() {
        // Before the release below, so no USB-driver pad sends a press after the neutral state.
        controlsOpenForPads = true;
        releaseHostInput();
        suspendHostInput();
        clearCommitTextQueue();
        // In touch mode the panel does not take the focus from the stream, so a soft keyboard
        // stays up over it, covering its bottom rows (Disconnect, Quit) while what it types is
        // dropped. Put it away. One the host's text field raised comes back on the close, as
        // does one a field focused meanwhile asks for; one opened by hand stays down.
        boolean raisedOnMain = textFocusKeyboard != null
                && textFocusKeyboard.getRaisedOn() == TextFocusKeyboard.Target.MAIN;
        if (textFocusKeyboard != null) {
            textFocusKeyboard.suspend();
        }
        if (!raisedOnMain) {
            hideMainSoftKeyboard();
        }
        // The side panel lives in our own window, so focus stays here and pointer capture with
        // it; let the mouse out by hand.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && streamContainer.hasPointerCapture()) {
            streamContainer.releasePointerCapture();
        }
        if (decoderRenderer != null) {
            decoderRenderer.setPerfStatsRequested(perfStatsWanted());
        }
    }

    /**
     * Every controls surface is down. Called once per close, and again by the companion panel's
     * own listener; idempotent. Main thread only.
     */
    public void onControlsClosed() {
        if (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
            return;
        }
        // Back to the stream at once, before the chosen action runs: the soft keyboard and the
        // key injection both want the stream view focused.
        streamContainer.requestFocus();
        if (decoderRenderer != null) {
            decoderRenderer.setPerfStatsRequested(perfStatsWanted());
        }
        // The capture comes back on the next pass, and only if nothing reopened the controls in
        // the meantime (a menu reopened in place closes and opens within one call).
        streamContainer.post(() -> {
            if (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
                return;
            }
            // The pads too, and the state they kept while shut out goes to the host.
            controlsOpenForPads = false;
            if (controllerHandler != null) {
                controllerHandler.resendPads();
            }
            if (!isFinishing() && hasWindowFocus()) {
                resumeHostInput();
            }
            // A keyboard put away at the open, or asked for since, for a host field that is
            // still focused (it will not say so again)
            if (textFocusKeyboard != null && !isFinishing()) {
                textFocusKeyboard.resume();
            }
        });
    }

    @Override
    public boolean isControlsOpen() {
        // The launch curtain keeps the pads from the host the same way the controls do: what they
        // hold is kept, unsent, and onControlsNav only acts on a menu that is open
        return controlsOpenForPads || launchCurtainDown;
    }

    @Override
    public void onControlsNav(@NonNull ControlsSurface.Nav nav) {
        padNavHandler.post(() -> {
            // Only this window's surfaces: the external display's sheet has the focus of its own
            // activity, and such a pad is just kept from the host while it is up.
            if (controlsInput != null && gameMenuCallbacks != null
                    && gameMenuCallbacks.isMenuOpen()) {
                navControls(nav);
            }
        });
    }

    /** The negotiated codec as people name it: "HEVC", "AV1", "UNKNOWN" for none we know. */
    private static String codecName(int videoFormat) {
        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
            return "H.264";
        } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
            return "HEVC";
        } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
            return "AV1";
        } else if (PyroWaveSupport.isPyroWave(videoFormat)) {
            return "PyroWave";
        }
        return "UNKNOWN";
    }

    /** The companion stats header's codec, "HEVC · HDR"; null when the format is not known. */
    private String companionCodecLabel(int videoFormat) {
        String name = codecName(videoFormat);
        if ("UNKNOWN".equals(name)) {
            return null;
        }
        // Said either way, as the mock's "HEVC · HDR": a bare codec left HDR's state unsaid.
        boolean tenBit = (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0;
        return getString(!tenBit ? R.string.companion_codec_sdr :
                streamSdr10 && decoderRenderer != null && decoderRenderer.isSdr10Stream()
                        ? R.string.companion_codec_sdr10 : R.string.companion_codec_hdr, name);
    }

    /**
     * "HEVC · HDR · 40 Mbps": the video the stream asks for, before the host has answered. The
     * codec is the one the settings force, or Auto when the host picks; PyroWave, when offered,
     * names itself.
     */
    private String requestedVideoLabel(boolean hdr, int bitrateKbps) {
        String codec;
        if (PyroWaveSupport.isPyroWave(streamConfig.getSupportedVideoFormats())) {
            codec = "PyroWave";
        } else {
            switch (prefConfig.videoFormat) {
                case FORCE_AV1:
                    codec = "AV1";
                    break;
                case FORCE_HEVC:
                    codec = "HEVC";
                    break;
                case FORCE_H264:
                    codec = "H.264";
                    break;
                case AUTO:
                default:
                    codec = getString(R.string.conn_value_codec_auto);
                    break;
            }
        }
        return getString(R.string.conn_value_video, codec,
                getString(hdr ? R.string.conn_value_hdr : R.string.conn_value_sdr),
                Math.round(bitrateKbps / 1000f));
    }

    /**
     * Give the launch up, from the connection scene's Cancel, the panel's, or a key that cancels
     * (Game#handleKeyDown). The same way out as Disconnect: leaving stops the connection in
     * onStop, and the library comes back. The start still on its way gives up at its next step;
     * and a game this launch started is quit on the host, so a cancelled launch does not leave a
     * heavy game open on the PC. A game that was already running there (a resume) is left alone.
     */
    // The panel's Cancel for this screen's launch, kept to take back only this one (see onDestroy).
    private final Runnable launchCancel = this::cancelLaunch;

    private void cancelLaunch() {
        if (connectionOverlay == null || !connectionOverlay.isShowing() || isFinishing()) {
            return;
        }
        LimeLog.info("Launch cancelled from the connection scene");
        // The start this cuts short may still report itself failed before onStop: the user left,
        // there is nothing to tell them.
        displayedFailureDialog = true;
        if (conn != null) {
            // Under the launch curtain the connection is already up: there is no start to cut
            // short, and onStop stops it. The game this launch started is quit just the same.
            if (!launchCurtainHeld) {
                conn.giveUpStart();
            }
            quitLaunchOnStop = true;
        }
        finish();
    }

    /**
     * The quit of a cancelled launch: on the stopping thread, after the connection is down.
     * Nothing when the start only resumed a game or never asked for one; a host that will not
     * quit is only logged, the user having already left. A success says so as Quit game does.
     */
    private static void quitCancelledLaunch(@NonNull NvConnection connection,
                                            @NonNull Context appContext, @Nullable String name) {
        try {
            if (connection.quitLaunchedApp()) {
                LimeLog.info("Cancelled launch: quit the game it started");
                new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(appContext,
                        appContext.getString(R.string.applist_quit_success)
                                + (name != null ? " " + name : ""),
                        Toast.LENGTH_SHORT).show());
            }
        } catch (Exception e) {
            LimeLog.warning("Cancelled launch: the host did not quit the game: " + e);
        }
    }

    /** The phone's controls, for GameMenu to draw on. */
    public StreamControlsPanel getControlsPanel() {
        return controlsPanel;
    }

    /**
     * The edge handle is there where the side panel is the controls: not on an external display
     * (its phone has its own button), not in picture-in-picture, and not while the companion
     * panel shows, whose sheet is the controls then — the top screen is the game and the HUD.
     * Asked again whenever the companion panel comes or goes. Main thread only.
     */
    private void updateControlsHandle() {
        if (controlsHandle == null) {
            return;
        }
        boolean pip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
        boolean onCompanion = CompanionDisplayManager.isShowing();
        controlsHandle.setVisibility(!onExternelDisplay && !pip && !onCompanion
                ? View.VISIBLE : View.GONE);
    }

    private boolean isRefreshRateEqualMatch(float refreshRate) {
        return refreshRate >= prefConfig.fps &&
                refreshRate <= prefConfig.fps + 3;
    }

    private boolean isRefreshRateGoodMatch(float refreshRate) {
        return refreshRate >= prefConfig.fps &&
                Math.round(refreshRate) % prefConfig.fps <= 3;
    }

    /**
     * Moves an overlay of the stream in by the display cutout's safe insets on the sides it sits
     * against, over the margins its layout gives it, as StreamControlsPanel pads its rows: the
     * window runs under the cutout, and the HUD, the zoom toggle or the handle would otherwise
     * sit under the notch. The margins are read once, so a new cutout replaces the old one.
     */
    private static void keepClearOfCutout(@Nullable View view, boolean left, boolean top, boolean right) {
        if (view == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P
                || !(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
            return;
        }
        ViewGroup.MarginLayoutParams laid = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        final int baseLeft = laid.leftMargin;
        final int baseTop = laid.topMargin;
        final int baseRight = laid.rightMargin;
        view.setOnApplyWindowInsetsListener((v, insets) -> {
            DisplayCutout cutout = insets.getDisplayCutout();
            int newLeft = baseLeft + (left && cutout != null ? cutout.getSafeInsetLeft() : 0);
            int newTop = baseTop + (top && cutout != null ? cutout.getSafeInsetTop() : 0);
            int newRight = baseRight + (right && cutout != null ? cutout.getSafeInsetRight() : 0);
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            if (lp.leftMargin != newLeft || lp.topMargin != newTop || lp.rightMargin != newRight) {
                // Start and end too: a margin given as start or end wins over left and right.
                boolean rtl = v.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                lp.setMargins(newLeft, newTop, newRight, lp.bottomMargin);
                lp.setMarginStart(rtl ? newRight : newLeft);
                lp.setMarginEnd(rtl ? newLeft : newRight);
                v.setLayoutParams(lp);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    /**
     * Safe fit: margins that keep the stream view clear of the display cutout, of rounded screen
     * corners (reported from Android 12) and of the swipe-home strip, so the picture's corners
     * stay on the lit panel. A corner of radius r takes r * (1 - 1/sqrt(2)) off each of its two
     * edges for a rectangle's corner to sit on the arc.
     */
    private static void keepStreamClearOfCorners(View view) {
        if (view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            view.setOnApplyWindowInsetsListener((v, insets) -> {
                int left = 0, top = 0, right = 0, bottom = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    DisplayCutout cutout = insets.getDisplayCutout();
                    if (cutout != null) {
                        left = cutout.getSafeInsetLeft();
                        top = cutout.getSafeInsetTop();
                        right = cutout.getSafeInsetRight();
                        bottom = cutout.getSafeInsetBottom();
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    android.graphics.Insets gestures = insets.getMandatorySystemGestureInsets();
                    left = Math.max(left, gestures.left);
                    top = Math.max(top, gestures.top);
                    right = Math.max(right, gestures.right);
                    bottom = Math.max(bottom, gestures.bottom);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    int tl = cornerInset(insets, RoundedCorner.POSITION_TOP_LEFT);
                    int tr = cornerInset(insets, RoundedCorner.POSITION_TOP_RIGHT);
                    int br = cornerInset(insets, RoundedCorner.POSITION_BOTTOM_RIGHT);
                    int bl = cornerInset(insets, RoundedCorner.POSITION_BOTTOM_LEFT);
                    left = Math.max(left, Math.max(tl, bl));
                    top = Math.max(top, Math.max(tl, tr));
                    right = Math.max(right, Math.max(tr, br));
                    bottom = Math.max(bottom, Math.max(bl, br));
                }
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
                if (lp.leftMargin != left || lp.topMargin != top
                        || lp.rightMargin != right || lp.bottomMargin != bottom) {
                    lp.setMargins(left, top, right, bottom);
                    v.setLayoutParams(lp);
                }
                return v.onApplyWindowInsets(insets);
            });
            view.requestApplyInsets();
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static int cornerInset(WindowInsets insets, int position) {
        RoundedCorner corner = insets.getRoundedCorner(position);
        return corner == null ? 0 : (int) Math.ceil(corner.getRadius() * (1 - Math.sqrt(0.5)));
    }

    /**
     * Whether the resolution is a native one the display has no mode for: the size clear of the
     * cutout the settings offer (or a custom one), which the window must not stretch under the
     * cutout. The display's own sizes and the standard ones are not.
     */
    private boolean isCutoutFreeResolution(int width, int height) {
        if (!PreferenceConfiguration.isNativeResolution(width, height)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Display display = getActiveDisplay(Game.this, prefConfig);
            for (Display.Mode candidate : display.getSupportedModes()) {
                if ((width == candidate.getPhysicalWidth() && height == candidate.getPhysicalHeight()) ||
                        (height == candidate.getPhysicalWidth() && width == candidate.getPhysicalHeight())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean mayReduceRefreshRate() {
        return prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS ||
                prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS ||
                (prefConfig.framePacing == PreferenceConfiguration.FRAME_PACING_BALANCED && prefConfig.reduceRefreshRate);
    }

    public boolean isOnExternalDisplay() {
        return onExternelDisplay;
    }

    private float prepareDisplayForRendering(Display currentDisplay) {
        WindowManager.LayoutParams windowLayoutParams = getWindow().getAttributes();
        float displayRefreshRate;

        // On M, we can explicitly set the optimal display mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Display.Mode bestMode = currentDisplay.getMode();
            boolean isNativeResolutionStream = PreferenceConfiguration.isNativeResolution(prefConfig.width, prefConfig.height);
            boolean refreshRateIsGood = isRefreshRateGoodMatch(bestMode.getRefreshRate());
            boolean refreshRateIsEqual = isRefreshRateEqualMatch(bestMode.getRefreshRate());

            LimeLog.info("Current display mode: "+bestMode.getPhysicalWidth()+"x"+
                    bestMode.getPhysicalHeight()+"x"+bestMode.getRefreshRate());

            for (Display.Mode candidate : currentDisplay.getSupportedModes()) {
                boolean refreshRateReduced = candidate.getRefreshRate() < bestMode.getRefreshRate();
                boolean resolutionReduced = candidate.getPhysicalWidth() < bestMode.getPhysicalWidth() ||
                        candidate.getPhysicalHeight() < bestMode.getPhysicalHeight();
                boolean resolutionFitsStream = candidate.getPhysicalWidth() >= prefConfig.width &&
                        candidate.getPhysicalHeight() >= prefConfig.height;

                LimeLog.info("Examining display mode: "+candidate.getPhysicalWidth()+"x"+
                        candidate.getPhysicalHeight()+"x"+candidate.getRefreshRate());

                if (candidate.getPhysicalWidth() > 4096 && prefConfig.width <= 4096) {
                    // Avoid resolutions options above 4K to be safe
                    continue;
                }

                // On non-4K streams, we force the resolution to never change unless it's above
                // 60 FPS, which may require a resolution reduction due to HDMI bandwidth limitations,
                // or it's a native resolution stream.
                if (prefConfig.width < 3840 && prefConfig.fps <= 60 && !isNativeResolutionStream) {
                    if (currentDisplay.getMode().getPhysicalWidth() != candidate.getPhysicalWidth() ||
                            currentDisplay.getMode().getPhysicalHeight() != candidate.getPhysicalHeight()) {
                        continue;
                    }
                }

                // Make sure the resolution doesn't regress unless if it's over 60 FPS
                // where we may need to reduce resolution to achieve the desired refresh rate.
                if (resolutionReduced && !(prefConfig.fps > 60 && resolutionFitsStream)) {
                    continue;
                }

                if (mayReduceRefreshRate() && refreshRateIsEqual && !isRefreshRateEqualMatch(candidate.getRefreshRate())) {
                    // If we had an equal refresh rate and this one is not, skip it. In min latency
                    // mode, we want to always prefer the highest frame rate even though it may cause
                    // microstuttering.
                    continue;
                }
                else if (refreshRateIsGood) {
                    // We've already got a good match, so if this one isn't also good, it's not
                    // worth considering at all.
                    if (!isRefreshRateGoodMatch(candidate.getRefreshRate())) {
                        continue;
                    }

                    if (mayReduceRefreshRate()) {
                        // User asked for the lowest possible refresh rate, so don't raise it if we
                        // have a good match already
                        if (candidate.getRefreshRate() > bestMode.getRefreshRate()) {
                            continue;
                        }
                    }
                    else {
                        // User asked for the highest possible refresh rate, so don't reduce it if we
                        // have a good match already
                        if (refreshRateReduced) {
                            continue;
                        }
                    }
                }
                else if (!isRefreshRateGoodMatch(candidate.getRefreshRate())) {
                    // We didn't have a good match and this match isn't good either, so just don't
                    // reduce the refresh rate.
                    if (refreshRateReduced) {
                        continue;
                    }
                } else {
                    // We didn't have a good match and this match is good. Prefer this refresh rate
                    // even if it reduces the refresh rate. Lowering the refresh rate can be beneficial
                    // when streaming a 60 FPS stream on a 90 Hz device. We want to select 60 Hz to
                    // match the frame rate even if the active display mode is 90 Hz.
                }

                bestMode = candidate;
                refreshRateIsGood = isRefreshRateGoodMatch(candidate.getRefreshRate());
                refreshRateIsEqual = isRefreshRateEqualMatch(candidate.getRefreshRate());
            }

            LimeLog.info("Best display mode: "+bestMode.getPhysicalWidth()+"x"+
                    bestMode.getPhysicalHeight()+"x"+bestMode.getRefreshRate());

            // Only apply new window layout parameters if we've actually changed the display mode
            if (currentDisplay.getMode().getModeId() != bestMode.getModeId()) {
                // If we only changed refresh rate and we're on an OS that supports Surface.setFrameRate()
                // use that instead of using preferredDisplayModeId to avoid the possibility of triggering
                // bugs that can cause the system to switch from 4K60 to 4K24 on Chromecast 4K.
                if (prefConfig.enforceDisplayMode ||
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        currentDisplay.getMode().getPhysicalWidth() != bestMode.getPhysicalWidth() ||
                        currentDisplay.getMode().getPhysicalHeight() != bestMode.getPhysicalHeight()) {
                    // Apply the display mode change
                    windowLayoutParams.preferredDisplayModeId = bestMode.getModeId();
                    getWindow().setAttributes(windowLayoutParams);
                }
                else {
                    LimeLog.info("Using setFrameRate() instead of preferredDisplayModeId due to matching resolution");
                }
            }
            else {
                LimeLog.info("Current display mode is already the best display mode");
            }

            displayRefreshRate = bestMode.getRefreshRate();
        }
        // On L, we can at least tell the OS that we want a refresh rate
        else {
            float bestRefreshRate = currentDisplay.getRefreshRate();
            for (float candidate : currentDisplay.getSupportedRefreshRates()) {
                LimeLog.info("Examining refresh rate: "+candidate);

                if (candidate > bestRefreshRate) {
                    // Ensure the frame rate stays around 60 Hz for <= 60 FPS streams
                    if (prefConfig.fps <= 60) {
                        if (candidate >= 63) {
                            continue;
                        }
                    }

                    bestRefreshRate = candidate;
                }
            }

            LimeLog.info("Selected refresh rate: "+bestRefreshRate);
            windowLayoutParams.preferredRefreshRate = bestRefreshRate;
            displayRefreshRate = bestRefreshRate;

            // Apply the refresh rate change
            getWindow().setAttributes(windowLayoutParams);
        }

        // Until Marshmallow, we can't ask for a 4K display mode, so we'll
        // need to hint the OS to provide one.
        boolean aspectRatioMatch = false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // We'll calculate whether we need to scale by aspect ratio. If not, we'll use
            // setFixedSize so we can handle 4K properly. The only known devices that have
            // >= 4K screens have exactly 4K screens, so we'll be able to hit this good path
            // on these devices. On Marshmallow, we can start changing to 4K manually but no
            // 4K devices run 6.0 at the moment.
            Point screenSize = new Point(0, 0);
            currentDisplay.getSize(screenSize);

            double screenAspectRatio = ((double)screenSize.y) / screenSize.x;
            double streamAspectRatio = ((double)displayHeight) / displayWidth;
            if (Math.abs(screenAspectRatio - streamAspectRatio) < 0.001|| isOnExternalDisplay()) {
                LimeLog.info("Stream has compatible aspect ratio with output display");
                aspectRatioMatch = true;
            }
        }

        // Don't do setFixedSize since it might not update the view dimensions correctly when entering PiP mode
        if (!(prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.STRETCH || aspectRatioMatch)) {
            // Set the surface to scale based on the aspect ratio of the stream
            streamContainer.setDesiredAspectRatio((double)displayWidth / (double)displayHeight);
            streamContainer.setFillDisplay(prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.FILL);
            LimeLog.info("surfaceChanged-->"+(double)displayWidth / (double)displayHeight);
            LimeLog.info("scaleMode-->"+prefConfig.videoScaleMode);
        }

        // Set the desired refresh rate that will get passed into setFrameRate() later
        desiredRefreshRate = displayRefreshRate;

        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEVISION) ||
                getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                || isOnExternalDisplay()) {// TVs may take a few moments to switch refresh rates, and we can probably assume
            // it will be eventually activated.
            // external displays cant be compared with displaymanager currents display refreshrate
            // TODO: Improve this
            return displayRefreshRate;
        }
        else {
            // Use the lower of the current refresh rate and the selected refresh rate.
            // The preferred refresh rate may not actually be applied (ex: Battery Saver mode).
            return Math.min(currentDisplay.getRefreshRate(), displayRefreshRate);
        }
    }

    @SuppressLint("InlinedApi")
    private final Runnable hideSystemUi = new Runnable() {
        @Override
        public void run() {
            // TODO: Do we want to use WindowInsetsController here on R+ instead of
            // SYSTEM_UI_FLAG_IMMERSIVE_STICKY? They seem to do the same thing as of S...

            // In multi-window mode on N+, we need to drop our layout flags or we'll
            // be drawing underneath the system UI.
            if (!prefConfig.fullScreen || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode())) {
                Game.this.getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            }
            else {
                // Use immersive mode
                Game.this.getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                                View.SYSTEM_UI_FLAG_FULLSCREEN |
                                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        }
    };

    private void hideSystemUi(int delay) {
        Handler h = getWindow().getDecorView().getHandler();
        if (h != null) {
            h.removeCallbacks(hideSystemUi);
            h.postDelayed(hideSystemUi, delay);
        }
    }

    @Override
    @TargetApi(Build.VERSION_CODES.N)
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);

        // In multi-window, we don't want to use the full-screen layout
        // flag. It will cause us to collide with the system UI.
        // This function will also be called for PiP so we can cover
        // that case here too.
        if (isInMultiWindowMode) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (decoderRenderer != null) {
                decoderRenderer.notifyVideoBackground();
            }
        }
        else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (decoderRenderer != null) {
                decoderRenderer.notifyVideoForeground();
            }
        }

        // Correct the system UI visibility flags
        hideSystemUi(50);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        followFocusForAudio(true);

        // A staged exit still waiting on the display ends here with the activity.
        exitHandler.removeCallbacksAndMessages(null);
        exitFinished = true;
        endExitDisplayWatch();
        instance = null;
        timerHandler.removeCallbacksAndMessages(null);
        padNavHandler.removeCallbacksAndMessages(null);

        if (refreshMeter != null) {
            refreshMeter.cancel();
            refreshMeter = null;
        }
        if (refreshMismatchDialog != null) {
            refreshMismatchDialog.dismiss();
            refreshMismatchDialog = null;
        }

        forgetResolutionChange();

        // Nothing is left to reconnect: give back a decoder kept for it
        stopNetworkWatch();
        if (decoderParking != null) {
            decoderParking.close("the stream screen closed");
        }

        // The stream is over: send the companion back to its idle surface, and stop routing our
        // menu button to a screen that is going away.
        CompanionDisplayManager.setMenuRequestListener(null);
        CompanionDisplayManager.setMenuOpenedListener(null);
        CompanionDisplayManager.setMenuClosedListener(null);
        CompanionDisplayManager.hideMenu();
        // No keyboard of ours may outlive the stream it was raised for
        textFocusHandler.removeCallbacksAndMessages(null);
        CompanionDisplayManager.setTextKeyboardDismissedListener(null);
        CompanionDisplayManager.hideTextKeyboard();
        // Whatever companion app we opened was for this stream; the panel owns the screen again.
        CompanionDisplayManager.yieldToApp(false);
        if (telemetryController != null) {
            telemetryController.stop();
            telemetryController = null;
        }
        if (achievementWatcher != null) {
            achievementWatcher.stop();
            achievementWatcher = null;
        }
        stopLiveBitrate();
        // A launch given up (or a screen closed mid-start) takes its scene down, and the panel's
        // "This session" with it.
        // Only this screen's own: a next game's stream screen may already have registered its own.
        CompanionDisplayManager.clearLaunchCancelListener(launchCancel);
        launchCurtainHandler.removeCallbacks(launchCurtainWatchdog);
        launchCurtainHeld = false;
        launchCurtainDown = false;
        if (connectionOverlay != null) {
            connectionOverlay.dismiss();
            connectionOverlay = null;
        }
        CompanionState.getInstance().leaveStreaming();

        if (prefConfig.enableFullExDisplay) handleDisplayRemoved();

        if (controllerHandler != null) {
            controllerHandler.destroy();
        }
        if (keyboardTranslator != null) {
            InputManager inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
            inputManager.unregisterInputDeviceListener(keyboardTranslator);
        }

        if (lowLatencyWifiLock != null) {
            lowLatencyWifiLock.release();
        }
        if (highPerfWifiLock != null) {
            highPerfWifiLock.release();
        }

        // Save zoom/pan before other cleanup
        if (prefConfig != null && prefConfig.rememberZoomPan && panZoomHandler != null) {
            SharedPreferences basePrefs = PreferenceManager.getDefaultSharedPreferences(this);
            basePrefs.edit()
                    .putFloat("number_zoom_scale", panZoomHandler.getScaleFactor())
                    .putFloat("number_pan_offset_x", panZoomHandler.getChildX())
                    .putFloat("number_pan_offset_y", panZoomHandler.getChildY())
                    .apply();
        }

        if (connectedToUsbDriverService) {
            // Unbind from the discovery service
            unbindService(usbDriverServiceConnection);
        }

        // Destroy the capture provider
        inputCaptureProvider.destroy();
        streamContainer.onDestroy();
    }

    /**
     * Mute in background: the stream's sound plays as silence while another app is in front (split screen, a
     * freeform window, picture-in-picture or another app over it) and comes back when the stream is in front
     * again. In front is the top resumed activity on Android 10+, where every visible activity is resumed, and
     * the resumed one before.
     */
    void followFocusForAudio(boolean inFront) {
        AndroidAudioRenderer.setBackgroundMuted(!inFront && prefConfig != null && prefConfig.muteOnFocusLoss);
    }

    @Override
    public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        super.onTopResumedActivityChanged(isTopResumedActivity);
        followFocusForAudio(isTopResumedActivity);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) followFocusForAudio(true);
    }

    @Override
    protected void onPause() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) followFocusForAudio(false);
        if (isFinishing()) {
            // Stop any further input device notifications before we lose focus (and pointer capture)
            if (controllerHandler != null) {
                controllerHandler.stop();
            }

            // Ungrab input to prevent further input device notifications
            setInputGrabState(false);
        }

        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();

        SpinnerDialog.closeDialogs(this);
        Dialog.closeDialogs(this);

        if (virtualController != null) {
            virtualController.hide();
        }
        if (keyBoardController != null) {
            keyBoardController.hide();
        }

        if(keyBoardLayoutController!=null){
            keyBoardLayoutController.hide();
        }

        if (conn != null && !handedOver) {
            int videoFormat = decoderRenderer.getActiveVideoFormat();

            resumeOnStart = canResumeAfterStop();
            displayedFailureDialog = true;
            stopConnection();
            String message = null;
            String selectedVideoFormat = "";

            int averageEndToEndLat = decoderRenderer.getAverageEndToEndLatency();
            int averageDecoderLat = decoderRenderer.getAverageDecoderLatency();

            if (averageEndToEndLat > 0) {
                message = getResources().getString(R.string.conn_client_latency) + " " + averageEndToEndLat + " ms";
                if (averageDecoderLat > 0) {
                    message += " (" + getResources().getString(R.string.conn_client_latency_hw) + " " + averageDecoderLat + " ms)";
                }
            } else if (averageDecoderLat > 0) {
                message = getResources().getString(R.string.conn_hardware_latency) + " " + averageDecoderLat + " ms";
            }

            // Add the video codec to the post-stream toast
            selectedVideoFormat += " [";

            selectedVideoFormat += codecName(videoFormat);

            if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0) {
                selectedVideoFormat += streamSdr10 && decoderRenderer.isSdr10Stream() ? " 10-bit SDR" : " HDR";
            }

            selectedVideoFormat += "]";

            if (message != null) {
                message += selectedVideoFormat;
            }

            if (message != null && benchmarkRun == null) {
                if (prefConfig.enableLatencyToast) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                }
            }

            // Frame loss report. Not behind the post-stream toast preference: it only fires when
            // a large share of the video never arrived, which is not something to opt into
            // hearing about. It still honours disableWarnings.
            if (!prefConfig.disableWarnings && benchmarkRun == null) {
                LinkHealthSummary health = new LinkHealthSummary(
                        decoderRenderer.getTotalFramesReceived(),
                        decoderRenderer.getTotalFramesLost(),
                        prefConfig.bitrate,
                        SystemClock.uptimeMillis() - streamStartUptimeMs);

                String healthMessage = health.buildMessage(this);
                if (healthMessage != null) {
                    Toast.makeText(this, healthMessage, Toast.LENGTH_LONG).show();
                    LimeLog.info("Link health: " + health.toDiagnosticString());
                }
            }

            // Clear the tombstone count if we terminated normally
            if (!reportedCrash && benchmarkRun == null && tombstonePrefs.getInt("CrashCount", 0) != 0) {
                tombstonePrefs.edit()
                        .putInt("CrashCount", 0)
                        .putInt("LastNotifiedCrashCount", 0)
                        .apply();
            }
            if(prefConfig.enablePerfLogging && decoderRenderer.performanceWasTracked() && benchmarkRun == null) {
                new PerformanceDataTracker().savePerformanceStatistics(
                        getBaseContext(),
                        Build.MODEL,
                        Build.VERSION.SDK_INT + "",
                        BuildConfig.VERSION_NAME,
                        selectedVideoFormat,
                        decoderRenderer.getMinDecoderLatency(),
                        decoderRenderer.getMinDecoderLatencyFullLog(),
                        String.valueOf((prefConfig.bitrate / 1000)),
                        displayWidth + "x" + displayHeight,
                        prefConfig.fps + " hz",
                        decoderRenderer.getAverageDecoderLatency() + " ms",
                        PreferenceConfiguration.getSelectedFramePacingName(getBaseContext()),
                        formatCurrentTime(System.currentTimeMillis())
                );
            }

            if (resumeOnStart) {
                // Stay in the back stack so onStart() can reconnect when this shows again
                return;
            }
        }

        finish();
    }

    // Whether this stop is a cover rather than an end: not finishing, no failure shown, not in
    // picture-in-picture, a game to rejoin, and not too many resumes lately.
    private boolean canResumeAfterStop() {
        if (isFinishing() || displayedFailureDialog || benchmarkRun != null || !connected) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode()) {
            return false;
        }
        Intent intent = getIntent();
        if (intent.getStringExtra(EXTRA_PC_UUID) == null ||
                (intent.getStringExtra(EXTRA_APP_UUID) == null &&
                        intent.getIntExtra(EXTRA_APP_ID, StreamConfiguration.INVALID_APP_ID) <= 0)) {
            return false;
        }
        if (!resumeLimit.tryAcquire(SystemClock.elapsedRealtime())) {
            LimeLog.info("Stream covered again too often, not resuming");
            return false;
        }
        return true;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (resumeOnStart) {
            resumeOnStart = false;
            LimeLog.info("Stream was stopped in the background, reconnecting");
            resumeStream();
        }
    }

    // Starts the stream again as a shortcut for this game would (the trampoline finds the host,
    // wakes it if needed and rejoins the running game), and ends this instance.
    private void resumeStream() {
        Intent intent = getIntent();
        Intent trampoline = new Intent(this, ShortcutTrampoline.class);
        trampoline.putExtra(LibraryIntents.EXTRA_UUID, intent.getStringExtra(EXTRA_PC_UUID));
        trampoline.putExtra(LibraryIntents.EXTRA_NAME, intent.getStringExtra(EXTRA_PC_NAME));
        trampoline.putExtra(EXTRA_APP_NAME, intent.getStringExtra(EXTRA_APP_NAME));
        trampoline.putExtra(EXTRA_APP_UUID, intent.getStringExtra(EXTRA_APP_UUID));
        int id = intent.getIntExtra(EXTRA_APP_ID, StreamConfiguration.INVALID_APP_ID);
        if (id > 0) {
            trampoline.putExtra(EXTRA_APP_ID, String.valueOf(id));
        }
        trampoline.putExtra(EXTRA_APP_HDR, intent.getBooleanExtra(EXTRA_APP_HDR, false));
        trampoline.setAction(Intent.ACTION_DEFAULT);
        handedOver = true;
        try {
            startActivity(trampoline);
        } catch (RuntimeException e) {
            LimeLog.warning("Could not resume the stream: " + e);
        }
        finish();
    }

    /** The benchmark run measured all it needed: score it and leave, the app still running on the host. */
    private void completeBenchmarkRun() {
        BenchmarkTypes.RunConfig effective = new BenchmarkTypes.RunConfig(
                BenchmarkSettings.codecOfVideoFormat(decoderRenderer.getActiveVideoFormat()),
                prefConfig.bitrate,
                BenchmarkSettings.pacingOf(prefConfig.framePacing));
        benchmarkRun.complete(this, effective, prefConfig.fps);
        finish();
    }

    public static String formatCurrentTime(long currentTimeMillis) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        Date date = new Date(currentTimeMillis);
        return dateFormat.format(date);
    }

    private void setInputGrabState(boolean grab) {
        // Grab/ungrab the mouse cursor
        if (grab && !isFinishing() && !isDestroyed()) {
            inputCaptureProvider.enableCapture();

            // Enabling capture may hide the cursor again, so
            // we will need to show it again.
            if (cursorVisible) {
                inputCaptureProvider.showCursor();
            }
        }
        else {
            inputCaptureProvider.disableCapture();
        }

        // Grab/ungrab system keyboard shortcuts
        setMetaKeyCaptureState(grab);

        grabbedInput = grab;
    }

    private final Runnable toggleGrab = new Runnable() {
        @Override
        public void run() {
            setInputGrabState(!grabbedInput);
        }
    };

    // Returns true if the key stroke was consumed
    private boolean handleSpecialKeys(int androidKeyCode, boolean down) {
        int modifierMask = 0;
        int nonModifierKeyCode = KeyEvent.KEYCODE_UNKNOWN;

        if (androidKeyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_CTRL_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_CTRL;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_SHIFT;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_ALT_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            if (prefConfig.rightAltAsMeta && androidKeyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
                // Remap Right Alt → Command (VK_LWIN) for Mac streaming
                if (down) {
                    modifierFlags |= KeyboardPacket.MODIFIER_META;
                } else {
                    modifierFlags &= ~KeyboardPacket.MODIFIER_META;
                }
                conn.sendKeyboardInput((short) KeyboardTranslator.VK_LWIN,
                        down ? KeyboardPacket.KEY_DOWN : KeyboardPacket.KEY_UP,
                        (byte) modifierFlags, (byte) 0);
                if (down) {
                    heldHostKeys.add((short) KeyboardTranslator.VK_LWIN);
                } else {
                    heldHostKeys.remove((short) KeyboardTranslator.VK_LWIN);
                }
                return true;
            }
            modifierMask = KeyboardPacket.MODIFIER_ALT;
        }
        else if (androidKeyCode == KeyEvent.KEYCODE_META_LEFT ||
                androidKeyCode == KeyEvent.KEYCODE_META_RIGHT) {
            modifierMask = KeyboardPacket.MODIFIER_META;
        }
        else {
            nonModifierKeyCode = androidKeyCode;
        }

        if (down) {
            this.modifierFlags |= modifierMask;
        }
        else {
            this.modifierFlags &= ~modifierMask;
        }

        // Handle the special combos on the key up
        if (waitingForAllModifiersUp || specialKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
            if (specialKeyCode == androidKeyCode) {
                // If this is a key up for the special key itself, eat that because the host never saw the original key down
                return true;
            }
            else if (modifierFlags != 0) {
                // While we're waiting for modifiers to come up, eat all key downs and allow all key ups to pass
                return down;
            }
            else {
                // When all modifiers are up, perform the special action
                switch (specialKeyCode) {
                    // Toggle input grab
                    case KeyEvent.KEYCODE_Z:
                        Handler h = getWindow().getDecorView().getHandler();
                        if (h != null) {
                            h.postDelayed(toggleGrab, 250);
                        }
                        break;

                    // Quit
                    case KeyEvent.KEYCODE_Q:
                        finish();
                        break;

                    // Toggle cursor visibility
                    case KeyEvent.KEYCODE_C:
                        if (!grabbedInput) {
                            inputCaptureProvider.enableCapture();
                            grabbedInput = true;
                        }
                        cursorVisible = !cursorVisible;
                        if (cursorVisible) {
                            inputCaptureProvider.showCursor();
                        } else {
                            inputCaptureProvider.hideCursor();
                        }
                        break;

                    default:
                        break;
                }

                // Reset special key state
                specialKeyCode = KeyEvent.KEYCODE_UNKNOWN;
                waitingForAllModifiersUp = false;
            }
        }
        // Check if Ctrl+Alt+Shift is down when a non-modifier key is pressed
        else if ((modifierFlags & (KeyboardPacket.MODIFIER_CTRL | KeyboardPacket.MODIFIER_ALT | KeyboardPacket.MODIFIER_SHIFT)) ==
                (KeyboardPacket.MODIFIER_CTRL | KeyboardPacket.MODIFIER_ALT | KeyboardPacket.MODIFIER_SHIFT) &&
                (down && nonModifierKeyCode != KeyEvent.KEYCODE_UNKNOWN)) {
            switch (androidKeyCode) {
                case KeyEvent.KEYCODE_Z:
                case KeyEvent.KEYCODE_Q:
                case KeyEvent.KEYCODE_C:
                    // Remember that a special key combo was activated, so we can consume all key
                    // events until the modifiers come up
                    specialKeyCode = androidKeyCode;
                    waitingForAllModifiersUp = true;
                    return true;

                default:
                    // This isn't a special combo that we consume on the client side
                    return false;
            }
        }

        // Not a special combo
        return false;
    }

    // We cannot simply use modifierFlags for all key event processing, because
    // some IMEs will not generate real key events for pressing Shift. Instead
    // they will simply send key events with isShiftPressed() returning true,
    // and we will need to send the modifier flag ourselves.
    private byte getModifierState(KeyEvent event) {
        // Start with the global modifier state to ensure we cover the case
        // detailed in https://github.com/moonlight-stream/moonlight-android/issues/840
        byte modifier = getModifierState();
        if (event.isShiftPressed()) {
            modifier |= KeyboardPacket.MODIFIER_SHIFT;
        }
        if (event.isCtrlPressed()) {
            modifier |= KeyboardPacket.MODIFIER_CTRL;
        }
        if (event.isAltPressed()) {
            // When Right Alt is remapped to Meta, only treat Alt as held if Left Alt is specifically pressed
            if (!prefConfig.rightAltAsMeta || (event.getMetaState() & KeyEvent.META_ALT_LEFT_ON) != 0) {
                modifier |= KeyboardPacket.MODIFIER_ALT;
            }
        }
        if (event.isMetaPressed()) {
            modifier |= KeyboardPacket.MODIFIER_META;
        }
        return modifier;
    }

    private byte getModifierState() {
        return (byte) modifierFlags;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return handleKeyDown(event) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean handleKeyDown(KeyEvent event) {
        // While the controls are open the pad and keys drive them from here rather than the
        // game; nothing reaches the host until they are closed.
        if (controlsInput != null && controlsInput.onKeyDown(event.getKeyCode(), event.getRepeatCount())) {
            return true;
        }

        if (handleConnectionSceneKeyDown(event)) {
            return true;
        }

        if (launchCurtainDown && !ControllerHandler.isGameControllerDevice(event.getDevice())) {
            return swallowKeyUnderCurtain(event);
        }

        // Pass-through virtual navigation keys
        if ((event.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) {
            return false;
        }

        int deviceId = event.getDeviceId();
        if (prefConfig.ignoreSynthEvents && deviceId <= 0) {
            return false;
        }

        // Handle a synthetic back button event that some Android OS versions
        // create as a result of a right-click. This event WILL repeat if
        // the right mouse button is held down, so we ignore those.
        int eventSource = event.getSource();
        if ((eventSource == InputDevice.SOURCE_MOUSE ||
                eventSource == InputDevice.SOURCE_MOUSE_RELATIVE) &&
                event.getKeyCode() == KeyEvent.KEYCODE_BACK) {

            // Send the right mouse button event if mouse back and forward
            // are disabled. If they are enabled, handleMotionEvent() will take
            // care of this.
            if (!prefConfig.mouseNavButtons) {
                if (conn != null) {
                    conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                }
                heldPointerButtons |= HeldMouseButtons.of(MouseButtonPacket.BUTTON_RIGHT);
            }

            // Always return true, otherwise the back press will be propagated
            // up to the parent and finish the activity.
            return true;
        }

        boolean handled = false;

        if (ControllerHandler.isGameControllerDevice(event.getDevice())) {
            // Always try the controller handler first, unless it's an alphanumeric keyboard device.
            // Otherwise, controller handler will eat keyboard d-pad events.
            if (controllerHandler != null) {
                handled = controllerHandler.handleButtonDown(event);
            }
        }

        // Try the keyboard handler if it wasn't handled as a game controller
        if (!handled) {
            // Let this method take duplicate key down events
            if (handleSpecialKeys(event.getKeyCode(), true)) {
                return true;
            }

            // Pass through keyboard input if we're not grabbing
            if (!grabbedInput) {
                return false;
            }

            // We'll send it as a raw key event if we have a key mapping, otherwise we'll send it
            // as UTF-8 text (if it's a printable character).
            short translated = keyboardTranslator.translate(event.getKeyCode(), event.getScanCode(), deviceId);
            if (translated == 0) {
                if (prefConfig.backAsMeta && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    translated = 0x5b; // Meta key
                } else {
                    // Make sure it has a valid Unicode representation and it's not a dead character
                    // (which we don't support). If those are true, we can send it as UTF-8 text.
                    //
                    // NB: We need to be sure this happens before the getRepeatCount() check because
                    // UTF-8 events don't auto-repeat on the host side.
                    int unicodeChar = event.getUnicodeChar();
                    if ((unicodeChar & KeyCharacterMap.COMBINING_ACCENT) == 0 && (unicodeChar & KeyCharacterMap.COMBINING_ACCENT_MASK) != 0) {
                        conn.sendUtf8Text(""+(char)unicodeChar);
                        return true;
                    }

                    return false;
                }
            }

            // Eat repeat down events
            if (event.getRepeatCount() > 0) {
                return true;
            }

            conn.sendKeyboardInput(translated, KeyboardPacket.KEY_DOWN, getModifierState(event),
                    keyboardTranslator.hasNormalizedMapping(event.getKeyCode(), deviceId) ? 0 : MoonBridge.SS_KBE_FLAG_NON_NORMALIZED);
            heldHostKeys.add(translated);
        }

        return true;
    }

    /**
     * The keys while the connection scene is up, ahead of the pad's handler, which would take B,
     * Back and Select and send them nowhere (there is no stream to send them to yet). B, Back,
     * Select and Escape cancel the launch, as Cancel does; A and the confirm keys press Cancel,
     * whether or not it holds focus (it cannot in touch mode); every other key goes on as it
     * always did. A mouse's Back is its right button and keeps its own path. Each press taken is
     * remembered so that its release is taken too.
     *
     * @return whether the key was the scene's
     */
    private boolean handleConnectionSceneKeyDown(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (connectionOverlay == null || !connectionOverlay.isShowing()) {
            // Forgotten, so a release lost while the scene was up never eats a later one.
            connectionSceneKeys.remove(keyCode);
            return false;
        }
        int source = event.getSource();
        if (keyCode == KeyEvent.KEYCODE_BACK && (source == InputDevice.SOURCE_MOUSE
                || source == InputDevice.SOURCE_MOUSE_RELATIVE)) {
            return false;
        }
        ConnectionOverlay.KeyAction action = ConnectionOverlay.keyAction(keyCode);
        if (action == ConnectionOverlay.KeyAction.PASS) {
            return false;
        }
        connectionSceneKeys.add(keyCode);
        if (event.getRepeatCount() > 0) {
            return true;
        }
        if (action == ConnectionOverlay.KeyAction.CANCEL) {
            cancelLaunch();
        } else if (action == ConnectionOverlay.KeyAction.ACTIVATE) {
            connectionOverlay.activate();
        }
        return true;
    }

    /**
     * A key that is not a pad's, under the launch curtain: none of it reaches the host. A mouse's
     * right button (it arrives as Back) is taken, so it does not leave the screen; every other key
     * is left to the system, which keeps the volume keys. A held key's release is not replayed.
     *
     * @return whether the key was taken
     */
    private static boolean swallowKeyUnderCurtain(KeyEvent event) {
        int source = event.getSource();
        return event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && (source == InputDevice.SOURCE_MOUSE || source == InputDevice.SOURCE_MOUSE_RELATIVE);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return handleKeyUp(event) || super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean handleKeyUp(KeyEvent event) {
        // Key-ups too, and also the one of a press that closed the controls.
        if (controlsInput != null && controlsInput.onKeyUp(event.getKeyCode())) {
            return true;
        }

        // The release of a key the connection scene took, even once the scene is gone (its press
        // cancelled, or the stream went live in between): the host never saw it go down.
        if (connectionSceneKeys.remove(event.getKeyCode())) {
            return true;
        }

        if (launchCurtainDown && !ControllerHandler.isGameControllerDevice(event.getDevice())) {
            return swallowKeyUnderCurtain(event);
        }

        // Pass-through virtual navigation keys
        if ((event.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) {
            return false;
        }

        int deviceId = event.getDeviceId();
        if (prefConfig.ignoreSynthEvents && deviceId <= 0) {
            return false;
        }

        // Handle a synthetic back button event that some Android OS versions
        // create as a result of a right-click.
        int eventSource = event.getSource();
        if ((eventSource == InputDevice.SOURCE_MOUSE ||
                eventSource == InputDevice.SOURCE_MOUSE_RELATIVE) &&
                event.getKeyCode() == KeyEvent.KEYCODE_BACK) {

            // Send the right mouse button event if mouse back and forward
            // are disabled. If they are enabled, handleMotionEvent() will take
            // care of this.
            if (!prefConfig.mouseNavButtons) {
                if (conn != null) {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                }
                heldPointerButtons &= ~HeldMouseButtons.of(MouseButtonPacket.BUTTON_RIGHT);
            }

            // Always return true, otherwise the back press will be propagated
            // up to the parent and finish the activity.
            return true;
        }

        boolean handled = false;
        if (ControllerHandler.isGameControllerDevice(event.getDevice())) {
            // Always try the controller handler first, unless it's an alphanumeric keyboard device.
            // Otherwise, controller handler will eat keyboard d-pad events.
            if (controllerHandler != null) {
                handled = controllerHandler.handleButtonUp(event);
            }
        }

        // Try the keyboard handler if it wasn't handled as a game controller
        if (!handled) {
            if (handleSpecialKeys(event.getKeyCode(), false)) {
                return true;
            }

            // Pass through keyboard input if we're not grabbing
            if (!grabbedInput) {
                return false;
            }

            short translated = keyboardTranslator.translate(event.getKeyCode(), event.getScanCode(), deviceId);
            if (translated == 0) {
                if (prefConfig.backAsMeta && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    translated = 0x5b; // Meta key
                } else {
                    // If we sent this event as UTF-8 on key down, also report that it was handled
                    // when we get the key up event for it.
                    int unicodeChar = event.getUnicodeChar();
                    return (unicodeChar & KeyCharacterMap.COMBINING_ACCENT) == 0 && (unicodeChar & KeyCharacterMap.COMBINING_ACCENT_MASK) != 0;
                }
            }

            conn.sendKeyboardInput(translated, KeyboardPacket.KEY_UP, getModifierState(event),
                    keyboardTranslator.hasNormalizedMapping(event.getKeyCode(), deviceId) ? 0 : MoonBridge.SS_KBE_FLAG_NON_NORMALIZED);
            heldHostKeys.remove(translated);
        }

        return true;
    }

    @Override
    public boolean onKeyMultiple(int keyCode, int repeatCount, KeyEvent event) {
        return handleKeyMultiple(event) || super.onKeyMultiple(keyCode, repeatCount, event);
    }

    public boolean handleKeyMultiple(KeyEvent event) {
        // We can receive keys from a software keyboard that don't correspond to any existing
        // KEYCODE value. Android will give those to us as an ACTION_MULTIPLE KeyEvent.
        //
        // Despite the fact that the Android docs say this is unused since API level 29, these
        // events are still sent as of Android 13 for the above case.
        //
        // For other cases of ACTION_MULTIPLE, we will not report those as handled so hopefully
        // they will be passed to us again as regular singular key events.
        if (event.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN || event.getCharacters() == null) {
            return false;
        }

        // Nothing reaches the host while the controls are open, typed text included: a soft
        // keyboard left up under the panel must not type into the game. The text is dropped,
        // not held, the same as a key press into the controls. Nor under the launch curtain.
        if (isHostInputBlocked() || launchCurtainDown) {
            return true;
        }

        conn.sendUtf8Text(event.getCharacters());
        return true;
    }

    /**
     * A keyboard key the host was sent down or up from outside this class (the on-screen
     * keyboard's combo buttons), so opening the controls lets go of it with the others it holds.
     * Main thread only.
     */
    public void noteHostKey(short key, boolean down) {
        if (down) {
            heldHostKeys.add(key);
        } else {
            heldHostKeys.remove(key);
        }
    }

    public void sendKeys(short[] keys) {
        final byte[] modifier = {(byte) 0};

        for (short key : keys) {
            conn.sendKeyboardInput(key, KeyboardPacket.KEY_DOWN, modifier[0], (byte) 0);

            // Apply the modifier of the pressed key, e.g. CTRL first issues a CTRL event (without
            // modifier) and then sends the following keys with the CTRL modifier applied
            modifier[0] |= getModifier(key);
        }

        new Handler().postDelayed((() -> {
            for (int pos = keys.length - 1; pos >= 0; pos--) {
                short key = keys[pos];

                // Remove the keys modifier before releasing the key
                modifier[0] &= (byte) ~getModifier(key);

                conn.sendKeyboardInput(key, KeyboardPacket.KEY_UP, modifier[0], (byte) 0);
            }
        }), GameMenu.KEY_UP_DELAY);
    }

    public boolean handleFocusChange(boolean hasFocus) {
        if (connected && prefConfig.smartClipboardSync) {
            if (hasFocus) {
                return sendClipboard(false);
            } else {
                return getClipboard(0);
            }
        }

        return false;
    }

    // Method to get clipboard content
    private String getClipboardContent(boolean force) {
        // Check if there is any clipboard data
        if (clipboardManager.hasPrimaryClip()) {
            ClipDescription clipDescription = clipboardManager.getPrimaryClipDescription();
            if (!force && clipDescription != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    PersistableBundle extras = clipDescription.getExtras();
                    if (extras != null && extras.getBoolean(CLIPBOARD_IDENTIFIER)) {
                        // We're getting the clipboard data we just set/read a while ago
                        return null;
                    }
                } else {
                    CharSequence clipLabel = clipDescription.getLabel();
                    if (clipLabel != null && clipLabel.equals(CLIPBOARD_IDENTIFIER)) {
                        // We're getting the clipboard data we set a while ago
                        return null;
                    }
                }
            }

            ClipData clipData = clipboardManager.getPrimaryClip();

            if (clipData != null && clipData.getItemCount() > 0) {
                // Get the first item from the clipboard data
                ClipData.Item item = clipData.getItemAt(0);

                // Mark the clip as visited
                if (clipDescription != null) {
                    ClipData clonedClip = cloneClipData(clipDescription, item);
                    clipboardManager.setPrimaryClip(clonedClip);
                }

                // Get the text data from the clipboard item
                CharSequence clipText = item.getText();
                if (clipText == null) {
                    return  null;
                }
                return clipText.toString();
            }
        }

        return null;
    }

    private static @NonNull ClipData cloneClipData(ClipDescription clipDescription, ClipData.Item item) {
        ClipDescription clonedDescription = new ClipDescription(clipDescription);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PersistableBundle extras = clipDescription.getExtras();
            if (extras == null) {
                extras = new PersistableBundle();
            }
            extras.putBoolean(CLIPBOARD_IDENTIFIER, true);
            clonedDescription.setExtras(extras);
        }

        return new ClipData(clonedDescription, item);
    }

    public boolean sendClipboard(boolean force) {
        if (httpConn == null) {
            LimeLog.warning("httpConn not ready, cannot send clipboard!");
            return false;
        }

        String clipboardText = getClipboardContent(force);
        if (clipboardText != null) {
            new Thread() {
                public void run() {
                    try {
                        if (!httpConn.sendClipboard(clipboardText)) {
                            if (prefConfig.smartClipboardSyncToast) {
                                Game.this.runOnUiThread(() -> Toast.makeText(Game.this, getString(R.string.clipboard_sync_unsupported), Toast.LENGTH_SHORT).show());
                            }
                        } else {
                            if (prefConfig.smartClipboardSyncToast) {
                                Game.this.runOnUiThread(() -> Toast.makeText(Game.this, getString(R.string.send_clipboard_success), Toast.LENGTH_SHORT).show());
                            }
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                        if (prefConfig.smartClipboardSyncToast) {
                            Game.this.runOnUiThread(() -> Toast.makeText(Game.this, getString(R.string.send_clipboard_failed) + e.getMessage(), Toast.LENGTH_SHORT).show());
                        }
                    }
                }
            }.start();

            return true;
        }

        return false;
    }

    public boolean getClipboard(int delay) {
        if (httpConn == null) {
            LimeLog.warning("httpConn not ready, cannot get clipboard!");
            return false;
        }

        if (delay == 0 && gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
            return false;
        }

        new Thread() {
            public void run() {
                if (clipboardSyncRunning) {
                    return;
                }

                clipboardSyncRunning = true;
                try {
                    if (delay > 0) {
                        sleep(delay);
                    }
                    String clipboardContent = httpConn.getClipboard();
                    ClipData clipData = ClipData.newPlainText(CLIPBOARD_IDENTIFIER, clipboardContent);

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        ClipDescription clipDescription = clipData.getDescription();
                        PersistableBundle newExtras = new PersistableBundle();
                        newExtras.putBoolean(CLIPBOARD_IDENTIFIER, true);
                        if (prefConfig.hideClipboardContent) {
                            // We don't know if the message is sensitive or not, to be safe mark them all as sensitive.
                            newExtras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                        }
                        clipDescription.setExtras(newExtras);
                    }

                    clipboardManager.setPrimaryClip(clipData);
                    if (prefConfig.smartClipboardSyncToast) {
                        Game.this.runOnUiThread(() -> Toast.makeText(Game.this, getString(R.string.get_clipboard_success), Toast.LENGTH_SHORT).show());
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                    if (prefConfig.smartClipboardSyncToast) {
                        Game.this.runOnUiThread(() -> Toast.makeText(Game.this, getString(R.string.get_clipboard_failed) + e.getMessage(), Toast.LENGTH_SHORT).show());
                    }
                }
                clipboardSyncRunning = false;
            }
        }.start();

        return true;
    }

    private TouchContext getTouchContext(int actionIndex, TouchContext[] inputContextMap)
    {
        if (actionIndex < inputContextMap.length) {
            return inputContextMap[actionIndex];
        }
        else {
            return null;
        }
    }

    @Override
    public void toggleKeyboard() {
        onManualKeyboardUse();
        if (isOnExternalDisplay()) {
            ExternalDisplayControlActivity.toggleKeyboard();
        } else {
            LimeLog.info("Toggling keyboard overlay");
            // Keep the guess used below API 30 in step with what the toggle does
            mainImeRaised = !isMainImeVisible();
            InputMethodManager inputManager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            inputManager.toggleSoftInput(0, 0);
        }
    }

    private byte getLiTouchTypeFromEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                return MoonBridge.LI_TOUCH_EVENT_DOWN;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if ((event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                    return MoonBridge.LI_TOUCH_EVENT_CANCEL;
                }
                else {
                    return MoonBridge.LI_TOUCH_EVENT_UP;
                }

            case MotionEvent.ACTION_MOVE:
                return MoonBridge.LI_TOUCH_EVENT_MOVE;

            case MotionEvent.ACTION_CANCEL:
                // ACTION_CANCEL applies to *all* pointers in the gesture, so it maps to CANCEL_ALL
                // rather than CANCEL. For a single pointer cancellation, that's indicated via
                // FLAG_CANCELED on a ACTION_POINTER_UP.
                // https://developer.android.com/develop/ui/views/touch-and-input/gestures/multi
                return MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL;

            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                return MoonBridge.LI_TOUCH_EVENT_HOVER;

            case MotionEvent.ACTION_HOVER_EXIT:
                return MoonBridge.LI_TOUCH_EVENT_HOVER_LEAVE;

            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                return MoonBridge.LI_TOUCH_EVENT_BUTTON_ONLY;

            default:
                return -1;
        }
    }

    //灵敏度保存到集合 适配多个手指
    private Map<String,SensitivityBean> sensitivityMap=new HashMap<>();

    //修改移动的触控灵敏度（通过修改移动的距离实现） 默认使用右半边屏幕的时候开启
    private float[] getStreamViewRelativeSensitivityXY(MotionEvent event,float normalizedX,float normalizedY,int pointerIndex){
        float[] normalized=new float[2];
        normalized[0]=normalizedX;
        normalized[1]=normalizedY;

        //如果不是全局模式 并且 坐标 不在右边 则返回
        if(!prefConfig.touchSensitivityGlobal&&normalizedX<getResources().getDisplayMetrics().widthPixels/2){
            return normalized;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            SensitivityBean bean=sensitivityMap.get(String.valueOf(event.getPointerId(pointerIndex)));
            if(bean==null){
                bean=new SensitivityBean();
            }
            if(bean.getLastAbsoluteX() !=-1){
                float dx=normalizedX- bean.getLastAbsoluteX();
                float dy=normalizedY- bean.getLastAbsoluteY();
                dx*=0.01f*prefConfig.touchSensitivityX;//灵敏度
                dy*=0.01f*prefConfig.touchSensitivityY;
                normalizedX= bean.getLastRelativelyX() +dx;
                normalizedY= bean.getLastRelativelyY() +dy;
            }
            if(prefConfig.touchSensitivityRotationAuto){
                if(normalizedX>= streamContainer.getWidth()){
                    normalizedX= streamContainer.getWidth()/2.0f;
                }
                if(normalizedY>= streamContainer.getHeight()){
                    normalizedY= streamContainer.getHeight()/2.0f;
                }
            }
            bean.setLastAbsoluteX(event.getX(pointerIndex));
            bean.setLastAbsoluteY(event.getY(pointerIndex));
            bean.setLastRelativelyX(normalizedX);
            bean.setLastRelativelyY(normalizedY);
            sensitivityMap.put(String.valueOf(event.getPointerId(pointerIndex)),bean);
        }
        //抬起的时候，恢复初始化状态
        if (event.getActionMasked() == MotionEvent.ACTION_UP||event.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
            sensitivityMap.remove(String.valueOf(event.getPointerId(pointerIndex)));
        }
        normalized[0]=normalizedX;
        normalized[1]=normalizedY;
        return normalized;
    }


    private float[] getStreamViewRelativeNormalizedXY(View view, MotionEvent event, int pointerIndex) {
        float normalizedX = event.getX(pointerIndex);
        float normalizedY = event.getY(pointerIndex);
        //开启自定义修改触控灵敏度 并且 数值不为100
        if(prefConfig.enableTouchSensitivity&&(prefConfig.touchSensitivityX !=100||prefConfig.touchSensitivityY!=100)){
            float[] normalized=getStreamViewRelativeSensitivityXY(event,normalizedX,normalizedY,pointerIndex);
            normalizedX=normalized[0];
            normalizedY=normalized[1];
        }
        // For the containing background view, we must subtract the origin
        // of the StreamView to get video-relative coordinates.
        if (view != streamContainer) {
            float[] normalized = getNormalizedCoordinates(streamContainer, normalizedX, normalizedY);
            normalizedX = normalized[0];
            normalizedY = normalized[1];
        }

        normalizedX = Math.max(normalizedX, 0.0f);
        normalizedY = Math.max(normalizedY, 0.0f);

        normalizedX = Math.min(normalizedX, streamContainer.getWidth());
        normalizedY = Math.min(normalizedY, streamContainer.getHeight());

        normalizedX /= streamContainer.getWidth();
        normalizedY /= streamContainer.getHeight();

        return new float[] { normalizedX, normalizedY };
    }

    private float[] getNormalizedCoordinates(View streamView, float rawX, float rawY) {
        float scaleX = streamView.getScaleX();
        float scaleY = streamView.getScaleY();

        float normalizedX = (rawX - streamView.getX()) / scaleX;
        float normalizedY = (rawY - streamView.getY()) / scaleY;

        return new float[] { normalizedX, normalizedY };
    }

    private static float normalizeValueInRange(float value, InputDevice.MotionRange range) {
        return (value - range.getMin()) / range.getRange();
    }

    private static float getPressureOrDistance(MotionEvent event, int pointerIndex) {
        InputDevice dev = event.getDevice();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
            case MotionEvent.ACTION_HOVER_EXIT:
                // Hover events report distance
                if (dev != null) {
                    InputDevice.MotionRange distanceRange = dev.getMotionRange(MotionEvent.AXIS_DISTANCE, event.getSource());
                    if (distanceRange != null) {
                        return normalizeValueInRange(event.getAxisValue(MotionEvent.AXIS_DISTANCE, pointerIndex), distanceRange);
                    }
                }
                return 0.0f;

            default:
                // Other events report pressure
                return event.getPressure(pointerIndex);
        }
    }

    private static short getRotationDegrees(MotionEvent event, int pointerIndex) {
        InputDevice dev = event.getDevice();
        if (dev != null) {
            if (dev.getMotionRange(MotionEvent.AXIS_ORIENTATION, event.getSource()) != null) {
                short rotationDegrees = (short) Math.toDegrees(event.getOrientation(pointerIndex));
                if (rotationDegrees < 0) {
                    rotationDegrees += 360;
                }
                return rotationDegrees;
            }
        }
        return MoonBridge.LI_ROT_UNKNOWN;
    }

    private static float[] polarToCartesian(float r, float theta) {
        return new float[] { (float)(r * Math.cos(theta)), (float)(r * Math.sin(theta)) };
    }

    private static float cartesianToR(float[] point) {
        return (float)Math.sqrt(Math.pow(point[0], 2) + Math.pow(point[1], 2));
    }

    private float[] getStreamViewNormalizedContactArea(MotionEvent event, int pointerIndex) {
        float orientation;

        // If the orientation is unknown, we'll just assume it's at a 45 degree angle and scale it by
        // X and Y scaling factors evenly.
        if (event.getDevice() == null || event.getDevice().getMotionRange(MotionEvent.AXIS_ORIENTATION, event.getSource()) == null) {
            orientation = (float)(Math.PI / 4);
        }
        else {
            orientation = event.getOrientation(pointerIndex);
        }

        float contactAreaMajor, contactAreaMinor;
        switch (event.getActionMasked()) {
            // Hover events report the tool size
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
            case MotionEvent.ACTION_HOVER_EXIT:
                contactAreaMajor = event.getToolMajor(pointerIndex);
                contactAreaMinor = event.getToolMinor(pointerIndex);
                break;

            // Other events report contact area
            default:
                contactAreaMajor = event.getTouchMajor(pointerIndex);
                contactAreaMinor = event.getTouchMinor(pointerIndex);
                break;
        }

        // The contact area major axis is parallel to the orientation, so we simply convert
        // polar to cartesian coordinates using the orientation as theta.
        float[] contactAreaMajorCartesian = polarToCartesian(contactAreaMajor, orientation);

        // The contact area minor axis is perpendicular to the contact area major axis (and thus
        // the orientation), so rotate the orientation angle by 90 degrees.
        float[] contactAreaMinorCartesian = polarToCartesian(contactAreaMinor, (float)(orientation + (Math.PI / 2)));

        // Normalize the contact area to the stream view size
        contactAreaMajorCartesian[0] = Math.min(Math.abs(contactAreaMajorCartesian[0]), streamContainer.getWidth()) / streamContainer.getWidth();
        contactAreaMinorCartesian[0] = Math.min(Math.abs(contactAreaMinorCartesian[0]), streamContainer.getWidth()) / streamContainer.getWidth();
        contactAreaMajorCartesian[1] = Math.min(Math.abs(contactAreaMajorCartesian[1]), streamContainer.getHeight()) / streamContainer.getHeight();
        contactAreaMinorCartesian[1] = Math.min(Math.abs(contactAreaMinorCartesian[1]), streamContainer.getHeight()) / streamContainer.getHeight();

        // Convert the normalized values back into polar coordinates
        return new float[] { cartesianToR(contactAreaMajorCartesian), cartesianToR(contactAreaMinorCartesian) };
    }

    private boolean sendPenEventForPointer(View view, MotionEvent event, byte eventType, byte toolType, int pointerIndex) {
        byte penButtons = 0;
        if ((event.getButtonState() & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) {
            penButtons |= MoonBridge.LI_PEN_BUTTON_PRIMARY;
        }
        if ((event.getButtonState() & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) {
            penButtons |= MoonBridge.LI_PEN_BUTTON_SECONDARY;
        }

        byte tiltDegrees = MoonBridge.LI_TILT_UNKNOWN;
        InputDevice dev = event.getDevice();
        if (dev != null) {
            if (dev.getMotionRange(MotionEvent.AXIS_TILT, event.getSource()) != null) {
                tiltDegrees = (byte)Math.toDegrees(event.getAxisValue(MotionEvent.AXIS_TILT, pointerIndex));
            }
        }

        float[] normalizedCoords = getStreamViewRelativeNormalizedXY(view, event, pointerIndex);
        float[] normalizedContactArea = getStreamViewNormalizedContactArea(event, pointerIndex);
        return conn.sendPenEvent(eventType, toolType, penButtons,
                normalizedCoords[0], normalizedCoords[1],
                getPressureOrDistance(event, pointerIndex),
                normalizedContactArea[0], normalizedContactArea[1],
                getRotationDegrees(event, pointerIndex), tiltDegrees) != MoonBridge.LI_ERR_UNSUPPORTED;
    }

    private static byte convertToolTypeToStylusToolType(MotionEvent event, int pointerIndex) {
        switch (event.getToolType(pointerIndex)) {
            case MotionEvent.TOOL_TYPE_ERASER:
                return MoonBridge.LI_TOOL_TYPE_ERASER;
            case MotionEvent.TOOL_TYPE_STYLUS:
                return MoonBridge.LI_TOOL_TYPE_PEN;
            default:
                return MoonBridge.LI_TOOL_TYPE_UNKNOWN;
        }
    }

    private boolean trySendPenEvent(View view, MotionEvent event) {
        byte eventType = getLiTouchTypeFromEvent(event);
        if (eventType < 0) {
            return false;
        }

        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            // Move events may impact all active pointers
            boolean handledStylusEvent = false;
            for (int i = 0; i < event.getPointerCount(); i++) {
                byte toolType = convertToolTypeToStylusToolType(event, i);
                if (toolType == MoonBridge.LI_TOOL_TYPE_UNKNOWN) {
                    // Not a stylus pointer, so skip it
                    continue;
                }
                else {
                    // This pointer is a stylus, so we'll report that we handled this event
                    handledStylusEvent = true;
                }

                if (!sendPenEventForPointer(view, event, eventType, toolType, i)) {
                    // Pen events aren't supported by the host
                    return false;
                }
            }
            return handledStylusEvent;
        }
        else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            // Cancel impacts all active pointers
            return conn.sendPenEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, MoonBridge.LI_TOOL_TYPE_UNKNOWN, (byte)0,
                    0, 0, 0, 0, 0,
                    MoonBridge.LI_ROT_UNKNOWN, MoonBridge.LI_TILT_UNKNOWN) != MoonBridge.LI_ERR_UNSUPPORTED;
        }
        else {
            // Up, Down, and Hover events are specific to the action index
            byte toolType = convertToolTypeToStylusToolType(event, event.getActionIndex());
            if (toolType == MoonBridge.LI_TOOL_TYPE_UNKNOWN) {
                // Not a stylus event
                return false;
            }
            return sendPenEventForPointer(view, event, eventType, toolType, event.getActionIndex());
        }
    }

    private boolean sendTouchEventForPointer(View view, MotionEvent event, byte eventType, int pointerIndex) {
        float[] normalizedCoords = getStreamViewRelativeNormalizedXY(view, event, pointerIndex);
        float[] normalizedContactArea = getStreamViewNormalizedContactArea(event, pointerIndex);
        return conn.sendTouchEvent(eventType, event.getPointerId(pointerIndex),
                normalizedCoords[0], normalizedCoords[1],
                getPressureOrDistance(event, pointerIndex),
                normalizedContactArea[0], normalizedContactArea[1],
                getRotationDegrees(event, pointerIndex)) != MoonBridge.LI_ERR_UNSUPPORTED;
    }

    private boolean trySendTouchEvent(View view, MotionEvent event) {
        byte eventType = getLiTouchTypeFromEvent(event);
        if (eventType < 0) {
            return false;
        }

        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            // Move events may impact all active pointers
            for (int i = 0; i < event.getPointerCount(); i++) {
                if (!sendTouchEventForPointer(view, event, eventType, i)) {
                    return false;
                }
            }
            return true;
        }
        else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            // Cancel impacts all active pointers
            return conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, 0,
                    0, 0, 0, 0, 0,
                    MoonBridge.LI_ROT_UNKNOWN) != MoonBridge.LI_ERR_UNSUPPORTED;
        }
        else {
            // Up, Down, and Hover events are specific to the action index
            return sendTouchEventForPointer(view, event, eventType, event.getActionIndex());
        }
    }

    // Returns true if the event was consumed
    // NB: View is only present if called from a view callback
    public boolean handleMotionEvent(View view, MotionEvent event) {
        // Pass through mouse/touch/joystick input if we're not grabbing
        if (!grabbedInput) {
            return false;
        }

        int deviceId = event.getDeviceId();
        if (prefConfig.ignoreSynthEvents && deviceId <= 0) {
            return false;
        }

        int eventSource = event.getSource();
        int deviceSources = event.getDevice() != null ? event.getDevice().getSources() : 0;
        if ((eventSource & InputDevice.SOURCE_CLASS_JOYSTICK) != 0) {
            // The stick and d-pad drive the controls while they are open, and reach nothing
            // else. This must be caught here too, not just in onGenericMotionEvent: the stream
            // view's own listener sees the event first and would send it to the host.
            if (routeControlsMotion(event)) {
                return true;
            }
            if (controllerHandler.handleMotionEvent(event)) {
                return true;
            }
        }
        // Nor does anything else while they are open: a mouse, the touchscreen, a pad's
        // touchpad. Over the phone the side panel's scrim and its own handler take them first;
        // under the companion panel's menu or the external display's sheet the stream is
        // uncovered, and they get here.
        else if (isHostInputBlocked() || launchCurtainDown) {
            return true;
        }
        else if ((deviceSources & InputDevice.SOURCE_CLASS_JOYSTICK) != 0 && controllerHandler.tryHandleTouchpadEvent(event)) {
            return true;
        }
        else if ((eventSource & InputDevice.SOURCE_CLASS_POINTER) != 0 ||
                (eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0 ||
                eventSource == InputDevice.SOURCE_MOUSE_RELATIVE)
        {
            boolean hasActionButton = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || (event.getActionButton() != 0);
            // This case is for mice and non-finger touch devices
            if (
                    eventSource == InputDevice.SOURCE_MOUSE ||
                            ((eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0 && hasActionButton) || // SOURCE_TOUCHPAD
                            (eventSource == InputDevice.SOURCE_MOUSE_RELATIVE ||
                                    (event.getPointerCount() >= 1 &&
                                            (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE ||
                                                    event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS ||
                                                    event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER)) ||
                                    eventSource == 12290) // 12290 = Samsung DeX mode desktop mouse
            ) {
                // The rest of a stylus's gesture the controls cut off: the host has let go of it
                if ((event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                        || event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER)
                        && staleGestures.dropPen(event.getActionMasked())) {
                    return true;
                }

                int buttonState = event.getButtonState();
                int changedButtons = buttonState ^ lastButtonState;

                // Two finger click
                if ((eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0 &&
                        event.getPointerCount() == 2 &&
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && event.getActionButton() == MotionEvent.BUTTON_PRIMARY)) {
                    if (event.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS) {
                        buttonState |= MotionEvent.BUTTON_SECONDARY;
                    }
                    else if (event.getActionMasked() == MotionEvent.ACTION_BUTTON_RELEASE) {
                        buttonState &= ~MotionEvent.BUTTON_SECONDARY;
                    }
                    // We may not pressing the primary button down from a previous event,
                    // so be sure to clear that bit out the button state.
                    buttonState &= ~MotionEvent.BUTTON_PRIMARY;
                    buttonState |= (lastButtonState & MotionEvent.BUTTON_PRIMARY);

                    changedButtons = buttonState ^ lastButtonState;
                }

                // Ignore mouse input if we're not capturing from our input source
                if (!inputCaptureProvider.isCapturingActive()) {
                    // We return true here because otherwise the events may end up causing
                    // Android to synthesize d-pad events.
                    return true;
                }

                // Always update the position before sending any button events. If we're
                // dealing with a stylus without hover support, our position might be
                // significantly different than before.
                if (inputCaptureProvider.eventHasRelativeMouseAxes(event)) {
                    // Send the deltas straight from the motion event
                    short deltaX = (short)inputCaptureProvider.getRelativeAxisX(event);
                    short deltaY = (short)inputCaptureProvider.getRelativeAxisY(event);

                    if (deltaX != 0 || deltaY != 0) {
                        if (prefConfig.absoluteMouseMode) {
                            // NB: view may be null, but we can unconditionally use streamView because we don't need to adjust
                            // relative axis deltas for the position of the streamView within the parent's coordinate system.
                            conn.sendMouseMoveAsMousePosition(deltaX, deltaY, (short) streamContainer.getWidth(), (short) streamContainer.getHeight());
                        }
                        else {
                            conn.sendMouseMove(deltaX, deltaY);
                        }
                    }
                }
                else if ((eventSource & InputDevice.SOURCE_CLASS_POSITION) != 0) {
                    // If this input device is not associated with the view itself (like a trackpad),
                    // we'll convert the device-specific coordinates to use to send the cursor position.
                    // This really isn't ideal but it's probably better than nothing.
                    //
                    // Trackpad on newer versions of Android (Oreo and later) should be caught by the
                    // relative axes case above. If we get here, we're on an older version that doesn't
                    // support pointer capture.
                    InputDevice device = event.getDevice();
                    if (device != null) {
                        InputDevice.MotionRange xRange = device.getMotionRange(MotionEvent.AXIS_X, eventSource);
                        InputDevice.MotionRange yRange = device.getMotionRange(MotionEvent.AXIS_Y, eventSource);

                        // All touchpads coordinate planes should start at (0, 0)
                        if (xRange != null && yRange != null && xRange.getMin() == 0 && yRange.getMin() == 0) {
                            int xMax = (int)xRange.getMax();
                            int yMax = (int)yRange.getMax();

                            // Touchpads must be smaller than (65535, 65535)
                            if (xMax <= Short.MAX_VALUE && yMax <= Short.MAX_VALUE) {
                                conn.sendMousePosition((short)event.getX(), (short)event.getY(),
                                        (short)xMax, (short)yMax);
                            }
                        }
                    }
                }
                else if (view != null && trySendPenEvent(view, event)) {
                    // If our host supports pen events, send it directly
                    hostTouchesSent = true;
                    return true;
                }
                else if (view != null) {
                    if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
                        // Handle trackpad two finger swipes when pointer is not captured by synthesizing a trackpad movement
                        // Android emulates trackpad  two finger swipes as one finger swipe on the screen
                        int eventAction = event.getActionMasked();
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && event.getClassification() == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
                            if (!pointerSwiping) {
                                pointerSwiping = true;
                                handleTouchInput(event, trackpadContextMap, false, prefConfig.trackpadSwapAxis, MotionEvent.ACTION_POINTER_DOWN, 1, 2);
                            }
                            return handleTouchInput(event, trackpadContextMap, false, prefConfig.trackpadSwapAxis, MotionEvent.ACTION_MOVE, 1, 2);
                        } else if (pointerSwiping && eventAction == MotionEvent.ACTION_UP) {
                            pointerSwiping = false;
                            synthClickPending = false;
                            handleTouchInput(event, trackpadContextMap, false, prefConfig.trackpadSwapAxis, MotionEvent.ACTION_POINTER_UP, 1, 2);
                            return true;
                        }

                        // Press & Hold / Double-Tap & Hold for Selection or Drag & Drop
                        double positionDelta = Math.sqrt(
                                Math.pow(event.getX() - lastTouchDownX, 2) +
                                        Math.pow(event.getY() - lastTouchDownY, 2)
                        );

                        if (synthClickPending &&
                                event.getEventTime() - synthTouchDownTime >= prefConfig.trackpadDragDropThreshold) {
                            if (positionDelta > 50) {
                                pendingDrag = false;
                            } else if (pendingDrag) {
                                pendingDrag = false;
                                isDragging = true;
                                if (prefConfig.trackpadDragDropVibration) {
                                    Vibrator vibrator = ((Vibrator) getSystemService(Context.VIBRATOR_SERVICE));
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        vibrator.vibrate(VibrationEffect.createOneShot(20, 127));
                                    } else {
                                        vibrator.vibrate(20);
                                    }
                                }
                                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                                return true;
                            }
                        }

                        switch (eventAction) {
                            case MotionEvent.ACTION_HOVER_MOVE:
                            case MotionEvent.ACTION_MOVE:
                                updateMousePosition(view, event);
                                return true;
                            case MotionEvent.ACTION_HOVER_EXIT:
                            case MotionEvent.ACTION_DOWN:
                                pendingDrag = true;
                                synthClickPending = true;
                                lastTouchDownX = event.getX();
                                lastTouchDownY = event.getY();
                                synthTouchDownTime = event.getEventTime();
                                return true;
                            case MotionEvent.ACTION_HOVER_ENTER:
                            case MotionEvent.ACTION_UP:
                                if (synthClickPending) {
                                    long timeDiff = event.getEventTime() - synthTouchDownTime;

                                    if (eventSource == 12290) {
                                        // Special handle for DeX
                                        // DeX reports button secondary when tapping with two fingers
                                        // So there's no need to distinguish left/right click by time difference
                                        if (timeDiff < 120) {
                                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                                        }
                                    } else {
                                        if (timeDiff < 20) {
                                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                                        } else if (timeDiff < 120) {
                                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                                        }
                                    }
                                    if (isDragging) {
                                        isDragging = false;
                                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                                    }
                                    pendingDrag = false;
                                    synthClickPending = false;
                                }
                                return true;
                            case MotionEvent.ACTION_BUTTON_PRESS:
                            case MotionEvent.ACTION_BUTTON_RELEASE:
                                synthClickPending = false;
                            default:
                                break;
                        }
                    } else {
                        updateMousePosition(view, event);
                    }
                }

                if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                    // Send the vertical scroll packet
                    conn.sendMouseHighResScroll((short)(event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120));
                    conn.sendMouseHighResHScroll((short)(event.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120));
                }

                if ((changedButtons & MotionEvent.BUTTON_PRIMARY) != 0) {
                    if ((buttonState & MotionEvent.BUTTON_PRIMARY) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                    }
                }

                // Mouse secondary or stylus primary is right click (stylus down is left click)
                if ((changedButtons & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_STYLUS_PRIMARY)) != 0) {
                    if ((buttonState & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_STYLUS_PRIMARY)) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                    }
                }

                // Mouse tertiary or stylus secondary is middle click
                if ((changedButtons & (MotionEvent.BUTTON_TERTIARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
                    if ((buttonState & (MotionEvent.BUTTON_TERTIARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
                        conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_MIDDLE);
                    }
                    else {
                        conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_MIDDLE);
                    }
                }

                if (prefConfig.mouseNavButtons) {
                    if ((changedButtons & MotionEvent.BUTTON_BACK) != 0) {
                        if ((buttonState & MotionEvent.BUTTON_BACK) != 0) {
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_X1);
                        }
                        else {
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_X1);
                        }
                    }

                    if ((changedButtons & MotionEvent.BUTTON_FORWARD) != 0) {
                        if ((buttonState & MotionEvent.BUTTON_FORWARD) != 0) {
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_X2);
                        }
                        else {
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_X2);
                        }
                    }
                }

                // Handle stylus presses
                if (event.getPointerCount() == 1 && event.getActionIndex() == 0) {
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                            lastAbsTouchDownTime = event.getEventTime();
                            lastAbsTouchDownX = event.getX(0);
                            lastAbsTouchDownY = event.getY(0);

                            // Stylus is left click
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                            heldPointerButtons |= HeldMouseButtons.of(MouseButtonPacket.BUTTON_LEFT);
                        } else if (event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
                            lastAbsTouchDownTime = event.getEventTime();
                            lastAbsTouchDownX = event.getX(0);
                            lastAbsTouchDownY = event.getY(0);

                            // Eraser is right click
                            conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                            heldPointerButtons |= HeldMouseButtons.of(MouseButtonPacket.BUTTON_RIGHT);
                        }
                    }
                    else if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                            lastAbsTouchUpTime = event.getEventTime();
                            lastAbsTouchUpX = event.getX(0);
                            lastAbsTouchUpY = event.getY(0);

                            // Stylus is left click
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                            heldPointerButtons &= ~HeldMouseButtons.of(MouseButtonPacket.BUTTON_LEFT);
                        } else if (event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
                            lastAbsTouchUpTime = event.getEventTime();
                            lastAbsTouchUpX = event.getX(0);
                            lastAbsTouchUpY = event.getY(0);

                            // Eraser is right click
                            conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                            heldPointerButtons &= ~HeldMouseButtons.of(MouseButtonPacket.BUTTON_RIGHT);
                        }
                    }
                }

                lastButtonState = buttonState;
            }
            // This case is for fingers
            else {
                // The rest of a gesture the controls cut off: the host has let go of it
                if (staleGestures.dropFinger(event.getActionMasked())) {
                    return true;
                }
                if (eventSource == InputDevice.SOURCE_TOUCHPAD) {
                    return handleTouchInput(event, trackpadContextMap, false);
                } else {
                    if (virtualController != null &&
                            (virtualController.getControllerMode() == VirtualController.ControllerMode.MoveButtons ||
                                    virtualController.getControllerMode() == VirtualController.ControllerMode.ResizeButtons)) {
                        // Ignore presses when the virtual controller is being configured
                        return true;
                    }

                    if (isPanZoomMode) {
                        // panning the streamView
                        panZoomHandler.handleTouchEvent(event);
                        return true;
                    }

                    // If touch is disabled or not initialized, we'll try panning the streamView
                    if (touchContextMap[0] == null) {
                        return true;
                    }

                    if (prefConfig.enableMultiTouchGestures || !prefConfig.enableMultiTouchScreen) {
                        int pointerCount = event.getPointerCount();
                        if (pointerCount > 2) {
                            int eventAction = event.getActionMasked();
                            if (
                                    (
                                            eventAction == MotionEvent.ACTION_POINTER_DOWN
                                                    || eventAction == MotionEvent.ACTION_POINTER_UP
                                                    || eventAction == MotionEvent.ACTION_UP
                                    )
                                            && handleMultiTouchGesture(event, eventAction, pointerCount, view)
                            ) {
                                return true;
                            }
                        }
                    }

                    if (prefConfig.enableMultiTouchScreen && !prefConfig.touchscreenTrackpad && trySendTouchEvent(view, event)) {
                        // If this host supports touch events and absolute touch is enabled,
                        // send it directly as a touch event.
                        hostTouchesSent = true;
                        return true;
                    }

                    return handleTouchInput(event, touchContextMap, true);
                }
            }

            // Handled a known source
            return true;
        }

        // Unknown class
        return false;
    }

    private boolean handleTouchInput(MotionEvent event, TouchContext[] inputContextMap, boolean isTouchScreen) {
        // Actual invert logic is handled within the touch context
        return handleTouchInput(event, inputContextMap, isTouchScreen, false, event.getActionMasked(), event.getActionIndex(), event.getPointerCount());
    }

    private boolean handleTouchInput(MotionEvent event, TouchContext[] inputContextMap, boolean isTouchScreen, boolean invertAxis, int eventAction, int actionIndex, int pointerCount) {
        TouchContext context = getTouchContext(actionIndex, inputContextMap);
        if (context == null) {
            return false;
        }

        int actualActionIndex = event.getActionIndex();
        int actualPointerCount = event.getPointerCount();

        boolean shouldDuplicateMovement = actualPointerCount < pointerCount;

        if (eventAction == MotionEvent.ACTION_MOVE) {
            // ACTION_MOVE is special because it always has actionIndex == 0
            // We'll call the move handlers for all indexes manually

            // First process the historical events
            for (int i = 0; i < event.getHistorySize(); i++) {
                for (TouchContext aTouchContextMap : inputContextMap) {
                    if (aTouchContextMap.getActionIndex() < pointerCount)
                    {
                        int aActionIndex = shouldDuplicateMovement ? 0 : aTouchContextMap.getActionIndex();
                        int historicalX = (int)event.getHistoricalX(aActionIndex, i);
                        int historicalY = (int)event.getHistoricalY(aActionIndex, i);
                        if (isTouchScreen) {
                            float[] normalizedCoords = getNormalizedCoordinates(streamContainer, historicalX, historicalY);
                            historicalX = (int)normalizedCoords[0];
                            historicalY = (int)normalizedCoords[1];
                        }

                        // Invert axis again since synthetic events are not inverted
                        // Invert twice could correct the direction
                        // Blame Android for this problem
                        // some devices report inverted axis when trackpad pointer is captured
                        // but not when they're simulated as swipes on the screen
                        if (invertAxis) {
                            aTouchContextMap.touchMoveEvent(
                                    historicalY,
                                    historicalX,
                                    event.getHistoricalEventTime(i)
                            );
                        } else {
                            aTouchContextMap.touchMoveEvent(
                                    historicalX,
                                    historicalY,
                                    event.getHistoricalEventTime(i)
                            );
                        }
                    }
                }
            }

            // Now process the current values
            for (TouchContext aTouchContextMap : inputContextMap) {
                if (aTouchContextMap.getActionIndex() < pointerCount)
                {
                    int aActionIndex = shouldDuplicateMovement ? 0 : aTouchContextMap.getActionIndex();
                    int currentX = (int)event.getX(aActionIndex);
                    int currentY = (int)event.getY(aActionIndex);
                    if (isTouchScreen) {
                        float[] normalizedCoords = getNormalizedCoordinates(streamContainer, currentX, currentY);
                        currentX = (int)normalizedCoords[0];
                        currentY = (int)normalizedCoords[1];
                    }

                    // Invert axis again since synthetic events are not inverted
                    if (invertAxis) {
                        aTouchContextMap.touchMoveEvent(
                                currentY,
                                currentX,
                                event.getEventTime()
                        );
                    } else {
                        aTouchContextMap.touchMoveEvent(
                                currentX,
                                currentY,
                                event.getEventTime());
                    }
                }
            }

            return true;
        }

        int eventX = (int)event.getX(actualActionIndex);
        int eventY = (int)event.getY(actualActionIndex);

        // Handle view scaling
        if (isTouchScreen) {
            float[] normalizedCoords = getNormalizedCoordinates(streamContainer, eventX, eventY);
            eventX = (int)normalizedCoords[0];
            eventY = (int)normalizedCoords[1];
        }

        switch (eventAction)
        {
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_DOWN:
                for (TouchContext touchContext : inputContextMap) {
                    touchContext.setPointerCount(pointerCount);
                }
                context.touchDownEvent(eventX, eventY, event.getEventTime(), true);
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                if (prefConfig.touchscreenTrackpad) {
                    if (pointerCount == 1 &&
                            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || (event.getFlags() & MotionEvent.FLAG_CANCELED) == 0)) {
                        // All fingers up
                        long currentEventTime = event.getEventTime();
                        if (currentEventTime - threeFingerDownTime < THREE_FINGER_TAP_THRESHOLD) {
                            // This is a 3 finger tap to bring up the keyboard
                            toggleKeyboard();
                            return true;
                        } else if (currentEventTime - fourFingerDownTime < FOUR_FINGER_TAP_THRESHOLD) {
                            toggleFullKeyboard();
                            return true;
                        } else if (currentEventTime - fiveFingerDownTime < FIVE_FINGER_TAP_THRESHOLD) {
                            if(prefConfig.enableBackMenu) {
                                showGameMenu(null);
                            }
                            return true;
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                    context.cancelTouch();
                }
                else {
                    context.touchUpEvent(eventX, eventY, event.getEventTime());
                }

                for (TouchContext touchContext : inputContextMap) {
                    touchContext.setPointerCount(pointerCount - 1);
                }
                if (actionIndex == 0 && pointerCount > 1 && !context.isCancelled()) {
                    // The original secondary touch now becomes primary
                    int pointer1X = (int)event.getX(1);
                    int pointer1Y = (int)event.getY(1);
                    if (isTouchScreen) {
                        float[] normalizedCoords = getNormalizedCoordinates(streamContainer, pointer1X, pointer1Y);
                        pointer1X = (int)normalizedCoords[0];
                        pointer1Y = (int)normalizedCoords[1];
                    }
                    context.touchDownEvent(
                            pointer1X,
                            pointer1Y,
                            event.getEventTime(), false);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                for (TouchContext aTouchContext : inputContextMap) {
                    aTouchContext.cancelTouch();
                    aTouchContext.setPointerCount(0);
                }
                break;
            default:
                return false;
        }

        return true;
    }

    private boolean handleMultiTouchGesture(MotionEvent event, int eventAction, int pointerCount, View view) {

        if (eventAction == MotionEvent.ACTION_POINTER_DOWN) {
            if (pointerCount == 3) {
                threeFingerDownTime = event.getEventTime();
            } else if (pointerCount == 4) {
                threeFingerDownTime = 0;
                fourFingerDownTime = event.getEventTime();
            } else if (pointerCount == 5) {
                threeFingerDownTime = 0;
                fourFingerDownTime = 0;
                fiveFingerDownTime = event.getEventTime();
            }
        }

        switch (eventAction) {
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                long currentEventTime = event.getEventTime();
                if (pointerCount >= 5 && fiveFingerDownTime > 0 && currentEventTime - fiveFingerDownTime < FIVE_FINGER_TAP_THRESHOLD) {
                    if(prefConfig.enableBackMenu) {
                        showGameMenu(null);
                    }
                    fiveFingerDownTime = 0;
                    break;
                } else if (pointerCount == 4 && fourFingerDownTime > 0 && currentEventTime - fourFingerDownTime < FOUR_FINGER_TAP_THRESHOLD) {
                    toggleFullKeyboard();
                    fourFingerDownTime = 0;
                    break;
                } else if (pointerCount == 3 && threeFingerDownTime > 0 && currentEventTime - threeFingerDownTime < THREE_FINGER_TAP_THRESHOLD) {
                    toggleKeyboard();
                    threeFingerDownTime = 0;
                    break;
                }
                threeFingerDownTime = 0;
                fourFingerDownTime = 0;
                fiveFingerDownTime = 0;

                cancelStaleTouchState(event, view);
                return false;
            default:
                return false;
        }

        cancelStaleTouchState(event, view);
        return true;
    }

    private void cancelStaleTouchState(MotionEvent event, View view) {
        MotionEvent cancelEvent = MotionEvent.obtain(event);
        cancelEvent.setAction(MotionEvent.ACTION_CANCEL);
        view.dispatchTouchEvent(cancelEvent);
        cancelEvent.recycle();
        for (TouchContext aTouchContext : touchContextMap) {
            aTouchContext.cancelTouch();
            aTouchContext.setPointerCount(0);
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        // The stick and d-pad drive the controls while they are open, and reach nothing else.
        if (routeControlsMotion(event)) {
            return true;
        }
        return handleMotionEvent(null, event) || super.onGenericMotionEvent(event);

    }

    // Every surface is driven through GameMenu, so its page stack moves with it. A companion
    // panel that lost the menu some other way is still shut, so the pad is never left stuck.
    private void navControls(ControlsSurface.Nav nav) {
        if (gameMenuCallbacks == null || !gameMenuCallbacks.onNav(nav)) {
            CompanionDisplayManager.hideMenu();
        }
    }

    // A joystick's hat and left stick, to the controls while they are open. Returns whether it
    // was taken. The pad's sticks and triggers are still kept by ControllerHandler, unsent, so
    // the close can send whatever is held by then. Pointer input is left alone here: the side
    // panel's scrim takes the touches, and handleMotionEvent drops what reaches the stream.
    private boolean routeControlsMotion(MotionEvent event) {
        if (controlsInput == null
                || (event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return false;
        }
        boolean taken = controlsInput.onAxes(event.getAxisValue(MotionEvent.AXIS_HAT_X),
                event.getAxisValue(MotionEvent.AXIS_HAT_Y),
                event.getAxisValue(MotionEvent.AXIS_X),
                event.getAxisValue(MotionEvent.AXIS_Y));
        if (taken && controllerHandler != null) {
            controllerHandler.handleMotionEvent(event);
        }
        return taken;
    }

    // Interacting with the companion panel's display can hand the system's key focus to that
    // display, whose focused window is whatever app sits behind our non-focusable panel — the
    // gamepad then reaches neither the game nor the menu. Bringing our task back to the front
    // makes this display the focused one again, so the routing above sees the pad.
    private void reclaimGamepadFocus() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                am.moveTaskToFront(getTaskId(), 0);
            }
        } catch (Exception e) {
            LimeLog.warning("Unable to reclaim gamepad focus: " + e);
        }
    }

    private void updateMousePosition(View touchedView, MotionEvent event) {
        // X and Y are already relative to the provided view object
        float eventX, eventY;
        // For our StreamView itself, we can use the coordinates unmodified.

        if (touchedView == streamContainer) {
            eventX = event.getX(0);
            eventY = event.getY(0);
        } else {
            // For the containing background view, we must subtract the origin
            // of the StreamView to get video-relative coordinates.
            eventX = event.getX(0) - streamContainer.getX();
            eventY = event.getY(0) - streamContainer.getY();
        }

        if (event.getPointerCount() == 1 && event.getActionIndex() == 0 &&
                (event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER ||
                        event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS))
        {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_HOVER_ENTER:
                case MotionEvent.ACTION_HOVER_EXIT:
                case MotionEvent.ACTION_HOVER_MOVE:
                    if (event.getEventTime() - lastAbsTouchUpTime <= STYLUS_UP_DEAD_ZONE_DELAY &&
                            Math.sqrt(Math.pow(eventX - lastAbsTouchUpX, 2) + Math.pow(eventY - lastAbsTouchUpY, 2)) <= STYLUS_UP_DEAD_ZONE_RADIUS) {
                        // Enforce a small deadzone between touch up and hover or touch down to allow more precise double-clicking
                        return;
                    }
                    break;

                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    if (event.getEventTime() - lastAbsTouchDownTime <= STYLUS_DOWN_DEAD_ZONE_DELAY &&
                            Math.sqrt(Math.pow(eventX - lastAbsTouchDownX, 2) + Math.pow(eventY - lastAbsTouchDownY, 2)) <= STYLUS_DOWN_DEAD_ZONE_RADIUS) {
                        // Enforce a small deadzone between touch down and move or touch up to allow more precise double-clicking
                        return;
                    }
                    break;
            }
        }

        // We may get values slightly outside our view region on ACTION_HOVER_ENTER and ACTION_HOVER_EXIT.
        // Normalize these to the view size. We can't just drop them because we won't always get an event
        // right at the boundary of the view, so dropping them would result in our cursor never really
        // reaching the sides of the screen.
        eventX = Math.min(Math.max(eventX, 0), streamContainer.getWidth());
        eventY = Math.min(Math.max(eventY, 0), streamContainer.getHeight());

        conn.sendMousePosition((short)eventX, (short)eventY, (short) streamContainer.getWidth(), (short) streamContainer.getHeight());
    }

    @Override
    public boolean onGenericMotion(View view, MotionEvent event) {
        return handleMotionEvent(view, event);
    }

    /**
     * Watches every touch for the swipe in from the right edge ({@link EdgeSwipe}), ahead of the
     * views: the stream gets each event as before, and loses only a gesture that has already
     * become the swipe, which it sees end in a cancel.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (edgeSwipe != null) {
            int action = ev.getActionMasked();
            boolean armed = action == MotionEvent.ACTION_DOWN && isEdgeSwipeArmed(ev.getX(), ev.getY());
            switch (edgeSwipe.onTouch(action, ev.getX(), ev.getY(),
                    getWindow().getDecorView().getWidth(), armed)) {
                case CLAIM:
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    showGameMenu(null);
                    return true;
                case SWALLOW:
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    /**
     * The edge opens the side panel when the handle is offered (see updateControlsHandle) and the
     * panel is closed. A touch on the handle is left to it: it opens the panel itself. Not while
     * the on-screen controller is up: its right-hand buttons (RT, B) sit in the edge's band, and
     * a press sliding off one inwards would open the panel instead.
     */
    private boolean isEdgeSwipeArmed(float x, float y) {
        if (controlsHandle == null || controlsHandle.getVisibility() != View.VISIBLE
                || (controlsPanel != null && controlsPanel.isOpen())
                || isVirtualControllerShown()) {
            return false;
        }
        int[] at = new int[2];
        controlsHandle.getLocationInWindow(at);
        return !(x >= at[0] && x < at[0] + controlsHandle.getWidth()
                && y >= at[1] && y < at[1] + controlsHandle.getHeight());
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouch(View view, MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            // Tell the OS not to buffer input events for us
            //
            // NB: This is still needed even when we call the newer requestUnbufferedDispatch()!
            view.requestUnbufferedDispatch(event);
        }

        return handleMotionEvent(view, event);
    }

    @Override
    public void stageStarting(final String stage) {
        runOnUiThread(() -> {
            if (launchCurtain == null) {
                // The first stage is the start of the launch: the curtain's 60 s count from here
                launchCurtain = new LaunchCurtainController(SystemClock.uptimeMillis());
            }
            if (connectionOverlay != null) {
                connectionOverlay.onStage(stage);
            }
        });
    }

    @Override
    public void stageComplete(String stage) {
    }

    // --- Auto-reconnect (opt-in: prefConfig.autoReconnect) ---
    //
    // While streaming, a watchdog polls how long the control stream has heard nothing from the
    // host, and says so on screen once the network goes quiet. If the connection then dies of that
    // drop (ReconnectPolicy.isNetworkDrop), the stream screen stays: the dead connection is stopped
    // with its decoder parked (DecoderParking), so the last frame stays on screen, and the same
    // NvConnection is started again as a reconnect attempt, which only ever /resumes the game still
    // running on the host. Attempts back off, or start at once when Android reports a network,
    // until one gets through or the reconnect window runs out. Then the usual "connection
    // terminated" dialog takes over.

    private static final int SILENCE_WATCHDOG_PERIOD_MS = 500;
    private static final int RECONNECT_TICK_MS = 1000;

    private long silenceStartMs;        // elapsedRealtime() when the control stream went quiet, 0 = not quiet
    private long networkLostAtMs;       // elapsedRealtime() when Android last lost the network, 0 = never
    private boolean reconnecting;       // a reconnect is under way
    private boolean deadConnectionStopped; // the connection that dropped has been stopped; attempts may start
    // An attempt's NvConnection.start() has not reported back yet. Read on the connection thread.
    private volatile boolean reconnectAttemptInFlight;
    private int reconnectAttempt;       // attempts made in this reconnect
    private int reconnectCause;         // the termination code that started it
    private long outageStartMs;         // when the connection was lost (see ReconnectPolicy.outageStartMs)
    private long lastReconnectedAtMs;   // when a reconnect last brought the stream back, 0 = never
    private DecoderParking decoderParking;
    private boolean reconnectStatusShown;
    private ConnectivityManager.NetworkCallback reconnectNetworkCallback;
    // Client roaming's own network callback, while a stream that negotiated roaming runs. It does not
    // replace the reconnect callback above: reconnecting stays the safety net when a move fails.
    private RoamingNetworkWatch roamingWatch;
    private final Random reconnectRandom = new Random();

    private final Runnable silenceWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!connected) {
                return;
            }
            checkControlStreamSilence();
            timerHandler.postDelayed(this, SILENCE_WATCHDOG_PERIOD_MS);
        }
    };

    private void checkControlStreamSilence() {
        int silenceMs = MoonBridge.getControlStreamSilenceMs();
        long now = SystemClock.elapsedRealtime();
        if (silenceMs >= ReconnectPolicy.SILENCE_THRESHOLD_MS) {
            if (silenceStartMs == 0) {
                silenceStartMs = now - silenceMs;
                LimeLog.info("Reconnect: no word from the host for " + silenceMs + " ms");
            }
            showReconnectStatus(getString(R.string.reconnect_waiting_msg, (int) ((now - silenceStartMs) / 1000)));
        }
        else if (silenceMs >= 0 && silenceStartMs != 0) {
            LimeLog.info("Reconnect: the host is back after " + (now - silenceStartMs) + " ms of silence");
            silenceStartMs = 0;
            hideReconnectStatus();
        }
    }

    // The reconnect status takes the HUD's line over, shown even with the numbers switched off;
    // the numbers (or nothing) come back when it goes. PiP still hides it, like the rest.
    private void showReconnectStatus(String text) {
        reconnectStatusShown = true;
        streamHud.setStatus(text);
    }

    private void hideReconnectStatus() {
        if (!reconnectStatusShown) {
            return;
        }
        reconnectStatusShown = false;
        streamHud.setStatus(null);
    }

    // Android's view of the network: a loss explains a socket error that comes with it, and a
    // network coming back during a reconnect is the moment to try again
    private void startNetworkWatch() {
        if (reconnectNetworkCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        ConnectivityManager connMgr = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        reconnectNetworkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                runOnUiThread(() -> {
                    if (reconnecting && deadConnectionStopped && !reconnectAttemptInFlight) {
                        LimeLog.info("Reconnect: a network is available, trying now");
                        timerHandler.removeCallbacks(reconnectAttemptRunnable);
                        timerHandler.post(reconnectAttemptRunnable);
                    }
                });
            }

            @Override
            public void onLost(Network network) {
                runOnUiThread(() -> {
                    LimeLog.info("Reconnect: Android lost the network");
                    networkLostAtMs = SystemClock.elapsedRealtime();
                });
            }
        };
        try {
            connMgr.registerDefaultNetworkCallback(reconnectNetworkCallback);
        } catch (RuntimeException e) {
            LimeLog.warning("Reconnect: cannot follow the network: " + e);
            reconnectNetworkCallback = null;
        }
    }

    // Only once the host has announced roaming and the setting is on (see LiIsClientRoamingNegotiated)
    private void startRoamingWatch() {
        stopRoamingWatch();
        if (prefConfig.clientRoaming && MoonBridge.isClientRoamingNegotiated()) {
            roamingWatch = RoamingNetworkWatch.start(this);
        }
    }

    private void stopRoamingWatch() {
        if (roamingWatch != null) {
            roamingWatch.stop();
            roamingWatch = null;
        }
    }

    private void stopNetworkWatch() {
        stopRoamingWatch();
        if (reconnectNetworkCallback == null) {
            return;
        }
        ConnectivityManager connMgr = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        try {
            connMgr.unregisterNetworkCallback(reconnectNetworkCallback);
        } catch (RuntimeException e) {
            // Already gone
        }
        reconnectNetworkCallback = null;
    }

    // UI thread, first thing when a live stream ends. Returns true when the end is a network drop
    // that a reconnect now takes care of, so the caller leaves the stream screen as it is.
    private boolean maybeStartReconnect(int errorCode) {
        if (!prefConfig.autoReconnect || !connected || reconnecting || displayedFailureDialog || isFinishing()) {
            return false;
        }

        long now = SystemClock.elapsedRealtime();
        boolean networkTrouble = ReconnectPolicy.hadNetworkTrouble(silenceStartMs, networkLostAtMs, now);
        if (!ReconnectPolicy.isNetworkDrop(errorCode, networkTrouble)) {
            LimeLog.info("Reconnect: not a network drop (error " + errorCode + ", network trouble: " + networkTrouble + ")");
            return false;
        }

        long outageStart = ReconnectPolicy.outageStartMs(now, lastReconnectedAtMs, outageStartMs);
        if (!ReconnectPolicy.withinWindow(now - outageStart, prefConfig.reconnectWindowSeconds)) {
            LimeLog.info("Reconnect: the network keeps dropping, not trying again");
            return false;
        }

        Surface surface = streamContainer.getSurface();
        if (surface == null || !surface.isValid()) {
            return false;
        }

        LimeLog.info("Reconnect: connection lost (error " + errorCode + "), reconnecting");
        beginReconnect(errorCode, outageStart, now);
        return true;
    }

    // UI thread: the stream is stopped, with its decoder parked and the last frame left on screen,
    // and started again, attempt after attempt. The same for a network drop and for a change of
    // resolution that could not be made in place (the size to come back at is then pending).
    private void beginReconnect(int errorCode, long outageStart, long now) {
        reconnecting = true;
        deadConnectionStopped = false;
        reconnectAttempt = 0;
        reconnectCause = errorCode;
        outageStartMs = outageStart;
        connected = false;
        updatePipAutoEnter();
        timerHandler.removeCallbacks(silenceWatchdog);
        silenceStartMs = 0;
        showReconnectStatus(reconnectStatusText(now - outageStartMs));
        timerHandler.post(reconnectTick);

        // The host session is gone, so no bitrate request can reach it, and the session a
        // reconnect brings back starts at the configured bitrate again. The live bitrate starts
        // over with it in connectionStarted(), feeding on the new attempt's decoder renderer.
        stopLiveBitrate();
        // Nor will the dead connection send the report that takes down a keyboard the host
        // raised. The host reports a focused field again when the stream comes back.
        dismissHostTextFocus();

        // The dead connection's decoder cleanup parks the codec instead of releasing it, so the
        // last frame stays on screen and the next connection carries on with it
        if (decoderParking == null) {
            decoderParking = new DecoderParking();
        }
        decoderParking.open();
        decoderRenderer.setDecoderParking(decoderParking);

        // Stop the dead connection off the UI thread, as stopConnection() does, then try again
        new Thread() {
            public void run() {
                conn.stop();
                runOnUiThread(() -> {
                    deadConnectionStopped = true;
                    scheduleReconnectAttempt();
                });
            }
        }.start();
    }

    private String reconnectStatusText(long elapsedMs) {
        return getString(pendingReconnectWidth > 0 ? R.string.reconnect_resolution_msg
                : R.string.reconnect_reconnecting_msg, (int) (elapsedMs / 1000));
    }

    private void scheduleReconnectAttempt() {
        if (!reconnecting) {
            return;
        }
        long delay = ReconnectPolicy.retryDelayMs(reconnectAttempt + 1, reconnectRandom.nextDouble());
        timerHandler.removeCallbacks(reconnectAttemptRunnable);
        timerHandler.postDelayed(reconnectAttemptRunnable, delay);
    }

    // One attempt: a fresh decoder renderer on the same surface (it takes the parked codec), and
    // the same NvConnection started again
    private final Runnable reconnectAttemptRunnable = new Runnable() {
        @Override
        public void run() {
            if (!reconnecting || !deadConnectionStopped || reconnectAttemptInFlight) {
                return;
            }
            Surface surface = streamContainer.getSurface();
            if (surface == null || !surface.isValid()) {
                giveUpReconnect(0);
                return;
            }

            reconnectAttempt++;
            reconnectAttemptInFlight = true;
            LimeLog.info("Reconnect: attempt " + reconnectAttempt + " after " +
                    (SystemClock.elapsedRealtime() - outageStartMs) + " ms");

            decoderRenderer = createDecoderRenderer();
            decoderRenderer.setRenderTarget(surface,
                    streamContainer.getSurfaceView().getWidth(), streamContainer.getSurfaceView().getHeight());
            awaitReconnectedPicture(decoderRenderer);
            decoderRenderer.setDecoderParking(decoderParking);
            conn.setReconnectAttempt(true);
            conn.start(new AndroidAudioRenderer(Game.this, prefConfig.playHostAudio),
                    decoderRenderer, Game.this);
        }
    };

    // The countdown on screen, and the end of the reconnect window
    private final Runnable reconnectTick = new Runnable() {
        @Override
        public void run() {
            if (!reconnecting) {
                return;
            }
            long elapsed = SystemClock.elapsedRealtime() - outageStartMs;
            if (!ReconnectPolicy.withinWindow(elapsed, prefConfig.reconnectWindowSeconds)) {
                giveUpReconnect(0);
                return;
            }
            showReconnectStatus(reconnectStatusText(elapsed));
            timerHandler.postDelayed(this, RECONNECT_TICK_MS);
        }
    };

    // UI thread: an attempt failed before the stream came back
    private void onReconnectAttemptFailed(int errorCode) {
        reconnectAttemptInFlight = false;
        if (!reconnecting) {
            // An attempt that outlived its reconnect; NvConnection has already let go of the core
            return;
        }
        if (ReconnectPolicy.isAttemptFailureFinal(errorCode)) {
            giveUpReconnect(errorCode);
            return;
        }
        scheduleReconnectAttempt();
    }

    // UI thread: an attempt brought the stream back
    private void finishReconnect() {
        long now = SystemClock.elapsedRealtime();
        LimeLog.info("Reconnect: the stream is back after " + reconnectAttempt + " attempt(s) and " +
                (now - outageStartMs) + " ms");
        lastReconnectedAtMs = now;
        endReconnect();
        // A "poor connection" warning belonged to the dead connection. The new one starts out
        // okay and only reports a change, so it would never take that warning down.
        streamHud.setPoorConnection(false);
        hideReconnectStatus();

        // The host is running a new session that has never seen our controllers
        controllerHandler.reannounceControllers();

        // A reconnect that changed the resolution: the new picture lifts the card and sets the
        // view; if it never shows (a decoder that cannot say), this does, a moment from now
        if (pendingReconnectWidth > 0) {
            resolutionHandler.postDelayed(this::onResolutionReconnectSettled, RESOLUTION_SETTLE_MS);
        }
    }

    // UI thread: the reconnect ends, whichever way. An attempt still running is told to give up,
    // and dealt with where it reports (stageFailed, or connectionStarted if it got too far to
    // stop): stopping it from here could release the connection semaphore before it has taken it.
    private void endReconnect() {
        reconnecting = false;
        timerHandler.removeCallbacks(reconnectAttemptRunnable);
        timerHandler.removeCallbacks(reconnectTick);
        if (reconnectAttemptInFlight) {
            // Cancel its /resume and keep it from connecting, so it cannot get in the way of a
            // stream started right after this one
            conn.abortStart();
        }
        // From now on the decoder is released the usual way, and so is anything still parked
        decoderRenderer.setDecoderParking(null);
        decoderParking.close("the reconnect ended");
    }

    // UI thread: the window ran out, or the host made clear the session cannot come back.
    // finalAttemptError is the error of the attempt that showed it, or 0.
    private void giveUpReconnect(int finalAttemptError) {
        LimeLog.info("Reconnect: giving up after " + reconnectAttempt + " attempt(s)" +
                (finalAttemptError != 0 ? " (error " + finalAttemptError + ")" : ""));
        endReconnect();
        hideReconnectStatus();
        forgetResolutionChange();
        UiHelper.notifyStreamEnded(this);

        String reason;
        if (finalAttemptError == NvConnection.RESUME_ERROR_NO_SESSION) {
            reason = getString(R.string.reconnect_failed_no_session_msg);
        }
        else if (finalAttemptError != 0) {
            reason = getString(R.string.reconnect_failed_refused_msg, finalAttemptError);
        }
        else {
            reason = getString(R.string.reconnect_failed_msg, prefConfig.reconnectWindowSeconds);
        }
        showConnectionEnd(reconnectCause, 0, MoonBridge.ML_TEST_RESULT_INCONCLUSIVE, reason);
    }

    // UI thread, from stopConnection(): the user left, or the stream screen went away, while
    // reconnecting
    private boolean cancelReconnect() {
        if (!reconnecting) {
            return false;
        }
        LimeLog.info("Reconnect: cancelled after " + reconnectAttempt + " attempt(s)");
        endReconnect();
        hideReconnectStatus();
        forgetResolutionChange();
        return true;
    }

    // Experimental: on Android TV, an HDR stream ends in stages (stop the connection and release
    // the decoder, hide the video output, let the display settle, give the display mode back,
    // settle again, then finish) so the HDR to SDR switch and the mode revert never overlap and
    // wedge the TV's HDMI link. Everything else finishes at once, as always. See StagedStreamExit.
    private final StagedStreamExit stagedExit = new StagedStreamExit();
    private final Handler exitHandler = new Handler(Looper.getMainLooper());
    private final Runnable stagedExitRunnable = this::stagedExitTick;
    private DisplayManager.DisplayListener exitDisplayListener;
    private volatile Thread connectionStopThread;
    private volatile boolean hdrOutputActive;
    private Surface videoSurface;
    // True from the first finish() of a staged exit on; isFinishing() reports it so every
    // "is this stream ending" check in this class holds while the exit is staged.
    private volatile boolean exiting;
    private boolean exitFinished;

    @Override
    public boolean isFinishing() {
        return exiting || super.isFinishing();
    }

    @Override
    public void finish() {
        if (exitFinished) {
            super.finish();
        } else if (exiting) {
            LimeLog.info("Exit: already in progress, ignoring finish()");
        } else if (stagedExitApplies()) {
            beginStagedExit();
        } else {
            exitFinished = true;
            super.finish();
        }
    }

    private boolean stagedExitApplies() {
        boolean tv = getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEVISION) ||
                getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
        return !isDestroyed() && attemptedConnection && !isOnExternalDisplay() &&
                StagedStreamExit.applies(tv, hdrOutputActive);
    }

    private void beginStagedExit() {
        if (!stagedExit.begin(SystemClock.uptimeMillis())) {
            return;
        }
        exiting = true;
        LimeLog.info("Exit: staged (Android TV, HDR stream, Experimental)");
        setInputGrabState(false);
        startExitDisplayWatch();
        LimeLog.info("Exit: stopping the connection and releasing the decoder");
        stopConnection();
        exitHandler.post(stagedExitRunnable);
    }

    private void startExitDisplayWatch() {
        DisplayManager displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        exitDisplayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
                stagedExit.onDisplayChanged(SystemClock.uptimeMillis());
            }

            @Override
            public void onDisplayRemoved(int displayId) {
                stagedExit.onDisplayChanged(SystemClock.uptimeMillis());
            }

            @Override
            public void onDisplayChanged(int displayId) {
                stagedExit.onDisplayChanged(SystemClock.uptimeMillis());
            }
        };
        displayManager.registerDisplayListener(exitDisplayListener, exitHandler);
    }

    private void endExitDisplayWatch() {
        if (exitDisplayListener != null) {
            ((DisplayManager) getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(exitDisplayListener);
            exitDisplayListener = null;
        }
    }

    private void stagedExitTick() {
        if (exitFinished || isDestroyed()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        Thread stopping = connectionStopThread;
        if (stopping == null || !stopping.isAlive()) {
            stagedExit.onStopFinished();
        }
        switch (stagedExit.poll(now)) {
            case RELEASE_OUTPUT:
                LimeLog.info(stagedExit.stopTimedOut() ?
                        "Exit: connection stop still running after " + StagedStreamExit.STOP_TIMEOUT_MS +
                                " ms, releasing the video output anyway" :
                        "Exit: decoder released, releasing the video output");
                releaseVideoOutput();
                break;
            case RESTORE_DISPLAY_MODE:
                LimeLog.info("Exit: display settled, restoring the display mode");
                restoreDisplayMode();
                break;
            case FINISH:
                LimeLog.info("Exit: display settled, finishing");
                exitFinished = true;
                endExitDisplayWatch();
                super.finish();
                return;
            default:
                break;
        }
        exitHandler.postDelayed(stagedExitRunnable, StagedStreamExit.POLL_MS);
    }

    // Tears the video surface down, which ends the HDR output. The stop thread has released the
    // decoder by now (or timed out; the surface callbacks then stop it as they always do).
    private void releaseVideoOutput() {
        if (streamContainer != null) {
            streamContainer.setVisibility(View.GONE);
        }
    }

    // Gives back what prepareDisplayForRendering() and the frame-rate vote asked of the display,
    // instead of leaving it to the window going away at the same time as something else.
    private void restoreDisplayMode() {
        try {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.preferredDisplayModeId = 0;
            attributes.preferredRefreshRate = 0;
            getWindow().setAttributes(attributes);
            Surface surface = videoSurface;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surface != null && surface.isValid()) {
                surface.setFrameRate(0, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        } catch (RuntimeException e) {
            LimeLog.warning("Exit: could not restore the display mode: " + e);
        }
    }

    private void stopConnection() {
        // Leaving ends a reconnect too. Between attempts no connection is held, so then only the
        // rest of the teardown runs.
        // A change of resolution under way ends with the stream
        forgetResolutionChange();
        final boolean wasReconnecting = cancelReconnect();
        timerHandler.removeCallbacks(silenceWatchdog);
        stopNetworkWatch();

        if (connecting || connected || wasReconnecting) {
            final boolean holdsConnection = connecting || connected;
            connecting = connected = false;
            updatePipAutoEnter();

            // Saves the rate measured over the stream, for the next one
            if (refreshTracker != null) {
                refreshTracker.stop();
                refreshTracker = null;
            }

            controllerHandler.stop();

            // The host is about to drop the session; a bitrate change now would only fail.
            stopLiveBitrate();

            dismissHostTextFocus();

            // Update GameManager state to indicate we're no longer in game
            UiHelper.notifyStreamEnded(this);

            // Stop may take a few hundred ms to do some network I/O to tell
            // the server we're going away and clean up. Let it run in a separate
            // thread to keep things smooth for the UI. Inside moonlight-common,
            // we prevent another thread from starting a connection before and
            // during the process of stopping this one.
            final boolean quitLaunch = quitLaunchOnStop;
            final NvConnection stopping = conn;
            final Context appContext = getApplicationContext();
            final String stoppingName = appName;
            Thread stopThread = new Thread() {
                public void run() {
                    if (holdsConnection) {
                        conn.stop();
                    }
                    // Not tied to the activity, which is finishing: the thread runs on its own,
                    // through a wait for a /launch still on its way.
                    if (quitLaunch) {
                        quitCancelledLaunch(stopping, appContext, stoppingName);
                    }
                    if (httpConn != null && quitOnStop) {
                        try {
                            sleep(1000);
                            httpConn.quitApp();
                            Game.this.runOnUiThread(() -> Toast.makeText(Game.this, Game.this.getResources().getString(R.string.applist_quit_success) + " " + appName, Toast.LENGTH_LONG).show());
                        } catch (Exception e) {
                            Game.this.runOnUiThread(() -> Toast.makeText(Game.this, e.getMessage(), Toast.LENGTH_LONG).show());
                        }
                    }
                }
            };
            connectionStopThread = stopThread;
            stopThread.start();
            // Nothing waits for it on the UI thread. A stop stuck for good (a decoder hung inside
            // MediaCodec) keeps the next stream from starting, so it says where it is stuck.
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                String stuck = stuckStopReport(stopThread);
                if (stuck != null) LimeLog.severe(stuck);
            }, STOP_REPORT_MS);
        }
    }

    // How long a stream's stop may run before it is reported as stuck.
    static final long STOP_REPORT_MS = 10_000;

    /** Where a stop still running is stuck, or null once it has ended. */
    static String stuckStopReport(Thread stopping) {
        if (!stopping.isAlive()) return null;
        StringBuilder report = new StringBuilder("Stream stop still running after " + STOP_REPORT_MS / 1000 + " s:");
        for (StackTraceElement frame : stopping.getStackTrace()) report.append("\n  at ").append(frame);
        return report.toString();
    }

    @Override
    public boolean stageFailed(final String stage, final int portFlags, final int errorCode) {
        // A failed reconnect attempt is not the end: no port test, no dialog, just the next try
        if (reconnectAttemptInFlight) {
            LimeLog.info("Reconnect: attempt " + reconnectAttempt + " failed at " + stage + " (error " + errorCode + ")");
            runOnUiThread(() -> onReconnectAttemptFailed(errorCode));
            return false;
        }

        // Perform a connection test if the failure could be due to a blocked port
        // This does network I/O, so don't do it on the main thread.
        final int portTestResult = MoonBridge.testClientConnectivity(ServerHelper.CONNECTION_TEST_SERVER, 443, portFlags);

        if (errorCode == 0 && portFlags != 0 && (portTestResult == MoonBridge.ML_TEST_RESULT_INCONCLUSIVE || portTestResult == 0)) {
            runOnUiThread(() -> {
                if (connectionOverlay != null) {
                    connectionOverlay.onStage(null);
                }
            });
            return true;
        }

        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (connectionOverlay != null) {
                    connectionOverlay.dismiss();
                    connectionOverlay = null;
                }

                // A benchmark run reports the failure and lets the benchmark carry on
                if (benchmarkRun != null && !benchmarkRun.isDone() && !displayedFailureDialog) {
                    displayedFailureDialog = true;
                    benchmarkRun.fail(Game.this, BenchmarkSettings.fromPreferences(prefConfig),
                            "Starting " + stage + " failed: error " + errorCode + ".");
                    finish();
                    return;
                }

                if (!displayedFailureDialog) {
                    displayedFailureDialog = true;
                    LimeLog.severe(stage + " failed: " + errorCode);

                    // If video initialization failed and the surface is still valid, display extra information for the user
                    Surface currentSurface = streamContainer.getSurface();
                    if (stage.contains("video") && currentSurface != null && currentSurface.isValid()) {
                        Toast.makeText(Game.this, getResources().getText(R.string.video_decoder_init_failed), Toast.LENGTH_LONG).show();
                    }

                    String dialogText = getResources().getString(R.string.conn_error_msg) + " " + stage +" (error "+errorCode+")";

                    switch (errorCode) {
                        case 403: {
                            dialogText += "\n\n" + getResources().getString(R.string.error_msg_permission_denied) + " (" + getResources().getString(R.string.permission_launch_app) + ")";
                            break;
                        }
                        case -408: {
                            dialogText += "\n\n" + getResources().getString(R.string.error_msg_timeout);
                            break;
                        }
                        default: {
                            // do nothing
                        }
                    }

                    if (portFlags != 0) {
                        dialogText += "\n\n" + getResources().getString(R.string.check_ports_msg) + "\n" +
                                MoonBridge.stringifyPortFlags(portFlags, "\n");
                    }

                    if (portTestResult != MoonBridge.ML_TEST_RESULT_INCONCLUSIVE && portTestResult != 0)  {
                        dialogText += "\n\n" + getResources().getString(R.string.nettest_text_blocked);
                    }

                    Dialog.displayDialog(Game.this, getResources().getString(R.string.conn_error_title), dialogText, true);
                    finishSecondScreen();
                }
            }
        });

        return false;
    }

    private void finishSecondScreen() {
        // Otherwise screen stays connected but not working with no way of quitting it
        if (prefConfig.enableFullExDisplay) {
            Handler h = new Handler();
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            }, 2000);
        }
    }

    @Override
    public void connectionTerminated(final int errorCode) {
        // Perform a connection test if the failure could be due to a blocked port
        // This does network I/O, so don't do it on the main thread.
        final int portFlags = MoonBridge.getPortFlagsFromTerminationErrorCode(errorCode);
        // A decoder failure on this device says nothing about the network
        final int portTestResult = errorCode == MoonBridge.CLIENT_ERROR_DECODER ?
                MoonBridge.ML_TEST_RESULT_INCONCLUSIVE :
                MoonBridge.testClientConnectivity(ServerHelper.CONNECTION_TEST_SERVER,443, portFlags);

        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // The end of the connection a change of resolution has replaced, or is about to
                // replace by a reconnect at the new size, is not the stream's end
                if (pendingReconnectWidth > 0 && reconnecting) {
                    LimeLog.info("Ignoring the end of the connection being replaced: " + errorCode);
                    return;
                }
                if (resolutionSwitch != null && resolutionSwitch.onConnectionTerminated()) {
                    return;
                }

                // A network drop with auto-reconnect on keeps the stream screen as it is, and a
                // held launch curtain does not outlive the connection it covered
                abandonLaunchCurtain();
                if (maybeStartReconnect(errorCode)) {
                    return;
                }

                showConnectionEnd(errorCode, portFlags, portTestResult, null);
            }
        });
    }

    // UI thread: the stream is over. reconnectFailure, when not null, says why a reconnect could
    // not bring it back.
    private void showConnectionEnd(int errorCode, int portFlags, int portTestResult, String reconnectFailure) {
        // Let the display go to sleep now
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Stop processing controller input
        controllerHandler.stop();
        timerHandler.removeCallbacksAndMessages(null);

        // The "network lost" status must not stay frozen behind the dialog
        silenceStartMs = 0;
        hideReconnectStatus();

        // Ungrab input
        setInputGrabState(false);

        // A stream that ends takes a held launch curtain with it, whichever way on from here
        abandonLaunchCurtain();

        // If the stream dropped before it ever went live, the scene is still up.
        if (connectionOverlay != null) {
            connectionOverlay.dismiss();
            connectionOverlay = null;
        }

        // A benchmark run reports the failure and lets the benchmark carry on
        if (benchmarkRun != null && !benchmarkRun.isDone() && !displayedFailureDialog) {
            displayedFailureDialog = true;
            stopConnection();
            benchmarkRun.fail(this, BenchmarkSettings.fromPreferences(prefConfig),
                    "The connection ended (error " + errorCode + ").");
            finish();
            return;
        }

        if (!displayedFailureDialog) {
            displayedFailureDialog = true;
            LimeLog.severe("Connection terminated: " + errorCode);
            stopConnection();

            // Display the error dialog if it was an unexpected termination.
            // Otherwise, just finish the activity immediately.
            if (errorCode != MoonBridge.ML_ERROR_GRACEFUL_TERMINATION) {
                String message;

                if (portTestResult != MoonBridge.ML_TEST_RESULT_INCONCLUSIVE && portTestResult != 0) {
                    // If we got a blocked result, that supersedes any other error message
                    message = getResources().getString(R.string.nettest_text_blocked);
                }
                else {
                    switch (errorCode) {
                        case MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC:
                            message = getResources().getString(R.string.no_video_received_error);
                            break;

                        case MoonBridge.ML_ERROR_NO_VIDEO_FRAME:
                            message = getResources().getString(R.string.no_frame_received_error);
                            break;

                        case MoonBridge.ML_ERROR_UNEXPECTED_EARLY_TERMINATION:
                        case MoonBridge.ML_ERROR_PROTECTED_CONTENT:
                            message = getResources().getString(R.string.early_termination_error);
                            break;

                        case MoonBridge.ML_ERROR_FRAME_CONVERSION:
                            message = getResources().getString(R.string.frame_conversion_error);
                            break;

                        case MoonBridge.CLIENT_ERROR_DECODER: {
                            String reason = decoderRenderer != null ? decoderRenderer.getDecoderFailure() : null;
                            message = getResources().getString(R.string.decoder_failed,
                                    reason != null ? reason : getResources().getString(R.string.decoder_failure_unknown));
                            break;
                        }

                        default:
                            String errorCodeString;
                            // We'll assume large errors are hex values
                            if (Math.abs(errorCode) > 1000) {
                                errorCodeString = Integer.toHexString(errorCode);
                            }
                            else {
                                errorCodeString = Integer.toString(errorCode);
                            }
                            message = getResources().getString(R.string.conn_terminated_msg) + "\n\n" +
                                    getResources().getString(R.string.error_code_prefix) + " " + errorCodeString;
                            break;
                    }
                }

                if (portFlags != 0) {
                    message += "\n\n" + getResources().getString(R.string.check_ports_msg) + "\n" +
                            MoonBridge.stringifyPortFlags(portFlags, "\n");
                }

                if (reconnectFailure != null) {
                    message = reconnectFailure + "\n\n" + message;
                }

                Dialog.displayDialog(Game.this, getResources().getString(R.string.conn_terminated_title),
                        message, true);
            }
            else {
                finish();
            }
        }
    }

    @Override
    public void connectionStatusUpdate(final int connectionStatus) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (prefConfig.disableWarnings) {
                    return;
                }

                // No text of its own any more: the host's verdict holds the HUD's dot at amber
                // or worse until it says the link is okay again. The dot keeps the flag under a
                // reconnect status too, so it is right again the moment the status goes.
                if (connectionStatus == MoonBridge.CONN_STATUS_POOR) {
                    streamHud.setPoorConnection(true);
                }
                else if (connectionStatus == MoonBridge.CONN_STATUS_OKAY) {
                    streamHud.setPoorConnection(false);
                }
            }
        });
    }

    @Override
    public void connectionStarted() {
        // A reconnect attempt that got through, as opposed to the first start of the stream
        final boolean reconnected = reconnectAttemptInFlight;

        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (reconnected) {
                    reconnectAttemptInFlight = false;
                    if (!reconnecting) {
                        // The reconnect ended (given up, or the user left) while this attempt
                        // was still on its way: nobody wants the stream now
                        LimeLog.info("Reconnect: a late attempt connected after the reconnect ended, stopping it");
                        new Thread() {
                            public void run() {
                                conn.stop();
                            }
                        }.start();
                        return;
                    }
                    finishReconnect();
                }

                if (isFinishing()) {
                    // The launch was cancelled while this start was on its way: onStop stops the
                    // connection, and nothing of the stream should show (or reach the panel) first.
                    LimeLog.info("Connected after the launch was cancelled, leaving it to onStop");
                    return;
                }

                // The launch curtain keeps the scene over the stream, which runs underneath, until the
                // host says the game's window is in front. Only for the launch that asked for it and
                // a host that offered it; any other start shows the stream at once, as it always did.
                final boolean holdCurtain = !reconnected && connectionOverlay != null
                        && beginLaunchCurtain();
                if (connectionOverlay != null && !holdCurtain) {
                    connectionOverlay.onConnected();
                    connectionOverlay = null;
                }

                connected = true;
                connecting = false;

                // The activity state could have changed before our runnable was scheduled
                if (isFinishing() || isDestroyed()) {
                    return;
                }

                updatePipAutoEnter();

                if (refreshTracker == null && streamRefreshDisplay != null) {
                    refreshTracker = DisplayRefreshTracker.start(Game.this, streamRefreshDisplay);
                }

                // Report attached gamepads to the host now instead of on their first input
                controllerHandler.announceAttachedControllers();

                // A renderer that could not draw Frame Warp declined while it was set up, before the request
                // went out: the host is told to stop now
                MoonBridge.frameWarpStreamStarted();

                if (benchmarkRun != null) {
                    benchmarkRun.start(timerHandler, () -> decoderRenderer.snapshotBenchmarkStats(), Game.this::completeBenchmarkRun);
                }

                // A text field the host reported while the stream was still starting
                if (textFocusKeyboard != null && TextFocusKeyboard.isTextField(pendingTextFocus)) {
                    applyTextFocusInputType(pendingTextFocus);
                    textFocusKeyboard.onFocus(pendingTextFocus);
                }
                pendingTextFocus = TextFocusKeyboard.FOCUS_NONE;

                // Hide the mouse cursor now after a short delay.
                // Doing it before dismissing the spinner seems to be undone
                // when the spinner gets displayed. On Android Q, even now
                // is too early to capture. We will delay a second to allow
                // the spinner to dismiss before capturing.
                // (Under the launch curtain, when it lifts.)
                if (!holdCurtain) {
                    timerHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            setInputGrabState(true);
                        }
                    }, 500);
                }

                // Keep the display on
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

                // Update GameManager state to indicate we're in game
                UiHelper.notifyStreamConnected(Game.this);

                // Sync local clipboard to host
                handleFocusChange(true);

                // Ensure overlay toggle button visibility is properly set
                setupOverlayToggleButton();

                hideSystemUi(1000);

                if (prefConfig.preventPacketLoss) {
                    timerHandler.postDelayed(backgroundPing, 1000);
                }

                // The companion panel keeps showing "launching" under the launch curtain
                if (!holdCurtain) {
                    enterCompanionStreaming();
                }

                startTelemetry();

                startAchievementWatcher();

                startLiveBitrate();

                startRoamingWatch();

                if (prefConfig.autoReconnect) {
                    // Watch for the network going quiet, and follow Android's view of it
                    silenceStartMs = 0;
                    timerHandler.removeCallbacks(silenceWatchdog);
                    timerHandler.postDelayed(silenceWatchdog, SILENCE_WATCHDOG_PERIOD_MS);
                    startNetworkWatch();
                }

                // Open this game's companion app on the second screen, if one was assigned. A
                // reconnect brings back the same stream, so it is already open.
                if (!reconnected && !holdCurtain) {
                    maybeAutoLaunchCompanionApp();
                }
            }
        });

        if (reconnected) {
            // The USB driver is still running and the shortcut was reported when the stream began
            return;
        }

        if (prefConfig.usbDriver) {
            // Start the USB driver
            bindService(new Intent(this, UsbDriverService.class),
                    usbDriverServiceConnection, Service.BIND_AUTO_CREATE);
        }

        // Report this shortcut being used (off the main thread to prevent ANRs)
        ComputerDetails computer = new ComputerDetails();
        computer.name = pcName;
        computer.uuid = Game.this.getIntent().getStringExtra(EXTRA_PC_UUID);
        ShortcutHelper shortcutHelper = new ShortcutHelper(this);
        shortcutHelper.reportComputerShortcutUsed(computer);
        if (appName != null) {
            // This may be null if launched from the "Resume Session" PC context menu item
            shortcutHelper.reportGameLaunched(computer, app);
        }
    }

    // --- Launch curtain (control message 0x5548) ---
    //
    // The connection scene stays over the stream, which runs underneath, until the host says the
    // game's window is in front (rules: LaunchCurtainController). Everything that must not happen
    // under it waits for the lift: the input grab, the companion panel's "streaming" state, the
    // companion app. Nothing reaches the host meanwhile (launchCurtainDown, asked by every input
    // path). A host that did not offer it never gets here: the scene goes at once.

    /** The host's state frame, in order, heartbeats included; from the native thread. */
    @Override
    public void launchCurtain(int version, int phase, int flags, int promptKind, long sequence,
                              long elapsedMs, String launcher, String title, String reason) {
        runOnUiThread(() -> {
            LaunchCurtainController curtain = launchCurtain;
            if (curtain == null || !curtain.isDown()) {
                return;
            }
            LaunchCurtainController.Lift lift = curtain.heard(SystemClock.uptimeMillis(), phase,
                    promptKind, sequence, launcher, title, reason);
            if (lift != null) {
                onLaunchCurtainLifted(curtain);
            } else if (launchCurtainHeld) {
                applyLaunchCurtainView(curtain);
            }
        });
    }

    /**
     * The stream is up: decide whether the scene stays. UI thread.
     *
     * @return whether the curtain holds the scene
     */
    private boolean beginLaunchCurtain() {
        LaunchCurtainController curtain = launchCurtain;
        if (curtain == null) {
            return false;
        }
        // Not negotiated: the launch did not ask, or the host did not offer it for this stream
        curtain.offered(MoonBridge.isLaunchCurtainNegotiated());
        curtain.picture(SystemClock.uptimeMillis());
        if (!curtain.isDown()) {
            // It lifted before the stream was up (a frame heard first): the notice still applies
            showLaunchCurtainNotice(curtain);
            return false;
        }
        launchCurtainHeld = true;
        launchCurtainDown = true;
        applyLaunchCurtainView(curtain);
        return true;
    }

    private void applyLaunchCurtainView(LaunchCurtainController curtain) {
        LaunchCurtainController.View view = curtain.view();
        if (connectionOverlay != null) {
            CharSequence line = null;
            if (view.attention != null) {
                line = view.launcher != null
                        ? getString(attentionLineRes(view.attention), view.launcher)
                        : getString(attentionLineRes(view.attention));
            }
            connectionOverlay.showCurtain(view.stage != null ? getString(stageWordRes(view.stage)) : null,
                    line, view.windowTitle, view.dismissible ? this::showPcScreen : null);
        }
        scheduleLaunchCurtainWatchdog(curtain);
    }

    private void scheduleLaunchCurtainWatchdog(LaunchCurtainController curtain) {
        launchCurtainHandler.removeCallbacks(launchCurtainWatchdog);
        long due = curtain.dueMs();
        if (due >= 0) {
            launchCurtainHandler.postDelayed(launchCurtainWatchdog,
                    Math.max(0, due - SystemClock.uptimeMillis()));
        }
    }

    // The host went quiet, or the launch passed its limit
    private void onLaunchCurtainDue() {
        LaunchCurtainController curtain = launchCurtain;
        if (curtain == null || !launchCurtainHeld) {
            return;
        }
        if (curtain.tick(SystemClock.uptimeMillis()) != null) {
            onLaunchCurtainLifted(curtain);
        } else {
            scheduleLaunchCurtainWatchdog(curtain);
        }
    }

    // Show PC screen: lifts here at once; the host is not told (it has no call for it)
    private void showPcScreen() {
        LaunchCurtainController curtain = launchCurtain;
        if (curtain != null && launchCurtainHeld && curtain.dismiss() != null) {
            onLaunchCurtainLifted(curtain);
        }
    }

    /** The curtain lifted: the scene fades and the stream is the player's. UI thread. */
    private void onLaunchCurtainLifted(LaunchCurtainController curtain) {
        launchCurtainHandler.removeCallbacks(launchCurtainWatchdog);
        if (!launchCurtainHeld) {
            return;
        }
        launchCurtainHeld = false;
        launchCurtainDown = false;
        showLaunchCurtainNotice(curtain);
        if (isFinishing()) {
            // Cancelled meanwhile: the scene goes with the screen
            return;
        }
        if (connectionOverlay != null) {
            connectionOverlay.onConnected();
            connectionOverlay = null;
        }
        // What the pads held under the curtain is theirs again; a key or button held now is not
        // replayed: its press never reached the host
        if (controllerHandler != null) {
            controllerHandler.resendPads();
        }
        timerHandler.postDelayed(() -> setInputGrabState(true), 500);
        enterCompanionStreaming();
        maybeAutoLaunchCompanionApp();
    }

    /** The short notice for a curtain that lifted before the game was in front. */
    private void showLaunchCurtainNotice(LaunchCurtainController curtain) {
        LaunchCurtainController.Lift how = curtain.lifted();
        if (how == null) {
            return;
        }
        String text;
        switch (how) {
            case TIMED_OUT:
            case QUIET:
                text = getString(R.string.launch_curtain_still_starting);
                break;
            case FAILED:
                text = getString(R.string.launch_curtain_failed);
                break;
            default:
                return;
        }
        if (!curtain.reason().isEmpty()) {
            text = text + " " + curtain.reason();
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    /**
     * The stream took the screen: the stream is gone, or the connection is replaced, so the
     * curtain goes with it. UI thread.
     */
    private void abandonLaunchCurtain() {
        launchCurtainHandler.removeCallbacks(launchCurtainWatchdog);
        if (!launchCurtainHeld) {
            return;
        }
        launchCurtainHeld = false;
        launchCurtainDown = false;
        if (connectionOverlay != null) {
            connectionOverlay.dismiss();
            connectionOverlay = null;
        }
    }

    private static int stageWordRes(LaunchCurtainController.Stage stage) {
        switch (stage) {
            case PREPARING:
                return R.string.launch_curtain_preparing;
            case STARTING:
                return R.string.launch_curtain_starting;
            case OPENING:
                return R.string.launch_curtain_opening;
            default:
                return R.string.launch_curtain_focusing;
        }
    }

    private static int attentionLineRes(LaunchCurtainController.Line line) {
        switch (line) {
            case UPDATING:
                return R.string.launch_curtain_updating;
            case UPDATING_ANY:
                return R.string.launch_curtain_updating_any;
            case SIGN_IN:
                return R.string.launch_curtain_sign_in;
            case SIGN_IN_ANY:
                return R.string.launch_curtain_sign_in_any;
            case WAITING:
                return R.string.launch_curtain_waiting;
            case WAITING_ANY:
                return R.string.launch_curtain_waiting_any;
            default:
                return R.string.launch_curtain_uac;
        }
    }

    // The companion is showing a stream now, whether or not the panel is up to see it.
    private void enterCompanionStreaming() {
        CompanionState.getInstance().enterStreaming();
        // What its stats header and strip name: the game, the PC, the codec the host and
        // the decoder settled on, and how long it has been going.
        CompanionState.getInstance().setStreamSession(new CompanionState.StreamSession(
                appName, pcName, companionCodecLabel(decoderRenderer != null
                        ? decoderRenderer.getActiveVideoFormat() : 0),
                streamStartUptimeMs));
    }

    // Whether a companion app can be opened for this game right now (feature on, second screen
    // present). The in-game menu uses it to decide whether to offer the action.
    public boolean isCompanionAppSupported() {
        return CompanionAppLauncher.isSupported(this);
    }

    // Open this game's companion app by hand, from the in-game menu. With none assigned yet, the
    // picker opens so it can be chosen and launched on the spot.
    public void openCompanionApp() {
        CompanionAppLauncher.launchForGame(this, appUUID, appName, true);
    }

    /**
     * Start following the host's game telemetry, if it has any to give and there is somewhere to
     * show it.
     *
     * Telemetry is only drawn on the companion panel, so a device that can never show the panel
     * (no second display, or the panel turned off in settings) does not start it: on a phone it
     * would hold a connection and a thread open for the whole session to feed nothing.
     *
     * The gate deliberately checks the hardware and the setting, not
     * {@link CompanionDisplayManager#isCompanionAvailable}: that one also asks whether our panel owns
     * the screen right now, which changes mid-session when the user hides and re-shows the panel or a
     * companion app borrows the screen. Telemetry starts once, at connect, so a panel that came back
     * later would find nothing to draw. For the same reason the display is looked up whatever its
     * power state: a bottom screen that is off or dozing at connect is still there to wake up.
     * See {@link TelemetryGate}.
     *
     * Past the gate it is started without asking the host first: whether telemetry exists is a
     * question only the host can answer, and it answers by refusing the request. Nothing is shown
     * unless a game turns out to have both a profile on the host and a view installed here, so a host
     * without telemetry costs one failed request per session.
     */
    private void startTelemetry() {
        if (httpConn == null || telemetryController != null) {
            return;
        }
        if (!TelemetryGate.shouldStart(CompanionDisplayManager.isConfigured(this),
                DisplayTargets.findCompanionHardwareId(this))) {
            return;
        }
        telemetryController = new TelemetryController(this, httpConn, CompanionState.getInstance());
        telemetryController.start();
    }

    /**
     * Get ready to change the bitrate mid-stream: from the in-game menu, and adaptively when the
     * setting is on. The host is asked first whether it can; one that can't is sent nothing more,
     * and the menu offers nothing.
     */
    private void startLiveBitrate() {
        if (httpConn == null || liveBitrate != null) {
            return;
        }
        liveBitrate = LiveBitrate.create(httpConn, new LiveBitrate.Listener() {
            @Override
            public void onBitrateChanged(int kbps, boolean adaptive) {
                // The controller's steps go to the log; only a choice made by hand is confirmed.
                if (!adaptive && !isFinishing()) {
                    Toast.makeText(Game.this, getString(R.string.toast_bitrate_set, formatMbps(kbps)),
                            Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onBitrateChangeFailed(int kbps) {
                if (!isFinishing()) {
                    Toast.makeText(Game.this, getString(R.string.toast_bitrate_failed, formatMbps(kbps)),
                            Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onAdaptiveStopped(boolean restored) {
                // Otherwise the stream could sit at whatever the controller last reached, with
                // only the menu to tell.
                if (!isFinishing()) {
                    Toast.makeText(Game.this, restored ? R.string.toast_adaptive_bitrate_stopped
                                    : R.string.toast_adaptive_bitrate_stopped_stuck,
                            Toast.LENGTH_LONG).show();
                }
            }
        }, prefConfig.adaptiveBitrateMode, Math.round(prefConfig.fps),
                prefConfig.audioConfiguration.channelCount, liveBitrateStartKbps(),
                prefConfig.framePacingWarpFactor, liveBitrateHostBudget());
        if (decoderRenderer != null) {
            decoderRenderer.setBitrateSampleListener(liveBitrate::onSample);
        }
        liveBitrate.start(prefConfig.enableAdaptiveBitrate);
    }

    /** Whether the stream that started is PyroWave, rather than the codec it fell back to. */
    private boolean streamIsPyroWave() {
        return decoderRenderer != null && PyroWaveSupport.isPyroWave(decoderRenderer.getActiveVideoFormat());
    }

    /**
     * The bitrate the host started the stream at. When PyroWave was offered but the host picked
     * another codec, moonlight-common-c asked for the fallback bitrate instead of the PyroWave
     * budget, so that is where the live bitrate starts and what it climbs back to.
     */
    private int liveBitrateStartKbps() {
        if (pyroWaveFallbackBitrateKbps > 0 && !streamIsPyroWave()) {
            return pyroWaveFallbackBitrateKbps;
        }
        return streamBitrateKbps;
    }

    /** How the host sized the encoder from the starting bitrate, which a live change repeats. */
    private BitrateSteps.HostBudget liveBitrateHostBudget() {
        if (streamIsPyroWave()) {
            return BitrateSteps.HostBudget.PYROWAVE;
        }
        // With dynamic FEC (other than "host default", which keeps the host's fixed share) the
        // host takes parity out of the video budget, for a live change as for the start
        if (prefConfig.videoFecMode != MoonBridge.FEC_HOST_DEFAULT && MoonBridge.isDynamicFecNegotiated()) {
            return BitrateSteps.HostBudget.DYNAMIC_FEC;
        }
        return BitrateSteps.HostBudget.FIXED_FEC;
    }

    private void stopLiveBitrate() {
        if (decoderRenderer != null) {
            decoderRenderer.setBitrateSampleListener(null);
        }
        if (liveBitrate != null) {
            liveBitrate.stop();
            liveBitrate = null;
        }
    }

    /** The mid-stream bitrate control, when the host allows one; null otherwise. */
    public LiveBitrate getLiveBitrate() {
        LiveBitrate bitrate = liveBitrate;
        return bitrate != null && bitrate.isSupported() ? bitrate : null;
    }

    public String formatMbps(int kbps) {
        return BitrateSteps.formatMbps(kbps, getResources().getConfiguration().locale);
    }

    // --- Changing the resolution of the running stream ---
    //
    // The Resolution entry of the controls. Where the host takes a request for it and the stream
    // can follow (ResolutionSwitchController.isLiveSwitchSupported), the stream stays up: its last
    // frame is held, blurred, under a status card until a frame of the new size has been shown.
    // Anywhere else, and when that does not come about within 5 s, the stream is reconnected at the
    // new size, as it is after a network drop. The frame rate, a rotation or an external display
    // never go this way: they are reconnects, as they always were.

    private static final long RESOLUTION_SETTLE_MS = 3000;
    private final Handler resolutionHandler = new Handler(Looper.getMainLooper());
    private ResolutionSwitchController resolutionSwitch;
    private ResolutionTransitionOverlay resolutionOverlay;
    // The size a reconnect made for a change of resolution comes back at; 0 when there is none
    private int pendingReconnectWidth;
    private int pendingReconnectHeight;
    // The bitrate the new size recommends, asked for once the change is confirmed; 0 for none
    private int recommendedBitrateKbps;

    private ResolutionSwitchController resolutionSwitch() {
        if (resolutionSwitch == null) {
            resolutionSwitch = new ResolutionSwitchController(resolutionHost,
                    new ResolutionSwitchController.Scheduler() {
                        @Override
                        public void postDelayed(Runnable runnable, long delayMs) {
                            resolutionHandler.postDelayed(runnable, delayMs);
                        }

                        @Override
                        public void cancel(Runnable runnable) {
                            resolutionHandler.removeCallbacks(runnable);
                        }
                    });
        }
        return resolutionSwitch;
    }

    private final ResolutionSwitchController.Host resolutionHost = new ResolutionSwitchController.Host() {
        @Override
        public int requestChange(int width, int height) {
            return conn != null ? conn.requestResolutionChange(width, height) : MoonBridge.LI_ERR_UNSUPPORTED;
        }

        @Override
        public void awaitFrame(int width, int height) {
            final MediaCodecDecoderRenderer renderer = decoderRenderer;
            if (renderer != null) {
                renderer.awaitResolutionFrame(width, height, (shownWidth, shownHeight) ->
                        runOnUiThread(() -> {
                            if (resolutionSwitch != null && decoderRenderer == renderer) {
                                resolutionSwitch.onFramePresented(shownWidth, shownHeight);
                            }
                        }));
            }
        }

        @Override
        public void cancelFrameWait() {
            if (decoderRenderer != null) {
                decoderRenderer.cancelResolutionFrameWait();
            }
        }

        @Override
        public void restartDecoder(int width, int height) {
            if (decoderRenderer != null) {
                decoderRenderer.changeResolution(width, height);
            }
        }

        @Override
        public void beginTransition(int width, int height, Runnable ready) {
            disposeResolutionOverlay();
            resolutionOverlay = new ResolutionTransitionOverlay(Game.this, width, height);
            resolutionOverlay.holdFrameOf(streamContainer.getSurfaceView(), ready);
        }

        @Override
        public void revealNewStream() {
            if (resolutionOverlay != null) {
                resolutionOverlay.reveal();
                resolutionOverlay = null;
            }
        }

        @Override
        public void abandonTransition(boolean reconnecting) {
            if (resolutionOverlay == null) {
                return;
            }
            if (reconnecting) {
                resolutionOverlay.reconnecting();
            } else {
                disposeResolutionOverlay();
            }
        }

        @Override
        public void confirmed(int width, int height) {
            applyStreamSize(width, height, true);
            applyRecommendedBitrate();
        }

        @Override
        public void reconnect(int width, int height) {
            startResolutionReconnect(width, height);
        }
    };

    /**
     * The sizes the Resolution entry offers, none when the stream cannot be changed from here: an
     * input-only session, an external display (its size is the display's), a benchmark, or a stream
     * that is not up.
     */
    public List<StreamCapabilities.ResolutionChoice> getResolutionChoices() {
        if (conn == null || !connected || reconnecting || isFinishing() || benchmarkRun != null
                || NvApp.isRemoteInputUuid(appUUID) || isOnExternalDisplay()
                || prefConfig.renderMode != 0 || displayWidth <= 0 || displayHeight <= 0) {
            return Collections.emptyList();
        }
        Point screen = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(screen);
        return StreamResolutions.choices(displayWidth, displayHeight, screen.x, screen.y);
    }

    /** From the Resolution page. Choosing the size the stream has does nothing. */
    public void chooseResolution(int width, int height) {
        if (!ResolutionSwitchController.isValidSize(width, height)
                || (width == displayWidth && height == displayHeight)
                || conn == null || !connected || reconnecting || isFinishing()
                || resolutionSwitch().isActive() || resolutionOverlay != null) {
            return;
        }
        noteRecommendedBitrate(displayWidth, displayHeight, width, height);
        if (canChangeResolutionLive()) {
            LimeLog.info("Changing the resolution in place: " + displayWidth + "x" + displayHeight +
                    " -> " + width + "x" + height);
            resolutionSwitch().start(width, height);
        } else {
            LimeLog.info("Changing the resolution by a reconnect: " + displayWidth + "x" + displayHeight +
                    " -> " + width + "x" + height);
            Toast.makeText(this, R.string.toast_resolution_reconnecting, Toast.LENGTH_SHORT).show();
            reconnectAtResolution(width, height);
        }
    }

    // Whether the host announced it takes the request and this stream can follow the change
    private boolean canChangeResolutionLive() {
        return conn.supportsResolutionChange() && decoderRenderer != null
                && ResolutionSwitchController.isLiveSwitchSupported(decoderRenderer.getActiveVideoFormat(),
                        decoderRenderer.supportsLiveResolutionChange());
    }

    // The same card as the in-place change, saying the stream is being restored, over the last frame
    private void reconnectAtResolution(int width, int height) {
        disposeResolutionOverlay();
        final ResolutionTransitionOverlay overlay = new ResolutionTransitionOverlay(this, width, height);
        resolutionOverlay = overlay;
        overlay.reconnecting();
        overlay.holdFrameOf(streamContainer.getSurfaceView(), () -> {
            if (resolutionOverlay == overlay) {
                startResolutionReconnect(width, height);
            }
        });
    }

    // UI thread: the stream is stopped and started again at this size, through the reconnect that
    // follows a network drop, once its attempts are made for it
    private void startResolutionReconnect(int width, int height) {
        Surface surface = streamContainer.getSurface();
        if (reconnecting || !connected || isFinishing() || surface == null || !surface.isValid()) {
            disposeResolutionOverlay();
            return;
        }
        // The attempts ask for the new size; the view follows once its picture is up
        applyStreamSize(width, height, false);
        pendingReconnectWidth = width;
        pendingReconnectHeight = height;
        // The recommended bitrate is only asked for in place; a reconnect starts at the configured one
        recommendedBitrateKbps = 0;
        long now = SystemClock.elapsedRealtime();
        beginReconnect(0, now, now);
    }

    // The attempt's decoder watches for a frame of the size the reconnect came back for
    private void awaitReconnectedPicture(final MediaCodecDecoderRenderer renderer) {
        if (pendingReconnectWidth <= 0) {
            return;
        }
        renderer.awaitResolutionFrame(pendingReconnectWidth, pendingReconnectHeight, (width, height) ->
                runOnUiThread(() -> {
                    if (decoderRenderer == renderer) {
                        onResolutionReconnectSettled();
                    }
                }));
    }

    // UI thread: the reconnect for a change of resolution shows its picture (or has had its time)
    private void onResolutionReconnectSettled() {
        if (pendingReconnectWidth <= 0) {
            return;
        }
        int width = pendingReconnectWidth;
        int height = pendingReconnectHeight;
        pendingReconnectWidth = 0;
        pendingReconnectHeight = 0;
        updateStreamViewSize(width, height);
        if (resolutionOverlay != null) {
            resolutionOverlay.reveal();
            resolutionOverlay = null;
        }
    }

    // The stream has this size from now on: what the rest of the screen is laid out and mapped by
    private void applyStreamSize(int width, int height, boolean updateView) {
        displayWidth = width;
        displayHeight = height;
        prefConfig.width = width;
        prefConfig.height = height;
        if (conn != null) {
            // Also what a later reconnect asks for
            conn.setResolution(width, height);
        }
        if (updateView) {
            updateStreamViewSize(width, height);
        }
    }

    // The stream view takes the shape of the picture. The absolute mouse and the touch mapping read
    // the view's own size, so they follow.
    private void updateStreamViewSize(int width, int height) {
        if (prefConfig.videoScaleMode != PreferenceConfiguration.ScaleMode.STRETCH) {
            streamContainer.setDesiredAspectRatio((double) width / (double) height);
            streamContainer.setFillDisplay(prefConfig.videoScaleMode == PreferenceConfiguration.ScaleMode.FILL);
        }
        // Upscaling needs a surface of the output size, so only a direct stream has its surface at
        // the stream's own
        if (prefConfig.upscalingMode == UpscalingPolicy.Mode.OFF) {
            try {
                streamContainer.getSurfaceView().getHolder().setFixedSize(width, height);
            } catch (RuntimeException ignored) {
                // A surface that is going away has no size to give
            }
        }
    }

    // A bitrate left at what the old size recommended follows the new size; one the user chose, or
    // an adaptive one, stays. Only a host that takes live bitrate changes can be asked.
    private void noteRecommendedBitrate(int oldWidth, int oldHeight, int newWidth, int newHeight) {
        recommendedBitrateKbps = 0;
        LiveBitrate bitrate = getLiveBitrate();
        if (bitrate == null || bitrate.isAdaptive()) {
            return;
        }
        int fps = Math.round(prefConfig.fps);
        if (bitrate.getCurrentKbps() != PreferenceConfiguration.getDefaultBitrate(oldWidth, oldHeight, fps)) {
            return;
        }
        int recommended = PreferenceConfiguration.getDefaultBitrate(newWidth, newHeight, fps);
        if (recommended != bitrate.getCurrentKbps()) {
            recommendedBitrateKbps = recommended;
        }
    }

    // The change stands whether or not the host takes the bitrate: it only says so in a toast
    private void applyRecommendedBitrate() {
        int kbps = recommendedBitrateKbps;
        recommendedBitrateKbps = 0;
        LiveBitrate bitrate = getLiveBitrate();
        if (kbps > 0 && bitrate != null) {
            bitrate.setManual(kbps);
        }
    }

    private void disposeResolutionOverlay() {
        if (resolutionOverlay != null) {
            resolutionOverlay.dispose();
            resolutionOverlay = null;
        }
    }

    // The stream is going away or has been reconnected: nothing of a change is left to wait for
    private void forgetResolutionChange() {
        if (resolutionSwitch != null) {
            resolutionSwitch.cancel();
        }
        disposeResolutionOverlay();
        resolutionHandler.removeCallbacksAndMessages(null);
        pendingReconnectWidth = 0;
        pendingReconnectHeight = 0;
        recommendedBitrateKbps = 0;
    }

    /**
     * Start following the host's achievements for the unlock toast.
     *
     * Like telemetry, started without asking first: a host without SuccessStory data, or without
     * the endpoint, answers the first request with a 404 and the watcher stops there. Unlocks are
     * asked for from a little before the stream began, so one earned in its first seconds is not
     * lost to the two clocks disagreeing.
     */
    private void startAchievementWatcher() {
        if (httpConn == null || achievementWatcher != null) {
            return;
        }
        achievementSession = new HostSession(this, httpConn);
        long since = System.currentTimeMillis() / 1000 - 5;
        achievementWatcher = new AchievementWatcher(achievementSession, since, this::showFreshAchievements);
        achievementWatcher.start(getIntent().getStringExtra(EXTRA_PC_UUID));
    }

    // Over the game, and on the companion panel when one is up.
    private void showFreshAchievements(List<Achievement> fresh) {
        if (isFinishing()) {
            return;
        }
        View content = findViewById(android.R.id.content);
        if (content instanceof ViewGroup) {
            AchievementToast.show((ViewGroup) content, fresh, achievementSession);
        }
        CompanionDisplayManager.showAchievementToast(fresh, achievementSession);
    }

    // Auto-launch on connect: only where the feature is supported and this game has an app
    // assigned. Held back a beat so the stream has settled on the main screen before the
    // companion app claims the second one.
    private void maybeAutoLaunchCompanionApp() {
        if (!CompanionAppLauncher.isSupported(this)) {
            return;
        }
        timerHandler.postDelayed(
                () -> CompanionAppLauncher.launchForGame(Game.this, appUUID, appName, false), 1200);
    }

    @Override
    public void displayMessage(final String message) {
        if (reconnectAttemptInFlight) {
            // A reconnect attempt's trouble goes to the log; the status on screen says enough
            LimeLog.info("Reconnect: " + message);
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(Game.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    public void displayTransientMessage(final String message) {
        if (reconnectAttemptInFlight) {
            // Already said when the stream first started
            return;
        }
        if (!prefConfig.disableWarnings) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(Game.this, message, Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    @Override
    public void rumble(short controllerNumber, short lowFreqMotor, short highFreqMotor) {
        if (prefConfig.enableRumble) {
            LimeLog.info(String.format((Locale)null, "Rumble on gamepad %d: %04x %04x", controllerNumber, lowFreqMotor, highFreqMotor));
            controllerHandler.handleRumble(controllerNumber, lowFreqMotor, highFreqMotor);
        }
    }

    @Override
    public void rumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger) {
        LimeLog.info(String.format((Locale)null, "Rumble on gamepad triggers %d: %04x %04x", controllerNumber, leftTrigger, rightTrigger));

        controllerHandler.handleRumbleTriggers(controllerNumber, leftTrigger, rightTrigger);
    }

    @Override
    public void setHdrMode(boolean enabled, byte[] hdrMetadata) {
        LimeLog.info("Display HDR mode: " + (enabled ? "enabled" : "disabled"));
        hdrOutputActive = enabled;
        decoderRenderer.setHdrMode(enabled, hdrMetadata);
    }

    @Override
    public void setMotionEventState(short controllerNumber, byte motionType, short reportRateHz) {
        controllerHandler.handleSetMotionEventState(controllerNumber, motionType, reportRateHz);
    }

    @Override
    public void setControllerLED(short controllerNumber, byte r, byte g, byte b) {
        controllerHandler.handleSetControllerLED(controllerNumber, r, g, b);
    }

    @Override
    public void resolutionChanged(final int width, final int height) {
        // Called on moonlight-common-c's callback thread; the change is handled on the main one
        LimeLog.info("Host resolution change: " + width + "x" + height);
        runOnUiThread(() -> {
            if (resolutionSwitch != null) {
                resolutionSwitch.onHostResolution(width, height);
            }
        });
    }

    @Override
    public void setTextFocus(final byte focusType) {
        // Called on moonlight-common-c's callback thread; everything below runs on the main one
        textFocusHandler.post(() -> {
            if (textFocusKeyboard == null) {
                return;
            }
            LimeLog.info("Host text focus: " + focusType);
            if (!connected) {
                pendingTextFocus = focusType;
                return;
            }
            applyTextFocusInputType(focusType);
            textFocusHandler.removeCallbacks(dismissTextFocusKeyboard);
            if (TextFocusKeyboard.isTextField(focusType)) {
                textFocusKeyboard.onFocus(focusType);
            } else {
                textFocusHandler.postDelayed(dismissTextFocusKeyboard, TEXT_FOCUS_DISMISS_DELAY_MS);
            }
        });
    }

    /** Takes down a keyboard the host raised, for a connection that is going away. */
    private void dismissHostTextFocus() {
        // A connection that drops never sends the closing "no text field" report
        textFocusHandler.removeCallbacks(dismissTextFocusKeyboard);
        pendingTextFocus = TextFocusKeyboard.FOCUS_NONE;
        if (textFocusKeyboard != null) {
            textFocusKeyboard.dismiss();
            applyTextFocusInputType(TextFocusKeyboard.FOCUS_NONE);
        }
    }

    /**
     * The user opened, closed or toggled a keyboard by hand. A host report that focus left the
     * field must not take that keyboard away.
     */
    public void onManualKeyboardUse() {
        if (textFocusKeyboard != null) {
            textFocusKeyboard.onManualKeyboardUse();
        }
    }

    /**
     * Tell a soft keyboard typing into the stream what the host's field takes. It only matters
     * with commit text on, when the stream is an editor whose text the keyboard sees: a password
     * must not land in its suggestion strip or its dictionary. Applied on every report, not only
     * to a keyboard raised here, since one the user opened by hand types into the field too.
     */
    private void applyTextFocusInputType(byte focusType) {
        int inputType = TextFocusKeyboard.inputTypeFor(focusType);
        if (streamContainer != null && streamContainer.setImeInputType(inputType)) {
            InputMethodManager inputManager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (inputManager != null) {
                inputManager.restartInput(streamContainer);
            }
        }
        ExternalDisplayControlActivity.setImeInputType(inputType);
    }

    private boolean isMainImeVisible() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
            return insets != null && insets.isVisible(WindowInsets.Type.ime());
        }
        return mainImeRaised;
    }

    // The system keyboard on the stream's own screen, raised the same way as the three-finger
    // tap does. Returns whether this call raised it.
    private boolean showMainSoftKeyboard() {
        if (isMainImeVisible()) {
            return false;
        }
        InputMethodManager inputManager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (inputManager == null) {
            return false;
        }
        streamContainer.requestFocus();
        // With commit text on the stream is an editor, so the keyboard can be asked for, which
        // never closes one that is already coming up. Otherwise only a toggle raises it.
        if (!prefConfig.enableCommitText || !inputManager.showSoftInput(streamContainer, 0)) {
            long now = SystemClock.uptimeMillis();
            if (mainImeRaised && now - mainImeRaisedAt < MAIN_IME_SETTLE_MS) {
                // Still coming up from the last report, where the visibility check can't see it yet
                return false;
            }
            inputManager.toggleSoftInput(0, 0);
            mainImeRaisedAt = now;
        }
        mainImeRaised = true;
        return true;
    }

    private void hideMainSoftKeyboard() {
        mainImeRaised = false;
        InputMethodManager inputManager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (inputManager != null) {
            inputManager.hideSoftInputFromWindow(streamContainer.getWindowToken(), 0);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (!surfaceCreated) {
            throw new IllegalStateException("Surface changed before creation!");
        }

        LimeLog.info("surfaceChanged-->"+width+" x "+height + "----"+displayWidth+" x "+displayHeight);

        panZoomHandler.handleSurfaceChange();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!isInPictureInPictureMode()) {
                updatePipAutoEnter();
            }
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        float desiredFrameRate;

        surfaceCreated = true;
        videoSurface = holder.getSurface();

        // Android will pick the lowest matching refresh rate for a given frame rate value, so we want
        // to report the true FPS value if refresh rate reduction is enabled. We also report the true
        // FPS value if there's no suitable matching refresh rate. In that case, Android could try to
        // select a lower refresh rate that avoids uneven pull-down (ex: 30 Hz for a 60 FPS stream on
        // a display that maxes out at 50 Hz).
        if (mayReduceRefreshRate() || desiredRefreshRate < prefConfig.fps) {
            desiredFrameRate = prefConfig.fps;
        }
        else {
            // Otherwise, we will pretend that our frame rate matches the refresh rate we picked in
            // prepareDisplayForRendering(). This will usually be the highest refresh rate that our
            // frame rate evenly divides into, which ensures the lowest possible display latency.
            desiredFrameRate = desiredRefreshRate;
        }

        // Tell the OS about our frame rate to allow it to adapt the display refresh rate appropriately
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // We want to change frame rate even if it's not seamless, since prepareDisplayForRendering()
            // will not set the display mode on S+ if it only differs by the refresh rate. It depends
            // on us to trigger the frame rate switch here.
            holder.getSurface().setFrameRate(desiredFrameRate,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS);
        }
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            holder.getSurface().setFrameRate(desiredFrameRate,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
        }

        // Disable producer throttling on the underlying surface for reduced latency.
        // CINNAMON_BUN (API 37) is newer than our compileSdk, so call it via reflection.
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                Method setThrottling = Surface.class.getMethod("setProducerThrottlingEnabled", boolean.class);
                setThrottling.invoke(holder.getSurface(), false);
            } catch (Exception e) {
                LimeLog.warning("setProducerThrottlingEnabled() unavailable: " + e);
            }
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (!surfaceCreated) {
            throw new IllegalStateException("Surface destroyed before creation!");
        }
        videoSurface = null;

        if (refreshMeter != null) {
            // The connection hadn't started yet. It starts when the surface is back.
            refreshMeter.cancel();
            refreshMeter = null;
            attemptedConnection = false;
        }
        if (refreshMismatchDialog != null) {
            // Likewise, and the display may be different when the surface is back, so it's
            // measured and asked about again
            refreshMismatchDialog.dismiss();
            refreshMismatchDialog = null;
            attemptedConnection = false;
        }

        if (attemptedConnection) {
            // Let the decoder know immediately that the surface is gone
            decoderRenderer.prepareForStop();

            if (connected || reconnecting) {
                stopConnection();
            }
        }
    }

    // The root-only evdev mouse and keyboard report below on their own thread, and the
    // on-screen keyboard's touchpad and mouse buttons come through mouseMove and
    // mouseButtonEvent; none of it passes the activity's input paths, so while the controls are
    // open it is dropped here. Releases still go out: the open let go of what was held (the
    // buttons are kept in heldSideMouseButtons, the keys in heldHostKeys), and a second release
    // does no harm.

    // Controls open over the stream, or the launch curtain down: nothing new goes to the host.
    private boolean isSideInputBlocked() {
        return controlsOpenForPads || launchCurtainDown;
    }

    @Override
    public void mouseMove(int deltaX, int deltaY) {
        if (isSideInputBlocked()) {
            return;
        }
        conn.sendMouseMove((short) deltaX, (short) deltaY);
    }

    @Override
    public void mouseButtonEvent(int buttonId, boolean down) {
        if (down && isSideInputBlocked()) {
            return;
        }
        byte buttonIndex;

        switch (buttonId)
        {
            case EvdevListener.BUTTON_LEFT:
                buttonIndex = MouseButtonPacket.BUTTON_LEFT;
                break;
            case EvdevListener.BUTTON_MIDDLE:
                buttonIndex = MouseButtonPacket.BUTTON_MIDDLE;
                break;
            case EvdevListener.BUTTON_RIGHT:
                buttonIndex = MouseButtonPacket.BUTTON_RIGHT;
                break;
            case EvdevListener.BUTTON_X1:
                buttonIndex = MouseButtonPacket.BUTTON_X1;
                break;
            case EvdevListener.BUTTON_X2:
                buttonIndex = MouseButtonPacket.BUTTON_X2;
                break;
            default:
                LimeLog.warning("Unhandled button: "+buttonId);
                return;
        }

        synchronized (sideInputLock) {
            if (down) {
                // Checked again under the lock: the open may have let go of the buttons since
                if (isSideInputBlocked()) {
                    return;
                }
                conn.sendMouseButtonDown(buttonIndex);
                heldSideMouseButtons |= HeldMouseButtons.of(buttonIndex);
            }
            else {
                conn.sendMouseButtonUp(buttonIndex);
                heldSideMouseButtons &= ~HeldMouseButtons.of(buttonIndex);
            }
        }
    }

    @Override
    public void mouseVScroll(byte amount) {
        if (isSideInputBlocked()) {
            return;
        }
        conn.sendMouseScroll(amount);
    }

    @Override
    public void mouseHScroll(byte amount) {
        if (isSideInputBlocked()) {
            return;
        }
        conn.sendMouseHScroll(amount);
    }

    @Override
    public void keyboardEvent(boolean buttonDown, short keyCode) {
        if (buttonDown && isSideInputBlocked()) {
            return;
        }
        short keyMap = keyboardTranslator.translate(keyCode, 0, -1);
        if (keyMap != 0) {
            // handleSpecialKeys() takes the Android keycode
            if (handleSpecialKeys(keyCode, buttonDown)) {
                return;
            }

            if (buttonDown) {
                synchronized (sideInputLock) {
                    // Checked again under the lock: the open may have let go of the keys since
                    if (isSideInputBlocked()) {
                        return;
                    }
                    conn.sendKeyboardInput(keyMap, KeyboardPacket.KEY_DOWN, getModifierState(), (byte)0);
                    heldHostKeys.add(keyMap);
                }
            }
            else {
                conn.sendKeyboardInput(keyMap, KeyboardPacket.KEY_UP, getModifierState(), (byte)0);
                heldHostKeys.remove(keyMap);
            }
        }
    }

    @Override
    public void onSystemUiVisibilityChange(int visibility) {
        // Don't do anything if we're not connected
        if (!connected) {
            return;
        }

        // This flag is set for all devices
        if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
            hideSystemUi(2000);
        }
        else if ((visibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0) {
            hideSystemUi(2000);
        }
    }

    @Override
    public void onPerfUpdate(final PerfStats stats) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // Two independent readers, never one or the other: the HUD over the stream when
                // it is on, and the companion panel whenever it can show them. Asked per update,
                // so a panel hidden or handed back mid-stream picks the stats up within a second.
                if (CompanionDisplayManager.isCompanionAvailable(Game.this)) {
                    CompanionState.getInstance().setStats(stats);
                }
                // Bound even while the numbers are off, so the dot behind a reconnect status and
                // the line shown the moment the HUD is switched on are both current.
                streamHud.bind(stats);
                controlsPanel.bindStats(stats);
            }
        });
    }

    @Override
    public void onUsbPermissionPromptStarting() {
        // Disable PiP auto-enter while the USB permission prompt is on-screen. This prevents
        // us from entering PiP while the user is interacting with the OS permission dialog.
        suppressPipRefCount++;
        updatePipAutoEnter();
    }

    @Override
    public void onUsbPermissionPromptCompleted() {
        suppressPipRefCount--;
        updatePipAutoEnter();
    }

    @Override
    public boolean onKey(View view, int keyCode, KeyEvent keyEvent) {
        switch (keyEvent.getAction()) {
            case KeyEvent.ACTION_DOWN:
                return handleKeyDown(keyEvent);
            case KeyEvent.ACTION_UP:
                return handleKeyUp(keyEvent);
            case KeyEvent.ACTION_MULTIPLE:
                return handleKeyMultiple(keyEvent);
            default:
                return false;
        }
    }

    @Override
    public void onBackPressed() {
        // A second Back while the stream is ending in stages is ignored.
        if (exiting) {
            return;
        }
        // Open controls step back a page, or close from the first. Only a fallback: a Back key
        // is taken by the router in handleKeyDown and handleKeyUp first, so this is for a Back
        // that skipped the key path, such as a programmatic onBackPressed.
        if (gameMenuCallbacks != null && gameMenuCallbacks.isMenuOpen()) {
            navControls(ControlsSurface.Nav.BACK);
            return;
        }
        // While the connection scene is up, back cancels the connection and leaves — the
        // same escape the old cancelable spinner offered — rather than opening the menu. The
        // touch and gesture Back arrive here; a key's Back is taken in handleKeyDown.
        if (connectionOverlay != null && connectionOverlay.isShowing()) {
            cancelLaunch();
            return;
        }
        if(prefConfig.enableBackMenu){
            showGameMenu(null);
            return;
        }
        super.onBackPressed();
    }

    /** The Quick Suspend state the controls draw from; main thread only. */
    @NonNull
    public QuickSuspendController getQuickSuspend() {
        return quickSuspend;
    }

    /** The GameMenu with controls up asks to be told when Quick Suspend's entry changes; null when they close. */
    public void setQuickSuspendMenuRefresh(@Nullable Runnable refresh) {
        quickSuspendMenuRefresh = refresh;
    }

    @Override
    public void quickSuspendState(final int requestId, final int state, final int reason,
                                  final int suspendedCount, final long suspendedSinceUnixMs) {
        // Called on moonlight-common-c's callback thread; the state is handled on the main one
        runOnUiThread(() -> quickSuspend.onState(requestId, state, reason));
    }

    public void sendExecServerCmd(int cmdId) {
        // Server commands travel on the control stream, which is not there while the stream is
        // reconnecting (the menu stays usable then)
        if (!connected) {
            LimeLog.warning("Server command " + cmdId + " dropped: not connected");
            return;
        }
        conn.sendExecServerCmd(cmdId);
    }

    public ArrayList<String> getServerCmds() {
        return serverCommands;
    }

    public boolean isZoomModeEnabled() {
        return isPanZoomMode;
    }
    public void toggleZoomMode() {
        this.isPanZoomMode = !this.isPanZoomMode;
        if (this.isPanZoomMode) {
            Toast.makeText(this, getString(R.string.pan_zoom_mode_enabled), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, getString(R.string.pan_zoom_mode_disabled), Toast.LENGTH_SHORT).show();
        }
        updateZoomButtonAppearance();

        if (ExternalDisplayControlActivity.instance != null) {
            ExternalDisplayControlActivity.instance.toggleZoomMode(false);
        }
    }

    public void rotateScreen() {
        if (currentOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            currentOrientation = Configuration.ORIENTATION_PORTRAIT;
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT);
        } else {
            currentOrientation = Configuration.ORIENTATION_LANDSCAPE;
            setRequestedOrientation(landscapeOrientation());
        }
    }

    /**
     * Initializes and applies the appropriate mouse mode based on user preferences
     * and whether the app is running in secondary display mode (such as Samsung DeX).
     *
     * Behavior:
     * - If the app is in secondary display mode:
     *   - Applies the user's saved mouse mode if it's one of the supported modes:
     *     "Trackpad Natural", "Trackpad Gaming", or "Disabled".
     *   - Otherwise, defaults to applying the "Trackpad Natural" mode.
     *
     * - If the app is not in secondary display mode:
     *   - Applies the user's saved mouse mode as is.
     *
     * This ensures the correct input mode is applied depending on the environment,
     * improving compatibility with desktop-like multi-display modes.
     */
    private void initMouseMode() {
        String[] mouseModes = getResources().getStringArray(R.array.mouse_mode_names);

        String savedMouseModeIndexStr = ProfilesManager.getInstance()
                .getOverlayingSharedPreferences(this)
                .getString("mouse_mode_list", "0");

        int savedMouseModeIndex;
        try {
            savedMouseModeIndex = Integer.parseInt(savedMouseModeIndexStr);
        } catch (NumberFormatException e) {
            savedMouseModeIndex = 0;
        }

        String savedMouseModeString = (savedMouseModeIndex >= 0 && savedMouseModeIndex < mouseModes.length)
                ? mouseModes[savedMouseModeIndex]
                : null;

        String natural = getString(R.string.mouse_mode_track_pad_natural);
        String gaming = getString(R.string.mouse_mode_track_pad_gaming);
        String disabled = getString(R.string.mouse_mode_disabled);

        int naturalIndex = 2; //fallback natural mode for secondary screen
        for (int i = 0; i < mouseModes.length; i++) {
            if (mouseModes[i].equals(natural)) {
                naturalIndex = i;
                break;
            }
        }
        // We only want to temporary override the mouse mode to work with external, but not store it
        if (isOnExternalDisplay()) {
            if (savedMouseModeString != null &&
                    (savedMouseModeString.equals(natural) ||
                            savedMouseModeString.equals(gaming) ||
                            savedMouseModeString.equals(disabled))) {
                applyMouseMode(savedMouseModeIndex);
            } else {
                applyMouseMode(naturalIndex);
            }
        } else {
            applyMouseMode(savedMouseModeIndex);
        }
    }

    /**
     * The mouse modes the controls' Mouse mode page offers, by their index in
     * {@code R.array.mouse_mode_names}.
     *
     * On a secondary display (e.g. Samsung DeX) only "Trackpad Natural", "Trackpad Gaming" and
     * "Disabled" are offered: there is no touchscreen under the picture there to aim with. The
     * local cursor's toggle is not a mode and is added by the page itself.
     */
    public List<StreamCapabilities.MouseMode> getMouseModes() {
        String[] allModes = getResources().getStringArray(R.array.mouse_mode_names);

        Set<String> allowedLabels = new HashSet<>(Arrays.asList(
                getString(R.string.mouse_mode_track_pad_natural),
                getString(R.string.mouse_mode_track_pad_gaming),
                getString(R.string.mouse_mode_disabled)
        ));

        List<StreamCapabilities.MouseMode> modes = new ArrayList<>();
        for (int i = 0; i < allModes.length; i++) {
            if (!isOnExternalDisplay() || allowedLabels.contains(allModes[i])) {
                modes.add(new StreamCapabilities.MouseMode(i, allModes[i]));
            }
        }
        return modes;
    }

    /** The mode last applied, for the page's check; -1 before the first. */
    public int getMouseModeIndex() {
        return mouseModeIndex;
    }

    /**
     * Apply a mode chosen on the Mouse mode page, and keep it for next time when the settings
     * ask to remember it. Main thread only.
     */
    public void chooseMouseMode(int index) {
        applyMouseMode(index);
        if (prefConfig.rememberMouseMode) {
            ProfilesManager.getInstance().getOverlayingSharedPreferences(this)
                    .edit()
                    .putString("mouse_mode_list", String.valueOf(index))
                    .apply();
        }
    }

    //本地鼠标光标切换
    public void toggleMouseLocalCursor(){
        if (!grabbedInput) {
            inputCaptureProvider.enableCapture();
            grabbedInput = true;
        }
        cursorVisible = !cursorVisible;
        if (cursorVisible) {
            inputCaptureProvider.showCursor();
        } else {
            inputCaptureProvider.hideCursor();
        }
    }

    private void applyMouseMode(int mode) {
        mouseModeIndex = mode;
        switch (mode) {
            case 0: // Multi-touch
                prefConfig.enableMultiTouchScreen = true;
                prefConfig.touchscreenTrackpad = false;
                break;
            case 1: // Normal mouse
            case 5: // Normal mouse with swapped buttons
                prefConfig.enableMultiTouchScreen = false;
                prefConfig.touchscreenTrackpad = false;
                break;
            case 2: // Trackpad (natural)
            case 3: // Trackpad (gaming)
                prefConfig.enableMultiTouchScreen = false;
                prefConfig.touchscreenTrackpad = true;
                break;
            case 4: // Touch mouse disabled
                break;
            default:
                break;
        }

        //Initialize touch contexts
        for (int i = 0; i < touchContextMap.length; i++) {
            if (touchContextMap[i] != null) touchContextMap[i].cancelTouch();
            if (mode == 4) {
                // Touch mouse disabled
                touchContextMap[i] = null;
            } else if (!prefConfig.touchscreenTrackpad) {
                touchContextMap[i] = new AbsoluteTouchContext(conn, i, streamContainer, mode == 5);
            } else if (mode == 3) {
                touchContextMap[i] = new RelativeTouchContext(conn, i, REFERENCE_HORIZ_RES, REFERENCE_VERT_RES, streamContainer, prefConfig);
            } else {
                touchContextMap[i] = new TrackpadContext(conn, i);
            }
        }

        // Always exit zoom mode if mouse mode has changed
        isPanZoomMode = false;
        updateZoomButtonAppearance();
    }

    /** Whether the HUD's numbers are on; the controls' Overlay tile shows it. */
    public boolean isHudVisible() {
        return hudVisible;
    }

    /** Whether the on-screen controller is up; the controls' Gamepad tile shows it. */
    public boolean isVirtualControllerShown() {
        return virtualController != null && prefConfig.onscreenController;
    }

    public void toggleHUD() {
        hudVisible = !hudVisible;
        streamHud.setStatsShown(hudVisible);

        // The HUD alone: the companion panel keeps its stats whichever way this goes, so the
        // decoder only stops measuring when there is no panel either.
        if (decoderRenderer != null) {
            decoderRenderer.setPerfStatsRequested(perfStatsWanted());
        }
    }

    //切换触控灵敏度开关
    public void switchTouchSensitivity(){
        prefConfig.enableTouchSensitivity = !prefConfig.enableTouchSensitivity;
    }

    public void disconnect() {
        if (prefConfig.smartClipboardSync) {
            getClipboard(-1);
        }
        finish();
    }

    public void quit() {
        Context context;
        if (isOnExternalDisplay() && ExternalDisplayControlActivity.instance != null) {
            context = ExternalDisplayControlActivity.instance;
        } else {
            context = this;
        }
        AlertDialog.Builder builder = new MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_Zefiro_MaterialAlertDialog);
        builder.setTitle(R.string.game_dialog_title_quit_confirm);
        builder.setMessage(R.string.game_dialog_message_quit_confirm);

        builder.setPositiveButton(getString(R.string.yes), (dialog, which) -> {
            quitOnStop = true;
            dialog.dismiss();
            finish();
        });

        builder.setNegativeButton(getString(R.string.no), (dialog, which) -> dialog.dismiss());

        AlertDialog dialog = builder.create();
        dialog.show();
    }

    @Override
    public void showGameMenu(GameInputDevice device) {
        if (exiting) {
            return;
        }
        if(isOnExternalDisplay()) {
            ExternalDisplayControlActivity.toggleGameMenu();
        } else {
            if (gameMenuCallbacks != null) {
                gameMenuCallbacks.showMenu(device);
            }
        }
    }

    public void hideGameMenu() {
        if (gameMenuCallbacks != null) {
            gameMenuCallbacks.hideMenu();
        }
    }


    // 设置surfaceView的圆角 setSurfaceviewCorner(UiHelper.dpToPx(this,24));
    private void setSurfaceviewCorner(final float radius) {

        streamContainer.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                Rect rect = new Rect();
                view.getGlobalVisibleRect(rect);
                int leftMargin = 0;
                int topMargin = 0;
                Rect selfRect = new Rect(leftMargin, topMargin, rect.right - rect.left - leftMargin, rect.bottom - rect.top - topMargin);
                outline.setRoundRect(selfRect, radius);
            }
        });
        streamContainer.setClipToOutline(true);
    }

    @Override
    public boolean handleCommitText(CharSequence text) {
        // Taken and dropped while the controls are open, like the text of handleKeyMultiple: a
        // soft keyboard left up types into the stream's editor, which keeps the focus under the
        // panel in touch mode. Not handed back either, or the editor would turn it into key
        // events.
        if (isControlsTextBlocked()) {
            return true;
        }
        if (!prefConfig.enableCommitText || conn == null) {
            return false;
        }
        enqueueCommitText(text.toString());
        return true;
    }

    @Override
    public boolean handleDeleteSurroundingText(int beforeLength, int afterLength) {
        // The keyboard's backspace, dropped while the controls are open as its text is
        if (isControlsTextBlocked()) {
            return true;
        }
        if (!prefConfig.enableCommitText || conn == null) {
            return false;
        }
        // Send backspace events for deleted preceding characters
        if (beforeLength > 0) {
            short backspaceCode = keyboardTranslator.translate(KeyEvent.KEYCODE_DEL, 0, -1);
            for (int i = 0; i < beforeLength; i++) {
                conn.sendKeyboardInput(backspaceCode, com.limelight.nvstream.input.KeyboardPacket.KEY_DOWN, (byte)0, (byte)0);
                conn.sendKeyboardInput(backspaceCode, com.limelight.nvstream.input.KeyboardPacket.KEY_UP, (byte)0, (byte)0);
            }
        }
        return true;
    }

    /** Whether a soft keyboard's text must be kept from the host: some controls are open. */
    private boolean isControlsTextBlocked() {
        return isHostInputBlocked() || launchCurtainDown;
    }

    /**
     * Drop the soft keyboard's text not yet sent: it goes out in chunks, and none of it may
     * reach the host once the controls are open.
     */
    private void clearCommitTextQueue() {
        commitTextHandler.removeCallbacks(flushCommitTextQueue);
        commitTextQueue.clear();
    }

    private void enqueueCommitText(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        int offset = 0;
        while (offset < utf8.length) {
            int end = Math.min(offset + UTF8_CHUNK_SIZE, utf8.length);
            // Ensure we don't cut inside a multi-byte sequence
            while (end < utf8.length && (utf8[end] & 0xC0) == 0x80) {
                end--; // step back until we are at start of code point
            }
            String chunk = new String(utf8, offset, end - offset, StandardCharsets.UTF_8);
            commitTextQueue.add(chunk);
            offset = end;
        }
        // Kick off flushing if not already scheduled
        if (commitTextQueue.size() == 1) {
            commitTextHandler.post(flushCommitTextQueue);
        }
    }

    /** Helper ricorsivo per trovare la prima SurfaceView nel layout corrente */
    private SurfaceView findFirstSurfaceViewFrom(View v) {
        if (v instanceof SurfaceView) return (SurfaceView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                SurfaceView found = findFirstSurfaceViewFrom(g.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

}