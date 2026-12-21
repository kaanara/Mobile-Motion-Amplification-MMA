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
     * Guarantees:
     *   - Exact 0 gain at DC (z = 1) and Nyquist (z = -1)
     *   - Exact 1.0 (0 dB) unity peak gain at geometric center frequency
     *   - Exact -3.01 dB (1/sqrt(2)) gain at lowHz and highHz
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
     * Computes per-level spatial wavelength amplification factor alpha_l following
     * Wu et al. (MIT CSAIL, SIGGRAPH 2012, Eq. 9-11) so fine-grain sensor noise at level 0
     * is attenuated while structural motion across pyramid bands 1..L-1 is cleanly magnified.
     */
    static std::vector<float> computeLevelAlphas(
        int width,
        int height,
        int numLevels,
        float targetAlpha,
        float lambdaCutoff = 16.0f
    ) {
        const int levels = std::clamp(numLevels, 2, 6);
        std::vector<float> alphas(levels, targetAlpha);

        const float delta = lambdaCutoff / (8.0f * (1.0f + targetAlpha));
        const float exaggeration = 2.0f;
        float lambda = std::sqrt(static_cast<float>(width * width + height * height)) / 3.0f;

        // Traverse from coarsest Laplacian band (levels - 1) down to finest band (0)
        for (int l = levels - 1; l >= 0; --l) {
            const float currAlpha = ((lambda / 8.0f) / delta - 1.0f) * exaggeration;
            if (l == 0) {
                // Attenuate finest spatial band to suppress high-ISO sensor shot noise at 240 fps
                alphas[l] = std::min(targetAlpha * 0.25f, std::max(0.0f, currAlpha));
            } else {
                alphas[l] = std::clamp(currAlpha, 0.0f, targetAlpha);
            }
            lambda *= 0.5f;
        }
        return alphas;
    }
};

} // namespace mma
