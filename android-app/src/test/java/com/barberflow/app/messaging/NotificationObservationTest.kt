package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.os.BadParcelableException
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationObservationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("messaging_safety", 0)
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before fun useSynchronousListenerBackground() {
        WhatsAppNotificationService.background = { it.run() }
    }

    @After fun restoreListenerBackground() {
        WhatsAppNotificationService.background = originalListenerBackground
        // Fechar o banco enquanto a corrotina do serviço ainda o abre trava as duas threads para sempre (impasse do Room; o CI
        // estourou 25 min em 29/12/2026). Pedir o banco aqui espera a abertura em curso terminar antes de fechar.
        AppDatabase.openInstanceOrNull()?.let { runCatching { it.openHelper.writableDatabase } }
        AppDatabase.resetForTest()
    }

    /**
     * O serviço processa o evento numa corrotina de fundo que segura a trava ÚNICA do [TestReplyProcessor].
     * Destruir o serviço antes de ela gravar deixava a corrotina presa no commit, segurando a trava, e o
     * próximo teste da mesma JVM (ex.: ReplyContextTest) esperava para sempre: CI estourou 15 min em 16/12/2026.
     */
    private fun awaitBackgroundReply() {
        val deadline = System.currentTimeMillis() + 5_000
        while (preferences.getString("diagnostic", null) == null) {
            check(System.currentTimeMillis() < deadline) { "o processamento de fundo do serviço não terminou" }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun awaitObservation(predicate: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            val current = preferences.getString("notification_observation", null)
            if (current != null && predicate(current)) return current
            check(System.currentTimeMillis() < deadline) {
                "observação esperada não foi gravada em fundo (atual: $current)"
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
    @Test fun `own sender diagnostic agrees with parser normalization`() {
        val value = Notification.Builder(context, "test").setStyle(
            Notification.MessagingStyle("Loja").addMessage("teste salão em dia", 1000, " Loja ")
        ).build()
        val parsed = NotificationParser.parse("com.whatsapp.w4b", "key", value, 1000)
        assertNull(parsed)
        assertTrue(NotificationParser.observation(value, parsed).contains("próprio: sim"))
    }
    private fun notification(body: String, pkg: String = "com.whatsapp.w4b", summary: Boolean = false): StatusBarNotification {
        val value = Notification.Builder(context, "test").setStyle(
            Notification.MessagingStyle("Loja fictícia").addMessage(body, 1000, "Contato privado")
        ).build()
        if (summary) value.flags = value.flags or Notification.FLAG_GROUP_SUMMARY
        return StatusBarNotification(pkg, pkg, 1, null, 0, 0, 0, value, Process.myUserHandle(), 1000)
    }

    @Test fun `callback persists safe observation without content and ignores unrelated notifications`() {
        preferences.edit().clear().commit()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            controller.get().onNotificationPosted(notification("segredo privado"))
            val observed = awaitObservation { it.contains("Comando reconhecido: não") }
            assertFalse(observed.contains("segredo"))
            assertFalse(observed.contains("Contato"))
            assertTrue(preferences.getLong("notification_observed_at", 0) > 0)
            controller.get().onNotificationPosted(notification("teste salão em dia", pkg = "com.whatsapp"))
            controller.get().onNotificationPosted(notification("teste salão em dia", summary = true))
            assertEquals(observed, preferences.getString("notification_observation", ""))
            awaitBackgroundReply()
        } finally { controller.destroy() }
    }

    @Test fun `callback distinguishes recognized command from rejected metadata`() {
        preferences.edit().clear().commit()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            controller.get().onNotificationPosted(notification("teste salão em dia"))
            awaitObservation { it.contains("Comando reconhecido: sim") }
            awaitBackgroundReply()
            preferences.edit().remove("diagnostic").remove("notification_observation").commit()
            controller.get().onNotificationPosted(notification("teste salao em dia"))
            awaitObservation { it.contains("Comando reconhecido: sim") }
            awaitBackgroundReply()
            preferences.edit().remove("diagnostic").remove("notification_observation").commit()
            controller.get().onNotificationPosted(notification("teste barber flow"))
            awaitObservation { it.contains("Comando reconhecido: não") }
            awaitBackgroundReply()
            val empty = StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 2, null, 0, 0, 0, Notification(), Process.myUserHandle(), 1000)
            controller.get().onNotificationPosted(empty)
            awaitObservation { it.contains("Leitura segura: recusada") }
        } finally { controller.destroy() }
    }

    private fun operationalNotification(
        id: Int,
        body: String,
        at: Long,
        shortcut: String = "chat-$id",
        summary: Boolean = false,
        group: Boolean = false,
        user: UserHandle = Process.myUserHandle(),
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente $id").setKey("peer-$id").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(group)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        if (summary) value.flags = value.flags or Notification.FLAG_GROUP_SUMMARY
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0, value, user, at)
    }

    private fun hasInboundEvent(db: AppDatabase, eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    @Test(timeout = 30_000)
    fun `operational dispatcher recovers after fatal error once operator unpauses robot`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val attempts = AtomicInteger(0)
            val recovered = CountDownLatch(1)
            service.operationalAttemptHandler = {
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("falha transitória")
                }
                recovered.countDown()
                null
            }

            service.onNotificationPosted(operationalNotification(1, "oi", 1_000L, shortcut = "chat-fatal"))
            val deadline = System.currentTimeMillis() + 5_000L
            while (!(settings.paused && service.operationalDispatcherFatalHandled)) {
                check(System.currentTimeMillis() < deadline) { "falha fatal não pausou o serviço a tempo" }
                Thread.sleep(10)
            }
            assertEquals("Automação pausada após falha. Confira a conversa antes de retomar.", settings.lastDiagnostic)

            // Enquanto pausado, novas notificações não recriam a fila nem sobrescrevem o diagnóstico da falha.
            service.onNotificationPosted(operationalNotification(2, "ainda pausado", 2_000L, shortcut = "chat-fatal"))
            assertTrue(settings.paused)
            assertEquals(1, attempts.get())
            assertEquals("Automação pausada após falha. Confira a conversa antes de retomar.", settings.lastDiagnostic)

            // Operador religa o robô: próxima notificação recria o dispatcher e processa normalmente.
            settings.paused = false
            service.onNotificationPosted(operationalNotification(3, "voltei", 3_000L, shortcut = "chat-fatal"))
            assertTrue("Dispatcher deve se recuperar após religar o robô", recovered.await(5, TimeUnit.SECONDS))
            assertFalse("Religar o robô não pode pausar de novo na próxima mensagem", settings.paused)
            assertEquals(2, attempts.get())
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `operational service does not register new contacts while paused or unlicensed`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = true
            setListenerConnected(true)
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            val now = System.currentTimeMillis() - 1_000L
            val pausedSbn = operationalNotification(10, "oi pausado", now, shortcut = "paused-new-chat")
            val unlicensedSbn = operationalNotification(11, "oi sem licenca", now + 10L, shortcut = "unlicensed-new-chat")
            service.activeNotificationsProvider = { arrayOf(pausedSbn, unlicensedSbn) }

            val pausedBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, pausedSbn.notification))
            service.onNotificationPosted(pausedSbn)
            val pausedDeadline = System.currentTimeMillis() + 5_000L
            while (!hasInboundEvent(db, pausedBatch.events.single().eventKey)) {
                check(System.currentTimeMillis() < pausedDeadline) { "evento pausado não foi processado" }
                Thread.sleep(10)
            }
            assertNotNull(
                runBlocking {
                    DataMaintenanceLock.withProcessingIfIdle {
                        assertNull("Contato novo não pode ser registrado enquanto pausado", ConversationBindings(db).get(pausedBatch.identityHash))
                        assertEquals(0, db.dao().unknownBindingCount())
                    }
                },
            )

            // Sem licença ativa (mesmo despausado), contato novo também não pode ser registrado.
            settings.paused = false
            val unlicensedBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, unlicensedSbn.notification))
            service.onNotificationPosted(unlicensedSbn)
            val unlicensedDeadline = System.currentTimeMillis() + 5_000L
            while (!hasInboundEvent(db, unlicensedBatch.events.single().eventKey)) {
                check(System.currentTimeMillis() < unlicensedDeadline) { "evento sem licença não foi processado" }
                Thread.sleep(10)
            }
            assertNotNull(
                runBlocking {
                    DataMaintenanceLock.withProcessingIfIdle {
                        assertNull("Contato novo não pode ser registrado sem licença ativa", ConversationBindings(db).get(unlicensedBatch.identityHash))
                        assertEquals(0, db.dao().unknownBindingCount())
                    }
                },
            )
        } finally {
            controller.destroy()
            db.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `operational group and summary notifications preserve hourly limit diagnostic and never increment failures`() {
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

            settings.diagnostic("Resposta encaminhada à ação Android; entrega não confirmada.")
            service.onNotificationPosted(operationalNotification(20, "resumo", System.currentTimeMillis(), summary = true))
            assertEquals(
                "FLAG_GROUP_SUMMARY não deve sobrescrever diagnostic",
                "Resposta encaminhada à ação Android; entrega não confirmada.",
                settings.lastDiagnostic,
            )

            settings.pauseForGlobalHourlyLimit()
            assertTrue(settings.paused)
            assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

            service.onNotificationPosted(operationalNotification(21, "resumo", System.currentTimeMillis(), summary = true))
            service.onNotificationPosted(operationalNotification(22, "oi grupo", System.currentTimeMillis(), group = true))
            assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

            settings.recordOperationalResult(SendResult.Unavailable("Vínculo ou autorização alterados"))
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `transient activeNotifications security exception and malformed parse do not pause robot and dispatcher keeps accepting work`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            val now = System.currentTimeMillis() - 1_000L

            // 1) activeNotificationsProvider lança SecurityException (listener desvinculado por um instante).
            val securityThrown = CountDownLatch(1)
            val providerBehavior = AtomicReference<() -> Array<StatusBarNotification>?>(
                {
                    securityThrown.countDown()
                    throw SecurityException("listener temporariamente desvinculado")
                },
            )
            service.activeNotificationsProvider = { providerBehavior.get().invoke() }

            val sbn1 = operationalNotification(30, "segredo privado", now, shortcut = "chat-transient-1")
            service.onNotificationPosted(sbn1)
            assertTrue("activeNotificationsProvider deve ser chamado", securityThrown.await(5, TimeUnit.SECONDS))

            val deadline1 = System.currentTimeMillis() + 5_000L
            while (settings.lastDiagnostic == "Nenhum evento" && !service.operationalDispatcherFatalHandled) {
                check(System.currentTimeMillis() < deadline1) { "diagnóstico da falha transitória não foi registrado a tempo" }
                Thread.sleep(10)
            }
            assertFalse("SecurityException em activeNotifications não pode pausar o robô", settings.paused)
            assertFalse("SecurityException em activeNotifications não pode fechar o despachante", service.operationalDispatcherFatalHandled)
            assertEquals("Notificações do Android indisponíveis no momento.", settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("segredo"))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // 2) Notificação malformada lança BadParcelableException no parse dentro de currentMatches().
            val sbn2Valid = operationalNotification(31, "segredo dois", now + 10L, shortcut = "chat-transient-2")
            val brokenNotification = object : Notification() {
                init {
                    extras = sbn2Valid.notification.extras
                }

                override fun getShortcutId(): String = throw BadParcelableException("parcel malformado")
            }
            val sbn2Broken = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                31,
                null,
                0,
                0,
                0,
                brokenNotification,
                Process.myUserHandle(),
                now + 10L,
            )
            assertEquals(sbn2Valid.key, sbn2Broken.key)
            val brokenServed = CountDownLatch(1)
            providerBehavior.set {
                brokenServed.countDown()
                arrayOf(sbn2Broken)
            }
            settings.diagnostic("Antes do parse malformado")
            service.onNotificationPosted(sbn2Valid)
            assertTrue("activeNotificationsProvider deve servir a notificação malformada", brokenServed.await(5, TimeUnit.SECONDS))

            val deadline2 = System.currentTimeMillis() + 5_000L
            while (
                settings.lastDiagnostic != "Notificações do Android indisponíveis no momento." &&
                !service.operationalDispatcherFatalHandled
            ) {
                check(System.currentTimeMillis() < deadline2) { "diagnóstico do parse malformado não foi registrado a tempo" }
                Thread.sleep(10)
            }
            assertFalse("BadParcelableException no parse não pode pausar o robô", settings.paused)
            assertFalse("BadParcelableException no parse não pode fechar o despachante", service.operationalDispatcherFatalHandled)
            assertEquals("Notificações do Android indisponíveis no momento.", settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("segredo"))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // 3) Sem religar o robô, o despachante continua aceitando e processando trabalho normalmente.
            val sbn3 = operationalNotification(32, "oi depois da falha", now + 20L, shortcut = "chat-transient-3")
            val batch3 = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn3.notification))
            providerBehavior.set { arrayOf(sbn3) }
            service.onNotificationPosted(sbn3)

            val deadline3 = System.currentTimeMillis() + 5_000L
            while (!hasInboundEvent(db, batch3.events.single().eventKey)) {
                check(System.currentTimeMillis() < deadline3) { "despachante não aceitou trabalho após falhas transitórias" }
                Thread.sleep(10)
            }
            assertFalse("Robô deve seguir despausado após processar nova mensagem", settings.paused)
            assertFalse("Despachante não pode ter sofrido erro fatal", service.operationalDispatcherFatalHandled)
        } finally {
            controller.destroy()
            db.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `other user profile whatsapp business notifications are ignored silently without diagnostic or failure`() {
        val otherProfile = UserHandle.getUserHandleForUid(1_000_000)
        assertNotEquals(Process.myUserHandle(), otherProfile)
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val attempts = AtomicInteger(0)
            val ownHandled = CountDownLatch(1)
            service.operationalAttemptHandler = {
                attempts.incrementAndGet()
                ownHandled.countDown()
                null
            }

            val previousDiagnostic = "Resposta encaminhada à ação Android; entrega não confirmada."
            settings.diagnostic(previousDiagnostic)

            // 1) Notificação operacional válida vinda de outro perfil (Perfil de trabalho / Dual Apps) é ignorada em silêncio.
            service.onNotificationPosted(
                operationalNotification(40, "oi de outro perfil", System.currentTimeMillis(), shortcut = "work-chat", user = otherProfile),
            )
            // 2) Notificação sem metadados seguros vinda de outro perfil também não sobrescreve diagnóstico nem soma falhas.
            val unsafeOtherProfile = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                41,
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
                                    System.currentTimeMillis(),
                                    Person.Builder().setName("Anônimo").build(),
                                ),
                            ),
                    )
                    .build(),
                otherProfile,
                System.currentTimeMillis(),
            )
            service.onNotificationPosted(unsafeOtherProfile)

            assertEquals(previousDiagnostic, settings.lastDiagnostic)
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)

            // 3) Notificação do perfil atual segue sendo atendida normalmente.
            service.onNotificationPosted(
                operationalNotification(42, "oi do perfil atual", System.currentTimeMillis(), shortcut = "personal-chat"),
            )
            assertTrue("Notificação do próprio perfil deve ser enfileirada", ownHandled.await(5, TimeUnit.SECONDS))
            assertEquals(1, attempts.get())
            assertEquals(0, preferences.getInt("op_failures", 0))
            assertFalse(settings.paused)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `whatsapp system notifications without messaging style preserve last diagnostic while unsafe individual chats still record it`() {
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

            // Notificações de sistema do WhatsApp Business (backup, verificando mensagens, WhatsApp Web, chamada perdida) não têm MessagingStyle.
            val systemNotices = listOf(
                "Verificando novas mensagens...",
                "Backup das conversas em andamento",
                "WhatsApp Web está ativo no momento",
                "Chamada de voz perdida",
            )
            systemNotices.forEachIndexed { idx, text ->
                val notification = Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("WhatsApp Business")
                    .setContentText(text)
                    .build()
                val sbn = StatusBarNotification(
                    "com.whatsapp.w4b",
                    "com.whatsapp.w4b",
                    50 + idx,
                    null,
                    0,
                    0,
                    0,
                    notification,
                    Process.myUserHandle(),
                    System.currentTimeMillis(),
                )
                service.onNotificationPosted(sbn)
                assertEquals(
                    "Notificação de sistema '$text' não pode apagar o último diagnóstico real",
                    previousDiagnostic,
                    settings.lastDiagnostic,
                )
            }

            // Conversa individual COM MessagingStyle que falha nas guardas de identidade continua gravando o diagnóstico.
            val unsafeChatNotification = Notification.Builder(context, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setStyle(
                    Notification.MessagingStyle(Person.Builder().setName("Loja").build())
                        .addMessage(
                            Notification.MessagingStyle.Message(
                                "Oi sem atalho",
                                System.currentTimeMillis(),
                                Person.Builder().setName("Anônimo").build(),
                            ),
                        ),
                )
                .build()
            val unsafeChatSbn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                60,
                null,
                0,
                0,
                0,
                unsafeChatNotification,
                Process.myUserHandle(),
                System.currentTimeMillis(),
            )
            service.onNotificationPosted(unsafeChatSbn)
            assertEquals(
                "Notificação sem metadados seguros; nenhum agendamento processado.",
                settings.lastDiagnostic,
            )
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `onListenerDisconnected records dated diagnostic and requests rebind only when permission remains enabled`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            val requestedComponents = mutableListOf<ComponentName>()
            service.rebindRequester = { requestedComponents += it }

            // 1) Permissão concedida: desconectar registra diagnóstico datado e pede requestRebind.
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            service.onListenerConnected()
            assertTrue(settings.listenerConnected)

            val beforeDisconnect = System.currentTimeMillis()
            service.onListenerDisconnected()
            assertFalse(settings.listenerConnected)
            assertEquals(LISTENER_DISCONNECTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertTrue(settings.lastDiagnosticAt >= beforeDisconnect)
            assertEquals(
                listOf(ComponentName(context, WhatsAppNotificationService::class.java)),
                requestedComponents,
            )

            // 2) Permissão revogada: registra diagnóstico datado, mas NÃO chama requestRebind.
            requestedComponents.clear()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            service.onListenerConnected()
            service.onListenerDisconnected()
            assertFalse(settings.listenerConnected)
            assertEquals(LISTENER_DISCONNECTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertTrue("Sem permissão concedida, onListenerDisconnected não deve chamar requestRebind", requestedComponents.isEmpty())
        } finally {
            controller.destroy()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `legacy queue failure pauses on IO without blocking main thread on operationalLock and skips if switched to operational`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = false
            testRepliesEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.closeEventsForTest()

            // Subcaso A: operationalLock preso por outra thread não trava handlePosted na thread principal.
            val lockHeldA = CountDownLatch(1)
            val mainReturnedA = CountDownLatch(1)
            val holderA = Thread {
                settings.underOperationalLock {
                    lockHeldA.countDown()
                    check(mainReturnedA.await(5, TimeUnit.SECONDS)) { "main thread ficou presa no operationalLock" }
                }
            }
            holderA.start()
            assertTrue(lockHeldA.await(5, TimeUnit.SECONDS))
            try {
                service.onNotificationPosted(notification("teste salão em dia"))
            } finally {
                mainReturnedA.countDown()
                holderA.join(5_000)
            }
            service.awaitLegacyQueuePauseForTest()
            assertTrue("fila legada indisponível deve pausar em fundo", settings.paused)
            assertFalse("pausa legada não marca stoppedForSafety", settings.stoppedForSafety())
            assertEquals("Pausado: fila de eventos indisponível ou cheia.", settings.lastDiagnostic)

            // Subcaso B: se o modo operacional ligar antes do job rodar, não sobrescreve o diagnóstico operacional.
            settings.operationalEnabled = false
            settings.testRepliesEnabled = true
            settings.paused = false
            val lockHeldB = CountDownLatch(1)
            val mainReturnedB = CountDownLatch(1)
            val holderB = Thread {
                settings.underOperationalLock {
                    lockHeldB.countDown()
                    check(mainReturnedB.await(5, TimeUnit.SECONDS)) { "main thread ficou presa no operationalLock" }
                    settings.operationalEnabled = true
                    settings.diagnostic("Modo operacional ligado")
                }
            }
            holderB.start()
            assertTrue(lockHeldB.await(5, TimeUnit.SECONDS))
            try {
                service.onNotificationPosted(notification("teste salão em dia"))
            } finally {
                mainReturnedB.countDown()
                holderB.join(5_000)
            }
            service.awaitLegacyQueuePauseForTest()
            assertTrue(settings.operationalEnabled)
            assertEquals("Modo operacional ligado", settings.lastDiagnostic)
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
