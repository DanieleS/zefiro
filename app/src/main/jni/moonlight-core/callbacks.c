#include <jni.h>

#include <pthread.h>
#include <string.h>
#include <time.h>

#include <Limelight.h>

#include <opus_multistream.h>
#include <android/log.h>

#include <cpu-features.h>

#if defined(__aarch64__)
#include <sys/auxv.h>
#include <asm/hwcap.h>
#endif

#ifdef HAVE_PYROWAVE
#include "pyrowave_renderer.h"

// Whether the session negotiated PyroWave: its decode units go to the native
// renderer, or are dropped once it has stopped, and never reach Java.
static bool PyroWaveSession;
#endif

static OpusMSDecoder* Decoder;
// Guards Decoder: the decode thread decodes with it, the AAudio callback conceals a stall with it.
static pthread_mutex_t DecoderLock = PTHREAD_MUTEX_INITIALIZER;
static OPUS_MULTISTREAM_CONFIGURATION OpusConfig;

static JavaVM *JVM;
static pthread_key_t JniEnvKey;
static pthread_once_t JniEnvKeyInitOnce = PTHREAD_ONCE_INIT;
static jclass GlobalBridgeClass;
static jmethodID BridgeDrSetupMethod;
static jmethodID BridgeDrStartMethod;
static jmethodID BridgeDrStopMethod;
static jmethodID BridgeDrCleanupMethod;
static jmethodID BridgeDrSubmitDecodeUnitMethod;
static jmethodID BridgeArInitMethod;
static jmethodID BridgeArStartMethod;
static jmethodID BridgeArStopMethod;
static jmethodID BridgeArCleanupMethod;
static jmethodID BridgeArPlaySampleMethod;
static jmethodID BridgeClStageStartingMethod;
static jmethodID BridgeClStageCompleteMethod;
static jmethodID BridgeClStageFailedMethod;
static jmethodID BridgeClConnectionStartedMethod;
static jmethodID BridgeClConnectionTerminatedMethod;
static jmethodID BridgeClRumbleMethod;
static jmethodID BridgeClConnectionStatusUpdateMethod;
static jmethodID BridgeClSetHdrModeMethod;
static jmethodID BridgeClRumbleTriggersMethod;
static jmethodID BridgeClSetMotionEventStateMethod;
static jmethodID BridgeClSetControllerLEDMethod;
static jmethodID BridgeClSetTextFocusMethod;
static jmethodID BridgeClResolutionChangedMethod;
static jmethodID BridgeClLaunchCurtainMethod;
static jmethodID BridgeClQuickSuspendStateMethod;
static jbyteArray DecodedFrameBuffer;
static jshortArray DecodedAudioBuffer;

void DetachThread(void* context) {
    (*JVM)->DetachCurrentThread(JVM);
}

void JniEnvKeyInit(void) {
    // Create a TLS slot for the JNIEnv. We aren't in
    // a pthread during init, so we must wait until we
    // are to initialize this.
    pthread_key_create(&JniEnvKey, DetachThread);
}

JNIEnv* GetThreadEnv(void) {
    JNIEnv* env;

    // First check if this is already attached to the JVM
    if ((*JVM)->GetEnv(JVM, (void**)&env, JNI_VERSION_1_4) == JNI_OK) {
        return env;
    }

    // Create the TLS slot now that we're safely in a pthread
    pthread_once(&JniEnvKeyInitOnce, JniEnvKeyInit);

    // Try the TLS to see if we already have a JNIEnv
    env = pthread_getspecific(JniEnvKey);
    if (env)
        return env;

    // This is the thread's first JNI call, so attach now
    (*JVM)->AttachCurrentThread(JVM, &env, NULL);

    // Write our JNIEnv to TLS, so we detach before dying
    pthread_setspecific(JniEnvKey, env);

    return env;
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_init(JNIEnv *env, jclass clazz) {
    (*env)->GetJavaVM(env, &JVM);
    GlobalBridgeClass = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "com/limelight/nvstream/jni/MoonBridge"));
    BridgeDrSetupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrSetup", "(IIII)I");
    BridgeDrStartMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrStart", "()V");
    BridgeDrStopMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrStop", "()V");
    BridgeDrCleanupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrCleanup", "()V");
    BridgeDrSubmitDecodeUnitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrSubmitDecodeUnit", "([BIIIICJJJJ)I");
    BridgeArInitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArInit", "(III)I");
    BridgeArStartMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArStart", "()V");
    BridgeArStopMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArStop", "()V");
    BridgeArCleanupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArCleanup", "()V");
    BridgeArPlaySampleMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArPlaySample", "([S)V");
    BridgeClStageStartingMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageStarting", "(I)V");
    BridgeClStageCompleteMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageComplete", "(I)V");
    BridgeClStageFailedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageFailed", "(II)V");
    BridgeClConnectionStartedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionStarted", "()V");
    BridgeClConnectionTerminatedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionTerminated", "(I)V");
    BridgeClRumbleMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClRumble", "(SSS)V");
    BridgeClConnectionStatusUpdateMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionStatusUpdate", "(I)V");
    BridgeClSetHdrModeMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetHdrMode", "(Z[B)V");
    BridgeClRumbleTriggersMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClRumbleTriggers", "(SSS)V");
    BridgeClSetMotionEventStateMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetMotionEventState", "(SBS)V");
    BridgeClSetControllerLEDMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetControllerLED", "(SBBB)V");
    BridgeClSetTextFocusMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetTextFocus", "(B)V");
    BridgeClResolutionChangedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClResolutionChanged", "(II)V");
    BridgeClLaunchCurtainMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClLaunchCurtain", "(IIIIII[B[B[B)V");
    BridgeClQuickSuspendStateMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClQuickSuspendState", "(IIIIJ)V");
}

int BridgeDrSetup(int videoFormat, int width, int height, int redrawRate, void* context, int drFlags) {
    JNIEnv* env = GetThreadEnv();
    int err;

    err = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSetupMethod, videoFormat, width, height, redrawRate);
    if ((*env)->ExceptionCheck(env)) {
        // This is called on a Java thread, so it's safe to return
        return -1;
    }
    else if (err != 0) {
        return err;
    }

#ifdef HAVE_PYROWAVE
    PyroWaveSession = (videoFormat & VIDEO_FORMAT_MASK_PYROWAVE) != 0;
#endif

    // Use a 32K frame buffer that will increase if needed
    DecodedFrameBuffer = (*env)->NewGlobalRef(env, (*env)->NewByteArray(env, 32768));

    return 0;
}

void BridgeDrStart(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrStartMethod);
}

void BridgeDrStop(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrStopMethod);
}

void BridgeDrCleanup(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->DeleteGlobalRef(env, DecodedFrameBuffer);

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrCleanupMethod);
}

// moonlight-common-c stamps decode units with LiGetMicroseconds(), whose epoch is
// implementation-defined (CLOCK_MONOTONIC_RAW since the first call). The Java side
// compares these timestamps with System.nanoTime(), so rebase them onto CLOCK_MONOTONIC.
// Rebasing each frame against a fresh pair of clock reads, rather than once per session,
// keeps the drift between the raw and NTP-slewed clocks out of the result.
static jlong ToMonotonicMicroseconds(uint64_t commonTimeUs, uint64_t commonNowUs, uint64_t monotonicNowUs) {
    return (jlong)monotonicNowUs - (jlong)(commonNowUs - commonTimeUs);
}

static uint64_t GetMonotonicMicroseconds(void) {
    struct timespec ts;

    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ((uint64_t)ts.tv_sec * 1000000) + (ts.tv_nsec / 1000);
}

// Maps the host's capture start of a frame onto the System.nanoTime() clock, in microseconds.
// Returns 0 when the host did not stamp the frame, no clock offset is known yet, or the
// result is not a plausible time in the past.
static jlong CaptureStartToMonotonicMicroseconds(uint64_t captureStartHostUs, uint64_t commonNowUs,
                                                 uint64_t monotonicNowUs, jlong enqueueTimeUs) {
    int64_t offsetUs;
    uint64_t uncertaintyUs;

    if (captureStartHostUs == 0 || captureStartHostUs > INT64_MAX ||
            !LiGetCaptureClockOffset(&offsetUs, &uncertaintyUs)) {
        return 0;
    }

    int64_t commonUs;
    if (__builtin_add_overflow((int64_t)captureStartHostUs, offsetUs, &commonUs) ||
            commonUs <= 0 || (uint64_t)commonUs > commonNowUs) {
        return 0;
    }

    jlong monotonicUs = ToMonotonicMicroseconds((uint64_t)commonUs, commonNowUs, monotonicNowUs);
    if (monotonicUs <= 0 || monotonicUs > enqueueTimeUs) {
        return 0;
    }
    return monotonicUs;
}

int BridgeDrSubmitDecodeUnit(PDECODE_UNIT decodeUnit) {
#ifdef HAVE_PYROWAVE
    // PyroWave frames never cross into Java: copying megabytes per frame into a
    // byte[] would cost more than decoding them. The native renderer takes them.
    // It may already be stopped (surfaceDestroyed stops it before moonlight-common-c
    // stops the video threads), and the frames that still arrive are then dropped.
    if (PyroWaveSession) {
        return PyroWaveRendererSubmitDecodeUnit(decodeUnit);
    }
#endif

    JNIEnv* env = GetThreadEnv();
    int ret;

    uint64_t commonNowUs = LiGetMicroseconds();
    uint64_t monotonicNowUs = GetMonotonicMicroseconds();
    jlong receiveTimeUs = ToMonotonicMicroseconds(decodeUnit->receiveTimeUs, commonNowUs, monotonicNowUs);
    jlong enqueueTimeUs = ToMonotonicMicroseconds(decodeUnit->enqueueTimeUs, commonNowUs, monotonicNowUs);
    jlong captureStartUs = CaptureStartToMonotonicMicroseconds(decodeUnit->captureStartHostUs,
                                                               commonNowUs, monotonicNowUs, enqueueTimeUs);

    // Increase the size of our frame data buffer if our frame won't fit
    if ((*env)->GetArrayLength(env, DecodedFrameBuffer) < decodeUnit->fullLength) {
        (*env)->DeleteGlobalRef(env, DecodedFrameBuffer);
        DecodedFrameBuffer = (*env)->NewGlobalRef(env, (*env)->NewByteArray(env, decodeUnit->fullLength));
    }

    PLENTRY currentEntry;
    int offset;

    currentEntry = decodeUnit->bufferList;
    offset = 0;
    while (currentEntry != NULL) {
        // Submit parameter set NALUs separately from picture data
        if (currentEntry->bufferType != BUFFER_TYPE_PICDATA) {
            // Use the beginning of the buffer each time since this is a separate
            // invocation of the decoder each time.
            (*env)->SetByteArrayRegion(env, DecodedFrameBuffer, 0, currentEntry->length, (jbyte*)currentEntry->data);

            ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSubmitDecodeUnitMethod,
                                              DecodedFrameBuffer, currentEntry->length, currentEntry->bufferType,
                                              decodeUnit->frameNumber, decodeUnit->frameType, (jchar)decodeUnit->frameHostProcessingLatency,
                                              receiveTimeUs, enqueueTimeUs, (jlong)decodeUnit->presentationTimeUs,
                                              (jlong)0);
            if ((*env)->ExceptionCheck(env)) {
                // We will crash here
                (*JVM)->DetachCurrentThread(JVM);
                return DR_OK;
            }
            else if (ret != DR_OK) {
                return ret;
            }
        }
        else {
            (*env)->SetByteArrayRegion(env, DecodedFrameBuffer, offset, currentEntry->length, (jbyte*)currentEntry->data);
            offset += currentEntry->length;
        }

        currentEntry = currentEntry->next;
    }

    ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSubmitDecodeUnitMethod,
                                       DecodedFrameBuffer, offset, BUFFER_TYPE_PICDATA,
                                       decodeUnit->frameNumber, decodeUnit->frameType, (jchar)decodeUnit->frameHostProcessingLatency,
                                       receiveTimeUs, enqueueTimeUs, (jlong)decodeUnit->presentationTimeUs,
                                       captureStartUs);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
        return DR_OK;
    }
    else {
        return ret;
    }
}

int BridgeArInit(int audioConfiguration, POPUS_MULTISTREAM_CONFIGURATION opusConfig, void* context, int flags) {
    JNIEnv* env = GetThreadEnv();
    int err;

    err = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeArInitMethod, audioConfiguration, opusConfig->sampleRate, opusConfig->samplesPerFrame);
    if ((*env)->ExceptionCheck(env)) {
        // This is called on a Java thread, so it's safe to return
        err = -1;
    }
    if (err == 0) {
        pthread_mutex_lock(&DecoderLock);
        memcpy(&OpusConfig, opusConfig, sizeof(*opusConfig));
        Decoder = opus_multistream_decoder_create(opusConfig->sampleRate,
                                                  opusConfig->channelCount,
                                                  opusConfig->streams,
                                                  opusConfig->coupledStreams,
                                                  opusConfig->mapping,
                                                  &err);
        pthread_mutex_unlock(&DecoderLock);
        if (Decoder == NULL) {
            (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArCleanupMethod);
            return -1;
        }

        // We know ahead of time what the buffer size will be for decoded audio, so pre-allocate it
        DecodedAudioBuffer = (*env)->NewGlobalRef(env, (*env)->NewShortArray(env, opusConfig->channelCount * opusConfig->samplesPerFrame));
    }

    return err;
}

void BridgeArStart(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArStartMethod);
}

void BridgeArStop(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArStopMethod);
}

void BridgeArCleanup() {
    JNIEnv* env = GetThreadEnv();

    pthread_mutex_lock(&DecoderLock);
    opus_multistream_decoder_destroy(Decoder);
    Decoder = NULL;
    pthread_mutex_unlock(&DecoderLock);

    (*env)->DeleteGlobalRef(env, DecodedAudioBuffer);

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArCleanupMethod);
}

void BridgeArDecodeAndPlaySample(char* sampleData, int sampleLength) {
    JNIEnv* env = GetThreadEnv();

    jshort* decodedData = (*env)->GetPrimitiveArrayCritical(env, DecodedAudioBuffer, NULL);

    pthread_mutex_lock(&DecoderLock);
    int decodeLen = Decoder == NULL ? -1 : opus_multistream_decode(Decoder,
                                            (const unsigned char*)sampleData,
                                            sampleLength,
                                            decodedData,
                                            OpusConfig.samplesPerFrame,
                                            0);
    pthread_mutex_unlock(&DecoderLock);
    if (decodeLen > 0) {
        // We must release the array elements before making further JNI calls
        (*env)->ReleasePrimitiveArrayCritical(env, DecodedAudioBuffer, decodedData, 0);

        (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArPlaySampleMethod, DecodedAudioBuffer);
        if ((*env)->ExceptionCheck(env)) {
            // We will crash here
            (*JVM)->DetachCurrentThread(JVM);
        }
    }
    else {
        // We can abort here to avoid the copy back since no data was modified
        (*env)->ReleasePrimitiveArrayCritical(env, DecodedAudioBuffer, decodedData, JNI_ABORT);
    }
}

// Opus packet loss concealment of frames stereo frames (a multiple of 2.5 ms) for the AAudio
// callback while the network stalls: the frames concealed, or 0 when there is no stereo decoder
// or the decode thread holds it (the callback must not wait).
static int BridgeArConceal(int16_t* pcm, int frames) {
    if (pthread_mutex_trylock(&DecoderLock) != 0) return 0;
    int concealed = 0;
    if (Decoder != NULL && OpusConfig.channelCount == 2 && pcm != NULL && frames > 0) {
        concealed = opus_multistream_decode(Decoder, NULL, 0, pcm, frames, 0);
    }
    pthread_mutex_unlock(&DecoderLock);
    return concealed > 0 ? concealed : 0;
}

// The concealer as a C function pointer, for the AAudio output (aaudio_output.c).
JNIEXPORT jlong JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_audioConcealer(JNIEnv* env, jclass clazz) {
    return (jlong)(intptr_t)BridgeArConceal;
}

void BridgeClStageStarting(int stage) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageStartingMethod, stage);
}

void BridgeClStageComplete(int stage) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageCompleteMethod, stage);
}

void BridgeClStageFailed(int stage, int errorCode) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageFailedMethod, stage, errorCode);
}

void BridgeClConnectionStarted(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionStartedMethod);
}

void BridgeClConnectionTerminated(int errorCode) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionTerminatedMethod, errorCode);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClRumble(unsigned short controllerNumber, unsigned short lowFreqMotor, unsigned short highFreqMotor) {
    JNIEnv* env = GetThreadEnv();

    // The seemingly redundant short casts are required in order to convert the unsigned short to a signed short.
    // If we leave it as an unsigned short, CheckJNI will fail when the value exceeds 32767. The cast itself is
    // fine because the Java code treats the value as unsigned even though it's stored in a signed type.
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClRumbleMethod, controllerNumber, (short)lowFreqMotor, (short)highFreqMotor);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClConnectionStatusUpdate(int connectionStatus) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionStatusUpdateMethod, connectionStatus);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
        return;
    }
}

void BridgeClSetHdrMode(bool enabled) {
    JNIEnv* env = GetThreadEnv();

    jbyteArray hdrMetadataByteArray = NULL;
    SS_HDR_METADATA hdrMetadata;

    // Check if HDR metadata was provided
    if (enabled && LiGetHdrMetadata(&hdrMetadata)) {
        hdrMetadataByteArray = (*env)->NewByteArray(env, sizeof(SS_HDR_METADATA));
        (*env)->SetByteArrayRegion(env, hdrMetadataByteArray, 0, sizeof(SS_HDR_METADATA), (jbyte*)&hdrMetadata);
    }

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetHdrModeMethod, enabled, hdrMetadataByteArray);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClRumbleTriggers(unsigned short controllerNumber, unsigned short leftTrigger, unsigned short rightTrigger) {
    JNIEnv* env = GetThreadEnv();

    // The seemingly redundant short casts are required in order to convert the unsigned short to a signed short.
    // If we leave it as an unsigned short, CheckJNI will fail when the value exceeds 32767. The cast itself is
    // fine because the Java code treats the value as unsigned even though it's stored in a signed type.
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClRumbleTriggersMethod, controllerNumber, (short)leftTrigger, (short)rightTrigger);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClSetMotionEventState(uint16_t controllerNumber, uint8_t motionType, uint16_t reportRateHz) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetMotionEventStateMethod, controllerNumber, motionType, reportRateHz);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClSetControllerLED(uint16_t controllerNumber, uint8_t r, uint8_t g, uint8_t b) {
    JNIEnv* env = GetThreadEnv();

    // These jbyte casts are necessary to satisfy CheckJNI
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetControllerLEDMethod, controllerNumber, (jbyte)r, (jbyte)g, (jbyte)b);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClSetTextFocus(uint8_t focusType) {
    JNIEnv* env = GetThreadEnv();

    // The jbyte cast is necessary to satisfy CheckJNI
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetTextFocusMethod, (jbyte)focusType);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClQuickSuspendState(const LI_QUICK_SUSPEND_STATE* state) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClQuickSuspendStateMethod,
                                 (jint)state->requestId, (jint)state->state, (jint)state->reason,
                                 (jint)state->suspendedCount, (jlong)state->suspendedSinceUnixMs);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClResolutionChanged(uint32_t width, uint32_t height) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClResolutionChangedMethod, (jint)width, (jint)height);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

static jbyteArray NewByteArrayFromText(JNIEnv* env, const char* text) {
    jsize length = (jsize)strlen(text);
    jbyteArray array = (*env)->NewByteArray(env, length);
    if (array != NULL && length > 0) {
        (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte*)text);
    }
    return array;
}

// The texts go over as raw UTF-8 bytes: NewStringUTF() only takes modified UTF-8 and CheckJNI
// aborts on a four byte sequence, so Java decodes them.
void BridgeClLaunchCurtain(const LI_LAUNCH_CURTAIN_STATE* state) {
    JNIEnv* env = GetThreadEnv();
    jbyteArray launcher = NewByteArrayFromText(env, state->launcher);
    jbyteArray title = NewByteArrayFromText(env, state->title);
    jbyteArray reason = NewByteArrayFromText(env, state->reason);

    if (launcher != NULL && title != NULL && reason != NULL) {
        (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClLaunchCurtainMethod,
                                     (jint)state->version, (jint)state->phase, (jint)state->flags,
                                     (jint)state->promptKind, (jint)state->sequence, (jint)state->elapsedMs,
                                     launcher, title, reason);
    }
    if (launcher != NULL) (*env)->DeleteLocalRef(env, launcher);
    if (title != NULL) (*env)->DeleteLocalRef(env, title);
    if (reason != NULL) (*env)->DeleteLocalRef(env, reason);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        (*JVM)->DetachCurrentThread(JVM);
    }
}

void BridgeClLogMessage(const char* format, ...) {
    va_list va;
    va_start(va, format);
    __android_log_vprint(ANDROID_LOG_INFO, "moonlight-common-c", format, va);
    va_end(va);
}

static DECODER_RENDERER_CALLBACKS BridgeVideoRendererCallbacks = {
        .setup = BridgeDrSetup,
        .start = BridgeDrStart,
        .stop = BridgeDrStop,
        .cleanup = BridgeDrCleanup,
        .submitDecodeUnit = BridgeDrSubmitDecodeUnit,
};

static AUDIO_RENDERER_CALLBACKS BridgeAudioRendererCallbacks = {
        .init = BridgeArInit,
        .start = BridgeArStart,
        .stop = BridgeArStop,
        .cleanup = BridgeArCleanup,
        .decodeAndPlaySample = BridgeArDecodeAndPlaySample,
        .capabilities = CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION
};

static CONNECTION_LISTENER_CALLBACKS BridgeConnListenerCallbacks = {
        .stageStarting = BridgeClStageStarting,
        .stageComplete = BridgeClStageComplete,
        .stageFailed = BridgeClStageFailed,
        .connectionStarted = BridgeClConnectionStarted,
        .connectionTerminated = BridgeClConnectionTerminated,
        .logMessage = BridgeClLogMessage,
        .rumble = BridgeClRumble,
        .connectionStatusUpdate = BridgeClConnectionStatusUpdate,
        .setHdrMode = BridgeClSetHdrMode,
        .rumbleTriggers = BridgeClRumbleTriggers,
        .setMotionEventState = BridgeClSetMotionEventState,
        .setControllerLED = BridgeClSetControllerLED,
        .setTextFocus = BridgeClSetTextFocus,
        .resolutionChanged = BridgeClResolutionChanged,
        .launchCurtain = BridgeClLaunchCurtain,
        .quickSuspendState = BridgeClQuickSuspendState,
};

static bool
hasFastAes() {
    int cpuCount = android_getCpuCount();
    if (cpuCount <= 2) {
        __android_log_print(ANDROID_LOG_DEBUG, "moonlight-jni",
                            "AES capability source=core-limit cores=%d enabled=false",
                            cpuCount);
        return false;
    }

    // Prefer the kernel-provided ELF hardware capability on ARM64. The NDK
    // cpufeatures fallback is retained for older toolchains and other ABIs.
#if defined(__aarch64__) && defined(AT_HWCAP) && defined(HWCAP_AES)
    unsigned long hwcaps = getauxval(AT_HWCAP);
    if (hwcaps != 0) {
        bool enabled = (hwcaps & HWCAP_AES) != 0;
        __android_log_print(ANDROID_LOG_DEBUG, "moonlight-jni",
                            "AES capability source=hwcap cores=%d enabled=%s",
                            cpuCount, enabled ? "true" : "false");
        return enabled;
    }
#endif

    bool enabled;
    const char* source = "cpufeatures";
    switch (android_getCpuFamily()) {
        case ANDROID_CPU_FAMILY_ARM:
            enabled = !!(android_getCpuFeatures() & ANDROID_CPU_ARM_FEATURE_AES);
            break;
        case ANDROID_CPU_FAMILY_ARM64:
            enabled = !!(android_getCpuFeatures() & ANDROID_CPU_ARM64_FEATURE_AES);
            break;
        case ANDROID_CPU_FAMILY_X86:
        case ANDROID_CPU_FAMILY_X86_64:
            enabled = !!(android_getCpuFeatures() & ANDROID_CPU_X86_FEATURE_AES_NI);
            break;
        case ANDROID_CPU_FAMILY_MIPS:
        case ANDROID_CPU_FAMILY_MIPS64:
            enabled = false;
            break;
        default:
            // Assume new architectures will all have crypto acceleration (RISC-V will)
            source = "architecture-default";
            enabled = true;
            break;
    }

    __android_log_print(ANDROID_LOG_DEBUG, "moonlight-jni",
                        "AES capability source=%s cores=%d enabled=%s",
                        source, cpuCount, enabled ? "true" : "false");
    return enabled;
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_startConnection(JNIEnv *env, jclass clazz,
                                                           jstring address, jstring appVersion, jstring gfeVersion,
                                                           jstring rtspSessionUrl, jint serverCodecModeSupport,
                                                           jint width, jint height, jint fps,
                                                           jint bitrate, jint pyroWaveFallbackBitrate,
                                                           jint packetSize, jint streamingRemotely,
                                                           jint audioConfiguration, jint supportedVideoFormats,
                                                           jint clientRefreshRateX100,
                                                           jbyteArray riAesKey, jbyteArray riAesIv,
                                                           jint videoCapabilities,
                                                           jint colorSpace, jint colorRange,
                                                           jint controlPeerTimeoutMs,
                                                           jint clientRoaming,
                                                           jboolean enableTextFocusHints,
                                                           jint videoFecMode, jint videoFecPercentage,
                                                           jint packed444Modes,
                                                           jint frameWarp, jint frameWarpController,
                                                           jboolean launchCurtain) {
    SERVER_INFORMATION serverInfo = {
            .address = (*env)->GetStringUTFChars(env, address, 0),
            .serverInfoAppVersion = (*env)->GetStringUTFChars(env, appVersion, 0),
            .serverInfoGfeVersion = gfeVersion ? (*env)->GetStringUTFChars(env, gfeVersion, 0) : NULL,
            .rtspSessionUrl = rtspSessionUrl ? (*env)->GetStringUTFChars(env, rtspSessionUrl, 0) : NULL,
            .serverCodecModeSupport = serverCodecModeSupport,
    };
    STREAM_CONFIGURATION streamConfig = {
            .width = width,
            .height = height,
            .fps = fps,
            .bitrate = bitrate,
            .pyroWaveFallbackBitrate = pyroWaveFallbackBitrate,
            .packetSize = packetSize,
            .streamingRemotely = streamingRemotely,
            .audioConfiguration = audioConfiguration,
            .supportedVideoFormats = supportedVideoFormats,
            .clientRefreshRateX100 = clientRefreshRateX100,
            .encryptionFlags = ENCFLG_AUDIO,
            .colorSpace = colorSpace,
            .colorRange = colorRange,
            .controlPeerTimeoutMs = controlPeerTimeoutMs,
            .clientRoaming = clientRoaming,
            .enableTextFocusHints = enableTextFocusHints != JNI_FALSE,
            .videoFecMode = videoFecMode,
            .videoFecPercentage = videoFecPercentage,
            .packed444Modes = packed444Modes,
            .frameWarp = frameWarp,
            .frameWarpController = frameWarpController,
            .launchCurtain = launchCurtain != JNI_FALSE,
            // The renderers draw the lens, and take a HUD mask of up to 256 cells across
            .frameWarpFlags = frameWarp != 0 ? LI_FRAME_WARP_FLAG_LENS : 0,
            .frameWarpMaskMaxWidth = frameWarp != 0 ? 256 : 0
    };

    jbyte* riAesKeyBuf = (*env)->GetByteArrayElements(env, riAesKey, NULL);
    memcpy(streamConfig.remoteInputAesKey, riAesKeyBuf, sizeof(streamConfig.remoteInputAesKey));
    (*env)->ReleaseByteArrayElements(env, riAesKey, riAesKeyBuf, JNI_ABORT);

    jbyte* riAesIvBuf = (*env)->GetByteArrayElements(env, riAesIv, NULL);
    memcpy(streamConfig.remoteInputAesIv, riAesIvBuf, sizeof(streamConfig.remoteInputAesIv));
    (*env)->ReleaseByteArrayElements(env, riAesIv, riAesIvBuf, JNI_ABORT);

    BridgeVideoRendererCallbacks.capabilities = videoCapabilities;

    // Enable all encryption features if the platform has fast AES support
    if (hasFastAes()) {
        streamConfig.encryptionFlags = ENCFLG_ALL;
    }

    int ret = LiStartConnection(&serverInfo,
                                &streamConfig,
                                &BridgeConnListenerCallbacks,
                                &BridgeVideoRendererCallbacks,
                                &BridgeAudioRendererCallbacks,
                                NULL, 0,
                                NULL, 0);

    (*env)->ReleaseStringUTFChars(env, address, serverInfo.address);
    (*env)->ReleaseStringUTFChars(env, appVersion, serverInfo.serverInfoAppVersion);
    if (gfeVersion != NULL) {
        (*env)->ReleaseStringUTFChars(env, gfeVersion, serverInfo.serverInfoGfeVersion);
    }
    if (rtspSessionUrl != NULL) {
        (*env)->ReleaseStringUTFChars(env, rtspSessionUrl, serverInfo.rtspSessionUrl);
    }

    return ret;
}