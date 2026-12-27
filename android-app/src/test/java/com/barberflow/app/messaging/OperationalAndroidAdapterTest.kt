package com.barberflow.app.messaging

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Intent
import android.os.BadParcelableException
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class OperationalAndroidAdapterTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val self get() = Person.Builder().setName("Loja").setKey("self").build()
    private val peer get() = Person.Builder().setName("Cliente").setKey("peer").build()
    private fun notification(
        messages: List<Notification.MessagingStyle.Message>,
        at: Long = messages.lastOrNull()?.timestamp ?: 1000,
    ): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val style = Notification.MessagingStyle(self).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        val notification = Notification.Builder(context, "test").setShortcutId("chat").setStyle(style).addAction(action).build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, notification, Process.myUserHandle(), at)
    }
    private fun notification(body: String = "oi", at: Long = 1000): StatusBarNotification =
        notification(listOf(Notification.MessagingStyle.Message(body, at, peer)), at)
    @Test fun `current matching snapshot dispatches only through its reply action`() = runBlocking {
        val current = notification()
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 2000 })
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, "Resposta local"))
        assertSame(context.applicationContext, org.robolectric.shadow.api.Shadow.extract<OperationalPendingIntentShadow>(current.notification.actions[0].actionIntent).suppliedContext)
        assertEquals("Resposta local", RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply"))
    }
    @Test fun `updated removed stale and revoked snapshots never trigger a reply`() = runBlocking {
        val old = notification()
        val batch = OperationalNotificationParser.parse(old.packageName, 7, old.notification)!!
        val updated = notification("nova mensagem", 1500)
        for (value in listOf(updated, null)) {
            val adapter = OperationalAndroidAdapter(context, batch, old.key, { value }, { 7 }, { true }, { effect -> effect() }, { 2000 })
            assertTrue(adapter.send(batch.identityHash, "Resposta") is SendResult.Unavailable)
        }
        assertTrue(OperationalAndroidAdapter(context, batch, old.key, { old }, { 7 }, { true }, { effect -> effect() }, { 400000 }).send(batch.identityHash, "Resposta") is SendResult.Unavailable)
        var gates = 0
        assertTrue(OperationalAndroidAdapter(context, batch, old.key, { old }, { 7 }, { ++gates == 1 }, { effect -> effect() }, { 2000 }).send(batch.identityHash, "Resposta") is SendResult.Unavailable)
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())
    }
    @Test fun `batch ending with own echo sends when latest customer event is within age limit`() = runBlocking {
        val current = notification(listOf(
            Notification.MessagingStyle.Message("oi", 1000, peer),
            Notification.MessagingStyle.Message("quero cortar", 1500, peer),
            Notification.MessagingStyle.Message("eco do robô", 1500, self),
        ))
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        assertEquals(listOf(false, false, true), batch.events.map { it.own })
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 2000 })
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, "Resposta local"))
        assertEquals("Resposta local", RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply"))
    }
    @Test fun `batch with expired customer event and recent own event is still refused`() = runBlocking {
        val current = notification(listOf(
            Notification.MessagingStyle.Message("oi", 1000, peer),
            Notification.MessagingStyle.Message("eco do robô", 350000, self),
        ))
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 351000 })
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), adapter.send(batch.identityHash, "Resposta"))
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())
    }
    @Test fun `own only batch is unavailable and never triggers a reply`() = runBlocking {
        val current = notification(listOf(Notification.MessagingStyle.Message("resposta própria", 1000, self)))
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        assertTrue(batch.events.all { it.own })
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 2000 })
        assertEquals(SendResult.Unavailable("Evento indisponível"), adapter.send(batch.identityHash, "Resposta"))
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())
    }
    @Test fun `runtime exceptions before deliver return unavailable without invoking deliver`() = runBlocking {
        val current = notification()
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        var deliverCalled = false

        val securityAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = current.key,
            currentNotification = { throw SecurityException("listener desvinculado") },
            profileSerial = { 7 },
            authorized = { true },
            deliver = { effect -> deliverCalled = true; effect() },
            now = { 2000 },
        )
        assertEquals(SendResult.Unavailable("Notificação indisponível"), securityAdapter.send(batch.identityHash, "Resposta"))

        val serialAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = current.key,
            currentNotification = { current },
            profileSerial = { throw RuntimeException("user manager indisponível") },
            authorized = { true },
            deliver = { effect -> deliverCalled = true; effect() },
            now = { 2000 },
        )
        assertEquals(SendResult.Unavailable("Falha ao ler a notificação"), serialAdapter.send(batch.identityHash, "Resposta"))

        val brokenNotification = object : Notification() {
            init {
                extras = current.notification.extras
            }

            override fun getShortcutId(): String = throw BadParcelableException("extras malformados")
        }
        val brokenSbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            1,
            null,
            0,
            0,
            0,
            brokenNotification,
            Process.myUserHandle(),
            1000,
        )
        assertEquals(current.key, brokenSbn.key)
        val parseAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = current.key,
            currentNotification = { brokenSbn },
            profileSerial = { 7 },
            authorized = { true },
            deliver = { effect -> deliverCalled = true; effect() },
            now = { 2000 },
        )
        assertEquals(SendResult.Unavailable("Falha ao ler a notificação"), parseAdapter.send(batch.identityHash, "Resposta"))
        assertFalse("deliver não pode ser chamado quando a leitura da notificação falha antes", deliverCalled)
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())
    }
    @Test fun `deliver exception and cancellation exception are not swallowed as unavailable`() = runBlocking {
        val current = notification()
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!

        val deliverFailureAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = current.key,
            currentNotification = { current },
            profileSerial = { 7 },
            authorized = { true },
            deliver = { throw IllegalStateException("falha durante envio") },
            now = { 2000 },
        )
        val deliverFailure = runCatching { deliverFailureAdapter.send(batch.identityHash, "Resposta") }.exceptionOrNull()
        assertTrue("Exceção dentro de deliver deve propagar para preservar UNCERTAIN", deliverFailure is IllegalStateException)

        val cancelledAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = current.key,
            currentNotification = { throw CancellationException("cancelado") },
            profileSerial = { 7 },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { 2000 },
        )
        val cancellation = runCatching { cancelledAdapter.send(batch.identityHash, "Resposta") }.exceptionOrNull()
        assertTrue("CancellationException não pode ser convertida em Unavailable", cancellation is CancellationException)
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())
    }
    @Test fun `final send guard truncates bodies over 4000 chars with ellipsis without splitting surrogate pairs`() = runBlocking {
        val current = notification()
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 2000 })

        // Limite exato (4000): passa sem cortar.
        val exact = "x".repeat(MAX_OUTBOUND_BODY_LENGTH)
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, exact))
        assertEquals(exact, RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply"))

        // Acima de 4000: corta para 4000 terminando em "…".
        val oversized = "y".repeat(5000)
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, oversized))
        val delivered = RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply")!!.toString()
        assertEquals(MAX_OUTBOUND_BODY_LENGTH, delivered.length)
        assertTrue(delivered.endsWith("…"))
        assertEquals("y".repeat(3999) + "…", delivered)

        // Par substituto (emoji 😀 = \uD83D\uDE00) atravessando o corte em 3998..3999: nunca parte o par ao meio.
        val splitBoundary = "a".repeat(3998) + "😀" + "z"
        assertEquals(4001, splitBoundary.length)
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, splitBoundary))
        val safeEmoji = RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply")!!.toString()
        assertEquals(3999, safeEmoji.length)
        assertEquals("a".repeat(3998) + "…", safeEmoji)
        assertFalse("não pode deixar high surrogate órfão", safeEmoji.any { it.isSurrogate() })

        // Par substituto terminando em 3997..3998 (antes do corte): é mantido inteiro + "…".
        val intactBoundary = "a".repeat(3997) + "😀" + "zz"
        assertEquals(4001, intactBoundary.length)
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, intactBoundary))
        val intactEmoji = RemoteInput.getResultsFromIntent(shadowOf(context).broadcastIntents.last()).getCharSequence("reply")!!.toString()
        assertEquals(4000, intactEmoji.length)
        assertEquals("a".repeat(3997) + "😀…", intactEmoji)
    }
    @Test fun `caca A4 - reply action cancelled between capture and send is a recoverable race, never a terminal failure`() = runBlocking {
        val current = notification()
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        // O WhatsApp cancela a PendingIntent entre o instante em que o adaptador a leu e o envio.
        val adapter = OperationalAndroidAdapter(
            context, batch, current.key, { current }, { 7 }, { true },
            { effect -> current.notification.actions[0].actionIntent.cancel(); effect() },
            { 2000 },
        )
        val result = adapter.send(batch.identityHash, "Resposta")
        assertTrue("PendingIntent cancelada: nada foi entregue, pode tentar de novo: $result", result is SendResult.Unavailable)
        assertTrue("e corrida de notificacao, nao falha do aparelho: $result", MessagingSettings.isRaceUnavailable(result))
        assertTrue(shadowOf(context).broadcastIntents.isEmpty())

        // Tres corridas seguidas nao pausam o robo (so falha de verdade conta).
        val settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(true) }
        try {
            repeat(3) { settings.recordOperationalResult(result) }
            assertFalse(settings.paused)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
