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
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * "Trocar cliente" confirmado sem trocar ninguém não pode tirar da bandeja o aviso de quem ainda espera o barbeiro.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BarberRequestRelinkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()
    private val leftWaiting = mutableListOf<String>()
    private lateinit var bindings: ConversationBindings

    private fun posted(chatId: String = chat): Notification? = shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    private fun event(id: String, body: String) = OperationalEvent(id, body, clock, false)
    private fun batch(vararg events: OperationalEvent) = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Contato", events.toList())
    private fun processor() = OperationalMessageProcessor(
        db, fake, { true }, now = { clock },
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
    )

    @Before fun setup() = runBlocking {
        context.deleteDatabase("barber-request-relink-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-request-relink-test.db").build()
        bindings = ConversationBindings(db, onLeftWaiting = { leftWaiting += it })
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveClient(ClientEntity("client2", "Pedro Lima", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Contato", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
        leftWaiting.clear()
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase("barber-request-relink-test.db")
    }

    // ---------- "Trocar cliente" sem trocar ----------

    @Test fun `relinking to the client it already has keeps the notice and the waiting state`() = runBlocking {
        processor().process(batch(event("ask", "atendente")))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
        leftWaiting.clear()

        assertTrue("confirmar o mesmo cliente continua sendo sucesso", bindings.relink(chat, "client"))

        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue("nada mudou: ninguém deixou de esperar", leftWaiting.isEmpty())
        assertNotNull(posted())
    }

    @Test fun `relinking to another client still takes the notice away`() = runBlocking {
        processor().process(batch(event("ask", "atendente")))
        leftWaiting.clear()

        assertTrue(bindings.relink(chat, "client2"))

        assertEquals(listOf(chat), leftWaiting)
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `a rejected relink never reports that the conversation left the waiting state`() = runBlocking {
        processor().process(batch(event("ask", "atendente")))
        leftWaiting.clear()

        assertFalse(bindings.relink(chat, "does-not-exist"))

        assertTrue(leftWaiting.isEmpty())
    }
}
