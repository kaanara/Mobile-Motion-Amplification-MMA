#include "FftSpectrumAnalyzer.h"
#include <opencv2/core.hpp>
#include <algorithm>
#include <cmath>
#include <numeric>

namespace mma {

FftSpectrumOutput FftSpectrumAnalyzer::analyzeEnsemble(
    const float* cellTimeSeries,
    int numFrames,
    int numCells,
    float sampleRateFps
) {
    FftSpectrumOutput out;
    if (!cellTimeSeries || numFrames < 16 || numCells < 1 || sampleRateFps <= 1.0f) {
        return out;
    }

    constexpr float kPi = 3.14159265358979323846f;
    // Zero-pad 2x for smooth spectral peak localization
    const int nfft = std::max(256, cv::getOptimalDFTSize(numFrames * 2));
    const int numBins = nfft / 2 + 1;
    const float df = sampleRateFps / static_cast<float>(nfft);

    std::vector<float> window(numFrames);
    float windowCoherentSum = 0.0f;
    for (int n = 0; n < numFrames; ++n) {
        const float w = 0.5f * (1.0f - std::cos((2.0f * kPi * static_cast<float>(n)) /
                                                 static_cast<float>(numFrames)));
        window[n] = w;
        windowCoherentSum += w;
    }
    const float scale = (windowCoherentSum > 1e-6f) ? (2.0f / windowCoherentSum) : 1.0f;

    std::vector<double> powerSum(numBins, 0.0);
    std::vector<float> dftIn(nfft, 0.0f);
    std::vector<float> dftSpec(nfft, 0.0f);

    // Precompute linear regression denominator for detrending each sub-cell
    const double meanN = 0.5 * static_cast<double>(numFrames - 1);
    double denomN = 0.0;
    for (int n = 0; n < numFrames; ++n) {
        const double dn = static_cast<double>(n) - meanN;
        denomN += dn * dn;
    }

    for (int cell = 0; cell < numCells; ++cell) {
        double meanY = 0.0;
        for (int n = 0; n < numFrames; ++n) {
            meanY += static_cast<double>(cellTimeSeries[n * numCells + cell]);
        }
        meanY /= static_cast<double>(numFrames);

        double numSlope = 0.0;
        for (int n = 0; n < numFrames; ++n) {
            const double dn = static_cast<double>(n) - meanN;
            const double dy = static_cast<double>(cellTimeSeries[n * numCells + cell]) - meanY;
            numSlope += dn * dy;
        }
        const double slope = (denomN > 1e-9) ? (numSlope / denomN) : 0.0;

        std::fill(dftIn.begin(), dftIn.end(), 0.0f);
        for (int n = 0; n < numFrames; ++n) {
            const double trend = meanY + slope * (static_cast<double>(n) - meanN);
            const float detrended = static_cast<float>(
                static_cast<double>(cellTimeSeries[n * numCells + cell]) - trend
            );
            dftIn[n] = detrended * window[n];
        }

        cv::Mat inMat(1, nfft, CV_32FC1, dftIn.data());
        cv::Mat outMat(1, nfft, CV_32FC1, dftSpec.data());
        cv::dft(inMat, outMat, 0);

        // OpenCV CCS packed 1D real DFT format:
        // [Re(0), Re(1), Im(1), Re(2), Im(2), ..., Re(N/2-1), Im(N/2-1), Re(N/2)] (when N is even)
        powerSum[0] += static_cast<double>(dftSpec[0] * dftSpec[0]);
        int k = 1;
        for (int idx = 1; idx + 1 < nfft && k < numBins - 1; idx += 2, ++k) {
            const double re = static_cast<double>(dftSpec[idx]);
            const double im = static_cast<double>(dftSpec[idx + 1]);
            powerSum[k] += (re * re + im * im);
        }
        if ((nfft % 2) == 0 && numBins - 1 < nfft) {
            const double nyqRe = static_cast<double>(dftSpec[nfft - 1]);
            powerSum[numBins - 1] += nyqRe * nyqRe;
        }
    }

    out.frequenciesHz.resize(numBins);
    out.magnitudesNormalized.resize(numBins, 0.0f);
    out.magnitudesDb.resize(numBins, -100.0f);

    std::vector<float> rawAmp(numBins, 0.0f);
    for (int k = 0; k < numBins; ++k) {
        out.frequenciesHz[k] = static_cast<float>(k) * df;
        const double rmsMag = std::sqrt(powerSum[k] / static_cast<double>(numCells));
        rawAmp[k] = static_cast<float>(rmsMag) * scale;
    }

    // Ignore ultra-low < 0.8 Hz camera drift when locating mechanical vibration peaks
    const int minSearchBin = std::max(2, static_cast<int>(std::ceil(0.8f / df)));
    const int maxSearchBin = std::max(minSearchBin + 1, numBins - 2);

    float maxAmp = 1e-7f;
    int bestBin = minSearchBin;
    for (int k = minSearchBin; k <= maxSearchBin; ++k) {
        if (rawAmp[k] > maxAmp) {
            maxAmp = rawAmp[k];
            bestBin = k;
        }
    }

    std::vector<float> noiseSample;
    noiseSample.reserve(maxSearchBin - minSearchBin + 1);
    for (int k = 0; k < numBins; ++k) {
        const float norm = (maxAmp > 1e-7f) ? std::clamp(rawAmp[k] / maxAmp, 0.0f, 1.0f) : 0.0f;
        out.magnitudesNormalized[k] = norm;
        const float db = 20.0f * std::log10(std::max(rawAmp[k], 1e-6f));
        out.magnitudesDb[k] = db;
        if (k >= minSearchBin && k <= maxSearchBin) {
            noiseSample.push_back(db);
        }
    }

    // Parabolic log-magnitude sub-bin frequency refinement around bestBin
    float refinedBin = static_cast<float>(bestBin);
    if (bestBin > 1 && bestBin + 1 < numBins) {
        const float alpha = std::log(std::max(rawAmp[bestBin - 1], 1e-7f));
        const float beta  = std::log(std::max(rawAmp[bestBin], 1e-7f));
        const float gamma = std::log(std::max(rawAmp[bestBin + 1], 1e-7f));
        const float denom = alpha - 2.0f * beta + gamma;
        if (std::abs(denom) > 1e-6f) {
            const float delta = 0.5f * (alpha - gamma) / denom;
            refinedBin += std::clamp(delta, -0.5f, 0.5f);
        }
    }

    out.dominantFrequencyHz = refinedBin * df;
    out.dominantMagnitudeDb = out.magnitudesDb[bestBin];

    float medianDb = -80.0f;
    if (!noiseSample.empty()) {
        std::nth_element(noiseSample.begin(), noiseSample.begin() + noiseSample.size() / 2, noiseSample.end());
        medianDb = noiseSample[noiseSample.size() / 2];
    }
    out.snrDb = std::max(0.0f, out.dominantMagnitudeDb - medianDb);

    // Collect top 3 distinct local spectral peaks (separated by at least 1.5 Hz)
    struct PeakCand {
        int bin;
        float amp;
    };
    std::vector<PeakCand> localPeaks;
    for (int k = minSearchBin; k <= maxSearchBin; ++k) {
        if (rawAmp[k] > rawAmp[k - 1] && rawAmp[k] >= rawAmp[k + 1]) {
            localPeaks.push_back({k, rawAmp[k]});
        }
    }
    std::sort(localPeaks.begin(), localPeaks.end(), [](const PeakCand& a, const PeakCand& b) {
        return a.amp > b.amp;
    });

    const int minBinSep = std::max(2, static_cast<int>(std::round(1.5f / df)));
    std::vector<int> chosenBins;
    for (const auto& cand : localPeaks) {
        bool tooClose = false;
        for (int existing : chosenBins) {
            if (std::abs(cand.bin - existing) < minBinSep) {
                tooClose = true;
                break;
            }
        }
        if (!tooClose) {
            chosenBins.push_back(cand.bin);
            out.topHarmonicHz.push_back(static_cast<float>(cand.bin) * df);
            out.topHarmonicDb.push_back(out.magnitudesDb[cand.bin]);
            out.topHarmonicNorm.push_back(out.magnitudesNormalized[cand.bin]);
            if (chosenBins.size() >= 3) break;
        }
    }

    return out;
}

} // namespace mma
