#pragma once

#include <cstdint>
#include <vector>

namespace mma {

struct EvmConfig {
    int srcWidth = 1920;
    int srcHeight = 1080;
    int rotationDegrees = 0;   // 0, 90, 180, 270 clockwise to upright
    bool enableCrop = false;   // true in native ROI Crop mode
    int cropLeft = 0;          // in upright pixel coordinates
    int cropTop = 0;
    int cropWidth = 0;
    int cropHeight = 0;
    int outWidth = 1920;       // final upright output dimensions (even / aligned)
    int outHeight = 1080;
    float fps = 240.0f;
    float lowHz = 18.0f;
    float highHz = 42.0f;
    float alpha = 45.0f;
    int pyramidLevels = 4;     // 3..5
    float chromaAttenuation = 0.15f;
    float lambdaCutoff = 16.0f;
    int denoiseStrength = 1;   // 0 = Off, 1 = Balanced, 2 = Strong
    bool preferVulkan = true;
};

struct BiquadCoefficients {
    float b0 = 0.0f;
    float b1 = 0.0f; // Always 0 for bilinear 2nd-order Butterworth bandpass
    float b2 = 0.0f; // Always -b0
    float a1 = 0.0f;
    float a2 = 0.0f;
};

struct FftSpectrumOutput {
    std::vector<float> frequenciesHz;
    std::vector<float> magnitudesNormalized;
    std::vector<float> magnitudesDb;
    float dominantFrequencyHz = 0.0f;
    float dominantMagnitudeDb = -100.0f;
    float snrDb = 0.0f;
    std::vector<float> topHarmonicHz;
    std::vector<float> topHarmonicDb;
    std::vector<float> topHarmonicNorm;
};

struct HeatmapTileOutput {
    float score = 0.0f;
    float dominantHz = 0.0f;
    float snrDb = 0.0f;
};

} // namespace mma
