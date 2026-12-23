package com.mma.motionamp.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import com.mma.motionamp.domain.model.CapturePreset
import com.mma.motionamp.domain.model.CaptureSessionStrategy
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.domain.model.LensCategory
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin snapshot of a rear camera sensor's capabilities for deterministic multi-OEM
 * lens deduplication, preset selection, and JVM unit testing.
 */
data class RawSensorInfo(
    val openCameraId: String,
    val physicalCameraId: String?,
    val isStandalone: Boolean,
    val isLogicalMultiCamera: Boolean,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val megapixels: Float,
    val apertureFNumber: Float,
    val sensorOrientation: Int,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val highSpeedFpsBySize: Map<Pair<Int, Int>, List<Pair<Int, Int>>>,
    val samsungVendor4k120: Boolean,
    val recorderSizes: Set<Pair<Int, Int>>,
    val maxStreamFpsBySize: Map<Pair<Int, Int>, Int>,
    val aeFpsRanges: List<Pair<Int, Int>>,
    val supportsAeLock: Boolean,
    val supportsAwbLock: Boolean,
    val supportsManualFocus: Boolean,
    val minimumFocusDistanceDiopters: Float,
    val hasOis: Boolean,
    val supportsDisableOis: Boolean,
    val hasEis: Boolean,
    val supportsDisableEis: Boolean
) {
    val equivalent35mm: Float
        get() = if (sensorWidthMm > 0.1f) focalLengthMm * (36.0f / sensorWidthMm) else 24.0f
}

/**
 * Dynamically discovers all rear cameras (ultrawide, wide, telephoto, periscope) and
 * probes each lens's real supported Camera2 recording presets across any Android OEM.
 */
class DeviceLensResolver(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun resolveRearLenses(): List<DeviceCameraLens> {
        val rawSensors = mutableListOf<RawSensorInfo>()
        val cameraIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())

        for (id in cameraIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)

            extractRawSensor(
                openId = id,
                physicalId = null,
                chars = chars,
                isStandalone = true,
                isLogicalMultiCamera = isLogical
            )?.let { rawSensors.add(it) }

            if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (physId in chars.physicalCameraIds) {
                    if (cameraIds.contains(physId)) continue
                    val physChars = runCatching {
                        cameraManager.getCameraCharacteristics(physId)
                    }.getOrNull() ?: continue
                    extractRawSensor(
                        openId = id,
                        physicalId = physId,
                        chars = physChars,
                        isStandalone = false,
                        isLogicalMultiCamera = false
                    )?.let { rawSensors.add(it) }
                }
            }
        }

        return resolveLensesFromMetadata(rawSensors)
    }

    private fun extractRawSensor(
        openId: String,
        physicalId: String?,
        chars: CameraCharacteristics,
        isStandalone: Boolean,
        isLogicalMultiCamera: Boolean
    ): RawSensorInfo? {
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: return null
        val focalMm = focals.firstOrNull() ?: return null
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorWidthMm = sensorSize?.width ?: 0f

        val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val megapixels = if (pixelArray != null) {
            val mp = (pixelArray.width.toLong() * pixelArray.height.toLong()) / 1_000_000.0f
            (mp * 10f).roundToInt() / 10f
        } else {
            12.0f
        }

        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f

        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }
        val minZoom = zoomRange?.lower ?: 1.0f
        val maxZoom = zoomRange?.upper
            ?: chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?: 1.0f

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val highSpeedFpsBySize = linkedMapOf<Pair<Int, Int>, List<Pair<Int, Int>>>()
        val hsSizes = runCatching { map?.highSpeedVideoSizes?.toList() }.getOrNull().orEmpty()
        for (sz in hsSizes) {
            val ranges = runCatching {
                map?.getHighSpeedVideoFpsRangesFor(sz)?.map { it.lower to it.upper }
            }.getOrNull().orEmpty()
            if (ranges.isNotEmpty()) {
                highSpeedFpsBySize[sz.width to sz.height] = ranges
            }
        }

        val recorderOutputSizes = runCatching {
            map?.getOutputSizes(MediaRecorder::class.java)?.map { it.width to it.height }?.toSet()
        }.getOrNull().orEmpty()
        val previewOutputSizes = runCatching {
            map?.getOutputSizes(SurfaceTexture::class.java)?.map { it.width to it.height }?.toSet()
        }.getOrNull().orEmpty()
        val compatibleSizes = if (previewOutputSizes.isNotEmpty()) {
            recorderOutputSizes.intersect(previewOutputSizes).ifEmpty { recorderOutputSizes }
        } else {
            recorderOutputSizes
        }

        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            .orEmpty()
        val maxAeUpper = aeRanges.maxOfOrNull { it.second } ?: 30

        val maxStreamFpsBySize = linkedMapOf<Pair<Int, Int>, Int>()
        for (szPair in compatibleSizes) {
            val minDurNs = runCatching {
                map?.getOutputMinFrameDuration(
                    MediaRecorder::class.java,
                    android.util.Size(szPair.first, szPair.second)
                ) ?: 0L
            }.getOrDefault(0L)
            maxStreamFpsBySize[szPair] = if (minDurNs > 0L) {
                (1_000_000_000.0 / minDurNs).roundToInt()
            } else {
                maxAeUpper
            }
        }

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val supportsManualFocus =
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                minFocusDist > 0f

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val hasOis = oisModes.any { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON }
        val supportsDisableOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)

        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val hasEis = eisModes.any {
            it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
        }
        val supportsDisableEis = eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

        val supportsAeLock = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        val supportsAwbLock = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true

        return RawSensorInfo(
            openCameraId = openId,
            physicalCameraId = physicalId,
            isStandalone = isStandalone,
            isLogicalMultiCamera = isLogicalMultiCamera,
            focalLengthMm = focalMm,
            sensorWidthMm = sensorWidthMm,
            megapixels = megapixels,
            apertureFNumber = aperture,
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            activeArrayWidth = activeArray?.width() ?: 0,
            activeArrayHeight = activeArray?.height() ?: 0,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            highSpeedFpsBySize = highSpeedFpsBySize,
            samsungVendor4k120 = inspectSamsungVendorHighSpeed4k120(chars),
            recorderSizes = compatibleSizes,
            maxStreamFpsBySize = maxStreamFpsBySize,
            aeFpsRanges = aeRanges,
            supportsAeLock = supportsAeLock,
            supportsAwbLock = supportsAwbLock,
            supportsManualFocus = supportsManualFocus,
            minimumFocusDistanceDiopters = minFocusDist,
            hasOis = hasOis,
            supportsDisableOis = supportsDisableOis,
            hasEis = hasEis,
            supportsDisableEis = supportsDisableEis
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
                if (raw[i] == 3840 && raw[i + 1] == 2160 && raw[i + 3] >= 120) {
                    return true
                }
                i += 5
            }
            false
        }.getOrDefault(false)
    }

    companion object {

        fun resolveLensesFromMetadata(rawSensors: List<RawSensorInfo>): List<DeviceCameraLens> {
            if (rawSensors.isEmpty()) return emptyList()

            // Pick the primary 1x wide reference camera (closest to 25mm equiv, preferring standalone)
            val mainRef = rawSensors
                .filter { it.equivalent35mm in 19f..35f }
                .sortedWith(
                    compareByDescending<RawSensorInfo> { it.isStandalone }
                        .thenByDescending { it.isLogicalMultiCamera }
                        .thenBy { abs(it.equivalent35mm - 25f) }
                )
                .firstOrNull()
                ?: rawSensors.sortedWith(
                    compareByDescending<RawSensorInfo> { it.isStandalone }
                        .thenBy { abs(it.equivalent35mm - 25f) }
                ).first()

            val mainEquiv = mainRef.equivalent35mm.coerceAtLeast(12f)

            // Deduplicate sensors within ~12% 35mm focal-length tolerance, preferring standalone IDs
            val sortedCandidates = rawSensors.sortedWith(
                compareByDescending<RawSensorInfo> { it === mainRef }
                    .thenByDescending { it.isStandalone }
                    .thenByDescending { it.megapixels }
                    .thenBy { it.equivalent35mm }
            )

            val uniqueSensors = mutableListOf<RawSensorInfo>()
            for (cand in sortedCandidates) {
                val dup = uniqueSensors.any { kept ->
                    val denom = maxOf(kept.equivalent35mm, cand.equivalent35mm, 1f)
                    abs(kept.equivalent35mm - cand.equivalent35mm) / denom < 0.12f
                }
                if (!dup) {
                    uniqueSensors.add(cand)
                }
            }

            val resolved = mutableListOf<DeviceCameraLens>()
            for (sensor in uniqueSensors) {
                val ratio = if (sensor === mainRef) 1.0f else (sensor.equivalent35mm / mainEquiv)
                val presets = buildSupportedPresets(sensor, useZoomFallback = false)
                if (presets.isEmpty()) continue
                val (label, category, title) = describeLens(ratio, sensor.equivalent35mm)
                resolved.add(
                    toDeviceLens(
                        sensor = sensor,
                        lensKey = if (sensor.physicalCameraId != null) {
                            "${sensor.openCameraId}:${sensor.physicalCameraId}"
                        } else {
                            sensor.openCameraId
                        },
                        category = category,
                        shortLabel = label,
                        title = title,
                        zoomRatio = ratio,
                        useZoomFallback = false,
                        presets = presets
                    )
                )
            }

            // On OEMs hiding physical telephoto/ultrawide IDs behind a single logical multi-camera,
            // expose logical zoom options ONLY within verified [minZoomRatio, maxZoomRatio].
            if (resolved.size == 1 && mainRef.isLogicalMultiCamera) {
                val basePresets = buildSupportedPresets(mainRef, useZoomFallback = true)
                if (basePresets.isNotEmpty()) {
                    if (mainRef.minZoomRatio <= 0.72f) {
                        val uwZoom = mainRef.minZoomRatio.coerceIn(0.45f, 0.72f)
                        val uwLabel = formatZoomLabel(uwZoom)
                        resolved.add(
                            toDeviceLens(
                                sensor = mainRef,
                                lensKey = "${mainRef.openCameraId}:zoom_$uwLabel",
                                category = LensCategory.ULTRAWIDE,
                                shortLabel = uwLabel,
                                title = "Ultrawide ($uwLabel)",
                                zoomRatio = uwZoom,
                                useZoomFallback = true,
                                presets = basePresets
                            )
                        )
                    }
                    if (mainRef.maxZoomRatio >= 2.0f) {
                        val teleZoom = if (mainRef.maxZoomRatio >= 3.0f) 3.0f else 2.0f
                        val teleLabel = formatZoomLabel(teleZoom)
                        resolved.add(
                            toDeviceLens(
                                sensor = mainRef,
                                lensKey = "${mainRef.openCameraId}:zoom_$teleLabel",
                                category = LensCategory.TELEPHOTO,
                                shortLabel = teleLabel,
                                title = "Telephoto ($teleLabel)",
                                zoomRatio = teleZoom,
                                useZoomFallback = true,
                                presets = basePresets
                            )
                        )
                    }
                }
            }

            // Ensure unique short labels and sort ascending by optical zoom ratio
            val seenLabels = hashSetOf<String>()
            val dedupedLabels = resolved.sortedBy { it.zoomRatio }.map { lens ->
                if (seenLabels.add(lens.shortLabel)) {
                    lens
                } else {
                    val altLabel = "${lens.equivalent35mm.roundToInt()}mm"
                    seenLabels.add(altLabel)
                    lens.copy(shortLabel = altLabel)
                }
            }
            return dedupedLabels
        }

        fun buildSupportedPresets(
            sensor: RawSensorInfo,
            useZoomFallback: Boolean
        ): List<CapturePreset> {
            val presets = mutableListOf<CapturePreset>()
            val canUseHighSpeed = sensor.physicalCameraId == null && !useZoomFallback

            fun addHighSpeed(w: Int, h: Int, fps: Int, resName: String) {
                if (!canUseHighSpeed) return
                val ranges = sensor.highSpeedFpsBySize[w to h] ?: return
                val fixed = ranges.firstOrNull { it.first >= fps && it.second >= fps }
                    ?: return
                val recMin = fps.coerceIn(fixed.first, fixed.second)
                val recMax = fps.coerceIn(fixed.first, fixed.second)
                val varPreview = ranges.firstOrNull { it.first <= 30 && it.second == fps }
                val prevRange = varPreview ?: (recMin to recMax)
                presets.add(
                    CapturePreset(
                        id = "hs_${w}x${h}_${fps}",
                        label = "$resName @ $fps fps",
                        shortLabel = "$resName • ${fps}fps",
                        description = "High-speed • Nyquist ≤ ${fps / 2} Hz",
                        width = w,
                        height = h,
                        targetFps = fps,
                        strategy = CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED,
                        previewFpsMin = prevRange.first,
                        previewFpsMax = prevRange.second,
                        recordFpsMin = recMin,
                        recordFpsMax = recMax
                    )
                )
            }

            fun findRegularAeRange(fps: Int): Pair<Int, Int>? {
                return sensor.aeFpsRanges.firstOrNull { it.first == fps && it.second == fps }
                    ?: sensor.aeFpsRanges.filter { it.first <= fps && it.second >= fps }
                        .minByOrNull { it.second - it.first }
            }

            fun addRegular(w: Int, h: Int, fps: Int, resName: String) {
                if (!sensor.recorderSizes.contains(w to h)) return
                val maxStreamFps = sensor.maxStreamFpsBySize[w to h] ?: 30
                if (maxStreamFps < fps - 2) return
                val aeRange = findRegularAeRange(fps) ?: return
                val strategy = when {
                    useZoomFallback -> CaptureSessionStrategy.LOGICAL_ZOOM
                    fps >= 120 -> CaptureSessionStrategy.REGULAR_HIGH_RATE
                    else -> CaptureSessionStrategy.REGULAR_STANDARD
                }
                presets.add(
                    CapturePreset(
                        id = "reg_${w}x${h}_${fps}",
                        label = "$resName @ $fps fps",
                        shortLabel = "$resName • ${fps}fps",
                        description = when {
                            fps >= 120 -> "Direct high-rate • ≤ ${fps / 2} Hz"
                            fps >= 60 -> "Smooth • Nyquist ≤ ${fps / 2} Hz"
                            else -> "Low-freq • Nyquist ≤ ${fps / 2} Hz"
                        },
                        width = w,
                        height = h,
                        targetFps = fps,
                        strategy = strategy,
                        previewFpsMin = aeRange.first,
                        previewFpsMax = aeRange.second,
                        recordFpsMin = aeRange.first,
                        recordFpsMax = aeRange.second
                    )
                )
            }

            // 1. Probe constrained high-speed presets
            addHighSpeed(1920, 1080, 240, "1080p")
            addHighSpeed(1280, 720, 240, "720p")
            addHighSpeed(3840, 2160, 120, "4K")
            addHighSpeed(1920, 1080, 120, "1080p")
            addHighSpeed(1280, 720, 120, "720p")

            // 2. Preserve Samsung vendor 4K @ 120 fps capability where reported
            if (sensor.samsungVendor4k120 &&
                !useZoomFallback &&
                presets.none { it.width == 3840 && it.height == 2160 && it.targetFps == 120 }
            ) {
                val range = findRegularAeRange(120) ?: (120 to 120)
                val preview = sensor.aeFpsRanges.firstOrNull { it.first <= 30 && it.second >= 120 } ?: range
                presets.add(
                    CapturePreset(
                        id = "vendor_3840x2160_120",
                        label = "4K @ 120 fps",
                        shortLabel = "4K • 120fps",
                        description = "High detail • Nyquist ≤ 60 Hz",
                        width = 3840,
                        height = 2160,
                        targetFps = 120,
                        strategy = CaptureSessionStrategy.REGULAR_HIGH_RATE,
                        previewFpsMin = preview.first,
                        previewFpsMax = preview.second,
                        recordFpsMin = range.first,
                        recordFpsMax = range.second
                    )
                )
            }

            // 3. Probe standard FPS presets strictly from real supported sizes & AE ranges
            addRegular(3840, 2160, 60, "4K")
            addRegular(1920, 1080, 60, "1080p")
            addRegular(3840, 2160, 30, "4K")
            addRegular(1920, 1080, 30, "1080p")
            addRegular(1280, 720, 30, "720p")

            // 4. Fallback to largest <= 1080p recorder size if non-standard sensor resolutions
            if (presets.isEmpty() && sensor.recorderSizes.isNotEmpty()) {
                val fallbackSize = sensor.recorderSizes
                    .filter { it.first <= 1920 && it.second <= 1080 }
                    .maxByOrNull { it.first.toLong() * it.second.toLong() }
                    ?: sensor.recorderSizes.minByOrNull { it.first.toLong() * it.second.toLong() }
                if (fallbackSize != null) {
                    val ae = sensor.aeFpsRanges.firstOrNull { it.first <= 30 && it.second >= 30 }
                        ?: sensor.aeFpsRanges.firstOrNull()
                        ?: (30 to 30)
                    val fps = ae.second.coerceAtLeast(15)
                    presets.add(
                        CapturePreset(
                            id = "fallback_${fallbackSize.first}x${fallbackSize.second}_$fps",
                            label = "${fallbackSize.second}p @ $fps fps",
                            shortLabel = "${fallbackSize.second}p • ${fps}fps",
                            description = "Nyquist ≤ ${fps / 2} Hz",
                            width = fallbackSize.first,
                            height = fallbackSize.second,
                            targetFps = fps,
                            strategy = if (useZoomFallback) {
                                CaptureSessionStrategy.LOGICAL_ZOOM
                            } else {
                                CaptureSessionStrategy.REGULAR_STANDARD
                            },
                            previewFpsMin = ae.first,
                            previewFpsMax = ae.second,
                            recordFpsMin = ae.first,
                            recordFpsMax = ae.second
                        )
                    )
                }
            }

            // Deduplicate by (width, height, targetFps) keeping highest-priority strategy first
            val deduped = presets.distinctBy { Triple(it.width, it.height, it.targetFps) }

            // Select up to 4 most useful presets for clean UI ergonomics
            return selectTopPresets(deduped, limit = 4)
        }

        private fun selectTopPresets(all: List<CapturePreset>, limit: Int): List<CapturePreset> {
            if (all.size <= limit) return all
            val picked = linkedMapOf<String, CapturePreset>()
            fun pickFirst(predicate: (CapturePreset) -> Boolean) {
                if (picked.size >= limit) return
                all.firstOrNull(predicate)?.let { picked[it.id] = it }
            }
            pickFirst { it.height == 1080 && it.targetFps == 240 }
            pickFirst { it.height == 2160 && it.targetFps == 120 }
            pickFirst { it.height == 1080 && it.targetFps == 120 }
            pickFirst { it.height == 720 && it.targetFps == 240 }
            pickFirst { it.height == 2160 && it.targetFps == 60 }
            pickFirst { it.height == 1080 && it.targetFps == 60 }
            pickFirst { it.height == 1080 && it.targetFps == 30 }
            for (p in all) {
                if (picked.size >= limit) break
                picked.putIfAbsent(p.id, p)
            }
            return picked.values.toList()
        }

        fun pickDefaultPreset(presets: List<CapturePreset>): CapturePreset {
            return presets.firstOrNull { it.height == 1080 && it.targetFps == 240 }
                ?: presets.firstOrNull { it.height == 1080 && it.targetFps == 120 }
                ?: presets.firstOrNull { it.height == 720 && it.targetFps == 240 }
                ?: presets.firstOrNull { it.height == 1080 && it.targetFps == 60 }
                ?: presets.firstOrNull { it.height == 1080 && it.targetFps == 30 }
                ?: presets.first()
        }

        private fun describeLens(ratio: Float, equiv35mm: Float): Triple<String, LensCategory, String> {
            val label = formatZoomLabel(ratio)
            val category = when {
                ratio <= 0.75f -> LensCategory.ULTRAWIDE
                ratio <= 1.45f -> LensCategory.WIDE_MAIN
                ratio >= 4.2f -> LensCategory.PERISCOPE
                else -> LensCategory.TELEPHOTO
            }
            val title = when (category) {
                LensCategory.ULTRAWIDE -> "$label Ultrawide (${equiv35mm.roundToInt()}mm)"
                LensCategory.WIDE_MAIN -> "$label Main Wide (${equiv35mm.roundToInt()}mm)"
                LensCategory.TELEPHOTO -> "$label Telephoto (${equiv35mm.roundToInt()}mm)"
                LensCategory.PERISCOPE -> "$label Periscope (${equiv35mm.roundToInt()}mm)"
                LensCategory.REAR_CAMERA -> "Rear Camera"
            }
            return Triple(label, category, title)
        }

        private fun formatZoomLabel(ratio: Float): String {
            return when {
                ratio < 0.9f -> "${((ratio * 10f).roundToInt() / 10f)}x"
                abs(ratio - 1.0f) < 0.15f -> "1x"
                else -> {
                    val rounded = (ratio * 10f).roundToInt() / 10f
                    if (abs(rounded - rounded.roundToInt()) < 0.05f) {
                        "${rounded.roundToInt()}x"
                    } else {
                        "${rounded}x"
                    }
                }
            }
        }

        private fun toDeviceLens(
            sensor: RawSensorInfo,
            lensKey: String,
            category: LensCategory,
            shortLabel: String,
            title: String,
            zoomRatio: Float,
            useZoomFallback: Boolean,
            presets: List<CapturePreset>
        ): DeviceCameraLens {
            val mpLabel = if (sensor.megapixels >= 10f) {
                "${sensor.megapixels.roundToInt()} MP"
            } else {
                "${"%.1f".format(sensor.megapixels)} MP"
            }
            val apertureLabel = if (sensor.apertureFNumber > 0f) {
                " f/${"%.1f".format(sensor.apertureFNumber)}"
            } else {
                ""
            }
            val specBadge = if (useZoomFallback) {
                "$mpLabel • Logical Zoom$apertureLabel"
            } else {
                "$mpLabel • ${sensor.equivalent35mm.roundToInt()}mm$apertureLabel"
            }
            return DeviceCameraLens(
                lensKey = lensKey,
                category = category,
                shortLabel = shortLabel,
                title = title,
                sensorSpecBadge = specBadge,
                openCameraId = sensor.openCameraId,
                physicalCameraId = sensor.physicalCameraId,
                useZoomRatioFallback = useZoomFallback,
                zoomRatio = if (useZoomFallback) {
                    zoomRatio.coerceIn(
                        sensor.minZoomRatio.coerceAtLeast(0.4f),
                        sensor.maxZoomRatio.coerceAtLeast(1.0f)
                    )
                } else {
                    zoomRatio
                },
                minZoomRatio = sensor.minZoomRatio.coerceAtLeast(0.4f),
                maxZoomRatio = sensor.maxZoomRatio.coerceAtLeast(1.0f),
                focalLengthMm = sensor.focalLengthMm,
                equivalent35mm = sensor.equivalent35mm,
                sensorMegapixels = sensor.megapixels,
                apertureFNumber = sensor.apertureFNumber,
                sensorOrientation = sensor.sensorOrientation,
                activeArrayWidth = sensor.activeArrayWidth,
                activeArrayHeight = sensor.activeArrayHeight,
                supportsAeLock = sensor.supportsAeLock,
                supportsAwbLock = sensor.supportsAwbLock,
                supportsManualFocus = sensor.supportsManualFocus,
                minimumFocusDistanceDiopters = sensor.minimumFocusDistanceDiopters,
                hasOis = sensor.hasOis,
                supportsDisableOis = sensor.supportsDisableOis,
                hasEis = sensor.hasEis,
                supportsDisableEis = sensor.supportsDisableEis,
                supportedPresets = presets,
                defaultPreset = pickDefaultPreset(presets)
            )
        }
    }
}
