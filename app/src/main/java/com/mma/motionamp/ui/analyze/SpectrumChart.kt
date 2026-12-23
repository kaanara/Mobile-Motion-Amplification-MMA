package com.mma.motionamp.ui.analyze

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.motionamp.domain.model.FftResult
import com.mma.motionamp.ui.theme.AmberPeak
import com.mma.motionamp.ui.theme.CyanPrimary
import com.mma.motionamp.ui.theme.MutedText
import com.mma.motionamp.ui.theme.SubtleBorder
import com.mma.motionamp.ui.theme.Surface1
import com.mma.motionamp.ui.theme.Surface2
import kotlin.math.max

/**
 * Displays the ROI vibration FFT magnitude spectrum (0..Nyquist Hz), shaded passband window,
 * dominant peak callout, and tappable harmonic chips to lock the filter around any detected peak.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpectrumChartCard(
    fftResult: FftResult?,
    isAnalyzing: Boolean,
    analyzeProgress: Float,
    selectedLowHz: Float,
    selectedHighHz: Float,
    nyquistHz: Float,
    onRunFft: () -> Unit,
    onLockBandToPeak: () -> Unit,
    onSelectHarmonic: (Float) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Surface1),
        border = BorderStroke(1.dp, SubtleBorder)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Vibration Spectrum (FFT)",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = if (fftResult != null) {
                            "${fftResult.analyzedFrames} frames • Δf = ${"%.2f".format(fftResult.frequencyResolutionHz)} Hz"
                        } else {
                            "Spatial-ensemble Hann DFT over selected ROI"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Button(
                    enabled = !isAnalyzing,
                    onClick = onRunFft,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Analytics, contentDescription = null)
                    Spacer(Modifier.width(5.dp))
                    Text(if (fftResult == null) "Analyze Hz" else "Re-Scan", fontWeight = FontWeight.Bold)
                }
            }

            if (isAnalyzing) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    LinearProgressIndicator(
                        progress = { analyzeProgress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = CyanPrimary,
                        trackColor = Surface2
                    )
                    Text(
                        text = "Sampling luma vibration signal (${(analyzeProgress * 100).toInt()}%)...",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = CyanPrimary
                    )
                }
            }

            if (fftResult != null) {
                Surface(
                    color = Surface2,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SubtleBorder)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "DOMINANT FREQUENCY",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MutedText
                            )
                            Text(
                                text = "${"%.2f".format(fftResult.dominantFrequencyHz)} Hz",
                                fontSize = 24.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                                color = AmberPeak
                            )
                            Text(
                                text = "SNR +${"%.1f".format(fftResult.snrDb)} dB above noise floor",
                                fontSize = 11.sp,
                                color = CyanPrimary
                            )
                        }

                        OutlinedButton(
                            onClick = onLockBandToPeak,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.CenterFocusStrong, contentDescription = null)
                            Spacer(Modifier.width(5.dp))
                            Text("Lock Band", fontSize = 12.sp)
                        }
                    }
                }

                val maxFreq = max(1f, fftResult.nyquistHz)
                Column {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(152.dp)
                    ) {
                        val w = size.width
                        val h = size.height
                        val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                        val gridColor = Color(0xFF23324A)

                        for (g in 1..3) {
                            val gy = h * (g / 4f)
                            drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1f, pathEffect = dash)
                        }
                        for (gxIdx in 1..5) {
                            val gx = w * (gxIdx / 6f)
                            drawLine(gridColor, Offset(gx, 0f), Offset(gx, h), strokeWidth = 1f, pathEffect = dash)
                        }

                        // Highlighted passband window + vertical cutoff boundaries
                        val lowX = (selectedLowHz / maxFreq).coerceIn(0f, 1f) * w
                        val highX = (selectedHighHz / maxFreq).coerceIn(0f, 1f) * w
                        drawRect(
                            color = CyanPrimary.copy(alpha = 0.14f),
                            topLeft = Offset(lowX, 0f),
                            size = Size((highX - lowX).coerceAtLeast(2f), h)
                        )
                        drawLine(CyanPrimary.copy(alpha = 0.65f), Offset(lowX, 0f), Offset(lowX, h), 1.4.dp.toPx(), pathEffect = dash)
                        drawLine(CyanPrimary.copy(alpha = 0.65f), Offset(highX, 0f), Offset(highX, h), 1.4.dp.toPx(), pathEffect = dash)

                        val freqs = fftResult.frequenciesHz
                        val amps = fftResult.magnitudesNormalized
                        if (freqs.size >= 2) {
                            val strokePath = Path()
                            val fillPath = Path()
                            for (i in freqs.indices) {
                                val x = (freqs[i] / maxFreq).coerceIn(0f, 1f) * w
                                val y = h - (amps[i].coerceIn(0f, 1f) * (h * 0.88f)) - 4f
                                if (i == 0) {
                                    strokePath.moveTo(x, y)
                                    fillPath.moveTo(x, h)
                                    fillPath.lineTo(x, y)
                                } else {
                                    strokePath.lineTo(x, y)
                                    fillPath.lineTo(x, y)
                                }
                            }
                            fillPath.lineTo(w, h)
                            fillPath.close()

                            drawPath(
                                path = fillPath,
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        CyanPrimary.copy(alpha = 0.42f),
                                        CyanPrimary.copy(alpha = 0.02f)
                                    )
                                )
                            )
                            drawPath(
                                path = strokePath,
                                color = CyanPrimary,
                                style = Stroke(width = 2.2.dp.toPx())
                            )

                            val peakX = (fftResult.dominantFrequencyHz / maxFreq).coerceIn(0f, 1f) * w
                            val peakY = h - (h * 0.88f) - 4f
                            drawLine(AmberPeak.copy(alpha = 0.72f), Offset(peakX, peakY), Offset(peakX, h), 1.5.dp.toPx())
                            drawCircle(AmberPeak, 5.dp.toPx(), Offset(peakX, peakY))
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("0 Hz", style = MaterialTheme.typography.labelSmall, color = MutedText)
                        Text("${"%.0f".format(maxFreq * 0.5f)} Hz", style = MaterialTheme.typography.labelSmall, color = MutedText)
                        Text("${"%.0f".format(maxFreq)} Hz Nyquist", style = MaterialTheme.typography.labelSmall, color = MutedText)
                    }
                }

                if (fftResult.harmonics.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        fftResult.harmonics.forEachIndexed { idx, peak ->
                            val isPrimary = idx == 0
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onSelectHarmonic(peak.frequencyHz) },
                                color = if (isPrimary) AmberPeak.copy(alpha = 0.16f) else Surface2,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (isPrimary) AmberPeak.copy(alpha = 0.65f) else SubtleBorder
                                )
                            ) {
                                Text(
                                    text = "P${idx + 1}: ${"%.1f".format(peak.frequencyHz)} Hz",
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isPrimary) AmberPeak else Color.White
                                )
                            }
                        }
                    }
                    Text(
                        text = "Tap any detected peak to lock the bandpass filter around it.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MutedText
                    )
                }
            } else {
                Text(
                    text = "Position the ROI box or crosshair over a vibrating edge above, then tap Analyze Hz to measure oscillation frequency up to ${"%.0f".format(nyquistHz)} Hz.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
