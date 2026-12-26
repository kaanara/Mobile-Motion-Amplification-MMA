#include "I420FramePreprocessor.h"
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cmath>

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

bool I420FramePreprocessor::configure(const EvmConfig& config) {
    if (config.srcWidth < 2 || config.srcHeight < 2 ||
        config.outWidth < 16 || config.outHeight < 16) {
        return false;
    }
    config_ = config;
    config_.rotationDegrees = ((config.rotationDegrees % 360) + 360) % 360;
    return true;
}

void I420FramePreprocessor::preprocessI420ToPlanes(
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

    cv::Mat workY, workU, workV;
    if (roiY.cols == config_.outWidth && roiY.rows == config_.outHeight) {
        workY = roiY;
        workU = roiU;
        workV = roiV;
    } else {
        const int interp = (config_.outWidth < roiY.cols) ? cv::INTER_AREA : cv::INTER_LINEAR;
        cv::resize(roiY, workY, cv::Size(config_.outWidth, config_.outHeight), 0, 0, interp);
        cv::resize(roiU, workU, cv::Size(config_.outWidth / 2, config_.outHeight / 2), 0, 0, interp);
        cv::resize(roiV, workV, cv::Size(config_.outWidth / 2, config_.outHeight / 2), 0, 0, interp);
    }

    if (config_.denoiseStrength <= 0) {
        outY8 = workY;
        outU8 = workU;
        outV8 = workV;
        return;
    }

    // Stage 1: Fast edge-preserving spatial pre-filter on luma + gentle Gaussian smoothing on chroma
    const int kSize = (config_.denoiseStrength >= 2) ? 5 : 3;
    const double sigmaY = (config_.denoiseStrength >= 2) ? 1.15 : 0.75;
    const double sigmaUv = (config_.denoiseStrength >= 2) ? 1.25 : 0.85;
    const float edgeThresh = (config_.denoiseStrength >= 2) ? 20.0f : 12.0f;
    const float maxBlend = (config_.denoiseStrength >= 2) ? 0.76f : 0.52f;

    cv::GaussianBlur(workU, denoiseU_, cv::Size(kSize, kSize), sigmaUv);
    cv::GaussianBlur(workV, denoiseV_, cv::Size(kSize, kSize), sigmaUv);
    cv::GaussianBlur(workY, blurY_, cv::Size(kSize, kSize), sigmaY);

    denoiseY_.create(workY.rows, workY.cols, CV_8UC1);
    const int cols = workY.cols;
    cv::parallel_for_(cv::Range(0, workY.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const uint8_t* ps = workY.ptr<uint8_t>(r);
            const uint8_t* pb = blurY_.ptr<uint8_t>(r);
            uint8_t* pd = denoiseY_.ptr<uint8_t>(r);
            for (int c = 0; c < cols; ++c) {
                const float s = static_cast<float>(ps[c]);
                const float b = static_cast<float>(pb[c]);
                const float diff = std::abs(s - b);
                if (diff >= edgeThresh) {
                    pd[c] = ps[c];
                } else {
                    const float w = maxBlend * (1.0f - diff / edgeThresh);
                    const float clean = s + w * (b - s);
                    pd[c] = static_cast<uint8_t>(std::clamp(clean + 0.5f, 0.0f, 255.0f));
                }
            }
        }
    });

    outY8 = denoiseY_;
    outU8 = denoiseU_;
    outV8 = denoiseV_;
}

} // namespace mma
