package com.pmwatch.iosbridge

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.pmwatch.iosbridge.model.ActiveIncomingCall
import com.pmwatch.iosbridge.notification.NotificationActionReceiver
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.ui.theme.BridgeTheme

/**
 * Full-screen Wear OS call overlay shown over lockscreen for incoming iPhone ANCS calls,
 * offering direct Answer (`ACTION_ID_POSITIVE`) and Decline (`ACTION_ID_NEGATIVE`) actions.
 */
class IncomingCallActivity : ComponentActivity() {
    private var targetCallUid by mutableIntStateOf(Int.MIN_VALUE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetCallUid = intent?.getIntExtra(EXTRA_CALL_UID, Int.MIN_VALUE) ?: Int.MIN_VALUE

        setContent {
            BridgeTheme {
                val activeCall by BridgeStateRepository.activeIncomingCall.collectAsStateWithLifecycle()
                LaunchedEffect(activeCall, targetCallUid) {
                    val call = activeCall
                    if (call == null || (targetCallUid != Int.MIN_VALUE && call.uid != targetCallUid)) {
                        finish()
                    }
                }
                val currentCall = activeCall
                if (currentCall != null) {
                    IncomingCallScreen(
                        call = currentCall,
                        onAnswer = {
                            NotificationActionReceiver.answerIncomingCall(this, currentCall.uid)
                            finish()
                        },
                        onDecline = {
                            NotificationActionReceiver.dismissNotification(this, currentCall.uid)
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newUid = intent.getIntExtra(EXTRA_CALL_UID, Int.MIN_VALUE)
        if (newUid != Int.MIN_VALUE) {
            targetCallUid = newUid
        }
    }

    companion object {
        const val EXTRA_CALL_UID = "extra_call_uid"
    }
}

@Composable
private fun IncomingCallScreen(
    call: ActiveIncomingCall,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
) {
    val pulseTransition = rememberInfiniteTransition(label = "call_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 650),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_scale",
    )

    Scaffold(timeText = { TimeText() }) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF162A22), Color(0xFF0A0E12)),
                    ),
                )
                .padding(horizontal = 20.dp, vertical = 28.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = call.appName,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF8BE0B0),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = call.callerName,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = call.subtitle,
                        fontSize = 11.sp,
                        color = Color(0xFFB4C2CC),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CallRoundButton(
                        symbol = "✕",
                        label = if (call.hasNegativeAction) "Recusar" else "Fechar",
                        bgColor = Color(0xFFE53935),
                        scale = 1f,
                        onClick = onDecline,
                    )
                    if (call.hasPositiveAction) {
                        CallRoundButton(
                            symbol = "✓",
                            label = "Atender",
                            bgColor = Color(0xFF25D366),
                            scale = pulseScale,
                            onClick = onAnswer,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CallRoundButton(
    symbol: String,
    label: String,
    bgColor: Color,
    scale: Float,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(bgColor)
                .clickable(onClick = onClick),
        ) {
            Text(
                text = symbol,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            color = Color(0xFFDDE6EC),
        )
    }
}
