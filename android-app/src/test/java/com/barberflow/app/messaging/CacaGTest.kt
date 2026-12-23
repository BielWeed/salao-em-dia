package com.barberflow.app.messaging

import android.content.Context
import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca G (20/12/2026): achados da segunda leitura do Gemini na revisao do Salao 0.5.29, conferidos no Barber Flow.
 * G2 (teto de 25 falas pegava as MAIS ANTIGAS), G3 (ouvinte caido nao gravava a fala da dona de uma notificacao dispensada)
 * e G4 (a fala da dona numa notificacao dispensada nao dava prazo a uma pausa sem prazo). Relogio `t` da base.
 */
class CacaGTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    private fun eventSeen(key: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(key)),
        ).use { it.moveToFirst() }

    /** `n` respostas do robo ja enviadas (linhas SENT na fila) e o eco de cada uma como fala "propria" da notificacao. */
    private suspend fun robotEchoes(n: Int, firstAt: Long, stepMs: Long): List<OperationalEvent> =
        (0 until n).map { i ->
            val body = "Resposta do robô número $i"
            db.dao().enqueue(OutboxEntity("echo-$i", chat, body, "echo-$i", state = "SENT", attempts = 1))
            OperationalEvent("g-echo-$i", body, firstAt + i * stepMs, own = true)
        }

    /** O processador do servico com o ouvinte caido: `authorized()` e falso (ver WhatsAppNotificationService). */
    private fun processorWithListenerDown(snapshotCurrent: suspend () -> Boolean = { true }) =
        OperationalMessageProcessor(db, gated, { false }, now = { t }, settings = settings, snapshotCurrent = snapshotCurrent)

    private suspend fun binding() = requireNotNull(db.dao().messagingBinding(chat))

    private fun labeledBatch(label: String, vararg events: OperationalEvent, chatId: String = chat) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    // ---------- G2: o teto de 25 falas guarda as MAIS RECENTES ----------

    @Test fun `caca G2 - process - more than 25 carried events - the latest owner speech still keeps the robot silent`() = runBlocking {
        t = clock
        val echoes = robotEchoes(30, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2a-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        assertNull(proc().process(batch(event("g2a-m1", "oi", clock - 1_000L)), emptyMap(), echoes + speech))
        assertTrue("o robo nao pode responder por cima da dona: ${fake.sent}", fake.sent.isEmpty())
        assertTrue(binding().paused)
        assertEquals("a pausa conta da ultima fala da dona", speech.timestamp, binding().pausedAt)
    }

    @Test fun `caca G2 - process - more than 25 carried owner speeches - the pause counts from the newest`() = runBlocking {
        t = clock
        val speeches = (0 until 30).map { i ->
            event("g2b-own$i", "Falei de novo $i", own = true, time = clock - 50 * minute + i * minute)
        }
        assertNull(proc().process(batch(event("g2b-m1", "oi", clock - 1_000L)), emptyMap(), speeches))
        assertTrue(fake.sent.isEmpty())
        assertEquals(speeches.last().timestamp, binding().pausedAt)
    }

    @Test fun `caca G2 - dismissed notification - more than 25 carried events - the latest owner speech still pauses the chat`() = runBlocking {
        t = clock
        val echoes = robotEchoes(30, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2c-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        proc().recordOwnerSpeechOfStaleBatch(batch(speech), echoes)
        assertTrue("a fala mais recente da dona tem que pausar a conversa", binding().paused)
        assertEquals(speech.timestamp, binding().pausedAt)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `caca G2 - control - up to 25 carried events behave as before`() = runBlocking {
        t = clock
        val echoes = robotEchoes(24, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2d-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        assertNull(proc().process(batch(event("g2d-m1", "oi", clock - 1_000L)), emptyMap(), echoes + speech))
        assertTrue(fake.sent.isEmpty())
        assertEquals(speech.timestamp, binding().pausedAt)
    }

    // ---------- G3: ouvinte caido nao pode fazer a fala da dona (notificacao dispensada) se perder ----------

    @Test fun `caca G3 - service path - listener down - records the owner speech of a dismissed notification and pauses with a deadline`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3a-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own))
        assertTrue(binding().paused)
        assertEquals("a pausa conta da fala da dona, com prazo", own.timestamp, binding().pausedAt)
        assertTrue(eventSeen("g3a-own"))
        assertTrue("so grava, nunca responde", fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test fun `caca G3 - process path - listener down - dismissed notification records the owner speech and never answers`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3b-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        val client = event("g3b-m1", "oi", clock - 500L)
        assertNull(processorWithListenerDown(snapshotCurrent = { false }).process(batch(own, client)))
        assertTrue(binding().paused)
        assertEquals(own.timestamp, binding().pausedAt)
        assertTrue(eventSeen("g3b-own"))
        assertFalse("a mensagem do cliente nao e gravada nem respondida: volta na releitura", eventSeen("g3b-m1"))
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test fun `caca G3 - listener back - the tray re-read neither answers the client nor pauses twice`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3c-own", "Pode deixar que eu atendo", own = true, time = clock - 2_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own))
        val pausedAt = binding().pausedAt
        assertEquals(own.timestamp, pausedAt)

        // O ouvinte volta e a bandeja traz a mesma fala da dona e uma mensagem nova do cliente.
        settings.setListenerConnected(true)
        t += 3_000L
        assertNull(proc().process(batch(own, event("g3c-m1", "oi", t - 500L))))
        assertTrue("o robo nao responde por cima da dona", fake.sent.isEmpty())
        assertTrue(binding().paused)
        assertEquals("a releitura nao pausa de novo nem mexe na hora", pausedAt, binding().pausedAt)
    }

    @Test fun `caca G3 - listener down - the robot echo is not taken for the owner and the chat is not stuck`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val echo = robotEchoes(1, firstAt = clock - 2_000L, stepMs = 0L).single()
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(echo))
        assertFalse("eco do robo nao e fala da dona", binding().paused)

        settings.setListenerConnected(true)
        t += 3_000L
        assertEquals(SendResult.Sent, proc().process(batch(echo, event("g3d-m1", "oi", t - 500L))))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `caca G3 - listener down - repeating the recording is harmless`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3e-own", "Pode deixar que eu atendo", own = true, time = clock - 2_000L)
        val down = processorWithListenerDown()
        down.recordOwnerSpeechOfStaleBatch(batch(own))
        val first = binding()
        t += 10 * minute
        down.recordOwnerSpeechOfStaleBatch(batch(own))
        assertEquals("o evento ja gravado nao pausa duas vezes", first.pausedAt, binding().pausedAt)
        assertEquals(first.invalidStreak, binding().invalidStreak)
    }

    // Conserto de lote velho sem vínculo INVERTEU este teste: antes não criava vínculo, mas sem gravá-lo no banco
    // um reinício do serviço perdia a fala do dono (só em RAM) e o robô respondia por cima dele na próxima mensagem.
    @Test fun `caca G3 - listener down - chat without a binding creates paused binding and keeps the re-read silent`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val stranger = "wa:" + "c".repeat(64)
        val own = event("g3f-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own, chatId = stranger))
        val created = db.dao().messagingBinding(stranger)
        assertNotNull(created)
        assertTrue(created!!.paused)
        assertFalse(created.blocked)
        assertNull(created.clientId)
        assertEquals(own.timestamp, created.pausedAt)
        assertTrue(eventSeen("g3f-own"))
        assertTrue(fake.sent.isEmpty())

        // Ouvinte volta e a releitura traz a mesma fala + mensagem do cliente: não responde nem pausa de novo.
        settings.setListenerConnected(true)
        t += 3_000L
        assertNull(proc().process(batch(own, event("g3f-m1", "oi", t - 500L), chatId = stranger)))
        assertTrue(fake.sent.isEmpty())
        assertEquals(own.timestamp, db.dao().messagingBinding(stranger)?.pausedAt)
    }

    // ---------- G4: pausa sem prazo ganha a hora da dona tambem pela notificacao dispensada ----------

    @Test fun `caca G4 - dismissed notification - pause without deadline becomes a one hour pause from the owner speech`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val own = event("g4a-own", "Já falo com você", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        assertEquals(own.timestamp, binding().pausedAt)
        assertTrue(binding().paused)
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())

        // 61 min depois da fala a hora acabou e o robo volta; antes disso (59 min) ele segue calado.
        assertFalse(pauseExpired(binding(), own.timestamp + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue(pauseExpired(binding(), own.timestamp + PAUSE_AUTO_RESUME_MS))
    }

    @Test fun `caca G4 - service path - pause without deadline becomes a one hour pause from the owner speech`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val own = event("g4b-own", "Já falo com você", own = true, time = clock - 40 * minute)
        proc().recordOwnerSpeechOfStaleBatch(batch(own))
        assertEquals("a hora conta da fala, nao de quando o robo a viu", own.timestamp, binding().pausedAt)
    }

    @Test fun `caca G4 - unanswered barber request paused by the limit becomes a one hour pause when the owner answers`() = runBlocking {
        t = clock
        val human = ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 10 * minute, "bk-g4")
        db.dao().saveConversation(human)
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedAt = 0L),
        )
        assertTrue(isUnansweredHumanLimitPause(binding(), human))

        val own = event("g4c-own", "Oi, aqui é o barbeiro", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        val after = binding()
        assertTrue(after.paused)
        assertEquals("a dona respondeu: a hora conta da fala dela", own.timestamp, after.pausedAt)
        assertEquals("o pedido deixa de ser 'sem resposta'", 0, after.invalidStreak)
        assertFalse(isUnansweredHumanLimitPause(after, human))
        assertTrue(pauseExpired(after, own.timestamp + PAUSE_AUTO_RESUME_MS, human))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `caca G4 - control - normal path gives the same result for the same two cases`() = runBlocking {
        t = clock
        val human = ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 10 * minute, "bk-g4n")
        db.dao().saveConversation(human)
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedAt = 0L),
        )
        val own = event("g4d-own", "Oi, aqui é o barbeiro", own = true, time = clock - 1_000L)
        assertNull(proc().process(batch(own)))
        assertEquals(own.timestamp, binding().pausedAt)
        assertEquals(0, binding().invalidStreak)
    }

    @Test fun `caca G4 - dismissed notification - a robot echo does not give a deadline to a pause without one`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val echo = robotEchoes(1, firstAt = clock - 1_000L, stepMs = 0L).single()
        assertNull(proc(snapshotCurrent = { false }).process(batch(echo)))
        assertEquals(0L, binding().pausedAt)
    }

    @Test fun `caca G4 - dismissed notification - blocked chat stays blocked without deadline`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, blocked = true, pausedAt = 0L))
        val own = event("g4f-own", "Já falo com você", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        assertEquals(0L, binding().pausedAt)
        assertTrue(binding().blocked)
        assertFalse(eventSeen("g4f-own"))
    }

    @Test fun `caca G4 - dismissed notification - an older speech never moves a later pause backwards`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = clock - 5 * minute))
        val older = event("g4g-own", "Falei antes", own = true, time = clock - 30 * minute)
        assertNull(proc(snapshotCurrent = { false }).process(batch(older)))
        assertEquals(clock - 5 * minute, binding().pausedAt)
        assertNotNull(db.dao().messagingBinding(chat))
    }

    // ---------- Lote velho sem vínculo: fala do dono cria vínculo pausado no banco ----------

    @Test fun `stale batch without binding - owner speech keeps new processor silent for one hour then resumes`() = runBlocking {
        t = clock
        val stranger = "wa:" + "d".repeat(64)
        val longLabel = "Cliente Novo " + "X".repeat(140)
        val own = event("sb1-own", "Oi, já falo com você", own = true, time = clock - 2_000L)

        proc().recordOwnerSpeechOfStaleBatch(labeledBatch(longLabel, own, chatId = stranger))

        val created = db.dao().messagingBinding(stranger)
        assertNotNull("fala humana do dono em lote velho sem vínculo precisa criar vínculo pausado", created)
        assertTrue(created!!.paused)
        assertFalse(created.blocked)
        assertNull(created.clientId)
        assertEquals(own.timestamp, created.pausedAt)
        assertEquals(0L, created.automationSince)
        assertEquals(0L, created.lastProcessedAt)
        assertEquals(longLabel.take(120), created.displayLabel)
        assertEquals("vínculo pausado não conta no limite de 100 desconhecidos", 0, db.dao().unknownBindingCount())
        assertTrue(fake.sent.isEmpty())

        // Novo processador (sem memória do serviço) recebe mensagem só do cliente antes de 1 hora: não responde.
        t = own.timestamp + PAUSE_AUTO_RESUME_MS - 10_000L
        assertNull(proc().process(labeledBatch(longLabel, event("sb1-c1", "Tem horário hoje?", time = t), chatId = stranger)))
        assertTrue("o robô não pode responder por cima do dono após reinício", fake.sent.isEmpty())
        assertTrue(db.dao().messagingBinding(stranger)!!.paused)
        assertEquals(own.timestamp, db.dao().messagingBinding(stranger)!!.pausedAt)

        // Passou 1 hora da fala do dono: novo processador volta a responder normalmente.
        t = own.timestamp + PAUSE_AUTO_RESUME_MS + 1_000L
        assertEquals(
            SendResult.Sent,
            proc().process(labeledBatch(longLabel, event("sb1-c2", "Oi, quero agendar", time = t), chatId = stranger)),
        )
        assertEquals(1, fake.sent.size)
        assertEquals(stranger, fake.sent.single().first)
        assertFalse(db.dao().messagingBinding(stranger)!!.paused)
    }

    @Test fun `stale process paths without binding - snapshotCurrent false and StaleBatchException both create paused binding`() = runBlocking {
        t = clock
        val strangerA = "wa:" + "e".repeat(64)
        val ownA = event("sb2a-own", "Já te respondo", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(labeledBatch("Mateus Vieira", ownA, chatId = strangerA)))
        val createdA = db.dao().messagingBinding(strangerA)
        assertNotNull(createdA)
        assertTrue(createdA!!.paused)
        assertEquals(ownA.timestamp, createdA.pausedAt)
        assertEquals("Mateus Vieira", createdA.displayLabel)

        // Só fala do dono (sem mensagem do cliente): observe não cria vínculo antes da transação,
        // e a 2ª checagem de snapshotCurrent derruba a transação por StaleBatchException.
        val strangerB = "wa:" + "f".repeat(64)
        val ownB = event("sb2b-own", "Falo já", own = true, time = clock - 1_000L)
        var checks = 0
        val dropsInsideTransaction: suspend () -> Boolean = { ++checks == 1 }
        assertNull(proc(snapshotCurrent = dropsInsideTransaction).process(labeledBatch("Renato Souza", ownB, chatId = strangerB)))
        assertTrue(checks >= 2)
        val createdB = db.dao().messagingBinding(strangerB)
        assertNotNull(createdB)
        assertTrue(createdB!!.paused)
        assertEquals(ownB.timestamp, createdB.pausedAt)
        assertEquals("Renato Souza", createdB.displayLabel)
        assertTrue(fake.sent.isEmpty())

        t = clock + 5 * minute
        assertNull(proc().process(labeledBatch("Renato Souza", event("sb2b-c1", "oi", time = t), chatId = strangerB)))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `stale batch paused binding without client - observe still applies contact pre-block, links contact and updates label`() = runBlocking {
        // 1. Pessoa pré-bloqueada pelos contatos antes de escrever: vínculo pausado não solta o bloqueio.
        t = clock
        val markerId = preBlockId("lookup-fornecedor-gelo")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(markerId, "Fornecedor Gelo", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        val blockedChat = "wa:" + "1".repeat(64)
        val ownBlocked = event("sb3a-own", "Não preciso", own = true, time = clock - 1_000L)
        proc().recordOwnerSpeechOfStaleBatch(labeledBatch("Fornecedor Gelo", ownBlocked, chatId = blockedChat))
        val createdBlocked = db.dao().messagingBinding(blockedChat)
        assertNotNull(createdBlocked)
        assertTrue(createdBlocked!!.paused)
        assertFalse(createdBlocked.blocked)
        assertNotNull("o marcador de bloqueio segue intacto até o observe", db.dao().messagingBinding(markerId))

        // Mesmo depois de 1 hora (quando a pausa da fala venceria), o pré-bloqueio trava a conversa para sempre.
        t = clock + 2 * PAUSE_AUTO_RESUME_MS
        assertNull(proc().process(labeledBatch("Fornecedor Gelo", event("sb3a-c1", "Bom dia", time = t), chatId = blockedChat)))
        val afterPreBlock = db.dao().messagingBinding(blockedChat)!!
        assertTrue(afterPreBlock.blocked)
        assertTrue(afterPreBlock.paused)
        assertEquals(0L, afterPreBlock.pausedAt)
        assertTrue(afterPreBlock.lastSeenAt > 0L)
        assertNull(db.dao().messagingBinding(markerId))
        assertTrue(fake.sent.isEmpty())

        // 2. Contato importado com agenda confirmando: observe liga ao cliente, troca o rótulo e preserva a pausa.
        t = clock
        val previousFonte = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                    listOf(ContatoCelular(77L, "k77", "Diego Prado", listOf(NumeroContato("(34) 99123-4567", null, 2, null)))),
                    truncado = false,
                )
            }
            db.dao().saveClient(
                ClientEntity("c-diego", "Diego Prado", "34 99123-4567", source = encodeOrigem(OrigemCliente.Contatos("Diego Prado"))),
            )
            val linkedChat = "wa:" + "2".repeat(64)
            val ownLinked = event("sb3b-own", "Te mando já", own = true, time = clock - 1_000L)
            proc().recordOwnerSpeechOfStaleBatch(labeledBatch("Conversa", ownLinked, chatId = linkedChat))
            assertEquals("Conversa", db.dao().messagingBinding(linkedChat)?.displayLabel)

            t = clock + 10 * minute
            assertNull(proc().process(labeledBatch("Diego Prado", event("sb3b-c1", "Beleza", time = t), chatId = linkedChat)))
            val linked = db.dao().messagingBinding(linkedChat)!!
            assertEquals("c-diego", linked.clientId)
            assertEquals("Diego Prado", linked.displayLabel)
            assertTrue(linked.paused)
            assertEquals(ownLinked.timestamp, linked.pausedAt)
            assertTrue(fake.sent.isEmpty())
        } finally {
            FonteDeContatos.atual = previousFonte
        }

        // 3. Desconhecido sem contato: observe atualiza o nome genérico "Conversa" mantendo a pausa.
        t = clock
        val renamedChat = "wa:" + "3".repeat(64)
        val ownRenamed = event("sb3c-own", "Oi, já falo", own = true, time = clock - 1_000L)
        proc().recordOwnerSpeechOfStaleBatch(labeledBatch("Conversa", ownRenamed, chatId = renamedChat))
        assertEquals("Conversa", db.dao().messagingBinding(renamedChat)?.displayLabel)
        bindings.observe(renamedChat, "Lucas Nogueira", clock + 5 * minute)
        val renamed = db.dao().messagingBinding(renamedChat)!!
        assertEquals("Lucas Nogueira", renamed.displayLabel)
        assertTrue(renamed.paused)
        assertEquals(ownRenamed.timestamp, renamed.pausedAt)
    }

    @Test fun `stale batch without binding - filters still block echo, old speech, erase cutoff and returned chat`() = runBlocking {
        t = clock
        // Controle positivo: fala humana válida sem vínculo cria vínculo pausado (falha no código antigo).
        val validChat = "wa:" + "4".repeat(64)
        val validOwn = event("sb4-ok", "Já te respondo", own = true, time = clock - 1_000L)
        proc().recordOwnerSpeechOfStaleBatch(labeledBatch("Fábio Moura", validOwn, chatId = validChat))
        assertEquals(validOwn.timestamp, db.dao().messagingBinding(validChat)?.pausedAt)

        // Eco de resposta do próprio robô nunca cria vínculo pausado.
        val echoChat = "wa:" + "5".repeat(64)
        db.dao().enqueue(OutboxEntity("sb4-echo-out", echoChat, "Olá! Escolha o serviço.", "sb4-echo-out", state = "SENT", attempts = 1))
        proc().recordOwnerSpeechOfStaleBatch(
            labeledBatch("Eco", event("sb4-echo", "Olá! Escolha o serviço.", own = true, time = clock - 1_000L), chatId = echoChat),
        )
        assertNull("eco do robô não pode criar vínculo pausado", db.dao().messagingBinding(echoChat))

        // Fala com mais de 1 hora não cria vínculo.
        val oldChat = "wa:" + "6".repeat(64)
        proc().recordOwnerSpeechOfStaleBatch(
            labeledBatch("Antiga", event("sb4-old", "Falei antes", own = true, time = clock - PAUSE_AUTO_RESUME_MS - 1_000L), chatId = oldChat),
        )
        assertNull(db.dao().messagingBinding(oldChat))

        // Limpeza/restauração recente (activeOwnSpeechCutoff): fala anterior ao corte não cria vínculo; posterior cria.
        val erasedChat = "wa:" + "7".repeat(64)
        try {
            val cutoff = clock - 30_000L
            RobotWatchState(context, now = { t }).recordOwnSpeechCutoff(cutoff)
            proc().recordOwnerSpeechOfStaleBatch(
                labeledBatch("Apagada", event("sb4-before-cut", "Fala antes de apagar", own = true, time = cutoff - 1_000L), chatId = erasedChat),
            )
            assertNull("fala anterior ao corte de limpeza não pode criar vínculo", db.dao().messagingBinding(erasedChat))
            assertFalse(eventSeen("sb4-before-cut"))

            proc().recordOwnerSpeechOfStaleBatch(
                labeledBatch("Apagada", event("sb4-after-cut", "Fala depois", own = true, time = cutoff + 5_000L), chatId = erasedChat),
            )
            assertEquals(cutoff + 5_000L, db.dao().messagingBinding(erasedChat)?.pausedAt)
        } finally {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        }

        // Conversa devolvida ao robô há pouco: fala antiga anterior à devolução não pode pausar de novo.
        val returnedAt = clock + 5 * minute
        t = returnedAt
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(validChat, now = returnedAt))
        assertFalse(db.dao().messagingBinding(validChat)!!.paused)
        proc().recordOwnerSpeechOfStaleBatch(
            labeledBatch("Fábio Moura", event("sb4-stale-old", "Fala antiga", own = true, time = returnedAt - 10_000L), chatId = validChat),
        )
        assertFalse("fala anterior à devolução não pode pausar de novo", db.dao().messagingBinding(validChat)!!.paused)
        assertFalse(eventSeen("sb4-stale-old"))
    }
}
