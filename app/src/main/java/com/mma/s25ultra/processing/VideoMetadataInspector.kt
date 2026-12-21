package com.mma.s25ultra.processing

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.mma.s25ultra.domain.model.VideoClipMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Extracts accurate high-speed video metadata (true empirical capture FPS 120/240 fps,
 * coded dimensions, rotation hint, duration, and upright first-frame Bitmap for S Pen ROI selection).
 */
object VideoMetadataInspector {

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

            val captureFpsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            metaFps = captureFpsStr?.toFloatOrNull() ?: 0f

            // MediaMetadataRetriever.getFrameAtTime returns an already-upright Bitmap on Android
            firstFrame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        } finally {
            runCatching { retriever.release() }
        }

        val empiricalFps = probeEmpiricalFpsViaExtractor(context, uri, localFile)
        val detectedFps = when {
            overrideFpsHint != null && overrideFpsHint > 0 -> overrideFpsHint.toFloat()
            metaFps >= 100f && empiricalFps < 100f -> metaFps
            empiricalFps > 10f -> empiricalFps
            metaFps > 10f -> metaFps
            else -> 60f
        }

        val displayName = localFile?.name ?: queryDisplayName(context, uri) ?: "vibration_clip.mp4"
        // Default trim window to 3-5 seconds (up to 5.0 s) as specified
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

            // Sort because B-frames can appear in decode order rather than presentation order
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

            // Snap cleanly to standard crystal rates (240, 120, 60, 30, 24) when within 3%
            val snapped = listOf(240f, 120f, 60f, 50f, 30f, 25f, 24f).firstOrNull { std ->
                kotlin.math.abs(ptsFps - std) / std < 0.035f
            } ?: ((ptsFps * 10f).roundToInt() / 10f)

            maxOf(snapped, formatFps)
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
