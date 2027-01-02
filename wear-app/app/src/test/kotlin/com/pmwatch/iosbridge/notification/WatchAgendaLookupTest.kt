package com.pmwatch.iosbridge.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchAgendaLookupTest {

    @Test
    fun `extractPhoneCandidate parses formatted phone numbers`() {
        val p1 = WatchAgendaLookup.extractPhoneCandidate("+55 11 98765-4321", "", "Chamada")
        assertEquals("+55 11 98765-4321" to "5511987654321", p1)

        val p2 = WatchAgendaLookup.extractPhoneCandidate("Telefone", "(31) 99988-7766", "")
        assertEquals("(31) 99988-7766" to "31999887766", p2)

        assertNull(WatchAgendaLookup.extractPhoneCandidate("Joao Silva", "Chamada recebida", ""))
    }

    @Test
    fun `looksLikeRealName ignores generic labels and numbers`() {
        assertFalse(WatchAgendaLookup.looksLikeRealName("Telefone", "Telefone"))
        assertFalse(WatchAgendaLookup.looksLikeRealName("Chamada recebida", "Telefone"))
        assertFalse(WatchAgendaLookup.looksLikeRealName("+55 11 98765-4321", "Telefone"))
        assertTrue(WatchAgendaLookup.looksLikeRealName("Joao Silva", "Telefone"))
    }
}
