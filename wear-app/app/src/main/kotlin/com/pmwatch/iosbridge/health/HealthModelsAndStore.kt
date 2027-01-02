package com.pmwatch.iosbridge.health

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HealthHeartSample(
    val bpm: Double,
    val timestampSec: Long,
)

data class LocalHealthSnapshot(
    val day: String,
    val steps: Long = 0L,
    val calories: Long = 0L,
    val distanceMeters: Long = 0L,
    val floors: Long = 0L,
    val elevationGainMeters: Long = 0L,
    val sleepMinutes: Long = 0L,
    val sleepStartAt: Long = 0L,
    val sleepEndAt: Long = 0L,
    val isSleeping: Boolean = false,
    val lastBpm: Double = 0.0,
    val lastBpmAt: Long = 0L,
    val heartRateSamples: List<HealthHeartSample> = emptyList(),
    val lastSyncAt: Long = 0L,
    val lastSyncError: String = "",
    val monitoringEnabled: Boolean = false,
)

/**
 * Persists daily Wear OS Health Services snapshots and buffered BPM readings locally so
 * battery-friendly background batches survive offline periods before syncing to the server.
 */
object HealthLocalStore {
    private const val PREFS_NAME = "health_telemetry_prefs"
    private const val KEY_DAY = "day"
    private const val KEY_STEPS = "steps"
    private const val KEY_CALORIES = "calories"
    private const val KEY_DISTANCE = "distance_meters"
    private const val KEY_FLOORS = "floors"
    private const val KEY_ELEVATION_GAIN = "elevation_gain_meters"
    private const val KEY_SLEEP_MINUTES = "sleep_minutes"
    private const val KEY_SLEEP_START_AT = "sleep_start_at"
    private const val KEY_SLEEP_END_AT = "sleep_end_at"
    private const val KEY_SLEEP_PENDING_START_AT = "sleep_pending_start_at"
    private const val KEY_HW_STEP_DAY = "hw_step_day"
    private const val KEY_HW_STEP_BASELINE = "hw_step_baseline"
    private const val KEY_HW_STEP_LAST_RAW = "hw_step_last_raw"
    private const val KEY_HW_STEP_CARRIED = "hw_step_carried"
    private const val KEY_LAST_BPM = "last_bpm"
    private const val KEY_LAST_BPM_AT = "last_bpm_at"
    private const val KEY_SAMPLES_JSON = "hr_samples_json"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_LAST_SYNC_ERROR = "last_sync_error"
    private const val KEY_MONITORING_ENABLED = "monitoring_enabled"

    private const val MAX_BUFFERED_SAMPLES = 48
    private const val AUTO_SYNC_MIN_INTERVAL_SEC = 20L * 60L
    private const val MIN_VALID_SLEEP_SEC = 5L * 60L
    private const val MAX_VALID_SLEEP_SEC = 18L * 3600L

    private val dayFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd", Locale.US)
    }

    fun currentDayString(nowMs: Long = System.currentTimeMillis()): String {
        return dayFormat.get()?.format(Date(nowMs)) ?: "2026-01-01"
    }

    @Synchronized
    fun load(context: Context): LocalHealthSnapshot {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = currentDayString()
        val storedDay = prefs.getString(KEY_DAY, "") ?: ""
        val monitoring = prefs.getBoolean(KEY_MONITORING_ENABLED, false)
        val lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        val lastSyncErr = prefs.getString(KEY_LAST_SYNC_ERROR, "") ?: ""
        val pendingSleepStart = prefs.getLong(KEY_SLEEP_PENDING_START_AT, 0L)

        if (storedDay != today) {
            return LocalHealthSnapshot(
                day = today,
                isSleeping = pendingSleepStart > 0L,
                lastSyncAt = lastSyncAt,
                lastSyncError = lastSyncErr,
                monitoringEnabled = monitoring,
            )
        }

        val samples = parseSamples(prefs.getString(KEY_SAMPLES_JSON, "[]").orEmpty())
        return LocalHealthSnapshot(
            day = today,
            steps = prefs.getLong(KEY_STEPS, 0L),
            calories = prefs.getLong(KEY_CALORIES, 0L),
            distanceMeters = prefs.getLong(KEY_DISTANCE, 0L),
            floors = prefs.getLong(KEY_FLOORS, 0L),
            elevationGainMeters = prefs.getLong(KEY_ELEVATION_GAIN, 0L),
            sleepMinutes = prefs.getLong(KEY_SLEEP_MINUTES, 0L),
            sleepStartAt = prefs.getLong(KEY_SLEEP_START_AT, 0L),
            sleepEndAt = prefs.getLong(KEY_SLEEP_END_AT, 0L),
            isSleeping = pendingSleepStart > 0L,
            lastBpm = prefs.getFloat(KEY_LAST_BPM, 0f).toDouble(),
            lastBpmAt = prefs.getLong(KEY_LAST_BPM_AT, 0L),
            heartRateSamples = samples,
            lastSyncAt = lastSyncAt,
            lastSyncError = lastSyncErr,
            monitoringEnabled = monitoring,
        )
    }

    @Synchronized
    fun recordPassiveUpdate(
        context: Context,
        steps: Long? = null,
        calories: Long? = null,
        distanceMeters: Long? = null,
        floors: Long? = null,
        elevationGainMeters: Long? = null,
        heartSamples: List<HealthHeartSample> = emptyList(),
    ): LocalHealthSnapshot {
        val current = load(context)
        val merged = mergeSnapshot(
            current = current,
            steps = steps,
            calories = calories,
            distanceMeters = distanceMeters,
            floors = floors,
            elevationGainMeters = elevationGainMeters,
            heartSamples = heartSamples,
        )
        saveSnapshotLocked(context, merged)
        return merged
    }

    @Synchronized
    fun recordActivityTransition(
        context: Context,
        isAsleep: Boolean,
        transitionAtSec: Long,
    ): LocalHealthSnapshot {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pendingStart = prefs.getLong(KEY_SLEEP_PENDING_START_AT, 0L)
        val current = load(context)
        val (updated, nextPendingStart) = applySleepTransition(
            current = current,
            pendingSleepStartSec = pendingStart,
            isAsleep = isAsleep,
            transitionAtSec = transitionAtSec,
        )
        prefs.edit().putLong(KEY_SLEEP_PENDING_START_AT, nextPendingStart).apply()
        saveSnapshotLocked(context, updated)
        return updated
    }

    @Synchronized
    fun recordHardwareStepCounter(context: Context, rawStepsSinceBoot: Long): LocalHealthSnapshot {
        val current = load(context)
        if (rawStepsSinceBoot < 0L) return current
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val state = HardwareStepState(
            day = prefs.getString(KEY_HW_STEP_DAY, "") ?: "",
            baselineRaw = prefs.getLong(KEY_HW_STEP_BASELINE, -1L),
            lastRaw = prefs.getLong(KEY_HW_STEP_LAST_RAW, -1L),
            carriedSteps = prefs.getLong(KEY_HW_STEP_CARRIED, 0L),
        )
        val (todaySteps, nextState) = computeHardwareStepProgress(
            currentDay = current.day,
            currentSteps = current.steps,
            rawSinceBoot = rawStepsSinceBoot,
            previous = state,
        )
        prefs.edit()
            .putString(KEY_HW_STEP_DAY, nextState.day)
            .putLong(KEY_HW_STEP_BASELINE, nextState.baselineRaw)
            .putLong(KEY_HW_STEP_LAST_RAW, nextState.lastRaw)
            .putLong(KEY_HW_STEP_CARRIED, nextState.carriedSteps)
            .apply()

        val merged = mergeSnapshot(
            current = current,
            steps = todaySteps,
            calories = null,
            distanceMeters = null,
            heartSamples = emptyList(),
        )
        saveSnapshotLocked(context, merged)
        return merged
    }

    @Synchronized
    fun applyServerSummary(context: Context, serverSnapshot: LocalHealthSnapshot): LocalHealthSnapshot {
        val current = load(context)
        val merged = if (serverSnapshot.day == current.day) {
            current.copy(
                steps = maxOf(current.steps, serverSnapshot.steps),
                calories = maxOf(current.calories, serverSnapshot.calories),
                distanceMeters = maxOf(current.distanceMeters, serverSnapshot.distanceMeters),
                floors = maxOf(current.floors, serverSnapshot.floors),
                elevationGainMeters = maxOf(current.elevationGainMeters, serverSnapshot.elevationGainMeters),
                sleepMinutes = maxOf(current.sleepMinutes, serverSnapshot.sleepMinutes),
                sleepStartAt = mergeEarliestPositive(current.sleepStartAt, serverSnapshot.sleepStartAt),
                sleepEndAt = maxOf(current.sleepEndAt, serverSnapshot.sleepEndAt),
                lastBpm = if (serverSnapshot.lastBpmAt >= current.lastBpmAt && serverSnapshot.lastBpm > 0) {
                    serverSnapshot.lastBpm
                } else {
                    current.lastBpm
                },
                lastBpmAt = maxOf(current.lastBpmAt, serverSnapshot.lastBpmAt),
                lastSyncAt = maxOf(current.lastSyncAt, serverSnapshot.lastSyncAt),
            )
        } else {
            current
        }
        saveSnapshotLocked(context, merged)
        return merged
    }

    @Synchronized
    fun markSynced(context: Context, syncedAtSec: Long): LocalHealthSnapshot {
        val current = load(context)
        val updated = current.copy(
            heartRateSamples = current.heartRateSamples.takeLast(12),
            lastSyncAt = syncedAtSec,
            lastSyncError = "",
        )
        saveSnapshotLocked(context, updated)
        return updated
    }

    @Synchronized
    fun recordSyncError(context: Context, errorMsg: String): LocalHealthSnapshot {
        val current = load(context)
        val updated = current.copy(lastSyncError = errorMsg.take(120))
        saveSnapshotLocked(context, updated)
        return updated
    }

    @Synchronized
    fun setMonitoringEnabled(context: Context, enabled: Boolean): LocalHealthSnapshot {
        val current = load(context)
        val updated = current.copy(monitoringEnabled = enabled)
        saveSnapshotLocked(context, updated)
        return updated
    }

    fun shouldAutoSync(
        context: Context,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        minIntervalSec: Long = AUTO_SYNC_MIN_INTERVAL_SEC,
    ): Boolean {
        val snap = load(context)
        if (!snap.monitoringEnabled) return false
        return nowSec - snap.lastSyncAt >= minIntervalSec
    }

    internal fun mergeSnapshot(
        current: LocalHealthSnapshot,
        steps: Long?,
        calories: Long?,
        distanceMeters: Long?,
        floors: Long? = null,
        elevationGainMeters: Long? = null,
        heartSamples: List<HealthHeartSample>,
    ): LocalHealthSnapshot {
        val combined = LinkedHashMap<Long, Double>()
        for (s in current.heartRateSamples) {
            if (s.bpm > 0 && s.timestampSec > 0) combined[s.timestampSec] = s.bpm
        }
        for (s in heartSamples) {
            if (s.bpm > 0 && s.timestampSec > 0) combined[s.timestampSec] = s.bpm
        }
        val sortedSamples = combined.entries
            .sortedBy { it.key }
            .takeLast(MAX_BUFFERED_SAMPLES)
            .map { HealthHeartSample(bpm = it.value, timestampSec = it.key) }

        val latest = sortedSamples.lastOrNull()
        return current.copy(
            steps = maxOf(current.steps, steps ?: 0L),
            calories = maxOf(current.calories, calories ?: 0L),
            distanceMeters = maxOf(current.distanceMeters, distanceMeters ?: 0L),
            floors = maxOf(current.floors, floors ?: 0L),
            elevationGainMeters = maxOf(current.elevationGainMeters, elevationGainMeters ?: 0L),
            lastBpm = if (latest != null && latest.timestampSec >= current.lastBpmAt) latest.bpm else current.lastBpm,
            lastBpmAt = maxOf(current.lastBpmAt, latest?.timestampSec ?: 0L),
            heartRateSamples = sortedSamples,
        )
    }

    internal fun applySleepTransition(
        current: LocalHealthSnapshot,
        pendingSleepStartSec: Long,
        isAsleep: Boolean,
        transitionAtSec: Long,
    ): Pair<LocalHealthSnapshot, Long> {
        if (transitionAtSec <= 0L) return current to pendingSleepStartSec
        if (isAsleep) {
            val start = if (pendingSleepStartSec in 1L..transitionAtSec) pendingSleepStartSec else transitionAtSec
            return current.copy(isSleeping = true) to start
        }
        if (pendingSleepStartSec <= 0L || transitionAtSec <= pendingSleepStartSec) {
            return current.copy(isSleeping = false) to 0L
        }
        val durationSec = transitionAtSec - pendingSleepStartSec
        if (durationSec !in MIN_VALID_SLEEP_SEC..MAX_VALID_SLEEP_SEC) {
            return current.copy(isSleeping = false) to 0L
        }
        val addedMinutes = durationSec / 60L
        val updated = current.copy(
            sleepMinutes = current.sleepMinutes + addedMinutes,
            sleepStartAt = mergeEarliestPositive(current.sleepStartAt, pendingSleepStartSec),
            sleepEndAt = maxOf(current.sleepEndAt, transitionAtSec),
            isSleeping = false,
        )
        return updated to 0L
    }

    internal data class HardwareStepState(
        val day: String,
        val baselineRaw: Long,
        val lastRaw: Long,
        val carriedSteps: Long,
    )

    internal fun computeHardwareStepProgress(
        currentDay: String,
        currentSteps: Long,
        rawSinceBoot: Long,
        previous: HardwareStepState,
    ): Pair<Long, HardwareStepState> {
        if (previous.lastRaw < 0L || previous.baselineRaw < 0L) {
            return currentSteps to HardwareStepState(
                day = currentDay,
                baselineRaw = rawSinceBoot,
                lastRaw = rawSinceBoot,
                carriedSteps = 0L,
            )
        }
        val rebooted = rawSinceBoot < previous.lastRaw
        if (previous.day != currentDay) {
            val newBaseline = if (rebooted) 0L else previous.lastRaw
            val hwToday = (rawSinceBoot - newBaseline).coerceAtLeast(0L)
            return maxOf(currentSteps, hwToday) to HardwareStepState(
                day = currentDay,
                baselineRaw = newBaseline,
                lastRaw = rawSinceBoot,
                carriedSteps = 0L,
            )
        }
        if (rebooted) {
            val carried = maxOf(previous.carriedSteps, currentSteps)
            val hwToday = carried + rawSinceBoot
            return hwToday to HardwareStepState(
                day = currentDay,
                baselineRaw = 0L,
                lastRaw = rawSinceBoot,
                carriedSteps = carried,
            )
        }
        val hwToday = previous.carriedSteps + (rawSinceBoot - previous.baselineRaw).coerceAtLeast(0L)
        return maxOf(currentSteps, hwToday) to HardwareStepState(
            day = currentDay,
            baselineRaw = previous.baselineRaw,
            lastRaw = rawSinceBoot,
            carriedSteps = previous.carriedSteps,
        )
    }

    private fun mergeEarliestPositive(existing: Long, candidate: Long): Long {
        if (candidate <= 0L) return existing
        if (existing <= 0L || candidate < existing) return candidate
        return existing
    }

    private fun saveSnapshotLocked(context: Context, snap: LocalHealthSnapshot) {
        val arr = JSONArray()
        for (s in snap.heartRateSamples) {
            arr.put(JSONObject().put("bpm", s.bpm).put("timestamp", s.timestampSec))
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DAY, snap.day)
            .putLong(KEY_STEPS, snap.steps)
            .putLong(KEY_CALORIES, snap.calories)
            .putLong(KEY_DISTANCE, snap.distanceMeters)
            .putLong(KEY_FLOORS, snap.floors)
            .putLong(KEY_ELEVATION_GAIN, snap.elevationGainMeters)
            .putLong(KEY_SLEEP_MINUTES, snap.sleepMinutes)
            .putLong(KEY_SLEEP_START_AT, snap.sleepStartAt)
            .putLong(KEY_SLEEP_END_AT, snap.sleepEndAt)
            .putFloat(KEY_LAST_BPM, snap.lastBpm.toFloat())
            .putLong(KEY_LAST_BPM_AT, snap.lastBpmAt)
            .putString(KEY_SAMPLES_JSON, arr.toString())
            .putLong(KEY_LAST_SYNC_AT, snap.lastSyncAt)
            .putString(KEY_LAST_SYNC_ERROR, snap.lastSyncError)
            .putBoolean(KEY_MONITORING_ENABLED, snap.monitoringEnabled)
            .apply()
    }

    private fun parseSamples(raw: String): List<HealthHeartSample> {
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bpm = obj.optDouble("bpm", 0.0)
                    val ts = obj.optLong("timestamp", 0L)
                    if (bpm > 0 && ts > 0) add(HealthHeartSample(bpm = bpm, timestampSec = ts))
                }
            }
        }.getOrDefault(emptyList())
    }
}
