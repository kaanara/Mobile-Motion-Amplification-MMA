package com.mma.s25ultra

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.mma.s25ultra.ui.MmaAppRoot
import com.mma.s25ultra.ui.theme.MmaS25UltraTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        requestS25Ultra120HzDisplayMode()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            MmaS25UltraTheme {
                MmaAppRoot()
            }
        }
    }

    /**
     * Locks the Samsung Galaxy S25 Ultra Dynamic AMOLED 2X LTPO panel to its highest
     * available refresh rate (120 Hz) at native resolution for ultra-smooth vibration playback
     * and low-latency S Pen ROI tracking.
     */
    private fun requestS25Ultra120HzDisplayMode() {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val modes = currentDisplay.supportedModes
        val activeMode = currentDisplay.mode
        val best120Mode = modes
            .filter {
                it.physicalWidth == activeMode.physicalWidth &&
                    it.physicalHeight == activeMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: modes.maxByOrNull { it.refreshRate }

        if (best120Mode != null && best120Mode.refreshRate >= 90f) {
            val attrs = window.attributes
            attrs.preferredDisplayModeId = best120Mode.modeId
            window.attributes = attrs
        }
    }
}
