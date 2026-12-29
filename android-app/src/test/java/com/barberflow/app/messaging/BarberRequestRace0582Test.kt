package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

/**
 * Testes da corrida entre `OwnerNoticeDelivery.deliverBarberRequest` e `ownerReturned()`/`cancel()`/`ReturnToRobotReceiver`
 * (lote 0.5.82-B, bug 6). Arquivo separado porque `BarberRequestAlertsTest` já tem 44 testes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BarberRequestRace0582Test {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "barber-request-race-0582-test.db").build()
    private fun posted(chatId: String = chat): Notification? = shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)

    @Before
    fun setup() = runBlocking {
        context.deleteDatabase("barber-request-race-0582-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        BarberRequestThrottle(context).clear()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        db = open()
        bindings = ConversationBindings(db, onLeftWaiting = { BarberRequestAlerts(context).ownerReturned(it) })
        ReturnToRobotReceiver.databaseProvider = { db }
        ReturnToRobotReceiver.background = { it.run() }
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Contato", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
    }

    @After
    fun teardown() {
        ReturnToRobotReceiver.resetForTest()
        BarberRequestThrottle(context).clear()
        manager.cancelAll()
        db.close()
        context.deleteDatabase("barber-request-race-0582-test.db")
    }

    @Test(timeout = 30_000)
    fun `raise skips notify and onPosted when stillValid returns false or notifier throws`() {
        var notified = false
        var onPostedCalls = 0
        val alertsFalse = BarberRequestAlerts(context) { _, _, _ -> notified = true }
        assertFalse(
            alertsFalse.raise(
                conversationId = chat,
                displayName = "João Silva",
                stillValid = { false },
                onPosted = { onPostedCalls++ },
            ),
        )
        assertFalse("não pode postar quando stillValid é false", notified)
        assertEquals("não pode chamar onPosted quando stillValid é false", 0, onPostedCalls)

        val alertsThrow = BarberRequestAlerts(context) { _, _, _ -> throw SecurityException("negado") }
        assertFalse(
            alertsThrow.raise(
                conversationId = chat,
                displayName = "João Silva",
                stillValid = { true },
                onPosted = { onPostedCalls++ },
            ),
        )
        assertEquals("não pode gastar throttle quando entrega lança", 0, onPostedCalls)
    }

    @Test(timeout = 30_000)
    fun `ownerReturned before raise invalidates generation so no phantom notification or throttle entry is recorded`() {
        val throttle = BarberRequestThrottle(context)
        val genBefore = BarberRequestAlerts.generationOf(chat)

        BarberRequestAlerts(context).ownerReturned(chat)
        assertNotEquals("ownerReturned deve incrementar a geração", genBefore, BarberRequestAlerts.generationOf(chat))

        val raised = BarberRequestAlerts(context).raise(
            conversationId = chat,
            displayName = "João Silva",
            stillValid = { BarberRequestAlerts.generationOf(chat) == genBefore },
            onPosted = { throttle.record(chat, clock) },
        )

        assertFalse("entrega com geração antiga deve abortar", raised)
        assertNull("sem notificação fantasma na bandeja", posted(chat))
        assertTrue("janela de 30 min não pode ser gasta por aviso abortado", throttle.allows(chat, clock))
    }

    @Test(timeout = 30_000)
    fun `ownerReturned waiting on lock cancels notification and clears throttle recorded by concurrent raise`() {
        val throttle = BarberRequestThrottle(context)
        val gen = BarberRequestAlerts.generationOf(chat)
        val insideRaise = CountDownLatch(1)
        val releaseRaise = CountDownLatch(1)
        val raised = AtomicBoolean(false)

        val raiseThread = Thread {
            val alerts = BarberRequestAlerts(context) { tag, id, notification ->
                manager.notify(tag, id, notification)
                insideRaise.countDown()
                check(releaseRaise.await(5, TimeUnit.SECONDS))
            }
            raised.set(
                alerts.raise(
                    conversationId = chat,
                    displayName = "João Silva",
                    stillValid = { BarberRequestAlerts.generationOf(chat) == gen },
                    onPosted = { throttle.record(chat, clock) },
                ),
            )
        }
        val returnThread = Thread {
            BarberRequestAlerts(context).ownerReturned(chat)
        }

        try {
            raiseThread.start()
            assertTrue(insideRaise.await(5, TimeUnit.SECONDS))
            returnThread.start()

            val deadline = System.currentTimeMillis() + 5_000L
            while (returnThread.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(5L)
            }
            assertEquals("ownerReturned deve aguardar BarberRequestAlerts.LOCK", Thread.State.BLOCKED, returnThread.state)
        } finally {
            releaseRaise.countDown()
            raiseThread.join(5_000L)
            returnThread.join(5_000L)
        }

        assertTrue("o raise que entrou primeiro concluiu antes do ownerReturned", raised.get())
        assertNull("ownerReturned cancelou a notificação recém-postada", posted(chat))
        assertTrue("ownerReturned limpou o throttle recém-gravado", throttle.allows(chat, clock))
    }

    @Test(timeout = 30_000)
    fun `ReturnToRobotReceiver, cancelAll and eviction cap invalidate stale generations while fresh generations still post`() = runBlocking {
        val processor = OperationalMessageProcessor(
            db,
            fake,
            { true },
            now = { clock },
            onOwnerNotice = { OwnerNoticeDelivery.deliver(context, db, it) },
        )
        processor.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Contato", listOf(OperationalEvent("ask", "atendente", clock, own = false))),
        )
        assertNotNull(posted(chat))

        // 1) ReturnToRobotReceiver devolve a conversa e sobe a geração sob LOCK.
        val genBeforeReturn = BarberRequestAlerts.generationOf(chat)
        ReturnToRobotReceiver().onReceive(context, ReturnToRobotReceiver.intentFor(context, chat))
        assertNull(posted(chat))
        assertNotEquals(genBeforeReturn, BarberRequestAlerts.generationOf(chat))

        // 2) OwnerNoticeDelivery.cancelAll invalida gerações em voo de todas as conversas.
        val genBeforeCancelAll = BarberRequestAlerts.generationOf(chat)
        OwnerNoticeDelivery.cancelAll(context)
        assertNotEquals(genBeforeCancelAll, BarberRequestAlerts.generationOf(chat))

        // 3) Despejo acima de MAX_TRACKED_CONVERSATIONS invalida geração antiga (fail-closed) e permite nova geração.
        val untouchedChat = "wa:" + "f".repeat(64)
        val genBeforeEvict = BarberRequestAlerts.generationOf(untouchedChat)
        for (i in 0..BarberRequestAlerts.MAX_TRACKED_CONVERSATIONS) {
            BarberRequestAlerts(context).cancel("wa:" + i.toString(16).padStart(64, '0'))
        }
        assertNotEquals(
            "despejo acima do teto deve falhar fechado para gerações anteriores",
            genBeforeEvict,
            BarberRequestAlerts.generationOf(untouchedChat),
        )
        val freshGen = BarberRequestAlerts.generationOf(untouchedChat)
        assertTrue(
            BarberRequestAlerts(context).raise(
                conversationId = untouchedChat,
                displayName = "Maria Souza",
                stillValid = { BarberRequestAlerts.generationOf(untouchedChat) == freshGen },
            ),
        )
        assertNotNull(posted(untouchedChat))
    }
}
