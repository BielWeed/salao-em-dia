package com.barberflow.app.mensagens

import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.conversation.MenuChoice
import com.barberflow.app.conversation.MenuCopy
import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.conversation.MessageTemplates
import com.barberflow.app.conversation.formatServiceDetail
import com.barberflow.app.conversation.formatServiceDuration
import com.barberflow.app.conversation.formatServicePrice
import com.barberflow.app.conversation.joinBlocks
import com.barberflow.app.conversation.paginateTimeSlots
import com.barberflow.app.conversation.prependBusinessName
import com.barberflow.app.conversation.sanitizePixKeyForMessage
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

enum class AutorBalao { CLIENTE, ROBO }

data class BalaoExemplo(
    val autor: AutorBalao,
    val texto: String,
    val hora: String,
    val trechosLiterais: List<IntRange> = emptyList(),
) {
    val doRobo: Boolean get() = autor == AutorBalao.ROBO
    val doCliente: Boolean get() = autor == AutorBalao.CLIENTE
}

private val EXEMPLO_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
private val EXEMPLO_DAY_MONTH_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM", EXEMPLO_LOCALE)
private val EXEMPLO_FULL_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", EXEMPLO_LOCALE)

private const val SAMPLE_CLIENT_NAME = "Carla"
private const val SAMPLE_SERVICE_NAME = "Escova"
private const val SAMPLE_SERVICE_PRICE_CENTS = 6000L
private const val SAMPLE_SERVICE_DURATION_MINUTES = 45
private const val SAMPLE_PROFESSIONAL_NAME = "Juliana"
private const val SAMPLE_SELECTED_TIME = "10:30"

private val SAMPLE_SERVICES: List<MenuChoice> = listOf(
    MenuChoice(
        id = "blowdry",
        label = SAMPLE_SERVICE_NAME,
        revision = "blowdry",
        detail = formatServiceDetail(SAMPLE_SERVICE_PRICE_CENTS, SAMPLE_SERVICE_DURATION_MINUTES),
    ),
    MenuChoice(
        id = "manicure",
        label = "Manicure",
        revision = "manicure",
        detail = formatServiceDetail(4000L, 40),
    ),
    MenuChoice(
        id = "coloring",
        label = "Coloração",
        revision = "coloring",
        detail = formatServiceDetail(15000L, 120),
    ),
)

private val SAMPLE_TIME_SLOTS: List<String> = listOf(
    "09:00",
    "10:00",
    SAMPLE_SELECTED_TIME,
    "14:00",
    "15:00",
    "16:30",
)

private val DEFAULT_EXEMPLO_TODAY: LocalDate = LocalDate.of(2026, 9, 16)

/**
 * Monta uma conversa completa de ponta a ponta (14 balões, alternando cliente e robô)
 * usando exatamente os mesmos estilos prontos e menus numerados que o robô real envia no WhatsApp.
 *
 * Função pura: não acessa banco nem rede; usa dados de exemplo em memória.
 */
fun exemploConversa(
    estilo: String,
    hoje: LocalDate = DEFAULT_EXEMPLO_TODAY,
    nomeBarbearia: String = "",
    chavePix: String = "",
    zone: ZoneId = DEFAULT_STORE_ZONE,
): List<BalaoExemplo> {
    val selection = presetSelectionFor(estilo)

    fun rendered(
        key: String,
        values: Map<String, String> = emptyMap(),
        withClientName: Boolean = false,
    ): String {
        val styleBody = ConversationStyles.body(
            key = key,
            presetId = selection.stylePresetId,
            emojis = selection.styleEmojis,
            formal = selection.styleFormal,
            concise = selection.styleConcise,
            withClientName = withClientName,
        )
        return MessageTemplates.render(
            key = key,
            overrideBody = null,
            values = values,
            fallback = null,
            styleBody = styleBody,
        )
    }

    val amanha = hoje.plusDays(1)
    val doisDias = hoje.plusDays(2)
    val tresDias = hoje.plusDays(3)
    val dateIso = amanha.toString()
    val dateDisplay = amanha.format(EXEMPLO_FULL_DATE_FORMATTER)

    val withEmojis = ConversationStyles.usesDecorativeEmojis(selection.stylePresetId)
    val samplePrice = formatServicePrice(SAMPLE_SERVICE_PRICE_CENTS)
    val clientValues = mapOf(
        "client" to SAMPLE_CLIENT_NAME,
        "name" to SAMPLE_CLIENT_NAME,
    )
    val professionalValues = clientValues + buildMap {
        put("service", SAMPLE_SERVICE_NAME)
        samplePrice?.let { put("price", it) }
        put("professional", SAMPLE_PROFESSIONAL_NAME)
    }
    val dateValues = professionalValues + mapOf("date" to dateDisplay)
    val fullValues = dateValues + buildMap {
        put("time", SAMPLE_SELECTED_TIME)
        formatServiceDuration(SAMPLE_SERVICE_DURATION_MINUTES, SAMPLE_SELECTED_TIME, zone = zone, date = amanha)?.let { put("duration", it) }
    }

    val servicesMenu = MenuSnapshot(kind = "SERVICES", items = SAMPLE_SERVICES)
    val dateMenu = MenuSnapshot(
        kind = "DATE",
        items = listOf(
            MenuChoice(amanha.toString(), "Amanhã ${amanha.format(EXEMPLO_DAY_MONTH_FORMATTER)}", amanha.toString()),
            MenuChoice(doisDias.toString(), shortDayOptionLabel(doisDias), doisDias.toString()),
            MenuChoice(tresDias.toString(), shortDayOptionLabel(tresDias), tresDias.toString()),
        ),
        hasBack = true,
    )
    val timePages = paginateTimeSlots(SAMPLE_TIME_SLOTS, withBack = true)
    val timeMenu = MenuSnapshot(
        kind = "TIME",
        items = timePages.firstOrNull().orEmpty().map { slot -> MenuChoice(slot, slot, dateIso) },
        page = 0,
        hasMore = timePages.size > 1,
        hasPrevious = false,
        hasBack = true,
    )

    val askNameReply = joinBlocks(
        prependBusinessName(rendered("greeting"), nomeBarbearia),
        "Antes de começarmos, qual é o seu *nome*?",
    )
    val welcomeMenuReply = joinBlocks(
        rendered("name_registered", clientValues),
        rendered("menu_question"),
        MenuCopy.MAIN_LINES,
        MenuCopy.MAIN_FOOTER,
    )
    val servicesReply = joinBlocks(
        rendered("choose_service", clientValues),
        rendered("service_question"),
        servicesMenu.lines(),
        "Responda com o *número* do serviço.${MenuCopy.menusFooter(true)}",
    )
    val dateReply = joinBlocks(
        rendered("choose_date", professionalValues),
        dateMenu.lines(),
        rendered("date_instruction_menus") + MenuCopy.menusFooter(true, dateMenu.backOptionNumber()),
    )
    val timeReply = joinBlocks(
        rendered("choose_time", dateValues),
        timeMenu.timeLines(withEmojis = withEmojis),
        rendered("time_instruction_menus") + MenuCopy.menusFooter(true, timeMenu.backOptionNumber()),
    )
    val reviewSummary = listOf(
        "*Serviço:* $SAMPLE_SERVICE_NAME",
        "*Profissional:* $SAMPLE_PROFESSIONAL_NAME",
        "*Dia:* $dateDisplay",
        "*Hora:* $SAMPLE_SELECTED_TIME",
    ).joinToString("\n")
    val reviewReply = joinBlocks(
        rendered("review", fullValues),
        reviewSummary,
        rendered("review_cta_menus"),
    )
    val sanitizedPix = sanitizePixKeyForMessage(chavePix)
    val confirmedDetailsValues = sanitizedPix.takeIf(String::isNotEmpty)
        ?.let { fullValues + ("pix" to it) }
        ?: fullValues
    val confirmedHeader = rendered("confirmed", fullValues, withClientName = true)
    val confirmedDetails = rendered("confirmed_details_menus", confirmedDetailsValues)
    val confirmedReply = joinBlocks(confirmedHeader, confirmedDetails)
    val pixLiteralRanges = if (sanitizedPix.isEmpty()) {
        emptyList()
    } else {
        pixLiteralRangesInConfirmedReply(
            confirmedDetails = confirmedDetails,
            confirmedReply = confirmedReply,
            probeA = rendered("confirmed_details_menus", fullValues + ("pix" to "A")),
            probeB = rendered("confirmed_details_menus", fullValues + ("pix" to "B")),
        )
    }

    return listOf(
        BalaoExemplo(AutorBalao.CLIENTE, "Oi", "10:00"),
        BalaoExemplo(AutorBalao.ROBO, askNameReply, "10:00"),
        BalaoExemplo(AutorBalao.CLIENTE, SAMPLE_CLIENT_NAME, "10:01"),
        BalaoExemplo(AutorBalao.ROBO, welcomeMenuReply, "10:01"),
        BalaoExemplo(AutorBalao.CLIENTE, "1", "10:01"),
        BalaoExemplo(AutorBalao.ROBO, servicesReply, "10:01"),
        BalaoExemplo(AutorBalao.CLIENTE, "1", "10:02"),
        BalaoExemplo(AutorBalao.ROBO, dateReply, "10:02"),
        BalaoExemplo(AutorBalao.CLIENTE, "1", "10:02"),
        BalaoExemplo(AutorBalao.ROBO, timeReply, "10:02"),
        BalaoExemplo(AutorBalao.CLIENTE, "3", "10:03"),
        BalaoExemplo(AutorBalao.ROBO, reviewReply, "10:03"),
        BalaoExemplo(AutorBalao.CLIENTE, "1", "10:03"),
        BalaoExemplo(AutorBalao.ROBO, confirmedReply, "10:03", pixLiteralRanges),
    )
}

private fun pixLiteralRangesInConfirmedReply(
    confirmedDetails: String,
    confirmedReply: String,
    probeA: String,
    probeB: String,
): List<IntRange> {
    val prefix = probeA.commonPrefixWith(probeB)
    val suffix = probeA.commonSuffixWith(probeB)
    if (prefix.length + suffix.length >= probeA.length) return emptyList()
    if (!confirmedDetails.startsWith(prefix) || !confirmedDetails.endsWith(suffix)) return emptyList()
    val startInDetails = prefix.length
    val endExclusiveInDetails = confirmedDetails.length - suffix.length
    if (endExclusiveInDetails <= startInDetails) return emptyList()
    val detailsOffset = confirmedReply.length - confirmedDetails.length
    if (detailsOffset < 0 || !confirmedReply.endsWith(confirmedDetails)) return emptyList()
    return listOf((detailsOffset + startInDetails)..(detailsOffset + endExclusiveInDetails - 1))
}

private fun shortDayOptionLabel(day: LocalDate): String {
    val shortWeekday = day.dayOfWeek.getDisplayName(TextStyle.SHORT, EXEMPLO_LOCALE)
    return "$shortWeekday ${day.format(EXEMPLO_DAY_MONTH_FORMATTER)}"
}
