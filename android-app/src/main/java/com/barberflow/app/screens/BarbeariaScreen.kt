package com.barberflow.app.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.room.withTransaction
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalPendingNotificationNavigation
import com.barberflow.app.NO_ACTIVE_PROFESSIONAL_ROBOT_WARNING
import com.barberflow.app.NO_ACTIVE_SERVICE_ROBOT_WARNING
import com.barberflow.app.NO_WORKING_HOURS_ROBOT_WARNING
import com.barberflow.app.OnboardingProgress
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.rememberPermitirEncaixeControl
import com.barberflow.app.barbearia.DUPLICATE_PROFESSIONAL_NAME_MESSAGE
import com.barberflow.app.barbearia.DUPLICATE_SERVICE_NAME_MESSAGE
import com.barberflow.app.barbearia.ServiceSuggestion
import com.barberflow.app.barbearia.countFutureConfirmedAppointmentsForProfessional
import com.barberflow.app.barbearia.countFutureFrozenPriceAppointmentsForService
import com.barberflow.app.barbearia.deactivateWithFutureAppointmentsMessage
import com.barberflow.app.barbearia.formatDuration
import com.barberflow.app.barbearia.formatPriceInput
import com.barberflow.app.barbearia.formatPriceReais
import com.barberflow.app.barbearia.formatWorkingHoursSummary
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.hasDuplicateProfessionalName
import com.barberflow.app.barbearia.hasDuplicateServiceName
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.parseDurationMinutes
import com.barberflow.app.barbearia.parsePriceCents
import com.barberflow.app.barbearia.salonServiceSuggestions
import com.barberflow.app.barbearia.servicePriceChangedWithFutureAppointmentsMessage
import com.barberflow.app.barbearia.servicePriceErrorMessage
import com.barberflow.app.currentRobotLinkGap
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.replaceServicesForProfessional
import com.barberflow.app.data.saveProfessionalWithServices
import com.barberflow.app.data.saveServiceWithProfessionals
import com.barberflow.app.messaging.safeTake
import com.barberflow.app.newRobotLinkGap
import com.barberflow.app.savedOrWarn
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.FolhaSemVoltarProprio
import com.barberflow.app.ui.VoltarDaFolha
import com.barberflow.app.ui.askOnScreen
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import com.barberflow.app.ui.rememberFechamentoDaFolha
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.LocalBottomBarBlocked
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.app.ui.shell.TabHeader
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.ui.topoLivreDaFolha
import com.barberflow.app.ui.updateScreenAfterSave
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

private const val SERVICE_NAME_REQUIRED_MESSAGE = "Informe o nome do serviço."
private const val PROFESSIONAL_NAME_REQUIRED_MESSAGE = "Informe o nome do profissional."
private const val SERVICE_ACTIVE_UPDATED_MESSAGE =
    "Serviço atualizado. Agendamentos existentes foram preservados."
private const val SERVICE_ACTIVATED_PENDING_MESSAGE =
    "Serviço ativado. Falta salvar as outras mudanças."
private const val SERVICE_DEACTIVATED_PENDING_MESSAGE =
    "Serviço desativado. Falta salvar as outras mudanças."
private const val DEFAULT_NEW_SERVICE_DURATION = "30"
private const val DEFAULT_NEW_SERVICE_PRICE = "30,00"
private const val DEFAULT_NEW_SERVICE_DURATION_MINUTES = 30
private const val DEFAULT_NEW_SERVICE_PRICE_CENTS = 3_000L
private const val PROFESSIONAL_ACTIVE_UPDATED_MESSAGE =
    "Profissional atualizado. Agendamentos existentes foram preservados."
private const val SERVICE_DELETED_ERROR_MESSAGE =
    "Este serviço foi apagado. Feche e confira a lista."
private const val PROFESSIONAL_DELETED_ERROR_MESSAGE =
    "Este profissional foi apagado. Volte e confira a lista."
private const val NEW_SERVICE_ID_CONFLICT_MESSAGE =
    "Um serviço já foi salvo com este envio. Confira a lista ou toque em adicionar novamente."
private const val NEW_PROFESSIONAL_ID_CONFLICT_MESSAGE =
    "Um profissional já foi salvo com este envio. Confira a lista ou toque em adicionar novamente."

internal sealed interface NewEntityInsertResult {
    data object Saved : NewEntityInsertResult
    data object AlreadyMatches : NewEntityInsertResult
    data object IdConflict : NewEntityInsertResult
}

internal suspend fun insertNewServiceIfAbsent(
    db: AppDatabase,
    service: ServiceEntity,
    professionalIds: Collection<String>,
): Pair<NewEntityInsertResult, String?> = db.withTransaction {
    val dao = db.dao()
    val existingById = dao.service(service.id)
    if (existingById != null) {
        val validProIds = dao.allProfessionals().asSequence().map { it.id }.toHashSet()
        val expectedProIds = professionalIds.asSequence().filter { it in validProIds }.toHashSet()
        val storedProIds = dao.professionalServicesForService(service.id).mapTo(HashSet()) { it.professionalId }
        val samePayload = existingById.name == service.name &&
            existingById.durationMinutes == service.durationMinutes &&
            existingById.priceCents == service.priceCents &&
            storedProIds == expectedProIds
        return@withTransaction (if (samePayload) NewEntityInsertResult.AlreadyMatches else NewEntityInsertResult.IdConflict) to null
    }
    if (hasDuplicateServiceName(service.name, dao.allServices(), excludingId = null)) {
        throw FeedbackNotice(DUPLICATE_SERVICE_NAME_MESSAGE)
    }
    val linkGapBefore = currentRobotLinkGap(db)
    saveServiceWithProfessionals(
        db = db,
        service = service,
        professionalIds = professionalIds,
    )
    NewEntityInsertResult.Saved to newRobotLinkGap(db, linkGapBefore)
}

internal suspend fun insertNewProfessionalIfAbsent(
    db: AppDatabase,
    professional: ProfessionalEntity,
    serviceIds: Collection<String>,
): NewEntityInsertResult = db.withTransaction {
    val dao = db.dao()
    val existingById = dao.professional(professional.id)
    if (existingById != null) {
        val validServiceIds = dao.allServices().asSequence().map { it.id }.toHashSet()
        val expectedServiceIds = serviceIds.asSequence().filter { it in validServiceIds }.toHashSet()
        val storedServiceIds = dao.professionalServicesForProfessional(professional.id).mapTo(HashSet()) { it.serviceId }
        val samePayload = existingById.name == professional.name &&
            storedServiceIds == expectedServiceIds
        return@withTransaction if (samePayload) NewEntityInsertResult.AlreadyMatches else NewEntityInsertResult.IdConflict
    }
    if (hasDuplicateProfessionalName(professional.name, dao.allProfessionals())) {
        throw FeedbackNotice(DUPLICATE_PROFESSIONAL_NAME_MESSAGE)
    }
    saveProfessionalWithServices(
        db = db,
        professional = professional,
        serviceIds = serviceIds,
    )
    NewEntityInsertResult.Saved
}
internal const val MAX_CATALOG_NAME_LENGTH = 120
private val CATALOG_NAME_LINE_BREAKS = Regex("[\r\n\t\u000B\u000C\u0085\u2028\u2029]+")

/**
 * Remove caracteres de controle C0/DEL/C1 (exceto `\t`, `\n`, `\u000B`, `\u000C`, `\r`, `\u0085`)
 * e marcas invisíveis/bidi (preservando ZWJ para emojis compostos), troca quebras de linha,
 * tabulação e espaços de controle por um espaço e limita o nome sem partir grafemas (emojis, ZWJ,
 * bandeiras, acentos) ao meio.
 */
internal fun limitCatalogName(raw: String, maxChars: Int = MAX_CATALOG_NAME_LENGTH): String {
    if (maxChars <= 0) return ""
    val cleaned = com.barberflow.app.barbearia.stripControlAndInvisibleMarks(raw, preserveZwj = true)
    val singleLine = if (cleaned.any {
            it == '\n' || it == '\r' || it == '\t' || it == '\u000B' || it == '\u000C' ||
                it == '\u0085' || it == '\u2028' || it == '\u2029'
        }
    ) {
        CATALOG_NAME_LINE_BREAKS.replace(cleaned, " ")
    } else {
        cleaned
    }
    return safeTake(singleLine, maxChars)
}

private fun hasUnsavedServiceEdits(
    saved: ServiceEntity?,
    name: String,
    duration: String,
    price: String,
): Boolean {
    if (saved == null) {
        val durationChanged = duration.trim() != DEFAULT_NEW_SERVICE_DURATION &&
            parseDurationMinutes(duration) != DEFAULT_NEW_SERVICE_DURATION_MINUTES
        val priceChanged = price.trim() != DEFAULT_NEW_SERVICE_PRICE &&
            parsePriceCents(price) != DEFAULT_NEW_SERVICE_PRICE_CENTS
        return name.isNotBlank() || durationChanged || priceChanged
    }
    val nameChanged = name.trim() != saved.name.trim()
    val durationChanged = duration.trim() != saved.durationMinutes.toString() &&
        parseDurationMinutes(duration) != saved.durationMinutes
    val priceChanged = price.trim() != formatPriceInput(saved.priceCents) &&
        parsePriceCents(price) != saved.priceCents
    return nameChanged || durationChanged || priceChanged
}

private sealed interface ActiveUpdateResult {
    data class Saved(
        val service: ServiceEntity? = null,
        val bookingGapWarning: String? = null,
    ) : ActiveUpdateResult
    data class NeedsConfirmation(val futureCount: Int) : ActiveUpdateResult
}

private suspend fun setServiceActiveCheckingConflicts(
    db: AppDatabase,
    serviceId: String,
    active: Boolean,
    nowEpochMs: Long,
    force: Boolean = false,
): ActiveUpdateResult = finishDespiteRotation {
    db.withTransaction {
        val dao = db.dao()
        val latest = dao.service(serviceId) ?: throw FeedbackNotice(SERVICE_DELETED_ERROR_MESSAGE)
        if (!active && !force && latest.active) {
            val futureCount = dao.futureConfirmedAppointmentCountForService(
                serviceId = serviceId,
                now = nowEpochMs,
            )
            if (futureCount > 0) {
                return@withTransaction ActiveUpdateResult.NeedsConfirmation(futureCount)
            }
        }
        val linkGapBefore = currentRobotLinkGap(db)
        val updated = latest.copy(active = active)
        dao.saveService(updated)
        val bookingGapWarning = if (!active && latest.active) {
            val progress = OnboardingProgress.from(
                services = dao.activeServices(),
                professionals = emptyList(),
                hours = emptyList(),
                clients = emptyList(),
            )
            if (!progress.servicesReady) NO_ACTIVE_SERVICE_ROBOT_WARNING else newRobotLinkGap(db, linkGapBefore)
        } else if (active && !latest.active) {
            newRobotLinkGap(db, linkGapBefore)
        } else {
            null
        }
        ActiveUpdateResult.Saved(updated, bookingGapWarning = bookingGapWarning)
    }
}

private suspend fun setProfessionalActiveCheckingConflicts(
    db: AppDatabase,
    professionalId: String,
    active: Boolean,
    nowEpochMs: Long,
    force: Boolean = false,
): ActiveUpdateResult = finishDespiteRotation {
    db.withTransaction {
        val dao = db.dao()
        val latest = dao.professional(professionalId) ?: throw FeedbackNotice(PROFESSIONAL_DELETED_ERROR_MESSAGE)
        if (!active && !force && latest.active) {
            val futureCount = countFutureConfirmedAppointmentsForProfessional(
                professionalId = professionalId,
                appointments = dao.futureConfirmedAppointmentsForProfessional(professionalId, nowEpochMs),
                nowEpochMs = nowEpochMs,
            )
            if (futureCount > 0) {
                return@withTransaction ActiveUpdateResult.NeedsConfirmation(futureCount)
            }
        }
        val allHours = if (!active && latest.active) dao.allWorkingHours() else emptyList()
        val hadHoursBefore = if (!active && latest.active) {
            OnboardingProgress.from(
                services = emptyList(),
                professionals = dao.activeProfessionals(),
                hours = allHours,
                clients = emptyList(),
            ).hoursReady
        } else {
            false
        }
        val linkGapBefore = currentRobotLinkGap(db)
        dao.saveProfessional(latest.copy(active = active))
        val bookingGapWarning = if (!active && latest.active) {
            val afterProgress = OnboardingProgress.from(
                services = emptyList(),
                professionals = dao.activeProfessionals(),
                hours = allHours,
                clients = emptyList(),
            )
            when {
                !afterProgress.professionalsReady -> NO_ACTIVE_PROFESSIONAL_ROBOT_WARNING
                // Pausar o único profissional ativo que tinha jornada também deixa o robô sem horários.
                hadHoursBefore && !afterProgress.hoursReady -> NO_WORKING_HOURS_ROBOT_WARNING
                else -> newRobotLinkGap(db, linkGapBefore)
            }
        } else if (active && !latest.active) {
            newRobotLinkGap(db, linkGapBefore)
        } else {
            null
        }
        ActiveUpdateResult.Saved(bookingGapWarning = bookingGapWarning)
    }
}

@Volatile
internal var barbeariaNowEpochMs: () -> Long = System::currentTimeMillis

internal fun canDismissBarbeariaSheet(busy: Boolean): Boolean = !busy

/**
 * Salão (tela 06): serviços e equipe, com edição em folha e detalhe do profissional abrindo o
 * [TeamSchedulePanel] já selecionado nele. Assinatura congelada; [section] escolhe onde rolar ao abrir.
 */
@Composable
internal fun BarbeariaScreen(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    section: BarbeariaSection = BarbeariaSection.SERVICOS,
    sectionRequest: Int = 0,
) {
    BarbeariaScreenContent(db, data, host, section, sectionRequest)
}

// Corpo separado do ponto de entrada de proposito: sem parametros padrao ($default) aqui, o D8 deixava de mover
// esse parametro para um registrador baixo neste metodo gigante (>255 registradores) e a aba Salao fechava o app
// ao abrir (VerifyError). O ponto de entrada acima e minusculo e guarda os valores padrao.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BarbeariaScreenContent(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    section: BarbeariaSection,
    sectionRequest: Int,
) {
    val dao = db.dao()
    val services = data.services
    val professionals = data.professionals
    val executionState = LocalOperationalExecutionState.current
    val pendingNotificationNavigationNow by rememberUpdatedState(LocalPendingNotificationNavigation.current)
    val executionFailureSeq = executionState?.failureSeq ?: 0
    val (permitirEncaixe, setPermitirEncaixe) = rememberPermitirEncaixeControl()

    var serviceSheetOpen by rememberSaveable { mutableStateOf(false) }
    var editingServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedSuggestionName by rememberSaveable { mutableStateOf<String?>(null) }
    var serviceName by rememberSaveable { mutableStateOf("") }
    var serviceDuration by rememberSaveable { mutableStateOf(DEFAULT_NEW_SERVICE_DURATION) }
    var servicePrice by rememberSaveable { mutableStateOf(DEFAULT_NEW_SERVICE_PRICE) }
    var serviceProfessionalIdsJson by rememberSaveable { mutableStateOf("[]") }
    var serviceProfessionalsDirty by rememberSaveable { mutableStateOf(false) }
    var serviceNameError by rememberSaveable { mutableStateOf<String?>(null) }
    var serviceDurationError by rememberSaveable { mutableStateOf(false) }
    var servicePriceError by rememberSaveable { mutableStateOf<String?>(null) }
    var serviceSheetError by rememberSaveable { mutableStateOf<String?>(null) }
    var serviceSheetNotice by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeactivateServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeactivateServiceCount by rememberSaveable { mutableIntStateOf(0) }
    var confirmDiscardServiceSheet by rememberSaveable { mutableStateOf(false) }
    // Serviço que ESTA tela mandou gravar: se girar no meio, fecha a folha quando o dado gravado chegar do banco.
    // ID do serviço novo mantido entre rotação e repetição de toque; renova ao abrir a folha ou concluir a criação.
    var pendingNewServiceId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var savingServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var savingServiceIsNew by rememberSaveable { mutableStateOf(false) }
    var savingServiceName by rememberSaveable { mutableStateOf("") }
    var savingServiceDuration by rememberSaveable { mutableIntStateOf(0) }
    var savingServicePrice by rememberSaveable { mutableLongStateOf(-1L) }
    var savingServiceProfessionalIdsJson by rememberSaveable { mutableStateOf("[]") }
    var savingServiceUnchanged by rememberSaveable { mutableStateOf(false) }
    var savingServiceInFlight by rememberSaveable { mutableStateOf(false) }
    var savingServiceFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    var togglingServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var togglingServiceFailureSeq by rememberSaveable { mutableIntStateOf(0) }

    var newProSheetOpen by rememberSaveable { mutableStateOf(false) }
    var newProName by rememberSaveable { mutableStateOf("") }
    var newProServiceIdsJson by rememberSaveable { mutableStateOf("[]") }
    var newProServicesDirty by rememberSaveable { mutableStateOf(false) }
    var newProNameError by rememberSaveable { mutableStateOf<String?>(null) }
    var newProSaveError by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDiscardNewProSheet by rememberSaveable { mutableStateOf(false) }
    // ID do profissional novo mantido entre rotação e repetição de toque; renova ao abrir a folha ou concluir a criação.
    var pendingNewProId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var savingNewProId by rememberSaveable { mutableStateOf<String?>(null) }
    var savingNewProFailureSeq by rememberSaveable { mutableIntStateOf(0) }

    var selectedProfessionalId by rememberSaveable { mutableStateOf<String?>(null) }
    var editProName by rememberSaveable { mutableStateOf("") }
    // Guarda o último nome gravado observado: acompanha troca externa sem apagar digitação nem perder texto na rotação.
    var lastSavedProName by rememberSaveable { mutableStateOf<String?>(null) }
    // O nome que ESTA tela mandou gravar: sobrevive ao giro para que, quando chegar do banco, o que a pessoa continuou digitando não se perca.
    var proNameBeingSaved by rememberSaveable { mutableStateOf<String?>(null) }
    var editProNameError by rememberSaveable { mutableStateOf<String?>(null) }
    var editProServiceIdsJson by rememberSaveable { mutableStateOf("[]") }
    var editProServicesDirty by rememberSaveable { mutableStateOf(false) }
    // O que ESTA tela acabou de gravar e ainda não voltou do banco: até lá, a lista antiga não pode desmarcar a caixa recém-salva.
    var proServicesJustSavedJson by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeactivateProId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeactivateProCount by rememberSaveable { mutableIntStateOf(0) }
    var proActiveSaveInFlight by rememberSaveable { mutableStateOf(false) }
    var proServicesSaveInFlight by rememberSaveable { mutableStateOf(false) }
    var teamScheduleActionInFlight by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(host.busy) {
        if (!host.busy) {
            proActiveSaveInFlight = false
            proServicesSaveInFlight = false
            teamScheduleActionInFlight = false
        }
    }
    var hasUnsavedProSchedule by rememberSaveable { mutableStateOf(false) }
    var confirmDiscardProDetail by rememberSaveable { mutableStateOf(false) }

    var handledSectionRequest by rememberSaveable { mutableIntStateOf(0) }
    var pendingInitialScroll by rememberSaveable { mutableStateOf(section == BarbeariaSection.EQUIPE) }
    // Quando o passo a passo pede para abrir Barbearia mas há alterações por salvar, só rola para a seção se a pessoa confirmar o descarte.
    var pendingSectionScrollOnDiscard by rememberSaveable { mutableStateOf(false) }

    // O que está gravado (serviço existente) ou o padrão (serviço novo: todas as ativas); nulo enquanto não chegou do banco.
    val savedServiceProfessionalIds: Set<String>? = remember(
        editingServiceId,
        data.professionalsLoaded,
        professionals,
        data.professionalServicesLoaded,
        data.professionalServices,
    ) {
        when (val svcId = editingServiceId) {
            null -> if (data.professionalsLoaded) professionals.filter { it.active }.mapTo(HashSet()) { it.id } else null
            else -> if (data.professionalServicesLoaded) {
                data.professionalServices.filter { it.serviceId == svcId }.mapTo(HashSet()) { it.professionalId }
            } else {
                null
            }
        }
    }
    // Profissional nova começa com todos os serviços, inclusive quando a lista chega do banco depois de a folha abrir.
    val defaultNewProServiceIds: Set<String>? = remember(data.servicesLoaded, services) {
        if (data.servicesLoaded) services.mapTo(HashSet()) { it.id } else null
    }
    val decodedServiceProIds = remember(serviceProfessionalIdsJson) { decodeIdSet(serviceProfessionalIdsJson) }
    // Só do Salão: quem faz o serviço também é alteração por salvar. Voltar ao que está gravado (ou ao padrão do novo), não.
    // Ainda chegando do banco (logo depois de girar): não há com o que comparar, então a marca de mudança vale.
    val hasUnsavedServiceProfessionals = serviceProfessionalsDirty &&
        decodedServiceProIds != savedServiceProfessionalIds

    val editingService = remember(editingServiceId, services) {
        editingServiceId?.let { id -> services.find { it.id == id } }
    }
    val hasUnsavedServiceChanges = serviceSheetOpen && when {
        editingServiceId == null -> hasUnsavedServiceProfessionals || hasUnsavedServiceEdits(null, serviceName, serviceDuration, servicePrice)
        editingService != null ->
            hasUnsavedServiceProfessionals || hasUnsavedServiceEdits(editingService, serviceName, serviceDuration, servicePrice)
        else -> hasUnsavedServiceProfessionals
    }
    val decodedNewProServiceIds = remember(newProServiceIdsJson) { decodeIdSet(newProServiceIdsJson) }
    val hasUnsavedNewProChanges = newProSheetOpen && (
        newProName.isNotBlank() ||
            (newProServicesDirty && decodedNewProServiceIds != defaultNewProServiceIds)
        )

    val rawSelectedProfessional = remember(selectedProfessionalId, professionals) {
        selectedProfessionalId?.let { id -> professionals.find { it.id == id } }
    }
    // Um nome que esta tela está gravando não conta como alteração não salva. Só enquanto grava: se falhar com giro no meio, a marca sobra.
    val effectiveSavedProName = proNameBeingSaved?.takeIf { host.busy } ?: lastSavedProName ?: rawSelectedProfessional?.name.orEmpty()
    val hasUnsavedProName = rawSelectedProfessional != null && editProName.trim() != effectiveSavedProName.trim()
    val decodedEditProServiceIds = remember(editProServiceIdsJson) { decodeIdSet(editProServiceIdsJson) }
    val decodedProServicesJustSaved = remember(proServicesJustSavedJson) {
        proServicesJustSavedJson?.let(::decodeIdSet)
    }
    val savedSelectedProServiceIds = remember(
        rawSelectedProfessional?.id,
        data.professionalServicesLoaded,
        data.professionalServices,
    ) {
        val proId = rawSelectedProfessional?.id
        if (proId != null && data.professionalServicesLoaded) {
            data.professionalServices.filter { it.professionalId == proId }.mapTo(HashSet()) { it.serviceId }
        } else {
            null
        }
    }
    // Só do Salão: marcar ou desmarcar um serviço que ela faz também conta. Voltar ao que está gravado, não.
    val hasUnsavedProServices = rawSelectedProfessional != null && editProServicesDirty && (
        decodedProServicesJustSaved?.let { decodedEditProServiceIds != it }
            ?: (savedSelectedProServiceIds == null || decodedEditProServiceIds != savedSelectedProServiceIds)
        )
    val hasUnsavedProDetail = rawSelectedProfessional != null &&
        (hasUnsavedProName || hasUnsavedProSchedule || hasUnsavedProServices)

    val waitingLoadedForSectionRequest =
        (selectedProfessionalId != null && !data.professionalsLoaded) ||
            (serviceSheetOpen && editingServiceId != null && !data.servicesLoaded)
    val hasUnsavedForSectionRequest = hasUnsavedProDetail || hasUnsavedServiceChanges || hasUnsavedNewProChanges
    val clearForSectionRequest = sectionRequest > handledSectionRequest &&
        !waitingLoadedForSectionRequest &&
        !hasUnsavedForSectionRequest

    LaunchedEffect(sectionRequest, data.professionalsLoaded, data.servicesLoaded, waitingLoadedForSectionRequest) {
        if (sectionRequest > handledSectionRequest && !waitingLoadedForSectionRequest) {
            when {
                hasUnsavedProDetail -> {
                    handledSectionRequest = sectionRequest
                    pendingSectionScrollOnDiscard = true
                    confirmDiscardProDetail = true
                }
                hasUnsavedServiceChanges -> {
                    handledSectionRequest = sectionRequest
                    pendingSectionScrollOnDiscard = true
                    confirmDiscardServiceSheet = true
                }
                hasUnsavedNewProChanges -> {
                    handledSectionRequest = sectionRequest
                    pendingSectionScrollOnDiscard = true
                    confirmDiscardNewProSheet = true
                }
                else -> {
                    selectedProfessionalId = null
                    editProServicesDirty = false
                    proServicesJustSavedJson = null
                    lastSavedProName = null
                    proNameBeingSaved = null
                    editProNameError = null
                    confirmDeactivateProId = null
                    proActiveSaveInFlight = false
                    proServicesSaveInFlight = false
                    teamScheduleActionInFlight = false
                    hasUnsavedProSchedule = false
                    confirmDiscardProDetail = false
                    serviceSheetOpen = false
                    savingServiceId = null
                    savingServiceUnchanged = false
                    savingServiceInFlight = false
                    togglingServiceId = null
                    serviceSheetError = null
                    serviceSheetNotice = null
                    confirmDeactivateServiceId = null
                    confirmDiscardServiceSheet = false
                    newProSheetOpen = false
                    savingNewProId = null
                    newProSaveError = null
                    confirmDiscardNewProSheet = false
                    pendingSectionScrollOnDiscard = false
                    handledSectionRequest = sectionRequest
                    pendingInitialScroll = true
                }
            }
        }
    }

    val selectedProfessional = if (clearForSectionRequest) null else rawSelectedProfessional
    LaunchedEffect(data.professionalsLoaded, selectedProfessionalId, professionals) {
        if (data.professionalsLoaded && selectedProfessionalId != null && professionals.none { it.id == selectedProfessionalId }) {
            selectedProfessionalId = null
            editProServicesDirty = false
            proServicesJustSavedJson = null
            lastSavedProName = null
            proNameBeingSaved = null
            confirmDeactivateProId = null
            proActiveSaveInFlight = false
            proServicesSaveInFlight = false
            teamScheduleActionInFlight = false
            hasUnsavedProSchedule = false
            confirmDiscardProDetail = false
            pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(selectedProfessional?.id, selectedProfessional?.name) {
        val current = selectedProfessional ?: return@LaunchedEffect
        if (current.name == proNameBeingSaved) {
            lastSavedProName = current.name
            proNameBeingSaved = null
        } else if (lastSavedProName != current.name) {
            editProName = current.name
            editProNameError = null
            lastSavedProName = current.name
            proNameBeingSaved = null
        }
    }
    LaunchedEffect(host.busy, proNameBeingSaved, selectedProfessional?.id, selectedProfessional?.name) {
        if (host.busy) return@LaunchedEffect
        val pendingName = proNameBeingSaved ?: return@LaunchedEffect
        val current = selectedProfessional
        if (current == null) {
            proNameBeingSaved = null
            return@LaunchedEffect
        }
        if (current.name == pendingName) {
            lastSavedProName = current.name
            proNameBeingSaved = null
            return@LaunchedEffect
        }
        val committed = try {
            withContext(Dispatchers.IO) { dao.professional(current.id)?.name == pendingName }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!committed) {
            proNameBeingSaved = null
        }
    }

    LaunchedEffect(
        selectedProfessional?.id,
        data.professionalServicesLoaded,
        data.professionalServices,
        editProServicesDirty,
        editProServiceIdsJson,
        proServicesJustSavedJson,
        host.busy,
    ) {
        val proId = selectedProfessional?.id ?: return@LaunchedEffect
        // Gravando: a lista ainda pode ser a antiga; quem decide é o fim da gravação.
        if (!data.professionalServicesLoaded || host.busy) return@LaunchedEffect
        val saved = savedSelectedProServiceIds ?: return@LaunchedEffect
        decodedProServicesJustSaved?.let { justSaved ->
            if (justSaved != saved) return@LaunchedEffect
            proServicesJustSavedJson = null
        }
        // Marcar e desmarcar volta a ser "nada mudou": a tela volta a acompanhar o banco.
        if (!editProServicesDirty) {
            editProServiceIdsJson = encodeIdSet(saved)
        } else if (decodedEditProServiceIds == saved) {
            editProServicesDirty = false
        }
    }

    LaunchedEffect(data.servicesLoaded, serviceSheetOpen, editingServiceId, editingService) {
        if (data.servicesLoaded && serviceSheetOpen && editingServiceId != null && editingService == null) {
            savingServiceId = null
            savingServiceUnchanged = false
            savingServiceInFlight = false
            togglingServiceId = null
            serviceSheetOpen = false
            editingServiceId = null
            serviceSheetError = null
            serviceSheetNotice = null
            confirmDeactivateServiceId = null
            confirmDiscardServiceSheet = false
            pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(
        data.servicesLoaded, data.professionalsLoaded, serviceSheetOpen, host.busy, savingServiceId, services, professionals,
        savedServiceProfessionalIds, savingServiceInFlight, savingServiceFailureSeq, executionFailureSeq,
    ) {
        val pendingId = savingServiceId ?: return@LaunchedEffect
        if (!data.servicesLoaded || !data.professionalsLoaded || !serviceSheetOpen || host.busy) return@LaunchedEffect
        // Se houve falha ou FeedbackNotice, espera o efeito de savingServiceInFlight confirmar no banco antes de fechar.
        if (executionFailureSeq != savingServiceFailureSeq && savingServiceInFlight) return@LaunchedEffect
        val arrived = services.find { it.id == pendingId } ?: return@LaunchedEffect
        val matches = savingServiceIsNew || (
            arrived.name == savingServiceName &&
                arrived.durationMinutes == savingServiceDuration &&
                arrived.priceCents == savingServicePrice &&
                savedServiceProfessionalIds ==
                professionals.mapTo(HashSet()) { it.id }.apply { retainAll(decodeIdSet(savingServiceProfessionalIdsJson)) }
            )
        if (matches) {
            if (savingServiceIsNew) pendingNewServiceId = UUID.randomUUID().toString()
            savingServiceId = null
            savingServiceUnchanged = false
            savingServiceInFlight = false
            togglingServiceId = null
            serviceSheetOpen = false
            editingServiceId = null
            selectedSuggestionName = null
            serviceProfessionalsDirty = false
            serviceProfessionalIdsJson = "[]"
            serviceName = ""
            serviceDuration = DEFAULT_NEW_SERVICE_DURATION
            servicePrice = DEFAULT_NEW_SERVICE_PRICE
            serviceNameError = null
            serviceDurationError = false
            servicePriceError = null
            serviceSheetError = null
            serviceSheetNotice = null
            confirmDeactivateServiceId = null
            confirmDiscardServiceSheet = false
            pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(data.professionalsLoaded, newProSheetOpen, host.busy, savingNewProId, professionals) {
        val pendingId = savingNewProId ?: return@LaunchedEffect
        if (!data.professionalsLoaded || !newProSheetOpen || host.busy) return@LaunchedEffect
        if (professionals.any { it.id == pendingId }) {
            pendingNewProId = UUID.randomUUID().toString()
            savingNewProId = null
            newProSheetOpen = false
            newProName = ""
            newProServiceIdsJson = "[]"
            newProServicesDirty = false
            newProNameError = null
            newProSaveError = null
            confirmDiscardNewProSheet = false
            pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(data.servicesLoaded, host.busy, savingServiceInFlight, savingServiceFailureSeq, executionFailureSeq) {
        if (!savingServiceInFlight || host.busy) return@LaunchedEffect
        if (editingServiceId != null && !data.servicesLoaded) return@LaunchedEffect
        if (executionFailureSeq < savingServiceFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingServiceFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingServiceFailureSeq) {
            val pendingId = savingServiceId
            // Mudar o preço com horários futuros também lança FeedbackNotice mesmo tendo gravado:
            // se o dado já está no banco, a folha vai fechar e o aviso fica no host, não dentro dela.
            // Sem alteração prévia, valores iguais no banco não provam que a gravação concluiu (pode ter falhado antes de gravar).
            val committed = if (pendingId != null && !savingServiceUnchanged) {
                try {
                    withContext(Dispatchers.IO) {
                        val stored = dao.service(pendingId)
                        stored != null && (
                            savingServiceIsNew || (
                                stored.name == savingServiceName &&
                                    stored.durationMinutes == savingServiceDuration &&
                                    stored.priceCents == savingServicePrice &&
                                    // Salão: quem faz o serviço também é parte do que foi gravado; profissional apagado no meio não conta.
                                    dao.professionalServicesForService(pendingId).mapTo(HashSet()) { it.professionalId } ==
                                    dao.allProfessionals().mapTo(HashSet()) { it.id }
                                        .apply { retainAll(decodeIdSet(savingServiceProfessionalIdsJson)) }
                                )
                            )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
            savingServiceInFlight = false
            if (!committed) {
                savingServiceId = null
                savingServiceUnchanged = false
                if (serviceSheetOpen && (editingServiceId == null || editingService != null) &&
                    !clearForSectionRequest && !pendingNotificationNavigationNow
                ) {
                    executionState?.claimFailure()?.let {
                        serviceSheetNotice = null
                        serviceSheetError = it
                    }
                }
            }
        }
    }
    LaunchedEffect(data.servicesLoaded, host.busy, togglingServiceId, togglingServiceFailureSeq, executionFailureSeq) {
        val pendingId = togglingServiceId ?: return@LaunchedEffect
        if (!data.servicesLoaded || host.busy) return@LaunchedEffect
        if (executionFailureSeq < togglingServiceFailureSeq) {
            togglingServiceFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != togglingServiceFailureSeq) {
            togglingServiceId = null
            if (serviceSheetOpen && editingService?.id == pendingId &&
                !clearForSectionRequest && !pendingNotificationNavigationNow
            ) {
                executionState?.claimFailure()?.let { message ->
                    val isActiveNotice = message.startsWith(SERVICE_ACTIVE_UPDATED_MESSAGE) ||
                        message.startsWith(SERVICE_ACTIVATED_PENDING_MESSAGE) ||
                        message.startsWith(SERVICE_DEACTIVATED_PENDING_MESSAGE)
                    if (isActiveNotice) {
                        serviceSheetError = null
                        serviceSheetNotice = message
                    } else {
                        serviceSheetNotice = null
                        serviceSheetError = message
                    }
                }
            }
        }
    }
    LaunchedEffect(host.busy, savingNewProId, savingNewProFailureSeq, executionFailureSeq) {
        if (savingNewProId == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < savingNewProFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            savingNewProFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != savingNewProFailureSeq) {
            savingNewProId = null
            if (newProSheetOpen && !clearForSectionRequest && !pendingNotificationNavigationNow) {
                executionState?.claimFailure()?.let { newProSaveError = it }
            }
        }
    }

    val confirmDeactivateService = confirmDeactivateServiceId?.let { id ->
        services.find { it.id == id && it.active }
    }
    LaunchedEffect(data.servicesLoaded, confirmDeactivateServiceId, confirmDeactivateService) {
        if (data.servicesLoaded && confirmDeactivateServiceId != null && confirmDeactivateService == null) {
            confirmDeactivateServiceId = null
        }
    }

    val confirmDeactivatePro = confirmDeactivateProId?.let { id ->
        professionals.find { it.id == id && it.active }
    }
    LaunchedEffect(data.professionalsLoaded, confirmDeactivateProId, confirmDeactivatePro) {
        if (data.professionalsLoaded && confirmDeactivateProId != null && confirmDeactivatePro == null) {
            confirmDeactivateProId = null
        }
    }

    LaunchedEffect(serviceSheetOpen, savedServiceProfessionalIds, serviceProfessionalsDirty, serviceProfessionalIdsJson) {
        if (!serviceSheetOpen || savedServiceProfessionalIds == null) return@LaunchedEffect
        if (!serviceProfessionalsDirty) {
            serviceProfessionalIdsJson = encodeIdSet(savedServiceProfessionalIds)
        } else if (decodedServiceProIds == savedServiceProfessionalIds) {
            serviceProfessionalsDirty = false
        }
    }

    LaunchedEffect(newProSheetOpen, defaultNewProServiceIds, newProServicesDirty, newProServiceIdsJson) {
        if (!newProSheetOpen || defaultNewProServiceIds == null) return@LaunchedEffect
        if (!newProServicesDirty) {
            newProServiceIdsJson = encodeIdSet(defaultNewProServiceIds)
        } else if (decodedNewProServiceIds == defaultNewProServiceIds) {
            newProServicesDirty = false
        }
    }

    fun saveServiceActive(targetId: String, active: Boolean, force: Boolean) {
        serviceSheetError = null
        serviceSheetNotice = null
        savingServiceUnchanged = false
        savingServiceInFlight = false
        val draftEditingId = editingServiceId
        val draftName = serviceName
        val draftDuration = serviceDuration
        val draftPrice = servicePrice
        val draftUnsavedProfessionals = hasUnsavedServiceProfessionals
        togglingServiceFailureSeq = executionState?.failureSeq ?: 0
        togglingServiceId = targetId
        host.execute {
            var rotationNotice: String? = null
            val result = runInsideOverlay(onError = {
                togglingServiceId = null
                serviceSheetNotice = null
                serviceSheetError = it
            }) {
                when (
                    val update = setServiceActiveCheckingConflicts(
                        db = db,
                        serviceId = targetId,
                        active = active,
                        nowEpochMs = barbeariaNowEpochMs(),
                        force = force,
                    )
                ) {
                    is ActiveUpdateResult.NeedsConfirmation -> {
                        askOnScreen {
                            togglingServiceId = null
                            confirmDeactivateServiceId = targetId
                            confirmDeactivateServiceCount = update.futureCount
                        }
                        ""
                    }
                    is ActiveUpdateResult.Saved -> {
                        val saved = update.service
                        val updatedOnScreen = updateScreenAfterSave {
                            togglingServiceId = null
                            serviceSheetError = null
                            val hasPendingEdits = saved != null &&
                                editingServiceId == targetId &&
                                (hasUnsavedServiceEdits(saved, serviceName, serviceDuration, servicePrice) || hasUnsavedServiceProfessionals)
                            val baseNotice = when {
                                !hasPendingEdits -> SERVICE_ACTIVE_UPDATED_MESSAGE
                                active -> SERVICE_ACTIVATED_PENDING_MESSAGE
                                else -> SERVICE_DEACTIVATED_PENDING_MESSAGE
                            }
                            serviceSheetNotice = update.bookingGapWarning?.let { "$baseNotice $it" } ?: baseNotice
                        }
                        if (!updatedOnScreen) {
                            val hasPendingEdits = saved != null &&
                                draftEditingId == targetId &&
                                (hasUnsavedServiceEdits(saved, draftName, draftDuration, draftPrice) || draftUnsavedProfessionals)
                            val baseNotice = when {
                                !hasPendingEdits -> SERVICE_ACTIVE_UPDATED_MESSAGE
                                active -> SERVICE_ACTIVATED_PENDING_MESSAGE
                                else -> SERVICE_DEACTIVATED_PENDING_MESSAGE
                            }
                            rotationNotice = update.bookingGapWarning?.let { "$baseNotice $it" } ?: baseNotice
                        }
                        ""
                    }
                }
            }
            // Depois do giro a folha reabre; segue como FeedbackNotice para ela recolher via claimFailure.
            rotationNotice?.let { throw FeedbackNotice(it) }
            result
        }
    }

    fun saveProfessionalActive(targetId: String, active: Boolean, force: Boolean) {
        proActiveSaveInFlight = true
        host.execute {
            try {
                when (
                    val result = setProfessionalActiveCheckingConflicts(
                        db = db,
                        professionalId = targetId,
                        active = active,
                        nowEpochMs = barbeariaNowEpochMs(),
                        force = force,
                    )
                ) {
                    is ActiveUpdateResult.NeedsConfirmation -> {
                        askOnScreen {
                            confirmDeactivateProId = targetId
                            confirmDeactivateProCount = result.futureCount
                        }
                        ""
                    }
                    is ActiveUpdateResult.Saved -> savedOrWarn(PROFESSIONAL_ACTIVE_UPDATED_MESSAGE, result.bookingGapWarning)
                }
            } finally {
                updateScreenAfterSave { proActiveSaveInFlight = false }
            }
        }
    }

    fun clearSavingServiceAfterEdit() {
        if (savingServiceId != null && (savingServiceIsNew || editingServiceId == null)) {
            pendingNewServiceId = UUID.randomUUID().toString()
        }
        savingServiceId = null
        savingServiceUnchanged = false
        savingServiceInFlight = false
        togglingServiceId = null
    }

    fun clearSavingNewProAfterEdit() {
        if (savingNewProId != null) {
            pendingNewProId = UUID.randomUUID().toString()
        }
        savingNewProId = null
    }

    fun closeProfessionalDetail() {
        selectedProfessionalId = null
        editProServicesDirty = false
        proServicesJustSavedJson = null
        lastSavedProName = null
        proNameBeingSaved = null
        editProNameError = null
        confirmDeactivateProId = null
        proActiveSaveInFlight = false
        proServicesSaveInFlight = false
        teamScheduleActionInFlight = false
        hasUnsavedProSchedule = false
        confirmDiscardProDetail = false
        pendingSectionScrollOnDiscard = false
    }

    val bottomBarBlocked = LocalBottomBarBlocked.current
    val detailBackBlocked = selectedProfessional != null &&
        host.busy &&
        (proActiveSaveInFlight || proServicesSaveInFlight || teamScheduleActionInFlight)
    SideEffect { bottomBarBlocked?.value = detailBackBlocked }
    DisposableEffect(bottomBarBlocked) { onDispose { bottomBarBlocked?.value = false } }

    fun requestCloseProfessionalDetail() {
        if (detailBackBlocked) return
        if (hasUnsavedProDetail) {
            confirmDiscardProDetail = true
        } else {
            closeProfessionalDetail()
        }
    }

    // Mantém enabled durante host.busy: isBackBlocked não cobre a aba Salão, então desligar aqui vazaria o Voltar para AppShell.
    BackHandler(enabled = selectedProfessional != null) {
        requestCloseProfessionalDetail()
    }

    val scroll = rememberScrollState()
    var equipeTop by remember { mutableIntStateOf(-1) }
    var equipeTopServicesCount by remember { mutableIntStateOf(-1) }
    LaunchedEffect(
        pendingInitialScroll,
        section,
        equipeTop,
        equipeTopServicesCount,
        services.size,
        selectedProfessional,
        data.servicesLoaded,
    ) {
        if (!pendingInitialScroll || selectedProfessional != null) return@LaunchedEffect
        when (section) {
            BarbeariaSection.SERVICOS -> {
                scroll.scrollTo(0)
                pendingInitialScroll = false
            }
            BarbeariaSection.EQUIPE -> {
                if (data.servicesLoaded && equipeTop >= 0 && equipeTopServicesCount == services.size) {
                    scroll.scrollTo(equipeTop)
                    pendingInitialScroll = false
                }
            }
        }
    }

    if (selectedProfessional != null) {
        val selectedProServiceIds = decodedEditProServiceIds
        ProfessionalDetailView(
            db = db,
            data = data,
            host = host,
            professional = selectedProfessional,
            editName = editProName,
            nameError = editProNameError,
            backBlocked = detailBackBlocked,
            selectedServiceIds = selectedProServiceIds,
            onNameChange = {
                editProName = limitCatalogName(it)
                if (editProNameError != null) editProNameError = null
            },
            onSaveName = {
                val trimmed = editProName.trim()
                val error = when {
                    !hasCatalogNameText(trimmed) -> PROFESSIONAL_NAME_REQUIRED_MESSAGE
                    hasDuplicateProfessionalName(trimmed, professionals, excludingId = selectedProfessional.id) ->
                        DUPLICATE_PROFESSIONAL_NAME_MESSAGE
                    else -> null
                }
                editProNameError = error
                if (error == null) {
                    val targetId = selectedProfessional.id
                    proNameBeingSaved = trimmed
                    host.execute {
                        try {
                            // Sobrevive ao giro enquanto grava; na tela recriada, proNameBeingSaved preserva o que foi digitado depois.
                            finishDespiteRotation {
                                db.withTransaction {
                                    val latest = dao.professional(targetId)
                                        ?: throw FeedbackNotice(PROFESSIONAL_DELETED_ERROR_MESSAGE)
                                    if (hasDuplicateProfessionalName(trimmed, dao.allProfessionals(), excludingId = targetId)) {
                                        throw FeedbackNotice(DUPLICATE_PROFESSIONAL_NAME_MESSAGE)
                                    }
                                    dao.saveProfessional(latest.copy(name = trimmed))
                                }
                            }
                        } catch (error: Exception) {
                            if (error !is CancellationException) {
                                updateScreenAfterSave {
                                    if (selectedProfessionalId == targetId && proNameBeingSaved == trimmed) {
                                        proNameBeingSaved = null
                                    }
                                }
                            }
                            throw error
                        }
                        updateScreenAfterSave {
                            if (selectedProfessionalId == targetId) {
                                lastSavedProName = trimmed
                                proNameBeingSaved = null
                                if (editProName.trim() == trimmed) {
                                    editProName = trimmed
                                }
                            }
                        }
                        "Profissional salvo."
                    }
                    true
                } else {
                    false
                }
            },
            onToggleActive = { active ->
                saveProfessionalActive(selectedProfessional.id, active = active, force = active)
            },
            onToggleService = { svcId, checked ->
                val updated = if (checked) selectedProServiceIds + svcId else selectedProServiceIds - svcId
                editProServiceIdsJson = encodeIdSet(updated)
                editProServicesDirty = true
            },
            onSaveServices = {
                val targetId = selectedProfessional.id
                val idsToSave = decodedEditProServiceIds
                // Enquanto grava, a escolha conta como mudança: se girar no meio, a tela recriada compara com o que chegar do banco.
                editProServicesDirty = true
                proServicesJustSavedJson = null
                proServicesSaveInFlight = true
                host.execute {
                    try {
                        // Sobrevive ao giro enquanto grava. Lê de volta na mesma transação: serviço apagado no meio não é gravado e
                        // não pode ficar sendo esperado.
                        val (savedIds, linkGap) = finishDespiteRotation {
                            db.withTransaction {
                                if (dao.professional(targetId) == null) throw FeedbackNotice(PROFESSIONAL_DELETED_ERROR_MESSAGE)
                                val linkGapBefore = currentRobotLinkGap(db)
                                replaceServicesForProfessional(db, targetId, idsToSave)
                                dao.professionalServicesForProfessional(targetId).map { it.serviceId } to newRobotLinkGap(db, linkGapBefore)
                            }
                        }
                        updateScreenAfterSave {
                            if (selectedProfessionalId == targetId) {
                                proServicesJustSavedJson = encodeIdSet(savedIds)
                                editProServiceIdsJson = encodeIdSet(savedIds)
                                editProServicesDirty = false
                            }
                        }
                        savedOrWarn("Serviços do profissional salvos.", linkGap)
                    } finally {
                        updateScreenAfterSave { proServicesSaveInFlight = false }
                    }
                }
            },
            onUnsavedScheduleChange = { dirty ->
                if (hasUnsavedProSchedule != dirty) hasUnsavedProSchedule = dirty
            },
            onScheduleActionInFlightChange = { inFlight ->
                if (teamScheduleActionInFlight != inFlight) teamScheduleActionInFlight = inFlight
            },
            onBack = { requestCloseProfessionalDetail() },
        )
    } else if (!clearForSectionRequest && selectedProfessionalId != null && !data.professionalsLoaded) {
        Box(Modifier.fillMaxSize())
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(scroll)
                .padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            TabHeader(
                overline = "Serviços e equipe",
                title = "Salão",
                onOpenInstalacao = host::openInstalacao,
                instalacaoEnabled = !host.busy,
            )

            // TabHeader tem bottom = 8.dp e SectionHeader tem top = 16.dp (total 24.dp) e bottom = 8.dp até o cartão.
            SectionHeader(
                title = "Serviços",
                actionLabel = "+ Adicionar",
                actionContentDescription = "Adicionar serviço",
                onAction = {
                    if (!host.busy) {
                        editingServiceId = null
                        selectedSuggestionName = null
                        pendingNewServiceId = UUID.randomUUID().toString()
                        savingServiceId = null
                        savingServiceUnchanged = false
                        serviceName = ""
                        serviceDuration = DEFAULT_NEW_SERVICE_DURATION
                        servicePrice = DEFAULT_NEW_SERVICE_PRICE
                        serviceProfessionalIdsJson = encodeIdSet(professionals.filter { it.active }.map { it.id })
                        serviceProfessionalsDirty = false
                        serviceNameError = null
                        serviceDurationError = false
                        servicePriceError = null
                        serviceSheetError = null
                        serviceSheetNotice = null
                        confirmDeactivateServiceId = null
                        confirmDiscardServiceSheet = false
                        serviceSheetOpen = true
                    }
                },
                enabled = !host.busy,
            )

            val servicesWithoutActivePro = remember(
                services,
                professionals,
                data.professionalServices,
                data.professionalsLoaded,
                data.professionalServicesLoaded,
            ) {
                if (!data.professionalsLoaded || !data.professionalServicesLoaded) {
                    emptySet()
                } else {
                    val activeProIds = professionals.asSequence()
                        .filter { it.active }
                        .mapTo(HashSet()) { it.id }
                    val coveredServiceIds = data.professionalServices.asSequence()
                        .filter { it.serviceId.isNotBlank() && it.professionalId in activeProIds }
                        .mapTo(HashSet()) { it.serviceId }
                    services.asSequence()
                        .filter { it.active && it.id !in coveredServiceIds }
                        .mapTo(HashSet()) { it.id }
                }
            }

            if (!data.servicesLoaded) {
                EmptySectionCard(message = "Carregando…", liveRegion = LiveRegionMode.Polite)
            } else if (services.isEmpty()) {
                EmptySectionCard(
                    message = "Nenhum serviço ainda. Toque em + Adicionar e escolha um dos mais comuns.",
                )
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        services.forEachIndexed { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            val noActiveProfessional = item.id in servicesWithoutActivePro
                            ServiceRow(
                                service = item,
                                noActiveProfessional = noActiveProfessional,
                                onClick = {
                                    if (!host.busy) {
                                        editingServiceId = item.id
                                        selectedSuggestionName = null
                                        savingServiceId = null
                                        savingServiceUnchanged = false
                                        serviceName = item.name
                                        serviceDuration = item.durationMinutes.toString()
                                        servicePrice = formatPriceInput(item.priceCents)
                                        serviceProfessionalIdsJson = encodeIdSet(
                                            data.professionalServices.filter { it.serviceId == item.id }.map { it.professionalId },
                                        )
                                        serviceProfessionalsDirty = false
                                        serviceNameError = null
                                        serviceDurationError = false
                                        servicePriceError = null
                                        serviceSheetError = null
                                        serviceSheetNotice = null
                                        confirmDeactivateServiceId = null
                                        confirmDiscardServiceSheet = false
                                        serviceSheetOpen = true
                                    }
                                },
                                enabled = !host.busy,
                            )
                        }
                    }
                }
            }

            // 8.dp + 16.dp de top interno do SectionHeader = 24.dp entre seções.
            Spacer(Modifier.height(8.dp))

            SectionHeader(
                title = "Equipe",
                actionLabel = "+ Adicionar",
                actionContentDescription = "Adicionar profissional",
                onAction = {
                    if (!host.busy) {
                        newProName = ""
                        newProServiceIdsJson = encodeIdSet(services.map { it.id })
                        newProServicesDirty = false
                        pendingNewProId = UUID.randomUUID().toString()
                        savingNewProId = null
                        newProNameError = null
                        newProSaveError = null
                        confirmDiscardNewProSheet = false
                        newProSheetOpen = true
                    }
                },
                modifier = Modifier.onGloballyPositioned {
                    equipeTop = it.positionInParent().y.toInt()
                    equipeTopServicesCount = services.size
                },
                enabled = !host.busy,
            )

            val professionalsWithoutActiveService = remember(
                services,
                professionals,
                data.professionalServices,
                data.servicesLoaded,
                data.professionalServicesLoaded,
            ) {
                if (!data.servicesLoaded || !data.professionalServicesLoaded) {
                    emptySet()
                } else {
                    val activeServiceIds = services.asSequence()
                        .filter { it.active }
                        .mapTo(HashSet()) { it.id }
                    val coveredProIds = data.professionalServices.asSequence()
                        .filter { it.serviceId in activeServiceIds }
                        .mapTo(HashSet()) { it.professionalId }
                    professionals.asSequence()
                        .filter { it.id !in coveredProIds }
                        .mapTo(HashSet()) { it.id }
                }
            }
            if (!data.professionalsLoaded) {
                EmptySectionCard(message = "Carregando…", liveRegion = LiveRegionMode.Polite)
            } else if (professionals.isEmpty()) {
                EmptySectionCard(
                    message = "Nenhum profissional cadastrado ainda. Toque em + Adicionar para começar.",
                )
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        professionals.forEachIndexed { index, person ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            val scheduleSummary = remember(person.id, data.workingHours, data.workingHoursLoaded) {
                                if (!data.workingHoursLoaded) {
                                    "Carregando…"
                                } else {
                                    formatWorkingHoursSummary(person.id, data.workingHours)
                                }
                            }
                            val hasNoServices = person.id in professionalsWithoutActiveService
                            ProfessionalRow(
                                professional = person,
                                scheduleSummary = scheduleSummary,
                                hasNoServices = hasNoServices,
                                onClick = {
                                    if (!host.busy) {
                                        selectedProfessionalId = person.id
                                        editProName = person.name
                                        lastSavedProName = person.name
                                        proNameBeingSaved = null
                                        editProNameError = null
                                        editProServiceIdsJson = encodeIdSet(
                                            data.professionalServices.filter { it.professionalId == person.id }.map { it.serviceId },
                                        )
                                        editProServicesDirty = false
                                        proServicesJustSavedJson = null
                                        confirmDeactivateProId = null
                                        hasUnsavedProSchedule = false
                                        confirmDiscardProDetail = false
                                    }
                                },
                                enabled = !host.busy,
                            )
                        }
                    }
                }
            }

            // 24.dp entre o cartão Equipe e a caixa de dica (telas-medidas.md: 584 - 560).
            Spacer(Modifier.height(24.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = "Toque em alguém da equipe para mudar dias, horários e folgas.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }

            Spacer(Modifier.height(24.dp))

            Text(
                text = "Agenda",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )

            Spacer(Modifier.height(8.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .toggleable(
                            value = permitirEncaixe,
                            role = Role.Switch,
                            onValueChange = setPermitirEncaixe,
                        )
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Permitir encaixe",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Deixa marcar em qualquer horário livre, fora da grade do robô.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = permitirEncaixe,
                        onCheckedChange = null,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    if (serviceSheetOpen && !clearForSectionRequest) {
        val busyNow by rememberUpdatedState(host.busy)
        val hasUnsavedServiceNow by rememberUpdatedState(hasUnsavedServiceChanges)
        val closeSheet = {
            if (canDismissBarbeariaSheet(busyNow)) {
                savingServiceId = null
                savingServiceUnchanged = false
                savingServiceInFlight = false
                togglingServiceId = null
                serviceSheetOpen = false
                serviceSheetError = null
                serviceSheetNotice = null
                confirmDeactivateServiceId = null
                confirmDiscardServiceSheet = false
                pendingSectionScrollOnDiscard = false
            }
        }
        val requestCloseSheet = {
            if (canDismissBarbeariaSheet(busyNow)) {
                if (hasUnsavedServiceNow) {
                    confirmDiscardServiceSheet = true
                } else {
                    closeSheet()
                }
            }
        }
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { target ->
                when {
                    target != SheetValue.Hidden -> true
                    !canDismissBarbeariaSheet(busyNow) -> false
                    hasUnsavedServiceNow -> {
                        confirmDiscardServiceSheet = true
                        false
                    }
                    else -> true
                }
            },
        )
        val fechamento = rememberFechamentoDaFolha(
            sheetState = sheetState,
            podeFechar = canDismissBarbeariaSheet(host.busy),
            onFechar = closeSheet,
            podeFecharAoVivo = { canDismissBarbeariaSheet(busyNow || executionState?.busy == true) },
        )
        ModalBottomSheet(
            onDismissRequest = fechamento.aoDispensar,
            modifier = Modifier.topoLivreDaFolha(),
            sheetState = sheetState,
            properties = FolhaSemVoltarProprio,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            VoltarDaFolha(
                fechamento = fechamento,
                passoAnterior = if (hasUnsavedServiceChanges) {
                    { confirmDiscardServiceSheet = true }
                } else {
                    null
                },
            )
            val serviceScroll = rememberScrollState()
            val serviceErrorScroll = rememberRolagemDeErro(serviceScroll)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .areaDeErro(serviceErrorScroll)
                    .verticalScroll(serviceScroll)
                    .ladosLivres()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = if (editingServiceId == null) "Novo serviço" else "Editar serviço",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                if (editingServiceId == null) {
                    val serviceSuggestions = remember(services) {
                        salonServiceSuggestions(services.map { it.name })
                    }
                    if (serviceSuggestions.isNotEmpty()) {
                        ServiceSuggestionsStrip(
                            suggestions = serviceSuggestions,
                            selectedName = selectedSuggestionName,
                            enabled = !host.busy,
                            onSelect = { suggestion ->
                                clearSavingServiceAfterEdit()
                                selectedSuggestionName = suggestion.name
                                serviceName = suggestion.name
                                serviceDuration = suggestion.durationMinutes.toString()
                                servicePrice = ""
                                serviceNameError = null
                                serviceDurationError = false
                                servicePriceError = null
                            },
                        )
                    }
                }

                // readOnly (e não enabled = false) trava edição durante a gravação sem tirar o foco nem piscar cor.
                OutlinedTextField(
                    value = serviceName,
                    onValueChange = {
                        clearSavingServiceAfterEdit()
                        serviceName = limitCatalogName(it)
                        selectedSuggestionName = null
                        if (serviceNameError != null) serviceNameError = null
                        serviceSheetError = null
                        serviceSheetNotice = null
                    },
                    readOnly = host.busy,
                    label = { Text("Nome do serviço") },
                    singleLine = true,
                    isError = serviceNameError != null,
                    supportingText = serviceNameError?.let { message ->
                        {
                            Text(
                                text = message,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth().campoDeErro(serviceErrorScroll, "nome"),
                )

                OutlinedTextField(
                    value = serviceDuration,
                    onValueChange = {
                        clearSavingServiceAfterEdit()
                        serviceDuration = it
                        if (serviceDurationError && parseDurationMinutes(it) != null) serviceDurationError = false
                        serviceSheetError = null
                        serviceSheetNotice = null
                    },
                    readOnly = host.busy,
                    label = { Text("Duração em minutos") },
                    singleLine = true,
                    isError = serviceDurationError,
                    supportingText = if (serviceDurationError) {
                        {
                            Text(
                                text = "Informe um valor entre 1 e 1440 minutos.",
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                            )
                        }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth().campoDeErro(serviceErrorScroll, "duracao"),
                )

                OutlinedTextField(
                    value = servicePrice,
                    onValueChange = {
                        clearSavingServiceAfterEdit()
                        servicePrice = it
                        if (servicePriceError != null) {
                            servicePriceError = servicePriceErrorMessage(it)
                        }
                        serviceSheetError = null
                        serviceSheetNotice = null
                    },
                    readOnly = host.busy,
                    label = { Text("Preço em reais") },
                    prefix = { Text("R$ ") },
                    singleLine = true,
                    isError = servicePriceError != null,
                    supportingText = servicePriceError?.let { message ->
                        {
                            Text(
                                text = message,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth().campoDeErro(serviceErrorScroll, "preco"),
                )

                val selectedServiceProIds = decodedServiceProIds
                // Novo serviço espera serviços e equipe chegarem (para fechar se já gravou e não apagar vínculos ao editar).
                val linksReady = data.servicesLoaded && data.professionalsLoaded && (editingServiceId == null || data.professionalServicesLoaded)
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Quem faz este serviço",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!data.professionalsLoaded) {
                        Text(
                            text = "Carregando…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (professionals.isEmpty()) {
                        Text(
                            text = "Nenhum profissional cadastrado ainda.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        professionals.forEach { person ->
                            val checked = person.id in selectedServiceProIds
                            CheckableOptionRow(
                                label = person.name,
                                badge = if (!person.active) "Pausado" else null,
                                checked = checked,
                                enabled = !host.busy && linksReady,
                                onCheckedChange = { isChecked ->
                                    clearSavingServiceAfterEdit()
                                    val updated = if (isChecked) selectedServiceProIds + person.id else selectedServiceProIds - person.id
                                    serviceProfessionalIdsJson = encodeIdSet(updated)
                                    serviceProfessionalsDirty = true
                                },
                            )
                        }
                        if (linksReady && professionals.none { it.active && it.id in selectedServiceProIds }) {
                            Text(
                                text = "Ninguém faz este serviço — o robô não oferece",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }

                if (editingService != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .toggleable(
                                value = editingService.active,
                                enabled = !host.busy,
                                role = Role.Switch,
                                onValueChange = { active ->
                                    saveServiceActive(editingService.id, active = active, force = active)
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Serviço ativo",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (editingService.active) {
                                    "Aparece para novos agendamentos."
                                } else {
                                    "Desativado para novos agendamentos. Os já marcados continuam valendo."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = editingService.active,
                            enabled = !host.busy,
                            onCheckedChange = null,
                        )
                    }
                }

                val sheetError = serviceSheetError?.takeIf { it.isNotBlank() }
                val sheetNotice = serviceSheetNotice?.takeIf { it.isNotBlank() }
                if (sheetError != null) {
                    Text(
                        text = sheetError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                } else if (sheetNotice != null) {
                    Text(
                        text = sheetNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = BarberColors.OkText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }

                Button(
                    enabled = !host.busy && linksReady,
                    onClick = {
                        val trimmedName = serviceName.trim()
                        val parsedDuration = parseDurationMinutes(serviceDuration)
                        val parsedCents = parsePriceCents(servicePrice)
                        val nameError = when {
                            !hasCatalogNameText(trimmedName) -> SERVICE_NAME_REQUIRED_MESSAGE
                            hasDuplicateServiceName(trimmedName, services, excludingId = editingServiceId) ->
                                DUPLICATE_SERVICE_NAME_MESSAGE
                            else -> null
                        }
                        val priceError = servicePriceErrorMessage(servicePrice)
                        serviceNameError = nameError
                        serviceDurationError = parsedDuration == null
                        servicePriceError = priceError
                        serviceSheetError = null
                        serviceSheetNotice = null
                        if (nameError == null && parsedDuration != null && parsedCents != null && priceError == null) {
                            val existingId = editingServiceId
                            val targetId = existingId ?: pendingNewServiceId
                            val selectedProIds = decodedServiceProIds
                            val currentService = existingId?.let { id -> services.find { it.id == id } }
                            val unchangedExistingService = existingId != null &&
                                currentService != null &&
                                currentService.name == trimmedName &&
                                currentService.durationMinutes == parsedDuration &&
                                currentService.priceCents == parsedCents &&
                                savedServiceProfessionalIds == selectedProIds
                            savingServiceId = targetId
                            savingServiceIsNew = existingId == null
                            savingServiceName = trimmedName
                            savingServiceDuration = parsedDuration
                            savingServicePrice = parsedCents
                            savingServiceProfessionalIdsJson = encodeIdSet(selectedProIds)
                            savingServiceUnchanged = unchangedExistingService
                            togglingServiceId = null
                            savingServiceFailureSeq = executionState?.failureSeq ?: 0
                            savingServiceInFlight = true
                            host.execute {
                                var priceChangeNotice: String? = null
                                var linkGap: String? = null
                                val result = runInsideOverlay(onError = {
                                    savingServiceInFlight = false
                                    savingServiceUnchanged = false
                                    savingServiceId = null
                                    serviceSheetNotice = null
                                    serviceSheetError = it
                                }) {
                                    // Sobrevive ao giro enquanto grava; na tela recriada, savingServiceId fecha a folha quando o serviço chegar.
                                    val (insertResult, futureCount, newLinkGap) = finishDespiteRotation {
                                        if (existingId == null) {
                                            val (resultStatus, gap) = insertNewServiceIfAbsent(
                                                db = db,
                                                service = ServiceEntity(targetId, trimmedName, parsedDuration, parsedCents, active = true),
                                                professionalIds = selectedProIds,
                                            )
                                            Triple(resultStatus, 0, gap)
                                        } else {
                                            db.withTransaction {
                                                // Editar não pode reativar um serviço que o dono desativou nem recriar um já apagado.
                                                val previous = dao.service(existingId)
                                                    ?: throw FeedbackNotice(SERVICE_DELETED_ERROR_MESSAGE)
                                                if (hasDuplicateServiceName(trimmedName, dao.allServices(), excludingId = existingId)) {
                                                    throw FeedbackNotice(DUPLICATE_SERVICE_NAME_MESSAGE)
                                                }
                                                val active = previous.active
                                                // Sem exigir preço anterior > 0: em 35 → 0 → 40 os horários guardados a 35 continuam a 35 e o aviso vale.
                                                val nowEpochMs = barbeariaNowEpochMs()
                                                val frozenCount = if (previous.priceCents != parsedCents) {
                                                    countFutureFrozenPriceAppointmentsForService(
                                                        serviceId = targetId,
                                                        appointments = dao.futureConfirmedAppointments(nowEpochMs),
                                                        nowEpochMs = nowEpochMs,
                                                        newPriceCents = parsedCents,
                                                    )
                                                } else {
                                                    0
                                                }
                                                val linkGapBefore = currentRobotLinkGap(db)
                                                saveServiceWithProfessionals(
                                                    db = db,
                                                    service = ServiceEntity(targetId, trimmedName, parsedDuration, parsedCents, active),
                                                    professionalIds = selectedProIds,
                                                )
                                                Triple(NewEntityInsertResult.Saved, frozenCount, newRobotLinkGap(db, linkGapBefore))
                                            }
                                        }
                                    }
                                    if (insertResult == NewEntityInsertResult.IdConflict) {
                                        updateScreenAfterSave {
                                            if (pendingNewServiceId == targetId) {
                                                pendingNewServiceId = UUID.randomUUID().toString()
                                            }
                                        }
                                        throw FeedbackNotice(NEW_SERVICE_ID_CONFLICT_MESSAGE)
                                    }
                                    linkGap = newLinkGap
                                    if (futureCount > 0) {
                                        priceChangeNotice = servicePriceChangedWithFutureAppointmentsMessage(futureCount)
                                    }
                                    updateScreenAfterSave {
                                        if (existingId == null) pendingNewServiceId = UUID.randomUUID().toString()
                                        savingServiceInFlight = false
                                        savingServiceUnchanged = false
                                        togglingServiceId = null
                                        savingServiceId = null
                                        serviceSheetOpen = false
                                        editingServiceId = null
                                        selectedSuggestionName = null
                                        serviceName = ""
                                        serviceDuration = DEFAULT_NEW_SERVICE_DURATION
                                        servicePrice = DEFAULT_NEW_SERVICE_PRICE
                                        serviceProfessionalIdsJson = "[]"
                                        serviceProfessionalsDirty = false
                                        serviceNameError = null
                                        serviceDurationError = false
                                        servicePriceError = null
                                        serviceSheetError = null
                                        serviceSheetNotice = null
                                        confirmDeactivateServiceId = null
                                        confirmDiscardServiceSheet = false
                                    }
                                    "Serviço salvo."
                                }
                                priceChangeNotice?.let { throw FeedbackNotice(listOfNotNull(it, linkGap).joinToString(" ")) }
                                savedOrWarn(result, linkGap)
                            }
                        } else {
                            val firstErrorField = when {
                                nameError != null -> "nome"
                                parsedDuration == null -> "duracao"
                                else -> "preco"
                            }
                            serviceErrorScroll.mostrar(firstErrorField)
                        }
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(
                        text = if (editingServiceId == null) "Adicionar serviço" else "Salvar serviço",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                TextButton(
                    enabled = !host.busy,
                    onClick = requestCloseSheet,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (newProSheetOpen && !clearForSectionRequest) {
        val busyNow by rememberUpdatedState(host.busy)
        val hasUnsavedNewProNow by rememberUpdatedState(hasUnsavedNewProChanges)
        val closeSheet = {
            if (canDismissBarbeariaSheet(busyNow)) {
                savingNewProId = null
                newProSheetOpen = false
                newProSaveError = null
                confirmDiscardNewProSheet = false
                pendingSectionScrollOnDiscard = false
            }
        }
        val requestCloseSheet = {
            if (canDismissBarbeariaSheet(busyNow)) {
                if (hasUnsavedNewProNow) {
                    confirmDiscardNewProSheet = true
                } else {
                    closeSheet()
                }
            }
        }
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { target ->
                when {
                    target != SheetValue.Hidden -> true
                    !canDismissBarbeariaSheet(busyNow) -> false
                    hasUnsavedNewProNow -> {
                        confirmDiscardNewProSheet = true
                        false
                    }
                    else -> true
                }
            },
        )
        val fechamento = rememberFechamentoDaFolha(
            sheetState = sheetState,
            podeFechar = canDismissBarbeariaSheet(host.busy),
            onFechar = closeSheet,
            podeFecharAoVivo = { canDismissBarbeariaSheet(busyNow || executionState?.busy == true) },
        )
        ModalBottomSheet(
            onDismissRequest = fechamento.aoDispensar,
            modifier = Modifier.topoLivreDaFolha(),
            sheetState = sheetState,
            properties = FolhaSemVoltarProprio,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            VoltarDaFolha(
                fechamento = fechamento,
                passoAnterior = if (hasUnsavedNewProChanges) {
                    { confirmDiscardNewProSheet = true }
                } else {
                    null
                },
            )
            val newProScroll = rememberScrollState()
            val newProErrorScroll = rememberRolagemDeErro(newProScroll)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .areaDeErro(newProErrorScroll)
                    .verticalScroll(newProScroll)
                    .ladosLivres()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val density = LocalDensity.current
                    val measurer = rememberTextMeasurer()
                    val baseStyle = MaterialTheme.typography.headlineSmall
                    val availablePx = constraints.maxWidth
                    val titleStyle = remember(baseStyle, availablePx, density, measurer) {
                        estiloSemPartirPalavra("Novo profissional", baseStyle, availablePx, measurer)
                    }
                    Text(
                        text = "Novo profissional",
                        style = titleStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                OutlinedTextField(
                    value = newProName,
                    onValueChange = {
                        clearSavingNewProAfterEdit()
                        newProName = limitCatalogName(it)
                        if (newProNameError != null) newProNameError = null
                        newProSaveError = null
                    },
                    readOnly = host.busy,
                    label = { Text("Nome do profissional") },
                    singleLine = true,
                    isError = newProNameError != null,
                    supportingText = newProNameError?.let { message ->
                        {
                            Text(
                                text = message,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth().campoDeErro(newProErrorScroll, "nome"),
                )

                val selectedNewProServiceIds = decodedNewProServiceIds
                // Novo profissional espera serviços e equipe chegarem (para não gravar com zero vínculos nem antes de fechar se já gravou).
                val newProLinksReady = data.servicesLoaded && data.professionalsLoaded
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Serviços que faz",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!data.servicesLoaded) {
                        Text(
                            text = "Carregando…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (services.isEmpty()) {
                        Text(
                            text = "Nenhum serviço cadastrado ainda.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        services.forEach { service ->
                            val checked = service.id in selectedNewProServiceIds
                            CheckableOptionRow(
                                label = service.name,
                                badge = if (!service.active) "Inativo" else null,
                                checked = checked,
                                enabled = !host.busy && newProLinksReady,
                                onCheckedChange = { isChecked ->
                                    clearSavingNewProAfterEdit()
                                    val updated = if (isChecked) selectedNewProServiceIds + service.id else selectedNewProServiceIds - service.id
                                    newProServiceIdsJson = encodeIdSet(updated)
                                    newProServicesDirty = true
                                },
                            )
                        }
                        if (newProLinksReady && services.none { it.active && it.id in selectedNewProServiceIds }) {
                            Text(
                                text = "Não faz nenhum serviço ainda",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
                newProSaveError?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }

                Button(
                    enabled = !host.busy && newProLinksReady,
                    onClick = {
                        val trimmed = newProName.trim()
                        val error = when {
                            !hasCatalogNameText(trimmed) -> PROFESSIONAL_NAME_REQUIRED_MESSAGE
                            hasDuplicateProfessionalName(trimmed, professionals) ->
                                DUPLICATE_PROFESSIONAL_NAME_MESSAGE
                            else -> null
                        }
                        newProNameError = error
                        newProSaveError = null
                        if (error == null) {
                            val selectedServiceIds = decodedNewProServiceIds
                            val targetId = pendingNewProId
                            savingNewProFailureSeq = executionState?.failureSeq ?: 0
                            savingNewProId = targetId
                            host.execute {
                                runInsideOverlay(onError = {
                                    savingNewProId = null
                                    newProSaveError = it
                                }) {
                                    // Sobrevive ao giro enquanto grava; na tela recriada, savingNewProId fecha a folha quando o profissional chegar.
                                    val insertResult = finishDespiteRotation {
                                        insertNewProfessionalIfAbsent(
                                            db = db,
                                            professional = ProfessionalEntity(targetId, trimmed, active = true),
                                            serviceIds = selectedServiceIds,
                                        )
                                    }
                                    if (insertResult == NewEntityInsertResult.IdConflict) {
                                        updateScreenAfterSave {
                                            if (pendingNewProId == targetId) {
                                                pendingNewProId = UUID.randomUUID().toString()
                                            }
                                        }
                                        throw FeedbackNotice(NEW_PROFESSIONAL_ID_CONFLICT_MESSAGE)
                                    }
                                    updateScreenAfterSave {
                                        pendingNewProId = UUID.randomUUID().toString()
                                        savingNewProId = null
                                        newProSheetOpen = false
                                        newProName = ""
                                        newProServiceIdsJson = "[]"
                                        newProServicesDirty = false
                                        newProNameError = null
                                        newProSaveError = null
                                        confirmDiscardNewProSheet = false
                                    }
                                    "Cadastro salvo. Toque no nome para configurar o expediente."
                                }
                            }
                        } else {
                            newProErrorScroll.mostrar("nome")
                        }
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text("Adicionar profissional", style = MaterialTheme.typography.titleMedium)
                }

                TextButton(
                    enabled = !host.busy,
                    onClick = requestCloseSheet,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (confirmDeactivateService != null && serviceSheetOpen && !clearForSectionRequest) {
        AlertDialog(
            onDismissRequest = { confirmDeactivateServiceId = null },
            title = { BarbeariaDialogTitleText("Desativar serviço?") },
            text = {
                Text(
                    text = deactivateWithFutureAppointmentsMessage(
                        name = confirmDeactivateService.name,
                        futureCount = confirmDeactivateServiceCount,
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !host.busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val target = confirmDeactivateService
                        confirmDeactivateServiceId = null
                        saveServiceActive(target.id, active = false, force = true)
                    },
                ) {
                    BarbeariaDialogButtonText("Desativar")
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { confirmDeactivateServiceId = null },
                ) {
                    BarbeariaDialogButtonText("Cancelar")
                }
            },
        )
    }

    if (confirmDeactivatePro != null && selectedProfessional?.id == confirmDeactivatePro.id && !clearForSectionRequest) {
        AlertDialog(
            onDismissRequest = { confirmDeactivateProId = null },
            title = { BarbeariaDialogTitleText("Desativar profissional?") },
            text = {
                Text(
                    text = deactivateWithFutureAppointmentsMessage(
                        name = confirmDeactivatePro.name,
                        futureCount = confirmDeactivateProCount,
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !host.busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val target = confirmDeactivatePro
                        confirmDeactivateProId = null
                        saveProfessionalActive(target.id, active = false, force = true)
                    },
                ) {
                    BarbeariaDialogButtonText("Desativar")
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { confirmDeactivateProId = null },
                ) {
                    BarbeariaDialogButtonText("Cancelar")
                }
            },
        )
    }

    if (confirmDiscardServiceSheet && serviceSheetOpen && !clearForSectionRequest) {
        ConfirmDiscardChangesDialog(
            busy = host.busy,
            onContinueEditing = {
                confirmDiscardServiceSheet = false
                pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (canDismissBarbeariaSheet(host.busy)) {
                    val shouldScroll = pendingSectionScrollOnDiscard
                    pendingSectionScrollOnDiscard = false
                    savingServiceId = null
                    savingServiceUnchanged = false
                    savingServiceInFlight = false
                    togglingServiceId = null
                    confirmDiscardServiceSheet = false
                    serviceSheetOpen = false
                    serviceSheetError = null
                    serviceSheetNotice = null
                    confirmDeactivateServiceId = null
                    if (shouldScroll) {
                        pendingInitialScroll = true
                    }
                }
            },
        )
    }

    if (confirmDiscardNewProSheet && newProSheetOpen && !clearForSectionRequest) {
        ConfirmDiscardChangesDialog(
            busy = host.busy,
            onContinueEditing = {
                confirmDiscardNewProSheet = false
                pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (canDismissBarbeariaSheet(host.busy)) {
                    val shouldScroll = pendingSectionScrollOnDiscard
                    pendingSectionScrollOnDiscard = false
                    savingNewProId = null
                    confirmDiscardNewProSheet = false
                    newProSheetOpen = false
                    newProSaveError = null
                    if (shouldScroll) {
                        pendingInitialScroll = true
                    }
                }
            },
        )
    }

    if (confirmDiscardProDetail && selectedProfessional != null && !clearForSectionRequest) {
        ConfirmDiscardChangesDialog(
            busy = host.busy,
            onContinueEditing = {
                confirmDiscardProDetail = false
                pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (!host.busy) {
                    val shouldScroll = pendingSectionScrollOnDiscard
                    pendingSectionScrollOnDiscard = false
                    closeProfessionalDetail()
                    if (shouldScroll) {
                        pendingInitialScroll = true
                    }
                }
            },
        )
    }
}

@Composable
private fun ConfirmDiscardChangesDialog(
    busy: Boolean,
    onContinueEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onContinueEditing,
        title = { BarbeariaDialogTitleText("Sair sem salvar?") },
        text = {
            Text(
                text = "Você fez alterações que ainda não foram salvas. Se sair agora, elas serão perdidas.",
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = onDiscard,
            ) {
                BarbeariaDialogButtonText("Sair sem salvar")
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onContinueEditing,
            ) {
                BarbeariaDialogButtonText("Continuar editando")
            }
        },
    )
}

@Composable
private fun BarbeariaDialogTitleText(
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
private fun BarbeariaDialogButtonText(text: String) {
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

@Composable
private fun ProfessionalDetailView(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    professional: ProfessionalEntity,
    editName: String,
    nameError: String?,
    selectedServiceIds: Set<String>,
    backBlocked: Boolean,
    onNameChange: (String) -> Unit,
    onSaveName: () -> Boolean,
    onToggleActive: (Boolean) -> Unit,
    onToggleService: (String, Boolean) -> Unit,
    onSaveServices: () -> Unit,
    onUnsavedScheduleChange: (Boolean) -> Unit,
    onScheduleActionInFlightChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val detailScroll = rememberScrollState()
    val detailErrorScroll = rememberRolagemDeErro(detailScroll)
    Column(Modifier.fillMaxSize()) {
        SubHeader(title = professional.name, onBack = onBack, backEnabled = !backBlocked)
        ScreenColumn(Modifier.areaDeErro(detailErrorScroll), detailScroll) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = onNameChange,
                        label = { Text("Nome do profissional") },
                        singleLine = true,
                        isError = nameError != null,
                        supportingText = nameError?.let { message ->
                            {
                                Text(
                                    text = message,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth().campoDeErro(detailErrorScroll, "nome"),
                    )

                    Button(
                        enabled = !host.busy,
                        onClick = {
                            if (!onSaveName()) {
                                detailErrorScroll.mostrar("nome")
                            }
                        },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("Salvar nome", style = MaterialTheme.typography.labelLarge)
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    val statusProfissionalTexto = if (professional.active) {
                        "Disponível para novos agendamentos."
                    } else {
                        "Pausado para novos agendamentos. Os já marcados continuam valendo."
                    }
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .toggleable(
                                value = professional.active,
                                enabled = !host.busy,
                                role = Role.Switch,
                                onValueChange = onToggleActive,
                            ),
                    ) {
                        val density = LocalDensity.current
                        val measurer = rememberTextMeasurer()
                        val titleBase = MaterialTheme.typography.titleMedium
                        val bodyBase = MaterialTheme.typography.bodySmall
                        val availablePx = constraints.maxWidth
                        val titleStyle = remember(titleBase, availablePx, density, measurer) {
                            estiloSemPartirPalavra("Aceita novas reservas", titleBase, availablePx, measurer)
                        }
                        val bodyStyle = remember(statusProfissionalTexto, bodyBase, availablePx, density, measurer) {
                            estiloSemPartirPalavra(statusProfissionalTexto, bodyBase, availablePx, measurer)
                        }
                        AoLadoOuEmbaixo(
                            principal = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Aceita novas reservas",
                                        style = titleStyle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = statusProfissionalTexto,
                                        style = bodyStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            lateral = {
                                Switch(
                                    checked = professional.active,
                                    enabled = !host.busy,
                                    onCheckedChange = null,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            vao = 12.dp,
                            vaoEmbaixo = 8.dp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Serviços que faz",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!data.servicesLoaded) {
                        Text(
                            text = "Carregando…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (data.services.isEmpty()) {
                        Text(
                            text = "Nenhum serviço cadastrado ainda.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        data.services.forEach { service ->
                            CheckableOptionRow(
                                label = service.name,
                                badge = if (!service.active) "Inativo" else null,
                                checked = service.id in selectedServiceIds,
                                enabled = !host.busy && data.servicesLoaded && data.professionalServicesLoaded,
                                onCheckedChange = { checked -> onToggleService(service.id, checked) },
                            )
                        }
                        if (data.servicesLoaded && data.professionalServicesLoaded && data.services.none { it.active && it.id in selectedServiceIds }) {
                            Text(
                                text = "Não faz nenhum serviço ainda",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        Button(
                            enabled = !host.busy && data.servicesLoaded && data.professionalServicesLoaded,
                            onClick = onSaveServices,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Salvar serviços", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            key(professional.id) {
                TeamSchedulePanel(
                    db = db,
                    professionals = data.professionals,
                    zone = data.zone,
                    busy = host.busy,
                    execute = host.execute,
                    initialProfessionalId = professional.id,
                    onUnsavedChangesChange = onUnsavedScheduleChange,
                    onActionInFlightChange = onScheduleActionInFlightChange,
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    actionContentDescription: String? = null,
    enabled: Boolean = true,
) {
    // 16.dp acima + 24.dp do texto + 8.dp abaixo = 48.dp de alvo de toque, deixando exatamente 8.dp até o cartão.
    AoLadoOuEmbaixo(
        principal = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(top = 16.dp, bottom = 8.dp)
                    .semantics { heading() },
            )
        },
        lateral = {
            TextButton(
                onClick = { if (enabled) onAction() },
                enabled = enabled,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .let { base ->
                        if (actionContentDescription != null) {
                            base.semantics { contentDescription = actionContentDescription }
                        } else {
                            base
                        }
                    },
                contentPadding = PaddingValues(start = 12.dp, top = 16.dp, end = 0.dp, bottom = 8.dp),
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        modifier = modifier.fillMaxWidth(),
        recuoEmbaixo = (-12).dp,
        alinhamento = Alignment.Bottom,
    )
}

@Composable
private fun ServiceRow(
    service: ServiceEntity,
    noActiveProfessional: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val fontScale = LocalDensity.current.fontScale
    val primaryColor = if (service.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    val priceText = formatPriceReais(service.priceCents)
    val priceStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() })
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val rowWidth = maxWidth
        val stackPrice = rowWidth.value / fontScale.coerceAtLeast(1f) < 200f
        val priceMaxWidth = (rowWidth * 0.42f).coerceAtLeast(72.dp)

        if (stackPrice) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                NomeComEtiqueta(service.name, primaryColor, if (service.active) null else "Inativo")
                Text(
                    text = formatDuration(service.durationMinutes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (noActiveProfessional) {
                    Text(
                        text = "Ninguém faz este serviço — o robô não oferece",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    text = priceText,
                    style = priceStyle,
                    color = primaryColor,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    NomeComEtiqueta(service.name, primaryColor, if (service.active) null else "Inativo")
                    Text(
                        text = formatDuration(service.durationMinutes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (noActiveProfessional) {
                        Text(
                            text = "Ninguém faz este serviço — o robô não oferece",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Text(
                    text = priceText,
                    style = priceStyle,
                    color = primaryColor,
                    maxLines = 2,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(max = priceMaxWidth),
                )
            }
        }
    }
}

@Composable
internal fun ProfessionalRow(
    professional: ProfessionalEntity,
    scheduleSummary: String,
    hasNoServices: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val nameColor = if (professional.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() })
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = if (professional.active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Box(contentAlignment = Alignment.Center) {
                val initial = remember(professional.name) { nameInitials(professional.name, maxChars = 1) }
                val initialStyle = rememberAvatarInitialsStyle(
                    iniciais = initial,
                    estiloBase = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    diametro = 40.dp,
                )
                Text(
                    text = initial,
                    style = initialStyle,
                    color = if (professional.active) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            NomeComEtiqueta(professional.name, nameColor, if (professional.active) null else "Pausado")
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val measurer = rememberTextMeasurer()
                val bodyBase = MaterialTheme.typography.bodySmall
                val availablePx = constraints.maxWidth
                val scheduleStyle = remember(scheduleSummary, bodyBase, availablePx, density, measurer) {
                    estiloSemPartirPalavra(scheduleSummary, bodyBase, availablePx, measurer)
                }
                val noServicesText = "Não faz nenhum serviço ainda"
                val noServicesStyle = remember(hasNoServices, bodyBase, availablePx, density, measurer) {
                    if (hasNoServices) {
                        estiloSemPartirPalavra(noServicesText, bodyBase, availablePx, measurer)
                    } else {
                        bodyBase
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = scheduleSummary,
                        style = scheduleStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (hasNoServices) {
                        Text(
                            text = noServicesText,
                            style = noServicesStyle,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckableOptionRow(
    label: String,
    badge: String? = null,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        // O nome sai inteiro: dois serviços que começam igual não podem ficar iguais na hora de marcar. A etiqueta desce se não couber ao lado.
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            if (badge != null) {
                Box(modifier = Modifier.align(Alignment.CenterVertically)) {
                    StatusBadge(badge)
                }
            }
        }
    }
}

private fun encodeIdSet(ids: Collection<String>): String =
    JSONArray(ids.distinct().sorted()).toString()

private fun decodeIdSet(json: String): Set<String> = runCatching {
    val array = JSONArray(json)
    buildSet(array.length()) {
        for (i in 0 until array.length()) {
            val item = array.optString(i)
            if (item.isNotBlank()) add(item)
        }
    }
}.getOrDefault(emptySet())

/** Nome inteiro, em quantas linhas precisar; a etiqueta fica ao lado e só desce quando não cabe. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NomeComEtiqueta(nome: String, cor: Color, etiqueta: String?) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.titleMedium
        val availablePx = constraints.maxWidth
        val nameStyle = remember(nome, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(nome, baseStyle, availablePx, measurer)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = nome,
                style = nameStyle,
                color = cor,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            if (etiqueta != null) {
                Box(modifier = Modifier.align(Alignment.CenterVertically)) {
                    StatusBadge(etiqueta)
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(label: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ServiceSuggestionsStrip(
    suggestions: List<ServiceSuggestion>,
    selectedName: String?,
    enabled: Boolean,
    onSelect: (ServiceSuggestion) -> Unit,
) {
    val density = LocalDensity.current
    val allowWrap = density.fontScale > 1f
    val measurer = rememberTextMeasurer()
    val labelBaseStyle = MaterialTheme.typography.labelLarge
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "SUGESTÕES PARA SALÃO",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val maxChipWidth = maxWidth
            val maxChipWidthPx = constraints.maxWidth
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                suggestions.forEach { suggestion ->
                    key(suggestion.name) {
                        val isSelected = suggestion.name == selectedName
                        val chipChromePx = with(density) { (if (isSelected) 56.dp else 32.dp).roundToPx() }
                        val availableTextPx = (maxChipWidthPx - chipChromePx).coerceAtLeast(1)
                        val labelStyle = remember(suggestion.name, allowWrap, labelBaseStyle, availableTextPx, density, measurer) {
                            if (allowWrap) {
                                estiloSemPartirPalavra(suggestion.name, labelBaseStyle, availableTextPx, measurer)
                            } else {
                                labelBaseStyle
                            }
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = { onSelect(suggestion) },
                            enabled = enabled,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .widthIn(max = maxChipWidth),
                            shape = MaterialTheme.shapes.small,
                            leadingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            label = {
                                Text(
                                    text = suggestion.name,
                                    style = labelStyle,
                                    maxLines = if (allowWrap) Int.MAX_VALUE else 1,
                                    overflow = if (allowWrap) TextOverflow.Clip else TextOverflow.Ellipsis,
                                    modifier = if (allowWrap) Modifier.padding(vertical = 8.dp) else Modifier,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                labelColor = MaterialTheme.colorScheme.onSurface,
                                iconColor = MaterialTheme.colorScheme.onSurface,
                                selectedContainerColor = BarberColors.ChipSelected,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondary,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = enabled,
                                selected = isSelected,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                selectedBorderColor = BarberColors.ChipSelected,
                                borderWidth = 1.dp,
                                selectedBorderWidth = 1.dp,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptySectionCard(
    message: String,
    liveRegion: LiveRegionMode? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(20.dp)
                .let { base ->
                    if (liveRegion != null) {
                        base.semantics { this.liveRegion = liveRegion }
                    } else {
                        base
                    }
                },
        )
    }
}
