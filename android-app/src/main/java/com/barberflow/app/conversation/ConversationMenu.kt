package com.barberflow.app.conversation

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.contatos.stripIgnoredNameProbeCodePoints
import com.barberflow.app.messaging.truncateWithEllipsis
import com.barberflow.app.today.formatBrl
import java.text.Normalizer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Limite de caracteres por linha exibida no menu numerado (evita mensagens acima de 4096 com nomes longos). */
internal const val MAX_MENU_LINE_LENGTH = 80
/** Espaço do número da opção na linha ("1️⃣ ", "*11.* "). */
internal const val MENU_NUMBER_PREFIX_LENGTH = 6
private val MENU_LINE_BREAKS = Regex("[\r\n\t\\u000B\\u000C\\u0085\\u2028\\u2029]+")
private val MENU_DISPLAY_INVISIBLE_MARKS = Regex("[\\u00AD\\u061C\\u200B\\u200C\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2063\\u2066-\\u2069\\uFEFF]+")
private val MENU_CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000E-\\u001F\\u007F-\\u0084\\u0086-\\u009F]+")
private val MENU_INLINE_SPACES = Regex(" +")
private val MENU_OPTION_WORD = Regex("(?iu)^(?:op[çc][ãa]o|n[úu]mero)[\\s\\u00A0\\u2007\\u202F]+(?=\\S)")
private const val WHATSAPP_FORMAT_WRAPPERS = "*_~`"

private fun foldFullWidthDigits(text: String): String {
    if (text.none { it in '\uFF10'..'\uFF19' }) return text
    return buildString(text.length) {
        for (ch in text) {
            append(if (ch in '\uFF10'..'\uFF19') ('0' + (ch - '\uFF10')) else ch)
        }
    }
}

private fun unwrapWhatsAppFormatting(text: String): String {
    var current = text.trimUnicodeSpaces()
    while (current.length >= 2 && current.first() == current.last() && current.first() in WHATSAPP_FORMAT_WRAPPERS) {
        current = current.substring(1, current.length - 1).trimUnicodeSpaces()
    }
    return current
}

/**
 * Lê o número de opção de menu digitado pelo cliente, aceitando os keycaps exibidos pelo robô
 * (0️⃣…9️⃣, com U+FE0F, U+FE0E ou sem seletor de variação, e 🔟 -> 10), fillers e marcas invisíveis
 * (como U+3164, ZWJ e controles bidi), dígitos full-width ("１") e formatação simples do WhatsApp ("*1*"),
 * além de um zero à esquerda para 1 a 9 ("01" = 1).
 * Aceita também pontuação no fim ("1.", "1)", "1!") e a palavra antes ("opção 1", "número 1"): o cliente já escolheu.
 * Recusa "00", sinal ("+1", "-1") e textos com conteúdo extra ("1 hora", "1.5", "1?", "1*2").
 */
internal fun menuOptionNumber(text: String): Int? {
    val normalized = foldFullWidthDigits(
        Normalizer.normalize(stripIgnoredNameProbeCodePoints(text), Normalizer.Form.NFC),
    )
        .replace(SEARCH_WHITESPACE, " ")
    val cleaned = unwrapWhatsAppFormatting(
        unwrapWhatsAppFormatting(normalized)
            .replace(MENU_OPTION_WORD, "")
            .trimEnd('.', ',', ')', '!', ' '),
    )
    if (cleaned == "\uD83D\uDD1F") return 10
    if (cleaned == "0") return 0
    if (cleaned.length == 2 && cleaned[0] == '0' && cleaned[1] in '1'..'9') {
        return cleaned[1] - '0'
    }
    if (cleaned.isNotEmpty() && cleaned[0] in '1'..'9' && cleaned.all { it in '0'..'9' }) {
        return cleaned.toIntOrNull()
    }
    return null
}

/** Formata preço em reais (pt-BR) somente para valores positivos; preço <= 0 retorna null. */
internal fun formatServicePrice(priceCents: Long): String? =
    if (priceCents > 0L) formatBrl(priceCents) else null

/**
 * Duração prevista para o resumo: "cerca de 1 h (termina por volta de 15:00)".
 * Duração <= 0 retorna null (a linha some). Sem horário de início válido, mostra só "cerca de 1 h".
 * Com [zone] (e opcionalmente [date], padrão hoje em [zone]), calcula o término respeitando horário
 * de verão (DST) e indica virada de dia ("do dia seguinte" ou "(+N dias)"). Sem [zone], só indica
 * virada de dia quando a duração é >= 1440 min (preservando o texto existente para durações curtas).
 */
internal fun formatServiceDuration(
    durationMinutes: Int,
    startTime: String?,
    zone: java.time.ZoneId? = null,
    date: java.time.LocalDate? = null,
): String? {
    if (durationMinutes <= 0) return null
    val hours = durationMinutes / 60
    val minutes = durationMinutes % 60
    val span = when {
        hours == 0 -> "$minutes min"
        minutes == 0 -> "$hours h"
        else -> "$hours h $minutes min"
    }
    val formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
    val end = startTime?.takeIf { it.isNotBlank() }?.let {
        try {
            val parsedStart = java.time.LocalTime.parse(it)
            when {
                zone != null -> {
                    val baseDate = date ?: java.time.LocalDate.now(zone)
                    val endZoned = java.time.ZonedDateTime.of(baseDate, parsedStart, zone)
                        .toInstant()
                        .plusMillis(durationMinutes.toLong() * 60_000L)
                        .atZone(zone)
                    val daysLater = java.time.temporal.ChronoUnit.DAYS.between(baseDate, endZoned.toLocalDate())
                    val endClock = endZoned.toLocalTime().format(formatter)
                    when {
                        daysLater == 1L -> "$endClock do dia seguinte"
                        daysLater > 1L -> "$endClock (+$daysLater dias)"
                        else -> endClock
                    }
                }
                durationMinutes >= 1440 -> {
                    val refDate = java.time.LocalDate.of(2000, 1, 1)
                    val endDateTime = java.time.LocalDateTime.of(refDate, parsedStart).plusMinutes(durationMinutes.toLong())
                    val daysLater = java.time.temporal.ChronoUnit.DAYS.between(refDate, endDateTime.toLocalDate())
                    val endClock = endDateTime.toLocalTime().format(formatter)
                    when {
                        daysLater == 1L -> "$endClock do dia seguinte"
                        daysLater > 1L -> "$endClock (+$daysLater dias)"
                        else -> endClock
                    }
                }
                else -> parsedStart.plusMinutes(durationMinutes.toLong()).format(formatter)
            }
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
    return if (end != null) "cerca de $span (termina por volta de $end)" else "cerca de $span"
}

/** Especificação exibida na linha do menu de serviços ("— R$ 35 · 30 min", "· 30 min", "— R$ 35" ou ""). */
internal fun formatServiceDetail(priceCents: Long, durationMinutes: Int): String {
    val price = formatServicePrice(priceCents)
    val duration = if (durationMinutes > 0) "$durationMinutes min" else null
    return when {
        price != null && duration != null -> "— $price · $duration"
        price != null -> "— $price"
        duration != null -> "· $duration"
        else -> ""
    }
}

@Entity(tableName = "conversation_menus")
data class ConversationMenuEntity(@PrimaryKey val conversationId: String, val kind: String, val itemsJson: String, val createdAt: Long)

@Dao
interface ConversationMenuDao {
    @Query("SELECT * FROM conversation_menus WHERE conversationId=:id") suspend fun get(id: String): ConversationMenuEntity?
    @Upsert suspend fun save(value: ConversationMenuEntity)
    @Query("DELETE FROM conversation_menus WHERE conversationId=:id") suspend fun delete(id: String)
}

internal fun sanitizeMenuInline(value: String): String =
    value
        .replace(MENU_DISPLAY_INVISIBLE_MARKS, "")
        .replace(MENU_CONTROL_CHARS, "")
        .filterNot { it in WHATSAPP_FORMAT_WRAPPERS }
        .let { MENU_LINE_BREAKS.replace(it, " ") }
        .let { MENU_INLINE_SPACES.replace(it, " ") }
        .trim()

/** The number is the position in this committed snapshot, never in a newly queried catalog. */
internal data class MenuChoice(
    val id: String,
    val label: String,
    val revision: String,
    val detail: String = "",
) {
    fun displayLabel(maxLength: Int = MAX_MENU_LINE_LENGTH): String {
        val cleanLabel = sanitizeMenuInline(label)
        val cleanDetail = sanitizeMenuInline(detail)
        if (cleanLabel.isBlank() && cleanDetail.isBlank()) return truncateWithEllipsis("Opção", maxLength)
        if (cleanDetail.isBlank()) return truncateWithEllipsis(cleanLabel, maxLength)
        if (cleanLabel.isBlank()) return truncateWithEllipsis(cleanDetail, maxLength)
        val suffix = " $cleanDetail"
        val labelBudget = maxLength - suffix.length
        return if (labelBudget >= 2) {
            "${truncateWithEllipsis(cleanLabel, labelBudget)}$suffix"
        } else {
            truncateWithEllipsis("$cleanLabel$suffix", maxLength)
        }
    }
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("revision", revision)
        .apply { if (detail.isNotEmpty()) put("detail", detail) }

    /** `detail` só entra na exibição do menu; a identidade da escolha continua sendo `(id, label, revision)`. */
    override fun equals(other: Any?): Boolean =
        this === other || (other is MenuChoice && id == other.id && label == other.label && revision == other.revision)

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + revision.hashCode()
        return result
    }

    companion object {
        fun read(value: JSONObject) = MenuChoice(
            value.getString("id"),
            value.getString("label"),
            value.getString("revision"),
            if (value.isNull("detail")) "" else value.optString("detail", ""),
        )
    }
}

internal data class MenuSnapshot(
    val kind: String,
    val items: List<MenuChoice> = emptyList(),
    val service: MenuChoice? = null,
    val professional: MenuChoice? = null,
    val target: MenuChoice? = null,
    val page: Int = 0,
    val hasMore: Boolean = false,
    val hasPrevious: Boolean = false,
    val hasBack: Boolean = false,
    val rebuiltOutboxId: String? = null,
    val outboxId: String? = null,
    val excludedProfessionalIds: List<String> = emptyList(),
    /** O que a cliente escreveu, quando esta lista é o resultado de uma busca por nome. */
    val query: String? = null,
    /** A lista que a cliente já viu, enquanto o resultado da busca que passou na frente da fila ([query]) ainda não saiu. */
    val before: MenuSnapshot? = null,
) {
    /** "Você quis dizer X?": a busca achou um nome só. */
    val suggestion: MenuChoice? get() = items.singleOrNull()?.takeIf { query != null && !hasMore && !hasPrevious }
    fun lines(): String {
        val optionLines = items.mapIndexed { index, item ->
            val prefix = "${MenuCopy.numberPrefix(index + 1)} "
            val available = (MAX_MENU_LINE_LENGTH - prefix.length).coerceAtLeast(1)
            "$prefix${item.displayLabel(available)}"
        }.joinToString("\n")
        val navigation = buildList {
            moreOptionNumber()?.let { add("${MenuCopy.numberPrefix(it)} ${MenuCopy.MORE_OPTIONS_LABEL}") }
            previousOptionNumber()?.let { add("${MenuCopy.numberPrefix(it)} ${MenuCopy.PREVIOUS_OPTIONS_LABEL}") }
        }.joinToString("\n")
        return joinBlocks(optionLines, navigation)
    }
    /** Next free option number for "Ver mais" (0 is reserved for the main menu). */
    fun moreOptionNumber(): Int? = if (hasMore) items.size + 1 else null
    fun isMoreChoice(text: String): Boolean = moreOptionNumber()?.let { menuOptionNumber(text) == it } == true
    /** Next free option number for "Anteriores" (immediately after "Ver mais", if present). */
    fun previousOptionNumber(): Int? = if (hasPrevious) items.size + (if (hasMore) 2 else 1) else null
    fun isPreviousChoice(text: String): Boolean = previousOptionNumber()?.let { menuOptionNumber(text) == it } == true
    /**
     * Número de "Voltar", o último antes do 0 ("Menu principal"). No cartão do agendamento, que não tem itens, vem depois de
     * "Reagendar" e "Cancelar". Só existe quando esta lista foi mostrada com ele ([hasBack]).
     */
    fun backOptionNumber(): Int? = when {
        !hasBack -> null
        kind == "ACTION" -> 3
        else -> items.size + (if (hasMore) 1 else 0) + (if (hasPrevious) 1 else 0) + 1
    }
    fun isBackChoice(text: String): Boolean = backOptionNumber()?.let { menuOptionNumber(text) == it } == true
    /** Formats time slots grouped into Manhã (< 12:00), Tarde (12:00–17:59) and Noite (18:00+), omitting empty groups. */
    fun timeLines(withEmojis: Boolean = true): String {
        val morning = mutableListOf<String>()
        val afternoon = mutableListOf<String>()
        val evening = mutableListOf<String>()
        items.forEachIndexed { index, item ->
            val line = "${MenuCopy.numberPrefix(index + 1)} ${item.label}"
            val hour = item.id.substringBefore(":").toIntOrNull()
            when {
                hour == null || hour < 12 -> morning += line
                hour < 18 -> afternoon += line
                else -> evening += line
            }
        }
        val navigation = buildList {
            moreOptionNumber()?.let { add("${MenuCopy.numberPrefix(it)} ${MenuCopy.MORE_TIMES_LABEL}") }
            previousOptionNumber()?.let { add("${MenuCopy.numberPrefix(it)} ${MenuCopy.PREVIOUS_TIMES_LABEL}") }
        }
        val sections = buildList {
            if (morning.isNotEmpty()) add("${MenuCopy.morningHeader(withEmojis)}\n${morning.joinToString("\n")}")
            if (afternoon.isNotEmpty()) add("${MenuCopy.afternoonHeader(withEmojis)}\n${afternoon.joinToString("\n")}")
            if (evening.isNotEmpty()) add("${MenuCopy.eveningHeader(withEmojis)}\n${evening.joinToString("\n")}")
            if (navigation.isNotEmpty()) add(navigation.joinToString("\n"))
        }
        return sections.joinToString("\n\n")
    }
    fun choice(text: String): MenuChoice? = menuOptionNumber(text)?.let { if (it > 0) items.getOrNull(it - 1) else null }
    fun entity(id: String, now: Long): ConversationMenuEntity {
        val json = JSONObject().put("items", JSONArray().also { array -> items.forEach { array.put(it.json()) } })
        service?.let { json.put("service", it.json()) }
        professional?.let { json.put("professional", it.json()) }
        target?.let { json.put("target", it.json()) }
        if (kind == "TIME" || page > 0) json.put("page", page)
        if (hasMore) json.put("hasMore", true)
        if (hasPrevious) json.put("hasPrevious", true)
        if (hasBack) json.put("hasBack", true)
        rebuiltOutboxId?.let { json.put("rebuiltOutboxId", it) }
        outboxId?.let { json.put("outboxId", it) }
        if (excludedProfessionalIds.isNotEmpty()) {
            json.put("excludedProfessionalIds", JSONArray().also { array ->
                excludedProfessionalIds.distinct().forEach { array.put(it) }
            })
        }
        query?.let { json.put("query", it) }
        before?.let { json.put("before", JSONObject(it.entity(id, now).itemsJson)) }
        return ConversationMenuEntity(id, kind, json.toString(), now)
    }
    companion object {
        fun read(value: ConversationMenuEntity?): MenuSnapshot? {
            if (value == null) return null
            return try {
                read(value.kind, JSONObject(value.itemsJson))
            } catch (_: JSONException) { null }
        }

        private fun read(kind: String, json: JSONObject): MenuSnapshot {
            val items = json.getJSONArray("items")
            val excludedProfessionalIds = json.optJSONArray("excludedProfessionalIds")?.let { array ->
                buildList(array.length()) {
                    for (index in 0 until array.length()) {
                        val item = array.optString(index, "")
                        if (item.isNotEmpty()) add(item)
                    }
                }.distinct()
            }.orEmpty()
            return MenuSnapshot(
                kind,
                (0 until items.length()).map { MenuChoice.read(items.getJSONObject(it)) },
                json.optJSONObject("service")?.let(MenuChoice::read),
                json.optJSONObject("professional")?.let(MenuChoice::read),
                json.optJSONObject("target")?.let(MenuChoice::read),
                json.optInt("page", 0).coerceAtLeast(0),
                json.optBoolean("hasMore", false),
                json.optBoolean("hasPrevious", false),
                json.optBoolean("hasBack", false),
                if (json.isNull("rebuiltOutboxId")) null else json.optString("rebuiltOutboxId", "").ifEmpty { null },
                if (json.isNull("outboxId")) null else json.optString("outboxId", "").ifEmpty { null },
                excludedProfessionalIds,
                if (json.isNull("query")) null else json.optString("query", "").ifEmpty { null },
                json.optJSONObject("before")?.let { read(kind, it) },
            )
        }
    }
}
