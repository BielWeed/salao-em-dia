package com.barberflow.app.conversation

/**
 * Factory texts of the service-preset text styles. The chosen ready-made preset always applies;
 * legacy `PERSONALIZADO` falls back to `PADRAO`.
 * Authoring is incremental: a missing entry falls back to the PADRAO factory body.
 * Intro bodies must NOT repeat the fixed question the coordinator always appends after the intro
 * (e.g. choose_service already renders "Qual serviço você deseja?" as instructions).
 */
object ConversationStyles {
    const val PADRAO = "PADRAO"
    const val FORMAL = "FORMAL"
    const val DESCONTRAIDO = "DESCONTRAIDO"
    const val ENXUTO = "ENXUTO"
    const val PERSONALIZADO = "PERSONALIZADO"
    val presetIds = listOf(PADRAO, FORMAL, DESCONTRAIDO, ENXUTO)
    fun label(id: String): String = when (id) {
        PADRAO -> "Padrão"
        FORMAL -> "Formal"
        DESCONTRAIDO -> "Descontraído"
        ENXUTO -> "Curto e direto"
        else -> "Padrão"
    }

    /** Decorative emojis are enabled in PADRAO/DESCONTRAIDO and suppressed in FORMAL/ENXUTO (option keycaps 0️⃣..🔟 always stay). */
    fun usesDecorativeEmojis(presetId: String): Boolean = when (presetId) {
        FORMAL, ENXUTO -> false
        else -> true
    }

    private val padraoNamedBodies = mapOf(
        "greeting" to "*Olá, {{name}}!* Que bom ter você por aqui. ✨",
        "confirmed" to "✅ *Horário confirmado*, *{{name}}*! Te esperamos por aqui.",
        "cancelled" to "*Agendamento cancelado*, *{{name}}*. Quando quiser, podemos marcar outro horário.",
        "rescheduled" to "✅ *Agendamento reagendado*, *{{name}}*! Tudo atualizado por aqui.",
        "expired" to "*Olá de novo, {{name}}!* Faz um tempinho desde nossa última mensagem. Vamos começar novamente por aqui.",
    )

    private val formalBodies = mapOf(
        "greeting" to "*Olá!* Que bom ter você no nosso salão.",
        "name_registered" to "*É um prazer atender você, {{client}}.*",
        "name_invalid" to "*Não foi possível identificar o seu nome.*\n\nPor gentileza, informe apenas o seu *nome* para concluirmos o cadastro.",
        "invalid" to "*Não foi possível compreender sua resposta.* Podemos tentar novamente?",
        "choose_service" to "*Temos prazer em atender você.*",
        "choose_professional" to "*Excelente escolha.*",
        "choose_date" to "*Qual data lhe seria mais conveniente?*",
        "choose_time" to "*Qual horário você prefere?*",
        "review" to "*Por favor, confirme os dados abaixo:*",
        "confirmed" to "*Horário confirmado.* Agradecemos a preferência e aguardamos sua visita.",
        "confirmed_details" to "*Dia:* {{date}}\n*Hora:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}\n*Pagamento por Pix:* {{pix}}\n\nCaso precise alterar, responda *menu* e escolha *2* para remarcar ou cancelar.",
        "cancelled" to "*Agendamento cancelado.* Será um prazer atender você em outra ocasião.",
        "rescheduled" to "*Agendamento atualizado com sucesso.*",
        "rescheduled_details" to "*Novo dia:* {{date}}\n*Novo horário:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}\n\nAguardamos sua visita.",
        "appointments" to "*Seus próximos horários:*",
        "expired" to "*Notamos que faz algum tempo desde sua última mensagem.* Recomeçamos seu atendimento.",
        "unavailable" to "*Este horário não está mais disponível.* Deseja escolher outro?",
        "complete" to "*Esta solicitação já foi concluída.* Podemos ajudar em algo mais?",
        "confirmed_details_menus" to "*Dia:* {{date}}\n*Hora:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}\n*Pagamento por Pix:* {{pix}}\n\nCaso precise alterar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal",
        "complete_menus" to "*Tudo certo.* Para agendar, reagendar ou cancelar um horário, volte ao menu principal.",
    )
    private val formalNamedBodies = mapOf(
        "greeting" to "*Olá, {{name}}.* Que bom ter você no nosso salão.",
        "confirmed" to "*Horário confirmado, {{name}}.* Agradecemos a preferência e aguardamos sua visita.",
        "cancelled" to "*Agendamento cancelado, {{name}}.* Será um prazer atender você em outra ocasião.",
        "rescheduled" to "*Agendamento atualizado com sucesso, {{name}}.*",
        "expired" to "*Olá novamente, {{name}}.* Notamos que faz algum tempo desde sua última mensagem e recomeçamos seu atendimento.",
    )
    private val descontraidoBodies = mapOf(
        "greeting" to "*Oi, tudo bem?* ✨",
        "name_registered" to "*Prazer, {{client}}!* Que bom ter você aqui! ✨",
        "name_invalid" to "*Opa, não peguei seu nome!* 😅\n\nMe manda só o seu *nome* pra eu fazer seu cadastro.",
        "invalid" to "*Opa, não entendi!* Manda de novo?",
        "choose_service" to "✨ *Bora agendar!*",
        "choose_professional" to "*Show!*",
        "choose_date" to "📅 *Qual dia fica melhor pra você?*",
        "choose_time" to "⏰ *Que horas fica bom pra você?*",
        "review" to "📅 *Confere aí se está tudo certo:*",
        "confirmed" to "✅ *Fechou! Horário reservado, te esperamos!*",
        "confirmed_details" to "📅 *Dia:* {{date}}\n⏰ *Hora:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n💸 *Pagamento por Pix:* {{pix}}\n\nSe precisar mudar, manda *menu* e escolhe *2* pra remarcar ou cancelar.",
        "cancelled" to "*Cancelado!* Quando quiser, é só chamar.",
        "rescheduled" to "✅ *Remarcado!* Anota aí o novo horário.",
        "rescheduled_details" to "📅 *Novo dia:* {{date}}\n⏰ *Novo horário:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n\nTe esperamos lá!",
        "appointments" to "📅 *Olha seus próximos horários:*",
        "expired" to "*Quanto tempo!* Vamos recomeçar do zero por aqui. ✨",
        "unavailable" to "*Ih, esse horário acabou de voar!* Escolhe outro?",
        "complete" to "*Isso aí já foi feito!* Quer agendar outro?",
        "confirmed_details_menus" to "📅 *Dia:* {{date}}\n⏰ *Hora:* {{time}}\n✨ *Serviço:* {{service}}\n💰 *Valor total:* {{price}}\n⏱️ *Duração:* {{duration}}\n👤 *Profissional:* {{professional}}\n💸 *Pagamento por Pix:* {{pix}}\n\nSe precisar mudar, volta pro menu principal e escolhe *2* pra remarcar ou cancelar.\n0️⃣ Menu principal",
        "complete_menus" to "*Tá tudo certo!* Pra marcar, remarcar ou cancelar, é só voltar pro menu principal.",
    )
    private val descontraidoNamedBodies = mapOf(
        "greeting" to "*Oi, {{name}}!* Tudo bem? ✨",
        "confirmed" to "✅ *Fechou, {{name}}!* Horário reservado, te esperamos!",
        "cancelled" to "*Tudo certo, {{name}}, horário cancelado!* Quando quiser, é só chamar.",
        "rescheduled" to "✅ *Remarcado, {{name}}!* Anota aí o novo horário.",
        "expired" to "*Oi, {{name}}, quanto tempo!* Vamos recomeçar do zero por aqui. ✨",
    )
    private val enxutoBodies = mapOf(
        "greeting" to "*Olá!*",
        "name_registered" to "*Prazer, {{client}}.*",
        "name_invalid" to "*Nome não identificado.*\n\nInforme apenas o seu *nome*.",
        "invalid" to "*Não entendi.* Tente novamente.",
        "choose_service" to "*Vamos agendar.*",
        "choose_professional" to "*Boa escolha.*",
        "choose_date" to "*Qual dia?*",
        "choose_time" to "*Qual horário?*",
        "review" to "*Confirme os dados:*",
        "confirmed" to "*Confirmado!* Até lá.",
        "confirmed_details" to "*Dia:* {{date}}\n*Hora:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}\n*Pagamento por Pix:* {{pix}}\n\nPara mudar, responda *menu* e escolha *2*.",
        "cancelled" to "*Cancelado.*",
        "rescheduled" to "*Remarcado.*",
        "rescheduled_details" to "*Novo dia:* {{date}}\n*Novo horário:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}",
        "appointments" to "*Seus horários:*",
        "expired" to "*Atendimento reiniciado.*",
        "unavailable" to "*Indisponível.* Escolha outro.",
        "complete" to "*Já concluído.* Digite *menu* para recomeçar.",
        "confirmed_details_menus" to "*Dia:* {{date}}\n*Hora:* {{time}}\n*Serviço:* {{service}}\n*Valor total:* {{price}}\n*Duração:* {{duration}}\n*Profissional:* {{professional}}\n*Pagamento por Pix:* {{pix}}\n\nPara mudar, volte ao menu principal e escolha *2*.\n0️⃣ Menu principal",
        "complete_menus" to "*Tudo certo.* Para mudar algo, volte ao menu principal.",
    )
    private val enxutoNamedBodies = mapOf(
        "greeting" to "*{{name}}*, olá!",
        "confirmed" to "*{{name}}*, confirmado! Até lá.",
        "cancelled" to "*{{name}}*, cancelado.",
        "rescheduled" to "*{{name}}*, remarcado.",
        "expired" to "*{{name}}*, atendimento reiniciado.",
    )
    private val keycapOrEmoji = Regex(
        "([0-9]\uFE0F?\u20E3|\uD83D\uDD1F)|[\\x{1F000}-\\x{1FAFF}\\x{1F1E6}-\\x{1F1FF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2300}-\\x{23FF}\\x{2139}\\x{20E3}\\x{FE00}-\\x{FE0F}\\x{200D}]",
    )
    private val DOUBLE_SPACE = Regex(" {2,}")
    private val SPACE_BEFORE_NEWLINE = Regex(" +(\r?\n)")
    private val SPACE_AFTER_NEWLINE = Regex("(\r?\n) +")

    /**
     * Factory body for a conversation template under the chosen text style (`PERSONALIZADO` falls back to `PADRAO`).
     * Set [withClientName] to true only when a confirmed first name will be supplied in template values.
     */
    fun body(
        key: String,
        presetId: String,
        emojis: Boolean,
        formal: Boolean,
        concise: Boolean,
        withClientName: Boolean = false,
    ): String {
        val default = if (withClientName) padraoNamedBodies[key] ?: MessageTemplates.defaultBody(key)
            else MessageTemplates.defaultBody(key)
        return when (presetId) {
            FORMAL -> (if (withClientName) formalNamedBodies[key] else null) ?: formalBodies[key] ?: default
            DESCONTRAIDO -> (if (withClientName) descontraidoNamedBodies[key] else null) ?: descontraidoBodies[key] ?: default
            ENXUTO -> (if (withClientName) enxutoNamedBodies[key] else null) ?: enxutoBodies[key] ?: default
            else -> default
        }
    }

    fun stripEmojis(text: String): String =
        keycapOrEmoji.replace(text) { it.groupValues[1] }
            .replace(DOUBLE_SPACE, " ")
            .replace(SPACE_BEFORE_NEWLINE, "$1")
            .replace(SPACE_AFTER_NEWLINE, "$1")
            .trim()
}
