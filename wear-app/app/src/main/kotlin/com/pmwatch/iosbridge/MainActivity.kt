package com.pmwatch.iosbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.health.HealthLocalStore
import com.pmwatch.iosbridge.health.HealthSyncManager
import com.pmwatch.iosbridge.notification.NotificationActionReceiver
import com.pmwatch.iosbridge.notification.WearNotificationHelper
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.ui.BridgeScreen
import com.pmwatch.iosbridge.ui.theme.BridgeTheme
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore
import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import java.util.Locale

/**
 * Wear OS entry point handling runtime BLE/Location/Notification permissions, Bluetooth enablement,
 * battery optimization exemption, watch-side iPhone scanning, and service lifecycle controls.
 */
class MainActivity : ComponentActivity() {

    private enum class PendingAction {
        START_SERVICE,
        SCAN_IOS,
        MAKE_DISCOVERABLE,
    }

    private var pendingAction: PendingAction? = null
    private var pendingAdbSetup by mutableStateOf<Pair<String, String>?>(null)
    private var voiceCallback: ((String) -> Unit)? = null

    @SuppressLint("MissingPermission", "BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WearNotificationHelper.ensureChannels(this)
        val prefs = getSharedPreferences("ancs_bridge_prefs", MODE_PRIVATE)
        BridgeStateRepository.setWakeScreenOnAlert(prefs.getBoolean("wake_screen_on_alert", true))
        BridgeStateRepository.setSkipPreExistingOnConnect(prefs.getBoolean("skip_pre_existing_on_connect", true))
        BridgeStateRepository.setAutoStartOnBoot(prefs.getBoolean("auto_start_on_boot", true))
        BridgeStateRepository.setServerConfig(ServerConfigStore.load(this))
        val healthSnap = HealthLocalStore.load(this)
        BridgeStateRepository.setHealthSnapshot(healthSnap)
        if (healthSnap.monitoringEnabled) {
            HealthSyncManager.schedulePeriodicSync(this)
        }
        refreshBatteryOptimizationState()
        handleIncomingIntent(intent)

        setContent {
            val uiState by BridgeStateRepository.uiState.collectAsStateWithLifecycle()

            val voiceLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                val spoken = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                val cb = voiceCallback
                voiceCallback = null
                if (result.resultCode == RESULT_OK && spoken.isNotEmpty() && cb != null) {
                    cb(spoken)
                }
            }

            val discoverableLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                if (result.resultCode == RESULT_CANCELED) {
                    BridgeStateRepository.log("Modo visível cancelado", isError = false)
                } else {
                    BridgeStateRepository.log("Relógio visível nos Ajustes de Bluetooth por 5 min")
                }
            }

            val enableBluetoothLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult(),
            ) {
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                val action = pendingAction
                pendingAction = null
                if (adapter?.isEnabled == true) {
                    if (action != null) {
                        executePendingAction(action) { discIntent ->
                            discoverableLauncher.launch(discIntent)
                        }
                    }
                } else {
                    BridgeStateRepository.log("Bluetooth precisa estar ativado", isError = true)
                }
            }

            val permissionsLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions(),
            ) { results ->
                val denied = results.filterValues { !it }.keys
                val action = pendingAction
                if (denied.isEmpty() && action != null) {
                    ensureBluetoothEnabledAndRun(
                        action = action,
                        onRequestEnable = { enableIntent ->
                            enableBluetoothLauncher.launch(enableIntent)
                        },
                        onRequestDiscoverable = { discIntent ->
                            discoverableLauncher.launch(discIntent)
                        },
                    )
                } else if (denied.isNotEmpty()) {
                    pendingAction = null
                    BridgeStateRepository.log(
                        "Permissões negadas: ${denied.joinToString { it.substringAfterLast('.') }}",
                        isError = true,
                    )
                }
            }

            fun runWithChecks(action: PendingAction) {
                pendingAction = action
                val missing = missingRuntimePermissions()
                if (missing.isNotEmpty()) {
                    permissionsLauncher.launch(missing.toTypedArray())
                } else {
                    ensureBluetoothEnabledAndRun(
                        action = action,
                        onRequestEnable = { enableIntent ->
                            enableBluetoothLauncher.launch(enableIntent)
                        },
                        onRequestDiscoverable = { discIntent ->
                            discoverableLauncher.launch(discIntent)
                        },
                    )
                }
            }

            BridgeTheme {
                BridgeScreen(
                    uiState = uiState,
                    pendingAdbSetup = pendingAdbSetup,
                    onToggleService = {
                        if (uiState.serviceRunning) {
                            stopAncsService()
                        } else {
                            runWithChecks(PendingAction.START_SERVICE)
                        }
                    },
                    onScanIos = {
                        runWithChecks(PendingAction.SCAN_IOS)
                    },
                    onSelectDevice = { address ->
                        connectToScannedDevice(address)
                    },
                    onMakeDiscoverable = {
                        runWithChecks(PendingAction.MAKE_DISCOVERABLE)
                    },
                    onSendTestNotification = {
                        WearNotificationHelper.postTestNotification(this)
                    },
                    onToggleWakeScreen = {
                        val next = !uiState.wakeScreenOnAlert
                        prefs.edit().putBoolean("wake_screen_on_alert", next).apply()
                        BridgeStateRepository.setWakeScreenOnAlert(next)
                        BridgeStateRepository.log(
                            "Acender tela ao receber alerta: ${if (next) "ATIVADO" else "DESATIVADO"}",
                        )
                    },
                    onToggleSkipPreExisting = {
                        val next = !uiState.skipPreExistingOnConnect
                        prefs.edit().putBoolean("skip_pre_existing_on_connect", next).apply()
                        BridgeStateRepository.setSkipPreExistingOnConnect(next)
                        BridgeStateRepository.log(
                            if (next) "Somente novas ao conectar: ATIVADO" else "Sincronizar até 5 pendentes ao conectar",
                        )
                    },
                    onToggleAutoStart = {
                        val next = !uiState.autoStartOnBoot
                        prefs.edit().putBoolean("auto_start_on_boot", next).apply()
                        BridgeStateRepository.setAutoStartOnBoot(next)
                        BridgeStateRepository.log(
                            "Iniciar automaticamente no boot: ${if (next) "ATIVADO" else "DESATIVADO"}",
                        )
                    },
                    onRequestBatteryOptimization = {
                        requestBatteryOptimizationExemption()
                    },
                    onMarkAllRead = {
                        clearAllNotifications()
                    },
                    onClearLogs = {
                        BridgeStateRepository.clearLogs()
                    },
                    onSaveServerConfig = { updated ->
                        ServerConfigStore.save(this, updated)
                        BridgeStateRepository.setServerConfig(updated)
                    },
                    onAcceptAdbSetup = {
                        val setup = pendingAdbSetup
                        pendingAdbSetup = null
                        if (setup != null) {
                            val updated = uiState.serverConfig.copy(
                                baseUrl = setup.first,
                                bearerToken = setup.second,
                            )
                            ServerConfigStore.save(this, updated)
                            BridgeStateRepository.setServerConfig(updated)
                        }
                    },
                    onDismissAdbSetup = {
                        pendingAdbSetup = null
                    },
                    onClearPendingWhatsAppTarget = {
                        BridgeStateRepository.setPendingWhatsAppTarget(null)
                    },
                    onOpenWhatsAppNotification = { target ->
                        BridgeStateRepository.setPendingWhatsAppTarget(target)
                    },
                    onDismissNotificationUid = { uid ->
                        NotificationActionReceiver.dismissNotification(this, uid)
                    },
                    onRequestVoiceInput = { callback ->
                        voiceCallback = callback
                        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                            )
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale("pt", "BR").toLanguageTag())
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "Fale sua resposta")
                        }
                        runCatching {
                            voiceLauncher.launch(speechIntent)
                        }.onFailure {
                            voiceCallback = null
                            BridgeStateRepository.log("Ditado por voz indisponível neste relógio", isError = true)
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        val waTitle = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_TITLE)
        if (!waTitle.isNullOrBlank()) {
            val rawUid = intent.getIntExtra(WearNotificationHelper.EXTRA_WHATSAPP_UID, Int.MIN_VALUE)
            BridgeStateRepository.setPendingWhatsAppTarget(
                WhatsAppNotificationTarget(
                    notificationUid = rawUid.takeIf { it != Int.MIN_VALUE },
                    title = waTitle,
                    subtitle = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_SUBTITLE).orEmpty(),
                    message = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_MESSAGE).orEmpty(),
                ),
            )
            intent.removeExtra(WearNotificationHelper.EXTRA_WHATSAPP_TITLE)
        }

        val setupUrl = intent.getStringExtra(EXTRA_SETUP_URL)?.trim().orEmpty()
        val setupToken = intent.getStringExtra(EXTRA_SETUP_TOKEN)?.trim().orEmpty()
        if (setupUrl.isNotEmpty() && setupToken.isNotEmpty()) {
            pendingAdbSetup = setupUrl.trimEnd('/') to setupToken
            intent.removeExtra(EXTRA_SETUP_URL)
            intent.removeExtra(EXTRA_SETUP_TOKEN)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptimizationState()
    }

    private fun refreshBatteryOptimizationState() {
        val pm = getSystemService(PowerManager::class.java)
        val ignored = pm?.isIgnoringBatteryOptimizations(packageName) ?: false
        BridgeStateRepository.setBatteryOptimizationIgnored(ignored)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            BridgeStateRepository.setBatteryOptimizationIgnored(true)
            BridgeStateRepository.log("App já está sem restrições de bateria")
            return
        }

        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        val started = runCatching { startActivity(directIntent) }.isSuccess
        if (!started) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                BridgeStateRepository.log("Abra Configurações > Bateria no relógio para liberar 2º plano", isError = true)
            }
        }
    }

    private fun missingRuntimePermissions(): List<String> {
        val required = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        return required.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureBluetoothEnabledAndRun(
        action: PendingAction,
        onRequestEnable: (Intent) -> Unit,
        onRequestDiscoverable: (Intent) -> Unit,
    ) {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            pendingAction = null
            BridgeStateRepository.log("Adaptador Bluetooth indisponível", isError = true)
            return
        }
        if (!adapter.isEnabled) {
            onRequestEnable(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        pendingAction = null
        executePendingAction(action, onRequestDiscoverable)
    }

    private fun executePendingAction(
        action: PendingAction,
        onRequestDiscoverable: (Intent) -> Unit,
    ) {
        when (action) {
            PendingAction.START_SERVICE -> startAncsService()
            PendingAction.SCAN_IOS -> {
                if (!isLocationServiceEnabled()) {
                    BridgeStateRepository.log(
                        "Ative a Localização (GPS) do relógio para buscar o iPhone",
                        isError = true,
                    )
                    runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                    return
                }
                startIosScan()
            }

            PendingAction.MAKE_DISCOVERABLE -> {
                startAncsService()
                val discoverableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                onRequestDiscoverable(discoverableIntent)
            }
        }
    }

    private fun isLocationServiceEnabled(): Boolean {
        val locationManager = getSystemService(LocationManager::class.java) ?: return true
        return locationManager.isLocationEnabled
    }

    private fun startAncsService() {
        val intent = Intent(this, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun startIosScan() {
        val intent = Intent(this, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_SCAN_IOS
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun connectToScannedDevice(address: String) {
        val intent = Intent(this, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_CONNECT_DEVICE
            putExtra(AncsBridgeService.EXTRA_DEVICE_ADDRESS, address)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun clearAllNotifications() {
        val intent = Intent(this, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_CLEAR_ALL_NOTIFICATIONS
        }
        startService(intent)
    }

    private fun stopAncsService() {
        val intent = Intent(this, AncsBridgeService::class.java).apply {
            action = AncsBridgeService.ACTION_STOP
        }
        startService(intent)
    }

    companion object {
        const val EXTRA_SETUP_URL = "wa_setup_url"
        const val EXTRA_SETUP_TOKEN = "wa_setup_token"
    }
}
