#pragma once

#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

#include "AudioEQ.h"

namespace WorickNative {

struct VideoParams {
    int width = 720;
    int height = 1280;
    int fps = 30;
    int bitrateBps = 4000000;
    bool hasAudio = true;
    bool separateAudioTracks = false;
};

struct RenderUniforms {
    bool camEnabled = false;
    bool camMirror = false;
    float camX = 0.03f;
    float camY = 0.05f;
    float camW = 0.28f;
    float camH = 0.21f;
    float camTiltX = 0.0f;
    float camTiltY = 0.0f;
    float camRotateRad = 0.0f;
    float camZoom = 1.0f;
    float cornerRadius = 0.18f;
};

class NativeRecorder {
public:
    NativeRecorder() noexcept = default;
    ~NativeRecorder();

    NativeRecorder(const NativeRecorder&) = delete;
    NativeRecorder& operator=(const NativeRecorder&) = delete;

    [[nodiscard]] bool Start(int outputFd, const VideoParams& params);
    void Stop() noexcept;

    void UpdateUniforms(const RenderUniforms& uniforms) noexcept;
    void SetScreenTransform(const std::array<float, 16>& mat) noexcept;
    void SetCamTransform(const std::array<float, 16>& mat) noexcept;

    [[nodiscard]] GLuint GetScreenTextureId() const noexcept { return screenTexId_; }
    [[nodiscard]] GLuint GetCamTextureId() const noexcept { return camTexId_; }
    [[nodiscard]] bool IsRunning() const noexcept { return running_.load(); }

    void RenderVideoFrame(int64_t ptsNs, bool screenUpdated, bool camUpdated);
    void PushAudioPcm(const std::vector<float>& gamePcm,
                      const std::vector<float>& micPcm,
                      int64_t ptsUs,
                      const WorickAudio::EqParams& eqParams);

private:
    bool InitVideoEncoder(const VideoParams& params);
    bool InitEglAndGl();
    void DrainVideoLoop();
    void AddTrackAndMaybeStart(AMediaFormat* fmt, bool isVideo);
    void CleanupResources() noexcept;

    VideoParams params_{};
    int outputFd_ = -1;

    AMediaMuxer* muxer_ = nullptr;
    AMediaCodec* videoCodec_ = nullptr;
    ANativeWindow* inputWindow_ = nullptr;

    EGLDisplay eglDisplay_ = EGL_NO_DISPLAY;
    EGLContext eglContext_ = EGL_NO_CONTEXT;
    EGLSurface eglSurface_ = EGL_NO_SURFACE;

    GLuint glProgram_ = 0;
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    GLuint screenTexId_ = 0;
    GLuint camTexId_ = 0;

    std::mutex stateMutex_;
    RenderUniforms uniforms_{};
    std::array<float, 16> screenMat_{
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 0.0f, 1.0f
    };
    std::array<float, 16> camMat_{
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 0.0f, 1.0f
    };

    std::mutex muxerMutex_;
    ssize_t videoTrackIdx_ = -1;
    int expectedAudioTracks_ = 0;
    int addedAudioTracks_ = 0;
    bool muxerStarted_ = false;

    std::atomic<bool> running_{false};
    std::thread drainThread_;
};

} // namespace WorickNative
