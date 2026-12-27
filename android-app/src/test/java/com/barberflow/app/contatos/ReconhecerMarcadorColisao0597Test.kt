package com.barberflow.app.contatos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Regressões do lote 0.5.97-reconhecer-marcador: sem dono único (e fora de conversa separada),
 * [reconhecerNaPrimeiraMensagem] nunca pode apagar marcador de cliente existente por ordem SHA-256
 * de `conversationId`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReconhecerMarcadorColisao0597Test {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val fake = FakeMessagingAdapter()
    private val clock = Instant.parse("2026-12-27T12:00:00Z").toEpochMilli()
    private val chat = "wa:" + "a".repeat(64)
    private val chat2 = "wa:" + "b".repeat(64)
    private var fonteDoApp: ContatosFonte? = null

    @Before
    fun setUp() = runBlocking {
        fonteDoApp = FonteDeContatos.atual
        FonteDeContatos.atual = null
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
    }

    @After
    fun tearDown() {
        FonteDeContatos.atual = fonteDoApp
        db.close()
    }

    private fun processor() = OperationalMessageProcessor(db, fake, { true }, now = { clock })

    private fun batch(id: String, label: String, key: String, body: String = "oi", time: Long = clock, own: Boolean = false) =
        OperationalBatch(id, OperationalIdentitySource.SHORTCUT, label, listOf(OperationalEvent(key, body, time, own)))

    private suspend fun marcador(semente: String, nome: String, clientId: String? = null, marcadoEm: Long? = clock - 1_000L): String {
        val id = preBlockId(semente)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(id, nome, clientId, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        if (marcadoEm != null) {
            db.dao().insertEvent(InboundEventEntity(marcadoEventKey(id), marcadoEm))
        }
        return id
    }

    @Test
    fun `marker for existing client with lower hash is preserved while unlinked marker is consumed`() = runBlocking {
        db.dao().saveClient(ClientEntity("c2", "João", "(34) 99877-1203"))
        val m2 = marcador("cliente:c2", "João", clientId = "c2")
        val m1 = marcador("lookup-m1", "João", clientId = null)
        assertTrue("premissa: hash de c2 vem antes no ORDER BY conversationId", m2 < m1)

        assertNull(processor().process(batch(chat, "João", "e1")))

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertTrue(bloqueada.paused)
        assertNull("sem certeza de quem escreveu, não vincula cliente", bloqueada.clientId)
        assertFalse(isContactPreBlock(bloqueada))
        assertNull("marcador sem cliente deve ser consumido", bindings.get(m1))
        assertEquals(0, db.dao().inboundEventCount(marcadoEventKey(m1)))
        val preservado = requireNotNull(bindings.get(m2))
        assertTrue("marcador de c2 precisa continuar bloqueado sem escrever", isContactPreBlock(preservado))
        assertEquals("c2", preservado.clientId)
        assertEquals(1, db.dao().inboundEventCount(marcadoEventKey(m2)))
        assertEquals(listOf(m2), db.clientesDao().contactPreBlocks().map { it.conversationId })
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().outboxMessages().isEmpty())
    }

    @Test
    fun `two markers for distinct existing clients block without client and preserve both markers`() = runBlocking {
        db.dao().saveClient(ClientEntity("c1", "João", "(34) 99111-0001"))
        db.dao().saveClient(ClientEntity("c2", "João", "(34) 99222-0002"))
        val m2 = marcador("lookup-c2", "João", clientId = "c2")
        val m1 = marcador("lookup-c1", "João", clientId = "c1")
        assertTrue("premissa: m2 tem hash menor que m1", m2 < m1)

        bindings.observe(chat, "João", clock)

        val primeira = requireNotNull(bindings.get(chat))
        assertTrue(primeira.blocked)
        assertNull(primeira.clientId)
        assertNotNull("c1 continua protegido", bindings.get(m1))
        assertNotNull("c2 continua protegido", bindings.get(m2))
        assertEquals(listOf(m2, m1), db.clientesDao().contactPreBlocks().map { it.conversationId })
        assertEquals(1, db.dao().inboundEventCount(marcadoEventKey(m1)))
        assertEquals(1, db.dao().inboundEventCount(marcadoEventKey(m2)))

        // Segunda conversa homônima continua nascendo bloqueada sem apagar nenhum marcador de cliente real.
        bindings.observe(chat2, "João", clock + 1_000L)
        val segunda = requireNotNull(bindings.get(chat2))
        assertTrue(segunda.blocked)
        assertNull(segunda.clientId)
        assertEquals(listOf(m2, m1), db.clientesDao().contactPreBlocks().map { it.conversationId })
    }

    @Test
    fun `two markers for the same existing client link to that client and consume both`() = runBlocking {
        db.dao().saveClient(ClientEntity("c1", "João", "(34) 99111-0001"))
        val m1 = marcador("lookup-c1", "João", clientId = "c1")
        val m2 = marcador("cliente:c1", "João", clientId = "c1")

        bindings.observe(chat, "João", clock)

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertEquals("c1", bloqueada.clientId)
        assertNull(bindings.get(m1))
        assertNull(bindings.get(m2))
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
        assertEquals(0, db.dao().inboundEventCount(marcadoEventKey(m1)))
        assertEquals(0, db.dao().inboundEventCount(marcadoEventKey(m2)))
    }

    @Test
    fun `marker for existing client with lower hash is preserved while orphan marker is consumed`() = runBlocking {
        db.dao().saveClient(ClientEntity("c2", "João", "(34) 99222-0002"))
        val m2 = marcador("cliente:c2", "João", clientId = "c2")
        val m1 = marcador("lookup-fant-1", "João", clientId = "fantasma")
        assertTrue("premissa: hash de c2 vem antes do marcador órfão", m2 < m1)

        bindings.observe(chat, "João", clock)

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertNull("conflito com órfão não vincula cliente", bloqueada.clientId)
        assertNull("marcador órfão deve ser consumido", bindings.get(m1))
        assertEquals(0, db.dao().inboundEventCount(marcadoEventKey(m1)))
        val preservado = requireNotNull(bindings.get(m2))
        assertTrue(isContactPreBlock(preservado))
        assertEquals("c2", preservado.clientId)
        assertEquals(listOf(m2), db.clientesDao().contactPreBlocks().map { it.conversationId })
    }

    @Test
    fun `unlinked marker is consumed before orphan marker regardless of hash order`() = runBlocking {
        // Caso 1: marcador sem cliente tem hash menor que o órfão.
        val semClienteMenor = marcador("lookup-null-2", "Pedro", clientId = null)
        val orfaoMaior = marcador("lookup-fant-1", "Pedro", clientId = "fantasma-1")
        assertTrue(semClienteMenor < orfaoMaior)

        bindings.observe(chat, "Pedro", clock)

        val b1 = requireNotNull(bindings.get(chat))
        assertTrue(b1.blocked)
        assertNull(b1.clientId)
        assertNull("sem cliente sai primeiro quando tem hash menor", bindings.get(semClienteMenor))
        assertNotNull("órfão fica quando existe marcador sem cliente", bindings.get(orfaoMaior))

        // Caso 2: marcador órfão tem hash menor que o marcador sem cliente.
        val orfaoMenor = marcador("lookup-fant-2", "Lucas", clientId = "fantasma-2")
        val semClienteMaior = marcador("lookup-null-1", "Lucas", clientId = null)
        assertTrue(orfaoMenor < semClienteMaior)

        bindings.observe(chat2, "Lucas", clock)

        val b2 = requireNotNull(bindings.get(chat2))
        assertTrue(b2.blocked)
        assertNull(b2.clientId)
        assertNull("sem cliente sai primeiro mesmo com hash maior", bindings.get(semClienteMaior))
        assertNotNull("órfão fica quando existe marcador sem cliente", bindings.get(orfaoMenor))
    }

    @Test
    fun `orphan marker alone or duplicated consumes one orphan per conversation`() = runBlocking {
        val m1 = marcador("lookup-fant-1", "Felipe Ramos", clientId = "apagado")
        val m2 = marcador("lookup-fant-2", "Felipe Ramos", clientId = "apagado")
        assertTrue(m1 < m2)

        bindings.observe(chat, "Felipe Ramos", clock)

        val primeira = requireNotNull(bindings.get(chat))
        assertTrue(primeira.blocked)
        assertNull(primeira.clientId)
        assertNull("primeiro órfão consumido", bindings.get(m1))
        assertNotNull("segundo órfão fica para próxima conversa", bindings.get(m2))

        bindings.observe(chat2, "Felipe Ramos", clock + 1_000L)

        val segunda = requireNotNull(bindings.get(chat2))
        assertTrue(segunda.blocked)
        assertNull(segunda.clientId)
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
    }

    @Test
    fun `unlinked multi-number marker is kept without deleting existing client marker of lower hash`() = runBlocking {
        db.dao().saveClient(ClientEntity("c2", "Ana", "(34) 99222-0002"))
        val m2 = marcador("lookup-c2-v", "Ana", clientId = "c2")
        val m1 = marcador("lookup-null-v", "Ana", clientId = null)
        db.dao().insertEvent(InboundEventEntity(variosEventKey(m1), clock - 500L))
        assertTrue(m2 < m1)

        bindings.observe(chat, "Ana", clock)

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertNull(bloqueada.clientId)
        assertNotNull("marcador com varios: não é apagado", bindings.get(m1))
        assertEquals(1, db.dao().inboundEventCount(variosEventKey(m1)))
        assertNotNull("marcador de c2 também continua protegido", bindings.get(m2))
        assertEquals(listOf(m2, m1), db.clientesDao().contactPreBlocks().map { it.conversationId })
    }

    @Test
    fun `owner-first recognizable conversation preserves existing client marker and consumes unlinked marker`() = runBlocking {
        db.dao().saveClient(ClientEntity("c2", "Carlos", "(34) 99333-0003"))
        val m2 = marcador("lookup-m2", "Carlos", clientId = "c2")
        val m1 = marcador("lookup-m1", "Carlos", clientId = null)
        assertTrue(m2 < m1)

        // Só a fala da dona chegou primeiro: a conversa segue reconhecível.
        processor().process(batch(chat, "Carlos", "dono-1", "Já respondo", time = clock - 1_000L, own = true))
        val stub = requireNotNull(bindings.get(chat))
        assertTrue(ehConversaDaDonaSemCliente(stub))

        assertNull(processor().process(batch(chat, "Carlos", "e1", "Oi", time = clock)))

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertTrue(bloqueada.paused)
        assertEquals(0L, bloqueada.pausedAt)
        assertNull(bloqueada.clientId)
        assertNull("marcador sem cliente consumido", bindings.get(m1))
        assertNotNull("marcador de c2 preservado", bindings.get(m2))
        assertNull(db.dao().conversation(chat))
        assertTrue(fake.sent.isEmpty())
    }
}
