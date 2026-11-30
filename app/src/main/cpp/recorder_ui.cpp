#include <jni.h>
#include <android/log.h>
#include <GLES3/gl3.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <array>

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

static NVGcontext* g_vg = nullptr;
static JavaVM* g_jvm = nullptr;
static jobject g_activityObj = nullptr;
static int g_winW = 1080;
static int g_winH = 2400;
static float g_density = 2.625f;
static int g_activeTab = 0;
static bool g_isRecording = false;
static bool g_isStreamingPC = false;
static RecorderConfig g_cfg{};

static std::string FmtStr(const char* fmt, float val) {
    std::array<char, 128> buf{};
    std::snprintf(buf.data(), buf.size(), fmt, val);
    return std::string(buf.data());
}

static void callJavaAction(const char* methodName) {
    if (!g_jvm || !g_activityObj) return;
    JNIEnv* env = nullptr;
    if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
    jclass cls = env->GetObjectClass(g_activityObj);
    jmethodID mid = env->GetMethodID(cls, methodName, "()V");
    if (mid) env->CallVoidMethod(g_activityObj, mid);
    env->DeleteLocalRef(cls);
}

static void syncConfigToJava() {
    if (!g_jvm || !g_activityObj) return;
    JNIEnv* env = nullptr;
    if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
    jclass cls = env->GetObjectClass(g_activityObj);
    jmethodID mid = env->GetMethodID(
        cls,
        "applyNativeConfig",
        "(IIFZZZIIZZFFFFFFFIZZZFFFFFFII)V"
    );
    if (mid) {
        env->CallVoidMethod(
            g_activityObj, mid,
            g_cfg.resIndex, g_cfg.fpsIndex, g_cfg.bitrateMbps,
            (jboolean)g_cfg.separateAudioTracks, (jboolean)g_cfg.floatingBubble,
            (jboolean)g_cfg.camEnabled, g_cfg.camFacing, g_cfg.micSourceIndex,
            (jboolean)g_cfg.camLockAEAF, (jboolean)g_cfg.camMirror,
            g_cfg.camX, g_cfg.camY, g_cfg.camScale,
            g_cfg.camTiltX, g_cfg.camTiltY, g_cfg.camRotateDeg, g_cfg.camZoom,
            (jint)(g_cfg.camRoundness * 100.0f),
            (jboolean)g_cfg.captureGameAudio, (jboolean)g_cfg.captureMicAudio,
            (jboolean)g_cfg.eq.enabled,
            g_cfg.eq.gameGainDb, g_cfg.eq.micGainDb, g_cfg.eq.noiseGateDb,
            g_cfg.eq.lowMidGainDb, g_cfg.eq.presenceGainDb, g_cfg.eq.airGainDb,
            g_cfg.pcLinkMode, g_cfg.pcPort
        );
    }
    env->DeleteLocalRef(cls);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeInit(JNIEnv* env, jobject thiz, float density) {
    env->GetJavaVM(&g_jvm);
    if (g_activityObj) env->DeleteGlobalRef(g_activityObj);
    g_activityObj = env->NewGlobalRef(thiz);
    g_density = density > 0.5f ? density : 2.5f;

    if (!g_vg) {
        g_vg = nvgCreateGLES3(NVG_ANTIALIAS | NVG_STENCIL_STROKES);
        ShawarmaUI::InitAndroid(g_vg, g_density);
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
    ShawarmaUI::OnTouch(action, x, y);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeSetState(JNIEnv*, jobject, jboolean recording, jboolean streamingPc) {
    g_isRecording = (recording == JNI_TRUE);
    g_isStreamingPC = (streamingPc == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_worickb_screenrecorder_MainActivity_nativeRender(JNIEnv*, jobject) {
    if (!g_vg) return;

    glClearColor(0.055f, 0.066f, 0.086f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);

    nvgBeginFrame(g_vg, (float)g_winW, (float)g_winH, g_density);
    ShawarmaUI::BeginFrame((float)g_winW, (float)g_winH, g_density);

    float pad = 16.0f * g_density;
    float curY = 20.0f * g_density;
    float contentW = (float)g_winW - pad * 2.0f;
    bool changed = false;

    ShawarmaUI::Label(pad, curY, "WORICK B. SCREEN RECORDER", 18.0f * g_density, true);
    curY += 24.0f * g_density;
    ShawarmaUI::Label(pad, curY, "GPU OpenGL ES 3.0  •  Facecam 3D  •  EQ Biquad  •  Webcam PC", 11.5f * g_density, false);
    curY += 26.0f * g_density;

    float btnH = 46.0f * g_density;
    float mainBtnW = contentW * 0.66f;
    if (ShawarmaUI::Button(pad, curY, mainBtnW, btnH,
            g_isRecording ? "PARAR GRAVAÇÃO" : "INICIAR GRAVAÇÃO",
            g_isRecording ? ShawarmaIcons::ICON_STOP : ShawarmaIcons::ICON_PLAY,
            true)) {
        callJavaAction("toggleRecordingFromNative");
    }
    if (ShawarmaUI::Button(pad + mainBtnW + 8.0f * g_density, curY, contentW - mainBtnW - 8.0f * g_density, btnH,
            "REPLAY 30s", ShawarmaIcons::ICON_REFRESH, false)) {
        callJavaAction("saveInstantReplayFromNative");
    }
    curY += btnH + 14.0f * g_density;

    const std::array<const char*, 4> tabs = {"Vídeo", "Câmera", "Áudio EQ", "Webcam PC"};
    float tabW = contentW / 4.0f;
    float tabH = 36.0f * g_density;
    for (int i = 0; i < 4; ++i) {
        if (ShawarmaUI::Button(pad + i * tabW, curY, tabW - 4.0f * g_density, tabH, tabs.at(i), -1, g_activeTab == i)) {
            g_activeTab = i;
        }
    }
    curY += tabH + 16.0f * g_density;

    float rowH = 38.0f * g_density;
    float gap = 10.0f * g_density;

    if (g_activeTab == 0) {
        const std::array<const char*, 4> resLabels = {"480p", "720p (Ideal)", "1080p", "Nativa"};
        ShawarmaUI::Label(pad, curY, "Resolução de Saída:", 13.0f * g_density, true);
        curY += 22.0f * g_density;
        float optW = contentW / 4.0f;
        for (int i = 0; i < 4; ++i) {
            if (ShawarmaUI::Button(pad + i * optW, curY, optW - 4.0f * g_density, rowH, resLabels.at(i), -1, g_cfg.resIndex == i)) {
                g_cfg.resIndex = i;
                changed = true;
            }
        }
        curY += rowH + gap;

        const std::array<const char*, 3> fpsLabels = {"24 FPS", "30 FPS", "60 FPS"};
        ShawarmaUI::Label(pad, curY, "Taxa de Quadros (FPS):", 13.0f * g_density, true);
        curY += 22.0f * g_density;
        float fpsW = contentW / 3.0f;
        for (int i = 0; i < 3; ++i) {
            if (ShawarmaUI::Button(pad + i * fpsW, curY, fpsW - 4.0f * g_density, rowH, fpsLabels.at(i), -1, g_cfg.fpsIndex == i)) {
                g_cfg.fpsIndex = i;
                changed = true;
            }
        }
        curY += rowH + gap;

        std::string sMbps = FmtStr("Bitrate de Vídeo: %.1f Mbps (H.264 Hardware)", g_cfg.bitrateMbps);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sMbps.c_str(), &g_cfg.bitrateMbps, 1.0f, 25.0f)) changed = true;
        curY += rowH + gap;

        if (ShawarmaUI::Toggle(pad, curY, contentW, rowH, "Faixas de Áudio Separadas (Trilha 1: Jogo | Trilha 2: Mic)", &g_cfg.separateAudioTracks)) changed = true;
        curY += rowH + gap;

        if (ShawarmaUI::Toggle(pad, curY, contentW, rowH, "Bolinha Flutuante Retrátil (Oculta no Vídeo Gravado)", &g_cfg.floatingBubble)) changed = true;
    } else if (g_activeTab == 1) {
        if (ShawarmaUI::Toggle(pad, curY, contentW, rowH, "Ativar Facecam na Gravação", &g_cfg.camEnabled)) changed = true;
        curY += rowH + gap;

        float halfW = (contentW - 6.0f * g_density) * 0.5f;
        if (ShawarmaUI::Button(pad, curY, halfW, rowH, "Câmera Frontal", -1, g_cfg.camFacing == 0)) {
            g_cfg.camFacing = 0;
            changed = true;
        }
        if (ShawarmaUI::Button(pad + halfW + 6.0f * g_density, curY, halfW, rowH, "Câmera Traseira (HD)", -1, g_cfg.camFacing == 1)) {
            g_cfg.camFacing = 1;
            changed = true;
        }
        curY += rowH + gap;

        if (ShawarmaUI::Toggle(pad, curY, halfW, rowH, "Travar Foco/Brilho", &g_cfg.camLockAEAF)) changed = true;
        if (ShawarmaUI::Toggle(pad + halfW + 6.0f * g_density, curY, halfW, rowH, "Espelhar Horizontal", &g_cfg.camMirror)) changed = true;
        curY += rowH + gap;

        std::string sTiltX = FmtStr("Inclinação Horizontal (Perspectiva X): %.2f", g_cfg.camTiltX);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sTiltX.c_str(), &g_cfg.camTiltX, -0.45f, 0.45f)) changed = true;
        curY += rowH + gap;

        std::string sTiltY = FmtStr("Inclinação Vertical (Perspectiva Y): %.2f", g_cfg.camTiltY);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sTiltY.c_str(), &g_cfg.camTiltY, -0.45f, 0.45f)) changed = true;
        curY += rowH + gap;

        std::string sRot = FmtStr("Rotação Livre: %.0f°", g_cfg.camRotateDeg);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sRot.c_str(), &g_cfg.camRotateDeg, -180.0f, 180.0f)) changed = true;
        curY += rowH + gap;

        std::string sZoom = FmtStr("Zoom da Câmera: %.2fx", g_cfg.camZoom);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sZoom.c_str(), &g_cfg.camZoom, 1.0f, 3.0f)) changed = true;
    } else if (g_activeTab == 2) {
        const std::array<const char*, 3> micLabels = {"Auto", "Headset P2 / USB", "Mic Interno"};
        ShawarmaUI::Label(pad, curY, "Entrada de Microfone:", 13.0f * g_density, true);
        curY += 22.0f * g_density;
        float mW = contentW / 3.0f;
        for (int i = 0; i < 3; ++i) {
            if (ShawarmaUI::Button(pad + i * mW, curY, mW - 4.0f * g_density, rowH, micLabels.at(i), -1, g_cfg.micSourceIndex == i)) {
                g_cfg.micSourceIndex = i;
                changed = true;
            }
        }
        curY += rowH + gap;

        float halfW = (contentW - 6.0f * g_density) * 0.5f;
        if (ShawarmaUI::Toggle(pad, curY, halfW, rowH, "Áudio do Jogo", &g_cfg.captureGameAudio)) changed = true;
        if (ShawarmaUI::Toggle(pad + halfW + 6.0f * g_density, curY, halfW, rowH, "Microfone", &g_cfg.captureMicAudio)) changed = true;
        curY += rowH + gap;

        std::string sGame = FmtStr("Volume do Jogo: %+.1f dB", g_cfg.eq.gameGainDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sGame.c_str(), &g_cfg.eq.gameGainDb, -24.0f, 6.0f)) changed = true;
        curY += rowH + gap;

        std::string sMic = FmtStr("Ganho do Microfone: %+.1f dB", g_cfg.eq.micGainDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sMic.c_str(), &g_cfg.eq.micGainDb, -12.0f, 18.0f)) changed = true;
        curY += rowH + gap;

        if (ShawarmaUI::Toggle(pad, curY, contentW, rowH, "Equalizador Paramétrico 5 Bandas + Noise Gate", &g_cfg.eq.enabled)) changed = true;
        curY += rowH + gap;

        std::string sGate = FmtStr("Noise Gate (Corte Ruído): %.0f dB", g_cfg.eq.noiseGateDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sGate.c_str(), &g_cfg.eq.noiseGateDb, -70.0f, -20.0f)) changed = true;
        curY += rowH + gap;

        std::string sLow = FmtStr("EQ Corpo Voz (200 Hz): %+.1f dB", g_cfg.eq.lowMidGainDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sLow.c_str(), &g_cfg.eq.lowMidGainDb, -12.0f, 12.0f)) changed = true;
        curY += rowH + gap;

        std::string sPres = FmtStr("EQ Clareza / Presença (3.5 kHz): %+.1f dB", g_cfg.eq.presenceGainDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sPres.c_str(), &g_cfg.eq.presenceGainDb, -12.0f, 12.0f)) changed = true;
        curY += rowH + gap;

        std::string sAir = FmtStr("EQ Brilho (9 kHz): %+.1f dB", g_cfg.eq.airGainDb);
        if (ShawarmaUI::Slider(pad, curY, contentW, rowH, sAir.c_str(), &g_cfg.eq.airGainDb, -12.0f, 12.0f)) changed = true;
    } else {
        ShawarmaUI::Label(pad, curY, "Transmitir Câmera do Celular para o PC (Sem ADB):", 13.0f * g_density, true);
        curY += 24.0f * g_density;

        float halfW = (contentW - 6.0f * g_density) * 0.5f;
        if (ShawarmaUI::Button(pad, curY, halfW, rowH, "USB Direto (AOA)", -1, g_cfg.pcLinkMode == 0)) {
            g_cfg.pcLinkMode = 0;
            changed = true;
        }
        if (ShawarmaUI::Button(pad + halfW + 6.0f * g_density, curY, halfW, rowH, "Ancoragem USB / Rede", -1, g_cfg.pcLinkMode == 1)) {
            g_cfg.pcLinkMode = 1;
            changed = true;
        }
        curY += rowH + gap;

        ShawarmaUI::Label(pad, curY, "• Usa a Câmera Traseira ou Frontal já com o ajuste de ângulo!", 11.5f * g_density, false);
        curY += 20.0f * g_density;
        ShawarmaUI::Label(pad, curY, "• Não exige Opções de Desenvolvedor nem internet ativa.", 11.5f * g_density, false);
        curY += 28.0f * g_density;

        if (ShawarmaUI::Button(pad, curY, contentW, btnH,
                g_isStreamingPC ? "PARAR TRANSMISSÃO WEBCAM PC" : "INICIAR WEBCAM PARA PC (PORTA 5555)",
                g_isStreamingPC ? ShawarmaIcons::ICON_STOP : ShawarmaIcons::ICON_PLAY,
                true)) {
            callJavaAction("togglePcWebcamFromNative");
        }
    }

    if (changed) {
        syncConfigToJava();
    }

    ShawarmaUI::EndFrame();
    nvgEndFrame(g_vg);
}
