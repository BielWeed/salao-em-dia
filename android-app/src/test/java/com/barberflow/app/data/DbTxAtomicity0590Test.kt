package com.barberflow.app.data

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.database.sqlite.SQLiteException
import android.provider.Settings
import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.barbearia.hasDuplicateProfessionalName
import com.barberflow.app.barbearia.hasDuplicateServiceName
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.messaging.ConversationStatusCounts
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.conversationStatusCounts
import com.barberflow.app.messaging.readRobotStatus
import com.barberflow.app.safeDatabaseFlow
import com.barberflow.licensing.DeviceCode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Regressões de atomicidade e queries `suspend` em Room (0.5.90-db-tx). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DbTxAtomicity0590Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val keys = TestKeys(temporary.newFolder("vault"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
        }
        shadowOf(context.packageManager).installPackage(info)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        context.getSystemService(NotificationManager::class.java)?.cancelAll()
        ActivationRuntime.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        db.close()
    }

    private suspend fun seedCancelGroup(conversationId: String) {
        val dao = db.dao()
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = conversationId,
                clientId = "c-1",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1_000L,
                bookingKey = "bk-1",
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "ob-notice",
                conversationId = conversationId,
                body = "Já avisei a equipe.",
                deduplicationKey = HumanWaiting.handoffKey(conversationId, 1_000L, "ev-1"),
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "ob-confirm-ok",
                conversationId = conversationId,
                body = "Horário 1 confirmado.",
                deduplicationKey = "confirm:ev-ok",
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "ob-confirm-fail",
                conversationId = conversationId,
                body = "Horário 2 confirmado.",
                deduplicationKey = "confirm:ev-fail",
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
    }

    @Test
    fun `outbox cancel group rolls back earlier CANCELLED rows when a partner finishOutbox fails`() = runBlocking {
        val conversationId = "conv-cancel-tx"
        seedCancelGroup(conversationId)
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.execSQL(
            "CREATE TRIGGER fail_cancel_partner BEFORE UPDATE ON outbox " +
                "WHEN NEW.id = 'ob-confirm-fail' AND NEW.state = 'CANCELLED' " +
                "BEGIN SELECT RAISE(ABORT, 'simulated cancel failure'); END",
        )
        val pauseCalls = AtomicInteger(0)
        val adapter = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { pauseCalls.incrementAndGet() >= 2 },
            now = { 2_000L },
        )
        try {
            dispatcher.dispatch("ob-notice", listOf("ob-confirm-ok", "ob-confirm-fail"))
            fail("Esperava SQLiteException quando finishOutbox do parceiro falha")
        } catch (_: SQLiteException) {
            // esperado: a falha deve reverter toda a transação de cancelamento
        } finally {
            sqlDb.execSQL("DROP TRIGGER fail_cancel_partner")
        }

        val dao = db.dao()
        assertEquals(2, pauseCalls.get())
        assertTrue("nenhuma mensagem deve sair quando o cancelamento é acionado", adapter.sent.isEmpty())
        for (rowId in listOf("ob-notice", "ob-confirm-ok", "ob-confirm-fail")) {
            val row = requireNotNull(dao.outboxMessage(rowId))
            assertEquals("$rowId deve permanecer UNCERTAIN após rollback", "UNCERTAIN", row.state)
            assertEquals("$rowId mantém a tentativa do claim", 1, row.attempts)
        }
    }

    @Test
    fun `outbox cancel group marks notice and all partners CANCELLED when no failure occurs`() = runBlocking {
        val conversationId = "conv-cancel-ok"
        seedCancelGroup(conversationId)
        val pauseCalls = AtomicInteger(0)
        val adapter = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { pauseCalls.incrementAndGet() >= 2 },
            now = { 2_000L },
        )

        val result = dispatcher.dispatch("ob-notice", listOf("ob-confirm-ok", "ob-confirm-fail"))

        assertNull(result)
        assertEquals(2, pauseCalls.get())
        assertTrue(adapter.sent.isEmpty())
        val dao = db.dao()
        for (rowId in listOf("ob-notice", "ob-confirm-ok", "ob-confirm-fail")) {
            val row = requireNotNull(dao.outboxMessage(rowId))
            assertEquals("$rowId deve ser cancelado em conjunto", "CANCELLED", row.state)
            assertEquals(1, row.attempts)
        }
    }

    @Test
    fun `readRobotStatus and suspend DAO queries match Flow ordering and conversation counts`() = runBlocking {
        val dao = db.dao()
        val nowMs = 1_800_000_000_000L
        val bindingsSeed = listOf(
            MessagingBindingEntity("conv-z", "Zoe", "c-shared", paused = false, lastSeenAt = 200L),
            MessagingBindingEntity("conv-a", "Ana", "c-shared", paused = false, lastSeenAt = 200L),
            MessagingBindingEntity("conv-paused", "Bia", "c-paused", paused = true, lastSeenAt = 300L),
            MessagingBindingEntity("conv-human", "Clara", "c-human", paused = false, lastSeenAt = 150L),
            MessagingBindingEntity("conv-loop", "Duda", "c-loop", paused = false, lastSeenAt = 150L, invalidStreak = 3),
            MessagingBindingEntity("conv-blocked", "Eva", "c-shared", paused = true, lastSeenAt = 400L, blocked = true),
            MessagingBindingEntity("conv-unlinked", "Fabi", null, paused = false, lastSeenAt = 100L),
        )
        val sessionsSeed = listOf(
            ConversationSessionEntity("conv-human", "c-human", "HUMAN", null, null, null, null, false, 500L, "k1"),
            ConversationSessionEntity("conv-b", "c-b", "SERVICE", null, null, null, null, false, 500L, "k2"),
            ConversationSessionEntity("conv-a", "c-shared", "DATE", null, null, null, null, false, 100L, "k3"),
        )
        for (binding in bindingsSeed) dao.saveMessagingBinding(binding)
        for (session in sessionsSeed) dao.saveConversation(session)

        val flowBindings = dao.messagingBindings().first()
        val suspendBindings = dao.allMessagingBindings()
        assertEquals(flowBindings, suspendBindings)
        assertEquals(
            listOf("conv-blocked", "conv-paused", "conv-a", "conv-z", "conv-human", "conv-loop", "conv-unlinked"),
            suspendBindings.map { it.conversationId },
        )

        val flowSessions = dao.conversations().first()
        val suspendSessions = dao.allConversations()
        assertEquals(flowSessions, suspendSessions)
        assertEquals(listOf("conv-b", "conv-human", "conv-a"), suspendSessions.map { it.conversationId })

        val expectedCounts = conversationStatusCounts(flowBindings, flowSessions, nowMs)
        assertEquals(ConversationStatusCounts(needsYou = 5, blocked = 1), expectedCounts)

        val status = readRobotStatus(context, db, sdkInt = 34, now = nowMs)
        assertTrue(status.isActive)
        assertTrue(status.contagemConferida)
        assertEquals(expectedCounts.needsYou, status.pausedConversations)
        assertEquals(expectedCounts.blocked, status.blockedConversations)
    }

    @Test
    fun `allProfessionals and allServices inside withTransaction match Flow order and duplicate filters`() = runBlocking {
        val dao = db.dao()
        assertTrue(dao.allProfessionals().isEmpty())
        assertTrue(dao.allServices().isEmpty())
        assertFalse(hasDuplicateProfessionalName("Ana", dao.allProfessionals()))
        assertFalse(hasDuplicateServiceName("Corte", dao.allServices()))

        dao.saveProfessional(ProfessionalEntity("p-b", "Ana", active = true))
        dao.saveProfessional(ProfessionalEntity("p-a", "Ana", active = false))
        dao.saveProfessional(ProfessionalEntity("p-erica", "Érica", active = true))

        dao.saveService(ServiceEntity("s-2", "Corte", 30, 5_000L, active = true))
        dao.saveService(ServiceEntity("s-1", "Corte", 45, 6_000L, active = false))
        dao.saveService(ServiceEntity("s-color", "Coloração", 90, 12_000L, active = true))

        val flowPros = dao.professionals().first()
        val flowServices = dao.services().first()

        val (txPros, txServices) = db.withTransaction {
            dao.allProfessionals() to dao.allServices()
        }

        assertEquals(flowPros, txPros)
        assertEquals(listOf("p-a", "p-b", "p-erica"), txPros.map { it.id })
        assertTrue(hasDuplicateProfessionalName("erica", txPros))
        assertFalse(hasDuplicateProfessionalName("Érica", txPros, excludingId = "p-erica"))
        // Inativo p-a continua visível para a checagem de duplicidade ao editar p-b.
        assertTrue(hasDuplicateProfessionalName("Ana", txPros, excludingId = "p-b"))

        assertEquals(flowServices, txServices)
        assertEquals(listOf("s-color", "s-1", "s-2"), txServices.map { it.id })
        assertTrue(hasDuplicateServiceName("coloracao", txServices))
        assertFalse(hasDuplicateServiceName("Coloração", txServices, excludingId = "s-color"))
        // Inativo s-1 continua visível para a checagem de duplicidade ao editar s-2.
        assertTrue(hasDuplicateServiceName("Corte", txServices, excludingId = "s-2"))
    }

    @Test
    fun `safeDatabaseFlow logs exception simpleName without PII and rethrows CancellationException`() = runBlocking {
        ShadowLog.clear()
        val failed = AtomicBoolean(false)

        safeDatabaseFlow<List<String>>(
            create = { flow { throw IllegalStateException("secret-client-pii") } },
            onFailure = { failed.set(true) },
        ).collect {}

        assertTrue(failed.get())
        val warnings = ShadowLog.getLogsForTag("OperationalApp")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue(
            "esperava Log.w em OperationalApp; logs=$warnings",
            warnings.contains("safeDatabaseFlow falhou: IllegalStateException"),
        )
        assertTrue("log não pode vazar PII", warnings.none { it.contains("secret-client-pii") })

        ShadowLog.clear()
        val failedOnCancel = AtomicBoolean(false)
        var cancelledRethrown = false
        try {
            safeDatabaseFlow<List<String>>(
                create = { flow { throw CancellationException("cancel-db-read") } },
                onFailure = { failedOnCancel.set(true) },
            ).collect {}
        } catch (_: CancellationException) {
            cancelledRethrown = true
        }
        assertTrue("safeDatabaseFlow deve relançar CancellationException", cancelledRethrown)
        assertFalse("onFailure não deve rodar em CancellationException", failedOnCancel.get())
        assertTrue(
            "CancellationException não deve gerar Log.w",
            ShadowLog.getLogsForTag("OperationalApp").none { it.type == Log.WARN },
        )
    }
}
