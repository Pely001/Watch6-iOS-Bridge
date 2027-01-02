package com.pmwatch.iosbridge.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.pmwatch.iosbridge.health.HealthSyncManager
import com.pmwatch.iosbridge.state.BridgeStateRepository

/**
 * Automatically starts [AncsBridgeService] when the watch finishes booting or after app updates,
 * provided the user has enabled `auto_start_on_boot` (enabled by default).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        HealthSyncManager.restoreMonitoringInBackground(context)
        val autoStart = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, true)
        if (!autoStart) return

        val serviceIntent = Intent(context, AncsBridgeService::class.java).apply {
            this.action = AncsBridgeService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            BridgeStateRepository.log(
                "Auto-início no boot bloqueado (${err.javaClass.simpleName}); abra o app uma vez",
                isError = true,
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "ancs_bridge_prefs"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
    }
}
