#pragma once

#include "EvmTypes.h"
#include "IirBandpassFilter.h"
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <vector>

namespace mma {

/**
 * Multithreaded C++20 / OpenCV NDK Eulerian Video Magnification engine optimized
 * for Snapdragon 8 Elite Oryon CPU cores (ARMv9 NEON + cv::parallel_for_).
 *
 * Maintains only two Direct Form II Transposed (DF2T) float32 state pyramids in memory
 * (~66 MB at 1080p) regardless of clip duration, with zero per-frame heap allocations.
 */
class OpenCvEvmEngine {
public:
    OpenCvEvmEngine() = default;
    ~OpenCvEvmEngine() = default;

    bool initialize(const EvmConfig& config);

    /**
     * Processes a single packed planar I420 input frame (srcWidth x srcHeight)
     * and writes the magnified packed planar I420 output frame (outWidth x outHeight).
     */
    bool processFrameI420(const uint8_t* inI420, uint8_t* outI420);

    /**
     * Helper also shared with VulkanEvmEngine to normalize rotation, optional 4K ROI crop,
     * and target resolution scaling on planar I420 input before pyramid processing.
     */
    void preprocessI420ToPlanes(
        const uint8_t* inI420,
        cv::Mat& outY8,
        cv::Mat& outU8,
        cv::Mat& outV8
    );

private:
    EvmConfig config_{};
    BiquadCoefficients biquad_{};
    std::vector<float> levelAlphas_{};
    bool isFirstFrame_ = true;

    // Reusable scratch planes for rotation / crop / resize (zero per-frame mallocs)
    cv::Mat rotY_, rotU_, rotV_;
    cv::Mat scaledY_, scaledU_, scaledV_;
    cv::Mat fullU8_, fullV8_;
    cv::Mat frameF32_; // CV_32FC3 (Y, U, V) in [0, 1]

    // Preallocated Gaussian, Laplacian, DF2T IIR state (s1, s2), and Reconstruction pyramids
    std::vector<cv::Mat> gaussPyr_;
    std::vector<cv::Mat> lapPyr_;
    std::vector<cv::Mat> state1Pyr_;
    std::vector<cv::Mat> state2Pyr_;
    std::vector<cv::Mat> magLapPyr_;
    std::vector<cv::Mat> upScratch_;
    cv::Mat reconCur_;

    cv::Mat outPlanes_[3];
    cv::Mat outY8_, outUFull8_, outVFull8_, outUHalf8_, outVHalf8_;
};

} // namespace mma
