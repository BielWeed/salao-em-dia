package com.barberflow.app.instalacao

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.HealthPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.screens.Execute
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * Tela Funcionamento no visual aprovado da Bateria:
 * 1) Cartão "Como está o robô" em linguagem simples, lendo as mesmas fontes da Instalação e do HealthPanel;
 * 2) Cartão "Último aviso do robô" com o último diagnóstico registrado em linguagem simples;
 * 3) Cartão "Horário da agenda" com escolha por lista de rádio (sem digitar fuso técnico);
 * 4) Cartão recolhido "Ferramentas de suporte" com diagnóstico completo.
 */
@Composable
internal fun FuncionamentoPanel(
    db: AppDatabase,
    zone: ZoneId,
    busy: Boolean,
    execute: Execute,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val settings = remember(context) { MessagingSettings(context) }

    val robot by rememberRobotStatus(db)
    var health by remember(db) { mutableStateOf(InstallationHealth()) }
    var lastDiagnostic by remember(settings) { mutableStateOf(settings.lastDiagnostic) }

    LaunchedEffect(db, owner, settings) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                health = try {
                    readInstallationHealth(context, db)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    InstallationHealth(outbox = null, batteryRestricted = null, failed = true)
                }
                lastDiagnostic = try {
                    withContext(Dispatchers.IO) { settings.lastDiagnostic }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    lastDiagnostic
                }
                delay(3_000L)
            }
        }
    }

    val statusLines = remember(robot, health, zone) {
        buildFuncionamentoStatusLines(
            robot = robot,
            outbox = health.outbox,
            batteryRestricted = health.batteryRestricted,
            diagnosticFailed = health.failed,
            zone = zone,
        )
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Como está o robô",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Column(modifier = Modifier.fillMaxWidth()) {
                statusLines.forEachIndexed { index, line ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    }
                    StatusLineRow(line = line)
                }
            }
        }
    }

    val diagnosticText = remember(lastDiagnostic) {
        friendlyRobotDiagnostic(lastDiagnostic)
    }
    val hasDiagnosticWarning = remember(lastDiagnostic) {
        val clean = lastDiagnostic.trim()
        clean.isNotEmpty() && clean != "Nenhum evento"
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Último aviso do robô",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = diagnosticText,
                style = MaterialTheme.typography.bodyMedium,
                color = if (hasDiagnosticWarning) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }

    val timezoneOptions = remember(zone.id) { timezoneOptionsFor(zone.id) }
    var selectedZoneId by rememberSaveable(zone.id) { mutableStateOf(zone.id) }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Horário da agenda",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "Atual: ${timezoneLabel(zone.id)}",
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
                timezoneOptions.forEach { option ->
                    TimezoneOptionCard(
                        option = option,
                        selected = selectedZoneId == option.id,
                        enabled = !busy,
                        onSelect = { selectedZoneId = option.id },
                    )
                }
            }

            GuiaPrimaryStepButton(
                label = "Salvar horário",
                enabled = !busy,
                onClick = {
                    execute {
                        val validZone = ZoneId.of(selectedZoneId.trim())
                        val dao = db.dao()
                        dao.saveSettings((dao.settingsValue() ?: BotSettingsEntity()).copy(timezone = validZone.id))
                        "Fuso horário salvo. Instantes dos agendamentos foram preservados."
                    }
                },
            )
        }
    }

    var supportToolsOpen by rememberSaveable { mutableStateOf(false) }

    InstalacaoCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(role = Role.Button) { supportToolsOpen = !supportToolsOpen }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Ferramentas de suporte",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Diagnóstico técnico do aparelho",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (supportToolsOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (supportToolsOpen) "Recolher" else "Expandir",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (supportToolsOpen) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    HealthPanel(db)
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
}

/**
 * Traduz textos técnicos conhecidos de [MessagingSettings.lastDiagnostic] para linguagem simples.
 * Mensagens não mapeadas são devolvidas como estão.
 */
fun friendlyRobotDiagnostic(raw: String): String = when (raw.trim()) {
    "Notificação sem metadados seguros; nenhum agendamento processado." ->
        "Chegou uma mensagem que o robô não conseguiu identificar com segurança, então ele não respondeu."
    "Nenhum evento", "" ->
        "Nenhum aviso até agora."
    else -> raw
}

@Composable
private fun StatusLineRow(line: FuncionamentoStatusLine) {
    val dotColor = when (line.tone) {
        FuncionamentoStatusTone.OK -> BarberColors.Ok
        FuncionamentoStatusTone.ATTENTION -> MaterialTheme.colorScheme.primary
        FuncionamentoStatusTone.ERROR -> MaterialTheme.colorScheme.error
        FuncionamentoStatusTone.CHECKING -> GuiaFutureCircleBorder
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = line.text,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (line.tone == FuncionamentoStatusTone.ERROR) FontWeight.Medium else FontWeight.Normal,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TimezoneOptionCard(
    option: TimezoneOption,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    val backgroundColor = if (selected) MaterialTheme.colorScheme.surface else GuiaCardFutureBackground

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onSelect,
            ),
        shape = RoundedCornerShape(12.dp),
        color = backgroundColor,
        border = BorderStroke(borderWidth, borderColor),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = MaterialTheme.colorScheme.primary,
                    unselectedColor = GuiaFutureCircleBorder,
                ),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
