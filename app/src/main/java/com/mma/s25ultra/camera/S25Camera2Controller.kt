package com.mma.s25ultra.camera

import android.annotation.SuppressLint
import android.content.Context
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
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import com.mma.s25ultra.domain.model.CaptureLockStatus
import com.mma.s25ultra.domain.model.CaptureSessionStrategy
import com.mma.s25ultra.domain.model.HighSpeedPreset
import com.mma.s25ultra.domain.model.ResolvedLensCamera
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

/**
 * Low-level Camera2 high-speed capture controller for the Samsung Galaxy S25 Ultra.
 *
 * - Supports explicit rear lens selection (1x Main, 3x Telephoto, 5x Periscope Telephoto).
 * - Configures Constrained High-Speed sessions (1080p @ 240 fps, 4K @ 120 fps) using a
 *   persistent encoder Surface so recording starts without session-reconfigure shutter lag,
 *   automatically falling back to regular high-rate sessions if constrained mode is restricted.
 * - Locks AE, AF, and AWB automatically during recording and disables EIS + OIS so camera
 *   stabilization never counteracts subtle object vibrations.
 */
class S25Camera2Controller(private val appContext: Context) {

    companion object {
        private const val TAG = "S25Camera2Controller"
    }

    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraExecutor: Executor? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var persistentRecorderSurface: Surface? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentScratchOutputFile: File? = null

    private var activeLens: ResolvedLensCamera? = null
    private var activePreset: HighSpeedPreset = HighSpeedPreset.FHD_240
    private var activeFps: Int = 240
    private var activeStrategy: CaptureSessionStrategy = CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED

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

    fun startThreadIfNeeded() {
        if (cameraThread != null) return
        val thread = HandlerThread("S25UltraCamera2Thread").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler
        cameraExecutor = Executor { command -> handler.post(command) }
    }

    @SuppressLint("MissingPermission")
    fun openSession(
        surfaceTexture: SurfaceTexture,
        lens: ResolvedLensCamera,
        preset: HighSpeedPreset
    ) {
        startThreadIfNeeded()
        val handler = cameraHandler ?: return

        handler.post {
            closeCameraInternal(deleteUnusedScratchFile = true)

            activeLens = lens
            activePreset = preset
            val (resolvedFps, strategy) = lens.bestFpsForPreset(preset)
            activeFps = resolvedFps
            activeStrategy = strategy

            // Constrained high-speed requires the preview buffer size to match a valid high-speed video size
            surfaceTexture.setDefaultBufferSize(preset.width, preset.height)
            previewSurface = Surface(surfaceTexture)

            _lockStatus.value = CaptureLockStatus(
                aeLocked = false,
                afLocked = false,
                awbLocked = false,
                eisDisabled = true,
                oisDisabled = true,
                activeFps = activeFps,
                activeResolution = "${preset.width}x${preset.height}",
                sessionStrategy = strategy
            )
            _statusBanner.value = "${lens.role.title} • ${preset.width}x${preset.height} @ $activeFps fps"

            runCatching {
                cameraManager.openCamera(
                    lens.openCameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            cameraDevice = camera
                            configureSession(
                                camera = camera,
                                lens = lens,
                                preset = preset,
                                targetFps = activeFps,
                                strategy = activeStrategy
                            )
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            cameraDevice = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "CameraDevice error=$error on lens=${lens.role}")
                            camera.close()
                            cameraDevice = null
                            _statusBanner.value = "Camera hardware busy (code $error)"
                        }
                    },
                    handler
                )
            }.onFailure { err ->
                Log.e(TAG, "Failed opening camera ${lens.openCameraId}", err)
                _statusBanner.value = "Unable to open ${lens.role.title}: ${err.message}"
            }
        }
    }

    private fun configureSession(
        camera: CameraDevice,
        lens: ResolvedLensCamera,
        preset: HighSpeedPreset,
        targetFps: Int,
        strategy: CaptureSessionStrategy
    ) {
        val prevSurf = previewSurface ?: return
        val executor = cameraExecutor ?: return

        val persistentSurf = persistentRecorderSurface ?: MediaCodec.createPersistentInputSurface().also {
            persistentRecorderSurface = it
        }

        val scratchFile = prepareRecorderWithPersistentSurface(
            persistentSurface = persistentSurf,
            width = preset.width,
            height = preset.height,
            fps = targetFps,
            sensorOrientation = lens.sensorOrientation
        )
        if (scratchFile == null) {
            _statusBanner.value = "Encoder unsupported for ${preset.width}x${preset.height}@${targetFps}fps"
            return
        }
        currentScratchOutputFile = scratchFile

        val useConstrained = strategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED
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
                    captureSession = session
                    startUnlockedPreview(session, camera, lens, targetFps, useConstrained)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Session configure failed (constrained=$useConstrained, fps=$targetFps)")
                    if (useConstrained) {
                        // Cleanly fall back to regular session so camera remains operable
                        val fallbackFps = if (preset == HighSpeedPreset.UHD_120) {
                            lens.maxRegularFpsUhd.coerceAtMost(60)
                        } else {
                            lens.maxRegularFpsFhd.coerceAtMost(60)
                        }
                        activeFps = fallbackFps
                        activeStrategy = CaptureSessionStrategy.REGULAR_HIGH_RATE
                        configureSession(
                            camera = camera,
                            lens = lens,
                            preset = preset,
                            targetFps = fallbackFps,
                            strategy = CaptureSessionStrategy.REGULAR_HIGH_RATE
                        )
                    } else {
                        _statusBanner.value = "Lens preset unsupported by device HAL; try 1080p preset"
                    }
                }
            }
        )

        runCatching {
            camera.createCaptureSession(sessionConfig)
        }.onFailure { err ->
            Log.e(TAG, "createCaptureSession threw exception", err)
            if (useConstrained) {
                activeFps = 60
                activeStrategy = CaptureSessionStrategy.REGULAR_HIGH_RATE
                configureSession(camera, lens, preset, 60, CaptureSessionStrategy.REGULAR_HIGH_RATE)
            }
        }
    }

    private fun startUnlockedPreview(
        session: CameraCaptureSession,
        camera: CameraDevice,
        lens: ResolvedLensCamera,
        targetFps: Int,
        isConstrainedHighSpeed: Boolean
    ) {
        val prevSurf = previewSurface ?: return
        val handler = cameraHandler ?: return

        runCatching {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(prevSurf)
                applyStabilizationOffAndZoom(this, lens, isConstrainedHighSpeed)
                set(CaptureRequest.CONTROL_AE_LOCK, false)
                set(CaptureRequest.CONTROL_AWB_LOCK, false)
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(targetFps, targetFps))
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

            _lockStatus.value = _lockStatus.value.copy(
                aeLocked = false,
                afLocked = false,
                awbLocked = false,
                eisDisabled = true,
                oisDisabled = true,
                activeFps = targetFps,
                sessionStrategy = activeStrategy
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed starting preview request", err)
        }
    }

    /**
     * Starts high-speed vibration recording with AE, AF, and AWB automatically locked
     * and EIS + OIS disabled. Automatically stops after [clipDurationSeconds] (3-5 s default)
     * and delivers the recorded MP4 file via [onClipSaved].
     */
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
            val prevSurf = previewSurface ?: return@post
            val recSurf = persistentRecorderSurface ?: return@post
            val recorder = mediaRecorder ?: run {
                onError("Recorder not initialized")
                return@post
            }

            val isConstrained = activeStrategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED &&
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

                    // Fixed high-speed frame rate range (no exposure-induced frame drops)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(activeFps, activeFps))

                    // Lock Auto-Exposure & Auto-White-Balance so temporal luminance changes are pure motion
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)

                    // Lock Auto-Focus so AF hunting never induces focus-breathing magnification artifacts
                    if (canLockManualFocus) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocus)
                    } else {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(
                            CaptureRequest.CONTROL_AF_TRIGGER,
                            CaptureRequest.CONTROL_AF_TRIGGER_IDLE
                        )
                    }
                }

                if (isConstrained) {
                    val burst = session.createHighSpeedRequestList(recordBuilder.build())
                    session.setRepeatingBurst(burst, null, handler)
                } else {
                    session.setRepeatingRequest(recordBuilder.build(), null, handler)
                }

                _lockStatus.value = CaptureLockStatus(
                    aeLocked = true,
                    afLocked = true,
                    awbLocked = true,
                    eisDisabled = true,
                    oisDisabled = true,
                    lockedFocusDiopters = lockedFocus,
                    activeFps = activeFps,
                    activeResolution = "${activePreset.width}x${activePreset.height}",
                    sessionStrategy = activeStrategy
                )
                _statusBanner.value = "REC • AE/AF/AWB LOCKED • EIS/OIS OFF"

                val durationMs = (clipDurationSeconds.coerceIn(2, 15) * 1000L)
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
                Log.e(TAG, "Failed starting high-speed recording", err)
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
            val recordedFps = activeFps
            val lensBadge = activeLens?.role?.title ?: "Rear Camera"

            val camera = cameraDevice
            val session = captureSession
            val lens = activeLens

            // Return capture session to preview-only BEFORE stopping MediaRecorder so encoder drains cleanly
            if (camera != null && session != null && lens != null) {
                val isConstrained = activeStrategy == CaptureSessionStrategy.CONSTRAINED_HIGH_SPEED &&
                    session is CameraConstrainedHighSpeedCaptureSession
                startUnlockedPreview(session, camera, lens, activeFps, isConstrained)
            }

            val stopResult = runCatching {
                mediaRecorder?.stop()
                mediaRecorder?.reset()
            }

            // Re-arm persistent recorder for the next clip immediately
            val persistentSurf = persistentRecorderSurface
            if (persistentSurf != null && lens != null) {
                currentScratchOutputFile = prepareRecorderWithPersistentSurface(
                    persistentSurface = persistentSurf,
                    width = activePreset.width,
                    height = activePreset.height,
                    fps = activeFps,
                    sensorOrientation = lens.sensorOrientation
                )
            }

            if (stopResult.isSuccess && savedFile != null && savedFile.exists() && savedFile.length() > 1024L) {
                _statusBanner.value = "Saved ${savedFile.name} ($recordedFps fps)"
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
        lens: ResolvedLensCamera,
        isConstrainedHighSpeed: Boolean
    ) {
        // Explicitly disable Electronic Image Stabilization (EIS) & Optical Image Stabilization (OIS)
        if (lens.supportsDisableEis) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }
        if (lens.supportsDisableOis) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (!isConstrainedHighSpeed && lens.useZoomRatioFallback &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        ) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoomRatio)
        }
    }

    private fun prepareRecorderWithPersistentSurface(
        persistentSurface: Surface,
        width: Int,
        height: Int,
        fps: Int,
        sensorOrientation: Int
    ): File? {
        val capturesDir = File(appContext.filesDir, "captures").apply { mkdirs() }
        val outFile = File(capturesDir, "mma_s25_${width}x${height}_${fps}fps_${System.currentTimeMillis()}.mp4")

        val bitrate = when {
            width >= 3840 && fps >= 120 -> 85_000_000
            width >= 3840 -> 55_000_000
            fps >= 240 -> 52_000_000
            fps >= 120 -> 36_000_000
            else -> 24_000_000
        }

        // Prefer HEVC (native S25 Ultra high-speed hardware encoder), fallback to AVC if rejected
        for (encoder in listOf(MediaRecorder.VideoEncoder.HEVC, MediaRecorder.VideoEncoder.H264)) {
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
        outFile.delete()
        return null
    }

    fun release() {
        autoStopJob?.cancel()
        val handler = cameraHandler
        if (handler != null) {
            handler.post {
                closeCameraInternal(deleteUnusedScratchFile = true)
                persistentRecorderSurface?.release()
                persistentRecorderSurface = null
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
