package com.pmwatch.iosbridge.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import com.pmwatch.iosbridge.health.HealthApiClient
import com.pmwatch.iosbridge.health.HealthLocalStore
import com.pmwatch.iosbridge.health.HealthSyncManager
import com.pmwatch.iosbridge.health.LocalHealthSnapshot
import com.pmwatch.iosbridge.state.BridgeStateRepository
import com.pmwatch.iosbridge.whatsapp.WhatsAppServerConfig
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SAMSUNG_BG = Color(0xFF000000)
private val SAMSUNG_CARD = Color(0xFF171A1F)
private val SAMSUNG_CARD_BORDER = Color(0xFF272C35)
private val SAMSUNG_MUTED = Color(0xFF949CA8)
private val SAMSUNG_MINT = Color(0xFF2EE58B)
private val SAMSUNG_ORANGE = Color(0xFFFF8A2B)
private val SAMSUNG_CYAN = Color(0xFF36C5F0)
private val SAMSUNG_HEART = Color(0xFFFF4D6D)
private val SAMSUNG_SLEEP = Color(0xFF9B7BFF)

private const val GOAL_STEPS = 8_000f
private const val GOAL_CALORIES = 500f
private const val GOAL_DISTANCE_M = 5_000f

private enum class PendingHealthAction {
    NONE,
    ENABLE_PASSIVE,
    MEASURE_BPM,
}

/**
 * Samsung Health-inspired Wear OS screen displaying concentric daily activity rings,
 * an interactive heart rate card backed by active [MeasureClient] spot checks,
 * passive background monitoring toggles, and iPhone PWA cloud sync controls.
 */
@Composable
fun HealthScreen(
    serverConfig: WhatsAppServerConfig,
    showBackChip: Boolean = true,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val snapshot by BridgeStateRepository.healthSnapshot.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }

    var isBusy by remember { mutableStateOf(false) }
    var isMeasuring by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var isErrorBanner by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf(PendingHealthAction.NONE) }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
        HealthSyncManager.startHardwareStepObserver(context)
        HealthSyncManager.readHardwareStepCounterOnce(context)
        HealthSyncManager.refreshPassiveMonitoringIfEnabled(context)
        HealthSyncManager.flushPassiveData(context)
        HealthSyncManager.syncIfStale(context, minIntervalSec = 45L)
    }

    fun activateMonitoring() {
        scope.launch {
            isBusy = true
            HealthSyncManager.enablePassiveMonitoring(context)
                .onSuccess {
                    isErrorBanner = false
                    statusBanner = "Coleta contínua ativada!"
                }
                .onFailure { err ->
                    isErrorBanner = true
                    statusBanner = err.message ?: "Falha ao ativar sensores"
                }
            isBusy = false
        }
    }

    fun startHeartRateMeasurement() {
        scope.launch {
            isBusy = true
            isMeasuring = true
            isErrorBanner = false
            statusBanner = "Ligando sensor de batimentos..."
            val measureResult = HealthSyncManager.measureHeartRateOnce(context) { liveStatus ->
                isErrorBanner = false
                statusBanner = liveStatus
            }
            measureResult
                .onSuccess { bpm ->
                    val syncRes = HealthSyncManager.syncNow(context)
                    if (syncRes.isSuccess) {
                        isErrorBanner = false
                        statusBanner = "${bpm.toInt()} bpm medido e enviado!"
                    } else {
                        isErrorBanner = false
                        statusBanner = "${bpm.toInt()} bpm medido (falha ao enviar)"
                    }
                }
                .onFailure { err ->
                    isErrorBanner = true
                    statusBanner = err.message ?: "Falha ao medir batimentos"
                }
            isMeasuring = false
            isBusy = false
        }
    }

    fun runPendingAction(action: PendingHealthAction) {
        when (action) {
            PendingHealthAction.ENABLE_PASSIVE -> activateMonitoring()
            PendingHealthAction.MEASURE_BPM -> startHeartRateMeasurement()
            PendingHealthAction.NONE -> Unit
        }
        pendingAction = PendingHealthAction.NONE
    }

    val backgroundPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            runPendingAction(pendingAction)
        } else {
            pendingAction = PendingHealthAction.NONE
            isErrorBanner = true
            statusBanner = "Permita sensores em 2º plano nas Configurações"
        }
    }

    val foregroundPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val allGranted = results.values.all { it }
        if (!allGranted) {
            pendingAction = PendingHealthAction.NONE
            isErrorBanner = true
            statusBanner = "Permissão de sensores necessária"
            return@rememberLauncherForActivityResult
        }
        if (pendingAction == PendingHealthAction.ENABLE_PASSIVE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !HealthSyncManager.hasBackgroundSensorPermission(context)
        ) {
            backgroundPermLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            runPendingAction(pendingAction)
        }
    }

    fun requestPermissionsAndRun(action: PendingHealthAction) {
        pendingAction = action
        if (!HealthSyncManager.hasForegroundSensorPermissions(context)) {
            val perms = buildList {
                add(Manifest.permission.BODY_SENSORS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(Manifest.permission.ACTIVITY_RECOGNITION)
                }
            }
            foregroundPermLauncher.launch(perms.toTypedArray())
        } else if (action == PendingHealthAction.ENABLE_PASSIVE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !HealthSyncManager.hasBackgroundSensorPermission(context)
        ) {
            backgroundPermLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            runPendingAction(action)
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
                .background(SAMSUNG_BG)
                .onRotaryScrollEvent { event ->
                    scope.launch { listState.scrollBy(event.verticalScrollPixels) }
                    true
                }
                .focusRequester(focusRequester)
                .focusable(),
            state = listState,
            contentPadding = PaddingValues(top = 24.dp, bottom = 40.dp, start = 10.dp, end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "health_header") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (snapshot.monitoringEnabled) SAMSUNG_MINT else SAMSUNG_MUTED),
                    )
                    Text(
                        text = "Saúde • Hoje",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = SAMSUNG_MINT,
                    )
                }
            }

            item(key = "health_rings_card") {
                SamsungActivityRingsCard(snapshot = snapshot)
            }

            item(key = "health_heart_card") {
                SamsungHeartRateCard(
                    snapshot = snapshot,
                    isMeasuring = isMeasuring,
                    enabled = !isBusy,
                    onMeasureClick = { requestPermissionsAndRun(PendingHealthAction.MEASURE_BPM) },
                )
            }

            item(key = "health_sleep_card") {
                SamsungSleepCard(snapshot = snapshot)
            }

            if (!statusBanner.isNullOrBlank()) {
                item(key = "health_status_banner") {
                    Text(
                        text = statusBanner!!,
                        fontSize = 11.sp,
                        color = if (isErrorBanner) Color(0xFFFFB4B4) else Color(0xFFB5F7D4),
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (isErrorBanner) Color(0xFF3A181B) else Color(0xFF103122))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }

            item(key = "health_sync_now") {
                val syncSub = if (snapshot.lastSyncAt > 0) {
                    val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                    "Último envio: ${fmt.format(Date(snapshot.lastSyncAt * 1000L))}"
                } else {
                    "Enviar para o PWA do iPhone"
                }
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = {
                        scope.launch {
                            isBusy = true
                            HealthSyncManager.syncNow(context)
                                .onSuccess {
                                    isErrorBanner = false
                                    statusBanner = "Sincronizado com o iPhone!"
                                }
                                .onFailure { err ->
                                    isErrorBanner = true
                                    statusBanner = err.message ?: "Erro ao sincronizar"
                                }
                            isBusy = false
                        }
                    },
                    label = {
                        Text(
                            text = if (isBusy && !isMeasuring) "Sincronizando..." else "Sincronizar Agora",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Bold,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = syncSub,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = SAMSUNG_MINT,
                        contentColor = Color.Black,
                    ),
                )
            }

            item(key = "health_toggle_monitoring") {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    onClick = {
                        if (snapshot.monitoringEnabled) {
                            scope.launch {
                                isBusy = true
                                HealthSyncManager.disablePassiveMonitoring(context)
                                isErrorBanner = false
                                statusBanner = "Coleta contínua pausada"
                                isBusy = false
                            }
                        } else {
                            requestPermissionsAndRun(PendingHealthAction.ENABLE_PASSIVE)
                        }
                    },
                    label = {
                        Text(
                            text = if (snapshot.monitoringEnabled) "Coleta Contínua Ativa" else "Ativar Coleta Contínua",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (snapshot.monitoringEnabled) "Toque para pausar sensores" else "Passos e FC em 2º plano",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = SAMSUNG_CARD,
                        contentColor = Color.White,
                    ),
                )
            }

            item(key = "health_refresh_remote") {
                CompactChip(
                    enabled = !isBusy && serverConfig.isConfigured,
                    onClick = {
                        scope.launch {
                            isBusy = true
                            HealthApiClient.fetchSummary(serverConfig)
                                .onSuccess { remote ->
                                    val merged = HealthLocalStore.applyServerSummary(context, remote)
                                    BridgeStateRepository.setHealthSnapshot(merged)
                                    isErrorBanner = false
                                    statusBanner = "Dados atualizados do servidor"
                                }
                                .onFailure { err ->
                                    isErrorBanner = true
                                    statusBanner = err.message ?: "Erro ao consultar servidor"
                                }
                            isBusy = false
                        }
                    },
                    label = { Text("Atualizar do Servidor", fontSize = 11.sp) },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = SAMSUNG_CARD,
                        contentColor = Color.White,
                    ),
                )
            }

            if (serverConfig.isConfigured) {
                item(key = "health_pwa_hint") {
                    val pwaUrl = "${serverConfig.baseUrl.trimEnd('/')}/health/"
                    Text(
                        text = "PWA no iPhone:\n$pwaUrl",
                        fontSize = 10.sp,
                        color = SAMSUNG_MUTED,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            if (showBackChip) {
                item(key = "health_back") {
                    CompactChip(
                        onClick = onBack,
                        label = { Text("Voltar", fontSize = 11.sp) },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = MaterialTheme.colors.surface,
                            contentColor = Color.White,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun SamsungActivityRingsCard(snapshot: LocalHealthSnapshot) {
    val stepsProgress = (snapshot.steps / GOAL_STEPS).coerceIn(0f, 1f)
    val calProgress = (snapshot.calories / GOAL_CALORIES).coerceIn(0f, 1f)
    val distProgress = (snapshot.distanceMeters / GOAL_DISTANCE_M).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(SAMSUNG_CARD)
            .border(1.dp, SAMSUNG_CARD_BORDER, RoundedCornerShape(24.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(112.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 8.dp.toPx()
                val gap = 3.dp.toPx()
                val ringSpecs = listOf(
                    Triple(0f, stepsProgress, SAMSUNG_MINT),
                    Triple(strokeWidth + gap, calProgress, SAMSUNG_ORANGE),
                    Triple((strokeWidth + gap) * 2f, distProgress, SAMSUNG_CYAN),
                )
                ringSpecs.forEach { (inset, progress, color) ->
                    val pad = strokeWidth / 2f + inset
                    val arcSize = Size(size.width - pad * 2f, size.height - pad * 2f)
                    val topLeft = Offset(pad, pad)
                    drawArc(
                        color = color.copy(alpha = 0.18f),
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                    if (progress > 0f) {
                        drawArc(
                            color = color,
                            startAngle = -90f,
                            sweepAngle = 360f * progress.coerceAtLeast(0.04f),
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                        )
                    }
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "${snapshot.steps}",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
                Text(
                    text = "passos",
                    fontSize = 9.sp,
                    color = SAMSUNG_MUTED,
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            RingMetricPill(label = "Passos", value = "${snapshot.steps}", color = SAMSUNG_MINT)
            RingMetricPill(label = "Kcal", value = "${snapshot.calories}", color = SAMSUNG_ORANGE)
            val kmTxt = String.format(Locale.US, "%.1fkm", snapshot.distanceMeters / 1000.0)
            RingMetricPill(label = "Dist", value = kmTxt, color = SAMSUNG_CYAN)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            RingMetricPill(label = "Andares", value = "${snapshot.floors}", color = SAMSUNG_MINT)
            RingMetricPill(label = "Elevação", value = "${snapshot.elevationGainMeters}m", color = SAMSUNG_CYAN)
        }
    }
}

@Composable
private fun SamsungSleepCard(snapshot: LocalHealthSnapshot) {
    val sleepText = when {
        snapshot.sleepMinutes > 0 -> {
            val h = snapshot.sleepMinutes / 60L
            val m = snapshot.sleepMinutes % 60L
            "${h}h${String.format(Locale.US, "%02d", m)}"
        }
        snapshot.isSleeping -> "Dormindo..."
        else -> "--"
    }
    val subText = when {
        snapshot.sleepStartAt > 0 && snapshot.sleepEndAt > snapshot.sleepStartAt -> {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            "${fmt.format(Date(snapshot.sleepStartAt * 1000L))} – ${fmt.format(Date(snapshot.sleepEndAt * 1000L))}"
        }
        snapshot.isSleeping -> "Ciclo de sono em andamento"
        snapshot.monitoringEnabled -> "Aguardando ciclo de sono"
        else -> "Ative a coleta contínua abaixo"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(SAMSUNG_CARD)
            .border(1.dp, SAMSUNG_CARD_BORDER, RoundedCornerShape(22.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(SAMSUNG_SLEEP.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                MoonGlyph(color = SAMSUNG_SLEEP, size = 16.dp)
            }
            Column {
                Text(
                    text = sleepText,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
                Text(
                    text = subText,
                    fontSize = 9.sp,
                    color = SAMSUNG_MUTED,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = "Sono",
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = SAMSUNG_SLEEP,
        )
    }
}

@Composable
private fun MoonGlyph(color: Color, size: Dp) {
    Canvas(modifier = Modifier.size(size)) {
        drawCircle(color = color, radius = this.size.minDimension * 0.45f)
        drawCircle(
            color = Color(0xFF171A1F),
            radius = this.size.minDimension * 0.36f,
            center = Offset(this.size.width * 0.68f, this.size.height * 0.34f),
        )
    }
}

@Composable
private fun SamsungHeartRateCard(
    snapshot: LocalHealthSnapshot,
    isMeasuring: Boolean,
    enabled: Boolean,
    onMeasureClick: () -> Unit,
) {
    val pulseTransition = rememberInfiniteTransition(label = "heart_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isMeasuring) 1.24f else 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 520),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "heart_scale",
    )

    val timeLabel = when {
        isMeasuring -> "Lendo pulso..."
        snapshot.lastBpmAt > 0 -> {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            "Medido às ${fmt.format(Date(snapshot.lastBpmAt * 1000L))}"
        }
        else -> "Toque para medir"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(SAMSUNG_CARD)
            .border(
                width = 1.dp,
                color = if (isMeasuring) SAMSUNG_HEART.copy(alpha = 0.65f) else SAMSUNG_CARD_BORDER,
                shape = RoundedCornerShape(22.dp),
            )
            .clickable(enabled = enabled, onClick = onMeasureClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(SAMSUNG_HEART.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                HeartGlyph(
                    color = SAMSUNG_HEART,
                    size = 18.dp,
                    modifier = Modifier.scale(pulseScale),
                )
            }
            Column {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = if (snapshot.lastBpm > 0) "${snapshot.lastBpm.toInt()}" else "--",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = "bpm",
                        fontSize = 11.sp,
                        color = SAMSUNG_HEART,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                Text(
                    text = timeLabel,
                    fontSize = 9.sp,
                    color = SAMSUNG_MUTED,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(if (isMeasuring) Color(0xFF3E1C24) else SAMSUNG_HEART)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text(
                text = if (isMeasuring) "..." else "Medir",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (isMeasuring) Color.White else Color.Black,
            )
        }
    }
}

@Composable
private fun RingMetricPill(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(
                text = value,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
        Text(text = label, fontSize = 9.sp, color = SAMSUNG_MUTED)
    }
}

@Composable
private fun HeartGlyph(
    color: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.88f)
            cubicTo(w * 0.1f, h * 0.62f, 0f, h * 0.36f, w * 0.12f, h * 0.19f)
            cubicTo(w * 0.24f, h * 0.04f, w * 0.44f, h * 0.08f, w * 0.5f, h * 0.24f)
            cubicTo(w * 0.56f, h * 0.08f, w * 0.76f, h * 0.04f, w * 0.88f, h * 0.19f)
            cubicTo(w, h * 0.36f, w * 0.9f, h * 0.62f, w * 0.5f, h * 0.88f)
            close()
        }
        drawPath(path = path, color = color)
    }
}
