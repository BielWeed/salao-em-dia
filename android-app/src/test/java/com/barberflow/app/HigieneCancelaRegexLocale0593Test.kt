package com.barberflow.app

import android.app.Notification
import android.app.Person
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.conversation.sanitizeInlineTemplateValue
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.LocalConversationSettings
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.IncomingMessage
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.TestReplyProcessor
import com.barberflow.app.messaging.WhatsAppNotificationService
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.time.LocalTime
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Higiene0593TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BarberTheme {
                content()
            }
        }
    }

    companion object {
        @Volatile
        var content: @Composable () -> Unit = {}
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-port-xhdpi")
class HigieneCancelaRegexLocale0593Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private var activityController: ActivityController<Higiene0593TestActivity>? = null

    @Before
    fun setUp() {
        Higiene0593TestActivity.content = {}
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        destroyActivity()
        Higiene0593TestActivity.content = {}
        db.close()
    }

    private fun destroyActivity() {
        activityController?.let { runCatching { it.pause().stop().destroy() } }
        activityController = null
    }

    private fun launch(content: @Composable () -> Unit): Higiene0593TestActivity {
        Higiene0593TestActivity.content = content
        val started = Robolectric.buildActivity(Higiene0593TestActivity::class.java).setup()
        activityController = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = activityController?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun allTexts(activity: ComponentActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun awaitText(activity: ComponentActivity, expected: String): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it == expected } && tries++ < 60) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("esperava '$expected' na tela; textos: $texts", texts.any { it == expected })
        return texts
    }

    private fun testNotification(body: String): StatusBarNotification {
        val now = System.currentTimeMillis()
        val self = Person.Builder().setName("Loja fictícia").setKey("self").build()
        val peer = Person.Builder().setName("Contato privado").setKey("peer-0593").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, now, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(style)
            .build()
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            1,
            null,
            0,
            0,
            0,
            value,
            Process.myUserHandle(),
            now,
        )
    }

    @Test(timeout = 30_000)
    fun `saveServicePreset normaliza stylePresetId com Locale ROOT em tr-TR`() = runBlocking {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val settings = LocalConversationSettings(db)

            settings.saveServicePreset(
                menusOnly = true,
                stylePresetId = "  descontraido  ",
                styleEmojis = true,
                styleFormal = false,
                styleConcise = false,
            )
            val savedDescontraido = requireNotNull(db.dao().conversationPreferences())
            assertTrue(savedDescontraido.menusOnly)
            assertEquals("DESCONTRAIDO", savedDescontraido.stylePresetId)
            assertEquals("Descontraído", ConversationStyles.label(savedDescontraido.stylePresetId))

            settings.saveServicePreset(
                menusOnly = false,
                stylePresetId = "personalizado",
                styleEmojis = false,
                styleFormal = true,
                styleConcise = true,
            )
            val savedPersonalizado = requireNotNull(db.dao().conversationPreferences())
            assertFalse(savedPersonalizado.menusOnly)
            assertEquals("PERSONALIZADO", savedPersonalizado.stylePresetId)
            assertFalse(savedPersonalizado.stylePresetId.contains('\u0130'))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test(timeout = 30_000)
    fun `AgendaTimePickerDialog exibe horario padrao com digitos ASCII em ar-EG`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val activity = launch {
                AgendaTimePickerDialog(
                    initialTime = LocalTime.of(9, 5),
                    onDismiss = {},
                    onSelect = {},
                )
            }
            val texts = awaitText(activity, "Vai ficar 09:05")
            assertTrue(texts.any { it == "Selecionar" })
            assertTrue(texts.any { it == "Cancelar" })
            assertTrue(
                "rótulo padrão não pode usar dígitos indo-arábicos; textos: $texts",
                texts.none { it.contains("٠٩:٠٥") },
            )
        } finally {
            destroyActivity()
            Locale.setDefault(previous)
        }
    }

    @Test(timeout = 30_000)
    fun `ConversationBindings observe valida formato wa de 64 hex com regex extraido`() = runBlocking {
        val bindings = ConversationBindings(db)
        val validId = "wa:" + "a".repeat(64)
        bindings.observe(validId, "Ana", 1_000L)
        assertEquals("Ana", requireNotNull(bindings.get(validId)).displayLabel)

        val invalidIds = listOf(
            "",
            "wa:" + "a".repeat(63),
            "wa:" + "a".repeat(65),
            "wa:" + "A".repeat(64),
            "wa:" + "g".repeat(64),
            "a".repeat(64),
        )
        for (invalid in invalidIds) {
            try {
                bindings.observe(invalid, "Inválido", 1_000L)
                fail("esperava IllegalArgumentException para id='$invalid'")
            } catch (_: IllegalArgumentException) {
                if (invalid.isNotEmpty()) {
                    assertNull(bindings.get(invalid))
                }
            }
        }

        try {
            bindings.observe(validId, "Ana", -1L)
            fail("esperava IllegalArgumentException para now negativo")
        } catch (_: IllegalArgumentException) {
            assertEquals(1_000L, requireNotNull(bindings.get(validId)).lastSeenAt)
        }
    }

    @Test(timeout = 30_000)
    fun `sanitizeInlineTemplateValue preserva semantica de espaco e NBSP com regex extraido`() {
        assertEquals("Ana Silva", sanitizeInlineTemplateValue("  *Ana*\r\n\t  Silva  "))
        assertEquals("Ana\u00A0\u00A0Silva", sanitizeInlineTemplateValue("Ana\u00A0\u00A0Silva"))
        assertEquals("Fallback", sanitizeInlineTemplateValue("\u00A0", "Fallback"))
        assertEquals("Meu Serviço", sanitizeInlineTemplateValue(" * \r\n\t ", " * Meu \r\n Serviço * "))
        assertEquals("", sanitizeInlineTemplateValue("", ""))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 30_000)
    fun `cancelamento do scope durante TestReplyProcessor process nao loga erro falso nem desliga listener`() {
        val originalBackground = WhatsAppNotificationService.background
        WhatsAppNotificationService.background = { it.run() }
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        val releaseMutex = CountDownLatch(1)
        val blocker = try {
            settings.setListenerConnected(false)
            settings.clearLocalData()
            settings.operationalEnabled = false
            settings.testRepliesEnabled = true
            settings.paused = false
            settings.setListenerConnected(true)
            ShadowLog.clear()

            val enteredMutex = CountDownLatch(1)
            val blockerError = AtomicReference<Throwable?>(null)
            val blockingAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    enteredMutex.countDown()
                    check(releaseMutex.await(10, TimeUnit.SECONDS)) { "latch não liberado" }
                    return SendResult.Sent
                }
            }
            val worker = Thread {
                try {
                    runBlocking {
                        TestReplyProcessor(settings, blockingAdapter) { 2_000L }.process(
                            IncomingMessage(
                                eventKey = "blocker-evt-0593",
                                conversationId = "blocker-chat-0593",
                                sender = "Cliente",
                                body = "teste salão em dia",
                                timestamp = 2_000L,
                            ),
                        )
                    }
                } catch (error: Throwable) {
                    blockerError.set(error)
                }
            }
            val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            try {
                val service = controller.get()
                WhatsAppNotificationService.activeInstance = service

                worker.start()
                assertTrue(
                    "blocker não entrou no Mutex (erro=${blockerError.get()})",
                    enteredMutex.await(5, TimeUnit.SECONDS),
                )

                service.onNotificationPosted(testNotification("teste salão em dia"))

                val observationDeadline = System.currentTimeMillis() + 5_000L
                while (true) {
                    val obs = prefs.getString("notification_observation", null)
                    if (obs != null && obs.contains("Leitura segura: aceita") && obs.contains("Comando reconhecido: sim")) {
                        break
                    }
                    check(System.currentTimeMillis() < observationDeadline) {
                        "observação esperada não gravada (atual: $obs)"
                    }
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }

                // TestReplyProcessor.processing é Mutex privado sem contador de waiters e não adicionamos costura em produção:
                // aguarda o canal ser drenado e dá folga curta para a corrotina suspender em processing.withLock.
                val eventsField = WhatsAppNotificationService::class.java.getDeclaredField("events").apply {
                    isAccessible = true
                }
                val events = eventsField.get(service) as Channel<*>
                val drainDeadline = System.currentTimeMillis() + 5_000L
                while (!events.isEmpty) {
                    check(System.currentTimeMillis() < drainDeadline) { "evento não foi consumido do canal" }
                    Thread.sleep(10)
                }
                Thread.sleep(150)

                val scopeField = WhatsAppNotificationService::class.java.getDeclaredField("scope").apply {
                    isAccessible = true
                }
                val serviceScope = scopeField.get(service) as CoroutineScope
                serviceScope.cancel()
                runBlocking {
                    withTimeout(5_000L) {
                        serviceScope.coroutineContext[Job]?.join()
                    }
                }

                assertTrue("cancelamento não deve desligar listenerConnected", settings.listenerConnected)
                assertSame("cancelamento não deve limpar activeInstance", service, WhatsAppNotificationService.activeInstance)
                val logs = ShadowLog.getLogsForTag("BarberFlow").map { it.msg.orEmpty() }
                assertTrue(
                    "cancelamento não deve logar erro falso de armazenamento; logs: $logs",
                    logs.none { it.contains("Armazenamento de segurança indisponível") },
                )
            } finally {
                releaseMutex.countDown()
                worker.join(5_000L)
                controller.destroy()
            }
            worker
        } finally {
            releaseMutex.countDown()
            WhatsAppNotificationService.activeInstance = null
            WhatsAppNotificationService.background = originalBackground
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
        assertFalse("thread do blocker ainda ativa após limpeza", blocker.isAlive)
    }
}
