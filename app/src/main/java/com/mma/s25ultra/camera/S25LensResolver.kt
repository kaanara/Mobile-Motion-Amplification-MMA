package com.mma.s25ultra.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import com.mma.s25ultra.domain.model.ResolvedLensCamera
import com.mma.s25ultra.domain.model.S25LensRole
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Discovers rear physical & logical camera sensors on the Samsung Galaxy S25 Ultra
 * (1x 200MP ISOCELL HP2 ~24mm, 3x 10MP IMX754 ~67mm, 5x 50MP Periscope ~111mm)
 * and probes high-speed recording capabilities (1080p @ 240 fps, 4K @ 120 fps),
 * including Samsung's vendor high-speed configuration metadata.
 */
class S25LensResolver(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private data class CandidateSensor(
        val openCameraId: String,
        val physicalCameraId: String?,
        val characteristics: CameraCharacteristics,
        val focalMm: Float,
        val equiv35mm: Float,
        val megapixels: Float,
        val isStandalone: Boolean
    )

    fun resolveRearLenses(): Map<S25LensRole, ResolvedLensCamera> {
        val candidates = mutableListOf<CandidateSensor>()
        val cameraIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())

        var primaryLogicalBackId: String? = null
        var primaryLogicalChars: CameraCharacteristics? = null

        for (id in cameraIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            if (primaryLogicalBackId == null) {
                primaryLogicalBackId = id
                primaryLogicalChars = chars
            }

            buildCandidate(
                openId = id,
                physicalId = null,
                chars = chars,
                isStandalone = true
            )?.let { candidates.add(it) }

            if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (physId in chars.physicalCameraIds) {
                    if (cameraIds.contains(physId)) continue // Already added as standalone
                    val physChars = runCatching {
                        cameraManager.getCameraCharacteristics(physId)
                    }.getOrNull() ?: continue
                    buildCandidate(
                        openId = id,
                        physicalId = physId,
                        chars = physChars,
                        isStandalone = false
                    )?.let { candidates.add(it) }
                }
            }
        }

        val resolved = linkedMapOf<S25LensRole, ResolvedLensCamera>()
        val fallbackId = primaryLogicalBackId ?: cameraIds.firstOrNull() ?: "0"
        val fallbackChars = primaryLogicalChars
            ?: runCatching { cameraManager.getCameraCharacteristics(fallbackId) }.getOrNull()

        for (role in S25LensRole.entries) {
            val matching = candidates
                .filter { it.equiv35mm in role.min35mm..role.max35mm }
                .sortedWith(
                    compareByDescending<CandidateSensor> { it.isStandalone }
                        .thenBy { abs(it.equiv35mm - role.nominal35mm) }
                )
                .firstOrNull()

            if (matching != null) {
                resolved[role] = createResolvedSpec(
                    role = role,
                    openCameraId = matching.openCameraId,
                    physicalCameraId = matching.physicalCameraId,
                    useZoomFallback = false,
                    chars = matching.characteristics,
                    focalMm = matching.focalMm,
                    equiv35mm = matching.equiv35mm,
                    megapixels = matching.megapixels
                )
            } else if (fallbackChars != null) {
                // Graceful fallback (e.g., logical zoom ratio on devices hiding physical telephoto IDs)
                resolved[role] = createResolvedSpec(
                    role = role,
                    openCameraId = fallbackId,
                    physicalCameraId = null,
                    useZoomFallback = role != S25LensRole.MAIN_1X,
                    chars = fallbackChars,
                    focalMm = fallbackChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.firstOrNull() ?: 6.3f,
                    equiv35mm = role.nominal35mm,
                    megapixels = computeMegapixels(fallbackChars)
                )
            }
        }

        return resolved
    }

    private fun buildCandidate(
        openId: String,
        physicalId: String?,
        chars: CameraCharacteristics,
        isStandalone: Boolean
    ): CandidateSensor? {
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: return null
        val focalMm = focals.firstOrNull() ?: return null
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val equiv35mm = if (sensorSize != null && sensorSize.width > 0.1f) {
            focalMm * (36.0f / sensorSize.width)
        } else {
            24.0f
        }
        return CandidateSensor(
            openCameraId = openId,
            physicalCameraId = physicalId,
            characteristics = chars,
            focalMm = focalMm,
            equiv35mm = equiv35mm,
            megapixels = computeMegapixels(chars),
            isStandalone = isStandalone
        )
    }

    private fun computeMegapixels(chars: CameraCharacteristics): Float {
        val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return 12.0f
        val mp = (pixelArray.width.toLong() * pixelArray.height.toLong()) / 1_000_000.0f
        return (mp * 10f).roundToInt() / 10f
    }

    private fun createResolvedSpec(
        role: S25LensRole,
        openCameraId: String,
        physicalCameraId: String?,
        useZoomFallback: Boolean,
        chars: CameraCharacteristics,
        focalMm: Float,
        equiv35mm: Float,
        megapixels: Float
    ): ResolvedLensCamera {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fhd = Size(1920, 1080)
        val uhd = Size(3840, 2160)

        val hsSizes = runCatching { map?.highSpeedVideoSizes?.toList() }.getOrNull().orEmpty()
        val fhdHsRanges: List<Range<Int>> = if (hsSizes.contains(fhd)) {
            runCatching { map?.getHighSpeedVideoFpsRangesFor(fhd)?.toList() }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        val uhdHsRanges: List<Range<Int>> = if (hsSizes.contains(uhd)) {
            runCatching { map?.getHighSpeedVideoFpsRangesFor(uhd)?.toList() }.getOrNull().orEmpty()
        } else {
            emptyList()
        }

        // Constrained high-speed sessions do not permit setPhysicalCameraId on OutputConfiguration
        val canUseConstrainedHighSpeed = physicalCameraId == null && !useZoomFallback
        val supportsConstrained240Fhd = canUseConstrainedHighSpeed &&
            fhdHsRanges.any { it.upper >= 240 && it.lower >= 240 }
        val supportsConstrained120Fhd = canUseConstrainedHighSpeed &&
            fhdHsRanges.any { it.upper >= 120 && it.lower >= 120 }
        val supportsConstrained120Uhd = canUseConstrainedHighSpeed &&
            uhdHsRanges.any { it.upper >= 120 && it.lower >= 120 }

        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList().orEmpty()
        val maxAeFixedFps = aeRanges.filter { it.lower == it.upper }.maxOfOrNull { it.upper }
            ?: aeRanges.maxOfOrNull { it.upper } ?: 60

        val minFrameDurationFhdNs = runCatching {
            map?.getOutputMinFrameDuration(MediaRecorder::class.java, fhd) ?: 0L
        }.getOrDefault(0L)
        val minFrameDurationUhdNs = runCatching {
            map?.getOutputMinFrameDuration(MediaRecorder::class.java, uhd) ?: 0L
        }.getOrDefault(0L)

        val maxStreamFpsFhd = if (minFrameDurationFhdNs > 0L) {
            (1_000_000_000.0 / minFrameDurationFhdNs).roundToInt()
        } else {
            maxAeFixedFps
        }
        val maxStreamFpsUhd = if (minFrameDurationUhdNs > 0L) {
            (1_000_000_000.0 / minFrameDurationUhdNs).roundToInt()
        } else {
            60
        }

        val supportsSamsungVendor4k120 = inspectSamsungVendorHighSpeed4k120(chars)
        val supportsRegular120Uhd = maxStreamFpsUhd >= 118 && maxAeFixedFps >= 120

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val supportsManualFocus = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
            minFocusDist > 0f

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)

        return ResolvedLensCamera(
            role = role,
            openCameraId = openCameraId,
            physicalCameraId = physicalCameraId,
            useZoomRatioFallback = useZoomFallback,
            zoomRatio = role.nominalZoomRatio,
            focalLengthMm = focalMm,
            equivalent35mm = equiv35mm,
            sensorMegapixels = megapixels,
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            supportsConstrained240Fhd = supportsConstrained240Fhd,
            supportsConstrained120Fhd = supportsConstrained120Fhd,
            supportsConstrained120Uhd = supportsConstrained120Uhd,
            supportsRegular120Uhd = supportsRegular120Uhd,
            supportsSamsungVendor4k120 = supportsSamsungVendor4k120,
            maxRegularFpsFhd = minOf(maxStreamFpsFhd, maxOf(maxAeFixedFps, 60)),
            maxRegularFpsUhd = minOf(maxStreamFpsUhd, maxOf(maxAeFixedFps, 60)),
            supportsManualFocus = supportsManualFocus,
            minimumFocusDistanceDiopters = minFocusDist,
            supportsDisableOis = oisModes.isEmpty() ||
                oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF),
            supportsDisableEis = eisModes.isEmpty() ||
                eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        )
    }

    /**
     * Dynamically inspects Samsung's One UI vendor tag
     * `samsung.android.scaler.availableHighSpeedVideoConfigurations` (int[] tuples of
     * [width, height, minFps, maxFps, batchSize]) without linking non-SDK symbols.
     */
    private fun inspectSamsungVendorHighSpeed4k120(chars: CameraCharacteristics): Boolean {
        return runCatching {
            val vendorKey = chars.keys.firstOrNull { key ->
                key.name == "samsung.android.scaler.availableHighSpeedVideoConfigurations"
            } ?: return false
            val raw = chars.get(vendorKey) as? IntArray ?: return false
            var i = 0
            while (i + 4 < raw.size) {
                val w = raw[i]
                val h = raw[i + 1]
                val maxFps = raw[i + 3]
                if (w == 3840 && h == 2160 && maxFps >= 120) {
                    return true
                }
                i += 5
            }
            false
        }.getOrDefault(false)
    }
}
