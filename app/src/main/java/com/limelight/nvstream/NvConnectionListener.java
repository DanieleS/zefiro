package com.limelight.nvstream;

public interface NvConnectionListener {
    void stageStarting(String stage);
    void stageComplete(String stage);
    boolean stageFailed(String stage, int portFlags, int errorCode);
    
    void connectionStarted();
    void connectionTerminated(int errorCode);
    void connectionStatusUpdate(int connectionStatus);
    
    void displayMessage(String message);
    void displayTransientMessage(String message);

    void rumble(short controllerNumber, short lowFreqMotor, short highFreqMotor);
    void rumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger);

    void setHdrMode(boolean enabled, byte[] hdrMetadata);

    void setMotionEventState(short controllerNumber, byte motionType, short reportRateHz);

    void setControllerLED(short controllerNumber, byte r, byte g, byte b);

    // The host reported what kind of text field has focus, one of TextFocusKeyboard.FOCUS_*.
    // Only called when the stream was started with text focus hints enabled.
    void setTextFocus(byte focusType);

    // The host reports the size of the video frames from now on, answering a resolution change
    // request. Frames of the old size may still arrive after it. Only called on hosts that
    // advertised MoonBridge.LI_FF_CLIENT_RESOLUTION_CHANGE.
    void resolutionChanged(int width, int height);

    // The state of the running game on the host (0x554B), every report in order: the answer to a
    // request of ours (requestId is what MoonBridge.sendQuickSuspendRequest returned) or a push
    // (requestId 0). Only called when MoonBridge.isQuickSuspendNegotiated().
    default void quickSuspendState(int requestId, int state, int reason, int suspendedCount,
                                   long suspendedSinceUnixMs) {
    }

    // The host's launch curtain state (0x5548), in order, heartbeats included. The newest sequence
    // wins and a lifting phase (5..8) is final whatever its sequence. Only called when
    // MoonBridge.isLaunchCurtainNegotiated().
    default void launchCurtain(int version, int phase, int flags, int promptKind, long sequence,
                               long elapsedMs, String launcher, String title, String reason) {
    }
}
