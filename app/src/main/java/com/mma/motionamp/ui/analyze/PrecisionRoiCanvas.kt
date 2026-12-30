package com.mma.motionamp.ui.analyze

import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CrimsonRec
import com.mma.motionamp.ui.theme.CyanContainer
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.EmeraldLock
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface2
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class BoxDragMode {
    NONE, DRAW_NEW, MOVE_BOX, RESIZE_TL, RESIZE_TR, RESIZE_BL, RESIZE_BR
}

/**
 * Device-agnostic precision ROI selector with Auto-Vibration Heatmap thermal overlay,
 * draggable L-bracket handles, finger + stylus 4× loupe, and parent scroll-lock.
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun PrecisionRoiCanvas(
    firstFrameBitmap: Bitmap?,
    uprightWidth: Int,
    uprightHeight: Int,
    roiSelection: RoiSelection,
    heatmapResult: VibrationHeatmapResult?,
    showHeatmapOverlay: Boolean,
    isScanningHeatmap: Boolean,
    heatmapProgress: Float,
    onRoiModeChange: (RoiMode) -> Unit,
    onRoiChange: (RoiSelection) -> Unit,
    onScanHeatmap: () -> Unit,
    onToggleHeatmap: (Boolean) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {}
) {
    val imageBitmap = remember(firstFrameBitmap) { firstFrameBitmap?.asImageBitmap() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var dragAnchorNorm by remember { mutableStateOf<Offset?>(null) }
    var boxDragStartRoi by remember { mutableStateOf<RoiSelection?>(null) }
    var boxDragMode by remember { mutableStateOf(BoxDragMode.NONE) }
    var pointerNorm by remember { mutableStateOf<Offset?>(null) }
    var isPointerActiveOrHovering by remember { mutableStateOf(false) }
    var activeInputIsStylus by remember { mutableStateOf(roiSelection.isStylusInput) }
    var lastStylusDetected by remember { mutableStateOf(roiSelection.isStylusInput) }
    var expandedViewport by remember { mutableStateOf(false) }

    val alignedCrop = remember(roiSelection, uprightWidth, uprightHeight) {
        roiSelection.toAlignedPixelRect(uprightWidth, uprightHeight)
    }

    val maxViewportHeight = if (expandedViewport) 580.dp else 420.dp

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RoiMode.entries.forEach { mode ->
                    FilterChip(
                        selected = roiSelection.mode == mode,
                        onClick = { onRoiModeChange(mode) },
                        label = { Text(mode.label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CyanContainer,
                            selectedLabelColor = CyanPrimary
                        )
                    )
                }

                // Auto-Vibration Hotspot Heatmap button
                Surface(
                    modifier = Modifier
                        .align(Alignment.CenterVertically)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !isScanningHeatmap) { onScanHeatmap() },
                    color = AmberPeak.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, AmberPeak.copy(alpha = 0.65f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.LocalFireDepartment,
                            contentDescription = null,
                            tint = AmberPeak,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (isScanningHeatmap) "Scanning..." else "Auto-ROI",
                            color = AmberPeak,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (heatmapResult != null) {
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onToggleHeatmap(!showHeatmapOverlay) },
                        color = if (showHeatmapOverlay) AmberPeak.copy(alpha = 0.2f) else Surface2,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(
                            1.dp,
                            if (showHeatmapOverlay) AmberPeak else SubtleBorder
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (showHeatmapOverlay) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                contentDescription = "Toggle Heatmap",
                                tint = if (showHeatmapOverlay) AmberPeak else MutedText,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = "Map",
                                color = if (showHeatmapOverlay) AmberPeak else MutedText,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { expandedViewport = !expandedViewport },
                    color = if (expandedViewport) CyanContainer else Surface2,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(
                        1.dp,
                        if (expandedViewport) CyanPrimary.copy(alpha = 0.65f) else SubtleBorder
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (expandedViewport) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            contentDescription = "Toggle Full Frame Height",
                            tint = if (expandedViewport) CyanPrimary else MutedText,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = if (expandedViewport) "Compact" else "Expand",
                            color = if (expandedViewport) CyanPrimary else MutedText,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Surface(
                    color = if (lastStylusDetected) {
                        EmeraldLock.copy(alpha = 0.16f)
                    } else {
                        CyanPrimary.copy(alpha = 0.12f)
                    },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(
                        1.dp,
                        if (lastStylusDetected) EmeraldLock.copy(alpha = 0.65f) else SubtleBorder
                    )
                ) {
                    Text(
                        text = if (lastStylusDetected) "STYLUS" else "4× LOUPE",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                        color = if (lastStylusDetected) EmeraldLock else CyanPrimary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (isScanningHeatmap) {
            LinearProgressIndicator(
                progress = { heatmapProgress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = AmberPeak,
                trackColor = Surface2
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxViewportHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF04060A)),
            contentAlignment = Alignment.Center
        ) {
            val (fittedW, fittedH) = computeFittedViewportSize(
                maxWidth = maxWidth.value,
                maxHeight = min(maxHeight.value, maxViewportHeight.value),
                videoWidth = uprightWidth,
                videoHeight = uprightHeight
            )

            Box(
                modifier = Modifier
                    .size(width = fittedW.dp, height = fittedH.dp)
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
                    activeInputIsStylus = isStylus
                    if (isStylus) lastStylusDetected = true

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
                            onDragActiveChange(true)
                            pointerNorm = Offset(nx, ny)
                            isPointerActiveOrHovering = true
                            dragAnchorNorm = Offset(nx, ny)
                            val clean = roiSelection.normalized()
                            boxDragStartRoi = clean

                            if (clean.mode == RoiMode.CROSSHAIR) {
                                onRoiChange(
                                    clean.copy(
                                        normCenterX = nx,
                                        normCenterY = ny,
                                        isStylusInput = isStylus,
                                        stylusPressure = event.pressure
                                    )
                                )
                            } else {
                                val hitRadius = if (isStylus) 0.06f else 0.09f
                                boxDragMode = when {
                                    hypot(nx - clean.normLeft, ny - clean.normTop) <= hitRadius -> BoxDragMode.RESIZE_TL
                                    hypot(nx - clean.normRight, ny - clean.normTop) <= hitRadius -> BoxDragMode.RESIZE_TR
                                    hypot(nx - clean.normLeft, ny - clean.normBottom) <= hitRadius -> BoxDragMode.RESIZE_BL
                                    hypot(nx - clean.normRight, ny - clean.normBottom) <= hitRadius -> BoxDragMode.RESIZE_BR
                                    nx in clean.normLeft..clean.normRight && ny in clean.normTop..clean.normBottom -> BoxDragMode.MOVE_BOX
                                    else -> BoxDragMode.DRAW_NEW
                                }
                            }
                            true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            pointerNorm = Offset(nx, ny)
                            isPointerActiveOrHovering = true
                            val anchor = dragAnchorNorm ?: Offset(nx, ny)
                            val startRoi = boxDragStartRoi ?: roiSelection.normalized()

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
                                when (boxDragMode) {
                                    BoxDragMode.RESIZE_TL -> onRoiChange(
                                        startRoi.copy(normLeft = nx, normTop = ny, isStylusInput = isStylus, stylusPressure = event.pressure)
                                    )
                                    BoxDragMode.RESIZE_TR -> onRoiChange(
                                        startRoi.copy(normRight = nx, normTop = ny, isStylusInput = isStylus, stylusPressure = event.pressure)
                                    )
                                    BoxDragMode.RESIZE_BL -> onRoiChange(
                                        startRoi.copy(normLeft = nx, normBottom = ny, isStylusInput = isStylus, stylusPressure = event.pressure)
                                    )
                                    BoxDragMode.RESIZE_BR -> onRoiChange(
                                        startRoi.copy(normRight = nx, normBottom = ny, isStylusInput = isStylus, stylusPressure = event.pressure)
                                    )
                                    BoxDragMode.MOVE_BOX -> {
                                        val bw = startRoi.normRight - startRoi.normLeft
                                        val bh = startRoi.normBottom - startRoi.normTop
                                        val newL = (startRoi.normLeft + (nx - anchor.x)).coerceIn(0f, 1f - bw)
                                        val newT = (startRoi.normTop + (ny - anchor.y)).coerceIn(0f, 1f - bh)
                                        onRoiChange(
                                            startRoi.copy(
                                                normLeft = newL,
                                                normTop = newT,
                                                normRight = newL + bw,
                                                normBottom = newT + bh,
                                                isStylusInput = isStylus,
                                                stylusPressure = event.pressure
                                            )
                                        )
                                    }
                                    BoxDragMode.DRAW_NEW, BoxDragMode.NONE -> {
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
                                }
                            }
                            true
                        }

                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            onDragActiveChange(false)
                            isPointerActiveOrHovering = false
                            pointerNorm = null
                            dragAnchorNorm = null
                            boxDragStartRoi = null
                            boxDragMode = BoxDragMode.NONE
                            true
                        }

                        else -> false
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cw = size.width
                val ch = size.height

                // 1. Upright Video First Frame
                if (imageBitmap != null) {
                    drawImage(
                        image = imageBitmap,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(imageBitmap.width, imageBitmap.height),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(cw.roundToInt(), ch.roundToInt())
                    )
                }

                // 2. Optional Auto-Vibration Thermal Heatmap Overlay
                if (heatmapResult != null && showHeatmapOverlay) {
                    val tileW = cw / heatmapResult.cols.toFloat()
                    val tileH = ch / heatmapResult.rows.toFloat()
                    for (ty in 0 until heatmapResult.rows) {
                        for (tx in 0 until heatmapResult.cols) {
                            val score = heatmapResult.scoreAt(tx, ty)
                            if (score >= 0.16f) {
                                val heatColor = when {
                                    score < 0.45f -> CyanPrimary.copy(alpha = score * 0.45f)
                                    score < 0.75f -> AmberPeak.copy(alpha = score * 0.50f)
                                    else -> CrimsonRec.copy(alpha = (score * 0.55f).coerceAtMost(0.62f))
                                }
                                drawRect(
                                    color = heatColor,
                                    topLeft = Offset(tx * tileW, ty * tileH),
                                    size = Size(tileW, tileH)
                                )
                            }
                        }
                    }
                }

                // 3. Active ROI Box (with L-bracket corners) or Crosshair
                val clean = roiSelection.normalized()
                if (clean.mode == RoiMode.BOX) {
                    val left = clean.normLeft * cw
                    val top = clean.normTop * ch
                    val right = clean.normRight * cw
                    val bottom = clean.normBottom * ch

                    drawRect(
                        color = CyanPrimary.copy(alpha = 0.12f),
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top)
                    )
                    drawRect(
                        color = CyanPrimary.copy(alpha = 0.9f),
                        topLeft = Offset(left, top),
                        size = Size(right - left, bottom - top),
                        style = Stroke(width = 1.6.dp.toPx())
                    )

                    val bracketLen = min(14.dp.toPx(), min((right - left) * 0.35f, (bottom - top) * 0.35f))
                    val strokeW = 3.2.dp.toPx()
                    drawLine(AmberPeak, Offset(left, top), Offset(left + bracketLen, top), strokeW)
                    drawLine(AmberPeak, Offset(left, top), Offset(left, top + bracketLen), strokeW)
                    drawLine(AmberPeak, Offset(right, top), Offset(right - bracketLen, top), strokeW)
                    drawLine(AmberPeak, Offset(right, top), Offset(right, top + bracketLen), strokeW)
                    drawLine(AmberPeak, Offset(left, bottom), Offset(left + bracketLen, bottom), strokeW)
                    drawLine(AmberPeak, Offset(left, bottom), Offset(left, bottom - bracketLen), strokeW)
                    drawLine(AmberPeak, Offset(right, bottom), Offset(right - bracketLen, bottom), strokeW)
                    drawLine(AmberPeak, Offset(right, bottom), Offset(right, bottom - bracketLen), strokeW)

                    val handleR = 4.dp.toPx()
                    listOf(
                        Offset(left, top), Offset(right, top),
                        Offset(left, bottom), Offset(right, bottom)
                    ).forEach { corner ->
                        drawCircle(color = AmberPeak, radius = handleR, center = corner)
                    }
                } else {
                    val cx = clean.normCenterX * cw
                    val cy = clean.normCenterY * ch
                    val arm = 20.dp.toPx()
                    drawCircle(
                        color = AmberPeak,
                        radius = 12.dp.toPx(),
                        center = Offset(cx, cy),
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawLine(CyanPrimary, Offset(cx - arm, cy), Offset(cx + arm, cy), 2.dp.toPx())
                    drawLine(CyanPrimary, Offset(cx, cy - arm), Offset(cx, cy + arm), 2.dp.toPx())
                }

                // 4. Floating 4× Magnified Loupe
                val pNorm = pointerNorm
                if (isPointerActiveOrHovering && pNorm != null && imageBitmap != null &&
                    imageBitmap.width >= 16 && imageBitmap.height >= 16
                ) {
                    val loupeSide = 112.dp.toPx()
                    val clearance = if (activeInputIsStylus) 24.dp.toPx() else 48.dp.toPx()
                    val pointerPxX = pNorm.x * cw
                    val pointerPxY = pNorm.y * ch

                    val offsetY = if (pointerPxY - loupeSide - clearance > 4f) {
                        pointerPxY - loupeSide - clearance
                    } else {
                        (pointerPxY + clearance).coerceAtMost(ch - loupeSide - 4f)
                    }
                    val offsetX = (pointerPxX - loupeSide * 0.5f)
                        .coerceIn(4f, max(4f, cw - loupeSide - 4f))

                    val srcPatchW = min(imageBitmap.width, max(16, imageBitmap.width / 8))
                    val srcPatchH = min(imageBitmap.height, max(16, imageBitmap.height / 8))
                    val targetBmpX = (pNorm.x * imageBitmap.width).roundToInt()
                    val targetBmpY = (pNorm.y * imageBitmap.height).roundToInt()
                    val srcLeft = (targetBmpX - srcPatchW / 2).coerceIn(0, imageBitmap.width - srcPatchW)
                    val srcTop = (targetBmpY - srcPatchH / 2).coerceIn(0, imageBitmap.height - srcPatchH)

                    val loupeRect = Rect(offsetX, offsetY, offsetX + loupeSide, offsetY + loupeSide)
                    val clipRounded = Path().apply {
                        addRoundRect(RoundRect(loupeRect, CornerRadius(14.dp.toPx(), 14.dp.toPx())))
                    }

                    clipPath(clipRounded) {
                        drawRect(Color.Black, Offset(offsetX, offsetY), Size(loupeSide, loupeSide))
                        drawImage(
                            image = imageBitmap,
                            srcOffset = IntOffset(srcLeft, srcTop),
                            srcSize = IntSize(srcPatchW, srcPatchH),
                            dstOffset = IntOffset(offsetX.roundToInt(), offsetY.roundToInt()),
                            dstSize = IntSize(loupeSide.roundToInt(), loupeSide.roundToInt())
                        )
                        val relX = ((targetBmpX - srcLeft).toFloat() / srcPatchW.toFloat()).coerceIn(0f, 1f)
                        val relY = ((targetBmpY - srcTop).toFloat() / srcPatchH.toFloat()).coerceIn(0f, 1f)
                        val reticleX = offsetX + relX * loupeSide
                        val reticleY = offsetY + relY * loupeSide
                        drawLine(AmberPeak, Offset(reticleX - 14.dp.toPx(), reticleY), Offset(reticleX + 14.dp.toPx(), reticleY), 1.8.dp.toPx())
                        drawLine(AmberPeak, Offset(reticleX, reticleY - 14.dp.toPx()), Offset(reticleX, reticleY + 14.dp.toPx()), 1.8.dp.toPx())
                    }

                    drawRoundRect(
                        color = CyanPrimary,
                        topLeft = Offset(offsetX, offsetY),
                        size = Size(loupeSide, loupeSide),
                        cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                        style = Stroke(width = 2.4.dp.toPx())
                    )
                }
            }
        }
        }

        // Bottom telemetry readout placed below the full video frame so corners remain unobstructed
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Surface2,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, SubtleBorder)
        ) {
            val readout = when {
                heatmapResult != null && showHeatmapOverlay ->
                    "Hotspot: ${"%.1f".format(heatmapResult.peakFrequencyHz)} Hz (+${"%.1f".format(heatmapResult.peakSnrDb)} dB) • ROI ${alignedCrop.width}×${alignedCrop.height}"
                roiSelection.mode == RoiMode.BOX ->
                    "ROI ${alignedCrop.width}×${alignedCrop.height} px • Drag corners or inside"
                else -> {
                    val px = (roiSelection.normCenterX * uprightWidth).roundToInt()
                    val py = (roiSelection.normCenterY * uprightHeight).roundToInt()
                    "Probe ($px, $py) px • Patch ${alignedCrop.width}×${alignedCrop.height}"
                }
            }
            Text(
                text = readout,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                color = Color.White,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

/**
 * Computes exact unclipped fitted `(width, height)` inside `[maxWidth, maxHeight]` preserving
 * true video aspect ratio without Compose `fillMaxWidth` + `heightIn(max)` conflicts.
 */
fun computeFittedViewportSize(
    maxWidth: Float,
    maxHeight: Float,
    videoWidth: Int,
    videoHeight: Int
): Pair<Float, Float> {
    val safeMaxW = maxWidth.coerceAtLeast(1f)
    val safeMaxH = maxHeight.coerceAtLeast(1f)
    val aspect = if (videoWidth > 0 && videoHeight > 0) {
        (videoWidth.toFloat() / videoHeight.toFloat()).coerceIn(0.20f, 5.0f)
    } else {
        16f / 9f
    }
    val heightAtMaxWidth = safeMaxW / aspect
    return if (heightAtMaxWidth <= safeMaxH) {
        safeMaxW to heightAtMaxWidth
    } else {
        (safeMaxH * aspect) to safeMaxH
    }
}
