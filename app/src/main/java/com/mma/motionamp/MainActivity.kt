package com.mma.motionamp

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.mma.motionamp.ui.MmaAppRoot
import com.mma.motionamp.ui.theme.MmaTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        val displayHz = requestOptimalDisplayRefreshRate()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            MmaTheme {
                MmaAppRoot(displayRefreshHz = displayHz)
            }
        }
    }

    /**
     * Selects the highest native-resolution display refresh rate (e.g., 90/120/144 Hz)
     * when available for smooth vibration playback and low-latency ROI tracking.
     * Leaves 60 Hz panels untouched.
     */
    private fun requestOptimalDisplayRefreshRate(): Float {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return 60f

        val modes = currentDisplay.supportedModes
        val activeMode = currentDisplay.mode
        val bestMode = modes
            .filter {
                it.physicalWidth == activeMode.physicalWidth &&
                    it.physicalHeight == activeMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: modes.maxByOrNull { it.refreshRate }
            ?: activeMode

        if (bestMode.refreshRate > 61f) {
            val attrs = window.attributes
            attrs.preferredDisplayModeId = bestMode.modeId
            window.attributes = attrs
        }
        return bestMode.refreshRate.coerceAtLeast(60f)
    }
}
