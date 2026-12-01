#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <tuple>
#include <vector>

namespace WorickAudio {

constexpr double PI = 3.14159265358979323846;

enum class FilterType {
    HighPass,
    Peaking,
    LowShelf,
    HighShelf
};

struct Biquad {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0;
    double a1 = 0.0, a2 = 0.0;
    double z1 = 0.0, z2 = 0.0;

    void Reset() noexcept {
        z1 = 0.0;
        z2 = 0.0;
    }

    void Configure(FilterType type, double sampleRate, double freq, double q, double gainDb) noexcept {
        freq = std::clamp(freq, 20.0, sampleRate * 0.45);
        q = std::max(0.1, q);
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * PI * freq / sampleRate;
        const double cosW0 = std::cos(w0);
        const double sinW0 = std::sin(w0);
        const double alpha = sinW0 / (2.0 * q);

        double a0 = 1.0;
        switch (type) {
            case FilterType::HighPass: {
                b0 =  (1.0 + cosW0) * 0.5;
                b1 = -(1.0 + cosW0);
                b2 =  (1.0 + cosW0) * 0.5;
                a0 =   1.0 + alpha;
                a1 =  -2.0 * cosW0;
                a2 =   1.0 - alpha;
                break;
            }
            case FilterType::Peaking: {
                b0 = 1.0 + alpha * A;
                b1 = -2.0 * cosW0;
                b2 = 1.0 - alpha * A;
                a0 = 1.0 + alpha / A;
                a1 = -2.0 * cosW0;
                a2 = 1.0 - alpha / A;
                break;
            }
            case FilterType::LowShelf: {
                const double sqA = 2.0 * std::sqrt(A) * alpha;
                b0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + sqA);
                b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0);
                b2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - sqA);
                a0 = (A + 1.0) + (A - 1.0) * cosW0 + sqA;
                a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0);
                a2 = (A + 1.0) + (A - 1.0) * cosW0 - sqA;
                break;
            }
            case FilterType::HighShelf: {
                const double sqA = 2.0 * std::sqrt(A) * alpha;
                b0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + sqA);
                b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0);
                b2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - sqA);
                a0 = (A + 1.0) - (A - 1.0) * cosW0 + sqA;
                a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0);
                a2 = (A + 1.0) - (A - 1.0) * cosW0 - sqA;
                break;
            }
        }

        b0 /= a0;
        b1 /= a0;
        b2 /= a0;
        a1 /= a0;
        a2 /= a0;
    }

    [[nodiscard]] inline float Process(float in) noexcept {
        const double x = static_cast<double>(in);
        const double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return static_cast<float>(y);
    }
};

struct EqParams {
    bool enabled = true;
    float micGainDb = 0.0f;       // -12 dB .. +18 dB
    float gameGainDb = 0.0f;      // -24 dB .. +6 dB
    float noiseGateDb = -48.0f;   // -70 dB .. -20 dB
    float hpFreq = 85.0f;         // Corte de graves (85 Hz)
    float lowMidGainDb = 2.0f;    // Corpo da voz (200 Hz)
    float midGainDb = -1.5f;      // Nasalidade (800 Hz)
    float presenceGainDb = 3.5f;  // Clareza / dicção (3500 Hz)
    float airGainDb = 2.0f;       // Brilho (9000 Hz)
};

class MicProcessor {
public:
    void Configure(double sampleRate, const EqParams& p) noexcept {
        params_ = p;
        sr_ = sampleRate;
        std::get<0>(bands_).Configure(FilterType::HighPass,  sr_, p.hpFreq, 0.707, 0.0);
        std::get<1>(bands_).Configure(FilterType::Peaking,   sr_, 200.0,    1.1,   p.lowMidGainDb);
        std::get<2>(bands_).Configure(FilterType::Peaking,   sr_, 800.0,    1.2,   p.midGainDb);
        std::get<3>(bands_).Configure(FilterType::Peaking,   sr_, 3500.0,   1.3,   p.presenceGainDb);
        std::get<4>(bands_).Configure(FilterType::HighShelf, sr_, 9000.0,   0.707, p.airGainDb);
        micLinearGain_ = std::pow(10.0f, p.micGainDb / 20.0f);
        gateThreshold_ = std::pow(10.0f, p.noiseGateDb / 20.0f);
    }

    void ProcessBuffer(std::vector<float>& monoSamples) noexcept {
        for (float& sample : monoSamples) {
            float s = sample * micLinearGain_;
            if (params_.enabled) {
                for (auto& b : bands_) {
                    s = b.Process(s);
                }
                const float absS = std::fabs(s);
                if (absS > env_) {
                    env_ = 0.90f * env_ + 0.10f * absS;
                } else {
                    env_ = 0.9992f * env_ + 0.0008f * absS;
                }

                const float targetGate = (env_ >= gateThreshold_) ? 1.0f : 0.05f;
                gateGain_ = 0.98f * gateGain_ + 0.02f * targetGate;
                s *= gateGain_;
            }
            sample = std::tanh(s);
        }
    }

private:
    EqParams params_{};
    double sr_ = 48000.0;
    std::array<Biquad, 5> bands_{};
    float micLinearGain_ = 1.0f;
    float gateThreshold_ = 0.004f;
    float env_ = 0.0f;
    float gateGain_ = 1.0f;
};

} // namespace WorickAudio
