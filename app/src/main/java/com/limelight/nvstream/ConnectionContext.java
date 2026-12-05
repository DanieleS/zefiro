package com.limelight.nvstream;

import com.limelight.nvstream.http.ComputerDetails;

import java.security.cert.X509Certificate;

import javax.crypto.SecretKey;

public class ConnectionContext {
    public ComputerDetails.AddressTuple serverAddress;
    public int httpsPort;
    public boolean isNvidiaServerSoftware;
    public X509Certificate serverCert;
    public StreamConfiguration streamConfig;
    public NvConnectionListener connListener;
    public SecretKey riKey;
    public int riKeyId;

    // This start is a reconnect attempt (see NvConnection.setReconnectAttempt())
    public boolean reconnectAttempt;
    
    // This is the version quad from the appversion tag of /serverinfo
    public String serverAppVersion;
    public String serverGfeVersion;
    public int serverCodecModeSupport;
    // /serverinfo's FrameWarpVersion, 0 when the host does not offer Frame Warp
    public int frameWarpVersion;

    // /serverinfo's LaunchCurtainVersion is 1 or more: the host can hold the connecting screen
    public boolean serverLaunchCurtainSupported;
    // This start sends rlLaunchCurtain=1 on /launch (see NvConnection.launchNotRunningApp())
    public boolean launchCurtainAsked;

    // /serverinfo's ClientLuminanceSupported: the host takes the screen's luminance on /launch
    public boolean serverClientLuminanceSupported;
    // The display the stream is shown on, and the user's manual HDR peak in nits (0 for none),
    // for the luminance report
    public android.view.Display streamDisplay;
    public int hdrPeakOverrideNits;

    // The video formats offered to this host: the stream's, minus any it must not get
    public int supportedVideoFormats;

    // This is the sessionUrl0 tag from /resume and /launch
    public String rtspSessionUrl;
    
    public int negotiatedWidth, negotiatedHeight;
    // HDR is asked for in the launch only when this is set; 10-bit SDR negotiates 10-bit without it.
    public boolean negotiatedHdr;
    // 10-bit SDR was offered and the PC takes a 10-bit format: the launch says hdrMode=0.
    public boolean negotiatedSdr10;

    public int negotiatedRemoteStreaming;
    public int negotiatedPacketSize;

    public int videoCapabilities;
}
