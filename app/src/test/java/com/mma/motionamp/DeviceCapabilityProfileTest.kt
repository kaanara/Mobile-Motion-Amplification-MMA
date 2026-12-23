package com.mma.motionamp

import com.mma.motionamp.domain.model.CapturePreset
import com.mma.motionamp.domain.model.CaptureSessionStrategy
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.domain.model.DeviceCapabilityProfile
import com.mma.motionamp.domain.model.LensCategory
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.SuitabilityTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCapabilityProfileTest {

    private fun fakeLensWithFps(fps: Int): DeviceCameraLens {
        val preset = CapturePreset(
            id = "p_$fps",
            label = "1080p @ $fps fps",
            shortLabel = "1080p • ${fps}fps",
            description = "",
            width = 1920,
            height = 1080,
            targetFps = fps,
            strategy = CaptureSessionStrategy.REGULAR_STANDARD,
            previewFpsMin = minOf(30, fps),
            previewFpsMax = fps,
            recordFpsMin = fps,
            recordFpsMax = fps
        )
        return DeviceCameraLens(
            lensKey = "0",
            category = LensCategory.WIDE_MAIN,
            shortLabel = "1x",
            title = "1x Main",
            sensorSpecBadge = "50 MP • 24mm f/1.8",
            openCameraId = "0",
            physicalCameraId = null,
            useZoomRatioFallback = false,
            zoomRatio = 1.0f,
            minZoomRatio = 1.0f,
            maxZoomRatio = 1.0f,
            focalLengthMm = 6.3f,
            equivalent35mm = 24f,
            sensorMegapixels = 50f,
            apertureFNumber = 1.8f,
            sensorOrientation = 90,
            activeArrayWidth = 4000,
            activeArrayHeight = 3000,
            supportsAeLock = true,
            supportsAwbLock = true,
            supportsManualFocus = true,
            minimumFocusDistanceDiopters = 10f,
            hasOis = true,
            supportsDisableOis = true,
            hasEis = true,
            supportsDisableEis = true,
            supportedPresets = listOf(preset),
            defaultPreset = preset
        )
    }

    @Test
    fun `flagship device classifies as OPTIMAL with 1080p and 4 pyramid levels`() {
        val profile = DeviceCapabilityProfile.classify(
            deviceLabel = "Samsung SM-S938B",
            socName = "Snapdragon 8 Elite",
            androidApiLevel = 35,
            totalRamGb = 12f,
            isLowRamDevice = false,
            displayMaxRefreshHz = 120f,
            vulkanGpuName = "Adreno (TM) 830",
            lenses = listOf(fakeLensWithFps(240))
        )

        assertEquals(SuitabilityTier.OPTIMAL, profile.tier)
        assertEquals(ProcessingResolutionMode.BALANCED_1080P, profile.recommendedResolutionMode)
        assertEquals(4, profile.recommendedPyramidLevels)
        assertTrue(profile.hasVulkanCompute)
        assertEquals(120, profile.maxNyquistHz)
    }

    @Test
    fun `midrange 60fps phone without Vulkan classifies as COMPATIBLE with CPU fallback`() {
        val profile = DeviceCapabilityProfile.classify(
            deviceLabel = "Generic Phone",
            socName = "Dimensity 7050",
            androidApiLevel = 34,
            totalRamGb = 6f,
            isLowRamDevice = false,
            displayMaxRefreshHz = 90f,
            vulkanGpuName = "",
            lenses = listOf(fakeLensWithFps(60))
        )

        assertEquals(SuitabilityTier.COMPATIBLE, profile.tier)
        assertFalse(profile.hasVulkanCompute)
        assertEquals(ProcessingResolutionMode.BALANCED_1080P, profile.recommendedResolutionMode)
        assertTrue(profile.advisories.any { it.contains("CPU") })
    }

    @Test
    fun `budget 5gb phone defaults to 720p to reduce memory pressure`() {
        val profile = DeviceCapabilityProfile.classify(
            deviceLabel = "Budget Android",
            socName = "Snapdragon 4 Gen 2",
            androidApiLevel = 33,
            totalRamGb = 4.5f,
            isLowRamDevice = false,
            displayMaxRefreshHz = 60f,
            vulkanGpuName = "Adreno (TM) 613",
            lenses = listOf(fakeLensWithFps(60))
        )

        assertEquals(SuitabilityTier.COMPATIBLE, profile.tier)
        assertEquals(ProcessingResolutionMode.FAST_720P, profile.recommendedResolutionMode)
        assertEquals(4, profile.recommendedPyramidLevels)
        assertTrue(profile.advisories.any { it.contains("720p") })
    }

    @Test
    fun `low ram 30fps device classifies as LIMITED with 720p and 3 pyramid levels`() {
        val profile = DeviceCapabilityProfile.classify(
            deviceLabel = "Android Go",
            socName = "Unisoc",
            androidApiLevel = 31,
            totalRamGb = 3f,
            isLowRamDevice = true,
            displayMaxRefreshHz = 60f,
            vulkanGpuName = "",
            lenses = listOf(fakeLensWithFps(30))
        )

        assertEquals(SuitabilityTier.LIMITED, profile.tier)
        assertEquals(ProcessingResolutionMode.FAST_720P, profile.recommendedResolutionMode)
        assertEquals(3, profile.recommendedPyramidLevels)
    }

    @Test
    fun `camera-less device is handled safely as LIMITED with Gallery guidance`() {
        val profile = DeviceCapabilityProfile.classify(
            deviceLabel = "Tablet NoCam",
            socName = "x86_64",
            androidApiLevel = 35,
            totalRamGb = 8f,
            isLowRamDevice = false,
            displayMaxRefreshHz = 60f,
            vulkanGpuName = "",
            lenses = emptyList()
        )

        assertEquals(SuitabilityTier.LIMITED, profile.tier)
        assertEquals(0, profile.rearLensCount)
        assertTrue(profile.advisories.any { it.contains("Gallery") })
    }
}
