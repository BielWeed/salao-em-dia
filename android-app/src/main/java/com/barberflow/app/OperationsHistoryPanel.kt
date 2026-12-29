package com.barberflow.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.invalidationTrackerFlow
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ReminderStore
import com.barberflow.app.history.AUTO_REFRESH_INTERVAL_MS
import com.barberflow.app.history.BookingChoiceModel
import com.barberflow.app.history.DEFAULT_REMINDER_LEAD_MINUTES
import com.barberflow.app.history.HistoryEventModel
import com.barberflow.app.history.HistoryScreenModel
import com.barberflow.app.history.MAX_REMINDER_LEAD_MINUTES
import com.barberflow.app.history.MAX_VISIBLE_HISTORY_ITEMS
import com.barberflow.app.history.MIN_REMINDER_LEAD_MINUTES
import com.barberflow.app.history.ReminderCardModel
import com.barberflow.app.history.ReminderLeadOption
import com.barberflow.app.history.ReminderStatusKind
import com.barberflow.app.history.buildHistoryScreenModel
import com.barberflow.app.history.collectHistoryReferencedAppointmentIds
import com.barberflow.app.history.collectHistoryReferencedClientIds
import com.barberflow.app.history.computeReminderDueEpochMs
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.history.isValidReminderLeadMinutes
import com.barberflow.app.history.parseCustomReminderLeadMinutes
import com.barberflow.app.history.reminderCreateFeedback
import com.barberflow.app.history.reminderRequestKey
import com.barberflow.app.instalacao.GuiaAllDoneBannerBackground
import com.barberflow.app.instalacao.GuiaCardDoneBackground
import com.barberflow.app.instalacao.GuiaCardFutureBackground
import com.barberflow.app.instalacao.GuiaCardShape
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.operationalExecute
import com.barberflow.app.ui.rememberLugarDaLinha
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.ui.updateScreenAfterSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Volatile
internal var historyNowEpochMs: () -> Long = System::currentTimeMillis

private data class HistoryRawSnapshot(
    val appointments: List<AppointmentEntity>,
    val reminders: List<ReminderEntity>,
    val audit: List<AuditEventEntity>,
    val clients: List<ClientEntity>,
    val zone: ZoneId,
    val emittedAtEpochMs: Long,
    val emittedSeq: Long,
)

private data class HistoryScopedSnapshot(
    val reminders: List<ReminderEntity>,
    val audit: List<AuditEventEntity>,
    val zone: ZoneId,
    val emittedAtEpochMs: Long,
    val emittedSeq: Long,
)

private const val HISTORY_IN_QUERY_CHUNK_SIZE = 500

private fun resolveHistoryZone(timezone: String?): ZoneId =
    runCatching { ZoneId.of(timezone ?: "America/Sao_Paulo") }
        .getOrDefault(ZoneId.of("America/Sao_Paulo"))

private val EmptyHistoryScreenModel = HistoryScreenModel(
    reminders = emptyList(),
    hasMoreReminders = false,
    futureBookings = emptyList(),
    visibleBookings = emptyList(),
    hasMoreBookings = false,
    events = emptyList(),
    hasMoreEvents = false,
)

private val ChipShape = RoundedCornerShape(12.dp)
private val ActionButtonShape = RoundedCornerShape(12.dp)
private val BadgeShape = RoundedCornerShape(10.dp)

internal class HistoryDataFlows(
    val appointments: () -> Flow<List<AppointmentEntity>>,
    val displayReminders: () -> Flow<List<ReminderEntity>>,
    val auditEvents: () -> Flow<List<AuditEventEntity>>,
    val clients: () -> Flow<List<ClientEntity>>,
    val settings: () -> Flow<BotSettingsEntity?>,
    val tableInvalidations: (() -> Flow<Unit>)? = null,
    val loadScoped: (suspend (
        reminders: List<ReminderEntity>,
        audit: List<AuditEventEntity>,
        nowEpochMs: Long,
    ) -> Pair<List<AppointmentEntity>, List<ClientEntity>>)? = null,
) {
    companion object {
        fun from(
            db: AppDatabase,
            futureAppointmentsLimit: Int = MAX_VISIBLE_HISTORY_ITEMS + 1,
        ): HistoryDataFlows = HistoryDataFlows(
            appointments = { db.dao().appointments() },
            displayReminders = { db.dao().displayReminders() },
            auditEvents = { db.dao().auditEvents() },
            clients = { db.dao().clients() },
            settings = { db.dao().settings() },
            tableInvalidations = {
                db.invalidationTrackerFlow("appointments", "clients", emitInitialState = true)
                    .conflate()
                    .map { Unit }
                    .flowOn(Dispatchers.IO)
            },
            loadScoped = { reminders, audit, nowEpochMs ->
                withContext(Dispatchers.IO) {
                    val dao = db.dao()
                    val visibleReminders = reminders.take(MAX_VISIBLE_HISTORY_ITEMS)
                    val visibleEvents = audit
                        .sortedByDescending { it.occurredAt }
                        .take(MAX_VISIBLE_HISTORY_ITEMS)
                    val futureAppointments = dao.futureConfirmedAppointmentsStartingAfter(
                        nowEpochMs,
                        futureAppointmentsLimit,
                    )
                    val futureById = futureAppointments.associateBy { it.id }
                    val referencedIds = collectHistoryReferencedAppointmentIds(visibleReminders, visibleEvents)
                        .filterNot { it in futureById }
                    val referencedAppointments = if (referencedIds.isEmpty()) {
                        emptyList()
                    } else {
                        referencedIds.distinct().chunked(HISTORY_IN_QUERY_CHUNK_SIZE).flatMap { chunk ->
                            dao.appointmentsByIds(chunk)
                        }
                    }
                    val scopedAppointments = (futureAppointments + referencedAppointments).distinctBy { it.id }
                    val appointmentsById = scopedAppointments.associateBy { it.id }
                    val neededClientIds = collectHistoryReferencedClientIds(
                        visibleReminders = visibleReminders,
                        visibleEvents = visibleEvents,
                        appointmentsById = appointmentsById,
                        futureAppointments = futureAppointments,
                    )
                    val scopedClients = if (neededClientIds.isEmpty()) {
                        emptyList()
                    } else {
                        neededClientIds.distinct().chunked(HISTORY_IN_QUERY_CHUNK_SIZE).flatMap { chunk ->
                            dao.clientsByIds(chunk)
                        }
                    }
                    scopedAppointments to scopedClients
                }
            },
        )
    }
}

/** Lista de lembretes e histórico na própria tela; sem alarme em segundo plano nem envio no WhatsApp. */
@Composable
fun OperationsHistoryPanel(
    db: AppDatabase,
    hostBusy: Boolean = false,
    hostExecute: ((suspend () -> String) -> Unit)? = null,
) {
    val defaultFlows = remember(db) { HistoryDataFlows.from(db) }
    OperationsHistoryPanel(
        db = db,
        dataFlows = defaultFlows,
        hostBusy = hostBusy,
        hostExecute = hostExecute,
    )
}

@Composable
internal fun OperationsHistoryPanel(
    db: AppDatabase,
    dataFlows: HistoryDataFlows,
    hostBusy: Boolean = false,
    hostExecute: ((suspend () -> String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember(db) { ReminderStore(db) }

    var appointments by remember { mutableStateOf(emptyList<AppointmentEntity>()) }
    var model by remember { mutableStateOf<HistoryScreenModel?>(null) }

    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var localBusy by remember { mutableStateOf(false) }
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val hostBusyNow by rememberUpdatedState(hostBusy)
    val localBusyNow by rememberUpdatedState(localBusy)
    val busyEffective = hostBusy || localBusy || executionState?.busy == true
    var retryTrigger by remember { mutableIntStateOf(0) }
    val clockSeq = remember { AtomicLong(0L) }
    var nowTick by remember { mutableStateOf(historyNowEpochMs() to clockSeq.incrementAndGet()) }
    fun refreshNow() {
        nowTick = historyNowEpochMs() to clockSeq.incrementAndGet()
    }

    var feedback by rememberSaveable { mutableStateOf("") }
    var feedbackIsError by rememberSaveable { mutableStateOf(false) }
    var createFeedback by rememberSaveable { mutableStateOf("") }
    var createFeedbackIsError by rememberSaveable { mutableStateOf(false) }
    var selectedBookingId by rememberSaveable { mutableStateOf("") }
    var leadMinutes by rememberSaveable { mutableIntStateOf(DEFAULT_REMINDER_LEAD_MINUTES) }
    var useCustomLead by rememberSaveable { mutableStateOf(false) }
    var customLeadInput by rememberSaveable { mutableStateOf("") }
    var chooseBooking by rememberSaveable { mutableStateOf(false) }
    var cancelId by rememberSaveable { mutableStateOf<String?>(null) }
    var historyExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(db, dataFlows, retryTrigger) {
        loading = true
        failed = false
        model = null
        refreshNow()
        try {
            val loadScoped = dataFlows.loadScoped
            val tableInvalidations = dataFlows.tableInvalidations
            if (loadScoped != null && tableInvalidations != null) {
                combine(
                    dataFlows.displayReminders().distinctUntilChanged(),
                    dataFlows.auditEvents().distinctUntilChanged(),
                    dataFlows.settings().map { resolveHistoryZone(it?.timezone) }.distinctUntilChanged(),
                    tableInvalidations(),
                ) { pending, history, zone, _ ->
                    HistoryScopedSnapshot(
                        reminders = pending,
                        audit = history,
                        zone = zone,
                        emittedAtEpochMs = historyNowEpochMs(),
                        emittedSeq = clockSeq.incrementAndGet(),
                    )
                }
                    .combine(snapshotFlow { nowTick }) { raw, (tickNow, tickSeq) ->
                        raw to if (raw.emittedSeq >= tickSeq) raw.emittedAtEpochMs else tickNow
                    }
                    .collectLatest { (raw, effectiveNow) ->
                        val (scopedAppointments, scopedClients) = loadScoped(
                            raw.reminders,
                            raw.audit,
                            effectiveNow,
                        )
                        val computed = withContext(Dispatchers.Default) {
                            buildHistoryScreenModel(
                                appointments = scopedAppointments,
                                reminders = raw.reminders,
                                audit = raw.audit,
                                clients = scopedClients,
                                nowEpochMs = effectiveNow,
                                zone = raw.zone,
                            )
                        }
                        appointments = scopedAppointments
                        model = computed
                        loading = false
                    }
            } else {
                combine(
                    dataFlows.appointments(),
                    dataFlows.displayReminders().distinctUntilChanged(),
                    dataFlows.auditEvents().distinctUntilChanged(),
                    dataFlows.clients(),
                    dataFlows.settings().map { resolveHistoryZone(it?.timezone) }.distinctUntilChanged(),
                ) { bookings, pending, history, people, zone ->
                    HistoryRawSnapshot(
                        appointments = bookings,
                        reminders = pending,
                        audit = history,
                        clients = people,
                        zone = zone,
                        emittedAtEpochMs = historyNowEpochMs(),
                        emittedSeq = clockSeq.incrementAndGet(),
                    )
                }
                    .combine(snapshotFlow { nowTick }) { raw, (tickNow, tickSeq) ->
                        raw to if (raw.emittedSeq >= tickSeq) raw.emittedAtEpochMs else tickNow
                    }
                    .collectLatest { (raw, effectiveNow) ->
                        val computed = withContext(Dispatchers.Default) {
                            buildHistoryScreenModel(
                                appointments = raw.appointments,
                                reminders = raw.reminders,
                                audit = raw.audit,
                                clients = raw.clients,
                                nowEpochMs = effectiveNow,
                                zone = raw.zone,
                            )
                        }
                        appointments = raw.appointments
                        model = computed
                        loading = false
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            loading = false
        }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refreshNow()
                delay(AUTO_REFRESH_INTERVAL_MS)
            }
        }
    }

    val panelMounted = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) {
        panelMounted.set(true)
        onDispose { panelMounted.set(false) }
    }
    val executeInFlight = remember { AtomicBoolean(false) }
    fun isBusyNow(): Boolean =
        hostBusyNow ||
            localBusyNow ||
            executeInFlight.get() ||
            currentExecutionState?.busy == true ||
            currentExecutionState?.inFlight?.get() == true
    val runner = hostExecute ?: remember(scope) {
        operationalExecute(
            scope = scope,
            onBusyChange = { localBusy = it },
            onFeedback = { _, _ -> },
            inFlight = executeInFlight,
        )
    }
    fun execute(
        onResult: (String, Boolean) -> Unit = { message, isError ->
            feedback = message
            feedbackIsError = isError
        },
        action: suspend () -> Pair<String, Boolean>,
    ) {
        if (isBusyNow()) return
        feedback = ""
        createFeedback = ""
        runner {
            runInsideOverlay(
                onError = { message ->
                    if (!panelMounted.get()) throw FeedbackNotice(message)
                    onResult(message, true)
                    refreshNow()
                },
            ) {
                val (message, isError) = try {
                    finishDespiteRotation { action() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw FeedbackNotice("Não deu para concluir agora. Tente de novo em instantes.")
                }
                if (isError) throw FeedbackNotice(message)
                var appliedOnPanel = false
                if (
                    updateScreenAfterSave {
                        if (panelMounted.get()) {
                            onResult(message, false)
                            refreshNow()
                            appliedOnPanel = true
                        }
                    } && appliedOnPanel
                ) {
                    ""
                } else {
                    message
                }
            }
        }
    }
    val showCreateFeedback: (String, Boolean) -> Unit = { message, isError ->
        feedback = ""
        createFeedback = message
        createFeedbackIsError = isError
    }

    val currentModel = model ?: EmptyHistoryScreenModel
    val editable = !loading && !busyEffective && !failed
    // A janela some no primeiro toque; o segundo não pode dar por feito o lembrete de outro cliente, que ficou embaixo.
    val janela = rememberLugarDaLinha(if (cancelId != null || chooseBooking) 1 else 0)
    val selectedBooking = remember(currentModel.futureBookings, selectedBookingId) {
        currentModel.futureBookings.find { it.appointmentId == selectedBookingId }
    }
    val effectiveLeadMinutes = remember(useCustomLead, customLeadInput, leadMinutes) {
        if (useCustomLead) parseCustomReminderLeadMinutes(customLeadInput) else leadMinutes
    }
    val customLeadHasError = useCustomLead && customLeadInput.isNotBlank() && effectiveLeadMinutes == null
    val canCreateReminder = editable && selectedBooking != null && effectiveLeadMinutes != null &&
        isValidReminderLeadMinutes(effectiveLeadMinutes)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Lembretes e histórico",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "Não toca alarme: o lembrete aparece aqui nesta tela.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (loading || busyEffective) {
            LinearProgressIndicator(
                modifier = if (busyEffective && !loading) {
                    Modifier
                        .fillMaxWidth()
                        .semantics {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = "Em andamento…"
                        }
                } else {
                    Modifier.fillMaxWidth()
                },
            )
        }
        if (loading) {
            Text(
                text = "Carregando…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        if (failed) {
            HistoryErrorCard(
                message = "Não deu para ler os lembretes agora. Nada foi alterado.",
                onRetry = { if (!isBusyNow()) retryTrigger++ },
                enabled = !busyEffective,
            )
        }

        if (feedback.isNotBlank()) {
            HistoryFeedbackCard(
                message = feedback,
                isError = feedbackIsError,
                onDismiss = { feedback = "" },
            )
        }

        if (!loading && !failed) {
            // 1. Cartão "Lembretes de hoje e próximos"
            HistorySectionCard {
                Text(
                    text = "Lembretes de hoje e próximos",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                if (currentModel.reminders.isEmpty()) {
                    Text(
                        text = "Nenhum lembrete agora.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        currentModel.reminders.forEachIndexed { index, reminder ->
                            key(reminder.id) {
                                val lugar = rememberLugarDaLinha(index)
                                ReminderItemCard(
                                    reminder = reminder,
                                    enabled = editable,
                                    onMarkDone = {
                                        if (janela.podeTocar() && lugar.podeTocar()) {
                                            execute {
                                                if (store.markDone(reminder.id)) {
                                                    "Lembrete marcado como feito." to false
                                                } else {
                                                    "Esse lembrete já mudou de estado." to true
                                                }
                                            }
                                        }
                                    },
                                    onRequestCancel = {
                                        if (janela.podeTocar() && lugar.podeTocar() && !isBusyNow()) {
                                            cancelId = reminder.id
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (currentModel.hasMoreReminders) {
                        Text(
                            text = "Mostrando os 100 primeiros lembretes. Para ver todos, exporte em Instalação › Cópia de segurança.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 2. Cartão "Novo lembrete"
            HistorySectionCard {
                Text(
                    text = "Novo lembrete",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                if (currentModel.visibleBookings.isEmpty()) {
                    Text(
                        text = "Marque um horário futuro para criar um lembrete.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                BookingPickerButton(
                    selected = selectedBooking,
                    enabled = editable && currentModel.visibleBookings.isNotEmpty(),
                    onClick = { if (!isBusyNow()) chooseBooking = true },
                )

                if (currentModel.hasMoreBookings) {
                    Text(
                        text = "Mostrando os primeiros 100 horários futuros.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Quando lembrar",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LeadTimeChipGrid(
                        selectedMinutes = leadMinutes,
                        customSelected = useCustomLead,
                        enabled = editable,
                        onSelectPreset = { minutes ->
                            useCustomLead = false
                            leadMinutes = minutes
                            createFeedback = ""
                        },
                        onSelectCustom = {
                            useCustomLead = true
                            createFeedback = ""
                        },
                    )
                    if (useCustomLead) {
                        OutlinedTextField(
                            value = customLeadInput,
                            onValueChange = { next ->
                                customLeadInput = next.filter(Char::isDigit).take(6)
                                createFeedback = ""
                            },
                            label = { Text("Quantos minutos antes?") },
                            singleLine = true,
                            enabled = editable,
                            isError = customLeadHasError,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            supportingText = {
                                Text(
                                    text = if (customLeadHasError) {
                                        "Digite um número entre $MIN_REMINDER_LEAD_MINUTES e $MAX_REMINDER_LEAD_MINUTES minutos (até 7 dias)."
                                    } else {
                                        "De $MIN_REMINDER_LEAD_MINUTES a $MAX_REMINDER_LEAD_MINUTES minutos (até 7 dias)."
                                    },
                                    modifier = if (customLeadHasError) {
                                        Modifier.semantics { liveRegion = LiveRegionMode.Assertive }
                                    } else {
                                        Modifier
                                    },
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                GuiaPrimaryStepButton(
                    label = "Criar lembrete",
                    enabled = canCreateReminder,
                    onClick = {
                        val booking = appointments.firstOrNull {
                            it.id == selectedBookingId && it.status == "CONFIRMED"
                        }
                        val chosenLead = effectiveLeadMinutes
                        if (booking == null) {
                            showCreateFeedback("Esse horário não está mais disponível. Escolha outro horário.", true)
                        } else if (chosenLead == null) {
                            showCreateFeedback("Digite um número entre $MIN_REMINDER_LEAD_MINUTES e $MAX_REMINDER_LEAD_MINUTES minutos.", true)
                        } else {
                            val due = computeReminderDueEpochMs(booking.startsAtEpochMs, chosenLead)
                            if (due == null) {
                                showCreateFeedback("Não deu para criar o lembrete. Escolha outro tempo antes.", true)
                            } else {
                                val key = reminderRequestKey(booking.id, due)
                                execute(onResult = showCreateFeedback) {
                                    // O horário que a tela viu vai junto: se o robô remarcou nesse meio-tempo, o lembrete não nasce com vencimento velho.
                                    val created = store.create(
                                        booking.id,
                                        due,
                                        key,
                                        historyNowEpochMs(),
                                        expectedStartsAtEpochMs = booking.startsAtEpochMs,
                                    )
                                    val latest = if (created == null) db.dao().appointment(booking.id) else null
                                    val unavailable = created == null && (latest == null || latest.status != "CONFIRMED")
                                    val moved = created == null && !unavailable && latest?.startsAtEpochMs != booking.startsAtEpochMs
                                    reminderCreateFeedback(created?.status, moved, unavailable)
                                }
                            }
                        }
                    },
                )

                if (createFeedback.isNotBlank()) {
                    Text(
                        text = createFeedback,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (createFeedbackIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                liveRegion = if (createFeedbackIsError) {
                                    LiveRegionMode.Assertive
                                } else {
                                    LiveRegionMode.Polite
                                }
                            },
                    )
                }
            }

            // 3. Cartão "Histórico" (recolhido por padrão)
            CollapsibleHistoryCard(
                expanded = historyExpanded,
                loading = loading,
                events = currentModel.events,
                hasMoreEvents = currentModel.hasMoreEvents,
                onToggle = { historyExpanded = !historyExpanded },
            )
        }

        Spacer(Modifier.height(8.dp))
    }

    if (!loading && !failed && chooseBooking) {
        BookingPickerDialog(
            bookings = currentModel.visibleBookings,
            selectedId = selectedBookingId,
            hasMore = currentModel.hasMoreBookings,
            enabled = !busyEffective,
            onSelect = { id ->
                if (!isBusyNow()) {
                    selectedBookingId = id
                    createFeedback = ""
                    chooseBooking = false
                }
            },
            onDismiss = { if (!isBusyNow()) chooseBooking = false },
        )
    }

    if (!loading && !failed) {
        cancelId?.let { id ->
            AlertDialog(
                onDismissRequest = { if (!isBusyNow()) cancelId = null },
                title = { DialogTitleSemPartirPalavra("Cancelar este lembrete?") },
                text = {
                    Text(
                        text = "O horário do cliente continua marcado. Só o lembrete será cancelado.",
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !busyEffective && !loading,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = {
                            if (isBusyNow()) return@TextButton
                            cancelId = null
                            execute {
                                if (store.cancel(id)) {
                                    "Lembrete cancelado." to false
                                } else {
                                    "Esse lembrete já mudou de estado." to true
                                }
                            }
                        },
                    ) { Text("Cancelar lembrete") }
                },
                dismissButton = {
                    TextButton(
                        enabled = !busyEffective && !loading,
                        onClick = { if (!isBusyNow()) cancelId = null },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Manter") }
                },
            )
        }
    }
}

@Composable
private fun HistorySectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun HistoryErrorCard(
    message: String,
    onRetry: () -> Unit,
    enabled: Boolean,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Assertive },
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
            }
            OutlinedButton(
                onClick = onRetry,
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = ActionButtonShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text("Tentar de novo", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun HistoryFeedbackCard(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val background = if (isError) MaterialTheme.colorScheme.errorContainer else GuiaAllDoneBannerBackground
    val border = if (isError) MaterialTheme.colorScheme.error else BarberColors.Ok
    val textColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else BarberColors.OkText

    Surface(
        onClick = onDismiss,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .semantics {
                role = Role.Button
                liveRegion = if (isError) LiveRegionMode.Assertive else LiveRegionMode.Polite
            },
        shape = GuiaCardShape,
        color = background,
        border = BorderStroke(1.dp, border),
        shadowElevation = 0.dp,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = textColor,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReminderItemCard(
    reminder: ReminderCardModel,
    enabled: Boolean,
    onMarkDone: () -> Unit,
    onRequestCancel: () -> Unit,
) {
    val compact = LocalDensity.current.fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    val containerColor = when (reminder.statusKind) {
        ReminderStatusKind.OVERDUE, ReminderStatusKind.PENDING -> MaterialTheme.colorScheme.surface
        ReminderStatusKind.DONE -> GuiaCardDoneBackground
        ReminderStatusKind.CANCELLED -> GuiaCardFutureBackground
    }
    val border = when (reminder.statusKind) {
        ReminderStatusKind.OVERDUE -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.error)
        ReminderStatusKind.PENDING -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ReminderStatusKind.DONE -> BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)
        ReminderStatusKind.CANCELLED -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    val timeColor = when (reminder.statusKind) {
        ReminderStatusKind.OVERDUE -> MaterialTheme.colorScheme.error
        ReminderStatusKind.PENDING -> MaterialTheme.colorScheme.primary
        ReminderStatusKind.DONE, ReminderStatusKind.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val badgeBg = when (reminder.statusKind) {
        ReminderStatusKind.OVERDUE -> MaterialTheme.colorScheme.errorContainer
        ReminderStatusKind.PENDING -> MaterialTheme.colorScheme.primaryContainer
        ReminderStatusKind.DONE -> MaterialTheme.colorScheme.tertiaryContainer
        ReminderStatusKind.CANCELLED -> MaterialTheme.colorScheme.surfaceVariant
    }
    val badgeTextColor = when (reminder.statusKind) {
        ReminderStatusKind.OVERDUE -> MaterialTheme.colorScheme.error
        ReminderStatusKind.PENDING -> MaterialTheme.colorScheme.onPrimaryContainer
        ReminderStatusKind.DONE -> BarberColors.OkText
        ReminderStatusKind.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = containerColor,
        border = border,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (compact) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {},
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = reminder.timeLabel,
                        fontSize = 20.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = timeColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    Text(
                        text = reminder.dayLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {},
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = reminder.clientName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = if (reminder.canAct) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    reminder.appointmentLabel?.let { label ->
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        shape = BadgeShape,
                        color = badgeBg,
                    ) {
                        Text(
                            text = reminder.statusLabel,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (reminder.statusKind == ReminderStatusKind.OVERDUE) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = badgeTextColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(min = 64.dp)
                            .semantics(mergeDescendants = true) {},
                        horizontalAlignment = Alignment.Start,
                    ) {
                        Text(
                            text = reminder.timeLabel,
                            fontSize = 20.sp,
                            lineHeight = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = timeColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Text(
                            text = reminder.dayLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = reminder.clientName,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (reminder.canAct) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        reminder.appointmentLabel?.let { label ->
                            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                val density = LocalDensity.current
                                val measurer = rememberTextMeasurer()
                                val baseStyle = MaterialTheme.typography.bodySmall
                                val availablePx = constraints.maxWidth
                                val labelStyle = remember(label, baseStyle, availablePx, density, measurer) {
                                    estiloSemPartirPalavra(label, baseStyle, availablePx, measurer)
                                }
                                Text(
                                    text = label,
                                    style = labelStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Surface(
                            shape = BadgeShape,
                            color = badgeBg,
                        ) {
                            Text(
                                text = reminder.statusLabel,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontWeight = if (reminder.statusKind == ReminderStatusKind.OVERDUE) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = badgeTextColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            if (reminder.canAct) {
                val doneButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                    Button(
                        onClick = onMarkDone,
                        enabled = enabled,
                        modifier = buttonModifier.heightIn(min = 48.dp),
                        shape = ActionButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BarberColors.OkText,
                            contentColor = MaterialTheme.colorScheme.onTertiary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Feito", style = MaterialTheme.typography.labelLarge)
                    }
                }
                val cancelButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                    OutlinedButton(
                        onClick = onRequestCancel,
                        enabled = enabled,
                        modifier = buttonModifier.heightIn(min = 48.dp),
                        shape = ActionButtonShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                    }
                }
                if (compact) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        doneButton(Modifier.fillMaxWidth())
                        cancelButton(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        doneButton(Modifier.weight(1f))
                        cancelButton(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun BookingPickerButton(
    selected: BookingChoiceModel?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .semantics { role = Role.Button },
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(
            width = if (selected != null) 1.5.dp else 1.dp,
            color = if (selected != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Schedule,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (selected != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (selected == null) {
                    Text(
                        text = "Escolher horário",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "Horário escolhido",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = selected.summaryLabel,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LeadTimeChipGrid(
    selectedMinutes: Int,
    customSelected: Boolean,
    enabled: Boolean,
    onSelectPreset: (Int) -> Unit,
    onSelectCustom: () -> Unit,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val chipStyle = MaterialTheme.typography.labelLarge
    val forceCompact = density.fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val availablePx = constraints.maxWidth
        val fitsTwoColumns = remember(availablePx, chipStyle, density, measurer) {
            if (availablePx <= 0 || availablePx == Constraints.Infinity) {
                false
            } else {
                val gapPx = with(density) { 8.dp.roundToPx() }
                // Padding horizontal do chip (10dp * 2) + ícone de selecionado (16dp) + espaçador (4dp).
                val chipChromePx = with(density) { (20 + 16 + 4).dp.roundToPx() }
                val columnPx = (availablePx - gapPx) / 2
                val maxTextPx = columnPx - chipChromePx
                maxTextPx > 0 && ReminderLeadOption.entries.all { option ->
                    measurer.measure(
                        option.label,
                        chipStyle,
                        softWrap = false,
                        maxLines = 1,
                    ).size.width <= maxTextPx
                }
            }
        }
        val compact = forceCompact || !fitsTwoColumns
        if (compact) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReminderLeadOption.entries.forEach { option ->
                    LeadTimeChip(
                        label = option.label,
                        isSelected = !customSelected && option.minutes == selectedMinutes,
                        enabled = enabled,
                        onClick = { onSelectPreset(option.minutes) },
                        allowWrap = true,
                    )
                }
                LeadTimeChip(
                    label = "Outro",
                    isSelected = customSelected,
                    enabled = enabled,
                    onClick = onSelectCustom,
                    allowWrap = true,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReminderLeadOption.entries.chunked(2).forEach { rowOptions ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowOptions.forEach { option ->
                            LeadTimeChip(
                                label = option.label,
                                isSelected = !customSelected && option.minutes == selectedMinutes,
                                enabled = enabled,
                                onClick = { onSelectPreset(option.minutes) },
                                modifier = Modifier.weight(1f),
                                allowWrap = true,
                            )
                        }
                    }
                }
                LeadTimeChip(
                    label = "Outro",
                    isSelected = customSelected,
                    enabled = enabled,
                    onClick = onSelectCustom,
                    modifier = Modifier.fillMaxWidth(),
                    allowWrap = true,
                )
            }
        }
    }
}

@Composable
private fun LeadTimeChip(
    label: String,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    allowWrap: Boolean = false,
) {
    Surface(
        selected = isSelected,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics { role = Role.RadioButton },
        shape = ChipShape,
        color = if (isSelected) BarberColors.ChipSelected else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) BarberColors.ChipSelected else MaterialTheme.colorScheme.outline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSecondary,
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (isSelected) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurface,
                maxLines = if (allowWrap) Int.MAX_VALUE else 1,
                overflow = if (allowWrap) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CollapsibleHistoryCard(
    expanded: Boolean,
    loading: Boolean,
    events: List<HistoryEventModel>,
    hasMoreEvents: Boolean,
    onToggle: () -> Unit,
) {
    val subtitle = when {
        expanded -> "Toque para recolher"
        loading -> "Carregando…"
        events.isEmpty() -> "Nenhum registro ainda"
        events.size == 1 -> "1 registro · toque para ver"
        else -> "${events.size} registros · toque para ver"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .semantics { stateDescription = if (expanded) "Expandido" else "Recolhido" }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Histórico",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expanded) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    val density = LocalDensity.current
                    val measurer = rememberTextMeasurer()
                    val dateBaseStyle = MaterialTheme.typography.bodySmall
                    val availableDatePx = constraints.maxWidth
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Registra marcações, remarcações e cancelamentos feitos neste aparelho. Não comprova envio de mensagem.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!loading && events.isEmpty()) {
                            Text(
                                text = "Nenhum registro ainda.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            events.forEachIndexed { index, event ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                    )
                                }
                                AoLadoOuEmbaixo(
                                    principal = {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = event.title,
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            event.clientName?.let { name ->
                                                Text(
                                                    text = name,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    },
                                    lateral = {
                                        val dateStyle = remember(event.dateTimeLabel, dateBaseStyle, availableDatePx, density, measurer) {
                                            estiloSemPartirPalavra(event.dateTimeLabel, dateBaseStyle, availableDatePx, measurer)
                                        }
                                        Text(
                                            text = event.dateTimeLabel,
                                            style = dateStyle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    vao = 12.dp,
                                    vaoEmbaixo = 2.dp,
                                )
                            }
                            if (hasMoreEvents) {
                                Text(
                                    text = "Mostrando os 100 registros mais recentes.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookingPickerDialog(
    bookings: List<BookingChoiceModel>,
    selectedId: String,
    hasMore: Boolean,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitleSemPartirPalavra("Escolher horário") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (bookings.isEmpty()) {
                    Text(
                        text = "Nenhum horário futuro disponível agora.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    bookings.forEach { choice ->
                        key(choice.appointmentId) {
                            val isSelected = choice.appointmentId == selectedId
                            Surface(
                                selected = isSelected,
                                enabled = enabled,
                                onClick = { onSelect(choice.appointmentId) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .semantics { role = Role.RadioButton },
                                shape = ChipShape,
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = choice.clientName,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = "${choice.dayLabel} às ${choice.timeLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (hasMore) {
                        Box(modifier = Modifier.padding(top = 4.dp)) {
                            Text(
                                text = "Mostrando os primeiros 100 horários futuros.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Fechar") }
        },
    )
}

@Composable
private fun DialogTitleSemPartirPalavra(text: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = LocalTextStyle.current
        val availablePx = constraints.maxWidth
        val fittedStyle = remember(text, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
        }
        Text(
            text = text,
            style = fittedStyle,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.semantics { heading() },
        )
    }
}
