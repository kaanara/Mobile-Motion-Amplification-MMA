#include "I420FramePreprocessor.h"
#include <opencv2/imgproc.hpp>
#include <algorithm>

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

} // namespace mma
