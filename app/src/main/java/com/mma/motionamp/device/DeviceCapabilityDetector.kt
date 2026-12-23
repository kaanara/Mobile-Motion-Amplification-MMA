package com.mma.motionamp.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.domain.model.DeviceCapabilityProfile

object DeviceCapabilityDetector {

    fun detect(
        context: Context,
        displayMaxRefreshHz: Float,
        vulkanGpuName: String,
        lenses: List<DeviceCameraLens>
    ): DeviceCapabilityProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalRamGb = if (memInfo.totalMem > 0L) {
            memInfo.totalMem / (1024f * 1024f * 1024f)
        } else {
            4.0f
        }
        val isLowRam = am?.isLowRamDevice ?: false

        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val deviceLabel = when {
            model.isBlank() && manufacturer.isBlank() -> "Android Device"
            model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isBlank() -> model
            else -> "${manufacturer.replaceFirstChar { it.uppercaseChar() }} $model"
        }

        val socName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
                ?: Build.HARDWARE.orEmpty().ifBlank { "Mobile SoC" }
        } else {
            Build.HARDWARE.orEmpty().ifBlank { "Mobile SoC" }
        }

        return DeviceCapabilityProfile.classify(
            deviceLabel = deviceLabel,
            socName = socName,
            androidApiLevel = Build.VERSION.SDK_INT,
            totalRamGb = totalRamGb,
            isLowRamDevice = isLowRam,
            displayMaxRefreshHz = displayMaxRefreshHz.coerceAtLeast(60f),
            vulkanGpuName = vulkanGpuName.trim(),
            lenses = lenses
        )
    }
}
