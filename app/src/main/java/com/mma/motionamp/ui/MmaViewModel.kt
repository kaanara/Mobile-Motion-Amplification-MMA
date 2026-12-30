package com.mma.motionamp.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.mma.motionamp.ai.BioRoiDetector
import com.mma.motionamp.ai.VibrationDiagnosticsEngine
import com.mma.motionamp.ai.VibrationHeatmapScanner
import com.mma.motionamp.camera.DeviceLensResolver
import com.mma.motionamp.camera.HighSpeedCamera2Controller
import com.mma.motionamp.device.DeviceCapabilityDetector
import com.mma.motionamp.domain.model.AnalysisPresetMode
import com.mma.motionamp.domain.model.CapturePreset
import com.mma.motionamp.domain.model.DenoiseStrength
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.domain.model.DeviceCapabilityProfile
import com.mma.motionamp.domain.model.DiagnosticInsight
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.EvmRenderOutput
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.GeminiNanoStatus
import com.mma.motionamp.domain.model.LensCategory
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.nativebridge.NativeEvmBridge
import com.mma.motionamp.processing.EvmProcessingWorker
import com.mma.motionamp.processing.ExportManager
import com.mma.motionamp.processing.RoiSignalExtractor
import com.mma.motionamp.processing.VideoMetadataInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

enum class MmaWorkflowTab(val title: String) {
    CAPTURE("Capture"),
    ANALYZE("Analyze"),
    COMPARE("Compare")
}

data class MmaUiState(
    val activeTab: MmaWorkflowTab = MmaWorkflowTab.CAPTURE,
    val displayRefreshHz: Float = 60f,
    val deviceCapability: DeviceCapabilityProfile? = null,
    val capabilitiesLoaded: Boolean = false,

    val availableLenses: List<DeviceCameraLens> = emptyList(),
    val selectedLensKey: String? = null,
    val selectedPreset: CapturePreset? = null,
    val autoStopSeconds: Int = 4,

    val activeClip: VideoClipMeta? = null,
    val isInspectingClip: Boolean = false,

    val analysisMode: AnalysisPresetMode = AnalysisPresetMode.MECHANICAL,
    val roiSelection: RoiSelection = RoiSelection(),
    val isDetectingBioRoi: Boolean = false,

    val isScanningHeatmap: Boolean = false,
    val heatmapProgress: Float = 0f,
    val heatmapResult: VibrationHeatmapResult? = null,
    val showHeatmapOverlay: Boolean = true,

    val isAnalyzingFft: Boolean = false,
    val fftProgress: Float = 0f,
    val fftResult: FftResult? = null,

    val geminiNanoStatus: GeminiNanoStatus = GeminiNanoStatus.CHECKING,
    val isRunningDiagnostics: Boolean = false,
    val diagnosticInsight: DiagnosticInsight? = null,

    val evmParams: EvmParams = EvmParams(),
    val detectedVulkanGpu: String = "",

    val isRenderingEvm: Boolean = false,
    val renderProgressPct: Int = 0,
    val renderProcessedFrames: Int = 0,
    val renderTotalFrames: Int = 0,
    val renderThroughputFps: Float = 0f,
    val renderActiveBackend: String = "",
    val latestRenderOutput: EvmRenderOutput? = null,

    val statusMessage: String? = null
) {
    val selectedResolvedLens: DeviceCameraLens?
        get() = availableLenses.firstOrNull { it.lensKey == selectedLensKey }
            ?: availableLenses.firstOrNull()
}

/**
 * Unidirectional MVVM ViewModel orchestrating device capability profiling, dynamic Camera2 capture,
 * ML Kit Bio-ROI, Auto-Vibration Heatmap, FFT + Gemini Nano diagnostics, WorkManager EVM, and exports.
 */
class MmaViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val workManager = WorkManager.getInstance(appContext)
    val cameraController = HighSpeedCamera2Controller(appContext)
    private val diagnosticsEngine = VibrationDiagnosticsEngine()

    private val _uiState = MutableStateFlow(MmaUiState())
    val uiState: StateFlow<MmaUiState> = _uiState.asStateFlow()

    private var activeWorkId: UUID? = null
    private var workObserverJob: Job? = null
    private var fftJob: Job? = null
    private var heatmapJob: Job? = null
    private var diagJob: Job? = null
    private var bioJob: Job? = null
    private var previewRefreshJob: Job? = null
    private var capabilitiesInitialized = false

    fun initCapabilities(displayRefreshHz: Float) {
        if (capabilitiesInitialized) return
        capabilitiesInitialized = true

        viewModelScope.launch {
            val (lenses, gpuName, profile) = withContext(Dispatchers.Default) {
                val resolvedLenses = runCatching {
                    DeviceLensResolver(appContext).resolveRearLenses()
                }.getOrDefault(emptyList())
                val probedGpu = runCatching { NativeEvmBridge.probeVulkanGpuName() }.getOrDefault("")
                val capProfile = DeviceCapabilityDetector.detect(
                    context = appContext,
                    displayMaxRefreshHz = displayRefreshHz,
                    vulkanGpuName = probedGpu,
                    lenses = resolvedLenses
                )
                Triple(resolvedLenses, probedGpu, capProfile)
            }

            val defaultLens = lenses.firstOrNull { it.category == LensCategory.WIDE_MAIN }
                ?: lenses.firstOrNull()
            val defaultPreset = defaultLens?.defaultPreset
            val defaultFps = defaultPreset?.targetFps?.toFloat() ?: 30f

            _uiState.update { state ->
                val initialParams = state.evmParams.copy(
                    resolutionMode = profile.recommendedResolutionMode,
                    pyramidLevels = profile.recommendedPyramidLevels,
                    useVulkanCompute = profile.hasVulkanCompute,
                    lowHz = if (defaultFps >= 120f) 18f else 2.5f,
                    highHz = if (defaultFps >= 120f) 42f else (defaultFps * 0.4f).coerceAtMost(14f)
                ).clampedToVideoFps(defaultFps)

                state.copy(
                    displayRefreshHz = displayRefreshHz,
                    deviceCapability = profile,
                    capabilitiesLoaded = true,
                    availableLenses = lenses,
                    selectedLensKey = defaultLens?.lensKey,
                    selectedPreset = defaultPreset,
                    detectedVulkanGpu = gpuName,
                    evmParams = initialParams
                )
            }

            val nanoStatus = diagnosticsEngine.checkGeminiNanoStatus()
            _uiState.update { it.copy(geminiNanoStatus = nanoStatus) }
        }
    }

    fun selectTab(tab: MmaWorkflowTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun postStatusMessage(message: String) {
        _uiState.update { it.copy(statusMessage = message) }
    }

    fun selectLens(lensKey: String) {
        _uiState.update { state ->
            val targetLens = state.availableLenses.firstOrNull { it.lensKey == lensKey }
                ?: return@update state
            val prev = state.selectedPreset
            val matchedPreset = if (prev != null) {
                targetLens.supportedPresets.firstOrNull {
                    it.width == prev.width && it.height == prev.height && it.targetFps == prev.targetFps
                } ?: targetLens.supportedPresets.firstOrNull {
                    it.targetFps == prev.targetFps
                } ?: targetLens.defaultPreset
            } else {
                targetLens.defaultPreset
            }
            state.copy(selectedLensKey = targetLens.lensKey, selectedPreset = matchedPreset)
        }
    }

    fun selectPreset(preset: CapturePreset) {
        _uiState.update { it.copy(selectedPreset = preset) }
    }

    fun selectAutoStopSeconds(seconds: Int) {
        _uiState.update { it.copy(autoStopSeconds = seconds.coerceIn(3, 5)) }
    }

    fun onCameraClipRecorded(file: File, recordedFps: Int, lensBadge: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isInspectingClip = true) }
            runCatching {
                VideoMetadataInspector.inspect(
                    context = appContext,
                    uri = Uri.fromFile(file),
                    localFile = file,
                    lensTag = lensBadge,
                    overrideFpsHint = recordedFps
                )
            }.onSuccess { meta ->
                applyLoadedClip(meta, autoSwitchToAnalyze = true)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isInspectingClip = false,
                        statusMessage = "Failed loading recorded clip: ${err.message}"
                    )
                }
            }
        }
    }

    fun onGalleryVideoPicked(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isInspectingClip = true) }
            runCatching {
                VideoMetadataInspector.inspect(
                    context = appContext,
                    uri = uri,
                    localFile = null,
                    lensTag = "Gallery Import"
                )
            }.onSuccess { meta ->
                applyLoadedClip(meta, autoSwitchToAnalyze = true)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isInspectingClip = false,
                        statusMessage = "Unable to inspect video: ${err.message}"
                    )
                }
            }
        }
    }

    private fun applyLoadedClip(meta: VideoClipMeta, autoSwitchToAnalyze: Boolean) {
        heatmapJob?.cancel()
        fftJob?.cancel()
        diagJob?.cancel()
        bioJob?.cancel()

        _uiState.update { state ->
            val mode = state.analysisMode
            val adjustedParams = when (mode) {
                AnalysisPresetMode.BIO_PULSE -> state.evmParams.copy(
                    lowHz = 0.8f,
                    highHz = 3.2f,
                    alpha = 65f,
                    chromaAttenuation = 1.0f
                )
                AnalysisPresetMode.BIO_BREATHING -> state.evmParams.copy(
                    lowHz = 0.15f,
                    highHz = 0.70f,
                    alpha = 35f,
                    chromaAttenuation = 0.15f
                )
                AnalysisPresetMode.MECHANICAL -> state.evmParams.copy(chromaAttenuation = 0.15f)
            }.clampedToVideoFps(meta.detectedFps)

            state.copy(
                activeClip = meta,
                isInspectingClip = false,
                fftResult = null,
                heatmapResult = null,
                diagnosticInsight = null,
                evmParams = adjustedParams,
                activeTab = if (autoSwitchToAnalyze) MmaWorkflowTab.ANALYZE else state.activeTab,
                statusMessage = "Loaded ${meta.uprightWidth}×${meta.uprightHeight} @ ${meta.detectedFps.toInt()} fps (Nyquist ${meta.nyquistHz.toInt()} Hz)"
            )
        }

        if (_uiState.value.analysisMode != AnalysisPresetMode.MECHANICAL) {
            detectBioRoiAndAnalyze(_uiState.value.analysisMode)
        }
    }

    fun selectAnalysisMode(mode: AnalysisPresetMode) {
        val clip = _uiState.value.activeClip
        _uiState.update { state ->
            val fps = clip?.detectedFps ?: 30f
            val updatedParams = when (mode) {
                AnalysisPresetMode.BIO_PULSE -> state.evmParams.copy(
                    lowHz = 0.8f,
                    highHz = 3.2f,
                    alpha = 65f,
                    chromaAttenuation = 1.0f
                )
                AnalysisPresetMode.BIO_BREATHING -> state.evmParams.copy(
                    lowHz = 0.15f,
                    highHz = 0.70f,
                    alpha = 35f,
                    chromaAttenuation = 0.15f
                )
                AnalysisPresetMode.MECHANICAL -> state.evmParams.copy(
                    lowHz = if (fps >= 120f) 18f else 2.5f,
                    highHz = if (fps >= 120f) 42f else (fps * 0.4f).coerceAtMost(14f),
                    alpha = 45f,
                    chromaAttenuation = 0.15f
                )
            }.clampedToVideoFps(fps)

            state.copy(
                analysisMode = mode,
                evmParams = updatedParams,
                diagnosticInsight = null
            )
        }

        if (clip != null && mode != AnalysisPresetMode.MECHANICAL) {
            detectBioRoiAndAnalyze(mode)
        }
    }

    private fun detectBioRoiAndAnalyze(mode: AnalysisPresetMode) {
        val clip = _uiState.value.activeClip ?: return
        bioJob?.cancel()
        bioJob = viewModelScope.launch {
            _uiState.update { it.copy(isDetectingBioRoi = true) }
            val result = BioRoiDetector.detectBioRoi(clip.firstFrameBitmap, mode)
            _uiState.update { state ->
                state.copy(
                    isDetectingBioRoi = false,
                    roiSelection = result.roi ?: state.roiSelection,
                    showHeatmapOverlay = false,
                    statusMessage = result.message
                )
            }
            if (result.found) {
                runRoiFftAnalysis()
            }
        }
    }

    fun scanVibrationHeatmap() {
        val clip = _uiState.value.activeClip ?: run {
            _uiState.update { it.copy(statusMessage = "Record or import a video clip first") }
            return
        }
        val mode = _uiState.value.analysisMode
        heatmapJob?.cancel()
        heatmapJob = viewModelScope.launch {
            _uiState.update { it.copy(isScanningHeatmap = true, heatmapProgress = 0f) }
            runCatching {
                VibrationHeatmapScanner.scanClipHeatmap(
                    context = appContext,
                    clip = clip,
                    minSearchHz = mode.minSearchHz,
                    onProgress = { pct -> _uiState.update { it.copy(heatmapProgress = pct) } }
                )
            }.onSuccess { heatmap ->
                if (heatmap != null) {
                    _uiState.update { state ->
                        state.copy(
                            isScanningHeatmap = false,
                            heatmapProgress = 1f,
                            heatmapResult = heatmap,
                            showHeatmapOverlay = true,
                            roiSelection = heatmap.suggestedRoi,
                            statusMessage = if (heatmap.globalFlickerHz != null) {
                                "Hotspot locked (${"%.1f".format(heatmap.peakFrequencyHz)} Hz) • Scene ${heatmap.globalFlickerHz.toInt()} Hz flicker detected"
                            } else {
                                "Auto-ROI locked onto strongest vibration (${"%.1f".format(heatmap.peakFrequencyHz)} Hz)"
                            }
                        )
                    }
                    runRoiFftAnalysis()
                } else {
                    _uiState.update {
                        it.copy(
                            isScanningHeatmap = false,
                            statusMessage = "Clip too short for spatial heatmap (need ≥ 16 frames)"
                        )
                    }
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isScanningHeatmap = false,
                        statusMessage = "Heatmap scan failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun toggleHeatmapOverlay(show: Boolean) {
        _uiState.update { it.copy(showHeatmapOverlay = show) }
    }

    fun updateTrimRange(startMs: Long, endMs: Long) {
        var prevStartMs = -1L
        var newStartMs = -1L
        var updatedClip: VideoClipMeta? = null

        _uiState.update { state ->
            val clip = state.activeClip ?: return@update state
            prevStartMs = clip.trimStartMs
            val safeStart = startMs.coerceIn(0L, maxOf(0L, clip.durationMs - 250L))
            val safeEnd = endMs.coerceIn(safeStart + 250L, clip.durationMs)
            newStartMs = safeStart
            val next = clip.copy(trimStartMs = safeStart, trimEndMs = safeEnd)
            updatedClip = next
            state.copy(activeClip = next)
        }

        val clip = updatedClip ?: return
        if (kotlin.math.abs(newStartMs - prevStartMs) >= 120L) {
            previewRefreshJob?.cancel()
            previewRefreshJob = viewModelScope.launch {
                delay(200L)
                val bmp = VideoMetadataInspector.extractPreviewFrameAt(
                    context = appContext,
                    uri = clip.uri,
                    localFile = clip.localFilePath?.let { File(it) },
                    timeUs = newStartMs * 1_000L,
                    codedWidth = clip.codedWidth,
                    codedHeight = clip.codedHeight,
                    rotationDegrees = clip.rotationDegrees
                ) ?: return@launch
                _uiState.update { state ->
                    val cur = state.activeClip ?: return@update state
                    if (cur.uri == clip.uri && cur.trimStartMs == newStartMs) {
                        state.copy(activeClip = cur.copy(firstFrameBitmap = bmp))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun updateRoiMode(mode: RoiMode) {
        _uiState.update { state ->
            state.copy(roiSelection = state.roiSelection.copy(mode = mode).normalized())
        }
    }

    fun updateRoiSelection(selection: RoiSelection) {
        _uiState.update { state ->
            state.copy(roiSelection = selection.normalized())
        }
    }

    fun runRoiFftAnalysis() {
        val stateSnap = _uiState.value
        val clip = stateSnap.activeClip ?: run {
            _uiState.update { it.copy(statusMessage = "Record or import a video clip first") }
            return
        }
        val roi = stateSnap.roiSelection
        val mode = stateSnap.analysisMode

        fftJob?.cancel()
        fftJob = viewModelScope.launch {
            _uiState.update { it.copy(isAnalyzingFft = true, fftProgress = 0f) }
            runCatching {
                RoiSignalExtractor.extractAndAnalyzeFft(
                    context = appContext,
                    clip = clip,
                    roi = roi,
                    minSearchHz = mode.minSearchHz,
                    preferGreenChannel = (mode == AnalysisPresetMode.BIO_PULSE),
                    onProgress = { pct -> _uiState.update { it.copy(fftProgress = pct) } }
                )
            }.onSuccess { result ->
                if (result != null) {
                    val (sugLow, sugHigh) = when (mode) {
                        AnalysisPresetMode.BIO_PULSE -> 0.8f to 3.2f
                        AnalysisPresetMode.BIO_BREATHING -> 0.15f to 0.70f
                        AnalysisPresetMode.MECHANICAL -> result.suggestedBand()
                    }
                    _uiState.update { state ->
                        state.copy(
                            isAnalyzingFft = false,
                            fftProgress = 1f,
                            fftResult = result,
                            evmParams = state.evmParams.copy(
                                lowHz = sugLow,
                                highHz = sugHigh
                            ).clampedToVideoFps(clip.detectedFps)
                        )
                    }
                    runDiagnosticsForCurrentResult()
                } else {
                    _uiState.update {
                        it.copy(
                            isAnalyzingFft = false,
                            statusMessage = "Clip too short for FFT (need at least 16 frames)"
                        )
                    }
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isAnalyzingFft = false,
                        statusMessage = "FFT analysis failed: ${err.message}"
                    )
                }
            }
        }
    }

    private fun runDiagnosticsForCurrentResult() {
        val snap = _uiState.value
        val fft = snap.fftResult ?: return
        val clip = snap.activeClip ?: return

        diagJob?.cancel()
        diagJob = viewModelScope.launch {
            _uiState.update { it.copy(isRunningDiagnostics = true) }
            val insight = diagnosticsEngine.analyze(
                fft = fft,
                params = snap.evmParams,
                analysisMode = snap.analysisMode,
                heatmap = snap.heatmapResult,
                firstFrameBitmap = clip.firstFrameBitmap,
                roi = snap.roiSelection
            )
            _uiState.update { cur ->
                cur.copy(
                    isRunningDiagnostics = false,
                    diagnosticInsight = insight,
                    statusMessage = insight.headline
                )
            }
        }
    }

    fun downloadGeminiNanoModel() {
        viewModelScope.launch {
            diagnosticsEngine.downloadGeminiNano().collect { status ->
                _uiState.update { it.copy(geminiNanoStatus = status) }
                if (status == GeminiNanoStatus.AVAILABLE && _uiState.value.fftResult != null) {
                    runDiagnosticsForCurrentResult()
                }
            }
        }
    }

    fun excludeFlickerAndLockCleanBand() {
        val insight = _uiState.value.diagnosticInsight ?: return
        val cleanBand = insight.suggestedCleanBandHz ?: return
        val fps = _uiState.value.activeClip?.detectedFps ?: 30f
        _uiState.update { state ->
            state.copy(
                evmParams = state.evmParams.copy(
                    lowHz = cleanBand.first,
                    highHz = cleanBand.second
                ).clampedToVideoFps(fps),
                statusMessage = "Excluded lighting flicker • Locked ${"%.1f".format(cleanBand.first)}–${"%.1f".format(cleanBand.second)} Hz"
            )
        }
    }

    fun lockBandAroundDominantPeak() {
        val fft = _uiState.value.fftResult ?: return
        lockBandAroundFrequency(fft.dominantFrequencyHz)
    }

    fun lockBandAroundFrequency(centerHz: Float) {
        val state = _uiState.value
        val fft = state.fftResult ?: return
        val fps = state.activeClip?.detectedFps ?: fft.sampleRateFps
        val (low, high) = fft.suggestedBandAround(centerHz)
        _uiState.update {
            it.copy(
                evmParams = it.evmParams.copy(lowHz = low, highHz = high).clampedToVideoFps(fps),
                statusMessage = "Locked bandpass to ${"%.1f".format(low)}–${"%.1f".format(high)} Hz"
            )
        }
    }

    fun updateFrequencyBand(lowHz: Float, highHz: Float) {
        _uiState.update { state ->
            val fps = state.activeClip?.detectedFps ?: state.selectedPreset?.targetFps?.toFloat() ?: 30f
            state.copy(
                evmParams = state.evmParams.copy(lowHz = lowHz, highHz = highHz)
                    .clampedToVideoFps(fps)
            )
        }
    }

    fun updateAlpha(alpha: Float) {
        _uiState.update { state ->
            state.copy(evmParams = state.evmParams.copy(alpha = alpha.coerceIn(10f, 100f)))
        }
    }

    fun updatePyramidLevels(levels: Int) {
        _uiState.update { state ->
            state.copy(evmParams = state.evmParams.copy(pyramidLevels = levels.coerceIn(3, 5)))
        }
    }

    fun updateResolutionMode(mode: ProcessingResolutionMode) {
        _uiState.update { state ->
            val updatedRoi = if (mode == ProcessingResolutionMode.ROI_NATIVE_CROP &&
                state.roiSelection.mode != RoiMode.BOX
            ) {
                state.roiSelection.copy(mode = RoiMode.BOX).normalized()
            } else {
                state.roiSelection
            }
            state.copy(
                evmParams = state.evmParams.copy(resolutionMode = mode),
                roiSelection = updatedRoi
            )
        }
    }

    fun updateDenoiseStrength(strength: DenoiseStrength) {
        _uiState.update { state ->
            state.copy(evmParams = state.evmParams.copy(denoiseStrength = strength))
        }
    }

    fun updateUseVulkan(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(evmParams = state.evmParams.copy(useVulkanCompute = enabled))
        }
    }

    fun updateBakeSlowMo30Fps(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(evmParams = state.evmParams.copy(bakeSlowMo30FpsOnExport = enabled))
        }
    }

    fun startEvmMagnification() {
        val state = _uiState.value
        val clip = state.activeClip ?: run {
            _uiState.update { it.copy(statusMessage = "Select or record a video clip first") }
            return
        }
        val clampedParams = state.evmParams.clampedToVideoFps(clip.detectedFps)

        val request = OneTimeWorkRequestBuilder<EvmProcessingWorker>()
            .setInputData(EvmProcessingWorker.buildInputData(clip, clampedParams, state.roiSelection))
            .addTag(EvmProcessingWorker.UNIQUE_WORK_NAME)
            .build()

        activeWorkId = request.id
        workManager.enqueueUniqueWork(
            EvmProcessingWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )

        _uiState.update {
            it.copy(
                isRenderingEvm = true,
                renderProgressPct = 0,
                renderProcessedFrames = 0,
                renderTotalFrames = clip.estimatedTrimmedFrames,
                renderThroughputFps = 0f,
                renderActiveBackend = if (clampedParams.useVulkanCompute) "Vulkan Compute" else "OpenCV C++20"
            )
        }

        workObserverJob?.cancel()
        workObserverJob = viewModelScope.launch {
            workManager.getWorkInfoByIdFlow(request.id).collect { info ->
                if (info == null) return@collect
                when (info.state) {
                    WorkInfo.State.ENQUEUED,
                    WorkInfo.State.BLOCKED,
                    WorkInfo.State.RUNNING -> {
                        val p = info.progress
                        _uiState.update { cur ->
                            cur.copy(
                                isRenderingEvm = true,
                                renderProgressPct = p.getInt(EvmProcessingWorker.KEY_PROGRESS_PCT, cur.renderProgressPct),
                                renderProcessedFrames = p.getInt(EvmProcessingWorker.KEY_PROCESSED_FRAMES, cur.renderProcessedFrames),
                                renderTotalFrames = p.getInt(EvmProcessingWorker.KEY_TOTAL_FRAMES, cur.renderTotalFrames),
                                renderThroughputFps = p.getFloat(EvmProcessingWorker.KEY_THROUGHPUT_FPS, cur.renderThroughputFps),
                                renderActiveBackend = p.getString(EvmProcessingWorker.KEY_ACTIVE_BACKEND) ?: cur.renderActiveBackend
                            )
                        }
                    }

                    WorkInfo.State.SUCCEEDED -> {
                        val out = info.outputData
                        val outPath = out.getString(EvmProcessingWorker.KEY_OUTPUT_FILE_PATH).orEmpty()
                        val renderResult = EvmRenderOutput(
                            outputFilePath = outPath,
                            sourceFilePathOrUri = clip.localFilePath ?: clip.uri.toString(),
                            width = out.getInt(EvmProcessingWorker.KEY_OUT_WIDTH, clip.uprightWidth),
                            height = out.getInt(EvmProcessingWorker.KEY_OUT_HEIGHT, clip.uprightHeight),
                            encodedFps = out.getFloat(EvmProcessingWorker.KEY_ENCODED_FPS, clip.detectedFps),
                            processedFrames = out.getInt(EvmProcessingWorker.KEY_PROCESSED_FRAMES, 0),
                            elapsedMs = out.getLong(EvmProcessingWorker.KEY_ELAPSED_MS, 0L),
                            backendUsed = out.getString(EvmProcessingWorker.KEY_ACTIVE_BACKEND) ?: "OpenCV C++20",
                            paramsUsed = clampedParams,
                            roiUsed = state.roiSelection
                        )
                        _uiState.update { cur ->
                            cur.copy(
                                isRenderingEvm = false,
                                renderProgressPct = 100,
                                latestRenderOutput = renderResult,
                                activeTab = MmaWorkflowTab.COMPARE,
                                statusMessage = "Magnified ${renderResult.processedFrames} frames in ${"%.1f".format(renderResult.elapsedMs / 1000f)}s (${renderResult.backendUsed})"
                            )
                        }
                    }

                    WorkInfo.State.CANCELLED -> {
                        _uiState.update { cur ->
                            cur.copy(
                                isRenderingEvm = false,
                                statusMessage = "Motion magnification cancelled"
                            )
                        }
                    }

                    WorkInfo.State.FAILED -> {
                        val err = info.outputData.getString(EvmProcessingWorker.KEY_ERROR_MSG)
                            ?: "EVM magnification failed"
                        _uiState.update { cur ->
                            cur.copy(
                                isRenderingEvm = false,
                                statusMessage = err
                            )
                        }
                    }
                }
            }
        }
    }

    fun cancelEvmMagnification() {
        val id = activeWorkId
        if (id != null) {
            workManager.cancelWorkById(id)
        } else {
            workManager.cancelUniqueWork(EvmProcessingWorker.UNIQUE_WORK_NAME)
        }
    }

    fun exportMagnifiedMp4() {
        val render = _uiState.value.latestRenderOutput ?: return
        val bake30 = _uiState.value.evmParams.bakeSlowMo30FpsOnExport && render.encodedFps > 35f
        viewModelScope.launch {
            runCatching {
                ExportManager.exportMagnifiedMp4ToGallery(
                    context = appContext,
                    sourceMp4File = File(render.outputFilePath),
                    bakeSlowMotion30Fps = bake30
                )
            }.onSuccess {
                val modeTag = if (bake30) "30 fps Slow-Mo MP4" else "${render.encodedFps.toInt()} fps Native MP4"
                _uiState.update {
                    it.copy(statusMessage = "Saved $modeTag to Movies/MotionAmplification")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusMessage = "MP4 export failed: ${err.message}")
                }
            }
        }
    }

    fun exportSpectrumCsv() {
        val state = _uiState.value
        val fft = state.fftResult ?: run {
            _uiState.update { it.copy(statusMessage = "Run FFT frequency analysis first to export CSV") }
            return
        }
        val deviceLabel = state.deviceCapability?.deviceLabel ?: "Android"
        viewModelScope.launch {
            runCatching {
                ExportManager.exportSpectrumCsv(appContext, fft, deviceLabel)
            }.onSuccess {
                _uiState.update {
                    it.copy(statusMessage = "Saved Hz Spectrum CSV to Downloads/MotionAmplification")
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = "CSV export failed: ${err.message}") }
            }
        }
    }

    fun exportSpectrumPng() {
        val state = _uiState.value
        val fft = state.fftResult ?: run {
            _uiState.update { it.copy(statusMessage = "Run FFT frequency analysis first to export PNG") }
            return
        }
        val deviceLabel = state.deviceCapability?.deviceLabel ?: "Android"
        viewModelScope.launch {
            runCatching {
                ExportManager.exportSpectrumPngSnapshot(
                    context = appContext,
                    fft = fft,
                    params = state.evmParams,
                    clipTitle = state.activeClip?.displayName ?: "MotionClip",
                    deviceLabel = deviceLabel
                )
            }.onSuccess {
                _uiState.update {
                    it.copy(statusMessage = "Saved Spectrum PNG Card to Pictures/MotionAmplification")
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = "PNG export failed: ${err.message}") }
            }
        }
    }

    fun buildShareMp4Intent(): Intent? {
        val render = _uiState.value.latestRenderOutput ?: return null
        val file = File(render.outputFilePath)
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    override fun onCleared() {
        super.onCleared()
        cameraController.release()
        diagnosticsEngine.close()
    }
}
