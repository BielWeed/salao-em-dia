package com.barberflow.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.estadoDaConversa
import com.barberflow.app.clientesconversas.seloComVoce
import com.barberflow.app.conversas.waitingForBarber
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosEscolhas
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosImportacao
import com.barberflow.app.contatos.EscolhaContato
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.ResultadoGravacao
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.ehConversaDaDonaSemCliente
import com.barberflow.app.contatos.ehConversaReconhecivel
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.gravarEscolhaDoDono
import com.barberflow.app.contatos.gravarMarcaComHora
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.juntoEventKey
import com.barberflow.app.contatos.marcadoEventKey
import com.barberflow.app.contatos.outraEventKey
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.reconhecerContatos
import com.barberflow.app.contatos.separadaEventKey
import com.barberflow.app.contatos.soltaEventKey
import com.barberflow.app.contatos.variosEventKey
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.*
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.OwnerNotice
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.ReturnToRobotResult
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import com.barberflow.app.ui.feedbackErrorMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalDataTransferTest {
    @Test fun `export includes exact money and client data and schema version`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
            val json = JSONObject(LocalDataTransfer(db).exportJson())
            assertEquals("Salão em Dia", json.getString("application"))
            assertEquals(db.openHelper.readableDatabase.version, json.getInt("databaseVersion"))
            assertEquals(1990L, json.getJSONObject("tables").getJSONArray("services").getJSONObject(0).getLong("priceCents"))
            assertEquals("Pessoa fictícia", json.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).getString("name"))
            assertFalse(json.getJSONObject("tables").has("room_master_table"))
        } finally { db.close() }
    }

    @Test fun `erase removes local business data`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", ""))
            LocalDataTransfer(db).erase()
            assertNull(db.dao().client("client"))
        } finally { db.close() }
    }

    @Test fun `restore roundtrip preserves historical bookings and is repeatable`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val backup = transfer.exportJson()
        transfer.erase()
        repeat(2) { transfer.restoreJson(backup) }
        assertEquals(ServiceEntity("cut", "Corte", 30, 1990, false), db.dao().service("cut"))
        assertEquals(ClientEntity("client", "Pessoa fictícia", "+5511999999999"), db.dao().client("client"))
        assertEquals(ProfessionalEntity("barber", "Barbeiro", false), db.dao().professional("barber"))
        assertEquals(AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"), db.dao().appointment("booking"))
        assertEquals(1, db.dao().appointments().first().size)
        assertEquals(WorkingHoursEntity("hours", "barber", 1, 540, 1080), db.dao().workingHours().first().single())
        assertEquals(TimeBlockEntity("block", "barber", 5000, 8000, "Folga"), db.dao().timeBlocks().first().single())
    }

    @Test fun `restore accepts exported schema versions two three and four`() = withDatabase { db ->
        seedBackup(db)
        val backup = JSONObject(LocalDataTransfer(db).exportJson())
        for (version in 2..4) {
            backup.put("databaseVersion", version)
            if (version == 2) backup.getJSONObject("tables").remove("conversation_sessions")
            LocalDataTransfer(db).restoreJson(backup.toString())
            assertNotNull(db.dao().appointment("booking"))
        }
    }

    @Test fun `restore resets operational state and forces automation paused`() = withDatabase { db ->
        seedBackup(db)
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "UTC"))
        dao.enqueue(OutboxEntity("reply", "chat", "Conteúdo fictício", "key"))
        dao.saveConversation(ConversationSessionEntity("chat", "client", "CONFIRM", "cut", "barber", null, null, false, 1, "key"))
        dao.insertEvent(InboundEventEntity("event", 1))
        dao.recordOperation(BookingOperationEntity("operation", "booking", 1000, 2701000))
        val backup = LocalDataTransfer(db).exportJson()
        LocalDataTransfer(db).restoreJson(backup)
        assertEquals(BotSettingsEntity(paused = true, timezone = "UTC"), dao.settingsValue())
        assertTrue(dao.outboxMessages().isEmpty())
        assertNull(dao.conversation("chat"))
        assertNull(dao.bookingOperation("operation"))
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM inbound_events").use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
    }

    @Test fun `invalid JSON cannot erase existing data`() = withDatabase { db ->
        seedBackup(db)
        for (json in listOf("", "{", "[]", "{}", "null")) assertRejectedPreservingData(db, json)
        assertRejectedPreservingData(db, LocalDataTransfer(db).exportJson() + "garbage")
    }

    @Test fun `overlap and missing references are rejected before modifying database`() = withDatabase { db ->
        seedBackup(db)
        val original = LocalDataTransfer(db).exportJson()
        val overlap = JSONObject(original)
        val bookings = overlap.getJSONObject("tables").getJSONArray("appointments")
        bookings.put(JSONObject(bookings.getJSONObject(0).toString()).put("id", "second").put("startsAtEpochMs", 2000))
        assertRejectedPreservingData(db, overlap.toString())
        for (field in listOf("clientId", "professionalId", "serviceId")) {
            val missing = JSONObject(original)
            missing.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).put(field, "missing")
            assertRejectedPreservingData(db, missing.toString())
        }
    }

    @Test fun `adjacent and cancelled appointments may share an interval boundary`() = withDatabase { db ->
        seedBackup(db)
        val json = JSONObject(LocalDataTransfer(db).exportJson())
        val bookings = json.getJSONObject("tables").getJSONArray("appointments")
        bookings.put(JSONObject(bookings.getJSONObject(0).toString()).put("id", "adjacent").put("startsAtEpochMs", 2701000).put("endsAtEpochMs", 4501000))
        bookings.put(JSONObject(bookings.getJSONObject(0).toString()).put("id", "cancelled").put("status", "CANCELLED"))
        LocalDataTransfer(db).restoreJson(json.toString())
        assertEquals(3, db.dao().appointments().first().size)
    }

    @Test fun `duplicate ids wrong types invalid values and timezone are rejected`() = withDatabase { db ->
        seedBackup(db)
        val original = LocalDataTransfer(db).exportJson()
        val duplicate = JSONObject(original)
        val services = duplicate.getJSONObject("tables").getJSONArray("services")
        services.put(JSONObject(services.getJSONObject(0).toString()))
        assertRejectedPreservingData(db, duplicate.toString())
        val mutations = listOf<Triple<String, String, Any>>(
            Triple("services", "id", ""), Triple("services", "name", JSONObject.NULL),
            Triple("services", "durationMinutes", 0), Triple("services", "durationMinutes", 2147483648L),
            Triple("services", "priceCents", -1), Triple("services", "priceCents", "1990"),
            Triple("services", "priceCents", 19.9), Triple("professionals", "active", 2),
            Triple("clients", "phone", 123), Triple("working_hours", "dayOfWeek", 8),
            Triple("working_hours", "startMinute", 1080), Triple("time_blocks", "endsAtEpochMs", 5000),
            Triple("appointments", "endsAtEpochMs", 1000), Triple("appointments", "status", "UNKNOWN"),
            Triple("bot_settings", "timezone", "Not/AZone"), Triple("bot_settings", "singleton", 2)
        )
        for ((table, field, value) in mutations) {
            val changed = JSONObject(original)
            changed.getJSONObject("tables").getJSONArray(table).getJSONObject(0).put(field, value)
            assertRejectedPreservingData(db, changed.toString())
        }
    }

    @Test fun `size row limits unsupported schema and unknown tables reject safely`() = withDatabase { db ->
        seedBackup(db)
        val original = LocalDataTransfer(db).exportJson()
        val oversized = JSONObject(original)
        oversized.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("phone", "á".repeat(13 * 1024 * 1024))
        assertRejectedPreservingData(db, oversized.toString())
        val manyRestorable = buildBackupWithManyClients(original, LocalDataTransfer.MAX_RESTORE_RECORDS + 1)
        assertRejectedPreservingData(db, manyRestorable)
        assertRejectedPreservingData(db, JSONObject(original).put("databaseVersion", 99).toString())
        val unknown = JSONObject(original)
        unknown.getJSONObject("tables").put("clients; DROP TABLE services", JSONArray())
        assertRejectedPreservingData(db, unknown.toString())
    }

    @Test fun `insertion failure rolls back deletion and all partial inserts`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().enqueue(OutboxEntity("old", "chat", "Preservar", "old-key"))
        val backup = JSONObject(LocalDataTransfer(db).exportJson())
        backup.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("name", "Rejected fixture")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_restore BEFORE INSERT ON clients WHEN NEW.name='Rejected fixture' BEGIN SELECT RAISE(ABORT, 'restore fixture failure'); END")
        val failure = runCatching { LocalDataTransfer(db).restoreJson(backup.toString()) }.exceptionOrNull()
        assertTrue("The deliberate insertion failure must surface", failure is SQLiteConstraintException)
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
        assertNotNull(db.dao().appointment("booking"))
        assertEquals(false, db.dao().settingsValue()?.paused)
        assertEquals("old", db.dao().outboxMessages().single().id)
    }

    @Test fun `restoring an empty catalog clears old data but remains paused`() = withDatabase { db ->
        val empty = LocalDataTransfer(db).exportJson()
        seedBackup(db)
        LocalDataTransfer(db).restoreJson(empty)
        assertTrue(db.dao().services().first().isEmpty())
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(BotSettingsEntity(paused = true), db.dao().settingsValue())
    }

    @Test fun `export report identifies a small restorable backup`() = withDatabase { db ->
        seedBackup(db)
        val report = LocalDataTransfer(db).exportReport()
        assertTrue(report.supportsRestore)
        LocalDataTransfer(db).restoreJson(report.json)
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
        assertNotNull(db.dao().appointment("booking"))
    }

    @Test(timeout = 60_000)
    fun `export remains complete above restore record limit and ignores discarded tables`() = withDatabase { db ->
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            writable.compileStatement(
                "INSERT INTO clients (id, name, phone, source, nameConfirmed) VALUES (?, ?, ?, NULL, 1)",
            ).use { stmt ->
                for (i in 0 until LocalDataTransfer.MAX_RESTORE_RECORDS) {
                    stmt.bindString(1, "c$i")
                    stmt.bindString(2, "C")
                    stmt.bindString(3, "")
                    stmt.executeInsert()
                }
            }
            writable.compileStatement(
                "INSERT INTO outbox (id, conversationId, body, deduplicationKey, state, attempts, nextAttemptAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
            ).use { stmt ->
                for (i in 0 until 100) {
                    stmt.bindString(1, "o$i")
                    stmt.bindString(2, "chat")
                    stmt.bindString(3, "ok")
                    stmt.bindString(4, "k$i")
                    stmt.bindString(5, "SENT")
                    stmt.bindLong(6, 1L)
                    stmt.bindLong(7, 0L)
                    stmt.executeInsert()
                }
            }
        }
        val atLimitBuffer = ByteArrayOutputStream()
        val atLimit = LocalDataTransfer(db).exportToStream(atLimitBuffer)
        assertEquals(LocalDataTransfer.MAX_RESTORE_RECORDS.toLong(), atLimit.restorableRecordCount)
        assertTrue("Exactly 60000 restorable rows plus discarded outbox remain within the limit", atLimit.supportsRestore)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        val overLimitBuffer = ByteArrayOutputStream()
        val overLimit = LocalDataTransfer(db).exportToStream(overLimitBuffer)
        assertEquals((LocalDataTransfer.MAX_RESTORE_RECORDS + 1).toLong(), overLimit.restorableRecordCount)
        assertFalse("60001 restorable rows exceed the restore limit", overLimit.supportsRestore)
        val overLimitBytes = overLimitBuffer.toByteArray()
        val tables = JSONObject(String(overLimitBytes, Charsets.UTF_8)).getJSONObject("tables")
        assertEquals(LocalDataTransfer.MAX_RESTORE_RECORDS, tables.getJSONArray("clients").length())
        assertEquals(1, tables.getJSONArray("services").length())
        assertTrue(tables.has("outbox"))
        assertEquals(0, tables.getJSONArray("outbox").length())
        val validationError = runCatching {
            LocalDataTransfer(db).validateBackupStream(ByteArrayInputStream(overLimitBytes))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(validationError)
        assertEquals(BackupValidationError.TOO_MANY_RECORDS, validationError!!.error)
    }

    @Test(timeout = 60_000)
    fun `export remains complete when UTF8 bytes exceed restore limit`() = withDatabase { db ->
        val phone = "á".repeat(512 * 1024)
        db.withTransaction {
            repeat(26) { db.dao().saveClient(ClientEntity("client-$it", "Cliente fictício $it", phone)) }
        }
        val report = LocalDataTransfer(db).exportReport()
        assertTrue(report.json.length < LocalDataTransfer.MAX_RESTORE_BYTES)
        assertTrue(report.json.toByteArray(Charsets.UTF_8).size > LocalDataTransfer.MAX_RESTORE_BYTES)
        assertFalse(report.supportsRestore)
        val clients = JSONObject(report.json).getJSONObject("tables").getJSONArray("clients")
        assertEquals(26, clients.length())
        assertEquals(phone, clients.getJSONObject(25).getString("phone"))
    }

    @Test fun `restore preserves saved pause state for linked and blocked bindings while resetting delivery state`() = withDatabase { db ->
        seedBackup(db)
        val blockedId = "wa:" + "1".repeat(64)
        val linkedId = "wa:" + "2".repeat(64)
        val pausedLinkedId = "wa:" + "a".repeat(64)
        val blockedLinkedId = "wa:" + "3".repeat(64)
        val unknownId = "wa:" + "4".repeat(64)
        val orphanId = "wa:" + "5".repeat(64)
        val invalidId = "chat-fora-do-padrao"
        val futureAnchor = Instant.now().toEpochMilli() + 600_000L

        val dao = db.dao()
        dao.saveClient(ClientEntity("client-paused", "João Pausado", "+5511977777777"))
        dao.saveMessagingBinding(MessagingBindingEntity(blockedId, "Spam", null, paused = true, lastSeenAt = 1_000L, automationSince = 100L, lastProcessedAt = 900L, blocked = true, invalidStreak = 2))
        dao.saveMessagingBinding(MessagingBindingEntity(linkedId, "Contato Maria", "client", paused = false, lastSeenAt = 2_000L, automationSince = 200L, lastProcessedAt = 1_800L, blocked = false, invalidStreak = 1))
        dao.saveMessagingBinding(MessagingBindingEntity(pausedLinkedId, "Contato João", "client-paused", paused = true, lastSeenAt = 2_500L, automationSince = 250L, lastProcessedAt = 2_100L, blocked = false, invalidStreak = 2))
        dao.saveMessagingBinding(MessagingBindingEntity(blockedLinkedId, "Bloqueado com cliente", "client", paused = false, lastSeenAt = 3_000L, automationSince = futureAnchor, lastProcessedAt = 2_500L, blocked = true, invalidStreak = 3))
        dao.saveMessagingBinding(MessagingBindingEntity(unknownId, "Desconhecido", null, paused = false, lastSeenAt = 4_000L))
        dao.saveMessagingBinding(MessagingBindingEntity(orphanId, "Órfão", "missing-client", paused = true, lastSeenAt = 5_000L))
        dao.saveMessagingBinding(MessagingBindingEntity(invalidId, "Inválido", "client", paused = true, lastSeenAt = 6_000L, blocked = true))

        val transfer = LocalDataTransfer(db)
        val rawBackup = JSONObject(transfer.exportJson())
        val bindingRows = rawBackup.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until bindingRows.length()) {
            val row = bindingRows.getJSONObject(i)
            if (row.getString("conversationId") == blockedLinkedId) {
                row.put("automationSince", futureAnchor)
            }
        }
        val backup = rawBackup.toString()
        transfer.erase()

        val beforeRestore = Instant.now().toEpochMilli()
        transfer.restoreJson(backup)
        val afterRestoreNow = Instant.now().toEpochMilli()

        val blocked = requireNotNull(dao.messagingBinding(blockedId))
        assertTrue(blocked.blocked)
        assertTrue(blocked.paused)
        assertNull(blocked.clientId)
        assertEquals("Spam", blocked.displayLabel)
        assertTrue(blocked.automationSince in beforeRestore..afterRestoreNow)
        assertEquals(0L, blocked.lastProcessedAt)
        assertEquals(0, blocked.invalidStreak)

        val linked = requireNotNull(dao.messagingBinding(linkedId))
        assertFalse(linked.blocked)
        assertFalse(linked.paused)
        assertEquals("client", linked.clientId)
        assertEquals("Contato Maria", linked.displayLabel)
        assertTrue(linked.automationSince in beforeRestore..afterRestoreNow)
        assertEquals(0L, linked.lastProcessedAt)
        assertEquals(0, linked.invalidStreak)

        val pausedLinked = requireNotNull(dao.messagingBinding(pausedLinkedId))
        assertFalse(pausedLinked.blocked)
        assertTrue(pausedLinked.paused)
        assertEquals("client-paused", pausedLinked.clientId)
        assertEquals("Contato João", pausedLinked.displayLabel)
        assertTrue(pausedLinked.automationSince in beforeRestore..afterRestoreNow)
        assertEquals(0L, pausedLinked.lastProcessedAt)
        assertEquals(0, pausedLinked.invalidStreak)

        val blockedLinked = requireNotNull(dao.messagingBinding(blockedLinkedId))
        assertTrue(blockedLinked.blocked)
        assertTrue(blockedLinked.paused)
        assertEquals("client", blockedLinked.clientId)
        assertTrue("automationSince no futuro deve ser limitado a no máximo agora", blockedLinked.automationSince in beforeRestore..afterRestoreNow)
        assertTrue(blockedLinked.automationSince < futureAnchor)
        assertEquals(0L, blockedLinked.lastProcessedAt)
        assertEquals(0, blockedLinked.invalidStreak)

        assertNull(dao.messagingBinding(unknownId))
        assertNull(dao.messagingBinding(orphanId))
        assertNull(dao.messagingBinding(invalidId))
        assertEquals(setOf("client", "client-paused"), dao.clients().first().map { it.id }.toSet())

        val fake = FakeMessagingAdapter()
        val afterRestore = afterRestoreNow + 5_000L
        val processor = OperationalMessageProcessor(db, fake, { true }, now = { afterRestore })
        // Mensagem anterior ao instante da restauração não é reprocessada por causa de automationSince = nowMs.
        assertNull(processor.process(OperationalBatch(linkedId, OperationalIdentitySource.SHORTCUT, "Contato Maria", listOf(OperationalEvent("ev-old", "oi", beforeRestore - 1_000L, false)))))
        assertNull(processor.process(OperationalBatch(blockedId, OperationalIdentitySource.SHORTCUT, "Spam", listOf(OperationalEvent("ev-b", "oi", afterRestore, false)))))
        assertNull(processor.process(OperationalBatch(pausedLinkedId, OperationalIdentitySource.SHORTCUT, "Contato João", listOf(OperationalEvent("ev-p", "oi", afterRestore, false)))))
        assertTrue(fake.sent.isEmpty())

        assertEquals(
            SendResult.Sent,
            processor.process(OperationalBatch(linkedId, OperationalIdentitySource.SHORTCUT, "Contato Maria", listOf(OperationalEvent("ev-l", "oi", afterRestore, false)))),
        )
        assertEquals(1, fake.sent.size)
        assertEquals(linkedId, fake.sent.single().first)
        assertEquals(setOf("client", "client-paused"), dao.clients().first().map { it.id }.toSet())
    }

    @Test fun `restore accepts legacy bindings without blocked column and rejects invalid blocked value`() = withDatabase { db ->
        seedBackup(db)
        val linkedId = "wa:" + "6".repeat(64)
        val pausedLinkedId = "wa:" + "b".repeat(64)
        val unknownId = "wa:" + "7".repeat(64)
        db.dao().saveClient(ClientEntity("client-paused", "Carlos Pausado", "+5511966666666"))
        db.dao().saveMessagingBinding(MessagingBindingEntity(linkedId, "Maria", "client", paused = false, lastSeenAt = 1_500L, automationSince = 100L, lastProcessedAt = 1_400L))
        db.dao().saveMessagingBinding(MessagingBindingEntity(pausedLinkedId, "Carlos", "client-paused", paused = true, lastSeenAt = 1_550L, automationSince = 120L, lastProcessedAt = 1_450L))
        db.dao().saveMessagingBinding(MessagingBindingEntity(unknownId, "Avulso", null, paused = false, lastSeenAt = 1_600L))

        val legacy = JSONObject(LocalDataTransfer(db).exportJson()).put("databaseVersion", 10)
        val rows = legacy.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until rows.length()) {
            rows.getJSONObject(i).remove("blocked")
            rows.getJSONObject(i).remove("invalidStreak")
        }

        val beforeRestore = Instant.now().toEpochMilli()
        LocalDataTransfer(db).restoreJson(legacy.toString())

        val linked = requireNotNull(db.dao().messagingBinding(linkedId))
        assertEquals("client", linked.clientId)
        assertEquals("Maria", linked.displayLabel)
        assertFalse(linked.paused)
        assertFalse(linked.blocked)
        assertTrue(linked.automationSince >= beforeRestore)
        assertEquals(0L, linked.lastProcessedAt)
        assertEquals(0, linked.invalidStreak)

        val pausedLinked = requireNotNull(db.dao().messagingBinding(pausedLinkedId))
        assertEquals("client-paused", pausedLinked.clientId)
        assertEquals("Carlos", pausedLinked.displayLabel)
        assertTrue(pausedLinked.paused)
        assertFalse(pausedLinked.blocked)
        assertTrue(pausedLinked.automationSince >= beforeRestore)
        assertEquals(0L, pausedLinked.lastProcessedAt)
        assertEquals(0, pausedLinked.invalidStreak)

        assertNull(db.dao().messagingBinding(unknownId))

        val badBlocked = JSONObject(LocalDataTransfer(db).exportJson())
        badBlocked.getJSONObject("tables").getJSONArray("messaging_bindings").getJSONObject(0).put("blocked", 2)
        assertRejectedPreservingData(db, badBlocked.toString())
    }

    @Test fun `restore roundtrip preserves style and timeout but never consent or metrics while keeping bot paused`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Manaus"))
        val expectedPreferences = ConversationPreferencesEntity(
            timeoutMinutes = 45,
            greeting = "Boas-vindas!",
            invalidInput = "Resposta inválida.",
            metricsConsent = true,
            menusOnly = true,
            stylePresetId = "FORMAL",
            styleEmojis = false,
            styleFormal = true,
            styleConcise = false,
            paymentMode = "PIX",
            pixKey = "barbearia@exemplo.com",
        )
        val expectedMetrics = ConversationMetricsEntity(
            source = "operational",
            started = 5L,
            completed = 3L,
            failed = 1L,
            human = 2L,
        )
        db.dao().saveConversationPreferences(expectedPreferences)
        db.dao().saveConversationMetrics(expectedMetrics)

        val transfer = LocalDataTransfer(db)
        val backup = transfer.exportJson()
        transfer.erase()
        assertNull(db.dao().conversationPreferences())
        assertNull(db.dao().conversationMetrics("operational"))

        transfer.restoreJson(backup)

        // Consent is given on the device (LGPD), never imported; unused legacy texts stay default.
        val defaults = ConversationPreferencesEntity()
        assertEquals(
            expectedPreferences.copy(metricsConsent = false, greeting = defaults.greeting, invalidInput = defaults.invalidInput),
            db.dao().conversationPreferences(),
        )
        assertNull(db.dao().conversationMetrics("operational"))
        assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), db.dao().settingsValue())
    }

    @Test fun `restore does not import operational metrics when metricsConsent is false`() = withDatabase { db ->
        seedBackup(db)
        val expectedPreferences = ConversationPreferencesEntity(
            timeoutMinutes = 20,
            metricsConsent = false,
            stylePresetId = "ENXUTO",
        )
        db.dao().saveConversationPreferences(expectedPreferences)
        db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 5L, completed = 2L, failed = 1L, human = 0L))

        val transfer = LocalDataTransfer(db)
        val backup = transfer.exportJson()
        transfer.erase()
        transfer.restoreJson(backup)

        assertEquals(expectedPreferences, db.dao().conversationPreferences())
        assertNull(db.dao().conversationMetrics("operational"))
        assertTrue(db.dao().conversationMetricsFlow().first().isEmpty())
    }

    @Test fun `restore ignores simulator metrics without rejecting backup`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(metricsConsent = true))
        db.dao().saveConversationMetrics(ConversationMetricsEntity("simulator", started = 7L, completed = 4L, failed = 2L, human = 1L))
        db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 3L, completed = 2L, failed = 0L, human = 1L))

        val transfer = LocalDataTransfer(db)
        val withBoth = transfer.exportJson()
        transfer.erase()
        transfer.restoreJson(withBoth)

        assertNull(db.dao().conversationMetrics("simulator"))
        assertNull(db.dao().conversationMetrics("operational"))

        // Backup containing only simulator metrics must also succeed without restoring them.
        val simulatorOnly = JSONObject(withBoth)
        val onlySim = JSONArray().put(
            JSONObject()
                .put("source", "simulator")
                .put("started", 9)
                .put("completed", 1)
                .put("failed", 0)
                .put("human", 0),
        )
        simulatorOnly.getJSONObject("tables").put("conversation_metrics", onlySim)
        transfer.restoreJson(simulatorOnly.toString())

        assertNull(db.dao().conversationMetrics("simulator"))
        assertNull(db.dao().conversationMetrics("operational"))
    }

    @Test fun `restore accepts legacy backup without conversation_preferences table leaving defaults`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 45, metricsConsent = true, stylePresetId = "FORMAL"))
        db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 9L))

        val legacy = JSONObject(LocalDataTransfer(db).exportJson()).put("databaseVersion", 6)
        legacy.getJSONObject("tables").remove("conversation_preferences")
        legacy.getJSONObject("tables").remove("conversation_metrics")

        LocalDataTransfer(db).restoreJson(legacy.toString())

        assertNotNull(db.dao().appointment("booking"))
        assertNull(db.dao().conversationPreferences())
        assertEquals(ConversationPreferencesEntity(), db.dao().conversationPreferences() ?: ConversationPreferencesEntity())
        assertNull(db.dao().conversationMetrics("operational"))
    }

    @Test fun `restore rejects invalid conversation preferences and metrics preserving existing data`() = withDatabase { db ->
        seedBackup(db)
        val currentPreferences = ConversationPreferencesEntity(
            timeoutMinutes = 25,
            metricsConsent = true,
            stylePresetId = "DESCONTRAIDO",
        )
        val currentMetrics = ConversationMetricsEntity("operational", started = 4L)
        db.dao().saveConversationPreferences(currentPreferences)
        db.dao().saveConversationMetrics(currentMetrics)

        val original = LocalDataTransfer(db).exportJson()

        val badTimeout = JSONObject(original)
        badTimeout.getJSONObject("tables").getJSONArray("conversation_preferences").getJSONObject(0).put("timeoutMinutes", 500)
        assertRejectedPreservingData(db, badTimeout.toString())

        val duplicatePrefs = JSONObject(original)
        val prefRows = duplicatePrefs.getJSONObject("tables").getJSONArray("conversation_preferences")
        prefRows.put(JSONObject(prefRows.getJSONObject(0).toString()))
        assertRejectedPreservingData(db, duplicatePrefs.toString())

        val prefMutations = listOf<Pair<String, Any>>(
            "singleton" to 2,
            "timeoutMinutes" to "45",
            "menusOnly" to 2,
            "stylePresetId" to 123,
            "stylePresetId" to "INVALIDO",
            "frameTitle" to 99,
            "paymentMode" to "CARTAO",
            "paymentMode" to 123,
            "pixKey" to 99,
            "pixKey" to "a".repeat(78),
            "pixKey" to "chave\ninvalida",
        )
        for ((field, value) in prefMutations) {
            val mutated = JSONObject(original)
            mutated.getJSONObject("tables").getJSONArray("conversation_preferences").getJSONObject(0).put(field, value)
            assertRejectedPreservingData(db, mutated.toString())
        }

        val unknownSource = JSONObject(original)
        unknownSource.getJSONObject("tables").getJSONArray("conversation_metrics").getJSONObject(0).put("source", "whatsapp")
        assertRejectedPreservingData(db, unknownSource.toString())

        val duplicateMetrics = JSONObject(original)
        val metricRows = duplicateMetrics.getJSONObject("tables").getJSONArray("conversation_metrics")
        metricRows.put(JSONObject(metricRows.getJSONObject(0).toString()))
        assertRejectedPreservingData(db, duplicateMetrics.toString())

        for (badStarted in listOf<Any>(-1, "5")) {
            val mutated = JSONObject(original)
            mutated.getJSONObject("tables").getJSONArray("conversation_metrics").getJSONObject(0).put("started", badStarted)
            assertRejectedPreservingData(db, mutated.toString())
        }

        assertEquals(currentPreferences, db.dao().conversationPreferences())
        assertEquals(currentMetrics, db.dao().conversationMetrics("operational"))
    }

    @Test fun `restore defaults missing legacy columns in conversation_preferences`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(
                timeoutMinutes = 40,
                greeting = "Oi antigo",
                invalidInput = "Tente de novo",
                metricsConsent = true,
                menusOnly = true,
                stylePresetId = "FORMAL",
                styleEmojis = false,
                styleFormal = true,
                styleConcise = true,
            ),
        )

        val legacy = JSONObject(LocalDataTransfer(db).exportJson()).put("databaseVersion", 9)
        val row = legacy.getJSONObject("tables").getJSONArray("conversation_preferences").getJSONObject(0)
        listOf("stylePresetId", "menusOnly", "styleEmojis", "styleFormal", "styleConcise", "frameStyle", "frameTitle", "paymentMode", "pixKey")
            .forEach { row.remove(it) }

        val transfer = LocalDataTransfer(db)
        transfer.erase()
        transfer.restoreJson(legacy.toString())

        val defaults = ConversationPreferencesEntity()
        val restored = requireNotNull(db.dao().conversationPreferences())
        assertEquals(40, restored.timeoutMinutes)
        assertEquals(defaults.greeting, restored.greeting)
        assertEquals(defaults.invalidInput, restored.invalidInput)
        assertEquals(false, restored.metricsConsent)
        assertEquals(defaults.stylePresetId, restored.stylePresetId)
        assertEquals(defaults.menusOnly, restored.menusOnly)
        assertEquals(defaults.styleEmojis, restored.styleEmojis)
        assertEquals(defaults.styleFormal, restored.styleFormal)
        assertEquals(defaults.styleConcise, restored.styleConcise)
        assertEquals(defaults.frameStyle, restored.frameStyle)
        assertEquals(defaults.frameTitle, restored.frameTitle)
        assertEquals(defaults.paymentMode, restored.paymentMode)
        assertEquals(defaults.pixKey, restored.pixKey)
    }

    @Test(timeout = 30_000)
    fun `restore preserves manually paused unlinked conversation and robot keeps ignoring it`() = withDatabase { db ->
        seedBackup(db)
        val manualPausedId = "wa:" + "8".repeat(64)
        val activeUnknownId = "wa:" + "9".repeat(64)
        val dao = db.dao()
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = manualPausedId,
                displayLabel = "Contato Pausado Manual",
                clientId = null,
                paused = true,
                lastSeenAt = 2_000L,
                blocked = false,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = activeUnknownId,
                displayLabel = "Desconhecido Ativo",
                clientId = null,
                paused = false,
                lastSeenAt = 2_500L,
                blocked = false,
            ),
        )

        val transfer = LocalDataTransfer(db)
        val backup = transfer.exportJson()
        transfer.erase()
        transfer.restoreJson(backup)

        val restored = requireNotNull(dao.messagingBinding(manualPausedId))
        assertNull(restored.clientId)
        assertTrue(restored.paused)
        assertFalse(restored.blocked)
        assertEquals("Contato Pausado Manual", restored.displayLabel)
        assertNull(dao.messagingBinding(activeUnknownId))

        // O robô continua sem responder esse contato após a restauração.
        val fake = FakeMessagingAdapter()
        val nowMs = Instant.now().toEpochMilli() + 5_000L
        val processor = OperationalMessageProcessor(db, fake, { true }, now = { nowMs })
        val result = processor.process(
            OperationalBatch(
                identityHash = manualPausedId,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Contato Pausado Manual",
                events = listOf(OperationalEvent("ev-paused-unlinked", "oi", nowMs, own = false)),
            ),
        )
        assertNull(result)
        assertTrue(fake.sent.isEmpty())
        assertEquals(listOf("client"), dao.clients().first().map { it.id })
    }

    @Test(timeout = 30_000)
    fun `restore discards unlinked paused bindings from legacy v5 to v10 backups but preserves them from v11 onwards`() = withDatabase { db ->
        seedBackup(db)
        val linkedId = "wa:" + "d".repeat(64)
        val unlinkedPausedId = "wa:" + "e".repeat(64)
        val dao = db.dao()
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = linkedId,
                displayLabel = "Cliente Vinculado",
                clientId = "client",
                paused = false,
                lastSeenAt = 1_500L,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = unlinkedPausedId,
                displayLabel = "Sem Vinculo Pausado",
                clientId = null,
                paused = true,
                lastSeenAt = 2_000L,
                blocked = false,
            ),
        )

        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()

        // Cópias v5..v10 salvavam todas as conversas sem vínculo com paused = 1: ao restaurar, são descartadas.
        val legacyV10 = JSONObject(exported).put("databaseVersion", 10)
        val v10Rows = legacyV10.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until v10Rows.length()) {
            v10Rows.getJSONObject(i).remove("blocked")
            v10Rows.getJSONObject(i).remove("invalidStreak")
        }
        transfer.restoreJson(legacyV10.toString())
        assertNull("cópia v10 deve descartar conversa sem vínculo pausada", dao.messagingBinding(unlinkedPausedId))
        assertNotNull("vínculo com cliente continua restaurado na v10", dao.messagingBinding(linkedId))

        val legacyV5 = JSONObject(legacyV10.toString()).put("databaseVersion", 5)
        transfer.restoreJson(legacyV5.toString())
        assertNull("cópia v5 deve descartar conversa sem vínculo pausada", dao.messagingBinding(unlinkedPausedId))
        assertNotNull("vínculo com cliente continua restaurado na v5", dao.messagingBinding(linkedId))

        // A partir da v11, pausa em conversa sem vínculo é intencional ("Você assumiu") e volta pausada.
        val v11 = JSONObject(exported).put("databaseVersion", 11)
        transfer.restoreJson(v11.toString())
        val restoredV11 = requireNotNull(dao.messagingBinding(unlinkedPausedId))
        assertNull(restoredV11.clientId)
        assertTrue(restoredV11.paused)
        assertFalse(restoredV11.blocked)
        assertEquals("Sem Vinculo Pausado", restoredV11.displayLabel)
        assertNotNull(dao.messagingBinding(linkedId))
    }

    @Test(timeout = 30_000)
    fun `restore clamps future automationSince from backup so conversation is not permanently deaf`() = withDatabase { db ->
        val fixedNow = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val futureClock = fixedNow + 86_400_000L
        try {
            seedBackup(db)
            val chatId = "wa:" + "c".repeat(64)
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = true))
            db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(chatId, "Maria", "client", paused = false, lastSeenAt = fixedNow - 5_000L),
            )
            val json = JSONObject(LocalDataTransfer(db, now = { fixedNow }).exportJson())
            json.getJSONObject("tables").getJSONArray("messaging_bindings").getJSONObject(0)
                .put("automationSince", futureClock)
                .put("lastSeenAt", futureClock)

            LocalDataTransfer(db, now = { fixedNow }).restoreJson(json.toString())

            val restored = requireNotNull(db.dao().messagingBinding(chatId))
            assertEquals(fixedNow, restored.automationSince)
            assertEquals(fixedNow, restored.lastSeenAt)

            // Ao devolver ao robô, a conversa volta a responder normalmente.
            assertTrue(ConversationBindings(db).resume(chatId, fixedNow))
            val msgTime = fixedNow + 1_000L
            val fake = FakeMessagingAdapter()
            val processor = OperationalMessageProcessor(db, fake, { true }, now = { msgTime })
            assertEquals(
                SendResult.Sent,
                processor.process(
                    OperationalBatch(
                        chatId,
                        OperationalIdentitySource.SHORTCUT,
                        "Maria",
                        listOf(OperationalEvent("ev-after-restore", "oi", msgTime, own = false)),
                    ),
                ),
            )
            assertEquals(1, fake.sent.size)
        } finally {
        }
    }

    @Test(timeout = 30_000)
    fun `invalid backups report plain Portuguese reasons without touching database`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()
        val snapshotBefore = JSONObject(valid).getJSONObject("tables").toString()

        // 1) Versão mais nova do app.
        val newer = JSONObject(valid).put("databaseVersion", 19).toString()
        val newerError = runCatching { transfer.restoreJson(newer) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(newerError)
        assertEquals(BackupValidationError.NEWER_APP_VERSION, newerError!!.error)
        assertEquals("Esta cópia foi feita numa versão mais nova do app.", newerError.userMessage)

        // 2) Arquivo de outro aplicativo ou texto comum.
        for (wrong in listOf(
            JSONObject(valid).put("application", "Outro App").toString(),
            JSONObject(valid).put("application", "Barber Flow").toString(),
            "este arquivo não é json",
            "[1, 2, 3]",
        )) {
            val wrongError = runCatching { transfer.restoreJson(wrong) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("Esperava BackupValidationException para: $wrong", wrongError)
            assertEquals(BackupValidationError.NOT_BARBER_FLOW, wrongError!!.error)
            assertEquals("Arquivo não é uma cópia do Salão em Dia.", wrongError.userMessage)
        }

        // 3) Arquivo grande demais (> 25 MB) na leitura do stream e no restoreJson.
        val oversizedBytes = ByteArray(LocalDataTransfer.MAX_RESTORE_BYTES + 1) { 'a'.code.toByte() }
        val streamError = runCatching {
            LocalDataTransfer.readBackupStream(ByteArrayInputStream(oversizedBytes))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(streamError)
        assertEquals(BackupValidationError.FILE_TOO_LARGE, streamError!!.error)
        assertTrue(streamError.userMessage.contains("25 MB"))

        // 4) Excesso de registros restauráveis (> 60.000).
        val many = buildBackupWithManyClients(valid, LocalDataTransfer.MAX_RESTORE_RECORDS + 1)
        val recordsError = runCatching { transfer.validateBackup(many) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(recordsError)
        assertEquals(BackupValidationError.TOO_MANY_RECORDS, recordsError!!.error)
        assertTrue(recordsError.userMessage.contains("60 mil"))

        // Nenhum dado local foi tocado.
        assertEquals(snapshotBefore, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `restore and erase hold maintenance lock and finish atomically even if caller coroutine is cancelled`() = withDatabase { db ->
        withTimeout(15_000) {
            seedBackup(db)
            val transfer = LocalDataTransfer(db)
            val backup = transfer.exportJson()
            transfer.erase()
            assertNull(db.dao().client("client"))

            // 1) Cancelar a corrotina chamadora enquanto restore aguarda a trava não interrompe o restore.
            DataMaintenanceLock.processingMutex.lock()
            val restoreJob = launch(Dispatchers.IO) { transfer.restoreJson(backup) }
            try {
                var tries = 0
                while (!DataMaintenanceLock.isMaintenanceActive && tries++ < 400) {
                    Thread.sleep(5)
                }
                assertTrue("Manutenção deve estar ativa enquanto restore aguarda", DataMaintenanceLock.isMaintenanceActive)
                // Mensagem chegando durante manutenção é descartada imediatamente.
                assertNull(DataMaintenanceLock.withProcessingIfIdle { "nao-deve-rodar" })
                restoreJob.cancel()
            } finally {
                DataMaintenanceLock.processingMutex.unlock()
            }
            restoreJob.join()
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
            assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
            assertNotNull(db.dao().appointment("booking"))

            // 2) Cancelar a corrotina chamadora enquanto erase aguarda a trava não interrompe o erase.
            DataMaintenanceLock.processingMutex.lock()
            val eraseJob = launch(Dispatchers.IO) { transfer.erase() }
            try {
                var tries = 0
                while (!DataMaintenanceLock.isMaintenanceActive && tries++ < 400) {
                    Thread.sleep(5)
                }
                assertTrue("Manutenção deve estar ativa enquanto erase aguarda", DataMaintenanceLock.isMaintenanceActive)
                assertNull(DataMaintenanceLock.withProcessingIfIdle { "nao-deve-rodar" })
                eraseJob.cancel()
            } finally {
                DataMaintenanceLock.processingMutex.unlock()
            }
            eraseJob.join()
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
            assertNull(db.dao().client("client"))
            assertNull(db.dao().appointment("booking"))
        }
    }

    @Test(timeout = 30_000)
    fun `erase clears EncaixePrefs preference`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(salvarPermitirEncaixe(context, false))
        assertFalse(permitirEncaixe(context))

        LocalDataTransfer(db).erase(context)

        assertTrue("Apagar todos os dados deve limpar a preferência de encaixe (voltando ao padrão)", permitirEncaixe(context))
    }

    @Test(timeout = 30_000)
    fun `restore of legacy backup without professional_services materializes all professional-service pairs`() = withDatabase { db ->
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4500, true))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15000, true))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", true))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveSettings(BotSettingsEntity())

        val transfer = LocalDataTransfer(db)
        val legacyDoc = JSONObject(transfer.exportJson())
        legacyDoc.put("databaseVersion", 11)
        legacyDoc.getJSONObject("tables").remove("professional_services")

        transfer.erase()
        transfer.restoreJson(legacyDoc.toString())

        assertEquals(
            setOf(
                ProfessionalServiceEntity("p1", "s1"),
                ProfessionalServiceEntity("p1", "s2"),
                ProfessionalServiceEntity("p2", "s1"),
                ProfessionalServiceEntity("p2", "s2"),
            ),
            db.dao().allProfessionalServices().toSet(),
        )
    }

    @Test(timeout = 30_000)
    fun `restore rejects v12 and v15 backup missing professional_services key preserving data`() = withDatabase { db ->
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4500, true))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15000, true))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveSettings(BotSettingsEntity())

        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val before = JSONObject(exported).getJSONObject("tables").toString()

        for (version in listOf(12, 15)) {
            val missingLinks = JSONObject(exported).put("databaseVersion", version)
            missingLinks.getJSONObject("tables").remove("professional_services")
            val failure = runCatching { transfer.restoreJson(missingLinks.toString()) }.exceptionOrNull()
            assertTrue("Expected BackupValidationException for v$version", failure is BackupValidationException)
            assertEquals(BackupValidationError.CORRUPTED_DATA, (failure as BackupValidationException).error)
            assertEquals(before, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
        }
    }

    @Test(timeout = 30_000)
    fun `validate rejects legacy v11 backup when cartesian fallback exceeds max records`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val before = JSONObject(exported).getJSONObject("tables").toString()

        // 1) 300 profissionais x 300 serviços = 90.000 vínculos > MAX_RESTORE_RECORDS (60.000).
        val manyPros = JSONArray()
        for (i in 0 until 300) {
            manyPros.put(JSONObject().put("id", "p$i").put("name", "P$i").put("active", 1))
        }
        val manyServices = JSONArray()
        for (i in 0 until 300) {
            manyServices.put(
                JSONObject().put("id", "s$i").put("name", "S$i").put("durationMinutes", 30).put("priceCents", 1000).put("active", 1),
            )
        }
        val hugeV11 = JSONObject(exported).put("databaseVersion", 11)
        hugeV11.getJSONObject("tables").apply {
            remove("professional_services")
            put("professionals", manyPros)
            put("services", manyServices)
            put("clients", JSONArray())
            put("working_hours", JSONArray())
            put("time_blocks", JSONArray())
            put("appointments", JSONArray())
        }
        val hugeFailure = runCatching { transfer.restoreJson(hugeV11.toString()) }.exceptionOrNull()
        assertTrue("Expected BackupValidationException for 300x300 v11", hugeFailure is BackupValidationException)
        assertEquals(BackupValidationError.TOO_MANY_RECORDS, (hugeFailure as BackupValidationException).error)
        assertEquals(before, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())

        // 2) Soma de linhas lidas + pares cartesianos: 2x2 = 4 vínculos + 2 pros + 2 svcs + 1 settings = 9.
        val baseV11 = JSONObject(exported).put("databaseVersion", 11)
        baseV11.getJSONObject("tables").apply {
            remove("professional_services")
            put("professionals", JSONArray().put(JSONObject().put("id", "p1").put("name", "Ana").put("active", 1)).put(JSONObject().put("id", "p2").put("name", "Bia").put("active", 1)))
            put("services", JSONArray()
                .put(JSONObject().put("id", "s1").put("name", "Corte").put("durationMinutes", 30).put("priceCents", 3000).put("active", 1))
                .put(JSONObject().put("id", "s2").put("name", "Escova").put("durationMinutes", 45).put("priceCents", 5000).put("active", 1)))
            put("working_hours", JSONArray())
            put("time_blocks", JSONArray())
            put("appointments", JSONArray())
        }
        val atLimitJson = buildBackupWithManyClients(baseV11.toString(), LocalDataTransfer.MAX_RESTORE_RECORDS - 9)
        transfer.validateBackup(atLimitJson)

        val overLimitJson = buildBackupWithManyClients(baseV11.toString(), LocalDataTransfer.MAX_RESTORE_RECORDS - 8)
        val overFailure = runCatching { transfer.validateBackup(overLimitJson) }.exceptionOrNull()
        assertTrue("Expected BackupValidationException when sum exceeds limit", overFailure is BackupValidationException)
        assertEquals(BackupValidationError.TOO_MANY_RECORDS, (overFailure as BackupValidationException).error)
        assertEquals(before, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `export and restore of v12 backup preserves exact professional_services ignores orphan links rejects duplicates and erase clears table`() = withDatabase { db ->
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4500, true))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15000, true))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", true))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveSettings(BotSettingsEntity())

        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val exportedJson = JSONObject(exported)
        assertEquals(18, exportedJson.getInt("databaseVersion"))
        assertEquals(1, exportedJson.getJSONObject("tables").getJSONArray("professional_services").length())

        // Restaura links exatos (substituindo vínculos anteriores na mesma transação).
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s2"))
        transfer.restoreJson(exported)
        assertEquals(
            setOf(ProfessionalServiceEntity("p1", "s1")),
            db.dao().allProfessionalServices().toSet(),
        )

        // Ignora pares cujo profissional ou serviço não exista no arquivo.
        val withOrphans = JSONObject(exported)
        withOrphans.getJSONObject("tables").getJSONArray("professional_services")
            .put(JSONObject().put("professionalId", "missing-pro").put("serviceId", "s1"))
            .put(JSONObject().put("professionalId", "p1").put("serviceId", "missing-svc"))
        transfer.restoreJson(withOrphans.toString())
        assertEquals(
            setOf(ProfessionalServiceEntity("p1", "s1")),
            db.dao().allProfessionalServices().toSet(),
        )

        // Lista explicitamente vazia no v12 restaura sem vínculos (não materializa todos).
        val emptyLinks = JSONObject(exported)
        emptyLinks.getJSONObject("tables").put("professional_services", JSONArray())
        transfer.restoreJson(emptyLinks.toString())
        assertTrue(db.dao().allProfessionalServices().isEmpty())

        // Rejeita par duplicado ou campo inválido sem tocar no banco.
        transfer.restoreJson(exported)
        val duplicateLinks = JSONObject(exported)
        duplicateLinks.getJSONObject("tables").getJSONArray("professional_services")
            .put(JSONObject().put("professionalId", "p1").put("serviceId", "s1"))
        assertRejectedPreservingData(db, duplicateLinks.toString())

        val blankField = JSONObject(exported)
        blankField.getJSONObject("tables").getJSONArray("professional_services")
            .put(JSONObject().put("professionalId", " ").put("serviceId", "s1"))
        assertRejectedPreservingData(db, blankField.toString())

        // erase() limpa professional_services.
        transfer.erase()
        assertTrue(db.dao().allProfessionalServices().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `export and restore roundtrip preserves permitirEncaixe and resets to default when absent`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            seedBackup(db)
            val transfer = LocalDataTransfer(db, context = context)

            // 1) Exporta com encaixe desligado -> restaura em aparelho no padrão -> continua desligado.
            assertTrue(salvarPermitirEncaixe(context, false))
            assertFalse(permitirEncaixe(context))
            val backupDisabled = transfer.exportJson()
            val parsedDisabled = JSONObject(backupDisabled)
            assertEquals(db.openHelper.readableDatabase.version, parsedDisabled.getInt("databaseVersion"))
            assertFalse(parsedDisabled.getJSONObject("settings").getBoolean("permitirEncaixe"))

            assertTrue(limparPermitirEncaixe(context))
            assertTrue("Antes de restaurar, aparelho novo começa com encaixe ligado", permitirEncaixe(context))
            transfer.restoreJson(backupDisabled)
            assertFalse("Restaurar cópia com encaixe desligado deve manter encaixe desligado", permitirEncaixe(context))

            // 2) Exporta com encaixe ligado -> desliga localmente -> restaura -> volta a ligado.
            assertTrue(salvarPermitirEncaixe(context, true))
            val backupEnabled = transfer.exportJson()
            assertTrue(JSONObject(backupEnabled).getJSONObject("settings").getBoolean("permitirEncaixe"))
            assertTrue(salvarPermitirEncaixe(context, false))
            assertFalse(permitirEncaixe(context))
            transfer.restoreJson(backupEnabled)
            assertTrue("Restaurar cópia com encaixe ligado deve ligar encaixe", permitirEncaixe(context))

            // 3) Cópia antiga sem o campo settings (ou sem permitirEncaixe) volta ao padrão (permitido).
            assertTrue(salvarPermitirEncaixe(context, false))
            assertFalse(permitirEncaixe(context))
            val legacyWithoutSettings = JSONObject(backupDisabled).apply { remove("settings") }.toString()
            transfer.restoreJson(legacyWithoutSettings)
            assertTrue("Restaurar cópia sem campo settings deve voltar encaixe ao padrão", permitirEncaixe(context))

            assertTrue(salvarPermitirEncaixe(context, false))
            val emptySettings = JSONObject(backupDisabled).put("settings", JSONObject()).toString()
            transfer.restoreJson(emptySettings)
            assertTrue("Restaurar cópia com settings vazio deve voltar encaixe ao padrão", permitirEncaixe(context))

            // 4) settings malformado é rejeitado sem tocar na preferência local nem no banco.
            assertTrue(salvarPermitirEncaixe(context, false))
            for (badBackup in listOf(
                JSONObject(backupDisabled).put("settings", "invalido").toString(),
                JSONObject(backupDisabled).put("settings", JSONObject().put("permitirEncaixe", "nao")).toString(),
                JSONObject(backupDisabled).put("settings", JSONObject().put("permitirEncaixe", 2)).toString(),
            )) {
                val failure = runCatching { transfer.restoreJson(badBackup) }.exceptionOrNull() as? BackupValidationException
                assertNotNull("Esperava BackupValidationException para settings inválido", failure)
                assertEquals(BackupValidationError.CORRUPTED_DATA, failure!!.error)
                assertFalse("Falha de validação não pode alterar permitirEncaixe local", permitirEncaixe(context))
            }
        } finally {
            limparPermitirEncaixe(context)
        }
    }

    @Test(timeout = 30_000)
    fun `exportBackupToUri writes full backup JSON even when caller coroutine is cancelled during export`() = withDatabase { db ->
        withTimeout(15_000) {
            seedBackup(db)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val outFile = File(context.cacheDir, "export-cancel-${System.nanoTime()}.json")
            val uri = Uri.fromFile(outFile)
            val readingStarted = CompletableDeferred<Unit>()
            val allowFinishRead = CompletableDeferred<Unit>()
            var deleted = false
            try {
                val job = launch(Dispatchers.Default) {
                    exportBackupToUri(
                        context = context,
                        db = db,
                        uri = uri,
                        exportToStream = { output ->
                            readingStarted.complete(Unit)
                            allowFinishRead.await()
                            LocalDataTransfer(db).exportToStream(output)
                        },
                        openOutputStream = { _, _ -> FileOutputStream(outFile) },
                        deleteDocument = { _, _ ->
                            deleted = true
                            outFile.delete()
                        },
                    )
                }
                readingStarted.await()
                // Simula recriação da Activity cancelando o escopo da UI durante a montagem da cópia.
                job.cancel()
                allowFinishRead.complete(Unit)
                job.join()

                assertFalse("Exportação bem-sucedida não deve apagar o arquivo criado", deleted)
                assertTrue("Arquivo exportado não pode ficar com 0 bytes após cancelamento da Activity", outFile.length() > 0L)
                val parsed = JSONObject(outFile.readText(Charsets.UTF_8))
                assertEquals("Salão em Dia", parsed.getString("application"))
                assertEquals("Pessoa fictícia", parsed.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).getString("name"))
            } finally {
                outFile.delete()
            }
        }
    }

    @Test(timeout = 30_000)
    fun `exportBackupToUri never opens or deletes existing backup when database read fails`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val existingContent = """{"application":"Salão em Dia","existing":"copia-antiga"}"""
        val existingFile = File(context.cacheDir, "existing-backup-${System.nanoTime()}.json")
        existingFile.writeText(existingContent, Charsets.UTF_8)
        val existingUri = Uri.fromFile(existingFile)
        fun stagedTempFiles(): Set<String> =
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith("barber-flow-export-") && it.name.endsWith(".json.tmp") }
                ?.map { it.name }
                .orEmpty()
                .toSet()

        val tempsBefore = stagedTempFiles()
        try {
            // 1) Falha no meio do streaming (ex.: SQLiteException / CursorWindow) não abre nem apaga o destino.
            val readException = runCatching {
                exportBackupToUri(
                    context = context,
                    db = db,
                    uri = existingUri,
                    exportToStream = { output ->
                        output.write("""{"partial":true""".toByteArray(Charsets.UTF_8))
                        throw SQLiteException("database disk image is malformed")
                    },
                    openOutputStream = { _, _ -> error("não deveria abrir o destino") },
                    deleteDocument = { _, _ -> error("não deveria apagar a cópia antiga") },
                )
            }.exceptionOrNull()
            assertTrue("Falha de leitura do banco deve propagar SQLiteException", readException is SQLiteException)
            assertTrue("Cópia antiga deve continuar existindo", existingFile.exists())
            assertEquals("Cópia antiga deve permanecer intacta", existingContent, existingFile.readText(Charsets.UTF_8))
            assertEquals("Arquivo temporário deve ser removido após falha na leitura", tempsBefore, stagedTempFiles())

            // 2) OutOfMemoryError durante a leitura/serialização também não abre nem apaga o destino.
            val readOom = runCatching {
                exportBackupToUri(
                    context = context,
                    db = db,
                    uri = existingUri,
                    exportToStream = { output ->
                        output.write("""{"partial":true""".toByteArray(Charsets.UTF_8))
                        throw OutOfMemoryError("heap esgotado durante leitura")
                    },
                    openOutputStream = { _, _ -> error("não deveria abrir o destino") },
                    deleteDocument = { _, _ -> error("não deveria apagar a cópia antiga") },
                )
            }.exceptionOrNull()
            assertTrue("OutOfMemoryError na leitura deve propagar para o aviso da UI", readOom is OutOfMemoryError)
            assertTrue(existingFile.exists())
            assertEquals(existingContent, existingFile.readText(Charsets.UTF_8))
            assertEquals(tempsBefore, stagedTempFiles())

            // 3) Falha real do SQLite no meio de LocalDataTransfer.exportToStream (tabela conversation_sessions ausente).
            val brokenDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                seedBackup(brokenDb)
                brokenDb.openHelper.writableDatabase.execSQL("DROP TABLE conversation_sessions")
                val realDbFailure = runCatching {
                    exportBackupToUri(
                        context = context,
                        db = brokenDb,
                        uri = existingUri,
                        openOutputStream = { _, _ -> error("não deveria abrir o destino") },
                        deleteDocument = { _, _ -> error("não deveria apagar a cópia antiga") },
                    )
                }.exceptionOrNull()
                assertTrue("Falha real do SQLite no meio da leitura deve propagar SQLiteException", realDbFailure is SQLiteException)
                assertTrue(existingFile.exists())
                assertEquals(existingContent, existingFile.readText(Charsets.UTF_8))
                assertEquals(tempsBefore, stagedTempFiles())
            } finally {
                brokenDb.close()
            }

            // 4) Quando a leitura termina com sucesso, abre o destino, substitui o conteúdo e apaga o temporário.
            val supportsRestore = exportBackupToUri(
                context = context,
                db = db,
                uri = existingUri,
                openOutputStream = { _, _ -> FileOutputStream(existingFile) },
                deleteDocument = { _, _ -> error("sucesso não pode apagar o destino") },
            )
            assertTrue(supportsRestore)
            assertEquals(tempsBefore, stagedTempFiles())
            val replaced = JSONObject(existingFile.readText(Charsets.UTF_8))
            assertEquals("Salão em Dia", replaced.getString("application"))
            assertEquals("Pessoa fictícia", replaced.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).getString("name"))
        } finally {
            existingFile.delete()
        }
    }

    @Test(timeout = 30_000)
    fun `exportBackupToUri deletes only a destination it already truncated`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targetUri = Uri.parse("content://barberflow.test/document/empty-export")
        val deletedUris = mutableListOf<Uri>()
        fun stagedTempFiles(): Set<String> =
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith("barber-flow-export-") && it.name.endsWith(".json.tmp") }
                ?.map { it.name }
                .orEmpty()
                .toSet()
        val tempsBefore = stagedTempFiles()

        val writeFailure = runCatching {
            exportBackupToUri(
                context = context,
                db = db,
                uri = targetUri,
                openOutputStream = { _, _ ->
                    object : OutputStream() {
                        override fun write(b: Int) {
                            throw IOException("No space left on device")
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            throw IOException("No space left on device")
                        }
                    }
                },
                deleteDocument = { _, uri ->
                    deletedUris += uri
                    true
                },
            )
        }.exceptionOrNull()

        assertTrue("Falha de escrita deve propagar IOException", writeFailure is IOException)
        assertEquals(listOf(targetUri), deletedUris)
        assertEquals("Arquivo temporário deve ser removido após falha de escrita", tempsBefore, stagedTempFiles())

        deletedUris.clear()
        val unavailableFailure = runCatching {
            exportBackupToUri(
                context = context,
                db = db,
                uri = targetUri,
                openOutputStream = { _, _ -> null },
                deleteDocument = { _, uri ->
                    deletedUris += uri
                    true
                },
            )
        }.exceptionOrNull()

        assertTrue("Destino indisponível deve propagar erro", unavailableFailure is IllegalStateException)
        // Nothing was truncated: an existing backup chosen for replacement must survive.
        assertEquals(emptyList<Uri>(), deletedUris)
        assertEquals(tempsBefore, stagedTempFiles())

        val openFailure = runCatching {
            exportBackupToUri(
                context = context,
                db = db,
                uri = targetUri,
                openOutputStream = { _, _ -> throw IllegalStateException("falha ao abrir destino") },
                deleteDocument = { _, uri ->
                    deletedUris += uri
                    true
                },
            )
        }.exceptionOrNull()
        assertTrue("Falha antes de abrir o destino deve propagar", openFailure is IllegalStateException)
        assertEquals(emptyList<Uri>(), deletedUris)
        assertEquals(tempsBefore, stagedTempFiles())

        val destinationOom = runCatching {
            exportBackupToUri(
                context = context,
                db = db,
                uri = targetUri,
                openOutputStream = { _, _ ->
                    object : OutputStream() {
                        override fun write(b: Int) {
                            throw OutOfMemoryError("heap esgotado ao escrever destino")
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            throw OutOfMemoryError("heap esgotado ao escrever destino")
                        }
                    }
                },
                deleteDocument = { _, uri ->
                    deletedUris += uri
                    true
                },
            )
        }.exceptionOrNull()
        assertTrue("OutOfMemoryError ao escrever no destino já truncado deve propagar para o aviso da UI", destinationOom is OutOfMemoryError)
        assertEquals(listOf(targetUri), deletedUris)
        assertEquals(tempsBefore, stagedTempFiles())
    }

    @Test(timeout = 30_000)
    fun `rotating while the confirmed backup is still being read finishes the restore and returns its result`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        seedBackup(db)
        val backup = JSONObject(LocalDataTransfer(db, context = context).exportJson()).apply {
            getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("name", "Cliente Restaurado")
        }.toString().toByteArray(Charsets.UTF_8)
        var result: RestoreCompletion? = null
        runBlocking {
            launch(Dispatchers.IO) {
                val telaQueGira = this
                result = restoreBackupFromUri(
                    context = context,
                    db = db,
                    uri = Uri.parse("content://barberflow.test/document/restore-giro.json"),
                    openInputStream = { _, _ -> telaQueGira.cancel(); ByteArrayInputStream(backup) },
                    pauseBeforeWrite = {},
                    clearPreferences = {},
                )
            }.join()
        }
        assertEquals(RestoreCompletion.COMPLETE, result)
        assertEquals("Cliente Restaurado", db.dao().client("client")?.name)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test(timeout = 30_000)
    fun `restoreBackupFromUri maps pre-commit OOM to OUT_OF_MEMORY preserving data and post-commit encaixe OOM to PREFERENCES_CLEANUP_PENDING`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targetUri = Uri.parse("content://barberflow.test/document/restore-oom.json")
        try {
            seedBackup(db)
            assertTrue(salvarPermitirEncaixe(context, false))
            assertFalse(permitirEncaixe(context))

            val backupWithEncaixe = JSONObject(LocalDataTransfer(db, context = context).exportJson()).apply {
                getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("name", "Cliente Restaurado")
                put("settings", JSONObject().put("permitirEncaixe", true))
            }
            val backupWithEncaixeBytes = backupWithEncaixe.toString().toByteArray(Charsets.UTF_8)
            val backupWithoutEncaixeBytes = JSONObject(backupWithEncaixe.toString()).apply {
                remove("settings")
            }.toString().toByteArray(Charsets.UTF_8)

            // Lado 1a: OOM ao abrir o arquivo ou durante validação (antes de pausar ou alterar o banco).
            var paused = false
            var cleared = false
            val openOom = runCatching {
                restoreBackupFromUri(
                    context = context,
                    db = db,
                    uri = targetUri,
                    openInputStream = { _, _ -> throw OutOfMemoryError("oom ao abrir arquivo") },
                    pauseBeforeWrite = { paused = true },
                    clearPreferences = { cleared = true },
                )
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull(openOom)
            assertEquals(BackupValidationError.OUT_OF_MEMORY, openOom!!.error)
            assertTrue(openOom.userMessage.contains("Nada foi alterado"))
            assertFalse("OOM na validação não pode pausar o robô", paused)
            assertFalse("OOM na validação não pode limpar preferências", cleared)
            assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
            assertFalse(permitirEncaixe(context))
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Lado 1b: OOM dentro da transação do banco (antes do commit) faz rollback e relata "Nada foi alterado".
            val txOom = runCatching {
                restoreBackupFromUri(
                    context = context,
                    db = db,
                    uri = targetUri,
                    openInputStream = { _, _ -> ByteArrayInputStream(backupWithEncaixeBytes) },
                    pauseBeforeWrite = { paused = true },
                    restoreValidated = { validated ->
                        LocalDataTransfer(db, context = context).restoreValidated(
                            validated = validated,
                            beforeTransactionCommit = { throw OutOfMemoryError("oom na transação") },
                        )
                    },
                    clearPreferences = { cleared = true },
                )
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull(txOom)
            assertEquals(BackupValidationError.OUT_OF_MEMORY, txOom!!.error)
            assertTrue(txOom.userMessage.contains("Nada foi alterado"))
            assertTrue(paused)
            assertFalse("OOM antes do commit não pode limpar preferências", cleared)
            assertEquals("Transação com OOM deve sofrer rollback mantendo os dados antigos", "Pessoa fictícia", db.dao().client("client")?.name)
            assertFalse("Preferência de encaixe não pode mudar após rollback da transação", permitirEncaixe(context))
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Lado 2a: OOM em salvarPermitirEncaixe (DEPOIS do commit) retorna PREFERENCES_CLEANUP_PENDING, nunca "Nada foi alterado".
            val failingEncaixeContext = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                    if (name == "barber_flow_agenda") {
                        throw OutOfMemoryError("oom ao gravar permitirEncaixe")
                    }
                    return super.getSharedPreferences(name, mode)
                }
            }
            var clearedAfterSalvarOom = false
            val afterSalvarOom = restoreBackupFromUri(
                context = failingEncaixeContext,
                db = db,
                uri = targetUri,
                openInputStream = { _, _ -> ByteArrayInputStream(backupWithEncaixeBytes) },
                pauseBeforeWrite = { paused = true },
                clearPreferences = { clearedAfterSalvarOom = true },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, afterSalvarOom)
            assertEquals("Agenda/clientes já foram substituídos no commit", "Cliente Restaurado", db.dao().client("client")?.name)
            assertTrue("clearPreferences ainda deve rodar após OOM em salvarPermitirEncaixe", clearedAfterSalvarOom)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Lado 2b: OOM em limparPermitirEncaixe (backup legado sem settings, DEPOIS do commit) também retorna PREFERENCES_CLEANUP_PENDING.
            db.dao().saveClient(ClientEntity("client", "Antes Legado", "+5511999999999"))
            var clearedAfterLimparOom = false
            val afterLimparOom = restoreBackupFromUri(
                context = failingEncaixeContext,
                db = db,
                uri = targetUri,
                openInputStream = { _, _ -> ByteArrayInputStream(backupWithoutEncaixeBytes) },
                pauseBeforeWrite = { paused = true },
                clearPreferences = { clearedAfterLimparOom = true },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, afterLimparOom)
            assertEquals("Cliente Restaurado", db.dao().client("client")?.name)
            assertTrue("clearPreferences ainda deve rodar após OOM em limparPermitirEncaixe", clearedAfterLimparOom)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Lado 2c: OOM em clearPreferences (DEPOIS do commit) continua retornando PREFERENCES_CLEANUP_PENDING.
            db.dao().saveClient(ClientEntity("client", "Antes Clear", "+5511999999999"))
            val afterClearOom = restoreBackupFromUri(
                context = context,
                db = db,
                uri = targetUri,
                openInputStream = { _, _ -> ByteArrayInputStream(backupWithEncaixeBytes) },
                pauseBeforeWrite = { paused = true },
                clearPreferences = { throw OutOfMemoryError("oom ao limpar messaging_safety") },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, afterClearOom)
            assertEquals("Cliente Restaurado", db.dao().client("client")?.name)
            assertTrue("salvarPermitirEncaixe já concluiu antes de clearPreferences falhar", permitirEncaixe(context))
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        } finally {
            limparPermitirEncaixe(context)
        }
    }

    @Test(timeout = 60_000)
    fun `backup with 15000 appointments and 50000 outbox rows exports validates as restorable and restores everything`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backupFile = File(context.cacheDir, "barber-flow-2y-${System.nanoTime()}.json")
        try {
            val baseEpochMs = Instant.parse("2025-01-01T08:00:00Z").toEpochMilli()
            db.withTransaction {
                db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, true))
                db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", true))
                db.dao().saveClient(ClientEntity("client", "Cliente Fiel", "+5511999999999"))
                db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
                db.dao().saveTimeBlock(TimeBlockEntity("block", "barber", 5000L, 8000L, "Folga"))
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
                val writable = db.openHelper.writableDatabase
                writable.compileStatement(
                    "INSERT INTO appointments (id, clientId, professionalId, serviceId, startsAtEpochMs, endsAtEpochMs, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
                ).use { stmt ->
                    for (i in 0 until 15_000) {
                        val start = baseEpochMs + i.toLong() * 1_800_000L
                        stmt.bindString(1, "a$i")
                        stmt.bindString(2, "client")
                        stmt.bindString(3, "barber")
                        stmt.bindString(4, "cut")
                        stmt.bindLong(5, start)
                        stmt.bindLong(6, start + 1_800_000L)
                        stmt.bindString(7, "CONFIRMED")
                        stmt.executeInsert()
                    }
                }
                writable.compileStatement(
                    "INSERT INTO outbox (id, conversationId, body, deduplicationKey, state, attempts, nextAttemptAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
                ).use { stmt ->
                    for (i in 0 until 50_000) {
                        stmt.bindString(1, "o$i")
                        stmt.bindString(2, "chat")
                        stmt.bindString(3, "ok")
                        stmt.bindString(4, "k$i")
                        stmt.bindString(5, "SENT")
                        stmt.bindLong(6, 1L)
                        stmt.bindLong(7, 0L)
                        stmt.executeInsert()
                    }
                }
            }

            val transfer = LocalDataTransfer(db)
            val summary = FileOutputStream(backupFile).use { output ->
                transfer.exportToStream(output)
            }
            assertTrue("Cópia de 15k agendamentos + 50k outbox deve ser restaurável", summary.supportsRestore)
            assertEquals(15_006L, summary.restorableRecordCount)
            assertEquals(backupFile.length(), summary.byteCount)
            assertTrue("Tamanho deve ficar abaixo de 25 MB; veio ${summary.byteCount}", summary.byteCount <= LocalDataTransfer.MAX_RESTORE_BYTES.toLong())

            transfer.erase()
            assertEquals(0, countTableRows(db, "appointments"))
            assertEquals(0, countTableRows(db, "outbox"))

            val validated = FileInputStream(backupFile).use { input ->
                transfer.validateBackupStream(input)
            }
            transfer.restoreValidated(validated)

            assertEquals(15_000, countTableRows(db, "appointments"))
            assertEquals(0, countTableRows(db, "outbox"))
            assertEquals(baseEpochMs, db.dao().appointment("a0")?.startsAtEpochMs)
            assertEquals(baseEpochMs + 14_999L * 1_800_000L, db.dao().appointment("a14999")?.startsAtEpochMs)
            assertEquals("Cliente Fiel", db.dao().client("client")?.name)
            assertEquals(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"), db.dao().settingsValue())
        } finally {
            backupFile.delete()
        }
    }

    @Test(timeout = 60_000)
    fun `export of a shop with years of robot replies stays restorable`() = withDatabase { sourceDb ->
        val outboxRows = 10_000
        val replyParagraph = "Olá! Seu horário foi confirmado no Salão Exemplo.\n" +
            "Dia: quarta-feira, 16/09 às 14:30 · Serviço: Corte + Barba · Profissional: Rafael · Valor: R$ 55,00.\n" +
            "Se precisar mudar, responda menu e escolha 2 para remarcar ou cancelar.\n"
        val replyBody = replyParagraph.repeat(12)
        val rawOutboxBytes = outboxRows.toLong() * replyBody.toByteArray(Charsets.UTF_8).size.toLong()
        assertTrue(
            "Os textos da outbox sozinhos já devem ultrapassar o limite de 25 MB; veio $rawOutboxBytes",
            rawOutboxBytes > LocalDataTransfer.MAX_RESTORE_BYTES.toLong(),
        )

        val conversationId = "wa:" + "1".repeat(64)
        val auditRows = 100
        seedBackup(sourceDb)
        sourceDb.withTransaction {
            sourceDb.dao().saveClient(ClientEntity("client-2", "Carlos Silva", "+5511988888888"))
            sourceDb.dao().insertAppointment(
                AppointmentEntity("booking-2", "client-2", "barber", "cut", 3_000_000L, 4_800_000L, "CONFIRMED"),
            )
            val writable = sourceDb.openHelper.writableDatabase
            writable.compileStatement(
                "INSERT INTO outbox (id, conversationId, body, deduplicationKey, state, attempts, nextAttemptAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
            ).use { stmt ->
                for (i in 0 until outboxRows) {
                    stmt.bindString(1, "reply:ev-$i")
                    stmt.bindString(2, conversationId)
                    stmt.bindString(3, replyBody)
                    stmt.bindString(4, "reply:ev-$i")
                    stmt.bindString(5, "SENT")
                    stmt.bindLong(6, 1L)
                    stmt.bindLong(7, 0L)
                    stmt.executeInsert()
                }
            }
            for (i in 0 until auditRows) {
                sourceDb.dao().insertAuditEvent(
                    AuditEventEntity("audit-$i", "BOOKED", "booking", 1_000L + i),
                )
            }
        }
        assertEquals(outboxRows, countTableRows(sourceDb, "outbox"))
        assertEquals(auditRows, countTableRows(sourceDb, "local_audit_events"))

        val out = ByteArrayOutputStream()
        val summary = LocalDataTransfer(sourceDb).exportToStream(out)
        assertTrue("Cópia com anos de respostas do robô deve continuar restaurável", summary.supportsRestore)
        assertTrue(
            "Tamanho da cópia deve ficar abaixo de 25 MB; veio ${summary.byteCount}",
            summary.byteCount < LocalDataTransfer.MAX_RESTORE_BYTES.toLong(),
        )
        assertEquals("Exportar não pode apagar linhas da outbox no banco local", outboxRows, countTableRows(sourceDb, "outbox"))
        assertEquals("Exportar não pode apagar linhas de local_audit_events no banco local", auditRows, countTableRows(sourceDb, "local_audit_events"))

        val exportedBytes = out.toByteArray()
        assertEquals(exportedBytes.size.toLong(), summary.byteCount)
        val tables = JSONObject(String(exportedBytes, Charsets.UTF_8)).getJSONObject("tables")
        assertTrue("A chave outbox deve permanecer presente no JSON", tables.has("outbox"))
        assertEquals(0, tables.getJSONArray("outbox").length())
        assertTrue("A chave local_audit_events deve permanecer presente no JSON", tables.has("local_audit_events"))
        assertEquals(0, tables.getJSONArray("local_audit_events").length())

        val freshDb = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            assertEquals(0, countTableRows(freshDb, "clients"))
            assertEquals(0, countTableRows(freshDb, "appointments"))
            LocalDataTransfer(freshDb).restoreStream(ByteArrayInputStream(exportedBytes))

            assertEquals(2, freshDb.dao().clients().first().size)
            assertEquals("Pessoa fictícia", freshDb.dao().client("client")?.name)
            assertEquals("Carlos Silva", freshDb.dao().client("client-2")?.name)
            assertEquals(2, freshDb.dao().appointments().first().size)
            assertEquals(
                AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"),
                freshDb.dao().appointment("booking"),
            )
            assertEquals(
                AppointmentEntity("booking-2", "client-2", "barber", "cut", 3_000_000L, 4_800_000L, "CONFIRMED"),
                freshDb.dao().appointment("booking-2"),
            )
            assertEquals(0, countTableRows(freshDb, "outbox"))
            assertEquals(0, countTableRows(freshDb, "local_audit_events"))
        } finally {
            freshDb.close()
        }
    }

    @Test(timeout = 60_000)
    fun `discarded tables do not count toward restorable record limit in export or restore`() = withDatabase { db ->
        seedBackup(db)
        db.withTransaction {
            db.dao().enqueue(OutboxEntity("o1", "chat", "Msg", "k1"))
            db.dao().saveConversation(ConversationSessionEntity("chat", "client", "CONFIRM", "cut", "barber", null, null, false, 1L, "bk"))
            db.dao().insertReminder(ReminderEntity("r1", "booking", 2000L, "PENDING", "rk1"))
            db.dao().insertAuditEvent(AuditEventEntity("au1", "BOOKED", "booking", 1000L))
            db.menus().save(ConversationMenuEntity("chat", "SERVICE", "{}", 1000L))
            db.templates().save(MessageTemplateEntity("greeting", "Oi"))
            db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 4L))
        }

        val transfer = LocalDataTransfer(db)
        val out = ByteArrayOutputStream()
        val summary = transfer.exportToStream(out)
        // seedBackup grava exatamente 7 linhas em tabelas restauráveis (1 por tabela obrigatória).
        assertEquals(7L, summary.restorableRecordCount)
        assertTrue(summary.supportsRestore)

        // Mesmo com 65.000 linhas em tabelas descartadas (acima do limite de 60.000), a cópia continua válida e restaura tudo.
        val baseJson = out.toString("UTF-8")
        for (discardedTable in listOf("outbox", "conversation_sessions", "local_audit_events", "reminders", "conversation_menus", "message_templates")) {
            val withManyDiscarded = buildBackupWithManyDiscardedRows(baseJson, discardedTable, LocalDataTransfer.MAX_RESTORE_RECORDS + 5_000)
            transfer.erase()
            transfer.restoreStream(ByteArrayInputStream(withManyDiscarded.toByteArray(Charsets.UTF_8)))
            assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
            assertNotNull(db.dao().appointment("booking"))
            assertEquals(0, countTableRows(db, discardedTable))
        }
    }

    @Test(timeout = 30_000)
    fun `legacy 0_5_5 JSONObject backup fixture restores cleanly and new export stays readable by JSONObject`() = withDatabase { db ->
        // Fixture no formato exato de JSONObject.toString(2) da 0.5.5 (com barra escapada e sem campo settings).
        // Usa v11 porque a cópia representa o formato anterior à tabela professional_services (criada na v12 do Salão).
        val legacyFixture = """
            {
              "application": "Salão em Dia",
              "databaseVersion": 11,
              "exportedAt": "2026-09-16T12:00:00Z",
              "tables": {
                "services": [
                  {"id": "cut", "name": "Corte", "durationMinutes": 30, "priceCents": 3500, "active": 1}
                ],
                "professionals": [
                  {"id": "barber", "name": "Rafael", "active": 1}
                ],
                "clients": [
                  {"id": "client", "name": "Carlos", "phone": "+5534999990000", "source": null, "nameConfirmed": 1}
                ],
                "working_hours": [
                  {"id": "wh1", "professionalId": "barber", "dayOfWeek": 1, "startMinute": 540, "endMinute": 1080}
                ],
                "time_blocks": [],
                "appointments": [
                  {"id": "a1", "clientId": "client", "professionalId": "barber", "serviceId": "cut", "startsAtEpochMs": 1000, "endsAtEpochMs": 1801000, "status": "CONFIRMED"}
                ],
                "bot_settings": [
                  {"singleton": 1, "paused": 0, "timezone": "America\/Sao_Paulo"}
                ],
                "conversation_sessions": [
                  {"conversationId": "c1", "clientId": "client", "step": "CONFIRM", "paused": 0, "updatedAt": 1, "bookingKey": "k"}
                ],
                "outbox": [
                  {"id": "o1", "conversationId": "c1", "body": "Oi", "deduplicationKey": "d1", "state": "SENT", "attempts": 1, "nextAttemptAt": 0}
                ],
                "messaging_bindings": [],
                "conversation_preferences": [],
                "conversation_metrics": [
                  {"source": "operational", "started": 2, "completed": 1, "failed": 0, "human": 0}
                ],
                "reminders": [],
                "local_audit_events": [
                  {"id": "e1", "kind": "BOOKED", "appointmentId": "a1", "occurredAt": 1000}
                ],
                "conversation_menus": [],
                "message_templates": []
              }
            }
        """.trimIndent()

        val transfer = LocalDataTransfer(db)
        transfer.restoreStream(ByteArrayInputStream(legacyFixture.toByteArray(Charsets.UTF_8)))
        assertEquals("Carlos", db.dao().client("client")?.name)
        assertEquals("Corte", db.dao().service("cut")?.name)
        assertEquals(3500L, db.dao().appointment("a1")?.priceCents)
        assertEquals(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"), db.dao().settingsValue())
        assertEquals(0, countTableRows(db, "outbox"))
        assertEquals(0, countTableRows(db, "local_audit_events"))

        // Cópia produzida pelo novo JsonWriter mantém exatamente a estrutura lida pelo JSONObject da 0.5.5.
        val exported = transfer.exportJson()
        val parsed = JSONObject(exported)
        assertEquals("Salão em Dia", parsed.getString("application"))
        assertEquals(18, parsed.getInt("databaseVersion"))
        assertTrue(parsed.getString("exportedAt").isNotBlank())
        val tables = parsed.getJSONObject("tables")
        // Salão: 16 tabelas do Barber Flow + professional_services.
        assertEquals(17, tables.length())
        // Cópia antiga sem a tabela de vínculos: a profissional continua fazendo o serviço que já fazia.
        val links = tables.getJSONArray("professional_services")
        assertEquals(1, links.length())
        assertEquals("barber", links.getJSONObject(0).getString("professionalId"))
        assertEquals("cut", links.getJSONObject(0).getString("serviceId"))
        assertEquals("Carlos", tables.getJSONArray("clients").getJSONObject(0).getString("name"))
        assertTrue(tables.getJSONArray("clients").getJSONObject(0).isNull("source"))
        assertEquals(3500L, tables.getJSONArray("services").getJSONObject(0).getLong("priceCents"))
    }

    @Test(timeout = 30_000)
    fun `streaming validation rejects backup above 25 MB and converts OutOfMemoryError into clear message`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val snapshotBefore = JSONObject(transfer.exportJson()).getJSONObject("tables").toString()

        // 1) Stream sintético válido do Salão em Dia que ultrapassa 25 MB sem precisar alocar 25 MB em RAM.
        val prefix = """{"application":"Salão em Dia","databaseVersion":12,"exportedAt":"2026-09-16T12:00:00Z","tables":{"outbox":[""".toByteArray(Charsets.UTF_8)
        val chunk = """{"id":"o","body":"${"x".repeat(4000)}"},""".toByteArray(Charsets.UTF_8)
        val oversizedStream = object : InputStream() {
            private var emitted = 0L
            private var prefixPos = 0
            private var chunkPos = 0

            override fun read(): Int {
                val single = ByteArray(1)
                val count = read(single, 0, 1)
                return if (count == -1) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (emitted > LocalDataTransfer.MAX_RESTORE_BYTES.toLong() + 1024L) return -1
                if (prefixPos < prefix.size) {
                    val n = minOf(len, prefix.size - prefixPos)
                    System.arraycopy(prefix, prefixPos, b, off, n)
                    prefixPos += n
                    emitted += n
                    return n
                }
                val n = minOf(len, chunk.size - chunkPos)
                System.arraycopy(chunk, chunkPos, b, off, n)
                chunkPos = (chunkPos + n) % chunk.size
                emitted += n
                return n
            }
        }
        val sizeError = runCatching { transfer.validateBackupStream(oversizedStream) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(sizeError)
        assertEquals(BackupValidationError.FILE_TOO_LARGE, sizeError!!.error)
        assertEquals("Arquivo grande demais para restaurar (limite de 25 MB).", sizeError.userMessage)

        // 2) OutOfMemoryError no stream de restauração vira BackupValidationException clara sem derrubar o app.
        val oomStream = object : InputStream() {
            override fun read(): Int = throw OutOfMemoryError("simulated OOM")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw OutOfMemoryError("simulated OOM")
        }
        val oomError = runCatching { transfer.validateBackupStream(oomStream) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(oomError)
        assertEquals(BackupValidationError.OUT_OF_MEMORY, oomError!!.error)
        assertTrue(oomError.userMessage.contains("memória", ignoreCase = true))
        assertTrue(oomError.userMessage.contains("Nada foi alterado"))

        val readOomError = runCatching { LocalDataTransfer.readBackupStream(oomStream) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(readOomError)
        assertEquals(BackupValidationError.OUT_OF_MEMORY, readOomError!!.error)

        // 3) Mensagem de OOM na exportação é clara e distinta do erro genérico.
        assertEquals(EXPORT_OUT_OF_MEMORY_MESSAGE, exportBackupFailureMessage(OutOfMemoryError("oom")))
        assertEquals(EXPORT_ERROR_MESSAGE, exportBackupFailureMessage(IOException("disk")))

        // Nenhum dado local foi tocado.
        assertEquals(snapshotBefore, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `eraseAllLocalData waits for active processing lock before pausing erasing db and clearing MessagingSettings`() = withDatabase { db ->
        withTimeout(15_000) {
            seedBackup(db)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val messaging = MessagingSettings(context)
            val prefs = context.applicationContext.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            val chatId = "wa:" + "a".repeat(64)
            try {
                messaging.clearLocalData()
                messaging.operationalEnabled = true
                messaging.paused = false
                assertTrue(messaging.claimOperationalReply(chatId, 100_000L, generation = 1L))
                assertTrue(prefs.all.isNotEmpty())

                // Simula um lote operacional do robô ainda segurando o processingMutex.
                DataMaintenanceLock.processingMutex.lock()
                val eraseJob = async(Dispatchers.IO) {
                    eraseAllLocalData(
                        pauseBeforeWrite = { messaging.paused = true },
                        erase = { LocalDataTransfer(db).erase(context) },
                        clearPreferences = { messaging.clearLocalData() },
                    )
                }
                try {
                    var tries = 0
                    while (!DataMaintenanceLock.isMaintenanceActive && tries++ < 400) {
                        Thread.sleep(5)
                    }
                    assertTrue("Manutenção deve aguardar o mutex de processamento", DataMaintenanceLock.isMaintenanceActive)
                    // Enquanto o processamento segura o lock, MessagingSettings e banco não podem ter sido apagados.
                    assertTrue("clearLocalData não pode rodar fora/antes da trava", messaging.operationalEnabled)
                    assertFalse("pausa só ocorre após adquirir o lock de manutenção", messaging.paused)
                    assertNotNull(db.dao().client("client"))

                    // Lote em andamento finaliza e grava chaves em messaging_safety antes de liberar o lock.
                    assertTrue(messaging.claimOperationalReply(chatId, 101_000L, generation = 1L))
                    messaging.recordOperationalResult(SendResult.Sent)
                } finally {
                    DataMaintenanceLock.processingMutex.unlock()
                }

                assertEquals(RestoreCompletion.COMPLETE, eraseJob.await())
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
                assertNull(db.dao().client("client"))
                assertNull(db.dao().appointment("booking"))
                assertTrue("messaging_safety não pode manter sobras após apagar tudo; tinha: ${prefs.all.keys}", prefs.all.isEmpty())
                assertTrue(messaging.paused)
                assertFalse(messaging.operationalEnabled)
            } finally {
                messaging.clearLocalData()
            }
        }
    }

    @Test(timeout = 30_000)
    fun `eraseAllLocalData preserves MessagingSettings on database failure and reports cleanup pending if clear fails after erase`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val messaging = MessagingSettings(context)
        try {
            messaging.clearLocalData()
            messaging.operationalEnabled = true
            messaging.paused = false

            // 1) Se o banco falhar, clearLocalData não roda e o consentimento permanece preservado (robô pausado).
            val dbFailure = runCatching {
                eraseAllLocalData(
                    pauseBeforeWrite = { messaging.paused = true },
                    erase = { throw IllegalStateException("sqlite failure") },
                    clearPreferences = { messaging.clearLocalData() },
                )
            }.exceptionOrNull()
            assertTrue(dbFailure is IllegalStateException)
            assertTrue("Consentimento em MessagingSettings não pode ser apagado quando erase falha", messaging.operationalEnabled)
            assertTrue("Automação deve ficar pausada antes de tentar apagar o banco", messaging.paused)
            assertNotNull(db.dao().client("client"))
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // 2) Se o banco apagar com sucesso mas clearPreferences falhar, retorna PREFERENCES_CLEANUP_PENDING sem alegar rollback.
            val partial = eraseAllLocalData(
                pauseBeforeWrite = { messaging.paused = true },
                erase = { LocalDataTransfer(db).erase(context) },
                clearPreferences = { error("prefs write failed") },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, partial)
            assertNull(db.dao().client("client"))
            assertTrue(messaging.paused)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        } finally {
            messaging.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `caca G5 - an Error that is not OOM after the commit is a pending cleanup and still resets the robot memory`() = withDatabase { db ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failingEncaixeContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                if (name == "barber_flow_agenda") throw AssertionError("falha de plataforma ao gravar permitirEncaixe")
                return super.getSharedPreferences(name, mode)
            }
        }
        val resets = java.util.concurrent.atomic.AtomicInteger(0)
        val hook: () -> Unit = { resets.incrementAndGet() }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            seedBackup(db)
            val backup = JSONObject(LocalDataTransfer(db, context = context).exportJson()).apply {
                getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("name", "Cliente Restaurado")
                put("settings", JSONObject().put("permitirEncaixe", true))
            }.toString().toByteArray(Charsets.UTF_8)

            // Restaurar: o banco ja foi trocado; um Error (que nao e OOM) ao gravar a preferencia e limpeza pendente, nunca falha
            // "antes de gravar" (isso pularia o reset da memoria do robo e desfaria a pausa com o banco ja trocado).
            val restored = restoreBackupFromUri(
                context = failingEncaixeContext,
                db = db,
                uri = Uri.parse("content://barberflow.test/document/restore-error.json"),
                openInputStream = { _, _ -> ByteArrayInputStream(backup) },
                pauseBeforeWrite = {},
                clearPreferences = {},
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, restored)
            assertEquals("Cliente Restaurado", db.dao().client("client")?.name)
            assertEquals("o banco foi trocado: a memoria do robo e zerada", 1, resets.get())

            // Apagar: mesmo contrato.
            val erased = eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { LocalDataTransfer(db).erase(failingEncaixeContext) },
                clearPreferences = {},
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, erased)
            assertNull(db.dao().client("client"))
            assertEquals(2, resets.get())
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
            limparPermitirEncaixe(context)
        }
    }

    @Test(timeout = 30_000)
    fun `backup exports and restores appointment priceCents, fills legacy backups from backup service price, and rejects invalid values`() = withDatabase { db ->
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L, true))
        db.dao().saveService(ServiceEntity("free", "Avaliação", 15, 0L, true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Rafael", true))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511900000001"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wh1", "barber", 1, 540, 1080))
        db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
        db.dao().insertAppointment(
            AppointmentEntity("a-old-price", "client", "barber", "cut", 10_000L, 1_810_000L, "CONFIRMED", priceCents = 3500L),
        )
        db.dao().insertAppointment(
            AppointmentEntity("a-zero-price", "client", "barber", "free", 2_000_000L, 2_900_000L, "CONFIRMED", priceCents = 0L),
        )
        db.dao().insertReminder(
            ReminderEntity("r1", "a-old-price", 5_000L, "DONE", "rk-1", appointmentStartsAtEpochMs = 10_000L),
        )

        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val root = JSONObject(exported)
        assertEquals(18, root.getInt("databaseVersion"))
        val exportedAppointments = root.getJSONObject("tables").getJSONArray("appointments")
        val exportedPricesById = (0 until exportedAppointments.length()).associate { i ->
            val row = exportedAppointments.getJSONObject(i)
            row.getString("id") to row.getLong("priceCents")
        }
        assertEquals(3500L, exportedPricesById["a-old-price"])
        assertEquals(0L, exportedPricesById["a-zero-price"])
        assertEquals(
            10_000L,
            root.getJSONObject("tables").getJSONArray("reminders").getJSONObject(0).getLong("appointmentStartsAtEpochMs"),
        )

        // 1) Roundtrip preserva o preço guardado (3500) mesmo com serviço custando 5000.
        transfer.erase()
        transfer.restoreJson(exported)
        assertEquals(3500L, db.dao().appointment("a-old-price")?.priceCents)
        assertEquals(0L, db.dao().appointment("a-zero-price")?.priceCents)
        assertEquals(5000L, db.dao().service("cut")?.priceCents)

        // 2) Cópia v13 (0.5.5) sem priceCents (e com appointments ANTES de services no JSON) preenche do serviço da própria cópia.
        val legacyAppointmentsFirst = """
            {
              "application": "Salão em Dia",
              "databaseVersion": 13,
              "exportedAt": "2026-09-16T12:00:00Z",
              "tables": {
                "appointments": [
                  {"id": "leg-cut", "clientId": "client", "professionalId": "barber", "serviceId": "cut", "startsAtEpochMs": 10000, "endsAtEpochMs": 1810000, "status": "CONFIRMED"},
                  {"id": "leg-free", "clientId": "client", "professionalId": "barber", "serviceId": "free", "startsAtEpochMs": 2000000, "endsAtEpochMs": 2900000, "status": "CONFIRMED"}
                ],
                "services": [
                  {"id": "cut", "name": "Corte", "durationMinutes": 30, "priceCents": 4200, "active": 1},
                  {"id": "free", "name": "Avaliação", "durationMinutes": 15, "priceCents": 0, "active": 1}
                ],
                "professionals": [
                  {"id": "barber", "name": "Rafael", "active": 1}
                ],
                "professional_services": [
                  {"professionalId": "barber", "serviceId": "cut"},
                  {"professionalId": "barber", "serviceId": "free"}
                ],
                "clients": [
                  {"id": "client", "name": "Pessoa fictícia", "phone": "+5511900000001"}
                ],
                "working_hours": [],
                "time_blocks": [],
                "bot_settings": [
                  {"singleton": 1, "paused": 1, "timezone": "America/Sao_Paulo"}
                ]
              }
            }
        """.trimIndent()
        transfer.restoreJson(legacyAppointmentsFirst)
        assertEquals(4200L, db.dao().appointment("leg-cut")?.priceCents)
        assertEquals(0L, db.dao().appointment("leg-free")?.priceCents)

        // 3) Validação estrita rejeita priceCents negativo, texto ou decimal sem alterar o banco.
        for (badPrice in listOf<Any>(-1, "3500", 35.5, true)) {
            val mutated = JSONObject(exported)
            mutated.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).put("priceCents", badPrice)
            assertRejectedPreservingData(db, mutated.toString())
        }
    }

    @Test(timeout = 30_000)
    fun `backup exports and restores appointment priceFrozen, defaults legacy backups to false, and rejects invalid values`() = withDatabase { db ->
        db.dao().saveService(ServiceEntity("free", "Avaliação", 30, 5000L, true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Rafael", true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "free"))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511900000001"))
        db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
        db.dao().insertAppointment(
            AppointmentEntity("a-frozen-zero", "client", "barber", "free", 10_000L, 1_810_000L, "CONFIRMED", priceCents = 0L, priceFrozen = true),
        )
        db.dao().insertAppointment(
            AppointmentEntity("a-legacy-zero", "client", "barber", "free", 2_000_000L, 3_800_000L, "CONFIRMED", priceCents = 0L, priceFrozen = false),
        )

        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val root = JSONObject(exported)
        assertEquals(18, root.getInt("databaseVersion"))
        val exportedAppointments = root.getJSONObject("tables").getJSONArray("appointments")
        val exportedFrozenById = (0 until exportedAppointments.length()).associate { i ->
            val row = exportedAppointments.getJSONObject(i)
            row.getString("id") to row.getInt("priceFrozen")
        }
        assertEquals(1, exportedFrozenById["a-frozen-zero"])
        assertEquals(0, exportedFrozenById["a-legacy-zero"])

        // 1) Roundtrip preserva priceFrozen = true com priceCents = 0 mesmo após reajuste do serviço para R$ 50.
        transfer.erase()
        transfer.restoreJson(exported)
        val restoredFrozen = requireNotNull(db.dao().appointment("a-frozen-zero"))
        val restoredLegacy = requireNotNull(db.dao().appointment("a-legacy-zero"))
        assertTrue(restoredFrozen.priceFrozen)
        assertEquals(0L, restoredFrozen.priceCents)
        assertEquals(0L, effectivePriceCents(restoredFrozen, db.dao().service("free")))
        assertFalse(restoredLegacy.priceFrozen)
        assertEquals(0L, restoredLegacy.priceCents)
        assertEquals(5000L, effectivePriceCents(restoredLegacy, db.dao().service("free")))

        // 2) Cópia v15 sem priceFrozen continua aceita e assume priceFrozen = false.
        val legacyV15 = JSONObject(exported).put("databaseVersion", 15)
        val legacyRows = legacyV15.getJSONObject("tables").getJSONArray("appointments")
        for (i in 0 until legacyRows.length()) {
            legacyRows.getJSONObject(i).remove("priceFrozen")
        }
        transfer.restoreJson(legacyV15.toString())
        assertFalse(requireNotNull(db.dao().appointment("a-frozen-zero")).priceFrozen)
        assertFalse(requireNotNull(db.dao().appointment("a-legacy-zero")).priceFrozen)

        // 3) Validação estrita rejeita priceFrozen inválido e priceFrozen=true sem priceCents.
        for (badFlag in listOf<Any>("true", 2, -1, 1.5)) {
            val mutated = JSONObject(exported)
            mutated.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).put("priceFrozen", badFlag)
            assertRejectedPreservingData(db, mutated.toString())
        }
        val missingPriceWhenFrozen = JSONObject(exported)
        val firstAppointment = missingPriceWhenFrozen.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0)
        firstAppointment.put("priceFrozen", 1)
        firstAppointment.remove("priceCents")
        assertRejectedPreservingData(db, missingPriceWhenFrozen.toString())
    }

    @Test(timeout = 30_000)
    fun `export carries pausedAt and restore restarts the hour only for expiring pauses`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveClient(ClientEntity("c2", "Carlos", ""))
        db.dao().saveClient(ClientEntity("c3", "Bloqueado", ""))
        db.dao().saveClient(ClientEntity("c4", "Permanente", ""))
        val permanentChat = "wa:" + "4".repeat(64)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(permanentChat, "Permanente", "c4", paused = true, lastSeenAt = 400L, pausedAt = 0L),
        )
        val pausedChat = "wa:" + "1".repeat(64)
        val activeChat = "wa:" + "2".repeat(64)
        val blockedChat = "wa:" + "3".repeat(64)
        db.dao().saveMessagingBinding(
            // 10 minutos antes da cópia (exportNow abaixo): ainda é uma pausa de 1 hora em andamento.
            MessagingBindingEntity(pausedChat, "Pausada", "client", paused = true, lastSeenAt = 100L, pausedAt = 1_699_999_400_000L),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(activeChat, "Ativa", "c2", paused = false, lastSeenAt = 200L, pausedAt = 0L),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(blockedChat, "Bloqueada", "c3", paused = true, lastSeenAt = 300L, blocked = true, pausedAt = 0L),
        )

        val exportNow = 1_700_000_000_000L
        val restoreNow = 1_700_050_000_000L
        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val root = JSONObject(exported)
        assertEquals(18, root.getInt("databaseVersion"))
        val exportedBindings = root.getJSONObject("tables").getJSONArray("messaging_bindings")
        assertTrue(exportedBindings.length() >= 3)
        for (i in 0 until exportedBindings.length()) {
            assertTrue("pausedAt entra no arquivo de cópia", exportedBindings.getJSONObject(i).has("pausedAt"))
        }

        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(exported)

        val restoredPaused = requireNotNull(db.dao().messagingBinding(pausedChat))
        assertTrue(restoredPaused.paused)
        assertFalse(restoredPaused.blocked)
        assertEquals(restoreNow, restoredPaused.pausedAt)

        val restoredActive = requireNotNull(db.dao().messagingBinding(activeChat))
        assertFalse(restoredActive.paused)
        assertFalse(restoredActive.blocked)
        assertEquals(0L, restoredActive.pausedAt)

        val restoredBlocked = requireNotNull(db.dao().messagingBinding(blockedChat))
        assertTrue(restoredBlocked.paused)
        assertTrue(restoredBlocked.blocked)
        assertEquals(0L, restoredBlocked.pausedAt)

        // Pausa que só sai com "Devolver" continua sem prazo depois de restaurar.
        val restoredPermanent = requireNotNull(db.dao().messagingBinding(permanentChat))
        assertTrue(restoredPermanent.paused)
        assertEquals(0L, restoredPermanent.pausedAt)

        // Cópia antiga (sem o campo): pausa vira de 1 hora a partir da restauração, como na atualização do app.
        val oldStyle = JSONObject(exported)
        val oldBindings = oldStyle.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until oldBindings.length()) oldBindings.getJSONObject(i).remove("pausedAt")
        val laterRestore = 1_700_090_000_000L
        val oldTransfer = LocalDataTransfer(db, now = { laterRestore })
        oldTransfer.erase()
        oldTransfer.restoreJson(oldStyle.toString())
        assertEquals(laterRestore, requireNotNull(db.dao().messagingBinding(permanentChat)).pausedAt)
        assertEquals(laterRestore, requireNotNull(db.dao().messagingBinding(pausedChat)).pausedAt)
        assertEquals(0L, requireNotNull(db.dao().messagingBinding(blockedChat)).pausedAt)
    }

    @Test(timeout = 30_000)
    fun `restore preserves recognition for owner-only conversation with pre-block marker after one hour and auto-resume`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 5 * 60_000L
        val restoreNow = exportNow + 5 * 60_000L
        val afterOneHour = restoreNow + PAUSE_AUTO_RESUME_MS + 60_000L
        val chatDirect = "wa:" + "1".repeat(64)
        val chatAfterAudio = "wa:" + "2".repeat(64)

        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveClient(
            ClientEntity("renan", "Renan Moura", "34 99411-2201", source = encodeOrigem(OrigemCliente.Contatos("Renan Moura"))),
        )
        val markerDirect = preBlockId("lookup-renan")
        val markerAfterAudio = preBlockId("lookup-tomas")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(markerDirect, "Renan Moura", "renan", paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(markerAfterAudio, "Tomás Viana", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )

        val fake = FakeMessagingAdapter()
        // A dona fala primeiro nas duas conversas (nascem sem cliente, pausadas, automationSince = 0, lastProcessedAt = 0).
        OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
            OperationalBatch(
                chatDirect,
                OperationalIdentitySource.SHORTCUT,
                "Renan Moura",
                listOf(OperationalEvent("own-direct", "Já te respondo", t0, own = true)),
            ),
        )
        OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
            OperationalBatch(
                chatAfterAudio,
                OperationalIdentitySource.SHORTCUT,
                "Conversa",
                listOf(OperationalEvent("own-audio", "Já te respondo", t0, own = true)),
            ),
        )
        assertTrue(ehConversaDaDonaSemCliente(requireNotNull(db.dao().messagingBinding(chatDirect))))
        assertTrue(ehConversaDaDonaSemCliente(requireNotNull(db.dao().messagingBinding(chatAfterAudio))))

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        val restoredDirect = requireNotNull(db.dao().messagingBinding(chatDirect))
        assertEquals(restoreNow, restoredDirect.automationSince)
        assertEquals(restoreNow, restoredDirect.pausedAt)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chatDirect, restoreNow)))
        assertTrue(ehConversaReconhecivel(db, restoredDirect))

        // 1) Passada 1 hora da restauração, primeira mensagem do pré-bloqueado nasce bloqueada e o robô não responde.
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                OperationalBatch(
                    chatDirect,
                    OperationalIdentitySource.SHORTCUT,
                    "Renan Moura",
                    listOf(OperationalEvent("msg-direct", "Oi, tem horário?", afterOneHour, own = false)),
                ),
            ),
        )
        val blockedDirect = requireNotNull(db.dao().messagingBinding(chatDirect))
        assertTrue(blockedDirect.blocked)
        assertTrue(blockedDirect.paused)
        assertEquals(0L, blockedDirect.pausedAt)
        assertEquals("renan", blockedDirect.clientId)
        assertFalse(isContactPreBlock(blockedDirect))
        assertNull("marcador consumido", db.dao().messagingBinding(markerDirect))
        assertTrue("robô não responde bloqueado", fake.sent.isEmpty())
        assertEquals(1, db.dao().clients().first().size)

        // 2) Passada 1 hora, áudio com rótulo genérico dispara autoResumeIfExpired (muda geração) mantendo a marca;
        //    no texto seguinte com o nome real, o bloqueio ainda é aplicado.
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                OperationalBatch(
                    chatAfterAudio,
                    OperationalIdentitySource.SHORTCUT,
                    "Conversa",
                    listOf(OperationalEvent("aud-1h", "Mensagem de voz", afterOneHour, own = false, media = true)),
                ),
            ),
        )
        val resumedAudio = requireNotNull(db.dao().messagingBinding(chatAfterAudio))
        assertFalse(resumedAudio.paused)
        assertTrue("autoResume avançou a geração", resumedAudio.automationSince > restoreNow)
        assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chatAfterAudio, resumedAudio.automationSince)))
        assertTrue(ehConversaReconhecivel(db, resumedAudio))

        val afterAudioText = afterOneHour + 5_000L
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { afterAudioText }).process(
                OperationalBatch(
                    chatAfterAudio,
                    OperationalIdentitySource.SHORTCUT,
                    "Tomás Viana",
                    listOf(OperationalEvent("msg-after-audio", "Oi", afterAudioText, own = false)),
                ),
            ),
        )
        val blockedAudio = requireNotNull(db.dao().messagingBinding(chatAfterAudio))
        assertTrue(blockedAudio.blocked)
        assertNull(db.dao().messagingBinding(markerAfterAudio))
        assertTrue("robô continua calado", fake.sent.isEmpty())
        assertEquals(1, db.dao().clients().first().size)
    }

    @Test(timeout = 30_000)
    fun `restore preserves recognition for owner-only conversation with imported contact after one hour and after return to robot`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 5 * 60_000L
        val restoreNow = exportNow + 5 * 60_000L
        val afterOneHour = restoreNow + PAUSE_AUTO_RESUME_MS + 60_000L
        val chatAutoResume = "wa:" + "3".repeat(64)
        val chatReturnToRobot = "wa:" + "4".repeat(64)

        val previousContactsSource = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                    listOf(
                        ContatoCelular(10L, "k-helena", "Helena Prado", listOf(NumeroContato("(34) 99412-8801", null, 2, null))),
                        ContatoCelular(11L, "k-tiago", "Tiago Nogueira", listOf(NumeroContato("(34) 99523-7702", null, 2, null))),
                    ),
                    truncado = false,
                )
            }
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
            db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveClient(
                ClientEntity("helena", "Helena Prado", "34 99412-8801", source = encodeOrigem(OrigemCliente.Contatos("Helena Prado"))),
            )
            db.dao().saveClient(
                ClientEntity("tiago", "Tiago Nogueira", "34 99523-7702", source = encodeOrigem(OrigemCliente.Contatos("Tiago Nogueira"))),
            )

            val fake = FakeMessagingAdapter()
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    chatAutoResume,
                    OperationalIdentitySource.SHORTCUT,
                    "Helena Prado",
                    listOf(OperationalEvent("own-helena", "Já falo com você", t0, own = true)),
                ),
            )
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    chatReturnToRobot,
                    OperationalIdentitySource.SHORTCUT,
                    "Tiago Nogueira",
                    listOf(OperationalEvent("own-tiago", "Já falo com você", t0, own = true)),
                ),
            )
            assertTrue(ehConversaDaDonaSemCliente(requireNotNull(db.dao().messagingBinding(chatAutoResume))))
            assertTrue(ehConversaDaDonaSemCliente(requireNotNull(db.dao().messagingBinding(chatReturnToRobot))))

            val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
            val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
            restoreTransfer.erase()
            restoreTransfer.restoreJson(backup)

            // 1) Passada 1 hora da restauração, primeira mensagem liga ao cliente existente sem duplicar.
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                    OperationalBatch(
                        chatAutoResume,
                        OperationalIdentitySource.SHORTCUT,
                        "Helena Prado",
                        listOf(OperationalEvent("msg-helena", "Oi", afterOneHour, own = false)),
                    ),
                ),
            )
            val linkedHelena = requireNotNull(db.dao().messagingBinding(chatAutoResume))
            assertEquals("helena", linkedHelena.clientId)
            assertFalse(linkedHelena.paused)
            assertEquals("contatos", db.dao().client("helena")?.source)
            assertEquals("sem duplicar cliente", 2, db.dao().clients().first().size)
            assertEquals(1, fake.sent.size)
            assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Helena"))
            assertNotEquals("ASK_NAME", db.dao().conversation(chatAutoResume)?.step)

            // 2) "Devolver ao robô" logo após restaurar avança a geração preservando a marca e sem reprocessar histórico.
            val tReturn = restoreNow + 10_000L
            assertEquals(ReturnToRobotResult.RETURNED, ConversationBindings(db).returnToRobot(chatReturnToRobot, now = tReturn))
            val returnedTiago = requireNotNull(db.dao().messagingBinding(chatReturnToRobot))
            assertFalse(returnedTiago.paused)
            assertEquals(tReturn, returnedTiago.automationSince)
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(chatReturnToRobot, tReturn)))

            // Mensagem anterior ao restore/devolver continua ignorada.
            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { tReturn + 5_000L }).process(
                    OperationalBatch(
                        chatReturnToRobot,
                        OperationalIdentitySource.SHORTCUT,
                        "Tiago Nogueira",
                        listOf(OperationalEvent("msg-tiago-old", "Oi antigo", restoreNow - 1_000L, own = false)),
                    ),
                ),
            )
            assertEquals("histórico anterior não gera resposta", 1, fake.sent.size)

            // Mensagem posterior liga ao cliente existente sem duplicar.
            val tTiagoMsg = tReturn + 10_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { tTiagoMsg }).process(
                    OperationalBatch(
                        chatReturnToRobot,
                        OperationalIdentitySource.SHORTCUT,
                        "Tiago Nogueira",
                        listOf(OperationalEvent("msg-tiago-new", "Oi", tTiagoMsg, own = false)),
                    ),
                ),
            )
            assertEquals("tiago", db.dao().messagingBinding(chatReturnToRobot)?.clientId)
            assertEquals("contatos", db.dao().client("tiago")?.source)
            assertEquals("continua sem duplicar cliente", 2, db.dao().clients().first().size)
            assertEquals(2, fake.sent.size)
            assertTrue("cumprimenta pelo nome: ${fake.sent[1].second}", fake.sent[1].second.contains("Tiago"))
            assertNotEquals("ASK_NAME", db.dao().conversation(chatReturnToRobot)?.step)
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `restore never marks deliberately separated or already returned conversation with positive automationSince`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 5 * 60_000L
        val restoreNow = exportNow + 5 * 60_000L
        val afterOneHour = restoreNow + PAUSE_AUTO_RESUME_MS + 60_000L
        val separatedChat = "wa:" + "5".repeat(64)
        val returnedThenPausedChat = "wa:" + "6".repeat(64)

        val previousContactsSource = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                    listOf(
                        ContatoCelular(20L, "k-davi", "Davi Lemos", listOf(NumeroContato("(34) 99634-6603", null, 2, null))),
                        ContatoCelular(21L, "k-lara", "Lara Rocha", listOf(NumeroContato("(34) 99745-5504", null, 2, null))),
                    ),
                    truncado = false,
                )
            }
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
            db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveClient(
                ClientEntity("davi", "Davi Lemos", "34 99634-6603", source = encodeOrigem(OrigemCliente.Contatos("Davi Lemos"))),
            )
            db.dao().saveClient(
                ClientEntity("lara", "Lara Rocha", "34 99745-5504", source = encodeOrigem(OrigemCliente.Contatos("Lara Rocha"))),
            )

            val fake = FakeMessagingAdapter()
            val bindings = ConversationBindings(db)

            // 1) Conversa separada de propósito e depois pausada pela fala da dona (automationSince > 0, lastProcessedAt = 0).
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    separatedChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Davi Lemos",
                    listOf(OperationalEvent("own-sep-0", "Oi", t0, own = true)),
                ),
            )
            assertTrue(bindings.separate(separatedChat, t0 + 5_000L))
            val tFalaAposSep = t0 + 10_000L
            OperationalMessageProcessor(db, fake, { true }, now = { tFalaAposSep }).process(
                OperationalBatch(
                    separatedChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Conversa",
                    listOf(OperationalEvent("own-sep-1", "Já te respondo", tFalaAposSep, own = true)),
                ),
            )
            val beforeExportSep = requireNotNull(db.dao().messagingBinding(separatedChat))
            assertNull(beforeExportSep.clientId)
            assertTrue(beforeExportSep.paused && beforeExportSep.pausedAt > 0L && beforeExportSep.automationSince > 0L)
            assertFalse(ehConversaDaDonaSemCliente(beforeExportSep))

            // 2) Conversa já devolvida e depois pausada de novo pela fala da dona: tem automationSince > 0 e marca devolvida:.
            //    Em cópia antiga sem ownerMarks continua indistinguível de uma separada (não pode ser marcada); na cópia nova
            //    com ownerMarks, a marca devolvida: da mesma geração a distingue da separada e preserva o reconhecimento.
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    returnedThenPausedChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Lara Rocha",
                    listOf(OperationalEvent("own-ret-0", "Oi", t0, own = true)),
                ),
            )
            assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(returnedThenPausedChat, now = t0 + 5_000L))
            OperationalMessageProcessor(db, fake, { true }, now = { tFalaAposSep }).process(
                OperationalBatch(
                    returnedThenPausedChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Conversa",
                    listOf(OperationalEvent("own-ret-1", "Só um segundo", tFalaAposSep, own = true)),
                ),
            )
            val beforeExportRet = requireNotNull(db.dao().messagingBinding(returnedThenPausedChat))
            assertNull(beforeExportRet.clientId)
            assertTrue(beforeExportRet.paused && beforeExportRet.pausedAt > 0L && beforeExportRet.automationSince > 0L)

            val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
            val legacyBackupWithoutMarks = JSONObject(backup).apply { remove("ownerMarks") }.toString()
            val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })

            // Cópia antiga (sem ownerMarks): nenhuma conversa com automationSince > 0 ganha marca devolvida:.
            restoreTransfer.erase()
            restoreTransfer.restoreJson(legacyBackupWithoutMarks)
            val restoredSepLegacy = requireNotNull(db.dao().messagingBinding(separatedChat))
            val restoredRetLegacy = requireNotNull(db.dao().messagingBinding(returnedThenPausedChat))
            assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(separatedChat, restoreNow)))
            assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(returnedThenPausedChat, restoreNow)))
            assertFalse(ehConversaReconhecivel(db, restoredSepLegacy))
            assertFalse(ehConversaReconhecivel(db, restoredRetLegacy))

            val tReturnRet = restoreNow + 10_000L
            assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(returnedThenPausedChat, now = tReturnRet))
            val afterReturnRetLegacy = requireNotNull(db.dao().messagingBinding(returnedThenPausedChat))
            assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(returnedThenPausedChat, afterReturnRetLegacy.automationSince)))
            assertFalse(ehConversaReconhecivel(db, afterReturnRetLegacy))
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { tReturnRet + 5_000L }).process(
                    OperationalBatch(
                        returnedThenPausedChat,
                        OperationalIdentitySource.SHORTCUT,
                        "Lara Rocha",
                        listOf(OperationalEvent("msg-ret-legacy", "Oi", tReturnRet + 5_000L, own = false)),
                    ),
                ),
            )
            assertNotEquals("lara", requireNotNull(db.dao().messagingBinding(returnedThenPausedChat)).clientId)
            assertEquals("ASK_NAME", db.dao().conversation(returnedThenPausedChat)?.step)
            assertEquals(OrigemCliente.Contatos("Lara Rocha"), decodeOrigem(db.dao().client("lara")?.source))

            // Cópia nova (com ownerMarks): a conversa separada segue nunca marcada e sem religar a Davi;
            // já a devolvida mantém o reconhecimento pela marca devolvida: da mesma geração.
            restoreTransfer.erase()
            restoreTransfer.restoreJson(backup)

            val restoredSep = requireNotNull(db.dao().messagingBinding(separatedChat))
            val restoredRet = requireNotNull(db.dao().messagingBinding(returnedThenPausedChat))
            assertEquals(0, db.dao().inboundEventCount(devolvidaEventKey(separatedChat, restoreNow)))
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(returnedThenPausedChat, restoreNow)))
            assertFalse(ehConversaReconhecivel(db, restoredSep))
            assertTrue(ehConversaReconhecivel(db, restoredRet))

            // Passada 1 hora da restauração, a conversa separada NÃO volta a ligar ao cliente importado.
            val fakeNew = FakeMessagingAdapter()
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fakeNew, { true }, now = { afterOneHour }).process(
                    OperationalBatch(
                        separatedChat,
                        OperationalIdentitySource.SHORTCUT,
                        "Davi Lemos",
                        listOf(OperationalEvent("msg-sep-1h", "Oi", afterOneHour, own = false)),
                    ),
                ),
            )
            val afterSepMsg = requireNotNull(db.dao().messagingBinding(separatedChat))
            assertNotEquals("conversa separada não pode voltar a ligar a Davi", "davi", afterSepMsg.clientId)
            assertEquals("ASK_NAME", db.dao().conversation(separatedChat)?.step)
            assertEquals(OrigemCliente.Contatos("Davi Lemos"), decodeOrigem(db.dao().client("davi")?.source))
            assertEquals(3, db.dao().clients().first().size)

            // Já a conversa devolvida preserva o reconhecimento após Devolver e liga a Lara sem duplicar cliente.
            assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(returnedThenPausedChat, now = tReturnRet))
            val afterReturnRet = requireNotNull(db.dao().messagingBinding(returnedThenPausedChat))
            assertEquals(1, db.dao().inboundEventCount(devolvidaEventKey(returnedThenPausedChat, afterReturnRet.automationSince)))
            assertTrue(ehConversaReconhecivel(db, afterReturnRet))
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fakeNew, { true }, now = { tReturnRet + 5_000L }).process(
                    OperationalBatch(
                        returnedThenPausedChat,
                        OperationalIdentitySource.SHORTCUT,
                        "Lara Rocha",
                        listOf(OperationalEvent("msg-ret-new", "Oi", tReturnRet + 5_000L, own = false)),
                    ),
                ),
            )
            assertEquals("lara", requireNotNull(db.dao().messagingBinding(returnedThenPausedChat)).clientId)
            assertEquals("contatos", db.dao().client("lara")?.source)
            assertNotEquals("ASK_NAME", db.dao().conversation(returnedThenPausedChat)?.step)
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `restore rejects negative lastSeenAt or pausedAt as corrupted while keeping zero and clamping future lastSeenAt`() = withDatabase { db ->
        seedBackup(db)
        val exportNow = 1_700_000_000_000L
        val restoreNow = 1_700_050_000_000L
        val blockedChat = "wa:" + "7".repeat(64)
        val pausedChat = "wa:" + "8".repeat(64)
        val markerId = preBlockId("lookup-negativo")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(blockedChat, "Bloqueado Real", null, paused = true, lastSeenAt = 1_500L, blocked = true, pausedAt = 0L),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(pausedChat, "Pausado 1h", "client", paused = true, lastSeenAt = 2_000L, pausedAt = exportNow - 60_000L),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(markerId, "Bloqueio Por Nome", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val snapshotBefore = JSONObject(exported).getJSONObject("tables").toString()
        val transfer = LocalDataTransfer(db, now = { restoreNow })

        // 1) lastSeenAt negativo em conversa bloqueada não pode virar 0 (marcador por nome): recusa como dado corrompido.
        val negativeLastSeen = JSONObject(exported)
        val negLastSeenRows = negativeLastSeen.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until negLastSeenRows.length()) {
            val row = negLastSeenRows.getJSONObject(i)
            if (row.getString("conversationId") == blockedChat) row.put("lastSeenAt", -1L)
        }
        val lastSeenJson = negativeLastSeen.toString()
        val lastSeenJsonErr = runCatching { transfer.restoreJson(lastSeenJson) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(lastSeenJsonErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, lastSeenJsonErr!!.error)
        val lastSeenStreamErr = runCatching {
            transfer.validateBackupStream(ByteArrayInputStream(lastSeenJson.toByteArray(Charsets.UTF_8)))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(lastSeenStreamErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, lastSeenStreamErr!!.error)

        // 2) pausedAt negativo em pausa de 1 hora não pode virar 0 (pausa para sempre): recusa como dado corrompido.
        val negativePausedAt = JSONObject(exported)
        val negPausedAtRows = negativePausedAt.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until negPausedAtRows.length()) {
            val row = negPausedAtRows.getJSONObject(i)
            if (row.getString("conversationId") == pausedChat) row.put("pausedAt", -1L)
        }
        val pausedAtJson = negativePausedAt.toString()
        val pausedAtJsonErr = runCatching { transfer.restoreJson(pausedAtJson) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(pausedAtJsonErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, pausedAtJsonErr!!.error)
        val pausedAtStreamErr = runCatching {
            transfer.validateBackupStream(ByteArrayInputStream(pausedAtJson.toByteArray(Charsets.UTF_8)))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(pausedAtStreamErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, pausedAtStreamErr!!.error)

        // Nada foi alterado no banco pelas cópias recusadas.
        assertEquals(snapshotBefore, JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson()).getJSONObject("tables").toString())

        // 3) lastSeenAt no futuro continua limitado a nowMs, e zeros válidos (marcador / bloqueada) continuam aceitos.
        val futureLastSeen = JSONObject(exported)
        val futureRows = futureLastSeen.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until futureRows.length()) {
            val row = futureRows.getJSONObject(i)
            if (row.getString("conversationId") == pausedChat) row.put("lastSeenAt", restoreNow + 86_400_000L)
        }
        transfer.restoreJson(futureLastSeen.toString())
        assertEquals(restoreNow, requireNotNull(db.dao().messagingBinding(pausedChat)).lastSeenAt)
        assertEquals(restoreNow, requireNotNull(db.dao().messagingBinding(pausedChat)).pausedAt)
        assertTrue(isContactPreBlock(requireNotNull(db.dao().messagingBinding(markerId))))
        assertFalse(isContactPreBlock(requireNotNull(db.dao().messagingBinding(blockedChat))))
    }

    @Test(timeout = 30_000)
    fun `restoreBackupFromUri reports read failure separately from not-barber-flow and preserves data`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse("content://barberflow.test/document/read-failure.json")
        val transfer = LocalDataTransfer(db, context = context)
        val validJson = transfer.exportJson()
        val snapshotBefore = JSONObject(validJson).getJSONObject("tables").toString()
        val expectedReadMessage = "Não foi possível ler o arquivo escolhido. Nada foi alterado."

        suspend fun assertReadFailure(openStream: () -> InputStream?) {
            var paused = false
            var cleared = false
            val error = runCatching {
                restoreBackupFromUri(
                    context = context,
                    db = db,
                    uri = uri,
                    openInputStream = { _, _ -> openStream() },
                    pauseBeforeWrite = { paused = true },
                    clearPreferences = { cleared = true },
                )
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("Esperava BackupValidationException de leitura", error)
            assertEquals(BackupValidationError.READ_FAILED, error!!.error)
            assertEquals(expectedReadMessage, error.userMessage)
            assertEquals(expectedReadMessage, feedbackErrorMessage(error))
            assertFalse("Falha de leitura não pode pausar o robô", paused)
            assertFalse("Falha de leitura não pode limpar preferências", cleared)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        }

        fun failAfterPrefix(prefix: String, message: String): InputStream = object : InputStream() {
            private val bytes = prefix.toByteArray(Charsets.UTF_8)
            private var pos = 0

            override fun read(): Int {
                if (pos < bytes.size) return bytes[pos++].toInt() and 0xFF
                throw IOException(message)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos < bytes.size) {
                    val count = minOf(len, bytes.size - pos)
                    System.arraycopy(bytes, pos, b, off, count)
                    pos += count
                    return count
                }
                throw IOException(message)
            }
        }

        // 1) openInputStream nulo (Drive sem rede / documento indisponível).
        assertReadFailure { null }

        // 2) openInputStream lançando IOException ou SecurityException.
        assertReadFailure { throw IOException("sem rede no Google Drive") }
        assertReadFailure { throw SecurityException("permissão revogada") }

        // 3) Falha de leitura ANTES do primeiro caractere (não pode virar "não é uma cópia").
        assertReadFailure { failAfterPrefix("", "cartão removido antes do primeiro byte") }

        // 4) Falha de leitura NO MEIO, depois do cabeçalho do Barber Flow e também dentro de tables antes do cabeçalho.
        assertReadFailure {
            failAfterPrefix(
                """{"application":"Salão em Dia","databaseVersion":14,"exportedAt":"2026-09-16T12:00:00Z","tables":{"clients":[""",
                "conexão caiu no meio",
            )
        }
        assertReadFailure {
            failAfterPrefix(
                """{"tables":{"clients":[{"id":"c1","name":"Ana","phone":""}],""",
                "cartão removido no meio de tables",
            )
        }

        // 5) readBackupStream também mapeia IOException para READ_FAILED.
        val streamReadError = runCatching {
            LocalDataTransfer.readBackupStream(failAfterPrefix("{\"a\":1", "erro de disco"))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(streamReadError)
        assertEquals(BackupValidationError.READ_FAILED, streamReadError!!.error)
        assertEquals(expectedReadMessage, streamReadError.userMessage)

        // 6) Controle negativo: texto que não começa com { ou [ (IOException do JsonReader estrito) segue "não é uma cópia".
        for (notBackup in listOf("null", "123", "texto qualquer", "", "[1, 2, 3]")) {
            val notBackupError = runCatching {
                restoreBackupFromUri(
                    context = context,
                    db = db,
                    uri = uri,
                    openInputStream = { _, _ -> ByteArrayInputStream(notBackup.toByteArray(Charsets.UTF_8)) },
                    pauseBeforeWrite = { fail("não deveria pausar para '$notBackup'") },
                    clearPreferences = { fail("não deveria limpar para '$notBackup'") },
                )
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("Esperava NOT_BARBER_FLOW para '$notBackup'", notBackupError)
            assertEquals("'$notBackup' deve continuar NOT_BARBER_FLOW", BackupValidationError.NOT_BARBER_FLOW, notBackupError!!.error)
            assertEquals("Arquivo não é uma cópia do Salão em Dia.", notBackupError.userMessage)
        }

        // 7) Controle negativo: EOF real no meio de uma cópia do Barber Flow segue CORRUPTED_DATA.
        val truncated = """{"application":"Salão em Dia","databaseVersion":14,"tables":{"""
        val truncatedError = runCatching {
            restoreBackupFromUri(
                context = context,
                db = db,
                uri = uri,
                openInputStream = { _, _ -> ByteArrayInputStream(truncated.toByteArray(Charsets.UTF_8)) },
                pauseBeforeWrite = { fail("não deveria pausar para arquivo truncado") },
                clearPreferences = { fail("não deveria limpar para arquivo truncado") },
            )
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(truncatedError)
        assertEquals(BackupValidationError.CORRUPTED_DATA, truncatedError!!.error)

        // Nenhum dado local foi tocado.
        assertEquals(snapshotBefore, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `export and restore roundtrip preserves all six owner marks with original timestamps and ignores orphans or non-preblock markers`() = withDatabase { db ->
        seedBackup(db)
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 5 * 60_000L
        // Relógio local na restauração atrás das horas das marcas: não pode limitar a hora original das marcas.
        val restoreNow = t0 + 1_000L
        val chatSolta = "wa:" + "1".repeat(64)
        val chatSeparada = "wa:" + "2".repeat(64)
        val chatDevolvida = "wa:" + "3".repeat(64)
        val chatBloqueadaReal = "wa:" + "4".repeat(64)
        val marcadorId = preBlockId("lookup-roundtrip-marcas")
        val marcadorOrfao = preBlockId("lookup-orfao-marcas")
        val soltaAt = t0 + 20_000L
        val separadaAt = t0 + 30_000L
        val marcadoAt = t0 + 40_000L
        val variosAt = t0 + 50_000L
        val genAntiga = t0 + 10_000L

        val dao = db.dao()
        dao.saveMessagingBinding(
            MessagingBindingEntity(marcadorId, "Diego Moura", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(chatBloqueadaReal, "Bloqueio Real", null, paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatDevolvida,
                displayLabel = "Conversa",
                clientId = null,
                paused = true,
                lastSeenAt = t0,
                automationSince = genAntiga,
                lastProcessedAt = 0L,
                blocked = false,
                pausedAt = exportNow - 60_000L,
            ),
        )
        dao.insertEvent(InboundEventEntity(soltaEventKey(chatSolta), soltaAt))
        dao.insertEvent(InboundEventEntity(separadaEventKey(chatSeparada), separadaAt))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(marcadorId), marcadoAt))
        dao.insertEvent(InboundEventEntity(variosEventKey(marcadorId), variosAt))
        dao.insertEvent(InboundEventEntity(juntoEventKey(marcadorId, chatBloqueadaReal), variosAt + 1L))
        dao.insertEvent(InboundEventEntity(devolvidaEventKey(chatDevolvida, genAntiga), genAntiga))

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val root = JSONObject(exported)
        assertEquals(18, root.getInt("databaseVersion"))
        assertTrue("cópia deve trazer ownerMarks no nível principal", root.has("ownerMarks"))
        val exportedMarks = root.getJSONArray("ownerMarks")
        val exportedMap = (0 until exportedMarks.length()).associate { i ->
            val obj = exportedMarks.getJSONObject(i)
            obj.getString("key") to obj.getLong("at")
        }
        assertEquals(
            mapOf(
                soltaEventKey(chatSolta) to soltaAt,
                separadaEventKey(chatSeparada) to separadaAt,
                marcadoEventKey(marcadorId) to marcadoAt,
                variosEventKey(marcadorId) to variosAt,
                juntoEventKey(marcadorId, chatBloqueadaReal) to variosAt + 1L,
                devolvidaEventKey(chatDevolvida, genAntiga) to genAntiga,
            ),
            exportedMap,
        )

        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        assertEquals("Apagar todos os dados limpa inbound_events", 0, countTableRows(db, "inbound_events"))
        restoreTransfer.restoreJson(exported)

        assertEquals(soltaAt, dao.inboundEventAt(soltaEventKey(chatSolta)))
        assertEquals(separadaAt, dao.inboundEventAt(separadaEventKey(chatSeparada)))
        assertEquals(marcadoAt, dao.inboundEventAt(marcadoEventKey(marcadorId)))
        assertEquals(variosAt, dao.inboundEventAt(variosEventKey(marcadorId)))
        assertEquals("devolvida: da cópia nunca entra com geração antiga", 0, dao.inboundEventCount(devolvidaEventKey(chatDevolvida, genAntiga)))
        assertEquals("devolvida: entra com a geração nova", restoreNow, dao.inboundEventAt(devolvidaEventKey(chatDevolvida, restoreNow)))
        assertTrue(ehConversaReconhecivel(db, requireNotNull(dao.messagingBinding(chatDevolvida))))
        assertEquals(variosAt + 1L, dao.inboundEventAt(juntoEventKey(marcadorId, chatBloqueadaReal)))
        assertEquals(6, countTableRows(db, "inbound_events"))
        // Salão: quem faz cada serviço volta junto com as marcas.
        assertEquals(listOf(ProfessionalServiceEntity("barber", "cut")), dao.professionalServices().first())

        // ownerMarks vindo ANTES de tables, com campos desconhecidos no objeto, marcas órfãs, marcas em conversa real
        // bloqueada (!isContactPreBlock), prefixos fora dos seis e ids inválidos: tudo ignorado sem recusar.
        val marksWithExtras = JSONArray()
        for (i in 0 until exportedMarks.length()) {
            val item = JSONObject(exportedMarks.getJSONObject(i).toString())
            if (i == 0) item.put("extraIgnored", JSONObject().put("flag", true))
            marksWithExtras.put(item)
        }
        marksWithExtras.put(JSONObject().put("key", marcadoEventKey(marcadorOrfao)).put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", variosEventKey(marcadorOrfao)).put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", marcadoEventKey(chatBloqueadaReal)).put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", variosEventKey(chatBloqueadaReal)).put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", juntoEventKey(marcadorOrfao, chatSolta)).put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", "junto:$marcadorId:fora-do-padrao").put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", "desconhecido:$chatSolta").put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", "solta:chat-fora-do-padrao").put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", "devolvida:$chatDevolvida:0").put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", "devolvida:$chatDevolvida:abc").put("at", 100L))
        marksWithExtras.put(JSONObject().put("key", devolvidaEventKey(chatDevolvida, genAntiga + 999L)).put("at", 100L))

        val ownerMarksBeforeTables = buildString {
            append('{')
            append("\"application\":\"Salão em Dia\",")
            append("\"databaseVersion\":15,")
            append("\"exportedAt\":").append(JSONObject.quote(root.getString("exportedAt"))).append(',')
            append("\"ownerMarks\":").append(marksWithExtras.toString()).append(',')
            append("\"tables\":").append(root.getJSONObject("tables").toString())
            append('}')
        }
        restoreTransfer.erase()
        restoreTransfer.restoreStream(ByteArrayInputStream(ownerMarksBeforeTables.toByteArray(Charsets.UTF_8)))

        assertEquals(soltaAt, dao.inboundEventAt(soltaEventKey(chatSolta)))
        assertEquals(separadaAt, dao.inboundEventAt(separadaEventKey(chatSeparada)))
        assertEquals(marcadoAt, dao.inboundEventAt(marcadoEventKey(marcadorId)))
        assertEquals(variosAt, dao.inboundEventAt(variosEventKey(marcadorId)))
        assertEquals(restoreNow, dao.inboundEventAt(devolvidaEventKey(chatDevolvida, restoreNow)))
        assertNull(dao.inboundEventAt(marcadoEventKey(marcadorOrfao)))
        assertNull(dao.inboundEventAt(variosEventKey(marcadorOrfao)))
        assertNull(dao.inboundEventAt(marcadoEventKey(chatBloqueadaReal)))
        assertNull(dao.inboundEventAt(variosEventKey(chatBloqueadaReal)))
        assertEquals(6, countTableRows(db, "inbound_events"))
        // Salão: quem faz cada serviço volta junto com as marcas.
        assertEquals(listOf(ProfessionalServiceEntity("barber", "cut")), dao.professionalServices().first())

        // Apagar todos os dados continua limpando todas as marcas.
        restoreTransfer.erase()
        assertEquals(0, countTableRows(db, "inbound_events"))
    }

    @Test(timeout = 30_000)
    fun `pre-blocked two-number contact survives restore and blocks both numbers when they write`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 5_000L
        val restoreNow = t0 + 10_000L
        val msg1Time = restoreNow + 5_000L
        val msg2Time = restoreNow + 10_000L
        val chat1 = "wa:" + "a".repeat(64)
        val chat2 = "wa:" + "b".repeat(64)

        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))

        val contato = ContatoCelular(
            contactId = 31L,
            chave = "k-eduardo-dois",
            nome = "Eduardo Faria",
            numeros = listOf(
                NumeroContato("(34) 99111-1111", null, 2, null),
                NumeroContato("(34) 99222-2222", null, 2, null),
            ),
        )
        val fonte = object : ContatosFonte {
            override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(listOf(contato), truncado = false)
        }
        val reconhecido = reconhecerContatos(listOf(contato), emptyList(), emptyList(), truncado = false).single()
        val gravacao = ContatosImportacao(db, fonte, agora = { t0 }).gravar(
            ContatosEscolhas(
                escolhas = listOf(EscolhaContato(reconhecido, TipoEscolha.BLOQUEAR, numero = null)),
                completarTelefone = emptyList(),
            ),
        )
        assertTrue(gravacao is ResultadoGravacao.Gravado)
        val marcadorId = preBlockId(contato.chave)
        assertEquals(1, db.dao().inboundEventCount(variosEventKey(marcadorId)))
        assertEquals(1, db.dao().inboundEventCount(marcadoEventKey(marcadorId)))

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        assertEquals(1, db.dao().inboundEventCount(variosEventKey(marcadorId)))
        assertEquals(t0, db.dao().inboundEventAt(marcadoEventKey(marcadorId)))

        val fake = FakeMessagingAdapter()
        // 1º número escreve: nasce bloqueado e mantém o marcador por causa de varios:.
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { msg1Time }).process(
                OperationalBatch(
                    chat1,
                    OperationalIdentitySource.SHORTCUT,
                    "Eduardo Faria",
                    listOf(OperationalEvent("ev-edu-1", "Oi, tem horário?", msg1Time, own = false)),
                ),
            ),
        )
        assertTrue(requireNotNull(db.dao().messagingBinding(chat1)).blocked)
        assertNotNull("marcador com varios: deve continuar de pé para o segundo número", db.dao().messagingBinding(marcadorId))

        // 2º número escreve: também nasce bloqueado e o robô continua calado.
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { msg2Time }).process(
                OperationalBatch(
                    chat2,
                    OperationalIdentitySource.SHORTCUT,
                    "Eduardo Faria",
                    listOf(OperationalEvent("ev-edu-2", "Oi do outro chip", msg2Time, own = false)),
                ),
            ),
        )
        assertTrue(requireNotNull(db.dao().messagingBinding(chat2)).blocked)
        assertNotNull(db.dao().messagingBinding(marcadorId))
        assertTrue("nenhum dos dois números pode receber resposta do robô", fake.sent.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `manually unblocked conversation stays answered after restore when label becomes old marker name while newer block still wins`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val tMarcadoAntigo = t0 + 1_000L
        val tDesbloqueioPaulo = t0 + 15_000L
        val tDesbloqueioMarcos = t0 + 10_000L
        val tMarcadoNovo = t0 + 20_000L
        val exportNow = t0 + 25_000L
        // Relógio atrasado no aparelho novo: a ordem entre solta: e marcado: precisa seguir a hora original.
        val restoreNow = t0 + 2_000L
        val chatSolta = "wa:" + "c".repeat(64)
        val chatRebloqueada = "wa:" + "d".repeat(64)
        val marcadorMarcos = preBlockId("lookup-marcos-antigo")
        val marcadorPaulo = preBlockId("lookup-paulo-novo")

        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))

        // Caso 1: marcador antigo + conversa desbloqueada à mão depois -> continua atendida quando o rótulo vira o nome.
        dao.saveMessagingBinding(
            MessagingBindingEntity(marcadorMarcos, "Marcos Silva", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        gravarMarcaComHora(dao, marcadoEventKey(marcadorMarcos), tMarcadoAntigo)
        dao.insertEvent(InboundEventEntity(variosEventKey(marcadorMarcos), tMarcadoAntigo))
        dao.saveClient(ClientEntity("prov-marcos", "Cliente", "", source = "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(
            MessagingBindingEntity(chatSolta, "+55 34 99811-2233", "prov-marcos", paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L),
        )
        assertEquals(1, ClientesAcoes(db).desbloquear(listOf(chatSolta), tDesbloqueioMarcos))

        // Caso 2: conversa desbloqueada à mão antes + bloqueio pedido depois -> o bloqueio mais novo vence.
        dao.saveClient(ClientEntity("prov-paulo", "Cliente", "", source = "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(
            MessagingBindingEntity(chatRebloqueada, "+55 34 99822-3344", "prov-paulo", paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L),
        )
        assertEquals(1, ClientesAcoes(db).desbloquear(listOf(chatRebloqueada), tDesbloqueioPaulo))
        dao.saveMessagingBinding(
            MessagingBindingEntity(marcadorPaulo, "Paulo Viana", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        gravarMarcaComHora(dao, marcadoEventKey(marcadorPaulo), tMarcadoNovo)

        val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(backup)

        assertEquals(tDesbloqueioMarcos, dao.inboundEventAt(soltaEventKey(chatSolta)))
        assertEquals(tMarcadoAntigo, dao.inboundEventAt(marcadoEventKey(marcadorMarcos)))
        assertEquals(tDesbloqueioPaulo, dao.inboundEventAt(soltaEventKey(chatRebloqueada)))
        assertEquals(tMarcadoNovo, dao.inboundEventAt(marcadoEventKey(marcadorPaulo)))

        val fake = FakeMessagingAdapter()
        val tMsgMarcos = t0 + 30_000L
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(db, fake, { true }, now = { tMsgMarcos }).process(
                OperationalBatch(
                    chatSolta,
                    OperationalIdentitySource.SHORTCUT,
                    "Marcos Silva",
                    listOf(OperationalEvent("ev-marcos", "Oi, quero agendar", tMsgMarcos, own = false)),
                ),
            ),
        )
        val aberta = requireNotNull(dao.messagingBinding(chatSolta))
        assertFalse("conversa desbloqueada à mão não pode voltar a bloquear com marcador antigo", aberta.blocked)
        assertEquals("Marcos Silva", aberta.displayLabel)
        assertNotNull("marcador antigo continua intacto para outro número", dao.messagingBinding(marcadorMarcos))

        val tMsgPaulo = t0 + 31_000L
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { tMsgPaulo }).process(
                OperationalBatch(
                    chatRebloqueada,
                    OperationalIdentitySource.SHORTCUT,
                    "Paulo Viana",
                    listOf(OperationalEvent("ev-paulo", "Oi", tMsgPaulo, own = false)),
                ),
            ),
        )
        assertTrue("bloqueio mais novo deve vencer desbloqueio antigo", requireNotNull(dao.messagingBinding(chatRebloqueada)).blocked)
        assertNull("marcador consumido pelo bloqueio mais novo", dao.messagingBinding(marcadorPaulo))
        assertEquals("só a conversa desbloqueada recebeu resposta", 1, fake.sent.size)
    }

    @Test(timeout = 30_000)
    fun `separated conversation stays unlinked from imported contact after restore`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val tSeparar = t0 + 5_000L
        val exportNow = t0 + 10_000L
        val restoreNow = t0 + 20_000L
        val tMsg = t0 + 30_000L
        val chat = "wa:" + "e".repeat(64)

        val previousContactsSource = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                    listOf(ContatoCelular(41L, "k-bruno-sep", "Bruno Costa", listOf(NumeroContato("(34) 99333-4444", null, 2, null)))),
                    truncado = false,
                )
            }
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
            dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            dao.saveClient(
                ClientEntity("bruno", "Bruno Costa", "34 99333-4444", source = encodeOrigem(OrigemCliente.Contatos("Bruno Costa"))),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(chat, "Bruno Costa", "bruno", paused = false, lastSeenAt = t0, blocked = false, pausedAt = 0L),
            )
            assertTrue(ConversationBindings(db).separate(chat, tSeparar))

            val backup = LocalDataTransfer(db, now = { exportNow }).exportJson()
            val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
            restoreTransfer.erase()
            restoreTransfer.restoreJson(backup)

            assertNull("conversa separada sem cliente e ativa não restaura vínculo", dao.messagingBinding(chat))
            assertEquals("marca separada: sobrevive à restauração", tSeparar, dao.inboundEventAt(separadaEventKey(chat)))

            val fake = FakeMessagingAdapter()
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { tMsg }).process(
                    OperationalBatch(
                        chat,
                        OperationalIdentitySource.SHORTCUT,
                        "Bruno Costa",
                        listOf(OperationalEvent("ev-sep-msg", "Oi", tMsg, own = false)),
                    ),
                ),
            )
            val after = requireNotNull(dao.messagingBinding(chat))
            assertNotEquals("conversa separada não pode voltar a ligar ao cliente", "bruno", after.clientId)
            assertEquals("ASK_NAME", dao.conversation(chat)?.step)
            assertEquals(OrigemCliente.Contatos("Bruno Costa"), decodeOrigem(dao.client("bruno")?.source))
            assertEquals(2, dao.clients().first().size)
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `restoring twice before the person writes keeps owner-only recognition alive`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val export1Now = t0 + 5 * 60_000L
        val restore1Now = export1Now + 5 * 60_000L
        val export2Now = restore1Now + 5 * 60_000L
        val restore2Now = export2Now + 5 * 60_000L
        val afterOneHour = restore2Now + PAUSE_AUTO_RESUME_MS + 60_000L
        val chatContato = "wa:" + "1".repeat(64)
        val chatBloqueio = "wa:" + "2".repeat(64)
        val marcadorRenan = preBlockId("lookup-renan-2x")

        val previousContactsSource = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                    listOf(ContatoCelular(51L, "k-helena-2x", "Helena Prado", listOf(NumeroContato("(34) 99412-8801", null, 2, null)))),
                    truncado = false,
                )
            }
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
            dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            dao.saveClient(
                ClientEntity("helena", "Helena Prado", "34 99412-8801", source = encodeOrigem(OrigemCliente.Contatos("Helena Prado"))),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(marcadorRenan, "Renan Moura", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
            )

            val fake = FakeMessagingAdapter()
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    chatContato,
                    OperationalIdentitySource.SHORTCUT,
                    "Helena Prado",
                    listOf(OperationalEvent("own-2x-helena", "Já te respondo", t0, own = true)),
                ),
            )
            OperationalMessageProcessor(db, fake, { true }, now = { t0 }).process(
                OperationalBatch(
                    chatBloqueio,
                    OperationalIdentitySource.SHORTCUT,
                    "Renan Moura",
                    listOf(OperationalEvent("own-2x-renan", "Já te respondo", t0, own = true)),
                ),
            )
            assertTrue(ehConversaDaDonaSemCliente(requireNotNull(dao.messagingBinding(chatContato))))
            assertTrue(ehConversaDaDonaSemCliente(requireNotNull(dao.messagingBinding(chatBloqueio))))

            // 1ª ida e volta: grava automationSince = restore1Now e devolvida:<chat>:<restore1Now>.
            val backup1 = LocalDataTransfer(db, now = { export1Now }).exportJson()
            val restore1 = LocalDataTransfer(db, now = { restore1Now })
            restore1.erase()
            restore1.restoreJson(backup1)
            assertEquals(restore1Now, dao.messagingBinding(chatContato)?.automationSince)
            assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chatContato, restore1Now)))
            assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chatBloqueio, restore1Now)))

            // 2ª ida e volta antes de a pessoa escrever: preserva o reconhecimento na geração restore2Now.
            val backup2 = LocalDataTransfer(db, now = { export2Now }).exportJson()
            val restore2 = LocalDataTransfer(db, now = { restore2Now })
            restore2.erase()
            restore2.restoreJson(backup2)

            val restoredContato = requireNotNull(dao.messagingBinding(chatContato))
            val restoredBloqueio = requireNotNull(dao.messagingBinding(chatBloqueio))
            assertEquals(restore2Now, restoredContato.automationSince)
            assertEquals(restore2Now, restoredBloqueio.automationSince)
            assertEquals(0, dao.inboundEventCount(devolvidaEventKey(chatContato, restore1Now)))
            assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chatContato, restore2Now)))
            assertEquals(0, dao.inboundEventCount(devolvidaEventKey(chatBloqueio, restore1Now)))
            assertEquals(1, dao.inboundEventCount(devolvidaEventKey(chatBloqueio, restore2Now)))
            assertTrue(ehConversaReconhecivel(db, restoredContato))
            assertTrue(ehConversaReconhecivel(db, restoredBloqueio))

            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                    OperationalBatch(
                        chatContato,
                        OperationalIdentitySource.SHORTCUT,
                        "Helena Prado",
                        listOf(OperationalEvent("msg-2x-helena", "Oi", afterOneHour, own = false)),
                    ),
                ),
            )
            assertEquals("helena", dao.messagingBinding(chatContato)?.clientId)
            assertEquals("contatos", dao.client("helena")?.source)
            assertEquals(1, dao.clients().first().size)
            assertEquals(1, fake.sent.size)
            assertTrue("cumprimenta pelo nome: ${fake.sent[0].second}", fake.sent[0].second.contains("Helena"))
            assertNotEquals("ASK_NAME", dao.conversation(chatContato)?.step)

            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                    OperationalBatch(
                        chatBloqueio,
                        OperationalIdentitySource.SHORTCUT,
                        "Renan Moura",
                        listOf(OperationalEvent("msg-2x-renan", "Oi", afterOneHour, own = false)),
                    ),
                ),
            )
            assertTrue(requireNotNull(dao.messagingBinding(chatBloqueio)).blocked)
            assertNull(dao.messagingBinding(marcadorRenan))
            assertEquals(1, fake.sent.size)
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `legacy backup without ownerMarks or with null ownerMarks restores as before and unknown top-level field is skipped`() = withDatabase { db ->
        seedBackup(db)
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val exportNow = t0 + 60_000L
        val restoreNow = t0 + 120_000L
        val ownerOnlyChat = "wa:" + "5".repeat(64)
        val soltaChat = "wa:" + "6".repeat(64)

        val dao = db.dao()
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = ownerOnlyChat,
                displayLabel = "Conversa",
                clientId = null,
                paused = true,
                lastSeenAt = t0,
                automationSince = 0L,
                lastProcessedAt = 0L,
                blocked = false,
                pausedAt = t0,
            ),
        )
        dao.insertEvent(InboundEventEntity(soltaEventKey(soltaChat), t0 + 1_000L))

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val exportedRoot = JSONObject(exported)
        assertEquals(1, exportedRoot.getJSONArray("ownerMarks").length())

        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })

        // 1) Cópia antiga sem ownerMarks restaura exatamente como antes.
        val withoutField = JSONObject(exported).apply { remove("ownerMarks") }.toString()
        restoreTransfer.erase()
        restoreTransfer.restoreJson(withoutField)
        assertEquals("Pessoa fictícia", dao.client("client")?.name)
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(ownerOnlyChat, restoreNow)))
        assertEquals(0, dao.inboundEventCount(soltaEventKey(soltaChat)))

        // 2) ownerMarks nulo equivale a ausente.
        val withNullField = JSONObject(exported).put("ownerMarks", JSONObject.NULL).toString()
        restoreTransfer.erase()
        restoreTransfer.restoreJson(withNullField)
        assertEquals("Pessoa fictícia", dao.client("client")?.name)
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(ownerOnlyChat, restoreNow)))
        assertEquals(0, dao.inboundEventCount(soltaEventKey(soltaChat)))

        // 3) Campo desconhecido no nível principal é pulado (mesmo mecanismo pelo qual versões publicadas abrem cópias com ownerMarks).
        val withUnknownTopLevel = JSONObject(withoutField)
            .put("unknownFutureField", JSONObject().put("version", 2).put("items", JSONArray().put("a").put(99)))
            .toString()
        restoreTransfer.erase()
        restoreTransfer.restoreJson(withUnknownTopLevel)
        assertEquals("Pessoa fictícia", dao.client("client")?.name)
        assertEquals(1, dao.inboundEventCount(devolvidaEventKey(ownerOnlyChat, restoreNow)))
    }

    @Test(timeout = 30_000)
    fun `export never leaks client message keys from inbound_events into ownerMarks or anywhere in backup JSON`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val chat = "wa:" + "7".repeat(64)
        val marcadorId = preBlockId("lookup-privacidade")
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        dao.saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        dao.saveMessagingBinding(MessagingBindingEntity(chat, "Pessoa fictícia", "client", paused = false, lastSeenAt = t0 - 1_000L))

        val clientEventKey = "evt-real-cliente-98765"
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { t0 }).process(
                OperationalBatch(
                    chat,
                    OperationalIdentitySource.SHORTCUT,
                    "Pessoa fictícia",
                    listOf(OperationalEvent(clientEventKey, "Oi", t0, own = false)),
                ),
            ),
        )
        assertEquals("mensagem do cliente foi gravada em inbound_events", 1, dao.inboundEventCount(clientEventKey))

        val nonOwnerKeys = listOf(
            clientEventKey,
            "msg-cliente-secreta",
            "solta",
            "solta;falso",
            "marcado",
            "marcado;falso",
            "varios",
            "varios;falso",
            "separada",
            "separada;falso",
            "devolvida",
            "devolvida;falso",
            "zzz-cliente",
        )
        for (key in nonOwnerKeys.drop(1)) {
            dao.insertEvent(InboundEventEntity(key, t0))
        }
        val expectedOwnerKeys = mapOf(
            soltaEventKey(chat) to (t0 + 1L),
            marcadoEventKey(marcadorId) to (t0 + 2L),
            variosEventKey(marcadorId) to (t0 + 3L),
            separadaEventKey(chat) to (t0 + 4L),
            devolvidaEventKey(chat, t0 + 5L) to (t0 + 5L),
        )
        for ((key, at) in expectedOwnerKeys) {
            dao.insertEvent(InboundEventEntity(key, at))
        }

        val exported = LocalDataTransfer(db, now = { t0 + 10_000L }).exportJson()
        val exportedMarks = JSONObject(exported).getJSONArray("ownerMarks")
        val exportedMap = (0 until exportedMarks.length()).associate { i ->
            val obj = exportedMarks.getJSONObject(i)
            obj.getString("key") to obj.getLong("at")
        }
        assertEquals(expectedOwnerKeys, exportedMap)
        for (forbidden in nonOwnerKeys) {
            assertFalse("chave '$forbidden' nunca pode aparecer no arquivo exportado", exported.contains("\"$forbidden\""))
        }
    }

    @Test(timeout = 60_000)
    fun `corrupted ownerMarks and record limit overflow reject backup without modifying database`() = withDatabase { db ->
        seedBackup(db)
        val localChat = "wa:" + "8".repeat(64)
        val validSoltaKey = soltaEventKey(localChat)
        val localMarkAt = 1_234L
        db.dao().insertEvent(InboundEventEntity(validSoltaKey, localMarkAt))

        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()
        val validRoot = JSONObject(valid)
        val snapshotTablesBefore = validRoot.getJSONObject("tables").toString()
        val validTablesJson = snapshotTablesBefore

        suspend fun assertCorruptedBothPaths(json: String, reason: String) {
            val fromJson = runCatching { transfer.restoreJson(json) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("restoreJson deveria rejeitar ($reason)", fromJson)
            assertEquals("restoreJson deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromJson!!.error)
            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("validateBackupStream deveria rejeitar ($reason)", fromStream)
            assertEquals("validateBackupStream deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromStream!!.error)
        }

        // 1) Formato errado do campo ou dos elementos.
        for ((reason, badValue) in listOf<Pair<String, Any>>(
            "objeto em vez de matriz" to JSONObject(),
            "texto em vez de matriz" to "invalido",
            "número em vez de matriz" to 123,
            "booleano em vez de matriz" to true,
            "elemento nulo" to JSONArray().put(JSONObject.NULL),
            "elemento texto" to JSONArray().put("x"),
            "elemento número" to JSONArray().put(123),
        )) {
            assertCorruptedBothPaths(JSONObject(valid).put("ownerMarks", badValue).toString(), reason)
        }

        // 2) key ou at inválidos, ausentes ou negativos.
        val badRows = listOf(
            "sem key" to JSONObject().put("at", 10L),
            "key nula" to JSONObject().put("key", JSONObject.NULL).put("at", 10L),
            "key vazia" to JSONObject().put("key", "").put("at", 10L),
            "key em branco" to JSONObject().put("key", "   ").put("at", 10L),
            "key numérica" to JSONObject().put("key", 123).put("at", 10L),
            "key booleana" to JSONObject().put("key", true).put("at", 10L),
            "sem at" to JSONObject().put("key", validSoltaKey),
            "at nulo" to JSONObject().put("key", validSoltaKey).put("at", JSONObject.NULL),
            "at negativo" to JSONObject().put("key", validSoltaKey).put("at", -1L),
            "at decimal" to JSONObject().put("key", validSoltaKey).put("at", 12.5),
            "at texto" to JSONObject().put("key", validSoltaKey).put("at", "100"),
            "at booleano" to JSONObject().put("key", validSoltaKey).put("at", true),
        )
        for ((reason, row) in badRows) {
            assertCorruptedBothPaths(JSONObject(valid).put("ownerMarks", JSONArray().put(row)).toString(), reason)
        }

        // 3) Chave repetida (inclusive com prefixo desconhecido) e campo ownerMarks duplicado no nível principal.
        for ((reason, dupKey) in listOf("chave válida repetida" to validSoltaKey, "chave ignorada repetida" to "outro:1")) {
            val dupArray = JSONArray()
                .put(JSONObject().put("key", dupKey).put("at", 10L))
                .put(JSONObject().put("key", dupKey).put("at", 20L))
            assertCorruptedBothPaths(JSONObject(valid).put("ownerMarks", dupArray).toString(), reason)
        }
        val duplicateRootKey = """{"application":"Salão em Dia","databaseVersion":15,"exportedAt":"2026-09-16T12:00:00Z","tables":$validTablesJson,"ownerMarks":[],"ownerMarks":[]}"""
        assertCorruptedBothPaths(duplicateRootKey, "ownerMarks duplicado na raiz")

        // 4) ownerMarks estragado ANTES do cabeçalho: respeita a prioridade de erro do cabeçalho (como settings).
        val badMarksBeforeValidHeader = """{"ownerMarks":[{"key":"$validSoltaKey","at":-1}],"tables":$validTablesJson,"application":"Salão em Dia","databaseVersion":15,"exportedAt":"2026-09-16T12:00:00Z"}"""
        assertCorruptedBothPaths(badMarksBeforeValidHeader, "ownerMarks estragado antes de cabeçalho válido")

        val badMarksBeforeOtherApp = """{"ownerMarks":[{"key":"$validSoltaKey","at":-1}],"tables":$validTablesJson,"application":"Outro App","databaseVersion":15,"exportedAt":"2026-09-16T12:00:00Z"}"""
        val otherAppErr = runCatching { transfer.restoreJson(badMarksBeforeOtherApp) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, otherAppErr?.error)

        val badMarksBeforeNewerVersion = """{"ownerMarks":[{"key":"$validSoltaKey","at":-1}],"tables":$validTablesJson,"application":"Salão em Dia","databaseVersion":99,"exportedAt":"2026-09-16T12:00:00Z"}"""
        val newerVersionErr = runCatching { transfer.restoreJson(badMarksBeforeNewerVersion) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NEWER_APP_VERSION, newerVersionErr?.error)

        // 5) Limite de 60 mil registros conta ownerMarks na leitura (antes e depois de tables).
        val noAppointmentsTables = JSONObject(validTablesJson).put("appointments", JSONArray())
        val baseWithoutAppointments = JSONObject(valid)
            .put("tables", noAppointmentsTables)
            .put("ownerMarks", JSONArray())
            .toString()
        // 5 linhas restauráveis fora de clients + 59.994 clients + 1 ownerMark = 60.000 (no limite exato: aceita).
        val atLimitJson = buildBackupWithManyClients(baseWithoutAppointments, LocalDataTransfer.MAX_RESTORE_RECORDS - 6)
            .replace("\"ownerMarks\":[]", "\"ownerMarks\":[{\"key\":\"$validSoltaKey\",\"at\":100}]")
        transfer.validateBackup(atLimitJson)

        // 5 linhas fora de clients + 59.995 clients + 1 ownerMark = 60.001 (passa do limite: recusa).
        val overClientsBackup = buildBackupWithManyClients(baseWithoutAppointments, LocalDataTransfer.MAX_RESTORE_RECORDS - 5)
        val overTablesJson = JSONObject(overClientsBackup).getJSONObject("tables").toString()
        val oneMarkJson = """[{"key":"$validSoltaKey","at":100}]"""
        for (overJson in listOf(
            """{"application":"Salão em Dia","databaseVersion":15,"exportedAt":"2026-09-16T12:00:00Z","tables":$overTablesJson,"ownerMarks":$oneMarkJson}""",
            """{"application":"Salão em Dia","databaseVersion":15,"exportedAt":"2026-09-16T12:00:00Z","ownerMarks":$oneMarkJson,"tables":$overTablesJson}""",
        )) {
            val overErr = runCatching { transfer.restoreJson(overJson) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("esperava TOO_MANY_RECORDS", overErr)
            assertEquals(BackupValidationError.TOO_MANY_RECORDS, overErr!!.error)
        }
        val overBeforeNewer = """{"ownerMarks":$oneMarkJson,"tables":$overTablesJson,"application":"Salão em Dia","databaseVersion":99,"exportedAt":"2026-09-16T12:00:00Z"}"""
        val overNewerErr = runCatching { transfer.restoreJson(overBeforeNewer) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NEWER_APP_VERSION, overNewerErr?.error)

        // Banco local (tabelas e marca local) continua intacto após todas as recusas.
        assertEquals(snapshotTablesBefore, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
        assertEquals(localMarkAt, db.dao().inboundEventAt(validSoltaKey))

        // 6) Limite de 60 mil registros também conta ownerMarks na exportação.
        val exportDb = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            exportDb.withTransaction {
                exportDb.openHelper.writableDatabase.compileStatement(
                    "INSERT INTO clients (id, name, phone, source, nameConfirmed) VALUES (?, ?, ?, NULL, 1)",
                ).use { stmt ->
                    for (i in 0 until LocalDataTransfer.MAX_RESTORE_RECORDS - 1) {
                        stmt.bindString(1, "c$i")
                        stmt.bindString(2, "C")
                        stmt.bindString(3, "")
                        stmt.executeInsert()
                    }
                }
                exportDb.dao().insertEvent(InboundEventEntity(validSoltaKey, 100L))
            }
            val atLimitSummary = LocalDataTransfer(exportDb).exportToStream(ByteArrayOutputStream())
            assertEquals(LocalDataTransfer.MAX_RESTORE_RECORDS.toLong(), atLimitSummary.restorableRecordCount)
            assertTrue(atLimitSummary.supportsRestore)

            exportDb.dao().insertEvent(InboundEventEntity(separadaEventKey(localChat), 200L))
            val overLimitSummary = LocalDataTransfer(exportDb).exportToStream(ByteArrayOutputStream())
            assertEquals((LocalDataTransfer.MAX_RESTORE_RECORDS + 1).toLong(), overLimitSummary.restorableRecordCount)
            assertFalse(overLimitSummary.supportsRestore)
        } finally {
            exportDb.close()
        }
    }

    @Test(timeout = 30_000)
    fun `ownerMarks with timestamps after year 2100 are discarded without failing restore and never overflow gravarEscolhaDoDono`() = withDatabase { db ->
        val limit2100 = 4_102_444_800_000L
        val restoreNow = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val chatMax = "wa:" + "a1".repeat(32)
        val chatOver = "wa:" + "a2".repeat(32)
        val chatAtLimit = "wa:" + "a3".repeat(32)
        val chatNormal = "wa:" + "a4".repeat(32)
        val marcadorId = preBlockId("k-hora-absurda")

        seedBackup(db)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = marcadorId,
                displayLabel = "Sérgio",
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        val baseJson = LocalDataTransfer(db, now = { restoreNow }).exportJson()
        val marks = JSONArray()
            .put(JSONObject().put("key", soltaEventKey(chatMax)).put("at", Long.MAX_VALUE))
            .put(JSONObject().put("key", marcadoEventKey(marcadorId)).put("at", limit2100 + 1L))
            .put(JSONObject().put("key", variosEventKey(marcadorId)).put("at", Long.MAX_VALUE))
            .put(JSONObject().put("key", juntoEventKey(marcadorId, chatOver)).put("at", limit2100 + 1L))
            .put(JSONObject().put("key", soltaEventKey(chatAtLimit)).put("at", limit2100))
            .put(JSONObject().put("key", separadaEventKey(chatNormal)).put("at", restoreNow))
        val backupJson = JSONObject(baseJson).put("ownerMarks", marks).toString()

        val transfer = LocalDataTransfer(db, now = { restoreNow })
        // Tanto restoreJson quanto restoreStream descartam as marcas > 2100 sem derrubar a restauração.
        for (usarStream in listOf(false, true)) {
            transfer.erase()
            if (usarStream) {
                transfer.restoreStream(ByteArrayInputStream(backupJson.toByteArray(Charsets.UTF_8)))
            } else {
                transfer.restoreJson(backupJson)
            }
            assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
            assertNull("at = Long.MAX_VALUE deve ser descartada", db.dao().inboundEventAt(soltaEventKey(chatMax)))
            assertNull("at > 2100 deve ser descartada", db.dao().inboundEventAt(marcadoEventKey(marcadorId)))
            assertNull(db.dao().inboundEventAt(variosEventKey(marcadorId)))
            assertNull(db.dao().inboundEventAt(juntoEventKey(marcadorId, chatOver)))
            assertEquals("limite exato de 2100 continua válido", limit2100, db.dao().inboundEventAt(soltaEventKey(chatAtLimit)))
            assertEquals(restoreNow, db.dao().inboundEventAt(separadaEventKey(chatNormal)))
        }

        // Sem a marca absurda no banco, gravarEscolhaDoDono nunca estoura para Long.MIN_VALUE.
        gravarEscolhaDoDono(db.dao(), marcadoEventKey(marcadorId), restoreNow)
        val gravada = requireNotNull(db.dao().inboundEventAt(marcadoEventKey(marcadorId)))
        assertEquals(limit2100 + 1L, gravada)
        assertTrue("hora gravada tem de ser positiva e maior que o último marco válido", gravada > limit2100)
    }

    @Test(timeout = 30_000)
    fun `junto linking a multi-number marker to a conversation survives backup restore and still unlocks both numbers`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val chat1 = "wa:" + "b1".repeat(32)
        val chat2 = "wa:" + "b2".repeat(32)
        val mLaura = preBlockId("k-laura-varios")

        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = mLaura,
                displayLabel = "Laura",
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        db.dao().insertEvent(InboundEventEntity(variosEventKey(mLaura), t0))
        db.dao().insertEvent(InboundEventEntity(marcadoEventKey(mLaura), t0))

        // 1º número escreve e nasce bloqueado; a importação grava junto: ligando a conversa ao marcador.
        val fakeAntes = FakeMessagingAdapter()
        val procAntes = OperationalMessageProcessor(db, fakeAntes, { true }, now = { t0 + 1_000L })
        assertNull(
            procAntes.process(
                OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Laura", listOf(OperationalEvent("ev-l1", "Oi", t0 + 1_000L, false))),
            ),
        )
        assertTrue(db.dao().messagingBinding(chat1)!!.blocked)
        db.dao().insertEvent(InboundEventEntity(juntoEventKey(mLaura, chat1), t0))

        // Exporta e restaura em banco limpo: junto: volta com o marcador.
        val exported = LocalDataTransfer(db, now = { t0 + 2_000L }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { t0 + 3_000L })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(exported)
        assertEquals(t0, db.dao().inboundEventAt(juntoEventKey(mLaura, chat1)))
        assertEquals(1, db.dao().inboundEventCount(variosEventKey(mLaura)))

        // Após a restauração, desbloquear à mão solta a conversa E apaga o marcador, liberando o 2º número.
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        assertEquals(2, ClientesAcoes(db).desbloquear(listOf(chat1, mLaura), t0 + 4_000L))
        assertNull(db.dao().messagingBinding(mLaura))
        assertEquals(0, db.dao().inboundEventCount(juntoEventKey(mLaura, chat1)))
        assertEquals(0, db.dao().inboundEventCount(variosEventKey(mLaura)))

        val fakeDepois = FakeMessagingAdapter()
        val procDepois = OperationalMessageProcessor(db, fakeDepois, { true }, now = { t0 + 5_000L })
        assertEquals(
            SendResult.Sent,
            procDepois.process(
                OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Laura", listOf(OperationalEvent("ev-l2", "Oi 2º", t0 + 5_000L, false))),
            ),
        )
        assertFalse(db.dao().messagingBinding(chat2)!!.blocked)
    }

    @Test(timeout = 30_000)
    fun `agenda proof mark outra survives backup restore keeping innocent homonym free and older own block active`() = withDatabase { db ->
        val t0 = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val tObra = t0 + 10_000L
        val tBeto = t0 + 20_000L
        val exportNow = t0 + 30_000L
        // Relógio local atrás das horas originais das marcas: a hora original precisa ser mantida.
        val restoreNow = t0 + 5_000L
        val chatA = "wa:" + "c1".repeat(32)
        val chatBloqueadaReal = "wa:" + "c2".repeat(32)
        val betoObra = ContatoCelular(61L, "k-bkp-beto-obra", "Beto Obra", listOf(NumeroContato("(34) 99877-1111", null, 2, null)))
        val betoA = ContatoCelular(62L, "k-bkp-beto-a", "Beto", listOf(NumeroContato("(34) 99877-1111", null, 2, null)))
        val betoB = ContatoCelular(63L, "k-bkp-beto-b", "Beto", listOf(NumeroContato("(34) 99111-9999", null, 2, null)))
        val mObra = preBlockId(betoObra.chave)
        val mBeto = preBlockId(betoB.chave)
        val mLegado = preBlockId("k-bkp-legado")
        val mOrfao = preBlockId("k-bkp-orfao")

        val previousContactsSource = FonteDeContatos.atual
        try {
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(listOf(betoObra, betoA, betoB), truncado = false)
            }
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500, active = true))
            dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", active = true))
            dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            dao.saveMessagingBinding(
                MessagingBindingEntity(mObra, "Beto Obra", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(mBeto, "Beto", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(mLegado, "Legado", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(chatBloqueadaReal, "Real Bloqueada", null, paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L),
            )
            dao.saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatA,
                    displayLabel = "+55 34 99877-1111",
                    clientId = null,
                    paused = false,
                    lastSeenAt = t0,
                    automationSince = t0,
                    lastProcessedAt = t0,
                ),
            )
            gravarMarcaComHora(dao, marcadoEventKey(mObra), tObra)
            gravarMarcaComHora(dao, marcadoEventKey(mBeto), tBeto)

            // Agenda prova que mBeto (11h) é de outra pessoa: grava outra:(mBeto, chatA), sem gravar solta:.
            ConversationBindings(db).observe(chatA, "Beto", tBeto + 1_000L)
            assertFalse(requireNotNull(dao.messagingBinding(chatA)).blocked)
            assertEquals(tBeto, dao.inboundEventAt(outraEventKey(mBeto, chatA)))
            assertNull(dao.inboundEventAt(soltaEventKey(chatA)))

            // Também testa at = 0L (marcador legado) e chaves parecidas que nunca podem vazar.
            dao.insertEvent(InboundEventEntity(outraEventKey(mLegado, chatA), 0L))
            dao.insertEvent(InboundEventEntity("outra", t0))
            dao.insertEvent(InboundEventEntity("outra;falso", t0))

            val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
            val root = JSONObject(exported)
            val exportedMarks = root.getJSONArray("ownerMarks")
            val exportedMap = (0 until exportedMarks.length()).associate { i ->
                val obj = exportedMarks.getJSONObject(i)
                obj.getString("key") to obj.getLong("at")
            }
            assertEquals(tBeto, exportedMap[outraEventKey(mBeto, chatA)])
            assertEquals(0L, exportedMap[outraEventKey(mLegado, chatA)])
            assertFalse(exportedMap.containsKey(soltaEventKey(chatA)))
            assertFalse("chave 'outra' nunca vaza", exported.contains("\"outra\""))
            assertFalse("chave 'outra;falso' nunca vaza", exported.contains("\"outra;falso\""))

            val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
            restoreTransfer.erase()
            restoreTransfer.restoreJson(exported)

            assertEquals("hora original de outra: sobrevive mesmo com relógio atrasado", tBeto, dao.inboundEventAt(outraEventKey(mBeto, chatA)))
            assertEquals("marca outra: de marcador legado (0L) também sobrevive", 0L, dao.inboundEventAt(outraEventKey(mLegado, chatA)))
            assertNull("conversa ativa sem cliente não restaura vínculo, mas outra: sobrevive", dao.messagingBinding(chatA))

            val fake = FakeMessagingAdapter()
            val tMsg1 = t0 + 40_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { tMsg1 }).process(
                    OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Beto", listOf(OperationalEvent("ev-outra-1", "Oi", tMsg1, own = false))),
                ),
            )
            assertFalse("após restaurar, homônimo inocente segue livre do marcador Beto", requireNotNull(dao.messagingBinding(chatA)).blocked)
            assertNotNull("marcador Beto segue intacto", dao.messagingBinding(mBeto))

            val tMsg2 = t0 + 41_000L
            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { tMsg2 }).process(
                    OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Beto Obra", listOf(OperationalEvent("ev-outra-2", "Beto Souza", tMsg2, own = false))),
                ),
            )
            assertTrue("após restaurar, o bloqueio mais antigo Beto Obra continua bloqueando A", requireNotNull(dao.messagingBinding(chatA)).blocked)
            assertNull("marcador Beto Obra consumido", dao.messagingBinding(mObra))
            assertEquals("só a mensagem como Beto recebeu resposta", 1, fake.sent.size)

            // Bordas: órfão, não-marcador, formato inválido e hora > 2100 são descartados sem recusar a restauração.
            val chatExtra = "wa:" + "c9".repeat(32)
            val marksWithExtras = JSONArray()
            for (i in 0 until exportedMarks.length()) {
                marksWithExtras.put(JSONObject(exportedMarks.getJSONObject(i).toString()))
            }
            marksWithExtras.put(JSONObject().put("key", outraEventKey(mOrfao, chatA)).put("at", 100L))
            marksWithExtras.put(JSONObject().put("key", outraEventKey(chatBloqueadaReal, chatA)).put("at", 100L))
            marksWithExtras.put(JSONObject().put("key", "outra:$mBeto:fora-do-padrao").put("at", 100L))
            marksWithExtras.put(JSONObject().put("key", outraEventKey(mBeto, chatExtra)).put("at", 4_102_444_800_001L))
            val withExtrasJson = JSONObject(exported).put("ownerMarks", marksWithExtras).toString()

            restoreTransfer.erase()
            restoreTransfer.restoreStream(ByteArrayInputStream(withExtrasJson.toByteArray(Charsets.UTF_8)))
            assertEquals(tBeto, dao.inboundEventAt(outraEventKey(mBeto, chatA)))
            assertEquals(0L, dao.inboundEventAt(outraEventKey(mLegado, chatA)))
            assertNull(dao.inboundEventAt(outraEventKey(mOrfao, chatA)))
            assertNull(dao.inboundEventAt(outraEventKey(chatBloqueadaReal, chatA)))
            assertNull(dao.inboundEventAt(outraEventKey(mBeto, chatExtra)))

            restoreTransfer.erase()
            assertEquals(0, countTableRows(db, "inbound_events"))
        } finally {
            FonteDeContatos.atual = previousContactsSource
        }
    }

    @Test(timeout = 30_000)
    fun `restore preserves HUMAN waiting sessions for restored linked bindings across processor, UI, return by zero and owner give back`() = withDatabase { db ->
        seedBackup(db)
        val dao = db.dao()
        dao.saveService(ServiceEntity("corte-social", "Corte Social", 30, 4000, true))
        dao.saveProfessional(ProfessionalEntity("pro-marcos", "Marcos", true))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-marcos", "corte-social")) // Salão: profissional só atende o que está marcado.
        dao.saveWorkingHours(WorkingHoursEntity("wh-marcos", "pro-marcos", 1, 540, 1080))
        dao.saveClient(ClientEntity("c-henrique", "Henrique Prado", "+5534991112233"))
        dao.saveClient(ClientEntity("c-tiago", "Tiago Nogueira", "+5534994445566"))

        val tAsk = 1_750_000_000_000L
        val tExport = tAsk + 120_000L
        val tRestore = tExport + 60_000L
        val chatPediu = "wa:" + "d1".repeat(32)
        val chatAtendido = "wa:" + "d2".repeat(32)
        dao.saveMessagingBinding(MessagingBindingEntity(chatPediu, "Henrique Prado", "c-henrique", paused = false, lastSeenAt = tAsk - 1_000L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatAtendido, "Tiago Nogueira", "c-tiago", paused = false, lastSeenAt = tAsk - 1_000L))

        val preFake = FakeMessagingAdapter()
        val preNotices = mutableListOf<OwnerNotice>()
        val preProcessor = OperationalMessageProcessor(db, preFake, { true }, now = { tAsk }, onOwnerNotice = { preNotices += it })
        assertEquals(
            SendResult.Sent,
            preProcessor.process(OperationalBatch(chatPediu, OperationalIdentitySource.SHORTCUT, "Henrique Prado", listOf(OperationalEvent("ask-h", "atendente", tAsk, own = false)))),
        )
        assertEquals(
            SendResult.Sent,
            preProcessor.process(OperationalBatch(chatAtendido, OperationalIdentitySource.SHORTCUT, "Tiago Nogueira", listOf(OperationalEvent("ask-t", "atendente", tAsk, own = false)))),
        )
        assertEquals(2, preNotices.count { it is OwnerNotice.BarberRequested })
        assertEquals("HUMAN", dao.conversation(chatPediu)?.step)
        assertEquals("HUMAN", dao.conversation(chatAtendido)?.step)

        val exported = LocalDataTransfer(db, now = { tExport }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { tRestore })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(exported)

        val restoredPediu = requireNotNull(dao.conversation(chatPediu))
        assertEquals("HUMAN", restoredPediu.step)
        assertEquals("c-henrique", restoredPediu.clientId)
        assertFalse(restoredPediu.paused)
        assertEquals(tAsk, restoredPediu.updatedAt)
        assertNull(restoredPediu.service)
        assertNull(restoredPediu.professional)
        assertNull(restoredPediu.date)
        assertNull(restoredPediu.time)
        assertEquals("", restoredPediu.bookingKey)
        assertEquals("BOOK", restoredPediu.mode)
        assertNull(restoredPediu.targetAppointmentId)

        val waitingAfter = waitingForBarber(
            bindings = dao.messagingBindings().first(),
            sessions = dao.conversations().first(),
            clients = dao.clients().first(),
            now = tRestore + 10_000L,
        )
        assertEquals(setOf(chatPediu, chatAtendido), waitingAfter.map { it.conversationId }.toSet())
        assertEquals(tAsk, waitingAfter.first { it.conversationId == chatPediu }.requestedAt)
        val estadoPediu = estadoDaConversa(
            binding = requireNotNull(dao.messagingBinding(chatPediu)),
            session = restoredPediu,
            shared = emptySet(),
            now = tRestore + 10_000L,
            roboGeralLigado = true,
        )
        assertEquals(ConversaEstado.PediuBarbeiro(voltaEm = null), estadoPediu)
        assertEquals("Pediu atendimento", estadoPediu.seloComVoce())

        // Cliente escreve depois de restaurar: não recebe o menu nem gera aviso repetido ao dono.
        val postFake = FakeMessagingAdapter()
        val postNotices = mutableListOf<OwnerNotice>()
        var postNow = tRestore + 20_000L
        val postProcessor = OperationalMessageProcessor(db, postFake, { true }, now = { postNow }, onOwnerNotice = { postNotices += it })
        assertEquals(
            SendResult.Sent,
            postProcessor.process(OperationalBatch(chatPediu, OperationalIdentitySource.SHORTCUT, "Henrique Prado", listOf(OperationalEvent("pos-1", "tem alguém aí?", postNow, own = false)))),
        )
        assertEquals(listOf(chatPediu to HumanWaiting.REMINDER), postFake.sent)
        assertTrue("não pode avisar o dono de novo para pedido já em andamento", postNotices.none { it is OwnerNotice.BarberRequested })
        assertEquals(tAsk, dao.conversation(chatPediu)?.updatedAt)

        postNow += 5_000L
        assertNull(
            postProcessor.process(OperationalBatch(chatPediu, OperationalIdentitySource.SHORTCUT, "Henrique Prado", listOf(OperationalEvent("pos-2", "atendente", postNow, own = false)))),
        )
        assertEquals(1, postFake.sent.size)
        assertTrue("novo 'atendente' em HUMAN não repete aviso ao dono", postNotices.none { it is OwnerNotice.BarberRequested })

        // "0" devolve ao robô e mostra o menu normal.
        postNow += 5_000L
        assertEquals(
            SendResult.Sent,
            postProcessor.process(OperationalBatch(chatPediu, OperationalIdentitySource.SHORTCUT, "Henrique Prado", listOf(OperationalEvent("pos-0", "0", postNow, own = false)))),
        )
        assertEquals(2, postFake.sent.size)
        assertNotEquals(HumanWaiting.REMINDER, postFake.sent.last().second)
        assertNotEquals(HumanWaiting.CONFIRMATION, postFake.sent.last().second)
        assertNotEquals("HUMAN", dao.conversation(chatPediu)?.step)
        assertTrue(postNotices.any { it is OwnerNotice.LeftWaiting && it.conversationId == chatPediu })
        assertTrue(postNotices.none { it is OwnerNotice.BarberRequested })

        // "Já atendi, devolver ao robô" funciona na outra conversa restaurada em HUMAN.
        assertEquals(
            ReturnToRobotResult.RETURNED,
            ConversationBindings(db).returnToRobot(chatAtendido, requireWaitingForBarber = true, now = postNow + 1_000L),
        )
        assertNull(dao.conversation(chatAtendido))
        assertTrue(
            waitingForBarber(
                bindings = dao.messagingBindings().first(),
                sessions = dao.conversations().first(),
                clients = dao.clients().first(),
                now = postNow + 2_000L,
            ).isEmpty(),
        )
    }

    @Test(timeout = 30_000)
    fun `restore handles HUMAN session edge cases without failing on legacy or malformed session rows`() = withDatabase { db ->
        seedBackup(db)
        val dao = db.dao()
        dao.saveService(ServiceEntity("corte-ativo", "Corte", 30, 3500, true))
        dao.saveProfessional(ProfessionalEntity("pro-ativo", "Rafael", true))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-ativo", "corte-ativo")) // Salão: profissional só atende o que está marcado.
        dao.saveWorkingHours(WorkingHoursEntity("wh-ativo", "pro-ativo", 1, 540, 1080))
        dao.saveClient(ClientEntity("c-limite", "Danilo Costa", "+5534991000001"))
        dao.saveClient(ClientEntity("c-limite-legado", "Renato Silva", "+5534991000002"))
        dao.saveClient(ClientEntity("c-vencida", "Fábio Moura", "+5534991000003"))
        dao.saveClient(ClientEntity("c-bloqueado", "Mauro Dias", "+5534991000004"))
        dao.saveClient(ClientEntity("c-outro-passo", "Sérgio Rocha", "+5534991000005"))
        dao.saveClient(ClientEntity("c-errado", "Caio Pinto", "+5534991000006"))
        dao.saveClient(ClientEntity("c-sem-hora", "Otávio Reis", "+5534991000007"))
        dao.saveClient(ClientEntity("c-futuro", "Vítor Melo", "+5534991000008"))

        val t0 = 1_750_000_000_000L
        val exportNow = t0 + 2 * PAUSE_AUTO_RESUME_MS
        val restoreNow = exportNow + 60_000L

        val chatLimite = "wa:" + "d3".repeat(32)
        val chatLimiteLegado = "wa:" + "d4".repeat(32)
        val chatVencida = "wa:" + "d5".repeat(32)
        val chatBloqueado = "wa:" + "d6".repeat(32)
        val chatOutroPasso = "wa:" + "d7".repeat(32)
        val chatClienteErrado = "wa:" + "d8".repeat(32)
        val chatOrfao = "wa:" + "d9".repeat(32)
        val chatSemHora = "wa:" + "da".repeat(32)
        val chatFuturo = "wa:" + "db".repeat(32)

        dao.saveMessagingBinding(MessagingBindingEntity(chatLimite, "Danilo Costa", "c-limite", paused = true, lastSeenAt = t0, invalidStreak = 3, pausedAt = 0L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatLimiteLegado, "Renato Silva", "c-limite-legado", paused = true, lastSeenAt = t0, invalidStreak = 3, pausedAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatVencida, "Fábio Moura", "c-vencida", paused = true, lastSeenAt = t0, invalidStreak = 0, pausedAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatBloqueado, "Mauro Dias", "c-bloqueado", paused = true, lastSeenAt = t0, blocked = true))
        dao.saveMessagingBinding(MessagingBindingEntity(chatOutroPasso, "Sérgio Rocha", "c-outro-passo", paused = false, lastSeenAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatClienteErrado, "Caio Pinto", "c-errado", paused = false, lastSeenAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatOrfao, "Sumido", "c-nao-veio", paused = false, lastSeenAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatSemHora, "Otávio Reis", "c-sem-hora", paused = false, lastSeenAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatFuturo, "Vítor Melo", "c-futuro", paused = false, lastSeenAt = t0))

        dao.saveConversation(ConversationSessionEntity(chatLimite, "c-limite", "HUMAN", null, null, null, null, false, t0, "bk-1"))
        dao.saveConversation(ConversationSessionEntity(chatLimiteLegado, "c-limite-legado", "HUMAN", null, null, null, null, false, t0, "bk-2"))
        dao.saveConversation(ConversationSessionEntity(chatVencida, "c-vencida", "HUMAN", null, null, null, null, false, t0, "bk-3"))
        dao.saveConversation(ConversationSessionEntity(chatBloqueado, "c-bloqueado", "HUMAN", null, null, null, null, false, t0, "bk-4"))
        dao.saveConversation(ConversationSessionEntity(chatOutroPasso, "c-outro-passo", "SERVICE", "corte-ativo", null, null, null, false, t0, "bk-5"))
        dao.saveConversation(ConversationSessionEntity(chatClienteErrado, "c-limite", "HUMAN", null, null, null, null, false, t0, "bk-6"))
        dao.saveConversation(ConversationSessionEntity(chatOrfao, "c-nao-veio", "HUMAN", null, null, null, null, false, t0, "bk-7"))
        dao.saveConversation(ConversationSessionEntity(chatSemHora, "c-sem-hora", "HUMAN", null, null, null, null, false, t0, "bk-8"))
        dao.saveConversation(ConversationSessionEntity(chatFuturo, "c-futuro", "HUMAN", null, null, null, null, false, restoreNow + 3_600_000L, "bk-9"))

        val root = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson())
        val bindingsArr = root.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until bindingsArr.length()) {
            val row = bindingsArr.getJSONObject(i)
            if (row.getString("conversationId") == chatLimiteLegado) {
                row.remove("pausedAt")
            }
        }
        val sessionsArr = root.getJSONObject("tables").getJSONArray("conversation_sessions")
        for (i in 0 until sessionsArr.length()) {
            val row = sessionsArr.getJSONObject(i)
            if (row.getString("conversationId") == chatSemHora) {
                row.remove("updatedAt")
                row.remove("mode")
            }
        }
        // Valores estranhos e duplicados em conversation_sessions nunca podem derrubar uma cópia que antes restaurava.
        sessionsArr.put(JSONObject.NULL)
        sessionsArr.put(42)
        sessionsArr.put("lixo")
        sessionsArr.put(JSONArray().put("x"))
        sessionsArr.put(
            JSONObject()
                .put("conversationId", 123)
                .put("clientId", JSONArray())
                .put("step", JSONObject())
                .put("updatedAt", "ontem"),
        )
        sessionsArr.put(
            JSONObject()
                .put("conversationId", chatSemHora)
                .put("clientId", "c-sem-hora")
                .put("step", "HUMAN")
                .put("updatedAt", -999L),
        )

        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(root.toString())

        val limiteBinding = requireNotNull(dao.messagingBinding(chatLimite))
        assertTrue(limiteBinding.paused)
        assertEquals(0L, limiteBinding.pausedAt)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, limiteBinding.invalidStreak)
        assertEquals("HUMAN", dao.conversation(chatLimite)?.step)

        val legadoBinding = requireNotNull(dao.messagingBinding(chatLimiteLegado))
        assertTrue("pedido de barbeiro pausado por limite em cópia antiga segue pausado sem prazo", legadoBinding.paused)
        assertEquals(0L, legadoBinding.pausedAt)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, legadoBinding.invalidStreak)
        assertEquals("HUMAN", dao.conversation(chatLimiteLegado)?.step)

        val vencidaBinding = requireNotNull(dao.messagingBinding(chatVencida))
        assertFalse("pausa de 1h vencida volta ao robô", vencidaBinding.paused)
        assertEquals(0L, vencidaBinding.pausedAt)
        assertNull("sessão HUMAN de pausa já vencida não pode ressuscitar", dao.conversation(chatVencida))

        assertNull("bloqueada não recupera HUMAN", dao.conversation(chatBloqueado))
        assertNull("outra etapa continua descartada", dao.conversation(chatOutroPasso))
        assertNull("sessão de outro cliente não é restaurada", dao.conversation(chatClienteErrado))
        assertNull("sessão cujo cliente não veio é descartada", dao.conversation(chatOrfao))
        assertEquals(0L, requireNotNull(dao.conversation(chatSemHora)).updatedAt)
        assertEquals("hora muito no futuro cai para 0 em vez de mentir 'Pediu agora'", 0L, requireNotNull(dao.conversation(chatFuturo)).updatedAt)

        // Prova no processador: a conversa de pausa vencida volta a responder com o menu normal.
        val fake = FakeMessagingAdapter()
        val tMsg = restoreNow + 10_000L
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(db, fake, { true }, now = { tMsg }).process(
                OperationalBatch(chatVencida, OperationalIdentitySource.SHORTCUT, "Fábio Moura", listOf(OperationalEvent("venc-1", "oi", tMsg, own = false))),
            ),
        )
        assertNotEquals(HumanWaiting.REMINDER, fake.sent.single().second)
    }

    @Test(timeout = 30_000)
    fun `restore protects new conversations from old robot echoes after preference cleanup and app reopen while still pausing on owner speech after cutoff`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dao = db.dao()
        dao.saveService(ServiceEntity("corte-eco", "Corte", 30, 3500, true))
        dao.saveProfessional(ProfessionalEntity("pro-eco", "Rafael", true))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-eco", "corte-eco")) // Salão: profissional só atende o que está marcado.
        dao.saveWorkingHours(WorkingHoursEntity("wh-eco", "pro-eco", 1, 540, 1080))

        val tBackup = 1_750_000_000_000L
        val tBefore = tBackup + 60_000L
        val tRestore = tBackup + 180_000L
        val chatNovo = "wa:" + "e1".repeat(32)
        val chatNovoPausado = "wa:" + "e2".repeat(32)
        val chatDona = "wa:" + "e3".repeat(32)

        try {
            // Exporta uma cópia MAIS VELHA, antes das conversas novas existirem.
            val olderBackup = LocalDataTransfer(db, now = { tBackup }, context = context).exportJson()

            // Antes de restaurar, o robô responde à conversa nova (o texto fica na notificação do WhatsApp como fala própria).
            val beforeFake = FakeMessagingAdapter()
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, beforeFake, { true }, now = { tBefore }).process(
                    OperationalBatch(chatNovo, OperationalIdentitySource.SHORTCUT, "Lucas Nogueira", listOf(OperationalEvent("pre-in", "oi", tBefore, own = false))),
                ),
            )
            val robotReply = beforeFake.sent.single().second

            // Restaura a cópia mais velha e roda a limpeza real das preferências do robô.
            LocalDataTransfer(db, now = { tRestore }, context = context).restoreJson(olderBackup)
            clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }
            assertNull(dao.messagingBinding(chatNovo))
            assertTrue(dao.outboxMessages().isEmpty())

            // Mesmo com o robô ainda pausado logo após restaurar, eco anterior ao corte não pré-pausa conversa nova.
            val pausedSettings = MessagingSettings(context)
            assertTrue(pausedSettings.paused)
            val tWhilePaused = tRestore + 10_000L
            OperationalMessageProcessor(db, FakeMessagingAdapter(), { false }, now = { tWhilePaused }, settings = pausedSettings).process(
                OperationalBatch(
                    chatNovoPausado,
                    OperationalIdentitySource.SHORTCUT,
                    "Bruno Teixeira",
                    listOf(
                        OperationalEvent("old-echo-paused", robotReply, tBefore, own = true),
                        OperationalEvent("in-while-paused", "oi", tWhilePaused, own = false),
                    ),
                ),
            )
            assertNull("eco velho com robô pausado não pode criar vínculo pausado", dao.messagingBinding(chatNovoPausado))

            // Controle: fala do dono DEPOIS do corte com robô pausado cria vínculo pausado preservando automationSince = 0.
            val tOwnerPaused = tRestore + 15_000L
            OperationalMessageProcessor(db, FakeMessagingAdapter(), { false }, now = { tOwnerPaused }, settings = pausedSettings).process(
                OperationalBatch(
                    chatDona,
                    OperationalIdentitySource.SHORTCUT,
                    "Felipe Duarte",
                    listOf(OperationalEvent("owner-after-paused", "Já te respondo", tOwnerPaused, own = true)),
                ),
            )
            val donaBinding = requireNotNull(dao.messagingBinding(chatDona))
            assertTrue(donaBinding.paused)
            assertEquals("automationSince = 0 precisa continuar intacto para reconhecimento", 0L, donaBinding.automationSince)
            assertTrue(ehConversaDaDonaSemCliente(donaBinding))

            // Simula reabrir o app com novas instâncias de MessagingSettings e OperationalMessageProcessor e religar o robô.
            val reopenedSettings = MessagingSettings(context).apply {
                operationalEnabled = true
                paused = false
            }
            val afterFake = FakeMessagingAdapter()
            val tMsg = tRestore + 30_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, afterFake, { true }, now = { tMsg }, settings = reopenedSettings).process(
                    OperationalBatch(
                        chatNovo,
                        OperationalIdentitySource.SHORTCUT,
                        "Lucas Nogueira",
                        listOf(
                            OperationalEvent("old-robot-echo", robotReply, tBefore, own = true),
                            OperationalEvent("new-client-msg", "oi", tMsg, own = false),
                        ),
                    ),
                ),
            )
            assertEquals("eco anterior à restauração não pode pausar a conversa nova", 1, afterFake.sent.size)
            assertFalse(requireNotNull(dao.messagingBinding(chatNovo)).paused)

            // Controle: fala real do dono DEPOIS do corte continua pausando normalmente.
            val tOwnerAfter = tRestore + 50_000L
            assertNull(
                OperationalMessageProcessor(db, afterFake, { true }, now = { tOwnerAfter + 1_000L }, settings = reopenedSettings).process(
                    OperationalBatch(
                        chatNovo,
                        OperationalIdentitySource.SHORTCUT,
                        "Lucas Nogueira",
                        listOf(
                            OperationalEvent("owner-after-restore", "Pode vir às 15h", tOwnerAfter, own = true),
                            OperationalEvent("client-after-owner", "fechado", tOwnerAfter + 1_000L, own = false),
                        ),
                    ),
                ),
            )
            val pausedAfterOwner = requireNotNull(dao.messagingBinding(chatNovo))
            assertTrue("fala do dono depois do corte precisa pausar a conversa", pausedAfterOwner.paused)
            assertEquals(tOwnerAfter, pausedAfterOwner.pausedAt)
        } finally {
            MessagingSettings(context).clearLocalData()
            RobotWatchState(context).recordOwnSpeechCutoff(0L)
        }
    }

    @Test(timeout = 30_000)
    fun `erase protects new conversations from old robot echoes and discards a cutoff recorded with clock ahead when clock is corrected`() = withDatabase { db ->
        seedBackup(db)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dao = db.dao()
        dao.saveService(ServiceEntity("corte-apagar", "Corte", 30, 3500, true))
        dao.saveProfessional(ProfessionalEntity("pro-apagar", "Rafael", true))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-apagar", "corte-apagar")) // Salão: profissional só atende o que está marcado.
        dao.saveWorkingHours(WorkingHoursEntity("wh-apagar", "pro-apagar", 1, 540, 1080))

        val tBefore = 1_750_000_100_000L
        val tErase = tBefore + 60_000L
        val chatApagar = "wa:" + "e4".repeat(32)
        val chatRelogio = "wa:" + "e5".repeat(32)

        try {
            val preFake = FakeMessagingAdapter()
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, preFake, { true }, now = { tBefore }).process(
                    OperationalBatch(chatApagar, OperationalIdentitySource.SHORTCUT, "Gustavo Alves", listOf(OperationalEvent("erase-pre", "oi", tBefore, own = false))),
                ),
            )
            val oldRobotReply = preFake.sent.single().second

            // Apagar todos os dados + limpeza real das preferências do robô.
            assertEquals(RestoreCompletion.COMPLETE, LocalDataTransfer(db, now = { tErase }).erase(context))
            clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }

            // Reabre e reconfigura catálogo básico para o robô responder depois de apagar.
            dao.saveService(ServiceEntity("corte-novo", "Corte", 30, 3500, true))
            dao.saveProfessional(ProfessionalEntity("pro-novo", "Rafael", true))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-novo", "corte-novo")) // Salão: profissional só atende o que está marcado.
            dao.saveWorkingHours(WorkingHoursEntity("wh-novo", "pro-novo", 1, 540, 1080))
            dao.saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
            val settingsAfterErase = MessagingSettings(context).apply {
                operationalEnabled = true
                paused = false
            }

            val afterFake = FakeMessagingAdapter()
            val tMsg = tErase + 30_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, afterFake, { true }, now = { tMsg }, settings = settingsAfterErase).process(
                    OperationalBatch(
                        chatApagar,
                        OperationalIdentitySource.SHORTCUT,
                        "Gustavo Alves",
                        listOf(
                            OperationalEvent("erase-old-echo", oldRobotReply, tBefore, own = true),
                            OperationalEvent("erase-new-in", "oi", tMsg, own = false),
                        ),
                    ),
                ),
            )
            assertEquals("eco anterior ao apagar tudo não pode pausar conversa nova", 1, afterFake.sent.size)
            assertFalse(requireNotNull(dao.messagingBinding(chatApagar)).paused)

            // Controle: fala do dono depois do corte de apagar tudo pausa normalmente.
            val tOwner = tErase + 45_000L
            assertNull(
                OperationalMessageProcessor(db, afterFake, { true }, now = { tOwner }, settings = settingsAfterErase).process(
                    OperationalBatch(
                        chatApagar,
                        OperationalIdentitySource.SHORTCUT,
                        "Gustavo Alves",
                        listOf(OperationalEvent("erase-owner-after", "Oi, te encaixo agora", tOwner, own = true)),
                    ),
                ),
            )
            assertTrue(requireNotNull(dao.messagingBinding(chatApagar)).paused)

            // Relógio 2 horas adiantado ao apagar e depois corrigido: o corte no futuro é descartado e a fala do dono pausa.
            val tReal = tErase + 120_000L
            val tAhead = tReal + 2 * 3_600_000L
            assertEquals(RestoreCompletion.COMPLETE, LocalDataTransfer(db, now = { tAhead }).erase(context))
            dao.saveService(ServiceEntity("corte-rel", "Corte", 30, 3500, true))
            dao.saveProfessional(ProfessionalEntity("pro-rel", "Rafael", true))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-rel", "corte-rel")) // Salão: profissional só atende o que está marcado.
            dao.saveWorkingHours(WorkingHoursEntity("wh-rel", "pro-rel", 1, 540, 1080))
            dao.saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))

            val clockSettings = MessagingSettings(context).apply {
                operationalEnabled = true
                paused = false
            }
            val clockFake = FakeMessagingAdapter()
            val tAfterFix = tReal + 60_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, clockFake, { true }, now = { tAfterFix }, settings = clockSettings).process(
                    OperationalBatch(chatRelogio, OperationalIdentitySource.SHORTCUT, "Diego Ramos", listOf(OperationalEvent("clock-in", "oi", tAfterFix, own = false))),
                ),
            )
            val tOwnerCorrected = tAfterFix + 10_000L
            assertNull(
                OperationalMessageProcessor(db, clockFake, { true }, now = { tOwnerCorrected }, settings = clockSettings).process(
                    OperationalBatch(
                        chatRelogio,
                        OperationalIdentitySource.SHORTCUT,
                        "Diego Ramos",
                        listOf(OperationalEvent("clock-owner", "Pode vir", tOwnerCorrected, own = true)),
                    ),
                ),
            )
            assertTrue("corte gravado com relógio adiantado não pode ignorar fala do dono após corrigir", requireNotNull(dao.messagingBinding(chatRelogio)).paused)
            assertEquals("corte no futuro removido do disco não pode acordar quando o relógio real alcançá-lo", 0L, RobotWatchState(context).activeOwnSpeechCutoff(tAhead - 60_000L))
        } finally {
            MessagingSettings(context).clearLocalData()
            RobotWatchState(context).recordOwnSpeechCutoff(0L)
        }
    }

    @Test(timeout = 30_000)
    fun `restore preserves loop-breaker pause reason only when binding remains paused`() = withDatabase { db ->
        seedBackup(db)
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-loop", "André Lopes", "+5534992000001"))
        dao.saveClient(ClientEntity("c-loop-fixo", "Paulo Henrique", "+5534992000002"))
        dao.saveClient(ClientEntity("c-loop-vencido", "Márcio Vieira", "+5534992000003"))
        dao.saveClient(ClientEntity("c-ativo-streak", "Igor Farias", "+5534992000004"))
        dao.saveClient(ClientEntity("c-dono-streak", "Eduardo Lima", "+5534992000005"))
        dao.saveClient(ClientEntity("c-bloq-streak", "Nelson Castro", "+5534992000006"))

        val t0 = 1_750_000_000_000L
        val exportNow = t0 + 2 * PAUSE_AUTO_RESUME_MS
        val restoreNow = exportNow + 60_000L

        val chatLoop = "wa:" + "f1".repeat(32)
        val chatLoopFixo = "wa:" + "f2".repeat(32)
        val chatLoopVencido = "wa:" + "f3".repeat(32)
        val chatAtivo = "wa:" + "f4".repeat(32)
        val chatDono = "wa:" + "f5".repeat(32)
        val chatBloqueado = "wa:" + "f6".repeat(32)

        dao.saveMessagingBinding(MessagingBindingEntity(chatLoop, "André Lopes", "c-loop", paused = true, lastSeenAt = exportNow, invalidStreak = 3, pausedAt = exportNow - 600_000L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatLoopFixo, "Paulo Henrique", "c-loop-fixo", paused = true, lastSeenAt = exportNow, invalidStreak = 3, pausedAt = 0L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatLoopVencido, "Márcio Vieira", "c-loop-vencido", paused = true, lastSeenAt = t0, invalidStreak = 3, pausedAt = t0))
        dao.saveMessagingBinding(MessagingBindingEntity(chatAtivo, "Igor Farias", "c-ativo-streak", paused = false, lastSeenAt = exportNow, invalidStreak = 2, pausedAt = 0L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatDono, "Eduardo Lima", "c-dono-streak", paused = true, lastSeenAt = exportNow, invalidStreak = 2, pausedAt = exportNow - 600_000L))
        dao.saveMessagingBinding(MessagingBindingEntity(chatBloqueado, "Nelson Castro", "c-bloq-streak", paused = true, lastSeenAt = exportNow, blocked = true, invalidStreak = 3, pausedAt = 0L))

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })
        restoreTransfer.erase()
        restoreTransfer.restoreJson(exported)

        val loop = requireNotNull(dao.messagingBinding(chatLoop))
        assertTrue(loop.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, loop.invalidStreak)
        assertEquals(restoreNow, loop.pausedAt)
        val estadoLoop = estadoDaConversa(loop, null, emptySet(), restoreNow + 1_000L, roboGeralLigado = true)
        assertEquals(ConversaEstado.NaoEntendeu(restoreNow + PAUSE_AUTO_RESUME_MS), estadoLoop)
        assertEquals("O robô não entendeu", estadoLoop.seloComVoce())

        val loopFixo = requireNotNull(dao.messagingBinding(chatLoopFixo))
        assertTrue(loopFixo.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, loopFixo.invalidStreak)
        assertEquals(0L, loopFixo.pausedAt)
        val estadoFixo = estadoDaConversa(loopFixo, null, emptySet(), restoreNow + 1_000L, roboGeralLigado = true)
        assertEquals(ConversaEstado.NaoEntendeu(null), estadoFixo)
        assertEquals("O robô não entendeu", estadoFixo.seloComVoce())

        val vencido = requireNotNull(dao.messagingBinding(chatLoopVencido))
        assertFalse(vencido.paused)
        assertEquals(0, vencido.invalidStreak)
        assertEquals(0L, vencido.pausedAt)

        val ativo = requireNotNull(dao.messagingBinding(chatAtivo))
        assertFalse(ativo.paused)
        assertEquals(0, ativo.invalidStreak)

        val dono = requireNotNull(dao.messagingBinding(chatDono))
        assertTrue(dono.paused)
        assertEquals(0, dono.invalidStreak)
        assertEquals("Você respondeu", estadoDaConversa(dono, null, emptySet(), restoreNow + 1_000L, roboGeralLigado = true).seloComVoce())

        val bloqueado = requireNotNull(dao.messagingBinding(chatBloqueado))
        assertTrue(bloqueado.blocked)
        assertEquals(0, bloqueado.invalidStreak)
    }

    @Test(timeout = 30_000)
    fun `trailing garbage after a Barber Flow backup reports corrupted data instead of not Barber Flow`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()

        for (corrupted in listOf(valid + "lixo", valid + "{}", valid + " 123")) {
            val fromJson = runCatching { transfer.restoreJson(corrupted) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("esperava BackupValidationException para lixo no fim", fromJson)
            assertEquals(BackupValidationError.CORRUPTED_DATA, fromJson!!.error)
            assertTrue(fromJson.userMessage.contains("Nada foi alterado"))

            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(corrupted.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("esperava BackupValidationException em streaming para lixo no fim", fromStream)
            assertEquals(BackupValidationError.CORRUPTED_DATA, fromStream!!.error)
        }
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
        assertNotNull(db.dao().appointment("booking"))

        for (foreign in listOf("""{"application":"Outro App"}lixo""", """{}lixo""")) {
            val error = runCatching { transfer.validateBackup(foreign) }.exceptionOrNull() as? BackupValidationException
            assertNotNull(error)
            assertEquals(BackupValidationError.NOT_BARBER_FLOW, error!!.error)
        }
    }

    @Test fun `duplicate json keys inside backup rows and nested objects are rejected including trailing null`() = withDatabase { db ->
        seedBackup(db)
        val chatId = "wa:" + "a".repeat(64)
        val nowMs = 1_700_000_000_000L
        val markKey = soltaEventKey(chatId)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Cliente Teste",
                clientId = "client",
                paused = false,
                lastSeenAt = nowMs - 1_000L,
                automationSince = 100L,
                lastProcessedAt = 200L,
                invalidStreak = 1,
            ),
        )
        db.dao().saveConversationPreferences(ConversationPreferencesEntity())
        db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 1L))
        db.dao().saveConversation(
            ConversationSessionEntity(chatId, "client", "HUMAN", null, null, null, null, false, nowMs - 500L, "bk-dup"),
        )
        db.dao().insertEvent(InboundEventEntity(markKey, 500L))
        val transfer = LocalDataTransfer(db, now = { nowMs })
        val valid = transfer.exportJson()
        val beforeTables = JSONObject(valid).getJSONObject("tables").toString()

        suspend fun assertCorruptedBothPaths(json: String, reason: String) {
            val fromJson = runCatching { transfer.restoreJson(json) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("restoreJson deveria rejeitar ($reason)", fromJson)
            assertEquals("restoreJson deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromJson!!.error)
            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("validateBackupStream deveria rejeitar ($reason)", fromStream)
            assertEquals("validateBackupStream deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromStream!!.error)
        }

        fun replaceInSection(json: String, section: String, target: String, replacement: String): String {
            val sectionStart = json.indexOf(""""$section":[""")
            require(sectionStart >= 0) { "Section not found: $section" }
            val hit = json.indexOf(target, sectionStart)
            require(hit >= 0) { "Target $target not found in section $section" }
            return json.substring(0, hit) + replacement + json.substring(hit + target.length)
        }

        val cases = listOf(
            "service duplicate name" to replaceInSection(valid, "services", """"name":"Corte"""", """"name":"Corte","name":"Outro""""),
            "professional duplicate active" to replaceInSection(valid, "professionals", """"active":0""", """"active":0,"active":1"""),
            "client duplicate name with trailing null" to replaceInSection(valid, "clients", """"name":"Pessoa fictícia"""", """"name":"Pessoa fictícia","name":null"""),
            "client duplicate unknown field" to replaceInSection(valid, "clients", """"phone":"+5511999999999"""", """"phone":"+5511999999999","extra":1,"extra":null"""),
            "working_hours duplicate dayOfWeek" to replaceInSection(valid, "working_hours", """"dayOfWeek":1""", """"dayOfWeek":1,"dayOfWeek":2"""),
            "time_blocks duplicate reason" to replaceInSection(valid, "time_blocks", """"reason":"Folga"""", """"reason":"Folga","reason":"Outra""""),
            "appointment duplicate status" to replaceInSection(valid, "appointments", """"status":"CONFIRMED"""", """"status":"CONFIRMED","status":"CANCELLED""""),
            "appointment duplicate priceCents with trailing null" to replaceInSection(valid, "appointments", """"priceCents":0""", """"priceCents":0,"priceCents":null"""),
            "bot_settings duplicate timezone" to replaceInSection(valid, "bot_settings", """"timezone":"America/Sao_Paulo"""", """"timezone":"America/Sao_Paulo","timezone":"UTC""""),
            "messaging_bindings duplicate clientId with trailing null" to replaceInSection(valid, "messaging_bindings", """"clientId":"client"""", """"clientId":"client","clientId":null"""),
            "conversation_sessions duplicate step" to replaceInSection(valid, "conversation_sessions", """"step":"HUMAN"""", """"step":"HUMAN","step":"MAIN""""),
            "conversation_preferences duplicate timeoutMinutes with trailing null" to replaceInSection(valid, "conversation_preferences", """"timeoutMinutes":30""", """"timeoutMinutes":30,"timeoutMinutes":null"""),
            "conversation_metrics duplicate started" to replaceInSection(valid, "conversation_metrics", """"started":1""", """"started":1,"started":2"""),
            "ownerMarks duplicate at" to replaceInSection(valid, "ownerMarks", """"at":500""", """"at":500,"at":600"""),
        )
        for ((reason, mutated) in cases) {
            assertNotEquals("mutação ($reason) deve alterar o JSON exportado", valid, mutated)
            assertCorruptedBothPaths(mutated, reason)
        }

        val withSettings = valid.replaceFirst(
            """"ownerMarks":[""",
            """"settings":{"permitirEncaixe":true,"permitirEncaixe":null},"ownerMarks":[""",
        )
        assertNotEquals("mutação (settings) deve alterar o JSON exportado", valid, withSettings)
        assertCorruptedBothPaths(withSettings, "settings duplicate permitirEncaixe with trailing null")

        val duplicateProfLink = valid.replaceFirst(
            """"professional_services":[]""",
            """"professional_services":[{"professionalId":"barber","serviceId":"cut","serviceId":"other"}]""",
        )
        assertNotEquals("mutação (professional_services) deve alterar o JSON exportado", valid, duplicateProfLink)
        assertCorruptedBothPaths(duplicateProfLink, "professional_services duplicate serviceId")

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test fun `invalid utf8 bytes fail closed as corrupted data without replacement characters`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()
        val beforeTables = JSONObject(valid).getJSONObject("tables").toString()
        val validBytes = valid.toByteArray(Charsets.UTF_8)

        // Controle positivo: UTF-8 válido com acento e emoji de 4 bytes continua passando.
        val withEmoji = JSONObject(valid)
        withEmoji.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put("name", "José 💈")
        val emojiBytes = withEmoji.toString().toByteArray(Charsets.UTF_8)
        assertEquals(withEmoji.toString(), LocalDataTransfer.readBackupStream(ByteArrayInputStream(emojiBytes)))
        transfer.validateBackupStream(ByteArrayInputStream(emojiBytes))

        val salaoUtf8 = "Salão em Dia".toByteArray(Charsets.UTF_8)
        val salaoLatin1 = byteArrayOf(
            'S'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 0xE3.toByte(), 'o'.code.toByte(),
            ' '.code.toByte(), 'e'.code.toByte(), 'm'.code.toByte(), ' '.code.toByte(),
            'D'.code.toByte(), 'i'.code.toByte(), 'a'.code.toByte(),
        )
        val salaoIndex = (0..(validBytes.size - salaoUtf8.size)).first { idx ->
            salaoUtf8.indices.all { offset -> validBytes[idx + offset] == salaoUtf8[offset] }
        }
        val latin1Bytes = validBytes.copyOfRange(0, salaoIndex) +
            salaoLatin1 +
            validBytes.copyOfRange(salaoIndex + salaoUtf8.size, validBytes.size)
        val invalidMidBytes = validBytes.copyOf().apply { this[salaoIndex + 3] = 0xFF.toByte() }
        val truncatedBytes = validBytes + byteArrayOf(0xC3.toByte())

        for ((reason, badBytes) in listOf(
            "latin1 Salão" to latin1Bytes,
            "byte 0xFF isolado" to invalidMidBytes,
            "sequência truncada no fim" to truncatedBytes,
        )) {
            val readError = runCatching {
                LocalDataTransfer.readBackupStream(ByteArrayInputStream(badBytes))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("readBackupStream deveria rejeitar ($reason)", readError)
            assertEquals("readBackupStream deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, readError!!.error)

            val streamError = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(badBytes))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("validateBackupStream deveria rejeitar ($reason)", streamError)
            assertEquals("validateBackupStream deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, streamError!!.error)
        }

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test fun `negative automationSince lastProcessedAt and invalidStreak in messaging_bindings are rejected`() = withDatabase { db ->
        seedBackup(db)
        val chatId = "wa:" + "b".repeat(64)
        val nowMs = 1_700_000_000_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Contato",
                clientId = "client",
                paused = false,
                lastSeenAt = nowMs - 1_000L,
                automationSince = 100L,
                lastProcessedAt = 200L,
                invalidStreak = 1,
            ),
        )
        val transfer = LocalDataTransfer(db, now = { nowMs })
        val exported = transfer.exportJson()
        val beforeTables = JSONObject(exported).getJSONObject("tables").toString()

        for (field in listOf("automationSince", "lastProcessedAt", "invalidStreak")) {
            val mutated = JSONObject(exported)
            mutated.getJSONObject("tables").getJSONArray("messaging_bindings").getJSONObject(0).put(field, -1)
            val json = mutated.toString()

            val fromJson = runCatching { transfer.restoreJson(json) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("restoreJson deveria rejeitar $field negativo", fromJson)
            assertEquals(BackupValidationError.CORRUPTED_DATA, fromJson!!.error)

            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("validateBackupStream deveria rejeitar $field negativo", fromStream)
            assertEquals(BackupValidationError.CORRUPTED_DATA, fromStream!!.error)
        }

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())

        val nullsAndZeros = JSONObject(exported)
        nullsAndZeros.getJSONObject("tables").getJSONArray("messaging_bindings").getJSONObject(0)
            .put("automationSince", JSONObject.NULL)
            .put("lastProcessedAt", 0L)
            .put("invalidStreak", 0)
        transfer.restoreJson(nullsAndZeros.toString())
        val restored = requireNotNull(db.dao().messagingBinding(chatId))
        assertEquals(0L, restored.lastProcessedAt)
        assertEquals(0, restored.invalidStreak)
    }

    @Test fun `restored text fields enforce length limits without truncating silently`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val base = transfer.exportJson()
        val beforeTables = JSONObject(base).getJSONObject("tables").toString()

        val tooLongCases = listOf(
            Triple("clients", "name", "a".repeat(2049)),
            Triple("clients", "phone", "9".repeat(257)),
            Triple("services", "name", "s".repeat(241)),
            Triple("professionals", "name", "p".repeat(241)),
            Triple("time_blocks", "reason", "r".repeat(301)),
        )
        for ((table, field, value) in tooLongCases) {
            val mutated = JSONObject(base)
            mutated.getJSONObject("tables").getJSONArray(table).getJSONObject(0).put(field, value)
            val err = runCatching { transfer.restoreJson(mutated.toString()) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("deveria rejeitar $table.$field com tamanho ${value.length}", err)
            assertEquals(BackupValidationError.CORRUPTED_DATA, err!!.error)
        }
        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())

        // Valores exatamente no limite são restaurados intactos.
        val atLimit = JSONObject(base)
        atLimit.getJSONObject("tables").getJSONArray("clients").getJSONObject(0)
            .put("name", "a".repeat(2048))
            .put("phone", "9".repeat(256))
        atLimit.getJSONObject("tables").getJSONArray("services").getJSONObject(0).put("name", "s".repeat(240))
        atLimit.getJSONObject("tables").getJSONArray("professionals").getJSONObject(0).put("name", "p".repeat(240))
        atLimit.getJSONObject("tables").getJSONArray("time_blocks").getJSONObject(0).put("reason", "r".repeat(300))
        transfer.restoreJson(atLimit.toString())
        assertEquals(2048, db.dao().client("client")?.name?.length)
        assertEquals(256, db.dao().client("client")?.phone?.length)
        assertEquals(240, db.dao().service("cut")?.name?.length)
        assertEquals(240, db.dao().professional("barber")?.name?.length)
        assertEquals(300, db.dao().timeBlocks().first().single().reason.length)
    }

    @Test(timeout = 30_000)
    fun `restore normalizes empty or blank bot_settings timezone to Sao Paulo and trims valid zones`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val original = transfer.exportJson()

        for ((rawZone, expectedZone) in listOf(
            "" to "America/Sao_Paulo",
            "   " to "America/Sao_Paulo",
            "  America/Manaus  " to "America/Manaus",
        )) {
            val mutated = JSONObject(original)
            mutated.getJSONObject("tables").getJSONArray("bot_settings").getJSONObject(0)
                .put("timezone", rawZone)
            val json = mutated.toString()
            transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            transfer.restoreJson(json)
            assertEquals(BotSettingsEntity(paused = true, timezone = expectedZone), db.dao().settingsValue())
        }

        // Valores não vazios inválidos, null e ausência do campo continuam rejeitados como CORRUPTED_DATA.
        for (badZone in listOf<Any>("Not/AZone", "  Not/AZone  ", JSONObject.NULL)) {
            val mutated = JSONObject(original)
            mutated.getJSONObject("tables").getJSONArray("bot_settings").getJSONObject(0)
                .put("timezone", badZone)
            val err = runCatching { transfer.restoreJson(mutated.toString()) }.exceptionOrNull() as? BackupValidationException
            assertNotNull(err)
            assertEquals(BackupValidationError.CORRUPTED_DATA, err!!.error)
        }
        val missingZone = JSONObject(original)
        missingZone.getJSONObject("tables").getJSONArray("bot_settings").getJSONObject(0).remove("timezone")
        val missingErr = runCatching { transfer.restoreJson(missingZone.toString()) }.exceptionOrNull() as? BackupValidationException
        assertNotNull(missingErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, missingErr!!.error)
        assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), db.dao().settingsValue())
    }

    @Test(timeout = 30_000)
    fun `restore of v11 to v14 backup preserves recognition for owner-only unlinked paused chats without pausedAt`() = withDatabase { db ->
        val t0 = 1_700_000_000_000L
        val exportNow = t0 + 10_000L
        val restoreNow = exportNow + 20_000L
        val afterOneHour = restoreNow + PAUSE_AUTO_RESUME_MS + 1_000L
        val ownerOnlyChat = "wa:" + "e1".repeat(32)
        val separatedChat = "wa:" + "e2".repeat(32)
        val permanentPausedChat = "wa:" + "e3".repeat(32)
        val marker = preBlockId("lookup-renato-legacy")

        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = ownerOnlyChat,
                displayLabel = "Renato Legacy",
                clientId = null,
                paused = true,
                lastSeenAt = t0,
                automationSince = 0L,
                lastProcessedAt = 0L,
                blocked = false,
                pausedAt = t0,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = separatedChat,
                displayLabel = "Separada Legacy",
                clientId = null,
                paused = true,
                lastSeenAt = t0,
                automationSince = t0,
                lastProcessedAt = 0L,
                blocked = false,
                pausedAt = t0,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(marker, "Renato Legacy", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )

        val exported = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson())
        val exportedBindings = exported.getJSONObject("tables").getJSONArray("messaging_bindings")
        for (i in 0 until exportedBindings.length()) {
            exportedBindings.getJSONObject(i).remove("pausedAt")
        }
        val restoreTransfer = LocalDataTransfer(db, now = { restoreNow })

        for (version in 11..14) {
            val legacy = JSONObject(exported.toString()).put("databaseVersion", version)
            restoreTransfer.erase()
            restoreTransfer.restoreJson(legacy.toString())

            val restoredOwnerOnly = requireNotNull(dao.messagingBinding(ownerOnlyChat))
            assertEquals("v$version deve reiniciar pausedAt", restoreNow, restoredOwnerOnly.pausedAt)
            assertEquals("v$version deve usar restoreNow como geração", restoreNow, restoredOwnerOnly.automationSince)
            assertEquals("v$version deve preservar marca devolvida:", 1, dao.inboundEventCount(devolvidaEventKey(ownerOnlyChat, restoreNow)))
            assertTrue("v$version deve seguir reconhecível", ehConversaReconhecivel(db, restoredOwnerOnly))

            val restoredSeparated = requireNotNull(dao.messagingBinding(separatedChat))
            assertEquals("v$version separada não ganha marca devolvida:", 0, dao.inboundEventCount(devolvidaEventKey(separatedChat, restoreNow)))
            assertFalse("v$version separada não vira reconhecível", ehConversaReconhecivel(db, restoredSeparated))
        }

        // Após 1h da restauração v14, mensagem com o nome do marcador bloqueia a conversa e consome o marcador.
        val fake = FakeMessagingAdapter()
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { afterOneHour }).process(
                OperationalBatch(
                    ownerOnlyChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Renato Legacy",
                    listOf(OperationalEvent("msg-legacy-1", "Oi, tem vaga?", afterOneHour, own = false)),
                ),
            ),
        )
        assertTrue(requireNotNull(dao.messagingBinding(ownerOnlyChat)).blocked)
        assertNull(dao.messagingBinding(marker))
        assertTrue(fake.sent.isEmpty())

        // Em cópia v15 com pausedAt = 0 explícito (pausa permanente), não deve ganhar marca devolvida:.
        val v15Root = JSONObject(LocalDataTransfer(db, now = { exportNow }).exportJson()).put("databaseVersion", 15)
        val v15Bindings = v15Root.getJSONObject("tables").getJSONArray("messaging_bindings")
        v15Bindings.put(
            JSONObject()
                .put("conversationId", permanentPausedChat)
                .put("displayLabel", "Pausa Permanente")
                .put("clientId", JSONObject.NULL)
                .put("paused", 1)
                .put("blocked", 0)
                .put("lastSeenAt", t0)
                .put("automationSince", 0)
                .put("lastProcessedAt", 0)
                .put("invalidStreak", 0)
                .put("pausedAt", 0),
        )
        restoreTransfer.erase()
        restoreTransfer.restoreJson(v15Root.toString())
        val restoredPermanent = requireNotNull(dao.messagingBinding(permanentPausedChat))
        assertEquals(0L, restoredPermanent.pausedAt)
        assertEquals(0, dao.inboundEventCount(devolvidaEventKey(permanentPausedChat, restoreNow)))
        assertFalse(ehConversaReconhecivel(db, restoredPermanent))
    }

    @Test(timeout = 30_000)
    fun `backup validation enforces priceCents for v14 plus and priceFrozen for v16 plus`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val beforeTables = JSONObject(exported).getJSONObject("tables").toString()

        suspend fun assertCorrupted(json: String, reason: String) {
            val fromJson = runCatching { transfer.restoreJson(json) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("restoreJson deveria rejeitar ($reason)", fromJson)
            assertEquals("restoreJson deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromJson!!.error)

            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("validateBackupStream deveria rejeitar ($reason)", fromStream)
            assertEquals("validateBackupStream deveria devolver CORRUPTED_DATA ($reason)", BackupValidationError.CORRUPTED_DATA, fromStream!!.error)
        }

        // v16: priceFrozen ausente/null e priceCents ausente/null (mesmo com priceFrozen = 0) devem falhar.
        val v16MissingFrozen = JSONObject(exported).apply {
            getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).remove("priceFrozen")
        }
        assertCorrupted(v16MissingFrozen.toString(), "v16 sem priceFrozen")

        val v16NullFrozen = JSONObject(exported).apply {
            getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).put("priceFrozen", JSONObject.NULL)
        }
        assertCorrupted(v16NullFrozen.toString(), "v16 priceFrozen null")

        val v16MissingPrice = JSONObject(exported).apply {
            getJSONObject("tables").getJSONArray("appointments").getJSONObject(0)
                .put("priceFrozen", 0)
                .remove("priceCents")
        }
        assertCorrupted(v16MissingPrice.toString(), "v16 sem priceCents")

        val v16NullPrice = JSONObject(exported).apply {
            getJSONObject("tables").getJSONArray("appointments").getJSONObject(0)
                .put("priceFrozen", 0)
                .put("priceCents", JSONObject.NULL)
        }
        assertCorrupted(v16NullPrice.toString(), "v16 priceCents null")

        // v14 e v15: priceCents ausente/null falha mesmo sem priceFrozen.
        for (version in listOf(14, 15)) {
            val missingPrice = JSONObject(exported).put("databaseVersion", version).apply {
                getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).apply {
                    remove("priceFrozen")
                    remove("priceCents")
                }
            }
            assertCorrupted(missingPrice.toString(), "v$version sem priceCents")

            val nullPrice = JSONObject(exported).put("databaseVersion", version).apply {
                getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).apply {
                    remove("priceFrozen")
                    put("priceCents", JSONObject.NULL)
                }
            }
            assertCorrupted(nullPrice.toString(), "v$version priceCents null")
        }

        // Nada foi alterado após todas as rejeições.
        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())

        // v14 e v15 sem priceFrozen (mas com priceCents presente) continuam aceitos com priceFrozen = false.
        for (version in listOf(14, 15)) {
            val validWithoutFrozen = JSONObject(exported).put("databaseVersion", version).apply {
                getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).apply {
                    put("priceCents", 2500L)
                    remove("priceFrozen")
                }
            }
            transfer.restoreJson(validWithoutFrozen.toString())
            val appt = requireNotNull(db.dao().appointment("booking"))
            assertEquals(2500L, appt.priceCents)
            assertFalse(appt.priceFrozen)
        }

        // v13 sem priceCents e sem priceFrozen continua aceito e cai no preço do serviço.
        val validV13 = JSONObject(exported).put("databaseVersion", 13).apply {
            getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).apply {
                remove("priceFrozen")
                remove("priceCents")
            }
        }
        transfer.restoreJson(validV13.toString())
        val apptV13 = requireNotNull(db.dao().appointment("booking"))
        assertEquals(1990L, apptV13.priceCents)
        assertFalse(apptV13.priceFrozen)
    }

    @Test(timeout = 30_000)
    fun `restoreJson truncates displayLabel with safeTake without leaving orphan high surrogate`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val splitChat = "wa:" + "1".repeat(64)
        val fitsChat = "wa:" + "2".repeat(64)
        val emptyChat = "wa:" + "3".repeat(64)
        val emoji = "\uD83D\uDE0E" // 😎: par substituto UTF-16 de 2 unidades

        val root = JSONObject(transfer.exportJson())
        val bindings = root.getJSONObject("tables").getJSONArray("messaging_bindings")
        fun bindingRow(id: String, label: String) = JSONObject()
            .put("conversationId", id)
            .put("displayLabel", label)
            .put("clientId", JSONObject.NULL)
            .put("paused", 1)
            .put("blocked", 1)
            .put("lastSeenAt", 1_000L)
            .put("automationSince", 0L)
            .put("lastProcessedAt", 0L)
            .put("invalidStreak", 0)
            .put("pausedAt", 0L)

        // Índice 119 é o high surrogate e 120 é o low surrogate: não pode cortar o emoji ao meio.
        bindings.put(bindingRow(splitChat, "a".repeat(119) + emoji + "x"))
        // Emoji ocupa índices 118 e 119: deve ser preservado inteiro.
        bindings.put(bindingRow(fitsChat, "a".repeat(118) + emoji + "x"))
        // Borda vazia (allowBlank = true).
        bindings.put(bindingRow(emptyChat, ""))

        transfer.restoreJson(root.toString())

        val restoredSplit = requireNotNull(db.dao().messagingBinding(splitChat)).displayLabel
        assertEquals("a".repeat(119), restoredSplit)
        assertEquals(119, restoredSplit.length)
        assertFalse(restoredSplit.last().isHighSurrogate())

        val restoredFits = requireNotNull(db.dao().messagingBinding(fitsChat)).displayLabel
        assertEquals("a".repeat(118) + emoji, restoredFits)
        assertEquals(120, restoredFits.length)
        assertFalse(restoredFits.last().isHighSurrogate())

        val restoredEmpty = requireNotNull(db.dao().messagingBinding(emptyChat)).displayLabel
        assertEquals("", restoredEmpty)
    }

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    private suspend fun seedBackup(db: AppDatabase) {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", false))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
        db.dao().saveTimeBlock(TimeBlockEntity("block", "barber", 5000, 8000, "Folga"))
        db.dao().insertAppointment(AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"))
        db.dao().saveSettings(BotSettingsEntity())
    }

    private suspend fun assertRejectedPreservingData(db: AppDatabase, json: String) {
        val before = JSONObject(LocalDataTransfer(db).exportJson()).getJSONObject("tables").toString()
        val failure = runCatching { LocalDataTransfer(db).restoreJson(json) }.exceptionOrNull()
        assertTrue("Expected input rejection", failure is IllegalArgumentException)
        assertEquals(before, JSONObject(LocalDataTransfer(db).exportJson()).getJSONObject("tables").toString())
    }

    private fun countTableRows(db: AppDatabase, tableName: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun buildBackupWithManyClients(baseJson: String, clientCount: Int): String {
        val root = JSONObject(baseJson)
        root.getJSONObject("tables").put("clients", JSONArray().put("__CLIENTS_PLACEHOLDER__"))
        val template = root.toString()
        val marker = "\"__CLIENTS_PLACEHOLDER__\""
        val index = template.indexOf(marker)
        require(index >= 0) { "Placeholder not found" }
        val sb = StringBuilder(template.length + clientCount * 42)
        sb.append(template, 0, index)
        for (i in 0 until clientCount) {
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"c").append(i).append("\",\"name\":\"C\",\"phone\":\"\"}")
        }
        sb.append(template, index + marker.length, template.length)
        return sb.toString()
    }

    private fun buildBackupWithManyDiscardedRows(baseJson: String, tableName: String, rowCount: Int): String {
        val root = JSONObject(baseJson)
        root.getJSONObject("tables").put(tableName, JSONArray().put("__DISCARDED_PLACEHOLDER__"))
        val template = root.toString()
        val marker = "\"__DISCARDED_PLACEHOLDER__\""
        val index = template.indexOf(marker)
        require(index >= 0) { "Placeholder not found" }
        val sb = StringBuilder(template.length + rowCount * 16)
        sb.append(template, 0, index)
        for (i in 0 until rowCount) {
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(i).append("\"}")
        }
        sb.append(template, index + marker.length, template.length)
        return sb.toString()
    }
}
