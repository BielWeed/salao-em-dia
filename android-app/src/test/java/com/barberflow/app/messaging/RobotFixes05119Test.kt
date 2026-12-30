package com.barberflow.app.messaging

import android.content.Context
import android.security.keystore.UserNotAuthenticatedException
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.devolverRoboDeManutencaoInterrompida
import com.barberflow.app.reconciliarLimpezaPendenteCopia
import com.barberflow.app.runAppBootSteps
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** Regressões da 0.5.119, achadas na revisão do que já estava no ar na 0.5.118. */
class RobotFixes05119Test : BarberWaitingTestBase() {
    private val minute = 60_000L
    private val safety get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

    @Before fun clearWatch() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchAfter() = clearWatch()

    private fun watch() = RobotWatchState(context, now = { t })

    private fun procBlind() = OperationalMessageProcessor(
        db = db,
        adapter = gated,
        enabled = { !settings.paused },
        now = { t },
        onDispatch = { expected = it },
        settings = settings,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    private suspend fun saveWaiting() {
        db.dao().saveConversation(
            ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "espera"),
        )
    }

    // ---------- Cliente esperando a equipe e a dona já respondeu há mais de 1 h ----------

    @Test(timeout = 30_000)
    fun `owner answer older than one hour ends the wait and the robot attends the new message`() = runBlocking {
        watch().apply { blindFrom = clock; blindUntil = clock + 70 * minute; lastAliveAt = clock + 70 * minute }
        t = clock + 70 * minute
        val before = requireNotNull(db.dao().messagingBinding(chat))
        db.dao().saveMessagingBinding(before.copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = clock))
        saveWaiting()
        val own = event("w-own", "Oi! Pode vir sim", time = clock + 5 * minute, own = true)
        val e1 = event("w-e1", "obrigada", time = clock + 15 * minute)
        val e2 = event("w-e2", "oi", time = clock + 69 * minute)

        assertEquals(
            SendResult.Sent,
            procBlind().process(batch(own, e1, e2), receivedAt = listOf(own, e1, e2).associate { it.eventKey to t }),
        )

        assertNotEquals("a espera acabou: a dona já respondeu", "HUMAN", db.dao().conversation(chat)?.step)
        val after = requireNotNull(db.dao().messagingBinding(chat))
        assertFalse(after.paused)
        assertEquals("client", after.clientId)
        assertEquals(e2.timestamp, after.lastProcessedAt)
        assertNull("o que a dona já respondeu não ganha resposta do robô", db.dao().outboxMessage("reply:w-e1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:w-e2")?.state)
        assertFalse("não promete resposta da equipe", sent().any { it == reminder || it == confirmation })
    }

    @Test(timeout = 30_000)
    fun `recent owner answer still pauses a waiting chat`() = runBlocking {
        t = clock + 10 * minute
        saveWaiting()
        val own = event("r-own", "Já te respondo", time = clock + 9 * minute, own = true)
        val client = event("r-cli", "ok", time = clock + 10 * minute)

        procBlind().process(batch(own, client))

        val after = requireNotNull(db.dao().messagingBinding(chat))
        assertTrue(after.paused)
        assertEquals(own.timestamp, after.pausedAt)
        assertTrue(sent().isEmpty())
    }

    // ---------- Cofre do aparelho ocupado ----------

    private class BusyBox : SecretBox {
        val busyCalls = AtomicInteger(0)
        override fun encrypt(plaintext: String): String =
            MessagingSettings.DISMISSED_ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(plaintext.toByteArray())

        override fun decrypt(ciphertext: String): String {
            if (busyCalls.get() > 0) {
                busyCalls.decrementAndGet()
                throw UserNotAuthenticatedException()
            }
            return String(Base64.getDecoder().decode(ciphertext.removePrefix(MessagingSettings.DISMISSED_ENCRYPTED_PREFIX)))
        }
    }

    private fun confirmationRow(id: String) = OutboxEntity(id, chat, "Confirmado", "confirm:$id", state = "CANCELLED", attempts = 0)

    @Test(timeout = 30_000)
    fun `warning survives a secret store that is busy for a moment`() = runBlocking {
        val box = BusyBox()
        val boxed = MessagingSettings(context, now = { t }, secretBox = box)
        recordUnsentConfirmationWarning(db, boxed, "client", listOf(confirmationRow("reply:a")))
        assertEquals(1, boxed.dismissedConfirmationWarnings.size)

        db.dao().saveClient(ClientEntity("c2", "Bia Souza", ""))
        box.busyCalls.set(2)
        t = clock + 1_000L
        recordUnsentConfirmationWarning(db, boxed, "c2", listOf(confirmationRow("reply:b")))

        assertTrue(boxed.isConfirmationWarningRecorded("reply:b"))
        assertEquals(2, boxed.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000)
    fun `secret store busy all the time keeps old warnings and still tells the owner`() = runBlocking {
        val box = BusyBox()
        val boxed = MessagingSettings(context, now = { t }, secretBox = box)
        recordUnsentConfirmationWarning(db, boxed, "client", listOf(confirmationRow("reply:a")))
        boxed.diagnostic("Nenhum evento")

        box.busyCalls.set(1_000)
        recordUnsentConfirmationWarning(db, boxed, "client", listOf(confirmationRow("reply:b")))

        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, boxed.lastDiagnostic)
        assertFalse(boxed.isConfirmationWarningRecorded("reply:b"))
        box.busyCalls.set(0)
        assertEquals(
            listOf(unsentConfirmationWarningMessage(null), unsentConfirmationWarningMessage("João Silva")),
            boxed.dismissedConfirmationWarnings.map { it.message },
        )
        assertEquals(2, boxed.clearDismissedConfirmationWarnings())
        assertTrue(boxed.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `Ja conferi removes the unnamed warning while the secret store is busy and keeps the named ones`() = runBlocking {
        val box = BusyBox()
        val boxed = MessagingSettings(context, now = { t }, secretBox = box)
        recordUnsentConfirmationWarning(db, boxed, "client", listOf(confirmationRow("reply:a")))
        box.busyCalls.set(1_000)
        recordUnsentConfirmationWarning(db, boxed, "client", listOf(confirmationRow("reply:b")))
        assertEquals(listOf(unsentConfirmationWarningMessage(null)), boxed.dismissedConfirmationWarnings.map { it.message })

        assertEquals(1, boxed.clearDismissedConfirmationWarnings())
        assertTrue(boxed.dismissedConfirmationWarnings.isEmpty())
        assertEquals(0, boxed.clearDismissedConfirmationWarnings())

        box.busyCalls.set(0)
        assertEquals(
            listOf(unsentConfirmationWarningMessage("João Silva")),
            boxed.dismissedConfirmationWarnings.map { it.message },
        )
    }

    // ---------- App fechado no meio de restaurar/apagar, antes de gravar ----------

    @Test(timeout = 30_000)
    fun `robot comes back when the app died in maintenance before changing the data`() = runBlocking {
        settings.pauseForMaintenance() // o "desfazer" morreu com o processo
        assertTrue(MessagingSettings(context).paused)

        runAppBootSteps(context, db)

        assertFalse(MessagingSettings(context).paused)
        assertFalse(settings.hasMaintenancePauseMarker)
    }

    @Test(timeout = 30_000)
    fun `robot paused by the owner before or during maintenance stays paused`() = runBlocking {
        settings.paused = true
        settings.pauseForMaintenance()
        assertFalse(devolverRoboDeManutencaoInterrompida(context, db))
        assertTrue(settings.paused)

        settings.paused = false
        settings.pauseForMaintenance()
        settings.paused = true
        assertFalse(devolverRoboDeManutencaoInterrompida(context, db))
        assertTrue(settings.paused)
    }

    @Test(timeout = 30_000)
    fun `robot stays paused when the data changed or the marker came from an older version`() = runBlocking {
        for (key in listOf(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.CHAVE_ROBO, "dano_recuperado:x-1")) {
            settings.paused = false
            settings.pauseForMaintenance()
            db.dao().insertEvent(InboundEventEntity(key, CopiaLimpezaPendente.SENTINELA_ERASE))
            assertFalse("com $key no banco", devolverRoboDeManutencaoInterrompida(context, db))
            assertTrue("com $key no banco", settings.paused)
            db.openHelper.writableDatabase.execSQL("DELETE FROM inbound_events WHERE eventKey = ?", arrayOf<Any>(key))
        }

        settings.paused = false
        settings.pauseForMaintenance()
        safety.edit().remove("op_maintenance_was_running").commit()
        assertFalse(devolverRoboDeManutencaoInterrompida(context, db))
        assertTrue(settings.paused)
    }

    // ---------- Limpeza só de arquivos guardados não esvazia a fila do robô ----------

    @Test(timeout = 30_000)
    fun `cleaning only leftover files keeps the robot memory while cleaning the robot resets it`() = runBlocking {
        val resets = AtomicInteger(0)
        val hook: () -> Unit = { resets.incrementAndGet() }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            db.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE))
            assertTrue(reconciliarLimpezaPendenteCopia(context, db) { t })
            assertEquals(0, resets.get())

            db.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))
            assertTrue(reconciliarLimpezaPendenteCopia(context, db) { t })
            assertTrue("a limpeza do robô precisa zerar a memória dele", resets.get() >= 1)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }
}
