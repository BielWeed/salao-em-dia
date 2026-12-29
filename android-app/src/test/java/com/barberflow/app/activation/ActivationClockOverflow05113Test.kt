package com.barberflow.app.activation

import com.barberflow.licensing.DeviceCode
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// LicenseVerifier usa org.json, que no JVM de teste só existe sob Robolectric.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationClockOverflow05113Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val t0 = Instant.parse("2026-12-20T12:00:00Z")
    private val expires = t0.plus(Duration.ofDays(180))

    private var now = t0
    private var uptimeMs = 0L
    private var boot = 1

    private class TrackingClockStore(
        @Volatile var value: Instant? = null,
        @Volatile var pendingJump: PendingClockJump? = null,
    ) : ActivationClockStore {
        @Volatile var pendingJumpWrites = 0

        @Synchronized override fun read(): Instant? = value

        @Synchronized override fun write(value: Instant) {
            this.value = value
        }

        @Synchronized override fun readPendingJump(): PendingClockJump? = pendingJump

        @Synchronized override fun writePendingJump(jump: PendingClockJump?) {
            pendingJumpWrites++
            pendingJump = jump
        }
    }

    @Before
    fun setUp() {
        keys = TestKeys(temporary.newFolder("vault-05113"))
        now = t0
        uptimeMs = 0L
        boot = 1
    }

    private fun controller(
        store: ActivationStore,
        clockStore: ActivationClockStore,
        uptimeProvider: () -> Long = { uptimeMs },
        clockProvider: () -> Instant = { now },
    ) = ActivationController(
        store = store,
        verifier = keys.verifier,
        deviceId = { device },
        clockStore = clockStore,
        uptime = uptimeProvider,
        bootCount = { boot },
        clock = clockProvider,
    )

    @Test(timeout = 30_000)
    fun confirmedLocked_firstSubtractOverflowToLongMinValue_resetsJumpAndKeepsPending() = runBlocking {
        val store = MemoryActivationStore()
        val clockStore = TrackingClockStore()
        val fiveHours = Duration.ofHours(5).toMillis()
        val tenHours = Duration.ofHours(10).toMillis()
        val upDelta = 10_000L
        // (wallMs - startWallMs) - upDelta em complemento de 2 resulta exatamente em Long.MIN_VALUE:
        // antes do fix, abs(Long.MIN_VALUE) < 0 <= JUMP_DRIFT_MS preservava as 5h acumuladas.
        val startWallMs = -(tenHours + upDelta + 1L)
        val wallMs = Long.MAX_VALUE - tenHours

        uptimeMs = 1_000L
        val first = controller(store, clockStore)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.paidToken(device, t0, expires)))

        clockStore.pendingJump = PendingClockJump(
            wallMs = startWallMs,
            uptimeMs = 1_000L,
            accumulatedUptimeMs = fiveHours,
            bootCount = 1,
        )
        now = Instant.ofEpochMilli(wallMs)
        uptimeMs = 1_000L + upDelta

        val restarted = controller(store, clockStore)
        restarted.initialize()
        val view = restarted.view()
        assertTrue(view.clockJumpPending)
        assertEquals(t0, clockStore.value)
        assertEquals(PendingClockJump(wallMs, 1_000L + upDelta, 0L, 1), clockStore.pendingJump)

        // Com o acumulado zerado, 1h de espera não pode confirmar o salto (antes as 5h+1h confirmavam).
        now = Instant.ofEpochMilli(wallMs).plus(Duration.ofHours(1))
        uptimeMs += Duration.ofHours(1).toMillis()
        assertTrue(restarted.view().clockJumpPending)
        restarted.checkpointClock()
        assertEquals(t0, clockStore.value)
        assertEquals(Duration.ofHours(1).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

        // Ao corrigir o relógio para t0, effectiveNow() volta a t0 (seen não avançou durante o salto).
        now = t0
        assertFalse(restarted.view().clockJumpPending)
        assertTrue(restarted.view().paidActive)
        assertEquals(t0, restarted.effectiveNow())
    }

    @Test(timeout = 30_000)
    fun confirmedLocked_secondSubtractOverflowToLongMinValue_resetsJumpAndDoesNotConfirm() = runBlocking {
        val store = MemoryActivationStore()
        val clockStore = TrackingClockStore()
        uptimeMs = 0L
        val c = controller(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, expires)))

        now = Instant.ofEpochMilli(Long.MAX_VALUE)
        assertTrue(c.view().clockJumpPending)

        // wallMs - Long.MAX_VALUE não estoura, mas subtrair upDelta = wallMs + 1L vira Long.MIN_VALUE em 64 bits:
        // antes do fix, abs(Long.MIN_VALUE) > JUMP_DRIFT_MS era falso e upDelta >= 6h confirmava o salto na hora.
        val wallMs = t0.plus(Duration.ofDays(2)).toEpochMilli()
        now = Instant.ofEpochMilli(wallMs)
        uptimeMs = wallMs + 1L

        val view = c.view()
        assertTrue(view.clockJumpPending)
        assertTrue(view.automationAllowed)
        assertEquals(t0, clockStore.value)
        c.checkpointClock()
        assertEquals(PendingClockJump(wallMs, wallMs + 1L, 0L, 1), clockStore.pendingJump)
        assertEquals(t0, clockStore.value)

        // Ao voltar o relógio para t0, effectiveNow() segue em t0 (o salto não foi confirmado nem gravado em seen).
        now = t0
        assertFalse(c.view().clockJumpPending)
        assertTrue(c.view().paidActive)
        assertEquals(t0, c.effectiveNow())
    }

    @Test(timeout = 30_000)
    fun persistClockIfChanged_underflowWrapIntoDriftWindow_doesNotAdvancePendingJump() = runBlocking {
        val store = MemoryActivationStore()
        val clockStore = TrackingClockStore()
        val initialJump = PendingClockJump(
            wallMs = Long.MAX_VALUE,
            uptimeMs = 0L,
            accumulatedUptimeMs = Duration.ofHours(3).toMillis(),
            bootCount = 1,
        )
        val first = controller(store, clockStore)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.paidToken(device, t0, expires)))
        clockStore.pendingJump = initialJump

        // (Long.MIN_VALUE - Long.MAX_VALUE) - 10_000L embrulha em -9_999L, que caberia em JUMP_DRIFT_MS sem subtractExact.
        val midTickShift = AtomicBoolean(false)
        val clockCalls = AtomicInteger(0)
        val uptimeCalls = AtomicInteger(0)
        val restarted = controller(
            store = store,
            clockStore = clockStore,
            uptimeProvider = { if (midTickShift.get() && uptimeCalls.incrementAndGet() >= 2) 10_000L else 0L },
            clockProvider = {
                if (midTickShift.get() && clockCalls.incrementAndGet() >= 2) {
                    Instant.ofEpochMilli(Long.MIN_VALUE)
                } else {
                    Instant.ofEpochMilli(Long.MAX_VALUE)
                }
            },
        )
        restarted.initialize()
        clockStore.pendingJumpWrites = 0
        clockCalls.set(0)
        uptimeCalls.set(0)
        midTickShift.set(true)

        restarted.checkpointClock()
        assertEquals(2, clockCalls.get())
        assertEquals(2, uptimeCalls.get())
        assertEquals(0, clockStore.pendingJumpWrites)
        assertEquals(initialJump, clockStore.pendingJump)
        assertEquals(t0, clockStore.value)
    }

    @Test(timeout = 30_000)
    fun normalDriftWithinJumpDriftLimit_stillAccumulatesAndConfirms_whileOneMsOverResets() = runBlocking {
        val store = MemoryActivationStore()
        val clockStore = TrackingClockStore()
        val jumpDriftMs = 2 * 60 * 1000L
        val threeHours = Duration.ofHours(3).toMillis()
        uptimeMs = 1_000L
        val c = controller(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(keys.paidToken(device, t0, expires)))

        now = t0.plus(Duration.ofDays(10))
        assertTrue(c.view().clockJumpPending)
        c.checkpointClock()

        // Limite positivo exato (+JUMP_DRIFT_MS): preserva e acumula as 3h.
        uptimeMs += threeHours
        now = now.plusMillis(threeHours + jumpDriftMs)
        assertTrue(c.view().clockJumpPending)
        c.checkpointClock()
        assertEquals(threeHours, clockStore.pendingJump?.accumulatedUptimeMs)

        // 1 ms além do limite negativo (-(JUMP_DRIFT_MS + 1)): reinicia o acumulado.
        uptimeMs += Duration.ofMinutes(10).toMillis()
        now = now.plusMillis(Duration.ofMinutes(10).toMillis() - jumpDriftMs - 1L)
        assertTrue(c.view().clockJumpPending)
        c.checkpointClock()
        assertEquals(0L, clockStore.pendingJump?.accumulatedUptimeMs)

        // Acumula 3h no limite positivo e confirma às 6h no limite negativo exato (-JUMP_DRIFT_MS).
        uptimeMs += threeHours
        now = now.plusMillis(threeHours + jumpDriftMs)
        assertTrue(c.view().clockJumpPending)
        c.checkpointClock()
        assertEquals(threeHours, clockStore.pendingJump?.accumulatedUptimeMs)

        uptimeMs += threeHours
        now = now.plusMillis(threeHours - jumpDriftMs)
        assertFalse(c.view().clockJumpPending)
        val expectedNow = now
        assertEquals(expectedNow, c.effectiveNow())
        c.checkpointClock()
        assertNull(clockStore.pendingJump)
        assertEquals(expectedNow, clockStore.value)
    }
}
