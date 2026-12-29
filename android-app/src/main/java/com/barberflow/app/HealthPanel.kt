package com.barberflow.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.withContextExactVm
import com.barberflow.app.diagnostics.*
import com.barberflow.app.instalacao.formatRobotDiagnosticTime
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.instalacao.startSettingsActivitySafely
import com.barberflow.app.messaging.DismissedConfirmationWarning
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotDiary
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.operationalExecute
import com.barberflow.app.ui.rememberFilePickerGuard
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.tryAcquireTapWindow
import com.barberflow.app.ui.updateScreenAfterSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal suspend fun <T> acknowledgeUncertainAndWarnings(
    db: AppDatabase,
    clearAndRead: () -> Pair<Int, T>,
): Pair<Pair<Int, Int>, T> = DataMaintenanceLock.withProcessingIfIdle {
    val ack = db.dao().acknowledgeUncertainOutbox()
    val (cleared, after) = clearAndRead()
    (ack to cleared) to after
} ?: throw FeedbackNotice(
    "Não foi possível marcar como conferido agora. Tente novamente.",
)

internal suspend fun captureSnapshotAfterAcknowledge(
    capture: suspend () -> DiagnosticSnapshot,
): DiagnosticSnapshot? = try {
    capture()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

internal suspend fun writeDiagnosticJsonToUri(
    captureReport: suspend () -> DiagnosticSnapshot,
    openOutput: () -> OutputStream?,
    deleteDestination: () -> Boolean = { false },
): DiagnosticSnapshot = finishDespiteRotation {
    val report = captureReport()
    val payload = report.toJson().toByteArray(Charsets.UTF_8)
    withContextExactVm(Dispatchers.IO) {
        // Payload já materializado em RAM antes de abrir "wt"; se write, flush ou close falhar
        // após a abertura, remove o destino já truncado/vazio sem mascarar a falha original.
        var opened = false
        try {
            val stream = openOutput() ?: error("Destination unavailable")
            opened = true
            stream.use { output ->
                output.write(payload)
                output.flush()
            }
            opened = false
        } catch (error: OutOfMemoryError) {
            if (opened) runCatching { deleteDestination() }
            throw error
        } catch (error: Exception) {
            if (opened) runCatching { deleteDestination() }
            throw error
        }
    }
    report
}

internal fun shouldRefreshAfterHostBusy(previousBusy: Boolean?, currentBusy: Boolean): Boolean =
    previousBusy == true && !currentBusy

internal const val HEALTH_FEEDBACK_ERROR_TAG = "health_feedback_error"

@Composable
internal fun HealthPanelFeedback(
    feedback: String,
    feedbackIsError: Boolean,
) {
    if (feedback.isBlank()) return
    if (feedbackIsError) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { testTag = HEALTH_FEEDBACK_ERROR_TAG },
        ) {
            Text(
                text = feedback,
                style = LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onErrorContainer),
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
    } else {
        Text(
            text = feedback,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
            },
        )
    }
}

@Composable
fun HealthPanel(
    db: AppDatabase,
    zone: ZoneId = ZoneId.of("America/Sao_Paulo"),
    externalRefreshKey: Int = 0,
    onAcknowledged: () -> Unit = {},
    hostBusy: Boolean = false,
    hostExecute: ((suspend () -> String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<DiagnosticSnapshot?>(null) }
    var dismissedWarnings by remember { mutableStateOf<List<DismissedConfirmationWarning>>(emptyList()) }
    var diagnosticNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var loading by remember { mutableStateOf(false) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var feedbackIsError by rememberSaveable { mutableStateOf(false) }
    fun clearFeedback() {
        feedback = ""
        feedbackIsError = false
    }
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    var lastRefreshedRefresh by rememberSaveable { mutableStateOf<Int?>(null) }
    var lastRefreshedExternalKey by rememberSaveable { mutableStateOf<Int?>(null) }
    var lastRefreshedZoneId by rememberSaveable { mutableStateOf<String?>(null) }
    var unrestrictedBattery by remember { mutableStateOf<Boolean?>(null) }
    var diaryLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var previousHostBusy by remember { mutableStateOf<Boolean?>(null) }
    var hostBusyReloadKey by remember { mutableIntStateOf(0) }
    val batteryTapGuard = remember { AtomicLong(-1L) }
    val panelMounted = remember { AtomicBoolean(true) }
    DisposableEffect(panelMounted) {
        panelMounted.set(true)
        onDispose { panelMounted.set(false) }
    }
    val acknowledgeInFlight = remember { AtomicBoolean(false) }
    val acknowledgeRunner = hostExecute ?: remember(scope) {
        operationalExecute(
            scope = scope,
            onBusyChange = { loading = it },
            onFeedback = { _, _ -> },
            inFlight = acknowledgeInFlight,
        )
    }
    suspend fun capture(targetContext: Context = appContext): DiagnosticSnapshot = withContext(Dispatchers.IO) {
        val settings = MessagingSettings(targetContext)
        val activation = ActivationRuntime.get(targetContext).also { it.initialize() }
        DiagnosticReport.capture(db, DiagnosticSafetySnapshot(settings.paused, settings.operationalEnabled,
            settings.testRepliesEnabled, settings.listenerConnected,
            NotificationManagerCompat.getEnabledListenerPackages(targetContext).contains(targetContext.packageName),
            activation.view().automationAllowed, Build.VERSION.SDK_INT, BuildConfig.VERSION_CODE))
    }
    LaunchedEffect(hostBusy) {
        if (shouldRefreshAfterHostBusy(previousHostBusy, hostBusy)) {
            hostBusyReloadKey++
        }
        previousHostBusy = hostBusy
    }
    LaunchedEffect(db, appContext, refresh, externalRefreshKey, zone, hostBusyReloadKey, storeZoneLoaded) {
        if (!storeZoneLoaded) {
            diaryLines = emptyList()
            return@LaunchedEffect
        }
        val currentZoneId = zone.id
        val isNewTrigger = lastRefreshedRefresh != refresh ||
            lastRefreshedExternalKey != externalRefreshKey ||
            lastRefreshedZoneId != currentZoneId
        loading = true
        try {
            snapshot = capture(appContext)
            dismissedWarnings = withContext(Dispatchers.IO) {
                MessagingSettings(appContext).dismissedConfirmationWarnings
            }
            diagnosticNowMs = System.currentTimeMillis()
            unrestrictedBattery = readIgnoringBatteryOptimizations(appContext)
            diaryLines = withContext(Dispatchers.IO) {
                RobotDiary(appContext).report(RobotWatchState(appContext), zone = zone)
            }
            // Preserva avisos/erros salvos na rotação; só atualiza o feedback quando houver novo gatilho real.
            if (isNewTrigger) {
                feedback = "Estado atualizado localmente."
                feedbackIsError = false
                lastRefreshedRefresh = refresh
                lastRefreshedExternalKey = externalRefreshKey
                lastRefreshedZoneId = currentZoneId
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            snapshot = null
            feedback = "Não foi possível consultar o diagnóstico. Tente atualizar."
            feedbackIsError = true
        }
        finally { loading = false }
    }
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val loadingNow by rememberUpdatedState(loading)
    val hostBusyNow by rememberUpdatedState(hostBusy)
    val busyEffective = loading || hostBusy || executionState?.busy == true
    fun isBusyNow(): Boolean =
        loadingNow ||
            hostBusyNow ||
            acknowledgeInFlight.get() ||
            currentExecutionState?.busy == true ||
            currentExecutionState?.inFlight?.get() == true
    val filePickerGuard = rememberFilePickerGuard()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        try {
            if (uri != null && !isBusyNow()) {
                clearFeedback()
                acknowledgeRunner {
                    runInsideOverlay(
                        onError = { message ->
                            feedback = message
                            feedbackIsError = true
                        },
                        isActive = panelMounted::get,
                    ) {
                        val report = try {
                            writeDiagnosticJsonToUri(
                                captureReport = { capture(appContext) },
                                openOutput = { appContext.contentResolver.openOutputStream(uri, "wt") },
                                deleteDestination = {
                                    DocumentsContract.deleteDocument(appContext.contentResolver, uri)
                                },
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            throw FeedbackNotice("Arquivo não concluído. Escolha outro destino e tente novamente.")
                        }
                        val savedMessage = "Diagnóstico salvo no destino escolhido. Nenhum arquivo foi enviado ao suporte."
                        if (
                            updateScreenAfterSave(isActive = panelMounted::get) {
                                snapshot = report
                                feedback = savedMessage
                                feedbackIsError = false
                            }
                        ) {
                            ""
                        } else {
                            savedMessage
                        }
                    }
                }
            } else if (uri != null) {
                feedback = "Aguarde a ação atual terminar e salve o diagnóstico novamente."
                feedbackIsError = true
            }
        } finally {
            filePickerGuard.release()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Saúde do sistema",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
        )
        Text("Consulta local, sem enviar informações para fora deste aparelho. Atualize após alterar permissões ou voltar do WhatsApp.")
        if (loading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = "Carregando diagnóstico…"
                    },
            )
        }
        HealthPanelFeedback(feedback = feedback, feedbackIsError = feedbackIsError)
        if (snapshot == null && !storeZoneLoaded) {
            Text(
                text = "Conferindo…",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        snapshot?.let { report ->
            val state = report.safety
            Text("Automação: ${if (state.paused) "pausada" else "ativada"}")
            Text("Consentimento operacional: ${if (state.operationalConsent) "registrado" else "não concedido"}; teste técnico: ${if (state.testConsent) "autorizado" else "desativado"}")
            Text("Notificações: ${if (state.notificationPermission) "permissão concedida" else "permissão pendente"}; serviço ${if (state.listenerConnected) "conectado" else "desconectado"}")
            Text("Licença: ${if (state.licenseAllowed) "válida para automação" else "automação não liberada pelos dados salvos no aparelho"}")
            Text("Bateria: ${when (unrestrictedBattery) { true -> "sem otimização para o aplicativo"; false -> "otimização ativa; teste a operação em segundo plano"; null -> "estado não consultado" }}")
            Text(formatOutboxCountsLine(report.outbox))
            if (!storeZoneLoaded) {
                Text(
                    "Diário do robô",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    "Conferindo…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (diaryLines.isNotEmpty()) {
                Text(
                    "Diário do robô",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
                diaryLines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            if (report.outbox.uncertain > 0 || dismissedWarnings.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (report.outbox.uncertain > 0) {
                            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                val text = "Confira as conversas com resultado incerto. Elas não serão repetidas automaticamente."
                                val density = LocalDensity.current
                                val measurer = rememberTextMeasurer()
                                val baseStyle = MaterialTheme.typography.bodyMedium
                                val availablePx = constraints.maxWidth
                                val textStyle = remember(text, baseStyle, availablePx, density, measurer) {
                                    estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
                                }
                                Text(
                                    text = text,
                                    style = textStyle,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        dismissedWarnings.forEach { warning ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = warning.message,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                val warningTime = if (storeZoneLoaded) {
                                    formatRobotDiagnosticTime(
                                        nowEpochMs = diagnosticNowMs,
                                        atEpochMs = warning.recordedAt,
                                        zone = zone,
                                    )
                                } else {
                                    null
                                }
                                if (warningTime != null) {
                                    Text(
                                        text = warningTime,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            enabled = !busyEffective,
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                if (isBusyNow()) return@OutlinedButton
                                clearFeedback()
                                acknowledgeRunner {
                                    runInsideOverlay(
                                        onError = { message ->
                                            feedback = message
                                            feedbackIsError = true
                                        },
                                        isActive = panelMounted::get,
                                    ) {
                                        val (updated, clearedDismissed) = try {
                                            finishDespiteRotation {
                                                // Sob a mesma trava do envio: não marca como falha uma mensagem no meio
                                                // do adapter.send nem limpa avisos durante restauração, exclusão ou novo aviso.
                                                acknowledgeUncertainAndWarnings(db) {
                                                    MessagingSettings(appContext).clearDismissedConfirmationWarnings() to Unit
                                                }.first
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (notice: FeedbackNotice) {
                                            throw notice
                                        } catch (_: Exception) {
                                            throw FeedbackNotice("Não foi possível atualizar o aviso agora. Tente novamente.")
                                        }
                                        val successMessage = when {
                                            updated > 0 && clearedDismissed > 0 ->
                                                "Respostas incertas e avisos de confirmação marcados como conferidos. Nada foi reenviado."
                                            updated > 0 ->
                                                "Respostas incertas marcadas como conferidas. Nada foi reenviado."
                                            clearedDismissed > 0 ->
                                                "Avisos de confirmação marcados como conferidos. Nada foi reenviado."
                                            else ->
                                                "Nenhuma resposta incerta pendente."
                                        }
                                        if (
                                            updateScreenAfterSave(isActive = panelMounted::get) {
                                                dismissedWarnings = emptyList()
                                                onAcknowledged()
                                                feedback = successMessage
                                                feedbackIsError = false
                                            }
                                        ) {
                                            val nextSnapshot = captureSnapshotAfterAcknowledge { capture() }
                                            if (nextSnapshot != null) {
                                                updateScreenAfterSave(isActive = panelMounted::get) { snapshot = nextSnapshot }
                                            }
                                            ""
                                        } else {
                                            successMessage
                                        }
                                    }
                                }
                            },
                        ) {
                            Text("Já conferi")
                        }
                    }
                }
            }
            formatUnknownOutboxNotice(report.outbox.unknown)?.let { Text(it) }
            Text("Banco v${report.schemaVersion} • Android API ${state.androidApi} • versão ${state.appVersionCode}")
            if (state.androidApi < Build.VERSION_CODES.P) Text(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            Text("O Android aceitar o envio não garante entrega ao cliente. Após reiniciar o aparelho, pode ser preciso receber uma nova mensagem para responder.")
        }
        OutlinedButton(
            enabled = !busyEffective,
            onClick = { if (!isBusyNow()) refresh++ },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Atualizar diagnóstico") }
        OutlinedButton(
            enabled = !busyEffective,
            onClick = {
                if (!isBusyNow() && tryAcquireTapWindow(batteryTapGuard, SystemClock.elapsedRealtime())) {
                    if (openBatterySettingsFromHealth(context)) {
                        clearFeedback()
                    } else {
                        feedback = "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."
                        feedbackIsError = true
                    }
                }
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Conferir configurações de bateria") }
        Text("O arquivo de suporte contém versões, permissões e contagens. Não contém nomes, telefones, mensagens, identificadores ou chaves de acesso. Ele é diferente da exportação completa de dados, em Instalação › Cópia de segurança.")
        Button(
            enabled = !busyEffective,
            onClick = {
                if (!isBusyNow()) {
                    filePickerGuard.launch(
                        onFailure = {
                            feedback = "Não foi possível abrir os arquivos deste celular. Tente novamente."
                            feedbackIsError = true
                        },
                    ) {
                        export.launch("salao-em-dia-diagnostico.json")
                    }
                }
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Salvar diagnóstico sem dados pessoais") }
    }
}

internal suspend fun readIgnoringBatteryOptimizations(context: Context): Boolean? =
    withContext(Dispatchers.IO) {
        try {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        }
    }

internal fun openBatterySettingsFromHealth(
    context: Context,
    launcher: (Context, Intent) -> Unit = settingsActivityLauncher,
): Boolean {
    val intents = listOf(
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ),
    )
    return intents.any { startSettingsActivitySafely(context, it, launcher) }
}

private fun formatCountLabel(count: Long, singular: String, plural: String): String =
    "$count ${if (count == 1L) singular else plural}"

internal fun formatOutboxCountsLine(outbox: DiagnosticOutboxCounts): String =
    "Respostas: " +
        "${formatCountLabel(outbox.pending, "pendente", "pendentes")}, " +
        "${formatCountLabel(outbox.failed, "falha", "falhas")}, " +
        "${formatCountLabel(outbox.uncertain, "incerta", "incertas")}, " +
        "${formatCountLabel(outbox.sent, "marcada como enviada", "marcadas como enviadas")}, " +
        "${formatCountLabel(outbox.cancelled, "cancelada", "canceladas")}."

internal fun formatUnknownOutboxNotice(unknownCount: Long): String? = when {
    unknownCount <= 0L -> null
    unknownCount == 1L ->
        "Há 1 registro com estado não reconhecido; procure suporte com o diagnóstico."
    else ->
        "Há $unknownCount registros com estado não reconhecido; procure suporte com o diagnóstico."
}
