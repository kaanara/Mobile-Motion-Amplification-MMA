package com.mma.motionamp.domain.model

import kotlin.math.max
import kotlin.math.min

enum class DenoiseStrength(
    val level: Int,
    val label: String,
    val subtitle: String
) {
    OFF(0, "Off", "Raw linear gain"),
    BALANCED(1, "Balanced", "Noise coring"),
    STRONG(2, "Strong", "Low-light / 240fps")
}

enum class AnalysisPresetMode(
    val label: String,
    val minSearchHz: Float
) {
    MECHANICAL("Mechanical", 0.8f),
    BIO_PULSE("Pulse (BPM)", 0.75f),
    BIO_BREATHING("Breathing", 0.12f)
}

enum class ProcessingResolutionMode(
    val label: String,
    val subtitle: String,
    val targetLongEdge: Int
) {
    FAST_720P(
        label = "720p Fast",
        subtitle = "Low RAM • ~30 MB CPU",
        targetLongEdge = 1280
    ),
    BALANCED_1080P(
        label = "1080p HD",
        subtitle = "Balanced • ~66 MB CPU",
        targetLongEdge = 1920
    ),
    ROI_NATIVE_CROP(
        label = "ROI Crop",
        subtitle = "1:1 native pixels in ROI",
        targetLongEdge = 3840
    )
}

data class EvmParams(
    val lowHz: Float = 4.0f,
    val highHz: Float = 12.0f,
    val alpha: Float = 45.0f,
    val pyramidLevels: Int = 4,
    val resolutionMode: ProcessingResolutionMode = ProcessingResolutionMode.BALANCED_1080P,
    val useVulkanCompute: Boolean = true,
    val denoiseStrength: DenoiseStrength = DenoiseStrength.BALANCED,
    val chromaAttenuation: Float = 0.15f,
    val spatialLambdaCutoff: Float = 16.0f,
    val bakeSlowMo30FpsOnExport: Boolean = false
) {
    fun clampedToVideoFps(videoFps: Float): EvmParams {
        val safeFps = videoFps.coerceAtLeast(10.0f)
        val nyquistMax = max(1.5f, (safeFps * 0.5f) - 0.5f)
        val minAllowed = 0.15f
        val clampedLow = lowHz.coerceIn(minAllowed, max(minAllowed, nyquistMax - 0.35f))
        val clampedHigh = highHz.coerceIn(min(nyquistMax, clampedLow + 0.35f), nyquistMax)
        return copy(
            lowHz = clampedLow,
            highHz = clampedHigh,
            alpha = alpha.coerceIn(10.0f, 100.0f),
            pyramidLevels = pyramidLevels.coerceIn(3, 5)
        )
    }

    companion object {
        fun nyquistLimitHz(videoFps: Float): Float {
            return max(1.0f, videoFps * 0.5f)
        }
    }
}
