package com.barberflow.app.screens

import com.barberflow.app.messaging.setPausedByOwner
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.KeepAlive
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.BuildConfig
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.OperationalConversationsPanel
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.SettingsPanel
import com.barberflow.app.safeDatabaseFlow
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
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
import com.barberflow.app.instalacao.MotivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.RobotToggleRow
import com.barberflow.app.instalacao.buildChecklistItems
import com.barberflow.app.instalacao.etapasPendentes
import com.barberflow.app.instalacao.evaluateRobotSwitch
import com.barberflow.app.instalacao.formatConversationCounts
import com.barberflow.app.instalacao.funcionamentoStatusLabel
import com.barberflow.app.instalacao.motivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.podeLigarRobo
import com.barberflow.app.instalacao.readInstallationHealth
import com.barberflow.app.instalacao.rotuloBotao
import com.barberflow.app.instalacao.shouldShowSummaryCard
import com.barberflow.app.instalacao.startSettingsActivitySafely
import com.barberflow.app.instalacao.summarizeConversations
import com.barberflow.app.instalacao.summarizeInstallation
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import com.barberflow.app.messaging.isWhatsAppBusinessInstalled
import com.barberflow.app.messaging.readRobotStatus
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.update.UpdatePanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val PRIVACY_POLICY_URL = "https://bielweed.github.io/privacidade/"
private const val PRIVACY_POLICY_FALLBACK_MESSAGE = "Abra no navegador: bielweed.github.io/privacidade"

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

    val polledRobot by rememberRobotStatus(db)
    var toggledRobot by remember(db) { mutableStateOf<RobotStatus?>(null) }
    LaunchedEffect(polledRobot) {
        if (polledRobot != null) toggledRobot = null
    }
    val robot = toggledRobot ?: polledRobot

    var sessionsFailed by remember(db) { mutableStateOf(false) }
    val sessions by remember(db) {
        safeDatabaseFlow({ db.dao().conversations() }) { sessionsFailed = true }
    }.collectAsState(emptyList())
    var health by remember(db) { mutableStateOf(InstallationHealth()) }
    var healthRefresh by remember { mutableIntStateOf(0) }
    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(db, owner, healthRefresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = System.currentTimeMillis()
                health = try {
                    readInstallationHealth(context, db)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    InstallationHealth(outbox = null, batteryRestricted = null, failed = true)
                }
                delay(3_000L)
            }
        }
    }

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
                roboPronto = robot.androidSupported &&
                    robot.operationalConsent &&
                    robot.notificationPermission &&
                    robot.listenerConnected &&
                    robot.whatsappBusinessInstalled,
                bateriaLivre = health.batteryRestricted?.not(),
            )
        }
    }
    val switchState = remember(robot) { evaluateRobotSwitch(robot) }
    val conversationCounts = remember(data.messagingBindings, sessions, nowEpochMs) {
        summarizeConversations(data.messagingBindings, sessions, nowEpochMs)
    }
    val conversationSubtitle = remember(conversationCounts, sessionsFailed) {
        if (sessionsFailed) "Não foi possível conferir as conversas"
        else formatConversationCounts(conversationCounts)
    }
    val funcionamentoStatusColor = when (summary.status) {
        InstallStatus.OK -> BarberColors.OkText
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.onPrimaryContainer
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    // Mesma escrita que OperationalConversationsPanel usa em Dispatchers.IO (via host.execute).
    // Nunca altera operationalEnabled (aceite no passo a passo ou Conversas) nem bot_settings.paused.
    val toggleRobot: (Boolean) -> Unit = { turnOn ->
        host.execute {
            val settings = MessagingSettings(context)
            var notice: String? = null
            val feedback = if (!turnOn) {
                settings.setPausedByOwner(context, true)
                "Automação pausada."
            } else {
                val activation = ActivationRuntime.get(context).also { it.initialize() }
                val permission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
                val licencaAtiva = activation.view().automationAllowed
                val whatsappBusinessInstalado = isWhatsAppBusinessInstalled(context)
                val androidSuportado = isAndroidSupportedForRobot()
                val motivo = motivoNaoPodeLigarRobo(
                    termoAceito = settings.operationalEnabled,
                    notificacoesLiberadas = permission,
                    licencaAtiva = licencaAtiva,
                    whatsappBusinessInstalado = whatsappBusinessInstalado,
                    androidSuportado = androidSuportado,
                )
                if (!podeLigarRobo(settings.operationalEnabled, permission, licencaAtiva, whatsappBusinessInstalado, androidSuportado)) {
                    notice = when (motivo) {
                        MotivoNaoPodeLigarRobo.ANDROID_NAO_SUPORTADO -> UNSUPPORTED_ANDROID_ROBOT_MESSAGE
                        MotivoNaoPodeLigarRobo.FALTA_ATIVACAO -> "Ative o aparelho primeiro."
                        MotivoNaoPodeLigarRobo.FALTA_WHATSAPP_BUSINESS ->
                            "Instale o WhatsApp Business para o robô responder."
                        MotivoNaoPodeLigarRobo.FALTA_PASSO_A_PASSO, null ->
                            "Termine o passo a passo “Ligar o robô” aqui na Instalação."
                    }
                    ""
                } else if (!settings.listenerConnected) {
                    settings.setPausedByOwner(context, false)
                    RobotWatchdog.ensureArmed(context)
                    KeepAlive.start(context)
                    notice = "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”."
                    ""
                } else {
                    settings.setPausedByOwner(context, false)
                    RobotWatchdog.ensureArmed(context)
                    KeepAlive.start(context)
                    "Robô ligado."
                }
            }
            val refreshed = try {
                readRobotStatus(context, db)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            withContext(Dispatchers.Main) {
                toggledRobot = refreshed
                healthRefresh++
            }
            notice?.let { throw FeedbackNotice(it) }
            feedback
        }
    }

    Column(Modifier.fillMaxSize()) {
        SubHeader("Instalação", onBack) {
            OutlinedButton(
                onClick = { onOpen(InstallItem.AJUDA) },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GuiaPrimaryStepButton(
                        label = rotuloBotao(pendentes),
                        onClick = {
                            when (pendentes.first()) {
                                EtapaInstalacao.ATIVACAO -> onOpen(InstallItem.ATIVACAO)
                                EtapaInstalacao.ROBO -> host.navigate(Destination.RoboGuia)
                                EtapaInstalacao.BATERIA -> host.navigate(Destination.Bateria)
                            }
                        },
                    )
                    Text(
                        text = "3 passos simples: ativar, ligar o robô e liberar a bateria.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (shouldShowSummaryCard(summary)) {
                InstalacaoSummaryCard(
                    summary = summary,
                    onAction = host.navigate,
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
                        onClick = { host.navigate(item.target) },
                    )
                }
                Spacer(Modifier.height(4.dp))
            }

            InstalacaoSectionHeader("Robô do WhatsApp")
            InstalacaoCard {
                RobotToggleRow(
                    state = switchState,
                    busy = host.busy,
                    onToggle = toggleRobot,
                    onFix = host.navigate,
                    onForcePause = { toggleRobot(false) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.Forum,
                    title = InstallItem.CONVERSAS.label,
                    subtitle = conversationSubtitle,
                    onClick = { onOpen(InstallItem.CONVERSAS) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.Edit,
                    title = InstallItem.MENSAGENS.label,
                    subtitle = "Estilo, tempo de resposta e métricas",
                    onClick = { onOpen(InstallItem.MENSAGENS) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.History,
                    title = InstallItem.HISTORICO.label,
                    subtitle = "Lembretes locais e registro da agenda",
                    onClick = { onOpen(InstallItem.HISTORICO) },
                )
            }

            InstalacaoSectionHeader("Este aparelho")
            InstalacaoCard {
                InstalacaoActionRow(
                    icon = Icons.Outlined.HealthAndSafety,
                    title = InstallItem.FUNCIONAMENTO.label,
                    subtitle = "Diagnóstico e fuso horário",
                    trailingLabel = funcionamentoStatusLabel(summary),
                    trailingColor = funcionamentoStatusColor,
                    onClick = { onOpen(InstallItem.FUNCIONAMENTO) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.Archive,
                    title = InstallItem.COPIA.label,
                    subtitle = "Exportar, restaurar ou apagar dados locais",
                    onClick = { onOpen(InstallItem.COPIA) },
                )
                InstalacaoDivider()
                InstalacaoActionRow(
                    icon = Icons.Outlined.SystemUpdate,
                    title = InstallItem.ATUALIZACOES.label,
                    subtitle = "Versão ${BuildConfig.VERSION_NAME} instalada",
                    onClick = { onOpen(InstallItem.ATUALIZACOES) },
                )
            }

            TextButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL))
                    if (!startSettingsActivitySafely(context, intent)) {
                        Toast.makeText(context, PRIVACY_POLICY_FALLBACK_MESSAGE, Toast.LENGTH_SHORT).show()
                    }
                },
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
) {
    val effectiveBackBlocked = backBlocked || (item == InstallItem.COPIA && host.busy)
    val safeOnBack: () -> Unit = { if (!effectiveBackBlocked) onBack() }
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val onHeaderBack: () -> Unit = {
        if (!effectiveBackBlocked) {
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
                    )
                    InstallItem.CONVERSAS -> OperationalConversationsPanel(
                        db = db,
                        onOpenRobotGuide = { host.navigate(Destination.RoboGuia) },
                        onOpenActivation = { host.navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)) },
                    )
                    InstallItem.MENSAGENS -> SettingsPanel(db, onBack = safeOnBack)
                    InstallItem.FUNCIONAMENTO -> FuncionamentoPanel(db, data.zone, host.busy, host.execute)
                    InstallItem.ATUALIZACOES -> UpdatePanel()
                    InstallItem.COPIA -> CopiaPanel(host.busy, copia)
                    InstallItem.HISTORICO -> OperationsHistoryPanel(db)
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
