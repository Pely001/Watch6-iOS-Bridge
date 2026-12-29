package com.pmwatch.iosbridge.ui

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.SwipeToDismissBox
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.ToggleChipDefaults
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import com.pmwatch.iosbridge.R
import com.pmwatch.iosbridge.whatsapp.MessagingPlatform
import com.pmwatch.iosbridge.whatsapp.WhatsAppApiClient
import com.pmwatch.iosbridge.whatsapp.WhatsAppChat
import com.pmwatch.iosbridge.whatsapp.WhatsAppMessage
import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

internal enum class WhatsAppRoute {
    CHATS,
    THREAD,
    KEYBOARD_INPUT,
    PAIR,
    TELEGRAM_AUTH,
    SERVER_SETTINGS,
}

private data class KeyboardInputRequest(
    val title: String,
    val initialValue: String,
    val placeholder: String,
    val confirmLabel: String,
    val keyboardType: KeyboardType,
    val onConfirm: (String) -> Unit,
)

private val QUICK_REPLIES = listOf(
    "Ok!",
    "Já te respondo",
    "Estou ocupado agora",
    "Te ligo já",
    "Sim",
    "Não",
)

private val WA_BG = Color(0xFF000000)
private val WA_SURFACE = Color(0xFF1F2C34)
private val WA_BUBBLE_OUT = Color(0xFF005C4B)
private val WA_BUBBLE_IN = Color(0xFF202C33)
private val WA_GREEN = Color(0xFF25D366)
private val WA_TEAL = Color(0xFF00A884)
private val WA_SUBTEXT = Color(0xFF8696A0)

private val AVATAR_PALETTE = listOf(
    Color(0xFF00A884),
    Color(0xFF34B7F1),
    Color(0xFF7E57C2),
    Color(0xFFEC407A),
    Color(0xFFFF7043),
    Color(0xFF26A69A),
)

@Composable
internal fun WhatsAppOverlayHost(
    platform: MessagingPlatform = MessagingPlatform.WHATSAPP,
    serverConfig: WhatsAppServerConfig,
    initialRoute: WhatsAppRoute,
    pendingTarget: WhatsAppNotificationTarget?,
    pendingAdbSetup: Pair<String, String>?,
    onClearPendingTarget: () -> Unit,
    onDismissNotificationUid: (Int) -> Unit,
    onSaveServerConfig: (WhatsAppServerConfig) -> Unit,
    onAcceptAdbSetup: () -> Unit,
    onDismissAdbSetup: () -> Unit,
    onRequestVoiceInput: ((String) -> Unit) -> Unit,
    onClose: () -> Unit,
) {
    var activePlatform by remember(platform) { mutableStateOf(platform) }
    var route by remember(initialRoute) { mutableStateOf(initialRoute) }
    var previousRoute by remember(initialRoute) { mutableStateOf(initialRoute) }
    var keyboardRequest by remember { mutableStateOf<KeyboardInputRequest?>(null) }

    var status by remember { mutableStateOf<WhatsAppServerStatus?>(null) }
    var chats by remember { mutableStateOf<List<WhatsAppChat>>(emptyList()) }
    var candidateChats by remember { mutableStateOf<List<WhatsAppChat>>(emptyList()) }
    var selectedChat by remember { mutableStateOf<WhatsAppChat?>(null) }
    var messages by remember { mutableStateOf<List<WhatsAppMessage>>(emptyList()) }
    var activeNotificationUid by remember { mutableStateOf<Int?>(null) }

    var isLoading by remember { mutableStateOf(false) }
    var transcribingMessageIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var infoMsg by remember { mutableStateOf<String?>(null) }

    var draftReplyText by remember { mutableStateOf("") }
    var pendingClientMsgId by remember { mutableStateOf(UUID.randomUUID().toString()) }
    var pairPhoneDraft by remember { mutableStateOf("") }
    var tgPhoneDraft by remember { mutableStateOf("") }
    var tgCodeDraft by remember { mutableStateOf("") }
    var tgPasswordDraft by remember { mutableStateOf("") }
    var settingsDraft by remember(serverConfig) { mutableStateOf(serverConfig) }

    val scope = rememberCoroutineScope()

    fun openKeyboardInput(req: KeyboardInputRequest) {
        previousRoute = route
        keyboardRequest = req
        route = WhatsAppRoute.KEYBOARD_INPUT
    }

    fun refreshChats(targetPlatform: MessagingPlatform = activePlatform) {
        if (!serverConfig.isConfigured) {
            errorMsg = "Configure a URL e o Token do servidor."
            return
        }
        scope.launch {
            isLoading = true
            errorMsg = null
            val st = WhatsAppApiClient.fetchStatus(serverConfig, targetPlatform).getOrNull()
            if (st != null) status = st
            if (st == null || st.state == "connected") {
                WhatsAppApiClient.fetchChats(serverConfig, limit = 15, platform = targetPlatform)
                    .onSuccess { chats = it }
                    .onFailure {
                        if (st?.state != "not_configured" && st?.state != "needs_auth") {
                            errorMsg = it.message ?: "Erro ao carregar chats"
                        }
                    }
            } else {
                chats = emptyList()
            }
            isLoading = false
        }
    }

    fun openChat(chat: WhatsAppChat, targetPlatform: MessagingPlatform = activePlatform) {
        selectedChat = chat
        route = WhatsAppRoute.THREAD
        scope.launch {
            isLoading = true
            errorMsg = null
            WhatsAppApiClient.fetchMessages(serverConfig, chat.jid, limit = 20, platform = targetPlatform)
                .onSuccess { messages = it }
                .onFailure { errorMsg = it.message ?: "Erro ao carregar mensagens" }
            isLoading = false
        }
    }

    fun sendTextReply(textToSend: String) {
        val chat = selectedChat ?: return
        val clean = textToSend.trim()
        if (clean.isBlank()) return
        val targetPlatform = activePlatform
        scope.launch {
            isLoading = true
            errorMsg = null
            infoMsg = null
            WhatsAppApiClient.sendMessage(
                config = serverConfig,
                chatJid = chat.jid,
                text = clean,
                clientMsgId = pendingClientMsgId,
                platform = targetPlatform,
            ).onSuccess {
                pendingClientMsgId = UUID.randomUUID().toString()
                draftReplyText = ""
                val uidToDismiss = activeNotificationUid
                if (uidToDismiss != null && serverConfig.markReadOnReply) {
                    onDismissNotificationUid(uidToDismiss)
                    activeNotificationUid = null
                }
                openChat(chat, targetPlatform)
                // Re-fetch shortly to pick up ✓✓ delivery/read receipts.
                scope.launch {
                    delay(1800)
                    if (route == WhatsAppRoute.THREAD && selectedChat?.jid == chat.jid) {
                        WhatsAppApiClient.fetchMessages(serverConfig, chat.jid, limit = 20, platform = targetPlatform)
                            .onSuccess { messages = it }
                    }
                }
            }.onFailure {
                errorMsg = it.message ?: "Falha ao enviar"
            }
            isLoading = false
        }
    }

    fun transcribeAudioMessage(messageId: String, chatJid: String) {
        if (!serverConfig.isConfigured || messageId in transcribingMessageIds) return
        val targetPlatform = activePlatform
        scope.launch {
            transcribingMessageIds = transcribingMessageIds + messageId
            errorMsg = null
            WhatsAppApiClient.transcribeMessage(
                config = serverConfig,
                messageId = messageId,
                chatJid = chatJid,
                platform = targetPlatform,
            )
                .onSuccess { result ->
                    messages = messages.map { msg ->
                        if (msg.id == messageId) {
                            msg.copy(transcript = result.transcript)
                        } else {
                            msg
                        }
                    }
                }
                .onFailure {
                    errorMsg = it.message ?: "Falha ao transcrever áudio"
                }
            transcribingMessageIds = transcribingMessageIds - messageId
        }
    }

    LaunchedEffect(pendingTarget) {
        val target = pendingTarget ?: return@LaunchedEffect
        activePlatform = target.platform
        activeNotificationUid = target.notificationUid

        if (!serverConfig.isConfigured) {
            onClearPendingTarget()
            route = WhatsAppRoute.SERVER_SETTINGS
            errorMsg = "Configure o servidor para responder."
            return@LaunchedEffect
        }

        isLoading = true
        errorMsg = null
        candidateChats = emptyList()
        val resolveRes = WhatsAppApiClient.resolveAncs(
            config = serverConfig,
            title = target.title,
            subtitle = target.subtitle,
            message = target.message,
            platform = target.platform,
        )
        onClearPendingTarget()

        resolveRes.onSuccess { res ->
            when {
                res.match == "exact" && res.candidates.isNotEmpty() -> {
                    openChat(res.candidates.first(), target.platform)
                }
                res.candidates.isNotEmpty() -> {
                    candidateChats = res.candidates
                    route = WhatsAppRoute.CHATS
                    refreshChats(target.platform)
                }
                else -> {
                    route = WhatsAppRoute.CHATS
                    infoMsg = "Selecione: ${target.title}"
                    refreshChats(target.platform)
                }
            }
        }.onFailure {
            route = WhatsAppRoute.CHATS
            errorMsg = it.message ?: "Erro ao localizar conversa"
            refreshChats(target.platform)
        }
        isLoading = false
    }

    LaunchedEffect(route, activePlatform, serverConfig) {
        if (route == WhatsAppRoute.CHATS && pendingTarget == null && chats.isEmpty() && serverConfig.isConfigured) {
            refreshChats(activePlatform)
        }
    }

    val handleBack: () -> Unit = {
        infoMsg = null
        errorMsg = null
        when (route) {
            WhatsAppRoute.KEYBOARD_INPUT -> route = previousRoute
            WhatsAppRoute.THREAD -> route = WhatsAppRoute.CHATS
            WhatsAppRoute.PAIR -> route = WhatsAppRoute.SERVER_SETTINGS
            WhatsAppRoute.TELEGRAM_AUTH -> route = WhatsAppRoute.CHATS
            WhatsAppRoute.SERVER_SETTINGS -> {
                if (initialRoute == WhatsAppRoute.SERVER_SETTINGS) {
                    onClose()
                } else {
                    route = WhatsAppRoute.CHATS
                }
            }
            WhatsAppRoute.CHATS -> onClose()
        }
    }

    BackHandler(onBack = handleBack)
    SwipeToDismissBox(onDismissed = handleBack) { isBackground ->
        if (isBackground) {
            Box(modifier = Modifier.fillMaxSize().background(WA_BG))
        } else {
            when (route) {
                WhatsAppRoute.CHATS -> WhatsAppChatsScreen(
                    platform = activePlatform,
                    serverConfig = serverConfig,
                    status = status,
                    chats = chats,
                    candidateChats = candidateChats,
                    isLoading = isLoading,
                    errorMsg = errorMsg,
                    infoMsg = infoMsg,
                    onRefresh = { refreshChats(activePlatform) },
                    onOpenChat = { openChat(it, activePlatform) },
                    onOpenAuth = {
                        route = if (activePlatform == MessagingPlatform.TELEGRAM) {
                            WhatsAppRoute.TELEGRAM_AUTH
                        } else {
                            WhatsAppRoute.PAIR
                        }
                    },
                    onOpenSettings = { route = WhatsAppRoute.SERVER_SETTINGS },
                    onBack = handleBack,
                )

                WhatsAppRoute.THREAD -> {
                    val chat = selectedChat
                    if (chat == null) {
                        route = WhatsAppRoute.CHATS
                    } else {
                        WhatsAppThreadScreen(
                            platform = activePlatform,
                            chat = chat,
                            messages = messages,
                            draftText = draftReplyText,
                            isLoading = isLoading,
                            transcribingIds = transcribingMessageIds,
                            errorMsg = errorMsg,
                            infoMsg = infoMsg,
                            onRefresh = { openChat(chat, activePlatform) },
                            onTranscribeMessage = { msgId -> transcribeAudioMessage(msgId, chat.jid) },
                            onVoiceReply = {
                                onRequestVoiceInput { recognized ->
                                    if (recognized.isNotBlank()) {
                                        pendingClientMsgId = UUID.randomUUID().toString()
                                        draftReplyText = recognized
                                    }
                                }
                            },
                            onKeyboardReply = {
                                openKeyboardInput(
                                    KeyboardInputRequest(
                                        title = chat.name,
                                        initialValue = draftReplyText,
                                        placeholder = "Mensagem...",
                                        confirmLabel = "Enviar",
                                        keyboardType = KeyboardType.Text,
                                        onConfirm = { typed ->
                                            pendingClientMsgId = UUID.randomUUID().toString()
                                            route = WhatsAppRoute.THREAD
                                            sendTextReply(typed)
                                        },
                                    ),
                                )
                            },
                            onSendDraft = { sendTextReply(draftReplyText) },
                            onDiscardDraft = { draftReplyText = "" },
                            onQuickReply = { phrase ->
                                pendingClientMsgId = UUID.randomUUID().toString()
                                sendTextReply(phrase)
                            },
                            onBack = handleBack,
                        )
                    }
                }

                WhatsAppRoute.KEYBOARD_INPUT -> {
                    val req = keyboardRequest
                    if (req == null) {
                        route = previousRoute
                    } else {
                        WearKeyboardInputScreen(
                            request = req,
                            onCancel = handleBack,
                        )
                    }
                }

                WhatsAppRoute.PAIR -> WhatsAppPairScreen(
                    serverConfig = serverConfig,
                    phone = pairPhoneDraft,
                    onEditPhone = {
                        openKeyboardInput(
                            KeyboardInputRequest(
                                title = "DDI + DDD + Número",
                                initialValue = pairPhoneDraft,
                                placeholder = "5511999999999",
                                confirmLabel = "OK",
                                keyboardType = KeyboardType.Phone,
                                onConfirm = { typed ->
                                    pairPhoneDraft = typed.filter { it.isDigit() }
                                    route = WhatsAppRoute.PAIR
                                },
                            ),
                        )
                    },
                    onSuccess = {
                        refreshChats(MessagingPlatform.WHATSAPP)
                        route = WhatsAppRoute.CHATS
                    },
                    onBack = handleBack,
                )

                WhatsAppRoute.TELEGRAM_AUTH -> TelegramAuthScreen(
                    serverConfig = serverConfig,
                    initialState = status?.state ?: "needs_auth",
                    phone = tgPhoneDraft,
                    code = tgCodeDraft,
                    password = tgPasswordDraft,
                    onEditPhone = {
                        openKeyboardInput(
                            KeyboardInputRequest(
                                title = "Número Telegram (+DDI)",
                                initialValue = tgPhoneDraft,
                                placeholder = "+5581999999999",
                                confirmLabel = "OK",
                                keyboardType = KeyboardType.Phone,
                                onConfirm = { typed ->
                                    val digits = typed.filter { it.isDigit() }
                                    tgPhoneDraft = if (digits.isNotEmpty()) "+$digits" else ""
                                    route = WhatsAppRoute.TELEGRAM_AUTH
                                },
                            ),
                        )
                    },
                    onEditCode = {
                        openKeyboardInput(
                            KeyboardInputRequest(
                                title = "Código Telegram",
                                initialValue = tgCodeDraft,
                                placeholder = "12345",
                                confirmLabel = "OK",
                                keyboardType = KeyboardType.Phone,
                                onConfirm = { typed ->
                                    tgCodeDraft = typed.filter { it.isDigit() }
                                    route = WhatsAppRoute.TELEGRAM_AUTH
                                },
                            ),
                        )
                    },
                    onEditPassword = {
                        openKeyboardInput(
                            KeyboardInputRequest(
                                title = "Senha 2FA Telegram",
                                initialValue = tgPasswordDraft,
                                placeholder = "Senha da nuvem",
                                confirmLabel = "OK",
                                keyboardType = KeyboardType.Text,
                                onConfirm = { typed ->
                                    tgPasswordDraft = typed
                                    route = WhatsAppRoute.TELEGRAM_AUTH
                                },
                            ),
                        )
                    },
                    onSuccess = {
                        tgCodeDraft = ""
                        tgPasswordDraft = ""
                        refreshChats(MessagingPlatform.TELEGRAM)
                        route = WhatsAppRoute.CHATS
                    },
                    onBack = handleBack,
                )

                WhatsAppRoute.SERVER_SETTINGS -> WhatsAppServerSettingsScreen(
                    draft = settingsDraft,
                    pendingAdbSetup = pendingAdbSetup,
                    onUpdateDraft = { transform ->
                        settingsDraft = transform(settingsDraft)
                    },
                    onSave = { updated ->
                        settingsDraft = updated
                        onSaveServerConfig(updated)
                        refreshChats()
                    },
                    onAcceptAdbSetup = onAcceptAdbSetup,
                    onDismissAdbSetup = onDismissAdbSetup,
                    onEditField = { title, current, type, onApply ->
                        openKeyboardInput(
                            KeyboardInputRequest(
                                title = title,
                                initialValue = current,
                                placeholder = title,
                                confirmLabel = "OK",
                                keyboardType = type,
                                onConfirm = { typed ->
                                    onApply(typed)
                                    route = WhatsAppRoute.SERVER_SETTINGS
                                },
                            ),
                        )
                    },
                    onOpenPair = { route = WhatsAppRoute.PAIR },
                    onBack = handleBack,
                )
            }
        }
    }
}

@Composable
private fun WhatsAppChatsScreen(
    platform: MessagingPlatform,
    serverConfig: WhatsAppServerConfig,
    status: WhatsAppServerStatus?,
    chats: List<WhatsAppChat>,
    candidateChats: List<WhatsAppChat>,
    isLoading: Boolean,
    errorMsg: String?,
    infoMsg: String?,
    onRefresh: () -> Unit,
    onOpenChat: (WhatsAppChat) -> Unit,
    onOpenAuth: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val accentColor = Color(platform.accentColorHex)
    val bubbleOutColor = Color(platform.bubbleOutHex)
    val iconRes = if (platform == MessagingPlatform.TELEGRAM) {
        R.drawable.ic_app_telegram
    } else {
        R.drawable.ic_app_whatsapp
    }
    val needsAuthAction = !serverConfig.isConfigured ||
        status?.state == "needs_pairing" ||
        status?.state == "logged_out" ||
        status?.state == "needs_auth" ||
        status?.state == "waiting_code" ||
        status?.state == "waiting_password"

    WearListContainer {
        item(key = "wa_brand_header") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.padding(bottom = 2.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                ) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = if (platform == MessagingPlatform.WHATSAPP) Color.Black else Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = platform.label,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                Spacer(modifier = Modifier.width(6.dp))
                val dotColor = when (status?.state) {
                    "connected" -> accentColor
                    "needs_pairing", "connecting", "needs_auth", "waiting_code", "waiting_password" -> Color(0xFFFFB74D)
                    "logged_out", "not_configured" -> Color(0xFFFF5252)
                    else -> WA_SUBTEXT
                }
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
        }

        if (status?.state == "not_configured") {
            item(key = "tg_not_cfg") {
                StatusBanner(
                    text = "Defina TELEGRAM_API_ID e TELEGRAM_API_HASH no .env do servidor.",
                    isError = true,
                )
            }
        } else if (needsAuthAction) {
            item(key = "wa_action_needed") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = if (!serverConfig.isConfigured) onOpenSettings else onOpenAuth,
                    label = {
                        Text(
                            text = when {
                                !serverConfig.isConfigured -> "Configurar Servidor"
                                platform == MessagingPlatform.TELEGRAM -> "Conectar Telegram"
                                else -> "Parear (8 dígitos)"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = bubbleOutColor,
                        contentColor = Color.White,
                    ),
                )
            }
        }

        if (!infoMsg.isNullOrBlank()) {
            item(key = "wa_info") { StatusBanner(text = infoMsg, isError = false) }
        }
        if (!errorMsg.isNullOrBlank()) {
            item(key = "wa_err") { StatusBanner(text = errorMsg, isError = true) }
        }

        if (candidateChats.isNotEmpty()) {
            item(key = "wa_cand_title") {
                Text(
                    text = "Da notificação",
                    fontSize = 11.sp,
                    color = accentColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            items(candidateChats, key = { "cand_${it.jid}" }) { chat ->
                WhatsAppChatRow(chat = chat, highlight = true, accentColor = accentColor, onClick = { onOpenChat(chat) })
            }
        }

        if (chats.isEmpty() && !isLoading) {
            item(key = "wa_empty") {
                Text(
                    text = if (serverConfig.isConfigured) {
                        "Sem conversas recentes ainda."
                    } else {
                        "Configure o servidor abaixo."
                    },
                    fontSize = 11.sp,
                    color = WA_SUBTEXT,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        } else {
            items(chats, key = { "chat_${it.jid}" }) { chat ->
                WhatsAppChatRow(chat = chat, highlight = false, accentColor = accentColor, onClick = { onOpenChat(chat) })
            }
        }

        item(key = "wa_footer_controls") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                CompactChip(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    label = { Text(if (isLoading) "..." else "Atualizar", fontSize = 11.sp) },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = WA_SURFACE,
                        contentColor = Color.White,
                    ),
                )
                CompactChip(
                    onClick = onOpenSettings,
                    label = { Text("Ajustes", fontSize = 11.sp) },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = WA_SURFACE,
                        contentColor = Color.White,
                    ),
                )
                CompactChip(
                    onClick = onBack,
                    label = { Text("Sair", fontSize = 11.sp) },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = WA_SURFACE,
                        contentColor = WA_SUBTEXT,
                    ),
                )
            }
        }
    }
}

@Composable
private fun WhatsAppChatRow(
    chat: WhatsAppChat,
    highlight: Boolean,
    accentColor: Color = WA_GREEN,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val bgColor = if (highlight) Color(0xFF122B24) else Color(0xFF111B21)
    val hasUnread = chat.unreadCount > 0

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bgColor)
            .then(
                if (highlight) Modifier.border(1.dp, accentColor.copy(alpha = 0.65f), shape) else Modifier,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatAvatar(name = chat.name, isGroup = chat.isGroup, sizeDp = 32)
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = chat.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (chat.lastTimestamp > 0) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = formatUnixTime(chat.lastTimestamp),
                        fontSize = 9.sp,
                        color = if (hasUnread) accentColor else WA_SUBTEXT,
                        fontWeight = if (hasUnread) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
            Spacer(modifier = Modifier.height(1.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = chat.lastMessagePreview.ifBlank { "Sem mensagens" },
                    fontSize = 11.sp,
                    color = if (hasUnread) Color(0xFFD1D7DB) else WA_SUBTEXT,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hasUnread) {
                    Spacer(modifier = Modifier.width(5.dp))
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(accentColor)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = if (chat.unreadCount > 99) "99+" else chat.unreadCount.toString(),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WhatsAppThreadScreen(
    platform: MessagingPlatform,
    chat: WhatsAppChat,
    messages: List<WhatsAppMessage>,
    draftText: String,
    isLoading: Boolean,
    transcribingIds: Set<String>,
    errorMsg: String?,
    infoMsg: String?,
    onRefresh: () -> Unit,
    onTranscribeMessage: (String) -> Unit,
    onVoiceReply: () -> Unit,
    onKeyboardReply: () -> Unit,
    onSendDraft: () -> Unit,
    onDiscardDraft: () -> Unit,
    onQuickReply: (String) -> Unit,
    onBack: () -> Unit,
) {
    val accentColor = Color(platform.accentColorHex)
    val tealColor = Color(platform.tealColorHex)
    val bubbleOutColor = Color(platform.bubbleOutHex)
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            // Scroll to show latest messages and the reply controls right below them.
            val targetIdx = (messages.size).coerceAtLeast(0)
            listState.scrollToItem(targetIdx)
        }
    }

    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WA_BG)
                .onRotaryScrollEvent { event ->
                    coroutineScope.launch {
                        listState.scrollBy(event.verticalScrollPixels)
                    }
                    true
                }
                .focusRequester(focusRequester)
                .focusable(),
            state = listState,
            contentPadding = PaddingValues(top = 26.dp, bottom = 36.dp, start = 10.dp, end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "thread_header") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 2.dp),
                ) {
                    ChatAvatar(name = chat.name, isGroup = chat.isGroup, sizeDp = 24)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = chat.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (messages.isEmpty() && !isLoading) {
                item(key = "thread_empty") {
                    Text(
                        text = "Sem mensagens em cache.",
                        fontSize = 11.sp,
                        color = WA_SUBTEXT,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            } else {
                items(messages, key = { "msg_${it.id}_${it.timestamp}" }) { msg ->
                    WhatsAppBubble(
                        msg = msg,
                        isGroup = chat.isGroup,
                        bubbleOutColor = bubbleOutColor,
                        accentColor = accentColor,
                        isTranscribing = msg.id in transcribingIds,
                        onTranscribe = if (msg.canTranscribe && msg.transcript.isBlank()) {
                            { onTranscribeMessage(msg.id) }
                        } else {
                            null
                        },
                    )
                }
            }

            if (!infoMsg.isNullOrBlank()) {
                item(key = "thread_info") { StatusBanner(infoMsg, isError = false) }
            }
            if (!errorMsg.isNullOrBlank()) {
                item(key = "thread_err") { StatusBanner(errorMsg, isError = true) }
            }

            if (draftText.isNotBlank()) {
                item(key = "thread_draft_preview") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(bubbleOutColor)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = draftText,
                            fontSize = 12.sp,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactChip(
                                onClick = onSendDraft,
                                enabled = !isLoading,
                                label = { Text(if (isLoading) "..." else "Enviar", fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                                colors = ChipDefaults.chipColors(backgroundColor = accentColor, contentColor = Color.Black),
                            )
                            CompactChip(
                                onClick = onDiscardDraft,
                                label = { Text("Limpar", fontSize = 11.sp) },
                                colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                            )
                        }
                    }
                }
            }

            item(key = "thread_reply_bar") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Chip(
                        onClick = onVoiceReply,
                        enabled = !isLoading,
                        label = { Text("Voz", fontSize = 12.sp, fontWeight = FontWeight.Bold) },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = accentColor,
                            contentColor = Color.Black,
                        ),
                    )
                    Chip(
                        onClick = onKeyboardReply,
                        enabled = !isLoading,
                        label = { Text("Teclado", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = tealColor,
                            contentColor = Color.White,
                        ),
                    )
                }
            }

            item(key = "thread_qr_title") {
                Text(
                    text = "Respostas rápidas",
                    fontSize = 10.sp,
                    color = WA_SUBTEXT,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            items(QUICK_REPLIES, key = { "qr_$it" }) { phrase ->
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onQuickReply(phrase) },
                    enabled = !isLoading,
                    label = {
                        Text(
                            text = phrase,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color.White,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = WA_SURFACE,
                        contentColor = Color.White,
                    ),
                )
            }

            item(key = "thread_footer") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    CompactChip(
                        onClick = onRefresh,
                        enabled = !isLoading,
                        label = { Text(if (isLoading) "..." else "Atualizar", fontSize = 11.sp) },
                        colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                    )
                    CompactChip(
                        onClick = onBack,
                        label = { Text("Chats", fontSize = 11.sp) },
                        colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = WA_SUBTEXT),
                    )
                }
            }
        }
    }
}

@Composable
private fun WhatsAppBubble(
    msg: WhatsAppMessage,
    isGroup: Boolean,
    bubbleOutColor: Color = WA_BUBBLE_OUT,
    accentColor: Color = WA_GREEN,
    isTranscribing: Boolean = false,
    onTranscribe: (() -> Unit)? = null,
) {
    val bgColor = if (msg.fromMe) bubbleOutColor else WA_BUBBLE_IN
    val align = if (msg.fromMe) Alignment.End else Alignment.Start
    val bubbleShape = RoundedCornerShape(
        topStart = 14.dp,
        topEnd = 14.dp,
        bottomStart = if (msg.fromMe) 14.dp else 4.dp,
        bottomEnd = if (msg.fromMe) 4.dp else 14.dp,
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = align,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .clip(bubbleShape)
                .background(bgColor)
                .padding(horizontal = 9.dp, vertical = 6.dp),
        ) {
            if (!msg.fromMe && isGroup && msg.senderName.isNotBlank()) {
                Text(
                    text = msg.senderName,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = avatarColor(msg.senderName),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(1.dp))
            }
            Text(
                text = msg.text,
                fontSize = 12.sp,
                lineHeight = 15.sp,
                color = Color(0xFFE9EDEF),
            )
            if (msg.transcript.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.24f))
                        .padding(horizontal = 7.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = msg.transcript,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFFF3F7F6),
                    )
                }
            } else if (onTranscribe != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.30f))
                        .border(1.dp, accentColor.copy(alpha = 0.65f), RoundedCornerShape(999.dp))
                        .clickable(enabled = !isTranscribing, onClick = onTranscribe)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (isTranscribing) "Transcrevendo..." else "Transcrever",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accentColor,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatUnixTime(msg.timestamp),
                    fontSize = 9.sp,
                    color = Color(0xFFA0B3B0),
                )
                if (msg.fromMe) {
                    Spacer(modifier = Modifier.width(3.dp))
                    val (ticks, tickColor) = when {
                        msg.status >= 3 -> "✓✓" to Color(0xFF53BDEB)
                        msg.status == 2 -> "✓✓" to Color(0xFFA0B3B0)
                        else -> "✓" to Color(0xFFA0B3B0)
                    }
                    Text(
                        text = ticks,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = tickColor,
                    )
                }
            }
        }
    }
}

/**
 * Full-screen dedicated keyboard input outside any ScalingLazyColumn so Wear OS IME
 * opens cleanly for typing without rotary/scroll focus conflicts.
 */
@Composable
private fun WearKeyboardInputScreen(
    request: KeyboardInputRequest,
    onCancel: () -> Unit,
) {
    var text by remember(request) { mutableStateOf(request.initialValue) }
    var editTextRef by remember { mutableStateOf<EditText?>(null) }
    val context = LocalContext.current

    fun hideKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val view = editTextRef ?: return
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    Scaffold(timeText = { TimeText() }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(WA_BG)
                .padding(top = 24.dp, start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.Top,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = request.title,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = WA_GREEN,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(WA_SURFACE)
                    .border(1.dp, WA_TEAL, RoundedCornerShape(14.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { ctx ->
                        EditText(ctx).apply {
                            background = null
                            setPadding(0, 0, 0, 0)
                            setTextColor(android.graphics.Color.WHITE)
                            setHintTextColor(0xFF8696A0.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                            hint = request.placeholder
                            maxLines = 2
                            inputType = when (request.keyboardType) {
                                KeyboardType.Phone -> InputType.TYPE_CLASS_PHONE
                                KeyboardType.Uri -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                                else -> InputType.TYPE_CLASS_TEXT or
                                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                                    InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                            }
                            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                            setText(request.initialValue)
                            setSelection(request.initialValue.length)

                            addTextChangedListener(
                                object : TextWatcher {
                                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                                        text = s?.toString().orEmpty()
                                    }
                                    override fun afterTextChanged(s: Editable?) = Unit
                                },
                            )
                            setOnEditorActionListener { _, actionId, _ ->
                                if (actionId == EditorInfo.IME_ACTION_DONE) {
                                    val clean = this.text?.toString()?.trim().orEmpty()
                                    if (clean.isNotBlank()) {
                                        hideKeyboard()
                                        request.onConfirm(clean)
                                    }
                                    true
                                } else {
                                    false
                                }
                            }
                            editTextRef = this
                            postDelayed({
                                requestFocus()
                                ctx.getSystemService(InputMethodManager::class.java)
                                    ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            }, 120L)
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                CompactChip(
                    onClick = {
                        hideKeyboard()
                        onCancel()
                    },
                    label = { Text("Voltar", fontSize = 11.sp) },
                    colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                )
                CompactChip(
                    onClick = {
                        hideKeyboard()
                        request.onConfirm(text.trim())
                    },
                    enabled = text.isNotBlank(),
                    label = { Text(request.confirmLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                    colors = ChipDefaults.chipColors(backgroundColor = WA_GREEN, contentColor = Color.Black),
                )
            }
        }
    }
}

@Composable
private fun TelegramAuthScreen(
    serverConfig: WhatsAppServerConfig,
    initialState: String,
    phone: String,
    code: String,
    password: String,
    onEditPhone: () -> Unit,
    onEditCode: () -> Unit,
    onEditPassword: () -> Unit,
    onSuccess: () -> Unit,
    onBack: () -> Unit,
) {
    var step by remember(initialState) { mutableStateOf(initialState) }
    var isLoading by remember { mutableStateOf(false) }
    var transcribingMessageIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var infoMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val tgBlue = Color(MessagingPlatform.TELEGRAM.accentColorHex)

    WearListContainer {
        item(key = "tg_auth_title") {
            Text(
                text = "Conectar Telegram",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = tgBlue,
            )
        }

        if (step != "waiting_password") {
            item(key = "tg_phone") {
                WearInputChip(
                    label = "Número (+DDI)",
                    value = phone,
                    placeholder = "Toque (ex: +5581999999999)",
                    onClick = onEditPhone,
                )
            }

            item(key = "tg_send_code") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            isLoading = true
                            errorMsg = null
                            infoMsg = null
                            WhatsAppApiClient.telegramSendCode(serverConfig, phone)
                                .onSuccess {
                                    step = "waiting_code"
                                    infoMsg = "Código enviado ao Telegram do iPhone"
                                }
                                .onFailure { errorMsg = it.message ?: "Erro ao enviar código" }
                            isLoading = false
                        }
                    },
                    enabled = !isLoading && phone.filter { it.isDigit() }.length >= 10,
                    label = { Text(if (isLoading) "Enviando..." else "Enviar Código") },
                    colors = ChipDefaults.chipColors(backgroundColor = tgBlue, contentColor = Color.Black),
                )
            }
        }

        if (step == "waiting_code" || code.isNotBlank()) {
            item(key = "tg_code") {
                WearInputChip(
                    label = "Código recebido",
                    value = code,
                    placeholder = "Toque para digitar código",
                    onClick = onEditCode,
                )
            }
        }

        if (step == "waiting_password") {
            item(key = "tg_pass") {
                WearInputChip(
                    label = "Senha 2FA (Nuvem)",
                    value = if (password.isBlank()) "" else "••••••",
                    placeholder = "Toque para digitar senha 2FA",
                    onClick = onEditPassword,
                )
            }
        }

        if (step == "waiting_code" || step == "waiting_password" || code.isNotBlank()) {
            item(key = "tg_verify_btn") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            isLoading = true
                            errorMsg = null
                            infoMsg = null
                            WhatsAppApiClient.telegramVerifyCode(serverConfig, code, password)
                                .onSuccess { needsPassword ->
                                    if (needsPassword) {
                                        step = "waiting_password"
                                        infoMsg = "Conta possui senha 2FA; informe abaixo"
                                    } else {
                                        onSuccess()
                                    }
                                }
                                .onFailure { errorMsg = it.message ?: "Falha na verificação" }
                            isLoading = false
                        }
                    },
                    enabled = !isLoading && (code.isNotBlank() || (step == "waiting_password" && password.isNotBlank())),
                    label = {
                        Text(
                            if (isLoading) "Verificando..." else if (step == "waiting_password") "Entrar com 2FA" else "Confirmar Código",
                        )
                    },
                    colors = ChipDefaults.chipColors(backgroundColor = tgBlue, contentColor = Color.Black),
                )
            }
        }

        if (!infoMsg.isNullOrBlank()) {
            item(key = "tg_auth_info") { StatusBanner(infoMsg!!, isError = false) }
        }
        if (!errorMsg.isNullOrBlank()) {
            item(key = "tg_auth_err") { StatusBanner(errorMsg!!, isError = true) }
        }

        item(key = "tg_auth_back") {
            CompactChip(
                onClick = onBack,
                label = { Text("Voltar", fontSize = 11.sp) },
                colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
            )
        }
    }
}

@Composable
private fun WhatsAppPairScreen(
    serverConfig: WhatsAppServerConfig,
    phone: String,
    onEditPhone: () -> Unit,
    onSuccess: () -> Unit,
    onBack: () -> Unit,
) {
    var pairingCode by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var transcribingMessageIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    WearListContainer {
        item(key = "pair_title") {
            Text(
                text = "Parear WhatsApp",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = WA_GREEN,
            )
        }

        item(key = "pair_phone") {
            WearInputChip(
                label = "DDI + DDD + Número",
                value = phone,
                placeholder = "Toque (ex: 5511999999999)",
                onClick = onEditPhone,
            )
        }

        item(key = "pair_btn") {
            Chip(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    scope.launch {
                        isLoading = true
                        errorMsg = null
                        WhatsAppApiClient.startPairing(serverConfig, phone)
                            .onSuccess { pairingCode = it }
                            .onFailure { errorMsg = it.message ?: "Falha ao gerar código" }
                        isLoading = false
                    }
                },
                enabled = !isLoading && phone.filter { it.isDigit() }.length >= 10,
                label = { Text(if (isLoading) "Gerando..." else "Gerar código (8 dígitos)") },
                colors = ChipDefaults.chipColors(
                    backgroundColor = WA_GREEN,
                    contentColor = Color.Black,
                ),
            )
        }

        if (!pairingCode.isNullOrBlank()) {
            item(key = "pair_code_box") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(WA_BUBBLE_OUT)
                        .padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = pairingCode!!,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "No iPhone: WhatsApp > Dispositivos Conectados > Conectar com número",
                        fontSize = 10.sp,
                        color = Color(0xFFD0F8CE),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            item(key = "pair_verify") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            isLoading = true
                            WhatsAppApiClient.fetchStatus(serverConfig)
                                .onSuccess { st ->
                                    if (st.state == "connected") {
                                        onSuccess()
                                    } else {
                                        errorMsg = "Ainda aguardando (${st.state})"
                                    }
                                }
                                .onFailure { errorMsg = it.message }
                            isLoading = false
                        }
                    },
                    label = { Text("Verificar Conexão") },
                    colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                )
            }
        }

        if (!errorMsg.isNullOrBlank()) {
            item(key = "pair_err") { StatusBanner(errorMsg!!, isError = true) }
        }

        item(key = "pair_back") {
            CompactChip(
                onClick = onBack,
                label = { Text("Voltar", fontSize = 11.sp) },
                colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
            )
        }
    }
}

@Composable
private fun WhatsAppServerSettingsScreen(
    draft: WhatsAppServerConfig,
    pendingAdbSetup: Pair<String, String>?,
    onUpdateDraft: ((WhatsAppServerConfig) -> WhatsAppServerConfig) -> Unit,
    onSave: (WhatsAppServerConfig) -> Unit,
    onAcceptAdbSetup: () -> Unit,
    onDismissAdbSetup: () -> Unit,
    onEditField: (title: String, current: String, KeyboardType, (String) -> Unit) -> Unit,
    onOpenPair: () -> Unit,
    onBack: () -> Unit,
) {
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testIsError by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun currentDraftConfig() = WhatsAppServerConfig(
        baseUrl = draft.baseUrl.trim(),
        bearerToken = draft.bearerToken.trim(),
        sessionId = draft.sessionId.trim().ifBlank { WhatsAppServerConfig.DEFAULT_SESSION_ID },
        markReadOnReply = draft.markReadOnReply,
    )

    WearListContainer {
        item(key = "srv_title") {
            Text(
                text = "Servidor WhatsApp",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = WA_GREEN,
            )
        }

        if (pendingAdbSetup != null) {
            item(key = "srv_adb_banner") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF142B3E))
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Aplicar config recebida via ADB?\n${pendingAdbSetup.first}",
                        fontSize = 11.sp,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactChip(
                            onClick = onAcceptAdbSetup,
                            label = { Text("Aplicar", fontSize = 11.sp) },
                            colors = ChipDefaults.chipColors(backgroundColor = WA_GREEN, contentColor = Color.Black),
                        )
                        CompactChip(
                            onClick = onDismissAdbSetup,
                            label = { Text("Descartar", fontSize = 11.sp) },
                            colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                        )
                    }
                }
            }
        }

        item(key = "srv_preset_dev") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                CompactChip(
                    onClick = { onUpdateDraft { it.copy(baseUrl = "http://192.168.1.200:8080") } },
                    label = { Text("LAN .200", fontSize = 10.sp) },
                    colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                )
                CompactChip(
                    onClick = { onUpdateDraft { it.copy(baseUrl = WhatsAppServerConfig.DEFAULT_BASE_URL) } },
                    label = { Text("ADB 127.0.0.1", fontSize = 10.sp) },
                    colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
                )
            }
        }

        item(key = "srv_url") {
            WearInputChip(
                label = "URL do Servidor",
                value = draft.baseUrl,
                placeholder = "https://...",
                onClick = {
                    onEditField("URL do Servidor", draft.baseUrl, KeyboardType.Uri) { typed ->
                        onUpdateDraft { it.copy(baseUrl = typed) }
                    }
                },
            )
        }

        item(key = "srv_token") {
            WearInputChip(
                label = "Bearer Token",
                value = if (draft.bearerToken.isBlank()) "" else "••••${draft.bearerToken.takeLast(6)}",
                placeholder = "Toque para informar token",
                onClick = {
                    onEditField("Bearer Token", draft.bearerToken, KeyboardType.Text) { typed ->
                        onUpdateDraft { it.copy(bearerToken = typed) }
                    }
                },
            )
        }

        item(key = "srv_session") {
            WearInputChip(
                label = "Sessão (padrão: default)",
                value = draft.sessionId,
                placeholder = "default",
                onClick = {
                    onEditField("ID da Sessão", draft.sessionId, KeyboardType.Text) { typed ->
                        onUpdateDraft { it.copy(sessionId = typed) }
                    }
                },
            )
        }

        item(key = "srv_mark_read") {
            ToggleChip(
                modifier = Modifier.fillMaxWidth(),
                checked = draft.markReadOnReply,
                onCheckedChange = { checked -> onUpdateDraft { it.copy(markReadOnReply = checked) } },
                label = { Text("Marcar lida ao responder", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                toggleControl = {
                    Icon(
                        imageVector = ToggleChipDefaults.switchIcon(checked = draft.markReadOnReply),
                        contentDescription = null,
                    )
                },
            )
        }

        item(key = "srv_save_test") {
            Chip(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val updated = currentDraftConfig()
                    onSave(updated)
                    scope.launch {
                        isTesting = true
                        testStatus = null
                        WhatsAppApiClient.fetchStatus(updated)
                            .onSuccess { st ->
                                testIsError = false
                                testStatus = "OK: ${st.state} (${st.sessionId})"
                            }
                            .onFailure { err ->
                                testIsError = true
                                testStatus = err.message ?: "Falha na conexão"
                            }
                        isTesting = false
                    }
                },
                enabled = !isTesting,
                label = { Text(if (isTesting) "Testando..." else "Salvar e Testar") },
                colors = ChipDefaults.chipColors(
                    backgroundColor = WA_GREEN,
                    contentColor = Color.Black,
                ),
            )
        }

        if (!testStatus.isNullOrBlank()) {
            item(key = "srv_test_res") { StatusBanner(testStatus!!, isError = testIsError) }
        }

        item(key = "srv_pair") {
            Chip(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onSave(currentDraftConfig())
                    onOpenPair()
                },
                label = { Text("Parear (Código 8 dígitos)") },
                colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
            )
        }

        item(key = "srv_back") {
            CompactChip(
                onClick = {
                    onSave(currentDraftConfig())
                    onBack()
                },
                label = { Text("Voltar", fontSize = 11.sp) },
                colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
            )
        }
    }
}

@Composable
private fun ChatAvatar(name: String, isGroup: Boolean, sizeDp: Int) {
    val bg = if (isGroup) WA_TEAL else avatarColor(name)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bg),
    ) {
        if (isGroup) {
            Icon(
                painter = painterResource(R.drawable.ic_app_whatsapp),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size((sizeDp * 0.56f).dp),
            )
        } else {
            Text(
                text = initialsFor(name),
                fontSize = (sizeDp * 0.36f).sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
    }
}

@Composable
private fun WearInputChip(
    label: String,
    value: String,
    placeholder: String,
    onClick: () -> Unit,
) {
    Chip(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        label = {
            Text(
                text = label,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = {
            Text(
                text = value.ifBlank { placeholder },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (value.isBlank()) WA_SUBTEXT else Color.White,
            )
        },
        colors = ChipDefaults.chipColors(backgroundColor = WA_SURFACE, contentColor = Color.White),
    )
}

@Composable
private fun StatusBanner(text: String, isError: Boolean) {
    val bg = if (isError) Color(0xFF4A1818) else WA_BUBBLE_OUT
    val fg = if (isError) Color(0xFFFFB4AB) else Color(0xFFD0F8CE)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            color = fg,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun WearListContainer(
    content: androidx.wear.compose.foundation.lazy.ScalingLazyListScope.() -> Unit,
) {
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(WA_BG)
                .onRotaryScrollEvent { event ->
                    coroutineScope.launch {
                        listState.scrollBy(event.verticalScrollPixels)
                    }
                    true
                }
                .focusRequester(focusRequester)
                .focusable(),
            state = listState,
            contentPadding = PaddingValues(
                top = 26.dp,
                bottom = 36.dp,
                start = 10.dp,
                end = 10.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

private fun avatarColor(name: String): Color {
    val idx = abs(name.hashCode()) % AVATAR_PALETTE.size
    return AVATAR_PALETTE[idx]
}

private fun initialsFor(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(2).uppercase(Locale.getDefault())
        else -> "${parts.first().first()}${parts.last().first()}".uppercase(Locale.getDefault())
    }
}

private fun formatUnixTime(tsSeconds: Long): String {
    if (tsSeconds <= 0L) return ""
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsSeconds * 1000L))
}
