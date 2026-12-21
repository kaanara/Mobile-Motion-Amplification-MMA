#include "OpenCvEvmEngine.h"
#include <algorithm>
#include <cstring>

namespace mma {

namespace {

inline void rotatePlaneIfNeeded(const cv::Mat& src, cv::Mat& dst, int rotationDegrees) {
    switch (rotationDegrees) {
        case 90:
            cv::rotate(src, dst, cv::ROTATE_90_CLOCKWISE);
            break;
        case 180:
            cv::rotate(src, dst, cv::ROTATE_180);
            break;
        case 270:
            cv::rotate(src, dst, cv::ROTATE_90_COUNTERCLOCKWISE);
            break;
        default:
            dst = src;
            break;
    }
}

} // namespace

bool OpenCvEvmEngine::initialize(const EvmConfig& config) {
    config_ = config;
    config_.pyramidLevels = std::clamp(config.pyramidLevels, 3, 5);
    if (config_.outWidth < 16 || config_.outHeight < 16) {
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
        config_.lambdaCutoff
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

    frameF32_.create(config_.outHeight, config_.outWidth, CV_32FC3);
    isFirstFrame_ = true;
    return true;
}

void OpenCvEvmEngine::preprocessI420ToPlanes(
    const uint8_t* inI420,
    cv::Mat& outY8,
    cv::Mat& outU8,
    cv::Mat& outV8
) {
    const int srcW = config_.srcWidth;
    const int srcH = config_.srcHeight;
    const size_t yBytes = static_cast<size_t>(srcW) * static_cast<size_t>(srcH);
    const size_t uvBytes = static_cast<size_t>(srcW / 2) * static_cast<size_t>(srcH / 2);

    const cv::Mat rawY(srcH, srcW, CV_8UC1, const_cast<uint8_t*>(inI420));
    const cv::Mat rawU(srcH / 2, srcW / 2, CV_8UC1, const_cast<uint8_t*>(inI420 + yBytes));
    const cv::Mat rawV(srcH / 2, srcW / 2, CV_8UC1, const_cast<uint8_t*>(inI420 + yBytes + uvBytes));

    cv::Mat upY, upU, upV;
    if (config_.rotationDegrees == 0) {
        upY = rawY;
        upU = rawU;
        upV = rawV;
    } else {
        rotatePlaneIfNeeded(rawY, rotY_, config_.rotationDegrees);
        rotatePlaneIfNeeded(rawU, rotU_, config_.rotationDegrees);
        rotatePlaneIfNeeded(rawV, rotV_, config_.rotationDegrees);
        upY = rotY_;
        upU = rotU_;
        upV = rotV_;
    }

    cv::Mat roiY = upY;
    cv::Mat roiU = upU;
    cv::Mat roiV = upV;

    if (config_.enableCrop && config_.cropWidth > 0 && config_.cropHeight > 0) {
        const int left = std::clamp(config_.cropLeft & ~1, 0, std::max(0, upY.cols - 2));
        const int top = std::clamp(config_.cropTop & ~1, 0, std::max(0, upY.rows - 2));
        const int cw = std::clamp(config_.cropWidth & ~1, 2, upY.cols - left);
        const int ch = std::clamp(config_.cropHeight & ~1, 2, upY.rows - top);

        roiY = upY(cv::Rect(left, top, cw, ch));
        roiU = upU(cv::Rect(left / 2, top / 2, cw / 2, ch / 2));
        roiV = upV(cv::Rect(left / 2, top / 2, cw / 2, ch / 2));
    }

    if (roiY.cols == config_.outWidth && roiY.rows == config_.outHeight) {
        outY8 = roiY;
        outU8 = roiU;
        outV8 = roiV;
    } else {
        const int interp = (config_.outWidth < roiY.cols) ? cv::INTER_AREA : cv::INTER_LINEAR;
        cv::resize(roiY, outY8, cv::Size(config_.outWidth, config_.outHeight), 0, 0, interp);
        cv::resize(roiU, outU8, cv::Size(config_.outWidth / 2, config_.outHeight / 2), 0, 0, interp);
        cv::resize(roiV, outV8, cv::Size(config_.outWidth / 2, config_.outHeight / 2), 0, 0, interp);
    }
}

bool OpenCvEvmEngine::processFrameI420(const uint8_t* inI420, uint8_t* outI420) {
    if (!inI420 || !outI420) return false;

    cv::Mat y8, uHalf8, vHalf8;
    preprocessI420ToPlanes(inI420, y8, uHalf8, vHalf8);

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

    // 2. Temporal 2nd-order Butterworth DF2T Bandpass IIR Filter + Spatial Wavelength Amplification
    const float b0 = biquad_.b0;
    const float a1 = biquad_.a1;
    const float a2 = biquad_.a2;
    const bool firstFrame = isFirstFrame_;

    for (int l = 0; l < L; ++l) {
        const float alphaY = levelAlphas_[l];
        const float alphaChroma = alphaY * config_.chromaAttenuation;

        cv::Mat& lap = lapPyr_[l];
        cv::Mat& s1Mat = state1Pyr_[l];
        cv::Mat& s2Mat = state2Pyr_[l];
        cv::Mat& magOut = magLapPyr_[l];

        const int rows = lap.rows;
        const int cols = lap.cols;

        cv::parallel_for_(cv::Range(0, rows), [&](const cv::Range& range) {
            for (int r = range.start; r < range.end; ++r) {
                const float* px = lap.ptr<float>(r);
                float* ps1 = s1Mat.ptr<float>(r);
                float* ps2 = s2Mat.ptr<float>(r);
                float* pout = magOut.ptr<float>(r);

                for (int c = 0; c < cols; ++c) {
                    const int base = 3 * c;
                    for (int ch = 0; ch < 3; ++ch) {
                        const float x = px[base + ch];
                        float s1;
                        float s2;
                        if (firstFrame) {
                            s1 = -b0 * x;
                            s2 = -b0 * x;
                        } else {
                            s1 = ps1[base + ch];
                            s2 = ps2[base + ch];
                        }

                        const float y = b0 * x + s1;
                        ps1[base + ch] = s2 - a1 * y;
                        ps2[base + ch] = (-b0 * x) - a2 * y;

                        const float gain = (ch == 0) ? alphaY : alphaChroma;
                        const float delta = std::clamp(gain * y, -0.65f, 0.65f);
                        pout[base + ch] = x + delta;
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
        cv::add(upScratch_[l], magLapPyr_[l], magLapPyr_[l]);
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
