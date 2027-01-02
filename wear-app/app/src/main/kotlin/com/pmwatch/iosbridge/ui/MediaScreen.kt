package com.pmwatch.iosbridge.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.pmwatch.iosbridge.ams.AmsConstants
import com.pmwatch.iosbridge.ble.AncsBridgeService
import com.pmwatch.iosbridge.state.BridgeStateRepository
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private val PLAYER_BG = Color(0xFF000000)
private val PLAYER_SURFACE = Color(0xFF181C21)
private val SPOTIFY_GREEN = Color(0xFF1DB954)
private val PLAYER_MUTED = Color(0xFFA2ABB5)

private const val VOLUME_STEP_THRESHOLD_PX = 8f
private const val VOLUME_THROTTLE_MS = 115L
private const val VOLUME_OVERLAY_TIMEOUT_MS = 1500L

/**
 * Offline Bluetooth media controller backed by Apple Media Service (AMS).
 * Keeps the screen stationary so the Galaxy Watch6 Classic rotating bezel directly
 * adjusts iPhone playback volume (`VolumeUp` / `VolumeDown`) with live perimeter ring feedback.
 */
@Composable
fun MediaScreen(
    showBackButton: Boolean = true,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val media by BridgeStateRepository.mediaState.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }

    var tickNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var rotaryAccumPx by remember { mutableFloatStateOf(0f) }
    var lastVolumeCmdMs by remember { mutableLongStateOf(0L) }
    var volumeBadgeText by remember { mutableStateOf<String?>(null) }
    var volumeBadgeAtMs by remember { mutableLongStateOf(0L) }
    var optimisticVolume by remember { mutableFloatStateOf(0.5f) }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(media.volume) {
        if (media.volume in 0f..1f) {
            optimisticVolume = media.volume
        }
    }

    LaunchedEffect(media.isPlaying, media.elapsedUpdatedAtMs) {
        tickNowMs = System.currentTimeMillis()
        while (media.isPlaying) {
            delay(1000L)
            tickNowMs = System.currentTimeMillis()
        }
    }

    LaunchedEffect(volumeBadgeAtMs) {
        if (volumeBadgeAtMs > 0L) {
            delay(VOLUME_OVERLAY_TIMEOUT_MS)
            if (System.currentTimeMillis() - volumeBadgeAtMs >= VOLUME_OVERLAY_TIMEOUT_MS - 50L) {
                volumeBadgeText = null
            }
        }
    }

    fun dispatchVolumeStep(increase: Boolean) {
        val cmd = if (increase) AmsConstants.CMD_VOLUME_UP else AmsConstants.CMD_VOLUME_DOWN
        AncsBridgeService.sendMediaCommand(context, cmd)
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        val base = if (media.volume in 0f..1f) media.volume else optimisticVolume
        val next = (base + if (increase) 0.0625f else -0.0625f).coerceIn(0f, 1f)
        optimisticVolume = next
        val now = System.currentTimeMillis()
        volumeBadgeAtMs = now
        volumeBadgeText = if (media.volume in 0f..1f) {
            "Vol ${(next * 100f).roundToInt()}%"
        } else {
            if (increase) "Vol +" else "Vol -"
        }
    }

    val shownVolume = (if (media.volume in 0f..1f) media.volume else optimisticVolume).coerceIn(0f, 1f)
    val elapsed = media.currentElapsedSec(tickNowMs)
    val progress = if (media.durationSec > 0f) (elapsed / media.durationSec).coerceIn(0f, 1f) else 0f

    Scaffold(timeText = { TimeText() }) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PLAYER_BG)
                .onRotaryScrollEvent { event ->
                    val delta = event.verticalScrollPixels
                    if ((delta > 0f && rotaryAccumPx < 0f) || (delta < 0f && rotaryAccumPx > 0f)) {
                        rotaryAccumPx = 0f
                    }
                    rotaryAccumPx += delta
                    val now = System.currentTimeMillis()
                    if (abs(rotaryAccumPx) >= VOLUME_STEP_THRESHOLD_PX &&
                        now - lastVolumeCmdMs >= VOLUME_THROTTLE_MS
                    ) {
                        val up = rotaryAccumPx > 0f
                        rotaryAccumPx = 0f
                        lastVolumeCmdMs = now
                        dispatchVolumeStep(up)
                    }
                    true
                }
                .focusRequester(focusRequester)
                .focusable(),
        ) {
            // Perimeter volume arc matching the Watch6 Classic physical bezel
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 4.5.dp.toPx()
                val pad = stroke / 2f + 2.dp.toPx()
                val arcSize = Size(size.width - pad * 2f, size.height - pad * 2f)
                val topLeft = Offset(pad, pad)
                drawArc(
                    color = Color(0xFF1F242B),
                    startAngle = 140f,
                    sweepAngle = 260f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                if (shownVolume > 0f) {
                    drawArc(
                        color = if (volumeBadgeText != null) SPOTIFY_GREEN else SPOTIFY_GREEN.copy(alpha = 0.65f),
                        startAngle = 140f,
                        sweepAngle = 260f * shownVolume.coerceAtLeast(0.03f),
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Header: Player source or transient Volume pill
                if (volumeBadgeText != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(SPOTIFY_GREEN)
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = volumeBadgeText!!,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                        )
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (media.amsAvailable) SPOTIFY_GREEN else PLAYER_MUTED),
                        )
                        Text(
                            text = media.playerName.ifBlank {
                                if (media.amsAvailable) "Bluetooth iPhone" else "Aguardando Bluetooth"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (media.amsAvailable) SPOTIFY_GREEN else PLAYER_MUTED,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Track title + artist + progress bar
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (media.hasTrackMetadata) {
                            media.title.ifBlank { "Sem título" }
                        } else {
                            "Dê play no Spotify"
                        },
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (media.hasTrackMetadata) {
                            media.artist.ifBlank { media.album.ifBlank { "iPhone Offline" } }
                        } else {
                            "Controle offline + arco = volume"
                        },
                        fontSize = 11.sp,
                        color = PLAYER_MUTED,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (media.durationSec > 0f) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.78f)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Color(0xFF282E36)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progress)
                                    .height(3.dp)
                                    .background(SPOTIFY_GREEN),
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(0.78f),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(formatTrackSec(elapsed), fontSize = 9.sp, color = PLAYER_MUTED)
                            Text(formatTrackSec(media.durationSec), fontSize = 9.sp, color = PLAYER_MUTED)
                        }
                    }
                }

                // Transport buttons: Previous | Play/Pause | Next
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TransportButton(
                        symbol = "⏮",
                        sizeDp = 40,
                        bgColor = PLAYER_SURFACE,
                        contentColor = Color.White,
                        fontSize = 15,
                        onClick = { AncsBridgeService.sendMediaCommand(context, AmsConstants.CMD_PREVIOUS_TRACK) },
                    )
                    TransportButton(
                        symbol = if (media.isPlaying) "❚❚" else "▶",
                        sizeDp = 52,
                        bgColor = SPOTIFY_GREEN,
                        contentColor = Color.Black,
                        fontSize = 18,
                        onClick = { AncsBridgeService.sendMediaCommand(context, AmsConstants.CMD_TOGGLE_PLAY_PAUSE) },
                    )
                    TransportButton(
                        symbol = "⏭",
                        sizeDp = 40,
                        bgColor = PLAYER_SURFACE,
                        contentColor = Color.White,
                        fontSize = 15,
                        onClick = { AncsBridgeService.sendMediaCommand(context, AmsConstants.CMD_NEXT_TRACK) },
                    )
                }

                // Bottom micro bar: Vol - | Shuffle / Back | Vol +
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiniPillButton(
                        label = "−",
                        active = false,
                        onClick = { dispatchVolumeStep(false) },
                    )
                    if (showBackButton) {
                        MiniPillButton(
                            label = "Voltar",
                            active = false,
                            onClick = onBack,
                        )
                    } else {
                        MiniPillButton(
                            label = if (media.shuffleMode > 0) "Aleatório" else "Ordem",
                            active = media.shuffleMode > 0,
                            onClick = {
                                AncsBridgeService.sendMediaCommand(
                                    context,
                                    AmsConstants.CMD_ADVANCE_SHUFFLE_MODE,
                                )
                            },
                        )
                    }
                    MiniPillButton(
                        label = "+",
                        active = false,
                        onClick = { dispatchVolumeStep(true) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TransportButton(
    symbol: String,
    sizeDp: Int,
    bgColor: Color,
    contentColor: Color,
    fontSize: Int,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bgColor)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.Bold,
            color = contentColor,
        )
    }
}

@Composable
private fun MiniPillButton(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) SPOTIFY_GREEN.copy(alpha = 0.25f) else PLAYER_SURFACE)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (active) SPOTIFY_GREEN else Color.White,
        )
    }
}

private fun formatTrackSec(seconds: Float): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    val min = total / 60
    val sec = total % 60
    return "$min:${sec.toString().padStart(2, '0')}"
}
