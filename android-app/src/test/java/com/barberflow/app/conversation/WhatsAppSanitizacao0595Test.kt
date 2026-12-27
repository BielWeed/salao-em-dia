package com.barberflow.app.conversation

import com.barberflow.app.data.BUSINESS_NAME_MAX_LENGTH
import com.barberflow.app.data.normalizeBusinessName
import com.barberflow.app.messaging.graphemeCutIndex
import com.barberflow.app.messaging.safeTake
import com.barberflow.app.messaging.truncateWithEllipsis
import com.barberflow.app.screens.limitCatalogName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class WhatsAppSanitizacao0595Test {
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67" // 👨‍👩‍👧 (8 UTF-16)
    private val womanTechMedium = "\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB" // 👩🏽‍💻 (7 UTF-16)
    private val coupleKiss = "\uD83D\uDC69\u200D\u2764\uFE0F\u200D\uD83D\uDC8B\u200D\uD83D\uDC68" // 👩‍❤️‍💋‍👨 (11 UTF-16)
    private val flagBr = "\uD83C\uDDE7\uD83C\uDDF7" // 🇧🇷 (4 UTF-16)
    private val flagUs = "\uD83C\uDDFA\uD83C\uDDF8" // 🇺🇸 (4 UTF-16)
    private val flagsBrUs = "$flagBr$flagUs" // 🇧🇷🇺🇸 (8 UTF-16)
    private val thumbsUpMedium = "\uD83D\uDC4D\uD83C\uDFFD" // 👍🏽 (4 UTF-16)
    private val scotlandFlag = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC73\uDB40\uDC63\uDB40\uDC74\uDB40\uDC7F" // 🏴󠁧󠁢󠁳󠁣󠁴󠁿 (14 UTF-16)
    private val keycapOne = "1\uFE0F\u20E3" // 1️⃣ (3 UTF-16)

    @Test
    fun `sanitizeMenuInline remove formatacao bidi e quebras preservando ZWJ e NBSP`() {
        val allRemovedMarks = "\u00AD\u061C\u200B\u200C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2060\u2063\u2066\u2067\u2068\u2069\uFEFF"
        assertEquals("Corte VIP", sanitizeMenuInline("  ${allRemovedMarks}*Corte*\u0085\u2028\u2029\t\r\n _~`VIP`~_  "))
        assertEquals("Corte\u00A0\u00A0VIP", sanitizeMenuInline("Corte\u00A0\u00A0VIP"))
        assertEquals("Família $family", sanitizeMenuInline("\u202EFamília\u202C $family\u200B"))
        assertEquals("", sanitizeMenuInline("${allRemovedMarks}*_~`\r\n\t\u0085\u2028\u2029   "))
        assertEquals("", sanitizeMenuInline("\u00A0"))
    }

    @Test
    fun `displayLabel sanitiza antes de truncar e cai para detail quando label fica vazio`() {
        val dirtyLongLabel = "*_\u202E" + " ".repeat(20) + "Corte\u2028\u2029\u0085VIP" + "~`".repeat(15)
        val choice = MenuChoice("c1", dirtyLongLabel, "r1", "\u202E*— R$ 35 · 30 min*\u202C")
        assertEquals("Corte VIP — R$ 35 · 30 min", choice.displayLabel(30))

        val emptyLabel = MenuChoice("c2", "*_\u202E\u00AD\u2063~`\r\n\t\u0085\u2028\u2029", "r2", " — R$ 35 · 30 min ")
        assertEquals("— R$ 35 · 30 min", emptyLabel.displayLabel(MAX_MENU_LINE_LENGTH))

        val longDetail = MenuChoice("c3", "***", "r3", "a".repeat(10) + family)
        assertEquals("a".repeat(10) + "…", longDetail.displayLabel(14))

        val labelWithZwj = MenuChoice("c4", "Corte $family", "r4")
        assertEquals("Corte $family", labelWithZwj.displayLabel(MAX_MENU_LINE_LENGTH))
        assertTrue(labelWithZwj.displayLabel(MAX_MENU_LINE_LENGTH).contains('\u200D'))

        val cleanWithNbsp = MenuChoice("c5", "Corte\u00A0VIP", "r5")
        assertEquals("Corte\u00A0VIP", cleanWithNbsp.displayLabel(MAX_MENU_LINE_LENGTH))
    }

    @Test
    fun `displayLabel usa Opcao como fallback quando label e detail ficam vazios apos sanitizacao`() {
        val emptyChoice = MenuChoice("c-empty", "*_~`\u202E\u00A0", "r1")
        assertEquals("Opção", emptyChoice.displayLabel(MAX_MENU_LINE_LENGTH))
        assertEquals("Op…", emptyChoice.displayLabel(3))

        val emptyWithDirtyDetail = MenuChoice("c-empty-detail", "*_~`\u202E\u00A0", "r2", "***")
        assertEquals("Opção", emptyWithDirtyDetail.displayLabel(MAX_MENU_LINE_LENGTH))
    }

    @Test
    fun `menuOptionNumber mantem INVISIBLE_FORMAT_MARKS incluindo ZWJ`() {
        assertEquals(1, menuOptionNumber("\u200D1"))
        assertEquals(0, menuOptionNumber("\u2060*0*\u200D"))
        assertEquals(1, menuOptionNumber("\u200B*1*\u2063"))
        assertEquals(1, menuOptionNumber("１"))
        assertNull(menuOptionNumber("\u200D"))
    }

    @Test
    fun `sanitizeInlineTemplateValue e whatsappBold limpam markdown bidi e quebras preservando NBSP e ZWJ`() {
        assertEquals(
            "Ana Silva $family",
            sanitizeInlineTemplateValue("\u00AD\u061C\u2060\u2063\u202E*Ana*\u0085\u2028\u2029_Silva_ ~`$family`~"),
        )
        assertEquals("Ana\u00A0\u00A0Silva", sanitizeInlineTemplateValue("Ana\u00A0\u00A0Silva"))
        assertEquals("Fallback", sanitizeInlineTemplateValue("\u00A0", "Fallback"))
        assertEquals("Serviço", sanitizeInlineTemplateValue("\u202E\u00AD\u061C\u2060\u2063*_~`\u0085\u2028\u2029", "*Serviço*"))
        assertEquals("*Corte VIP*", whatsappBold("\u202E_~`Corte *VIP*`~_\u202C", "Serviço"))
        assertEquals("*Família $family*", whatsappBold("Família $family", "Serviço"))
        assertEquals("*Serviço*", whatsappBold("\u2063\u00AD\u061C\u2060***", "Serviço"))
        assertEquals("Ana", extractFirstName("\u00AD\u061C\u2060\u2063Ana\u202E Silva"))
    }

    @Test
    fun `normalizeBusinessName normaliza quebras e invisiveis preservando ZWJ e grafemas no limite`() {
        assertEquals(
            "Salão da Ana $family",
            normalizeBusinessName("\u2063\u202E\u00AD\u061C\u2060*Salão*\u0085\u2028\u2029\u2007\u202F_da_ ~`Ana`~ $family"),
        )
        assertEquals("a".repeat(55), normalizeBusinessName("a".repeat(55) + family))
        assertEquals("a".repeat(51) + family, normalizeBusinessName("a".repeat(51) + family))
        assertEquals("a".repeat(57), normalizeBusinessName("a".repeat(57) + flagBr))
        assertEquals("a".repeat(55) + flagBr, normalizeBusinessName("a".repeat(55) + flagBr))
        assertEquals("a".repeat(57), normalizeBusinessName("a".repeat(57) + thumbsUpMedium))
        assertEquals("a".repeat(58), normalizeBusinessName("a".repeat(58) + "e\u0301"))
        assertEquals(BUSINESS_NAME_MAX_LENGTH, normalizeBusinessName("a".repeat(80)).length)
    }

    @Test
    fun `graphemeCutIndex trata limites simples surrogates NFD variacao keycap e tags`() {
        assertEquals(0, graphemeCutIndex("", 0))
        assertEquals(0, graphemeCutIndex("", 5))
        assertEquals(0, graphemeCutIndex("abc", 0))
        assertEquals(0, graphemeCutIndex("abc", -3))
        assertEquals(3, graphemeCutIndex("abc", 3))
        assertEquals(3, graphemeCutIndex("abc", 10))

        // Par substituto simples
        assertEquals(1, graphemeCutIndex("a\uD83D\uDE0E", 2))
        assertEquals(3, graphemeCutIndex("a\uD83D\uDE0E", 3))

        // NFD simples e encadeado
        assertEquals(0, graphemeCutIndex("e\u0301", 1))
        assertEquals(1, graphemeCutIndex("ae\u0301", 2))
        assertEquals(1, graphemeCutIndex("ae\u0301\u0302", 2))
        assertEquals(1, graphemeCutIndex("ae\u0301\u0302", 3))
        assertEquals(4, graphemeCutIndex("ae\u0301\u0302", 4))

        // Variation selector BMP e suplementar
        assertEquals(1, graphemeCutIndex("a\u2764\uFE0F", 2))
        assertEquals(0, graphemeCutIndex("\uD840\uDC00\uDB40\uDD00", 2))
        assertEquals(4, graphemeCutIndex("\uD840\uDC00\uDB40\uDD00", 4))

        // Keycap e tag sequence (bandeira Escocia)
        for (limit in 1 until 1 + keycapOne.length) {
            assertEquals("keycap limit=$limit", 1, graphemeCutIndex("a$keycapOne", limit))
        }
        assertEquals(1 + keycapOne.length, graphemeCutIndex("a$keycapOne", 1 + keycapOne.length))
        for (limit in 1 until 1 + scotlandFlag.length) {
            assertEquals("tag limit=$limit", 1, graphemeCutIndex("a$scotlandFlag", limit))
        }
        assertEquals(1 + scotlandFlag.length, graphemeCutIndex("a$scotlandFlag", 1 + scotlandFlag.length))
    }

    @Test
    fun `graphemeCutIndex nunca parte modificador Fitzpatrick`() {
        val text = "x$thumbsUpMedium"
        for (limit in 1 until text.length) {
            assertEquals("skin tone limit=$limit", 1, graphemeCutIndex(text, limit))
        }
        assertEquals(text.length, graphemeCutIndex(text, text.length))
        assertEquals(thumbsUpMedium.length, graphemeCutIndex("${thumbsUpMedium}y", thumbsUpMedium.length))
    }

    @Test
    fun `graphemeCutIndex recua todo grupo ligado por ZWJ`() {
        for (sample in listOf(family, womanTechMedium, coupleKiss)) {
            val prefixed = "x$sample"
            for (limit in 1 until prefixed.length) {
                assertEquals("ZWJ limit=$limit para len=${sample.length}", 1, graphemeCutIndex(prefixed, limit))
            }
            assertEquals(prefixed.length, graphemeCutIndex(prefixed, prefixed.length))
            assertEquals(sample.length, graphemeCutIndex("${sample}z", sample.length))
            assertEquals(0, graphemeCutIndex(sample, sample.length - 1))
        }
        // Alinhado ao UAX #29 (GB9 + GB11) e a BusinessNameScreenTest: ZWJ cola no anterior, mas nao liga letras.
        assertEquals(1, graphemeCutIndex("\u200Da", 1))
        assertEquals(0, graphemeCutIndex("a\u200Db", 1))
        assertEquals(2, graphemeCutIndex("a\u200Db", 2))
    }

    @Test
    fun `graphemeCutIndex nunca parte bandeiras Regional Indicator`() {
        val single = "a$flagBr"
        for (limit in 1 until single.length) {
            assertEquals("bandeira unica limit=$limit", 1, graphemeCutIndex(single, limit))
        }
        assertEquals(single.length, graphemeCutIndex(single, single.length))

        val pair = "a$flagsBrUs"
        for (limit in 1..4) {
            assertEquals("par de bandeiras limit=$limit", 1, graphemeCutIndex(pair, limit))
        }
        for (limit in 5..8) {
            assertEquals("par de bandeiras limit=$limit", 5, graphemeCutIndex(pair, limit))
        }
        assertEquals(9, graphemeCutIndex(pair, 9))

        // VS16 e ZWJ imediatamente apos bandeira nao deixam primeiro RI orfao
        assertEquals(1, graphemeCutIndex("a$flagBr\uFE0F", 5))
        assertEquals(1, graphemeCutIndex("a$flagBr\u200Db", 5))

        // RI isolado antes de letra comum nao e bandeira
        assertEquals(2, graphemeCutIndex("\uD83C\uDDE6b", 2))
    }

    @Test
    fun `safeTake e truncateWithEllipsis preservam ZWJ bandeiras skin tone e NFD`() {
        assertEquals("x", safeTake("x$family", 5))
        assertEquals("x$family", safeTake("x$family", 9))
        assertEquals("x", safeTake("x$flagBr", 3))
        assertEquals("x$flagBr", safeTake("x$flagsBrUs", 6))
        assertEquals("x", safeTake("x$thumbsUpMedium", 4))
        assertEquals("x", safeTake("xe\u0301", 2))

        assertEquals("…", truncateWithEllipsis(family, 1))
        assertEquals("…", truncateWithEllipsis(family, 5))
        assertEquals("x…", truncateWithEllipsis("x$family", 6))
        assertEquals("x$family", truncateWithEllipsis("x$family", 9))
        assertEquals("x…", truncateWithEllipsis("x$flagBr", 4))
        assertEquals("x$flagBr…", truncateWithEllipsis("x$flagsBrUs", 6))
        assertEquals("x…", truncateWithEllipsis("x$thumbsUpMedium", 4))
        assertEquals("x…", truncateWithEllipsis("xe\u0301", 2))
    }

    @Test
    fun `normalizeBusinessName mantem paridade com safeTake para ZWJ nao pictograma e surrogate orfao`() {
        val repeatedZwj = "Salão" + "\u200Da".repeat(30)
        val expectedRepeatedZwj = "Salão" + "\u200Da".repeat(26) + "\u200D"
        assertEquals(expectedRepeatedZwj, normalizeBusinessName(repeatedZwj))
        assertEquals(safeTake(repeatedZwj, BUSINESS_NAME_MAX_LENGTH), normalizeBusinessName(repeatedZwj))

        val orphanAtLimit = "a".repeat(58) + "\uD83D"
        assertEquals("a".repeat(58), normalizeBusinessName(orphanAtLimit))
        assertEquals(safeTake(orphanAtLimit, BUSINESS_NAME_MAX_LENGTH), normalizeBusinessName(orphanAtLimit))

        val zwjBeforeFlag = "a".repeat(56) + "\u200D$flagBr"
        assertEquals("a".repeat(56) + "\u200D", normalizeBusinessName(zwjBeforeFlag))
        assertEquals(safeTake(zwjBeforeFlag, BUSINESS_NAME_MAX_LENGTH), normalizeBusinessName(zwjBeforeFlag))
    }

    @Test
    fun `graphemeCutIndex safeTake e truncateWithEllipsis seguem UAX 29 para ZWNJ ZWJ RIs controles e surrogate orfao`() {
        // ZWNJ (U+200C) acompanha o cluster anterior (GB9)
        assertEquals(0, graphemeCutIndex("e\u200C", 1))
        assertEquals(1, graphemeCutIndex("ae\u200C", 2))
        assertEquals("a".repeat(58), safeTake("a".repeat(58) + "e\u200C", 59))
        assertEquals("a".repeat(57) + "e\u200C", safeTake("a".repeat(57) + "e\u200C", 59))

        // ZWJ apos nao pictograma nao junta bandeira ou texto (GB9 + GB11)
        assertEquals(2, graphemeCutIndex("a\u200D$flagBr", 2))
        assertEquals("a\u200D", safeTake("a\u200D$flagBr", 5))
        assertEquals("a\u200D$flagBr", safeTake("a\u200D$flagBr", 6))
        assertEquals("a".repeat(56) + "\u200D", safeTake("a".repeat(56) + "\u200D$flagBr", 59))

        // High surrogate orfao e removido mesmo quando text.length <= max
        assertEquals(0, graphemeCutIndex("\uD83D", 1))
        assertEquals(0, graphemeCutIndex("\uD83D\uD83D", 2))
        assertEquals(1, graphemeCutIndex("a\uD83D", 2))
        assertEquals(1, graphemeCutIndex("a\uD83D", 10))
        assertEquals("a", safeTake("a\uD83D", 10))
        assertEquals("a", safeTake("a\uD83D", 2))
        assertEquals("a", truncateWithEllipsis("a\uD83D", 5))
        assertEquals("a", truncateWithEllipsis("a\uD83D", 2))

        // 3 Regional Indicators seguidos e ZWJ apos RI (GB12/GB13 + GB11)
        assertEquals(4, graphemeCutIndex("$flagBr\uD83C\uDDE6", 5))
        assertEquals(6, graphemeCutIndex("$flagBr\uD83C\uDDE6", 6))
        assertEquals(1, graphemeCutIndex("a$flagBr\u200D\uD83D\uDC68", 5))
        assertEquals(6, graphemeCutIndex("a$flagBr\u200D\uD83D\uDC68", 6))
        assertEquals(6, graphemeCutIndex("a$flagBr\u200D\uD83D\uDC68", 7))
        assertEquals(8, graphemeCutIndex("a$flagBr\u200D\uD83D\uDC68", 8))

        // CR+LF intacto e controle nao estende marca combinante (GB3/GB4)
        assertEquals(1, graphemeCutIndex("a\r\nb", 2))
        assertEquals(3, graphemeCutIndex("a\r\nb", 3))
        assertEquals(4, graphemeCutIndex("a\r\nb", 4))
        assertEquals(1, graphemeCutIndex("\n\u0301", 1))
        assertEquals(1, graphemeCutIndex("\r\u0301", 1))
        assertEquals(2, graphemeCutIndex("\r\n\u0301", 2))
        assertEquals(1, graphemeCutIndex("\u0007\u0301", 1))
    }

    @Test
    fun `limitCatalogName respeita ZWNJ e limpa surrogate orfao no limite 120`() {
        assertEquals("a".repeat(119), limitCatalogName("a".repeat(119) + "e\u200C"))
        assertEquals("a".repeat(119), limitCatalogName("a".repeat(119) + "\uD83D"))
        assertEquals("a".repeat(118) + "e\u200C", limitCatalogName("a".repeat(118) + "e\u200C"))
        assertEquals("a".repeat(117) + "\u200D", limitCatalogName("a".repeat(117) + "\u200D$flagBr"))
    }

    @Test
    fun `MessageTemplates validate rejeita Bidi ALM SHY e U2063 isolados ou mascarando midia`() {
        val rejected = listOf(
            "\u202A", "\u202B", "\u202C", "\u202D", "\u202E",
            "\u2066", "\u2067", "\u2068", "\u2069",
            "\u061C", "\u00AD", "\u2063",
            "\u202E*\u202C_\u00AD\u061C\u2063\u2066\u2069~`",
            "\u202E\uD83D\uDCF7 Foto\u202C",
            "\u2066GIF\u2069",
            "\u00ADFigurinha\u2063",
            "\u061CEsta mensagem foi apagada",
        )
        for (body in rejected) {
            assertFalse("Deve rejeitar template invalido: '$body'", MessageTemplates.validate("greeting", body))
        }
        assertTrue(MessageTemplates.validate("greeting", "Olá! Bem-vindo $family"))
        MessageTemplates.definitions.forEach { def ->
            assertTrue("Default invalido: ${def.key}", MessageTemplates.validate(def.key, def.body))
        }
    }

    @Test
    fun `MessageTemplates render trunca valores em 240 sem partir grafemas`() {
        assertEquals("Oi ${"a".repeat(235)}!", MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(235) + family)))
        assertEquals("Oi ${"a".repeat(238)}!", MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(238) + flagBr)))
        assertEquals("Oi ${"a".repeat(238)}!", MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(238) + thumbsUpMedium)))
        assertEquals("Oi ${"a".repeat(239)}!", MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(239) + "e\u0301")))
    }

    @Test
    fun `ConversationEngine usa Locale ROOT para comandos sob locale turco`() {
        val previous = Locale.getDefault()
        val engine = ConversationEngine()
        val review = Session(step = Step.REVIEW, service = "cut", professional = "barber", date = "20/09", time = "14:30")
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "REINICIAR").session.step)
            assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "MENU").session.step)
            assertEquals(Step.PROFESSIONAL, engine.handle(Session(step = Step.DATE), "VOLTAR").session.step)
            assertEquals(Step.HUMAN, engine.handle(Session(step = Step.DATE), "ATENDENTE").session.step)
            assertEquals(Step.HUMAN, engine.handle(Session(step = Step.DATE), "FALAR COM ATENDENTE").session.step)
            val confirmed = engine.handle(review, "CONFIRMAR")
            assertEquals(Step.CONFIRMING, confirmed.session.step)
            assertTrue(confirmed.command is Command.ConfirmBooking)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `ConversationEngine normaliza acentos e pontuacao apenas em comandos textuais`() {
        val engine = ConversationEngine()
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "menú").session.step)
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "menu\u0301").session.step)
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "*menu!*").session.step)
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "reiniciár!").session.step)
        assertEquals(Step.PROFESSIONAL, engine.handle(Session(step = Step.DATE), "vóltar.").session.step)
        assertEquals(Step.HUMAN, engine.handle(Session(step = Step.DATE), "atendênte!").session.step)
        assertEquals(Step.HUMAN, engine.handle(Session(step = Step.DATE), "falar com o aténdente!").session.step)

        val review = Session(step = Step.REVIEW, service = "cut", professional = "barber", date = "20/09", time = "14:30")
        val confirmed = engine.handle(review, "*confirmár!*")
        assertEquals(Step.CONFIRMING, confirmed.session.step)
        assertTrue(confirmed.command is Command.ConfirmBooking)

        // Data, hora e branco seguem estritos usando `input`
        assertTrue(engine.handle(Session(step = Step.DATE), "20/09!").unrecognizedInput)
        assertTrue(engine.handle(Session(step = Step.TIME), "14:30!").unrecognizedInput)
        assertTrue(engine.handle(Session(step = Step.DATE), "   \u202E\u00A0   ").unrecognizedInput)
    }

    @Test
    fun `ConversationEngine preserva contratos de COMPLETE e REVIEW`() {
        val engine = ConversationEngine()
        val complete = Session(step = Step.COMPLETE, mode = ConversationMode.BOOK, targetAppointmentId = "bk-1")
        for (thanks in listOf("👍", "Obrigado", "Valeu")) {
            val result = engine.handle(complete, thanks)
            assertEquals(Step.COMPLETE, result.session.step)
            assertEquals("complete", result.messageKey)
            assertFalse("'$thanks' deve seguir valido em COMPLETE", result.unrecognizedInput)
        }

        val review = Session(step = Step.REVIEW, service = "cut", professional = "barber", date = "20/09", time = "14:30")
        for (word in listOf("sim", "sim!", "nao", "não", "ok", "cancela")) {
            val denied = engine.handle(review, word)
            assertEquals("'$word' deve seguir invalido em REVIEW", Step.REVIEW, denied.session.step)
            assertNull(denied.command)
            assertTrue(denied.unrecognizedInput)
        }
    }

    @Test
    fun `ConversationEngine ignora Bidi e invisiveis ao redor de comandos`() {
        val engine = ConversationEngine()
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "\u202E\u00ADmenu\u2063\u202C").session.step)
        assertEquals(Step.HUMAN, engine.handle(Session(step = Step.SERVICE), "\u2066falar\u00A0com\u00A0atendente\u2069").session.step)
        val review = Session(step = Step.REVIEW, service = "cut", professional = "barber", date = "20/09", time = "14:30")
        val confirmed = engine.handle(review, "\u202E\u061Cconfirmar\u2060\u00A0")
        assertEquals(Step.CONFIRMING, confirmed.session.step)
        assertTrue(confirmed.command is Command.ConfirmBooking)
    }

    @Test
    fun `ConversationEngine recusa perguntas e pontuacao interrogativa em comandos e REVIEW`() {
        val engine = ConversationEngine()
        val cancelReview = Session(
            step = Step.REVIEW,
            mode = ConversationMode.CANCEL,
            targetAppointmentId = "bk-cancel",
        )
        val bookingReview = Session(
            step = Step.REVIEW,
            service = "cut",
            professional = "barber",
            date = "20/09",
            time = "14:30",
        )
        val rescheduleReview = bookingReview.copy(
            mode = ConversationMode.RESCHEDULE,
            targetAppointmentId = "bk-reschedule",
        )
        val questions = listOf(
            "confirmar?",
            "*confirmar?*",
            "confirmar?!",
            "confirmar!?",
            "confirmar？",
            "¿confirmar?",
            "\u202Econfirmar\u200B?",
            "confirmar\u00A0?",
            "!confirmar",
            "-confirmar",
        )
        for (raw in questions) {
            for (session in listOf(cancelReview, bookingReview, rescheduleReview)) {
                val denied = engine.handle(session, raw)
                assertEquals("'$raw' em ${session.mode} nao deve confirmar", session, denied.session)
                assertNull("'$raw' em ${session.mode} nao deve emitir comando", denied.command)
                assertTrue("'$raw' em ${session.mode} deve ser invalido", denied.unrecognizedInput)
            }
        }
        val cancelled = engine.handle(cancelReview, "*confirmár!*")
        assertEquals(Step.CONFIRMING, cancelled.session.step)
        assertEquals(Command.CancelBooking("bk-cancel"), cancelled.command)

        val dateSession = Session(step = Step.DATE, service = "cut", professional = "barber")
        for (raw in listOf("menu?", "*menu?*", "reiniciar?", "voltar?", "atendente?", "falar com atendente?", ".menu", ",voltar")) {
            val denied = engine.handle(dateSession, raw)
            assertEquals("'$raw' nao deve alterar ou resetar sessao", dateSession, denied.session)
            assertNull("'$raw' nao deve emitir comando", denied.command)
            assertTrue("'$raw' deve ser invalido", denied.unrecognizedInput)
        }
    }
}
