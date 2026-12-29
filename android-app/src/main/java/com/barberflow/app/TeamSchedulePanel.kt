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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.withTransaction
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.*
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.askOnScreen
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.updateScreenAfterSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val CLOCK_REFRESH_MS = 30_000L
private const val DEFAULT_SCHEDULE_START = 540
private const val DEFAULT_SCHEDULE_END = 1080
private const val DEFAULT_LUNCH_START = 720
private const val DEFAULT_LUNCH_END = 780
private const val DEFAULT_BLOCK_START = 540
private const val DEFAULT_BLOCK_END = 1080
private val dayNames = listOf("Segunda-feira", "Terça-feira", "Quarta-feira", "Quinta-feira", "Sexta-feira", "Sábado", "Domingo")
private fun clockLabel(minute: Int) = String.format(Locale.forLanguageTag("pt-BR"), "%02d:%02d", minute / 60, minute % 60)
private val brazilDate = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.forLanguageTag("pt-BR"))
private val brazilTime = DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("pt-BR"))
private val brazilDateTime = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.forLanguageTag("pt-BR"))
private const val SCHEDULE_SAVED_MESSAGE = "Jornada salva. Agendamentos existentes foram preservados."
private const val WORKING_HOURS_REMOVED_MESSAGE = "Horário removido."
private const val BLOCK_SAVED_NOTICE = "Bloqueio salvo. Confira os agendamentos já marcados."

internal data class FormattedTimeBlock(
    val id: String,
    val blockDate: String,
    val blockRange: String,
    val removeContentDescription: String,
)

internal fun formatTimeBlockForPanel(block: TimeBlockEntity, zone: ZoneId): FormattedTimeBlock {
    val fromInstant = Instant.ofEpochMilli(block.startsAtEpochMs)
    val toInstant = Instant.ofEpochMilli(block.endsAtEpochMs)
    val from = fromInstant.atZone(zone)
    val to = toInstant.atZone(zone)
    val blockDate = from.format(brazilDate)
    val blockRange = if (isSingleDayAllDayBlock(fromInstant, toInstant, zone)) {
        "Dia inteiro"
    } else {
        "${from.format(brazilTime)} até ${to.format(brazilDateTime)}"
    }
    return FormattedTimeBlock(
        id = block.id,
        blockDate = blockDate,
        blockRange = blockRange,
        removeContentDescription = "Remover bloqueio de $blockDate, $blockRange",
    )
}

private fun daysFromMask(mask: Int): Set<Int> =
    (1..7).filter { mask and (1 shl (it - 1)) != 0 }.toSet()

private fun workingHoursSnapshot(row: WorkingHoursEntity): String =
    "${row.professionalId}:${row.dayOfWeek}:${row.startMinute}:${row.endMinute}"

private fun parseWorkingHoursSnapshot(snapshot: String?): Triple<Int, Int, Int>? {
    val parts = snapshot?.split(':') ?: return null
    if (parts.size < 4) return null
    val dayOfWeek = parts[parts.size - 3].toIntOrNull()?.takeIf { it in 1..7 } ?: return null
    val startMinute = parts[parts.size - 2].toIntOrNull() ?: return null
    val endMinute = parts[parts.size - 1].toIntOrNull() ?: return null
    return Triple(dayOfWeek, startMinute, endMinute)
}

private fun scheduleDraftWindowsSignature(
    professionalId: String,
    dayMask: Int,
    start: Int,
    end: Int,
    breakStart: Int?,
    breakEnd: Int?,
): String {
    val ranges = if (breakStart != null && breakEnd != null) {
        listOf(start to breakStart, breakEnd to end)
    } else {
        listOf(start to end)
    }
    return daysFromMask(dayMask).sorted().flatMap { day ->
        ranges.map { (from, until) -> "$professionalId:$day:$from:$until" }
    }.joinToString("|")
}

internal fun pendingSaveDraftSignature(
    hours: List<WorkingHoursEntity>,
    professionalId: String,
    replacingId: String?,
    dayMask: Int,
    start: Int,
    end: Int,
    breakStart: Int?,
    breakEnd: Int?,
): String? {
    if (replacingId != null) return null
    val existingSnapshots = hours.mapTo(HashSet()) { workingHoursSnapshot(it) }
    return scheduleDraftWindowsSignature(professionalId, dayMask, start, end, breakStart, breakEnd)
        .takeIf { sig -> sig.split('|').any { it.isNotEmpty() && it !in existingSnapshots } }
}

internal fun replacingDraftToken(replacingId: String, signature: String): String =
    "${replacingId.length}:$replacingId:$signature"

internal fun parseReplacingDraftToken(token: String?): Pair<String, String>? {
    if (token == null) return null
    val firstColon = token.indexOf(':')
    if (firstColon <= 0) return null
    val idLen = token.substring(0, firstColon).toIntOrNull()?.takeIf { it > 0 } ?: return null
    val idStart = firstColon + 1
    if (idLen > token.length - idStart - 1) return null
    val idEnd = idStart + idLen
    if (token[idEnd] != ':') return null
    return token.substring(idStart, idEnd) to token.substring(idEnd + 1)
}

internal fun isReplacingDraftSaveComplete(
    hours: List<WorkingHoursEntity>,
    professionalId: String,
    replacingToken: String?,
): Boolean {
    val (replacingId, signature) = parseReplacingDraftToken(replacingToken) ?: return false
    if (hours.any { it.id == replacingId && it.professionalId == professionalId }) return false
    val expected = signature.split('|').filter { it.isNotEmpty() }
    if (expected.isEmpty()) return false
    val existingSnapshots = hours.mapTo(HashSet()) { workingHoursSnapshot(it) }
    return expected.all { it in existingSnapshots }
}

internal suspend fun <T> runWithSavingDraftSignature(
    expectedSignature: String?,
    currentSignature: () -> String?,
    clearSignature: () -> Unit,
    mainDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main,
    block: suspend () -> T,
): T = try {
    block()
} catch (error: Exception) {
    if (error !is CancellationException) {
        updateScreenAfterSave(mainDispatcher = mainDispatcher) {
            if (currentSignature() == expectedSignature) {
                clearSignature()
            }
        }
    }
    throw error
}

internal suspend fun runAskOnScreenClearingSignature(
    askBlock: suspend () -> Unit,
    clearIfUnchanged: () -> Unit,
    mainDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main,
) {
    var asked = false
    var primary: Throwable? = null
    try {
        askBlock()
        asked = true
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        if (!asked) {
            var cleared = false
            try {
                withContext(NonCancellable + mainDispatcher) {
                    clearIfUnchanged()
                    cleared = true
                }
            } catch (cancelled: CancellationException) {
                val original = primary
                if (!cleared && original != null && original !== cancelled) {
                    original.addSuppressed(cancelled)
                }
                // Ao trocar de dispatcher com o escopo externo já cancelado, withContext lança
                // CancellationException na volta; não pode sobrescrever a exceção original.
                if (original == null) throw cancelled
            }
        }
    }
}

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
    onActionInFlightChange: (Boolean) -> Unit = {},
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
    val (hoursOrNull, blocksOrNull) = key(db, readRetry) {
        val attempt = readRetry
        val onError = { recordReadError(attempt) }
        val hoursState: List<WorkingHoursEntity>? by remember { safeDatabaseFlow({ db.dao().workingHours() }, onError) }.collectAsState(initial = null)
        val blocksState: List<TimeBlockEntity>? by remember { safeDatabaseFlow({ db.dao().timeBlocks() }, onError) }.collectAsState(initial = null)
        hoursState to blocksState
    }
    val hoursLoaded = hoursOrNull != null
    val hours = hoursOrNull.orEmpty()
    val blocksLoaded = blocksOrNull != null
    val blocks = blocksOrNull.orEmpty()
    var selected by rememberSaveable(initialProfessionalId) { mutableStateOf(initialProfessionalId.orEmpty()) }
    var chooser by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    // Último valor gravado observado do horário em edição: acompanha troca externa sem apagar ajustes locais nem quebrar rotação.
    var editingSavedSnapshot by rememberSaveable { mutableStateOf<String?>(null) }
    var dayMask by rememberSaveable { mutableIntStateOf(0) }
    var start by rememberSaveable { mutableIntStateOf(DEFAULT_SCHEDULE_START) }
    var end by rememberSaveable { mutableIntStateOf(DEFAULT_SCHEDULE_END) }
    var lunch by rememberSaveable { mutableStateOf(false) }
    var lunchStart by rememberSaveable { mutableIntStateOf(DEFAULT_LUNCH_START) }
    var lunchEnd by rememberSaveable { mutableIntStateOf(DEFAULT_LUNCH_END) }
    // Ponto de partida do rascunho: depois de salvar, as mesmas horas ficam prontas para o próximo dia e não contam como mudança.
    var baseStart by rememberSaveable { mutableIntStateOf(DEFAULT_SCHEDULE_START) }
    var baseEnd by rememberSaveable { mutableIntStateOf(DEFAULT_SCHEDULE_END) }
    var baseLunch by rememberSaveable { mutableStateOf(false) }
    var baseLunchStart by rememberSaveable { mutableIntStateOf(DEFAULT_LUNCH_START) }
    var baseLunchEnd by rememberSaveable { mutableIntStateOf(DEFAULT_LUNCH_END) }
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
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val today = scheduleToday(zone, nowEpochMs)
    var dateValue by rememberSaveable { mutableStateOf(today.toString()) }
    // Enquanto o barbeiro não escolheu outra data, acompanha o "hoje" do fuso salvo
    // (inclusive na chegada do fuso do banco e na virada da meia-noite).
    var datePicked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(zone, today, storeZoneLoaded) {
        // Sem fuso salvo ainda, o fallback de São Paulo não pode apagar a data futura escolhida.
        if (!storeZoneLoaded) return@LaunchedEffect
        // A data escolhida chegou ou já passou: volta a acompanhar hoje.
        if (!LocalDate.parse(dateValue).isAfter(today)) datePicked = false
        if (!datePicked) {
            val todayText = today.toString()
            if (dateValue != todayText) {
                dateValue = todayText
            }
        }
    }
    var allDay by rememberSaveable { mutableStateOf(true) }
    var blockStart by rememberSaveable { mutableIntStateOf(DEFAULT_BLOCK_START) }
    var blockEnd by rememberSaveable { mutableIntStateOf(DEFAULT_BLOCK_END) }
    var dateDialog by rememberSaveable { mutableStateOf(false) }
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(busy)
    fun isBusyNow(): Boolean =
        busyNow || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true
    val executionFailureSeq = executionState?.failureSeq ?: 0
    val execBusy = executionState?.busy == true
    val onActionInFlightChangeNow by rememberUpdatedState(onActionInFlightChange)
    LaunchedEffect(busy, execBusy) {
        if (!busy && !execBusy) onActionInFlightChangeNow(false)
    }
    DisposableEffect(Unit) {
        onDispose { onActionInFlightChangeNow(false) }
    }
    fun executeTracked(block: suspend () -> String) {
        if (isBusyNow()) return
        onActionInFlightChangeNow(true)
        try {
            execute {
                try {
                    block()
                } finally {
                    updateScreenAfterSave { onActionInFlightChangeNow(false) }
                }
            }
        } catch (failure: Throwable) {
            onActionInFlightChangeNow(false)
            throw failure
        }
    }
    // Assinaturas do que ESTA tela mandou gravar: se girar no meio, limpa o rascunho assim que o dado chegar do banco.
    var savingDraftSignature by rememberSaveable { mutableStateOf<String?>(null) }
    // Token "<len>:<replacingId>:<assinatura>" enquanto uma edição de jornada existente está em voo.
    var savingReplacingToken by rememberSaveable { mutableStateOf<String?>(null) }
    var savingDraftFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    var savingBlockSignature by rememberSaveable { mutableStateOf<String?>(null) }
    var savingBlockFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    var pendingAction by rememberSaveable(stateSaver = PendingScheduleActionSaver) {
        mutableStateOf<PendingScheduleAction>(PendingScheduleAction.None)
    }
    fun clearSavingDraft() {
        savingDraftSignature = null
        savingReplacingToken = null
    }
    fun resetWorkingDraft() {
        editing = null
        editingSavedSnapshot = null
        dayMask = 0
        start = baseStart
        end = baseEnd
        lunch = baseLunch
        lunchStart = baseLunchStart
        lunchEnd = baseLunchEnd
        clearSavingDraft()
    }
    fun workingDraftSaved() {
        baseStart = start
        baseEnd = end
        baseLunch = lunch
        baseLunchStart = lunchStart
        baseLunchEnd = lunchEnd
        resetWorkingDraft()
    }
    fun resetBlockDraft() {
        datePicked = false
        dateValue = scheduleToday(zone).toString()
        allDay = true
        blockStart = DEFAULT_BLOCK_START
        blockEnd = DEFAULT_BLOCK_END
        savingBlockSignature = null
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
    LaunchedEffect(hoursLoaded, selected, editing, editingRow, savingReplacingToken) {
        if (!hoursLoaded || selected.isEmpty()) return@LaunchedEffect
        val editingId = editing ?: return@LaunchedEffect
        val replacingInFlight = parseReplacingDraftToken(savingReplacingToken)?.first == editingId
        if (editingRow == null) {
            if (!replacingInFlight) {
                resetWorkingDraft()
                if ((pendingAction as? PendingScheduleAction.SaveDraft)?.replacingId == editingId) {
                    pendingAction = PendingScheduleAction.None
                }
            }
        } else if (!replacingInFlight) {
            val currentSnapshot = workingHoursSnapshot(editingRow)
            if (editingSavedSnapshot != currentSnapshot) {
                dayMask = 1 shl (editingRow.dayOfWeek - 1)
                start = editingRow.startMinute
                end = editingRow.endMinute
                lunch = false
                lunchStart = DEFAULT_LUNCH_START
                lunchEnd = DEFAULT_LUNCH_END
                clearSavingDraft()
                editingSavedSnapshot = currentSnapshot
                if ((pendingAction as? PendingScheduleAction.SaveDraft)?.replacingId == editingId) {
                    pendingAction = PendingScheduleAction.None
                }
            }
        }
    }
    LaunchedEffect(
        hoursLoaded,
        busy,
        selected,
        savingDraftSignature,
        savingReplacingToken,
        savingDraftFailureSeq,
        executionFailureSeq,
        hours,
    ) {
        if (busy) return@LaunchedEffect
        val replacingTokenNow = savingReplacingToken
        val draftSigNow = savingDraftSignature
        if (draftSigNow != null || replacingTokenNow != null) {
            if (executionFailureSeq < savingDraftFailureSeq) {
                // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
                savingDraftFailureSeq = executionFailureSeq
            } else if (executionFailureSeq != savingDraftFailureSeq) {
                // Pode ter perdido a confirmação no giro (QUESTION_LOST_NOTICE), falhado, ou salvo com aviso (savedOrWarn).
                val selectedNow = selected
                if (selectedNow.isEmpty()) return@LaunchedEffect
                val failureSeqNow = savingDraftFailureSeq
                val committed = try {
                    withContext(Dispatchers.IO) {
                        val storedHours = db.dao().allWorkingHours()
                        if (replacingTokenNow != null) {
                            isReplacingDraftSaveComplete(storedHours, selectedNow, replacingTokenNow)
                        } else {
                            val expected = draftSigNow?.split('|')?.filter { it.isNotEmpty() }.orEmpty()
                            val existingSnapshots = storedHours.mapTo(HashSet()) { workingHoursSnapshot(it) }
                            expected.isNotEmpty() && expected.all { it in existingSnapshots }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (
                    !busyNow &&
                    savingDraftFailureSeq == failureSeqNow &&
                    selected == selectedNow &&
                    selectedNow.isNotEmpty() &&
                    savingReplacingToken == replacingTokenNow &&
                    savingDraftSignature == draftSigNow
                ) {
                    if (committed) workingDraftSaved() else clearSavingDraft()
                }
                return@LaunchedEffect
            }
        }
        if (!hoursLoaded || selected.isEmpty()) return@LaunchedEffect
        if (isReplacingDraftSaveComplete(hours, selected, savingReplacingToken)) {
            workingDraftSaved()
            return@LaunchedEffect
        }
        val signature = savingDraftSignature ?: return@LaunchedEffect
        val expected = signature.split('|').filter { it.isNotEmpty() }
        val existingSnapshots = hours.mapTo(HashSet()) { workingHoursSnapshot(it) }
        if (expected.isNotEmpty() && expected.all { it in existingSnapshots }) {
            workingDraftSaved()
        }
    }
    LaunchedEffect(busy, selected, savingBlockSignature, savingBlockFailureSeq, executionFailureSeq, blocks) {
        val signature = savingBlockSignature ?: return@LaunchedEffect
        if (busy || selected.isEmpty()) return@LaunchedEffect
        if (blocks.any { "${it.professionalId}:${it.startsAtEpochMs}:${it.endsAtEpochMs}" == signature }) {
            resetBlockDraft()
            return@LaunchedEffect
        }
        if (executionFailureSeq < savingBlockFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingBlockFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingBlockFailureSeq) {
            // Pode ter perdido a confirmação no giro (QUESTION_LOST_NOTICE), falhado, ou salvo lançando BLOCK_SAVED_NOTICE.
            val selectedNow = selected
            val failureSeqNow = savingBlockFailureSeq
            val committed = try {
                withContext(Dispatchers.IO) {
                    db.dao().allTimeBlocks().any {
                        "${it.professionalId}:${it.startsAtEpochMs}:${it.endsAtEpochMs}" == signature
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (
                !busyNow &&
                savingBlockFailureSeq == failureSeqNow &&
                selected == selectedNow &&
                selectedNow.isNotEmpty() &&
                savingBlockSignature == signature
            ) {
                if (committed) resetBlockDraft() else savingBlockSignature = null
            }
        }
    }
    // Qualquer ajuste diferente do padrão inicial (ou do horário carregado do banco, na edição) conta como alteração pendente.
    // Lido aqui, na composição: lido só dentro do SideEffect, mudar um campo não redesenharia este trecho e o aviso não sairia.
    val unsavedWorking = if (editing != null) {
        val saved = editingRow?.let { Triple(it.dayOfWeek, it.startMinute, it.endMinute) }
            ?: parseWorkingHoursSnapshot(editingSavedSnapshot)
        if (saved != null) {
            dayMask != (1 shl (saved.first - 1)) ||
                start != saved.second ||
                end != saved.third ||
                lunch
        } else {
            dayMask != 0 || start != baseStart || end != baseEnd || lunch
        }
    } else {
        dayMask != 0 ||
            start != baseStart ||
            end != baseEnd ||
            lunch != baseLunch ||
            (lunch && (lunchStart != baseLunchStart || lunchEnd != baseLunchEnd))
    }
    val unsavedBlock = (datePicked && dateValue != today.toString()) || !allDay
    val unsavedChanges = unsavedWorking || unsavedBlock
    SideEffect { onUnsavedChangesChange(unsavedChanges) }
    Text(
        text = "Horários de atendimento",
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() },
    )
    if (readError) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Não foi possível ler os horários agora. Nada foi apagado.",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                OutlinedButton(
                    enabled = !busy,
                    onClick = { if (!isBusyNow()) readRetryState.intValue += 1 },
                ) { Text("Tentar novamente") }
            }
        }
    }
    // Dentro do detalhe de um profissional o painel fica preso a ele: um seletor ali deixaria
    // editar os horários de outra pessoa com o nome errado no topo da tela.
    if (initialProfessionalId == null) Text("Escolha o profissional para organizar a jornada e as folgas.")
    if (initialProfessionalId == null) Box {
        OutlinedButton(enabled = !busy && professionals.isNotEmpty(), onClick = { if (!isBusyNow() && professionals.isNotEmpty()) chooser = true }, modifier = Modifier.fillMaxWidth()) {
            Text(professionals.find { it.id == selected }?.name ?: "Cadastre um profissional acima")
        }
        DropdownMenu(expanded = chooser, onDismissRequest = { chooser = false }) {
            professionals.forEach { person ->
                DropdownMenuItem(
                    text = { Text(person.name) },
                    enabled = !busy,
                    onClick = {
                        if (isBusyNow()) return@DropdownMenuItem
                        selected = person.id; resetWorkingDraft(); resetBlockDraft(); pendingAction = PendingScheduleAction.None; chooser = false
                    },
                )
            }
        }
    }
    ScheduleSection("Jornada semanal", "Marque os dias e selecione os horários", workingExpanded, { workingExpanded = !workingExpanded }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dayNames.forEachIndexed { index, day ->
                FilterChip(
                    selected = dayMask and (1 shl index) != 0,
                    enabled = !busy,
                    modifier = Modifier.semantics { contentDescription = day },
                    onClick = { if (isBusyNow()) return@FilterChip; clearSavingDraft(); dayMask = dayMask xor (1 shl index) },
                    label = { Text(day.substringBefore('-').take(3), modifier = Modifier.clearAndSetSemantics {}) },
                )
            }
        }
        ScheduleTimePair(
            first = { ScheduleTime("Abertura", start, !busy, isBusy = { isBusyNow() }) { if (!isBusyNow()) { clearSavingDraft(); start = it } } },
            second = { ScheduleTime("Fechamento", end, !busy, allowEndOfDay = true, isBusy = { isBusyNow() }) { if (!isBusyNow()) { clearSavingDraft(); end = it } } },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = lunch,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { if (!isBusyNow()) { clearSavingDraft(); lunch = it } },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = lunch, enabled = !busy, onCheckedChange = null)
            Text("Tem intervalo?")
        }
        if (lunch) ScheduleTimePair(
            first = { ScheduleTime("Início do intervalo", lunchStart, !busy, isBusy = { isBusyNow() }) { if (!isBusyNow()) { clearSavingDraft(); lunchStart = it } } },
            second = { ScheduleTime("Fim do intervalo", lunchEnd, !busy, isBusy = { isBusyNow() }) { if (!isBusyNow()) { clearSavingDraft(); lunchEnd = it } } },
        )
        val jornadaFalta = when {
            selected.isEmpty() -> if (professionals.isEmpty()) {
                "Cadastre um profissional para salvar."
            } else {
                "Escolha um profissional para salvar."
            }
            dayMask == 0 -> "Marque pelo menos um dia para salvar."
            else -> null
        }
        if (jornadaFalta != null) {
            Text(
                text = jornadaFalta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            enabled = !busy && selected.isNotEmpty() && dayMask != 0 && storeZoneLoaded && hoursLoaded,
            modifier = Modifier.semantics { jornadaFalta?.let { stateDescription = it } },
            onClick = {
            if (isBusyNow() || selected.isEmpty() || dayMask == 0 || !storeZoneLoaded || !hoursLoaded) return@Button
            val person = selected
            val replace = editing
            val mask = dayMask
            val from = start
            val until = end
            val breakFrom = if (lunch) lunchStart else null
            val breakUntil = if (lunch) lunchEnd else null
            val draft = ScheduleDraft(daysFromMask(mask), from, until, breakFrom, breakUntil)
            val expectedDraftSignature = pendingSaveDraftSignature(
                hours = hours,
                professionalId = person,
                replacingId = replace,
                dayMask = mask,
                start = from,
                end = until,
                breakStart = breakFrom,
                breakEnd = breakUntil,
            )
            val expectedReplacingToken = replace?.let { replacingId ->
                replacingDraftToken(
                    replacingId = replacingId,
                    signature = scheduleDraftWindowsSignature(person, mask, from, until, breakFrom, breakUntil),
                )
            }
            savingDraftFailureSeq = executionState?.failureSeq ?: 0
            savingDraftSignature = expectedDraftSignature
            savingReplacingToken = expectedReplacingToken
            executeTracked {
                val (result, bookingGapWarning) = runWithSavingDraftSignature(
                    expectedSignature = expectedReplacingToken ?: expectedDraftSignature,
                    currentSignature = { if (expectedReplacingToken != null) savingReplacingToken else savingDraftSignature },
                    clearSignature = {
                        if (expectedReplacingToken != null) savingReplacingToken = null else savingDraftSignature = null
                    },
                ) {
                    // Sobrevive ao giro enquanto grava; na tela recriada, o rascunho limpa quando a jornada chegar do banco.
                    finishDespiteRotation {
                        saveScheduleDraftCheckingBookingGap(
                            db = db,
                            professional = person,
                            draft = draft,
                            replacing = replace,
                            zone = zone,
                            nowEpochMs = scheduleNowEpochMs(),
                            force = false,
                        )
                    }
                }
                when (result) {
                    is ScheduleSaveResult.NeedsConfirmation -> {
                        runAskOnScreenClearingSignature(
                            askBlock = {
                                askOnScreen {
                                    clearSavingDraft()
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
                            },
                            clearIfUnchanged = {
                                if (expectedReplacingToken != null) {
                                    if (savingReplacingToken == expectedReplacingToken) savingReplacingToken = null
                                } else if (savingDraftSignature == expectedDraftSignature) {
                                    savingDraftSignature = null
                                }
                            },
                        )
                        ""
                    }
                    ScheduleSaveResult.Saved -> {
                        updateScreenAfterSave {
                            workingDraftSaved()
                        }
                        savedOrWarn(SCHEDULE_SAVED_MESSAGE, bookingGapWarning)
                    }
                }
            }
        }) { Text(if (editing == null) "Salvar jornada" else "Salvar alteração") }
        if (editing != null) TextButton(enabled = !busy, onClick = { if (!isBusyNow()) { resetWorkingDraft(); pendingAction = PendingScheduleAction.None } }) { Text("Cancelar edição") }
        val ownHours = remember(hours, selected) { hours.filter { it.professionalId == selected } }
        val ownHoursByDay = remember(hours, selected) { ownHours.groupBy { it.dayOfWeek } }
        if (!readError && !hoursLoaded) {
            Text(
                text = "Carregando…",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        } else if (!readError && ownHours.isEmpty()) {
            Text("Nenhum expediente cadastrado para este profissional.")
        }
        ownHoursByDay.forEach { (day, rows) ->
            key(day) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(dayNames[day-1], style = MaterialTheme.typography.titleSmall)
                        rows.forEach { row ->
                            key(row.id) {
                                val faixa = "${clockLabel(row.startMinute)}–${clockLabel(row.endMinute)}"
                                Text(faixa)
                                FlowRow {
                                    TextButton(
                                        enabled = !busy,
                                        modifier = Modifier.semantics {
                                            contentDescription = "Editar horário de ${dayNames[day - 1]}, $faixa"
                                        },
                                        onClick = {
                                            if (isBusyNow()) return@TextButton
                                            editing = row.id; editingSavedSnapshot = workingHoursSnapshot(row); dayMask = 1 shl (day-1); start = row.startMinute; end = row.endMinute; lunch = false; lunchStart = DEFAULT_LUNCH_START; lunchEnd = DEFAULT_LUNCH_END; clearSavingDraft(); workingExpanded = true
                                        },
                                    ) { Box(Modifier.clearAndSetSemantics {}) { Text("Editar horário") } }
                                    TextButton(
                                        enabled = !busy && storeZoneLoaded,
                                        modifier = Modifier.semantics {
                                            contentDescription = "Remover horário de ${dayNames[day - 1]}, $faixa"
                                        },
                                        onClick = {
                                            if (isBusyNow() || !storeZoneLoaded) return@TextButton
                                            val person = selected
                                            val rowId = row.id
                                            executeTracked {
                                                val affected = finishDespiteRotation {
                                                    countAffectedAppointmentsForWorkingHoursRemoval(
                                                        db = db,
                                                        professional = person,
                                                        workingHoursId = rowId,
                                                        zone = zone,
                                                        nowEpochMs = scheduleNowEpochMs(),
                                                    )
                                                }
                                                askOnScreen {
                                                    pendingAction = PendingScheduleAction.RemoveWorkingHours(
                                                        professionalId = person,
                                                        workingHoursId = rowId,
                                                        affectedCount = affected,
                                                    )
                                                }
                                                ""
                                            }
                                        },
                                    ) { Box(Modifier.clearAndSetSemantics {}) { Text("Remover") } }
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
        OutlinedButton(enabled = !busy, onClick = { if (!isBusyNow()) dateDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Data: ${LocalDate.parse(dateValue).format(brazilDate)}") }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = allDay,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { if (!isBusyNow()) { savingBlockSignature = null; allDay = it } },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = allDay, enabled = !busy, onCheckedChange = null)
            Text("Dia inteiro")
        }
        if (!allDay) ScheduleTimePair(
            first = { ScheduleTime("Início", blockStart, !busy, isBusy = { isBusyNow() }) { if (!isBusyNow()) { savingBlockSignature = null; blockStart = it } } },
            second = { ScheduleTime("Fim", blockEnd, !busy, allowEndOfDay = true, isBusy = { isBusyNow() }) { if (!isBusyNow()) { savingBlockSignature = null; blockEnd = it } } },
        )
        Text("Agendamentos já marcados não são cancelados. Confira a agenda ao criar uma folga.")
        val bloqueioFalta = when {
            selected.isNotEmpty() -> null
            professionals.isEmpty() -> "Cadastre um profissional para salvar."
            else -> "Escolha um profissional para salvar."
        }
        if (bloqueioFalta != null) {
            Text(
                text = bloqueioFalta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            enabled = !busy && selected.isNotEmpty() && storeZoneLoaded && blocksLoaded,
            modifier = Modifier.semantics { bloqueioFalta?.let { stateDescription = it } },
            onClick = {
            if (isBusyNow() || selected.isEmpty() || !storeZoneLoaded || !blocksLoaded) return@Button
            val person = selected
            val date = LocalDate.parse(dateValue)
            val full = allDay
            val from = blockStart
            val to = blockEnd
            val reason = if (full) "Folga — dia inteiro" else "Bloqueio manual"
            val expectedBlockSignature = runCatching { scheduleBlockRange(date, zone, full, from, to) }
                .getOrNull()
                ?.let { "$person:${it.first}:${it.second}" }
                ?.takeIf { sig ->
                    blocks.none { "${it.professionalId}:${it.startsAtEpochMs}:${it.endsAtEpochMs}" == sig }
                }
            savingBlockFailureSeq = executionState?.failureSeq ?: 0
            savingBlockSignature = expectedBlockSignature
            executeTracked {
                val (result, range) = try {
                    val computedRange = scheduleBlockRange(date, zone, full, from, to)
                    // Sobrevive ao giro enquanto grava; na tela recriada, o rascunho limpa quando o bloqueio chegar do banco.
                    val saveResult = finishDespiteRotation {
                        saveTimeBlockCheckingConflicts(
                            db = db,
                            professional = person,
                            startsAtEpochMs = computedRange.first,
                            endsAtEpochMs = computedRange.second,
                            reason = reason,
                            nowEpochMs = scheduleNowEpochMs(),
                            force = false,
                        )
                    }
                    saveResult to computedRange
                } catch (error: Exception) {
                    if (error !is CancellationException) {
                        updateScreenAfterSave {
                            if (savingBlockSignature == expectedBlockSignature) {
                                savingBlockSignature = null
                            }
                        }
                    }
                    throw error
                }
                when (result) {
                    is ScheduleSaveResult.NeedsConfirmation -> {
                        runAskOnScreenClearingSignature(
                            askBlock = {
                                askOnScreen {
                                    savingBlockSignature = null
                                    pendingAction = PendingScheduleAction.SaveBlock(
                                        professionalId = person,
                                        startsAtEpochMs = range.first,
                                        endsAtEpochMs = range.second,
                                        reason = reason,
                                        affectedCount = result.affectedCount,
                                    )
                                }
                            },
                            clearIfUnchanged = {
                                if (savingBlockSignature == expectedBlockSignature) {
                                    savingBlockSignature = null
                                }
                            },
                        )
                        ""
                    }
                    ScheduleSaveResult.Saved -> {
                        updateScreenAfterSave {
                            resetBlockDraft()
                        }
                        throw FeedbackNotice(BLOCK_SAVED_NOTICE)
                    }
                }
            }
        }) { Text("Salvar bloqueio") }
        val ownBlocks = remember(blocks, selected) { blocks.filter { it.professionalId == selected } }
        val formattedOwnBlocks = remember(ownBlocks, zone) {
            ownBlocks.map { block -> formatTimeBlockForPanel(block, zone) }
        }
        if (!readError && !blocksLoaded) {
            Text(
                text = "Carregando…",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        } else if (!readError && ownBlocks.isEmpty()) {
            Text("Nenhuma folga ou bloqueio cadastrado.")
        }
        formattedOwnBlocks.forEach { block ->
            key(block.id) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(block.blockDate, style = MaterialTheme.typography.titleSmall)
                        Text(block.blockRange)
                        ScheduleRemove(
                            label = "Remover bloqueio",
                            detail = "Este período ficará disponível conforme a jornada do profissional.",
                            enabled = !busy && executionState?.busy != true,
                            contentDescription = block.removeContentDescription,
                            isBusyNow = { isBusyNow() },
                        ) { executeTracked { finishDespiteRotation { db.dao().deleteTimeBlock(block.id) }; "Bloqueio removido." } }
                    }
                }
            }
        }
    }
    if (dateDialog) ScheduleDate(
        value = LocalDate.parse(dateValue),
        minDate = today,
        today = today,
        dismiss = { dateDialog = false },
    ) { picked ->
        if (isBusyNow()) return@ScheduleDate
        savingBlockSignature = null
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
                    onDismissRequest = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                    title = { ScheduleDialogTitleText("Confirmar remoção") },
                    text = {
                        Text(
                            text = "Remover este horário? Os agendamentos existentes serão mantidos.",
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            enabled = !busy &&
                                executionState?.busy != true &&
                                storeZoneLoaded &&
                                hoursLoaded,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (isBusyNow() || !storeZoneLoaded || !hoursLoaded) return@TextButton
                                pendingAction = PendingScheduleAction.None
                                executeTracked {
                                    val (result, bookingGapWarning) = deleteWorkingHoursCheckingBookingGap(
                                        db = db,
                                        professional = activePending.professionalId,
                                        workingHoursId = activePending.workingHoursId,
                                        zone = zone,
                                        nowEpochMs = scheduleNowEpochMs(),
                                        force = false,
                                    )
                                    when (result) {
                                        is ScheduleSaveResult.NeedsConfirmation -> {
                                            askOnScreen {
                                                pendingAction = activePending.copy(affectedCount = result.affectedCount)
                                            }
                                            ""
                                        }
                                        ScheduleSaveResult.Saved -> {
                                            updateScreenAfterSave {
                                                if (editing == activePending.workingHoursId) {
                                                    resetWorkingDraft()
                                                }
                                            }
                                            savedOrWarn(WORKING_HOURS_REMOVED_MESSAGE, bookingGapWarning)
                                        }
                                    }
                                }
                            },
                        ) { ScheduleDialogButtonText("Remover") }
                    },
                    dismissButton = {
                        TextButton(
                            enabled = !busy && executionState?.busy != true,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                        ) { ScheduleDialogButtonText("Cancelar") }
                    },
                )
            } else {
                AlertDialog(
                    onDismissRequest = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                    title = { ScheduleDialogTitleText(scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)) },
                    text = {
                        Text(
                            text = scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, activePending.affectedCount),
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            enabled = !busy &&
                                executionState?.busy != true &&
                                storeZoneLoaded &&
                                hoursLoaded,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (isBusyNow() || !storeZoneLoaded || !hoursLoaded) return@TextButton
                                pendingAction = PendingScheduleAction.None
                                executeTracked {
                                    val (_, bookingGapWarning) = deleteWorkingHoursCheckingBookingGap(
                                        db = db,
                                        professional = activePending.professionalId,
                                        workingHoursId = activePending.workingHoursId,
                                        zone = zone,
                                        nowEpochMs = scheduleNowEpochMs(),
                                        force = true,
                                    )
                                    updateScreenAfterSave {
                                        if (editing == activePending.workingHoursId) {
                                            resetWorkingDraft()
                                        }
                                    }
                                    savedOrWarn(WORKING_HOURS_REMOVED_MESSAGE, bookingGapWarning)
                                }
                            },
                        ) { ScheduleDialogButtonText("Confirmar") }
                    },
                    dismissButton = {
                        TextButton(
                            enabled = !busy && executionState?.busy != true,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                        ) { ScheduleDialogButtonText("Voltar") }
                    },
                )
            }

            is PendingScheduleAction.SaveDraft -> AlertDialog(
                onDismissRequest = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                title = { ScheduleDialogTitleText(scheduleConflictTitle(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS)) },
                text = {
                    Text(
                        text = scheduleConflictMessage(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS, activePending.affectedCount),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy &&
                            executionState?.busy != true &&
                            storeZoneLoaded &&
                            hoursLoaded,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            if (isBusyNow() || !storeZoneLoaded || !hoursLoaded) return@TextButton
                            pendingAction = PendingScheduleAction.None
                            val draft = ScheduleDraft(
                                days = daysFromMask(activePending.dayMask),
                                start = activePending.start,
                                end = activePending.end,
                                breakStart = activePending.breakStart,
                                breakEnd = activePending.breakEnd,
                            )
                            val expectedDraftSignature = pendingSaveDraftSignature(
                                hours = hours,
                                professionalId = activePending.professionalId,
                                replacingId = activePending.replacingId,
                                dayMask = activePending.dayMask,
                                start = activePending.start,
                                end = activePending.end,
                                breakStart = activePending.breakStart,
                                breakEnd = activePending.breakEnd,
                            )
                            val expectedReplacingToken = activePending.replacingId?.let { replacingId ->
                                replacingDraftToken(
                                    replacingId = replacingId,
                                    signature = scheduleDraftWindowsSignature(
                                        activePending.professionalId,
                                        activePending.dayMask,
                                        activePending.start,
                                        activePending.end,
                                        activePending.breakStart,
                                        activePending.breakEnd,
                                    ),
                                )
                            }
                            savingDraftFailureSeq = executionState?.failureSeq ?: 0
                            savingDraftSignature = expectedDraftSignature
                            savingReplacingToken = expectedReplacingToken
                            executeTracked {
                                val (_, bookingGapWarning) = runWithSavingDraftSignature(
                                    expectedSignature = expectedReplacingToken ?: expectedDraftSignature,
                                    currentSignature = { if (expectedReplacingToken != null) savingReplacingToken else savingDraftSignature },
                                    clearSignature = {
                                        if (expectedReplacingToken != null) savingReplacingToken = null else savingDraftSignature = null
                                    },
                                ) {
                                    finishDespiteRotation {
                                        saveScheduleDraftCheckingBookingGap(
                                            db = db,
                                            professional = activePending.professionalId,
                                            draft = draft,
                                            replacing = activePending.replacingId,
                                            zone = zone,
                                            nowEpochMs = scheduleNowEpochMs(),
                                            force = true,
                                        )
                                    }
                                }
                                updateScreenAfterSave {
                                    workingDraftSaved()
                                }
                                savedOrWarn(SCHEDULE_SAVED_MESSAGE, bookingGapWarning)
                            }
                        },
                    ) { ScheduleDialogButtonText("Confirmar") }
                },
                dismissButton = {
                    TextButton(
                        enabled = !busy && executionState?.busy != true,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                    ) { ScheduleDialogButtonText("Voltar") }
                },
            )

            is PendingScheduleAction.SaveBlock -> AlertDialog(
                onDismissRequest = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                title = { ScheduleDialogTitleText(scheduleConflictTitle(ScheduleConflictKind.BLOCK)) },
                text = {
                    Text(
                        text = scheduleConflictMessage(ScheduleConflictKind.BLOCK, activePending.affectedCount),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy &&
                            executionState?.busy != true &&
                            storeZoneLoaded &&
                            blocksLoaded,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            if (isBusyNow() || !storeZoneLoaded || !blocksLoaded) return@TextButton
                            pendingAction = PendingScheduleAction.None
                            val expectedBlockSignature =
                                "${activePending.professionalId}:${activePending.startsAtEpochMs}:${activePending.endsAtEpochMs}"
                                    .takeIf { sig ->
                                        blocks.none { "${it.professionalId}:${it.startsAtEpochMs}:${it.endsAtEpochMs}" == sig }
                                    }
                            savingBlockFailureSeq = executionState?.failureSeq ?: 0
                            savingBlockSignature = expectedBlockSignature
                            executeTracked {
                                try {
                                    finishDespiteRotation {
                                        saveTimeBlockCheckingConflicts(
                                            db = db,
                                            professional = activePending.professionalId,
                                            startsAtEpochMs = activePending.startsAtEpochMs,
                                            endsAtEpochMs = activePending.endsAtEpochMs,
                                            reason = activePending.reason,
                                            nowEpochMs = scheduleNowEpochMs(),
                                            force = true,
                                        )
                                    }
                                } catch (error: Exception) {
                                    if (error !is CancellationException) {
                                        updateScreenAfterSave {
                                            if (savingBlockSignature == expectedBlockSignature) {
                                                savingBlockSignature = null
                                            }
                                        }
                                    }
                                    throw error
                                }
                                updateScreenAfterSave {
                                    resetBlockDraft()
                                }
                                throw FeedbackNotice(BLOCK_SAVED_NOTICE)
                            }
                        },
                    ) { ScheduleDialogButtonText("Confirmar") }
                },
                dismissButton = {
                    TextButton(
                        enabled = !busy && executionState?.busy != true,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { if (!isBusyNow()) pendingAction = PendingScheduleAction.None },
                    ) { ScheduleDialogButtonText("Voltar") }
                },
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
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    Text(subtitle, style = MaterialTheme.typography.bodySmall)
                }
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            }
            if (expanded) content()
        }
    }
}

/**
 * Dois botões de horário lado a lado; um embaixo do outro em tela estreita, letra grande ou quando alguma palavra do rótulo
 * partiria ao meio. Só com o limite fixo de letra, "Fechamento" quebrava em 360 dp e 1,15x e o botão escondia a hora.
 */
@Composable
private fun ScheduleTimePair(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) {
    val estreito = LocalDensity.current.fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    // Um só contêiner para os dois formatos: com dois ramos, girar o celular fechava o seletor de hora aberto.
    Layout(content = { first(); second() }) { botoes, limites ->
        val vao = 8.dp.roundToPx()
        val metade = (limites.maxWidth - vao) / 2
        // A largura mínima de um texto é a da maior palavra: o rótulo pode ir para a segunda linha, mas nunca partir palavra.
        val ladoALado = !estreito && botoes.all { it.minIntrinsicWidth(Constraints.Infinity) < metade }
        val largura = if (ladoALado) metade else limites.maxWidth
        val medidos = botoes.map { it.measure(Constraints(minWidth = largura, maxWidth = largura)) }
        val altura = if (ladoALado) medidos.maxOf { it.height } else medidos.sumOf { it.height } + vao * (medidos.size - 1)
        layout(limites.maxWidth, altura) {
            var x = 0
            var y = 0
            medidos.forEach {
                it.placeRelative(x, y)
                if (ladoALado) x += largura + vao else y += it.height + vao
            }
        }
    }
}

@Composable private fun ScheduleTime(label: String, value: Int, enabled: Boolean, allowEndOfDay: Boolean = false, isBusy: () -> Boolean = { false }, change: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val compact = LocalDensity.current.fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    OutlinedButton(
        enabled = enabled,
        onClick = { if (!isBusy()) open = true },
        modifier = if (compact) Modifier.heightIn(min = 48.dp) else Modifier,
        contentPadding = if (compact) PaddingValues(horizontal = 16.dp, vertical = 10.dp) else ButtonDefaults.ContentPadding,
    ) {
        Column {
            Text(
                text = label,
                style = if (compact) MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp) else MaterialTheme.typography.labelMedium,
            )
            Text(
                text = clockLabel(value),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    if (open) {
        fun minutesOf(picked: LocalTime): Int =
            (picked.hour * 60 + picked.minute).let { if (allowEndOfDay && it == 0) 1440 else it }
        AgendaTimePickerDialog(
            initialTime = LocalTime.of((value / 60) % 24, value % 60),
            title = label,
            onDismiss = { open = false },
            onSelect = { picked ->
                if (!isBusy()) {
                    change(minutesOf(picked))
                    open = false
                }
            },
            resultLabel = { clockLabel(minutesOf(it)) },
        )
    }
}

@Composable
private fun ScheduleDate(
    value: LocalDate,
    minDate: LocalDate,
    today: LocalDate = minDate,
    dismiss: () -> Unit,
    select: (LocalDate) -> Unit,
) {
    AgendaDatePickerDialog(
        initialDate = value,
        onDismiss = dismiss,
        onSelect = select,
        minDate = minDate,
        today = today,
    )
}

@Composable
private fun ScheduleRemove(
    label: String,
    detail: String,
    enabled: Boolean,
    contentDescription: String? = null,
    isBusyNow: () -> Boolean = { false },
    remove: () -> Unit,
) {
    var ask by rememberSaveable { mutableStateOf(false) }
    TextButton(
        enabled = enabled,
        modifier = if (contentDescription != null) {
            Modifier.semantics { this.contentDescription = contentDescription }
        } else {
            Modifier
        },
        onClick = { if (!isBusyNow()) ask = true },
    ) {
        if (contentDescription != null) {
            Box(Modifier.clearAndSetSemantics {}) { Text(label) }
        } else {
            Text(label)
        }
    }
    if (ask) AlertDialog(
        onDismissRequest = { if (!isBusyNow()) ask = false },
        title = { ScheduleDialogTitleText("Confirmar remoção") },
        text = { Text(detail, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    if (isBusyNow()) return@TextButton
                    ask = false
                    remove()
                },
            ) { ScheduleDialogButtonText("Remover") }
        },
        dismissButton = {
            TextButton(
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = { if (!isBusyNow()) ask = false },
            ) { ScheduleDialogButtonText("Cancelar") }
        },
    )
}

@Composable
private fun ScheduleDialogTitleText(
    text: String,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = LocalTextStyle.current
        val availablePx = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val fittedStyle = remember(text, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
        }
        Text(
            text = text,
            style = fittedStyle,
            modifier = modifier,
        )
    }
}

@Composable
private fun ScheduleDialogButtonText(text: String) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val baseStyle = LocalTextStyle.current
    val maxTextWidthDp = (LocalConfiguration.current.screenWidthDp.dp - 112.dp).coerceIn(160.dp, 488.dp)
    val availablePx = with(density) { maxTextWidthDp.roundToPx() }
    val fittedStyle = remember(text, baseStyle, availablePx, density, measurer) {
        estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
    }
    Text(
        text = text,
        style = fittedStyle,
    )
}

private fun scheduleNowEpochMs(): Long = com.barberflow.app.agenda.agendaNowEpochMs()

/** Grava a jornada e diz se ela deixou o robô sem conseguir marcar: horário só para quem não faz nenhum serviço. */
private suspend fun saveScheduleDraftCheckingBookingGap(
    db: AppDatabase,
    professional: String,
    draft: ScheduleDraft,
    replacing: String?,
    zone: ZoneId,
    nowEpochMs: Long,
    force: Boolean,
): Pair<ScheduleSaveResult, String?> = db.withTransaction {
    val linkGapBefore = currentRobotLinkGap(db)
    val result = saveScheduleDraftCheckingConflicts(
        db = db,
        professional = professional,
        draft = draft,
        replacing = replacing,
        zone = zone,
        nowEpochMs = nowEpochMs,
        force = force,
    )
    result to if (result is ScheduleSaveResult.Saved) newRobotLinkGap(db, linkGapBefore) else null
}

/** Remove o horário e verifica na mesma transação se o salão ficou sem nenhuma jornada ativa. */
private suspend fun deleteWorkingHoursCheckingBookingGap(
    db: AppDatabase,
    professional: String,
    workingHoursId: String,
    zone: ZoneId,
    nowEpochMs: Long,
    force: Boolean,
): Pair<ScheduleSaveResult, String?> = finishDespiteRotation {
    db.withTransaction {
        val dao = db.dao()
        val activeProfessionals = dao.activeProfessionals()
        val linkGapBefore = currentRobotLinkGap(db)
        val hadHoursBefore = OnboardingProgress.from(
            services = emptyList(),
            professionals = activeProfessionals,
            hours = dao.allWorkingHours(),
            clients = emptyList(),
        ).hoursReady
        val result = deleteWorkingHoursCheckingConflicts(
            db = db,
            professional = professional,
            workingHoursId = workingHoursId,
            zone = zone,
            nowEpochMs = nowEpochMs,
            force = force,
        )
        val warning = if (result is ScheduleSaveResult.Saved && hadHoursBefore) {
            val hasHoursAfter = OnboardingProgress.from(
                services = emptyList(),
                professionals = activeProfessionals,
                hours = dao.allWorkingHours(),
                clients = emptyList(),
            ).hoursReady
            if (!hasHoursAfter) NO_WORKING_HOURS_ROBOT_WARNING else newRobotLinkGap(db, linkGapBefore)
        } else {
            null
        }
        result to warning
    }
}

/** "Hoje" no fuso da barbearia, pelo mesmo relógio injetável da Agenda (testes fixam a hora). */
private fun scheduleToday(zone: ZoneId, nowEpochMs: Long = scheduleNowEpochMs()): LocalDate =
    Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
