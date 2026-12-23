#pragma once

#include "EvmTypes.h"

namespace mma {

/**
 * Spatial-ensemble Welch/Hann 1D FFT vibration analyzer using OpenCV cv::dft.
 *
 * Processes an (numFrames x numCells) matrix of ROI sub-block intensities so oscillating
 * bright/dark edges inside a selected ROI box add constructively in magnitude spectrum
 * rather than canceling out spatially.
 */
class FftSpectrumAnalyzer {
public:
    static FftSpectrumOutput analyzeEnsemble(
        const float* cellTimeSeries,
        int numFrames,
        int numCells,
        float sampleRateFps
    );
};

} // namespace mma
