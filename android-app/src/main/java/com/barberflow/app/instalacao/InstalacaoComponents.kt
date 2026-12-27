package com.barberflow.app.instalacao

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material.icons.outlined.QuestionMark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.diagnostics.DiagnosticReport
import com.barberflow.app.diagnostics.DiagnosticSafetySnapshot
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

private val INSTALACAO_LOCALE: Locale = Locale.forLanguageTag("pt-BR")

/** Leitura local do diagnóstico (outbox + bateria) feita fora da thread principal. */
internal data class InstallationHealth(
    val outbox: DiagnosticOutboxCounts? = null,
    val batteryRestricted: Boolean? = null,
    val failed: Boolean = false,
    val dismissedConfirmations: Int = 0,
)

/**
 * Mesma fonte de [com.barberflow.app.HealthPanel]: captura o diagnóstico do banco e consulta
 * o [PowerManager] fora da thread principal, para que Instalação e Funcionamento nunca discordem.
 */
internal suspend fun readInstallationHealth(context: Context, db: AppDatabase): InstallationHealth =
    withContext(Dispatchers.IO) {
        val settings = MessagingSettings(context)
        val activation = ActivationRuntime.get(context).also { it.initialize() }
        val safety = DiagnosticSafetySnapshot(
            paused = settings.paused,
            operationalConsent = settings.operationalEnabled,
            testConsent = settings.testRepliesEnabled,
            listenerConnected = settings.listenerConnected,
            notificationPermission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
            licenseAllowed = activation.view().automationAllowed,
            androidApi = Build.VERSION.SDK_INT,
            appVersionCode = BuildConfig.VERSION_CODE,
        )
        val report = DiagnosticReport.capture(db, safety)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val unrestrictedBattery = powerManager?.isIgnoringBatteryOptimizations(context.packageName)
        InstallationHealth(
            outbox = report.outbox,
            batteryRestricted = unrestrictedBattery?.not(),
            failed = false,
            dismissedConfirmations = settings.dismissedConfirmationWarnings.size,
        )
    }

/**
 * Lê as etapas ainda pendentes da configuração (ativação, robô e bateria) fora da thread principal,
 * usando exatamente as mesmas fontes da Instalação para as telas nunca discordarem.
 */
internal suspend fun readEtapasPendentes(context: Context): List<EtapaInstalacao> =
    withContext(Dispatchers.IO) {
        val settings = MessagingSettings(context)
        val activation = ActivationRuntime.get(context).also { it.initialize() }
        val licensed = activation.view().automationAllowed
        val notificationPermission = NotificationManagerCompat.getEnabledListenerPackages(context)
            .contains(context.packageName)
        val roboPronto = settings.operationalEnabled &&
            notificationPermission &&
            settings.listenerConnected &&
            isWhatsAppBusinessInstalled(context)
        val bateriaLivre = try {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            null
        }
        etapasPendentes(
            licensed = licensed,
            roboPronto = roboPronto,
            bateriaLivre = bateriaLivre,
            androidSuportado = isAndroidSupportedForRobot(),
        )
    }

/**
 * Acompanha as etapas pendentes enquanto uma das 3 telas da configuração está aberta,
 * relendo ao voltar das Configurações do Android e a cada 1,5 s.
 * Começa em `null` (carregando) até a primeira leitura terminar, evitando trocar o rótulo do botão final na tela.
 */
@Composable
internal fun rememberEtapasPendentes(): List<EtapaInstalacao>? {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var pendentes by remember { mutableStateOf<List<EtapaInstalacao>?>(null) }
    LaunchedEffect(context, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                pendentes = try {
                    readEtapasPendentes(context)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                delay(1_500L)
            }
        }
    }
    return pendentes
}

@Composable
internal fun InstalacaoSectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title.uppercase(INSTALACAO_LOCALE),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(top = 12.dp)
            .semantics { heading() },
    )
}

/** Cartão branco do desenho 07: fundo #FFFFFF, borda 1dp `outlineVariant` (#EDE4E7), cantos 16dp, sem sombra. */
@Composable
internal fun InstalacaoCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

/**
 * Cartão-resumo do topo da Instalação: mostra o motivo do alerta e, quando há destino
 * ([InstallSummary.actionDestination]), o toque leva direto à tela que resolve.
 */
@Composable
internal fun InstalacaoSummaryCard(
    summary: InstallSummary,
    onAction: (Destination) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val containerColor = when (summary.status) {
        InstallStatus.OK -> MaterialTheme.colorScheme.tertiaryContainer
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.primaryContainer
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.surface
    }
    val borderColor = when (summary.status) {
        InstallStatus.OK -> BarberColors.Ok.copy(alpha = 0.25f)
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.outlineVariant
    }
    val badgeColor = when (summary.status) {
        InstallStatus.OK -> BarberColors.Ok
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.primary
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.surfaceVariant
    }
    val icon = when (summary.status) {
        InstallStatus.OK -> Icons.Rounded.Check
        InstallStatus.ATTENTION -> Icons.Outlined.PriorityHigh
        InstallStatus.CHECKING -> Icons.Outlined.QuestionMark
    }
    val iconTint = when (summary.status) {
        InstallStatus.OK -> MaterialTheme.colorScheme.onTertiary
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.onPrimary
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val titleColor = when (summary.status) {
        InstallStatus.OK -> MaterialTheme.colorScheme.onTertiaryContainer
        InstallStatus.ATTENTION -> MaterialTheme.colorScheme.onPrimaryContainer
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.onSurface
    }
    val detailColor = when (summary.status) {
        InstallStatus.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
        InstallStatus.OK, InstallStatus.ATTENTION -> MaterialTheme.colorScheme.onSurface
    }
    val actionDestination = summary.actionDestination

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .let { base ->
                    if (actionDestination != null) {
                        base.clickable(enabled = enabled, role = Role.Button) { onAction(actionDestination) }
                    } else {
                        base
                    }
                }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(badgeColor),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = iconTint,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = summary.title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = titleColor,
                )
                Text(
                    text = summary.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = detailColor,
                )
            }
            if (actionDestination != null) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = titleColor,
                )
            }
        }
    }
}

/** Divisória interna alinhada com o texto das linhas (16dp margem + 24dp ícone + 12dp espaço). */
@Composable
internal fun InstalacaoDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(start = 52.dp, end = 16.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.surfaceVariant,
    )
}

/** Linha do checklist "Para o robô funcionar": ícone circular de status + título + detalhe + seta opcional. */
@Composable
internal fun ChecklistItemRow(
    item: ChecklistItem,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val circleColor = when (item.state) {
        CheckState.OK -> BarberColors.Ok
        CheckState.PENDING -> MaterialTheme.colorScheme.primary
        CheckState.CHECKING -> MaterialTheme.colorScheme.surfaceVariant
    }
    val icon = when (item.state) {
        CheckState.OK -> Icons.Rounded.Check
        CheckState.PENDING -> Icons.Outlined.PriorityHigh
        CheckState.CHECKING -> Icons.Outlined.QuestionMark
    }
    val iconTint = when (item.state) {
        CheckState.OK -> MaterialTheme.colorScheme.onTertiary
        CheckState.PENDING -> MaterialTheme.colorScheme.onPrimary
        CheckState.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val titleWeight = if (item.state == CheckState.PENDING) FontWeight.Bold else FontWeight.Medium
    val accessibilityState = when (item.state) {
        CheckState.OK -> "Concluído"
        CheckState.PENDING -> "Pendente"
        CheckState.CHECKING -> "Conferindo"
    }

    val rowModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 56.dp)
        .let { base ->
            if (onClick != null) base.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else base
        }
        .semantics { stateDescription = accessibilityState }
        .padding(horizontal = 16.dp, vertical = 12.dp)

    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(circleColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = iconTint,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = titleWeight,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onClick != null) {
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Linha "Robô ligado" com Switch.
 * Quando ligar está bloqueado, o Switch fica desabilitado e tocar na linha leva ao item que resolve.
 * Quando `!paused` mas outro sinal caiu (`canForcePause`), oferece botão explícito para pausar.
 */
@Composable
internal fun RobotToggleRow(
    state: RobotSwitchState,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onFix: (Destination) -> Unit,
    onForcePause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fixDestination = state.fixDestination
    val toggleEnabled = !busy && state.switchEnabled
    val lockedWithFix = !state.switchEnabled && fixDestination != null
    val hasSeparateFix = state.switchEnabled && fixDestination != null
    val rowModifier = if (lockedWithFix) {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = state.checked,
                enabled = toggleEnabled,
                role = Role.Switch,
                onValueChange = onToggle,
            )
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Em tela estreita com letra 2x a chave desce em vez de partir "desconectado" no meio.
        AoLadoOuEmbaixo(
            principal = {
                val labelSectionModifier = if (!state.switchEnabled && fixDestination != null) {
                    Modifier
                        .heightIn(min = 48.dp)
                        .clickable(enabled = !busy, role = Role.Button) { onFix(fixDestination) }
                } else {
                    Modifier
                }
                Row(
                    modifier = labelSectionModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PowerSettingsNew,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (state.checked) BarberColors.Ok else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                    ) {
                        Text(
                            text = "Robô ligado",
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (!hasSeparateFix) {
                            Text(
                                text = state.subtitle,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                color = if (fixDestination != null) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            },
            lateral = {
                val switchBoxModifier = if (lockedWithFix) {
                    Modifier
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = state.checked,
                            enabled = false,
                            role = Role.Switch,
                            onValueChange = {},
                        )
                        .semantics { contentDescription = "Robô ligado" }
                } else {
                    Modifier
                }
                Box(
                    modifier = switchBoxModifier,
                    contentAlignment = Alignment.Center,
                ) {
                    Switch(
                        checked = state.checked,
                        onCheckedChange = null,
                        enabled = toggleEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedBorderColor = MaterialTheme.colorScheme.primary,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                            uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                        ),
                    )
                }
            },
            modifier = rowModifier.padding(
                start = 16.dp,
                end = 16.dp,
                top = 10.dp,
                bottom = if (hasSeparateFix) 0.dp else 10.dp,
            ),
            vao = 12.dp,
            recuoEmbaixo = 36.dp,
        )
        if (state.switchEnabled && fixDestination != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(enabled = !busy, role = Role.Button) { onFix(fixDestination) }
                    .padding(start = 52.dp, end = 16.dp, bottom = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = state.subtitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        if (state.canForcePause) {
            TextButton(
                onClick = onForcePause,
                enabled = !busy,
                modifier = Modifier
                    .padding(start = 40.dp, end = 16.dp, bottom = 4.dp)
                    .heightIn(min = 48.dp),
            ) {
                Text("Pausar robô agora")
            }
        }
    }
}

/** Linha padrão de item da Instalação: ícone Outlined, título, subtítulo curto, rótulo opcional e seta. */
@Composable
internal fun InstalacaoActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingLabel: String? = null,
    trailingColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        // Se o rótulo lateral não deixar espaço para a maior palavra do título, ele desce; se a palavra ainda não couber
        // na largura toda (ex.: "Funcionamento" em 320 dp com letra 2x), reduz só o necessário para não partir.
        BoxWithConstraints(Modifier.weight(1f)) {
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val baseStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp)
            val availablePx = constraints.maxWidth
            val titleStyle = remember(title, baseStyle, availablePx, density, measurer) {
                estiloSemPartirPalavra(title, baseStyle, availablePx, measurer)
            }
            AoLadoOuEmbaixo(
                principal = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = title,
                            style = titleStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                lateral = {
                    if (!trailingLabel.isNullOrBlank()) {
                        Text(
                            text = trailingLabel,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = trailingColor,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                vao = 8.dp,
                vaoEmbaixo = 2.dp,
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
