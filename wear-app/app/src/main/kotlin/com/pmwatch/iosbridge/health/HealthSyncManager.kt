package com.pmwatch.iosbridge.health

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.DeltaDataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityState
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pmwatch.iosbridge.notification.CallerDirectory
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HealthSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        HealthSyncManager.refreshPassiveMonitoringIfEnabled(applicationContext)
        CallerDirectory.syncFromServerIfStale(applicationContext)
        val syncResult = HealthSyncManager.syncNow(applicationContext)
        return if (syncResult.isSuccess) Result.success() else Result.retry()
    }
}

/**
 * Coordinates Health Services passive listener registration, runtime permission checks,
 * and WorkManager network-constrained uploads to the bridge server.
 */
object HealthSyncManager {
    private const val PERIODIC_WORK_NAME = "health_periodic_sync"
    private const val IMMEDIATE_WORK_NAME = "health_immediate_sync"
    private const val TAG = "PMWatchHealth"
    private const val HW_STEP_BATCH_LATENCY_US = 120_000_000 // 2 min hardware FIFO batch
    private const val HW_STEP_AUTO_SYNC_INTERVAL_SEC = 5L * 60L

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var persistentStepListener: SensorEventListener? = null
    @Volatile
    private var persistentStepAppContext: Context? = null

    fun hasForegroundSensorPermissions(context: Context): Boolean {
        val body = ContextCompat.checkSelfPermission(context, Manifest.permission.BODY_SENSORS) ==
            PackageManager.PERMISSION_GRANTED
        val activity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return body && activity
    }

    fun hasBackgroundSensorPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BODY_SENSORS_BACKGROUND,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasAllPermissions(context: Context): Boolean {
        return hasForegroundSensorPermissions(context) && hasBackgroundSensorPermission(context)
    }

    suspend fun enablePassiveMonitoring(context: Context): kotlin.Result<LocalHealthSnapshot> {
        val appCtx = context.applicationContext
        return runCatching {
            val passiveClient = HealthServices.getClient(appCtx).passiveMonitoringClient
            val caps = passiveClient.getCapabilitiesAsync().await()
            val desired = setOf(
                DataType.STEPS_DAILY,
                DataType.CALORIES_DAILY,
                DataType.DISTANCE_DAILY,
                DataType.FLOORS_DAILY,
                DataType.ELEVATION_GAIN_DAILY,
                DataType.HEART_RATE_BPM,
            )
            val supported = desired.intersect(caps.supportedDataTypesPassiveMonitoring)
            if (supported.isEmpty()) {
                throw IllegalStateException("Sensores passivos de saúde indisponíveis neste relógio")
            }

            val supportsSleepState = UserActivityState.USER_ACTIVITY_ASLEEP in caps.supportedUserActivityStates
            val configBuilder = PassiveListenerConfig.builder()
                .setDataTypes(supported)
            if (supportsSleepState) {
                configBuilder.setShouldUserActivityInfoBeRequested(true)
            }

            passiveClient.setPassiveListenerServiceAsync(
                HealthPassiveListenerService::class.java,
                configBuilder.build(),
            ).await()

            schedulePeriodicSync(appCtx)
            val snap = HealthLocalStore.setMonitoringEnabled(appCtx, true)
            BridgeStateRepository.setHealthSnapshot(snap)
            val sleepTag = if (supportsSleepState) " + Sono" else ""
            BridgeStateRepository.log("Monitoramento passivo ativado (${supported.size} métricas$sleepTag: ${supported.joinToString { it.name }})")
            snap
        }
    }

    /**
     * Extracts positive heart rate samples from any Health Services [DataPointContainer].
     */
    fun extractHeartRateSamples(
        dataPoints: DataPointContainer,
        bootInstant: Instant = Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime()),
    ): List<HealthHeartSample> {
        return dataPoints.getData(DataType.HEART_RATE_BPM).mapNotNull { sample ->
            val bpm = sample.value
            val ts = sample.getTimeInstant(bootInstant).epochSecond
            if (bpm > 0.0 && ts > 0L) HealthHeartSample(bpm = bpm, timestampSec = ts) else null
        }
    }

    /**
     * Performs an active on-demand heart rate measurement via Health Services [MeasureClient],
     * saves the valid sample locally, and stops the PPG sensor immediately afterwards.
     */
    suspend fun measureHeartRateOnce(
        context: Context,
        timeoutMs: Long = 25_000L,
        onStatus: (String) -> Unit = {},
    ): kotlin.Result<Double> {
        val appCtx = context.applicationContext
        if (!hasForegroundSensorPermissions(appCtx)) {
            return kotlin.Result.failure(IllegalStateException("Permissão de sensores necessária"))
        }

        val measureClient = HealthServices.getClient(appCtx).measureClient
        return runCatching {
            val caps = measureClient.getCapabilitiesAsync().await()
            if (DataType.HEART_RATE_BPM !in caps.supportedDataTypesMeasure) {
                throw IllegalStateException("Medição direta de FC indisponível neste relógio")
            }

            var callbackRef: MeasureCallback? = null
            var lastAvailability: Availability = DataTypeAvailability.UNKNOWN

            val bpm = try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<Double> { cont ->
                        val completed = AtomicBoolean(false)
                        val callback = object : MeasureCallback {
                            override fun onRegistered() {
                                onStatus("Sensor ativo, medindo pulso...")
                            }

                            override fun onRegistrationFailed(throwable: Throwable) {
                                if (completed.compareAndSet(false, true) && cont.isActive) {
                                    cont.resumeWithException(throwable)
                                }
                            }

                            override fun onAvailabilityChanged(
                                dataType: DeltaDataType<*, *>,
                                availability: Availability,
                            ) {
                                if (dataType != DataType.HEART_RATE_BPM) return
                                lastAvailability = availability
                                when (availability) {
                                    DataTypeAvailability.ACQUIRING -> onStatus("Localizando pulso...")
                                    DataTypeAvailability.AVAILABLE -> onStatus("Lendo batimentos...")
                                    DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY ->
                                        onStatus("Ajuste o relógio firme no pulso")
                                    DataTypeAvailability.UNAVAILABLE ->
                                        onStatus("Aguardando sinal do sensor...")
                                }
                            }

                            override fun onDataReceived(data: DataPointContainer) {
                                val samples = extractHeartRateSamples(data)
                                val latest = samples.lastOrNull() ?: return
                                val updated = HealthLocalStore.recordPassiveUpdate(
                                    context = appCtx,
                                    heartSamples = samples,
                                )
                                BridgeStateRepository.setHealthSnapshot(updated)
                                if (completed.compareAndSet(false, true) && cont.isActive) {
                                    cont.resume(latest.bpm)
                                }
                            }
                        }
                        callbackRef = callback
                        measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, callback)
                    }
                } ?: throw IllegalStateException(
                    if (lastAvailability == DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY) {
                        "Relógio fora do pulso ou solto"
                    } else {
                        "Tempo esgotado; ajuste no pulso e tente novamente"
                    },
                )
            } finally {
                val cb = callbackRef
                if (cb != null) {
                    withContext(NonCancellable) {
                        runCatching {
                            measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, cb).await()
                        }
                    }
                }
            }

            BridgeStateRepository.log("Batimento medido sob demanda: ${bpm.toInt()} bpm")
            bpm
        }
    }

    fun restoreMonitoringInBackground(context: Context) {
        val appCtx = context.applicationContext
        startHardwareStepObserver(appCtx)
        backgroundScope.launch {
            refreshPassiveMonitoringIfEnabled(appCtx)
            CallerDirectory.syncFromServerIfStale(appCtx)
        }
    }

    /**
     * Attaches a low-power batched [Sensor.TYPE_STEP_COUNTER] listener inside the long-lived
     * foreground service so step increments are captured continuously and queued for sync.
     */
    @Synchronized
    fun startHardwareStepObserver(context: Context) {
        if (persistentStepListener != null) return
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val sensorManager = appCtx.getSystemService(SensorManager::class.java) ?: return
        val stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val raw = event?.values?.firstOrNull()?.toLong() ?: return
                val before = HealthLocalStore.load(appCtx)
                val updated = HealthLocalStore.recordHardwareStepCounter(appCtx, raw)
                BridgeStateRepository.setHealthSnapshot(updated)
                if (updated.steps != before.steps) {
                    Log.i(TAG, "HW step update: raw=$raw steps=${updated.steps}")
                    if (ServerConfigStore.load(appCtx).isConfigured &&
                        HealthLocalStore.shouldAutoSync(appCtx, minIntervalSec = HW_STEP_AUTO_SYNC_INTERVAL_SEC)
                    ) {
                        enqueueImmediateSync(appCtx)
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val registered = runCatching {
            sensorManager.registerListener(
                listener,
                stepSensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                HW_STEP_BATCH_LATENCY_US,
            )
        }.getOrDefault(false)
        if (registered) {
            persistentStepListener = listener
            persistentStepAppContext = appCtx
            Log.i(TAG, "Persistent HW step observer started")
        }
    }

    @Synchronized
    fun stopHardwareStepObserver() {
        val listener = persistentStepListener ?: return
        val appCtx = persistentStepAppContext
        persistentStepListener = null
        persistentStepAppContext = null
        if (appCtx != null) {
            runCatching { appCtx.getSystemService(SensorManager::class.java)?.unregisterListener(listener) }
        }
    }

    suspend fun refreshPassiveMonitoringIfEnabled(context: Context) {
        val appCtx = context.applicationContext
        if (HealthLocalStore.load(appCtx).monitoringEnabled && hasAllPermissions(appCtx)) {
            enablePassiveMonitoring(appCtx)
        }
    }

    suspend fun flushPassiveData(context: Context) {
        val appCtx = context.applicationContext
        if (!HealthLocalStore.load(appCtx).monitoringEnabled || !hasAllPermissions(appCtx)) return
        val flushed = runCatching {
            HealthServices.getClient(appCtx).passiveMonitoringClient.flushAsync().await()
        }
        if (flushed.isSuccess) {
            delay(350L)
        }
        readHardwareStepCounterOnce(appCtx)
    }

    /**
     * Reads the watch's always-on hardware step counter ([Sensor.TYPE_STEP_COUNTER]) once with a
     * short timeout and unregisters immediately so steps stay current even between WHS batches.
     */
    suspend fun readHardwareStepCounterOnce(context: Context, timeoutMs: Long = 1_500L) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val sensorManager = appCtx.getSystemService(SensorManager::class.java) ?: return
        val stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return

        var listenerRef: SensorEventListener? = null
        val rawCounter = try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<Long> { cont ->
                    val completed = AtomicBoolean(false)
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            val value = event?.values?.firstOrNull()?.toLong() ?: return
                            if (completed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(value)
                            }
                        }

                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    }
                    listenerRef = listener
                    val ok = sensorManager.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
                    if (!ok && completed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(-1L)
                    } else {
                        runCatching { sensorManager.flush(listener) }
                    }
                }
            }
        } finally {
            val lst = listenerRef
            if (lst != null) {
                runCatching { sensorManager.unregisterListener(lst) }
            }
        }

        if (rawCounter != null && rawCounter >= 0L) {
            val updated = HealthLocalStore.recordHardwareStepCounter(appCtx, rawCounter)
            BridgeStateRepository.setHealthSnapshot(updated)
            Log.i(TAG, "One-shot HW step read: raw=$rawCounter steps=${updated.steps}")
        } else {
            Log.w(TAG, "One-shot HW step read timed out or returned null")
        }
    }

    /**
     * Reads the latest local hardware steps and uploads to the server if at least [minIntervalSec]
     * elapsed since the last successful upload.
     */
    suspend fun syncIfStale(context: Context, minIntervalSec: Long = 60L) {
        val appCtx = context.applicationContext
        if (!ServerConfigStore.load(appCtx).isConfigured) return
        if (HealthLocalStore.shouldAutoSync(appCtx, minIntervalSec = minIntervalSec)) {
            syncNow(appCtx)
        }
    }

    suspend fun disablePassiveMonitoring(context: Context): kotlin.Result<LocalHealthSnapshot> {
        val appCtx = context.applicationContext
        return runCatching {
            val passiveClient = HealthServices.getClient(appCtx).passiveMonitoringClient
            runCatching { passiveClient.clearPassiveListenerServiceAsync().await() }
            WorkManager.getInstance(appCtx).cancelUniqueWork(PERIODIC_WORK_NAME)
            val snap = HealthLocalStore.setMonitoringEnabled(appCtx, false)
            BridgeStateRepository.setHealthSnapshot(snap)
            BridgeStateRepository.log("Monitoramento passivo de saúde desativado")
            snap
        }
    }

    fun schedulePeriodicSync(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequestBuilder<HealthSyncWorker>(30, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            req,
        )
    }

    fun enqueueImmediateSync(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<HealthSyncWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            req,
        )
    }

    suspend fun syncNow(context: Context): kotlin.Result<LocalHealthSnapshot> {
        val appCtx = context.applicationContext
        val config = ServerConfigStore.load(appCtx)
        if (!config.isConfigured) {
            val msg = "Configure URL e Token do servidor antes de sincronizar"
            val updated = HealthLocalStore.recordSyncError(appCtx, msg)
            BridgeStateRepository.setHealthSnapshot(updated)
            return kotlin.Result.failure(IllegalStateException(msg))
        }

        flushPassiveData(appCtx)

        val current = HealthLocalStore.load(appCtx)
        val result = HealthApiClient.syncHealth(config, current)
        return result.fold(
            onSuccess = { serverSnap ->
                val synced = HealthLocalStore.markSynced(appCtx, System.currentTimeMillis() / 1000L)
                val merged = HealthLocalStore.applyServerSummary(appCtx, serverSnap).copy(
                    lastSyncAt = synced.lastSyncAt,
                    lastSyncError = "",
                )
                BridgeStateRepository.setHealthSnapshot(merged)
                kotlin.Result.success(merged)
            },
            onFailure = { err ->
                val msg = err.message ?: "Falha na sincronização"
                val failed = HealthLocalStore.recordSyncError(appCtx, msg)
                BridgeStateRepository.setHealthSnapshot(failed)
                kotlin.Result.failure(err)
            },
        )
    }
}
