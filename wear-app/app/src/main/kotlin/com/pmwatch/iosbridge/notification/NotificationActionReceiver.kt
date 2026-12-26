package com.pmwatch.iosbridge.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pmwatch.iosbridge.ancs.ProcessedUidStore
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.state.BridgeStateRepository

/**
 * Handles swipe-to-dismiss and "Marcar lida" actions on mirrored Wear OS notifications,
 * persisting the read state locally and forwarding ANCS dismiss requests to [AncsBridgeService].
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DISMISS_NOTIFICATION) return
        val uid = intent.getIntExtra(EXTRA_NOTIFICATION_UID, Int.MIN_VALUE)
        if (uid == Int.MIN_VALUE) return
        dismissNotification(context, uid)
    }

    companion object {
        const val ACTION_DISMISS_NOTIFICATION = "com.pmwatch.iosbridge.notification.DISMISS"
        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"

        /**
         * Cancels the local watch notification, marks its UID processed, and requests
         * ANCS negative-action dismissal on the paired iPhone when the BLE bridge is active.
         */
        fun dismissNotification(context: Context, uid: Int) {
            WearNotificationHelper.cancelIosNotification(context, uid)
            ProcessedUidStore(context).markProcessed(uid)
            BridgeStateRepository.removeRecentNotification(uid)

            if (BridgeStateRepository.uiState.value.serviceRunning) {
                val serviceIntent = Intent(context, AncsBridgeService::class.java).apply {
                    action = AncsBridgeService.ACTION_DISMISS_NOTIFICATION
                    putExtra(AncsBridgeService.EXTRA_NOTIFICATION_UID, uid)
                }
                runCatching { context.startService(serviceIntent) }
            }
        }
    }
}
