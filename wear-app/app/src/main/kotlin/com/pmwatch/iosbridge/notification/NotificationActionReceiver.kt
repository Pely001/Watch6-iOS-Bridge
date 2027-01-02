package com.pmwatch.iosbridge.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pmwatch.iosbridge.ancs.ProcessedUidStore
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.state.BridgeStateRepository

/**
 * Handles swipe-to-dismiss, "Marcar lida", and incoming-call "Atender"/"Recusar" actions
 * on mirrored Wear OS notifications, forwarding ANCS commands to [AncsBridgeService].
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val uid = intent.getIntExtra(EXTRA_NOTIFICATION_UID, Int.MIN_VALUE)
        if (uid == Int.MIN_VALUE) return

        when (action) {
            ACTION_DISMISS_NOTIFICATION,
            ACTION_DECLINE_CALL,
            -> dismissNotification(context, uid)

            ACTION_ANSWER_CALL -> answerIncomingCall(context, uid)
        }
    }

    companion object {
        const val ACTION_DISMISS_NOTIFICATION = "com.pmwatch.iosbridge.notification.DISMISS"
        const val ACTION_ANSWER_CALL = "com.pmwatch.iosbridge.notification.ANSWER_CALL"
        const val ACTION_DECLINE_CALL = "com.pmwatch.iosbridge.notification.DECLINE_CALL"
        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"

        /**
         * Cancels the local watch notification/ringer, marks its UID processed, and requests
         * ANCS negative-action dismissal on the paired iPhone when the BLE bridge is active.
         */
        fun dismissNotification(context: Context, uid: Int) {
            dispatchNotificationAction(context, uid, AncsBridgeService.ACTION_DISMISS_NOTIFICATION)
        }

        /**
         * Cancels the local incoming-call alert/ringer and sends ANCS positive-action (Answer)
         * to the paired iPhone when the BLE bridge is active.
         */
        fun answerIncomingCall(context: Context, uid: Int) {
            dispatchNotificationAction(context, uid, AncsBridgeService.ACTION_ANSWER_CALL)
        }

        private fun dispatchNotificationAction(context: Context, uid: Int, serviceAction: String) {
            WearNotificationHelper.cancelIosNotification(context, uid)
            ProcessedUidStore(context).markProcessed(uid)
            BridgeStateRepository.removeRecentNotification(uid)

            if (BridgeStateRepository.uiState.value.serviceRunning) {
                val serviceIntent = Intent(context, AncsBridgeService::class.java).apply {
                    action = serviceAction
                    putExtra(AncsBridgeService.EXTRA_NOTIFICATION_UID, uid)
                }
                runCatching { context.startService(serviceIntent) }
            }
        }
    }
}
