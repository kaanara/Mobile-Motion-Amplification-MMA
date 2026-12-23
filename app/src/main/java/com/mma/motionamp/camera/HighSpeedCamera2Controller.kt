package com.mma.motionamp.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import com.mma.motionamp.domain.model.CaptureLockStatus
import com.mma.motionamp.domain.model.CapturePreset
import com.mma.motionamp.domain.model.CaptureSessionStrategy
import com.mma.motionamp.domain.model.DeviceCameraLens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Cross-OEM Camera2 capture controller supporting standard (30/60 fps) and constrained
 * high-speed (120/240 fps) sessions across Android 10+ (API 29+) devices.
 *
 * - Guards async callbacks with a sessionGeneration token to prevent closed-device races.
 * - Uses hardware-validated preview and record FPS ranges per preset.
 * - Recreates persistent MediaRecorder Surface when resolution changes and clamps encoder bitrate.
 * - Applies AE/AF/AWB locks and OIS/EIS disable flags only when supported by the active lens.
 */
class HighSpeedCamera2Controller(private val appContext: Context) {

    companion object {
        private const val TAG = "MmaCamera2Controller"
    }

    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraExecutor: Executor? = null

    private val sessionGeneration = AtomicLong(0L)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var persistentRecorderSurface: Surface? = null
    private var lastRecorderSurfaceSize: Pair<Int, Int>? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentScratchOutputFile: File? = null

    private var activeLens: DeviceCameraLens? = null
    private var activePreset: CapturePreset? = null

    @Volatile
    private var lastConvergedFocusDiopters: Float = 0.0f

    @Volatile
    private var isCurrentlyRecording: Boolean = false
    private var autoStopJob: Job? = null

    private val _lockStatus = MutableStateFlow(CaptureLockStatus())
    val lockStatus: StateFlow<CaptureLockStatus> = _lockStatus.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordingElapsedMs = MutableStateFlow(0L)
    val recordingElapsedMs: StateFlow<Long> = _recordingElapsedMs.asStateFlow()

    private val _statusBanner = MutableStateFlow("Ready")
    val statusBanner: StateFlow<String> = _statusBanner.asStateFlow()

    private fun startThreadIfNeeded() {
        if (cameraThread != null) return
        val thread = HandlerThread("MmaCamera2Thread").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler
        cameraExecutor = Executor { command -> handler.post(command) }
    }

    @SuppressLint("MissingPermission")
    fun openSession(
        surfaceTexture: SurfaceTexture,
        lens: DeviceCameraLens,
        preset: CapturePreset
    ) {
        startThreadIfNeeded()
        val handler = cameraHandler ?: return
        val generation = sessionGeneration.incrementAndGet()

        handler.post {
            if (generation != sessionGeneration.get()) return@post
            closeCameraInternal(deleteUnusedScratchFile = true)

            activeLens = lens
            activePreset = preset

            surfaceTexture.setDefaultBufferSize(preset.width, preset.height)
            previewSurface = Surface(surfaceTexture)

            _lockStatus.value = CaptureLockStatus(
                aeLockSupported = lens.supportsAeLock,
                awbLockSupported = lens.supportsAwbLock,
                hasOis = lens.hasOis,
                hasEis = lens.hasEis,
                aeLocked = false,
                afLocked = false,
                awbLocked = false,
                eisDisabled = lens.hasEis && lens.supportsDisableEis,
                oisDisabled = lens.hasOis && lens.supportsDisableOis,
                activeFps = preset.targetFps,
                activeResolution = "${preset.width}x${preset.height}",
                sessionStrategy = preset.strategy
            )
            _statusBanner.value = "${lens.shortLabel} • ${preset.label}"

            runCatching {
                cameraManager.openCamera(
                    lens.openCameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (generation != sessionGeneration.get()) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            configureSessionWithFallback(
                                generation = generation,
                                camera = camera,
                                lens = lens,
                                candidatePresets = fallbackOrderFrom(lens, preset)
                            )
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (cameraDevice === camera) {
                                cameraDevice = null
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "CameraDevice error=$error on lens=${lens.lensKey}")
                            camera.close()
                            if (cameraDevice === camera) {
                                cameraDevice = null
                                if (generation == sessionGeneration.get()) {
                                    _statusBanner.value = "Camera busy or unavailable (code $error)"
                                }
                            }
                        }
                    },
                    handler
                )
            }.onFailure { err ->
                Log.e(TAG, "Failed opening camera ${lens.openCameraId}", err)
                if (generation == sessionGeneration.get()) {
                    _statusBanner.value = "Unable to open ${lens.shortLabel}: ${err.message}"
                }
            }
        }
    }

    fun closeSession() {
        sessionGeneration.incrementAndGet()
        autoStopJob?.cancel()
        autoStopJob = null
        val handler = cameraHandler ?: return
        handler.post {
            closeCameraInternal(deleteUnusedScratchFile = true)
        }
    }

    private fun fallbackOrderFrom(lens: DeviceCameraLens, requested: CapturePreset): List<CapturePreset> {
        val rest = lens.supportedPresets
            .filter { it.id != requested.id }
            .sortedWith(
                compareByDescending<CapturePreset> { it.targetFps <= requested.targetFps }
                    .thenByDescending { it.targetFps }
                    .thenBy { it.width * it.height }
            )
        return listOf(requested) + rest
    }

    private fun configureSessionWithFallback(
        generation: Long,
        camera: CameraDevice,
        lens: DeviceCameraLens,
        candidatePresets: List<CapturePreset>
    ) {
        if (generation != sessionGeneration.get() || cameraDevice !== camera) return
        val preset = candidatePresets.firstOrNull() ?: run {
            _statusBanner.value = "No supported capture preset found for this lens"
            return
        }
        val prevSurf = previewSurface ?: return
        val executor = cameraExecutor ?: return

        activePreset = preset
        val targetSize = preset.width to preset.height
        if (persistentRecorderSurface == null || lastRecorderSurfaceSize != targetSize) {
            runCatching { persistentRecorderSurface?.release() }
            persistentRecorderSurface = MediaCodec.createPersistentInputSurface()
            lastRecorderSurfaceSize = targetSize
        }
        val persistentSurf = persistentRecorderSurface ?: return

        val scratchFile = prepareRecorderWithPersistentSurface(
            persistentSurface = persistentSurf,
            width = preset.width,
            height = preset.height,
            fps = preset.targetFps,
            sensorOrientation = lens.sensorOrientation
        )
        if (scratchFile == null) {
            val remaining = candidatePresets.drop(1)
            if (remaining.isNotEmpty()) {
                Log.w(TAG, "Encoder failed for ${preset.label}; stepping down to ${remaining.first().label}")
                configureSessionWithFallback(generation, camera, lens, remaining)
            } else {
                _statusBanner.value = "No compatible video encoder for this camera"
            }
            return
        }
        currentScratchOutputFile = scratchFile

        val useConstrained = preset.strategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
        val previewOut = OutputConfiguration(prevSurf)
        val recorderOut = OutputConfiguration(persistentSurf)

        if (!useConstrained && !lens.physicalCameraId.isNullOrBlank() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            previewOut.setPhysicalCameraId(lens.physicalCameraId)
            recorderOut.setPhysicalCameraId(lens.physicalCameraId)
        }

        val sessionType = if (useConstrained) {
            SessionConfiguration.SESSION_HIGH_SPEED
        } else {
            SessionConfiguration.SESSION_REGULAR
        }

        val sessionConfig = SessionConfiguration(
            sessionType,
            listOf(previewOut, recorderOut),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (generation != sessionGeneration.get() || cameraDevice !== camera) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    startUnlockedPreview(session, camera, lens, preset)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (generation != sessionGeneration.get() || cameraDevice !== camera) return
                    Log.w(TAG, "Session configure failed for ${preset.label} (constrained=$useConstrained)")
                    val remaining = candidatePresets.drop(1)
                    if (remaining.isNotEmpty()) {
                        configureSessionWithFallback(generation, camera, lens, remaining)
                    } else {
                        _statusBanner.value = "Camera preset unsupported by device HAL"
                    }
                }
            }
        )

        runCatching {
            camera.createCaptureSession(sessionConfig)
        }.onFailure { err ->
            if (generation != sessionGeneration.get() || cameraDevice !== camera) return
            Log.e(TAG, "createCaptureSession threw exception for ${preset.label}", err)
            val remaining = candidatePresets.drop(1)
            if (remaining.isNotEmpty()) {
                configureSessionWithFallback(generation, camera, lens, remaining)
            } else {
                _statusBanner.value = "Failed starting camera session"
            }
        }
    }

    private fun startUnlockedPreview(
        session: CameraCaptureSession,
        camera: CameraDevice,
        lens: DeviceCameraLens,
        preset: CapturePreset
    ) {
        val prevSurf = previewSurface ?: return
        val handler = cameraHandler ?: return
        val isConstrainedHighSpeed =
            preset.strategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED &&
                session is CameraConstrainedHighSpeedCaptureSession

        runCatching {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(prevSurf)
                applyStabilizationOffAndZoom(this, lens, isConstrainedHighSpeed)
                if (lens.supportsAeLock) set(CaptureRequest.CONTROL_AE_LOCK, false)
                if (lens.supportsAwbLock) set(CaptureRequest.CONTROL_AWB_LOCK, false)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    Range(preset.previewFpsMin, preset.previewFpsMax)
                )
            }

            val callback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { dist ->
                        if (dist >= 0f && !isCurrentlyRecording) {
                            lastConvergedFocusDiopters = dist
                        }
                    }
                }
            }

            if (isConstrainedHighSpeed && session is CameraConstrainedHighSpeedCaptureSession) {
                val burstList = session.createHighSpeedRequestList(builder.build())
                session.setRepeatingBurst(burstList, callback, handler)
            } else {
                session.setRepeatingRequest(builder.build(), callback, handler)
            }

            _lockStatus.value = CaptureLockStatus(
                aeLockSupported = lens.supportsAeLock,
                awbLockSupported = lens.supportsAwbLock,
                hasOis = lens.hasOis,
                hasEis = lens.hasEis,
                aeLocked = false,
                afLocked = false,
                awbLocked = false,
                eisDisabled = lens.hasEis && lens.supportsDisableEis,
                oisDisabled = lens.hasOis && lens.supportsDisableOis,
                activeFps = preset.targetFps,
                activeResolution = "${preset.width}x${preset.height}",
                sessionStrategy = preset.strategy
            )
            _statusBanner.value = "${lens.shortLabel} • ${preset.label} • Ready"
        }.onFailure { err ->
            Log.e(TAG, "Failed starting preview request", err)
            _statusBanner.value = "Preview error: ${err.message}"
        }
    }

    fun startRecording(
        clipDurationSeconds: Int,
        onClipSaved: (File, Int, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val handler = cameraHandler ?: return
        handler.post {
            if (isCurrentlyRecording) return@post
            val camera = cameraDevice ?: run {
                onError("Camera not ready")
                return@post
            }
            val session = captureSession ?: run {
                onError("Capture session not ready")
                return@post
            }
            val lens = activeLens ?: return@post
            val preset = activePreset ?: return@post
            val prevSurf = previewSurface ?: return@post
            val recSurf = persistentRecorderSurface ?: return@post
            val recorder = mediaRecorder ?: run {
                onError("Recorder not initialized")
                return@post
            }

            val isConstrained = preset.strategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED &&
                session is CameraConstrainedHighSpeedCaptureSession

            runCatching {
                recorder.start()
                isCurrentlyRecording = true
                _isRecording.value = true
                _recordingElapsedMs.value = 0L

                val lockedFocus = lastConvergedFocusDiopters
                val canLockManualFocus = !isConstrained && lens.supportsManualFocus

                val recordBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(prevSurf)
                    addTarget(recSurf)
                    applyStabilizationOffAndZoom(this, lens, isConstrained)

                    set(
                        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                        Range(preset.recordFpsMin, preset.recordFpsMax)
                    )

                    if (lens.supportsAeLock) set(CaptureRequest.CONTROL_AE_LOCK, true)
                    if (lens.supportsAwbLock) set(CaptureRequest.CONTROL_AWB_LOCK, true)

                    if (canLockManualFocus) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocus)
                    } else {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    }
                }

                if (isConstrained && session is CameraConstrainedHighSpeedCaptureSession) {
                    val burst = session.createHighSpeedRequestList(recordBuilder.build())
                    session.setRepeatingBurst(burst, null, handler)
                } else {
                    session.setRepeatingRequest(recordBuilder.build(), null, handler)
                }

                _lockStatus.value = CaptureLockStatus(
                    aeLockSupported = lens.supportsAeLock,
                    awbLockSupported = lens.supportsAwbLock,
                    hasOis = lens.hasOis,
                    hasEis = lens.hasEis,
                    aeLocked = lens.supportsAeLock,
                    afLocked = true,
                    awbLocked = lens.supportsAwbLock,
                    eisDisabled = lens.hasEis && lens.supportsDisableEis,
                    oisDisabled = lens.hasOis && lens.supportsDisableOis,
                    lockedFocusDiopters = lockedFocus,
                    activeFps = preset.targetFps,
                    activeResolution = "${preset.width}x${preset.height}",
                    sessionStrategy = preset.strategy
                )
                _statusBanner.value = "REC • ${preset.label}"

                val durationMs = clipDurationSeconds.coerceIn(2, 15) * 1000L
                autoStopJob?.cancel()
                autoStopJob = controllerScope.launch {
                    val startNs = System.nanoTime()
                    while (_isRecording.value) {
                        val elapsed = (System.nanoTime() - startNs) / 1_000_000L
                        _recordingElapsedMs.value = elapsed
                        if (elapsed >= durationMs) {
                            stopRecording(onClipSaved, onError)
                            break
                        }
                        delay(50L)
                    }
                }
            }.onFailure { err ->
                Log.e(TAG, "Failed starting recording", err)
                isCurrentlyRecording = false
                _isRecording.value = false
                onError("Failed to start recording: ${err.message}")
            }
        }
    }

    fun stopRecording(
        onClipSaved: (File, Int, String) -> Unit,
        onError: (String) -> Unit
    ) {
        autoStopJob?.cancel()
        autoStopJob = null

        val handler = cameraHandler ?: return
        handler.post {
            if (!isCurrentlyRecording) return@post
            isCurrentlyRecording = false
            _isRecording.value = false

            val savedFile = currentScratchOutputFile
            val preset = activePreset
            val recordedFps = preset?.targetFps ?: 30
            val lensBadge = activeLens?.title ?: "Rear Camera"

            val camera = cameraDevice
            val session = captureSession
            val lens = activeLens

            if (camera != null && session != null && lens != null && preset != null) {
                startUnlockedPreview(session, camera, lens, preset)
            }

            val stopResult = runCatching {
                mediaRecorder?.stop()
                mediaRecorder?.reset()
            }

            val persistentSurf = persistentRecorderSurface
            if (persistentSurf != null && lens != null && preset != null) {
                currentScratchOutputFile = prepareRecorderWithPersistentSurface(
                    persistentSurface = persistentSurf,
                    width = preset.width,
                    height = preset.height,
                    fps = preset.targetFps,
                    sensorOrientation = lens.sensorOrientation
                )
            }

            if (stopResult.isSuccess && savedFile != null && savedFile.exists() && savedFile.length() > 1024L) {
                _statusBanner.value = "Saved clip ($recordedFps fps)"
                controllerScope.launch {
                    onClipSaved(savedFile, recordedFps, lensBadge)
                }
            } else {
                savedFile?.delete()
                controllerScope.launch {
                    onError("Clip too short or recorder stopped unexpectedly")
                }
            }
        }
    }

    private fun applyStabilizationOffAndZoom(
        builder: CaptureRequest.Builder,
        lens: DeviceCameraLens,
        isConstrainedHighSpeed: Boolean
    ) {
        if (lens.hasEis && lens.supportsDisableEis) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }
        if (lens.hasOis && lens.supportsDisableOis) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (!isConstrainedHighSpeed && lens.useZoomRatioFallback) {
            val clampedZoom = lens.zoomRatio.coerceIn(lens.minZoomRatio, lens.maxZoomRatio)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
            } else if (clampedZoom > 1.01f && lens.activeArrayWidth > 0 && lens.activeArrayHeight > 0) {
                val cropW = (lens.activeArrayWidth / clampedZoom).toInt().coerceAtLeast(16)
                val cropH = (lens.activeArrayHeight / clampedZoom).toInt().coerceAtLeast(16)
                val left = (lens.activeArrayWidth - cropW) / 2
                val top = (lens.activeArrayHeight - cropH) / 2
                builder.set(
                    CaptureRequest.SCALER_CROP_REGION,
                    Rect(left, top, left + cropW, top + cropH)
                )
            }
        }
    }

    private fun queryMaxSupportedBitrate(mime: String, fallbackMax: Int): Int {
        return runCatching {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val match = codecs
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                .sortedBy { it.isSoftwareOnly }
                .firstOrNull()
            match?.getCapabilitiesForType(mime)?.videoCapabilities?.bitrateRange?.upper ?: fallbackMax
        }.getOrDefault(fallbackMax)
    }

    private fun prepareRecorderWithPersistentSurface(
        persistentSurface: Surface,
        width: Int,
        height: Int,
        fps: Int,
        sensorOrientation: Int
    ): File? {
        val capturesDir = File(appContext.filesDir, "captures").apply { mkdirs() }
        val outFile = File(capturesDir, "mma_capture_${width}x${height}_${fps}fps_${System.currentTimeMillis()}.mp4")

        val idealBitrate = when {
            width >= 3840 && fps >= 120 -> 80_000_000
            width >= 3840 && fps >= 60 -> 55_000_000
            width >= 3840 -> 38_000_000
            fps >= 240 -> 48_000_000
            fps >= 120 -> 32_000_000
            fps >= 60 -> 20_000_000
            else -> 12_000_000
        }

        val candidates = listOf(
            MediaRecorder.VideoEncoder.HEVC to MediaFormat.MIMETYPE_VIDEO_HEVC,
            MediaRecorder.VideoEncoder.H264 to MediaFormat.MIMETYPE_VIDEO_AVC
        )

        for ((encoder, mime) in candidates) {
            val maxBitrate = queryMaxSupportedBitrate(mime, idealBitrate)
            val clampedBitrate = idealBitrate.coerceIn(4_000_000, maxBitrate.coerceAtLeast(4_000_000))
            val bitratesToTry = listOf(clampedBitrate, (clampedBitrate / 2).coerceAtLeast(4_000_000)).distinct()

            for (bitrate in bitratesToTry) {
                val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(appContext)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                val prepared = runCatching {
                    recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    recorder.setOutputFile(outFile.absolutePath)
                    recorder.setVideoEncodingBitRate(bitrate)
                    recorder.setVideoFrameRate(fps)
                    recorder.setCaptureRate(fps.toDouble())
                    recorder.setVideoSize(width, height)
                    recorder.setVideoEncoder(encoder)
                    recorder.setOrientationHint(sensorOrientation)
                    recorder.setInputSurface(persistentSurface)
                    recorder.prepare()
                }
                if (prepared.isSuccess) {
                    mediaRecorder?.release()
                    mediaRecorder = recorder
                    return outFile
                } else {
                    runCatching { recorder.release() }
                }
            }
        }
        outFile.delete()
        return null
    }

    fun release() {
        sessionGeneration.incrementAndGet()
        autoStopJob?.cancel()
        val handler = cameraHandler
        if (handler != null) {
            handler.post {
                closeCameraInternal(deleteUnusedScratchFile = true)
                persistentRecorderSurface?.release()
                persistentRecorderSurface = null
                lastRecorderSurfaceSize = null
                cameraThread?.quitSafely()
                cameraThread = null
                cameraHandler = null
                cameraExecutor = null
            }
        }
    }

    private fun closeCameraInternal(deleteUnusedScratchFile: Boolean) {
        isCurrentlyRecording = false
        _isRecording.value = false
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        if (deleteUnusedScratchFile) {
            currentScratchOutputFile?.let { file ->
                if (file.exists() && file.length() == 0L) {
                    file.delete()
                }
            }
            currentScratchOutputFile = null
        }
    }
}
