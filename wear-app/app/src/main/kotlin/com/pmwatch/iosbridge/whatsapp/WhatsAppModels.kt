package com.pmwatch.iosbridge.whatsapp

/**
 * Supported messaging backends hosted by the homeserver REST API.
 */
enum class MessagingPlatform(
    val label: String,
    val accentColorHex: Long,
    val tealColorHex: Long,
    val bubbleOutHex: Long,
) {
    WHATSAPP(
        label = "WhatsApp",
        accentColorHex = 0xFF25D366,
        tealColorHex = 0xFF00A884,
        bubbleOutHex = 0xFF005C4B,
    ),
    TELEGRAM(
        label = "Telegram",
        accentColorHex = 0xFF2AABEE,
        tealColorHex = 0xFF0088CC,
        bubbleOutHex = 0xFF1B4F72,
    ),
}

/**
 * Persisted connection settings for the homeserver REST API.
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
 * Runtime session status returned by GET /api/v1/whatsapp/status or /api/v1/telegram/status.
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
 * Summary item for a chat/dialog returned by GET .../chats.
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
 * Single message returned by GET .../chats/{jid}/messages.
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
    val transcript: String = "",
    val canTranscribe: Boolean = false,
)

/**
 * On-demand audio transcription returned by POST .../messages/{id}/transcribe.
 */
data class WhatsAppTranscribeResult(
    val id: String,
    val transcript: String,
    val cached: Boolean = false,
)

/**
 * Ranked ANCS-to-chat match returned by POST .../resolve.
 */
data class WhatsAppResolveResult(
    val match: String,
    val candidates: List<WhatsAppChat>,
)

/**
 * Acknowledgement returned by POST .../messages.
 */
data class WhatsAppSendResult(
    val id: String,
    val timestamp: Long,
    val duplicate: Boolean,
)

/**
 * Context carried when opening a WhatsApp or Telegram notification/recent item from ANCS.
 */
data class WhatsAppNotificationTarget(
    val platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    val notificationUid: Int?,
    val title: String,
    val subtitle: String,
    val message: String,
)
