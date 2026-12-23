package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupCompactExportTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val chatLinked = "wa:" + "1a".repeat(32)
    private val chatBlocked = "wa:" + "2b".repeat(32)
    private val chatPausedTimed = "wa:" + "3c".repeat(32)
    private val chatPausedPerm = "wa:" + "4d".repeat(32)
    private val chatHuman = "wa:" + "5e".repeat(32)
    private val chatCompleted = "wa:" + "6f".repeat(32)
    private val chatAskName = "wa:" + "70".repeat(32)

    private val exportNow = 1_750_000_000_000L
    private val restoreNow = exportNow + 60_000L
    private val humanAskedAt = exportNow - 120_000L
    private val pausedTimedAt = exportNow - 10 * 60_000L
    private val bookingStart = exportNow + 2 * 3_600_000L

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    private fun countRows(db: AppDatabase, tableName: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private suspend fun seedFullShop(db: AppDatabase) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("svc-cut", "Corte", 30, 4500L, active = true))
        dao.saveService(ServiceEntity("svc-color", "Coloração", 90, 15000L, active = false))
        dao.saveProfessional(ProfessionalEntity("pro-ana", "Ana", active = true))
        dao.saveProfessional(ProfessionalEntity("pro-bia", "Bia", active = false))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-ana", "svc-cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-bia", "svc-color"))
        dao.saveClient(ClientEntity("cli-1", "Carla Dias", "+5534991111111", source = null, nameConfirmed = true))
        dao.saveClient(ClientEntity("cli-2", "Bruno Alves", "", source = "whatsapp", nameConfirmed = false))
        dao.saveClient(ClientEntity("cli-3", "Paula Lima", "+5534993333333", source = null, nameConfirmed = true))
        dao.saveClient(ClientEntity("cli-4", "Henrique Prado", "+5534994444444", source = null, nameConfirmed = true))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-mon", "pro-ana", 1, 540, 1080))
        dao.saveTimeBlock(
            TimeBlockEntity(
                id = "tb-lunch",
                professionalId = "pro-ana",
                startsAtEpochMs = bookingStart + 3_600_000L,
                endsAtEpochMs = bookingStart + 7_200_000L,
                reason = "Almoço",
            ),
        )
        dao.insertAppointment(
            AppointmentEntity(
                id = "apt-confirmed",
                clientId = "cli-1",
                professionalId = "pro-ana",
                serviceId = "svc-cut",
                startsAtEpochMs = bookingStart,
                endsAtEpochMs = bookingStart + 1_800_000L,
                status = "CONFIRMED",
                priceCents = 3800L,
            ),
        )
        dao.insertAppointment(
            AppointmentEntity(
                id = "apt-cancelled",
                clientId = "cli-3",
                professionalId = "pro-bia",
                serviceId = "svc-color",
                startsAtEpochMs = bookingStart,
                endsAtEpochMs = bookingStart + 5_400_000L,
                status = "CANCELLED",
                priceCents = 15000L,
            ),
        )
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Manaus"))

        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatLinked,
                displayLabel = "Carla Dias",
                clientId = "cli-1",
                paused = false,
                lastSeenAt = exportNow - 5_000L,
                automationSince = exportNow - 10_000L,
                lastProcessedAt = exportNow - 5_000L,
                blocked = false,
                invalidStreak = 1,
                pausedAt = 0L,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatBlocked,
                displayLabel = "Spam",
                clientId = null,
                paused = true,
                lastSeenAt = exportNow - 8_000L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatPausedTimed,
                displayLabel = "Bruno Alves",
                clientId = "cli-2",
                paused = true,
                lastSeenAt = pausedTimedAt,
                blocked = false,
                pausedAt = pausedTimedAt,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatPausedPerm,
                displayLabel = "Paula Lima",
                clientId = "cli-3",
                paused = true,
                lastSeenAt = exportNow - 9_000L,
                blocked = false,
                pausedAt = 0L,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatHuman,
                displayLabel = "Henrique Prado",
                clientId = "cli-4",
                paused = false,
                lastSeenAt = humanAskedAt,
                blocked = false,
                pausedAt = 0L,
            ),
        )

        // Uma sessão HUMAN (deve ir na cópia) e três sessões em outras etapas (descartadas pela restauração).
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatHuman,
                clientId = "cli-4",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = humanAskedAt,
                bookingKey = "bk-human",
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatLinked,
                clientId = "cli-1",
                step = "SERVICE",
                service = "svc-cut",
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = exportNow - 4_000L,
                bookingKey = "bk-service",
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatCompleted,
                clientId = "cli-3",
                step = "COMPLETE",
                service = "svc-color",
                professional = "pro-bia",
                date = "2026-12-23",
                time = "10:00",
                paused = false,
                updatedAt = exportNow - 3_000L,
                bookingKey = "bk-complete",
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatAskName,
                clientId = "cli-2",
                step = "ASK_NAME",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = exportNow - 2_000L,
                bookingKey = "bk-ask-name",
            ),
        )

        // Menus efêmeros (descartados pela restauração), lembretes (prometidos no aviso da tela), outbox e auditoria.
        db.menus().save(
            ConversationMenuEntity(
                conversationId = chatLinked,
                kind = "SERVICE",
                itemsJson = """{"items":[{"id":"svc-cut","label":"Corte","revision":"1"}]}""",
                createdAt = exportNow - 4_000L,
            ),
        )
        db.menus().save(
            ConversationMenuEntity(
                conversationId = chatHuman,
                kind = "MAIN",
                itemsJson = """{"items":[{"id":"1","label":"Agendar","revision":"1"}]}""",
                createdAt = humanAskedAt,
            ),
        )
        dao.insertReminder(
            ReminderEntity(
                id = "rem-pending",
                appointmentId = "apt-confirmed",
                dueAtEpochMs = bookingStart - 1_800_000L,
                status = "PENDING",
                requestKey = "rk-pending",
                appointmentStartsAtEpochMs = bookingStart,
            ),
        )
        dao.insertReminder(
            ReminderEntity(
                id = "rem-done",
                appointmentId = "apt-confirmed",
                dueAtEpochMs = bookingStart - 3_600_000L,
                status = "DONE",
                requestKey = "rk-done",
                appointmentStartsAtEpochMs = bookingStart,
            ),
        )
        dao.enqueue(OutboxEntity("out-1", chatLinked, "Olá!", "dedup-1", state = "SENT", attempts = 1))
        dao.insertAuditEvent(AuditEventEntity("aud-1", "BOOKED", "apt-confirmed", exportNow - 50_000L))
    }

    private data class RestoredStateSnapshot(
        val services: List<ServiceEntity>,
        val professionals: List<ProfessionalEntity>,
        val professionalServices: List<ProfessionalServiceEntity>,
        val clients: List<ClientEntity>,
        val workingHours: List<WorkingHoursEntity>,
        val timeBlocks: List<TimeBlockEntity>,
        val appointments: List<AppointmentEntity>,
        val bindings: List<MessagingBindingEntity>,
        val sessions: List<ConversationSessionEntity>,
        val settings: BotSettingsEntity?,
        val remindersCount: Int,
        val menusCount: Int,
        val outboxCount: Int,
        val auditCount: Int,
    )

    private suspend fun captureState(db: AppDatabase): RestoredStateSnapshot {
        val dao = db.dao()
        return RestoredStateSnapshot(
            services = dao.allServices(),
            professionals = dao.allProfessionals(),
            professionalServices = dao.allProfessionalServices(),
            clients = dao.clients().first(),
            workingHours = dao.allWorkingHours(),
            timeBlocks = dao.allTimeBlocks(),
            appointments = dao.appointments().first(),
            bindings = dao.messagingBindings().first().sortedBy { it.conversationId },
            sessions = dao.conversations().first().sortedBy { it.conversationId },
            settings = dao.settingsValue(),
            remindersCount = countRows(db, "reminders"),
            menusCount = countRows(db, "conversation_menus"),
            outboxCount = countRows(db, "outbox"),
            auditCount = countRows(db, "local_audit_events"),
        )
    }

    @Test(timeout = 30_000)
    fun `exported backup is compact without indentation omits discarded rows and keeps all table keys`() = runBlocking {
        val db = openInMemoryDb()
        try {
            seedFullShop(db)

            val transfer = LocalDataTransfer(db, now = { exportNow })
            val exported = transfer.exportJson()
            val streamOut = ByteArrayOutputStream()
            val summary = transfer.exportToStream(streamOut)
            val streamText = streamOut.toString("UTF-8")

            assertEquals(exported, streamText)
            assertEquals(streamOut.toByteArray().size.toLong(), summary.byteCount)
            assertTrue(summary.supportsRestore)

            // Sem indentação (nenhuma quebra de linha com recuo nem quebras literais no documento JSON).
            assertFalse("Cópia exportada não deve ter quebra de linha com recuo", exported.contains("\n "))
            assertFalse("Cópia exportada não deve conter quebra de linha literal", exported.contains('\n'))
            assertFalse("Cópia exportada não deve conter retorno de carro literal", exported.contains('\r'))

            val root = JSONObject(exported)
            assertEquals("Salão em Dia", root.getString("application"))
            assertEquals(15, root.getInt("databaseVersion"))
            val tables = root.getJSONObject("tables")
            assertEquals(17, tables.length())

            // Tabelas descartadas continuam presentes como lista vazia para versões antigas aceitarem.
            for (emptyTable in listOf("conversation_menus", "outbox", "local_audit_events")) {
                assertTrue("Tabela $emptyTable deve permanecer no JSON", tables.has(emptyTable))
                assertEquals("Tabela $emptyTable deve sair vazia", 0, tables.getJSONArray(emptyTable).length())
            }

            // conversation_sessions continua presente e leva somente sessões HUMAN.
            assertTrue(tables.has("conversation_sessions"))
            val exportedSessions = tables.getJSONArray("conversation_sessions")
            assertEquals(1, exportedSessions.length())
            assertEquals(chatHuman, exportedSessions.getJSONObject(0).getString("conversationId"))
            assertEquals("HUMAN", exportedSessions.getJSONObject(0).getString("step"))

            // reminders permanece exportada porque o aviso em OperationsHistoryPanel.kt promete todos os lembretes na cópia.
            assertTrue(tables.has("reminders"))
            assertEquals(2, tables.getJSONArray("reminders").length())

            // Exportar nunca apaga dados locais do banco.
            assertEquals(2, countRows(db, "conversation_menus"))
            assertEquals(4, countRows(db, "conversation_sessions"))
            assertEquals(2, countRows(db, "reminders"))
        } finally {
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `exported backup keeps conversation_sessions as empty array when only non-HUMAN sessions exist`() = runBlocking {
        val db = openInMemoryDb()
        try {
            val dao = db.dao()
            dao.saveClient(ClientEntity("cli-1", "Carla Dias", "+5534991111111"))
            dao.saveSettings(BotSettingsEntity())
            dao.saveConversation(
                ConversationSessionEntity(chatLinked, "cli-1", "SERVICE", null, null, null, null, false, exportNow - 2_000L, "bk-1"),
            )
            dao.saveConversation(
                ConversationSessionEntity(chatCompleted, "cli-1", "COMPLETE", null, null, null, null, false, exportNow - 1_000L, "bk-2"),
            )

            val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
            assertFalse(exported.contains("\n "))
            val tables = JSONObject(exported).getJSONObject("tables")
            assertTrue(tables.has("conversation_sessions"))
            assertEquals(0, tables.getJSONArray("conversation_sessions").length())
            assertTrue(tables.has("conversation_menus"))
            assertEquals(0, tables.getJSONArray("conversation_menus").length())
        } finally {
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `legacy indented backup with reminders menus and mixed sessions restores identically to compact backup`() = runBlocking {
        val sourceDb = openInMemoryDb()
        val legacyJsonDb = openInMemoryDb()
        val legacyStreamDb = openInMemoryDb()
        val compactDb = openInMemoryDb()
        try {
            seedFullShop(sourceDb)
            val compactBackup = LocalDataTransfer(sourceDb, now = { exportNow }).exportJson()

            // Monta uma cópia no formato antigo: indentada com 2 espaços e com reminders, conversation_menus
            // e conversation_sessions (HUMAN + SERVICE + COMPLETE) todos preenchidos.
            val legacyRoot = JSONObject(compactBackup)
            val legacyTables = legacyRoot.getJSONObject("tables")
            legacyTables.put(
                "conversation_menus",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("conversationId", chatLinked)
                            .put("kind", "SERVICE")
                            .put("itemsJson", """{"items":[{"id":"svc-cut","label":"Corte","revision":"1"}]}""")
                            .put("createdAt", exportNow - 4_000L),
                    )
                    .put(
                        JSONObject()
                            .put("conversationId", chatHuman)
                            .put("kind", "MAIN")
                            .put("itemsJson", """{"items":[{"id":"1","label":"Agendar","revision":"1"}]}""")
                            .put("createdAt", humanAskedAt),
                    ),
            )
            val legacySessions = legacyTables.getJSONArray("conversation_sessions")
            legacySessions.put(
                JSONObject()
                    .put("conversationId", chatLinked)
                    .put("clientId", "cli-1")
                    .put("step", "SERVICE")
                    .put("service", "svc-cut")
                    .put("professional", JSONObject.NULL)
                    .put("date", JSONObject.NULL)
                    .put("time", JSONObject.NULL)
                    .put("paused", 0)
                    .put("updatedAt", exportNow - 4_000L)
                    .put("bookingKey", "bk-service")
                    .put("mode", "BOOK")
                    .put("targetAppointmentId", JSONObject.NULL),
            )
            legacySessions.put(
                JSONObject()
                    .put("conversationId", chatCompleted)
                    .put("clientId", "cli-3")
                    .put("step", "COMPLETE")
                    .put("service", "svc-color")
                    .put("professional", "pro-bia")
                    .put("date", "2026-12-23")
                    .put("time", "10:00")
                    .put("paused", 0)
                    .put("updatedAt", exportNow - 3_000L)
                    .put("bookingKey", "bk-complete")
                    .put("mode", "BOOK")
                    .put("targetAppointmentId", JSONObject.NULL),
            )
            val legacyIndentedBackup = legacyRoot.toString(2)

            assertTrue("Fixture antiga deve ter indentação", legacyIndentedBackup.contains("\n  "))
            assertEquals(2, legacyTables.getJSONArray("reminders").length())
            assertEquals(2, legacyTables.getJSONArray("conversation_menus").length())
            assertEquals(3, legacyTables.getJSONArray("conversation_sessions").length())

            LocalDataTransfer(legacyJsonDb, now = { restoreNow }).restoreJson(legacyIndentedBackup)
            LocalDataTransfer(legacyStreamDb, now = { restoreNow }).restoreStream(
                ByteArrayInputStream(legacyIndentedBackup.toByteArray(Charsets.UTF_8)),
            )
            LocalDataTransfer(compactDb, now = { restoreNow }).restoreJson(compactBackup)

            val fromLegacyJson = captureState(legacyJsonDb)
            val fromLegacyStream = captureState(legacyStreamDb)
            val fromCompact = captureState(compactDb)

            assertEquals("Cópia antiga via restoreJson deve produzir o mesmo estado que a cópia compacta", fromCompact, fromLegacyJson)
            assertEquals("Cópia antiga via restoreStream deve produzir o mesmo estado que a cópia compacta", fromCompact, fromLegacyStream)

            // Confirma explicitamente o descarte de reminders, conversation_menus e sessões não-HUMAN, mantendo HUMAN.
            assertEquals(0, fromLegacyJson.remindersCount)
            assertEquals(0, fromLegacyJson.menusCount)
            assertNull(legacyJsonDb.menus().get(chatLinked))
            assertNull(legacyJsonDb.menus().get(chatHuman))
            assertEquals(1, fromLegacyJson.sessions.size)
            assertEquals(chatHuman, fromLegacyJson.sessions.single().conversationId)
            assertEquals("HUMAN", fromLegacyJson.sessions.single().step)
            assertNull(legacyJsonDb.dao().conversation(chatLinked))
            assertNull(legacyJsonDb.dao().conversation(chatCompleted))
        } finally {
            sourceDb.close()
            legacyJsonDb.close()
            legacyStreamDb.close()
            compactDb.close()
        }
    }

    @Test(timeout = 30_000)
    fun `roundtrip preserves clients services professionals links appointments time blocks bindings and HUMAN session`() = runBlocking {
        val sourceDb = openInMemoryDb()
        val restoredJsonDb = openInMemoryDb()
        val restoredStreamDb = openInMemoryDb()
        try {
            seedFullShop(sourceDb)
            val exported = LocalDataTransfer(sourceDb, now = { exportNow }).exportJson()

            LocalDataTransfer(restoredJsonDb, now = { restoreNow }).restoreJson(exported)
            LocalDataTransfer(restoredStreamDb, now = { restoreNow }).restoreStream(
                ByteArrayInputStream(exported.toByteArray(Charsets.UTF_8)),
            )

            for (targetDb in listOf(restoredJsonDb, restoredStreamDb)) {
                val dao = targetDb.dao()

                // Clientes
                assertEquals(
                    setOf(
                        ClientEntity("cli-1", "Carla Dias", "+5534991111111", source = null, nameConfirmed = true),
                        ClientEntity("cli-2", "Bruno Alves", "", source = "whatsapp", nameConfirmed = false),
                        ClientEntity("cli-3", "Paula Lima", "+5534993333333", source = null, nameConfirmed = true),
                        ClientEntity("cli-4", "Henrique Prado", "+5534994444444", source = null, nameConfirmed = true),
                    ),
                    dao.clients().first().toSet(),
                )

                // Serviços
                assertEquals(
                    setOf(
                        ServiceEntity("svc-cut", "Corte", 30, 4500L, active = true),
                        ServiceEntity("svc-color", "Coloração", 90, 15000L, active = false),
                    ),
                    dao.allServices().toSet(),
                )

                // Profissionais
                assertEquals(
                    setOf(
                        ProfessionalEntity("pro-ana", "Ana", active = true),
                        ProfessionalEntity("pro-bia", "Bia", active = false),
                    ),
                    dao.allProfessionals().toSet(),
                )

                // Vínculos (professional_services)
                assertEquals(
                    setOf(
                        ProfessionalServiceEntity("pro-ana", "svc-cut"),
                        ProfessionalServiceEntity("pro-bia", "svc-color"),
                    ),
                    dao.allProfessionalServices().toSet(),
                )

                // Expediente e bloqueios de horário
                assertEquals(
                    listOf(WorkingHoursEntity("wh-ana-mon", "pro-ana", 1, 540, 1080)),
                    dao.allWorkingHours(),
                )
                assertEquals(
                    listOf(
                        TimeBlockEntity(
                            id = "tb-lunch",
                            professionalId = "pro-ana",
                            startsAtEpochMs = bookingStart + 3_600_000L,
                            endsAtEpochMs = bookingStart + 7_200_000L,
                            reason = "Almoço",
                        ),
                    ),
                    dao.allTimeBlocks(),
                )

                // Agendamentos (incluindo preço congelado e status cancelado)
                assertEquals(
                    setOf(
                        AppointmentEntity(
                            id = "apt-confirmed",
                            clientId = "cli-1",
                            professionalId = "pro-ana",
                            serviceId = "svc-cut",
                            startsAtEpochMs = bookingStart,
                            endsAtEpochMs = bookingStart + 1_800_000L,
                            status = "CONFIRMED",
                            priceCents = 3800L,
                        ),
                        AppointmentEntity(
                            id = "apt-cancelled",
                            clientId = "cli-3",
                            professionalId = "pro-bia",
                            serviceId = "svc-color",
                            startsAtEpochMs = bookingStart,
                            endsAtEpochMs = bookingStart + 5_400_000L,
                            status = "CANCELLED",
                            priceCents = 15000L,
                        ),
                    ),
                    dao.appointments().first().toSet(),
                )

                // Conversas ligadas, bloqueadas e pausadas
                val linked = requireNotNull(dao.messagingBinding(chatLinked))
                assertEquals("cli-1", linked.clientId)
                assertEquals("Carla Dias", linked.displayLabel)
                assertFalse(linked.paused)
                assertFalse(linked.blocked)
                assertEquals(0L, linked.pausedAt)
                assertEquals(restoreNow, linked.automationSince)

                val blocked = requireNotNull(dao.messagingBinding(chatBlocked))
                assertNull(blocked.clientId)
                assertEquals("Spam", blocked.displayLabel)
                assertTrue(blocked.blocked)
                assertTrue(blocked.paused)
                assertEquals(0L, blocked.pausedAt)

                val pausedTimed = requireNotNull(dao.messagingBinding(chatPausedTimed))
                assertEquals("cli-2", pausedTimed.clientId)
                assertFalse(pausedTimed.blocked)
                assertTrue(pausedTimed.paused)
                assertEquals(restoreNow, pausedTimed.pausedAt)

                val pausedPerm = requireNotNull(dao.messagingBinding(chatPausedPerm))
                assertEquals("cli-3", pausedPerm.clientId)
                assertFalse(pausedPerm.blocked)
                assertTrue(pausedPerm.paused)
                assertEquals(0L, pausedPerm.pausedAt)

                val humanBinding = requireNotNull(dao.messagingBinding(chatHuman))
                assertEquals("cli-4", humanBinding.clientId)
                assertFalse(humanBinding.blocked)
                assertFalse(humanBinding.paused)

                // Sessão em HUMAN preservada; sessões em outras etapas e menus descartados
                val humanSession = dao.conversation(chatHuman)
                assertNotNull(humanSession)
                assertEquals("HUMAN", humanSession!!.step)
                assertEquals("cli-4", humanSession.clientId)
                assertFalse(humanSession.paused)
                assertEquals(humanAskedAt, humanSession.updatedAt)
                assertEquals("", humanSession.bookingKey)
                assertEquals("BOOK", humanSession.mode)

                assertNull(dao.conversation(chatLinked))
                assertNull(dao.conversation(chatCompleted))
                assertNull(dao.conversation(chatAskName))
                assertEquals(1, dao.conversations().first().size)
                assertEquals(0, countRows(targetDb, "conversation_menus"))

                // Configurações gerais (robô sempre pausado após restaurar, fuso preservado)
                assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), dao.settingsValue())
            }
        } finally {
            sourceDb.close()
            restoredJsonDb.close()
            restoredStreamDb.close()
        }
    }
}
