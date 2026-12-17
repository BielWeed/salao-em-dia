package com.barberflow.app.conversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.instalacao.GuiaAllDoneBannerBackground
import com.barberflow.app.instalacao.GuiaAllDoneBannerBody
import com.barberflow.app.instalacao.GuiaAllDoneBannerBorder
import com.barberflow.app.instalacao.GuiaButtonShape
import com.barberflow.app.instalacao.GuiaCardFutureBackground
import com.barberflow.app.instalacao.GuiaCardShape
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.InstalacaoCard
import com.barberflow.app.instalacao.NotificationAccessProblem
import com.barberflow.app.instalacao.notificationAccessSteps
import com.barberflow.app.instalacao.notificationAccessTitle
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.ui.theme.BarberColors

private val OwnerBadgeContainer = Color(0xFFFDEBD2)
private val OwnerBadgeText = Color(0xFF9A4A00)
private val OwnerBadgeDot = Color(0xFFD97706)
private val NeedsYouBadgeText = Color(0xFF8C1D18)

/**
 * Cartão principal do topo da tela Conversas: interruptor grande "Robô respondendo" (verde quando ligado),
 * frase de estado em linguagem simples e botão para o passo a passo "Ligar o robô" quando falta algo.
 */
@Composable
internal fun RobotMasterCard(
    robotOn: Boolean,
    switchEnabled: Boolean,
    headerStatus: RobotHeaderStatus,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onOpenSetup: () -> Unit,
    modifier: Modifier = Modifier,
    canForcePause: Boolean = false,
    onForcePause: () -> Unit = {},
) {
    val containerColor = when (headerStatus.tone) {
        RobotHeaderTone.ON -> GuiaAllDoneBannerBackground
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED, RobotHeaderTone.ATTENTION -> MaterialTheme.colorScheme.surface
    }
    val borderStroke = when (headerStatus.tone) {
        RobotHeaderTone.ON -> BorderStroke(1.dp, GuiaAllDoneBannerBorder)
        RobotHeaderTone.ATTENTION -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    val iconContainer = when (headerStatus.tone) {
        RobotHeaderTone.ON -> BarberColors.Ok
        RobotHeaderTone.ATTENTION -> MaterialTheme.colorScheme.primaryContainer
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED -> MaterialTheme.colorScheme.surfaceVariant
    }
    val iconTint = when (headerStatus.tone) {
        RobotHeaderTone.ON -> Color.White
        RobotHeaderTone.ATTENTION -> MaterialTheme.colorScheme.onPrimaryContainer
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val titleColor = when (headerStatus.tone) {
        RobotHeaderTone.ON -> BarberColors.OkText
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED, RobotHeaderTone.ATTENTION -> MaterialTheme.colorScheme.onSurface
    }
    val subtitleColor = when (headerStatus.tone) {
        RobotHeaderTone.ON -> GuiaAllDoneBannerBody
        RobotHeaderTone.ATTENTION -> MaterialTheme.colorScheme.onPrimaryContainer
        RobotHeaderTone.CHECKING, RobotHeaderTone.PAUSED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = containerColor,
        border = borderStroke,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .toggleable(
                        value = robotOn,
                        enabled = switchEnabled,
                        role = Role.Switch,
                        onValueChange = onToggle,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(iconContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = iconTint,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Robô respondendo",
                        style = MaterialTheme.typography.titleLarge,
                        color = titleColor,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = headerStatus.statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = subtitleColor,
                    )
                }
                Box(
                    modifier = Modifier.padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Switch(
                        checked = robotOn,
                        enabled = switchEnabled,
                        onCheckedChange = null,
                        modifier = Modifier.scale(1.22f),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = BarberColors.Ok,
                            checkedBorderColor = BarberColors.Ok,
                            uncheckedThumbColor = MaterialTheme.colorScheme.surface,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                            uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                        ),
                    )
                }
            }

            if (headerStatus.showSetupButton) {
                GuiaPrimaryStepButton(
                    label = "Ligar o robô",
                    enabled = !busy,
                    onClick = onOpenSetup,
                )
            }

            if (canForcePause) {
                TextButton(
                    onClick = onForcePause,
                    enabled = !busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text("Pausar robô agora")
                }
            }
        }
    }
}

/** Resumo compacto em 3 números lado a lado: "Robô atendendo", "Você assumiu", "Precisa de você". */
@Composable
internal fun ConversasSummaryRow(
    counts: ConversasSummaryCounts,
    modifier: Modifier = Modifier,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val stackCards = maxWidth.value / fontScale.coerceAtLeast(1f) < 180f
        if (stackCards) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SummaryMetricCard(
                    count = counts.robotActive,
                    label = "Robô atendendo",
                    accentColor = BarberColors.OkText,
                    dotColor = BarberColors.Ok,
                    modifier = Modifier.fillMaxWidth(),
                )
                SummaryMetricCard(
                    count = counts.ownerTookOver,
                    label = "Você assumiu",
                    accentColor = OwnerBadgeText,
                    dotColor = OwnerBadgeDot,
                    modifier = Modifier.fillMaxWidth(),
                )
                SummaryMetricCard(
                    count = counts.needsYou,
                    label = "Precisa de você",
                    accentColor = NeedsYouBadgeText,
                    dotColor = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SummaryMetricCard(
                    count = counts.robotActive,
                    label = "Robô atendendo",
                    accentColor = BarberColors.OkText,
                    dotColor = BarberColors.Ok,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                SummaryMetricCard(
                    count = counts.ownerTookOver,
                    label = "Você assumiu",
                    accentColor = OwnerBadgeText,
                    dotColor = OwnerBadgeDot,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                SummaryMetricCard(
                    count = counts.needsYou,
                    label = "Precisa de você",
                    accentColor = NeedsYouBadgeText,
                    dotColor = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun SummaryMetricCard(
    count: Int,
    label: String,
    accentColor: Color,
    dotColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.semantics(mergeDescendants = true) {},
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (count > 0) dotColor else MaterialTheme.colorScheme.outlineVariant),
                )
                Text(
                    text = count.toString(),
                    fontSize = 20.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (count > 0) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 4,
            )
        }
    }
}

/** Cartão de ajuda das notificações no mesmo estilo da tela da Bateria (mantendo passos e ações). */
@Composable
internal fun NotificationHelpCard(
    problem: NotificationAccessProblem,
    sdkInt: Int,
    onOpenNotificationSettings: () -> Unit,
    onOpenAppDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val steps = notificationAccessSteps(problem, sdkInt)
    InstalacaoCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = notificationAccessTitle(problem),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                steps.forEachIndexed { index, passo ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = (index + 1).toString(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Text(
                            text = passo,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            GuiaPrimaryStepButton(
                label = "Abrir acesso a notificações",
                onClick = onOpenNotificationSettings,
            )
            if (problem == NotificationAccessProblem.PERMISSION_MISSING && sdkInt >= 33) {
                OutlinedButton(
                    onClick = onOpenAppDetails,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                    shape = GuiaButtonShape,
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Text(
                        text = "Abrir informações do app",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** Banner informativo "Agora o robô responde todo mundo" com descarte persistente em "Entendi". */
@Composable
internal fun EveryoneInfoBanner(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = GuiaCardFutureBackground,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Agora o robô responde todo mundo. Bloqueie aqui quem não é cliente.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = "Entendi",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

/** Faixa de retorno discreta após cada ação do operador (pausar, bloquear, devolver, trocar cliente). */
@Composable
internal fun ConversasFeedbackBanner(
    message: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    val isWarning = isError ||
        message == UNSUPPORTED_ANDROID_ROBOT_MESSAGE ||
        message.contains("não ", ignoreCase = true) ||
        message.contains("Termine o passo a passo", ignoreCase = true) ||
        message.contains("já está ligado", ignoreCase = true) ||
        message.contains("Instale o WhatsApp Business", ignoreCase = true) ||
        message.contains("Abra as Configurações", ignoreCase = true) ||
        message.contains("Abra Configurações", ignoreCase = true)
    val background = when {
        isError -> MaterialTheme.colorScheme.errorContainer
        isWarning -> MaterialTheme.colorScheme.primaryContainer
        else -> GuiaAllDoneBannerBackground
    }
    val border = when {
        isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
        isWarning -> MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
        else -> GuiaAllDoneBannerBorder
    }
    val contentColor = when {
        isError -> MaterialTheme.colorScheme.onErrorContainer
        isWarning -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> BarberColors.OkText
    }
    val regionMode = if (isError) LiveRegionMode.Assertive else LiveRegionMode.Polite

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = regionMode },
        shape = GuiaCardShape,
        color = background,
        border = BorderStroke(1.dp, border),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!isWarning) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(BarberColors.Ok),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = Color.White,
                    )
                }
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = contentColor,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Ilustração simples + orientação amigável quando ainda não chegou nenhuma conversa. */
@Composable
internal fun EmptyConversationsCard(modifier: Modifier = Modifier) {
    InstalacaoCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(GuiaCardFutureBackground),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Forum,
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "Nenhuma conversa ainda",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "Quando alguém escrever no WhatsApp Business, aparece aqui.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Cartão de uma conversa: avatar circular com inicial e cor estável, nome em negrito, linha cinza
 * de última mensagem (se existir), selo colorido de estado, UM botão principal grande e menu ⋮
 * para ações secundárias ("Trocar cliente", "Separar do cliente", "Bloquear").
 */
@Composable
internal fun ConversationCard(
    name: String,
    lastMessageLabel: String?,
    state: ConversationDisplayState,
    busy: Boolean,
    hasMenu: Boolean,
    onPrimaryAction: () -> Unit,
    onOpenMenu: (() -> Unit)?,
    modifier: Modifier = Modifier,
    contactSubtitle: String? = null,
    noticeMessage: String? = null,
    actionFeedbackMessage: String? = null,
    actionFeedbackIsError: Boolean = false,
) {
    val isBlocked = state == ConversationDisplayState.BLOCKED
    val containerColor = if (isBlocked) GuiaCardFutureBackground else MaterialTheme.colorScheme.surface
    val primaryLabel = when (state) {
        ConversationDisplayState.ROBOT_ACTIVE -> "Bloquear"
        ConversationDisplayState.OWNER_TOOK_OVER, ConversationDisplayState.NEEDS_YOU -> "Devolver ao robô"
        ConversationDisplayState.BLOCKED -> "Desbloquear"
    }
    val filledPrimary = state == ConversationDisplayState.OWNER_TOOK_OVER ||
        state == ConversationDisplayState.NEEDS_YOU

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = containerColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConversationAvatar(
                    name = name,
                    muted = isBlocked,
                    size = 44.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = if (isBlocked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!contactSubtitle.isNullOrBlank()) {
                        Text(
                            text = contactSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!lastMessageLabel.isNullOrBlank()) {
                        Text(
                            text = lastMessageLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (hasMenu && onOpenMenu != null) {
                    IconButton(
                        onClick = onOpenMenu,
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = "Mais opções de $name",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            ConversationStateBadge(state = state)

            if (!noticeMessage.isNullOrBlank()) {
                Text(
                    text = noticeMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = NeedsYouBadgeText,
                )
            }

            if (filledPrimary) {
                Button(
                    enabled = !busy,
                    onClick = onPrimaryAction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp),
                    shape = GuiaButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(
                        text = primaryLabel,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                OutlinedButton(
                    enabled = !busy,
                    onClick = onPrimaryAction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp),
                    shape = GuiaButtonShape,
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Text(
                        text = primaryLabel,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (!actionFeedbackMessage.isNullOrBlank()) {
                Text(
                    text = actionFeedbackMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (actionFeedbackIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            liveRegion = if (actionFeedbackIsError) {
                                LiveRegionMode.Assertive
                            } else {
                                LiveRegionMode.Polite
                            }
                        },
                )
            }
        }
    }
}

@Composable
internal fun ConversationAvatar(
    name: String,
    muted: Boolean,
    size: Dp = 44.dp,
) {
    val colors = avatarColorsFor(name)
    val bg = if (muted) MaterialTheme.colorScheme.surfaceVariant else colors.container
    val fg = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else colors.content
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = avatarInitial(name),
            fontSize = if (size >= 40.dp) 18.sp else 15.sp,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ConversationStateBadge(state: ConversationDisplayState) {
    val label = when (state) {
        ConversationDisplayState.ROBOT_ACTIVE -> "Robô atendendo"
        ConversationDisplayState.OWNER_TOOK_OVER -> "Você assumiu"
        ConversationDisplayState.NEEDS_YOU -> "Precisa de você"
        ConversationDisplayState.BLOCKED -> "Bloqueado"
    }
    val container = when (state) {
        ConversationDisplayState.ROBOT_ACTIVE -> MaterialTheme.colorScheme.tertiaryContainer
        ConversationDisplayState.OWNER_TOOK_OVER -> OwnerBadgeContainer
        ConversationDisplayState.NEEDS_YOU -> MaterialTheme.colorScheme.errorContainer
        ConversationDisplayState.BLOCKED -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when (state) {
        ConversationDisplayState.ROBOT_ACTIVE -> BarberColors.OkText
        ConversationDisplayState.OWNER_TOOK_OVER -> OwnerBadgeText
        ConversationDisplayState.NEEDS_YOU -> NeedsYouBadgeText
        ConversationDisplayState.BLOCKED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val dot = when (state) {
        ConversationDisplayState.ROBOT_ACTIVE -> BarberColors.Ok
        ConversationDisplayState.OWNER_TOOK_OVER -> OwnerBadgeDot
        ConversationDisplayState.NEEDS_YOU -> MaterialTheme.colorScheme.error
        ConversationDisplayState.BLOCKED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = CircleShape,
        color = container,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    letterSpacing = 0.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = content,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Seção "Bloqueados" recolhida no fim da tela (mesmo padrão expansível de Funcionamento/Mensagens). */
@Composable
internal fun BlockedConversationsSection(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    InstalacaoCard(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClick = onToggle)
                .semantics { stateDescription = if (expanded) "Expandido" else "Recolhido" }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Bloqueados",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = blockedCountSubtitle(count),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.surfaceVariant,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** Folha de ações secundárias aberta pelo menu de três pontinhos (⋮) do cartão. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationActionsSheet(
    name: String,
    canChangeClient: Boolean,
    canSeparateClient: Boolean,
    canBlock: Boolean,
    busy: Boolean,
    onChangeClient: () -> Unit,
    onSeparateClient: () -> Unit,
    onBlock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConversationAvatar(name = name, muted = false, size = 36.dp)
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            if (canChangeClient) {
                SheetActionRow(
                    icon = Icons.Outlined.Person,
                    label = "Trocar cliente",
                    tint = MaterialTheme.colorScheme.onSurface,
                    enabled = !busy,
                    onClick = onChangeClient,
                )
            }
            if (canSeparateClient) {
                SheetActionRow(
                    icon = Icons.Outlined.LinkOff,
                    label = "Separar do cliente",
                    tint = MaterialTheme.colorScheme.onSurface,
                    enabled = !busy,
                    onClick = onSeparateClient,
                )
            }
            if (canBlock) {
                SheetActionRow(
                    icon = Icons.Outlined.Block,
                    label = "Bloquear",
                    tint = MaterialTheme.colorScheme.error,
                    enabled = !busy,
                    onClick = onBlock,
                )
            }
        }
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = tint,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = tint,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Confirmação antes de bloquear qualquer conversa. */
@Composable
internal fun BlockConfirmationDialog(
    name: String,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(blockConfirmationTitle(name)) },
        text = { Text(BLOCK_CONFIRMATION_MESSAGE) },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("Bloquear")
            }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("Cancelar")
            }
        },
    )
}

/** Confirmação antes de separar uma conversa do cadastro de cliente atual. */
@Composable
internal fun SeparateConfirmationDialog(
    contactName: String,
    clientName: String,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(separateConfirmationTitle(contactName, clientName)) },
        text = { Text(separateConfirmationMessage(clientName)) },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = onConfirm,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("Separar")
            }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("Cancelar")
            }
        },
    )
}
