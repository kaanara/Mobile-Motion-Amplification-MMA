package com.mma.motionamp.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mma.motionamp.R
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.domain.model.DeviceCapabilityProfile
import com.mma.motionamp.domain.model.SuitabilityTier
import com.mma.motionamp.ui.analyze.EvmParamsAndAnalyzeScreen
import com.mma.motionamp.ui.capture.ProCaptureScreen
import com.mma.motionamp.ui.compare.ComparisonPlayerScreen
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CyanContainer
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.EmeraldLock
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface1
import com.mma.motionamp.ui.theme.Surface2
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MmaAppRoot(
    displayRefreshHz: Float = 60f,
    vm: MmaViewModel = viewModel()
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val privacyPolicyUrl = stringResource(R.string.privacy_policy_url)
    var showCapabilitiesDialog by remember { mutableStateOf(false) }
    var showPrivacyDialog by remember { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* non-blocking: render proceeds regardless */ }

    LaunchedEffect(displayRefreshHz) {
        vm.initCapabilities(displayRefreshHz)
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            vm.clearStatusMessage()
        }
    }

    val capability = state.deviceCapability

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(
                                modifier = Modifier.size(34.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = CyanContainer,
                                border = BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.45f))
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.GraphicEq,
                                        contentDescription = null,
                                        tint = CyanPrimary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f, fill = false)) {
                                Text(
                                    text = "Motion Amplifier",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 16.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = capability?.let {
                                        "${it.deviceLabel} • ${it.shortHardwareSummary}"
                                    } ?: "Probing hardware capabilities...",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = CyanPrimary.copy(alpha = 0.9f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    },
                    actions = {
                        if (capability != null) {
                            SuitabilityTierPill(
                                tier = capability.tier,
                                onClick = { showCapabilitiesDialog = true },
                                modifier = Modifier.padding(end = 2.dp)
                            )
                        }
                        IconButton(onClick = { showPrivacyDialog = true }) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "Privacy Policy & Disclosures",
                                tint = MutedText,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
                HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f), thickness = 1.dp)
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column {
                HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f), thickness = 1.dp)
                NavigationBar(
                    containerColor = Surface1,
                    tonalElevation = 0.dp
                ) {
                    MmaWorkflowTab.entries.forEach { tab ->
                        val selected = state.activeTab == tab
                        val showDot = (tab == MmaWorkflowTab.ANALYZE && state.activeClip != null && !selected) ||
                            (tab == MmaWorkflowTab.COMPARE && state.latestRenderOutput != null && !selected)
                        val icon = when (tab) {
                            MmaWorkflowTab.CAPTURE -> Icons.Default.CameraAlt
                            MmaWorkflowTab.ANALYZE -> Icons.Default.GraphicEq
                            MmaWorkflowTab.COMPARE -> Icons.Default.Compare
                        }
                        NavigationBarItem(
                            selected = selected,
                            onClick = { vm.selectTab(tab) },
                            icon = {
                                Box {
                                    Icon(icon, contentDescription = tab.title)
                                    if (showDot) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .offset(x = 3.dp, y = (-2).dp)
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (tab == MmaWorkflowTab.COMPARE) EmeraldLock else AmberPeak
                                                )
                                        )
                                    }
                                }
                            },
                            label = {
                                Text(
                                    text = tab.title,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 11.sp
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = CyanPrimary,
                                selectedTextColor = CyanPrimary,
                                indicatorColor = CyanContainer,
                                unselectedIconColor = MutedText,
                                unselectedTextColor = MutedText
                            )
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (state.activeTab) {
                MmaWorkflowTab.CAPTURE -> {
                    ProCaptureScreen(
                        cameraController = vm.cameraController,
                        availableLenses = state.availableLenses,
                        selectedLens = state.selectedResolvedLens,
                        selectedPreset = state.selectedPreset,
                        capabilitiesLoaded = state.capabilitiesLoaded,
                        autoStopSeconds = state.autoStopSeconds,
                        onSelectLens = vm::selectLens,
                        onSelectPreset = vm::selectPreset,
                        onSelectAutoStopSeconds = vm::selectAutoStopSeconds,
                        onClipRecorded = vm::onCameraClipRecorded,
                        onPickGalleryUri = vm::onGalleryVideoPicked,
                        onErrorMessage = vm::postStatusMessage
                    )
                }

                MmaWorkflowTab.ANALYZE -> {
                    EvmParamsAndAnalyzeScreen(
                        clip = state.activeClip,
                        analysisMode = state.analysisMode,
                        roiSelection = state.roiSelection,
                        isDetectingBioRoi = state.isDetectingBioRoi,
                        heatmapResult = state.heatmapResult,
                        showHeatmapOverlay = state.showHeatmapOverlay,
                        isScanningHeatmap = state.isScanningHeatmap,
                        heatmapProgress = state.heatmapProgress,
                        fftResult = state.fftResult,
                        isAnalyzingFft = state.isAnalyzingFft,
                        fftProgress = state.fftProgress,
                        diagnosticInsight = state.diagnosticInsight,
                        isRunningDiagnostics = state.isRunningDiagnostics,
                        geminiNanoStatus = state.geminiNanoStatus,
                        evmParams = state.evmParams,
                        deviceCapability = capability,
                        detectedVulkanGpu = state.detectedVulkanGpu,
                        isRendering = state.isRenderingEvm,
                        renderProgressPct = state.renderProgressPct,
                        renderProcessedFrames = state.renderProcessedFrames,
                        renderTotalFrames = state.renderTotalFrames,
                        renderThroughputFps = state.renderThroughputFps,
                        renderBackend = state.renderActiveBackend,
                        onPickGalleryVideo = vm::onGalleryVideoPicked,
                        onSwitchToCapture = { vm.selectTab(MmaWorkflowTab.CAPTURE) },
                        onSelectAnalysisMode = vm::selectAnalysisMode,
                        onUpdateTrim = vm::updateTrimRange,
                        onUpdateRoiMode = vm::updateRoiMode,
                        onUpdateRoi = vm::updateRoiSelection,
                        onScanHeatmap = vm::scanVibrationHeatmap,
                        onToggleHeatmap = vm::toggleHeatmapOverlay,
                        onRunFft = vm::runRoiFftAnalysis,
                        onLockBandToPeak = vm::lockBandAroundDominantPeak,
                        onLockBandToFrequency = vm::lockBandAroundFrequency,
                        onExcludeFlicker = vm::excludeFlickerAndLockCleanBand,
                        onDownloadGeminiNano = vm::downloadGeminiNanoModel,
                        onUpdateBand = vm::updateFrequencyBand,
                        onUpdateAlpha = vm::updateAlpha,
                        onUpdateLevels = vm::updatePyramidLevels,
                        onUpdateResolutionMode = vm::updateResolutionMode,
                        onUpdateDenoiseStrength = vm::updateDenoiseStrength,
                        onUpdateUseVulkan = vm::updateUseVulkan,
                        onStartRender = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            vm.startEvmMagnification()
                        },
                        onCancelRender = vm::cancelEvmMagnification
                    )
                }

                MmaWorkflowTab.COMPARE -> {
                    ComparisonPlayerScreen(
                        sourceClip = state.activeClip,
                        renderOutput = state.latestRenderOutput,
                        displayRefreshHz = state.displayRefreshHz,
                        hasFftResult = state.fftResult != null,
                        bakeSlowMo30Fps = state.evmParams.bakeSlowMo30FpsOnExport,
                        onToggleBakeSlowMo30Fps = vm::updateBakeSlowMo30Fps,
                        onExportMp4 = vm::exportMagnifiedMp4,
                        onShareMp4 = {
                            vm.buildShareMp4Intent()?.let { intent ->
                                context.startActivity(Intent.createChooser(intent, "Share Magnified MP4"))
                            }
                        },
                        onExportCsv = vm::exportSpectrumCsv,
                        onExportPng = vm::exportSpectrumPng,
                        onGoToAnalyze = { vm.selectTab(MmaWorkflowTab.ANALYZE) }
                    )
                }
            }
        }
    }

    if (showCapabilitiesDialog && capability != null) {
        DeviceCapabilitiesDialog(
            profile = capability,
            lenses = state.availableLenses,
            onOpenPrivacyPolicy = {
                showCapabilitiesDialog = false
                showPrivacyDialog = true
            },
            onDismiss = { showCapabilitiesDialog = false }
        )
    }

    if (showPrivacyDialog) {
        PrivacyPolicyDialog(
            privacyUrl = privacyPolicyUrl,
            onOpenExternalUrl = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(privacyPolicyUrl))
                runCatching { context.startActivity(intent) }
                    .onFailure {
                        vm.postStatusMessage("No browser found. Policy URL: $privacyPolicyUrl")
                    }
            },
            onDismiss = { showPrivacyDialog = false }
        )
    }
}

@Composable
private fun SuitabilityTierPill(
    tier: SuitabilityTier,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (color, icon) = when (tier) {
        SuitabilityTier.OPTIMAL -> EmeraldLock to Icons.Default.CheckCircle
        SuitabilityTier.COMPATIBLE -> CyanPrimary to Icons.Default.Info
        SuitabilityTier.LIMITED -> AmberPeak to Icons.Default.Warning
    }
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = tier.label,
                color = color,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun DeviceCapabilitiesDialog(
    profile: DeviceCapabilityProfile,
    lenses: List<DeviceCameraLens>,
    onOpenPrivacyPolicy: () -> Unit,
    onDismiss: () -> Unit
) {
    val tierColor = when (profile.tier) {
        SuitabilityTier.OPTIMAL -> EmeraldLock
        SuitabilityTier.COMPATIBLE -> CyanPrimary
        SuitabilityTier.LIMITED -> AmberPeak
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface1,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.Speed, contentDescription = null, tint = tierColor)
                    Text(
                        text = "${profile.tier.label} Compatibility",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 18.sp
                    )
                }
                Text(
                    text = profile.tier.summary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    color = Surface2,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SubtleBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SpecRow("Device", profile.deviceLabel)
                        SpecRow("Chipset", profile.socName)
                        SpecRow("Memory", "${"%.1f".format(profile.totalRamGb)} GB RAM")
                        SpecRow("Android", "API ${profile.androidApiLevel}")
                        SpecRow(
                            "Compute",
                            if (profile.hasVulkanCompute) "Vulkan (${profile.vulkanGpuName})" else "OpenCV C++20 CPU"
                        )
                        SpecRow("Display", "${profile.displayMaxRefreshHz.roundToInt()} Hz peak")
                        SpecRow(
                            "Max Capture",
                            if (profile.maxCaptureFps > 0) {
                                "${profile.maxCaptureFps} fps (≤ ${profile.maxNyquistHz} Hz)"
                            } else {
                                "Gallery import only"
                            }
                        )
                        SpecRow(
                            "Default Profile",
                            "${profile.recommendedResolutionMode.label} • ${profile.recommendedPyramidLevels} levels"
                        )
                    }
                }

                if (lenses.isNotEmpty()) {
                    Text(
                        text = "Detected Rear Lenses (${lenses.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = CyanPrimary
                    )
                    lenses.forEach { lens ->
                        val topPreset = lens.supportedPresets.maxByOrNull { it.targetFps }?.label ?: "Standard"
                        Surface(
                            color = Surface2.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${lens.shortLabel} • ${lens.category.displayName}",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                    Text(
                                        text = lens.sensorSpecBadge,
                                        fontSize = 10.sp,
                                        color = MutedText
                                    )
                                }
                                Text(
                                    text = topPreset,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = EmeraldLock
                                )
                            }
                        }
                    }
                }

                if (profile.advisories.isNotEmpty()) {
                    Text(
                        text = "Notes & Recommendations",
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberPeak
                    )
                    profile.advisories.forEach { note ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Memory,
                                contentDescription = null,
                                tint = AmberPeak,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(14.dp)
                            )
                            Text(text = note, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done", color = CyanPrimary, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onOpenPrivacyPolicy) {
                Text("Privacy Policy", color = MutedText)
            }
        }
    )
}

@Composable
private fun PrivacyPolicyDialog(
    privacyUrl: String,
    onOpenExternalUrl: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface1,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.Info, contentDescription = null, tint = CyanPrimary)
                Column {
                    Text(
                        text = "Privacy Policy & Data Use",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 18.sp
                    )
                    Text(
                        text = "Motion Amplifier • com.mma.motionamp",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MutedText
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    color = Surface2,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SubtleBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Local Video & Signal Processing",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = CyanPrimary
                        )
                        Text(
                            text = "Camera captures and Gallery video clips are decoded, FFT-analyzed, and amplified locally on your device via C++20/OpenCV and Vulkan compute. The developer does not operate accounts or upload your videos to developer servers.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "On-Device AI & Platform Libraries",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = CyanPrimary
                        )
                        Text(
                            text = "ML Kit Face Detection locates forehead/chest ROIs locally with no facial recognition. ML Kit's Play Services / TransportRuntime component may report minimal anonymized technical SDK diagnostics to Google. Optional Gemini Nano notes run locally via Android AICore when supported.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Educational Notice & Contact",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = CyanPrimary
                        )
                        Text(
                            text = "Pulse/breathing readouts are educational motion visualizations only (non-medical). Privacy contact: kaan.ara@diconium.com",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onOpenExternalUrl),
                    color = CyanContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.45f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Public Privacy Policy Webpage",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = CyanPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = privacyUrl,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color.White,
                            textDecoration = TextDecoration.Underline
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onOpenExternalUrl,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CyanPrimary,
                    contentColor = Color(0xFF031018)
                )
            ) {
                Text("Open Webpage", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = MutedText)
            }
        }
    )
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, fontSize = 11.sp, color = MutedText)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
