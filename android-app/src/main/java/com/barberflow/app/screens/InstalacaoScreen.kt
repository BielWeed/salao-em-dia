package com.barberflow.app.screens

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.BuildConfig
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.SettingsPanel
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.instalacao.ChecklistItemRow
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.FuncionamentoPanel
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.InstallStatus
import com.barberflow.app.instalacao.InstalacaoActionRow
import com.barberflow.app.instalacao.InstalacaoCard
import com.barberflow.app.instalacao.InstalacaoDivider
import com.barberflow.app.instalacao.InstalacaoSectionHeader
import com.barberflow.app.instalacao.InstalacaoSummaryCard
import com.barberflow.app.instalacao.InstallationHealth
import com.barberflow.app.instalacao.RobotToggleRow
import com.barberflow.app.instalacao.buildChecklistItems
import com.barberflow.app.instalacao.etapasPendentes
import com.barberflow.app.instalacao.evaluateRobotSwitch
import com.barberflow.app.instalacao.funcionamentoRowPresentation
import com.barberflow.app.instalacao.hasBrazilianTimezoneMismatch
import com.barberflow.app.instalacao.legendaBotaoInstalacao
import com.barberflow.app.instalacao.rotuloBotao
import com.barberflow.app.instalacao.shouldShowSummaryCard
import com.barberflow.app.instalacao.startSettingsActivitySafely
import com.barberflow.app.instalacao.summarizeInstallation
import com.barberflow.app.instalacao.totalEtapasInstalacao
import com.barberflow.app.mensagens.isUnpayableSavedPhone
import com.barberflow.app.mensagens.mayBeMissing55
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.desligarRobo
import com.barberflow.app.messaging.ligarRobo
import com.barberflow.app.messaging.readRobotStatus
import com.barberflow.app.messaging.rememberRobotStatusSamples
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.tryAcquireTapWindow
import com.barberflow.app.ui.updateScreenAfterSave
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.update.UpdatePanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

internal const val PRIVACY_POLICY_URL = "https://bielweed.github.io/privacidade/"
private const val PRIVACY_POLICY_FALLBACK_MESSAGE = "Abra no navegador: bielweed.github.io/privacidade"
internal const val PIX_KEY_CHECK_ERROR_MESSAGE = "Não foi possível conferir a chave Pix. Toque aqui para verificar."
/** Mesmo arquivo e chave de [MessagingSettings] (`MessagingSettings.kt:194` e `:1029`, privada lá). */
private const val MESSAGING_SAFETY_PREFS = "messaging_safety"
private val MESSAGING_CONFIRMATION_WARNING_KEYS = setOf("op_dismissed_confirmations", "op_unnamed_warning_ids")
internal const val OUTBOX_FLOW_RETRY_DELAY_MS = 1_000L

internal data class DeviceHealthSnapshot(
    val batteryRestricted: Boolean?,
    val dismissedConfirmations: Int,
)

private data class OutboxHealthState(
    val counts: DiagnosticOutboxCounts? = null,
    val failed: Boolean = false,
    val loaded: Boolean = false,
)

private data class DeviceHealthState(
    val batteryRestricted: Boolean? = null,
    val dismissedConfirmations: Int = 0,
    val failed: Boolean = false,
    val loaded: Boolean = false,
)

private data class ToggledRobotOverride(
    val clearAfterPollSeq: Long,
    val status: RobotStatus,
)

internal fun readDeviceHealthSnapshot(context: Context): DeviceHealthSnapshot {
    val powerManager = context.getSystemService(PowerManager::class.java)
    val unrestrictedBattery = powerManager?.isIgnoringBatteryOptimizations(context.packageName)
    val dismissed = MessagingSettings(context).dismissedConfirmationWarnings.size
    return DeviceHealthSnapshot(
        batteryRestricted = unrestrictedBattery?.not(),
        dismissedConfirmations = dismissed,
    )
}

internal fun combineInstallationHealth(
    outboxLoaded: Boolean,
    outbox: DiagnosticOutboxCounts?,
    outboxFailed: Boolean,
    deviceLoaded: Boolean,
    batteryRestricted: Boolean?,
    dismissedConfirmations: Int,
    deviceFailed: Boolean,
): InstallationHealth = when {
    outboxFailed || deviceFailed -> InstallationHealth(
        outbox = null,
        batteryRestricted = null,
        failed = true,
    )
    !outboxLoaded || !deviceLoaded -> InstallationHealth()
    else -> InstallationHealth(
        outbox = outbox,
        batteryRestricted = batteryRestricted,
        failed = false,
        dismissedConfirmations = dismissedConfirmations,
    )
}

internal fun <T> outboxCountsResilientFlow(
    sourceFactory: () -> Flow<T>,
    retryDelayMs: Long = OUTBOX_FLOW_RETRY_DELAY_MS,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    onFailure: () -> Unit,
): Flow<T> = flow {
    emitAll(sourceFactory())
}
    .flowOn(ioDispatcher)
    .retryWhen { cause, _ ->
        if (cause is CancellationException) throw cause
        if (cause !is Exception) throw cause
        onFailure()
        withContext(Dispatchers.Main.immediate) { delay(retryDelayMs) }
        true
    }

internal fun pixKeyWarningFlow(source: Flow<ConversationPreferencesEntity?>): Flow<String?> = source
    .map {
        when {
            it == null || it.paymentMode != "PIX" -> null
            isUnpayableSavedPhone(it.pixKey) -> "A chave Pix salva não recebe pagamento. Toque aqui para trocar."
            mayBeMissing55(it.pixKey) -> "Confira a chave Pix: pode estar faltando o 55. Toque aqui."
            else -> null
        }
    }
    .catch { error ->
        if (error is CancellationException) throw error
        if (error !is Exception) throw error
        emit(PIX_KEY_CHECK_ERROR_MESSAGE)
    }

/**
 * O que a Cópia de segurança precisa do dono do banco (OperationalApp): ele guarda os seletores de arquivo
 * e a lógica de exportar, restaurar e apagar; aqui só ficam os botões e as confirmações de cada um.
 */
internal class CopiaActions(
    val restoreUri: Uri?,
    val onExport: () -> Unit,
    val onPickBackup: () -> Unit,
    val onRestoreDismiss: () -> Unit,
    val onRestoreConfirm: (Uri) -> Unit,
    val onEraseConfirmed: () -> Unit,
    val isFilePickerInFlight: () -> Boolean = { false },
)

/**
 * Instalação (desenho 07 aprovado): resumo geral, checklist real "Para o robô funcionar",
 * seção "Robô do WhatsApp" com chave liga/desliga segura e seção "Este aparelho".
 * Assinatura congelada.
 */
@Composable
internal fun InstalacaoScreen(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    onBack: () -> Unit,
    onOpen: (InstallItem) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    val hostOrExecBusy = host.busy || executionState?.busy == true
    fun isBusyNow(): Boolean = busyNow || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true

    val robotPoll = rememberRobotStatusSamples(db)
    val polledSample by robotPoll.sample
    val polledRobot = polledSample.status
    var toggledRobot by remember(db) { mutableStateOf<ToggledRobotOverride?>(null) }
    LaunchedEffect(polledSample, toggledRobot) {
        val currentToggle = toggledRobot ?: return@LaunchedEffect
        if (polledRobot != null && polledSample.pollTick > currentToggle.clearAfterPollSeq) {
            toggledRobot = null
        }
    }
    val robot = toggledRobot?.status ?: polledRobot

    var outboxState by remember(db) { mutableStateOf(OutboxHealthState()) }
    var deviceState by remember(db, context) { mutableStateOf(DeviceHealthState()) }
    val health = remember(outboxState, deviceState) {
        combineInstallationHealth(
            outboxLoaded = outboxState.loaded,
            outbox = outboxState.counts,
            outboxFailed = outboxState.failed,
            deviceLoaded = deviceState.loaded,
            batteryRestricted = deviceState.batteryRestricted,
            dismissedConfirmations = deviceState.dismissedConfirmations,
            deviceFailed = deviceState.failed,
        )
    }
    var healthRefresh by remember { mutableIntStateOf(0) }
    val deviceRefresh = remember(db, context) { Channel<Unit>(Channel.CONFLATED) }
    var deviceZone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var timezoneCheckAt by remember { mutableStateOf(Instant.now()) }

    DisposableEffect(context, deviceRefresh) {
        val appContext = context.applicationContext ?: context
        val registered: Pair<SharedPreferences, SharedPreferences.OnSharedPreferenceChangeListener>? = try {
            val prefs = appContext.getSharedPreferences(MESSAGING_SAFETY_PREFS, Context.MODE_PRIVATE)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key in MESSAGING_CONFIRMATION_WARNING_KEYS) {
                    deviceRefresh.trySend(Unit)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            prefs to listener
        } catch (_: Exception) {
            null
        }
        onDispose {
            registered?.let { (prefs, listener) ->
                try {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                } catch (_: Exception) {
                    // Contexto já encerrado; nada a desregistrar.
                }
            }
        }
    }

    LaunchedEffect(healthRefresh, deviceRefresh) {
        if (healthRefresh > 0) deviceRefresh.trySend(Unit)
    }

    LaunchedEffect(db, owner, context, deviceRefresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            deviceZone = ZoneId.systemDefault()
            timezoneCheckAt = Instant.now()
            suspend fun refreshDeviceHealth() {
                deviceState = try {
                    val snapshot = withContext(Dispatchers.IO) { readDeviceHealthSnapshot(context) }
                    DeviceHealthState(
                        batteryRestricted = snapshot.batteryRestricted,
                        dismissedConfirmations = snapshot.dismissedConfirmations,
                        failed = false,
                        loaded = true,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    DeviceHealthState(
                        batteryRestricted = null,
                        dismissedConfirmations = 0,
                        failed = true,
                        loaded = true,
                    )
                }
            }
            launch {
                outboxCountsResilientFlow(
                    sourceFactory = { db.dao().outboxCountsFlow() },
                    onFailure = {
                        outboxState = OutboxHealthState(counts = null, failed = true, loaded = true)
                    },
                ).collect { counts ->
                    outboxState = OutboxHealthState(counts = counts, failed = false, loaded = true)
                }
            }
            launch {
                deviceRefresh.tryReceive()
                refreshDeviceHealth()
                for (ignored in deviceRefresh) {
                    refreshDeviceHealth()
                }
            }
        }
    }

    // Chave salva por versão antiga ou trazida por uma cópia: o robô a envia, e o cliente não consegue pagar.
    val pixKeyWarning by remember(db) {
        pixKeyWarningFlow(db.dao().conversationPreferencesFlow())
    }.collectAsState(null)

    val summary = remember(robot, health) {
        summarizeInstallation(
            robot = robot,
            outbox = health.outbox,
            batteryRestricted = health.batteryRestricted,
            diagnosticFailed = health.failed,
            dismissedConfirmations = health.dismissedConfirmations,
        )
    }
    val checklist = remember(robot, health.batteryRestricted, health.failed) {
        buildChecklistItems(
            robot = robot,
            batteryRestricted = health.batteryRestricted,
            diagnosticFailed = health.failed,
        )
    }
    val pendentes = remember(robot, health) {
        if (robot == null || (health.outbox == null && !health.failed)) {
            emptyList()
        } else {
            etapasPendentes(
                licensed = robot.licensed,
                roboPronto = robot.operationalConsent &&
                    robot.notificationPermission &&
                    robot.listenerConnected &&
                    robot.whatsappBusinessInstalled,
                bateriaLivre = health.batteryRestricted?.not(),
                androidSuportado = robot.androidSupported,
            )
        }
    }
    val switchState = remember(robot) { evaluateRobotSwitch(robot) }
    // Só compara depois da primeira leitura de bot_settings para não piscar aviso contra o fallback inicial.
    val timezoneMismatch = remember(storeZoneLoaded, data.zone, deviceZone, timezoneCheckAt) {
        storeZoneLoaded && hasBrazilianTimezoneMismatch(data.zone, deviceZone, timezoneCheckAt)
    }
    val funcionamentoRow = remember(summary, timezoneMismatch) {
        funcionamentoRowPresentation(summary, timezoneMismatch)
    }
    val funcionamentoStatusColor = when (funcionamentoRow.status) {
        InstallStatus.OK -> BarberColors.OkText
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.onPrimaryContainer
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    // A mesma porta de Clientes: messaging/RobotToggle.kt (em Dispatchers.IO, via host.execute).
    // Nunca altera operationalEnabled (aceite no passo a passo ou Conversas) nem bot_settings.paused.
    val toggleRobot: (Boolean) -> Unit = { turnOn ->
        if (!isBusyNow()) {
            val appContext = context.applicationContext ?: context
            host.execute {
                val resultado = finishDespiteRotation {
                    if (turnOn) {
                        ligarRobo(appContext, db)
                    } else {
                        desligarRobo(appContext)
                    }
                }
                val refreshed = try {
                    readRobotStatus(appContext, db)
                } catch (_: CancellationException) {
                    // Tela descartada pelo giro: a recriada lê o estado sozinha, mas o aviso segue.
                    null
                } catch (_: Exception) {
                    null
                }
                updateScreenAfterSave {
                    toggledRobot = refreshed?.let {
                        ToggledRobotOverride(
                            clearAfterPollSeq = robotPoll.currentStartedSeq(),
                            status = it,
                        )
                    }
                    healthRefresh++
                }
                if (resultado.aviso) throw FeedbackNotice(resultado.mensagem)
                resultado.mensagem
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        SubHeader("Instalação", { if (!isBusyNow()) onBack() }, backEnabled = !hostOrExecBusy) {
            OutlinedButton(
                onClick = { if (!isBusyNow()) onOpen(InstallItem.AJUDA) },
                enabled = !hostOrExecBusy,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
            ) {
                Text(
                    text = InstallItem.AJUDA.label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        ScreenColumn {
            Text(
                text = "O que é técnico fica aqui. É feito uma vez só.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (pendentes.isNotEmpty()) {
                val androidSuportado = robot?.androidSupported != false
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GuiaPrimaryStepButton(
                        label = rotuloBotao(pendentes, total = totalEtapasInstalacao(androidSuportado)),
                        enabled = !hostOrExecBusy,
                        onClick = {
                            if (!isBusyNow()) {
                                when (pendentes.first()) {
                                    EtapaInstalacao.ATIVACAO -> onOpen(InstallItem.ATIVACAO)
                                    EtapaInstalacao.ROBO -> host.navigate(Destination.RoboGuia)
                                    EtapaInstalacao.BATERIA -> host.navigate(Destination.Bateria)
                                }
                            }
                        },
                    )
                    Text(
                        text = legendaBotaoInstalacao(androidSuportado),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (shouldShowSummaryCard(summary)) {
                InstalacaoSummaryCard(
                    summary = summary,
                    onAction = { destination -> if (!isBusyNow()) host.navigate(destination) },
                    enabled = !hostOrExecBusy,
                )
            }

            InstalacaoCard {
                Text(
                    text = "Para o robô funcionar",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                        .semantics { heading() },
                )
                checklist.forEachIndexed { index, item ->
                    if (index > 0) InstalacaoDivider()
                    ChecklistItemRow(
                        item = item,
                        onClick = { if (!isBusyNow()) host.navigate(item.target) },
                        enabled = !hostOrExecBusy,
                    )
                }
                Spacer(Modifier.height(4.dp))
            }

            InstalacaoSectionHeader("Robô do WhatsApp")
            InstalacaoCard {
                RobotToggleRow(
                    state = switchState,
                    busy = hostOrExecBusy,
                    onToggle = toggleRobot,
                    onFix = { destination -> if (!isBusyNow()) host.navigate(destination) },
                    onForcePause = { toggleRobot(false) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.Edit,
                    title = InstallItem.MENSAGENS.label,
                    subtitle = pixKeyWarning ?: "Estilo, tempo de resposta e contagens",
                    trailingLabel = pixKeyWarning?.let { "Atenção" },
                    trailingColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = { if (!isBusyNow()) onOpen(InstallItem.MENSAGENS) },
                    enabled = !hostOrExecBusy,
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.History,
                    title = InstallItem.HISTORICO.label,
                    subtitle = "Lembretes locais e registro da agenda",
                    onClick = { if (!isBusyNow()) onOpen(InstallItem.HISTORICO) },
                    enabled = !hostOrExecBusy,
                )
            }

            ConversasEmClientesCard(
                onClick = { if (!isBusyNow()) host.navigate(Destination.Tab(MainTab.CLIENTES)) },
                enabled = !hostOrExecBusy,
            )

            InstalacaoSectionHeader("Este aparelho")
            InstalacaoCard {
                InstalacaoActionRow(
                    icon = Icons.Outlined.HealthAndSafety,
                    title = InstallItem.FUNCIONAMENTO.label,
                    subtitle = funcionamentoRow.subtitle,
                    trailingLabel = funcionamentoRow.trailingLabel,
                    trailingColor = funcionamentoStatusColor,
                    onClick = { if (!isBusyNow()) onOpen(InstallItem.FUNCIONAMENTO) },
                    enabled = !hostOrExecBusy,
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.Archive,
                    title = InstallItem.COPIA.label,
                    subtitle = "Exportar, restaurar ou apagar dados locais",
                    onClick = { if (!isBusyNow()) onOpen(InstallItem.COPIA) },
                    enabled = !hostOrExecBusy,
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.SystemUpdate,
                    title = InstallItem.ATUALIZACOES.label,
                    subtitle = "Versão ${BuildConfig.VERSION_NAME} instalada",
                    onClick = { if (!isBusyNow()) onOpen(InstallItem.ATUALIZACOES) },
                    enabled = !hostOrExecBusy,
                )
            }

            val privacyTapGuard = remember { AtomicLong(-1L) }
            TextButton(
                onClick = {
                    if (!isBusyNow() && tryAcquireTapWindow(privacyTapGuard, SystemClock.elapsedRealtime())) {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL))
                        if (!startSettingsActivitySafely(context, intent)) {
                            Toast.makeText(context, PRIVACY_POLICY_FALLBACK_MESSAGE, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                enabled = !hostOrExecBusy,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .heightIn(min = 48.dp),
            ) {
                Text("Política de privacidade")
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * O aviso de que as conversas mudaram de lugar (desenho 11): um cartão branco simples, sem número nem estado, que leva a Clientes.
 * O toque abre a aba Clientes sem pedir filtro: quem chega daqui veio olhar a lista toda, não "Com você".
 */
@Composable
private fun ConversasEmClientesCard(onClick: () -> Unit, enabled: Boolean = true) {
    InstalacaoCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Person,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Conversas agora ficam em Clientes.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Abrir Clientes",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Um item da Instalação aberto: cabeçalho com a seta de voltar e o painel existente por baixo. */
@Composable
internal fun InstalacaoItemScreen(
    item: InstallItem,
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    copia: CopiaActions,
    onBack: () -> Unit,
    onboardingNavigate: (Destination) -> Unit,
    onOpenBarbearia: (BarbeariaSection) -> Unit,
    onboardingFinish: () -> Unit,
    etapasPendentes: List<EtapaInstalacao>? = emptyList(),
    onProximoEtapa: ((EtapaInstalacao) -> Unit)? = null,
    backBlocked: Boolean = false,
    onActivationBusyChange: (Boolean) -> Unit = {},
) {
    var activationBusy by remember(item) { mutableStateOf(false) }
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    val hostOrExecBusy = host.busy || executionState?.busy == true
    val blocksBackOnHostBusy = item == InstallItem.COPIA ||
        item == InstallItem.FUNCIONAMENTO ||
        item == InstallItem.MENSAGENS ||
        item == InstallItem.HISTORICO
    val effectiveBackBlocked = backBlocked ||
        (item == InstallItem.COPIA && copia.isFilePickerInFlight()) ||
        (item == InstallItem.ATIVACAO && (activationBusy || ActivationUiAttemptState.isInFlight)) ||
        (blocksBackOnHostBusy && hostOrExecBusy)
    val isBlockedNow: () -> Boolean = {
        effectiveBackBlocked ||
            (item == InstallItem.COPIA && copia.isFilePickerInFlight()) ||
            (item == InstallItem.ATIVACAO && (activationBusy || ActivationUiAttemptState.isInFlight)) ||
            (
                blocksBackOnHostBusy &&
                    (busyNow || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true)
                )
    }
    val safeOnBack: () -> Unit = { if (!isBlockedNow()) onBack() }
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val onHeaderBack: () -> Unit = {
        if (!isBlockedNow()) {
            if (backDispatcher?.hasEnabledCallbacks() == true) {
                backDispatcher.onBackPressed()
            } else {
                onBack()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        SubHeader(item.label, onHeaderBack, backEnabled = !effectiveBackBlocked)
        key(item) {
            ScreenColumn {
                when (item) {
                    InstallItem.ATIVACAO -> ActivationPanel(
                        etapasPendentes = etapasPendentes,
                        onProximo = onProximoEtapa,
                        onVoltar = safeOnBack,
                        zone = data.zone,
                        onBusyChange = { busy ->
                            activationBusy = busy
                            onActivationBusyChange(busy)
                        },
                    )
                    InstallItem.MENSAGENS -> SettingsPanel(
                        db,
                        onBack = safeOnBack,
                        hostBusy = hostOrExecBusy,
                        hostExecute = host.execute,
                    )
                    InstallItem.FUNCIONAMENTO -> FuncionamentoPanel(
                        db,
                        data.zone,
                        hostOrExecBusy,
                        host.execute,
                    )
                    InstallItem.ATUALIZACOES -> UpdatePanel()
                    InstallItem.COPIA -> CopiaPanel(hostOrExecBusy, copia)
                    InstallItem.HISTORICO -> OperationsHistoryPanel(
                        db,
                        hostBusy = hostOrExecBusy,
                        hostExecute = host.execute,
                    )
                    InstallItem.AJUDA -> OnboardingPanel(
                        db,
                        onNavigate = onboardingNavigate,
                        onOpenBarbearia = onOpenBarbearia,
                        onFinish = onboardingFinish,
                    )
                }
            }
        }
    }
}
