package com.barberflow.app.clientesconversas

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.juntoEventKey
import com.barberflow.app.contatos.marcadoEventKey
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.soltaEventKey
import com.barberflow.app.contatos.variosEventKey
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ReminderStore
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.scopedReminderRequestKey
import com.barberflow.app.history.reminderRequestKey
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.FUTURE_GENERATION_TOLERANCE_MS
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.conversationDisplayState
import com.barberflow.app.messaging.pauseExpired
import com.barberflow.app.messaging.recordUnsentConfirmationWarning
import com.barberflow.app.messaging.sharedClientIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * As ações de dados da tela Clientes: desfazer bloqueio, remover cliente, bloquear antes de escrever e religar.
 * Elenco inventado do desenho. Agora são 09:10 de 20/12/2026 em São Paulo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ClientesAcoesTest {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var acoes: ClientesAcoes
    private val saiuDaEspera = mutableListOf<String>()
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private val now = at("09:10")
    private val brunoId = "wa:" + "1".repeat(64)
    private val felipeId = "wa:" + "2".repeat(64)
    private val gustavoId = "wa:" + "3".repeat(64)
    private val outraId = "wa:" + "4".repeat(64)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        acoes = ClientesAcoes(db, onLeftWaiting = { saiuDaEspera += it })
    }

    @After fun tearDown() = db.close()

    private val dao get() = db.dao()

    /**
     * A foto de ANTES de bloquear, tirada à parte: os testes do desfazer bloqueiam com o [ConversationBindings] direto para
     * simular o que mexeu na conversa entre o bloqueio e o desfazer. Nulo se não existe ou já está bloqueada.
     */
    private suspend fun fotografar(id: String): FotoBloqueio? = db.withTransaction {
        val binding = dao.messagingBinding(id) ?: return@withTransaction null
        if (binding.blocked) return@withTransaction null
        FotoBloqueio(binding, dao.conversation(id), db.menus().get(id))
    }
    private val clientes get() = db.clientesDao()

    private fun cliente(
        id: String,
        nome: String,
        telefone: String = "",
        source: String? = null,
        confirmado: Boolean = true,
    ) = ClientEntity(id, nome, telefone, source, confirmado)

    private fun conversa(
        id: String,
        rotulo: String,
        clientId: String?,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        automationSince: Long = at("08:00"),
        lastSeenAt: Long = at("09:00"),
        blocked: Boolean = false,
    ) = MessagingBindingEntity(
        id, rotulo, clientId, paused, lastSeenAt, automationSince, lastProcessedAt = at("08:30"),
        blocked = blocked, invalidStreak = invalidStreak, pausedAt = pausedAt,
    )

    private fun sessao(id: String, clientId: String, step: String, updatedAt: Long = at("09:06")) =
        ConversationSessionEntity(id, clientId, step, null, null, null, null, false, updatedAt, "k-$id")

    private fun horario(id: String, clientId: String, inicio: Long, status: String = "CONFIRMED") =
        AppointmentEntity(id, clientId, "barber", "cut", inicio, inicio + 1_800_000L, status)

    // ------------------------------------------------------------------ desfazer bloqueio

    @Test
    fun `undoing a block gives back the earlier manual unblock with its original time`() = runBlocking {
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", null, lastSeenAt = at("08:00")).copy(blocked = true, paused = true))
        assertTrue(bindings.unblock(brunoId, at("08:30")))
        assertEquals(at("08:30"), dao.inboundEventAt(soltaEventKey(brunoId)))

        val fotos = acoes.bloquearComFotos(listOf(brunoId))
        assertNull("bloquear apaga o desbloqueio anterior", dao.inboundEventAt(soltaEventKey(brunoId)))
        assertTrue(acoes.desfazerBloqueios(fotos, at("09:12")))
        assertFalse(requireNotNull(dao.messagingBinding(brunoId)).blocked)
        assertEquals("volta com a hora de antes", at("08:30"), dao.inboundEventAt(soltaEventKey(brunoId)))
    }

    @Test
    fun `undo after block restores com voce volta 09 58 and the barber request session`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveClient(cliente("c-felipe", "Felipe Ramos", "34995401188"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58")))
        dao.saveMessagingBinding(conversa(felipeId, "Felipe Ramos", "c-felipe", lastSeenAt = at("09:06")))
        val sessaoBruno = sessao(brunoId, "c-bruno", "SERVICE", at("08:50"))
        val pedido = sessao(felipeId, "c-felipe", "HUMAN")
        dao.saveConversation(sessaoBruno)
        dao.saveConversation(pedido)

        // Bruno: bloquear zera a pausa e apaga a sessão; desfazer devolve tudo.
        val fotoBruno = requireNotNull(fotografar(brunoId))
        assertTrue(bindings.block(brunoId))
        val bloqueado = requireNotNull(dao.messagingBinding(brunoId))
        assertTrue(bloqueado.blocked)
        assertEquals(0L, bloqueado.pausedAt)
        assertNull(dao.conversation(brunoId))

        assertTrue(acoes.desfazerBloqueio(fotoBruno, at("09:12")))
        val bruno = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(bruno.blocked)
        assertTrue(bruno.paused)
        assertEquals(at("08:58"), bruno.pausedAt)
        assertEquals(0, bruno.invalidStreak)
        assertEquals("c-bruno", bruno.clientId)
        assertTrue("geração nova", bruno.automationSince > fotoBruno.binding.automationSince)
        assertEquals(sessaoBruno, dao.conversation(brunoId))
        assertEquals(
            ConversaEstado.ComVoceRespondeu(at("09:58")),
            estadoDaConversa(bruno, dao.conversation(brunoId), emptySet(), at("09:12"), roboGeralLigado = true),
        )

        // Felipe: o pedido do barbeiro (sessão HUMAN) volta como era.
        val fotoFelipe = requireNotNull(fotografar(felipeId))
        assertTrue(bindings.block(felipeId))
        assertNull(dao.conversation(felipeId))
        assertTrue(acoes.desfazerBloqueio(fotoFelipe, at("09:12")))
        val felipe = requireNotNull(dao.messagingBinding(felipeId))
        assertFalse(felipe.blocked)
        assertFalse(felipe.paused)
        assertEquals(pedido, dao.conversation(felipeId))
        assertEquals(
            ConversaEstado.PediuBarbeiro(null),
            estadoDaConversa(felipe, dao.conversation(felipeId), emptySet(), at("09:12"), roboGeralLigado = true),
        )
        // O aviso do celular que o bloqueio tirou NÃO volta: desfazer nunca chama o "saiu da espera".
        assertTrue(saiuDaEspera.isEmpty())
    }

    @Test
    fun `undo is refused when someone unblocked or changed the conversation meanwhile`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58")))

        // Já bloqueada, não há o que fotografar; conversa que não existe também não.
        assertNull(fotografar("wa:" + "9".repeat(64)))
        val foto = requireNotNull(fotografar(brunoId))

        // (a) Alguém desbloqueou: o desfazer não pode bloquear nem pausar de novo, e a conversa fica como o desbloqueio deixou.
        assertTrue(bindings.block(brunoId))
        assertNull(fotografar(brunoId))
        assertTrue(bindings.unblock(brunoId, at("09:11")))
        val aposDesbloqueio = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(acoes.desfazerBloqueio(foto, at("09:12")))
        assertEquals(aposDesbloqueio, dao.messagingBinding(brunoId))
        assertFalse(aposDesbloqueio.paused)

        // (b) Bloqueou de novo depois do desbloqueio: é outro bloqueio, o desfazer antigo não vale.
        assertTrue(bindings.block(brunoId))
        val aposSegundoBloqueio = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(acoes.desfazerBloqueio(foto, at("09:13")))
        assertEquals(aposSegundoBloqueio, dao.messagingBinding(brunoId))
        assertTrue(aposSegundoBloqueio.blocked)

        // (c) A conversa foi ligada a outro cliente enquanto estava bloqueada.
        dao.saveClient(cliente("c-outro", "Outro Cliente"))
        val foto2 = requireNotNull(fotografar(criaFelipe()))
        assertTrue(bindings.block(felipeId))
        dao.saveMessagingBinding(requireNotNull(dao.messagingBinding(felipeId)).copy(clientId = "c-outro"))
        assertFalse(acoes.desfazerBloqueio(foto2, at("09:14")))
        assertTrue(requireNotNull(dao.messagingBinding(felipeId)).blocked)

        // (d) O cliente foi removido enquanto estava bloqueado.
        dao.saveClient(cliente("c-gustavo", "Gustavo Reis"))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "c-gustavo"))
        val foto3 = requireNotNull(fotografar(gustavoId))
        assertTrue(bindings.block(gustavoId))
        clientes.deleteClient("c-gustavo")
        assertFalse(acoes.desfazerBloqueio(foto3, at("09:15")))
        assertTrue(requireNotNull(dao.messagingBinding(gustavoId)).blocked)

        // (f) Outra conversa ficou com o cliente enquanto esta estava bloqueada: voltar criaria duas conversas no mesmo cliente.
        dao.saveClient(cliente("c-lucas", "Lucas Andrade"))
        val lucasA = "wa:" + "5".repeat(64)
        val lucasB = "wa:" + "6".repeat(64)
        dao.saveMessagingBinding(conversa(lucasA, "Lucas", "c-lucas"))
        val foto5 = requireNotNull(fotografar(lucasA))
        assertTrue(bindings.block(lucasA))
        dao.saveMessagingBinding(conversa(lucasB, "Lucas Andrade", "c-lucas"))
        assertFalse(acoes.desfazerBloqueio(foto5, at("09:15")))
        assertTrue(requireNotNull(dao.messagingBinding(lucasA)).blocked)

        // (e) A conversa sumiu.
        val foto4 = requireNotNull(fotografar(outraIdCriada()))
        clientes.deleteMessagingBinding(outraId)
        assertFalse(acoes.desfazerBloqueio(foto4, at("09:16")))
        assertNull(dao.messagingBinding(outraId))
    }

    /** Cria a conversa do Felipe (usada só neste teste) e devolve o id. */
    private suspend fun criaFelipe(): String {
        dao.saveClient(cliente("c-felipe", "Felipe Ramos", "34995401188"))
        dao.saveMessagingBinding(conversa(felipeId, "Felipe Ramos", "c-felipe", lastSeenAt = at("09:06")))
        return felipeId
    }

    private suspend fun outraIdCriada(): String {
        dao.saveMessagingBinding(conversa(outraId, "Outra", null))
        return outraId
    }

    @Test
    fun `undo after the return hour passed leaves the conversation back with the robot`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58")))
        val foto = requireNotNull(fotografar(brunoId))
        assertTrue(bindings.block(brunoId))

        // Ficou bloqueado até 10:30: a hora de voltar (09:58) já passou.
        val depois = at("10:30")
        assertTrue(acoes.desfazerBloqueio(foto, depois))
        val bruno = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(bruno.blocked)
        assertEquals(at("08:58"), bruno.pausedAt)
        assertTrue(pauseExpired(bruno, depois, null))
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(bruno, null, emptySet(), depois))
        assertEquals(ConversaEstado.RoboResponde, estadoDaConversa(bruno, null, emptySet(), depois, roboGeralLigado = true))
        // E na próxima mensagem o robô de verdade retoma a conversa sozinho.
        val desfeitoEm = bruno.automationSince
        dao.saveMessagingBinding(bruno.copy(lastProcessedAt = at("10:20")))
        assertTrue(bindings.autoResumeIfExpired(brunoId, at("10:31")))
        // A hora da pausa é mais velha que o desfazer: usá-la como marca reabriria mensagens de antes do desbloqueio.
        assertTrue("a volta sozinha não pode recuar a conversa", dao.messagingBinding(brunoId)!!.automationSince > desfeitoEm)
        assertEquals(at("10:20"), dao.messagingBinding(brunoId)!!.lastProcessedAt)
        assertFalse(requireNotNull(dao.messagingBinding(brunoId)).paused)
    }

    @Test
    fun `two undos at the same time restore the conversation only once`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58")))
        val foto = requireNotNull(fotografar(brunoId))
        assertTrue(bindings.block(brunoId))
        val resultados = List(2) { async(Dispatchers.Default) { acoes.desfazerBloqueio(foto, at("09:12")) } }.awaitAll()
        assertEquals(listOf(false, true), resultados.sorted())
        assertFalse(requireNotNull(dao.messagingBinding(brunoId)).blocked)
    }

    // ------------------------------------------------------------------ remover cliente

    @Test
    fun `remove is refused with past appointment and with future appointment and with cancelled row`() = runBlocking {
        dao.saveClient(cliente("c-livre", "Gustavo Reis"))
        dao.saveClient(cliente("c-passado", "Bruno Lima", "34997023344"))
        dao.saveClient(cliente("c-futuro", "Joao Pedro", "34991234567"))
        dao.saveClient(cliente("c-cancelado", "Marcos Silva", "34996331290"))
        dao.insertAppointment(horario("a-passado", "c-passado", at("09:00", "2026-12-03")))
        val dia22 = at("10:00", "2026-12-22")
        dao.insertAppointment(horario("a-futuro", "c-futuro", dia22))
        dao.insertAppointment(horario("a-cancelado", "c-cancelado", at("10:00", "2026-12-23"), status = "CANCELLED"))

        assertEquals(PodeRemover.Pode, acoes.podeRemover("c-livre", now))
        assertEquals(PodeRemover.TemHistorico, acoes.podeRemover("c-passado", now))
        assertEquals(PodeRemover.TemFuturo(dia22), acoes.podeRemover("c-futuro", now))
        // Cancelado também conta: a linha continua no banco depois de cancelar (D4).
        assertEquals(PodeRemover.TemHistorico, acoes.podeRemover("c-cancelado", now))
        assertEquals(PodeRemover.NaoExiste, acoes.podeRemover("nao-existe", now))

        assertEquals(ResultadoRemocao.Recusado(PodeRemover.TemHistorico), acoes.removerCliente("c-passado", now))
        assertEquals(ResultadoRemocao.Recusado(PodeRemover.TemFuturo(dia22)), acoes.removerCliente("c-futuro", now))
        assertEquals(ResultadoRemocao.Recusado(PodeRemover.TemHistorico), acoes.removerCliente("c-cancelado", now))
        assertEquals(ResultadoRemocao.Recusado(PodeRemover.NaoExiste), acoes.removerCliente("nao-existe", now))
        for (id in listOf("c-passado", "c-futuro", "c-cancelado")) assertNotNull(id, dao.client(id))
        assertEquals(1, clientes.appointmentRowCount("c-passado"))
        assertTrue(saiuDaEspera.isEmpty())
    }

    @Test
    fun `remove turns the conversation into nao e cliente so the robot asks the name again`() = runBlocking {
        // Dois clientes iguais, um removido pela tela e outro "separado" pelo caminho de sempre: o resultado é o mesmo.
        for ((cid, bid) in listOf("c-gustavo" to gustavoId, "c-separado" to outraId)) {
            dao.saveClient(cliente(cid, "Gustavo Reis", source = "whatsapp"))
            dao.saveMessagingBinding(
                conversa(bid, "Gustavo", cid, paused = true, pausedAt = at("08:58"), invalidStreak = 2, automationSince = at("08:00")),
            )
            dao.saveConversation(sessao(bid, cid, "TIME", at("09:00")))
            db.menus().save(ConversationMenuEntity(bid, "TIME", "[]", at("09:00")))
            dao.enqueue(OutboxEntity("o-$cid", bid, "Escolha o horário", "dk-$cid"))
        }
        // Uma segunda sessão do mesmo cliente, de uma conversa que não existe mais, também sai.
        dao.saveConversation(sessao("wa:" + "7".repeat(64), "c-gustavo", "MENU"))

        assertEquals(ResultadoRemocao.Removido, acoes.removerCliente("c-gustavo", now))
        assertTrue(bindings.separate(outraId, now))

        assertNull(dao.client("c-gustavo"))
        assertEquals(0, clientes.sessionCountOfClient("c-gustavo"))
        val removido = requireNotNull(dao.messagingBinding(gustavoId))
        val separado = requireNotNull(dao.messagingBinding(outraId))
        assertNull(removido.clientId)
        assertFalse(removido.blocked)
        assertFalse(removido.paused)
        assertEquals(0L, removido.pausedAt)
        assertEquals(0, removido.invalidStreak)
        assertEquals(separado.copy(conversationId = gustavoId), removido.copy(automationSince = separado.automationSince))
        assertNotEquals("geração nova", at("08:00"), removido.automationSince)
        assertNull(dao.conversation(gustavoId))
        assertNull(db.menus().get(gustavoId))
        assertEquals("CANCELLED", dao.outboxMessage("o-c-gustavo")?.state)
        // Quem ainda não é cliente: aparece como "não é cliente" e o aviso do celular dele sai.
        assertEquals(listOf(gustavoId), saiuDaEspera)
        assertEquals(ConversaEstado.RoboResponde, estadoDaConversa(removido, null, emptySet(), now, roboGeralLigado = true))
    }

    @Test
    fun `remove keeps a blocked conversation blocked without client`() = runBlocking {
        dao.saveClient(cliente("c-diego", "Diego Costa", "34996547788", source = "contatos"))
        dao.saveMessagingBinding(conversa(gustavoId, "Diego", "c-diego", paused = true, blocked = true))
        // O marcador de "bloquear antes de escrever" ligado ao mesmo cliente também segue bloqueado, sem cliente.
        assertTrue(acoes.preBloquearCliente("c-diego", "Diego Costa"))
        val marcadorId = preBlockId("cliente:c-diego")

        assertEquals(ResultadoRemocao.Removido, acoes.removerCliente("c-diego", now))

        assertNull(dao.client("c-diego"))
        val real = requireNotNull(dao.messagingBinding(gustavoId))
        assertTrue(real.blocked)
        assertTrue(real.paused)
        assertNull(real.clientId)
        assertEquals(estadoDaConversa(real, null, emptySet(), now, roboGeralLigado = true), ConversaEstado.Bloqueado)
        val marcador = requireNotNull(dao.messagingBinding(marcadorId))
        assertTrue(isContactPreBlock(marcador))
        assertNull(marcador.clientId)
        assertEquals("Diego Costa", marcador.displayLabel)
        // Nada estava esperando o dono: nenhum aviso sai.
        assertTrue(saiuDaEspera.isEmpty())
    }

    @Test
    fun `remove checks again inside the transaction when an appointment appears after the screen checked`() = runBlocking {
        dao.saveClient(cliente("c-gustavo", "Gustavo Reis", source = "whatsapp"))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "c-gustavo"))
        assertEquals(PodeRemover.Pode, acoes.podeRemover("c-gustavo", now))
        // Entre a tela perguntar e o dono confirmar, o robô marcou um horário para ele.
        val dia = at("15:00", "2026-12-21")
        dao.insertAppointment(horario("a-novo", "c-gustavo", dia))

        assertEquals(ResultadoRemocao.Recusado(PodeRemover.TemFuturo(dia)), acoes.removerCliente("c-gustavo", now))
        assertNotNull(dao.client("c-gustavo"))
        assertEquals("c-gustavo", dao.messagingBinding(gustavoId)?.clientId)
        assertTrue(saiuDaEspera.isEmpty())
    }

    @Test
    fun `removing twice at the same time removes once and the second is told it does not exist`() = runBlocking {
        dao.saveClient(cliente("c-gustavo", "Gustavo Reis", source = "whatsapp"))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "c-gustavo"))
        val resultados = List(2) { async(Dispatchers.Default) { acoes.removerCliente("c-gustavo", now) } }.awaitAll()
        assertEquals(1, resultados.count { it == ResultadoRemocao.Removido })
        assertEquals(1, resultados.count { it == ResultadoRemocao.Recusado(PodeRemover.NaoExiste) })
        assertNull(dao.client("c-gustavo"))
        assertEquals(listOf(gustavoId), saiuDaEspera)
    }

    @Test
    fun `remove that fails halfway changes nothing`() = runBlocking {
        dao.saveClient(cliente("c-gustavo", "Gustavo Reis", source = "whatsapp"))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "c-gustavo", paused = true, pausedAt = at("08:58")))
        dao.saveConversation(sessao(gustavoId, "c-gustavo", "TIME"))
        dao.enqueue(OutboxEntity("o-1", gustavoId, "Escolha o horário", "dk-1"))
        val antes = requireNotNull(dao.messagingBinding(gustavoId))
        // A última escrita da remoção (apagar o cliente) falha: tudo que veio antes tem de voltar atrás.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER nao_apaga_cliente BEFORE DELETE ON clients BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val falhou = runCatching { acoes.removerCliente("c-gustavo", now) }
        assertTrue("a falha tem de chegar a quem chamou", falhou.isFailure)

        assertNotNull(dao.client("c-gustavo"))
        assertEquals(antes, dao.messagingBinding(gustavoId))
        assertNotNull(dao.conversation(gustavoId))
        assertEquals("PENDING", dao.outboxMessage("o-1")?.state)
        assertTrue("o aviso só sai depois de gravar", saiuDaEspera.isEmpty())
    }

    // ------------------------------------------------------------------ bloquear antes de escrever

    @Test
    fun `unblocking a placeholder deletes it and never leaves an unlinked active row`() = runBlocking {
        dao.saveClient(cliente("c-diego", "Diego Costa", "34996547788", source = "contatos"))
        assertTrue(acoes.preBloquearCliente("c-diego", "  Diego\u00A0Costa \u200E"))
        val id = preBlockId("cliente:c-diego")

        val marcador = requireNotNull(dao.messagingBinding(id))
        assertTrue(marcador.blocked)
        assertTrue(marcador.paused)
        assertEquals(0L, marcador.lastSeenAt)
        assertEquals(0L, marcador.pausedAt)
        assertEquals("c-diego", marcador.clientId)
        assertEquals("Diego Costa", marcador.displayLabel)
        assertTrue(Regex("wa:[0-9a-f]{64}").matches(id))
        assertEquals(listOf(id), clientes.contactPreBlocks().map { it.conversationId })
        // O robô ignora o marcador: não aparece no cliente, não conta como compartilhado nem na cota de 100.
        assertTrue(dao.bindingsForClient("c-diego").isEmpty())
        assertTrue(sharedClientIds(listOf(marcador, conversa(felipeId, "x", "c-diego"))).isEmpty())
        assertEquals(0, dao.unknownBindingCount())
        // Marcar de novo não duplica nem estraga.
        assertTrue(acoes.preBloquearCliente("c-diego", "Diego Costa"))
        assertEquals(1, clientes.contactPreBlocks().size)

        assertTrue(acoes.desbloquearMarcador(id))
        assertNull(dao.messagingBinding(id))
        assertEquals(0, dao.unknownBindingCount())
        assertTrue(clientes.contactPreBlocks().isEmpty())
        val sobra = dao.messagingBindings().first().filter { it.clientId == null && !it.blocked }
        assertTrue("nenhuma linha ativa sem cliente", sobra.isEmpty())
        // Desbloquear duas vezes não quebra.
        assertFalse(acoes.desbloquearMarcador(id))
    }

    @Test
    fun `unblocking a marker never deletes a real blocked conversation`() = runBlocking {
        dao.saveMessagingBinding(conversa(gustavoId, "Spam", null, paused = true, blocked = true, lastSeenAt = at("09:00")))
        assertFalse(acoes.desbloquearMarcador(gustavoId))
        assertNotNull(dao.messagingBinding(gustavoId))
        // E uma conversa ativa também não.
        dao.saveMessagingBinding(conversa(felipeId, "Felipe", null, lastSeenAt = 0L))
        assertFalse(acoes.desbloquearMarcador(felipeId))
        assertNotNull(dao.messagingBinding(felipeId))
    }

    @Test
    fun `pre-block refuses names the robot could never match and clients that do not exist`() = runBlocking {
        dao.saveClient(cliente("c-diego", "Diego Costa", "34996547788", source = "contatos"))
        assertFalse(acoes.preBloquearCliente("c-diego", "+55 34 99877-1203"))
        assertFalse(acoes.preBloquearCliente("c-diego", "~Diego"))
        assertFalse(acoes.preBloquearCliente("c-diego", "Conversa"))
        assertFalse(acoes.preBloquearCliente("c-diego", "   "))
        assertFalse(acoes.preBloquearCliente("nao-existe", "Diego Costa"))
        assertTrue(clientes.contactPreBlocks().isEmpty())
    }

    // ------------------------------------------------------------------ religar e limpar

    @Test
    fun `relink deletes the orphan provisional client but never one with appointments`() = runBlocking {
        dao.saveClient(cliente("c-andre", "André Souza", "34998112020"))
        // Caso 1: provisório do robô, sem nada: sai junto com a religação.
        dao.saveClient(cliente("prov-1", "Contato Novo", source = "whatsapp", confirmado = false))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "prov-1"))
        dao.saveConversation(sessao(gustavoId, "prov-1", "ASK_NAME"))
        assertTrue(acoes.religarELimpar(gustavoId, "c-andre", now))
        assertEquals("c-andre", dao.messagingBinding(gustavoId)?.clientId)
        assertNull(dao.client("prov-1"))
        assertEquals(listOf(gustavoId), saiuDaEspera)

        // Caso 2: provisório que já tem horário (mesmo cancelado) fica.
        dao.saveClient(cliente("c-bia", "Bia Souza", "34990000001"))
        dao.saveClient(cliente("prov-2", "Contato Dois", source = "whatsapp", confirmado = false))
        dao.insertAppointment(horario("a-2", "prov-2", at("10:00", "2026-12-22"), status = "CANCELLED"))
        dao.saveMessagingBinding(conversa(felipeId, "Felipe", "prov-2"))
        assertTrue(acoes.religarELimpar(felipeId, "c-bia", now))
        assertNotNull(dao.client("prov-2"))

        // Caso 3: outra conversa ainda usa o provisório (inclusive bloqueada): fica.
        dao.saveClient(cliente("c-cadu", "Cadu Lima", "34990000002"))
        dao.saveClient(cliente("prov-3", "Contato Tres", source = "whatsapp", confirmado = false))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno", "prov-3"))
        dao.saveMessagingBinding(conversa(outraId, "Outra", "prov-3", paused = true, blocked = true))
        assertTrue(acoes.religarELimpar(brunoId, "c-cadu", now))
        assertNotNull(dao.client("prov-3"))

        // Caso 4: cliente cadastrado à mão, nome confirmado, robô com telefone ou dos contatos: nunca são apagados.
        val casos = listOf(
            cliente("manual-1", "Manual Um"),
            cliente("confirmado-1", "Confirmado Um", source = "whatsapp", confirmado = true),
            cliente("telefone-1", "Telefone Um", telefone = "34990000009", source = "whatsapp", confirmado = false),
            cliente("contatos-1", "Contatos Um", source = "contatos", confirmado = false),
        )
        for ((i, c) in casos.withIndex()) {
            val conv = "wa:" + "c$i".padEnd(64, '0')
            val destino = "c-destino-$i"
            dao.saveClient(cliente(destino, "Destino $i", "3499000010$i"))
            dao.saveClient(c)
            dao.saveMessagingBinding(conversa(conv, c.name, c.id))
            assertTrue(acoes.religarELimpar(conv, destino, now))
            assertNotNull("${c.id} nunca é apagado", dao.client(c.id))
        }
    }

    @Test
    fun `relink that is refused changes nothing and deletes nothing`() = runBlocking {
        dao.saveClient(cliente("c-andre", "André Souza", "34998112020"))
        dao.saveClient(cliente("prov-1", "Contato Novo", source = "whatsapp", confirmado = false))
        dao.saveMessagingBinding(conversa(gustavoId, "Gustavo", "prov-1"))
        // O cliente de destino já tem outra conversa: o robô recusa (um veria o horário do outro).
        dao.saveMessagingBinding(conversa(felipeId, "Felipe", "c-andre"))
        assertFalse(acoes.religarELimpar(gustavoId, "c-andre", now))
        assertEquals("prov-1", dao.messagingBinding(gustavoId)?.clientId)
        assertNotNull(dao.client("prov-1"))
        // Conversa ou cliente que não existem.
        assertFalse(acoes.religarELimpar("wa:" + "8".repeat(64), "c-andre", now))
        assertFalse(acoes.religarELimpar(gustavoId, "nao-existe", now))
        assertNotNull(dao.client("prov-1"))
        assertTrue(saiuDaEspera.isEmpty())
        // Religar ao mesmo cliente que já tinha não apaga o cliente atual.
        assertTrue(acoes.religarELimpar(gustavoId, "prov-1", now))
        assertNotNull(dao.client("prov-1"))
    }

    // ------------------------------------------------------------------ T6: bloquear junto com a foto, numa transação só

    @Test
    fun `block with photo is one transaction and the photo is the state that was blocked`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", paused = true, pausedAt = at("08:58")))
        val sessaoBruno = sessao(brunoId, "c-bruno", "SERVICE", at("08:50"))
        dao.saveConversation(sessaoBruno)

        val fotos = acoes.bloquearComFotos(listOf(brunoId))
        assertEquals(1, fotos.size)
        val bloqueado = requireNotNull(dao.messagingBinding(brunoId))
        // A foto é exatamente a linha que foi bloqueada: não existe janela entre fotografar e bloquear.
        assertEquals(fotos.single().binding.copy(blocked = true, paused = true, invalidStreak = 0, pausedAt = 0L), bloqueado)
        assertEquals(sessaoBruno, fotos.single().session)
        assertNull(dao.conversation(brunoId))
        assertEquals(listOf(brunoId), saiuDaEspera)

        assertTrue(acoes.desfazerBloqueios(fotos, at("09:12")))
        val bruno = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(bruno.blocked)
        assertEquals(at("08:58"), bruno.pausedAt)
        assertEquals(sessaoBruno, dao.conversation(brunoId))
    }

    @Test
    fun `block with photo keeps the menu in the same transaction and undo puts it back only when none exists`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno"))
        dao.saveConversation(sessao(brunoId, "c-bruno", "SERVICE", at("08:50")))
        val menu = ConversationMenuEntity(brunoId, "TIME", "{\"items\":[]}", at("08:50"))
        db.menus().save(menu)

        val fotos = acoes.bloquearComFotos(listOf(brunoId))
        assertEquals("a foto leva o menu que o bloqueio apagou", menu, fotos.single().menu)
        assertNull(db.menus().get(brunoId))

        assertTrue(acoes.desfazerBloqueios(fotos, at("09:12")))
        assertEquals("o desfazer devolve o menu", menu, db.menus().get(brunoId))

        // Se já existe um menu (o robô falou de novo antes), o do desfazer NÃO o sobrescreve.
        val fotos2 = acoes.bloquearComFotos(listOf(brunoId))
        assertNull(db.menus().get(brunoId))
        val novoMenu = menu.copy(itemsJson = "{\"items\":[1]}", createdAt = at("09:13"))
        db.menus().save(novoMenu)
        assertTrue(acoes.desfazerBloqueios(fotos2, at("09:14")))
        assertEquals(novoMenu, db.menus().get(brunoId))
    }

    @Test
    fun `undo after block lets the clients 1 on the menu follow the same flow as before`() = runBlocking {
        val agora = java.time.Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val minuto = 60_000L
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno"))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("mine", "c-bruno", "barber", "cut", agora + 60 * minuto, agora + 90 * minuto, "CONFIRMED")))
        val coordinator = PersistentConversationCoordinator(db)
        var evento = 0
        suspend fun enviar(texto: String) = coordinator.process("evento${evento++}", brunoId, "c-bruno", texto, agora)

        enviar("agendamentos")
        val menuAntes = requireNotNull(db.menus().get(brunoId))

        val fotos = acoes.bloquearComFotos(listOf(brunoId))
        assertNull("o bloqueio apaga o menu", db.menus().get(brunoId))
        assertTrue(acoes.desfazerBloqueios(fotos, agora + 1_000L))
        assertEquals(menuAntes, db.menus().get(brunoId))

        // O "1" válido do cliente escolhe o primeiro agendamento e o "2" arma o cancelamento, como sem o bloqueio no meio.
        val primeiro = enviar("1")
        assertFalse("não pode dizer que o agendamento sumiu: ${primeiro.reply}", primeiro.reply.orEmpty().contains("não encontrado"))
        assertEquals(Step.REVIEW, enviar("2").session.step)
        assertEquals("CONFIRMED", requireNotNull(dao.appointment("mine")).status)
    }

    @Test
    fun `block with photo that fails halfway blocks nothing and tells nobody`() = runBlocking {
        dao.saveClient(cliente("c-marcos", "Marcos Silva", "34996331290"))
        val marcosA = "wa:" + "a".repeat(64)
        val marcosB = "wa:" + "b".repeat(64)
        dao.saveMessagingBinding(conversa(marcosA, "Marcos", "c-marcos", paused = true))
        dao.saveMessagingBinding(conversa(marcosB, "Marcos Silva", "c-marcos", paused = true))
        dao.saveConversation(sessao(marcosA, "c-marcos", "TIME"))
        dao.enqueue(OutboxEntity("o-1", marcosA, "Escolha o horário", "dk-1"))
        val antesA = requireNotNull(dao.messagingBinding(marcosA))
        // A segunda conversa falha ao bloquear: a primeira (que já tinha sido bloqueada na transação) tem de voltar atrás.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER nao_bloqueia_b BEFORE UPDATE ON messaging_bindings WHEN NEW.conversationId = '$marcosB' AND NEW.blocked = 1 " +
                "BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val falhou = runCatching { acoes.bloquearComFotos(listOf(marcosA, marcosB)) }
        assertTrue("a falha tem de chegar a quem chamou", falhou.isFailure)

        assertEquals(antesA, dao.messagingBinding(marcosA))
        assertFalse(requireNotNull(dao.messagingBinding(marcosB)).blocked)
        assertNotNull(dao.conversation(marcosA))
        assertEquals("PENDING", dao.outboxMessage("o-1")?.state)
        assertTrue("o aviso só sai depois de gravar", saiuDaEspera.isEmpty())
    }

    @Test
    fun `block with photo skips what is already blocked or missing and two at once block once`() = runBlocking {
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno"))
        dao.saveMessagingBinding(conversa(felipeId, "Felipe", null, blocked = true, paused = true))
        val naoExiste = "wa:" + "9".repeat(64)
        val antesFelipe = requireNotNull(dao.messagingBinding(felipeId))

        assertTrue(acoes.bloquearComFotos(emptyList()).isEmpty())
        assertTrue(acoes.bloquearComFotos(listOf(felipeId, naoExiste)).isEmpty())
        assertEquals(antesFelipe, dao.messagingBinding(felipeId))
        assertTrue(saiuDaEspera.isEmpty())

        val resultados = List(2) { async(Dispatchers.Default) { acoes.bloquearComFotos(listOf(brunoId, brunoId)).size } }.awaitAll()
        assertEquals("bloqueou uma vez só, mesmo com o id repetido e duas batidas", listOf(0, 1), resultados.sorted())
        assertEquals(listOf(brunoId), saiuDaEspera)
    }

    @Test
    fun `undo of the group restores both conversations of a shared client and one by one cannot`() = runBlocking {
        dao.saveClient(cliente("c-marcos", "Marcos Silva", "34996331290"))
        val marcosA = "wa:" + "a".repeat(64)
        val marcosB = "wa:" + "b".repeat(64)
        dao.saveMessagingBinding(conversa(marcosA, "Marcos", "c-marcos", paused = true))
        dao.saveMessagingBinding(conversa(marcosB, "Marcos Silva", "c-marcos", paused = true))

        val fotos = acoes.bloquearComFotos(listOf(marcosA, marcosB))
        assertEquals(2, fotos.size)
        assertTrue(requireNotNull(dao.messagingBinding(marcosA)).blocked && requireNotNull(dao.messagingBinding(marcosB)).blocked)

        // Uma de cada vez, a segunda é recusada (a primeira já voltou e o cliente já tem conversa): só o grupo volta inteiro.
        assertTrue(acoes.desfazerBloqueio(fotos[0], at("09:12")))
        assertFalse(acoes.desfazerBloqueio(fotos[1], at("09:12")))
        assertTrue("a segunda continua bloqueada", requireNotNull(dao.messagingBinding(marcosB)).blocked)

        // Bloqueia a primeira de novo e desfaz as duas em grupo.
        val outraRodada = acoes.bloquearComFotos(listOf(marcosA, marcosB))
        assertEquals(1, outraRodada.size)
        val fotosGrupo = outraRodada + fotos[1]
        assertTrue(acoes.desfazerBloqueios(fotosGrupo, at("09:13")))
        for (id in listOf(marcosA, marcosB)) {
            val volta = requireNotNull(dao.messagingBinding(id))
            assertFalse(volta.blocked)
            assertTrue(volta.paused)
            assertEquals("c-marcos", volta.clientId)
        }
        assertEquals(
            ConversaEstado.DuasConversas,
            estadoDaConversa(dao.messagingBinding(marcosA), null, sharedClientIds(dao.messagingBindings().first()), at("09:13"), roboGeralLigado = true),
        )
    }

    @Test
    fun `undo of the group is all or nothing`() = runBlocking {
        dao.saveClient(cliente("c-marcos", "Marcos Silva", "34996331290"))
        val marcosA = "wa:" + "a".repeat(64)
        val marcosB = "wa:" + "b".repeat(64)
        dao.saveMessagingBinding(conversa(marcosA, "Marcos", "c-marcos", paused = true))
        dao.saveMessagingBinding(conversa(marcosB, "Marcos Silva", "c-marcos", paused = true))
        val fotos = acoes.bloquearComFotos(listOf(marcosA, marcosB))

        // Enquanto estavam bloqueadas, a segunda foi desbloqueada por outro caminho: o grupo inteiro é recusado.
        assertTrue(bindings.unblock(marcosB, at("09:11")))
        val antesA = requireNotNull(dao.messagingBinding(marcosA))
        assertFalse(acoes.desfazerBloqueios(fotos, at("09:12")))
        assertEquals("a primeira continua bloqueada: nada foi escrito", antesA, dao.messagingBinding(marcosA))
        // Lista vazia e foto repetida não fazem nada.
        assertFalse(acoes.desfazerBloqueios(emptyList(), at("09:12")))
        assertFalse(acoes.desfazerBloqueios(listOf(fotos[0], fotos[0]), at("09:12")))
        assertEquals(antesA, dao.messagingBinding(marcosA))
    }

    // ------------------------------------------------------------------ T6: Desbloquear de qualquer linha (marcador ou conversa)

    @Test
    fun `unblock sends a marker to deletion and a real conversation to unblock and never touches an active one`() = runBlocking {
        dao.saveClient(cliente("c-diego", "Diego Costa", "34996547788", source = "contatos"))
        assertTrue(acoes.preBloquearCliente("c-diego", "Diego Costa"))
        val marcador = preBlockId("cliente:c-diego")
        dao.saveClient(cliente("c-bruno", "Bruno Lima", "34997023344"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Lima", "c-bruno", blocked = true, paused = true))
        dao.saveClient(cliente("c-andre", "André Souza", "34998112020"))
        dao.saveMessagingBinding(conversa(felipeId, "André Souza", "c-andre", paused = true, pausedAt = at("08:58")))
        dao.saveConversation(sessao(felipeId, "c-andre", "SERVICE"))
        val andreAntes = requireNotNull(dao.messagingBinding(felipeId))

        val feitos = acoes.desbloquear(listOf(marcador, brunoId, felipeId, "wa:" + "9".repeat(64)), at("09:12"))

        assertEquals("o marcador e a conversa de verdade; a ativa e a que não existe ficam de fora", 2, feitos)
        assertNull("o marcador é apagado, nunca vira linha ativa", dao.messagingBinding(marcador))
        val bruno = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(bruno.blocked)
        assertFalse(bruno.paused)
        assertEquals(andreAntes, dao.messagingBinding(felipeId))
        assertNotNull("a pausa de quem não estava bloqueado não é apagada", dao.conversation(felipeId))
        assertEquals(listOf(brunoId), saiuDaEspera)
        assertTrue(dao.messagingBindings().first().none { it.clientId == null && !it.blocked })
    }

    // ------------------------------------------------------------------ T6: pode remover, lido dos horários que a tela já tem

    @Test
    fun `can remove read from the loaded appointments agrees with the database check`() = runBlocking {
        dao.saveClient(cliente("c-sem", "Gustavo Reis"))
        dao.saveClient(cliente("c-passado", "Bruno Lima"))
        dao.saveClient(cliente("c-futuro", "Felipe Ramos"))
        dao.saveClient(cliente("c-cancelado", "Lucas Andrade"))
        dao.insertAppointment(horario("h-1", "c-passado", at("08:00", "2026-12-03")))
        dao.insertAppointment(horario("h-2", "c-futuro", at("10:00", "2026-12-22")))
        dao.insertAppointment(horario("h-3", "c-futuro", at("10:00", "2026-12-30")))
        dao.insertAppointment(horario("h-4", "c-cancelado", at("10:00", "2026-12-22"), status = "CANCELLED"))
        val todos = dao.appointments().first()
        for (id in listOf("c-sem", "c-passado", "c-futuro", "c-cancelado")) {
            assertEquals(id, acoes.podeRemover(id, now), podeRemoverDe(id, todos, now))
        }
        assertEquals(PodeRemover.TemFuturo(at("10:00", "2026-12-22")), podeRemoverDe("c-futuro", todos, now))
        assertEquals(PodeRemover.TemHistorico, podeRemoverDe("c-cancelado", todos, now))
    }

    @Test
    fun `unblock releases the real conversation and deletes the name-matched marker in one transaction and protects a homonym marker`() = runBlocking {
        // Parte 1: conversa real + marcador solto na mesma transação (falha ao apagar o marcador reverte o desbloqueio).
        val marcadorId = preBlockId("k-caio")
        dao.saveMessagingBinding(conversa(brunoId, "Caio", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(marcadorId, "Caio", null, paused = true, blocked = true, lastSeenAt = 0L))
        // Contato com vários números: junto: + marcado: provam que o marcador e a conversa são da mesma pessoa.
        dao.insertEvent(InboundEventEntity(variosEventKey(marcadorId), now))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(marcadorId), now))
        dao.insertEvent(InboundEventEntity(juntoEventKey(marcadorId, brunoId), now))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER nao_apaga_marcador BEFORE DELETE ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val falhou = runCatching { acoes.desbloquear(listOf(brunoId, marcadorId), at("09:12")) }
        assertTrue(falhou.isFailure)
        assertTrue("rollback mantém a conversa bloqueada", requireNotNull(dao.messagingBinding(brunoId)).blocked)
        assertNotNull("rollback mantém o marcador", dao.messagingBinding(marcadorId))
        assertEquals("rollback mantém junto:", 1, dao.inboundEventCount(juntoEventKey(marcadorId, brunoId)))
        assertTrue("aviso só sai depois de gravar", saiuDaEspera.isEmpty())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER nao_apaga_marcador")
        assertEquals(2, acoes.desbloquear(listOf(brunoId, marcadorId), at("09:12")))
        assertFalse(requireNotNull(dao.messagingBinding(brunoId)).blocked)
        assertNull(dao.messagingBinding(marcadorId))
        assertEquals(0, dao.inboundEventCount(juntoEventKey(marcadorId, brunoId)))
        assertEquals(listOf(brunoId), saiuDaEspera)

        // Parte 2: havendo outra conversa real bloqueada com o mesmo nome (homônimo), o marcador não é apagado junto.
        val marcadorHomonimo = preBlockId("k-caio-homonimo")
        dao.saveMessagingBinding(conversa(felipeId, "Caio", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(gustavoId, "caio ", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(marcadorHomonimo, "Caio", null, paused = true, blocked = true, lastSeenAt = 0L))

        assertEquals(1, acoes.desbloquear(listOf(felipeId, marcadorHomonimo), at("09:13")))
        assertFalse("a conversa escolhida foi desbloqueada", requireNotNull(dao.messagingBinding(felipeId)).blocked)
        assertTrue("a conversa do homônimo continua bloqueada", requireNotNull(dao.messagingBinding(gustavoId)).blocked)
        assertNotNull("na dúvida de homônimo, o marcador continua", dao.messagingBinding(marcadorHomonimo))

        // Desbloquear o marcador diretamente na linha própria dele continua apagando.
        assertEquals(1, acoes.desbloquear(listOf(marcadorHomonimo), at("09:14")))
        assertNull(dao.messagingBinding(marcadorHomonimo))
    }

    @Test
    fun `unblocking one person keeps the contacts block of another person with the same name`() = runBlocking {
        // Ana 1 foi bloqueada na conversa (rótulo de telefone) e depois salva como "Ana"; Ana 2 foi bloqueada pelos contatos e não escreveu.
        val ana1 = brunoId
        val ana2 = preBlockId("k-ana-2")
        dao.saveMessagingBinding(conversa(ana1, "Ana", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(ana2, "Ana", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(ana2), at("09:00")))

        assertEquals(1, acoes.desbloquear(listOf(ana1, ana2), at("09:12")))
        assertFalse(requireNotNull(dao.messagingBinding(ana1)).blocked)
        assertNotNull("quem ainda não escreveu continua bloqueada", dao.messagingBinding(ana2))
        assertEquals(1, dao.inboundEventCount(marcadoEventKey(ana2)))
        assertTrue("a tela avisa que sobrou um bloqueio", acoes.marcadorQueFicou(listOf(ana1, ana2)))

        // Na linha própria, desbloquear apaga o marcador como sempre.
        assertEquals(1, acoes.desbloquear(listOf(ana2), at("09:13")))
        assertNull(dao.messagingBinding(ana2))
        assertFalse(acoes.marcadorQueFicou(listOf(ana2)))

        // O Desfazer da importação apaga o marcador que ela mesma criou, com ou sem conversa junto.
        dao.saveMessagingBinding(conversa(ana1, "Ana", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(ana2, "Ana", null, paused = true, blocked = true, lastSeenAt = 0L))
        assertEquals(2, acoes.desbloquearDoDesfazer(listOf(ana1, ana2), at("09:14")))
        assertNull(dao.messagingBinding(ana2))

        // A marca de "mesma pessoa" amarra o marcador a UMA conversa: a de outra conversa não solta a Ana 2.
        dao.saveMessagingBinding(conversa(ana1, "Ana", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(ana2, "Ana", null, paused = true, blocked = true, lastSeenAt = 0L))
        val deOutraConversa = juntoEventKey(ana2, "wa:" + "e".repeat(64))
        dao.insertEvent(InboundEventEntity(deOutraConversa, at("09:15")))
        assertEquals(1, acoes.desbloquear(listOf(ana1, ana2), at("09:16")))
        assertNotNull(dao.messagingBinding(ana2))
        // Bloqueados juntos pela importação: são a mesma pessoa, os dois saem e as marcas também.
        dao.saveMessagingBinding(conversa(ana1, "Ana", null, paused = true, blocked = true))
        dao.insertEvent(InboundEventEntity(juntoEventKey(ana2, ana1), at("09:17")))
        assertEquals(2, acoes.desbloquear(listOf(ana1, ana2), at("09:18")))
        assertNull(dao.messagingBinding(ana2))
        assertEquals(0, dao.inboundEventCount(juntoEventKey(ana2, ana1)))
        assertEquals(0, dao.inboundEventCount(deOutraConversa))
    }

    @Test
    fun `unblock manages solta and varios flags atomically and keeps varios until the last same-name conversation is unblocked`() = runBlocking {
        // Parte 1: apagar marcador por desbloquear remove varios: na mesma transação (e rollback mantém ambos).
        val mJoao = preBlockId("k-joao-varios")
        dao.saveMessagingBinding(conversa(mJoao, "João", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(variosEventKey(mJoao), now))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER bloqueia_delete_varios BEFORE DELETE ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        assertTrue(runCatching { acoes.desbloquear(listOf(mJoao), at("09:12")) }.isFailure)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER bloqueia_delete_varios")
        assertNotNull("rollback mantém o marcador", dao.messagingBinding(mJoao))
        assertEquals("rollback mantém varios:", 1, dao.inboundEventCount(variosEventKey(mJoao)))

        assertEquals(1, acoes.desbloquear(listOf(mJoao), at("09:12")))
        assertNull(dao.messagingBinding(mJoao))
        assertEquals(0, dao.inboundEventCount(variosEventKey(mJoao)))

        // Parte 2: desbloquearMarcador também limpa varios:.
        val mPedro = preBlockId("k-pedro-varios")
        dao.saveMessagingBinding(conversa(mPedro, "Pedro", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(variosEventKey(mPedro), now))
        assertTrue(acoes.desbloquearMarcador(mPedro))
        assertNull(dao.messagingBinding(mPedro))
        assertEquals(0, dao.inboundEventCount(variosEventKey(mPedro)))

        // Parte 3: desbloquear conversa real grava solta:, bloquearComFotos apaga solta:, desbloquearDoDesfazer não grava solta:.
        dao.saveMessagingBinding(conversa(brunoId, "+55 34 99702-3344", null, paused = true, blocked = true))
        assertEquals(1, acoes.desbloquear(listOf(brunoId), at("09:13")))
        assertEquals(1, dao.inboundEventCount(soltaEventKey(brunoId)))
        assertEquals(1, acoes.bloquearComFotos(listOf(brunoId)).size)
        assertEquals(0, dao.inboundEventCount(soltaEventKey(brunoId)))
        assertEquals(1, acoes.desbloquearDoDesfazer(listOf(brunoId), at("09:14")))
        assertEquals(0, dao.inboundEventCount(soltaEventKey(brunoId)))

        // Parte 4: com duas conversas bloqueadas pelo marcador (varios: + junto:), o 1º desbloqueio protege o marcador e o 2º apaga marcador + marcas.
        val mCaio = preBlockId("k-caio-dois-nums")
        dao.saveMessagingBinding(conversa(felipeId, "Caio", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(gustavoId, "Caio", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(mCaio, "Caio", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(variosEventKey(mCaio), now))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(mCaio), now))
        dao.insertEvent(InboundEventEntity(juntoEventKey(mCaio, felipeId), now))
        dao.insertEvent(InboundEventEntity(juntoEventKey(mCaio, gustavoId), now))

        assertEquals(1, acoes.desbloquear(listOf(felipeId, mCaio), at("09:15")))
        assertFalse(dao.messagingBinding(felipeId)!!.blocked)
        assertEquals(1, dao.inboundEventCount(soltaEventKey(felipeId)))
        assertNotNull("enquanto sobra outra conversa bloqueada, o marcador fica", dao.messagingBinding(mCaio))
        assertEquals(1, dao.inboundEventCount(variosEventKey(mCaio)))
        assertEquals(1, dao.inboundEventCount(juntoEventKey(mCaio, gustavoId)))

        assertEquals(2, acoes.desbloquear(listOf(gustavoId, mCaio), at("09:16")))
        assertFalse(dao.messagingBinding(gustavoId)!!.blocked)
        assertEquals(1, dao.inboundEventCount(soltaEventKey(gustavoId)))
        assertNull("ao soltar a última bloqueada de mesmo nome, o marcador sai", dao.messagingBinding(mCaio))
        assertEquals("a marca varios: sai junto do marcador", 0, dao.inboundEventCount(variosEventKey(mCaio)))
        assertEquals("as marcas junto: saem junto do marcador", 0, dao.inboundEventCount(juntoEventKey(mCaio, felipeId)))
        assertEquals(0, dao.inboundEventCount(juntoEventKey(mCaio, gustavoId)))
    }

    @Test
    fun `unblocking one person keeps a varios marker of another person with the same name when there is no junto`() = runBlocking {
        // Ana A (2 números, nunca escreveu) foi bloqueada pelos contatos (varios:, sem junto:); Ana B tem conversa bloqueada à mão.
        val anaB = brunoId
        val marcadorAnaA = preBlockId("k-ana-a-dois-nums")
        dao.saveMessagingBinding(conversa(anaB, "Ana", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(marcadorAnaA, "Ana", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(variosEventKey(marcadorAnaA), at("09:00")))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(marcadorAnaA), at("09:00")))

        assertEquals(1, acoes.desbloquear(listOf(anaB, marcadorAnaA), at("09:12")))
        assertFalse("Ana B foi desbloqueada", requireNotNull(dao.messagingBinding(anaB)).blocked)
        assertNotNull("varios: sozinha não prova que são a mesma pessoa: marcador da Ana A fica", dao.messagingBinding(marcadorAnaA))
        assertEquals(1, dao.inboundEventCount(variosEventKey(marcadorAnaA)))
        assertEquals(1, dao.inboundEventCount(marcadoEventKey(marcadorAnaA)))
        assertTrue("a tela mostra o aviso de marcador que ficou", acoes.marcadorQueFicou(listOf(anaB, marcadorAnaA)))

        // Quando junto: prova que a conversa foi bloqueada por aquele marcador com varios:, desbloquear solta os dois e limpa tudo.
        val anaA1 = felipeId
        dao.saveMessagingBinding(conversa(anaA1, "Ana", null, paused = true, blocked = true))
        // Marca de versão antiga, com a hora da mensagem (depois do pedido dos contatos): só o nome casou, o marcador fica.
        dao.insertEvent(InboundEventEntity(juntoEventKey(marcadorAnaA, anaA1), at("09:13")))
        assertEquals(1, acoes.desbloquear(listOf(anaA1, marcadorAnaA), at("09:14")))
        assertNotNull(dao.messagingBinding(marcadorAnaA))

        // Marca da importação, na hora do pedido: é a mesma pessoa.
        dao.saveMessagingBinding(conversa(anaA1, "Ana", null, paused = true, blocked = true))
        dao.deleteInboundEvent(juntoEventKey(marcadorAnaA, anaA1))
        dao.insertEvent(InboundEventEntity(juntoEventKey(marcadorAnaA, anaA1), at("09:00")))
        assertEquals(2, acoes.desbloquear(listOf(anaA1, marcadorAnaA), at("09:15")))
        assertFalse(requireNotNull(dao.messagingBinding(anaA1)).blocked)
        assertNull(dao.messagingBinding(marcadorAnaA))
        assertEquals(0, dao.inboundEventCount(variosEventKey(marcadorAnaA)))
        assertEquals(0, dao.inboundEventCount(marcadoEventKey(marcadorAnaA)))
        assertEquals(0, dao.inboundEventCount(juntoEventKey(marcadorAnaA, anaA1)))
        assertFalse(acoes.marcadorQueFicou(listOf(anaA1, marcadorAnaA)))
    }

    @Test
    fun `old marker for several numbers without marcado does not trust junto`() = runBlocking {
        // 1. Marcador antigo sem marcado: com varios: + junto: (ex.: gravado só por nome até a 0.5.48): fica protegido.
        val chatLucas = "wa:" + "a".repeat(64)
        val mLucas = preBlockId("k-lucas-legado")
        dao.saveMessagingBinding(conversa(chatLucas, "Lucas", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(mLucas, "Lucas", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(variosEventKey(mLucas), at("08:00")))
        dao.insertEvent(InboundEventEntity(juntoEventKey(mLucas, chatLucas), at("08:05")))

        assertEquals(1, acoes.desbloquear(listOf(chatLucas, mLucas), at("09:12")))
        assertFalse(requireNotNull(dao.messagingBinding(chatLucas)).blocked)
        assertNotNull("marcador antigo com varios: sem marcado: não pode ser apagado", dao.messagingBinding(mLucas))
        assertTrue(acoes.marcadorQueFicou(listOf(chatLucas, mLucas)))

        // 2. Controle: marcador antigo sem marcado: e sem varios:, única conversa sem cliente na barbearia + junto: solta os dois.
        val chatNando = "wa:" + "e".repeat(64)
        val mNando = preBlockId("k-nando-legado")
        dao.saveMessagingBinding(conversa(chatNando, "Nando", null, paused = true, blocked = true))
        dao.saveMessagingBinding(conversa(mNando, "Nando", null, paused = true, blocked = true, lastSeenAt = 0L))
        dao.insertEvent(InboundEventEntity(juntoEventKey(mNando, chatNando), at("08:20")))

        assertEquals(2, acoes.desbloquear(listOf(chatNando, mNando), at("09:15")))
        assertFalse(requireNotNull(dao.messagingBinding(chatNando)).blocked)
        assertNull(dao.messagingBinding(mNando))
        assertEquals(0, dao.inboundEventCount(juntoEventKey(mNando, chatNando)))
        assertFalse(acoes.marcadorQueFicou(listOf(chatNando, mNando)))
    }

    @Test
    fun `remove is refused as TemHistorico when client only appears in reminders and matches key format exactly`() = runBlocking {
        val inicio = at("15:00")
        dao.saveClient(cliente("c-dono", "Dono Horário", "34991000001"))
        dao.saveClient(cliente("c-ana", "Ana Paula", "34991000002"))
        dao.saveClient(cliente("c-seq", "Caio Lima"))
        dao.saveClient(cliente("c-v1", "Lia Costa"))
        dao.saveClient(cliente("c1", "Pedro Um"))
        dao.saveClient(cliente("c10", "Pedro Dez"))
        dao.saveClient(cliente("a%b_c", "Cliente Curinga"))
        dao.saveClient(cliente("aXbYc", "Cliente Letra"))
        dao.saveClient(cliente("d%e_f", "Cliente Porcento"))
        dao.saveClient(cliente("dXeYf", "Cliente Normal"))
        dao.saveClient(cliente("c-case", "Case Min"))
        dao.saveClient(cliente("C-CASE", "Case Mai"))
        dao.saveClient(cliente("c-falso", "Falso Prefixo"))
        dao.saveClient(cliente("prov-rem", "Contato Lembrete", source = "whatsapp", confirmado = false))

        // Caso real: Ana teve o horário com lembrete, depois o horário foi passado para outro cliente.
        dao.insertAppointment(horario("a-troca", "c-ana", inicio))
        val lembreteAna = ReminderStore(db).create("a-troca", at("14:00"), reminderRequestKey("a-troca", at("14:00")), now)!!
        assertEquals("PENDING", lembreteAna.status)
        assertTrue(BookingStore(db).changeClient("a-troca", "c-dono").changed)
        assertEquals(0, clientes.appointmentRowCount("c-ana"))
        assertEquals("CANCELLED", dao.reminder(lembreteAna.id)?.status)

        // Lembrete com sufixo de sequência (:2), chave v1 (sem startsAt), ids parecidos, curingas %/_ e caixa diferente.
        dao.insertReminder(
            ReminderEntity("r-seq", "a-troca", at("14:15"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:15")), "c-seq", inicio, sequence = 2), inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-v1", "a-troca", at("14:20"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:20")), "c-v1")),
        )
        dao.insertReminder(
            ReminderEntity("r-c10", "a-troca", at("14:25"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:25")), "c10", inicio), inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-letra", "a-troca", at("14:30"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:30")), "aXbYc", inicio), inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-porcento", "a-troca", at("14:35"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:35")), "d%e_f", inicio), inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-case", "a-troca", at("14:40"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:40")), "C-CASE", inicio), inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-falso", "a-troca", at("14:45"), "DONE", "c:7:c-falso:nao-e-hash", inicio),
        )
        dao.insertReminder(
            ReminderEntity("r-prov", "a-troca", at("14:50"), "DONE", scopedReminderRequestKey(reminderRequestKey("a-troca", at("14:50")), "prov-rem", inicio), inicio),
        )

        // Todos os clientes que aparecem em lembrete pendente ou concluído são recusados como TemHistorico e ficam no banco.
        for (bloqueado in listOf("c-seq", "c-v1", "c10", "aXbYc", "d%e_f", "C-CASE")) {
            assertEquals(bloqueado, PodeRemover.TemHistorico, acoes.podeRemover(bloqueado, now))
            assertEquals(bloqueado, ResultadoRemocao.Recusado(PodeRemover.TemHistorico), acoes.removerCliente(bloqueado, now))
            assertNotNull(bloqueado, dao.client(bloqueado))
        }

        // Lembrete só cancelado (Ana, o cadastro duplicado), prefixo parecido (c1 vs c10), curingas %/_ literais, caixa diferente e chave inválida não bloqueiam.
        for (livre in listOf("c-ana", "c1", "a%b_c", "dXeYf", "c-case", "c-falso")) {
            assertEquals(livre, PodeRemover.Pode, acoes.podeRemover(livre, now))
            assertEquals(livre, ResultadoRemocao.Removido, acoes.removerCliente(livre, now))
            assertNull(livre, dao.client(livre))
        }

        // Religar conversa não apaga cliente provisório que ainda aparece em lembrete.
        dao.saveMessagingBinding(conversa(gustavoId, "Contato Lembrete", "prov-rem"))
        assertTrue(acoes.religarELimpar(gustavoId, "c-dono", now))
        assertNotNull("provisório com lembrete continua no banco", dao.client("prov-rem"))
    }

    @Test
    fun `bloquear so conta como gravado quando todos os numeros da pessoa ficaram bloqueados`() = runBlocking {
        dao.saveClient(cliente("c-dois", "Osvaldo Reis"))
        dao.saveMessagingBinding(conversa(brunoId, "Osvaldo Reis", "c-dois"))
        dao.saveMessagingBinding(conversa(felipeId, "Osvaldo Reis", "c-dois"))
        val alvos = listOf(brunoId, felipeId)
        assertFalse(acoes.acaoConfirmadaNoBanco("bloquear", alvos, "c-dois", now))

        // O app morreu antes de gravar e o robô bloqueou sozinho só um dos números.
        dao.saveMessagingBinding(requireNotNull(dao.messagingBinding(brunoId)).copy(blocked = true))
        assertFalse("um número só não é a pessoa bloqueada", acoes.acaoConfirmadaNoBanco("bloquear", alvos, "c-dois", now))

        dao.saveMessagingBinding(requireNotNull(dao.messagingBinding(felipeId)).copy(blocked = true))
        assertTrue(acoes.acaoConfirmadaNoBanco("bloquear", alvos, "c-dois", now))
        assertFalse("sem alvo não há o que confirmar", acoes.acaoConfirmadaNoBanco("bloquear", emptyList(), "c-dois", now))
    }

    private fun acoesComRegistro(): Pair<ClientesAcoes, MessagingSettings> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = MessagingSettings(context)
        val comRegistro = ClientesAcoes(
            db,
            onLeftWaiting = { saiuDaEspera += it },
            onCancelledConfirmations = { clientId, confirmations ->
                recordUnsentConfirmationWarning(db, settings, clientId, confirmations)
            },
        )
        return comRegistro to settings
    }

    @Test
    fun `bloquearComFotos records unsent confirmation warning after commit, keeps it after undo, and skips on rollback`() = runBlocking {
        val (acoesComAviso, settings) = acoesComRegistro()
        dao.saveClient(cliente("c-paulo", "Paulo Cesar", "34997021111"))
        dao.insertAppointment(horario("apt-paulo", "c-paulo", at("11:00", "2026-12-21")))
        dao.saveMessagingBinding(conversa(brunoId, "Paulo Cesar", "c-paulo"))
        dao.enqueue(OutboxEntity("reply:ev-bloq-foto", brunoId, "Horário confirmado", "confirm:ev-bloq-foto|a:apt-paulo"))

        val fotos = acoesComAviso.bloquearComFotos(listOf(brunoId))
        assertEquals(1, fotos.size)
        assertEquals("CANCELLED", dao.outboxMessage("reply:ev-bloq-foto")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-bloq-foto"))
        val expectedPaulo = "A resposta para Paulo Cesar já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expectedPaulo), settings.dismissedConfirmationWarnings.map { it.message })

        // Desfazer o bloqueio não reenvia a confirmação cancelada: o aviso continua válido.
        assertTrue(acoesComAviso.desfazerBloqueios(fotos, at("09:12")))
        assertEquals("CANCELLED", dao.outboxMessage("reply:ev-bloq-foto")?.state)
        assertEquals(listOf(expectedPaulo), settings.dismissedConfirmationWarnings.map { it.message })

        // Falha na 2ª conversa reverte o bloqueio da 1ª, mantém confirmação PENDING e não grava aviso novo.
        dao.saveClient(cliente("c-celso", "Celso Moura", "34997022222"))
        dao.saveMessagingBinding(conversa(felipeId, "Celso", "c-celso"))
        dao.saveMessagingBinding(conversa(gustavoId, "Celso Trabalho", "c-celso"))
        dao.enqueue(OutboxEntity("reply:ev-rb-bloq", felipeId, "Horário confirmado", "confirm:ev-rb-bloq|a:apt-celso"))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER nao_bloqueia_segunda BEFORE UPDATE ON messaging_bindings WHEN NEW.conversationId = '$gustavoId' AND NEW.blocked = 1 " +
                "BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        try {
            assertTrue(runCatching { acoesComAviso.bloquearComFotos(listOf(felipeId, gustavoId)) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS nao_bloqueia_segunda")
        }
        assertEquals("PENDING", dao.outboxMessage("reply:ev-rb-bloq")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:ev-rb-bloq"))
        assertEquals(listOf(expectedPaulo), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test
    fun `religarELimpar records unsent confirmation warning with previous client and skips when transaction fails`() = runBlocking {
        val (acoesComAviso, settings) = acoesComRegistro()
        dao.saveClient(cliente("prov-rel", "Rogério Dias", source = "whatsapp", confirmado = false))
        dao.saveClient(cliente("c-roberto", "Roberto Leal", "34998113333"))
        dao.insertAppointment(horario("apt-rog", "prov-rel", at("14:00", "2026-12-21")))
        dao.saveMessagingBinding(conversa(gustavoId, "Rogério", "prov-rel"))
        dao.enqueue(OutboxEntity("reply:ev-rel-limpar", gustavoId, "Horário confirmado", "confirm:ev-rel-limpar|a:apt-rog"))

        assertTrue(acoesComAviso.religarELimpar(gustavoId, "c-roberto", now))
        assertEquals("c-roberto", dao.messagingBinding(gustavoId)?.clientId)
        assertEquals("CANCELLED", dao.outboxMessage("reply:ev-rel-limpar")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-rel-limpar"))
        val expectedRogerio = "A resposta para Rogério Dias já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expectedRogerio), settings.dismissedConfirmationWarnings.map { it.message })

        // Falha ao apagar o cliente provisório órfão (depois do relink interno) desfaz tudo e não gera aviso.
        dao.saveClient(cliente("prov-rb", "Tiago Costa", source = "whatsapp", confirmado = false))
        dao.saveClient(cliente("c-dest-rb", "Davi Alves", "34998114444"))
        dao.saveMessagingBinding(conversa(outraId, "Tiago", "prov-rb"))
        dao.enqueue(OutboxEntity("reply:ev-rel-rb", outraId, "Horário confirmado", "confirm:ev-rel-rb|a:apt-rb"))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER nao_apaga_prov_religar BEFORE DELETE ON clients BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        try {
            assertTrue(runCatching { acoesComAviso.religarELimpar(outraId, "c-dest-rb", now) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS nao_apaga_prov_religar")
        }
        assertEquals("prov-rb", dao.messagingBinding(outraId)?.clientId)
        assertEquals("PENDING", dao.outboxMessage("reply:ev-rel-rb")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:ev-rel-rb"))
        assertEquals(listOf(expectedRogerio), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test
    fun `preBloquearCliente truncates at 120 without splitting surrogate pair`() = runBlocking {
        dao.saveClient(cliente("c-emoji", "Cliente Emoji", "34996547788", source = "contatos"))
        assertTrue(acoes.preBloquearCliente("c-emoji", "A".repeat(119) + "\uD83D\uDE0E"))
        val cortado = requireNotNull(dao.messagingBinding(preBlockId("cliente:c-emoji")))
        assertEquals("A".repeat(119), cortado.displayLabel)
        assertFalse(cortado.displayLabel.last().isHighSurrogate())

        dao.saveClient(cliente("c-emoji-ok", "Cliente Emoji Ok", "34996547799", source = "contatos"))
        assertTrue(acoes.preBloquearCliente("c-emoji-ok", "B".repeat(118) + "\uD83D\uDE0E"))
        val inteiro = requireNotNull(dao.messagingBinding(preBlockId("cliente:c-emoji-ok")))
        assertEquals("B".repeat(118) + "\uD83D\uDE0E", inteiro.displayLabel)
    }

    @Test(timeout = 30_000)
    fun `undo pulls back future pausedAt beyond tolerance for normal pause and loop-breaker HUMAN wait`() = runBlocking {
        val undoAt = at("09:12")
        val beyondFuture = undoAt + FUTURE_GENERATION_TOLERANCE_MS + 1L

        // 1. Pausa normal com pausedAt além da tolerância futura: puxada para undoAt.
        dao.saveClient(cliente("c-pausa", "Bruno Futuro"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Futuro", "c-pausa", paused = true, pausedAt = beyondFuture))
        val fotosPausa = acoes.bloquearComFotos(listOf(brunoId))
        assertEquals(1, fotosPausa.size)
        assertTrue(acoes.desfazerBloqueios(fotosPausa, undoAt))
        val pausaRestaurada = requireNotNull(dao.messagingBinding(brunoId))
        assertFalse(pausaRestaurada.blocked)
        assertTrue(pausaRestaurada.paused)
        assertEquals(undoAt, pausaRestaurada.pausedAt)

        // 2. Espera de loop-breaker em HUMAN (paused = false, invalidStreak = 3) com pausedAt no futuro: puxada para undoAt.
        dao.saveClient(cliente("c-loop", "Felipe Loop"))
        dao.saveMessagingBinding(
            conversa(
                felipeId,
                "Felipe Loop",
                "c-loop",
                paused = false,
                pausedAt = beyondFuture,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            ),
        )
        dao.saveConversation(sessao(felipeId, "c-loop", "HUMAN", at("09:05")))
        val fotosLoop = acoes.bloquearComFotos(listOf(felipeId))
        assertEquals(1, fotosLoop.size)
        assertNull(dao.conversation(felipeId))
        assertTrue(acoes.desfazerBloqueios(fotosLoop, undoAt))
        val loopRestaurado = requireNotNull(dao.messagingBinding(felipeId))
        assertFalse(loopRestaurado.blocked)
        assertFalse(loopRestaurado.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, loopRestaurado.invalidStreak)
        assertEquals(undoAt, loopRestaurado.pausedAt)
        assertEquals("HUMAN", dao.conversation(felipeId)?.step)

        // 3. Com now = 0L e pausedAt além da tolerância, coerceAtLeast(1L) evita transformar em pausa permanente (0L).
        dao.saveClient(cliente("c-zero", "Gustavo Zero"))
        dao.saveMessagingBinding(
            conversa(
                gustavoId,
                "Gustavo Zero",
                "c-zero",
                paused = true,
                pausedAt = FUTURE_GENERATION_TOLERANCE_MS + 1L,
                automationSince = 0L,
            ),
        )
        val fotosZero = acoes.bloquearComFotos(listOf(gustavoId))
        assertEquals(1, fotosZero.size)
        assertTrue(acoes.desfazerBloqueios(fotosZero, 0L))
        assertEquals(1L, requireNotNull(dao.messagingBinding(gustavoId)).pausedAt)
    }

    @Test(timeout = 30_000)
    fun `undo preserves pausedAt when permanent zero, within future tolerance boundary, or unanswered human limit pause`() = runBlocking {
        val undoAt = at("09:12")
        val exactBoundary = undoAt + FUTURE_GENERATION_TOLERANCE_MS
        val farFuture = undoAt + FUTURE_GENERATION_TOLERANCE_MS + 60_000L

        // 1. Pausa permanente (pausedAt == 0L) continua 0L.
        dao.saveClient(cliente("c-perm", "Bruno Permanente"))
        dao.saveMessagingBinding(conversa(brunoId, "Bruno Permanente", "c-perm", paused = true, pausedAt = 0L))
        val fotosPerm = acoes.bloquearComFotos(listOf(brunoId))
        assertTrue(acoes.desfazerBloqueios(fotosPerm, undoAt))
        assertEquals(0L, requireNotNull(dao.messagingBinding(brunoId)).pausedAt)

        // 2. pausedAt exatamente no limite da tolerância (now + FUTURE_GENERATION_TOLERANCE_MS) é preservado.
        dao.saveClient(cliente("c-borda", "Felipe Borda"))
        dao.saveMessagingBinding(conversa(felipeId, "Felipe Borda", "c-borda", paused = true, pausedAt = exactBoundary))
        val fotosBorda = acoes.bloquearComFotos(listOf(felipeId))
        assertTrue(acoes.desfazerBloqueios(fotosBorda, undoAt))
        assertEquals(exactBoundary, requireNotNull(dao.messagingBinding(felipeId)).pausedAt)

        // 3. Pedido de barbeiro sem resposta pausado por limite (isUnansweredHumanLimitPause) preserva pausedAt mesmo no futuro.
        dao.saveClient(cliente("c-human-limit", "Gustavo Limite"))
        dao.saveMessagingBinding(
            conversa(
                gustavoId,
                "Gustavo Limite",
                "c-human-limit",
                paused = true,
                pausedAt = farFuture,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            ),
        )
        dao.saveConversation(sessao(gustavoId, "c-human-limit", "HUMAN", at("09:05")))
        val fotosHumanLimit = acoes.bloquearComFotos(listOf(gustavoId))
        assertTrue(acoes.desfazerBloqueios(fotosHumanLimit, undoAt))
        val humanRestaurado = requireNotNull(dao.messagingBinding(gustavoId))
        assertTrue(humanRestaurado.paused)
        assertEquals(farFuture, humanRestaurado.pausedAt)
        assertEquals("HUMAN", dao.conversation(gustavoId)?.step)
    }
}
