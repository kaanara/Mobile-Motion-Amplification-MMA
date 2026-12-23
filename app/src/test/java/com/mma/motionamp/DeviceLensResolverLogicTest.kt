package com.mma.motionamp

import com.mma.motionamp.camera.DeviceLensResolver
import com.mma.motionamp.camera.RawSensorInfo
import com.mma.motionamp.domain.model.CaptureSessionStrategy
import com.mma.motionamp.domain.model.LensCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLensResolverLogicTest {

    private fun sensor(
        openId: String,
        physId: String? = null,
        standalone: Boolean = true,
        logical: Boolean = false,
        focalMm: Float = 6.0f,
        sensorWidthMm: Float = 9.0f, // 6*(36/9) = 24mm equiv
        mp: Float = 50f,
        aperture: Float = 1.8f,
        minZoom: Float = 1.0f,
        maxZoom: Float = 1.0f,
        hs: Map<Pair<Int, Int>, List<Pair<Int, Int>>> = emptyMap(),
        vendor4k120: Boolean = false,
        recSizes: Set<Pair<Int, Int>> = setOf(1920 to 1080, 1280 to 720),
        maxFps: Map<Pair<Int, Int>, Int> = mapOf((1920 to 1080) to 30, (1280 to 720) to 30),
        aeRanges: List<Pair<Int, Int>> = listOf(15 to 30, 30 to 30)
    ) = RawSensorInfo(
        openCameraId = openId,
        physicalCameraId = physId,
        isStandalone = standalone,
        isLogicalMultiCamera = logical,
        focalLengthMm = focalMm,
        sensorWidthMm = sensorWidthMm,
        megapixels = mp,
        apertureFNumber = aperture,
        sensorOrientation = 90,
        activeArrayWidth = 4000,
        activeArrayHeight = 3000,
        minZoomRatio = minZoom,
        maxZoomRatio = maxZoom,
        highSpeedFpsBySize = hs,
        samsungVendor4k120 = vendor4k120,
        recorderSizes = recSizes,
        maxStreamFpsBySize = maxFps,
        aeFpsRanges = aeRanges,
        supportsAeLock = true,
        supportsAwbLock = true,
        supportsManualFocus = true,
        minimumFocusDistanceDiopters = 10f,
        hasOis = true,
        supportsDisableOis = true,
        hasEis = true,
        supportsDisableEis = true
    )

    @Test
    fun `30fps-only sensor never fabricates 60fps or high-speed presets`() {
        val raw = sensor(
            openId = "0",
            recSizes = setOf(1920 to 1080, 1280 to 720),
            maxFps = mapOf((1920 to 1080) to 30, (1280 to 720) to 30),
            aeRanges = listOf(15 to 30, 30 to 30)
        )

        val lenses = DeviceLensResolver.resolveLensesFromMetadata(listOf(raw))
        assertEquals(1, lenses.size)
        val presets = lenses.first().supportedPresets
        assertTrue(presets.isNotEmpty())
        assertTrue("Expected no preset > 30fps, got $presets", presets.all { it.targetFps <= 30 })
        assertEquals(30, lenses.first().defaultPreset.targetFps)
        assertEquals("50 MP • 24mm f/1.8", lenses.first().sensorSpecBadge)
    }

    @Test
    fun `high-speed preset prefers 30-to-fps preview range when exposed by OEM HAL`() {
        val raw = sensor(
            openId = "0",
            hs = mapOf(
                (1920 to 1080) to listOf(30 to 240, 240 to 240),
                (3840 to 2160) to listOf(30 to 120, 120 to 120)
            ),
            recSizes = setOf(3840 to 2160, 1920 to 1080, 1280 to 720),
            maxFps = mapOf((3840 to 2160) to 60, (1920 to 1080) to 60, (1280 to 720) to 60),
            aeRanges = listOf(30 to 30, 60 to 60)
        )

        val lens = DeviceLensResolver.resolveLensesFromMetadata(listOf(raw)).first()
        val fhd240 = lens.supportedPresets.first { it.height == 1080 && it.targetFps == 240 }
        assertEquals(CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED, fhd240.strategy)
        assertEquals(30, fhd240.previewFpsMin)
        assertEquals(240, fhd240.previewFpsMax)
        assertEquals(240, fhd240.recordFpsMin)
        assertEquals(240, fhd240.recordFpsMax)
        assertEquals(fhd240.id, lens.defaultPreset.id)
    }

    @Test
    fun `discovers and deduplicates ultrawide, wide, telephoto, and periscope lenses dynamically`() {
        val uw = sensor(openId = "2", focalMm = 2.2f, sensorWidthMm = 6.1f, mp = 12f, aperture = 2.2f) // ~13mm => 0.5x
        val main = sensor(openId = "0", logical = true, focalMm = 6.3f, sensorWidthMm = 9.45f, mp = 200f, aperture = 1.7f) // 24mm => 1x
        val mainDup = sensor(openId = "0", physId = "5", standalone = false, focalMm = 6.4f, sensorWidthMm = 9.45f, mp = 12f) // dup ~24.4mm
        val tele = sensor(openId = "0", physId = "6", standalone = false, focalMm = 9.0f, sensorWidthMm = 4.6f, mp = 10f, aperture = 2.4f) // ~70mm => 2.9x
        val peri = sensor(openId = "0", physId = "7", standalone = false, focalMm = 18.0f, sensorWidthMm = 5.8f, mp = 50f, aperture = 3.4f) // ~112mm => 4.7x

        val lenses = DeviceLensResolver.resolveLensesFromMetadata(listOf(uw, main, mainDup, tele, peri))
        assertEquals(4, lenses.size)
        assertEquals(LensCategory.ULTRAWIDE, lenses[0].category)
        assertEquals(LensCategory.WIDE_MAIN, lenses[1].category)
        assertEquals("0", lenses[1].openCameraId)
        assertEquals(null, lenses[1].physicalCameraId) // standalone preferred over dup physical
        assertEquals(LensCategory.TELEPHOTO, lenses[2].category)
        assertEquals(LensCategory.PERISCOPE, lenses[3].category)
    }

    @Test
    fun `single logical camera exposes zoom fallback strictly within min and max zoom bounds`() {
        val logicalOnly = sensor(
            openId = "0",
            logical = true,
            minZoom = 0.6f,
            maxZoom = 8.0f,
            recSizes = setOf(1920 to 1080),
            maxFps = mapOf((1920 to 1080) to 60),
            aeRanges = listOf(30 to 30, 60 to 60)
        )

        val lenses = DeviceLensResolver.resolveLensesFromMetadata(listOf(logicalOnly))
        assertEquals(3, lenses.size)
        assertEquals("0.6x", lenses[0].shortLabel)
        assertTrue(lenses[0].useZoomRatioFallback)
        assertEquals("1x", lenses[1].shortLabel)
        assertFalse(lenses[1].useZoomRatioFallback)
        assertEquals("3x", lenses[2].shortLabel)
        assertTrue(lenses[2].useZoomRatioFallback)
    }

    @Test
    fun `empty camera list returns empty safely`() {
        assertTrue(DeviceLensResolver.resolveLensesFromMetadata(emptyList()).isEmpty())
    }
}
