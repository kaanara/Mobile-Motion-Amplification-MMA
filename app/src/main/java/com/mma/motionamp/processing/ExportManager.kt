package com.mma.motionamp.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.FftResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Exports magnified MP4 videos (native FPS or lossless 30 fps slow-motion remux),
 * vibration FFT spectrum CSV files, and diagnostic PNG spectrum report snapshots into public
 * device MediaStore folders (`Movies/MotionAmplification`, `Downloads`, `Pictures/MotionAmplification`).
 */
object ExportManager {

    suspend fun exportMagnifiedMp4ToGallery(
        context: Context,
        sourceMp4File: File,
        bakeSlowMotion30Fps: Boolean
    ): Uri = withContext(Dispatchers.IO) {
        require(sourceMp4File.exists()) { "Magnified MP4 file does not exist" }

        val fileToExport = if (bakeSlowMotion30Fps) {
            val remuxed = File(
                context.cacheDir,
                "slowmo30_${System.currentTimeMillis()}_${sourceMp4File.name}"
            )
            remuxTo30FpsLossless(sourceMp4File, remuxed)
            remuxed
        } else {
            sourceMp4File
        }

        try {
            val suffix = if (bakeSlowMotion30Fps) "_slowmo30fps" else ""
            val displayName = "MMA_${System.currentTimeMillis()}$suffix.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/MotionAmplification"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore rejected MP4 video insertion")

            resolver.openOutputStream(uri)?.use { out ->
                fileToExport.inputStream().use { input -> input.copyTo(out) }
            } ?: error("Unable to open output stream for $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            uri
        } finally {
            if (bakeSlowMotion30Fps && fileToExport != sourceMp4File) {
                runCatching { fileToExport.delete() }
            }
        }
    }

    suspend fun exportSpectrumCsv(
        context: Context,
        fft: FftResult,
        deviceLabel: String = Build.MODEL.orEmpty().ifBlank { "Android" }
    ): Uri = withContext(Dispatchers.IO) {
        val csvBytes = fft.toCsvString(deviceLabel).toByteArray(Charsets.UTF_8)
        val displayName = "MMA_Spectrum_${"%.1f".format(fft.dominantFrequencyHz)}Hz_${System.currentTimeMillis()}.csv"

        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/MotionAmplification"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(collection, values)
            ?: error("MediaStore rejected CSV export")

        resolver.openOutputStream(uri)?.use { out ->
            out.write(csvBytes)
        } ?: error("Unable to write CSV stream")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }
        uri
    }

    suspend fun exportSpectrumPngSnapshot(
        context: Context,
        fft: FftResult,
        params: EvmParams,
        clipTitle: String,
        deviceLabel: String = Build.MODEL.orEmpty().ifBlank { "Android" }
    ): Uri = withContext(Dispatchers.IO) {
        val bmp = renderSpectrumDiagnosticBitmap(fft, params, clipTitle, deviceLabel)
        try {
            val displayName = "MMA_Spectrum_${"%.1f".format(fft.dominantFrequencyHz)}Hz_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/MotionAmplification"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore rejected PNG snapshot export")

            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: error("Unable to write PNG output stream")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            uri
        } finally {
            bmp.recycle()
        }
    }

    private fun remuxTo30FpsLossless(inputFile: File, outputFile: File) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                    videoTrack = i
                    format = fmt
                    break
                }
            }
            require(videoTrack >= 0 && format != null) { "Missing video track for 30fps remux" }
            extractor.selectTrack(videoTrack)

            val maxInputBytes = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(2 * 1024 * 1024, 8 * 1024 * 1024)
            } else {
                2 * 1024 * 1024
            }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(format)
            muxer.start()

            val buffer = ByteBuffer.allocateDirect(maxInputBytes)
            val info = MediaCodec.BufferInfo()
            var frameIndex = 0L
            val stepUs = 33_333L

            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = frameIndex * stepUs
                val sampleFlags = extractor.sampleFlags
                info.flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(outTrack, buffer, info)
                frameIndex++
                extractor.advance()
            }
            muxer.stop()
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun renderSpectrumDiagnosticBitmap(
        fft: FftResult,
        params: EvmParams,
        clipTitle: String,
        deviceLabel: String
    ): Bitmap {
        val w = 1600
        val h = 960
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#070B11"))

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 23f
        }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            textSize = 54f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        canvas.drawText("Motion Amplifier — Vibration FFT Spectrum", 64f, 76f, titlePaint)
        canvas.drawText(
            "$deviceLabel  •  $clipTitle  •  ${"%.1f".format(fft.sampleRateFps)} fps (Nyquist ${"%.1f".format(fft.nyquistHz)} Hz)  •  Band ${"%.1f".format(params.lowHz)}–${"%.1f".format(params.highHz)} Hz (α=${params.alpha.toInt()}×, L=${params.pyramidLevels})",
            64f,
            118f,
            subPaint
        )
        canvas.drawText(
            "Dominant Peak: ${"%.2f".format(fft.dominantFrequencyHz)} Hz  (SNR +${"%.1f".format(fft.snrDb)} dB)",
            64f,
            188f,
            accentPaint
        )

        val chartRect = RectF(96f, 240f, w - 72f, h - 110f)
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1D2A40")
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        canvas.drawRoundRect(chartRect, 16f, 16f, gridPaint)

        val maxFreq = max(1f, fft.nyquistHz)

        val bandLeft = chartRect.left + (params.lowHz / maxFreq).coerceIn(0f, 1f) * chartRect.width()
        val bandRight = chartRect.left + (params.highHz / maxFreq).coerceIn(0f, 1f) * chartRect.width()
        val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(48, 0, 229, 255)
            style = Paint.Style.FILL
        }
        canvas.drawRect(bandLeft, chartRect.top, bandRight, chartRect.bottom, bandPaint)

        val axisLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#64748B")
            textSize = 22f
            typeface = Typeface.MONOSPACE
        }
        val tickCount = 6
        for (t in 0..tickCount) {
            val frac = t.toFloat() / tickCount
            val gx = chartRect.left + frac * chartRect.width()
            canvas.drawLine(gx, chartRect.top, gx, chartRect.bottom, gridPaint)
            val hzLabel = "${"%.0f".format(frac * maxFreq)} Hz"
            canvas.drawText(hzLabel, gx - 24f, chartRect.bottom + 36f, axisLabelPaint)
        }

        if (fft.frequenciesHz.size >= 2) {
            val linePath = Path()
            val fillPath = Path()
            for (i in fft.frequenciesHz.indices) {
                val fx = chartRect.left + (fft.frequenciesHz[i] / maxFreq).coerceIn(0f, 1f) * chartRect.width()
                val amp = fft.magnitudesNormalized[i].coerceIn(0f, 1f)
                val fy = chartRect.bottom - amp * (chartRect.height() * 0.90f) - 8f
                if (i == 0) {
                    linePath.moveTo(fx, fy)
                    fillPath.moveTo(fx, chartRect.bottom)
                    fillPath.lineTo(fx, fy)
                } else {
                    linePath.lineTo(fx, fy)
                    fillPath.lineTo(fx, fy)
                }
            }
            fillPath.lineTo(chartRect.right, chartRect.bottom)
            fillPath.close()

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, chartRect.top, 0f, chartRect.bottom,
                    Color.argb(120, 0, 229, 255),
                    Color.argb(8, 0, 229, 255),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawPath(fillPath, fillPaint)

            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#00E5FF")
                strokeWidth = 4.5f
                style = Paint.Style.STROKE
            }
            canvas.drawPath(linePath, strokePaint)

            val peakX = chartRect.left + (fft.dominantFrequencyHz / maxFreq).coerceIn(0f, 1f) * chartRect.width()
            val peakY = chartRect.bottom - (chartRect.height() * 0.90f) - 8f
            val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FF8A00")
                style = Paint.Style.FILL
            }
            canvas.drawCircle(peakX, peakY, 10f, peakPaint)
        }

        return bmp
    }
}
