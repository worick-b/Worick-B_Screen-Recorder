#include <jni.h>
#include <array>
#include <cmath>
#include <memory>
#include <mutex>

#include "NativeRecorder.h"

namespace {

std::mutex g_recMutex;
std::unique_ptr<WorickNative::NativeRecorder> g_recorder;

std::array<float, 16> CopyMatrixFromJni(JNIEnv* env, jfloatArray arr) noexcept {
    std::array<float, 16> out{
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 0.0f, 1.0f
    };
    if (env && arr && env->GetArrayLength(arr) >= 16) {
        env->GetFloatArrayRegion(arr, 0, 16, out.data());
    }
    return out;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_worickb_screenrecorder_Mp4RecordingSession_nativeStart(
    JNIEnv*, jobject,
    jint fd, jint width, jint height, jint fps, jint bitrateBps
) {
    std::lock_guard<std::mutex> lock(g_recMutex);
    g_recorder = std::make_unique<WorickNative::NativeRecorder>();

    WorickNative::VideoParams params{};
    params.width = width;
    params.height = height;
    params.fps = fps;
    params.bitrateBps = bitrateBps;
    params.hasAudio = false; // O muxer de video nativo inicia imediato na GPU
    params.separateAudioTracks = false;

    if (!g_recorder->Start(fd, params)) {
        g_recorder.reset();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_worickb_screenrecorder_Mp4RecordingSession_nativeGetScreenTexId(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_recMutex);
    return g_recorder ? static_cast<jint>(g_recorder->GetScreenTextureId()) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_worickb_screenrecorder_Mp4RecordingSession_nativeGetCamTexId(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_recMutex);
    return g_recorder ? static_cast<jint>(g_recorder->GetCamTextureId()) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_Mp4RecordingSession_nativeRenderFrame(
    JNIEnv* env, jobject,
    jlong ptsNs,
    jfloatArray screenMat,
    jfloatArray camMat,
    jboolean camEnabled,
    jboolean camMirror,
    jfloat camX, jfloat camY, jfloat camW, jfloat camH,
    jfloat camTiltX, jfloat camTiltY,
    jfloat camRotateDeg, jfloat camZoom, jfloat cornerRadius
) {
    std::lock_guard<std::mutex> lock(g_recMutex);
    if (!g_recorder || !g_recorder->IsRunning()) return;

    WorickNative::RenderUniforms u{};
    u.camEnabled = (camEnabled == JNI_TRUE);
    u.camMirror = (camMirror == JNI_TRUE);
    u.camX = camX;
    u.camY = camY;
    u.camW = camW;
    u.camH = camH;
    u.camTiltX = camTiltX;
    u.camTiltY = camTiltY;
    u.camRotateRad = camRotateDeg * 0.0174532925f;
    u.camZoom = camZoom;
    u.cornerRadius = cornerRadius;

    g_recorder->UpdateUniforms(u);
    g_recorder->SetScreenTransform(CopyMatrixFromJni(env, screenMat));
    g_recorder->SetCamTransform(CopyMatrixFromJni(env, camMat));
    g_recorder->RenderVideoFrame(static_cast<int64_t>(ptsNs), true, u.camEnabled);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_Mp4RecordingSession_nativeStop(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_recMutex);
    if (g_recorder) {
        g_recorder->Stop();
        g_recorder.reset();
    }
}

