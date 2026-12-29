package com.barberflow.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BUSINESS_NAME_MAX_LENGTH
import com.barberflow.app.data.ConversationMetricsEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.data.LocalConversationSettings
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.normalizeBusinessName
import com.barberflow.app.data.resolveStoreTimeZone
import com.barberflow.app.instalacao.GuiaCardFutureBackground
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.InstalacaoCard
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.mensagens.MensagensExpandableCard
import com.barberflow.app.mensagens.MensagensRadioCard
import com.barberflow.app.mensagens.MensagensSecondaryButton
import com.barberflow.app.mensagens.MensagensStatusBanner
import com.barberflow.app.mensagens.describePixKey
import com.barberflow.app.mensagens.isForeignPhoneKey
import com.barberflow.app.mensagens.isLandlinePixKey
import com.barberflow.app.mensagens.isUnpayableSavedPhone
import com.barberflow.app.mensagens.mayBeMissing55
import com.barberflow.app.mensagens.normalizePixKey
import com.barberflow.app.mensagens.presetSelectionFor
import com.barberflow.app.mensagens.stylePresetOptions
import com.barberflow.app.messaging.safeTake
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.operationalExecute
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.updateScreenAfterSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

internal enum class SettingsFeedbackTarget {
    BUSINESS_NAME,
    STYLE,
    PAYMENT,
    TIMEOUT_SAVE,
    TIMEOUT_RESET,
    METRICS,
}

internal fun settingsInvalidArgumentMessage(target: SettingsFeedbackTarget): String = when (target) {
    SettingsFeedbackTarget.TIMEOUT_SAVE,
    SettingsFeedbackTarget.TIMEOUT_RESET,
    -> "Escolha um tempo entre 1 e 120 minutos. Os valores anteriores foram mantidos."
    SettingsFeedbackTarget.BUSINESS_NAME ->
        "Não foi possível salvar o nome do salão. Confira o texto informado."
    SettingsFeedbackTarget.STYLE ->
        "Não foi possível salvar o jeito de falar. Escolha uma das opções e tente novamente."
    SettingsFeedbackTarget.PAYMENT ->
        "Não foi possível salvar a forma de pagamento. Confira os dados informados."
    SettingsFeedbackTarget.METRICS ->
        "Não foi possível atualizar as contagens neste aparelho. Tente novamente."
}

internal val ConversationPreferencesSaver: Saver<ConversationPreferencesEntity, Any> = listSaver(
    save = { prefs ->
        listOf<Any>(
            prefs.singleton,
            prefs.timeoutMinutes,
            prefs.greeting,
            prefs.invalidInput,
            prefs.metricsConsent,
            prefs.menusOnly,
            prefs.stylePresetId,
            prefs.styleEmojis,
            prefs.styleFormal,
            prefs.styleConcise,
            prefs.frameStyle,
            prefs.frameTitle,
            prefs.paymentMode,
            prefs.pixKey,
        )
    },
    restore = { raw ->
        if (raw.size < 14) {
            null
        } else {
            runCatching {
                ConversationPreferencesEntity(
                    singleton = raw[0] as Int,
                    timeoutMinutes = raw[1] as Int,
                    greeting = raw[2] as String,
                    invalidInput = raw[3] as String,
                    metricsConsent = raw[4] as Boolean,
                    menusOnly = raw[5] as Boolean,
                    stylePresetId = raw[6] as String,
                    styleEmojis = raw[7] as Boolean,
                    styleFormal = raw[8] as Boolean,
                    styleConcise = raw[9] as Boolean,
                    frameStyle = raw[10] as String,
                    frameTitle = raw[11] as String,
                    paymentMode = raw[12] as String,
                    pixKey = raw[13] as String,
                )
            }.getOrNull()
        }
    },
)

private val StoreZoneSaver: Saver<ZoneId, String> = Saver(
    save = { it.id },
    restore = { resolveStoreTimeZone(it) },
)

/** The host supplies scrolling. Changes remain local and never enable messaging. */
@Composable
fun SettingsPanel(
    db: AppDatabase,
    onBack: (() -> Unit)? = null,
    hostBusy: Boolean = false,
    hostExecute: ((suspend () -> String) -> Unit)? = null,
) {
    val settings = remember(db) { LocalConversationSettings(db) }
    val scope = rememberCoroutineScope()
    val styleOptions = remember { stylePresetOptions() }

    var preferences by rememberSaveable(stateSaver = ConversationPreferencesSaver) {
        mutableStateOf(ConversationPreferencesEntity())
    }
    var metrics by remember(db) { mutableStateOf(emptyList<ConversationMetricsEntity>()) }
    var storeZone by rememberSaveable(stateSaver = StoreZoneSaver) {
        mutableStateOf(DEFAULT_STORE_ZONE)
    }
    var loading by remember(db) { mutableStateOf(true) }
    // Já mostrou os dados uma vez: ao girar, o conteúdo fica (com os botões travados até reler), senão a tela encolhe e volta ao topo.
    var alreadyLoaded by rememberSaveable { mutableStateOf(false) }
    var savedMetricsConsent by rememberSaveable { mutableStateOf(false) }
    var savedMetricsStarted by rememberSaveable { mutableLongStateOf(0L) }
    var savedMetricsCompleted by rememberSaveable { mutableLongStateOf(0L) }
    var savedMetricsFailed by rememberSaveable { mutableLongStateOf(0L) }
    var savedMetricsHuman by rememberSaveable { mutableLongStateOf(0L) }
    var readError by remember(db) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var localBusy by remember { mutableStateOf(false) }
    val busy = hostBusy || localBusy
    val busyNow by rememberUpdatedState(busy)
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val executionFailureSeq = executionState?.failureSeq ?: 0
    var businessNameFeedback by rememberSaveable { mutableStateOf("") }
    var businessNameFeedbackIsError by rememberSaveable { mutableStateOf(false) }
    var styleFeedback by rememberSaveable { mutableStateOf("") }
    var styleFeedbackIsError by rememberSaveable { mutableStateOf(false) }
    var paymentFeedback by rememberSaveable { mutableStateOf("") }
    var paymentFeedbackIsError by rememberSaveable { mutableStateOf(false) }
    var timeoutFeedback by rememberSaveable { mutableStateOf("") }
    var timeoutFeedbackIsError by rememberSaveable { mutableStateOf(false) }
    var timeoutFeedbackAfterReset by rememberSaveable { mutableStateOf(false) }
    var metricsFeedback by rememberSaveable { mutableStateOf("") }
    var metricsFeedbackIsError by rememberSaveable { mutableStateOf(false) }

    var businessNameTouched by rememberSaveable { mutableStateOf(false) }
    var businessName by rememberSaveable { mutableStateOf("") }
    // Valores que ESTA tela mandou gravar: se girar no meio, limpa o marcador quando o valor salvo chegar do banco.
    var businessNameBeingSaved by rememberSaveable { mutableStateOf<String?>(null) }
    var businessNameFailureSeq by rememberSaveable { mutableIntStateOf(0) }

    var presetTouched by rememberSaveable { mutableStateOf(false) }
    var stylePresetId by rememberSaveable { mutableStateOf(ConversationStyles.PADRAO) }
    var presetBeingSaved by rememberSaveable { mutableStateOf<String?>(null) }
    var presetFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    var exampleDialogOpen by rememberSaveable { mutableStateOf(false) }

    var paymentTouched by rememberSaveable { mutableStateOf(false) }
    var paymentMode by rememberSaveable { mutableStateOf("BARBEARIA") }
    var pixKey by rememberSaveable { mutableStateOf("") }
    var pixKeyError by rememberSaveable { mutableStateOf(false) }
    var paymentModeBeingSaved by rememberSaveable { mutableStateOf<String?>(null) }
    var pixKeyBeingSaved by rememberSaveable { mutableStateOf<String?>(null) }
    var paymentFailureSeq by rememberSaveable { mutableIntStateOf(0) }

    var moreOptionsOpen by rememberSaveable { mutableStateOf(false) }
    var timeoutTouched by rememberSaveable { mutableStateOf(false) }
    var timeout by rememberSaveable { mutableStateOf("30") }
    var timeoutBeingSaved by rememberSaveable { mutableStateOf<Int?>(null) }
    var timeoutResetFromInput by rememberSaveable { mutableStateOf<String?>(null) }
    var timeoutFailureSeq by rememberSaveable { mutableIntStateOf(0) }
    var confirmRevoke by rememberSaveable { mutableStateOf(false) }
    var confirmDiscardExit by rememberSaveable { mutableStateOf(false) }
    var allowExitWithoutSaving by remember { mutableStateOf(false) }

    LaunchedEffect(busy, businessNameBeingSaved, businessNameFailureSeq, executionFailureSeq) {
        if (businessNameBeingSaved == null || busy) return@LaunchedEffect
        if (executionFailureSeq < businessNameFailureSeq) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            businessNameFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != businessNameFailureSeq) {
            businessNameBeingSaved = null
        }
    }
    LaunchedEffect(busy, presetBeingSaved, presetFailureSeq, executionFailureSeq) {
        if (presetBeingSaved == null || busy) return@LaunchedEffect
        if (executionFailureSeq < presetFailureSeq) {
            presetFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != presetFailureSeq) {
            presetBeingSaved = null
        }
    }
    LaunchedEffect(busy, paymentModeBeingSaved, pixKeyBeingSaved, paymentFailureSeq, executionFailureSeq) {
        if ((paymentModeBeingSaved == null && pixKeyBeingSaved == null) || busy) return@LaunchedEffect
        if (executionFailureSeq < paymentFailureSeq) {
            paymentFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != paymentFailureSeq) {
            paymentModeBeingSaved = null
            pixKeyBeingSaved = null
        }
    }
    LaunchedEffect(busy, timeoutBeingSaved, timeoutFailureSeq, executionFailureSeq) {
        if (timeoutBeingSaved == null || busy) return@LaunchedEffect
        if (executionFailureSeq < timeoutFailureSeq) {
            timeoutFailureSeq = executionFailureSeq
        } else if (executionFailureSeq != timeoutFailureSeq) {
            timeoutBeingSaved = null
            timeoutResetFromInput = null
        }
    }

    LaunchedEffect(db, refresh) {
        loading = true
        readError = false
        try {
            combine(
                db.dao().conversationPreferencesFlow(),
                db.dao().conversationMetricsFlow(),
                db.dao().settings(),
            ) { configuration, counters, botSettings ->
                Triple(configuration ?: ConversationPreferencesEntity(), counters, botSettings)
            }.collect { (configuration, counters, botSettings) ->
                preferences = configuration
                metrics = counters
                savedMetricsConsent = configuration.metricsConsent
                val operational = counters.firstOrNull { it.source == "operational" }
                savedMetricsStarted = operational?.started ?: 0L
                savedMetricsCompleted = operational?.completed ?: 0L
                savedMetricsFailed = operational?.failed ?: 0L
                savedMetricsHuman = operational?.human ?: 0L
                storeZone = resolveStoreTimeZone(botSettings?.timezone)
                val savedBusinessName = businessNameOf(configuration.frameTitle)
                if (businessNameBeingSaved != null && savedBusinessName == businessNameBeingSaved) {
                    if (normalizeBusinessName(businessName) == savedBusinessName) {
                        businessNameTouched = false
                        businessName = savedBusinessName
                    }
                    businessNameBeingSaved = null
                } else if (!businessNameTouched) {
                    businessName = savedBusinessName
                }
                val savedPreset = presetSelectionFor(configuration.stylePresetId).stylePresetId
                if (presetBeingSaved != null && savedPreset == presetBeingSaved) {
                    if (stylePresetId == savedPreset) {
                        presetTouched = false
                    }
                    presetBeingSaved = null
                } else if (!presetTouched) {
                    stylePresetId = savedPreset
                }
                if (paymentModeBeingSaved != null &&
                    configuration.paymentMode == paymentModeBeingSaved &&
                    configuration.pixKey == pixKeyBeingSaved
                ) {
                    val matchesCurrent = paymentMode == configuration.paymentMode && (
                        paymentMode != "PIX" ||
                            pixKey.trim() == configuration.pixKey ||
                            normalizePixKey(pixKey) == configuration.pixKey
                        )
                    if (matchesCurrent) {
                        paymentTouched = false
                        pixKey = configuration.pixKey
                        pixKeyError = false
                    }
                    paymentModeBeingSaved = null
                    pixKeyBeingSaved = null
                } else if (!paymentTouched) {
                    paymentMode = configuration.paymentMode
                    pixKey = configuration.pixKey
                    pixKeyError = false
                }
                if (timeoutBeingSaved != null && configuration.timeoutMinutes == timeoutBeingSaved) {
                    val matchesCurrent = timeout.trim().toIntOrNull() == timeoutBeingSaved ||
                        (timeoutResetFromInput != null && timeout == timeoutResetFromInput)
                    if (matchesCurrent) {
                        timeoutTouched = false
                        timeout = configuration.timeoutMinutes.toString()
                    }
                    timeoutBeingSaved = null
                    timeoutResetFromInput = null
                } else if (!timeoutTouched) {
                    timeout = configuration.timeoutMinutes.toString()
                }
                loading = false
                alreadyLoaded = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            readError = true
            loading = false
        }
    }

    fun clearAllFeedback() {
        businessNameFeedback = ""
        businessNameFeedbackIsError = false
        styleFeedback = ""
        styleFeedbackIsError = false
        paymentFeedback = ""
        paymentFeedbackIsError = false
        timeoutFeedback = ""
        timeoutFeedbackIsError = false
        metricsFeedback = ""
        metricsFeedbackIsError = false
    }

    fun showFeedback(target: SettingsFeedbackTarget, message: String, isError: Boolean) {
        clearAllFeedback()
        when (target) {
            SettingsFeedbackTarget.BUSINESS_NAME -> {
                businessNameFeedback = message
                businessNameFeedbackIsError = isError
            }
            SettingsFeedbackTarget.STYLE -> {
                styleFeedback = message
                styleFeedbackIsError = isError
            }
            SettingsFeedbackTarget.PAYMENT -> {
                paymentFeedback = message
                paymentFeedbackIsError = isError
            }
            SettingsFeedbackTarget.TIMEOUT_SAVE -> {
                timeoutFeedback = message
                timeoutFeedbackIsError = isError
                timeoutFeedbackAfterReset = false
            }
            SettingsFeedbackTarget.TIMEOUT_RESET -> {
                timeoutFeedback = message
                timeoutFeedbackIsError = isError
                timeoutFeedbackAfterReset = true
            }
            SettingsFeedbackTarget.METRICS -> {
                metricsFeedback = message
                metricsFeedbackIsError = isError
            }
        }
    }

    val executeInFlight = remember { AtomicBoolean(false) }
    fun isBusyNow(): Boolean =
        busyNow || executeInFlight.get() ||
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
        target: SettingsFeedbackTarget,
        success: String,
        onSuccess: () -> Unit = {},
        onError: () -> Unit = {},
        action: suspend () -> Unit,
    ) {
        if (isBusyNow()) return
        clearAllFeedback()
        runner {
            runInsideOverlay(
                onError = { message ->
                    onError()
                    showFeedback(target, message, isError = true)
                },
            ) {
                try {
                    finishDespiteRotation { action() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalArgumentException) {
                    throw FeedbackNotice(settingsInvalidArgumentMessage(target))
                } catch (_: Exception) {
                    throw FeedbackNotice("Não foi possível salvar agora. Tente novamente.")
                }
                if (
                    updateScreenAfterSave {
                        onSuccess()
                        showFeedback(target, success, isError = false)
                    }
                ) {
                    ""
                } else {
                    success
                }
            }
        }
    }

    val timeoutValid = timeout.trim().toIntOrNull() in 1..120
    val canEdit = !loading && !readError && !busy && executionState?.busy != true
    // Enquanto relê o banco depois do giro, o que foi digitado continua contando como não salvo (o Voltar tem de perguntar).
    val showContent = (!loading || alreadyLoaded) && !readError
    val savedStylePresetId = presetSelectionFor(preferences.stylePresetId).stylePresetId
    val hasUnsavedBusinessName = showContent && businessNameTouched &&
        normalizeBusinessName(businessName) != businessNameOf(preferences.frameTitle)
    val hasUnsavedPreset = showContent && presetTouched && stylePresetId != savedStylePresetId
    val hasUnsavedPayment = showContent && paymentTouched && (
        paymentMode != preferences.paymentMode ||
            (paymentMode == "PIX" && pixKey.trim() != preferences.pixKey)
        )
    val hasUnsavedTimeout = showContent && timeoutTouched &&
        timeout.trim() != preferences.timeoutMinutes.toString()
    val hasUnsavedChanges = hasUnsavedBusinessName || hasUnsavedPreset || hasUnsavedPayment || hasUnsavedTimeout

    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    BackHandler(enabled = (busy || executionState?.busy == true || hasUnsavedChanges) && !allowExitWithoutSaving) {
        if (!isBusyNow()) confirmDiscardExit = true
    }
    LaunchedEffect(allowExitWithoutSaving) {
        if (allowExitWithoutSaving) {
            backDispatcher?.onBackPressed()
            allowExitWithoutSaving = false
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Escolha como o robô fala com seus clientes.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (loading && !alreadyLoaded) {
            InstalacaoCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Carregando mensagens…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        } else if (busy || executionState?.busy == true) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = "Em andamento…"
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
                        text = "Não foi possível carregar as opções das mensagens.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    MensagensSecondaryButton(
                        label = "Tentar novamente",
                        enabled = true,
                        onClick = { refresh++ },
                    )
                }
            }
        }

        if (showContent) {
            // 1) Cartão "Seu salão": nome opcional exibido no começo das boas-vindas
            InstalacaoCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Seu salão",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "O nome aparece no começo da mensagem de boas-vindas do robô. Deixe vazio para não mostrar.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    OutlinedTextField(
                        value = businessName,
                        onValueChange = {
                            if (isBusyNow()) return@OutlinedTextField
                            businessNameTouched = true
                            // Corta no limite UTF-16 sem partir cluster de grafema (ZWJ, bandeira, tom de pele, acento, \uFE0F).
                            businessName = safeTake(it, BUSINESS_NAME_MAX_LENGTH)
                            businessNameFeedback = ""
                        },
                        label = { Text("Nome do salão") },
                        supportingText = {
                            Text("Exemplo: Salão da Ana")
                        },
                        enabled = canEdit,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (hasUnsavedBusinessName) {
                        UnsavedChangesHint()
                    }

                    GuiaPrimaryStepButton(
                        label = "Salvar nome",
                        enabled = canEdit,
                        onClick = {
                            if (isBusyNow()) return@GuiaPrimaryStepButton
                            val normalized = normalizeBusinessName(businessName)
                            val successMessage = if (normalized.isEmpty()) {
                                "Nome do salão removido. Não aparece mais nas boas-vindas."
                            } else {
                                "Nome do salão salvo. Já vale para as próximas mensagens."
                            }
                            businessNameBeingSaved = normalized
                            businessNameFailureSeq = executionState?.failureSeq ?: 0
                            execute(
                                target = SettingsFeedbackTarget.BUSINESS_NAME,
                                success = successMessage,
                                onSuccess = {
                                    businessNameTouched = false
                                    businessName = normalized
                                    businessNameBeingSaved = null
                                },
                                onError = {
                                    if (businessNameBeingSaved == normalized) {
                                        businessNameBeingSaved = null
                                    }
                                },
                            ) {
                                settings.saveBusinessName(normalized)
                            }
                        },
                    )

                    if (businessNameFeedback.isNotBlank()) {
                        MensagensStatusBanner(
                            message = businessNameFeedback,
                            isError = businessNameFeedbackIsError,
                            onDismiss = { businessNameFeedback = "" },
                        )
                    }
                }
            }

            // 2) Cartão "Jeito de falar": só os 4 estilos prontos, "Ver exemplo" e "Salvar"
            InstalacaoCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Jeito de falar",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "Vale para as próximas mensagens do robô.",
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
                        Text(
                            text = "Tom das respostas",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        styleOptions.forEach { option ->
                            MensagensRadioCard(
                                title = option.title,
                                example = option.example,
                                selected = stylePresetId == option.id,
                                enabled = canEdit,
                                onSelect = {
                                    if (isBusyNow()) return@MensagensRadioCard
                                    presetTouched = true
                                    stylePresetId = presetSelectionFor(option.id).stylePresetId
                                    styleFeedback = ""
                                },
                            )
                        }
                    }

                    MensagensSecondaryButton(
                        label = "Ver exemplo",
                        enabled = canEdit,
                        onClick = { if (!isBusyNow()) exampleDialogOpen = true },
                    )

                    if (hasUnsavedPreset) {
                        UnsavedChangesHint()
                    }

                    GuiaPrimaryStepButton(
                        label = "Salvar",
                        enabled = canEdit,
                        onClick = {
                            if (isBusyNow()) return@GuiaPrimaryStepButton
                            val picked = presetSelectionFor(stylePresetId)
                            presetBeingSaved = picked.stylePresetId
                            presetFailureSeq = executionState?.failureSeq ?: 0
                            execute(
                                target = SettingsFeedbackTarget.STYLE,
                                success = "Jeito de falar salvo. Já vale para as próximas mensagens.",
                                onSuccess = {
                                    presetTouched = false
                                    presetBeingSaved = null
                                },
                                onError = {
                                    if (presetBeingSaved == picked.stylePresetId) {
                                        presetBeingSaved = null
                                    }
                                },
                            ) {
                                settings.saveServicePreset(
                                    menusOnly = true,
                                    stylePresetId = picked.stylePresetId,
                                    styleEmojis = picked.styleEmojis,
                                    styleFormal = picked.styleFormal,
                                    styleConcise = picked.styleConcise,
                                )
                            }
                        },
                    )

                    if (styleFeedback.isNotBlank()) {
                        MensagensStatusBanner(
                            message = styleFeedback,
                            isError = styleFeedbackIsError,
                            onDismiss = { styleFeedback = "" },
                        )
                    }
                }
            }

            // 2) Cartão "Pagamento": pagar no salão (padrão) ou Pix com chave
            InstalacaoCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Pagamento",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "Como o cliente paga o serviço. Aparece só na mensagem de horário confirmado.",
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
                        MensagensRadioCard(
                            title = "Pagar no salão",
                            example = "As mensagens ficam como estão.",
                            selected = paymentMode == "BARBEARIA",
                            enabled = canEdit,
                            onSelect = {
                                if (isBusyNow()) return@MensagensRadioCard
                                paymentTouched = true
                                paymentMode = "BARBEARIA"
                                pixKeyError = false
                                paymentFeedback = ""
                            },
                        )
                        MensagensRadioCard(
                            title = "Pix",
                            example = "O robô manda sua chave e o valor.",
                            selected = paymentMode == "PIX",
                            enabled = canEdit,
                            onSelect = {
                                if (isBusyNow()) return@MensagensRadioCard
                                paymentTouched = true
                                paymentMode = "PIX"
                                pixKeyError = false
                                paymentFeedback = ""
                            },
                        )
                    }

                    if (paymentMode == "PIX") {
                        // Antes de salvar também: um CPF só com números e um dígito trocado pode ser lido como celular.
                        val untouchedKey = pixKey.trim().takeIf { it.isNotEmpty() && (!paymentTouched || it == preferences.pixKey) }
                        // Versões antigas salvavam telefone que não recebe Pix: avisa ao abrir, porque o cliente não consegue pagar.
                        val savedPhoneRefused = untouchedKey != null && isUnpayableSavedPhone(untouchedKey)
                        val keyRefused = pixKeyError || savedPhoneRefused
                        val savedPhoneDoubtful = untouchedKey != null && mayBeMissing55(untouchedKey)
                        val readKey = if (savedPhoneRefused) null else untouchedKey ?: normalizePixKey(pixKey)
                        OutlinedTextField(
                            value = pixKey,
                            onValueChange = {
                                if (isBusyNow()) return@OutlinedTextField
                                paymentTouched = true
                                pixKey = it
                                pixKeyError = false
                                paymentFeedback = ""
                            },
                            label = { Text("Sua chave Pix") },
                            supportingText = {
                                Text(
                                    text = if (keyRefused && isLandlinePixKey(pixKey)) {
                                        "Telefone fixo não é chave Pix: o banco só aceita celular. Digite o celular com DDD, assim: (34) 99999-1234, ou use outra chave."
                                    } else if (keyRefused) {
                                        "Chave Pix inválida ou com dois jeitos de ler. Digite o CPF com pontos (000.000.000-00), o CNPJ com pontos e barra, ou o celular com DDD entre parênteses ((34) 99999-1234)."
                                    } else if (savedPhoneDoubtful) {
                                        "Confira a chave Pix: pode estar faltando o 55. Hoje ela é $untouchedKey, um telefone de outro país. Se o seu celular é do Brasil, digite de novo assim: (34) 99999-1234."
                                    } else if (readKey != null) {
                                        "Vai como ${describePixKey(readKey)}: $readKey. " +
                                            if (isForeignPhoneKey(readKey)) {
                                                "Se o seu celular é do Brasil, digite de novo assim: (34) 99999-1234."
                                            } else {
                                                "Confira com cuidado: o dinheiro vai para esta chave."
                                            }
                                    } else {
                                        "CPF, CNPJ, celular, e-mail ou chave aleatória. Confira com cuidado: o dinheiro vai para esta chave."
                                    },
                                    modifier = if (keyRefused || savedPhoneDoubtful) {
                                        Modifier.semantics { liveRegion = LiveRegionMode.Assertive }
                                    } else {
                                        Modifier
                                    },
                                )
                            },
                            isError = keyRefused || savedPhoneDoubtful,
                            enabled = canEdit,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (hasUnsavedPayment) {
                        UnsavedChangesHint()
                    }

                    GuiaPrimaryStepButton(
                        label = "Salvar",
                        enabled = canEdit,
                        onClick = {
                            if (isBusyNow()) return@GuiaPrimaryStepButton
                            if (paymentMode == "PIX") {
                                // A chave já salva aparece no campo sem máscara; salvar de novo não pode recusá-la.
                                val normalized = pixKey.trim().takeIf { it.isNotEmpty() && it == preferences.pixKey && !isUnpayableSavedPhone(it) }
                                    ?: normalizePixKey(pixKey)
                                if (normalized == null) {
                                    pixKeyError = true
                                    paymentFeedback = ""
                                } else {
                                    pixKeyError = false
                                    paymentModeBeingSaved = "PIX"
                                    pixKeyBeingSaved = normalized
                                    paymentFailureSeq = executionState?.failureSeq ?: 0
                                    execute(
                                        target = SettingsFeedbackTarget.PAYMENT,
                                        success = "Pagamento salvo. Já vale para os próximos agendamentos.",
                                        onSuccess = {
                                            paymentTouched = false
                                            pixKey = normalized
                                            paymentModeBeingSaved = null
                                            pixKeyBeingSaved = null
                                        },
                                        onError = {
                                            if (paymentModeBeingSaved == "PIX" && pixKeyBeingSaved == normalized) {
                                                paymentModeBeingSaved = null
                                                pixKeyBeingSaved = null
                                            }
                                        },
                                    ) {
                                        settings.savePayment("PIX", normalized)
                                    }
                                }
                            } else {
                                pixKeyError = false
                                val savedPixKey = preferences.pixKey
                                paymentModeBeingSaved = "BARBEARIA"
                                pixKeyBeingSaved = savedPixKey
                                paymentFailureSeq = executionState?.failureSeq ?: 0
                                execute(
                                    target = SettingsFeedbackTarget.PAYMENT,
                                    success = "Pagamento salvo. Já vale para os próximos agendamentos.",
                                    onSuccess = {
                                        paymentTouched = false
                                        paymentModeBeingSaved = null
                                        pixKeyBeingSaved = null
                                    },
                                    onError = {
                                        if (paymentModeBeingSaved == "BARBEARIA" && pixKeyBeingSaved == savedPixKey) {
                                            paymentModeBeingSaved = null
                                            pixKeyBeingSaved = null
                                        }
                                    },
                                ) {
                                    settings.savePayment("BARBEARIA", savedPixKey)
                                }
                            }
                        },
                    )

                    if (paymentFeedback.isNotBlank()) {
                        MensagensStatusBanner(
                            message = paymentFeedback,
                            isError = paymentFeedbackIsError,
                            onDismiss = { paymentFeedback = "" },
                        )
                    }
                }
            }

            // 3) Cartão recolhido "Mais opções" no fim
            MensagensExpandableCard(
                title = "Mais opções",
                subtitle = "Tempo para reiniciar a conversa e contagens neste aparelho",
                expanded = moreOptionsOpen,
                onToggle = { moreOptionsOpen = !moreOptionsOpen },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Tempo de espera da conversa",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Depois de quantos minutos sem resposta do cliente o robô começa a conversa do zero.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = timeout,
                        onValueChange = {
                            if (isBusyNow()) return@OutlinedTextField
                            timeoutTouched = true
                            timeout = it
                            timeoutFeedback = ""
                        },
                        label = { Text("Minutos sem resposta") },
                        supportingText = {
                            Text(
                                text = if (!timeoutValid) {
                                    "Valor inválido. Informe um número entre 1 e 120 minutos."
                                } else {
                                    "Escolha entre 1 e 120 minutos. Padrão: 30."
                                },
                                modifier = if (!timeoutValid) {
                                    Modifier.semantics { liveRegion = LiveRegionMode.Assertive }
                                } else {
                                    Modifier
                                },
                            )
                        },
                        isError = !timeoutValid,
                        enabled = canEdit,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (hasUnsavedTimeout) {
                        UnsavedChangesHint()
                    }
                    GuiaPrimaryStepButton(
                        label = "Salvar tempo",
                        enabled = canEdit && timeoutValid,
                        onClick = {
                            if (isBusyNow()) return@GuiaPrimaryStepButton
                            val minutes = timeout.trim().toIntOrNull() ?: return@GuiaPrimaryStepButton
                            val currentGreeting = preferences.greeting
                            val currentInvalidInput = preferences.invalidInput
                            timeoutBeingSaved = minutes
                            timeoutResetFromInput = null
                            timeoutFailureSeq = executionState?.failureSeq ?: 0
                            execute(
                                target = SettingsFeedbackTarget.TIMEOUT_SAVE,
                                success = "Tempo de espera salvo neste aparelho.",
                                onSuccess = {
                                    timeoutTouched = false
                                    timeout = minutes.toString()
                                    timeoutBeingSaved = null
                                    timeoutResetFromInput = null
                                },
                                onError = {
                                    if (timeoutBeingSaved == minutes && timeoutResetFromInput == null) {
                                        timeoutBeingSaved = null
                                    }
                                },
                            ) {
                                settings.save(
                                    minutes,
                                    currentGreeting,
                                    currentInvalidInput,
                                )
                            }
                        },
                    )
                    if (timeoutFeedback.isNotBlank() && !timeoutFeedbackAfterReset) {
                        MensagensStatusBanner(
                            message = timeoutFeedback,
                            isError = timeoutFeedbackIsError,
                            onDismiss = { timeoutFeedback = "" },
                        )
                    }
                    MensagensSecondaryButton(
                        label = "Voltar para 30 minutos",
                        enabled = canEdit,
                        onClick = {
                            if (isBusyNow()) return@MensagensSecondaryButton
                            val currentGreeting = preferences.greeting
                            val currentInvalidInput = preferences.invalidInput
                            val previousInput = timeout
                            timeoutBeingSaved = 30
                            timeoutResetFromInput = previousInput
                            timeoutFailureSeq = executionState?.failureSeq ?: 0
                            execute(
                                target = SettingsFeedbackTarget.TIMEOUT_RESET,
                                success = "Tempo de espera voltou para 30 minutos.",
                                onSuccess = {
                                    timeoutTouched = false
                                    timeout = "30"
                                    timeoutBeingSaved = null
                                    timeoutResetFromInput = null
                                },
                                onError = {
                                    if (timeoutBeingSaved == 30 && timeoutResetFromInput == previousInput) {
                                        timeoutBeingSaved = null
                                        timeoutResetFromInput = null
                                    }
                                },
                            ) {
                                settings.save(30, currentGreeting, currentInvalidInput)
                            }
                        },
                    )
                    if (timeoutFeedback.isNotBlank() && timeoutFeedbackAfterReset) {
                        MensagensStatusBanner(
                            message = timeoutFeedback,
                            isError = timeoutFeedbackIsError,
                            onDismiss = { timeoutFeedback = "" },
                        )
                    }
                    Text(
                        text = "Mudar o tempo mantém o estilo das mensagens e sua escolha sobre contagens.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Contagens neste aparelho",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Guarda apenas quantos agendamentos começaram, foram confirmados, recusados ou passados para você. Não guarda mensagens, nomes nem telefones e não envia nada para fora do aparelho.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val effectiveMetricsConsent =
                        if (loading && alreadyLoaded) savedMetricsConsent else preferences.metricsConsent
                    val effectiveMetricsCount =
                        if (loading && alreadyLoaded) {
                            ConversationMetricsEntity(
                                source = "operational",
                                started = savedMetricsStarted,
                                completed = savedMetricsCompleted,
                                failed = savedMetricsFailed,
                                human = savedMetricsHuman,
                            )
                        } else {
                            metrics.firstOrNull { it.source == "operational" }
                                ?: ConversationMetricsEntity("operational")
                        }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = effectiveMetricsConsent,
                                enabled = canEdit,
                                role = Role.Checkbox,
                                onValueChange = { consent ->
                                    if (!isBusyNow()) {
                                        if (!consent) {
                                            confirmRevoke = true
                                        } else {
                                            execute(
                                                target = SettingsFeedbackTarget.METRICS,
                                                success = "Contagens neste aparelho ativadas.",
                                            ) {
                                                settings.setMetricsConsent(true)
                                            }
                                        }
                                    }
                                },
                            ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = effectiveMetricsConsent,
                            enabled = canEdit,
                            onCheckedChange = null,
                        )
                        Text(
                            text = "Autorizo guardar estas contagens neste aparelho.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (metricsFeedback.isNotBlank()) {
                        MensagensStatusBanner(
                            message = metricsFeedback,
                            isError = metricsFeedbackIsError,
                            onDismiss = { metricsFeedback = "" },
                        )
                    }
                    if (!effectiveMetricsConsent) {
                        Text(
                            text = "Desativadas. Nenhuma contagem está sendo registrada.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val count = effectiveMetricsCount
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = GuiaCardFutureBackground,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Atendimentos no WhatsApp",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Agendamentos iniciados: ${count.started}\n" +
                                        "Agendamentos confirmados: ${count.completed}\n" +
                                        "Tentativas recusadas: ${count.failed}\n" +
                                        "Pedidos de atendente: ${count.human}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            text = "Estas contagens não comprovam entrega das mensagens no WhatsApp. Cancelamentos e remarcações não entram como novos agendamentos.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    if (confirmRevoke) {
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) confirmRevoke = false },
            title = { SettingsDialogTitle("Desativar e apagar contagens?") },
            text = {
                Text(
                    text = "Apaga as contagens de atendimentos neste aparelho. Sua agenda, clientes e conversas continuam intactos.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (!confirmRevoke || isBusyNow()) return@TextButton
                        confirmRevoke = false
                        execute(
                            target = SettingsFeedbackTarget.METRICS,
                            success = "Contagens desativadas e apagadas.",
                        ) {
                            settings.setMetricsConsent(false)
                        }
                    },
                ) { SettingsDialogButtonText("Desativar e apagar") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy && executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) confirmRevoke = false },
                ) {
                    SettingsDialogButtonText("Manter contagens")
                }
            },
        )
    }

    if (confirmDiscardExit) {
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) confirmDiscardExit = false },
            title = { SettingsDialogTitle("Sair sem salvar?") },
            text = {
                Text(
                    text = "Você fez alterações que ainda não foram salvas. Se sair agora, elas serão perdidas.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        if (!confirmDiscardExit || isBusyNow()) return@TextButton
                        confirmDiscardExit = false
                        if (onBack != null) {
                            onBack()
                        } else {
                            allowExitWithoutSaving = true
                        }
                    },
                ) { SettingsDialogButtonText("Sair sem salvar") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy && executionState?.busy != true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) confirmDiscardExit = false },
                ) {
                    SettingsDialogButtonText("Continuar editando")
                }
            },
        )
    }

    if (exampleDialogOpen) {
        val previewPixKey = if (paymentMode == "PIX") {
            // Mesma regra de salvar Pagamento: aceita a chave já salva sem máscara e normaliza a digitada agora.
            (pixKey.trim().takeIf { it.isNotEmpty() && it == preferences.pixKey && !isUnpayableSavedPhone(it) }
                ?: normalizePixKey(pixKey)).orEmpty()
        } else {
            ""
        }
        ExemploConversaDialog(
            initialStylePresetId = stylePresetId,
            busy = busy || executionState?.busy == true,
            businessName = businessName,
            pixKey = previewPixKey,
            zone = storeZone,
            onUseStyle = { chosen ->
                if (isBusyNow()) return@ExemploConversaDialog
                val picked = presetSelectionFor(chosen.stylePresetId)
                presetTouched = true
                stylePresetId = picked.stylePresetId
                presetBeingSaved = picked.stylePresetId
                presetFailureSeq = executionState?.failureSeq ?: 0
                exampleDialogOpen = false
                execute(
                    target = SettingsFeedbackTarget.STYLE,
                    success = "Jeito de falar salvo. Já vale para as próximas mensagens.",
                    onSuccess = {
                        presetTouched = false
                        presetBeingSaved = null
                    },
                    onError = {
                        if (presetBeingSaved == picked.stylePresetId) {
                            presetBeingSaved = null
                        }
                    },
                ) {
                    settings.saveServicePreset(
                        menusOnly = true,
                        stylePresetId = picked.stylePresetId,
                        styleEmojis = picked.styleEmojis,
                        styleFormal = picked.styleFormal,
                        styleConcise = picked.styleConcise,
                    )
                }
            },
            onDismiss = { if (!isBusyNow()) exampleDialogOpen = false },
        )
    }
}

@Composable
private fun SettingsDialogTitle(title: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = LocalTextStyle.current
        val availablePx = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val titleStyle = remember(title, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(title, baseStyle, availablePx, measurer)
        }
        Text(
            text = title,
            style = titleStyle,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.semantics { heading() },
        )
    }
}

@Composable
private fun SettingsDialogButtonText(label: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.labelLarge
        val availablePx = constraints.maxWidth
        val buttonStyle = remember(label, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(label, baseStyle, availablePx, measurer)
        }
        Text(
            text = label,
            style = buttonStyle,
        )
    }
}

@Composable
private fun UnsavedChangesHint() {
    Text(
        text = "Alteração não salva",
        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}
