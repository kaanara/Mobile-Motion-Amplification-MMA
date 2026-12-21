package com.mma.s25ultra.domain.model

import kotlin.math.max
import kotlin.math.min

enum class ProcessingResolutionMode(
    val label: String,
    val subtitle: String,
    val targetLongEdge: Int
) {
    FAST_720P(
        label = "720p Fast",
        subtitle = "Fastest turnaround • ~30 MB RAM",
        targetLongEdge = 1280
    ),
    BALANCED_1080P(
        label = "1080p Balanced",
        subtitle = "Full HD detail • ~66 MB RAM",
        targetLongEdge = 1920
    ),
    ROI_4K_CROP(
        label = "4K ROI Crop",
        subtitle = "1:1 sensor pixels inside S Pen box",
        targetLongEdge = 3840
    )
}

data class EvmParams(
    val lowHz: Float = 18.0f,
    val highHz: Float = 42.0f,
    val alpha: Float = 45.0f,
    val pyramidLevels: Int = 4,
    val resolutionMode: ProcessingResolutionMode = ProcessingResolutionMode.BALANCED_1080P,
    val useVulkanAdreno: Boolean = true,
    val chromaAttenuation: Float = 0.15f,
    val spatialLambdaCutoff: Float = 16.0f,
    val bakeSlowMo30FpsOnExport: Boolean = false
) {
    fun clampedToVideoFps(videoFps: Float): EvmParams {
        val safeFps = videoFps.coerceAtLeast(10.0f)
        val nyquistMax = max(1.5f, (safeFps * 0.5f) - 0.5f)
        val minAllowed = 0.2f
        val clampedLow = lowHz.coerceIn(minAllowed, max(minAllowed, nyquistMax - 0.5f))
        val clampedHigh = highHz.coerceIn(min(nyquistMax, clampedLow + 0.5f), nyquistMax)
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
