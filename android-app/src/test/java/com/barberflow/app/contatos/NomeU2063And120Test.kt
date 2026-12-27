package com.barberflow.app.contatos

import android.app.Notification
import android.app.Person
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.clientesconversas.nomeNoWhatsAppDe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.OperationalNotificationParser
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Cobertura focada do lote 0.5.91-nome-u2063-120:
 * - U+2063 (INVISIBLE_SEPARATOR) tratado como invisível sem quebrar `encodeOrigem`/`decodeOrigem`;
 * - filtro de caracteres invisíveis/bidi e controle em `displayLabel`/`senderName`/`selfName` e `nomeNoWhatsAppDe`;
 * - `contactNameKey120` nas 8 chamadas de `ClienteDetalheSheet`, `ClientesAcoes` e `ClientesModelo`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NomeU2063And120Test {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var acoes: ClientesAcoes
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val now: Long = LocalDateTime.parse("2026-12-20T09:10:00").atZone(zone).toInstant().toEpochMilli()

    private val dao get() = db.dao()

    @Before
    fun setUp() {
        FonteDeContatos.atual = null
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        acoes = ClientesAcoes(db)
    }

    @After
    fun tearDown() {
        FonteDeContatos.atual = null
        db.close()
    }

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun notification(
        body: String,
        sender: Person?,
        shortcut: String? = "chat-0591",
        user: Person = person("Loja", "self"),
        at: Long = 1_000L,
    ): Notification {
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, sender))
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private fun conv(
        id: String,
        rotulo: String,
        clientId: String? = null,
        blocked: Boolean = false,
        paused: Boolean = blocked,
        lastSeenAt: Long = now - 60_000L,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = paused,
        lastSeenAt = lastSeenAt,
        blocked = blocked,
    )

    private fun marcador(id: String, rotulo: String, clientId: String? = null) =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
        )

    private fun detalheDe(
        clientId: String,
        clients: List<ClientEntity>,
        allBindings: List<MessagingBindingEntity>,
    ) = montarDetalhe(
        linha = montarClientes(clients, allBindings, emptyList(), emptyList(), now, zone, FiltroClientes.TODOS)
            .linhas.single { it.clientId == clientId },
        clients = clients,
        bindings = allBindings,
        sessions = emptyList(),
        appointments = emptyList(),
        now = now,
        zone = zone,
        robo = RoboAgora.RESPONDE,
    )

    @Test
    fun `u2063 is treated as invisible in display name matchability phone detection and contactNameKey120`() {
        assertEquals("", contactDisplayName("\u2063"))
        assertEquals("André Souza", contactDisplayName("\u2063André\u2063 Souza\u2063"))
        assertEquals("~Thiago", contactDisplayName("\u2063~Thiago"))
        assertFalse(isMatchableLabel("\u2063"))
        assertFalse(isMatchableLabel("\u2063~Thiago"))
        assertFalse(isMatchableLabel("\u2063Conversa"))
        assertTrue(pareceRotuloDeTelefone("+55\u206311999999999"))
        assertFalse(isMatchableLabel("+55\u206311999999999"))
        assertTrue(isMatchableLabel("Ana \uD83D\uDC69\u200D\uD83D\uDCBB"))
        assertEquals("a" + "b".repeat(119), contactNameKey120("a\u2063" + "b".repeat(120)))
        assertEquals(contactNameKey120("A".repeat(120) + " Silva"), contactNameKey120("A".repeat(120) + " Souza"))
    }

    @Test
    fun `encodeOrigem and decodeOrigem keep u2063 field splitting intact`() {
        val hash = preBlockId("k-0591")
        val completo = OrigemCliente.Contatos(nomeNoWhatsApp = "Diego Costa", apelido = "Dieguinho", chaveHash = hash)
        val codificado = requireNotNull(encodeOrigem(completo))
        assertEquals("contatos\u2063Diego Costa\u2063Dieguinho\u2063$hash", codificado)
        assertEquals(completo, decodeOrigem(codificado))

        val comSeparador = OrigemCliente.Contatos(nomeNoWhatsApp = "A\u2063B", apelido = "C\u2063D", chaveHash = hash)
        assertEquals(OrigemCliente.Contatos("AB", "CD", hash), decodeOrigem(encodeOrigem(comSeparador)))

        val soSeparadorNoNome = OrigemCliente.Contatos(nomeNoWhatsApp = "\u2063", apelido = "Apelido", chaveHash = hash)
        assertEquals("contatos\u2063\u2063Apelido\u2063$hash", encodeOrigem(soSeparadorNoNome))
        assertEquals(OrigemCliente.Contatos(null, "Apelido", hash), decodeOrigem(encodeOrigem(soSeparadorNoNome)))

        assertEquals(OrigemCliente.Contatos("Diego", "Di", null), decodeOrigem("contatos\u2063Diego\u2063Di"))
        assertEquals(OrigemCliente.Contatos("Diego", null, null), decodeOrigem("contatos\u2063Diego"))
    }

    @Test
    fun `parser turns invisible bidi u2063 and control sender names into Conversa without overwriting saved label`() = runBlocking {
        val invisiveis = listOf(
            "\u200B",
            "\u202E",
            "\u0007",
            "\u2063",
            "\u007F",
            "\u0007\u200B\u202E\u2063",
            "\u200B".repeat(160) + "Ana",
        )
        for ((idx, nome) in invisiveis.withIndex()) {
            val shortcut = "chat-invis-$idx"
            val batch = requireNotNull(
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person(nome, "peer-$idx"), shortcut)),
            )
            assertEquals("nome '$nome' deve virar Conversa", "Conversa", batch.displayLabel)
            bindings.observe(batch.identityHash, "Ana Silva", 10L)
            bindings.observe(batch.identityHash, batch.displayLabel, 20L + idx)
            val saved = requireNotNull(bindings.get(batch.identityHash))
            assertEquals("Conversa não pode sobrescrever rótulo legível", "Ana Silva", saved.displayLabel)
            assertEquals(20L + idx, saved.lastSeenAt)
        }

        // Nomes válidos com acento, espaço e emoji/ZWJ permanecem intactos.
        for (nomeValido in listOf("André Souza", "Ana \uD83D\uDC69\u200D\uD83D\uDCBB", "Cliente \uD83D\uDE00")) {
            val batch = requireNotNull(
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person(nomeValido, "peer-ok"), "chat-ok")),
            )
            assertEquals(nomeValido, batch.displayLabel)
        }

        // `isInvisibleMark` também ignora U+2063 no corpo, no JID e em marcadores de não-texto.
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("\u2063", person("Ana", "peer-b"))))
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("\u2063", person("Loja", "self"))))
        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person("Ana", "peer-g"), shortcut = "grupo\u2063@g.us")))
        val gif = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("\u2063GIF", person("Ana", "peer-gif"))))
        assertTrue(gif.events.single().media)
        assertTrue(gif.events.single().mediaFromBodyOnly)
    }

    @Test
    fun `parser rejects anonymous sender or keyless self with only invisible bidi u2063 or control name`() {
        val invisiveis = listOf("\u200B", "\u202E", "\u0007", "\u2063")
        val selfSemChave = person("Você")
        for (nome in invisiveis) {
            assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person(nome), user = selfSemChave)))
            assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person("Ana"), user = person(nome))))
        }
        val valido = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification("oi", person("Ana \uD83D\uDE00"), user = selfSemChave))
        assertNotNull(valido)
        assertEquals("Ana \uD83D\uDE00", valido!!.displayLabel)
    }

    @Test
    fun `nomeNoWhatsAppDe skips invisible bidi u2063 control-only and hidden technical labels`() {
        val rafael = ClientEntity("c-rafael", "Rafael", "", source = encodeOrigem(OrigemCliente.Contatos("Rafael Souza")))
        val invalidos = listOf("\u200B", "\u202E", "\u0007", "\u2063", "\u200D", "\u200Bwa:" + "a".repeat(64), "\u0007\u2063wa:" + "b".repeat(64))
        for ((idx, rotulo) in invalidos.withIndex()) {
            val binding = conv("wa:" + idx.toString().padStart(64, '0'), rotulo, rafael.id)
            assertEquals("fallback para contatos em '$rotulo'", "Rafael Souza", nomeNoWhatsAppDe(rafael, listOf(binding)))
        }

        val semPista = ClientEntity("c-sem", "Paulo", "", source = "contatos\u2063\u200B")
        assertNull(nomeNoWhatsAppDe(semPista, listOf(conv("wa:" + "c".repeat(64), "\u0007\u202E\u2063", semPista.id))))

        val ana = ClientEntity("c-ana", "Ana", "", source = null)
        assertEquals("Ana Silva", nomeNoWhatsAppDe(ana, listOf(conv("wa:" + "d".repeat(64), "Ana\tSilva", ana.id))))
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", nomeNoWhatsAppDe(ana, listOf(conv("wa:" + "e".repeat(64), "Ana \uD83D\uDC69\u200D\uD83D\uDCBB", ana.id))))
        assertEquals("AnaSilva", nomeNoWhatsAppDe(ana, listOf(conv("wa:" + "f".repeat(64), "Ana\u0007Silva", ana.id))))
    }

    @Test
    fun `ClienteDetalheSheet nomeRepetido uses contactNameKey120 and handles u2063`() {
        val prefA = "A".repeat(120)
        val cA = ClientEntity("c-a", "Cliente A", "(34) 99111-0001", source = "contatos\u2063$prefA Silva")
        val cB = ClientEntity("c-b", "Cliente B", "(34) 99111-0002", source = "contatos\u2063$prefA Souza")
        assertTrue(requireNotNull(detalheDe("c-a", listOf(cA, cB), emptyList()).bloquearAntes).repetido)

        // Apelido de outro cliente colide nos 120 chars.
        val prefN = "N".repeat(120)
        val cN1 = ClientEntity("c-n1", "Cliente N1", "(34) 99111-0003", source = "contatos\u2063$prefN Nome")
        val cN2 = ClientEntity("c-n2", "Cliente N2", "(34) 99111-0004", source = "contatos\u2063Outro\u2063$prefN Apelido")
        assertTrue(requireNotNull(detalheDe("c-n1", listOf(cN1, cN2), emptyList()).bloquearAntes).repetido)

        // Conversa de terceiro com U+2063 antes de 120 chars colide após limpeza.
        val prefB = "B".repeat(119) + "C"
        val cC = ClientEntity("c-c", "Cliente C", "(34) 99111-0005", source = "contatos\u2063$prefB")
        val outraConv = conv("wa:" + "1".repeat(64), "B".repeat(119) + "\u2063C Extra", clientId = null)
        assertTrue(requireNotNull(detalheDe("c-c", listOf(cC), listOf(outraConv)).bloquearAntes).repetido)

        // Origem legada com nome invisível não libera bloqueio por nome.
        val cInvis = ClientEntity("c-inv", "Cliente Invis", "(34) 99111-0006", source = "contatos\u2063\u200B")
        assertTrue(requireNotNull(detalheDe("c-inv", listOf(cInvis), emptyList()).bloquearAntes).repetido)

        // Controle sem colisão continua liberado.
        val cUnico = ClientEntity("c-u", "Cliente Unico", "(34) 99111-0007", source = "contatos\u2063" + "U".repeat(120))
        assertFalse(requireNotNull(detalheDe("c-u", listOf(cUnico, cA), listOf(outraConv)).bloquearAntes).repetido)
    }

    @Test
    fun `ClientesAcoes marker protection helpers use contactNameKey120 with over-120 and u2063`() = runBlocking {
        // Parte 1: marcadoresComOutroBloqueado (isolado via desbloquearDoDesfazer, onde marcarSolta = false).
        val conv1 = "wa:" + "1".repeat(64)
        val outraBloq = "wa:" + "2".repeat(64)
        val marc1 = preBlockId("k-0591-a")
        dao.saveMessagingBinding(conv(conv1, "A".repeat(119) + "B", blocked = true))
        dao.saveMessagingBinding(conv(outraBloq, "A".repeat(119) + "B Outro", blocked = true))
        dao.saveMessagingBinding(marcador(marc1, "A".repeat(119) + "\u2063B Extra"))

        assertEquals(1, acoes.desbloquearDoDesfazer(listOf(conv1, marc1), now))
        assertFalse(requireNotNull(dao.messagingBinding(conv1)).blocked)
        assertNotNull("homônimo >120 com U+2063 deve proteger o marcador", dao.messagingBinding(marc1))

        // Controle: sem o outro bloqueado, o desfazer remove ambos.
        dao.saveMessagingBinding(conv(outraBloq, "A".repeat(119) + "B Outro", blocked = false))
        dao.saveMessagingBinding(conv(conv1, "A".repeat(119) + "B", blocked = true))
        assertEquals(2, acoes.desbloquearDoDesfazer(listOf(conv1, marc1), now + 10))
        assertNull(dao.messagingBinding(marc1))

        // Parte 2: marcadoresTalvezDeOutraPessoa (sem outro bloqueado fora do pedido, com marcarSolta = true).
        val conv2 = "wa:" + "3".repeat(64)
        val marc2 = preBlockId("k-0591-d")
        dao.saveMessagingBinding(conv(conv2, "D".repeat(119) + "E", blocked = true))
        dao.saveMessagingBinding(marcador(marc2, "D".repeat(119) + "\u2063E Extra"))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(marc2), now))

        assertEquals(1, acoes.desbloquear(listOf(conv2, marc2), now + 20))
        assertFalse(requireNotNull(dao.messagingBinding(conv2)).blocked)
        assertNotNull("sem junto:, marcador >120 com U+2063 fica protegido", dao.messagingBinding(marc2))
        assertTrue(acoes.marcadorQueFicou(listOf(conv2, marc2)))

        // Controle: com junto: da mesma conversa, desbloquear remove ambos.
        dao.saveMessagingBinding(conv(conv2, "D".repeat(119) + "E", blocked = true))
        dao.insertEvent(InboundEventEntity(juntoEventKey(marc2, conv2), now))
        assertEquals(2, acoes.desbloquear(listOf(conv2, marc2), now + 30))
        assertNull(dao.messagingBinding(marc2))
    }

    @Test
    fun `ClientesModelo merges loose marker with blocked conversation at 120 chars with u2063`() {
        val convBloq = conv("wa:" + "4".repeat(64), "A".repeat(119) + "B", blocked = true)
        val marcIgual = marcador(preBlockId("k-0591-m1"), "A".repeat(119) + "\u2063B Extra")
        val marcDiferente = marcador(preBlockId("k-0591-m2"), "A".repeat(118) + "Z")

        val fundido = montarClientes(emptyList(), listOf(convBloq, marcIgual), emptyList(), emptyList(), now, zone, FiltroClientes.BLOQUEADOS)
        assertEquals(1, fundido.bloqueados)
        assertEquals(listOf(convBloq.conversationId, marcIgual.conversationId), fundido.linhas.single().conversationIds)

        val separados = montarClientes(emptyList(), listOf(convBloq, marcDiferente), emptyList(), emptyList(), now, zone, FiltroClientes.BLOQUEADOS)
        assertEquals(2, separados.bloqueados)

        val soU2063 = montarClientes(emptyList(), listOf(conv("wa:" + "5".repeat(64), "\u2063")), emptyList(), emptyList(), now, zone, FiltroClientes.TODOS)
        assertEquals("Contato", soU2063.queEscreveram.single().nome)
    }
}
