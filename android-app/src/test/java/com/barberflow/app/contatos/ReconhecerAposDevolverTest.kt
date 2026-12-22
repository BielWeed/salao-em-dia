package com.barberflow.app.contatos

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ResultadoRemocao
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.ReturnToRobotResult
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.nextGeneration
import kotlinx.coroutines.flow.first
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

/**
 * Reconhecimento na primeira mensagem depois de "Devolver ao robô" em conversa que nasceu só pela fala da dona
 * (sem cliente, pausada, `automationSince = 0`). Confere também que separar, desbloquear, desfazer bloqueio, religar
 * e remover cliente invalidam a marca pela troca de geração.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReconhecerAposDevolverTest {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var acoes: ClientesAcoes
    private lateinit var fonte: FonteFalsa
    private val fake = FakeMessagingAdapter()
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chat = "wa:" + "a".repeat(64)
    private val chat2 = "wa:" + "b".repeat(64)
    private val telefone = "34 99877-1203"
    private val telefoneNaAgenda = "(34) 99877-1203"

    private inner class FonteFalsa : ContatosFonte {
        var leitura: LeituraContatos = LeituraContatos.Lidos(emptyList(), truncado = false)
        var chamadas = 0
        var lidaDentroDeTransacao = false
        override suspend fun ler(): LeituraContatos {
            chamadas++
            if (db.inTransaction()) lidaDentroDeTransacao = true
            return leitura
        }
    }

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        acoes = ClientesAcoes(db)
        fonte = FonteFalsa()
        FonteDeContatos.atual = fonte
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        FonteDeContatos.atual = null
        db.close()
    }

    private fun processor(now: Long = clock, enabled: suspend () -> Boolean = { true }) =
        OperationalMessageProcessor(db, fake, enabled, now = { now })

    private fun batch(id: String, label: String, vararg events: OperationalEvent) =
        OperationalBatch(id, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private fun texto(key: String, body: String = "oi", time: Long = clock) =
        OperationalEvent(key, body, time, own = false, media = false)

    private fun audio(key: String, time: Long = clock) =
        OperationalEvent(key, "🎤 Mensagem de voz", time, own = false, media = true)

    private fun falaDaDona(key: String, body: String = "Já respondi", time: Long = clock) =
        OperationalEvent(key, body, time, own = true, media = false)

    private suspend fun contato(id: String, nome: String, origem: OrigemCliente, phone: String = telefone) =
        db.dao().saveClient(ClientEntity(id, nome, phone, source = encodeOrigem(origem)))

    private fun celular(nome: String, numero: String = telefoneNaAgenda, id: Long = nome.hashCode().toLong()) =
        ContatoCelular(id, "k$id", nome, listOf(NumeroContato(numero, null, 2, null)))

    private fun agenda(vararg contatos: ContatoCelular) {
        fonte.leitura = LeituraContatos.Lidos(contatos.toList(), truncado = false)
    }

    private suspend fun marcador(semente: String, nome: String, clientId: String? = null): String {
        val id = preBlockId(semente)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(id, nome, clientId, paused = true, lastSeenAt = 0, blocked = true, pausedAt = 0),
        )
        return id
    }

    private suspend fun clientCount() = db.dao().clients().first().size

    private fun devolvidaMarkCount(): Int =
        db.openHelper.readableDatabase.query(
            SimpleSQLiteQuery("SELECT COUNT(*) FROM inbound_events WHERE eventKey LIKE 'devolvida:%'"),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    private suspend fun audioEFalaDaDona(
        id: String,
        label: String,
        prefix: String,
        at: Long = clock,
        robotEnabled: Boolean = true,
    ) {
        processor(now = at, enabled = { robotEnabled }).process(
            batch(id, label, audio("$prefix-audio", at - 1_000L), falaDaDona("$prefix-dona", "Já te respondo", at)),
        )
        val created = requireNotNull(bindings.get(id))
        assertTrue("premissa: conversa nasceu pausada pela fala da dona", ehConversaDaDonaSemCliente(created))
    }

    // ---- 1. Áudio + fala da dona -> Devolver -> texto (robô ligado e desligado no início) ----------------------------

    @Test fun `imported contact after audio plus owner speech and return to robot links once without duplicate`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))

        audioEFalaDaDona(chat, "Gustavo Reis", "l1", at = clock, robotEnabled = true)
        assertTrue(fake.sent.isEmpty())

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val returned = requireNotNull(bindings.get(chat))
        assertFalse(returned.paused)
        assertEquals(tDevolver, returned.automationSince)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, tDevolver)))

        val tTexto = tDevolver + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Gustavo Reis", texto("e1", "Oi", tTexto))),
        )

        val linked = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", linked.clientId)
        assertFalse(linked.paused)
        assertFalse(linked.blocked)
        assertEquals("um cadastro só", 1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(1, fonte.chamadas)
        assertFalse("agenda lida fora da transação", fonte.lidaDentroDeTransacao)
    }

    @Test fun `imported contact after audio plus owner speech while robot disabled and return to robot links once`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))

        audioEFalaDaDona(chat, "Gustavo Reis", "off", at = clock, robotEnabled = false)
        assertTrue(fake.sent.isEmpty())

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))

        val tTexto = tDevolver + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Gustavo Reis", texto("e1", "Oi", tTexto))),
        )

        val linked = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", linked.clientId)
        assertFalse(linked.paused)
        assertFalse(linked.blocked)
        assertEquals("um cadastro só", 1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
    }

    // ---- 2. Igual com bloqueio antes de escrever ---------------------------------------------------------------------

    @Test fun `pre-blocked name after audio plus owner speech and return to robot is born blocked and stays silent`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")

        audioEFalaDaDona(chat, "Bruno Lima", "pre", at = clock, robotEnabled = true)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))

        val tTexto = tDevolver + 5_000L
        assertNull(processor(tTexto).process(batch(chat, "Bruno Lima", texto("e1", "Oi", tTexto))))

        val blocked = requireNotNull(bindings.get(chat))
        assertTrue(blocked.blocked)
        assertTrue(blocked.paused)
        assertEquals(0L, blocked.pausedAt)
        assertEquals("bruno", blocked.clientId)
        assertFalse(isContactPreBlock(blocked))
        assertNull("marcador consumido", bindings.get(markerId))
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
        assertTrue("nada enviado", fake.sent.isEmpty())
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertNull(db.dao().conversation(chat))
        assertEquals("nenhum cadastro provisório", 1, clientCount())
        assertEquals("marcador não lê agenda", 0, fonte.chamadas)

        // Mensagem seguinte continua bloqueada e calada.
        val tDepois = tTexto + 5_000L
        assertNull(processor(tDepois).process(batch(chat, "Bruno Lima", texto("e2", "Tem horário?", tDepois))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(chat)!!.blocked)
    }

    // ---- 3. Devolver -> dona fala de novo -> pessoa responde; e Devolver duas vezes seguidas ------------------------

    @Test fun `return to robot then owner speaks again then person replies still links keeping owner pause`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))

        audioEFalaDaDona(chat, "Gustavo Reis", "r1", at = clock, robotEnabled = true)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))

        // A dona fala de novo (notificação só com fala própria chega com rótulo genérico "Conversa").
        val tFala2 = tDevolver + 5_000L
        assertNull(
            processor(tFala2).process(batch(chat, "Conversa", falaDaDona("dono2", "Só um minuto", tFala2))),
        )
        val afterSecondSpeech = requireNotNull(bindings.get(chat))
        assertTrue("pausa da dona voltou", afterSecondSpeech.paused)
        assertEquals(tFala2, afterSecondSpeech.pausedAt)
        assertEquals("geração marcada continua", tDevolver, afterSecondSpeech.automationSince)
        assertNull(afterSecondSpeech.clientId)

        // Pessoa responde enquanto a pausa da dona vale: reconhece e liga, mas mantém a pausa.
        val tResposta = tFala2 + 5_000L
        assertNull(
            processor(tResposta).process(batch(chat, "Gustavo Reis", texto("m1", "Tudo bem", tResposta))),
        )
        val linked = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", linked.clientId)
        assertTrue("mantém pausa da dona", linked.paused)
        assertEquals(tFala2, linked.pausedAt)
        assertEquals(1, clientCount())
        assertTrue("robô calado durante pausa da dona", fake.sent.isEmpty())

        // Passada 1 hora da segunda fala da dona, o robô volta cumprimentando pelo nome.
        val tDepois = tFala2 + PAUSE_AUTO_RESUME_MS + 60_000L
        assertEquals(
            SendResult.Sent,
            processor(tDepois).process(batch(chat, "Gustavo Reis", texto("m2", "Quero agendar", tDepois))),
        )
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))
        assertEquals(1, clientCount())
    }

    @Test fun `return to robot twice in a row keeps the conversation recognizable on the new generation`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))

        audioEFalaDaDona(chat, "Gustavo Reis", "dup", at = clock, robotEnabled = true)

        val t1 = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = t1))
        val gen1 = requireNotNull(bindings.get(chat)).automationSince

        val t2 = t1 + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = t2))
        val gen2 = requireNotNull(bindings.get(chat)).automationSince
        assertTrue("segunda devolução avança geração", gen2 > gen1)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, gen2)))

        val tTexto = gen2 + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Gustavo Reis", texto("e1", "Oi", tTexto))),
        )
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))
    }

    // ---- 4. Depois de Devolver: separar, bloquear+desbloquear, bloquear+desfazer, religar+separar, remover cliente --

    private suspend fun assertNotRecognizedAfter(label: String, contactId: String, markerId: String, now: Long) {
        val current = requireNotNull(bindings.get(chat))
        assertFalse("não pode mais ser reconhecível", ehConversaReconhecivel(db, current))
        fonte.chamadas = 0

        bindings.observe(chat, label, now)
        val afterObserve = requireNotNull(bindings.get(chat))
        assertNull("observe não liga ao cliente", afterObserve.clientId)
        assertFalse("observe não bloqueia pelo marcador", afterObserve.blocked)
        assertNotNull("marcador intacto", bindings.get(markerId))
        assertEquals("nem lê a agenda", 0, fonte.chamadas)

        // Pelo processador completo, nasce cliente provisório e nunca liga ao contato importado nem consome o marcador.
        val tMsg = now + 1_000L
        assertEquals(
            SendResult.Sent,
            processor(tMsg).process(batch(chat, label, texto("msg-$tMsg", "Oi", tMsg))),
        )
        val afterProcess = requireNotNull(bindings.get(chat))
        assertNotEquals(contactId, afterProcess.clientId)
        assertFalse(afterProcess.blocked)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertNotNull("marcador continua intacto", bindings.get(markerId))
        assertEquals(OrigemCliente.Contatos(label), decodeOrigem(db.dao().client(contactId)!!.source))
    }

    @Test fun `after return to robot, separating kills the mark by advancing generation`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))
        audioEFalaDaDona(chat, "Bruno Lima", "sep", at = clock)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val returned = requireNotNull(bindings.get(chat))
        assertTrue("logo após Devolver a conversa era reconhecível", ehConversaReconhecivel(db, returned))
        val genDevolvida = returned.automationSince

        val tSeparar = tDevolver + 5_000L
        assertTrue(bindings.separate(chat, tSeparar))
        val afterSeparate = requireNotNull(bindings.get(chat))
        assertNotEquals(genDevolvida, afterSeparate.automationSince)
        assertFalse("após separar deixou de ser reconhecível", ehConversaReconhecivel(db, afterSeparate))

        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        assertNotRecognizedAfter("Bruno Lima", "bruno", markerId, tSeparar + 5_000L)
    }

    @Test fun `after return to robot, blocking and unblocking kills the mark by advancing generation`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))
        audioEFalaDaDona(chat, "Bruno Lima", "unb", at = clock)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val returned = requireNotNull(bindings.get(chat))
        assertTrue("logo após Devolver a conversa era reconhecível", ehConversaReconhecivel(db, returned))
        val genDevolvida = returned.automationSince

        assertTrue(bindings.block(chat))
        val tUnblock = tDevolver + 5_000L
        assertTrue(bindings.unblock(chat, tUnblock))
        val afterUnblock = requireNotNull(bindings.get(chat))
        assertNotEquals(genDevolvida, afterUnblock.automationSince)
        assertFalse("após desbloquear deixou de ser reconhecível", ehConversaReconhecivel(db, afterUnblock))

        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        assertNotRecognizedAfter("Bruno Lima", "bruno", markerId, tUnblock + 5_000L)
    }

    @Test fun `after return to robot, blocking and undoing the block kills the mark by advancing generation`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))
        audioEFalaDaDona(chat, "Bruno Lima", "undo", at = clock)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val returned = requireNotNull(bindings.get(chat))
        assertTrue("logo após Devolver a conversa era reconhecível", ehConversaReconhecivel(db, returned))
        val genDevolvida = returned.automationSince

        val fotos = acoes.bloquearComFotos(listOf(chat))
        assertEquals(1, fotos.size)
        val tUndo = tDevolver + 5_000L
        assertTrue(acoes.desfazerBloqueio(fotos.single(), tUndo))
        val afterUndo = requireNotNull(bindings.get(chat))
        assertNotEquals(genDevolvida, afterUndo.automationSince)
        assertFalse("após desfazer bloqueio deixou de ser reconhecível", ehConversaReconhecivel(db, afterUndo))

        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        assertNotRecognizedAfter("Bruno Lima", "bruno", markerId, tUndo + 5_000L)
    }

    @Test fun `after return to robot, relinking and separating kills the mark by advancing generation`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        db.dao().saveClient(ClientEntity("outro", "Outro Cliente", ""))
        agenda(celular("Bruno Lima"))
        audioEFalaDaDona(chat, "Bruno Lima", "rel", at = clock)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val returned = requireNotNull(bindings.get(chat))
        assertTrue("logo após Devolver a conversa era reconhecível", ehConversaReconhecivel(db, returned))
        val genDevolvida = returned.automationSince

        val tRelink = tDevolver + 5_000L
        assertTrue(bindings.relink(chat, "outro", tRelink))
        val genRelink = requireNotNull(bindings.get(chat)).automationSince
        assertNotEquals(genDevolvida, genRelink)

        val tSeparar = tRelink + 5_000L
        assertTrue(bindings.separate(chat, tSeparar))
        val afterSeparate = requireNotNull(bindings.get(chat))
        assertNotEquals(genDevolvida, afterSeparate.automationSince)
        assertNotEquals(genRelink, afterSeparate.automationSince)
        assertFalse("após religar e separar deixou de ser reconhecível", ehConversaReconhecivel(db, afterSeparate))

        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        assertNotRecognizedAfter("Bruno Lima", "bruno", markerId, tSeparar + 5_000L)
    }

    @Test fun `after return to robot, removing the client kills the mark by advancing generation`() = runBlocking {
        contato("bruno-antigo", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))
        audioEFalaDaDona(chat, "Bruno Lima", "rem", at = clock)

        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val genDevolvida = requireNotNull(bindings.get(chat)).automationSince

        // Liga pelo próprio reconhecimento mantendo a geração marcada e lastProcessedAt = 0,
        // para provar que removerCliente sozinho avança automationSince e invalida a marca antiga.
        bindings.observe(chat, "Bruno Lima", tDevolver + 1_000L)
        val beforeRemove = requireNotNull(bindings.get(chat))
        assertEquals("bruno-antigo", beforeRemove.clientId)
        assertEquals(genDevolvida, beforeRemove.automationSince)
        assertEquals(0L, beforeRemove.lastProcessedAt)

        val tRemover = tDevolver + 5_000L
        assertEquals(ResultadoRemocao.Removido, acoes.removerCliente("bruno-antigo", tRemover))
        val afterRemove = requireNotNull(bindings.get(chat))
        assertNull(afterRemove.clientId)
        assertNotEquals(genDevolvida, afterRemove.automationSince)

        contato("bruno-novo", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        val markerId = marcador("lookup-bruno-novo", "Bruno Lima", clientId = "bruno-novo")
        assertNotRecognizedAfter("Bruno Lima", "bruno-novo", markerId, tRemover + 5_000L)
    }

    // ---- 5. Conversa separada, a dona fala, Devolver: NÃO ganha marca -----------------------------------------------

    @Test fun `separated conversation where owner speaks and returns to robot does not gain recognition mark`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))

        audioEFalaDaDona(chat, "Bruno Lima", "sep2", at = clock)
        val tSeparar = clock + 5_000L
        assertTrue(bindings.separate(chat, tSeparar))

        val tFala = tSeparar + 5_000L
        assertNull(processor(tFala).process(batch(chat, "Conversa", falaDaDona("dono-apos-sep", "Já falo", tFala))))
        assertTrue(bindings.get(chat)!!.paused)

        val tDevolver = tFala + 5_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        val afterReturn = requireNotNull(bindings.get(chat))
        assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(chat, afterReturn.automationSince)))
        assertEquals("nenhuma marca devolvida criada", 0, devolvidaMarkCount())

        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        assertNotRecognizedAfter("Bruno Lima", "bruno", markerId, tDevolver + 5_000L)
    }

    /** A limpeza de 7 dias apaga a linha, a fala da dona cria outra e o Devolver a marca: ela separou, então segue sem religar. */
    @Test fun `separated conversation cleaned after 7 days stays apart even when owner speaks and returns it to robot`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))
        audioEFalaDaDona(chat, "Gustavo Reis", "sep7", at = clock)
        val tSeparar = clock + 5_000L
        assertTrue(bindings.separate(chat, tSeparar))
        val tLimpeza = tSeparar + 8L * 86_400_000L
        bindings.observe("wa:" + "7".repeat(64), "Outro Contato", tLimpeza)
        assertNull("a limpeza apagou a linha separada", bindings.get(chat))

        val tFala = tLimpeza + 5_000L
        processor(tFala).process(batch(chat, "Conversa", falaDaDona("dona-depois-da-limpeza", "Já falo", tFala)))
        val tDevolver = tFala + 5_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        assertTrue("a forma voltou a ser reconhecível", ehConversaReconhecivel(db, requireNotNull(bindings.get(chat))))

        val tTexto = tDevolver + 5_000L
        assertEquals(SendResult.Sent, processor(tTexto).process(batch(chat, "Gustavo Reis", texto("txt-sep7", "Oi", tTexto))))
        assertNotEquals("separada nunca religa sozinha", "gustavo", requireNotNull(bindings.get(chat)).clientId)
    }

    // ---- 6. Primeira mensagem só depois de 1 h da fala da dona, em texto e em mídia ---------------------------------

    @Test fun `first message only after one hour from owner speech recognizes in both text and media`() = runBlocking {
        // Caso A: primeira mensagem em texto após 1 hora.
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))
        audioEFalaDaDona(chat, "Gustavo Reis", "h1-txt", at = clock)

        val afterOneHour = clock + PAUSE_AUTO_RESUME_MS + 60_000L
        assertEquals(
            SendResult.Sent,
            processor(afterOneHour).process(batch(chat, "Gustavo Reis", texto("txt-1h", "Oi", afterOneHour))),
        )
        val linkedText = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", linkedText.clientId)
        assertFalse(linkedText.paused)
        assertEquals(1, clientCount())
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))

        // Caso B: primeira mensagem em mídia após 1 hora.
        val telefone2 = "34 99702-3344"
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"), phone = telefone2)
        agenda(celular("Gustavo Reis"), celular("Bruno Lima", "(34) 99702-3344", id = 2))
        audioEFalaDaDona(chat2, "Bruno Lima", "h1-midia", at = clock)

        assertNull(
            processor(afterOneHour).process(batch(chat2, "Bruno Lima", audio("midia-1h", afterOneHour))),
        )
        val linkedMedia = requireNotNull(bindings.get(chat2))
        assertEquals("bruno", linkedMedia.clientId)
        assertFalse("pausa de 1 h expirou", linkedMedia.paused)
        assertEquals("contatos", db.dao().client("bruno")!!.source)
        assertEquals(2, clientCount())
        assertEquals("mídia não envia resposta", 1, fake.sent.size)
    }

    @Test fun `auto resume on audio without contacts permission preserves mark so later text recognizes once permission returns`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        fonte.leitura = LeituraContatos.SemPermissao

        audioEFalaDaDona(chat, "Gustavo Reis", "auto-perm", at = clock)

        // Passa 1 h e chega um áudio com a agenda sem permissão: observe não consegue ligar, mas autoResumeIfExpired retoma
        // a conversa e grava a marca `devolvida:` para a geração nova.
        val afterOneHour = clock + PAUSE_AUTO_RESUME_MS + 60_000L
        assertNull(processor(afterOneHour).process(batch(chat, "Gustavo Reis", audio("aud-1h", afterOneHour))))

        val afterAudio = requireNotNull(bindings.get(chat))
        assertFalse("pausa de 1 h expirou no áudio", afterAudio.paused)
        assertEquals(0L, afterAudio.pausedAt)
        assertNull("sem permissão não ligou ainda", afterAudio.clientId)
        assertEquals(0L, afterAudio.lastProcessedAt)
        assertTrue("volta automática avançou a geração", afterAudio.automationSince > 0L)
        assertFalse("não tem mais a forma crua da fala da dona", ehConversaDaDonaSemCliente(afterAudio))
        assertTrue("segue reconhecível pela marca gravada em autoResumeIfExpired", ehConversaReconhecivel(db, afterAudio))
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, afterAudio.automationSince)))
        assertEquals(1, fonte.chamadas)
        assertTrue(fake.sent.isEmpty())

        // A permissão volta e chega texto: reconhece graças à marca da volta automática.
        agenda(celular("Gustavo Reis"))
        val tTexto = afterOneHour + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Gustavo Reis", texto("txt-1h", "Oi", tTexto))),
        )

        val linked = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", linked.clientId)
        assertFalse(linked.paused)
        assertFalse(linked.blocked)
        assertEquals("um cadastro só", 1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(2, fonte.chamadas)
        assertFalse("agenda lida fora da transação", fonte.lidaDentroDeTransacao)
    }

    @Test fun `auto resume on audio with generic label preserves mark so later text with real name applies pre-block`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        val markerId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        fonte.leitura = LeituraContatos.SemPermissao

        // Com o nome real no áudio, o marcador (que não depende da agenda) já bloquearia no observe ANTES de autoResumeIfExpired.
        // Quando a fala da dona e o áudio chegam com rótulo genérico ("Conversa"), o marcador não casa, autoResumeIfExpired grava
        // a marca `devolvida:`, e só o texto seguinte com o nome real aplica o bloqueio pela marca da volta automática.
        audioEFalaDaDona(chat, "Conversa", "auto-pre", at = clock)

        val afterOneHour = clock + PAUSE_AUTO_RESUME_MS + 60_000L
        assertNull(processor(afterOneHour).process(batch(chat, "Conversa", audio("aud-pre-1h", afterOneHour))))

        val afterAudio = requireNotNull(bindings.get(chat))
        assertFalse("pausa de 1 h expirou no áudio", afterAudio.paused)
        assertFalse("rótulo genérico não disparou o marcador ainda", afterAudio.blocked)
        assertNull(afterAudio.clientId)
        assertTrue("volta automática avançou a geração", afterAudio.automationSince > 0L)
        assertFalse(ehConversaDaDonaSemCliente(afterAudio))
        assertTrue("segue reconhecível pela marca gravada em autoResumeIfExpired", ehConversaReconhecivel(db, afterAudio))
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, afterAudio.automationSince)))
        assertNotNull("marcador ainda intacto", bindings.get(markerId))

        val tTexto = afterOneHour + 5_000L
        assertNull(processor(tTexto).process(batch(chat, "Bruno Lima", texto("txt-pre-1h", "Oi", tTexto))))

        val blocked = requireNotNull(bindings.get(chat))
        assertTrue(blocked.blocked)
        assertTrue(blocked.paused)
        assertEquals(0L, blocked.pausedAt)
        assertEquals("bruno", blocked.clientId)
        assertFalse(isContactPreBlock(blocked))
        assertNull("marcador consumido", bindings.get(markerId))
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
        assertTrue("nada enviado", fake.sent.isEmpty())
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertNull(db.dao().conversation(chat))
        assertEquals("nenhum cadastro provisório", 1, clientCount())
        assertEquals("marcador não lê agenda", 0, fonte.chamadas)
    }

    // ---- 7. Conversa criada pelo observe e pausada no mesmo lote continua reconhecível ------------------------------

    @Test fun `conversation created by observe and paused by owner speech in the same batch remains recognizable`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        // Sem permissão de contatos no 1º lote: observe cria o vínculo sem cliente e a fala da dona no mesmo lote pausa.
        fonte.leitura = LeituraContatos.SemPermissao

        assertNull(
            processor(clock).process(
                batch(chat, "Gustavo Reis", texto("t1", "Oi", clock - 1_000L), falaDaDona("d1", "Já te respondo", clock)),
            ),
        )
        val afterFirstBatch = requireNotNull(bindings.get(chat))
        assertTrue("criada pelo observe e pausada no mesmo lote", ehConversaDaDonaSemCliente(afterFirstBatch))
        assertTrue(ehConversaReconhecivel(db, afterFirstBatch))

        // Com a permissão restabelecida, mesmo após Devolver ela continua reconhecível.
        agenda(celular("Gustavo Reis"))
        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, tDevolver)))

        val tTexto = tDevolver + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Gustavo Reis", texto("t2", "Oi de novo", tTexto))),
        )
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))
    }

    // ---- 8. Duas Marias na agenda, depois de Devolver: não liga -----------------------------------------------------

    @Test fun `two Marias in the agenda after return to robot never link`() = runBlocking {
        contato("maria", "Maria Souza", OrigemCliente.Contatos("Maria"), phone = "34 99111-0001")
        agenda(
            celular("Maria", "(34) 99111-0001", id = 1),
            celular("Maria", "(34) 99222-0002", id = 2),
        )

        audioEFalaDaDona(chat, "Maria", "marias", at = clock)
        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))

        val tTexto = tDevolver + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Maria", texto("e1", "Oi", tTexto))),
        )

        val binding = requireNotNull(bindings.get(chat))
        assertEquals("reconhecimento rodou e consultou a agenda", 1, fonte.chamadas)
        assertNotEquals("maria", binding.clientId)
        val created = requireNotNull(db.dao().client(requireNotNull(binding.clientId)))
        assertEquals("whatsapp", created.source)
        assertFalse(created.nameConfirmed)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria")!!.source))
        assertEquals(2, clientCount())
    }

    // ---- 9. Mensagem anterior ao toque em Devolver continua ignorada ------------------------------------------------

    @Test fun `message prior to return to robot remains ignored even when recognition links the contact`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))

        audioEFalaDaDona(chat, "Gustavo Reis", "ant", at = clock)
        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))

        // Mensagens anteriores e no exato limite do toque em Devolver são ignoradas.
        val tLoteAntigo = tDevolver + 5_000L
        assertNull(
            processor(tLoteAntigo).process(
                batch(
                    chat,
                    "Gustavo Reis",
                    texto("old-before", "atendente", tDevolver - 1_000L),
                    texto("old-exact", "atendente", tDevolver),
                ),
            ),
        )
        assertTrue("nada enviado para mensagens anteriores ao Devolver", fake.sent.isEmpty())
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertNull("não abriu sessão nem entrou em HUMAN", db.dao().conversation(chat))
        assertEquals("geração do Devolver preservada", tDevolver, bindings.get(chat)!!.automationSince)
        assertEquals("um cadastro só", 1, clientCount())

        // Mensagem posterior ao Devolver é respondida normalmente já ligada ao cliente certo.
        val tNova = tLoteAntigo + 1_000L
        assertEquals(
            SendResult.Sent,
            processor(tNova).process(batch(chat, "Gustavo Reis", texto("new-after", "Oi", tNova))),
        )
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))
    }

    // ---- 10. Falha no meio da transação do Devolver não deixa marca nem linha pela metade ---------------------------

    @Test fun `failure midway through return to robot transaction leaves neither mark nor partial binding`() = runBlocking {
        audioEFalaDaDona(chat, "Gustavo Reis", "tx", at = clock)
        db.dao().enqueue(OutboxEntity("p-tx", chat, "aguarde", "dk-p-tx"))
        val antes = requireNotNull(bindings.get(chat))
        val saiuDaEspera = mutableListOf<String>()
        val bindingsComAviso = ConversationBindings(db, onLeftWaiting = { saiuDaEspera += it })
        val tDevolver = clock + 10_000L
        val expectedGen = nextGeneration(antes.automationSince, tDevolver)

        // (a) Falha ao gravar a marca em inbound_events (DEPOIS de atualizar messaging_bindings): tudo volta atrás.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER falha_marca_devolvida BEFORE INSERT ON inbound_events " +
                "WHEN NEW.eventKey LIKE 'devolvida:%' " +
                "BEGIN SELECT RAISE(ABORT, 'falha marca devolvida'); END",
        )
        val falhaMarca = runCatching { bindingsComAviso.returnToRobot(chat, now = tDevolver) }
        assertTrue("falha da transação tem de subir", falhaMarca.isFailure)
        assertEquals("vínculo voltou ao estado anterior", antes, bindings.get(chat))
        assertEquals("outbox pendente voltou ao estado anterior", "PENDING", db.dao().outboxMessage("p-tx")?.state)
        assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(chat, expectedGen)))
        assertEquals("nenhuma marca devolvida ficou gravada", 0, devolvidaMarkCount())
        assertTrue("onLeftWaiting não dispara se a transação falhou", saiuDaEspera.isEmpty())

        // (b) Falha ao atualizar messaging_bindings: também não deixa nem linha pela metade nem marca.
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER falha_marca_devolvida")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER falha_vinculo_devolvida BEFORE UPDATE ON messaging_bindings " +
                "WHEN NEW.conversationId = '$chat' AND NEW.paused = 0 " +
                "BEGIN SELECT RAISE(ABORT, 'falha vinculo devolvida'); END",
        )
        val falhaVinculo = runCatching { bindingsComAviso.returnToRobot(chat, now = tDevolver) }
        assertTrue("falha do vínculo tem de subir", falhaVinculo.isFailure)
        assertEquals("vínculo continua intacto", antes, bindings.get(chat))
        assertEquals("outbox continua pendente", "PENDING", db.dao().outboxMessage("p-tx")?.state)
        assertEquals(0, devolvidaMarkCount())
        assertTrue(saiuDaEspera.isEmpty())
    }

    // ---- 11. Conversa devolvida com rótulo de telefone e marcador de outra pessoa com o mesmo nome ------------------

    @Test fun `returned phone-labeled conversation saved as another blocked Maria is not blocked, keeps marker, and does not link wrong client`() = runBlocking {
        // Cliente importado da outra Maria: ao descartar o marcador e cair no passo 2, agendaConfirma segue recusando.
        contato("maria-errada", "Maria", OrigemCliente.Contatos("Maria"), phone = "34 99111-1111")
        val mariaBloq = ContatoCelular(1L, "k-maria-dev-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaConv = ContatoCelular(2L, "k-maria-dev-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mOutra = marcador(mariaBloq.chave, "Maria")

        audioEFalaDaDona(chat, "+55 34 99877-2222", "dev-maria", at = clock)
        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        agenda(mariaBloq, mariaConv)

        val tTexto = tDevolver + 5_000L
        assertEquals(
            SendResult.Sent,
            processor(tTexto).process(batch(chat, "Maria", texto("e1", "Oi", tTexto))),
        )

        val b = requireNotNull(bindings.get(chat))
        assertFalse("marcador de outra Maria não pode bloquear a conversa devolvida", b.blocked)
        assertFalse(b.paused)
        assertEquals("Maria", b.displayLabel)
        assertNotEquals("com duas Marias na agenda, passo 2 não liga ao cliente errado", "maria-errada", b.clientId)
        val criado = requireNotNull(db.dao().client(requireNotNull(b.clientId)))
        assertEquals("whatsapp", criado.source)
        assertFalse(criado.nameConfirmed)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(2, clientCount())
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria-errada")!!.source))
        assertEquals(1, fake.sent.size)
        assertNotNull("marcador da outra Maria não foi gasto", bindings.get(mOutra))
        assertEquals("marca devolvida: não foi mexida", 1, db.dao().inboundEventCount(devolvidaEventKey(chat, tDevolver)))
        assertEquals(1, fonte.chamadas)
        assertFalse("agenda lida fora da transação", fonte.lidaDentroDeTransacao)

        // Depois de não bloquear, a outra Maria escreve em conversa nova e nasce bloqueada consumindo o marcador.
        val tOutra = tTexto + 5_000L
        assertNull(processor(tOutra).process(batch(chat2, "Maria", texto("e2", "Oi", tOutra))))
        val bloqueada = requireNotNull(bindings.get(chat2))
        assertTrue("a outra Maria nasce bloqueada", bloqueada.blocked)
        assertTrue(bloqueada.paused)
        assertNull(bloqueada.clientId)
        assertFalse(isContactPreBlock(bloqueada))
        assertNull("marcador gasto pela outra Maria", bindings.get(mOutra))
        assertEquals("robô calado para a outra Maria", 1, fake.sent.size)
        assertEquals("conversa nova com marcador não lê a agenda", 1, fonte.chamadas)
    }

    @Test fun `returned phone-labeled conversation still blocks when marker contact has same phone or agenda is unavailable`() = runBlocking {
        // 1. Contato do marcador tem o mesmo telefone da conversa devolvida: bloqueia e consome marcador.
        val mariaMesma = ContatoCelular(1L, "k-dev-mesma", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mMesma = marcador(mariaMesma.chave, "Maria")
        audioEFalaDaDona(chat, "+55 34 99877-2222", "dev-mesma", at = clock)
        val tDevolver = clock + 10_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = tDevolver))
        agenda(mariaMesma)

        val tTexto = tDevolver + 5_000L
        assertNull(processor(tTexto).process(batch(chat, "Maria", texto("e-mesma", "Oi", tTexto))))

        val b1 = requireNotNull(bindings.get(chat))
        assertTrue("mesmo telefone deve bloquear", b1.blocked)
        assertTrue(b1.paused)
        assertNull(bindings.get(mMesma))
        assertTrue(fake.sent.isEmpty())
        assertEquals(1, fonte.chamadas)
        assertFalse(fonte.lidaDentroDeTransacao)

        // 2. Sem permissão na agenda: fica no lado seguro e bloqueia.
        val mSemPerm = marcador("k-dev-perm", "Carla")
        audioEFalaDaDona(chat2, "+55 34 99877-3333", "dev-perm", at = clock)
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat2, now = tDevolver))
        fonte.leitura = LeituraContatos.SemPermissao

        assertNull(processor(tTexto).process(batch(chat2, "Carla", texto("e-perm", "Oi", tTexto))))

        val b2 = requireNotNull(bindings.get(chat2))
        assertTrue("sem permissão deve bloquear", b2.blocked)
        assertNull(bindings.get(mSemPerm))
        assertTrue(fake.sent.isEmpty())
        assertEquals(2, fonte.chamadas)
    }
}
