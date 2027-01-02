package com.pmwatch.iosbridge.ams

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class AmsProtocolTest {

    @Test
    fun `subscription commands encode expected entity and attribute ids`() {
        assertArrayEquals(byteArrayOf(0, 0, 1, 2), AmsProtocol.buildSubscribePlayerCommand())
        assertArrayEquals(byteArrayOf(2, 0, 1, 2, 3), AmsProtocol.buildSubscribeTrackCommand())
        assertArrayEquals(byteArrayOf(1, 2, 3), AmsProtocol.buildSubscribeQueueCommand())
        assertArrayEquals(byteArrayOf(5), AmsProtocol.buildRemoteCommand(AmsConstants.CMD_VOLUME_UP))
    }

    @Test
    fun `parseEntityUpdate decodes player playback, volume, and track metadata`() {
        val namePacket = byteArrayOf(0, 0, 0) + "Spotify".toByteArray(StandardCharsets.UTF_8)
        val u1 = AmsProtocol.parseEntityUpdate(namePacket) as AmsEntityUpdate.PlayerName
        assertEquals("Spotify", u1.name)

        val playbackPacket = byteArrayOf(0, 1, 0) + "1,1.000,45.5".toByteArray(StandardCharsets.UTF_8)
        val u2 = AmsProtocol.parseEntityUpdate(playbackPacket) as AmsEntityUpdate.PlaybackInfo
        assertEquals(AmsConstants.PLAYBACK_PLAYING, u2.state)
        assertEquals(1.0f, u2.rate, 0.01f)
        assertEquals(45.5f, u2.elapsedSec, 0.01f)

        val volPacket = byteArrayOf(0, 2, 0) + "0.625".toByteArray(StandardCharsets.UTF_8)
        val u3 = AmsProtocol.parseEntityUpdate(volPacket) as AmsEntityUpdate.Volume
        assertEquals(0.625f, u3.level, 0.001f)

        val titlePacket = byteArrayOf(2, 2, 0) + "Bohemian Rhapsody".toByteArray(StandardCharsets.UTF_8)
        val u4 = AmsProtocol.parseEntityUpdate(titlePacket) as AmsEntityUpdate.TrackTitle
        assertEquals("Bohemian Rhapsody", u4.title)

        val truncArtist = byteArrayOf(2, 0, 1) + "Queen".toByteArray(StandardCharsets.UTF_8)
        val u5 = AmsProtocol.parseEntityUpdate(truncArtist) as AmsEntityUpdate.TrackArtist
        assertEquals("Queen...", u5.artist)
    }

    @Test
    fun `applyUpdate tracks playing elapsed time and resets on track change`() {
        var state = MediaPlaybackState()
        state = AmsProtocol.applyUpdate(state, AmsEntityUpdate.TrackTitle("Song A"), nowMs = 1_000L)
        state = AmsProtocol.applyUpdate(state, AmsEntityUpdate.TrackDuration(180f), nowMs = 1_000L)
        state = AmsProtocol.applyUpdate(
            state,
            AmsEntityUpdate.PlaybackInfo(AmsConstants.PLAYBACK_PLAYING, 1.0f, 30f),
            nowMs = 1_000L,
        )

        assertTrue(state.isPlaying)
        assertEquals(35.0f, state.currentElapsedSec(nowMs = 6_000L), 0.05f)

        state = AmsProtocol.applyUpdate(
            state,
            AmsEntityUpdate.PlaybackInfo(AmsConstants.PLAYBACK_PAUSED, 0f, 40f),
            nowMs = 11_000L,
        )
        assertFalse(state.isPlaying)
        assertEquals(40.0f, state.currentElapsedSec(nowMs = 20_000L), 0.05f)

        state = AmsProtocol.applyUpdate(state, AmsEntityUpdate.TrackTitle("Song B"), nowMs = 21_000L)
        assertEquals(0f, state.elapsedSec, 0.01f)
    }

    @Test
    fun `parseSupportedCommands decodes unsigned command bytes`() {
        val parsed = AmsProtocol.parseSupportedCommands(byteArrayOf(0, 1, 2, 3, 4, 5, 6))
        assertTrue(AmsConstants.CMD_NEXT_TRACK in parsed)
        assertTrue(AmsConstants.CMD_VOLUME_UP in parsed)
        assertTrue(AmsConstants.CMD_VOLUME_DOWN in parsed)
        assertEquals(7, parsed.size)
    }
}
