package com.kinetism.app

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.ui.KinetismRoot
import com.kinetism.ui.theme.KinetismTheme
import com.kinetism.ui.theme.Palettes

class MainActivity : ComponentActivity() {
    private var deepLink by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as KinetismApplication).container
        // Read before the first frame, so a chosen Black or White never flashes the other mode.
        applyMode(container.appearance.current().appearance.isDark(systemDark()))
        // A recreated activity still carries its launch intent, whose link was already followed.
        if (savedInstanceState == null) deepLink = intent?.getStringExtra(EXTRA_DEEP_LINK)
        setContent {
            val prefs by container.appearance.prefsFlow.collectAsStateWithLifecycle()
            val dark = prefs.appearance.isDark(isSystemInDarkTheme())
            LaunchedEffect(dark) { applyMode(dark) }
            KinetismTheme(dark = dark) {
                KinetismRoot(container, deepLink, onDeepLinkHandled = { deepLink = null })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as KinetismApplication).container.engineeringRecording.setForeground(true)
    }

    override fun onStop() {
        // A rotation or theme change is not the app leaving the screen.
        if (!isChangingConfigurations) (application as KinetismApplication).container.engineeringRecording.setForeground(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        deepLink = intent.getStringExtra(EXTRA_DEEP_LINK)
    }

    private fun systemDark(): Boolean = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** System bar icons and the window behind the app follow the effective mode. */
    private fun applyMode(dark: Boolean) {
        val transparent = android.graphics.Color.TRANSPARENT
        val bars = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        window.setBackgroundDrawable((if (dark) Palettes.Dark else Palettes.Light).canvas.toArgb().toDrawable())
    }

    companion object {
        const val EXTRA_DEEP_LINK = "kinetism.deep_link"
    }
}
