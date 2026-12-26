#pragma once

#include "EvmTypes.h"
#include <opencv2/core.hpp>

namespace mma {

/**
 * Lightweight planar I420 preprocessor that normalizes rotation, optional ROI crop,
 * target resolution scaling, and optional edge-preserving spatial denoising without
 * allocating any pyramid buffers.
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
    cv::Mat blurY_, denoiseY_, denoiseU_, denoiseV_;
};

} // namespace mma
