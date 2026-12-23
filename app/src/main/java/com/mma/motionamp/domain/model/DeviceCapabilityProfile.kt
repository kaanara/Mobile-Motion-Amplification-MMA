package com.mma.motionamp.domain.model

import kotlin.math.roundToInt

enum class SuitabilityTier(val label: String, val summary: String) {
    OPTIMAL(
        label = "Optimal",
        summary = "Full flagship experience: high-speed capture (≥120 fps), hardware Vulkan GPU compute, and ample RAM."
    ),
    COMPATIBLE(
        label = "Compatible",
        summary = "Great for vibration analysis using available camera presets and GPU or multithreaded CPU acceleration."
    ),
    LIMITED(
        label = "Limited",
        summary = "Suitable for low-frequency motion and Gallery imports; shorter clips and 720p mode are recommended."
    )
}

data class DeviceCapabilityProfile(
    val deviceLabel: String,
    val socName: String,
    val androidApiLevel: Int,
    val totalRamGb: Float,
    val isLowRamDevice: Boolean,
    val displayMaxRefreshHz: Float,
    val vulkanGpuName: String,
    val hasVulkanCompute: Boolean,
    val rearLensCount: Int,
    val maxCaptureFps: Int,
    val maxNyquistHz: Int,
    val recommendedResolutionMode: ProcessingResolutionMode,
    val recommendedPyramidLevels: Int,
    val tier: SuitabilityTier,
    val advisories: List<String>
) {
    val shortHardwareSummary: String
        get() {
            val engine = if (hasVulkanCompute && vulkanGpuName.isNotBlank()) {
                vulkanGpuName
            } else {
                "CPU Engine"
            }
            val fpsPart = if (rearLensCount > 0 && maxCaptureFps > 0) {
                "Max ${maxCaptureFps}fps"
            } else {
                "Import Only"
            }
            return "$engine • $fpsPart"
        }

    companion object {
        fun classify(
            deviceLabel: String,
            socName: String,
            androidApiLevel: Int,
            totalRamGb: Float,
            isLowRamDevice: Boolean,
            displayMaxRefreshHz: Float,
            vulkanGpuName: String,
            lenses: List<DeviceCameraLens>
        ): DeviceCapabilityProfile {
            val hasVulkan = vulkanGpuName.isNotBlank()
            val maxFps = lenses.flatMap { it.supportedPresets }.maxOfOrNull { it.targetFps } ?: 0
            val maxNyquist = maxFps / 2

            val recRes = if (isLowRamDevice || totalRamGb < 6.0f) {
                ProcessingResolutionMode.FAST_720P
            } else {
                ProcessingResolutionMode.BALANCED_1080P
            }
            val recLevels = if (isLowRamDevice || totalRamGb < 4.0f) 3 else 4

            val tier = when {
                maxFps >= 120 && totalRamGb >= 6.0f && hasVulkan && !isLowRamDevice -> SuitabilityTier.OPTIMAL
                !isLowRamDevice && totalRamGb >= 4.0f && (maxFps >= 60 || hasVulkan) -> SuitabilityTier.COMPATIBLE
                else -> SuitabilityTier.LIMITED
            }

            val advisories = buildList {
                if (lenses.isEmpty()) {
                    add("No usable rear camera detected. You can still import high-speed videos from Gallery for analysis and magnification.")
                } else if (maxFps in 1..59) {
                    add("Camera captures up to ${maxFps} fps (Nyquist ≤ ${maxNyquist} Hz), best for low-frequency structural or sway motions.")
                } else if (maxFps in 60..119) {
                    add("Camera captures up to ${maxFps} fps (Nyquist ≤ ${maxNyquist} Hz). For 30–120 Hz machinery, import a 120/240 fps clip.")
                }

                if (!hasVulkan) {
                    add("Hardware Vulkan compute unavailable; using multithreaded OpenCV C++20 CPU engine.")
                }

                if (isLowRamDevice || totalRamGb < 4.0f) {
                    add("Low memory (${"%.1f".format(totalRamGb)} GB RAM): defaulted to 720p and 3 pyramid levels for stability.")
                } else if (totalRamGb < 6.0f) {
                    add("${"%.1f".format(totalRamGb)} GB RAM detected: defaulted to 720p mode for faster turnaround and lower memory pressure.")
                }

                if (displayMaxRefreshHz < 90f) {
                    add("Display refresh is ${displayMaxRefreshHz.roundToInt()} Hz; use 0.25× / 1/8× slow-motion controls to inspect fast oscillations.")
                }
            }

            return DeviceCapabilityProfile(
                deviceLabel = deviceLabel,
                socName = socName,
                androidApiLevel = androidApiLevel,
                totalRamGb = totalRamGb,
                isLowRamDevice = isLowRamDevice,
                displayMaxRefreshHz = displayMaxRefreshHz,
                vulkanGpuName = vulkanGpuName,
                hasVulkanCompute = hasVulkan,
                rearLensCount = lenses.size,
                maxCaptureFps = maxFps,
                maxNyquistHz = maxNyquist,
                recommendedResolutionMode = recRes,
                recommendedPyramidLevels = recLevels,
                tier = tier,
                advisories = advisories
            )
        }
    }
}
