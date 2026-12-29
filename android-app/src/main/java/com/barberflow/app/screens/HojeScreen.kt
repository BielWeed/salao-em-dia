package com.barberflow.app.screens

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.BuildConfig
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.activation.paidBannerText
import com.barberflow.app.activation.paidExpiredMessage
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OnboardingProgress
import com.barberflow.app.robotLinkGapMessage
import com.barberflow.app.activation.shareDeviceCode
import com.barberflow.app.activation.trialBannerText
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.conversas.robotHeaderStatus
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.messaging.BarberRequestAlerts
import com.barberflow.app.messaging.RobotAlertsState
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.instalacao.ALERTS_OFF_TEXT
import com.barberflow.app.instalacao.blockedAlertsText
import com.barberflow.app.messaging.rememberEnableAlerts
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.today.DayProgress
import com.barberflow.app.today.UpcomingAppointmentCardModel
import com.barberflow.app.today.buildTodayPresentation
import com.barberflow.app.today.formatConversationAttention
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.LocalFeedbackBottomReserve
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.tryAcquireTapWindow
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.TabHeader
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.update.UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT
import com.barberflow.app.update.UPDATE_BANNER_TITLE
import com.barberflow.app.update.rememberAvailableUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/** Trilha da barra de progresso e divisória interna sobre o cartão escuro (#2A1E26). */
private val DarkCardTrack = Color(0xFF4A3844)
private const val MINUTE_MS = 60_000L
private const val MIN_CLOCK_REFRESH_DELAY_MS = 1_000L

internal fun calcularDelayProximoMinuto(agoraMs: Long): Long {
    val restante = MINUTE_MS - Math.floorMod(agoraMs, MINUTE_MS)
    return restante.coerceIn(MIN_CLOCK_REFRESH_DELAY_MS, MINUTE_MS)
}

@Volatile
internal var hojeNowEpochMs: () -> Long = System::currentTimeMillis

/**
 * Tela Hoje no desenho aprovado (01 / 01b) com emenda de aviso de conversas esperando atenção.
 * Assinatura congelada. O status do robô vem de uma única fonte ([rememberRobotStatus]).
 */
@Composable
internal fun HojeScreen(db: AppDatabase, data: AppData, host: ScreenHost) {
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    val controlsEnabled = !host.busy && executionState?.busy != true
    fun isBusyNow(): Boolean = busyNow ||
        currentExecutionState?.busy == true ||
        currentExecutionState?.inFlight?.get() == true
    val appointmentsLoaded = data.appointmentsLoaded && storeZoneLoaded
    val upcomingLoaded = appointmentsLoaded &&
        data.clientsLoaded &&
        data.professionalsLoaded &&
        data.servicesLoaded
    val robot by rememberRobotStatus(db)
    val availableUpdate by rememberAvailableUpdate()
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(hojeNowEpochMs()) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            withContext(Dispatchers.Main.immediate) {
                var relogioCongelado = false
                while (!relogioCongelado) {
                    val antes = hojeNowEpochMs()
                    nowEpochMs = antes
                    val delayMs = calcularDelayProximoMinuto(antes)
                    delay(delayMs)
                    val depois = hojeNowEpochMs()
                    relogioCongelado = depois == antes
                }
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

    var alertsSettingsUnavailable by rememberSaveable { mutableStateOf(false) }
    val enableAlerts = rememberEnableAlerts(
        onOpenSettingsFailed = { alertsSettingsUnavailable = true },
        onAnswered = {
            if (robot?.effectiveAlertsState == RobotAlertsState.Enabled) {
                alertsSettingsUnavailable = false
            }
        },
        onTapAccepted = { alertsSettingsUnavailable = false },
    )
    val currentRobot = robot
    val showAlertsOff = currentRobot != null &&
        currentRobot.androidSupported &&
        currentRobot.isActive &&
        when (val alerts = currentRobot.effectiveAlertsState) {
            RobotAlertsState.StopAlertsOff -> true
            is RobotAlertsState.ChannelsOff -> alerts.includesBarberRequest
            else -> false
        }
    LaunchedEffect(currentRobot != null, showAlertsOff) {
        if (currentRobot != null && !showAlertsOff) alertsSettingsUnavailable = false
    }
    val openAtivacao = {
        if (!isBusyNow()) host.navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO))
    }
    // As conversas moraram na Instalação; agora ficam em Clientes. O cartão "Conversas esperando você" abre o filtro "Com você" (o
    // número que ele anuncia). O banner do robô desligado abre a lista inteira: em "Com você" estaria vazio, com "o robô está
    // cuidando de tudo" logo abaixo do aviso de que ele está desligado.
    val openClientesComVoce = { if (!isBusyNow()) host.openClientesComVoce() }
    val openClientes = { if (!isBusyNow()) host.navigate(Destination.Tab(MainTab.CLIENTES)) }
    val openBarbearia = { if (!isBusyNow()) host.navigate(Destination.Tab(MainTab.BARBEARIA)) }
    val openRoboGuia = { if (!isBusyNow()) host.navigate(Destination.RoboGuia) }
    val openAtualizacoes = {
        if (!isBusyNow()) host.navigate(Destination.InstalacaoItem(InstallItem.ATUALIZACOES))
    }
    val attention = buildConversationsAttention(robot)
    // Só avalia falta de cadastro depois de serviços, equipe e jornadas chegarem do banco (evita piscar aviso falso).
    val bookingGapMessage = remember(
        data.servicesLoaded,
        data.professionalsLoaded,
        data.workingHoursLoaded,
        data.services,
        data.professionals,
        data.workingHours,
        data.professionalServicesLoaded,
        data.professionalServices,
    ) {
        if (data.servicesLoaded && data.professionalsLoaded && data.workingHoursLoaded) {
            OnboardingProgress.from(
                services = data.services,
                professionals = data.professionals,
                hours = data.workingHours,
                clients = emptyList(),
            ).robotBookingGapMessage ?: if (data.professionalServicesLoaded) {
                robotLinkGapMessage(data.services, data.professionals, data.workingHours, data.professionalServices)
            } else {
                null
            }
        } else {
            null
        }
    }
    val listState = rememberLazyListState()
    val reservaDoPe = LocalFeedbackBottomReserve.current
    val densidade = LocalDensity.current
    var fabHeightPx by remember { mutableIntStateOf(0) }
    // Desconta o padding inferior de 16.dp do LabeledFab para o banner ficar 8.dp acima do topo visível.
    val reservaAgora = if (fabHeightPx > 0) {
        (with(densidade) { fabHeightPx.toDp() } - 16.dp).coerceAtLeast(0.dp) + 8.dp
    } else {
        0.dp
    }
    SideEffect { reservaDoPe?.value = reservaAgora }
    DisposableEffect(reservaDoPe) { onDispose { reservaDoPe?.value = 0.dp } }
    val listBottomPadding = if (densidade.fontScale >= 1.5f) 128.dp else 96.dp

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = listBottomPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "header") {
                TabHeader(
                    overline = if (storeZoneLoaded) view.dateHeader else "—",
                    title = if (storeZoneLoaded) view.greeting else "Hoje",
                    onOpenInstalacao = { if (!isBusyNow()) host.openInstalacao() },
                    instalacaoEnabled = controlsEnabled,
                )
            }

            item(key = "robot-status") {
                RobotStatusBanner(
                    status = robot,
                    zone = data.zone,
                    storeZoneLoaded = storeZoneLoaded,
                    bookingGapMessage = bookingGapMessage,
                    onOpenAtivacao = openAtivacao,
                    onOpenBarbearia = openBarbearia,
                    onOpenConversas = openClientes,
                    onOpenRoboGuia = openRoboGuia,
                    alertsSettingsUnavailable = alertsSettingsUnavailable,
                    onEnableAlerts = { if (!isBusyNow()) enableAlerts() },
                    enabled = controlsEnabled,
                    isBusyNow = { isBusyNow() },
                )
            }

            // Teste grátis em andamento: faixa fixa com o dia em que termina (destaque faltando 2 dias ou menos).
            if (storeZoneLoaded) {
                buildTrialBanner(robot, data.zone)?.let { banner ->
                    item(key = "trial-banner") {
                        TrialBanner(
                            model = banner,
                            onClick = openAtivacao,
                            enabled = controlsEnabled,
                        )
                    }
                }
            }

            if (availableUpdate != null) {
                item(key = "update-available") {
                    UpdateAvailableBanner(
                        onClick = openAtualizacoes,
                        enabled = controlsEnabled,
                    )
                }
            }

            if (attention != null) {
                item(key = "conversations-attention") {
                    ConversationsAttentionCard(
                        model = attention,
                        onClick = when (attention) {
                            is ConversationsAttentionModel.Pending -> openClientesComVoce
                            ConversationsAttentionModel.Unchecked -> openClientes
                        },
                        enabled = controlsEnabled,
                    )
                }
            }

            item(key = "summary") {
                Spacer(Modifier.height(8.dp))
                SummaryDarkCard(
                    totalAppointments = view.totalAppointments,
                    expectedRevenueLabel = view.expectedRevenueLabel,
                    progress = view.progress,
                    appointmentsLoaded = appointmentsLoaded,
                    servicesLoaded = data.servicesLoaded,
                )
            }

            item(key = "upcoming-header") {
                Spacer(Modifier.height(8.dp))
                UpcomingSectionHeader(
                    onOpenAgenda = {
                        if (!isBusyNow()) host.navigate(Destination.Tab(MainTab.AGENDA))
                    },
                    enabled = controlsEnabled,
                )
            }

            if (upcomingLoaded) {
                if (view.upcoming.isEmpty()) {
                    item(key = "empty") {
                        EmptyUpcomingCard(hasAppointmentsToday = view.totalAppointments > 0)
                    }
                } else {
                    items(items = view.upcoming, key = { it.appointmentId }) { appointment ->
                        UpcomingAppointmentCard(
                            item = appointment,
                            enabled = controlsEnabled,
                            onClick = {
                                if (!isBusyNow()) {
                                    host.onOpenAppointment(appointment.appointmentId)
                                }
                            },
                        )
                    }
                }
            }
        }

        NovoAgendamentoFab(
            onClick = { if (!isBusyNow()) host.navigate(Destination.NovoAgendamento()) },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .onSizeChanged { fabHeightPx = it.height },
            enabled = controlsEnabled,
        )
    }
}

internal enum class RobotBannerKind { CHECKING, UNSUPPORTED_ANDROID, ACTIVE, MISSING_BOOKING_SETUP, MISSING_ACTIVATION, MISSING_ROBOT_SETUP, MISSING_WHATSAPP_BUSINESS, OFF }

internal data class RobotBannerModel(
    val kind: RobotBannerKind,
    val text: String,
    val actionLabel: String? = null,
    /** Nos banners com robô ativo: o robô responde, mas se parar a dona não fica sabendo (avisos desligados). */
    val alertsOffText: String? = null,
    val alertsActionLabel: String? = null,
    /** Teste vencido: o toque abre o "Enviar pelo WhatsApp" do código do aparelho em vez de só abrir a Ativação. */
    val sharesDeviceCode: Boolean = false,
)

/** Faixa de plano com prazo ATIVO na tela Hoje (teste sempre; plano pago só nos últimos 5 dias, em destaque). */
internal data class TrialBannerModel(val text: String, val actionLabel: String, val highlighted: Boolean)

internal fun buildTrialBanner(status: RobotStatus?, zone: ZoneId): TrialBannerModel? {
    if (status == null) return null
    val trialEnd = status.trialEndsAt
    if (trialEnd != null && !status.trialExpired) {
        return TrialBannerModel(
            text = trialBannerText(trialEnd, zone),
            actionLabel = "Ver",
            highlighted = status.trialEndingSoon,
        )
    }
    val paidEnd = status.paidEndsAt
    if (paidEnd != null && status.paidEndingSoon && !status.paidExpired) {
        return TrialBannerModel(
            text = paidBannerText(paidEnd, zone),
            actionLabel = "Ver",
            highlighted = true,
        )
    }
    return null
}

internal fun buildRobotBannerModel(
    status: RobotStatus?,
    zone: ZoneId = DEFAULT_STORE_ZONE,
    // Versão Play (app só de consumo): o banner não abre o "Enviar pelo WhatsApp"; leva à tela de Ativação.
    playDistribution: Boolean = BuildConfig.PLAY_DISTRIBUTION,
    bookingGapMessage: String? = null,
    storeZoneLoaded: Boolean = true,
): RobotBannerModel {
    if (status == null) {
        return RobotBannerModel(
            kind = RobotBannerKind.CHECKING,
            text = "Verificando o robô no WhatsApp…",
        )
    }
    if (!status.androidSupported) {
        return RobotBannerModel(
            kind = RobotBannerKind.UNSUPPORTED_ANDROID,
            text = status.unsupportedAndroidMessage ?: UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
        )
    }
    if (status.isActive) {
        // Os dois canais novos ficam só em Funcionamento, para quem os desligou de propósito não ganhar alerta em Hoje.
        val alertsOffText = when (val alerts = status.effectiveAlertsState) {
            RobotAlertsState.Enabled -> null
            RobotAlertsState.StopAlertsOff -> ALERTS_OFF_TEXT
            is RobotAlertsState.ChannelsOff ->
                if (alerts.includesBarberRequest) blockedAlertsText(listOf(BarberRequestAlerts.CHANNEL_NAME)) else null
        }
        val alertsActionLabel = if (alertsOffText != null) "Ligar avisos" else null
        if (!bookingGapMessage.isNullOrBlank()) {
            return RobotBannerModel(
                kind = RobotBannerKind.MISSING_BOOKING_SETUP,
                text = bookingGapMessage,
                actionLabel = "Arrumar",
                alertsOffText = alertsOffText,
                alertsActionLabel = alertsActionLabel,
            )
        }
        return RobotBannerModel(
            kind = RobotBannerKind.ACTIVE,
            text = "Robô respondendo no WhatsApp",
            alertsOffText = alertsOffText,
            alertsActionLabel = alertsActionLabel,
        )
    }
    if (!status.licensed) {
        if (status.trialExpired) {
            // Teste vencido: nada foi apagado, só o robô parou. O botão é o que já existe, de enviar o código do aparelho.
            val canShare = status.deviceCode != null && !playDistribution
            return RobotBannerModel(
                kind = RobotBannerKind.MISSING_ACTIVATION,
                text = TRIAL_EXPIRED_MESSAGE,
                actionLabel = if (canShare) "Enviar meu código" else "Ativar",
                sharesDeviceCode = canShare,
            )
        }
        if (status.paidExpired) {
            // Plano pago vencido: mesma estrutura do fim do teste, com o dia em que terminou no fuso do negócio.
            val canShare = status.deviceCode != null && !playDistribution
            return RobotBannerModel(
                kind = RobotBannerKind.MISSING_ACTIVATION,
                text = paidExpiredMessage(if (storeZoneLoaded) status.paidEndsAt else null, zone),
                actionLabel = if (canShare) "Enviar meu código" else "Ativar",
                sharesDeviceCode = canShare,
            )
        }
        return RobotBannerModel(
            kind = RobotBannerKind.MISSING_ACTIVATION,
            text = "Ative o aparelho para o robô responder",
            actionLabel = "Ativar",
        )
    }
    val header = robotHeaderStatus(
        consent = status.operationalConsent,
        permission = status.notificationPermission,
        licensed = status.licensed,
        paused = status.paused,
        serviceBound = status.listenerConnected,
        whatsappBusinessInstalled = status.whatsappBusinessInstalled,
        androidSupported = status.androidSupported,
    )
    if (!status.operationalConsent || !status.notificationPermission) {
        return RobotBannerModel(
            kind = RobotBannerKind.MISSING_ROBOT_SETUP,
            text = header.statusText,
            actionLabel = ClientesTextos.BOTAO_RESOLVER,
        )
    }
    if (!status.whatsappBusinessInstalled) {
        return RobotBannerModel(
            kind = RobotBannerKind.MISSING_WHATSAPP_BUSINESS,
            text = "Instale o WhatsApp Business para o robô responder",
            actionLabel = "Instalar",
        )
    }
    if (!status.paused && !status.listenerConnected) {
        return RobotBannerModel(
            kind = RobotBannerKind.MISSING_ROBOT_SETUP,
            text = header.statusText,
            actionLabel = ClientesTextos.BOTAO_RESOLVER,
        )
    }
    return RobotBannerModel(
        kind = RobotBannerKind.OFF,
        text = "Robô desligado no WhatsApp",
        actionLabel = "Ligar",
    )
}

@Composable
private fun RobotStatusBanner(
    status: RobotStatus?,
    zone: ZoneId,
    storeZoneLoaded: Boolean,
    bookingGapMessage: String?,
    onOpenAtivacao: () -> Unit,
    onOpenBarbearia: () -> Unit,
    onOpenConversas: () -> Unit,
    onOpenRoboGuia: () -> Unit,
    alertsSettingsUnavailable: Boolean,
    onEnableAlerts: () -> Unit,
    enabled: Boolean,
    isBusyNow: () -> Boolean = { false },
) {
    val model = buildRobotBannerModel(
        status = status,
        zone = zone,
        bookingGapMessage = bookingGapMessage,
        storeZoneLoaded = storeZoneLoaded,
    )
    val context = LocalContext.current
    val shareTapGuard = remember { AtomicLong(-1L) }
    when (model.kind) {
        RobotBannerKind.CHECKING -> {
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
                        text = model.text,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }

        RobotBannerKind.UNSUPPORTED_ANDROID -> {
            Surface(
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
                        text = model.text,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        RobotBannerKind.ACTIVE -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(BarberColors.Ok),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = model.text,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    // Linha secundária: o robô está bem, mas se parar a dona não fica sabendo. Um toque religa os avisos.
                    val alertsOffText = model.alertsOffText
                    val alertsActionLabel = model.alertsActionLabel
                    if (alertsOffText != null && alertsActionLabel != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = alertsOffText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (alertsSettingsUnavailable) {
                            AlertsSettingsUnavailableText()
                        }
                        TextButton(
                            onClick = { if (enabled) onEnableAlerts() },
                            enabled = enabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(text = alertsActionLabel, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }

        RobotBannerKind.MISSING_BOOKING_SETUP -> {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Ação separada do "Ligar avisos" abaixo para não aninhar botões clicáveis.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onOpenBarbearia() })
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        AoLadoOuEmbaixo(
                            principal = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = model.text,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            },
                            lateral = {
                                Text(
                                    text = model.actionLabel.orEmpty(),
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            vao = 12.dp,
                            vaoEmbaixo = 8.dp,
                            recuoEmbaixo = 18.dp,
                        )
                    }
                    val alertsOffText = model.alertsOffText
                    val alertsActionLabel = model.alertsActionLabel
                    if (alertsOffText != null && alertsActionLabel != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                        ) {
                            Text(
                                text = alertsOffText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            if (alertsSettingsUnavailable) {
                                AlertsSettingsUnavailableText()
                            }
                            TextButton(
                                onClick = { if (enabled) onEnableAlerts() },
                                enabled = enabled,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(text = alertsActionLabel, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }

        RobotBannerKind.MISSING_ACTIVATION -> {
            val talkBackBanner = remember(model.text, model.actionLabel) {
                val spokenText = textoParaTalkBackComDatas(model.text)
                if (spokenText != model.text) {
                    listOfNotNull(spokenText, model.actionLabel?.takeIf { it.isNotBlank() }).joinToString(", ")
                } else {
                    null
                }
            }
            Surface(
                onClick = {
                    if (!enabled || isBusyNow()) return@Surface
                    val code = status?.deviceCode
                    // Sem aplicativo para enviar, cai na tela de Ativação, que tem o botão Copiar.
                    if (model.sharesDeviceCode && code != null) {
                        if (tryAcquireTapWindow(shareTapGuard, SystemClock.elapsedRealtime())) {
                            if (!shareDeviceCode(context, code)) onOpenAtivacao()
                        }
                    } else {
                        onOpenAtivacao()
                    }
                },
                enabled = enabled,
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .let { base ->
                        if (talkBackBanner != null) {
                            base.semantics { contentDescription = talkBackBanner }
                        } else {
                            base
                        }
                    },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    AoLadoOuEmbaixo(
                        principal = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = if (talkBackBanner != null) Modifier.clearAndSetSemantics {} else Modifier,
                            ) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = model.text,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        },
                        lateral = {
                            if (talkBackBanner != null) {
                                Box(Modifier.clearAndSetSemantics {}) {
                                    Text(
                                        text = model.actionLabel.orEmpty(),
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            } else {
                                Text(
                                    text = model.actionLabel.orEmpty(),
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        vao = 12.dp,
                        vaoEmbaixo = 8.dp,
                        recuoEmbaixo = 18.dp,
                    )
                }
            }
        }

        RobotBannerKind.MISSING_ROBOT_SETUP,
        RobotBannerKind.MISSING_WHATSAPP_BUSINESS -> {
            Surface(
                onClick = { if (enabled) onOpenRoboGuia() },
                enabled = enabled,
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    AoLadoOuEmbaixo(
                        principal = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = model.text,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        },
                        lateral = {
                            Text(
                                text = model.actionLabel.orEmpty(),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        vao = 12.dp,
                        vaoEmbaixo = 8.dp,
                        recuoEmbaixo = 18.dp,
                    )
                }
            }
        }

        RobotBannerKind.OFF -> {
            Surface(
                onClick = { if (enabled) onOpenConversas() },
                enabled = enabled,
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    AoLadoOuEmbaixo(
                        principal = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = model.text,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        },
                        lateral = {
                            Text(
                                text = model.actionLabel.orEmpty(),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        vao = 12.dp,
                        vaoEmbaixo = 8.dp,
                        recuoEmbaixo = 18.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun AlertsSettingsUnavailableText() {
    Text(
        text = UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier
            .padding(top = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Assertive },
    )
}

@Composable
private fun UpdateAvailableBanner(
    onClick: () -> Unit,
    enabled: Boolean,
) {
    Surface(
        onClick = { if (enabled) onClick() },
        enabled = enabled,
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

internal const val CONVERSATIONS_UNCHECKED_TEXT = "Não deu para conferir as conversas agora"

internal sealed interface ConversationsAttentionModel {
    data class Pending(val count: Int, val summary: String) : ConversationsAttentionModel
    data object Unchecked : ConversationsAttentionModel
}

internal fun buildConversationsAttention(status: RobotStatus?): ConversationsAttentionModel? {
    if (status == null) return null
    if (!status.contagemConferida) return ConversationsAttentionModel.Unchecked
    val count = status.pausedConversations.coerceAtLeast(0)
    val summary = formatConversationAttention(0, count) ?: return null
    return ConversationsAttentionModel.Pending(count = count, summary = summary)
}

@Composable
private fun ConversationsAttentionCard(
    model: ConversationsAttentionModel,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    Surface(
        onClick = { if (enabled) onClick() },
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (model is ConversationsAttentionModel.Pending) 56.dp else 48.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = 16.dp,
                    vertical = if (model is ConversationsAttentionModel.Pending) 14.dp else 12.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (model) {
                is ConversationsAttentionModel.Pending -> {
                    val badgeText = model.count.toString()
                    val badgeStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    val titleText = "Conversas esperando você"
                    val titleBaseStyle = MaterialTheme.typography.titleMedium
                    val summaryBaseStyle = MaterialTheme.typography.bodySmall
                    val density = LocalDensity.current
                    val textMeasurer = rememberTextMeasurer()

                    BoxWithConstraints(modifier = Modifier.weight(1f)) {
                        val availablePx = constraints.maxWidth
                        val badgePadPx = with(density) { 8.dp.roundToPx() * 2 + 2 }
                        val badgeMinPx = with(density) { 36.dp.roundToPx() }
                        val gapPx = with(density) { 12.dp.roundToPx() }
                        val badgeWidthPx = remember(badgeText, badgeStyle, badgePadPx, badgeMinPx, density, textMeasurer) {
                            val measured = textMeasurer.measure(
                                text = badgeText,
                                style = badgeStyle,
                                softWrap = false,
                                maxLines = 1,
                            ).size.width
                            maxOf(badgeMinPx, measured + badgePadPx)
                        }
                        val minTextWidthPx = remember(titleText, model.summary, titleBaseStyle, summaryBaseStyle, density, textMeasurer) {
                            maxOf(
                                maiorPalavraPx(titleText, titleBaseStyle, textMeasurer),
                                maiorPalavraPx(model.summary, summaryBaseStyle, textMeasurer),
                            )
                        }
                        val stackBadge = availablePx - badgeWidthPx - gapPx < minTextWidthPx
                        val textMaxWidthPx = if (stackBadge) availablePx else (availablePx - badgeWidthPx - gapPx).coerceAtLeast(1)
                        val titleStyle = remember(titleText, titleBaseStyle, textMaxWidthPx, density, textMeasurer) {
                            estiloSemPartirPalavra(titleText, titleBaseStyle, textMaxWidthPx, textMeasurer)
                        }
                        val summaryStyle = remember(model.summary, summaryBaseStyle, textMaxWidthPx, density, textMeasurer) {
                            estiloSemPartirPalavra(model.summary, summaryBaseStyle, textMaxWidthPx, textMeasurer)
                        }
                        val badge: @Composable () -> Unit = {
                            Box(
                                modifier = Modifier
                                    .widthIn(min = 36.dp)
                                    .heightIn(min = 36.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.primaryContainer)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .clearAndSetSemantics {},
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = badgeText,
                                    style = badgeStyle,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        val texts: @Composable (Modifier) -> Unit = { columnModifier ->
                            Column(columnModifier) {
                                Text(
                                    text = titleText,
                                    style = titleStyle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = model.summary,
                                    style = summaryStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (stackBadge) {
                            Column(Modifier.fillMaxWidth()) {
                                badge()
                                Spacer(Modifier.height(10.dp))
                                texts(Modifier.fillMaxWidth())
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                badge()
                                Spacer(Modifier.width(12.dp))
                                texts(Modifier.weight(1f))
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                ConversationsAttentionModel.Unchecked -> {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.outline),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = CONVERSATIONS_UNCHECKED_TEXT,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryDarkCard(
    totalAppointments: Int,
    expectedRevenueLabel: String,
    progress: DayProgress,
    appointmentsLoaded: Boolean = true,
    servicesLoaded: Boolean = true,
) {
    val revenueLoaded = appointmentsLoaded && servicesLoaded
    val appointmentsText = if (appointmentsLoaded) totalAppointments.toString() else "—"
    val revenueText = if (revenueLoaded) expectedRevenueLabel else "—"
    val progressLabel = if (appointmentsLoaded) progress.label else "Carregando…"
    val progressFraction = if (appointmentsLoaded) progress.fraction else 0f
    val revenueStyle = if (revenueText.length >= 10) {
        MaterialTheme.typography.headlineSmall
    } else {
        MaterialTheme.typography.displayMedium
    }
    val appointmentsLabel = "ATENDIMENTOS"
    val revenueLabel = "PREVISTO NO DIA"
    val labelStyle = MaterialTheme.typography.labelSmall
    val appointmentsStyle = MaterialTheme.typography.displayLarge
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = BarberColors.DarkCard,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(24.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val fullWidthPx = constraints.maxWidth
                val dividerWidthPx = with(density) { 16.dp.roundToPx() * 2 + 1.dp.roundToPx() }
                val columnsWidthPx = (fullWidthPx - dividerWidthPx).coerceAtLeast(0)
                val leftColumnWidthPx = (columnsWidthPx * 0.95f / 2.10f).toInt().coerceAtLeast(0)
                val rightColumnWidthPx = (columnsWidthPx * 1.15f / 2.10f).toInt().coerceAtLeast(0)
                val revenueNumberToken = revenueText.substringAfterLast(' ')

                val fitsSideBySide = remember(
                    textMeasurer,
                    appointmentsLabel,
                    revenueLabel,
                    appointmentsText,
                    revenueText,
                    labelStyle,
                    appointmentsStyle,
                    revenueStyle,
                    leftColumnWidthPx,
                    rightColumnWidthPx,
                    density,
                ) {
                    if (fullWidthPx == Constraints.Infinity || leftColumnWidthPx <= 0 || rightColumnWidthPx <= 0) {
                        true
                    } else {
                        // Mede as palavras dos rótulos na coluna real: evita partir "ATENDIMENTOS" no meio quando a letra cresce.
                        val appointmentsLabelFits = !textMeasurer.measure(
                            text = appointmentsLabel,
                            style = labelStyle,
                            softWrap = false,
                            maxLines = 1,
                            constraints = Constraints(maxWidth = leftColumnWidthPx),
                            density = density,
                        ).hasVisualOverflow
                        val revenueLabelFits = revenueLabel.split(' ').all { word ->
                            !textMeasurer.measure(
                                text = word,
                                style = labelStyle,
                                softWrap = false,
                                maxLines = 1,
                                constraints = Constraints(maxWidth = rightColumnWidthPx),
                                density = density,
                            ).hasVisualOverflow
                        }
                        val appointmentsFits = !textMeasurer.measure(
                            text = appointmentsText,
                            style = appointmentsStyle,
                            softWrap = false,
                            maxLines = 1,
                            constraints = Constraints(maxWidth = leftColumnWidthPx),
                            density = density,
                        ).hasVisualOverflow
                        val revenueFits = !textMeasurer.measure(
                            text = revenueText,
                            style = revenueStyle,
                            maxLines = 2,
                            constraints = Constraints(maxWidth = rightColumnWidthPx),
                            density = density,
                        ).hasVisualOverflow
                        val numberTokenFits = !textMeasurer.measure(
                            text = revenueNumberToken,
                            style = revenueStyle,
                            softWrap = false,
                            maxLines = 1,
                            constraints = Constraints(maxWidth = rightColumnWidthPx),
                            density = density,
                        ).hasVisualOverflow
                        appointmentsLabelFits && revenueLabelFits && appointmentsFits && revenueFits && numberTokenFits
                    }
                }

                if (fitsSideBySide) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        Column(
                            Modifier
                                .weight(0.95f)
                                .semantics(mergeDescendants = true) {
                                    if (!appointmentsLoaded) contentDescription = "$appointmentsLabel, Carregando"
                                },
                        ) {
                            SummaryMetricText(loading = !appointmentsLoaded) {
                                Text(
                                    text = appointmentsLabel,
                                    style = labelStyle,
                                    color = BarberColors.DarkCardLabel,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            SummaryMetricText(loading = !appointmentsLoaded) {
                                Text(
                                    text = appointmentsText,
                                    style = appointmentsStyle,
                                    color = Color.White,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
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
                                .fillMaxHeight()
                                .semantics(mergeDescendants = true) {
                                    if (!revenueLoaded) contentDescription = "$revenueLabel, Carregando"
                                },
                            verticalArrangement = Arrangement.SpaceBetween,
                        ) {
                            SummaryMetricText(loading = !revenueLoaded) {
                                Text(
                                    text = revenueLabel,
                                    style = labelStyle,
                                    color = BarberColors.DarkCardLabel,
                                )
                            }
                            SummaryMetricText(loading = !revenueLoaded) {
                                Text(
                                    text = revenueText,
                                    style = revenueStyle,
                                    color = Color.White,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                            }
                        }
                    }
                } else {
                    val fittedAppointmentsStyle = remember(
                        textMeasurer,
                        appointmentsText,
                        appointmentsStyle,
                        fullWidthPx,
                        density,
                    ) {
                        fitTextStyleToWidth(
                            text = appointmentsText,
                            baseStyle = appointmentsStyle,
                            maxWidthPx = fullWidthPx,
                            textMeasurer = textMeasurer,
                            density = density,
                            minFontSizeSp = 24f,
                        )
                    }
                    val fittedRevenueStyle = remember(
                        textMeasurer,
                        revenueText,
                        revenueStyle,
                        fullWidthPx,
                        density,
                    ) {
                        fitTextStyleToWidth(
                            text = revenueText,
                            baseStyle = revenueStyle,
                            maxWidthPx = fullWidthPx,
                            textMeasurer = textMeasurer,
                            density = density,
                            minFontSizeSp = 14f,
                        )
                    }
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) {
                                    if (!appointmentsLoaded) contentDescription = "$appointmentsLabel, Carregando"
                                },
                        ) {
                            SummaryMetricText(loading = !appointmentsLoaded) {
                                Text(
                                    text = appointmentsLabel,
                                    style = labelStyle,
                                    color = BarberColors.DarkCardLabel,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            SummaryMetricText(loading = !appointmentsLoaded) {
                                Text(
                                    text = appointmentsText,
                                    style = fittedAppointmentsStyle,
                                    color = Color.White,
                                )
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp)
                                .height(1.dp)
                                .background(DarkCardTrack),
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) {
                                    if (!revenueLoaded) contentDescription = "$revenueLabel, Carregando"
                                },
                        ) {
                            SummaryMetricText(loading = !revenueLoaded) {
                                Text(
                                    text = revenueLabel,
                                    style = labelStyle,
                                    color = BarberColors.DarkCardLabel,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            SummaryMetricText(loading = !revenueLoaded) {
                                Text(
                                    text = revenueText,
                                    style = fittedRevenueStyle,
                                    color = Color.White,
                                    modifier = Modifier.padding(bottom = 4.dp),
                                )
                            }
                        }
                    }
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
                if (progressFraction > 0f) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progressFraction)
                            .clip(CircleShape)
                            .background(BarberColors.DarkCardBar),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = progressLabel,
                style = MaterialTheme.typography.bodySmall,
                color = BarberColors.DarkCardLabel,
                modifier = if (!appointmentsLoaded) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
            )
        }
    }
}

@Composable
private fun SummaryMetricText(
    loading: Boolean,
    content: @Composable () -> Unit,
) {
    if (loading) {
        Box(Modifier.clearAndSetSemantics {}) {
            content()
        }
    } else {
        content()
    }
}

@Composable
private fun UpcomingSectionHeader(
    onOpenAgenda: () -> Unit,
    enabled: Boolean = true,
) {
    AoLadoOuEmbaixo(
        principal = {
            Text(
                text = "Próximos",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.semantics { heading() },
            )
        },
        lateral = {
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onOpenAgenda() })
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Ver agenda",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
        vao = 8.dp,
        recuoEmbaixo = (-8).dp,
    )
}

internal const val UPCOMING_CARD_DISABLED_TEXT_ALPHA = 0.75f
private const val UPCOMING_CARD_DISABLED_BORDER_ALPHA = 0.45f

@Composable
private fun UpcomingAppointmentCard(
    item: UpcomingAppointmentCardModel,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val containerColor = if (enabled) {
        MaterialTheme.colorScheme.surface
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = when {
        item.isNext && enabled -> MaterialTheme.colorScheme.primary
        item.isNext -> MaterialTheme.colorScheme.primary.copy(alpha = UPCOMING_CARD_DISABLED_BORDER_ALPHA)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val primaryTextColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = UPCOMING_CARD_DISABLED_TEXT_ALPHA)
    }
    val fontScale = LocalDensity.current.fontScale
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val cardWidth = maxWidth
            val stackTrailing = cardWidth.value / fontScale.coerceAtLeast(1f) < 260f
            val timeMaxWidth = (cardWidth * 0.35f).coerceAtLeast(52.dp)
            val trailingMaxWidth = (cardWidth * 0.35f).coerceAtLeast(64.dp)

            if (stackTrailing) {
                val density = LocalDensity.current
                val textMeasurer = rememberTextMeasurer()
                val availablePx = constraints.maxWidth
                val clientStyleBase = MaterialTheme.typography.titleMedium
                val subtitleStyleBase = MaterialTheme.typography.bodySmall
                val clientStyle = remember(item.clientName, clientStyleBase, availablePx, density, textMeasurer) {
                    estiloSemPartirPalavra(item.clientName, clientStyleBase, availablePx, textMeasurer)
                }
                val subtitleStyle = remember(item.subtitle, subtitleStyleBase, availablePx, density, textMeasurer) {
                    estiloSemPartirPalavra(item.subtitle, subtitleStyleBase, availablePx, textMeasurer)
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AoLadoOuEmbaixo(
                        principal = {
                            Text(
                                text = item.timeLabel,
                                style = MaterialTheme.typography.titleLarge,
                                color = primaryTextColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                        lateral = {
                            if (item.durationLabel.isNotEmpty()) {
                                Text(
                                    text = item.durationLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.Normal,
                                        letterSpacing = 0.sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        vao = 8.dp,
                        vaoEmbaixo = 2.dp,
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            text = item.clientName,
                            style = clientStyle,
                            color = primaryTextColor,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.subtitle,
                            style = subtitleStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (item.isNext && item.countdownLabel != null) {
                            Spacer(Modifier.height(6.dp))
                            UpcomingCountdownBadge(label = item.countdownLabel, enabled = enabled)
                        } else if (!item.isNext && item.priceLabel != null) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = item.priceLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = primaryTextColor,
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.widthIn(min = 52.dp, max = timeMaxWidth)) {
                        Text(
                            text = item.timeLabel,
                            style = MaterialTheme.typography.titleLarge,
                            color = primaryTextColor,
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
                                overflow = TextOverflow.Ellipsis,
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
                            color = primaryTextColor,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (item.isNext && item.countdownLabel != null) {
                        Spacer(Modifier.width(8.dp))
                        UpcomingCountdownBadge(
                            label = item.countdownLabel,
                            enabled = enabled,
                            modifier = Modifier.widthIn(max = trailingMaxWidth),
                        )
                    } else if (!item.isNext && item.priceLabel != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = item.priceLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = primaryTextColor,
                            textAlign = TextAlign.End,
                            modifier = Modifier.widthIn(max = trailingMaxWidth),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpcomingCountdownBadge(
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = if (enabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = if (enabled) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
            color = if (enabled) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = UPCOMING_CARD_DISABLED_TEXT_ALPHA)
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

private fun fitTextStyleToWidth(
    text: String,
    baseStyle: TextStyle,
    maxWidthPx: Int,
    textMeasurer: TextMeasurer,
    density: Density,
    minFontSizeSp: Float,
): TextStyle {
    if (maxWidthPx <= 0 || maxWidthPx == Constraints.Infinity || !baseStyle.fontSize.isSp) {
        return baseStyle
    }
    val baseSp = baseStyle.fontSize.value
    if (baseSp <= minFontSizeSp) return baseStyle
    val measureConstraints = Constraints(maxWidth = maxWidthPx)
    if (!textMeasurer.measure(
            text = text,
            style = baseStyle,
            softWrap = false,
            maxLines = 1,
            constraints = measureConstraints,
            density = density,
        ).hasVisualOverflow
    ) {
        return baseStyle
    }
    var candidateSp = baseSp - 2f
    while (candidateSp > minFontSizeSp) {
        val candidateStyle = scaleTextStyle(baseStyle, candidateSp)
        if (!textMeasurer.measure(
                text = text,
                style = candidateStyle,
                softWrap = false,
                maxLines = 1,
                constraints = measureConstraints,
                density = density,
            ).hasVisualOverflow
        ) {
            return candidateStyle
        }
        candidateSp -= 2f
    }
    return scaleTextStyle(baseStyle, minFontSizeSp)
}

private fun scaleTextStyle(baseStyle: TextStyle, targetSp: Float): TextStyle {
    val scaledLineHeight = if (baseStyle.lineHeight.isSp && baseStyle.fontSize.isSp && baseStyle.fontSize.value > 0f) {
        (baseStyle.lineHeight.value * (targetSp / baseStyle.fontSize.value)).sp
    } else {
        baseStyle.lineHeight
    }
    return baseStyle.copy(fontSize = targetSp.sp, lineHeight = scaledLineHeight)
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

private val TALKBACK_DAY_MONTH_REGEX = Regex("""\b(0?[1-9]|[12]\d|3[01])/(0?[1-9]|1[0-2])\b""")

private val TALKBACK_MONTH_NAMES_PT_BR = arrayOf(
    "janeiro",
    "fevereiro",
    "março",
    "abril",
    "maio",
    "junho",
    "julho",
    "agosto",
    "setembro",
    "outubro",
    "novembro",
    "dezembro",
)

private fun maxDaysInMonth(month: Int): Int = when (month) {
    2 -> 29
    4, 6, 9, 11 -> 30
    else -> 31
}

internal fun textoParaTalkBackComDatas(text: String): String =
    TALKBACK_DAY_MONTH_REGEX.replace(text) { match ->
        val start = match.range.first
        val endExclusive = match.range.last + 1
        if (start > 0 && text[start - 1] == '/') return@replace match.value
        if (endExclusive < text.length && text[endExclusive] == '/') return@replace match.value
        if (text.substring(0, start).trimEnd().endsWith("R$")) return@replace match.value
        val day = match.groupValues[1].toIntOrNull() ?: return@replace match.value
        val month = match.groupValues[2].toIntOrNull() ?: return@replace match.value
        if (month !in 1..12 || day !in 1..maxDaysInMonth(month)) return@replace match.value
        "$day de ${TALKBACK_MONTH_NAMES_PT_BR[month - 1]}"
    }

@Composable
private fun TrialBanner(
    model: TrialBannerModel,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val highlighted = model.highlighted
    val talkBackText = remember(model.text, model.actionLabel) {
        val spokenText = textoParaTalkBackComDatas(model.text)
        listOfNotNull(spokenText, model.actionLabel.takeIf { it.isNotBlank() }).joinToString(", ")
    }
    Surface(
        onClick = { if (enabled) onClick() },
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        color = if (highlighted) BarberColors.WaitingCard else MaterialTheme.colorScheme.primaryContainer,
        border = if (highlighted) BorderStroke(1.5.dp, BarberColors.WaitingBorder) else null,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            // Cor sozinha não basta para quem não a enxerga: o leitor de tela também diz que está em destaque.
            .semantics {
                if (highlighted) stateDescription = "Em destaque"
                contentDescription = talkBackText
            },
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val density = LocalDensity.current
            val textMeasurer = rememberTextMeasurer()
            val dotAndSpacerPx = with(density) { (8.dp + 10.dp).roundToPx() }
            val availableTextPx = if (constraints.hasBoundedWidth) {
                (constraints.maxWidth - dotAndSpacerPx).coerceAtLeast(1)
            } else {
                Constraints.Infinity
            }
            val baseTextStyle = MaterialTheme.typography.labelLarge
            val textStyle = remember(model.text, baseTextStyle, availableTextPx, density, textMeasurer) {
                estiloSemPartirPalavra(model.text, baseTextStyle, availableTextPx, textMeasurer)
            }
            val minPrincipalWidthPx = remember(model.text, textStyle, dotAndSpacerPx, density, textMeasurer) {
                dotAndSpacerPx + maiorPalavraPx(model.text, textStyle, textMeasurer)
            }
            AoLadoOuEmbaixo(
                principal = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clearAndSetSemantics {},
                    ) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (highlighted) BarberColors.WaitingDot else MaterialTheme.colorScheme.primary),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = model.text,
                            style = textStyle,
                            color = if (highlighted) BarberColors.WaitingTitle else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
                lateral = {
                    Box(Modifier.clearAndSetSemantics {}) {
                        Text(
                            text = model.actionLabel,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = if (highlighted) BarberColors.WaitingTitle else MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                larguraMinima = minPrincipalWidthPx,
                vao = 12.dp,
                vaoEmbaixo = 8.dp,
                recuoEmbaixo = 18.dp,
            )
        }
    }
}
