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
}
