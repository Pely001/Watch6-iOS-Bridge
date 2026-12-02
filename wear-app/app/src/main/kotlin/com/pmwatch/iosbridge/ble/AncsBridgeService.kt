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
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pmwatch.iosbridge.ancs.AncsConstants
import com.pmwatch.iosbridge.ancs.AncsDataSourceAssembler
import com.pmwatch.iosbridge.ancs.AncsDataSourceFrame
import com.pmwatch.iosbridge.ancs.AncsProtocol
import com.pmwatch.iosbridge.ancs.AppBrandCatalog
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
 * 1. Advertises ANCS service solicitation over BLE so iOS discovers the watch natively in Bluetooth Settings.
 * 2. Hosts a minimal Device Information GATT server to capture connecting iOS peers.
 * 3. Connects as a GATT client to Apple's ANCS service, subscribes to Data Source & Notification Source,
 *    fetches notification attributes via Control Point, and renders native Wear OS notifications.
 */
@SuppressLint("MissingPermission")
class AncsBridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val assembler = AncsDataSourceAssembler()
    private val gattQueue = GattOperationQueue(mainHandler) { msg, err ->
        logBridge(msg, err)
    }

    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var gattServer: BluetoothGattServer? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var activeDevice: BluetoothDevice? = null

    private var isRunning = false
    private var isAdvertising = false
    private var isScanning = false
    private var advertiseWithoutHidUuid = false
    private var advertiseWithoutScanResp = false
    private var originalAdapterName: String? = null
    private var receiversRegistered = false
    private var ancsRetryCount = 0
    private var discoveryRetryCount = 0
    private var negotiatedMtu = DEFAULT_MTU
    private var reconnectAttempt = 0

    // Bounded maps kept on mainHandler thread to enrich Data Source payloads with Notification Source flags
    private val pendingEvents = object : LinkedHashMap<Int, AncsNotificationEvent>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, AncsNotificationEvent>?): Boolean {
            return size > MAX_TRACKED_UIDS
        }
    }
    private val processedPreExistingUids = LinkedHashSet<Int>()
    private val appDisplayNameCache = LinkedHashMap<String, String>()
    private val pendingDebouncedUids = LinkedHashMap<Int, Runnable>()
    private val pendingAppNameNotifications = LinkedHashMap<String, MutableList<AncsParsedNotification>>()
    private val requestedAppIds = HashSet<String>()
    private val scanResultsMap = LinkedHashMap<String, ScannedIosDevice>()
    private val stopScanRunnable = Runnable { stopIosBleScan(timedOut = true) }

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

                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val device = gatt.device
                    activeDevice = device
                    ancsRetryCount = 0
                    discoveryRetryCount = 0
                    reconnectAttempt = 0
                    negotiatedMtu = DEFAULT_MTU
                    clearPendingAncsRequests()
                    stopBleAdvertising()
                    stopIosBleScan(timedOut = false)
                    assembler.reset()
                    gattQueue.attachGatt(gatt)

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

                subscribeToAncsCharacteristics(device)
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

        // API 33+ (Android 13+) callback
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

        // API 30-32 (Android 11-12) callback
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
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        bluetoothManager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = bluetoothManager?.adapter
        WearNotificationHelper.ensureChannels(this)
        loadAppDisplayNameCache()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            logBridge("Parando serviço ponte ANCS...")
            stopBridgeAndSelf()
            return START_NOT_STICKY
        }

        promoteToForeground("Iniciando ponte BLE ANCS...")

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
                tryConnectSavedIosDevice()
            }
        }

        when (intent?.action) {
            ACTION_SCAN_IOS -> startIosBleScan()
            ACTION_CONNECT_DEVICE -> {
                val targetAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (!targetAddress.isNullOrBlank()) {
                    stopIosBleScan(timedOut = false)
                    val targetDevice = runCatching { adapter.getRemoteDevice(targetAddress) }.getOrNull()
                    if (targetDevice != null) {
                        connectToIosDevice(targetDevice, autoConnect = false)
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
        mainHandler.removeCallbacksAndMessages(null)
        unregisterBluetoothReceivers()
        stopIosBleScan(timedOut = false)
        stopBleAdvertising()
        closeClientGatt()
        closeGattServer()
        originalAdapterName?.let { savedName ->
            runCatching { bluetoothAdapter?.setName(savedName) }
            originalAdapterName = null
        }
        clearPendingAncsRequests()
        pendingEvents.clear()
        processedPreExistingUids.clear()
        scanResultsMap.clear()
        negotiatedMtu = DEFAULT_MTU
        reconnectAttempt = 0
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

        // Keep primary advertisement <= 31 bytes: HID (0x1812) + ANCS Solicitation, Device Name in ScanResponse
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

    private fun startIosBleScan() {
        if (!isRunning || isScanning) return
        val adapter = bluetoothAdapter ?: return
        if (!hasScanPermissions()) {
            logBridge("Permissões de Scan/Localização ausentes para buscar iPhone", isError = true)
            return
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            logBridge("BluetoothLeScanner indisponível", isError = true)
            return
        }
        scanner = leScanner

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
        publishScanResults()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        BridgeStateRepository.setScanning(true)
        if (activeDevice == null) {
            BridgeStateRepository.updateStatus(stage = ConnectionStage.SCANNING)
        }
        logBridge("Buscando iPhones próximos via BLE (desbloqueie o iPhone)...")
        leScanner.startScan(null, settings, bleScanCallback)
        mainHandler.removeCallbacks(stopScanRunnable)
        mainHandler.postDelayed(stopScanRunnable, SCAN_DURATION_MS)
    }

    private fun stopIosBleScan(timedOut: Boolean) {
        mainHandler.removeCallbacks(stopScanRunnable)
        if (!isScanning) return
        isScanning = false
        runCatching { scanner?.stopScan(bleScanCallback) }
        BridgeStateRepository.setScanning(false)

        if (activeDevice == null && isRunning) {
            BridgeStateRepository.updateStatus(stage = ConnectionStage.ADVERTISING)
        }

        if (timedOut) {
            if (scanResultsMap.isEmpty()) {
                logBridge(
                    "Nenhum iPhone detectado. Desbloqueie a tela do iPhone próximo ao relógio e verifique se o GPS do relógio está ativo.",
                    isError = true,
                )
            } else {
                logBridge("Busca finalizada: ${scanResultsMap.size} dispositivo(s) encontrado(s)")
            }
        }
    }

    private fun handleScanResult(result: ScanResult) {
        if (!isRunning || !isScanning) return
        if (!result.isConnectable) return

        val device = result.device ?: return
        val appleBytes = result.scanRecord?.getManufacturerSpecificData(AncsConstants.APPLE_COMPANY_ID)
        val rawName = safeDeviceName(device)
            ?: result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }

        val matchesAppleName = rawName != null && isAppleDeviceName(rawName)
        val firstContinuityType = appleBytes?.firstOrNull()?.toInt()?.and(0xFF)
        val excludedAccessory = firstContinuityType == 0x02 ||
            firstContinuityType == 0x07 ||
            firstContinuityType == 0x12
        val matchesApplePacket = appleBytes != null && result.rssi >= MIN_APPLE_RSSI && !excludedAccessory

        if (!matchesAppleName && !matchesApplePacket) return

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

    private fun tryConnectSavedIosDevice() {
        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_LAST_IOS_ADDRESS, null) ?: return
        val adapter = bluetoothAdapter ?: return
        val device = runCatching { adapter.getRemoteDevice(savedAddress) }.getOrNull() ?: return
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            logBridge("Tentando reconexão automática com ${safeDeviceLabel(device)}")
            connectToIosDevice(device, autoConnect = true)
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
        val useAutoConnect = attempt >= 2

        mainHandler.postDelayed({
            if (isRunning && bluetoothGatt == null) {
                logBridge("Reconexão (${attempt + 1}) para ${safeDeviceLabel(device)} (auto=$useAutoConnect)")
                connectToIosDevice(device, autoConnect = useAutoConnect)
            }
        }, delayMs)
    }

    private fun connectToIosDevice(device: BluetoothDevice, autoConnect: Boolean) {
        if (!isRunning) return
        stopIosBleScan(timedOut = false)
        val currentGatt = bluetoothGatt
        if (currentGatt != null) {
            if (currentGatt.device?.address == device.address) {
                return
            }
            closeClientGatt()
        }

        activeDevice = device
        BridgeStateRepository.updateStatus(
            serviceRunning = true,
            stage = ConnectionStage.CONNECTING,
            connectedDeviceName = safeDeviceName(device),
            connectedDeviceAddress = device.address,
        )
        logBridge("Abrindo GATT Client para ${safeDeviceLabel(device)} (auto=$autoConnect)")
        bluetoothGatt = device.connectGatt(this, autoConnect, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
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

    private fun subscribeToAncsCharacteristics(device: BluetoothDevice) {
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
                    val label = safeDeviceLabel(device)
                    logBridge("Notification Source inscrito! Ponte ANCS ativa.")
                    BridgeStateRepository.updateStatus(
                        serviceRunning = true,
                        stage = ConnectionStage.SUBSCRIBED,
                        connectedDeviceName = safeDeviceName(device),
                        connectedDeviceAddress = device.address,
                    )
                    updateForegroundStatus("ANCS ativo • $label")
                } else {
                    handleSubscriptionFailure(device, "Notification Source", status)
                }
            },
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
                if (isRunning && bluetoothGatt?.device?.address == device.address) {
                    subscribeToAncsCharacteristics(device)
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
        when (uuid) {
            AncsConstants.NOTIFICATION_SOURCE_UUID -> handleNotificationSourcePacket(bytes)
            AncsConstants.DATA_SOURCE_UUID -> handleDataSourceChunk(bytes)
        }
    }

    private fun handleNotificationSourcePacket(bytes: ByteArray) {
        val event = AncsProtocol.parseNotificationSource(bytes)
        if (event == null) {
            logBridge("Pacote Notification Source inválido (${bytes.size}B)", isError = true)
            return
        }

        if (event.eventId == AncsEventId.REMOVED) {
            pendingDebouncedUids.remove(event.notificationUid)?.let { mainHandler.removeCallbacks(it) }
            pendingEvents.remove(event.notificationUid)
            processedPreExistingUids.remove(event.notificationUid)
            WearNotificationHelper.cancelIosNotification(this, event.notificationUid)
            return
        }

        if (event.isPreExisting && event.eventId == AncsEventId.ADDED) {
            if (processedPreExistingUids.contains(event.notificationUid)) {
                return
            }
            if (processedPreExistingUids.size >= MAX_TRACKED_UIDS) {
                processedPreExistingUids.firstOrNull()?.let { processedPreExistingUids.remove(it) }
            }
            processedPreExistingUids.add(event.notificationUid)
        }

        // Coalesce rapid ADDED -> MODIFIED pairs (e.g. YouTube thumbnail updates) before Control Point fetch
        pendingEvents[event.notificationUid] = event
        pendingDebouncedUids.remove(event.notificationUid)?.let { mainHandler.removeCallbacks(it) }

        val fetchRunnable = Runnable {
            pendingDebouncedUids.remove(event.notificationUid)
            if (!isRunning || bluetoothGatt == null) return@Runnable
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
        mainHandler.postDelayed(fetchRunnable, DEBOUNCE_UID_MS)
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
        BridgeStateRepository.recordReceivedNotification(
            uid = finalNotification.notificationUid,
            brand = brand,
            title = finalNotification.title,
            message = summary,
        )
        logBridge("[${brand.displayName}] ${finalNotification.title}: $summary")
        WearNotificationHelper.postIosNotification(this, finalNotification)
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
                    tryConnectSavedIosDevice()
                }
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
        const val EXTRA_DEVICE_ADDRESS = "extra_device_address"

        private const val TAG = "AncsBridgeService"
        private const val SERVICE_NOTIFICATION_ID = 1001
        private const val DEFAULT_MTU = 23
        private const val PREFERRED_MTU = 185
        private const val DEBOUNCE_UID_MS = 120L
        private const val PRE_BOND_DELAY_MS = 350L
        private const val BOND_SETTLE_DELAY_MS = 800L
        private const val RETRY_DELAY_MS = 1500L
        private const val RECONNECT_FAST_DELAY_MS = 1500L
        private const val RECONNECT_MEDIUM_DELAY_MS = 5000L
        private const val RECONNECT_PASSIVE_DELAY_MS = 10000L
        private const val SCAN_DURATION_MS = 10000L
        private const val MIN_APPLE_RSSI = -82
        private const val MAX_ADVERTISE_NAME_BYTES = 24
        private const val SHORT_ADVERTISE_NAME = "Watch6 Bridge"
        private const val MAX_SUBSCRIPTION_RETRIES = 3
        private const val MAX_DISCOVERY_RETRIES = 2
        private const val MAX_TRACKED_UIDS = 256
        private const val PREFS_NAME = "ancs_bridge_prefs"
        private const val APP_NAMES_PREFS = "ancs_app_names"
        private const val KEY_LAST_IOS_ADDRESS = "last_ios_address"
    }
}
