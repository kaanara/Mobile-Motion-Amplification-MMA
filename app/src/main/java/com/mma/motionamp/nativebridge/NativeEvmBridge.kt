package com.mma.motionamp.nativebridge

import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.HarmonicPeak
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.withSign

/**
 * Type-safe Kotlin bridge to `libmma_evm.so` (OpenCV 4.10 NDK + portable Vulkan 1.0+ Compute).
 */
object NativeEvmBridge {

    val isNativeLoaded: Boolean = runCatching {
        System.loadLibrary("mma_evm")
    }.isSuccess

    data class BiquadCoefficientsKt(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float
    )

    fun designButterworth2ndOrder(
        lowHz: Float,
        highHz: Float,
        sampleRateFps: Float
    ): BiquadCoefficientsKt {
        val fs = max(sampleRateFps, 4.0f)
        val nyquistGuard = (fs * 0.5f) * 0.98f
        val fLow = lowHz.coerceIn(0.05f, max(0.10f, nyquistGuard - 0.25f))
        val fHigh = highHz.coerceIn(fLow + 0.15f, max(fLow + 0.20f, nyquistGuard))

        val w1 = tan(PI.toFloat() * fLow / fs)
        val w2 = tan(PI.toFloat() * fHigh / fs)
        val bw = max(1e-6f, w2 - w1)
        val w0Sq = w1 * w2
        val norm = 1.0f + bw + w0Sq

        val b0 = bw / norm
        return BiquadCoefficientsKt(
            b0 = b0,
            b1 = 0.0f,
            b2 = -b0,
            a1 = (2.0f * (w0Sq - 1.0f)) / norm,
            a2 = (1.0f - bw + w0Sq) / norm
        )
    }

    /**
     * Exact Kotlin mirror of `mma::IirBandpassFilter::computeLevelAlphas` for JVM unit testing.
     */
    fun computeLevelAlphas(
        width: Int,
        height: Int,
        numLevels: Int,
        targetAlpha: Float,
        lambdaCutoff: Float = 16f,
        denoiseStrength: Int = 1
    ): FloatArray {
        val levels = numLevels.coerceIn(2, 6)
        val alphas = FloatArray(levels) { targetAlpha }
        val effLambda = when {
            denoiseStrength >= 2 -> max(lambdaCutoff, 28f)
            denoiseStrength == 1 -> max(lambdaCutoff, 22f)
            else -> lambdaCutoff
        }
        val delta = effLambda / (8.0f * (1.0f + targetAlpha))
        val exaggeration = 2.0f
        var lambda = sqrt((width * width + height * height).toFloat()) / 3.0f

        for (l in levels - 1 downTo 0) {
            val currAlpha = ((lambda / 8.0f) / delta - 1.0f) * exaggeration
            alphas[l] = when {
                l == 0 -> {
                    val fineCap = when {
                        denoiseStrength >= 2 -> 0.0f
                        denoiseStrength == 1 -> targetAlpha * 0.08f
                        else -> targetAlpha * 0.25f
                    }
                    min(fineCap, max(0.0f, currAlpha))
                }
                l == 1 && denoiseStrength > 0 -> {
                    val midCap = if (denoiseStrength >= 2) targetAlpha * 0.60f else targetAlpha * 0.85f
                    min(midCap, currAlpha.coerceIn(0.0f, targetAlpha))
                }
                else -> currAlpha.coerceIn(0.0f, targetAlpha)
            }
            lambda *= 0.5f
        }
        return alphas
    }

    fun computeCoringThresholdY(level: Int, denoiseStrength: Int): Float {
        if (denoiseStrength <= 0) return 0f
        val base = if (denoiseStrength >= 2) 0.0060f else 0.0028f
        return base * 0.60f.pow(level)
    }

    /**
     * Exact Kotlin mirror of `mma::IirBandpassFilter::applyTemporalCoringAndSoftClip`.
     */
    fun applyTemporalCoringAndSoftClip(
        y: Float,
        gain: Float,
        tau: Float,
        maxDelta: Float
    ): Float {
        if (tau <= 0f) return (gain * y).coerceIn(-maxDelta, maxDelta)
        val mag = abs(y)
        val edge0 = 0.35f * tau
        val edge1 = 1.85f * tau
        val t = ((mag - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        val att = t * t * (3f - 2f * t)
        val excess = max(0f, mag - edge0)
        val yClean = (excess * att).withSign(y)
        val rx = ((gain * yClean) / maxDelta).coerceIn(-3f, 3f)
        val rx2 = rx * rx
        val fastTanh = rx * (27f + rx2) / (27f + 9f * rx2)
        return maxDelta * fastTanh
    }

    fun probeVulkanGpuName(): String {
        return runCatching { nativeProbeVulkanGpuName() }.getOrDefault("")
    }

    fun analyzeFft(
        flatCellTimeSeries: FloatArray,
        numFrames: Int,
        numCells: Int,
        sampleRateFps: Float,
        minSearchHz: Float = 0.8f
    ): FftResult? {
        val packed = nativeAnalyzeEnsembleFft(
            flatCellTimeSeries, numFrames, numCells, sampleRateFps, minSearchHz
        )
        if (packed.size < 8) return null

        var cursor = 0
        val dominantHz = packed[cursor++]
        val dominantDb = packed[cursor++]
        val snrDb = packed[cursor++]
        val numHarmonics = packed[cursor++].toInt().coerceIn(0, 8)

        val harmonics = buildList {
            repeat(numHarmonics) {
                if (cursor + 2 < packed.size) {
                    add(
                        HarmonicPeak(
                            frequencyHz = packed[cursor++],
                            magnitudeDb = packed[cursor++],
                            normalizedAmplitude = packed[cursor++]
                        )
                    )
                }
            }
        }

        if (cursor >= packed.size) return null
        val numBins = packed[cursor++].toInt()
        if (numBins <= 1 || cursor + 3 * numBins > packed.size) return null

        val freqs = packed.copyOfRange(cursor, cursor + numBins)
        cursor += numBins
        val norms = packed.copyOfRange(cursor, cursor + numBins)
        cursor += numBins
        val dbs = packed.copyOfRange(cursor, cursor + numBins)

        val df = if (freqs.size >= 2) freqs[1] - freqs[0] else sampleRateFps / numFrames
        return FftResult(
            frequenciesHz = freqs,
            magnitudesNormalized = norms,
            magnitudesDb = dbs,
            dominantFrequencyHz = dominantHz,
            dominantMagnitudeDb = dominantDb,
            snrDb = snrDb,
            harmonics = harmonics,
            sampleRateFps = sampleRateFps,
            analyzedFrames = numFrames,
            frequencyResolutionHz = df
        )
    }

    fun analyzeHeatmapGrid(
        flatTileCellSeries: FloatArray,
        numFrames: Int,
        cols: Int,
        rows: Int,
        cellsPerTile: Int,
        sampleRateFps: Float,
        minSearchHz: Float = 0.8f
    ): VibrationHeatmapResult? {
        val numTiles = cols * rows
        if (numTiles <= 0 || numFrames < 16) return null
        val packed = nativeAnalyzeVibrationHeatmap(
            flatTileCellSeries, numFrames, numTiles, cellsPerTile, sampleRateFps, minSearchHz
        )
        if (packed.size < numTiles * 3) return null

        val rawScores = FloatArray(numTiles)
        val domHz = FloatArray(numTiles)
        val snrs = FloatArray(numTiles)
        var maxScore = 1e-6f
        var peakIdx = 0

        for (i in 0 until numTiles) {
            val s = packed[i * 3]
            val hz = packed[i * 3 + 1]
            val snr = packed[i * 3 + 2]
            rawScores[i] = s
            domHz[i] = hz
            snrs[i] = snr
            if (s > maxScore) {
                maxScore = s
                peakIdx = i
            }
        }

        val normalized = FloatArray(numTiles) { i ->
            (rawScores[i] / maxScore).coerceIn(0f, 1f)
        }

        val peakX = peakIdx % cols
        val peakY = peakIdx / cols

        // Expand peak cluster slightly to cover adjacent strong tiles for clean ROI framing
        var minTx = peakX
        var maxTx = peakX
        var minTy = peakY
        var maxTy = peakY
        for (y in max(0, peakY - 1)..min(rows - 1, peakY + 1)) {
            for (x in max(0, peakX - 1)..min(cols - 1, peakX + 1)) {
                if (normalized[y * cols + x] >= 0.45f) {
                    minTx = min(minTx, x)
                    maxTx = max(maxTx, x)
                    minTy = min(minTy, y)
                    maxTy = max(maxTy, y)
                }
            }
        }

        // Pad slightly so ROI covers at least 20% of frame width/height for healthy FFT & encoder dims
        val rawLeft = (minTx.toFloat() / cols - 0.04f).coerceIn(0f, 0.80f)
        val rawTop = (minTy.toFloat() / rows - 0.04f).coerceIn(0f, 0.80f)
        val rawRight = ((maxTx + 1).toFloat() / cols + 0.04f).coerceIn(rawLeft + 0.18f, 1f)
        val rawBottom = ((maxTy + 1).toFloat() / rows + 0.04f).coerceIn(rawTop + 0.18f, 1f)

        val suggestedRoi = RoiSelection(
            mode = RoiMode.BOX,
            normLeft = rawLeft,
            normTop = rawTop,
            normRight = rawRight,
            normBottom = rawBottom
        ).normalized()

        // Detect scene-wide lighting flicker when >45% of all tiles share a mains harmonic
        val mainsCandidates = listOf(50f, 60f, 100f, 120f)
        var globalFlicker: Float? = null
        for (mains in mainsCandidates) {
            val matchingTiles = (0 until numTiles).count { idx ->
                snrs[idx] >= 4f && abs(domHz[idx] - mains) <= 2.2f
            }
            if (matchingTiles >= (numTiles * 0.45f)) {
                globalFlicker = mains
                break
            }
        }

        return VibrationHeatmapResult(
            cols = cols,
            rows = rows,
            normalizedScores = normalized,
            dominantHzPerTile = domHz,
            snrDbPerTile = snrs,
            peakTileX = peakX,
            peakTileY = peakY,
            peakFrequencyHz = domHz[peakIdx],
            peakSnrDb = snrs[peakIdx],
            suggestedRoi = suggestedRoi,
            globalFlickerHz = globalFlicker
        )
    }

    class Session(
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        enableCrop: Boolean,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        val outWidth: Int,
        val outHeight: Int,
        fps: Float,
        lowHz: Float,
        highHz: Float,
        alpha: Float,
        pyramidLevels: Int,
        chromaAttenuation: Float,
        lambdaCutoff: Float,
        denoiseStrength: Int,
        preferVulkan: Boolean
    ) : Closeable {

        private var handle: Long = nativeCreateSession(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            rotationDegrees = rotationDegrees,
            enableCrop = enableCrop,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            outWidth = outWidth,
            outHeight = outHeight,
            fps = fps,
            lowHz = lowHz,
            highHz = highHz,
            alpha = alpha,
            pyramidLevels = pyramidLevels,
            chromaAttenuation = chromaAttenuation,
            lambdaCutoff = lambdaCutoff,
            denoiseStrength = denoiseStrength,
            preferVulkan = preferVulkan
        )

        val isValid: Boolean get() = handle != 0L

        val isUsingVulkan: Boolean
            get() = handle != 0L && nativeIsUsingVulkan(handle)

        val backendName: String
            get() = if (handle != 0L) nativeGetBackendName(handle) else "Closed"

        fun processFrameI420(inDirectI420: ByteBuffer, outDirectI420: ByteBuffer): Boolean {
            check(handle != 0L) { "Native EVM session already closed" }
            require(inDirectI420.isDirect && outDirectI420.isDirect) {
                "Direct ByteBuffers are required for zero-copy JNI EVM processing"
            }
            return nativeProcessFrameI420(handle, inDirectI420, outDirectI420)
        }

        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                nativeReleaseSession(h)
            }
        }
    }

    fun copyImagePlanesToI420(
        yBuf: ByteBuffer, yRowStride: Int, yPixelStride: Int, yLimit: Int,
        uBuf: ByteBuffer, uRowStride: Int, uPixelStride: Int, uLimit: Int,
        vBuf: ByteBuffer, vRowStride: Int, vPixelStride: Int, vLimit: Int,
        cropLeft: Int, cropTop: Int,
        width: Int, height: Int,
        copyWidth: Int, copyHeight: Int,
        dstI420: ByteBuffer
    ): Boolean {
        if (!isNativeLoaded || !yBuf.isDirect || !uBuf.isDirect || !vBuf.isDirect || !dstI420.isDirect) {
            return false
        }
        return nativeCopyImagePlanesToI420(
            yBuf, yRowStride, yPixelStride, yLimit,
            uBuf, uRowStride, uPixelStride, uLimit,
            vBuf, vRowStride, vPixelStride, vLimit,
            cropLeft, cropTop, width, height, copyWidth, copyHeight, dstI420
        )
    }

    fun copyI420ToImagePlanes(
        srcI420: ByteBuffer,
        width: Int, height: Int,
        yBuf: ByteBuffer, yRowStride: Int, yPixelStride: Int, yLimit: Int,
        uBuf: ByteBuffer, uRowStride: Int, uPixelStride: Int, uLimit: Int,
        vBuf: ByteBuffer, vRowStride: Int, vPixelStride: Int, vLimit: Int
    ): Boolean {
        if (!isNativeLoaded || !srcI420.isDirect || !yBuf.isDirect || !uBuf.isDirect || !vBuf.isDirect) {
            return false
        }
        return nativeCopyI420ToImagePlanes(
            srcI420, width, height,
            yBuf, yRowStride, yPixelStride, yLimit,
            uBuf, uRowStride, uPixelStride, uLimit,
            vBuf, vRowStride, vPixelStride, vLimit
        )
    }

    @JvmStatic
    private external fun nativeProbeVulkanGpuName(): String

    @JvmStatic
    private external fun nativeCreateSession(
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        enableCrop: Boolean,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        outWidth: Int,
        outHeight: Int,
        fps: Float,
        lowHz: Float,
        highHz: Float,
        alpha: Float,
        pyramidLevels: Int,
        chromaAttenuation: Float,
        lambdaCutoff: Float,
        denoiseStrength: Int,
        preferVulkan: Boolean
    ): Long

    @JvmStatic
    private external fun nativeProcessFrameI420(
        handle: Long,
        inDirectBuffer: ByteBuffer,
        outDirectBuffer: ByteBuffer
    ): Boolean

    @JvmStatic
    private external fun nativeIsUsingVulkan(handle: Long): Boolean

    @JvmStatic
    private external fun nativeGetBackendName(handle: Long): String

    @JvmStatic
    private external fun nativeReleaseSession(handle: Long)

    @JvmStatic
    private external fun nativeAnalyzeEnsembleFft(
        flatTimeSeries: FloatArray,
        numFrames: Int,
        numCells: Int,
        sampleRateFps: Float,
        minSearchHz: Float
    ): FloatArray

    @JvmStatic
    private external fun nativeAnalyzeVibrationHeatmap(
        flatTileCellSeries: FloatArray,
        numFrames: Int,
        numTiles: Int,
        cellsPerTile: Int,
        sampleRateFps: Float,
        minSearchHz: Float
    ): FloatArray

    @JvmStatic
    private external fun nativeCopyImagePlanesToI420(
        yBuf: ByteBuffer, yRowStride: Int, yPixelStride: Int, yLimit: Int,
        uBuf: ByteBuffer, uRowStride: Int, uPixelStride: Int, uLimit: Int,
        vBuf: ByteBuffer, vRowStride: Int, vPixelStride: Int, vLimit: Int,
        cropLeft: Int, cropTop: Int,
        width: Int, height: Int,
        copyWidth: Int, copyHeight: Int,
        dstI420: ByteBuffer
    ): Boolean

    @JvmStatic
    private external fun nativeCopyI420ToImagePlanes(
        srcI420: ByteBuffer,
        width: Int, height: Int,
        yBuf: ByteBuffer, yRowStride: Int, yPixelStride: Int, yLimit: Int,
        uBuf: ByteBuffer, uRowStride: Int, uPixelStride: Int, uLimit: Int,
        vBuf: ByteBuffer, vRowStride: Int, vPixelStride: Int, vLimit: Int
    ): Boolean
}
