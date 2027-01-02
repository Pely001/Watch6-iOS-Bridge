package com.pmwatch.iosbridge.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pmwatch.iosbridge.ancs.ProcessedUidStore
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.state.BridgeStateRepository

/**
 * Handles swipe-to-dismiss, "Marcar lida", and incoming call Answer/Decline actions,
 * syncing ANCS notification actions back to [AncsBridgeService].
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val uid = intent?.getIntExtra(EXTRA_NOTIFICATION_UID, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (uid == Int.MIN_VALUE) return

        when (intent?.action) {
            ACTION_ANSWER_CALL -> answerIncomingCall(context, uid)
            ACTION_DISMISS_NOTIFICATION,
            ACTION_DECLINE_CALL,
            -> dismissNotification(context, uid)
        }
    }

    companion object {
        const val ACTION_DISMISS_NOTIFICATION = "com.pmwatch.iosbridge.notification.DISMISS"
        const val ACTION_ANSWER_CALL = "com.pmwatch.iosbridge.notification.ANSWER_CALL"
        const val ACTION_DECLINE_CALL = "com.pmwatch.iosbridge.notification.DECLINE_CALL"
        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"

        fun dismissNotification(context: Context, uid: Int) {
            WearNotificationHelper.cancelIosNotification(context, uid)
            ProcessedUidStore(context).markProcessed(uid)
            BridgeStateRepository.removeRecentNotification(uid)
            forwardActionToBridge(context, AncsBridgeService.ACTION_DISMISS_NOTIFICATION, uid)
        }

        fun answerIncomingCall(context: Context, uid: Int) {
            WearNotificationHelper.cancelIosNotification(context, uid)
            ProcessedUidStore(context).markProcessed(uid)
            BridgeStateRepository.removeRecentNotification(uid)
            forwardActionToBridge(context, AncsBridgeService.ACTION_ANSWER_CALL, uid)
        }

        private fun forwardActionToBridge(context: Context, serviceAction: String, uid: Int) {
            if (!BridgeStateRepository.uiState.value.serviceRunning) return
            val serviceIntent = Intent(context, AncsBridgeService::class.java).apply {
                action = serviceAction
                putExtra(AncsBridgeService.EXTRA_NOTIFICATION_UID, uid)
            }
            runCatching { context.startService(serviceIntent) }
        }
    }
}
