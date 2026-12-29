package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Fecha a corrida entre a leitura da licença em [RobotWatchdog.runLicenseRound] e a troca de licença
 * seguida de `cancel()` em `ActivationPanel` (`PAID -> PAID`, `TRIAL -> TRIAL`, `PAID -> LIFETIME` e
 * `TRIAL -> PAID`), além da reconciliação de lembrete órfão quando a licença muda sem `cancel()`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlanReminderRace05100Test {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private lateinit var keys: TestKeys
    private lateinit var device: UUID
    private val store = MemoryActivationStore()
    private val clockStore = MemoryClockStore()
    @Volatile private var now: Instant = Instant.parse("2026-04-14T15:00:00Z")

    private val trialId1: UUID = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val trialId2: UUID = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val paidId1: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val paidId2: UUID = UUID.fromString("44444444-4444-4444-8444-444444444444")
    private val paidId3: UUID = UUID.fromString("55555555-5555-4555-8555-555555555555")

    private val paidIssuedAt: Instant = Instant.parse("2026-03-18T15:00:00Z")
    private val paidEnd1: Instant = Instant.parse("2026-04-19T02:59:59Z") // sabado 18/04/2026 23:59:59 SP
    private val paidEnd2Near: Instant = Instant.parse("2026-04-19T15:00:00Z") // domingo 19/04/2026 12:00 SP (<= 5d)
    private val paidEnd2Far: Instant = Instant.parse("2026-05-19T02:59:59Z") // segunda 18/05/2026 23:59:59 SP (> 5d)
    private val paidNowNear: Instant = Instant.parse("2026-04-14T15:00:00Z") // terca 14/04/2026 12:00 SP

    private val trialIssuedAt: Instant = Instant.parse("2026-12-19T15:00:00Z")
    private val trialEnd1: Instant = Instant.parse("2026-12-27T02:59:59Z") // sabado 26/12/2026 23:59:59 SP
    private val trialEnd2Near: Instant = Instant.parse("2026-12-27T15:00:00Z") // domingo 27/12/2026 12:00 SP (<= 2d)
    private val trialEnd2Far: Instant = Instant.parse("2027-01-03T02:59:59Z") // sabado 02/01/2027 23:59:59 SP (> 2d)
    private val trialNowNear: Instant = Instant.parse("2026-12-25T15:00:00Z") // sexta 25/12/2026 12:00 SP

    private fun trialPosted(): Notification? = shadowOf(manager).getNotification(TrialReminder.NOTIFICATION_ID)
    private fun paidPosted(): Notification? = shadowOf(manager).getNotification(PaidReminder.NOTIFICATION_ID)
    private fun Notification.title(): String = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun trialNotifiedId(): String? =
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE)
            .getString("notified_license_id", null)

    private fun paidNotifiedId(): String? =
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE)
            .getString("notified_license_id", null)

    private fun trialView(expiresAt: Instant = trialEnd1, licenseId: UUID = trialId1): ActivationView =
        ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.TRIAL,
            trialExpiresAt = expiresAt,
            trialLicenseId = licenseId,
            expiresAt = expiresAt,
            licenseId = licenseId,
        )

    private fun paidView(expiresAt: Instant = paidEnd1, licenseId: UUID = paidId1): ActivationView =
        ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.PAID,
            expiresAt = expiresAt,
            licenseId = licenseId,
        )

    private fun newController(clock: () -> Instant = { now }): ActivationController =
        ActivationController(store, keys.verifier, { device }, clockStore, clock = clock)

    private fun configureWatchdog(controller: ActivationController) {
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        MessagingSettings(context, now = { now.toEpochMilli() }).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
        }
        robotLicenseProvider = ::readLicenseFromActivation
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = { now.toEpochMilli() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = {}
    }

    private fun runWatchdogRacingInEffectiveNow(
        initialNow: Instant,
        initialToken: String,
        onStaleViewCaptured: (ActivationController) -> Unit,
    ) {
        now = initialNow
        store.value = initialToken
        clockStore.value = null
        val watchdogRef = AtomicReference<Thread?>(null)
        val pauseArmed = AtomicBoolean(true)
        val enteredEffectiveNow = CountDownLatch(1)
        val releaseWatchdog = CountDownLatch(1)
        val watchdogError = AtomicReference<Throwable?>(null)

        val controller = newController {
            if (Thread.currentThread() === watchdogRef.get() &&
                Thread.currentThread().stackTrace.any { it.methodName == "effectiveNow" } &&
                pauseArmed.compareAndSet(true, false)
            ) {
                enteredEffectiveNow.countDown()
                check(releaseWatchdog.await(5, TimeUnit.SECONDS)) {
                    "timeout aguardando liberacao do vigia"
                }
            }
            now
        }
        configureWatchdog(controller)

        val thread = Thread({
            try {
                RobotWatchdog.run(context)
            } catch (error: Throwable) {
                watchdogError.set(error)
            }
        }, "test-watchdog-race")
        watchdogRef.set(thread)
        try {
            thread.start()
            assertTrue("vigia deve alcancar effectiveNow()", enteredEffectiveNow.await(5, TimeUnit.SECONDS))
            onStaleViewCaptured(controller)
        } finally {
            releaseWatchdog.countDown()
            thread.join(5_000)
        }
        assertFalse("thread do vigia deve encerrar", thread.isAlive)
        watchdogError.get()?.let { throw it }
    }

    @Before
    fun setUp() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        keys = TestKeys(temporary.newFolder("vault-05100"))
        store.value = null
        clockStore.value = null
        listOf(
            TrialReminder.PREFS_FILE,
            PaidReminder.PREFS_FILE,
            "messaging_safety",
            "robot_watch",
            "robot_diary",
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        KeepAlive.resetPendingForTest()
        manager.cancelAll()
        shadowOf(alarmManager).scheduledAlarms.clear()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun restore() {
        ActivationRuntime.resetForTest()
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

    @Test
    fun `trial cancel before notifyIfDue blocks stale post, skips zone and preserves notified license`() {
        val capturedGeneration = TrialReminder.currentGeneration()
        val zoneCalls = AtomicInteger(0)
        TrialReminder(context).cancel()

        val posted = TrialReminder(context, zone = { zoneCalls.incrementAndGet(); saoPaulo }).notifyIfDue(
            view = trialView(),
            now = trialNowNear,
            stillValid = { TrialReminder.currentGeneration() == capturedGeneration },
        )

        assertFalse(posted)
        assertEquals("nao deve consultar zone() apos cancel()", 0, zoneCalls.get())
        assertNull(trialPosted())
        assertNull(trialNotifiedId())

        val freshGeneration = TrialReminder.currentGeneration()
        assertTrue(
            TrialReminder(context, zone = { saoPaulo }).notifyIfDue(
                view = trialView(),
                now = trialNowNear,
                stillValid = { TrialReminder.currentGeneration() == freshGeneration },
            ),
        )
        assertNotNull(trialPosted())
        assertEquals(trialId1.toString(), trialNotifiedId())
    }

    @Test
    fun `paid cancel before notifyIfDue blocks stale post, skips zone and preserves notified license`() {
        val capturedGeneration = PaidReminder.currentGeneration()
        val zoneCalls = AtomicInteger(0)
        PaidReminder(context).cancel()

        val posted = PaidReminder(context, zone = { zoneCalls.incrementAndGet(); saoPaulo }).notifyIfDue(
            view = paidView(),
            now = paidNowNear,
            stillValid = { PaidReminder.currentGeneration() == capturedGeneration },
        )

        assertFalse(posted)
        assertEquals("nao deve consultar zone() apos cancel()", 0, zoneCalls.get())
        assertNull(paidPosted())
        assertNull(paidNotifiedId())

        val freshGeneration = PaidReminder.currentGeneration()
        assertTrue(
            PaidReminder(context, zone = { saoPaulo }).notifyIfDue(
                view = paidView(),
                now = paidNowNear,
                stillValid = { PaidReminder.currentGeneration() == freshGeneration },
            ),
        )
        assertNotNull(paidPosted())
        assertEquals(paidId1.toString(), paidNotifiedId())
    }

    @Test
    fun `trial stillValid false after zone lookup aborts before delivery and preserves notified license`() {
        val licenseStillMatches = AtomicBoolean(true)
        var deliverCalls = 0
        val posted = TrialReminder(
            context,
            zone = {
                licenseStillMatches.set(false)
                saoPaulo
            },
            notifier = { _, _ -> deliverCalls++ },
        ).notifyIfDue(
            view = trialView(),
            now = trialNowNear,
            stillValid = { licenseStillMatches.get() },
        )

        assertFalse(posted)
        assertEquals(0, deliverCalls)
        assertNull(trialPosted())
        assertNull(trialNotifiedId())
    }

    @Test
    fun `paid stillValid false after zone lookup aborts before delivery and preserves notified license`() {
        val licenseStillMatches = AtomicBoolean(true)
        var deliverCalls = 0
        val posted = PaidReminder(
            context,
            zone = {
                licenseStillMatches.set(false)
                saoPaulo
            },
            notifier = { _, _ -> deliverCalls++ },
        ).notifyIfDue(
            view = paidView(),
            now = paidNowNear,
            stillValid = { licenseStillMatches.get() },
        )

        assertFalse(posted)
        assertEquals(0, deliverCalls)
        assertNull(paidPosted())
        assertNull(paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `trial cancel waits for in-flight delivery under LOCK and removes posted reminder`() {
        val enteredDelivery = CountDownLatch(1)
        val releaseDelivery = CountDownLatch(1)
        val cancelFinished = CountDownLatch(1)
        val posterError = AtomicReference<Throwable?>(null)
        val cancelError = AtomicReference<Throwable?>(null)

        val poster = Thread({
            try {
                TrialReminder(
                    context,
                    zone = { saoPaulo },
                    notifier = { id, notification ->
                        manager.notify(id, notification)
                        enteredDelivery.countDown()
                        check(releaseDelivery.await(5, TimeUnit.SECONDS))
                    },
                ).notifyIfDue(trialView(), trialNowNear)
            } catch (error: Throwable) {
                posterError.set(error)
            }
        }, "test-trial-poster")

        val canceller = Thread({
            try {
                TrialReminder(context).cancel()
            } catch (error: Throwable) {
                cancelError.set(error)
            } finally {
                cancelFinished.countDown()
            }
        }, "test-trial-canceller")

        try {
            poster.start()
            assertTrue(enteredDelivery.await(5, TimeUnit.SECONDS))
            canceller.start()
            assertFalse("cancel() deve aguardar TrialReminder LOCK", cancelFinished.await(150, TimeUnit.MILLISECONDS))
        } finally {
            releaseDelivery.countDown()
            poster.join(5_000)
            canceller.join(5_000)
        }
        posterError.get()?.let { throw it }
        cancelError.get()?.let { throw it }
        assertTrue(cancelFinished.await(1, TimeUnit.SECONDS))
        assertNull("cancel() deve remover 7109 logo apos o termino da entrega", trialPosted())
        assertEquals(trialId1.toString(), trialNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `paid cancel waits for in-flight delivery under LOCK and removes posted reminder`() {
        val enteredDelivery = CountDownLatch(1)
        val releaseDelivery = CountDownLatch(1)
        val cancelFinished = CountDownLatch(1)
        val posterError = AtomicReference<Throwable?>(null)
        val cancelError = AtomicReference<Throwable?>(null)

        val poster = Thread({
            try {
                PaidReminder(
                    context,
                    zone = { saoPaulo },
                    notifier = { id, notification ->
                        manager.notify(id, notification)
                        enteredDelivery.countDown()
                        check(releaseDelivery.await(5, TimeUnit.SECONDS))
                    },
                ).notifyIfDue(paidView(), paidNowNear)
            } catch (error: Throwable) {
                posterError.set(error)
            }
        }, "test-paid-poster")

        val canceller = Thread({
            try {
                PaidReminder(context).cancel()
            } catch (error: Throwable) {
                cancelError.set(error)
            } finally {
                cancelFinished.countDown()
            }
        }, "test-paid-canceller")

        try {
            poster.start()
            assertTrue(enteredDelivery.await(5, TimeUnit.SECONDS))
            canceller.start()
            assertFalse("cancel() deve aguardar PaidReminder LOCK", cancelFinished.await(150, TimeUnit.MILLISECONDS))
        } finally {
            releaseDelivery.countDown()
            poster.join(5_000)
            canceller.join(5_000)
        }
        posterError.get()?.let { throw it }
        cancelError.get()?.let { throw it }
        assertTrue(cancelFinished.await(1, TimeUnit.SECONDS))
        assertNull("cancel() deve remover 7110 logo apos o termino da entrega", paidPosted())
        assertEquals(paidId1.toString(), paidNotifiedId())
    }

    @Test
    fun `cancelIfNotFor removes stale license reminder without bumping generation and preserves current or transient`() {
        // Sem notificacao gravada: nao lanca nem altera geracao.
        val trialGenBefore = TrialReminder.currentGeneration()
        TrialReminder(context).cancelIfNotFor { trialId2.toString() }
        assertEquals(trialGenBefore, TrialReminder.currentGeneration())

        // Trial: L1 postado, erro transitorio (null) mantem; L1 mantem; L2 remove sem subir geracao; excecao nao lanca.
        assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(trialView(trialEnd1, trialId1), trialNowNear))
        assertNotNull(trialPosted())
        TrialReminder(context).cancelIfNotFor { null }
        assertNotNull(trialPosted())
        TrialReminder(context).cancelIfNotFor { trialId1.toString() }
        assertNotNull(trialPosted())
        TrialReminder(context).cancelIfNotFor { error("falha simulada") }
        assertNotNull(trialPosted())
        TrialReminder(context).cancelIfNotFor { trialId2.toString() }
        assertNull(trialPosted())
        assertEquals(trialGenBefore, TrialReminder.currentGeneration())

        // Paid: P3 postado permanece protegido mesmo quando outra rodada pensava em P2.
        val paidGenBefore = PaidReminder.currentGeneration()
        assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(paidView(paidEnd2Near, paidId3), paidNowNear))
        assertNotNull(paidPosted())
        PaidReminder(context).cancelIfNotFor { null }
        assertNotNull(paidPosted())
        PaidReminder(context).cancelIfNotFor { error("falha simulada") }
        assertNotNull(paidPosted())
        PaidReminder(context).cancelIfNotFor { paidId3.toString() }
        assertNotNull("aviso de P3 deve continuar protegido", paidPosted())
        PaidReminder(context).cancelIfNotFor { paidId2.toString() }
        assertNull("licenca diferente remove aviso velho", paidPosted())
        assertEquals(paidGenBefore, PaidReminder.currentGeneration())
    }

    @Test(timeout = 30_000)
    fun `watchdog PAID to PAID renewal after stale view blocks old 7110 even after cancel`() {
        val p1 = keys.paidToken(device, paidIssuedAt, paidEnd1, paidId1)
        val p2 = keys.paidToken(device, paidNowNear, paidEnd2Far, paidId2)

        runWatchdogRacingInEffectiveNow(initialNow = paidNowNear, initialToken = p1) { controller ->
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(p2) })
            PaidReminder(context).cancel()
        }

        assertNull("7110 de P1 nao pode voltar depois de renovar para P2 e chamar cancel()", paidPosted())
        assertNull("nao pode queimar KEY_NOTIFIED_LICENSE para P1 abortado", paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `watchdog PAID to PAID renewal without cancel yet still blocks old 7110 via live view`() {
        val p1 = keys.paidToken(device, paidIssuedAt, paidEnd1, paidId1)
        val p2 = keys.paidToken(device, paidNowNear, paidEnd2Far, paidId2)

        runWatchdogRacingInEffectiveNow(initialNow = paidNowNear, initialToken = p1) { controller ->
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(p2) })
        }

        assertNull("7110 de P1 nao pode sair quando o estado vivo ja e P2", paidPosted())
        assertNull(paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `watchdog TRIAL to TRIAL renewal after stale view blocks old 7109 even after cancel`() {
        val l1 = keys.trialToken(device, trialIssuedAt, trialEnd1, trialId1)
        val l2 = keys.trialToken(device, trialNowNear, trialEnd2Far, trialId2)

        runWatchdogRacingInEffectiveNow(initialNow = trialNowNear, initialToken = l1) { controller ->
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(l2) })
            TrialReminder(context).cancel()
        }

        assertNull("7109 de L1 nao pode voltar depois de prorrogar para L2 e chamar cancel()", trialPosted())
        assertNull("nao pode queimar KEY_NOTIFIED_LICENSE para L1 abortado", trialNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `watchdog PAID to LIFETIME activation after stale view blocks old 7110 even after cancel`() {
        val p1 = keys.paidToken(device, paidIssuedAt, paidEnd1, paidId1)
        val lifetime = keys.handSigned(keys.claims(device, "lifetime", "active", null))

        runWatchdogRacingInEffectiveNow(initialNow = paidNowNear, initialToken = p1) { controller ->
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(lifetime) })
            PaidReminder(context).cancel()
        }

        assertNull("7110 de P1 nao pode voltar depois de ativar permanente", paidPosted())
        assertNull(paidNotifiedId())
    }

    @Test(timeout = 30_000)
    fun `watchdog TRIAL to PAID activation after stale view blocks old 7109 even after cancel`() {
        val l1 = keys.trialToken(device, trialIssuedAt, trialEnd1, trialId1)
        val p1 = keys.paidToken(device, trialNowNear, trialEnd2Far, paidId1)

        runWatchdogRacingInEffectiveNow(initialNow = trialNowNear, initialToken = l1) { controller ->
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(p1) })
            TrialReminder(context).cancel()
        }

        assertNull("7109 de L1 nao pode voltar depois de ativar plano pago", trialPosted())
        assertNull(trialNotifiedId())
    }

    @Test
    fun `watchdog reconcile removes orphaned old reminder after renewal when new license is far from expiry`() {
        // Caso PAID -> PAID (ex.: processo morreu entre store.write(P2) e PaidReminder.cancel()).
        now = paidNowNear
        val p1 = keys.paidToken(device, paidIssuedAt, paidEnd1, paidId1)
        val p2Far = keys.paidToken(device, paidNowNear, paidEnd2Far, paidId2)
        store.value = p1
        val paidController = newController()
        configureWatchdog(paidController)
        assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(paidController.view(), paidNowNear))
        assertNotNull(paidPosted())
        assertEquals(ActivationResult.ACTIVATED, runBlocking { paidController.activate(p2Far) })

        RobotWatchdog.run(context)

        assertNull("aviso velho de P1 deve ser limpo ao reconciliar P2 longe do fim", paidPosted())

        // Caso TRIAL -> TRIAL.
        now = trialNowNear
        val l1 = keys.trialToken(device, trialIssuedAt, trialEnd1, trialId1)
        val l2Far = keys.trialToken(device, trialNowNear, trialEnd2Far, trialId2)
        store.value = l1
        clockStore.value = null
        val trialController = newController()
        configureWatchdog(trialController)
        assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(trialController.view(), trialNowNear))
        assertNotNull(trialPosted())
        assertEquals(ActivationResult.ACTIVATED, runBlocking { trialController.activate(l2Far) })

        RobotWatchdog.run(context)

        assertNull("aviso velho de L1 deve ser limpo ao reconciliar L2 longe do fim", trialPosted())
    }

    @Test
    fun `watchdog normal flow posts once per license and keeps legitimate reminder for renewed license near expiry`() {
        now = paidNowNear
        val p1 = keys.paidToken(device, paidIssuedAt, paidEnd1, paidId1)
        val p2Near = keys.paidToken(device, paidNowNear, paidEnd2Near, paidId2)
        store.value = p1
        val paidController = newController()
        configureWatchdog(paidController)

        RobotWatchdog.run(context)
        assertEquals("Seu plano termina sábado, 18/04", requireNotNull(paidPosted()).title())
        assertEquals(paidId1.toString(), paidNotifiedId())

        manager.cancelAll()
        RobotWatchdog.run(context)
        assertNull("deduplicacao por licenseId deve impedir repostar P1", paidPosted())

        assertEquals(ActivationResult.ACTIVATED, runBlocking { paidController.activate(p2Near) })
        RobotWatchdog.run(context)
        assertEquals("Seu plano termina domingo, 19/04", requireNotNull(paidPosted()).title())
        assertEquals(paidId2.toString(), paidNotifiedId())

        // Mesmo fluxo normal para teste grátis.
        now = trialNowNear
        val l1 = keys.trialToken(device, trialIssuedAt, trialEnd1, trialId1)
        val l2Near = keys.trialToken(device, trialNowNear, trialEnd2Near, trialId2)
        store.value = l1
        clockStore.value = null
        val trialController = newController()
        configureWatchdog(trialController)

        RobotWatchdog.run(context)
        assertEquals("Seu teste grátis termina sábado, 26/12", requireNotNull(trialPosted()).title())
        assertEquals(trialId1.toString(), trialNotifiedId())

        manager.cancelAll()
        RobotWatchdog.run(context)
        assertNull("deduplicacao por licenseId deve impedir repostar L1", trialPosted())

        assertEquals(ActivationResult.ACTIVATED, runBlocking { trialController.activate(l2Near) })
        RobotWatchdog.run(context)
        assertEquals("Seu teste grátis termina domingo, 27/12", requireNotNull(trialPosted()).title())
        assertEquals(trialId2.toString(), trialNotifiedId())
    }
}
