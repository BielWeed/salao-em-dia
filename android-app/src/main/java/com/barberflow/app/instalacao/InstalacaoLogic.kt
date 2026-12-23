package com.barberflow.app.instalacao

import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.conversationAttention
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem

/** Estado geral exibido no cartão-resumo do topo da Instalação e na linha Funcionamento. */
enum class InstallStatus { CHECKING, OK, ATTENTION }

/** Resumo puro da tela Instalação: título, frase explicativa e destino opcional que resolve o alerta. */
data class InstallSummary(
    val status: InstallStatus,
    val title: String,
    val detail: String,
    val actionDestination: Destination? = null,
) {
    /** Item da Instalação quando [actionDestination] aponta para [Destination.InstalacaoItem], ou `null`. */
    val actionItem: InstallItem?
        get() = (actionDestination as? Destination.InstalacaoItem)?.item
}

/** Id da linha "Bateria sem restrição" do checklist: ela abre o passo a passo da bateria. */
const val CHECKLIST_BATTERY_ID = "battery"
/** Id da linha "Ligar o robô" do checklist: ela abre o passo a passo "Ligar o robô do WhatsApp". */
const val CHECKLIST_ROBOT_ID = "robot"

/** Estado visual de cada requisito no checklist "Para o robô funcionar". */
enum class CheckState { OK, PENDING, CHECKING }

/** Uma linha do checklist "Para o robô funcionar", sempre ligada ao destino que resolve. */
data class ChecklistItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val state: CheckState,
    val target: Destination,
)

/** Estado derivado do interruptor "Robô ligado" (nunca aparece ligado quando inativo). */
data class RobotSwitchState(
    val checked: Boolean,
    val switchEnabled: Boolean,
    /** Verdadeiro quando `paused == false` mas outro sinal caiu: ainda permite pausar explicitamente. */
    val canForcePause: Boolean,
    val subtitle: String,
    val fixDestination: Destination?,
)

/** Contagem de conversas do WhatsApp separando ativas, pausadas (ou em atendimento humano) e sem vínculo. */
data class ConversationCounts(
    val active: Int,
    val paused: Int,
    val unlinked: Int,
) {
    val total: Int get() = active + paused + unlinked
}

/**
 * Resume o estado da Instalação em "Conferindo…", "Tudo certo" ou "Atenção".
 *
 * Regras:
 * - `robot == null` -> sempre "Conferindo…", nunca "Tudo certo".
 * - "Tudo certo" exige: `robot.isActive`, diagnóstico carregado sem erro, `outbox.uncertain == 0`,
 *   `outbox.unknown == 0` e `batteryRestricted == false`.
 * - `outbox.failed`, `pending`, `sent` e `cancelled` (inclusive falhas antigas do simulador) NÃO geram alerta.
 */
fun summarizeInstallation(
    robot: RobotStatus?,
    outbox: DiagnosticOutboxCounts?,
    batteryRestricted: Boolean?,
    diagnosticFailed: Boolean = false,
    dismissedConfirmations: Int = 0,
): InstallSummary {
    if (robot == null) {
        return InstallSummary(
            status = InstallStatus.CHECKING,
            title = "Conferindo…",
            detail = "Verificando o robô do WhatsApp e o aparelho.",
            actionDestination = null,
        )
    }

    if (!robot.androidSupported) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            actionDestination = null,
        )
    }

    if (!robot.licensed) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Ative este aparelho para o robô poder responder.",
            actionDestination = Destination.InstalacaoItem(InstallItem.ATIVACAO),
        )
    }

    if (!robot.notificationPermission) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Libere a permissão de notificações para o robô ver o WhatsApp. Toque para ver o passo a passo.",
            actionDestination = Destination.RoboGuia,
        )
    }

    if (!robot.listenerConnected) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Serviço de notificações desconectado. Toque para ver o passo a passo.",
            actionDestination = Destination.RoboGuia,
        )
    }

    if (!robot.operationalConsent) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Falta aceitar o termo do robô. Toque para ver o passo a passo.",
            actionDestination = Destination.RoboGuia,
        )
    }

    if (!robot.whatsappBusinessInstalled) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Instale o WhatsApp Business para o robô responder. Toque para ver o passo a passo.",
            actionDestination = Destination.RoboGuia,
        )
    }

    if (outbox != null && outbox.uncertain > 0L) {
        val message = if (outbox.uncertain == 1L) {
            "Há 1 resposta com resultado incerto. Confira a conversa e marque Já conferi em Funcionamento."
        } else {
            "Há ${outbox.uncertain} respostas com resultado incerto. Confira as conversas e marque Já conferi em Funcionamento."
        }
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = message,
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (dismissedConfirmations > 0) {
        val message = if (dismissedConfirmations == 1) {
            "Há 1 confirmação gravada na agenda que não foi enviada. Confira a conversa e marque Já conferi em Funcionamento."
        } else {
            "Há $dismissedConfirmations confirmações gravadas na agenda que não foram enviadas. Confira as conversas e marque Já conferi em Funcionamento."
        }
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = message,
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (outbox != null && outbox.unknown > 0L) {
        val message = if (outbox.unknown == 1L) {
            "Há 1 registro de resposta não reconhecido. Veja em Funcionamento."
        } else {
            "Há ${outbox.unknown} registros de resposta não reconhecidos. Veja em Funcionamento."
        }
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = message,
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (robot.paused) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Robô desligado. Ligue a chave abaixo para responder no WhatsApp.",
            actionDestination = null,
        )
    }

    if (diagnosticFailed) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Não foi possível consultar o diagnóstico. Abra Funcionamento para atualizar.",
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (outbox == null) {
        return InstallSummary(
            status = InstallStatus.CHECKING,
            title = "Conferindo…",
            detail = "Verificando respostas e funcionamento deste aparelho.",
            actionDestination = null,
        )
    }

    if (outbox.uncertain < 0L || outbox.unknown < 0L) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Diagnóstico inconsistente. Abra Funcionamento para atualizar.",
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (batteryRestricted == true) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "A bateria está com restrição e pode parar o robô em segundo plano.",
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    if (batteryRestricted == null) {
        return InstallSummary(
            status = InstallStatus.ATTENTION,
            title = "Atenção",
            detail = "Não foi possível conferir a bateria. Veja em Funcionamento.",
            actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    return InstallSummary(
        status = InstallStatus.OK,
        title = "Tudo certo",
        detail = "Robô ativo no WhatsApp e aparelho sem alertas.",
        actionDestination = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
    )
}

/**
 * Mostra o cartão-resumo no topo da Instalação somente quando há alerta que não é a ativação
 * (que já aparece como primeiro item do checklist).
 */
internal fun shouldShowSummaryCard(summary: InstallSummary): Boolean =
    summary.status == InstallStatus.ATTENTION && summary.actionItem != InstallItem.ATIVACAO

/**
 * Monta os 3 itens reais do checklist "Para o robô funcionar" (um por tela: Ativação, Ligar o robô e Bateria).
 * Cada título mostra a ação quando pendente, o fato quando ok e um rótulo neutro enquanto confere.
 */
fun buildChecklistItems(
    robot: RobotStatus?,
    batteryRestricted: Boolean?,
    diagnosticFailed: Boolean = false,
): List<ChecklistItem> = listOf(
    ChecklistItem(
        id = "licensed",
        title = when {
            robot == null -> "Ativação do aparelho"
            robot.licensed -> "Aparelho ativado"
            else -> "Ativar o aparelho"
        },
        subtitle = when {
            robot == null -> "Conferindo ativação…"
            robot.licensed -> "Código de ativação aceito"
            else -> "Informe o código de ativação"
        },
        state = when {
            robot == null -> CheckState.CHECKING
            robot.licensed -> CheckState.OK
            else -> CheckState.PENDING
        },
        target = Destination.InstalacaoItem(InstallItem.ATIVACAO),
    ),
    buildRobotChecklistItem(robot),
    ChecklistItem(
        id = CHECKLIST_BATTERY_ID,
        title = when {
            batteryRestricted == false -> "Bateria sem restrição"
            batteryRestricted == true || diagnosticFailed -> "Liberar a bateria"
            else -> "Bateria do aparelho"
        },
        subtitle = when {
            batteryRestricted == false -> "Livre em segundo plano"
            batteryRestricted == true -> "Otimização ativa · pode pausar"
            diagnosticFailed -> "Não foi possível conferir"
            else -> "Conferindo otimização de bateria…"
        },
        state = when {
            batteryRestricted == false -> CheckState.OK
            batteryRestricted == true || diagnosticFailed -> CheckState.PENDING
            else -> CheckState.CHECKING
        },
        target = Destination.Bateria,
    ),
)

private fun buildRobotChecklistItem(robot: RobotStatus?): ChecklistItem {
    if (robot == null) {
        return ChecklistItem(
            id = CHECKLIST_ROBOT_ID,
            title = "Ligar o robô",
            subtitle = "Conferindo…",
            state = CheckState.CHECKING,
            target = Destination.RoboGuia,
        )
    }

    if (!robot.androidSupported) {
        return ChecklistItem(
            id = CHECKLIST_ROBOT_ID,
            title = "Robô indisponível neste Android",
            subtitle = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            state = CheckState.PENDING,
            target = Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
        )
    }

    val allOk = robot.notificationPermission &&
        robot.listenerConnected &&
        robot.operationalConsent &&
        robot.whatsappBusinessInstalled
    if (allOk) {
        return ChecklistItem(
            id = CHECKLIST_ROBOT_ID,
            title = if (robot.isActive) "Robô ligado" else "Robô pronto para ligar",
            subtitle = "Notificações liberadas, serviço conectado e termo aceito",
            state = CheckState.OK,
            target = Destination.RoboGuia,
        )
    }

    val onlyMissingWhatsAppBusiness = robot.operationalConsent &&
        robot.notificationPermission &&
        robot.listenerConnected &&
        !robot.whatsappBusinessInstalled
    val onlyListenerDisconnected = robot.operationalConsent && robot.notificationPermission && !robot.listenerConnected
    val subtitle = when {
        onlyMissingWhatsAppBusiness -> "Instale o WhatsApp Business para o robô responder"
        onlyListenerDisconnected -> "Serviço desconectado · toque para ver o passo a passo"
        else -> {
            val missing = buildList(3) {
                if (!robot.operationalConsent) add("aceitar o termo")
                if (!robot.notificationPermission) add("liberar as notificações")
                if (!robot.listenerConnected) add("conectar o serviço")
            }
            "Falta: ${formatPendingList(missing)}"
        }
    }

    return ChecklistItem(
        id = CHECKLIST_ROBOT_ID,
        title = "Ligar o robô",
        subtitle = subtitle,
        state = CheckState.PENDING,
        target = Destination.RoboGuia,
    )
}

private fun formatPendingList(items: List<String>): String = when (items.size) {
    0 -> ""
    1 -> items[0]
    else -> items.dropLast(1).joinToString(", ") + " e " + items.last()
}

/**
 * Regras do interruptor "Robô ligado":
 * - Nunca aparece ligado (`checked = true`) se qualquer requisito estiver pendente ou se `robot == null`.
 * - Desligar é sempre permitido (via Switch quando ativo, ou via `canForcePause` se `paused == false`
 *   mas algum sinal caiu).
 * - Ligar só é habilitado quando licença + permissão de notificações + consentimento estão ok.
 */
fun evaluateRobotSwitch(robot: RobotStatus?): RobotSwitchState {
    if (robot == null) {
        return RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = false,
            subtitle = "Conferindo o estado do robô…",
            fixDestination = null,
        )
    }

    if (!robot.androidSupported) {
        return RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = !robot.paused,
            subtitle = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            fixDestination = null,
        )
    }

    if (robot.isActive) {
        return RobotSwitchState(
            checked = true,
            switchEnabled = true,
            canForcePause = false,
            subtitle = "Responde quem escrever",
            fixDestination = null,
        )
    }

    if (!robot.paused) {
        return when {
            !robot.licensed -> RobotSwitchState(
                checked = false,
                switchEnabled = false,
                canForcePause = true,
                subtitle = "Ative o aparelho para o robô voltar a responder",
                fixDestination = Destination.InstalacaoItem(InstallItem.ATIVACAO),
            )
            !robot.notificationPermission -> RobotSwitchState(
                checked = false,
                switchEnabled = false,
                canForcePause = true,
                subtitle = "Libere as notificações · toque para ver o passo a passo",
                fixDestination = Destination.RoboGuia,
            )
            !robot.operationalConsent -> RobotSwitchState(
                checked = false,
                switchEnabled = false,
                canForcePause = true,
                subtitle = "Aceite o termo do robô · toque para ver o passo a passo",
                fixDestination = Destination.RoboGuia,
            )
            !robot.whatsappBusinessInstalled -> RobotSwitchState(
                checked = false,
                switchEnabled = false,
                canForcePause = true,
                subtitle = "Instale o WhatsApp Business para o robô responder",
                fixDestination = Destination.RoboGuia,
            )
            else -> RobotSwitchState(
                checked = false,
                switchEnabled = false,
                canForcePause = true,
                subtitle = "Serviço desconectado · toque para ver o passo a passo",
                fixDestination = Destination.RoboGuia,
            )
        }
    }

    val prerequisitesMet = podeLigarRobo(
        termoAceito = robot.operationalConsent,
        notificacoesLiberadas = robot.notificationPermission,
        licencaAtiva = robot.licensed,
        whatsappBusinessInstalado = robot.whatsappBusinessInstalled,
        androidSuportado = robot.androidSupported,
    )
    if (prerequisitesMet) {
        return if (robot.listenerConnected) {
            RobotSwitchState(
                checked = false,
                switchEnabled = true,
                canForcePause = false,
                subtitle = "Desligado · toque para ligar o robô",
                fixDestination = null,
            )
        } else {
            RobotSwitchState(
                checked = false,
                switchEnabled = true,
                canForcePause = false,
                subtitle = "Desligado · serviço desconectado · toque para ver o passo a passo",
                fixDestination = Destination.RoboGuia,
            )
        }
    }

    return when {
        !robot.licensed -> RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = false,
            subtitle = "Ative o aparelho para poder ligar",
            fixDestination = Destination.InstalacaoItem(InstallItem.ATIVACAO),
        )
        !robot.notificationPermission -> RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = false,
            subtitle = "Libere as notificações · toque para ver o passo a passo",
            fixDestination = Destination.RoboGuia,
        )
        !robot.operationalConsent -> RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = false,
            subtitle = "Aceite o termo do robô · toque para ver o passo a passo",
            fixDestination = Destination.RoboGuia,
        )
        else -> RobotSwitchState(
            checked = false,
            switchEnabled = false,
            canForcePause = false,
            subtitle = "Instale o WhatsApp Business para o robô responder",
            fixDestination = Destination.RoboGuia,
        )
    }
}

/** Usa a mesma regra de [conversationAttention] para contar ativas, pausadas e sem vínculo (ignorando bloqueadas). */
fun summarizeConversations(
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    now: Long = System.currentTimeMillis(),
): ConversationCounts {
    val (unlinked, paused) = conversationAttention(bindings, sessions, now)
    val unblocked = bindings.count { !it.blocked }
    val active = (unblocked - unlinked - paused).coerceAtLeast(0)
    return ConversationCounts(active = active, paused = paused, unlinked = unlinked)
}

/** Ex.: "2 ativas · 1 pausada · 1 sem vínculo", ou "Nenhuma conversa ainda" quando tudo é zero. */
fun formatConversationCounts(counts: ConversationCounts): String {
    if (counts.total == 0) return "Nenhuma conversa ainda"
    val parts = ArrayList<String>(3)
    if (counts.active > 0) parts += if (counts.active == 1) "1 ativa" else "${counts.active} ativas"
    if (counts.paused > 0) parts += if (counts.paused == 1) "1 pausada" else "${counts.paused} pausadas"
    if (counts.unlinked > 0) parts += "${counts.unlinked} sem vínculo"
    return parts.joinToString(" · ")
}

const val FUNCIONAMENTO_DEFAULT_SUBTITLE = "Diagnóstico e fuso horário"
const val FUNCIONAMENTO_TIMEZONE_MISMATCH_SUBTITLE =
    "O celular e a agenda estão em horários diferentes. Toque aqui para conferir."

data class FuncionamentoRowPresentation(
    val subtitle: String,
    val status: InstallStatus,
    val trailingLabel: String,
)

fun funcionamentoStatusLabel(summary: InstallSummary): String = when (summary.status) {
    InstallStatus.OK -> "Tudo certo"
    InstallStatus.CHECKING -> "Conferindo…"
    InstallStatus.ATTENTION -> "Atenção"
}

/** Quando o fuso do celular no Brasil difere do salvo, a linha Funcionamento chama atenção para conferência. */
fun funcionamentoRowPresentation(
    summary: InstallSummary,
    timezoneMismatch: Boolean,
): FuncionamentoRowPresentation = if (timezoneMismatch) {
    FuncionamentoRowPresentation(
        subtitle = FUNCIONAMENTO_TIMEZONE_MISMATCH_SUBTITLE,
        status = InstallStatus.ATTENTION,
        trailingLabel = "Atenção",
    )
} else {
    FuncionamentoRowPresentation(
        subtitle = FUNCIONAMENTO_DEFAULT_SUBTITLE,
        status = summary.status,
        trailingLabel = funcionamentoStatusLabel(summary),
    )
}

fun activationStatusSubtitle(robot: RobotStatus?): String = when {
    robot == null -> "Conferindo ativação…"
    robot.licensed -> "Código de ativação aceito"
    else -> "Ativação pendente neste aparelho"
}
