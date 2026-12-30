#pragma once

#include "EvmTypes.h"
#include <algorithm>
#include <cmath>
#include <vector>

namespace mma {

class IirBandpassFilter {
public:
    static constexpr float kPi = 3.14159265358979323846f;

    /**
     * Designs an unconditionally stable 2nd-order digital Butterworth bandpass biquad
     * via bilinear transform with exact frequency pre-warping:
     *   H(z) = (b0 - b0 * z^-2) / (1 + a1 * z^-1 + a2 * z^-2)
     */
    static BiquadCoefficients designButterworth2ndOrder(
        float lowHz,
        float highHz,
        float sampleRateFps
    ) {
        const float fs = std::max(sampleRateFps, 4.0f);
        const float nyquistGuard = (fs * 0.5f) * 0.98f;

        const float fLow = std::clamp(lowHz, 0.05f, std::max(0.10f, nyquistGuard - 0.25f));
        const float fHigh = std::clamp(highHz, fLow + 0.15f, std::max(fLow + 0.20f, nyquistGuard));

        const float w1 = std::tan(kPi * fLow / fs);
        const float w2 = std::tan(kPi * fHigh / fs);

        const float bw = std::max(1e-6f, w2 - w1);
        const float w0Sq = w1 * w2;
        const float norm = 1.0f + bw + w0Sq;

        BiquadCoefficients c;
        c.b0 = bw / norm;
        c.b1 = 0.0f;
        c.b2 = -c.b0;
        c.a1 = (2.0f * (w0Sq - 1.0f)) / norm;
        c.a2 = (1.0f - bw + w0Sq) / norm;
        return c;
    }

    /**
     * Computes per-level spatial wavelength amplification factor alpha_l with adaptive
     * fine-level shot-noise damping based on denoiseStrength (0=Off, 1=Balanced, 2=Strong).
     */
    static std::vector<float> computeLevelAlphas(
        int width,
        int height,
        int numLevels,
        float targetAlpha,
        float lambdaCutoff = 16.0f,
        int denoiseStrength = 1
    ) {
        const int levels = std::clamp(numLevels, 2, 6);
        std::vector<float> alphas(levels, targetAlpha);

        const float effLambdaCutoff = (denoiseStrength >= 2)
            ? std::max(lambdaCutoff, 28.0f)
            : (denoiseStrength == 1 ? std::max(lambdaCutoff, 22.0f) : lambdaCutoff);

        const float delta = effLambdaCutoff / (8.0f * (1.0f + targetAlpha));
        const float exaggeration = 2.0f;
        float lambda = std::sqrt(static_cast<float>(width * width + height * height)) / 3.0f;

        for (int l = levels - 1; l >= 0; --l) {
            const float currAlpha = ((lambda / 8.0f) / delta - 1.0f) * exaggeration;
            if (l == 0) {
                const float fineCap = (denoiseStrength >= 2)
                    ? 0.0f
                    : (denoiseStrength == 1 ? targetAlpha * 0.08f : targetAlpha * 0.25f);
                alphas[l] = std::min(fineCap, std::max(0.0f, currAlpha));
            } else if (l == 1 && denoiseStrength > 0) {
                const float midCap = (denoiseStrength >= 2) ? targetAlpha * 0.60f : targetAlpha * 0.85f;
                alphas[l] = std::min(midCap, std::clamp(currAlpha, 0.0f, targetAlpha));
            } else {
                alphas[l] = std::clamp(currAlpha, 0.0f, targetAlpha);
            }
            lambda *= 0.5f;
        }
        return alphas;
    }

    static float computeCoringThresholdY(int level, int denoiseStrength) {
        if (denoiseStrength <= 0) return 0.0f;
        const float base = (denoiseStrength >= 2) ? 0.0060f : 0.0028f;
        return base * std::pow(0.60f, static_cast<float>(level));
    }

    static float computeMaxDelta(int denoiseStrength) {
        if (denoiseStrength <= 0) return 0.65f;
        return (denoiseStrength >= 2) ? 0.45f : 0.55f;
    }

    static float effectiveChromaAttenuation(float requestedAttenuation, int denoiseStrength) {
        // Preserve full chroma gain when explicitly requested (e.g. Bio Pulse rPPG mode)
        if (requestedAttenuation >= 0.5f || denoiseStrength <= 0) {
            return requestedAttenuation;
        }
        return (denoiseStrength >= 2)
            ? std::min(requestedAttenuation, 0.08f)
            : std::min(requestedAttenuation, 0.12f);
    }

    /**
     * Branchless Padé rational tanh approximation on [-3, 3] for ARM NEON SIMD vectorization.
     */
    static inline float fastTanh(float x) {
        const float c = std::clamp(x, -3.0f, 3.0f);
        const float c2 = c * c;
        return c * (27.0f + c2) / (27.0f + 9.0f * c2);
    }

    /**
     * Smooth temporal noise coring (soft-thresholding) + soft saturation to
     * suppress camera shot noise amplification and edge ringing halos.
     */
    static inline float applyTemporalCoringAndSoftClip(
        float y,
        float gain,
        float tau,
        float maxDelta
    ) {
        if (tau <= 0.0f) {
            return std::clamp(gain * y, -maxDelta, maxDelta);
        }
        const float mag = std::abs(y);
        const float edge0 = 0.35f * tau;
        const float edge1 = 1.85f * tau;
        const float t = std::clamp((mag - edge0) / (edge1 - edge0), 0.0f, 1.0f);
        const float att = t * t * (3.0f - 2.0f * t);
        const float excess = std::max(0.0f, mag - edge0);
        const float yClean = std::copysign(excess * att, y);
        return maxDelta * fastTanh((gain * yClean) / maxDelta);
    }
};

} // namespace mma
