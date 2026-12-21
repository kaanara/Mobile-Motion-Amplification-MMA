package com.mma.s25ultra.ui.analyze

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mma.s25ultra.domain.model.FftResult
import com.mma.s25ultra.ui.theme.AmberPeak
import com.mma.s25ultra.ui.theme.CyanPrimary
import kotlin.math.max

/**
 * Displays the ROI vibration FFT magnitude spectrum (0..Nyquist Hz), dominant frequency peak,
 * SNR prominence, detected harmonics, and a one-tap bandpass lock button.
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
    onLockBandToPeak: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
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
                Column {
                    Text(
                        text = "ROI Vibration Spectrum (FFT)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (fftResult != null) {
                            "${fftResult.analyzedFrames} frames • Δf = ${"%.2f".format(fftResult.frequencyResolutionHz)} Hz"
                        } else {
                            "Spatial-ensemble Hann DFT over S Pen ROI"
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    enabled = !isAnalyzing,
                    onClick = onRunFft
                ) {
                    Icon(Icons.Default.Analytics, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (fftResult == null) "Analyze Hz" else "Re-Scan")
                }
            }

            if (isAnalyzing) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { analyzeProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = CyanPrimary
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
                // Dominant vibration frequency readout banner
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp)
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
                                text = "DOMINANT VIBRATION",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${"%.2f".format(fftResult.dominantFrequencyHz)} Hz",
                                fontSize = 24.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                                color = AmberPeak
                            )
                            Text(
                                text = "Prominence +${"%.1f".format(fftResult.snrDb)} dB above floor",
                                fontSize = 11.sp,
                                color = CyanPrimary
                            )
                        }

                        OutlinedButton(onClick = onLockBandToPeak) {
                            Icon(Icons.Default.CenterFocusStrong, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Lock Band", fontSize = 12.sp)
                        }
                    }
                }

                // Spectrum Canvas with EVM target bandpass highlight
                val maxFreq = max(1f, fftResult.nyquistHz)
                Column {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(145.dp)
                    ) {
                        val w = size.width
                        val h = size.height

                        // Subtle grid lines
                        val gridColor = Color(0xFF243147)
                        for (g in 1..3) {
                            val gy = h * (g / 4f)
                            drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1f)
                        }
                        for (gxIdx in 1..5) {
                            val gx = w * (gxIdx / 6f)
                            drawLine(gridColor, Offset(gx, 0f), Offset(gx, h), strokeWidth = 1f)
                        }

                        // Highlighted [selectedLowHz, selectedHighHz] bandpass filter window
                        val lowX = (selectedLowHz / maxFreq).coerceIn(0f, 1f) * w
                        val highX = (selectedHighHz / maxFreq).coerceIn(0f, 1f) * w
                        drawRect(
                            color = CyanPrimary.copy(alpha = 0.16f),
                            topLeft = Offset(lowX, 0f),
                            size = Size((highX - lowX).coerceAtLeast(2f), h)
                        )

                        // FFT Spectrum curve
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
                                        CyanPrimary.copy(alpha = 0.03f)
                                    )
                                )
                            )
                            drawPath(
                                path = strokePath,
                                color = CyanPrimary,
                                style = Stroke(width = 2.2.dp.toPx())
                            )

                            // Dominant peak vertical guide & marker dot
                            val peakX = (fftResult.dominantFrequencyHz / maxFreq).coerceIn(0f, 1f) * w
                            val peakY = h - (h * 0.88f) - 4f
                            drawLine(
                                color = AmberPeak.copy(alpha = 0.7f),
                                start = Offset(peakX, peakY),
                                end = Offset(peakX, h),
                                strokeWidth = 1.5.dp.toPx()
                            )
                            drawCircle(
                                color = AmberPeak,
                                radius = 5.dp.toPx(),
                                center = Offset(peakX, peakY)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("0 Hz", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${"%.0f".format(maxFreq * 0.5f)} Hz", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${"%.0f".format(maxFreq)} Hz (Nyquist)", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                if (fftResult.harmonics.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        fftResult.harmonics.forEachIndexed { idx, peak ->
                            Surface(
                                color = Color.White.copy(alpha = 0.06f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "P${idx + 1}: ${"%.1f".format(peak.frequencyHz)} Hz",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (idx == 0) AmberPeak else Color.White
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = "Draw a box or drop a crosshair on the vibrating edge above with the S Pen, then tap Analyze Hz to measure the exact oscillation frequency up to ${"%.0f".format(nyquistHz)} Hz.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
