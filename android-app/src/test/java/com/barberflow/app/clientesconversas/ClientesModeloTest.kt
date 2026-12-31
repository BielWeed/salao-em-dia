package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * O modelo da tela Clientes (lógica pura). Elenco inventado das telas 01 a 03d; agora são 09:10 de 20/12/2026 em São
 * Paulo. Os 48 cadastrados são os 14 nomeados abaixo mais 34 "Cliente NN" de enchimento (sem conversa, sem horário).
 */
class ClientesModeloTest {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private val now = at("09:10")
    private val ontem = "2026-12-19"

    private fun cid(nome: String) = "c-" + nome.lowercase().replace(' ', '-')

    private fun cliente(nome: String, phone: String = "", source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id = cid(nome), name = nome, phone = phone, source = source, nameConfirmed = confirmado)

    private fun conversa(
        id: String,
        label: String,
        clientId: String?,
        lastSeenAt: Long,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
    ) = MessagingBindingEntity(
        conversationId = "wa:" + id.padEnd(64, '0'),
        displayLabel = label,
        clientId = clientId,
        paused = paused,
        lastSeenAt = lastSeenAt,
        blocked = blocked,
        invalidStreak = invalidStreak,
        pausedAt = pausedAt,
    )

    private fun humana(b: MessagingBindingEntity, updatedAt: Long) =
        ConversationSessionEntity(b.conversationId, b.clientId ?: "x", "HUMAN", null, null, null, null, false, updatedAt, "k")

    private fun visita(clientId: String, hhmm: String, day: String, status: String = "CONFIRMED") =
        AppointmentEntity(
            id = "a-$clientId-$day-$hhmm", clientId = clientId, professionalId = "p", serviceId = "s",
            startsAtEpochMs = at(hhmm, day), endsAtEpochMs = at(hhmm, day) + 1_800_000L, status = status,
        )

    // ---- O elenco das telas 01 a 03d ----------------------------------------------------------------------------
    private val nomeados = listOf(
        cliente("André Souza", "(34) 99811-2020"),
        cliente("Bruno Lima", "(34) 99100-0001"),
        cliente("Felipe Ramos", "(34) 99100-0002"),
        cliente("Gustavo Reis", phone = "", source = "whatsapp"),
        cliente("Lucas Andrade", "(34) 99100-0003"),
        cliente("Marcos Silva", "(34) 99100-0004"),
        cliente("Renato Dias", "(34) 99100-0005"),
        cliente("Rodrigo Alves", "(34) 99258-6610"),
        cliente("Rogério Nunes", "(34) 99317-5520"),
        cliente("Carlos Mendes", "(34) 99100-0006"),
        cliente("Diego Costa", "(34) 99100-0007"),
        cliente("Paulo Freitas", "(34) 99100-0008"),
        cliente("João Paulo", "(34) 99123-4567"),
        cliente("Mãe", "(34) 99100-0009"),
    )
    private val enchimento = (1..34).map { cliente("Cliente %02d".format(it), "(34) 98000-00%02d".format(it)) }
    private val elencoClientes = nomeados + enchimento

    private val andre = conversa("a1", "André Souza", cid("André Souza"), at("09:00"))
    private val carlos = conversa("a2", "Carlos Mendes", cid("Carlos Mendes"), at("08:55"))
    private val diego = conversa("a3", "Diego Costa", cid("Diego Costa"), at("09:02"))
    private val paulo = conversa("a4", "Paulo Freitas", cid("Paulo Freitas"), at("09:08"))
    private val desconhecido1203 = conversa("e1", "+55 34 99877-1203", null, at("09:05"))
    private val desconhecido7744 = conversa("e2", "+55 34 99102-7744", null, at("18:00", ontem))
    private val thiago = conversa("e3", "Thiago", null, at("08:40"), paused = true, pausedAt = at("08:40"))
    private val bruno = conversa("b1", "Bruno Lima", cid("Bruno Lima"), at("08:58"), paused = true, pausedAt = at("08:58"))
    private val felipe = conversa("b2", "Felipe Ramos", cid("Felipe Ramos"), at("09:06"))
    private val lucas = conversa("b3", "Lucas Andrade", cid("Lucas Andrade"), at("08:51"), paused = true, pausedAt = at("08:51"), invalidStreak = 3)
    private val marcosA = conversa("b4", "Marcos", cid("Marcos Silva"), at("17:00", ontem), paused = true, pausedAt = at("17:00", ontem))
    private val marcosB = conversa("b5", "Marcos Silva", cid("Marcos Silva"), at("19:00", ontem))
    private val renato = conversa("b6", "Renato Dias", cid("Renato Dias"), at("08:20"), paused = true, pausedAt = 0L)
    private val rodrigo = conversa("b7", "Rodrigo Alves", cid("Rodrigo Alves"), at("10:00", "2026-10-14"), paused = true, blocked = true)
    private val bloqueadoSemCadastro = conversa("e4", "+55 34 98811-0022", null, at("20:00", ontem), paused = true, blocked = true)
    private val gelo = conversa("f1", "Distribuidora Gelo", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("contato-gelo"))

    private val elencoConversas = listOf(
        andre, carlos, diego, paulo, desconhecido1203, desconhecido7744, thiago, bruno, felipe, lucas, marcosA, marcosB,
        renato, rodrigo, bloqueadoSemCadastro, gelo,
    )
    private val elencoSessoes get() = listOf(humana(felipe, at("09:06")))
    private val elencoHorarios = listOf(
        visita(cid("André Souza"), "10:00", "2026-11-28"),
        visita(cid("Bruno Lima"), "10:00", "2026-12-03"),
        visita(cid("Rodrigo Alves"), "10:00", "2026-10-14"),
        visita(cid("Rogério Nunes"), "10:00", "2026-12-02"),
        visita(cid("João Paulo"), "09:30", "2026-12-20"),
    )

    private fun montar(
        clientes: List<ClientEntity> = elencoClientes,
        conversas: List<MessagingBindingEntity> = elencoConversas,
        sessoes: List<ConversationSessionEntity> = elencoSessoes,
        horarios: List<AppointmentEntity> = elencoHorarios,
        agora: Long = now,
        filtro: FiltroClientes = FiltroClientes.TODOS,
        busca: String = "",
        erro: Boolean = false,
    ) = montarClientes(clientes, conversas, sessoes, horarios, agora, zone, filtro, busca, erro)

    private fun nomes(m: ClientesModelo) = m.linhas.map { it.nome }

    // ---- Os testes do plano -------------------------------------------------------------------------------------

    @Test
    fun `elenco gives 48 cadastrados com voce 6 bloqueados 3 and atendendo 5`() {
        assertEquals(48, elencoClientes.size)
        val m = montar()
        assertEquals(48, m.cadastrados)
        assertEquals("48 CADASTRADOS", m.cadastradosTexto)
        assertEquals(6, m.comVoce)
        assertEquals(3, m.bloqueados)
        assertEquals(5, m.atendendoAgora)
        assertTrue(m.mostraFiltros)
        assertNull(m.vazio)
        assertNull(m.resultados)
    }

    @Test
    fun `todos keeps people without registration apart from the clients, most recent first`() {
        val m = montar()
        // Mais recente primeiro: 09:05, Thiago 08:40, ontem. O bloqueado sem cadastro e o marcador NÃO entram.
        assertEquals(listOf("+55 34 99877-1203", "Thiago", "+55 34 99102-7744"), m.queEscreveram.map { it.nome })
        assertTrue("a lista de Todos é só de clientes", m.linhas.none { it.naoECliente })
        val primeiro = m.queEscreveram.first()
        assertTrue(primeiro.naoECliente)
        assertNull("quem não é cliente mostra o ícone de pessoa, sem iniciais", primeiro.iniciais)
        assertEquals("Escreveu há 5 min", primeiro.segundaLinha)
        assertNull("quando escreveu já está na segunda linha", primeiro.data)
        assertNull(primeiro.icone)
        // Thiago respondeu-se às 08:40: foge do normal, mostra o estado e, embaixo, quando escreveu.
        assertEquals("Com você · volta 09:40", m.queEscreveram[1].segundaLinha)
        assertEquals(ConversaIcone.RELOGIO, m.queEscreveram[1].icone)
        assertEquals("Escreveu ontem", m.queEscreveram[2].segundaLinha)
        assertEquals("Escreveu há 30 min", m.queEscreveram[1].terceiraLinha)
        assertNull(m.queEscreveram[2].terceiraLinha)
    }

    @Test
    fun `todos lists every client alphabetically with the right second line and date`() {
        val m = montar()
        assertEquals(48, m.linhas.size)
        assertEquals(nomes(m), nomes(m).sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale.forLanguageTag("pt-BR")).apply {
            strength = java.text.Collator.SECONDARY
            decomposition = java.text.Collator.CANONICAL_DECOMPOSITION
        }) { it }))
        val andreLinha = m.linhas.first { it.nome == "André Souza" }
        assertEquals("(34) 99811-2020", andreLinha.segundaLinha)
        assertNull(andreLinha.icone)
        assertEquals("AS", andreLinha.iniciais)
        assertEquals("Veio 28 nov", andreLinha.data)
        val brunoLinha = m.linhas.first { it.nome == "Bruno Lima" }
        assertEquals("Com você · volta 09:58", brunoLinha.segundaLinha)
        assertEquals(ConversaIcone.RELOGIO, brunoLinha.icone)
        assertEquals("Veio 3 dez", brunoLinha.data)
        assertEquals("Pediu atendimento", m.linhas.first { it.nome == "Felipe Ramos" }.segundaLinha)
        // Horário de hoje ganha o destaque; cliente sem horário não tem data; cadastrado pelo robô sem telefone diz a origem.
        val joao = m.linhas.first { it.nome == "João Paulo" }
        assertEquals("Hoje, 09:30", joao.data)
        assertTrue(joao.dataDeHoje)
        assertNull(m.linhas.first { it.nome == "Diego Costa" }.data)
        assertEquals("Cadastrado pelo robô", m.linhas.first { it.nome == "Gustavo Reis" }.segundaLinha)
    }

    @Test
    fun `after blocking bruno counts are com voce 5 bloqueados 4`() {
        val bloqueado = bruno.copy(blocked = true, paused = true, pausedAt = 0L)
        val m = montar(conversas = elencoConversas.map { if (it.conversationId == bruno.conversationId) bloqueado else it })
        assertEquals(5, m.comVoce)
        assertEquals(4, m.bloqueados)
        assertEquals(48, m.cadastrados)
        val linha = m.linhas.first { it.nome == "Bruno Lima" }
        assertTrue(linha.bloqueado)
        assertEquals("Bloqueado", linha.segundaLinha)
        assertEquals(ConversaIcone.PROIBIDO, linha.icone)
        assertTrue(nomes(montar(conversas = elencoConversas.map { if (it.conversationId == bruno.conversationId) bloqueado else it }, filtro = FiltroClientes.BLOQUEADOS)).contains("Bruno Lima"))
    }

    @Test
    fun `search ro in todos shows rodrigo with blocked badge`() {
        val m = montar(busca = "Ro")
        assertEquals(listOf("Rodrigo Alves", "Rogério Nunes"), nomes(m))
        assertTrue(m.queEscreveram.isEmpty())
        val rodrigoLinha = m.linhas.first()
        assertEquals("Bloqueado", rodrigoLinha.segundaLinha)
        assertEquals(ConversaIcone.PROIBIDO, rodrigoLinha.icone)
        assertEquals("Veio 14 out", rodrigoLinha.data)
        assertEquals("(34) 99317-5520", m.linhas[1].segundaLinha)
        assertEquals("2 resultados em Todos", m.resultados)
        // Os números dos filtros não mudam com a busca.
        assertEquals(6, m.comVoce)
        assertEquals(3, m.bloqueados)
    }

    @Test
    fun `search searches only inside the chosen filter`() {
        // Marcos está em Todos e em Com você, não em Bloqueados.
        assertEquals(listOf("Marcos Silva"), nomes(montar(busca = "marc")))
        assertEquals(listOf("Marcos Silva"), nomes(montar(busca = "marc", filtro = FiltroClientes.COM_VOCE)))
        val bloqueados = montar(busca = "marc", filtro = FiltroClientes.BLOQUEADOS)
        assertTrue(bloqueados.linhas.isEmpty())
        assertEquals(VazioClientes.SEM_RESULTADO, bloqueados.vazio)
        assertEquals("0 resultados em Bloqueados", bloqueados.resultados)
        // Rodrigo está bloqueado: aparece em Bloqueados, não em Com você.
        assertEquals(listOf("Rodrigo Alves"), nomes(montar(busca = "rodrigo", filtro = FiltroClientes.BLOQUEADOS)))
        assertEquals(VazioClientes.SEM_RESULTADO, montar(busca = "rodrigo", filtro = FiltroClientes.COM_VOCE).vazio)
        // Acento e maiúscula não atrapalham; telefone também acha.
        assertEquals(listOf("André Souza"), nomes(montar(busca = "ANDRE")))
        assertTrue(nomes(montar(busca = "99811")).contains("André Souza"))
        // A busca também acha quem não é cliente, pelo nome da conversa.
        assertEquals(listOf("Thiago"), montar(busca = "thia").queEscreveram.map { it.nome })
    }

    @Test
    fun `search never matches the raw wa code of a conversation the screen shows as contato`() {
        val semNome = conversa("e9", "wa:" + "9".repeat(20), null, at("09:01"))
        val m = montar(conversas = listOf(semNome), busca = "")
        assertEquals("a tela chama de Contato", listOf("Contato"), m.queEscreveram.map { it.nome })
        // Buscar o código técnico não acha ninguém; buscar o que a tela mostra, acha.
        assertEquals(emptyList<String>(), montar(conversas = listOf(semNome), busca = "wa:999").queEscreveram.map { it.nome })
        assertEquals(listOf("Contato"), montar(conversas = listOf(semNome), busca = "contato").queEscreveram.map { it.nome })
        // O mesmo vale para a conversa técnica de um cliente: ele se acha pelo nome e telefone, não por "wa:".
        val clienteComCodigo = conversa("e8", "wa:" + "8".repeat(20), cid("André Souza"), at("09:01"))
        assertEquals(emptyList<String>(), nomes(montar(conversas = listOf(clienteComCodigo), busca = "wa:888")))
        assertEquals(listOf("André Souza"), nomes(montar(conversas = listOf(clienteComCodigo), busca = "andré")))
    }

    @Test
    fun `read error hides numbers in filters`() {
        val m = montar(erro = true)
        assertEquals(VazioClientes.ERRO, m.vazio)
        assertNull(m.comVoce)
        assertNull(m.bloqueados)
        assertTrue("os filtros continuam, só sem número", m.mostraFiltros)
        // Os clientes foram lidos: a lista continua, sem afirmar nada que venha das conversas.
        val bom = montar()
        assertEquals(bom.linhas.map { it.nome }, m.linhas.map { it.nome })
        assertEquals(bom.queEscreveram.map { it.nome }, m.queEscreveram.map { it.nome })
        assertTrue(m.linhas.all { it.estado in setOf(ConversaEstado.NaoConferido, ConversaEstado.AindaNaoEscreveu, ConversaEstado.Bloqueado) })
        assertEquals(0, m.atendendoAgora)
        // Com você depende das conversas: vazio. Bloqueados vem dos vínculos: inteiro.
        assertTrue(montar(erro = true, filtro = FiltroClientes.COM_VOCE).linhas.isEmpty())
        assertEquals(
            montar(filtro = FiltroClientes.BLOQUEADOS).linhas.map { it.nome },
            montar(erro = true, filtro = FiltroClientes.BLOQUEADOS).linhas.map { it.nome },
        )
        // Sem nenhum cadastrado, quem escreveu continua visível (os vínculos foram lidos), com estado NaoConferido.
        val semCadastradosBom = montar(clientes = emptyList(), horarios = emptyList())
        val semCadastradosComErro = montar(clientes = emptyList(), horarios = emptyList(), erro = true)
        assertTrue(semCadastradosComErro.queEscreveram.isNotEmpty())
        assertEquals(semCadastradosBom.queEscreveram.map { it.nome }, semCadastradosComErro.queEscreveram.map { it.nome })
        assertTrue(semCadastradosComErro.queEscreveram.all { it.estado == ConversaEstado.NaoConferido })
        // Sem nada lido e com erro, os filtros também ficam (02d).
        val vazioComErro = montar(clientes = emptyList(), conversas = emptyList(), sessoes = emptyList(), horarios = emptyList(), erro = true)
        assertTrue(vazioComErro.mostraFiltros)
        assertNull(vazioComErro.comVoce)
        assertTrue(vazioComErro.queEscreveram.isEmpty())
    }

    @Test
    fun `no clients keeps filters when there are blocked and hides them otherwise`() {
        // 01e: nenhum cliente, 2 bloqueados (um marcador e um que escreveu e foi bloqueado).
        val semClientes = montar(clientes = emptyList(), conversas = listOf(gelo, bloqueadoSemCadastro), sessoes = emptyList(), horarios = emptyList())
        assertEquals(0, semClientes.cadastrados)
        assertEquals("NENHUM CADASTRADO", semClientes.cadastradosTexto)
        assertEquals(2, semClientes.bloqueados)
        assertEquals(0, semClientes.comVoce)
        assertTrue(semClientes.mostraFiltros)
        assertEquals(VazioClientes.TODOS, semClientes.vazio)
        // Sem cliente e sem bloqueado, os filtros somem.
        val nada = montar(clientes = emptyList(), conversas = emptyList(), sessoes = emptyList(), horarios = emptyList())
        assertFalse(nada.mostraFiltros)
        assertEquals(VazioClientes.TODOS, nada.vazio)
        assertEquals(0, nada.atendendoAgora)
        assertEquals("NENHUM CADASTRADO", nada.cadastradosTexto)
        // Com você vazio e Bloqueados vazio têm a tela de cada filtro (02c, 03b).
        assertEquals(VazioClientes.COM_VOCE, montar(clientes = nomeados, conversas = emptyList(), sessoes = emptyList(), filtro = FiltroClientes.COM_VOCE).vazio)
        assertEquals(VazioClientes.BLOQUEADOS, montar(clientes = nomeados, conversas = emptyList(), sessoes = emptyList(), filtro = FiltroClientes.BLOQUEADOS).vazio)
    }

    @Test
    fun `only people without registration means the clients list is empty and nobody disappears`() {
        val m = montar(clientes = emptyList(), conversas = listOf(conversa("z1", "Ana Paula", null, at("09:00"))), sessoes = emptyList(), horarios = emptyList())
        assertEquals("a tela vazia fala dos clientes", VazioClientes.TODOS, m.vazio)
        assertEquals(listOf("Ana Paula"), m.queEscreveram.map { it.nome })
        assertFalse("ninguém esperando: sem filtros, como antes", m.mostraFiltros)
        // Buscando, quem bate com a busca é resultado: não é lista vazia.
        val busca = montar(clientes = emptyList(), conversas = listOf(conversa("z1", "Ana Paula", null, at("09:00"))), sessoes = emptyList(), horarios = emptyList(), busca = "ana")
        assertNull(busca.vazio)
        assertEquals("1 resultado em Todos", busca.resultados)
    }

    @Test
    fun `somebody without registration waiting for the owner keeps the filters even with no clients`() {
        val esperando = conversa("z2", "Ana Paula", null, at("09:00"), paused = true, pausedAt = at("09:00"))
        val m = montar(clientes = emptyList(), conversas = listOf(esperando), sessoes = emptyList(), horarios = emptyList(), filtro = FiltroClientes.COM_VOCE)
        assertTrue("Com você é onde ela aparece", m.mostraFiltros)
        assertEquals(1, m.comVoce)
        assertEquals(listOf("Ana Paula"), nomes(m))
    }

    @Test
    fun `the page text only says the robot answers when it does`() {
        fun pessoas(vararg cs: com.barberflow.app.data.MessagingBindingEntity, erro: Boolean = false) =
            montar(clientes = emptyList(), conversas = cs.toList(), sessoes = emptyList(), horarios = emptyList(), erro = erro).queEscreveram
        val normal = conversa("z1", "Ana Paula", null, at("09:00"))
        val comVoce = conversa("z2", "João Entregas", null, at("09:00"), paused = true, pausedAt = at("09:00"))
        assertEquals(ClientesTextos.SEM_CADASTRO_RESPONDE, textoPessoasSemCadastro(RoboAgora.RESPONDE, pessoas(normal)))
        assertEquals(ClientesTextos.SEM_CADASTRO_RESPONDE_MENOS_COM_VOCE, textoPessoasSemCadastro(RoboAgora.RESPONDE, pessoas(normal, comVoce)))
        assertEquals(ClientesTextos.SEM_CADASTRO_TODAS_COM_VOCE, textoPessoasSemCadastro(RoboAgora.RESPONDE, pessoas(comVoce)))
        assertEquals(ClientesTextos.SEM_CADASTRO_NAO_CONFERIDO, textoPessoasSemCadastro(RoboAgora.RESPONDE, pessoas(normal, erro = true)))
        assertEquals(ClientesTextos.SEM_CADASTRO_DESLIGADO, textoPessoasSemCadastro(RoboAgora.DESLIGADO, pessoas(normal)))
        assertEquals(ClientesTextos.SEM_CADASTRO_PARADO, textoPessoasSemCadastro(RoboAgora.FALTA_PASSO, pessoas(normal)))
        assertEquals(ClientesTextos.SEM_CADASTRO_CONFERINDO, textoPessoasSemCadastro(RoboAgora.CONFERINDO, pessoas(normal)))
        for (robo in RoboAgora.entries - RoboAgora.RESPONDE) assertFalse(textoPessoasSemCadastro(robo, pessoas(normal)).contains("responde normalmente"))
    }

    @Test
    fun `provisional unconfirmed robot client is listed as nao e cliente and not counted`() {
        val provisorio = ClientEntity(id = "c-prov", name = "Contato 1", phone = "", source = "whatsapp", nameConfirmed = false)
        val conversaProvisoria = conversa("p1", "Amanda", provisorio.id, at("09:07"))
        val m = montar(
            clientes = listOf(cliente("André Souza", "(34) 99811-2020"), provisorio),
            conversas = listOf(conversaProvisoria),
            sessoes = emptyList(),
            horarios = emptyList(),
        )
        assertEquals(1, m.cadastrados)
        assertEquals(listOf("André Souza"), nomes(m))
        assertEquals(1, m.queEscreveram.size)
        val estranho = m.queEscreveram.single()
        assertEquals("Amanda", estranho.nome)
        assertTrue(estranho.naoECliente)
        assertEquals("Escreveu há 3 min", estranho.segundaLinha)
        assertEquals(1, m.atendendoAgora)
        // Quem o robô cadastrou e CONFIRMOU o nome (ou que o dono cadastrou) continua cliente.
        val confirmado = montar(
            clientes = listOf(provisorio.copy(nameConfirmed = true, name = "Amanda Lopes")),
            conversas = listOf(conversaProvisoria),
            sessoes = emptyList(),
            horarios = emptyList(),
        )
        assertEquals(1, confirmado.cadastrados)
        assertTrue(confirmado.queEscreveram.isEmpty())
    }

    @Test
    fun `placeholder pre-block appears only in bloqueados with trazido dos contatos`() {
        val todos = montar()
        assertTrue(todos.linhas.none { it.nome == "Distribuidora Gelo" })
        assertTrue(todos.queEscreveram.none { it.nome == "Distribuidora Gelo" })
        val comVoce = montar(filtro = FiltroClientes.COM_VOCE)
        assertTrue(comVoce.linhas.none { it.nome == "Distribuidora Gelo" })
        val bloqueados = montar(filtro = FiltroClientes.BLOQUEADOS)
        // Os nomes primeiro, em ordem alfabética; o número de telefone por último (tela 03).
        assertEquals(listOf("Distribuidora Gelo", "Rodrigo Alves", "+55 34 98811-0022"), nomes(bloqueados))
        val marcador = bloqueados.linhas.first()
        assertTrue(marcador.marcador)
        assertTrue(marcador.bloqueado)
        assertTrue(marcador.naoECliente)
        assertEquals(ConversaEstado.BloqueadoSemEscrever, marcador.estado)
        assertEquals("Trazido dos contatos", marcador.segundaLinha)
        assertNull("em Bloqueados a segunda linha não tem ícone", marcador.icone)
        assertNull(marcador.data)
        assertEquals("(34) 99258-6610", bloqueados.linhas[1].segundaLinha)
        assertEquals("Veio 14 out", bloqueados.linhas[1].data)
        assertEquals("Escreveu ontem · sem cadastro", bloqueados.linhas[2].segundaLinha)
        // Marcador não conta como quem está sendo atendido.
        assertEquals(5, todos.atendendoAgora)
    }

    // ---- Os testes da borda -------------------------------------------------------------------------------------

    @Test
    fun `com voce lists the right order with a line of its own state for each row`() {
        val m = montar(filtro = FiltroClientes.COM_VOCE)
        // Pediu atendimento, depois quem não volta sozinho (por nome), depois por quem volta mais cedo.
        assertEquals(listOf("Felipe Ramos", "Marcos Silva", "Renato Dias", "Thiago", "Lucas Andrade", "Bruno Lima"), nomes(m))
        val felipeLinha = m.linhas[0]
        assertEquals("Pediu atendimento", felipeLinha.segundaLinha)
        assertEquals(ConversaIcone.MAO, felipeLinha.icone)
        // D1: sem resposta do dono o pedido não volta sozinho. A tela diz a verdade.
        assertEquals("Só volta quando você devolver", felipeLinha.terceiraLinha)
        assertEquals("09:06", felipeLinha.data)
        val marcosLinha = m.linhas[1]
        assertEquals("2 conversas neste cliente", marcosLinha.segundaLinha)
        assertEquals("Resolva em Corrigir", marcosLinha.terceiraLinha)
        assertEquals(ConversaIcone.BALOES, marcosLinha.icone)
        assertEquals("Ontem", marcosLinha.data)
        assertEquals("1 pessoa só, duas conversas", 2, marcosLinha.conversationIds.size)
        assertEquals("Você corrigiu a conversa", m.linhas[2].segundaLinha)
        assertEquals("Só volta quando você devolver", m.linhas[2].terceiraLinha)
        assertEquals("08:20", m.linhas[2].data)
        val thiagoLinha = m.linhas[3]
        assertTrue(thiagoLinha.naoECliente)
        assertNull(thiagoLinha.iniciais)
        assertEquals("Você respondeu", thiagoLinha.segundaLinha)
        assertEquals("Volta sozinho às 09:40", thiagoLinha.terceiraLinha)
        assertEquals("08:40", thiagoLinha.data)
        assertEquals("O robô não entendeu", m.linhas[4].segundaLinha)
        assertEquals("Volta sozinho às 09:51", m.linhas[4].terceiraLinha)
        assertEquals(ConversaIcone.INTERROGACAO, m.linhas[4].icone)
        assertEquals("Volta sozinho às 09:58", m.linhas[5].terceiraLinha)
        assertEquals(6, m.comVoce)
    }

    @Test
    fun `pausa que ja venceu volta ao robo e sai de com voce`() {
        val depois = at("10:00") // Bruno volta 09:58, Thiago 09:40, Lucas 09:51
        val m = montar(agora = depois, filtro = FiltroClientes.COM_VOCE)
        assertEquals(listOf("Felipe Ramos", "Marcos Silva", "Renato Dias"), nomes(m))
        assertEquals(3, m.comVoce)
    }

    @Test
    fun `atendendo counts only robot answering conversations from the last 30 minutes`() {
        val borda = conversa("g1", "Teste Borda", null, now - 30 * 60_000L) // exatamente 30 min: entra
        val passou = conversa("g2", "Teste Passou", null, now - 30 * 60_000L - 1) // 1 ms a mais: não entra
        val pausada = conversa("g3", "Teste Pausada", null, now - 60_000L, paused = true, pausedAt = now - 60_000L)
        val m = montar(clientes = emptyList(), conversas = listOf(borda, passou, pausada, gelo), sessoes = emptyList(), horarios = emptyList())
        assertEquals(1, m.atendendoAgora)
    }

    @Test
    fun `date and when texts cross midnight and months correctly`() {
        val meiaNoite = at("00:10", "2026-12-21")
        val tarde = conversa("h1", "+55 34 90000-0001", null, at("23:50"))
        val ontemLinha = conversa("h2", "+55 34 90000-0002", null, at("23:00"))
        val antes = conversa("h3", "+55 34 90000-0003", null, at("12:00", "2026-11-28"))
        val horas = conversa("h4", "+55 34 90000-0004", null, at("07:00", "2026-12-21"))
        val m = montar(
            clientes = emptyList(), conversas = listOf(tarde, ontemLinha, antes, horas), sessoes = emptyList(), horarios = emptyList(),
            agora = at("08:30", "2026-12-21"),
        )
        val porNome = m.queEscreveram.associateBy { it.nome }
        assertEquals("Escreveu há 1 h", porNome.getValue("+55 34 90000-0004").segundaLinha)
        assertEquals("Escreveu ontem", porNome.getValue("+55 34 90000-0001").segundaLinha)
        assertEquals("Escreveu 28 nov", porNome.getValue("+55 34 90000-0003").segundaLinha)
        // Dez minutos depois da meia-noite, quem escreveu 23:50 escreveu "há 20 min", e não "ontem".
        val virada = montar(clientes = emptyList(), conversas = listOf(tarde), sessoes = emptyList(), horarios = emptyList(), agora = meiaNoite)
        assertEquals("Escreveu há 20 min", virada.queEscreveram.single().segundaLinha)
    }

    @Test
    fun `empty everything does not crash and shows the empty screen`() {
        val m = montar(clientes = emptyList(), conversas = emptyList(), sessoes = emptyList(), horarios = emptyList())
        assertEquals(0, m.cadastrados)
        assertTrue(m.linhas.isEmpty())
        assertTrue(m.queEscreveram.isEmpty())
        assertEquals(VazioClientes.TODOS, m.vazio)
    }

    @Test
    fun `conversation pointing to a client that does not exist is shown as nao e cliente`() {
        val solta = conversa("d1", "Ana Paula", "c-sumiu", at("09:00"))
        val m = montar(clientes = listOf(cliente("André Souza")), conversas = listOf(solta), sessoes = emptyList(), horarios = emptyList())
        assertEquals(listOf("Ana Paula"), m.queEscreveram.map { it.nome })
        assertEquals(1, m.cadastrados)
        // Bloqueada e solta: vai para Bloqueados, sem marcar como marcador.
        val bloqueada = solta.copy(blocked = true, paused = true)
        val b = montar(clientes = listOf(cliente("André Souza")), conversas = listOf(bloqueada), sessoes = emptyList(), horarios = emptyList(), filtro = FiltroClientes.BLOQUEADOS)
        assertEquals(listOf("Ana Paula"), nomes(b))
        assertFalse(b.linhas.single().marcador)
    }

    @Test
    fun `provisional client with no conversation is still listed so nobody with a booking disappears`() {
        val orfao = ClientEntity(id = "c-orfao", name = "Contato 7", phone = "", source = "whatsapp", nameConfirmed = false)
        val m = montar(clientes = listOf(orfao), conversas = emptyList(), sessoes = emptyList(), horarios = listOf(visita("c-orfao", "10:00", "2026-12-10")))
        assertEquals(1, m.cadastrados)
        assertEquals(listOf("Contato 7"), nomes(m))
        assertEquals("Veio 10 dez", m.linhas.single().data)
    }

    @Test
    fun `client with one blocked and one active conversation stays with the robot and is not in bloqueados`() {
        val ativa = conversa("m1", "Rafael", cid("Rafael X"), at("09:05"))
        val velha = conversa("m2", "Rafa", cid("Rafael X"), at("10:00", ontem), paused = true, blocked = true)
        val m = montar(clientes = listOf(cliente("Rafael X", "(34) 90000-0000")), conversas = listOf(ativa, velha), sessoes = emptyList(), horarios = emptyList())
        assertEquals(0, m.bloqueados)
        assertEquals(ConversaEstado.RoboResponde, m.linhas.single().estado)
        assertEquals(1, m.atendendoAgora)
        // Todas bloqueadas: a pessoa vai para Bloqueados, com um só rótulo.
        val todasBloqueadas = montar(
            clientes = listOf(cliente("Rafael X", "(34) 90000-0000")), conversas = listOf(ativa.copy(blocked = true, paused = true), velha),
            sessoes = emptyList(), horarios = emptyList(), filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, todasBloqueadas.bloqueados)
        assertEquals(ConversaEstado.Bloqueado, todasBloqueadas.linhas.single().estado)
    }

    @Test
    fun `client with only a pre-block marker is bloqueado sem escrever and appears in todos with the badge`() {
        val marcador = conversa("n1", "Rafael", cid("Rafael X"), 0L, paused = true, blocked = true).copy(conversationId = preBlockId("cliente:" + cid("Rafael X")))
        val m = montar(clientes = listOf(cliente("Rafael X", "(34) 90000-0000")), conversas = listOf(marcador), sessoes = emptyList(), horarios = emptyList())
        val linha = m.linhas.single()
        assertEquals(ConversaEstado.BloqueadoSemEscrever, linha.estado)
        assertEquals("Bloqueado", linha.segundaLinha)
        assertEquals(1, m.bloqueados)
        assertEquals(0, m.comVoce)
        assertEquals(0, m.atendendoAgora)
        assertFalse(linha.naoECliente)
    }

    @Test
    fun `strangers with the same time keep a stable order`() {
        val a = conversa("s1", "+55 34 91111-1111", null, at("09:00"))
        val b = conversa("s2", "+55 34 92222-2222", null, at("09:00"))
        val m1 = montar(clientes = emptyList(), conversas = listOf(a, b), sessoes = emptyList(), horarios = emptyList())
        val m2 = montar(clientes = emptyList(), conversas = listOf(b, a), sessoes = emptyList(), horarios = emptyList())
        assertEquals(m1.queEscreveram.map { it.chave }, m1.queEscreveram.map { it.chave }.distinct())
        assertEquals(2, m1.queEscreveram.size)
        assertEquals(m1.queEscreveram.map { it.nome }.sorted(), m2.queEscreveram.map { it.nome }.sorted())
        assertEquals("o desempate é pelo nome, não pela ordem de entrada", m1.queEscreveram.map { it.nome }, m2.queEscreveram.map { it.nome })
    }

    @Test
    fun `chaves are unique across the whole list`() {
        val m = montar()
        val todas = m.linhas.map { it.chave } + m.queEscreveram.map { it.chave }
        assertEquals(todas.size, todas.toSet().size)
    }

    @Test
    fun `pre-block marker merges with a single real blocked conversation of the same name for strangers, provisional and confirmed clients`() {
        // Sem cadastro: conversa real bloqueada + marcador com a mesma chave de nome (caixa e espaços) = 1 linha e 1 bloqueado.
        val convCaio = conversa("c1", "Caio", null, at("08:50"), paused = true, blocked = true)
        val marcCaio = conversa("m1", "  caio ", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-caio"))
        val mSemCadastro = montar(
            clientes = emptyList(),
            conversas = listOf(convCaio, marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, mSemCadastro.bloqueados)
        assertEquals(1, mSemCadastro.linhas.size)
        val linhaCaio = mSemCadastro.linhas.single()
        assertEquals("Caio", linhaCaio.nome)
        assertFalse(linhaCaio.marcador)
        assertEquals(ConversaEstado.Bloqueado, linhaCaio.estado)
        assertEquals(listOf(convCaio.conversationId, marcCaio.conversationId), linhaCaio.conversationIds)

        // Cliente confirmado: marcador sem cliente com o mesmo nome da conversa bloqueada entra no cliente (1 linha, 1 bloqueado).
        val cliRodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val convRodrigo = conversa("c2", "Rodrigo", cliRodrigo.id, at("08:40"), paused = true, blocked = true)
        val marcRodrigo = conversa("m2", "Rodrigo", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-rodrigo"))
        val mConfirmado = montar(
            clientes = listOf(cliRodrigo),
            conversas = listOf(convRodrigo, marcRodrigo),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, mConfirmado.bloqueados)
        val linhaRodrigo = mConfirmado.linhas.single()
        assertEquals(cliRodrigo.id, linhaRodrigo.clientId)
        assertEquals("Rodrigo Alves", linhaRodrigo.nome)
        assertFalse(linhaRodrigo.marcador)
        assertEquals(listOf(convRodrigo.conversationId, marcRodrigo.conversationId), linhaRodrigo.conversationIds)

        // Cadastro provisório do robô com conversa bloqueada + marcador: 1 linha não-cliente, 1 bloqueado.
        val provCaio = ClientEntity("c-prov-caio", "Contato 1", "", source = "whatsapp", nameConfirmed = false)
        val convProv = conversa("c3", "Caio", provCaio.id, at("08:30"), paused = true, blocked = true)
        val mProv = montar(
            clientes = listOf(provCaio),
            conversas = listOf(convProv, marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(0, mProv.cadastrados)
        assertEquals(1, mProv.bloqueados)
        assertEquals(listOf(convProv.conversationId, marcCaio.conversationId), mProv.linhas.single().conversationIds)

        // Conversa com rótulo de telefone + marcador: separados enquanto é telefone, fundem quando o rótulo vira o nome.
        val convTel = conversa("c4", "+55 34 99210-1001", null, at("08:20"), paused = true, blocked = true)
        val antesDeVirarNome = montar(
            clientes = emptyList(),
            conversas = listOf(convTel, marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(2, antesDeVirarNome.bloqueados)
        val depoisDeVirarNome = montar(
            clientes = emptyList(),
            conversas = listOf(convTel.copy(displayLabel = "Caio"), marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, depoisDeVirarNome.bloqueados)
        assertEquals(listOf(convTel.conversationId, marcCaio.conversationId), depoisDeVirarNome.linhas.single().conversationIds)
    }

    @Test
    fun `marker of the same name stays visible in bloqueados when the client also has an active conversation`() {
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val bloqueada = conversa("c1", "Rodrigo", rodrigo.id, at("08:40"), paused = true, blocked = true)
        val ativa = conversa("c2", "Rodrigo Alves", rodrigo.id, at("08:50"), paused = false, blocked = false)
        val marcador = conversa("m1", "Rodrigo", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-rodrigo"))
        val m = montar(
            clientes = listOf(rodrigo),
            conversas = listOf(bloqueada, ativa, marcador),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, m.bloqueados)
        assertEquals(listOf(marcador.conversationId), m.linhas.single().conversationIds)
        assertTrue(m.linhas.single().marcador)
    }

    @Test
    fun `marker stays separate without a unique real blocked conversation of the same name and two real conversations stay separate`() {
        val marcCaio = conversa("m1", "Caio", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-caio"))
        val convAtiva = conversa("c1", "Caio", null, at("08:50"), paused = false, blocked = false)

        // Marcador com conversa ATIVA de mesmo nome continua em linha própria.
        val comAtiva = montar(
            clientes = emptyList(),
            conversas = listOf(convAtiva, marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, comAtiva.bloqueados)
        assertTrue(comAtiva.linhas.single().marcador)
        assertEquals(listOf(marcCaio.conversationId), comAtiva.linhas.single().conversationIds)

        // Duas conversas REAIS bloqueadas com o mesmo nome ficam separadas, e o marcador acompanha ambas sem criar 3ª linha.
        val conv1 = conversa("c1", "Caio", null, at("08:50"), paused = true, blocked = true)
        val conv2 = conversa("c2", "Caio", null, at("08:40"), paused = true, blocked = true)
        val duasReais = montar(
            clientes = emptyList(),
            conversas = listOf(conv1, conv2),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(2, duasReais.bloqueados)
        assertEquals(2, duasReais.linhas.size)

        val homonimosComMarcador = montar(
            clientes = emptyList(),
            conversas = listOf(conv1, conv2, marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(2, homonimosComMarcador.bloqueados)
        assertEquals(0, homonimosComMarcador.linhas.count { it.marcador })
        assertEquals(
            setOf(listOf(conv1.conversationId, marcCaio.conversationId), listOf(conv2.conversationId, marcCaio.conversationId)),
            homonimosComMarcador.linhas.map { it.conversationIds }.toSet(),
        )

        // Quando a segunda conversa real é desbloqueada, só resta uma bloqueada e o marcador passa a acompanhar essa linha.
        val aposDesbloquearSegunda = montar(
            clientes = emptyList(),
            conversas = listOf(conv1, conv2.copy(blocked = false, paused = false), marcCaio),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, aposDesbloquearSegunda.bloqueados)
        assertEquals(listOf(conv1.conversationId, marcCaio.conversationId), aposDesbloquearSegunda.linhas.single().conversationIds)

        // Dois marcadores sem cliente com o mesmo nome: na dúvida nenhum se funde à conversa real.
        val marcCaio2 = conversa("m2", "Caio", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-caio-2"))
        val doisMarcadores = montar(
            clientes = emptyList(),
            conversas = listOf(conv1, marcCaio, marcCaio2),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(3, doisMarcadores.bloqueados)
        assertTrue(doisMarcadores.linhas.all { it.conversationIds.size == 1 })
    }

    @Test
    fun `merging thousands of blocked conversations with pre-block markers stays linear and counts each pair once`() {
        val total = 2_000
        val conversasGrandes = ArrayList<MessagingBindingEntity>(total * 2)
        for (i in 1..total) {
            val nome = "Pessoa %04d".format(i)
            conversasGrandes += conversa("p$i", nome, null, at("08:00"), paused = true, blocked = true)
            conversasGrandes += conversa("m$i", nome, null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-$i"))
        }

        val m = montar(
            clientes = emptyList(),
            conversas = conversasGrandes,
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )

        assertEquals(total, m.bloqueados)
        assertEquals(total, m.linhas.size)
        assertTrue(m.linhas.all { !it.marcador && it.conversationIds.size == 2 })
    }

    @Test
    fun `surviving marker with two blocked real conversations stays attached without an extra row for both non-clients and confirmed clients`() {
        val marcJoao = conversa("m1", "João", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-joao-varios"))
        val conv1 = conversa("n1", "João", null, at("08:50"), paused = true, blocked = true)
        val conv2 = conversa("n2", "João", null, at("08:40"), paused = true, blocked = true)

        // Sem cliente: marcador que sobreviveu não cria 3ª linha nem conta uma pessoa a mais.
        val semCliente = montar(
            clientes = emptyList(),
            conversas = listOf(conv1, conv2, marcJoao),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(2, semCliente.bloqueados)
        assertTrue(semCliente.linhas.none { it.marcador })
        assertEquals(
            setOf(listOf(conv1.conversationId, marcJoao.conversationId), listOf(conv2.conversationId, marcJoao.conversationId)),
            semCliente.linhas.map { it.conversationIds }.toSet(),
        )

        // Cliente confirmado com duas conversas reais bloqueadas de mesmo nome + marcador solto: fica 1 linha só e o marcador entra uma vez.
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val r1 = conversa("r1", "Rodrigo", rodrigo.id, at("08:50"), paused = true, blocked = true)
        val r2 = conversa("r2", "Rodrigo", rodrigo.id, at("08:40"), paused = true, blocked = true)
        val marcRodrigo = conversa("mr", "Rodrigo", null, 0L, paused = true, blocked = true).copy(conversationId = preBlockId("k-rodrigo-varios"))
        val comCliente = montar(
            clientes = listOf(rodrigo),
            conversas = listOf(r1, r2, marcRodrigo),
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
        )
        assertEquals(1, comCliente.bloqueados)
        val linha = comCliente.linhas.single()
        assertFalse(linha.marcador)
        assertEquals(listOf(r1.conversationId, r2.conversationId, marcRodrigo.conversationId), linha.conversationIds)
    }

    @Test
    fun `visit and conversation dates include year only when it differs from now`() {
        val silvio = cliente("Sílvio Prado", "(34) 99511-2233")
        val eduardo = cliente("Eduardo Neri", "(34) 99522-3344")
        val convSilvio = conversa("s1", "Sílvio Prado", silvio.id, at("11:00", "2025-12-15"), paused = true, pausedAt = at("08:50"))
        val visitanteAntigo = conversa("v1", "Otávio", null, at("11:00", "2025-12-15"))
        val horarios = listOf(
            visita(silvio.id, "14:00", "2025-12-15"),
            visita(eduardo.id, "09:30", "2027-01-05"),
        )

        val todos = montar(
            clientes = listOf(silvio, eduardo),
            conversas = listOf(convSilvio, visitanteAntigo),
            sessoes = emptyList(),
            horarios = horarios,
            filtro = FiltroClientes.TODOS,
        )
        assertEquals("Veio 15 dez 2025", todos.linhas.single { it.nome == "Sílvio Prado" }.data)
        assertEquals("Volta 5 jan 2027", todos.linhas.single { it.nome == "Eduardo Neri" }.data)

        val estranho = todos.queEscreveram.single { it.nome == "Otávio" }
        assertEquals("Escreveu 15 dez 2025", estranho.segundaLinha)

        val comVoce = montar(
            clientes = listOf(silvio),
            conversas = listOf(convSilvio),
            sessoes = emptyList(),
            horarios = horarios,
            filtro = FiltroClientes.COM_VOCE,
        )
        assertEquals("15 dez 2025", comVoce.linhas.single().data)

        // Virada de ano no dia seguinte (31/12/2026 -> 01/01/2027): "ontem" continua relativo; 30/12 leva ano.
        val primeiroJan = at("09:00", "2027-01-01")
        assertEquals("ontem", quandoEscreveu(at("18:00", "2026-12-31"), primeiroJan, zone))
        assertEquals("30 dez 2026", quandoEscreveu(at("18:00", "2026-12-30"), primeiroJan, zone))
    }

    @Test
    fun `search ignores NBSP, figure space and narrow NBSP only queries and matches collapsed spaces`() {
        val vazioNbsp = montar(busca = "\u00A0\u2007\u202F")
        assertEquals(48, vazioNbsp.linhas.size)
        assertEquals(3, vazioNbsp.queEscreveram.size)
        assertNull(vazioNbsp.resultados)
        assertNull(vazioNbsp.vazio)

        val espacosDuplos = montar(busca = "\u00A0André\u00A0\u00A0Souza\u202F")
        assertEquals(listOf("André Souza"), nomes(espacosDuplos))
        assertEquals("1 resultado em Todos", espacosDuplos.resultados)

        val soAcento = montar(busca = "\u0301")
        assertEquals(48, soAcento.linhas.size)
        assertNull(soAcento.resultados)
    }

    @Test
    fun `search finds provisional whatsapp client by client name and phone when display label differs`() {
        val provisorioAtivo = ClientEntity(
            id = "c-prov-ativo",
            name = "Contato 1",
            phone = "(34) 99877-1203",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val conversaAtiva = conversa("p1", "Amanda", provisorioAtivo.id, at("09:07"))
        val provisorioBloqueado = ClientEntity(
            id = "c-prov-bloq",
            name = "Contato Bloqueado",
            phone = "(34) 99102-7744",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val conversaBloqueada = conversa("p2", "wa:" + "7".repeat(20), provisorioBloqueado.id, at("08:30"), paused = true, blocked = true)
        val clientes = listOf(cliente("André Souza", "(34) 99811-2020"), provisorioAtivo, provisorioBloqueado)
        val conversas = listOf(conversaAtiva, conversaBloqueada)

        val porNomeAtivo = montar(clientes = clientes, conversas = conversas, sessoes = emptyList(), horarios = emptyList(), busca = "Contato 1")
        assertTrue(porNomeAtivo.linhas.isEmpty())
        assertEquals(listOf("Amanda"), porNomeAtivo.queEscreveram.map { it.nome })
        assertEquals("1 resultado em Todos", porNomeAtivo.resultados)

        val porTelefoneAtivo = montar(clientes = clientes, conversas = conversas, sessoes = emptyList(), horarios = emptyList(), busca = "+55 34 99877-1203")
        assertEquals(listOf("Amanda"), porTelefoneAtivo.queEscreveram.map { it.nome })

        val porNomeBloqueado = montar(
            clientes = clientes,
            conversas = conversas,
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
            busca = "Contato Bloqueado",
        )
        assertEquals(listOf("Contato"), nomes(porNomeBloqueado))
        assertEquals("1 resultado em Bloqueados", porNomeBloqueado.resultados)

        val porTelefoneBloqueado = montar(
            clientes = clientes,
            conversas = conversas,
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
            busca = "34991027744",
        )
        assertEquals(listOf("Contato"), nomes(porTelefoneBloqueado))

        // O rótulo técnico cru continua sem casar na busca.
        val porCodigoCru = montar(
            clientes = clientes,
            conversas = conversas,
            sessoes = emptyList(),
            horarios = emptyList(),
            filtro = FiltroClientes.BLOQUEADOS,
            busca = "wa:777",
        )
        assertTrue(porCodigoCru.linhas.isEmpty())
        assertEquals(VazioClientes.SEM_RESULTADO, porCodigoCru.vazio)
    }

    @Test
    fun `prepararClientesBase montar matches montarClientes across filters, queries, NBSP, accents, digits and erro`() {
        val clienteComNbsp = ClientEntity("c-nbsp", "Ana\u00A0Clara", "(34) 99612\u00A03456", null, true)
        val provisorioAtivo = ClientEntity("c-prov-nbsp", "Pedro\u202FAntônio", "(34) 99777-8899", "whatsapp", false)
        val conversaProv = conversa("pn1", "+55\u00A034\u00A099777-8899", provisorioAtivo.id, at("09:09"))
        val conversaClienteNbsp = conversa("cn1", "Ana\u00A0Trabalho", clienteComNbsp.id, at("08:30"), paused = true, pausedAt = at("08:30"))
        val todosClientes = elencoClientes + listOf(clienteComNbsp, provisorioAtivo)
        val todasConversas = elencoConversas + listOf(conversaProv, conversaClienteNbsp)
        val consultas = listOf(
            "",
            "   ",
            " \u00A0\u202F ",
            "joao\u00A0paulo",
            "JOÃO PAULO",
            "mae",
            "ana clara",
            "ana\u00A0trabalho",
            "pedro antonio",
            "34\u00A099612",
            "997778899",
            "+55 34 99877-1203",
            "99811",
            "a1",
            "wa:pn1",
            "inexistente",
        )

        for (erro in listOf(false, true)) {
            val base = prepararClientesBase(
                clients = todosClientes,
                bindings = todasConversas,
                sessions = elencoSessoes,
                appointments = elencoHorarios,
                now = now,
                zone = zone,
                erro = erro,
            )
            for (filtro in FiltroClientes.entries) {
                for (busca in consultas) {
                    val esperado = montarClientes(
                        clients = todosClientes,
                        bindings = todasConversas,
                        sessions = elencoSessoes,
                        appointments = elencoHorarios,
                        now = now,
                        zone = zone,
                        filtro = filtro,
                        busca = busca,
                        erro = erro,
                    )
                    assertEquals("erro=$erro filtro=$filtro busca=[$busca]", esperado, base.montar(filtro = filtro, busca = busca))
                }
            }
        }
    }

    @Test
    fun `prepararClientesBase supports repeated filter switches and empty datasets`() {
        val baseVazia = prepararClientesBase(
            clients = emptyList(),
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
        )
        for (filtro in FiltroClientes.entries) {
            assertEquals(
                montar(clientes = emptyList(), conversas = emptyList(), sessoes = emptyList(), horarios = emptyList(), filtro = filtro),
                baseVazia.montar(filtro = filtro),
            )
            assertEquals(
                montar(clientes = emptyList(), conversas = emptyList(), sessoes = emptyList(), horarios = emptyList(), filtro = filtro, busca = "ana"),
                baseVazia.montar(filtro = filtro, busca = "ana"),
            )
        }

        val base = prepararClientesBase(elencoClientes, elencoConversas, elencoSessoes, elencoHorarios, now, zone)
        val ordemAlternada = listOf(
            FiltroClientes.BLOQUEADOS,
            FiltroClientes.COM_VOCE,
            FiltroClientes.TODOS,
            FiltroClientes.BLOQUEADOS,
            FiltroClientes.TODOS,
        )
        for (filtro in ordemAlternada) {
            assertEquals(montar(filtro = filtro), base.montar(filtro = filtro))
        }
    }

    @Test
    fun `strangers with the same lastSeenAt sort by displayed name with pt-BR collation`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val mesmoInstante = at("09:00")
            val carlos = conversa("t1", "Carlos", null, mesmoInstante)
            val brunoMin = conversa("t2", "bruno", null, mesmoInstante)
            val atila = conversa("t3", "Átila", null, mesmoInstante)
            val tecnico = conversa("t4", "wa:" + "9".repeat(20), null, mesmoInstante)
            val zelia = conversa("t5", "Zélia", null, mesmoInstante)

            val m1 = montar(
                clientes = emptyList(),
                conversas = listOf(zelia, tecnico, carlos, brunoMin, atila),
                sessoes = emptyList(),
                horarios = emptyList(),
            )
            val m2 = montar(
                clientes = emptyList(),
                conversas = listOf(carlos, atila, zelia, tecnico, brunoMin),
                sessoes = emptyList(),
                horarios = emptyList(),
            )
            assertEquals(listOf("Átila", "bruno", "Carlos", "Contato", "Zélia"), m1.queEscreveram.map { it.nome })
            assertEquals(m1.queEscreveram.map { it.chave }, m2.queEscreveram.map { it.chave })
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `zwj-only labels become Contato while visible labels with zwj stay intact`() {
        val zwj = conversa("z1", "\u200D", null, at("09:05"))
        val zwjEspacos = conversa("z2", " \u200D ", null, at("09:04"))
        val zwjTecnico = conversa("z3", "\u200Dwa:" + "9".repeat(20), null, at("09:03"))
        val emojiComZwj = "\uD83D\uDC68\u200D\u2702\uFE0F"
        val barbeiro = conversa("z4", emojiComZwj, null, at("09:02"))
        val m = montar(
            clientes = emptyList(),
            conversas = listOf(zwj, zwjEspacos, zwjTecnico, barbeiro),
            sessoes = emptyList(),
            horarios = emptyList(),
        )
        assertEquals(listOf("Contato", "Contato", "Contato", emojiComZwj), m.queEscreveram.map { it.nome })
        val buscaContato = montar(
            clientes = emptyList(),
            conversas = listOf(zwj, zwjEspacos, zwjTecnico, barbeiro),
            sessoes = emptyList(),
            horarios = emptyList(),
            busca = "contato",
        )
        assertEquals(3, buscaContato.queEscreveram.size)
    }

    @Test
    fun `com voce single comparator preserves state rank and pt-BR name tie break across search and blocks`() {
        val cZelia = cliente("Zélia Alves", "(34) 99000-0001")
        val cAtila = cliente("Átila Dias", "(34) 99000-0002")
        val cBruno = cliente("bruno Costa", "(34) 99000-0003")
        val cBlocked = cliente("Aaron Bloqueado", "(34) 99000-0004")

        val bZelia = conversa("k1", "Zélia Alves", cZelia.id, at("08:00"), paused = true, pausedAt = 0L)
        val bAtila = conversa("k2", "Átila Dias", cAtila.id, at("08:00"), paused = true, pausedAt = 0L)
        val bBruno = conversa("k3", "bruno Costa", cBruno.id, at("08:00"), paused = true, pausedAt = 0L)
        val bBlocked = conversa("k4", "Aaron Bloqueado", cBlocked.id, at("08:00"), paused = true, pausedAt = 0L, blocked = true)
        val bVoltaCedo = conversa("k5", "Carlos Pausa", null, at("08:30"), paused = true, pausedAt = at("08:30"))
        val bVoltaTarde = conversa("k6", "Daniela Pausa", null, at("08:50"), paused = true, pausedAt = at("08:50"))
        val bPediu = conversa("k7", "Eduardo Pediu", null, at("09:05"))
        val sPediu = humana(bPediu, at("09:05"))

        val base = prepararClientesBase(
            clients = listOf(cZelia, cAtila, cBruno, cBlocked),
            bindings = listOf(bZelia, bVoltaTarde, bBruno, bBlocked, bVoltaCedo, bPediu, bAtila),
            sessions = listOf(sPediu),
            appointments = emptyList(),
            now = now,
            zone = zone,
        )

        val comVoce = base.montar(filtro = FiltroClientes.COM_VOCE)
        assertEquals(6, comVoce.comVoce)
        assertEquals(
            listOf("Eduardo Pediu", "Átila Dias", "bruno Costa", "Zélia Alves", "Carlos Pausa", "Daniela Pausa"),
            nomes(comVoce),
        )

        val buscaPausa = base.montar(filtro = FiltroClientes.COM_VOCE, busca = "pausa")
        assertEquals(listOf("Carlos Pausa", "Daniela Pausa"), nomes(buscaPausa))
        assertEquals("2 resultados em Com você", buscaPausa.resultados)
    }
}
