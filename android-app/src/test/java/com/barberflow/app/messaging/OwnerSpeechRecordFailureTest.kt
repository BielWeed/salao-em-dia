package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * Quando gravar a fala da dona de uma notificacao que a bandeja nao confirma FALHA (recordOwnerSpeechOfStaleWork):
 * com o ouvinte caido o erro e so um aviso no log (antes nada era gravado nesse caso e o robo nao pode parar por isso);
 * com o ouvinte conectado o erro sobe e o robo se protege (pausa de seguranca), como em qualquer outra falha do banco.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class OwnerSpeechRecordFailureTest {
    private val context get() = RuntimeEnvironment.getApplication()

    /** Banco em memoria cuja tabela de vinculos sumiu: ler/gravar a pausa da conversa dispara SQLiteException. */
    private fun brokenDatabase(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase.execSQL("DROP TABLE messaging_bindings")
        }

    /** Notificacao viva com uma fala do cliente e uma fala da dona ("Voce"), as duas recentes. */
    private fun ownerSpokeSbn(at: Long): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer-h").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message("Quero 15h", at - 2_000L, peer))
            .addMessage(Notification.MessagingStyle.Message("Pode vir", at, self))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-record-failure")
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
            Thread.sleep(10)
        }
    }

    @Test(timeout = 30_000)
    fun `listener down and the owner speech cannot be written - the error only goes to the log and the robot keeps running`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        ShadowLog.clear()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val database = brokenDatabase()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { database }
            service.profileSerialProvider = { 7L }
            val sbn = ownerSpokeSbn(System.currentTimeMillis() - 1_000L)
            service.activeNotificationsProvider = { arrayOf(sbn) }

            service.onNotificationPosted(sbn)
            waitUntil("o aviso de falha ao gravar a fala da dona no log") {
                ShadowLog.getLogsForTag("BarberFlow").any { it.msg.orEmpty().contains("Fala do dono não gravada com o ouvinte caído") }
            }
            Thread.sleep(300)
            assertFalse("a falha com o ouvinte caido nao e fatal", service.operationalDispatcherFatalHandled)
            assertFalse("o robo nao pausa por isso", settings.paused)
        } finally {
            controller.destroy()
            database.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `listener connected and the owner speech cannot be written - the error is not swallowed and the robot protects itself`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        ShadowLog.clear()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val database = brokenDatabase()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { database }
            service.profileSerialProvider = { 7L }
            // A notificacao ja nao esta na bandeja (dona abriu o WhatsApp): o worker so grava a fala dela, e a gravacao falha.
            service.activeNotificationsProvider = { emptyArray() }
            service.rebindRequester = { }
            service.listenerAccessReader = { true }
            service.onListenerConnected()
            assertTrue(settings.listenerConnected)

            service.onNotificationPosted(ownerSpokeSbn(System.currentTimeMillis() - 1_000L))
            waitUntil("o erro de gravacao subir ate a pausa de seguranca") { service.operationalDispatcherFatalHandled }
            assertTrue("a falha com o ouvinte conectado pausa o robo", settings.paused)
            assertFalse(
                "e nao e o aviso brando do ouvinte caido",
                ShadowLog.getLogsForTag("BarberFlow").any { it.msg.orEmpty().contains("Fala do dono não gravada com o ouvinte caído") },
            )
        } finally {
            controller.destroy()
            database.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    @Ignore("caca H: defeito extra 2 reproduzido, aguardando correcao")
    @Test(timeout = 30_000)
    fun `caca H extra2 - the listener drops while the write fails on the connected path - the error still rises`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        ShadowLog.clear()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val database = brokenDatabase()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            // O banco so e pedido DENTRO da gravacao da fala da dona: ali o ouvinte cai (corrida) e a gravacao falha.
            service.databaseProvider = {
                settings.setListenerConnected(false)
                database
            }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.rebindRequester = { }
            service.listenerAccessReader = { true }
            service.onListenerConnected()
            assertTrue(settings.listenerConnected)

            service.onNotificationPosted(ownerSpokeSbn(System.currentTimeMillis() - 1_000L))
            waitUntil("a gravacao falhar e o aviso brando ir ao log") {
                ShadowLog.getLogsForTag("BarberFlow").any { it.msg.orEmpty().contains("Fala do dono não gravada com o ouvinte caído") } ||
                    service.operationalDispatcherFatalHandled
            }
            assertTrue("o erro aconteceu com o ouvinte conectado quando a gravacao comecou: tem que subir", service.operationalDispatcherFatalHandled)
        } finally {
            controller.destroy()
            database.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    @Ignore("caca H: defeito extra 2 reproduzido, aguardando correcao")
    @Test(timeout = 30_000)
    fun `caca H extra2 - the listener comes back while the write fails on the down path - the error stays a log line`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        ShadowLog.clear()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val database = brokenDatabase()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = {
                settings.setListenerConnected(true)
                database
            }
            service.profileSerialProvider = { 7L }
            val sbn = ownerSpokeSbn(System.currentTimeMillis() - 1_000L)
            service.activeNotificationsProvider = { arrayOf(sbn) }

            service.onNotificationPosted(sbn)
            Thread.sleep(1_500)
            assertFalse("a tentativa comecou com o ouvinte caido: a falha e so um aviso no log", service.operationalDispatcherFatalHandled)
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            database.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }
}
