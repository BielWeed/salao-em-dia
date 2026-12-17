package com.barberflow.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.conversas.BlockConfirmationDialog
import com.barberflow.app.conversas.BlockedConversationsSection
import com.barberflow.app.conversas.ConversasFeedbackBanner
import com.barberflow.app.conversas.ConversasSummaryRow
import com.barberflow.app.conversas.ConversationActionsSheet
import com.barberflow.app.conversas.ConversationCard
import com.barberflow.app.conversas.EmptyConversationsCard
import com.barberflow.app.conversas.EveryoneInfoBanner
import com.barberflow.app.conversas.NotificationHelpCard
import com.barberflow.app.conversas.RobotMasterCard
import com.barberflow.app.conversas.SHARED_CLIENT_CARD_MESSAGE
import com.barberflow.app.conversas.SeparateConfirmationDialog
import com.barberflow.app.conversas.evaluateConversationsRobotSwitch
import com.barberflow.app.conversas.formatLastMessageRelative
import com.barberflow.app.conversas.robotHeaderStatus
import com.barberflow.app.conversas.safeClientName
import com.barberflow.app.conversas.safeContactName
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.conversas.summarizeConversationStates
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.instalacao.GuiaCardShape
import com.barberflow.app.instalacao.InstalacaoCard
import com.barberflow.app.instalacao.NotificationAccessProblem
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.notificationAccessProblem
import com.barberflow.app.instalacao.startSettingsActivitySafely
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.conversationDisplayState
import com.barberflow.app.messaging.isWhatsAppBusinessInstalled
import com.barberflow.app.messaging.sharedClientIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val CONVERSAS_UI_PREFS = "conversas_ui"
private const val KEY_EVERYONE_BANNER_DISMISSED = "everyone_banner_dismissed"
private const val SETUP_REQUIRED_MESSAGE = "Termine o passo a passo “Ligar o robô” na Instalação."
private const val CLIENT_LINKED_ELSEWHERE_MESSAGE =
    "Esse cliente já está ligado a outra conversa. Cada cliente só pode ter uma conversa, para ninguém ver o horário de outra pessoa. Use \"Separar do cliente\" para o robô cadastrar essa pessoa de novo."
private const val NOTIFICATION_SETTINGS_FALLBACK_MESSAGE =
    "Não foi possível abrir. Abra as Configurações do celular e procure “Acesso a notificações”."
private const val APP_DETAILS_FALLBACK_MESSAGE =
    "Não foi possível abrir as informações do app. Abra Configurações › Apps › Salão em Dia."
private const val RELATIVE_CLOCK_REFRESH_MS = 30_000L

@Composable
fun OperationalConversationsPanel(
    db: AppDatabase,
    onOpenRobotGuide: (() -> Unit)? = null,
    onOpenActivation: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings = remember { MessagingSettings(context) }
    val uiPrefs = remember { context.applicationContext.getSharedPreferences(CONVERSAS_UI_PREFS, Context.MODE_PRIVATE) }
    val bindings = remember { ConversationBindings(db) }
    val readRetryState = remember(db) { mutableIntStateOf(0) }
    var readFailedAttempt by remember(db) { mutableIntStateOf(-1) }
    val readRetry = readRetryState.intValue
    val readError = readFailedAttempt == readRetry
    val recordReadError: (Int) -> Unit = { attempt ->
        if (readRetryState.intValue == attempt) {
            readFailedAttempt = attempt
        }
    }
    val (conversationsOrNull, clients, sessions) = key(db, readRetry) {
        val attempt = readRetry
        val onError = { recordReadError(attempt) }
        val bindingsState: List<MessagingBindingEntity>? by remember {
            safeDatabaseFlow({ db.dao().messagingBindings() }, onError)
        }.collectAsState(initial = null)
        val clientsState by remember {
            safeDatabaseFlow({ db.dao().clients() }, onError)
        }.collectAsState(emptyList())
        val sessionsState by remember {
            safeDatabaseFlow({ db.dao().conversations() }, onError)
        }.collectAsState(emptyList())
        Triple(bindingsState, clientsState, sessionsState)
    }
    val conversationsLoaded = conversationsOrNull != null
    val conversations = conversationsOrNull.orEmpty()
    val scope = rememberCoroutineScope()
    var consent by remember(context) { mutableStateOf(false) }
    var paused by remember(context) { mutableStateOf(true) }
    var licensed by remember(context) { mutableStateOf(false) }
    var permission by remember(context) { mutableStateOf(true) }
    var serviceBound by remember(context) { mutableStateOf(true) }
    var whatsappBusinessInstalled by remember(context) { mutableStateOf(true) }
    // Até a primeira leitura em Dispatchers.IO terminar, mantém estado neutro ("Conferindo…")
    // para não piscar "Falta ativar este aparelho", "Pausar robô agora" nem a ajuda de notificações.
    var statusRead by remember(context) { mutableStateOf(false) }
    var bannerDismissed by remember { mutableStateOf(uiPrefs.getBoolean(KEY_EVERYONE_BANNER_DISMISSED, false)) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var chosenClient by rememberSaveable { mutableStateOf<String?>(null) }
    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var blockedExpanded by rememberSaveable { mutableStateOf(false) }
    var menuConversationId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingBlockId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingBlockName by rememberSaveable { mutableStateOf("") }
    var pendingSeparateId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSeparateContactName by rememberSaveable { mutableStateOf("") }
    var pendingSeparateClientName by rememberSaveable { mutableStateOf("") }
    var showRobotGuide by rememberSaveable { mutableStateOf(false) }

    val executeInFlight = remember { AtomicBoolean(false) }
    val execute: (suspend () -> String) -> Unit = execute@{ block ->
        if (!executeInFlight.compareAndSet(false, true)) return@execute
        busy = true
        val job = try {
            scope.launch {
                try {
                    val actionResult = withContext(Dispatchers.IO) {
                        val message = block()
                        ConversationsActionSnapshot(
                            feedback = message,
                            consent = settings.operationalEnabled,
                            paused = settings.paused,
                            serviceBound = settings.listenerConnected,
                        )
                    }
                    feedback = actionResult.feedback
                    consent = actionResult.consent
                    paused = actionResult.paused
                    serviceBound = actionResult.serviceBound
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    feedback = "Operação não concluída. Tente novamente."
                } finally {
                    if (executeInFlight.compareAndSet(true, false)) {
                        busy = false
                    }
                }
            }
        } catch (failure: Throwable) {
            if (executeInFlight.compareAndSet(true, false)) {
                busy = false
            }
            throw failure
        }
        job.invokeOnCompletion {
            if (executeInFlight.compareAndSet(true, false)) {
                busy = false
            }
        }
    }
    LaunchedEffect(context, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val snapshot = readConversationsRuntimeStatus(context, settings)
                consent = snapshot.consent
                paused = snapshot.paused
                permission = snapshot.permission
                serviceBound = snapshot.serviceBound
                licensed = snapshot.licensed
                whatsappBusinessInstalled = snapshot.whatsappBusinessInstalled
                statusRead = true
                delay(1500)
            }
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = System.currentTimeMillis()
                delay(RELATIVE_CLOCK_REFRESH_MS)
            }
        }
    }

    val problem = if (statusRead) notificationAccessProblem(permission, serviceBound) else NotificationAccessProblem.NONE
    val openSettings: (Intent, String) -> Unit = { intent, fallbackMessage ->
        if (!startSettingsActivitySafely(context, intent)) {
            feedback = fallbackMessage
        }
    }
    LaunchedEffect(problem) {
        if (problem == NotificationAccessProblem.DISCONNECTED) AppStartup.rebindListener(context)
    }

    val switchState = evaluateConversationsRobotSwitch(
        consent = consent,
        permission = permission,
        licensed = licensed,
        paused = paused,
        serviceBound = serviceBound,
        statusRead = statusRead,
        whatsappBusinessInstalled = whatsappBusinessInstalled,
    )
    val headerStatus = robotHeaderStatus(
        consent = consent,
        permission = permission,
        licensed = licensed,
        paused = paused,
        serviceBound = serviceBound,
        statusRead = statusRead,
        whatsappBusinessInstalled = whatsappBusinessInstalled,
    )
    val sessionsByConversation = remember(sessions) { sessions.associateBy { it.conversationId } }
    val clientsById = remember(clients) { clients.associateBy { it.id } }
    val activeConversations = remember(conversations) { conversations.filterNot { it.blocked } }
    val blockedConversations = remember(conversations) { conversations.filter { it.blocked } }
    val sharedClients = remember(conversations) { sharedClientIds(conversations) }
    val summaryCounts = remember(conversations, sessionsByConversation) {
        summarizeConversationStates(conversations, sessionsByConversation)
    }

    val requestBlock: (String, String) -> Unit = { id, name ->
        pendingBlockId = id
        pendingBlockName = name
    }

    RobotMasterCard(
        robotOn = switchState.robotOn,
        switchEnabled = !busy && switchState.switchEnabled,
        headerStatus = headerStatus,
        busy = busy,
        canForcePause = switchState.canForcePause,
        onForcePause = {
            execute {
                settings.paused = true
                "Robô pausado."
            }
        },
        onToggle = { turnOn ->
            execute {
                if (!turnOn) {
                    settings.paused = true
                    "Robô pausado."
                } else {
                    val activation = ActivationRuntime.get(context).also { it.initialize() }
                    val hasPermission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
                    val hasWhatsAppBusiness = isWhatsAppBusinessInstalled(context)
                    if (!settings.operationalEnabled || !hasPermission || !activation.view().automationAllowed) {
                        SETUP_REQUIRED_MESSAGE
                    } else if (!hasWhatsAppBusiness) {
                        "Instale o WhatsApp Business para o robô responder."
                    } else if (!settings.listenerConnected) {
                        settings.paused = false
                        "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”."
                    } else {
                        settings.paused = false
                        "Robô ligado para todo mundo."
                    }
                }
            }
        },
        onOpenSetup = {
            if (onOpenRobotGuide != null) onOpenRobotGuide() else showRobotGuide = true
        },
    )

    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (feedback.isNotBlank()) ConversasFeedbackBanner(message = feedback)

    if (problem != NotificationAccessProblem.NONE) {
        NotificationHelpCard(
            problem = problem,
            sdkInt = Build.VERSION.SDK_INT,
            onOpenNotificationSettings = {
                openSettings(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                    NOTIFICATION_SETTINGS_FALLBACK_MESSAGE,
                )
            },
            onOpenAppDetails = {
                openSettings(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                    APP_DETAILS_FALLBACK_MESSAGE,
                )
            },
        )
    }

    if (!bannerDismissed) {
        EveryoneInfoBanner(
            onDismiss = {
                uiPrefs.edit().putBoolean(KEY_EVERYONE_BANNER_DISMISSED, true).apply()
                bannerDismissed = true
            },
        )
    }

    if (readError) {
        InstalacaoCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Não foi possível carregar as conversas agora. Nada foi apagado.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedButton(
                    onClick = { readRetryState.intValue += 1 },
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = GuiaCardShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                ) {
                    Text("Tentar novamente", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    } else {
        ConversasSummaryRow(counts = summaryCounts)

        if (conversations.isEmpty()) {
            EmptyConversationsCard()
        } else if (activeConversations.isEmpty()) {
            InstalacaoCard {
                Text(
                    text = "Nenhuma conversa ativa no momento.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
            }
        }

        activeConversations.forEach { conversation ->
            key(conversation.conversationId) {
                val client = conversation.clientId?.let { clientsById[it] }
                val state = conversationDisplayState(
                    conversation,
                    sessionsByConversation[conversation.conversationId],
                    sharedClients,
                )
                val hasSharedClient = conversation.clientId != null && conversation.clientId in sharedClients
                val displayName = conversationDisplayName(conversation, client)
                val contactName = safeContactName(conversation, client)
                val contactSubtitle = if (hasSharedClient && !contactName.equals(displayName, ignoreCase = true)) {
                    "WhatsApp: $contactName"
                } else null
                val lastMessageLabel = formatLastMessageRelative(conversation.lastSeenAt, nowEpochMs)
                val canSeparateClient = conversation.clientId != null
                val canBlockInMenu = state != ConversationDisplayState.ROBOT_ACTIVE
                val hasMenu = clients.isNotEmpty() || canSeparateClient || canBlockInMenu

                ConversationCard(
                    name = displayName,
                    lastMessageLabel = lastMessageLabel,
                    state = state,
                    busy = busy,
                    hasMenu = hasMenu,
                    onPrimaryAction = {
                        if (state == ConversationDisplayState.ROBOT_ACTIVE) {
                            requestBlock(conversation.conversationId, displayName)
                        } else {
                            execute {
                                val clientId = conversation.clientId
                                when {
                                    clientId != null && bindings.clientLinkedElsewhere(conversation.conversationId, clientId) ->
                                        CLIENT_LINKED_ELSEWHERE_MESSAGE
                                    bindings.resume(conversation.conversationId) -> "Conversa devolvida ao robô."
                                    else -> "Não foi possível devolver ao robô."
                                }
                            }
                        }
                    },
                    onOpenMenu = if (hasMenu) {
                        { menuConversationId = conversation.conversationId }
                    } else null,
                    contactSubtitle = contactSubtitle,
                    noticeMessage = if (hasSharedClient) SHARED_CLIENT_CARD_MESSAGE else null,
                )
            }
        }

        if (blockedConversations.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            BlockedConversationsSection(
                count = blockedConversations.size,
                expanded = blockedExpanded,
                onToggle = { blockedExpanded = !blockedExpanded },
            ) {
                blockedConversations.forEach { conversation ->
                    key(conversation.conversationId) {
                        val client = conversation.clientId?.let { clientsById[it] }
                        val displayName = conversationDisplayName(conversation, client)
                        val lastMessageLabel = formatLastMessageRelative(conversation.lastSeenAt, nowEpochMs)
                        ConversationCard(
                            name = displayName,
                            lastMessageLabel = lastMessageLabel,
                            state = ConversationDisplayState.BLOCKED,
                            busy = busy,
                            hasMenu = false,
                            onPrimaryAction = {
                                execute {
                                    if (bindings.unblock(conversation.conversationId)) "Conversa desbloqueada."
                                    else "Conversa não encontrada."
                                }
                            },
                            onOpenMenu = null,
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    val menuConversation = menuConversationId?.let { id ->
        activeConversations.find { it.conversationId == id }
    }
    LaunchedEffect(conversationsLoaded, menuConversationId, menuConversation) {
        if (conversationsLoaded && menuConversationId != null && menuConversation == null) {
            menuConversationId = null
        }
    }
    if (menuConversation != null) {
        val menuClient = menuConversation.clientId?.let { clientsById[it] }
        val menuName = conversationDisplayName(menuConversation, menuClient)
        val menuState = conversationDisplayState(
            menuConversation,
            sessionsByConversation[menuConversation.conversationId],
            sharedClients,
        )
        ConversationActionsSheet(
            name = menuName,
            canChangeClient = clients.isNotEmpty(),
            canSeparateClient = menuConversation.clientId != null,
            canBlock = menuState != ConversationDisplayState.ROBOT_ACTIVE,
            busy = busy,
            onChangeClient = {
                menuConversationId = null
                selected = menuConversation.conversationId
                chosenClient = menuConversation.clientId
            },
            onSeparateClient = {
                menuConversationId = null
                pendingSeparateId = menuConversation.conversationId
                pendingSeparateContactName = safeContactName(menuConversation, menuClient)
                pendingSeparateClientName = safeClientName(menuClient)
            },
            onBlock = {
                menuConversationId = null
                requestBlock(menuConversation.conversationId, menuName)
            },
            onDismiss = { menuConversationId = null },
        )
    }

    if (pendingSeparateId != null) {
        SeparateConfirmationDialog(
            contactName = pendingSeparateContactName,
            clientName = pendingSeparateClientName,
            busy = busy,
            onConfirm = confirm@{
                val id = pendingSeparateId ?: return@confirm
                pendingSeparateId = null
                execute {
                    if (bindings.separate(id)) "Conversa separada do cliente."
                    else "Não foi possível separar do cliente."
                }
            },
            onDismiss = { pendingSeparateId = null },
        )
    }

    if (pendingBlockId != null) {
        BlockConfirmationDialog(
            name = pendingBlockName,
            busy = busy,
            onConfirm = confirm@{
                val id = pendingBlockId ?: return@confirm
                pendingBlockId = null
                execute {
                    if (bindings.block(id)) "Conversa bloqueada."
                    else "Conversa não encontrada."
                }
            },
            onDismiss = { pendingBlockId = null },
        )
    }

    if (selected != null) AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text("Trocar cliente") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text("Escolha qual cliente cadastrado corresponde a esta conversa.")
                Spacer(Modifier.height(8.dp))
                clients.forEach { client ->
                    key(client.id) {
                        val formattedPhone = formatPhone(client.phone)
                        val label = buildString {
                            if (chosenClient == client.id) append("✓ ")
                            append(client.name)
                            if (formattedPhone.isNotEmpty()) append(" · ").append(formattedPhone)
                        }
                        TextButton(
                            onClick = { chosenClient = client.id },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(label, modifier = Modifier.fillMaxWidth()) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && selected != null && chosenClient != null,
                onClick = confirm@{
                    val id = selected ?: return@confirm
                    val clientId = chosenClient ?: return@confirm
                    selected = null
                    execute {
                        when {
                            bindings.relink(id, clientId) -> "Cliente da conversa atualizado."
                            bindings.clientLinkedElsewhere(id, clientId) -> CLIENT_LINKED_ELSEWHERE_MESSAGE
                            else -> "Não foi possível trocar o cliente."
                        }
                    }
                },
            ) { Text("Confirmar") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { selected = null }) { Text("Cancelar") } },
    )

    if (showRobotGuide) {
        Dialog(
            onDismissRequest = { showRobotGuide = false },
            // decorFitsSystemWindows = false: sem isso o Dialog não entrega os insets ao Compose e o
            // navigationBarsPadding() do guia vale 0 — o botão de baixo ficava sob a barra de gestos.
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                Box(Modifier.fillMaxSize().statusBarsPadding()) {
                    RoboGuiaScreen(
                        onBack = { showRobotGuide = false },
                        onOpenActivation = onOpenActivation?.let { open ->
                            {
                                showRobotGuide = false
                                open()
                            }
                        },
                    )
                }
            }
        }
    }
}

internal fun conversationDisplayName(conversation: MessagingBindingEntity, client: ClientEntity?): String =
    safeConversationName(conversation, client)

private data class ConversationsActionSnapshot(
    val feedback: String,
    val consent: Boolean,
    val paused: Boolean,
    val serviceBound: Boolean,
)

private data class ConversationsRuntimeStatus(
    val consent: Boolean,
    val paused: Boolean,
    val permission: Boolean,
    val serviceBound: Boolean,
    val licensed: Boolean,
    val whatsappBusinessInstalled: Boolean,
)

private suspend fun readConversationsRuntimeStatus(
    context: Context,
    settings: MessagingSettings,
): ConversationsRuntimeStatus = withContext(Dispatchers.IO) {
    val licensed = try {
        ActivationRuntime.get(context).also { it.initialize() }.view().automationAllowed
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    ConversationsRuntimeStatus(
        consent = settings.operationalEnabled,
        paused = settings.paused,
        permission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
        serviceBound = settings.listenerConnected,
        licensed = licensed,
        whatsappBusinessInstalled = isWhatsAppBusinessInstalled(context),
    )
}
