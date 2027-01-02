package com.pmwatch.iosbridge.model

import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig

/**
 * Current lifecycle stage of the BLE/ANCS bridge service.
 */
enum class ConnectionStage(val label: String) {
    STOPPED("Desconectado"),
    ADVERTISING("Aguardando iPhone"),
    SCANNING("Buscando iPhone..."),
    CONNECTING("Conectando..."),
    BONDING("Pareando..."),
    SUBSCRIBED("Conectado"),
    ERROR("Sem conexão"),
}

/**
 * Candidate iPhone/Apple BLE peer discovered during active watch-side scanning.
 */
data class ScannedIosDevice(
    val address: String,
    val displayName: String,
    val rssi: Int,
    val isBonded: Boolean,
    val isLikelyIphone: Boolean,
)

/**
 * Compact summary of a recently delivered iPhone notification shown in the watch UI.
 */
data class RecentNotificationUi(
    val uid: Int,
    val appIdentifier: String = "",
    val appName: String,
    val monogram: String,
    val accentColor: Int,
    val title: String,
    val subtitle: String = "",
    val message: String,
    val timestamp: String,
    val supportsDismiss: Boolean = false,
    val isWhatsApp: Boolean = false,
    val isTelegram: Boolean = false,
)

/**
 * Single timestamped debug log entry displayed on the watch UI.
 */
data class LogEntry(
    val id: Long,
    val timestamp: String,
    val message: String,
    val isError: Boolean = false,
)

/**
 * Immutable snapshot of the bridge state observed by the Wear OS UI.
 */
data class BridgeUiState(
    val serviceRunning: Boolean = false,
    val stage: ConnectionStage = ConnectionStage.STOPPED,
    val connectedDeviceName: String? = null,
    val connectedDeviceAddress: String? = null,
    val notificationsReceived: Int = 0,
    val wakeScreenOnAlert: Boolean = true,
    val skipPreExistingOnConnect: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val batteryOptimizationIgnored: Boolean = false,
    val isScanning: Boolean = false,
    val discoveredDevices: List<ScannedIosDevice> = emptyList(),
    val recentNotifications: List<RecentNotificationUi> = emptyList(),
    val logs: List<LogEntry> = emptyList(),
    val serverConfig: WhatsAppServerConfig = WhatsAppServerConfig(),
    val pendingWhatsAppTarget: WhatsAppNotificationTarget? = null,
)

/**
 * ANCS EventID values defined in the Apple Notification Center Service specification.
 */
enum class AncsEventId(val code: Int) {
    ADDED(0),
    MODIFIED(1),
    REMOVED(2);

    companion object {
        fun fromCode(code: Int): AncsEventId? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Parsed 8-byte payload from the ANCS Notification Source characteristic.
 */
data class AncsNotificationEvent(
    val eventId: AncsEventId,
    val eventFlags: Int,
    val categoryId: Int,
    val categoryCount: Int,
    val notificationUid: Int,
) {
    val isSilent: Boolean get() = (eventFlags and 0x01) != 0
    val isImportant: Boolean get() = (eventFlags and 0x02) != 0
    val isPreExisting: Boolean get() = (eventFlags and 0x04) != 0
    val hasPositiveAction: Boolean get() = (eventFlags and 0x08) != 0
    val hasNegativeAction: Boolean get() = (eventFlags and 0x10) != 0
}

/**
 * Reassembled notification attributes fetched from the ANCS Data Source characteristic.
 */
data class AncsParsedNotification(
    val notificationUid: Int,
    val appIdentifier: String,
    val appDisplayName: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val categoryId: Int = 0,
    val isSilent: Boolean = false,
    val isPreExisting: Boolean = false,
    val hasPositiveAction: Boolean = false,
    val hasNegativeAction: Boolean = false,
)

/**
 * Active incoming call state mirrored from iOS ANCS for full-screen call UI and auto-dismiss.
 */
data class ActiveIncomingCall(
    val uid: Int,
    val callerName: String,
    val appName: String,
    val subtitle: String,
    val accentColor: Int,
    val hasPositiveAction: Boolean,
    val hasNegativeAction: Boolean,
)
