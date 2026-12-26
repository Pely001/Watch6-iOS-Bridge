package com.pmwatch.iosbridge.whatsapp

/**
 * Persisted connection settings for the homeserver WhatsApp REST API.
 */
data class WhatsAppServerConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
    val bearerToken: String = "",
    val sessionId: String = DEFAULT_SESSION_ID,
    val markReadOnReply: Boolean = true,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && bearerToken.isNotBlank()

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:8080"
        const val DEFAULT_SESSION_ID = "default"
    }
}

/**
 * Runtime session status returned by GET /api/v1/whatsapp/status.
 */
data class WhatsAppServerStatus(
    val sessionId: String,
    val label: String,
    val state: String,
    val phoneJid: String,
    val pushName: String,
    val pairingCode: String,
    val lastError: String,
    val uptimeSec: Long,
)

/**
 * Summary item for a WhatsApp chat returned by GET /api/v1/whatsapp/chats.
 */
data class WhatsAppChat(
    val sessionId: String,
    val jid: String,
    val name: String,
    val isGroup: Boolean,
    val unreadCount: Int,
    val lastMessagePreview: String,
    val lastTimestamp: Long,
)

/**
 * Single message returned by GET /api/v1/whatsapp/chats/{jid}/messages.
 */
data class WhatsAppMessage(
    val id: String,
    val chatJid: String,
    val senderName: String,
    val fromMe: Boolean,
    val type: String,
    val text: String,
    val timestamp: Long,
    val status: Int = 1,
)

/**
 * Ranked ANCS-to-chat match returned by POST /api/v1/whatsapp/resolve.
 */
data class WhatsAppResolveResult(
    val match: String,
    val candidates: List<WhatsAppChat>,
)

/**
 * Acknowledgement returned by POST /api/v1/whatsapp/messages.
 */
data class WhatsAppSendResult(
    val id: String,
    val timestamp: Long,
    val duplicate: Boolean,
)

/**
 * Context carried when opening a WhatsApp notification or recent item from ANCS.
 */
data class WhatsAppNotificationTarget(
    val notificationUid: Int?,
    val title: String,
    val subtitle: String,
    val message: String,
)
