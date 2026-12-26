package com.pmwatch.iosbridge

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pmwatch.iosbridge.notification.NotificationActionReceiver
import com.pmwatch.iosbridge.notification.WearNotificationHelper
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.ui.WhatsAppOverlayHost
import com.pmwatch.iosbridge.ui.WhatsAppRoute
import com.pmwatch.iosbridge.ui.theme.BridgeTheme
import com.pmwatch.iosbridge.whatsapp.MessagingPlatform
import com.pmwatch.iosbridge.whatsapp.ServerConfigStore
import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import java.util.Locale

/**
 * Shared standalone Wear OS activity host for messaging platforms ([WhatsAppActivity] and
 * [TelegramActivity]), handling ANCS deep-links, voice dictation, and config sharing.
 */
open class MessagingHostActivity(
    private val defaultPlatform: MessagingPlatform,
) : ComponentActivity() {

    private var voiceCallback: ((String) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeStateRepository.setServerConfig(ServerConfigStore.load(this))
        handleIncomingIntent(intent)

        setContent {
            val uiState by BridgeStateRepository.uiState.collectAsStateWithLifecycle()

            val voiceLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                val spoken = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                val cb = voiceCallback
                voiceCallback = null
                if (result.resultCode == RESULT_OK && spoken.isNotEmpty() && cb != null) {
                    cb(spoken)
                }
            }

            BridgeTheme {
                WhatsAppOverlayHost(
                    platform = defaultPlatform,
                    serverConfig = uiState.serverConfig,
                    initialRoute = WhatsAppRoute.CHATS,
                    pendingTarget = uiState.pendingWhatsAppTarget,
                    pendingAdbSetup = null,
                    onClearPendingTarget = {
                        BridgeStateRepository.setPendingWhatsAppTarget(null)
                    },
                    onDismissNotificationUid = { uid ->
                        NotificationActionReceiver.dismissNotification(this, uid)
                    },
                    onSaveServerConfig = { updated ->
                        ServerConfigStore.save(this, updated)
                        BridgeStateRepository.setServerConfig(updated)
                    },
                    onAcceptAdbSetup = {},
                    onDismissAdbSetup = {},
                    onRequestVoiceInput = { callback ->
                        voiceCallback = callback
                        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                            )
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale("pt", "BR").toLanguageTag())
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "Fale sua resposta")
                        }
                        runCatching {
                            voiceLauncher.launch(speechIntent)
                        }.onFailure {
                            voiceCallback = null
                            BridgeStateRepository.log("Ditado por voz indisponível neste relógio", isError = true)
                        }
                    },
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        BridgeStateRepository.setServerConfig(ServerConfigStore.load(this))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        val msgTitle = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_TITLE)
        if (!msgTitle.isNullOrBlank()) {
            val rawUid = intent.getIntExtra(WearNotificationHelper.EXTRA_WHATSAPP_UID, Int.MIN_VALUE)
            val platformName = intent.getStringExtra(WearNotificationHelper.EXTRA_MESSAGING_PLATFORM)
            val platform = MessagingPlatform.entries.firstOrNull { it.name == platformName } ?: defaultPlatform
            BridgeStateRepository.setPendingWhatsAppTarget(
                WhatsAppNotificationTarget(
                    platform = platform,
                    notificationUid = rawUid.takeIf { it != Int.MIN_VALUE },
                    title = msgTitle,
                    subtitle = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_SUBTITLE).orEmpty(),
                    message = intent.getStringExtra(WearNotificationHelper.EXTRA_WHATSAPP_MESSAGE).orEmpty(),
                ),
            )
            intent.removeExtra(WearNotificationHelper.EXTRA_WHATSAPP_TITLE)
        }
    }
}
