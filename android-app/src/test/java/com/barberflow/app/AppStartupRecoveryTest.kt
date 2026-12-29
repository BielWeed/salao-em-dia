package com.barberflow.app

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.WhatsAppNotificationService
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class AppStartupRecoveryTest {

    private fun idleMain() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    @Test(timeout = 30_000)
    fun `recover skips healthy listener and rebindListenerIfDisconnected requires disconnected with permission`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val calls = AtomicInteger(0)
        try {
            AppStartup.listenerRebinder = { calls.incrementAndGet() }

            // Ouvinte saudável: recover nunca alterna nem chama rebindListener.
            settings.setListenerConnected(true)
            AppStartup.recover(context)
            assertEquals(0, calls.get())

            // Ouvinte desconectado: recover aciona rebindListener.
            settings.setListenerConnected(false)
            AppStartup.recover(context)
            assertEquals(1, calls.get())

            // ON_RESUME helper: só religa quando !listenerConnected && permissão concedida.
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/.messaging.WhatsAppNotificationService",
            )
            assertTrue(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())

            settings.setListenerConnected(true)
            assertFalse(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())

            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            assertFalse(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())
        } finally {
            AppStartup.listenerRebinder = previousRebinder
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `performRebindListener does not toggle the secure setting when the listener connected in the meantime`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val component = "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
        val before = "$component:outro.pacote/outro.Classe"
        try {
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)
            settings.setListenerConnected(true) // o Android religou entre a conferência e o religamento
            AppStartup.performRebindListener(context)
            assertEquals("ouvinte saudável: a configuração não pode ser mexida", before, Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))

            settings.setListenerConnected(false)
            AppStartup.performRebindListener(context)
            assertEquals("desconectado: a alternância acontece (o próprio sai e volta no fim)", "outro.pacote/outro.Classe:$component", Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))
        } finally {
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `performRebindListener skips WRITE_SECURE_SETTINGS toggle in play distribution`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousPlay = AppStartup.playDistribution
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val component = "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
        val before = "$component:outro.pacote/outro.Classe"
        try {
            AppStartup.playDistribution = { true }
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)
            settings.setListenerConnected(false)

            AppStartup.performRebindListener(context)

            assertEquals(
                "na distribuição Play não tenta alternar WRITE_SECURE_SETTINGS",
                before,
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"),
            )
        } finally {
            AppStartup.playDistribution = previousPlay
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `returning to the foreground re-arms the watchdog and asks for the keep-alive again`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val previousOperational = settings.operationalEnabled
        val previousPaused = settings.paused
        val starts = java.util.concurrent.CopyOnWriteArrayList<android.content.Intent>()
        val startLatch = AtomicReference<CountDownLatch?>(CountDownLatch(1))
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        var openedDb: AppDatabase? = null
        try {
            AppStartup.listenerRebinder = { }
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent ->
                starts += intent
                startLatch.get()?.countDown()
            }
            robotLicenseProvider = { true }
            settings.operationalEnabled = true
            settings.paused = false
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.setListenerConnected(true)
            fun alarms() = shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms
            controller.setup()
            openedDb = controller.get().database
            idleMain()
            assertTrue(
                "abertura inicial deve pedir o modo robô ligado",
                requireNotNull(startLatch.get()).await(5, TimeUnit.SECONDS),
            )
            val setupDeadline = System.currentTimeMillis() + 5_000L
            while (alarms().isEmpty() && System.currentTimeMillis() < setupDeadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
                idleMain()
            }
            assertTrue("abertura inicial deve armar o vigia", alarms().isNotEmpty())

            // Uma abertura anterior já tinha feito tudo isto; aqui o Android matou o serviço e o alarme sumiu.
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            starts.clear()
            val resumeLatch = CountDownLatch(1)
            startLatch.set(resumeLatch)
            controller.pause()
            idleMain()
            controller.resume()
            idleMain()

            assertTrue(
                "voltar ao app deve pedir o modo robô ligado de novo",
                resumeLatch.await(5, TimeUnit.SECONDS),
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while ((alarms().isEmpty() || starts.isEmpty()) && System.currentTimeMillis() < deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25))
                idleMain()
            }
            assertEquals("voltar ao app arma o vigia de novo", 1, alarms().size)
            assertTrue("e pede o modo robô ligado de novo", starts.isNotEmpty())
        } finally {
            runCatching { controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            (openedDb ?: runCatching { controller.get().database }.getOrNull())?.close()
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            AppStartup.listenerRebinder = previousRebinder
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            settings.operationalEnabled = previousOperational
            settings.paused = previousPaused
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `MainActivity rotation keeps healthy listener untouched and ON_RESUME rebinds only when disconnected with permission`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val calls = AtomicInteger(0)
        val latch = AtomicReference<CountDownLatch?>(null)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        var openedDb: AppDatabase? = null
        try {
            AppStartup.listenerRebinder = {
                calls.incrementAndGet()
                latch.get()?.countDown()
            }
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.setListenerConnected(true)

            controller.setup()
            openedDb = controller.get().database
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals("abertura com ouvinte saudável não deve chamar rebindListener", 0, calls.get())

            // Girar a tela com o robô saudável não pode derrubar nem alternar o ouvinte.
            controller.recreate()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals("rotação com ouvinte saudável não deve chamar rebindListener", 0, calls.get())

            // Voltar ao primeiro plano com o ouvinte ainda conectado não chama rebindListener.
            controller.pause()
            idleMain()
            controller.resume()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals(0, calls.get())

            // Voltar ao primeiro plano com !listenerConnected e permissão concedida chama rebindListener.
            controller.pause()
            idleMain()
            settings.setListenerConnected(false)
            val resumeLatch = CountDownLatch(1)
            latch.set(resumeLatch)
            controller.resume()
            idleMain()
            assertTrue(
                "voltar ao primeiro plano com ouvinte desconectado e permissão concedida deve chamar rebindListener",
                resumeLatch.await(5, TimeUnit.SECONDS),
            )
            assertEquals(1, calls.get())

            // Sem permissão concedida, voltar ao primeiro plano não chama rebindListener.
            latch.set(null)
            controller.pause()
            idleMain()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            controller.resume()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals(1, calls.get())
        } finally {
            runCatching { controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            (openedDb ?: runCatching { controller.get().database }.getOrNull())?.close()
            AppStartup.listenerRebinder = previousRebinder
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `first launch on empty database saves device Brazilian timezone automatically`() {
        val previousTimeZone = TimeZone.getDefault()
        val previousRebinder = AppStartup.listenerRebinder
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        var openedDb: AppDatabase? = null
        try {
            AppStartup.listenerRebinder = { }
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))

            controller.setup()
            idleMain()

            val db = controller.get().database
            openedDb = db
            var saved = runBlocking { db.dao().settingsValue() }
            val deadline = System.currentTimeMillis() + 5_000L
            while (saved == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
                idleMain()
                saved = runBlocking { db.dao().settingsValue() }
            }
            assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), saved)
        } finally {
            runCatching { controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            (openedDb ?: runCatching { controller.get().database }.getOrNull())?.close()
            AppStartup.listenerRebinder = previousRebinder
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test(timeout = 30_000)
    fun `launch preserves existing barbershop data, survives write failure, and saves once empty db succeeds`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val previousRebinder = AppStartup.listenerRebinder
        val db = AppDatabase.open(context)
        var existingController: ActivityController<MainActivity>? = null
        var failingController: ActivityController<MainActivity>? = null
        var emptyController: ActivityController<MainActivity>? = null
        try {
            AppStartup.listenerRebinder = { }
            TimeZone.setDefault(TimeZone.getTimeZone("America/Rio_Branco"))

            // 1) Banco já com cliente (sem linha em bot_settings): não grava fuso automaticamente.
            runBlocking { db.dao().saveClient(ClientEntity("c1", "Dona Vera", "")) }
            existingController = Robolectric.buildActivity(MainActivity::class.java).setup()
            idleMain()
            Thread.sleep(250)
            idleMain()
            assertFalse(existingController.get().isFinishing)
            assertNull("barbearia já em uso não pode receber fuso automático", runBlocking { db.dao().settingsValue() })
            runCatching { existingController.pause().stop().destroy() }
            existingController = null

            // 2) Banco vazio com falha de gravação em bot_settings: a abertura não cai.
            db.openHelper.writableDatabase.execSQL("DELETE FROM clients")
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_bot_settings_insert BEFORE INSERT ON bot_settings BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
            failingController = Robolectric.buildActivity(MainActivity::class.java).setup()
            idleMain()
            Thread.sleep(250)
            idleMain()
            assertFalse("falha ao gravar o fuso inicial não pode derrubar a abertura", failingController.get().isFinishing)
            assertNull(runBlocking { db.dao().settingsValue() })
            runCatching { failingController.pause().stop().destroy() }
            failingController = null

            // 3) Sem o erro, a abertura em banco vazio grava o fuso do celular normalmente.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_bot_settings_insert")
            emptyController = Robolectric.buildActivity(MainActivity::class.java).setup()
            idleMain()
            var saved = runBlocking { db.dao().settingsValue() }
            val deadline = System.currentTimeMillis() + 5_000L
            while (saved == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
                idleMain()
                saved = runBlocking { db.dao().settingsValue() }
            }
            assertEquals(BotSettingsEntity(paused = true, timezone = "America/Rio_Branco"), saved)
        } finally {
            runCatching { emptyController?.pause()?.stop()?.destroy() }
            runCatching { failingController?.pause()?.stop()?.destroy() }
            runCatching { existingController?.pause()?.stop()?.destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            runCatching { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS reject_bot_settings_insert") }
            db.close()
            AppStartup.listenerRebinder = previousRebinder
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test(timeout = 30_000)
    fun `runBootStep isolates failures without leaking exception messages and rethrows CancellationException`() {
        ShadowLog.clear()
        val executed = mutableListOf<String>()

        runBootStep("step.one") {
            executed += "s1"
            throw IllegalStateException("segredo-pii-boot")
        }
        runBootStep("step.two") {
            executed += "s2"
            throw IllegalArgumentException("outro-segredo-pii")
        }
        runBootStep("step.three") {
            executed += "s3"
        }

        assertEquals(listOf("s1", "s2", "s3"), executed)
        val warnings = ShadowLog.getLogsForTag("BarberFlow")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava falha da etapa 1; logs=$warnings", warnings.contains("step.one failed: IllegalStateException"))
        assertTrue("esperava falha da etapa 2; logs=$warnings", warnings.contains("step.two failed: IllegalArgumentException"))
        assertTrue("log não pode vazar mensagem da exceção (PII)", warnings.none { it.contains("segredo-pii") })

        ShadowLog.clear()
        var cancelledRethrown = false
        try {
            runBootStep("step.cancel") {
                throw CancellationException("cancel-me")
            }
        } catch (_: CancellationException) {
            cancelledRethrown = true
        }
        assertTrue("CancellationException precisa ser relançada", cancelledRethrown)
        assertTrue(
            "CancellationException não pode virar aviso de erro",
            ShadowLog.getLogsForTag("BarberFlow").none { it.type == Log.WARN && it.msg.orEmpty().contains("step.cancel") },
        )
    }

    @Test(timeout = 30_000)
    fun `runAppBootSteps and runAppResumeSteps continue after AppStartup failure`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val previousOperational = settings.operationalEnabled
        val previousPaused = settings.paused
        val starts = java.util.concurrent.CopyOnWriteArrayList<android.content.Intent>()
        fun alarms() = shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms
        try {
            AppStartup.listenerRebinder = { throw IllegalStateException("pii-rebind-secret") }
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> starts += intent }
            robotLicenseProvider = { true }
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(false)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )

            // Boot inicial: falha em AppStartup.recover não impede reconcileRobotExtras.
            ShadowLog.clear()
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            starts.clear()
            runBlocking { runAppBootSteps(context) }

            assertEquals("falha no recover não pode impedir o alarme do vigia", 1, alarms().size)
            assertTrue("falha no recover não pode impedir o modo robô ligado", starts.isNotEmpty())
            val bootWarnings = ShadowLog.getLogsForTag("BarberFlow")
                .filter { it.type == Log.WARN }
                .mapNotNull { it.msg }
            assertTrue("esperava log do recover; logs=$bootWarnings", bootWarnings.contains("AppStartup.recover failed: IllegalStateException"))
            assertTrue("log do boot não pode vazar mensagem da exceção", bootWarnings.none { it.contains("pii-rebind-secret") })

            // Retomada: falha em rebindListenerIfDisconnected não impede reconcileRobotExtras.
            ShadowLog.clear()
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            starts.clear()
            runAppResumeSteps(context)

            assertEquals("falha na retomada não pode impedir o alarme do vigia", 1, alarms().size)
            assertTrue("falha na retomada não pode impedir o modo robô ligado", starts.isNotEmpty())
            val resumeWarnings = ShadowLog.getLogsForTag("BarberFlow")
                .filter { it.type == Log.WARN }
                .mapNotNull { it.msg }
            assertTrue(
                "esperava log do rebind na retomada; logs=$resumeWarnings",
                resumeWarnings.contains("AppStartup.rebindListenerIfDisconnected failed: IllegalStateException"),
            )
            assertTrue("log da retomada não pode vazar mensagem da exceção", resumeWarnings.none { it.contains("pii-rebind-secret") })
        } finally {
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            ShadowLog.clear()
            AppStartup.listenerRebinder = previousRebinder
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            settings.operationalEnabled = previousOperational
            settings.paused = previousPaused
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `performRebindListener skips requestRebind when listener already connected and rechecks after requestRebind`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRequester = AppStartup.requestRebindRequester
        val previousPlay = AppStartup.playDistribution
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val expectedComponent = ComponentName(context, WhatsAppNotificationService::class.java)
        val component = expectedComponent.flattenToString()
        val before = "$component:outro.pacote/outro.Classe"
        val requested = mutableListOf<ComponentName>()
        try {
            AppStartup.playDistribution = { false }
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)

            // 1) Já conectado ao entrar na trava: nem requestRebind nem WRITE_SECURE_SETTINGS devem rodar.
            AppStartup.requestRebindRequester = { requested += it }
            settings.setListenerConnected(true)
            AppStartup.performRebindListener(context)
            assertTrue("ouvinte já conectado não deve pedir requestRebind", requested.isEmpty())
            assertEquals(before, Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))

            // 2) Desconectado na entrada, mas reconecta durante requestRebind: não alterna WRITE_SECURE_SETTINGS.
            settings.setListenerConnected(false)
            AppStartup.requestRebindRequester = {
                requested += it
                settings.setListenerConnected(true)
            }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(expectedComponent), requested)
            assertEquals(before, Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))

            // 3) Permanece desconectado: chama requestRebind e alterna a configuração segura.
            requested.clear()
            settings.setListenerConnected(false)
            AppStartup.requestRebindRequester = { requested += it }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(expectedComponent), requested)
            assertEquals("outro.pacote/outro.Classe:$component", Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))
        } finally {
            AppStartup.requestRebindRequester = previousRequester
            AppStartup.playDistribution = previousPlay
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `rebindListenerIfDisconnected waits on rebindLock and skips rebind when listener connects concurrently`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val enteredLock = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val resumeResult = AtomicBoolean(true)
        val failure = AtomicReference<Throwable?>(null)
        var t1: Thread? = null
        var t2: Thread? = null
        try {
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.setListenerConnected(false)
            AppStartup.listenerRebinder = {
                calls.incrementAndGet()
                enteredLock.countDown()
                check(releaseLock.await(5, TimeUnit.SECONDS)) { "tempo esgotado aguardando liberação da trava" }
                settings.setListenerConnected(true)
            }

            t1 = Thread {
                runCatching { AppStartup.recover(context) }.onFailure { failure.compareAndSet(null, it) }
            }.apply { start() }
            assertTrue("recover não entrou em rebindLock a tempo", enteredLock.await(5, TimeUnit.SECONDS))

            t2 = Thread {
                runCatching { resumeResult.set(AppStartup.rebindListenerIfDisconnected(context)) }
                    .onFailure { failure.compareAndSet(null, it) }
            }.apply { start() }
            val blockedDeadline = System.currentTimeMillis() + 2_000L
            while (t2.state != Thread.State.BLOCKED && System.currentTimeMillis() < blockedDeadline) {
                Thread.sleep(10)
            }
            assertEquals("rebindListenerIfDisconnected precisa esperar em rebindLock", Thread.State.BLOCKED, t2.state)

            releaseLock.countDown()
            t1.join(5_000L)
            t2.join(5_000L)
            failure.get()?.let { throw it }

            assertFalse("após a primeira thread conectar o ouvinte, a segunda não deve religar", resumeResult.get())
            assertEquals("não deve religar duas vezes após reconexão concorrente", 1, calls.get())
        } finally {
            releaseLock.countDown()
            runCatching { t1?.join(5_000L) }
            runCatching { t2?.join(5_000L) }
            AppStartup.listenerRebinder = previousRebinder
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `performRebindListener rolls back secure setting when re-add fails and skips re-add when removal returns false`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRequester = AppStartup.requestRebindRequester
        val previousPlay = AppStartup.playDistribution
        val previousWriter = AppStartup.secureSettingWriter
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val component = ComponentName(context, WhatsAppNotificationService::class.java).flattenToString()
        val before = "$component:outro.pacote/outro.Classe"
        val without = "outro.pacote/outro.Classe"
        val withSelf = "outro.pacote/outro.Classe:$component"
        val writes = mutableListOf<String>()
        try {
            AppStartup.playDistribution = { false }
            AppStartup.requestRebindRequester = { }
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)

            // 1) 1º putString(without) retorna true, 2º putString(withSelf) lança IllegalStateException -> rollback regrava current.
            writes.clear()
            ShadowLog.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                if (writes.size == 2) throw IllegalStateException("secret-readd-pii")
                true
            }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(without, withSelf, before), writes)
            val readdWarnings = ShadowLog.getLogsForTag("AppStartup")
                .filter { it.type == Log.WARN }
                .mapNotNull { it.msg }
            assertTrue("esperava aviso de re-adição; logs=$readdWarnings", readdWarnings.contains("re-adição do listener falhou: IllegalStateException"))
            assertTrue("log não pode vazar PII", readdWarnings.none { it.contains("secret-readd-pii") })

            // 2) 1º putString(without) retorna true, 2º putString(withSelf) retorna false -> rollback regrava current.
            writes.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                writes.size != 2
            }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(without, withSelf, before), writes)

            // 3) 1º putString(without) retorna false -> 2º putString não é chamado.
            writes.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                false
            }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(without), writes)

            // 4) Falha no rollback registra apenas simpleName sem PII e não derruba.
            writes.clear()
            ShadowLog.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                when (writes.size) {
                    2 -> throw IllegalStateException("secret-readd-pii")
                    3 -> throw SecurityException("secret-rollback-pii")
                    else -> true
                }
            }
            AppStartup.performRebindListener(context)
            assertEquals(listOf(without, withSelf, before), writes)
            val rollbackWarnings = ShadowLog.getLogsForTag("AppStartup")
                .filter { it.type == Log.WARN }
                .mapNotNull { it.msg }
            assertTrue("esperava aviso de rollback; logs=$rollbackWarnings", rollbackWarnings.contains("rollback do listener falhou: SecurityException"))
            assertTrue("log não pode vazar PII", rollbackWarnings.none { it.contains("secret-readd-pii") || it.contains("secret-rollback-pii") })

            // 5) CancellationException na re-adição faz rollback e é relançada.
            writes.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                if (writes.size == 2) throw CancellationException("cancel-readd")
                true
            }
            val readdCancel = runCatching { AppStartup.performRebindListener(context) }.exceptionOrNull()
            assertTrue("CancellationException na re-adição deve ser relançada; veio $readdCancel", readdCancel is CancellationException)
            assertEquals(listOf(without, withSelf, before), writes)

            // 6) CancellationException na remoção é relançada sem chamar re-adição.
            writes.clear()
            AppStartup.secureSettingWriter = { _, _, value ->
                writes += value
                throw CancellationException("cancel-remove")
            }
            val removeCancel = runCatching { AppStartup.performRebindListener(context) }.exceptionOrNull()
            assertTrue("CancellationException na remoção deve ser relançada; veio $removeCancel", removeCancel is CancellationException)
            assertEquals(listOf(without), writes)
        } finally {
            ShadowLog.clear()
            AppStartup.secureSettingWriter = previousWriter
            AppStartup.requestRebindRequester = previousRequester
            AppStartup.playDistribution = previousPlay
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }
}
