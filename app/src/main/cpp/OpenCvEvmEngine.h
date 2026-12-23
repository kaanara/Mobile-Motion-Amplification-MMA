#pragma once

#include "EvmTypes.h"
#include "I420FramePreprocessor.h"
#include "IirBandpassFilter.h"
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <vector>

namespace mma {

/**
 * Multithreaded C++20 / OpenCV NDK Eulerian Video Magnification engine using
 * cv::parallel_for_ and architecture SIMD acceleration (ARM NEON / x86 SIMD).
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

private:
    EvmConfig config_{};
    BiquadCoefficients biquad_{};
    std::vector<float> levelAlphas_{};
    bool isFirstFrame_ = true;

    I420FramePreprocessor preproc_{};
    cv::Mat fullU8_, fullV8_;

    // Preallocated Gaussian, Laplacian, DF2T IIR state (s1, s2), and Reconstruction pyramids
    std::vector<cv::Mat> gaussPyr_;
    std::vector<cv::Mat> lapPyr_;
    std::vector<cv::Mat> state1Pyr_;
    std::vector<cv::Mat> state2Pyr_;
    std::vector<cv::Mat> magLapPyr_;
    std::vector<cv::Mat> upScratch_;
    cv::Mat reconCur_;

    cv::Mat outY8_, outUFull8_, outVFull8_, outUHalf8_, outVHalf8_;
};

} // namespace mma
