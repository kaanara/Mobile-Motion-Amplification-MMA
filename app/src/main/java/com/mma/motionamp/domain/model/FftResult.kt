package com.mma.motionamp.domain.model

data class HarmonicPeak(
    val frequencyHz: Float,
    val magnitudeDb: Float,
    val normalizedAmplitude: Float
)

data class FftResult(
    val frequenciesHz: FloatArray,
    val magnitudesNormalized: FloatArray,
    val magnitudesDb: FloatArray,
    val dominantFrequencyHz: Float,
    val dominantMagnitudeDb: Float,
    val snrDb: Float,
    val harmonics: List<HarmonicPeak>,
    val sampleRateFps: Float,
    val analyzedFrames: Int,
    val frequencyResolutionHz: Float
) {
    val nyquistHz: Float get() = sampleRateFps * 0.5f

    fun suggestedBand(marginFraction: Float = 0.18f, minHalfWidthHz: Float = 2.5f): Pair<Float, Float> {
        return suggestedBandAround(dominantFrequencyHz, marginFraction, minHalfWidthHz)
    }

    fun suggestedBandAround(
        centerHz: Float,
        marginFraction: Float = 0.18f,
        minHalfWidthHz: Float = 2.0f
    ): Pair<Float, Float> {
        val halfWidth = maxOf(centerHz * marginFraction, minHalfWidthHz)
        val maxHz = maxOf(1.5f, nyquistHz - 0.5f)
        val low = (centerHz - halfWidth).coerceIn(0.2f, maxOf(0.2f, maxHz - 1.0f))
        val high = (centerHz + halfWidth).coerceIn(minOf(maxHz, low + 0.5f), maxHz)
        return low to high
    }

    fun toCsvString(deviceLabel: String = "Android"): String {
        val sb = StringBuilder(frequenciesHz.size * 32 + 128)
        sb.appendLine("# Mobile Motion Amplification ($deviceLabel) - Vibration FFT Spectrum")
        sb.appendLine("# Dominant_Hz=${"%.3f".format(dominantFrequencyHz)},Dominant_dB=${"%.2f".format(dominantMagnitudeDb)},SNR_dB=${"%.2f".format(snrDb)},FPS=${"%.2f".format(sampleRateFps)},Frames=$analyzedFrames")
        sb.appendLine("frequency_hz,normalized_magnitude,magnitude_db")
        for (i in frequenciesHz.indices) {
            sb.append("%.4f".format(frequenciesHz[i]))
            sb.append(',')
            sb.append("%.6f".format(magnitudesNormalized[i]))
            sb.append(',')
            sb.appendLine("%.3f".format(magnitudesDb[i]))
        }
        return sb.toString()
    }
}
