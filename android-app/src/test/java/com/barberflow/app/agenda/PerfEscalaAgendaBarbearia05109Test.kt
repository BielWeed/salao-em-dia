package com.barberflow.app.agenda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.barbearia.EMPTY_WORKING_HOURS_SUMMARY
import com.barberflow.app.barbearia.IndexedClientSearch
import com.barberflow.app.barbearia.buildWorkingHoursSummaries
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.formatWorkingHoursSummary
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.ui.ClientesTelaHarness
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.Destination
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Paridade e anti-staleness das otimizações de escala do Lote 5 da `0.5.109`
 * (`IndexedClientSearch`, `NovoAgendamentoScreen`, `RemarcarSheet`/`TrocarClienteStep`,
 * `buildWorkingHoursSummaries` e `BarbeariaScreen`).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class PerfEscalaAgendaBarbearia05109Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val profBruno = ProfessionalEntity("p2", "Bruno", active = true)
    private val carla = ProfessionalEntity("p3", "Carla", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val barba = ServiceEntity("s2", "Barba", 20, 2_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")

    @Before
    fun preparaRelogioAgenda() {
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogioAgenda() {
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun appDataVazio() = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun setSearchQuery(value: String) {
        val field = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription)
                    .orEmpty()
                    .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts()}")
        check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "o campo de busca recusou '$value'"
        }
        settle()
    }

    private fun hours(
        id: String,
        professionalId: String,
        dayOfWeek: Int,
        startHour: Int,
        endHour: Int,
    ) = WorkingHoursEntity(
        id = id,
        professionalId = professionalId,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60,
        endMinute = endHour * 60,
    )

    @Test
    fun `IndexedClientSearch mantém paridade exata com filterClients em bordas e escala`() {
        val emptyIndex = IndexedClientSearch.from(emptyList())
        assertTrue(emptyIndex.filter("ana").isEmpty())
        assertTrue(emptyIndex.filter("").isEmpty())

        val sampleClients = listOf(
            ClientEntity("c1", "Álvaro Costa", "(34) 99123-4567"),
            ClientEntity("c2", "João   Silva", "+55 34 99811-2020"),
            ClientEntity("c3", "Maria DDD 55", "(55) 99633-1290"),
            ClientEntity("c4", "Marcos Fixo", "021 34 3212-4567,12"),
            ClientEntity("c5", "Pedro PT", "+351 912 345 678"),
            ClientEntity("c6", "Lucas Sem 9", "3488123456"),
            ClientEntity("c7", "Carlos Tronco", "034 97654-3210;99"),
            ClientEntity("c8", "Legado +55", "+55 99111-2222"),
            ClientEntity("c9", "Ana Ramal", "(11) 3333-4444*12"),
            ClientEntity("c10", "Sem Telefone", ""),
        )
        val index = IndexedClientSearch.from(sampleClients)

        val emptyQueries = listOf("", "   ", "\u00A0\u2000\u3000", "\u200B\uFEFF\u202A")
        for (query in emptyQueries) {
            assertSame("query vazia/invisível deve devolver a lista original: '$query'", sampleClients, index.filter(query))
            assertEquals(filterClients(sampleClients, query), index.filter(query))
        }

        val queries = listOf(
            "alvaro",
            "ÁLVARO",
            "joao\u00A0silva",
            "maria",
            "991234567",
            "91234567",
            "+55 34 9811-2020",
            "0055 34 99811-2020",
            "55996331290",
            "034 3212-4567",
            "00351 912 345 678",
            "34 98812-3456",
            "976543210",
            "+55 99111",
            "33334444",
            "ddd 55",
            "inexistente",
        )
        for (query in queries) {
            val expected = filterClients(sampleClients, query)
            val actual = index.filter(query)
            assertEquals("divergência para query='$query'", expected, actual)
        }

        // Recriar o índice com nome/telefone alterados no mesmo id deve refletir na hora.
        val updatedClients = sampleClients.map { client ->
            if (client.id == "c1") client.copy(name = "Beatriz Souza", phone = "(34) 99555-0000") else client
        }
        val updatedIndex = IndexedClientSearch.from(updatedClients)
        assertTrue(updatedIndex.filter("alvaro").isEmpty())
        assertTrue(updatedIndex.filter("991234567").isEmpty())
        assertEquals(listOf("c1"), updatedIndex.filter("beatriz").map { it.id })
        assertEquals(listOf("c1"), updatedIndex.filter("995550000").map { it.id })

        // Escala com 500 clientes e múltiplas buscas.
        val largeCatalog = (1..500).map { i ->
            val num = i.toString().padStart(3, '0')
            ClientEntity("l-$num", if (i % 5 == 0) "Cliente Épico $num" else "Pessoa $num", "(34) 99100-${(1000 + i)}")
        }
        val largeIndex = IndexedClientSearch.from(largeCatalog)
        for (query in listOf("epico", "épic", "991001250", "034 9100-1499", "pessoa 42", "zz-nada")) {
            assertEquals("escala divergente para '$query'", filterClients(largeCatalog, query), largeIndex.filter(query))
        }
    }

    @Test
    fun `buildWorkingHoursSummaries mantém paridade exata com formatWorkingHoursSummary`() {
        assertEquals("Sem expediente configurado", EMPTY_WORKING_HOURS_SUMMARY)
        assertTrue(buildWorkingHoursSummaries(emptyList()).isEmpty())

        val workingHours = listOf(
            // pro-1: turno simples em dias fora de ordem
            hours("p1-4", "pro-1", 4, 9, 18),
            hours("p1-2", "pro-1", 2, 9, 18),
            hours("p1-5", "pro-1", 5, 9, 18),
            hours("p1-3", "pro-1", 3, 9, 18),
            // pro-2: faixas contíguas e sobrepostas que fundem + almoço
            hours("p2-1b", "pro-2", 1, 12, 18),
            hours("p2-1a", "pro-2", 1, 9, 12),
            hours("p2-2a", "pro-2", 2, 9, 13),
            hours("p2-2b", "pro-2", 2, 11, 15),
            hours("p2-2c", "pro-2", 2, 16, 19),
            // pro-3: dois padrões
            hours("p3-2", "pro-3", 2, 9, 19),
            hours("p3-3", "pro-3", 3, 9, 19),
            hours("p3-6", "pro-3", 6, 9, 16),
            // pro-4: horários variados
            hours("p4-1", "pro-4", 1, 8, 17),
            hours("p4-2", "pro-4", 2, 9, 18),
            hours("p4-3", "pro-4", 3, 10, 19),
            // pro-5: fim do dia 24h
            hours("p5-5", "pro-5", 5, 18, 24),
        )

        val summaries = buildWorkingHoursSummaries(workingHours)
        assertEquals(setOf("pro-1", "pro-2", "pro-3", "pro-4", "pro-5"), summaries.keys)

        for (proId in listOf("pro-1", "pro-2", "pro-3", "pro-4", "pro-5", "pro-sem-expediente")) {
            val expected = formatWorkingHoursSummary(proId, workingHours)
            val actual = summaries[proId] ?: EMPTY_WORKING_HOURS_SUMMARY
            assertEquals("resumo divergente para $proId", expected, actual)
        }
        assertEquals(EMPTY_WORKING_HOURS_SUMMARY, summaries["pro-sem-expediente"] ?: EMPTY_WORKING_HOURS_SUMMARY)
        assertEquals("Ter a sex · 9h às 18h", summaries["pro-1"])
        assertEquals("Sex · 18h às 24h", summaries["pro-5"])
        assertEquals("Horários variados", summaries["pro-4"])
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen usa IndexedClientSearch sem staleness detecta provisorio e memoiza performs`() {
        val provisorio = ClientEntity(
            id = "c-prov",
            name = "Visitante Zap",
            phone = "34997778888",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val alvaro = ClientEntity("c-alvaro", "Álvaro Costa", "34991234567")
        val regular = (2..10).map { i ->
            ClientEntity("c-$i", "Cliente ${i.toString().padStart(2, '0')}", "349910000${i.toString().padStart(2, '0')}")
        }
        val bindingProvisorio = MessagingBindingEntity(
            conversationId = "chat-prov",
            displayLabel = "Visitante Zap",
            clientId = provisorio.id,
            paused = false,
            lastSeenAt = agora,
        )
        var state by mutableStateOf(
            appDataVazio().copy(
                clients = regular + alvaro + provisorio,
                messagingBindings = listOf(bindingProvisorio),
                services = listOf(corte, barba),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                workingHours = listOf(hours("wh-1", ana.id, 7, 9, 11)),
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostTela(),
                args = Destination.NovoAgendamento(
                    date = "2026-12-20",
                    time = "10:00",
                    professionalId = ana.id,
                ),
                onBack = {},
            )
        }

        esperar("aguarda seleção automática de Ana e Corte") {
            texts().contains("Horários livres de Ana")
        }

        // Busca indexada ignora acento/maiúscula e esconde provisório com conversa.
        setSearchQuery("visitante")
        naoMostra("Visitante Zap")
        mostra("Nenhum cliente encontrado para \"visitante\".")

        setSearchQuery("alvaro")
        mostra("Álvaro Costa")

        // Anti-staleness do IndexedClientSearch ao renomear e trocar telefone mantendo o mesmo id.
        state = state.copy(
            clients = regular + alvaro.copy(name = "Renato Dias", phone = "34995551111") + provisorio,
        )
        settle()
        naoMostra("Álvaro Costa", "Renato Dias")
        mostra("Nenhum cliente encontrado para \"alvaro\".")

        setSearchQuery("995551111")
        mostra("Renato Dias")

        // Checagem de telefone duplicado lê data.clients inteiro (enxergando provisórios) sem staleness.
        clicar("Cadastrar novo cliente")
        mostra("Novo cliente")
        digitar("Nome do cliente", "Outro Cliente")
        digitar("Telefone", "+55 34 9777-8888")
        clicar("Salvar cliente")
        mostra("Já existe um cliente com esse telefone: Visitante Zap.")

        state = state.copy(
            clients = regular + alvaro.copy(name = "Renato Dias", phone = "34995551111") + provisorio.copy(name = "Visitante Atualizado"),
        )
        settle()
        mostra("Já existe um cliente com esse telefone: Visitante Atualizado.")
        naoMostra("Já existe um cliente com esse telefone: Visitante Zap.")
        clicar("Cancelar")

        // Seleciona cliente e horário para validar selectedProfessionalPerformsService.
        clicar("Renato Dias")
        clicar("10:00")
        assertFalse(desligado("Confirmar agendamento"))

        // Remove vínculo em data.professionalServices: canSave deve desabilitar sem staleness.
        state = state.copy(professionalServices = emptyList())
        settle()
        assertTrue(desligado("Confirmar agendamento"))
        mostra("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")

        // Restaura vínculo e confirma que volta a habilitar ao escolher serviço e horário.
        state = state.copy(professionalServices = listOf(vinculoAnaCorte))
        settle()
        clicar("Corte · 30 min · R$ 35")
        clicar("10:00")
        assertFalse(desligado("Confirmar agendamento"))
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet e TrocarClienteStep preservam ordem usam indice sem staleness e sobrevivem rotacao`() {
        val andre = ClientEntity("c-andre", "André Souza", "34998112020")
        val alvaro = ClientEntity("c-alvaro", "Álvaro Costa", "34991234567")
        val brunoCliente = ClientEntity("c-bruno", "bruno", "34992223333")
        val provisorio = ClientEntity(
            id = "c-prov",
            name = "Visitante Zap",
            phone = "34997778888",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val extras = listOf(
            ClientEntity("c-04", "Carlos", "34990000004"),
            ClientEntity("c-05", "Diana", "34990000005"),
            ClientEntity("c-06", "Eduardo", "34990000006"),
            ClientEntity("c-07", "Fernanda", "34990000007"),
            ClientEntity("c-08", "Gabriela", "34990000008"),
            ClientEntity("c-09", "Henrique", "34990000009"),
            ClientEntity("c-10", "Zélia", "34990000010"),
        )
        val bindingProvisorio = MessagingBindingEntity(
            conversationId = "chat-prov",
            displayLabel = "Visitante Zap",
            clientId = provisorio.id,
            paused = false,
            lastSeenAt = agora,
        )
        val agendamento = AppointmentEntity(
            id = "a1",
            clientId = andre.id,
            professionalId = ana.id,
            serviceId = corte.id,
            startsAtEpochMs = at("10:00"),
            endsAtEpochMs = at("10:30"),
            status = "CONFIRMED",
        )
        // Lista intencionalmente fora de ordem alfabética (bruno antes de André e Álvaro).
        var state by mutableStateOf(
            appDataVazio().copy(
                clients = extras.reversed() + listOf(brunoCliente, andre, alvaro, provisorio),
                messagingBindings = listOf(bindingProvisorio),
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                workingHours = listOf(hours("wh-1", ana.id, 7, 9, 12)),
                appointments = listOf(agendamento),
            ),
        )
        mostrar {
            RemarcarSheet(
                db = db,
                data = state,
                host = hostTela(),
                appointmentId = agendamento.id,
                onDismiss = {},
            )
        }

        // Abre resumo normalmente (changeClientCandidates vazio até entrar em CHANGE_CLIENT).
        mostra("André Souza", "Trocar cliente")
        clicar("Trocar cliente")
        mostra("ESCOLHA O CLIENTE", "Álvaro Costa", "André Souza", "bruno")
        naoMostra("Visitante Zap")

        // Ordem pt-BR preservada (vindos de candidatosDeCliente em RemarcarSheet) sem sort duplicado em TrocarClienteStep.
        val alvaroTop = nodeWithText("Álvaro Costa").boundsInRoot.top
        val andreTop = nodeWithText("André Souza").boundsInRoot.top
        val brunoTop = nodeWithText("bruno").boundsInRoot.top
        assertTrue("esperava Álvaro Costa ($alvaroTop) antes de André Souza ($andreTop)", alvaroTop < andreTop)
        assertTrue("esperava André Souza ($andreTop) antes de bruno ($brunoTop)", andreTop < brunoTop)

        // Busca indexada e anti-staleness ao renomear e alterar telefone no mesmo id.
        setSearchQuery("alvaro")
        mostra("Álvaro Costa")
        naoMostra("André Souza", "bruno")

        state = state.copy(
            clients = extras.reversed() + listOf(
                brunoCliente,
                andre,
                alvaro.copy(name = "Ricardo Prado", phone = "34995554444"),
                provisorio,
            ),
        )
        settle()
        naoMostra("Álvaro Costa", "Ricardo Prado")
        mostra("Nenhum cliente encontrado para \"alvaro\".")

        setSearchQuery("995554444")
        mostra("Ricardo Prado")

        // Seleciona cliente e gira a tela: pendingNewClientId mantém needChangeClientCandidates = true.
        clicar("Ricardo Prado")
        mostra("Trocar cliente?", "Passar o horário de 20/12 às 10:00 de André Souza para Ricardo Prado?")
        recriar()
        mostra("Trocar cliente?", "Passar o horário de 20/12 às 10:00 de André Souza para Ricardo Prado?")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen atualiza resumos pré-computados e reordena linhas com key sem staleness`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                services = listOf(corte, barba),
                professionals = listOf(ana, profBruno, carla),
                professionalServices = listOf(
                    vinculoAnaCorte,
                    ProfessionalServiceEntity(profBruno.id, barba.id),
                    ProfessionalServiceEntity(carla.id, corte.id),
                ),
                workingHours = listOf(
                    hours("p1-2", ana.id, 2, 9, 18),
                    hours("p1-3", ana.id, 3, 9, 18),
                    hours("p1-4", ana.id, 4, 9, 18),
                    hours("p1-5", ana.id, 5, 9, 18),
                    hours("p2-6", profBruno.id, 6, 9, 14),
                ),
                workingHoursLoaded = false,
            ),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostTela())
        }

        mostra("Serviços", "Equipe", "Carregando…")
        naoMostra("Ter a sex · 9h às 18h")

        state = state.copy(workingHoursLoaded = true)
        settle()
        mostra("Ter a sex · 9h às 18h", "Sáb · 9h às 14h", EMPTY_WORKING_HOURS_SUMMARY)

        // Atualiza expedientes e reordena profissionais e serviços mantendo os mesmos IDs.
        state = state.copy(
            services = listOf(barba, corte),
            professionals = listOf(carla, profBruno, ana),
            workingHours = listOf(
                hours("p1-2", ana.id, 2, 10, 19),
                hours("p1-3", ana.id, 3, 10, 19),
                hours("p1-4", ana.id, 4, 10, 19),
                hours("p3-7", carla.id, 7, 10, 16),
            ),
        )
        settle()
        mostra("Ter a qui · 10h às 19h", "Dom · 10h às 16h", EMPTY_WORKING_HOURS_SUMMARY)
        naoMostra("Ter a sex · 9h às 18h", "Sáb · 9h às 14h")

        val carlaTop = nodeWithText("Carla").boundsInRoot.top
        val brunoTop = nodeWithText("Bruno").boundsInRoot.top
        val anaTop = nodeWithText("Ana").boundsInRoot.top
        assertTrue("esperava Carla ($carlaTop) antes de Bruno ($brunoTop)", carlaTop < brunoTop)
        assertTrue("esperava Bruno ($brunoTop) antes de Ana ($anaTop)", brunoTop < anaTop)
    }
}
