package com.barberflow.app.instalacao

import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.RobotAlertsState
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.StoppedWithoutWarningCounts
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val PRESENTATION_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
private val REPLY_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", PRESENTATION_LOCALE)
private val BACKUP_DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm", PRESENTATION_LOCALE)

/** Cor semântica da bolinha de status na tela Funcionamento. */
enum class FuncionamentoStatusTone { OK, ATTENTION, ERROR, CHECKING }

/** Uma linha do cartão "Como está o robô". */
data class FuncionamentoStatusLine(
    val id: String,
    val text: String,
    val tone: FuncionamentoStatusTone,
)

/** Uma opção de horário da agenda exibida como escolha de rádio. */
data class TimezoneOption(
    val id: String,
    val label: String,
)

/** Fusos do Brasil apresentados em linguagem simples para o dono. */
val BRAZIL_TIMEZONE_OPTIONS: List<TimezoneOption> = listOf(
    TimezoneOption("America/Sao_Paulo", "Horário de Brasília"),
    TimezoneOption("America/Cuiaba", "Mato Grosso e Mato Grosso do Sul"),
    TimezoneOption("America/Manaus", "Amazonas, Rondônia e Roraima"),
    TimezoneOption("America/Rio_Branco", "Acre"),
    TimezoneOption("America/Noronha", "Fernando de Noronha"),
)

/** Converte um identificador IANA (ex.: "America/Sao_Paulo") no rótulo simples para a tela. */
fun timezoneLabel(zoneId: String): String {
    val clean = zoneId.trim()
    return BRAZIL_TIMEZONE_OPTIONS.firstOrNull { it.id == clean }?.label ?: "Outro: $clean"
}

/**
 * Monta a lista de opções para o cartão "Horário da agenda".
 * Se o fuso salvo não estiver entre os 5 do Brasil, inclui "Outro: {id}" ao fim.
 */
fun timezoneOptionsFor(savedZoneId: String): List<TimezoneOption> {
    val clean = savedZoneId.trim()
    if (clean.isEmpty() || BRAZIL_TIMEZONE_OPTIONS.any { it.id == clean }) {
        return BRAZIL_TIMEZONE_OPTIONS
    }
    return BRAZIL_TIMEZONE_OPTIONS + TimezoneOption(id = clean, label = "Outro: $clean")
}

/**
 * Monta as linhas do cartão "Como está o robô" usando apenas dados reais vindos do
 * [RobotStatus] e do diagnóstico local ([DiagnosticOutboxCounts] + restrição de bateria).
 *
 * `lastReplySentAtEpochMs` só entra quando a fonte trouxer um instante real (> 0); nunca inventa horário.
 */
fun buildFuncionamentoStatusLines(
    robot: RobotStatus?,
    outbox: DiagnosticOutboxCounts?,
    batteryRestricted: Boolean?,
    diagnosticFailed: Boolean = false,
    lastReplySentAtEpochMs: Long? = null,
    zone: ZoneId = ZoneId.of("America/Sao_Paulo"),
    dismissedConfirmations: Int = 0,
): List<FuncionamentoStatusLine> {
    val lines = ArrayList<FuncionamentoStatusLine>(6)

    val whatsappReady = robot != null &&
        robot.operationalConsent &&
        robot.notificationPermission &&
        robot.listenerConnected

    lines += when {
        robot == null -> FuncionamentoStatusLine(
            id = "robot",
            text = "Conferindo se o robô está ligado…",
            tone = FuncionamentoStatusTone.CHECKING,
        )
        !robot.androidSupported -> FuncionamentoStatusLine(
            id = "robot",
            text = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            tone = FuncionamentoStatusTone.ERROR,
        )
        robot.isActive -> FuncionamentoStatusLine(
            id = "robot",
            text = "Robô ligado",
            tone = FuncionamentoStatusTone.OK,
        )
        !robot.licensed -> FuncionamentoStatusLine(
            id = "robot",
            text = "Aparelho não ativado",
            tone = FuncionamentoStatusTone.ERROR,
        )
        !whatsappReady -> FuncionamentoStatusLine(
            id = "robot",
            text = "Robô desligado — falta configurar o WhatsApp",
            tone = FuncionamentoStatusTone.ERROR,
        )
        !robot.whatsappBusinessInstalled -> FuncionamentoStatusLine(
            id = "robot",
            text = "Robô desligado — falta o WhatsApp Business",
            tone = FuncionamentoStatusTone.ERROR,
        )
        else -> FuncionamentoStatusLine(
            id = "robot",
            text = "Robô pausado",
            tone = FuncionamentoStatusTone.ATTENTION,
        )
    }

    lines += when {
        robot == null -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Conferindo mensagens do WhatsApp…",
            tone = FuncionamentoStatusTone.CHECKING,
        )
        !robot.androidSupported -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Android 8 não permite resposta automática do robô",
            tone = FuncionamentoStatusTone.ERROR,
        )
        !whatsappReady -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Não está recebendo — abra Ligar o robô",
            tone = FuncionamentoStatusTone.ERROR,
        )
        !robot.whatsappBusinessInstalled -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Instale o WhatsApp Business para o robô responder",
            tone = FuncionamentoStatusTone.ERROR,
        )
        !robot.licensed -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Não está respondendo — ative o aparelho",
            tone = FuncionamentoStatusTone.ERROR,
        )
        else -> FuncionamentoStatusLine(
            id = "whatsapp",
            text = "Recebendo mensagens do WhatsApp",
            tone = FuncionamentoStatusTone.OK,
        )
    }

    lines += when {
        batteryRestricted == false -> FuncionamentoStatusLine(
            id = "battery",
            text = "Bateria liberada",
            tone = FuncionamentoStatusTone.OK,
        )
        batteryRestricted == true -> FuncionamentoStatusLine(
            id = "battery",
            text = "Bateria pode pausar o robô",
            tone = FuncionamentoStatusTone.ATTENTION,
        )
        diagnosticFailed || outbox != null -> FuncionamentoStatusLine(
            id = "battery",
            text = "Não foi possível conferir a bateria",
            tone = FuncionamentoStatusTone.ATTENTION,
        )
        else -> FuncionamentoStatusLine(
            id = "battery",
            text = "Conferindo a bateria…",
            tone = FuncionamentoStatusTone.CHECKING,
        )
    }

    lines += when {
        diagnosticFailed -> FuncionamentoStatusLine(
            id = "pending_replies",
            text = "Não foi possível conferir as respostas",
            tone = FuncionamentoStatusTone.ERROR,
        )
        outbox == null -> FuncionamentoStatusLine(
            id = "pending_replies",
            text = "Conferindo respostas…",
            tone = FuncionamentoStatusTone.CHECKING,
        )
        outbox.pending <= 0L -> FuncionamentoStatusLine(
            id = "pending_replies",
            text = "Nenhuma resposta esperando para sair",
            tone = FuncionamentoStatusTone.OK,
        )
        outbox.pending == 1L -> FuncionamentoStatusLine(
            id = "pending_replies",
            text = "1 resposta esperando para sair",
            tone = FuncionamentoStatusTone.ATTENTION,
        )
        else -> FuncionamentoStatusLine(
            id = "pending_replies",
            text = "${outbox.pending} respostas esperando para sair",
            tone = FuncionamentoStatusTone.ATTENTION,
        )
    }

    if (!diagnosticFailed && outbox != null && outbox.uncertain > 0L) {
        lines += FuncionamentoStatusLine(
            id = "uncertain_replies",
            text = if (outbox.uncertain == 1L) {
                "1 resposta precisa de conferência nas conversas"
            } else {
                "${outbox.uncertain} respostas precisam de conferência nas conversas"
            },
            tone = FuncionamentoStatusTone.ERROR,
        )
    }

    if (dismissedConfirmations > 0) {
        lines += FuncionamentoStatusLine(
            id = "dismissed_confirmations",
            text = if (dismissedConfirmations == 1) {
                "1 confirmação gravada na agenda não foi enviada — confira no WhatsApp"
            } else {
                "$dismissedConfirmations confirmações gravadas na agenda não foram enviadas — confira no WhatsApp"
            },
            tone = FuncionamentoStatusTone.ERROR,
        )
    }

    if (lastReplySentAtEpochMs != null && lastReplySentAtEpochMs > 0L) {
        val formattedTime = Instant.ofEpochMilli(lastReplySentAtEpochMs)
            .atZone(zone)
            .format(REPLY_TIME_FORMATTER)
        lines += FuncionamentoStatusLine(
            id = "last_reply",
            text = "Última resposta enviada às $formattedTime",
            tone = FuncionamentoStatusTone.OK,
        )
    }

    return lines
}

/** Formata a data/hora da última cópia ("Última cópia: 16/12 às 14:32") quando houver instante válido. */
fun formatLastBackupLabel(epochMs: Long?, zone: ZoneId = ZoneId.of("America/Sao_Paulo")): String? {
    if (epochMs == null || epochMs <= 0L) return null
    val formatted = Instant.ofEpochMilli(epochMs).atZone(zone).format(BACKUP_DATE_TIME_FORMATTER)
    return "Última cópia: $formatted"
}

/**
 * Linhas novas do cartão "Como está o robô" (spec A e D): os avisos no celular estão ligados? e quantas vezes o
 * celular parou o robô sem avisar (esta, por decisão da dona em 17/12, fica escondida nas Ferramentas de suporte). Ficam numa função à parte para [buildFuncionamentoStatusLines] seguir igual.
 *
 * `robot == null` (ainda lendo) não mostra a linha de avisos: nada de inventar estado. Sem contagem lida, nada de número.
 * O texto do contador é nosso (a spec só pede que apareça): troque aqui se a dona preferir outra frase.
 */
internal fun buildFuncionamentoAvisosLines(
    robot: RobotStatus?,
    stopped: StoppedWithoutWarningCounts?,
    zone: ZoneId = ZoneId.of("America/Sao_Paulo"),
): List<FuncionamentoStatusLine> {
    val lines = ArrayList<FuncionamentoStatusLine>(2)
    if (robot != null) {
        lines += when (val alerts = robot.effectiveAlertsState) {
            RobotAlertsState.Enabled -> FuncionamentoStatusLine(
                id = "alerts",
                text = "Avisos ligados: o celular te avisa se o robô parar",
                tone = FuncionamentoStatusTone.OK,
            )
            RobotAlertsState.StopAlertsOff -> FuncionamentoStatusLine(
                id = "alerts",
                text = ALERTS_OFF_TEXT,
                tone = FuncionamentoStatusTone.ATTENTION,
            )
            is RobotAlertsState.ChannelsOff -> FuncionamentoStatusLine(
                id = "alerts",
                text = blockedAlertsText(alerts.channelNames),
                tone = FuncionamentoStatusTone.ATTENTION,
            )
        }
    }
    if (stopped != null) {
        lines += if (stopped.total <= 0) {
            FuncionamentoStatusLine(
                id = STOPPED_WITHOUT_WARNING_LINE_ID,
                text = "O celular ainda não parou o robô sem avisar",
                tone = FuncionamentoStatusTone.OK,
            )
        } else {
            val times = if (stopped.total == 1) "1 vez" else "${stopped.total} vezes"
            val last = if (stopped.lastAt > 0L) {
                " (última em " + Instant.ofEpochMilli(stopped.lastAt).atZone(zone).format(BACKUP_DATE_TIME_FORMATTER) + ")"
            } else {
                ""
            }
            FuncionamentoStatusLine(
                id = STOPPED_WITHOUT_WARNING_LINE_ID,
                text = "O celular parou o robô sem avisar $times$last",
                tone = FuncionamentoStatusTone.ATTENTION,
            )
        }
    }
    return lines
}

/** Id da linha do contador "parou sem avisar": a tela a mostra dentro das Ferramentas de suporte, não no cartão principal. */
internal const val STOPPED_WITHOUT_WARNING_LINE_ID = "stopped_without_warning"

/** A frase aprovada para "os avisos estão desligados": a mesma no banner de Hoje e aqui. */
internal const val ALERTS_OFF_TEXT = "Avisos desligados: se o robô parar, você não fica sabendo."

/** Frase quando o aviso de parada continua ligado, mas um ou mais canais específicos foram desligados no celular. */
internal fun blockedAlertsText(channelNames: List<String>): String = when (channelNames.size) {
    0 -> ALERTS_OFF_TEXT
    1 -> "Um aviso está desligado no celular: ${channelNames[0]}"
    else -> "Avisos desligados no celular: ${channelNames.dropLast(1).joinToString(", ")} e ${channelNames.last()}"
}
