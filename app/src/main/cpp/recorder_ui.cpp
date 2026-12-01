#include <jni.h>
#include <android/log.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

#include "nanovg.h"
#include "nanovg_gl.h"
#include "ShawarmaIcons.h"
#include "ShawarmaUI_Android.h"
#include "AudioEQ.h"
#include "RecorderGL.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "WorickRecorder", __VA_ARGS__)

struct RecorderConfig {
    int resIndex = 1;                // 0=480p, 1=720p, 2=1080p, 3=Nativa
    int fpsIndex = 1;                // 0=24fps, 1=30fps, 2=60fps
    float bitrateMbps = 4.0f;        // 1.0 .. 25.0 Mbps
    bool separateAudioTracks = true; // true = 2 faixas AAC (Jogo + Mic), false = Mixado
    bool floatingBubble = true;      // Bolinha flutuante invisivel no video
    int replaySeconds = 30;

    bool camEnabled = true;
    int camFacing = 1;               // 0 = Frontal, 1 = Traseira
    bool camLockAEAF = true;
    bool camMirror = false;
    float camX = 0.03f;
    float camY = 0.05f;
    float camScale = 0.28f;
    float camTiltX = 0.0f;
    float camTiltY = 0.0f;
    float camRotateDeg = 0.0f;
    float camZoom = 1.0f;
    float camRoundness = 0.18f;

    int micSourceIndex = 1;          // 0=Auto, 1=Headset P2 TRRS / USB, 2=Mic Interno
    bool captureGameAudio = true;
    bool captureMicAudio = true;
    WorickAudio::EqParams eq{};

    int pcLinkMode = 0;              // 0 = USB Direto (AOA), 1 = Ancoragem USB / Rede
    int pcPort = 5555;
};

namespace {

NVGcontext* g_vg = nullptr;
ShawarmaUI::Context g_ui;
JavaVM* g_jvm = nullptr;
jobject g_activityObj = nullptr;
int g_winW = 1080;
int g_winH = 2400;
float g_density = 2.625f;
int g_activeTab = 0;
bool g_isRecording = false;
bool g_isStreamingPC = false;
RecorderConfig g_cfg{};

std::string FmtStr(const char* fmt, float val) {
    std::array<char, 128> buf{};
    std::snprintf(buf.data(), buf.size(), fmt, val);
    return std::string(buf.data());
}

std::string IconLabel(std::string_view iconUtf8, std::string_view label) {
    std::string out(iconUtf8);
    out.append("  ");
    out.append(label);
    return out;
}

class JniEnvGuard {
public:
    JniEnvGuard() noexcept {
        if (!g_jvm) return;
        const jint status = g_jvm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (status == JNI_EDETACHED) {
            if (g_jvm->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
                attached_ = true;
            }
        }
    }
    ~JniEnvGuard() {
        if (attached_ && g_jvm) {
            g_jvm->DetachCurrentThread();
        }
    }
    [[nodiscard]] JNIEnv* Get() const noexcept { return env_; }
private:
    JNIEnv* env_ = nullptr;
    bool attached_ = false;
};

void callJavaAction(const char* methodName) {
    if (!g_activityObj) return;
    JniEnvGuard guard;
    JNIEnv* env = guard.Get();
    if (!env) return;

    jclass cls = env->GetObjectClass(g_activityObj);
    if (!cls) return;
    jmethodID mid = env->GetMethodID(cls, methodName, "()V");
    if (mid) {
        env->CallVoidMethod(g_activityObj, mid);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(cls);
}

void syncConfigToJava() {
    if (!g_activityObj) return;
    JniEnvGuard guard;
    JNIEnv* env = guard.Get();
    if (!env) return;

    jclass cls = env->GetObjectClass(g_activityObj);
    if (!cls) return;
    jmethodID mid = env->GetMethodID(
        cls,
        "applyNativeConfig",
        "(IIFZZZIIZZFFFFFFFIZZZFFFFFFII)V"
    );
    if (mid) {
        env->CallVoidMethod(
            g_activityObj, mid,
            g_cfg.resIndex, g_cfg.fpsIndex, g_cfg.bitrateMbps,
            static_cast<jboolean>(g_cfg.separateAudioTracks ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(g_cfg.floatingBubble ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(g_cfg.camEnabled ? JNI_TRUE : JNI_FALSE),
            g_cfg.camFacing, g_cfg.micSourceIndex,
            static_cast<jboolean>(g_cfg.camLockAEAF ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(g_cfg.camMirror ? JNI_TRUE : JNI_FALSE),
            g_cfg.camX, g_cfg.camY, g_cfg.camScale,
            g_cfg.camTiltX, g_cfg.camTiltY, g_cfg.camRotateDeg, g_cfg.camZoom,
            static_cast<jint>(g_cfg.camRoundness * 100.0f),
            static_cast<jboolean>(g_cfg.captureGameAudio ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(g_cfg.captureMicAudio ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(g_cfg.eq.enabled ? JNI_TRUE : JNI_FALSE),
            g_cfg.eq.gameGainDb, g_cfg.eq.micGainDb, g_cfg.eq.noiseGateDb,
            g_cfg.eq.lowMidGainDb, g_cfg.eq.presenceGainDb, g_cfg.eq.airGainDb,
            g_cfg.pcLinkMode, g_cfg.pcPort
        );
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(cls);
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeInit(JNIEnv* env, jobject thiz, float density) {
    env->GetJavaVM(&g_jvm);
    if (g_activityObj) {
        env->DeleteGlobalRef(g_activityObj);
    }
    g_activityObj = env->NewGlobalRef(thiz);
    g_density = (density > 0.5f) ? density : 2.5f;

    if (g_vg) {
        nvgDeleteGLES3(g_vg);
        g_vg = nullptr;
    }
    g_ui = ShawarmaUI::Context{};
    g_vg = nvgCreateGLES3(NVG_ANTIALIAS | NVG_STENCIL_STROKES);
    if (g_vg) {
        g_ui.InitGLES3(g_vg, g_density);
        g_ui.LoadIconFontFromMemory(
            ShawarmaUI::kIconFontTTF.data(),
            static_cast<int>(ShawarmaUI::kIconFontTTF.size())
        );
        g_ui.ApplyTheme(ShawarmaUI::Theme::TealGold);
    }
    syncConfigToJava();
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeResize(JNIEnv*, jobject, jint w, jint h) {
    g_winW = w;
    g_winH = h;
    glViewport(0, 0, w, h);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeTouch(JNIEnv*, jobject, jint action, jfloat x, jfloat y) {
    const int ix = static_cast<int>(x);
    const int iy = static_cast<int>(y);
    if (action == 0) g_ui.OnTouchDown(ix, iy);
    else if (action == 1) g_ui.OnTouchUp(ix, iy);
    else if (action == 2) g_ui.OnTouchMove(ix, iy);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeSetState(JNIEnv*, jobject, jboolean recording, jboolean streamingPc) {
    g_isRecording = (recording == JNI_TRUE);
    g_isStreamingPC = (streamingPc == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeRender(JNIEnv*, jobject) {
    if (!g_vg || g_winW <= 0 || g_winH <= 0) return;

    g_ui.BeginFrame(g_winW, g_winH);

    const ShawarmaUI::Color accentCol    = g_ui.style.accent;
    const ShawarmaUI::Color neutralBtn   = g_ui.style.secondaryBtn;
    const ShawarmaUI::Color neutralHover = g_ui.style.secondaryBtnHover;
    const ShawarmaUI::Color redDanger(185, 36, 54);
    const ShawarmaUI::Color redDangerHover(215, 48, 68);

    bool changed = false;
    const float availDp = (g_ui.dpiScale > 0.0f) ? (g_ui.GetAvailWidth() / g_ui.dpiScale) : 360.0f;

    g_ui.TextColored(accentCol, IconLabel(ShawarmaIcons::Video, "WORICK B. SCREEN RECORDER"), true);
    g_ui.TextColored(g_ui.style.textDim, "GPU OpenGL ES 3.0  •  Facecam 3D  •  EQ Biquad  •  Webcam PC");
    g_ui.Spacing(4);

    constexpr int replayW = 122;
    const int mainW = std::max(140, static_cast<int>(availDp - replayW - g_ui.style.itemSpacingX));
    if (g_isRecording) {
        if (g_ui.Button(IconLabel(ShawarmaIcons::Square, "PARAR GRAVACAO"), mainW, 44, redDanger, redDangerHover)) {
            callJavaAction("toggleRecordingFromNative");
        }
    } else {
        if (g_ui.Button(IconLabel(ShawarmaIcons::Play, "INICIAR GRAVACAO"), mainW, 44)) {
            callJavaAction("toggleRecordingFromNative");
        }
    }
    g_ui.SameLine();
    if (g_ui.Button(IconLabel(ShawarmaIcons::RotateCcw, "REPLAY 30s"), replayW, 44, neutralBtn, neutralHover)) {
        callJavaAction("saveInstantReplayFromNative");
    }

    g_ui.Spacing(4);

    const std::vector<std::string> tabs = {
        IconLabel(ShawarmaIcons::Film, "Video"),
        IconLabel(ShawarmaIcons::Camera, "Camera"),
        IconLabel(ShawarmaIcons::Mic, "Audio EQ"),
        IconLabel(ShawarmaIcons::Zap, "Webcam PC")
    };
    g_ui.TabBar(g_activeTab, tabs, 38);
    g_ui.Spacing(4);

    if (g_activeTab == 0) {
        if (auto pVid = g_ui.Panel("Configuracoes de Video & Gravacao", accentCol)) {
            g_ui.Text("Resolucao de Saida:", true);
            const std::vector<std::string> resLabels = {"480p", "720p (Ideal)", "1080p", "Nativa"};
            if (g_ui.SegmentedControl(g_cfg.resIndex, resLabels, -1, 36)) changed = true;

            g_ui.Text("Taxa de Quadros (FPS):", true);
            const std::vector<std::string> fpsLabels = {"24 FPS", "30 FPS", "60 FPS"};
            if (g_ui.SegmentedControl(g_cfg.fpsIndex, fpsLabels, -1, 36)) changed = true;

            const std::string sMbps = FmtStr("Bitrate: %.1f Mbps (H.264 Hardware)", g_cfg.bitrateMbps);
            if (g_ui.SliderFloat(g_cfg.bitrateMbps, 1.0f, 25.0f, -1, 32, sMbps)) changed = true;

            if (g_ui.ToggleSwitch("Faixas de Audio Separadas (Jogo | Mic)", g_cfg.separateAudioTracks)) changed = true;
            if (g_ui.ToggleSwitch("Bolinha Flutuante Retratil (Oculta no Video)", g_cfg.floatingBubble)) changed = true;
        }
    } else if (g_activeTab == 1) {
        if (auto pCam = g_ui.Panel("Facecam 3D & Perspectiva Hardware", accentCol)) {
            if (g_ui.ToggleSwitch("Ativar Facecam na Gravacao", g_cfg.camEnabled)) changed = true;

            const std::vector<std::string> camModes = {"Camera Frontal", "Camera Traseira (HD)"};
            if (g_ui.SegmentedControl(g_cfg.camFacing, camModes, -1, 36)) changed = true;

            if (g_ui.ToggleSwitch("Travar Foco / Brilho (AE/AF Lock)", g_cfg.camLockAEAF)) changed = true;
            if (g_ui.ToggleSwitch("Espelhar Horizontalmente", g_cfg.camMirror)) changed = true;

            const std::string sTiltX = FmtStr("Perspectiva Horizontal X: %.2f", g_cfg.camTiltX);
            if (g_ui.SliderFloat(g_cfg.camTiltX, -0.45f, 0.45f, -1, 30, sTiltX)) changed = true;

            const std::string sTiltY = FmtStr("Perspectiva Vertical Y: %.2f", g_cfg.camTiltY);
            if (g_ui.SliderFloat(g_cfg.camTiltY, -0.45f, 0.45f, -1, 30, sTiltY)) changed = true;

            const std::string sRot = FmtStr("Rotacao Livre: %.0f deg", g_cfg.camRotateDeg);
            if (g_ui.SliderFloat(g_cfg.camRotateDeg, -180.0f, 180.0f, -1, 30, sRot)) changed = true;

            const std::string sZoom = FmtStr("Zoom da Camera: %.2fx", g_cfg.camZoom);
            if (g_ui.SliderFloat(g_cfg.camZoom, 1.0f, 3.0f, -1, 30, sZoom)) changed = true;
        }
    } else if (g_activeTab == 2) {
        if (auto pAud = g_ui.Panel("Mixagem & Equalizador Parametrico Biquad", accentCol)) {
            g_ui.Text("Entrada de Microfone:", true);
            const std::vector<std::string> micLabels = {"Auto", "Headset P2 / USB", "Mic Interno"};
            if (g_ui.SegmentedControl(g_cfg.micSourceIndex, micLabels, -1, 36)) changed = true;

            if (g_ui.ToggleSwitch("Capturar Audio Interno do Jogo", g_cfg.captureGameAudio)) changed = true;
            if (g_ui.ToggleSwitch("Capturar Microfone", g_cfg.captureMicAudio)) changed = true;

            const std::string sGame = FmtStr("Volume do Jogo: %+.1f dB", g_cfg.eq.gameGainDb);
            if (g_ui.SliderFloat(g_cfg.eq.gameGainDb, -24.0f, 6.0f, -1, 30, sGame)) changed = true;

            const std::string sMic = FmtStr("Ganho do Microfone: %+.1f dB", g_cfg.eq.micGainDb);
            if (g_ui.SliderFloat(g_cfg.eq.micGainDb, -12.0f, 18.0f, -1, 30, sMic)) changed = true;

            g_ui.Separator();
            if (g_ui.ToggleSwitch("Equalizador 5 Bandas + Noise Gate", g_cfg.eq.enabled)) changed = true;

            const std::string sGate = FmtStr("Noise Gate (Corte Ruido): %.0f dB", g_cfg.eq.noiseGateDb);
            if (g_ui.SliderFloat(g_cfg.eq.noiseGateDb, -70.0f, -20.0f, -1, 30, sGate)) changed = true;

            const std::string sLow = FmtStr("EQ Corpo Voz (200 Hz): %+.1f dB", g_cfg.eq.lowMidGainDb);
            if (g_ui.SliderFloat(g_cfg.eq.lowMidGainDb, -12.0f, 12.0f, -1, 30, sLow)) changed = true;

            const std::string sPres = FmtStr("EQ Clareza / Presenca (3.5 kHz): %+.1f dB", g_cfg.eq.presenceGainDb);
            if (g_ui.SliderFloat(g_cfg.eq.presenceGainDb, -12.0f, 12.0f, -1, 30, sPres)) changed = true;

            const std::string sAir = FmtStr("EQ Brilho (9 kHz): %+.1f dB", g_cfg.eq.airGainDb);
            if (g_ui.SliderFloat(g_cfg.eq.airGainDb, -12.0f, 12.0f, -1, 30, sAir)) changed = true;
        }
    } else {
        if (auto pPc = g_ui.Panel("Webcam USB / Rede para PC (Sem ADB)", accentCol)) {
            const std::vector<std::string> linkModes = {"USB Direto (AOA)", "Ancoragem USB / Rede"};
            if (g_ui.SegmentedControl(g_cfg.pcLinkMode, linkModes, -1, 36)) changed = true;

            g_ui.TextWrapped("• Usa a Camera Traseira ou Frontal ja com o ajuste de angulo e zoom 3D.", g_ui.style.textDim);
            g_ui.TextWrapped("• Nao exige Opcoes de Desenvolvedor, ADB nem internet ativa.", g_ui.style.textDim);
            g_ui.Spacing(6);

            if (g_isStreamingPC) {
                if (g_ui.Button(IconLabel(ShawarmaIcons::Square, "PARAR TRANSMISSAO WEBCAM PC"), -1, 44, redDanger, redDangerHover)) {
                    callJavaAction("togglePcWebcamFromNative");
                }
            } else {
                if (g_ui.Button(IconLabel(ShawarmaIcons::Play, "INICIAR WEBCAM PC (PORTA 5555)"), -1, 44)) {
                    callJavaAction("togglePcWebcamFromNative");
                }
            }
        }
    }

    if (changed) {
        syncConfigToJava();
    }

    g_ui.EndFrame();
}
