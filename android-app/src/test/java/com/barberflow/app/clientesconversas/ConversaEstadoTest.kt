package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.pauseExpired
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * O estado de cada conversa que a tela Clientes mostra. Elenco inventado do desenho (agora são 09:10 em São Paulo):
 * Bruno respondeu às 08:58, Renato foi corrigido, Lucas bateu no anti-laço às 08:51, Marcos tem 2 conversas, Thiago
 * escreveu às 08:40 e não é cliente, Felipe pediu o barbeiro às 09:06.
 */
class ConversaEstadoTest {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private fun at(hhmm: String): Long =
        LocalDateTime.parse("2026-12-20T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private val now = at("09:10")
    private val hour = 3_600_000L

    private fun binding(
        id: String,
        label: String,
        clientId: String?,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
        lastSeenAt: Long = at("09:00"),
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

    private fun humanSession(b: MessagingBindingEntity, updatedAt: Long, paused: Boolean = false) =
        ConversationSessionEntity(b.conversationId, b.clientId ?: "x", "HUMAN", null, null, null, null, paused, updatedAt, "k")

    private fun estado(
        b: MessagingBindingEntity?,
        session: ConversationSessionEntity? = null,
        shared: Set<String> = emptySet(),
        at: Long = now,
        roboLigado: Boolean = true,
    ) = estadoDaConversa(b, session, shared, at, roboLigado)

    private val bruno get() = binding("b1", "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58"))
    private val renato get() = binding("b2", "Renato Dias", "c-renato", paused = true, pausedAt = 0L)
    private val lucas get() = binding("b3", "Lucas Andrade", "c-lucas", paused = true, pausedAt = at("08:51"), invalidStreak = 3)
    private val thiago get() = binding("b4", "Thiago", null, paused = true, pausedAt = at("08:40"))
    private val andre get() = binding("b5", "André Souza", "c-andre")
    private val felipe get() = binding("b6", "Felipe Ramos", "c-felipe")
    private val rodrigo get() = binding("b7", "Rodrigo Alves", "c-rodrigo", paused = true, blocked = true)
    private val marcosA get() = binding("b8", "Marcos", "c-marcos", paused = true, pausedAt = at("08:30"))
    private val marcosB get() = binding("b9", "Marcos Silva", "c-marcos")

    @Test
    fun `owner reply shows volta sozinho at pausedAt plus one hour`() {
        val e = estado(bruno)
        assertEquals(ConversaEstado.ComVoceRespondeu(at("09:58")), e)
        assertEquals("Volta sozinho às 09:58", e.linhaDeVolta(zone))
        assertEquals("Você respondeu", e.seloComVoce())
        assertEquals("Com você · volta 09:58", e.seloTodos(zone))
        assertEquals(ConversaIcone.RELOGIO, e.icone)
        assertTrue(e.estaComVoce)
        // Quem não é cliente (Thiago) tem o mesmo estado: o robô não precisa de cadastro para pausar.
        assertEquals(ConversaEstado.ComVoceRespondeu(at("09:40")), estado(thiago))
        assertEquals("Volta sozinho às 09:40", estado(thiago).linhaDeVolta(zone))
    }

    @Test
    fun `pausedAt zero shows so volta quando voce devolver`() {
        val e = estado(renato)
        assertEquals(ConversaEstado.ComVoceCorrigiu, e)
        assertEquals("Só volta quando você devolver", e.linhaDeVolta(zone))
        assertEquals("Você corrigiu a conversa", e.seloComVoce())
        assertEquals("Com você", e.seloTodos(zone))
        assertEquals(ConversaIcone.RELOGIO, e.icone)
        assertTrue(e.estaComVoce)
        // Mesmo muito tempo depois, a pausa sem hora nunca expira (é o que o robô de verdade faz).
        assertEquals(ConversaEstado.ComVoceCorrigiu, estado(renato, at = now + 400 * 24 * hour))
    }

    @Test
    fun `loop breaker shows o robo nao entendeu with return time`() {
        val e = estado(lucas)
        assertEquals(ConversaEstado.NaoEntendeu(at("09:51")), e)
        assertEquals("O robô não entendeu", e.seloComVoce())
        assertEquals("O robô não entendeu", e.seloTodos(zone))
        assertEquals("Volta sozinho às 09:51", e.linhaDeVolta(zone))
        assertEquals(ConversaIcone.INTERROGACAO, e.icone)
        assertTrue(e.estaComVoce)
        // O anti-laço sem hora (pausa gravada com pausedAt 0) não promete volta.
        val semHora = estado(lucas.copy(pausedAt = 0L))
        assertEquals(ConversaEstado.NaoEntendeu(null), semHora)
        assertEquals("Só volta quando você devolver", semHora.linhaDeVolta(zone))
    }

    @Test
    fun `shared client shows resolva em corrigir and never a time`() {
        val shared = setOf("c-marcos")
        val a = estado(marcosA, shared = shared)
        val b = estado(marcosB, shared = shared)
        assertEquals(ConversaEstado.DuasConversas, a)
        assertEquals(ConversaEstado.DuasConversas, b)
        assertEquals("Resolva em Corrigir", a.linhaDeVolta(zone))
        assertEquals("2 conversas neste cliente", a.seloComVoce())
        assertEquals("2 conversas neste cliente", a.seloTodos(zone))
        assertEquals(ConversaIcone.BALOES, a.icone)
        assertTrue(a.estaComVoce)
        assertFalse("nunca uma hora", a.linhaDeVolta(zone)!!.any { it.isDigit() })
        // Mesmo com o pedido do barbeiro ou o anti-laço na mesma conversa, o estado é um só: resolver o cadastro.
        val comPedido = estado(marcosB, humanSession(marcosB, at("09:06")), shared)
        assertEquals(ConversaEstado.DuasConversas, comPedido)
    }

    @Test
    fun `unanswered human limit pause never shows a return time`() {
        // Pedido do barbeiro sem resposta que bateu no limite: a pausa NUNCA expira, com ou sem pausedAt gravado.
        for (pausedAt in listOf(0L, at("09:06"))) {
            val b = binding("c1", "Felipe Ramos", "c-felipe", paused = true, pausedAt = pausedAt, invalidStreak = 3)
            val s = humanSession(b, at("09:06"))
            val e = estado(b, s)
            assertEquals(ConversaEstado.PediuBarbeiro(null), e)
            assertEquals("Só volta quando você devolver", e.linhaDeVolta(zone))
            assertFalse(e.linhaDeVolta(zone)!!.contains("às"))
            assertFalse(pauseExpired(b, now + 400 * 24 * hour, s))
            assertEquals(e, estado(b, s, at = now + 400 * 24 * hour))
        }
    }

    @Test
    fun `expired pause is shown as robot answering`() {
        val b = bruno
        // 1 ms antes da hora ainda é Com você; na hora exata o robô já volta (mesma regra do pauseExpired).
        assertEquals(ConversaEstado.ComVoceRespondeu(at("09:58")), estado(b, at = at("09:58") - 1))
        assertTrue(pauseExpired(b, at("09:58"), null))
        assertEquals(ConversaEstado.RoboResponde, estado(b, at = at("09:58")))
        assertEquals(ConversaEstado.RoboResponde, estado(b, at = at("12:00")))
        assertNull(ConversaEstado.RoboResponde.icone)
        assertNull(estado(b, at = at("12:00")).linhaDeVolta(zone))
        assertFalse(estado(b, at = at("12:00")).estaComVoce)
        // O mesmo para o anti-laço (Lucas): depois da hora volta ao robô.
        assertEquals(ConversaEstado.RoboResponde, estado(lucas, at = at("09:51")))
        // E robô ligado de verdade, sem pausa nenhuma, é só "o robô responde".
        assertEquals(ConversaEstado.RoboResponde, estado(andre))
    }

    @Test
    fun `robot off for everyone keeps blocked as blocked and tells when com voce returns`() {
        // Bloqueado continua Bloqueado; o marcador continua "sem escrever"; quem nunca escreveu não muda.
        assertEquals(ConversaEstado.Bloqueado, estado(rodrigo, roboLigado = false))
        val marcador = binding("d1", "Distribuidora Gelo", null, paused = true, blocked = true, lastSeenAt = 0L)
        assertEquals(ConversaEstado.BloqueadoSemEscrever, estado(marcador, roboLigado = false))
        assertEquals(ConversaEstado.AindaNaoEscreveu, estado(null, roboLigado = false))

        // Bruno: continua com você até 09:58.
        val brunoOff = estado(bruno, roboLigado = false) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(ConversaEstado.ComVoceRespondeu(at("09:58")), brunoOff.debaixo)
        assertEquals(QuandoLigar.ContinuaComVoce(at("09:58")), brunoOff.quandoLigar)
        assertEquals("Quando ligar, Bruno continua com você até 09:58", brunoOff.linhaQuandoLigar("Bruno", zone))
        assertEquals("Robô desligado para todos", ClientesTextos.ROBO_DESLIGADO)
        // A linha da lista ignora a chave geral: é a mesma de quando o robô está ligado (telas 01 e 01b).
        assertEquals("Com você · volta 09:58", brunoOff.seloTodos(zone))
        assertTrue(brunoOff.estaComVoce)

        // Se a hora já passou, o texto diz que já volta ao robô.
        val vencido = estado(bruno, at = at("10:30"), roboLigado = false) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(ConversaEstado.RoboResponde, vencido.debaixo)
        assertEquals(QuandoLigar.JaVoltaAoRobo, vencido.quandoLigar)
        assertEquals("Quando ligar, Bruno já volta ao robô", vencido.linhaQuandoLigar("Bruno", zone))

        // Pausa sem hora: continua com você até devolver.
        val renatoOff = estado(renato, roboLigado = false) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(QuandoLigar.ContinuaComVoce(null), renatoOff.quandoLigar)
        assertEquals("Quando ligar, Renato continua com você até você devolver", renatoOff.linhaQuandoLigar("Renato", zone))

        // Quem o robô atende normalmente: só "Robô desligado para todos", sem segunda linha.
        val andreOff = estado(andre, roboLigado = false) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(ConversaEstado.RoboResponde, andreOff.debaixo)
        assertEquals(QuandoLigar.Nada, andreOff.quandoLigar)
        assertNull(andreOff.linhaQuandoLigar("André", zone))

        // Duas conversas no mesmo cliente com robô desligado: ao ligar ou voltar, segue sem responder até resolver em Corrigir.
        val shared = setOf("c-marcos")
        val marcosOff = estado(marcosB, shared = shared, roboLigado = false) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(ConversaEstado.DuasConversas, marcosOff.debaixo)
        assertEquals(QuandoLigar.DuasConversas, marcosOff.quandoLigar)
        assertEquals(
            "Quando ligar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            marcosOff.linhaQuandoLigar("Marcos", zone),
        )
        assertEquals(
            "Quando o robô voltar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            marcosOff.linhaQuandoLigar("Marcos", zone, ClientesTextos.QUANDO_VOLTAR),
        )
        assertEquals("2 conversas neste cliente", marcosOff.seloTodos(zone))
        assertTrue(marcosOff.estaComVoce)

        // Mesmo com pedido do barbeiro na conversa, duas conversas continua mandando com o robô desligado.
        val marcosPedidoOff = estado(
            marcosB,
            session = humanSession(marcosB, at("09:06")),
            shared = shared,
            roboLigado = false,
        ) as ConversaEstado.RoboDesligadoParaTodos
        assertEquals(ConversaEstado.DuasConversas, marcosPedidoOff.debaixo)
        assertEquals(QuandoLigar.DuasConversas, marcosPedidoOff.quandoLigar)
        assertEquals(
            "Quando ligar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            marcosPedidoOff.linhaQuandoLigar("Marcos", zone),
        )
    }

    @Test
    fun `com voce order puts barber request first then permanent then earliest return`() {
        val shared = setOf("c-marcos")
        val estados = listOf(
            "Bruno" to estado(bruno),
            "Lucas" to estado(lucas),
            "Renato" to estado(renato),
            "Marcos" to estado(marcosB, shared = shared),
            "Thiago" to estado(thiago),
            "Felipe" to estado(felipe, humanSession(felipe, at("09:06"))),
        )
        val ordem = estados.sortedWith(compareBy(ordemComVoce) { it.second }).map { it.first }
        // Pediu atendimento; depois quem não volta sozinho (na ordem em que vieram, o desempate é de quem monta a lista);
        // depois por quem volta mais cedo: Thiago 09:40, Lucas 09:51, Bruno 09:58.
        assertEquals(listOf("Felipe", "Renato", "Marcos", "Thiago", "Lucas", "Bruno"), ordem)
        // O pedido com hora (quando o robô voltar sozinho em 1 h) continua na frente de quem tem hora mais cedo.
        val pedidoComHora = ConversaEstado.PediuBarbeiro(at("11:00"))
        val cedo = ConversaEstado.ComVoceRespondeu(at("09:20"))
        assertEquals(listOf(pedidoComHora, cedo), listOf(cedo, pedidoComHora).sortedWith(ordemComVoce))
        // Dois pedidos: o que volta mais cedo primeiro, e o sem hora por último.
        val p1 = ConversaEstado.PediuBarbeiro(at("10:00"))
        val p2 = ConversaEstado.PediuBarbeiro(at("09:30"))
        val p3 = ConversaEstado.PediuBarbeiro(null)
        assertEquals(listOf(p2, p1, p3), listOf(p3, p1, p2).sortedWith(ordemComVoce))
    }

    @Test
    fun `pre-block placeholder is bloqueado sem escrever`() {
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:c-diego"),
            displayLabel = "Diego Costa",
            clientId = "c-diego",
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
            pausedAt = 0L,
        )
        val e = estado(marcador)
        assertEquals(ConversaEstado.BloqueadoSemEscrever, e)
        assertEquals(ConversaIcone.PROIBIDO, e.icone)
        assertFalse("marcador não é Com você", e.estaComVoce)
        assertNull(e.linhaDeVolta(zone))
        // Conversa de verdade bloqueada (lastSeenAt > 0) é só Bloqueado.
        val real = estado(rodrigo)
        assertEquals(ConversaEstado.Bloqueado, real)
        assertEquals(ConversaIcone.PROIBIDO, real.icone)
        assertEquals("Bloqueado", real.seloTodos(zone))
        assertFalse(real.estaComVoce)
    }

    @Test
    fun `pediu barbeiro without reply never promises a return and an owner reply gives the hour`() {
        val s = humanSession(felipe, at("09:06"))
        // D1: o pedido sem resposta não volta sozinho (decisão do dono em 18/12).
        val semResposta = estado(felipe, s)
        assertEquals(ConversaEstado.PediuBarbeiro(null), semResposta)
        assertEquals("Pediu atendimento", semResposta.seloComVoce())
        assertEquals("Pediu atendimento", semResposta.seloTodos(zone))
        assertEquals("Só volta quando você devolver", semResposta.linhaDeVolta(zone))
        assertEquals(ConversaIcone.MAO, semResposta.icone)
        assertTrue(semResposta.estaComVoce)
        // O dono respondeu no WhatsApp durante o pedido: a conversa pausa e o robô de verdade volta 1 h depois.
        val respondido = felipe.copy(paused = true, pausedAt = at("09:08"))
        val e = estado(respondido, s)
        assertEquals(ConversaEstado.PediuBarbeiro(at("10:08")), e)
        assertEquals("Volta sozinho às 10:08", e.linhaDeVolta(zone))
        assertTrue(pauseExpired(respondido, at("10:08"), s))
        // Pausa vencida: a conversa já voltou ao robô, mesmo com a sessão de pedido ainda gravada.
        assertEquals(ConversaEstado.RoboResponde, estado(respondido, s, at = at("10:08")))
        // Interruptor da T-R (volta sozinho em 1 h sem resposta): a hora vem do pedido.
        val tr = estadoDaConversa(felipe, s, emptySet(), now, roboGeralLigado = true, pedidoVoltaSozinho = true)
        assertEquals(ConversaEstado.PediuBarbeiro(at("10:06")), tr)
        // ...mas o pedido que bateu no limite continua sem prazo, ligado ou não.
        val limite = felipe.copy(paused = true, invalidStreak = 3)
        assertEquals(
            ConversaEstado.PediuBarbeiro(null),
            estadoDaConversa(limite, s, emptySet(), now, roboGeralLigado = true, pedidoVoltaSozinho = true),
        )
        assertFalse(PEDIDO_BARBEIRO_VOLTA_SOZINHO)
    }

    @Test
    fun `no binding means ainda nao escreveu without icon`() {
        val e = estado(null)
        assertEquals(ConversaEstado.AindaNaoEscreveu, e)
        assertNull(e.icone)
        assertNull(e.seloComVoce())
        assertNull(e.seloTodos(zone))
        assertNull(e.linhaDeVolta(zone))
        assertFalse(e.estaComVoce)
    }

    @Test
    fun `each icon has a fixed meaning`() {
        assertEquals(ConversaIcone.MAO, ConversaEstado.PediuBarbeiro(null).icone)
        assertEquals(ConversaIcone.INTERROGACAO, ConversaEstado.NaoEntendeu(null).icone)
        assertEquals(ConversaIcone.BALOES, ConversaEstado.DuasConversas.icone)
        assertEquals(ConversaIcone.PROIBIDO, ConversaEstado.Bloqueado.icone)
        assertEquals(ConversaIcone.PROIBIDO, ConversaEstado.BloqueadoSemEscrever.icone)
        assertEquals(ConversaIcone.RELOGIO, ConversaEstado.ComVoceRespondeu(1L).icone)
        assertEquals(ConversaIcone.RELOGIO, ConversaEstado.ComVoceCorrigiu.icone)
        assertNull(ConversaEstado.AindaNaoEscreveu.icone)
        assertNull(ConversaEstado.RoboResponde.icone)
        // O desligado para todos não tem ícone próprio: quem aparece é o ícone do estado de baixo (a lista ignora a chave).
        assertNull(ConversaEstado.RoboDesligadoParaTodos(ConversaEstado.RoboResponde, QuandoLigar.Nada).icone)
    }

    /** A hora que a tela promete é a MESMA em que o robô de verdade volta: grade de pausas contra `pauseExpired`. */
    @Test
    fun `every promised return time is exactly when the robot really comes back`() {
        val pausedAts = listOf(0L, at("08:58"))
        val steps = listOf(null, "HUMAN", "MENU")
        var comHora = 0
        var semHora = 0
        for (paused in listOf(false, true)) for (pausedAt in pausedAts) for (streak in listOf(0, 3)) for (step in steps) {
            val b = binding("e1", "Teste", "c-x", paused = paused, pausedAt = pausedAt, invalidStreak = streak)
            val s = step?.let { ConversationSessionEntity(b.conversationId, "c-x", it, null, null, null, null, false, at("09:06"), "k") }
            val e = estado(b, s)
            val volta: Long? = when (e) {
                is ConversaEstado.ComVoceRespondeu -> e.voltaEm
                is ConversaEstado.PediuBarbeiro -> e.voltaEm
                is ConversaEstado.NaoEntendeu -> e.voltaEm
                else -> null
            }
            val rotulo = "paused=$paused pausedAt=$pausedAt streak=$streak step=$step -> $e"
            if (volta != null) {
                comHora++
                assertTrue(rotulo, pauseExpired(b, volta, s))
                assertFalse(rotulo, pauseExpired(b, volta - 1, s))
                assertEquals(rotulo, ConversaEstado.RoboResponde, estado(b, s, at = volta))
            } else {
                semHora++
                assertFalse(rotulo, pauseExpired(b, now + 3650L * 24 * hour, s))
            }
        }
        assertTrue("a grade precisa exercitar os dois lados", comHora > 0 && semHora > 0)
    }

    @Test
    fun `loop breaker in HUMAN with paused false shows NaoEntendeu with return hour and expires after 1 hour`() {
        val pausedAt = at("08:51")
        val b = binding("lb-h", "Lucas Andrade", "c-lucas", paused = false, pausedAt = pausedAt, invalidStreak = 3)
        val s = humanSession(b, pausedAt)

        val active = estado(b, s, at = at("09:10"))
        assertEquals(ConversaEstado.NaoEntendeu(at("09:51")), active)
        assertEquals("O robô não entendeu", active.seloComVoce())
        assertEquals("O robô não entendeu", active.seloTodos(zone))
        assertEquals("Volta sozinho às 09:51", active.linhaDeVolta(zone))
        assertEquals(ConversaIcone.INTERROGACAO, active.icone)
        assertTrue(active.estaComVoce)

        // Aos 59 minutos ainda não voltou; aos 60/61 minutos volta ao robô.
        val at59 = pausedAt + 59 * 60_000L
        assertFalse(pauseExpired(b, at59, s))
        assertEquals(ConversaEstado.NaoEntendeu(at("09:51")), estado(b, s, at = at59))

        val at61 = pausedAt + 61 * 60_000L
        assertTrue(pauseExpired(b, at61, s))
        assertEquals(ConversaEstado.RoboResponde, estado(b, s, at = at61))

        // Controle: quem pediu o barbeiro (sem pausedAt) segue sem prazo aos 61 minutos.
        val asked = binding("ask-h", "Felipe Ramos", "c-felipe", paused = false, pausedAt = 0L, invalidStreak = 0)
        val askedSession = humanSession(asked, pausedAt)
        assertFalse(pauseExpired(asked, at61, askedSession))
        assertEquals(ConversaEstado.PediuBarbeiro(null), estado(asked, askedSession, at = at61))
    }
}
