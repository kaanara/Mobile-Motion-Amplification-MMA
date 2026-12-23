package com.mma.motionamp.nativebridge

import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.HarmonicPeak
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.tan

/**
 * Type-safe Kotlin bridge to `libmma_evm.so` (OpenCV 4.10 NDK + portable Vulkan 1.0+ Compute).
 */
object NativeEvmBridge {

    init {
        runCatching {
            System.loadLibrary("mma_evm")
        }
    }

    data class BiquadCoefficientsKt(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float
    )

    /**
     * Exact Kotlin mirror of `mma::IirBandpassFilter::designButterworth2ndOrder` for UI frequency
     * response visualization and deterministic JVM unit testing.
     */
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

    fun probeVulkanGpuName(): String {
        return runCatching { nativeProbeVulkanGpuName() }.getOrDefault("")
    }

    fun analyzeFft(
        flatCellTimeSeries: FloatArray,
        numFrames: Int,
        numCells: Int,
        sampleRateFps: Float
    ): FftResult? {
        val packed = nativeAnalyzeEnsembleFft(flatCellTimeSeries, numFrames, numCells, sampleRateFps)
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
        sampleRateFps: Float
    ): FloatArray
}
