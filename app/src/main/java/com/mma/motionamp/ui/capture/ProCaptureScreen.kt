package com.mma.motionamp.ui.capture

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mma.motionamp.camera.HighSpeedCamera2Controller
import com.mma.motionamp.domain.model.CapturePreset
import com.mma.motionamp.domain.model.DeviceCameraLens
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CrimsonRec
import com.mma.motionamp.ui.theme.CyanContainer
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.EmeraldLock
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface1
import com.mma.motionamp.ui.theme.Surface2
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProCaptureScreen(
    cameraController: HighSpeedCamera2Controller,
    availableLenses: List<DeviceCameraLens>,
    selectedLens: DeviceCameraLens?,
    selectedPreset: CapturePreset?,
    capabilitiesLoaded: Boolean,
    autoStopSeconds: Int,
    onSelectLens: (String) -> Unit,
    onSelectPreset: (CapturePreset) -> Unit,
    onSelectAutoStopSeconds: (Int) -> Unit,
    onClipRecorded: (File, Int, String) -> Unit,
    onPickGalleryUri: (android.net.Uri) -> Unit,
    onErrorMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var showAlignmentGrid by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onPickGalleryUri(uri)
    }

    LaunchedEffect(capabilitiesLoaded, availableLenses.isNotEmpty()) {
        if (capabilitiesLoaded && availableLenses.isNotEmpty() && !hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val lockStatus by cameraController.lockStatus.collectAsStateWithLifecycle()
    val isRecording by cameraController.isRecording.collectAsStateWithLifecycle()
    val elapsedMs by cameraController.recordingElapsedMs.collectAsStateWithLifecycle()
    val banner by cameraController.statusBanner.collectAsStateWithLifecycle()

    var activeSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    // Properly close camera when app pauses or user leaves the Capture tab
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                cameraController.closeSession()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.closeSession()
        }
    }

    LaunchedEffect(hasCameraPermission, activeSurfaceTexture, selectedLens?.lensKey, selectedPreset?.id) {
        val st = activeSurfaceTexture
        if (hasCameraPermission && st != null && selectedLens != null && selectedPreset != null && !isRecording) {
            textureViewRef?.let { tv ->
                applyPreviewTransform(
                    textureView = tv,
                    viewW = tv.width,
                    viewH = tv.height,
                    bufferW = selectedPreset.width,
                    bufferH = selectedPreset.height,
                    sensorOrientation = selectedLens.sensorOrientation
                )
            }
            cameraController.openSession(
                surfaceTexture = st,
                lens = selectedLens,
                preset = selectedPreset
            )
        }
    }

    val noRearCamera = capabilitiesLoaded && availableLenses.isEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Viewfinder Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black)
        ) {
            when {
                noRearCamera -> {
                    EmptyCaptureState(
                        icon = Icons.Default.VideocamOff,
                        title = "No Rear Camera Detected",
                        subtitle = "This device does not report a compatible rear camera. Import any recorded video clip from Gallery to analyze and amplify motion.",
                        primaryActionLabel = null,
                        onPrimaryAction = {},
                        onImportGallery = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        }
                    )
                }

                !hasCameraPermission -> {
                    EmptyCaptureState(
                        icon = Icons.Default.Videocam,
                        title = "Camera Permission Needed",
                        subtitle = "Grant camera access to record stabilized vibration clips at your phone's highest supported frame rate, or import a clip from Gallery.",
                        primaryActionLabel = "Grant Camera",
                        onPrimaryAction = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        onImportGallery = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        }
                    )
                }

                else -> {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).also { tv ->
                                textureViewRef = tv
                                tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int
                                    ) {
                                        activeSurfaceTexture = surface
                                        if (selectedPreset != null && selectedLens != null) {
                                            applyPreviewTransform(
                                                tv, width, height,
                                                selectedPreset.width, selectedPreset.height,
                                                selectedLens.sensorOrientation
                                            )
                                        }
                                    }

                                    override fun onSurfaceTextureSizeChanged(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int
                                    ) {
                                        if (selectedPreset != null && selectedLens != null) {
                                            applyPreviewTransform(
                                                tv, width, height,
                                                selectedPreset.width, selectedPreset.height,
                                                selectedLens.sensorOrientation
                                            )
                                        }
                                    }

                                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                        activeSurfaceTexture = null
                                        textureViewRef = null
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )

                    if (showAlignmentGrid) {
                        AlignmentGuideOverlay(modifier = Modifier.fillMaxSize())
                    }
                }
            }

            // Top Gradient Telemetry Scrim
            if (!noRearCamera && selectedLens != null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.78f),
                                    Color.Black.copy(alpha = 0.40f),
                                    Color.Transparent
                                )
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${selectedLens.shortLabel} ${selectedLens.category.displayName} • ${selectedLens.sensorSpecBadge}",
                                color = CyanPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                            Text(
                                text = banner,
                                color = Color.White.copy(alpha = 0.80f),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = AmberPeak.copy(alpha = 0.18f),
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, AmberPeak.copy(alpha = 0.6f))
                            ) {
                                Text(
                                    text = "≤ ${lockStatus.activeFps / 2} Hz",
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    color = AmberPeak,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp
                                )
                            }
                            IconButton(
                                onClick = { showAlignmentGrid = !showAlignmentGrid },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.GridOn,
                                    contentDescription = "Toggle Framing Grid",
                                    tint = if (showAlignmentGrid) CyanPrimary else Color.White.copy(alpha = 0.65f),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        HudBadge(
                            text = "${lockStatus.activeResolution} @ ${lockStatus.activeFps}fps",
                            active = true,
                            activeColor = CyanPrimary
                        )
                        if (lockStatus.aeLockSupported) {
                            HudBadge(
                                text = if (lockStatus.aeLocked) "AE LOCK" else "AE AUTO",
                                active = lockStatus.aeLocked,
                                activeColor = EmeraldLock
                            )
                        }
                        HudBadge(
                            text = if (lockStatus.afLocked) "AF LOCK" else "AF READY",
                            active = lockStatus.afLocked,
                            activeColor = EmeraldLock
                        )
                        if (lockStatus.awbLockSupported) {
                            HudBadge(
                                text = if (lockStatus.awbLocked) "AWB LOCK" else "AWB AUTO",
                                active = lockStatus.awbLocked,
                                activeColor = EmeraldLock
                            )
                        }
                        if (lockStatus.hasEis && lockStatus.eisDisabled) {
                            HudBadge(text = "EIS OFF", active = true, activeColor = CyanPrimary)
                        }
                        if (lockStatus.hasOis && lockStatus.oisDisabled) {
                            HudBadge(text = "OIS OFF", active = true, activeColor = CyanPrimary)
                        }
                    }
                }
            }

            // Live Pulsing Recording Pill
            androidx.compose.animation.AnimatedVisibility(
                visible = isRecording,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 80.dp)
            ) {
                val pulse = rememberInfiniteTransition(label = "recPulse")
                val dotAlpha by pulse.animateFloat(
                    initialValue = 1f,
                    targetValue = 0.25f,
                    animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
                    label = "recDot"
                )
                Surface(
                    color = Color.Black.copy(alpha = 0.78f),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, CrimsonRec.copy(alpha = 0.8f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .alpha(dotAlpha)
                                .clip(CircleShape)
                                .background(CrimsonRec)
                        )
                        Text(
                            text = "${"%.1f".format(elapsedMs / 1000f)}s / ${autoStopSeconds}.0s • LOCKED",
                            color = Color.White,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            // Floating Dynamic Rear Lens Selector (hidden if only 1 lens)
            if (availableLenses.size > 1 && hasCameraPermission) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 14.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(28.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        availableLenses.forEach { lens ->
                            val isSelected = lens.lensKey == selectedLens?.lensKey
                            Surface(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable(enabled = !isRecording) { onSelectLens(lens.lensKey) },
                                color = if (isSelected) CyanPrimary else Color.Transparent,
                                shape = CircleShape
                            ) {
                                Text(
                                    text = lens.shortLabel,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                    color = if (isSelected) Color(0xFF001F27) else Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        }

        // Dynamic Capture Presets Strip (1..4 hardware-verified presets)
        val presets = selectedLens?.supportedPresets.orEmpty()
        if (presets.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp)
            ) {
                items(presets, key = { it.id }) { preset ->
                    val isSelected = preset.id == selectedPreset?.id
                    Card(
                        modifier = Modifier
                            .width(148.dp)
                            .clickable(enabled = !isRecording) { onSelectPreset(preset) },
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) CyanContainer else Surface1
                        ),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) CyanPrimary else SubtleBorder
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = preset.label,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = if (isSelected) CyanPrimary else Color.White,
                                maxLines = 1
                            )
                            Text(
                                text = "Nyquist ≤ ${preset.nyquistHz} Hz",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (preset.isHighSpeed) AmberPeak else MutedText,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Ergonomic 3-Column Pro Control Deck
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Surface1),
            border = BorderStroke(1.dp, SubtleBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Left: Gallery Import
                OutlinedButton(
                    enabled = !isRecording,
                    onClick = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PhotoLibrary,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text("Gallery", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }

                // Center: Animated Pro Shutter Button
                val shutterEnabled = hasCameraPermission && selectedLens != null && selectedPreset != null
                Box(contentAlignment = Alignment.Center) {
                    val progress = if (isRecording) {
                        (elapsedMs.toFloat() / (autoStopSeconds * 1000f)).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.size(72.dp),
                        color = if (isRecording) CrimsonRec else CyanPrimary.copy(alpha = if (shutterEnabled) 0.55f else 0.18f),
                        trackColor = Surface2,
                        strokeWidth = 4.dp
                    )
                    Surface(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .clickable(enabled = shutterEnabled) {
                                if (isRecording) {
                                    cameraController.stopRecording(
                                        onClipSaved = onClipRecorded,
                                        onError = onErrorMessage
                                    )
                                } else {
                                    cameraController.startRecording(
                                        clipDurationSeconds = autoStopSeconds,
                                        onClipSaved = onClipRecorded,
                                        onError = onErrorMessage
                                    )
                                }
                            },
                        color = when {
                            isRecording -> CrimsonRec
                            shutterEnabled -> Color.White
                            else -> Surface2
                        },
                        shape = CircleShape
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isRecording) {
                                    Icons.Default.Stop
                                } else {
                                    Icons.Default.FiberManualRecord
                                },
                                contentDescription = if (isRecording) "Stop Recording" else "Start Recording",
                                tint = when {
                                    isRecording -> Color.White
                                    shutterEnabled -> CrimsonRec
                                    else -> MutedText
                                },
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                }

                // Right: Compact Auto-Stop Duration Toggle (3s / 4s / 5s)
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "CLIP LEN",
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MutedText
                    )
                    Surface(
                        color = Surface2,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, SubtleBorder)
                    ) {
                        Row(modifier = Modifier.padding(2.dp)) {
                            listOf(3, 4, 5).forEach { sec ->
                                val active = autoStopSeconds == sec
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isRecording) { onSelectAutoStopSeconds(sec) },
                                    color = if (active) CyanPrimary else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = "${sec}s",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        color = if (active) Color(0xFF001F27) else Color.White,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun applyPreviewTransform(
    textureView: TextureView,
    viewW: Int,
    viewH: Int,
    bufferW: Int,
    bufferH: Int,
    sensorOrientation: Int
) {
    if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) return
    val rot = ((sensorOrientation % 360) + 360) % 360
    val uprightBufW = if (rot == 90 || rot == 270) bufferH.toFloat() else bufferW.toFloat()
    val uprightBufH = if (rot == 90 || rot == 270) bufferW.toFloat() else bufferH.toFloat()

    val viewRatio = viewW.toFloat() / viewH.toFloat()
    val bufRatio = uprightBufW / uprightBufH

    // Center-crop scale so preview never looks stretched on any aspect ratio
    val scaleX: Float
    val scaleY: Float
    if (bufRatio > viewRatio) {
        scaleX = bufRatio / viewRatio
        scaleY = 1f
    } else {
        scaleX = 1f
        scaleY = viewRatio / bufRatio
    }

    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
    textureView.setTransform(matrix)
}

@Composable
private fun AlignmentGuideOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val color = Color.White.copy(alpha = 0.24f)
        val w = size.width
        val h = size.height
        // Rule-of-thirds lines
        drawLine(color, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1f)
        drawLine(color, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = 1f)
        drawLine(color, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1f)
        drawLine(color, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = 1f)
        // Center reticle
        val cx = w * 0.5f
        val cy = h * 0.5f
        val arm = 14.dp.toPx()
        drawLine(CyanPrimary.copy(alpha = 0.65f), Offset(cx - arm, cy), Offset(cx + arm, cy), strokeWidth = 1.5.dp.toPx())
        drawLine(CyanPrimary.copy(alpha = 0.65f), Offset(cx, cy - arm), Offset(cx, cy + arm), strokeWidth = 1.5.dp.toPx())
    }
}

@Composable
private fun EmptyCaptureState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    primaryActionLabel: String?,
    onPrimaryAction: () -> Unit,
    onImportGallery: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            modifier = Modifier.size(64.dp),
            shape = CircleShape,
            color = CyanContainer,
            border = BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.45f))
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = CyanPrimary,
                    modifier = Modifier.size(30.dp)
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (primaryActionLabel != null) {
                Button(onClick = onPrimaryAction) {
                    Text(primaryActionLabel, fontWeight = FontWeight.Bold)
                }
            }
            OutlinedButton(onClick = onImportGallery) {
                Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Import Video")
            }
        }
    }
}

@Composable
private fun HudBadge(
    text: String,
    active: Boolean,
    activeColor: Color
) {
    Surface(
        color = if (active) activeColor.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.12f),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (active) activeColor.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.2f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (active && text.contains("LOCK")) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = activeColor,
                    modifier = Modifier.size(10.dp)
                )
            }
            Text(
                text = text,
                color = if (active) activeColor else Color.White.copy(alpha = 0.80f),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
