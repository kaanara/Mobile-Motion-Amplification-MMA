package com.mma.motionamp.processing

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mma.motionamp.MmaApplication
import com.mma.motionamp.domain.model.DenoiseStrength
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.ProcessingResolutionMode
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VideoClipMeta
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Cancelable foreground WorkManager worker running offline Eulerian Video Magnification
 * across Android 10–15+ (dataSync FGS type on API 29–34, mediaProcessing on API 35+).
 */
class EvmProcessingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val UNIQUE_WORK_NAME = "mma_evm_active_render"
        private const val NOTIFICATION_ID = 42083
        private const val DEFAULT_FPS = 30f

        const val KEY_SOURCE_URI = "source_uri"
        const val KEY_LOCAL_PATH = "local_path"
        const val KEY_CODED_W = "coded_w"
        const val KEY_CODED_H = "coded_h"
        const val KEY_ROTATION = "rotation"
        const val KEY_DETECTED_FPS = "detected_fps"
        const val KEY_DURATION_MS = "duration_ms"
        const val KEY_TRIM_START_MS = "trim_start_ms"
        const val KEY_TRIM_END_MS = "trim_end_ms"

        const val KEY_LOW_HZ = "low_hz"
        const val KEY_HIGH_HZ = "high_hz"
        const val KEY_ALPHA = "alpha"
        const val KEY_PYRAMID_LEVELS = "pyramid_levels"
        const val KEY_RES_MODE = "res_mode"
        const val KEY_USE_VULKAN = "use_vulkan"
        const val KEY_DENOISE_STRENGTH = "denoise_strength"
        const val KEY_CHROMA_ATTENUATION = "chroma_attenuation"
        const val KEY_LAMBDA_CUTOFF = "lambda_cutoff"

        const val KEY_ROI_MODE = "roi_mode"
        const val KEY_ROI_LEFT = "roi_left"
        const val KEY_ROI_TOP = "roi_top"
        const val KEY_ROI_RIGHT = "roi_right"
        const val KEY_ROI_BOTTOM = "roi_bottom"
        const val KEY_ROI_CX = "roi_cx"
        const val KEY_ROI_CY = "roi_cy"

        const val KEY_PROGRESS_PCT = "progress_pct"
        const val KEY_PROCESSED_FRAMES = "processed_frames"
        const val KEY_TOTAL_FRAMES = "total_frames"
        const val KEY_THROUGHPUT_FPS = "throughput_fps"
        const val KEY_ACTIVE_BACKEND = "active_backend"
        const val KEY_OUTPUT_FILE_PATH = "output_file_path"
        const val KEY_OUT_WIDTH = "out_width"
        const val KEY_OUT_HEIGHT = "out_height"
        const val KEY_ENCODED_FPS = "encoded_fps"
        const val KEY_ELAPSED_MS = "elapsed_ms"
        const val KEY_ERROR_MSG = "error_msg"

        fun buildInputData(
            clip: VideoClipMeta,
            params: EvmParams,
            roi: RoiSelection
        ): Data {
            return workDataOf(
                KEY_SOURCE_URI to clip.uri.toString(),
                KEY_LOCAL_PATH to (clip.localFilePath ?: ""),
                KEY_CODED_W to clip.codedWidth,
                KEY_CODED_H to clip.codedHeight,
                KEY_ROTATION to clip.rotationDegrees,
                KEY_DETECTED_FPS to clip.detectedFps,
                KEY_DURATION_MS to clip.durationMs,
                KEY_TRIM_START_MS to clip.trimStartMs,
                KEY_TRIM_END_MS to clip.trimEndMs,
                KEY_LOW_HZ to params.lowHz,
                KEY_HIGH_HZ to params.highHz,
                KEY_ALPHA to params.alpha,
                KEY_PYRAMID_LEVELS to params.pyramidLevels,
                KEY_RES_MODE to params.resolutionMode.name,
                KEY_USE_VULKAN to params.useVulkanCompute,
                KEY_DENOISE_STRENGTH to params.denoiseStrength.name,
                KEY_CHROMA_ATTENUATION to params.chromaAttenuation,
                KEY_LAMBDA_CUTOFF to params.spatialLambdaCutoff,
                KEY_ROI_MODE to roi.mode.name,
                KEY_ROI_LEFT to roi.normLeft,
                KEY_ROI_TOP to roi.normTop,
                KEY_ROI_RIGHT to roi.normRight,
                KEY_ROI_BOTTOM to roi.normBottom,
                KEY_ROI_CX to roi.normCenterX,
                KEY_ROI_CY to roi.normCenterY
            )
        }
    }

    override suspend fun doWork(): Result {
        val uriStr = inputData.getString(KEY_SOURCE_URI) ?: return Result.failure(
            workDataOf(KEY_ERROR_MSG to "Missing source video URI")
        )
        val localPath = inputData.getString(KEY_LOCAL_PATH)?.takeIf { it.isNotBlank() }

        val clip = VideoClipMeta(
            uri = Uri.parse(uriStr),
            localFilePath = localPath,
            displayName = "active_clip.mp4",
            codedWidth = inputData.getInt(KEY_CODED_W, 1920),
            codedHeight = inputData.getInt(KEY_CODED_H, 1080),
            rotationDegrees = inputData.getInt(KEY_ROTATION, 0),
            detectedFps = inputData.getFloat(KEY_DETECTED_FPS, DEFAULT_FPS),
            durationMs = inputData.getLong(KEY_DURATION_MS, 4000L),
            trimStartMs = inputData.getLong(KEY_TRIM_START_MS, 0L),
            trimEndMs = inputData.getLong(KEY_TRIM_END_MS, 4000L)
        )

        val resMode = runCatching {
            ProcessingResolutionMode.valueOf(
                inputData.getString(KEY_RES_MODE) ?: ProcessingResolutionMode.BALANCED_1080P.name
            )
        }.getOrDefault(ProcessingResolutionMode.BALANCED_1080P)

        val denoiseStrength = runCatching {
            DenoiseStrength.valueOf(
                inputData.getString(KEY_DENOISE_STRENGTH) ?: DenoiseStrength.BALANCED.name
            )
        }.getOrDefault(DenoiseStrength.BALANCED)

        val evmParams = EvmParams(
            lowHz = inputData.getFloat(KEY_LOW_HZ, 4f),
            highHz = inputData.getFloat(KEY_HIGH_HZ, 12f),
            alpha = inputData.getFloat(KEY_ALPHA, 45f),
            pyramidLevels = inputData.getInt(KEY_PYRAMID_LEVELS, 4),
            resolutionMode = resMode,
            useVulkanCompute = inputData.getBoolean(KEY_USE_VULKAN, true),
            denoiseStrength = denoiseStrength,
            chromaAttenuation = inputData.getFloat(KEY_CHROMA_ATTENUATION, 0.15f),
            spatialLambdaCutoff = inputData.getFloat(KEY_LAMBDA_CUTOFF, 16.0f)
        ).clampedToVideoFps(clip.detectedFps)

        val roiMode = runCatching {
            RoiMode.valueOf(inputData.getString(KEY_ROI_MODE) ?: RoiMode.BOX.name)
        }.getOrDefault(RoiMode.BOX)

        val roi = RoiSelection(
            mode = roiMode,
            normLeft = inputData.getFloat(KEY_ROI_LEFT, 0.25f),
            normTop = inputData.getFloat(KEY_ROI_TOP, 0.25f),
            normRight = inputData.getFloat(KEY_ROI_RIGHT, 0.75f),
            normBottom = inputData.getFloat(KEY_ROI_BOTTOM, 0.75f),
            normCenterX = inputData.getFloat(KEY_ROI_CX, 0.5f),
            normCenterY = inputData.getFloat(KEY_ROI_CY, 0.5f)
        ).normalized()

        runCatching {
            setForeground(createForegroundInfo(0, "Initializing EVM engine..."))
        }

        val rendersDir = File(applicationContext.filesDir, "evm_renders").apply { mkdirs() }
        val outputFile = File(
            rendersDir,
            "mma_magnified_${evmParams.alpha.toInt()}x_${System.currentTimeMillis()}.mp4"
        )

        return try {
            var lastProgressEmitMs = 0L
            var lastForegroundEmitMs = 0L
            val result = MediaCodecEvmPipeline.processClip(
                context = applicationContext,
                clip = clip,
                params = evmParams,
                roi = roi,
                outputFile = outputFile,
                onProgress = { snap ->
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val isBoundary = snap.percent <= 0 || snap.percent >= 100
                    if (isBoundary || (nowMs - lastProgressEmitMs) >= 120L) {
                        lastProgressEmitMs = nowMs
                        setProgress(
                            workDataOf(
                                KEY_PROGRESS_PCT to snap.percent,
                                KEY_PROCESSED_FRAMES to snap.processedFrames,
                                KEY_TOTAL_FRAMES to snap.estimatedTotalFrames,
                                KEY_THROUGHPUT_FPS to snap.throughputFps,
                                KEY_ACTIVE_BACKEND to snap.activeBackend
                            )
                        )
                    }
                    if (isBoundary || (nowMs - lastForegroundEmitMs) >= 500L) {
                        lastForegroundEmitMs = nowMs
                        runCatching {
                            setForeground(
                                createForegroundInfo(
                                    percent = snap.percent,
                                    subtitle = "${snap.percent}% • ${snap.processedFrames}/${snap.estimatedTotalFrames} frames • ${snap.activeBackend}"
                                )
                            )
                        }
                    }
                }
            )

            Result.success(
                workDataOf(
                    KEY_OUTPUT_FILE_PATH to result.outputFilePath,
                    KEY_OUT_WIDTH to result.width,
                    KEY_OUT_HEIGHT to result.height,
                    KEY_ENCODED_FPS to result.encodedFps,
                    KEY_PROCESSED_FRAMES to result.processedFrames,
                    KEY_ELAPSED_MS to result.elapsedMs,
                    KEY_ACTIVE_BACKEND to result.backendUsed
                )
            )
        } catch (ce: CancellationException) {
            if (outputFile.exists()) outputFile.delete()
            throw ce
        } catch (t: Throwable) {
            if (outputFile.exists()) outputFile.delete()
            Result.failure(
                workDataOf(KEY_ERROR_MSG to (t.message ?: "EVM video magnification failed"))
            )
        }
    }

    private val cachedCancelIntent by lazy(LazyThreadSafetyMode.NONE) {
        WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
    }

    private fun createForegroundInfo(percent: Int, subtitle: String): ForegroundInfo {
        val notification: Notification = NotificationCompat.Builder(
            applicationContext,
            MmaApplication.EVM_CHANNEL_ID
        )
            .setContentTitle("Eulerian Motion Amplification")
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), percent == 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cachedCancelIntent)
            .build()

        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            else -> ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}
