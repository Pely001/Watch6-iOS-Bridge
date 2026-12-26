package com.pmwatch.iosbridge.state

import com.pmwatch.iosbridge.ancs.AppBrandInfo
import com.pmwatch.iosbridge.ancs.AppIconCategory
import com.pmwatch.iosbridge.model.BridgeUiState
import com.pmwatch.iosbridge.model.ConnectionStage
import com.pmwatch.iosbridge.model.LogEntry
import com.pmwatch.iosbridge.model.RecentNotificationUi
import com.pmwatch.iosbridge.model.ScannedIosDevice
import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe singleton state store shared between [com.pmwatch.iosbridge.ble.AncsBridgeService]
 * and the Wear OS Compose UI.
 */
object BridgeStateRepository {
    private const val MAX_LOG_ENTRIES = 80
    private const val MAX_RECENT_NOTIFICATIONS = 10

    private val nextLogId = AtomicLong(1L)
    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    private val logTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }
    private val shortTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm", Locale.getDefault())
    }

    /**
     * Updates the current service running flag, BLE connection stage, and connected peer metadata.
     */
    fun updateStatus(
        serviceRunning: Boolean? = null,
        stage: ConnectionStage? = null,
        connectedDeviceName: String? = _uiState.value.connectedDeviceName,
        connectedDeviceAddress: String? = _uiState.value.connectedDeviceAddress,
    ) {
        _uiState.update { current ->
            val running = serviceRunning ?: current.serviceRunning
            current.copy(
                serviceRunning = running,
                stage = stage ?: current.stage,
                connectedDeviceName = connectedDeviceName,
                connectedDeviceAddress = connectedDeviceAddress,
                isScanning = if (!running) false else current.isScanning,
                discoveredDevices = if (!running) emptyList() else current.discoveredDevices,
            )
        }
    }

    /**
     * Updates whether watch-side BLE scanning for iPhones is currently active.
     */
    fun setScanning(isScanning: Boolean) {
        _uiState.update { current ->
            current.copy(isScanning = isScanning)
        }
    }

    /**
     * Updates the list of candidate Apple/iPhone BLE peers discovered during scanning.
     */
    fun updateDiscoveredDevices(devices: List<ScannedIosDevice>) {
        _uiState.update { current ->
            current.copy(discoveredDevices = devices)
        }
    }

    /**
     * Records a delivered iOS notification for the session counter and recent feed.
     */
    fun recordReceivedNotification(
        uid: Int,
        appIdentifier: String = "",
        brand: AppBrandInfo,
        title: String,
        subtitle: String = "",
        message: String,
        supportsDismiss: Boolean = false,
    ) {
        val timestamp = shortTimeFormat.get()?.format(Date()) ?: "--:--"
        val item = RecentNotificationUi(
            uid = uid,
            appIdentifier = appIdentifier,
            appName = brand.displayName,
            monogram = brand.monogram,
            accentColor = brand.primaryColor,
            title = title.ifBlank { brand.displayName },
            subtitle = subtitle,
            message = message,
            timestamp = timestamp,
            supportsDismiss = supportsDismiss,
            isWhatsApp = brand.category == AppIconCategory.WHATSAPP,
            isTelegram = brand.category == AppIconCategory.TELEGRAM,
        )
        _uiState.update { current ->
            val filtered = current.recentNotifications.filterNot { it.uid == uid }
            current.copy(
                notificationsReceived = current.notificationsReceived + 1,
                recentNotifications = (listOf(item) + filtered).take(MAX_RECENT_NOTIFICATIONS),
            )
        }
    }

    /**
     * Removes a single notification from the in-app recent feed when dismissed/marked as read.
     */
    fun removeRecentNotification(uid: Int) {
        _uiState.update { current ->
            current.copy(recentNotifications = current.recentNotifications.filterNot { it.uid == uid })
        }
    }

    /**
     * Clears all items from the in-app recent notification feed.
     */
    fun clearRecentNotifications() {
        _uiState.update { current ->
            current.copy(recentNotifications = emptyList())
        }
    }

    /**
     * Updates whether incoming alerts should wake the watch screen.
     */
    fun setWakeScreenOnAlert(enabled: Boolean) {
        _uiState.update { current ->
            current.copy(wakeScreenOnAlert = enabled)
        }
    }

    /**
     * Updates whether pre-existing iPhone notifications are skipped on initial BLE connection.
     */
    fun setSkipPreExistingOnConnect(enabled: Boolean) {
        _uiState.update { current ->
            current.copy(skipPreExistingOnConnect = enabled)
        }
    }

    /**
     * Updates whether the bridge service automatically starts when the watch boots.
     */
    fun setAutoStartOnBoot(enabled: Boolean) {
        _uiState.update { current ->
            current.copy(autoStartOnBoot = enabled)
        }
    }

    /**
     * Updates whether the app is currently exempt from battery optimization.
     */
    fun setBatteryOptimizationIgnored(ignored: Boolean) {
        _uiState.update { current ->
            current.copy(batteryOptimizationIgnored = ignored)
        }
    }

    /**
     * Prepends a new timestamped log line, bounding history to [MAX_LOG_ENTRIES].
     */
    fun log(message: String, isError: Boolean = false) {
        val timestamp = logTimeFormat.get()?.format(Date()) ?: "--:--:--"
        val entry = LogEntry(
            id = nextLogId.getAndIncrement(),
            timestamp = timestamp,
            message = message,
            isError = isError,
        )
        _uiState.update { current ->
            current.copy(
                logs = (listOf(entry) + current.logs).take(MAX_LOG_ENTRIES),
            )
        }
    }

    /**
     * Clears debug logs displayed in the UI.
     */
    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    /**
     * Updates the cached homeserver WhatsApp configuration.
     */
    fun setServerConfig(config: WhatsAppServerConfig) {
        _uiState.update { it.copy(serverConfig = config) }
    }

    /**
     * Requests the UI to open directly into the WhatsApp flow for an ANCS notification.
     */
    fun setPendingWhatsAppTarget(target: WhatsAppNotificationTarget?) {
        _uiState.update { it.copy(pendingWhatsAppTarget = target) }
    }
}
