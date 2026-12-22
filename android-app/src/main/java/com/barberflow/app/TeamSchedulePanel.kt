package com.barberflow.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.*
import com.barberflow.app.ui.FeedbackNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val CLOCK_REFRESH_MS = 30_000L
private val dayNames = listOf("Segunda-feira", "Terça-feira", "Quarta-feira", "Quinta-feira", "Sexta-feira", "Sábado", "Domingo")
private fun clockLabel(minute: Int) = String.format(Locale.forLanguageTag("pt-BR"), "%02d:%02d", minute / 60, minute % 60)
private val brazilDate = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.forLanguageTag("pt-BR"))
private const val SCHEDULE_SAVED_MESSAGE = "Jornada salva. Agendamentos existentes foram preservados."
private const val WORKING_HOURS_REMOVED_MESSAGE = "Horário removido."
private const val BLOCK_SAVED_NOTICE = "Bloqueio salvo. Confira os agendamentos já marcados."

private fun daysFromMask(mask: Int): Set<Int> =
    (1..7).filter { mask and (1 shl (it - 1)) != 0 }.toSet()

private fun workingHoursSnapshot(row: WorkingHoursEntity): String =
    "${row.professionalId}:${row.dayOfWeek}:${row.startMinute}:${row.endMinute}"

private sealed interface PendingScheduleAction {
    data object None : PendingScheduleAction

    data class SaveBlock(
        val professionalId: String,
        val startsAtEpochMs: Long,
        val endsAtEpochMs: Long,
        val reason: String,
        val affectedCount: Int,
    ) : PendingScheduleAction

    data class SaveDraft(
        val professionalId: String,
        val replacingId: String?,
        val dayMask: Int,
        val start: Int,
        val end: Int,
        val breakStart: Int?,
        val breakEnd: Int?,
        val affectedCount: Int,
    ) : PendingScheduleAction

    data class RemoveWorkingHours(
        val professionalId: String,
        val workingHoursId: String,
        val affectedCount: Int,
    ) : PendingScheduleAction
}

private fun PendingScheduleAction.targetProfessionalId(): String? = when (this) {
    PendingScheduleAction.None -> null
    is PendingScheduleAction.SaveBlock -> professionalId
    is PendingScheduleAction.SaveDraft -> professionalId
    is PendingScheduleAction.RemoveWorkingHours -> professionalId
}

private val PendingScheduleActionSaver: Saver<PendingScheduleAction, List<Any>> = Saver(
    save = { action ->
        when (action) {
            PendingScheduleAction.None -> arrayListOf()
            is PendingScheduleAction.SaveBlock -> arrayListOf(
                "BLOCK",
                action.professionalId,
                action.startsAtEpochMs,
                action.endsAtEpochMs,
                action.reason,
                action.affectedCount,
            )
            is PendingScheduleAction.SaveDraft -> arrayListOf(
                "DRAFT",
                action.professionalId,
                action.replacingId.orEmpty(),
                action.dayMask,
                action.start,
                action.end,
                action.breakStart ?: -1,
                action.breakEnd ?: -1,
                action.affectedCount,
            )
            is PendingScheduleAction.RemoveWorkingHours -> arrayListOf(
                "REMOVE",
                action.professionalId,
                action.workingHoursId,
                action.affectedCount,
            )
        }
    },
    restore = { raw ->
        when (raw.firstOrNull() as? String) {
            "BLOCK" -> if (raw.size == 6) {
                val professionalId = raw[1] as? String
                val startsAt = raw[2] as? Long
                val endsAt = raw[3] as? Long
                val reason = raw[4] as? String
                val affected = raw[5] as? Int
                if (professionalId != null && startsAt != null && endsAt != null && reason != null && affected != null) {
                    PendingScheduleAction.SaveBlock(professionalId, startsAt, endsAt, reason, affected)
                } else PendingScheduleAction.None
            } else PendingScheduleAction.None
            "DRAFT" -> if (raw.size == 9) {
                val professionalId = raw[1] as? String
                val replacingId = (raw[2] as? String)?.ifEmpty { null }
                val dayMask = raw[3] as? Int
                val start = raw[4] as? Int
                val end = raw[5] as? Int
                val breakStart = (raw[6] as? Int)?.takeIf { it >= 0 }
                val breakEnd = (raw[7] as? Int)?.takeIf { it >= 0 }
                val affected = raw[8] as? Int
                if (professionalId != null && dayMask != null && start != null && end != null && affected != null) {
                    PendingScheduleAction.SaveDraft(professionalId, replacingId, dayMask, start, end, breakStart, breakEnd, affected)
                } else PendingScheduleAction.None
            } else PendingScheduleAction.None
            "REMOVE" -> if (raw.size == 4) {
                val professionalId = raw[1] as? String
                val workingHoursId = raw[2] as? String
                val affected = raw[3] as? Int
                if (professionalId != null && workingHoursId != null && affected != null) {
                    PendingScheduleAction.RemoveWorkingHours(professionalId, workingHoursId, affected)
                } else PendingScheduleAction.None
            } else PendingScheduleAction.None
            else -> PendingScheduleAction.None
        }
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeamSchedulePanel(
    db: AppDatabase,
    professionals: List<ProfessionalEntity>,
    zone: ZoneId,
    busy: Boolean,
    execute: (suspend () -> String) -> Unit,
    initialProfessionalId: String? = null,
    onUnsavedChangesChange: (Boolean) -> Unit = {},
) {
    val readRetryState = remember(db) { mutableIntStateOf(0) }
    var readFailedAttempt by remember(db) { mutableIntStateOf(-1) }
    val readRetry = readRetryState.intValue
    val readError = readFailedAttempt == readRetry
    val recordReadError: (Int) -> Unit = { attempt ->
        if (readRetryState.intValue == attempt) {
            readFailedAttempt = attempt
        }
    }
    val (hoursOrNull, blocks) = key(db, readRetry) {
        val attempt = readRetry
        val onError = { recordReadError(attempt) }
        val hoursState: List<WorkingHoursEntity>? by remember { safeDatabaseFlow({ db.dao().workingHours() }, onError) }.collectAsState(initial = null)
        val blocksState by remember { safeDatabaseFlow({ db.dao().timeBlocks() }, onError) }.collectAsState(emptyList())
        hoursState to blocksState
    }
    val hoursLoaded = hoursOrNull != null
    val hours = hoursOrNull.orEmpty()
    var selected by rememberSaveable(initialProfessionalId) { mutableStateOf(initialProfessionalId.orEmpty()) }
    var chooser by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    // Último valor gravado observado do horário em edição: acompanha troca externa sem apagar ajustes locais nem quebrar rotação.
    var editingSavedSnapshot by rememberSaveable { mutableStateOf<String?>(null) }
    var dayMask by rememberSaveable { mutableIntStateOf(0) }
    var start by rememberSaveable { mutableIntStateOf(540) }
    var end by rememberSaveable { mutableIntStateOf(1080) }
    var lunch by rememberSaveable { mutableStateOf(false) }
    var lunchStart by rememberSaveable { mutableIntStateOf(720) }
    var lunchEnd by rememberSaveable { mutableIntStateOf(780) }
    var workingExpanded by rememberSaveable { mutableStateOf(true) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(agendaNowEpochMs()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = agendaNowEpochMs()
                delay(CLOCK_REFRESH_MS)
            }
        }
    }
    val today = scheduleToday(zone, nowEpochMs)
    var dateValue by rememberSaveable { mutableStateOf(today.toString()) }
    // Enquanto o barbeiro não escolheu outra data, acompanha o "hoje" do fuso salvo
    // (inclusive na chegada do fuso do banco e na virada da meia-noite).
    var datePicked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(zone, today) {
        if (!datePicked) {
            val todayText = today.toString()
            if (dateValue != todayText) {
                dateValue = todayText
            }
        }
    }
    var allDay by rememberSaveable { mutableStateOf(true) }
    var blockStart by rememberSaveable { mutableIntStateOf(540) }
    var blockEnd by rememberSaveable { mutableIntStateOf(1080) }
    var dateDialog by rememberSaveable { mutableStateOf(false) }
    var pendingAction by rememberSaveable(stateSaver = PendingScheduleActionSaver) {
        mutableStateOf<PendingScheduleAction>(PendingScheduleAction.None)
    }
    LaunchedEffect(professionals.map { it.id }, initialProfessionalId) {
        if (professionals.none { it.id == selected }) {
            selected = initialProfessionalId?.takeIf { id -> professionals.any { it.id == id } }
                ?: professionals.firstOrNull()?.id.orEmpty()
        }
        val pendingPro = pendingAction.targetProfessionalId()
        if (professionals.isNotEmpty() && pendingPro != null && pendingPro != selected) {
            pendingAction = PendingScheduleAction.None
        }
    }
    val editingRow = editing?.let { id ->
        hours.find { it.id == id && it.professionalId == selected }
    }
    LaunchedEffect(hoursLoaded, selected, editing, editingRow) {
        if (!hoursLoaded || selected.isEmpty()) return@LaunchedEffect
        val editingId = editing ?: return@LaunchedEffect
        if (editingRow == null) {
            editing = null
            editingSavedSnapshot = null
            dayMask = 0
            lunch = false
            if ((pendingAction as? PendingScheduleAction.SaveDraft)?.replacingId == editingId) {
                pendingAction = PendingScheduleAction.None
            }
        } else {
            val currentSnapshot = workingHoursSnapshot(editingRow)
            if (editingSavedSnapshot != currentSnapshot) {
                dayMask = 1 shl (editingRow.dayOfWeek - 1)
                start = editingRow.startMinute
                end = editingRow.endMinute
                lunch = false
                editingSavedSnapshot = currentSnapshot
                if ((pendingAction as? PendingScheduleAction.SaveDraft)?.replacingId == editingId) {
                    pendingAction = PendingScheduleAction.None
                }
            }
        }
    }
    // Dias marcados sem salvar ou edição de horário aberta contam como alteração pendente; padrões vazios da tela não.
    // Lido aqui, na composição: lido só dentro do SideEffect, marcar um dia não redesenharia este trecho e o aviso não sairia.
    val unsavedChanges = editing != null || dayMask != 0
    SideEffect { onUnsavedChangesChange(unsavedChanges) }
    Text("Horários de atendimento", style = MaterialTheme.typography.titleLarge)
    if (readError) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Não foi possível ler os horários agora. Nada foi apagado.",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                OutlinedButton(
                    enabled = !busy,
                    onClick = { readRetryState.intValue += 1 },
                ) { Text("Tentar novamente") }
            }
        }
    }
    // Dentro do detalhe de um profissional o painel fica preso a ele: um seletor ali deixaria
    // editar os horários de outra pessoa com o nome errado no topo da tela.
    if (initialProfessionalId == null) Text("Escolha o profissional para organizar a jornada e as folgas.")
    if (initialProfessionalId == null) Box {
        OutlinedButton(enabled = !busy && professionals.isNotEmpty(), onClick = { chooser = true }, modifier = Modifier.fillMaxWidth()) {
            Text(professionals.find { it.id == selected }?.name ?: "Cadastre um profissional acima")
        }
        DropdownMenu(expanded = chooser, onDismissRequest = { chooser = false }) {
            professionals.forEach { person -> DropdownMenuItem(text = { Text(person.name) }, onClick = {
                selected = person.id; editing = null; editingSavedSnapshot = null; dayMask = 0; pendingAction = PendingScheduleAction.None; chooser = false
            }) }
        }
    }
    ScheduleSection("Jornada semanal", "Marque os dias e selecione os horários", workingExpanded, { workingExpanded = !workingExpanded }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dayNames.forEachIndexed { index, day ->
                FilterChip(selected = dayMask and (1 shl index) != 0, enabled = !busy, modifier = Modifier.semantics { contentDescription = day },
                    onClick = { dayMask = dayMask xor (1 shl index) }, label = { Text(day.substringBefore('-').take(3)) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Abertura", start, !busy, Modifier.weight(1f)) { start = it }
            ScheduleTime("Fechamento", end, !busy, Modifier.weight(1f), allowEndOfDay = true) { end = it }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = lunch,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { lunch = it },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = lunch, enabled = !busy, onCheckedChange = null)
            Text("Tem intervalo?")
        }
        if (lunch) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Início do intervalo", lunchStart, !busy, Modifier.weight(1f)) { lunchStart = it }
            ScheduleTime("Fim do intervalo", lunchEnd, !busy, Modifier.weight(1f)) { lunchEnd = it }
        }
        Button(enabled = !busy && selected.isNotEmpty() && dayMask != 0, onClick = {
            val person = selected
            val replace = editing
            val mask = dayMask
            val from = start
            val until = end
            val breakFrom = if (lunch) lunchStart else null
            val breakUntil = if (lunch) lunchEnd else null
            val draft = ScheduleDraft(daysFromMask(mask), from, until, breakFrom, breakUntil)
            execute {
                when (val result = saveScheduleDraftCheckingConflicts(
                    db = db,
                    professional = person,
                    draft = draft,
                    replacing = replace,
                    zone = zone,
                    nowEpochMs = scheduleNowEpochMs(),
                    force = false,
                )) {
                    is ScheduleSaveResult.NeedsConfirmation -> {
                        withContext(Dispatchers.Main) {
                            pendingAction = PendingScheduleAction.SaveDraft(
                                professionalId = person,
                                replacingId = replace,
                                dayMask = mask,
                                start = from,
                                end = until,
                                breakStart = breakFrom,
                                breakEnd = breakUntil,
                                affectedCount = result.affectedCount,
                            )
                        }
                        ""
                    }
                    ScheduleSaveResult.Saved -> {
                        withContext(Dispatchers.Main) {
                            editing = null
                            editingSavedSnapshot = null
                            dayMask = 0
                        }
                        SCHEDULE_SAVED_MESSAGE
                    }
                }
            }
        }) { Text(if (editing == null) "Salvar jornada" else "Salvar alteração") }
        if (editing != null) TextButton(enabled = !busy, onClick = { editing = null; editingSavedSnapshot = null; dayMask = 0; lunch = false; pendingAction = PendingScheduleAction.None }) { Text("Cancelar edição") }
        val ownHours = hours.filter { it.professionalId == selected }
        if (!readError && ownHours.isEmpty()) Text("Nenhum expediente cadastrado para este profissional.")
        ownHours.groupBy { it.dayOfWeek }.forEach { (day, rows) ->
            key(day) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(dayNames[day-1], style = MaterialTheme.typography.titleSmall)
                        rows.forEach { row ->
                            key(row.id) {
                                Text("${clockLabel(row.startMinute)}–${clockLabel(row.endMinute)}")
                                Row {
                                    TextButton(enabled = !busy, onClick = {
                                        editing = row.id; editingSavedSnapshot = workingHoursSnapshot(row); dayMask = 1 shl (day-1); start = row.startMinute; end = row.endMinute; lunch = false; workingExpanded = true
                                    }) { Text("Editar horário") }
                                    TextButton(
                                        enabled = !busy,
                                        onClick = {
                                            val person = selected
                                            val rowId = row.id
                                            execute {
                                                val affected = countAffectedAppointmentsForWorkingHoursRemoval(
                                                    db = db,
                                                    professional = person,
                                                    workingHoursId = rowId,
                                                    zone = zone,
                                                    nowEpochMs = scheduleNowEpochMs(),
                                                )
                                                withContext(Dispatchers.Main) {
                                                    pendingAction = PendingScheduleAction.RemoveWorkingHours(
                                                        professionalId = person,
                                                        workingHoursId = rowId,
                                                        affectedCount = affected,
                                                    )
                                                }
                                                ""
                                            }
                                        },
                                    ) { Text("Remover") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    var blocksExpanded by rememberSaveable { mutableStateOf(false) }
    ScheduleSection("Folgas e bloqueios", "Dia inteiro ou apenas um período", blocksExpanded, { blocksExpanded = !blocksExpanded }) {
        OutlinedButton(enabled = !busy, onClick = { dateDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Data: ${LocalDate.parse(dateValue).format(brazilDate)}") }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = allDay,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { allDay = it },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = allDay, enabled = !busy, onCheckedChange = null)
            Text("Dia inteiro")
        }
        if (!allDay) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Início", blockStart, !busy, Modifier.weight(1f)) { blockStart = it }
            ScheduleTime("Fim", blockEnd, !busy, Modifier.weight(1f), allowEndOfDay = true) { blockEnd = it }
        }
        Text("Agendamentos já marcados não são cancelados. Confira a agenda ao criar uma folga.")
        Button(enabled = !busy && selected.isNotEmpty(), onClick = {
            val person = selected
            val date = LocalDate.parse(dateValue)
            val full = allDay
            val from = blockStart
            val to = blockEnd
            val reason = if (full) "Folga — dia inteiro" else "Bloqueio manual"
            execute {
                val range = scheduleBlockRange(date, zone, full, from, to)
                when (val result = saveTimeBlockCheckingConflicts(
                    db = db,
                    professional = person,
                    startsAtEpochMs = range.first,
                    endsAtEpochMs = range.second,
                    reason = reason,
                    nowEpochMs = scheduleNowEpochMs(),
                    force = false,
                )) {
                    is ScheduleSaveResult.NeedsConfirmation -> {
                        withContext(Dispatchers.Main) {
                            pendingAction = PendingScheduleAction.SaveBlock(
                                professionalId = person,
                                startsAtEpochMs = range.first,
                                endsAtEpochMs = range.second,
                                reason = reason,
                                affectedCount = result.affectedCount,
                            )
                        }
                        ""
                    }
                    ScheduleSaveResult.Saved -> throw FeedbackNotice(BLOCK_SAVED_NOTICE)
                }
            }
        }) { Text("Salvar bloqueio") }
        val ownBlocks = blocks.filter { it.professionalId == selected }
        if (!readError && ownBlocks.isEmpty()) Text("Nenhuma folga ou bloqueio cadastrado.")
        ownBlocks.forEach { block ->
            key(block.id) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        val from = Instant.ofEpochMilli(block.startsAtEpochMs).atZone(zone)
                        val to = Instant.ofEpochMilli(block.endsAtEpochMs).atZone(zone)
                        Text(from.format(brazilDate), style = MaterialTheme.typography.titleSmall)
                        Text(if (from.toLocalTime() == LocalTime.MIDNIGHT && to.toLocalTime() == LocalTime.MIDNIGHT && to.toLocalDate() == from.toLocalDate().plusDays(1)) "Dia inteiro" else "${from.format(DateTimeFormatter.ofPattern("HH:mm"))} até ${to.format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))}")
                        ScheduleRemove("Remover bloqueio", "Este período ficará disponível conforme a jornada do profissional.", !busy) { execute { db.dao().deleteTimeBlock(block.id); "Bloqueio removido." } }
                    }
                }
            }
        }
    }
    if (dateDialog) ScheduleDate(LocalDate.parse(dateValue), { dateDialog = false }) { picked ->
        datePicked = picked != today
        dateValue = picked.toString()
        dateDialog = false
    }
    val activePending = pendingAction.takeIf { it.targetProfessionalId() == selected }
    if (activePending != null) {
        when (activePending) {
            PendingScheduleAction.None -> Unit
            is PendingScheduleAction.RemoveWorkingHours -> if (activePending.affectedCount <= 0) {
                AlertDialog(
                    onDismissRequest = { pendingAction = PendingScheduleAction.None },
                    title = { Text("Confirmar remoção") },
                    text = { Text("Remover este horário? Os agendamentos existentes serão mantidos.") },
                    confirmButton = {
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                pendingAction = PendingScheduleAction.None
                                execute {
                                    when (val result = deleteWorkingHoursCheckingConflicts(
                                        db = db,
                                        professional = activePending.professionalId,
                                        workingHoursId = activePending.workingHoursId,
                                        zone = zone,
                                        nowEpochMs = scheduleNowEpochMs(),
                                        force = false,
                                    )) {
                                        is ScheduleSaveResult.NeedsConfirmation -> {
                                            withContext(Dispatchers.Main) {
                                                pendingAction = activePending.copy(affectedCount = result.affectedCount)
                                            }
                                            ""
                                        }
                                        ScheduleSaveResult.Saved -> {
                                            withContext(Dispatchers.Main) {
                                                if (editing == activePending.workingHoursId) {
                                                    editing = null
                                                    editingSavedSnapshot = null
                                                    dayMask = 0
                                                    lunch = false
                                                }
                                            }
                                            WORKING_HOURS_REMOVED_MESSAGE
                                        }
                                    }
                                }
                            },
                        ) { Text("Remover") }
                    },
                    dismissButton = { TextButton(onClick = { pendingAction = PendingScheduleAction.None }) { Text("Cancelar") } },
                )
            } else {
                AlertDialog(
                    onDismissRequest = { pendingAction = PendingScheduleAction.None },
                    title = { Text(scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)) },
                    text = { Text(scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, activePending.affectedCount)) },
                    confirmButton = {
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                pendingAction = PendingScheduleAction.None
                                execute {
                                    deleteWorkingHoursCheckingConflicts(
                                        db = db,
                                        professional = activePending.professionalId,
                                        workingHoursId = activePending.workingHoursId,
                                        zone = zone,
                                        nowEpochMs = scheduleNowEpochMs(),
                                        force = true,
                                    )
                                    withContext(Dispatchers.Main) {
                                        if (editing == activePending.workingHoursId) {
                                            editing = null
                                            editingSavedSnapshot = null
                                            dayMask = 0
                                            lunch = false
                                        }
                                    }
                                    WORKING_HOURS_REMOVED_MESSAGE
                                }
                            },
                        ) { Text("Confirmar") }
                    },
                    dismissButton = { TextButton(onClick = { pendingAction = PendingScheduleAction.None }) { Text("Voltar") } },
                )
            }

            is PendingScheduleAction.SaveDraft -> AlertDialog(
                onDismissRequest = { pendingAction = PendingScheduleAction.None },
                title = { Text(scheduleConflictTitle(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS)) },
                text = { Text(scheduleConflictMessage(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS, activePending.affectedCount)) },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            pendingAction = PendingScheduleAction.None
                            val draft = ScheduleDraft(
                                days = daysFromMask(activePending.dayMask),
                                start = activePending.start,
                                end = activePending.end,
                                breakStart = activePending.breakStart,
                                breakEnd = activePending.breakEnd,
                            )
                            execute {
                                saveScheduleDraftCheckingConflicts(
                                    db = db,
                                    professional = activePending.professionalId,
                                    draft = draft,
                                    replacing = activePending.replacingId,
                                    zone = zone,
                                    nowEpochMs = scheduleNowEpochMs(),
                                    force = true,
                                )
                                withContext(Dispatchers.Main) {
                                    editing = null
                                    editingSavedSnapshot = null
                                    dayMask = 0
                                }
                                SCHEDULE_SAVED_MESSAGE
                            }
                        },
                    ) { Text("Confirmar") }
                },
                dismissButton = { TextButton(onClick = { pendingAction = PendingScheduleAction.None }) { Text("Voltar") } },
            )

            is PendingScheduleAction.SaveBlock -> AlertDialog(
                onDismissRequest = { pendingAction = PendingScheduleAction.None },
                title = { Text(scheduleConflictTitle(ScheduleConflictKind.BLOCK)) },
                text = { Text(scheduleConflictMessage(ScheduleConflictKind.BLOCK, activePending.affectedCount)) },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            pendingAction = PendingScheduleAction.None
                            execute {
                                saveTimeBlockCheckingConflicts(
                                    db = db,
                                    professional = activePending.professionalId,
                                    startsAtEpochMs = activePending.startsAtEpochMs,
                                    endsAtEpochMs = activePending.endsAtEpochMs,
                                    reason = activePending.reason,
                                    nowEpochMs = scheduleNowEpochMs(),
                                    force = true,
                                )
                                throw FeedbackNotice(BLOCK_SAVED_NOTICE)
                            }
                        },
                    ) { Text("Confirmar") }
                },
                dismissButton = { TextButton(onClick = { pendingAction = PendingScheduleAction.None }) { Text("Voltar") } },
            )
        }
    }
}

@Composable private fun ScheduleSection(title: String, subtitle: String, expanded: Boolean, toggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(
                onClick = toggle,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = if (expanded) "Expandido" else "Recolhido" },
            ) {
                Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(subtitle, style = MaterialTheme.typography.bodySmall) }
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            }
            if (expanded) content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ScheduleTime(label: String, value: Int, enabled: Boolean, modifier: Modifier = Modifier, allowEndOfDay: Boolean = false, change: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(enabled = enabled, onClick = { open = true }, modifier = modifier) {
        Column { Text(label, style = MaterialTheme.typography.labelMedium); Text(clockLabel(value)) }
    }
    if (open) {
        val state = rememberTimePickerState(initialHour = (value / 60) % 24, initialMinute = value % 60, is24Hour = true)
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { TimePicker(state = state) } },
            confirmButton = { TextButton(onClick = { val minutes = state.hour*60+state.minute; change(if (allowEndOfDay && minutes == 0) 1440 else minutes); open = false }) { Text("Selecionar") } },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancelar") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ScheduleDate(value: LocalDate, dismiss: () -> Unit, select: (LocalDate) -> Unit) {
    val configuration = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag("pt-BR")) }
    CompositionLocalProvider(LocalConfiguration provides configuration) {
    val state = rememberDatePickerState(initialSelectedDateMillis = value.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(onDismissRequest = dismiss,
        confirmButton = { TextButton(enabled = state.selectedDateMillis != null, onClick = { state.selectedDateMillis?.let { select(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } }) { Text("Selecionar") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancelar") } }) {
        DatePicker(state = state, title = { Text("Selecione a data", Modifier.padding(16.dp)) },
            headline = { Text(state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().format(brazilDate) } ?: "Escolha uma data", Modifier.padding(16.dp)) }, showModeToggle = false)
    }
    }
}

@Composable private fun ScheduleRemove(label: String, detail: String, enabled: Boolean, remove: () -> Unit) {
    var ask by rememberSaveable { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { ask = true }) { Text(label) }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("Confirmar remoção") }, text = { Text(detail) },
        confirmButton = { TextButton(enabled = enabled, onClick = { ask = false; remove() }) { Text("Remover") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancelar") } })
}

private fun scheduleNowEpochMs(): Long = com.barberflow.app.agenda.agendaNowEpochMs()

/** "Hoje" no fuso da barbearia, pelo mesmo relógio injetável da Agenda (testes fixam a hora). */
private fun scheduleToday(zone: ZoneId, nowEpochMs: Long = scheduleNowEpochMs()): LocalDate =
    Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
