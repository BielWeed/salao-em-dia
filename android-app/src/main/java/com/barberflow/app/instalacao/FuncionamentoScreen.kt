package com.barberflow.app.instalacao

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import com.barberflow.app.HealthPanel
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.acknowledgeUncertainAndWarnings
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.messaging.DismissedConfirmationWarning
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.StoppedWithoutWarning
import com.barberflow.app.messaging.StoppedWithoutWarningCounts
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.saveBusinessTimezone
import com.barberflow.app.screens.Execute
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.askOnScreen
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.updateScreenAfterSave
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val FUNCIONAMENTO_MESSAGING_KEYS = setOf(
    "diagnostic",
    "diagnostic_at",
    "op_dismissed_confirmations",
)

/**
 * Tela Funcionamento no visual aprovado da Bateria:
 * 1) Cartão "Como está o robô" em linguagem simples, lendo as mesmas fontes da Instalação e do HealthPanel;
 * 2) Cartão "Último aviso do robô" com o último diagnóstico registrado em linguagem simples;
 * 3) Cartão "Horário da agenda" com escolha por lista de rádio (sem digitar fuso técnico);
 * 4) Cartão recolhido "Ferramentas de suporte" com diagnóstico completo.
 */
@Composable
internal fun FuncionamentoPanel(
    db: AppDatabase,
    zone: ZoneId,
    busy: Boolean,
    execute: Execute,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(busy)
    val busyEffective = busy || executionState?.busy == true
    fun isBusyNow(): Boolean = busyNow ||
        currentExecutionState?.busy == true ||
        currentExecutionState?.inFlight?.get() == true
    BackHandler(enabled = busyEffective) {}
    val settings = remember(context) { MessagingSettings(context) }

    val robot by rememberRobotStatus(db)
    var health by remember(db) { mutableStateOf(InstallationHealth()) }
    var lastDiagnostic by remember(settings) { mutableStateOf("Nenhum evento") }
    var lastDiagnosticAt by remember(settings) { mutableStateOf(0L) }
    var diagnosticLoaded by remember(settings) { mutableStateOf(false) }
    var diagnosticFailed by remember(settings) { mutableStateOf(false) }
    var dismissedWarnings by remember(settings) {
        mutableStateOf<List<DismissedConfirmationWarning>>(emptyList())
    }
    var diagnosticNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var stoppedWithoutWarning by remember { mutableStateOf<StoppedWithoutWarningCounts?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var healthPanelRefresh by rememberSaveable { mutableIntStateOf(0) }

    suspend fun refreshFuncionamentoState() {
        health = try {
            readInstallationHealth(context, db)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            InstallationHealth(outbox = null, batteryRestricted = null, failed = true)
        }
        try {
            val (diagnostic, diagnosticAt, dismissed) = withContext(Dispatchers.IO) {
                Triple(
                    settings.lastDiagnostic,
                    settings.lastDiagnosticAt,
                    settings.dismissedConfirmationWarnings,
                )
            }
            lastDiagnostic = diagnostic
            lastDiagnosticAt = diagnosticAt
            dismissedWarnings = dismissed
            diagnosticLoaded = true
            diagnosticFailed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Sem primeira leitura concluída ou sem aviso conhecido, exibe erro de leitura; se já há aviso exibido ou dispensado, mantém os últimos valores conhecidos.
            diagnosticFailed = true
            Log.w("FuncionamentoScreen", "não consegui ler diagnóstico do robô: ${error.javaClass.simpleName}")
        }
        try {
            stoppedWithoutWarning = withContext(Dispatchers.IO) { StoppedWithoutWarning.read(context) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Sem o contador a linha some; o resto da tela segue.
            Log.w("FuncionamentoScreen", "não consegui ler contador de parada sem aviso: ${error.javaClass.simpleName}")
        }
        diagnosticNowMs = System.currentTimeMillis()
    }

    val refreshSignal = remember { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(context, refreshSignal) {
        val appContext = context.applicationContext ?: context
        val messagingPrefs = appContext.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in FUNCIONAMENTO_MESSAGING_KEYS) {
                refreshSignal.trySend(Unit)
            }
        }
        messagingPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { messagingPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    LaunchedEffect(db, owner, settings, refreshTick, refreshSignal) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch {
                db.invalidationTrackerFlow("outbox", emitInitialState = true)
                    .flowOn(Dispatchers.IO)
                    .conflate()
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) throw cause
                        if (cause !is Exception) throw cause
                        Log.w("FuncionamentoScreen", "não consegui observar outbox: ${cause.javaClass.simpleName}")
                        refreshSignal.trySend(Unit)
                        withContext(Dispatchers.Main.immediate) { delay(1_000L) }
                        true
                    }
                    .collect {
                        refreshSignal.trySend(Unit)
                    }
            }
            // Garante atualização imediata na entrada/retomada de RESUMED (coalescida com invalidações simultâneas).
            refreshSignal.trySend(Unit)
            while (true) {
                refreshSignal.receive()
                refreshFuncionamentoState()
            }
        }
    }

    val avisosLines = remember(robot, stoppedWithoutWarning, zone, storeZoneLoaded) {
        val stoppedForDisplay = if (storeZoneLoaded) {
            stoppedWithoutWarning
        } else {
            stoppedWithoutWarning?.copy(lastAt = 0L)
        }
        buildFuncionamentoAvisosLines(robot, stoppedForDisplay, zone)
    }
    // "Avisos ligados/desligados" fica no cartão principal. O contador "parou sem avisar" é de suporte: a dona pediu que
    // ficasse escondido (17/12), então só aparece dentro de "Ferramentas de suporte", recolhido por padrão.
    val statusLines = remember(robot, health, dismissedWarnings, zone, avisosLines) {
        buildFuncionamentoStatusLines(
            robot = robot,
            outbox = health.outbox,
            batteryRestricted = health.batteryRestricted,
            diagnosticFailed = health.failed,
            zone = zone,
            dismissedConfirmations = dismissedWarnings.size,
        ) + avisosLines.filter { it.id != STOPPED_WITHOUT_WARNING_LINE_ID }
    }
    val stoppedWithoutWarningLine = avisosLines.firstOrNull { it.id == STOPPED_WITHOUT_WARNING_LINE_ID }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Como está o robô",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Column(modifier = Modifier.fillMaxWidth()) {
                statusLines.forEachIndexed { index, line ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                    StatusLineRow(line = line)
                }
            }
        }
    }

    val diagnosticText = remember(lastDiagnostic) {
        friendlyRobotDiagnostic(lastDiagnostic)
    }
    val hasDiagnosticWarning = remember(lastDiagnostic) {
        val clean = lastDiagnostic.trim()
        clean.isNotEmpty() && clean != "Nenhum evento"
    }
    val diagnosticTimeLabel = remember(lastDiagnosticAt, diagnosticNowMs, zone, storeZoneLoaded) {
        if (storeZoneLoaded && lastDiagnosticAt > 0L) {
            formatRobotDiagnosticTime(
                nowEpochMs = diagnosticNowMs,
                atEpochMs = lastDiagnosticAt,
                zone = zone,
            )
        } else {
            null
        }
    }

    val uncertainCount: Long? = if (health.failed) null else health.outbox?.uncertain?.coerceAtLeast(0L)
    val hasUncertainReplies = uncertainCount != null && uncertainCount > 0L
    val outboxPendingCheck = !health.failed && health.outbox == null
    val cleanDiagnostic = lastDiagnostic.trim()
    val showGeneralDiagnostic = dismissedWarnings.isEmpty() || (
        cleanDiagnostic != MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC &&
            dismissedWarnings.none { it.message == cleanDiagnostic }
        )
    val generalDiagnosticText: String = when {
        !diagnosticLoaded && diagnosticFailed -> "Não foi possível conferir os avisos agora."
        !diagnosticLoaded -> "Conferindo avisos…"
        !hasDiagnosticWarning && dismissedWarnings.isEmpty() && (health.failed || diagnosticFailed) ->
            "Não foi possível conferir os avisos agora."
        !hasDiagnosticWarning && dismissedWarnings.isEmpty() && outboxPendingCheck -> "Conferindo avisos…"
        else -> diagnosticText
    }
    val generalDiagnosticChecking = (!diagnosticLoaded && !diagnosticFailed) ||
        (diagnosticLoaded && !hasDiagnosticWarning && dismissedWarnings.isEmpty() && outboxPendingCheck)
    val generalDiagnosticFailed = (!diagnosticLoaded && diagnosticFailed) ||
        (diagnosticLoaded && !hasDiagnosticWarning && dismissedWarnings.isEmpty() && (health.failed || diagnosticFailed))

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Último aviso do robô",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            if (hasUncertainReplies || dismissedWarnings.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                    shadowElevation = 0.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (uncertainCount != null && uncertainCount > 0L) {
                            Text(
                                text = if (uncertainCount == 1L) {
                                    "1 resposta com resultado incerto. Confira a conversa no WhatsApp."
                                } else {
                                    "$uncertainCount respostas com resultado incerto. Confira as conversas no WhatsApp."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        dismissedWarnings.forEach { warning ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = warning.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                val warningTime = if (storeZoneLoaded) {
                                    formatRobotDiagnosticTime(
                                        nowEpochMs = diagnosticNowMs,
                                        atEpochMs = warning.recordedAt,
                                        zone = zone,
                                    )
                                } else {
                                    null
                                }
                                if (warningTime != null) {
                                    Text(
                                        text = warningTime,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            enabled = !busyEffective,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (isBusyNow()) return@OutlinedButton
                                execute {
                                    // Sob a mesma trava do envio: não marca como falha uma resposta ainda em envio
                                    // nem limpa avisos durante restauração, exclusão ou novo aviso.
                                    val (counts, nextPrefs) = try {
                                        finishDespiteRotation {
                                            acknowledgeUncertainAndWarnings(db) {
                                                val clearedCount = settings.clearDismissedConfirmationWarnings()
                                                clearedCount to Triple(
                                                    settings.dismissedConfirmationWarnings,
                                                    settings.lastDiagnostic,
                                                    settings.lastDiagnosticAt,
                                                )
                                            }
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (notice: FeedbackNotice) {
                                        throw notice
                                    } catch (_: Exception) {
                                        throw FeedbackNotice("Não foi possível atualizar o aviso agora. Tente novamente.")
                                    }
                                    val (updated, cleared) = counts
                                    val (nextDismissed, nextDiagnostic, nextDiagnosticAt) = nextPrefs
                                    if (
                                        updateScreenAfterSave {
                                            dismissedWarnings = nextDismissed
                                            lastDiagnostic = nextDiagnostic
                                            lastDiagnosticAt = nextDiagnosticAt
                                            diagnosticLoaded = true
                                            diagnosticFailed = false
                                            healthPanelRefresh++
                                        }
                                    ) {
                                        val nextHealth = try {
                                            readInstallationHealth(context, db)
                                        } catch (_: CancellationException) {
                                            // Tela descartada pelo giro: a recriada lê o estado sozinha, mas o aviso segue.
                                            null
                                        } catch (_: Exception) {
                                            null
                                        }
                                        updateScreenAfterSave {
                                            if (nextHealth != null) health = nextHealth
                                            refreshTick++
                                        }
                                    }
                                    when {
                                        updated > 0 && cleared > 0 ->
                                            "Respostas incertas e avisos de confirmação marcados como conferidos. Nada foi reenviado."
                                        updated > 0 ->
                                            "Respostas incertas marcadas como conferidas. Nada foi reenviado."
                                        cleared > 0 ->
                                            "Avisos de confirmação marcados como conferidos. Nada foi reenviado."
                                        else ->
                                            "Nenhum aviso pendente."
                                    }
                                }
                            },
                        ) {
                            Text("Já conferi")
                        }
                    }
                }
            }
            if (showGeneralDiagnostic) {
                Text(
                    text = generalDiagnosticText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        generalDiagnosticFailed -> MaterialTheme.colorScheme.error
                        generalDiagnosticChecking -> MaterialTheme.colorScheme.onSurfaceVariant
                        hasDiagnosticWarning -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = if (generalDiagnosticChecking) {
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    } else {
                        Modifier
                    },
                )
                if (diagnosticLoaded && !generalDiagnosticChecking && !generalDiagnosticFailed && diagnosticTimeLabel != null) {
                    Text(
                        text = diagnosticTimeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    var timezoneTouched by rememberSaveable { mutableStateOf(false) }
    var selectedZoneId by rememberSaveable { mutableStateOf(if (storeZoneLoaded) zone.id else "") }
    var pendingTimezoneId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingAffectedAppointments by rememberSaveable { mutableIntStateOf(0) }
    var pendingAffectedPartialBlocks by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(zone.id, storeZoneLoaded) {
        if (storeZoneLoaded && !timezoneTouched) {
            selectedZoneId = zone.id
        }
    }
    val timezoneOptions = remember(zone.id, selectedZoneId, storeZoneLoaded) {
        val base = if (storeZoneLoaded) timezoneOptionsFor(zone.id) else BRAZIL_TIMEZONE_OPTIONS
        val clean = selectedZoneId.trim()
        if (clean.isEmpty() || base.any { it.id == clean }) {
            base
        } else {
            base + TimezoneOption(id = clean, label = timezoneLabel(clean))
        }
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Horário da agenda",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = if (storeZoneLoaded) "Atual: ${timezoneLabel(zone.id)}" else "Atual: carregando…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                timezoneOptions.forEach { option ->
                    TimezoneOptionCard(
                        option = option,
                        selected = (storeZoneLoaded || timezoneTouched) && selectedZoneId == option.id,
                        enabled = !busyEffective,
                        onSelect = {
                            if (isBusyNow()) return@TimezoneOptionCard
                            timezoneTouched = true
                            selectedZoneId = option.id
                        },
                    )
                }
            }

            GuiaPrimaryStepButton(
                label = "Salvar horário",
                // Antes de o banco responder, o fuso na tela é o padrão, não o da agenda.
                enabled = !busyEffective && storeZoneLoaded && selectedZoneId.isNotBlank(),
                onClick = {
                    if (isBusyNow()) return@GuiaPrimaryStepButton
                    val chosenZoneId = selectedZoneId.trim()
                    execute {
                        val validZone = ZoneId.of(chosenZoneId)
                        val nowEpochMs = System.currentTimeMillis()
                        // Checa e, sem impacto, grava na mesma transação para não salvar sem perguntar se chegar agendamento no meio.
                        val (impact, adjustedBlocks) = finishDespiteRotation {
                            db.withTransaction {
                                val dao = db.dao()
                                val current = dao.settingsValue() ?: BotSettingsEntity()
                                val currentZone = runCatching { ZoneId.of(current.timezone) }
                                    .getOrDefault(ZoneId.of("America/Sao_Paulo"))
                                val changeImpact = if (currentZone == validZone) {
                                    TimezoneChangeImpact(0, 0)
                                } else {
                                    evaluateTimezoneChangeImpact(
                                        oldZone = currentZone,
                                        newZone = validZone,
                                        appointments = dao.futureConfirmedAppointments(nowEpochMs),
                                        timeBlocks = dao.timeBlocksOverlapping(nowEpochMs, Long.MAX_VALUE),
                                        nowEpochMs = nowEpochMs,
                                    )
                                }
                                val adjusted: Int? = if (changeImpact.requiresConfirmation) {
                                    null
                                } else {
                                    saveBusinessTimezone(db, validZone)
                                }
                                changeImpact to adjusted
                            }
                        }
                        if (adjustedBlocks == null) {
                            askOnScreen {
                                pendingTimezoneId = validZone.id
                                pendingAffectedAppointments = impact.affectedAppointments
                                pendingAffectedPartialBlocks = impact.affectedPartialBlocks
                            }
                            ""
                        } else {
                            updateScreenAfterSave {
                                timezoneTouched = false
                                selectedZoneId = validZone.id
                            }
                            formatTimezoneSaveMessage(adjustedBlocks)
                        }
                    }
                },
            )
        }
    }

    var supportToolsOpen by rememberSaveable { mutableStateOf(false) }

    InstalacaoCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(enabled = !busyEffective, role = Role.Button) {
                        if (!isBusyNow()) supportToolsOpen = !supportToolsOpen
                    }
                    .semantics { stateDescription = if (supportToolsOpen) "Expandido" else "Recolhido" }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Ferramentas de suporte",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Diagnóstico técnico do aparelho",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (supportToolsOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (supportToolsOpen) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (stoppedWithoutWarningLine != null) StatusLineRow(line = stoppedWithoutWarningLine)
                    HealthPanel(
                        db = db,
                        zone = zone,
                        externalRefreshKey = healthPanelRefresh,
                        onAcknowledged = {
                            dismissedWarnings = emptyList()
                            refreshTick++
                        },
                        hostBusy = busyEffective,
                        hostExecute = execute,
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    val targetZoneId = pendingTimezoneId
    if (targetZoneId != null) {
        val impact = TimezoneChangeImpact(
            affectedAppointments = pendingAffectedAppointments,
            affectedPartialBlocks = pendingAffectedPartialBlocks,
        )
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) pendingTimezoneId = null },
            title = {
                BoxWithConstraints {
                    val density = LocalDensity.current
                    val measurer = rememberTextMeasurer()
                    val baseStyle = LocalTextStyle.current
                    val availablePx = constraints.maxWidth
                    val fittedStyle = remember("Trocar o fuso?", baseStyle, availablePx, density, measurer) {
                        estiloSemPartirPalavra("Trocar o fuso?", baseStyle, availablePx, measurer)
                    }
                    Text(
                        text = "Trocar o fuso?",
                        style = fittedStyle,
                        maxLines = Int.MAX_VALUE,
                        modifier = Modifier.semantics { heading() },
                    )
                }
            },
            text = {
                Text(
                    text = timezoneChangeConfirmationMessage(impact),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (pendingTimezoneId == null || isBusyNow()) return@TextButton
                        pendingTimezoneId = null
                        execute {
                            val validZone = ZoneId.of(targetZoneId)
                            val adjustedBlocks = finishDespiteRotation {
                                saveBusinessTimezone(db, validZone)
                            }
                            updateScreenAfterSave {
                                timezoneTouched = false
                                selectedZoneId = validZone.id
                            }
                            formatTimezoneSaveMessage(adjustedBlocks)
                        }
                    },
                ) { Text("Trocar") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) pendingTimezoneId = null },
                ) { Text("Voltar") }
            },
        )
    }
}

private val DIAGNOSTIC_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
private val DIAGNOSTIC_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", DIAGNOSTIC_LOCALE)
private val DIAGNOSTIC_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM", DIAGNOSTIC_LOCALE)

internal fun formatTimezoneSaveMessage(adjustedAllDayBlocks: Int): String = when {
    adjustedAllDayBlocks <= 0 ->
        "Fuso horário salvo."
    adjustedAllDayBlocks == 1 ->
        "Fuso horário salvo. 1 folga de dia inteiro foi ajustada para o novo fuso."
    else ->
        "Fuso horário salvo. $adjustedAllDayBlocks folgas de dia inteiro foram ajustadas para o novo fuso."
}

/**
 * Traduz textos técnicos conhecidos de [MessagingSettings.lastDiagnostic] para linguagem simples.
 * Mensagens não mapeadas são devolvidas como estão.
 */
fun friendlyRobotDiagnostic(raw: String): String = when (raw.trim()) {
    "Notificação sem metadados seguros; nenhum agendamento processado." ->
        "Chegou uma mensagem que o robô não conseguiu identificar com segurança, então ele não respondeu."
    "Resposta encaminhada à ação Android; entrega não confirmada." ->
        "O robô respondeu à última mensagem."
    "Resposta não concluída; confira a conversa. Nenhum reenvio incerto será feito." ->
        "O robô tentou responder e não conseguiu. Confira a conversa no WhatsApp."
    "Automação pausada após três falhas. Confira notificações e conversas." ->
        "O robô parou depois de três tentativas sem sucesso. Confira as notificações e as conversas."
    "Pausado: fila operacional indisponível.",
    "Pausado: fila de eventos indisponível ou cheia." ->
        "O robô parou por uma falha interna ao ler as mensagens. Confira as conversas no WhatsApp e ligue o robô de novo."
    "Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas." ->
        "Muitas mensagens ao mesmo tempo; o robô vai avaliar as novas em instantes."
    "Notificações do Android indisponíveis no momento." ->
        "O Android não entregou as notificações agora. Confira se o acesso às notificações continua ligado."
    "Notificação inválida; conteúdo ignorado." ->
        "Chegou uma notificação fora do padrão do WhatsApp e o robô ignorou por segurança."
    "Nenhum evento", "" ->
        "Nenhum aviso até agora."
    else -> raw
}

/**
 * Formata o instante do último aviso do robô no fuso informado:
 * - hoje: "HH:mm"
 * - ontem: "Ontem às HH:mm"
 * - outro dia: "dd/MM às HH:mm"
 * Retorna `null` quando `atEpochMs <= 0`.
 */
fun formatRobotDiagnosticTime(
    nowEpochMs: Long,
    atEpochMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    if (atEpochMs <= 0L) return null
    val target = Instant.ofEpochMilli(atEpochMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    val time = target.format(DIAGNOSTIC_TIME_FORMATTER)
    return when (val date = target.toLocalDate()) {
        today -> time
        today.minusDays(1) -> "Ontem às $time"
        else -> "${date.format(DIAGNOSTIC_DATE_FORMATTER)} às $time"
    }
}

@Composable
private fun StatusLineRow(line: FuncionamentoStatusLine) {
    val dotColor = when (line.tone) {
        FuncionamentoStatusTone.OK -> BarberColors.Ok
        FuncionamentoStatusTone.ATTENTION -> MaterialTheme.colorScheme.primary
        FuncionamentoStatusTone.ERROR -> MaterialTheme.colorScheme.error
        FuncionamentoStatusTone.CHECKING -> GuiaFutureCircleBorder
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = line.text,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (line.tone == FuncionamentoStatusTone.ERROR) FontWeight.Medium else FontWeight.Normal,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TimezoneOptionCard(
    option: TimezoneOption,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val borderWidth = if (selected) 2.dp else 1.dp
    val backgroundColor = if (selected) MaterialTheme.colorScheme.surface else GuiaCardFutureBackground

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onSelect,
            ),
        shape = RoundedCornerShape(12.dp),
        color = backgroundColor,
        border = BorderStroke(borderWidth, borderColor),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = MaterialTheme.colorScheme.primary,
                    unselectedColor = GuiaFutureCircleBorder,
                ),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
