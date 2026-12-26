package com.mma.motionamp.ai

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.mma.motionamp.domain.model.AnalysisPresetMode
import com.mma.motionamp.domain.model.DiagnosticInsight
import com.mma.motionamp.domain.model.EvmParams
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.domain.model.GeminiNanoStatus
import com.mma.motionamp.domain.model.RoiSelection
import com.mma.motionamp.domain.model.VibrationHeatmapResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Combines fast deterministic vibration & flicker diagnostics (100% offline across all devices)
 * with optional on-device Gemini Nano multimodal analysis via ML Kit GenAI Prompt API.
 */
class VibrationDiagnosticsEngine : Closeable {

    private var generativeModel: GenerativeModel? = null

    private fun getOrCreateClient(): GenerativeModel? {
        return runCatching {
            generativeModel ?: Generation.getClient().also { generativeModel = it }
        }.getOrNull()
    }

    suspend fun checkGeminiNanoStatus(): GeminiNanoStatus = withContext(Dispatchers.IO) {
        val client = getOrCreateClient() ?: return@withContext GeminiNanoStatus.UNAVAILABLE
        return@withContext runCatching {
            when (client.checkStatus()) {
                FeatureStatus.AVAILABLE -> GeminiNanoStatus.AVAILABLE
                FeatureStatus.DOWNLOADABLE -> GeminiNanoStatus.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> GeminiNanoStatus.DOWNLOADING
                else -> GeminiNanoStatus.UNAVAILABLE
            }
        }.getOrDefault(GeminiNanoStatus.UNAVAILABLE)
    }

    fun downloadGeminiNano(): Flow<GeminiNanoStatus> = flow {
        val client = getOrCreateClient()
        if (client == null) {
            emit(GeminiNanoStatus.UNAVAILABLE)
            return@flow
        }
        emit(GeminiNanoStatus.DOWNLOADING)
        try {
            client.download().collect { status ->
                when (status) {
                    is DownloadStatus.DownloadStarted,
                    is DownloadStatus.DownloadProgress -> emit(GeminiNanoStatus.DOWNLOADING)
                    DownloadStatus.DownloadCompleted -> emit(GeminiNanoStatus.AVAILABLE)
                    is DownloadStatus.DownloadFailed -> {
                        Log.w(TAG, "Gemini Nano download failed: ${status.e.message}")
                        emit(GeminiNanoStatus.UNAVAILABLE)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Gemini Nano download threw", t)
            emit(GeminiNanoStatus.UNAVAILABLE)
        }
    }

    suspend fun analyze(
        fft: FftResult,
        params: EvmParams,
        analysisMode: AnalysisPresetMode,
        heatmap: VibrationHeatmapResult?,
        firstFrameBitmap: Bitmap?,
        roi: RoiSelection
    ): DiagnosticInsight = withContext(Dispatchers.Default) {
        val baseline = diagnoseDeterministic(
            fft = fft,
            params = params,
            analysisMode = analysisMode,
            heatmap = heatmap
        )

        val status = checkGeminiNanoStatus()
        if (status != GeminiNanoStatus.AVAILABLE) {
            return@withContext baseline
        }

        val client = getOrCreateClient() ?: return@withContext baseline
        val croppedRoi = cropRoiPreview(firstFrameBitmap, roi)
        val promptText = buildConcisePrompt(fft, baseline, analysisMode)

        val nanoText = runCatching {
            val req = if (croppedRoi != null) {
                generateContentRequest(ImagePart(croppedRoi), TextPart(promptText)) {
                    temperature = 0.2f
                    maxOutputTokens = 200
                }
            } else {
                generateContentRequest(TextPart(promptText)) {
                    temperature = 0.2f
                    maxOutputTokens = 200
                }
            }
            client.generateContent(req).candidates.firstOrNull()?.text
        }.onFailure { err ->
            Log.w(TAG, "Gemini Nano inference skipped; using deterministic diagnostics", err)
        }.getOrNull()

        if (croppedRoi != null && croppedRoi !== firstFrameBitmap) {
            runCatching { croppedRoi.recycle() }
        }

        if (nanoText.isNullOrBlank()) {
            return@withContext baseline
        }

        return@withContext mergeNanoResponse(baseline, nanoText)
    }

    override fun close() {
        runCatching { generativeModel?.close() }
        generativeModel = null
    }

    companion object {
        private const val TAG = "VibrationDiagnostics"

        /**
         * Detects potential 50/60/100/120 Hz AC or LED lighting flicker (including aliased
         * frequencies at 30/60/120/240 fps) and returns (suspectedHz, reason, cleanAlternateBand).
         */
        fun detectLightingFlicker(
            fft: FftResult,
            heatmap: VibrationHeatmapResult?
        ): Triple<Float?, String?, Pair<Float, Float>?> {
            val dom = fft.dominantFrequencyHz
            val fps = fft.sampleRateFps

            // Direct mains & rectifier harmonics (50/60/100/120 Hz)
            val directMains = listOf(50f, 60f, 100f, 120f).filter { it <= fft.nyquistHz + 1f }
            val matchedDirect = directMains.firstOrNull { abs(dom - it) <= 1.8f }

            // Aliased 100/120 Hz flicker on 30 or 60 fps cameras (e.g. 100 Hz at 30 fps aliases to 10 Hz)
            val aliasedCandidates = buildList {
                for (mains in listOf(50f, 60f, 100f, 120f)) {
                    if (mains > fft.nyquistHz + 1f && fps >= 20f) {
                        val mod = mains % fps
                        val alias = min(mod, fps - mod)
                        if (alias in 2.0f..(fft.nyquistHz - 0.5f)) {
                            add(alias to mains)
                        }
                    }
                }
            }
            val matchedAlias = aliasedCandidates.firstOrNull { (alias, _) -> abs(dom - alias) <= 1.2f }

            val globalFlicker = heatmap?.globalFlickerHz
            val suspectedMains = matchedDirect
                ?: matchedAlias?.second
                ?: if (globalFlicker != null && abs(dom - globalFlicker) <= 2.5f) globalFlicker else null

            if (suspectedMains == null) {
                return Triple(null, null, null)
            }

            val reason = when {
                globalFlicker != null ->
                    "Scene-wide ${"%.0f".format(suspectedMains)} Hz oscillation detected across >45% of the frame (typical indoor AC/LED lighting flicker)."
                matchedAlias != null ->
                    "Peak at ${"%.1f".format(dom)} Hz matches aliased ${"%.0f".format(suspectedMains)} Hz AC/LED lighting flicker at ${fps.roundToInt()} fps."
                else ->
                    "Peak at ${"%.1f".format(dom)} Hz aligns with ${"%.0f".format(suspectedMains)} Hz AC/LED lighting flicker (or synchronous mains motor)."
            }

            // Look for strongest non-flicker secondary peak to offer 1-tap clean isolation
            val cleanAltPeak = fft.harmonics.firstOrNull { peak ->
                val nearDirect = directMains.any { abs(peak.frequencyHz - it) <= 2.5f }
                val nearAlias = aliasedCandidates.any { (alias, _) -> abs(peak.frequencyHz - alias) <= 1.8f }
                !nearDirect && !nearAlias && peak.frequencyHz >= 0.8f
            }
            val cleanBand = cleanAltPeak?.let { fft.suggestedBandAround(it.frequencyHz) }

            return Triple(suspectedMains, reason, cleanBand)
        }

        fun diagnoseDeterministic(
            fft: FftResult,
            params: EvmParams,
            analysisMode: AnalysisPresetMode,
            heatmap: VibrationHeatmapResult?
        ): DiagnosticInsight {
            val dom = fft.dominantFrequencyHz
            val snr = fft.snrDb
            val confidence = when {
                snr >= 14f -> "High"
                snr >= 6f -> "Moderate"
                else -> "Low"
            }

            if (analysisMode == AnalysisPresetMode.BIO_PULSE) {
                val bpm = (dom * 60f).roundToInt().coerceIn(30, 240)
                val inNormalBand = dom in 0.75f..3.3f
                return DiagnosticInsight(
                    headline = if (inNormalBand) "Estimated Pulse: ~$bpm BPM" else "Pulse Signal Weak / Off-Band",
                    summary = "Dominant skin color/micro-pulse peak at ${"%.2f".format(dom)} Hz ($bpm BPM, SNR +${"%.1f".format(snr)} dB).",
                    recommendation = "Keep Chroma Gain enabled (0.8–3.2 Hz) and hold steady. Visualization for educational demo only — not a medical device.",
                    bioMetricReadout = "$bpm BPM",
                    confidenceLabel = confidence
                )
            }

            if (analysisMode == AnalysisPresetMode.BIO_BREATHING) {
                val brpm = (dom * 60f).roundToInt().coerceIn(4, 60)
                val inNormalBand = dom in 0.12f..0.75f
                return DiagnosticInsight(
                    headline = if (inNormalBand) "Estimated Breathing: ~$brpm breaths/min" else "Breathing Signal Weak",
                    summary = "Dominant chest motion peak at ${"%.2f".format(dom)} Hz ($brpm breaths/min, SNR +${"%.1f".format(snr)} dB).",
                    recommendation = "Use Balanced or Strong Denoise with 0.15–0.70 Hz passband. Educational visualization only — not a medical device.",
                    bioMetricReadout = "$brpm /min",
                    confidenceLabel = confidence
                )
            }

            val (flickerHz, flickerReason, cleanBand) = detectLightingFlicker(fft, heatmap)
            if (flickerHz != null) {
                return DiagnosticInsight(
                    headline = "Possible ${"%.0f".format(flickerHz)} Hz Lighting Flicker",
                    summary = flickerReason ?: "Dominant peak matches AC mains lighting.",
                    recommendation = if (cleanBand != null) {
                        "Tap 'Exclude Flicker' to switch the EVM filter to the next mechanical peak (${"%.1f".format(cleanBand.first)}–${"%.1f".format(cleanBand.second)} Hz)."
                    } else {
                        "Shoot under sunlight or DC/flicker-free LED lighting, or tighten the passband away from ${"%.0f".format(flickerHz)} Hz."
                    },
                    flickerSuspectedHz = flickerHz,
                    flickerReason = flickerReason,
                    suggestedCleanBandHz = cleanBand,
                    confidenceLabel = confidence
                )
            }

            // Mechanical harmonic classification
            val p1 = fft.harmonics.getOrNull(0)
            val p2 = fft.harmonics.getOrNull(1)
            val hasSecondHarmonic = p1 != null && p2 != null &&
                (abs(p2.frequencyHz - p1.frequencyHz * 2f) <= max(1.5f, p1.frequencyHz * 0.08f) ||
                    abs(p1.frequencyHz - p2.frequencyHz * 2f) <= max(1.5f, p2.frequencyHz * 0.08f)) &&
                p2.normalizedAmplitude >= 0.28f

            return when {
                snr < 4.5f -> DiagnosticInsight(
                    headline = "Low Signal Prominence (+${"%.1f".format(snr)} dB)",
                    summary = "Vibration energy at ${"%.2f".format(dom)} Hz is close to the sensor noise floor.",
                    recommendation = "Use 'Scan Heatmap' to auto-lock a higher-contrast edge, switch Denoise to Strong, or stabilize the phone on a tripod.",
                    confidenceLabel = "Low"
                )
                hasSecondHarmonic -> DiagnosticInsight(
                    headline = "Harmonic Pair at ${"%.1f".format(dom)} Hz (1× / 2×)",
                    summary = "Strong fundamental peak with a prominent harmonic (${"%.1f".format(p2!!.frequencyHz)} Hz) — often seen with structural looseness, shaft misalignment, or non-linear rattling.",
                    recommendation = "Magnify at α=${params.alpha.roundToInt()}× around ${"%.1f".format(params.lowHz)}–${"%.1f".format(params.highHz)} Hz to inspect phase across joints.",
                    confidenceLabel = confidence
                )
                else -> DiagnosticInsight(
                    headline = "Clean Tone at ${"%.2f".format(dom)} Hz (+${"%.1f".format(snr)} dB)",
                    summary = "Sharp single-mode oscillation (~${(dom * 60f).roundToInt()} RPM equivalent) well above the background floor.",
                    recommendation = "Ready to amplify with Balanced Denoise and α=${params.alpha.roundToInt()}×.",
                    confidenceLabel = confidence
                )
            }
        }

        private fun buildConcisePrompt(
            fft: FftResult,
            baseline: DiagnosticInsight,
            mode: AnalysisPresetMode
        ): String {
            return """
                Analyze this vibration measurement inside the cropped image.
                Rules:
                - Reply in 3 short tagged lines: <observation>, <diagnosis>, <recommendation>.
                - Keep total output under 65 words. Do not invent sensor metrics.
                <telemetry>
                Mode: ${mode.label}
                Dominant: ${"%.2f".format(fft.dominantFrequencyHz)} Hz (${(fft.dominantFrequencyHz * 60f).roundToInt()} RPM)
                SNR: +${"%.1f".format(fft.snrDb)} dB
                TopPeaks: ${fft.harmonics.joinToString { "${"%.1f".format(it.frequencyHz)}Hz" }}
                RuleCheck: ${baseline.headline}
                </telemetry>
            """.trimIndent()
        }

        private fun mergeNanoResponse(baseline: DiagnosticInsight, raw: String): DiagnosticInsight {
            fun extractTag(tag: String): String? {
                val regex = Regex("<$tag>(.*?)</$tag>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                return regex.find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            }
            val obs = extractTag("observation")
            val diag = extractTag("diagnosis")
            val rec = extractTag("recommendation")
            val combinedSummary = listOfNotNull(obs, diag).joinToString(" ").ifBlank { raw.trim() }
            return baseline.copy(
                summary = combinedSummary.take(260),
                recommendation = rec?.take(200) ?: baseline.recommendation,
                poweredByNano = true
            )
        }

        private fun cropRoiPreview(src: Bitmap?, roi: RoiSelection): Bitmap? {
            if (src == null || src.width < 32 || src.height < 32) return null
            val clean = roi.normalized()
            val left = (clean.normLeft * src.width).roundToInt().coerceIn(0, src.width - 16)
            val top = (clean.normTop * src.height).roundToInt().coerceIn(0, src.height - 16)
            val w = ((clean.normRight - clean.normLeft) * src.width).roundToInt().coerceIn(16, src.width - left)
            val h = ((clean.normBottom - clean.normTop) * src.height).roundToInt().coerceIn(16, src.height - top)
            return runCatching {
                val crop = Bitmap.createBitmap(src, left, top, w, h)
                val maxEdge = max(crop.width, crop.height)
                if (maxEdge > 512) {
                    val scale = 512f / maxEdge.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        crop,
                        (crop.width * scale).roundToInt().coerceAtLeast(16),
                        (crop.height * scale).roundToInt().coerceAtLeast(16),
                        true
                    )
                    if (scaled !== crop) crop.recycle()
                    scaled
                } else {
                    crop
                }
            }.getOrNull()
        }
    }
}
