package com.mma.s25ultra.ui.analyze

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.s25ultra.domain.model.EvmParams
import com.mma.s25ultra.domain.model.FftResult
import com.mma.s25ultra.domain.model.ProcessingResolutionMode
import com.mma.s25ultra.domain.model.RoiMode
import com.mma.s25ultra.domain.model.RoiSelection
import com.mma.s25ultra.domain.model.VideoClipMeta
import com.mma.s25ultra.processing.MediaCodecEvmPipeline
import com.mma.s25ultra.ui.theme.AmberPeak
import com.mma.s25ultra.ui.theme.CrimsonRec
import com.mma.s25ultra.ui.theme.CyanPrimary
import com.mma.s25ultra.ui.theme.EmeraldLock
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Complete S Pen ROI + FFT Analyzer + EVM Parameters & Foreground WorkManager Render UI.
 */
@Composable
fun EvmParamsAndAnalyzeScreen(
    clip: VideoClipMeta?,
    roiSelection: RoiSelection,
    fftResult: FftResult?,
    isAnalyzingFft: Boolean,
    fftProgress: Float,
    evmParams: EvmParams,
    detectedVulkanGpu: String,
    isRendering: Boolean,
    renderProgressPct: Int,
    renderProcessedFrames: Int,
    renderTotalFrames: Int,
    renderThroughputFps: Float,
    renderBackend: String,
    onPickGalleryVideo: (android.net.Uri) -> Unit,
    onSwitchToCapture: () -> Unit,
    onUpdateTrim: (Long, Long) -> Unit,
    onUpdateRoiMode: (RoiMode) -> Unit,
    onUpdateRoi: (RoiSelection) -> Unit,
    onRunFft: () -> Unit,
    onLockBandToPeak: () -> Unit,
    onUpdateBand: (Float, Float) -> Unit,
    onUpdateAlpha: (Float) -> Unit,
    onUpdateLevels: (Int) -> Unit,
    onUpdateResolutionMode: (ProcessingResolutionMode) -> Unit,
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
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "No High-Speed Video Loaded",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Capture a 3–5 s high-speed clip (1080p @ 240 fps or 4K @ 120 fps) or import a video from Gallery to select an S Pen ROI and amplify vibrations.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onSwitchToCapture) {
                    Text("Open Pro Capture")
                }
                OutlinedButton(
                    onClick = {
                        picker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    }
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null)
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

    var lowText by remember(evmParams.lowHz) {
        mutableStateOf("%.1f".format(evmParams.lowHz))
    }
    var highText by remember(evmParams.highHz) {
        mutableStateOf("%.1f".format(evmParams.highHz))
    }
    LaunchedEffect(evmParams.lowHz, evmParams.highHz) {
        lowText = "%.1f".format(evmParams.lowHz)
        highText = "%.1f".format(evmParams.highHz)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Clip Metadata & Trim Slider Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${clip.lensTag} • ${clip.uprightWidth}×${clip.uprightHeight}",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = CyanPrimary
                        )
                        Text(
                            text = "${clip.detectedFps.roundToInt()} fps detected  •  Nyquist Cap: ${"%.1f".format(clip.nyquistHz)} Hz",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = AmberPeak
                        )
                    }
                    OutlinedButton(
                        enabled = !isRendering,
                        onClick = {
                            picker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        }
                    ) {
                        Text("Change", fontSize = 12.sp)
                    }
                }

                if (clip.durationMs > 500L) {
                    val durSec = clip.durationMs / 1000f
                    val trimStartSec = clip.trimStartMs / 1000f
                    val trimEndSec = clip.trimEndMs / 1000f
                    Text(
                        text = "Clip Trim Window: ${"%.2f".format(trimStartSec)}s – ${"%.2f".format(trimEndSec)}s (${"%.2f".format(clip.trimmedDurationMs / 1000f)}s • ~${clip.estimatedTrimmedFrames} frames)",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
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

                // S Pen Precision ROI & 4x Magnified Loupe Canvas
                SPenRoiCanvas(
                    firstFrameBitmap = clip.firstFrameBitmap,
                    uprightWidth = clip.uprightWidth,
                    uprightHeight = clip.uprightHeight,
                    roiSelection = roiSelection,
                    onRoiModeChange = onUpdateRoiMode,
                    onRoiChange = onUpdateRoi
                )
            }
        }

        // FFT Vibration Frequency Analyzer Card
        SpectrumChartCard(
            fftResult = fftResult,
            isAnalyzing = isAnalyzingFft,
            analyzeProgress = fftProgress,
            selectedLowHz = evmParams.lowHz,
            selectedHighHz = evmParams.highHz,
            nyquistHz = clip.nyquistHz,
            onRunFft = onRunFft,
            onLockBandToPeak = onLockBandToPeak
        )

        // EVM Parameters Panel (Bandpass Hz, Alpha, Pyramid Levels, Resolution Mode, Adreno 830 Vulkan)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Eulerian Magnification Parameters",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                // 1. Target Frequency Band (lowHz..highHz) capped at Nyquist (fps / 2)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "2nd-Order IIR Passband",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${"%.1f".format(evmParams.lowHz)} – ${"%.1f".format(evmParams.highHz)} Hz (Max ${"%.1f".format(nyquistMax)} Hz)",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = CyanPrimary
                        )
                    }

                    RangeSlider(
                        value = evmParams.lowHz.coerceIn(0.2f, nyquistMax)..evmParams.highHz.coerceIn(0.5f, nyquistMax),
                        onValueChange = { range ->
                            if (!isRendering) {
                                onUpdateBand(range.start, range.endInclusive)
                            }
                        },
                        valueRange = 0.2f..nyquistMax
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = lowText,
                            onValueChange = { txt ->
                                lowText = txt
                                txt.toFloatOrNull()?.let { v ->
                                    onUpdateBand(v, evmParams.highHz)
                                }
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
                                txt.toFloatOrNull()?.let { v ->
                                    onUpdateBand(evmParams.lowHz, v)
                                }
                            },
                            label = { Text("High Hz (≤${nyquistMax.toInt()})") },
                            singleLine = true,
                            enabled = !isRendering,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // 2. Amplification Factor (alpha: 10..100)
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Amplification Factor (α)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${evmParams.alpha.roundToInt()}×",
                            fontSize = 14.sp,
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

                // 3. Laplacian Pyramid Levels (3..5)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Laplacian Pyramid Levels", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(3, 4, 5).forEach { lvl ->
                            FilterChip(
                                selected = evmParams.pyramidLevels == lvl,
                                onClick = { if (!isRendering) onUpdateLevels(lvl) },
                                label = {
                                    Text(
                                        text = when (lvl) {
                                            3 -> "3 Levels (Fine)"
                                            4 -> "4 Levels (Balanced)"
                                            else -> "5 Levels (Broad)"
                                        },
                                        fontSize = 12.sp
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = CyanPrimary.copy(alpha = 0.22f),
                                    selectedLabelColor = CyanPrimary
                                )
                            )
                        }
                    }
                }

                // 4. Processing Resolution Selector: 720p, 1080p, 4K ROI Crop
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Processing Resolution", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Output: ${targetDims.outWidth}×${targetDims.outHeight}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = CyanPrimary
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ProcessingResolutionMode.entries.forEach { mode ->
                            val selected = evmParams.resolutionMode == mode
                            Card(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(enabled = !isRendering) {
                                        onUpdateResolutionMode(mode)
                                    },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    }
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) CyanPrimary else MaterialTheme.colorScheme.outline
                                )
                            ) {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    Text(
                                        text = mode.label,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        color = if (selected) CyanPrimary else Color.White
                                    )
                                    Text(
                                        text = mode.subtitle,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                // 5. Adreno 830 Vulkan Compute Acceleration Toggle
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = if (evmParams.useVulkanAdreno) {
                                    Icons.Default.Bolt
                                } else {
                                    Icons.Default.Memory
                                },
                                contentDescription = null,
                                tint = if (evmParams.useVulkanAdreno) EmeraldLock else CyanPrimary
                            )
                            Column {
                                Text(
                                    text = "Vulkan 1.3 Compute Shader Path",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = if (detectedVulkanGpu.isNotBlank()) {
                                        "GPU: $detectedVulkanGpu (Wave64 • Auto-fallback to OpenCV NEON)"
                                    } else {
                                        "Vulkan GPU unavailable • Will use multithreaded OpenCV C++20 NEON"
                                    },
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = evmParams.useVulkanAdreno,
                            onCheckedChange = { if (!isRendering) onUpdateUseVulkan(it) }
                        )
                    }
                }
            }
        }

        // Foreground WorkManager Live Render Progress / Launch Card
        if (isRendering) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ),
                border = BorderStroke(1.5.dp, CyanPrimary)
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
                        Column {
                            Text(
                                text = "Magnifying Motion ($renderProgressPct%)",
                                fontWeight = FontWeight.Bold,
                                color = CyanPrimary,
                                fontSize = 15.sp
                            )
                            Text(
                                text = "$renderProcessedFrames / $renderTotalFrames frames • ${"%.1f".format(renderThroughputFps)} fps • $renderBackend",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color.White
                            )
                        }
                        Button(
                            onClick = onCancelRender,
                            colors = ButtonDefaults.buttonColors(containerColor = CrimsonRec)
                        ) {
                            Icon(Icons.Default.Cancel, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Cancel")
                        }
                    }
                    LinearProgressIndicator(
                        progress = { (renderProgressPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp),
                        color = CyanPrimary
                    )
                }
            }
        } else {
            Button(
                onClick = onStartRender,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Run On-Device Motion Magnification (α=${evmParams.alpha.roundToInt()}×)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
