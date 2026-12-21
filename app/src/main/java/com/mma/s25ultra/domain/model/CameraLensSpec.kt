package com.mma.s25ultra.domain.model

enum class S25LensRole(
    val shortLabel: String,
    val title: String,
    val sensorSpecBadge: String,
    val nominal35mm: Float,
    val min35mm: Float,
    val max35mm: Float,
    val nominalZoomRatio: Float
) {
    MAIN_1X(
        shortLabel = "1x",
        title = "1x Main Wide",
        sensorSpecBadge = "200 MP • 24mm f/1.7",
        nominal35mm = 24f,
        min35mm = 19f,
        max35mm = 35f,
        nominalZoomRatio = 1.0f
    ),
    TELE_3X(
        shortLabel = "3x",
        title = "3x Telephoto",
        sensorSpecBadge = "10 MP • 67mm f/2.4",
        nominal35mm = 67f,
        min35mm = 52f,
        max35mm = 88f,
        nominalZoomRatio = 3.0f
    ),
    PERISCOPE_5X(
        shortLabel = "5x",
        title = "5x Periscope",
        sensorSpecBadge = "50 MP • 111mm f/3.4",
        nominal35mm = 111f,
        min35mm = 92f,
        max35mm = 145f,
        nominalZoomRatio = 5.0f
    )
}

enum class HighSpeedPreset(
    val label: String,
    val description: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val nyquistHz: Int
) {
    FHD_240(
        label = "1080p @ 240 fps",
        description = "High-frequency vibration up to ~120 Hz",
        width = 1920,
        height = 1080,
        targetFps = 240,
        nyquistHz = 120
    ),
    UHD_120(
        label = "4K @ 120 fps",
        description = "High spatial detail up to ~60 Hz (1x & 5x)",
        width = 3840,
        height = 2160,
        targetFps = 120,
        nyquistHz = 60
    );

    fun isRecommendedForLens(role: S25LensRole): Boolean {
        return when (this) {
            FHD_240 -> true
            UHD_120 -> role == S25LensRole.MAIN_1X || role == S25LensRole.PERISCOPE_5X
        }
    }
}

enum class CaptureSessionStrategy(val badge: String) {
    CONSTRAINED_HIGH_SPEED("Camera2 High-Speed"),
    REGULAR_HIGH_RATE("Camera2 Direct High-Rate"),
    LOGICAL_ZOOM_FALLBACK("Logical Optical Zoom")
}

data class ResolvedLensCamera(
    val role: S25LensRole,
    val openCameraId: String,
    val physicalCameraId: String?,
    val useZoomRatioFallback: Boolean,
    val zoomRatio: Float,
    val focalLengthMm: Float,
    val equivalent35mm: Float,
    val sensorMegapixels: Float,
    val sensorOrientation: Int,
    val supportsConstrained240Fhd: Boolean,
    val supportsConstrained120Fhd: Boolean,
    val supportsConstrained120Uhd: Boolean,
    val supportsRegular120Uhd: Boolean,
    val supportsSamsungVendor4k120: Boolean,
    val maxRegularFpsFhd: Int,
    val maxRegularFpsUhd: Int,
    val supportsManualFocus: Boolean,
    val minimumFocusDistanceDiopters: Float,
    val supportsDisableOis: Boolean,
    val supportsDisableEis: Boolean
) {
    fun bestFpsForPreset(preset: HighSpeedPreset): Pair<Int, CaptureSessionStrategy> {
        return when (preset) {
            HighSpeedPreset.FHD_240 -> when {
                supportsConstrained240Fhd -> 240 to CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
                supportsConstrained120Fhd -> 120 to CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
                useZoomRatioFallback -> maxRegularFpsFhd.coerceAtLeast(60) to CaptureSessionStrategy.LOGICAL_ZOOM_FALLBACK
                else -> maxRegularFpsFhd.coerceAtLeast(60) to CaptureSessionStrategy.REGULAR_HIGH_RATE
            }
            HighSpeedPreset.UHD_120 -> when {
                supportsConstrained120Uhd -> 120 to CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
                supportsRegular120Uhd || supportsSamsungVendor4k120 -> 120 to CaptureSessionStrategy.REGULAR_HIGH_RATE
                useZoomRatioFallback -> maxRegularFpsUhd.coerceAtLeast(60) to CaptureSessionStrategy.LOGICAL_ZOOM_FALLBACK
                else -> maxRegularFpsUhd.coerceAtLeast(60) to CaptureSessionStrategy.REGULAR_HIGH_RATE
            }
        }
    }
}

data class CaptureLockStatus(
    val aeLocked: Boolean = false,
    val afLocked: Boolean = false,
    val awbLocked: Boolean = false,
    val eisDisabled: Boolean = true,
    val oisDisabled: Boolean = true,
    val lockedFocusDiopters: Float = 0f,
    val activeFps: Int = 240,
    val activeResolution: String = "1920x1080",
    val sessionStrategy: CaptureSessionStrategy = CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
)
