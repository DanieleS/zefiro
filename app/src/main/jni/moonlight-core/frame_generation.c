// Client-side frame generation (FrameGenerator.java): the Adreno driver's GL_QCOM_frame_extrapolation predicts a frame from the
// two newest pictures of the game. Everything runs on the GL thread of GlesUpscaler, with its context current.
#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <string.h>

// void glExtrapolateTex2DQCOM(GLuint src1, GLuint src2, GLuint output, GLfloat scaleFactor)
typedef void (*ExtrapolateTex2D)(GLuint, GLuint, GLuint, GLfloat);
static ExtrapolateTex2D extrapolate = NULL;

// Whether the current context offers frame extrapolation (its entry point loaded).
JNIEXPORT jboolean JNICALL Java_com_limelight_binding_video_FrameGenerator_nativeInit(JNIEnv *env, jclass clazz) {
    const char *extensions = (const char *) glGetString(GL_EXTENSIONS);
    jboolean offered = JNI_FALSE;
    extrapolate = NULL;
    if (extensions && strstr(extensions, "GL_QCOM_frame_extrapolation")) {
        extrapolate = (ExtrapolateTex2D) eglGetProcAddress("glExtrapolateTex2DQCOM");
        offered = extrapolate != NULL;
    }
    __android_log_print(ANDROID_LOG_INFO, "FrameGen", "frame extrapolation %s", offered ? "loaded" : "not offered");
    return offered;
}

// output = the frame [scale] source intervals after newer, predicted from older and newer; all three textures have the same
// size and internal format. Returns the GL error after the call (0 when it was accepted), -1 without the extension.
JNIEXPORT jint JNICALL Java_com_limelight_binding_video_FrameGenerator_nativeExtrapolate(JNIEnv *env, jclass clazz,
        jint older, jint newer, jint output, jfloat scale) {
    if (!extrapolate) return -1;
    extrapolate((GLuint) older, (GLuint) newer, (GLuint) output, scale);
    return (jint) glGetError();
}
