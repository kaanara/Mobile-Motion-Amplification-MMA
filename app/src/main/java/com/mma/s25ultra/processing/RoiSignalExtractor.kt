package com.mma.s25ultra.processing

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import com.mma.s25ultra.domain.model.AlignedPixelRect
import com.mma.s25ultra.domain.model.FftResult
import com.mma.s25ultra.domain.model.RoiMode
import com.mma.s25ultra.domain.model.RoiSelection
import com.mma.s25ultra.domain.model.VideoClipMeta
import com.mma.s25ultra.nativebridge.NativeEvmBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Streams luma frames sequentially via Android MediaCodec over the trimmed clip window
 * (without buffering full video frames in RAM), samples a spatial sub-cell grid inside
 * the S Pen ROI or Crosshair probe, and runs native C++ ensemble FFT spectrum analysis.
 */
object RoiSignalExtractor {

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

            val frameSamples = ArrayList<FloatArray>(clip.estimatedTrimmedFrames + 32)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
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
                if (outIdx >= 0) {
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val inWindow = bufferInfo.size > 0 &&
                        bufferInfo.presentationTimeUs >= startUs &&
                        bufferInfo.presentationTimeUs <= endUs

                    if (inWindow) {
                        val image = decoder.getOutputImage(outIdx)
                        if (image != null) {
                            try {
                                val cellValues = sampleLumaGrid(
                                    image = image,
                                    codedW = clip.codedWidth,
                                    codedH = clip.codedHeight,
                                    rotationDegrees = clip.rotationDegrees,
                                    uprightRect = probeRect,
                                    gridDim = gridDim
                                )
                                frameSamples.add(cellValues)
                            } finally {
                                image.close()
                            }
                        }
                        val pct = ((bufferInfo.presentationTimeUs - startUs).toFloat() /
                            totalDurationUs.toFloat()).coerceIn(0f, 1f)
                        onProgress(pct)
                    }

                    decoder.releaseOutputBuffer(outIdx, false)
                    if (isEos || bufferInfo.presentationTimeUs > endUs) {
                        outputDone = true
                    }
                }
            }

            val numFrames = frameSamples.size
            if (numFrames < 16) return@withContext null

            val flat = FloatArray(numFrames * numCells)
            for (f in 0 until numFrames) {
                System.arraycopy(frameSamples[f], 0, flat, f * numCells, numCells)
            }
            onProgress(1f)

            NativeEvmBridge.analyzeFft(
                flatCellTimeSeries = flat,
                numFrames = numFrames,
                numCells = numCells,
                sampleRateFps = clip.detectedFps
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun sampleLumaGrid(
        image: Image,
        codedW: Int,
        codedH: Int,
        rotationDegrees: Int,
        uprightRect: AlignedPixelRect,
        gridDim: Int
    ): FloatArray {
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val limit = yBuf.limit()

        val out = FloatArray(gridDim * gridDim)
        val cellW = max(1f, uprightRect.width.toFloat() / gridDim)
        val cellH = max(1f, uprightRect.height.toFloat() / gridDim)

        // Sample up to 4x4 points inside each sub-cell for low-noise spatial anti-aliasing
        val subSamples = 3
        for (gy in 0 until gridDim) {
            for (gx in 0 until gridDim) {
                var sum = 0f
                var count = 0
                for (sy in 0 until subSamples) {
                    val uy = (uprightRect.top + (gy + (sy + 0.5f) / subSamples) * cellH).toInt()
                    for (sx in 0 until subSamples) {
                        val ux = (uprightRect.left + (gx + (sx + 0.5f) / subSamples) * cellW).toInt()
                        val (cx, cy) = uprightToCoded(ux, uy, codedW, codedH, rotationDegrees)
                        val offset = cy * rowStride + cx * pixelStride
                        if (offset in 0 until limit) {
                            sum += (yBuf.get(offset).toInt() and 0xFF).toFloat()
                            count++
                        }
                    }
                }
                out[gy * gridDim + gx] = if (count > 0) sum / count else 0f
            }
        }
        return out
    }
}
