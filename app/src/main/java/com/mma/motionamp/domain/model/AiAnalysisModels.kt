package com.mma.motionamp.domain.model

data class VibrationHeatmapResult(
    val cols: Int,
    val rows: Int,
    val normalizedScores: FloatArray,
    val dominantHzPerTile: FloatArray,
    val snrDbPerTile: FloatArray,
    val peakTileX: Int,
    val peakTileY: Int,
    val peakFrequencyHz: Float,
    val peakSnrDb: Float,
    val suggestedRoi: RoiSelection,
    val globalFlickerHz: Float?
) {
    fun scoreAt(x: Int, y: Int): Float {
        if (x !in 0 until cols || y !in 0 until rows) return 0f
        return normalizedScores[y * cols + x]
    }
}

data class BioRoiDetectionResult(
    val found: Boolean,
    val mode: AnalysisPresetMode,
    val roi: RoiSelection?,
    val message: String
)

enum class GeminiNanoStatus(val label: String) {
    CHECKING("Checking"),
    AVAILABLE("Gemini Nano Ready"),
    DOWNLOADABLE("Gemini Nano Available"),
    DOWNLOADING("Downloading Nano..."),
    UNAVAILABLE("On-Device Rules")
}

data class DiagnosticInsight(
    val headline: String,
    val summary: String,
    val recommendation: String,
    val flickerSuspectedHz: Float? = null,
    val flickerReason: String? = null,
    val suggestedCleanBandHz: Pair<Float, Float>? = null,
    val bioMetricReadout: String? = null,
    val confidenceLabel: String = "Medium",
    val poweredByNano: Boolean = false
)
