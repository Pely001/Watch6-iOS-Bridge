package com.pmwatch.iosbridge.ams

import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Standard GATT UUIDs and protocol constants for Apple Media Service (AMS) over BLE.
 */
object AmsConstants {
    val AMS_SERVICE_UUID: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
    val REMOTE_COMMAND_UUID: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2")
    val ENTITY_UPDATE_UUID: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102")
    val ENTITY_ATTRIBUTE_UUID: UUID = UUID.fromString("C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7")

    const val ENTITY_PLAYER: Int = 0
    const val ENTITY_QUEUE: Int = 1
    const val ENTITY_TRACK: Int = 2

    const val PLAYER_ATTR_NAME: Int = 0
    const val PLAYER_ATTR_PLAYBACK_INFO: Int = 1
    const val PLAYER_ATTR_VOLUME: Int = 2

    const val QUEUE_ATTR_INDEX: Int = 0
    const val QUEUE_ATTR_COUNT: Int = 1
    const val QUEUE_ATTR_SHUFFLE_MODE: Int = 2
    const val QUEUE_ATTR_REPEAT_MODE: Int = 3

    const val TRACK_ATTR_ARTIST: Int = 0
    const val TRACK_ATTR_ALBUM: Int = 1
    const val TRACK_ATTR_TITLE: Int = 2
    const val TRACK_ATTR_DURATION: Int = 3

    const val FLAG_TRUNCATED: Int = 0x01

    const val CMD_PLAY: Int = 0
    const val CMD_PAUSE: Int = 1
    const val CMD_TOGGLE_PLAY_PAUSE: Int = 2
    const val CMD_NEXT_TRACK: Int = 3
    const val CMD_PREVIOUS_TRACK: Int = 4
    const val CMD_VOLUME_UP: Int = 5
    const val CMD_VOLUME_DOWN: Int = 6
    const val CMD_ADVANCE_REPEAT_MODE: Int = 7
    const val CMD_ADVANCE_SHUFFLE_MODE: Int = 8
    const val CMD_SKIP_FORWARD: Int = 9
    const val CMD_SKIP_BACKWARD: Int = 10

    const val PLAYBACK_PAUSED: Int = 0
    const val PLAYBACK_PLAYING: Int = 1
    const val PLAYBACK_REWINDING: Int = 2
    const val PLAYBACK_FAST_FORWARDING: Int = 3
}

/**
 * Live iOS media playback snapshot received offline over Apple Media Service (AMS).
 */
data class MediaPlaybackState(
    val amsAvailable: Boolean = false,
    val playerName: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val isPlaying: Boolean = false,
    val playbackRate: Float = 1.0f,
    val elapsedSec: Float = 0f,
    val elapsedUpdatedAtMs: Long = 0L,
    val durationSec: Float = 0f,
    val volume: Float = -1f,
    val shuffleMode: Int = 0,
    val repeatMode: Int = 0,
    val supportedCommands: Set<Int> = emptySet(),
    val lastUpdatedAtMs: Long = 0L,
) {
    val hasTrackMetadata: Boolean
        get() = title.isNotBlank() || artist.isNotBlank()

    fun currentElapsedSec(nowMs: Long = System.currentTimeMillis()): Float {
        if (elapsedSec <= 0f && (!isPlaying || elapsedUpdatedAtMs <= 0L)) return 0f
        val extra = if (isPlaying && elapsedUpdatedAtMs > 0L) {
            ((nowMs - elapsedUpdatedAtMs).coerceAtLeast(0L) / 1000f) * playbackRate.coerceAtLeast(0.5f)
        } else {
            0f
        }
        val raw = (elapsedSec + extra).coerceAtLeast(0f)
        return if (durationSec > 0f) raw.coerceAtMost(durationSec) else raw
    }
}

sealed class AmsEntityUpdate {
    data class PlayerName(val name: String) : AmsEntityUpdate()
    data class PlaybackInfo(val state: Int, val rate: Float, val elapsedSec: Float) : AmsEntityUpdate()
    data class Volume(val level: Float) : AmsEntityUpdate()
    data class QueueShuffle(val mode: Int) : AmsEntityUpdate()
    data class QueueRepeat(val mode: Int) : AmsEntityUpdate()
    data class TrackArtist(val artist: String) : AmsEntityUpdate()
    data class TrackAlbum(val album: String) : AmsEntityUpdate()
    data class TrackTitle(val title: String) : AmsEntityUpdate()
    data class TrackDuration(val durationSec: Float) : AmsEntityUpdate()
}

/**
 * Pure binary encoder/decoder for Apple Media Service (AMS) GATT packets.
 */
object AmsProtocol {

    fun buildSubscribePlayerCommand(): ByteArray = byteArrayOf(
        AmsConstants.ENTITY_PLAYER.toByte(),
        AmsConstants.PLAYER_ATTR_NAME.toByte(),
        AmsConstants.PLAYER_ATTR_PLAYBACK_INFO.toByte(),
        AmsConstants.PLAYER_ATTR_VOLUME.toByte(),
    )

    fun buildSubscribeTrackCommand(): ByteArray = byteArrayOf(
        AmsConstants.ENTITY_TRACK.toByte(),
        AmsConstants.TRACK_ATTR_ARTIST.toByte(),
        AmsConstants.TRACK_ATTR_ALBUM.toByte(),
        AmsConstants.TRACK_ATTR_TITLE.toByte(),
        AmsConstants.TRACK_ATTR_DURATION.toByte(),
    )

    fun buildSubscribeQueueCommand(): ByteArray = byteArrayOf(
        AmsConstants.ENTITY_QUEUE.toByte(),
        AmsConstants.QUEUE_ATTR_SHUFFLE_MODE.toByte(),
        AmsConstants.QUEUE_ATTR_REPEAT_MODE.toByte(),
    )

    fun buildRemoteCommand(commandId: Int): ByteArray = byteArrayOf(commandId.toByte())

    fun parseSupportedCommands(bytes: ByteArray): Set<Int> {
        if (bytes.isEmpty()) return emptySet()
        return bytes.mapTo(LinkedHashSet(bytes.size)) { it.toInt() and 0xFF }
    }

    fun parseEntityUpdate(bytes: ByteArray): AmsEntityUpdate? {
        if (bytes.size < 3) return null
        val entityId = bytes[0].toInt() and 0xFF
        val attrId = bytes[1].toInt() and 0xFF
        val flags = bytes[2].toInt() and 0xFF
        val rawValue = if (bytes.size > 3) {
            String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8).trim()
        } else {
            ""
        }
        val value = if ((flags and AmsConstants.FLAG_TRUNCATED) != 0 && rawValue.isNotEmpty()) {
            "$rawValue..."
        } else {
            rawValue
        }

        return when (entityId) {
            AmsConstants.ENTITY_PLAYER -> when (attrId) {
                AmsConstants.PLAYER_ATTR_NAME -> AmsEntityUpdate.PlayerName(value)
                AmsConstants.PLAYER_ATTR_PLAYBACK_INFO -> parsePlaybackInfo(rawValue)
                AmsConstants.PLAYER_ATTR_VOLUME -> rawValue.toFloatOrNull()?.let {
                    AmsEntityUpdate.Volume(it.coerceIn(0f, 1f))
                }
                else -> null
            }

            AmsConstants.ENTITY_QUEUE -> when (attrId) {
                AmsConstants.QUEUE_ATTR_SHUFFLE_MODE -> rawValue.toIntOrNull()?.let {
                    AmsEntityUpdate.QueueShuffle(it)
                }
                AmsConstants.QUEUE_ATTR_REPEAT_MODE -> rawValue.toIntOrNull()?.let {
                    AmsEntityUpdate.QueueRepeat(it)
                }
                else -> null
            }

            AmsConstants.ENTITY_TRACK -> when (attrId) {
                AmsConstants.TRACK_ATTR_ARTIST -> AmsEntityUpdate.TrackArtist(value)
                AmsConstants.TRACK_ATTR_ALBUM -> AmsEntityUpdate.TrackAlbum(value)
                AmsConstants.TRACK_ATTR_TITLE -> AmsEntityUpdate.TrackTitle(value)
                AmsConstants.TRACK_ATTR_DURATION -> rawValue.toFloatOrNull()?.let {
                    AmsEntityUpdate.TrackDuration(it.coerceAtLeast(0f))
                }
                else -> null
            }

            else -> null
        }
    }

    fun applyUpdate(
        current: MediaPlaybackState,
        update: AmsEntityUpdate,
        nowMs: Long = System.currentTimeMillis(),
    ): MediaPlaybackState {
        val base = current.copy(amsAvailable = true, lastUpdatedAtMs = nowMs)
        return when (update) {
            is AmsEntityUpdate.PlayerName -> base.copy(playerName = update.name)
            is AmsEntityUpdate.PlaybackInfo -> base.copy(
                isPlaying = update.state == AmsConstants.PLAYBACK_PLAYING ||
                    update.state == AmsConstants.PLAYBACK_FAST_FORWARDING,
                playbackRate = update.rate,
                elapsedSec = update.elapsedSec,
                elapsedUpdatedAtMs = nowMs,
            )
            is AmsEntityUpdate.Volume -> base.copy(volume = update.level)
            is AmsEntityUpdate.QueueShuffle -> base.copy(shuffleMode = update.mode)
            is AmsEntityUpdate.QueueRepeat -> base.copy(repeatMode = update.mode)
            is AmsEntityUpdate.TrackArtist -> base.copy(artist = update.artist)
            is AmsEntityUpdate.TrackAlbum -> base.copy(album = update.album)
            is AmsEntityUpdate.TrackTitle -> {
                val trackChanged = update.title.isNotBlank() && update.title != current.title
                if (trackChanged) {
                    base.copy(title = update.title, elapsedSec = 0f, elapsedUpdatedAtMs = nowMs)
                } else {
                    base.copy(title = update.title)
                }
            }
            is AmsEntityUpdate.TrackDuration -> base.copy(durationSec = update.durationSec)
        }
    }

    private fun parsePlaybackInfo(csv: String): AmsEntityUpdate.PlaybackInfo? {
        val parts = csv.split(',')
        if (parts.isEmpty()) return null
        val state = parts[0].trim().toIntOrNull() ?: return null
        val rate = parts.getOrNull(1)?.trim()?.toFloatOrNull() ?: 1.0f
        val elapsed = parts.getOrNull(2)?.trim()?.toFloatOrNull()?.coerceAtLeast(0f) ?: 0f
        return AmsEntityUpdate.PlaybackInfo(state = state, rate = rate, elapsedSec = elapsed)
    }
}
