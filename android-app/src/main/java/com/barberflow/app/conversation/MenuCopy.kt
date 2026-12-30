package com.barberflow.app.conversation

/**
 * Single source for the fixed numbered-menu copy shared by the coordinator and the preview composer.
 * Review/cancel wording lives in MessageTemplates.definitions (owner-editable); navigation
 * footers stay here because they are engine contract, not words.
 */
object MenuCopy {
    const val MAIN_LINES = "1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*"
    const val BOOK_OPTION = "1️⃣ *Agendar horário*"
    const val BOOKING_LIMIT_OPTIONS = "2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*"
    const val MAIN_FOOTER = "Responda com o *número* da opção."
    const val MAX_TIME_OPTIONS = 10
    const val FIRST_PAGE_TIME_SLOTS = 9
    const val MIDDLE_PAGE_TIME_SLOTS = 8
    const val LAST_PAGE_MAX_TIME_SLOTS = 9
    const val MORE_TIMES_LABEL = "Ver mais horários"
    const val PREVIOUS_TIMES_LABEL = "Horários anteriores"
    const val MORE_OPTIONS_LABEL = "Ver mais"
    const val PREVIOUS_OPTIONS_LABEL = "Anteriores"
    const val MORNING_HEADER = "*🌅 Manhã*"
    const val AFTERNOON_HEADER = "*☀️ Tarde*"
    const val EVENING_HEADER = "*🌙 Noite*"
    const val MORNING_HEADER_PLAIN = "*Manhã*"
    const val AFTERNOON_HEADER_PLAIN = "*Tarde*"
    const val EVENING_HEADER_PLAIN = "*Noite*"
    fun morningHeader(withEmojis: Boolean): String = if (withEmojis) MORNING_HEADER else MORNING_HEADER_PLAIN
    fun afternoonHeader(withEmojis: Boolean): String = if (withEmojis) AFTERNOON_HEADER else AFTERNOON_HEADER_PLAIN
    fun eveningHeader(withEmojis: Boolean): String = if (withEmojis) EVENING_HEADER else EVENING_HEADER_PLAIN
    const val BACK_LABEL = "Voltar"
    /** Só as listas de serviço e de profissional convidam a escrever; o convite não é uma opção numerada. */
    const val SERVICE_INSTRUCTION = "Responda com o *número* do serviço. Ou só escreva o que você quer, que a gente verifica."
    const val PROFESSIONAL_INSTRUCTION = "Responda com o *número* do profissional. Ou só escreva o nome."
    /** [backOption] é o número de "Voltar" da lista mostrada ([MenuSnapshot.backOptionNumber]); nulo quando voltar seria o próprio menu principal. */
    fun menusFooter(menusOnly: Boolean, backOption: Int? = null) = if (menusOnly) {
        (if (backOption == null) "" else "\n${numberPrefix(backOption)} $BACK_LABEL") + "\n0️⃣ Menu principal"
    } else ""
    /** Pedido de ajuda humana: no modo só números aponta a opção 3 do menu principal (MAIN_LINES); o híbrido segue pedindo a palavra. */
    fun helpHint(menusOnly: Boolean) =
        if (menusOnly) "Para falar com um atendente, escolha *3* no menu principal." else "Digite *atendente* para pedir ajuda."
    fun numberPrefix(index: Int): String = when (index) {
        0 -> "0️⃣"
        1 -> "1️⃣"
        2 -> "2️⃣"
        3 -> "3️⃣"
        4 -> "4️⃣"
        5 -> "5️⃣"
        6 -> "6️⃣"
        7 -> "7️⃣"
        8 -> "8️⃣"
        9 -> "9️⃣"
        10 -> "🔟"
        else -> "*$index.*"
    }
}

private val WEEKDAY_NAMES = listOf("segunda", "terça", "quarta", "quinta", "sexta", "sábado", "domingo")

/** "quinta, 17/09/2026": o dia da semana é o que a cliente confere primeiro. */
internal fun dateWithWeekday(date: java.time.LocalDate): String =
    "${WEEKDAY_NAMES[date.dayOfWeek.value - 1]}, " + date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))

/** Joins the screen bands (question, options, instruction) with a newline, skipping blank bands. */
internal fun joinBands(vararg bands: String): String = bands.filter { it.isNotBlank() }.joinToString("\n")

/** Joins visual WhatsApp message blocks with a blank line between them, skipping blank blocks. */
internal fun joinBlocks(vararg blocks: String): String = blocks.filter { it.isNotBlank() }.joinToString("\n\n")

/**
 * Paginates any ordered list of menu items so each page keeps at most 10 numbered options (1️⃣…🔟):
 * - Page 1: all items if `size <= 10`; otherwise 9 items (+ 🔟 Ver mais).
 * - Next pages: all remaining if `<= 9` (+ Anteriores); otherwise 8 items (+ 9️⃣ Ver mais + 🔟 Anteriores).
 *
 * [withBack] reserva um lugar em cada página para "Voltar", que também é uma das 10 opções.
 */
internal fun <T> paginateMenuItems(items: List<T>, withBack: Boolean = false): List<List<T>> {
    if (items.isEmpty()) return emptyList()
    val reserved = if (withBack) 1 else 0
    if (items.size <= MenuCopy.MAX_TIME_OPTIONS - reserved) return listOf(items.toList())
    val pages = mutableListOf<List<T>>()
    var cursor = MenuCopy.FIRST_PAGE_TIME_SLOTS - reserved
    pages += items.subList(0, cursor).toList()
    while (cursor < items.size) {
        val remaining = items.size - cursor
        val take = if (remaining <= MenuCopy.LAST_PAGE_MAX_TIME_SLOTS - reserved) {
            remaining
        } else {
            MenuCopy.MIDDLE_PAGE_TIME_SLOTS - reserved
        }
        pages += items.subList(cursor, cursor + take).toList()
        cursor += take
    }
    return pages
}

/**
 * Paginates an ordered list of free time slots keeping at most 10 numbered options (1️⃣…🔟) per page.
 */
internal fun paginateTimeSlots(allSlots: List<String>, withBack: Boolean = false): List<List<String>> = paginateMenuItems(allSlots, withBack)
