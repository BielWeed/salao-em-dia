package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.os.Process
import android.service.notification.StatusBarNotification
import com.barberflow.app.data.DataMaintenanceLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Condicoes reais de aparelho no servico de notificacoes (r6): reconexao rapida com destruicao da instancia
 * anterior (J4) e limpeza do estado em memoria do dispatcher ao restaurar/apagar dados (I1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RealPhoneServiceR6Test {
    private val context get() = RuntimeEnvironment.getApplication()

    // ---------- J4: reconexao rapida entre duas instancias do servico ----------

    @Test(timeout = 30_000)
    fun `J4 - instance A connects, instance B connects, A is destroyed keeps listenerConnected true`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyedA = false
        var destroyedB = false
        try {
            val serviceA = controllerA.get().apply { activeNotificationsProvider = { emptyArray() } }
            val serviceB = controllerB.get().apply { activeNotificationsProvider = { emptyArray() } }

            serviceA.onListenerConnected()
            assertTrue(settings.listenerConnected)

            serviceB.onListenerConnected()
            assertTrue(settings.listenerConnected)

            destroyedA = true
            controllerA.destroy()
            assertTrue(
                "onDestroy da instancia anterior nao pode derrubar listenerConnected da instancia atual",
                settings.listenerConnected,
            )

            destroyedB = true
            controllerB.destroy()
            assertFalse(
                "onDestroy da instancia atual deve marcar listenerConnected como false",
                settings.listenerConnected,
            )
        } finally {
            if (!destroyedA) controllerA.destroy()
            if (!destroyedB) controllerB.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `J4 - stale onListenerDisconnected on old instance does not clear listenerConnected or request rebind`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyedA = false
        var destroyedB = false
        try {
            val serviceA = controllerA.get().apply { activeNotificationsProvider = { emptyArray() } }
            val serviceB = controllerB.get().apply { activeNotificationsProvider = { emptyArray() } }
            var rebinds = 0
            serviceA.rebindRequester = { rebinds++ }
            serviceA.listenerAccessReader = { true }

            serviceA.onListenerConnected()
            serviceB.onListenerConnected()
            settings.diagnostic("Conectado")

            serviceA.onListenerDisconnected()

            assertTrue(settings.listenerConnected)
            assertEquals(0, rebinds)
            assertEquals("Conectado", settings.lastDiagnostic)
        } finally {
            if (!destroyedA) {
                destroyedA = true
                controllerA.destroy()
            }
            if (!destroyedB) {
                destroyedB = true
                controllerB.destroy()
            }
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---------- I1: limpeza da memoria do dispatcher ao restaurar/apagar dados ----------

    @Test(timeout = 30_000)
    fun `I1 - dispatcher resetState forgets own events in memory and clears waiting receipts and retries`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val chatA = "wa:" + "1".repeat(64)
        val chatB = "wa:" + "2".repeat(64)
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val retryScheduled = CompletableDeferred<Unit>()
        val retried = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                taken.send(work)
                if (work.batch.identityHash == chatB && work.attempt == 0) {
                    retryScheduled.complete(Unit)
                    RetryDirective(fakeClock.get() + 400L)
                } else {
                    if (work.batch.identityHash == chatB && work.attempt > 0) retried.set(true)
                    null
                }
            },
        )
        try {
            val m1 = OperationalEvent("i1-m1", "oi", fakeClock.get(), own = false)
            val echo = OperationalEvent("i1-echo", "Olá! Como posso ajudar?", fakeClock.get() + 5, own = true)
            dispatcher.enqueue(
                OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(m1, echo)),
                "k-a1",
            )
            withTimeout(10_000) { taken.receive() }

            dispatcher.enqueue(
                OperationalBatch(
                    chatB,
                    OperationalIdentitySource.SHORTCUT,
                    "Outro",
                    listOf(OperationalEvent("i1-b1", "oi", fakeClock.get(), own = false)),
                ),
                "k-b1",
            )
            withTimeout(10_000) { taken.receive() }
            withTimeout(10_000) { retryScheduled.await() }
            delay(50)
            assertTrue(dispatcher.trackedReceipts > 0)

            dispatcher.resetState()

            assertEquals(0, dispatcher.pendingConversations)
            assertEquals(0, dispatcher.trackedReceipts)

            delay(500)
            assertFalse("retry pendente de antes do reset nao pode voltar para a fila", retried.get())

            fakeClock.addAndGet(60_000L)
            val m2 = OperationalEvent("i1-m2", "quero agendar", fakeClock.get(), own = false)
            assertTrue(
                dispatcher.enqueue(
                    OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(m2)),
                    "k-a2",
                ),
            )
            val nextWork = withTimeout(10_000) { taken.receive() }
            assertEquals(chatA, nextWork.batch.identityHash)
            assertEquals(listOf(m2), nextWork.batch.events)
            assertTrue(
                "novo lote apos reset nao pode carregar evento proprio antigo: ${nextWork.carriedOwnEvents}",
                nextWork.carriedOwnEvents.isEmpty(),
            )
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `I1 - DataMaintenanceLock withMaintenance resets live service dispatcher ownMemory`() = runBlocking {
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
            service.activeNotificationsProvider = { emptyArray() }
            val handled = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
            service.operationalAttemptHandler = { work ->
                handled.send(work)
                null
            }
            service.onListenerConnected()

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Cliente").setKey("peer-1").build()
            val sbnWithOwn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-restore-1")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 2_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("Resposta do robô", now - 1_000L, self)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            service.onNotificationPosted(sbnWithOwn)
            val first = withTimeout(10_000) { handled.receive() }
            assertTrue(first.batch.events.any { it.own })
            delay(50)

            DataMaintenanceLock.withMaintenance { }

            val sbnAfterRestore = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-restore-1")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("quero cortar", now, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now,
            )
            service.onNotificationPosted(sbnAfterRestore)
            val second = withTimeout(10_000) { handled.receive() }
            assertEquals(first.batch.identityHash, second.batch.identityHash)
            assertTrue(
                "manutencao de dados deve limpar ownMemory do servico vivo: ${second.carriedOwnEvents}",
                second.carriedOwnEvents.isEmpty(),
            )
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
