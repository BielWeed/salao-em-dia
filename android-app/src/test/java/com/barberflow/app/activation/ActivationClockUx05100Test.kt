package com.barberflow.app.activation

import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [28])
class ActivationClockUx05100Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val otherDevice = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val t0 = Instant.parse("2026-12-20T12:00:00Z")

    private var now = t0
    private var uptimeMs = 0L
    private var boot = 3
    private var activityController: ActivityController<ActivationPanelTestActivity>? = null

    private class TrackingClockStore(
        @Volatile var value: Instant? = null,
        @Volatile var pendingJump: PendingClockJump? = null,
    ) : ActivationClockStore {
        @Synchronized override fun read(): Instant? = value

        @Synchronized override fun write(value: Instant) {
            this.value = value
        }

        @Synchronized override fun readPendingJump(): PendingClockJump? = pendingJump

        @Synchronized override fun writePendingJump(jump: PendingClockJump?) {
            pendingJump = jump
        }
    }

    @Before
    fun setUp() {
        keys = TestKeys(temporary.newFolder("vault-05100"))
        now = t0
        uptimeMs = 0L
        boot = 3
        ActivationRuntime.resetForTest()
        ActivationPanelTestActivity.playDistribution = false
        ActivationPanelTestActivity.keyboardController = null
        ActivationPanelTestActivity.zoneState = DEFAULT_STORE_ZONE
    }

    @After
    fun tearDown() {
        activityController?.let { runCatching { it.pause().stop().destroy() } }
        activityController = null
        ActivationPanelTestActivity.playDistribution = false
        ActivationPanelTestActivity.keyboardController = null
        ActivationPanelTestActivity.zoneState = DEFAULT_STORE_ZONE
        ActivationRuntime.resetForTest()
    }

    private fun phone(
        store: ActivationStore,
        clockStore: ActivationClockStore,
        id: () -> UUID? = { device },
        acceptReviewCode: Boolean = false,
        bootProvider: () -> Int = { boot },
    ) = ActivationController(
        store = store,
        verifier = keys.verifier,
        deviceId = id,
        clockStore = clockStore,
        acceptReviewCode = acceptReviewCode,
        uptime = { uptimeMs },
        clock = { now },
        bootCount = bootProvider,
    )

    private fun pass(time: Duration) {
        now = now.plus(time)
        uptimeMs += time.toMillis()
    }

    private fun launchPanel(): ActivationPanelTestActivity {
        val started = Robolectric.buildActivity(ActivationPanelTestActivity::class.java).setup()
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

    private fun liveRegionTexts(activity: ComponentActivity, mode: LiveRegionMode): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == mode }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun awaitLoaded(activity: ComponentActivity): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it == "Código deste aparelho" } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("ActivationPanel nao terminou de carregar; textos: $texts", texts.any { it == "Código deste aparelho" })
        return texts
    }

    private fun awaitCondition(description: String, check: () -> Boolean) {
        var tries = 0
        while (!check() && tries++ < 80) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, check())
    }

    private fun setText(activity: ComponentActivity, label: String, value: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.SetText) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${allTexts(activity)}")
        check(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "campo '$label' recusou texto"
        }
        settle()
    }

    private fun click(activity: ComponentActivity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botao '$label' na tela; textos: ${allTexts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "botao '$label' recusou o toque" }
        settle()
    }

    @Test(timeout = 30_000)
    fun `boot count detects reboot even when uptime passed previous anchor`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            val expires = t0.plus(Duration.ofDays(180))
            uptimeMs = Duration.ofMinutes(10).toMillis()
            boot = 3

            val first = phone(store, clockStore)
            first.initialize()
            assertEquals(ActivationResult.ACTIVATED, first.activate(keys.paidToken(device, t0, expires)))

            now = Instant.parse("2027-07-01T00:00:00Z")
            assertTrue(first.view().clockJumpPending)
            first.checkpointClock()
            // Simula o estado persistido apos um reboot anterior: 5h acumuladas e ancora de apenas 10 min de uptime no boot 3.
            val fiveHours = Duration.ofHours(5).toMillis()
            clockStore.pendingJump = PendingClockJump(
                wallMs = now.toEpochMilli(),
                uptimeMs = Duration.ofMinutes(10).toMillis(),
                accumulatedUptimeMs = fiveHours,
                bootCount = 3,
            )

            // Reboot (boot 4), mas o app so abre depois de 15 min ligado (> 10 min anteriores).
            boot = 4
            uptimeMs = Duration.ofMinutes(15).toMillis()
            now = now.plus(Duration.ofMinutes(35))
            val restarted = phone(store, clockStore)
            restarted.initialize()
            assertTrue(restarted.view().clockJumpPending)
            assertEquals(fiveHours, clockStore.pendingJump?.accumulatedUptimeMs)
            assertEquals(4, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofMinutes(15).toMillis(), clockStore.pendingJump?.uptimeMs)

            pass(Duration.ofMinutes(59))
            assertTrue("5h59 ainda aguarda", restarted.view().clockJumpPending)
            pass(Duration.ofMinutes(1))
            assertFalse("6h confirma mantendo as 5h anteriores", restarted.view().clockJumpPending)
            restarted.checkpointClock()
            assertNull(clockStore.pendingJump)
            assertEquals(expires, clockStore.value)
        }
    }

    @Test(timeout = 30_000)
    fun `boot count reboot with clock moved back still resets accumulated uptime`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            uptimeMs = Duration.ofMinutes(10).toMillis()
            boot = 3

            val first = phone(store, clockStore)
            first.initialize()
            assertEquals(ActivationResult.ACTIVATED, first.activate(keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))))
            now = Instant.parse("2028-01-01T00:00:00Z")
            first.checkpointClock()
            clockStore.pendingJump = PendingClockJump(
                wallMs = now.toEpochMilli(),
                uptimeMs = Duration.ofMinutes(10).toMillis(),
                accumulatedUptimeMs = Duration.ofHours(5).toMillis(),
                bootCount = 3,
            )

            boot = 4
            uptimeMs = Duration.ofMinutes(15).toMillis()
            now = Instant.parse("2027-07-01T00:00:00Z")
            val restarted = phone(store, clockStore)
            restarted.initialize()
            assertTrue(restarted.view().clockJumpPending)
            assertEquals(0L, clockStore.pendingJump?.accumulatedUptimeMs)
            assertEquals(4, clockStore.pendingJump?.bootCount)

            pass(Duration.ofHours(5))
            assertTrue("acumulado zerado exige 6h inteiras", restarted.view().clockJumpPending)
        }
    }

    @Test(timeout = 30_000)
    fun `boot count same boot with clock drift still resets accumulated uptime`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            uptimeMs = Duration.ofMinutes(10).toMillis()
            boot = 3

            val c = phone(store, clockStore)
            c.initialize()
            assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))))
            now = Instant.parse("2027-07-01T00:00:00Z")
            c.checkpointClock()
            pass(Duration.ofHours(3))
            c.checkpointClock()
            assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

            // Mesmo boot, mas o relogio pula +2h enquanto uptime sobe apenas 5 min.
            uptimeMs += Duration.ofMinutes(5).toMillis()
            now = now.plus(Duration.ofHours(2))
            assertTrue(c.view().clockJumpPending)
            c.checkpointClock()
            assertEquals(0L, clockStore.pendingJump?.accumulatedUptimeMs)
            assertEquals(3, clockStore.pendingJump?.bootCount)
        }
    }

    @Test(timeout = 30_000)
    fun `unavailable boot count minus one never overwrites valid boot count`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            uptimeMs = Duration.ofHours(1).toMillis()
            boot = 5

            val c = phone(store, clockStore)
            c.initialize()
            assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))))
            now = Instant.parse("2027-07-01T00:00:00Z")
            c.checkpointClock()
            pass(Duration.ofHours(3))
            c.checkpointClock()
            assertEquals(5, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

            // BOOT_COUNT indisponivel (-1) em reboot detectado por uptime menor: preserva 5 e as 3h.
            boot = -1
            uptimeMs = Duration.ofMinutes(1).toMillis()
            now = now.plus(Duration.ofMinutes(5))
            assertTrue(c.view().clockJumpPending)
            c.checkpointClock()
            assertEquals(5, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

            // BOOT_COUNT indisponivel (-1) com drift no mesmo trecho: preserva 5 mesmo ao zerar acumulado.
            uptimeMs = Duration.ofMinutes(20).toMillis()
            now = now.plus(Duration.ofHours(2))
            assertTrue(c.view().clockJumpPending)
            c.checkpointClock()
            assertEquals(5, clockStore.pendingJump?.bootCount)
            assertEquals(0L, clockStore.pendingJump?.accumulatedUptimeMs)

            // BOOT_COUNT indisponivel (-1) em avanco normal: preserva 5 na persistencia.
            pass(Duration.ofMinutes(10))
            assertTrue(c.view().clockJumpPending)
            c.checkpointClock()
            assertEquals(5, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofMinutes(10).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

            // Quando BOOT_COUNT lanca excecao, tambem e tratado como indisponivel sem sobrescrever 5.
            val throwingController = phone(store, clockStore) { throw SecurityException("sem leitura") }
            throwingController.initialize()
            pass(Duration.ofMinutes(5))
            assertTrue(throwingController.view().clockJumpPending)
            throwingController.checkpointClock()
            assertEquals(5, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofMinutes(15).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

            // Quando BOOT_COUNT volta com valor valido (6), detecta reboot e atualiza para 6.
            boot = 6
            pass(Duration.ofMinutes(5))
            val afterRecovery = phone(store, clockStore)
            afterRecovery.initialize()
            assertTrue(afterRecovery.view().clockJumpPending)
            afterRecovery.checkpointClock()
            assertEquals(6, clockStore.pendingJump?.bootCount)
            assertEquals(Duration.ofMinutes(15).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)
        }
    }

    @Test(timeout = 30_000)
    fun `legacy three field jump file loads null bootCount and upgrades cleanly`() {
        runBlocking {
            val clockFile = File(temporary.root, "activation-clock.v1")
            val jumpFile = File(temporary.root, "activation-clock-jump.v1")
            val jumpWall = Instant.parse("2027-07-01T00:00:00Z")
            val fiveHours = Duration.ofHours(5).toMillis()
            val tenMinutes = Duration.ofMinutes(10).toMillis()
            val store = MemoryActivationStore()
            val fileClockStore = FileActivationClockStore(clockFile)
            now = t0
            uptimeMs = tenMinutes
            boot = 12
            val c = phone(store, fileClockStore)
            c.initialize()
            assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))))

            // Formato legado (0.5.71 / 0.5.99): 3 campos sem bootCount gravados antes do upgrade.
            jumpFile.writeText("${jumpWall.toEpochMilli()}:$tenMinutes:$fiveHours", Charsets.US_ASCII)
            val legacyJump = fileClockStore.readPendingJump()
            assertEquals(PendingClockJump(jumpWall.toEpochMilli(), tenMinutes, fiveHours, null), legacyJump)

            now = jumpWall
            val restarted = phone(store, fileClockStore)
            restarted.initialize()
            assertTrue(restarted.view().clockJumpPending)
            restarted.checkpointClock()
            val upgraded = fileClockStore.readPendingJump()
            assertNotNull(upgraded)
            assertEquals(12, upgraded?.bootCount)
            assertEquals(fiveHours, upgraded?.accumulatedUptimeMs)
            assertTrue("arquivo gravado com 4 campos", jumpFile.readText(Charsets.US_ASCII).split(':').size == 4)

            // Reboot seguinte (boot 13) com uptime >= 10 min agora preserva as 5h.
            boot = 13
            uptimeMs = Duration.ofMinutes(15).toMillis()
            now = jumpWall.plus(Duration.ofMinutes(35))
            val afterReboot = phone(store, fileClockStore)
            afterReboot.initialize()
            assertTrue(afterReboot.view().clockJumpPending)
            assertEquals(fiveHours, fileClockStore.readPendingJump()?.accumulatedUptimeMs)
            assertEquals(13, fileClockStore.readPendingJump()?.bootCount)

            // Entradas invalidas no 4o campo sao ignoradas (retornam null).
            for (bad in listOf("1000:10:0:-1", "1000:10:0:abc", "1000:10:0:", "1000:10:0:1:2")) {
                jumpFile.writeText(bad, Charsets.US_ASCII)
                assertNull(bad, fileClockStore.readPendingJump())
            }
        }
    }

    @Test(timeout = 30_000)
    fun `file clock store preserves three field format when bootCount is null`() {
        val clockFile = File(temporary.root, "compat-clock.v1")
        val jumpFile = File(temporary.root, "compat-clock-jump.v1")
        val fileClockStore = FileActivationClockStore(clockFile)

        val legacy = PendingClockJump(wallMs = 1_700_000_000_000L, uptimeMs = 12_345L, accumulatedUptimeMs = 67_890L)
        fileClockStore.writePendingJump(legacy)
        assertEquals("1700000000000:12345:67890", jumpFile.readText(Charsets.US_ASCII))
        assertEquals(legacy, fileClockStore.readPendingJump())

        val zeroBoot = legacy.copy(bootCount = 0)
        fileClockStore.writePendingJump(zeroBoot)
        assertEquals("1700000000000:12345:67890:0", jumpFile.readText(Charsets.US_ASCII))
        assertEquals(zeroBoot, fileClockStore.readPendingJump())

        assertThrows(ActivationStorageException::class.java) {
            fileClockStore.writePendingJump(legacy.copy(bootCount = -1))
        }
    }

    @Test(timeout = 30_000)
    fun `persistClockIfChanged does not accumulate uptime when boot changed mid tick`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            var bootReads = 0
            var midTickShift = false
            uptimeMs = Duration.ofMinutes(10).toMillis()
            val c = phone(store, clockStore) {
                bootReads++
                if (midTickShift && bootReads >= 2) 4 else 3
            }
            c.initialize()
            assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))))

            now = Instant.parse("2027-07-01T00:00:00Z")
            c.checkpointClock()
            assertEquals(3, clockStore.pendingJump?.bootCount)

            // Na proxima rodada, view() ainda le boot 3 e persistClockIfChanged() le boot 4.
            bootReads = 0
            midTickShift = true
            pass(Duration.ofHours(4))
            c.checkpointClock()
            assertEquals(0L, clockStore.pendingJump?.accumulatedUptimeMs)
            assertEquals(3, clockStore.pendingJump?.bootCount)
        }
    }

    @Test(timeout = 30_000)
    fun `confirmed jump past cap clears jump in memory and caches restarted view`() {
        runBlocking {
            val store = MemoryActivationStore()
            val clockStore = TrackingClockStore()
            val expires = t0.plus(Duration.ofDays(7))
            uptimeMs = 1_000L
            boot = 7

            val c = phone(store, clockStore)
            c.initialize()
            assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, expires)))

            // Controle positivo: antes de seen atingir expiresAt, salto abre pendingJump e nao cacheia.
            now = expires.plus(Duration.ofDays(10))
            val pending1 = c.view()
            val pending2 = c.view()
            assertTrue(pending1.clockJumpPending)
            assertTrue(pending1.paidExpired)
            assertTrue(c.expiredByUnconfirmedClock())
            assertNotSame(pending1, pending2)
            c.checkpointClock()
            assertNotNull(clockStore.pendingJump)

            // Apos 6h confirma: seen trava em expiresAt, jump e limpo e view() volta a cachear.
            pass(Duration.ofHours(6))
            val confirmed1 = c.view()
            val confirmed2 = c.view()
            assertFalse(confirmed1.clockJumpPending)
            assertTrue(confirmed1.paidExpired)
            assertFalse(confirmed1.automationAllowed)
            assertFalse(c.expiredByUnconfirmedClock())
            assertSame("apos confirmar salto alem do cap, view() deve voltar a cachear", confirmed1, confirmed2)
            c.checkpointClock()
            assertEquals(expires, clockStore.value)
            assertNull(clockStore.pendingJump)

            // Reinicio com seen == expiresAt, relogio 10 dias alem e arquivo residual de salto.
            clockStore.pendingJump = PendingClockJump(now.toEpochMilli(), uptimeMs, 1_000L, 7)
            val restarted = phone(store, clockStore)
            restarted.initialize()
            val r1 = restarted.view()
            val r2 = restarted.view()
            assertFalse(r1.clockJumpPending)
            assertTrue(r1.paidExpired)
            assertFalse(restarted.expiredByUnconfirmedClock())
            assertSame("reaberto com seen >= expiresAt deve cachear view()", r1, r2)
            assertNull("initialize() deve apagar salto residual quando seen >= expiresAt", clockStore.pendingJump)
        }
    }

    @Test(timeout = 30_000)
    fun `clock jump hint message covers pending expired active and normal states`() {
        val endsAt = Instant.parse("2027-06-18T12:00:00Z")
        val normalPaid = ActivationView(true, "ABCD", activated = true, problem = null, plan = ActivationPlan.PAID, expiresAt = endsAt)
        val expiredPaid = ActivationView(
            true, "ABCD", activated = false, problem = ActivationProblem.PAID_EXPIRED,
            plan = ActivationPlan.PAID, expiresAt = endsAt, clockJumpPending = false,
        )
        val pendingExpiredPaid = expiredPaid.copy(clockJumpPending = true)
        val pendingExpiredTrial = ActivationView(
            true, "ABCD", activated = false, problem = ActivationProblem.TRIAL_EXPIRED,
            plan = ActivationPlan.TRIAL, trialExpiresAt = endsAt, clockJumpPending = true,
        )
        val pendingActivePaid = normalPaid.copy(clockJumpPending = true)

        assertNull(clockJumpHintMessage(normalPaid))
        assertNull(clockJumpHintMessage(expiredPaid))
        assertEquals(CLOCK_JUMP_EXPIRED_HINT, clockJumpHintMessage(pendingExpiredPaid))
        assertEquals(CLOCK_JUMP_EXPIRED_HINT, clockJumpHintMessage(pendingExpiredTrial))
        assertEquals(CLOCK_JUMP_ACTIVE_HINT, clockJumpHintMessage(pendingActivePaid))
        assertEquals(PAID_OVER_STATUS, activationStatusLine(pendingExpiredPaid, saoPaulo))
        assertEquals(TRIAL_OVER_STATUS, activationStatusLine(pendingExpiredTrial, saoPaulo))
        assertEquals(paidExpiredMessage(endsAt, saoPaulo), activationProblemMessage(ActivationProblem.PAID_EXPIRED, endsAt, saoPaulo))
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    fun `panel shows clock jump hint on expired paid plan until clock is fixed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val store = MemoryActivationStore()
        val clockStore = MemoryClockStore()
        val activation = phone(store, clockStore)
        val expires = t0.plus(Duration.ofDays(30))
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.paidToken(device, t0, expires)))
        }
        ActivationRuntime.setForTest(activation)

        now = expires.plus(Duration.ofDays(10))
        val activity = launchPanel()
        awaitCondition("esperava aviso de data pulada na tela") {
            allTexts(activity).any { it == CLOCK_JUMP_EXPIRED_HINT }
        }
        val texts = allTexts(activity)
        assertTrue(texts.any { it == PAID_OVER_STATUS })
        assertTrue(texts.any { it == paidExpiredMessage(expires, saoPaulo) })
        assertTrue(liveRegionTexts(activity, LiveRegionMode.Polite).any { it == CLOCK_JUMP_EXPIRED_HINT })

        // Corrigir a data restaura o plano pago e remove o aviso.
        now = t0.plus(Duration.ofHours(2))
        awaitCondition("esperava aviso de data pulada sumir ao corrigir o relogio") {
            allTexts(activity).none { it == CLOCK_JUMP_EXPIRED_HINT }
        }
        assertTrue(allTexts(activity).any { it.startsWith("Plano pago até ") })
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    fun `play review active without device id hides red no device error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)
        ActivationPanelTestActivity.playDistribution = true
        val review = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        val activation = phone(
            store = MemoryActivationStore(),
            clockStore = MemoryClockStore(),
            id = { null },
            acceptReviewCode = true,
        )
        ActivationRuntime.setForTest(activation)

        val activity = launchPanel()
        val before = awaitLoaded(activity)
        val noDeviceMsg = activationMessage(ActivationResult.NO_DEVICE_ID)
        assertTrue("antes de ativar deve manter erro NO_DEVICE_ID", before.any { it == noDeviceMsg })
        assertTrue(before.any { it == ACTIVATION_NO_DEVICE_CODE_HINT })

        setText(activity, "Código de ativação", review.token)
        click(activity, "Ativar")
        awaitCondition("esperava ativacao por codigo de revisao") {
            allTexts(activity).any { it.startsWith("Plano pago até ") }
        }
        val after = allTexts(activity)
        assertTrue(after.any { it == DEVICE_CODE_UNAVAILABLE_ACTIVE })
        assertFalse("nao deve exibir erro NO_DEVICE_ID apos ativar", after.any { it == noDeviceMsg })
        assertFalse("nao deve exibir dica de erro apos ativar", after.any { it == ACTIVATION_NO_DEVICE_CODE_HINT })
        assertFalse(
            "nao deve anunciar NO_DEVICE_ID como Assertive apos ativar",
            liveRegionTexts(activity, LiveRegionMode.Assertive).any { it == noDeviceMsg },
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    fun `wrong device problem and feedback render only one assertive message`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val storedWrong = keys.issuer(issuedAt = t0).issue(otherDevice)
        val pastedWrong = keys.issuer(issuedAt = t0.plus(Duration.ofDays(1))).issue(otherDevice)
        val wrongMsg = activationMessage(ActivationResult.WRONG_DEVICE)
        val activation = phone(MemoryActivationStore(storedWrong), MemoryClockStore())
        ActivationRuntime.setForTest(activation)

        val activity = launchPanel()
        val initial = awaitLoaded(activity)
        assertEquals(1, initial.count { it == wrongMsg })
        assertEquals(1, liveRegionTexts(activity, LiveRegionMode.Assertive).count { it == wrongMsg })
        assertTrue(initial.indexOf(wrongMsg) < initial.indexOf("Código deste aparelho"))

        setText(activity, "Código de ativação", pastedWrong)
        click(activity, "Ativar")
        awaitCondition("esperava feedback WRONG_DEVICE abaixo do botao Ativar") {
            val current = allTexts(activity)
            val msgIdx = current.indexOf(wrongMsg)
            val activateIdx = current.indexOf("Ativar")
            msgIdx >= 0 && activateIdx >= 0 && msgIdx > activateIdx
        }
        val afterClick = allTexts(activity)
        assertEquals("mensagem WRONG_DEVICE nao pode duplicar", 1, afterClick.count { it == wrongMsg })
        assertEquals(
            "deve haver exatamente um Assertive WRONG_DEVICE",
            1,
            liveRegionTexts(activity, LiveRegionMode.Assertive).count { it == wrongMsg },
        )

        // Ao editar o campo, feedback limpa e o aviso persistido volta ao topo.
        setText(activity, "Código de ativação", "editado")
        awaitCondition("esperava aviso WRONG_DEVICE voltar ao topo") {
            val current = allTexts(activity)
            val msgIdx = current.indexOf(wrongMsg)
            val headingIdx = current.indexOf("Código deste aparelho")
            msgIdx >= 0 && headingIdx >= 0 && msgIdx < headingIdx
        }
        assertEquals(1, allTexts(activity).count { it == wrongMsg })
    }
}
