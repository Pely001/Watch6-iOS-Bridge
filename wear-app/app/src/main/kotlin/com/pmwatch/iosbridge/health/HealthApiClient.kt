package com.pmwatch.iosbridge.health

import com.pmwatch.iosbridge.whatsapp.WhatsAppApiClient
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * On-demand HTTP/JSON client for Phase 2 health sync and summary endpoints.
 */
object HealthApiClient {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000

    internal fun buildSyncJson(snapshot: LocalHealthSnapshot): String {
        val samplesJson = snapshot.heartRateSamples.joinToString(prefix = "[", postfix = "]") { sample ->
            """{"bpm":${sample.bpm},"timestamp":${sample.timestampSec}}"""
        }
        val safeDay = snapshot.day.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"day":"$safeDay","steps":${snapshot.steps},"calories":${snapshot.calories},"distanceMeters":${snapshot.distanceMeters},"floors":${snapshot.floors},"elevationGainMeters":${snapshot.elevationGainMeters},"sleepMinutes":${snapshot.sleepMinutes},"sleepStartAt":${snapshot.sleepStartAt},"sleepEndAt":${snapshot.sleepEndAt},"lastBpm":${snapshot.lastBpm},"lastBpmAt":${snapshot.lastBpmAt},"heartRateSamples":$samplesJson,"source":"watch6"}"""
    }

    suspend fun syncHealth(
        config: WhatsAppServerConfig,
        snapshot: LocalHealthSnapshot,
    ): Result<LocalHealthSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = requestJson(
                config = config,
                method = "POST",
                path = "/api/v1/health/sync",
                rawBody = buildSyncJson(snapshot),
            )
            val todayObj = resp.optJSONObject("today") ?: JSONObject()
            parseDailyRecord(todayObj, fallbackDay = snapshot.day)
        }
    }

    suspend fun fetchSummary(config: WhatsAppServerConfig): Result<LocalHealthSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resp = requestJson(
                    config = config,
                    method = "GET",
                    path = "/api/v1/health/summary?days=7",
                )
                val todayObj = resp.optJSONObject("today") ?: JSONObject()
                parseDailyRecord(todayObj, fallbackDay = HealthLocalStore.currentDayString())
            }
        }

    private fun parseDailyRecord(obj: JSONObject, fallbackDay: String): LocalHealthSnapshot {
        return LocalHealthSnapshot(
            day = obj.optString("day", fallbackDay).ifBlank { fallbackDay },
            steps = obj.optLong("steps", 0L),
            calories = obj.optLong("calories", 0L),
            distanceMeters = obj.optLong("distanceMeters", 0L),
            floors = obj.optLong("floors", 0L),
            elevationGainMeters = obj.optLong("elevationGainMeters", 0L),
            sleepMinutes = obj.optLong("sleepMinutes", 0L),
            sleepStartAt = obj.optLong("sleepStartAt", 0L),
            sleepEndAt = obj.optLong("sleepEndAt", 0L),
            lastBpm = obj.optDouble("lastBpm", 0.0),
            lastBpmAt = obj.optLong("lastBpmAt", 0L),
            lastSyncAt = obj.optLong("updatedAt", System.currentTimeMillis() / 1000L),
        )
    }

    private fun requestJson(
        config: WhatsAppServerConfig,
        method: String,
        path: String,
        rawBody: String? = null,
    ): JSONObject {
        if (config.bearerToken.isBlank()) {
            throw IOException("Token do servidor não configurado")
        }
        val url = URL(WhatsAppApiClient.buildRequestUrl(config.baseUrl, path))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
            if (rawBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (rawBody != null) {
                conn.outputStream.use { os ->
                    os.write(rawBody.toByteArray(StandardCharsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val errMsg = runCatching { JSONObject(raw).optString("error") }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "HTTP $code"
                throw IOException(errMsg)
            }
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } finally {
            conn.disconnect()
        }
    }
}
