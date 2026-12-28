package com.pmwatch.iosbridge.whatsapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Lightweight on-demand HTTP/JSON client for the homeserver WhatsApp and Telegram REST APIs.
 * Uses short-lived connections only while the user interacts with messaging screens to avoid
 * draining Wear OS battery with idle background sockets.
 */
object WhatsAppApiClient {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val TRANSCRIBE_READ_TIMEOUT_MS = 45_000

    private fun basePath(config: WhatsAppServerConfig, platform: MessagingPlatform): String {
        return when (platform) {
            MessagingPlatform.WHATSAPP -> "/api/v1/whatsapp/sessions/${encodeSegment(config.sessionId)}"
            MessagingPlatform.TELEGRAM -> "/api/v1/telegram"
        }
    }

    suspend fun fetchStatus(
        config: WhatsAppServerConfig,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<WhatsAppServerStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val path = "${basePath(config, platform)}/status"
            val obj = requestJson(config, "GET", path)
            WhatsAppServerStatus(
                sessionId = obj.optString("sessionId", config.sessionId),
                label = obj.optString("label", platform.label),
                state = obj.optString("state", "disconnected"),
                phoneJid = obj.optString("phoneJid", obj.optString("phone", "")),
                pushName = obj.optString("pushName", obj.optString("firstName", "")),
                pairingCode = obj.optString("pairingCode", ""),
                lastError = obj.optString("lastError", ""),
                uptimeSec = obj.optLong("uptimeSec", 0L),
            )
        }
    }

    suspend fun startPairing(config: WhatsAppServerConfig, phone: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val path = "${basePath(config, MessagingPlatform.WHATSAPP)}/pair"
                val body = JSONObject().put("phone", phone.trim())
                val obj = requestJson(config, "POST", path, body)
                obj.optString("pairingCode", "").ifBlank {
                    throw IOException("Servidor não retornou código de pareamento")
                }
            }
        }

    suspend fun telegramSendCode(config: WhatsAppServerConfig, phone: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject().put("phone", phone.trim())
                val obj = requestJson(config, "POST", "/api/v1/telegram/auth/send-code", body)
                obj.optString("state", "waiting_code")
            }
        }

    suspend fun telegramVerifyCode(
        config: WhatsAppServerConfig,
        code: String,
        password: String = "",
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("code", code.trim())
                .put("password", password.trim())
            val obj = requestJson(config, "POST", "/api/v1/telegram/auth/verify", body)
            obj.optBoolean("needsPassword", false)
        }
    }

    suspend fun fetchChats(
        config: WhatsAppServerConfig,
        limit: Int = 15,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<List<WhatsAppChat>> = withContext(Dispatchers.IO) {
        runCatching {
            val path = "${basePath(config, platform)}/chats?limit=$limit"
            val obj = requestJson(config, "GET", path)
            parseChatsArray(obj.optJSONArray("chats"))
        }
    }

    suspend fun fetchMessages(
        config: WhatsAppServerConfig,
        chatJid: String,
        limit: Int = 20,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<List<WhatsAppMessage>> = withContext(Dispatchers.IO) {
        runCatching {
            val jidEnc = encodeSegment(chatJid)
            val path = "${basePath(config, platform)}/chats/$jidEnc/messages?limit=$limit"
            val obj = requestJson(config, "GET", path)
            val arr = obj.optJSONArray("messages") ?: JSONArray()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    add(
                        WhatsAppMessage(
                            id = item.optString("id"),
                            chatJid = item.optString("chatJid", chatJid),
                            senderName = item.optString("senderName", ""),
                            fromMe = item.optBoolean("fromMe", false),
                            type = item.optString("type", "text"),
                            text = item.optString("text", ""),
                            timestamp = item.optLong("timestamp", 0L),
                            status = item.optInt("status", 1),
                            transcript = item.optString("transcript", ""),
                            canTranscribe = item.optBoolean("canTranscribe", false),
                        ),
                    )
                }
            }
        }
    }

    suspend fun resolveAncs(
        config: WhatsAppServerConfig,
        title: String,
        subtitle: String,
        message: String,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<WhatsAppResolveResult> = withContext(Dispatchers.IO) {
        runCatching {
            val path = "${basePath(config, platform)}/resolve"
            val body = JSONObject()
                .put("title", title)
                .put("subtitle", subtitle)
                .put("message", message)
            val obj = requestJson(config, "POST", path, body)
            WhatsAppResolveResult(
                match = obj.optString("match", "none"),
                candidates = parseChatsArray(obj.optJSONArray("candidates")),
            )
        }
    }

    suspend fun sendMessage(
        config: WhatsAppServerConfig,
        chatJid: String,
        text: String,
        clientMsgId: String,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<WhatsAppSendResult> = withContext(Dispatchers.IO) {
        runCatching {
            val path = "${basePath(config, platform)}/messages"
            val body = JSONObject()
                .put("jid", chatJid)
                .put("text", text)
                .put("clientMsgId", clientMsgId)
            val obj = requestJson(config, "POST", path, body)
            WhatsAppSendResult(
                id = obj.optString("id", ""),
                timestamp = obj.optLong("timestamp", 0L),
                duplicate = obj.optBoolean("duplicate", false),
            )
        }
    }

    internal fun buildTranscribePath(
        config: WhatsAppServerConfig,
        messageId: String,
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): String {
        val msgEnc = encodeSegment(messageId)
        return "${basePath(config, platform)}/messages/$msgEnc/transcribe"
    }

    suspend fun transcribeMessage(
        config: WhatsAppServerConfig,
        messageId: String,
        chatJid: String = "",
        platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    ): Result<WhatsAppTranscribeResult> = withContext(Dispatchers.IO) {
        runCatching {
            val path = buildTranscribePath(config, messageId, platform)
            val body = JSONObject()
            if (chatJid.isNotBlank()) {
                body.put("jid", chatJid)
            }
            val obj = requestJson(
                config = config,
                method = "POST",
                path = path,
                body = body,
                readTimeoutMs = TRANSCRIBE_READ_TIMEOUT_MS,
            )
            val transcript = obj.optString("transcript", "").trim()
            if (transcript.isBlank()) {
                throw IOException("Servidor retornou transcrição vazia")
            }
            WhatsAppTranscribeResult(
                id = obj.optString("id", messageId),
                transcript = transcript,
                cached = obj.optBoolean("cached", false),
            )
        }
    }

    private fun parseChatsArray(arr: JSONArray?): List<WhatsAppChat> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val jid = item.optString("jid")
                if (jid.isBlank()) continue
                add(
                    WhatsAppChat(
                        sessionId = item.optString("sessionId", "default"),
                        jid = jid,
                        name = item.optString("name", jid).ifBlank { jid },
                        isGroup = item.optBoolean("isGroup", false),
                        unreadCount = item.optInt("unreadCount", 0),
                        lastMessagePreview = item.optString("lastMessagePreview", ""),
                        lastTimestamp = item.optLong("lastTimestamp", 0L),
                    ),
                )
            }
        }
    }

    internal fun buildRequestUrl(baseUrl: String, path: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) {
            throw IOException("URL do servidor não configurada")
        }
        return "$cleanBase$path"
    }

    private fun requestJson(
        config: WhatsAppServerConfig,
        method: String,
        path: String,
        body: JSONObject? = null,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): JSONObject {
        if (config.bearerToken.isBlank()) {
            throw IOException("Token do servidor não configurado")
        }
        val url = URL(buildRequestUrl(config.baseUrl, path))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }

        return try {
            if (body != null) {
                conn.outputStream.use { os ->
                    os.write(body.toString().toByteArray(StandardCharsets.UTF_8))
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

    private fun encodeSegment(value: String): String {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }
}
