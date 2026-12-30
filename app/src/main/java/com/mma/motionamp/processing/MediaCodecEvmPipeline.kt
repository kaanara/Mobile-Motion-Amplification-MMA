package com.mma.motionamp.processing

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.util.Log
import com.mma.motionamp.domain.model.AlignedPixelRect
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.EvmRenderOutput
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VideoClipMeta
import com.mma.motionamp.nativebridge.NativeEvmBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
 * Low-RAM streaming Eulerian Video Magnification pipeline compatible across Android 10+ OEMs:
 *
 *   MediaExtractor -> MediaCodec (YUV_420_888 Hardware Decode w/ cropRect + raw buffer fallback)
 *     -> Direct I420 ByteBuffer -> JNI C++20 (Portable Vulkan 1.0+ Compute / OpenCV SIMD CPU)
 *     -> Direct I420 ByteBuffer -> MediaCodecList-verified Encoder (HEVC / AVC HW -> SW fallback)
 *     -> MediaMuxer (MP4 in app storage)
 */
object MediaCodecEvmPipeline {

    private const val TAG = "MediaCodecEvmPipeline"
    private const val POOL_SLOTS = 3

    data class TargetDimensions(
        val enableCrop: Boolean,
        val cropRect: AlignedPixelRect,
        val outWidth: Int,
        val outHeight: Int
    )

    private data class ConfiguredEncoder(
        val codec: MediaCodec,
        val encodedFps: Float,
        val colorFormat: Int,
        val stride: Int,
        val sliceHeight: Int
    )

    /**
     * Resolves 16/32-pixel aligned output dimensions for 720p, 1080p, or native ROI Crop modes.
     */
    fun resolveTargetDimensions(
        uprightWidth: Int,
        uprightHeight: Int,
        mode: ProcessingResolutionMode,
        roi: RoiSelection
    ): TargetDimensions {
        if (mode == ProcessingResolutionMode.ROI_NATIVE_CROP) {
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

            var decCodedW = inputFormat.getInteger(MediaFormat.KEY_WIDTH)
            var decCodedH = inputFormat.getInteger(MediaFormat.KEY_HEIGHT)
            var decStride = decCodedW
            var decSliceH = decCodedH
            var decColorFmt = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            inputFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            NativeEvmBridge.Session(
                srcWidth = decCodedW,
                srcHeight = decCodedH,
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
                denoiseStrength = clampedParams.denoiseStrength.level,
                preferVulkan = clampedParams.useVulkanCompute
            ).use { nativeSession ->
                check(nativeSession.isValid) { "Failed initializing native C++ EVM engine" }

                val dec = MediaCodec.createDecoderByType(inputMime).apply {
                    configure(inputFormat, null, null, 0)
                    start()
                }
                decoder = dec

                val encConfig = createVerifiedEncoder(
                    width = targetDims.outWidth,
                    height = targetDims.outHeight,
                    requestedFps = clip.detectedFps
                )
                val enc = encConfig.codec
                encoder = enc

                outputFile.parentFile?.mkdirs()
                if (outputFile.exists()) outputFile.delete()
                val mux = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = mux

                val inI420Bytes = YuvFrameConverter.i420ByteSize(decCodedW, decCodedH)
                val outI420Bytes = YuvFrameConverter.i420ByteSize(targetDims.outWidth, targetDims.outHeight)
                val inSlots = Array(POOL_SLOTS) { ByteBuffer.allocateDirect(inI420Bytes) }
                val outSlots = Array(POOL_SLOTS) { ByteBuffer.allocateDirect(outI420Bytes) }

                val freeInCh = Channel<Int>(POOL_SLOTS)
                val readyInCh = Channel<Int>(POOL_SLOTS)
                val freeOutCh = Channel<Int>(POOL_SLOTS)
                val readyOutCh = Channel<Int>(POOL_SLOTS)
                repeat(POOL_SLOTS) { idx ->
                    freeInCh.trySend(idx)
                    freeOutCh.trySend(idx)
                }

                var processedFrames = 0
                val estimatedTotal = clip.estimatedTrimmedFrames.coerceAtLeast(1)
                val frameIntervalUs = (1_000_000.0 / encConfig.encodedFps.toDouble()).toLong().coerceAtLeast(1_000L)

                onProgress(
                    EvmProgressSnapshot(
                        percent = 0,
                        processedFrames = 0,
                        estimatedTotalFrames = estimatedTotal,
                        throughputFps = 0f,
                        activeBackend = nativeSession.backendName
                    )
                )

                coroutineScope {
                    // Stage 1: Hardware Decoder -> packed direct I420 input slot
                    launch(Dispatchers.Default) {
                        val decInfo = MediaCodec.BufferInfo()
                        var extractorDone = false
                        var decoderDone = false
                        try {
                            while (!decoderDone) {
                                coroutineContext.ensureActive()

                                while (!extractorDone) {
                                    val inBufIdx = dec.dequeueInputBuffer(0L)
                                    if (inBufIdx < 0) break
                                    val inBuf = dec.getInputBuffer(inBufIdx)!!
                                    val size = extractor.readSampleData(inBuf, 0)
                                    val ptsUs = extractor.sampleTime
                                    if (size < 0 || ptsUs > endUs) {
                                        dec.queueInputBuffer(
                                            inBufIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                        )
                                        extractorDone = true
                                    } else {
                                        dec.queueInputBuffer(inBufIdx, 0, size, ptsUs, 0)
                                        extractor.advance()
                                    }
                                }

                                val decOutIdx = dec.dequeueOutputBuffer(decInfo, 2_000L)
                                when {
                                    decOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                        val fmt = dec.outputFormat
                                        if (fmt.containsKey(MediaFormat.KEY_STRIDE)) {
                                            decStride = fmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(decCodedW)
                                        }
                                        if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
                                            decSliceH = fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(decCodedH)
                                        }
                                        if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
                                            decColorFmt = fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                                        }
                                    }

                                    decOutIdx >= 0 -> {
                                        val isDecEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                        val withinTrim = decInfo.size > 0 &&
                                            decInfo.presentationTimeUs >= startUs &&
                                            decInfo.presentationTimeUs <= endUs

                                        if (withinTrim) {
                                            val inSlot = freeInCh.receive()
                                            var haveFrame = false
                                            try {
                                                val decodedImg = dec.getOutputImage(decOutIdx)
                                                if (decodedImg != null) {
                                                    try {
                                                        YuvFrameConverter.imageToPackedI420(
                                                            image = decodedImg,
                                                            width = decCodedW,
                                                            height = decCodedH,
                                                            dstI420 = inSlots[inSlot]
                                                        )
                                                    } finally {
                                                        decodedImg.close()
                                                    }
                                                    haveFrame = true
                                                } else {
                                                    val rawBuf = dec.getOutputBuffer(decOutIdx)
                                                    if (rawBuf != null) {
                                                        YuvFrameConverter.rawYuvBufferToPackedI420(
                                                            srcBuffer = rawBuf,
                                                            width = decCodedW,
                                                            height = decCodedH,
                                                            stride = decStride,
                                                            sliceHeight = decSliceH,
                                                            colorFormat = decColorFmt,
                                                            dstI420 = inSlots[inSlot]
                                                        )
                                                        haveFrame = true
                                                    }
                                                }
                                            } finally {
                                                dec.releaseOutputBuffer(decOutIdx, false)
                                            }

                                            if (haveFrame) {
                                                readyInCh.send(inSlot)
                                            } else {
                                                freeInCh.trySend(inSlot)
                                            }
                                        } else {
                                            dec.releaseOutputBuffer(decOutIdx, false)
                                        }

                                        if (isDecEos || decInfo.presentationTimeUs > endUs) {
                                            decoderDone = true
                                        }
                                    }
                                }
                            }
                        } finally {
                            readyInCh.close()
                        }
                    }

                    // Stage 2: Native C++20 / Vulkan EVM Engine
                    launch(Dispatchers.Default) {
                        var lastReportMs = 0L
                        try {
                            for (inSlot in readyInCh) {
                                coroutineContext.ensureActive()
                                val outSlot = freeOutCh.receive()
                                val ok = try {
                                    nativeSession.processFrameI420(inSlots[inSlot], outSlots[outSlot])
                                } finally {
                                    freeInCh.trySend(inSlot)
                                }
                                if (!ok) {
                                    freeOutCh.trySend(outSlot)
                                    error("Native EVM frame processing failed at frame $processedFrames")
                                }
                                readyOutCh.send(outSlot)

                                processedFrames++
                                val nowMs = SystemClock.elapsedRealtime()
                                if (processedFrames == 1 || (nowMs - lastReportMs) >= 100L) {
                                    lastReportMs = nowMs
                                    val elapsedSec = ((System.currentTimeMillis() - startWallMs) / 1000f)
                                        .coerceAtLeast(0.05f)
                                    val pct = ((processedFrames.toFloat() / estimatedTotal.toFloat()) * 99f)
                                        .roundToInt()
                                        .coerceIn(1, 99)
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
                            }
                        } finally {
                            readyOutCh.close()
                        }
                    }

                    // Stage 3: Hardware Encoder + MediaMuxer
                    launch(Dispatchers.Default) {
                        val encInfo = MediaCodec.BufferInfo()
                        var encodedCount = 0
                        var encoderDone = false

                        val drainEncoderNonBlocking: (Long) -> Unit = { waitUs ->
                            var draining = true
                            while (draining && !encoderDone) {
                                val encOutIdx = enc.dequeueOutputBuffer(encInfo, waitUs)
                                when {
                                    encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                                    encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                        if (!muxerStarted) {
                                            muxerTrackIndex = mux.addTrack(enc.outputFormat)
                                            mux.start()
                                            muxerStarted = true
                                        }
                                    }
                                    encOutIdx >= 0 -> {
                                        val outBuf = enc.getOutputBuffer(encOutIdx)
                                        val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                        if (!isConfig && encInfo.size > 0 && outBuf != null && muxerStarted) {
                                            outBuf.position(encInfo.offset)
                                            outBuf.limit(encInfo.offset + encInfo.size)
                                            mux.writeSampleData(muxerTrackIndex, outBuf, encInfo)
                                        }
                                        val isEncEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                        enc.releaseOutputBuffer(encOutIdx, false)
                                        if (isEncEos) {
                                            encoderDone = true
                                        }
                                    }
                                    else -> draining = false
                                }
                            }
                        }

                        for (outSlot in readyOutCh) {
                            coroutineContext.ensureActive()
                            try {
                                val ptsUs = encodedCount.toLong() * frameIntervalUs
                                queueFrameToEncoder(
                                    encConfig = encConfig,
                                    outI420 = outSlots[outSlot],
                                    width = targetDims.outWidth,
                                    height = targetDims.outHeight,
                                    ptsUs = ptsUs,
                                    encInfo = encInfo,
                                    onDrain = { buf, info ->
                                        if (muxerStarted) {
                                            mux.writeSampleData(muxerTrackIndex, buf, info)
                                        }
                                    },
                                    onFormatChanged = { newFmt ->
                                        if (!muxerStarted) {
                                            muxerTrackIndex = mux.addTrack(newFmt)
                                            mux.start()
                                            muxerStarted = true
                                        }
                                    }
                                )
                                encodedCount++
                            } finally {
                                freeOutCh.trySend(outSlot)
                            }
                            drainEncoderNonBlocking(0L)
                        }

                        var eosQueued = false
                        while (!eosQueued) {
                            coroutineContext.ensureActive()
                            val encInIdx = enc.dequeueInputBuffer(5_000L)
                            if (encInIdx >= 0) {
                                enc.queueInputBuffer(
                                    encInIdx,
                                    0,
                                    0,
                                    encodedCount.toLong() * frameIntervalUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                eosQueued = true
                            } else {
                                drainEncoderNonBlocking(2_000L)
                            }
                        }

                        while (!encoderDone) {
                            coroutineContext.ensureActive()
                            drainEncoderNonBlocking(5_000L)
                        }
                    }
                }

                check(processedFrames > 0) {
                    "No video frames could be decoded in the selected trim window"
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
                    encodedFps = encConfig.encodedFps,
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
        encConfig: ConfiguredEncoder,
        outI420: ByteBuffer,
        width: Int,
        height: Int,
        ptsUs: Long,
        encInfo: MediaCodec.BufferInfo,
        onDrain: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
        onFormatChanged: (MediaFormat) -> Unit
    ) {
        val encoder = encConfig.codec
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
                    val written = YuvFrameConverter.packedI420ToEncoderBuffer(
                        srcI420 = outI420,
                        width = width,
                        height = height,
                        stride = encConfig.stride,
                        sliceHeight = encConfig.sliceHeight,
                        colorFormat = encConfig.colorFormat,
                        dstBuffer = rawBuf
                    )
                    encoder.queueInputBuffer(inIdx, 0, written, ptsUs, 0)
                }
                return
            }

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

    private fun createVerifiedEncoder(
        width: Int,
        height: Int,
        requestedFps: Float
    ): ConfiguredEncoder {
        val pixels = width.toLong() * height.toLong()
        val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder }

        val attemptLadder = listOf(
            Triple(MediaFormat.MIMETYPE_VIDEO_HEVC, requestedFps, false),
            Triple(MediaFormat.MIMETYPE_VIDEO_AVC, requestedFps, false),
            Triple(MediaFormat.MIMETYPE_VIDEO_HEVC, min(requestedFps, 60f), false),
            Triple(MediaFormat.MIMETYPE_VIDEO_AVC, min(requestedFps, 60f), false),
            Triple(MediaFormat.MIMETYPE_VIDEO_AVC, min(requestedFps, 30f), false),
            Triple(MediaFormat.MIMETYPE_VIDEO_AVC, min(requestedFps, 30f), true)
        ).distinctBy { Triple(it.first, it.second.roundToInt(), it.third) }

        for ((mime, fps, allowSoftware) in attemptLadder) {
            val fpsInt = fps.roundToInt().coerceAtLeast(15)
            val matchingCodecs = codecInfos
                .filter { info ->
                    (allowSoftware || !info.isSoftwareOnly) &&
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                }
                .sortedWith(compareBy { it.isSoftwareOnly })

            for (info in matchingCodecs) {
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val videoCaps = caps.videoCapabilities ?: continue
                if (!videoCaps.isSizeSupported(width, height)) continue

                val desiredBitrate = (pixels * fpsInt * 0.16).toInt().coerceIn(4_000_000, 80_000_000)
                val bitrate = desiredBitrate.coerceIn(
                    videoCaps.bitrateRange.lower,
                    videoCaps.bitrateRange.upper
                )
                val colorFormat = chooseColorFormat(caps)

                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fpsInt)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val created = runCatching {
                    val codec = MediaCodec.createByCodecName(info.name)
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    val inFmt = codec.inputFormat
                    val negColor = if (inFmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
                        inFmt.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                    } else {
                        colorFormat
                    }
                    val negStride = if (inFmt.containsKey(MediaFormat.KEY_STRIDE)) {
                        inFmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(width)
                    } else {
                        width
                    }
                    val negSliceH = if (inFmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
                        inFmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(height)
                    } else {
                        height
                    }
                    ConfiguredEncoder(codec, fps, negColor, negStride, negSliceH)
                }
                if (created.isSuccess) {
                    Log.i(TAG, "Selected encoder ${info.name} ($mime) for ${width}x${height} @ ${fpsInt}fps")
                    return created.getOrThrow()
                } else {
                    Log.w(TAG, "Encoder ${info.name} ($mime) rejected ${width}x${height}@${fpsInt}fps")
                }
            }
        }
        error("No compatible video encoder found for ${width}x${height}")
    }

    private fun chooseColorFormat(caps: MediaCodecInfo.CodecCapabilities): Int {
        val supported = caps.colorFormats
        return when {
            supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }
    }
}
