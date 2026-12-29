package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Prova que `TrialReminder.LOCK`, `PaidReminder.LOCK` e `RobotAlerts.LOCK` nunca seguram a trava enquanto
 * consultam `zone()` (que em produção abre o Room e pode disparar `BancoDanificado.guardar` -> `cancel()`/`clear()`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderBancoLockOrder05100Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val rioBranco = ZoneId.of("America/Rio_Branco")
    // 14/11/2023 22:13:20 UTC = 19:13:20 em Brasília.
    private val baseClockMs = 1_700_000_000_000L
    private val minuteMs = 60_000L

    private val trialId: UUID = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val paidId: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val trialEnd: Instant = Instant.parse("2026-12-27T02:59:59Z")
    private val trialNowNear: Instant = Instant.parse("2026-12-25T15:00:00Z")
    private val paidEnd: Instant = Instant.parse("2026-04-19T02:59:59Z")
    private val paidNowNear: Instant = Instant.parse("2026-04-14T15:00:00Z")

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private fun trialPosted(): Notification? = shadowOf(manager).getNotification(TrialReminder.NOTIFICATION_ID)
    private fun paidPosted(): Notification? = shadowOf(manager).getNotification(PaidReminder.NOTIFICATION_ID)
    private fun robotPosted(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun Notification.title(): String = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun trialNotifiedId(): String? =
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE)
            .getString("notified_license_id", null)

    private fun paidNotifiedId(): String? =
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE)
            .getString("notified_license_id", null)

    private fun trialView(): ActivationView = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.TRIAL,
        trialExpiresAt = trialEnd,
        trialLicenseId = trialId,
        expiresAt = trialEnd,
        licenseId = trialId,
    )

    private fun paidView(): ActivationView = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.PAID,
        expiresAt = paidEnd,
        licenseId = paidId,
    )

    private fun sourceFile(relativePath: String): File = listOf(
        File(relativePath),
        File("android-app/$relativePath"),
    ).first { it.isFile }

    private fun spyRobotWatchClearAfterFirstResumeRead(): Context = object : ContextWrapper(context) {
        private val clearedOnce = AtomicBoolean(false)
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val delegate = context.getSharedPreferences(name, mode)
            if (name != "robot_watch") return delegate
            return object : SharedPreferences by delegate {
                override fun getLong(key: String?, defValue: Long): Long {
                    val value = delegate.getLong(key, defValue)
                    if (key == RobotWatchState.KEY_ACTIVE_RESUME_AT && clearedOnce.compareAndSet(false, true)) {
                        // Simula RobotAlerts.clear() logo após a pré-leitura que retornaria preZone == null.
                        delegate.edit()
                            .remove(RobotWatchState.KEY_ACTIVE_KIND)
                            .putLong(RobotWatchState.KEY_ACTIVE_RESUME_AT, 0L)
                            .commit()
                    }
                    return value
                }
            }
        }
    }

    @Before
    fun setUp() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        listOf(
            TrialReminder.PREFS_FILE,
            PaidReminder.PREFS_FILE,
            "messaging_safety",
            "robot_watch",
            "robot_diary",
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        MessagingSettings(context, now = { baseClockMs }).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
        }
        KeepAlive.resetPendingForTest()
        manager.cancelAll()
        shadowOf(alarmManager).scheduledAlarms.clear()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun restore() {
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        MessagingSettings(context).setListenerConnected(false)
        manager.cancelAll()
        AppDatabase.resetForTest()
    }

    @Test(timeout = 30_000)
    fun `trial notifyIfDue resolves zone outside LOCK so cancel finishes without blocking and aborts stale post`() {
        val capturedGeneration = TrialReminder.currentGeneration()
        val enteredZone = CountDownLatch(1)
        val releaseZone = CountDownLatch(1)
        val cancelFinished = CountDownLatch(1)
        val posterResult = AtomicReference<Boolean?>(null)
        val posterError = AtomicReference<Throwable?>(null)
        val cancelError = AtomicReference<Throwable?>(null)

        val poster = Thread({
            try {
                val posted = TrialReminder(
                    context,
                    zone = {
                        enteredZone.countDown()
                        check(releaseZone.await(5, TimeUnit.SECONDS)) { "timeout liberando zone()" }
                        saoPaulo
                    },
                ).notifyIfDue(
                    view = trialView(),
                    now = trialNowNear,
                    stillValid = { TrialReminder.currentGeneration() == capturedGeneration },
                )
                posterResult.set(posted)
            } catch (error: Throwable) {
                posterError.set(error)
            }
        }, "test-trial-zone-outside-lock").apply { isDaemon = true }

        val canceller = Thread({
            try {
                TrialReminder(context).cancel()
            } catch (error: Throwable) {
                cancelError.set(error)
            } finally {
                cancelFinished.countDown()
            }
        }, "test-trial-cancel-unblocked").apply { isDaemon = true }

        try {
            poster.start()
            assertTrue("deve entrar em zone()", enteredZone.await(5, TimeUnit.SECONDS))
            canceller.start()
            assertTrue(
                "cancel() deve concluir sem esperar zone() fora de TrialReminder LOCK",
                cancelFinished.await(2, TimeUnit.SECONDS),
            )
        } finally {
            releaseZone.countDown()
            poster.join(5_000)
            canceller.join(5_000)
        }
        posterError.get()?.let { throw it }
        cancelError.get()?.let { throw it }
        assertFalse("thread do poster deve encerrar", poster.isAlive)
        assertFalse("cancel() concorrente invalida a entrega após zone()", posterResult.get() ?: true)
        assertNull(trialPosted())
        assertNull(trialNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `paid notifyIfDue resolves zone outside LOCK so cancel finishes without blocking and aborts stale post`() {
        val capturedGeneration = PaidReminder.currentGeneration()
        val enteredZone = CountDownLatch(1)
        val releaseZone = CountDownLatch(1)
        val cancelFinished = CountDownLatch(1)
        val posterResult = AtomicReference<Boolean?>(null)
        val posterError = AtomicReference<Throwable?>(null)
        val cancelError = AtomicReference<Throwable?>(null)

        val poster = Thread({
            try {
                val posted = PaidReminder(
                    context,
                    zone = {
                        enteredZone.countDown()
                        check(releaseZone.await(5, TimeUnit.SECONDS)) { "timeout liberando zone()" }
                        saoPaulo
                    },
                ).notifyIfDue(
                    view = paidView(),
                    now = paidNowNear,
                    stillValid = { PaidReminder.currentGeneration() == capturedGeneration },
                )
                posterResult.set(posted)
            } catch (error: Throwable) {
                posterError.set(error)
            }
        }, "test-paid-zone-outside-lock").apply { isDaemon = true }

        val canceller = Thread({
            try {
                PaidReminder(context).cancel()
            } catch (error: Throwable) {
                cancelError.set(error)
            } finally {
                cancelFinished.countDown()
            }
        }, "test-paid-cancel-unblocked").apply { isDaemon = true }

        try {
            poster.start()
            assertTrue("deve entrar em zone()", enteredZone.await(5, TimeUnit.SECONDS))
            canceller.start()
            assertTrue(
                "cancel() deve concluir sem esperar zone() fora de PaidReminder LOCK",
                cancelFinished.await(2, TimeUnit.SECONDS),
            )
        } finally {
            releaseZone.countDown()
            poster.join(5_000)
            canceller.join(5_000)
        }
        posterError.get()?.let { throw it }
        cancelError.get()?.let { throw it }
        assertFalse("thread do poster deve encerrar", poster.isAlive)
        assertFalse("cancel() concorrente invalida a entrega após zone()", posterResult.get() ?: true)
        assertNull(paidPosted())
        assertNull(paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `trial notifyIfDue swallows zone exception and deduplicates concurrent threads entering zone together`() {
        val failed = TrialReminder(
            context,
            zone = { throw IllegalStateException("banco falhou") },
        ).notifyIfDue(trialView(), trialNowNear)
        assertFalse(failed)
        assertNull(trialPosted())
        assertNull(trialNotifiedId())

        val bothInZone = CountDownLatch(2)
        val releaseZone = CountDownLatch(1)
        val deliverCalls = AtomicInteger(0)
        val firstResult = AtomicReference<Boolean?>(null)
        val secondResult = AtomicReference<Boolean?>(null)
        val firstError = AtomicReference<Throwable?>(null)
        val secondError = AtomicReference<Throwable?>(null)

        fun worker(name: String, out: AtomicReference<Boolean?>, err: AtomicReference<Throwable?>) = Thread({
            try {
                val posted = TrialReminder(
                    context,
                    zone = {
                        bothInZone.countDown()
                        check(releaseZone.await(5, TimeUnit.SECONDS))
                        saoPaulo
                    },
                    notifier = { id, notification ->
                        deliverCalls.incrementAndGet()
                        manager.notify(id, notification)
                    },
                ).notifyIfDue(trialView(), trialNowNear)
                out.set(posted)
            } catch (error: Throwable) {
                err.set(error)
            }
        }, name).apply { isDaemon = true }

        val t1 = worker("test-trial-concurrent-1", firstResult, firstError)
        val t2 = worker("test-trial-concurrent-2", secondResult, secondError)
        try {
            t1.start()
            t2.start()
            assertTrue("as duas threads devem acessar zone() fora de LOCK", bothInZone.await(5, TimeUnit.SECONDS))
        } finally {
            releaseZone.countDown()
            t1.join(5_000)
            t2.join(5_000)
        }
        firstError.get()?.let { throw it }
        secondError.get()?.let { throw it }
        assertEquals("re-checagem sob LOCK deve entregar exatamente uma vez", 1, deliverCalls.get())
        assertTrue((firstResult.get() == true) xor (secondResult.get() == true))
        assertEquals(trialId.toString(), trialNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `paid notifyIfDue swallows zone exception and deduplicates concurrent threads entering zone together`() {
        val failed = PaidReminder(
            context,
            zone = { throw IllegalStateException("banco falhou") },
        ).notifyIfDue(paidView(), paidNowNear)
        assertFalse(failed)
        assertNull(paidPosted())
        assertNull(paidNotifiedId())

        val bothInZone = CountDownLatch(2)
        val releaseZone = CountDownLatch(1)
        val deliverCalls = AtomicInteger(0)
        val firstResult = AtomicReference<Boolean?>(null)
        val secondResult = AtomicReference<Boolean?>(null)
        val firstError = AtomicReference<Throwable?>(null)
        val secondError = AtomicReference<Throwable?>(null)

        fun worker(name: String, out: AtomicReference<Boolean?>, err: AtomicReference<Throwable?>) = Thread({
            try {
                val posted = PaidReminder(
                    context,
                    zone = {
                        bothInZone.countDown()
                        check(releaseZone.await(5, TimeUnit.SECONDS))
                        saoPaulo
                    },
                    notifier = { id, notification ->
                        deliverCalls.incrementAndGet()
                        manager.notify(id, notification)
                    },
                ).notifyIfDue(paidView(), paidNowNear)
                out.set(posted)
            } catch (error: Throwable) {
                err.set(error)
            }
        }, name).apply { isDaemon = true }

        val t1 = worker("test-paid-concurrent-1", firstResult, firstError)
        val t2 = worker("test-paid-concurrent-2", secondResult, secondError)
        try {
            t1.start()
            t2.start()
            assertTrue("as duas threads devem acessar zone() fora de LOCK", bothInZone.await(5, TimeUnit.SECONDS))
        } finally {
            releaseZone.countDown()
            t1.join(5_000)
            t2.join(5_000)
        }
        firstError.get()?.let { throw it }
        secondError.get()?.let { throw it }
        assertEquals("re-checagem sob LOCK deve entregar exatamente uma vez", 1, deliverCalls.get())
        assertTrue((firstResult.get() == true) xor (secondResult.get() == true))
        assertEquals(paidId.toString(), paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `robot alerts raise PAUSA_HORA resolves zone outside LOCK so clear finishes without blocking`() {
        val resumeAt = baseClockMs + 40 * minuteMs
        val stillValid = AtomicBoolean(true)
        val enteredZone = CountDownLatch(1)
        val releaseZone = CountDownLatch(1)
        val clearFinished = CountDownLatch(1)
        val raiseResult = AtomicReference<Boolean?>(null)
        val raiserError = AtomicReference<Throwable?>(null)
        val clearerError = AtomicReference<Throwable?>(null)

        val raiser = Thread({
            try {
                val posted = RobotAlerts(
                    context,
                    now = { baseClockMs },
                    zone = {
                        enteredZone.countDown()
                        check(releaseZone.await(5, TimeUnit.SECONDS)) { "timeout liberando zone()" }
                        saoPaulo
                    },
                ).raise(RobotAlertKind.PAUSA_HORA, resumeAt) { stillValid.get() }
                raiseResult.set(posted)
            } catch (error: Throwable) {
                raiserError.set(error)
            }
        }, "test-alerts-zone-outside-lock").apply { isDaemon = true }

        val clearer = Thread({
            try {
                RobotAlerts(context).clear()
                stillValid.set(false)
            } catch (error: Throwable) {
                clearerError.set(error)
            } finally {
                clearFinished.countDown()
            }
        }, "test-alerts-clear-unblocked").apply { isDaemon = true }

        try {
            raiser.start()
            assertTrue("deve entrar em zone()", enteredZone.await(5, TimeUnit.SECONDS))
            clearer.start()
            assertTrue(
                "clear() deve concluir sem esperar zone() fora de RobotAlerts LOCK",
                clearFinished.await(2, TimeUnit.SECONDS),
            )
        } finally {
            releaseZone.countDown()
            raiser.join(5_000)
            clearer.join(5_000)
        }
        raiserError.get()?.let { throw it }
        clearerError.get()?.let { throw it }
        assertFalse("thread do raiser deve encerrar", raiser.isAlive)
        assertFalse(raiseResult.get() ?: true)
        assertNull(robotPosted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `robot alerts raise PAUSA_HORA skips zone when pre-check fails even if clear happens right after`() {
        val resumeAt = baseClockMs + 40 * minuteMs
        val zoneCalls = AtomicInteger(0)

        // Cenário equivalente a preZone == null: PAUSA_HORA já ativo com mesmo resumeAt, seguido de clear().
        assertTrue(RobotAlerts(context, now = { baseClockMs }, zone = { saoPaulo }).raise(RobotAlertKind.PAUSA_HORA, resumeAt))
        val spyContext = spyRobotWatchClearAfterFirstResumeRead()
        val posted = RobotAlerts(
            spyContext,
            now = { baseClockMs },
            zone = {
                zoneCalls.incrementAndGet()
                saoPaulo
            },
        ).raise(RobotAlertKind.PAUSA_HORA, resumeAt)

        assertFalse("não deve cair em fallback de zone() dentro de LOCK após clear()", posted)
        assertEquals("zone() não pode ser chamado quando a pré-checagem abortou", 0, zoneCalls.get())
        assertNull("spy simulou clear() logo após a pré-leitura", RobotWatchState(context).activeAlertKind)

        // Sem alerta ativo, a próxima chamada resolve o fuso fora de LOCK e posta normalmente.
        assertTrue(
            RobotAlerts(
                context,
                now = { baseClockMs },
                zone = {
                    zoneCalls.incrementAndGet()
                    rioBranco
                },
            ).raise(RobotAlertKind.PAUSA_HORA, resumeAt),
        )
        assertEquals(1, zoneCalls.get())
        val postedNotif = requireNotNull(robotPosted())
        assertEquals(RobotAlerts.CHANNEL_PAUSA, postedNotif.channelId)
        assertEquals(RobotAlerts.pauseTitle(resumeAt, rioBranco), postedNotif.title())
    }

    @Test(timeout = 30_000)
    fun `robot alerts raise PAUSA_HORA avoids zone for blocked guards and falls back on zone exception`() {
        val resumeAt = baseClockMs + 40 * minuteMs
        val zoneCalls = AtomicInteger(0)
        val counting = RobotAlerts(
            context,
            now = { baseClockMs },
            zone = {
                zoneCalls.incrementAndGet()
                rioBranco
            },
        )

        // Aviso maior ativo (FALHAS): nunca consulta zone().
        assertTrue(counting.raise(RobotAlertKind.FALHAS))
        assertFalse(counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt))
        assertEquals(0, zoneCalls.get())
        counting.clear()

        // resumeAt ausente ou vencido: nunca consulta zone().
        assertFalse(counting.raise(RobotAlertKind.PAUSA_HORA, null))
        assertFalse(counting.raise(RobotAlertKind.PAUSA_HORA, baseClockMs))
        assertEquals(0, zoneCalls.get())

        // Sem permissão POST_NOTIFICATIONS: nunca consulta zone().
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt))
        assertEquals(0, zoneCalls.get())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        // Robô desligado: nunca consulta zone().
        MessagingSettings(context, now = { baseClockMs }).operationalEnabled = false
        assertFalse(counting.raise(RobotAlertKind.PAUSA_HORA, resumeAt))
        assertEquals(0, zoneCalls.get())
        MessagingSettings(context, now = { baseClockMs }).operationalEnabled = true

        // Erro em zone(): não lança e usa DEFAULT_STORE_ZONE (não o fuso do aparelho).
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            assertTrue(
                RobotAlerts(
                    context,
                    now = { baseClockMs },
                    zone = { throw IllegalStateException("banco falhou") },
                ).raise(RobotAlertKind.PAUSA_HORA, resumeAt),
            )
            val actualTitle = requireNotNull(robotPosted()).title()
            assertEquals(RobotAlerts.pauseTitle(resumeAt, DEFAULT_STORE_ZONE), actualTitle)
            assertNotEquals(RobotAlerts.pauseTitle(resumeAt, ZoneId.systemDefault()), actualTitle)
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }

    @Test(timeout = 30_000)
    fun `robot alerts raise PAUSA_HORA respects concurrent FALHAS posted during zone lookup`() {
        val resumeAt = baseClockMs + 40 * minuteMs
        val enteredZone = CountDownLatch(1)
        val releaseZone = CountDownLatch(1)
        val raiseResult = AtomicReference<Boolean?>(null)
        val raiserError = AtomicReference<Throwable?>(null)

        val raiser = Thread({
            try {
                raiseResult.set(
                    RobotAlerts(
                        context,
                        now = { baseClockMs },
                        zone = {
                            enteredZone.countDown()
                            check(releaseZone.await(5, TimeUnit.SECONDS))
                            saoPaulo
                        },
                    ).raise(RobotAlertKind.PAUSA_HORA, resumeAt),
                )
            } catch (error: Throwable) {
                raiserError.set(error)
            }
        }, "test-alerts-zone-vs-falhas").apply { isDaemon = true }

        try {
            raiser.start()
            assertTrue(enteredZone.await(5, TimeUnit.SECONDS))
            assertTrue(RobotAlerts(context, now = { baseClockMs }).raise(RobotAlertKind.FALHAS))
        } finally {
            releaseZone.countDown()
            raiser.join(5_000)
        }
        raiserError.get()?.let { throw it }
        assertFalse("PAUSA_HORA não pode sobrescrever FALHAS postado durante zone()", raiseResult.get() ?: true)
        assertEquals(RobotAlertKind.FALHAS.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(robotPosted()).channelId)
    }

    @Test(timeout = 30_000)
    fun `watchdog and alerts keep zone lookup strictly outside LOCK and avoid preZone fallback`() {
        val alertsSource = sourceFile("src/main/java/com/barberflow/app/messaging/RobotAlerts.kt").readText()
        val watchdogSource = sourceFile("src/main/java/com/barberflow/app/messaging/RobotWatchdog.kt").readText()
        assertFalse(
            "RobotAlerts.build não pode chamar safeZone(zone) sob LOCK",
            alertsSource.contains("zoneOverride ?: safeZone(zone)"),
        )
        assertTrue(
            "RobotAlerts.raiseWithZone deve recusar PAUSA_HORA sem zoneOverride",
            alertsSource.contains("kind == RobotAlertKind.PAUSA_HORA && zoneOverride == null"),
        )
        assertFalse(
            "RobotWatchdog não pode usar fallback preZone ?: alertZone(app)",
            watchdogSource.contains("preZone ?: alertZone(app)"),
        )

        // Execução real do vigia com pausa da hora e PAUSA_HORA já ativo: conclui sem abrir o Room sob LOCK.
        val settings = MessagingSettings(context).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
            pauseForGlobalHourlyLimit()
        }
        val resumeAt = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .getLong("op_hourly_limit_resume_at", -1L)
        assertTrue(resumeAt > 0L)
        RobotAlerts(context).drain(settings)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)

        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.licenseRoundRunner = { null }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = {}

        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(resumeAt, RobotWatchState(context).activeAlertResumeAt)
        assertNotNull(robotPosted())
    }
}
