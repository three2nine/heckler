package dev.stefan.heckler

import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.ui.HecklerApp
import dev.stefan.heckler.ui.Hk

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        Engine.init(applicationContext)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Hk.Accent, secondary = Hk.Accent2, background = Hk.Bg, surface = Hk.Bg,
                    onPrimary = Hk.DarkText, onBackground = Hk.Ink, onSurface = Hk.Ink
                ),
                typography = Typography()
            ) {
                HecklerApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Engine.setAppForeground(true)
    }

    override fun onPause() {
        Engine.setAppForeground(false)
        super.onPause()
    }

    /**
     * Optional hardware trigger: volume up/down while heckler is in the foreground (and the
     * hardware trigger setting is on) logs a cut-out. Screen-off volume keys are not intercepted.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && event != null && event.repeatCount == 0) {
            val s = SettingsStore.current
            if (s.listening.hardwareTrigger && Engine.isRunning && Engine.ui.value.buttonMode == "foreground") {
                val ok = Engine.registerTap("hardware_volume_key")
                Toast.makeText(this, if (ok) "heckler: cut-out logged (volume key)" else "heckler: cut-out ignored (lockout)", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
