package com.pmwatch.iosbridge.ancs

import com.pmwatch.iosbridge.model.AncsEventId
import com.pmwatch.iosbridge.model.AncsNotificationEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class AncsProtocolTest {

    @Test
    fun parseNotificationSource_validPacketWithLittleEndianUidAndFlags() {
        val packet = byteArrayOf(
            0x00, // EventID: Added
            0x05, // EventFlags: Silent (0x01) | PreExisting (0x04)
            0x04, // CategoryID: Social
            0x03, // CategoryCount: 3
            0x78, 0x56, 0x34, 0x12, // NotificationUID = 0x12345678 (LE)
        )

        val event = AncsProtocol.parseNotificationSource(packet)
        assertNotNull(event)
        event!!
        assertEquals(AncsEventId.ADDED, event.eventId)
        assertEquals(0x04, event.categoryId)
        assertEquals(3, event.categoryCount)
        assertEquals(0x12345678, event.notificationUid)
        assertTrue(event.isSilent)
        assertFalse(event.isImportant)
        assertTrue(event.isPreExisting)
        assertFalse(event.hasPositiveAction)
        assertFalse(event.hasNegativeAction)
    }

    @Test
    fun parseNotificationSource_actionFlagsBitmask() {
        val packet = byteArrayOf(
            0x00,
            0x18, // Positive (0x08) | Negative (0x10)
            0x04,
            0x01,
            0x10, 0x00, 0x00, 0x00,
        )
        val event = AncsProtocol.parseNotificationSource(packet)
        assertNotNull(event)
        assertTrue(event!!.hasPositiveAction)
        assertTrue(event.hasNegativeAction)
    }

    @Test
    fun buildPerformNotificationActionCommand_encodesSixBytesLittleEndian() {
        val dismiss = AncsProtocol.buildPerformNotificationActionCommand(
            notificationUid = 1234, // 0x000004D2
            actionId = AncsConstants.ACTION_ID_NEGATIVE,
        )
        assertArrayEquals(
            byteArrayOf(0x02, 0xD2.toByte(), 0x04, 0x00, 0x00, 0x01),
            dismiss,
        )

        val accept = AncsProtocol.buildPerformNotificationActionCommand(
            notificationUid = 1234,
            actionId = AncsConstants.ACTION_ID_POSITIVE,
        )
        assertArrayEquals(
            byteArrayOf(0x02, 0xD2.toByte(), 0x04, 0x00, 0x00, 0x00),
            accept,
        )
    }

    @Test
    fun parseNotificationSource_shortOrUnknownEventReturnsNull() {
        assertNull(AncsProtocol.parseNotificationSource(byteArrayOf(0x00, 0x00, 0x00)))
        assertNull(
            AncsProtocol.parseNotificationSource(
                byteArrayOf(0x09, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00),
            ),
        )
    }

    @Test
    fun buildGetNotificationAttributesCommand_matchesAncsSpecAndAttLimits() {
        val payload = AncsProtocol.buildGetNotificationAttributesCommand(
            notificationUid = 0x01020304,
        )

        val expected = byteArrayOf(
            0x00, // CommandIDGetNotificationAttributes
            0x04, 0x03, 0x02, 0x01, // UID 0x01020304 in Little Endian
            0x00, // ATTR_APP_IDENTIFIER (MUST NOT have 2-byte length)
            0x01, 0x60, 0x00, // ATTR_TITLE + 96 LE
            0x02, 0x30, 0x00, // ATTR_SUBTITLE + 48 LE
            0x03, 0xDC.toByte(), 0x00, // ATTR_MESSAGE + 220 LE
        )

        assertArrayEquals(expected, payload)
    }

    @Test
    fun buildGetAppAttributesCommand_encodesNullTerminatedBundleId() {
        val payload = AncsProtocol.buildGetAppAttributesCommand("com.google.ios.youtube")

        val out = ByteArrayOutputStream()
        out.write(0x01)
        out.write("com.google.ios.youtube".toByteArray(StandardCharsets.UTF_8))
        out.write(0x00)
        out.write(0x00)

        assertArrayEquals(out.toByteArray(), payload)
    }

    @Test
    fun dataSourceAssembler_reassemblesFragmentedUtf8EmojiAndEmptySubtitle() {
        val frame = buildDataSourceResponse(
            notificationUid = 42,
            appId = "net.whatsapp.WhatsApp",
            title = "Maria",
            subtitle = "",
            message = "Olá 🚀 tudo bem?",
        )

        val assembler = AncsDataSourceAssembler()
        val splitPoints = listOf(0, 3, 7, 15, frame.size - 8, frame.size)
        for (i in 0 until splitPoints.size - 1) {
            val chunk = frame.copyOfRange(splitPoints[i], splitPoints[i + 1])
            val parsed = assembler.appendChunk(chunk, nowMs = 1000L + i)
            if (i < splitPoints.size - 2) {
                assertTrue(parsed.isEmpty())
            } else {
                assertEquals(1, parsed.size)
                val item = parsed[0]
                assertEquals(42, item.notificationUid)
                assertEquals("net.whatsapp.WhatsApp", item.appIdentifier)
                assertEquals("WhatsApp", item.appDisplayName)
                assertEquals("Maria", item.title)
                assertEquals("", item.subtitle)
                assertEquals("Olá 🚀 tudo bem?", item.message)
            }
        }
    }

    @Test
    fun dataSourceAssembler_parsesCoalescedAppAttributesAndNotificationFramesAndSanitizesUtf8() {
        val appAttrsFrame = buildAppAttributesResponse(
            appId = "com.google.ios.youtube",
            displayName = "YouTube",
        )
        val notifFrame = buildDataSourceResponse(
            notificationUid = 101,
            appId = "com.google.ios.youtube",
            title = "Novo vídeo",
            subtitle = "Canal Tech",
            message = "Confira agora\uFFFD",
        )

        val combined = appAttrsFrame + notifFrame
        val assembler = AncsDataSourceAssembler()

        val firstHalf = combined.copyOfRange(0, 14)
        val secondHalf = combined.copyOfRange(14, combined.size)

        assertTrue(assembler.appendChunkToFrames(firstHalf, nowMs = 5000L).isEmpty())
        val frames = assembler.appendChunkToFrames(secondHalf, nowMs = 5020L)

        assertEquals(2, frames.size)
        val appFrame = frames[0] as AncsDataSourceFrame.AppAttributes
        assertEquals("com.google.ios.youtube", appFrame.appIdentifier)
        assertEquals("YouTube", appFrame.displayName)

        val parsedNotif = (frames[1] as AncsDataSourceFrame.NotificationAttributes).notification
        assertEquals(101, parsedNotif.notificationUid)
        assertEquals("YouTube", parsedNotif.appDisplayName)
        assertEquals("Confira agora", parsedNotif.message)
    }

    @Test
    fun dataSourceAssembler_discardsStalePartialBufferAfterTimeout() {
        val partial = byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x05, 0x00)
        val complete = buildDataSourceResponse(
            notificationUid = 7,
            appId = "ph.telegra.Telegraph",
            title = "Pedro",
            subtitle = "",
            message = "Teste",
        )

        val assembler = AncsDataSourceAssembler(staleTimeoutMs = 4000L)
        assertTrue(assembler.appendChunk(partial, nowMs = 1000L).isEmpty())

        val parsed = assembler.appendChunk(complete, nowMs = 6000L)
        assertEquals(1, parsed.size)
        assertEquals(7, parsed[0].notificationUid)
        assertEquals("Telegram", parsed[0].appDisplayName)
    }

    @Test
    fun appBrandCatalog_resolvesKnownBundlesAndHashedIdsWithDynamicName() {
        val yt = AppBrandCatalog.resolve("com.google.ios.youtube")
        assertEquals("YouTube", yt.displayName)
        assertEquals(AppIconCategory.YOUTUBE, yt.category)
        assertEquals("YT", yt.monogram)

        val wa = AppBrandCatalog.resolve("net.whatsapp.WhatsApp")
        assertEquals("WhatsApp", wa.displayName)
        assertEquals(AppIconCategory.WHATSAPP, wa.category)

        val hashedWithDynamic = AppBrandCatalog.resolve(
            bundleId = "D9392865D7EF4F0DBECC7637D17145C7",
            dynamicName = "YouTube",
        )
        assertEquals("YouTube", hashedWithDynamic.displayName)
        assertEquals(AppIconCategory.YOUTUBE, hashedWithDynamic.category)

        val hashedUnknown = AppBrandCatalog.resolve(
            bundleId = "D9392865D7EF4F0DBECC7637D17145C7",
            dynamicName = null,
        )
        assertEquals("App iOS", hashedUnknown.displayName)
        assertEquals(AppIconCategory.GENERIC, hashedUnknown.category)
    }

    @Test
    fun processedUidStore_neverDropsLiveNotificationWhenUidReusedAfterIosReset() {
        val store = ProcessedUidStore(initialUids = listOf(1, 2, 3, 42))

        val liveReused = AncsNotificationEvent(
            eventId = AncsEventId.ADDED,
            eventFlags = 0x10, // NegativeAction only (not PreExisting)
            categoryId = 4, // Social (WhatsApp/Instagram)
            categoryCount = 1,
            notificationUid = 2,
        )
        val decision = store.evaluateIncomingEvent(
            event = liveReused,
            skipPreExistingOnConnect = true,
            preExistingFetchedThisSession = 0,
            maxPreExistingBurst = 5,
        )

        assertEquals(IncomingUidDecision.FETCH_LIVE_AFTER_UID_RESET, decision)
        assertTrue(store.contains(2))
        assertFalse(store.contains(42))
    }

    @Test
    fun processedUidStore_skipsOrLimitsPreExistingAndFreesRemovedUids() {
        val store = ProcessedUidStore(initialUids = listOf(10))

        val preExistingKnown = AncsNotificationEvent(
            eventId = AncsEventId.ADDED,
            eventFlags = 0x04, // PreExisting
            categoryId = 4,
            categoryCount = 2,
            notificationUid = 10,
        )
        assertEquals(
            IncomingUidDecision.SKIP_PRE_EXISTING,
            store.evaluateIncomingEvent(preExistingKnown, true, 0, 5),
        )
        assertEquals(
            IncomingUidDecision.SKIP_DUPLICATE_PRE_EXISTING,
            store.evaluateIncomingEvent(preExistingKnown, false, 0, 5),
        )

        val preExistingNew = preExistingKnown.copy(notificationUid = 11)
        assertEquals(
            IncomingUidDecision.FETCH_PRE_EXISTING,
            store.evaluateIncomingEvent(preExistingNew, false, 0, 5),
        )
        assertEquals(
            IncomingUidDecision.SKIP_BURST_LIMIT,
            store.evaluateIncomingEvent(preExistingKnown.copy(notificationUid = 12), false, 5, 5),
        )

        val removed = AncsNotificationEvent(
            eventId = AncsEventId.REMOVED,
            eventFlags = 0x00,
            categoryId = 4,
            categoryCount = 0,
            notificationUid = 11,
        )
        assertEquals(
            IncomingUidDecision.REMOVE,
            store.evaluateIncomingEvent(removed, true, 0, 5),
        )
        assertFalse(store.contains(11))
    }

    @Test
    fun parseIncomingCallPacket_preservesCategoryAndPositiveNegativeActions() {
        val packet = byteArrayOf(
            0x00, // Added
            0x18, // Positive (0x08) | Negative (0x10)
            AncsConstants.CATEGORY_INCOMING_CALL.toByte(),
            0x01,
            0x2A, 0x00, 0x00, 0x00,
        )
        val event = AncsProtocol.parseNotificationSource(packet)
        assertNotNull(event)
        event!!
        assertEquals(AncsConstants.CATEGORY_INCOMING_CALL, event.categoryId)
        assertTrue(event.hasPositiveAction)
        assertTrue(event.hasNegativeAction)
        assertFalse(event.isPreExisting)
    }

    private fun buildDataSourceResponse(
        notificationUid: Int,
        appId: String,
        title: String,
        subtitle: String,
        message: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00) // CommandIDGetNotificationAttributes
        out.write(notificationUid and 0xFF)
        out.write((notificationUid ushr 8) and 0xFF)
        out.write((notificationUid ushr 16) and 0xFF)
        out.write((notificationUid ushr 24) and 0xFF)

        writeAttr(out, AncsConstants.ATTR_APP_IDENTIFIER, appId)
        writeAttr(out, AncsConstants.ATTR_TITLE, title)
        writeAttr(out, AncsConstants.ATTR_SUBTITLE, subtitle)
        writeAttr(out, AncsConstants.ATTR_MESSAGE, message)
        return out.toByteArray()
    }

    private fun buildAppAttributesResponse(
        appId: String,
        displayName: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01) // CommandIDGetAppAttributes
        out.write(appId.toByteArray(StandardCharsets.UTF_8))
        out.write(0x00) // Null terminator
        writeAttr(out, AncsConstants.APP_ATTR_DISPLAY_NAME, displayName)
        return out.toByteArray()
    }

    private fun writeAttr(out: ByteArrayOutputStream, attrId: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        out.write(attrId)
        out.write(bytes.size and 0xFF)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes)
    }
}
