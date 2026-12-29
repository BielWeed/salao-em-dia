package com.barberflow.app.agenda

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalPendingNotificationNavigation
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.CancelResult
import com.barberflow.app.data.effectivePriceCents
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.FolhaSemVoltarProprio
import com.barberflow.app.ui.VoltarDaFolha
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.feedbackErrorMessage
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberFechamentoDaFolha
import com.barberflow.app.ui.topoLivreDaFolha
import com.barberflow.app.ui.updateScreenAfterSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

private enum class RemarcarSheetStep { SUMMARY, RESCHEDULE, CHANGE_CLIENT }
private const val CLOCK_REFRESH_MS = 30_000L
internal const val APPOINTMENT_TIME_CHANGED_MESSAGE =
    "O cliente mudou este horário agora há pouco. Confira antes de alterar."
internal const val RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE =
    "Este agendamento foi cancelado ou não existe mais. Confira a agenda."
internal const val CANCEL_NOT_FOUND_MESSAGE =
    "Agendamento não encontrado. Confira a agenda."

private fun isTerminalAppointmentNotice(message: String): Boolean =
    message == RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE ||
        message == CANCEL_NOT_FOUND_MESSAGE

internal fun canDismissRemarcarSheet(busy: Boolean): Boolean = !busy

internal fun dispatchRemarcarSheetDismiss(busy: Boolean, onDismiss: () -> Unit): Boolean {
    if (!canDismissRemarcarSheet(busy)) return false
    onDismiss()
    return true
}

internal sealed interface PendingDbAcknowledgeRead {
    data class Confirmed(val startsAtEpochMs: Long) : PendingDbAcknowledgeRead
    data object NotConfirmedOrMissing : PendingDbAcknowledgeRead
    data object TransientError : PendingDbAcknowledgeRead
}

internal suspend fun readConfirmedStartForTimeChangeAcknowledge(
    readAppointment: suspend () -> AppointmentEntity?,
): PendingDbAcknowledgeRead = try {
    val confirmedStart = readAppointment()
        ?.takeIf { it.status == STATUS_CONFIRMED }
        ?.startsAtEpochMs
    if (confirmedStart != null) {
        PendingDbAcknowledgeRead.Confirmed(confirmedStart)
    } else {
        PendingDbAcknowledgeRead.NotConfirmedOrMissing
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    PendingDbAcknowledgeRead.TransientError
}

/**
 * Remarcar, trocar cliente ou cancelar um agendamento (tela 04 do desenho aprovado): ModalBottomSheet com resumo,
 * escolha por toque de novo dia e novo horário livre (preservando a duração original e excluindo o
 * próprio agendamento), botão "Remarcar" (com `operationId` idempotente em `rememberSaveable`),
 * botão "Trocar cliente" e botão "Cancelar agendamento" com diálogo de confirmação. Assinatura congelada.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemarcarSheet(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    appointmentId: String,
    onDismiss: () -> Unit,
    appointmentsLoaded: Boolean = true,
) {
    val appointment = remember(data.appointments, appointmentId) {
        data.appointments.find { it.id == appointmentId }
    }
    if (appointment == null) {
        if (appointmentsLoaded && data.appointmentsLoaded) {
            LaunchedEffect(appointmentId) { onDismiss() }
        }
        return
    }
    if (!appointmentsLoaded) return

    val zone = data.zone
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val effectiveAppointmentsLoaded = appointmentsLoaded && data.appointmentsLoaded
    val rescheduleEligibilityLoaded = effectiveAppointmentsLoaded &&
        data.servicesLoaded &&
        data.professionalsLoaded &&
        data.clientsLoaded
    val slotsDataLoaded = storeZoneLoaded &&
        rescheduleEligibilityLoaded &&
        data.workingHoursLoaded &&
        data.timeBlocksLoaded
    val changeClientsLoaded = data.clientsLoaded && data.messagingBindingsLoaded
    val canConfirmChangeClient = storeZoneLoaded && effectiveAppointmentsLoaded && changeClientsLoaded
    val canMutateAppointment = storeZoneLoaded && effectiveAppointmentsLoaded
    val pendingNotificationNavigationNow by rememberUpdatedState(LocalPendingNotificationNavigation.current)
    val executionFailureSeq = executionState?.failureSeq ?: 0
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(agendaNowEpochMs()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = agendaNowEpochMs()
                withContext(Dispatchers.Main.immediate) { delay(CLOCK_REFRESH_MS) }
            }
        }
    }
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    // Horário que o barbeiro viu ao abrir a folha, ao voltar ao resumo ou quando o aviso de mudança apareceu:
    // evita agir em cima de um horário que o cliente acabou de remarcar pelo WhatsApp.
    var seenStartsAtEpochMs by rememberSaveable(appointment.id) { mutableLongStateOf(appointment.startsAtEpochMs) }
    // Separado de seenStartsAtEpochMs para o aviso em Remarcar não trocar o dia nem limpar a escolha atual.
    var rescheduleAnchorEpochMs by rememberSaveable(appointment.id) { mutableLongStateOf(appointment.startsAtEpochMs) }
    // Se o aviso chegar antes de o Flow atualizar a tela, só considera o dono ciente quando esse horário aparecer.
    var pendingAcknowledgedStartEpochMs by rememberSaveable(appointment.id) { mutableStateOf<Long?>(null) }
    // Horário que o Flow exibia quando o aviso foi reconhecido: se o Flow pular para outro horário (ex.: T0->T1->T2), libera.
    var pendingAcknowledgeFlowBaselineEpochMs by rememberSaveable(appointment.id) { mutableStateOf<Long?>(null) }
    // Após giro, consulta o horário atual no banco antes de dar o aviso por visto (a memória pode estar atrasada).
    var pendingDbAcknowledge by rememberSaveable(appointment.id) { mutableStateOf(false) }
    val currentStartsAtEpochMs by rememberUpdatedState(appointment.startsAtEpochMs)
    val originalStartZoned = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
    val originalEndZoned = Instant.ofEpochMilli(appointment.endsAtEpochMs).atZone(zone)
    val endsAtNextDayMidnight = isNextDayMidnight(originalStartZoned.toLocalDate(), appointment.endsAtEpochMs, zone)
    val anchorStartZoned = Instant.ofEpochMilli(rescheduleAnchorEpochMs).atZone(zone)
    val initialTargetDate = maxOf(today, anchorStartZoned.toLocalDate())

    var sheetStepName by rememberSaveable(appointment.id) { mutableStateOf(RemarcarSheetStep.SUMMARY.name) }
    val sheetStep = RemarcarSheetStep.entries.firstOrNull { it.name == sheetStepName } ?: RemarcarSheetStep.SUMMARY
    var userSelectedTargetDate by rememberSaveable(appointment.id) { mutableStateOf(false) }
    var userClearedInitialTargetDate by rememberSaveable(appointment.id) { mutableStateOf(false) }
    var targetDateText by rememberSaveable(appointment.id) { mutableStateOf(initialTargetDate.toString()) }
    var selectedTimeText by rememberSaveable(appointment.id) { mutableStateOf("") }
    var showDatePicker by rememberSaveable(appointment.id) { mutableStateOf(false) }
    var showTimePicker by rememberSaveable(appointment.id) { mutableStateOf(false) }
    var encaixeError by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    var rescheduleError by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    fun resetRescheduleSelection() {
        val resetTargetDate = maxOf(
            today,
            Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone).toLocalDate(),
        )
        userSelectedTargetDate = false
        userClearedInitialTargetDate = false
        targetDateText = resetTargetDate.toString()
        selectedTimeText = ""
        encaixeError = null
        rescheduleError = null
        showDatePicker = false
        showTimePicker = false
    }
    LaunchedEffect(zone, today, initialTargetDate, storeZoneLoaded, effectiveAppointmentsLoaded, host.busy) {
        if (!storeZoneLoaded || !effectiveAppointmentsLoaded || host.busy) return@LaunchedEffect
        val currentTarget = parseIsoDateOrDefault(targetDateText, initialTargetDate)
        val expected = when {
            currentTarget.isBefore(today) -> {
                userSelectedTargetDate = false
                userClearedInitialTargetDate = true
                today
            }
            !userSelectedTargetDate -> if (userClearedInitialTargetDate) today else initialTargetDate
            else -> currentTarget
        }
        val expectedText = expected.toString()
        if (targetDateText != expectedText) {
            targetDateText = expectedText
            selectedTimeText = ""
            encaixeError = null
            rescheduleError = null
        }
    }
    var clientSearch by rememberSaveable(appointment.id) { mutableStateOf("") }
    var pendingNewClientId by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    var changeClientError by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    var cancelError by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    var confirmCancel by rememberSaveable(appointment.id) { mutableStateOf(false) }
    // Ação que esta folha mandou gravar: se girar no meio, fecha quando o novo estado chegar do banco.
    var savingRescheduleStartEpochMs by rememberSaveable(appointment.id) { mutableStateOf<Long?>(null) }
    var savingRescheduleFailureSeq by rememberSaveable(appointment.id) { mutableIntStateOf(0) }
    var savingCancel by rememberSaveable(appointment.id) { mutableStateOf(false) }
    var savingCancelFailureSeq by rememberSaveable(appointment.id) { mutableIntStateOf(0) }
    var savingChangeClientId by rememberSaveable(appointment.id) { mutableStateOf<String?>(null) }
    var savingChangeClientFailureSeq by rememberSaveable(appointment.id) { mutableIntStateOf(0) }
    val hasTimeChangedNotice = rescheduleError == APPOINTMENT_TIME_CHANGED_MESSAGE ||
        changeClientError == APPOINTMENT_TIME_CHANGED_MESSAGE ||
        cancelError == APPOINTMENT_TIME_CHANGED_MESSAGE
    val hasTimeChangedNoticeNow by rememberUpdatedState(hasTimeChangedNotice)
    fun acknowledgeTimeChangeNotice(observedDbStart: Long?) {
        if (observedDbStart == null) return
        pendingDbAcknowledge = false
        if (currentStartsAtEpochMs == observedDbStart) {
            seenStartsAtEpochMs = observedDbStart
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
        } else {
            pendingAcknowledgedStartEpochMs = observedDbStart
            pendingAcknowledgeFlowBaselineEpochMs = currentStartsAtEpochMs
        }
    }
    LaunchedEffect(appointment.id, appointment.startsAtEpochMs, pendingDbAcknowledge, hasTimeChangedNotice) {
        if (!pendingDbAcknowledge) return@LaunchedEffect
        if (!hasTimeChangedNotice) {
            pendingDbAcknowledge = false
            return@LaunchedEffect
        }
        val read = withContext(Dispatchers.IO) {
            readConfirmedStartForTimeChangeAcknowledge { db.dao().appointment(appointment.id) }
        }
        when (read) {
            is PendingDbAcknowledgeRead.Confirmed -> {
                if (hasTimeChangedNoticeNow) acknowledgeTimeChangeNotice(read.startsAtEpochMs)
            }
            PendingDbAcknowledgeRead.NotConfirmedOrMissing -> {
                pendingDbAcknowledge = false
            }
            PendingDbAcknowledgeRead.TransientError -> {
                // Erro transitório de leitura: preserva pendingDbAcknowledge = true para nova tentativa.
            }
        }
    }
    LaunchedEffect(
        appointment.startsAtEpochMs,
        pendingAcknowledgedStartEpochMs,
        pendingAcknowledgeFlowBaselineEpochMs,
        hasTimeChangedNotice,
    ) {
        val pending = pendingAcknowledgedStartEpochMs ?: return@LaunchedEffect
        if (!hasTimeChangedNotice) {
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
        } else if (
            appointment.startsAtEpochMs == pending ||
            (pendingAcknowledgeFlowBaselineEpochMs != null &&
                appointment.startsAtEpochMs != pendingAcknowledgeFlowBaselineEpochMs)
        ) {
            seenStartsAtEpochMs = appointment.startsAtEpochMs
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
        }
    }
    val permitirEncaixe by rememberPermitirEncaixe()
    // ID de idempotência do BookingStore.reschedule preservado em rotação/retry para o mesmo alvo.
    val operationId = rememberSaveable(appointment.id, targetDateText, selectedTimeText) {
        UUID.randomUUID().toString()
    }

    val targetDate = maxOf(today, parseIsoDateOrDefault(targetDateText, initialTargetDate))
    val selectedLocalTime = parseIsoTimeOrNull(selectedTimeText)

    val client = remember(data.clients, appointment.clientId) {
        data.clients.find { it.id == appointment.clientId }
    }
    val professional = remember(data.professionals, appointment.professionalId) {
        data.professionals.find { it.id == appointment.professionalId }
    }
    val service = remember(data.services, appointment.serviceId) {
        data.services.find { it.id == appointment.serviceId }
    }

    val clientName = safeDisplayName(client?.name, DEFAULT_CLIENT_NAME)
    val professionalName = safeDisplayName(professional?.name, DEFAULT_PROFESSIONAL_NAME)
    val serviceName = safeDisplayName(service?.name, DEFAULT_SERVICE_NAME)
    val clientPhone = formatPhone(client?.phone.orEmpty())
    val isConfirmed = appointment.status == STATUS_CONFIRMED
    val canReschedule = remember(appointment, data.services, data.professionals, data.clients) {
        canRescheduleAppointment(appointment, data.services, data.professionals, data.clients)
    }

    val availableSlots = remember(
        appointment,
        targetDate,
        nowEpochMs,
        zone,
        data.workingHours,
        data.timeBlocks,
        data.appointments,
        data.services,
        data.professionals,
        data.clients,
    ) {
        rescheduleFreeSlots(
            appointment = appointment,
            targetDate = targetDate,
            nowEpochMs = nowEpochMs,
            zone = zone,
            workingHours = data.workingHours,
            blocks = data.timeBlocks,
            appointments = data.appointments,
            services = data.services,
            professionals = data.professionals,
            clients = data.clients,
        )
    }

    val originalDurationMs = appointment.endsAtEpochMs - appointment.startsAtEpochMs
    val selectedEncaixeValid = remember(
        canReschedule,
        permitirEncaixe,
        selectedLocalTime,
        targetDate,
        appointment,
        originalDurationMs,
        nowEpochMs,
        zone,
        data.workingHours,
        data.timeBlocks,
        data.appointments,
    ) {
        if (!canReschedule || !permitirEncaixe || selectedLocalTime == null) {
            false
        } else {
            val candidateEpochMs = unambiguousEpochMs(targetDate, selectedLocalTime, zone)
            candidateEpochMs != null &&
                candidateEpochMs != appointment.startsAtEpochMs &&
                encaixeValido(
                    date = targetDate,
                    start = selectedLocalTime,
                    durationMs = originalDurationMs,
                    nowEpochMs = nowEpochMs,
                    zone = zone,
                    workingHours = data.workingHours,
                    blocks = data.timeBlocks,
                    appointments = data.appointments,
                    professionalId = appointment.professionalId,
                    excludeAppointmentId = appointment.id,
                ) == EncaixeResultado.Ok
        }
    }
    val readySlot = selectedLocalTime?.takeIf { it in availableSlots || selectedEncaixeValid }
    val selectedEncaixe = if (slotsDataLoaded) readySlot?.takeIf { it !in availableSlots } else null

    // A lista de escolha esconde provisórios do robô com conversa (como a aba Clientes); o cliente atual do agendamento segue visível pelo `data.clients` acima.
    // Só monta a lista quando o passo de troca está aberto ou há um cliente aguardando confirmação (ex.: após rotação).
    val needChangeClientCandidates = sheetStep == RemarcarSheetStep.CHANGE_CLIENT || pendingNewClientId != null
    val changeClientCandidates = remember(needChangeClientCandidates, data.clients, data.messagingBindings) {
        if (needChangeClientCandidates) {
            candidatosDeCliente(data.clients, data.messagingBindings)
        } else {
            emptyList()
        }
    }
    val pendingNewClient = remember(changeClientCandidates, pendingNewClientId) {
        pendingNewClientId?.let { id -> changeClientCandidates.find { it.id == id } }
    }

    LaunchedEffect(
        availableSlots,
        selectedEncaixeValid,
        permitirEncaixe,
        canReschedule,
        isConfirmed,
        sheetStep,
        storeZoneLoaded,
        effectiveAppointmentsLoaded,
        rescheduleEligibilityLoaded,
        slotsDataLoaded,
        host.busy,
    ) {
        if (slotsDataLoaded && !host.busy && selectedLocalTime != null && readySlot == null) {
            selectedTimeText = ""
        }
        if (!permitirEncaixe || (rescheduleEligibilityLoaded && !canReschedule)) {
            encaixeError = null
            showTimePicker = false
        }
        if (effectiveAppointmentsLoaded && !isConfirmed) {
            sheetStepName = RemarcarSheetStep.SUMMARY.name
            resetRescheduleSelection()
            changeClientError = null
            cancelError = null
            pendingNewClientId = null
            clientSearch = ""
            confirmCancel = false
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
            pendingDbAcknowledge = false
            savingRescheduleStartEpochMs = null
            savingChangeClientId = null
        } else if (rescheduleEligibilityLoaded && isConfirmed && !canReschedule && sheetStep == RemarcarSheetStep.RESCHEDULE) {
            sheetStepName = RemarcarSheetStep.SUMMARY.name
            resetRescheduleSelection()
            savingRescheduleStartEpochMs = null
        }
    }

    // Falhou depois do giro: o erro aparece nesta folha, e não no aviso geral atrás dela. Já cancelado, com aviso
    // terminal (agendamento cancelado ou apagado) ou com navegação de aviso pendente, a folha não consome o aviso do host.
    fun claimFailureForSheet(): String? {
        if (!isConfirmed || pendingNotificationNavigationNow) return null
        var dismissedForTerminal = false
        val message = currentExecutionState?.claimFailure { candidate ->
            if (isTerminalAppointmentNotice(candidate)) {
                dismissedForTerminal = true
                false
            } else {
                true
            }
        }
        if (dismissedForTerminal) {
            onDismiss()
            return null
        }
        if (message == APPOINTMENT_TIME_CHANGED_MESSAGE) {
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
            pendingDbAcknowledge = true
        }
        return message
    }
    LaunchedEffect(host.busy, savingRescheduleStartEpochMs, savingRescheduleFailureSeq, executionFailureSeq) {
        if (savingRescheduleStartEpochMs == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingRescheduleFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingRescheduleFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingRescheduleFailureSeq) {
            savingRescheduleStartEpochMs = null
            claimFailureForSheet()?.let { rescheduleError = it }
        }
    }
    LaunchedEffect(host.busy, savingCancel, savingCancelFailureSeq, executionFailureSeq) {
        if (!savingCancel || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingCancelFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingCancelFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingCancelFailureSeq) {
            savingCancel = false
            claimFailureForSheet()?.let { cancelError = it }
        }
    }
    LaunchedEffect(host.busy, savingChangeClientId, savingChangeClientFailureSeq, executionFailureSeq) {
        if (savingChangeClientId == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingChangeClientFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingChangeClientFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingChangeClientFailureSeq) {
            savingChangeClientId = null
            claimFailureForSheet()?.let { changeClientError = it }
        }
    }

    LaunchedEffect(effectiveAppointmentsLoaded, host.busy, savingRescheduleStartEpochMs, appointment.startsAtEpochMs, appointment.status) {
        val targetStart = savingRescheduleStartEpochMs ?: return@LaunchedEffect
        if (!effectiveAppointmentsLoaded || host.busy) return@LaunchedEffect
        if (appointment.status == STATUS_CONFIRMED && appointment.startsAtEpochMs == targetStart) {
            savingRescheduleStartEpochMs = null
            rescheduleError = null
            onDismiss()
        }
    }
    LaunchedEffect(effectiveAppointmentsLoaded, host.busy, savingCancel, isConfirmed) {
        if (!effectiveAppointmentsLoaded || host.busy || !savingCancel) return@LaunchedEffect
        if (!isConfirmed) {
            savingCancel = false
            cancelError = null
            onDismiss()
        }
    }
    LaunchedEffect(effectiveAppointmentsLoaded, host.busy, savingChangeClientId, appointment.clientId, isConfirmed) {
        val targetId = savingChangeClientId ?: return@LaunchedEffect
        if (!effectiveAppointmentsLoaded || host.busy) return@LaunchedEffect
        if (isConfirmed && appointment.clientId == targetId) {
            savingChangeClientId = null
            changeClientError = null
            onDismiss()
        }
    }

    LaunchedEffect(changeClientsLoaded, changeClientCandidates, pendingNewClientId, pendingNewClient) {
        if (!changeClientsLoaded) return@LaunchedEffect
        if (!shouldShowClientSearch(changeClientCandidates.size) && clientSearch.isNotEmpty()) {
            clientSearch = ""
        }
        if (pendingNewClientId != null && pendingNewClient == null) {
            pendingNewClientId = null
        }
    }

    val dayChips = remember(targetDate, today) { buildBookingDayStrip(targetDate, today) }
    val busyNow by rememberUpdatedState(host.busy)
    fun isBusyNow(): Boolean = busyNow ||
        currentExecutionState?.busy == true ||
        currentExecutionState?.inFlight?.get() == true
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target ->
            target != SheetValue.Hidden || canDismissRemarcarSheet(isBusyNow())
        },
    )
    val fechamento = rememberFechamentoDaFolha(
        sheetState = sheetState,
        podeFechar = canDismissRemarcarSheet(host.busy || currentExecutionState?.busy == true),
        onFechar = { dispatchRemarcarSheetDismiss(isBusyNow(), onDismiss) },
        podeFecharAoVivo = { canDismissRemarcarSheet(isBusyNow()) },
    )

    val backFromRescheduleToSummary = {
        if (!isBusyNow()) {
            seenStartsAtEpochMs = appointment.startsAtEpochMs
            rescheduleAnchorEpochMs = appointment.startsAtEpochMs
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
            pendingDbAcknowledge = false
            sheetStepName = RemarcarSheetStep.SUMMARY.name
            resetRescheduleSelection()
            savingRescheduleStartEpochMs = null
        }
    }
    val backFromChangeClientToSummary = {
        if (!isBusyNow()) {
            seenStartsAtEpochMs = appointment.startsAtEpochMs
            rescheduleAnchorEpochMs = appointment.startsAtEpochMs
            pendingAcknowledgedStartEpochMs = null
            pendingAcknowledgeFlowBaselineEpochMs = null
            pendingDbAcknowledge = false
            sheetStepName = RemarcarSheetStep.SUMMARY.name
            clientSearch = ""
            changeClientError = null
            pendingNewClientId = null
            savingChangeClientId = null
        }
    }

    ModalBottomSheet(
        onDismissRequest = fechamento.aoDispensar,
        modifier = Modifier.topoLivreDaFolha(),
        sheetState = sheetState,
        properties = FolhaSemVoltarProprio,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        dragHandle = { BottomSheetDefaults.DragHandle(color = AgendaDragHandleColor) },
    ) {
        VoltarDaFolha(
            fechamento,
            passoAnterior = when (sheetStep) {
                RemarcarSheetStep.SUMMARY -> null
                RemarcarSheetStep.RESCHEDULE -> backFromRescheduleToSummary
                RemarcarSheetStep.CHANGE_CLIENT -> backFromChangeClientToSummary
            },
        )
        when (sheetStep) {
            RemarcarSheetStep.SUMMARY -> {
            // Passo 1: folha curta com resumo, "Remarcar horário", "Trocar cliente" e "Cancelar agendamento".
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .ladosLivres()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isConfirmed) MaterialTheme.colorScheme.primaryContainer else AgendaCancelledCardColor,
                ) {
                    Text(
                        text = if (isConfirmed) "Confirmado" else "Cancelado",
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                        color = if (isConfirmed) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val density = LocalDensity.current
                        val measurer = rememberTextMeasurer()
                        val baseStyle = MaterialTheme.typography.headlineSmall
                        val availablePx = constraints.maxWidth
                        val clientNameStyle = remember(clientName, baseStyle, availablePx, density, measurer) {
                            estiloSemPartirPalavra(clientName, baseStyle, availablePx, measurer)
                        }
                        Text(
                            text = clientName,
                            style = clientNameStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    val detailLine = buildString {
                        append(serviceName)
                        append(" · ")
                        append(professionalName)
                        if (service != null || appointment.priceFrozen || appointment.priceCents > 0L) {
                            append(" · ")
                            append(formatPriceBrl(effectivePriceCents(appointment, service)))
                        }
                    }
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.CalendarMonth,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = if (storeZoneLoaded) {
                                "${formatFriendlyDate(originalStartZoned.toLocalDate(), today)} · ${originalStartZoned.toLocalTime().format(TIME_FORMATTER)} às ${formatEndTimeLabel(originalEndZoned.toLocalTime(), endsAtNextDayMidnight)}"
                            } else {
                                "Carregando…"
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = if (!storeZoneLoaded) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                        )
                    }
                    if (clientPhone.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Phone,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = clientPhone,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                if (isConfirmed) {
                    if (!rescheduleEligibilityLoaded) {
                        Text(
                            text = "Carregando…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (!canReschedule) {
                        val serviceActive = service?.active == true
                        val professionalActive = professional?.active == true
                        val clientExists = client != null
                        val blockedReason = when {
                            !clientExists && (!serviceActive || !professionalActive) ->
                                "Serviço, profissional ou cliente indisponível — não é possível remarcar."
                            !clientExists ->
                                "Cliente não encontrado — não é possível remarcar."
                            else ->
                                "Serviço ou profissional inativo — não é possível remarcar."
                        }
                        Text(
                            text = blockedReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(Modifier.height(4.dp))

                    Button(
                        onClick = {
                            if (isBusyNow() || !rescheduleEligibilityLoaded || !canReschedule) {
                                return@Button
                            }
                            seenStartsAtEpochMs = appointment.startsAtEpochMs
                            rescheduleAnchorEpochMs = appointment.startsAtEpochMs
                            pendingAcknowledgedStartEpochMs = null
                            pendingAcknowledgeFlowBaselineEpochMs = null
                            pendingDbAcknowledge = false
                            resetRescheduleSelection()
                            cancelError = null
                            savingCancel = false
                            savingRescheduleStartEpochMs = null
                            sheetStepName = RemarcarSheetStep.RESCHEDULE.name
                        },
                        enabled = !host.busy &&
                            currentExecutionState?.busy != true &&
                            rescheduleEligibilityLoaded &&
                            canReschedule,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            text = "Remarcar horário",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            if (isBusyNow()) return@OutlinedButton
                            seenStartsAtEpochMs = appointment.startsAtEpochMs
                            pendingAcknowledgedStartEpochMs = null
                            pendingAcknowledgeFlowBaselineEpochMs = null
                            pendingDbAcknowledge = false
                            cancelError = null
                            savingCancel = false
                            savingChangeClientId = null
                            sheetStepName = RemarcarSheetStep.CHANGE_CLIENT.name
                            clientSearch = ""
                            changeClientError = null
                            pendingNewClientId = null
                        },
                        enabled = !host.busy && currentExecutionState?.busy != true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (!host.busy && currentExecutionState?.busy != true) {
                                MaterialTheme.colorScheme.outline
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        Text(
                            text = "Trocar cliente",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }

                    cancelError?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                        )
                    }

                    TextButton(
                        onClick = {
                            if (isBusyNow()) return@TextButton
                            cancelError = null
                            confirmCancel = true
                        },
                        enabled = !host.busy && currentExecutionState?.busy != true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(
                            text = "Cancelar agendamento",
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    TextButton(
                        onClick = { dispatchRemarcarSheetDismiss(isBusyNow(), onDismiss) },
                        enabled = canDismissRemarcarSheet(
                            host.busy || currentExecutionState?.busy == true,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text("Fechar", maxLines = 1, softWrap = false)
                    }
                }
            }
            }
            RemarcarSheetStep.RESCHEDULE -> {
            // Passo 2: escolha de novo dia e horário livre (ou encaixe) + "Confirmar novo horário".
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .ladosLivres()
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = backFromRescheduleToSummary,
                        enabled = !host.busy && currentExecutionState?.busy != true,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                            contentDescription = "Voltar",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        text = "Remarcar",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "$clientName · $serviceName · $professionalName",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (storeZoneLoaded) {
                            "Marcado para ${formatFriendlyDate(originalStartZoned.toLocalDate(), today)} às ${originalStartZoned.toLocalTime().format(TIME_FORMATTER)}"
                        } else {
                            "Carregando…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = if (!storeZoneLoaded) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                    )
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgendaSectionLabel("Novo dia", modifier = Modifier.padding(horizontal = 24.dp))
                    BookingDaySelectorRow(
                        days = dayChips,
                        enabled = !host.busy &&
                            currentExecutionState?.busy != true &&
                            canMutateAppointment,
                        contentPadding = PaddingValues(horizontal = 24.dp),
                        onSelectDate = { picked ->
                            if (isBusyNow() || !canMutateAppointment) return@BookingDaySelectorRow
                            userSelectedTargetDate = picked != today
                            userClearedInitialTargetDate = true
                            targetDateText = picked.toString()
                            selectedTimeText = ""
                            encaixeError = null
                            rescheduleError = null
                            savingRescheduleStartEpochMs = null
                        },
                        onOpenDatePicker = {
                            if (!isBusyNow() && canMutateAppointment) showDatePicker = true
                        },
                    )
                }

                Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AgendaSectionLabel("Novo horário")
                    if (!slotsDataLoaded) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = "Carregando…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(16.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    } else {
                        TimeSlotGrid(
                            slots = availableSlots,
                            selectedTime = selectedLocalTime,
                            enabled = !host.busy && currentExecutionState?.busy != true,
                            onSelectTime = { slot ->
                                if (isBusyNow() || !slotsDataLoaded) return@TimeSlotGrid
                                selectedTimeText = slot.format(TIME_FORMATTER)
                                encaixeError = null
                                rescheduleError = null
                                savingRescheduleStartEpochMs = null
                            },
                            emptyMessage = "Sem horários livres neste dia. Escolha outra data.",
                            hideEmptyState = selectedEncaixe != null,
                        )
                    }
                    if (permitirEncaixe) {
                        EncaixeSlotControls(
                            selectedEncaixe = selectedEncaixe,
                            errorMessage = encaixeError,
                            enabled = !host.busy &&
                                currentExecutionState?.busy != true &&
                                slotsDataLoaded,
                            onOpenTimePicker = {
                                if (!isBusyNow() && slotsDataLoaded) showTimePicker = true
                            },
                        )
                    }
                }

                rescheduleError?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        // Lido em voz alta pelo TalkBack, como a faixa fazia antes.
                        modifier = Modifier
                            .padding(horizontal = 24.dp)
                            .semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }

                Button(
                    onClick = {
                        if (isBusyNow() || !slotsDataLoaded || !canReschedule) return@Button
                        val slot = readySlot ?: return@Button
                        val date = targetDate
                        val opId = operationId
                        val apptId = appointment.id
                        val expectedStart = seenStartsAtEpochMs
                        val durationMs = originalDurationMs
                        val targetStart = unambiguousEpochMs(date, slot, zone)
                        rescheduleError = null
                        savingRescheduleFailureSeq = executionState?.failureSeq ?: 0
                        savingRescheduleStartEpochMs = targetStart
                        host.execute {
                            val newStart = targetStart
                            val currentNow = agendaNowEpochMs()
                            if (newStart == null) {
                                val errorMessage = encaixeMensagemErro(EncaixeResultado.ForaDoExpediente).orEmpty()
                                val showInHost = try {
                                    withContext(Dispatchers.Main) {
                                        if (savingRescheduleStartEpochMs == targetStart) savingRescheduleStartEpochMs = null
                                        if (pendingNotificationNavigationNow) {
                                            true
                                        } else {
                                            nowEpochMs = currentNow
                                            selectedTimeText = ""
                                            rescheduleError = errorMessage
                                            false
                                        }
                                    }
                                } catch (_: CancellationException) {
                                    true
                                }
                                if (showInHost) throw FeedbackNotice(errorMessage) else ""
                            } else if (newStart <= currentNow) {
                                val showInHost = try {
                                    withContext(Dispatchers.Main) {
                                        if (savingRescheduleStartEpochMs == targetStart) savingRescheduleStartEpochMs = null
                                        if (pendingNotificationNavigationNow) {
                                            true
                                        } else {
                                            nowEpochMs = currentNow
                                            selectedTimeText = ""
                                            rescheduleError = PAST_SLOT_ERROR_MESSAGE
                                            false
                                        }
                                    }
                                } catch (_: CancellationException) {
                                    true
                                }
                                if (showInHost) throw FeedbackNotice(PAST_SLOT_ERROR_MESSAGE) else ""
                            } else {
                                var rescheduleFailure: Exception? = null
                                val outcome = try {
                                    // Sobrevive ao giro enquanto grava; na folha recriada, savingRescheduleStartEpochMs fecha quando chegar.
                                    finishDespiteRotation {
                                        val res = BookingStore(db).rescheduleWithResult(
                                            id = apptId,
                                            start = newStart,
                                            end = newStart + durationMs,
                                            operationId = opId,
                                            expectedStartsAtEpochMs = expectedStart,
                                        )
                                        if (res.success || (res.currentStatus == STATUS_CONFIRMED && res.currentStartsAtEpochMs == newStart)) {
                                            executionState?.markCommitted()
                                        }
                                        res
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    rescheduleFailure = error
                                    null
                                }
                                val failure = rescheduleFailure
                                if (failure != null) {
                                    val message = if (failure is FeedbackNotice) failure.message.orEmpty() else feedbackErrorMessage(failure)
                                    val showInHost = try {
                                        withContext(Dispatchers.Main) {
                                            if (savingRescheduleStartEpochMs == targetStart) savingRescheduleStartEpochMs = null
                                            if (pendingNotificationNavigationNow) {
                                                true
                                            } else {
                                                rescheduleError = message
                                                false
                                            }
                                        }
                                    } catch (_: CancellationException) {
                                        true
                                    }
                                    if (showInHost) throw failure else ""
                                } else {
                                    val res = outcome!!
                                    val currentStatus = res.currentStatus
                                    val currentStart = res.currentStartsAtEpochMs
                                    if (res.success) {
                                        updateScreenAfterSave {
                                            savingRescheduleStartEpochMs = null
                                            rescheduleError = null
                                            onDismiss()
                                        }
                                        formatRescheduleSuccessMessage(res.cancelledPendingReminder)
                                    } else if (currentStatus == STATUS_CONFIRMED && currentStart == newStart) {
                                        // O robô remarcou para este mesmo horário um instante antes do toque: o que o dono queria já está valendo.
                                        updateScreenAfterSave {
                                            savingRescheduleStartEpochMs = null
                                            rescheduleError = null
                                            onDismiss()
                                        }
                                        formatRescheduleSuccessMessage(false)
                                    } else if (currentStatus == STATUS_CONFIRMED && currentStart != null && currentStart != expectedStart) {
                                        val showInHost = try {
                                            withContext(Dispatchers.Main) {
                                                if (savingRescheduleStartEpochMs == targetStart) savingRescheduleStartEpochMs = null
                                                if (pendingNotificationNavigationNow) {
                                                    true
                                                } else {
                                                    acknowledgeTimeChangeNotice(currentStart)
                                                    rescheduleError = APPOINTMENT_TIME_CHANGED_MESSAGE
                                                    false
                                                }
                                            }
                                        } catch (_: CancellationException) {
                                            true
                                        }
                                        if (showInHost) throw FeedbackNotice(APPOINTMENT_TIME_CHANGED_MESSAGE) else ""
                                    } else if (currentStatus != STATUS_CONFIRMED) {
                                        try {
                                            withContext(Dispatchers.Main) {
                                                savingRescheduleStartEpochMs = null
                                                rescheduleError = null
                                                onDismiss()
                                            }
                                        } catch (_: CancellationException) {
                                            // Tela descartada pelo giro: ainda entrega o aviso ao host e solta savingRescheduleStartEpochMs.
                                        }
                                        throw FeedbackNotice(RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE)
                                    } else {
                                        val unavailableMessage = "Horário indisponível; agendamento original preservado."
                                        val showInHost = try {
                                            withContext(Dispatchers.Main) {
                                                if (savingRescheduleStartEpochMs == targetStart) savingRescheduleStartEpochMs = null
                                                if (pendingNotificationNavigationNow) {
                                                    true
                                                } else {
                                                    rescheduleError = unavailableMessage
                                                    false
                                                }
                                            }
                                        } catch (_: CancellationException) {
                                            true
                                        }
                                        if (showInHost) throw FeedbackNotice(unavailableMessage) else ""
                                    }
                                }
                            }
                        }
                    },
                    enabled = !host.busy &&
                        currentExecutionState?.busy != true &&
                        slotsDataLoaded &&
                        canReschedule &&
                        readySlot != null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(
                        text = "Confirmar novo horário",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            }
            RemarcarSheetStep.CHANGE_CLIENT -> {
                TrocarClienteStep(
                    clients = changeClientCandidates,
                    currentClientId = appointment.clientId,
                    currentClientName = clientName,
                    serviceName = serviceName,
                    professionalName = professionalName,
                    searchQuery = clientSearch,
                    errorMessage = changeClientError,
                    enabled = !host.busy && currentExecutionState?.busy != true,
                    onSearchChange = {
                        if (isBusyNow() || !canConfirmChangeClient) return@TrocarClienteStep
                        clientSearch = it
                        changeClientError = null
                        savingChangeClientId = null
                    },
                    onSelectClient = { picked ->
                        if (isBusyNow() || !canConfirmChangeClient) return@TrocarClienteStep
                        changeClientError = null
                        savingChangeClientId = null
                        pendingNewClientId = picked.id
                    },
                    onBack = backFromChangeClientToSummary,
                    clientsLoaded = canConfirmChangeClient,
                )
            }
        }
    }

    if (showDatePicker && isConfirmed && canReschedule && canMutateAppointment) {
        AgendaDatePickerDialog(
            initialDate = targetDate,
            minDate = today,
            today = today,
            onDismiss = { showDatePicker = false },
            onSelect = { picked ->
                if (isBusyNow() || !canMutateAppointment) return@AgendaDatePickerDialog
                userSelectedTargetDate = picked != today
                userClearedInitialTargetDate = true
                targetDateText = picked.toString()
                selectedTimeText = ""
                encaixeError = null
                rescheduleError = null
                savingRescheduleStartEpochMs = null
                showDatePicker = false
            },
        )
    }

    if (showTimePicker && permitirEncaixe && canReschedule && slotsDataLoaded) {
        val initialTime = remember(targetDate, appointment.professionalId, selectedLocalTime, availableSlots, data.workingHours) {
            defaultEncaixePickerTime(
                selectedTime = selectedLocalTime,
                availableSlots = availableSlots,
                date = targetDate,
                workingHours = data.workingHours,
                professionalId = appointment.professionalId,
            )
        }
        AgendaTimePickerDialog(
            initialTime = initialTime,
            onDismiss = { showTimePicker = false },
            onSelect = { picked ->
                if (isBusyNow() || !slotsDataLoaded) return@AgendaTimePickerDialog
                showTimePicker = false
                rescheduleError = null
                val currentNow = agendaNowEpochMs()
                nowEpochMs = currentNow
                val candidateEpochMs = unambiguousEpochMs(targetDate, picked, zone)
                if (candidateEpochMs == null) {
                    encaixeError = encaixeMensagemErro(EncaixeResultado.ForaDoExpediente)
                } else if (candidateEpochMs == appointment.startsAtEpochMs) {
                    encaixeError = "Este já é o horário atual."
                } else {
                    val resultado = encaixeValido(
                        date = targetDate,
                        start = picked,
                        durationMs = originalDurationMs,
                        nowEpochMs = currentNow,
                        zone = zone,
                        workingHours = data.workingHours,
                        blocks = data.timeBlocks,
                        appointments = data.appointments,
                        professionalId = appointment.professionalId,
                        excludeAppointmentId = appointment.id,
                    )
                    if (resultado == EncaixeResultado.Ok) {
                        selectedTimeText = picked.format(TIME_FORMATTER)
                        encaixeError = null
                        savingRescheduleStartEpochMs = null
                    } else {
                        encaixeError = encaixeMensagemErro(resultado)
                    }
                }
            },
        )
    }

    if (confirmCancel && isConfirmed) {
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) confirmCancel = false },
            title = { AgendaDialogTitleText("Cancelar este agendamento?") },
            text = {
                if (!canMutateAppointment) {
                    Text(
                        text = "Carregando…",
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else {
                    Text(
                        text = "O horário será liberado na agenda.",
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !host.busy &&
                        currentExecutionState?.busy != true &&
                        canMutateAppointment,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = confirmCancelClick@{
                        if (isBusyNow() || !canMutateAppointment) return@confirmCancelClick
                        val apptId = appointment.id
                        val expectedStart = seenStartsAtEpochMs
                        confirmCancel = false
                        cancelError = null
                        savingCancelFailureSeq = executionState?.failureSeq ?: 0
                        savingCancel = true
                        host.execute {
                            var cancelFailure: Exception? = null
                            val outcome = try {
                                // Sobrevive ao giro enquanto cancela; na folha recriada, savingCancel fecha quando chegar.
                                finishDespiteRotation {
                                    val res = BookingStore(db).cancelWithResult(
                                        id = apptId,
                                        expectedStartsAtEpochMs = expectedStart,
                                    )
                                    if (res == CancelResult.Cancelled) {
                                        executionState?.markCommitted()
                                    }
                                    res
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                cancelFailure = error
                                null
                            }
                            val failure = cancelFailure
                            if (failure != null) {
                                val message = feedbackErrorMessage(failure)
                                val showInHost = try {
                                    withContext(Dispatchers.Main) {
                                        savingCancel = false
                                        if (pendingNotificationNavigationNow) {
                                            true
                                        } else {
                                            cancelError = message
                                            false
                                        }
                                    }
                                } catch (_: CancellationException) {
                                    true
                                }
                                if (showInHost) throw failure else ""
                            } else {
                                when (val res = outcome!!) {
                                    CancelResult.Cancelled -> {
                                        updateScreenAfterSave {
                                            savingCancel = false
                                            cancelError = null
                                            onDismiss()
                                        }
                                        "Agendamento cancelado."
                                    }
                                    is CancelResult.TimeChanged -> {
                                        val showInHost = try {
                                            withContext(Dispatchers.Main) {
                                                savingCancel = false
                                                if (pendingNotificationNavigationNow) {
                                                    true
                                                } else {
                                                    acknowledgeTimeChangeNotice(res.currentStartsAtEpochMs)
                                                    cancelError = APPOINTMENT_TIME_CHANGED_MESSAGE
                                                    false
                                                }
                                            }
                                        } catch (_: CancellationException) {
                                            true
                                        }
                                        if (showInHost) throw FeedbackNotice(APPOINTMENT_TIME_CHANGED_MESSAGE) else ""
                                    }
                                    CancelResult.NotFoundOrNotConfirmed -> {
                                        try {
                                            withContext(Dispatchers.Main) {
                                                savingCancel = false
                                                cancelError = null
                                                onDismiss()
                                            }
                                        } catch (_: CancellationException) {
                                            // Tela descartada pelo giro: ainda entrega o aviso ao host e solta savingCancel.
                                        }
                                        throw FeedbackNotice(CANCEL_NOT_FOUND_MESSAGE)
                                    }
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { AgendaDialogButtonText("Confirmar cancelamento") }
            },
            dismissButton = {
                TextButton(
                    enabled = !host.busy && currentExecutionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (isBusyNow()) return@TextButton
                        confirmCancel = false
                        savingCancel = false
                    },
                ) { AgendaDialogButtonText("Voltar") }
            },
        )
    }

    pendingNewClient?.takeIf { isConfirmed }?.let { targetClient ->
        val targetName = safeDisplayName(targetClient.name, DEFAULT_CLIENT_NAME)
        TrocarClienteConfirmDialog(
            startsAtEpochMs = seenStartsAtEpochMs,
            zone = zone,
            currentClientName = clientName,
            newClientName = targetName,
            enabled = !host.busy && currentExecutionState?.busy != true,
            onDismiss = { if (!isBusyNow()) pendingNewClientId = null },
            nowEpochMs = nowEpochMs,
            confirmEnabled = !host.busy &&
                currentExecutionState?.busy != true &&
                canConfirmChangeClient,
            dataLoaded = canConfirmChangeClient,
            onConfirm = confirmChangeClient@{
                if (isBusyNow() || !canConfirmChangeClient) return@confirmChangeClient
                val apptId = appointment.id
                val targetId = targetClient.id
                val currentName = clientName
                val expectedStart = seenStartsAtEpochMs
                pendingNewClientId = null
                changeClientError = null
                savingChangeClientFailureSeq = executionState?.failureSeq ?: 0
                savingChangeClientId = targetId
                host.execute {
                    var changeFailure: Exception? = null
                    val outcome = try {
                        // Sobrevive ao giro enquanto grava; na folha recriada, savingChangeClientId fecha quando chegar.
                        finishDespiteRotation {
                            val res = BookingStore(db).changeClient(
                                appointmentId = apptId,
                                newClientId = targetId,
                                expectedStartsAtEpochMs = expectedStart,
                            )
                            val stillConfirmed = if (!res.changed && !res.appointmentTimeChanged) {
                                try {
                                    db.dao().appointment(apptId)?.status == STATUS_CONFIRMED
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    true
                                }
                            } else {
                                true
                            }
                            if (res.changed) executionState?.markCommitted()
                            res to stillConfirmed
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        changeFailure = error
                        null
                    }
                    val failure = changeFailure
                    if (failure != null) {
                        val message = feedbackErrorMessage(failure)
                        val showInHost = try {
                            withContext(Dispatchers.Main) {
                                if (savingChangeClientId == targetId) savingChangeClientId = null
                                if (pendingNotificationNavigationNow) {
                                    true
                                } else {
                                    changeClientError = message
                                    false
                                }
                            }
                        } catch (_: CancellationException) {
                            true
                        }
                        if (showInHost) throw failure else ""
                    } else {
                        val (result, stillConfirmed) = outcome!!
                        if (result.changed) {
                            updateScreenAfterSave {
                                savingChangeClientId = null
                                changeClientError = null
                                onDismiss()
                            }
                            formatChangeClientSuccessMessage(
                                newClientName = targetName,
                                previousClientName = currentName,
                                cancelledPendingReminder = result.cancelledPendingReminder,
                            )
                        } else if (result.appointmentTimeChanged) {
                            val showInHost = try {
                                withContext(Dispatchers.Main) {
                                    if (savingChangeClientId == targetId) savingChangeClientId = null
                                    if (pendingNotificationNavigationNow) {
                                        true
                                    } else {
                                        acknowledgeTimeChangeNotice(result.currentStartsAtEpochMs)
                                        changeClientError = APPOINTMENT_TIME_CHANGED_MESSAGE
                                        false
                                    }
                                }
                            } catch (_: CancellationException) {
                                true
                            }
                            if (showInHost) throw FeedbackNotice(APPOINTMENT_TIME_CHANGED_MESSAGE) else ""
                        } else {
                            val failureMessage = formatChangeClientFailureMessage(currentName)
                            if (stillConfirmed) {
                                val showInHost = try {
                                    withContext(Dispatchers.Main) {
                                        if (savingChangeClientId == targetId) savingChangeClientId = null
                                        if (pendingNotificationNavigationNow) {
                                            true
                                        } else {
                                            changeClientError = failureMessage
                                            false
                                        }
                                    }
                                } catch (_: CancellationException) {
                                    true
                                }
                                if (showInHost) throw FeedbackNotice(failureMessage) else ""
                            } else {
                                try {
                                    withContext(Dispatchers.Main) {
                                        savingChangeClientId = null
                                        changeClientError = null
                                        onDismiss()
                                    }
                                } catch (_: CancellationException) {
                                    // Tela descartada pelo giro: ainda entrega o aviso ao host e solta savingChangeClientId.
                                }
                                throw FeedbackNotice(failureMessage)
                            }
                        }
                    }
                }
            },
        )
    }
}
