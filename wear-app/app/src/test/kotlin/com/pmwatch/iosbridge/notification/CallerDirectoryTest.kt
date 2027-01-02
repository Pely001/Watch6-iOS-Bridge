package com.pmwatch.iosbridge.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerDirectoryTest {

    @Test
    fun `extractPhoneCandidate parses formatted phone numbers from ANCS fields`() {
        val p1 = CallerDirectory.extractPhoneCandidate("+55 11 98765-4321", "", "Chamada")
        assertEquals("+55 11 98765-4321" to "5511987654321", p1)

        val p2 = CallerDirectory.extractPhoneCandidate("Telefone", "(31) 99988-7766", "")
        assertEquals("(31) 99988-7766" to "31999887766", p2)

        assertNull(CallerDirectory.extractPhoneCandidate("Joao Silva", "Chamada recebida", ""))
    }

    @Test
    fun `looksLikeRealName filters generic call titles and raw phone strings`() {
        assertFalse(CallerDirectory.looksLikeRealName("Telefone", "Telefone"))
        assertFalse(CallerDirectory.looksLikeRealName("Chamada recebida", "Telefone"))
        assertFalse(CallerDirectory.looksLikeRealName("+55 11 98765-4321", "Telefone"))
        assertTrue(CallerDirectory.looksLikeRealName("Joao Silva", "Telefone"))
    }

    @Test
    fun `matchPhoneDigits matches Brazilian DDD and 9th digit variants`() {
        val contacts = listOf(
            CallerContactEntry(digits = "5511987654321", name = "Joao Silva"),
            CallerContactEntry(digits = "5521999887766", name = "Maria Souza"),
        )
        assertEquals("Joao Silva", CallerDirectory.matchPhoneDigits(contacts, "011987654321"))
        assertEquals("Joao Silva", CallerDirectory.matchPhoneDigits(contacts, "1187654321"))
        assertEquals("Maria Souza", CallerDirectory.matchPhoneDigits(contacts, "999887766"))
        assertNull(CallerDirectory.matchPhoneDigits(contacts, "5511900001111"))
    }
}
