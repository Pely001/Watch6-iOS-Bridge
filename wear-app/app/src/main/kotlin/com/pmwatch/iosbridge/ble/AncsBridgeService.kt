package com.pmwatch.iosbridge.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pmwatch.iosbridge.ams.AmsConstants
import com.pmwatch.iosbridge.ams.AmsProtocol
import com.pmwatch.iosbridge.ancs.AncsConstants
import com.pmwatch.iosbridge.ancs.AncsDataSourceAssembler
import com.pmwatch.iosbridge.ancs.AncsDataSourceFrame
import com.pmwatch.iosbridge.ancs.AncsProtocol
import com.pmwatch.iosbridge.ancs.AppBrandCatalog
import com.pmwatch.iosbridge.ancs.IncomingUidDecision
import com.pmwatch.iosbridge.ancs.ProcessedUidStore
import com.pmwatch.iosbridge.health.HealthSyncManager
import com.pmwatch.iosbridge.model.AncsEventId
import com.pmwatch.iosbridge.model.AncsNotificationEvent
import com.pmwatch.iosbridge.model.AncsParsedNotification
import com.pmwatch.iosbridge.model.ConnectionStage
import com.pmwatch.iosbridge.model.ScannedIosDevice
import com.pmwatch.iosbridge.notification.WearNotificationHelper
import com.pmwatch.iosbridge.state.BridgeStateRepository
import java.nio.charset.StandardCharsets

/**
 * Persistent Wear OS foreground service that:
 * 1. Advertises ANCS service solicitation over BLE and automatically connects/reconnects to bonded iPhones.
 * 2. Hosts a minimal Device Information GATT server to capture connecting iOS peers.
 * 3. Subscribes to ANCS Data Source & Notification Source, filters pre-existing backlog when enabled,
 *    persists read UIDs across restarts, supports `PerformNotificationAction` (mark as read/dismiss),
 *    and stabilizes the BLE link with dynamic connection priority and short CPU wake locks.
 */
@SuppressLint("MissingPermission")
class AncsBridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val assembler = AncsDataSourceAssembler()
    private val gattQueue = GattOperationQueue(mainHandler) { msg, err ->
        logBridge(msg, err)
    }

    private lateinit var processedUidStore: ProcessedUidStore

    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var gattServer: BluetoothGattServer? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var activeDevice: BluetoothDevice? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null

    private var isRunning = false
    private var isAdvertising = false
    private var isScanning = false
    private var autoConnectScanMode = false
    private var isConnectingGatt = false
    private var ancsSubscribed = false
    private var amsSubscribed = false
    private var advertiseWithoutHidUuid = false
    private var advertiseWithoutScanResp = false
    private var originalAdapterName: String? = null
    private var receiversRegistered = false
    private var ancsRetryCount = 0
    private var discoveryRetryCount = 0
    private var negotiatedMtu = DEFAULT_MTU
    private var reconnectAttempt = 0
    private var preExistingFetchedThisSession = 0

    private val pendingEvents = object : LinkedHashMap<Int, AncsNotificationEvent>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, AncsNotificationEvent>?): Boolean {
            return size > MAX_TRACKED_UIDS
        }
    }
    private val activeDismissibleUids = LinkedHashMap<Int, Boolean>()
    private val activePositiveUids = LinkedHashMap<Int, Boolean>()
    private val appDisplayNameCache = LinkedHashMap<String, String>()
    private val pendingDebouncedUids = LinkedHashMap<Int, Runnable>()
    private val pendingAppNameNotifications = LinkedHashMap<String, MutableList<AncsParsedNotification>>()
    private val requestedAppIds = HashSet<String>()
    private val scanResultsMap = LinkedHashMap<String, ScannedIosDevice>()

    private val stopScanRunnable = Runnable { stopIosBleScan(timedOut = true) }
    private val connectWatchdogRunnable = Runnable { handleConnectTimeout() }
    private val relaxPriorityRunnable = Runnable {
        if (isRunning && BridgeStateRepository.uiState.value.stage == ConnectionStage.SUBSCRIBED) {
            runCatching {
                bluetoothGatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            mainHandler.post {
                isAdvertising = true
                logBridge("BLE Advertising ANCS ativo")
                if (activeDevice == null && !isScanning) {
                    BridgeStateRepository.updateStatus(
                        serviceRunning = true,
                        stage = ConnectionStage.ADVERTISING,
                        connectedDeviceName = null,
                        connectedDeviceAddress = null,
                    )
                    updateForegroundStatus("Aguardando conexão do iPhone")
                }
            }
        }

        override fun onStartFailure(errorCode: Int) {
            mainHandler.post {
                isAdvertising = false
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    if (!advertiseWithoutHidUuid) {
                        logBridge("Advertising excedeu 31B com HID UUID; tentando apenas ANCS Solicitation")
                        advertiseWithoutHidUuid = true
                        startBleAdvertising()
                        return@post
                    }
                    if (!advertiseWithoutScanResp) {
                        logBridge("Pacote ScanResponse excedeu 31B; tentando sem nome no scanResponse", isError = true)
                        advertiseWithoutScanResp = true
                        startBleAdvertising()
                        return@post
                    }
                }
                logBridge("Falha no BLE Advertising (código $errorCode)", isError = true)
                BridgeStateRepository.updateStatus(stage = ConnectionStage.ERROR)
            }
        }
    }

    private val bleScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            if (result == null) return
            mainHandler.post { handleScanResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            if (results.isNullOrEmpty()) return
            mainHandler.post { results.forEach { handleScanResult(it) } }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                isScanning = false
                autoConnectScanMode = false
                BridgeStateRepository.setScanning(false)
                if (activeDevice == null && isRunning) {
                    BridgeStateRepository.updateStatus(stage = ConnectionStage.ADVERTISING)
                }
                logBridge("Falha na busca BLE (código $errorCode)", isError = true)
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            if (device == null) return
            mainHandler.post {
                if (!isRunning) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        logBridge("iPhone conectado ao GATT Server: ${safeDeviceLabel(device)}")
                        connectToIosDevice(device, autoConnect = false)
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        logBridge("Peer desconectado do GATT Server: ${safeDeviceLabel(device)}")
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic?,
        ) {
            val server = gattServer ?: return
            val fullValue = when (characteristic?.uuid) {
                AncsConstants.MANUFACTURER_NAME_CHAR_UUID -> "PM-Watch".toByteArray(StandardCharsets.UTF_8)
                AncsConstants.MODEL_NUMBER_CHAR_UUID -> "Watch6-iOS-Bridge".toByteArray(StandardCharsets.UTF_8)
                else -> {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                    return
                }
            }
            val slice = if (offset >= fullValue.size) {
                ByteArray(0)
            } else {
                fullValue.copyOfRange(offset, fullValue.size)
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) {
                    gatt.close()
                    return@post
                }

                mainHandler.removeCallbacks(connectWatchdogRunnable)
                isConnectingGatt = false

                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val device = gatt.device
                    activeDevice = device
                    ancsRetryCount = 0
                    discoveryRetryCount = 0
                    reconnectAttempt = 0
                    preExistingFetchedThisSession = 0
                    negotiatedMtu = DEFAULT_MTU
                    clearPendingAncsRequests()
                    stopBleAdvertising()
                    stopIosBleScan(timedOut = false)
                    assembler.reset()
                    gattQueue.attachGatt(gatt)
                    acquireShortCpuWakeLock(4000L)

                    val label = safeDeviceLabel(device)
                    logBridge("GATT conectado a $label (bond=${bondStateLabel(device.bondState)})")
                    BridgeStateRepository.updateStatus(
                        serviceRunning = true,
                        stage = ConnectionStage.CONNECTING,
                        connectedDeviceName = safeDeviceName(device),
                        connectedDeviceAddress = device.address,
                    )
                    updateForegroundStatus("Conectado a $label")

                    when (device.bondState) {
                        BluetoothDevice.BOND_NONE -> {
                            BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
                            logBridge("Conectado! Confirme o pareamento no relógio e no iPhone")
                            mainHandler.postDelayed({
                                if (isRunning && bluetoothGatt === gatt && device.bondState == BluetoothDevice.BOND_NONE) {
                                    if (!device.createBond()) {
                                        negotiateMtuAndDiscover(gatt)
                                    }
                                }
                            }, PRE_BOND_DELAY_MS)
                        }

                        BluetoothDevice.BOND_BONDING -> {
                            BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
                            logBridge("Aguardando conclusão do pareamento BLE...")
                        }

                        else -> negotiateMtuAndDiscover(gatt)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    val disconnectedAddress = gatt.device?.address
                    logBridge(
                        "GATT desconectado (${disconnectedAddress ?: "?"}) status=$status state=$newState",
                        isError = status != BluetoothGatt.GATT_SUCCESS,
                    )
                    mainHandler.removeCallbacks(relaxPriorityRunnable)
                    closeClientGatt()
                    clearPendingAncsRequests()
                    pendingEvents.clear()
                    negotiatedMtu = DEFAULT_MTU
                    activeDevice = null

                    if (isRunning) {
                        BridgeStateRepository.updateStatus(
                            serviceRunning = true,
                            stage = ConnectionStage.ADVERTISING,
                            connectedDeviceName = null,
                            connectedDeviceAddress = null,
                        )
                        updateForegroundStatus("Reconectando • Aguardando iPhone")
                        startBleAdvertising()
                        scheduleReconnectToLastIos(disconnectedAddress)
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            gattQueue.onMtuChanged(mtu, status)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt || !isRunning) return@post

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    logBridge("Erro na descoberta de serviços GATT (status=$status)", isError = true)
                    return@post
                }

                val device = gatt.device
                val ancsService = gatt.getService(AncsConstants.ANCS_SERVICE_UUID)
                if (ancsService == null) {
                    handleMissingAncsService(gatt, device)
                    return@post
                }

                saveLastIosAddress(device.address)
                logBridge("Serviço ANCS encontrado em ${safeDeviceLabel(device)}")

                if (device.bondState == BluetoothDevice.BOND_BONDING) {
                    BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
                    logBridge("Aguardando conclusão do pareamento BLE...")
                    return@post
                }

                if (!ancsSubscribed) {
                    subscribeToAncsCharacteristics(gatt, device)
                } else {
                    subscribeToAmsCharacteristicsIfPresent(gatt)
                }
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            mainHandler.post {
                if (gatt !== bluetoothGatt || !isRunning) return@post
                logBridge("Serviços GATT alterados no iPhone; atualizando ANCS/AMS...")
                gatt.discoverServices()
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (gatt !== bluetoothGatt) return
            gattQueue.onDescriptorWrite(descriptor.uuid, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (gatt !== bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                logBridge("Erro ao escrever Control Point (status=$status)", isError = true)
            }
            gattQueue.onCharacteristicWrite(characteristic.uuid, status)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (gatt !== bluetoothGatt) return
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post { handleCharacteristicNotification(uuid, copy) }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (gatt !== bluetoothGatt) return
            val copy = characteristic.value?.copyOf() ?: return
            val uuid = characteristic.uuid
            mainHandler.post { handleCharacteristicNotification(uuid, copy) }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isRunning || intent == null) return
            when (intent.action) {
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> handleBondStateBroadcast(intent)
                BluetoothAdapter.ACTION_STATE_CHANGED -> handleAdapterStateBroadcast(intent)
                BluetoothDevice.ACTION_ACL_CONNECTED -> handleAclConnectedBroadcast(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        bluetoothManager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = bluetoothManager?.adapter
        processedUidStore = ProcessedUidStore(this)
        WearNotificationHelper.ensureChannels(this)
        loadAppDisplayNameCache()
        syncPreferencesToUiState()
        HealthSyncManager.restoreMonitoringInBackground(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                logBridge("Parando serviço ponte ANCS...")
                stopBridgeAndSelf()
                return START_NOT_STICKY
            }

            ACTION_DISMISS_NOTIFICATION -> {
                val uid = intent.getIntExtra(EXTRA_NOTIFICATION_UID, Int.MIN_VALUE)
                if (uid != Int.MIN_VALUE) {
                    handleSingleNotificationAction(uid, AncsConstants.ACTION_ID_NEGATIVE)
                }
                if (!isRunning) stopSelf()
                return if (isRunning) START_STICKY else START_NOT_STICKY
            }

            ACTION_ANSWER_CALL -> {
                val uid = intent.getIntExtra(EXTRA_NOTIFICATION_UID, Int.MIN_VALUE)
                if (uid != Int.MIN_VALUE) {
                    handleSingleNotificationAction(uid, AncsConstants.ACTION_ID_POSITIVE)
                }
                if (!isRunning) stopSelf()
                return if (isRunning) START_STICKY else START_NOT_STICKY
            }

            ACTION_CLEAR_ALL_NOTIFICATIONS -> {
                dismissAllNotifications()
                if (!isRunning) stopSelf()
                return if (isRunning) START_STICKY else START_NOT_STICKY
            }

            ACTION_MEDIA_COMMAND -> {
                val commandId = intent.getIntExtra(EXTRA_MEDIA_COMMAND_ID, -1)
                if (commandId >= 0) {
                    handleMediaCommand(commandId)
                }
                if (!isRunning) stopSelf()
                return if (isRunning) START_STICKY else START_NOT_STICKY
            }
        }

        promoteToForeground("Conectando ao iPhone...")

        if (!hasBlePermissions()) {
            logBridge("Permissões BLE ausentes; serviço encerrado", isError = true)
            BridgeStateRepository.updateStatus(serviceRunning = false, stage = ConnectionStage.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            logBridge("Bluetooth desativado no relógio", isError = true)
            BridgeStateRepository.updateStatus(serviceRunning = false, stage = ConnectionStage.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            isRunning = true
            advertiseWithoutHidUuid = false
            advertiseWithoutScanResp = false
            BridgeStateRepository.updateStatus(
                serviceRunning = true,
                stage = ConnectionStage.ADVERTISING,
                connectedDeviceName = null,
                connectedDeviceAddress = null,
            )
            registerBluetoothReceivers()
            startGattServer()
            startBleAdvertising()
            if (intent?.action != ACTION_SCAN_IOS && intent?.action != ACTION_CONNECT_DEVICE) {
                tryAutoConnectIos()
            }
        }

        when (intent?.action) {
            ACTION_SCAN_IOS -> startIosBleScan(autoConnectMatch = false)
            ACTION_CONNECT_DEVICE -> {
                val targetAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (!targetAddress.isNullOrBlank()) {
                    stopIosBleScan(timedOut = false)
                    val targetDevice = runCatching { adapter.getRemoteDevice(targetAddress) }.getOrNull()
                    if (targetDevice != null) {
                        connectToIosDevice(targetDevice, autoConnect = false, forceReconnect = true)
                    } else {
                        logBridge("Endereço BLE inválido: $targetAddress", isError = true)
                    }
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        cleanupAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(statusText: String) {
        val notification = WearNotificationHelper.buildForegroundNotification(this, statusText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, SERVICE_NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateForegroundStatus(statusText: String) {
        if (!isRunning) return
        val notification = WearNotificationHelper.buildForegroundNotification(this, statusText)
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager?.notify(SERVICE_NOTIFICATION_ID, notification)
    }

    private fun stopBridgeAndSelf() {
        cleanupAll()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupAll() {
        isRunning = false
        isConnectingGatt = false
        HealthSyncManager.stopHardwareStepObserver()
        mainHandler.removeCallbacksAndMessages(null)
        unregisterBluetoothReceivers()
        stopIosBleScan(timedOut = false)
        stopBleAdvertising()
        closeClientGatt()
        closeGattServer()
        releaseCpuWakeLock()
        originalAdapterName?.let { savedName ->
            runCatching { bluetoothAdapter?.setName(savedName) }
            originalAdapterName = null
        }
        clearPendingAncsRequests()
        pendingEvents.clear()
        activeDismissibleUids.clear()
        activePositiveUids.clear()
        WearNotificationHelper.stopCallRinging()
        BridgeStateRepository.setActiveIncomingCall(null)
        scanResultsMap.clear()
        negotiatedMtu = DEFAULT_MTU
        reconnectAttempt = 0
        preExistingFetchedThisSession = 0
        activeDevice = null
        BridgeStateRepository.updateDiscoveredDevices(emptyList())
        BridgeStateRepository.setScanning(false)
        BridgeStateRepository.updateStatus(
            serviceRunning = false,
            stage = ConnectionStage.STOPPED,
            connectedDeviceName = null,
            connectedDeviceAddress = null,
        )
    }

    private fun registerBluetoothReceivers() {
        if (receiversRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        ContextCompat.registerReceiver(this, bluetoothReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiversRegistered = true
    }

    private fun unregisterBluetoothReceivers() {
        if (!receiversRegistered) return
        runCatching { unregisterReceiver(bluetoothReceiver) }
        receiversRegistered = false
    }

    private fun startGattServer() {
        if (gattServer != null) return
        val manager = bluetoothManager ?: return
        val server = manager.openGattServer(this, gattServerCallback)
        if (server == null) {
            logBridge("Não foi possível abrir BluetoothGattServer", isError = true)
            return
        }

        val disService = BluetoothGattService(
            AncsConstants.DEVICE_INFO_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        ).apply {
            addCharacteristic(
                BluetoothGattCharacteristic(
                    AncsConstants.MANUFACTURER_NAME_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                ),
            )
            addCharacteristic(
                BluetoothGattCharacteristic(
                    AncsConstants.MODEL_NUMBER_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                ),
            )
        }

        server.addService(disService)
        gattServer = server
        logBridge("GATT Server Device Info iniciado")
    }

    private fun closeGattServer() {
        val server = gattServer ?: return
        runCatching { server.close() }
        gattServer = null
    }

    private fun startBleAdvertising() {
        if (!isRunning || isAdvertising) return
        val adapter = bluetoothAdapter ?: return
        val leAdvertiser = adapter.bluetoothLeAdvertiser
        if (leAdvertiser == null) {
            logBridge("BLE Advertising não suportado neste adaptador", isError = true)
            BridgeStateRepository.updateStatus(stage = ConnectionStage.ERROR)
            return
        }
        advertiser = leAdvertiser

        val currentName = runCatching { adapter.name }.getOrNull()
        if (currentName != null && currentName.toByteArray(StandardCharsets.UTF_8).size > MAX_ADVERTISE_NAME_BYTES) {
            if (originalAdapterName == null) {
                originalAdapterName = currentName
            }
            if (runCatching { adapter.setName(SHORT_ADVERTISE_NAME) }.getOrDefault(false)) {
                logBridge("Nome BLE ajustado para '$SHORT_ADVERTISE_NAME' (<=24B)")
            }
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        val primaryDataBuilder = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)

        if (!advertiseWithoutHidUuid) {
            primaryDataBuilder.addServiceUuid(ParcelUuid(AncsConstants.HID_SERVICE_UUID))
        }

        val ancsParcelUuid = ParcelUuid(AncsConstants.ANCS_SERVICE_UUID)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            primaryDataBuilder.addServiceSolicitationUuid(ancsParcelUuid)
        } else if (advertiseWithoutHidUuid) {
            primaryDataBuilder.addServiceUuid(ancsParcelUuid)
        }

        val scanResponseData = if (advertiseWithoutScanResp) {
            null
        } else {
            AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()
        }

        leAdvertiser.startAdvertising(settings, primaryDataBuilder.build(), scanResponseData, advertiseCallback)
    }

    private fun stopBleAdvertising() {
        if (!isAdvertising) return
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        isAdvertising = false
    }

    private fun startIosBleScan(autoConnectMatch: Boolean) {
        if (!isRunning || isScanning) return
        val adapter = bluetoothAdapter ?: return
        if (!hasScanPermissions()) {
            if (!autoConnectMatch) {
                logBridge("Permissões de Scan/Localização ausentes para buscar iPhone", isError = true)
            }
            return
        }
        val leScanner = adapter.bluetoothLeScanner ?: return
        scanner = leScanner
        autoConnectScanMode = autoConnectMatch

        scanResultsMap.clear()
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null)

        runCatching { adapter.bondedDevices }.getOrNull()?.forEach { bonded ->
            val name = safeDeviceName(bonded)
            val isAppleName = name != null && isAppleDeviceName(name)
            if (isAppleName || bonded.address == savedAddress) {
                scanResultsMap[bonded.address] = ScannedIosDevice(
                    address = bonded.address,
                    displayName = name ?: "iPhone Pareado",
                    rssi = 0,
                    isBonded = true,
                    isLikelyIphone = true,
                )
            }
        }
        if (!autoConnectMatch) {
            publishScanResults()
        }

        val scanMode = if (autoConnectMatch) {
            ScanSettings.SCAN_MODE_BALANCED
        } else {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        }
        val settings = ScanSettings.Builder().setScanMode(scanMode).build()

        isScanning = true
        if (!autoConnectMatch) {
            BridgeStateRepository.setScanning(true)
            if (activeDevice == null) {
                BridgeStateRepository.updateStatus(stage = ConnectionStage.SCANNING)
            }
            logBridge("Buscando iPhones próximos via BLE (desbloqueie o iPhone)...")
        } else {
            logBridge("Varredura automática em segundo plano procurando iPhone pareado...")
        }

        leScanner.startScan(null, settings, bleScanCallback)
        mainHandler.removeCallbacks(stopScanRunnable)
        val duration = if (autoConnectMatch) AUTO_SCAN_DURATION_MS else SCAN_DURATION_MS
        mainHandler.postDelayed(stopScanRunnable, duration)
    }

    private fun stopIosBleScan(timedOut: Boolean) {
        mainHandler.removeCallbacks(stopScanRunnable)
        if (!isScanning) return
        val wasAutoScan = autoConnectScanMode
        isScanning = false
        autoConnectScanMode = false
        runCatching { scanner?.stopScan(bleScanCallback) }
        BridgeStateRepository.setScanning(false)

        if (activeDevice == null && isRunning) {
            BridgeStateRepository.updateStatus(stage = ConnectionStage.ADVERTISING)
        }

        if (timedOut && !wasAutoScan) {
            if (scanResultsMap.isEmpty()) {
                logBridge(
                    "Nenhum iPhone detectado. Desbloqueie a tela do iPhone próximo ao relógio e verifique se o GPS do relógio está ativo.",
                    isError = true,
                )
            } else {
                logBridge("Busca finalizada: ${scanResultsMap.size} dispositivo(s) encontrado(s)")
            }
        } else if (timedOut && wasAutoScan && isRunning && bluetoothGatt == null) {
            // Fall back to passive autoConnect after silent scan timeout
            findSavedOrBondedIosDevice()?.let { device ->
                logBridge("Tentando reconexão passiva para ${safeDeviceLabel(device)}")
                connectToIosDevice(device, autoConnect = true)
            }
        }
    }

    private fun handleScanResult(result: ScanResult) {
        if (!isRunning || !isScanning) return
        if (!result.isConnectable) return

        val device = result.device ?: return
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null)

        val appleBytes = result.scanRecord?.getManufacturerSpecificData(AncsConstants.APPLE_COMPANY_ID)
        val rawName = safeDeviceName(device)
            ?: result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }

        val matchesAppleName = rawName != null && isAppleDeviceName(rawName)
        val firstContinuityType = appleBytes?.firstOrNull()?.toInt()?.and(0xFF)
        val excludedAccessory = firstContinuityType == 0x02 ||
            firstContinuityType == 0x07 ||
            firstContinuityType == 0x12
        val matchesApplePacket = appleBytes != null && result.rssi >= MIN_APPLE_RSSI && !excludedAccessory

        if (!matchesAppleName && !matchesApplePacket && device.address != savedAddress) return

        if (autoConnectScanMode) {
            val isKnownTarget = device.address == savedAddress ||
                (device.bondState == BluetoothDevice.BOND_BONDED && (matchesAppleName || firstContinuityType == 0x10))
            if (isKnownTarget) {
                logBridge("iPhone pareado detectado (${safeDeviceLabel(device)}); conectando automaticamente...")
                stopIosBleScan(timedOut = false)
                connectToIosDevice(device, autoConnect = false)
            }
            return
        }

        val isLikelyIphone = rawName?.contains("iphone", ignoreCase = true) == true ||
            firstContinuityType == 0x10
        val displayName = rawName
            ?: if (isLikelyIphone) "iPhone Próximo (Apple BLE)" else "Dispositivo Apple BLE"

        scanResultsMap[device.address] = ScannedIosDevice(
            address = device.address,
            displayName = displayName,
            rssi = result.rssi,
            isBonded = device.bondState == BluetoothDevice.BOND_BONDED,
            isLikelyIphone = isLikelyIphone,
        )
        publishScanResults()
    }

    private fun publishScanResults() {
        val sorted = scanResultsMap.values.sortedWith(
            compareByDescending<ScannedIosDevice> { it.isBonded }
                .thenByDescending { it.isLikelyIphone }
                .thenByDescending { it.rssi },
        )
        BridgeStateRepository.updateDiscoveredDevices(sorted)
    }

    private fun isAppleDeviceName(name: String): Boolean {
        return name.contains("iphone", ignoreCase = true) ||
            name.contains("ipad", ignoreCase = true) ||
            name.contains("apple", ignoreCase = true)
    }

    private fun tryAutoConnectIos() {
        if (!isRunning) return
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null)

        // 1. If OS already holds an active GATT connection to our iPhone, attach immediately
        val connectedGattDevices = runCatching {
            bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT)
        }.getOrNull().orEmpty()

        val alreadyConnected = connectedGattDevices.firstOrNull { dev ->
            dev.address == savedAddress ||
                (dev.bondState == BluetoothDevice.BOND_BONDED &&
                    safeDeviceName(dev)?.let { isAppleDeviceName(it) } == true)
        }
        if (alreadyConnected != null) {
            logBridge("iPhone já conectado ao Bluetooth do sistema: ${safeDeviceLabel(alreadyConnected)}")
            connectToIosDevice(alreadyConnected, autoConnect = false)
            return
        }

        // 2. Otherwise try active direct connect to saved/bonded iPhone (guarded by 12s watchdog)
        val target = findSavedOrBondedIosDevice() ?: return
        logBridge("Conexão automática iniciada para ${safeDeviceLabel(target)}")
        connectToIosDevice(target, autoConnect = false)
    }

    private fun findSavedOrBondedIosDevice(): BluetoothDevice? {
        val adapter = bluetoothAdapter ?: return null
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null)
        if (!savedAddress.isNullOrBlank()) {
            val savedDev = runCatching { adapter.getRemoteDevice(savedAddress) }.getOrNull()
            if (savedDev != null && savedDev.bondState == BluetoothDevice.BOND_BONDED) {
                return savedDev
            }
        }
        return runCatching { adapter.bondedDevices }.getOrNull()?.firstOrNull { dev ->
            dev.bondState == BluetoothDevice.BOND_BONDED &&
                safeDeviceName(dev)?.let { isAppleDeviceName(it) } == true
        }
    }

    private fun scheduleReconnectToLastIos(fallbackAddress: String?) {
        val targetAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, fallbackAddress) ?: return
        val adapter = bluetoothAdapter ?: return
        val device = runCatching { adapter.getRemoteDevice(targetAddress) }.getOrNull() ?: return
        if (device.bondState != BluetoothDevice.BOND_BONDED) return

        val attempt = reconnectAttempt++
        val delayMs = when (attempt) {
            0 -> RECONNECT_FAST_DELAY_MS
            1 -> RECONNECT_MEDIUM_DELAY_MS
            else -> RECONNECT_PASSIVE_DELAY_MS
        }

        mainHandler.postDelayed({
            if (!isRunning || bluetoothGatt != null) return@postDelayed
            if (attempt < 2) {
                logBridge("Reconexão ativa (${attempt + 1}) para ${safeDeviceLabel(device)}")
                connectToIosDevice(device, autoConnect = false)
            } else {
                startIosBleScan(autoConnectMatch = true)
            }
        }, delayMs)
    }

    private fun connectToIosDevice(
        device: BluetoothDevice,
        autoConnect: Boolean,
        forceReconnect: Boolean = false,
    ) {
        if (!isRunning) return
        stopIosBleScan(timedOut = false)

        val currentGatt = bluetoothGatt
        if (currentGatt != null) {
            val sameDevice = currentGatt.device?.address == device.address
            val stage = BridgeStateRepository.uiState.value.stage
            if (!forceReconnect && sameDevice &&
                (stage == ConnectionStage.SUBSCRIBED ||
                    stage == ConnectionStage.BONDING ||
                    stage == ConnectionStage.CONNECTING ||
                    isConnectingGatt)
            ) {
                return
            }
            closeClientGatt()
        }

        mainHandler.removeCallbacks(connectWatchdogRunnable)
        activeDevice = device
        isConnectingGatt = true
        BridgeStateRepository.updateStatus(
            serviceRunning = true,
            stage = ConnectionStage.CONNECTING,
            connectedDeviceName = safeDeviceName(device),
            connectedDeviceAddress = device.address,
        )
        logBridge("Abrindo GATT Client para ${safeDeviceLabel(device)} (auto=$autoConnect)")
        bluetoothGatt = device.connectGatt(this, autoConnect, gattClientCallback, BluetoothDevice.TRANSPORT_LE)

        if (!autoConnect) {
            mainHandler.postDelayed(connectWatchdogRunnable, CONNECT_TIMEOUT_MS)
        }
    }

    private fun handleConnectTimeout() {
        if (!isRunning || !isConnectingGatt) return
        val stage = BridgeStateRepository.uiState.value.stage
        if (stage == ConnectionStage.SUBSCRIBED || stage == ConnectionStage.BONDING) return

        val addr = bluetoothGatt?.device?.address ?: activeDevice?.address
        logBridge("Conexão direta demorou (>12s); renovando busca automática")
        closeClientGatt()
        activeDevice = null
        BridgeStateRepository.updateStatus(
            serviceRunning = true,
            stage = ConnectionStage.ADVERTISING,
            connectedDeviceName = null,
            connectedDeviceAddress = null,
        )
        startBleAdvertising()
        if (hasScanPermissions()) {
            startIosBleScan(autoConnectMatch = true)
        } else {
            scheduleReconnectToLastIos(addr)
        }
    }

    private fun negotiateMtuAndDiscover(gatt: BluetoothGatt) {
        gattQueue.enqueue(
            GattOperationQueue.Operation.RequestMtu(PREFERRED_MTU) { mtu, mtuStatus ->
                if (mtuStatus == BluetoothGatt.GATT_SUCCESS && mtu > DEFAULT_MTU) {
                    negotiatedMtu = mtu
                }
                logBridge("MTU negociado: $mtu (status=$mtuStatus)")
                mainHandler.post {
                    if (bluetoothGatt === gatt && isRunning) {
                        if (!gatt.discoverServices()) {
                            logBridge("discoverServices() retornou false", isError = true)
                        }
                    }
                }
            },
        )
    }

    private fun refreshGattCache(gatt: BluetoothGatt) {
        runCatching {
            val refreshMethod = gatt.javaClass.getMethod("refresh")
            refreshMethod.invoke(gatt)
        }
    }

    private fun closeClientGatt() {
        mainHandler.removeCallbacks(connectWatchdogRunnable)
        isConnectingGatt = false
        ancsSubscribed = false
        amsSubscribed = false
        BridgeStateRepository.setMediaServiceAvailable(false)
        gattQueue.attachGatt(null)
        assembler.reset()
        val gatt = bluetoothGatt ?: return
        bluetoothGatt = null
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    private fun handleMissingAncsService(gatt: BluetoothGatt, device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_NONE) {
            logBridge("ANCS oculto antes do pareamento; iniciando createBond()")
            BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
            device.createBond()
            return
        }

        if (discoveryRetryCount < MAX_DISCOVERY_RETRIES) {
            discoveryRetryCount++
            logBridge("Serviço ANCS ainda ausente; atualizando cache GATT ($discoveryRetryCount/$MAX_DISCOVERY_RETRIES)")
            refreshGattCache(gatt)
            mainHandler.postDelayed({
                if (isRunning && bluetoothGatt === gatt) {
                    gatt.discoverServices()
                }
            }, RETRY_DELAY_MS)
        } else {
            logBridge(
                "ANCS não encontrado. No iPhone, ative 'Compartilhar Notificações do Sistema' em Ajustes > Bluetooth.",
                isError = true,
            )
        }
    }

    private fun subscribeToAncsCharacteristics(gatt: BluetoothGatt, device: BluetoothDevice) {
        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
        acquireShortCpuWakeLock(4000L)

        // Apple ANCS spec recommends subscribing to Data Source BEFORE Notification Source
        gattQueue.enqueue(
            GattOperationQueue.Operation.EnableNotification(
                serviceUuid = AncsConstants.ANCS_SERVICE_UUID,
                characteristicUuid = AncsConstants.DATA_SOURCE_UUID,
            ) { status ->
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    logBridge("Data Source inscrito")
                } else {
                    handleSubscriptionFailure(device, "Data Source", status)
                }
            },
        )

        gattQueue.enqueue(
            GattOperationQueue.Operation.EnableNotification(
                serviceUuid = AncsConstants.ANCS_SERVICE_UUID,
                characteristicUuid = AncsConstants.NOTIFICATION_SOURCE_UUID,
            ) { status ->
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    ancsRetryCount = 0
                    ancsSubscribed = true
                    val label = safeDeviceLabel(device)
                    logBridge("Notification Source inscrito! Ponte ANCS ativa.")
                    BridgeStateRepository.updateStatus(
                        serviceRunning = true,
                        stage = ConnectionStage.SUBSCRIBED,
                        connectedDeviceName = safeDeviceName(device),
                        connectedDeviceAddress = device.address,
                    )
                    updateForegroundStatus("Conectado • $label")
                    subscribeToAmsCharacteristicsIfPresent(gatt)
                    mainHandler.removeCallbacks(relaxPriorityRunnable)
                    mainHandler.postDelayed(relaxPriorityRunnable, RELAX_PRIORITY_DELAY_MS)
                } else {
                    handleSubscriptionFailure(device, "Notification Source", status)
                }
            },
        )
    }

    private fun subscribeToAmsCharacteristicsIfPresent(gatt: BluetoothGatt) {
        val amsService = gatt.getService(AmsConstants.AMS_SERVICE_UUID)
        if (amsService == null) {
            amsSubscribed = false
            BridgeStateRepository.setMediaServiceAvailable(false)
            return
        }
        if (amsSubscribed) return

        amsSubscribed = true
        BridgeStateRepository.setMediaServiceAvailable(true)

        gattQueue.enqueue(
            GattOperationQueue.Operation.EnableNotification(
                serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                characteristicUuid = AmsConstants.ENTITY_UPDATE_UUID,
            ) { status ->
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    logBridge("Apple Media Service (AMS) inscrito! Controle offline ativo.")
                    gattQueue.enqueue(
                        GattOperationQueue.Operation.WriteCharacteristic(
                            serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                            characteristicUuid = AmsConstants.ENTITY_UPDATE_UUID,
                            payload = AmsProtocol.buildSubscribePlayerCommand(),
                        ),
                    )
                    gattQueue.enqueue(
                        GattOperationQueue.Operation.WriteCharacteristic(
                            serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                            characteristicUuid = AmsConstants.ENTITY_UPDATE_UUID,
                            payload = AmsProtocol.buildSubscribeTrackCommand(),
                        ),
                    )
                    gattQueue.enqueue(
                        GattOperationQueue.Operation.WriteCharacteristic(
                            serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                            characteristicUuid = AmsConstants.ENTITY_UPDATE_UUID,
                            payload = AmsProtocol.buildSubscribeQueueCommand(),
                        ),
                    )
                } else {
                    amsSubscribed = false
                    logBridge("Falha ao inscrever AMS Entity Update (status=$status)", isError = true)
                }
            },
        )

        gattQueue.enqueue(
            GattOperationQueue.Operation.EnableNotification(
                serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                characteristicUuid = AmsConstants.REMOTE_COMMAND_UUID,
            ) { status ->
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    logBridge("Falha ao inscrever AMS Remote Command (status=$status)", isError = true)
                }
            },
        )
    }

    private fun handleAmsEntityUpdate(bytes: ByteArray) {
        val update = AmsProtocol.parseEntityUpdate(bytes) ?: return
        BridgeStateRepository.applyMediaEntityUpdate(update)
    }

    private fun handleAmsRemoteCommandUpdate(bytes: ByteArray) {
        val commands = AmsProtocol.parseSupportedCommands(bytes)
        BridgeStateRepository.updateMediaSupportedCommands(commands)
    }

    private fun handleMediaCommand(commandId: Int) {
        val gatt = bluetoothGatt
        if (!isRunning || gatt == null) {
            logBridge("Player: iPhone não conectado via Bluetooth", isError = true)
            return
        }
        if (!amsSubscribed) {
            if (gatt.getService(AmsConstants.AMS_SERVICE_UUID) != null) {
                subscribeToAmsCharacteristicsIfPresent(gatt)
            } else {
                logBridge("AMS ainda não publicado pelo iPhone; atualizando serviços...")
                gatt.discoverServices()
                return
            }
        }
        gattQueue.enqueue(
            GattOperationQueue.Operation.WriteCharacteristic(
                serviceUuid = AmsConstants.AMS_SERVICE_UUID,
                characteristicUuid = AmsConstants.REMOTE_COMMAND_UUID,
                payload = AmsProtocol.buildRemoteCommand(commandId),
            ),
        )
    }

    private fun handleSubscriptionFailure(device: BluetoothDevice, sourceName: String, status: Int) {
        logBridge("Falha ao inscrever $sourceName (status=$status)", isError = true)
        if (device.bondState == BluetoothDevice.BOND_NONE) {
            BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
            logBridge("Solicitando pareamento BLE (createBond)...")
            device.createBond()
            return
        }

        if (ancsRetryCount < MAX_SUBSCRIPTION_RETRIES) {
            ancsRetryCount++
            logBridge("Reagendando inscrição ANCS ($ancsRetryCount/$MAX_SUBSCRIPTION_RETRIES)...")
            mainHandler.postDelayed({
                val gatt = bluetoothGatt
                if (isRunning && gatt != null && gatt.device?.address == device.address) {
                    subscribeToAncsCharacteristics(gatt, device)
                }
            }, RETRY_DELAY_MS)
        } else {
            BridgeStateRepository.updateStatus(stage = ConnectionStage.ERROR)
            logBridge(
                "iOS recusou criptografia ANCS. Remova o relógio no iPhone e pareie novamente.",
                isError = true,
            )
        }
    }

    private fun handleCharacteristicNotification(uuid: java.util.UUID, bytes: ByteArray) {
        if (!isRunning) return
        acquireShortCpuWakeLock(TRANSACTION_WAKELOCK_MS)
        when (uuid) {
            AncsConstants.NOTIFICATION_SOURCE_UUID -> handleNotificationSourcePacket(bytes)
            AncsConstants.DATA_SOURCE_UUID -> handleDataSourceChunk(bytes)
            AmsConstants.ENTITY_UPDATE_UUID -> handleAmsEntityUpdate(bytes)
            AmsConstants.REMOTE_COMMAND_UUID -> handleAmsRemoteCommandUpdate(bytes)
        }
    }

    private fun handleNotificationSourcePacket(bytes: ByteArray) {
        val event = AncsProtocol.parseNotificationSource(bytes)
        if (event == null) {
            logBridge("Pacote Notification Source inválido (${bytes.size}B)", isError = true)
            return
        }

        val decision = processedUidStore.evaluateIncomingEvent(
            event = event,
            skipPreExistingOnConnect = shouldSkipPreExisting(),
            preExistingFetchedThisSession = preExistingFetchedThisSession,
            maxPreExistingBurst = MAX_PRE_EXISTING_BURST,
        )
        Log.d(
            TAG,
            "ANCS uid=${event.notificationUid} evt=${event.eventId} flags=0x${event.eventFlags.toString(16)} cat=${event.categoryId} decision=$decision",
        )

        when (decision) {
            IncomingUidDecision.REMOVE -> {
                pendingDebouncedUids.remove(event.notificationUid)?.let { mainHandler.removeCallbacks(it) }
                pendingEvents.remove(event.notificationUid)
                activeDismissibleUids.remove(event.notificationUid)
                activePositiveUids.remove(event.notificationUid)
                BridgeStateRepository.removeRecentNotification(event.notificationUid)
                WearNotificationHelper.cancelIosNotification(this, event.notificationUid)
                return
            }

            IncomingUidDecision.SKIP_PRE_EXISTING,
            IncomingUidDecision.SKIP_DUPLICATE_PRE_EXISTING,
            IncomingUidDecision.SKIP_BURST_LIMIT,
            -> return

            IncomingUidDecision.FETCH_PRE_EXISTING -> {
                preExistingFetchedThisSession++
            }

            IncomingUidDecision.FETCH_LIVE_AFTER_UID_RESET -> {
                preExistingFetchedThisSession = 0
                logBridge("Histórico de notificações renovado para nova sessão do iPhone")
            }

            IncomingUidDecision.FETCH_LIVE -> Unit
        }

        pendingEvents[event.notificationUid] = event
        pendingDebouncedUids.remove(event.notificationUid)?.let { mainHandler.removeCallbacks(it) }

        val fetchRunnable = Runnable {
            pendingDebouncedUids.remove(event.notificationUid)
            if (!isRunning || bluetoothGatt == null) return@Runnable
            acquireShortCpuWakeLock(TRANSACTION_WAKELOCK_MS)
            val command = AncsProtocol.buildGetNotificationAttributesCommand(event.notificationUid)
            gattQueue.enqueue(
                GattOperationQueue.Operation.ControlPointTransaction(
                    serviceUuid = AncsConstants.ANCS_SERVICE_UUID,
                    characteristicUuid = AncsConstants.CONTROL_POINT_UUID,
                    payload = command,
                    labelText = "getNotifAttrs(uid=${event.notificationUid})",
                    onTimeout = { assembler.reset() },
                ),
            )
        }
        pendingDebouncedUids[event.notificationUid] = fetchRunnable
        val delayMs = if (event.categoryId == AncsConstants.CATEGORY_INCOMING_CALL) 0L else DEBOUNCE_UID_MS
        mainHandler.postDelayed(fetchRunnable, delayMs)
    }

    private fun handleDataSourceChunk(bytes: ByteArray) {
        val frames = assembler.appendChunkToFrames(bytes)
        if (frames.isEmpty()) return

        for (frame in frames) {
            gattQueue.onControlPointResponseReceived()
            when (frame) {
                is AncsDataSourceFrame.NotificationAttributes -> handleParsedNotificationFrame(frame.notification)
                is AncsDataSourceFrame.AppAttributes -> handleAppAttributesFrame(frame.appIdentifier, frame.displayName)
            }
        }
    }

    private fun handleParsedNotificationFrame(parsed: AncsParsedNotification) {
        val event = pendingEvents.remove(parsed.notificationUid)
        val enriched = parsed.copy(
            categoryId = event?.categoryId ?: parsed.categoryId,
            isSilent = event?.isSilent ?: false,
            isPreExisting = event?.isPreExisting ?: false,
            hasPositiveAction = event?.hasPositiveAction ?: false,
            hasNegativeAction = event?.hasNegativeAction ?: false,
        )

        val appId = enriched.appIdentifier.trim()
        val cachedName = appDisplayNameCache[appId]
        if (appId.isEmpty() || AppBrandCatalog.hasStaticName(appId) || !cachedName.isNullOrBlank()) {
            deliverNotification(enriched, cachedName)
            return
        }

        val command = AncsProtocol.buildGetAppAttributesCommand(appId)
        if (command.size > (negotiatedMtu - 3)) {
            deliverNotification(enriched, null)
            return
        }

        pendingAppNameNotifications.getOrPut(appId) { mutableListOf() }.add(enriched)
        if (requestedAppIds.add(appId)) {
            gattQueue.enqueue(
                GattOperationQueue.Operation.ControlPointTransaction(
                    serviceUuid = AncsConstants.ANCS_SERVICE_UUID,
                    characteristicUuid = AncsConstants.CONTROL_POINT_UUID,
                    payload = command,
                    labelText = "getAppAttrs($appId)",
                    onTimeout = {
                        assembler.reset()
                        flushPendingAppNotifications(appId, null)
                    },
                ),
            )
        }
    }

    private fun handleAppAttributesFrame(appId: String, displayName: String) {
        val cleanName = displayName.trim()
        if (appId.isNotBlank() && cleanName.isNotBlank()) {
            appDisplayNameCache[appId] = cleanName
            getSharedPreferences(APP_NAMES_PREFS, MODE_PRIVATE)
                .edit()
                .putString(appId, cleanName)
                .apply()
        }
        flushPendingAppNotifications(appId, cleanName.takeIf { it.isNotEmpty() })
    }

    private fun flushPendingAppNotifications(appId: String, dynamicName: String?) {
        val queued = pendingAppNameNotifications.remove(appId) ?: return
        for (item in queued) {
            deliverNotification(item, dynamicName)
        }
    }

    private fun deliverNotification(item: AncsParsedNotification, dynamicName: String?) {
        val brand = AppBrandCatalog.resolve(item.appIdentifier, dynamicName)
        val finalNotification = item.copy(appDisplayName = brand.displayName)
        val summary = finalNotification.message.ifBlank { finalNotification.subtitle }.ifBlank { "(sem corpo)" }

        if (activeDismissibleUids.size >= 128) {
            activeDismissibleUids.keys.firstOrNull()?.let { activeDismissibleUids.remove(it) }
        }
        activeDismissibleUids[finalNotification.notificationUid] = finalNotification.hasNegativeAction
        if (activePositiveUids.size >= 128) {
            activePositiveUids.keys.firstOrNull()?.let { activePositiveUids.remove(it) }
        }
        activePositiveUids[finalNotification.notificationUid] = finalNotification.hasPositiveAction

        BridgeStateRepository.recordReceivedNotification(
            uid = finalNotification.notificationUid,
            appIdentifier = finalNotification.appIdentifier,
            brand = brand,
            title = finalNotification.title,
            subtitle = finalNotification.subtitle,
            message = summary,
            supportsDismiss = finalNotification.hasNegativeAction,
        )
        if (finalNotification.categoryId == AncsConstants.CATEGORY_INCOMING_CALL) {
            logBridge(
                "Chamada ANCS: app=${finalNotification.appIdentifier} title='${finalNotification.title}' sub='${finalNotification.subtitle}' msg='${finalNotification.message}'",
            )
        } else {
            logBridge("[${brand.displayName}] ${finalNotification.title}: $summary")
        }
        WearNotificationHelper.postIosNotification(this, finalNotification)
    }

    private fun handleSingleNotificationAction(uid: Int, actionId: Int) {
        processedUidStore.markProcessed(uid)
        BridgeStateRepository.removeRecentNotification(uid)
        WearNotificationHelper.cancelIosNotification(this, uid)
        val supportsNegative = activeDismissibleUids.remove(uid) ?: true
        val supportsPositive = activePositiveUids.remove(uid) ?: false
        val supported = if (actionId == AncsConstants.ACTION_ID_POSITIVE) supportsPositive else supportsNegative

        if (isRunning &&
            bluetoothGatt != null &&
            BridgeStateRepository.uiState.value.stage == ConnectionStage.SUBSCRIBED &&
            supported
        ) {
            enqueuePerformAction(uid, actionId)
            if (actionId == AncsConstants.ACTION_ID_POSITIVE) {
                logBridge("Ação positiva (Atender) enviada ao iPhone para UID $uid")
            } else {
                logBridge("Notificação/chamada $uid dispensada no iPhone")
            }
        }
    }

    private fun dismissAllNotifications() {
        val recentSnapshot = BridgeStateRepository.uiState.value.recentNotifications
        val allMap = LinkedHashMap<Int, Boolean>()
        activeDismissibleUids.forEach { (uid, canNegative) -> allMap[uid] = canNegative }
        recentSnapshot.forEach { item ->
            allMap.putIfAbsent(item.uid, item.supportsDismiss)
        }

        if (allMap.isEmpty()) return

        processedUidStore.markAllProcessed(allMap.keys)
        allMap.keys.forEach { uid -> WearNotificationHelper.cancelIosNotification(this, uid) }
        BridgeStateRepository.clearRecentNotifications()
        activeDismissibleUids.clear()
        activePositiveUids.clear()

        if (isRunning &&
            bluetoothGatt != null &&
            BridgeStateRepository.uiState.value.stage == ConnectionStage.SUBSCRIBED
        ) {
            allMap.entries
                .filter { it.value }
                .take(MAX_BATCH_DISMISS)
                .forEach { (uid, _) -> enqueuePerformAction(uid, AncsConstants.ACTION_ID_NEGATIVE) }
        }
        logBridge("${allMap.size} notificação(ões) marcada(s) como lida(s)")
    }

    private fun enqueuePerformAction(uid: Int, actionId: Int) {
        val payload = AncsProtocol.buildPerformNotificationActionCommand(
            notificationUid = uid,
            actionId = actionId,
        )
        gattQueue.enqueue(
            GattOperationQueue.Operation.WriteCharacteristic(
                serviceUuid = AncsConstants.ANCS_SERVICE_UUID,
                characteristicUuid = AncsConstants.CONTROL_POINT_UUID,
                payload = payload,
            ),
        )
    }

    private fun clearPendingAncsRequests() {
        pendingDebouncedUids.values.forEach { mainHandler.removeCallbacks(it) }
        pendingDebouncedUids.clear()
        pendingAppNameNotifications.clear()
        requestedAppIds.clear()
    }

    private fun loadAppDisplayNameCache() {
        val all = getSharedPreferences(APP_NAMES_PREFS, MODE_PRIVATE).all
        for ((key, value) in all) {
            if (value is String && value.isNotBlank()) {
                appDisplayNameCache[key] = value
            }
        }
    }

    private fun shouldSkipPreExisting(): Boolean {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_SKIP_PRE_EXISTING, true)
    }

    private fun syncPreferencesToUiState() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        BridgeStateRepository.setWakeScreenOnAlert(prefs.getBoolean(KEY_WAKE_SCREEN, true))
        BridgeStateRepository.setSkipPreExistingOnConnect(prefs.getBoolean(KEY_SKIP_PRE_EXISTING, true))
        BridgeStateRepository.setAutoStartOnBoot(prefs.getBoolean(KEY_AUTO_START_ON_BOOT, true))
    }

    private fun handleAclConnectedBroadcast(intent: Intent) {
        val device = extractBluetoothDevice(intent) ?: return
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null)
        val isKnownIos = device.address == savedAddress ||
            (device.bondState == BluetoothDevice.BOND_BONDED &&
                safeDeviceName(device)?.let { isAppleDeviceName(it) } == true)
        if (!isKnownIos) return

        val stage = BridgeStateRepository.uiState.value.stage
        if (stage == ConnectionStage.SUBSCRIBED || stage == ConnectionStage.BONDING) return

        logBridge("Bluetooth ACL detectou ${safeDeviceLabel(device)}; conectando ANCS...")
        mainHandler.postDelayed({
            if (isRunning && BridgeStateRepository.uiState.value.stage != ConnectionStage.SUBSCRIBED) {
                connectToIosDevice(device, autoConnect = false)
            }
        }, ACL_CONNECT_SETTLE_MS)
    }

    private fun handleBondStateBroadcast(intent: Intent) {
        val device = extractBluetoothDevice(intent) ?: return
        val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
        val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)

        val currentGatt = bluetoothGatt
        val currentAddr = currentGatt?.device?.address ?: activeDevice?.address
        val isSubscribedToOther = currentGatt != null &&
            BridgeStateRepository.uiState.value.stage == ConnectionStage.SUBSCRIBED &&
            currentGatt.device?.address != device.address

        if (isSubscribedToOther) return
        if (bondState != BluetoothDevice.BOND_BONDED && currentAddr != null && device.address != currentAddr) {
            return
        }

        when (bondState) {
            BluetoothDevice.BOND_BONDING -> {
                BridgeStateRepository.updateStatus(stage = ConnectionStage.BONDING)
                logBridge("Pareando com ${safeDeviceLabel(device)}...")
            }

            BluetoothDevice.BOND_BONDED -> {
                logBridge("Pareamento concluído com ${safeDeviceLabel(device)}")
                saveLastIosAddress(device.address)
                ancsRetryCount = 0
                discoveryRetryCount = 0
                mainHandler.postDelayed({
                    if (!isRunning) return@postDelayed
                    val gatt = bluetoothGatt
                    if (gatt != null && gatt.device?.address == device.address) {
                        refreshGattCache(gatt)
                        negotiateMtuAndDiscover(gatt)
                    } else if (gatt == null) {
                        connectToIosDevice(device, autoConnect = false)
                    }
                }, BOND_SETTLE_DELAY_MS)
            }

            BluetoothDevice.BOND_NONE -> {
                if (prevState == BluetoothDevice.BOND_BONDING) {
                    logBridge("Pareamento cancelado ou falhou", isError = true)
                    BridgeStateRepository.updateStatus(stage = ConnectionStage.ADVERTISING)
                }
            }
        }
    }

    private fun handleAdapterStateBroadcast(intent: Intent) {
        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                logBridge("Bluetooth desligado", isError = true)
                stopIosBleScan(timedOut = false)
                stopBleAdvertising()
                closeClientGatt()
                closeGattServer()
                BridgeStateRepository.updateStatus(
                    stage = ConnectionStage.ERROR,
                    connectedDeviceName = null,
                    connectedDeviceAddress = null,
                )
            }

            BluetoothAdapter.STATE_ON -> {
                logBridge("Bluetooth religado; reiniciando ponte ANCS")
                if (isRunning) {
                    startGattServer()
                    startBleAdvertising()
                    tryAutoConnectIos()
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireShortCpuWakeLock(durationMs: Long) {
        runCatching {
            val lock = cpuWakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iosbridge:ble_tx")
                ?.apply { setReferenceCounted(false) }
                ?.also { cpuWakeLock = it }
            lock?.acquire(durationMs)
        }
    }

    private fun releaseCpuWakeLock() {
        runCatching {
            if (cpuWakeLock?.isHeld == true) {
                cpuWakeLock?.release()
            }
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun saveLastIosAddress(address: String?) {
        if (address.isNullOrBlank()) return
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_IOS_ADDRESS, address)
            .apply()
    }

    private fun hasBlePermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            listOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
            )
        }
        return required.all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasScanPermissions(): Boolean {
        val required = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.BLUETOOTH)
                add(Manifest.permission.BLUETOOTH_ADMIN)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? =
        runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun safeDeviceLabel(device: BluetoothDevice): String =
        safeDeviceName(device)?.let { "$it (${device.address})" } ?: device.address

    private fun bondStateLabel(state: Int): String = when (state) {
        BluetoothDevice.BOND_BONDED -> "BONDED"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        else -> "NONE"
    }

    private fun logBridge(message: String, isError: Boolean = false) {
        if (isError) {
            Log.e(TAG, message)
        } else {
            Log.d(TAG, message)
        }
        BridgeStateRepository.log(message, isError = isError)
    }

    companion object {
        const val ACTION_START = "com.pmwatch.iosbridge.action.START"
        const val ACTION_STOP = "com.pmwatch.iosbridge.action.STOP"
        const val ACTION_SCAN_IOS = "com.pmwatch.iosbridge.action.SCAN_IOS"
        const val ACTION_CONNECT_DEVICE = "com.pmwatch.iosbridge.action.CONNECT_DEVICE"
        const val ACTION_DISMISS_NOTIFICATION = "com.pmwatch.iosbridge.action.DISMISS_NOTIFICATION"
        const val ACTION_ANSWER_CALL = "com.pmwatch.iosbridge.action.ANSWER_CALL"
        const val ACTION_CLEAR_ALL_NOTIFICATIONS = "com.pmwatch.iosbridge.action.CLEAR_ALL_NOTIFICATIONS"
        const val ACTION_MEDIA_COMMAND = "com.pmwatch.iosbridge.action.MEDIA_COMMAND"
        const val EXTRA_DEVICE_ADDRESS = "extra_device_address"
        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"
        const val EXTRA_MEDIA_COMMAND_ID = "extra_media_command_id"

        fun sendMediaCommand(context: Context, commandId: Int) {
            val intent = Intent(context, AncsBridgeService::class.java).apply {
                action = ACTION_MEDIA_COMMAND
                putExtra(EXTRA_MEDIA_COMMAND_ID, commandId)
            }
            runCatching { context.startService(intent) }
        }

        private const val TAG = "AncsBridgeService"
        private const val SERVICE_NOTIFICATION_ID = 1001
        private const val DEFAULT_MTU = 23
        private const val PREFERRED_MTU = 185
        private const val DEBOUNCE_UID_MS = 120L
        private const val PRE_BOND_DELAY_MS = 350L
        private const val BOND_SETTLE_DELAY_MS = 800L
        private const val ACL_CONNECT_SETTLE_MS = 400L
        private const val CONNECT_TIMEOUT_MS = 12000L
        private const val RELAX_PRIORITY_DELAY_MS = 1500L
        private const val TRANSACTION_WAKELOCK_MS = 2500L
        private const val RETRY_DELAY_MS = 1500L
        private const val RECONNECT_FAST_DELAY_MS = 1500L
        private const val RECONNECT_MEDIUM_DELAY_MS = 5000L
        private const val RECONNECT_PASSIVE_DELAY_MS = 10000L
        private const val SCAN_DURATION_MS = 10000L
        private const val AUTO_SCAN_DURATION_MS = 6000L
        private const val MIN_APPLE_RSSI = -82
        private const val MAX_ADVERTISE_NAME_BYTES = 24
        private const val SHORT_ADVERTISE_NAME = "Watch6 Bridge"
        private const val MAX_SUBSCRIPTION_RETRIES = 3
        private const val MAX_DISCOVERY_RETRIES = 2
        private const val MAX_TRACKED_UIDS = 256
        private const val MAX_PRE_EXISTING_BURST = 5
        private const val MAX_BATCH_DISMISS = 15
        private const val PREFS_NAME = "ancs_bridge_prefs"
        private const val APP_NAMES_PREFS = "ancs_app_names"
        private const val KEY_LAST_IOS_ADDRESS = "last_ios_address"
        private const val KEY_WAKE_SCREEN = "wake_screen_on_alert"
        private const val KEY_SKIP_PRE_EXISTING = "skip_pre_existing_on_connect"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
    }
}
