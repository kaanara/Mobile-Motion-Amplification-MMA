package com.mma.motionamp.ui.compare

import android.net.Uri
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.ViewColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.mma.motionamp.domain.model.EvmRenderOutput
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.ui.analyze.computeFittedViewportSize
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CyanContainer
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.EmeraldLock
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface1
import com.mma.motionamp.ui.theme.Surface2
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class CompareLayoutMode(val label: String) {
    SPLIT_WIPE("Split Wipe"),
    SIDE_BY_SIDE("Side-by-Side")
}

/**
 * Adaptive-refresh synchronized comparison player (Split Wipe & Side-by-Side)
 * plus a clean 2×2 engineering export grid (MP4, Share, Spectrum CSV, Spectrum PNG).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComparisonPlayerScreen(
    sourceClip: VideoClipMeta?,
    renderOutput: EvmRenderOutput?,
    displayRefreshHz: Float,
    hasFftResult: Boolean,
    bakeSlowMo30Fps: Boolean,
    onToggleBakeSlowMo30Fps: (Boolean) -> Unit,
    onExportMp4: () -> Unit,
    onShareMp4: () -> Unit,
    onExportCsv: () -> Unit,
    onExportPng: () -> Unit,
    onGoToAnalyze: () -> Unit
) {
    if (renderOutput == null || sourceClip == null) {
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
                        imageVector = Icons.Default.Compare,
                        contentDescription = null,
                        tint = CyanPrimary,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = "No Magnified Video Yet",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Run Eulerian Video Magnification in Analyze to inspect Original vs. Magnified motion side-by-side.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(18.dp))
            Button(onClick = onGoToAnalyze, shape = RoundedCornerShape(12.dp)) {
                Text("Go to Analyze", fontWeight = FontWeight.Bold)
            }
        }
        return
    }

    val context = LocalContext.current
    val isRoiCropRender = renderOutput.paramsUsed.resolutionMode == ProcessingResolutionMode.ROI_NATIVE_CROP
    val slowMoAvailable = renderOutput.encodedFps > 35f

    var layoutMode by remember(isRoiCropRender) {
        mutableStateOf(
            if (isRoiCropRender) CompareLayoutMode.SIDE_BY_SIDE else CompareLayoutMode.SPLIT_WIPE
        )
    }
    var splitFraction by remember { mutableFloatStateOf(0.50f) }
    var hasDraggedWipe by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var playbackSpeed by remember { mutableFloatStateOf(0.25f) }

    val originalPlayer = remember(sourceClip.uri, sourceClip.trimStartMs, sourceClip.trimEndMs) {
        ExoPlayer.Builder(context).build().apply {
            val clippedItem = MediaItem.Builder()
                .setUri(sourceClip.uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(sourceClip.trimStartMs)
                        .setEndPositionMs(sourceClip.trimEndMs)
                        .build()
                )
                .build()
            setMediaItem(clippedItem)
            repeatMode = Player.REPEAT_MODE_ALL
            volume = 0f
            prepare()
        }
    }

    val magnifiedPlayer = remember(renderOutput.outputFilePath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(renderOutput.outputFilePath))))
            repeatMode = Player.REPEAT_MODE_ALL
            volume = 0f
            prepare()
        }
    }

    DisposableEffect(originalPlayer, magnifiedPlayer) {
        onDispose {
            originalPlayer.release()
            magnifiedPlayer.release()
        }
    }

    LaunchedEffect(isPlaying, playbackSpeed, originalPlayer, magnifiedPlayer) {
        originalPlayer.setPlaybackSpeed(playbackSpeed)
        magnifiedPlayer.setPlaybackSpeed(playbackSpeed)
        if (isPlaying) {
            originalPlayer.play()
            magnifiedPlayer.play()
        } else {
            originalPlayer.pause()
            magnifiedPlayer.pause()
        }
    }

    LaunchedEffect(originalPlayer, magnifiedPlayer, isPlaying) {
        while (isPlaying) {
            val posOrig = originalPlayer.currentPosition
            val posMag = magnifiedPlayer.currentPosition
            if (abs(posOrig - posMag) > 35L && magnifiedPlayer.duration > 0L) {
                originalPlayer.seekTo(posMag.coerceAtLeast(0L))
            }
            delay(250L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Full-Width Segmented Mode Toggle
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
                CompareLayoutMode.entries.forEach { mode ->
                    val active = layoutMode == mode
                    val icon = if (mode == CompareLayoutMode.SPLIT_WIPE) Icons.Default.Compare else Icons.Default.ViewColumn
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { layoutMode = mode },
                        color = if (active) CyanContainer else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                        border = if (active) BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.65f)) else null
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = if (active) CyanPrimary else MutedText,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = mode.label,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) CyanPrimary else MutedText
                            )
                        }
                    }
                }
            }
        }

        // Wrapping Telemetry Pill Strip
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MetaChip("${renderOutput.width}×${renderOutput.height} @ ${renderOutput.encodedFps.roundToInt()} fps", CyanPrimary)
            MetaChip("α=${renderOutput.paramsUsed.alpha.roundToInt()}×", AmberPeak)
            MetaChip("${"%.1f".format(renderOutput.paramsUsed.lowHz)}–${"%.1f".format(renderOutput.paramsUsed.highHz)} Hz", CyanPrimary)
            MetaChip("${displayRefreshHz.roundToInt()} Hz Display", EmeraldLock)
            MetaChip(renderOutput.backendUsed, MutedText)
        }

        // Comparison Viewport
        if (layoutMode == CompareLayoutMode.SPLIT_WIPE) {
            val rightClipShape = remember(splitFraction) {
                GenericShape { size, _ ->
                    val splitX = size.width * splitFraction.coerceIn(0.02f, 0.98f)
                    moveTo(splitX, 0f)
                    lineTo(size.width, 0f)
                    lineTo(size.width, size.height)
                    lineTo(splitX, size.height)
                    close()
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                val (fittedW, fittedH) = computeFittedViewportSize(
                    maxWidth = maxWidth.value,
                    maxHeight = minOf(maxHeight.value, 440f),
                    videoWidth = renderOutput.width,
                    videoHeight = renderOutput.height
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .size(width = fittedW.dp, height = fittedH.dp)
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures { change, dragAmount ->
                                change.consume()
                                hasDraggedWipe = true
                                val w = size.width.toFloat().coerceAtLeast(1f)
                                splitFraction = (splitFraction + dragAmount / w).coerceIn(0.05f, 0.95f)
                            }
                        }
                ) {
                    val boxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)

                    ExoTextureSurface(player = originalPlayer, modifier = Modifier.fillMaxSize())
                    ExoTextureSurface(
                        player = magnifiedPlayer,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(rightClipShape)
                    )

                    val dividerPx = (boxWidthPx * splitFraction).roundToInt()
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(dividerPx - 1, 0) }
                            .width(2.5.dp)
                            .fillMaxHeight()
                            .background(CyanPrimary)
                    )
                    Surface(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset { IntOffset(dividerPx - 20.dp.roundToPx(), 0) }
                            .size(40.dp),
                        shape = CircleShape,
                        color = CyanPrimary,
                        shadowElevation = 6.dp
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = null,
                                tint = Color(0xFF001F27),
                                modifier = Modifier.size(16.dp)
                            )
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = null,
                                tint = Color(0xFF001F27),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    VideoCornerLabel("ORIGINAL", Alignment.TopStart, Color.White)
                    VideoCornerLabel(
                        "MAGNIFIED ${renderOutput.paramsUsed.alpha.roundToInt()}×",
                        Alignment.TopEnd,
                        AmberPeak
                    )

                    androidx.compose.animation.AnimatedVisibility(
                        visible = !hasDraggedWipe,
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 10.dp)
                    ) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.68f),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(
                                text = "Drag handle to compare",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(270.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val (ow, oh) = computeFittedViewportSize(
                        maxWidth = maxWidth.value,
                        maxHeight = maxHeight.value,
                        videoWidth = sourceClip.uprightWidth,
                        videoHeight = sourceClip.uprightHeight
                    )
                    ExoTextureSurface(
                        player = originalPlayer,
                        modifier = Modifier.size(width = ow.dp, height = oh.dp)
                    )
                    VideoCornerLabel("ORIGINAL", Alignment.TopStart, Color.White)
                }

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val (mw, mh) = computeFittedViewportSize(
                        maxWidth = maxWidth.value,
                        maxHeight = maxHeight.value,
                        videoWidth = renderOutput.width,
                        videoHeight = renderOutput.height
                    )
                    ExoTextureSurface(
                        player = magnifiedPlayer,
                        modifier = Modifier.size(width = mw.dp, height = mh.dp)
                    )
                    VideoCornerLabel(
                        if (isRoiCropRender) "ROI ${renderOutput.paramsUsed.alpha.roundToInt()}×"
                        else "EVM ${renderOutput.paramsUsed.alpha.roundToInt()}×",
                        Alignment.TopEnd,
                        AmberPeak
                    )
                }
            }
        }

        // Transport & Slow-Motion Deck
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Surface1),
            border = BorderStroke(1.dp, SubtleBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = CircleShape,
                    color = CyanContainer,
                    border = BorderStroke(1.dp, CyanPrimary.copy(alpha = 0.5f))
                ) {
                    IconButton(onClick = { isPlaying = !isPlaying }) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = CyanPrimary
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1.0f to "1×", 0.5f to "0.5×", 0.25f to "0.25×", 0.125f to "1/8×").forEach { (spd, lbl) ->
                        val active = abs(playbackSpeed - spd) < 0.01f
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { playbackSpeed = spd },
                            color = if (active) CyanPrimary else Surface2,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (active) CyanPrimary else SubtleBorder)
                        ) {
                            Text(
                                text = lbl,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                color = if (active) Color(0xFF001F27) else Color.White,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Export & Diagnostic Report Card (2×2 Equal-Width Grid)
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
                    text = "Export Video & Spectrum",
                    style = MaterialTheme.typography.titleSmall
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Bake 30 fps Slow-Motion MP4",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = when {
                                !slowMoAvailable -> "Clip is already ${renderOutput.encodedFps.roundToInt()} fps (no slowdown needed)"
                                bakeSlowMo30Fps -> "Losslessly remuxes timestamps to 30 fps for any video player"
                                else -> "Keeps native ${renderOutput.encodedFps.roundToInt()} fps capture rate"
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = slowMoAvailable && bakeSlowMo30Fps,
                        enabled = slowMoAvailable,
                        onCheckedChange = onToggleBakeSlowMo30Fps
                    )
                }

                HorizontalDivider(color = SubtleBorder.copy(alpha = 0.6f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onExportMp4,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save MP4", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onShareMp4,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Share MP4", fontSize = 12.sp)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        enabled = hasFftResult,
                        onClick = onExportCsv,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.TableChart, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("CSV Data", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        enabled = hasFftResult,
                        onClick = onExportPng,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("PNG Chart", fontSize = 12.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun MetaChip(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.4f))
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            color = color,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ExoTextureSurface(
    player: ExoPlayer,
    modifier: Modifier = Modifier
) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).also { tv ->
                player.setVideoTextureView(tv)
            }
        },
        update = { tv ->
            player.setVideoTextureView(tv)
        },
        modifier = modifier
    )
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.VideoCornerLabel(
    text: String,
    alignment: Alignment,
    color: Color
) {
    Surface(
        modifier = Modifier
            .align(alignment)
            .padding(8.dp),
        color = Color.Black.copy(alpha = 0.70f),
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            color = color,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold
        )
    }
}
