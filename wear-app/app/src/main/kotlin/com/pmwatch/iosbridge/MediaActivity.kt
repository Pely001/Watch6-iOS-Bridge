package com.pmwatch.iosbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.pmwatch.iosbridge.ui.MediaScreen
import com.pmwatch.iosbridge.ui.theme.BridgeTheme

/**
 * Standalone Wear OS launcher entry point for offline Bluetooth iPhone media control
 * (Spotify / Apple Music / Podcasts) via Apple Media Service (AMS) and bezel volume control.
 */
class MediaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BridgeTheme {
                MediaScreen(
                    showBackButton = false,
                    onBack = { finish() },
                )
            }
        }
    }
}
