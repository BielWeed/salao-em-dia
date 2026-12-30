package com.barberflow.app.conversation

import com.barberflow.app.messaging.WHATSAPP_NON_TEXT_EXACT_BODIES
import com.barberflow.app.messaging.safeTake
import java.text.Normalizer
import java.util.Locale

data class MessageTemplateDefinition(val key: String, val label: String, val body: String, val tags: Set<String>)
data class MessageDraft(val body: String, val baseline: String) {
    fun refresh(saved: String): MessageDraft = if (body != baseline) this else MessageDraft(saved, saved)
}

object MessageTemplates {
    val tagLabels = linkedMapOf(
        "client" to "Nome do cliente",
        "name" to "Primeiro nome",
        "service" to "Serviço",
        "professional" to "Profissional",
        "date" to "Data",
        "time" to "Horário",
        "price" to "Valor",
        "duration" to "Duração",
        "pix" to "Chave Pix",
    )
    private val client = setOf("client", "name")
    private val service = client + setOf("service", "price")
    private val professional = service + "professional"
    private val all = tagLabels.keys.toSet() - "pix"
    val definitions = listOf(
        MessageTemplateDefinition("greeting", "Boas-vindas", "*Olá!* Que bom ter você por aqui. ✨", client),
        MessageTemplateDefinition("name_registered", "Boas-vindas após informar o nome", "Prazer, *{{client}}*! ✨", client),
        MessageTemplateDefinition("name_invalid", "Nome não identificado", "*Não consegui identificar seu nome.*\n\nPor favor, me diga apenas o seu *nome* para eu fazer seu cadastro.", emptySet()),
        MessageTemplateDefinition("invalid", "Resposta não reconhecida", "*Não consegui entender sua escolha.* Vamos tentar de novo?", client),
        MessageTemplateDefinition("choose_service", "Escolha do serviço", "✨ *Vamos agendar seu horário*", client),
        MessageTemplateDefinition("choose_professional", "Escolha do profissional", "*Boa escolha!* Agora vamos escolher o profissional.", service),
        MessageTemplateDefinition("choose_date", "Escolha da data", "📅 *Qual dia fica melhor para você?*", professional),
        MessageTemplateDefinition("choose_time", "Escolha do horário", "⏰ *Escolha o melhor horário:*", professional + "date"),
        MessageTemplateDefinition("review", "Revisão antes de confirmar", "📅 *Confira os detalhes antes de confirmar:*", all),
        MessageTemplateDefinition("confirmed", "Agendamento confirmado", "✅ *Horário confirmado*", all),
        MessageTemplateDefinition("cancelled", "Cancelamento concluído", "*Agendamento cancelado.* Quando quiser, podemos marcar outro horário.", all),
        MessageTemplateDefinition("rescheduled", "Reagendamento concluído", "✅ *Agendamento reagendado*", all),
        MessageTemplateDefinition("appointments", "Consulta de agendamentos", "📅 *Seus próximos horários*", client),
        MessageTemplateDefinition("expired", "Conversa expirada", "*Faz um tempinho desde nossa última mensagem.* Vamos começar novamente por aqui.", client),
        MessageTemplateDefinition("unavailable", "Horário indisponível", "*Esse horário não está mais disponível.* Vamos escolher outro?", client),
        MessageTemplateDefinition("complete", "Ação já concluída", "*Essa ação já foi concluída.* Posso ajudar com mais alguma coisa?", client),
        MessageTemplateDefinition("menu_question", "Pergunta — Menu principal", "Como podemos ajudar?", emptySet()),
        MessageTemplateDefinition("service_question", "Pergunta — Menu de serviços", "Qual serviço você deseja?", emptySet()),
        MessageTemplateDefinition("professional_question", "Pergunta — Menu de profissionais", "Com quem você quer agendar?", emptySet()),
        MessageTemplateDefinition("date_instruction_menus", "Instrução — Dias (somente menus)", "Responda com o *número* do dia.", emptySet()),
        MessageTemplateDefinition("date_instruction_hybrid", "Instrução — Dias (modo híbrido)", "Responda com o *número* ou digite a data (*DD/MM*).", emptySet()),
        MessageTemplateDefinition("time_instruction_menus", "Instrução — Horários (somente menus)", "Responda com o *número* do horário.", emptySet()),
        MessageTemplateDefinition("time_instruction_hybrid", "Instrução — Horários (modo híbrido)", "Responda com o *número* ou digite o horário (*HH:mm*).", emptySet()),
        MessageTemplateDefinition("confirmed_details", "Resumo — Confirmação", "📅 *Dia:* {{date}}\n⏰ *Hora:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n💸 *Pagamento por Pix:* {{pix}}\n\nSe precisar mudar, responda *menu* e escolha *2* para remarcar ou cancelar.", all + "pix"),
        MessageTemplateDefinition("cancelled_details", "Resumo — Cancelamento", "Para marcar outro horário, responda *menu*.", client),
        MessageTemplateDefinition("confirmed_details_menus", "Resumo — Confirmação (somente menus)", "📅 *Dia:* {{date}}\n⏰ *Hora:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n💸 *Pagamento por Pix:* {{pix}}\n\nSe precisar mudar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal", all + "pix"),
        MessageTemplateDefinition("cancelled_details_menus", "Resumo — Cancelamento (somente menus)", "Para marcar outro horário, volte ao menu principal.\n0️⃣ Menu principal", client),
        MessageTemplateDefinition("complete_menus", "Ação já concluída (somente menus)", "*Tudo certo por aqui!* Para marcar, remarcar ou cancelar um horário, volte ao menu principal.", client),
        MessageTemplateDefinition("rescheduled_details", "Resumo — Reagendamento", "📅 *Novo dia:* {{date}}\n⏰ *Novo horário:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n\nEsperamos você!", all),
        MessageTemplateDefinition("review_cta_menus", "Opções — Confirmar (somente menus)", "1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal", emptySet()),
        MessageTemplateDefinition("review_cta_hybrid", "Opções — Confirmar (modo híbrido)", "Digite *confirmar* para concluir ou *voltar* para corrigir.", emptySet()),
        MessageTemplateDefinition("cancel_review_cta_menus", "Opções — Cancelamento (somente menus)", "1️⃣ *Confirmar cancelamento*\n2️⃣ *Voltar ao menu*", emptySet()),
        MessageTemplateDefinition("cancel_review_cta_hybrid", "Opções — Cancelamento (modo híbrido)", "Digite *confirmar* para cancelar ou *menu* para sair.", emptySet()),
        MessageTemplateDefinition("action_cta_menus", "Opções — Reagendar ou cancelar (somente menus)", "Responda com o *número*.\n3️⃣ Voltar\n0️⃣ Menu principal", emptySet()),
        MessageTemplateDefinition("action_cta_hybrid", "Opções — Reagendar ou cancelar (modo híbrido)", "Responda com o *número* ou digite *voltar*.", emptySet()),
        MessageTemplateDefinition("occupied_time_warning", "Aviso — Horário recém-ocupado", "Esse horário acabou de ser ocupado. Escolha outro:", emptySet()),
        MessageTemplateDefinition("occupied_time_confirm", "Aviso — Horário ocupado na confirmação", "Esse horário acabou de ser ocupado.", emptySet()),
        MessageTemplateDefinition("past_time_warning", "Aviso — Horário já passado", "Esse horário já passou. Escolha outro:", emptySet()),
        MessageTemplateDefinition("unavailable_professional_warning", "Aviso — Profissional indisponível", "Esse profissional não está mais disponível. Escolha outro:", emptySet()),
        MessageTemplateDefinition("unavailable_day_warning", "Aviso — Dia indisponível", "Esse dia não está mais disponível. Escolha outro:", emptySet()),
        MessageTemplateDefinition("no_slots_warning", "Aviso — Dia sem horários livres", "Sem horários livres nesse dia. Escolha outro dia:", emptySet()),
        MessageTemplateDefinition("no_more_times_warning", "Aviso — Sem mais horários depois desse período", "Não há mais horários depois desse período. Escolha um dos horários abaixo:", emptySet()),
    )
    private val token = Regex("\\{\\{([a-z]+)\\}\\}")
    private val extraBlankLines = Regex("\n{3,}")
    private val horizontalSpaces = Regex("[ \t]+")
    /** Linhas com estes marcadores somem inteiras quando o valor falta (serviço sem preço, sem duração ou pagamento na barbearia). */
    private val OPTIONAL_TAGS = listOf("price", "duration", "pix")
    private val MEDIA_PLACEHOLDERS = WHATSAPP_NON_TEXT_EXACT_BODIES + setOf(
        "\uD83D\uDCF7 foto", // 📷 Foto
        "\uD83C\uDFA4 áudio", // 🎤 Áudio
        "\uD83C\uDFA4 audio",
        "\uD83C\uDFA4 mensagem de voz", // 🎤 Mensagem de voz
        "\uD83C\uDFB5 áudio", // 🎵 Áudio
        "\uD83C\uDFB5 audio",
        "\uD83D\uDCC4 documento", // 📄 Documento
        "\uD83C\uDFA5 vídeo", // 🎥 Vídeo
        "\uD83C\uDFA5 video",
        "\uD83D\uDCF9 vídeo", // 📹 Vídeo
        "\uD83D\uDCF9 video",
        "\uD83C\uDF9E gif", // 🎞 GIF
        "figurinha",
        "\uD83D\uDC9F figurinha", // 💟 Figurinha
        "\uD83D\uDCCD localização", // 📍 Localização
        "\uD83D\uDCCD localizacao",
        "\uD83D\uDC64 contato", // 👤 Contato
        "\uD83D\uDEAB mensagem apagada", // 🚫 Mensagem apagada
    )
    private fun isFormattingOrInvisible(ch: Char): Boolean =
        ch == '*' || ch == '_' || ch == '~' || ch == '`' ||
            ch == '\uFE0F' || ch in '\u200B'..'\u200F' || ch == '\u2060' || ch == '\uFEFF' ||
            ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
            ch == '\u061C' || ch == '\u00AD' || ch == '\u2063'
    fun defaultBody(key: String): String = definitions.firstOrNull { it.key == key }?.body ?: ""

    /** A saved row equal to the factory body is a restore, not an edit: the text style still applies. */
    fun editedBody(key: String, saved: String?): String? = saved?.takeUnless { it == defaultBody(key) }
    fun validate(key: String, body: String): Boolean {
        val definition = definitions.firstOrNull { it.key == key } ?: return false
        if (body.isBlank() || body.length > 1000 || body.any { (it.code < 32 && it != '\n' && it != '\t') || it in '\uE000'..'\uF8FF' }) return false
        val visible = body.filterNot(::isFormattingOrInvisible)
        if (visible.isBlank()) return false
        val normalized = Normalizer.normalize(visible, Normalizer.Form.NFC)
            .trim()
            .replace(horizontalSpaces, " ")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (normalized in MEDIA_PLACEHOLDERS) return false
        if (token.findAll(body).any { it.groupValues[1] !in definition.tags }) return false
        return token.replace(body, "").none { it == '{' || it == '}' }
    }
    private fun stripMissingOptionalLines(text: String, values: Map<String, String>): String {
        val missing = OPTIONAL_TAGS.filterTo(HashSet()) { values[it].isNullOrBlank() && text.contains("{{$it}}") }
        if (missing.isEmpty()) return text
        return text.split('\n')
            .filterNot { line ->
                val tags = token.findAll(line).map { it.groupValues[1] }.toSet()
                tags.size == 1 && tags.single() in missing
            }
            .joinToString("\n")
            .replace(extraBlankLines, "\n\n")
            .trim()
    }
    /**
     * Single replacement pass: customer values can never inject another placeholder.
     * `overrideBody` must come from `editedBody` (a raw saved row would silently beat the style);
     * `styleBody` is only meaningful for keys that own a style variant.
     */
    fun render(key: String, overrideBody: String?, values: Map<String, String>, fallback: String? = null, styleBody: String? = null): String {
        val default = defaultBody(key)
        // Existing preferences predate templates: braces in them are literal text.
        if (overrideBody == null && fallback != null) return fallback
        val candidate = overrideBody ?: styleBody ?: default
        fun prepare(text: String): String? {
            if (!validate(key, text)) return null
            val effective = stripMissingOptionalLines(text, values)
            if (!validate(key, effective)) return null
            if (token.findAll(effective).any { values[it.groupValues[1]].isNullOrBlank() }) return null
            return effective
        }
        // Tag-bearing factory bodies (promoted frozen copy) must never leak braces when a value is missing.
        val chosen = prepare(candidate) ?: prepare(default) ?: ""
        return token.replace(chosen) { safeTake(values.getValue(it.groupValues[1]), 240) }
    }
}

object MessageEditorCodec {
    private val symbols = MessageTemplates.tagLabels.keys.withIndex().associate { (i, tag) -> tag to (0xE000 + i).toChar().toString() }
    fun symbol(tag: String): String = symbols.getValue(tag)
    fun tagFor(character: Char): String? = symbols.entries.firstOrNull { it.value[0] == character }?.key
    fun toEditor(body: String): String = symbols.entries.fold(body) { text, (tag, symbol) -> text.replace("{{$tag}}", symbol) }
    fun toBody(text: String): String = text.map { character -> tagFor(character)?.let { "{{$it}}" } ?: character.toString() }.joinToString("")
    private fun label(character: Char): String = tagFor(character)?.let { "[${MessageTemplates.tagLabels.getValue(it)}]" } ?: character.toString()
    fun display(text: String): String = text.map(::label).joinToString("")
    fun toVisual(text: String, offset: Int): Int = text.take(offset.coerceIn(0, text.length)).sumOf { label(it).length }
    fun toOriginal(text: String, offset: Int): Int {
        var visual = 0
        for ((index, character) in text.withIndex()) {
            val length = label(character).length
            if (offset < visual + length) return if (offset - visual <= length / 2) index else index + 1
            visual += length
        }
        return text.length
    }
}
