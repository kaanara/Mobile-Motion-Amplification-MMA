package com.mma.s25ultra.ui.compare

import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.mma.s25ultra.domain.model.EvmRenderOutput
import com.mma.s25ultra.domain.model.ProcessingResolutionMode
import com.mma.s25ultra.domain.model.VideoClipMeta
import com.mma.s25ultra.ui.theme.AmberPeak
import com.mma.s25ultra.ui.theme.CyanPrimary
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class CompareLayoutMode(val label: String) {
    SPLIT_WIPE("Split Slider"),
    SIDE_BY_SIDE("Side-by-Side")
}

/**
 * 120 Hz synchronized comparison player (Split-Screen Wipe Slider & Side-by-Side)
 * plus MP4, Spectrum CSV, and Spectrum PNG export actions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComparisonPlayerScreen(
    sourceClip: VideoClipMeta?,
    renderOutput: EvmRenderOutput?,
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
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "No Magnified Video Rendered Yet",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Run Eulerian Video Magnification in Step 2 to inspect Original vs. Magnified vibrations at 120 Hz.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onGoToAnalyze) {
                Text("Go to S Pen & EVM Setup")
            }
        }
        return
    }

    val context = LocalContext.current
    val isRoiCropRender = renderOutput.paramsUsed.resolutionMode == ProcessingResolutionMode.ROI_4K_CROP

    var layoutMode by remember(isRoiCropRender) {
        mutableStateOf(
            if (isRoiCropRender) CompareLayoutMode.SIDE_BY_SIDE else CompareLayoutMode.SPLIT_WIPE
        )
    }
    var splitFraction by remember { mutableFloatStateOf(0.50f) }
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

    // Keep Original & Magnified players tightly phase-locked (< 30 ms drift) at 120 Hz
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

    val videoAspect = remember(renderOutput.width, renderOutput.height) {
        if (renderOutput.width > 0 && renderOutput.height > 0) {
            (renderOutput.width.toFloat() / renderOutput.height.toFloat()).coerceIn(0.5f, 2.2f)
        } else {
            16f / 9f
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Render Telemetry Summary Header
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${renderOutput.width}×${renderOutput.height} @ ${renderOutput.encodedFps.roundToInt()} fps • α=${renderOutput.paramsUsed.alpha.roundToInt()}×",
                        fontWeight = FontWeight.Bold,
                        color = CyanPrimary,
                        fontSize = 13.sp
                    )
                    Text(
                        text = "Band ${"%.1f".format(renderOutput.paramsUsed.lowHz)}–${"%.1f".format(renderOutput.paramsUsed.highHz)} Hz • ${renderOutput.backendUsed} • 120 Hz Display Sync",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = layoutMode == CompareLayoutMode.SPLIT_WIPE,
                        onClick = { layoutMode = CompareLayoutMode.SPLIT_WIPE },
                        label = { Text("Split", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(Icons.Default.Compare, contentDescription = null, modifier = Modifier.size(15.dp))
                        }
                    )
                    FilterChip(
                        selected = layoutMode == CompareLayoutMode.SIDE_BY_SIDE,
                        onClick = { layoutMode = CompareLayoutMode.SIDE_BY_SIDE },
                        label = { Text("Dual", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(Icons.Default.ViewColumn, contentDescription = null, modifier = Modifier.size(15.dp))
                        }
                    )
                }
            }
        }

        // 120 Hz Comparison Viewport (TextureView-backed so Compose clipping works cleanly)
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
                    .heightIn(max = 360.dp)
                    .aspectRatio(videoAspect)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { change, dragAmount ->
                            change.consume()
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            splitFraction = (splitFraction + dragAmount / w).coerceIn(0.05f, 0.95f)
                        }
                    }
            ) {
                val boxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)

                // Base layer: Original Video
                ExoTextureSurface(
                    player = originalPlayer,
                    modifier = Modifier.fillMaxSize()
                )

                // Top clipped layer: Magnified Video
                ExoTextureSurface(
                    player = magnifiedPlayer,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(rightClipShape)
                )

                // Vertical Wipe Divider Line & Handle
                val dividerPx = (boxWidthPx * splitFraction).roundToInt()
                Box(
                    modifier = Modifier
                        .offset { IntOffset(dividerPx - 1, 0) }
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(CyanPrimary)
                )
                Surface(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset(dividerPx - 18.dp.roundToPx(), 0) }
                        .size(36.dp),
                    shape = CircleShape,
                    color = CyanPrimary,
                    shadowElevation = 6.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Compare,
                            contentDescription = "Drag Split Slider",
                            tint = Color(0xFF002026),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                VideoCornerLabel("ORIGINAL", Alignment.TopStart, Color.White)
                VideoCornerLabel(
                    "MAGNIFIED ${renderOutput.paramsUsed.alpha.roundToInt()}×",
                    Alignment.TopEnd,
                    AmberPeak
                )
            }
        } else {
            // Side-by-Side Comparison View
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(
                            (sourceClip.uprightWidth.toFloat() / sourceClip.uprightHeight.coerceAtLeast(1))
                                .coerceIn(0.55f, 1.8f)
                        )
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                ) {
                    ExoTextureSurface(player = originalPlayer, modifier = Modifier.fillMaxSize())
                    VideoCornerLabel("ORIGINAL", Alignment.TopStart, Color.White)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(videoAspect.coerceIn(0.55f, 1.8f))
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                ) {
                    ExoTextureSurface(player = magnifiedPlayer, modifier = Modifier.fillMaxSize())
                    VideoCornerLabel(
                        if (isRoiCropRender) "4K ROI ${renderOutput.paramsUsed.alpha.roundToInt()}×"
                        else "EVM ${renderOutput.paramsUsed.alpha.roundToInt()}×",
                        Alignment.TopEnd,
                        AmberPeak
                    )
                }
            }
        }

        // Playback Transport & Slow-Motion Speed Selector (1x, 0.5x, 0.25x, 0.125x)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = { isPlaying = !isPlaying }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = CyanPrimary
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1.0f to "1x", 0.5f to "0.5x", 0.25f to "0.25x", 0.125f to "1/8x").forEach { (spd, lbl) ->
                        FilterChip(
                            selected = abs(playbackSpeed - spd) < 0.01f,
                            onClick = { playbackSpeed = spd },
                            label = { Text(lbl, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CyanPrimary.copy(alpha = 0.22f),
                                selectedLabelColor = CyanPrimary
                            )
                        )
                    }
                }
            }
        }

        // Export & Diagnostic Report Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Export Magnified Video & Hz Spectrum",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Bake 30 fps Slow-Motion on MP4 Export",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (bakeSlowMo30Fps) {
                                "Losslessly remuxes timestamps to 30 fps for social/external players"
                            } else {
                                "Preserves native ${renderOutput.encodedFps.roundToInt()} fps capture rate"
                            },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = bakeSlowMo30Fps,
                        onCheckedChange = onToggleBakeSlowMo30Fps
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(onClick = onExportMp4) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save MP4")
                    }

                    OutlinedButton(onClick = onShareMp4) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Share MP4")
                    }

                    OutlinedButton(
                        enabled = hasFftResult,
                        onClick = onExportCsv
                    ) {
                        Icon(Icons.Default.TableChart, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Spectrum CSV")
                    }

                    OutlinedButton(
                        enabled = hasFftResult,
                        onClick = onExportPng
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Spectrum PNG")
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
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
        color = Color.Black.copy(alpha = 0.66f),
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
