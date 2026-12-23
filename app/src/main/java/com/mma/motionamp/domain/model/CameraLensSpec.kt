package com.mma.motionamp.domain.model

enum class LensCategory(val displayName: String) {
    ULTRAWIDE("Ultrawide"),
    WIDE_MAIN("Main Wide"),
    TELEPHOTO("Telephoto"),
    PERISCOPE("Periscope Tele"),
    REAR_CAMERA("Rear Camera")
}

enum class CaptureSessionStrategy(val badge: String) {
    CONSTRAINED_HIGH_SPEED("High-Speed Session"),
    REGULAR_HIGH_RATE("Direct High-Rate"),
    REGULAR_STANDARD("Standard Capture"),
    LOGICAL_ZOOM("Logical Zoom")
}

data class CapturePreset(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val strategy: CaptureSessionStrategy,
    val previewFpsMin: Int,
    val previewFpsMax: Int,
    val recordFpsMin: Int,
    val recordFpsMax: Int
) {
    val nyquistHz: Int get() = targetFps / 2
    val isHighSpeed: Boolean get() = targetFps >= 120
}

data class DeviceCameraLens(
    val lensKey: String,
    val category: LensCategory,
    val shortLabel: String,
    val title: String,
    val sensorSpecBadge: String,
    val openCameraId: String,
    val physicalCameraId: String?,
    val useZoomRatioFallback: Boolean,
    val zoomRatio: Float,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val focalLengthMm: Float,
    val equivalent35mm: Float,
    val sensorMegapixels: Float,
    val apertureFNumber: Float,
    val sensorOrientation: Int,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val supportsAeLock: Boolean,
    val supportsAwbLock: Boolean,
    val supportsManualFocus: Boolean,
    val minimumFocusDistanceDiopters: Float,
    val hasOis: Boolean,
    val supportsDisableOis: Boolean,
    val hasEis: Boolean,
    val supportsDisableEis: Boolean,
    val supportedPresets: List<CapturePreset>,
    val defaultPreset: CapturePreset
)

data class CaptureLockStatus(
    val aeLockSupported: Boolean = true,
    val awbLockSupported: Boolean = true,
    val hasOis: Boolean = false,
    val hasEis: Boolean = false,
    val aeLocked: Boolean = false,
    val afLocked: Boolean = false,
    val awbLocked: Boolean = false,
    val eisDisabled: Boolean = false,
    val oisDisabled: Boolean = false,
    val lockedFocusDiopters: Float = 0f,
    val activeFps: Int = 30,
    val activeResolution: String = "1920x1080",
    val sessionStrategy: CaptureSessionStrategy = CaptureSessionStrategy.REGULAR_STANDARD
)
