package com.mma.motionamp

import com.mma.motionamp.ai.BioRoiDetector
import com.mma.motionamp.ai.VibrationDiagnosticsEngine
import com.mma.motionamp.domain.model.AnalysisPresetMode
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.HarmonicPeak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDiagnosticsAndBioRoiTest {

    private fun fakeFft(
        domHz: Float,
        snrDb: Float = 18f,
        fps: Float = 240f,
        harmonics: List<HarmonicPeak> = listOf(HarmonicPeak(domHz, 0f, 1.0f))
    ) = FftResult(
        frequenciesHz = floatArrayOf(0f, domHz, fps * 0.5f),
        magnitudesNormalized = floatArrayOf(0.01f, 1.0f, 0.02f),
        magnitudesDb = floatArrayOf(-40f, 0f, -34f),
        dominantFrequencyHz = domHz,
        dominantMagnitudeDb = 0f,
        snrDb = snrDb,
        harmonics = harmonics,
        sampleRateFps = fps,
        analyzedFrames = 240,
        frequencyResolutionHz = 0.5f
    )

    @Test
    fun `bio pulse and breathing ROI placement target forehead and chest cleanly`() {
        val pulseRoi = BioRoiDetector.computeNormalizedBioRoi(
            faceLeft = 400f,
            faceTop = 200f,
            faceRight = 800f,
            faceBottom = 600f,
            eyeYAvg = 360f,
            imgWidth = 1280f,
            imgHeight = 1000f,
            mode = AnalysisPresetMode.BIO_PULSE
        )
        assertTrue(pulseRoi.normTop >= 0.2f && pulseRoi.normBottom < 0.36f)
        assertTrue(pulseRoi.normLeft > 400f / 1280f && pulseRoi.normRight < 800f / 1280f)

        val breathRoi = BioRoiDetector.computeNormalizedBioRoi(
            faceLeft = 400f,
            faceTop = 200f,
            faceRight = 800f,
            faceBottom = 600f,
            eyeYAvg = 360f,
            imgWidth = 1280f,
            imgHeight = 1000f,
            mode = AnalysisPresetMode.BIO_BREATHING
        )
        assertTrue("Breathing chest ROI should sit below face bottom", breathRoi.normTop > 0.60f)
        assertTrue(breathRoi.normBottom <= 1.0f)

        // Small distant face should clamp cleanly without IllegalArgumentException
        val tinyPulseRoi = BioRoiDetector.computeNormalizedBioRoi(
            faceLeft = 100f,
            faceTop = 100f,
            faceRight = 130f,
            faceBottom = 130f,
            eyeYAvg = null,
            imgWidth = 1280f,
            imgHeight = 1000f,
            mode = AnalysisPresetMode.BIO_PULSE
        )
        assertTrue(tinyPulseRoi.normBottom > tinyPulseRoi.normTop)
    }

    @Test
    fun `flicker detector flags 100hz and 60hz lighting and recommends clean mechanical peak`() {
        val fft100 = fakeFft(
            domHz = 100.2f,
            fps = 240f,
            harmonics = listOf(
                HarmonicPeak(100.2f, 0f, 1.0f),
                HarmonicPeak(34.5f, -6f, 0.5f)
            )
        )
        val diag = VibrationDiagnosticsEngine.diagnoseDeterministic(
            fft = fft100,
            params = EvmParams(),
            analysisMode = AnalysisPresetMode.MECHANICAL,
            heatmap = null
        )
        assertEquals(100f, diag.flickerSuspectedHz ?: 0f, 0.5f)
        assertNotNull(diag.suggestedCleanBandHz)
        assertTrue(diag.suggestedCleanBandHz!!.first < 34.5f && diag.suggestedCleanBandHz!!.second > 34.5f)

        // Aliased 100 Hz flicker at 30 fps shows up at 10.0 Hz
        val fftAliased = fakeFft(domHz = 10.0f, fps = 30f)
        val diagAliased = VibrationDiagnosticsEngine.diagnoseDeterministic(
            fft = fftAliased,
            params = EvmParams(),
            analysisMode = AnalysisPresetMode.MECHANICAL,
            heatmap = null
        )
        assertNotNull(diagAliased.flickerSuspectedHz)
    }

    @Test
    fun `diagnostics detect bio bpm, breathing rate, and 1x-2x harmonic pairs`() {
        val pulseInsight = VibrationDiagnosticsEngine.diagnoseDeterministic(
            fft = fakeFft(domHz = 1.20f, fps = 30f),
            params = EvmParams(),
            analysisMode = AnalysisPresetMode.BIO_PULSE,
            heatmap = null
        )
        assertEquals("72 BPM", pulseInsight.bioMetricReadout)
        assertNull(pulseInsight.flickerSuspectedHz)

        val breathInsight = VibrationDiagnosticsEngine.diagnoseDeterministic(
            fft = fakeFft(domHz = 0.25f, fps = 30f),
            params = EvmParams(),
            analysisMode = AnalysisPresetMode.BIO_BREATHING,
            heatmap = null
        )
        assertEquals("15 /min", breathInsight.bioMetricReadout)

        val harmonicInsight = VibrationDiagnosticsEngine.diagnoseDeterministic(
            fft = fakeFft(
                domHz = 28.0f,
                snrDb = 19f,
                harmonics = listOf(
                    HarmonicPeak(28.0f, 0f, 1.0f),
                    HarmonicPeak(56.1f, -5f, 0.56f)
                )
            ),
            params = EvmParams(),
            analysisMode = AnalysisPresetMode.MECHANICAL,
            heatmap = null
        )
        assertTrue(harmonicInsight.headline.contains("Harmonic"))
    }
}
