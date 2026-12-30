package com.mma.motionamp.ai

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.nativebridge.NativeEvmBridge
import com.mma.motionamp.processing.RoiSignalExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max

/**
 * Scans the entire upright video frame across a spatial tile grid (12x10 or 10x12) via greedy
 * sequential MediaCodec decoding, cached sub-cell offsets, flat primitive buffering, and
 * multi-core C++ Welch/Hann FFT to pinpoint vibration hotspots and global lighting flicker.
 */
object VibrationHeatmapScanner {

    private const val MAX_SCAN_FRAMES = 360
    private const val SUB_CELLS_PER_TILE = 4 // 2x2 sub-cells per tile prevents edge cancellation

    private class HeatmapOffsetCache(
        private val uprightW: Int,
        private val uprightH: Int,
        private val rotationDegrees: Int,
        private val cols: Int,
        private val rows: Int
    ) {
        private var cropLeft = -1
        private var cropTop = -1
        private var effW = -1
        private var effH = -1
        private var rowStride = -1
        private var pixelStride = -1
        var offsets = IntArray(0)
            private set

        fun ensure(cLeft: Int, cTop: Int, w: Int, h: Int, rs: Int, ps: Int): IntArray {
            if (cropLeft == cLeft && cropTop == cTop && effW == w && effH == h &&
                rowStride == rs && pixelStride == ps && offsets.isNotEmpty()
            ) {
                return offsets
            }
            cropLeft = cLeft
            cropTop = cTop
            effW = w
            effH = h
            rowStride = rs
            pixelStride = ps

            val out = IntArray(cols * rows * SUB_CELLS_PER_TILE)
            val tileW = max(2f, uprightW.toFloat() / cols)
            val tileH = max(2f, uprightH.toFloat() / rows)
            var idx = 0
            for (ty in 0 until rows) {
                for (tx in 0 until cols) {
                    for (sy in 0 until 2) {
                        val uy = (ty * tileH + ((sy + 0.5f) / 2f) * tileH).toInt()
                        for (sx in 0 until 2) {
                            val ux = (tx * tileW + ((sx + 0.5f) / 2f) * tileW).toInt()
                            val (cx, cy) = RoiSignalExtractor.uprightToCoded(ux, uy, w, h, rotationDegrees)
                            out[idx++] = (cTop + cy) * rs + (cLeft + cx) * ps
                        }
                    }
                }
            }
            offsets = out
            return out
        }
    }

    suspend fun scanClipHeatmap(
        context: Context,
        clip: VideoClipMeta,
        minSearchHz: Float = 0.8f,
        onProgress: (Float) -> Unit = {}
    ): VibrationHeatmapResult? = withContext(Dispatchers.Default) {
        val isLandscape = clip.uprightWidth >= clip.uprightHeight
        val cols = if (isLandscape) 12 else 10
        val rows = if (isLandscape) 10 else 12
        val numTiles = cols * rows
        val totalColsPerFrame = numTiles * SUB_CELLS_PER_TILE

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
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                    videoTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (videoTrack < 0 || trackFormat == null) return@withContext null

            extractor.selectTrack(videoTrack)
            val startUs = clip.trimStartMs * 1_000L
            val maxScanWindowUs = (360f / clip.detectedFps.coerceAtLeast(15f) * 1_000_000L).toLong()
            val endUs = minOf(clip.trimEndMs * 1_000L, startUs + maxOf(1_500_000L, maxScanWindowUs))
            val totalDurUs = max(1_000L, endUs - startUs)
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

            val flatSamples = FloatArray(MAX_SCAN_FRAMES * totalColsPerFrame)
            var frameCount = 0
            val offsetCache = HeatmapOffsetCache(
                uprightW = clip.uprightWidth,
                uprightH = clip.uprightHeight,
                rotationDegrees = clip.rotationDegrees,
                cols = cols,
                rows = rows
            )

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgressMs = 0L

            while (!outputDone && frameCount < MAX_SCAN_FRAMES) {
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
                        val fmt = decoder.outputFormat
                        if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right") &&
                            fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")
                        ) {
                            actualCodedW = (fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1)
                                .coerceAtLeast(2)
                            actualCodedH = (fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1)
                                .coerceAtLeast(2)
                        } else {
                            if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                actualCodedW = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                actualCodedH = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                        }
                        actualStride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) {
                            fmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(actualCodedW)
                        } else {
                            actualCodedW
                        }
                    }

                    outIdx >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val inWindow = bufferInfo.size > 0 &&
                            bufferInfo.presentationTimeUs >= startUs &&
                            bufferInfo.presentationTimeUs <= endUs

                        if (inWindow && frameCount < MAX_SCAN_FRAMES) {
                            val dstOffset = frameCount * totalColsPerFrame
                            val image = decoder.getOutputImage(outIdx)
                            var wroteFrame = false
                            if (image != null) {
                                try {
                                    sampleGridFromImageInto(
                                        image = image,
                                        codedW = actualCodedW,
                                        codedH = actualCodedH,
                                        cache = offsetCache,
                                        dstFlat = flatSamples,
                                        dstOffset = dstOffset
                                    )
                                    wroteFrame = true
                                } finally {
                                    image.close()
                                }
                            } else {
                                decoder.getOutputBuffer(outIdx)?.let { rawBuf ->
                                    val offsets = offsetCache.ensure(
                                        0, 0, actualCodedW, actualCodedH, actualStride, 1
                                    )
                                    sampleOffsetsInto(rawBuf, offsets, flatSamples, dstOffset)
                                    wroteFrame = true
                                }
                            }

                            if (wroteFrame) {
                                frameCount++
                            }

                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastProgressMs >= 33L) {
                                lastProgressMs = nowMs
                                val pct = ((bufferInfo.presentationTimeUs - startUs).toFloat() / totalDurUs.toFloat())
                                    .coerceIn(0f, 0.95f)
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

            val flat = if (frameCount == MAX_SCAN_FRAMES) {
                flatSamples
            } else {
                flatSamples.copyOf(frameCount * totalColsPerFrame)
            }
            onProgress(1f)

            NativeEvmBridge.analyzeHeatmapGrid(
                flatTileCellSeries = flat,
                numFrames = frameCount,
                cols = cols,
                rows = rows,
                cellsPerTile = SUB_CELLS_PER_TILE,
                sampleRateFps = clip.detectedFps,
                minSearchHz = minSearchHz
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun sampleGridFromImageInto(
        image: Image,
        codedW: Int,
        codedH: Int,
        cache: HeatmapOffsetCache,
        dstFlat: FloatArray,
        dstOffset: Int
    ) {
        val yPlane = image.planes[0]
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val effW = minOf(codedW, crop.width().takeIf { it > 0 } ?: codedW)
        val effH = minOf(codedH, crop.height().takeIf { it > 0 } ?: codedH)
        val offsets = cache.ensure(
            cropLeft, cropTop, effW, effH, yPlane.rowStride, yPlane.pixelStride
        )
        sampleOffsetsInto(yPlane.buffer, offsets, dstFlat, dstOffset)
    }

    private fun sampleOffsetsInto(
        yBuf: ByteBuffer,
        offsets: IntArray,
        dstFlat: FloatArray,
        dstOffset: Int
    ) {
        val limit = yBuf.limit()
        for (i in offsets.indices) {
            val off = offsets[i]
            dstFlat[dstOffset + i] = if (off in 0 until limit) {
                (yBuf.get(off).toInt() and 0xFF).toFloat()
            } else {
                0f
            }
        }
    }
}
