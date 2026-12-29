package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.NewEntityInsertResult
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.insertNewProfessionalIfAbsent
import com.barberflow.app.screens.insertNewServiceIfAbsent
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Estados de carregamento (0.5.95-ui-loading-estados): nenhuma das 5 telas pode afirmar lista vazia,
 * contagem fechada ou erro de leitura enquanto o fluxo correspondente ainda não entregou a primeira emissão.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class UiLoadingEstados0595Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")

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

    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    private fun botoesAdicionar() = roots().asReversed().flatMap { it.walk().toList() }.filter { node ->
        node.config.contains(SemanticsActions.OnClick) &&
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                it == "Adicionar serviço" || it == "Adicionar profissional"
            }
    }

    // ---- ClientesScreen ----

    @Test
    fun `clientes while clients or bindings are loading shows carregando and hides empty and error states`() {
        semear(clientes = listOf(andre), conversas = listOf(conversaAndre))
        abrirTela(carregado = false)
        dados = lerDados().copy(clientsLoaded = true, messagingBindingsLoaded = false)
        settle()
        mostra("Carregando…")
        naoMostra(
            "NENHUM CADASTRADO",
            "1 CADASTRADO",
            ClientesTextos.VAZIO_TODOS_TITULO,
            ClientesTextos.LINK_TRAZER_DOS_CONTATOS,
            ClientesTextos.BOTAO_CADASTRAR_A_MAO,
            ClientesTextos.BOTAO_NOVO_CLIENTE,
            ClientesTextos.ERRO_TITULO,
        )
        assertTrue(texts().none { it.contains("atendendo ") })

        dados = lerDados().copy(clientsLoaded = false, messagingBindingsLoaded = true)
        settle()
        mostra("Carregando…")
        naoMostra("NENHUM CADASTRADO", "1 CADASTRADO", ClientesTextos.LINK_TRAZER_DOS_CONTATOS, ClientesTextos.ERRO_TITULO)
    }

    @Test
    fun `clientes while only conversations are loading omits closed counts waiting card and vazio com voce`() {
        val sessaoHuman = ConversationSessionEntity(
            conversaAndre.conversationId,
            andre.id,
            "HUMAN",
            null,
            null,
            null,
            null,
            false,
            at("09:06"),
            "k",
        )
        semear(
            clientes = listOf(andre, bruno),
            conversas = listOf(conversaAndre, conversaBruno),
            sessoes = listOf(sessaoHuman),
        )
        abrirTela()
        dados = lerDados().copy(conversations = emptyList(), conversationsLoaded = false, conversationsFailed = false)
        settle()

        naoMostra(ClientesTextos.ERRO_TITULO, ClientesTextos.ERRO_TENTAR_DE_NOVO, "Carregando…")
        assertNotNull(nodeWithDescriptionOrNull("Com você"))
        assertNull(nodeWithDescriptionOrNull("Com você, 1"))
        assertNull(nodeWithDescriptionOrNull("Com você, 2"))
        assertTrue(texts().none { it.startsWith("Esperando atendimento") })
        assertTrue(texts().none { it.contains("atendendo ") })
        assertTrue(textosUnmerged().none { it.contains("Com você · volta") })

        clicarFiltro("Com você")
        mostra("Carregando…")
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TITULO, ClientesTextos.ERRO_TITULO)
        naoMostraUnmerged("Bruno Lima")
        assertTrue(textosUnmerged().none { it.contains("Volta sozinho às") })

        buscar("xyz")
        mostra("Carregando…")
        naoMostra(ClientesTextos.SEM_RESULTADO_TITULO)
        assertTrue(texts().none { it.contains("resultados em Com você") })
        buscar("")

        clicarFiltro("Todos")
        clicarLinha("André Souza")
        mostra("Bloquear", "Carregando…", "Conferindo a conversa no aparelho.")
        naoMostra(
            "Devolver ao robô",
            ClientesTextos.STATUS_NAO_CONFERIDO_TITULO,
            ClientesTextos.STATUS_NAO_CONFERIDO_TEXTO,
        )

        dados = lerDados().copy(conversationsLoaded = true, conversationsFailed = false)
        esperar("Devolver ao robô deve aparecer quando as conversas carregarem") {
            texts().contains("Devolver ao robô")
        }
    }

    @Test
    fun `clientes with conversationsFailed shows error card instead of carregando`() {
        semear(clientes = listOf(andre), conversas = listOf(conversaAndre))
        abrirTela()
        dados = lerDados().copy(conversationsLoaded = false, conversationsFailed = true)
        settle()
        mostra(ClientesTextos.ERRO_TITULO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        naoMostra("Carregando…")

        clicarLinha("André Souza")
        mostra(ClientesTextos.STATUS_NAO_CONFERIDO_TITULO, ClientesTextos.STATUS_NAO_CONFERIDO_TEXTO)
        naoMostra("Carregando…", "Devolver ao robô")
    }

    // ---- NovoAgendamentoScreen ----

    @Test
    fun `novo agendamento shows carregando before clients services and professionals load`() {
        agendaNowEpochMs = { agora }
        try {
            val data = appDataVazio().copy(
                clientsLoaded = false,
                servicesLoaded = false,
                professionalsLoaded = false,
            )
            mostrar {
                NovoAgendamentoScreen(
                    db = db,
                    data = data,
                    host = hostTela(),
                    args = Destination.NovoAgendamento(date = "2026-12-20"),
                    onBack = {},
                )
            }
            mostra("Carregando…")
            naoMostra(
                "Nenhum cliente cadastrado ainda.",
                "Nenhum serviço ativo cadastrado. Cadastre em Salão.",
                "Nenhum profissional ativo cadastrado. Cadastre em Salão.",
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `novo agendamento shows carregando for slots until hours blocks and appointments all load`() {
        agendaNowEpochMs = { agora }
        try {
            val base = appDataVazio().copy(
                clients = listOf(andre),
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                clientsLoaded = true,
                servicesLoaded = true,
                professionalsLoaded = true,
                professionalServicesLoaded = true,
                workingHoursLoaded = false,
                timeBlocksLoaded = true,
                appointmentsLoaded = true,
            )
            var state by mutableStateOf(base)
            mostrar {
                NovoAgendamentoScreen(
                    db = db,
                    data = state,
                    host = hostTela(),
                    args = Destination.NovoAgendamento(date = "2026-12-20", professionalId = "p1"),
                    onBack = {},
                )
            }
            esperar("aguarda seleção automática de Ana e Corte") { texts().contains("Horários livres de Ana") }
            mostra("Carregando…")
            naoMostra("Sem horários livres neste dia. Escolha outra data ou outro profissional.")

            state = base.copy(workingHoursLoaded = true, timeBlocksLoaded = false, appointmentsLoaded = true)
            settle()
            mostra("Carregando…")
            naoMostra("Sem horários livres neste dia. Escolha outra data ou outro profissional.")

            state = base.copy(workingHoursLoaded = true, timeBlocksLoaded = true, appointmentsLoaded = false)
            settle()
            mostra("Carregando…")
            naoMostra("Sem horários livres neste dia. Escolha outra data ou outro profissional.")

            state = base.copy(workingHoursLoaded = true, timeBlocksLoaded = true, appointmentsLoaded = true)
            settle()
            mostra("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            naoMostra("Carregando…")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    // ---- BarbeariaScreen ----

    @Test
    fun `barbearia lists and creation sheets show carregando while services or professionals are loading`() {
        var state by mutableStateOf(
            appDataVazio().copy(servicesLoaded = false, professionalsLoaded = false),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostTela())
        }
        mostra("Carregando…")
        naoMostra(
            "Nenhum serviço ainda. Toque em + Adicionar e escolha um dos mais comuns.",
            "Nenhum profissional cadastrado ainda. Toque em + Adicionar para começar.",
        )

        val botoes = botoesAdicionar()
        assertTrue("esperava 2 botões + Adicionar; encontrou ${botoes.size}", botoes.size == 2)
        tocar(botoes[0], "+ Adicionar (Serviços)")
        mostra("Novo serviço")
        val folhaServico = roots().last().walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()
        assertTrue("folha Novo serviço deveria mostrar Carregando…; tem: $folhaServico", folhaServico.contains("Carregando…"))
        assertFalse("folha Novo serviço não deveria afirmar lista vazia; tem: $folhaServico", folhaServico.contains("Nenhum profissional cadastrado ainda."))
        assertTrue("Adicionar serviço deve aguardar servicesLoaded e professionalsLoaded", desligado("Adicionar serviço"))
        clicar("Cancelar")
        esperar("folha Novo serviço fechou") { !texts().contains("Novo serviço") }

        val botoesEquipe = botoesAdicionar()
        assertTrue("esperava 2 botões + Adicionar; encontrou ${botoesEquipe.size}", botoesEquipe.size == 2)
        tocar(botoesEquipe[1], "+ Adicionar (Equipe)")
        mostra("Novo profissional")
        val folhaPro = roots().last().walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()
        assertTrue("folha Novo profissional deveria mostrar Carregando…; tem: $folhaPro", folhaPro.contains("Carregando…"))
        assertFalse("folha Novo profissional não deveria afirmar lista vazia; tem: $folhaPro", folhaPro.contains("Nenhum serviço cadastrado ainda."))
        assertTrue("Adicionar profissional deve aguardar servicesLoaded e professionalsLoaded", desligado("Adicionar profissional"))
    }

    @Test
    fun `barbearia insertNewServiceIfAbsent and insertNewProfessionalIfAbsent are idempotent and refuse id conflicts`() {
        runBlocking {
            db.dao().saveProfessional(ana)
            val primeiro = ServiceEntity("svc-u1", "Corte", 30, 3_500L, active = true)
            assertEquals(NewEntityInsertResult.Saved, insertNewServiceIfAbsent(db, primeiro, listOf(ana.id)).first)
            assertEquals(NewEntityInsertResult.AlreadyMatches, insertNewServiceIfAbsent(db, primeiro, listOf(ana.id)).first)
            val conflitante = ServiceEntity("svc-u1", "Barba", 20, 2_000L, active = true)
            assertEquals(NewEntityInsertResult.IdConflict, insertNewServiceIfAbsent(db, conflitante, emptyList()).first)
            val salvo = db.dao().service("svc-u1")
            assertEquals("Corte", salvo?.name)
            assertEquals(3_500L, salvo?.priceCents)
            assertEquals(listOf(ana.id), db.dao().professionalServicesForService("svc-u1").map { it.professionalId })

            val pro = ProfessionalEntity("pro-u1", "Bia", active = true)
            assertEquals(NewEntityInsertResult.Saved, insertNewProfessionalIfAbsent(db, pro, listOf("svc-u1")))
            assertEquals(NewEntityInsertResult.AlreadyMatches, insertNewProfessionalIfAbsent(db, pro, listOf("svc-u1")))
            val proConflitante = ProfessionalEntity("pro-u1", "Carla", active = true)
            assertEquals(NewEntityInsertResult.IdConflict, insertNewProfessionalIfAbsent(db, proConflitante, emptyList()))
            assertEquals("Bia", db.dao().professional("pro-u1")?.name)
            assertEquals(listOf("svc-u1"), db.dao().professionalServicesForProfessional("pro-u1").map { it.serviceId })
        }
    }

    @Test(timeout = 60_000)
    fun `barbearia editing new service after savingServiceId was set renews uuid instead of overwriting`() {
        runBlocking { db.dao().saveProfessional(ana) }
        val escopoKill = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var primeiroEnvio = true
        var busyLocal by mutableStateOf(false)
        val state = appDataVazio().copy(
            professionals = listOf(ana),
            professionalsLoaded = true,
            services = emptyList(),
            servicesLoaded = true,
        )
        try {
            mostrar {
                val hostCustom = ScreenHost(
                    busy = busyLocal,
                    execute = { bloco ->
                        if (primeiroEnvio) {
                            primeiroEnvio = false
                            busyLocal = true
                            escopoKill.launch { bloco() }
                        } else {
                            escopoTela.launch {
                                runCatching { bloco() }
                                    .onSuccess { mensagens += it }
                                    .onFailure { avisosDoTopo += it.message.orEmpty() }
                            }
                        }
                    },
                    navigate = {},
                    onOpenAppointment = {},
                )
                BarbeariaScreen(db = db, data = state, host = hostCustom)
            }
            val botoes = botoesAdicionar()
            tocar(botoes[0], "+ Adicionar (Serviços)")
            mostra("Novo serviço")
            digitar("Nome do serviço", "Corte")
            digitar("Duração em minutos", "30")
            digitar("Preço em reais", "35,00")
            // Dispara OnClick sem settle() para cancelar escopoKill antes do MainLooper drenar updateScreenAfterSave.
            val acaoSalvar = clickableWithText("Adicionar serviço").config.getOrNull(SemanticsActions.OnClick)?.action
                ?: error("'Adicionar serviço' não é tocável")
            check(acaoSalvar.invoke()) { "o botão 'Adicionar serviço' recusou o toque" }

            var tentativas = 0
            while (runBlocking { db.dao().allServices().none { it.name == "Corte" } } && tentativas++ < 200) {
                Thread.sleep(10)
            }
            assertTrue("Corte deveria ter sido gravado antes do cancelamento", runBlocking { db.dao().allServices().any { it.name == "Corte" } })
            // Cancela antes de updateScreenAfterSave rodar em Main: simula morte/rotação deixando savingServiceId preenchido.
            escopoKill.cancel()
            busyLocal = false
            recriar()

            mostra("Novo serviço")
            digitar("Nome do serviço", "Barba")
            clicar("Adicionar serviço")
            esperar("Barba deve ser salvo como um segundo serviço sem sobrescrever Corte") {
                runBlocking { db.dao().allServices().size == 2 }
            }
            val nomes = runBlocking { db.dao().allServices().map { it.name }.toSet() }
            assertEquals(setOf("Corte", "Barba"), nomes)
        } finally {
            escopoKill.cancel()
        }
    }

    @Test
    fun `barbearia professional detail waits for services and professionalServices before enabling save`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                professionals = listOf(ana),
                services = emptyList(),
                professionalsLoaded = true,
                servicesLoaded = false,
                professionalServicesLoaded = false,
            ),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostTela())
        }
        clicar("Ana")
        mostra("Serviços que faz", "Horários de atendimento")
        val servicosTop = nodeWithText("Serviços que faz").boundsInRoot.top
        val horariosTop = nodeWithText("Horários de atendimento").boundsInRoot.top
        val carregandoNaSecao = allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Carregando…" } &&
                node.boundsInRoot.top > servicosTop &&
                node.boundsInRoot.top < horariosTop
        }
        assertTrue("seção Serviços que faz deveria mostrar Carregando… antes de servicesLoaded", carregandoNaSecao)
        naoMostra("Nenhum serviço cadastrado ainda.", "Salvar serviços")

        state = state.copy(services = listOf(corte), servicesLoaded = true, professionalServicesLoaded = false)
        settle()
        mostra("Salvar serviços")
        assertTrue("Salvar serviços deve ficar desabilitado sem vínculos carregados", desligado("Salvar serviços"))

        state = state.copy(professionalServicesLoaded = true)
        settle()
        assertFalse("Salvar serviços deve habilitar após carregar vínculos", desligado("Salvar serviços"))
    }

    // ---- AgendaScreen ----

    @Test
    fun `agenda day shows carregando until appointments or free slot inputs load`() {
        agendaNowEpochMs = { agora }
        try {
            var state by mutableStateOf(
                appDataVazio().copy(appointmentsLoaded = false, workingHoursLoaded = true, timeBlocksLoaded = true),
            )
            mostrar {
                AgendaScreen(db = db, data = state, host = hostTela())
            }
            mostra("Carregando…")
            naoMostra("Nenhum agendamento neste dia.")

            state = state.copy(appointmentsLoaded = true, workingHoursLoaded = false, timeBlocksLoaded = true)
            settle()
            mostra("Carregando…")
            naoMostra("Nenhum agendamento neste dia.")

            state = state.copy(appointmentsLoaded = true, workingHoursLoaded = true, timeBlocksLoaded = false)
            settle()
            mostra("Carregando…")
            naoMostra("Nenhum agendamento neste dia.")

            state = state.copy(appointmentsLoaded = true, workingHoursLoaded = true, timeBlocksLoaded = true)
            settle()
            mostra("Nenhum agendamento neste dia.")
            naoMostra("Carregando…")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `agenda day keeps booked appointments visible while workingHours and timeBlocks are still loading`() {
        agendaNowEpochMs = { agora }
        try {
            val horario = AppointmentEntity("a1", andre.id, ana.id, corte.id, at("10:00"), at("10:30"), "CONFIRMED")
            val state = appDataVazio().copy(
                clients = listOf(andre),
                professionals = listOf(ana),
                services = listOf(corte),
                appointments = listOf(horario),
                appointmentsLoaded = true,
                workingHoursLoaded = false,
                timeBlocksLoaded = false,
            )
            mostrar {
                AgendaScreen(db = db, data = state, host = hostTela())
            }
            assertTrue(
                "esperava 'André Souza' em descriptions(); descrições=${descriptions()}",
                descriptions().any { "André Souza" in it },
            )
            naoMostra("Nenhum agendamento neste dia.", "Carregando…")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `agenda week shows carregando until appointmentsLoaded turns true`() {
        agendaNowEpochMs = { agora }
        try {
            var state by mutableStateOf(appDataVazio().copy(appointmentsLoaded = false))
            mostrar {
                AgendaScreen(db = db, data = state, host = hostTela())
            }
            clicar("Semana")
            mostra("Carregando…")
            naoMostra("Nenhum agendamento nesta semana.")

            state = state.copy(appointmentsLoaded = true)
            settle()
            mostra("Nenhum agendamento nesta semana.")
            naoMostra("Carregando…")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
