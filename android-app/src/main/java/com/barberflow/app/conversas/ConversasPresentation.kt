package com.barberflow.app.conversas

import androidx.compose.ui.graphics.Color
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.conversationDisplayState
import com.barberflow.app.messaging.sharedClientIds
import java.text.Normalizer
import java.util.Locale

private val CONVERSAS_LOCALE: Locale = Locale.forLanguageTag("pt-BR")

private const val MIN_PLAUSIBLE_EPOCH_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 86_400_000L
private const val MONTH_MS = 30L * DAY_MS
private const val MAX_CLOCK_SKEW_MS = 5L * MINUTE_MS

internal const val BLOCK_CONFIRMATION_MESSAGE =
    "O robô não vai mais responder essa pessoa. Você pode desbloquear depois."

internal const val SHARED_CLIENT_CARD_MESSAGE =
    "Duas conversas estão no mesmo cliente. Toque em ⋮ e escolha \"Separar\" numa delas."

/** Par de cores (fundo suave + inicial forte, contraste alto) para o avatar de cada contato. */
internal data class AvatarColorPair(
    val container: Color,
    val content: Color,
)

/** Paleta harmônica com o BarberTheme para diferenciar visualmente os contatos por nome. */
internal val CONVERSAS_AVATAR_PALETTE: List<AvatarColorPair> = listOf(
    AvatarColorPair(container = Color(0xFFF8E6EC), content = Color(0xFF6E2440)), // rosa vinho suave
    AvatarColorPair(container = Color(0xFFDFF0E6), content = Color(0xFF1E6B47)), // verde sálvia
    AvatarColorPair(container = Color(0xFFE1ECF7), content = Color(0xFF1E4E79)), // azul ardósia
    AvatarColorPair(container = Color(0xFFF7EBDC), content = Color(0xFF6E4810)), // champanhe dourado
    AvatarColorPair(container = Color(0xFFF0E4F5), content = Color(0xFF5D2D75)), // ameixa suave
    AvatarColorPair(container = Color(0xFFDCF0EE), content = Color(0xFF145B56)), // petróleo
    AvatarColorPair(container = Color(0xFFE6E6F7), content = Color(0xFF3B387A)), // lavanda índigo
    AvatarColorPair(container = Color(0xFFEAEFD8), content = Color(0xFF475B16)), // oliva
)

/** Contagem exibida no resumo de 3 números lado a lado no topo das Conversas (ignora bloqueados). */
internal data class ConversasSummaryCounts(
    val robotActive: Int = 0,
    val ownerTookOver: Int = 0,
    val needsYou: Int = 0,
)

/** Tom visual do cartão do interruptor principal "Robô respondendo". */
internal enum class RobotHeaderTone { CHECKING, ON, PAUSED, ATTENTION }

/** Texto de estado e visibilidade do botão do passo a passo no cartão principal. */
internal data class RobotHeaderStatus(
    val statusText: String,
    val tone: RobotHeaderTone,
    val showSetupButton: Boolean,
)

/** Estado derivado do interruptor principal em Conversas: nunca fica habilitado sem pré-requisitos. */
internal data class RobotMasterSwitchState(
    val robotOn: Boolean,
    val switchEnabled: Boolean,
    /** Verdadeiro quando `paused == false` mas faltam pré-requisitos: mostra botão explícito "Pausar robô agora". */
    val canForcePause: Boolean,
)

internal fun evaluateConversationsRobotSwitch(
    consent: Boolean,
    permission: Boolean,
    licensed: Boolean,
    paused: Boolean,
    serviceBound: Boolean = true,
    statusRead: Boolean = true,
    whatsappBusinessInstalled: Boolean = true,
    androidSupported: Boolean = true,
): RobotMasterSwitchState {
    if (!statusRead) {
        return RobotMasterSwitchState(
            robotOn = false,
            switchEnabled = false,
            canForcePause = false,
        )
    }
    val prerequisitesMet = androidSupported && consent && permission && licensed && whatsappBusinessInstalled
    val isActive = !paused && prerequisitesMet && serviceBound
    return RobotMasterSwitchState(
        robotOn = isActive,
        switchEnabled = if (!paused) isActive else prerequisitesMet,
        canForcePause = !paused && !isActive,
    )
}

/** Extrai a inicial maiúscula (pt-BR) para o avatar circular; retorna "?" se não houver letra ou dígito. */
internal fun avatarInitial(name: String): String {
    val normalized = Normalizer.normalize(name, Normalizer.Form.NFC)
    var index = 0
    while (index < normalized.length) {
        val codePoint = Character.codePointAt(normalized, index)
        if (Character.isLetterOrDigit(codePoint)) {
            return String(Character.toChars(codePoint)).uppercase(CONVERSAS_LOCALE)
        }
        index += Character.charCount(codePoint)
    }
    return "?"
}

/**
 * Índice determinístico na paleta de cores a partir do nome (insensível a maiúsculas e espaços extras).
 * Sempre devolve um índice válido em `0 until paletteSize`.
 */
internal fun avatarColorIndex(
    name: String,
    paletteSize: Int = CONVERSAS_AVATAR_PALETTE.size,
): Int {
    require(paletteSize > 0) { "paletteSize deve ser positivo" }
    val normalized = name.trim().lowercase(CONVERSAS_LOCALE)
    var hash = 0
    for (ch in normalized) {
        hash = hash * 31 + ch.code
    }
    return (hash and 0x7fffffff) % paletteSize
}

/** Cor estável do avatar para um nome. */
internal fun avatarColorsFor(name: String): AvatarColorPair =
    CONVERSAS_AVATAR_PALETTE[avatarColorIndex(name, CONVERSAS_AVATAR_PALETTE.size)]

/**
 * Formata quanto tempo faz desde a última mensagem observada ("Última mensagem há 5 min").
 * Retorna `null` quando não há timestamp válido (zero, negativo, futuro absurdo ou valor sintético antigo).
 */
internal fun formatLastMessageRelative(lastSeenAtMs: Long, nowMs: Long): String? {
    if (lastSeenAtMs <= 0L || nowMs <= 0L) return null
    if (nowMs >= MIN_PLAUSIBLE_EPOCH_MS && lastSeenAtMs < MIN_PLAUSIBLE_EPOCH_MS) return null
    val diffMs = nowMs - lastSeenAtMs
    if (diffMs < -MAX_CLOCK_SKEW_MS) return null
    return when {
        diffMs < MINUTE_MS -> "Última mensagem agora"
        diffMs < HOUR_MS -> "Última mensagem há ${diffMs / MINUTE_MS} min"
        diffMs < DAY_MS -> "Última mensagem há ${diffMs / HOUR_MS} h"
        diffMs < 2L * DAY_MS -> "Última mensagem ontem"
        diffMs < MONTH_MS -> "Última mensagem há ${diffMs / DAY_MS} dias"
        else -> {
            val months = diffMs / MONTH_MS
            when {
                months <= 1L -> "Última mensagem há 1 mês"
                months < 12L -> "Última mensagem há $months meses"
                else -> null
            }
        }
    }
}

/** Conta as conversas ativas nos 3 estados exibidos no resumo; bloqueadas ficam de fora. */
internal fun summarizeConversationStates(
    bindings: List<MessagingBindingEntity>,
    sessionsByConversation: Map<String, ConversationSessionEntity>,
    now: Long = System.currentTimeMillis(),
): ConversasSummaryCounts {
    val sharedClients = sharedClientIds(bindings)
    var robotActive = 0
    var ownerTookOver = 0
    var needsYou = 0
    for (binding in bindings) {
        when (conversationDisplayState(binding, sessionsByConversation[binding.conversationId], sharedClients, now)) {
            ConversationDisplayState.ROBOT_ACTIVE -> robotActive++
            ConversationDisplayState.OWNER_TOOK_OVER -> ownerTookOver++
            ConversationDisplayState.NEEDS_YOU -> needsYou++
            ConversationDisplayState.BLOCKED -> Unit
        }
    }
    return ConversasSummaryCounts(
        robotActive = robotActive,
        ownerTookOver = ownerTookOver,
        needsYou = needsYou,
    )
}

/** Deriva a frase de estado e se deve mostrar o botão do passo a passo "Ligar o robô" no cartão do topo. */
internal fun robotHeaderStatus(
    consent: Boolean,
    permission: Boolean,
    licensed: Boolean,
    paused: Boolean,
    serviceBound: Boolean,
    statusRead: Boolean = true,
    whatsappBusinessInstalled: Boolean = true,
    androidSupported: Boolean = true,
): RobotHeaderStatus {
    if (!statusRead) {
        return RobotHeaderStatus(
            statusText = "Conferindo…",
            tone = RobotHeaderTone.CHECKING,
            showSetupButton = false,
        )
    }
    if (!androidSupported) {
        return RobotHeaderStatus(
            statusText = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            tone = RobotHeaderTone.ATTENTION,
            showSetupButton = false,
        )
    }
    val prerequisitesMet = consent && permission && licensed && whatsappBusinessInstalled
    if (!prerequisitesMet) {
        val reason = when {
            !consent && !permission -> "Termine o passo a passo “Ligar o robô”."
            !permission -> "Falta liberar as notificações no passo a passo."
            !consent -> "Falta aceitar o termo no passo a passo “Ligar o robô”."
            !licensed -> "Falta ativar este aparelho na Instalação."
            else -> "Instale o WhatsApp Business para o robô responder."
        }
        return RobotHeaderStatus(
            statusText = reason,
            tone = RobotHeaderTone.ATTENTION,
            showSetupButton = true,
        )
    }
    val robotOn = !paused
    return when {
        robotOn && serviceBound -> RobotHeaderStatus(
            statusText = "Respondendo quem escrever",
            tone = RobotHeaderTone.ON,
            showSetupButton = false,
        )
        robotOn -> RobotHeaderStatus(
            statusText = "Serviço de notificações desconectado.",
            tone = RobotHeaderTone.ATTENTION,
            showSetupButton = true,
        )
        else -> RobotHeaderStatus(
            statusText = "Pausado — ninguém recebe resposta",
            tone = RobotHeaderTone.PAUSED,
            showSetupButton = !serviceBound,
        )
    }
}

private val INVISIBLE_AND_BIDI_CHARS =
    Regex("[\\u00AD\\u061C\\u200B\\u200C\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2063\\u2066-\\u2069\\uFEFF\\u0000-\\u0008\\u000E-\\u001F\\u007F-\\u0084\\u0086-\\u009F]+")

private val CONTROL_WHITESPACE = Regex("[\\t\\n\\u000B\\u000C\\r\\u0085\\u2028\\u2029]+")

private fun isTrimmedSpace(c: Char): Boolean =
    c.isWhitespace() || Character.isSpaceChar(c) || c <= '\u0020'

private fun sanitizeDisplayName(value: String): String =
    CONTROL_WHITESPACE.replace(INVISIBLE_AND_BIDI_CHARS.replace(value, ""), " ").trim(::isTrimmedSpace)

private fun isIgnoredDisplayNameProbeCodePoint(cp: Int): Boolean =
    cp == 0x200D ||
        cp in 0xFE00..0xFE0F || // inclui \uFE0E e \uFE0F
        cp == 0x20E3 ||
        cp == 0x034F ||
        cp in 0x115F..0x1160 ||
        cp in 0x17B4..0x17B5 ||
        cp == 0x180E ||
        cp == 0x2800 ||
        cp == 0x3164 ||
        cp == 0xFFA0 ||
        cp in 0x2061..0x2064 ||
        Character.getType(cp) == Character.FORMAT.toInt() // inclui tags Unicode suplementares U+E0000..U+E007F e demais Cf

private fun stripProbeInvisibleCodePoints(value: String): String = buildString(value.length) {
    var i = 0
    while (i < value.length) {
        val cp = Character.codePointAt(value, i)
        val count = Character.charCount(cp)
        if (!isIgnoredDisplayNameProbeCodePoint(cp)) {
            append(value, i, i + count)
        }
        i += count
    }
}

private fun readableDisplayNameOrNull(value: String): String? {
    val sanitized = sanitizeDisplayName(value)
    val probe = stripProbeInvisibleCodePoints(sanitized).trim(::isTrimmedSpace)
    return sanitized.takeUnless { probe.isEmpty() || probe.startsWith("wa:", ignoreCase = true) }
}

/** Nome legível exibido no cartão, garantindo que nenhum código técnico (`wa:...`) ou marca invisível/bidi vaze para a tela. */
internal fun safeConversationName(conversation: MessagingBindingEntity, client: ClientEntity?): String =
    client?.takeIf { it.nameConfirmed }?.name?.let(::readableDisplayNameOrNull)
        ?: readableDisplayNameOrNull(conversation.displayLabel)
        ?: client?.name?.let(::readableDisplayNameOrNull)
        ?: "Contato"

/** Nome do contato observado no WhatsApp (com fallback seguro caso o rótulo esteja vazio, só com marcas invisíveis ou técnico). */
internal fun safeContactName(conversation: MessagingBindingEntity, client: ClientEntity?): String =
    readableDisplayNameOrNull(conversation.displayLabel)
        ?: client?.name?.let(::readableDisplayNameOrNull)
        ?: "Contato"

/** Nome legível do cadastro de cliente para mensagens de confirmação. */
internal fun safeClientName(client: ClientEntity?): String =
    client?.name?.let(::readableDisplayNameOrNull)
        ?: "atual"

/** Título da confirmação antes de bloquear uma conversa. */
internal fun blockConfirmationTitle(name: String): String = "Bloquear $name?"

/** Título da confirmação antes de separar uma conversa do cadastro de cliente atual. */
internal fun separateConfirmationTitle(contactName: String, clientName: String): String =
    "Separar $contactName do cadastro $clientName?"

/** Explicação exibida na confirmação antes de separar uma conversa do cadastro de cliente atual. */
internal fun separateConfirmationMessage(clientName: String): String =
    "Os horários continuam no cadastro $clientName. Na próxima mensagem, o robô pergunta o nome dessa pessoa e cria um cadastro novo para ela."

/** Subtítulo da seção recolhida "Bloqueados". */
internal fun blockedCountSubtitle(count: Int): String =
    if (count == 1) "1 pessoa bloqueada" else "$count pessoas bloqueadas"
