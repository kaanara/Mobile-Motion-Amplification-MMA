package com.mma.motionamp

import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.nativebridge.NativeEvmBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class ButterworthFilterMathTest {

    @Test
    fun `nyquist clamping caps highHz strictly below half detected frame rate across 30 to 240 fps`() {
        val raw = EvmParams(lowHz = 45f, highHz = 110f, alpha = 150f, pyramidLevels = 9)

        val clamped30 = raw.clampedToVideoFps(30f) // Nyquist = 15 Hz => cap 14.5 Hz
        assertTrue(clamped30.highHz <= 14.5f)
        assertTrue(clamped30.lowHz < clamped30.highHz)
        assertEquals(100f, clamped30.alpha, 1e-4f)
        assertEquals(5, clamped30.pyramidLevels)

        val clamped60 = raw.clampedToVideoFps(60f) // Nyquist = 30 Hz => cap 29.5 Hz
        assertTrue(clamped60.highHz <= 29.5f)
        assertTrue(clamped60.lowHz < clamped60.highHz)

        val clamped120 = raw.clampedToVideoFps(120f) // Nyquist = 60 Hz => cap 59.5 Hz
        assertTrue(clamped120.highHz <= 59.5f)
        assertTrue(clamped120.lowHz < clamped120.highHz)

        val clamped240 = raw.clampedToVideoFps(240f) // Nyquist = 120 Hz => 110 Hz preserved
        assertEquals(45f, clamped240.lowHz, 1e-4f)
        assertEquals(110f, clamped240.highHz, 1e-4f)
    }

    @Test
    fun `df2t steady-state initialization produces zero startup transient on static pixel`() {
        val c = NativeEvmBridge.designButterworth2ndOrder(
            lowHz = 20f,
            highHz = 50f,
            sampleRateFps = 240f
        )
        val constantPixel = 0.73f
        var s1 = -c.b0 * constantPixel
        var s2 = -c.b0 * constantPixel

        for (frame in 0 until 240) {
            val y = c.b0 * constantPixel + s1
            s1 = s2 - c.a1 * y
            s2 = (-c.b0 * constantPixel) - c.a2 * y
            assertEquals("Expected zero transient at frame $frame", 0.0f, y, 1e-6f)
        }
    }

    @Test
    fun `butterworth 2nd-order bandpass has unity center gain and -3dB cutoffs`() {
        val fs = 240f
        val fLow = 20f
        val fHigh = 45f
        val c = NativeEvmBridge.designButterworth2ndOrder(fLow, fHigh, fs)

        assertTrue(abs(c.a2) < 1.0f)
        assertTrue(1.0f + c.a1 + c.a2 > 0.0f)
        assertTrue(1.0f - c.a1 + c.a2 > 0.0f)

        val fCenter = sqrt(fLow * fHigh)
        val gainCenter = measureSteadyStateSineGain(c, fCenter, fs)
        val gainLow = measureSteadyStateSineGain(c, fLow, fs)
        val gainHigh = measureSteadyStateSineGain(c, fHigh, fs)
        val gainOutBand = measureSteadyStateSineGain(c, 3f, fs)

        assertEquals(1.0f, gainCenter, 0.03f)
        assertEquals(1.0f / sqrt(2.0f), gainLow, 0.03f)
        assertEquals(1.0f / sqrt(2.0f), gainHigh, 0.03f)
        assertTrue("Expected strong out-of-band attenuation, got $gainOutBand", gainOutBand < 0.12f)
    }

    @Test
    fun `denoise strength progressively damps level 0 and 1 shot noise gains`() {
        val off = NativeEvmBridge.computeLevelAlphas(1920, 1080, 4, 60f, denoiseStrength = 0)
        val balanced = NativeEvmBridge.computeLevelAlphas(1920, 1080, 4, 60f, denoiseStrength = 1)
        val strong = NativeEvmBridge.computeLevelAlphas(1920, 1080, 4, 60f, denoiseStrength = 2)

        assertTrue(off[0] > balanced[0])
        assertEquals(0.0f, strong[0], 1e-6f)
        assertTrue(strong[1] <= 60f * 0.60f + 1e-4f)
        assertTrue(balanced[1] <= 60f * 0.85f + 1e-4f)
    }

    @Test
    fun `temporal coring silences sub-threshold shot noise while soft-saturating real motion`() {
        val tau = NativeEvmBridge.computeCoringThresholdY(level = 0, denoiseStrength = 2)
        assertTrue(tau > 0f)

        // Sub-threshold noise below 0.35 * tau must output exact 0
        val noiseOut = NativeEvmBridge.applyTemporalCoringAndSoftClip(
            y = 0.25f * tau,
            gain = 80f,
            tau = tau,
            maxDelta = 0.45f
        )
        assertEquals(0.0f, noiseOut, 1e-6f)

        // Real motion well above tau passes cleanly and saturates below maxDelta
        val motionOut = NativeEvmBridge.applyTemporalCoringAndSoftClip(
            y = 4.0f * tau,
            gain = 80f,
            tau = tau,
            maxDelta = 0.45f
        )
        assertTrue(motionOut > 0.20f && motionOut <= 0.45f)

        // Odd symmetry & exact clamping for large positive/negative motion
        val negOut = NativeEvmBridge.applyTemporalCoringAndSoftClip(
            y = -4.0f * tau,
            gain = 80f,
            tau = tau,
            maxDelta = 0.45f
        )
        assertEquals(-motionOut, negOut, 1e-6f)
        val satOut = NativeEvmBridge.applyTemporalCoringAndSoftClip(
            y = 1.0f,
            gain = 200f,
            tau = tau,
            maxDelta = 0.45f
        )
        assertEquals(0.45f, satOut, 1e-6f)
    }

    private fun measureSteadyStateSineGain(
        c: NativeEvmBridge.BiquadCoefficientsKt,
        freqHz: Float,
        fs: Float
    ): Float {
        var s1 = 0f
        var s2 = 0f
        var peakSteady = 0f
        val totalSamples = 1200
        for (n in 0 until totalSamples) {
            val x = sin(2.0 * PI * freqHz * n / fs).toFloat()
            val y = c.b0 * x + s1
            s1 = s2 - c.a1 * y
            s2 = (-c.b0 * x) - c.a2 * y
            if (n > 600) {
                peakSteady = maxOf(peakSteady, abs(y))
            }
        }
        return peakSteady
    }
}
