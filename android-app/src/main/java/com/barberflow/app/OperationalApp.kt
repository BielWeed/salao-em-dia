package com.barberflow.app

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.data.*
import com.barberflow.app.data.withContextExactVm
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.instalacao.BateriaScreen
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.rememberEtapasPendentes
import com.barberflow.app.instalacao.rememberRoboGuiaActionState
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ClientesScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.InstalacaoItemScreen
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.FeedbackBanner
import com.barberflow.app.ui.FeedbackKind
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.LocalFeedbackBottomReserve
import com.barberflow.app.ui.feedbackAutoDismissMs
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.operationalExecute
import com.barberflow.app.ui.parseFeedbackKind
import com.barberflow.app.ui.rememberFilePickerGuard
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

internal const val EXPORT_LIMIT_WARNING_MESSAGE =
    "Todos os dados foram exportados. Este arquivo excede 25 MB ou 60 mil registros e não pode ser restaurado nesta versão. Guarde-o para consulta ou migração assistida."
internal const val EXPORT_ERROR_MESSAGE =
    "Exportação não concluída. Seus dados locais permanecem disponíveis."
internal const val EXPORT_OUT_OF_MEMORY_MESSAGE =
    "Faltou memória no celular para fazer a cópia. Feche outros apps e tente novamente. Seus dados locais permanecem disponíveis."
internal const val RESTORE_COMPLETE_MESSAGE =
    "Catálogo e agenda restaurados. Automação pausada; respostas antigas não serão reenviadas."
internal const val RESTORE_PREFERENCES_CLEANUP_NOTICE =
    "Catálogo e agenda restaurados. A automação permanece pausada, mas não foi possível limpar suas preferências. Confira o consentimento em Instalação › Ligar o robô antes de reativar."
internal const val ERASE_COMPLETE_MESSAGE =
    "Dados excluídos. Automação pausada e consentimento removido."
internal const val ERASE_PREFERENCES_CLEANUP_NOTICE =
    "Dados excluídos. A automação permanece pausada, mas não foi possível limpar suas preferências. Confira o consentimento em Instalação › Ligar o robô antes de reativar."
internal const val CONVERSATIONS_RETRY_MIN_MS = 600L
private val ONBOARDING_MESSAGING_KEYS = setOf(
    "paused",
    "operational",
    "op_hourly_limit_paused",
    "op_hourly_limit_resume_at",
)

internal fun exportBackupFailureMessage(error: Throwable): String = when (error) {
    is OutOfMemoryError -> EXPORT_OUT_OF_MEMORY_MESSAGE
    else -> EXPORT_ERROR_MESSAGE
}

/**
 * Envolve a criação e a coleta de um [Flow] do banco com [Flow.catch], preservando sempre
 * [CancellationException] e erros fatais fora de [Exception].
 */
internal fun <T> safeDatabaseFlow(
    create: () -> Flow<T>,
    onFailure: () -> Unit = {},
): Flow<T> = flow {
    emitAll(create())
}.catch { error ->
    if (error is CancellationException) throw error
    if (error !is Exception) throw error
    Log.w("OperationalApp", "safeDatabaseFlow falhou: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
    onFailure()
}

internal fun <T> distinctSafeDatabaseFlow(
    create: () -> Flow<T>,
    onFailure: () -> Unit = {},
): Flow<T> = safeDatabaseFlow(
    create = { create().distinctUntilChanged() },
    onFailure = onFailure,
)

internal enum class OpenRequestChannel {
    UPDATES,
    ACTIVATION,
    ROBO_GUIA,
    BATERIA,
    TAB,
}

internal data class OpenRequestTrackerState(
    val nextOrder: Int = 0,
    val seenUpdates: Int = 0,
    val orderUpdates: Int = 0,
    val seenActivation: Int = 0,
    val orderActivation: Int = 0,
    val seenRoboGuia: Int = 0,
    val orderRoboGuia: Int = 0,
    val seenBateria: Int = 0,
    val orderBateria: Int = 0,
    val seenTab: Int = 0,
    val orderTab: Int = 0,
) {
    fun observe(
        openUpdatesRequest: Int,
        openActivationRequest: Int,
        openRoboGuiaRequest: Int,
        openBateriaRequest: Int,
        openTabRequest: Int,
    ): OpenRequestTrackerState {
        val newlySeen = buildList {
            if (openUpdatesRequest > seenUpdates) add(OpenRequestChannel.UPDATES to openUpdatesRequest)
            if (openActivationRequest > seenActivation) add(OpenRequestChannel.ACTIVATION to openActivationRequest)
            if (openRoboGuiaRequest > seenRoboGuia) add(OpenRequestChannel.ROBO_GUIA to openRoboGuiaRequest)
            if (openBateriaRequest > seenBateria) add(OpenRequestChannel.BATERIA to openBateriaRequest)
            if (openTabRequest > seenTab) add(OpenRequestChannel.TAB to openTabRequest)
        }.sortedBy { it.second }
        if (newlySeen.isEmpty()) return this
        var next = nextOrder
        var sUpdates = seenUpdates
        var oUpdates = orderUpdates
        var sActivation = seenActivation
        var oActivation = orderActivation
        var sRoboGuia = seenRoboGuia
        var oRoboGuia = orderRoboGuia
        var sBateria = seenBateria
        var oBateria = orderBateria
        var sTab = seenTab
        var oTab = orderTab
        for ((channel, value) in newlySeen) {
            next += 1
            when (channel) {
                OpenRequestChannel.UPDATES -> {
                    sUpdates = value
                    oUpdates = next
                }
                OpenRequestChannel.ACTIVATION -> {
                    sActivation = value
                    oActivation = next
                }
                OpenRequestChannel.ROBO_GUIA -> {
                    sRoboGuia = value
                    oRoboGuia = next
                }
                OpenRequestChannel.BATERIA -> {
                    sBateria = value
                    oBateria = next
                }
                OpenRequestChannel.TAB -> {
                    sTab = value
                    oTab = next
                }
            }
        }
        return OpenRequestTrackerState(
            nextOrder = next,
            seenUpdates = sUpdates,
            orderUpdates = oUpdates,
            seenActivation = sActivation,
            orderActivation = oActivation,
            seenRoboGuia = sRoboGuia,
            orderRoboGuia = oRoboGuia,
            seenBateria = sBateria,
            orderBateria = oBateria,
            seenTab = sTab,
            orderTab = oTab,
        )
    }

    fun latestPendingDestination(
        openUpdatesRequest: Int,
        handledOpenUpdatesRequest: Int,
        openActivationRequest: Int,
        handledOpenActivationRequest: Int,
        openRoboGuiaRequest: Int,
        handledOpenRoboGuiaRequest: Int,
        openBateriaRequest: Int,
        handledOpenBateriaRequest: Int,
        openTabRequest: Int,
        handledOpenTabRequest: Int,
        openTab: MainTab?,
    ): Destination? {
        var winningOrder = Int.MIN_VALUE
        var winningDestination: Destination? = null
        fun consider(order: Int, destination: Destination) {
            if (order >= winningOrder) {
                winningOrder = order
                winningDestination = destination
            }
        }
        if (openUpdatesRequest > handledOpenUpdatesRequest) {
            consider(orderUpdates, Destination.InstalacaoItem(InstallItem.ATUALIZACOES))
        }
        if (openActivationRequest > handledOpenActivationRequest) {
            consider(orderActivation, Destination.InstalacaoItem(InstallItem.ATIVACAO))
        }
        if (openRoboGuiaRequest > handledOpenRoboGuiaRequest) {
            consider(orderRoboGuia, Destination.RoboGuia)
        }
        if (openBateriaRequest > handledOpenBateriaRequest) {
            consider(orderBateria, Destination.Bateria)
        }
        if (openTabRequest > handledOpenTabRequest && openTab != null) {
            consider(orderTab, Destination.Tab(openTab))
        }
        return winningDestination
    }

    fun encode(): IntArray = intArrayOf(
        nextOrder,
        seenUpdates,
        orderUpdates,
        seenActivation,
        orderActivation,
        seenRoboGuia,
        orderRoboGuia,
        seenBateria,
        orderBateria,
        seenTab,
        orderTab,
    )

    companion object {
        fun decode(raw: IntArray?): OpenRequestTrackerState {
            if (raw == null || raw.size != 11) return OpenRequestTrackerState()
            return OpenRequestTrackerState(
                nextOrder = raw[0],
                seenUpdates = raw[1],
                orderUpdates = raw[2],
                seenActivation = raw[3],
                orderActivation = raw[4],
                seenRoboGuia = raw[5],
                orderRoboGuia = raw[6],
                seenBateria = raw[7],
                orderBateria = raw[8],
                seenTab = raw[9],
                orderTab = raw[10],
            )
        }

        val Saver: Saver<OpenRequestTrackerState, IntArray> = Saver(
            save = { it.encode() },
            restore = { decode(it) },
        )
    }
}

internal class OperationalDataFlows(
    val services: () -> Flow<List<ServiceEntity>>,
    val professionals: () -> Flow<List<ProfessionalEntity>>,
    val clients: () -> Flow<List<ClientEntity>>,
    val appointments: () -> Flow<List<AppointmentEntity>>,
    val workingHours: () -> Flow<List<WorkingHoursEntity>>,
    val timeBlocks: () -> Flow<List<TimeBlockEntity>>,
    val messagingBindings: () -> Flow<List<MessagingBindingEntity>>,
    val settings: () -> Flow<BotSettingsEntity?>,
    // Salão: vínculo profissional↔serviço (cada profissional só atende os serviços dela).
    val professionalServices: () -> Flow<List<ProfessionalServiceEntity>> = { flowOf(emptyList()) },
    /** Conversas do robô (para o cartão "Esperando atendimento" da tela Clientes). */
    val conversations: () -> Flow<List<ConversationSessionEntity>> = { flowOf(emptyList()) },
) {
    companion object {
        fun from(db: AppDatabase): OperationalDataFlows = OperationalDataFlows(
            services = { db.dao().services() },
            professionals = { db.dao().professionals() },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
            professionalServices = { db.dao().professionalServices() },
            conversations = { db.dao().humanConversationsFlow() },
        )
    }
}

/**
 * Dono do banco e das ações que gravam (exportar, restaurar, apagar, `execute`, aviso de resultado).
 * Onde o usuário está vem de [AppNavigationState] (sobrevive à rotação); cada tela recebe o banco, os dados já
 * lidos ([AppData]) e as ações do host ([ScreenHost]). O host não rola: cada tela rola por conta própria.
 * Mensagens do WhatsApp exigem consentimento explícito e ativação do aparelho.
 */
@Composable
fun OperationalApp(
    db: AppDatabase,
    initialState: AppNavigationState? = null,
    openUpdatesRequest: Int = 0,
    openActivationRequest: Int = 0,
    openTabRequest: Int = 0,
    openTab: MainTab? = null,
    openRoboGuiaRequest: Int = 0,
    openBateriaRequest: Int = 0,
    onInitialStateConsumed: () -> Unit = {},
) {
    val defaultFlows = remember(db) { OperationalDataFlows.from(db) }
    OperationalApp(
        db = db,
        initialState = initialState,
        dataFlows = defaultFlows,
        openUpdatesRequest = openUpdatesRequest,
        openActivationRequest = openActivationRequest,
        openTabRequest = openTabRequest,
        openTab = openTab,
        openRoboGuiaRequest = openRoboGuiaRequest,
        openBateriaRequest = openBateriaRequest,
        onInitialStateConsumed = onInitialStateConsumed,
    )
}

@Composable
internal fun OperationalApp(
    db: AppDatabase,
    initialState: AppNavigationState? = null,
    dataFlows: OperationalDataFlows,
    openUpdatesRequest: Int = 0,
    openActivationRequest: Int = 0,
    openTabRequest: Int = 0,
    openTab: MainTab? = null,
    openRoboGuiaRequest: Int = 0,
    openBateriaRequest: Int = 0,
    onInitialStateConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val executionState = rememberOperationalExecutionState()
    // Arquivo danificado: a tela própria toma o lugar de tudo, antes de qualquer leitura.
    val dano by remember(appContext) { BancoDanificado.observar(appContext) }.collectAsState()
    dano?.let {
        LaunchedEffect(it, executionState.pendingFeedback) { executionState.clearPendingFeedback() }
        DadosDanificadosTela(db, it)
        return
    }
    val scope = rememberCoroutineScope()
    // Falha ao abrir/ler o banco não pode fechar o app: mostra a tela de recuperação e tenta de novo sob pedido.
    var dbReadFailed by remember(db, dataFlows) { mutableStateOf(false) }
    var dbRetry by remember(db, dataFlows) { mutableIntStateOf(0) }
    val onDbFailure: () -> Unit = { dbReadFailed = true }
    val servicesOrNull: List<ServiceEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.services, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val professionalsOrNull: List<ProfessionalEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.professionals, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val professionalServicesOrNull: List<ProfessionalServiceEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.professionalServices, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val clientsOrNull: List<ClientEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.clients, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val appointmentsOrNull: List<AppointmentEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.appointments, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val workingHoursOrNull: List<WorkingHoursEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.workingHours, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val timeBlocksOrNull: List<TimeBlockEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.timeBlocks, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val messagingBindingsOrNull: List<MessagingBindingEntity>? by remember(dataFlows, dbRetry) { distinctSafeDatabaseFlow(dataFlows.messagingBindings, onDbFailure) }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    // Leitura OPCIONAL (só alimenta o cartão "Esperando atendimento"): se a tabela das conversas falhar, o cartão some e o
    // app segue, como a tela Instalação já faz. Não vira a tela cheia de "Não deu para abrir seus dados".
    // Só esta leitura falha em silêncio de propósito (não derruba o app), mas Clientes avisa: o cartão "Esperando o barbeiro" sumiria sem explicação.
    // Não zera no retry: o collectAsState guarda a última lista até o novo fluxo emitir, então limpar antes piscaria estado velho.
    var conversationsFailed by remember(db, dataFlows) { mutableStateOf(false) }
    // "Tentando…": número da tentativa pedida no botão, a última que respondeu (bem ou mal) e a última que já ficou o tempo
    // mínimo na tela. Sem o mínimo, uma falha imediata voltaria no mesmo quadro e o botão pareceria morto.
    var retrySeq by remember(db, dataFlows) { mutableIntStateOf(0) }
    var retryAnswered by remember(db, dataFlows) { mutableIntStateOf(0) }
    var retryShown by remember(db, dataFlows) { mutableIntStateOf(0) }
    fun isRetryingConversations(): Boolean = minOf(retryAnswered, retryShown) < retrySeq
    LaunchedEffect(db, dataFlows, retrySeq) {
        val seq = retrySeq
        withContext(Dispatchers.Main.immediate) { delay(CONVERSATIONS_RETRY_MIN_MS) }
        retryShown = seq
    }
    val conversationsOrNull: List<ConversationSessionEntity>? by remember(dataFlows, dbRetry) {
        val seq = retrySeq
        safeDatabaseFlow(
            create = { dataFlows.conversations().distinctUntilChanged().onEach { conversationsFailed = false; retryAnswered = seq } },
            onFailure = { conversationsFailed = true; retryAnswered = seq },
        )
    }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.STARTED)
    val botSettingsState: LoadedBotSettings by remember(dataFlows, dbRetry) {
        safeDatabaseFlow(
            create = { dataFlows.settings().distinctUntilChanged().map { LoadedBotSettings(loaded = true, settings = it) } },
            onFailure = onDbFailure,
        )
    }.collectAsStateWithLifecycle(initialValue = LoadedBotSettings(loaded = false, settings = null), minActiveState = Lifecycle.State.STARTED)
    val botSettings: BotSettingsEntity? = botSettingsState.settings
    val storeZoneLoaded = botSettingsState.loaded
    val onboardingPreferences = remember(appContext) { appContext.getSharedPreferences("onboarding", android.content.Context.MODE_PRIVATE) }
    var nav by rememberSaveable(stateSaver = AppNavigationState.Saver) {
        mutableStateOf(initialState ?: AppNavigationState(showOnboarding = !onboardingPreferences.getBoolean("completed", false)))
    }
    // Só limpa o destino inicial pendente da MainActivity depois que todas as leituras obrigatórias do banco
    // responderem sem falha (cobre banco vazio saudável, mas evita limpar antes de corrupção a frio ou parcial
    // acionar DadosDanificadosTela e desmontar `nav`).
    val hadInitialState = remember { initialState != null }
    val currentOnInitialStateConsumed by rememberUpdatedState(onInitialStateConsumed)
    val dbHealthy = !dbReadFailed &&
        servicesOrNull != null &&
        professionalsOrNull != null &&
        professionalServicesOrNull != null &&
        clientsOrNull != null &&
        appointmentsOrNull != null &&
        workingHoursOrNull != null &&
        timeBlocksOrNull != null &&
        messagingBindingsOrNull != null &&
        storeZoneLoaded
    LaunchedEffect(dbHealthy) {
        if (hadInitialState && dbHealthy) currentOnInitialStateConsumed()
    }
    // Sobrevive à recriação (e a erro temporário de leitura) para atender cada aviso uma vez só.
    var handledOpenUpdatesRequest by rememberSaveable { mutableIntStateOf(0) }
    var handledOpenActivationRequest by rememberSaveable { mutableIntStateOf(0) }
    var handledOpenRoboGuiaRequest by rememberSaveable { mutableIntStateOf(0) }
    var handledOpenBateriaRequest by rememberSaveable { mutableIntStateOf(0) }
    var handledOpenTabRequest by rememberSaveable { mutableIntStateOf(0) }
    var openRequestTracker by rememberSaveable(stateSaver = OpenRequestTrackerState.Saver) {
        mutableStateOf(OpenRequestTrackerState())
    }
    // Se a notificação chegou durante uma gravação, preserva o aviso de erro/atenção que nascer dela ao navegar.
    var deferredNotificationFeedbackSeq by rememberSaveable { mutableIntStateOf(-1) }
    if (dbReadFailed) {
        DatabaseReadErrorScreen(onRetry = { dbReadFailed = false; dbRetry += 1 })
        return
    }
    val services = servicesOrNull.orEmpty()
    val professionals = professionalsOrNull.orEmpty()
    val professionalServices = professionalServicesOrNull.orEmpty()
    val clients = clientsOrNull.orEmpty()
    val appointments = appointmentsOrNull.orEmpty()
    val workingHours = workingHoursOrNull.orEmpty()
    val timeBlocks = timeBlocksOrNull.orEmpty()
    val appointmentsLoaded = appointmentsOrNull != null &&
        servicesOrNull != null &&
        professionalsOrNull != null &&
        professionalServicesOrNull != null &&
        clientsOrNull != null &&
        workingHoursOrNull != null &&
        timeBlocksOrNull != null
    val remarcarSheetLoaded = storeZoneLoaded &&
        appointmentsLoaded &&
        messagingBindingsOrNull != null
    val messagingBindings = messagingBindingsOrNull.orEmpty()
    val zone = remember(botSettings?.timezone) { runCatching { ZoneId.of(botSettings?.timezone ?: "America/Sao_Paulo") }.getOrDefault(ZoneId.of("America/Sao_Paulo")) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var feedbackKindName by rememberSaveable { mutableStateOf(FeedbackKind.SUCCESS.name) }
    var feedbackSeq by rememberSaveable { mutableIntStateOf(0) }
    val feedbackKind = parseFeedbackKind(feedbackKindName)
    val showFeedback: (String, FeedbackKind) -> Unit = { message, kind ->
        feedback = message
        feedbackKindName = if (message.isNotEmpty()) kind.name else FeedbackKind.SUCCESS.name
        if (message.isNotEmpty()) feedbackSeq += 1
    }
    val clearFeedback = {
        feedback = ""
        feedbackKindName = FeedbackKind.SUCCESS.name
    }
    LaunchedEffect(feedback, feedbackKind, feedbackSeq) {
        if (feedback.isNotEmpty()) {
            val expectedSeq = feedbackSeq
            val dismissMs = feedbackAutoDismissMs(feedbackKind)
            if (dismissMs != null) {
                withContext(Dispatchers.Main.immediate) { delay(dismissMs) }
                if (feedbackSeq == expectedSeq) {
                    clearFeedback()
                }
            }
        }
    }
    val busy = executionState.busy
    // Em texto (e não Uri) para sobreviver à rotação enquanto o diálogo de restaurar está aberto.
    var restoreUriText by rememberSaveable { mutableStateOf<String?>(null) }
    var appointmentActionsId by rememberSaveable { mutableStateOf<String?>(null) }
    val executeInFlight = executionState.inFlight
    val compositionToken = remember { Any() }
    val currentShowFeedback by rememberUpdatedState(showFeedback)
    val hostLifecycleOwner = LocalLifecycleOwner.current
    var hostStarted by remember(hostLifecycleOwner) {
        mutableStateOf(hostLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(executionState, compositionToken, hostLifecycleOwner) {
        val attach = {
            executionState.attach(compositionToken) { message, kind ->
                currentShowFeedback(message, kind)
            }
        }
        if (hostLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            hostStarted = true
            attach()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    hostStarted = true
                    attach()
                }
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    hostStarted = false
                    executionState.detach(compositionToken)
                }
                else -> Unit
            }
        }
        hostLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            hostStarted = false
            hostLifecycleOwner.lifecycle.removeObserver(observer)
            executionState.detach(compositionToken)
        }
    }
    fun hasPendingOpenRequest(): Boolean =
        openUpdatesRequest > handledOpenUpdatesRequest ||
            openActivationRequest > handledOpenActivationRequest ||
            openRoboGuiaRequest > handledOpenRoboGuiaRequest ||
            openBateriaRequest > handledOpenBateriaRequest ||
            openTabRequest > handledOpenTabRequest
    fun hasPendingNotificationNavigation(): Boolean =
        openUpdatesRequest > handledOpenUpdatesRequest ||
            openActivationRequest > handledOpenActivationRequest ||
            openRoboGuiaRequest > handledOpenRoboGuiaRequest ||
            openBateriaRequest > handledOpenBateriaRequest ||
            (openTabRequest > handledOpenTabRequest && openTab != null)
    LaunchedEffect(executionState, executionState.pendingFeedback, hostStarted) {
        if (!hostStarted) return@LaunchedEffect
        executionState.consumePendingFeedback()?.let { (message, kind) ->
            // Se o erro pendente chega junto de um aviso aguardando navegação, marca antes de subir feedbackSeq.
            if (hasPendingNotificationNavigation() && deferredNotificationFeedbackSeq < 0) {
                deferredNotificationFeedbackSeq = feedbackSeq
            }
            currentShowFeedback(message, kind)
        }
    }
    val avisoPosDanoVersao by AvisoLimpezaPosDano.versao.collectAsState()
    // Reconcilia limpeza pendente de Restaurar/Apagar da tela Cópia interrompida por SIGKILL.
    LaunchedEffect(appContext, db) {
        withContextExactVm(Dispatchers.IO) {
            try {
                reconciliarLimpezaPendenteCopia(appContext, db)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("OperationalApp", "reconciliarLimpezaPendenteCopia falhou: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            }
        }
    }
    // Se a tela de dano liberou o app (ou a reconciliação da Cópia deixou aviso pendente), mostra o aviso aqui.
    LaunchedEffect(appContext, hostStarted, avisoPosDanoVersao) {
        if (!hostStarted) return@LaunchedEffect
        val notice = withContext(Dispatchers.IO) { AvisoLimpezaPosDano.ler(appContext) }
        if (notice != null) {
            if (hasPendingNotificationNavigation() && deferredNotificationFeedbackSeq < 0) {
                deferredNotificationFeedbackSeq = feedbackSeq
            }
            currentShowFeedback(notice, FeedbackKind.WARNING)
            withContext(NonCancellable + Dispatchers.IO) { AvisoLimpezaPosDano.limpar(appContext) }
        }
    }
    // A folha recriada pode assumir o erro depois de ele já ter saído aqui, atrás dela.
    LaunchedEffect(executionState.claimedFailure) {
        if (feedback.isNotEmpty() && feedback == executionState.claimedFailure) clearFeedback()
    }
    val currentNav by rememberUpdatedState(nav)
    LaunchedEffect(nav.destination, nav.showOnboarding) {
        if (!isOnCopiaScreen(nav) && restoreUriText != null) {
            restoreUriText = null
        }
    }
    val filePickerGuard = rememberFilePickerGuard()
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        try {
            val isBusy = executionState.busy || executionState.inFlight.get()
            restoreUriText = if (isOnCopiaScreen(currentNav) && !isBusy) uri?.toString() else null
        } finally {
            filePickerGuard.release()
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        try {
            if (uri != null && isOnCopiaScreen(currentNav)) {
                if (executionState.busy) {
                    showFeedback(EXPORT_ERROR_MESSAGE, FeedbackKind.ERROR)
                } else {
                    launchExportBackup(
                        scope = scope,
                        executionState = executionState,
                        compositionToken = compositionToken,
                        onBusyOverlap = { showFeedback(EXPORT_ERROR_MESSAGE, FeedbackKind.ERROR) },
                        exportAction = { onWriteCommitted ->
                            exportBackupToUri(
                                context = appContext,
                                db = db,
                                uri = uri,
                                onWriteCommitted = onWriteCommitted,
                            )
                        },
                    )
                }
            }
        } finally {
            filePickerGuard.release()
        }
    }
    val execute = operationalExecute(
        scope = scope,
        onBusyChange = executionState::onBusyChange,
        onFeedback = { message, kind -> executionState.deliverFeedback(compositionToken, message, kind) },
        inFlight = executeInFlight,
    )
    var barbeariaSectionRequest by rememberSaveable { mutableIntStateOf(0) }
    var dismissClientesOverlaysSeq by rememberSaveable { mutableIntStateOf(0) }
    var onboardingCompleted by remember(onboardingPreferences) {
        mutableStateOf(onboardingPreferences.getBoolean("completed", false))
    }
    val markOnboardingCompleted: () -> Unit = {
        if (!onboardingPreferences.getBoolean("completed", false)) {
            onboardingPreferences.edit().putBoolean("completed", true).apply()
        }
        onboardingCompleted = true
    }
    // Trocar de lugar limpa o aviso da tela anterior (como a troca de aba sempre fez); a orientação inicial fecha dentro do estado.
    val go: (AppNavigationState) -> Unit = { target ->
        if (!isOnCopiaScreen(target)) {
            restoreUriText = null
        }
        nav = target
        clearFeedback()
    }
    fun applyNotificationNavigation(target: AppNavigationState) {
        appointmentActionsId = null
        restoreUriText = null
        if (target.destination == Destination.Tab(MainTab.CLIENTES)) {
            dismissClientesOverlaysSeq += 1
        }
        val keepErrorFeedback = deferredNotificationFeedbackSeq >= 0 &&
            feedbackSeq > deferredNotificationFeedbackSeq &&
            feedback.isNotEmpty() &&
            feedbackKind != FeedbackKind.SUCCESS
        if (!hasPendingOpenRequest()) {
            deferredNotificationFeedbackSeq = -1
        }
        if (keepErrorFeedback) {
            nav = target
        } else {
            go(target)
        }
    }
    val destination = nav.destination
    val roboGuiaActionState = rememberRoboGuiaActionState()
    val activationBusy = !nav.showOnboarding &&
        destination == Destination.InstalacaoItem(InstallItem.ATIVACAO) &&
        ActivationUiAttemptState.isInFlight
    val roboGuiaBusy = !nav.showOnboarding &&
        destination == Destination.RoboGuia &&
        roboGuiaActionState.isBusy
    val waitingForNotification = busy ||
        executionState.pendingFeedback != null ||
        activationBusy ||
        (isOnCopiaScreen(nav) && filePickerGuard.isInFlight) ||
        roboGuiaBusy
    LaunchedEffect(
        openUpdatesRequest,
        openActivationRequest,
        openRoboGuiaRequest,
        openBateriaRequest,
        openTabRequest,
        openTab,
        waitingForNotification,
    ) {
        val updatedTracker = openRequestTracker.observe(
            openUpdatesRequest = openUpdatesRequest,
            openActivationRequest = openActivationRequest,
            openRoboGuiaRequest = openRoboGuiaRequest,
            openBateriaRequest = openBateriaRequest,
            openTabRequest = openTabRequest,
        )
        if (updatedTracker != openRequestTracker) {
            openRequestTracker = updatedTracker
        }
        if (!hasPendingOpenRequest()) return@LaunchedEffect
        if (waitingForNotification) {
            if (deferredNotificationFeedbackSeq < 0) deferredNotificationFeedbackSeq = feedbackSeq
            return@LaunchedEffect
        }
        val target = updatedTracker.latestPendingDestination(
            openUpdatesRequest = openUpdatesRequest,
            handledOpenUpdatesRequest = handledOpenUpdatesRequest,
            openActivationRequest = openActivationRequest,
            handledOpenActivationRequest = handledOpenActivationRequest,
            openRoboGuiaRequest = openRoboGuiaRequest,
            handledOpenRoboGuiaRequest = handledOpenRoboGuiaRequest,
            openBateriaRequest = openBateriaRequest,
            handledOpenBateriaRequest = handledOpenBateriaRequest,
            openTabRequest = openTabRequest,
            handledOpenTabRequest = handledOpenTabRequest,
            openTab = openTab,
        )
        if (openUpdatesRequest > handledOpenUpdatesRequest) handledOpenUpdatesRequest = openUpdatesRequest
        if (openActivationRequest > handledOpenActivationRequest) handledOpenActivationRequest = openActivationRequest
        if (openRoboGuiaRequest > handledOpenRoboGuiaRequest) handledOpenRoboGuiaRequest = openRoboGuiaRequest
        if (openBateriaRequest > handledOpenBateriaRequest) handledOpenBateriaRequest = openBateriaRequest
        if (openTabRequest > handledOpenTabRequest) handledOpenTabRequest = openTabRequest
        if (target != null) {
            applyNotificationNavigation(nav.navigate(target))
        } else if (!hasPendingOpenRequest()) {
            deferredNotificationFeedbackSeq = -1
        }
    }
    // Sair do passo a passo pela barra inferior conclui o primeiro uso; os botões dos passos usam `navigate`/`openBarbeariaSection` e não concluem.
    val onShellStateChange: (AppNavigationState) -> Unit = { next ->
        if (nav.showOnboarding && !next.showOnboarding && next.destination is Destination.Tab) {
            markOnboardingCompleted()
        }
        go(next)
    }
    val navigate: (Destination) -> Unit = { go(nav.navigate(it)) }
    val openBarbeariaSection: (BarbeariaSection) -> Unit = { section ->
        barbeariaSectionRequest += 1
        go(nav.openBarbearia(section))
    }
    val openEtapaInstalacao: (EtapaInstalacao) -> Unit = { etapa ->
        navigate(
            when (etapa) {
                EtapaInstalacao.ATIVACAO -> Destination.InstalacaoItem(InstallItem.ATIVACAO)
                EtapaInstalacao.ROBO -> Destination.RoboGuia
                EtapaInstalacao.BATERIA -> Destination.Bateria
            },
        )
    }
    val finishOnboarding = {
        markOnboardingCompleted()
        go(nav.navigate(Destination.Tab(MainTab.HOJE)))
    }
    val onboardingCatalogLoaded = servicesOrNull != null &&
        professionalsOrNull != null &&
        workingHoursOrNull != null &&
        clientsOrNull != null &&
        professionalServicesOrNull != null
    val onboardingProgress = remember(
        onboardingCatalogLoaded,
        services,
        professionals,
        workingHours,
        clients,
        professionalServices,
    ) {
        if (onboardingCatalogLoaded) {
            OnboardingProgress.from(services, professionals, workingHours, clients, professionalServices)
        } else {
            null
        }
    }
    // Quando o passo a passo está aberto, o próprio OnboardingPanel lê o estado e conclui; evita conclusão duplicada.
    if (!onboardingCompleted && !nav.showOnboarding && onboardingProgress?.localSchedulingReady == true) {
        val lifecycleOwner = LocalLifecycleOwner.current
        val checkOnboardingSignal = remember { Channel<Unit>(Channel.CONFLATED) }
        DisposableEffect(appContext, checkOnboardingSignal) {
            val messagingPrefs = appContext.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            val watchPrefs = appContext.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
            val messagingListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key in ONBOARDING_MESSAGING_KEYS) {
                    checkOnboardingSignal.trySend(Unit)
                }
            }
            val watchListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == RobotWatchState.KEY_LAST_CONNECTED) {
                    checkOnboardingSignal.trySend(Unit)
                }
            }
            messagingPrefs.registerOnSharedPreferenceChangeListener(messagingListener)
            watchPrefs.registerOnSharedPreferenceChangeListener(watchListener)
            onDispose {
                messagingPrefs.unregisterOnSharedPreferenceChangeListener(messagingListener)
                watchPrefs.unregisterOnSharedPreferenceChangeListener(watchListener)
            }
        }
        // Trocar de tela interna (ex.: sair de Ativar o aparelho sem ON_RESUME) pede uma releitura sem reiniciar repeatOnLifecycle.
        LaunchedEffect(nav.destination, checkOnboardingSignal) {
            checkOnboardingSignal.trySend(Unit)
        }
        LaunchedEffect(appContext, lifecycleOwner, onboardingProgress, checkOnboardingSignal) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    RobotWatchState.listenerConnectedChanges.collect { connected ->
                        if (connected) checkOnboardingSignal.trySend(Unit)
                    }
                }
                checkOnboardingSignal.trySend(Unit)
                while (!onboardingCompleted) {
                    checkOnboardingSignal.receive()
                    if (onboardingCompleted) break
                    val status = try {
                        readOnboardingRuntimeStatus(appContext)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (onboardingProgress.allStepsReady(status)) {
                        val saved = withContext(Dispatchers.IO) {
                            onboardingPreferences.edit().putBoolean("completed", true).commit()
                        }
                        if (saved) onboardingCompleted = true
                    }
                }
            }
        }
    }
    val data = AppData(
        services = services,
        professionals = professionals,
        clients = clients,
        appointments = appointments,
        workingHours = workingHours,
        timeBlocks = timeBlocks,
        messagingBindings = messagingBindings,
        botSettings = botSettings,
        zone = zone,
        servicesLoaded = servicesOrNull != null,
        professionalsLoaded = professionalsOrNull != null,
        clientsLoaded = clientsOrNull != null,
        appointmentsLoaded = appointmentsOrNull != null,
        workingHoursLoaded = workingHoursOrNull != null,
        timeBlocksLoaded = timeBlocksOrNull != null,
        messagingBindingsLoaded = messagingBindingsOrNull != null,
        professionalServices = professionalServices,
        professionalServicesLoaded = professionalServicesOrNull != null,
        conversations = conversationsOrNull.orEmpty(),
        conversationsLoaded = conversationsOrNull != null,
        conversationsFailed = conversationsFailed,
        conversationsRetrying = isRetryingConversations(),
    )
    val host = ScreenHost(
        busy = busy, execute = execute, navigate = navigate, onOpenAppointment = { appointmentActionsId = it },
        openClientesComVoce = { go(nav.openClientesComVoce()) },
    )
    val copia = CopiaActions(
        restoreUri = restoreUriText?.let { android.net.Uri.parse(it) },
        onExport = {
            if (!busy) {
                filePickerGuard.launch(
                    onFailure = { showFeedback(EXPORT_ERROR_MESSAGE, FeedbackKind.ERROR) },
                ) {
                    export.launch("salao-em-dia-dados.json")
                }
            }
        },
        onPickBackup = {
            if (!busy) {
                filePickerGuard.launch(
                    onFailure = { showFeedback("Não foi possível abrir os arquivos deste celular. Tente de novo.", FeedbackKind.ERROR) },
                ) {
                    pickBackup.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                }
            }
        },
        onRestoreDismiss = { restoreUriText = null },
        isFilePickerInFlight = filePickerGuard::isInFlight,
        onRestoreConfirm = { uri ->
            restoreUriText = null
            execute {
                when (restoreBackupFromCopia(appContext, db, uri)) {
                    RestoreCompletion.COMPLETE -> RESTORE_COMPLETE_MESSAGE
                    RestoreCompletion.PREFERENCES_CLEANUP_PENDING -> throw FeedbackNotice(RESTORE_PREFERENCES_CLEANUP_NOTICE)
                }
            }
        },
        onEraseConfirmed = {
            execute {
                when (eraseAllLocalDataFromCopia(appContext, db)) {
                    RestoreCompletion.COMPLETE -> ERASE_COMPLETE_MESSAGE
                    RestoreCompletion.PREFERENCES_CLEANUP_PENDING -> throw FeedbackNotice(ERASE_PREFERENCES_CLEANUP_NOTICE)
                }
            }
        },
    )
    // Cada aba guarda o próprio estado (filtro, dia, Dia/Semana) quando o usuário sai para outra tela e volta.
    val tabStates = rememberSaveableStateHolder()
    // Exportar, restaurar, apagar ou salvar agendamento em andamento: o voltar não tira o usuário no meio.
    val backBlocked = isBackBlocked(busy, destination, roboGuiaBusy) ||
        (isOnCopiaScreen(nav) && copia.isFilePickerInFlight()) ||
        activationBusy
    fun backFrom(expected: Destination) {
        val liveActivationBusy = !nav.showOnboarding &&
            nav.destination == Destination.InstalacaoItem(InstallItem.ATIVACAO) &&
            ActivationUiAttemptState.isInFlight
        val liveRoboGuiaBusy = !nav.showOnboarding &&
            nav.destination == Destination.RoboGuia &&
            roboGuiaActionState.isBusy
        val currentBlocked = isBackBlocked(busy, nav.destination, liveRoboGuiaBusy) ||
            (isOnCopiaScreen(nav) && copia.isFilePickerInFlight()) ||
            liveActivationBusy
        if (!currentBlocked) {
            backTargetFrom(nav, expected)?.let(go)
        }
    }
    // A tela aberta pode ocupar o pé (a faixa Desfazer de Clientes): o aviso geral sobe esse tanto em vez de cobri-la.
    val feedbackBottomReserve = remember { mutableStateOf(0.dp) }
    val pendingNotificationNavigation = hasPendingNotificationNavigation()
    CompositionLocalProvider(
        LocalOperationalExecutionState provides executionState,
        LocalStoreZoneLoaded provides storeZoneLoaded,
        LocalPendingNotificationNavigation provides pendingNotificationNavigation,
        LocalFeedbackBottomReserve provides feedbackBottomReserve,
    ) {
        AppShell(state = nav, onStateChange = onShellStateChange, backBlocked = backBlocked) {
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = "Em andamento…"
                    },
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (nav.showOnboarding) ScreenColumn {
                OnboardingPanel(
                    db,
                    onNavigate = navigate,
                    onOpenBarbearia = openBarbeariaSection,
                    onFinish = finishOnboarding,
                    onAllStepsDone = { markOnboardingCompleted() },
                )
            } else when (destination) {
                is Destination.Tab -> tabStates.SaveableStateProvider("tab-${destination.tab.name}") { when (destination.tab) {
                    MainTab.HOJE -> HojeScreen(db, data, host)
                    MainTab.AGENDA -> AgendaScreen(db, data, host)
                    MainTab.CLIENTES -> ClientesScreen(
                        db, data, host,
                        abrirComVoce = nav.clientesComVoce,
                        // Direto em `nav` (não por `go`): atender o pedido não é navegar e não pode apagar o aviso na tela.
                        onComVoceAtendido = { nav = nav.consumeClientesComVoce() },
                        // 02d: relê tudo; a falha das conversas só sai depois da primeira leitura boa da nova tentativa.
                        onTentarDeNovo = {
                            if (!isRetryingConversations()) {
                                retrySeq += 1
                                dbRetry += 1
                            }
                        },
                        dismissOverlaysSeq = dismissClientesOverlaysSeq,
                    )
                    MainTab.BARBEARIA -> BarbeariaScreen(db, data, host, nav.barbeariaSection, barbeariaSectionRequest)
                } }
                is Destination.NovoAgendamento -> key(destination) {
                    NovoAgendamentoScreen(
                        db,
                        data,
                        host,
                        destination,
                        onBack = {
                            novoAgendamentoBackTarget(nav)?.let { target ->
                                // Ao fechar sozinho depois de girar durante a gravação,
                                // "Agendamento salvo." já chegou e não pode sumir.
                                val savedMsg = feedback == "Agendamento salvo."
                                if (feedbackKindName == FeedbackKind.SUCCESS.name && savedMsg) {
                                    nav = target
                                } else {
                                    go(target)
                                }
                            }
                        },
                    )
                }
                Destination.Bateria -> {
                    val etapasPendentes = rememberEtapasPendentes()
                    BateriaScreen(
                        onBack = { backFrom(Destination.Bateria) },
                        etapasPendentes = etapasPendentes,
                        onProximo = openEtapaInstalacao,
                    )
                }
                Destination.RoboGuia -> {
                    val etapasPendentes = rememberEtapasPendentes()
                    RoboGuiaScreen(
                        onBack = { backFrom(Destination.RoboGuia) },
                        etapasPendentes = etapasPendentes,
                        onProximo = openEtapaInstalacao,
                        db = db,
                    )
                }
                Destination.Instalacao -> InstalacaoScreen(db, data, host, onBack = { backFrom(Destination.Instalacao) }, onOpen = { navigate(Destination.InstalacaoItem(it)) })
                is Destination.InstalacaoItem -> {
                    val etapasPendentes = if (destination.item == InstallItem.ATIVACAO) rememberEtapasPendentes() else emptyList()
                    InstalacaoItemScreen(
                        item = destination.item, db = db, data = data, host = host, copia = copia,
                        onBack = { backFrom(destination) },
                        onboardingNavigate = navigate, onOpenBarbearia = openBarbeariaSection, onboardingFinish = finishOnboarding,
                        etapasPendentes = etapasPendentes, onProximoEtapa = openEtapaInstalacao,
                        backBlocked = backBlocked,
                    )
                }
            }
            if (feedback.isNotEmpty()) {
                FeedbackBanner(
                    message = feedback,
                    kind = feedbackKind,
                    onDismiss = clearFeedback,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .imePadding()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp + feedbackBottomReserve.value),
                )
            }
        }
    }
        appointmentActionsId?.let { id ->
            RemarcarSheet(
                db = db,
                data = data,
                host = host,
                appointmentId = id,
                onDismiss = { appointmentActionsId = null },
                appointmentsLoaded = remarcarSheetLoaded,
            )
        }
    }
}

/** Avisa folhas e diálogos que uma notificação vai navegar (e fechá-los) assim que a gravação terminar. */
internal val LocalPendingNotificationNavigation = compositionLocalOf { false }

private data class LoadedBotSettings(
    val loaded: Boolean,
    val settings: BotSettingsEntity?,
)

internal fun isOnCopiaScreen(nav: AppNavigationState): Boolean =
    !nav.showOnboarding && nav.destination == Destination.InstalacaoItem(InstallItem.COPIA)

internal fun isBackBlocked(
    busy: Boolean,
    destination: Destination,
    roboGuiaBusy: Boolean = false,
): Boolean =
    (destination == Destination.RoboGuia && roboGuiaBusy) || (
        busy && (
            destination == Destination.Instalacao ||
                destination == Destination.InstalacaoItem(InstallItem.COPIA) ||
                destination == Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO) ||
                destination == Destination.InstalacaoItem(InstallItem.MENSAGENS) ||
                destination == Destination.InstalacaoItem(InstallItem.HISTORICO) ||
                destination == Destination.Tab(MainTab.CLIENTES) ||
                destination is Destination.NovoAgendamento
            )
        )

internal fun backTargetFrom(current: AppNavigationState, expected: Destination): AppNavigationState? =
    if (current.destination == expected) current.onBack() else null

internal fun novoAgendamentoBackTarget(current: AppNavigationState): AppNavigationState? =
    if (current.destination is Destination.NovoAgendamento) current.onBack() else null

@Composable
private fun DatabaseReadErrorScreen(onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .ladosLivres()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(40.dp),
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            ) {
                Text(
                    text = "Não deu para abrir seus dados",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "Nada foi apagado. Feche outros apps e tente de novo. Se continuar, reinicie o celular.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(8.dp))
            GuiaPrimaryStepButton(
                label = "Tentar novamente",
                onClick = onRetry,
            )
        }
    }
}

private const val EXPORT_COPY_BUFFER_BYTES = 16 * 1024
private const val EXPORT_TEMP_PREFIX = "barber-flow-export-"
private const val EXPORT_TEMP_SUFFIX = ".json.tmp"
internal const val EXPORT_TEMP_MAX_AGE_MS = 60L * 60L * 1_000L
internal const val FUTURE_EXPORT_TEMP_TOLERANCE_MS = 5L * 60L * 1_000L

internal fun purgeStaleExportTempFiles(
    cacheDir: File,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = EXPORT_TEMP_MAX_AGE_MS,
    futureToleranceMs: Long = FUTURE_EXPORT_TEMP_TOLERANCE_MS,
) {
    val entries = runCatching { cacheDir.listFiles() }.getOrNull() ?: return
    for (entry in entries) {
        val isExportTemp = runCatching {
            entry.isFile &&
                entry.name.startsWith(EXPORT_TEMP_PREFIX) &&
                entry.name.endsWith(EXPORT_TEMP_SUFFIX)
        }.getOrDefault(false)
        if (!isExportTemp) continue
        val lastModified = runCatching { entry.lastModified() }.getOrDefault(0L)
        if (lastModified <= 0L) continue
        val tooOld = nowMs > lastModified && nowMs - lastModified > maxAgeMs
        val tooFarInFuture = lastModified > nowMs && lastModified - nowMs > futureToleranceMs
        if (tooOld || tooFarInFuture) {
            runCatching { entry.delete() }
        }
    }
}

internal fun launchExportBackup(
    scope: kotlinx.coroutines.CoroutineScope,
    executionState: OperationalExecutionState,
    compositionToken: Any,
    onBusyOverlap: () -> Unit,
    exportAction: suspend (onWriteCommitted: (Boolean) -> Unit) -> Boolean,
) {
    val executeInFlight = executionState.inFlight
    if (!executeInFlight.compareAndSet(false, true)) {
        onBusyOverlap()
        return
    }
    executionState.onBusyChange(true)
    val completedSupportsRestore = AtomicReference<Boolean?>(null)
    val delivered = AtomicBoolean(false)
    fun deliverResult(supportsRestore: Boolean) {
        if (delivered.compareAndSet(false, true)) {
            executionState.deliverFeedback(
                compositionToken,
                if (supportsRestore) "Dados exportados no arquivo escolhido."
                else EXPORT_LIMIT_WARNING_MESSAGE,
                if (supportsRestore) FeedbackKind.SUCCESS else FeedbackKind.WARNING,
            )
        }
    }
    fun deliverFailure(error: Throwable) {
        if (delivered.compareAndSet(false, true)) {
            executionState.deliverFeedback(compositionToken, exportBackupFailureMessage(error), FeedbackKind.ERROR)
        }
    }
    val job = try {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val supportsRestore = exportAction { committedSupportsRestore ->
                    completedSupportsRestore.set(committedSupportsRestore)
                    executionState.markCommitted()
                }
                deliverResult(supportsRestore)
            } catch (cancelled: CancellationException) {
                // Girar a tela cancela a retomada mesmo com o arquivo já gravado: entrega sucesso ou aviso de limite.
                completedSupportsRestore.get()?.let(::deliverResult)
                throw cancelled
            } catch (oom: OutOfMemoryError) {
                deliverFailure(oom)
            } catch (error: Exception) {
                deliverFailure(error)
            } finally {
                if (executeInFlight.compareAndSet(true, false)) {
                    executionState.onBusyChange(false)
                }
            }
        }
    } catch (failure: Throwable) {
        if (executeInFlight.compareAndSet(true, false)) {
            executionState.onBusyChange(false)
        }
        throw failure
    }
    job.invokeOnCompletion {
        if (executeInFlight.compareAndSet(true, false)) {
            executionState.onBusyChange(false)
        }
    }
}

internal suspend fun exportBackupToUri(
    context: Context,
    db: AppDatabase,
    uri: Uri,
    exportToStream: suspend (OutputStream) -> LocalDataTransfer.ExportSummary = { output ->
        LocalDataTransfer(db).exportToStream(output, context.applicationContext ?: context)
    },
    openOutputStream: (ContentResolver, Uri) -> OutputStream? = { resolver, target ->
        resolver.openOutputStream(target, "wt")
    },
    deleteDocument: (ContentResolver, Uri) -> Boolean = { resolver, target ->
        DocumentsContract.deleteDocument(resolver, target)
    },
    now: () -> Long = System::currentTimeMillis,
    onWriteCommitted: (Boolean) -> Unit = {},
): Boolean {
    val appContext = context.applicationContext ?: context
    val resolver = appContext.contentResolver
    val outcome = AtomicReference<Result<Boolean>?>(null)
    try {
        withContextExactVm(Dispatchers.IO + NonCancellable) {
            // Export to a temporary file in cacheDir first (streaming, without buffering the full backup in RAM)
            // so a database read failure never truncates or deletes an existing backup chosen for replacement.
            // Only after staging completes do we open the destination with "wt" and copy the file; only a
            // destination already truncated is deleted if copying fails.
            val cacheDir = appContext.cacheDir
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            purgeStaleExportTempFiles(cacheDir, nowMs = now())
            val tempFile = File.createTempFile(EXPORT_TEMP_PREFIX, EXPORT_TEMP_SUFFIX, cacheDir)
            var opened = false
            try {
                val summary = FileOutputStream(tempFile).use { stagedOutput ->
                    exportToStream(stagedOutput)
                }
                val stream = openOutputStream(resolver, uri) ?: error("Destination unavailable")
                opened = true
                stream.use { destination ->
                    FileInputStream(tempFile).use { stagedInput ->
                        stagedInput.copyTo(destination, bufferSize = EXPORT_COPY_BUFFER_BYTES)
                    }
                    destination.flush()
                }
                val supportsRestore = summary.supportsRestore
                opened = false
                outcome.set(Result.success(supportsRestore))
                onWriteCommitted(supportsRestore)
            } catch (error: OutOfMemoryError) {
                if (opened) runCatching { deleteDocument(resolver, uri) }
                outcome.set(Result.failure(error))
                throw error
            } catch (error: Exception) {
                if (opened) runCatching { deleteDocument(resolver, uri) }
                outcome.set(Result.failure(error))
                throw error
            } finally {
                runCatching { tempFile.delete() }
            }
        }
    } catch (cancelled: CancellationException) {
        if (outcome.get() == null) throw cancelled
    }
    return outcome.get()!!.getOrThrow()
}

internal suspend fun restoreBackupFromCopia(
    context: Context,
    db: AppDatabase,
    uri: Uri,
): RestoreCompletion {
    val appContext = context.applicationContext ?: context
    val messaging = com.barberflow.app.messaging.MessagingSettings(appContext)
    val transfer = LocalDataTransfer(db, context = appContext)
    var sentinelaCodigo = CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL
    var robotPrefsCleared = false
    // Read and validate once in streaming: an invalid or newer-version file pauses nothing and changes nothing.
    return restoreBackupFromUri(
        context = appContext,
        db = db,
        uri = uri,
        validateStream = { transfer.validateBackupStream(it) },
        maintenancePause = MaintenancePause(messaging),
        restoreValidated = { validated ->
            sentinelaCodigo = CopiaLimpezaPendente.codigoSentinelaRestore(validated.permitirEncaixe)
            transfer.restoreValidated(
                validated = validated,
                beforeTransactionCommit = {
                    CopiaLimpezaPendente.gravarSentinela(
                        db = db,
                        codigo = sentinelaCodigo,
                    )
                },
            )
        },
        clearPreferences = {
            // O robô vai ficar desligado: o aviso de parada, o modo "robô ligado" e o vigia saem junto.
            com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras(appContext) { messaging.clearLocalData() }
            robotPrefsCleared = true
        },
        afterPreferencesAttempt = { completion ->
            CopiaLimpezaPendente.registrarPendenciaAposTentativa(
                context = appContext,
                db = db,
                codigo = sentinelaCodigo,
                completion = completion,
                robotPrefsCleared = robotPrefsCleared,
            )
        },
    )
}

internal suspend fun eraseAllLocalDataFromCopia(
    context: Context,
    db: AppDatabase,
): RestoreCompletion {
    val appContext = context.applicationContext ?: context
    val messaging = com.barberflow.app.messaging.MessagingSettings(appContext)
    val maintenancePause = MaintenancePause(messaging)
    var robotPrefsCleared = false
    return eraseAllLocalData(
        pauseBeforeWrite = maintenancePause::pause,
        undoPauseOnFailure = maintenancePause::undo,
        erase = {
            LocalDataTransfer(db).erase(
                context = appContext,
                beforeTransactionCommit = {
                    CopiaLimpezaPendente.gravarSentinela(
                        db = db,
                        codigo = CopiaLimpezaPendente.SENTINELA_ERASE,
                    )
                },
            )
        },
        clearPreferences = {
            com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras(appContext) { messaging.clearLocalData() }
            robotPrefsCleared = true
        },
        afterPreferencesAttempt = { completion ->
            CopiaLimpezaPendente.registrarPendenciaAposTentativa(
                context = appContext,
                db = db,
                codigo = CopiaLimpezaPendente.SENTINELA_ERASE,
                completion = completion,
                robotPrefsCleared = robotPrefsCleared,
            )
        },
        afterErase = { initializeStoreTimezoneIfEmpty(db) },
    )
}

internal suspend fun restoreBackupFromUri(
    context: Context,
    db: AppDatabase,
    uri: Uri,
    openInputStream: (ContentResolver, Uri) -> InputStream? = { resolver, target ->
        resolver.openInputStream(target)
    },
    validateStream: (InputStream) -> LocalDataTransfer.ValidatedBackup = { input ->
        LocalDataTransfer(db, context = context.applicationContext ?: context).validateBackupStream(input)
    },
    maintenancePause: MaintenancePause = MaintenancePause(
        com.barberflow.app.messaging.MessagingSettings(context.applicationContext ?: context),
    ),
    pauseBeforeWrite: () -> Unit = maintenancePause::pause,
    undoPauseOnFailure: () -> Unit = maintenancePause::undo,
    restoreValidated: suspend (LocalDataTransfer.ValidatedBackup) -> RestoreCompletion = { validated ->
        LocalDataTransfer(db, context = context.applicationContext ?: context).restoreValidated(validated)
    },
    clearPreferences: () -> Unit = {
        com.barberflow.app.messaging.MessagingSettings(context.applicationContext ?: context).clearLocalData()
    },
    afterPreferencesAttempt: suspend (RestoreCompletion) -> Unit = {},
): RestoreCompletion {
    val appContext = context.applicationContext ?: context
    val resolver = appContext.contentResolver
    // A pessoa já confirmou: girar o celular enquanto o arquivo ainda é LIDO também não interrompe calado.
    return finishDespiteRotation {
        validateAndRestoreWithCompletion(
            prepare = {
                try {
                    val input = try {
                        openInputStream(resolver, uri)
                    } catch (e: BackupValidationException) {
                        throw e
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
                    } ?: throw BackupValidationException(BackupValidationError.READ_FAILED)
                    input.use { validateStream(it) }
                } catch (e: BackupValidationException) {
                    throw e
                } catch (oom: OutOfMemoryError) {
                    throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
                } catch (e: java.io.IOException) {
                    throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
                } catch (e: SecurityException) {
                    throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
                }
            },
            pauseBeforeWrite = {
                try {
                    pauseBeforeWrite()
                } catch (oom: OutOfMemoryError) {
                    throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
                }
            },
            restore = restoreValidated,
            clearPreferences = clearPreferences,
            undoPauseOnFailure = undoPauseOnFailure,
            afterPreferencesAttempt = afterPreferencesAttempt,
        )
    }
}

/**
 * A pausa do robô durante restaurar/apagar: guarda como o robô estava ANTES de pausar, para devolver se a troca dos dados
 * falhar e o banco voltar atrás (a mensagem "Nada foi alterado" tem de ser verdade também para o robô).
 */
internal class MaintenancePause(private val messaging: com.barberflow.app.messaging.MessagingSettings) {
    private var undoPause: (() -> Unit)? = null

    fun pause() {
        undoPause = messaging.pauseForMaintenance()
    }

    fun undo() {
        undoPause?.invoke()
        undoPause = null
    }
}

internal suspend fun eraseAllLocalData(
    pauseBeforeWrite: () -> Unit,
    erase: suspend () -> RestoreCompletion,
    clearPreferences: () -> Unit,
    undoPauseOnFailure: () -> Unit = {},
    afterErase: suspend () -> Unit = {},
    afterPreferencesAttempt: suspend (RestoreCompletion) -> Unit = {},
): RestoreCompletion {
    coroutineContext.ensureActive()
    return finishDespiteRotation {
        val completion = DataMaintenanceLock.withMaintenance {
            // A pausa roda DENTRO do desfazer: se ela falhar, o banco continua intocado e a memória do robô não pode ser zerada.
            val eraseCompletion = undoPauseIfItFailed(undoPauseOnFailure) { pauseBeforeWrite(); erase() }
            val cleanupCompletion = try {
                clearPreferences()
                RestoreCompletion.COMPLETE
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // The database deletion has already committed. Never claim rollback here: any failure (an Error that is not
                // out of memory, like NoClassDefFoundError, included) is cleanup pending, never a crash.
                RestoreCompletion.PREFERENCES_CLEANUP_PENDING
            }
            val finalCompletion = if (eraseCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING ||
                cleanupCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING
            ) {
                RestoreCompletion.PREFERENCES_CLEANUP_PENDING
            } else {
                RestoreCompletion.COMPLETE
            }
            try {
                afterPreferencesAttempt(finalCompletion)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                // O banco já foi apagado e a limpeza já foi tentada; falha no pós-passo nunca altera o resultado.
            }
            finalCompletion
        }
        // Fora da trava de manutenção (a adoção exige estar livre), mas ainda sob finishDespiteRotation para o giro não cancelar a volta nem esconder o sucesso.
        try {
            afterErase()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("OperationalApp", "afterErase falhou: ${error.javaClass.simpleName}")
        }
        completion
    }
}
