package com.pmwatch.iosbridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.pmwatch.iosbridge.model.BridgeUiState
import com.pmwatch.iosbridge.model.ConnectionStage
import com.pmwatch.iosbridge.model.LogEntry
import com.pmwatch.iosbridge.model.RecentNotificationUi
import com.pmwatch.iosbridge.model.ScannedIosDevice
import com.pmwatch.iosbridge.whatsapp.MessagingPlatform
import com.pmwatch.iosbridge.whatsapp.WhatsAppNotificationTarget
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig
import kotlinx.coroutines.launch

/**
 * Primary Wear OS Compose UI featuring a hero status card, automatic/manual connection controls,
 * notification filtering/mark-all-read actions, and a swipe-to-dismiss diagnostics sub-screen.
 */
@Composable
fun BridgeScreen(
    uiState: BridgeUiState,
    pendingAdbSetup: Pair<String, String>?,
    onToggleService: () -> Unit,
    onScanIos: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onMakeDiscoverable: () -> Unit,
    onSendTestNotification: () -> Unit,
    onToggleWakeScreen: () -> Unit,
    onToggleSkipPreExisting: () -> Unit,
    onToggleAutoStart: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onMarkAllRead: () -> Unit,
    onClearLogs: () -> Unit,
    onSaveServerConfig: (WhatsAppServerConfig) -> Unit,
    onAcceptAdbSetup: () -> Unit,
    onDismissAdbSetup: () -> Unit,
    onClearPendingWhatsAppTarget: () -> Unit,
    onOpenWhatsAppNotification: (WhatsAppNotificationTarget) -> Unit,
    onDismissNotificationUid: (Int) -> Unit,
    onRequestVoiceInput: ((String) -> Unit) -> Unit,
) {
    var showLogsScreen by remember { mutableStateOf(false) }
    var showHealthScreen by remember { mutableStateOf(false) }
    var showMediaScreen by remember { mutableStateOf(false) }
    var whatsAppInitialRoute by remember { mutableStateOf<WhatsAppRoute?>(null) }
    var messagingPlatform by remember { mutableStateOf(MessagingPlatform.WHATSAPP) }

    LaunchedEffect(uiState.pendingWhatsAppTarget) {
        val target = uiState.pendingWhatsAppTarget
        if (target != null) {
            showLogsScreen = false
            showHealthScreen = false
            showMediaScreen = false
            messagingPlatform = target.platform
            whatsAppInitialRoute = WhatsAppRoute.CHATS
        }
    }

    LaunchedEffect(pendingAdbSetup) {
        if (pendingAdbSetup != null && whatsAppInitialRoute == null) {
            showLogsScreen = false
            showHealthScreen = false
            showMediaScreen = false
            whatsAppInitialRoute = WhatsAppRoute.SERVER_SETTINGS
        }
    }

    val activeWhatsAppRoute = whatsAppInitialRoute
    if (activeWhatsAppRoute != null) {
        WhatsAppOverlayHost(
            platform = messagingPlatform,
            serverConfig = uiState.serverConfig,
            initialRoute = activeWhatsAppRoute,
            pendingTarget = uiState.pendingWhatsAppTarget,
            pendingAdbSetup = pendingAdbSetup,
            onClearPendingTarget = onClearPendingWhatsAppTarget,
            onDismissNotificationUid = onDismissNotificationUid,
            onSaveServerConfig = onSaveServerConfig,
            onAcceptAdbSetup = onAcceptAdbSetup,
            onDismissAdbSetup = onDismissAdbSetup,
            onRequestVoiceInput = onRequestVoiceInput,
            onClose = { whatsAppInitialRoute = null },
        )
    } else if (showMediaScreen) {
        BackHandler { showMediaScreen = false }
        SwipeToDismissBox(
            onDismissed = { showMediaScreen = false },
        ) { isBackground ->
            if (isBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colors.background),
                )
            } else {
                MediaScreen(onBack = { showMediaScreen = false })
            }
        }
    } else if (showHealthScreen) {
        BackHandler { showHealthScreen = false }
        SwipeToDismissBox(
            onDismissed = { showHealthScreen = false },
        ) { isBackground ->
            if (isBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colors.background),
                )
            } else {
                HealthScreen(
                    serverConfig = uiState.serverConfig,
                    onBack = { showHealthScreen = false },
                )
            }
        }
    } else if (showLogsScreen) {
        BackHandler { showLogsScreen = false }
        SwipeToDismissBox(
            onDismissed = { showLogsScreen = false },
        ) { isBackground ->
            if (isBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colors.background),
                )
            } else {
                DiagnosticsLogsScreen(
                    logs = uiState.logs,
                    onClearLogs = onClearLogs,
                    onBack = { showLogsScreen = false },
                )
            }
        }
    } else {
        BridgeHomeScreen(
            uiState = uiState,
            onToggleService = onToggleService,
            onScanIos = onScanIos,
            onSelectDevice = onSelectDevice,
            onMakeDiscoverable = onMakeDiscoverable,
            onSendTestNotification = onSendTestNotification,
            onToggleWakeScreen = onToggleWakeScreen,
            onToggleSkipPreExisting = onToggleSkipPreExisting,
            onToggleAutoStart = onToggleAutoStart,
            onRequestBatteryOptimization = onRequestBatteryOptimization,
            onMarkAllRead = onMarkAllRead,
            onOpenWhatsApp = {
                messagingPlatform = MessagingPlatform.WHATSAPP
                whatsAppInitialRoute = WhatsAppRoute.CHATS
            },
            onOpenTelegram = {
                messagingPlatform = MessagingPlatform.TELEGRAM
                whatsAppInitialRoute = WhatsAppRoute.CHATS
            },
            onOpenHealth = { showHealthScreen = true },
            onOpenMedia = { showMediaScreen = true },
            onOpenWhatsAppSettings = {
                messagingPlatform = MessagingPlatform.WHATSAPP
                whatsAppInitialRoute = WhatsAppRoute.SERVER_SETTINGS
            },
            onOpenWhatsAppNotification = { item ->
                val targetPlatform = if (item.isTelegram) {
                    MessagingPlatform.TELEGRAM
                } else {
                    MessagingPlatform.WHATSAPP
                }
                onOpenWhatsAppNotification(
                    WhatsAppNotificationTarget(
                        platform = targetPlatform,
                        notificationUid = item.uid,
                        title = item.title,
                        subtitle = item.subtitle,
                        message = item.message,
                    ),
                )
            },
            onOpenLogs = { showLogsScreen = true },
        )
    }
}

@Composable
private fun BridgeHomeScreen(
    uiState: BridgeUiState,
    onToggleService: () -> Unit,
    onScanIos: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onMakeDiscoverable: () -> Unit,
    onSendTestNotification: () -> Unit,
    onToggleWakeScreen: () -> Unit,
    onToggleSkipPreExisting: () -> Unit,
    onToggleAutoStart: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onMarkAllRead: () -> Unit,
    onOpenWhatsApp: () -> Unit,
    onOpenTelegram: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenMedia: () -> Unit,
    onOpenWhatsAppSettings: () -> Unit,
    onOpenWhatsAppNotification: (RecentNotificationUi) -> Unit,
    onOpenLogs: () -> Unit,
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
                .background(MaterialTheme.colors.background)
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
        ) {
            item(key = "hero_status") {
                HeroStatusCard(uiState = uiState)
            }

            item(key = "whatsapp_entry_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWhatsApp,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_app_whatsapp),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = "WhatsApp",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.serverConfig.isConfigured) {
                                "Chats e respostas rápidas"
                            } else {
                                "Configurar servidor"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = Color(0xFF143D2B),
                        contentColor = Color.White,
                    ),
                )
            }

            item(key = "telegram_entry_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenTelegram,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_app_telegram),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = "Telegram",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.serverConfig.isConfigured) {
                                "Chats e respostas rápidas"
                            } else {
                                "Configurar servidor"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = Color(0xFF0D2B3E),
                        contentColor = Color.White,
                    ),
                )
            }

            item(key = "health_entry_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenHealth,
                    label = {
                        Text(
                            text = "Saúde & PWA",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = "Passos, batimentos e sync",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = Color(0xFF132D30),
                        contentColor = Color.White,
                    ),
                )
            }

            item(key = "media_entry_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenMedia,
                    label = {
                        Text(
                            text = "Player Bluetooth",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = "Spotify / Mídia offline + arco",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = Color(0xFF10301C),
                        contentColor = Color.White,
                    ),
                )
            }

            if (uiState.stage != ConnectionStage.SUBSCRIBED) {
                item(key = "scan_button") {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onScanIos,
                        enabled = !uiState.isScanning,
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_ui_search),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        label = {
                            Text(
                                text = if (uiState.isScanning) "Buscando iPhone..." else "Buscar iPhone",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold,
                            )
                        },
                        secondaryLabel = {
                            Text(
                                text = if (uiState.isScanning) {
                                    "Mantenha o iPhone desbloqueado"
                                } else {
                                    "Conectar direto pelo relógio"
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = MaterialTheme.colors.secondary,
                            contentColor = MaterialTheme.colors.onSecondary,
                        ),
                    )
                }

                if (uiState.discoveredDevices.isNotEmpty()) {
                    items(
                        items = uiState.discoveredDevices,
                        key = { "scan_${it.address}" },
                    ) { device ->
                        DiscoveredDeviceChip(
                            device = device,
                            onClick = { onSelectDevice(device.address) },
                        )
                    }
                }
            }

            item(key = "toggle_service") {
                val isRunning = uiState.serviceRunning
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onToggleService,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_power),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = if (isRunning) "Desconectar" else "Conectar ao iPhone",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (isRunning) "Pausar conexão em segundo plano" else "Conecta automaticamente ao iPhone",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = if (isRunning) Color(0xFF7F1D1D) else MaterialTheme.colors.primary,
                        contentColor = if (isRunning) Color.White else MaterialTheme.colors.onPrimary,
                    ),
                )
            }

            item(key = "section_settings") {
                SectionHeading("Ajustes Rápidos")
            }

            item(key = "skip_pre_existing_toggle") {
                ToggleChip(
                    modifier = Modifier.fillMaxWidth(),
                    checked = uiState.skipPreExistingOnConnect,
                    onCheckedChange = { onToggleSkipPreExisting() },
                    appIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_notification),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = "Somente Novas",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.skipPreExistingOnConnect) {
                                "Ignora antigas ao conectar"
                            } else {
                                "Puxa até 5 pendentes"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    toggleControl = {
                        Icon(
                            imageVector = ToggleChipDefaults.switchIcon(checked = uiState.skipPreExistingOnConnect),
                            contentDescription = null,
                        )
                    },
                    colors = ToggleChipDefaults.toggleChipColors(
                        checkedStartBackgroundColor = Color(0xFF142B3E),
                        checkedEndBackgroundColor = Color(0xFF1A3A52),
                        uncheckedStartBackgroundColor = MaterialTheme.colors.surface,
                        uncheckedEndBackgroundColor = MaterialTheme.colors.surface,
                    ),
                )
            }

            item(key = "wake_toggle") {
                ToggleChip(
                    modifier = Modifier.fillMaxWidth(),
                    checked = uiState.wakeScreenOnAlert,
                    onCheckedChange = { onToggleWakeScreen() },
                    appIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_screen),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = "Acender Tela",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.wakeScreenOnAlert) "Acorda ao notificar" else "Apenas vibra",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    toggleControl = {
                        Icon(
                            imageVector = ToggleChipDefaults.switchIcon(checked = uiState.wakeScreenOnAlert),
                            contentDescription = null,
                        )
                    },
                    colors = ToggleChipDefaults.toggleChipColors(
                        checkedStartBackgroundColor = Color(0xFF142B3E),
                        checkedEndBackgroundColor = Color(0xFF1A3A52),
                        uncheckedStartBackgroundColor = MaterialTheme.colors.surface,
                        uncheckedEndBackgroundColor = MaterialTheme.colors.surface,
                    ),
                )
            }

            item(key = "boot_toggle") {
                ToggleChip(
                    modifier = Modifier.fillMaxWidth(),
                    checked = uiState.autoStartOnBoot,
                    onCheckedChange = { onToggleAutoStart() },
                    appIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_power),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    label = {
                        Text(
                            text = "Abrir ao Ligar",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.autoStartOnBoot) "Conecta ao reiniciar" else "Apenas manual",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    toggleControl = {
                        Icon(
                            imageVector = ToggleChipDefaults.switchIcon(checked = uiState.autoStartOnBoot),
                            contentDescription = null,
                        )
                    },
                    colors = ToggleChipDefaults.toggleChipColors(
                        checkedStartBackgroundColor = Color(0xFF142B3E),
                        checkedEndBackgroundColor = Color(0xFF1A3A52),
                        uncheckedStartBackgroundColor = MaterialTheme.colors.surface,
                        uncheckedEndBackgroundColor = MaterialTheme.colors.surface,
                    ),
                )
            }

            item(key = "battery_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onRequestBatteryOptimization,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_power),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = {
                        Text(
                            text = if (uiState.batteryOptimizationIgnored) {
                                "Bateria: Protegido"
                            } else {
                                "Liberar 2º Plano"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.batteryOptimizationIgnored) {
                                "Sem restrições de energia"
                            } else {
                                "Evita desconexões com tela apagada"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = if (uiState.batteryOptimizationIgnored) {
                        ChipDefaults.secondaryChipColors()
                    } else {
                        ChipDefaults.chipColors(
                            backgroundColor = Color(0xFF3E2723),
                            contentColor = Color(0xFFFFCC80),
                        )
                    },
                )
            }

            item(key = "discoverable_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onMakeDiscoverable,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_visibility),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text("Ficar Visível", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text("Aparecer no Bluetooth por 5 min", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }

            item(key = "test_alert_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onSendTestNotification,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_notification),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text("Testar Alerta", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text("Prévia com ícone e tela", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }

            item(key = "whatsapp_server_chip") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWhatsAppSettings,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_app_whatsapp),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text("Servidor WhatsApp", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.serverConfig.isConfigured) {
                                uiState.serverConfig.baseUrl
                            } else {
                                "URL, token e pareamento"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }

            if (uiState.recentNotifications.isNotEmpty()) {
                item(key = "section_recent") {
                    SectionHeading("Recentes (${uiState.recentNotifications.size})")
                }

                item(key = "mark_all_read") {
                    CompactChip(
                        onClick = onMarkAllRead,
                        label = { Text("Marcar todas como lidas", fontSize = 11.sp) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }

                items(
                    items = uiState.recentNotifications,
                    key = { "recent_${it.uid}_${it.timestamp}" },
                ) { item ->
                    RecentNotificationCard(
                        item = item,
                        onClick = if (item.isWhatsApp || item.isTelegram) {
                            { onOpenWhatsAppNotification(item) }
                        } else {
                            null
                        },
                    )
                }
            }

            item(key = "diagnostics_chip") {
                Spacer(modifier = Modifier.height(2.dp))
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenLogs,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_ui_terminal),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text("Atividade", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text("${uiState.logs.size} registros", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsLogsScreen(
    logs: List<LogEntry>,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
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
                .background(MaterialTheme.colors.background)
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
            verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "logs_title") {
                Text(
                    text = "Diagnóstico (${logs.size})",
                    style = MaterialTheme.typography.title3,
                    color = MaterialTheme.colors.onBackground,
                )
            }

            item(key = "logs_actions") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                ) {
                    CompactChip(
                        onClick = onBack,
                        label = { Text("Voltar", fontSize = 11.sp) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                    CompactChip(
                        onClick = onClearLogs,
                        label = { Text("Limpar", fontSize = 11.sp) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
            }

            if (logs.isEmpty()) {
                item(key = "logs_empty") {
                    Text(
                        text = "Nenhum evento registrado.",
                        style = MaterialTheme.typography.caption3,
                        color = MaterialTheme.colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            } else {
                items(
                    items = logs,
                    key = { it.id },
                ) { entry ->
                    LogItemRow(entry = entry)
                }
            }
        }
    }
}

@Composable
private fun HeroStatusCard(uiState: BridgeUiState) {
    val stageClr = stageColor(uiState.stage)
    val shouldPulse = uiState.stage != ConnectionStage.STOPPED && uiState.stage != ConnectionStage.ERROR
    val infiniteTransition = rememberInfiniteTransition(label = "status_halo")
    val haloAlpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.75f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "halo_alpha",
    )

    val cardShape = RoundedCornerShape(22.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(MaterialTheme.colors.surface)
            .border(width = 1.dp, color = stageClr.copy(alpha = 0.42f), shape = cardShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "iOS Bridge",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colors.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(4.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(14.dp),
            ) {
                if (shouldPulse) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(stageClr.copy(alpha = haloAlpha * 0.35f)),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(stageClr),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = uiState.stage.label,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = stageClr,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val peerText = uiState.connectedDeviceName
            ?: uiState.connectedDeviceAddress
            ?: if (uiState.serviceRunning) "Conexão automática ativa" else "Ponte desligada"

        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0A101A))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = peerText,
                fontSize = 11.sp,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetricPill(
                text = "Alertas: ${uiState.notificationsReceived}",
                textColor = MaterialTheme.colors.primary,
            )
            MetricPill(
                text = if (uiState.skipPreExistingOnConnect) "Novas" else "Hist+5",
                textColor = if (uiState.skipPreExistingOnConnect) Color(0xFF69F0AE) else Color(0xFFFFB74D),
            )
        }
    }
}

@Composable
private fun MetricPill(text: String, textColor: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1A2536))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun SectionHeading(title: String) {
    Text(
        text = title,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 1.dp),
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun DiscoveredDeviceChip(
    device: ScannedIosDevice,
    onClick: () -> Unit,
) {
    val tail = device.address.takeLast(5)
    val subtitle = buildString {
        if (device.isBonded) append("Pareado • ")
        if (device.rssi != 0) append("${device.rssi} dBm • ")
        append(tail)
    }

    Chip(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        label = {
            Text(
                text = device.displayName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = {
            Text(
                text = subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        colors = ChipDefaults.secondaryChipColors(),
    )
}

@Composable
private fun RecentNotificationCard(
    item: RecentNotificationUi,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colors.surface)
            .then(
                if (onClick != null) {
                    Modifier.clickable(onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Color(item.accentColor)),
        ) {
            Text(
                text = item.monogram,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.appName,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(item.accentColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = item.timestamp,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colors.onSurfaceVariant,
                )
            }
            Text(
                text = item.title,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.message.isNotBlank()) {
                Text(
                    text = item.message,
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    color = MaterialTheme.colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LogItemRow(entry: LogEntry) {
    val textColor = if (entry.isError) MaterialTheme.colors.error else MaterialTheme.colors.onSurface
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colors.surface)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            text = entry.timestamp,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colors.onSurfaceVariant,
        )
        Text(
            text = entry.message,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = textColor,
        )
    }
}

private fun stageColor(stage: ConnectionStage): Color = when (stage) {
    ConnectionStage.STOPPED -> Color(0xFF94A3B8)
    ConnectionStage.ADVERTISING -> Color(0xFF4FC3F7)
    ConnectionStage.SCANNING, ConnectionStage.CONNECTING, ConnectionStage.BONDING -> Color(0xFFFFB74D)
    ConnectionStage.SUBSCRIBED -> Color(0xFF69F0AE)
    ConnectionStage.ERROR -> Color(0xFFFF5252)
}
