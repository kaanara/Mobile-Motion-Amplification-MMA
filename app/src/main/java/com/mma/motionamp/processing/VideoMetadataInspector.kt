package com.mma.motionamp.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.mma.motionamp.domain.model.VideoClipMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Extracts accurate video metadata (empirical capture FPS across 24–480 fps, coded dimensions,
 * rotation hint, duration, and upright first-frame Bitmap for precision ROI selection).
 */
object VideoMetadataInspector {

    private val STANDARD_FPS = listOf(480f, 240f, 120f, 90f, 60f, 50f, 30f, 25f, 24f)

    suspend fun inspect(
        context: Context,
        uri: Uri,
        localFile: File? = null,
        lensTag: String = "Imported Video",
        overrideFpsHint: Int? = null
    ): VideoClipMeta = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var codedWidth = 1920
        var codedHeight = 1080
        var rotationDegrees = 0
        var durationMs = 4_000L
        var metaFps = 0f
        var frameCountFps = 0f
        var firstFrame: Bitmap? = null

        try {
            if (localFile != null && localFile.exists()) {
                retriever.setDataSource(localFile.absolutePath)
            } else {
                retriever.setDataSource(context, uri)
            }

            codedWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 1920
            codedHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 1080
            rotationDegrees = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(100L) ?: 4_000L

            metaFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull() ?: 0f

            val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toIntOrNull() ?: 0
            if (frameCount > 10 && durationMs > 200L) {
                frameCountFps = snapFps(frameCount / (durationMs / 1000f))
            }

            firstFrame = extractBoundedUprightFrame(
                retriever = retriever,
                timeUs = 0L,
                codedWidth = codedWidth,
                codedHeight = codedHeight,
                rotationDegrees = rotationDegrees
            )
        } finally {
            runCatching { retriever.release() }
        }

        val empiricalFps = probeEmpiricalFpsViaExtractor(context, uri, localFile)
        val detectedFps = when {
            overrideFpsHint != null && overrideFpsHint > 0 -> overrideFpsHint.toFloat()
            metaFps >= 100f && empiricalFps < 100f -> metaFps
            empiricalFps > 10f -> empiricalFps
            metaFps > 10f -> metaFps
            frameCountFps > 10f -> frameCountFps
            else -> 30f
        }

        val displayName = localFile?.name ?: queryDisplayName(context, uri) ?: "vibration_clip.mp4"
        val defaultTrimEnd = minOf(durationMs, 5_000L)

        VideoClipMeta(
            uri = uri,
            localFilePath = localFile?.absolutePath,
            displayName = displayName,
            codedWidth = codedWidth,
            codedHeight = codedHeight,
            rotationDegrees = ((rotationDegrees % 360) + 360) % 360,
            detectedFps = detectedFps,
            durationMs = durationMs,
            trimStartMs = 0L,
            trimEndMs = defaultTrimEnd,
            lensTag = lensTag,
            firstFrameBitmap = firstFrame
        )
    }

    /**
     * Extracts a single upright preview Bitmap (bounded to 1920px long edge to keep UI memory low)
     * at [timeUs] for the Analyze ROI canvas, compensating if an OEM MediaMetadataRetriever omits rotation.
     */
    suspend fun extractPreviewFrameAt(
        context: Context,
        uri: Uri,
        localFile: File?,
        timeUs: Long,
        codedWidth: Int,
        codedHeight: Int,
        rotationDegrees: Int
    ): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            if (localFile != null && localFile.exists()) {
                retriever.setDataSource(localFile.absolutePath)
            } else {
                retriever.setDataSource(context, uri)
            }
            extractBoundedUprightFrame(
                retriever = retriever,
                timeUs = timeUs.coerceAtLeast(0L),
                codedWidth = codedWidth,
                codedHeight = codedHeight,
                rotationDegrees = rotationDegrees
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractBoundedUprightFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        codedWidth: Int,
        codedHeight: Int,
        rotationDegrees: Int
    ): Bitmap? {
        val maxEdge = 1920
        val longEdge = maxOf(codedWidth, codedHeight).coerceAtLeast(1)
        val raw = if (longEdge > maxEdge && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            val scale = maxEdge.toFloat() / longEdge.toFloat()
            val dstW = (codedWidth * scale).roundToInt().coerceAtLeast(64)
            val dstH = (codedHeight * scale).roundToInt().coerceAtLeast(64)
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                dstW,
                dstH
            )
        } else {
            null
        } ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.getFrameAtTime(timeUs)
            ?: return null

        val normRot = ((rotationDegrees % 360) + 360) % 360
        val expectsSwapped = normRot == 90 || normRot == 270
        val uprightW = if (expectsSwapped) codedHeight else codedWidth
        val uprightH = if (expectsSwapped) codedWidth else codedHeight

        val needsQuarterTurn = expectsSwapped &&
            uprightW != uprightH &&
            ((raw.width > raw.height) != (uprightW > uprightH))

        return if (needsQuarterTurn) {
            val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also { rotated ->
                if (rotated !== raw) raw.recycle()
            }
        } else {
            raw
        }
    }

    private fun snapFps(rawFps: Float): Float {
        return STANDARD_FPS.firstOrNull { std ->
            abs(rawFps - std) / std < 0.035f
        } ?: ((rawFps * 10f).roundToInt() / 10f)
    }

    private fun probeEmpiricalFpsViaExtractor(
        context: Context,
        uri: Uri,
        localFile: File?
    ): Float {
        val extractor = MediaExtractor()
        return try {
            if (localFile != null && localFile.exists()) {
                extractor.setDataSource(localFile.absolutePath)
            } else {
                extractor.setDataSource(context, uri, null)
            }

            var videoTrackIndex = -1
            var formatFps = 0f
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    if (fmt.containsKey(MediaFormat.KEY_CAPTURE_RATE)) {
                        formatFps = runCatching { fmt.getFloat(MediaFormat.KEY_CAPTURE_RATE) }
                            .getOrElse { fmt.getInteger(MediaFormat.KEY_CAPTURE_RATE).toFloat() }
                    } else if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        formatFps = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                            .getOrElse { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }
                    }
                    break
                }
            }
            if (videoTrackIndex < 0) return formatFps

            extractor.selectTrack(videoTrackIndex)
            val timestampsUs = ArrayList<Long>(60)
            while (timestampsUs.size < 60) {
                val pts = extractor.sampleTime
                if (pts < 0L) break
                timestampsUs.add(pts)
                if (!extractor.advance()) break
            }
            if (timestampsUs.size < 4) return formatFps

            timestampsUs.sort()
            val deltas = ArrayList<Long>(timestampsUs.size - 1)
            for (i in 1 until timestampsUs.size) {
                val dt = timestampsUs[i] - timestampsUs[i - 1]
                if (dt > 500L) deltas.add(dt)
            }
            if (deltas.isEmpty()) return formatFps
            deltas.sort()
            val medianDeltaUs = deltas[deltas.size / 2]
            val ptsFps = (1_000_000.0 / medianDeltaUs.toDouble()).toFloat()

            maxOf(snapFps(ptsFps), formatFps)
        } catch (_: Throwable) {
            0f
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }
}
