package com.pmwatch.iosbridge.whatsapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WhatsAppClientTest {

    @Test
    fun `server config recognizes configured vs missing token`() {
        val unconfigured = WhatsAppServerConfig(baseUrl = "http://127.0.0.1:8080", bearerToken = "")
        assertFalse(unconfigured.isConfigured)

        val configured = WhatsAppServerConfig(
            baseUrl = "https://bridge.example.com",
            bearerToken = "tok_123",
        )
        assertTrue(configured.isConfigured)
        assertEquals("default", configured.sessionId)
        assertTrue(configured.markReadOnReply)
    }

    @Test
    fun `buildRequestUrl trims trailing slash`() {
        val url = WhatsAppApiClient.buildRequestUrl(
            baseUrl = "https://bridge.example.com/  ",
            path = "/api/v1/whatsapp/chats",
        )
        assertEquals("https://bridge.example.com/api/v1/whatsapp/chats", url)
    }

    @Test(expected = IOException::class)
    fun `buildRequestUrl throws on empty url`() {
        WhatsAppApiClient.buildRequestUrl("   ", "/api/v1/whatsapp/chats")
    }

    @Test
    fun `messaging platforms declare distinct labels and colors`() {
        assertEquals("WhatsApp", MessagingPlatform.WHATSAPP.label)
        assertEquals("Telegram", MessagingPlatform.TELEGRAM.label)
        assertTrue(MessagingPlatform.WHATSAPP.accentColorHex != MessagingPlatform.TELEGRAM.accentColorHex)
    }

    @Test
    fun `buildTranscribePath encodes message id under selected session`() {
        val cfg = WhatsAppServerConfig(
            baseUrl = "https://bridge.example.com",
            bearerToken = "tok_123",
            sessionId = "work 1",
        )
        val path = WhatsAppApiClient.buildTranscribePath(cfg, "MSG/123+abc")
        assertEquals("/api/v1/whatsapp/sessions/work%201/messages/MSG%2F123%2Babc/transcribe", path)

        val tgPath = WhatsAppApiClient.buildTranscribePath(cfg, "42", MessagingPlatform.TELEGRAM)
        assertEquals("/api/v1/telegram/messages/42/transcribe", tgPath)

        val msg = WhatsAppMessage(
            id = "m1",
            chatJid = "123@s.whatsapp.net",
            senderName = "Pedro",
            fromMe = false,
            type = "audio",
            text = "[Áudio 0:12]",
            timestamp = 100L,
        )
        assertEquals("", msg.transcript)
        assertFalse(msg.canTranscribe)
    }
}
