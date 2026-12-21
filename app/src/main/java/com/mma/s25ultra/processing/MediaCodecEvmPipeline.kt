package com.mma.s25ultra.processing

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.mma.s25ultra.domain.model.AlignedPixelRect
import com.mma.s25ultra.domain.model.EvmParams
import com.mma.s25ultra.domain.model.EvmRenderOutput
import com.mma.s25ultra.domain.model.ProcessingResolutionMode
import com.mma.s25ultra.domain.model.RoiSelection
import com.mma.s25ultra.domain.model.VideoClipMeta
import com.mma.s25ultra.nativebridge.NativeEvmBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class EvmProgressSnapshot(
    val percent: Int,
    val processedFrames: Int,
    val estimatedTotalFrames: Int,
    val throughputFps: Float,
    val activeBackend: String
)

/**
 * Low-RAM streaming Eulerian Video Magnification pipeline:
 *
 *   MediaExtractor -> MediaCodec (YUV_420_888 Hardware Decode)
 *     -> Direct I420 ByteBuffer -> JNI C++20 (Adreno 830 Vulkan Compute / OpenCV NEON)
 *     -> Direct I420 ByteBuffer -> MediaCodec (HEVC / AVC Hardware Encode)
 *     -> MediaMuxer (MP4 in app storage)
 *
 * Never loads more than a single frame in memory, keeping total native RAM < 70 MB (CPU)
 * or < 220 MB unified GPU memory (Vulkan) across arbitrarily long high-FPS videos.
 */
object MediaCodecEvmPipeline {

    private const val TAG = "MediaCodecEvmPipeline"

    data class TargetDimensions(
        val enableCrop: Boolean,
        val cropRect: AlignedPixelRect,
        val outWidth: Int,
        val outHeight: Int
    )

    /**
     * Resolves 16/32-pixel aligned output dimensions for 720p, 1080p, or 4K ROI Crop modes.
     */
    fun resolveTargetDimensions(
        uprightWidth: Int,
        uprightHeight: Int,
        mode: ProcessingResolutionMode,
        roi: RoiSelection
    ): TargetDimensions {
        if (mode == ProcessingResolutionMode.ROI_4K_CROP) {
            val crop = roi.toAlignedPixelRect(
                frameWidth = uprightWidth,
                frameHeight = uprightHeight,
                alignment = 32,
                minDimension = 128
            )
            return TargetDimensions(
                enableCrop = true,
                cropRect = crop,
                outWidth = crop.width,
                outHeight = crop.height
            )
        }

        val longEdge = max(uprightWidth, uprightHeight).coerceAtLeast(16)
        val scale = min(1.0f, mode.targetLongEdge.toFloat() / longEdge.toFloat())
        // Align to 16 px for hardware HEVC/AVC macroblocks & multi-level pyramid stability
        val outW = (((uprightWidth * scale).roundToInt() / 16) * 16).coerceAtLeast(128)
        val outH = (((uprightHeight * scale).roundToInt() / 16) * 16).coerceAtLeast(128)
        return TargetDimensions(
            enableCrop = false,
            cropRect = AlignedPixelRect(0, 0, uprightWidth, uprightHeight),
            outWidth = outW,
            outHeight = outH
        )
    }

    suspend fun processClip(
        context: Context,
        clip: VideoClipMeta,
        params: EvmParams,
        roi: RoiSelection,
        outputFile: File,
        onProgress: suspend (EvmProgressSnapshot) -> Unit
    ): EvmRenderOutput = withContext(Dispatchers.Default) {
        val clampedParams = params.clampedToVideoFps(clip.detectedFps)
        val targetDims = resolveTargetDimensions(
            uprightWidth = clip.uprightWidth,
            uprightHeight = clip.uprightHeight,
            mode = clampedParams.resolutionMode,
            roi = roi
        )

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerTrackIndex = -1

        val startWallMs = System.currentTimeMillis()

        try {
            val localPath = clip.localFilePath
            if (!localPath.isNullOrBlank() && File(localPath).exists()) {
                extractor.setDataSource(localPath)
            } else {
                extractor.setDataSource(context, clip.uri, null)
            }

            var videoTrack = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    inputFormat = fmt
                    break
                }
            }
            require(videoTrack >= 0 && inputFormat != null) { "No video track found in selected clip" }

            extractor.selectTrack(videoTrack)
            val startUs = clip.trimStartMs * 1_000L
            val endUs = clip.trimEndMs * 1_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val codedW = inputFormat.getInteger(MediaFormat.KEY_WIDTH)
            val codedH = inputFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            inputFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            NativeEvmBridge.Session(
                srcWidth = codedW,
                srcHeight = codedH,
                rotationDegrees = clip.rotationDegrees,
                enableCrop = targetDims.enableCrop,
                cropLeft = targetDims.cropRect.left,
                cropTop = targetDims.cropRect.top,
                cropWidth = targetDims.cropRect.width,
                cropHeight = targetDims.cropRect.height,
                outWidth = targetDims.outWidth,
                outHeight = targetDims.outHeight,
                fps = clip.detectedFps,
                lowHz = clampedParams.lowHz,
                highHz = clampedParams.highHz,
                alpha = clampedParams.alpha,
                pyramidLevels = clampedParams.pyramidLevels,
                chromaAttenuation = clampedParams.chromaAttenuation,
                lambdaCutoff = clampedParams.spatialLambdaCutoff,
                preferVulkan = clampedParams.useVulkanAdreno
            ).use { nativeSession ->
                check(nativeSession.isValid) { "Failed initializing native C++ EVM engine" }

                decoder = MediaCodec.createDecoderByType(inputMime).apply {
                    configure(inputFormat, null, null, 0)
                    start()
                }

                val (configuredEncoder, encodedFps) = createHardwareEncoder(
                    width = targetDims.outWidth,
                    height = targetDims.outHeight,
                    requestedFps = clip.detectedFps
                )
                encoder = configuredEncoder

                outputFile.parentFile?.mkdirs()
                if (outputFile.exists()) outputFile.delete()
                // Output frames are already upright from OpenCv/Vulkan preprocess -> orientationHint = 0
                muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

                val inI420 = ByteBuffer.allocateDirect(YuvFrameConverter.i420ByteSize(codedW, codedH))
                val outI420 = ByteBuffer.allocateDirect(
                    YuvFrameConverter.i420ByteSize(targetDims.outWidth, targetDims.outHeight)
                )

                val decInfo = MediaCodec.BufferInfo()
                val encInfo = MediaCodec.BufferInfo()
                val timeoutUs = 10_000L

                var extractorDone = false
                var decoderDone = false
                var encoderEosQueued = false
                var encoderDone = false

                var processedFrames = 0
                val estimatedTotal = clip.estimatedTrimmedFrames.coerceAtLeast(1)
                val frameIntervalUs = (1_000_000.0 / encodedFps.toDouble()).toLong().coerceAtLeast(1_000L)

                onProgress(
                    EvmProgressSnapshot(
                        percent = 0,
                        processedFrames = 0,
                        estimatedTotalFrames = estimatedTotal,
                        throughputFps = 0f,
                        activeBackend = nativeSession.backendName
                    )
                )

                while (!encoderDone) {
                    coroutineContext.ensureActive()

                    // 1. Feed compressed packets into hardware decoder
                    if (!extractorDone) {
                        val inBufIdx = decoder!!.dequeueInputBuffer(timeoutUs)
                        if (inBufIdx >= 0) {
                            val inBuf = decoder!!.getInputBuffer(inBufIdx)!!
                            val size = extractor.readSampleData(inBuf, 0)
                            val ptsUs = extractor.sampleTime
                            if (size < 0 || ptsUs > endUs) {
                                decoder!!.queueInputBuffer(
                                    inBufIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                extractorDone = true
                            } else {
                                decoder!!.queueInputBuffer(inBufIdx, 0, size, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }

                    // 2. Drain decoded YUV_420_888 frame -> Native C++ EVM -> Feed hardware encoder
                    if (!decoderDone) {
                        val decOutIdx = decoder!!.dequeueOutputBuffer(decInfo, timeoutUs)
                        if (decOutIdx >= 0) {
                            val isDecEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val withinTrim = decInfo.size > 0 &&
                                decInfo.presentationTimeUs >= startUs &&
                                decInfo.presentationTimeUs <= endUs

                            if (withinTrim) {
                                val decodedImg = decoder!!.getOutputImage(decOutIdx)
                                if (decodedImg != null) {
                                    try {
                                        YuvFrameConverter.imageToPackedI420(
                                            image = decodedImg,
                                            width = codedW,
                                            height = codedH,
                                            dstI420 = inI420
                                        )
                                    } finally {
                                        decodedImg.close()
                                    }
                                    decoder!!.releaseOutputBuffer(decOutIdx, false)

                                    val ok = nativeSession.processFrameI420(inI420, outI420)
                                    check(ok) { "Native EVM frame processing failed at frame $processedFrames" }

                                    val outPtsUs = processedFrames.toLong() * frameIntervalUs
                                    queueFrameToEncoder(
                                        encoder = encoder!!,
                                        outI420 = outI420,
                                        width = targetDims.outWidth,
                                        height = targetDims.outHeight,
                                        ptsUs = outPtsUs,
                                        encInfo = encInfo,
                                        onDrain = { buf, info ->
                                            if (muxerStarted) {
                                                muxer!!.writeSampleData(muxerTrackIndex, buf, info)
                                            }
                                        },
                                        onFormatChanged = { newFmt ->
                                            if (!muxerStarted) {
                                                muxerTrackIndex = muxer!!.addTrack(newFmt)
                                                muxer!!.start()
                                                muxerStarted = true
                                            }
                                        }
                                    )

                                    processedFrames++
                                    val elapsedSec = ((System.currentTimeMillis() - startWallMs) / 1000f)
                                        .coerceAtLeast(0.05f)
                                    val pct = ((processedFrames.toFloat() / estimatedTotal.toFloat()) * 99f)
                                        .roundToInt()
                                        .coerceIn(1, 99)

                                    if (processedFrames == 1 || processedFrames % 4 == 0) {
                                        onProgress(
                                            EvmProgressSnapshot(
                                                percent = pct,
                                                processedFrames = processedFrames,
                                                estimatedTotalFrames = max(estimatedTotal, processedFrames),
                                                throughputFps = processedFrames / elapsedSec,
                                                activeBackend = nativeSession.backendName
                                            )
                                        )
                                    }
                                } else {
                                    decoder!!.releaseOutputBuffer(decOutIdx, false)
                                }
                            } else {
                                decoder!!.releaseOutputBuffer(decOutIdx, false)
                            }

                            if (isDecEos || decInfo.presentationTimeUs > endUs) {
                                decoderDone = true
                            }
                        }
                    }

                    // 3. Signal EOS to hardware encoder once decoder finishes trimmed window
                    if (decoderDone && !encoderEosQueued) {
                        val encInIdx = encoder!!.dequeueInputBuffer(timeoutUs)
                        if (encInIdx >= 0) {
                            encoder!!.queueInputBuffer(
                                encInIdx,
                                0,
                                0,
                                processedFrames.toLong() * frameIntervalUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            encoderEosQueued = true
                        }
                    }

                    // 4. Drain encoded packets into MediaMuxer
                    var draining = true
                    while (draining && !encoderDone) {
                        val encOutIdx = encoder!!.dequeueOutputBuffer(encInfo, if (encoderEosQueued) timeoutUs else 0L)
                        when {
                            encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                            encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (!muxerStarted) {
                                    muxerTrackIndex = muxer!!.addTrack(encoder!!.outputFormat)
                                    muxer!!.start()
                                    muxerStarted = true
                                }
                            }
                            encOutIdx >= 0 -> {
                                val outBuf = encoder!!.getOutputBuffer(encOutIdx)
                                val isCodecConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (!isCodecConfig && encInfo.size > 0 && outBuf != null && muxerStarted) {
                                    outBuf.position(encInfo.offset)
                                    outBuf.limit(encInfo.offset + encInfo.size)
                                    muxer!!.writeSampleData(muxerTrackIndex, outBuf, encInfo)
                                }
                                val isEncEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                encoder!!.releaseOutputBuffer(encOutIdx, false)
                                if (isEncEos) {
                                    encoderDone = true
                                }
                            }
                            else -> draining = false
                        }
                    }
                }

                val totalWallMs = (System.currentTimeMillis() - startWallMs).coerceAtLeast(1L)
                onProgress(
                    EvmProgressSnapshot(
                        percent = 100,
                        processedFrames = processedFrames,
                        estimatedTotalFrames = processedFrames,
                        throughputFps = processedFrames / (totalWallMs / 1000f),
                        activeBackend = nativeSession.backendName
                    )
                )

                EvmRenderOutput(
                    outputFilePath = outputFile.absolutePath,
                    sourceFilePathOrUri = clip.localFilePath ?: clip.uri.toString(),
                    width = targetDims.outWidth,
                    height = targetDims.outHeight,
                    encodedFps = encodedFps,
                    processedFrames = processedFrames,
                    elapsedMs = totalWallMs,
                    backendUsed = nativeSession.backendName,
                    paramsUsed = clampedParams,
                    roiUsed = roi
                )
            }
        } catch (t: Throwable) {
            if (outputFile.exists()) {
                runCatching { outputFile.delete() }
            }
            throw t
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private suspend fun queueFrameToEncoder(
        encoder: MediaCodec,
        outI420: ByteBuffer,
        width: Int,
        height: Int,
        ptsUs: Long,
        encInfo: MediaCodec.BufferInfo,
        onDrain: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
        onFormatChanged: (MediaFormat) -> Unit
    ) {
        while (true) {
            coroutineContext.ensureActive()
            val inIdx = encoder.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val inputImage = encoder.getInputImage(inIdx)
                if (inputImage != null) {
                    val frameSize = YuvFrameConverter.i420ByteSize(width, height)
                    try {
                        YuvFrameConverter.packedI420ToImage(outI420, width, height, inputImage)
                    } finally {
                        inputImage.close()
                    }
                    encoder.queueInputBuffer(inIdx, 0, frameSize, ptsUs, 0)
                } else {
                    val rawBuf = encoder.getInputBuffer(inIdx)!!
                    val written = YuvFrameConverter.packedI420ToNv12Buffer(outI420, width, height, rawBuf)
                    encoder.queueInputBuffer(inIdx, 0, written, ptsUs, 0)
                }
                return
            }

            // Drain encoder output while waiting for a free encoder input slot to avoid deadlock
            val outIdx = encoder.dequeueOutputBuffer(encInfo, 5_000L)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatChanged(encoder.outputFormat)
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && encInfo.size > 0 && outBuf != null) {
                        outBuf.position(encInfo.offset)
                        outBuf.limit(encInfo.offset + encInfo.size)
                        onDrain(outBuf, encInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                }
            }
        }
    }

    private fun createHardwareEncoder(
        width: Int,
        height: Int,
        requestedFps: Float
    ): Pair<MediaCodec, Float> {
        val pixels = width.toLong() * height.toLong()
        val candidates = listOf(
            MediaFormat.MIMETYPE_VIDEO_HEVC to requestedFps,
            MediaFormat.MIMETYPE_VIDEO_AVC to requestedFps,
            MediaFormat.MIMETYPE_VIDEO_HEVC to min(requestedFps, 60f),
            MediaFormat.MIMETYPE_VIDEO_AVC to min(requestedFps, 60f)
        )

        for ((mime, fps) in candidates) {
            val fpsInt = fps.roundToInt().coerceAtLeast(24)
            // Generous bitrate so amplified micro-motions are never smoothed away by quantization
            val bitrate = (pixels * fpsInt * 0.16).toInt().coerceIn(12_000_000, 85_000_000)
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fpsInt)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val created = runCatching {
                val codec = MediaCodec.createEncoderByType(mime)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                codec to fps
            }
            if (created.isSuccess) {
                return created.getOrThrow()
            } else {
                Log.w(TAG, "Encoder candidate $mime @ ${width}x${height} ${fpsInt}fps rejected; trying next")
            }
        }
        error("No compatible hardware video encoder found for ${width}x${height}")
    }
}
