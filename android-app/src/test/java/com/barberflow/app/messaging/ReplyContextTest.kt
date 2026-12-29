package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPendingIntent

/** Models the non-null Context required to resolve a fill-in Intent on the physical device. */
@Implements(PendingIntent::class)
class ReplyContextShadow : ShadowPendingIntent() {
    var suppliedContext: Context? = null
    var attempts = 0
    var failure: RuntimeException? = null

    /** Robolectric 4.14 does not shadow this Binder-backed PendingIntent method. */
    @Implementation fun getCreatorUserHandle(): UserHandle = Process.myUserHandle()

    @Implementation
    public override fun send(context: Context?, code: Int, intent: Intent?) {
        attempts++
        suppliedContext = context
        checkNotNull(context) { "Context required for fill-in Intent" }
        failure?.let { throw it }
        super.send(context, code, intent)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ReplyContextShadow::class])
class ReplyContextTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val pending get() = PendingIntent.getBroadcast(context, 41, Intent("local.context.reply"), PendingIntent.FLAG_UPDATE_CURRENT)

    @After fun tearDown() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }
    private fun notification(pending: PendingIntent): Notification {
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        return Notification.Builder(context, "test")
            .addAction(
                Notification.Action.Builder(null, "Responder", pending)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .addRemoteInput(RemoteInput.Builder("answer").build())
                    .build(),
            ).build()
    }

    @Test fun `reply provides context and preserves RemoteInput payload`() = runBlocking {
        val pending = pending
        val platform = Shadow.extract<ReplyContextShadow>(pending)
        val adapter = AndroidMessagingAdapter(context) { notification(pending) }
        assertEquals(SendResult.Sent, adapter.send("chat", "Resposta local"))
        assertSame(context.applicationContext, platform.suppliedContext)
        assertEquals("Resposta local", RemoteInput.getResultsFromIntent(shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.last()).getCharSequence("answer"))
        assertEquals(1, platform.attempts)
    }

    @Test fun `runtime send failure is redacted terminal and replay is not dispatched`() = runBlocking {
        val pending = pending
        val platform = Shadow.extract<ReplyContextShadow>(pending)
        platform.failure = IllegalArgumentException("private payload must not escape")
        val adapter = AndroidMessagingAdapter(context) { notification(pending) }
        val result = adapter.send("chat", "Resposta local")
        assertTrue(result is SendResult.Failed)
        assertFalse(result.toString().contains("private payload"))
        platform.attempts = 0
        val settings = MessagingSettings(context).apply { clearLocalData(); testRepliesEnabled = true; paused = false }
        val event = IncomingMessage("event", "chat", "Cliente", "teste salão em dia", 1000)
        TestReplyProcessor(settings, adapter) { 2000 }.process(event)
        assertEquals(1, context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).getInt("failures", 0))
        TestReplyProcessor(MessagingSettings(context), adapter) { 2000 }.process(event)
        assertEquals(1, platform.attempts)
        assertFalse(settings.lastDiagnostic.contains("private payload"))
    }

    @Test fun `cancellation is propagated without classifying it as a send failure`() = runBlocking {
        val pending = pending
        val cancellation = kotlinx.coroutines.CancellationException("cancelled")
        Shadow.extract<ReplyContextShadow>(pending).failure = cancellation
        try {
            AndroidMessagingAdapter(context) { notification(pending) }.send("chat", "Resposta local")
            fail("Cancellation must propagate")
        } catch (actual: kotlinx.coroutines.CancellationException) {
            assertSame(cancellation, actual)
        }
    }
}
