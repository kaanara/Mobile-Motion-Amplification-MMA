package com.mma.motionamp.processing

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.mma.motionamp.domain.model.AlignedPixelRect
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.nativebridge.NativeEvmBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max

/**
 * Streams luma/green frames sequentially via Android MediaCodec over the trimmed clip window,
 * caches precomputed ROI sub-cell byte offsets across frames, accumulates into a flat primitive
 * FloatArray without per-frame heap allocations, and runs native C++ ensemble FFT analysis.
 */
object RoiSignalExtractor {

    private const val SUB_SAMPLES = 3
    private const val SUB_CELL_SAMPLES = SUB_SAMPLES * SUB_SAMPLES

    private class OffsetCache {
        var cropLeft = -1
        var cropTop = -1
        var effW = -1
        var effH = -1
        var yRowStride = -1
        var yPixelStride = -1
        var uRowStride = -1
        var uPixelStride = -1
        var vRowStride = -1
        var vPixelStride = -1
        var yOffsets = IntArray(0)
        var uOffsets = IntArray(0)
        var vOffsets = IntArray(0)

        fun ensureLumaOffsets(
            cLeft: Int, cTop: Int, w: Int, h: Int,
            yRS: Int, yPS: Int,
            rotationDegrees: Int, uprightRect: AlignedPixelRect, gridDim: Int
        ): IntArray {
            if (cropLeft == cLeft && cropTop == cTop && effW == w && effH == h &&
                yRowStride == yRS && yPixelStride == yPS && yOffsets.isNotEmpty()
            ) {
                return yOffsets
            }
            rebuild(cLeft, cTop, w, h, yRS, yPS, 0, 0, 0, 0, rotationDegrees, uprightRect, gridDim, false)
            return yOffsets
        }

        fun ensureYuvOffsets(
            cLeft: Int, cTop: Int, w: Int, h: Int,
            yRS: Int, yPS: Int, uRS: Int, uPS: Int, vRS: Int, vPS: Int,
            rotationDegrees: Int, uprightRect: AlignedPixelRect, gridDim: Int
        ) {
            if (cropLeft == cLeft && cropTop == cTop && effW == w && effH == h &&
                yRowStride == yRS && yPixelStride == yPS &&
                uRowStride == uRS && uPixelStride == uPS &&
                vRowStride == vRS && vPixelStride == vPS &&
                uOffsets.isNotEmpty()
            ) {
                return
            }
            rebuild(cLeft, cTop, w, h, yRS, yPS, uRS, uPS, vRS, vPS, rotationDegrees, uprightRect, gridDim, true)
        }

        private fun rebuild(
            cLeft: Int, cTop: Int, w: Int, h: Int,
            yRS: Int, yPS: Int, uRS: Int, uPS: Int, vRS: Int, vPS: Int,
            rotationDegrees: Int, uprightRect: AlignedPixelRect, gridDim: Int,
            includeChroma: Boolean
        ) {
            cropLeft = cLeft
            cropTop = cTop
            effW = w
            effH = h
            yRowStride = yRS
            yPixelStride = yPS
            uRowStride = uRS
            uPixelStride = uPS
            vRowStride = vRS
            vPixelStride = vPS

            val totalSamples = gridDim * gridDim * SUB_CELL_SAMPLES
            yOffsets = IntArray(totalSamples)
            if (includeChroma) {
                uOffsets = IntArray(totalSamples)
                vOffsets = IntArray(totalSamples)
            }

            val cellW = max(1f, uprightRect.width.toFloat() / gridDim)
            val cellH = max(1f, uprightRect.height.toFloat() / gridDim)
            var idx = 0
            for (gy in 0 until gridDim) {
                for (gx in 0 until gridDim) {
                    for (sy in 0 until SUB_SAMPLES) {
                        val uy = (uprightRect.top + (gy + (sy + 0.5f) / SUB_SAMPLES) * cellH).toInt()
                        for (sx in 0 until SUB_SAMPLES) {
                            val ux = (uprightRect.left + (gx + (sx + 0.5f) / SUB_SAMPLES) * cellW).toInt()
                            val (cx, cy) = uprightToCoded(ux, uy, w, h, rotationDegrees)
                            yOffsets[idx] = (cTop + cy) * yRS + (cLeft + cx) * yPS
                            if (includeChroma) {
                                val ucy = (cTop + cy) shr 1
                                val ucx = (cLeft + cx) shr 1
                                uOffsets[idx] = ucy * uRS + ucx * uPS
                                vOffsets[idx] = ucy * vRS + ucx * vPS
                            }
                            idx++
                        }
                    }
                }
            }
        }
    }

    /**
     * Maps an upright pixel `(ux, uy)` back to unrotated coded sensor pixel `(cx, cy)`.
     */
    fun uprightToCoded(
        ux: Int,
        uy: Int,
        codedWidth: Int,
        codedHeight: Int,
        rotationDegrees: Int
    ): Pair<Int, Int> {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val cx: Int
        val cy: Int
        when (rot) {
            90 -> {
                cx = uy
                cy = codedHeight - 1 - ux
            }
            180 -> {
                cx = codedWidth - 1 - ux
                cy = codedHeight - 1 - uy
            }
            270 -> {
                cx = codedWidth - 1 - uy
                cy = ux
            }
            else -> {
                cx = ux
                cy = uy
            }
        }
        return cx.coerceIn(0, max(0, codedWidth - 1)) to cy.coerceIn(0, max(0, codedHeight - 1))
    }

    suspend fun extractAndAnalyzeFft(
        context: Context,
        clip: VideoClipMeta,
        roi: RoiSelection,
        minSearchHz: Float = 0.8f,
        preferGreenChannel: Boolean = false,
        onProgress: (Float) -> Unit = {}
    ): FftResult? = withContext(Dispatchers.Default) {
        val gridDim = if (roi.mode == RoiMode.CROSSHAIR) 3 else 8
        val numCells = gridDim * gridDim
        val probeRect = roi.toFftProbePixelRect(clip.uprightWidth, clip.uprightHeight)

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null

        try {
            val localPath = clip.localFilePath
            if (!localPath.isNullOrBlank() && File(localPath).exists()) {
                extractor.setDataSource(localPath)
            } else {
                extractor.setDataSource(context, clip.uri, null)
            }

            var videoTrack = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (videoTrack < 0 || trackFormat == null) return@withContext null

            extractor.selectTrack(videoTrack)
            val startUs = clip.trimStartMs * 1_000L
            val endUs = clip.trimEndMs * 1_000L
            val totalDurationUs = max(1_000L, endUs - startUs)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            trackFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            decoder = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            var actualCodedW = clip.codedWidth
            var actualCodedH = clip.codedHeight
            var actualStride = clip.codedWidth

            var capacityFrames = max(64, clip.estimatedTrimmedFrames + 32)
            var flatSamples = FloatArray(capacityFrames * numCells)
            var frameCount = 0

            val offsetCache = OffsetCache()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgressMs = 0L

            while (!outputDone) {
                coroutineContext.ensureActive()

                while (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = decoder.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleSize < 0 || sampleTimeUs > endUs) {
                        decoder.queueInputBuffer(
                            inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                        extractor.advance()
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 2_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey("crop-left") && outFmt.containsKey("crop-right") &&
                            outFmt.containsKey("crop-top") && outFmt.containsKey("crop-bottom")
                        ) {
                            actualCodedW = (outFmt.getInteger("crop-right") - outFmt.getInteger("crop-left") + 1)
                                .coerceAtLeast(2)
                            actualCodedH = (outFmt.getInteger("crop-bottom") - outFmt.getInteger("crop-top") + 1)
                                .coerceAtLeast(2)
                        } else {
                            if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                actualCodedW = outFmt.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                actualCodedH = outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                        }
                        actualStride = if (outFmt.containsKey(MediaFormat.KEY_STRIDE)) {
                            outFmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(actualCodedW)
                        } else {
                            actualCodedW
                        }
                    }

                    outIdx >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val inWindow = bufferInfo.size > 0 &&
                            bufferInfo.presentationTimeUs >= startUs &&
                            bufferInfo.presentationTimeUs <= endUs

                        if (inWindow) {
                            if (frameCount >= capacityFrames) {
                                capacityFrames *= 2
                                flatSamples = flatSamples.copyOf(capacityFrames * numCells)
                            }
                            val dstBase = frameCount * numCells
                            var wroteFrame = false

                            val image = decoder.getOutputImage(outIdx)
                            if (image != null) {
                                try {
                                    wroteFrame = sampleGridInto(
                                        image = image,
                                        codedW = actualCodedW,
                                        codedH = actualCodedH,
                                        rotationDegrees = clip.rotationDegrees,
                                        uprightRect = probeRect,
                                        gridDim = gridDim,
                                        preferGreenChannel = preferGreenChannel,
                                        cache = offsetCache,
                                        dstFlat = flatSamples,
                                        dstOffset = dstBase
                                    )
                                } finally {
                                    image.close()
                                }
                            } else {
                                decoder.getOutputBuffer(outIdx)?.let { rawBuf ->
                                    val yOffsets = offsetCache.ensureLumaOffsets(
                                        0, 0, actualCodedW, actualCodedH, actualStride, 1,
                                        clip.rotationDegrees, probeRect, gridDim
                                    )
                                    sampleLumaOffsets(
                                        yBuf = rawBuf,
                                        yOffsets = yOffsets,
                                        numCells = numCells,
                                        dstFlat = flatSamples,
                                        dstOffset = dstBase
                                    )
                                    wroteFrame = true
                                }
                            }

                            if (wroteFrame) {
                                frameCount++
                            }

                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastProgressMs >= 33L) {
                                lastProgressMs = nowMs
                                val pct = ((bufferInfo.presentationTimeUs - startUs).toFloat() /
                                    totalDurationUs.toFloat()).coerceIn(0f, 1f)
                                onProgress(pct)
                            }
                        }

                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos || bufferInfo.presentationTimeUs > endUs) {
                            outputDone = true
                        }
                    }
                }
            }

            if (frameCount < 16) return@withContext null

            val totalEntries = frameCount * numCells
            val flat = if (totalEntries == flatSamples.size) {
                flatSamples
            } else {
                flatSamples.copyOf(totalEntries)
            }
            onProgress(1f)

            NativeEvmBridge.analyzeFft(
                flatCellTimeSeries = flat,
                numFrames = frameCount,
                numCells = numCells,
                sampleRateFps = clip.detectedFps,
                minSearchHz = minSearchHz
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun sampleGridInto(
        image: Image,
        codedW: Int,
        codedH: Int,
        rotationDegrees: Int,
        uprightRect: AlignedPixelRect,
        gridDim: Int,
        preferGreenChannel: Boolean,
        cache: OffsetCache,
        dstFlat: FloatArray,
        dstOffset: Int
    ): Boolean {
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val effW = minOf(codedW, crop.width().takeIf { it > 0 } ?: codedW)
        val effH = minOf(codedH, crop.height().takeIf { it > 0 } ?: codedH)
        val numCells = gridDim * gridDim

        if (!preferGreenChannel || image.planes.size < 3) {
            val yOffsets = cache.ensureLumaOffsets(
                cropLeft, cropTop, effW, effH, yPlane.rowStride, yPlane.pixelStride,
                rotationDegrees, uprightRect, gridDim
            )
            sampleLumaOffsets(yBuf, yOffsets, numCells, dstFlat, dstOffset)
            return true
        }

        // BT.601 Green-channel approximation for stronger rPPG skin-blood pulse SNR:
        // G ≈ Y - 0.344 * (U - 128) - 0.714 * (V - 128)
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        cache.ensureYuvOffsets(
            cropLeft, cropTop, effW, effH,
            yPlane.rowStride, yPlane.pixelStride,
            uPlane.rowStride, uPlane.pixelStride,
            vPlane.rowStride, vPlane.pixelStride,
            rotationDegrees, uprightRect, gridDim
        )

        val yOffsets = cache.yOffsets
        val uOffsets = cache.uOffsets
        val vOffsets = cache.vOffsets
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        var sIdx = 0
        for (cell in 0 until numCells) {
            var sum = 0f
            var count = 0
            for (s in 0 until SUB_CELL_SAMPLES) {
                val yOff = yOffsets[sIdx]
                val uOff = uOffsets[sIdx]
                val vOff = vOffsets[sIdx]
                sIdx++
                if (yOff in 0 until yLimit) {
                    val yVal = (yBuf.get(yOff).toInt() and 0xFF).toFloat()
                    val uVal = if (uOff in 0 until uLimit) (uBuf.get(uOff).toInt() and 0xFF) - 128f else 0f
                    val vVal = if (vOff in 0 until vLimit) (vBuf.get(vOff).toInt() and 0xFF) - 128f else 0f
                    sum += (yVal - 0.344f * uVal - 0.714f * vVal).coerceIn(0f, 255f)
                    count++
                }
            }
            dstFlat[dstOffset + cell] = if (count > 0) sum / count else 0f
        }
        return true
    }

    private fun sampleLumaOffsets(
        yBuf: ByteBuffer,
        yOffsets: IntArray,
        numCells: Int,
        dstFlat: FloatArray,
        dstOffset: Int
    ) {
        val limit = yBuf.limit()
        var sIdx = 0
        for (cell in 0 until numCells) {
            var sum = 0f
            var count = 0
            for (s in 0 until SUB_CELL_SAMPLES) {
                val off = yOffsets[sIdx++]
                if (off in 0 until limit) {
                    sum += (yBuf.get(off).toInt() and 0xFF).toFloat()
                    count++
                }
            }
            dstFlat[dstOffset + cell] = if (count > 0) sum / count else 0f
        }
    }
}
