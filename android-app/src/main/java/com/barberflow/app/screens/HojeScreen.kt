package com.barberflow.app.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.today.DayProgress
import com.barberflow.app.today.UpcomingAppointmentCardModel
import com.barberflow.app.today.buildTodayPresentation
import com.barberflow.app.today.formatConversationAttention
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.TabHeader
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.update.UPDATE_BANNER_TITLE
import com.barberflow.app.update.rememberAvailableUpdate
import kotlinx.coroutines.delay

/** Trilha da barra de progresso e divisória interna sobre o cartão escuro (#2A1E26). */
private val DarkCardTrack = Color(0xFF4A3844)
private const val CLOCK_REFRESH_MS = 30_000L

/**
 * Tela Hoje no desenho aprovado (01 / 01b) com emenda de aviso de conversas esperando atenção.
 * Assinatura congelada. O status do robô vem de uma única fonte ([rememberRobotStatus]).
 */
@Composable
internal fun HojeScreen(db: AppDatabase, data: AppData, host: ScreenHost) {
    val robot by rememberRobotStatus(db)
    val availableUpdate by rememberAvailableUpdate()
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = System.currentTimeMillis()
                delay(CLOCK_REFRESH_MS)
            }
        }
    }

    val view = remember(
        data.appointments,
        data.services,
        data.clients,
        data.professionals,
        data.zone,
        nowEpochMs,
    ) {
        buildTodayPresentation(
            appointments = data.appointments,
            services = data.services,
            clients = data.clients,
            professionals = data.professionals,
            nowEpochMs = nowEpochMs,
            zone = data.zone,
        )
    }

    val openConversas = { host.navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)) }
    val openRoboGuia = { host.navigate(Destination.RoboGuia) }
    val openAtualizacoes = { host.navigate(Destination.InstalacaoItem(InstallItem.ATUALIZACOES)) }
    val attentionSummary = robot?.let { formatConversationAttention(0, it.pausedConversations) }
    val attentionCount = robot?.pausedConversations?.coerceAtLeast(0) ?: 0
    val listState = rememberLazyListState()

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "header") {
                TabHeader(
                    overline = view.dateHeader,
                    title = view.greeting,
                    onOpenInstalacao = host::openInstalacao,
                )
            }

            item(key = "robot-status") {
                RobotStatusBanner(
                    status = robot,
                    onOpenConversas = openConversas,
                    onOpenRoboGuia = openRoboGuia,
                )
            }

            if (availableUpdate != null) {
                item(key = "update-available") {
                    UpdateAvailableBanner(onClick = openAtualizacoes)
                }
            }

            if (attentionSummary != null && attentionCount > 0) {
                item(key = "conversations-attention") {
                    ConversationsAttentionCard(
                        count = attentionCount,
                        summary = attentionSummary,
                        onClick = openConversas,
                    )
                }
            }

            item(key = "summary") {
                Spacer(Modifier.height(8.dp))
                SummaryDarkCard(
                    totalAppointments = view.totalAppointments,
                    expectedRevenueLabel = view.expectedRevenueLabel,
                    progress = view.progress,
                )
            }

            item(key = "upcoming-header") {
                Spacer(Modifier.height(8.dp))
                UpcomingSectionHeader(
                    onOpenAgenda = { host.navigate(Destination.Tab(MainTab.AGENDA)) },
                )
            }

            if (view.upcoming.isEmpty()) {
                item(key = "empty") {
                    EmptyUpcomingCard(hasAppointmentsToday = view.totalAppointments > 0)
                }
            } else {
                items(items = view.upcoming, key = { it.appointmentId }) { appointment ->
                    UpcomingAppointmentCard(
                        item = appointment,
                        onClick = { host.onOpenAppointment(appointment.appointmentId) },
                    )
                }
            }
        }

        NovoAgendamentoFab(
            onClick = { host.navigate(Destination.NovoAgendamento()) },
            modifier = Modifier.align(Alignment.BottomEnd),
        )
    }
}

@Composable
private fun RobotStatusBanner(
    status: RobotStatus?,
    onOpenConversas: () -> Unit,
    onOpenRoboGuia: () -> Unit,
) {
    val missingOnlyWhatsAppBusiness = status != null &&
        !status.whatsappBusinessInstalled &&
        !status.paused &&
        status.operationalConsent &&
        status.notificationPermission &&
        status.listenerConnected &&
        status.licensed
    when {
        status == null -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Verificando o robô no WhatsApp…",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        status.isActive -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(BarberColors.Ok),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Robô respondendo no WhatsApp",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        missingOnlyWhatsAppBusiness -> {
            Surface(
                onClick = onOpenRoboGuia,
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Instale o WhatsApp Business para o robô responder",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Instalar",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        else -> {
            Surface(
                onClick = onOpenConversas,
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Robô desligado no WhatsApp",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Ligar",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateAvailableBanner(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = UPDATE_BANNER_TITLE,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun ConversationsAttentionCard(count: Int, summary: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Conversas esperando você",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun SummaryDarkCard(
    totalAppointments: Int,
    expectedRevenueLabel: String,
    progress: DayProgress,
) {
    val revenueStyle = if (expectedRevenueLabel.length >= 10) {
        MaterialTheme.typography.headlineSmall
    } else {
        MaterialTheme.typography.displayMedium
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = BarberColors.DarkCard,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(24.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                Column(Modifier.weight(0.95f)) {
                    Text(
                        text = "ATENDIMENTOS",
                        style = MaterialTheme.typography.labelSmall,
                        color = BarberColors.DarkCardLabel,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = totalAppointments.toString(),
                        style = MaterialTheme.typography.displayLarge,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Box(
                    Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(DarkCardTrack),
                )
                Column(
                    modifier = Modifier
                        .weight(1.15f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "PREVISTO NO DIA",
                        style = MaterialTheme.typography.labelSmall,
                        color = BarberColors.DarkCardLabel,
                    )
                    Text(
                        text = expectedRevenueLabel,
                        style = revenueStyle,
                        color = Color.White,
                        maxLines = 2,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }
            Spacer(Modifier.height(22.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(DarkCardTrack),
            ) {
                if (progress.fraction > 0f) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress.fraction)
                            .clip(CircleShape)
                            .background(BarberColors.DarkCardBar),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = progress.label,
                style = MaterialTheme.typography.bodySmall,
                color = BarberColors.DarkCardLabel,
            )
        }
    }
}

@Composable
private fun UpcomingSectionHeader(onOpenAgenda: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Próximos",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.semantics { heading() },
        )
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .widthIn(min = 48.dp)
                .clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Button, onClick = onOpenAgenda)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Ver agenda",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun UpcomingAppointmentCard(item: UpcomingAppointmentCardModel, onClick: () -> Unit) {
    val borderColor = if (item.isNext) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.widthIn(min = 52.dp)) {
                Text(
                    text = item.timeLabel,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                )
                if (item.durationLabel.isNotEmpty()) {
                    Text(
                        text = item.durationLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Normal,
                            letterSpacing = 0.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .width(1.dp)
                    .height(36.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = item.clientName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.isNext && item.countdownLabel != null) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = item.countdownLabel,
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            } else if (!item.isNext && item.priceLabel != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = item.priceLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun EmptyUpcomingCard(hasAppointmentsToday: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp)) {
            Text(
                text = if (hasAppointmentsToday) {
                    "Sem mais atendimentos hoje"
                } else {
                    "Dia livre por enquanto"
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (hasAppointmentsToday) {
                    "Todos os atendimentos de hoje já passaram. Veja os próximos dias na agenda."
                } else {
                    "Toque em Novo agendamento para marcar o primeiro cliente de hoje."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
