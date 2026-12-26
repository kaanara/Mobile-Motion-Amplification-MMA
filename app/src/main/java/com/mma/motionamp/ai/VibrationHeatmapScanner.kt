package com.mma.motionamp.ai

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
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
 * Scans the entire upright video frame across a spatial tile grid (12x10 or 10x12) via sequential
 * low-RAM MediaCodec decoding and native C++ Welch/Hann FFT to automatically pinpoint the
 * strongest vibrating region and detect scene-wide lighting flicker.
 */
object VibrationHeatmapScanner {

    private const val MAX_SCAN_FRAMES = 360
    private const val SUB_CELLS_PER_TILE = 4 // 2x2 sub-cells per tile prevents edge cancellation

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

            val frames = ArrayList<FloatArray>(MAX_SCAN_FRAMES)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone && frames.size < MAX_SCAN_FRAMES) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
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
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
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

                        if (inWindow) {
                            val image = decoder.getOutputImage(outIdx)
                            if (image != null) {
                                try {
                                    frames.add(
                                        sampleGridFromImage(
                                            image = image,
                                            codedW = actualCodedW,
                                            codedH = actualCodedH,
                                            uprightW = clip.uprightWidth,
                                            uprightH = clip.uprightHeight,
                                            rotationDegrees = clip.rotationDegrees,
                                            cols = cols,
                                            rows = rows
                                        )
                                    )
                                } finally {
                                    image.close()
                                }
                            } else {
                                decoder.getOutputBuffer(outIdx)?.let { rawBuf ->
                                    frames.add(
                                        sampleGridFromPlane(
                                            yBuf = rawBuf,
                                            rowStride = actualStride,
                                            pixelStride = 1,
                                            cropLeft = 0,
                                            cropTop = 0,
                                            codedW = actualCodedW,
                                            codedH = actualCodedH,
                                            uprightW = clip.uprightWidth,
                                            uprightH = clip.uprightHeight,
                                            rotationDegrees = clip.rotationDegrees,
                                            cols = cols,
                                            rows = rows
                                        )
                                    )
                                }
                            }
                            val pct = ((bufferInfo.presentationTimeUs - startUs).toFloat() / totalDurUs.toFloat())
                                .coerceIn(0f, 0.95f)
                            onProgress(pct)
                        }

                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos || bufferInfo.presentationTimeUs > endUs) {
                            outputDone = true
                        }
                    }
                }
            }

            if (frames.size < 16) return@withContext null

            val flat = FloatArray(frames.size * totalColsPerFrame)
            for (f in frames.indices) {
                System.arraycopy(frames[f], 0, flat, f * totalColsPerFrame, totalColsPerFrame)
            }
            onProgress(1f)

            NativeEvmBridge.analyzeHeatmapGrid(
                flatTileCellSeries = flat,
                numFrames = frames.size,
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

    private fun sampleGridFromImage(
        image: Image,
        codedW: Int,
        codedH: Int,
        uprightW: Int,
        uprightH: Int,
        rotationDegrees: Int,
        cols: Int,
        rows: Int
    ): FloatArray {
        val yPlane = image.planes[0]
        val crop = image.cropRect
        return sampleGridFromPlane(
            yBuf = yPlane.buffer,
            rowStride = yPlane.rowStride,
            pixelStride = yPlane.pixelStride,
            cropLeft = crop.left.coerceAtLeast(0),
            cropTop = crop.top.coerceAtLeast(0),
            codedW = minOf(codedW, crop.width().takeIf { it > 0 } ?: codedW),
            codedH = minOf(codedH, crop.height().takeIf { it > 0 } ?: codedH),
            uprightW = uprightW,
            uprightH = uprightH,
            rotationDegrees = rotationDegrees,
            cols = cols,
            rows = rows
        )
    }

    private fun sampleGridFromPlane(
        yBuf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        codedW: Int,
        codedH: Int,
        uprightW: Int,
        uprightH: Int,
        rotationDegrees: Int,
        cols: Int,
        rows: Int
    ): FloatArray {
        val limit = yBuf.limit()
        val out = FloatArray(cols * rows * SUB_CELLS_PER_TILE)
        val tileW = max(2f, uprightW.toFloat() / cols)
        val tileH = max(2f, uprightH.toFloat() / rows)

        var idx = 0
        for (ty in 0 until rows) {
            for (tx in 0 until cols) {
                // 2x2 sub-cells per tile
                for (sy in 0 until 2) {
                    val uy = (ty * tileH + ((sy + 0.5f) / 2f) * tileH).toInt()
                    for (sx in 0 until 2) {
                        val ux = (tx * tileW + ((sx + 0.5f) / 2f) * tileW).toInt()
                        val (cx, cy) = RoiSignalExtractor.uprightToCoded(ux, uy, codedW, codedH, rotationDegrees)
                        val offset = (cropTop + cy) * rowStride + (cropLeft + cx) * pixelStride
                        out[idx++] = if (offset in 0 until limit) {
                            (yBuf.get(offset).toInt() and 0xFF).toFloat()
                        } else {
                            0f
                        }
                    }
                }
            }
        }
        return out
    }
}
