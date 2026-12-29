package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.room.Room
import com.barberflow.app.data.AppDatabase
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Garante que uma [RuntimeException] inesperada nos callbacks enviados ao `listenerWorker`
 * compartilhado (`onListenerConnected`, `onListenerDisconnected`, `onNotificationPosted`)
 * não escape nem derrube a thread serial, registre apenas `simpleName` sem PII no `Log.w`,
 * não capture [Error], e permita que o callback seguinte execute normalmente.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WnsListenerWorkerTryCatch05113Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val diaryPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        ShadowLog.clear()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        WhatsAppNotificationService.activeInstance = null
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        WhatsAppNotificationService.activeInstance = null
        MessagingSettings(context).setListenerConnected(false)
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        db.close()
        ShadowLog.clear()
    }

    private fun operationalNotification(
        id: Int,
        body: String,
        postTime: Long,
        shortcut: String = "chat-wns-$id",
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente $id").setKey("peer-$id").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, postTime, peer))
        val notification = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            postTime,
        )
    }

    private fun assertWarnWithSimpleNameAndNoPii(
        stage: String,
        expectedSimpleName: String,
        vararg forbiddenTokens: String,
    ) {
        val logs = ShadowLog.getLogsForTag("BarberFlow")
        val warn = logs.singleOrNull { it.type == Log.WARN && it.msg.orEmpty().contains("$stage:") }
        assertTrue(
            "Esperava um único Log.w para '$stage:' com '$expectedSimpleName', mas veio: ${logs.map { "${it.type}:${it.msg}" }}",
            warn != null && warn.msg.orEmpty().contains(expectedSimpleName),
        )
        for (token in forbiddenTokens) {
            assertTrue(
                "Log.w de '$stage' não pode vazar '$token'",
                logs.none { it.msg.orEmpty().contains(token) },
            )
        }
    }

    private fun setServiceBaseContext(service: WhatsAppNotificationService, newBase: Context) {
        val field = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        field.set(service, newBase)
    }

    private fun getServiceBaseContext(service: WhatsAppNotificationService): Context {
        val field = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        return field.get(service) as Context
    }

    @Test(timeout = 30_000)
    fun `onNotificationPosted isolates RuntimeException without leaking PII and next callback runs`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }

            val baseNow = System.currentTimeMillis()
            val throwOnPosted = AtomicBoolean(true)
            service.clock = {
                if (throwOnPosted.get()) {
                    throw RuntimeException("segredo-11999999999")
                }
                baseNow
            }

            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                handled += work
                latch.countDown()
                null
            }

            val failingSbn = operationalNotification(
                id = 1,
                body = "texto-confidencial-maria",
                postTime = baseNow - 1_000L,
                shortcut = "chat-wns-fail-1",
            )
            val nextSbn = operationalNotification(
                id = 2,
                body = "mensagem-seguinte",
                postTime = baseNow - 500L,
                shortcut = "chat-wns-next-2",
            )

            service.onNotificationPosted(failingSbn)

            assertWarnWithSimpleNameAndNoPii(
                stage = "onNotificationPosted",
                expectedSimpleName = "RuntimeException",
                "segredo",
                "11999999999",
                "texto-confidencial-maria",
                "Cliente 1",
            )
            assertEquals("Callback que lançou não deve ter enfileirado trabalho", 0, handled.size)

            throwOnPosted.set(false)
            service.onNotificationPosted(nextSbn)

            assertTrue("Callback seguinte deve executar normalmente", latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(nextSbn.key), handled.map { it.notificationKey })
        } finally {
            throwOnPosted.set(false)
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerDisconnected isolates RuntimeException without leaking PII and next callback runs`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var originalBase: Context? = null
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.listenerAccessReader = { true }
            val rebindCalls = AtomicInteger(0)
            service.rebindRequester = { rebindCalls.incrementAndGet() }

            // Conecta antes para inicializar `settings` e registrar `service` como instância ativa.
            service.onListenerConnected()
            ShadowLog.clear()

            val base = getServiceBaseContext(service)
            originalBase = base
            val throwOnDiaryPrefs = AtomicBoolean(true)
            val throwingAppContext = object : ContextWrapper(base.applicationContext) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                    if (name == "robot_diary" && throwOnDiaryPrefs.get()) {
                        throw RuntimeException("segredo-11999999999")
                    }
                    return super.getSharedPreferences(name, mode)
                }
            }
            val throwingBase = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = throwingAppContext
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                    if (name == "robot_diary" && throwOnDiaryPrefs.get()) {
                        throw RuntimeException("segredo-11999999999")
                    }
                    return super.getSharedPreferences(name, mode)
                }
            }
            setServiceBaseContext(service, throwingBase)

            service.onListenerDisconnected()

            assertWarnWithSimpleNameAndNoPii(
                stage = "onListenerDisconnected",
                expectedSimpleName = "RuntimeException",
                "segredo",
                "11999999999",
            )
            assertEquals("Callback que lançou não deve ter concluído o rebind", 0, rebindCalls.get())

            throwOnDiaryPrefs.set(false)
            service.onListenerDisconnected()

            assertEquals("Callback seguinte deve concluir o rebind normalmente", 1, rebindCalls.get())
            assertEquals(LISTENER_DISCONNECTED_DIAGNOSTIC, settings.lastDiagnostic)
        } finally {
            originalBase?.let { setServiceBaseContext(controller.get(), it) }
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected isolates RuntimeException without leaking PII and next callback runs`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { null }

            val throwOnElapsed = AtomicBoolean(true)
            service.elapsedClock = {
                if (throwOnElapsed.get()) {
                    throw RuntimeException("segredo-11999999999")
                }
                SystemClock.elapsedRealtime()
            }

            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                handled += work
                latch.countDown()
                null
            }

            val activeSbn = operationalNotification(
                id = 3,
                body = "mensagem-apos-reconexao",
                postTime = System.currentTimeMillis() - 1_000L,
                shortcut = "chat-wns-reconnect-3",
            )

            service.onListenerConnected()

            assertWarnWithSimpleNameAndNoPii(
                stage = "onListenerConnected",
                expectedSimpleName = "RuntimeException",
                "segredo",
                "11999999999",
            )
            assertTrue("Ouvinte deve permanecer marcado conectado", settings.listenerConnected)
            assertEquals(0, handled.size)

            throwOnElapsed.set(false)
            service.activeNotificationsProvider = { arrayOf(activeSbn) }
            service.onListenerConnected()

            assertTrue("Callback seguinte deve processar a notificação ativa", latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(activeSbn.key), handled.map { it.notificationKey })
        } finally {
            throwOnElapsed.set(false)
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onNotificationPosted does not swallow Error`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }

            val fatal = AssertionError("erro-fatal-fora-de-runtime")
            service.clock = { throw fatal }

            val sbn = operationalNotification(
                id = 4,
                body = "dispara-error",
                postTime = System.currentTimeMillis() - 1_000L,
                shortcut = "chat-wns-error-4",
            )

            try {
                service.onNotificationPosted(sbn)
                fail("AssertionError não deve ser capturado pelo catch(RuntimeException)")
            } catch (actual: AssertionError) {
                assertSame(fatal, actual)
            }
        } finally {
            controller.get().clock = System::currentTimeMillis
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
