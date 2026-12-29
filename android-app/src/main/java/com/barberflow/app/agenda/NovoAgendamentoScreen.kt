package com.barberflow.app.agenda

import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalPendingNotificationNavigation
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.barbearia.IndexedClientSearch
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatDuplicatePhoneWarning
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.stripControlAndInvisibleMarks
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.eligibleProfessionals
import com.barberflow.app.data.eligibleServicesForProfessional
import com.barberflow.app.domain.performs
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.limitCatalogName
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.DicaDaBusca
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.LocalFeedbackBottomReserve
import com.barberflow.app.ui.feedbackErrorMessage
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import com.barberflow.app.ui.updateScreenAfterSave
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

private const val INITIAL_VISIBLE_CLIENTS = 6
private val CLIENT_PICKER_MAX_HEIGHT = 360.dp
private const val CLOCK_REFRESH_MS = 30_000L

internal data class CatalogSelectionUpdate(
    val selectedId: String,
    val suppressAutoSelect: Boolean,
    val cleared: Boolean,
)

/**
 * Reconcilia a escolha atual com a lista visível após o catálogo carregar:
 * - se o item já escolhido saiu da lista (desativado/desvinculado), limpa para `""` sem trocar
 *   silenciosamente para outro item mesmo quando só resta 1 opção, e suprime auto-seleção até nova escolha;
 * - se não havia escolha (e a auto-seleção não foi suprimida) e há exatamente 1 opção, seleciona-a.
 */
internal fun reconcileCatalogSelection(
    currentId: String,
    visibleIds: List<String>,
    suppressAutoSelect: Boolean,
): CatalogSelectionUpdate = when {
    currentId.isNotEmpty() && currentId !in visibleIds ->
        CatalogSelectionUpdate(selectedId = "", suppressAutoSelect = true, cleared = true)
    currentId.isEmpty() && !suppressAutoSelect && visibleIds.size == 1 ->
        CatalogSelectionUpdate(selectedId = visibleIds.first(), suppressAutoSelect = false, cleared = false)
    else ->
        CatalogSelectionUpdate(selectedId = currentId, suppressAutoSelect = suppressAutoSelect, cleared = false)
}

internal fun shouldReconcileBookingHours(
    selectedProfessionalId: String?,
    workingHoursLoaded: Boolean,
    awaitingPrefillHours: Boolean,
): Boolean = selectedProfessionalId != null && workingHoursLoaded && !awaitingPrefillHours

internal suspend fun manualReserveFailureMessage(
    db: AppDatabase,
    professionalId: String,
    serviceId: String,
): String {
    val dao = db.dao()
    val missingServiceLink = dao.professional(professionalId)?.active == true &&
        dao.service(serviceId)?.active == true &&
        !performs(professionalId, serviceId, dao.professionalServicesForProfessional(professionalId))
    return if (missingServiceLink) {
        "Esse profissional não faz esse serviço. Escolha outro."
    } else {
        "Horário indisponível. Confira expediente e conflitos."
    }
}

/**
 * Novo agendamento (tela 03 do desenho aprovado): escolhas por toque de cliente (com busca e
 * cadastro rápido), serviço, profissional, dia (faixa + DatePicker) e horário livre (`freeSlots`).
 * Assinatura congelada. [args] pré-preenche o que o toque de origem já sabia.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun NovoAgendamentoScreen(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    args: Destination.NovoAgendamento,
    onBack: () -> Unit,
) {
    val zone = data.zone
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    fun isBusyNow(): Boolean = busyNow || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true
    val storeZoneLoaded = LocalStoreZoneLoaded.current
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

    var clientId by rememberSaveable { mutableStateOf("") }
    var clientSearch by rememberSaveable { mutableStateOf("") }
    var showAllClients by rememberSaveable { mutableStateOf(false) }
    var showNewClientDialog by rememberSaveable { mutableStateOf(false) }
    var newClientName by rememberSaveable { mutableStateOf("") }
    var newClientPhone by rememberSaveable { mutableStateOf("") }
    var newClientPhoneError by rememberSaveable { mutableStateOf(false) }
    var newClientSaveError by rememberSaveable { mutableStateOf<String?>(null) }
    var duplicateNewClientId by rememberSaveable { mutableStateOf<String?>(null) }
    // ID do cliente novo mantido entre rotação e repetição de toque; só renova ao salvar ou fechar o diálogo.
    var pendingNewClientId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var savingNewClientId by rememberSaveable { mutableStateOf<String?>(null) }
    var savingNewClientFailureSeq by rememberSaveable { mutableIntStateOf(0) }

    var professionalId by rememberSaveable { mutableStateOf(args.professionalId.orEmpty()) }
    var filterByProfessional by rememberSaveable { mutableStateOf(args.professionalId?.isNotBlank() == true) }
    var serviceId by rememberSaveable { mutableStateOf("") }
    val initialDate = initialBookingDate(args.date, today)
    var userSelectedDate by rememberSaveable { mutableStateOf(false) }
    var userClearedInitialDate by rememberSaveable { mutableStateOf(false) }
    var selectedDateText by rememberSaveable { mutableStateOf(initialDate.toString()) }
    var selectedTimeText by rememberSaveable {
        mutableStateOf(parseIsoTimeOrNull(args.time)?.format(TIME_FORMATTER).orEmpty())
    }
    var showDatePicker by rememberSaveable { mutableStateOf(false) }
    var showTimePicker by rememberSaveable { mutableStateOf(false) }
    var encaixeError by rememberSaveable { mutableStateOf<String?>(null) }
    var reserveError by rememberSaveable { mutableStateOf<String?>(null) }
    // ID idempotente do novo agendamento: preserva em rotação/segundo toque e muda ao trocar a escolha ou concluir.
    var pendingAppointmentId by rememberSaveable(
        clientId,
        serviceId,
        professionalId,
        selectedDateText,
        selectedTimeText,
    ) {
        mutableStateOf(UUID.randomUUID().toString())
    }
    // Agendamento que esta tela mandou gravar: se girar no meio, fecha a tela quando ele chegar do banco.
    var savingAppointmentId by rememberSaveable { mutableStateOf<String?>(null) }
    var savingAppointmentFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(zone, today, initialDate, storeZoneLoaded, host.busy, savingAppointmentId) {
        // Sem fuso salvo ainda (ou durante gravação), o fallback de São Paulo não pode descartar o dia nem o marcador.
        if (!storeZoneLoaded || host.busy) return@LaunchedEffect
        val currentSelected = parseIsoDateOrDefault(selectedDateText, initialDate)
        val fellBehindToday = currentSelected.isBefore(today)
        // Se o dia escolhido já passou no fuso da barbearia (ex.: app morto antes de gravar e reaberto no dia seguinte),
        // acerta a data e limpa a hora mesmo com marcador; mantém o marcador para fechar se o banco ainda trouxer o registro.
        if (savingAppointmentId != null && !fellBehindToday) return@LaunchedEffect
        val expected = when {
            fellBehindToday -> {
                userSelectedDate = false
                userClearedInitialDate = true
                today
            }
            !userSelectedDate -> if (userClearedInitialDate) today else initialDate
            else -> currentSelected
        }
        val expectedText = expected.toString()
        if (selectedDateText != expectedText) {
            selectedDateText = expectedText
            if (fellBehindToday) {
                selectedTimeText = ""
                encaixeError = null
                reserveError = null
            }
        }
    }
    val permitirEncaixe by rememberPermitirEncaixe()

    val activeProfessionals = remember(data.professionals) { data.professionals.filter { it.active } }
    val activeServices = remember(data.services) { data.services.filter { it.active } }
    val catalogLoaded = data.servicesLoaded && data.professionalsLoaded && data.professionalServicesLoaded
    val selectedActiveProfessional = remember(activeProfessionals, professionalId) {
        if (professionalId.isEmpty()) null else activeProfessionals.find { it.id == professionalId }
    }
    // Filtro nos dois sentidos sem beco sem saída: quando há seleção ativa de profissional (vinda da
    // Agenda ou de toque na tela), os serviços ficam restritos ao que essa pessoa faz e "Com quem"
    // mantém toda a equipe ativa (tocar em quem não faz o serviço atual limpa o serviço; tocar de novo
    // na pessoa já fixada desmarca). Quando a escolha parte do serviço, "Com quem" filtra por quem faz.
    val filterServicesByProfessional = filterByProfessional && selectedActiveProfessional != null
    val visibleServices = remember(
        activeServices,
        filterServicesByProfessional,
        selectedActiveProfessional?.id,
        data.professionalServices,
    ) {
        if (filterServicesByProfessional && selectedActiveProfessional != null) {
            eligibleServicesForProfessional(activeServices, selectedActiveProfessional.id, data.professionalServices)
        } else {
            activeServices
        }
    }
    val selectedService = remember(visibleServices, serviceId) {
        if (serviceId.isEmpty()) null else visibleServices.find { it.id == serviceId }
    }
    val eligibleProfessionalsForService = remember(
        activeProfessionals,
        selectedService,
        data.professionalServices,
    ) {
        if (selectedService != null) {
            eligibleProfessionals(activeProfessionals, selectedService.id, data.professionalServices)
        } else {
            activeProfessionals
        }
    }
    val visibleProfessionals = if (filterServicesByProfessional) {
        activeProfessionals
    } else {
        eligibleProfessionalsForService
    }

    var suppressServiceAutoSelect by rememberSaveable { mutableStateOf(false) }
    var suppressProfessionalAutoSelect by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(catalogLoaded, visibleServices, serviceId, suppressServiceAutoSelect) {
        if (catalogLoaded) {
            val update = reconcileCatalogSelection(
                currentId = serviceId,
                visibleIds = visibleServices.map { it.id },
                suppressAutoSelect = suppressServiceAutoSelect,
            )
            if (update.selectedId != serviceId) serviceId = update.selectedId
            if (update.suppressAutoSelect != suppressServiceAutoSelect) {
                suppressServiceAutoSelect = update.suppressAutoSelect
            }
            if (update.cleared) {
                selectedTimeText = ""
            }
        }
    }

    LaunchedEffect(
        catalogLoaded,
        visibleProfessionals,
        selectedService?.id,
        professionalId,
        filterServicesByProfessional,
        suppressProfessionalAutoSelect,
    ) {
        if (catalogLoaded) {
            val update = reconcileCatalogSelection(
                currentId = professionalId,
                visibleIds = visibleProfessionals.map { it.id },
                suppressAutoSelect = suppressProfessionalAutoSelect,
            )
            if (update.selectedId != professionalId) professionalId = update.selectedId
            if (update.suppressAutoSelect != suppressProfessionalAutoSelect) {
                suppressProfessionalAutoSelect = update.suppressAutoSelect
            }
            if (update.cleared) {
                filterByProfessional = false
                selectedTimeText = ""
            }
        }
    }

    val selectedClient = remember(data.clients, clientId) {
        if (clientId.isEmpty()) null else data.clients.find { it.id == clientId }
    }
    val selectedProfessional = remember(visibleProfessionals, professionalId) {
        if (professionalId.isEmpty()) null else visibleProfessionals.find { it.id == professionalId }
    }
    val selectedProfessionalPerformsService = remember(
        selectedProfessional?.id,
        selectedService?.id,
        data.professionalServices,
    ) {
        selectedProfessional != null &&
            selectedService != null &&
            performs(selectedProfessional.id, selectedService.id, data.professionalServices)
    }
    val selectedDate = maxOf(today, parseIsoDateOrDefault(selectedDateText, initialDate))
    val selectedLocalTime = parseIsoTimeOrNull(selectedTimeText)
    val slotsDataLoaded = data.workingHoursLoaded && data.timeBlocksLoaded && data.appointmentsLoaded
    val slotsReady = slotsDataLoaded && storeZoneLoaded

    val availableSlots = remember(
        selectedDate,
        selectedService,
        selectedProfessional,
        nowEpochMs,
        zone,
        data.workingHours,
        data.timeBlocks,
        data.appointments,
        data.professionalServices,
    ) {
        bookingFreeSlots(
            date = selectedDate,
            service = selectedService,
            professional = selectedProfessional,
            nowEpochMs = nowEpochMs,
            zone = zone,
            workingHours = data.workingHours,
            blocks = data.timeBlocks,
            appointments = data.appointments,
            professionalServices = data.professionalServices,
        )
    }

    val selectedEncaixeValid = remember(
        permitirEncaixe,
        selectedDate,
        selectedLocalTime,
        selectedService,
        selectedProfessional,
        selectedProfessionalPerformsService,
        nowEpochMs,
        zone,
        data.workingHours,
        data.timeBlocks,
        data.appointments,
    ) {
        if (!permitirEncaixe || selectedLocalTime == null || selectedService == null ||
            !selectedService.active || selectedService.durationMinutes <= 0 ||
            selectedProfessional == null || !selectedProfessional.active ||
            !selectedProfessionalPerformsService
        ) {
            false
        } else {
            encaixeValido(
                date = selectedDate,
                start = selectedLocalTime,
                durationMs = selectedService.durationMinutes * 60_000L,
                nowEpochMs = nowEpochMs,
                zone = zone,
                workingHours = data.workingHours,
                blocks = data.timeBlocks,
                appointments = data.appointments,
                professionalId = selectedProfessional.id,
            ) == EncaixeResultado.Ok
        }
    }
    val readySlot = selectedLocalTime?.takeIf { slotsReady && (it in availableSlots || selectedEncaixeValid) }
    val selectedEncaixe = readySlot?.takeIf { it !in availableSlots }

    val initialPrefilledTime = remember(args.time) { parseIsoTimeOrNull(args.time)?.format(TIME_FORMATTER).orEmpty() }
    val selectedProfessionalHasHours = remember(selectedProfessional?.id, data.workingHours) {
        selectedProfessional != null && data.workingHours.any { it.professionalId == selectedProfessional.id }
    }
    // Preserva o horário trazido pelo toque inicial (args.time + args.professionalId) enquanto o expediente
    // ainda não carregou pela primeira vez; quando workingHoursLoaded vira true (mesmo sem nenhuma jornada
    // para esse profissional), desliga awaitingPrefillHours para que selectedTimeText seja limpo se inválido.
    var awaitingPrefillHours by rememberSaveable {
        mutableStateOf(initialPrefilledTime.isNotEmpty() && !args.professionalId.isNullOrBlank())
    }
    LaunchedEffect(
        catalogLoaded,
        data.workingHoursLoaded,
        selectedProfessional?.id,
        selectedProfessionalHasHours,
        selectedTimeText,
    ) {
        if (!awaitingPrefillHours) return@LaunchedEffect
        val differentProfessional = catalogLoaded && selectedProfessional?.id != args.professionalId
        val hoursResolved = data.workingHoursLoaded && selectedProfessional != null
        if (selectedProfessionalHasHours || hoursResolved || selectedTimeText != initialPrefilledTime || differentProfessional) {
            awaitingPrefillHours = false
        }
    }
    val hoursLoaded = shouldReconcileBookingHours(
        selectedProfessionalId = selectedProfessional?.id,
        workingHoursLoaded = data.workingHoursLoaded,
        awaitingPrefillHours = awaitingPrefillHours,
    )
    LaunchedEffect(
        catalogLoaded,
        selectedService?.id,
        selectedProfessional?.id,
        selectedDate,
        availableSlots,
        selectedEncaixeValid,
        selectedProfessionalHasHours,
        hoursLoaded,
        permitirEncaixe,
        slotsDataLoaded,
        storeZoneLoaded,
        host.busy,
    ) {
        if (slotsDataLoaded && storeZoneLoaded && !host.busy && catalogLoaded && hoursLoaded && selectedLocalTime != null) {
            if (!selectedProfessionalHasHours || (selectedService != null && readySlot == null)) {
                selectedTimeText = ""
            }
        }
        if (!permitirEncaixe) {
            encaixeError = null
            showTimePicker = false
        } else if (catalogLoaded && (selectedService == null || selectedProfessional == null)) {
            showTimePicker = false
        }
    }

    LaunchedEffect(host.busy, savingAppointmentId, savingAppointmentFailureSeq, executionFailureSeq) {
        if (savingAppointmentId == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingAppointmentFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingAppointmentFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingAppointmentFailureSeq) {
            savingAppointmentId = null
        }
    }
    LaunchedEffect(host.busy, savingNewClientId, savingNewClientFailureSeq, executionFailureSeq) {
        if (savingNewClientId == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingNewClientFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingNewClientFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingNewClientFailureSeq) {
            savingNewClientId = null
            // O aviso geral ficaria atrás do diálogo aberto, exceto quando uma notificação pendente vai sair da tela.
            if (showNewClientDialog && !pendingNotificationNavigationNow) {
                executionState?.claimFailure()?.let { newClientSaveError = it }
            }
        }
    }

    LaunchedEffect(data.appointmentsLoaded, host.busy, savingAppointmentId, data.appointments) {
        val pendingId = savingAppointmentId ?: return@LaunchedEffect
        if (!data.appointmentsLoaded || host.busy) return@LaunchedEffect
        if (data.appointments.any { it.id == pendingId }) {
            savingAppointmentId = null
            pendingAppointmentId = UUID.randomUUID().toString()
            reserveError = null
            onBack()
        }
    }
    LaunchedEffect(data.clientsLoaded, showNewClientDialog, host.busy, savingNewClientId, data.clients) {
        val pendingId = savingNewClientId ?: return@LaunchedEffect
        if (!data.clientsLoaded || !showNewClientDialog || host.busy) return@LaunchedEffect
        if (data.clients.any { it.id == pendingId }) {
            savingNewClientId = null
            pendingNewClientId = UUID.randomUUID().toString()
            clientId = pendingId
            clientSearch = ""
            reserveError = null
            savingAppointmentId = null
            showNewClientDialog = false
            newClientName = ""
            newClientPhone = ""
            newClientPhoneError = false
            newClientSaveError = null
            duplicateNewClientId = null
        }
    }

    val dayChips = remember(selectedDate, today) { buildBookingDayStrip(selectedDate, today) }
    // A lista de escolha esconde provisórios do robô com conversa (como a aba Clientes); a checagem de telefone repetido olha data.clients inteiro (incluindo provisórios).
    val selectableClients = remember(data.clients, data.messagingBindings) {
        candidatosDeCliente(data.clients, data.messagingBindings)
    }
    val clientSearchIndex = remember(selectableClients) {
        IndexedClientSearch.from(selectableClients)
    }
    val filteredClients = remember(clientSearchIndex, clientSearch) {
        clientSearchIndex.filter(clientSearch)
    }

    val density = LocalDensity.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val imeInsets = WindowInsets.ime
    // Com teclado aberto, tela baixa ou letra grande em tela compacta o rodapé entra no scroll; derivedStateOf evita recompor a cada quadro da animação.
    val imeOpen by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    val scrollFooter = screenHeightDp < 480 ||
        (density.fontScale >= 1.5f && screenHeightDp <= 640) ||
        imeOpen
    val reservaDoPe = LocalFeedbackBottomReserve.current
    var footerHeightPx by remember { mutableIntStateOf(0) }
    // Com rodapé fixo, desconta 8.dp porque o host já soma 16.dp em bottom: o banner fica 8.dp acima do topo.
    val reservaAgora = if (!scrollFooter && footerHeightPx > 0) {
        (with(density) { footerHeightPx.toDp() } - 8.dp).coerceAtLeast(0.dp)
    } else {
        0.dp
    }
    SideEffect { reservaDoPe?.value = reservaAgora }
    DisposableEffect(reservaDoPe) { onDispose { reservaDoPe?.value = 0.dp } }
    val confirmFooter: @Composable () -> Unit = {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = if (scrollFooter) Modifier else Modifier.onSizeChanged { footerHeightPx = it.height },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (imeOpen) Modifier else Modifier.navigationBarsPadding())
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val faltando = listOfNotNull(
                        "o cliente".takeIf { selectedClient == null },
                        "o serviço".takeIf { selectedService == null },
                        "o profissional".takeIf { selectedProfessional == null },
                        "o horário".takeIf { readySlot == null },
                    )
                    // Com o botão cinza, a tela diz o que falta em vez de deixar a pessoa procurar.
                    val oQueFalta = when (faltando.size) {
                        0 -> null
                        4 -> "Escolha cliente, serviço, profissional e horário"
                        1 -> "Falta escolher ${faltando.single()}"
                        else -> "Falta escolher ${faltando.dropLast(1).joinToString(", ")} e ${faltando.last()}"
                    }
                    val temResumo = selectedService != null && readySlot != null
                    val summaryText = if (selectedService != null && readySlot != null) {
                        formatBookingSummaryLine(
                            date = selectedDate,
                            today = today,
                            startTime = readySlot,
                            durationMinutes = selectedService.durationMinutes,
                            priceCents = selectedService.priceCents,
                            zone = zone,
                        )
                    } else {
                        oQueFalta.orEmpty()
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (temResumo) FontWeight.Medium else FontWeight.Normal,
                        color = if (temResumo) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (temResumo && oQueFalta != null) {
                        Text(
                            text = oQueFalta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    reserveError?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            // Lido em voz alta pelo TalkBack, como a faixa fazia antes.
                            modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
                        )
                    }
                    val canSave = !host.busy &&
                        currentExecutionState?.busy != true &&
                        slotsReady &&
                        selectedClient != null &&
                        selectedProfessional != null &&
                        selectedService != null &&
                        selectedProfessionalPerformsService &&
                        readySlot != null
                    Button(
                        onClick = {
                            if (isBusyNow() || !slotsReady) return@Button
                            val client = selectedClient ?: return@Button
                            val professional = selectedProfessional ?: return@Button
                            val service = selectedService ?: return@Button
                            val slot = readySlot ?: return@Button
                            val date = selectedDate
                            val apptId = pendingAppointmentId
                            reserveError = null
                            savingAppointmentFailureSeq = executionState?.failureSeq ?: 0
                            savingAppointmentId = apptId
                            host.execute {
                                val startEpochMs = unambiguousEpochMs(date, slot, zone)
                                val currentNow = agendaNowEpochMs()
                                if (startEpochMs == null) {
                                    val errorMessage = encaixeMensagemErro(EncaixeResultado.ForaDoExpediente).orEmpty()
                                    val showInHost = try {
                                        withContext(Dispatchers.Main) {
                                            if (savingAppointmentId == apptId) savingAppointmentId = null
                                            if (pendingNotificationNavigationNow) {
                                                true
                                            } else {
                                                nowEpochMs = currentNow
                                                selectedTimeText = ""
                                                reserveError = errorMessage
                                                false
                                            }
                                        }
                                    } catch (_: CancellationException) {
                                        true
                                    }
                                    if (showInHost) throw FeedbackNotice(errorMessage) else ""
                                } else if (startEpochMs <= currentNow) {
                                    val showInHost = try {
                                        withContext(Dispatchers.Main) {
                                            if (savingAppointmentId == apptId) savingAppointmentId = null
                                            if (pendingNotificationNavigationNow) {
                                                true
                                            } else {
                                                nowEpochMs = currentNow
                                                selectedTimeText = ""
                                                reserveError = PAST_SLOT_ERROR_MESSAGE
                                                false
                                            }
                                        }
                                    } catch (_: CancellationException) {
                                        true
                                    }
                                    if (showInHost) throw FeedbackNotice(PAST_SLOT_ERROR_MESSAGE) else ""
                                } else {
                                    val saved = try {
                                        // Sobrevive ao giro enquanto grava; na tela recriada, savingAppointmentId fecha a tela quando chegar.
                                        finishDespiteRotation {
                                            BookingStore(db).reserve(
                                                AppointmentEntity(
                                                    id = apptId,
                                                    clientId = client.id,
                                                    professionalId = professional.id,
                                                    serviceId = service.id,
                                                    startsAtEpochMs = startEpochMs,
                                                    endsAtEpochMs = startEpochMs + service.durationMinutes * 60_000L,
                                                    status = STATUS_CONFIRMED,
                                                    priceCents = service.priceCents,
                                                ),
                                            ).also { ok ->
                                                if (ok) executionState?.markCommitted()
                                            }
                                        }
                                    } catch (error: Exception) {
                                        if (error !is CancellationException) {
                                            try {
                                                withContext(Dispatchers.Main) {
                                                    if (savingAppointmentId == apptId) savingAppointmentId = null
                                                }
                                            } catch (_: CancellationException) {
                                                // Tela descartada pelo giro: segue relançando o erro original para o host.
                                            }
                                        }
                                        throw error
                                    }
                                    if (saved) {
                                        updateScreenAfterSave {
                                            savingAppointmentId = null
                                            pendingAppointmentId = UUID.randomUUID().toString()
                                            reserveError = null
                                            onBack()
                                        }
                                        "Agendamento salvo."
                                    } else {
                                        // O motivo tem de chegar mesmo se a tela girar entre a recusa e esta leitura.
                                        val unavailableMessage = finishDespiteRotation {
                                            manualReserveFailureMessage(db, professional.id, service.id)
                                        }
                                        val showInHost = try {
                                            withContext(Dispatchers.Main) {
                                                if (savingAppointmentId == apptId) savingAppointmentId = null
                                                if (pendingNotificationNavigationNow) {
                                                    true
                                                } else {
                                                    reserveError = unavailableMessage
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
                        },
                        enabled = canSave,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .semantics { oQueFalta?.let { stateDescription = it } },
                        shape = MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            text = "Confirmar agendamento",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { if (!isBusyNow()) onBack() },
                enabled = !host.busy && currentExecutionState?.busy != true,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Fechar",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = "Novo agendamento",
                // Em 320 dp com letra 2x, "agendamento" em 20sp não cabe ao lado do Fechar e partiria no meio.
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = if (density.fontScale > 1.5f && LocalConfiguration.current.screenWidthDp < 360) 18.sp else 20.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = if (scrollFooter) 0.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // --- Cliente ---
            Column(
                modifier = Modifier.padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgendaSectionLabel("Cliente")
                if (selectedClient != null) {
                    SelectedClientCard(
                        client = selectedClient,
                        enabled = !host.busy && currentExecutionState?.busy != true,
                        onChangeClient = {
                            if (isBusyNow()) return@SelectedClientCard
                            clientId = ""
                            clientSearch = ""
                            reserveError = null
                            savingAppointmentId = null
                        },
                    )
                } else {
                    ClientPickerSection(
                        totalClients = selectableClients.size,
                        filteredClients = filteredClients,
                        clientsLoaded = data.clientsLoaded,
                        searchQuery = clientSearch,
                        showAll = showAllClients,
                        enabled = !host.busy && currentExecutionState?.busy != true,
                        onSearchChange = { if (!isBusyNow()) clientSearch = it },
                        onToggleShowAll = { if (!isBusyNow()) showAllClients = true },
                        onSelectClient = { picked ->
                            if (isBusyNow()) return@ClientPickerSection
                            clientId = picked.id
                            clientSearch = ""
                            reserveError = null
                            savingAppointmentId = null
                        },
                        onRequestNewClient = {
                            if (isBusyNow() || !data.clientsLoaded) return@ClientPickerSection
                            val (prefilledName, prefilledPhone) = prefillNewClientFromSearch(clientSearch)
                            newClientName = prefilledName
                            newClientPhone = prefilledPhone
                            newClientPhoneError = false
                            newClientSaveError = null
                            duplicateNewClientId = null
                            savingNewClientId = null
                            pendingNewClientId = UUID.randomUUID().toString()
                            showNewClientDialog = true
                        },
                    )
                }
            }

            // --- Serviço ---
            Column(
                modifier = Modifier.padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgendaSectionLabel("Serviço")
                if (!data.servicesLoaded || (filterServicesByProfessional && !data.professionalServicesLoaded)) {
                    EmptySelectionHint("Carregando…", liveRegion = LiveRegionMode.Polite)
                } else if (activeServices.isEmpty()) {
                    EmptySelectionHint("Nenhum serviço ativo cadastrado. Cadastre em Salão.")
                } else if (visibleServices.isEmpty()) {
                    EmptySelectionHint("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        visibleServices.forEach { service ->
                            SelectableChip(
                                label = "${service.name} · ${service.durationMinutes} min · ${formatPriceBrl(service.priceCents)}",
                                selected = service.id == serviceId,
                                enabled = !host.busy && currentExecutionState?.busy != true,
                                maxLines = Int.MAX_VALUE,
                                onClick = {
                                    if (isBusyNow() || !data.servicesLoaded) return@SelectableChip
                                    suppressServiceAutoSelect = false
                                    suppressProfessionalAutoSelect = false
                                    serviceId = service.id
                                    encaixeError = null
                                    reserveError = null
                                    savingAppointmentId = null
                                    if (!data.professionalsLoaded || !data.professionalServicesLoaded) return@SelectableChip
                                    val nextEligible = eligibleProfessionals(
                                        activeProfessionals,
                                        service.id,
                                        data.professionalServices,
                                    )
                                    val nextProfessional = when {
                                        selectedProfessional != null && nextEligible.any { it.id == selectedProfessional.id } ->
                                            selectedProfessional
                                        nextEligible.size == 1 -> nextEligible.first()
                                        else -> null
                                    }
                                    val professionalChanged = nextProfessional?.id != professionalId
                                    professionalId = nextProfessional?.id.orEmpty()
                                    if (professionalChanged) {
                                        filterByProfessional = false
                                    }
                                    if (nextProfessional == null) {
                                        selectedTimeText = ""
                                    } else if (selectedLocalTime != null) {
                                        if (professionalChanged) {
                                            selectedTimeText = ""
                                        } else if (slotsReady) {
                                            val nextSlots = bookingFreeSlots(
                                                date = selectedDate,
                                                service = service,
                                                professional = nextProfessional,
                                                nowEpochMs = nowEpochMs,
                                                zone = zone,
                                                workingHours = data.workingHours,
                                                blocks = data.timeBlocks,
                                                appointments = data.appointments,
                                                professionalServices = data.professionalServices,
                                            )
                                            if (reconcileSelectedBookingTime(
                                                    currentSelected = selectedLocalTime,
                                                    availableSlots = nextSlots,
                                                    permitirEncaixe = permitirEncaixe,
                                                    date = selectedDate,
                                                    service = service,
                                                    professional = nextProfessional,
                                                    nowEpochMs = nowEpochMs,
                                                    zone = zone,
                                                    workingHours = data.workingHours,
                                                    blocks = data.timeBlocks,
                                                    appointments = data.appointments,
                                                    professionalServices = data.professionalServices,
                                                ) == null
                                            ) {
                                                selectedTimeText = ""
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // --- Com quem ---
            Column(
                modifier = Modifier.padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgendaSectionLabel("Com quem")
                if (!data.professionalsLoaded || (!filterServicesByProfessional && selectedService != null && !data.professionalServicesLoaded)) {
                    EmptySelectionHint("Carregando…", liveRegion = LiveRegionMode.Polite)
                } else if (activeProfessionals.isEmpty()) {
                    EmptySelectionHint("Nenhum profissional ativo cadastrado. Cadastre em Salão.")
                } else if (!filterServicesByProfessional && selectedService != null && eligibleProfessionalsForService.isEmpty()) {
                    EmptySelectionHint("Ninguém da equipe faz este serviço. Ajuste em Salão › Serviços.")
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        visibleProfessionals.forEach { professional ->
                            SelectableChip(
                                label = professional.name,
                                maxLines = Int.MAX_VALUE,
                                selected = professional.id == professionalId,
                                enabled = !host.busy && currentExecutionState?.busy != true,
                                onClick = {
                                    if (isBusyNow() || !data.professionalsLoaded) return@SelectableChip
                                    encaixeError = null
                                    reserveError = null
                                    savingAppointmentId = null
                                    if (professional.id == professionalId && filterByProfessional && activeProfessionals.size > 1) {
                                        suppressProfessionalAutoSelect = false
                                        professionalId = ""
                                        filterByProfessional = false
                                        serviceId = ""
                                        selectedTimeText = ""
                                    } else {
                                        suppressProfessionalAutoSelect = false
                                        professionalId = professional.id
                                        filterByProfessional = true
                                        if (!data.servicesLoaded || !data.professionalServicesLoaded) return@SelectableChip
                                        if (selectedService != null && !performs(professional.id, selectedService.id, data.professionalServices)) {
                                            serviceId = ""
                                            selectedTimeText = ""
                                        } else if (slotsReady && selectedService != null && selectedLocalTime != null) {
                                            val nextSlots = bookingFreeSlots(
                                                date = selectedDate,
                                                service = selectedService,
                                                professional = professional,
                                                nowEpochMs = nowEpochMs,
                                                zone = zone,
                                                workingHours = data.workingHours,
                                                blocks = data.timeBlocks,
                                                appointments = data.appointments,
                                                professionalServices = data.professionalServices,
                                            )
                                            if (reconcileSelectedBookingTime(
                                                    currentSelected = selectedLocalTime,
                                                    availableSlots = nextSlots,
                                                    permitirEncaixe = permitirEncaixe,
                                                    date = selectedDate,
                                                    service = selectedService,
                                                    professional = professional,
                                                    nowEpochMs = nowEpochMs,
                                                    zone = zone,
                                                    workingHours = data.workingHours,
                                                    blocks = data.timeBlocks,
                                                    appointments = data.appointments,
                                                    professionalServices = data.professionalServices,
                                                ) == null
                                            ) {
                                                selectedTimeText = ""
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // --- Quando (dia + horários livres) ---
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AgendaSectionLabel("Quando", modifier = Modifier.padding(horizontal = 24.dp))
                if (!storeZoneLoaded) {
                    Box(modifier = Modifier.padding(horizontal = 24.dp)) {
                        EmptySelectionHint("Carregando…", liveRegion = LiveRegionMode.Polite)
                    }
                } else {
                    BookingDaySelectorRow(
                        days = dayChips,
                        enabled = !host.busy &&
                            currentExecutionState?.busy != true &&
                            storeZoneLoaded,
                        contentPadding = PaddingValues(horizontal = 24.dp),
                        onSelectDate = { picked ->
                            if (isBusyNow() || !storeZoneLoaded) return@BookingDaySelectorRow
                            userSelectedDate = picked != today
                            userClearedInitialDate = true
                            selectedDateText = picked.toString()
                            encaixeError = null
                            reserveError = null
                            savingAppointmentId = null
                            if (slotsReady && selectedService != null && selectedProfessional != null && selectedLocalTime != null) {
                                val nextSlots = bookingFreeSlots(
                                    date = picked,
                                    service = selectedService,
                                    professional = selectedProfessional,
                                    nowEpochMs = nowEpochMs,
                                    zone = zone,
                                    workingHours = data.workingHours,
                                    blocks = data.timeBlocks,
                                    appointments = data.appointments,
                                    professionalServices = data.professionalServices,
                                )
                                if (reconcileSelectedBookingTime(
                                        currentSelected = selectedLocalTime,
                                        availableSlots = nextSlots,
                                        permitirEncaixe = permitirEncaixe,
                                        date = picked,
                                        service = selectedService,
                                        professional = selectedProfessional,
                                        nowEpochMs = nowEpochMs,
                                        zone = zone,
                                        workingHours = data.workingHours,
                                        blocks = data.timeBlocks,
                                        appointments = data.appointments,
                                        professionalServices = data.professionalServices,
                                    ) == null
                                ) {
                                    selectedTimeText = ""
                                }
                            }
                        },
                        onOpenDatePicker = { if (!isBusyNow() && storeZoneLoaded) showDatePicker = true },
                    )
                }

                Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (selectedProfessional != null && selectedService != null) {
                        val allowFullProfessionalName = density.fontScale > 1f
                        Text(
                            text = "Horários livres de ${safeDisplayName(selectedProfessional.name, DEFAULT_PROFESSIONAL_NAME)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (allowFullProfessionalName) Int.MAX_VALUE else 2,
                            overflow = if (allowFullProfessionalName) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        if (!slotsReady) {
                            EmptySelectionHint("Carregando…", liveRegion = LiveRegionMode.Polite)
                        } else {
                            TimeSlotGrid(
                                slots = availableSlots,
                                selectedTime = selectedLocalTime,
                                enabled = !host.busy && currentExecutionState?.busy != true,
                                onSelectTime = { slot ->
                                    if (isBusyNow()) return@TimeSlotGrid
                                    selectedTimeText = slot.format(TIME_FORMATTER)
                                    encaixeError = null
                                    reserveError = null
                                    savingAppointmentId = null
                                },
                                emptyMessage = "Sem horários livres neste dia. Escolha outra data ou outro profissional.",
                                hideEmptyState = selectedEncaixe != null,
                            )
                        }
                        if (permitirEncaixe) {
                            EncaixeSlotControls(
                                selectedEncaixe = selectedEncaixe,
                                errorMessage = encaixeError,
                                enabled = !host.busy &&
                                    currentExecutionState?.busy != true &&
                                    slotsReady,
                                onOpenTimePicker = { if (!isBusyNow() && slotsReady) showTimePicker = true },
                            )
                        }
                    } else {
                        EmptySelectionHint("Escolha o serviço e o profissional para ver os horários livres.")
                    }
                }
            }

            if (scrollFooter) {
                confirmFooter()
            } else {
                Spacer(Modifier.height(8.dp))
            }
        }

        if (!scrollFooter) {
            confirmFooter()
        }
    }

    if (showDatePicker && storeZoneLoaded) {
        AgendaDatePickerDialog(
            initialDate = selectedDate,
            minDate = today,
            today = today,
            onDismiss = { showDatePicker = false },
            onSelect = { picked ->
                if (isBusyNow() || !storeZoneLoaded) return@AgendaDatePickerDialog
                userSelectedDate = picked != today
                userClearedInitialDate = true
                selectedDateText = picked.toString()
                showDatePicker = false
                encaixeError = null
                reserveError = null
                savingAppointmentId = null
                if (slotsReady && selectedService != null && selectedProfessional != null && selectedLocalTime != null) {
                    val nextSlots = bookingFreeSlots(
                        date = picked,
                        service = selectedService,
                        professional = selectedProfessional,
                        nowEpochMs = nowEpochMs,
                        zone = zone,
                        workingHours = data.workingHours,
                        blocks = data.timeBlocks,
                        appointments = data.appointments,
                        professionalServices = data.professionalServices,
                    )
                    if (reconcileSelectedBookingTime(
                            currentSelected = selectedLocalTime,
                            availableSlots = nextSlots,
                            permitirEncaixe = permitirEncaixe,
                            date = picked,
                            service = selectedService,
                            professional = selectedProfessional,
                            nowEpochMs = nowEpochMs,
                            zone = zone,
                            workingHours = data.workingHours,
                            blocks = data.timeBlocks,
                            appointments = data.appointments,
                            professionalServices = data.professionalServices,
                        ) == null
                    ) {
                        selectedTimeText = ""
                    }
                }
            },
            confirmEnabled = !host.busy && currentExecutionState?.busy != true,
        )
    }

    if (showTimePicker && permitirEncaixe && slotsReady && selectedProfessional != null && selectedService != null &&
        selectedProfessionalPerformsService
    ) {
        val initialTime = remember(selectedDate, selectedProfessional.id, selectedLocalTime, availableSlots, data.workingHours) {
            defaultEncaixePickerTime(
                selectedTime = selectedLocalTime,
                availableSlots = availableSlots,
                date = selectedDate,
                workingHours = data.workingHours,
                professionalId = selectedProfessional.id,
            )
        }
        AgendaTimePickerDialog(
            initialTime = initialTime,
            onDismiss = { showTimePicker = false },
            onSelect = { picked ->
                if (isBusyNow()) return@AgendaTimePickerDialog
                showTimePicker = false
                reserveError = null
                val currentNow = agendaNowEpochMs()
                nowEpochMs = currentNow
                val resultado = if (unambiguousEpochMs(selectedDate, picked, zone) == null) {
                    EncaixeResultado.ForaDoExpediente
                } else {
                    encaixeValido(
                        date = selectedDate,
                        start = picked,
                        durationMs = selectedService.durationMinutes * 60_000L,
                        nowEpochMs = currentNow,
                        zone = zone,
                        workingHours = data.workingHours,
                        blocks = data.timeBlocks,
                        appointments = data.appointments,
                        professionalId = selectedProfessional.id,
                    )
                }
                if (resultado == EncaixeResultado.Ok) {
                    selectedTimeText = picked.format(TIME_FORMATTER)
                    encaixeError = null
                    savingAppointmentId = null
                } else {
                    encaixeError = encaixeMensagemErro(resultado)
                }
            },
            confirmEnabled = !host.busy && currentExecutionState?.busy != true,
        )
    }

    if (showNewClientDialog) {
        val duplicateNewClient = remember(data.clients, duplicateNewClientId) {
            duplicateNewClientId?.let { id -> data.clients.find { it.id == id } }
        }
        fun saveNewClient() {
            if (isBusyNow() || !data.clientsLoaded) return
            val trimmedName = limitCatalogName(newClientName).trim()
            val trimmedPhone = limitClientPhone(newClientPhone).trim()
            newClientSaveError = null
            if (!hasCatalogNameText(trimmedName)) return
            if (!isValidClientPhone(trimmedPhone)) {
                newClientPhoneError = true
                return
            }
            newClientPhoneError = false
            val createdId = pendingNewClientId
            savingNewClientFailureSeq = executionState?.failureSeq ?: 0
            savingNewClientId = createdId
            host.execute {
                val saveFailure = try {
                    require(hasCatalogNameText(trimmedName))
                    // Sobrevive ao giro enquanto grava; na tela recriada, savingNewClientId fecha o diálogo e seleciona o cliente.
                    finishDespiteRotation {
                        db.dao().saveClient(ClientEntity(createdId, trimmedName, trimmedPhone))
                        executionState?.markCommitted()
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error
                }
                if (saveFailure != null) {
                    val message = if (saveFailure is FeedbackNotice) saveFailure.message.orEmpty() else feedbackErrorMessage(saveFailure)
                    val showInHost = try {
                        withContext(Dispatchers.Main) {
                            if (savingNewClientId == createdId) savingNewClientId = null
                            if (pendingNotificationNavigationNow) {
                                true
                            } else {
                                newClientSaveError = message
                                false
                            }
                        }
                    } catch (_: CancellationException) {
                        true
                    }
                    if (showInHost) throw saveFailure else ""
                } else {
                    updateScreenAfterSave {
                        savingNewClientId = null
                        pendingNewClientId = UUID.randomUUID().toString()
                        clientId = createdId
                        clientSearch = ""
                        reserveError = null
                        savingAppointmentId = null
                        showNewClientDialog = false
                        newClientName = ""
                        newClientPhone = ""
                        newClientPhoneError = false
                        newClientSaveError = null
                        duplicateNewClientId = null
                    }
                    "Cliente salvo."
                }
            }
        }
        val telaBaixa = screenHeightDp < 480
        BasicAlertDialog(
            onDismissRequest = {
                if (!isBusyNow()) {
                    showNewClientDialog = false
                    newClientPhoneError = false
                    newClientSaveError = null
                    duplicateNewClientId = null
                    savingNewClientId = null
                    pendingNewClientId = UUID.randomUUID().toString()
                }
            },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            // A janela tem o tamanho do conteúdo: com isto o Android a põe inteira acima do teclado.
            val janela = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect {
                @Suppress("DEPRECATION")
                janela?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            // Sem .imePadding(): com decorFitsSystemWindows padrão + ADJUST_RESIZE, o sistema já sobe a janela e ele dobraria (ver AgendaTimePickerDialog).
            Surface(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = if (telaBaixa) 4.dp else 16.dp)
                    .widthIn(max = if (telaBaixa) 560.dp else 360.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = if (telaBaixa) 12.dp else 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Novo cliente",
                        style = if (telaBaixa) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    val saveLabel = if (duplicateNewClient != null) "Salvar mesmo assim" else "Salvar cliente"
                    // readOnly (e não enabled = false) trava edição durante a gravação sem tirar o foco nem fechar o teclado.
                    OutlinedTextField(
                        value = newClientName,
                        onValueChange = {
                            if (isBusyNow()) return@OutlinedTextField
                            savingNewClientId = null
                            newClientName = limitCatalogName(it)
                            newClientSaveError = null
                        },
                        readOnly = host.busy || currentExecutionState?.busy == true,
                        label = { Text("Nome do cliente") },
                        singleLine = true,
                        supportingText = if (!hasCatalogNameText(newClientName)) {
                            { Text("O nome é obrigatório para habilitar $saveLabel.") }
                        } else null,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newClientPhone,
                        onValueChange = {
                            if (isBusyNow()) return@OutlinedTextField
                            savingNewClientId = null
                            val limitado = limitClientPhone(it)
                            newClientPhone = limitado
                            duplicateNewClientId = null
                            if (newClientPhoneError && isValidClientPhone(limitado)) newClientPhoneError = false
                            newClientSaveError = null
                        },
                        readOnly = host.busy || currentExecutionState?.busy == true,
                        label = { Text("Telefone") },
                        placeholder = { Text("(34) 99999-9999") },
                        singleLine = true,
                        isError = newClientPhoneError,
                        supportingText = if (newClientPhoneError) {
                            {
                                Text(
                                    text = clientPhoneErrorText(newClientPhone),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                                )
                            }
                        } else null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Phone,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    newClientSaveError?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                        )
                    }
                    if (duplicateNewClient != null) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = formatDuplicatePhoneWarning(duplicateNewClient.name),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Button(
                                    enabled = !host.busy && currentExecutionState?.busy != true,
                                    onClick = {
                                        if (isBusyNow()) return@Button
                                        clientId = duplicateNewClient.id
                                        clientSearch = ""
                                        reserveError = null
                                        savingAppointmentId = null
                                        showNewClientDialog = false
                                        newClientName = ""
                                        newClientPhone = ""
                                        newClientPhoneError = false
                                        newClientSaveError = null
                                        duplicateNewClientId = null
                                        savingNewClientId = null
                                        pendingNewClientId = UUID.randomUUID().toString()
                                    },
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) {
                                    Text("Usar esse cliente", style = MaterialTheme.typography.labelLarge)
                                }
                                OutlinedButton(
                                    enabled = !host.busy &&
                                        currentExecutionState?.busy != true &&
                                        data.clientsLoaded &&
                                        hasCatalogNameText(newClientName),
                                    onClick = { saveNewClient() },
                                    shape = MaterialTheme.shapes.medium,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    ),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) {
                                    Text("Salvar mesmo assim", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            enabled = !host.busy && currentExecutionState?.busy != true,
                            onClick = {
                                if (isBusyNow()) return@TextButton
                                showNewClientDialog = false
                                newClientPhoneError = false
                                newClientSaveError = null
                                duplicateNewClientId = null
                                savingNewClientId = null
                                pendingNewClientId = UUID.randomUUID().toString()
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Cancelar") }
                        if (duplicateNewClient == null) {
                            TextButton(
                                enabled = !host.busy &&
                                    currentExecutionState?.busy != true &&
                                    data.clientsLoaded &&
                                    hasCatalogNameText(newClientName),
                                onClick = {
                                    if (isBusyNow() || !data.clientsLoaded) return@TextButton
                                    val trimmedPhone = limitClientPhone(newClientPhone).trim()
                                    newClientSaveError = null
                                    if (!isValidClientPhone(trimmedPhone)) {
                                        newClientPhoneError = true
                                        return@TextButton
                                    }
                                    newClientPhoneError = false
                                    val duplicate = findDuplicateClientByPhone(trimmedPhone, data.clients)
                                    if (duplicate != null) {
                                        duplicateNewClientId = duplicate.id
                                    } else {
                                        saveNewClient()
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Salvar cliente") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedClientCard(
    client: ClientEntity,
    enabled: Boolean,
    onChangeClient: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayName = safeDisplayName(client.name, DEFAULT_CLIENT_NAME)
    val formattedPhone = formatPhone(client.phone)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                val initials = remember(displayName) { clientInitials(displayName) }
                val initialsStyle = rememberAvatarInitialsStyle(
                    iniciais = initials,
                    estiloBase = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    diametro = 40.dp,
                )
                Text(
                    text = initials,
                    style = initialsStyle,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            Spacer(Modifier.width(12.dp))
            val allowFullClientName = LocalDensity.current.fontScale > 1f
            AoLadoOuEmbaixo(
                principal = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (allowFullClientName) Int.MAX_VALUE else 3,
                            overflow = if (allowFullClientName) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        if (formattedPhone.isNotEmpty()) {
                            Text(
                                text = formattedPhone,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(IntrinsicSize.Max),
                            )
                        }
                    }
                },
                lateral = {
                    TextButton(
                        onClick = { if (enabled) onChangeClient() },
                        enabled = enabled,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = "Trocar",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                },
                modifier = Modifier.weight(1f),
                recuoEmbaixo = (-12).dp,
            )
        }
    }
}

@Composable
private fun ClientPickerSection(
    totalClients: Int,
    filteredClients: List<ClientEntity>,
    clientsLoaded: Boolean = true,
    searchQuery: String,
    showAll: Boolean,
    enabled: Boolean,
    onSearchChange: (String) -> Unit,
    onToggleShowAll: () -> Unit,
    onSelectClient: (ClientEntity) -> Unit,
    onRequestNewClient: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (totalClients > 0) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                enabled = enabled,
                placeholder = {
                    DicaDaBusca(texto = "Buscar por nome ou telefone", curta = "Buscar")
                },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { if (enabled) onSearchChange("") },
                            enabled = enabled,
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = "Limpar busca")
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Buscar cliente por nome ou telefone" },
            )
        }

        if (filteredClients.isNotEmpty()) {
            val visibleClients = if (searchQuery.isNotBlank() || showAll) {
                filteredClients
            } else {
                filteredClients.take(INITIAL_VISIBLE_CLIENTS)
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (visibleClients.size > INITIAL_VISIBLE_CLIENTS) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = CLIENT_PICKER_MAX_HEIGHT),
                        ) {
                            itemsIndexed(
                                items = visibleClients,
                                key = { _, client -> client.id },
                                contentType = { _, _ -> "client" },
                            ) { index, client ->
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    ClientPickerRow(
                                        client = client,
                                        enabled = enabled,
                                        onClick = { onSelectClient(client) },
                                    )
                                    if (index < visibleClients.lastIndex) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant,
                                            modifier = Modifier.padding(start = 64.dp),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        visibleClients.forEachIndexed { index, client ->
                            key(client.id) {
                                ClientPickerRow(
                                    client = client,
                                    enabled = enabled,
                                    onClick = { onSelectClient(client) },
                                )
                                if (index < visibleClients.lastIndex) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                        modifier = Modifier.padding(start = 64.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (visibleClients.size < filteredClients.size) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        TextButton(
                            onClick = { if (enabled) onToggleShowAll() },
                            enabled = enabled,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = "Ver todos (${filteredClients.size})",
                            )
                        }
                    }
                }
            }
        } else if (totalClients > 0) {
            EmptySelectionHint("Nenhum cliente encontrado para \"$searchQuery\".")
        } else if (!clientsLoaded) {
            EmptySelectionHint("Carregando…", liveRegion = LiveRegionMode.Polite)
        } else {
            EmptySelectionHint("Nenhum cliente cadastrado ainda.")
        }

        OutlinedButton(
            onClick = onRequestNewClient,
            enabled = enabled && clientsLoaded,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Icon(
                imageVector = Icons.Outlined.PersonAdd,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Cadastrar novo cliente",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun ClientPickerRow(
    client: ClientEntity,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val displayName = safeDisplayName(client.name, DEFAULT_CLIENT_NAME)
    val formattedPhone = remember(client.phone) { formatPhone(client.phone) }
    val initials = remember(displayName) { clientInitials(displayName) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val initialsStyle = rememberAvatarInitialsStyle(
                iniciais = initials,
                estiloBase = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                diametro = 36.dp,
            )
            Text(
                text = initials,
                style = initialsStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        Spacer(Modifier.width(12.dp))
        val allowFullClientName = LocalDensity.current.fontScale > 1f
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (allowFullClientName) Int.MAX_VALUE else 3,
                overflow = if (allowFullClientName) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
            if (formattedPhone.isNotEmpty()) {
                Text(
                    text = formattedPhone,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EmptySelectionHint(
    text: String,
    liveRegion: LiveRegionMode? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(14.dp)
                .then(
                    if (liveRegion != null) {
                        Modifier.semantics { this.liveRegion = liveRegion }
                    } else {
                        Modifier
                    },
                ),
        )
    }
}

/** Preenche nome ou telefone ao abrir "Novo cliente" a partir da busca, ignorando controles e marcas bidi/invisíveis. */
internal fun prefillNewClientFromSearch(query: String): Pair<String, String> {
    val trimmed = query.trim()
    val phoneCandidate = stripControlAndInvisibleMarks(trimmed, preserveZwj = false).trim()
    if (phoneCandidate.isEmpty()) return "" to ""
    return if (phoneCandidate.all { it.isDigit() || it in " ()-+" }) {
        "" to limitClientPhone(phoneCandidate)
    } else {
        limitCatalogName(trimmed) to ""
    }
}
