package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.ehConversaDaDonaSemCliente
import com.barberflow.app.contatos.ehConversaDevolvidaReconhecivel
import com.barberflow.app.contatos.ehConversaReconhecivel
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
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
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.ReturnToRobotResult
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Regressão 0.5.96: conversa criada pela fala da dona e devolvida ao robô (`clientId = null`, `paused = false`,
 * marca `devolvida:` ativa) precisa sobreviver ao exportar/restaurar sem perder o rótulo nem a marca, enquanto
 * pausas expiradas sem `devolvida:` e linhas inválidas continuam descartadas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestoreDevolvida0596Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun seedBase(db: AppDatabase, paused: Boolean = true) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = paused))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    private fun devolvidaMarkCount(db: AppDatabase): Int =
        db.openHelper.readableDatabase.query(
            SimpleSQLiteQuery("SELECT COUNT(*) FROM inbound_events WHERE eventKey LIKE 'devolvida:%'"),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    private fun bindingJson(
        conversationId: String,
        displayLabel: String,
        clientId: String? = null,
        paused: Int = 0,
        blocked: Int = 0,
        lastSeenAt: Long = t0,
        automationSince: Long = t0,
        lastProcessedAt: Long = 0L,
        invalidStreak: Int = 0,
        pausedAt: Long? = 0L,
    ): JSONObject = JSONObject().apply {
        put("conversationId", conversationId)
        put("displayLabel", displayLabel)
        put("clientId", clientId ?: JSONObject.NULL)
        put("paused", paused)
        put("blocked", blocked)
        put("lastSeenAt", lastSeenAt)
        put("automationSince", automationSince)
        put("lastProcessedAt", lastProcessedAt)
        put("invalidStreak", invalidStreak)
        if (pausedAt != null) {
            put("pausedAt", pausedAt)
        }
    }

    private fun ownerMarkJson(key: String, at: Long): JSONObject = JSONObject()
        .put("key", key)
        .put("at", at)

    private suspend fun ownerOnlyAudioAndSpeech(
        db: AppDatabase,
        chatId: String,
        label: String,
        prefix: String,
        at: Long = t0,
    ) {
        OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { at }).process(
            OperationalBatch(
                chatId,
                OperationalIdentitySource.SHORTCUT,
                label,
                listOf(
                    OperationalEvent("$prefix-audio", "Mensagem de voz", at - 1_000L, own = false, media = true),
                    OperationalEvent("$prefix-own", "Já te respondo", at, own = true, media = false),
                ),
            ),
        )
        assertTrue(ehConversaDaDonaSemCliente(requireNotNull(db.dao().messagingBinding(chatId))))
    }

    @Test(timeout = 30_000)
    fun `restore preserves returned unlinked phone-labeled conversation and avoids blocking homonymous Maria`() = withDatabase { db ->
        val chat = "wa:" + "a".repeat(64)
        val chat2 = "wa:" + "b".repeat(64)
        val tDevolver = t0 + 10_000L
        val exportNow = tDevolver + 5_000L
        val restoreNow = exportNow + 5_000L
        val tTexto = restoreNow + 5_000L
        val tOutra = tTexto + 5_000L

        val previousContactsSource = FonteDeContatos.atual
        try {
            val mariaBloq = ContatoCelular(1L, "k-maria-restore-bloq", "Maria", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
            val mariaConv = ContatoCelular(2L, "k-maria-restore-conv", "Maria", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(listOf(mariaBloq, mariaConv), truncado = false)
            }
            seedBase(db, paused = true)
            db.dao().saveClient(
                ClientEntity("maria-errada", "Maria", "34 99111-1111", source = encodeOrigem(OrigemCliente.Contatos("Maria"))),
            )
            val mOutra = preBlockId(mariaBloq.chave)
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(mOutra, "Maria", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
            )

            ownerOnlyAudioAndSpeech(db, chat, "+55 34 99877-2222", "m0596", at = t0)
            assertEquals(ReturnToRobotResult.RETURNED, ConversationBindings(db).returnToRobot(chat, now = tDevolver))
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, tDevolver)))

            val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
            val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
            restoreTransfer.erase()
            restoreTransfer.restoreJson(backup)

            val restored = requireNotNull(db.dao().messagingBinding(chat))
            assertNull(restored.clientId)
            assertFalse(restored.paused)
            assertFalse(restored.blocked)
            assertEquals(0L, restored.pausedAt)
            assertEquals(0, restored.invalidStreak)
            assertEquals(0L, restored.lastProcessedAt)
            assertEquals("+55 34 99877-2222", restored.displayLabel)
            assertEquals(restoreNow, restored.automationSince)
            assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(chat, tDevolver)))
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, restoreNow)))
            assertEquals(restoreNow, db.dao().inboundEventAt(devolvidaEventKey(chat, restoreNow)))
            assertTrue(ehConversaDevolvidaReconhecivel(restored))
            assertTrue(ehConversaReconhecivel(db, restored))

            val fake = FakeMessagingAdapter()
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { tTexto }).process(
                    OperationalBatch(
                        chat,
                        OperationalIdentitySource.SHORTCUT,
                        "Maria",
                        listOf(OperationalEvent("msg-maria-1", "Oi", tTexto, own = false)),
                    ),
                ),
            )
            val after = requireNotNull(db.dao().messagingBinding(chat))
            assertFalse("marcador de outra Maria não pode bloquear após restore", after.blocked)
            assertFalse(after.paused)
            assertEquals("Maria", after.displayLabel)
            assertNotEquals("maria-errada", after.clientId)
            val created = requireNotNull(db.dao().client(requireNotNull(after.clientId)))
            assertEquals("whatsapp", created.source)
            assertFalse(created.nameConfirmed)
            assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
            assertEquals(2, db.dao().clients().first().size)
            assertEquals(OrigemCliente.Contatos("Maria"), decodeOrigem(db.dao().client("maria-errada")?.source))
            assertEquals(1, fake.sent.size)
            assertNotNull("marcador da outra Maria foi preservado", db.dao().messagingBinding(mOutra))
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, restoreNow)))

            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { tOutra }).process(
                    OperationalBatch(
                        chat2,
                        OperationalIdentitySource.SHORTCUT,
                        "Maria",
                        listOf(OperationalEvent("msg-maria-2", "Oi", tOutra, own = false)),
                    ),
                ),
            )
            val blocked = requireNotNull(db.dao().messagingBinding(chat2))
            assertTrue("a outra Maria nasce bloqueada", blocked.blocked)
            assertTrue(blocked.paused)
            assertNull(blocked.clientId)
            assertFalse(isContactPreBlock(blocked))
            assertNull("marcador consumido pela outra Maria", db.dao().messagingBinding(mOutra))
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `restore preserves returned conversation exported after autoResumeIfExpired`() = withDatabase { db ->
        val chat = "wa:" + "c".repeat(64)
        val afterOneHour = t0 + PAUSE_AUTO_RESUME_MS + 60_000L
        val exportNow = afterOneHour + 5_000L
        val restoreNow = exportNow + 5_000L
        seedBase(db, paused = true)

        ownerOnlyAudioAndSpeech(db, chat, "+55 34 99877-3333", "auto0596", at = t0)
        assertNull(
            OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { afterOneHour }).process(
                OperationalBatch(
                    chat,
                    OperationalIdentitySource.SHORTCUT,
                    "Conversa",
                    listOf(OperationalEvent("aud-1h-0596", "Mensagem de voz", afterOneHour, own = false, media = true)),
                ),
            ),
        )
        val resumed = requireNotNull(db.dao().messagingBinding(chat))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertTrue(resumed.automationSince > 0L)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, resumed.automationSince)))

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        val restored = requireNotNull(db.dao().messagingBinding(chat))
        assertFalse(restored.paused)
        assertEquals(0L, restored.pausedAt)
        assertEquals("+55 34 99877-3333", restored.displayLabel)
        assertEquals(restoreNow, restored.automationSince)
        assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(chat, resumed.automationSince)))
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, restoreNow)))
        assertTrue(ehConversaReconhecivel(db, restored))
    }

    @Test(timeout = 30_000)
    fun `restore keeps returned paused conversation whose pause expired before export as unpaused with devolvida mark`() = withDatabase { db ->
        val chat = "wa:" + "d".repeat(64)
        val tDevolver = t0 + 10_000L
        val tFalaNova = t0 + 20_000L
        val exportNow = tFalaNova + 2 * 3_600_000L
        val restoreNow = exportNow + 60_000L
        seedBase(db, paused = true)

        ownerOnlyAudioAndSpeech(db, chat, "+55 34 99877-4444", "retp0596", at = t0)
        assertEquals(ReturnToRobotResult.RETURNED, ConversationBindings(db).returnToRobot(chat, now = tDevolver))
        OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { tFalaNova }).process(
            OperationalBatch(
                chat,
                OperationalIdentitySource.SHORTCUT,
                "Conversa",
                listOf(OperationalEvent("own-after-ret", "Só um instante", tFalaNova, own = true)),
            ),
        )
        val beforeExport = requireNotNull(db.dao().messagingBinding(chat))
        assertTrue(beforeExport.paused && beforeExport.pausedAt > 0L)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, beforeExport.automationSince)))

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        val restored = requireNotNull(db.dao().messagingBinding(chat))
        assertNull(restored.clientId)
        assertFalse("pausa vencida não ressuscita ao restaurar", restored.paused)
        assertEquals(0L, restored.pausedAt)
        assertEquals("+55 34 99877-4444", restored.displayLabel)
        assertEquals(restoreNow, restored.automationSince)
        assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(chat, beforeExport.automationSince)))
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, restoreNow)))
        assertTrue(ehConversaReconhecivel(db, restored))
    }

    @Test(timeout = 30_000)
    fun `restore discards expired unlinked pause without matching devolvida mark`() = withDatabase { db ->
        val expiredNoGen = "wa:" + "1".repeat(64)
        val expiredWithGenNoMark = "wa:" + "2".repeat(64)
        val expiredWrongGen = "wa:" + "3".repeat(64)
        val exportNow = t0 + 2 * 3_600_000L
        val restoreNow = exportNow + 60_000L
        seedBase(db, paused = true)

        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity(expiredNoGen, "Sem geração", null, paused = true, lastSeenAt = t0, pausedAt = t0))
        dao.saveMessagingBinding(
            MessagingBindingEntity(expiredWithGenNoMark, "Sem marca", null, paused = true, lastSeenAt = t0, automationSince = t0, pausedAt = t0),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(expiredWrongGen, "Geração diferente", null, paused = true, lastSeenAt = t0, automationSince = t0, pausedAt = t0),
        )
        dao.insertEvent(InboundEventEntity(devolvidaEventKey(expiredWrongGen, t0 + 1L), t0 + 1L))

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        assertNull(dao.messagingBinding(expiredNoGen))
        assertNull(dao.messagingBinding(expiredWithGenNoMark))
        assertNull(dao.messagingBinding(expiredWrongGen))
        assertEquals(0, devolvidaMarkCount(db))
    }

    @Test(timeout = 30_000)
    fun `restore discards unpaused unlinked binding with devolvida mark when contract is violated`() = withDatabase { db ->
        val validReturned = "wa:" + "1".repeat(64)
        val blankLabel = "wa:" + "2".repeat(64)
        val whitespaceLabel = "wa:" + "3".repeat(64)
        val zeroGen = "wa:" + "4".repeat(64)
        val processed = "wa:" + "5".repeat(64)
        val anomalousPausedAt = "wa:" + "6".repeat(64)
        val wrongGenMark = "wa:" + "7".repeat(64)
        val missingClientRef = "wa:" + "8".repeat(64)
        val exportNow = t0 + 5_000L
        val restoreNow = exportNow + 5_000L
        seedBase(db, paused = true)

        val root = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson())
        val bindings = JSONArray()
            .put(bindingJson(validReturned, "Conversa", automationSince = t0))
            .put(bindingJson(blankLabel, "", automationSince = t0))
            .put(bindingJson(whitespaceLabel, "   ", automationSince = t0))
            .put(bindingJson(zeroGen, "Maria", automationSince = 0L))
            .put(bindingJson(processed, "Maria", automationSince = t0, lastProcessedAt = t0 + 1L))
            .put(bindingJson(anomalousPausedAt, "Maria", automationSince = t0, pausedAt = t0))
            .put(bindingJson(wrongGenMark, "Maria", automationSince = t0))
            .put(bindingJson(missingClientRef, "Maria", clientId = "cliente-apagado", automationSince = t0))
        root.getJSONObject("tables").put("messaging_bindings", bindings)

        val marks = JSONArray()
            .put(ownerMarkJson(devolvidaEventKey(validReturned, t0), t0))
            .put(ownerMarkJson(devolvidaEventKey(blankLabel, t0), t0))
            .put(ownerMarkJson(devolvidaEventKey(whitespaceLabel, t0), t0))
            .put(ownerMarkJson("devolvida:$zeroGen:0", t0))
            .put(ownerMarkJson(devolvidaEventKey(processed, t0), t0))
            .put(ownerMarkJson(devolvidaEventKey(anomalousPausedAt, t0), t0))
            .put(ownerMarkJson(devolvidaEventKey(wrongGenMark, t0 + 999L), t0))
            .put(ownerMarkJson(devolvidaEventKey(missingClientRef, t0), t0))
        root.put("ownerMarks", marks)

        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(root.toString())

        val dao = db.dao()
        val kept = requireNotNull(dao.messagingBinding(validReturned))
        assertEquals(restoreNow, kept.automationSince)
        assertFalse(kept.paused)
        assertEquals(0L, kept.pausedAt)
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(validReturned, restoreNow)))
        assertNull(dao.messagingBinding(blankLabel))
        assertNull(dao.messagingBinding(whitespaceLabel))
        assertNull(dao.messagingBinding(zeroGen))
        assertNull(dao.messagingBinding(processed))
        assertNull(dao.messagingBinding(anomalousPausedAt))
        assertNull(dao.messagingBinding(wrongGenMark))
        assertNull(dao.messagingBinding(missingClientRef))
        assertEquals(1, devolvidaMarkCount(db))
    }

    @Test(timeout = 30_000)
    fun `restore accepts returned conversation without pausedAt field on v15 and discards forged pre-v11`() = withDatabase { db ->
        val chat = "wa:" + "e".repeat(64)
        val exportNow = t0 + 5_000L
        val restoreNow = exportNow + 5_000L
        seedBase(db, paused = true)

        val base = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson())
        base.getJSONObject("tables").put(
            "messaging_bindings",
            JSONArray().put(bindingJson(chat, "Conversa", automationSince = t0, pausedAt = null)),
        )
        base.put("ownerMarks", JSONArray().put(ownerMarkJson(devolvidaEventKey(chat, t0), t0)))

        val v15 = JSONObject(base.toString()).put("databaseVersion", 15)
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(v15.toString())
        val restored = requireNotNull(db.dao().messagingBinding(chat))
        assertFalse(restored.paused)
        assertEquals(0L, restored.pausedAt)
        assertEquals(restoreNow, restored.automationSince)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chat, restoreNow)))

        val v10 = JSONObject(base.toString()).put("databaseVersion", 10)
        restoreTransfer.erase()
        restoreTransfer.restoreJson(v10.toString())
        assertNull(db.dao().messagingBinding(chat))
        assertEquals(0, devolvidaMarkCount(db))
    }

    @Test(timeout = 30_000)
    fun `restore discards returned unlinked binding when restore clock is zero`() = withDatabase { db ->
        val chat = "wa:" + "f".repeat(64)
        val exportNow = t0 + 5_000L
        seedBase(db, paused = true)

        val root = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson())
        root.getJSONObject("tables").put(
            "messaging_bindings",
            JSONArray().put(bindingJson(chat, "Conversa", automationSince = t0)),
        )
        root.put("ownerMarks", JSONArray().put(ownerMarkJson(devolvidaEventKey(chat, t0), t0)))

        val restoreAtZero = LocalDataTransfer(db, now = { 0L })
        restoreAtZero.erase()
        restoreAtZero.restoreJson(root.toString())

        assertNull(db.dao().messagingBinding(chat))
        assertEquals(0, devolvidaMarkCount(db))
    }

    @Test(timeout = 30_000)
    fun `restoring returned conversation repeatedly keeps single devolvida mark on current generation`() = withDatabase { db ->
        val chat = "wa:" + "9".repeat(64)
        val tDevolver = t0 + 10_000L
        val export1Now = tDevolver + 5_000L
        val restore1Now = export1Now + 5_000L
        val export2Now = restore1Now + 5_000L
        val restore2Now = export2Now + 5_000L
        seedBase(db, paused = true)

        ownerOnlyAudioAndSpeech(db, chat, "+55 34 99877-5555", "idem0596", at = t0)
        assertEquals(ReturnToRobotResult.RETURNED, ConversationBindings(db).returnToRobot(chat, now = tDevolver))

        val backup1 = LocalDataTransfer(db, now = { export1Now }).exportJson()
        val restore1 = LocalDataTransfer(db, now = { restore1Now })
        restore1.restoreJson(backup1)
        restore1.restoreJson(backup1)

        val dao = db.dao()
        assertEquals(1, devolvidaMarkCount(db))
        assertEquals(0, dao.inboundEventCount(devolvidaEventKey(chat, tDevolver)))
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chat, restore1Now)))

        val backup2 = LocalDataTransfer(db, now = { export2Now }).exportJson()
        val restore2 = LocalDataTransfer(db, now = { restore2Now })
        restore2.erase()
        restore2.restoreJson(backup2)

        val restored = requireNotNull(dao.messagingBinding(chat))
        assertEquals(restore2Now, restored.automationSince)
        assertEquals(1, devolvidaMarkCount(db))
        assertEquals(0, dao.inboundEventCount(devolvidaEventKey(chat, restore1Now)))
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chat, restore2Now)))
        assertTrue(ehConversaReconhecivel(db, restored))
    }
}
