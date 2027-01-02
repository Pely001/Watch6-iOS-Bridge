package com.pmwatch.iosbridge.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.pmwatch.iosbridge.IncomingCallActivity
import com.pmwatch.iosbridge.MainActivity
import com.pmwatch.iosbridge.R
import com.pmwatch.iosbridge.TelegramActivity
import com.pmwatch.iosbridge.WhatsAppActivity
import com.pmwatch.iosbridge.ancs.AncsConstants
import com.pmwatch.iosbridge.ancs.AppBrandCatalog
import com.pmwatch.iosbridge.ancs.AppBrandInfo
import com.pmwatch.iosbridge.ancs.AppIconCategory
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.model.ActiveIncomingCall
import com.pmwatch.iosbridge.model.AncsParsedNotification
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.whatsapp.MessagingPlatform

/**
 * Manages Wear OS notification channels and renders iOS ANCS notifications locally on the watch
 * with per-app icons, colors, and MessagingStyle badges.
 */
object WearNotificationHelper {
    const val CHANNEL_SERVICE_ID = "ancs_bridge_service"
    const val CHANNEL_ALERTS_ID = "ancs_ios_alerts_v2"
    const val CHANNEL_SILENT_ID = "ancs_ios_silent"
    const val CHANNEL_CALLS_ID = "ancs_ios_calls"

    private const val LEGACY_CHANNEL_ALERTS_ID = "ancs_ios_alerts"
    private const val ANCS_TAG = "ancs"
    private const val TEST_NOTIFICATION_ID = 9001
    private const val WAKE_LOCK_TIMEOUT_MS = 3500L

    /**
     * Registers all required notification channels (safe to call repeatedly).
     */
    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ALERTS_ID) }

        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE_ID,
            context.getString(R.string.channel_service_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_service_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            context.getString(R.string.channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_alerts_desc)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 250L, 120L, 250L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val silentChannel = NotificationChannel(
            CHANNEL_SILENT_ID,
            context.getString(R.string.channel_silent_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_silent_desc)
            setSound(null, null)
            enableVibration(false)
        }

        val callsChannel = NotificationChannel(
            CHANNEL_CALLS_ID,
            context.getString(R.string.channel_calls_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_calls_desc)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 500L, 350L, 500L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        manager.createNotificationChannels(listOf(serviceChannel, alertsChannel, silentChannel, callsChannel))
    }

    /**
     * Builds the persistent foreground notification shown while [AncsBridgeService] is active.
     */
    fun buildForegroundNotification(context: Context, statusText: String): Notification {
        ensureChannels(context)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(context, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            context,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(context, CHANNEL_SERVICE_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Parar", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /**
     * Displays a native Wear OS notification representing an incoming or modified iOS notification.
     *
     * Note: ANCS `EventFlagSilent` only reflects the iPhone's physical Silent/Mute switch; live
     * notifications (`!isPreExisting`) still alert on the watch, while pre-existing backlog items
     * remain quiet.
     */
    fun postIosNotification(context: Context, item: AncsParsedNotification) {
        if (!hasNotificationPermission(context)) {
            BridgeStateRepository.log("Sem permissão POST_NOTIFICATIONS para exibir alerta", isError = true)
            return
        }
        ensureChannels(context)

        val brand = AppBrandCatalog.resolve(item.appIdentifier, item.appDisplayName)
        if (item.categoryId == AncsConstants.CATEGORY_INCOMING_CALL && !item.isPreExisting) {
            postIncomingCallNotification(context, item, brand)
            return
        }

        val smallIconRes = AppBrandIconRenderer.getSmallIconRes(brand.category)
        val badgeBitmap = AppBrandIconRenderer.getBadgeBitmap(context, brand)

        val isQuiet = item.isPreExisting
        val channelId = if (isQuiet) CHANNEL_SILENT_ID else CHANNEL_ALERTS_ID

        val senderTitle = when {
            item.title.isNotBlank() && item.subtitle.isNotBlank() -> "${item.title} • ${item.subtitle}"
            item.title.isNotBlank() -> item.title
            item.subtitle.isNotBlank() -> item.subtitle
            else -> brand.displayName
        }
        val bodyText = item.message.ifBlank { item.subtitle }.ifBlank { senderTitle }
        val nowMs = System.currentTimeMillis()

        val person = Person.Builder()
            .setName(senderTitle)
            .setIcon(IconCompat.createWithBitmap(badgeBitmap))
            .build()

        val messagingStyle = NotificationCompat.MessagingStyle(person)
            .setConversationTitle(brand.displayName)
            .setGroupConversation(true)
            .addMessage(bodyText, nowMs, person)

        val messagingPlatform = when {
            item.notificationUid == TEST_NOTIFICATION_ID -> null
            brand.category == AppIconCategory.WHATSAPP -> MessagingPlatform.WHATSAPP
            brand.category == AppIconCategory.TELEGRAM -> MessagingPlatform.TELEGRAM
            else -> null
        }
        val targetActivity = when (messagingPlatform) {
            MessagingPlatform.WHATSAPP -> WhatsAppActivity::class.java
            MessagingPlatform.TELEGRAM -> TelegramActivity::class.java
            null -> MainActivity::class.java
        }
        val openIntent = Intent(context, targetActivity).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (messagingPlatform != null) {
                putExtra(EXTRA_MESSAGING_PLATFORM, messagingPlatform.name)
                putExtra(EXTRA_WHATSAPP_UID, item.notificationUid)
                putExtra(EXTRA_WHATSAPP_TITLE, item.title)
                putExtra(EXTRA_WHATSAPP_SUBTITLE, item.subtitle)
                putExtra(EXTRA_WHATSAPP_MESSAGE, bodyText)
            }
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            item.notificationUid,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(smallIconRes)
            .setColor(brand.primaryColor)
            .setLargeIcon(badgeBitmap)
            .setSubText(brand.displayName)
            .setContentTitle("$senderTitle (${brand.displayName})")
            .setContentText(bodyText)
            .setStyle(messagingStyle)
            .setCategory(mapCategory(item.categoryId))
            .setWhen(nowMs)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)

        if (isQuiet) {
            builder
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setSilent(true)
        } else {
            builder
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
        }

        if (item.notificationUid != TEST_NOTIFICATION_ID) {
            val dismissIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_DISMISS_NOTIFICATION
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, item.notificationUid)
            }
            val dismissPendingIntent = PendingIntent.getBroadcast(
                context,
                item.notificationUid xor 0x5A5A5A5A,
                dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setDeleteIntent(dismissPendingIntent)
            if (messagingPlatform != null) {
                val replyPendingIntent = PendingIntent.getActivity(
                    context,
                    item.notificationUid xor 0x3C3C3C3C,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(0, "Responder", replyPendingIntent)
            }
            if (item.hasNegativeAction) {
                builder.addAction(0, "Marcar lida", dismissPendingIntent)
            }
        }

        NotificationManagerCompat.from(context).notify(ANCS_TAG, item.notificationUid, builder.build())

        if (!isQuiet && shouldWakeScreen(context)) {
            wakeWatchScreen(context)
        }
    }

    private fun postIncomingCallNotification(
        context: Context,
        item: AncsParsedNotification,
        brand: AppBrandInfo,
    ) {
        val resolved = CallerDirectory.resolveCallerInstant(
            context = context,
            title = item.title,
            subtitle = item.subtitle,
            message = item.message,
            brandDisplayName = brand.displayName,
        )
        var callerName = resolved.displayName
        val callDetail = resolved.subtitle

        BridgeStateRepository.setActiveIncomingCall(
            ActiveIncomingCall(
                uid = item.notificationUid,
                callerName = callerName,
                appName = brand.displayName,
                subtitle = callDetail,
                accentColor = brand.primaryColor,
                hasPositiveAction = item.hasPositiveAction,
                hasNegativeAction = item.hasNegativeAction,
            ),
        )
        CallRingerController.startRinging(context, item.notificationUid)

        notifyIncomingCall(context, item, brand, callerName, callDetail)

        if (!resolved.resolved && resolved.phoneDigits != null) {
            CallerDirectory.resolveOnlineAsync(context, resolved.phoneDigits) { resolvedName ->
                callerName = resolvedName
                if (BridgeStateRepository.activeIncomingCall.value?.uid == item.notificationUid) {
                    BridgeStateRepository.updateActiveIncomingCallCaller(
                        uid = item.notificationUid,
                        callerName = resolvedName,
                        subtitle = callDetail,
                    )
                    notifyIncomingCall(context, item, brand, resolvedName, callDetail)
                }
            }
        }

        if (shouldWakeScreen(context)) {
            wakeWatchScreen(context)
        }
    }

    private fun notifyIncomingCall(
        context: Context,
        item: AncsParsedNotification,
        brand: AppBrandInfo,
        callerName: String,
        callDetail: String,
    ) {
        if (!hasNotificationPermission(context)) return
        val smallIconRes = AppBrandIconRenderer.getSmallIconRes(brand.category)
        val badgeBitmap = AppBrandIconRenderer.getBadgeBitmap(context, brand)

        val callUiIntent = Intent(context, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(IncomingCallActivity.EXTRA_CALL_UID, item.notificationUid)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            item.notificationUid xor 0x1A2B3C4D,
            callUiIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val declineIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DECLINE_CALL
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, item.notificationUid)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            context,
            item.notificationUid xor 0x5A5A5A5A,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_CALLS_ID)
            .setSmallIcon(smallIconRes)
            .setColor(brand.primaryColor)
            .setLargeIcon(badgeBitmap)
            .setSubText(brand.displayName)
            .setContentTitle(callerName)
            .setContentText(callDetail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(callDetail))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setDeleteIntent(declinePendingIntent)

        if (item.hasPositiveAction) {
            val answerIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_ANSWER_CALL
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, item.notificationUid)
            }
            val answerPendingIntent = PendingIntent.getBroadcast(
                context,
                item.notificationUid xor 0x2F2F2F2F,
                answerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Atender", answerPendingIntent)
        }

        val declineLabel = if (item.hasNegativeAction) "Recusar" else "Dispensar"
        builder.addAction(0, declineLabel, declinePendingIntent)

        NotificationManagerCompat.from(context).notify(ANCS_TAG, item.notificationUid, builder.build())
    }

    /**
     * Dismisses a mirrored iOS notification when iOS sends an ANCS Removed event.
     */
    fun cancelIosNotification(context: Context, notificationUid: Int) {
        NotificationManagerCompat.from(context).cancel(ANCS_TAG, notificationUid)
        CallRingerController.stopRinging(notificationUid)
        BridgeStateRepository.clearActiveIncomingCallIfMatches(notificationUid)
    }

    /**
     * Stops any active incoming-call vibration (e.g. when the BLE service disconnects).
     */
    fun stopCallRinging() {
        CallRingerController.stopRinging()
    }

    /**
     * Triggers a local test notification on the watch using the per-app badge renderer.
     */
    fun postTestNotification(context: Context) {
        val sample = AncsParsedNotification(
            notificationUid = TEST_NOTIFICATION_ID,
            appIdentifier = "net.whatsapp.WhatsApp",
            appDisplayName = "WhatsApp",
            title = "Teste de Notificação",
            subtitle = "",
            message = "Ícone por app e alerta com tela acesa funcionando no Galaxy Watch 6.",
            categoryId = AncsConstants.CATEGORY_SOCIAL,
            isSilent = false,
            isPreExisting = false,
        )
        postIosNotification(context, sample)
        BridgeStateRepository.log("Notificação de teste disparada")
    }

    private fun shouldWakeScreen(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAKE_SCREEN_ON_ALERT, true)
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun wakeWatchScreen(context: Context) {
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            if (!pm.isInteractive) {
                val wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "iosbridge:alert_wake",
                )
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun mapCategory(ancsCategory: Int): String = when (ancsCategory) {
        AncsConstants.CATEGORY_INCOMING_CALL -> NotificationCompat.CATEGORY_CALL
        AncsConstants.CATEGORY_MISSED_CALL -> NotificationCompat.CATEGORY_MISSED_CALL
        AncsConstants.CATEGORY_SOCIAL -> NotificationCompat.CATEGORY_SOCIAL
        AncsConstants.CATEGORY_SCHEDULE -> NotificationCompat.CATEGORY_EVENT
        AncsConstants.CATEGORY_EMAIL -> NotificationCompat.CATEGORY_EMAIL
        else -> NotificationCompat.CATEGORY_MESSAGE
    }

    private const val PREFS_NAME = "ancs_bridge_prefs"
    private const val KEY_WAKE_SCREEN_ON_ALERT = "wake_screen_on_alert"

    const val EXTRA_MESSAGING_PLATFORM = "extra_messaging_platform"
    const val EXTRA_WHATSAPP_UID = "extra_whatsapp_uid"
    const val EXTRA_WHATSAPP_TITLE = "extra_whatsapp_title"
    const val EXTRA_WHATSAPP_SUBTITLE = "extra_whatsapp_subtitle"
    const val EXTRA_WHATSAPP_MESSAGE = "extra_whatsapp_message"
}
