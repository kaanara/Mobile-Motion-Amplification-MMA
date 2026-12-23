package com.mma.motionamp.domain.model

import android.graphics.Bitmap
import android.net.Uri

data class VideoClipMeta(
    val uri: Uri,
    val localFilePath: String?,
    val displayName: String,
    val codedWidth: Int,
    val codedHeight: Int,
    val rotationDegrees: Int,
    val detectedFps: Float,
    val durationMs: Long,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = minOf(durationMs, 5_000L),
    val lensTag: String = "Imported Clip",
    val firstFrameBitmap: Bitmap? = null
) {
    val uprightWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) codedHeight else codedWidth

    val uprightHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) codedWidth else codedHeight

    val trimmedDurationMs: Long
        get() = (trimEndMs - trimStartMs).coerceAtLeast(100L)

    val nyquistHz: Float
        get() = (detectedFps * 0.5f).coerceAtLeast(1.0f)

    val estimatedTrimmedFrames: Int
        get() = ((trimmedDurationMs / 1000.0) * detectedFps).toInt().coerceAtLeast(1)
}

data class EvmRenderOutput(
    val outputFilePath: String,
    val sourceFilePathOrUri: String,
    val width: Int,
    val height: Int,
    val encodedFps: Float,
    val processedFrames: Int,
    val elapsedMs: Long,
    val backendUsed: String,
    val paramsUsed: EvmParams,
    val roiUsed: RoiSelection
)
