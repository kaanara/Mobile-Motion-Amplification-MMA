#include "OpenCvEvmEngine.h"
#include <algorithm>
#include <cstring>

namespace mma {

bool OpenCvEvmEngine::initialize(const EvmConfig& config) {
    config_ = config;
    config_.pyramidLevels = std::clamp(config.pyramidLevels, 3, 5);
    if (!preproc_.configure(config_)) {
        return false;
    }

    biquad_ = IirBandpassFilter::designButterworth2ndOrder(
        config_.lowHz,
        config_.highHz,
        config_.fps
    );
    levelAlphas_ = IirBandpassFilter::computeLevelAlphas(
        config_.outWidth,
        config_.outHeight,
        config_.pyramidLevels,
        config_.alpha,
        config_.lambdaCutoff,
        config_.denoiseStrength
    );

    const int L = config_.pyramidLevels;
    gaussPyr_.resize(L + 1);
    lapPyr_.resize(L);
    state1Pyr_.resize(L);
    state2Pyr_.resize(L);
    magLapPyr_.resize(L);
    upScratch_.resize(L);

    int w = config_.outWidth;
    int h = config_.outHeight;
    for (int l = 0; l <= L; ++l) {
        gaussPyr_[l].create(h, w, CV_32FC3);
        if (l < L) {
            lapPyr_[l].create(h, w, CV_32FC3);
            state1Pyr_[l].create(h, w, CV_32FC3);
            state2Pyr_[l].create(h, w, CV_32FC3);
            magLapPyr_[l].create(h, w, CV_32FC3);
            upScratch_[l].create(h, w, CV_32FC3);
        }
        w = std::max(2, (w + 1) / 2);
        h = std::max(2, (h + 1) / 2);
    }

    isFirstFrame_ = true;
    return true;
}

bool OpenCvEvmEngine::processFrameI420(const uint8_t* inI420, uint8_t* outI420) {
    if (!inI420 || !outI420) return false;

    cv::Mat y8, uHalf8, vHalf8;
    preproc_.preprocessI420ToPlanes(inI420, y8, uHalf8, vHalf8);

    cv::resize(uHalf8, fullU8_, cv::Size(config_.outWidth, config_.outHeight), 0, 0, cv::INTER_LINEAR);
    cv::resize(vHalf8, fullV8_, cv::Size(config_.outWidth, config_.outHeight), 0, 0, cv::INTER_LINEAR);

    // Vectorized uint8 planar (Y, U, V) -> float32 interleaved CV_32FC3 in [0, 1]
    const int outW = config_.outWidth;
    const int outH = config_.outHeight;
    constexpr float kInv255 = 1.0f / 255.0f;

    cv::parallel_for_(cv::Range(0, outH), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const uint8_t* py = y8.ptr<uint8_t>(r);
            const uint8_t* pu = fullU8_.ptr<uint8_t>(r);
            const uint8_t* pv = fullV8_.ptr<uint8_t>(r);
            float* dst = gaussPyr_[0].ptr<float>(r);
            for (int c = 0; c < outW; ++c) {
                dst[3 * c + 0] = static_cast<float>(py[c]) * kInv255;
                dst[3 * c + 1] = static_cast<float>(pu[c]) * kInv255;
                dst[3 * c + 2] = static_cast<float>(pv[c]) * kInv255;
            }
        }
    });

    const int L = config_.pyramidLevels;

    // 1. Build Gaussian & Laplacian Pyramids
    for (int l = 0; l < L; ++l) {
        cv::pyrDown(gaussPyr_[l], gaussPyr_[l + 1], gaussPyr_[l + 1].size());
        cv::pyrUp(gaussPyr_[l + 1], upScratch_[l], gaussPyr_[l].size());
        cv::subtract(gaussPyr_[l], upScratch_[l], lapPyr_[l]);
    }

    // 2. Temporal 2nd-order Butterworth DF2T Bandpass IIR + Coring Denoise + Spatial Amplification
    const float b0 = biquad_.b0;
    const float a1 = biquad_.a1;
    const float a2 = biquad_.a2;
    const bool firstFrame = isFirstFrame_;
    const int denoiseStrength = config_.denoiseStrength;
    const float effChromaAtten = IirBandpassFilter::effectiveChromaAttenuation(
        config_.chromaAttenuation, denoiseStrength
    );
    const float maxDelta = IirBandpassFilter::computeMaxDelta(denoiseStrength);

    for (int l = 0; l < L; ++l) {
        const float alphaY = levelAlphas_[l];
        if (alphaY <= 0.0f) {
            continue;
        }
        const float alphaChroma = alphaY * effChromaAtten;
        const float coringY = IirBandpassFilter::computeCoringThresholdY(l, denoiseStrength);
        const float coringChroma = coringY * 1.35f;

        cv::Mat& lap = lapPyr_[l];
        cv::Mat& s1Mat = state1Pyr_[l];
        cv::Mat& s2Mat = state2Pyr_[l];
        cv::Mat& magOut = magLapPyr_[l];

        const int rows = lap.rows;
        const int rowFloats = lap.cols * 3;

        cv::parallel_for_(cv::Range(0, rows), [&](const cv::Range& range) {
            for (int r = range.start; r < range.end; ++r) {
                const float* px = lap.ptr<float>(r);
                float* ps1 = s1Mat.ptr<float>(r);
                float* ps2 = s2Mat.ptr<float>(r);
                float* pout = magOut.ptr<float>(r);

                if (firstFrame) {
                    for (int i = 0; i < rowFloats; i += 3) {
                        const float x0 = px[i + 0];
                        const float x1 = px[i + 1];
                        const float x2 = px[i + 2];
                        // Steady-state init: s1 = s2 = -b0*x => y = 0 on frame 0
                        ps1[i + 0] = -b0 * x0;
                        ps2[i + 0] = -b0 * x0;
                        pout[i + 0] = x0;

                        ps1[i + 1] = -b0 * x1;
                        ps2[i + 1] = -b0 * x1;
                        pout[i + 1] = x1;

                        ps1[i + 2] = -b0 * x2;
                        ps2[i + 2] = -b0 * x2;
                        pout[i + 2] = x2;
                    }
                } else {
                    for (int i = 0; i < rowFloats; i += 3) {
                        const float x0 = px[i + 0];
                        const float y0 = b0 * x0 + ps1[i + 0];
                        ps1[i + 0] = ps2[i + 0] - a1 * y0;
                        ps2[i + 0] = (-b0 * x0) - a2 * y0;
                        pout[i + 0] = x0 + IirBandpassFilter::applyTemporalCoringAndSoftClip(
                            y0, alphaY, coringY, maxDelta
                        );

                        const float x1 = px[i + 1];
                        const float y1 = b0 * x1 + ps1[i + 1];
                        ps1[i + 1] = ps2[i + 1] - a1 * y1;
                        ps2[i + 1] = (-b0 * x1) - a2 * y1;
                        pout[i + 1] = x1 + IirBandpassFilter::applyTemporalCoringAndSoftClip(
                            y1, alphaChroma, coringChroma, maxDelta
                        );

                        const float x2 = px[i + 2];
                        const float y2 = b0 * x2 + ps1[i + 2];
                        ps1[i + 2] = ps2[i + 2] - a1 * y2;
                        ps2[i + 2] = (-b0 * x2) - a2 * y2;
                        pout[i + 2] = x2 + IirBandpassFilter::applyTemporalCoringAndSoftClip(
                            y2, alphaChroma, coringChroma, maxDelta
                        );
                    }
                }
            }
        });
    }

    isFirstFrame_ = false;

    // 3. Reconstruct Magnified Frame from Coarsest Unamplified Gaussian Residual G[L] + magLapPyr_[L-1..0]
    reconCur_ = gaussPyr_[L];
    for (int l = L - 1; l >= 0; --l) {
        cv::pyrUp(reconCur_, upScratch_[l], magLapPyr_[l].size());
        const cv::Mat& lapTerm = (levelAlphas_[l] <= 0.0f) ? lapPyr_[l] : magLapPyr_[l];
        cv::add(upScratch_[l], lapTerm, magLapPyr_[l]);
        reconCur_ = magLapPyr_[l];
    }

    // 4. Convert Reconstructed float32 (Y, U, V) back to packed planar I420
    outY8_.create(outH, outW, CV_8UC1);
    outUFull8_.create(outH, outW, CV_8UC1);
    outVFull8_.create(outH, outW, CV_8UC1);

    cv::parallel_for_(cv::Range(0, outH), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const float* src = reconCur_.ptr<float>(r);
            uint8_t* py = outY8_.ptr<uint8_t>(r);
            uint8_t* pu = outUFull8_.ptr<uint8_t>(r);
            uint8_t* pv = outVFull8_.ptr<uint8_t>(r);
            for (int c = 0; c < outW; ++c) {
                const float yf = std::clamp(src[3 * c + 0], 0.0f, 1.0f);
                const float uf = std::clamp(src[3 * c + 1], 0.0f, 1.0f);
                const float vf = std::clamp(src[3 * c + 2], 0.0f, 1.0f);
                py[c] = static_cast<uint8_t>(yf * 255.0f + 0.5f);
                pu[c] = static_cast<uint8_t>(uf * 255.0f + 0.5f);
                pv[c] = static_cast<uint8_t>(vf * 255.0f + 0.5f);
            }
        }
    });

    cv::resize(outUFull8_, outUHalf8_, cv::Size(outW / 2, outH / 2), 0, 0, cv::INTER_AREA);
    cv::resize(outVFull8_, outVHalf8_, cv::Size(outW / 2, outH / 2), 0, 0, cv::INTER_AREA);

    const size_t outYBytes = static_cast<size_t>(outW) * static_cast<size_t>(outH);
    const size_t outUvBytes = static_cast<size_t>(outW / 2) * static_cast<size_t>(outH / 2);

    std::memcpy(outI420, outY8_.data, outYBytes);
    std::memcpy(outI420 + outYBytes, outUHalf8_.data, outUvBytes);
    std::memcpy(outI420 + outYBytes + outUvBytes, outVHalf8_.data, outUvBytes);
    return true;
}

} // namespace mma
