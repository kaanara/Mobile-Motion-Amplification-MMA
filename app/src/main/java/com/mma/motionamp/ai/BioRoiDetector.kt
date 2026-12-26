package com.mma.motionamp.ai

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.mma.motionamp.domain.model.AnalysisPresetMode
import com.mma.motionamp.domain.model.BioRoiDetectionResult
import com.mma.motionamp.domain.model.RoiMode
import com.mma.motionamp.domain.model.RoiSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Offline ML Kit Face Detection helper that locates skin (forehead/cheek) or upper chest ROI
 * for contactless Pulse (rPPG) and Breathing Motion amplification on any 30+ fps phone.
 */
object BioRoiDetector {

    suspend fun detectBioRoi(
        firstFrameBitmap: Bitmap?,
        mode: AnalysisPresetMode
    ): BioRoiDetectionResult = withContext(Dispatchers.Default) {
        if (firstFrameBitmap == null || firstFrameBitmap.width < 32 || firstFrameBitmap.height < 32) {
            return@withContext BioRoiDetectionResult(
                found = false,
                mode = mode,
                roi = null,
                message = "No video frame available for face/chest detection."
            )
        }

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.10f)
            .build()

        val detector = FaceDetection.getClient(options)
        try {
            val image = InputImage.fromBitmap(firstFrameBitmap, 0)
            val faces = detector.process(image).awaitResult()
            val primaryFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                ?: return@withContext BioRoiDetectionResult(
                    found = false,
                    mode = mode,
                    roi = null,
                    message = "No face detected in first frame — draw the ROI manually over skin or chest."
                )

            val w = firstFrameBitmap.width.toFloat()
            val h = firstFrameBitmap.height.toFloat()
            val roi = computeNormalizedBioRoi(
                faceBox = primaryFace.boundingBox,
                eyeYAvg = averageEyeY(primaryFace),
                imgWidth = w,
                imgHeight = h,
                mode = mode
            )

            val msg = if (mode == AnalysisPresetMode.BIO_PULSE) {
                "Face detected • Forehead/cheek rPPG ROI locked (0.8–3.2 Hz)"
            } else {
                "Face detected • Upper chest breathing ROI locked (0.15–0.70 Hz)"
            }
            BioRoiDetectionResult(found = true, mode = mode, roi = roi, message = msg)
        } catch (t: Throwable) {
            BioRoiDetectionResult(
                found = false,
                mode = mode,
                roi = null,
                message = "Face detection unavailable (${t.message ?: "unknown error"}); draw ROI manually."
            )
        } finally {
            runCatching { detector.close() }
        }
    }

    /**
     * Pure coordinate math separated for unit testing.
     */
    fun computeNormalizedBioRoi(
        faceBox: Rect,
        eyeYAvg: Float?,
        imgWidth: Float,
        imgHeight: Float,
        mode: AnalysisPresetMode
    ): RoiSelection = computeNormalizedBioRoi(
        faceLeft = faceBox.left.toFloat(),
        faceTop = faceBox.top.toFloat(),
        faceRight = faceBox.right.toFloat(),
        faceBottom = faceBox.bottom.toFloat(),
        eyeYAvg = eyeYAvg,
        imgWidth = imgWidth,
        imgHeight = imgHeight,
        mode = mode
    )

    fun computeNormalizedBioRoi(
        faceLeft: Float,
        faceTop: Float,
        faceRight: Float,
        faceBottom: Float,
        eyeYAvg: Float?,
        imgWidth: Float,
        imgHeight: Float,
        mode: AnalysisPresetMode
    ): RoiSelection {
        val safeW = imgWidth.coerceAtLeast(1f)
        val safeH = imgHeight.coerceAtLeast(1f)
        val fL = (faceLeft / safeW).coerceIn(0f, 0.95f)
        val fR = (faceRight / safeW).coerceIn(fL + 0.05f, 1f)
        val fT = (faceTop / safeH).coerceIn(0f, 0.95f)
        val fB = (faceBottom / safeH).coerceIn(fT + 0.05f, 1f)
        val fW = fR - fL
        val fH = fB - fT

        return if (mode == AnalysisPresetMode.BIO_PULSE) {
            // Forehead strip above eye line, trimmed inside face bounds to avoid background/hair
            val eyeNormY = eyeYAvg?.let { (it / safeH).coerceIn(fT + fH * 0.2f, fB - fH * 0.3f) }
                ?: (fT + fH * 0.36f)
            val foreheadTop = (fT + fH * 0.06f).coerceIn(0f, 0.90f)
            val minForeheadH = (fH * 0.30f).coerceIn(0.02f, 0.06f)
            val lowerBot = (foreheadTop + minForeheadH).coerceAtMost(0.99f)
            val upperBot = maxOf(fB, lowerBot).coerceAtMost(1f)
            val foreheadBot = (eyeNormY - fH * 0.06f).coerceIn(lowerBot, upperBot)
            val left = (fL + fW * 0.22f).coerceIn(0f, 0.88f)
            val right = (fR - fW * 0.22f).coerceIn(left + 0.08f, 1f)
            RoiSelection(
                mode = RoiMode.BOX,
                normLeft = left,
                normTop = foreheadTop,
                normRight = right,
                normBottom = foreheadBot
            ).normalized()
        } else {
            // Upper chest / shoulder zone directly below chin
            val chestTop = (fB + fH * 0.14f).coerceIn(0f, 0.88f)
            val chestBottom = (fB + fH * 1.10f).coerceIn(chestTop + 0.10f, 0.99f)
            val cx = (fL + fR) * 0.5f
            val halfW = (fW * 0.72f).coerceAtLeast(0.14f)
            val left = (cx - halfW).coerceIn(0f, 0.84f)
            val right = (cx + halfW).coerceIn(left + 0.14f, 1f)
            RoiSelection(
                mode = RoiMode.BOX,
                normLeft = left,
                normTop = chestTop,
                normRight = right,
                normBottom = chestBottom
            ).normalized()
        }
    }

    private fun averageEyeY(face: Face): Float? {
        val left = face.getLandmark(FaceLandmark.LEFT_EYE)?.position?.y
        val right = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.y
        return when {
            left != null && right != null -> (left + right) * 0.5f
            left != null -> left
            right != null -> right
            else -> null
        }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exc ->
            if (cont.isActive) cont.resumeWithException(exc)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }
}
