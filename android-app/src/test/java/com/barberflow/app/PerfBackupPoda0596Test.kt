package com.barberflow.app

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.countFutureConfirmedAppointmentsForService
import com.barberflow.app.contatos.DEVOLVIDA_EVENT_PREFIX
import com.barberflow.app.contatos.JUNTO_EVENT_PREFIX
import com.barberflow.app.contatos.MARCADO_EVENT_PREFIX
import com.barberflow.app.contatos.OUTRA_EVENT_PREFIX
import com.barberflow.app.contatos.SEPARADA_EVENT_PREFIX
import com.barberflow.app.contatos.SOLTA_EVENT_PREFIX
import com.barberflow.app.contatos.VARIOS_EVENT_PREFIX
import com.barberflow.app.contatos.marcadoEventKey
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.separadaEventKey
import com.barberflow.app.contatos.soltaEventKey
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PerfBackupPoda0596Test {
    private val dayMs = 86_400_000L

    private val permanentPrefixes = listOf(
        DEVOLVIDA_EVENT_PREFIX,
        SEPARADA_EVENT_PREFIX,
        SOLTA_EVENT_PREFIX,
        VARIOS_EVENT_PREFIX,
        MARCADO_EVENT_PREFIX,
        JUNTO_EVENT_PREFIX,
        OUTRA_EVENT_PREFIX,
    )

    private fun waId(index: Int): String = "wa:" + index.toString(16).padStart(64, '0')

    private fun withDb(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun countRows(db: AppDatabase, table: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun minAuditOccurredAt(db: AppDatabase): Long =
        db.openHelper.readableDatabase.query("SELECT MIN(occurredAt) FROM local_audit_events").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getLong(0)
        }

    private fun allAuditIds(db: AppDatabase): Set<String> =
        db.openHelper.readableDatabase.query("SELECT id FROM local_audit_events").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }

    private fun allInboundKeys(db: AppDatabase): Set<String> =
        db.openHelper.readableDatabase.query("SELECT eventKey FROM inbound_events").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }

    private fun queryPlanDetails(db: SupportSQLiteDatabase, sql: String): String =
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            buildString {
                while (cursor.moveToNext()) {
                    if (isNotEmpty()) append('\n')
                    append(cursor.getString(3))
                }
            }
        }

    private fun minimalValidBackup(
        clients: JSONArray = JSONArray(),
        ownerMarks: JSONArray = JSONArray(),
    ): JSONObject = JSONObject().apply {
        put("application", "Salão em Dia")
        put("databaseVersion", 18)
        put("exportedAt", "2026-12-27T00:00:00Z")
        put(
            "tables",
            JSONObject().apply {
                put("services", JSONArray())
                put("professionals", JSONArray())
                put("professional_services", JSONArray())
                put("clients", clients)
                put("working_hours", JSONArray())
                put("time_blocks", JSONArray())
                put("appointments", JSONArray())
                put(
                    "bot_settings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("singleton", 1)
                            put("paused", true)
                            put("timezone", "America/Sao_Paulo")
                        },
                    ),
                )
            },
        )
        put("ownerMarks", ownerMarks)
    }

    private fun expectBackupError(json: String, expected: BackupValidationError, transfer: LocalDataTransfer) {
        try {
            transfer.validateBackup(json)
            fail("Esperava BackupValidationError.$expected")
        } catch (e: BackupValidationException) {
            assertEquals(expected, e.error)
        }
    }

    @Test
    fun `restore em lote acima de 1200 registros preserva priceFrozen ownerMarks e rollback atomico`() = withDb { db ->
        val dao = db.dao()
        val now = 1_800_000_000_000L
        val recordCount = 1_205
        val preBlock = preBlockId("contato-bloqueado-1")
        val soltaChat = waId(1)
        val separadaChat = waId(2)
        val linkedChat = waId(3)
        val transfer = LocalDataTransfer(db, now = { now })

        dao.saveServices(
            listOf(
                ServiceEntity("s1", "Corte", 30, 4_000L, active = true),
                ServiceEntity("s2", "Barba", 20, 2_500L, active = true),
            ),
        )
        dao.saveProfessionals(
            listOf(
                ProfessionalEntity("p1", "Ana", active = true),
                ProfessionalEntity("p2", "Beto", active = true),
            ),
        )
        dao.saveProfessionalServices(
            listOf(
                ProfessionalServiceEntity("p1", "s1"),
                ProfessionalServiceEntity("p1", "s2"),
                ProfessionalServiceEntity("p2", "s1"),
                ProfessionalServiceEntity("p2", "s2"),
            ),
        )
        val clients = (0 until recordCount).map { i ->
            ClientEntity("c-$i", "Cliente $i", "+55119999${(i % 10000).toString().padStart(4, '0')}")
        }
        dao.saveClients(clients)
        dao.saveWorkingHoursList(
            listOf(
                WorkingHoursEntity("wh-1", "p1", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60),
                WorkingHoursEntity("wh-2", "p2", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60),
            ),
        )
        dao.saveTimeBlocks(
            listOf(TimeBlockEntity("tb-1", "p1", now + 10L * dayMs, now + 10L * dayMs + 3_600_000L, "Pausa")),
        )
        val appointments = (0 until recordCount).map { i ->
            val pro = if (i % 2 == 0) "p1" else "p2"
            val slotIndex = i / 2
            val start = now + (slotIndex + 1) * 30L * 60_000L
            AppointmentEntity(
                id = "a-$i",
                clientId = "c-$i",
                professionalId = pro,
                serviceId = if (i % 2 == 0) "s1" else "s2",
                startsAtEpochMs = start,
                endsAtEpochMs = start + 25L * 60_000L,
                status = if (i % 5 == 0) "CANCELLED" else "CONFIRMED",
                priceCents = 3_000L + i,
                priceFrozen = (i % 2 == 0),
            )
        }
        dao.insertAppointments(appointments)
        dao.saveMessagingBindings(
            listOf(
                MessagingBindingEntity(preBlock, "Bloqueado", null, paused = true, lastSeenAt = 0L, blocked = true),
                MessagingBindingEntity(linkedChat, "Cliente 0", "c-0", paused = false, lastSeenAt = now - 1_000L),
            ),
        )
        dao.saveConversations(
            listOf(
                ConversationSessionEntity(
                    conversationId = linkedChat,
                    clientId = "c-0",
                    step = "HUMAN",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = now - 2_000L,
                    bookingKey = "",
                ),
            ),
        )
        val expectedMarks = buildList {
            add(InboundEventEntity(marcadoEventKey(preBlock), now - 5_000L))
            add(InboundEventEntity(soltaEventKey(soltaChat), now - 4_000L))
            add(InboundEventEntity(separadaEventKey(separadaChat), now - 3_000L))
            for (i in 10 until 525) {
                add(InboundEventEntity(soltaEventKey(waId(i)), now - i))
            }
        }
        dao.insertEvents(expectedMarks)
        dao.saveConversationPreferences(
            ConversationPreferencesEntity(
                timeoutMinutes = 45,
                stylePresetId = "FORMAL",
                styleFormal = true,
                paymentMode = "PIX",
                pixKey = "chave-pix-teste",
            ),
        )
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Fortaleza"))

        val backupJson = transfer.exportJson()
        transfer.erase()
        assertEquals(0, countRows(db, "clients"))
        assertEquals(0, countRows(db, "appointments"))

        val validatedForRollback = transfer.validateBackupStream(ByteArrayInputStream(backupJson.toByteArray(Charsets.UTF_8)))
        try {
            transfer.restoreValidated(
                validated = validatedForRollback,
                beforeTransactionCommit = { throw IllegalStateException("falha no commit") },
            )
            fail("Esperava exceção de beforeTransactionCommit")
        } catch (expected: IllegalStateException) {
            assertEquals("falha no commit", expected.message)
        }
        assertEquals(0, countRows(db, "clients"))
        assertEquals(0, countRows(db, "appointments"))
        assertEquals(0, countRows(db, "inbound_events"))

        val validated = transfer.validateBackupStream(ByteArrayInputStream(backupJson.toByteArray(Charsets.UTF_8)))
        assertEquals(RestoreCompletion.COMPLETE, transfer.restoreValidated(validated))

        assertEquals(recordCount, countRows(db, "clients"))
        assertEquals(recordCount, countRows(db, "appointments"))
        assertEquals(4, countRows(db, "professional_services"))
        assertEquals(2, countRows(db, "working_hours"))
        assertEquals(1, countRows(db, "time_blocks"))
        assertEquals(1, countRows(db, "conversation_sessions"))
        assertEquals(expectedMarks.size, countRows(db, "inbound_events"))

        val frozenSample = dao.appointment("a-1204")
        assertNotNull(frozenSample)
        assertTrue(frozenSample!!.priceFrozen)
        assertEquals(4_204L, frozenSample.priceCents)

        val unfrozenSample = dao.appointment("a-1203")
        assertNotNull(unfrozenSample)
        assertFalse(unfrozenSample!!.priceFrozen)
        assertEquals(4_203L, unfrozenSample.priceCents)

        assertEquals(now - 5_000L, dao.inboundEventAt(marcadoEventKey(preBlock)))
        assertEquals(now - 4_000L, dao.inboundEventAt(soltaEventKey(soltaChat)))
        assertEquals(now - 3_000L, dao.inboundEventAt(separadaEventKey(separadaChat)))
        assertEquals(now - 524L, dao.inboundEventAt(soltaEventKey(waId(524))))

        val prefs = dao.conversationPreferences()
        assertNotNull(prefs)
        assertEquals(45, prefs!!.timeoutMinutes)
        assertEquals("PIX", prefs.paymentMode)
        assertEquals("chave-pix-teste", prefs.pixKey)

        val settings = dao.settingsValue()
        assertNotNull(settings)
        assertTrue(settings!!.paused)
        assertEquals("America/Fortaleza", settings.timezone)
    }

    @Test
    fun `metodos de lote preservam estrategias upsert abort e ignore`() = withDb { db ->
        val dao = db.dao()

        dao.saveClients(listOf(ClientEntity("c1", "Nome Antigo", "111")))
        dao.saveClients(
            listOf(
                ClientEntity("c1", "Nome Novo", "222"),
                ClientEntity("c2", "Outro", "333"),
            ),
        )
        assertEquals("Nome Novo", dao.client("c1")?.name)
        assertEquals("222", dao.client("c1")?.phone)
        assertEquals("Outro", dao.client("c2")?.name)

        dao.insertEvents(listOf(InboundEventEntity("evt-1", 10L)))
        dao.insertEvents(
            listOf(
                InboundEventEntity("evt-1", 999L),
                InboundEventEntity("evt-2", 20L),
            ),
        )
        assertEquals(10L, dao.inboundEventAt("evt-1"))
        assertEquals(20L, dao.inboundEventAt("evt-2"))

        dao.saveServices(listOf(ServiceEntity("s1", "Corte", 30, 4_000L)))
        dao.saveProfessionals(listOf(ProfessionalEntity("p1", "Ana")))
        dao.saveProfessionalServices(listOf(ProfessionalServiceEntity("p1", "s1")))
        dao.saveProfessionalServices(listOf(ProfessionalServiceEntity("p1", "s1")))
        assertEquals(1, countRows(db, "professional_services"))

        dao.insertAppointments(
            listOf(AppointmentEntity("a1", "c1", "p1", "s1", 1_000L, 2_000L, "CONFIRMED")),
        )
        try {
            db.withTransaction {
                dao.insertAppointments(
                    listOf(
                        AppointmentEntity("a2", "c1", "p1", "s1", 3_000L, 4_000L, "CONFIRMED"),
                        AppointmentEntity("a1", "c1", "p1", "s1", 5_000L, 6_000L, "CONFIRMED"),
                    ),
                )
            }
            fail("Esperava SQLiteConstraintException para PK duplicada em insertAppointments")
        } catch (_: SQLiteConstraintException) {
            // Esperado: OnConflictStrategy.ABORT desfaz a transação inteira.
        }
        assertNull(dao.appointment("a2"))
        assertEquals(1, countRows(db, "appointments"))
    }

    @Test
    fun `readTables e readOwnerMarks reusam sets sem vazar entre linhas e rejeitam duplicata real`() = withDb { db ->
        val transfer = LocalDataTransfer(db, now = { 1_800_000_000_000L })
        val chatA = waId(10)
        val chatB = waId(11)

        val validJson = minimalValidBackup(
            clients = JSONArray()
                .put(JSONObject().put("id", "c1").put("name", "Ana").put("phone", ""))
                .put(JSONObject().put("id", "c2").put("name", "Beto").put("phone", "")),
            ownerMarks = JSONArray()
                .put(JSONObject().put("key", soltaEventKey(chatA)).put("at", 100))
                .put(JSONObject().put("key", soltaEventKey(chatB)).put("at", 200)),
        ).toString()
        transfer.validateBackup(validJson)

        val dupFieldInSecondClient = minimalValidBackup().toString().replace(
            "\"clients\":[]",
            "\"clients\":[{\"id\":\"c1\",\"name\":\"Ana\",\"phone\":\"\"},{\"id\":\"c2\",\"id\":\"c2\",\"name\":\"Beto\",\"phone\":\"\"}]",
        )
        assertTrue(dupFieldInSecondClient.contains("\"id\":\"c2\",\"id\":\"c2\""))
        expectBackupError(dupFieldInSecondClient, BackupValidationError.CORRUPTED_DATA, transfer)

        val dupFieldInSecondMark = minimalValidBackup().toString().replace(
            "\"ownerMarks\":[]",
            "\"ownerMarks\":[{\"key\":\"${soltaEventKey(chatA)}\",\"at\":100},{\"key\":\"${soltaEventKey(chatB)}\",\"at\":200,\"at\":201}]",
        )
        assertTrue(dupFieldInSecondMark.contains("\"at\":200,\"at\":201"))
        expectBackupError(dupFieldInSecondMark, BackupValidationError.CORRUPTED_DATA, transfer)

        val dupKeyAcrossMarks = minimalValidBackup(
            ownerMarks = JSONArray()
                .put(JSONObject().put("key", soltaEventKey(chatA)).put("at", 100))
                .put(JSONObject().put("key", soltaEventKey(chatA)).put("at", 200)),
        ).toString()
        expectBackupError(dupKeyAcrossMarks, BackupValidationError.CORRUPTED_DATA, transfer)
    }

    @Test
    fun `pruneOldTerminalOutbox preserva pendentes incertos failed reconhecido human e ultimos 1000`() = withDb { db ->
        val dao = db.dao()
        val humanChat = waId(100)
        val regularChat = waId(101)
        dao.saveConversation(ConversationSessionEntity(humanChat, "c1", "HUMAN", null, null, null, null, false, 10L, "bk-h"))
        dao.saveConversation(ConversationSessionEntity(regularChat, "c2", "SERVICE", null, null, null, null, false, 10L, "bk-r"))

        dao.enqueue(OutboxEntity("old-sent", regularChat, "b", "d-sent", state = "SENT", attempts = 1))
        dao.enqueue(OutboxEntity("old-cancel", regularChat, "b", "d-cancel", state = "CANCELLED"))
        dao.enqueue(OutboxEntity("old-fail", regularChat, "b", "d-fail", state = "FAILED", attempts = 3, nextAttemptAt = 0L))
        dao.enqueue(OutboxEntity("old-fail-ack", regularChat, "b", "d-fail-ack", state = "FAILED", attempts = 3, nextAttemptAt = -1L))
        dao.enqueue(OutboxEntity("old-pending", regularChat, "b", "d-pending", state = "PENDING"))
        dao.enqueue(OutboxEntity("old-uncertain", regularChat, "b", "d-uncertain", state = "UNCERTAIN", attempts = 1))
        dao.enqueue(OutboxEntity("old-human-handoff", humanChat, "b", "handoff:$humanChat:1", state = "SENT", attempts = 1))
        dao.enqueue(OutboxEntity("old-human-wait", humanChat, "b", "wait:$humanChat:2", state = "CANCELLED"))
        dao.enqueue(OutboxEntity("old-human-fail", humanChat, "b", "d-h-fail", state = "FAILED", attempts = 3, nextAttemptAt = 0L))

        for (i in 0 until 1_000) {
            dao.enqueue(OutboxEntity("recent-$i", regularChat, "b", "recent:$i", state = "SENT", attempts = 1))
        }

        assertEquals(0, dao.pruneOldTerminalOutbox(-1))
        assertEquals(3, dao.pruneOldTerminalOutbox(1_000))

        val remainingIds = dao.outboxMessages().map { it.id }.toSet()
        assertFalse("old-sent" in remainingIds)
        assertFalse("old-cancel" in remainingIds)
        assertFalse("old-fail" in remainingIds)
        assertTrue("old-fail-ack" in remainingIds)
        assertTrue("old-pending" in remainingIds)
        assertTrue("old-uncertain" in remainingIds)
        assertTrue("old-human-handoff" in remainingIds)
        assertTrue("old-human-wait" in remainingIds)
        assertTrue("old-human-fail" in remainingIds)
        assertTrue("recent-0" in remainingIds)
        assertTrue("recent-999" in remainingIds)
        assertEquals(1_006, remainingIds.size)

        assertEquals(0, dao.pruneOldTerminalOutbox(1_000))
    }

    @Test
    fun `pruneOldTerminalOutbox com 1000 ou menos linhas nao apaga nada e conta pendentes recentes`() = withDb { db ->
        val dao = db.dao()
        val chat = waId(102)
        for (i in 0 until 1_000) {
            dao.enqueue(OutboxEntity("only-$i", chat, "b", "only:$i", state = "SENT", attempts = 1))
        }
        assertEquals(0, dao.pruneOldTerminalOutbox(1_000))
        assertEquals(1_000, countRows(db, "outbox"))

        db.openHelper.writableDatabase.execSQL("DELETE FROM outbox")
        for (i in 0 until 10) {
            dao.enqueue(OutboxEntity("old-term-$i", chat, "b", "old-term:$i", state = "SENT", attempts = 1))
        }
        for (i in 0 until 1_000) {
            dao.enqueue(OutboxEntity("new-pend-$i", chat, "b", "new-pend:$i", state = "PENDING"))
        }
        assertEquals(10, dao.pruneOldTerminalOutbox(1_000))
        assertEquals(1_000, countRows(db, "outbox"))
        assertTrue(dao.outboxMessages().all { it.state == "PENDING" })
    }

    @Test
    fun `pruneOldNonHumanSessions preserva HUMAN pausadas e recentes`() = withDb { db ->
        val dao = db.dao()
        val cutoff = 30L * dayMs
        dao.saveConversations(
            listOf(
                ConversationSessionEntity(waId(201), "c1", "SERVICE", null, null, null, null, false, cutoff - 1L, "k1"),
                ConversationSessionEntity(waId(202), "c1", "COMPLETE", null, null, null, null, false, cutoff, "k2"),
                ConversationSessionEntity(waId(203), "c1", "SERVICE", null, null, null, null, false, cutoff + 1L, "k3"),
                ConversationSessionEntity(waId(204), "c1", "SERVICE", null, null, null, null, true, 0L, "k4"),
                ConversationSessionEntity(waId(205), "c1", "HUMAN", null, null, null, null, false, 0L, "k5"),
                ConversationSessionEntity(waId(206), "c1", "HUMAN", null, null, null, null, true, 0L, "k6"),
            ),
        )

        assertEquals(0, dao.pruneOldNonHumanSessions(-1L))
        assertEquals(0, dao.pruneOldNonHumanSessions(0L))
        assertEquals(1, dao.pruneOldNonHumanSessions(cutoff))
        assertEquals(
            setOf(waId(202), waId(203), waId(204), waId(205), waId(206)),
            dao.allConversations().map { it.conversationId }.toSet(),
        )
        assertEquals(0, dao.pruneOldNonHumanSessions(cutoff))
    }

    @Test
    fun `pruneOldAuditEvents com 1050 antigos e 20 novos mantem os 1000 mais recentes`() = withDb { db ->
        val dao = db.dao()
        val cutoff = 1_500L
        db.withTransaction {
            for (i in 0 until 1_050) {
                dao.insertAuditEvent(AuditEventEntity("old-${i.toString().padStart(4, '0')}", "BOOKED", null, i.toLong()))
            }
            for (i in 0 until 20) {
                dao.insertAuditEvent(AuditEventEntity("new-${i.toString().padStart(4, '0')}", "BOOKED", null, 2_000L + i))
            }
        }

        assertEquals(0, dao.pruneOldAuditEvents(cutoff, -1))
        assertEquals(70, dao.pruneOldAuditEvents(cutoff, 1_000))
        assertEquals(1_000, countRows(db, "local_audit_events"))
        assertEquals(70L, minAuditOccurredAt(db))
        val ids = allAuditIds(db)
        assertEquals(20, ids.count { it.startsWith("new-") })
        assertTrue("old-0070" in ids)
        assertFalse("old-0069" in ids)
        assertEquals(0, dao.pruneOldAuditEvents(cutoff, 1_000))
    }

    @Test
    fun `pruneOldAuditEvents com 1200 novos e 50 antigos remove todos os antigos`() = withDb { db ->
        val dao = db.dao()
        val cutoff = 1_500L
        db.withTransaction {
            for (i in 0 until 50) {
                dao.insertAuditEvent(AuditEventEntity("old-${i.toString().padStart(4, '0')}", "BOOKED", null, i.toLong()))
            }
            for (i in 0 until 1_200) {
                dao.insertAuditEvent(AuditEventEntity("new-${i.toString().padStart(4, '0')}", "BOOKED", null, 2_000L + i))
            }
        }

        assertEquals(50, dao.pruneOldAuditEvents(cutoff, 1_000))
        assertEquals(1_200, countRows(db, "local_audit_events"))
        assertTrue(allAuditIds(db).none { it.startsWith("old-") })
        assertEquals(0, dao.pruneOldAuditEvents(cutoff, 1_000))
    }

    @Test
    fun `pruneOldInboundEvents preserva dano_recuperado e todas as 7 marcas permanentes`() = withDb { db ->
        val dao = db.dao()
        val cutoff = 10L * dayMs
        val expectedRemaining = mutableSetOf<String>()
        var expectedDeleted = 0

        dao.insertEvent(InboundEventEntity("evento-antigo", 0L))
        expectedDeleted++
        dao.insertEvent(InboundEventEntity("evento-borda", cutoff - 1L))
        expectedDeleted++
        dao.insertEvent(InboundEventEntity("evento-exato", cutoff))
        expectedRemaining += "evento-exato"

        for (prefix in permanentPrefixes + "dano_recuperado:") {
            val key = "${prefix}item-1"
            dao.insertEvent(InboundEventEntity(key, 0L))
            expectedRemaining += key
            dao.insertEvent(InboundEventEntity("${prefix.dropLast(1)};item-1", cutoff - 1L))
            expectedDeleted++
        }
        dao.insertEvent(InboundEventEntity("Dano_recuperado:item-1", 0L))
        expectedDeleted++

        assertEquals(expectedDeleted, dao.pruneOldInboundEvents(cutoff))
        assertEquals(expectedRemaining, allInboundKeys(db))
        assertEquals(0, dao.pruneOldInboundEvents(cutoff))
    }

    @Test
    fun `ConversationBindings observe poda outbox sessoes e auditoria preservando marcas e dano_recuperado`() = withDb { db ->
        val dao = db.dao()
        val bindings = ConversationBindings(db)
        val humanChat = waId(300)
        val oldSessionChat = waId(301)
        val freshSessionChat = waId(302)
        val pausedSessionChat = waId(303)
        val observerChat = waId(304)

        dao.saveConversations(
            listOf(
                ConversationSessionEntity(humanChat, "c1", "HUMAN", null, null, null, null, false, 0L, "bk-h"),
                ConversationSessionEntity(oldSessionChat, "c2", "SERVICE", null, null, null, null, false, 69L * dayMs, "bk-o"),
                ConversationSessionEntity(freshSessionChat, "c3", "SERVICE", null, null, null, null, false, 71L * dayMs, "bk-f"),
                ConversationSessionEntity(pausedSessionChat, "c4", "SERVICE", null, null, null, null, true, 0L, "bk-p"),
            ),
        )
        dao.enqueue(OutboxEntity("old-term", oldSessionChat, "b", "old-term", state = "SENT", attempts = 1))
        dao.enqueue(OutboxEntity("old-human", humanChat, "b", "handoff:$humanChat:1", state = "SENT", attempts = 1))
        dao.enqueue(OutboxEntity("old-ack", oldSessionChat, "b", "old-ack", state = "FAILED", attempts = 3, nextAttemptAt = -1L))
        for (i in 0 until 1_000) {
            dao.enqueue(OutboxEntity("keep-$i", freshSessionChat, "b", "keep:$i", state = "SENT", attempts = 1))
        }
        db.withTransaction {
            for (i in 0 until 1_020) {
                dao.insertAuditEvent(AuditEventEntity("audit-old-${i.toString().padStart(4, '0')}", "BOOKED", null, 5L * dayMs + i))
            }
            for (i in 0 until 10) {
                dao.insertAuditEvent(AuditEventEntity("audit-new-${i.toString().padStart(2, '0')}", "BOOKED", null, 95L * dayMs + i))
            }
        }
        val preservedEvents = (permanentPrefixes + "dano_recuperado:").map { "${it}keep" }
        preservedEvents.forEach { dao.insertEvent(InboundEventEntity(it, 0L)) }
        dao.insertEvent(InboundEventEntity("msg-antiga", 0L))

        // Relógio pequeno: cutoffs negativos não apagam sessões nem auditoria com timestamp >= 0.
        bindings.observe(observerChat, "Ana", 1_000L)
        assertNotNull(dao.conversation(oldSessionChat))
        assertEquals(1_030, countRows(db, "local_audit_events"))
        assertEquals(1, dao.inboundEventCount("msg-antiga"))

        val now = 100L * dayMs
        bindings.observe(observerChat, "Ana", now)

        assertNull(dao.conversation(oldSessionChat))
        assertNotNull(dao.conversation(freshSessionChat))
        assertNotNull(dao.conversation(pausedSessionChat))
        assertNotNull(dao.conversation(humanChat))

        val outboxIds = dao.outboxMessages().map { it.id }.toSet()
        assertFalse("old-term" in outboxIds)
        assertTrue("old-human" in outboxIds)
        assertTrue("old-ack" in outboxIds)
        assertEquals(1_002, outboxIds.size)

        assertEquals(1_000, countRows(db, "local_audit_events"))
        assertEquals(10, allAuditIds(db).count { it.startsWith("audit-new-") })

        assertEquals(0, dao.inboundEventCount("msg-antiga"))
        preservedEvents.forEach { key ->
            assertEquals("Marca $key deve sobreviver", 0L, dao.inboundEventAt(key))
        }
    }

    @Test
    fun `ConversationBindings observe aplica throttle de 1h por banco e repoda apos avanco ou recuo`() = withDb { db ->
        val dao = db.dao()
        val chat = waId(310)
        val extraChat = waId(311)
        val t0 = 100L * dayMs
        val hourMs = ConversationBindings.PRUNE_INTERVAL_MS

        for (i in 0 until 1_001) {
            dao.enqueue(OutboxEntity("th-out-$i", chat, "b", "th-out:$i", state = "SENT", attempts = 1))
        }
        dao.saveConversation(ConversationSessionEntity(extraChat, "c1", "SERVICE", null, null, null, null, false, t0 - 31L * dayMs, "bk-1"))
        db.withTransaction {
            for (i in 0 until 1_001) {
                dao.insertAuditEvent(AuditEventEntity("th-aud-${i.toString().padStart(4, '0')}", "BOOKED", null, 5L * dayMs + i))
            }
        }

        // 1ª chamada: poda imediata.
        ConversationBindings(db).observe(chat, "Ana", t0)
        assertEquals(1_000, countRows(db, "outbox"))
        assertNull(dao.conversation(extraChat))
        assertEquals(1_000, countRows(db, "local_audit_events"))

        // Novos registros elegíveis + nova instância ConversationBindings(db) antes de completar 1h: pula as 3 podas pesadas.
        dao.enqueue(OutboxEntity("th-out-extra-1", chat, "b", "th-out-extra:1", state = "SENT", attempts = 1))
        dao.saveConversation(ConversationSessionEntity(extraChat, "c1", "SERVICE", null, null, null, null, false, t0 - 31L * dayMs, "bk-2"))
        dao.insertAuditEvent(AuditEventEntity("th-aud-extra-1", "BOOKED", null, 5L * dayMs + 2_000L))

        ConversationBindings(db).observe(chat, "Ana", t0 + hourMs - 1L)
        assertEquals(1_001, countRows(db, "outbox"))
        assertNotNull(dao.conversation(extraChat))
        assertEquals(1_001, countRows(db, "local_audit_events"))

        // Ao completar 1h: poda novamente.
        ConversationBindings(db).observe(chat, "Ana", t0 + hourMs)
        assertEquals(1_000, countRows(db, "outbox"))
        assertNull(dao.conversation(extraChat))
        assertEquals(1_000, countRows(db, "local_audit_events"))

        // Relógio recuado abaixo da última poda: poda novamente e atualiza o marco para o novo relógio.
        dao.enqueue(OutboxEntity("th-out-extra-2", chat, "b", "th-out-extra:2", state = "SENT", attempts = 1))
        dao.saveConversation(ConversationSessionEntity(extraChat, "c1", "SERVICE", null, null, null, null, false, t0 - 31L * dayMs, "bk-3"))
        dao.insertAuditEvent(AuditEventEntity("th-aud-extra-2", "BOOKED", null, 5L * dayMs + 3_000L))

        ConversationBindings(db).observe(chat, "Ana", t0 + hourMs / 2L)
        assertEquals(1_000, countRows(db, "outbox"))
        assertNull(dao.conversation(extraChat))
        assertEquals(1_000, countRows(db, "local_audit_events"))

        // Logo após o recuo (1 min depois), o throttle volta a valer.
        dao.enqueue(OutboxEntity("th-out-extra-3", chat, "b", "th-out-extra:3", state = "SENT", attempts = 1))
        dao.saveConversation(ConversationSessionEntity(extraChat, "c1", "SERVICE", null, null, null, null, false, t0 - 31L * dayMs, "bk-4"))
        dao.insertAuditEvent(AuditEventEntity("th-aud-extra-3", "BOOKED", null, 5L * dayMs + 4_000L))

        ConversationBindings(db).observe(chat, "Ana", t0 + hourMs / 2L + 60_000L)
        assertEquals(1_001, countRows(db, "outbox"))
        assertNotNull(dao.conversation(extraChat))
        assertEquals(1_001, countRows(db, "local_audit_events"))
    }

    @Test
    fun `futureConfirmedAppointmentCountForService diferencia andamento limite futuro cancelado e outro servico`() = withDb { db ->
        val dao = db.dao()
        val now = 10_000L
        dao.insertAppointments(
            listOf(
                AppointmentEntity("ongoing", "c1", "p1", "s1", now - 100L, now + 100L, "CONFIRMED"),
                AppointmentEntity("exact", "c1", "p1", "s1", now, now + 100L, "CONFIRMED"),
                AppointmentEntity("future-1", "c1", "p1", "s1", now + 1L, now + 100L, "CONFIRMED"),
                AppointmentEntity("future-2", "c1", "p1", "s1", now + 500L, now + 600L, "CONFIRMED"),
                AppointmentEntity("cancelled", "c1", "p1", "s1", now + 500L, now + 600L, "CANCELLED"),
                AppointmentEntity("other-svc", "c1", "p1", "s2", now + 500L, now + 600L, "CONFIRMED"),
            ),
        )

        val futureRows = dao.futureConfirmedAppointments(now)
        for (serviceId in listOf("s1", "s2", "s3")) {
            assertEquals(
                countFutureConfirmedAppointmentsForService(serviceId, futureRows, now),
                dao.futureConfirmedAppointmentCountForService(serviceId, now),
            )
        }
        assertEquals(2, dao.futureConfirmedAppointmentCountForService("s1", now))
        assertEquals(1, dao.futureConfirmedAppointmentCountForService("s2", now))
        assertEquals(0, dao.futureConfirmedAppointmentCountForService("s3", now))
    }

    @Test
    fun `EXPLAIN QUERY PLAN das novas queries usa indices esperados do schema v18`() = withDb { db ->
        val writable = db.openHelper.writableDatabase

        val outboxPlan = queryPlanDetails(
            writable,
            "DELETE FROM outbox WHERE 1000 >= 0 " +
                "AND state IN ('SENT', 'CANCELLED', 'FAILED') " +
                "AND NOT (state = 'FAILED' AND nextAttemptAt = -1) " +
                "AND rowid <= (SELECT rowid FROM outbox ORDER BY rowid DESC LIMIT 1 OFFSET 1000) " +
                "AND NOT EXISTS (SELECT 1 FROM conversation_sessions s WHERE s.conversationId = outbox.conversationId AND s.step = 'HUMAN')",
        )
        assertTrue(
            "Plano pruneOldTerminalOutbox sem index_outbox_state nem INTEGER PRIMARY KEY: $outboxPlan",
            outboxPlan.contains("index_outbox_state") || outboxPlan.contains("INTEGER PRIMARY KEY"),
        )

        val sessionsPlan = queryPlanDetails(
            writable,
            "DELETE FROM conversation_sessions WHERE step != 'HUMAN' AND paused = 0 AND updatedAt < 1000",
        )
        assertTrue(
            "Plano pruneOldNonHumanSessions sem index_conversation_sessions_updatedAt: $sessionsPlan",
            sessionsPlan.contains("index_conversation_sessions_updatedAt"),
        )

        val auditPlan = queryPlanDetails(
            writable,
            "DELETE FROM local_audit_events WHERE 1000 >= 0 AND occurredAt < 1000 " +
                "AND id NOT IN (SELECT id FROM local_audit_events ORDER BY occurredAt DESC, id ASC LIMIT 1000)",
        )
        assertTrue(
            "Plano pruneOldAuditEvents sem index_local_audit_events_occurredAt: $auditPlan",
            auditPlan.contains("index_local_audit_events_occurredAt"),
        )

        val serviceCountPlan = queryPlanDetails(
            writable,
            "SELECT COUNT(*) FROM appointments WHERE serviceId='s1' AND status='CONFIRMED' AND startsAtEpochMs > 1000",
        )
        assertTrue(
            "Plano futureConfirmedAppointmentCountForService sem índice esperado: $serviceCountPlan",
            serviceCountPlan.contains("index_appointments_status_startsAtEpochMs_endsAtEpochMs"),
        )
    }
}
