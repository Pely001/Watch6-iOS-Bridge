package com.pmwatch.iosbridge.notification

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore
import com.pmwatch.iosbridge.whatsapp.WhatsAppApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class CallerContactEntry(
    val digits: String,
    val name: String,
)

data class ResolvedCallerInfo(
    val displayName: String,
    val subtitle: String,
    val phoneDigits: String?,
    val resolved: Boolean,
)

/**
 * Resolves incoming ANCS call numbers against:
 * 1. An offline phonebook cache synced from WhatsApp (`whatsmeow` contacts + chats),
 * 2. Local watch contacts ([ContactsContract.PhoneLookup]) when `READ_CONTACTS` is granted,
 * 3. Live non-blocking server lookup (`/api/v1/whatsapp/contacts/resolve`) on cache miss.
 */
object CallerDirectory {
    private const val TAG = "PMWatchCaller"
    private const val PREFS_NAME = "caller_directory_prefs"
    private const val KEY_CONTACTS_JSON = "contacts_json"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val DEFAULT_SYNC_INTERVAL_SEC = 2L * 3600L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedContacts: List<CallerContactEntry>? = null

    fun resolveCallerInstant(
        context: Context,
        title: String,
        subtitle: String,
        message: String,
        brandDisplayName: String,
    ): ResolvedCallerInfo {
        val rawTitle = title.trim()
        val rawSubtitle = subtitle.trim()
        val rawMessage = message.trim()

        val phoneCandidate = extractPhoneCandidate(rawTitle, rawSubtitle, rawMessage)
        val phoneText = phoneCandidate?.first.orEmpty()
        val phoneDigits = phoneCandidate?.second

        // If ANCS already delivered a real non-generic contact name (not a raw phone number), keep it.
        if (looksLikeRealName(rawTitle, brandDisplayName)) {
            val detail = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" }
            return ResolvedCallerInfo(
                displayName = rawTitle,
                subtitle = detail,
                phoneDigits = phoneDigits,
                resolved = true,
            )
        }

        if (phoneDigits != null) {
            val fromWatchAgenda = lookupWatchAgenda(context, phoneText.ifBlank { phoneDigits })
            if (!fromWatchAgenda.isNullOrBlank()) {
                return ResolvedCallerInfo(
                    displayName = fromWatchAgenda,
                    subtitle = phoneText.ifBlank { "Chamada recebida ($brandDisplayName)" },
                    phoneDigits = phoneDigits,
                    resolved = true,
                )
            }

            val fromWhatsApp = matchPhoneDigits(loadCachedContacts(context), phoneDigits)
            if (!fromWhatsApp.isNullOrBlank()) {
                return ResolvedCallerInfo(
                    displayName = fromWhatsApp,
                    subtitle = phoneText.ifBlank { "Chamada recebida ($brandDisplayName)" },
                    phoneDigits = phoneDigits,
                    resolved = true,
                )
            }

            return ResolvedCallerInfo(
                displayName = phoneText.ifBlank { brandDisplayName },
                subtitle = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" },
                phoneDigits = phoneDigits,
                resolved = false,
            )
        }

        val fallbackName = rawTitle.ifBlank { rawSubtitle }.ifBlank { brandDisplayName }
        val fallbackDetail = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" }
        return ResolvedCallerInfo(
            displayName = fallbackName,
            subtitle = fallbackDetail,
            phoneDigits = null,
            resolved = false,
        )
    }

    fun resolveOnlineAsync(
        context: Context,
        phoneDigits: String,
        onResolved: (String) -> Unit,
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            val config = ServerConfigStore.load(appCtx)
            if (!config.isConfigured) return@launch
            val resolvedName = runCatching {
                val encoded = URLEncoder.encode(phoneDigits, "UTF-8")
                val url = URL(
                    WhatsAppApiClient.buildRequestUrl(
                        config.baseUrl,
                        "/api/v1/whatsapp/contacts/resolve?q=$encoded",
                    ),
                )
                val obj = fetchJson(url, config.bearerToken, timeoutMs = 3_500)
                if (obj.optBoolean("matched", false)) {
                    val contact = obj.optJSONObject("contact")
                    val name = contact?.optString("name", "")?.trim().orEmpty()
                    val digits = contact?.optString("digits", phoneDigits)?.trim().orEmpty()
                    if (name.isNotBlank() && digits.isNotBlank()) {
                        upsertLocalContact(appCtx, CallerContactEntry(digits = digits, name = name))
                    }
                    name
                } else {
                    ""
                }
            }.getOrDefault("")
            if (resolvedName.isNotBlank()) {
                onResolved(resolvedName)
            }
        }
    }

    fun syncFromServerIfStale(
        context: Context,
        minIntervalSec: Long = DEFAULT_SYNC_INTERVAL_SEC,
        force: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        val config = ServerConfigStore.load(appCtx)
        if (!config.isConfigured) return

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowSec = System.currentTimeMillis() / 1000L
        val lastSync = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        if (!force && nowSec - lastSync < minIntervalSec) return

        runCatching {
            val url = URL(WhatsAppApiClient.buildRequestUrl(config.baseUrl, "/api/v1/whatsapp/contacts"))
            val obj = fetchJson(url, config.bearerToken, timeoutMs = 10_000)
            val arr = obj.optJSONArray("contacts") ?: JSONArray()
            val list = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val digits = item.optString("digits", "").filter(Char::isDigit)
                    val name = item.optString("name", "").trim()
                    if (digits.length >= 8 && name.isNotBlank()) {
                        add(CallerContactEntry(digits = digits, name = name))
                    }
                }
            }
            saveContacts(appCtx, list, nowSec)
            Log.i(TAG, "Synced ${list.size} caller contacts from WhatsApp server")
        }.onFailure { err ->
            Log.w(TAG, "Failed syncing WhatsApp contacts: ${err.message}")
        }
    }

    internal fun extractPhoneCandidate(vararg texts: String): Pair<String, String>? {
        val phonePattern = Regex("""(?:\+?|\()\d[\d\s().-]{5,}\d""")
        for (raw in texts) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val match = phonePattern.find(trimmed)
            if (match != null) {
                val digits = match.value.filter(Char::isDigit)
                if (digits.length >= 7) {
                    return match.value.trim() to digits
                }
            }
            val pureDigits = trimmed.filter(Char::isDigit)
            if (pureDigits.length >= 7 && trimmed.count(Char::isLetter) <= 2) {
                return trimmed to pureDigits
            }
        }
        return null
    }

    internal fun looksLikeRealName(title: String, brandDisplayName: String): Boolean {
        val t = title.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase()
        val genericTitles = setOf(
            brandDisplayName.trim().lowercase(),
            "telefone",
            "phone",
            "chamada",
            "chamada recebida",
            "ligação",
            "ligacao",
            "incoming call",
            "chamada de voz",
            "chamada de vídeo",
            "desconhecido",
            "unknown",
            "número desconhecido",
            "numero desconhecido",
            "número privado",
            "privado",
        )
        if (lower in genericTitles) return false
        val digits = t.count(Char::isDigit)
        val letters = t.count(Char::isLetter)
        if (digits >= 7 && letters <= 2) return false
        return letters >= 2
    }

    internal fun matchPhoneDigits(contacts: List<CallerContactEntry>, rawQueryDigits: String): String? {
        val queryDigits = rawQueryDigits.filter(Char::isDigit)
        if (queryDigits.length < 7 || contacts.isEmpty()) return null

        var bestScore = 0
        var bestName: String? = null
        for (entry in contacts) {
            val score = scorePhoneMatch(queryDigits, entry.digits)
            if (score > bestScore) {
                bestScore = score
                bestName = entry.name
            }
        }
        return if (bestScore >= 80) bestName else null
    }

    private fun scorePhoneMatch(queryDigits: String, candidateDigits: String): Int {
        if (queryDigits.length < 7 || candidateDigits.length < 7) return 0
        if (queryDigits == candidateDigits) return 100
        if (queryDigits.length >= 11 && candidateDigits.length >= 11 &&
            queryDigits.takeLast(11) == candidateDigits.takeLast(11)
        ) {
            return 95
        }
        if (queryDigits.length >= 10 && candidateDigits.length >= 10 &&
            queryDigits.takeLast(10) == candidateDigits.takeLast(10)
        ) {
            return 92
        }
        if (queryDigits.length >= 10 && candidateDigits.length >= 10) {
            val qLocal = stripBRNine(queryDigits.takeLast(minOf(11, queryDigits.length)))
            val cLocal = stripBRNine(candidateDigits.takeLast(minOf(11, candidateDigits.length)))
            if (qLocal.length == 10 && qLocal == cLocal) return 90
        }
        if (queryDigits.length >= 8 && candidateDigits.length >= 8 &&
            queryDigits.takeLast(8) == candidateDigits.takeLast(8)
        ) {
            return 82
        }
        return 0
    }

    private fun stripBRNine(localDigits: String): String {
        return if (localDigits.length == 11 && localDigits[2] == '9') {
            localDigits.substring(0, 2) + localDigits.substring(3)
        } else {
            localDigits
        }
    }

    private fun lookupWatchAgenda(context: Context, phoneQuery: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneQuery),
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    @Synchronized
    private fun loadCachedContacts(context: Context): List<CallerContactEntry> {
        cachedContacts?.let { return it }
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONTACTS_JSON, "[]")
            .orEmpty()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val digits = obj.optString("d", "")
                    val name = obj.optString("n", "")
                    if (digits.length >= 8 && name.isNotBlank()) {
                        add(CallerContactEntry(digits = digits, name = name))
                    }
                }
            }
        }.getOrDefault(emptyList())
        cachedContacts = parsed
        return parsed
    }

    @Synchronized
    private fun saveContacts(context: Context, contacts: List<CallerContactEntry>, syncAtSec: Long) {
        cachedContacts = contacts
        val arr = JSONArray()
        for (c in contacts) {
            arr.put(JSONObject().put("d", c.digits).put("n", c.name))
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTACTS_JSON, arr.toString())
            .putLong(KEY_LAST_SYNC_AT, syncAtSec)
            .apply()
    }

    @Synchronized
    private fun upsertLocalContact(context: Context, entry: CallerContactEntry) {
        val current = loadCachedContacts(context).toMutableList()
        val idx = current.indexOfFirst { it.digits == entry.digits }
        if (idx >= 0) {
            current[idx] = entry
        } else {
            current.add(entry)
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        saveContacts(context, current, prefs.getLong(KEY_LAST_SYNC_AT, System.currentTimeMillis() / 1000L))
    }

    private fun fetchJson(url: URL, bearerToken: String, timeoutMs: Int): JSONObject {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $bearerToken")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code")
            if (body.isBlank()) JSONObject() else JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }
}
