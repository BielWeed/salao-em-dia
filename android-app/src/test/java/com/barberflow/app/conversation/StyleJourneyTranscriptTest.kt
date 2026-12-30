package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/**
 * T41 — Teste de ponta a ponta cobrindo as 9 jornadas do robô de WhatsApp nos 4 estilos
 * prontos (PADRAO, FORMAL, DESCONTRAIDO, ENXUTO) passando pelo caminho real do processador
 * operacional (`OperationalMessageProcessor` -> `PersistentConversationCoordinator` ->
 * `ConversationReplyFormatter` -> `OutboxDispatcher` -> `MessagingAdapter`).
 *
 * Gera as transcrições legíveis em `android-app/build/conversas-estilos/<ESTILO>.md`
 * e o consolidado em `android-app/build/conversas-estilos/RESUMO.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StyleJourneyTranscriptTest {

    private data class StyleSpec(
        val id: String,
        val title: String,
        val emojis: Boolean,
        val formal: Boolean,
        val concise: Boolean,
    )

    private data class RenderedOption(
        val number: Int,
        val label: String,
    )

    private data class Exchange(
        val clientText: String,
        val robotReply: String?,
        val noteBefore: String? = null,
    )

    private data class JourneyTranscript(
        val number: Int,
        val title: String,
        val contextNote: String,
        val exchanges: List<Exchange>,
    ) {
        val robotMessageCount: Int
            get() = exchanges.count { it.robotReply != null }

        val optionSignature: List<List<Int>>
            get() = exchanges.map { exchange ->
                exchange.robotReply?.let { reply -> extractNumberedOptions(reply).map(RenderedOption::number) } ?: emptyList()
            }
    }

    private data class StyleRun(
        val spec: StyleSpec,
        val journeys: List<JourneyTranscript>,
    )

    private inner class ConversationDriver(
        private val db: AppDatabase,
        private val fake: FakeMessagingAdapter,
        private val styleId: String,
        private val journeyNumber: Int,
        val chatId: String,
        private val displayLabel: String,
        initialClock: Long = BASE_NOW,
    ) {
        var clock: Long = initialClock
            private set
        private var seq = 0
        private var turn = 0
        private var pendingNote: String? = null
        val exchanges = mutableListOf<Exchange>()

        fun advanceClock(deltaMs: Long, note: String) {
            clock += deltaMs
            pendingNote = note
        }

        suspend fun send(text: String, expectReply: Boolean = true): String? {
            clock += 1_000L
            turn += 1
            val beforeSent = fake.sent.size
            val eventKey = "t41-${styleId.lowercase(Locale.ROOT)}-j$journeyNumber-${seq++}"
            val batch = OperationalBatch(
                identityHash = chatId,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = displayLabel,
                events = listOf(OperationalEvent(eventKey, text, clock, own = false)),
            )
            val result = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
            ).process(batch)

            val note = pendingNote
            pendingNote = null

            if (expectReply) {
                assertEquals(
                    "[$styleId J$journeyNumber T$turn] Esperava SendResult.Sent para '$text'",
                    SendResult.Sent,
                    result,
                )
                assertEquals(
                    "[$styleId J$journeyNumber T$turn] Esperava exatamente 1 mensagem enviada para '$text'",
                    beforeSent + 1,
                    fake.sent.size,
                )
                val (sentChat, sentBody) = fake.sent.last()
                assertEquals("[$styleId J$journeyNumber T$turn] Conversa de destino divergente", chatId, sentChat)
                assertValidRobotReply(styleId, journeyNumber, turn, sentBody)
                exchanges += Exchange(clientText = text, robotReply = sentBody, noteBefore = note)
                return sentBody
            } else {
                assertNull(
                    "[$styleId J$journeyNumber T$turn] Robô não deveria responder para '$text'",
                    result,
                )
                assertEquals(
                    "[$styleId J$journeyNumber T$turn] Nenhuma mensagem deveria ser despachada para '$text'",
                    beforeSent,
                    fake.sent.size,
                )
                exchanges += Exchange(clientText = text, robotReply = null, noteBefore = note)
                return null
            }
        }
    }

    @Test
    fun `runs all 9 journeys across all 4 styles and writes transcripts and summary`() = runBlocking {
        assertEquals(DayOfWeek.TUESDAY, BASE_DATE.dayOfWeek)
        assertEquals(ConversationStyles.presetIds, STYLES.map(StyleSpec::id))

        val runs = STYLES.mapIndexed { styleIndex, spec ->
            runAllJourneysForStyle(styleIndex, spec)
        }

        // Os 4 estilos devem produzir textos diferentes na saudação (tanto para cliente novo quanto já cadastrado).
        val newClientGreetings = runs.map { run ->
            requireNotNull(run.journeys.first { it.number == 1 }.exchanges.first().robotReply)
        }
        assertEquals(
            "Os 4 estilos devem produzir saudações diferentes na jornada 1 (pessoa nova): $newClientGreetings",
            STYLES.size,
            newClientGreetings.toSet().size,
        )

        val returningClientGreetings = runs.map { run ->
            requireNotNull(run.journeys.first { it.number == 2 }.exchanges.first().robotReply)
        }
        assertEquals(
            "Os 4 estilos devem produzir saudações diferentes na jornada 2 (menu principal): $returningClientGreetings",
            STYLES.size,
            returningClientGreetings.toSet().size,
        )

        // Em cada jornada, todos os 4 estilos devem manter exatamente os mesmos números de opção.
        val baseline = runs.first()
        for (journeyIndex in baseline.journeys.indices) {
            val expectedJourney = baseline.journeys[journeyIndex]
            for (run in runs.drop(1)) {
                val actualJourney = run.journeys[journeyIndex]
                assertEquals(
                    "Números de opção diferem na jornada ${expectedJourney.number} entre ${baseline.spec.id} e ${run.spec.id}",
                    expectedJourney.optionSignature,
                    actualJourney.optionSignature,
                )
            }
        }

        // Grava as transcrições por estilo e o resumo consolidado.
        val outputDir = resolveOutputDir()
        for (run in runs) {
            val transcriptFile = File(outputDir, "${run.spec.id}.md")
            transcriptFile.writeText(renderStyleTranscript(run), Charsets.UTF_8)
            assertTrue("Arquivo de transcrição não foi gravado: $transcriptFile", transcriptFile.isFile && transcriptFile.length() > 0L)
        }

        val summaryFile = File(outputDir, "RESUMO.md")
        summaryFile.writeText(renderSummary(runs), Charsets.UTF_8)
        assertTrue("Arquivo RESUMO.md não foi gravado: $summaryFile", summaryFile.isFile && summaryFile.length() > 0L)
    }

    private suspend fun runAllJourneysForStyle(styleIndex: Int, spec: StyleSpec): StyleRun {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            seedBarbershop(db, spec)
            val fake = FakeMessagingAdapter()
            val journeys = listOf(
                runJourney1NewClient(db, fake, styleIndex, spec),
                runJourney2FullBooking(db, fake, styleIndex, spec),
                runJourney3Pagination(db, fake, styleIndex, spec),
                runJourney4InvalidServiceInput(db, fake, styleIndex, spec),
                runJourney5MenuAndZeroReset(db, fake, styleIndex, spec),
                runJourney6ViewAndCancelBooking(db, fake, styleIndex, spec),
                runJourney7RescheduleBooking(db, fake, styleIndex, spec),
                runJourney8HumanHandoff(db, fake, styleIndex, spec),
                runJourney9TimeoutRestart(db, fake, styleIndex, spec),
            )
            return StyleRun(spec, journeys)
        } finally {
            db.close()
        }
    }

    private suspend fun seedBarbershop(db: AppDatabase, spec: StyleSpec) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = BUSINESS_ZONE.id))
        dao.saveConversationPreferences(
            ConversationPreferencesEntity(
                timeoutMinutes = 30,
                stylePresetId = spec.id,
                styleEmojis = spec.emojis,
                styleFormal = spec.formal,
                styleConcise = spec.concise,
            ),
        )

        // Catálogo fictício: 2 serviços (ordenados por nome: 1=Barba, 2=Corte) e 2 profissionais (1=Leo, 2=Rafa).
        dao.saveService(ServiceEntity(SERVICE_CORTE_ID, "Corte", 30, 4000L))
        dao.saveService(ServiceEntity(SERVICE_BARBA_ID, "Barba", 20, 3000L))
        dao.saveProfessional(ProfessionalEntity(PROF_RAFA_ID, "Rafa"))
        dao.saveProfessional(ProfessionalEntity(PROF_LEO_ID, "Leo"))
        for (profId in listOf(PROF_RAFA_ID, PROF_LEO_ID)) {
            for (svcId in listOf(SERVICE_CORTE_ID, SERVICE_BARBA_ID)) {
                dao.saveProfessionalService(ProfessionalServiceEntity(profId, svcId))
            }
        }

        // Expediente 09:00–19:00 todos os dias (segunda=1 .. domingo=7) para ambos os profissionais.
        for (profId in listOf(PROF_RAFA_ID, PROF_LEO_ID)) {
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("wh-$profId-$day", profId, day, 9 * 60, 19 * 60))
            }
        }

        // Alguns horários já ocupados na terça 15/09/2026 por clientes de fundo.
        dao.saveClient(ClientEntity("seed-client-1", "Bruno Seed", ""))
        dao.saveClient(ClientEntity("seed-client-2", "Diego Seed", ""))
        val store = BookingStore(db, now = { BASE_NOW })
        assertTrue(
            store.reserve(
                AppointmentEntity(
                    id = "seed-rafa-1100",
                    clientId = "seed-client-1",
                    professionalId = PROF_RAFA_ID,
                    serviceId = SERVICE_CORTE_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 11, 0),
                    endsAtEpochMs = epoch(BASE_DATE, 11, 30),
                    status = "CONFIRMED",
                ),
            ),
        )
        assertTrue(
            store.reserve(
                AppointmentEntity(
                    id = "seed-rafa-1400",
                    clientId = "seed-client-2",
                    professionalId = PROF_RAFA_ID,
                    serviceId = SERVICE_CORTE_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 14, 0),
                    endsAtEpochMs = epoch(BASE_DATE, 14, 30),
                    status = "CONFIRMED",
                ),
            ),
        )
        assertTrue(
            store.reserve(
                AppointmentEntity(
                    id = "seed-leo-1030",
                    clientId = "seed-client-1",
                    professionalId = PROF_LEO_ID,
                    serviceId = SERVICE_CORTE_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 10, 30),
                    endsAtEpochMs = epoch(BASE_DATE, 11, 0),
                    status = "CONFIRMED",
                ),
            ),
        )
        assertTrue(
            store.reserve(
                AppointmentEntity(
                    id = "seed-leo-1500",
                    clientId = "seed-client-2",
                    professionalId = PROF_LEO_ID,
                    serviceId = SERVICE_BARBA_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 15, 0),
                    endsAtEpochMs = epoch(BASE_DATE, 15, 20),
                    status = "CONFIRMED",
                ),
            ),
        )
    }

    private suspend fun prepareKnownClientConversation(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
        journeyNumber: Int,
        clientId: String,
        clientName: String,
    ): ConversationDriver {
        val chatId = conversationId(styleIndex, journeyNumber)
        db.dao().saveClient(ClientEntity(clientId, clientName, "", source = null, nameConfirmed = true))
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, BASE_NOW)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
        return ConversationDriver(
            db = db,
            fake = fake,
            styleId = spec.id,
            journeyNumber = journeyNumber,
            chatId = chatId,
            displayLabel = clientName,
        )
    }

    /** Jornada 1: Pessoa nova ("oi" -> pede nome -> "Carlos Teste" -> menu principal). */
    private suspend fun runJourney1NewClient(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val driver = ConversationDriver(
            db = db,
            fake = fake,
            styleId = spec.id,
            journeyNumber = 1,
            chatId = conversationId(styleIndex, 1),
            displayLabel = "Contato Novo",
        )

        val askName = requireNotNull(driver.send("oi"))
        assertTrue("[${spec.id} J1] Deve pedir o nome: $askName", askName.contains("nome", ignoreCase = true))
        assertFalse("[${spec.id} J1] Não pode vazar apelido provisório: $askName", askName.contains("Contato Novo"))
        assertEquals("ASK_NAME", db.dao().conversation(driver.chatId)?.step)

        val bindingAfterHi = requireNotNull(ConversationBindings(db).get(driver.chatId))
        val clientId = requireNotNull(bindingAfterHi.clientId)
        assertFalse(requireNotNull(db.dao().client(clientId)).nameConfirmed)

        val welcomeMenu = requireNotNull(driver.send("Carlos Teste"))
        assertTrue("[${spec.id} J1] Deve cumprimentar com o nome confirmado: $welcomeMenu", welcomeMenu.contains("Carlos Teste"))
        assertTrue("[${spec.id} J1] Deve exibir menu principal: $welcomeMenu", welcomeMenu.contains("1️⃣ *Agendar horário*"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)
        assertEquals("MAIN", db.menus().get(driver.chatId)?.kind)

        val savedClient = requireNotNull(db.dao().client(clientId))
        assertTrue(savedClient.nameConfirmed)
        assertEquals("Carlos Teste", savedClient.name)

        return JourneyTranscript(
            number = 1,
            title = "Pessoa nova (primeiro contato e cadastro de nome)",
            contextNote = "Conversa sem cliente cadastrado previamente; apelido do WhatsApp: \"Contato Novo\".",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 2: Agendar completo (menu -> serviço -> profissional -> dia -> horário -> revisão -> confirmar). */
    private suspend fun runJourney2FullBooking(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val clientId = "client-j2"
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 2, clientId, "Lucas Mendes")

        val menu = requireNotNull(driver.send("oi"))
        assertTrue(menu.contains("1️⃣ *Agendar horário*"))

        val services = requireNotNull(driver.send("1"))
        assertTrue(services.contains("1️⃣ Barba"))
        assertTrue(services.contains("2️⃣ Corte"))

        // 2 = Corte (30 min, R$ 40)
        val professionals = requireNotNull(driver.send("2"))
        assertTrue(professionals.contains("1️⃣ Leo"))
        assertTrue(professionals.contains("2️⃣ Rafa"))
        assertTrue(professionals.contains("3️⃣ Qualquer disponível"))

        // 2 = Rafa
        val dates = requireNotNull(driver.send("2"))
        assertTrue(dates.contains("1️⃣ Hoje 15/09"))
        assertTrue(dates.contains("2️⃣ Amanhã 16/09"))

        // 1 = Hoje 15/09 (Rafa tem 11:00 e 14:00 ocupados => 1=10:30, 2=11:30, ...)
        val times = requireNotNull(driver.send("1"))
        assertTrue(times.contains("1️⃣ 10:30"))
        assertTrue(times.contains("2️⃣ 11:30"))
        assertFalse("Horário 11:00 já ocupado para Rafa não pode ser oferecido", times.contains("11:00"))

        // 2 = 11:30
        val review = requireNotNull(driver.send("2"))
        assertTrue(review.contains("*Serviço:* Corte"))
        assertTrue(review.contains("*Profissional:* Rafa"))
        assertTrue(review.contains("*Dia:* terça, 15/09/2026"))
        assertTrue(review.contains("*Hora:* 11:30"))
        assertTrue(review.contains("1️⃣ *Confirmar*"))

        // 1 = Confirmar
        val confirmed = requireNotNull(driver.send("1"))
        assertTrue(confirmed.contains("15/09/2026"))
        assertTrue(confirmed.contains("11:30"))
        assertTrue(confirmed.contains("Corte"))
        assertTrue(confirmed.contains("Rafa"))
        assertEquals("COMPLETE", db.dao().conversation(driver.chatId)?.step)

        val bookings = db.dao().appointments().first().filter { it.clientId == clientId }
        assertEquals("[${spec.id} J2] Deve existir exatamente 1 agendamento gravado", 1, bookings.size)
        val booked = bookings.single()
        assertEquals("CONFIRMED", booked.status)
        assertEquals(SERVICE_CORTE_ID, booked.serviceId)
        assertEquals(PROF_RAFA_ID, booked.professionalId)
        assertEquals(epoch(BASE_DATE, 11, 30), booked.startsAtEpochMs)
        assertEquals(epoch(BASE_DATE, 12, 0), booked.endsAtEpochMs)

        return JourneyTranscript(
            number = 2,
            title = "Agendar completo",
            contextNote = "Cliente escolhe Corte (30 min), profissional Rafa, Hoje 15/09, horário 11:30 (pulando 11:00 já ocupado) e confirma.",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 3: Muitos horários (>10 livres) -> "Ver mais" -> "Horários anteriores" -> escolher o horário da tela. */
    private suspend fun runJourney3Pagination(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val clientId = "client-j3"
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 3, clientId, "Felipe Rocha")

        requireNotNull(driver.send("oi"))
        requireNotNull(driver.send("1")) // Agendar
        requireNotNull(driver.send("2")) // Corte (30 min)
        requireNotNull(driver.send("1")) // Leo

        // 2 = Amanhã 16/09 (quarta, 09:00..19:00 => 20 horários livres => 3 páginas: 8 + 7 + 5)
        val page1 = requireNotNull(driver.send("2"))
        assertTrue("[${spec.id} J3] Página 1 deve oferecer Ver mais horários", page1.contains("9️⃣ ${MenuCopy.MORE_TIMES_LABEL}"))
        assertFalse("[${spec.id} J3] Página 1 não deve oferecer Horários anteriores", page1.contains(MenuCopy.PREVIOUS_TIMES_LABEL))

        // 9 = Ver mais horários -> Página 2 (13:00..16:00 + 8 Ver mais + 9 Horários anteriores + 10 Voltar)
        val page2 = requireNotNull(driver.send("9"))
        assertTrue(page2.contains("1️⃣ 13:00"))
        assertTrue(page2.contains("8️⃣ ${MenuCopy.MORE_TIMES_LABEL}"))
        assertTrue(page2.contains("9️⃣ ${MenuCopy.PREVIOUS_TIMES_LABEL}"))

        // 8 = Ver mais horários -> Página 3 (16:30..18:30 + 6 Horários anteriores)
        val page3 = requireNotNull(driver.send("8"))
        assertTrue(page3.contains("1️⃣ 16:30"))
        assertTrue(page3.contains("6️⃣ ${MenuCopy.PREVIOUS_TIMES_LABEL}"))
        assertFalse(page3.contains(MenuCopy.MORE_TIMES_LABEL))

        // 6 = Horários anteriores -> volta para a Página 2
        val backToPage2 = requireNotNull(driver.send("6"))
        assertEquals("[${spec.id} J3] Horários anteriores deve restaurar exatamente a página 2", page2, backToPage2)

        val displayedOptions = extractNumberedOptions(backToPage2).associate { it.number to it.label }
        val chosenOptionNumber = 4
        val displayedTime = requireNotNull(displayedOptions[chosenOptionNumber]) {
            "[${spec.id} J3] Opção $chosenOptionNumber não encontrada na tela após Horários anteriores:\n$backToPage2"
        }
        assertEquals("14:30", displayedTime)

        // Escolhe a opção 4 da página exibida (14:30) e confirma.
        val review = requireNotNull(driver.send(chosenOptionNumber.toString()))
        assertTrue(
            "[${spec.id} J3] Revisão deve conter exatamente o horário '$displayedTime' exibido na tela:\n$review",
            review.contains("*Hora:* $displayedTime"),
        )
        assertTrue(review.contains("*Dia:* quarta, 16/09/2026"))
        assertTrue(review.contains("*Profissional:* Leo"))

        val confirmed = requireNotNull(driver.send("1"))
        assertTrue(confirmed.contains(displayedTime))
        assertEquals("COMPLETE", db.dao().conversation(driver.chatId)?.step)

        val booked = db.dao().appointments().first().single { it.clientId == clientId }
        assertEquals("CONFIRMED", booked.status)
        assertEquals(SERVICE_CORTE_ID, booked.serviceId)
        assertEquals(PROF_LEO_ID, booked.professionalId)
        assertEquals(epoch(NEXT_DATE, 14, 30), booked.startsAtEpochMs)
        assertEquals(epoch(NEXT_DATE, 15, 0), booked.endsAtEpochMs)

        return JourneyTranscript(
            number = 3,
            title = "Muitos horários (paginação: Ver mais e Horários anteriores)",
            contextNote = "Corte com Leo em Amanhã 16/09 (20 horários livres em 3 páginas): avança pág. 1 -> 2 -> 3, volta para pág. 2 com \"Horários anteriores\" e agenda a opção 4 (14:30).",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 4: Entrada inválida ("abc" e "99" no menu de serviço -> erro + lista de novo). */
    private suspend fun runJourney4InvalidServiceInput(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 4, "client-j4", "André Lima")

        requireNotNull(driver.send("oi"))
        val serviceMenu = requireNotNull(driver.send("1"))
        assertTrue(serviceMenu.contains("1️⃣ Barba"))
        assertTrue(serviceMenu.contains("2️⃣ Corte"))

        val expectedInvalidIntro = ConversationStyles.body("invalid", spec.id, spec.emojis, spec.formal, spec.concise)

        val afterAbc = requireNotNull(driver.send("abc"))
        // Texto na lista é procura: diz que não achou, em vez do erro geral.
        assertTrue("[${spec.id} J4] Deve dizer que não achou:\n$afterAbc", afterAbc.startsWith("Não encontrei esse serviço."))
        assertTrue(afterAbc.contains("1️⃣ Barba"))
        assertTrue(afterAbc.contains("2️⃣ Corte"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)

        val after99 = requireNotNull(driver.send("99"))
        assertTrue("[${spec.id} J4] Deve usar introdução de erro do estilo:\n$after99", after99.contains(expectedInvalidIntro))
        assertTrue(after99.contains("1️⃣ Barba"))
        assertTrue(after99.contains("2️⃣ Corte"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)

        val binding = requireNotNull(ConversationBindings(db).get(driver.chatId))
        assertFalse("[${spec.id} J4] Duas entradas inválidas não podem pausar a conversa", binding.paused)
        assertEquals(2, binding.invalidStreak)

        return JourneyTranscript(
            number = 4,
            title = "Entrada inválida no menu de serviço",
            contextNote = "No menu de serviços, cliente responde \"abc\" e depois \"99\"; robô repete erro estilizado e lista numerada.",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 5: "menu" e "0" no meio do fluxo voltam ao menu principal. */
    private suspend fun runJourney5MenuAndZeroReset(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 5, "client-j5", "Thiago Alves")

        requireNotNull(driver.send("oi"))
        requireNotNull(driver.send("1")) // Serviços
        requireNotNull(driver.send("1")) // Barba -> Profissionais
        assertEquals("PROFESSIONAL", db.dao().conversation(driver.chatId)?.step)

        val backByMenu = requireNotNull(driver.send("menu"))
        assertTrue("[${spec.id} J5] 'menu' deve voltar ao menu principal:\n$backByMenu", backByMenu.contains("1️⃣ *Agendar horário*"))
        assertTrue(backByMenu.contains("3️⃣ *Falar com atendente*"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)
        assertNull(db.dao().conversation(driver.chatId)?.service)
        assertEquals("MAIN", db.menus().get(driver.chatId)?.kind)

        requireNotNull(driver.send("1")) // Serviços
        val professionals = requireNotNull(driver.send("2")) // Corte -> Profissionais
        assertTrue(professionals.contains("0️⃣ Menu principal"))
        assertEquals("PROFESSIONAL", db.dao().conversation(driver.chatId)?.step)

        val backByZero = requireNotNull(driver.send("0"))
        assertTrue("[${spec.id} J5] '0' deve voltar ao menu principal:\n$backByZero", backByZero.contains("1️⃣ *Agendar horário*"))
        assertTrue(backByZero.contains("3️⃣ *Falar com atendente*"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)
        assertNull(db.dao().conversation(driver.chatId)?.service)
        assertEquals("MAIN", db.menus().get(driver.chatId)?.kind)

        return JourneyTranscript(
            number = 5,
            title = "Voltar ao menu principal com \"menu\" e \"0\"",
            contextNote = "No meio do agendamento (etapa de profissional), testa o retorno ao menu principal primeiro com \"menu\" e depois com \"0\".",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 6: Cliente que já tem horário consulta e cancela pelo menu. */
    private suspend fun runJourney6ViewAndCancelBooking(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val clientId = "client-j6"
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 6, clientId, "Marcos Dias")
        val bookingId = "bk-j6-${spec.id.lowercase(Locale.ROOT)}"
        assertTrue(
            BookingStore(db, now = { BASE_NOW }).reserve(
                AppointmentEntity(
                    id = bookingId,
                    clientId = clientId,
                    professionalId = PROF_RAFA_ID,
                    serviceId = SERVICE_CORTE_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 16, 0),
                    endsAtEpochMs = epoch(BASE_DATE, 16, 30),
                    status = "CONFIRMED",
                ),
            ),
        )

        requireNotNull(driver.send("oi"))

        // 2 = Consultar ou alterar agendamento
        val listing = requireNotNull(driver.send("2"))
        assertTrue(listing.contains("1️⃣ Corte com Rafa, terça, 15/09/2026 às 16:00"))

        // 1 = Seleciona o agendamento
        val actions = requireNotNull(driver.send("1"))
        assertTrue(actions.contains("1️⃣ *Reagendar*"))
        assertTrue(actions.contains("2️⃣ *Cancelar*"))

        // 2 = Cancelar -> pede confirmação
        val confirmPrompt = requireNotNull(driver.send("2"))
        assertTrue(confirmPrompt.contains("1️⃣ *Confirmar cancelamento*"))
        assertTrue(confirmPrompt.contains("2️⃣ *Voltar ao menu*"))
        assertEquals("CONFIRMED", db.dao().appointment(bookingId)?.status)

        // 1 = Confirmar cancelamento
        val cancelled = requireNotNull(driver.send("1"))
        assertTrue(cancelled.contains("cancelado", ignoreCase = true))
        assertEquals("COMPLETE", db.dao().conversation(driver.chatId)?.step)
        assertEquals("CANCELLED", db.dao().appointment(bookingId)?.status)

        return JourneyTranscript(
            number = 6,
            title = "Consultar e cancelar horário já marcado",
            contextNote = "Agendamento pré-existente: Corte com Rafa em 15/09/2026 às 16:00.",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 7: Cliente que já tem horário remarca pelo menu. */
    private suspend fun runJourney7RescheduleBooking(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val clientId = "client-j7"
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 7, clientId, "Daniel Costa")
        val bookingId = "bk-j7-${spec.id.lowercase(Locale.ROOT)}"
        assertTrue(
            BookingStore(db, now = { BASE_NOW }).reserve(
                AppointmentEntity(
                    id = bookingId,
                    clientId = clientId,
                    professionalId = PROF_RAFA_ID,
                    serviceId = SERVICE_BARBA_ID,
                    startsAtEpochMs = epoch(BASE_DATE, 17, 0),
                    endsAtEpochMs = epoch(BASE_DATE, 17, 20),
                    status = "CONFIRMED",
                ),
            ),
        )

        requireNotNull(driver.send("oi"))

        // 2 = Consultar ou alterar agendamento
        val listing = requireNotNull(driver.send("2"))
        assertTrue(listing.contains("1️⃣ Barba com Rafa, terça, 15/09/2026 às 17:00"))

        // 1 = Seleciona o agendamento
        val actions = requireNotNull(driver.send("1"))
        assertTrue(actions.contains("1️⃣ *Reagendar*"))

        // 1 = Reagendar -> menu de dias
        val dates = requireNotNull(driver.send("1"))
        assertTrue(dates.contains("1️⃣ Hoje 15/09"))
        assertTrue(dates.contains("2️⃣ Amanhã 16/09"))

        // 2 = Amanhã 16/09 -> menu de horários (Barba 20 min com Rafa: 1=09:00, 2=09:20, ...)
        val times = requireNotNull(driver.send("2"))
        assertTrue(times.contains("1️⃣ 09:00"))

        // 1 = 09:00 -> revisão do novo horário
        val review = requireNotNull(driver.send("1"))
        assertTrue(review.contains("*Novo horário:*"))
        assertTrue(review.contains("*Serviço:* Barba"))
        assertTrue(review.contains("*Profissional:* Rafa"))
        assertTrue(review.contains("*Dia:* quarta, 16/09/2026"))
        assertTrue(review.contains("*Hora:* 09:00"))

        // 1 = Confirmar
        val rescheduled = requireNotNull(driver.send("1"))
        assertTrue(rescheduled.contains("16/09/2026"))
        assertTrue(rescheduled.contains("09:00"))
        assertEquals("COMPLETE", db.dao().conversation(driver.chatId)?.step)

        val updated = requireNotNull(db.dao().appointment(bookingId))
        assertEquals("CONFIRMED", updated.status)
        assertEquals(epoch(NEXT_DATE, 9, 0), updated.startsAtEpochMs)
        assertEquals(epoch(NEXT_DATE, 9, 20), updated.endsAtEpochMs)

        return JourneyTranscript(
            number = 7,
            title = "Remarcar horário existente",
            contextNote = "Agendamento pré-existente: Barba com Rafa em 15/09/2026 às 17:00 -> remarcado para Amanhã 16/09/2026 às 09:00.",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 8: Pedir atendente ("atendente") -> conversa passa para humano e robô para de responder. */
    private suspend fun runJourney8HumanHandoff(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 8, "client-j8", "Gustavo Neri")

        val menu = requireNotNull(driver.send("oi"))
        assertTrue(menu.contains("3️⃣ *Falar com atendente*"))

        // Pede atendente: a conversa vai a HUMAN e o robô avisa UMA vez que o barbeiro foi chamado (texto aprovado pelo dono).
        val handoff = requireNotNull(driver.send("atendente"))
        assertTrue(handoff.startsWith("Certo! Já avisei a equipe do salão."))
        assertEquals("HUMAN", db.dao().conversation(driver.chatId)?.step)
        assertTrue(db.dao().pendingOutboxForConversation(driver.chatId).isEmpty())

        // Mensagens seguintes, dentro de 10 min do aviso, não recebem resposta automática.
        assertNull(driver.send("oi", expectReply = false))
        assertEquals("HUMAN", db.dao().conversation(driver.chatId)?.step)

        assertNull(driver.send("menu", expectReply = false))
        assertEquals("HUMAN", db.dao().conversation(driver.chatId)?.step)

        return JourneyTranscript(
            number = 8,
            title = "Pedir atendente (transferência para humano)",
            contextNote = "Após o cliente digitar \"atendente\", o robô avisa que chamou o barbeiro, entra em modo HUMAN e fica calado (lembra no máximo a cada 10 min) inclusive para \"oi\" e \"menu\".",
            exchanges = driver.exchanges.toList(),
        )
    }

    /** Jornada 9: Cliente volta depois do tempo de espera (timeout de 30 min) -> conversa recomeça. */
    private suspend fun runJourney9TimeoutRestart(
        db: AppDatabase,
        fake: FakeMessagingAdapter,
        styleIndex: Int,
        spec: StyleSpec,
    ): JourneyTranscript {
        val driver = prepareKnownClientConversation(db, fake, styleIndex, spec, 9, "client-j9", "Rafael Souza")

        requireNotNull(driver.send("oi"))
        requireNotNull(driver.send("1")) // Serviços
        requireNotNull(driver.send("2")) // Corte -> Profissionais
        assertEquals("PROFESSIONAL", db.dao().conversation(driver.chatId)?.step)
        assertEquals(SERVICE_CORTE_ID, db.dao().conversation(driver.chatId)?.service)

        driver.advanceClock(31 * 60_000L, "Passam-se 31 minutos (timeout configurado: 30 min).")

        // Ao tentar enviar "1" depois do timeout, a conversa expira, limpa escolhas e reabre o menu principal.
        val restarted = requireNotNull(driver.send("1"))
        val expectedExpiredIntro = MessageTemplates.render(
            key = "expired",
            overrideBody = null,
            values = mapOf("name" to "Rafael", "client" to "Rafael Souza"),
            styleBody = ConversationStyles.body("expired", spec.id, spec.emojis, spec.formal, spec.concise, withClientName = true),
        )
        assertTrue(
            "[${spec.id} J9] Deve usar texto de conversa expirada do estilo:\n$restarted",
            restarted.contains(expectedExpiredIntro),
        )
        assertTrue(restarted.contains("1️⃣ *Agendar horário*"))
        assertEquals("SERVICE", db.dao().conversation(driver.chatId)?.step)
        assertNull(db.dao().conversation(driver.chatId)?.service)
        assertEquals("MAIN", db.menus().get(driver.chatId)?.kind)

        // Um novo "1" confirma que o menu principal está ativo e abre a lista de serviços do zero.
        val freshServices = requireNotNull(driver.send("1"))
        assertTrue(freshServices.contains("1️⃣ Barba"))
        assertTrue(freshServices.contains("2️⃣ Corte"))
        assertEquals("SERVICES", db.menus().get(driver.chatId)?.kind)

        return JourneyTranscript(
            number = 9,
            title = "Retorno após tempo de espera (timeout)",
            contextNote = "Cliente para na escolha do profissional, volta 31 minutos depois e a conversa recomeça no menu principal.",
            exchanges = driver.exchanges.toList(),
        )
    }

    private fun assertValidRobotReply(styleId: String, journey: Int, turn: Int, reply: String) {
        val tag = "[$styleId J$journey T$turn]"
        assertTrue("$tag Resposta não pode ser vazia", reply.isNotBlank())
        assertFalse("$tag Resposta contém 'null':\n$reply", reply.contains("null", ignoreCase = true))
        assertFalse("$tag Resposta contém '{':\n$reply", reply.contains("{"))
        assertFalse("$tag Resposta contém '}':\n$reply", reply.contains("}"))
        assertFalse("$tag Resposta contém '\${':\n$reply", reply.contains("\${"))
        assertFalse("$tag Resposta contém símbolo interno de tag:\n$reply", reply.any { it in '\uE000'..'\uF8FF' })

        for ((templateKey, regex) in TEMPLATE_KEY_REGEXES) {
            assertFalse("$tag Resposta vazou chave de template crua '$templateKey':\n$reply", regex.containsMatchIn(reply))
        }

        if (!ConversationStyles.usesDecorativeEmojis(styleId)) {
            val withoutKeycaps = KEYCAP_OPTIONS.fold(reply) { acc, (_, prefix) -> acc.replace(prefix, "") }
            assertFalse(
                "$tag Estilo $styleId não pode vazar emoji decorativo:\n$reply",
                DECORATIVE_EMOJI_REGEX.containsMatchIn(withoutKeycaps),
            )
        }

        // Nunca cai para numeração "*11.*" ou qualquer "*N.*" nem usa numeração ASCII / >= 11 em opções.
        assertFalse("$tag Resposta gerou numeração fora dos emojis (*N.*):\n$reply", FALLBACK_NUMBER_REGEX.containsMatchIn(reply))
        for (rawLine in reply.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            assertFalse("$tag Linha usou keycap composto (>= 11):\n$line\n---\n$reply", MULTI_KEYCAP_LINE_REGEX.containsMatchIn(line))
            assertFalse("$tag Linha usou opção numérica >= 11:\n$line\n---\n$reply", ASCII_ELEVEN_PLUS_OPTION_REGEX.containsMatchIn(line))
            assertFalse("$tag Linha usou opção numérica ASCII em vez de emoji keycap:\n$line\n---\n$reply", ASCII_ZERO_TO_TEN_OPTION_REGEX.containsMatchIn(line))
        }

        val options = extractNumberedOptions(reply)
        if (options.isNotEmpty()) {
            assertTrue("$tag Todas as opções devem ficar entre 0 e 10:\n$reply", options.all { it.number in 0..10 })
            assertEquals("$tag Opções duplicadas na mesma mensagem:\n$reply", options.size, options.map { it.number }.distinct().size)
            val positives = options.filter { it.number > 0 }.map { it.number }
            assertTrue("$tag Quantidade de opções positivas não pode passar de 10:\n$reply", positives.size <= 10)
            assertEquals("$tag Opções positivas devem ser sequenciais 1..N:\n$reply", (1..positives.size).toList(), positives)
            if (options.any { it.number == 0 }) {
                assertEquals("$tag Opção 0 deve aparecer por último:\n$reply", 0, options.last().number)
            }
        }
    }

    private fun renderStyleTranscript(run: StyleRun): String = buildString {
        appendLine("# Conversas do Robô — ${run.spec.title} (`${run.spec.id}`)")
        appendLine()
        appendLine("- **Data fixa:** Terça-feira, 15/09/2026 às 10:07 (`America/Sao_Paulo`)")
        appendLine("- **Serviços:** Barba (20 min, R$ 30,00) · Corte (30 min, R$ 40,00)")
        appendLine("- **Profissionais:** Leo · Rafa (expediente 09:00–19:00 todos os dias)")
        appendLine("- **Horários pré-ocupados (15/09):** Rafa 11:00 e 14:00 · Leo 10:30 e 15:00")
        appendLine("- **Total de mensagens enviadas pelo robô:** ${run.journeys.sumOf(JourneyTranscript::robotMessageCount)}")
        appendLine()

        for (journey in run.journeys) {
            appendLine("---")
            appendLine()
            appendLine("## Jornada ${journey.number} — ${journey.title}")
            appendLine()
            appendLine("_${journey.contextNote}_")
            appendLine()
            for (exchange in journey.exchanges) {
                if (exchange.noteBefore != null) {
                    appendLine("> ⏱️ ${exchange.noteBefore}")
                    appendLine()
                }
                appendLine("**Cliente:** ${exchange.clientText}")
                appendLine()
                if (exchange.robotReply != null) {
                    appendLine("**Robô:**")
                    appendLine(exchange.robotReply)
                } else {
                    appendLine("**Robô:** _(sem resposta — conversa em atendimento humano)_")
                }
                appendLine()
            }
        }
    }

    private fun renderSummary(runs: List<StyleRun>): String = buildString {
        appendLine("# Resumo — Conversas por Estilo (T41)")
        appendLine()
        appendLine("Quantidade de mensagens enviadas pelo robô em cada jornada, por estilo:")
        appendLine()
        append("| Jornada |")
        for (run in runs) {
            append(" ${run.spec.id} (${run.spec.title}) |")
        }
        appendLine()
        append("|---|")
        repeat(runs.size) { append("---:|") }
        appendLine()

        val firstJourneys = runs.first().journeys
        for (index in firstJourneys.indices) {
            val j = firstJourneys[index]
            append("| ${j.number}. ${j.title} |")
            for (run in runs) {
                append(" ${run.journeys[index].robotMessageCount} |")
            }
            appendLine()
        }

        append("| **Total** |")
        for (run in runs) {
            append(" **${run.journeys.sumOf(JourneyTranscript::robotMessageCount)}** |")
        }
        appendLine()
        appendLine()
        appendLine("## Transcrições geradas")
        appendLine()
        for (run in runs) {
            appendLine("- [`${run.spec.id}.md`](./${run.spec.id}.md) — ${run.spec.title} (${run.journeys.sumOf(JourneyTranscript::robotMessageCount)} mensagens do robô)")
        }
    }

    private fun resolveOutputDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val moduleDir = when {
            cwd.name == "android-app" && File(cwd, "build.gradle.kts").isFile -> cwd
            File(cwd, "android-app/build.gradle.kts").isFile -> File(cwd, "android-app")
            else -> cwd
        }
        return File(moduleDir, "build/conversas-estilos").apply { mkdirs() }
    }

    private fun conversationId(styleIndex: Int, journeyNumber: Int): String {
        val prefix = "%02x%02x".format(Locale.ROOT, styleIndex, journeyNumber)
        return "wa:" + prefix.padEnd(64, '0')
    }

    private fun epoch(date: LocalDate, hour: Int, minute: Int): Long =
        date.atTime(LocalTime.of(hour, minute)).atZone(BUSINESS_ZONE).toInstant().toEpochMilli()

    companion object {
        private val BUSINESS_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")
        private val BASE_DATE: LocalDate = LocalDate.of(2026, 9, 15) // Terça-feira
        private val NEXT_DATE: LocalDate = BASE_DATE.plusDays(1)      // Quarta-feira
        private val BASE_NOW: Long = BASE_DATE.atTime(10, 7).atZone(BUSINESS_ZONE).toInstant().toEpochMilli()

        private const val SERVICE_CORTE_ID = "svc-corte"
        private const val SERVICE_BARBA_ID = "svc-barba"
        private const val PROF_RAFA_ID = "prof-rafa"
        private const val PROF_LEO_ID = "prof-leo"

        private val STYLES: List<StyleSpec> = listOf(
            StyleSpec(ConversationStyles.PADRAO, "Padrão", emojis = true, formal = false, concise = false),
            StyleSpec(ConversationStyles.FORMAL, "Formal", emojis = false, formal = true, concise = false),
            StyleSpec(ConversationStyles.DESCONTRAIDO, "Descontraído", emojis = true, formal = false, concise = false),
            StyleSpec(ConversationStyles.ENXUTO, "Curto e direto", emojis = false, formal = false, concise = true),
        )

        private val KEYCAP_OPTIONS: List<Pair<Int, String>> = (0..10).map { it to MenuCopy.numberPrefix(it) }
        private val TEMPLATE_KEY_REGEXES: List<Pair<String, Regex>> = MessageTemplates.definitions.map { def ->
            def.key to Regex("(?<![A-Za-z0-9_])${Regex.escape(def.key)}(?![A-Za-z0-9_])")
        }
        private val FALLBACK_NUMBER_REGEX = Regex("\\*\\d+\\.\\*")
        private val MULTI_KEYCAP_LINE_REGEX = Regex("^(?:[0-9]\uFE0F?\u20E3|🔟){2,}")
        private val ASCII_ELEVEN_PLUS_OPTION_REGEX = Regex("^\\*?(?:1[1-9]|[2-9]\\d)(?:\\.|\\)|\\s*[-—])\\s+\\S")
        private val ASCII_ZERO_TO_TEN_OPTION_REGEX = Regex("^\\*?(?:[0-9]|10)(?:\\.|\\)|\\s*[-—])\\s+\\S")
        private val DECORATIVE_EMOJI_REGEX = Regex("[\\x{1F000}-\\x{1FAFF}\\x{1F1E6}-\\x{1F1FF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2300}-\\x{23FF}\\x{2139}\\x{FE00}-\\x{FE0F}\\x{200D}]")

        private fun extractNumberedOptions(reply: String): List<RenderedOption> {
            val options = mutableListOf<RenderedOption>()
            for (rawLine in reply.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val matched = KEYCAP_OPTIONS.firstOrNull { (_, prefix) -> line.startsWith("$prefix ") }
                if (matched != null) {
                    options += RenderedOption(
                        number = matched.first,
                        label = line.removePrefix("${matched.second} ").trim(),
                    )
                }
            }
            return options
        }
    }
}
