#include "FftSpectrumAnalyzer.h"
#include <opencv2/core.hpp>
#include <algorithm>
#include <cmath>
#include <numeric>

namespace mma {

namespace {

struct DftContext {
    int numFrames = 0;
    int nfft = 256;
    int numBins = 129;
    float df = 1.0f;
    float scale = 1.0f;
    double meanN = 0.0;
    double denomN = 0.0;
    std::vector<float> window;

    void init(int frames, float sampleRateFps) {
        numFrames = frames;
        constexpr float kPi = 3.14159265358979323846f;
        nfft = std::max(256, cv::getOptimalDFTSize(frames * 2));
        numBins = nfft / 2 + 1;
        df = sampleRateFps / static_cast<float>(nfft);

        window.resize(frames);
        float windowCoherentSum = 0.0f;
        for (int n = 0; n < frames; ++n) {
            const float w = 0.5f * (1.0f - std::cos((2.0f * kPi * static_cast<float>(n)) /
                                                     static_cast<float>(frames)));
            window[n] = w;
            windowCoherentSum += w;
        }
        scale = (windowCoherentSum > 1e-6f) ? (2.0f / windowCoherentSum) : 1.0f;

        meanN = 0.5 * static_cast<double>(frames - 1);
        denomN = 0.0;
        for (int n = 0; n < frames; ++n) {
            const double dn = static_cast<double>(n) - meanN;
            denomN += dn * dn;
        }
    }
};

void accumulateCellPower(
    const DftContext& ctx,
    const float* series,
    int stride,
    int colOffset,
    std::vector<float>& dftIn,
    std::vector<float>& dftSpec,
    std::vector<double>& powerSum
) {
    double meanY = 0.0;
    for (int n = 0; n < ctx.numFrames; ++n) {
        meanY += static_cast<double>(series[n * stride + colOffset]);
    }
    meanY /= static_cast<double>(ctx.numFrames);

    double numSlope = 0.0;
    for (int n = 0; n < ctx.numFrames; ++n) {
        const double dn = static_cast<double>(n) - ctx.meanN;
        const double dy = static_cast<double>(series[n * stride + colOffset]) - meanY;
        numSlope += dn * dy;
    }
    const double slope = (ctx.denomN > 1e-9) ? (numSlope / ctx.denomN) : 0.0;

    std::fill(dftIn.begin(), dftIn.end(), 0.0f);
    for (int n = 0; n < ctx.numFrames; ++n) {
        const double trend = meanY + slope * (static_cast<double>(n) - ctx.meanN);
        const float detrended = static_cast<float>(
            static_cast<double>(series[n * stride + colOffset]) - trend
        );
        dftIn[n] = detrended * ctx.window[n];
    }

    cv::Mat inMat(1, ctx.nfft, CV_32FC1, dftIn.data());
    cv::Mat outMat(1, ctx.nfft, CV_32FC1, dftSpec.data());
    cv::dft(inMat, outMat, 0);

    powerSum[0] += static_cast<double>(dftSpec[0] * dftSpec[0]);
    int k = 1;
    for (int idx = 1; idx + 1 < ctx.nfft && k < ctx.numBins - 1; idx += 2, ++k) {
        const double re = static_cast<double>(dftSpec[idx]);
        const double im = static_cast<double>(dftSpec[idx + 1]);
        powerSum[k] += (re * re + im * im);
    }
    if ((ctx.nfft % 2) == 0 && ctx.numBins - 1 < ctx.nfft) {
        const double nyqRe = static_cast<double>(dftSpec[ctx.nfft - 1]);
        powerSum[ctx.numBins - 1] += nyqRe * nyqRe;
    }
}

} // namespace

FftSpectrumOutput FftSpectrumAnalyzer::analyzeEnsemble(
    const float* cellTimeSeries,
    int numFrames,
    int numCells,
    float sampleRateFps,
    float minSearchHz
) {
    FftSpectrumOutput out;
    if (!cellTimeSeries || numFrames < 16 || numCells < 1 || sampleRateFps <= 1.0f) {
        return out;
    }

    DftContext ctx;
    ctx.init(numFrames, sampleRateFps);

    std::vector<double> powerSum(ctx.numBins, 0.0);
    std::vector<float> dftIn(ctx.nfft, 0.0f);
    std::vector<float> dftSpec(ctx.nfft, 0.0f);

    for (int cell = 0; cell < numCells; ++cell) {
        accumulateCellPower(ctx, cellTimeSeries, numCells, cell, dftIn, dftSpec, powerSum);
    }

    out.frequenciesHz.resize(ctx.numBins);
    out.magnitudesNormalized.resize(ctx.numBins, 0.0f);
    out.magnitudesDb.resize(ctx.numBins, -100.0f);

    std::vector<float> rawAmp(ctx.numBins, 0.0f);
    for (int k = 0; k < ctx.numBins; ++k) {
        out.frequenciesHz[k] = static_cast<float>(k) * ctx.df;
        const double rmsMag = std::sqrt(powerSum[k] / static_cast<double>(numCells));
        rawAmp[k] = static_cast<float>(rmsMag) * ctx.scale;
    }

    const float safeMinHz = std::max(0.10f, minSearchHz);
    const int minSearchBin = std::clamp(
        static_cast<int>(std::ceil(safeMinHz / ctx.df)),
        1,
        std::max(1, ctx.numBins - 3)
    );
    const int maxSearchBin = std::max(minSearchBin + 1, ctx.numBins - 2);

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
    for (int k = 0; k < ctx.numBins; ++k) {
        const float norm = (maxAmp > 1e-7f) ? std::clamp(rawAmp[k] / maxAmp, 0.0f, 1.0f) : 0.0f;
        out.magnitudesNormalized[k] = norm;
        const float db = 20.0f * std::log10(std::max(rawAmp[k], 1e-6f));
        out.magnitudesDb[k] = db;
        if (k >= minSearchBin && k <= maxSearchBin) {
            noiseSample.push_back(db);
        }
    }

    float refinedBin = static_cast<float>(bestBin);
    if (bestBin > 1 && bestBin + 1 < ctx.numBins) {
        const float alpha = std::log(std::max(rawAmp[bestBin - 1], 1e-7f));
        const float beta  = std::log(std::max(rawAmp[bestBin], 1e-7f));
        const float gamma = std::log(std::max(rawAmp[bestBin + 1], 1e-7f));
        const float denom = alpha - 2.0f * beta + gamma;
        if (std::abs(denom) > 1e-6f) {
            const float delta = 0.5f * (alpha - gamma) / denom;
            refinedBin += std::clamp(delta, -0.5f, 0.5f);
        }
    }

    out.dominantFrequencyHz = refinedBin * ctx.df;
    out.dominantMagnitudeDb = out.magnitudesDb[bestBin];

    float medianDb = -80.0f;
    if (!noiseSample.empty()) {
        std::nth_element(noiseSample.begin(), noiseSample.begin() + noiseSample.size() / 2, noiseSample.end());
        medianDb = noiseSample[noiseSample.size() / 2];
    }
    out.snrDb = std::max(0.0f, out.dominantMagnitudeDb - medianDb);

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

    const int minBinSep = std::max(2, static_cast<int>(std::round(std::min(1.5f, safeMinHz * 1.5f) / ctx.df)));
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
            out.topHarmonicHz.push_back(static_cast<float>(cand.bin) * ctx.df);
            out.topHarmonicDb.push_back(out.magnitudesDb[cand.bin]);
            out.topHarmonicNorm.push_back(out.magnitudesNormalized[cand.bin]);
            if (chosenBins.size() >= 3) break;
        }
    }

    return out;
}

std::vector<HeatmapTileOutput> FftSpectrumAnalyzer::analyzeHeatmapGrid(
    const float* flatTileCellSeries,
    int numFrames,
    int numTiles,
    int cellsPerTile,
    float sampleRateFps,
    float minSearchHz
) {
    std::vector<HeatmapTileOutput> results;
    if (!flatTileCellSeries || numFrames < 16 || numTiles < 1 || cellsPerTile < 1 || sampleRateFps <= 1.0f) {
        return results;
    }

    DftContext ctx;
    ctx.init(numFrames, sampleRateFps);

    const float safeMinHz = std::max(0.10f, minSearchHz);
    const int minSearchBin = std::clamp(
        static_cast<int>(std::ceil(safeMinHz / ctx.df)),
        1,
        std::max(1, ctx.numBins - 3)
    );
    const int maxSearchBin = std::max(minSearchBin + 1, ctx.numBins - 2);
    const int totalCols = numTiles * cellsPerTile;

    results.resize(numTiles);

    cv::parallel_for_(cv::Range(0, numTiles), [&](const cv::Range& range) {
        std::vector<double> powerSum(ctx.numBins, 0.0);
        std::vector<float> dftIn(ctx.nfft, 0.0f);
        std::vector<float> dftSpec(ctx.nfft, 0.0f);
        std::vector<float> noiseSample;
        noiseSample.reserve(maxSearchBin - minSearchBin + 1);

        for (int tile = range.start; tile < range.end; ++tile) {
            std::fill(powerSum.begin(), powerSum.end(), 0.0);
            const int baseCol = tile * cellsPerTile;
            for (int c = 0; c < cellsPerTile; ++c) {
                accumulateCellPower(ctx, flatTileCellSeries, totalCols, baseCol + c, dftIn, dftSpec, powerSum);
            }

            float maxAmp = 1e-7f;
            int bestBin = minSearchBin;
            noiseSample.clear();

            for (int k = minSearchBin; k <= maxSearchBin; ++k) {
                const float amp = static_cast<float>(
                    std::sqrt(powerSum[k] / static_cast<double>(cellsPerTile))
                ) * ctx.scale;
                if (amp > maxAmp) {
                    maxAmp = amp;
                    bestBin = k;
                }
                noiseSample.push_back(20.0f * std::log10(std::max(amp, 1e-6f)));
            }

            float medianDb = -80.0f;
            if (!noiseSample.empty()) {
                std::nth_element(noiseSample.begin(), noiseSample.begin() + noiseSample.size() / 2, noiseSample.end());
                medianDb = noiseSample[noiseSample.size() / 2];
            }
            const float domDb = 20.0f * std::log10(std::max(maxAmp, 1e-6f));
            const float snrDb = std::max(0.0f, domDb - medianDb);

            // Weight amplitude by SNR prominence so rhythmic edges stand out clearly over sensor grain
            const float snrWeight = std::clamp(snrDb / 6.0f, 0.15f, 3.0f);
            results[tile].score = maxAmp * snrWeight;
            results[tile].dominantHz = static_cast<float>(bestBin) * ctx.df;
            results[tile].snrDb = snrDb;
        }
    });

    return results;
}

} // namespace mma
