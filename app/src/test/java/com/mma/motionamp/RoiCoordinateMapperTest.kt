package com.mma.motionamp

import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.HarmonicPeak
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.processing.MediaCodecEvmPipeline
import com.mma.motionamp.processing.RoiSignalExtractor
import com.mma.motionamp.processing.YuvFrameConverter
import com.mma.motionamp.ui.analyze.computeFittedViewportSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class RoiCoordinateMapperTest {

    @Test
    fun `native roi crop enforces 32px alignment across 720p, 1080p, and 4k inputs`() {
        val roi = RoiSelection(
            mode = RoiMode.BOX,
            normLeft = 0.213f,
            normTop = 0.317f,
            normRight = 0.489f,
            normBottom = 0.611f,
            isStylusInput = true
        )

        listOf(1280 to 720, 1920 to 1080, 3840 to 2160).forEach { (w, h) ->
            val dims = MediaCodecEvmPipeline.resolveTargetDimensions(
                uprightWidth = w,
                uprightHeight = h,
                mode = ProcessingResolutionMode.ROI_NATIVE_CROP,
                roi = roi
            )
            assertTrue(dims.enableCrop)
            assertEquals(0, dims.outWidth % 32)
            assertEquals(0, dims.outHeight % 32)
            assertEquals(0, dims.cropRect.left % 2)
            assertEquals(0, dims.cropRect.top % 2)
            assertTrue(dims.cropRect.right <= w)
            assertTrue(dims.cropRect.bottom <= h)
            assertTrue(dims.outWidth >= 128 && dims.outHeight >= 128)
        }
    }

    @Test
    fun `uprightToCoded accurately maps all four sensor orientations`() {
        val codedW = 1920
        val codedH = 1080

        assertEquals(100 to 200, RoiSignalExtractor.uprightToCoded(100, 200, codedW, codedH, 0))
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(1079, 0, codedW, codedH, 90))
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(1919, 1079, codedW, codedH, 180))
        assertEquals(0 to 0, RoiSignalExtractor.uprightToCoded(0, 1919, codedW, codedH, 270))
    }

    @Test
    fun `fft result formats device-agnostic CSV and harmonic passbands`() {
        val fft = FftResult(
            frequenciesHz = floatArrayOf(0f, 30f, 60f, 90f, 120f),
            magnitudesNormalized = floatArrayOf(0.01f, 0.2f, 1.0f, 0.1f, 0.02f),
            magnitudesDb = floatArrayOf(-40f, -14f, 0f, -20f, -34f),
            dominantFrequencyHz = 60.0f,
            dominantMagnitudeDb = 0.0f,
            snrDb = 24.5f,
            harmonics = listOf(HarmonicPeak(60f, 0f, 1f), HarmonicPeak(30f, -14f, 0.2f)),
            sampleRateFps = 240f,
            analyzedFrames = 960,
            frequencyResolutionHz = 0.25f
        )

        val (low, high) = fft.suggestedBand()
        assertTrue(low < 60f && high > 60f && high <= 119.5f)

        val (hLow, hHigh) = fft.suggestedBandAround(30f)
        assertTrue(hLow < 30f && hHigh > 30f)

        val csv = fft.toCsvString("Pixel 9 Pro")
        assertTrue(csv.contains("Pixel 9 Pro"))
        assertFalse(csv.contains("S25"))
        assertTrue(csv.contains("frequency_hz,normalized_magnitude,magnitude_db"))
        assertTrue(csv.contains("60.0000,1.000000,0.000"))
    }

    @Test
    fun `fitted viewport shows full frame without clipping across portrait, square, and landscape videos`() {
        val cases = listOf(
            // maxW, maxH, vidW, vidH
            listOf(360f, 420f, 1080, 1920),   // 9:16 portrait in compact container
            listOf(360f, 580f, 1080, 2340),   // tall phone portrait in expanded container
            listOf(360f, 420f, 1080, 1080),   // square 1:1
            listOf(360f, 420f, 1920, 1080),   // 16:9 landscape
            listOf(800f, 420f, 3840, 2160)    // 4K landscape on tablet width
        )
        cases.forEach { entry ->
            val maxW = entry[0] as Float
            val maxH = entry[1] as Float
            val vidW = entry[2] as Int
            val vidH = entry[3] as Int

            val (w, h) = computeFittedViewportSize(maxW, maxH, vidW, vidH)
            assertTrue("Fitted width $w exceeded $maxW", w <= maxW + 1e-3f)
            assertTrue("Fitted height $h exceeded $maxH", h <= maxH + 1e-3f)
            val expectedAspect = vidW.toFloat() / vidH.toFloat()
            assertEquals("Aspect mismatch for ${vidW}x${vidH}", expectedAspect, w / h, 1e-3f)
        }
    }

    @Test
    fun `yuv raw nv12 buffer roundtrips accurately to packed i420 and back`() {
        val w = 16
        val h = 12
        val stride = 24
        val sliceH = 16
        val nv12Cap = stride * sliceH + stride * (sliceH / 2)
        val rawNv12 = ByteBuffer.allocate(nv12Cap)

        for (r in 0 until h) {
            for (c in 0 until w) {
                rawNv12.put(r * stride + c, ((r * 13 + c * 7) and 0xFF).toByte())
            }
        }
        val uvBase = stride * sliceH
        for (r in 0 until h / 2) {
            for (c in 0 until w / 2) {
                val uVal = (40 + r * 9 + c * 5) and 0xFF
                val vVal = (180 + r * 3 - c * 4) and 0xFF
                rawNv12.put(uvBase + r * stride + c * 2, uVal.toByte())
                rawNv12.put(uvBase + r * stride + c * 2 + 1, vVal.toByte())
            }
        }

        val i420 = ByteBuffer.allocate(YuvFrameConverter.i420ByteSize(w, h))
        YuvFrameConverter.rawYuvBufferToPackedI420(
            srcBuffer = rawNv12,
            width = w,
            height = h,
            stride = stride,
            sliceHeight = sliceH,
            colorFormat = 21, // COLOR_FormatYUV420SemiPlanar
            dstI420 = i420
        )

        val encBuf = ByteBuffer.allocate(nv12Cap)
        YuvFrameConverter.packedI420ToEncoderBuffer(
            srcI420 = i420,
            width = w,
            height = h,
            stride = stride,
            sliceHeight = sliceH,
            colorFormat = 21,
            dstBuffer = encBuf
        )

        for (r in 0 until h) {
            for (c in 0 until w) {
                val idx = r * stride + c
                assertEquals(rawNv12.get(idx), encBuf.get(idx))
            }
        }
        for (r in 0 until h / 2) {
            for (c in 0 until w) {
                val idx = uvBase + r * stride + c
                assertEquals(rawNv12.get(idx), encBuf.get(idx))
            }
        }
    }
}
