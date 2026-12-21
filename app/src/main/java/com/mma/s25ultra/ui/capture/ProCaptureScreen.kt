package com.mma.s25ultra.ui.capture

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mma.s25ultra.camera.S25Camera2Controller
import com.mma.s25ultra.domain.model.HighSpeedPreset
import com.mma.s25ultra.domain.model.ResolvedLensCamera
import com.mma.s25ultra.domain.model.S25LensRole
import com.mma.s25ultra.ui.theme.AmberPeak
import com.mma.s25ultra.ui.theme.CrimsonRec
import com.mma.s25ultra.ui.theme.CyanPrimary
import com.mma.s25ultra.ui.theme.EmeraldLock
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProCaptureScreen(
    cameraController: S25Camera2Controller,
    selectedLensRole: S25LensRole,
    resolvedLens: ResolvedLensCamera?,
    selectedPreset: HighSpeedPreset,
    autoStopSeconds: Int,
    onSelectLens: (S25LensRole) -> Unit,
    onSelectPreset: (HighSpeedPreset) -> Unit,
    onSelectAutoStopSeconds: (Int) -> Unit,
    onClipRecorded: (File, Int, String) -> Unit,
    onPickGalleryUri: (android.net.Uri) -> Unit,
    onErrorMessage: (String) -> Unit
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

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

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val lockStatus by cameraController.lockStatus.collectAsStateWithLifecycle()
    val isRecording by cameraController.isRecording.collectAsStateWithLifecycle()
    val elapsedMs by cameraController.recordingElapsedMs.collectAsStateWithLifecycle()
    val banner by cameraController.statusBanner.collectAsStateWithLifecycle()

    var activeSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }

    LaunchedEffect(hasCameraPermission, activeSurfaceTexture, resolvedLens, selectedPreset) {
        val st = activeSurfaceTexture
        if (hasCameraPermission && st != null && resolvedLens != null && !isRecording) {
            cameraController.openSession(
                surfaceTexture = st,
                lens = resolvedLens,
                preset = selectedPreset
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Live Camera2 High-Speed Viewfinder + Signal-Lock HUD
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.Black)
        ) {
            if (hasCameraPermission) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int
                                ) {
                                    activeSurfaceTexture = surface
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int
                                ) = Unit

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    activeSurfaceTexture = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = null,
                        tint = CyanPrimary,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Camera Permission Required for S25 Ultra High-FPS Pro Capture",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("Grant Camera")
                        }
                        OutlinedButton(
                            onClick = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                )
                            }
                        ) {
                            Text("Open Gallery Clip")
                        }
                    }
                }
            }

            // Top Pro Telemetry HUD
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${selectedLensRole.title} (${selectedLensRole.sensorSpecBadge})",
                        color = CyanPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = "Nyquist ≤ ${lockStatus.activeFps / 2} Hz",
                        color = AmberPeak,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HudBadge(
                        text = "${lockStatus.activeResolution} @ ${lockStatus.activeFps}fps",
                        active = true,
                        activeColor = CyanPrimary
                    )
                    HudBadge(
                        text = if (lockStatus.aeLocked) "AE LOCKED" else "AE AUTO",
                        active = lockStatus.aeLocked,
                        activeColor = EmeraldLock
                    )
                    HudBadge(
                        text = if (lockStatus.afLocked) "AF LOCKED" else "AF READY",
                        active = lockStatus.afLocked,
                        activeColor = EmeraldLock
                    )
                    HudBadge(
                        text = if (lockStatus.awbLocked) "AWB LOCKED" else "AWB AUTO",
                        active = lockStatus.awbLocked,
                        activeColor = EmeraldLock
                    )
                    HudBadge(text = "EIS OFF", active = lockStatus.eisDisabled, activeColor = CyanPrimary)
                    HudBadge(text = "OIS OFF", active = lockStatus.oisDisabled, activeColor = CyanPrimary)
                }

                Text(
                    text = banner,
                    color = Color.White.copy(alpha = 0.82f),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            // Explicit Rear Lens Selector Pills (1x 200MP, 3x Tele, 5x Periscope)
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    S25LensRole.entries.forEach { role ->
                        val selected = role == selectedLensRole
                        Surface(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = !isRecording) { onSelectLens(role) },
                            color = if (selected) CyanPrimary else Color.Transparent,
                            shape = CircleShape
                        ) {
                            Text(
                                text = role.shortLabel,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                color = if (selected) Color(0xFF001F26) else Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }
        }

        // High-Speed Capture Presets (1080p @ 240 fps & 4K @ 120 fps)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HighSpeedPreset.entries.forEach { preset ->
                val selected = preset == selectedPreset
                val recommended = preset.isRecommendedForLens(selectedLensRole)
                Card(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(enabled = !isRecording) { onSelectPreset(preset) },
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        }
                    ),
                    border = BorderStroke(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = if (selected) CyanPrimary else MaterialTheme.colorScheme.outline
                    )
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = preset.label,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = if (selected) CyanPrimary else Color.White
                        )
                        Text(
                            text = if (recommended) preset.description else "Limited on 3x lens",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Clip Duration Timer (3-5s default) + Shutter + Gallery Import Bar
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Auto-stop duration chips (3s / 4s / 5s)
                Column {
                    Text(
                        text = "Auto-Clip",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(3, 4, 5).forEach { sec ->
                            FilterChip(
                                selected = autoStopSeconds == sec,
                                onClick = { if (!isRecording) onSelectAutoStopSeconds(sec) },
                                label = { Text("${sec}s", fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = CyanPrimary.copy(alpha = 0.22f),
                                    selectedLabelColor = CyanPrimary
                                )
                            )
                        }
                    }
                }

                // High-Speed Shutter Button with live radial countdown
                Box(contentAlignment = Alignment.Center) {
                    val progress = if (isRecording) {
                        (elapsedMs.toFloat() / (autoStopSeconds * 1000f)).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    CircularProgressIndicator(
                        progress = { if (isRecording) progress else 1f },
                        modifier = Modifier.size(66.dp),
                        color = if (isRecording) CrimsonRec else CyanPrimary.copy(alpha = 0.45f),
                        strokeWidth = 4.dp
                    )
                    Surface(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .clickable(enabled = hasCameraPermission) {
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
                        color = if (isRecording) CrimsonRec else Color.White,
                        shape = CircleShape
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isRecording) {
                                    Icons.Default.Stop
                                } else {
                                    Icons.Default.FiberManualRecord
                                },
                                contentDescription = if (isRecording) "Stop Recording" else "Start High-Speed Recording",
                                tint = if (isRecording) Color.White else CrimsonRec,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }

                // Gallery Import Button (supports longer Pro Video clips with trim slider)
                OutlinedButton(
                    enabled = !isRecording,
                    onClick = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.PhotoLibrary,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Gallery", fontSize = 12.sp)
                }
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
        color = if (active) activeColor.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.10f),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (active) activeColor.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.2f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (active && text.contains("LOCKED")) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = activeColor,
                    modifier = Modifier.size(10.dp)
                )
            }
            Text(
                text = text,
                color = if (active) activeColor else Color.White.copy(alpha = 0.75f),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
