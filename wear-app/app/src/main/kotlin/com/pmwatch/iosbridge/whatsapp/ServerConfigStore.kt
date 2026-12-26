package com.pmwatch.iosbridge.whatsapp

import android.content.Context

/**
 * Persists homeserver connection settings in SharedPreferences.
 */
object ServerConfigStore {
    private const val PREFS_NAME = "whatsapp_server_prefs"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_BEARER_TOKEN = "bearer_token"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_MARK_READ_ON_REPLY = "mark_read_on_reply"

    fun load(context: Context): WhatsAppServerConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawUrl = prefs.getString(KEY_BASE_URL, WhatsAppServerConfig.DEFAULT_BASE_URL)
            ?.trim()
            .orEmpty()
            .ifBlank { WhatsAppServerConfig.DEFAULT_BASE_URL }
        val token = prefs.getString(KEY_BEARER_TOKEN, "")?.trim().orEmpty()
        val sessionId = prefs.getString(KEY_SESSION_ID, WhatsAppServerConfig.DEFAULT_SESSION_ID)
            ?.trim()
            .orEmpty()
            .ifBlank { WhatsAppServerConfig.DEFAULT_SESSION_ID }
        val markReadOnReply = prefs.getBoolean(KEY_MARK_READ_ON_REPLY, true)
        return WhatsAppServerConfig(
            baseUrl = rawUrl.trimEnd('/'),
            bearerToken = token,
            sessionId = sessionId,
            markReadOnReply = markReadOnReply,
        )
    }

    fun save(context: Context, config: WhatsAppServerConfig) {
        val normalizedUrl = config.baseUrl.trim().trimEnd('/').ifBlank {
            WhatsAppServerConfig.DEFAULT_BASE_URL
        }
        val normalizedSession = config.sessionId.trim().ifBlank {
            WhatsAppServerConfig.DEFAULT_SESSION_ID
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BASE_URL, normalizedUrl)
            .putString(KEY_BEARER_TOKEN, config.bearerToken.trim())
            .putString(KEY_SESSION_ID, normalizedSession)
            .putBoolean(KEY_MARK_READ_ON_REPLY, config.markReadOnReply)
            .apply()
    }
}
