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
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.notification.WearNotificationHelper
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.ui.BridgeScreen
import com.pmwatch.iosbridge.ui.theme.BridgeTheme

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

    @SuppressLint("MissingPermission", "BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WearNotificationHelper.ensureChannels(this)
        val prefs = getSharedPreferences("ancs_bridge_prefs", MODE_PRIVATE)
        BridgeStateRepository.setWakeScreenOnAlert(prefs.getBoolean("wake_screen_on_alert", true))
        BridgeStateRepository.setSkipPreExistingOnConnect(prefs.getBoolean("skip_pre_existing_on_connect", true))
        BridgeStateRepository.setAutoStartOnBoot(prefs.getBoolean("auto_start_on_boot", true))
        refreshBatteryOptimizationState()

        setContent {
            val uiState by BridgeStateRepository.uiState.collectAsStateWithLifecycle()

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
                )
            }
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
}
