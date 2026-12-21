package com.mma.s25ultra.ui

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mma.s25ultra.ui.analyze.EvmParamsAndAnalyzeScreen
import com.mma.s25ultra.ui.capture.ProCaptureScreen
import com.mma.s25ultra.ui.compare.ComparisonPlayerScreen
import com.mma.s25ultra.ui.theme.CyanPrimary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MmaAppRoot(
    vm: MmaViewModel = viewModel()
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            vm.clearStatusMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "MMA • Galaxy S25 Ultra",
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 17.sp
                        )
                        Text(
                            text = "Eulerian Video Magnification • Snapdragon 8 Elite",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = CyanPrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                NavigationBarItem(
                    selected = state.activeTab == MmaWorkflowTab.CAPTURE,
                    onClick = { vm.selectTab(MmaWorkflowTab.CAPTURE) },
                    icon = { Icon(Icons.Default.CameraAlt, contentDescription = null) },
                    label = { Text(MmaWorkflowTab.CAPTURE.title) }
                )
                NavigationBarItem(
                    selected = state.activeTab == MmaWorkflowTab.ANALYZE,
                    onClick = { vm.selectTab(MmaWorkflowTab.ANALYZE) },
                    icon = { Icon(Icons.Default.GraphicEq, contentDescription = null) },
                    label = { Text(MmaWorkflowTab.ANALYZE.title) }
                )
                NavigationBarItem(
                    selected = state.activeTab == MmaWorkflowTab.COMPARE,
                    onClick = { vm.selectTab(MmaWorkflowTab.COMPARE) },
                    icon = { Icon(Icons.Default.Compare, contentDescription = null) },
                    label = { Text(MmaWorkflowTab.COMPARE.title) }
                )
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
                        selectedLensRole = state.selectedLensRole,
                        resolvedLens = state.selectedResolvedLens,
                        selectedPreset = state.selectedPreset,
                        autoStopSeconds = state.autoStopSeconds,
                        onSelectLens = vm::selectLens,
                        onSelectPreset = vm::selectHighSpeedPreset,
                        onSelectAutoStopSeconds = vm::selectAutoStopSeconds,
                        onClipRecorded = vm::onCameraClipRecorded,
                        onPickGalleryUri = vm::onGalleryVideoPicked,
                        onErrorMessage = vm::postStatusMessage
                    )
                }

                MmaWorkflowTab.ANALYZE -> {
                    EvmParamsAndAnalyzeScreen(
                        clip = state.activeClip,
                        roiSelection = state.roiSelection,
                        fftResult = state.fftResult,
                        isAnalyzingFft = state.isAnalyzingFft,
                        fftProgress = state.fftProgress,
                        evmParams = state.evmParams,
                        detectedVulkanGpu = state.detectedVulkanGpu,
                        isRendering = state.isRenderingEvm,
                        renderProgressPct = state.renderProgressPct,
                        renderProcessedFrames = state.renderProcessedFrames,
                        renderTotalFrames = state.renderTotalFrames,
                        renderThroughputFps = state.renderThroughputFps,
                        renderBackend = state.renderActiveBackend,
                        onPickGalleryVideo = vm::onGalleryVideoPicked,
                        onSwitchToCapture = { vm.selectTab(MmaWorkflowTab.CAPTURE) },
                        onUpdateTrim = vm::updateTrimRange,
                        onUpdateRoiMode = vm::updateRoiMode,
                        onUpdateRoi = vm::updateRoiSelection,
                        onRunFft = vm::runRoiFftAnalysis,
                        onLockBandToPeak = vm::lockBandAroundDominantPeak,
                        onUpdateBand = vm::updateFrequencyBand,
                        onUpdateAlpha = vm::updateAlpha,
                        onUpdateLevels = vm::updatePyramidLevels,
                        onUpdateResolutionMode = vm::updateResolutionMode,
                        onUpdateUseVulkan = vm::updateUseVulkan,
                        onStartRender = vm::startEvmMagnification,
                        onCancelRender = vm::cancelEvmMagnification
                    )
                }

                MmaWorkflowTab.COMPARE -> {
                    ComparisonPlayerScreen(
                        sourceClip = state.activeClip,
                        renderOutput = state.latestRenderOutput,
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
}
