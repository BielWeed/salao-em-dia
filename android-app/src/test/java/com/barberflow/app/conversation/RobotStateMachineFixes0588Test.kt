package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RobotStateMachineFixes0588Test {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val dayMs = 24 * 60 * minute
    private var seq = 0

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("manicure", "Manicure", 30, 4500))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-thu", "ana", 4, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(
        chat: String,
        text: String,
        clientId: String = "client",
        at: Long = now,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult = PersistentConversationCoordinator(db).process(
        eventId = "r0588-${seq++}",
        conversationId = chat,
        clientId = clientId,
        text = text,
        now = at,
        preservePendingPrompt = preservePendingPrompt,
    )

    private suspend fun deliver(outboxId: String?) {
        assertEquals(
            SendResult.Sent,
            OutboxDispatcher(db, FakeMessagingAdapter(), pauseGate = { false }).dispatch(requireNotNull(outboxId)),
        )
    }

    private suspend fun failDelivery(outboxId: String?) {
        assertTrue(
            OutboxDispatcher(db, FakeMessagingAdapter(fail = true), pauseGate = { false })
                .dispatch(requireNotNull(outboxId)) is SendResult.Failed,
        )
    }

    // --- #1: Step.DATE e Step.TIME preservam outboxId quando menu reconstruído é idêntico ---

    @Test fun `invalid input on unchanged DATE menu preserves delivered outboxId and avoids undelivered loop after send failure`() = runBlocking {
        val chat = "chat-date-same"
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        val dateRes = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.DATE, dateRes.session.step)
        val deliveredDateOutboxId = requireNotNull(dateRes.outboxId)
        deliver(deliveredDateOutboxId)
        assertEquals(deliveredDateOutboxId, MenuSnapshot.read(db.menus().get(chat))?.outboxId)

        val invalid = send(chat, "abc", preservePendingPrompt = true)
        assertEquals(Step.DATE, invalid.session.step)
        assertTrue(invalid.unrecognizedInput)
        val afterInvalid = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(deliveredDateOutboxId, afterInvalid.outboxId)
        assertNull(afterInvalid.rebuiltOutboxId)

        // Se a resposta "não entendi" falhar, o menu entregue anteriormente continua válido para "1".
        failDelivery(invalid.outboxId)
        val next = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.TIME, next.session.step)
        assertEquals("2026-09-16", next.session.date)
        assertFalse(next.unrecognizedInput)
    }

    @Test fun `invalid input on changed DATE menu saves new snapshot and binds rebuiltOutboxId`() = runBlocking {
        val chat = "chat-date-changed"
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        val dateRes = send(chat, "1", preservePendingPrompt = true)
        val deliveredDateOutboxId = requireNotNull(dateRes.outboxId)
        deliver(deliveredDateOutboxId)

        // Bloqueia quarta 16/09 inteiro; a lista muda para conter apenas quinta 17/09.
        db.dao().saveTimeBlock(TimeBlockEntity("blk-wed", "ana", now, now + 9 * 3_600_000L, "Lotado"))
        val invalid = send(chat, "abc", preservePendingPrompt = true)
        assertEquals(Step.DATE, invalid.session.step)
        assertTrue(invalid.unrecognizedInput)
        val afterInvalid = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("2026-09-17"), afterInvalid.items.map { it.id })
        assertNotEquals(deliveredDateOutboxId, afterInvalid.outboxId)
        assertEquals(invalid.outboxId, afterInvalid.outboxId)
        assertEquals(invalid.outboxId, afterInvalid.rebuiltOutboxId)
    }

    @Test fun `invalid input on unchanged TIME menu preserves delivered outboxId and avoids undelivered loop after send failure`() = runBlocking {
        val chat = "chat-time-same"
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        val timeRes = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.TIME, timeRes.session.step)
        val deliveredTimeOutboxId = requireNotNull(timeRes.outboxId)
        deliver(deliveredTimeOutboxId)
        assertEquals(deliveredTimeOutboxId, MenuSnapshot.read(db.menus().get(chat))?.outboxId)

        val invalid = send(chat, "abc", preservePendingPrompt = true)
        assertEquals(Step.TIME, invalid.session.step)
        assertTrue(invalid.unrecognizedInput)
        val afterInvalid = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(deliveredTimeOutboxId, afterInvalid.outboxId)
        assertNull(afterInvalid.rebuiltOutboxId)

        failDelivery(invalid.outboxId)
        val next = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.REVIEW, next.session.step)
        assertEquals("09:30", next.session.time)
        assertFalse(next.unrecognizedInput)
    }

    @Test fun `invalid input on changed TIME menu saves new snapshot and binds rebuiltOutboxId`() = runBlocking {
        val chat = "chat-time-changed"
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
        val timeRes = send(chat, "1", preservePendingPrompt = true)
        val deliveredTimeOutboxId = requireNotNull(timeRes.outboxId)
        deliver(deliveredTimeOutboxId)

        // Ocupa 09:30 para forçar mudança da lista de horários.
        db.dao().saveTimeBlock(TimeBlockEntity("blk-0930", "ana", now + 30 * minute, now + 60 * minute, "Ocupado"))
        val invalid = send(chat, "abc", preservePendingPrompt = true)
        assertEquals(Step.TIME, invalid.session.step)
        assertTrue(invalid.unrecognizedInput)
        val afterInvalid = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertFalse("09:30" in afterInvalid.items.map { it.id })
        assertNotEquals(deliveredTimeOutboxId, afterInvalid.outboxId)
        assertEquals(invalid.outboxId, afterInvalid.outboxId)
        assertEquals(invalid.outboxId, afterInvalid.rebuiltOutboxId)
    }

    // --- #2: dateMenu reavalia excludedProfessionalIds quando P1 libera vaga e P2 fica sem vaga ---

    @Test fun `dateMenu reevaluates excluded professionals when P1 regains slots and P2 loses all slots`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        val chat = "chat-p1-reopen"
        send(chat, "oi")
        send(chat, "1")
        send(chat, "1") // Manicure: 1=Ana, 2=Carol, 3=Qualquer
        val fallback1 = send(chat, "1") // Ana sem vaga -> excluída
        assertEquals(Step.PROFESSIONAL, fallback1.session.step)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)

        val dateCarol = send(chat, "1") // Escolhe Carol -> Step.DATE
        assertEquals(Step.DATE, dateCarol.session.step)
        assertEquals("carol", dateCarol.session.professional)

        // Ana libera vaga enquanto Carol fica sem horário nos próximos 7 dias.
        dao.deleteTimeBlock("vac-ana")
        dao.saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))

        val fallback2 = send(chat, "1") // Hoje em Carol -> timeMenu vazio -> dateMenu
        assertEquals("Cliente não pode ir para Step.START quando Ana voltou a ter vaga", Step.PROFESSIONAL, fallback2.session.step)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("carol"), snap.excludedProfessionalIds)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(fallback2.reply!!.contains("1️⃣ Ana"))
        assertTrue(fallback2.reply!!.contains("*Carol* não tem horário livre nos próximos 7 dias."))
    }

    @Test fun `dateMenu keeps old exclusions when another non-excluded eligible professional has slots and ends at START when nobody has slots`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        dao.saveProfessional(ProfessionalEntity("duda", "Duda"))
        dao.saveProfessionalService(ProfessionalServiceEntity("duda", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-duda-wed", "duda", 3, 9 * 60, 18 * 60))
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        // Caso A: Duda livre -> mantém ana e carol excluídas.
        val chatKeep = "chat-keep-excl"
        send(chatKeep, "oi")
        send(chatKeep, "1")
        send(chatKeep, "1")
        send(chatKeep, "1") // Ana excluída
        send(chatKeep, "1") // Carol -> DATE
        dao.saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        val afterCarol = send(chatKeep, "1")
        assertEquals(Step.PROFESSIONAL, afterCarol.session.step)
        val keepSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chatKeep)))
        assertEquals(listOf("ana", "carol"), keepSnap.excludedProfessionalIds)
        assertEquals(listOf("duda", "qualquer"), keepSnap.items.map { it.id })

        // Caso B: Duda também fica sem vaga -> cai em Step.START com aviso de 7 dias.
        dao.saveTimeBlock(TimeBlockEntity("vac-duda", "duda", now - dayMs, now + 8 * dayMs, "Férias"))
        val noneAvailable = send(chatKeep, "1") // Duda -> dateMenu sem ninguém
        assertEquals(Step.START, noneAvailable.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatKeep)?.kind)
        assertTrue(noneAvailable.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))
    }

    @Test fun `dateMenu reopens P1 even when non-excluded eligible P3 has no free slots`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        dao.saveProfessional(ProfessionalEntity("duda", "Duda"))
        dao.saveProfessionalService(ProfessionalServiceEntity("duda", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-duda-wed", "duda", 3, 9 * 60, 18 * 60))
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        val chat = "chat-reopen-p3-full"
        send(chat, "oi")
        send(chat, "1")
        send(chat, "1")
        send(chat, "1") // Ana excluída
        send(chat, "1") // Carol -> DATE

        dao.deleteTimeBlock("vac-ana")
        dao.saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        dao.saveTimeBlock(TimeBlockEntity("vac-duda", "duda", now - dayMs, now + 8 * dayMs, "Férias"))

        val fallback = send(chat, "1")
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("carol"), snap.excludedProfessionalIds)
        assertTrue("Ana precisa voltar à lista quando é a única com vaga", "ana" in snap.items.map { it.id })
    }

    // --- #3: hasNewOwnerSpeech na fronteira exata de 60 minutos ---

    @Test fun `hasNewOwnerSpeech does not block autoResumeIfExpired at exact 60 minute boundary`() = runBlocking {
        val chat = "wa:" + "1".repeat(64)
        val t0 = now
        val checkAt = t0 + PAUSE_AUTO_RESUME_MS + 10_000L
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-b60", "Maria", "", source = "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Maria",
                clientId = "c-b60",
                paused = true,
                lastSeenAt = t0,
                automationSince = 0L,
                lastProcessedAt = t0,
                pausedAt = t0,
            ),
        )
        val fake = FakeMessagingAdapter()
        val proc = OperationalMessageProcessor(db, fake, enabled = { true }, now = { checkAt })
        val ownAtBoundary = OperationalEvent("own-exact-60", "Já retorno", checkAt - PAUSE_AUTO_RESUME_MS, own = true)
        val inbound = OperationalEvent("cli-exact-60", "oi", checkAt, own = false)
        val result = proc.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Maria", listOf(ownAtBoundary, inbound)),
        )
        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
        assertFalse(requireNotNull(dao.messagingBinding(chat)).paused)
    }

    @Test fun `hasNewOwnerSpeech still blocks autoResumeIfExpired 1 ms before 60 minute boundary`() = runBlocking {
        val chat = "wa:" + "2".repeat(64)
        val t0 = now
        val checkAt = t0 + PAUSE_AUTO_RESUME_MS + 10_000L
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-b59", "Maria", "", source = "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Maria",
                clientId = "c-b59",
                paused = true,
                lastSeenAt = t0,
                automationSince = 0L,
                lastProcessedAt = t0,
                pausedAt = t0,
            ),
        )
        val fake = FakeMessagingAdapter()
        val proc = OperationalMessageProcessor(db, fake, enabled = { true }, now = { checkAt })
        val ownBeforeBoundary = OperationalEvent("own-59m", "Já retorno", checkAt - PAUSE_AUTO_RESUME_MS + 1L, own = true)
        val inbound = OperationalEvent("cli-59m", "oi", checkAt, own = false)
        val result = proc.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Maria", listOf(ownBeforeBoundary, inbound)),
        )
        assertNull(result)
        assertTrue(fake.sent.isEmpty())
        val binding = requireNotNull(dao.messagingBinding(chat))
        assertTrue(binding.paused)
        assertEquals(ownBeforeBoundary.timestamp, binding.pausedAt)
    }

    @Test fun `hasNewOwnerSpeech protects owner speech during blind window when client message is within 60 minutes`() = runBlocking {
        val chat = "wa:" + "3".repeat(64)
        val blindFrom = now
        val blindUntil = now + 70 * minute
        val ownTs = now + 5 * minute // 65 min atrás de blindUntil, mas apenas 56 min antes do cliente.
        val clientTs = now + 61 * minute // 9 min atrás de blindUntil, nascida no escuro.
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-blind", "Maria", "", source = "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Maria",
                clientId = "c-blind",
                paused = true,
                lastSeenAt = blindFrom,
                automationSince = 0L,
                lastProcessedAt = blindFrom,
                pausedAt = blindFrom,
            ),
        )
        val fake = FakeMessagingAdapter()
        val proc = OperationalMessageProcessor(
            db,
            fake,
            enabled = { true },
            now = { blindUntil },
            blindWindow = { blindFrom to blindUntil },
        )
        val result = proc.process(
            OperationalBatch(
                chat,
                OperationalIdentitySource.SHORTCUT,
                "Maria",
                listOf(
                    OperationalEvent("own-blind", "Já te atendo", ownTs, own = true),
                    OperationalEvent("cli-blind", "oi", clientTs, own = false),
                ),
            ),
        )
        assertNull(result)
        assertTrue(fake.sent.isEmpty())
        val binding = requireNotNull(dao.messagingBinding(chat))
        assertTrue(binding.paused)
        assertEquals(ownTs, binding.pausedAt)
    }

    // --- #5: provisionalName remove marcas invisíveis/Bidi/NBSP e cai em Cliente WhatsApp ---

    @Test fun `provisionalName strips invisible bidi marks preserves ZWJ and falls back when only invisible chars remain`() = runBlocking {
        val cases = listOf(
            "\u202E\u200B\u200F\u00A0\u2066\u2069" to "Cliente WhatsApp",
            "\u200D" to "Cliente WhatsApp",
            "\u202EJoão\u200B \u00A0Silva\u202C" to "João Silva",
            "Ana \uD83D\uDC69\u200D\uD83D\uDCBB" to "Ana \uD83D\uDC69\u200D\uD83D\uDCBB",
        )
        cases.forEachIndexed { idx, (label, expected) ->
            val chat = "wa:" + ('a' + idx).toString().repeat(64)
            val fake = FakeMessagingAdapter()
            val proc = OperationalMessageProcessor(db, fake, enabled = { true }, now = { now })
            val result = proc.process(
                OperationalBatch(
                    chat,
                    OperationalIdentitySource.SHORTCUT,
                    label,
                    listOf(OperationalEvent("prov-$idx", "oi", now, own = false)),
                ),
            )
            assertEquals(SendResult.Sent, result)
            val clientId = requireNotNull(db.dao().messagingBinding(chat)?.clientId)
            assertEquals("label=$idx", expected, db.dao().client(clientId)?.name)
        }
    }

    // --- #6: ConversationReplyFormatter e reviewFor sanitizam *, \r e \n ---

    @Test fun `formatter and reviewFor sanitize asterisks and line breaks in client service and professional names`() = runBlocking {
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-dirty", "Maria *Silva*\r\nAdmin", "", nameConfirmed = true))
        dao.saveClient(ClientEntity("c-stars", "***\n", "", nameConfirmed = true))
        dao.saveService(ServiceEntity("svc-dirty", "Corte\n*VIP*", 30, 4000))
        dao.saveProfessional(ProfessionalEntity("pro-dirty", "Ana\r*Paula*"))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-dirty", "svc-dirty"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-dirty"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-pro-dirty", "pro-dirty", 3, 9 * 60, 18 * 60))
        val aptStart = now + 3 * 3_600_000L
        dao.insertAppointment(
            AppointmentEntity("apt-dirty", "c-dirty", "pro-dirty", "svc-dirty", aptStart, aptStart + 1_800_000L, "CONFIRMED"),
        )

        val formatter = ConversationReplyFormatter(db)
        val registered = formatter.format(
            Transition(Session(step = Step.SERVICE), "Menu", messageKey = "name_registered"),
            "c-dirty",
            ConversationPreferencesEntity(),
        )
        assertTrue(registered, registered.contains("Prazer, *Maria Silva Admin*!"))
        assertFalse(registered, registered.contains("*Silva*"))
        assertFalse(registered, registered.contains('\r'))

        val emptyClient = formatter.format(
            Transition(Session(step = Step.SERVICE), "Menu", messageKey = "name_registered"),
            "c-stars",
            ConversationPreferencesEntity(),
        )
        assertFalse(emptyClient, emptyClient.contains("{{"))
        assertFalse(emptyClient, emptyClient.contains("**"))

        val cancelled = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "svc-dirty", professional = "pro-dirty", targetAppointmentId = "apt-dirty"),
                "Ok",
                messageKey = "cancelled",
            ),
            "c-dirty",
            ConversationPreferencesEntity(),
        )
        assertTrue(cancelled, cancelled.contains("*Corte VIP* com *Ana Paula*,"))
        assertFalse(cancelled, cancelled.contains('\r'))

        // reviewFor: serviços ordenados por nome; usa ID explícito via seleção pelo snapshot.
        val chat = "chat-review-dirty"
        send(chat, "oi", clientId = "c-dirty")
        send(chat, "1", clientId = "c-dirty")
        val servicesSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val dirtyServiceIdx = servicesSnap.items.indexOfFirst { it.id == "svc-dirty" } + 1
        assertTrue(dirtyServiceIdx > 0)
        send(chat, dirtyServiceIdx.toString(), clientId = "c-dirty")
        val prosSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val dirtyProfIdx = prosSnap.items.indexOfFirst { it.id == "pro-dirty" } + 1
        assertTrue(dirtyProfIdx > 0)
        send(chat, dirtyProfIdx.toString(), clientId = "c-dirty")
        send(chat, "1", clientId = "c-dirty")
        val review = send(chat, "1", clientId = "c-dirty")
        assertEquals(Step.REVIEW, review.session.step)
        val reviewReply = requireNotNull(review.reply)
        assertTrue(reviewReply, reviewReply.contains("*Serviço:* Corte VIP\n*Profissional:* Ana Paula\n"))

        // Fallback seguro quando o nome só contém asteriscos e quebras de linha.
        dao.saveService(ServiceEntity("svc-stars", "***\n", 30, 4000))
        dao.saveProfessional(ProfessionalEntity("pro-stars", "*\r\n*"))
        dao.insertAppointment(
            AppointmentEntity("apt-stars", "c-dirty", "pro-stars", "svc-stars", aptStart, aptStart + 1_800_000L, "CONFIRMED"),
        )
        val cancelledFallback = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "svc-stars", professional = "pro-stars", targetAppointmentId = "apt-stars"),
                "Ok",
                messageKey = "cancelled",
            ),
            "c-dirty",
            ConversationPreferencesEntity(),
        )
        assertTrue(cancelledFallback, cancelledFallback.contains("*Serviço* com *Profissional*,"))
    }

    @Test fun `confirm and confirmExisting sanitize asterisks and line breaks in details`() = runBlocking {
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-dirty-flow", "Maria *Silva*\r\nAdmin", "", nameConfirmed = true))
        dao.saveService(ServiceEntity("svc-dirty-flow", "Corte\n*VIP*", 30, 4000))
        dao.saveProfessional(ProfessionalEntity("pro-dirty-flow", "Ana\r*Paula*"))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-dirty-flow", "svc-dirty-flow"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-dirty-flow"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-pro-dirty-flow", "pro-dirty-flow", 3, 9 * 60, 18 * 60))

        val chat = "chat-confirm-reschedule-dirty"
        send(chat, "oi", clientId = "c-dirty-flow")
        send(chat, "1", clientId = "c-dirty-flow")
        val servicesSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val serviceIdx = servicesSnap.items.indexOfFirst { it.id == "svc-dirty-flow" } + 1
        assertTrue(serviceIdx > 0)
        send(chat, serviceIdx.toString(), clientId = "c-dirty-flow")
        val prosSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val profIdx = prosSnap.items.indexOfFirst { it.id == "pro-dirty-flow" } + 1
        assertTrue(profIdx > 0)
        send(chat, profIdx.toString(), clientId = "c-dirty-flow")
        send(chat, "1", clientId = "c-dirty-flow") // Hoje 16/09
        send(chat, "1", clientId = "c-dirty-flow") // 09:30 -> REVIEW
        val confirmed = send(chat, "1", clientId = "c-dirty-flow")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val confirmedReply = requireNotNull(confirmed.reply)
        assertTrue(confirmedReply, confirmedReply.contains("*Serviço:* Corte VIP"))
        assertTrue(confirmedReply, confirmedReply.contains("*Profissional:* Ana Paula"))
        assertFalse(confirmedReply, confirmedReply.contains('\r'))
        assertFalse(confirmedReply, confirmedReply.contains("*VIP*"))
        assertFalse(confirmedReply, confirmedReply.contains("*Paula*"))
        assertFalse(confirmedReply, confirmedReply.contains("*Silva*"))
        assertFalse(confirmedReply, confirmedReply.contains("Corte\n"))

        // Reagendamento (confirmExisting / rescheduled_details).
        send(chat, "menu", clientId = "c-dirty-flow")
        send(chat, "2", clientId = "c-dirty-flow") // Agendamentos
        send(chat, "1", clientId = "c-dirty-flow") // Cartão do agendamento
        send(chat, "1", clientId = "c-dirty-flow") // Reagendar -> DATE
        send(chat, "1", clientId = "c-dirty-flow") // Hoje 16/09 -> TIME
        val rescheduleReview = send(chat, "1", clientId = "c-dirty-flow") // Primeiro horário livre != 09:30 -> REVIEW
        assertEquals(Step.REVIEW, rescheduleReview.session.step)
        val rescheduled = send(chat, "1", clientId = "c-dirty-flow")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        val rescheduledReply = requireNotNull(rescheduled.reply)
        assertTrue(rescheduledReply, rescheduledReply.contains("*Serviço:* Corte VIP"))
        assertTrue(rescheduledReply, rescheduledReply.contains("*Profissional:* Ana Paula"))
        assertFalse(rescheduledReply, rescheduledReply.contains('\r'))
        assertFalse(rescheduledReply, rescheduledReply.contains("*VIP*"))
        assertFalse(rescheduledReply, rescheduledReply.contains("*Paula*"))
        assertFalse(rescheduledReply, rescheduledReply.contains("*Silva*"))
        assertFalse(rescheduledReply, rescheduledReply.contains("Corte\n"))
    }

    // --- #7 (parte 2): parseClientName remove saudação + vírgula opcional antes de stripIntroPhrase ---

    @Test fun `parseClientName strips leading greetings with optional comma before intro phrase while keeping rejections intact`() {
        assertEquals("João", parseClientName("Oi, João"))
        assertEquals("Maria", parseClientName("oi,Maria"))
        assertEquals("Maria", parseClientName("OLÁ,MARIA"))
        assertEquals("Maria", parseClientName("E AÍ,MARIA"))
        assertEquals("Ana", parseClientName("Olá, sou a Ana"))
        assertEquals("Carlos Eduardo", parseClientName("Bom dia, meu nome é Carlos Eduardo"))
        assertEquals("Pedro", parseClientName("Boa tarde, Pedro"))
        assertEquals("Júlia", parseClientName("Boa noite, Júlia"))
        assertEquals("Lucas", parseClientName("E aí, Lucas"))
        assertEquals("Bia", parseClientName("Opa, Bia"))
        assertEquals("Oier", parseClientName("Oier"))
        assertEquals("Bom Jesus", parseClientName("Bom Jesus"))

        listOf(
            "Oi",
            "Oi, ",
            "Oi, tudo bem",
            "Bom dia, quero cortar",
            "Bom dia, corte e barba",
            "Oi, Oi, João",
            "Oi, 123",
            "Oi, bom dia",
            "Opa tudo bem",
        ).forEach { rejected ->
            assertNull("Não deve aceitar '$rejected'", parseClientName(rejected))
        }
    }

    // --- #8: ConversationEngine.validDate aceita DD/MM/AAAA válido e recusa datas inválidas ---

    @Test fun `ConversationEngine accepts valid DD MM YYYY dates and rejects invalid ones`() {
        val engine = ConversationEngine()
        val dateStep = Session(step = Step.DATE, service = "Corte", professional = "Ana")

        val fullValid = engine.handle(dateStep, "20/09/2026")
        assertEquals(Step.TIME, fullValid.session.step)
        assertEquals("20/09/2026", fullValid.session.date)

        val leapValid = engine.handle(dateStep, "29/02/2028")
        assertEquals(Step.TIME, leapValid.session.step)
        assertEquals("29/02/2028", leapValid.session.date)

        val shortValid = engine.handle(dateStep, "20/09")
        assertEquals(Step.TIME, shortValid.session.step)
        assertEquals("20/09", shortValid.session.date)

        listOf("29/02/2026", "31/04/2026", "32/01/2026", "20/09/26", "00/00/0000").forEach { bad ->
            val result = engine.handle(dateStep, bad)
            assertEquals("Data inválida '$bad' deve permanecer em DATE", Step.DATE, result.session.step)
            assertTrue("Data inválida '$bad' deve marcar unrecognizedInput", result.unrecognizedInput)
        }
    }
}
