package com.barberflow.app.conversation

import androidx.room.withTransaction
import com.barberflow.app.agenda.FreeSlotsIndex
import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.contatos.stripIgnoredNameProbeCodePoints
import com.barberflow.app.data.*
import com.barberflow.app.domain.performs
import com.barberflow.app.messaging.FUTURE_GENERATION_TOLERANCE_MS
import com.barberflow.app.messaging.truncateWithEllipsis
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Collections
import java.util.Locale
import java.util.UUID

/** O que o robô fez com um horário de verdade (para avisar o dono no celular depois da gravação). */
enum class BookingChangeKind { BOOKED, CANCELLED, RESCHEDULED }

/**
 * Um agendamento que o robô acabou de criar, cancelar ou remarcar. Só existe quando a loja realmente mudou
 * (nunca num COMPLETE que apenas carrega a reserva anterior). [previousStartsAtEpochMs] é o início ANTES da mudança
 * (cancelar e remarcar), lido antes de gravar.
 */
data class BookingChange(
    val kind: BookingChangeKind,
    val appointmentId: String,
    val previousStartsAtEpochMs: Long? = null,
)

data class ProcessResult(
    val session: Session,
    val reply: String? = null,
    val duplicate: Boolean = false,
    val bookingId: String? = null,
    val outboxId: String? = null,
    val unrecognizedInput: Boolean = false,
    /** O cliente pediu um atendente nesta mensagem (transição para HUMAN). Só no robô de verdade. */
    val humanRequested: Boolean = false,
    /** Mudança real de agendamento nesta mensagem. Só no robô de verdade. */
    val bookingChange: BookingChange? = null,
    /** O robô desistiu na 3ª mensagem não entendida (transição para HUMAN). Só no robô de verdade. */
    val robotGaveUp: Boolean = false,
    /** Tomou o lugar de uma resposta que ainda não tinha saído e já contava no freio de 3 mensagens: não conta de novo. */
    val aheadOfQueue: Boolean = false,
)

private val REJECTED_NAME_PREFIXES = listOf(
    "menu", "voltar", "sair", "cancelar", "agendar", "marcar", "remarcar", "reagendar", "mudar", "muda", "trocar", "troca", "alterar", "passar", "adiar", "horario",
    "atendente", "falar", "reiniciar", "agendamentos", "meus agendamentos", "consultar", "confirmar", "inicio",
    "quero", "queria", "gostaria", "preciso",
    "oi", "ola", "opa", "eai", "e ai",
    "bom dia", "boa tarde", "boa noite", "tudo bem",
    "obrigado", "obrigada", "valeu",
    "sim", "nao", "ok",
    // "Oi, minha linda" fala com o salão. "Linda" e "Flor" sozinhos são nomes.
    "minha linda", "meu lindo", "minha querida", "meu querido", "minha flor", "meu amor", "meu bem", "meu anjo", "minha amiga", "meu amigo",
)

private val PEOPLE_ADDRESSED = setOf("amiga", "amigo", "gente", "pessoal", "menina", "meninas", "moca", "moco", "todos", "todas", "a todos", "a todas", "sumida", "sumido")

/** Voto de festa na resposta à pergunta do nome ("Feliz ano novo!"). "Feliz" ou "Natal" sozinhos podem ser sobrenome. */
private val HOLIDAY_WISH = Regex("""\b(?:feliz (?:ano|novo ano|virada|natal|pascoa|aniversario|dia)|(?:boas|otimas) festas|boas entradas|(?:bom|abencoado) natal|(?:bom|otimo|prospero) ano|boa virada)\b""")

/** Serviços que a cliente escreve no lugar do nome, sem acento ("As unhas", "Uma escova"). "Corte Real" é sobrenome e "Pê" é apelido. */
private const val SERVICE_WORDS = "(?:(?:uma?|as|os|minhas?|meu) )?(?:" +
    "corte(?![ -]real\\b)|cortar|barba|cabelos?|lavar|sobrancelhas?|design(?:er)?|manutencao|" +
    "unhas?|maos?|pes|pe e (?:a )?maos?|(?:fazer|so|meu|o) pe|manicure|pedicure|esmaltacao|alongamento|francesinha|banho de gel|fibra|blindagem|" +
    "escova|escovar|progressiva|botox|selagem|alisamento|hidratacao|penteado|mechas|luzes|morena iluminada|" +
    "tintura|coloracao|pintar|retoque|reconstrucao|cronograma|" +
    "depilacao|depilar|buco|cilios|extensao de|lash|volume|maquiagem|make|limpeza de pele|massagem)"

/**
 * Começo de quem ignora a pergunta do nome e já diz o que quer ("Corte e barba", "Tem horário hoje"). Só o COMEÇO e só a palavra
 * inteira: "João Barba", "Maria Beleza" e "Corte Real" são nomes. "Terça", "Quinta" e "Domingo" sozinhos também podem ser.
 */
private val NOT_A_NAME_START = Regex(
    "^(?:(?:(?:so|um|fazer) )*(?:[ao] )?(?:$SERVICE_WORDS)|eu|ja|cliente|horarios|agendamento|encaixe|posso|" +
        "tem|vagas?|pode|da (?:pra|para)|hoje|amanha|agora|sabado|segunda|quarta|sexta|(?:terca|quinta)[ -]feira|" +
        "(?:na|no) (?:segunda|terca|quarta|quinta|sexta|sabado|domingo)|(?:pra|pro|para) \\S+|(?:(?:de|a|pela) )?(?:manha|tarde|noite)|depois|mais tarde|" +
        "quanto|qual|quando|onde|que|como|aceita|precos?|valor(?:es)?|tabela|endereco|" +
        "fala (?:ai|mano|irmao|chefe|parceiro|amigo|meu)|salve|tudo|beleza|blz|vlw|oi{2,}|oi+e+|k{3,}|ta)\\b",
)

private val CURLY_APOSTROPHES = Regex("[\u2018\u2019\u00B4`]")
private val COMBINING_MARKS = Regex("\\p{M}+")

private val INTRO_NAME_PHRASES: List<List<String>> = listOf(
    listOf("pode", "me", "chamar", "de"),
    listOf("pode", "chamar", "de"),
    listOf("o", "meu", "nome", "e"),
    listOf("meu", "nome", "e"),
    listOf("eu", "me", "chamo"),
    listOf("eu", "sou", "o"),
    listOf("eu", "sou", "a"),
    listOf("aqui", "e", "o"),
    listOf("aqui", "e", "a"),
    listOf("me", "chamo"),
    listOf("eu", "chamo"),
    listOf("chamo"),
    listOf("eu", "sou"),
    listOf("sou", "o"),
    listOf("sou", "a"),
    listOf("aqui", "e"),
    listOf("e", "o"),
    listOf("e", "a"),
    listOf("sou"),
)

private fun isEdgeNoiseCodePoint(cp: Int): Boolean {
    if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85) return true
    if (cp == '!'.code || cp == '.'.code || cp == ','.code || cp == ';'.code ||
        cp == ':'.code || cp == '~'.code || cp == '*'.code || cp == '_'.code ||
        cp == '-'.code || cp == '\''.code
    ) return true
    if (cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0x200E || cp == 0x200F ||
        cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0xFEFF ||
        cp == 0x20E3 || cp in 0xFE00..0xFE0F || cp in 0xE0020..0xE007F
    ) return true
    return when (Character.getType(cp)) {
        Character.OTHER_SYMBOL.toInt(),
        Character.MODIFIER_SYMBOL.toInt(),
        Character.MATH_SYMBOL.toInt(),
        Character.CURRENCY_SYMBOL.toInt(),
        -> true
        else -> false
    }
}

private fun trimEdgeNoise(text: String): String {
    var start = 0
    var end = text.length
    while (start < end) {
        val cp = Character.codePointAt(text, start)
        if (!isEdgeNoiseCodePoint(cp)) break
        start += Character.charCount(cp)
    }
    while (end > start) {
        val cp = Character.codePointBefore(text, end)
        if (!isEdgeNoiseCodePoint(cp)) break
        end -= Character.charCount(cp)
    }
    return text.substring(start, end)
}

private fun stripAccentsLower(text: String): String =
    Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")

private val LEADING_GREETING_PHRASES: List<List<String>> = listOf(
    listOf("bom", "dia"),
    listOf("boa", "tarde"),
    listOf("boa", "noite"),
    listOf("e", "ai"),
    listOf("eai"),
    listOf("ola"),
    listOf("opa"),
    listOf("oi"),
)

private val LEADING_GREETING_PUNCT_SPLIT =
    Regex("^(?iu)(bom\\s+dia|boa\\s+tarde|boa\\s+noite|e\\s+a[ií]|eai|ol[aá]|opa|oi)([,;:.!]+)(\\S)")

private fun stripLeadingGreeting(text: String): String {
    val separated = LEADING_GREETING_PUNCT_SPLIT.replace(text, "$1$2 $3")
    val tokens = separated.split(" ")
    for (phrase in LEADING_GREETING_PHRASES) {
        if (tokens.size <= phrase.size) continue
        var matches = true
        for (i in phrase.indices) {
            val rawToken = if (i == phrase.lastIndex) {
                tokens[i].trimEnd { it in ",;:.!" }
            } else {
                tokens[i]
            }
            if (stripAccentsLower(rawToken) != phrase[i]) {
                matches = false
                break
            }
        }
        if (matches) {
            return trimEdgeNoise(tokens.drop(phrase.size).joinToString(" "))
                .replace(SEARCH_WHITESPACE, " ")
        }
    }
    return text
}

private fun stripIntroPhrase(text: String): String {
    val tokens = text.split(" ")
    for (phrase in INTRO_NAME_PHRASES) {
        if (tokens.size < phrase.size) continue
        var matches = true
        for (i in phrase.indices) {
            val rawToken = if (i == phrase.lastIndex) {
                tokens[i].trimEnd { it in ":,-;." }
            } else {
                tokens[i]
            }
            if (stripAccentsLower(rawToken) != phrase[i]) {
                matches = false
                break
            }
        }
        if (matches) {
            return trimEdgeNoise(tokens.drop(phrase.size).joinToString(" "))
                .replace(SEARCH_WHITESPACE, " ")
        }
    }
    return text
}

/** Normalizes text for conversation commands and lookup comparisons using Unicode whitespace. */
internal fun normalizeConversationText(value: String): String = Normalizer.normalize(
    stripIgnoredNameProbeCodePoints(value)
        .replace(SEARCH_WHITESPACE, " ")
        .trimUnicodeSpaces()
        .lowercase(Locale.ROOT),
    Normalizer.Form.NFD,
).replace(COMBINING_MARKS, "")

/** Validates a customer name on first contact (2..40 code points, <= 4 words, no digits). */
internal fun parseClientName(raw: String): String? {
    if (raw.any { it == '\n' || it == '\r' || it.code < 32 }) return null
    // O teclado do iPhone troca o apóstrofo reto pelo curvo ("D’Ávila"); outros mandam o acento solto ("D´Ávila").
    val nfc = Normalizer.normalize(stripIgnoredNameProbeCodePoints(raw), Normalizer.Form.NFC)
        .replace(CURLY_APOSTROPHES, "'")
    val trimmed = trimEdgeNoise(nfc)
    if ('?' in trimmed) return null
    val collapsed = trimmed.replace(SEARCH_WHITESPACE, " ")
    if (collapsed.isEmpty()) return null
    val cleaned = stripIntroPhrase(stripLeadingGreeting(collapsed))
    if (cleaned.codePointCount(0, cleaned.length) !in 2..40) return null
    if (!hasNameLetterAndNoDigit(cleaned)) return null
    val rawWords = cleaned.split(" ")
    if (rawWords.size > 4) return null
    val words = rawWords.map { word -> word.trim { it == '-' || it == '\'' } }
    if (words.any { word -> !isValidNameWord(word) }) {
        return null
    }
    val joined = words.joinToString(" ")
    if (joined.codePointCount(0, joined.length) !in 2..40) return null
    val normalized = trimStartToFirstLetter(stripAccentsLower(joined))
    // "Fala" sozinho pode ser sobrenome; "oi, amiga" e "oi, gente" falam com o salão. "Flor" e "Linda" são nomes.
    if (normalized != "fala" && splitGreeting(joined).whole != null || normalized in PEOPLE_ADDRESSED) return null
    if (REJECTED_NAME_PREFIXES.any { prefix ->
            if (normalized == prefix) {
                true
            } else {
                normalized.startsWith(prefix) &&
                    !Character.isLetter(Character.codePointAt(normalized, prefix.length))
            }
        }
    ) return null
    if (HOLIDAY_WISH.containsMatchIn(normalized) || NOT_A_NAME_START.containsMatchIn(normalized)) return null
    val locale = Locale.forLanguageTag("pt-BR")
    return words.joinToString(" ") { word ->
        capitalizeFirstCodePoint(word.lowercase(locale), locale)
    }
}

private val TYPED_TIME_REGEX = Regex("^(\\d{1,2})(?::(\\d{2})|[hH](\\d{2})?)$")

/** Parses a direct time typed by the customer ("15:00", "9:30", "15h", "15h30") into canonical "HH:mm". */
internal fun parseTypedTime(raw: String): String? {
    val trimmed = raw.trimUnicodeSpaces()
    val match = TYPED_TIME_REGEX.matchEntire(trimmed) ?: return null
    val hour = match.groupValues[1].toIntOrNull() ?: return null
    val minutePart = match.groupValues[2].ifEmpty { match.groupValues[3] }
    val minute = if (minutePart.isEmpty()) 0 else minutePart.toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return "%02d:%02d".format(Locale.ROOT, hour, minute)
}

private val SHORT_DATE_PATTERN = Regex("\\d{2}/\\d{2}")
private val INPUT_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT)
// Cobre a virada de ano e 29/02 a partir de dezembro (65 dias) sem transformar "ontem" no ano seguinte.
private const val SHORT_DATE_ROLLOVER_DAYS = 90L

private fun parseStrictDate(raw: String): LocalDate? = try {
    LocalDate.parse(raw, INPUT_DATE_FORMATTER)
} catch (_: java.time.DateTimeException) {
    null
}

/** Parses a typed date ("DD/MM" or "DD/MM/YYYY"), rolling short dates past year-end within a short horizon. */
internal fun parseDate(input: String, today: LocalDate): LocalDate? {
    if (!SHORT_DATE_PATTERN.matches(input)) return parseStrictDate(input)
    val inThisYear = parseStrictDate("$input/${today.year}")
    val maxRolloverDate = today.plusDays(SHORT_DATE_ROLLOVER_DAYS)
    if (inThisYear != null) {
        if (!inThisYear.isBefore(today)) return inThisYear
        val inNextYear = parseStrictDate("$input/${today.year + 1}")
        return if (inNextYear != null && !inNextYear.isAfter(maxRolloverDate)) inNextYear else inThisYear
    }
    // 29/02 em ano não bissexto: tenta o ano seguinte quando já passou de 28/02 e está dentro do horizonte.
    if (today.isAfter(LocalDate.of(today.year, 2, 28))) {
        val inNextYear = parseStrictDate("$input/${today.year + 1}")
        if (inNextYear != null && !inNextYear.isAfter(maxRolloverDate)) return inNextYear
    }
    return null
}

class PersistentConversationCoordinator(
    private val db: AppDatabase,
    private val operational: Boolean = false,
    private val pauseGate: suspend (String) -> Boolean = { db.dao().settingsValue()?.paused != false }
) {
    // Cada lote operacional cria uma instância: só respostas PENDING enfileiradas aqui valem como rajada.
    private val enqueuedOutboxIds = Collections.synchronizedSet(HashSet<String>())

    /** Inbound claim, state, reservation and reply commit together or all roll back. */
    suspend fun process(
        eventId: String,
        conversationId: String,
        clientId: String,
        text: String,
        now: Long,
        paused: Boolean = false,
        preservePendingPrompt: Boolean = false,
        handoffOnUnrecognized: Boolean = false,
        sentAt: Long = now,
    ): ProcessResult {
        var enqueuedId: String? = null
        val result = db.withTransaction {
        require(eventId.isNotBlank() && conversationId.isNotBlank() && clientId.isNotBlank())
        val dao = db.dao()
        val client = requireNotNull(dao.client(clientId)) { "Cadastre o cliente antes de iniciar a conversa." }
        val stored = dao.conversation(conversationId)
        require(stored == null || stored.clientId == clientId) { "Conversa vinculada a outro cliente." }
        var current = stored?.toSession() ?: Session()
        var bookingKey = stored?.bookingKey ?: UUID.randomUUID().toString()
        if (dao.insertEvent(InboundEventEntity(eventId, now)) == -1L) {
            return@withTransaction ProcessResult(current, duplicate = true, bookingId = current.completedAppointmentId(bookingKey))
        }
        if (stored == null) db.menus().delete(conversationId)
        if (paused || pauseGate(conversationId) || current.paused || current.step == Step.HUMAN) {
            dao.cancelPendingOutbox(conversationId)
            dao.saveConversation(current.toEntity(conversationId, clientId, now, bookingKey))
            return@withTransaction ProcessResult(current)
        }
        val preferences = dao.conversationPreferences() ?: ConversationPreferencesEntity()
        val withEmojis = ConversationStyles.usesDecorativeEmojis(preferences.stylePresetId)
        // WhatsApp automation always operates through numbered menus (menusOnly column retained in Room).
        val menusOnly = true
        val engine = ConversationEngine(menuQuestion = text("menu_question"), menusOnly = menusOnly)
        val timedOut = stored != null &&
            stored.updatedAt >= 0L &&
            now >= 0L &&
            if (now >= stored.updatedAt) {
                now - stored.updatedAt > preferences.timeoutMinutes * 60_000L
            } else {
                stored.updatedAt - now > FUTURE_GENERATION_TOLERANCE_MS
            }
        val expired = timedOut && current.step != Step.COMPLETE
        val pendingPrompt = if (preservePendingPrompt && stored != null && !timedOut) {
            dao.pendingOutboxForConversation(conversationId)
                .lastOrNull { !it.deduplicationKey.startsWith(CONFIRMATION_DEDUP_PREFIX) && it.attempts < 3 }
        } else null
        if (!client.nameConfirmed) {
            val normalized = normalize(text)
            val attendant = attendantCommand(normalized)
            // Engole enquanto a pergunta do nome DESTA sessão/cliente ainda não chegou ao cliente, ou enquanto há um
            // "não entendi" na fila e o balão seguinte também não é nome: o nome válido continua passando.
            if (pendingPrompt != null &&
                current.step == Step.ASK_NAME &&
                attendant == null &&
                (!nameQuestionReachedClient(conversationId, clientId, bookingKey) || parseClientName(text) == null)
            ) {
                return@withTransaction ProcessResult(
                    session = current,
                    reply = null,
                    outboxId = pendingPrompt.id,
                    unrecognizedInput = false,
                )
            }
            // A newer inbound event supersedes unsent prompts while preserving pending confirmations. Never erase evidence of an attempted send.
            dao.cancelSupersededOutbox(conversationId)
            val transition = when {
                attendant != null ->
                    engine.handle(current, attendant)
                current.step == Step.ASK_NAME &&
                    !expired &&
                    (!preservePendingPrompt || nameQuestionReachedClient(conversationId, clientId, bookingKey)) -> {
                    val parsedName = parseClientName(text)
                    if (parsedName != null) {
                        dao.saveClient(client.copy(name = parsedName, nameConfirmed = true))
                        saveMenu(conversationId, now, MenuSnapshot("MAIN"))
                        Transition(
                            Session(step = Step.SERVICE),
                            joinBlocks(
                                text("menu_question"),
                                MenuCopy.MAIN_LINES,
                                MenuCopy.MAIN_FOOTER,
                            ),
                            messageKey = "name_registered",
                        )
                    } else if (operational && handoffOnUnrecognized) {
                        engine.handle(current, "atendente").copy(unrecognizedInput = true)
                    } else {
                        val greeting = splitGreeting(text).whole
                        Transition(
                            Session(step = Step.ASK_NAME),
                            greeting?.let { "${it.answer}\n\nAntes de começarmos, qual é o seu *nome*?" }.orEmpty(),
                            messageKey = "name_invalid".takeIf { greeting == null },
                            unrecognizedInput = true,
                        )
                    }
                }
                else -> {
                    if (stored != null) bookingKey = UUID.randomUUID().toString()
                    db.menus().delete(conversationId)
                    Transition(
                        Session(step = Step.ASK_NAME),
                        "Antes de começarmos, qual é o seu *nome*?",
                        messageKey = "greeting",
                    )
                }
            }
            val next = transition.session
            if (next.step == Step.HUMAN) {
                dao.cancelPendingOutbox(conversationId)
                db.menus().delete(conversationId)
            }
            dao.saveConversation(next.toEntity(conversationId, clientId, now, bookingKey))
            if (preferences.metricsConsent) {
                val started = current.step == Step.ASK_NAME && next.step == Step.SERVICE
                val human = current.step != Step.HUMAN && next.step == Step.HUMAN && !transition.unrecognizedInput
                if (started || human) {
                    val source = if (operational) "operational" else "simulator"
                    val metrics = dao.conversationMetrics(source) ?: ConversationMetricsEntity(source)
                    fun increment(value: Long, counted: Boolean) = if (counted && value < Long.MAX_VALUE) value + 1 else value
                    dao.saveConversationMetrics(
                        metrics.copy(
                            started = increment(metrics.started, started),
                            human = increment(metrics.human, human),
                        ),
                    )
                }
            }
            val enteredHuman = operational && current.step != Step.HUMAN && next.step == Step.HUMAN
            val robotGaveUp = enteredHuman && transition.unrecognizedInput
            val humanRequested = enteredHuman && !robotGaveUp
            val reply = if (next.step != Step.HUMAN && (transition.reply.isNotBlank() || transition.messageKey != null)) {
                ConversationReplyFormatter(db).format(transition, clientId, preferences).takeIf { it.isNotBlank() }
            } else if (enteredHuman) HumanWaiting.CONFIRMATION else null
            val outboxId = reply?.let {
                val id = "reply:$eventId"
                val key = when {
                    enteredHuman -> HumanWaiting.handoffKey(conversationId, now, eventId)
                    next.step == Step.ASK_NAME -> askNameKey(clientId, bookingKey, eventId)
                    else -> id
                }
                check(dao.enqueue(OutboxEntity(id, conversationId, it, key)) != -1L) { "Reply key already exists" }
                enqueuedId = id
                id
            }
            if (outboxId != null && next.step == Step.SERVICE) {
                saveMenu(conversationId, now, MenuSnapshot("MAIN", outboxId = outboxId))
            }
            return@withTransaction ProcessResult(
                next,
                reply,
                outboxId = outboxId,
                unrecognizedInput = reply != null && transition.unrecognizedInput,
                humanRequested = humanRequested,
                robotGaveUp = robotGaveUp,
            )
        }
        val normalizedInput = normalize(text)
        val commandInput = trimCommandFormatting(normalizedInput)
        val optionNumber = menuOptionNumber(text)
        val initialMenu = menuInUse(conversationId, current, text, pendingPrompt, clientId, now)
        // "Opa" e, no balão seguinte, "quero fazer a unha": o pedido passa na frente da resposta do "opa" ainda na fila.
        val aheadOfQueue = pendingPrompt != null && initialMenu != null &&
            menuWasShown(conversationId, initialMenu) && asksByName(current, initialMenu, text, clientId, now)
        // "Sim" escrito só vale como resposta ao que a cliente já recebeu. O número 1 continua com a regra dele. Com algo dela ainda
        // sem resposta ("só muda o horário" e "ok" em dois balões), o "ok" não é um sim à conferência.
        val clearYes = isClearYes(text) && pendingPrompt == null &&
            (!preservePendingPrompt || answersShownMessage(conversationId, initialMenu?.rebuiltOutboxId, sentAt))
        if (pendingPrompt != null && !aheadOfQueue) {
            if (!isEffectiveInputForCurrentStep(conversationId, current, text, normalizedInput, initialMenu, menusOnly, clearYes, clientId, now)) {
                return@withTransaction ProcessResult(
                    session = current,
                    reply = null,
                    bookingId = current.completedAppointmentId(bookingKey),
                    outboxId = pendingPrompt.id,
                    unrecognizedInput = false,
                )
            }
        }
        val restart = commandInput in setOf("menu", "reiniciar") || (menusOnly && optionNumber == 0)
        // Olha o estado da resposta do menu ANTES de cancelSupersededOutbox cancelar pendentes de rajada.
        // O 1 da conferência depois de uma mensagem que ficou sem resposta também reenvia o resumo: o próximo 1 confirma.
        val menuUndelivered = !timedOut && !restart && preservePendingPrompt && (
            isMenuUndelivered(conversationId, initialMenu) ||
                current.step == Step.REVIEW && optionNumber == 1 && unansweredSinceReview(conversationId, initialMenu?.rebuiltOutboxId, sentAt)
            )
        // A newer inbound event supersedes unsent prompts while preserving pending confirmations. Never erase evidence of an attempted send.
        dao.cancelSupersededOutbox(conversationId)
        val wasComplete = current.step == Step.COMPLETE
        if (timedOut || restart) {
            current = Session()
            bookingKey = UUID.randomUUID().toString()
            db.menus().delete(conversationId)
        }
        val action = when {
            restart -> null
            timedOut -> if (commandInput in APPOINTMENTS_COMMANDS) {
                appointmentsMenu(conversationId, clientId, now, menusOnly)
            } else if (asksAboutOwnBooking(text, clientId, now)) {
                // Um número junto na rajada ainda não viu esta lista.
                appointmentsMenu(conversationId, clientId, now, menusOnly).copy(menuRebuilt = true)
            } else {
                null
            }
            else -> actionTransition(current, text, clientId, now, conversationId, menusOnly, engine, menuUndelivered)
        }
        if (action != null && action.session != current) bookingKey = UUID.randomUUID().toString()
        val attendant = attendantCommand(normalizedInput)
        var transition = when {
            attendant != null -> engine.handle(current, attendant)
            action != null -> action
            expired -> mainMenu(conversationId, now, engine).let { it.copy(messageKey = "expired") }
            else -> validatedTransition(current, text, now, engine, conversationId, clientId, menusOnly, withEmojis, menuUndelivered, clearYes)
        }
        if (attendant == null && !expired) transition = greeted(transition, text)
        if (!timedOut && !restart && wasComplete && transition.session.step != Step.COMPLETE) {
            bookingKey = UUID.randomUUID().toString()
        }
        val bookingAttempt = transition.command is Command.ConfirmBooking
        val confirmationAction = transition.command is Command.ConfirmBooking ||
            transition.command is Command.CancelBooking ||
            transition.command is Command.RescheduleBooking
        // Estado do agendamento ANTES de gravar: é o que separa uma mudança de verdade (aviso ao dono) de um COMPLETE
        // que só repete uma reserva antiga. Só no robô de verdade; o simulador não lê nada a mais.
        val commandBeforeConfirm = transition.command
        val appointmentBefore = if (!operational) null else when (commandBeforeConfirm) {
            is Command.ConfirmBooking -> dao.appointment(bookingKey)
            is Command.CancelBooking, is Command.RescheduleBooking ->
                transition.session.targetAppointmentId?.let { dao.appointment(it) }
            null -> null
        }
        transition = when (transition.command) {
            is Command.ConfirmBooking -> confirm(transition, current, clientId, bookingKey, now, conversationId, menusOnly, preferences)
            is Command.CancelBooking, is Command.RescheduleBooking -> confirmExisting(transition, clientId, bookingKey, now, conversationId, menusOnly, preferences)
            null -> transition
        }
        transition = when {
            !transition.menuRendered && transition.session.step == Step.DATE && current.step != Step.DATE ->
                dateMenu(conversationId, now, transition.session, transition.menuPrefix, menusOnly).let {
                    if (transition.menuRebuilt) it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.DATE) else it
                }
            !transition.menuRendered && transition.session.step == Step.TIME && current.step != Step.TIME && transition.session.date != null ->
                timeMenu(conversationId, now, transition.session, transition.menuPrefix, menusOnly, withEmojis = withEmojis).let {
                    if (transition.menuRebuilt) it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) else it
                }
            else -> transition
        }
        if (operational && handoffOnUnrecognized && !aheadOfQueue && transition.unrecognizedInput) {
            transition = engine.handle(current, "atendente").copy(unrecognizedInput = true)
        }
        val next = transition.session
        // Pedir o barbeiro cancela o que o robô ainda ia perguntar. No robô de verdade NÃO cancela a confirmação de um horário que
        // acabou de ser gravado na agenda (deste lote ou de um lote anterior): ela sai na mesma mensagem do aviso do pedido.
        if (next.step == Step.HUMAN) {
            if (operational) dao.cancelSupersededOutbox(conversationId) else dao.cancelPendingOutbox(conversationId)
        }
        if (next.step in setOf(Step.HUMAN, Step.COMPLETE)) db.menus().delete(conversationId)
        dao.saveConversation(next.toEntity(conversationId, clientId, now, bookingKey))
        if (preferences.metricsConsent) {
            val started = action == null && current.step == Step.START && next.step == Step.SERVICE && next.mode == ConversationMode.BOOK
            val completed = bookingAttempt && next.step == Step.COMPLETE
            val failed = bookingAttempt && next.step != Step.COMPLETE
            val human = current.step != Step.HUMAN && next.step == Step.HUMAN && !transition.unrecognizedInput
            if (started || completed || failed || human) {
                val source = if (operational) "operational" else "simulator"
                val metrics = dao.conversationMetrics(source) ?: ConversationMetricsEntity(source)
                fun increment(value: Long, counted: Boolean) = if (counted && value < Long.MAX_VALUE) value + 1 else value
                dao.saveConversationMetrics(metrics.copy(started = increment(metrics.started, started),
                    completed = increment(metrics.completed, completed), failed = increment(metrics.failed, failed), human = increment(metrics.human, human)))
            }
        }
        // Pedido de barbeiro ou 3ª mensagem não entendida no robô de verdade: o cliente recebe UM aviso (linha `handoff:`, a única que sai em HUMAN).
        val enteredHuman = operational && current.step != Step.HUMAN && next.step == Step.HUMAN
        val robotGaveUp = enteredHuman && transition.unrecognizedInput
        val humanRequested = enteredHuman && !robotGaveUp
        val reply = if (next.step != Step.HUMAN && (transition.reply.isNotBlank() || transition.messageKey != null)) {
            ConversationReplyFormatter(db).format(transition, clientId, preferences).takeIf { it.isNotBlank() }
        } else if (enteredHuman) HumanWaiting.CONFIRMATION else null
        val completedAppointmentId = next.completedAppointmentId(bookingKey)
        val isConfirmation = confirmationAction && next.step == Step.COMPLETE
        val outboxId = reply?.let {
            val id = "reply:$eventId"
            val deduplicationKey = when {
                enteredHuman -> HumanWaiting.handoffKey(conversationId, now, eventId)
                !isConfirmation -> id
                !completedAppointmentId.isNullOrBlank() ->
                    "$CONFIRMATION_DEDUP_PREFIX$eventId$CONFIRMATION_APPOINTMENT_MARKER$completedAppointmentId"
                else -> "$CONFIRMATION_DEDUP_PREFIX$eventId"
            }
            // A busca sai na linha da resposta que esperava: se a cliente apagar o balão do pedido antes do envio, não fica sem nada.
            val queued = pendingPrompt?.takeIf { aheadOfQueue && transition.unrecognizedInput && deduplicationKey == id && it.deduplicationKey == it.id }
            if (queued != null && dao.replaceQueuedReply(queued.id, it) == 1) return@let queued.id
            check(dao.enqueue(OutboxEntity(id, conversationId, it, deduplicationKey)) != -1L) { "Reply key already exists" }
            enqueuedId = id
            id
        }
        if (outboxId != null) {
            MenuSnapshot.read(db.menus().get(conversationId))?.let { saved ->
                val trackDelivery = next.step != Step.REVIEW && saved.kind in TRACKED_MENU_KINDS
                val nextRebuilt = if (transition.menuRebuilt) outboxId else saved.rebuiltOutboxId
                val nextOutbox = if (trackDelivery && (saved.outboxId == null || transition.menuRebuilt)) {
                    outboxId
                } else {
                    saved.outboxId
                }
                val before = if (aheadOfQueue && saved.query != null) initialMenu?.copy(before = null) else saved.before
                if (nextRebuilt != saved.rebuiltOutboxId || nextOutbox != saved.outboxId) {
                    saveMenu(conversationId, now, saved.copy(rebuiltOutboxId = nextRebuilt, outboxId = nextOutbox, before = before))
                }
            }
        }
        val bookingChange = if (operational && isConfirmation) {
            realBookingChange(commandBeforeConfirm, appointmentBefore, completedAppointmentId)
        } else null
        ProcessResult(
            next,
            reply,
            bookingId = completedAppointmentId,
            outboxId = outboxId,
            unrecognizedInput = reply != null && transition.unrecognizedInput,
            humanRequested = humanRequested,
            bookingChange = bookingChange,
            robotGaveUp = robotGaveUp,
            aheadOfQueue = aheadOfQueue,
        )
        }
        enqueuedId?.let { enqueuedOutboxIds += it }
        return result
    }

    /**
     * A pergunta do nome DESTA sessão/cliente já chegou ao cliente (SENT, ou UNCERTAIN: pode ter chegado)?
     * Aceita só linhas `askname:` com o `clientId` e `bookingKey` atuais (e depois do último pedido de barbeiro):
     * envios antigos de outro cliente após "Separar"/"Trocar cliente", de antes do timeout ou avisos de espera
     * nunca contam como pergunta do nome desta sessão. A fila vem da linha mais nova para a mais antiga.
     */
    private suspend fun nameQuestionReachedClient(
        conversationId: String,
        clientId: String,
        bookingKey: String,
    ): Boolean {
        val prefix = askNamePrefix(clientId, bookingKey)
        return db.dao().outboxForConversation(conversationId, 100)
            .takeWhile { !it.deduplicationKey.startsWith(HumanWaiting.HANDOFF_PREFIX) }
            .any { it.deduplicationKey.startsWith(prefix) && it.podeTerChegado }
    }

    /**
     * A lista reconstruída salva em [menu] já saiu para o cliente (SENT ou UNCERTAIN)?
     * Menus normais (`rebuiltOutboxId == null`) já valem; menus reconstruídos após alteração no catálogo/agenda
     * só aceitam escolha numérica depois que a resposta correspondente sai da fila.
     */
    private suspend fun rebuiltMenuReachedClient(conversationId: String, menu: MenuSnapshot?): Boolean {
        val outboxId = menu?.rebuiltOutboxId ?: return true
        val row = db.dao().outboxMessage(outboxId) ?: return false
        return row.conversationId == conversationId && row.podeTerChegado
    }

    /**
     * O menu salvo em [menu] não chegou ao cliente (FAILED, CANCELLED, linha inexistente ou PENDING de lote anterior)?
     * Deve ser avaliado ANTES de [BarberDao.cancelSupersededOutbox], para manter pendentes de rajada deste lote válidos.
     */
    private suspend fun isMenuUndelivered(conversationId: String, menu: MenuSnapshot?): Boolean {
        if (menu == null) return false
        val rebuiltId = menu.rebuiltOutboxId
        if (rebuiltId != null) {
            val row = db.dao().outboxMessage(rebuiltId) ?: return true
            return row.conversationId != conversationId || !row.podeTerChegado
        }
        val sentId = menu.outboxId ?: return false
        val row = db.dao().outboxMessage(sentId) ?: return true
        if (row.conversationId != conversationId) return true
        return when {
            row.podeTerChegado -> false
            row.state == "PENDING" -> sentId !in enqueuedOutboxIds
            else -> true
        }
    }

    /**
     * A resposta escrita em [sentAt] é ao que está na tela? A mensagem [shownId] (resumo ou "Você quis dizer?") tem de ter saído,
     * depois dela só podem ter saído respostas comuns do robô, e a resposta tem de ser mais nova que a última delas.
     * A linha mais nova da conversa tem de ter saído: na fila, com falha ou cancelada, a cliente disse algo que ficou sem resposta
     * ("só muda o horário" + "ok"). O que o robô viu e não respondeu zera a hora do envio ([BarberDao.forgetOutboxSentAt]).
     */
    private suspend fun answersShownMessage(conversationId: String, shownId: String?, sentAt: Long): Boolean {
        val rows = db.dao().outboxForConversation(conversationId, 100)
        val shown = rows.indexOfFirst { it.id == shownId }
        if (shown < 0 || rows[shown].state != "SENT") return false
        val last = rows.first()
        return last.state == "SENT" && last.nextAttemptAt in 1..sentAt &&
            rows.take(shown + 1).filter { it.podeTerChegado }.all { it.deduplicationKey == it.id }
    }

    /**
     * Depois do resumo [reviewId] a cliente mandou outra coisa ("só muda o horário") e a resposta não saiu, ou só saiu depois de
     * ela escrever o 1? Vale também para o que o robô viu e não respondeu ([BarberDao.forgetOutboxSentAt]). Com o próprio resumo
     * sendo a última mensagem, a hora da cliente não é comparada: relógio errado no celular não pode repetir o resumo sem fim.
     */
    private suspend fun unansweredSinceReview(conversationId: String, reviewId: String?, sentAt: Long): Boolean {
        val last = db.dao().outboxForConversation(conversationId, 100).firstOrNull { it.deduplicationKey == it.id } ?: return false
        return if (last.id == reviewId) last.state == "SENT" && last.nextAttemptAt == 0L
        else last.state != "SENT" || last.nextAttemptAt !in 1..sentAt
    }

    /** Compara o antes com o depois: só devolve mudança quando a loja realmente mudou (reserve/cancel/reschedule são idempotentes). */
    private suspend fun realBookingChange(command: Command?, before: AppointmentEntity?, completedId: String?): BookingChange? = when (command) {
        is Command.ConfirmBooking ->
            if (before == null && !completedId.isNullOrBlank()) BookingChange(BookingChangeKind.BOOKED, completedId) else null
        is Command.CancelBooking ->
            if (before != null && before.status == "CONFIRMED" && db.dao().appointment(before.id)?.status == "CANCELLED") {
                BookingChange(BookingChangeKind.CANCELLED, before.id, before.startsAtEpochMs)
            } else null
        is Command.RescheduleBooking -> {
            val after = before?.let { db.dao().appointment(it.id) }
            if (before != null && after != null && before.status == "CONFIRMED" && after.status == "CONFIRMED" &&
                after.startsAtEpochMs != before.startsAtEpochMs
            ) BookingChange(BookingChangeKind.RESCHEDULED, before.id, before.startsAtEpochMs) else null
        }
        null -> null
    }

    /** This is an operator action. No inbound message may resume a human-controlled session. */
    suspend fun resume(conversationId: String, now: Long): Boolean = db.withTransaction {
        val existing = db.dao().conversation(conversationId) ?: return@withTransaction false
        db.dao().cancelPendingOutbox(conversationId)
        db.menus().delete(conversationId)
        db.dao().saveConversation(Session(step = Step.SERVICE).toEntity(conversationId, existing.clientId, now, UUID.randomUUID().toString()))
        true
    }

    /**
     * Returns true when [text] is a command with effect or a valid answer for [current]/[menu].
     * Used while a previous prompt is still PENDING so burst messages that are not valid answers
     * are silently consumed without cancelling the unsent prompt or counting toward invalidStreak.
     */
    private suspend fun isEffectiveInputForCurrentStep(
        conversationId: String,
        current: Session,
        text: String,
        input: String,
        menu: MenuSnapshot?,
        menusOnly: Boolean,
        clearYes: Boolean,
        clientId: String,
        now: Long,
    ): Boolean {
        val optionNumber = menuOptionNumber(text)
        val commandInput = trimCommandFormatting(input)
        if (attendantCommand(input) != null || commandInput in setOf("menu", "reiniciar", "voltar", "agendamentos", "meus agendamentos", "consultar")) {
            return true
        }
        if (menusOnly && optionNumber == 0) return true
        if (menu?.kind == "APPOINTMENTS") {
            if (!rebuiltMenuReachedClient(conversationId, menu)) return false
            return (menu.hasMore && menu.isMoreChoice(text)) ||
                (menu.hasPrevious && menu.isPreviousChoice(text)) ||
                menu.choice(text) != null
        }
        if (menu?.kind == "ACTION") {
            if (!rebuiltMenuReachedClient(conversationId, menu)) return false
            return optionNumber == 1 || optionNumber == 2 || menu.isBackChoice(text) || commandInput in setOf("reagendar", "cancelar")
        }
        return when (current.step) {
            Step.ASK_NAME, Step.COMPLETE, Step.CONFIRMING -> true
            Step.SERVICE -> when (menu?.kind) {
                null -> true
                "MAIN" -> rebuiltMenuReachedClient(conversationId, menu) &&
                    (optionNumber == 1 || optionNumber == 2 || optionNumber == 3 || commandInput == "agendar") ||
                    // "Opa" e, no balão seguinte, "quero mudar meu horário": o pedido vale mais que a resposta do "opa" na fila.
                    menuWasShown(conversationId, menu) && asksAboutOwnBooking(text, clientId, now)
                "SERVICES" -> isAppointmentCommand(text) || asksToMoveOwnBooking(text, clientId, now) || rebuiltMenuReachedClient(conversationId, menu) && (
                    (menu.hasMore && menu.isMoreChoice(text)) ||
                        (menu.hasPrevious && menu.isPreviousChoice(text)) ||
                        menu.isBackChoice(text) ||
                        menu.choice(text) != null ||
                        writtenService(menu, text, clearYes) != null ||
                        deniesSuggestion(menu, text)
                    )
                else -> false
            }
            Step.PROFESSIONAL -> menu?.kind == "PROFESSIONALS" && (
                isAppointmentCommand(text) || asksToMoveOwnBooking(text, clientId, now) || rebuiltMenuReachedClient(conversationId, menu) && (
                    (menu.hasMore && menu.isMoreChoice(text)) ||
                        (menu.hasPrevious && menu.isPreviousChoice(text)) ||
                        menu.isBackChoice(text) ||
                        menu.choice(text) != null ||
                        writtenProfessional(current, menu, text, clearYes) != null ||
                        deniesSuggestion(menu, text)
                    )
                )
            Step.DATE -> businessZone() == null || (
                menu?.kind == "DATE" &&
                    rebuiltMenuReachedClient(conversationId, menu) &&
                    (menu.isBackChoice(text) || menu.choice(text.trim()) != null)
                )
            Step.TIME -> businessZone() == null || (
                menu?.kind == "TIME" &&
                    rebuiltMenuReachedClient(conversationId, menu) && (
                    (menu.hasMore && menu.isMoreChoice(text)) ||
                        (menu.hasPrevious && menu.isPreviousChoice(text)) ||
                        menu.isBackChoice(text) ||
                        menu.choice(text.trim()) != null
                    )
                )
            // Há resposta na fila: a cliente disse algo depois do resumo ("só muda o horário"), então o 1 espera ela chegar.
            Step.REVIEW -> rebuiltMenuReachedClient(conversationId, menu) && (if (menusOnly) optionNumber == 2 else input == "confirmar")
            Step.START, Step.HUMAN -> false
        }
    }

    /** O "sim" escrito confirma só o agendamento novo. Remarcação e cancelamento continuam exigindo o número. */
    private fun confirmsBooking(current: Session, clearYes: Boolean): Boolean = clearYes && current.mode == ConversationMode.BOOK

    /**
     * A lista que vale para esta mensagem. "Opa", "manicuri" e "manicure" em seguida: a busca de "manicuri" passou na frente do "opa" e
     * ainda não saiu, então "manicure" é lido na lista que a cliente já viu. Número continua esperando a lista nova chegar.
     */
    private suspend fun menuInUse(conversationId: String, current: Session, text: String, pending: OutboxEntity?, clientId: String, now: Long): MenuSnapshot? {
        val saved = MenuSnapshot.read(db.menus().get(conversationId))
        val before = saved?.before ?: return saved
        if (pending == null || pending.id != saved.rebuiltOutboxId || !asksByName(current, before, text, clientId, now)) return saved
        saveMenu(conversationId, now, before)
        return before
    }

    /** A cliente já recebeu esta lista? Se não, a lista na fila sai primeiro. */
    private suspend fun menuWasShown(conversationId: String, menu: MenuSnapshot): Boolean =
        rebuiltMenuReachedClient(conversationId, menu) && menu.outboxId?.let { db.dao().outboxMessage(it)?.podeTerChegado } == true

    /** Diz o nome (certo, parecido ou de mais de um) de um serviço ou profissional da lista [menu]. Cumprimento não é pedido. */
    private suspend fun asksByName(current: Session, menu: MenuSnapshot, text: String, clientId: String, now: Long): Boolean {
        val found = when {
            current.step == Step.SERVICE && menu.kind == "SERVICES" -> searchServices(text)
            current.step == Step.PROFESSIONAL && menu.kind == "PROFESSIONALS" ->
                searchPeople(text, searchablePeople(current.service ?: menu.service?.id.orEmpty(), menu.excludedProfessionalIds))
            else -> return false
        }
        return found.ids().isNotEmpty() && !isAppointmentCommand(text) && greetingOf(text) == null &&
            !asksToMoveOwnBooking(text, clientId, now)
    }

    private fun deniesSuggestion(menu: MenuSnapshot, text: String): Boolean = menu.suggestion != null && isPlainNo(text)

    private suspend fun validatedTransition(
        current: Session,
        text: String,
        now: Long,
        engine: ConversationEngine,
        conversationId: String,
        clientId: String,
        menusOnly: Boolean,
        withEmojis: Boolean,
        menuUndelivered: Boolean = false,
        clearYes: Boolean,
    ): Transition {
        val input = normalize(text)
        val commandInput = trimCommandFormatting(input)
        val optionNumber = menuOptionNumber(text)
        val menu = MenuSnapshot.read(db.menus().get(conversationId))
        if (commandInput in setOf("menu", "reiniciar")) return mainMenu(conversationId, now, engine)
        attendantCommand(input)?.let { return engine.handle(current, it) }
        if (menusOnly && optionNumber == 0) return mainMenu(conversationId, now, engine)
        // O número de "Voltar" só vale na etapa da lista que o mostrou (a revisão guarda a lista de horários) e depois que ela chegou.
        val choseBack = !menuUndelivered && menu != null && menu.query == null &&
            menu.kind == BACK_MENU_KINDS[current.step] && menu.isBackChoice(text)
        if (commandInput == "voltar" || choseBack) {
            val back = engine.handle(current, "voltar")
            if (current.step == Step.COMPLETE) return back
            if (current.mode != ConversationMode.BOOK) {
                return when {
                    current.mode == ConversationMode.CANCEL -> mainMenu(conversationId, now, engine)
                    current.step == Step.DATE -> {
                        // Antes dos dias de um reagendamento vem o cartão "Reagendar / Cancelar".
                        val booking = current.targetAppointmentId?.let { db.dao().appointment(it) }
                        if (booking == null || !validBooking(booking, clientId, now)) staleAppointment(conversationId, menusOnly)
                        else actionCard(conversationId, now, bookingChoice(booking), menusOnly).copy(menuRebuilt = true)
                    }
                    back.session.step == Step.DATE ->
                        invalidRescheduleTargetTransition(conversationId, clientId, now, current, menu, menusOnly)
                            ?: inactiveRescheduleRefusal(
                                conversationId,
                                back.session.service.orEmpty(),
                                back.session.professional.orEmpty(),
                                menusOnly,
                            ) ?: dateMenu(conversationId, now, back.session, menusOnly = menusOnly)
                                .let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.DATE) }
                    back.session.step == Step.TIME ->
                        invalidRescheduleTargetTransition(conversationId, clientId, now, current, menu, menusOnly)
                            ?: inactiveRescheduleRefusal(
                                conversationId,
                                back.session.service.orEmpty(),
                                back.session.professional.orEmpty(),
                                menusOnly,
                            ) ?: back.copy(menuRebuilt = true)
                    else -> back
                }
            }
            return when (back.session.step) {
                Step.START, Step.ASK_NAME -> mainMenu(conversationId, now, engine)
                Step.SERVICE -> servicesMenu(conversationId, now, menusOnly)
                    .let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                Step.PROFESSIONAL -> invalidSelectedServiceTransition(conversationId, clientId, now, back.session, menu, menusOnly)
                    // Com uma só profissional a pergunta não existiu: voltar dela seria repetir os mesmos dias.
                    ?: onlyProfessionalFor(back.session.service.orEmpty())?.let {
                        servicesMenu(conversationId, now, menusOnly).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                    }
                    ?: professionalsMenu(
                        conversationId,
                        now,
                        back.session,
                        menu?.service,
                        menusOnly,
                        header = text("professional_question"),
                        excludedProfessionalIds = menu?.excludedProfessionalIds.orEmpty(),
                    ).let { it.copy(menuRebuilt = it.session.step == Step.PROFESSIONAL) }
                Step.DATE, Step.TIME -> invalidSelectedServiceTransition(conversationId, clientId, now, back.session, menu, menusOnly)
                    ?: inactiveSelectedProfessionalId(back.session)?.let { inactiveId ->
                        inactiveProfessionalTransition(conversationId, now, back.session, menu, inactiveId, menusOnly, withEmojis)
                    }
                    ?: back.copy(menuRebuilt = true)
                else -> back
            }
        }
        return when (current.step) {
            Step.SERVICE -> {
                if (menu == null) return mainMenu(conversationId, now, engine)
                if (menu.kind == "MAIN") {
                    // Menu principal não chegou ao cliente: reenvia sem escolher opção nem contar inválida.
                    if (menuUndelivered && commandInput != "agendar") {
                        return mainMenu(conversationId, now, engine).copy(menuRebuilt = true)
                    }
                    return when {
                        optionNumber == 1 || commandInput == "agendar" -> if (bookingLimitReached(clientId, now)) {
                            bookingLimitRefusal(conversationId, now, menusOnly)
                        } else {
                            servicesMenu(conversationId, now, menusOnly)
                        }
                        optionNumber == 2 -> appointmentsMenu(conversationId, clientId, now, menusOnly)
                        optionNumber == 3 -> engine.handle(current, "atendente")
                        else -> engine.invalid(current, joinBlocks(MenuCopy.MAIN_LINES, MenuCopy.MAIN_FOOTER))
                    }
                }
                val serviceSnapshot = menu?.takeIf { it.kind == "SERVICES" }
                serviceSnapshot?.let { serviceSearchTransition(conversationId, now, it, text, menusOnly, menuUndelivered) }?.let { return it }
                if (serviceSnapshot != null && menuUndelivered) {
                    return servicesMenu(conversationId, now, menusOnly, page = serviceSnapshot.page)
                        .let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                }
                val canSelectFromMenu = !menuUndelivered
                if (serviceSnapshot != null && canSelectFromMenu) {
                    if (serviceSnapshot.hasMore && serviceSnapshot.isMoreChoice(text)) {
                        return servicesMenu(
                            conversationId,
                            now,
                            menusOnly,
                            afterItems = serviceSnapshot.items,
                            fallbackPage = serviceSnapshot.page + 1,
                        ).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                    }
                    if (serviceSnapshot.hasPrevious && serviceSnapshot.isPreviousChoice(text)) {
                        return servicesMenu(
                            conversationId,
                            now,
                            menusOnly,
                            beforeItems = serviceSnapshot.items,
                            fallbackPage = (serviceSnapshot.page - 1).coerceAtLeast(0),
                        ).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                    }
                }
                val services = offerableActiveServices()
                val selected = if (menuOptionNumber(text) != null) {
                    if (serviceSnapshot == null || !canSelectFromMenu) null else serviceSnapshot.choice(text)
                } else if (menusOnly) serviceSnapshot?.takeIf { canSelectFromMenu }?.let { writtenService(it, text, clearYes) }
                else services.filter { it.id == text.trim() || normalize(it.name) == input }.singleOrNull()?.let(::serviceChoice)
                if (selected == null) {
                    val servicesById = services.associateBy { it.id }
                    val displayedStillValid = serviceSnapshot != null &&
                        serviceSnapshot.query == null &&
                        serviceSnapshot.items.isNotEmpty() &&
                        serviceSnapshot.items.all { item ->
                            val service = servicesById[item.id]
                            service != null && serviceChoice(service) == item
                        }
                    val allChoices = if (displayedStillValid) services.map(::serviceChoice) else emptyList()
                    val firstShown = serviceSnapshot?.items?.firstOrNull()
                    val lastShown = serviceSnapshot?.items?.lastOrNull()
                    val paginationStillValid = serviceSnapshot != null &&
                        displayedStillValid &&
                        firstShown != null &&
                        lastShown != null &&
                        (!serviceSnapshot.hasMore || allChoices.any { compareNamedChoices(it, lastShown) > 0 }) &&
                        (!serviceSnapshot.hasPrevious || allChoices.any { compareNamedChoices(it, firstShown) < 0 })
                    var rebuiltChanged = false
                    val effectiveMenu = if (paginationStillValid && serviceSnapshot != null) {
                        serviceSnapshot
                    } else {
                        val page = serviceSnapshot?.takeIf { it.query == null }?.page ?: 0
                        val rebuilt = buildServicesSnapshot(services, page)
                            ?: return servicesMenu(conversationId, now, menusOnly)
                        if (serviceSnapshot == null || !menuSnapshotsIdentical(serviceSnapshot, rebuilt)) {
                            saveMenu(conversationId, now, rebuilt)
                            rebuiltChanged = true
                        }
                        rebuilt
                    }
                    val shown = joinBlocks(effectiveMenu.lines(), if (menusOnly) "0️⃣ Menu principal" else "")
                    val instructions = joinBlocks("Escolha um serviço pelo *número* ou escreva o nome:", shown)
                    val nothingFound = serviceSnapshot != null && searchServices(text) == NameSearch.NotFound
                    (if (nothingFound) notFound(current, "Não encontrei esse serviço.", instructions) else engine.invalid(current, instructions))
                        .copy(menuRebuilt = rebuiltChanged || !canSelectFromMenu)
                } else if (services.none { serviceChoice(it) == selected }) {
                    staleServiceTransition(conversationId, now, menusOnly)
                } else {
                    val chosen = engine.handle(current, selected.id).session
                    val only = onlyProfessionalFor(selected.id)
                    val next = if (only == null) {
                        professionalsMenu(conversationId, now, chosen, selected, menusOnly)
                    } else {
                        // Só uma pessoa faz: perguntar "Ana ou Qualquer disponível" não muda nada. O nome aparece na conferência.
                        saveMenu(conversationId, now, MenuSnapshot("ACTIVE", service = selected, professional = professionalChoice(only)))
                        engine.handle(chosen, only.id)
                    }
                    // Escolheu escrevendo: um número junto na rajada ainda é da lista anterior, não da próxima.
                    if (optionNumber == null) next.copy(menuRebuilt = true) else next
                }
            }
            Step.PROFESSIONAL -> {
                invalidSelectedServiceTransition(conversationId, clientId, now, current, menu, menusOnly)?.let { return it }
                val professionalSnapshot = menu?.takeIf { it.kind == "PROFESSIONALS" }
                val excludedProfessionalIds = professionalSnapshot?.excludedProfessionalIds.orEmpty()
                professionalSnapshot?.let { professionalSearchTransition(conversationId, now, current, it, text, menusOnly, menuUndelivered) }
                    ?.let { return it }
                if (professionalSnapshot != null && menuUndelivered) {
                    return professionalsMenu(
                        conversationId,
                        now,
                        current,
                        professionalSnapshot.service,
                        menusOnly,
                        page = professionalSnapshot.page,
                        excludedProfessionalIds = excludedProfessionalIds,
                    ).let { it.copy(menuRebuilt = it.session.step == Step.PROFESSIONAL && !it.menuRendered) }
                }
                val canSelectFromMenu = !menuUndelivered
                if (professionalSnapshot != null && canSelectFromMenu) {
                    if (professionalSnapshot.hasMore && professionalSnapshot.isMoreChoice(text)) {
                        return professionalsMenu(
                            conversationId,
                            now,
                            current,
                            professionalSnapshot.service,
                            menusOnly,
                            excludedProfessionalIds = excludedProfessionalIds,
                            afterItems = professionalSnapshot.items,
                            fallbackPage = professionalSnapshot.page + 1,
                        ).let { it.copy(menuRebuilt = it.session.step == Step.PROFESSIONAL && !it.menuRendered) }
                    }
                    if (professionalSnapshot.hasPrevious && professionalSnapshot.isPreviousChoice(text)) {
                        return professionalsMenu(
                            conversationId,
                            now,
                            current,
                            professionalSnapshot.service,
                            menusOnly,
                            excludedProfessionalIds = excludedProfessionalIds,
                            beforeItems = professionalSnapshot.items,
                            fallbackPage = (professionalSnapshot.page - 1).coerceAtLeast(0),
                        ).let { it.copy(menuRebuilt = it.session.step == Step.PROFESSIONAL && !it.menuRendered) }
                    }
                }
                val serviceId = current.service ?: menu?.service?.id.orEmpty()
                val resolution = resolveEligibleProfessionals(serviceId, current, now, excludedProfessionalIds)
                val availableResolution = resolution as? EligibleProfessionalsResolution.Available
                val professionals = availableResolution?.professionals.orEmpty()
                val effectiveExcludedIds = availableResolution?.excludedProfessionalIds ?: excludedProfessionalIds
                val selected = if (menuOptionNumber(text) != null) {
                    if (professionalSnapshot != null && canSelectFromMenu) professionalSnapshot.choice(text) else null
                } else if (menusOnly) professionalSnapshot?.takeIf { canSelectFromMenu }?.let { writtenProfessional(current, it, text, clearYes) }
                else if (input == "qualquer") ANY_PROFESSIONAL_CHOICE
                else professionals.filter { it.id == text.trim() || normalize(it.name) == input }.singleOrNull()?.let(::professionalChoice)
                when {
                    selected == null -> {
                        val selectedService = professionalSnapshot?.service ?: menu?.service ?: current.service?.let { db.dao().service(it) }?.let(::serviceChoice)
                        val professionalsById = professionals.associateBy { it.id }
                        val displayedStillValid = availableResolution?.reopened != true &&
                            professionalSnapshot != null &&
                            professionalSnapshot.query == null &&
                            professionalSnapshot.items.isNotEmpty() &&
                            professionalSnapshot.service == selectedService &&
                            professionalSnapshot.items.all { item ->
                                if (item.id == "qualquer") {
                                    professionals.isNotEmpty() && item == ANY_PROFESSIONAL_CHOICE
                                } else {
                                    val professional = professionalsById[item.id]
                                    professional != null && professionalChoice(professional) == item
                                }
                            }
                        val allChoices = if (displayedStillValid) {
                            professionals.map(::professionalChoice) + ANY_PROFESSIONAL_CHOICE
                        } else {
                            emptyList()
                        }
                        val firstShown = professionalSnapshot?.items?.firstOrNull()
                        val lastShown = professionalSnapshot?.items?.lastOrNull()
                        val paginationStillValid = professionalSnapshot != null &&
                            displayedStillValid &&
                            firstShown != null &&
                            lastShown != null &&
                            (!professionalSnapshot.hasMore || allChoices.any { compareProfessionalChoices(it, lastShown) > 0 }) &&
                            (!professionalSnapshot.hasPrevious || allChoices.any { compareProfessionalChoices(it, firstShown) < 0 })
                        var rebuiltChanged = false
                        val effectiveMenu = if (paginationStillValid && professionalSnapshot != null) {
                            professionalSnapshot
                        } else {
                            val page = if (availableResolution?.reopened == true) 0 else professionalSnapshot?.takeIf { it.query == null }?.page ?: 0
                            val rebuilt = buildProfessionalsSnapshot(
                                professionals,
                                selectedService,
                                page,
                                withBack = menusOnly,
                                excludedProfessionalIds = effectiveExcludedIds,
                            ) ?: return unavailableProfessionalsTransition(conversationId, now, current, resolution, menusOnly)
                            if (professionalSnapshot == null || !menuSnapshotsIdentical(professionalSnapshot, rebuilt)) {
                                saveMenu(conversationId, now, rebuilt)
                                rebuiltChanged = true
                            }
                            rebuilt
                        }
                        val shown = joinBlocks(effectiveMenu.lines(), menusFooter(menusOnly, effectiveMenu).trimStart())
                        val instructions = joinBlocks("Escolha um profissional pelo *número* ou escreva o nome:", shown)
                        val notice = professionalSnapshot?.let { professionalNotFoundNotice(current, it, text) }
                        (if (notice != null) notFound(current, notice, instructions) else engine.invalid(current, instructions))
                            .copy(menuRebuilt = rebuiltChanged || !canSelectFromMenu)
                    }
                    (selected.id == "qualquer" && professionals.isEmpty()) || (selected.id != "qualquer" && professionals.none { professionalChoice(it) == selected }) ->
                        if (selected.id == "qualquer" && resolution == EligibleProfessionalsResolution.NoDaysInNext7Days) {
                            unavailableProfessionalsTransition(conversationId, now, current, resolution, menusOnly)
                        } else {
                            professionalsMenu(
                                conversationId,
                                now,
                                current,
                                menu?.service,
                                menusOnly,
                                excludedProfessionalIds = excludedProfessionalIds,
                                precomputedResolution = resolution,
                            ).let {
                                val reply = if (resolution == EligibleProfessionalsResolution.TimezoneUnavailable) {
                                    it.reply
                                } else {
                                    joinBlocks("Esse profissional mudou ou não está disponível.", it.reply)
                                }
                                it.copy(
                                    reply = reply,
                                    messageKey = null,
                                    menuRebuilt = it.session.step == Step.PROFESSIONAL && !it.menuRendered,
                                )
                            }
                        }
                    else -> {
                        saveMenu(
                            conversationId,
                            now,
                            MenuSnapshot(
                                "ACTIVE",
                                service = menu?.service,
                                professional = selected,
                                excludedProfessionalIds = effectiveExcludedIds,
                            ),
                        )
                        engine.handle(current, selected.id).copy(menuRebuilt = optionNumber == null)
                    }
                }
            }
            Step.DATE -> {
                val dateSnapshot = menu?.takeIf { it.kind == "DATE" }
                invalidSelectedServiceTransition(conversationId, clientId, now, current, dateSnapshot ?: menu, menusOnly)?.let { return it }
                val inactiveProfessionalId = inactiveSelectedProfessionalId(current)
                if (inactiveProfessionalId != null) {
                    return inactiveProfessionalTransition(
                        conversationId,
                        now,
                        current,
                        dateSnapshot ?: menu,
                        inactiveProfessionalId,
                        menusOnly,
                        withEmojis,
                    )
                }
                val zone = businessZone() ?: return Transition(current, "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}")
                val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                if (dateSnapshot != null && menuUndelivered) {
                    return dateMenu(conversationId, now, current, menusOnly = menusOnly)
                        .let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.DATE) }
                }
                val canSelectFromMenu = !menuUndelivered
                val chosen = if (canSelectFromMenu) dateSnapshot?.choice(text.trim()) else null
                if (chosen != null) {
                    val day = try { LocalDate.parse(chosen.id) } catch (_: java.time.DateTimeException) { null }
                    if (day == null || day < today || !dayHasHours(current.professional.orEmpty(), current.service, day, current.mode == ConversationMode.BOOK)) {
                        dateMenu(
                            conversationId,
                            now,
                            current,
                            text("unavailable_day_warning"),
                            menusOnly,
                            emptyPrefix = UNAVAILABLE_DAY_REASON,
                        ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.DATE) }
                    } else {
                        Transition(current.copy(step = Step.TIME, date = chosen.id, time = null), "")
                    }
                } else {
                    val date = if (menusOnly) null else parseDate(text.trim(), today)
                    if (date == null || date < today) {
                        if (menusOnly || !canSelectFromMenu) {
                            val retry = dateMenu(
                                conversationId,
                                now,
                                current,
                                prefix = null,
                                menusOnly = menusOnly,
                                preserveIdenticalMenu = canSelectFromMenu,
                            )
                            if (retry.session.step == Step.DATE) {
                                retry.copy(
                                    messageKey = "invalid",
                                    unrecognizedInput = true,
                                    menuRebuilt = !canSelectFromMenu || reprintChangedMenu(conversationId, dateSnapshot),
                                )
                            } else {
                                retry
                            }
                        } else {
                            engine.invalid(current, "Informe uma data válida, de hoje em diante (*DD/MM* ou *DD/MM/AAAA*), ou responda com o *número*.")
                        }
                    } else Transition(current.copy(step = Step.TIME, date = date.toString(), time = null), "")
                }
            }
            Step.TIME -> {
                val timeSnapshot = menu?.takeIf { it.kind == "TIME" }
                invalidSelectedServiceTransition(conversationId, clientId, now, current, timeSnapshot ?: menu, menusOnly)?.let { return it }
                val inactiveProfessionalId = inactiveSelectedProfessionalId(current)
                if (inactiveProfessionalId != null) {
                    return inactiveProfessionalTransition(
                        conversationId,
                        now,
                        current,
                        timeSnapshot ?: menu,
                        inactiveProfessionalId,
                        menusOnly,
                        withEmojis,
                    )
                }
                if (businessZone() == null) {
                    return Transition(
                        current,
                        "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}",
                    )
                }
                if (timeSnapshot != null && menuUndelivered) {
                    return timeMenu(conversationId, now, current, menusOnly = menusOnly, page = timeSnapshot.page, withEmojis = withEmojis)
                        .let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                }
                val canSelectFromMenu = !menuUndelivered
                val askedMore = canSelectFromMenu && timeSnapshot != null && timeSnapshot.hasMore && (
                    timeSnapshot.isMoreChoice(text) ||
                        (!menusOnly && input in setOf("ver mais", "ver mais horarios", "mais horarios"))
                    )
                if (askedMore && timeSnapshot != null) {
                    return timeMenu(
                        conversationId,
                        now,
                        current,
                        menusOnly = menusOnly,
                        page = timeSnapshot.page + 1,
                        afterSlot = timeSnapshot.items.lastOrNull()?.id,
                        withEmojis = withEmojis,
                    ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                }
                val askedPrevious = canSelectFromMenu && timeSnapshot != null && timeSnapshot.hasPrevious && (
                    timeSnapshot.isPreviousChoice(text) ||
                        (!menusOnly && input in setOf("horarios anteriores", "anteriores", "ver anteriores"))
                    )
                if (askedPrevious && timeSnapshot != null) {
                    return timeMenu(
                        conversationId,
                        now,
                        current,
                        menusOnly = menusOnly,
                        page = (timeSnapshot.page - 1).coerceAtLeast(0),
                        beforeSlot = timeSnapshot.items.firstOrNull()?.id,
                        withEmojis = withEmojis,
                    ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                }
                val chosen = if (canSelectFromMenu) timeSnapshot?.choice(text.trim()) else null
                // In menusOnly mode, free text time input is refused (ConversationMenusModeTest).
                val typed = if (chosen == null && !menusOnly) parseTypedTime(text) else null
                val time = chosen?.id ?: typed
                val start = slot(current.date, time)
                val chosenAvailability = if (chosen != null && start != null && start > now) {
                    slotAvailabilityFor(current, start)
                } else null
                when {
                    chosen != null && start != null && start <= now ->
                        timeMenu(
                            conversationId,
                            now,
                            current,
                            text("past_time_warning"),
                            menusOnly,
                            page = timeSnapshot?.page ?: 0,
                            withEmojis = withEmojis,
                            fallbackPrefix = PAST_TIME_REASON,
                        ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                    chosen != null && (start == null || chosenAvailability != SlotAvailability.FREE) -> {
                        val (prefix, fallbackPrefix) = unavailableTimePrefixes(chosenAvailability ?: SlotAvailability.UNAVAILABLE)
                        timeMenu(
                            conversationId,
                            now,
                            current,
                            prefix,
                            menusOnly,
                            page = timeSnapshot?.page ?: 0,
                            withEmojis = withEmojis,
                            fallbackPrefix = fallbackPrefix,
                        ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                    }
                    start == null || start <= now ->
                        if (menusOnly || !canSelectFromMenu) {
                            val retry = timeMenu(
                                conversationId,
                                now,
                                current,
                                menusOnly = menusOnly,
                                page = timeSnapshot?.page ?: 0,
                                withEmojis = withEmojis,
                                preserveIdenticalMenu = canSelectFromMenu,
                            )
                            when (retry.session.step) {
                                Step.TIME -> retry.copy(
                                    messageKey = "invalid",
                                    unrecognizedInput = true,
                                    menuRebuilt = !canSelectFromMenu || reprintChangedMenu(conversationId, timeSnapshot),
                                )
                                Step.START -> retry
                                else -> retry.copy(unrecognizedInput = true, menuRebuilt = retry.menuRebuilt || retry.session.step == Step.DATE)
                            }
                        }
                        else engine.invalid(current, "Informe um horário futuro válido (*HH:mm*).")
                    else -> reviewFor(engine, current, requireNotNull(time), menusOnly)
                }
            }
            Step.REVIEW -> {
                val reviewCta = text(if (current.mode == ConversationMode.CANCEL) "cancel_review_cta_menus" else "review_cta_menus")
                if (menuUndelivered) {
                    // Resumo não chegou ao cliente (envio falhou ou foi cancelado): reenvia sem gravar nem contar como inválida.
                    return if (current.mode == ConversationMode.CANCEL) {
                        val target = menu?.target
                        val booking = current.targetAppointmentId?.let { db.dao().appointment(it) }
                        if (target == null || booking == null || !validBooking(booking, clientId, now) || !bookingMatchesChoice(booking, target)) {
                            staleAppointment(conversationId, menusOnly)
                        } else {
                            beginAction(conversationId, "cancelar", booking, bookingChoice(booking), menusOnly)
                        }
                    } else {
                        invalidSelectedServiceTransition(conversationId, clientId, now, current, menu, menusOnly)?.let { return it }
                        val inactiveProfessionalId = inactiveSelectedProfessionalId(current)
                        if (inactiveProfessionalId != null) {
                            return inactiveProfessionalTransition(
                                conversationId,
                                now,
                                current,
                                menu,
                                inactiveProfessionalId,
                                menusOnly,
                                withEmojis,
                            )
                        }
                        if (businessZone() == null) {
                            return Transition(
                                current,
                                "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}",
                            )
                        }
                        val time = current.time?.takeIf { it.isNotBlank() }
                        val start = slot(current.date, time)
                        val availability = if (time != null && start != null && start > now) {
                            slotAvailabilityFor(current, start)
                        } else null
                        when {
                            time == null ->
                                timeMenu(conversationId, now, current.copy(step = Step.TIME, time = null), menusOnly = menusOnly, page = menu?.page ?: 0, withEmojis = withEmojis)
                                    .let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                            start != null && start <= now ->
                                timeMenu(
                                    conversationId,
                                    now,
                                    current.copy(step = Step.TIME, time = null),
                                    text("past_time_warning"),
                                    menusOnly,
                                    page = menu?.page ?: 0,
                                    withEmojis = withEmojis,
                                    fallbackPrefix = PAST_TIME_REASON,
                                ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                            start == null || availability != SlotAvailability.FREE -> {
                                val (prefix, fallbackPrefix) = unavailableTimePrefixes(availability ?: SlotAvailability.UNAVAILABLE)
                                timeMenu(
                                    conversationId,
                                    now,
                                    current.copy(step = Step.TIME, time = null),
                                    prefix,
                                    menusOnly,
                                    page = menu?.page ?: 0,
                                    withEmojis = withEmojis,
                                    fallbackPrefix = fallbackPrefix,
                                ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                            }
                            else ->
                                reviewFor(engine, current.copy(step = Step.TIME, time = null), time, menusOnly)
                                    .takeIf { it.session.step == Step.REVIEW }
                                    ?: timeMenu(conversationId, now, current.copy(step = Step.TIME, time = null), menusOnly = menusOnly, page = menu?.page ?: 0, withEmojis = withEmojis)
                                        .let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                        }
                    }
                }
                val reviewTransition = when {
                    menusOnly && (optionNumber == 1 || confirmsBooking(current, clearYes)) -> engine.handle(current, "confirmar")
                    menusOnly && optionNumber == 2 -> if (current.mode == ConversationMode.CANCEL) {
                        mainMenu(conversationId, now, engine)
                    } else {
                        invalidSelectedServiceTransition(conversationId, clientId, now, current, menu, menusOnly)
                            ?: inactiveSelectedProfessionalId(current)?.let { inactiveId ->
                                inactiveProfessionalTransition(conversationId, now, current, menu, inactiveId, menusOnly, withEmojis)
                            }
                            ?: engine.handle(current, "voltar").copy(menuRebuilt = true)
                    }
                    menusOnly -> engine.invalid(current, reviewCta)
                    else -> engine.handle(current, text)
                }
                // A dona pode ter cancelado ou mudado pelo app depois do resumo: aí não há o que confirmar, e "ainda não foi cancelado" seria falso.
                if (menusOnly && reviewTransition.unrecognizedInput && current.mode != ConversationMode.BOOK) {
                    val booking = current.targetAppointmentId?.let { db.dao().appointment(it) }
                    val shown = menu?.target
                    if (booking == null || shown == null || !validBooking(booking, clientId, now) || !bookingMatchesChoice(booking, shown)) {
                        // Já com o menu na tela: o "2" da cliente vale na hora, e quem segue sem escolher continua contando no freio de 3.
                        return mainMenu(conversationId, now, engine).copy(
                            reply = joinBlocks("Esse agendamento mudou ou não está disponível.", MenuCopy.MAIN_LINES, MenuCopy.MAIN_FOOTER),
                            messageKey = null,
                            unrecognizedInput = true,
                            menuRebuilt = true,
                        )
                    }
                }
                val otherWish = if (menusOnly && reviewTransition.unrecognizedInput) otherWishAtReview(current.mode, text) else null
                if (otherWish != null) {
                    reviewTransition.copy(reply = joinBlocks(otherWish, reviewCta), messageKey = null)
                } else if (menusOnly && reviewTransition.unrecognizedInput) {
                    engine.invalid(reviewTransition.session, joinBlocks(notDoneYet(current.mode), reviewCta))
                } else {
                    reviewTransition
                }
            }
            // Mensagem sem lista (nada livre, nada marcado): só os números mostrados nela valem; o resto abre o menu principal.
            Step.START -> when {
                menuUndelivered -> mainMenu(conversationId, now, engine)
                menu?.kind == NO_AVAILABILITY_MENU && optionNumber == 2 ->
                    appointmentsMenu(conversationId, clientId, now, menusOnly)
                menu?.kind == NO_AVAILABILITY_MENU && optionNumber == 3 -> engine.handle(current, "atendente")
                menu?.kind == NO_APPOINTMENTS_MENU && optionNumber == 1 ->
                    if (bookingLimitReached(clientId, now)) bookingLimitRefusal(conversationId, now, menusOnly)
                    else servicesMenu(conversationId, now, menusOnly)
                else -> mainMenu(conversationId, now, engine)
            }
            Step.ASK_NAME -> mainMenu(conversationId, now, engine)
            else -> engine.handle(current, text)
        }
    }

    private suspend fun actionTransition(
        current: Session,
        text: String,
        clientId: String,
        now: Long,
        conversationId: String,
        menusOnly: Boolean,
        engine: ConversationEngine,
        menuUndelivered: Boolean = false,
    ): Transition? {
        val input = normalize(text)
        val commandInput = trimCommandFormatting(input)
        val optionNumber = menuOptionNumber(text)
        if (commandInput in APPOINTMENTS_COMMANDS) {
            return appointmentsMenu(conversationId, clientId, now, menusOnly)
        }
        if (attendantCommand(input) != null || commandInput in setOf("menu", "reiniciar")) return null
        val snapshot = MenuSnapshot.read(db.menus().get(conversationId))
        // No menu principal e nas telas de busca, "cancelar" e "remarcar" abrem a lista de agendamentos; o resto é decidido lá, por número.
        // "Mudar meu horário" e "quero cancelar" também valem na primeira mensagem e logo depois de marcar. Quem não tem horário segue
        // de onde estava: só o menu principal responde que ainda não há o que mudar.
        val opensList = when {
            current.step == Step.SERVICE && snapshot?.kind == "MAIN" -> isAppointmentCommand(text) || asksToMove(text, clientId, now)
            current.step == Step.SERVICE && snapshot?.kind == "SERVICES" || current.step == Step.PROFESSIONAL && snapshot?.kind == "PROFESSIONALS" ->
                isAppointmentCommand(text) || asksToMoveOwnBooking(text, clientId, now)
            current.step == Step.START || current.step == Step.COMPLETE -> asksAboutOwnBooking(text, clientId, now)
            else -> false
        }
        if (opensList) {
            if (snapshot?.kind == "MAIN" && db.dao().upcoming(clientId, now).isEmpty()) {
                return Transition(
                    current,
                    joinBlocks("Você ainda não tem próximos horários marcados.", MenuCopy.MAIN_LINES, MenuCopy.MAIN_FOOTER),
                    unrecognizedInput = true,
                    menuRebuilt = menuUndelivered,
                )
            }
            // Um número junto na rajada ainda é da lista de antes, não desta.
            return appointmentsMenu(conversationId, clientId, now, menusOnly).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
        }
        if (snapshot?.kind == "APPOINTMENTS") {
            if (commandInput == "voltar") return null
            if (menusOnly && optionNumber == 0) return mainMenu(conversationId, now, engine)
            if (menuUndelivered) {
                return appointmentsMenu(conversationId, clientId, now, menusOnly, page = snapshot.page)
                    .let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
            }
            val canSelectFromMenu = !menuUndelivered
            if (canSelectFromMenu) {
                if (snapshot.hasMore && snapshot.isMoreChoice(text)) {
                    return appointmentsMenu(
                        conversationId,
                        clientId,
                        now,
                        menusOnly,
                        afterItems = snapshot.items,
                        fallbackPage = snapshot.page + 1,
                    ).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                }
                if (snapshot.hasPrevious && snapshot.isPreviousChoice(text)) {
                    return appointmentsMenu(
                        conversationId,
                        clientId,
                        now,
                        menusOnly,
                        beforeItems = snapshot.items,
                        fallbackPage = (snapshot.page - 1).coerceAtLeast(0),
                    ).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
                }
                val choice = snapshot.choice(text)
                if (choice != null) {
                    val booking = db.dao().appointment(choice.id)
                    if (booking == null || !validBooking(booking, clientId, now) || !bookingMatchesChoice(booking, choice)) {
                        return staleAppointment(conversationId, menusOnly)
                    }
                    return actionCard(conversationId, now, bookingChoice(booking), menusOnly)
                }
            }
            if (menusOnly || (!input.startsWith("cancelar") && !input.startsWith("reagendar"))) {
                if (businessZone() == null) {
                    return appointmentsMenu(conversationId, clientId, now, menusOnly, page = snapshot.page)
                }
                val bookings = db.dao().upcoming(clientId, now)
                val bookingsById = bookings.associateBy { it.id }
                val displayedStillValid = snapshot.items.isNotEmpty() && snapshot.items.all { item ->
                    val booking = bookingsById[item.id]
                    booking != null &&
                        validBooking(booking, clientId, now) &&
                        bookingMatchesChoice(booking, item) &&
                        bookingChoice(booking).label == item.label
                }
                val allChoices = if (displayedStillValid) {
                    bookings.take(20).map { MenuChoice(it.id, "", bookingRevision(it)) }
                } else {
                    emptyList()
                }
                val firstShown = snapshot.items.firstOrNull()
                val lastShown = snapshot.items.lastOrNull()
                val paginationStillValid = displayedStillValid &&
                    firstShown != null &&
                    lastShown != null &&
                    (!snapshot.hasMore || allChoices.any { compareAppointmentChoices(it, lastShown) > 0 }) &&
                    (!snapshot.hasPrevious || allChoices.any { compareAppointmentChoices(it, firstShown) < 0 })
                var rebuiltChanged = false
                val effectiveMenu = if (paginationStillValid) {
                    snapshot
                } else {
                    val rebuilt = buildAppointmentsSnapshot(bookings, page = snapshot.page)
                    if (rebuilt.items.isEmpty()) {
                        return appointmentsMenu(conversationId, clientId, now, menusOnly, page = snapshot.page)
                    }
                    if (!menuSnapshotsIdentical(snapshot, rebuilt)) {
                        saveMenu(conversationId, now, rebuilt)
                        rebuiltChanged = true
                    }
                    rebuilt
                }
                return Transition(
                    Session(step = Step.SERVICE),
                    joinBlocks(
                        "Escolha um *número* da lista:",
                        effectiveMenu.lines(),
                        if (menusOnly) "0️⃣ Menu principal" else "Ou digite *menu* para sair.",
                    ),
                    unrecognizedInput = true,
                    menuRebuilt = rebuiltChanged || !canSelectFromMenu,
                )
            }
        }
        if (snapshot?.kind == "ACTION") {
            if (commandInput == "voltar" || (!menuUndelivered && snapshot.isBackChoice(text))) return appointmentsMenu(conversationId, clientId, now, menusOnly)
                .let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
            if (menusOnly && optionNumber == 0) return mainMenu(conversationId, now, engine)
            // Cartão ACTION não chegou ao cliente: qualquer entrada não-global reenvia sem agir nem contar inválida.
            if (menuUndelivered) {
                val target = snapshot.target
                val booking = target?.let { db.dao().appointment(it.id) }
                if (target == null || booking == null || !validBooking(booking, clientId, now) || !bookingMatchesChoice(booking, target)) {
                    return staleAppointment(conversationId, menusOnly)
                }
                return actionCard(conversationId, now, bookingChoice(booking), menusOnly).copy(menuRebuilt = true)
            }
            // Exact words stay accepted (they are unambiguous); only extra text after them asks for the number.
            val action = when {
                optionNumber == 1 || commandInput == "reagendar" -> "reagendar"
                optionNumber == 2 || commandInput == "cancelar" -> "cancelar"
                else -> null
            }
            if (action != null) {
                val target = snapshot.target
                val booking = target?.let { db.dao().appointment(it.id) }
                if (target == null || booking == null || !validBooking(booking, clientId, now) || !bookingMatchesChoice(booking, target)) {
                    return staleAppointment(conversationId, menusOnly)
                }
                val freshTarget = bookingChoice(booking)
                saveMenu(conversationId, now, snapshot.copy(kind = "ACTIVE", target = freshTarget, hasBack = false, rebuiltOutboxId = null, outboxId = null))
                return beginAction(conversationId, action, booking, freshTarget, menusOnly)
            }
            if (menusOnly || (!input.startsWith("cancelar ") && !input.startsWith("reagendar "))) return Transition(current,
                if (menusOnly && snapshot.hasBack) "Responda *1* para reagendar, *2* para cancelar, *3* para voltar ou *0* para o menu principal."
                else if (menusOnly) "Responda *1* para reagendar, *2* para cancelar ou *0* para o menu principal." else "Responda *1* para reagendar, *2* para cancelar ou *voltar* para consultar a lista.", unrecognizedInput = true)
        }
        if (menusOnly) return null
        val parts = stripIgnoredNameProbeCodePoints(text)
            .replace(SEARCH_WHITESPACE, " ")
            .trimUnicodeSpaces()
            .split(" ", limit = 2)
        val action = normalize(parts.first())
        if (action !in setOf("cancelar", "reagendar")) return null
        val id = parts.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            ?: return appointmentsMenu(conversationId, clientId, now, menusOnly)
        val booking = db.dao().appointment(id)
        if (!validBooking(booking, clientId, now)) return staleAppointment(conversationId, menusOnly)
        val target = bookingChoice(booking!!)
        saveMenu(conversationId, now, MenuSnapshot("ACTIVE", target = target))
        return beginAction(conversationId, action, booking, target, menusOnly)
    }

    /** O cartão de um agendamento: reagendar ou cancelar. */
    private suspend fun actionCard(conversationId: String, now: Long, target: MenuChoice, menusOnly: Boolean): Transition {
        saveMenu(conversationId, now, MenuSnapshot("ACTION", target = target, hasBack = menusOnly))
        val cta = text(if (menusOnly) "action_cta_menus" else "action_cta_hybrid")
        return Transition(Session(step = Step.SERVICE), joinBlocks(whatsappBold(target.label), "1️⃣ *Reagendar*\n2️⃣ *Cancelar*", cta))
    }

    private suspend fun inactiveRescheduleRefusal(
        conversationId: String,
        serviceId: String,
        professionalId: String,
        menusOnly: Boolean,
    ): Transition? {
        val serviceActive = db.dao().service(serviceId)?.active == true
        val professionalActive = db.dao().professional(professionalId)?.active == true
        if (serviceActive && professionalActive) return null
        db.menus().delete(conversationId)
        val reason = when {
            !serviceActive && !professionalActive -> "o serviço e o profissional não estão mais disponíveis"
            !serviceActive -> "o serviço não está mais disponível"
            else -> "o profissional não está mais disponível"
        }
        return Transition(
            Session(step = Step.START),
            "Não é possível remarcar este agendamento porque $reason. " +
                (if (menusOnly) "Volte ao menu principal: escolha *2* para cancelar o horário ou *3* para falar com o salão."
                else "Você pode cancelar o horário pelo menu ou digitar *atendente* para falar com o salão.") +
                menusFooter(menusOnly),
        )
    }

    private suspend fun staleServiceTransition(
        conversationId: String,
        now: Long,
        menusOnly: Boolean,
    ): Transition = servicesMenu(conversationId, now, menusOnly).let {
        val notice = if (it.session.step == Step.START) {
            "Esse serviço mudou ou não está disponível."
        } else {
            "Esse serviço mudou ou não está disponível. Confira a lista atualizada."
        }
        it.copy(
            reply = joinBlocks(notice, it.reply),
            messageKey = null,
            menuRebuilt = it.session.step == Step.SERVICE,
        )
    }

    private suspend fun invalidRescheduleTargetTransition(
        conversationId: String,
        clientId: String,
        now: Long,
        current: Session,
        menuSnapshot: MenuSnapshot?,
        menusOnly: Boolean,
    ): Transition? {
        if (current.mode != ConversationMode.RESCHEDULE) return null
        val target = current.targetAppointmentId?.let { db.dao().appointment(it) }
        val expected = menuSnapshot?.target
        if (expected == null || target == null || !validBooking(target, clientId, now) || !bookingMatchesChoice(target, expected)) {
            return staleAppointment(conversationId, menusOnly)
        }
        return null
    }

    private suspend fun invalidSelectedServiceTransition(
        conversationId: String,
        clientId: String,
        now: Long,
        current: Session,
        menuSnapshot: MenuSnapshot?,
        menusOnly: Boolean,
    ): Transition? {
        if (current.mode == ConversationMode.RESCHEDULE) {
            invalidRescheduleTargetTransition(conversationId, clientId, now, current, menuSnapshot, menusOnly)?.let { return it }
            return inactiveRescheduleRefusal(
                conversationId,
                current.service.orEmpty(),
                current.professional.orEmpty(),
                menusOnly,
            )
        }
        if (current.mode != ConversationMode.BOOK) return null
        val service = current.service?.let { db.dao().service(it) }
        val expectedService = menuSnapshot?.service
        if (service == null || !service.active || (expectedService != null && serviceChoice(service) != expectedService)) {
            return staleServiceTransition(conversationId, now, menusOnly)
        }
        return null
    }

    private suspend fun inactiveSelectedProfessionalId(session: Session): String? {
        val selectedProfessionalId = session.professional?.takeIf { it.isNotBlank() } ?: return null
        // Salão: num agendamento novo, a profissional que deixou de fazer o serviço também está indisponível.
        // Remarcação não exige o vínculo (o horário já existente continua valendo).
        val serviceId = session.service?.takeIf { session.mode == ConversationMode.BOOK && it.isNotBlank() }
        if (selectedProfessionalId == "qualquer") {
            val active = db.dao().activeProfessionals()
            val available = if (serviceId != null) {
                eligibleProfessionals(active, serviceId, db.dao().professionalServicesForService(serviceId))
            } else {
                active
            }
            return "qualquer".takeIf { available.isEmpty() }
        }
        if (db.dao().professional(selectedProfessionalId)?.active != true) return selectedProfessionalId
        if (serviceId != null && !performs(selectedProfessionalId, serviceId, db.dao().professionalServicesForService(serviceId))) {
            return selectedProfessionalId
        }
        return null
    }

    private suspend fun inactiveProfessionalTransition(
        conversationId: String,
        now: Long,
        current: Session,
        menuSnapshot: MenuSnapshot?,
        professionalId: String,
        menusOnly: Boolean,
        withEmojis: Boolean,
    ): Transition =
        if (current.mode == ConversationMode.RESCHEDULE) {
            inactiveRescheduleRefusal(conversationId, current.service.orEmpty(), professionalId, menusOnly)
                ?: if (current.step == Step.TIME) {
                    timeMenu(
                        conversationId,
                        now,
                        current,
                        text("occupied_time_warning"),
                        menusOnly,
                        page = menuSnapshot?.page ?: 0,
                        withEmojis = withEmojis,
                        fallbackPrefix = text("occupied_time_confirm"),
                    ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.TIME) }
                } else {
                    dateMenu(
                        conversationId,
                        now,
                        current,
                        text("unavailable_day_warning"),
                        menusOnly,
                        emptyPrefix = UNAVAILABLE_DAY_REASON,
                    ).let { it.copy(menuRebuilt = it.session.step == Step.DATE) }
                }
        } else {
            val selectedService = menuSnapshot?.service ?: current.service?.let { db.dao().service(it) }?.let(::serviceChoice)
            val serviceId = current.service ?: selectedService?.id.orEmpty()
            val excludedProfessionalIds = menuSnapshot?.excludedProfessionalIds.orEmpty()
            val resolution = resolveEligibleProfessionals(serviceId, current, now, excludedProfessionalIds)
            if (resolution == EligibleProfessionalsResolution.TimezoneUnavailable) {
                unavailableProfessionalsTransition(conversationId, now, current, resolution, menusOnly)
            } else {
                professionalsMenu(
                    conversationId,
                    now,
                    current,
                    selectedService,
                    menusOnly,
                    excludedProfessionalIds = excludedProfessionalIds,
                    precomputedResolution = resolution,
                ).let {
                    val notice = if (it.session.step == Step.START) {
                        "Esse profissional não está mais disponível."
                    } else {
                        text("unavailable_professional_warning")
                    }
                    it.copy(
                        reply = joinBlocks(notice, it.reply),
                        messageKey = null,
                        menuRebuilt = it.session.step == Step.PROFESSIONAL,
                    )
                }
            }
        }

    private suspend fun beginAction(
        conversationId: String,
        action: String,
        booking: AppointmentEntity,
        target: MenuChoice,
        menusOnly: Boolean,
    ): Transition {
        if (action == "cancelar") {
            val cta = text(if (menusOnly) "cancel_review_cta_menus" else "cancel_review_cta_hybrid")
            return Transition(
                Session(step = Step.REVIEW, mode = ConversationMode.CANCEL, targetAppointmentId = booking.id),
                joinBlocks("Cancelar ${whatsappBold(target.label)}?", cta),
                messageKey = "review",
                menuRebuilt = true,
            )
        }
        inactiveRescheduleRefusal(conversationId, booking.serviceId, booking.professionalId, menusOnly)?.let { return it }
        return Transition(Session(step = Step.DATE, service = booking.serviceId, professional = booking.professionalId,
            mode = ConversationMode.RESCHEDULE, targetAppointmentId = booking.id), "")
    }

    private suspend fun confirmExisting(
        transition: Transition,
        clientId: String,
        operationId: String,
        now: Long,
        conversationId: String,
        menusOnly: Boolean,
        preferences: ConversationPreferencesEntity,
    ): Transition {
        val session = transition.session
        val target = session.targetAppointmentId?.let { db.dao().appointment(it) }
        val expected = MenuSnapshot.read(db.menus().get(conversationId))?.target
        if (expected == null || target == null || !bookingMatchesChoice(target, expected)) return staleAppointment(conversationId, menusOnly)
        if (target.clientId != clientId ||
            (target.status != "CONFIRMED" && !(session.mode == ConversationMode.CANCEL && target.status == "CANCELLED")) ||
            (target.status == "CONFIRMED" && target.startsAtEpochMs < now)) {
            db.menus().delete(conversationId)
            return Transition(Session(step = Step.START),
                if (menusOnly) "Agendamento não encontrado ou indisponível.${menusFooter(true)}" else "Agendamento não encontrado ou indisponível. Digite *agendamentos* para consultar.")
        }
        if (session.mode == ConversationMode.CANCEL) {
            if (BookingStore(db).cancel(target.id)) {
                val values = buildMap {
                    confirmedClientName(clientId)?.let { fullName ->
                        put("client", fullName)
                        extractFirstName(fullName)?.let { put("name", it) }
                    }
                }
                return Transition(session.copy(step = Step.COMPLETE), styledText(if (menusOnly) "cancelled_details_menus" else "cancelled_details", preferences, values), messageKey = "cancelled")
            }
            db.menus().delete(conversationId)
            return Transition(
                Session(step = Step.START),
                (if (menusOnly) "Não foi possível cancelar. Para consultar seus agendamentos, escolha *2* no menu principal."
                else "Não foi possível cancelar. Consulte seus agendamentos.") + menusFooter(menusOnly),
            )
        }
        inactiveRescheduleRefusal(conversationId, target.serviceId, target.professionalId, menusOnly)?.let { return it }
        val startsAt = slot(session.date, session.time)
        if (startsAt == null || startsAt <= now) {
            return Transition(
                session.copy(step = Step.TIME, time = null),
                "",
                menuPrefix = "Esse horário já passou. O agendamento original foi mantido.",
                menuRebuilt = true,
            )
        }
        val endsAt = startsAt + (target.endsAtEpochMs - target.startsAtEpochMs)
        if (startsAt == target.startsAtEpochMs) {
            return Transition(
                session.copy(step = Step.TIME, time = null),
                "",
                menuPrefix = "Esse já é o horário do seu agendamento. Escolha outro horário.",
                menuRebuilt = true,
            )
        }
        if (!BookingStore(db).reschedule(target.id, startsAt, endsAt, operationId)) {
            return Transition(
                session.copy(step = Step.TIME, time = null),
                "",
                menuPrefix = "O agendamento original foi mantido. Esse horário ficou indisponível.",
                menuRebuilt = true,
            )
        }
        val service = db.dao().service(target.serviceId)
        val serviceName = truncateWithEllipsis(
            sanitizeInlineTemplateValue(service?.name ?: "Serviço", "Serviço"),
            MAX_CATALOG_NAME_DISPLAY_LENGTH,
        )
        val profName = truncateWithEllipsis(
            sanitizeInlineTemplateValue(db.dao().professional(target.professionalId)?.name ?: "Profissional", "Profissional"),
            MAX_CATALOG_NAME_DISPLAY_LENGTH,
        )
        val durationZone = businessZone()
        val durationDate = durationZone?.let { Instant.ofEpochMilli(startsAt).atZone(it).toLocalDate() }
        val durationMinutes = ((target.endsAtEpochMs - target.startsAtEpochMs) / 60_000L)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
        val detailsValues = buildMap {
            confirmedClientName(clientId)?.let { fullName ->
                sanitizeInlineTemplateValue(fullName).takeIf(String::isNotEmpty)?.let { put("client", it) }
                extractFirstName(fullName)?.let { put("name", it) }
            }
            put("service", serviceName)
            formatServicePrice(effectivePriceCents(target, service))?.let { put("price", it) }
            put("professional", profName)
            put("date", displayDate(session.date))
            put("time", session.time.orEmpty())
            // Remarcar mantém a janela reservada do agendamento original; a duração mostrada é a dessa janela.
            formatServiceDuration(durationMinutes, session.time, durationZone, durationDate)?.let { put("duration", it) }
        }
        return Transition(
            session.copy(step = Step.COMPLETE),
            styledText("rescheduled_details", preferences, detailsValues) + menusFooter(menusOnly),
            messageKey = "rescheduled",
        )
    }

    private suspend fun confirm(
        transition: Transition,
        current: Session,
        clientId: String,
        bookingKey: String,
        now: Long,
        conversationId: String,
        menusOnly: Boolean,
        preferences: ConversationPreferencesEntity,
    ): Transition {
        val session = transition.session
        if (bookingLimitReached(clientId, now, exceptId = bookingKey)) {
            return bookingLimitRefusal(conversationId, now, menusOnly)
        }
        val service = db.dao().service(session.service.orEmpty())
        val expected = MenuSnapshot.read(db.menus().get(conversationId))
        val expectedService = expected?.service
        val expectedProfessional = expected?.professional
        if (expectedService == null || expectedProfessional == null || expectedProfessional.id != session.professional) {
            return servicesMenu(conversationId, now, menusOnly).let {
                val notice = if (it.session.step == Step.START) {
                    "Não foi possível confirmar suas escolhas."
                } else {
                    "Vamos conferir suas escolhas novamente antes de confirmar."
                }
                it.copy(
                    reply = joinBlocks(notice, it.reply),
                    messageKey = null,
                    menuRebuilt = it.session.step == Step.SERVICE,
                )
            }
        }
        if (service == null || !service.active || serviceChoice(service) != expectedService) {
            return servicesMenu(conversationId, now, menusOnly).let {
                val notice = if (it.session.step == Step.START) {
                    "O serviço mudou ou não está mais disponível."
                } else {
                    "O serviço mudou. Confira novamente antes de confirmar."
                }
                it.copy(
                    reply = joinBlocks(notice, it.reply),
                    messageKey = null,
                    menuRebuilt = it.session.step == Step.SERVICE,
                )
            }
        }
        // Salão: só entra quem faz o serviço escolhido.
        val serviceLinks = db.dao().professionalServicesForService(service.id)
        val professionals = if (expectedProfessional.id == "qualquer") {
            eligibleProfessionals(db.dao().activeProfessionals(), service.id, serviceLinks)
        } else {
            val professional = db.dao().professional(expectedProfessional.id)
            // Mesmo profissional (mesmo id) ainda ativo: renomear durante DATE/TIME/REVIEW não descarta dia e hora escolhidos.
            // Salão: e ainda precisa fazer o serviço escolhido.
            if (professional != null && professional.active && performs(professional.id, service.id, serviceLinks)) {
                listOf(professional)
            } else {
                emptyList()
            }
        }
        if (professionals.isEmpty()) {
            val targetSession = session.copy(step = Step.PROFESSIONAL, professional = null, date = null, time = null)
            val serviceId = targetSession.service ?: expectedService.id
            val resolution = resolveEligibleProfessionals(serviceId, targetSession, now, expected.excludedProfessionalIds)
            if (resolution == EligibleProfessionalsResolution.TimezoneUnavailable) {
                return unavailableProfessionalsTransition(conversationId, now, current, resolution, menusOnly)
            }
            return professionalsMenu(
                conversationId,
                now,
                targetSession,
                expectedService,
                menusOnly,
                excludedProfessionalIds = expected.excludedProfessionalIds,
                precomputedResolution = resolution,
            ).let {
                val notice = if (it.session.step == Step.START) {
                    "O profissional mudou ou não está mais disponível."
                } else {
                    "O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar."
                }
                it.copy(
                    reply = joinBlocks(
                        notice,
                        it.reply,
                    ),
                    messageKey = null,
                    menuRebuilt = it.session.step == Step.PROFESSIONAL,
                )
            }
        }
        val startsAt = slot(session.date, session.time)
        if (startsAt == null || startsAt <= now) {
            val prefix = if (startsAt == null) UNAVAILABLE_TIME_REASON else PAST_TIME_REASON
            return Transition(session.copy(step = Step.TIME, time = null), "", menuPrefix = prefix, menuRebuilt = true)
        }
        val durationMs = service.durationMinutes * 60_000L
        val confirmZone = businessZone()
        // Em "qualquer", tenta primeiro quem oferece esse início na própria grade (mantendo ordem alfabética como desempate);
        // ordena sem filtrar para preservar o fallback se a reserva do preferido falhar.
        val candidates = if (expectedProfessional.id == "qualquer" && professionals.size >= 2) {
            if (confirmZone != null && durationMs > 0L) {
                val chosen = Instant.ofEpochMilli(startsAt).atZone(confirmZone)
                val date = chosen.toLocalDate()
                val time = chosen.toLocalTime()
                // Salão: a lista de "qualquer" já é só de quem faz o serviço; a grade olha o mesmo grupo.
                val snapshot = slotSnapshot(session, date, date, confirmZone, enforceServiceLink = true)
                val (preferred, others) = professionals.partition {
                    snapshot.offers(it.id, date, time, durationMs, now, confirmZone)
                }
                // Início solto (fim de uma marcação, próxima meia hora) só fica com quem não o tem na grade se ninguém tiver.
                val (onGrid, loose) = preferred.partition { snapshot.isGridStart(it.id, date, time, durationMs, confirmZone) }
                onGrid + loose + others
            } else {
                professionals
            }
        } else {
            professionals
        }
        val confirmDate = confirmZone?.let { Instant.ofEpochMilli(startsAt).atZone(it).toLocalDate() }
        for (professional in candidates) {
            val booking = AppointmentEntity(
                bookingKey,
                clientId,
                professional.id,
                service.id,
                startsAt,
                startsAt + durationMs,
                "CONFIRMED",
                priceCents = service.priceCents,
            )
            if (BookingStore(db).reserve(booking)) {
                val detailsValues = buildMap {
                    confirmedClientName(clientId)?.let { fullName ->
                        sanitizeInlineTemplateValue(fullName).takeIf(String::isNotEmpty)?.let { put("client", it) }
                        extractFirstName(fullName)?.let { put("name", it) }
                    }
                    put(
                        "service",
                        truncateWithEllipsis(
                            sanitizeInlineTemplateValue(service.name, "Serviço"),
                            MAX_CATALOG_NAME_DISPLAY_LENGTH,
                        ),
                    )
                    formatServicePrice(service.priceCents)?.let { put("price", it) }
                    put(
                        "professional",
                        truncateWithEllipsis(
                            sanitizeInlineTemplateValue(professional.name, "Profissional"),
                            MAX_CATALOG_NAME_DISPLAY_LENGTH,
                        ),
                    )
                    put("date", displayDate(session.date))
                    put("time", session.time.orEmpty())
                    formatServiceDuration(service.durationMinutes, session.time, confirmZone, confirmDate)?.let { put("duration", it) }
                    if (preferences.paymentMode == "PIX") {
                        sanitizePixKeyForMessage(preferences.pixKey).takeIf(String::isNotEmpty)?.let { put("pix", it) }
                    }
                }
                val details = styledText(if (menusOnly) "confirmed_details_menus" else "confirmed_details", preferences, detailsValues)
                return Transition(session.copy(step = Step.COMPLETE, professional = professional.id), details, messageKey = "confirmed")
            }
        }
        val reason = if (slotAvailabilityFor(session, startsAt) == SlotAvailability.OCCUPIED) {
            text("occupied_time_confirm")
        } else {
            UNAVAILABLE_TIME_REASON
        }
        return Transition(session.copy(step = Step.TIME, time = null), "", menuPrefix = reason, menuRebuilt = true)
    }

    private suspend fun bookingLimitReached(clientId: String, now: Long, exceptId: String? = null): Boolean {
        val client = db.dao().client(clientId)
        if (client?.source != "whatsapp") return false
        return db.dao().upcoming(clientId, now).count { exceptId == null || it.id != exceptId } >= 2
    }

    private suspend fun bookingLimitRefusal(conversationId: String, now: Long, menusOnly: Boolean): Transition {
        saveMenu(conversationId, now, MenuSnapshot("MAIN"))
        val reply = if (menusOnly) {
            joinBlocks(
                "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.",
                MenuCopy.BOOKING_LIMIT_OPTIONS + MenuCopy.menusFooter(true),
            )
        } else {
            joinBlocks(
                "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.",
                MenuCopy.BOOKING_LIMIT_OPTIONS,
                "Responda com o *número* da opção ou digite *menu* para voltar.",
            )
        }
        return Transition(Session(step = Step.SERVICE), reply, menuRebuilt = true)
    }

    private suspend fun confirmedClientName(clientId: String): String? =
        db.dao().client(clientId)?.takeIf { it.nameConfirmed }?.name
    private suspend fun saveMenu(id: String, now: Long, menu: MenuSnapshot) = db.menus().save(menu.entity(id, now))
    private fun menusFooter(menusOnly: Boolean, menu: MenuSnapshot? = null) = MenuCopy.menusFooter(menusOnly, menu?.backOptionNumber())

    /** Factory wording for structural prompts and summaries; saved edits in message_templates are ignored. */
    private fun text(key: String, values: Map<String, String> = emptyMap()): String =
        MessageTemplates.render(key, overrideBody = null, values = values)
    private fun styledText(key: String, preferences: ConversationPreferencesEntity, values: Map<String, String> = emptyMap()): String {
        val styleBody = ConversationStyles.body(
            key = key,
            presetId = preferences.stylePresetId,
            emojis = preferences.styleEmojis,
            formal = preferences.styleFormal,
            concise = preferences.styleConcise,
            withClientName = !values["name"].isNullOrBlank(),
        )
        return MessageTemplates.render(key, overrideBody = null, values = values, fallback = null, styleBody = styleBody)
    }
    private suspend fun mainMenu(id: String, now: Long, engine: ConversationEngine): Transition {
        saveMenu(id, now, MenuSnapshot("MAIN"))
        return engine.handle(Session(), "menu").let { it.copy(reply = joinBlocks(it.reply, MenuCopy.MAIN_LINES, MenuCopy.MAIN_FOOTER), messageKey = "greeting") }
    }
    private suspend fun offerableActiveServices(): List<ServiceEntity> {
        val dao = db.dao()
        val withWorkingHours = dao.allWorkingHours().mapTo(HashSet()) { it.professionalId }
        return offerableServices(
            services = dao.activeServices(),
            professionals = dao.activeProfessionals().filter { it.id in withWorkingHours },
            links = dao.allProfessionalServices(),
        )
    }

    private suspend fun eligibleProfessionalsForService(serviceId: String): List<ProfessionalEntity> {
        if (serviceId.isBlank()) return emptyList()
        val dao = db.dao()
        return eligibleProfessionals(
            professionals = dao.activeProfessionals(),
            serviceId = serviceId,
            links = dao.professionalServicesForService(serviceId),
        )
    }

    private suspend fun onlyProfessionalFor(serviceId: String): ProfessionalEntity? =
        eligibleProfessionalsForService(serviceId).singleOrNull()

    private suspend fun candidateProfessionalIds(
        professionalId: String,
        serviceId: String?,
        enforceServiceLink: Boolean,
    ): List<String> {
        val dao = db.dao()
        if (!enforceServiceLink) {
            return if (professionalId == "qualquer") dao.activeProfessionals().map { it.id }
            else listOfNotNull(dao.professional(professionalId)?.takeIf { it.active }?.id)
        }
        val sid = serviceId.orEmpty()
        if (sid.isBlank()) return emptyList()
        val links = dao.professionalServicesForService(sid)
        return if (professionalId == "qualquer") {
            eligibleProfessionals(dao.activeProfessionals(), sid, links).map { it.id }
        } else {
            val pro = dao.professional(professionalId)?.takeIf { it.active } ?: return emptyList()
            if (performs(pro.id, sid, links)) listOf(pro.id) else emptyList()
        }
    }

    /** Reimpressão por entrada inválida: só bloqueia números se a lista salva agora difere da que o cliente viu. */
    private suspend fun reprintChangedMenu(conversationId: String, shown: MenuSnapshot?): Boolean {
        val saved = MenuSnapshot.read(db.menus().get(conversationId)) ?: return true
        return shown == null || !menuSnapshotsIdentical(shown, saved)
    }

    private fun menuSnapshotsIdentical(first: MenuSnapshot, second: MenuSnapshot): Boolean =
        first.copy(rebuiltOutboxId = null, outboxId = null, before = null) == second.copy(rebuiltOutboxId = null, outboxId = null, before = null) &&
            first.items.map { it.detail } == second.items.map { it.detail }

    private data class MenuPageSlice(
        val items: List<MenuChoice>,
        val page: Int,
        val hasMore: Boolean,
        val hasPrevious: Boolean,
    )

    private fun compareCodePoints(first: String, second: String): Int {
        var i = 0
        var j = 0
        while (i < first.length && j < second.length) {
            val cp1 = first.codePointAt(i)
            val cp2 = second.codePointAt(j)
            if (cp1 != cp2) return cp1.compareTo(cp2)
            i += Character.charCount(cp1)
            j += Character.charCount(cp2)
        }
        return (first.length - i).compareTo(second.length - j)
    }

    private fun compareNamedChoices(first: MenuChoice, second: MenuChoice): Int {
        val byLabel = compareCodePoints(first.label, second.label)
        return if (byLabel != 0) byLabel else compareCodePoints(first.id, second.id)
    }

    private fun isAnyProfessionalChoice(choice: MenuChoice): Boolean =
        choice.id == "qualquer" && choice.revision == "any"

    private fun compareProfessionalChoices(first: MenuChoice, second: MenuChoice): Int {
        val firstAny = isAnyProfessionalChoice(first)
        val secondAny = isAnyProfessionalChoice(second)
        if (firstAny != secondAny) return if (firstAny) 1 else -1
        if (firstAny) return 0
        return compareNamedChoices(first, second)
    }

    private fun appointmentSortKey(choice: MenuChoice): Pair<Long, String>? {
        return try {
            val array = org.json.JSONArray(choice.revision)
            if (array.length() < 5) {
                null
            } else {
                val startsAt = when (val rawStart = array.opt(4)) {
                    is Long -> rawStart
                    is Int -> rawStart.toLong()
                    is Short -> rawStart.toLong()
                    is Byte -> rawStart.toLong()
                    else -> null
                } ?: return null
                val id = if (array.isNull(0)) choice.id else array.optString(0, choice.id).ifEmpty { choice.id }
                startsAt to id
            }
        } catch (_: org.json.JSONException) {
            null
        }
    }

    private fun compareAppointmentChoices(first: MenuChoice, second: MenuChoice): Int {
        val firstKey = appointmentSortKey(first)
        val secondKey = appointmentSortKey(second)
        if (firstKey == null || secondKey == null) return 0
        val byStart = firstKey.first.compareTo(secondKey.first)
        return if (byStart != 0) byStart else compareCodePoints(firstKey.second, secondKey.second)
    }

    private fun findMenuAnchor(
        shownItems: List<MenuChoice>,
        allChoices: List<MenuChoice>,
        fromEnd: Boolean,
        hasSortKey: (MenuChoice) -> Boolean,
        compare: (MenuChoice, MenuChoice) -> Int,
    ): MenuChoice? {
        val ordered = if (fromEnd) shownItems.asReversed() else shownItems
        for (shown in ordered) {
            val match = allChoices.firstOrNull { current ->
                current.id == shown.id && (!hasSortKey(shown) || compare(current, shown) == 0)
            }
            if (match != null) return match
        }
        val keyed = shownItems.filter(hasSortKey)
        return if (fromEnd) keyed.maxWithOrNull(compare) else keyed.minWithOrNull(compare)
    }

    private fun sliceMenuPage(
        allChoices: List<MenuChoice>,
        withBack: Boolean = false,
        page: Int = 0,
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
        hasSortKey: (MenuChoice) -> Boolean = { true },
        compare: (MenuChoice, MenuChoice) -> Int,
    ): MenuPageSlice {
        if (allChoices.isEmpty()) {
            return MenuPageSlice(emptyList(), page = 0, hasMore = false, hasPrevious = false)
        }
        val reserved = if (withBack) 1 else 0
        val maxSinglePage = MenuCopy.MAX_TIME_OPTIONS - reserved
        val firstPageWithMore = MenuCopy.FIRST_PAGE_TIME_SLOTS - reserved
        val middlePageBoth = MenuCopy.MIDDLE_PAGE_TIME_SLOTS - reserved
        val lastPageWithPrev = MenuCopy.LAST_PAGE_MAX_TIME_SLOTS - reserved

        if (afterItems.isNotEmpty()) {
            val anchor = findMenuAnchor(afterItems, allChoices, fromEnd = true, hasSortKey = hasSortKey, compare = compare)
            if (anchor != null) {
                val remainingAfter = allChoices.filter { compare(it, anchor) > 0 }
                if (remainingAfter.isNotEmpty()) {
                    val hasBefore = remainingAfter.size < allChoices.size
                    val singleLimit = if (hasBefore) lastPageWithPrev else maxSinglePage
                    val pagedLimit = if (hasBefore) middlePageBoth else firstPageWithMore
                    val hasMore = remainingAfter.size > singleLimit
                    val slice = if (hasMore) remainingAfter.take(pagedLimit) else remainingAfter
                    return MenuPageSlice(
                        items = slice,
                        page = if (hasBefore) fallbackPage.coerceAtLeast(1) else 0,
                        hasMore = hasMore,
                        hasPrevious = hasBefore,
                    )
                }
                val pages = paginateMenuItems(allChoices, withBack)
                val lastIdx = pages.lastIndex
                return MenuPageSlice(
                    items = pages[lastIdx],
                    page = lastIdx,
                    hasMore = false,
                    hasPrevious = lastIdx > 0,
                )
            }
        }

        if (beforeItems.isNotEmpty()) {
            val anchor = findMenuAnchor(beforeItems, allChoices, fromEnd = false, hasSortKey = hasSortKey, compare = compare)
            if (anchor != null) {
                val remainingBefore = allChoices.filter { compare(it, anchor) < 0 }
                if (remainingBefore.isNotEmpty()) {
                    val hasAfter = remainingBefore.size < allChoices.size
                    val firstLimit = if (hasAfter) firstPageWithMore else maxSinglePage
                    return if (remainingBefore.size <= firstLimit) {
                        MenuPageSlice(
                            items = remainingBefore,
                            page = 0,
                            hasMore = hasAfter,
                            hasPrevious = false,
                        )
                    } else {
                        val slice = remainingBefore.takeLast(if (hasAfter) middlePageBoth else lastPageWithPrev)
                        val hasPrevious = slice.size < remainingBefore.size
                        MenuPageSlice(
                            items = slice,
                            page = if (hasPrevious) fallbackPage.coerceAtLeast(1) else 0,
                            hasMore = hasAfter,
                            hasPrevious = hasPrevious,
                        )
                    }
                }
                val pages = paginateMenuItems(allChoices, withBack)
                return MenuPageSlice(
                    items = pages.first(),
                    page = 0,
                    hasMore = pages.size > 1,
                    hasPrevious = false,
                )
            }
        }

        val pages = paginateMenuItems(allChoices, withBack)
        val effectivePage = page.coerceIn(0, pages.lastIndex)
        return MenuPageSlice(
            items = pages[effectivePage],
            page = effectivePage,
            hasMore = effectivePage < pages.lastIndex,
            hasPrevious = effectivePage > 0,
        )
    }

    private fun buildServicesSnapshot(
        services: List<ServiceEntity>,
        page: Int = 0,
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
    ): MenuSnapshot? {
        val allChoices = services.map(::serviceChoice)
        if (allChoices.isEmpty()) return null
        val slice = sliceMenuPage(
            allChoices = allChoices,
            page = page,
            afterItems = afterItems,
            beforeItems = beforeItems,
            fallbackPage = fallbackPage,
            compare = ::compareNamedChoices,
        )
        return MenuSnapshot(
            kind = "SERVICES",
            items = slice.items,
            page = slice.page,
            hasMore = slice.hasMore,
            hasPrevious = slice.hasPrevious,
        )
    }

    private fun buildProfessionalsSnapshot(
        professionals: List<ProfessionalEntity>,
        service: MenuChoice?,
        page: Int = 0,
        withBack: Boolean = false,
        excludedProfessionalIds: List<String> = emptyList(),
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
    ): MenuSnapshot? {
        val choices = professionals.map(::professionalChoice)
        if (choices.isEmpty()) return null
        val allChoices = choices + listOf(ANY_PROFESSIONAL_CHOICE)
        val slice = sliceMenuPage(
            allChoices = allChoices,
            withBack = withBack,
            page = page,
            afterItems = afterItems,
            beforeItems = beforeItems,
            fallbackPage = fallbackPage,
            compare = ::compareProfessionalChoices,
        )
        return MenuSnapshot(
            kind = "PROFESSIONALS",
            items = slice.items,
            service = service,
            page = slice.page,
            hasMore = slice.hasMore,
            hasPrevious = slice.hasPrevious,
            hasBack = withBack,
            excludedProfessionalIds = excludedProfessionalIds.distinct(),
        )
    }

    private suspend fun buildAppointmentsSnapshot(
        bookings: List<AppointmentEntity>,
        page: Int = 0,
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
    ): MenuSnapshot {
        val allChoices = bookings.take(20).map { bookingChoice(it) }
        val slice = sliceMenuPage(
            allChoices = allChoices,
            page = page,
            afterItems = afterItems,
            beforeItems = beforeItems,
            fallbackPage = fallbackPage,
            hasSortKey = { appointmentSortKey(it) != null },
            compare = ::compareAppointmentChoices,
        )
        return MenuSnapshot(
            kind = "APPOINTMENTS",
            items = slice.items,
            page = slice.page,
            hasMore = slice.hasMore,
            hasPrevious = slice.hasPrevious,
        )
    }

    /** Nada a oferecer: a própria mensagem traz as saídas, e o menu salvo faz valer só os números mostrados nela. */
    private suspend fun noAvailability(id: String, now: Long, notice: String, menusOnly: Boolean): Transition {
        if (!menusOnly) {
            db.menus().delete(id)
            return Transition(Session(step = Step.START), "$notice ${MenuCopy.helpHint(false)}")
        }
        saveMenu(id, now, MenuSnapshot(NO_AVAILABILITY_MENU))
        return Transition(Session(step = Step.START), joinBlocks(notice, MenuCopy.BOOKING_LIMIT_OPTIONS + menusFooter(true)))
    }

    private fun named(choices: List<MenuChoice>): List<NamedOption> = choices.map { NamedOption(it.id, it.label) }

    /** "Opa", "valeu" sozinhos. Serviço ou profissional com esse nome ganha. */
    private suspend fun greetingOf(text: String): Greeting? {
        if (splitGreeting(text).whole == null) return null
        val names = db.dao().activeServices().map { it.name } + db.dao().activeProfessionals().map { it.name }
        return splitGreeting(text, names).whole
    }

    /**
     * Cumprimento no lugar da resposta: o robô cumprimenta e repete a pergunta do passo, sem "não entendi". Continua contando no freio
     * de 3 mensagens, porque outro robô também cumprimenta.
     */
    private suspend fun greeted(transition: Transition, text: String): Transition {
        if (!transition.unrecognizedInput) return transition
        val greeting = greetingOf(text) ?: return transition
        val question = if (transition.messageKey == "invalid") {
            transition.reply.removePrefix(ConversationPreferencesEntity().invalidInput).trimStart()
        } else {
            transition.reply
        }
        return transition.copy(reply = joinBlocks(greeting.answer, question), messageKey = null)
    }

    /**
     * Toda resposta que não decide, na conferência, diz que nada foi feito e o que o 1 faz: "valeu" não parece que já marcou, e quem
     * escreve de um jeito que o robô não conhece ("surgiu um imprevisto") não responde 1 achando que desistiu.
     */
    private fun notDoneYet(mode: ConversationMode): String = when (mode) {
        ConversationMode.CANCEL -> "Seu horário ainda *não foi cancelado*. Para cancelar, responda *1*."
        ConversationMode.RESCHEDULE -> "Seu horário ainda *não foi mudado*. Para *mudar* o horário, responda *1*."
        ConversationMode.BOOK -> "Seu horário ainda *não está marcado*. Para *marcar*, responda *1*."
    }

    /**
     * "Cancelar" na conferência da remarcação: o 1 logo abaixo muda o horário, não cancela, e o robô tem de dizer isso. O mesmo vale para
     * "remarcar" na conferência do cancelamento. Nada é decidido aqui. Nulo: a resposta de sempre.
     */
    private fun otherWishAtReview(mode: ConversationMode, text: String): String? {
        val inMainMenu = "responda *0* e escolha *2* no menu principal."
        return when {
            mode == ConversationMode.CANCEL && speaksOfRescheduling(text) ->
                "Seu horário ainda *não foi cancelado*.\n\nPara *remarcar*, $inMainMenu\n\nPara *cancelar* mesmo:"
            !speaksOfCancelling(text) -> null
            mode == ConversationMode.CANCEL -> notDoneYet(mode)
            mode == ConversationMode.RESCHEDULE ->
                "Seu horário ainda *não foi mudado*.\n\nPara *cancelar* o agendamento, $inMainMenu\n\nPara ficar com o *novo horário*:"
            else -> "Este horário ainda *não está marcado*.\n\nSe não quer mais, responda *0*.\n\nPara *marcar* este horário:"
        }
    }

    private suspend fun searchServices(text: String): NameSearch =
        if (menuOptionNumber(text) != null) NameSearch.NotASearch
        else searchService(text, named(offerableActiveServices().map(::serviceChoice)))

    /** "Mudar minha escova" só fala de um horário para quem tem um; para as outras continua sendo busca de serviço. */
    private suspend fun asksToMove(text: String, clientId: String, now: Long): Boolean =
        asksToMoveBooking(text, hasBooking = db.dao().upcoming(clientId, now).isNotEmpty(), search = ::searchServices)

    private suspend fun asksToMoveOwnBooking(text: String, clientId: String, now: Long): Boolean =
        db.dao().upcoming(clientId, now).isNotEmpty() && asksToMoveBooking(text, search = ::searchServices)

    /** "Quero cancelar", "mudar meu horário", de quem tem horário marcado. Só abre a lista. */
    private suspend fun asksAboutOwnBooking(text: String, clientId: String, now: Long): Boolean =
        isAppointmentCommand(text) && db.dao().upcoming(clientId, now).isNotEmpty() || asksToMoveOwnBooking(text, clientId, now)

    /** Salão: só quem faz o serviço escolhido e não foi tirado desta lista por falta de vaga. */
    private suspend fun searchablePeople(serviceId: String, excludedIds: List<String>): List<MenuChoice> {
        val people = eligibleProfessionalsForService(serviceId).filterNot { it.id in excludedIds }
        return if (people.isEmpty()) emptyList() else people.map(::professionalChoice) + ANY_PROFESSIONAL_CHOICE
    }

    private suspend fun searchPeople(text: String, people: List<MenuChoice>): NameSearch =
        // "Escova" na lista de pessoas é um serviço, não o apelido de alguém.
        if (menuOptionNumber(text) != null) NameSearch.NotASearch
        else searchProfessional(text, named(people), nicknames = searchServices(text).ids().isEmpty())

    /**
     * O serviço que a cliente escolheu escrevendo: um sim claro ao "Você quis dizer?" ou o nome igual de um item que está na tela, com o
     * preço que ela viu. Nome igual fora da tela (outra página) vira pergunta, que mostra o preço antes.
     */
    private suspend fun writtenService(menu: MenuSnapshot, text: String, clearYes: Boolean): MenuChoice? {
        if (clearYes) return menu.suggestion
        val found = searchServices(text) as? NameSearch.Found ?: return null
        return menu.items.firstOrNull { it.id == found.id }
    }

    private suspend fun writtenProfessional(current: Session, menu: MenuSnapshot, text: String, clearYes: Boolean): MenuChoice? {
        if (clearYes) return menu.suggestion
        val people = searchablePeople(current.service ?: menu.service?.id.orEmpty(), menu.excludedProfessionalIds)
        val found = searchPeople(text, people) as? NameSearch.Found ?: return null
        return menu.items.firstOrNull { it.id == found.id } ?: people.first { it.id == found.id }
    }

    /** Página da lista curta a mostrar de novo: a mesma quando não chegou, a seguinte ou a anterior; nulo quando não é isso. */
    private fun searchPage(menu: MenuSnapshot, text: String, menuUndelivered: Boolean): Int? = when {
        menuUndelivered -> menu.page
        menu.hasMore && menu.isMoreChoice(text) -> menu.page + 1
        menu.hasPrevious && menu.isPreviousChoice(text) -> (menu.page - 1).coerceAtLeast(0)
        else -> null
    }

    /** Lista curta e nome escrito na tela de serviços. Nulo: a tela segue como sempre. */
    private suspend fun serviceSearchTransition(
        id: String,
        now: Long,
        menu: MenuSnapshot,
        text: String,
        menusOnly: Boolean,
        menuUndelivered: Boolean,
    ): Transition? {
        if (menu.query != null) {
            // "Opa" diante de "Você quis dizer Manicure?": repete a mesma pergunta.
            if (!menuUndelivered && greetingOf(text) != null) {
                serviceSearchMenu(id, now, menu.query, menu.page)?.let { return it.copy(unrecognizedInput = true) }
            }
            val page = searchPage(menu, text, menuUndelivered)
            if (page != null) serviceSearchMenu(id, now, menu.query, page)?.let { return it }
            if (page != null || menu.isBackChoice(text) || deniesSuggestion(menu, text)) {
                return servicesMenu(id, now, menusOnly).let { it.copy(menuRebuilt = it.session.step == Step.SERVICE) }
            }
        }
        // Lista que não chegou é reenviada pelo caminho de sempre, sem escolher nem contar erro.
        if (menuUndelivered || writtenService(menu, text, clearYes = false) != null) return null
        // Achar com dúvida conta no freio de 3 mensagens: outro robô também acharia para sempre.
        return serviceSearchMenu(id, now, text.trim(), 0)?.copy(unrecognizedInput = true)
    }

    private suspend fun professionalSearchTransition(
        id: String,
        now: Long,
        current: Session,
        menu: MenuSnapshot,
        text: String,
        menusOnly: Boolean,
        menuUndelivered: Boolean,
    ): Transition? {
        if (menu.query != null) {
            if (!menuUndelivered && greetingOf(text) != null) {
                professionalSearchMenu(id, now, current, menu, menu.query, menu.page)?.let { return it.copy(unrecognizedInput = true) }
            }
            val page = searchPage(menu, text, menuUndelivered)
            if (page != null) professionalSearchMenu(id, now, current, menu, menu.query, page)?.let { return it }
            if (page != null || menu.isBackChoice(text) || deniesSuggestion(menu, text)) {
                // Se a lista toda não puder sair agora, o nome recusado não fica salvo à espera de um "ok".
                saveMenu(id, now, MenuSnapshot("PROFESSIONALS", service = menu.service, excludedProfessionalIds = menu.excludedProfessionalIds))
                return professionalsMenu(
                    id,
                    now,
                    current,
                    menu.service,
                    menusOnly,
                    header = text("professional_question"),
                    excludedProfessionalIds = menu.excludedProfessionalIds,
                ).let { it.copy(menuRebuilt = it.session.step == Step.PROFESSIONAL) }
            }
        }
        if (menuUndelivered || writtenProfessional(current, menu, text, clearYes = false) != null) return null
        // Colega tirada da lista por falta de vaga e que voltou a ter: pergunta por ela, em vez de negar um horário que existe.
        val shown = excludedColleague(current, menu, text)?.takeIf { hasFreeDay(current, menu, it, now) }
            ?.let { back -> menu.copy(excludedProfessionalIds = menu.excludedProfessionalIds - back) } ?: menu
        return professionalSearchMenu(id, now, current, shown, text.trim(), 0)?.copy(unrecognizedInput = true)
    }

    /** Refaz a busca a cada página: o catálogo pode ter mudado. Nulo = nada mais combina. */
    private suspend fun serviceSearchMenu(id: String, now: Long, query: String, page: Int): Transition? {
        val services = offerableActiveServices().associateBy { it.id }
        val choices = searchServices(query).ids().mapNotNull { services[it]?.let(::serviceChoice) }
        val menu = searchSnapshot("SERVICES", choices, query, page) ?: return null
        return searchMenu(id, now, menu, Session(step = Step.SERVICE), "Responda com o *número* do serviço.", "Ver todos os serviços")
    }

    private suspend fun professionalSearchMenu(
        id: String,
        now: Long,
        current: Session,
        shown: MenuSnapshot,
        query: String,
        page: Int,
    ): Transition? {
        val people = searchablePeople(current.service ?: shown.service?.id.orEmpty(), shown.excludedProfessionalIds)
        val choices = searchPeople(query, people).ids().mapNotNull { id -> people.firstOrNull { it.id == id } }
        val menu = searchSnapshot("PROFESSIONALS", choices, query, page)
            ?.copy(service = shown.service, excludedProfessionalIds = shown.excludedProfessionalIds) ?: return null
        return searchMenu(
            id,
            now,
            menu,
            current.copy(step = Step.PROFESSIONAL, professional = null, date = null, time = null),
            "Responda com o *número* do profissional.",
            "Ver todos os profissionais",
        )
    }

    private fun searchSnapshot(kind: String, choices: List<MenuChoice>, query: String, page: Int): MenuSnapshot? {
        if (choices.isEmpty()) return null
        val pages = paginateMenuItems(choices, withBack = true)
        val effectivePage = page.coerceIn(0, pages.lastIndex)
        return MenuSnapshot(
            kind = kind,
            items = pages[effectivePage],
            page = effectivePage,
            hasMore = effectivePage < pages.lastIndex,
            hasPrevious = effectivePage > 0,
            hasBack = true,
            query = query,
        )
    }

    /** Os números mudam de sentido na lista curta: `menuRebuilt` faz valer só a resposta a ela, nunca à lista anterior. */
    private suspend fun searchMenu(id: String, now: Long, menu: MenuSnapshot, session: Session, instruction: String, showAll: String): Transition {
        saveMenu(id, now, menu)
        val exits = "${MenuCopy.numberPrefix(requireNotNull(menu.backOptionNumber()))} $showAll\n0️⃣ Menu principal"
        val body = menu.suggestion?.let { choice ->
            val name = boldCatalogName(choice.label).ifEmpty { "este" }
            joinBlocks("Você quis dizer ${listOf(name, choice.detail).filter { it.isNotBlank() }.joinToString(" ")}?", "1️⃣ Sim\n$exits")
        } ?: joinBlocks("Encontrei estas opções:", menu.lines(), "$instruction\n$exits")
        return Transition(session, body, menuRebuilt = true)
    }

    private fun notFound(current: Session, notice: String, instructions: String) =
        Transition(current, joinBlocks(notice, instructions), unrecognizedInput = true)

    /** A colega que a cliente citou, quando é uma só e ninguém da lista mostrada combina. */
    private suspend fun colleagueOutsideList(current: Session, menu: MenuSnapshot, text: String): ProfessionalEntity? {
        val people = searchablePeople(current.service ?: menu.service?.id.orEmpty(), menu.excludedProfessionalIds)
        if (people.isEmpty() || searchPeople(text, people) != NameSearch.NotFound) return null
        val everyone = db.dao().activeProfessionals()
        val known = searchPeople(text, everyone.map(::professionalChoice)).ids().singleOrNull()
        return everyone.firstOrNull { it.id == known }
    }

    private suspend fun excludedColleague(current: Session, menu: MenuSnapshot, text: String): String? {
        if (menu.excludedProfessionalIds.isEmpty()) return null
        val id = colleagueOutsideList(current, menu, text)?.id ?: return null
        val doesService = eligibleProfessionalsForService(current.service ?: menu.service?.id.orEmpty()).any { it.id == id }
        return id.takeIf { doesService && it in menu.excludedProfessionalIds }
    }

    private suspend fun hasFreeDay(current: Session, menu: MenuSnapshot, professionalId: String, now: Long): Boolean {
        val zone = businessZone() ?: return false
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val probe = current.copy(service = current.service ?: menu.service?.id, professional = professionalId)
        val durationMs = sessionDurationMs(probe)
        if (durationMs <= 0L) return false
        val slots = slotSnapshot(probe, today, today.plusDays(6), zone, enforceServiceLink = true)
        return (0..6L).any { slots.hasAnySlotForProfessional(professionalId, today.plusDays(it), durationMs, now, zone) }
    }

    /**
     * Nulo = o texto não era um nome, ou a lista mudou toda. Colega que não faz este serviço, ou sem vaga (já conferida na agenda por
     * [professionalSearchTransition]), é dita pelo nome; o resto não é repetido de volta.
     */
    private suspend fun professionalNotFoundNotice(current: Session, menu: MenuSnapshot, text: String): String? {
        val serviceId = current.service ?: menu.service?.id.orEmpty()
        val people = searchablePeople(serviceId, menu.excludedProfessionalIds)
        if (people.isEmpty() || searchPeople(text, people) != NameSearch.NotFound) return null
        val colleague = colleagueOutsideList(current, menu, text)
        val name = colleague?.let { boldCatalogName(it.name) }.orEmpty()
        if (name.isEmpty()) return "Não encontrei esse profissional."
        if (eligibleProfessionalsForService(serviceId).any { it.id == colleague?.id }) return "$name não tem horário livre nos próximos 7 dias."
        val service = boldCatalogName(db.dao().service(serviceId)?.name.orEmpty())
        return "$name não faz ${service.ifEmpty { "esse serviço" }}."
    }

    private fun boldCatalogName(name: String): String =
        whatsappBold(truncateWithEllipsis(sanitizeInlineTemplateValue(name), MAX_CATALOG_NAME_DISPLAY_LENGTH))

    private suspend fun servicesMenu(
        id: String,
        now: Long,
        menusOnly: Boolean,
        page: Int = 0,
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
    ): Transition {
        val menu = buildServicesSnapshot(
            offerableActiveServices(),
            page = page,
            afterItems = afterItems,
            beforeItems = beforeItems,
            fallbackPage = fallbackPage,
        ) // Salão: só serviço que alguém faz
        if (menu == null) {
            return noAvailability(id, now, "Nenhum serviço disponível no momento.", menusOnly)
        }
        saveMenu(id, now, menu)
        val lines = menu.lines()
        val instruction = if (menusOnly) {
            MenuCopy.SERVICE_INSTRUCTION + menusFooter(true)
        } else {
            "Responda com o *número* ou digite *menu* para voltar."
        }
        val body = joinBlocks(text("service_question"), lines, instruction)
        return Transition(Session(step = Step.SERVICE), body, messageKey = "choose_service")
    }
    private sealed interface EligibleProfessionalsResolution {
        data class Available(
            val professionals: List<ProfessionalEntity>,
            val excludedProfessionalIds: List<String>,
            val reopened: Boolean = false,
        ) : EligibleProfessionalsResolution

        data object NoDaysInNext7Days : EligibleProfessionalsResolution
        data object NoEligibleProfessionals : EligibleProfessionalsResolution
        data object TimezoneUnavailable : EligibleProfessionalsResolution
    }

    private suspend fun resolveEligibleProfessionals(
        serviceId: String,
        current: Session,
        now: Long,
        excludedProfessionalIds: List<String>,
    ): EligibleProfessionalsResolution {
        val allEligible = eligibleProfessionalsForService(serviceId)
        if (allEligible.isEmpty()) return EligibleProfessionalsResolution.NoEligibleProfessionals
        val normalizedExcluded = excludedProfessionalIds.distinct()
        if (normalizedExcluded.isEmpty()) {
            return EligibleProfessionalsResolution.Available(allEligible, emptyList())
        }
        val excludedSet = normalizedExcluded.toSet()
        val remaining = allEligible.filterNot { it.id in excludedSet }
        if (remaining.isNotEmpty()) {
            return EligibleProfessionalsResolution.Available(remaining, normalizedExcluded)
        }
        // Quando todos os não excluídos sumiram (desativados/desvinculados), reavalia excluídos nos próximos 7 dias.
        val zone = businessZone() ?: return EligibleProfessionalsResolution.TimezoneUnavailable
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val week = (0..6L).map { today.plusDays(it) }
        val probeSession = current.copy(service = serviceId, professional = "qualquer")
        val durationMs = sessionDurationMs(probeSession)
        val enforceLink = probeSession.mode == ConversationMode.BOOK
        val reopenedIds = if (durationMs > 0L) {
            val candidateSnapshot = slotSnapshot(probeSession, week.first(), week.last(), zone, enforceLink)
            allEligible.map { it.id }
                .filter { pid -> week.any { day -> candidateSnapshot.hasAnySlotForProfessional(pid, day, durationMs, now, zone) } }
                .toSet()
        } else {
            emptySet()
        }
        if (reopenedIds.isEmpty()) {
            return EligibleProfessionalsResolution.NoDaysInNext7Days
        }
        val effectiveExcluded = normalizedExcluded.filterNot { it in reopenedIds }
        val effectiveExcludedSet = effectiveExcluded.toSet()
        val reopenedProfessionals = allEligible.filterNot { it.id in effectiveExcludedSet }
        return EligibleProfessionalsResolution.Available(
            professionals = reopenedProfessionals,
            excludedProfessionalIds = effectiveExcluded,
            reopened = true,
        )
    }

    private suspend fun unavailableProfessionalsTransition(
        id: String,
        now: Long,
        current: Session,
        resolution: EligibleProfessionalsResolution,
        menusOnly: Boolean,
    ): Transition = when (resolution) {
        EligibleProfessionalsResolution.NoDaysInNext7Days ->
            noAvailability(id, now, "Nenhum dia disponível nos próximos 7 dias.", menusOnly)
        EligibleProfessionalsResolution.NoEligibleProfessionals ->
            noAvailability(id, now, "Nenhum profissional disponível no momento.", menusOnly)
        EligibleProfessionalsResolution.TimezoneUnavailable -> Transition(
            current,
            "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}" + menusFooter(menusOnly),
            menuRendered = true,
        )
        is EligibleProfessionalsResolution.Available ->
            error("Expected unavailable professionals resolution")
    }

    private suspend fun professionalsMenu(
        id: String,
        now: Long,
        current: Session,
        service: MenuChoice?,
        menusOnly: Boolean,
        page: Int = 0,
        header: String? = null,
        excludedProfessionalIds: List<String> = emptyList(),
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
        precomputedResolution: EligibleProfessionalsResolution? = null,
    ): Transition {
        // Salão: só entra quem faz o serviço escolhido.
        val serviceId = current.service ?: service?.id.orEmpty()
        val resolution = precomputedResolution
            ?: resolveEligibleProfessionals(serviceId, current, now, excludedProfessionalIds)
        if (resolution !is EligibleProfessionalsResolution.Available) {
            return unavailableProfessionalsTransition(id, now, current, resolution, menusOnly)
        }
        val effectivePage = if (resolution.reopened) 0 else page
        val effectiveAfter = if (resolution.reopened) emptyList() else afterItems
        val effectiveBefore = if (resolution.reopened) emptyList() else beforeItems
        val effectiveFallbackPage = if (resolution.reopened) 0 else fallbackPage
        val menu = buildProfessionalsSnapshot(
            resolution.professionals,
            service,
            page = effectivePage,
            withBack = menusOnly,
            excludedProfessionalIds = resolution.excludedProfessionalIds,
            afterItems = effectiveAfter,
            beforeItems = effectiveBefore,
            fallbackPage = effectiveFallbackPage,
        )
        if (menu == null) {
            return noAvailability(id, now, "Nenhum profissional disponível no momento.", menusOnly)
        }
        saveMenu(id, now, menu)
        val lines = menu.lines()
        val instruction = if (menusOnly) {
            MenuCopy.PROFESSIONAL_INSTRUCTION + menusFooter(true, menu)
        } else {
            "Responda com o *número* ou digite *voltar*."
        }
        val body = joinBlocks(header ?: text("professional_question"), lines, instruction)
        return Transition(
            current.copy(step = Step.PROFESSIONAL, professional = null, date = null, time = null),
            body,
            messageKey = if (header == null) "choose_professional" else null,
            menuRendered = header != null,
        )
    }
    private suspend fun dayHasHours(
        professionalId: String,
        serviceId: String?,
        date: LocalDate,
        enforceServiceLink: Boolean,
    ): Boolean {
        val dao = db.dao()
        val professionals = candidateProfessionalIds(professionalId, serviceId, enforceServiceLink)
        return professionals.any { dao.workingHoursFor(it, date.dayOfWeek.value).isNotEmpty() }
    }
    private suspend fun availableDaysFor(
        session: Session,
        week: List<LocalDate>,
        durationMs: Long,
        now: Long,
        zone: ZoneId,
        enforceServiceLink: Boolean,
    ): List<LocalDate> = if (durationMs > 0L) {
        // Salão: com o vínculo ligado (agendar), só conta quem faz o serviço escolhido.
        val snapshot = slotSnapshot(session, week.first(), week.last(), zone, enforceServiceLink)
        week.filter { day -> snapshot.hasAnySlotFor(day, durationMs, now, zone) }
    } else {
        emptyList()
    }
    private suspend fun dateMenu(
        id: String,
        now: Long,
        session: Session,
        prefix: String? = null,
        menusOnly: Boolean = false,
        nonEmptyNotice: String? = null,
        emptyPrefix: String? = prefix,
        preserveIdenticalMenu: Boolean = false,
    ): Transition {
        val zone = businessZone() ?: return Transition(session, "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}", menuRendered = true)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        // Only offer days that still have a free slot: "Hoje" after the last slot of the day (or a fully
        // booked day) would lead the client straight to "no times available".
        val durationMs = sessionDurationMs(session)
        val enforceLink = session.mode == ConversationMode.BOOK
        val week = (0..6L).map { today.plusDays(it) }
        val days = availableDaysFor(session, week, durationMs, now, zone, enforceLink)
        if (days.isEmpty()) {
            val specificProfessionalId = session.professional?.takeIf { it.isNotBlank() && it != "qualquer" }
            if (session.mode == ConversationMode.BOOK && specificProfessionalId != null) {
                val expected = MenuSnapshot.read(db.menus().get(id))
                val previousExcluded = expected?.excludedProfessionalIds.orEmpty()
                val tentativeExcluded = (previousExcluded + specificProfessionalId).distinct()
                val allEligibleIds = eligibleProfessionalsForService(session.service.orEmpty()).map { it.id }
                val candidateSnapshot = if (durationMs > 0L) {
                    slotSnapshot(session.copy(professional = "qualquer"), week.first(), week.last(), zone, enforceLink)
                } else {
                    null
                }
                suspend fun hasFreeDay(pid: String): Boolean = if (candidateSnapshot != null) {
                    week.any { day -> candidateSnapshot.hasAnySlotForProfessional(pid, day, durationMs, now, zone) }
                } else {
                    false
                }
                val tentativeExcludedSet = tentativeExcluded.toSet()
                val remainingHasDay = allEligibleIds
                    .filterNot { it in tentativeExcludedSet }
                    .any { hasFreeDay(it) }
                val effectiveExcluded = if (remainingHasDay) {
                    tentativeExcluded
                } else {
                    val allEligibleSet = allEligibleIds.toSet()
                    val reopenedIds = previousExcluded
                        .filter { it != specificProfessionalId && it in allEligibleSet && hasFreeDay(it) }
                        .toSet()
                    if (reopenedIds.isNotEmpty()) {
                        tentativeExcluded.filterNot { it in reopenedIds }
                    } else {
                        null
                    }
                }
                if (effectiveExcluded != null) {
                    val selectedService = expected?.service ?: session.service?.let { db.dao().service(it) }?.let(::serviceChoice)
                    val rawName = db.dao().professional(specificProfessionalId)?.name
                        ?: expected?.professional?.takeIf { it.id == specificProfessionalId }?.label
                    val boldName = whatsappBold(truncateWithEllipsis(sanitizeInlineTemplateValue(rawName.orEmpty()), MAX_CATALOG_NAME_DISPLAY_LENGTH))
                    val noDaysNotice = if (boldName.isNotEmpty()) {
                        "$boldName não tem horário livre nos próximos 7 dias. Escolha outro profissional:"
                    } else {
                        "Esse profissional não tem horário livre nos próximos 7 dias. Escolha outro profissional:"
                    }
                    return professionalsMenu(
                        id = id,
                        now = now,
                        current = session,
                        service = selectedService,
                        menusOnly = menusOnly,
                        header = joinBlocks(emptyPrefix.orEmpty(), noDaysNotice),
                        excludedProfessionalIds = effectiveExcluded,
                    ).let { it.copy(menuRendered = true, menuRebuilt = it.session.step == Step.PROFESSIONAL) }
                }
            }
            return noAvailability(id, now, "Nenhum dia disponível nos próximos 7 dias.", menusOnly).let {
                it.copy(reply = joinBlocks(emptyPrefix.orEmpty(), it.reply), menuRendered = true)
            }
        }
        val expected = MenuSnapshot.read(db.menus().get(id))
        val menu = MenuSnapshot(
            "DATE",
            days.map { day ->
                val base = when (day) {
                    today -> "Hoje "
                    today.plusDays(1) -> "Amanhã "
                    else -> day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale("pt", "BR")) + " "
                }
                MenuChoice(day.toString(), base + day.format(DateTimeFormatter.ofPattern("dd/MM")), day.toString())
            },
            expected?.service,
            expected?.professional,
            expected?.target,
            hasBack = menusOnly,
            excludedProfessionalIds = expected?.excludedProfessionalIds.orEmpty(),
        )
        if (!preserveIdenticalMenu || expected == null || !menuSnapshotsIdentical(expected, menu)) {
            saveMenu(id, now, menu)
        }
        val hasNotice = !prefix.isNullOrBlank() || !nonEmptyNotice.isNullOrBlank()
        val body = joinBlocks(
            prefix.orEmpty(),
            nonEmptyNotice.orEmpty(),
            menu.lines(),
            text(if (menusOnly) "date_instruction_menus" else "date_instruction_hybrid") + menusFooter(menusOnly, menu),
        )
        // Com aviso no topo, omite o título da pergunta para não brigar com o motivo.
        return Transition(
            session.copy(step = Step.DATE, date = null, time = null),
            body,
            messageKey = if (hasNotice) null else "choose_date",
            menuRendered = true,
        )
    }
    private suspend fun timeMenu(
        id: String,
        now: Long,
        session: Session,
        prefix: String? = null,
        menusOnly: Boolean = false,
        page: Int = 0,
        afterSlot: String? = null,
        beforeSlot: String? = null,
        withEmojis: Boolean = true,
        fallbackPrefix: String? = prefix,
        preserveIdenticalMenu: Boolean = false,
    ): Transition {
        val zone = businessZone() ?: return Transition(session, "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}", menuRendered = true)
        val date = session.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val service = session.service?.let { db.dao().service(it) }
        val durationMs = sessionDurationMs(session)
        val allSlots = if (date == null || durationMs <= 0L) emptyList() else availableSlots(session, date, durationMs, now, zone, session.mode == ConversationMode.BOOK)
        if (allSlots.isEmpty()) {
            return dateMenu(
                id = id,
                now = now,
                session = session.copy(step = Step.DATE, date = null, time = null),
                prefix = fallbackPrefix,
                menusOnly = menusOnly,
                nonEmptyNotice = text("no_slots_warning"),
            ).let { it.copy(menuRebuilt = it.menuRebuilt || it.session.step == Step.DATE) }
        }
        val pages = paginateTimeSlots(allSlots, withBack = menusOnly)
        var noFurtherSlots = false
        val effectivePage = when {
            afterSlot != null -> {
                val firstAfter = allSlots.firstOrNull { it > afterSlot }
                if (firstAfter != null) {
                    pages.indexOfFirst { firstAfter in it }.coerceAtLeast(0)
                } else {
                    noFurtherSlots = true
                    pages.lastIndex
                }
            }
            beforeSlot != null -> {
                val lastBefore = allSlots.lastOrNull { it < beforeSlot }
                if (lastBefore != null) {
                    pages.indexOfFirst { lastBefore in it }.coerceAtLeast(0)
                } else {
                    0
                }
            }
            else -> page.coerceIn(0, pages.lastIndex)
        }
        val pageSlots = pages[effectivePage]
        val hasMore = effectivePage < pages.lastIndex
        val hasPrevious = effectivePage > 0
        val effectivePrefix = if (noFurtherSlots) prefix ?: text("no_more_times_warning") else prefix
        val expected = MenuSnapshot.read(db.menus().get(id))
        val menu = MenuSnapshot(
            kind = "TIME",
            items = pageSlots.map { MenuChoice(it, it, session.date.orEmpty()) },
            service = expected?.service ?: service?.let(::serviceChoice),
            professional = expected?.professional,
            target = expected?.target,
            page = effectivePage,
            hasMore = hasMore,
            hasPrevious = hasPrevious,
            hasBack = menusOnly,
            excludedProfessionalIds = expected?.excludedProfessionalIds.orEmpty(),
        )
        if (!preserveIdenticalMenu || expected == null || !menuSnapshotsIdentical(expected, menu)) {
            saveMenu(id, now, menu)
        }
        val body = joinBlocks(
            effectivePrefix.orEmpty(),
            menu.timeLines(withEmojis = withEmojis),
            text(if (menusOnly) "time_instruction_menus" else "time_instruction_hybrid") + menusFooter(menusOnly, menu),
        )
        return Transition(
            session.copy(step = Step.TIME, time = null),
            body,
            messageKey = if (effectivePrefix.isNullOrBlank()) "choose_time" else null,
            menuRendered = true,
        )
    }
    private suspend fun availableSlots(
        session: Session,
        date: LocalDate,
        durationMs: Long,
        now: Long,
        zone: ZoneId,
        enforceServiceLink: Boolean,
    ): List<String> {
        val formatter = DateTimeFormatter.ofPattern("HH:mm")
        return slotSnapshot(session, date, date, zone, enforceServiceLink).slotsFor(date, durationMs, now, zone).map { it.format(formatter) }
    }

    /** Agenda data read once for the requested date window, pre-indexed by professional and weekday. */
    private class SlotSnapshot(
        val professionals: List<String>,
        private val index: FreeSlotsIndex?,
        val excludedStartEpochMs: Long? = null,
    ) {
        fun hasAnySlotFor(date: LocalDate, durationMs: Long, now: Long, zone: ZoneId): Boolean {
            val slotIndex = index ?: return false
            if (professionals.isEmpty() || durationMs <= 0L) return false
            return professionals.any { pid ->
                slotIndex.hasAnyFreeSlot(date, durationMs, now, zone, pid, excludedStartEpochMs)
            }
        }

        fun hasAnySlotForProfessional(
            professionalId: String,
            date: LocalDate,
            durationMs: Long,
            now: Long,
            zone: ZoneId,
        ): Boolean {
            val slotIndex = index ?: return false
            if (professionalId !in professionals || durationMs <= 0L) return false
            return slotIndex.hasAnyFreeSlot(date, durationMs, now, zone, professionalId, excludedStartEpochMs)
        }

        fun slotsFor(date: LocalDate, durationMs: Long, now: Long, zone: ZoneId): List<LocalTime> {
            val slotIndex = index ?: return emptyList()
            if (professionals.isEmpty() || durationMs <= 0L) return emptyList()
            if (professionals.size == 1) {
                return slotIndex.freeSlots(date, durationMs, now, zone, professionals.single(), excludedStartEpochMs)
            }
            return professionals.flatMapTo(sortedSetOf<LocalTime>()) { pid ->
                slotIndex.freeSlots(date, durationMs, now, zone, pid, excludedStartEpochMs)
            }.toList()
        }

        fun offers(
            professionalId: String,
            date: LocalDate,
            time: LocalTime,
            durationMs: Long,
            now: Long,
            zone: ZoneId,
        ): Boolean {
            val slotIndex = index ?: return false
            if (durationMs <= 0L) return false
            return time in slotIndex.freeSlots(date, durationMs, now, zone, professionalId, excludedStartEpochMs)
        }

        fun isGridStart(professionalId: String, date: LocalDate, time: LocalTime, durationMs: Long, zone: ZoneId): Boolean =
            index?.isGridStart(date, time, durationMs, zone, professionalId) == true
    }

    private suspend fun slotSnapshot(
        session: Session,
        firstDate: LocalDate,
        lastDate: LocalDate,
        zone: ZoneId,
        enforceServiceLink: Boolean,
    ): SlotSnapshot {
        val dao = db.dao()
        val professionals = candidateProfessionalIds(session.professional.orEmpty(), session.service, enforceServiceLink)
        if (professionals.isEmpty()) return SlotSnapshot(emptyList(), null)
        val professionalSet = professionals.toSet()
        val endDate = lastDate.plusDays(1)
        val daysOfWeek = buildSet {
            var current = firstDate
            while (!current.isAfter(endDate) && size < 7) {
                add(current.dayOfWeek.value)
                current = current.plusDays(1)
            }
        }
        val relevantHours = dao.allWorkingHours()
            .filter { it.professionalId in professionalSet && it.dayOfWeek in daysOfWeek }
        if (relevantHours.isEmpty()) return SlotSnapshot(professionals, null)
        // Folga de 1 dia em cada ponta para cobrir troca de fuso e transições de horário de verão.
        val windowStart = firstDate.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val windowEnd = lastDate.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        val excludeId = if (session.mode == ConversationMode.RESCHEDULE) session.targetAppointmentId else null
        val target = excludeId?.let { dao.appointment(it) }
        val overlappingAppointments = dao.confirmedAppointmentsOverlapping(windowStart, windowEnd)
        val appointments = if (excludeId != null) {
            overlappingAppointments.filter { it.id != excludeId }
        } else {
            overlappingAppointments
        }
        val blocks = dao.timeBlocksOverlapping(windowStart, windowEnd)
        val index = FreeSlotsIndex(
            workingHours = relevantHours,
            blocks = blocks,
            appointments = appointments,
        )
        return SlotSnapshot(
            professionals = professionals,
            index = index,
            excludedStartEpochMs = target?.startsAtEpochMs,
        )
    }
    private suspend fun sessionDurationMs(session: Session): Long {
        val dao = db.dao()
        if (session.mode == ConversationMode.RESCHEDULE) {
            val target = session.targetAppointmentId?.let { dao.appointment(it) }
            if (target != null) return (target.endsAtEpochMs - target.startsAtEpochMs).coerceAtLeast(0L)
        }
        val service = session.service?.let { dao.service(it) }
        return service?.durationMinutes?.toLong()?.times(60_000L)
            ?: session.targetAppointmentId?.let { dao.appointment(it) }?.let { (it.endsAtEpochMs - it.startsAtEpochMs).coerceAtLeast(0L) }
            ?: 0L
    }
    private enum class SlotAvailability { FREE, OCCUPIED, UNAVAILABLE }

    private fun unavailableTimePrefixes(availability: SlotAvailability): Pair<String, String> =
        if (availability == SlotAvailability.OCCUPIED) {
            text("occupied_time_warning") to text("occupied_time_confirm")
        } else {
            UNAVAILABLE_TIME_WARNING to UNAVAILABLE_TIME_REASON
        }

    private suspend fun slotAvailabilityFor(current: Session, start: Long): SlotAvailability {
        val dao = db.dao()
        val durationMs = sessionDurationMs(current)
        if (durationMs <= 0L) return SlotAvailability.UNAVAILABLE
        val end = start + durationMs
        val zone = businessZone() ?: return SlotAvailability.UNAVAILABLE
        val date = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        val nextDate = date.plusDays(1)
        val nextDayStartEpochMs = nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val crossesMidnight = end > nextDayStartEpochMs
        val professionals = candidateProfessionalIds(current.professional.orEmpty(), current.service, current.mode == ConversationMode.BOOK)
        val exceptId = if (current.mode == ConversationMode.RESCHEDULE) current.targetAppointmentId else null
        var occupiedByBooking = false
        for (professionalId in professionals) {
            val hoursD = dao.workingHoursFor(professionalId, date.dayOfWeek.value)
            if (hoursD.isEmpty()) continue
            val workingHours = if (crossesMidnight) {
                hoursD + dao.workingHoursFor(professionalId, nextDate.dayOfWeek.value)
            } else {
                hoursD
            }
            // Expediente partido em faixas contíguas (09-12 + 12-18) ou cruzando meia-noite conta como uma janela só, igual à agenda e ao BookingStore.
            val fitsWorkingHours = com.barberflow.app.agenda.mergedWorkingHourEpochRanges(
                workingHours, professionalId, date, zone,
            ).any { (from, until) -> start >= from && end <= until }
            if (!fitsWorkingHours || dao.blocked(professionalId, start, end) > 0) continue
            val conflicts = if (exceptId != null) {
                dao.conflicting(professionalId, start, end, exceptId)
            } else {
                dao.overlapCount(professionalId, start, end)
            }
            if (conflicts == 0) return SlotAvailability.FREE
            occupiedByBooking = true
        }
        return if (occupiedByBooking) SlotAvailability.OCCUPIED else SlotAvailability.UNAVAILABLE
    }
    private suspend fun reviewFor(engine: ConversationEngine, current: Session, time: String, menusOnly: Boolean): Transition =
        engine.handle(current, time).let { result ->
            if (result.session.step != Step.REVIEW) result
            else {
                val serviceName = truncateWithEllipsis(
                    sanitizeInlineTemplateValue(db.dao().service(current.service.orEmpty())?.name ?: "Serviço", "Serviço"),
                    MAX_CATALOG_NAME_DISPLAY_LENGTH,
                )
                val profName = if (current.professional == "qualquer") "Qualquer disponível"
                else truncateWithEllipsis(
                    sanitizeInlineTemplateValue(db.dao().professional(current.professional.orEmpty())?.name ?: "Profissional", "Profissional"),
                    MAX_CATALOG_NAME_DISPLAY_LENGTH,
                )
                val header = if (current.mode == ConversationMode.RESCHEDULE) "*Novo horário:*" else ""
                val summary = listOfNotNull(
                    header.takeIf { it.isNotBlank() },
                    "*Serviço:* $serviceName",
                    "*Profissional:* $profName",
                    "*Dia:* ${displayDate(current.date)}",
                    "*Hora:* $time",
                ).joinToString("\n")
                val cta = text(if (menusOnly) "review_cta_menus" else "review_cta_hybrid")
                result.copy(reply = joinBlocks(summary, cta), messageKey = "review", menuRebuilt = true)
            }
        }
    private suspend fun appointmentsMenu(
        id: String,
        clientId: String,
        now: Long,
        menusOnly: Boolean,
        page: Int = 0,
        afterItems: List<MenuChoice> = emptyList(),
        beforeItems: List<MenuChoice> = emptyList(),
        fallbackPage: Int = page,
    ): Transition {
        if (businessZone() == null) {
            db.menus().delete(id)
            return Transition(Session(), "Não consegui consultar os horários agora. ${MenuCopy.helpHint(menusOnly)}${menusFooter(menusOnly)}")
        }
        val bookings = db.dao().upcoming(clientId, now)
        val menu = buildAppointmentsSnapshot(
            bookings,
            page = page,
            afterItems = afterItems,
            beforeItems = beforeItems,
            fallbackPage = fallbackPage,
        )
        if (menusOnly && menu.items.isEmpty()) {
            saveMenu(id, now, MenuSnapshot(NO_APPOINTMENTS_MENU))
            return Transition(
                Session(step = Step.START),
                joinBlocks("Você ainda não tem próximos horários marcados.", MenuCopy.BOOK_OPTION + menusFooter(true)),
            )
        }
        if (menu.items.isEmpty()) db.menus().delete(id) else saveMenu(id, now, menu)
        val listing = if (menu.items.isEmpty()) {
            "Você ainda não tem próximos horários marcados.\n\nResponda *menu* para agendar."
        } else {
            val instruction = if (menusOnly) {
                "Responda com o *número* para reagendar ou cancelar."
            } else {
                "Responda com o *número* para reagendar ou cancelar, ou digite *menu* para voltar."
            }
            joinBlocks(
                menu.lines(),
                instruction +
                    (if (bookings.size <= 20) "" else if (menusOnly) "\nExibindo os primeiros 20. Para consultar os demais, fale com o atendente: mande *0* e depois *3*."
                    else "\nExibindo os primeiros 20. Fale com o atendente para consultar os demais.") +
                    menusFooter(menusOnly),
            )
        }
        val empty = menu.items.isEmpty()
        return Transition(
            Session(step = if (empty) Step.START else Step.SERVICE),
            listing,
            messageKey = if (empty) null else "appointments",
        )
    }
    private fun validBooking(booking: AppointmentEntity?, clientId: String, now: Long) =
        booking != null && booking.clientId == clientId && booking.status == "CONFIRMED" && booking.startsAtEpochMs >= now
    private suspend fun staleAppointment(id: String, menusOnly: Boolean): Transition {
        db.menus().delete(id)
        return Transition(
            Session(step = Step.START),
            (if (menusOnly) "Esse agendamento mudou ou não está disponível. Para ver a lista atualizada, escolha *2* no menu principal."
            else "Esse agendamento mudou ou não está disponível. Digite *agendamentos* para consultar a lista atualizada.") + menusFooter(menusOnly),
        )
    }
    private fun serviceChoice(value: ServiceEntity) = MenuChoice(
        value.id,
        value.name,
        org.json.JSONArray(listOf(value.id, value.name, value.durationMinutes, value.priceCents, value.active)).toString(),
        formatServiceDetail(value.priceCents, value.durationMinutes),
    )
    private fun professionalChoice(value: ProfessionalEntity) = MenuChoice(value.id, value.name,
        org.json.JSONArray(listOf(value.id, value.name, value.active)).toString())
    private fun bookingRevision(value: AppointmentEntity): String =
        org.json.JSONArray(listOf(value.id, value.clientId, value.serviceId, value.professionalId, value.startsAtEpochMs, value.endsAtEpochMs, value.status)).toString()
    private fun bookingMatchesChoice(booking: AppointmentEntity, expected: MenuChoice): Boolean =
        booking.id == expected.id && bookingRevision(booking) == expected.revision
    private suspend fun bookingChoice(value: AppointmentEntity): MenuChoice {
        val at = Instant.ofEpochMilli(value.startsAtEpochMs).atZone(businessZone() ?: ZoneId.of("America/Sao_Paulo"))
        val service = truncateWithEllipsis(
            sanitizeInlineTemplateValue(db.dao().service(value.serviceId)?.name ?: "Serviço", "Serviço"),
            28,
        )
        val professional = truncateWithEllipsis(
            sanitizeInlineTemplateValue(db.dao().professional(value.professionalId)?.name ?: "Profissional", "Profissional"),
            20,
        )
        fun label(day: String) = "$service com $professional, $day às ${at.format(DateTimeFormatter.ofPattern("HH:mm"))}"
        // Nomes compridos: sai o dia da semana, nunca o horário (a linha do menu é cortada no fim).
        val full = label(dateWithWeekday(at.toLocalDate()))
        val fits = full.length <= MAX_MENU_LINE_LENGTH - MENU_NUMBER_PREFIX_LENGTH
        return MenuChoice(
            value.id,
            if (fits) full else label(at.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))),
            bookingRevision(value),
        )
    }
    private fun displayDate(date: String?): String = try {
        dateWithWeekday(LocalDate.parse(date))
    } catch (_: java.time.DateTimeException) { "data a conferir" }
    private suspend fun businessZone(): ZoneId? {
        val raw = db.dao().settingsValue()?.timezone?.trim().orEmpty()
        return if (raw.isEmpty()) DEFAULT_STORE_ZONE
        else try { ZoneId.of(raw) } catch (_: java.time.DateTimeException) { null }
    }
    private suspend fun slot(date: String?, time: String?): Long? {
        if (date == null || time == null || !CLOCK_TIME_REGEX.matches(time)) return null
        val zone = businessZone() ?: return null
        return try {
            val local = LocalDate.parse(date).atTime(LocalTime.parse(time))
            val offsets = zone.rules.getValidOffsets(local)
            if (offsets.size != 1) null else local.toInstant(offsets.single()).toEpochMilli()
        } catch (_: java.time.DateTimeException) { null }
    }
    private fun normalize(value: String): String = normalizeConversationText(value)
    private fun attendantCommand(normalized: String): String? =
        trimCommandFormatting(normalized).takeIf { it in ATTENDANT_COMMANDS }
    private fun Session.completedAppointmentId(bookingKey: String): String? = if (step != Step.COMPLETE) null else if (mode == ConversationMode.BOOK) bookingKey else targetAppointmentId
    private fun ConversationSessionEntity.toSession() = Session(Step.valueOf(step), service, professional, date, time, paused, ConversationMode.valueOf(mode), targetAppointmentId)
    private fun Session.toEntity(conversationId: String, clientId: String, now: Long, bookingKey: String) =
        ConversationSessionEntity(conversationId, clientId, step.name, service, professional, date, time, paused, now, bookingKey, mode.name, targetAppointmentId)

    companion object {
        internal const val MAX_CATALOG_NAME_DISPLAY_LENGTH = 120
        internal const val CONFIRMATION_DEDUP_PREFIX = "confirm:"
        internal const val CONFIRMATION_APPOINTMENT_MARKER = "|a:"
        internal const val ASK_NAME_DEDUP_PREFIX = "askname:"
        internal fun askNamePrefix(clientId: String, bookingKey: String): String =
            "$ASK_NAME_DEDUP_PREFIX${clientId.length}:$clientId:${bookingKey.length}:$bookingKey:"
        internal fun askNameKey(clientId: String, bookingKey: String, eventId: String): String =
            "${askNamePrefix(clientId, bookingKey)}$eventId"
        private val ATTENDANT_COMMANDS = setOf(
            "atendente",
            "falar com atendente",
            "falar com o atendente",
            "falar com a atendente",
            "falar com um atendente",
        )
        private val APPOINTMENTS_COMMANDS = setOf("agendamentos", "meus agendamentos", "consultar")
        /** Etapas cuja lista mostra o número de "Voltar". */
        private val BACK_MENU_KINDS = mapOf(Step.PROFESSIONAL to "PROFESSIONALS", Step.DATE to "DATE", Step.TIME to "TIME")
        private const val NO_AVAILABILITY_MENU = "NO_AVAILABILITY"
        private const val NO_APPOINTMENTS_MENU = "NO_APPOINTMENTS"
        private val TRACKED_MENU_KINDS = setOf(
            "MAIN", "SERVICES", "PROFESSIONALS", "DATE", "TIME", "APPOINTMENTS", "ACTION", NO_AVAILABILITY_MENU, NO_APPOINTMENTS_MENU,
        )
        private val ANY_PROFESSIONAL_CHOICE = MenuChoice("qualquer", "Qualquer disponível", "any")
        private const val UNAVAILABLE_TIME_REASON = "Esse horário não está mais disponível."
        private const val UNAVAILABLE_TIME_WARNING = "Esse horário não está mais disponível. Escolha outro:"
        private const val PAST_TIME_REASON = "Esse horário já passou."
        private const val UNAVAILABLE_DAY_REASON = "Esse dia não está mais disponível."
    }
}
