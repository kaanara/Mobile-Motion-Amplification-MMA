package com.mma.s25ultra.domain.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class RoiMode(val label: String) {
    BOX("ROI Box"),
    CROSSHAIR("Crosshair Probe")
}

data class AlignedPixelRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

data class RoiSelection(
    val mode: RoiMode = RoiMode.BOX,
    val normLeft: Float = 0.30f,
    val normTop: Float = 0.30f,
    val normRight: Float = 0.70f,
    val normBottom: Float = 0.70f,
    val normCenterX: Float = 0.50f,
    val normCenterY: Float = 0.50f,
    val isStylusInput: Boolean = false,
    val stylusPressure: Float = 0f
) {
    fun normalized(): RoiSelection {
        val l = min(normLeft, normRight).coerceIn(0f, 0.96f)
        val r = max(normLeft, normRight).coerceIn(l + 0.04f, 1f)
        val t = min(normTop, normBottom).coerceIn(0f, 0.96f)
        val b = max(normTop, normBottom).coerceIn(t + 0.04f, 1f)
        val cx = if (mode == RoiMode.BOX) (l + r) * 0.5f else normCenterX.coerceIn(0.02f, 0.98f)
        val cy = if (mode == RoiMode.BOX) (t + b) * 0.5f else normCenterY.coerceIn(0.02f, 0.98f)
        return copy(
            normLeft = l,
            normTop = t,
            normRight = r,
            normBottom = b,
            normCenterX = cx,
            normCenterY = cy
        )
    }

    /**
     * Maps normalized ROI coordinates onto upright video pixel space, aligned to multiples of
     * [alignment] (default 32 px for 5-level Laplacian pyramids and Qualcomm HEVC/AVC hardware encoders)
     * and enforcing a minimum [minDimension] (default 128 px for hardware MediaCodec encoders).
     */
    fun toAlignedPixelRect(
        frameWidth: Int,
        frameHeight: Int,
        alignment: Int = 32,
        minDimension: Int = 128
    ): AlignedPixelRect {
        val safeAlign = max(2, alignment)
        val clean = normalized()

        val maxAlignedW = (frameWidth / safeAlign) * safeAlign
        val maxAlignedH = (frameHeight / safeAlign) * safeAlign
        if (maxAlignedW <= 0 || maxAlignedH <= 0) {
            return AlignedPixelRect(0, 0, frameWidth and 1.inv(), frameHeight and 1.inv())
        }

        val effectiveMinW = min(minDimension, maxAlignedW)
        val effectiveMinH = min(minDimension, maxAlignedH)

        if (clean.mode == RoiMode.CROSSHAIR) {
            val patchW = min(256, maxAlignedW).coerceAtLeast(effectiveMinW)
            val patchH = min(256, maxAlignedH).coerceAtLeast(effectiveMinH)
            val cx = (clean.normCenterX * frameWidth).roundToInt()
            val cy = (clean.normCenterY * frameHeight).roundToInt()
            val rawLeft = (cx - patchW / 2).coerceIn(0, frameWidth - patchW)
            val rawTop = (cy - patchH / 2).coerceIn(0, frameHeight - patchH)
            return AlignedPixelRect(
                left = rawLeft and 1.inv(),
                top = rawTop and 1.inv(),
                width = patchW,
                height = patchH
            )
        }

        val rawW = ((clean.normRight - clean.normLeft) * frameWidth).roundToInt()
        val rawH = ((clean.normBottom - clean.normTop) * frameHeight).roundToInt()

        val alignedW = (((rawW + safeAlign / 2) / safeAlign) * safeAlign)
            .coerceIn(effectiveMinW, maxAlignedW)
        val alignedH = (((rawH + safeAlign / 2) / safeAlign) * safeAlign)
            .coerceIn(effectiveMinH, maxAlignedH)

        val centerPxX = ((clean.normLeft + clean.normRight) * 0.5f * frameWidth).roundToInt()
        val centerPxY = ((clean.normTop + clean.normBottom) * 0.5f * frameHeight).roundToInt()

        val left = (centerPxX - alignedW / 2)
            .coerceIn(0, frameWidth - alignedW) and 1.inv()
        val top = (centerPxY - alignedH / 2)
            .coerceIn(0, frameHeight - alignedH) and 1.inv()

        return AlignedPixelRect(left = left, top = top, width = alignedW, height = alignedH)
    }

    /**
     * Smaller unpadded probe rectangle specifically for FFT pixel sampling around a crosshair or box.
     */
    fun toFftProbePixelRect(frameWidth: Int, frameHeight: Int): AlignedPixelRect {
        val clean = normalized()
        if (clean.mode == RoiMode.CROSSHAIR) {
            val radius = 12
            val cx = (clean.normCenterX * frameWidth).roundToInt().coerceIn(radius, max(radius, frameWidth - radius))
            val cy = (clean.normCenterY * frameHeight).roundToInt().coerceIn(radius, max(radius, frameHeight - radius))
            val left = (cx - radius).coerceAtLeast(0)
            val top = (cy - radius).coerceAtLeast(0)
            val w = min(radius * 2, frameWidth - left).coerceAtLeast(4)
            val h = min(radius * 2, frameHeight - top).coerceAtLeast(4)
            return AlignedPixelRect(left, top, w, h)
        }
        val left = (clean.normLeft * frameWidth).roundToInt().coerceIn(0, max(0, frameWidth - 8))
        val top = (clean.normTop * frameHeight).roundToInt().coerceIn(0, max(0, frameHeight - 8))
        val right = (clean.normRight * frameWidth).roundToInt().coerceIn(left + 8, frameWidth)
        val bottom = (clean.normBottom * frameHeight).roundToInt().coerceIn(top + 8, frameHeight)
        return AlignedPixelRect(left, top, right - left, bottom - top)
    }
}
