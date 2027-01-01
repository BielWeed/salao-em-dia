package com.barberflow.app.messaging

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Cenario comum dos testes de borda do pedido de barbeiro (18/12/2026): robo ligado, uma conversa ligada a um cliente, e o
 * envio passando pela MESMA porta de producao (`ConversationBindings.deliverIfCurrent`), nao por um adaptador solto.
 * O relogio e `t`: cada teste o move.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
abstract class BarberWaitingTestBase {
    protected val context: Context = ApplicationProvider.getApplicationContext()
    private val app: android.app.Application get() = context as android.app.Application
    protected val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    protected lateinit var db: AppDatabase
    protected lateinit var bindings: ConversationBindings
    protected lateinit var settings: MessagingSettings
    protected val chat = "wa:" + "a".repeat(64)
    protected val clock: Long = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    protected var t = clock
    protected val fake = FakeMessagingAdapter()
    protected var expected: ConversationBinding? = null
    private val dbName get() = "${javaClass.simpleName}.db"

    protected val confirmation =
        "Certo! Já avisei a equipe do salão. Vamos te responder por aqui em breve. Se quiser voltar ao atendimento automático, é só mandar o número 0."
    protected val reminder = "A equipe do salão já foi avisada e vai te responder em breve. Para voltar ao atendimento automático, mande 0."

    protected val gated = object : MessagingAdapter {
        override suspend fun send(conversationId: String, body: String): SendResult = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = conversationId,
            now = { t },
            extraPermitted = { true },
            effect = {
                fake.sent += conversationId to body
                SendResult.Sent
            },
        )
    }

    protected fun event(id: String, body: String, time: Long = t, own: Boolean = false) = OperationalEvent(id, body, time, own)
    protected fun batch(vararg events: OperationalEvent, chatId: String = chat) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Contato", events.toList())

    protected fun proc(
        adapter: MessagingAdapter = gated,
        pacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
    ) = OperationalMessageProcessor(
        db, adapter, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = pacing, snapshotCurrent = snapshotCurrent,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
    )

    protected fun sent(): List<String> = fake.sent.map { it.second }
    protected fun posted(chatId: String = chat) = shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)

    /** Avanca o relogio e entrega UMA mensagem do cliente. */
    protected suspend fun clientSays(id: String, body: String, atMinutes: Long, chatId: String = chat) {
        t = clock + atMinutes * 60_000L
        proc().process(batch(event(id, body, t), chatId = chatId))
    }

    /** Para o teste que precisa acompanhar o banco (ex.: um `setQueryCallback`). */
    protected open fun prepare(builder: RoomDatabase.Builder<AppDatabase>) = Unit

    @Before fun setupBase() = runBlocking {
        context.deleteDatabase(dbName)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        settings = MessagingSettings(context, now = { t }).apply { operationalEnabled = true; paused = false; setListenerConnected(true) }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).also(::prepare).build()
        bindings = ConversationBindings(db, onLeftWaiting = { BarberRequestAlerts(context).ownerReturned(it) })
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Contato", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
    }

    @After fun teardownBase() {
        settings.setListenerConnected(false)
        db.close()
        context.deleteDatabase(dbName)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
    }
}
