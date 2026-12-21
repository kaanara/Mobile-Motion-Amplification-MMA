package com.mma.s25ultra.ui.analyze

import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.s25ultra.domain.model.RoiMode
import com.mma.s25ultra.domain.model.RoiSelection
import com.mma.s25ultra.ui.theme.AmberPeak
import com.mma.s25ultra.ui.theme.CyanPrimary
import com.mma.s25ultra.ui.theme.EmeraldLock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive S Pen & touch precision ROI selector over the upright first video frame.
 *
 * - Detects Samsung Galaxy S25 Ultra S Pen (`MotionEvent.TOOL_TYPE_STYLUS`), including
 *   `ACTION_HOVER_MOVE` hover tracking above the screen glass before contact.
 * - Renders a floating 4x magnified loupe offset above the stylus/finger so the hand never
 *   occludes subtle machinery edges, bolts, pipes, or bearings.
 * - Supports both ROI Box mode (used for 4K ROI Crop & ensemble FFT) and Crosshair Probe mode.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SPenRoiCanvas(
    firstFrameBitmap: Bitmap?,
    uprightWidth: Int,
    uprightHeight: Int,
    roiSelection: RoiSelection,
    onRoiModeChange: (RoiMode) -> Unit,
    onRoiChange: (RoiSelection) -> Unit
) {
    val imageBitmap = remember(firstFrameBitmap) { firstFrameBitmap?.asImageBitmap() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var dragAnchorNorm by remember { mutableStateOf<Offset?>(null) }
    var pointerNorm by remember { mutableStateOf<Offset?>(null) }
    var isPointerActiveOrHovering by remember { mutableStateOf(false) }
    var lastStylusDetected by remember { mutableStateOf(roiSelection.isStylusInput) }

    val alignedCrop = remember(roiSelection, uprightWidth, uprightHeight) {
        roiSelection.toAlignedPixelRect(uprightWidth, uprightHeight)
    }

    val safeAspect = remember(uprightWidth, uprightHeight) {
        if (uprightWidth > 0 && uprightHeight > 0) {
            (uprightWidth.toFloat() / uprightHeight.toFloat()).coerceIn(0.45f, 2.4f)
        } else {
            16f / 9f
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoiMode.entries.forEach { mode ->
                    FilterChip(
                        selected = roiSelection.mode == mode,
                        onClick = { onRoiModeChange(mode) },
                        label = { Text(mode.label, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CyanPrimary.copy(alpha = 0.22f),
                            selectedLabelColor = CyanPrimary
                        )
                    )
                }
            }

            Surface(
                color = if (lastStylusDetected) {
                    EmeraldLock.copy(alpha = 0.20f)
                } else {
                    Color.White.copy(alpha = 0.08f)
                },
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(
                    1.dp,
                    if (lastStylusDetected) EmeraldLock else MaterialTheme.colorScheme.outline
                )
            ) {
                Text(
                    text = if (lastStylusDetected) "S PEN PRECISION" else "TOUCH / S PEN READY",
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    color = if (lastStylusDetected) EmeraldLock else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .aspectRatio(safeAspect)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF05070B))
                .onSizeChanged { canvasSize = it }
                .pointerInteropFilter { event ->
                    val w = canvasSize.width.toFloat()
                    val h = canvasSize.height.toFloat()
                    if (w <= 1f || h <= 1f) return@pointerInteropFilter false

                    val nx = (event.x / w).coerceIn(0f, 1f)
                    val ny = (event.y / h).coerceIn(0f, 1f)
                    val toolType = event.getToolType(0)
                    val isStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS ||
                        toolType == MotionEvent.TOOL_TYPE_ERASER
                    if (isStylus) {
                        lastStylusDetected = true
                    }

                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER,
                        MotionEvent.ACTION_HOVER_MOVE -> {
                            pointerNorm = Offset(nx, ny)
                            isPointerActiveOrHovering = true
                            true
                        }

                        MotionEvent.ACTION_HOVER_EXIT -> {
                            isPointerActiveOrHovering = false
                            pointerNorm = null
                            true
                        }

                        MotionEvent.ACTION_DOWN -> {
                            pointerNorm = Offset(nx, ny)
                            isPointerActiveOrHovering = true
                            dragAnchorNorm = Offset(nx, ny)
                            if (roiSelection.mode == RoiMode.CROSSHAIR) {
                                onRoiChange(
                                    roiSelection.copy(
                                        normCenterX = nx,
                                        normCenterY = ny,
                                        isStylusInput = isStylus,
                                        stylusPressure = event.pressure
                                    )
                                )
                            }
                            true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            pointerNorm = Offset(nx, ny)
                            isPointerActiveOrHovering = true
                            if (roiSelection.mode == RoiMode.CROSSHAIR) {
                                onRoiChange(
                                    roiSelection.copy(
                                        normCenterX = nx,
                                        normCenterY = ny,
                                        isStylusInput = isStylus,
                                        stylusPressure = event.pressure
                                    )
                                )
                            } else {
                                val anchor = dragAnchorNorm ?: Offset(nx, ny)
                                if (abs(nx - anchor.x) > 0.015f || abs(ny - anchor.y) > 0.015f) {
                                    onRoiChange(
                                        roiSelection.copy(
                                            normLeft = min(anchor.x, nx),
                                            normTop = min(anchor.y, ny),
                                            normRight = max(anchor.x, nx),
                                            normBottom = max(anchor.y, ny),
                                            isStylusInput = isStylus,
                                            stylusPressure = event.pressure
                                        )
                                    )
                                }
                            }
                            true
                        }

                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            isPointerActiveOrHovering = false
                            pointerNorm = null
                            dragAnchorNorm = null
                            true
                        }

                        else -> false
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cw = size.width
                val ch = size.height

                // 1. Draw First Video Frame
                if (imageBitmap != null) {
                    drawImage(
                        image = imageBitmap,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(imageBitmap.width, imageBitmap.height),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(cw.roundToInt(), ch.roundToInt())
                    )
                }

                // 2. Draw Active ROI Box or Precision Crosshair
                val clean = roiSelection.normalized()
                if (clean.mode == RoiMode.BOX) {
                    val left = clean.normLeft * cw
                    val top = clean.normTop * ch
                    val right = clean.normRight * cw
                    val bottom = clean.normBottom * ch

                    drawRect(
                        color = CyanPrimary.copy(alpha = 0.16f),
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top)
                    )
                    drawRect(
                        color = CyanPrimary,
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top),
                        style = Stroke(width = 2.2.dp.toPx())
                    )

                    // Precision corner brackets
                    val handleR = 4.5.dp.toPx()
                    listOf(
                        Offset(left, top),
                        Offset(right, top),
                        Offset(left, bottom),
                        Offset(right, bottom)
                    ).forEach { corner ->
                        drawCircle(color = AmberPeak, radius = handleR, center = corner)
                    }
                } else {
                    val cx = clean.normCenterX * cw
                    val cy = clean.normCenterY * ch
                    val arm = 18.dp.toPx()
                    drawCircle(
                        color = AmberPeak,
                        radius = 12.dp.toPx(),
                        center = Offset(cx, cy),
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawLine(
                        color = CyanPrimary,
                        start = Offset(cx - arm, cy),
                        end = Offset(cx + arm, cy),
                        strokeWidth = 2.dp.toPx()
                    )
                    drawLine(
                        color = CyanPrimary,
                        start = Offset(cx, cy - arm),
                        end = Offset(cx, cy + arm),
                        strokeWidth = 2.dp.toPx()
                    )
                }

                // 3. Draw Floating 4x Magnified Loupe when S Pen hovers or drags
                val pNorm = pointerNorm
                if (isPointerActiveOrHovering && pNorm != null && imageBitmap != null &&
                    imageBitmap.width >= 16 && imageBitmap.height >= 16
                ) {
                    val loupeSide = 112.dp.toPx()
                    val pointerPxX = pNorm.x * cw
                    val pointerPxY = pNorm.y * ch

                    // Offset loupe above the stylus tip; flip below if near top edge
                    val offsetY = if (pointerPxY - loupeSide - 28.dp.toPx() > 4f) {
                        pointerPxY - loupeSide - 24.dp.toPx()
                    } else {
                        (pointerPxY + 28.dp.toPx()).coerceAtMost(ch - loupeSide - 4f)
                    }
                    val offsetX = (pointerPxX - loupeSide * 0.5f)
                        .coerceIn(4f, max(4f, cw - loupeSide - 4f))

                    val srcPatchW = min(imageBitmap.width, max(16, imageBitmap.width / 8))
                    val srcPatchH = min(imageBitmap.height, max(16, imageBitmap.height / 8))
                    val targetBmpX = (pNorm.x * imageBitmap.width).roundToInt()
                    val targetBmpY = (pNorm.y * imageBitmap.height).roundToInt()

                    val srcLeft = (targetBmpX - srcPatchW / 2)
                        .coerceIn(0, imageBitmap.width - srcPatchW)
                    val srcTop = (targetBmpY - srcPatchH / 2)
                        .coerceIn(0, imageBitmap.height - srcPatchH)

                    val loupeRect = Rect(offsetX, offsetY, offsetX + loupeSide, offsetY + loupeSide)
                    val clipRounded = Path().apply {
                        addRoundRect(
                            androidx.compose.ui.geometry.RoundRect(
                                rect = loupeRect,
                                cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                            )
                        )
                    }

                    clipPath(clipRounded) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(offsetX, offsetY),
                            size = Size(loupeSide, loupeSide)
                        )
                        drawImage(
                            image = imageBitmap,
                            srcOffset = IntOffset(srcLeft, srcTop),
                            srcSize = IntSize(srcPatchW, srcPatchH),
                            dstOffset = IntOffset(offsetX.roundToInt(), offsetY.roundToInt()),
                            dstSize = IntSize(loupeSide.roundToInt(), loupeSide.roundToInt())
                        )

                        // Exact sub-patch reticle inside 4x loupe
                        val relX = ((targetBmpX - srcLeft).toFloat() / srcPatchW.toFloat())
                            .coerceIn(0f, 1f)
                        val relY = ((targetBmpY - srcTop).toFloat() / srcPatchH.toFloat())
                            .coerceIn(0f, 1f)
                        val reticleX = offsetX + relX * loupeSide
                        val reticleY = offsetY + relY * loupeSide

                        drawLine(
                            color = AmberPeak,
                            start = Offset(reticleX - 14.dp.toPx(), reticleY),
                            end = Offset(reticleX + 14.dp.toPx(), reticleY),
                            strokeWidth = 1.8.dp.toPx()
                        )
                        drawLine(
                            color = AmberPeak,
                            start = Offset(reticleX, reticleY - 14.dp.toPx()),
                            end = Offset(reticleX, reticleY + 14.dp.toPx()),
                            strokeWidth = 1.8.dp.toPx()
                        )
                    }

                    drawRoundRect(
                        color = CyanPrimary,
                        topLeft = Offset(offsetX, offsetY),
                        size = Size(loupeSide, loupeSide),
                        cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                        style = Stroke(width = 2.5.dp.toPx())
                    )
                }
            }

            // Bottom pixel telemetry pill
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(8.dp)
            ) {
                val readout = if (roiSelection.mode == RoiMode.BOX) {
                    "ROI Crop: ${alignedCrop.width}×${alignedCrop.height} px @ (${alignedCrop.left}, ${alignedCrop.top})"
                } else {
                    val px = (roiSelection.normCenterX * uprightWidth).roundToInt()
                    val py = (roiSelection.normCenterY * uprightHeight).roundToInt()
                    "Probe: ($px, $py) px  •  4K Crop Patch: ${alignedCrop.width}×${alignedCrop.height}"
                }
                Text(
                    text = readout,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}
