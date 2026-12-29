package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.os.PowerManager
import android.os.Process
import android.service.notification.StatusBarNotification
import com.barberflow.app.data.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ListenerReconnectTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before fun useSynchronousListenerBackground() {
        WhatsAppNotificationService.background = { it.run() }
    }

    @After fun restoreListenerBackground() {
        WhatsAppNotificationService.background = originalListenerBackground
        AppDatabase.resetForTest()
    }

    private fun operationalNotification(
        id: Int,
        body: String,
        postTime: Long,
        shortcut: String = "chat-$id",
        pkg: String = "com.whatsapp.w4b",
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente $id").setKey("peer-$id").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, postTime, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        return StatusBarNotification(pkg, pkg, id, null, 0, 0, 0, value, Process.myUserHandle(), postTime)
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected reprocesses active whatsapp business notification without onNotificationPosted`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val sbn = operationalNotification(id = 1, body = "oi durante queda", postTime = 1_000L, shortcut = "chat-reconnect-1")
            val expectedBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            service.activeNotificationsProvider = { arrayOf(sbn) }

            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(1)
            val connectedWhenHandled = AtomicBoolean(false)
            service.operationalAttemptHandler = { work ->
                connectedWhenHandled.set(settings.listenerConnected)
                handled += work
                latch.countDown()
                null
            }

            service.onListenerConnected()

            assertTrue("onListenerConnected deve marcar o ouvinte como conectado", settings.listenerConnected)
            assertTrue("operationalAttemptHandler deve ser chamado para a notificação ativa", latch.await(5, TimeUnit.SECONDS))
            assertTrue("Ouvinte já deve estar marcado conectado ao processar a notificação ativa", connectedWhenHandled.get())
            assertEquals(1, handled.size)
            assertEquals(sbn.key, handled.single().notificationKey)
            assertEquals(expectedBatch, handled.single().batch)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected processes active notifications in ascending postTime order`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val newer = operationalNotification(id = 2, body = "chegou depois", postTime = 200L, shortcut = "chat-200")
            val older = operationalNotification(id = 1, body = "chegou primeiro", postTime = 100L, shortcut = "chat-100")
            val olderBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, older.notification))
            val newerBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, newer.notification))
            service.activeNotificationsProvider = { arrayOf(newer, older) }

            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(2)
            service.operationalAttemptHandler = { work ->
                handled += work
                latch.countDown()
                null
            }

            service.onListenerConnected()

            assertTrue("As duas notificações ativas devem ser processadas", latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(older.key, newer.key), handled.map { it.notificationKey })
            assertEquals(listOf(olderBatch.identityHash, newerBatch.identityHash), handled.map { it.batch.identityHash })
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected tolerates RuntimeException from activeNotificationsProvider and keeps listener connected`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val providerCalled = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                providerCalled.set(true)
                throw SecurityException("ouvinte ainda não vinculado")
            }
            val attempts = AtomicInteger(0)
            service.operationalAttemptHandler = {
                attempts.incrementAndGet()
                null
            }

            service.onListenerConnected()

            assertTrue("activeNotificationsProvider deve ser consultado na reconexão", providerCalled.get())
            assertTrue("listenerConnected deve ficar true mesmo com RuntimeException", settings.listenerConnected)
            assertFalse("Falha transitória em activeNotifications não deve pausar o robô", settings.paused)
            assertEquals(0, attempts.get())
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected ignores active notifications from other packages`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val previousDiagnostic = "Resposta encaminhada à ação Android; entrega não confirmada."
            settings.diagnostic(previousDiagnostic)

            // Fresh timestamps: an "old message" silence from the real processor would race the diagnostic check below.
            val fresh = System.currentTimeMillis() - 1_000L
            val otherWhatsApp = operationalNotification(
                id = 1,
                body = "mensagem do whatsapp pessoal",
                postTime = fresh - 100L,
                shortcut = "other-whatsapp",
                pkg = "com.whatsapp",
            )
            val otherUnsafe = StatusBarNotification(
                "com.example.other",
                "com.example.other",
                2,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setStyle(
                        Notification.MessagingStyle(Person.Builder().setName("Loja").build())
                            .addMessage(
                                Notification.MessagingStyle.Message(
                                    "oi",
                                    fresh - 50L,
                                    Person.Builder().setName("Anônimo").build(),
                                ),
                            ),
                    )
                    .build(),
                Process.myUserHandle(),
                fresh - 50L,
            )
            val sentinel = operationalNotification(
                id = 3,
                body = "oi salão",
                postTime = fresh,
                shortcut = "chat-w4b-sentinel",
                pkg = "com.whatsapp.w4b",
            )
            service.activeNotificationsProvider = { arrayOf(otherWhatsApp, otherUnsafe, sentinel) }

            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                handled += work
                latch.countDown()
                null
            }

            service.onListenerConnected()

            assertTrue("Notificação sentinela do com.whatsapp.w4b deve ser processada", latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(sentinel.key), handled.map { it.notificationKey })
            assertEquals(previousDiagnostic, settings.lastDiagnostic)
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected rereads the tray shortly after a failed first read`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            assertEquals(listOf(1_000L, 3_000L, 10_000L, 30_000L, 120_000L), service.reconnectSweepRetryDelaysMs)
            service.reconnectSweepRetryDelaysMs = listOf(40L, 80L)
            service.profileSerialProvider = { 7L }
            service.rebindRequester = { }
            val sbn = operationalNotification(id = 10, body = "oi após falha transitória", postTime = 1_000L, shortcut = "chat-retry-1")
            val reads = AtomicInteger(0)
            // 1ª leitura falha (exceção), 2ª vem nula, 3ª funciona: as duas formas de falha caem na releitura.
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    1 -> throw SecurityException("ouvinte ainda não vinculado")
                    2 -> null
                    else -> arrayOf(sbn)
                }
            }
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val latch = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                handled += work
                latch.countDown()
                null
            }

            service.onListenerConnected()

            assertTrue("a releitura recupera o que estava na bandeja", latch.await(5, TimeUnit.SECONDS))
            assertEquals(sbn.key, handled.first().notificationKey)
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerDisconnected cancels pending reconnect sweep retry`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.reconnectSweepRetryDelaysMs = listOf(40L, 300L)
            service.listenerAccessReader = { true }
            service.rebindRequester = { }
            val reads = AtomicInteger(0)
            val firstRetryHappened = CountDownLatch(1)
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    1 -> null
                    2 -> {
                        firstRetryHappened.countDown()
                        emptyArray()
                    }
                    else -> null
                }
            }

            // Controle: sem desconectar, a releitura realmente dispara.
            service.onListenerConnected()
            assertTrue("releitura deve disparar quando continua conectado", firstRetryHappened.await(5, TimeUnit.SECONDS))
            assertEquals(2, reads.get())

            // Agora desconecta logo após a falha inicial: a nova releitura pendente precisa ser cancelada.
            service.reconnectSweepRetryDelaysMs = listOf(150L, 300L)
            service.onListenerConnected()
            assertEquals(3, reads.get())

            service.onListenerDisconnected()
            Thread.sleep(350)

            assertEquals("releitura pendente deve ser cancelada ao desconectar", 3, reads.get())
            assertFalse(settings.listenerConnected)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected refusing KeepAlive start marks keepAliveStartRefused for watchdog retry`() {
        val originalEnabled = KeepAlive.enabled
        val originalStarter = KeepAlive.starter
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val state = RobotWatchState(context)
        state.keepAliveStartRefused = false
        state.clearKeepAliveFailure()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, _ -> throw IllegalStateException("início em segundo plano recusado") }

            service.onListenerConnected()

            assertTrue(
                "recusa ao pedir KeepAlive na reconexão do ouvinte precisa ligar keepAliveStartRefused",
                state.keepAliveStartRefused,
            )
            assertTrue(state.keepAliveFailure!!.contains("IllegalStateException"))
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.starter = originalStarter
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            state.keepAliveStartRefused = false
            state.clearKeepAliveFailure()
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected records diagnostic when all sweep retries fail`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.reconnectSweepRetryDelaysMs = listOf(40L, 80L, 120L)
            service.profileSerialProvider = { 7L }
            val reads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    1, 3 -> throw SecurityException("bandeja indisponível")
                    else -> null
                }
            }

            service.onListenerConnected()

            val deadline = System.currentTimeMillis() + 5_000L
            while (settings.lastDiagnostic != TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC) {
                check(System.currentTimeMillis() < deadline) {
                    "esgotamento das releituras deveria registrar diagnóstico para o dono (atual: ${settings.lastDiagnostic}, leituras: ${reads.get()})"
                }
                Thread.sleep(20)
            }
            assertEquals("leitura inicial e todas as releituras devem ser tentadas", 4, reads.get())
            assertEquals(TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertTrue("ouvinte segue conectado", settings.listenerConnected)
            assertFalse("falha de leitura da bandeja não deve pausar o robô", settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerDisconnected during sweep wait stops further reads and does not record tray unreadable diagnostic`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.reconnectSweepRetryDelaysMs = listOf(40L, 400L)
            service.listenerAccessReader = { true }
            service.rebindRequester = { }
            val reads = AtomicInteger(0)
            val firstRetryStarted = CountDownLatch(1)
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() == 2) firstRetryStarted.countDown()
                null
            }

            service.onListenerConnected()
            assertTrue(
                "primeira releitura da bandeja deve acontecer antes da desconexão",
                firstRetryStarted.await(5, TimeUnit.SECONDS),
            )

            // Desconecta durante a espera da última releitura (180 ms): se ela rodasse, esgotaria e gravaria o diagnóstico.
            service.onListenerDisconnected()
            assertEquals("desconexão deve ocorrer após a leitura inicial e a 1ª releitura", 2, reads.get())
            Thread.sleep(600)

            assertEquals("nenhuma leitura deve acontecer depois de desconectar durante a espera", 2, reads.get())
            assertEquals(LISTENER_DISCONNECTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(
                "registro de não foi possível ler não pode aparecer após desconexão",
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC,
            )
            assertFalse(settings.listenerConnected)
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `message arriving while the late sweep reads the tray is not replaced by the older snapshot`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.reconnectSweepRetryDelaysMs = listOf(40L)
            service.profileSerialProvider = { 7L }
            service.rebindRequester = { }
            val old = operationalNotification(id = 1, body = "oi", postTime = 1_000L, shortcut = "chat-ordem-1")
            val new = operationalNotification(id = 1, body = "quero marcar", postTime = 3_000L, shortcut = "chat-ordem-1")
            // Outra conversa, depois da velha no mesmo retrato: quando ela é tratada, a velha já passou pela fila.
            val other = operationalNotification(id = 2, body = "bom dia", postTime = 2_000L, shortcut = "chat-ordem-2")
            val handled = CopyOnWriteArrayList<String>()
            val otherHandled = CountDownLatch(1)
            val newHandled = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                val body = work.batch.events.last().body
                handled += body
                if (body == "bom dia") otherHandled.countDown()
                if (body == "quero marcar") newHandled.countDown()
                null
            }
            val reads = AtomicInteger(0)
            val posting = CountDownLatch(1)
            val poster = Thread {
                posting.countDown()
                service.onNotificationPosted(new)
            }
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() == 1) {
                    null
                } else {
                    // A mensagem nova chega com o retrato velho já lido. Sem a ordem garantida, ela entra na fila aqui.
                    poster.start()
                    posting.await(5, TimeUnit.SECONDS)
                    poster.join(500)
                    arrayOf(old, other)
                }
            }

            service.onListenerConnected()

            assertTrue("a releitura tratou o retrato inteiro", otherHandled.await(5, TimeUnit.SECONDS))
            assertTrue("a mensagem nova foi tratada", newHandled.await(5, TimeUnit.SECONDS))
            poster.join(5_000)
            assertTrue(
                "o retrato velho não pode entrar depois da mensagem nova; ordem: $handled",
                handled.lastIndexOf("oi") < handled.lastIndexOf("quero marcar"),
            )
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerConnected holds a wake lock while waiting to reread an unreadable tray and releases it afterwards`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.reconnectSweepRetryDelaysMs = listOf(500L)
            service.profileSerialProvider = { 7L }
            service.rebindRequester = { }
            val reads = AtomicInteger(0)
            val rereadHappened = CountDownLatch(1)
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    1 -> null
                    else -> {
                        rereadHappened.countDown()
                        emptyArray()
                    }
                }
            }
            val attempts = AtomicInteger(0)
            service.operationalAttemptHandler = {
                attempts.incrementAndGet()
                null
            }

            assertNull("nenhum wake lock deve existir antes da releitura", ShadowPowerManager.getLatestWakeLock())
            service.onListenerConnected()

            var sweepLock: PowerManager.WakeLock? = null
            var readsWhileHeld = 0
            val acquireDeadline = System.currentTimeMillis() + 5_000L
            while (sweepLock == null) {
                val readsNow = reads.get()
                val latest = ShadowPowerManager.getLatestWakeLock()
                if (latest != null && latest.isHeld) {
                    sweepLock = latest
                    readsWhileHeld = readsNow
                    break
                }
                if (rereadHappened.count == 0L) break
                check(System.currentTimeMillis() < acquireDeadline) {
                    "espera da releitura da bandeja não segurou wake lock (leituras: ${reads.get()})"
                }
                Thread.sleep(10)
            }
            assertNotNull(
                "espera curta da releitura da bandeja deve segurar um wake lock (leituras: ${reads.get()})",
                sweepLock,
            )
            assertEquals("wake lock deve estar segurado antes da releitura acontecer", 1, readsWhileHeld)
            val lock = requireNotNull(sweepLock)

            assertTrue("a releitura da bandeja deve acontecer após a espera", rereadHappened.await(5, TimeUnit.SECONDS))

            val releaseDeadline = System.currentTimeMillis() + 5_000L
            while (lock.isHeld) {
                check(System.currentTimeMillis() < releaseDeadline) {
                    "wake lock da releitura da bandeja não foi solto após a leitura"
                }
                Thread.sleep(10)
            }
            assertFalse("wake lock da releitura deve estar solto depois da leitura", lock.isHeld)
            assertEquals("nenhuma notificação deve ter entrado na fila operacional", 0, attempts.get())
            assertEquals("deve ter ocorrido a leitura inicial e uma releitura", 2, reads.get())
            assertTrue("ouvinte deve continuar conectado", settings.listenerConnected)
            assertFalse("releitura bem-sucedida não deve pausar o robô", settings.paused)
        } finally {
            controller.destroy()
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
