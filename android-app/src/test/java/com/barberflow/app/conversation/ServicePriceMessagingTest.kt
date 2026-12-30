package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MAX_OUTBOUND_BODY_LENGTH
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ServicePriceMessagingTest {

    @Test
    fun `service menu shows price and duration`() {
        assertEquals("R$ 35", formatServicePrice(3500L))
        assertEquals("R$ 35,50", formatServicePrice(3550L))
        assertEquals("R$ 1.250", formatServicePrice(125000L))
        assertNull(formatServicePrice(0L))
        assertNull(formatServicePrice(-100L))

        val menu = MenuSnapshot(
            kind = "SERVICES",
            items = listOf(
                MenuChoice("cut", "Corte", "r1", formatServiceDetail(3500L, 30)),
                MenuChoice("beard", "Barba", "r2", formatServiceDetail(3550L, 45)),
                MenuChoice("pack", "Pacote", "r3", formatServiceDetail(125000L, 60)),
                MenuChoice("free", "Retoque", "r4", formatServiceDetail(0L, 30)),
                MenuChoice("nodur", "Produto", "r5", formatServiceDetail(3500L, 0)),
                MenuChoice("plain", "Cortesia", "r6", formatServiceDetail(0L, 0)),
            ),
        )
        val rendered = menu.lines()
        val lines = rendered.split('\n')
        assertEquals("1️⃣ Corte — R$ 35 · 30 min", lines[0])
        assertEquals("2️⃣ Barba — R$ 35,50 · 45 min", lines[1])
        assertEquals("3️⃣ Pacote — R$ 1.250 · 60 min", lines[2])
        assertEquals("4️⃣ Retoque · 30 min", lines[3])
        assertEquals("5️⃣ Produto — R$ 35", lines[4])
        assertEquals("6️⃣ Cortesia", lines[5])
        assertFalse(rendered.contains("R$ 0"))
    }

    @Test
    fun `menu with 300-character names keeps every line at most 80 chars with ellipsis and intact surrogates`() {
        val longService = "S".repeat(300)
        val longProfessional = "P".repeat(300)
        val longEmojiName = "A".repeat(74) + "😀" + "B".repeat(224)

        val servicesMenu = MenuSnapshot(
            kind = "SERVICES",
            items = listOf(
                MenuChoice("s1", longService, "r1", formatServiceDetail(3500L, 30)),
                MenuChoice("s2", longEmojiName, "r2"),
            ),
        )
        val serviceLines = servicesMenu.lines().split('\n')
        assertEquals(2, serviceLines.size)
        for (line in serviceLines) {
            assertTrue("Linha passou de 80 caracteres (${line.length}): $line", line.length <= MAX_MENU_LINE_LENGTH)
            assertTrue("Nome longo precisa de reticências: $line", line.contains("…"))
        }
        assertTrue("Serviço mantém prefixo numérico", serviceLines[0].startsWith("1️⃣ "))
        assertTrue("Serviço mantém preço e duração", serviceLines[0].endsWith("— R$ 35 · 30 min"))
        assertTrue("Emoji no corte não deixa surrogate órfão", serviceLines[1].none { it.isSurrogate() })

        val professionalsMenu = MenuSnapshot(
            kind = "PROFESSIONALS",
            items = listOf(MenuChoice("p1", longProfessional, "r1")),
        )
        val profLine = professionalsMenu.lines()
        assertTrue("Linha de profissional passou de 80 caracteres (${profLine.length}): $profLine", profLine.length <= MAX_MENU_LINE_LENGTH)
        assertTrue(profLine.startsWith("1️⃣ "))
        assertTrue(profLine.endsWith("…"))
    }

    @Test
    fun `menu choice equality ignores detail`() {
        val withDetail = MenuChoice("cut", "Corte", "rev1", detail = "— R$ 35 · 30 min")
        val legacy = MenuChoice("cut", "Corte", "rev1")
        assertEquals(withDetail, legacy)
        assertEquals(withDetail.hashCode(), legacy.hashCode())
        assertNotEquals(withDetail, MenuChoice("cut", "Corte", "rev2", detail = "— R$ 35 · 30 min"))
        assertNotEquals(withDetail, MenuChoice("cut", "Corte Novo", "rev1", detail = "— R$ 35 · 30 min"))
    }

    @Test
    fun `confirmed details renders price across styles`() {
        val values = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "price" to "R$ 35",
            "professional" to "João",
        )
        for (key in listOf("confirmed_details", "rescheduled_details")) {
            for (preset in ConversationStyles.presetIds) {
                val styleBody = ConversationStyles.body(key, preset, true, false, false)
                val rendered = MessageTemplates.render(key, null, values, styleBody = styleBody)
                if (ConversationStyles.usesDecorativeEmojis(preset)) {
                    assertTrue(
                        "$preset/$key:\n$rendered",
                        rendered.contains("✨ *Serviço:* Corte\n💰 *Valor total:* R$ 35\n👤 *Profissional:* João"),
                    )
                } else {
                    assertTrue(
                        "$preset/$key:\n$rendered",
                        rendered.contains("*Serviço:* Corte\n*Valor total:* R$ 35\n*Profissional:* João"),
                    )
                    assertFalse("$preset/$key não deve ter emoji:\n$rendered", rendered.contains("💰"))
                }
            }
        }
    }

    @Test
    fun `missing price removes total line across styles`() {
        val baseValues = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "professional" to "João",
        )
        val cases = listOf(baseValues, baseValues + ("price" to ""), baseValues + ("price" to "   "))
        for (values in cases) {
            for (key in listOf("confirmed_details", "rescheduled_details")) {
                for (preset in ConversationStyles.presetIds) {
                    val styleBody = ConversationStyles.body(key, preset, true, false, false)
                    val rendered = MessageTemplates.render(key, null, values, styleBody = styleBody)
                    assertFalse("$preset/$key não deve conter Valor total:\n$rendered", rendered.contains("Valor total"))
                    assertFalse("$preset/$key não deve conter emoji de valor:\n$rendered", rendered.contains("💰"))
                    assertFalse("$preset/$key não deve vazar marcador:\n$rendered", rendered.contains("{{"))
                    if (ConversationStyles.usesDecorativeEmojis(preset)) {
                        assertTrue(
                            "$preset/$key:\n$rendered",
                            rendered.contains("✨ *Serviço:* Corte\n👤 *Profissional:* João"),
                        )
                    } else {
                        assertTrue(
                            "$preset/$key:\n$rendered",
                            rendered.contains("*Serviço:* Corte\n*Profissional:* João"),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `custom template without price stays unchanged`() {
        val custom = "Fechado! {{service}} com {{professional}} dia {{date}} às {{time}}."
        val baseValues = mapOf(
            "service" to "Corte",
            "professional" to "João",
            "date" to "16/09/2026",
            "time" to "09:30",
        )
        val expected = "Fechado! Corte com João dia 16/09/2026 às 09:30."
        assertEquals(expected, MessageTemplates.render("confirmed_details", custom, baseValues + ("price" to "R$ 35")))
        assertEquals(expected, MessageTemplates.render("confirmed_details", custom, baseValues))
    }

    @Test
    fun `custom template with missing price keeps safety`() {
        val baseValues = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "professional" to "João",
        )
        val spaced = "*Serviço:* {{service}}\n\n*Valor:* {{price}}\n\nAté lá!"
        assertEquals(
            "*Serviço:* Corte\n\nAté lá!",
            MessageTemplates.render("confirmed_details", spaced, baseValues),
        )

        // Linha única com {{price}} ausente cai para o padrão (também sem a linha de preço).
        val onlyPrice = "*Valor total:* {{price}}"
        val fallback = MessageTemplates.render("confirmed_details", onlyPrice, baseValues)
        assertTrue(fallback.contains("✨ *Serviço:* Corte"))
        assertFalse(fallback.contains("Valor total"))

        // Tag inválida na mesma linha de {{price}} continua rejeitada.
        val invalidOnPriceLine = "*Serviço:* {{service}}\n{{price}} {{secret}}"
        val rejected = MessageTemplates.render("confirmed_details", invalidOnPriceLine, baseValues)
        assertTrue(rejected.contains("📅 *Dia:* 16/09/2026"))

        // Valor vindo do cliente contendo "{{price}}" nunca é interpretado ou removido.
        assertEquals(
            "Oi {{price}}!",
            MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "{{price}}")),
        )
    }

    @Test
    fun `price tag label and codec round trip`() {
        assertEquals("Valor", MessageTemplates.tagLabels["price"])
        val raw = "Total: {{price}}"
        val encoded = MessageEditorCodec.toEditor(raw)
        assertFalse(encoded.contains("{{"))
        assertEquals("Total: [Valor]", MessageEditorCodec.display(encoded))
        assertEquals(raw, MessageEditorCodec.toBody(encoded))
    }

    private fun hasOrphanSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return true
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                i += 1
            }
        }
        return false
    }

    @Test
    fun `long service and professional names truncate to 120 chars with ellipsis across review confirmation reschedule cancel and no-slots notice`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() // quarta 09:00 America/Sao_Paulo
            val longService = "S".repeat(118) + "😀" + "X".repeat(3780)
            val longProf = "P".repeat(118) + "💈" + "Y".repeat(3780)
            val expectedService = "S".repeat(118) + "…"
            val expectedProf = "P".repeat(118) + "…"

            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveClient(ClientEntity("client", "Maria", ""))
            db.dao().saveService(ServiceEntity("svc-long", longService, 30, 3500L))
            db.dao().saveProfessional(ProfessionalEntity("pro-long", longProf))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-long", "svc-long")) // Salão: profissional só atende o serviço vinculado
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-long"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "pro-long", 3, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("thu", "pro-long", 4, 9 * 60, 18 * 60))

            var seq = 0
            val fake = FakeMessagingAdapter()
            suspend fun sendAndDeliver(text: String, chat: String = "chat-long"): Pair<ProcessResult, String> {
                val res = PersistentConversationCoordinator(db).process("ln-${seq++}", chat, "client", text, now)
                val outboxId = requireNotNull(res.outboxId)
                assertEquals(SendResult.Sent, OutboxDispatcher(db, fake, pauseGate = { false }).dispatch(outboxId))
                return res to fake.sent.last().second
            }

            // 1) Resumo antes de confirmar (Step.REVIEW): não estoura 4.000 chars e mantém 1 Confirmar / 2 Corrigir.
            sendAndDeliver("oi")
            sendAndDeliver("1")
            sendAndDeliver("1")
            sendAndDeliver("1")
            sendAndDeliver("1")
            val (review, deliveredReview) = sendAndDeliver("1")
            assertEquals(Step.REVIEW, review.session.step)
            assertTrue("Resumo excedeu 4000 chars (${deliveredReview.length})", deliveredReview.length <= MAX_OUTBOUND_BODY_LENGTH)
            assertTrue(deliveredReview.contains("*Serviço:* $expectedService"))
            assertTrue(deliveredReview.contains("*Profissional:* $expectedProf"))
            assertTrue("Resumo precisa manter 1 Confirmar:\n$deliveredReview", deliveredReview.contains("1️⃣ *Confirmar*"))
            assertTrue("Resumo precisa manter 2 Corrigir:\n$deliveredReview", deliveredReview.contains("2️⃣ *Corrigir*"))
            assertTrue(deliveredReview.contains("0️⃣ Menu principal"))
            assertFalse(deliveredReview.contains("XXXX"))
            assertFalse(deliveredReview.contains("YYYY"))
            assertFalse("Emoji não pode deixar surrogate órfão", hasOrphanSurrogate(deliveredReview))

            // 2) Confirmação do agendamento.
            val (confirmed, deliveredConfirm) = sendAndDeliver("1")
            assertEquals(Step.COMPLETE, confirmed.session.step)
            assertTrue(deliveredConfirm.length <= MAX_OUTBOUND_BODY_LENGTH)
            assertTrue(deliveredConfirm.contains("*Serviço:* $expectedService"))
            assertTrue(deliveredConfirm.contains("*Profissional:* $expectedProf"))
            assertTrue(deliveredConfirm.contains("0️⃣ Menu principal"))
            assertFalse(deliveredConfirm.contains("XXXX"))
            assertFalse(deliveredConfirm.contains("YYYY"))
            assertFalse(hasOrphanSurrogate(deliveredConfirm))

            // 3) Resumo e confirmação de reagendamento.
            sendAndDeliver("0")
            sendAndDeliver("2")
            sendAndDeliver("1")
            sendAndDeliver("1")
            sendAndDeliver("2")
            val (reschedReview, deliveredReschedReview) = sendAndDeliver("1")
            assertEquals(Step.REVIEW, reschedReview.session.step)
            assertTrue(deliveredReschedReview.contains("*Serviço:* $expectedService"))
            assertTrue(deliveredReschedReview.contains("*Profissional:* $expectedProf"))
            assertTrue(deliveredReschedReview.contains("1️⃣ *Confirmar*"))
            assertTrue(deliveredReschedReview.contains("2️⃣ *Corrigir*"))
            assertFalse(hasOrphanSurrogate(deliveredReschedReview))

            val (rescheduled, deliveredResched) = sendAndDeliver("1")
            assertEquals(Step.COMPLETE, rescheduled.session.step)
            assertTrue(deliveredResched.contains("*Serviço:* $expectedService"))
            assertTrue(deliveredResched.contains("*Profissional:* $expectedProf"))
            assertTrue(deliveredResched.contains("0️⃣ Menu principal"))
            assertFalse(deliveredResched.contains("XXXX"))
            assertFalse(deliveredResched.contains("YYYY"))
            assertFalse(hasOrphanSurrogate(deliveredResched))

            // 4) Resumo de cancelamento (ConversationReplyFormatter).
            sendAndDeliver("0")
            sendAndDeliver("2")
            sendAndDeliver("1")
            sendAndDeliver("2")
            val (cancelled, deliveredCancel) = sendAndDeliver("1")
            assertEquals(Step.COMPLETE, cancelled.session.step)
            assertTrue(deliveredCancel.length <= MAX_OUTBOUND_BODY_LENGTH)
            assertTrue(
                "Resumo de cancelamento deve cortar nomes em 120:\n$deliveredCancel",
                deliveredCancel.contains("*$expectedService* com *$expectedProf*"),
            )
            assertTrue(deliveredCancel.contains("0️⃣ Menu principal"))
            assertFalse(deliveredCancel.contains("XXXX"))
            assertFalse(deliveredCancel.contains("YYYY"))
            assertFalse(hasOrphanSurrogate(deliveredCancel))

            // 5) Aviso de profissional sem vaga nos próximos 7 dias.
            db.dao().saveProfessional(ProfessionalEntity("pro-free", "Carlos"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-free", "svc-long")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveWorkingHours(WorkingHoursEntity("wed-free", "pro-free", 3, 9 * 60, 18 * 60))
            db.dao().deleteWorkingHours("wed")
            db.dao().deleteWorkingHours("thu")
            sendAndDeliver("oi", "chat-no-days")
            sendAndDeliver("1", "chat-no-days")
            sendAndDeliver("1", "chat-no-days")
            // Ordem alfabética: 1 = Carlos, 2 = PPP...
            val (noDays, deliveredNoDays) = sendAndDeliver("2", "chat-no-days")
            assertEquals(Step.PROFESSIONAL, noDays.session.step)
            assertTrue(deliveredNoDays.length <= MAX_OUTBOUND_BODY_LENGTH)
            assertTrue(
                "Aviso de profissional sem vaga deve cortar nome em 120:\n$deliveredNoDays",
                deliveredNoDays.contains("*$expectedProf* não tem horário livre nos próximos 7 dias. Escolha outro profissional:"),
            )
            assertTrue(deliveredNoDays.contains("1️⃣ Carlos"))
            assertTrue(deliveredNoDays.contains("0️⃣ Menu principal"))
            assertFalse(deliveredNoDays.contains("YYYY"))
            assertFalse(hasOrphanSurrogate(deliveredNoDays))

            // 6) Nomes já gravados no banco permanecem intactos (só o texto enviado é cortado).
            assertEquals(longService, db.dao().service("svc-long")?.name)
            assertEquals(longProf, db.dao().professional("pro-long")?.name)
        } finally {
            db.close()
        }
    }

    @Test
    fun `service and professional names of exactly 120 chars are sent intact without ellipsis`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
            val exactService = "A".repeat(120)
            val exactProf = "B".repeat(120)

            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveClient(ClientEntity("client", "Maria", ""))
            db.dao().saveService(ServiceEntity("svc-120", exactService, 30, 3500L))
            db.dao().saveProfessional(ProfessionalEntity("pro-120", exactProf))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-120", "svc-120")) // Salão: profissional só atende o serviço vinculado
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-120"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "pro-120", 3, 9 * 60, 18 * 60))

            var seq = 0
            suspend fun send(text: String, chat: String = "chat-120") =
                PersistentConversationCoordinator(db).process("ex-${seq++}", chat, "client", text, now)

            listOf("oi", "1", "1", "1", "1").forEach { send(it) }
            val review = send("1").reply!!
            assertTrue(review.contains("*Serviço:* $exactService\n"))
            assertTrue(review.contains("*Profissional:* $exactProf\n"))
            assertFalse(review.contains("…"))

            val confirmed = send("1").reply!!
            assertTrue(confirmed.contains("*Serviço:* $exactService\n"))
            assertTrue(confirmed.contains("*Profissional:* $exactProf\n"))
            assertFalse(confirmed.contains("…"))

            listOf("0", "2", "1", "2").forEach { send(it) }
            val cancelled = send("1").reply!!
            assertTrue(cancelled.contains("*$exactService* com *$exactProf*"))
            assertFalse(cancelled.contains("…"))

            db.dao().saveProfessional(ProfessionalEntity("pro-other", "Carlos"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-other", "svc-120")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveWorkingHours(WorkingHoursEntity("wed-o", "pro-other", 3, 9 * 60, 18 * 60))
            db.dao().deleteWorkingHours("wed")
            listOf("oi", "1", "1").forEach { send(it, "chat-120-nodays") }
            // Ordem alfabética: 1 = BBB..., 2 = Carlos.
            val noDays = send("1", "chat-120-nodays").reply!!
            assertTrue(noDays.contains("*$exactProf* não tem horário livre nos próximos 7 dias. Escolha outro profissional:"))
        } finally {
            db.close()
        }
    }
}
