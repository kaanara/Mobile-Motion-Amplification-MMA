package com.mma.motionamp.ui.analyze

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FilterAltOff
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.motionamp.domain.model.AnalysisPresetMode
import com.mma.motionamp.domain.model.DenoiseStrength
import com.mma.motionamp.domain.model.DeviceCapabilityProfile
import com.mma.motionamp.domain.model.DiagnosticInsight
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.GeminiNanoStatus
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.processing.MediaCodecEvmPipeline
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CrimsonRec
import com.mma.motionamp.ui.theme.CyanContainer
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.EmeraldLock
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface1
import com.mma.motionamp.ui.theme.Surface2
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Analyze workspace: Analysis Mode (Mechanical / Bio Pulse / Breathing), Auto-Vibration Heatmap,
 * Precision ROI, FFT Spectrum, AI & Flicker Diagnostics, and Denoise + EVM tuning.
 */
@Composable
fun EvmParamsAndAnalyzeScreen(
    clip: VideoClipMeta?,
    analysisMode: AnalysisPresetMode,
    roiSelection: RoiSelection,
    isDetectingBioRoi: Boolean,
    heatmapResult: VibrationHeatmapResult?,
    showHeatmapOverlay: Boolean,
    isScanningHeatmap: Boolean,
    heatmapProgress: Float,
    fftResult: FftResult?,
    isAnalyzingFft: Boolean,
    fftProgress: Float,
    diagnosticInsight: DiagnosticInsight?,
    isRunningDiagnostics: Boolean,
    geminiNanoStatus: GeminiNanoStatus,
    evmParams: EvmParams,
    deviceCapability: DeviceCapabilityProfile?,
    detectedVulkanGpu: String,
    isRendering: Boolean,
    renderProgressPct: Int,
    renderProcessedFrames: Int,
    renderTotalFrames: Int,
    renderThroughputFps: Float,
    renderBackend: String,
    onPickGalleryVideo: (android.net.Uri) -> Unit,
    onSwitchToCapture: () -> Unit,
    onSelectAnalysisMode: (AnalysisPresetMode) -> Unit,
    onUpdateTrim: (Long, Long) -> Unit,
    onUpdateRoiMode: (RoiMode) -> Unit,
    onUpdateRoi: (RoiSelection) -> Unit,
    onScanHeatmap: () -> Unit,
    onToggleHeatmap: (Boolean) -> Unit,
    onRunFft: () -> Unit,
    onLockBandToPeak: () -> Unit,
    onLockBandToFrequency: (Float) -> Unit,
    onExcludeFlicker: () -> Unit,
    onDownloadGeminiNano: () -> Unit,
    onUpdateBand: (Float, Float) -> Unit,
    onUpdateAlpha: (Float) -> Unit,
    onUpdateLevels: (Int) -> Unit,
    onUpdateResolutionMode: (ProcessingResolutionMode) -> Unit,
    onUpdateDenoiseStrength: (DenoiseStrength) -> Unit,
    onUpdateUseVulkan: (Boolean) -> Unit,
    onStartRender: () -> Unit,
    onCancelRender: () -> Unit
) {
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onPickGalleryVideo(uri)
    }

    if (clip == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier.size(68.dp),
                shape = CircleShape,
                color = CyanContainer,
                border = BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.45f))
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = CyanPrimary,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = "No Video Loaded Yet",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Capture a 3–5 s clip or import any video from your Gallery to run Auto-Vibration Heatmap, contactless Pulse/Breathing detection, and AI Diagnostics.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onSwitchToCapture, shape = RoundedCornerShape(12.dp)) {
                    Text("Open Capture", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = {
                        picker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import Video")
                }
            }
        }
        return
    }

    val nyquistMax = max(1.5f, clip.nyquistHz - 0.5f)
    val targetDims = remember(clip, evmParams.resolutionMode, roiSelection) {
        MediaCodecEvmPipeline.resolveTargetDimensions(
            uprightWidth = clip.uprightWidth,
            uprightHeight = clip.uprightHeight,
            mode = evmParams.resolutionMode,
            roi = roiSelection
        )
    }

    var isDraggingRoi by remember { mutableStateOf(false) }
    var lowText by remember(evmParams.lowHz) { mutableStateOf("%.1f".format(evmParams.lowHz)) }
    var highText by remember(evmParams.highHz) { mutableStateOf("%.1f".format(evmParams.highHz)) }
    LaunchedEffect(evmParams.lowHz, evmParams.highHz) {
        lowText = "%.1f".format(evmParams.lowHz)
        highText = "%.1f".format(evmParams.highHz)
    }

    val ramWarning = deviceCapability != null &&
        (deviceCapability.isLowRamDevice || deviceCapability.totalRamGb < 6.0f) &&
        evmParams.resolutionMode != ProcessingResolutionMode.FAST_720P

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState(), enabled = !isDraggingRoi)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Analysis Mode Segmented Selector (Mechanical / Bio Pulse / Breathing)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = Surface1,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, SubtleBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AnalysisPresetMode.entries.forEach { mode ->
                        val active = analysisMode == mode
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = !isRendering) { onSelectAnalysisMode(mode) },
                            color = if (active) CyanContainer else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            border = if (active) BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.65f)) else null
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (mode != AnalysisPresetMode.MECHANICAL) {
                                    Icon(
                                        imageVector = Icons.Default.Favorite,
                                        contentDescription = null,
                                        tint = if (active) AmberPeak else MutedText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(
                                    text = mode.label,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) CyanPrimary else MutedText,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // Clip Metadata, Trim Slider & Precision ROI + Heatmap Canvas Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Surface1),
                border = BorderStroke(1.dp, SubtleBorder)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${clip.lensTag} • ${clip.uprightWidth}×${clip.uprightHeight}",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = CyanPrimary
                            )
                            Text(
                                text = "${clip.detectedFps.roundToInt()} fps • Nyquist ≤ ${"%.1f".format(clip.nyquistHz)} Hz",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AmberPeak
                            )
                        }
                        if (isDetectingBioRoi) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(end = 8.dp)
                                    .size(20.dp),
                                color = CyanPrimary,
                                strokeWidth = 2.dp
                            )
                        }
                        OutlinedButton(
                            enabled = !isRendering,
                            onClick = {
                                picker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                )
                            },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Change", fontSize = 12.sp)
                        }
                    }

                    if (clip.durationMs > 500L) {
                        val durSec = clip.durationMs / 1000f
                        val trimStartSec = clip.trimStartMs / 1000f
                        val trimEndSec = clip.trimEndMs / 1000f
                        Column {
                            Text(
                                text = "Trim: ${"%.2f".format(trimStartSec)}s – ${"%.2f".format(trimEndSec)}s  (${"%.2f".format(clip.trimmedDurationMs / 1000f)}s • ~${clip.estimatedTrimmedFrames} frames)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MutedText
                            )
                            RangeSlider(
                                value = trimStartSec..trimEndSec,
                                onValueChange = { range ->
                                    if (!isRendering) {
                                        onUpdateTrim(
                                            (range.start * 1000f).toLong(),
                                            (range.endInclusive * 1000f).toLong()
                                        )
                                    }
                                },
                                valueRange = 0f..max(0.5f, durSec)
                            )
                        }
                    }

                    PrecisionRoiCanvas(
                        firstFrameBitmap = clip.firstFrameBitmap,
                        uprightWidth = clip.uprightWidth,
                        uprightHeight = clip.uprightHeight,
                        roiSelection = roiSelection,
                        heatmapResult = heatmapResult,
                        showHeatmapOverlay = showHeatmapOverlay,
                        isScanningHeatmap = isScanningHeatmap,
                        heatmapProgress = heatmapProgress,
                        onRoiModeChange = onUpdateRoiMode,
                        onRoiChange = onUpdateRoi,
                        onScanHeatmap = onScanHeatmap,
                        onToggleHeatmap = onToggleHeatmap,
                        onDragActiveChange = { isDraggingRoi = it }
                    )
                }
            }

            // FFT Spectrum Analyzer Card
            SpectrumChartCard(
                fftResult = fftResult,
                isAnalyzing = isAnalyzingFft,
                analyzeProgress = fftProgress,
                selectedLowHz = evmParams.lowHz,
                selectedHighHz = evmParams.highHz,
                nyquistHz = clip.nyquistHz,
                onRunFft = onRunFft,
                onLockBandToPeak = onLockBandToPeak,
                onSelectHarmonic = onLockBandToFrequency
            )

            // AI Vibration Diagnostics & Flicker Guard Card
            if (diagnosticInsight != null || isRunningDiagnostics) {
                AiDiagnosticsCard(
                    insight = diagnosticInsight,
                    isRunning = isRunningDiagnostics,
                    geminiNanoStatus = geminiNanoStatus,
                    onExcludeFlicker = onExcludeFlicker,
                    onDownloadGeminiNano = onDownloadGeminiNano
                )
            }

            // EVM Tuning & Denoising Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Surface1),
                border = BorderStroke(1.dp, SubtleBorder)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Magnification & Denoise Parameters",
                        style = MaterialTheme.typography.titleSmall
                    )

                    // 1. Temporal Passband
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Temporal Passband", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${"%.2f".format(evmParams.lowHz)}–${"%.2f".format(evmParams.highHz)} Hz",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = CyanPrimary
                            )
                        }
                        RangeSlider(
                            value = evmParams.lowHz.coerceIn(0.15f, nyquistMax)..evmParams.highHz.coerceIn(0.4f, nyquistMax),
                            onValueChange = { range ->
                                if (!isRendering) onUpdateBand(range.start, range.endInclusive)
                            },
                            valueRange = 0.15f..nyquistMax
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = lowText,
                                onValueChange = { txt ->
                                    lowText = txt
                                    txt.toFloatOrNull()?.let { v -> onUpdateBand(v, evmParams.highHz) }
                                },
                                label = { Text("Low Hz") },
                                singleLine = true,
                                enabled = !isRendering,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = highText,
                                onValueChange = { txt ->
                                    highText = txt
                                    txt.toFloatOrNull()?.let { v -> onUpdateBand(evmParams.lowHz, v) }
                                },
                                label = { Text("High Hz (≤${nyquistMax.toInt()})") },
                                singleLine = true,
                                enabled = !isRendering,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f))

                    // 2. Denoise Strength Selector (Off / Balanced / Strong)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CleaningServices,
                                contentDescription = null,
                                tint = EmeraldLock,
                                modifier = Modifier.size(16.dp)
                            )
                            Text("Spatial-Temporal Denoiser", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DenoiseStrength.entries.forEach { strength ->
                                val selected = evmParams.denoiseStrength == strength
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !isRendering) { onUpdateDenoiseStrength(strength) },
                                    color = if (selected) CyanContainer else Surface2,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) CyanPrimary else SubtleBorder
                                    )
                                ) {
                                    Column(modifier = Modifier.padding(9.dp)) {
                                        Text(
                                            text = strength.label,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            color = if (selected) CyanPrimary else Color.White
                                        )
                                        Text(
                                            text = strength.subtitle,
                                            fontSize = 10.sp,
                                            color = MutedText
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f))

                    // 3. Amplification Alpha
                    val alphaLabel = when {
                        evmParams.alpha < 30f -> "Subtle"
                        evmParams.alpha < 65f -> "Balanced"
                        else -> "Strong"
                    }
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Amplification Gain (α)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${evmParams.alpha.roundToInt()}× • $alphaLabel",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = AmberPeak
                            )
                        }
                        Slider(
                            value = evmParams.alpha,
                            onValueChange = { if (!isRendering) onUpdateAlpha(it) },
                            valueRange = 10f..100f
                        )
                    }

                    // 4. Pyramid Levels
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Laplacian Pyramid Levels", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(3 to "3 Fine", 4 to "4 Balanced", 5 to "5 Broad").forEach { (lvl, lbl) ->
                                FilterChip(
                                    selected = evmParams.pyramidLevels == lvl,
                                    onClick = { if (!isRendering) onUpdateLevels(lvl) },
                                    label = { Text(lbl, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = CyanContainer,
                                        selectedLabelColor = CyanPrimary
                                    )
                                )
                            }
                        }
                    }

                    // 5. Resolution Mode
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Output Resolution", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${targetDims.outWidth}×${targetDims.outHeight}",
                                style = MaterialTheme.typography.labelMedium,
                                color = CyanPrimary
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProcessingResolutionMode.entries.forEach { mode ->
                                val selected = evmParams.resolutionMode == mode
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !isRendering) { onUpdateResolutionMode(mode) },
                                    color = if (selected) CyanContainer else Surface2,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) CyanPrimary else SubtleBorder
                                    )
                                ) {
                                    Column(modifier = Modifier.padding(9.dp)) {
                                        Text(
                                            text = mode.label,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            color = if (selected) CyanPrimary else Color.White
                                        )
                                        Text(
                                            text = mode.subtitle,
                                            fontSize = 10.sp,
                                            color = MutedText
                                        )
                                    }
                                }
                            }
                        }

                        if (ramWarning) {
                            Surface(
                                color = AmberPeak.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, AmberPeak.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = AmberPeak,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "Higher memory use on ${"%.1f".format(deviceCapability?.totalRamGb ?: 0f)} GB RAM; 720p Fast is recommended if rendering slows down.",
                                        fontSize = 11.sp,
                                        color = Color.White.copy(alpha = 0.9f)
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f))

                    // 6. Vulkan GPU Compute Acceleration Toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = if (evmParams.useVulkanCompute && detectedVulkanGpu.isNotBlank()) {
                                    Icons.Default.Bolt
                                } else {
                                    Icons.Default.Memory
                                },
                                contentDescription = null,
                                tint = if (evmParams.useVulkanCompute && detectedVulkanGpu.isNotBlank()) {
                                    EmeraldLock
                                } else {
                                    CyanPrimary
                                }
                            )
                            Column {
                                Text(
                                    text = "Vulkan GPU Compute Acceleration",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = if (detectedVulkanGpu.isNotBlank()) {
                                        "$detectedVulkanGpu • Auto-fallback to OpenCV CPU"
                                    } else {
                                        "No hardware Vulkan GPU • Using OpenCV C++20 CPU"
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        Switch(
                            checked = evmParams.useVulkanCompute,
                            enabled = !isRendering && detectedVulkanGpu.isNotBlank(),
                            onCheckedChange = { if (!isRendering) onUpdateUseVulkan(it) }
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }

        // Sticky Bottom Action / Progress Bar
        Surface(
            color = Surface1,
            tonalElevation = 0.dp
        ) {
            Column {
                HorizontalDivider(color = SubtleBorder)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    if (isRendering) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Magnifying Motion • $renderProgressPct%",
                                        fontWeight = FontWeight.Bold,
                                        color = CyanPrimary,
                                        fontSize = 14.sp
                                    )
                                    Text(
                                        text = "$renderProcessedFrames/$renderTotalFrames frames • ${"%.1f".format(renderThroughputFps)} fps • $renderBackend",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        maxLines = 1
                                    )
                                }
                                Button(
                                    onClick = onCancelRender,
                                    colors = ButtonDefaults.buttonColors(containerColor = CrimsonRec),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Default.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Cancel", fontWeight = FontWeight.Bold)
                                }
                            }
                            LinearProgressIndicator(
                                progress = { (renderProgressPct / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = CyanPrimary,
                                trackColor = Surface2
                            )
                        }
                    } else {
                        Button(
                            onClick = onStartRender,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Magnify Motion  (α=${evmParams.alpha.roundToInt()}× • Denoise ${evmParams.denoiseStrength.label})",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = "${targetDims.outWidth}×${targetDims.outHeight} • ~${clip.estimatedTrimmedFrames} frames • ${"%.1f".format(evmParams.lowHz)}–${"%.1f".format(evmParams.highHz)} Hz",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiDiagnosticsCard(
    insight: DiagnosticInsight?,
    isRunning: Boolean,
    geminiNanoStatus: GeminiNanoStatus,
    onExcludeFlicker: () -> Unit,
    onDownloadGeminiNano: () -> Unit
) {
    val hasFlicker = insight?.flickerSuspectedHz != null
    val borderColor = if (hasFlicker) AmberPeak.copy(alpha = 0.65f) else CyanPrimary.copy(alpha = 0.45f)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Surface1),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = if (hasFlicker) AmberPeak else CyanPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "AI Signal Diagnostics",
                        style = MaterialTheme.typography.titleSmall
                    )
                }

                val engineLabel = when {
                    insight?.poweredByNano == true -> "Gemini Nano"
                    else -> geminiNanoStatus.label
                }
                Surface(
                    color = if (insight?.poweredByNano == true) {
                        EmeraldLock.copy(alpha = 0.16f)
                    } else {
                        Surface2
                    },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(
                        1.dp,
                        if (insight?.poweredByNano == true) EmeraldLock.copy(alpha = 0.6f) else SubtleBorder
                    )
                ) {
                    Text(
                        text = engineLabel,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (insight?.poweredByNano == true) EmeraldLock else MutedText,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            if (isRunning) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = CyanPrimary)
                    Text("Interpreting spectrum & flicker harmonics...", style = MaterialTheme.typography.bodySmall)
                }
            } else if (insight != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = insight.headline,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 15.sp,
                        color = if (hasFlicker) AmberPeak else Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    if (insight.bioMetricReadout != null) {
                        Surface(
                            color = EmeraldLock.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, EmeraldLock.copy(alpha = 0.7f))
                        ) {
                            Text(
                                text = insight.bioMetricReadout,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                color = EmeraldLock,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                Text(text = insight.summary, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "Tip: ${insight.recommendation}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CyanPrimary.copy(alpha = 0.92f)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasFlicker && insight.suggestedCleanBandHz != null) {
                        OutlinedButton(
                            onClick = onExcludeFlicker,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.FilterAltOff, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = "Exclude Flicker (${"%.1f".format(insight.suggestedCleanBandHz.first)}–${"%.1f".format(insight.suggestedCleanBandHz.second)} Hz)",
                                fontSize = 11.sp
                            )
                        }
                    }
                    if (geminiNanoStatus == GeminiNanoStatus.DOWNLOADABLE) {
                        OutlinedButton(
                            onClick = onDownloadGeminiNano,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Enable Gemini Nano", fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}
