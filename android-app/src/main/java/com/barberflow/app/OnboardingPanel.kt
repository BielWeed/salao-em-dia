package com.barberflow.app

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.invalidationTrackerFlow
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.GuiaButtonShape
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.GuiaProgressHeader
import com.barberflow.app.instalacao.GuiaStepCard
import com.barberflow.app.instalacao.visualStateOf
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import com.barberflow.app.messaging.isWhatsAppBusinessInstalled
import com.barberflow.app.messaging.robotSdkIntProvider
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Read-only guidance. The host supplies scrolling, navigation and persistence of dismissal. */
@Composable
fun OnboardingPanel(
    db: AppDatabase,
    onNavigate: (Destination) -> Unit,
    onOpenBarbearia: (BarbeariaSection) -> Unit,
    onFinish: () -> Unit,
    onAllStepsDone: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refresh by remember { mutableIntStateOf(0) }
    var progress by remember(db) { mutableStateOf<OnboardingProgress?>(null) }
    var catalogError by remember(db) { mutableStateOf(false) }
    var status by remember(context) { mutableStateOf<OnboardingRuntimeStatus?>(null) }
    var statusError by remember(context) { mutableStateOf(false) }
    // Até a primeira leitura terminar, ativação e robô não são "pendentes": só ainda não lidos (evita piscar o passo 4 aberto).
    var statusRead by remember(context) { mutableStateOf(false) }

    LaunchedEffect(db, refresh) {
        catalogError = false
        try {
            val dao = db.dao()
            combine(
                dao.services(),
                dao.professionals(),
                dao.workingHours(),
                hasClientsFlow(db),
                dao.professionalServices(),
            ) { services, professionals, hours, hasClients, links ->
                OnboardingProgress.from(services, professionals, hours, emptyList(), links)
                    .copy(clientsReady = hasClients)
            }.collect { progress = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            progress = null
            catalogError = true
        }
    }

    LaunchedEffect(context, lifecycleOwner, refresh) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                try {
                    status = readOnboardingRuntimeStatus(context)
                    statusError = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status = null
                    statusError = true
                }
                statusRead = true
                withContext(Dispatchers.Main.immediate) { delay(1500) }
            }
        }
    }

    val loadingCatalog = (progress == null && !catalogError) || (!statusRead && !statusError)
    val hasAnyError = catalogError || statusError
    val stepHasError: (Int) -> Boolean = { index ->
        (index < 3 && catalogError) || (index >= 3 && statusError)
    }
    val steps = onboardingSteps(progress, status)
    val currentStep = when {
        loadingCatalog -> null
        hasAnyError -> steps.withIndex()
            .firstOrNull { (index, step) -> !stepHasError(index) && step.done != true }
            ?.value?.number
        else -> onboardingCurrentStep(steps)
    }
    val visualStates = if (hasAnyError) {
        steps.mapIndexed { index, step ->
            if (stepHasError(index)) {
                EstadoPasso.FUTURO
            } else {
                visualStateOf(step = step.number, done = step.done == true, current = currentStep)
            }
        }
    } else {
        onboardingVisualStates(steps, loading = loadingCatalog)
    }
    val doneCount = visualStates.count { it == EstadoPasso.FEITO }
    val allDone = !hasAnyError && !loadingCatalog && visualStates.isNotEmpty() && visualStates.all { it == EstadoPasso.FEITO }
    val headerLabel = when {
        hasAnyError -> "Não foi possível conferir"
        loadingCatalog -> "Carregando…"
        else -> onboardingProgressLabel(doneCount, steps.size)
    }
    val currentOnAllStepsDone by rememberUpdatedState(onAllStepsDone)

    LaunchedEffect(allDone) {
        if (allDone) currentOnAllStepsDone()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (allDone) "Tudo pronto!" else "Vamos preparar seu salão",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "5 passos. Leva uns 10 minutos.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Box(Modifier.padding(top = 4.dp)) {
            GuiaProgressHeader(
                states = visualStates,
                currentStep = currentStep,
                label = headerLabel,
                liveRegion = if (loadingCatalog && !hasAnyError) LiveRegionMode.Polite else null,
            )
        }

        val errorText = onboardingErrorMessage(catalogError = catalogError, statusError = statusError)
        if (errorText != null) {
            AoLadoOuEmbaixo(
                principal = {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                },
                lateral = {
                    TextButton(
                        onClick = { refresh++ },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = "Tentar de novo",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                vao = 8.dp,
                vaoEmbaixo = 4.dp,
                recuoEmbaixo = (-12).dp,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            steps.forEachIndexed { index, step ->
                val visualState = visualStates[index]
                val openStep: () -> Unit = {
                    when (step.destination) {
                        OnboardingStepDestination.SERVICOS -> onOpenBarbearia(BarbeariaSection.SERVICOS)
                        OnboardingStepDestination.EQUIPE -> onOpenBarbearia(BarbeariaSection.EQUIPE)
                        OnboardingStepDestination.CLIENTES -> onNavigate(Destination.Tab(MainTab.CLIENTES))
                        OnboardingStepDestination.ATIVACAO -> onNavigate(Destination.InstalacaoItem(InstallItem.ATIVACAO))
                        // O nome do destino fica (é gravado e testado); o passo do robô agora abre Clientes, onde a chave do robô mora.
                        OnboardingStepDestination.CONVERSAS -> onNavigate(Destination.Tab(MainTab.CLIENTES))
                    }
                }
                val isStepError = stepHasError(index)
                val isStepLoading = (index < 3 && progress == null && !catalogError) ||
                    (index >= 3 && !statusRead && !statusError)
                val compactLabel = when {
                    isStepError || !step.actionEnabled -> "${step.title}, indisponível"
                    isStepLoading || loadingCatalog -> "${step.title}, carregando"
                    visualState == EstadoPasso.FEITO -> "${step.title}, feito"
                    else -> "${step.title}, pendente"
                }
                val compactClick = if (isStepError || isStepLoading || loadingCatalog || !step.actionEnabled) {
                    null
                } else {
                    openStep
                }
                GuiaStepCard(
                    number = step.number,
                    title = step.title,
                    explanation = step.explanation,
                    state = visualState,
                    errorMessage = null,
                    showFutureExplanation = false,
                    onCompactClick = compactClick,
                    compactContentDescription = compactLabel,
                    actionContent = {
                        if (step.actionEnabled) {
                            GuiaPrimaryStepButton(
                                label = step.buttonLabel,
                                onClick = openStep,
                            )
                        }
                    },
                )
            }
        }

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            TextButton(
                onClick = { onNavigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)) },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Ver como o robô responde"
                    },
            ) {
                Text(
                    text = "Ver como o robô responde ›",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }

        if (allDone) {
            GuiaPrimaryStepButton(
                label = "Ir para a agenda",
                onClick = onFinish,
            )
        } else {
            OutlinedButton(
                onClick = onFinish,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp),
                shape = GuiaButtonShape,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Text(
                    text = "Ir para a agenda",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Text(
            text = "Dá para rever isto em Instalação › Ajuda.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal data class OnboardingRuntimeStatus(
    val activation: ActivationView,
    val permission: Boolean,
    val connected: Boolean,
    val operationalConsent: Boolean,
    val paused: Boolean,
    val whatsappBusinessInstalled: Boolean = true,
    val androidSupported: Boolean = true,
) {
    val robotReady: Boolean
        get() = androidSupported &&
            activation.automationAllowed &&
            permission &&
            connected &&
            operationalConsent &&
            !paused &&
            whatsappBusinessInstalled
}

internal enum class OnboardingStepDestination {
    SERVICOS,
    EQUIPE,
    CLIENTES,
    ATIVACAO,
    CONVERSAS,
}

internal data class OnboardingStepUi(
    val number: Int,
    val title: String,
    val done: Boolean?,
    val explanation: String,
    val buttonLabel: String,
    val destination: OnboardingStepDestination,
    val actionEnabled: Boolean = true,
)

internal fun onboardingSteps(
    progress: OnboardingProgress?,
    status: OnboardingRuntimeStatus?,
): List<OnboardingStepUi> = listOf(
    OnboardingStepUi(
        number = 1,
        title = "Serviços",
        done = progress?.servicesReady,
        explanation = "Cadastre o que você oferece, com preço e duração.",
        buttonLabel = "Cadastrar serviço",
        destination = OnboardingStepDestination.SERVICOS,
    ),
    OnboardingStepUi(
        number = 2,
        title = "Equipe e horários",
        done = progress?.let { it.professionalsReady && it.hoursReady && (!it.servicesReady || it.linksReady) },
        explanation = when {
            progress?.professionalsReady == true && !progress.hoursReady ->
                "Falta definir os dias e horários de trabalho."
            progress?.servicesReady == true && progress.professionalsReady && progress.hoursReady && !progress.linksReady ->
                "Vincule um serviço ativo a quem atende e tem horário."
            else -> "Cadastre quem atende e os dias de trabalho."
        },
        buttonLabel = "Cadastrar equipe",
        destination = OnboardingStepDestination.EQUIPE,
    ),
    OnboardingStepUi(
        number = 3,
        title = "Primeiro cliente",
        done = progress?.clientsReady,
        explanation = "Cadastre um cliente para fazer o primeiro agendamento.",
        buttonLabel = "Cadastrar cliente",
        destination = OnboardingStepDestination.CLIENTES,
    ),
    OnboardingStepUi(
        number = 4,
        title = "Ativar o aparelho",
        done = status?.activation?.automationAllowed,
        explanation = "Use o código que veio na compra. Não precisa de internet.",
        buttonLabel = "Ativar",
        destination = OnboardingStepDestination.ATIVACAO,
    ),
    OnboardingStepUi(
        number = 5,
        title = "Ligar o robô no WhatsApp",
        done = status?.robotReady,
        explanation = when {
            status != null && !status.androidSupported -> UNSUPPORTED_ANDROID_ROBOT_MESSAGE
            status != null && !status.whatsappBusinessInstalled ->
                "Instale o WhatsApp Business para o robô responder."
            else -> "Deixe o robô responder seus clientes no WhatsApp Business."
        },
        buttonLabel = "Ligar o robô",
        destination = OnboardingStepDestination.CONVERSAS,
        actionEnabled = status?.androidSupported != false,
    ),
)

internal fun onboardingCurrentStep(steps: List<OnboardingStepUi>): Int? {
    val index = steps.indexOfFirst { it.done != true }
    return if (index >= 0) steps[index].number else null
}

internal fun onboardingVisualStates(
    steps: List<OnboardingStepUi>,
    loading: Boolean,
): List<EstadoPasso> {
    if (loading) return List(steps.size) { EstadoPasso.FUTURO }
    val current = onboardingCurrentStep(steps)
    return steps.map { step ->
        visualStateOf(step = step.number, done = step.done == true, current = current)
    }
}

internal fun onboardingErrorMessage(catalogError: Boolean, statusError: Boolean): String? = when {
    catalogError && statusError -> "Não foi possível ler seus cadastros nem o estado do robô."
    catalogError -> "Não foi possível ler seus cadastros."
    statusError -> "Não foi possível verificar a ativação e o estado do robô."
    else -> null
}

internal fun onboardingProgressLabel(doneCount: Int, total: Int): String =
    if (doneCount == 1) "1 de $total pronto" else "$doneCount de $total prontos"

internal fun hasClientsFlow(db: AppDatabase): Flow<Boolean> =
    db.invalidationTrackerFlow("clients", emitInitialState = true)
        .conflate()
        .map {
            db.openHelper.readableDatabase.query("SELECT 1 FROM clients LIMIT 1").use { cursor ->
                cursor.moveToFirst()
            }
        }
        .flowOn(Dispatchers.IO)
        .distinctUntilChanged()

internal suspend fun readOnboardingRuntimeStatus(
    context: Context,
    sdkInt: Int = robotSdkIntProvider(),
): OnboardingRuntimeStatus =
    withContext(Dispatchers.IO) {
        val activation = ActivationRuntime.get(context)
        activation.initialize() // Só lê o código guardado neste aparelho; sem rede.
        val settings = MessagingSettings(context)
        OnboardingRuntimeStatus(
            activation = activation.view(),
            permission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
            connected = settings.listenerConnected,
            operationalConsent = settings.operationalEnabled,
            paused = settings.paused,
            whatsappBusinessInstalled = isWhatsAppBusinessInstalled(context),
            androidSupported = isAndroidSupportedForRobot(sdkInt),
        )
    }

internal fun activationSummary(activation: ActivationView?, error: Boolean): String = when {
    error -> "Não foi possível consultar a ativação"
    activation == null || !activation.initialized -> "Consultando ativação…"
    activation.automationAllowed -> "Ativado neste aparelho"
    activation.problem == ActivationProblem.NO_DEVICE_ID -> "Não foi possível ler o código deste aparelho"
    else -> "Falta ativar: abra Instalação › Ativar o aparelho"
}
