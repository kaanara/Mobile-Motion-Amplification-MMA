#pragma once

#include "EvmTypes.h"
#include <vector>

namespace mma {

/**
 * Spatial-ensemble Welch/Hann 1D FFT vibration analyzer using OpenCV cv::dft.
 *
 * - analyzeEnsemble: processes an (numFrames x numCells) matrix of ROI sub-block intensities
 *   so oscillating edges add constructively in magnitude spectrum. Supports custom minSearchHz
 *   (e.g. 0.12 Hz for breathing motion or 0.8 Hz for mechanical/pulse vibrations).
 * - analyzeHeatmapGrid: scans an entire spatial tile grid (numTiles x cellsPerTile) in one
 *   fast native pass to detect localized vibration hotspots and scene-wide lighting flicker.
 */
class FftSpectrumAnalyzer {
public:
    static FftSpectrumOutput analyzeEnsemble(
        const float* cellTimeSeries,
        int numFrames,
        int numCells,
        float sampleRateFps,
        float minSearchHz = 0.8f
    );

    static std::vector<HeatmapTileOutput> analyzeHeatmapGrid(
        const float* flatTileCellSeries,
        int numFrames,
        int numTiles,
        int cellsPerTile,
        float sampleRateFps,
        float minSearchHz = 0.8f
    );
};

} // namespace mma
