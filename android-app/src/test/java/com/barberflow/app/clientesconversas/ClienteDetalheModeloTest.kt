package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * O que a folha de detalhe de uma pessoa mostra e oferece (lógica pura). Elenco inventado do desenho; agora são 09:10 de
 * 20/12/2026 em São Paulo. Cada teste monta SÓ a linha da pessoa pelo [montarClientes] (como a tela faz) e pede o detalhe.
 */
class ClienteDetalheModeloTest {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private val now = at("09:10")

    private fun cliente(nome: String, phone: String = "", source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id = "c-" + nome.lowercase().replace(' ', '-'), name = nome, phone = phone, source = source, nameConfirmed = confirmado)

    private fun conversa(
        id: String,
        label: String,
        clientId: String?,
        lastSeenAt: Long = at("09:00"),
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
    ) = MessagingBindingEntity(
        conversationId = "wa:" + id.padEnd(64, '0'), displayLabel = label, clientId = clientId, paused = paused,
        lastSeenAt = lastSeenAt, blocked = blocked, invalidStreak = invalidStreak, pausedAt = pausedAt,
    )

    private fun humana(b: MessagingBindingEntity, updatedAt: Long) =
        ConversationSessionEntity(b.conversationId, b.clientId ?: "x", "HUMAN", null, null, null, null, false, updatedAt, "k")

    private fun visita(clientId: String, hhmm: String, day: String, status: String = "CONFIRMED") =
        AppointmentEntity("a-$clientId-$day", clientId, "p", "s", at(hhmm, day), at(hhmm, day) + 1_800_000L, status)

    private class Mundo(
        val clients: List<ClientEntity>,
        val bindings: List<MessagingBindingEntity>,
        val sessions: List<ConversationSessionEntity> = emptyList(),
        val appointments: List<AppointmentEntity> = emptyList(),
    )

    /** O detalhe da pessoa [nome], achada na lista Todos (ou na que a tem) como a tela acharia. */
    private fun detalhe(m: Mundo, nome: String, roboLigado: Boolean = true, quando: Long = now, robo: RoboAgora = if (roboLigado) RoboAgora.RESPONDE else RoboAgora.DESLIGADO): ClienteDetalheModelo {
        var linha: ClienteLinhaModelo? = null
        for (filtro in FiltroClientes.entries) {
            val modelo = montarClientes(m.clients, m.bindings, m.sessions, m.appointments, quando, zone, filtro)
            linha = (modelo.linhas + modelo.queEscreveram).firstOrNull { it.nome == nome }
            if (linha != null) break
        }
        return montarDetalhe(requireNotNull(linha) { "sem linha para $nome" }, m.clients, m.bindings, m.sessions, m.appointments, quando, zone, robo)
    }

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val brunoConversa = conversa("b1", "Bruno Lima", bruno.id, paused = true, pausedAt = at("08:58"))

    @Test
    fun `the sheet only says respondendo when the robot can really answer`() {
        val livre = Mundo(listOf(bruno), listOf(conversa("b1", "Bruno Lima", bruno.id)))
        assertEquals(ClientesTextos.STATUS_RESPONDE_TITULO, detalhe(livre, "Bruno Lima").status.titulo)
        val parado = detalhe(livre, "Bruno Lima", robo = RoboAgora.FALTA_PASSO).status
        assertEquals("O robô não está respondendo", parado.titulo)
        assertEquals("Veja o motivo no topo de Clientes.", parado.texto)
        assertEquals(PontoStatus.ESCURO, parado.ponto)
        assertEquals("Conferindo o robô…", detalhe(livre, "Bruno Lima", robo = RoboAgora.CONFERINDO).status.titulo)
        // Quem está com você: nada de "volta sozinho às 09:58" com o robô mudo, mas o Devolver continua lá.
        val comVoce = detalhe(Mundo(listOf(bruno), listOf(brunoConversa)), "Bruno Lima", robo = RoboAgora.FALTA_PASSO)
        assertEquals("O robô não está respondendo", comVoce.status.titulo)
        assertEquals("Quando o robô voltar, Bruno continua com você até 09:58", comVoce.status.quandoLigar)
        assertEquals(brunoConversa.conversationId, comVoce.devolverConversaId)
    }

    @Test
    fun `com voce detail says volta sozinho at 09 58 with devolver primary and bloquear`() {
        val d = detalhe(Mundo(listOf(bruno), listOf(brunoConversa), appointments = listOf(visita(bruno.id, "10:00", "2026-12-03"))), "Bruno Lima")
        assertEquals("Bruno Lima", d.nome)
        assertEquals(listOf("(34) 99702-3344 · Cadastrado por você", "Última visita 3 dez"), d.subtitulos)
        assertTrue(d.podeEditar)
        assertEquals(ClientesTextos.STATUS_COM_VOCE_TITULO, d.status.titulo)
        assertEquals("Você respondeu no WhatsApp, então o robô parou. Ele volta sozinho às 09:58.", d.status.texto)
        assertEquals(ConversaIcone.RELOGIO, d.status.icone)
        assertEquals(brunoConversa.conversationId, d.devolverConversaId)
        assertEquals(listOf(brunoConversa.conversationId), d.bloquearConversaIds)
        assertTrue(d.desbloquearConversaIds.isEmpty())
        assertEquals(listOf(BlocoWhatsApp.Item(brunoConversa.conversationId, "Bruno Lima", bloqueada = false)), (d.whatsapp as BlocoWhatsApp.Conversas).itens)
    }

    @Test
    fun `robot answering detail offers only bloquear`() {
        val andre = cliente("André Souza", "(34) 99811-2020")
        val b = conversa("a1", "André Souza", andre.id)
        val d = detalhe(Mundo(listOf(andre), listOf(b)), "André Souza")
        assertEquals(ClientesTextos.STATUS_RESPONDE_TITULO, d.status.titulo)
        assertEquals(ClientesTextos.STATUS_RESPONDE_TEXTO, d.status.texto)
        assertNull(d.devolverConversaId)
        assertEquals(listOf(b.conversationId), d.bloquearConversaIds)
        assertNull(d.jaTenhoConversaId)
    }

    @Test
    fun `barber request nobody answered never promises a return time and the owner reply does`() {
        val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
        val semResposta = conversa("f1", "Felipe Ramos", felipe.id, lastSeenAt = at("09:06"))
        val d = detalhe(Mundo(listOf(felipe), listOf(semResposta), listOf(humana(semResposta, at("09:06")))), "Felipe Ramos")
        assertEquals(ClientesTextos.STATUS_PEDIU_TITULO, d.status.titulo)
        assertEquals("O robô parou e espera você. Só volta quando você devolver.", d.status.texto)
        assertEquals(ConversaIcone.MAO, d.status.icone)
        assertEquals(semResposta.conversationId, d.devolverConversaId)

        // Quando o dono JÁ respondeu no WhatsApp a pausa tem hora, e mostrá-la é verdade.
        val respondida = semResposta.copy(paused = true, pausedAt = at("09:08"))
        val d2 = detalhe(Mundo(listOf(felipe), listOf(respondida), listOf(humana(respondida, at("09:06")))), "Felipe Ramos")
        assertTrue(d2.status.texto, d2.status.texto.contains("às 10:08"))
    }

    @Test
    fun `corrected conversation says so volta quando voce devolver and robot did not understand has its own text`() {
        val renato = cliente("Renato Dias", "(34) 99360-4410")
        val corrigida = conversa("r1", "Renato Dias", renato.id, paused = true, pausedAt = 0L)
        val d = detalhe(Mundo(listOf(renato), listOf(corrigida)), "Renato Dias")
        assertEquals(ClientesTextos.STATUS_COM_VOCE_TITULO, d.status.titulo)
        assertEquals(ClientesTextos.STATUS_COM_VOCE_SEM_PRAZO_TEXTO, d.status.texto)
        assertTrue(d.status.texto.contains("Só volta quando você devolver"))
        assertEquals(corrigida.conversationId, d.devolverConversaId)

        val lucas = cliente("Lucas Andrade", "(34) 99450-7781")
        val travada = conversa("l1", "Lucas Andrade", lucas.id, paused = true, pausedAt = at("08:51"), invalidStreak = 3)
        val d2 = detalhe(Mundo(listOf(lucas), listOf(travada)), "Lucas Andrade")
        assertEquals(ClientesTextos.ROBO_NAO_ENTENDEU, d2.status.titulo)
        assertEquals(ClientesTextos.statusNaoEntendeuTexto("09:51"), d2.status.texto)
        assertEquals(ConversaIcone.INTERROGACAO, d2.status.icone)
        assertEquals(travada.conversationId, d2.devolverConversaId)
    }

    @Test
    fun `blocked detail offers desbloquear and no bloquear`() {
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val b = conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true)
        val d = detalhe(Mundo(listOf(rodrigo), listOf(b)), "Rodrigo Alves")
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TITULO, d.status.titulo)
        assertEquals(listOf(b.conversationId), d.desbloquearConversaIds)
        assertTrue(d.bloquearConversaIds.isEmpty())
        assertNull(d.devolverConversaId)
    }

    @Test
    fun `a person with a blocked conversation and an active one can unblock the blocked one`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val ativa = conversa("m1", "Marcos Silva", marcos.id)
        val bloqueada = conversa("m2", "Marcos", marcos.id, blocked = true, paused = true)
        val d = detalhe(Mundo(listOf(marcos), listOf(ativa, bloqueada)), "Marcos Silva")
        // O robô continua respondendo a ativa; o dono precisa poder desbloquear a outra pelo id que está em conversationIds.
        assertEquals(listOf(bloqueada.conversationId), d.desbloquearConversaIds)
        assertEquals(listOf(ativa.conversationId), d.bloquearConversaIds)
        val itens = (d.whatsapp as BlocoWhatsApp.Conversas).itens
        assertEquals(listOf(ativa.conversationId, bloqueada.conversationId), itens.map { it.id })
        assertEquals(listOf(false, true), itens.map { it.bloqueada })
    }

    @Test
    fun `blocked text tells the truth when unblocking brings back two conversations`() {
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        // Uma conversa só: desbloquear volta a responder na próxima mensagem (texto de sempre).
        val uma = detalhe(Mundo(listOf(rodrigo), listOf(conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true))), "Rodrigo Alves")
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TEXTO, uma.status.texto)
        assertFalse(uma.desbloquearPedeConfirmacao)

        // Duas bloqueadas do mesmo cliente: desbloquear traz as DUAS de volta e o robô não responde até o dono corrigir.
        val duas = detalhe(
            Mundo(
                listOf(rodrigo),
                listOf(
                    conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true),
                    conversa("d2", "Rodrigo", rodrigo.id, blocked = true, paused = true),
                ),
            ),
            "Rodrigo Alves",
        )
        assertEquals(
            "Se desbloquear, as 2 conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde.",
            duas.status.texto,
        )
        assertFalse("sem conversa ativa, nada para parar: não pede confirmação", duas.desbloquearPedeConfirmacao)
    }

    @Test
    fun `unblocking asks first only when the person also has an active conversation`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val mista = detalhe(
            Mundo(
                listOf(marcos),
                listOf(conversa("m1", "Marcos Silva", marcos.id), conversa("m2", "Marcos", marcos.id, blocked = true, paused = true)),
            ),
            "Marcos Silva",
        )
        assertTrue(mista.desbloquearPedeConfirmacao)

        val soAtiva = detalhe(Mundo(listOf(marcos), listOf(conversa("m1", "Marcos Silva", marcos.id))), "Marcos Silva")
        assertFalse(soAtiva.desbloquearPedeConfirmacao)

        // O marcador de "bloquear antes de escrever" não é conversa: apagá-lo não faz o robô parar em nada.
        val diego = contato("Diego Costa", "Diego Costa")
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:${diego.id}"), displayLabel = "Diego Costa", clientId = diego.id, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        assertFalse(detalhe(Mundo(listOf(diego), listOf(marcador)), "Diego Costa").desbloquearPedeConfirmacao)
    }

    @Test
    fun `a marker plus an active conversation of the same client unblocks without asking`() {
        // O marcador não é conversa de verdade: apagá-lo não muda nada para a conversa ativa. Sem este caso, trocar
        // "bloqueada de verdade" por "qualquer bloqueada" no cálculo passava em todos os outros testes.
        val diego = contato("Diego Costa", "Diego Costa")
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:${diego.id}"), displayLabel = "Diego Costa", clientId = diego.id, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        val ativa = conversa("d1", "Diego Costa", diego.id)
        val d = detalhe(Mundo(listOf(diego), listOf(marcador, ativa)), "Diego Costa")
        assertEquals("o marcador continua sendo oferecido para desbloquear", listOf(marcador.conversationId), d.desbloquearConversaIds)
        assertFalse(d.desbloquearPedeConfirmacao)
    }

    @Test
    fun `two active conversations show two lines each with corrigir and bloquear blocks both`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val a = conversa("m1", "Marcos", marcos.id, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos.id, paused = true)
        val d = detalhe(Mundo(listOf(marcos), listOf(a, b)), "Marcos Silva")
        assertEquals(ClientesTextos.DUAS_CONVERSAS, d.status.titulo)
        assertEquals(ClientesTextos.STATUS_DUAS_TEXTO, d.status.texto)
        assertEquals(ConversaIcone.BALOES, d.status.icone)
        assertNull("com duas conversas não há Devolver: a conversa de outra pessoa não pode voltar", d.devolverConversaId)
        assertEquals(setOf(a.conversationId, b.conversationId), d.bloquearConversaIds.toSet())
        val itens = (d.whatsapp as BlocoWhatsApp.Conversas).itens
        assertEquals(setOf("Marcos", "Marcos Silva"), itens.map { it.nomeNoWhatsApp }.toSet())
    }

    @Test
    fun `not a client with a conversation offers ja tenho and bloquear and says when it wrote`() {
        val estranho = conversa("e1", "+55 34 99877-1203", null, lastSeenAt = at("09:05"))
        val d = detalhe(Mundo(emptyList(), listOf(estranho)), "+55 34 99877-1203", quando = at("09:10"))
        assertFalse(d.podeEditar)
        assertEquals(listOf("Escreveu há 5 min · não é cliente"), d.subtitulos)
        assertEquals(ClientesTextos.STATUS_RESPONDE_TITULO, d.status.titulo)
        assertEquals(ClientesTextos.STATUS_RESPONDE_NOVO_TEXTO, d.status.texto)
        assertEquals(estranho.conversationId, d.jaTenhoConversaId)
        assertEquals(listOf(estranho.conversationId), d.bloquearConversaIds)
        assertEquals(BlocoWhatsApp.Nenhum, d.whatsapp)
    }

    @Test
    fun `thiago com voce not a client says escreveu as 08 40 and volta as 09 40 and still offers devolver`() {
        val thiago = conversa("t1", "Thiago", null, lastSeenAt = at("08:40"), paused = true, pausedAt = at("08:40"))
        val d = detalhe(Mundo(emptyList(), listOf(thiago)), "Thiago")
        assertEquals(listOf("Escreveu às 08:40 · não é cliente"), d.subtitulos)
        assertEquals("Você respondeu no WhatsApp. O robô volta sozinho às 09:40.", d.status.texto)
        assertEquals(thiago.conversationId, d.devolverConversaId)
        assertEquals(thiago.conversationId, d.jaTenhoConversaId)
        assertEquals(listOf(thiago.conversationId), d.bloquearConversaIds)
    }

    @Test
    fun `robot off for everyone changes the status but not blocked and tells com voce when it returns`() {
        val andre = cliente("André Souza", "(34) 99811-2020")
        val dAndre = detalhe(Mundo(listOf(andre), listOf(conversa("a1", "André Souza", andre.id))), "André Souza", roboLigado = false)
        assertEquals(ClientesTextos.ROBO_DESLIGADO, dAndre.status.titulo)
        assertEquals(ClientesTextos.STATUS_DESLIGADO_TEXTO, dAndre.status.texto)
        assertNull(dAndre.status.quandoLigar)
        assertEquals("continua podendo bloquear", 1, dAndre.bloquearConversaIds.size)

        val dBruno = detalhe(Mundo(listOf(bruno), listOf(brunoConversa)), "Bruno Lima", roboLigado = false)
        assertEquals(ClientesTextos.ROBO_DESLIGADO, dBruno.status.titulo)
        assertEquals("Quando ligar, Bruno continua com você até 09:58", dBruno.status.quandoLigar)
        assertEquals("Devolver continua valendo", brunoConversa.conversationId, dBruno.devolverConversaId)

        val rodrigo = cliente("Rodrigo Alves")
        val dRodrigo = detalhe(
            Mundo(listOf(rodrigo), listOf(conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true))),
            "Rodrigo Alves", roboLigado = false,
        )
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TITULO, dRodrigo.status.titulo)
        assertEquals(1, dRodrigo.desbloquearConversaIds.size)
    }

    // ---- Quem nunca escreveu ----------------------------------------------------------------------------------------

    private fun contato(nome: String, wa: String?, phone: String = "(34) 99654-7788", apelido: String? = null) =
        cliente(nome, phone, source = encodeOrigem(OrigemCliente.Contatos(wa, apelido)))

    @Test
    fun `contact client that never wrote shows both names and offers bloquear before writing`() {
        val diego = contato("Diego Costa", "Diego Costa")
        val d = detalhe(Mundo(listOf(diego), emptyList()), "Diego Costa")
        assertEquals(listOf("(34) 99654-7788 · Trazido dos contatos", "Ainda não veio"), d.subtitulos)
        assertEquals(ClientesTextos.STATUS_AINDA_NAO_TITULO, d.status.titulo)
        assertEquals(ClientesTextos.STATUS_AINDA_NAO_TEXTO, d.status.texto)
        val bloco = d.whatsapp as BlocoWhatsApp.LadoALado
        assertEquals("Diego Costa", bloco.nomeNoApp)
        assertEquals("Diego Costa", bloco.nomeNoWhatsApp)
        assertEquals(ClientesTextos.RECONHECE_PELO_NOME, bloco.dica)
        assertEquals(BloquearAntes(diego.id, "Diego Costa", repetido = false), d.bloquearAntes)
        assertNull(d.dicaSemConversa)
        assertTrue(d.bloquearConversaIds.isEmpty())
    }

    @Test
    fun `bloquear before writing is off when another person has the same name`() {
        val diego = contato("Diego Costa", "Diego Costa")
        val outro = contato("Rafael", "Rafael")
        val outroRafael = contato("Rafael Dois", "rafael ")
        // Outro contato trazido com o mesmo nome no WhatsApp (maiúscula e espaço não diferenciam).
        val d = detalhe(Mundo(listOf(diego, outro, outroRafael), emptyList()), "Rafael Dois")
        assertEquals(BloquearAntes(outroRafael.id, "rafael", repetido = true), d.bloquearAntes)

        // Uma conversa de OUTRA pessoa com esse nome também repete.
        val estranho = conversa("x1", "Diego Costa", null)
        val d2 = detalhe(Mundo(listOf(diego), listOf(estranho)), "Diego Costa")
        assertEquals(true, d2.bloquearAntes?.repetido)

        // Contato sem nome pendente (nome repetido na hora de trazer): nunca dá para bloquear por nome.
        val semNome = contato("Rafael", null)
        val d3 = detalhe(Mundo(listOf(semNome), emptyList()), "Rafael")
        assertEquals(true, d3.bloquearAntes?.repetido)
        assertNull((d3.whatsapp as BlocoWhatsApp.LadoALado).nomeNoWhatsApp)
    }

    @Test
    fun `client registered by hand that never wrote has no bloquear and shows the hint`() {
        val manual = cliente("Paulo Freitas", "(34) 99100-0099")
        val d = detalhe(Mundo(listOf(manual), emptyList()), "Paulo Freitas")
        assertNull(d.bloquearAntes)
        assertEquals(ClientesTextos.DICA_SEM_CONVERSA, d.dicaSemConversa)
        assertEquals(BlocoWhatsApp.Nenhum, d.whatsapp)
        assertEquals(listOf("(34) 99100-0099 · Cadastrado por você", "Ainda não veio"), d.subtitulos)
    }

    @Test
    fun `a placeholder marker is blocked without writing and unblock deletes it by id`() {
        val diego = contato("Diego Costa", "Diego Costa")
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:${diego.id}"), displayLabel = "Diego Costa", clientId = diego.id, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        val d = detalhe(Mundo(listOf(diego), listOf(marcador)), "Diego Costa")
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TITULO, d.status.titulo)
        assertEquals(listOf(marcador.conversationId), d.desbloquearConversaIds)
        assertTrue(d.bloquearConversaIds.isEmpty())
        assertNull("marcador ainda não é conversa", d.bloquearAntes)
        assertTrue(d.whatsapp is BlocoWhatsApp.LadoALado)
        assertNull(d.devolverConversaId)
    }

    @Test
    fun `future appointments do not change the last visit line`() {
        val d = detalhe(
            Mundo(listOf(bruno), listOf(brunoConversa), appointments = listOf(visita(bruno.id, "10:00", "2026-12-22"))),
            "Bruno Lima",
        )
        assertEquals("Ainda não veio", d.subtitulos[1])
        assertNotNull(d.devolverConversaId)
    }

    @Test
    fun `candidates for another client leave out the provisional robot client and keep the others sorted`() {
        val provisorio = cliente("Gustavo Reis", source = "whatsapp", confirmado = false)
        val andre = cliente("André Souza")
        val bruno2 = cliente("Bruno Lima")
        val conversaProv = conversa("g1", "Gustavo", provisorio.id)
        val candidatos = candidatosDeCliente(listOf(bruno2, provisorio, andre), listOf(conversaProv))
        assertEquals(listOf("André Souza", "Bruno Lima"), candidatos.map { it.name })
        // O provisório SEM conversa continua cliente (ninguém some).
        assertEquals(3, candidatosDeCliente(listOf(bruno2, provisorio, andre), emptyList()).size)
    }

    @Test
    fun `phone number without letters is not cut at the first space in status sentences`() {
        assertEquals("+55 34 99877-1203", primeiroNomeDe("+55 34 99877-1203"))
        assertEquals("(34) 99877-1203", primeiroNomeDe("  (34) 99877-1203  "))
        assertEquals("Bruno", primeiroNomeDe("Bruno Lima"))
        assertEquals("André", primeiroNomeDe("  André Souza "))

        val tel = "+55 34 99877-1203"
        val pausada = conversa("p1", tel, null, lastSeenAt = at("08:58"), paused = true, pausedAt = at("08:58"))
        val dPausada = detalhe(Mundo(emptyList(), listOf(pausada)), tel, roboLigado = false)
        assertEquals("Quando ligar, +55 34 99877-1203 continua com você até 09:58", dPausada.status.quandoLigar)

        val modeloErro = montarClientes(emptyList(), listOf(pausada), emptyList(), emptyList(), now, zone, FiltroClientes.TODOS, erro = true)
        val linhaErro = (modeloErro.linhas + modeloErro.queEscreveram).single { it.nome == tel }
        val dErro = montarDetalhe(
            linhaErro, emptyList(), listOf(pausada), emptyList(), emptyList(), now, zone,
            robo = RoboAgora.DESLIGADO, conversasLidas = false,
        )
        assertEquals("Não deu para conferir a conversa de +55 34 99877-1203 agora", dErro.status.quandoLigar)
    }

    @Test
    fun `barber request with robot off or missing step says the client is waiting for you`() {
        val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
        val c = conversa("f1", "Felipe Ramos", felipe.id, lastSeenAt = at("09:06"))
        val mundo = Mundo(listOf(felipe), listOf(c), listOf(humana(c, at("09:06"))))

        val desligado = detalhe(mundo, "Felipe Ramos", robo = RoboAgora.DESLIGADO)
        assertEquals(ClientesTextos.ROBO_DESLIGADO, desligado.status.titulo)
        assertEquals(ClientesTextos.STATUS_DESLIGADO_TEXTO, desligado.status.texto)
        assertEquals("Felipe pediu atendimento e espera você.", desligado.status.quandoLigar)
        assertEquals(c.conversationId, desligado.devolverConversaId)

        val faltaPasso = detalhe(mundo, "Felipe Ramos", robo = RoboAgora.FALTA_PASSO)
        assertEquals(ClientesTextos.STATUS_PARADO_TITULO, faltaPasso.status.titulo)
        assertEquals(ClientesTextos.STATUS_PARADO_TEXTO, faltaPasso.status.texto)
        assertEquals("Felipe pediu atendimento e espera você.", faltaPasso.status.quandoLigar)
        assertEquals(c.conversationId, faltaPasso.devolverConversaId)
    }

    @Test
    fun `two active conversations with robot off or missing step warn until resolved in corrigir`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val m1 = conversa("m1", "Marcos", marcos.id, paused = true)
        val m2 = conversa("m2", "Marcos Silva", marcos.id, paused = true)
        val mundo = Mundo(listOf(marcos), listOf(m1, m2))

        val desligado = detalhe(mundo, "Marcos Silva", robo = RoboAgora.DESLIGADO)
        assertEquals(ClientesTextos.ROBO_DESLIGADO, desligado.status.titulo)
        assertEquals(ClientesTextos.STATUS_DESLIGADO_TEXTO, desligado.status.texto)
        assertEquals(
            "Quando ligar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            desligado.status.quandoLigar,
        )
        assertNull(desligado.devolverConversaId)
        assertEquals(setOf(m1.conversationId, m2.conversationId), desligado.bloquearConversaIds.toSet())
        assertEquals(2, (desligado.whatsapp as BlocoWhatsApp.Conversas).itens.size)

        val faltaPasso = detalhe(mundo, "Marcos Silva", robo = RoboAgora.FALTA_PASSO)
        assertEquals(ClientesTextos.STATUS_PARADO_TITULO, faltaPasso.status.titulo)
        assertEquals(ClientesTextos.STATUS_PARADO_TEXTO, faltaPasso.status.texto)
        assertEquals(
            "Quando o robô voltar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            faltaPasso.status.quandoLigar,
        )
        assertNull(faltaPasso.devolverConversaId)
        assertEquals(setOf(m1.conversationId, m2.conversationId), faltaPasso.bloquearConversaIds.toSet())
        assertEquals(2, (faltaPasso.whatsapp as BlocoWhatsApp.Conversas).itens.size)

        // Controle: sem leitura das conversas (conversasLidas = false) continua dizendo que não conferiu.
        val modeloErro = montarClientes(listOf(marcos), listOf(m1, m2), emptyList(), emptyList(), now, zone, FiltroClientes.TODOS, erro = true)
        val linhaErro = (modeloErro.linhas + modeloErro.queEscreveram).single { it.nome == "Marcos Silva" }
        val dErro = montarDetalhe(
            linhaErro, listOf(marcos), listOf(m1, m2), emptyList(), emptyList(), now, zone,
            robo = RoboAgora.DESLIGADO, conversasLidas = false,
        )
        assertEquals(ClientesTextos.conversaNaoConferida("Marcos"), dErro.status.quandoLigar)
    }

    @Test
    fun `blocked detail with robot stopped says it replies when working again and keeps other states unchanged`() {
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val umaBloqueada = Mundo(listOf(rodrigo), listOf(conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true)))
        val esperadoParado = "O robô não responde esta pessoa. Se desbloquear, ele responde quando voltar a funcionar."

        for (robo in listOf(RoboAgora.DESLIGADO, RoboAgora.FALTA_PASSO)) {
            assertEquals(esperadoParado, detalhe(umaBloqueada, "Rodrigo Alves", robo = robo).status.texto)
        }
        for (robo in listOf(RoboAgora.RESPONDE, RoboAgora.CONFERINDO)) {
            assertEquals(ClientesTextos.STATUS_BLOQUEADO_TEXTO, detalhe(umaBloqueada, "Rodrigo Alves", robo = robo).status.texto)
        }

        // Marcador de bloqueio antes de escrever (BloqueadoSemEscrever) segue a mesma regra.
        val diego = contato("Diego Costa", "Diego Costa")
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:${diego.id}"), displayLabel = "Diego Costa", clientId = diego.id, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        val semEscrever = Mundo(listOf(diego), listOf(marcador))
        for (robo in listOf(RoboAgora.DESLIGADO, RoboAgora.FALTA_PASSO)) {
            assertEquals(esperadoParado, detalhe(semEscrever, "Diego Costa", robo = robo).status.texto)
        }
        for (robo in listOf(RoboAgora.RESPONDE, RoboAgora.CONFERINDO)) {
            assertEquals(ClientesTextos.STATUS_BLOQUEADO_TEXTO, detalhe(semEscrever, "Diego Costa", robo = robo).status.texto)
        }

        // Duas conversas bloqueadas não mudam, mesmo com o robô parado.
        val duasBloqueadas = Mundo(
            listOf(rodrigo),
            listOf(
                conversa("d1", "Rodrigo Alves", rodrigo.id, blocked = true, paused = true),
                conversa("d2", "Rodrigo", rodrigo.id, blocked = true, paused = true),
            ),
        )
        val esperadoDuas = "Se desbloquear, as 2 conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde."
        for (robo in listOf(RoboAgora.DESLIGADO, RoboAgora.FALTA_PASSO)) {
            assertEquals(esperadoDuas, detalhe(duasBloqueadas, "Rodrigo Alves", robo = robo).status.texto)
        }
    }

    @Test
    fun `merged marker with blocked real conversation is included in unblock ids and never counted in conversation texts`() {
        // Sem cliente: conversa real bloqueada + marcador com o mesmo nome.
        val convCaio = conversa("c1", "Caio", null, lastSeenAt = at("08:50"), paused = true, blocked = true)
        val marcCaio = MessagingBindingEntity(
            conversationId = preBlockId("k-caio"), displayLabel = "Caio", clientId = null, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        val dSemCliente = detalhe(Mundo(emptyList(), listOf(convCaio, marcCaio)), "Caio")
        assertEquals(listOf(convCaio.conversationId, marcCaio.conversationId), dSemCliente.desbloquearConversaIds)
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TEXTO, dSemCliente.status.texto)
        assertFalse(dSemCliente.desbloquearPedeConfirmacao)
        assertEquals(listOf("Escreveu há 20 min · não é cliente"), dSemCliente.subtitulos)

        // Cliente confirmado com 1 conversa bloqueada + marcador sem cliente: texto de 1 conversa, NO WHATSAPP sem o marcador.
        val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
        val convRodrigo = conversa("d1", "Rodrigo", rodrigo.id, paused = true, blocked = true)
        val marcRodrigo = MessagingBindingEntity(
            conversationId = preBlockId("k-rodrigo"), displayLabel = "Rodrigo", clientId = null, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        val dCliente = detalhe(Mundo(listOf(rodrigo), listOf(convRodrigo, marcRodrigo)), "Rodrigo Alves")
        assertEquals(listOf(convRodrigo.conversationId, marcRodrigo.conversationId), dCliente.desbloquearConversaIds)
        assertEquals(ClientesTextos.STATUS_BLOQUEADO_TEXTO, dCliente.status.texto)
        assertEquals(listOf(convRodrigo.conversationId), (dCliente.whatsapp as BlocoWhatsApp.Conversas).itens.map { it.id })

        // Cliente confirmado com 2 conversas bloqueadas de nomes diferentes + marcador: diz "as 2 conversas", nunca "as 3".
        val convRodrigo2 = conversa("d2", "Rodrigo Trabalho", rodrigo.id, paused = true, blocked = true)
        val dDuas = detalhe(Mundo(listOf(rodrigo), listOf(convRodrigo, convRodrigo2, marcRodrigo)), "Rodrigo Alves")
        assertEquals(listOf(convRodrigo.conversationId, convRodrigo2.conversationId, marcRodrigo.conversationId), dDuas.desbloquearConversaIds)
        assertEquals(
            "Se desbloquear, as 2 conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde.",
            dDuas.status.texto,
        )
    }

    @Test
    fun `detail subtitle includes year when last visit or non-client message is in another year`() {
        val silvio = cliente("Sílvio Prado", "(34) 99511-2233")
        val mundoPassado = Mundo(
            clients = listOf(silvio),
            bindings = listOf(conversa("s1", "Sílvio Prado", silvio.id)),
            appointments = listOf(visita(silvio.id, "14:00", "2025-12-15")),
        )
        assertEquals(
            listOf("(34) 99511-2233 · Cadastrado por você", "Última visita 15 dez 2025"),
            detalhe(mundoPassado, "Sílvio Prado").subtitulos,
        )

        val visitanteAntigo = conversa("v1", "Otávio", null, lastSeenAt = at("11:00", "2025-12-15"))
        assertEquals(
            listOf("Escreveu em 15 dez 2025 · não é cliente"),
            detalhe(Mundo(emptyList(), listOf(visitanteAntigo)), "Otávio").subtitulos,
        )
    }

    @Test
    fun `barber request already answered by owner says you replied on whatsapp instead of if nobody answers`() {
        val henrique = cliente("Henrique Prado", "(34) 99540-2211")
        val conversaHenrique = conversa("h1", "Henrique Prado", henrique.id, lastSeenAt = at("09:06"))
        val sessao = humana(conversaHenrique, at("09:06"))

        val semResposta = detalhe(Mundo(listOf(henrique), listOf(conversaHenrique), listOf(sessao)), "Henrique Prado")
        assertEquals("O robô parou e espera você. Só volta quando você devolver.", semResposta.status.texto)

        val respondida = conversaHenrique.copy(paused = true, pausedAt = at("09:10"))
        val comResposta = detalhe(Mundo(listOf(henrique), listOf(respondida), listOf(sessao)), "Henrique Prado")
        assertEquals(ClientesTextos.STATUS_PEDIU_TITULO, comResposta.status.titulo)
        assertEquals(
            "Você respondeu no WhatsApp, então o robô parou. Ele volta sozinho às 10:10.",
            comResposta.status.texto,
        )
        assertFalse(comResposta.status.texto.contains("Se ninguém responder"))
    }

    @Test
    fun `non-client in com voce with zero lastSeenAt shows antes instead of epoch hour 21 00`() {
        val corrigidaSemHora = conversa("z1", "Visitante Sem Hora", null, lastSeenAt = 0L, paused = true, pausedAt = 0L)
        val dCorrigida = detalhe(Mundo(emptyList(), listOf(corrigidaSemHora)), "Visitante Sem Hora")
        assertEquals(listOf("Escreveu antes · não é cliente"), dCorrigida.subtitulos)
        assertFalse(dCorrigida.subtitulos.single().contains("21:00"))

        val pedidoSemHora = conversa("z2", "Pedido Sem Hora", null, lastSeenAt = 0L, paused = false, pausedAt = 0L)
        val dPedido = detalhe(
            Mundo(emptyList(), listOf(pedidoSemHora), listOf(humana(pedidoSemHora, at("09:06")))),
            "Pedido Sem Hora",
        )
        assertEquals(listOf("Escreveu antes · não é cliente"), dPedido.subtitulos)
        assertFalse(dPedido.subtitulos.single().contains("21:00"))
    }
}
