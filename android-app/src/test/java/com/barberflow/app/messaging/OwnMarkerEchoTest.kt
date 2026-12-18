package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
 * Defeito achado em producao num app irmao: quando o texto do ROBO comeca com um marcador do WhatsApp (📷 🎥 📍 ...), o eco
 * do proprio envio ("Você") chegava ao analisador como "midia", e o processador pausava a conversa SEM comparar o texto ->
 * o robo se calava com "Você assumiu". Hoje nenhum texto padrao comeca com marcador, mas o dono pode editar os textos.
 *
 * Aqui o caminho e o REAL: notificacao de plataforma (`Notification.MessagingStyle`, remetente "Você" sem chave, como o
 * WhatsApp Business entrega) -> `OperationalNotificationParser` -> `OperationalMessageProcessor`. A regra que se prova:
 * - anexo REAL do dono (a notificacao traz dado/mime) sempre pausa;
 * - marcador so no TEXTO pausa apenas se o texto NAO for um eco do que o robo enviou.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OwnMarkerEchoTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()
    private var rowCounter = 0

    /** O WhatsApp Business entrega o proprio dono so com o nome ("Você"), sem chave nem uri. */
    private val you: Person = Person.Builder().setName("Você").build()
    private val client: Person = Person.Builder().setName("Cliente").setKey("peer").build()

    // Um por marcador do analisador (11 prefixos) + a mesma 📍 com seletor de variacao (FE0F), que o eco normaliza.
    private val markerTexts = listOf(
        "📷 Foto da fachada: Rua das Flores, 123",
        "🎥 Video do salao: Rua das Flores, 123",
        "📹 Video do corte: Rua das Flores, 123",
        "🎞 GIF de boas-vindas",
        "🎤 Audio do barbeiro: Rua das Flores, 123",
        "🎵 Musica ambiente: Rua das Flores, 123",
        "💟 Figurinha da casa",
        "📄 Tabela de precos: Corte 40, Barba 25",
        "📍 Endereco: Rua das Flores, 123",
        "👤 Contato do barbeiro: (11) 90000-0000",
        "🚫 Nao atendemos as segundas",
        "📍️ Endereco com variacao: Rua das Flores, 123",
    )

    private fun styled(shortcut: String, vararg messages: Notification.MessagingStyle.Message): Notification {
        val style = Notification.MessagingStyle(you).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut).setStyle(style).build()
    }

    private fun parse(notification: Notification): OperationalBatch =
        requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7, notification)) { "notificacao nao reconhecida" }

    private fun clientSays(text: String, at: Long) = Notification.MessagingStyle.Message(text, at, client)
    private fun youSay(text: String, at: Long) = Notification.MessagingStyle.Message(text, at, you)

    /** Anexo de verdade: a notificacao carrega mime + uri, que o texto sozinho nunca fabrica. */
    private fun youSendFile(caption: String, at: Long) =
        Notification.MessagingStyle.Message(caption, at, you).setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/$at"))

    private fun processor(enabled: suspend () -> Boolean = { true }) = OperationalMessageProcessor(db, fake, enabled, now = { clock })

    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    /** A conversa nasce da identidade que o PROPRIO analisador calcula a partir do atalho da notificacao. */
    private suspend fun startChat(shortcut: String): String {
        val id = parse(styled(shortcut, clientSays("oi", clock - 60_000L))).identityHash
        bindings.observe(id, "Cliente", clock - 60_000L)
        // Um cliente por conversa: o mesmo cliente ligado a duas conversas pausa as duas por seguranca.
        db.dao().saveClient(ClientEntity("client-$shortcut", "Cliente", ""))
        assertTrue(bindings.link(id, "client-$shortcut"))
        assertTrue(bindings.resume(id, 0))
        return id
    }

    /** O robo ja falou: o texto sai pelo despachante real e a linha vira SENT, como no aparelho. */
    private suspend fun robotSaid(conversationId: String, text: String) {
        val id = "reply:marker-${rowCounter++}"
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity(id, conversationId, text, id)))
        assertEquals(
            SendResult.Sent,
            OutboxDispatcher(db, fake, pauseGate = { false }, now = { clock }).dispatch(id),
        )
        assertEquals("SENT", db.dao().outboxMessage(id)?.state)
    }

    @Before fun setup() = runBlocking {
        context.deleteDatabase("own-marker-echo-test.db")
        db = Room.databaseBuilder(context, AppDatabase::class.java, "own-marker-echo-test.db").build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase("own-marker-echo-test.db")
    }

    @Test fun `echo of a robot reply that starts with a marker, delivered as a real platform notification, does not silence the robot`() = runBlocking {
        val chat = startChat("eco-ponta-a-ponta")
        // 1) O cliente chama e o robo responde pelo caminho normal.
        assertEquals(SendResult.Sent, processor().process(parse(styled("eco-ponta-a-ponta", clientSays("oi", clock - 4_000L)))))
        // 2) O robo manda um texto (editado pelo dono) que COMECA com 📍.
        val robotText = "📍 Endereco: Rua das Flores, 123\nSeg a sab, das 9h as 18h"
        robotSaid(chat, robotText)
        val repliesBefore = fake.sent.size
        // 3) O WhatsApp devolve o eco como fala de "Você", e o cliente segue a conversa.
        val notification = styled(
            "eco-ponta-a-ponta",
            clientSays("oi", clock - 4_000L),
            youSay(robotText, clock - 2_000L),
            clientSays("1", clock - 1_000L),
        )
        val batch = parse(notification)
        val echo = batch.events.single { it.own }
        assertTrue("o eco comeca com marcador: o analisador o rotula como midia", echo.media)

        val result = processor().process(batch)

        assertEquals("o robo segue respondendo ao cliente", SendResult.Sent, result)
        assertFalse("eco do proprio envio nao e o dono assumindo", bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent(echo.eventKey))
        assertEquals("uma resposta nova ao \"1\"", repliesBefore + 1, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
    }

    @Test fun `each marker as robot text echoed does not pause, while the same marker typed by the owner does`() = runBlocking {
        markerTexts.forEachIndexed { index, text ->
            // (a) eco do robo: o texto esta na fila como enviado.
            val echoShortcut = "eco-$index"
            val echoChat = startChat(echoShortcut)
            robotSaid(echoChat, text)
            val echoBatch = parse(styled(echoShortcut, clientSays("oi", clock - 3_000L), youSay(text, clock - 2_000L), clientSays("1", clock - 1_000L)))
            assertTrue("[$index] precisa ser lido como marcador: $text", echoBatch.events.single { it.own }.media)
            assertEquals("[$index] eco nao pausa: $text", SendResult.Sent, processor().process(echoBatch))
            assertFalse("[$index] eco nao pode pausar: $text", bindings.get(echoChat)!!.paused)

            // (b) o dono DIGITOU o mesmo marcador (nada na fila bate): e fala humana e pausa.
            val ownShortcut = "dono-$index"
            val ownChat = startChat(ownShortcut)
            val ownBatch = parse(styled(ownShortcut, clientSays("oi", clock - 3_000L), youSay(text, clock - 2_000L), clientSays("1", clock - 1_000L)))
            assertNull("[$index] o dono falou: o robo nao responde: $text", processor().process(ownBatch))
            assertTrue("[$index] o dono digitou o marcador: tem de pausar: $text", bindings.get(ownChat)!!.paused)
        }
    }

    @Test fun `a real attachment from the owner always pauses, even when its caption equals a robot text`() = runBlocking {
        markerTexts.forEachIndexed { index, text ->
            val shortcut = "anexo-$index"
            val chat = startChat(shortcut)
            robotSaid(chat, text) // o robo ja disse exatamente esta legenda
            val batch = parse(styled(shortcut, clientSays("oi", clock - 3_000L), youSendFile(text, clock - 2_000L), clientSays("1", clock - 1_000L)))
            assertTrue("[$index] anexo real e midia", batch.events.single { it.own }.media)
            assertNull("[$index] anexo real do dono: o robo nao responde: $text", processor().process(batch))
            assertTrue("[$index] anexo real do dono sempre pausa: $text", bindings.get(chat)!!.paused)
        }
    }

    @Test fun `an owner attachment with no text at all pauses`() = runBlocking {
        val chat = startChat("anexo-sem-texto")
        val batch = parse(styled("anexo-sem-texto", clientSays("oi", clock - 3_000L), youSendFile("", clock - 2_000L), clientSays("1", clock - 1_000L)))
        assertNull(processor().process(batch))
        assertTrue(bindings.get(chat)!!.paused)
    }

    @Test fun `with the robot off, a marker echo does not pause but the owner typing it does`() = runBlocking {
        // Caminho do vinculo/robo desligado: e o OUTRO ponto que decide "o dono falou".
        markerTexts.forEachIndexed { index, text ->
            val echoShortcut = "off-eco-$index"
            val echoChat = startChat(echoShortcut)
            robotSaid(echoChat, text)
            val echo = parse(styled(echoShortcut, clientSays("oi", clock - 3_000L), youSay(text, clock - 2_000L)))
            processor { false }.process(echo)
            assertFalse("[$index] eco com robo desligado nao pausa: $text", bindings.get(echoChat)!!.paused)
            assertTrue(hasInboundEvent(echo.events.single { it.own }.eventKey))

            val ownShortcut = "off-dono-$index"
            val ownChat = startChat(ownShortcut)
            processor { false }.process(parse(styled(ownShortcut, clientSays("oi", clock - 3_000L), youSay(text, clock - 2_000L))))
            assertTrue("[$index] dono digitando com robo desligado pausa: $text", bindings.get(ownChat)!!.paused)
        }
    }

    @Test fun `owner marker text with only a pending or cancelled-without-send row in the outbox is not an echo`() = runBlocking {
        val chat = startChat("nao-eco")
        val text = markerTexts[8]
        assertNotNull(db.dao().enqueue(OutboxEntity("never-sent", chat, text, "never-sent", state = "PENDING")))
        val batch = parse(styled("nao-eco", clientSays("oi", clock - 3_000L), youSay(text, clock - 2_000L)))
        assertNull(processor().process(batch))
        assertTrue("fila PENDENTE nao e eco: quem escreveu foi o dono", bindings.get(chat)!!.paused)
    }

    @Test fun `owner message over 4096 chars pauses the robot instead of being skipped`() = runBlocking {
        val chat = startChat("eco-5000")
        assertEquals(SendResult.Sent, processor().process(parse(styled("eco-5000", clientSays("oi", clock - 4_000L)))))
        val repliesBefore = fake.sent.size

        // Nenhum envio do robô passa de 4000: uma fala própria de 5000 caracteres só pode ser o dono escrevendo.
        val notification = styled(
            "eco-5000",
            youSay("R".repeat(5000), clock - 2_000L),
            clientSays("1", clock - 1_000L),
        )
        val batch = parse(notification)
        assertEquals(listOf(true, false), batch.events.map { it.own })
        assertTrue("a fala do dono segue cortada", batch.events.first().body.length <= 4096)

        processor().process(batch)
        assertTrue("o dono falou: o robô se cala", bindings.get(chat)!!.paused)
        assertEquals("o robô não responde por cima do dono", repliesBefore, fake.sent.size)
    }

    @Test fun `truncated oversized outbox reply is recognized as robot echo when echoed back`() = runBlocking {
        val chat = startChat("eco-truncado")
        assertEquals(SendResult.Sent, processor().process(parse(styled("eco-truncado", clientSays("oi", clock - 4_000L)))))
        robotSaid(chat, "M".repeat(4500))
        val sentTruncated = fake.sent.last().second
        assertEquals(MAX_OUTBOUND_BODY_LENGTH, sentTruncated.length)
        assertTrue(sentTruncated.endsWith("…"))

        val batch = parse(
            styled(
                "eco-truncado",
                youSay(sentTruncated, clock - 2_000L),
                clientSays("1", clock - 1_000L),
            ),
        )
        assertEquals(SendResult.Sent, processor().process(batch))
        assertFalse("eco do texto truncado é reconhecido e não pausa a conversa", bindings.get(chat)!!.paused)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
    }
}
