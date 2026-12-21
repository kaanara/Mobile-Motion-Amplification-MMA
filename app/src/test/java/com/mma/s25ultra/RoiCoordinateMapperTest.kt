package com.mma.s25ultra

import com.mma.s25ultra.domain.model.FftResult
import com.mma.s25ultra.domain.model.HarmonicPeak
import com.mma.s25ultra.domain.model.ProcessingResolutionMode
import com.mma.s25ultra.domain.model.RoiMode
import com.mma.s25ultra.domain.model.RoiSelection
import com.mma.s25ultra.processing.MediaCodecEvmPipeline
import com.mma.s25ultra.processing.RoiSignalExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoiCoordinateMapperTest {

    @Test
    fun `4k roi crop enforces 32px pyramid and hardware codec alignment`() {
        val roi = RoiSelection(
            mode = RoiMode.BOX,
            normLeft = 0.213f,
            normTop = 0.317f,
            normRight = 0.489f,
            normBottom = 0.611f,
            isStylusInput = true
        )

        val dims = MediaCodecEvmPipeline.resolveTargetDimensions(
            uprightWidth = 3840,
            uprightHeight = 2160,
            mode = ProcessingResolutionMode.ROI_4K_CROP,
            roi = roi
        )

        assertTrue(dims.enableCrop)
        assertEquals(0, dims.outWidth % 32)
        assertEquals(0, dims.outHeight % 32)
        assertEquals(0, dims.cropRect.left % 2)
        assertEquals(0, dims.cropRect.top % 2)
        assertTrue(dims.cropRect.right <= 3840)
        assertTrue(dims.cropRect.bottom <= 2160)
        assertTrue(dims.outWidth >= 128 && dims.outHeight >= 128)
    }

    @Test
    fun `uprightToCoded accurately maps all four sensor orientations`() {
        val codedW = 1920
        val codedH = 1080

        // 0 degrees
        assertEquals(100 to 200, RoiSignalExtractor.uprightToCoded(100, 200, codedW, codedH, 0))

        // 90 degrees CW: upright size is (1080 x 1920). Raw (0, 0) -> upright (1079, 0)
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(1079, 0, codedW, codedH, 90))

        // 180 degrees: Raw (0, 0) -> upright (1919, 1079)
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(1919, 1079, codedW, codedH, 180))

        // 270 degrees CW (90 CCW): upright size is (1080 x 1920). Raw (0, 0) -> upright (0, 1919)
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(0, 1919, codedW, codedH, 270))
    }

    @Test
    fun `fft result formats valid CSV and suggested passband`() {
        val fft = FftResult(
            frequenciesHz = floatArrayOf(0f, 30f, 60f, 90f, 120f),
            magnitudesNormalized = floatArrayOf(0.01f, 0.2f, 1.0f, 0.1f, 0.02f),
            magnitudesDb = floatArrayOf(-40f, -14f, 0f, -20f, -34f),
            dominantFrequencyHz = 60.0f,
            dominantMagnitudeDb = 0.0f,
            snrDb = 24.5f,
            harmonics = listOf(HarmonicPeak(60f, 0f, 1f)),
            sampleRateFps = 240f,
            analyzedFrames = 960,
            frequencyResolutionHz = 0.25f
        )

        val (low, high) = fft.suggestedBand()
        assertTrue(low < 60f && high > 60f && high <= 119.5f)

        val csv = fft.toCsvString()
        assertTrue(csv.contains("frequency_hz,normalized_magnitude,magnitude_db"))
        assertTrue(csv.contains("60.0000,1.000000,0.000"))
    }
}
