package com.pmwatch.iosbridge.ancs

import com.pmwatch.iosbridge.model.AncsEventId
import com.pmwatch.iosbridge.model.AncsNotificationEvent
import com.pmwatch.iosbridge.model.AncsParsedNotification
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure ANCS wire-protocol encoder/decoder functions (Notification Source, Control Point, Data Source).
 */
object AncsProtocol {

    /**
     * Parses an 8-byte Notification Source packet into an [AncsNotificationEvent], or null if invalid.
     */
    fun parseNotificationSource(bytes: ByteArray): AncsNotificationEvent? {
        if (bytes.size < 8) return null
        val eventId = AncsEventId.fromCode(bytes[0].toInt() and 0xFF) ?: return null
        val eventFlags = bytes[1].toInt() and 0xFF
        val categoryId = bytes[2].toInt() and 0xFF
        val categoryCount = bytes[3].toInt() and 0xFF
        val notificationUid = readInt32Le(bytes, 4)

        return AncsNotificationEvent(
            eventId = eventId,
            eventFlags = eventFlags,
            categoryId = categoryId,
            categoryCount = categoryCount,
            notificationUid = notificationUid,
        )
    }

    /**
     * Builds a `GetNotificationAttributes` Control Point write payload.
     *
     * Caps max lengths at 96 / 48 / 220 bytes so combined Data Source tuples stay safely under
     * the Bluetooth ATT 512-byte attribute limit even for verbose apps like YouTube.
     *
     * Per ANCS spec, `NotificationAttributeIDAppIdentifier` (0x00) MUST NOT include a 2-byte
     * max-length parameter, whereas Title (0x01), Subtitle (0x02), and Message (0x03) MUST
     * each be followed by a 2-byte Little-Endian max length.
     */
    fun buildGetNotificationAttributesCommand(
        notificationUid: Int,
        titleMaxLen: Int = 96,
        subtitleMaxLen: Int = 48,
        messageMaxLen: Int = 220,
    ): ByteArray {
        val out = ByteArrayOutputStream(15)
        out.write(AncsConstants.CMD_GET_NOTIFICATION_ATTRIBUTES)
        writeInt32Le(out, notificationUid)

        // AppIdentifier has NO max-length parameter in Control Point requests
        out.write(AncsConstants.ATTR_APP_IDENTIFIER)

        out.write(AncsConstants.ATTR_TITLE)
        writeUInt16Le(out, titleMaxLen)

        out.write(AncsConstants.ATTR_SUBTITLE)
        writeUInt16Le(out, subtitleMaxLen)

        out.write(AncsConstants.ATTR_MESSAGE)
        writeUInt16Le(out, messageMaxLen)

        return out.toByteArray()
    }

    /**
     * Builds a `GetAppAttributes` (0x01) Control Point payload to query an app's display name.
     *
     * Format: CommandID (0x01) + null-terminated AppIdentifier UTF-8 + AttributeID (0x00 DisplayName).
     */
    fun buildGetAppAttributesCommand(appIdentifier: String): ByteArray {
        val idBytes = appIdentifier.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(idBytes.size + 3)
        out.write(AncsConstants.CMD_GET_APP_ATTRIBUTES)
        out.write(idBytes)
        out.write(0x00) // Null terminator required by ANCS spec
        out.write(AncsConstants.APP_ATTR_DISPLAY_NAME)
        return out.toByteArray()
    }

    /**
     * Builds a 6-byte `PerformNotificationAction` (0x02) Control Point payload to dismiss (`0x01`)
     * or trigger the primary action (`0x00`) on an iOS notification.
     */
    fun buildPerformNotificationActionCommand(
        notificationUid: Int,
        actionId: Int = AncsConstants.ACTION_ID_NEGATIVE,
    ): ByteArray {
        val out = ByteArrayOutputStream(6)
        out.write(AncsConstants.CMD_PERFORM_NOTIFICATION_ACTION)
        writeInt32Le(out, notificationUid)
        out.write(actionId and 0xFF)
        return out.toByteArray()
    }

    /**
     * Strips trailing Unicode replacement chars (U+FFFD) caused by mid-codepoint UTF-8 truncation.
     */
    fun sanitizeUtf8(raw: String): String = raw.trimEnd('\uFFFD').trim()

    internal fun readUInt16Le(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    internal fun readInt32Le(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeUInt16Le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun writeInt32Le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }
}

/**
 * Decoded ANCS Data Source response frame.
 */
sealed interface AncsDataSourceFrame {
    data class NotificationAttributes(val notification: AncsParsedNotification) : AncsDataSourceFrame
    data class AppAttributes(val appIdentifier: String, val displayName: String) : AncsDataSourceFrame
}

/**
 * Stateful reassembler for fragmented BLE notifications arriving on the ANCS Data Source characteristic.
 *
 * iOS frequently splits responses across multiple GATT packets (including mid-header or mid-UTF-8
 * character). This assembler buffers incoming bytes until all expected attributes arrive.
 */
class AncsDataSourceAssembler(
    private val expectedAttributeIds: List<Int> = listOf(
        AncsConstants.ATTR_APP_IDENTIFIER,
        AncsConstants.ATTR_TITLE,
        AncsConstants.ATTR_SUBTITLE,
        AncsConstants.ATTR_MESSAGE,
    ),
    private val staleTimeoutMs: Long = 4000L,
) {
    private var buffer = ByteArray(0)
    private var lastChunkTimeMs: Long = 0L

    /**
     * Appends [chunk] and returns zero or more fully reassembled [AncsDataSourceFrame] items.
     */
    fun appendChunkToFrames(
        chunk: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): List<AncsDataSourceFrame> {
        if (chunk.isEmpty()) return emptyList()

        if (buffer.isNotEmpty() && lastChunkTimeMs > 0L && (nowMs - lastChunkTimeMs) > staleTimeoutMs) {
            buffer = ByteArray(0)
        }
        lastChunkTimeMs = nowMs

        buffer += chunk

        val completed = mutableListOf<AncsDataSourceFrame>()
        while (buffer.isNotEmpty()) {
            val commandId = buffer[0].toInt() and 0xFF
            val parseResult = when (commandId) {
                AncsConstants.CMD_GET_NOTIFICATION_ATTRIBUTES -> tryParseNotificationAttributes(buffer)
                AncsConstants.CMD_GET_APP_ATTRIBUTES -> tryParseAppAttributes(buffer)
                else -> {
                    buffer = buffer.copyOfRange(1, buffer.size)
                    continue
                }
            } ?: break

            completed.add(parseResult.frame)
            buffer = buffer.copyOfRange(parseResult.consumedBytes, buffer.size)
        }
        return completed
    }

    /**
     * Convenience wrapper returning only [AncsParsedNotification] responses from [chunk].
     */
    fun appendChunk(chunk: ByteArray, nowMs: Long = System.currentTimeMillis()): List<AncsParsedNotification> {
        return appendChunkToFrames(chunk, nowMs)
            .filterIsInstance<AncsDataSourceFrame.NotificationAttributes>()
            .map { it.notification }
    }

    /**
     * Discards any partial buffered bytes (e.g., upon BLE disconnection or transaction timeout).
     */
    fun reset() {
        buffer = ByteArray(0)
        lastChunkTimeMs = 0L
    }

    private fun tryParseNotificationAttributes(data: ByteArray): FrameParseResult? {
        // Need CommandID (1B) + NotificationUID (4B)
        if (data.size < 5) return null

        val notificationUid = AncsProtocol.readInt32Le(data, 1)
        var cursor = 5

        var appIdentifier = ""
        var title = ""
        var subtitle = ""
        var message = ""

        for (i in expectedAttributeIds.indices) {
            // Need AttributeID (1B) + Length (2B)
            if (cursor + 3 > data.size) return null

            val attrId = data[cursor].toInt() and 0xFF
            val attrLen = AncsProtocol.readUInt16Le(data, cursor + 1)
            cursor += 3

            if (cursor + attrLen > data.size) return null

            val value = if (attrLen > 0) {
                AncsProtocol.sanitizeUtf8(String(data, cursor, attrLen, StandardCharsets.UTF_8))
            } else {
                ""
            }
            cursor += attrLen

            when (attrId) {
                AncsConstants.ATTR_APP_IDENTIFIER -> appIdentifier = value
                AncsConstants.ATTR_TITLE -> title = value
                AncsConstants.ATTR_SUBTITLE -> subtitle = value
                AncsConstants.ATTR_MESSAGE -> message = value
            }
        }

        return FrameParseResult(
            frame = AncsDataSourceFrame.NotificationAttributes(
                AncsParsedNotification(
                    notificationUid = notificationUid,
                    appIdentifier = appIdentifier,
                    appDisplayName = AncsConstants.resolveAppDisplayName(appIdentifier),
                    title = title,
                    subtitle = subtitle,
                    message = message,
                ),
            ),
            consumedBytes = cursor,
        )
    }

    private fun tryParseAppAttributes(data: ByteArray): FrameParseResult? {
        // Need CommandID (1B) + at least null terminator (1B) + AttributeID (1B) + Length (2B)
        if (data.size < 5) return null

        var nullIdx = -1
        for (i in 1 until data.size) {
            if (data[i].toInt() == 0) {
                nullIdx = i
                break
            }
        }
        if (nullIdx == -1) return null

        val appIdentifier = String(data, 1, nullIdx - 1, StandardCharsets.UTF_8)
        var cursor = nullIdx + 1
        var displayName = ""

        if (cursor + 3 > data.size) return null
        val attrId = data[cursor].toInt() and 0xFF
        val attrLen = AncsProtocol.readUInt16Le(data, cursor + 1)
        cursor += 3

        if (cursor + attrLen > data.size) return null
        if (attrId == AncsConstants.APP_ATTR_DISPLAY_NAME && attrLen > 0) {
            displayName = AncsProtocol.sanitizeUtf8(String(data, cursor, attrLen, StandardCharsets.UTF_8))
        }
        cursor += attrLen

        return FrameParseResult(
            frame = AncsDataSourceFrame.AppAttributes(
                appIdentifier = appIdentifier,
                displayName = displayName,
            ),
            consumedBytes = cursor,
        )
    }

    private data class FrameParseResult(
        val frame: AncsDataSourceFrame,
        val consumedBytes: Int,
    )
}
