package com.pmwatch.iosbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pmwatch.iosbridge.health.HealthLocalStore
import com.pmwatch.iosbridge.health.HealthSyncManager
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.ui.HealthScreen
import com.pmwatch.iosbridge.ui.theme.BridgeTheme
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore

/**
 * Standalone Wear OS launcher entry point for the Saúde (Health) dashboard,
 * mirroring Samsung Health's watch app experience with direct heart rate measurement
 * and iPhone PWA sync.
 */
class HealthActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeStateRepository.setServerConfig(ServerConfigStore.load(this))
        val healthSnap = HealthLocalStore.load(this)
        BridgeStateRepository.setHealthSnapshot(healthSnap)
        if (healthSnap.monitoringEnabled) {
            HealthSyncManager.schedulePeriodicSync(this)
        }

        setContent {
            val uiState by BridgeStateRepository.uiState.collectAsStateWithLifecycle()

            BridgeTheme {
                HealthScreen(
                    serverConfig = uiState.serverConfig,
                    showBackChip = false,
                    onBack = { finish() },
                )
            }
        }
    }
}
