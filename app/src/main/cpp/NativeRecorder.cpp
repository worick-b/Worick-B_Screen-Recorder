#include "NativeRecorder.h"
#include "RecorderGL.h"

#include <android/log.h>
#include <array>
#include <cmath>
#include <cstring>
#include <unistd.h>

namespace {

using EglPresentationTimeFn = EGLBoolean(EGLAPIENTRY*)(EGLDisplay, EGLSurface, EGLnsecsANDROID);
EglPresentationTimeFn g_eglPresentationTime = nullptr;

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "WorickNativeRec", __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "WorickNativeRec", __VA_ARGS__)

namespace WorickNative {

namespace {

constexpr EGLint EGL_RECORDABLE_ANDROID_ATTR = 0x3142;

GLuint CompileShader(GLenum type, std::string_view source) noexcept {
    const GLuint shader = glCreateShader(type);
    if (shader == 0) return 0;

    const char* srcPtr = source.data();
    const GLint srcLen = static_cast<GLint>(source.size());
    glShaderSource(shader, 1, &srcPtr, &srcLen);
    glCompileShader(shader);

    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled != GL_TRUE) {
        std::array<char, 512> logBuf{};
        glGetShaderInfoLog(shader, static_cast<GLsizei>(logBuf.size()), nullptr, logBuf.data());
        LOGE("Falha ao compilar shader: %s", logBuf.data());
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

} // namespace

NativeRecorder::~NativeRecorder() {
    Stop();
}

bool NativeRecorder::Start(int outputFd, const VideoParams& params) {
    if (running_.load() || outputFd < 0) return false;

    params_ = params;
    outputFd_ = dup(outputFd);
    if (outputFd_ < 0) {
        LOGE("Falha ao duplicar FD de saida.");
        return false;
    }

    videoTrackIdx_ = -1;
    addedAudioTracks_ = 0;
    muxerStarted_ = false;
    expectedAudioTracks_ = params_.hasAudio ? (params_.separateAudioTracks ? 2 : 1) : 0;

    muxer_ = AMediaMuxer_new(outputFd_, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
    if (!muxer_) {
        LOGE("AMediaMuxer_new falhou.");
        CleanupResources();
        return false;
    }

    if (!InitVideoEncoder(params_)) {
        CleanupResources();
        return false;
    }

    if (!InitEglAndGl()) {
        CleanupResources();
        return false;
    }

    running_.store(true);
    drainThread_ = std::thread(&NativeRecorder::DrainVideoLoop, this);
    LOGI("NativeRecorder iniciado (%dx%d @ %dfps).", params_.width, params_.height, params_.fps);
    return true;
}

void NativeRecorder::Stop() noexcept {
    if (!running_.exchange(false)) {
        CleanupResources();
        return;
    }

    if (videoCodec_) {
        AMediaCodec_signalEndOfInputStream(videoCodec_);
    }
    if (drainThread_.joinable()) {
        drainThread_.join();
    }
    CleanupResources();
    LOGI("NativeRecorder finalizado com seguranca.");
}

bool NativeRecorder::InitVideoEncoder(const VideoParams& params) {
    videoCodec_ = AMediaCodec_createEncoderByType("video/avc");
    if (!videoCodec_) {
        LOGE("AMediaCodec_createEncoderByType(video/avc) falhou.");
        return false;
    }

    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/avc");
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, params.width);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, params.height);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7F000789); // COLOR_FormatSurface
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, params.bitrateBps);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, params.fps);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);

    const media_status_t cfgStatus = AMediaCodec_configure(
        videoCodec_, fmt, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE
    );
    AMediaFormat_delete(fmt);

    if (cfgStatus != AMEDIA_OK) {
        LOGE("AMediaCodec_configure falhou: %d", static_cast<int>(cfgStatus));
        return false;
    }

    const media_status_t surfStatus = AMediaCodec_createInputSurface(videoCodec_, &inputWindow_);
    if (surfStatus != AMEDIA_OK || !inputWindow_) {
        LOGE("AMediaCodec_createInputSurface falhou: %d", static_cast<int>(surfStatus));
        return false;
    }

    const media_status_t startStatus = AMediaCodec_start(videoCodec_);
    if (startStatus != AMEDIA_OK) {
        LOGE("AMediaCodec_start falhou: %d", static_cast<int>(startStatus));
        return false;
    }

    return true;
}

bool NativeRecorder::InitEglAndGl() {
    eglDisplay_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (eglDisplay_ == EGL_NO_DISPLAY) return false;

    EGLint major = 0;
    EGLint minor = 0;
    if (eglInitialize(eglDisplay_, &major, &minor) != EGL_TRUE) return false;
    g_eglPresentationTime = reinterpret_cast<EglPresentationTimeFn>(
        eglGetProcAddress("eglPresentationTimeANDROID")
    );

    const std::array<EGLint, 13> cfgAttribs{
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RECORDABLE_ANDROID_ATTR, 1,
        EGL_NONE
    };

    EGLConfig eglCfg = nullptr;
    EGLint numConfigs = 0;
    if (eglChooseConfig(eglDisplay_, cfgAttribs.data(), &eglCfg, 1, &numConfigs) != EGL_TRUE || numConfigs < 1) {
        LOGE("eglChooseConfig falhou.");
        return false;
    }

    const std::array<EGLint, 3> ctxAttribs{
        EGL_CONTEXT_CLIENT_VERSION, 3,
        EGL_NONE
    };
    eglContext_ = eglCreateContext(eglDisplay_, eglCfg, EGL_NO_CONTEXT, ctxAttribs.data());
    if (eglContext_ == EGL_NO_CONTEXT) return false;

    eglSurface_ = eglCreateWindowSurface(eglDisplay_, eglCfg, inputWindow_, nullptr);
    if (eglSurface_ == EGL_NO_SURFACE) return false;

    if (eglMakeCurrent(eglDisplay_, eglSurface_, eglSurface_, eglContext_) != EGL_TRUE) {
        return false;
    }

    const GLuint vs = CompileShader(GL_VERTEX_SHADER, WorickGL::VERTEX_SHADER_SRC);
    const GLuint fs = CompileShader(GL_FRAGMENT_SHADER, WorickGL::COMPOSITE_FRAG_SRC);
    if (vs == 0 || fs == 0) return false;

    glProgram_ = glCreateProgram();
    glAttachShader(glProgram_, vs);
    glAttachShader(glProgram_, fs);
    glLinkProgram(glProgram_);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = GL_FALSE;
    glGetProgramiv(glProgram_, GL_LINK_STATUS, &linked);
    if (linked != GL_TRUE) return false;

    return true;
}

void NativeRecorder::UpdateUniforms(const RenderUniforms& uniforms) noexcept {
    std::lock_guard<std::mutex> lock(stateMutex_);
    uniforms_ = uniforms;
}

void NativeRecorder::SetScreenTransform(const std::array<float, 16>& mat) noexcept {
    std::lock_guard<std::mutex> lock(stateMutex_);
    screenMat_ = mat;
}

void NativeRecorder::SetCamTransform(const std::array<float, 16>& mat) noexcept {
    std::lock_guard<std::mutex> lock(stateMutex_);
    camMat_ = mat;
}

void NativeRecorder::RenderVideoFrame(int64_t ptsNs, bool, bool) {
    if (!running_.load() || eglDisplay_ == EGL_NO_DISPLAY) return;

    if (vao_ == 0) {
        constexpr std::array<float, 16> quadVerts{
            -1.0f, -1.0f, 0.0f, 0.0f,
             1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f,  1.0f, 0.0f, 1.0f,
             1.0f,  1.0f, 1.0f, 1.0f
        };
        glGenVertexArrays(1, &vao_);
        glGenBuffers(1, &vbo_);
        glBindVertexArray(vao_);
        glBindBuffer(GL_ARRAY_BUFFER, vbo_);
        glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(quadVerts.size() * sizeof(float)), quadVerts.data(), GL_STATIC_DRAW);

        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), nullptr);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<const void*>(2 * sizeof(float)));

        std::array<GLuint, 2> texIds{};
        glGenTextures(2, texIds.data());
        screenTexId_ = std::get<0>(texIds);
        camTexId_ = std::get<1>(texIds);

        for (const GLuint texId : texIds) {
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
    }

    RenderUniforms u{};
    std::array<float, 16> sMat{};
    std::array<float, 16> cMat{};
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        u = uniforms_;
        sMat = screenMat_;
        cMat = camMat_;
    }

    glViewport(0, 0, params_.width, params_.height);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    glUseProgram(glProgram_);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, screenTexId_);
    glUniform1i(glGetUniformLocation(glProgram_, "uScreenTex"), 0);

    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, camTexId_);
    glUniform1i(glGetUniformLocation(glProgram_, "uCamTex"), 1);

    glUniformMatrix4fv(glGetUniformLocation(glProgram_, "uScreenSTMatrix"), 1, GL_FALSE, sMat.data());
    glUniformMatrix4fv(glGetUniformLocation(glProgram_, "uCamSTMatrix"), 1, GL_FALSE, cMat.data());
    glUniform1i(glGetUniformLocation(glProgram_, "uCamEnabled"), u.camEnabled ? 1 : 0);
    glUniform1i(glGetUniformLocation(glProgram_, "uCamMirror"), u.camMirror ? 1 : 0);
    glUniform4f(glGetUniformLocation(glProgram_, "uCamRect"), u.camX, u.camY, u.camW, u.camH);
    glUniform2f(glGetUniformLocation(glProgram_, "uCamTilt"), u.camTiltX, u.camTiltY);
    glUniform1f(glGetUniformLocation(glProgram_, "uCamRotateRad"), u.camRotateRad);
    glUniform1f(glGetUniformLocation(glProgram_, "uCamZoom"), u.camZoom);
    glUniform1f(glGetUniformLocation(glProgram_, "uCornerRadius"), u.cornerRadius);
    glUniform1f(glGetUniformLocation(glProgram_, "uBorderWidth"), 0.004f);

    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    if (g_eglPresentationTime) {
        g_eglPresentationTime(eglDisplay_, eglSurface_, static_cast<EGLnsecsANDROID>(ptsNs));
    }
    eglSwapBuffers(eglDisplay_, eglSurface_);
}

void NativeRecorder::AddTrackAndMaybeStart(AMediaFormat* fmt, bool isVideo) {
    std::lock_guard<std::mutex> lock(muxerMutex_);
    if (!muxer_ || !fmt) return;

    const ssize_t idx = AMediaMuxer_addTrack(muxer_, fmt);
    if (isVideo) {
        videoTrackIdx_ = idx;
    } else {
        ++addedAudioTracks_;
    }

    if (!muxerStarted_ && videoTrackIdx_ >= 0 && addedAudioTracks_ >= expectedAudioTracks_) {
        if (AMediaMuxer_start(muxer_) == AMEDIA_OK) {
            muxerStarted_ = true;
            LOGI("AMediaMuxer iniciado com sucesso.");
        }
    }
}

void NativeRecorder::DrainVideoLoop() {
    AMediaCodecBufferInfo info{};
    while (running_.load()) {
        const ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(videoCodec_, &info, 10000);
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat* outFmt = AMediaCodec_getOutputFormat(videoCodec_);
            AddTrackAndMaybeStart(outFmt, true);
            if (outFmt) AMediaFormat_delete(outFmt);
        } else if (outIdx >= 0) {
            size_t bufSize = 0;
            uint8_t* outBuf = AMediaCodec_getOutputBuffer(videoCodec_, static_cast<size_t>(outIdx), &bufSize);
            const bool isConfig = (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) != 0;

            if (outBuf && info.size > 0 && !isConfig) {
                std::lock_guard<std::mutex> lock(muxerMutex_);
                if (muxerStarted_ && videoTrackIdx_ >= 0) {
                    AMediaMuxer_writeSampleData(muxer_, static_cast<size_t>(videoTrackIdx_), outBuf, &info);
                }
            }
            AMediaCodec_releaseOutputBuffer(videoCodec_, static_cast<size_t>(outIdx), false);
            if ((info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0) {
                break;
            }
        }
    }
}

void NativeRecorder::PushAudioPcm(const std::vector<float>&,
                                  const std::vector<float>&,
                                  int64_t,
                                  const WorickAudio::EqParams&) {
    // Reservado para integracao direta com AAudio / AMediaCodec AAC nativo
}

void NativeRecorder::CleanupResources() noexcept {
    if (eglDisplay_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(eglDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (vao_ != 0) {
            glDeleteVertexArrays(1, &vao_);
            vao_ = 0;
        }
        if (vbo_ != 0) {
            glDeleteBuffers(1, &vbo_);
            vbo_ = 0;
        }
        if (glProgram_ != 0) {
            glDeleteProgram(glProgram_);
            glProgram_ = 0;
        }
        if (eglSurface_ != EGL_NO_SURFACE) {
            eglDestroySurface(eglDisplay_, eglSurface_);
            eglSurface_ = EGL_NO_SURFACE;
        }
        if (eglContext_ != EGL_NO_CONTEXT) {
            eglDestroyContext(eglDisplay_, eglContext_);
            eglContext_ = EGL_NO_CONTEXT;
        }
        eglTerminate(eglDisplay_);
        eglDisplay_ = EGL_NO_DISPLAY;
    }

    if (videoCodec_) {
        AMediaCodec_stop(videoCodec_);
        AMediaCodec_delete(videoCodec_);
        videoCodec_ = nullptr;
    }
    if (inputWindow_) {
        ANativeWindow_release(inputWindow_);
        inputWindow_ = nullptr;
    }
    {
        std::lock_guard<std::mutex> lock(muxerMutex_);
        if (muxer_) {
            if (muxerStarted_) {
                AMediaMuxer_stop(muxer_);
            }
            AMediaMuxer_delete(muxer_);
            muxer_ = nullptr;
        }
        muxerStarted_ = false;
    }
    if (outputFd_ >= 0) {
        close(outputFd_);
        outputFd_ = -1;
    }
}

} // namespace WorickNative

