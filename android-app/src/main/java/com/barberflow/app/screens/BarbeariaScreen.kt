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
import androidx.compose.foundation.ScrollState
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
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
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
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.rememberPermitirEncaixeControl
import com.barberflow.app.barbearia.DUPLICATE_PROFESSIONAL_NAME_MESSAGE
import com.barberflow.app.barbearia.DUPLICATE_SERVICE_NAME_MESSAGE
import com.barberflow.app.barbearia.EMPTY_WORKING_HOURS_SUMMARY
import com.barberflow.app.barbearia.ServiceSuggestion
import com.barberflow.app.barbearia.buildWorkingHoursSummaries
import com.barberflow.app.barbearia.countFutureConfirmedAppointmentsForProfessional
import com.barberflow.app.barbearia.countFutureFrozenPriceAppointmentsForService
import com.barberflow.app.barbearia.deactivateWithFutureAppointmentsMessage
import com.barberflow.app.barbearia.formatDuration
import com.barberflow.app.barbearia.formatPriceInput
import com.barberflow.app.barbearia.formatPriceReais
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.hasDuplicateProfessionalName
import com.barberflow.app.barbearia.hasDuplicateServiceName
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.parseDurationMinutes
import com.barberflow.app.barbearia.parsePriceCents
import com.barberflow.app.barbearia.salonServiceSuggestions
import com.barberflow.app.barbearia.servicePriceChangedWithFutureAppointmentsMessage
import com.barberflow.app.barbearia.servicePriceErrorMessage
import com.barberflow.app.barbearia.trimCatalogName
import com.barberflow.app.barbearia.trimUnicodeSpaces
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

internal fun hasUnsavedServiceEdits(
    saved: ServiceEntity?,
    name: String,
    duration: String,
    price: String,
): Boolean {
    if (saved == null) {
        val durationChanged = duration.trimUnicodeSpaces() != DEFAULT_NEW_SERVICE_DURATION &&
            parseDurationMinutes(duration) != DEFAULT_NEW_SERVICE_DURATION_MINUTES
        val priceChanged = price.trimUnicodeSpaces() != DEFAULT_NEW_SERVICE_PRICE &&
            parsePriceCents(price) != DEFAULT_NEW_SERVICE_PRICE_CENTS
        return hasCatalogNameText(name) || durationChanged || priceChanged
    }
    val nameChanged = trimCatalogName(name) != trimCatalogName(saved.name)
    val durationChanged = duration.trimUnicodeSpaces() != saved.durationMinutes.toString() &&
        parseDurationMinutes(duration) != saved.durationMinutes
    val priceChanged = price.trimUnicodeSpaces() != formatPriceInput(saved.priceCents) &&
        parsePriceCents(price) != saved.priceCents
    return nameChanged || durationChanged || priceChanged
}

internal fun hasUnsavedNewProChanges(
    sheetOpen: Boolean,
    name: String,
    servicesDirty: Boolean,
    selectedServiceIds: Set<String>,
    defaultServiceIds: Set<String>?,
): Boolean = sheetOpen && (
    hasCatalogNameText(name) ||
        (servicesDirty && selectedServiceIds != defaultServiceIds)
    )

internal fun hasUnsavedProName(
    hasSelectedProfessional: Boolean,
    editName: String,
    effectiveSavedName: String,
): Boolean = hasSelectedProfessional &&
    trimCatalogName(editName) != trimCatalogName(effectiveSavedName)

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

// Corpo separado do ponto de entrada de proposito e fatiado em holders e sub-composables menores (sem
// parametros padrao/$default): antes, BarbeariaScreenContent tinha >300 registradores no DEX e o D8
// gerava VerifyError no Android 34 ao abrir a aba Salao. O ponto de entrada acima e minusculo e guarda
// os valores padrao; todos os rememberSaveable seguem contiguos e na mesma ordem no topo abaixo.
private class BarbeariaScreenContext(
    val db: AppDatabase,
    val data: AppData,
    val host: ScreenHost,
    val executionState: OperationalExecutionState?,
)

private fun isBarbeariaBusy(ctx: BarbeariaScreenContext): Boolean =
    ctx.host.busy || ctx.executionState?.busy == true || ctx.executionState?.inFlight?.get() == true

@Stable
private class BarbeariaServiceDraftState(
    private val sheetOpenState: MutableState<Boolean>,
    private val editingIdState: MutableState<String?>,
    private val selectedSuggestionNameState: MutableState<String?>,
    private val nameState: MutableState<String>,
    private val durationState: MutableState<String>,
    private val priceState: MutableState<String>,
    private val professionalIdsJsonState: MutableState<String>,
    private val professionalsDirtyState: MutableState<Boolean>,
) {
    var sheetOpen: Boolean
        get() = sheetOpenState.value
        set(value) { sheetOpenState.value = value }
    var editingId: String?
        get() = editingIdState.value
        set(value) { editingIdState.value = value }
    var selectedSuggestionName: String?
        get() = selectedSuggestionNameState.value
        set(value) { selectedSuggestionNameState.value = value }
    var name: String
        get() = nameState.value
        set(value) { nameState.value = value }
    var duration: String
        get() = durationState.value
        set(value) { durationState.value = value }
    var price: String
        get() = priceState.value
        set(value) { priceState.value = value }
    var professionalIdsJson: String
        get() = professionalIdsJsonState.value
        set(value) { professionalIdsJsonState.value = value }
    var professionalsDirty: Boolean
        get() = professionalsDirtyState.value
        set(value) { professionalsDirtyState.value = value }
}

@Stable
private class BarbeariaServiceFeedbackState(
    private val nameErrorState: MutableState<String?>,
    private val durationErrorState: MutableState<Boolean>,
    private val priceErrorState: MutableState<String?>,
    private val sheetErrorState: MutableState<String?>,
    private val sheetNoticeState: MutableState<String?>,
    private val confirmDeactivateIdState: MutableState<String?>,
    private val confirmDeactivateCountState: MutableIntState,
    private val confirmDiscardState: MutableState<Boolean>,
) {
    var nameError: String?
        get() = nameErrorState.value
        set(value) { nameErrorState.value = value }
    var durationError: Boolean
        get() = durationErrorState.value
        set(value) { durationErrorState.value = value }
    var priceError: String?
        get() = priceErrorState.value
        set(value) { priceErrorState.value = value }
    var sheetError: String?
        get() = sheetErrorState.value
        set(value) { sheetErrorState.value = value }
    var sheetNotice: String?
        get() = sheetNoticeState.value
        set(value) { sheetNoticeState.value = value }
    var confirmDeactivateId: String?
        get() = confirmDeactivateIdState.value
        set(value) { confirmDeactivateIdState.value = value }
    var confirmDeactivateCount: Int
        get() = confirmDeactivateCountState.intValue
        set(value) { confirmDeactivateCountState.intValue = value }
    var confirmDiscard: Boolean
        get() = confirmDiscardState.value
        set(value) { confirmDiscardState.value = value }
}

@Stable
private class BarbeariaServiceSaveState(
    private val pendingNewIdState: MutableState<String>,
    private val savingIdState: MutableState<String?>,
    private val savingIsNewState: MutableState<Boolean>,
    private val savingNameState: MutableState<String>,
    private val savingDurationState: MutableIntState,
    private val savingPriceState: MutableLongState,
    private val savingProfessionalIdsJsonState: MutableState<String>,
    private val savingUnchangedState: MutableState<Boolean>,
    private val savingInFlightState: MutableState<Boolean>,
    private val savingFailureSeqState: MutableIntState,
    private val togglingIdState: MutableState<String?>,
    private val togglingFailureSeqState: MutableIntState,
) {
    var pendingNewId: String
        get() = pendingNewIdState.value
        set(value) { pendingNewIdState.value = value }
    var savingId: String?
        get() = savingIdState.value
        set(value) { savingIdState.value = value }
    var savingIsNew: Boolean
        get() = savingIsNewState.value
        set(value) { savingIsNewState.value = value }
    var savingName: String
        get() = savingNameState.value
        set(value) { savingNameState.value = value }
    var savingDuration: Int
        get() = savingDurationState.intValue
        set(value) { savingDurationState.intValue = value }
    var savingPrice: Long
        get() = savingPriceState.longValue
        set(value) { savingPriceState.longValue = value }
    var savingProfessionalIdsJson: String
        get() = savingProfessionalIdsJsonState.value
        set(value) { savingProfessionalIdsJsonState.value = value }
    var savingUnchanged: Boolean
        get() = savingUnchangedState.value
        set(value) { savingUnchangedState.value = value }
    var savingInFlight: Boolean
        get() = savingInFlightState.value
        set(value) { savingInFlightState.value = value }
    var savingFailureSeq: Int
        get() = savingFailureSeqState.intValue
        set(value) { savingFailureSeqState.intValue = value }
    var togglingId: String?
        get() = togglingIdState.value
        set(value) { togglingIdState.value = value }
    var togglingFailureSeq: Int
        get() = togglingFailureSeqState.intValue
        set(value) { togglingFailureSeqState.intValue = value }
}

@Stable
private class BarbeariaServiceState(
    val draft: BarbeariaServiceDraftState,
    val feedback: BarbeariaServiceFeedbackState,
    val save: BarbeariaServiceSaveState,
) {
    fun clearSavingAfterEdit() {
        if (save.savingId != null && (save.savingIsNew || draft.editingId == null)) {
            save.pendingNewId = UUID.randomUUID().toString()
        }
        save.savingId = null
        save.savingUnchanged = false
        save.savingInFlight = false
        save.togglingId = null
    }

    fun close() {
        save.savingId = null
        save.savingUnchanged = false
        save.savingInFlight = false
        save.togglingId = null
        draft.sheetOpen = false
        feedback.sheetError = null
        feedback.sheetNotice = null
        feedback.confirmDeactivateId = null
        feedback.confirmDiscard = false
    }

    fun resetAfterSaved(renewNewId: Boolean) {
        if (renewNewId) save.pendingNewId = UUID.randomUUID().toString()
        save.savingId = null
        save.savingUnchanged = false
        save.savingInFlight = false
        save.togglingId = null
        draft.sheetOpen = false
        draft.editingId = null
        draft.selectedSuggestionName = null
        draft.name = ""
        draft.duration = DEFAULT_NEW_SERVICE_DURATION
        draft.price = DEFAULT_NEW_SERVICE_PRICE
        draft.professionalIdsJson = "[]"
        draft.professionalsDirty = false
        feedback.nameError = null
        feedback.durationError = false
        feedback.priceError = null
        feedback.sheetError = null
        feedback.sheetNotice = null
        feedback.confirmDeactivateId = null
        feedback.confirmDiscard = false
    }

    fun openNew(activeProIds: Collection<String>) {
        draft.editingId = null
        draft.selectedSuggestionName = null
        save.pendingNewId = UUID.randomUUID().toString()
        save.savingId = null
        save.savingUnchanged = false
        draft.name = ""
        draft.duration = DEFAULT_NEW_SERVICE_DURATION
        draft.price = DEFAULT_NEW_SERVICE_PRICE
        draft.professionalIdsJson = encodeIdSet(activeProIds)
        draft.professionalsDirty = false
        feedback.nameError = null
        feedback.durationError = false
        feedback.priceError = null
        feedback.sheetError = null
        feedback.sheetNotice = null
        feedback.confirmDeactivateId = null
        feedback.confirmDiscard = false
        draft.sheetOpen = true
    }

    fun openEdit(item: ServiceEntity, proIds: Collection<String>) {
        draft.editingId = item.id
        draft.selectedSuggestionName = null
        save.savingId = null
        save.savingUnchanged = false
        draft.name = item.name
        draft.duration = item.durationMinutes.toString()
        draft.price = formatPriceInput(item.priceCents)
        draft.professionalIdsJson = encodeIdSet(proIds)
        draft.professionalsDirty = false
        feedback.nameError = null
        feedback.durationError = false
        feedback.priceError = null
        feedback.sheetError = null
        feedback.sheetNotice = null
        feedback.confirmDeactivateId = null
        feedback.confirmDiscard = false
        draft.sheetOpen = true
    }
}

@Stable
private class BarbeariaNewProState(
    private val sheetOpenState: MutableState<Boolean>,
    private val nameState: MutableState<String>,
    private val serviceIdsJsonState: MutableState<String>,
    private val servicesDirtyState: MutableState<Boolean>,
    private val nameErrorState: MutableState<String?>,
    private val saveErrorState: MutableState<String?>,
    private val confirmDiscardState: MutableState<Boolean>,
    private val pendingNewIdState: MutableState<String>,
    private val savingIdState: MutableState<String?>,
    private val savingFailureSeqState: MutableIntState,
) {
    var sheetOpen: Boolean
        get() = sheetOpenState.value
        set(value) { sheetOpenState.value = value }
    var name: String
        get() = nameState.value
        set(value) { nameState.value = value }
    var serviceIdsJson: String
        get() = serviceIdsJsonState.value
        set(value) { serviceIdsJsonState.value = value }
    var servicesDirty: Boolean
        get() = servicesDirtyState.value
        set(value) { servicesDirtyState.value = value }
    var nameError: String?
        get() = nameErrorState.value
        set(value) { nameErrorState.value = value }
    var saveError: String?
        get() = saveErrorState.value
        set(value) { saveErrorState.value = value }
    var confirmDiscard: Boolean
        get() = confirmDiscardState.value
        set(value) { confirmDiscardState.value = value }
    var pendingNewId: String
        get() = pendingNewIdState.value
        set(value) { pendingNewIdState.value = value }
    var savingId: String?
        get() = savingIdState.value
        set(value) { savingIdState.value = value }
    var savingFailureSeq: Int
        get() = savingFailureSeqState.intValue
        set(value) { savingFailureSeqState.intValue = value }

    fun clearSavingAfterEdit() {
        if (savingId != null) {
            pendingNewId = UUID.randomUUID().toString()
        }
        savingId = null
    }

    fun close() {
        savingId = null
        sheetOpen = false
        saveError = null
        confirmDiscard = false
    }

    fun resetAfterSaved() {
        pendingNewId = UUID.randomUUID().toString()
        savingId = null
        sheetOpen = false
        name = ""
        serviceIdsJson = "[]"
        servicesDirty = false
        nameError = null
        saveError = null
        confirmDiscard = false
    }

    fun openNew(allServiceIds: Collection<String>) {
        name = ""
        serviceIdsJson = encodeIdSet(allServiceIds)
        servicesDirty = false
        pendingNewId = UUID.randomUUID().toString()
        savingId = null
        nameError = null
        saveError = null
        confirmDiscard = false
        sheetOpen = true
    }
}

@Stable
private class BarbeariaProDetailState(
    private val selectedIdState: MutableState<String?>,
    private val editNameState: MutableState<String>,
    private val lastSavedNameState: MutableState<String?>,
    private val nameBeingSavedState: MutableState<String?>,
    private val editNameErrorState: MutableState<String?>,
    private val editServiceIdsJsonState: MutableState<String>,
    private val editServicesDirtyState: MutableState<Boolean>,
    private val servicesJustSavedJsonState: MutableState<String?>,
    private val confirmDeactivateIdState: MutableState<String?>,
    private val confirmDeactivateCountState: MutableIntState,
    private val activeSaveInFlightState: MutableState<Boolean>,
    private val servicesSaveInFlightState: MutableState<Boolean>,
    private val scheduleActionInFlightState: MutableState<Boolean>,
    private val hasUnsavedScheduleState: MutableState<Boolean>,
    private val confirmDiscardState: MutableState<Boolean>,
) {
    var selectedId: String?
        get() = selectedIdState.value
        set(value) { selectedIdState.value = value }
    var editName: String
        get() = editNameState.value
        set(value) { editNameState.value = value }
    var lastSavedName: String?
        get() = lastSavedNameState.value
        set(value) { lastSavedNameState.value = value }
    var nameBeingSaved: String?
        get() = nameBeingSavedState.value
        set(value) { nameBeingSavedState.value = value }
    var editNameError: String?
        get() = editNameErrorState.value
        set(value) { editNameErrorState.value = value }
    var editServiceIdsJson: String
        get() = editServiceIdsJsonState.value
        set(value) { editServiceIdsJsonState.value = value }
    var editServicesDirty: Boolean
        get() = editServicesDirtyState.value
        set(value) { editServicesDirtyState.value = value }
    var servicesJustSavedJson: String?
        get() = servicesJustSavedJsonState.value
        set(value) { servicesJustSavedJsonState.value = value }
    var confirmDeactivateId: String?
        get() = confirmDeactivateIdState.value
        set(value) { confirmDeactivateIdState.value = value }
    var confirmDeactivateCount: Int
        get() = confirmDeactivateCountState.intValue
        set(value) { confirmDeactivateCountState.intValue = value }
    var activeSaveInFlight: Boolean
        get() = activeSaveInFlightState.value
        set(value) { activeSaveInFlightState.value = value }
    var servicesSaveInFlight: Boolean
        get() = servicesSaveInFlightState.value
        set(value) { servicesSaveInFlightState.value = value }
    var scheduleActionInFlight: Boolean
        get() = scheduleActionInFlightState.value
        set(value) { scheduleActionInFlightState.value = value }
    var hasUnsavedSchedule: Boolean
        get() = hasUnsavedScheduleState.value
        set(value) { hasUnsavedScheduleState.value = value }
    var confirmDiscard: Boolean
        get() = confirmDiscardState.value
        set(value) { confirmDiscardState.value = value }

    fun open(person: ProfessionalEntity, serviceIds: Collection<String>) {
        selectedId = person.id
        editName = person.name
        lastSavedName = person.name
        nameBeingSaved = null
        editNameError = null
        editServiceIdsJson = encodeIdSet(serviceIds)
        editServicesDirty = false
        servicesJustSavedJson = null
        confirmDeactivateId = null
        hasUnsavedSchedule = false
        confirmDiscard = false
    }

    fun close(nav: BarbeariaNavState) {
        selectedId = null
        editServicesDirty = false
        servicesJustSavedJson = null
        lastSavedName = null
        nameBeingSaved = null
        editNameError = null
        confirmDeactivateId = null
        activeSaveInFlight = false
        servicesSaveInFlight = false
        scheduleActionInFlight = false
        hasUnsavedSchedule = false
        confirmDiscard = false
        nav.pendingSectionScrollOnDiscard = false
    }
}

@Stable
private class BarbeariaNavState(
    private val handledSectionRequestState: MutableIntState,
    private val pendingInitialScrollState: MutableState<Boolean>,
    private val pendingSectionScrollOnDiscardState: MutableState<Boolean>,
) {
    var handledSectionRequest: Int
        get() = handledSectionRequestState.intValue
        set(value) { handledSectionRequestState.intValue = value }
    var pendingInitialScroll: Boolean
        get() = pendingInitialScrollState.value
        set(value) { pendingInitialScrollState.value = value }
    var pendingSectionScrollOnDiscard: Boolean
        get() = pendingSectionScrollOnDiscardState.value
        set(value) { pendingSectionScrollOnDiscardState.value = value }
}

private data class BarbeariaDerivedState(
    val savedServiceProfessionalIds: Set<String>?,
    val defaultNewProServiceIds: Set<String>?,
    val decodedServiceProIds: Set<String>,
    val hasUnsavedServiceProfessionals: Boolean,
    val editingService: ServiceEntity?,
    val hasUnsavedServiceChanges: Boolean,
    val decodedNewProServiceIds: Set<String>,
    val hasUnsavedNewProChanges: Boolean,
    val decodedEditProServiceIds: Set<String>,
    val decodedProServicesJustSaved: Set<String>?,
    val savedSelectedProServiceIds: Set<String>?,
    val hasUnsavedProDetail: Boolean,
    val waitingLoadedForSectionRequest: Boolean,
    val clearForSectionRequest: Boolean,
    val selectedProfessional: ProfessionalEntity?,
    val confirmDeactivateService: ServiceEntity?,
    val confirmDeactivatePro: ProfessionalEntity?,
)

@Composable
private fun rememberBarbeariaServiceDraftState(): BarbeariaServiceDraftState {
    val sheetOpen = rememberSaveable { mutableStateOf(false) }
    val editingId = rememberSaveable { mutableStateOf<String?>(null) }
    val selectedSuggestionName = rememberSaveable { mutableStateOf<String?>(null) }
    val name = rememberSaveable { mutableStateOf("") }
    val duration = rememberSaveable { mutableStateOf(DEFAULT_NEW_SERVICE_DURATION) }
    val price = rememberSaveable { mutableStateOf(DEFAULT_NEW_SERVICE_PRICE) }
    val professionalIdsJson = rememberSaveable { mutableStateOf("[]") }
    val professionalsDirty = rememberSaveable { mutableStateOf(false) }
    return remember(
        sheetOpen,
        editingId,
        selectedSuggestionName,
        name,
        duration,
        price,
        professionalIdsJson,
        professionalsDirty,
    ) {
        BarbeariaServiceDraftState(
            sheetOpenState = sheetOpen,
            editingIdState = editingId,
            selectedSuggestionNameState = selectedSuggestionName,
            nameState = name,
            durationState = duration,
            priceState = price,
            professionalIdsJsonState = professionalIdsJson,
            professionalsDirtyState = professionalsDirty,
        )
    }
}

@Composable
private fun rememberBarbeariaServiceFeedbackState(): BarbeariaServiceFeedbackState {
    val nameError = rememberSaveable { mutableStateOf<String?>(null) }
    val durationError = rememberSaveable { mutableStateOf(false) }
    val priceError = rememberSaveable { mutableStateOf<String?>(null) }
    val sheetError = rememberSaveable { mutableStateOf<String?>(null) }
    val sheetNotice = rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDeactivateId = rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDeactivateCount = rememberSaveable { mutableIntStateOf(0) }
    val confirmDiscard = rememberSaveable { mutableStateOf(false) }
    return remember(
        nameError,
        durationError,
        priceError,
        sheetError,
        sheetNotice,
        confirmDeactivateId,
        confirmDeactivateCount,
        confirmDiscard,
    ) {
        BarbeariaServiceFeedbackState(
            nameErrorState = nameError,
            durationErrorState = durationError,
            priceErrorState = priceError,
            sheetErrorState = sheetError,
            sheetNoticeState = sheetNotice,
            confirmDeactivateIdState = confirmDeactivateId,
            confirmDeactivateCountState = confirmDeactivateCount,
            confirmDiscardState = confirmDiscard,
        )
    }
}

@Composable
private fun rememberBarbeariaServiceSaveState(): BarbeariaServiceSaveState {
    // Serviço que ESTA tela mandou gravar: se girar no meio, fecha a folha quando o dado gravado chegar do banco.
    // ID do serviço novo mantido entre rotação e repetição de toque; renova ao abrir a folha ou concluir a criação.
    val pendingNewId = rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    val savingId = rememberSaveable { mutableStateOf<String?>(null) }
    val savingIsNew = rememberSaveable { mutableStateOf(false) }
    val savingName = rememberSaveable { mutableStateOf("") }
    val savingDuration = rememberSaveable { mutableIntStateOf(0) }
    val savingPrice = rememberSaveable { mutableLongStateOf(-1L) }
    val savingProfessionalIdsJson = rememberSaveable { mutableStateOf("[]") }
    val savingUnchanged = rememberSaveable { mutableStateOf(false) }
    val savingInFlight = rememberSaveable { mutableStateOf(false) }
    val savingFailureSeq = rememberSaveable { mutableIntStateOf(0) }
    val togglingId = rememberSaveable { mutableStateOf<String?>(null) }
    val togglingFailureSeq = rememberSaveable { mutableIntStateOf(0) }
    return remember(
        pendingNewId,
        savingId,
        savingIsNew,
        savingName,
        savingDuration,
        savingPrice,
        savingProfessionalIdsJson,
        savingUnchanged,
        savingInFlight,
        savingFailureSeq,
        togglingId,
        togglingFailureSeq,
    ) {
        BarbeariaServiceSaveState(
            pendingNewIdState = pendingNewId,
            savingIdState = savingId,
            savingIsNewState = savingIsNew,
            savingNameState = savingName,
            savingDurationState = savingDuration,
            savingPriceState = savingPrice,
            savingProfessionalIdsJsonState = savingProfessionalIdsJson,
            savingUnchangedState = savingUnchanged,
            savingInFlightState = savingInFlight,
            savingFailureSeqState = savingFailureSeq,
            togglingIdState = togglingId,
            togglingFailureSeqState = togglingFailureSeq,
        )
    }
}

@Composable
private fun rememberBarbeariaNewProState(): BarbeariaNewProState {
    // ID do profissional novo mantido entre rotação e repetição de toque; renova ao abrir a folha ou concluir a criação.
    val sheetOpen = rememberSaveable { mutableStateOf(false) }
    val name = rememberSaveable { mutableStateOf("") }
    val serviceIdsJson = rememberSaveable { mutableStateOf("[]") }
    val servicesDirty = rememberSaveable { mutableStateOf(false) }
    val nameError = rememberSaveable { mutableStateOf<String?>(null) }
    val saveError = rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDiscard = rememberSaveable { mutableStateOf(false) }
    val pendingNewId = rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    val savingId = rememberSaveable { mutableStateOf<String?>(null) }
    val savingFailureSeq = rememberSaveable { mutableIntStateOf(0) }
    return remember(
        sheetOpen,
        name,
        serviceIdsJson,
        servicesDirty,
        nameError,
        saveError,
        confirmDiscard,
        pendingNewId,
        savingId,
        savingFailureSeq,
    ) {
        BarbeariaNewProState(
            sheetOpenState = sheetOpen,
            nameState = name,
            serviceIdsJsonState = serviceIdsJson,
            servicesDirtyState = servicesDirty,
            nameErrorState = nameError,
            saveErrorState = saveError,
            confirmDiscardState = confirmDiscard,
            pendingNewIdState = pendingNewId,
            savingIdState = savingId,
            savingFailureSeqState = savingFailureSeq,
        )
    }
}

// Guarda apenas o valor imutável no Bundle para que onDispose na destruição da Activity
// não mute a mesma MutableState viva antes da restauração pós-rotação.
private val BooleanStateSaver: Saver<MutableState<Boolean>, Boolean> = Saver(
    save = { it.value },
    restore = { mutableStateOf(it) },
)

@Composable
private fun rememberBarbeariaProDetailState(): BarbeariaProDetailState {
    // Guarda o último nome gravado observado: acompanha troca externa sem apagar digitação nem perder texto na rotação.
    // proNameBeingSaved sobrevive ao giro para que, quando chegar do banco, o que a pessoa continuou digitando não se perca.
    // proServicesJustSavedJson evita que a lista antiga desmarque a caixa recém-salva enquanto não volta do banco.
    val selectedId = rememberSaveable { mutableStateOf<String?>(null) }
    val editName = rememberSaveable { mutableStateOf("") }
    val lastSavedName = rememberSaveable { mutableStateOf<String?>(null) }
    val nameBeingSaved = rememberSaveable { mutableStateOf<String?>(null) }
    val editNameError = rememberSaveable { mutableStateOf<String?>(null) }
    val editServiceIdsJson = rememberSaveable { mutableStateOf("[]") }
    val editServicesDirty = rememberSaveable { mutableStateOf(false) }
    val servicesJustSavedJson = rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDeactivateId = rememberSaveable { mutableStateOf<String?>(null) }
    val confirmDeactivateCount = rememberSaveable { mutableIntStateOf(0) }
    val activeSaveInFlight = rememberSaveable(saver = BooleanStateSaver) { mutableStateOf(false) }
    val servicesSaveInFlight = rememberSaveable(saver = BooleanStateSaver) { mutableStateOf(false) }
    val scheduleActionInFlight = rememberSaveable(saver = BooleanStateSaver) {
        mutableStateOf(false)
    }
    val hasUnsavedSchedule = rememberSaveable { mutableStateOf(false) }
    val confirmDiscard = rememberSaveable { mutableStateOf(false) }
    return remember(
        selectedId,
        editName,
        lastSavedName,
        nameBeingSaved,
        editNameError,
        editServiceIdsJson,
        editServicesDirty,
        servicesJustSavedJson,
        confirmDeactivateId,
        confirmDeactivateCount,
        activeSaveInFlight,
        servicesSaveInFlight,
        scheduleActionInFlight,
        hasUnsavedSchedule,
        confirmDiscard,
    ) {
        BarbeariaProDetailState(
            selectedIdState = selectedId,
            editNameState = editName,
            lastSavedNameState = lastSavedName,
            nameBeingSavedState = nameBeingSaved,
            editNameErrorState = editNameError,
            editServiceIdsJsonState = editServiceIdsJson,
            editServicesDirtyState = editServicesDirty,
            servicesJustSavedJsonState = servicesJustSavedJson,
            confirmDeactivateIdState = confirmDeactivateId,
            confirmDeactivateCountState = confirmDeactivateCount,
            activeSaveInFlightState = activeSaveInFlight,
            servicesSaveInFlightState = servicesSaveInFlight,
            scheduleActionInFlightState = scheduleActionInFlight,
            hasUnsavedScheduleState = hasUnsavedSchedule,
            confirmDiscardState = confirmDiscard,
        )
    }
}

@Composable
private fun rememberBarbeariaNavState(section: BarbeariaSection): BarbeariaNavState {
    // Quando o passo a passo pede para abrir Barbearia mas há alterações por salvar, só rola para a seção se a pessoa confirmar o descarte.
    val handledSectionRequest = rememberSaveable { mutableIntStateOf(0) }
    val pendingInitialScroll = rememberSaveable { mutableStateOf(section == BarbeariaSection.EQUIPE) }
    val pendingSectionScrollOnDiscard = rememberSaveable { mutableStateOf(false) }
    return remember(
        handledSectionRequest,
        pendingInitialScroll,
        pendingSectionScrollOnDiscard,
    ) {
        BarbeariaNavState(
            handledSectionRequestState = handledSectionRequest,
            pendingInitialScrollState = pendingInitialScroll,
            pendingSectionScrollOnDiscardState = pendingSectionScrollOnDiscard,
        )
    }
}

@Composable
private fun BarbeariaScreenContent(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    section: BarbeariaSection,
    sectionRequest: Int,
) {
    val serviceDraft = rememberBarbeariaServiceDraftState()
    val serviceFeedback = rememberBarbeariaServiceFeedbackState()
    val serviceSave = rememberBarbeariaServiceSaveState()
    val newPro = rememberBarbeariaNewProState()
    val proDetail = rememberBarbeariaProDetailState()
    val nav = rememberBarbeariaNavState(section)

    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    fun isBusyNow(): Boolean =
        busyNow || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true
    val ctx = BarbeariaScreenContext(db, data, host, executionState)
    val service = remember(serviceDraft, serviceFeedback, serviceSave) {
        BarbeariaServiceState(serviceDraft, serviceFeedback, serviceSave)
    }
    val derived = rememberBarbeariaDerivedState(data, host, sectionRequest, service, newPro, proDetail, nav)

    BarbeariaProDetailAndSectionEffects(ctx, sectionRequest, service, newPro, proDetail, nav, derived)
    BarbeariaSheetEffects(ctx, service, newPro, proDetail, nav, derived)

    val bottomBarBlocked = LocalBottomBarBlocked.current
    val detailActiveOnScreen = !derived.clearForSectionRequest &&
        (derived.selectedProfessional != null || (proDetail.selectedId != null && !data.professionalsLoaded))
    // Sem inFlight.get() na composição: AtomicBoolean não recompõe ao voltar a false.
    val detailBackBlocked = detailActiveOnScreen &&
        (host.busy || executionState?.busy == true) &&
        (
            proDetail.activeSaveInFlight ||
                proDetail.servicesSaveInFlight ||
                proDetail.scheduleActionInFlight
        )
    SideEffect { bottomBarBlocked?.value = detailBackBlocked }
    DisposableEffect(bottomBarBlocked) { onDispose { bottomBarBlocked?.value = false } }

    val requestCloseProfessionalDetail = {
        val blockedNow = detailActiveOnScreen &&
            isBusyNow() &&
            (
                proDetail.activeSaveInFlight ||
                    proDetail.servicesSaveInFlight ||
                    proDetail.scheduleActionInFlight
            )
        if (!blockedNow) {
            if (derived.hasUnsavedProDetail) {
                proDetail.confirmDiscard = true
            } else {
                proDetail.close(nav)
            }
        }
    }

    // Mantém enabled durante host.busy e no quadro 0 pós-rotação (professionalsLoaded == false):
    // isBackBlocked não cobre a aba Salão, então desligar aqui vazaria o Voltar para AppShell.
    BackHandler(enabled = detailActiveOnScreen) {
        requestCloseProfessionalDetail()
    }

    val scroll = rememberScrollState()
    var equipeTop by remember { mutableIntStateOf(-1) }
    var equipeTopServicesCount by remember { mutableIntStateOf(-1) }
    LaunchedEffect(
        nav.pendingInitialScroll,
        section,
        equipeTop,
        equipeTopServicesCount,
        data.services.size,
        derived.selectedProfessional,
        data.servicesLoaded,
    ) {
        if (!nav.pendingInitialScroll || derived.selectedProfessional != null) return@LaunchedEffect
        when (section) {
            BarbeariaSection.SERVICOS -> {
                scroll.scrollTo(0)
                nav.pendingInitialScroll = false
            }
            BarbeariaSection.EQUIPE -> {
                if (data.servicesLoaded && equipeTop >= 0 && equipeTopServicesCount == data.services.size) {
                    scroll.scrollTo(equipeTop)
                    nav.pendingInitialScroll = false
                }
            }
        }
    }

    val selectedProfessional = derived.selectedProfessional
    if (selectedProfessional != null) {
        BarbeariaProfessionalDetailHost(
            ctx = ctx,
            proDetail = proDetail,
            professional = selectedProfessional,
            selectedServiceIds = derived.decodedEditProServiceIds,
            detailBackBlocked = detailBackBlocked,
            onBack = requestCloseProfessionalDetail,
        )
    } else if (detailActiveOnScreen) {
        Box(Modifier.fillMaxSize())
    } else {
        BarbeariaMainListContent(
            ctx = ctx,
            scroll = scroll,
            service = service,
            newPro = newPro,
            proDetail = proDetail,
            onEquipePositioned = { top, count ->
                equipeTop = top
                equipeTopServicesCount = count
            },
        )
    }

    if (service.draft.sheetOpen && !derived.clearForSectionRequest) {
        BarbeariaServiceEditorSheet(ctx, service, nav, derived)
    }

    if (newPro.sheetOpen && !derived.clearForSectionRequest) {
        BarbeariaNewProfessionalSheet(ctx, newPro, nav, derived)
    }

    BarbeariaConfirmationDialogs(ctx, service, newPro, proDetail, nav, derived)
}

@Composable
private fun rememberBarbeariaDerivedState(
    data: AppData,
    host: ScreenHost,
    sectionRequest: Int,
    service: BarbeariaServiceState,
    newPro: BarbeariaNewProState,
    proDetail: BarbeariaProDetailState,
    nav: BarbeariaNavState,
): BarbeariaDerivedState {
    val services = data.services
    val professionals = data.professionals
    val editingServiceId = service.draft.editingId

    // O que está gravado (serviço existente) ou o padrão (serviço novo: todas as ativas); nulo enquanto não chegou do banco.
    val savedServiceProfessionalIds: Set<String>? = remember(
        editingServiceId,
        data.professionalsLoaded,
        professionals,
        data.professionalServicesLoaded,
        data.professionalServices,
    ) {
        when (editingServiceId) {
            null -> if (data.professionalsLoaded) professionals.filter { it.active }.mapTo(HashSet()) { it.id } else null
            else -> if (data.professionalServicesLoaded) {
                data.professionalServices.filter { it.serviceId == editingServiceId }.mapTo(HashSet()) { it.professionalId }
            } else {
                null
            }
        }
    }
    // Profissional nova começa com todos os serviços, inclusive quando a lista chega do banco depois de a folha abrir.
    val defaultNewProServiceIds: Set<String>? = remember(data.servicesLoaded, services) {
        if (data.servicesLoaded) services.mapTo(HashSet()) { it.id } else null
    }
    val decodedServiceProIds = remember(service.draft.professionalIdsJson) { decodeIdSet(service.draft.professionalIdsJson) }
    // Só do Salão: quem faz o serviço também é alteração por salvar. Voltar ao que está gravado (ou ao padrão do novo), não.
    // Ainda chegando do banco (logo depois de girar): não há com o que comparar, então a marca de mudança vale.
    val hasUnsavedServiceProfessionals = service.draft.professionalsDirty &&
        decodedServiceProIds != savedServiceProfessionalIds

    val editingService = remember(editingServiceId, services) {
        editingServiceId?.let { id -> services.find { it.id == id } }
    }
    val hasUnsavedServiceChanges = service.draft.sheetOpen && when {
        editingServiceId == null -> hasUnsavedServiceProfessionals ||
            hasUnsavedServiceEdits(null, service.draft.name, service.draft.duration, service.draft.price)
        editingService != null -> hasUnsavedServiceProfessionals ||
            hasUnsavedServiceEdits(editingService, service.draft.name, service.draft.duration, service.draft.price)
        else -> hasUnsavedServiceProfessionals
    }
    val decodedNewProServiceIds = remember(newPro.serviceIdsJson) { decodeIdSet(newPro.serviceIdsJson) }
    val hasUnsavedNewProChanges = hasUnsavedNewProChanges(
        sheetOpen = newPro.sheetOpen,
        name = newPro.name,
        servicesDirty = newPro.servicesDirty,
        selectedServiceIds = decodedNewProServiceIds,
        defaultServiceIds = defaultNewProServiceIds,
    )

    val rawSelectedProfessional = remember(proDetail.selectedId, professionals) {
        proDetail.selectedId?.let { id -> professionals.find { it.id == id } }
    }
    // Um nome que esta tela está gravando não conta como alteração não salva. Só enquanto grava: se falhar com giro no meio, a marca sobra.
    val effectiveSavedProName = proDetail.nameBeingSaved?.takeIf { host.busy }
        ?: proDetail.lastSavedName
        ?: rawSelectedProfessional?.name.orEmpty()
    val hasUnsavedProName = hasUnsavedProName(
        hasSelectedProfessional = rawSelectedProfessional != null,
        editName = proDetail.editName,
        effectiveSavedName = effectiveSavedProName,
    )
    val decodedEditProServiceIds = remember(proDetail.editServiceIdsJson) { decodeIdSet(proDetail.editServiceIdsJson) }
    val decodedProServicesJustSaved = remember(proDetail.servicesJustSavedJson) {
        proDetail.servicesJustSavedJson?.let(::decodeIdSet)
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
    val hasUnsavedProServices = rawSelectedProfessional != null && proDetail.editServicesDirty && (
        decodedProServicesJustSaved?.let { decodedEditProServiceIds != it }
            ?: (savedSelectedProServiceIds == null || decodedEditProServiceIds != savedSelectedProServiceIds)
        )
    val hasUnsavedProDetail = rawSelectedProfessional != null &&
        (hasUnsavedProName || proDetail.hasUnsavedSchedule || hasUnsavedProServices)

    val waitingLoadedForSectionRequest =
        (proDetail.selectedId != null && !data.professionalsLoaded) ||
            (service.draft.sheetOpen && editingServiceId != null && !data.servicesLoaded)
    val hasUnsavedForSectionRequest = hasUnsavedProDetail || hasUnsavedServiceChanges || hasUnsavedNewProChanges
    val clearForSectionRequest = sectionRequest > nav.handledSectionRequest &&
        !waitingLoadedForSectionRequest &&
        !hasUnsavedForSectionRequest
    val selectedProfessional = if (clearForSectionRequest) null else rawSelectedProfessional
    val confirmDeactivateService = service.feedback.confirmDeactivateId?.let { id ->
        services.find { it.id == id && it.active }
    }
    val confirmDeactivatePro = proDetail.confirmDeactivateId?.let { id ->
        professionals.find { it.id == id && it.active }
    }

    return BarbeariaDerivedState(
        savedServiceProfessionalIds = savedServiceProfessionalIds,
        defaultNewProServiceIds = defaultNewProServiceIds,
        decodedServiceProIds = decodedServiceProIds,
        hasUnsavedServiceProfessionals = hasUnsavedServiceProfessionals,
        editingService = editingService,
        hasUnsavedServiceChanges = hasUnsavedServiceChanges,
        decodedNewProServiceIds = decodedNewProServiceIds,
        hasUnsavedNewProChanges = hasUnsavedNewProChanges,
        decodedEditProServiceIds = decodedEditProServiceIds,
        decodedProServicesJustSaved = decodedProServicesJustSaved,
        savedSelectedProServiceIds = savedSelectedProServiceIds,
        hasUnsavedProDetail = hasUnsavedProDetail,
        waitingLoadedForSectionRequest = waitingLoadedForSectionRequest,
        clearForSectionRequest = clearForSectionRequest,
        selectedProfessional = selectedProfessional,
        confirmDeactivateService = confirmDeactivateService,
        confirmDeactivatePro = confirmDeactivatePro,
    )
}

@Composable
private fun BarbeariaProDetailAndSectionEffects(
    ctx: BarbeariaScreenContext,
    sectionRequest: Int,
    service: BarbeariaServiceState,
    newPro: BarbeariaNewProState,
    proDetail: BarbeariaProDetailState,
    nav: BarbeariaNavState,
    derived: BarbeariaDerivedState,
) {
    val dao = ctx.db.dao()
    val data = ctx.data
    val host = ctx.host
    val professionals = data.professionals
    val selectedProfessional = derived.selectedProfessional

    val execBusy = ctx.executionState?.busy == true
    LaunchedEffect(host.busy, execBusy) {
        if (!host.busy && !execBusy) {
            proDetail.activeSaveInFlight = false
            proDetail.servicesSaveInFlight = false
            proDetail.scheduleActionInFlight = false
        }
    }

    LaunchedEffect(sectionRequest, data.professionalsLoaded, data.servicesLoaded, derived.waitingLoadedForSectionRequest) {
        if (sectionRequest > nav.handledSectionRequest && !derived.waitingLoadedForSectionRequest) {
            when {
                derived.hasUnsavedProDetail -> {
                    nav.handledSectionRequest = sectionRequest
                    nav.pendingSectionScrollOnDiscard = true
                    proDetail.confirmDiscard = true
                }
                derived.hasUnsavedServiceChanges -> {
                    nav.handledSectionRequest = sectionRequest
                    nav.pendingSectionScrollOnDiscard = true
                    service.feedback.confirmDiscard = true
                }
                derived.hasUnsavedNewProChanges -> {
                    nav.handledSectionRequest = sectionRequest
                    nav.pendingSectionScrollOnDiscard = true
                    newPro.confirmDiscard = true
                }
                else -> {
                    proDetail.close(nav)
                    service.close()
                    newPro.close()
                    nav.pendingSectionScrollOnDiscard = false
                    nav.handledSectionRequest = sectionRequest
                    nav.pendingInitialScroll = true
                }
            }
        }
    }

    LaunchedEffect(data.professionalsLoaded, proDetail.selectedId, professionals) {
        if (data.professionalsLoaded && proDetail.selectedId != null && professionals.none { it.id == proDetail.selectedId }) {
            proDetail.close(nav)
        }
    }
    LaunchedEffect(selectedProfessional?.id, selectedProfessional?.name) {
        val current = selectedProfessional ?: return@LaunchedEffect
        if (current.name == proDetail.nameBeingSaved) {
            proDetail.lastSavedName = current.name
            proDetail.nameBeingSaved = null
        } else if (proDetail.lastSavedName != current.name) {
            proDetail.editName = current.name
            proDetail.editNameError = null
            proDetail.lastSavedName = current.name
            proDetail.nameBeingSaved = null
        }
    }
    LaunchedEffect(host.busy, proDetail.nameBeingSaved, selectedProfessional?.id, selectedProfessional?.name) {
        if (host.busy) return@LaunchedEffect
        val pendingName = proDetail.nameBeingSaved ?: return@LaunchedEffect
        val current = selectedProfessional
        if (current == null) {
            proDetail.nameBeingSaved = null
            return@LaunchedEffect
        }
        if (current.name == pendingName) {
            proDetail.lastSavedName = current.name
            proDetail.nameBeingSaved = null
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
            proDetail.nameBeingSaved = null
        }
    }

    LaunchedEffect(
        selectedProfessional?.id,
        data.professionalServicesLoaded,
        data.professionalServices,
        proDetail.editServicesDirty,
        proDetail.editServiceIdsJson,
        proDetail.servicesJustSavedJson,
        host.busy,
    ) {
        selectedProfessional?.id ?: return@LaunchedEffect
        // Gravando: a lista ainda pode ser a antiga; quem decide é o fim da gravação.
        if (!data.professionalServicesLoaded || host.busy) return@LaunchedEffect
        val saved = derived.savedSelectedProServiceIds ?: return@LaunchedEffect
        derived.decodedProServicesJustSaved?.let { justSaved ->
            if (justSaved != saved) return@LaunchedEffect
            proDetail.servicesJustSavedJson = null
        }
        // Marcar e desmarcar volta a ser "nada mudou": a tela volta a acompanhar o banco.
        if (!proDetail.editServicesDirty) {
            proDetail.editServiceIdsJson = encodeIdSet(saved)
        } else if (derived.decodedEditProServiceIds == saved) {
            proDetail.editServicesDirty = false
        }
    }
}

@Composable
private fun BarbeariaSheetEffects(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    newPro: BarbeariaNewProState,
    proDetail: BarbeariaProDetailState,
    nav: BarbeariaNavState,
    derived: BarbeariaDerivedState,
) {
    val dao = ctx.db.dao()
    val data = ctx.data
    val host = ctx.host
    val services = data.services
    val professionals = data.professionals
    val executionStateNow by rememberUpdatedState(ctx.executionState)
    val executionFailureSeq = ctx.executionState?.failureSeq ?: 0
    val pendingNotificationNavigationNow by rememberUpdatedState(LocalPendingNotificationNavigation.current)

    LaunchedEffect(data.servicesLoaded, service.draft.sheetOpen, service.draft.editingId, derived.editingService) {
        if (data.servicesLoaded && service.draft.sheetOpen && service.draft.editingId != null && derived.editingService == null) {
            service.close()
            service.draft.editingId = null
            nav.pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(
        data.servicesLoaded, data.professionalsLoaded, service.draft.sheetOpen, host.busy, service.save.savingId,
        services, professionals, derived.savedServiceProfessionalIds, service.save.savingInFlight,
        service.save.savingFailureSeq, executionFailureSeq,
    ) {
        val pendingId = service.save.savingId ?: return@LaunchedEffect
        if (!data.servicesLoaded || !data.professionalsLoaded || !service.draft.sheetOpen || host.busy) return@LaunchedEffect
        // Se houve falha ou FeedbackNotice, espera o efeito de savingServiceInFlight confirmar no banco antes de fechar.
        if (executionFailureSeq != service.save.savingFailureSeq && service.save.savingInFlight) return@LaunchedEffect
        val arrived = services.find { it.id == pendingId } ?: return@LaunchedEffect
        val matches = service.save.savingIsNew || (
            arrived.name == service.save.savingName &&
                arrived.durationMinutes == service.save.savingDuration &&
                arrived.priceCents == service.save.savingPrice &&
                derived.savedServiceProfessionalIds ==
                professionals.mapTo(HashSet()) { it.id }.apply { retainAll(decodeIdSet(service.save.savingProfessionalIdsJson)) }
            )
        if (matches) {
            service.resetAfterSaved(renewNewId = service.save.savingIsNew)
            nav.pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(data.professionalsLoaded, newPro.sheetOpen, host.busy, newPro.savingId, professionals) {
        val pendingId = newPro.savingId ?: return@LaunchedEffect
        if (!data.professionalsLoaded || !newPro.sheetOpen || host.busy) return@LaunchedEffect
        if (professionals.any { it.id == pendingId }) {
            newPro.resetAfterSaved()
            nav.pendingSectionScrollOnDiscard = false
        }
    }
    LaunchedEffect(data.servicesLoaded, host.busy, service.save.savingInFlight, service.save.savingFailureSeq, executionFailureSeq) {
        if (!service.save.savingInFlight || host.busy) return@LaunchedEffect
        if (service.draft.editingId != null && !data.servicesLoaded) return@LaunchedEffect
        if (executionFailureSeq < service.save.savingFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            service.save.savingFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != service.save.savingFailureSeq) {
            val pendingId = service.save.savingId
            // Mudar o preço com horários futuros também lança FeedbackNotice mesmo tendo gravado:
            // se o dado já está no banco, a folha vai fechar e o aviso fica no host, não dentro dela.
            // Sem alteração prévia, valores iguais no banco não provam que a gravação concluiu (pode ter falhado antes de gravar).
            val committed = if (pendingId != null && !service.save.savingUnchanged) {
                try {
                    withContext(Dispatchers.IO) {
                        val stored = dao.service(pendingId)
                        stored != null && (
                            service.save.savingIsNew || (
                                stored.name == service.save.savingName &&
                                    stored.durationMinutes == service.save.savingDuration &&
                                    stored.priceCents == service.save.savingPrice &&
                                    // Salão: quem faz o serviço também é parte do que foi gravado; profissional apagado no meio não conta.
                                    dao.professionalServicesForService(pendingId).mapTo(HashSet()) { it.professionalId } ==
                                    dao.allProfessionals().mapTo(HashSet()) { it.id }
                                        .apply { retainAll(decodeIdSet(service.save.savingProfessionalIdsJson)) }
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
            service.save.savingInFlight = false
            if (!committed) {
                service.save.savingId = null
                service.save.savingUnchanged = false
                if (service.draft.sheetOpen && (service.draft.editingId == null || derived.editingService != null) &&
                    !derived.clearForSectionRequest && !pendingNotificationNavigationNow
                ) {
                    executionStateNow?.claimFailure()?.let {
                        service.feedback.sheetNotice = null
                        service.feedback.sheetError = it
                    }
                }
            }
        }
    }
    LaunchedEffect(data.servicesLoaded, host.busy, service.save.togglingId, service.save.togglingFailureSeq, executionFailureSeq) {
        val pendingId = service.save.togglingId ?: return@LaunchedEffect
        if (!data.servicesLoaded || host.busy) return@LaunchedEffect
        if (executionFailureSeq < service.save.togglingFailureSeq) {
            service.save.togglingFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != service.save.togglingFailureSeq) {
            service.save.togglingId = null
            if (service.draft.sheetOpen && derived.editingService?.id == pendingId &&
                !derived.clearForSectionRequest && !pendingNotificationNavigationNow
            ) {
                executionStateNow?.claimFailure()?.let { message ->
                    val isActiveNotice = message.startsWith(SERVICE_ACTIVE_UPDATED_MESSAGE) ||
                        message.startsWith(SERVICE_ACTIVATED_PENDING_MESSAGE) ||
                        message.startsWith(SERVICE_DEACTIVATED_PENDING_MESSAGE)
                    if (isActiveNotice) {
                        service.feedback.sheetError = null
                        service.feedback.sheetNotice = message
                    } else {
                        service.feedback.sheetNotice = null
                        service.feedback.sheetError = message
                    }
                }
            }
        }
    }
    LaunchedEffect(host.busy, newPro.savingId, newPro.savingFailureSeq, executionFailureSeq) {
        if (newPro.savingId == null || host.busy) return@LaunchedEffect
        if (executionFailureSeq < newPro.savingFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            newPro.savingFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != newPro.savingFailureSeq) {
            newPro.savingId = null
            if (newPro.sheetOpen && !derived.clearForSectionRequest && !pendingNotificationNavigationNow) {
                executionStateNow?.claimFailure()?.let { newPro.saveError = it }
            }
        }
    }

    LaunchedEffect(data.servicesLoaded, service.feedback.confirmDeactivateId, derived.confirmDeactivateService) {
        if (data.servicesLoaded && service.feedback.confirmDeactivateId != null && derived.confirmDeactivateService == null) {
            service.feedback.confirmDeactivateId = null
        }
    }
    LaunchedEffect(data.professionalsLoaded, proDetail.confirmDeactivateId, derived.confirmDeactivatePro) {
        if (data.professionalsLoaded && proDetail.confirmDeactivateId != null && derived.confirmDeactivatePro == null) {
            proDetail.confirmDeactivateId = null
        }
    }

    LaunchedEffect(service.draft.sheetOpen, derived.savedServiceProfessionalIds, service.draft.professionalsDirty, service.draft.professionalIdsJson) {
        val savedIds = derived.savedServiceProfessionalIds ?: return@LaunchedEffect
        if (!service.draft.sheetOpen) return@LaunchedEffect
        if (!service.draft.professionalsDirty) {
            service.draft.professionalIdsJson = encodeIdSet(savedIds)
        } else if (derived.decodedServiceProIds == savedIds) {
            service.draft.professionalsDirty = false
        }
    }
    LaunchedEffect(newPro.sheetOpen, derived.defaultNewProServiceIds, newPro.servicesDirty, newPro.serviceIdsJson) {
        val defaultIds = derived.defaultNewProServiceIds ?: return@LaunchedEffect
        if (!newPro.sheetOpen) return@LaunchedEffect
        if (!newPro.servicesDirty) {
            newPro.serviceIdsJson = encodeIdSet(defaultIds)
        } else if (derived.decodedNewProServiceIds == defaultIds) {
            newPro.servicesDirty = false
        }
    }
}

private fun saveServiceActiveAction(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    draftUnsavedProfessionals: Boolean,
    targetId: String,
    active: Boolean,
    force: Boolean,
) {
    if (isBarbeariaBusy(ctx)) return
    service.feedback.sheetError = null
    service.feedback.sheetNotice = null
    service.save.savingUnchanged = false
    service.save.savingInFlight = false
    val draftEditingId = service.draft.editingId
    val draftName = service.draft.name
    val draftDuration = service.draft.duration
    val draftPrice = service.draft.price
    service.save.togglingFailureSeq = ctx.executionState?.failureSeq ?: 0
    service.save.togglingId = targetId
    ctx.host.execute {
        var rotationNotice: String? = null
        val result = runInsideOverlay(onError = {
            service.save.togglingId = null
            service.feedback.sheetNotice = null
            service.feedback.sheetError = it
        }) {
            when (
                val update = setServiceActiveCheckingConflicts(
                    db = ctx.db,
                    serviceId = targetId,
                    active = active,
                    nowEpochMs = barbeariaNowEpochMs(),
                    force = force,
                )
            ) {
                is ActiveUpdateResult.NeedsConfirmation -> {
                    askOnScreen {
                        service.save.togglingId = null
                        service.feedback.confirmDeactivateId = targetId
                        service.feedback.confirmDeactivateCount = update.futureCount
                    }
                    ""
                }
                is ActiveUpdateResult.Saved -> {
                    val saved = update.service
                    val updatedOnScreen = updateScreenAfterSave {
                        service.save.togglingId = null
                        service.feedback.sheetError = null
                        val hasPendingEdits = saved != null &&
                            service.draft.editingId == targetId &&
                            (hasUnsavedServiceEdits(saved, service.draft.name, service.draft.duration, service.draft.price) ||
                                draftUnsavedProfessionals)
                        val baseNotice = when {
                            !hasPendingEdits -> SERVICE_ACTIVE_UPDATED_MESSAGE
                            active -> SERVICE_ACTIVATED_PENDING_MESSAGE
                            else -> SERVICE_DEACTIVATED_PENDING_MESSAGE
                        }
                        service.feedback.sheetNotice = update.bookingGapWarning?.let { "$baseNotice $it" } ?: baseNotice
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

private fun saveProfessionalActiveAction(
    ctx: BarbeariaScreenContext,
    proDetail: BarbeariaProDetailState,
    targetId: String,
    active: Boolean,
    force: Boolean,
) {
    if (isBarbeariaBusy(ctx)) return
    proDetail.activeSaveInFlight = true
    ctx.host.execute {
        try {
            when (
                val result = setProfessionalActiveCheckingConflicts(
                    db = ctx.db,
                    professionalId = targetId,
                    active = active,
                    nowEpochMs = barbeariaNowEpochMs(),
                    force = force,
                )
            ) {
                is ActiveUpdateResult.NeedsConfirmation -> {
                    askOnScreen {
                        proDetail.confirmDeactivateId = targetId
                        proDetail.confirmDeactivateCount = result.futureCount
                    }
                    ""
                }
                is ActiveUpdateResult.Saved -> savedOrWarn(PROFESSIONAL_ACTIVE_UPDATED_MESSAGE, result.bookingGapWarning)
            }
        } finally {
            updateScreenAfterSave { proDetail.activeSaveInFlight = false }
        }
    }
}

private fun saveProfessionalNameAction(
    ctx: BarbeariaScreenContext,
    proDetail: BarbeariaProDetailState,
    selectedProfessional: ProfessionalEntity,
    detailErrorScroll: RolagemDeErro,
) {
    if (isBarbeariaBusy(ctx)) return
    val dao = ctx.db.dao()
    val trimmed = trimCatalogName(proDetail.editName)
    val error = when {
        !hasCatalogNameText(trimmed) -> PROFESSIONAL_NAME_REQUIRED_MESSAGE
        hasDuplicateProfessionalName(trimmed, ctx.data.professionals, excludingId = selectedProfessional.id) ->
            DUPLICATE_PROFESSIONAL_NAME_MESSAGE
        else -> null
    }
    proDetail.editNameError = error
    if (error != null) {
        detailErrorScroll.mostrar("nome")
        return
    }

    val targetId = selectedProfessional.id
    proDetail.nameBeingSaved = trimmed
    ctx.host.execute {
        try {
            // Sobrevive ao giro enquanto grava; na tela recriada, proNameBeingSaved preserva o que foi digitado depois.
            finishDespiteRotation {
                ctx.db.withTransaction {
                    val latest = dao.professional(targetId)
                        ?: throw FeedbackNotice(PROFESSIONAL_DELETED_ERROR_MESSAGE)
                    if (hasDuplicateProfessionalName(trimmed, dao.allProfessionals(), excludingId = targetId)) {
                        throw FeedbackNotice(DUPLICATE_PROFESSIONAL_NAME_MESSAGE)
                    }
                    dao.saveProfessional(latest.copy(name = trimmed))
                }
            }
        } catch (saveError: Exception) {
            if (saveError !is CancellationException) {
                updateScreenAfterSave {
                    if (proDetail.selectedId == targetId && proDetail.nameBeingSaved == trimmed) {
                        proDetail.nameBeingSaved = null
                    }
                }
            }
            throw saveError
        }
        updateScreenAfterSave {
            if (proDetail.selectedId == targetId) {
                proDetail.lastSavedName = trimmed
                proDetail.nameBeingSaved = null
                if (trimCatalogName(proDetail.editName) == trimmed) {
                    proDetail.editName = trimmed
                }
            }
        }
        "Profissional salvo."
    }
}

private fun saveProfessionalServicesAction(
    ctx: BarbeariaScreenContext,
    proDetail: BarbeariaProDetailState,
    targetId: String,
    idsToSave: Set<String>,
) {
    if (isBarbeariaBusy(ctx)) return
    val dao = ctx.db.dao()
    // Enquanto grava, a escolha conta como mudança: se girar no meio, a tela recriada compara com o que chegar do banco.
    proDetail.editServicesDirty = true
    proDetail.servicesJustSavedJson = null
    proDetail.servicesSaveInFlight = true
    ctx.host.execute {
        try {
            // Sobrevive ao giro enquanto grava. Lê de volta na mesma transação: serviço apagado no meio não é gravado e
            // não pode ficar sendo esperado.
            val (savedIds, linkGap) = finishDespiteRotation {
                ctx.db.withTransaction {
                    if (dao.professional(targetId) == null) throw FeedbackNotice(PROFESSIONAL_DELETED_ERROR_MESSAGE)
                    val linkGapBefore = currentRobotLinkGap(ctx.db)
                    replaceServicesForProfessional(ctx.db, targetId, idsToSave)
                    dao.professionalServicesForProfessional(targetId).map { it.serviceId } to newRobotLinkGap(ctx.db, linkGapBefore)
                }
            }
            updateScreenAfterSave {
                if (proDetail.selectedId == targetId) {
                    proDetail.servicesJustSavedJson = encodeIdSet(savedIds)
                    proDetail.editServiceIdsJson = encodeIdSet(savedIds)
                    proDetail.editServicesDirty = false
                }
            }
            savedOrWarn("Serviços do profissional salvos.", linkGap)
        } finally {
            updateScreenAfterSave { proDetail.servicesSaveInFlight = false }
        }
    }
}

private fun submitServiceFormAction(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    derived: BarbeariaDerivedState,
    serviceErrorScroll: RolagemDeErro,
) {
    if (isBarbeariaBusy(ctx)) return
    val dao = ctx.db.dao()
    val services = ctx.data.services
    val trimmedName = trimCatalogName(service.draft.name)
    val parsedDuration = parseDurationMinutes(service.draft.duration)
    val parsedCents = parsePriceCents(service.draft.price)
    val editingServiceId = service.draft.editingId
    val nameError = when {
        !hasCatalogNameText(trimmedName) -> SERVICE_NAME_REQUIRED_MESSAGE
        hasDuplicateServiceName(trimmedName, services, excludingId = editingServiceId) ->
            DUPLICATE_SERVICE_NAME_MESSAGE
        else -> null
    }
    val priceError = servicePriceErrorMessage(service.draft.price)
    service.feedback.nameError = nameError
    service.feedback.durationError = parsedDuration == null
    service.feedback.priceError = priceError
    service.feedback.sheetError = null
    service.feedback.sheetNotice = null
    if (nameError != null || parsedDuration == null || parsedCents == null || priceError != null) {
        val firstErrorField = when {
            nameError != null -> "nome"
            parsedDuration == null -> "duracao"
            else -> "preco"
        }
        serviceErrorScroll.mostrar(firstErrorField)
        return
    }

    val existingId = editingServiceId
    val targetId = existingId ?: service.save.pendingNewId
    val selectedProIds = derived.decodedServiceProIds
    val currentService = existingId?.let { id -> services.find { it.id == id } }
    val unchangedExistingService = existingId != null &&
        currentService != null &&
        currentService.name == trimmedName &&
        currentService.durationMinutes == parsedDuration &&
        currentService.priceCents == parsedCents &&
        derived.savedServiceProfessionalIds == selectedProIds
    service.save.savingId = targetId
    service.save.savingIsNew = existingId == null
    service.save.savingName = trimmedName
    service.save.savingDuration = parsedDuration
    service.save.savingPrice = parsedCents
    service.save.savingProfessionalIdsJson = encodeIdSet(selectedProIds)
    service.save.savingUnchanged = unchangedExistingService
    service.save.togglingId = null
    service.save.savingFailureSeq = ctx.executionState?.failureSeq ?: 0
    service.save.savingInFlight = true
    ctx.host.execute {
        var priceChangeNotice: String? = null
        var linkGap: String? = null
        val result = runInsideOverlay(onError = {
            service.save.savingInFlight = false
            service.save.savingUnchanged = false
            service.save.savingId = null
            service.feedback.sheetNotice = null
            service.feedback.sheetError = it
        }) {
            // Sobrevive ao giro enquanto grava; na tela recriada, savingServiceId fecha a folha quando o serviço chegar.
            val (insertResult, futureCount, newLinkGap) = finishDespiteRotation {
                if (existingId == null) {
                    val (resultStatus, gap) = insertNewServiceIfAbsent(
                        db = ctx.db,
                        service = ServiceEntity(targetId, trimmedName, parsedDuration, parsedCents, active = true),
                        professionalIds = selectedProIds,
                    )
                    Triple(resultStatus, 0, gap)
                } else {
                    ctx.db.withTransaction {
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
                        val linkGapBefore = currentRobotLinkGap(ctx.db)
                        saveServiceWithProfessionals(
                            db = ctx.db,
                            service = ServiceEntity(targetId, trimmedName, parsedDuration, parsedCents, active),
                            professionalIds = selectedProIds,
                        )
                        Triple(NewEntityInsertResult.Saved, frozenCount, newRobotLinkGap(ctx.db, linkGapBefore))
                    }
                }
            }
            if (insertResult == NewEntityInsertResult.IdConflict) {
                updateScreenAfterSave {
                    if (service.save.pendingNewId == targetId) {
                        service.save.pendingNewId = UUID.randomUUID().toString()
                    }
                }
                throw FeedbackNotice(NEW_SERVICE_ID_CONFLICT_MESSAGE)
            }
            linkGap = newLinkGap
            if (futureCount > 0) {
                priceChangeNotice = servicePriceChangedWithFutureAppointmentsMessage(futureCount)
            }
            updateScreenAfterSave {
                service.resetAfterSaved(renewNewId = existingId == null)
            }
            "Serviço salvo."
        }
        priceChangeNotice?.let { throw FeedbackNotice(listOfNotNull(it, linkGap).joinToString(" ")) }
        savedOrWarn(result, linkGap)
    }
}

private fun submitNewProfessionalAction(
    ctx: BarbeariaScreenContext,
    newPro: BarbeariaNewProState,
    derived: BarbeariaDerivedState,
    newProErrorScroll: RolagemDeErro,
) {
    if (isBarbeariaBusy(ctx)) return
    val trimmed = trimCatalogName(newPro.name)
    val error = when {
        !hasCatalogNameText(trimmed) -> PROFESSIONAL_NAME_REQUIRED_MESSAGE
        hasDuplicateProfessionalName(trimmed, ctx.data.professionals) ->
            DUPLICATE_PROFESSIONAL_NAME_MESSAGE
        else -> null
    }
    newPro.nameError = error
    newPro.saveError = null
    if (error != null) {
        newProErrorScroll.mostrar("nome")
        return
    }

    val selectedServiceIds = derived.decodedNewProServiceIds
    val targetId = newPro.pendingNewId
    newPro.savingFailureSeq = ctx.executionState?.failureSeq ?: 0
    newPro.savingId = targetId
    ctx.host.execute {
        runInsideOverlay(onError = {
            newPro.savingId = null
            newPro.saveError = it
        }) {
            // Sobrevive ao giro enquanto grava; na tela recriada, savingNewProId fecha a folha quando o profissional chegar.
            val insertResult = finishDespiteRotation {
                insertNewProfessionalIfAbsent(
                    db = ctx.db,
                    professional = ProfessionalEntity(targetId, trimmed, active = true),
                    serviceIds = selectedServiceIds,
                )
            }
            if (insertResult == NewEntityInsertResult.IdConflict) {
                updateScreenAfterSave {
                    if (newPro.pendingNewId == targetId) {
                        newPro.pendingNewId = UUID.randomUUID().toString()
                    }
                }
                throw FeedbackNotice(NEW_PROFESSIONAL_ID_CONFLICT_MESSAGE)
            }
            updateScreenAfterSave {
                newPro.resetAfterSaved()
            }
            "Cadastro salvo. Toque no nome para configurar o expediente."
        }
    }
}

@Composable
private fun BarbeariaProfessionalDetailHost(
    ctx: BarbeariaScreenContext,
    proDetail: BarbeariaProDetailState,
    professional: ProfessionalEntity,
    selectedServiceIds: Set<String>,
    detailBackBlocked: Boolean,
    onBack: () -> Unit,
) {
    ProfessionalDetailView(
        db = ctx.db,
        data = ctx.data,
        host = ctx.host,
        professional = professional,
        editName = proDetail.editName,
        nameError = proDetail.editNameError,
        backBlocked = detailBackBlocked,
        selectedServiceIds = selectedServiceIds,
        onNameChange = {
            proDetail.editName = limitCatalogName(it)
            if (proDetail.editNameError != null) proDetail.editNameError = null
        },
        onSaveName = { detailErrorScroll ->
            saveProfessionalNameAction(ctx, proDetail, professional, detailErrorScroll)
        },
        onToggleActive = { active ->
            saveProfessionalActiveAction(ctx, proDetail, professional.id, active = active, force = active)
        },
        onToggleService = { svcId, checked ->
            if (isBarbeariaBusy(ctx)) return@ProfessionalDetailView
            val updated = if (checked) selectedServiceIds + svcId else selectedServiceIds - svcId
            proDetail.editServiceIdsJson = encodeIdSet(updated)
            proDetail.editServicesDirty = true
        },
        onSaveServices = {
            saveProfessionalServicesAction(ctx, proDetail, professional.id, selectedServiceIds)
        },
        onUnsavedScheduleChange = { dirty ->
            if (proDetail.hasUnsavedSchedule != dirty) proDetail.hasUnsavedSchedule = dirty
        },
        onScheduleActionInFlightChange = { inFlight ->
            if (proDetail.scheduleActionInFlight != inFlight) proDetail.scheduleActionInFlight = inFlight
        },
        onBack = onBack,
    )
}

@Composable
private fun BarbeariaMainListContent(
    ctx: BarbeariaScreenContext,
    scroll: ScrollState,
    service: BarbeariaServiceState,
    newPro: BarbeariaNewProState,
    proDetail: BarbeariaProDetailState,
    onEquipePositioned: (Int, Int) -> Unit,
) {
    val db = ctx.db
    val data = ctx.data
    val host = ctx.host
    val services = data.services
    val professionals = data.professionals
    val (permitirEncaixe, setPermitirEncaixe) = rememberPermitirEncaixeControl(db)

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
            onOpenInstalacao = { if (!isBarbeariaBusy(ctx)) host.openInstalacao() },
            instalacaoEnabled = !host.busy,
        )

        // TabHeader tem bottom = 8.dp e SectionHeader tem top = 16.dp (total 24.dp) e bottom = 8.dp até o cartão.
        SectionHeader(
            title = "Serviços",
            actionLabel = "+ Adicionar",
            actionContentDescription = "Adicionar serviço",
            onAction = {
                if (!isBarbeariaBusy(ctx)) {
                    service.openNew(professionals.filter { it.active }.map { it.id })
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
                        key(item.id) {
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            ServiceRow(
                                service = item,
                                noActiveProfessional = item.id in servicesWithoutActivePro,
                                onClick = {
                                    if (!isBarbeariaBusy(ctx)) {
                                        service.openEdit(
                                            item = item,
                                            proIds = data.professionalServices.filter { it.serviceId == item.id }.map { it.professionalId },
                                        )
                                    }
                                },
                                enabled = !host.busy,
                            )
                        }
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
                if (!isBarbeariaBusy(ctx)) {
                    newPro.openNew(services.map { it.id })
                }
            },
            modifier = Modifier.onGloballyPositioned {
                onEquipePositioned(it.positionInParent().y.toInt(), services.size)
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
        val workingHoursSummariesByPro = remember(data.workingHoursLoaded, data.workingHours) {
            if (!data.workingHoursLoaded) {
                emptyMap()
            } else {
                buildWorkingHoursSummaries(data.workingHours)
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
                        key(person.id) {
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            val scheduleSummary = if (!data.workingHoursLoaded) {
                                "Carregando…"
                            } else {
                                workingHoursSummariesByPro[person.id] ?: EMPTY_WORKING_HOURS_SUMMARY
                            }
                            ProfessionalRow(
                                professional = person,
                                scheduleSummary = scheduleSummary,
                                hasNoServices = person.id in professionalsWithoutActiveService,
                                onClick = {
                                    if (!isBarbeariaBusy(ctx)) {
                                        proDetail.open(
                                            person = person,
                                            serviceIds = data.professionalServices.filter { it.professionalId == person.id }.map { it.serviceId },
                                        )
                                    }
                                },
                                enabled = !host.busy,
                            )
                        }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BarbeariaServiceEditorSheet(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    nav: BarbeariaNavState,
    derived: BarbeariaDerivedState,
) {
    val executionStateNow by rememberUpdatedState(ctx.executionState)
    val busyNow by rememberUpdatedState(ctx.host.busy)
    val hasUnsavedServiceNow by rememberUpdatedState(derived.hasUnsavedServiceChanges)
    fun isSheetBusyNow(): Boolean =
        busyNow || executionStateNow?.busy == true || executionStateNow?.inFlight?.get() == true
    val closeSheet = {
        if (canDismissBarbeariaSheet(isSheetBusyNow())) {
            service.close()
            nav.pendingSectionScrollOnDiscard = false
        }
    }
    val requestCloseSheet = {
        if (canDismissBarbeariaSheet(isSheetBusyNow())) {
            if (hasUnsavedServiceNow) {
                service.feedback.confirmDiscard = true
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
                !canDismissBarbeariaSheet(isSheetBusyNow()) -> false
                hasUnsavedServiceNow -> {
                    service.feedback.confirmDiscard = true
                    false
                }
                else -> true
            }
        },
    )
    val fechamento = rememberFechamentoDaFolha(
        sheetState = sheetState,
        podeFechar = canDismissBarbeariaSheet(ctx.host.busy || ctx.executionState?.busy == true),
        onFechar = closeSheet,
        podeFecharAoVivo = { canDismissBarbeariaSheet(isSheetBusyNow()) },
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
            passoAnterior = if (derived.hasUnsavedServiceChanges) {
                { service.feedback.confirmDiscard = true }
            } else {
                null
            },
        )
        BarbeariaServiceFormBody(ctx, service, derived, requestCloseSheet)
    }
}

@Composable
private fun BarbeariaServiceFormBody(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    derived: BarbeariaDerivedState,
    onRequestClose: () -> Unit,
) {
    val serviceScroll = rememberScrollState()
    val serviceErrorScroll = rememberRolagemDeErro(serviceScroll)
    val data = ctx.data
    val host = ctx.host
    val services = data.services
    val editingServiceId = service.draft.editingId
    val editingService = derived.editingService
    // Novo serviço espera serviços e equipe chegarem (para fechar se já gravou e não apagar vínculos ao editar).
    val linksReady = data.servicesLoaded && data.professionalsLoaded && (editingServiceId == null || data.professionalServicesLoaded)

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
                    selectedName = service.draft.selectedSuggestionName,
                    enabled = !host.busy,
                    onSelect = { suggestion ->
                        if (isBarbeariaBusy(ctx)) return@ServiceSuggestionsStrip
                        service.clearSavingAfterEdit()
                        service.draft.selectedSuggestionName = suggestion.name
                        service.draft.name = suggestion.name
                        service.draft.duration = suggestion.durationMinutes.toString()
                        service.draft.price = ""
                        service.feedback.nameError = null
                        service.feedback.durationError = false
                        service.feedback.priceError = null
                    },
                )
            }
        }

        // readOnly (e não enabled = false) trava edição durante a gravação sem tirar o foco nem piscar cor.
        OutlinedTextField(
            value = service.draft.name,
            onValueChange = {
                if (isBarbeariaBusy(ctx)) return@OutlinedTextField
                service.clearSavingAfterEdit()
                service.draft.name = limitCatalogName(it)
                service.draft.selectedSuggestionName = null
                if (service.feedback.nameError != null) service.feedback.nameError = null
                service.feedback.sheetError = null
                service.feedback.sheetNotice = null
            },
            readOnly = host.busy,
            label = { Text("Nome do serviço") },
            singleLine = true,
            isError = service.feedback.nameError != null,
            supportingText = service.feedback.nameError?.let { message ->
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
            value = service.draft.duration,
            onValueChange = {
                if (isBarbeariaBusy(ctx)) return@OutlinedTextField
                service.clearSavingAfterEdit()
                service.draft.duration = it
                if (service.feedback.durationError && parseDurationMinutes(it) != null) service.feedback.durationError = false
                service.feedback.sheetError = null
                service.feedback.sheetNotice = null
            },
            readOnly = host.busy,
            label = { Text("Duração em minutos") },
            singleLine = true,
            isError = service.feedback.durationError,
            supportingText = if (service.feedback.durationError) {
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
            value = service.draft.price,
            onValueChange = {
                if (isBarbeariaBusy(ctx)) return@OutlinedTextField
                service.clearSavingAfterEdit()
                service.draft.price = it
                if (service.feedback.priceError != null) {
                    service.feedback.priceError = servicePriceErrorMessage(it)
                }
                service.feedback.sheetError = null
                service.feedback.sheetNotice = null
            },
            readOnly = host.busy,
            label = { Text("Preço em reais") },
            prefix = { Text("R$ ") },
            singleLine = true,
            isError = service.feedback.priceError != null,
            supportingText = service.feedback.priceError?.let { message ->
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

        BarbeariaServiceProfessionalsSection(ctx, service, derived.decodedServiceProIds, linksReady)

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
                            saveServiceActiveAction(
                                ctx = ctx,
                                service = service,
                                draftUnsavedProfessionals = derived.hasUnsavedServiceProfessionals,
                                targetId = editingService.id,
                                active = active,
                                force = active,
                            )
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

        val sheetError = service.feedback.sheetError?.takeIf { it.isNotBlank() }
        val sheetNotice = service.feedback.sheetNotice?.takeIf { it.isNotBlank() }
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
            enabled = !host.busy && ctx.executionState?.busy != true && linksReady,
            onClick = { submitServiceFormAction(ctx, service, derived, serviceErrorScroll) },
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) {
            Text(
                text = if (editingServiceId == null) "Adicionar serviço" else "Salvar serviço",
                style = MaterialTheme.typography.titleMedium,
            )
        }

        TextButton(
            enabled = !host.busy && ctx.executionState?.busy != true,
            onClick = onRequestClose,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("Cancelar", style = MaterialTheme.typography.labelLarge)
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun BarbeariaServiceProfessionalsSection(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    selectedServiceProIds: Set<String>,
    linksReady: Boolean,
) {
    val professionals = ctx.data.professionals
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Quem faz este serviço",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        if (!ctx.data.professionalsLoaded) {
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
                key(person.id) {
                    val checked = person.id in selectedServiceProIds
                    CheckableOptionRow(
                        label = person.name,
                        badge = if (!person.active) "Pausado" else null,
                        checked = checked,
                        enabled = !ctx.host.busy && linksReady,
                        onCheckedChange = { isChecked ->
                            if (isBarbeariaBusy(ctx)) return@CheckableOptionRow
                            service.clearSavingAfterEdit()
                            val updated = if (isChecked) selectedServiceProIds + person.id else selectedServiceProIds - person.id
                            service.draft.professionalIdsJson = encodeIdSet(updated)
                            service.draft.professionalsDirty = true
                        },
                    )
                }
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BarbeariaNewProfessionalSheet(
    ctx: BarbeariaScreenContext,
    newPro: BarbeariaNewProState,
    nav: BarbeariaNavState,
    derived: BarbeariaDerivedState,
) {
    val executionStateNow by rememberUpdatedState(ctx.executionState)
    val busyNow by rememberUpdatedState(ctx.host.busy)
    val hasUnsavedNewProNow by rememberUpdatedState(derived.hasUnsavedNewProChanges)
    fun isSheetBusyNow(): Boolean =
        busyNow || executionStateNow?.busy == true || executionStateNow?.inFlight?.get() == true
    val closeSheet = {
        if (canDismissBarbeariaSheet(isSheetBusyNow())) {
            newPro.close()
            nav.pendingSectionScrollOnDiscard = false
        }
    }
    val requestCloseSheet = {
        if (canDismissBarbeariaSheet(isSheetBusyNow())) {
            if (hasUnsavedNewProNow) {
                newPro.confirmDiscard = true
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
                !canDismissBarbeariaSheet(isSheetBusyNow()) -> false
                hasUnsavedNewProNow -> {
                    newPro.confirmDiscard = true
                    false
                }
                else -> true
            }
        },
    )
    val fechamento = rememberFechamentoDaFolha(
        sheetState = sheetState,
        podeFechar = canDismissBarbeariaSheet(ctx.host.busy || ctx.executionState?.busy == true),
        onFechar = closeSheet,
        podeFecharAoVivo = { canDismissBarbeariaSheet(isSheetBusyNow()) },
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
            passoAnterior = if (derived.hasUnsavedNewProChanges) {
                { newPro.confirmDiscard = true }
            } else {
                null
            },
        )
        BarbeariaNewProFormBody(ctx, newPro, derived, requestCloseSheet)
    }
}

@Composable
private fun BarbeariaNewProFormBody(
    ctx: BarbeariaScreenContext,
    newPro: BarbeariaNewProState,
    derived: BarbeariaDerivedState,
    onRequestClose: () -> Unit,
) {
    val newProScroll = rememberScrollState()
    val newProErrorScroll = rememberRolagemDeErro(newProScroll)
    val data = ctx.data
    val host = ctx.host
    val services = data.services
    val selectedNewProServiceIds = derived.decodedNewProServiceIds
    // Novo profissional espera serviços e equipe chegarem (para não gravar com zero vínculos nem antes de fechar se já gravou).
    val newProLinksReady = data.servicesLoaded && data.professionalsLoaded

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
            value = newPro.name,
            onValueChange = {
                if (isBarbeariaBusy(ctx)) return@OutlinedTextField
                newPro.clearSavingAfterEdit()
                newPro.name = limitCatalogName(it)
                if (newPro.nameError != null) newPro.nameError = null
                newPro.saveError = null
            },
            readOnly = host.busy,
            label = { Text("Nome do profissional") },
            singleLine = true,
            isError = newPro.nameError != null,
            supportingText = newPro.nameError?.let { message ->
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
                    key(service.id) {
                        val checked = service.id in selectedNewProServiceIds
                        CheckableOptionRow(
                            label = service.name,
                            badge = if (!service.active) "Inativo" else null,
                            checked = checked,
                            enabled = !host.busy && newProLinksReady,
                            onCheckedChange = { isChecked ->
                                if (isBarbeariaBusy(ctx)) return@CheckableOptionRow
                                newPro.clearSavingAfterEdit()
                                val updated = if (isChecked) selectedNewProServiceIds + service.id else selectedNewProServiceIds - service.id
                                newPro.serviceIdsJson = encodeIdSet(updated)
                                newPro.servicesDirty = true
                            },
                        )
                    }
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
        newPro.saveError?.takeIf { it.isNotBlank() }?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }

        Button(
            enabled = !host.busy && ctx.executionState?.busy != true && newProLinksReady,
            onClick = { submitNewProfessionalAction(ctx, newPro, derived, newProErrorScroll) },
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) {
            Text("Adicionar profissional", style = MaterialTheme.typography.titleMedium)
        }

        TextButton(
            enabled = !host.busy && ctx.executionState?.busy != true,
            onClick = onRequestClose,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("Cancelar", style = MaterialTheme.typography.labelLarge)
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun BarbeariaConfirmationDialogs(
    ctx: BarbeariaScreenContext,
    service: BarbeariaServiceState,
    newPro: BarbeariaNewProState,
    proDetail: BarbeariaProDetailState,
    nav: BarbeariaNavState,
    derived: BarbeariaDerivedState,
) {
    val confirmDeactivateService = derived.confirmDeactivateService
    if (confirmDeactivateService != null && service.draft.sheetOpen && !derived.clearForSectionRequest) {
        AlertDialog(
            onDismissRequest = { if (!isBarbeariaBusy(ctx)) service.feedback.confirmDeactivateId = null },
            title = { BarbeariaDialogTitleText("Desativar serviço?") },
            text = {
                Text(
                    text = deactivateWithFutureAppointmentsMessage(
                        name = confirmDeactivateService.name,
                        futureCount = service.feedback.confirmDeactivateCount,
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !ctx.host.busy && ctx.executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (isBarbeariaBusy(ctx)) return@TextButton
                        service.feedback.confirmDeactivateId = null
                        saveServiceActiveAction(
                            ctx = ctx,
                            service = service,
                            draftUnsavedProfessionals = derived.hasUnsavedServiceProfessionals,
                            targetId = confirmDeactivateService.id,
                            active = false,
                            force = true,
                        )
                    },
                ) {
                    BarbeariaDialogButtonText("Desativar")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !ctx.host.busy && ctx.executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (isBarbeariaBusy(ctx)) return@TextButton
                        service.feedback.confirmDeactivateId = null
                    },
                ) {
                    BarbeariaDialogButtonText("Cancelar")
                }
            },
        )
    }

    val confirmDeactivatePro = derived.confirmDeactivatePro
    if (confirmDeactivatePro != null && derived.selectedProfessional?.id == confirmDeactivatePro.id && !derived.clearForSectionRequest) {
        AlertDialog(
            onDismissRequest = { if (!isBarbeariaBusy(ctx)) proDetail.confirmDeactivateId = null },
            title = { BarbeariaDialogTitleText("Desativar profissional?") },
            text = {
                Text(
                    text = deactivateWithFutureAppointmentsMessage(
                        name = confirmDeactivatePro.name,
                        futureCount = proDetail.confirmDeactivateCount,
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !ctx.host.busy && ctx.executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (isBarbeariaBusy(ctx)) return@TextButton
                        proDetail.confirmDeactivateId = null
                        saveProfessionalActiveAction(
                            ctx = ctx,
                            proDetail = proDetail,
                            targetId = confirmDeactivatePro.id,
                            active = false,
                            force = true,
                        )
                    },
                ) {
                    BarbeariaDialogButtonText("Desativar")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !ctx.host.busy && ctx.executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (isBarbeariaBusy(ctx)) return@TextButton
                        proDetail.confirmDeactivateId = null
                    },
                ) {
                    BarbeariaDialogButtonText("Cancelar")
                }
            },
        )
    }

    if (service.feedback.confirmDiscard && service.draft.sheetOpen && !derived.clearForSectionRequest) {
        ConfirmDiscardChangesDialog(
            busy = ctx.host.busy || ctx.executionState?.busy == true,
            continueBusy = ctx.host.busy || ctx.executionState?.busy == true,
            onContinueEditing = {
                if (isBarbeariaBusy(ctx)) return@ConfirmDiscardChangesDialog
                service.feedback.confirmDiscard = false
                nav.pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (canDismissBarbeariaSheet(isBarbeariaBusy(ctx))) {
                    val shouldScroll = nav.pendingSectionScrollOnDiscard
                    nav.pendingSectionScrollOnDiscard = false
                    service.close()
                    if (shouldScroll) {
                        nav.pendingInitialScroll = true
                    }
                }
            },
        )
    }

    if (newPro.confirmDiscard && newPro.sheetOpen && !derived.clearForSectionRequest) {
        ConfirmDiscardChangesDialog(
            busy = ctx.host.busy || ctx.executionState?.busy == true,
            continueBusy = ctx.host.busy || ctx.executionState?.busy == true,
            onContinueEditing = {
                if (isBarbeariaBusy(ctx)) return@ConfirmDiscardChangesDialog
                newPro.confirmDiscard = false
                nav.pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (canDismissBarbeariaSheet(isBarbeariaBusy(ctx))) {
                    val shouldScroll = nav.pendingSectionScrollOnDiscard
                    nav.pendingSectionScrollOnDiscard = false
                    newPro.close()
                    if (shouldScroll) {
                        nav.pendingInitialScroll = true
                    }
                }
            },
        )
    }

    if (proDetail.confirmDiscard && derived.selectedProfessional != null && !derived.clearForSectionRequest) {
        val allowContinueDuringNameSave = proDetail.nameBeingSaved != null &&
            !proDetail.activeSaveInFlight &&
            !proDetail.servicesSaveInFlight &&
            !proDetail.scheduleActionInFlight
        val dialogBusy = ctx.host.busy || ctx.executionState?.busy == true
        ConfirmDiscardChangesDialog(
            busy = dialogBusy,
            continueBusy = dialogBusy && !allowContinueDuringNameSave,
            onContinueEditing = {
                val allowNow = proDetail.nameBeingSaved != null &&
                    !proDetail.activeSaveInFlight &&
                    !proDetail.servicesSaveInFlight &&
                    !proDetail.scheduleActionInFlight
                if (isBarbeariaBusy(ctx) && !allowNow) return@ConfirmDiscardChangesDialog
                proDetail.confirmDiscard = false
                nav.pendingSectionScrollOnDiscard = false
            },
            onDiscard = {
                if (canDismissBarbeariaSheet(isBarbeariaBusy(ctx))) {
                    val shouldScroll = nav.pendingSectionScrollOnDiscard
                    nav.pendingSectionScrollOnDiscard = false
                    proDetail.close(nav)
                    if (shouldScroll) {
                        nav.pendingInitialScroll = true
                    }
                }
            },
        )
    }
}

@Composable
private fun ConfirmDiscardChangesDialog(
    busy: Boolean,
    continueBusy: Boolean,
    onContinueEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!continueBusy) onContinueEditing() },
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
                enabled = !continueBusy,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = { if (!continueBusy) onContinueEditing() },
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
    onSaveName: (RolagemDeErro) -> Unit,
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
                        onClick = { onSaveName(detailErrorScroll) },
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
                            key(service.id) {
                                CheckableOptionRow(
                                    label = service.name,
                                    badge = if (!service.active) "Inativo" else null,
                                    checked = service.id in selectedServiceIds,
                                    enabled = !host.busy && data.servicesLoaded && data.professionalServicesLoaded,
                                    onCheckedChange = { checked -> onToggleService(service.id, checked) },
                                )
                            }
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
                val actionText: @Composable () -> Unit = {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (actionContentDescription != null) {
                    Box(Modifier.clearAndSetSemantics {}) { actionText() }
                } else {
                    actionText()
                }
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
                                borderColor = MaterialTheme.colorScheme.outline,
                                selectedBorderColor = BarberColors.ChipSelected,
                                disabledBorderColor = MaterialTheme.colorScheme.outlineVariant,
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
