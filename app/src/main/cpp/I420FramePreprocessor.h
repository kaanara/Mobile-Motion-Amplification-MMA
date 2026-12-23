#pragma once

#include "EvmTypes.h"
#include <opencv2/core.hpp>

namespace mma {

/**
 * Lightweight planar I420 preprocessor that normalizes rotation, optional ROI crop,
 * and target resolution scaling without allocating any pyramid buffers.
 * Shared by both VulkanEvmEngine and OpenCvEvmEngine to eliminate duplicate RAM usage.
 */
class I420FramePreprocessor {
public:
    bool configure(const EvmConfig& config);

    void preprocessI420ToPlanes(
        const uint8_t* inI420,
        cv::Mat& outY8,
        cv::Mat& outU8,
        cv::Mat& outV8
    );

private:
    EvmConfig config_{};
    cv::Mat rotY_, rotU_, rotV_;
};

} // namespace mma
