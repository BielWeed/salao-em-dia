package com.barberflow.app.contatos

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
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
import com.barberflow.app.messaging.OwnerNotice
import com.barberflow.app.messaging.SendResult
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
 * O robô reconhece quem o dono já trouxe dos contatos na PRIMEIRA mensagem. Só nomes do elenco inventado do desenho.
 * Quando o assunto é "quem pode ser reconhecido", o teste de cada borda diz o que NÃO pode acontecer.
 *
 * Ligar a cliente só vale com a agenda do celular na mão (permissão, UM contato com o nome, telefone igual): o [FonteFalsa]
 * faz o papel da agenda. Marcador de bloqueio não precisa da agenda.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReconhecerNaPrimeiraMensagemTest {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var fonte: FonteFalsa
    private val fake = FakeMessagingAdapter()
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chat = "wa:" + "a".repeat(64)
    private val chat2 = "wa:" + "b".repeat(64)
    private val telefone = "34 99877-1203"
    private val telefoneNaAgenda = "(34) 99877-1203"

    /** A agenda do celular de mentira. Marca se foi lida de dentro de uma transação do Room (não pode). */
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

    private var fonteDoApp: ContatosFonte? = null

    @Before fun setUp() = runBlocking {
        fonteDoApp = FonteDeContatos.atual
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        fonte = FonteFalsa()
        FonteDeContatos.atual = fonte
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        FonteDeContatos.atual = fonteDoApp
        db.close()
    }

    private fun processor(now: Long = clock) = OperationalMessageProcessor(db, fake, { true }, now = { now })
    private fun batch(id: String, label: String, key: String, body: String = "oi", time: Long = clock, own: Boolean = false) =
        OperationalBatch(id, OperationalIdentitySource.SHORTCUT, label, listOf(OperationalEvent(key, body, time, own)))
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

    @Test fun `the app installs the real source of contacts at startup`() {
        assertTrue("o app põe a fonte da agenda ao abrir", fonteDoApp is AndroidContatosFonte)
    }

    // ---- Marcador de bloqueio ----------------------------------------------------------------------------------------

    @Test fun `pre-blocked name is born blocked and the robot stays silent`() = runBlocking {
        db.dao().saveClient(ClientEntity("bruno", "Bruno Lima", "34 99811-2020", source = encodeOrigem(OrigemCliente.Contatos("Bruno Lima"))))
        val marcadorId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")

        // O WhatsApp põe marca invisível e caixa diferente: a chave de nome é a mesma.
        processor().process(batch(chat, "\u200Ebruno  LIMA", "e1"))

        val nasceu = bindings.get(chat)!!
        assertTrue(nasceu.blocked)
        assertTrue(nasceu.paused)
        assertEquals("bruno", nasceu.clientId)
        assertTrue("conversa de verdade tem hora: não pode parecer marcador", nasceu.lastSeenAt > 0)
        assertFalse(isContactPreBlock(nasceu))
        assertNull("o marcador é apagado", bindings.get(marcadorId))
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
        assertTrue("robô calado", fake.sent.isEmpty())
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertNull(db.dao().conversation(chat))
        assertEquals("nenhum cliente novo", 1, clientCount())
        assertEquals("marcador não precisa da agenda", 0, fonte.chamadas)

        // Segunda mensagem: continua bloqueado e calado.
        processor().process(batch(chat, "Bruno Lima", "e2", "tem horário?"))
        assertTrue(bindings.get(chat)!!.blocked)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `pre-block blocks even without permission to read contacts`() = runBlocking {
        fonte.leitura = LeituraContatos.SemPermissao
        marcador("lookup-gelo", "Distribuidora Gelo")
        bindings.observe(chat, "Distribuidora Gelo", clock)
        assertTrue(bindings.get(chat)!!.blocked)
    }

    @Test fun `two pre-blocks with no client and the same name block two conversations`() = runBlocking {
        val m1 = marcador("lookup-r1", "Rodrigo Alves")
        val m2 = marcador("lookup-r2", "Rodrigo Alves")

        bindings.observe(chat, "Rodrigo Alves", clock)
        bindings.observe(chat2, "Rodrigo Alves", clock)

        for (c in listOf(chat, chat2)) {
            val b = bindings.get(c)!!
            assertTrue(c, b.blocked)
            assertNull(c, b.clientId)
            assertFalse(c, isContactPreBlock(b))
        }
        assertNull(bindings.get(m1))
        assertNull(bindings.get(m2))
    }

    @Test fun `homonymous pre-blocks are born blocked without a client and preserve both client markers`() = runBlocking {
        db.dao().saveClient(ClientEntity("x", "Rodrigo Alves", ""))
        db.dao().saveClient(ClientEntity("y", "Rodrigo Alves", ""))
        val mx = marcador("lookup-x", "Rodrigo Alves", clientId = "x")
        val my = marcador("lookup-y", "Rodrigo Alves", clientId = "y")

        bindings.observe(chat, "Rodrigo Alves", clock)

        val b = bindings.get(chat)!!
        assertTrue(b.blocked)
        assertNull("sem certeza de quem é, não guarda cliente", b.clientId)
        // A ordem de conversationId (SHA-256) não pode apagar o marcador de um cliente real existente.
        assertEquals(2, db.clientesDao().contactPreBlocks().size)
        assertNotNull("marcador de x continua protegido", bindings.get(mx))
        assertNotNull("marcador de y continua protegido", bindings.get(my))
    }

    @Test fun `two pre-blocks of the same client are the same block and both go away`() = runBlocking {
        db.dao().saveClient(ClientEntity("mae", "Mãe", ""))
        marcador("lookup-mae", "Mãe", clientId = "mae")
        marcador("cliente:mae", "Mãe", clientId = "mae")

        bindings.observe(chat, "Mãe", clock)

        assertEquals("mae", bindings.get(chat)!!.clientId)
        assertTrue(bindings.get(chat)!!.blocked)
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
    }

    @Test fun `pre-block whose client was deleted is born blocked without client`() = runBlocking {
        marcador("lookup-fantasma", "Felipe Ramos", clientId = "apagado")
        bindings.observe(chat, "Felipe Ramos", clock)
        val b = bindings.get(chat)!!
        assertTrue(b.blocked)
        assertNull(b.clientId)
    }

    @Test fun `pre-block wins over an imported contact with the same name`() = runBlocking {
        contato("andre", "André Souza", OrigemCliente.Contatos("André Souza"))
        agenda(celular("André Souza"))
        marcador("lookup-andre", "André Souza", clientId = "andre")

        bindings.observe(chat, "André Souza", clock)

        assertTrue(bindings.get(chat)!!.blocked)
        assertEquals("andre", bindings.get(chat)!!.clientId)
        // O cliente não foi tocado: continua esperando.
        assertEquals(OrigemCliente.Contatos("André Souza"), decodeOrigem(db.dao().client("andre")!!.source))
    }

    // ---- Cliente dos contatos: ligar só com a agenda confirmando -------------------------------------------------------

    @Test fun `imported contact is linked once and the robot greets by name without asking`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos(nomeNoWhatsApp = "Gustavo Reis", apelido = "Gu do gelo"))
        agenda(celular("Gustavo Reis"), celular("Outra Pessoa", "(34) 99000-0000"))

        processor().process(batch(chat, "Gustavo Reis", "e1"))

        val ligada = bindings.get(chat)!!
        assertEquals("gustavo", ligada.clientId)
        assertFalse(ligada.paused)
        assertFalse(ligada.blocked)
        assertEquals("Gustavo Reis", ligada.displayLabel)
        assertEquals("nenhum cliente novo", 1, clientCount())
        // O nome pendente some; o apelido fica.
        assertEquals(OrigemCliente.Contatos(null, "Gu do gelo"), decodeOrigem(db.dao().client("gustavo")!!.source))
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(1, fonte.chamadas)
        assertFalse("a agenda é lida FORA da transação do Room", fonte.lidaDentroDeTransacao)
    }

    @Test fun `recognizing the first message keeps the contact key and the rest of the client`() = runBlocking {
        // O cliente que a importação (T13) cria leva a chave do contato: é só por ela que o nome novo dele é aprendido (T14).
        val chave = preBlockId("k-gustavo")
        db.dao().saveClient(
            ClientEntity(
                "gustavo", "Gustavo Reis", telefone, source = encodeOrigem(OrigemCliente.Contatos("Gustavo Reis", "Gu do gelo", chave)),
                nameConfirmed = true,
            ),
        )
        val antes = db.dao().client("gustavo")!!
        agenda(celular("Gustavo Reis"))

        processor().process(batch(chat, "Gustavo Reis", "e1"))

        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        val depois = db.dao().client("gustavo")!!
        assertEquals(
            "o nome pendente some; o apelido e a chave ficam",
            OrigemCliente.Contatos(nomeNoWhatsApp = null, apelido = "Gu do gelo", chaveHash = chave),
            decodeOrigem(depois.source),
        )
        assertEquals("só a origem muda no cliente", antes.copy(source = depois.source), depois)
    }

    @Test fun `imported contact without alias ends with plain contatos source`() = runBlocking {
        contato("renato", "Renato Dias", OrigemCliente.Contatos("Renato Dias"))
        agenda(celular("Renato Dias"))
        bindings.observe(chat, "Renato Dias", clock)
        assertEquals("contatos", db.dao().client("renato")!!.source)
        assertEquals("renato", bindings.get(chat)!!.clientId)
    }

    @Test fun `contact matched by alias is linked too`() = runBlocking {
        contato("marcos", "Marcos Silva", OrigemCliente.Contatos(nomeNoWhatsApp = "Marcos S.", apelido = "Marquinhos"))
        agenda(celular("Marquinhos"))
        bindings.observe(chat, "marquinhos", clock)
        assertEquals("marcos", bindings.get(chat)!!.clientId)
    }

    @Test fun `two Marias in the agenda and one imported never link and the robot asks the name`() = runBlocking {
        contato("maria", "Maria Souza", OrigemCliente.Contatos("Maria"), phone = "34 99111-0001")
        agenda(celular("Maria", "(34) 99111-0001", id = 1), celular("Maria", "(34) 99222-0002", id = 2))

        // A outra Maria escreve.
        processor().process(batch(chat, "Maria", "e1"))

        val b = bindings.get(chat)!!
        assertNotEquals("maria", b.clientId)
        val novo = db.dao().client(b.clientId!!)!!
        assertEquals("whatsapp", novo.source)
        assertFalse(novo.nameConfirmed)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria")!!.source))
        assertEquals(2, clientCount())
    }

    @Test fun `without permission to read contacts it never links`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        fonte.leitura = LeituraContatos.SemPermissao
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(OrigemCliente.Contatos("Gustavo Reis"), decodeOrigem(db.dao().client("gustavo")!!.source))
    }

    @Test fun `without a source of contacts at all it never links`() = runBlocking {
        FonteDeContatos.atual = null
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `a failed read of contacts never links`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        fonte.leitura = LeituraContatos.Falhou
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `a source that throws never links and never breaks observe`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        FonteDeContatos.atual = object : ContatosFonte {
            override suspend fun ler(): LeituraContatos = throw IllegalStateException("celular não respondeu")
        }
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNotNull(bindings.get(chat))
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `an agenda without the name never links`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Outra Pessoa"))
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
        agenda()
        bindings.observe(chat2, "Gustavo Reis", clock)
        assertNull(bindings.get(chat2)!!.clientId)
    }

    @Test fun `same name with a different phone never links`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"), phone = "34 99111-0001")
        agenda(celular("Gustavo Reis", "(34) 99222-0002"))
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `client without phone never links`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"), phone = "")
        agenda(celular("Gustavo Reis"))
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `a contact with two numbers links when any of them is the client phone`() = runBlocking {
        contato("paulo", "Paulo Freitas", OrigemCliente.Contatos("Paulo Freitas"), phone = "34 99333-0003")
        agenda(ContatoCelular(7, "k7", "Paulo Freitas", listOf(NumeroContato("(34) 3333-1111", null, 3, null), NumeroContato("(34) 99333-0003", null, 2, null))))
        bindings.observe(chat, "Paulo Freitas", clock)
        assertEquals("paulo", bindings.get(chat)!!.clientId)
    }

    @Test fun `unknown name never reads the agenda`() = runBlocking {
        bindings.observe(chat, "Estranho Total", clock)
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        bindings.observe(chat2, "Outro Estranho", clock)
        assertEquals(0, fonte.chamadas)
    }

    @Test fun `two imported clients with the same name never link`() = runBlocking {
        contato("rafael-1", "Rafael", OrigemCliente.Contatos("Rafael"), phone = "34 99111-0001")
        contato("rafael-2", "Rafael", OrigemCliente.Contatos("rafael"), phone = "34 99111-0002")
        agenda(celular("Rafael", "(34) 99111-0001", id = 1))

        bindings.observe(chat, "Rafael", clock)

        assertNull(bindings.get(chat)!!.clientId)
        assertFalse(bindings.get(chat)!!.blocked)
        assertEquals(OrigemCliente.Contatos("Rafael"), decodeOrigem(db.dao().client("rafael-1")!!.source))
        assertEquals(OrigemCliente.Contatos("rafael"), decodeOrigem(db.dao().client("rafael-2")!!.source))
    }

    @Test fun `name of one client equal to alias of another is ambiguous and never links`() = runBlocking {
        contato("a", "Carlos Mendes", OrigemCliente.Contatos(nomeNoWhatsApp = "Carlos Mendes"), phone = "34 99111-0003")
        contato("b", "Diego Costa", OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa", apelido = "Carlos Mendes"), phone = "34 99111-0004")
        agenda(celular("Carlos Mendes", "(34) 99111-0003"))
        bindings.observe(chat, "Carlos Mendes", clock)
        assertNull(bindings.get(chat)!!.clientId)
    }

    @Test fun `manual client named Maria is still never linked`() = runBlocking {
        db.dao().saveClient(ClientEntity("maria-manual", "Maria", ""))
        db.dao().saveClient(ClientEntity("maria-robo", "Maria", "", source = "whatsapp", nameConfirmed = false))
        // Cliente dos contatos SEM nome pendente (nome repetido na hora de trazer): nenhuma ligação automática.
        contato("maria-contatos", "Maria", OrigemCliente.Contatos())
        agenda(celular("Maria"))

        bindings.observe(chat, "Maria", clock)

        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(3, clientCount())
    }

    @Test fun `label starting with tilde or phone-like never links`() = runBlocking {
        contato("thiago", "Thiago", OrigemCliente.Contatos("~Thiago"), phone = "34 99111-0005")
        contato("fone", "Fulano", OrigemCliente.Contatos("+55 34 99877-1203"), phone = "34 99111-0006")
        contato("conv", "Conversa", OrigemCliente.Contatos("Conversa"), phone = "34 99111-0007")
        agenda(celular("~Thiago", "(34) 99111-0005", id = 1), celular("Conversa", "(34) 99111-0007", id = 2))
        val m1 = marcador("lookup-til", "~Thiago")
        val m2 = marcador("lookup-fone", "+55 34 99877-1203")
        val m3 = marcador("lookup-conv", "Conversa")

        bindings.observe(chat, "~Thiago", clock)
        bindings.observe("wa:" + "c".repeat(64), "+55 34 99877-1203", clock)
        bindings.observe("wa:" + "d".repeat(64), "\u202A+55\u00A034\u00A099877-1203\u202C", clock)
        bindings.observe("wa:" + "e".repeat(64), "Conversa", clock)
        bindings.observe("wa:" + "f".repeat(64), "", clock)

        for (id in listOf(chat, "wa:" + "c".repeat(64), "wa:" + "d".repeat(64), "wa:" + "e".repeat(64), "wa:" + "f".repeat(64))) {
            val b = bindings.get(id)!!
            assertNull(id, b.clientId)
            assertFalse(id, b.blocked)
        }
        for (m in listOf(m1, m2, m3)) assertNotNull("marcador intacto", bindings.get(m))
        assertEquals(OrigemCliente.Contatos("~Thiago"), decodeOrigem(db.dao().client("thiago")!!.source))
    }

    @Test fun `second conversation with the same name becomes a new unconfirmed client`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))
        processor().process(batch(chat, "Gustavo Reis", "e1"))
        assertEquals("gustavo", bindings.get(chat)!!.clientId)

        processor().process(batch(chat2, "Gustavo Reis", "e2"))

        val segunda = bindings.get(chat2)!!
        assertNotEquals("gustavo", segunda.clientId)
        val novo = db.dao().client(segunda.clientId!!)!!
        assertEquals("whatsapp", novo.source)
        assertFalse(novo.nameConfirmed)
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(2, clientCount())
    }

    @Test fun `observe of an existing conversation never runs recognition`() = runBlocking {
        bindings.observe(chat, "Paulo Freitas", clock - 1000)
        contato("paulo", "Paulo Freitas", OrigemCliente.Contatos("Paulo Freitas"))
        agenda(celular("Paulo Freitas"))
        val m = marcador("lookup-paulo", "Paulo Freitas", clientId = "paulo")

        bindings.observe(chat, "Paulo Freitas", clock)

        val b = bindings.get(chat)!!
        assertNull(b.clientId)
        assertFalse(b.blocked)
        assertEquals(clock, b.lastSeenAt)
        assertNotNull("marcador intacto", bindings.get(m))
        assertEquals(OrigemCliente.Contatos("Paulo Freitas"), decodeOrigem(db.dao().client("paulo")!!.source))
        assertEquals("nem lê a agenda", 0, fonte.chamadas)
    }

    @Test fun `recognition runs before the quota of 100 unknown conversations`() = runBlocking {
        repeat(100) { i ->
            bindings.observe("wa:" + "%064x".format(i + 1), "Desconhecido $i", clock - 1000)
        }
        // Cota cheia: um desconhecido novo continua sem vaga (comportamento de hoje).
        bindings.observe(chat2, "Estranho", clock)
        assertNull(bindings.get(chat2))

        contato("lucas", "Lucas Andrade", OrigemCliente.Contatos("Lucas Andrade"))
        agenda(celular("Lucas Andrade"))
        marcador("lookup-gelo", "Distribuidora Gelo")
        bindings.observe(chat, "Lucas Andrade", clock)
        bindings.observe("wa:" + "9".repeat(64), "Distribuidora Gelo", clock)

        assertEquals("lucas", bindings.get(chat)!!.clientId)
        assertTrue(bindings.get("wa:" + "9".repeat(64))!!.blocked)
    }

    @Test fun `client that already has any conversation is never linked again`() = runBlocking {
        contato("diego", "Diego Costa", OrigemCliente.Contatos("Diego Costa"))
        agenda(celular("Diego Costa"))
        // Conversa bloqueada pelo dono (outra) ligada ao cliente.
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(chat2, "Diego", "diego", paused = true, lastSeenAt = clock - 5000, blocked = true),
        )
        bindings.observe(chat, "Diego Costa", clock)
        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(OrigemCliente.Contatos("Diego Costa"), decodeOrigem(db.dao().client("diego")!!.source))
    }

    @Test fun `client with its own pre-block under another label is not linked`() = runBlocking {
        contato("carlos", "Carlos Mendes", OrigemCliente.Contatos("Carlos Mendes"))
        agenda(celular("Carlos Mendes"))
        marcador("lookup-carlos", "Carlos M.", clientId = "carlos")
        bindings.observe(chat, "Carlos Mendes", clock)
        assertNull(bindings.get(chat)!!.clientId)
        assertFalse(bindings.get(chat)!!.blocked)
    }

    @Test fun `recognition twice is idempotent`() = runBlocking {
        contato("lucas", "Lucas Andrade", OrigemCliente.Contatos("Lucas Andrade"))
        agenda(celular("Lucas Andrade"))
        bindings.observe(chat, "Lucas Andrade", clock)
        val primeira = bindings.get(chat)!!
        bindings.observe(chat, "Lucas Andrade", clock + 10)
        assertEquals(primeira.clientId, bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
        assertEquals(1, db.clientesDao().bindingsOfClientAll("lucas").size)
    }

    // ---- O dono escreve primeiro ---------------------------------------------------------------------------------------

    /** A conversa que o processador cria quando só a fala do dono chegou (sem passar pelo `observe`). */
    private suspend fun donaEscrevePrimeiro(id: String, label: String, key: String) {
        processor().process(batch(id, label, key, "Já respondi", time = clock - 1, own = true))
        val stub = bindings.get(id)!!
        assertTrue("premissa: é a conversa criada pela fala da dona", ehConversaDaDonaSemCliente(stub))
    }

    @Test fun `owner writes first to a pre-blocked name and the robot stays silent`() = runBlocking {
        val marcadorId = marcador("lookup-gelo", "Distribuidora Gelo")
        donaEscrevePrimeiro(chat, "Distribuidora Gelo", "dono1")

        // Depois a pessoa responde.
        processor().process(batch(chat, "Distribuidora Gelo", "e1"))

        val b = bindings.get(chat)!!
        assertTrue(b.blocked)
        assertTrue(b.paused)
        assertEquals(0L, b.pausedAt)
        assertNull(b.clientId)
        assertNull("o marcador não fica órfão", bindings.get(marcadorId))
        assertTrue(fake.sent.isEmpty())
        assertNull(db.dao().conversation(chat))
        assertEquals("nenhum cliente provisório", 0, clientCount())

        // E uma hora depois continua calado.
        processor(clock + 2 * 3_600_000L).process(batch(chat, "Distribuidora Gelo", "e2", "oi?", time = clock + 2 * 3_600_000L))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(chat)!!.blocked)
        assertEquals(0, clientCount())
    }

    @Test fun `owner writes first to a pre-blocked client and the block keeps the client`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        donaEscrevePrimeiro(chat, "Bruno Lima", "dono1")

        bindings.observe(chat, "Bruno Lima", clock)

        val b = bindings.get(chat)!!
        assertTrue(b.blocked)
        assertEquals("bruno", b.clientId)
        assertTrue(db.clientesDao().contactPreBlocks().isEmpty())
    }

    @Test fun `owner writes first to an imported contact and the link keeps the owner pause`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))
        donaEscrevePrimeiro(chat, "Gustavo Reis", "dono1")
        val pausaDaDona = bindings.get(chat)!!.pausedAt

        processor().process(batch(chat, "Gustavo Reis", "e1"))

        val b = bindings.get(chat)!!
        assertEquals("gustavo", b.clientId)
        assertTrue("a pausa da dona continua", b.paused)
        assertFalse(b.blocked)
        assertEquals(pausaDaDona, b.pausedAt)
        assertEquals("não duplica cliente", 1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertTrue("robô calado enquanto a pausa vale", fake.sent.isEmpty())

        // Passada a hora da pausa, o robô volta já cumprimentando pelo nome.
        val depois = clock + 2 * 3_600_000L
        processor(depois).process(batch(chat, "Gustavo Reis", "e2", "oi", time = depois))
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent[0].second, fake.sent[0].second.contains("Gustavo"))
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
    }

    @Test fun `owner writes first but the agenda does not confirm so nothing links`() = runBlocking {
        contato("maria", "Maria Souza", OrigemCliente.Contatos("Maria"), phone = "34 99111-0001")
        agenda(celular("Maria", "(34) 99111-0001", id = 1), celular("Maria", "(34) 99222-0002", id = 2))
        donaEscrevePrimeiro(chat, "Maria", "dono1")
        bindings.observe(chat, "Maria", clock)
        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria")!!.source))
    }

    @Test fun `conversation the owner already unblocked separated or relinked never enters the owner-first path`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        db.dao().saveClient(ClientEntity("outro", "Outro", ""))
        agenda(celular("Bruno Lima"))
        val marcadorId = marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")
        val base = MessagingBindingEntity(
            conversationId = "", displayLabel = "Bruno Lima", clientId = null, paused = true,
            lastSeenAt = clock - 5000, automationSince = 0, lastProcessedAt = 0, blocked = false, invalidStreak = 0, pausedAt = clock - 4000,
        )
        val variantes = listOf(
            base.copy(automationSince = 5),
            base.copy(lastProcessedAt = 5),
            base.copy(clientId = "outro"),
            base.copy(paused = false),
            base.copy(pausedAt = 0),
            base.copy(blocked = true),
        )
        variantes.forEachIndexed { i, v ->
            val id = "wa:" + "%064x".format(0x100 + i)
            db.dao().saveMessagingBinding(v.copy(conversationId = id))
            bindings.observe(id, "Bruno Lima", clock)
            val depois = bindings.get(id)!!
            assertEquals("variante $i cliente", v.clientId, depois.clientId)
            assertEquals("variante $i bloqueada", v.blocked, depois.blocked)
            assertEquals("variante $i pausada", v.paused, depois.paused)
            assertEquals("variante $i pausedAt", v.pausedAt, depois.pausedAt)
            assertEquals("variante $i automationSince", v.automationSince, depois.automationSince)
        }
        assertNotNull("marcador intacto", bindings.get(marcadorId))
        assertEquals(OrigemCliente.Contatos("Bruno Lima"), decodeOrigem(db.dao().client("bruno")!!.source))
        assertEquals("nem lê a agenda", 0, fonte.chamadas)
    }

    @Test fun `owner-first conversation that the owner separated is no longer recognized`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos("Bruno Lima"))
        agenda(celular("Bruno Lima"))
        donaEscrevePrimeiro(chat, "Bruno Lima", "dono1")
        assertTrue(bindings.separate(chat, clock - 100))
        marcador("lookup-bruno", "Bruno Lima", clientId = "bruno")

        bindings.observe(chat, "Bruno Lima", clock)

        assertFalse(bindings.get(chat)!!.blocked)
        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(1, db.clientesDao().contactPreBlocks().size)
    }

    /** O telefone conferido seria o do próprio cliente: não prova que foi ELE quem escreveu com o nome antigo (pode ser um homônimo). */
    @Test fun `old name of a renamed contact never links when no contact in the agenda has it`() = runBlocking {
        val origem = OrigemCliente.Contatos(nomeNoWhatsApp = "Carlos Barba", apelido = "Carlos Mendes")
        contato("carlos", "Carlos Mendes", origem)
        agenda(celular("Carlos Barba"))

        bindings.observe(chat, "Carlos Mendes", clock)

        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(origem, decodeOrigem(db.dao().client("carlos")!!.source))
    }

    // ---- Mesma pessoa duas vezes na agenda com mesmo nome e mesmo número -----------------------------------------------

    @Test fun `duplicate contacts with the same name and the same single client phone still link`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(
            celular("Gustavo Reis", "(34) 99877-1203", id = 1),
            celular("Gustavo Reis", "+55 34 99877-1203", id = 2),
            celular("gustavo  REIS", "015 34 99877-1203", id = 3),
        )

        processor().process(batch(chat, "Gustavo Reis", "e1"))

        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals(1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
    }

    @Test fun `duplicate contacts with the same name still refuse when any contact has two numbers`() = runBlocking {
        contato("paulo", "Paulo Freitas", OrigemCliente.Contatos("Paulo Freitas"))
        agenda(
            celular("Paulo Freitas", telefoneNaAgenda, id = 1),
            ContatoCelular(
                2,
                "k2",
                "Paulo Freitas",
                listOf(NumeroContato(telefoneNaAgenda, null, 2, null), NumeroContato("(34) 3212-4567", null, 3, null)),
            ),
        )

        bindings.observe(chat, "Paulo Freitas", clock)

        assertNull(bindings.get(chat)!!.clientId)
        assertEquals(OrigemCliente.Contatos("Paulo Freitas"), decodeOrigem(db.dao().client("paulo")!!.source))
    }

    @Test fun `duplicate contacts with the same name still refuse when phone differs, area codes conflict, or one has no number`() = runBlocking {
        // Mesmo número nos dois contatos, mas diferente do telefone do cliente: recusa.
        contato("paulo", "Paulo Freitas", OrigemCliente.Contatos("Paulo Freitas"), phone = "34 99111-0001")
        agenda(
            celular("Paulo Freitas", "(34) 99222-0002", id = 1),
            celular("Paulo Freitas", "(34) 99222-0002", id = 2),
        )
        bindings.observe(chat, "Paulo Freitas", clock)
        assertNull(bindings.get(chat)!!.clientId)

        // Cliente sem DDD e dois contatos com mesmo assinante mas DDDs diferentes: não são o mesmo telefone.
        contato("maria", "Maria Souza", OrigemCliente.Contatos("Maria"), phone = "99877-1203")
        agenda(
            celular("Maria", "(34) 99877-1203", id = 1),
            celular("Maria", "(11) 99877-1203", id = 2),
        )
        bindings.observe(chat2, "Maria", clock)
        assertNull(bindings.get(chat2)!!.clientId)

        // Um contato com o telefone do cliente e outro sem número: recusa.
        val chat3 = "wa:" + "c".repeat(64)
        contato("diego", "Diego Costa", OrigemCliente.Contatos("Diego Costa"))
        agenda(
            celular("Diego Costa", telefoneNaAgenda, id = 1),
            ContatoCelular(2, "k2", "Diego Costa", emptyList()),
        )
        bindings.observe(chat3, "Diego Costa", clock)
        assertNull(bindings.get(chat3)!!.clientId)
    }

    // ---- Conversa separada após limpeza de 7 dias -------------------------------------------------------------------

    @Test fun `separated conversation pruned after 7 days never relinks automatically and creates its own client`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos(nomeNoWhatsApp = "Gustavo Reis", apelido = "Gu"))
        agenda(celular("Gu"))
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Gu", "e0", "Oi", time = clock)))
        assertEquals("gustavo", bindings.get(chat)!!.clientId)

        val tSeparar = clock + 10_000L
        assertTrue(bindings.separate(chat, tSeparar))
        assertEquals(1, db.dao().inboundEventCount(separadaEventKey(chat)))
        assertNull(bindings.get(chat)!!.clientId)

        val depois8Dias = tSeparar + 8L * 86_400_000L
        bindings.observe(chat2, "Outro Contato", depois8Dias)
        assertNull("limpeza de 7 dias apagou a linha separada", bindings.get(chat))

        fonte.chamadas = 0
        val tNova = depois8Dias + 5_000L
        assertEquals(SendResult.Sent, processor(tNova).process(batch(chat, "Gu", "e1", "Oi", time = tNova)))

        val nova = requireNotNull(bindings.get(chat))
        assertNotEquals("não religa ao cliente separado", "gustavo", nova.clientId)
        assertFalse(nova.blocked)
        val proprio = requireNotNull(db.dao().client(requireNotNull(nova.clientId)))
        assertEquals("whatsapp", proprio.source)
        assertFalse(proprio.nameConfirmed)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals("nasce cadastro próprio", 2, clientCount())
        assertEquals("nem lê a agenda para conversa separada", 0, fonte.chamadas)
    }

    @Test fun `separated conversation pruned after 7 days still respects a pre-block marker created after separate`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos(nomeNoWhatsApp = "Bruno Lima", apelido = "Bruninho"))
        agenda(celular("Bruninho"))
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Bruninho", "e0", "Oi", time = clock)))
        assertEquals("bruno", bindings.get(chat)!!.clientId)

        val tSeparar = clock + 10_000L
        assertTrue(bindings.separate(chat, tSeparar))
        assertEquals(1, db.dao().inboundEventCount(separadaEventKey(chat)))

        assertTrue(ClientesAcoes(db).preBloquearCliente("bruno", "Bruninho"))
        val markerId = preBlockId("cliente:bruno")

        val depois8Dias = tSeparar + 8L * 86_400_000L
        bindings.observe(chat2, "Outro Contato", depois8Dias)
        assertNull("limpeza de 7 dias apagou a linha separada", bindings.get(chat))
        assertNotNull("marcador sobrevive à limpeza", bindings.get(markerId))

        val sentAntes = fake.sent.size
        fonte.chamadas = 0
        val tNova = depois8Dias + 5_000L
        assertNull(processor(tNova).process(batch(chat, "Bruninho", "e1", "Oi", time = tNova)))

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue("nasce bloqueada pelo marcador", bloqueada.blocked)
        assertTrue(bloqueada.paused)
        assertEquals(0L, bloqueada.pausedAt)
        assertNull("separada não volta ao cliente pelo marcador", bloqueada.clientId)
        assertFalse(isContactPreBlock(bloqueada))
        assertNotNull("o cliente do marcador segue bloqueado", bindings.get(markerId))
        assertEquals("robô calado", sentAntes, fake.sent.size)
        assertNull(db.dao().conversation(chat))
        assertEquals("nenhum cadastro provisório", 1, clientCount())
        assertEquals("marcador não lê agenda", 0, fonte.chamadas)

        assertTrue(bindings.unblock(chat, tNova + 10_000L))
        val tDepois = tNova + 20_000L
        assertEquals(SendResult.Sent, processor(tDepois).process(batch(chat, "Bruninho", "e2", "Oi", time = tDepois)))
        assertNotEquals("desbloquear não devolve a conversa ao cliente separado", "bruno", requireNotNull(bindings.get(chat)).clientId)
    }

    @Test fun `separated conversation consumes a pre-block marker that belongs to no client`() = runBlocking {
        contato("bruno", "Bruno Lima", OrigemCliente.Contatos(nomeNoWhatsApp = "Bruno Lima", apelido = "Bruninho"))
        agenda(celular("Bruninho"))
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Bruninho", "e0", "Oi", time = clock)))
        val tSeparar = clock + 10_000L
        assertTrue(bindings.separate(chat, tSeparar))
        val depois8Dias = tSeparar + 8L * 86_400_000L
        bindings.observe(chat2, "Outro Contato", depois8Dias)
        assertNull(bindings.get(chat))
        val markerId = marcador("contato:k-bruninho", "Bruninho")

        val tNova = depois8Dias + 5_000L
        assertNull(processor(tNova).process(batch(chat, "Bruninho", "e1", "Oi", time = tNova)))

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue(bloqueada.blocked)
        assertNull(bloqueada.clientId)
        assertNull("marcador sem cliente é desta pessoa: consumido", bindings.get(markerId))
    }

    @Test fun `relinking a separated conversation from the screen clears the mark so deleting the row allows recognition again`() = runBlocking {
        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos(nomeNoWhatsApp = "Gustavo Reis", apelido = "Gu"))
        agenda(celular("Gu"))
        bindings.observe(chat, "Gu", clock)
        assertEquals("gustavo", bindings.get(chat)!!.clientId)

        val tSeparar = clock + 10_000L
        assertTrue(bindings.separate(chat, tSeparar))
        assertEquals(1, db.dao().inboundEventCount(separadaEventKey(chat)))

        val tReligar = tSeparar + 10_000L
        assertTrue(ClientesAcoes(db).religarELimpar(chat, "gustavo", tReligar))
        assertEquals("gustavo", bindings.get(chat)!!.clientId)
        assertEquals("religar apaga a chave separada", 0, db.dao().inboundEventCount(separadaEventKey(chat)))

        assertEquals(1, db.clientesDao().deleteMessagingBinding(chat))
        assertNull(bindings.get(chat))

        val tNova = tReligar + 10_000L
        assertEquals(SendResult.Sent, processor(tNova).process(batch(chat, "Gu", "e1", "Oi", time = tNova)))

        val reconhecida = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", reconhecida.clientId)
        assertFalse(reconhecida.blocked)
        assertFalse(reconhecida.paused)
        assertEquals("um cadastro só", 1, clientCount())
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
    }

    @Test fun `conversation never separated that is pruned after 7 days is still recognized`() = runBlocking {
        bindings.observe(chat, "Gustavo Reis", clock)
        assertNull(bindings.get(chat)!!.clientId)

        contato("gustavo", "Gustavo Reis", OrigemCliente.Contatos("Gustavo Reis"))
        agenda(celular("Gustavo Reis"))
        assertEquals(0, db.dao().inboundEventCount(separadaEventKey(chat)))

        val depois8Dias = clock + 8L * 86_400_000L
        bindings.observe(chat2, "Outro Contato", depois8Dias)
        assertNull("limpeza de 7 dias apagou a linha nunca separada", bindings.get(chat))

        val tNova = depois8Dias + 5_000L
        assertEquals(SendResult.Sent, processor(tNova).process(batch(chat, "Gustavo Reis", "e1", "Oi", time = tNova)))

        val reconhecida = requireNotNull(bindings.get(chat))
        assertEquals("gustavo", reconhecida.clientId)
        assertFalse(reconhecida.paused)
        assertFalse(reconhecida.blocked)
        assertEquals("um cadastro só", 1, clientCount())
        assertEquals("contatos", db.dao().client("gustavo")!!.source)
        assertEquals(1, fake.sent.size)
        assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Gustavo"))
        assertNotEquals("ASK_NAME", db.dao().conversation(chat)?.step)
    }

    // ---- DDD diferente via normalizado e ramal ----------------------------------------------------------------------

    @Test fun `recognition never links when agenda contact normalized area code differs from client area code`() = runBlocking {
        contato("maria", "Maria", OrigemCliente.Contatos("Maria"), phone = "(11) 99877-1203")
        agenda(ContatoCelular(1L, "k-maria", "Maria", listOf(NumeroContato("99877-1203", "+5534998771203", 2, null))))

        bindings.observe(chat, "Maria", clock)

        assertNull("DDD 34 (normalizado) não pode ligar ao cliente de DDD 11", bindings.get(chat)!!.clientId)
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria")!!.source))
    }

    @Test fun `recognition links when agenda contact normalized area code matches client area code`() = runBlocking {
        contato("maria", "Maria", OrigemCliente.Contatos("Maria"), phone = "(34) 99877-1203")
        agenda(ContatoCelular(1L, "k-maria", "Maria", listOf(NumeroContato("99877-1203", "+5534998771203", 2, null))))

        bindings.observe(chat, "Maria", clock)

        assertEquals("maria", bindings.get(chat)!!.clientId)
        assertEquals("contatos", db.dao().client("maria")!!.source)
    }

    @Test fun `recognition still links when only one side has an area code`() = runBlocking {
        contato("maria-sp", "Maria SP", OrigemCliente.Contatos("Maria SP"), phone = "(11) 99877-1203")
        agenda(ContatoCelular(1L, "k-sp", "Maria SP", listOf(NumeroContato("99877-1203", null, 2, null))))
        bindings.observe(chat, "Maria SP", clock)
        assertEquals("maria-sp", bindings.get(chat)!!.clientId)

        contato("maria-local", "Maria Local", OrigemCliente.Contatos("Maria Local"), phone = "99877-1203")
        agenda(ContatoCelular(2L, "k-local", "Maria Local", listOf(NumeroContato("99877-1203", "+5534998771203", 2, null))))
        bindings.observe(chat2, "Maria Local", clock)
        assertEquals("maria-local", bindings.get(chat2)!!.clientId)
    }

    @Test fun `recognition links when agenda phone has dial extension after comma`() = runBlocking {
        contato("escritorio", "Escritório", OrigemCliente.Contatos("Escritório"), phone = "(11) 3245-6789")
        agenda(ContatoCelular(3L, "k-esc", "Escritório", listOf(NumeroContato("011 3245-6789,12", null, 3, null))))

        bindings.observe(chat, "Escritório", clock)

        assertEquals("escritorio", bindings.get(chat)!!.clientId)
    }

    // ---- Mudança de rótulo em conversa conhecida com marcador de bloqueio (B) ---------------------------------------

    @Test fun `label change to pre-blocked name blocks an unlinked known conversation, clears queue session and menu and silences the message`() = runBlocking {
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1203",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
                blocked = false,
                invalidStreak = 2,
                pausedAt = 0L,
            ),
        )
        db.dao().saveClient(ClientEntity("c-antigo", "Antigo", ""))
        db.dao().enqueue(OutboxEntity("p1", chat, "Resposta antiga", "p1"))
        db.dao().saveConversation(ConversationSessionEntity(chat, "c-antigo", "SERVICE", null, null, null, null, false, clock - 5_000L, "bk"))
        db.menus().save(ConversationMenuEntity(chat, "MAIN", "[]", clock - 5_000L))
        marcador("lookup-j1", "João")
        marcador("lookup-j2", "João")

        assertNull(processor(clock).process(batch(chat, "\u200Ejoão ", "e1", "Oi", time = clock)))

        val b = requireNotNull(bindings.get(chat))
        assertTrue(b.blocked)
        assertTrue(b.paused)
        assertEquals(0, b.invalidStreak)
        assertEquals(0L, b.pausedAt)
        assertNull("mantém o próprio clientId (nulo)", b.clientId)
        assertEquals("\u200Ejoão ", b.displayLabel)
        assertFalse(isContactPreBlock(b))
        assertEquals("CANCELLED", db.dao().outboxMessage("p1")?.state)
        assertNull(db.dao().conversation(chat))
        assertNull(db.menus().get(chat))
        assertEquals("consome apenas um marcador sem cliente", 1, db.clientesDao().contactPreBlocks().size)
        assertTrue("mensagem que trouxe o rótulo novo não recebe resposta", fake.sent.isEmpty())
        assertEquals("nenhum cliente novo criado", 1, clientCount())
        assertEquals("lê a agenda para conferir marcador sem cliente", 1, fonte.chamadas)
        assertFalse("a agenda é lida FORA da transação do Room", fonte.lidaDentroDeTransacao)
    }

    @Test fun `label change to pre-blocked name blocks a confirmed-client conversation keeping its client and consuming own or unlinked marker`() = runBlocking {
        // Caso 1: conversa com cliente confirmado e marcador sem cliente.
        db.dao().saveClient(ClientEntity("c-joao", "João Confirmado", "(34) 99877-1203"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "João Antigo",
                clientId = "c-joao",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        db.dao().enqueue(OutboxEntity("p-joao", chat, "Oi", "p-joao"))
        db.dao().saveConversation(ConversationSessionEntity(chat, "c-joao", "SERVICE", null, null, null, null, false, clock - 5_000L, "bk1"))
        db.menus().save(ConversationMenuEntity(chat, "MAIN", "[]", clock - 5_000L))
        val mSemCliente = marcador("lookup-joao", "João")

        assertNull(processor(clock).process(batch(chat, "João", "e1", "Quero agendar", time = clock)))

        val b1 = requireNotNull(bindings.get(chat))
        assertTrue(b1.blocked)
        assertTrue(b1.paused)
        assertEquals("mantém o cliente confirmado", "c-joao", b1.clientId)
        assertEquals("João", b1.displayLabel)
        assertEquals("CANCELLED", db.dao().outboxMessage("p-joao")?.state)
        assertNull(db.dao().conversation(chat))
        assertNull(db.menus().get(chat))
        assertNull("marcador sem cliente consumido", bindings.get(mSemCliente))
        assertTrue("robô não responde", fake.sent.isEmpty())

        // Caso 2: conversa com cliente confirmado e marcador do MESMO cliente (além de outro sem cliente: consome só um, o dele).
        db.dao().saveClient(ClientEntity("c-diego", "Diego Costa", "(34) 99811-2020"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat2,
                displayLabel = "+55 34 99811-2020",
                clientId = "c-diego",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        val mMesmoCliente = marcador("cliente:c-diego", "Diego Costa", clientId = "c-diego")
        val mExtra = marcador("lookup-diego-extra", "Diego Costa")

        assertNull(processor(clock).process(batch(chat2, "Diego Costa", "e2", "Oi", time = clock)))

        val b2 = requireNotNull(bindings.get(chat2))
        assertTrue(b2.blocked)
        assertEquals("c-diego", b2.clientId)
        assertNull("marcador do mesmo cliente consumido", bindings.get(mMesmoCliente))
        assertNotNull("consome apenas um marcador", bindings.get(mExtra))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `label change to pre-blocked name keeps own clientId and leaves another client marker untouched`() = runBlocking {
        db.dao().saveClient(ClientEntity("c-outro", "Outro Cliente", "(34) 99111-0000"))
        db.dao().saveClient(ClientEntity("c-joao", "João", "(34) 99222-0000"))
        val mOutro = marcador("cliente:c-outro", "João", clientId = "c-outro")

        // Sem cliente: bloqueia, mantém clientId nulo (nunca pega o do marcador) e o marcador do outro cliente fica.
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1203",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertNull(processor(clock).process(batch(chat, "João", "e1", "Oi", time = clock)))
        val b1 = requireNotNull(bindings.get(chat))
        assertTrue(b1.blocked)
        assertNull("nunca pega o cliente do marcador", b1.clientId)
        assertNotNull("marcador de outro cliente fica", bindings.get(mOutro))
        assertTrue(fake.sent.isEmpty())

        // Com cliente confirmado: o marcador é de outro cadastro com o mesmo nome. Não bloqueia, e o robô responde.
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat2,
                displayLabel = "João Antigo",
                clientId = "c-joao",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat2, "João", "e2", "Oi", time = clock)))
        val b2 = requireNotNull(bindings.get(chat2))
        assertFalse(b2.blocked)
        assertEquals("mantém o próprio cliente", "c-joao", b2.clientId)
        assertEquals("João", b2.displayLabel)
        assertNotNull("marcador de outro cliente continua intacto", bindings.get(mOutro))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `unblocked from screen stays unblocked on same label and fallback Conversa or blank does not count as a change`() = runBlocking {
        // Provisório do robô: com cliente confirmado, o marcador de outro cliente nem bloquearia.
        db.dao().saveClient(ClientEntity("c-joao", "João", "(34) 99222-0000", source = "whatsapp", nameConfirmed = false))
        db.dao().saveClient(ClientEntity("c-outro", "Outro", "(34) 99111-0000"))
        val mOutro = marcador("cliente:c-outro", "João", clientId = "c-outro")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99222-0000",
                clientId = "c-joao",
                paused = false,
                lastSeenAt = clock - 10_000L,
                automationSince = clock - 20_000L,
                lastProcessedAt = clock - 10_000L,
            ),
        )

        // Mudança de rótulo bloqueia; marcador de outro cliente fica no banco.
        assertNull(processor(clock).process(batch(chat, "João", "e1", "Oi", time = clock)))
        assertTrue(bindings.get(chat)!!.blocked)
        assertNotNull(bindings.get(mOutro))
        assertTrue(fake.sent.isEmpty())

        // Desbloqueada pela tela e nova mensagem com o mesmo rótulo: continua desbloqueada e responde.
        assertEquals(1, ClientesAcoes(db).desbloquear(listOf(chat), clock + 5_000L))
        assertFalse(bindings.get(chat)!!.blocked)

        val t2 = clock + 10_000L
        assertEquals(SendResult.Sent, processor(t2).process(batch(chat, "João", "e2", "Oi", time = t2)))
        assertFalse(bindings.get(chat)!!.blocked)
        assertEquals(1, fake.sent.size)
        assertNotNull(bindings.get(mOutro))

        // Rótulo "Conversa" ou vazio seguido do mesmo nome: rótulo guardado é preservado e não conta como mudança.
        bindings.observe(chat, "Conversa", t2 + 1_000L)
        assertEquals("João", bindings.get(chat)!!.displayLabel)
        assertFalse(bindings.get(chat)!!.blocked)
        bindings.observe(chat, "   ", t2 + 2_000L)
        assertEquals("João", bindings.get(chat)!!.displayLabel)
        assertFalse(bindings.get(chat)!!.blocked)

        val t3 = t2 + 5_000L
        assertEquals(SendResult.Sent, processor(t3).process(batch(chat, "\u200Ejoão ", "e3", "1", time = t3)))
        assertFalse(bindings.get(chat)!!.blocked)
        assertEquals(2, fake.sent.size)
        assertNotNull(bindings.get(mOutro))
    }

    @Test fun `label change to a name without a marker or to an unmatchable label does nothing`() = runBlocking {
        db.dao().saveClient(ClientEntity("c-joao", "João", "(34) 99222-0000"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99222-0000",
                clientId = "c-joao",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        val mOutroNome = marcador("lookup-pedro", "Pedro")
        val mTil = marcador("lookup-til", "~Maria")

        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Maria", "e1", "Oi", time = clock)))
        val depois = requireNotNull(bindings.get(chat))
        assertFalse(depois.blocked)
        assertEquals("Maria", depois.displayLabel)
        assertEquals("c-joao", depois.clientId)
        assertEquals(1, fake.sent.size)
        assertNotNull(bindings.get(mOutroNome))

        // Rótulo que não serve (começa com ~) também não bloqueia mesmo havendo marcador igual.
        bindings.observe(chat, "~Maria", clock + 5_000L)
        assertFalse(bindings.get(chat)!!.blocked)
        assertNotNull(bindings.get(mTil))
    }

    @Test fun `label change to another client marker still blocks confirmed client when both share the same phone with area code`() = runBlocking {
        db.dao().saveClient(ClientEntity("c-outro", "Outro João", "(34) 99877-1203"))
        val mOutro = marcador("cliente:c-outro", "João", clientId = "c-outro")

        // Caso 1: cliente confirmado sem telefone, mas o rótulo antigo da conversa é o mesmo telefone (com DDD).
        db.dao().saveClient(ClientEntity("c-joao", "João Confirmado", ""))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "\u202A+55\u00A034\u00A099877-1203\u202C",
                clientId = "c-joao",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertNull(processor(clock).process(batch(chat, "João", "e1", "Oi", time = clock)))
        val b1 = requireNotNull(bindings.get(chat))
        assertTrue("mesmo telefone no rótulo antigo com DDD deve bloquear", b1.blocked)
        assertEquals("mantém o clientId da conversa", "c-joao", b1.clientId)
        assertEquals("João", b1.displayLabel)
        assertNotNull("marcador do outro cliente permanece", bindings.get(mOutro))
        assertTrue("robô calado", fake.sent.isEmpty())

        // Caso 2: rótulo antigo é nome, mas o telefone do cliente confirmado da conversa bate com DDD dos dois lados.
        db.dao().saveClient(ClientEntity("c-joao-2", "João Segundo Cadastro", "+55 34 99877-1203"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat2,
                displayLabel = "João Antigo",
                clientId = "c-joao-2",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertNull(processor(clock).process(batch(chat2, "João", "e2", "Oi", time = clock)))
        val b2 = requireNotNull(bindings.get(chat2))
        assertTrue("mesmo telefone do cliente com DDD deve bloquear", b2.blocked)
        assertEquals("mantém o clientId da conversa", "c-joao-2", b2.clientId)
        assertNotNull("marcador do outro cliente permanece", bindings.get(mOutro))
        assertTrue("robô calado", fake.sent.isEmpty())

        // Caso 3: sem DDD nos dois lados não pode bloquear.
        val chatSemDdd = "wa:" + "c".repeat(64)
        db.dao().saveClient(ClientEntity("c-ana-1", "Ana 1", "99444-5555"))
        db.dao().saveClient(ClientEntity("c-ana-2", "Ana 2", "99444-5555"))
        val mAna = marcador("cliente:c-ana-1", "Ana", clientId = "c-ana-1")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatSemDdd,
                displayLabel = "Ana Antiga",
                clientId = "c-ana-2",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertEquals(SendResult.Sent, processor(clock).process(batch(chatSemDdd, "Ana", "e3", "Oi", time = clock)))
        assertFalse("sem DDD dos dois lados não bloqueia", bindings.get(chatSemDdd)!!.blocked)
        assertNotNull(bindings.get(mAna))

        // Caso 4: DDD diferente não pode bloquear.
        val chatOutroDdd = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("c-beto-sp", "Beto SP", "(11) 99666-7777"))
        db.dao().saveClient(ClientEntity("c-beto-mg", "Beto MG", "(34) 99666-7777"))
        val mBeto = marcador("cliente:c-beto-sp", "Beto", clientId = "c-beto-sp")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatOutroDdd,
                displayLabel = "+55 34 99666-7777",
                clientId = "c-beto-mg",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        assertEquals(SendResult.Sent, processor(clock).process(batch(chatOutroDdd, "Beto", "e4", "Oi", time = clock)))
        assertFalse("DDD diferente não bloqueia", bindings.get(chatOutroDdd)!!.blocked)
        assertNotNull(bindings.get(mBeto))
    }

    @Test fun `blocking on label change calls onLeftWaiting outside the transaction only when committed and emits LeftWaiting in processor`() = runBlocking {
        val avisos = mutableListOf<String>()
        val dentroDaTransacao = mutableListOf<Boolean>()
        val comAviso = ConversationBindings(
            db,
            onLeftWaiting = { id ->
                avisos += id
                dentroDaTransacao += db.inTransaction()
            },
        )
        db.dao().saveClient(ClientEntity("c-espera", "João", "(34) 99877-1203"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1203",
                clientId = "c-espera",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        db.dao().saveConversation(
            ConversationSessionEntity(chat, "c-espera", "HUMAN", null, null, null, null, false, clock - 5_000L, "bk-h1"),
        )
        marcador("lookup-joao-aviso", "João")

        // Mudança de rótulo sem bloqueio não dispara onLeftWaiting.
        comAviso.observe(chat, "Sem Marcador", clock - 1_000L)
        assertTrue(avisos.isEmpty())

        // Mudança de rótulo que bloqueia dispara onLeftWaiting FORA da transação, depois de gravar.
        comAviso.observe(chat, "João", clock)
        assertTrue(comAviso.get(chat)!!.blocked)
        assertNull(db.dao().conversation(chat))
        assertEquals(listOf(chat), avisos)
        assertEquals("onLeftWaiting precisa rodar fora da transação", listOf(false), dentroDaTransacao)

        // Transação que falha ao gravar faz rollback e NÃO chama onLeftWaiting.
        db.dao().saveClient(ClientEntity("c-pedro", "Pedro", "(34) 99877-1204"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat2,
                displayLabel = "+55 34 99877-1204",
                clientId = "c-pedro",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        db.dao().saveConversation(
            ConversationSessionEntity(chat2, "c-pedro", "HUMAN", null, null, null, null, false, clock - 5_000L, "bk-h2"),
        )
        marcador("lookup-pedro-aviso", "Pedro")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER recusa_bloqueio_rotulo BEFORE UPDATE ON messaging_bindings " +
                "WHEN NEW.conversationId = '$chat2' AND NEW.blocked = 1 " +
                "BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val erro = runCatching { comAviso.observe(chat2, "Pedro", clock) }.exceptionOrNull()
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER recusa_bloqueio_rotulo")
        assertNotNull("o trigger abortou a gravação", erro)
        assertFalse("rollback manteve a conversa desbloqueada", comAviso.get(chat2)!!.blocked)
        assertNotNull("rollback manteve a sessão HUMAN", db.dao().conversation(chat2))
        assertEquals("transação desfeita não chama onLeftWaiting", listOf(chat), avisos)

        // Pelo OperationalMessageProcessor (caminho real do robô): entrega OwnerNotice.LeftWaiting fora da transação.
        val chat3 = "wa:" + "e".repeat(64)
        db.dao().saveClient(ClientEntity("c-lucas", "Lucas", "(34) 99877-1205"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat3,
                displayLabel = "+55 34 99877-1205",
                clientId = "c-lucas",
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        db.dao().saveConversation(
            ConversationSessionEntity(chat3, "c-lucas", "HUMAN", null, null, null, null, false, clock - 5_000L, "bk-h3"),
        )
        marcador("lookup-lucas-aviso", "Lucas")
        val notices = mutableListOf<OwnerNotice>()
        val noticeInTx = mutableListOf<Boolean>()
        val proc = OperationalMessageProcessor(
            db, fake, { true }, now = { clock },
            onOwnerNotice = { notice ->
                notices += notice
                noticeInTx += db.inTransaction()
            },
        )
        assertNull(proc.process(batch(chat3, "Lucas", "e-lucas", "Oi", time = clock)))
        assertTrue(bindings.get(chat3)!!.blocked)
        assertNull(db.dao().conversation(chat3))
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat3, resetThrottle = true)), notices)
        assertEquals(listOf(false), noticeInTx)
    }

    @Test fun `manually unblocked phone-labeled conversation is not re-blocked on label change and keeps marker for the other number`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        val marcadorId = marcador("lookup-joao-solta", "João")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1203",
                clientId = null,
                paused = true,
                lastSeenAt = clock - 10_000L,
                blocked = true,
                pausedAt = 0L,
            ),
        )

        // Dono desbloqueia à mão só a conversa do telefone: a marca solta:<chat> protege a escolha dele.
        assertEquals(1, ClientesAcoes(db).desbloquear(listOf(chat), clock - 5_000L))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(chat)))

        // João escreve e o rótulo muda para "João": não bloqueia de novo, o robô responde e o marcador fica para o outro número.
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "João", "e-solta-1", "Oi", time = clock)))
        val aberta = requireNotNull(bindings.get(chat))
        assertFalse("escolha mais recente do dono tem de valer", aberta.blocked)
        assertEquals("João", aberta.displayLabel)
        assertNotNull("o marcador não pode ser gasto pela conversa desbloqueada", bindings.get(marcadorId))

        // O outro número escreve como "João": nasce bloqueado e consome o marcador.
        assertNull(processor(clock + 1_000L).process(batch(chat2, "João", "e-solta-2", "Oi do segundo número", time = clock + 1_000L)))
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(marcadorId))

        // Bloquear de novo à mão apaga a marca solta:.
        val chat3 = "wa:" + "c".repeat(64)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat3,
                displayLabel = "+55 34 99111-2233",
                clientId = null,
                paused = true,
                lastSeenAt = clock - 10_000L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        assertTrue(bindings.unblock(chat3, clock - 5_000L))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(chat3)))
        assertTrue(bindings.block(chat3))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(chat3)))
        // Sem a marca (por exemplo após Desfazer), mudar de rótulo para um marcador volta a bloquear.
        assertTrue(bindings.unblockSemMarcaSolta(chat3, clock - 2_000L))
        marcador("lookup-pedro-reblock", "Pedro")
        assertNull(processor(clock + 2_000L).process(batch(chat3, "Pedro", "e-solta-3", "Oi", time = clock + 2_000L)))
        assertTrue(bindings.get(chat3)!!.blocked)
    }

    @Test fun `manually unblocked conversation pruned after 7 days is not born blocked by marker and keeps marker for the other number`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        val marcadorId = marcador("lookup-joao-prune", "João")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1203",
                clientId = null,
                paused = true,
                lastSeenAt = clock,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        assertTrue(bindings.unblock(chat, clock + 1_000L))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(chat)))

        // Passados mais de 7 dias, pruneUnknownBindings remove a conversa sem cliente, mas solta:<chat> fica em inbound_events.
        val oitoDiasDepois = clock + 8 * 86_400_000L
        bindings.observe("wa:" + "d".repeat(64), "Outro", oitoDiasDepois)
        assertNull("a conversa antiga sem cliente foi podada", bindings.get(chat))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(chat)))

        // João escreve de novo já com rótulo "João": não pode nascer bloqueado e não gasta o marcador do outro número.
        assertEquals(
            SendResult.Sent,
            processor(oitoDiasDepois + 1_000L).process(batch(chat, "João", "e-prune-1", "Oi", time = oitoDiasDepois + 1_000L)),
        )
        assertFalse("conversa recriada com solta: não nasce bloqueada", bindings.get(chat)!!.blocked)
        assertNotNull("o marcador continua valendo para o outro número", bindings.get(marcadorId))

        // O outro número ainda nasce bloqueado pelo marcador preservado.
        assertNull(
            processor(oitoDiasDepois + 2_000L).process(batch(chat2, "João", "e-prune-2", "Oi", time = oitoDiasDepois + 2_000L)),
        )
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(marcadorId))
    }

    @Test fun `multi-number marker survives materialization and label change to block every number while single-number marker is consumed`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        val mJoao = marcador("lookup-joao-varios", "João")
        db.dao().insertEvent(InboundEventEntity(variosEventKey(mJoao), clock))

        // 1º número escreve: nasce bloqueado e o marcador fica.
        assertNull(processor(clock).process(batch(chat, "João", "e-v1", "Oi", time = clock)))
        assertTrue(bindings.get(chat)!!.blocked)
        assertNotNull("marcador com varios: não é apagado no 1º número", bindings.get(mJoao))

        // 2º número escreve: também nasce bloqueado e o marcador segue valendo.
        assertNull(processor(clock + 1_000L).process(batch(chat2, "João", "e-v2", "Oi de novo", time = clock + 1_000L)))
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNotNull("marcador com varios: segue valendo para mais números", bindings.get(mJoao))

        // 3º número já conhecido (rótulo telefone) muda de rótulo para "João": bloqueia e ainda preserva o marcador.
        val chat3 = "wa:" + "e".repeat(64)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(chat3, "+55 34 99555-3333", null, paused = false, lastSeenAt = clock - 5_000L),
        )
        assertNull(processor(clock + 2_000L).process(batch(chat3, "João", "e-v3", "Oi do 3º", time = clock + 2_000L)))
        assertTrue(bindings.get(chat3)!!.blocked)
        assertNotNull(bindings.get(mJoao))
        assertTrue("robô ficou calado para todos os números bloqueados", fake.sent.isEmpty())

        // Controle: marcador sem varios: (1 número só) continua sendo gasto na primeira conversa.
        val mLucas = marcador("lookup-lucas-um", "Lucas")
        val chat4 = "wa:" + "f".repeat(64)
        assertNull(processor(clock + 3_000L).process(batch(chat4, "Lucas", "e-v4", "Oi", time = clock + 3_000L)))
        assertTrue(bindings.get(chat4)!!.blocked)
        assertNull("marcador sem varios: continua sendo apagado", bindings.get(mLucas))
    }

    @Test fun `with two people of the same name only the block asked after the manual unblock is spent on the freed conversation`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(chat, "+55 34 99877-1203", null, paused = true, lastSeenAt = clock - 10_000L, blocked = true, pausedAt = 0L),
        )
        val antigo = marcador("lookup-joao-antigo", "João")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(antigo), clock - 9_000L)
        assertTrue(bindings.unblock(chat, clock - 5_000L))

        // Controle: só o pedido antigo com este nome não pega a conversa solta depois dele.
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "João", "e-hom-1", "Oi", time = clock)))
        assertFalse(bindings.get(chat)!!.blocked)

        // Outro João é bloqueado depois: a conversa muda de rótulo para "João" e só o pedido novo é gasto.
        db.dao().saveMessagingBinding(db.dao().messagingBinding(chat)!!.copy(displayLabel = "+55 34 99877-1203", clientId = null))
        val novo = marcador("lookup-joao-novo", "João")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(novo), clock + 1_000L)
        assertNull(processor(clock + 2_000L).process(batch(chat, "João", "e-hom-2", "Oi", time = clock + 2_000L)))
        assertTrue(bindings.get(chat)!!.blocked)
        assertNull("o pedido novo é o que valeu", bindings.get(novo))
        assertNotNull("o pedido antigo segue guardado para o outro número", bindings.get(antigo))
    }

    @Test fun `the newest owner choice wins even when the phone clock was ahead and was corrected`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(chat, "+55 34 99877-1203", null, paused = true, lastSeenAt = clock - 10_000L, blocked = true, pausedAt = 0L),
        )
        // Desbloqueou com o relógio um dia adiantado; acertou o relógio e bloqueou pelos contatos.
        assertTrue(bindings.unblock(chat, clock + 86_400_000L))
        val m = marcador("lookup-joao-relogio", "João")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(m), clock)
        assertTrue(db.dao().inboundEventAt(marcadoEventKey(m))!! > db.dao().inboundEventAt(soltaEventKey(chat))!!)

        assertNull(processor(clock + 1_000L).process(batch(chat, "João", "e-relogio", "Oi", time = clock + 1_000L)))
        assertTrue("o bloqueio é a escolha mais nova", bindings.get(chat)!!.blocked)

        // E o contrário: desbloquear agora, com a hora certa, vence o bloqueio que ficou com hora adiantada.
        val outro = marcador("lookup-joao-relogio-2", "João")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(outro), clock + 2_000L)
        assertTrue(bindings.unblock(chat, clock + 3_000L))
        assertTrue(db.dao().inboundEventAt(soltaEventKey(chat))!! > db.dao().inboundEventAt(marcadoEventKey(outro))!!)
    }

    // ---- Conversa reconhecível com rótulo de telefone e marcador de outra pessoa com o mesmo nome -------------------

    @Test fun `owner writes first to phone-labeled conversation saved as another blocked Maria does not block, keeps marker, and does not link wrong client`() = runBlocking {
        // Cliente importado da outra Maria: passo 2 tem de continuar recusando porque há duas Marias na agenda.
        contato("maria-errada", "Maria", OrigemCliente.Contatos("Maria"), phone = "34 99111-1111")
        val mariaBloq = ContatoCelular(1L, "k-maria-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaConv = ContatoCelular(2L, "k-maria-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mOutra = marcador(mariaBloq.chave, "Maria")

        donaEscrevePrimeiro(chat, "+55 34 99877-2222", "dono-maria-1")
        val pausaDaDona = bindings.get(chat)!!.pausedAt
        agenda(mariaBloq, mariaConv)

        // Maria da conversa responde ainda dentro da pausa da dona: não bloqueia, não gasta o marcador e não liga ao cliente errado.
        assertNull(processor(clock).process(batch(chat, "Maria", "e-maria-1", "Oi", time = clock)))

        val b = requireNotNull(bindings.get(chat))
        assertFalse("marcador provado de outra pessoa não pode bloquear", b.blocked)
        assertTrue("pausa da dona continua valendo", b.paused)
        assertEquals(pausaDaDona, b.pausedAt)
        assertEquals("Maria", b.displayLabel)
        assertNull("com duas Marias na agenda, passo 2 não liga ao cliente errado", b.clientId)
        assertNotNull("marcador da outra Maria não foi gasto", bindings.get(mOutra))
        assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria-errada")!!.source))
        assertEquals("lê a agenda uma vez para conferir o marcador sem cliente", 1, fonte.chamadas)
        assertFalse("a agenda é lida FORA da transação do Room", fonte.lidaDentroDeTransacao)

        // A segunda mensagem já não traz o telefone no rótulo: não pode ser bloqueada pelo marcador da outra Maria.
        assertNull(processor(clock + 500L).process(batch(chat, "Maria", "e-maria-1b", "Oi de novo", time = clock + 500L)))
        assertFalse("segunda mensagem também não bloqueia", bindings.get(chat)!!.blocked)
        assertNotNull("marcador segue guardado para a outra Maria", bindings.get(mOutra))
        assertEquals("após invalidar marcador com outra:, passo 2 volta a consultar agenda", 2, fonte.chamadas)

        // Depois de não bloquear, a outra Maria escreve em conversa nova e nasce bloqueada consumindo o marcador.
        assertNull(processor(clock + 1_000L).process(batch(chat2, "Maria", "e-maria-2", "Oi", time = clock + 1_000L)))
        val outra = requireNotNull(bindings.get(chat2))
        assertTrue("a outra Maria nasce bloqueada", outra.blocked)
        assertTrue(outra.paused)
        assertNull(outra.clientId)
        assertFalse(isContactPreBlock(outra))
        assertNull("marcador gasto pela outra Maria", bindings.get(mOutra))
        assertTrue("robô calado para a outra Maria", fake.sent.isEmpty())
        assertEquals("conversa nova com marcador não lê a agenda", 2, fonte.chamadas)

        // Também quando a 1ª resposta chega após a pausa de 1 hora expirar: não bloqueia, responde e cria cadastro próprio.
        val chat3 = "wa:" + "c".repeat(64)
        val mariaBloq2 = ContatoCelular(3L, "k-maria-bloq-2", "Maria", listOf(NumeroContato("(34) 99444-4444", null, 2, null)))
        val mariaConv2 = ContatoCelular(4L, "k-maria-conv-2", "Maria", listOf(NumeroContato("(34) 99877-3333", null, 2, null)))
        val mOutra2 = marcador(mariaBloq2.chave, "Maria")
        donaEscrevePrimeiro(chat3, "+55 34 99877-3333", "dono-maria-1h")
        agenda(mariaBloq2, mariaConv2)

        val depois = clock + 2 * 3_600_000L
        assertEquals(SendResult.Sent, processor(depois).process(batch(chat3, "Maria", "e-maria-1h", "Oi", time = depois)))
        val atendida = requireNotNull(bindings.get(chat3))
        assertFalse("não bloqueia após expirar pausa da dona", atendida.blocked)
        assertFalse(atendida.paused)
        assertEquals("Maria", atendida.displayLabel)
        assertNotEquals("não liga ao cliente errado", "maria-errada", atendida.clientId)
        assertEquals("ASK_NAME", db.dao().conversation(chat3)?.step)
        assertNotNull("marcador da outra Maria segue intacto", bindings.get(mOutra2))
        assertEquals(1, fake.sent.size)
        assertEquals(3, fonte.chamadas)
    }

    @Test fun `when every marker is proved another person, the proof is remembered and step two still links if agenda uniquely confirms`() = runBlocking {
        // Parte 1: marcador pedido depois de solta: sai no filtro -> solta: não é apagada e o marcador fica.
        val mariaBloq = ContatoCelular(1L, "k-maria-solta-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaConv = ContatoCelular(2L, "k-maria-solta-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mOutra = marcador(mariaBloq.chave, "Maria")
        gravarEscolhaDoDono(db.dao(), soltaEventKey(chat), clock - 5_000L)
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mOutra), clock - 2_000L)
        val horaDaSolta = db.dao().inboundEventAt(soltaEventKey(chat))!!
        donaEscrevePrimeiro(chat, "+55 34 99877-2222", "dono-solta-outra")
        agenda(mariaBloq, mariaConv)

        bindings.observe(chat, "Maria", clock)

        assertFalse(bindings.get(chat)!!.blocked)
        assertNotNull("marcador de outra pessoa intacto", bindings.get(mOutra))
        assertEquals("prova da agenda não altera solta: do desbloqueio à mão", horaDaSolta, db.dao().inboundEventAt(soltaEventKey(chat)))
        assertEquals(
            "a prova fica gravada por par com a hora do pedido provado",
            db.dao().inboundEventAt(marcadoEventKey(mOutra)),
            db.dao().inboundEventAt(outraEventKey(mOutra, chat)),
        )
        bindings.observe(chat, "Maria", clock + 1L)
        assertFalse("a mensagem seguinte não bloqueia", bindings.get(chat)!!.blocked)

        // Controle: bloqueio pedido DEPOIS da prova volta a valer para esta conversa.
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mOutra), clock + 2L)
        bindings.observe(chat, "Maria", clock + 3L)
        assertTrue("pedido novo do dono bloqueia", bindings.get(chat)!!.blocked)

        // Parte 2: o contato do marcador foi renomeado na agenda e só a cliente importada tem o nome -> segue para o passo 2 e liga.
        contato("clara-certa", "Clara Dias", OrigemCliente.Contatos("Clara"), phone = "34 99877-5555")
        val claraBloq = ContatoCelular(10L, "k-clara-bloq", "Clara Trabalho", listOf(NumeroContato("(34) 99111-5555", null, 2, null)))
        val claraCerta = ContatoCelular(11L, "k-clara-certa", "Clara", listOf(NumeroContato("(34) 99877-5555", null, 2, null)))
        val mClaraOutra = marcador(claraBloq.chave, "Clara")
        donaEscrevePrimeiro(chat2, "+55 34 99877-5555", "dono-clara")
        agenda(claraBloq, claraCerta)

        bindings.observe(chat2, "Clara", clock)

        val ligada = requireNotNull(bindings.get(chat2))
        assertFalse("não bloqueia pelo marcador da outra Clara", ligada.blocked)
        assertEquals("segue para o passo 2 e liga ao cliente confirmado pela agenda", "clara-certa", ligada.clientId)
        assertEquals("contatos", db.dao().client("clara-certa")!!.source)
        assertNotNull("marcador da outra Clara continua intacto", bindings.get(mClaraOutra))
    }

    @Test fun `recognizable conversation still blocks on same phone, missing permission, failed read, missing area code, or duplicate contact key`() = runBlocking {
        // 1. O contato do marcador tem o MESMO telefone da conversa: bloqueia.
        val c1 = "wa:" + "1".repeat(64)
        val mariaMesma = ContatoCelular(1L, "k-maria-mesma", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mMesma = marcador(mariaMesma.chave, "Maria")
        donaEscrevePrimeiro(c1, "+55 34 99877-2222", "d-mesma")
        agenda(mariaMesma)

        bindings.observe(c1, "Maria", clock)

        assertTrue("mesmo telefone deve bloquear", bindings.get(c1)!!.blocked)
        assertNull("marcador consumido", bindings.get(mMesma))
        assertEquals(1, fonte.chamadas)
        assertFalse(fonte.lidaDentroDeTransacao)

        // 2. Agenda sem permissão: bloqueia.
        val c2 = "wa:" + "2".repeat(64)
        val mSemPerm = marcador("k-sem-perm-rec", "Carla")
        donaEscrevePrimeiro(c2, "+55 34 99877-2222", "d-perm")
        fonte.leitura = LeituraContatos.SemPermissao

        bindings.observe(c2, "Carla", clock)

        assertTrue("sem permissão deve bloquear", bindings.get(c2)!!.blocked)
        assertNull(bindings.get(mSemPerm))
        assertEquals(2, fonte.chamadas)

        // 3. Agenda com falha: bloqueia.
        val c3 = "wa:" + "3".repeat(64)
        val mFalhou = marcador("k-falhou-rec", "Rita")
        donaEscrevePrimeiro(c3, "+55 34 99877-2222", "d-falhou")
        fonte.leitura = LeituraContatos.Falhou

        bindings.observe(c3, "Rita", clock)

        assertTrue("leitura que falhou deve bloquear", bindings.get(c3)!!.blocked)
        assertNull(bindings.get(mFalhou))
        assertEquals(3, fonte.chamadas)

        // 4. Contato do marcador sem DDD: dúvida, bloqueia.
        val c4 = "wa:" + "4".repeat(64)
        val laraConv = ContatoCelular(4L, "k-lara-conv", "Lara", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val laraSemDdd = ContatoCelular(5L, "k-lara-sem-ddd", "Lara", listOf(NumeroContato("99111-1111", null, 2, null)))
        val mSemDdd = marcador(laraSemDdd.chave, "Lara")
        donaEscrevePrimeiro(c4, "+55 34 99877-2222", "d-sem-ddd")
        agenda(laraConv, laraSemDdd)

        bindings.observe(c4, "Lara", clock)

        assertTrue("contato do marcador sem DDD deve bloquear", bindings.get(c4)!!.blocked)
        assertNull(bindings.get(mSemDdd))
        assertEquals(4, fonte.chamadas)

        // 5. Dois contatos com a mesma chave na agenda: dúvida, bloqueia.
        val c5 = "wa:" + "5".repeat(64)
        val ninaConv = ContatoCelular(6L, "k-nina-conv", "Nina", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val ninaDup1 = ContatoCelular(7L, "k-nina-dup", "Nina", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val ninaDup2 = ContatoCelular(8L, "k-nina-dup", "Nina", listOf(NumeroContato("(34) 99333-3333", null, 2, null)))
        val mDup = marcador("k-nina-dup", "Nina")
        donaEscrevePrimeiro(c5, "+55 34 99877-2222", "d-dup")
        agenda(ninaConv, ninaDup1, ninaDup2)

        bindings.observe(c5, "Nina", clock)

        assertTrue("dois contatos com a mesma chave deve bloquear", bindings.get(c5)!!.blocked)
        assertNull(bindings.get(mDup))
        assertEquals(5, fonte.chamadas)

        // 6. Fonte que lança exceção: vira Falhou e bloqueia sem quebrar observe.
        val c6 = "wa:" + "6".repeat(64)
        val mExcecao = marcador("k-excecao-rec", "Tânia")
        donaEscrevePrimeiro(c6, "+55 34 99877-2222", "d-exc")
        FonteDeContatos.atual = object : ContatosFonte {
            override suspend fun ler(): LeituraContatos = throw IllegalStateException("falha na agenda")
        }

        bindings.observe(c6, "Tânia", clock)

        assertTrue("exceção na agenda deve bloquear", bindings.get(c6)!!.blocked)
        assertNull(bindings.get(mExcecao))
    }

    @Test fun `recognizable conversation with two markers blocks only by the one not proved to be another person`() = runBlocking {
        // Caso 1: dois marcadores sem cliente — um provado de outra pessoa, outro sem DDD (dúvida).
        val mariaConv = ContatoCelular(1L, "k-maria-2m-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mariaOutra = ContatoCelular(2L, "k-maria-2m-outra", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaDuvida = ContatoCelular(3L, "k-maria-2m-duvida", "Maria", listOf(NumeroContato("99333-3333", null, 2, null)))
        val mOutra = marcador(mariaOutra.chave, "Maria")
        val mDuvida = marcador(mariaDuvida.chave, "Maria")
        donaEscrevePrimeiro(chat, "+55 34 99877-2222", "d-2m")
        agenda(mariaConv, mariaOutra, mariaDuvida)

        bindings.observe(chat, "Maria", clock)

        assertTrue("o segundo marcador continua bloqueando", bindings.get(chat)!!.blocked)
        assertNull("só o segundo marcador é consumido", bindings.get(mDuvida))
        assertNotNull("marcador provado de outra pessoa continua intacto", bindings.get(mOutra))
        assertEquals(1, fonte.chamadas)

        // A outra Maria escreve em conversa nova e nasce bloqueada consumindo o marcador preservado.
        bindings.observe(chat2, "Maria", clock + 1_000L)
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(mOutra))

        // Caso 2: um marcador sem cliente provado de outra pessoa e um marcador de cliente — bloqueia só pelo do cliente.
        val chat3 = "wa:" + "c".repeat(64)
        db.dao().saveClient(ClientEntity("c-paula", "Paula", "(34) 99877-6666"))
        val paulaConv = ContatoCelular(4L, "k-paula-conv", "Paula", listOf(NumeroContato("(34) 99877-6666", null, 2, null)))
        val paulaOutra = ContatoCelular(5L, "k-paula-outra", "Paula", listOf(NumeroContato("(34) 99111-6666", null, 2, null)))
        val mPaulaOutra = marcador(paulaOutra.chave, "Paula")
        val mPaulaCliente = marcador("cliente:c-paula", "Paula", clientId = "c-paula")
        donaEscrevePrimeiro(chat3, "+55 34 99877-6666", "d-paula")
        agenda(paulaConv, paulaOutra)

        bindings.observe(chat3, "Paula", clock)

        val bPaula = requireNotNull(bindings.get(chat3))
        assertTrue(bPaula.blocked)
        assertEquals("como o marcador de outra pessoa saiu, mantém o cliente do marcador que sobrou", "c-paula", bPaula.clientId)
        assertNull("marcador do cliente consumido", bindings.get(mPaulaCliente))
        assertNotNull("marcador provado de outra pessoa continua intacto", bindings.get(mPaulaOutra))
    }

    @Test fun `new conversation with same name blocks without reading agenda and other marker cases skip agenda`() = runBlocking {
        val mariaBloq = ContatoCelular(1L, "k-nova-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaConv = ContatoCelular(2L, "k-nova-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mMaria = marcador(mariaBloq.chave, "Maria")
        agenda(mariaBloq, mariaConv)

        // 1. Conversa nova (atual nulo) não tem telefone: bloqueia e não lê a agenda.
        bindings.observe(chat, "Maria", clock)
        assertTrue(bindings.get(chat)!!.blocked)
        assertNull(bindings.get(mMaria))
        assertEquals("conversa nova com marcador nunca lê a agenda", 0, fonte.chamadas)

        // 2. Conversa reconhecível sem mudança de chave não lê a agenda.
        val mVera = marcador("k-vera-igual", "Vera")
        donaEscrevePrimeiro(chat2, "Vera", "d-vera")
        bindings.observe(chat2, "Vera", clock)
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(mVera))
        assertEquals("sem mudança de chave não lê a agenda", 0, fonte.chamadas)

        // 3. Conversa reconhecível com rótulo antigo telefone sem DDD não lê a agenda.
        val c3 = "wa:" + "c".repeat(64)
        val mLucia = marcador("k-lucia-sem-ddd", "Lúcia")
        donaEscrevePrimeiro(c3, "99877-2222", "d-lucia")
        bindings.observe(c3, "Lúcia", clock)
        assertTrue(bindings.get(c3)!!.blocked)
        assertNull(bindings.get(mLucia))
        assertEquals("telefone antigo sem DDD não lê a agenda", 0, fonte.chamadas)

        // 4. Conversa reconhecível só com marcador de cliente não lê a agenda.
        val c4 = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("c-sonia", "Sônia", "(34) 99111-4444"))
        val mSonia = marcador("cliente:c-sonia", "Sônia", clientId = "c-sonia")
        donaEscrevePrimeiro(c4, "+55 34 99877-4444", "d-sonia")
        bindings.observe(c4, "Sônia", clock)
        assertTrue(bindings.get(c4)!!.blocked)
        assertEquals("c-sonia", bindings.get(c4)!!.clientId)
        assertNull(bindings.get(mSonia))
        assertEquals("marcador só de cliente não lê a agenda", 0, fonte.chamadas)

        // 5. Marcador com varios: provado de outra pessoa não bloqueia, não grava junto: e mantém varios:.
        val c5 = "wa:" + "e".repeat(64)
        val elisaBloq = ContatoCelular(
            5L,
            "k-elisa-varios",
            "Elisa",
            listOf(NumeroContato("(34) 99111-7777", null, 2, null), NumeroContato("(34) 99111-8888", null, 3, null)),
        )
        val elisaConv = ContatoCelular(6L, "k-elisa-conv", "Elisa", listOf(NumeroContato("(34) 99877-7777", null, 2, null)))
        val mElisa = marcador(elisaBloq.chave, "Elisa")
        db.dao().insertEvent(InboundEventEntity(variosEventKey(mElisa), clock - 5_000L))
        donaEscrevePrimeiro(c5, "+55 34 99877-7777", "d-elisa")
        agenda(elisaBloq, elisaConv)

        bindings.observe(c5, "Elisa", clock)

        assertFalse("marcador varios: de outra pessoa não bloqueia", bindings.get(c5)!!.blocked)
        assertNotNull("marcador varios: intacto", bindings.get(mElisa))
        assertEquals(1, db.dao().inboundEventCount(variosEventKey(mElisa)))
        assertEquals("não grava junto: quando marcador foi descartado", 0, db.dao().inboundEventCount(juntoEventKey(mElisa, c5)))
        assertEquals(1, fonte.chamadas)
    }

    // ---- Mudança de rótulo provada de outra pessoa pela agenda grava marca solta: -----------------------------------

    @Test fun `label change proved by agenda to be another person records solta mark so later label change or prune does not re-block`() = runBlocking {
        val mariaBloq = ContatoCelular(1L, "k-maria-rot-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val mariaConv = ContatoCelular(2L, "k-maria-rot-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val mOutra = marcador(mariaBloq.chave, "Maria")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mOutra), clock - 20_000L)
        // Conversa conhecida (não reconhecível): muda de rótulo telefone para "Maria" via bloquearAoMudarRotulo.
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-2222",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(mariaBloq, mariaConv)

        bindings.observe(chat, "Maria", clock)

        val aposMudanca = requireNotNull(bindings.get(chat))
        assertFalse("marcador provado de outra pessoa não bloqueia", aposMudanca.blocked)
        assertEquals("Maria", aposMudanca.displayLabel)
        assertNotNull("marcador da outra Maria segue intacto", bindings.get(mOutra))
        assertEquals("prova da agenda precisa gravar a marca do par antes do telefone sumir do rótulo", 1, db.dao().inboundEventCount(outraEventKey(mOutra, chat)))
        assertEquals("prova da agenda não grava solta:", 0, db.dao().inboundEventCount(soltaEventKey(chat)))
        assertEquals(1, fonte.chamadas)
        assertFalse(fonte.lidaDentroDeTransacao)

        // Agora o telefone sumiu do rótulo: outra troca de rótulo de volta para "Maria" não pode rebloquear.
        bindings.observe(chat, "Maria Silva", clock + 1_000L)
        bindings.observe(chat, "Maria", clock + 2_000L)
        assertFalse("sem telefone no rótulo, solta: impede bloquear pelo marcador antigo", bindings.get(chat)!!.blocked)
        assertNotNull(bindings.get(mOutra))

        // Mesmo após limpeza de 7 dias (conversa sem cliente podada), voltar como "Maria" não nasce bloqueado.
        val depois8Dias = clock + 8L * 86_400_000L
        bindings.observe(chat2, "Outro Contato", depois8Dias)
        assertNull("conversa sem cliente foi podada", bindings.get(chat))
        bindings.observe(chat, "Maria", depois8Dias + 1_000L)
        assertFalse("após poda, solta: continua protegendo contra o marcador antigo", bindings.get(chat)!!.blocked)
        assertNotNull("marcador segue intacto para a outra Maria", bindings.get(mOutra))

        // A outra Maria em conversa nova ainda nasce bloqueada consumindo o marcador.
        val outraConv = "wa:" + "9".repeat(64)
        bindings.observe(outraConv, "Maria", depois8Dias + 2_000L)
        assertTrue(bindings.get(outraConv)!!.blocked)
        assertNull(bindings.get(mOutra))

        // Bloqueio pedido DEPOIS da prova da agenda volta a valer.
        bindings.observe(chat, "Maria Nova", depois8Dias + 3_000L)
        val mDepois = marcador("k-maria-depois", "Maria")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mDepois), depois8Dias + 4_000L)
        bindings.observe(chat, "Maria", depois8Dias + 5_000L)
        assertTrue("bloqueio pedido depois de solta: precisa valer", bindings.get(chat)!!.blocked)
        assertNull(bindings.get(mDepois))
    }

    @Test fun `proof about one name keeps a newer block asked under another name of the same person`() = runBlocking {
        // O mesmo número está em dois contatos: "Maria" e "Maria Trabalho". O dono bloqueou o segundo; outra Maria também está bloqueada.
        val outraMaria = ContatoCelular(1L, "k-dn-outra", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val maria = ContatoCelular(2L, "k-dn-maria", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val trabalho = ContatoCelular(3L, "k-dn-trabalho", "Maria Trabalho", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(marcador(outraMaria.chave, "Maria")), clock - 30_000L)
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(marcador(trabalho.chave, "Maria Trabalho")), clock - 20_000L)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-2222",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(outraMaria, maria, trabalho)

        bindings.observe(chat, "Maria", clock)
        assertFalse("o pedido da outra Maria não é dela", bindings.get(chat)!!.blocked)

        bindings.observe(chat, "Maria Trabalho", clock + 1_000L)
        assertTrue("o dono bloqueou esta pessoa pelo outro nome", bindings.get(chat)!!.blocked)
    }

    @Test fun `label change when agenda cannot be read blocks and never records solta mark`() = runBlocking {
        suspend fun salvarConhecida(id: String, rotulo: String, clientId: String? = null) {
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = id,
                    displayLabel = rotulo,
                    clientId = clientId,
                    paused = false,
                    lastSeenAt = clock - 5_000L,
                    automationSince = clock - 10_000L,
                    lastProcessedAt = clock - 5_000L,
                ),
            )
        }

        // 1. Sem permissão: bloqueia e nunca grava solta:.
        val c1 = "wa:" + "1".repeat(64)
        val m1 = marcador("k-rot-sem-perm", "Carla")
        salvarConhecida(c1, "+55 34 99877-2222")
        fonte.leitura = LeituraContatos.SemPermissao
        bindings.observe(c1, "Carla", clock)
        assertTrue(bindings.get(c1)!!.blocked)
        assertNull(bindings.get(m1))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(c1)))

        // 2. Falha ao ler agenda: bloqueia e nunca grava solta:.
        val c2 = "wa:" + "2".repeat(64)
        val m2 = marcador("k-rot-falhou", "Rita")
        salvarConhecida(c2, "+55 34 99877-2222")
        fonte.leitura = LeituraContatos.Falhou
        bindings.observe(c2, "Rita", clock)
        assertTrue(bindings.get(c2)!!.blocked)
        assertNull(bindings.get(m2))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(c2)))

        // 3. Sem fonte de contatos (agenda nula): bloqueia e nunca grava solta:.
        val c3 = "wa:" + "3".repeat(64)
        val m3 = marcador("k-rot-nula", "Sônia")
        salvarConhecida(c3, "+55 34 99877-2222")
        FonteDeContatos.atual = null
        bindings.observe(c3, "Sônia", clock)
        assertTrue(bindings.get(c3)!!.blocked)
        assertNull(bindings.get(m3))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(c3)))

        // 4. Agenda lida mas marcador é da mesma pessoa: bloqueia e nunca grava solta:.
        FonteDeContatos.atual = fonte
        val c4 = "wa:" + "4".repeat(64)
        val veraMesma = ContatoCelular(4L, "k-rot-vera", "Vera", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val m4 = marcador(veraMesma.chave, "Vera")
        salvarConhecida(c4, "+55 34 99877-2222")
        agenda(veraMesma)
        bindings.observe(c4, "Vera", clock)
        assertTrue(bindings.get(c4)!!.blocked)
        assertNull(bindings.get(m4))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(c4)))

        // 5. Marcador de outro cliente em conversa com cliente confirmado (sem prova da agenda): não bloqueia e não grava solta:.
        val c5 = "wa:" + "5".repeat(64)
        db.dao().saveClient(ClientEntity("c-clara-1", "Clara 1", "(34) 99111-0000"))
        db.dao().saveClient(ClientEntity("c-clara-2", "Clara 2", "(34) 99222-0000"))
        val m5 = marcador("cliente:c-clara-1", "Clara", clientId = "c-clara-1")
        salvarConhecida(c5, "Clara Antiga", clientId = "c-clara-2")
        bindings.observe(c5, "Clara", clock)
        assertFalse(bindings.get(c5)!!.blocked)
        assertNotNull(bindings.get(m5))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(c5)))
    }

    // ---- Prova da agenda por par (marcador, conversa) sem derrubar bloqueios mais antigos ---------------------------

    @Test fun `older pre-block under another name of the same person still blocks after agenda proves newer homonym is another person`() = runBlocking {
        // Caso 1 (conversa conhecida): às 10h bloqueia "Beto Obra" (número A); às 11h bloqueia "Beto" (número B, outra pessoa).
        val betoObra = ContatoCelular(1L, "k-beto-obra", "Beto Obra", listOf(NumeroContato("(34) 99877-1111", null, 2, null)))
        val betoA = ContatoCelular(2L, "k-beto-a", "Beto", listOf(NumeroContato("(34) 99877-1111", null, 2, null)))
        val betoB = ContatoCelular(3L, "k-beto-b", "Beto", listOf(NumeroContato("(34) 99111-9999", null, 2, null)))
        val mObra = marcador(betoObra.chave, "Beto Obra")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mObra), clock - 20_000L)
        val mBeto = marcador(betoB.chave, "Beto")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mBeto), clock - 10_000L)
        val horaMBeto = requireNotNull(db.dao().inboundEventAt(marcadoEventKey(mBeto)))

        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1111",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(betoObra, betoA, betoB)

        // A aparece como "Beto": a agenda prova que o pedido das 11h é de outra pessoa e grava só o par (mBeto, chat).
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Beto", "e-beto-1", "Oi", time = clock)))
        assertFalse("o bloqueio do outro Beto não pega A", bindings.get(chat)!!.blocked)
        assertEquals("Beto", bindings.get(chat)!!.displayLabel)
        assertNotNull(bindings.get(mBeto))
        assertNotNull(bindings.get(mObra))
        assertEquals(horaMBeto, db.dao().inboundEventAt(outraEventKey(mBeto, chat)))
        assertEquals("prova da agenda não pode gravar solta: na conversa", 0, db.dao().inboundEventCount(soltaEventKey(chat)))
        assertEquals(1, fake.sent.size)

        // Depois A passa a aparecer como "Beto Obra": o bloqueio das 10h continua valendo e o robô se cala.
        assertNull(processor(clock + 1_000L).process(batch(chat, "Beto Obra", "e-beto-2", "Beto Souza", time = clock + 1_000L)))
        assertTrue("bloqueio mais antigo da própria pessoa tem de valer", bindings.get(chat)!!.blocked)
        assertNull("marcador Beto Obra foi consumido", bindings.get(mObra))
        assertNotNull("marcador do outro Beto segue guardado para B", bindings.get(mBeto))
        assertEquals("robô não responde quem o dono bloqueou", 1, fake.sent.size)

        // Caso 2 (conversa reconhecível: dona escreveu primeiro): mesma ordem de horários.
        val leoOficina = ContatoCelular(4L, "k-leo-oficina", "Léo Oficina", listOf(NumeroContato("(34) 99877-3333", null, 2, null)))
        val leoC = ContatoCelular(5L, "k-leo-c", "Léo", listOf(NumeroContato("(34) 99877-3333", null, 2, null)))
        val leoD = ContatoCelular(6L, "k-leo-d", "Léo", listOf(NumeroContato("(34) 99222-8888", null, 2, null)))
        val mLeoOficina = marcador(leoOficina.chave, "Léo Oficina")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mLeoOficina), clock - 8_000L)
        val mLeoD = marcador(leoD.chave, "Léo")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mLeoD), clock - 4_000L)
        donaEscrevePrimeiro(chat2, "+55 34 99877-3333", "dono-leo-par")
        agenda(leoOficina, leoC, leoD)

        bindings.observe(chat2, "Léo", clock + 2_000L)
        assertFalse(bindings.get(chat2)!!.blocked)
        assertEquals(1, db.dao().inboundEventCount(outraEventKey(mLeoD, chat2)))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(chat2)))

        bindings.observe(chat2, "Léo Oficina", clock + 3_000L)
        assertTrue("conversa reconhecível também respeita o bloqueio mais antigo do outro nome", bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(mLeoOficina))
        assertNotNull(bindings.get(mLeoD))
    }

    @Test fun `innocent homonym proved by agenda stays free on every following message and label change while blocked homonym still blocks`() = runBlocking {
        val betoBloq = ContatoCelular(1L, "k-beto-hom-bloq", "Beto", listOf(NumeroContato("(34) 99111-9999", null, 2, null)))
        val betoLivre = ContatoCelular(2L, "k-beto-hom-livre", "Beto", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
        val betoLivre2 = ContatoCelular(3L, "k-beto-hom-livre2", "Beto", listOf(NumeroContato("(34) 99877-4444", null, 2, null)))
        val mBeto = marcador(betoBloq.chave, "Beto")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mBeto), clock - 10_000L)
        val horaPedido = requireNotNull(db.dao().inboundEventAt(marcadoEventKey(mBeto)))

        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-2222",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(betoBloq, betoLivre, betoLivre2)

        // 1ª mensagem: muda de telefone para "Beto", agenda prova outra pessoa, robô responde.
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Beto", "e-hom-liv-1", "Oi", time = clock)))
        assertFalse(bindings.get(chat)!!.blocked)
        assertEquals(horaPedido, db.dao().inboundEventAt(outraEventKey(mBeto, chat)))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(chat)))
        assertNotNull(bindings.get(mBeto))

        // 2ª mensagem com o mesmo rótulo "Beto": continua livre e respondida.
        assertEquals(SendResult.Sent, processor(clock + 1_000L).process(batch(chat, "Beto", "e-hom-liv-2", "Beto Souza", time = clock + 1_000L)))
        assertFalse(bindings.get(chat)!!.blocked)
        assertNotNull(bindings.get(mBeto))

        // 3ª e 4ª mensagens: muda para outro nome e volta para "Beto" (sem telefone no rótulo nem no cadastro): segue livre.
        assertEquals(SendResult.Sent, processor(clock + 2_000L).process(batch(chat, "Beto Centro", "e-hom-liv-3", "menu", time = clock + 2_000L)))
        assertEquals(SendResult.Sent, processor(clock + 3_000L).process(batch(chat, "Beto", "e-hom-liv-4", "menu", time = clock + 3_000L)))
        assertFalse("homônimo inocente segue livre ao voltar para o mesmo nome sem telefone no rótulo", bindings.get(chat)!!.blocked)
        assertEquals(4, fake.sent.size)
        assertNotNull(bindings.get(mBeto))

        // Outro homônimo sem cliente passa por limpeza de 7 dias e volta como "Beto": nasce livre e o robô responde.
        val chatPodada = "wa:" + "c".repeat(64)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatPodada,
                displayLabel = "+55 34 99877-4444",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        bindings.observe(chatPodada, "Beto", clock + 4_000L)
        assertFalse(bindings.get(chatPodada)!!.blocked)
        assertEquals(horaPedido, db.dao().inboundEventAt(outraEventKey(mBeto, chatPodada)))

        val depois8Dias = clock + 8L * 86_400_000L
        bindings.observe("wa:" + "d".repeat(64), "Outro Contato", depois8Dias)
        assertNull("conversa sem cliente foi podada após 7 dias", bindings.get(chatPodada))
        assertEquals(
            SendResult.Sent,
            processor(depois8Dias + 1_000L).process(batch(chatPodada, "Beto", "e-hom-liv-5", "Oi", time = depois8Dias + 1_000L)),
        )
        assertFalse("após poda de 7 dias, homônimo inocente continua livre", bindings.get(chatPodada)!!.blocked)
        assertEquals(5, fake.sent.size)
        assertNotNull(bindings.get(mBeto))

        // O Beto que o dono realmente bloqueou escreve: nasce bloqueado, consome o marcador e limpa as marcas outra: dele.
        assertNull(processor(depois8Dias + 2_000L).process(batch(chat2, "Beto", "e-hom-bloq", "Oi", time = depois8Dias + 2_000L)))
        assertTrue(bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(mBeto))
        assertEquals("ao consumir o marcador, suas marcas outra: saem junto", 0, db.dao().inboundEventCount(outraEventKey(mBeto, chat)))
        assertEquals(0, db.dao().inboundEventCount(outraEventKey(mBeto, chatPodada)))
        assertEquals(5, fake.sent.size)
    }

    @Test fun `manual unblock suppresses all earlier blocks, re-blocking marker overrides agenda proof, deleting marker cleans pair marks, and legacy solta still works`() = runBlocking {
        // 1. Desbloqueio à mão (solta:) continua valendo para TODOS os pedidos anteriores, de qualquer nome.
        val mLeoObra = marcador("k-leo-manual-obra", "Léo Obra")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mLeoObra), clock - 20_000L)
        val mLeo = marcador("k-leo-manual", "Léo")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mLeo), clock - 15_000L)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "+55 34 99877-1111",
                clientId = null,
                paused = true,
                lastSeenAt = clock - 12_000L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        assertTrue(bindings.unblock(chat, clock - 10_000L))
        assertEquals(SendResult.Sent, processor(clock).process(batch(chat, "Léo", "e-man-1", "Oi", time = clock)))
        assertFalse(bindings.get(chat)!!.blocked)
        assertEquals(SendResult.Sent, processor(clock + 1_000L).process(batch(chat, "Léo Obra", "e-man-2", "Léo Silva", time = clock + 1_000L)))
        assertFalse("desbloqueio à mão vale para todos os pedidos anteriores", bindings.get(chat)!!.blocked)
        assertNotNull(bindings.get(mLeo))
        assertNotNull(bindings.get(mLeoObra))

        // 2. Desbloqueio à mão antigo + prova da agenda depois NÃO avança solta: nem derruba bloqueio intermediário.
        val nandoObra = ContatoCelular(10L, "k-nando-obra", "Nando Obra", listOf(NumeroContato("(34) 99877-5555", null, 2, null)))
        val nandoA = ContatoCelular(11L, "k-nando-a", "Nando", listOf(NumeroContato("(34) 99877-5555", null, 2, null)))
        val nandoB = ContatoCelular(12L, "k-nando-b", "Nando", listOf(NumeroContato("(34) 99111-5555", null, 2, null)))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat2,
                displayLabel = "+55 34 99877-5555",
                clientId = null,
                paused = true,
                lastSeenAt = clock - 9_000L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        assertTrue(bindings.unblock(chat2, clock - 8_000L))
        val soltaAntiga = requireNotNull(db.dao().inboundEventAt(soltaEventKey(chat2)))
        val mNandoObra = marcador(nandoObra.chave, "Nando Obra")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mNandoObra), clock - 6_000L)
        val mNandoB = marcador(nandoB.chave, "Nando")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mNandoB), clock - 4_000L)
        agenda(nandoObra, nandoA, nandoB)

        bindings.observe(chat2, "Nando", clock + 2_000L)
        assertFalse(bindings.get(chat2)!!.blocked)
        assertEquals("prova da agenda não altera solta: antiga", soltaAntiga, db.dao().inboundEventAt(soltaEventKey(chat2)))
        assertEquals(1, db.dao().inboundEventCount(outraEventKey(mNandoB, chat2)))

        bindings.observe(chat2, "Nando Obra", clock + 3_000L)
        assertTrue("bloqueio intermediário pedido após o desbloqueio à mão tem de valer", bindings.get(chat2)!!.blocked)
        assertNull(bindings.get(mNandoObra))
        assertNotNull(bindings.get(mNandoB))

        // 3. Novo bloqueio do mesmo marcador depois faz a marca outra: deixar de valer (inclusive em marcador legado sem marcado:).
        val chat3 = "wa:" + "c".repeat(64)
        val vitorB = ContatoCelular(13L, "k-vitor-b", "Vitor", listOf(NumeroContato("(34) 99111-6666", null, 2, null)))
        val vitorA = ContatoCelular(14L, "k-vitor-a", "Vitor", listOf(NumeroContato("(34) 99877-6666", null, 2, null)))
        val mVitor = marcador(vitorB.chave, "Vitor")
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mVitor), clock - 2_000L)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat3,
                displayLabel = "+55 34 99877-6666",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(vitorB, vitorA)

        bindings.observe(chat3, "Vitor", clock + 4_000L)
        assertFalse(bindings.get(chat3)!!.blocked)
        assertEquals(1, db.dao().inboundEventCount(outraEventKey(mVitor, chat3)))
        bindings.observe(chat3, "Vitor Novo", clock + 5_000L)
        bindings.observe(chat3, "Vitor", clock + 6_000L)
        assertFalse("antes de renovar o bloqueio, continua livre", bindings.get(chat3)!!.blocked)

        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mVitor), clock + 7_000L)
        bindings.observe(chat3, "Vitor Novo", clock + 8_000L)
        bindings.observe(chat3, "Vitor", clock + 9_000L)
        assertTrue("novo bloqueio do mesmo marcador vence a marca outra: anterior", bindings.get(chat3)!!.blocked)
        assertNull(bindings.get(mVitor))
        assertEquals(0, db.dao().inboundEventCount(outraEventKey(mVitor, chat3)))

        // Marcador legado (sem marcado:): prova grava 0L e bloquear de novo depois volta a bloquear mesmo com relógio atrasado.
        val chat3b = "wa:" + "9".repeat(64)
        val igorB = ContatoCelular(17L, "k-igor-b", "Igor", listOf(NumeroContato("(34) 99111-8888", null, 2, null)))
        val igorA = ContatoCelular(18L, "k-igor-a", "Igor", listOf(NumeroContato("(34) 99877-8888", null, 2, null)))
        val mIgor = marcador(igorB.chave, "Igor")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat3b,
                displayLabel = "+55 34 99877-8888",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(igorB, igorA)
        bindings.observe(chat3b, "Igor", clock + 9_100L)
        assertFalse(bindings.get(chat3b)!!.blocked)
        assertEquals(0L, db.dao().inboundEventAt(outraEventKey(mIgor, chat3b)))
        bindings.observe(chat3b, "Igor Novo", clock + 9_200L)
        bindings.observe(chat3b, "Igor", clock + 9_300L)
        assertFalse(bindings.get(chat3b)!!.blocked)
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(mIgor), 0L)
        bindings.observe(chat3b, "Igor Novo", clock + 9_400L)
        bindings.observe(chat3b, "Igor", clock + 9_500L)
        assertTrue("novo bloqueio em marcador legado vence outra: de 0L", bindings.get(chat3b)!!.blocked)
        assertNull(bindings.get(mIgor))

        // 4. Apagar o marcador à mão (desbloquearMarcador e desbloquear) remove todas as marcas outra: dele.
        val chat4 = "wa:" + "d".repeat(64)
        val caioB = ContatoCelular(15L, "k-caio-b", "Caio", listOf(NumeroContato("(34) 99111-7777", null, 2, null)))
        val caioA = ContatoCelular(16L, "k-caio-a", "Caio", listOf(NumeroContato("(34) 99877-7777", null, 2, null)))
        val mCaio = marcador(caioB.chave, "Caio")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat4,
                displayLabel = "+55 34 99877-7777",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        agenda(caioB, caioA)
        bindings.observe(chat4, "Caio", clock + 10_000L)
        assertEquals(1, db.dao().inboundEventCount(outraEventKey(mCaio, chat4)))
        assertTrue(ClientesAcoes(db).desbloquearMarcador(mCaio))
        assertNull(bindings.get(mCaio))
        assertEquals("desbloquearMarcador remove outra:", 0, db.dao().inboundEventCount(outraEventKey(mCaio, chat4)))

        val mCaio2 = marcador("k-caio-2", "Caio")
        db.dao().insertEvent(InboundEventEntity(outraEventKey(mCaio2, chat4), clock))
        assertEquals(1, ClientesAcoes(db).desbloquear(listOf(mCaio2), clock + 11_000L))
        assertNull(bindings.get(mCaio2))
        assertEquals("ClientesAcoes.desbloquear remove outra: junto do marcador", 0, db.dao().inboundEventCount(outraEventKey(mCaio2, chat4)))

        // 5. Marca solta: gravada por versão antiga continua valendo como antes.
        val chat5 = "wa:" + "e".repeat(64)
        val mRui = marcador("k-rui-legado", "Rui")
        gravarMarcaComHora(db.dao(), marcadoEventKey(mRui), clock - 20_000L)
        gravarMarcaComHora(db.dao(), soltaEventKey(chat5), clock - 10_000L)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat5,
                displayLabel = "Rui Antigo",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 5_000L,
                automationSince = clock - 10_000L,
                lastProcessedAt = clock - 5_000L,
            ),
        )
        bindings.observe(chat5, "Rui", clock + 12_000L)
        assertFalse("solta: antiga continua valendo contra pedidos anteriores", bindings.get(chat5)!!.blocked)
        assertNotNull(bindings.get(mRui))
    }

    @Test fun `owner-first paused conversation with pre-blocked name still blocks during small clock skew without moving lastSeenAt back`() = runBlocking {
        val now = clock
        val ahead = now + 5 * 60_000L
        val marcadorId = marcador("lookup-gelo-skew", "Distribuidora Gelo")

        // A fala do dono chega com o relógio 5 min adiantado e cria a conversa pausada sem cliente com lastSeenAt = now + 5 min.
        processor(ahead).process(batch(chat, "Distribuidora Gelo", "dono-skew", "Já respondi", time = now - 1_000L, own = true))
        val criada = requireNotNull(bindings.get(chat))
        assertTrue("premissa: é a conversa criada só pela fala do dono", ehConversaDaDonaSemCliente(criada))
        assertEquals(ahead, criada.lastSeenAt)
        assertFalse(criada.blocked)
        assertNotNull(bindings.get(marcadorId))

        // O relógio corrige para now: mesmo sem mudança de rótulo e com lastSeenAt 5 min à frente, o pré-bloqueio tem de valer.
        bindings.observe(chat, "Distribuidora Gelo", now)

        val bloqueada = requireNotNull(bindings.get(chat))
        assertTrue("pré-bloqueio precisa valer com pequeno recuo do relógio", bloqueada.blocked)
        assertTrue(bloqueada.paused)
        assertEquals(0L, bloqueada.pausedAt)
        assertNull(bloqueada.clientId)
        assertEquals("Distribuidora Gelo", bloqueada.displayLabel)
        assertEquals("lastSeenAt não pode recuar", ahead, bloqueada.lastSeenAt)
        assertFalse(isContactPreBlock(bloqueada))
        assertNull("marcador consumido", bindings.get(marcadorId))
        assertEquals("marcador sem mudança de chave não lê agenda", 0, fonte.chamadas)
    }

    @Test fun `label truncation to 120 chars never splits a surrogate pair in recognition helpers`() = runBlocking {
        val chat3 = "wa:" + "c".repeat(64)
        val chat4 = "wa:" + "d".repeat(64)

        // 1) reconhecerNaPrimeiraMensagem: emoji na fronteira 119..120 é removido inteiro e casa com marcador de 119 chars.
        val nome119 = "A".repeat(119)
        marcador("lookup-emoji-119", nome119)
        val reconheceu119 = db.withTransaction {
            reconhecerNaPrimeiraMensagem(db, chat, "$nome119😎", clock, atual = null, agenda = null)
        }
        assertTrue(reconheceu119)
        val gravada119 = requireNotNull(bindings.get(chat))
        assertEquals(nome119, gravada119.displayLabel)
        assertFalse(gravada119.displayLabel.any { it.isHighSurrogate() || it.isLowSurrogate() })

        // Controle: emoji que cabe inteiro (118 + 2 = 120 UTF-16) é preservado.
        val nomeComEmoji = "A".repeat(118) + "😎"
        marcador("lookup-emoji-120", nomeComEmoji)
        val reconheceu120 = db.withTransaction {
            reconhecerNaPrimeiraMensagem(db, chat2, "${nomeComEmoji}Z", clock, atual = null, agenda = null)
        }
        assertTrue(reconheceu120)
        assertEquals(nomeComEmoji, requireNotNull(bindings.get(chat2)).displayLabel)

        // 2) bloquearAoMudarRotulo: não deixa surrogate órfão ao cortar o novo rótulo em 120 chars.
        val nomeMudar = "B".repeat(119)
        marcador("lookup-mudar-emoji", nomeMudar)
        val atual = MessagingBindingEntity(
            conversationId = chat3,
            displayLabel = "Outro",
            clientId = null,
            paused = false,
            lastSeenAt = clock - 1_000L,
            automationSince = clock - 2_000L,
            lastProcessedAt = clock - 1_000L,
        )
        db.dao().saveMessagingBinding(atual)
        val bloqueou = db.withTransaction {
            bloquearAoMudarRotulo(db, atual, "$nomeMudar😎", clock)
        }
        assertTrue(bloqueou)
        val gravada3 = requireNotNull(bindings.get(chat3))
        assertTrue(gravada3.blocked)
        assertEquals(nomeMudar, gravada3.displayLabel)
        assertFalse(gravada3.displayLabel.any { it.isHighSurrogate() || it.isLowSurrogate() })

        // 3) lerAgendaParaReconhecer: corta em 119 sem partir o emoji e encontra o cliente dos contatos.
        val nomeAgenda = "C".repeat(119)
        contato("c-emoji", nomeAgenda, OrigemCliente.Contatos(nomeAgenda))
        agenda(celular(nomeAgenda))
        val leitura = lerAgendaParaReconhecer(db, chat4, "$nomeAgenda😎")
        assertTrue("emoji partido quebraria contactNameKey e impediria ler a agenda", leitura is LeituraContatos.Lidos)
    }

    @Test fun `long contact names over 120 chars and invisible marks match in agendaConfirma and marcadoresSemOutraPessoa`() = runBlocking {
        // 1) agendaConfirma: cliente e contato com >120 chars (e marca invisível no rótulo do WhatsApp) se reconhecem.
        val base120 = "M".repeat(119) + "Z"
        val nomeLongoAgenda = "${base120}EXTRA"
        contato("c-longo", base120, OrigemCliente.Contatos(nomeLongoAgenda), phone = "(34) 99877-1203")
        agenda(celular(nomeLongoAgenda, "(34) 99877-1203", id = 10L))
        val reconheceu = db.withTransaction {
            reconhecerNaPrimeiraMensagem(db, chat, "\u200B$base120", clock, atual = null, agenda = fonte.leitura)
        }
        assertTrue("contato >120 chars com marca invisível deve confirmar o cliente existente", reconheceu)
        assertEquals("c-longo", requireNotNull(bindings.get(chat)).clientId)
        assertEquals(1, clientCount())

        // 2) marcadoresSemOutraPessoa: contato legítimo >120 chars descarta marcador de outra pessoa sem bloquear o cliente.
        val prefixo120 = "N".repeat(119) + "X"
        val nomeLegitimo = "${prefixo120}OUTRO"
        val nomeOutro = "${prefixo120}DIF"
        db.dao().saveClient(ClientEntity("c-legitimo", "Legítimo", "(34) 99877-1203"))
        val marcadorOutro = marcador("lookup-outro-longo", nomeOutro, clientId = null)
        val atual = MessagingBindingEntity(
            conversationId = chat2,
            displayLabel = "+55 34 99877-1203",
            clientId = "c-legitimo",
            paused = false,
            lastSeenAt = clock - 1_000L,
            automationSince = clock - 2_000L,
            lastProcessedAt = clock - 1_000L,
        )
        db.dao().saveMessagingBinding(atual)
        val leituraMarcador = LeituraContatos.Lidos(
            listOf(
                ContatoCelular(20L, "lookup-legitimo-longo", nomeLegitimo, listOf(NumeroContato("(34) 99877-1203", null, 2, null))),
                ContatoCelular(21L, "lookup-outro-longo", nomeOutro, listOf(NumeroContato("(11) 98888-7777", null, 2, null))),
            ),
            truncado = false,
        )
        val bloqueou = db.withTransaction {
            bloquearAoMudarRotulo(db, atual, "\u200B$prefixo120", clock, agenda = leituraMarcador)
        }
        assertFalse("marcador de outra pessoa deve ser descartado quando contato legítimo >120 chars confirma o telefone", bloqueou)
        assertFalse(requireNotNull(bindings.get(chat2)).blocked)
        assertNotNull("marcador da outra pessoa continua guardado", bindings.get(marcadorOutro))

        // 3) Mesmo fluxo via ConversationBindings.observe (label chega inteiro a lerAgenda/reconhecer/bloquear, mas grava cortado em 120).
        val chat3 = "wa:" + "c".repeat(64)
        val chat4 = "wa:" + "d".repeat(64)
        val baseObs120 = "P".repeat(119) + "Z"
        val nomeObsAgenda = "${baseObs120}EXTRA"
        contato("c-longo-obs", baseObs120, OrigemCliente.Contatos(nomeObsAgenda), phone = "(34) 99877-1203")
        agenda(celular(nomeObsAgenda, "(34) 99877-1203", id = 30L))
        fonte.chamadas = 0
        bindings.observe(chat3, "\u200B$baseObs120", clock)
        val obsLigada = requireNotNull(bindings.get(chat3))
        assertEquals("c-longo-obs", obsLigada.clientId)
        assertEquals(120, obsLigada.displayLabel.length)
        assertTrue("lerAgendaParaReconhecer deve ler a agenda via observe", fonte.chamadas > 0)

        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat4,
                displayLabel = "+55 34 99877-1203",
                clientId = "c-legitimo",
                paused = false,
                lastSeenAt = clock - 1_000L,
                automationSince = clock - 2_000L,
                lastProcessedAt = clock - 1_000L,
            ),
        )
        fonte.leitura = leituraMarcador
        fonte.chamadas = 0
        bindings.observe(chat4, "\u200B$prefixo120", clock)
        val obsNaoBloqueada = requireNotNull(bindings.get(chat4))
        assertFalse("observe nao pode bloquear cliente legitimo com contato >120 chars e marca invisivel", obsNaoBloqueada.blocked)
        assertEquals(120, obsNaoBloqueada.displayLabel.length)
        assertTrue("lerAgendaParaReconhecer deve ler a agenda na mudanca de rotulo via observe", fonte.chamadas > 0)
        assertNotNull("marcador da outra pessoa continua guardado apos observe", bindings.get(marcadorOutro))
    }
}
