package com.pmwatch.iosbridge.health

import android.util.Log
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore

/**
 * Receives batched passive Health Services updates and sleep/activity state transitions
 * from Wear OS sensors in the background without polling, persists them locally,
 * and triggers throttled WorkManager uploads.
 */
class HealthPassiveListenerService : PassiveListenerService() {

    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        val steps = dataPoints.getData(DataType.STEPS_DAILY).maxOfOrNull { it.value }
        val calories = dataPoints.getData(DataType.CALORIES_DAILY).maxOfOrNull { it.value.toLong() }
        val distanceMeters = dataPoints.getData(DataType.DISTANCE_DAILY).maxOfOrNull { it.value.toLong() }
        val floors = dataPoints.getData(DataType.FLOORS_DAILY).maxOfOrNull { it.value.toLong() }
        val elevationGain = dataPoints.getData(DataType.ELEVATION_GAIN_DAILY).maxOfOrNull { it.value.toLong() }
        val heartSamples = HealthSyncManager.extractHeartRateSamples(dataPoints)

        val updated = HealthLocalStore.recordPassiveUpdate(
            context = applicationContext,
            steps = steps,
            calories = calories,
            distanceMeters = distanceMeters,
            floors = floors,
            elevationGainMeters = elevationGain,
            heartSamples = heartSamples,
        )
        BridgeStateRepository.setHealthSnapshot(updated)
        Log.i(
            "PMWatchHealth",
            "WHS passive update: whsSteps=${steps ?: -1}, storedSteps=${updated.steps}, cal=${updated.calories}, dist=${updated.distanceMeters}, hr=${heartSamples.size}",
        )
        if ((steps ?: 0L) > 0L || heartSamples.isNotEmpty()) {
            BridgeStateRepository.log(
                "Passivo saúde: ${updated.steps} passos, FC ${updated.lastBpm.toInt()} bpm",
            )
        }
        maybeEnqueueAutoSync()
    }

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        val isAsleep = info.userActivityState == UserActivityState.USER_ACTIVITY_ASLEEP
        val updated = HealthLocalStore.recordActivityTransition(
            context = applicationContext,
            isAsleep = isAsleep,
            transitionAtSec = info.stateChangeTime.epochSecond,
        )
        BridgeStateRepository.setHealthSnapshot(updated)
        if (!isAsleep && updated.sleepMinutes > 0L) {
            maybeEnqueueAutoSync()
        }
    }

    private fun maybeEnqueueAutoSync() {
        if (ServerConfigStore.load(applicationContext).isConfigured &&
            HealthLocalStore.shouldAutoSync(applicationContext)
        ) {
            HealthSyncManager.enqueueImmediateSync(applicationContext)
        }
    }
}
