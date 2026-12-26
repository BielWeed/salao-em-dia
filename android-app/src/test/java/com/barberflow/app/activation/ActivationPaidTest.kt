package com.barberflow.app.activation

import com.barberflow.licensing.DeviceCode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O arquivo do código, em memória, que dois controllers podem dividir (como dois processos veriam o mesmo disco). */
private class PaidSharedStore(var value: String? = null) : ActivationStore {
    @Volatile var readFails = false
    @Volatile var writeFails = false
    @Volatile var reads = 0
    @Volatile var writes = 0

    @Synchronized override fun read(): String? {
        reads++
        if (readFails) throw ActivationStorageException()
        return value
    }

    @Synchronized override fun write(value: String) {
        writes++
        if (writeFails) throw ActivationStorageException()
        this.value = value
    }

    @Synchronized override fun clear() { value = null }
}

/** O arquivo do "maior instante já visto", em memória. */
private class PaidFakeClockStore(@Volatile var value: Instant? = null) : ActivationClockStore {
    @Volatile var readFails = false
    @Volatile var writeFails = false
    @Volatile var writes = 0

    @Synchronized override fun read(): Instant? {
        if (readFails) throw ActivationStorageException()
        return value
    }

    @Synchronized override fun write(value: Instant) {
        writes++
        if (writeFails) throw ActivationStorageException()
        this.value = value
    }
}

/**
 * Plano pago com prazo (`plan="monthly"`, `status="active"`) no controller: relógio e disco falsos,
 * tabela completa de quem substitui quem, trava do relógio, cache e contrato com o `license-tool` real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationPaidTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val otherDevice = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")

    private val t0 = Instant.parse("2026-03-18T15:00:00Z")
    private var now = t0

    @Before fun setUp() {
        keys = TestKeys(temporary.newFolder("vault"))
        now = t0
    }

    private fun controller(
        store: ActivationStore,
        clockStore: ActivationClockStore = PaidFakeClockStore(),
        id: () -> UUID? = { device },
    ) = ActivationController(store, keys.verifier, id, clockStore) { now }

    private fun permanent(forDevice: UUID = device) = keys.issuer().issue(forDevice)

    private fun trial(
        issuedAt: Instant = now,
        days: Long = 7,
        forDevice: UUID = device,
        licenseId: UUID = UUID.randomUUID(),
    ) = keys.trialToken(forDevice, issuedAt, issuedAt.plus(Duration.ofDays(days)), licenseId)

    private fun paid(
        issuedAt: Instant = now,
        days: Long = 30,
        forDevice: UUID = device,
        licenseId: UUID = UUID.randomUUID(),
    ) = keys.paidToken(forDevice, issuedAt, issuedAt.plus(Duration.ofDays(days)), licenseId)

    private fun expiryOf(issuedAt: Instant = t0, days: Long = 30): Instant = issuedAt.plus(Duration.ofDays(days))

    // ---- caminho feliz e contrato com o license-tool real ----

    @Test fun validPaid_unlocks_exposesPlanAndExpiry_andSurvivesRestart() = runBlocking {
        val store = PaidSharedStore()
        val licenseId = UUID.randomUUID()
        val c = controller(store)
        c.initialize()
        val token = paid(licenseId = licenseId)
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))
        val view = c.view()
        assertTrue(view.automationAllowed)
        assertTrue(view.activated)
        assertTrue(view.paidActive)
        assertFalse(view.paidExpired)
        assertFalse(view.trialActive)
        assertFalse(view.trialExpired)
        assertEquals(ActivationPlan.PAID, view.plan)
        assertEquals(expiryOf(), view.expiresAt)
        assertEquals(licenseId, view.licenseId)
        assertNull("plano pago não preenche campos exclusivos do teste", view.trialExpiresAt)
        assertNull(view.trialLicenseId)
        assertNull(view.problem)
        assertEquals(token, store.value)

        val restarted = controller(store)
        assertFalse(restarted.view().automationAllowed)
        restarted.initialize()
        assertTrue(restarted.view().automationAllowed)
        assertEquals(ActivationPlan.PAID, restarted.view().plan)
        assertEquals(expiryOf(), restarted.view().expiresAt)
    }

    @Test fun realGeneratorPaidTokens_contractWithLicenseToolIssuePaid() = runBlocking {
        // Contrato real com o gerador do PC (license-tool `issuePaid`) para 1, 3 e 6 meses e renovação.
        for (months in listOf(1, 3, 6)) {
            now = t0
            val issued = keys.issuer(issuedAt = now).issuePaid(device, months, null)
            val c = controller(PaidSharedStore(), PaidFakeClockStore())
            c.initialize()
            assertEquals("meses=$months", ActivationResult.ACTIVATED, c.activate(issued.token))
            val view = c.view()
            assertEquals(ActivationPlan.PAID, view.plan)
            assertEquals(issued.expiresAt, view.expiresAt)
            assertTrue(view.paidActive)

            now = issued.expiresAt.minusSeconds(1)
            assertTrue("faltando 1 s ainda libera ($months m)", c.view().automationAllowed)
            now = issued.expiresAt
            assertFalse("no vencimento derruba ($months m)", c.view().automationAllowed)
            assertEquals(ActivationProblem.PAID_EXPIRED, c.view().problem)
        }

        // Renovação emitida antes de vencer: substitui o plano atual porque vence depois.
        now = t0
        val store = PaidSharedStore()
        val c = controller(store, PaidFakeClockStore())
        c.initialize()
        val first = keys.issuer(issuedAt = now).issuePaid(device, 1, null)
        assertEquals(ActivationResult.ACTIVATED, c.activate(first.token))
        now = t0.plus(Duration.ofDays(25))
        val renewed = keys.issuer(issuedAt = now).issuePaid(device, 1, first.expiresAt)
        assertTrue(renewed.expiresAt.isAfter(first.expiresAt))
        assertEquals(ActivationResult.ACTIVATED, c.activate(renewed.token))
        assertEquals(renewed.token, store.value)
        assertEquals(renewed.expiresAt, c.view().expiresAt)
    }

    // ---- vencimento com processo vivo e cache (emenda 3) ----

    @Test fun paidExpiringWhileProcessKeepsRunning_dropsAutomationWithoutRestart() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val token = paid()
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))
        now = expiryOf().minusSeconds(1)
        assertTrue("faltando 1 s ainda libera", c.view().automationAllowed)

        now = expiryOf()
        val view = c.view()
        assertFalse("no instante do vencimento o robô para", view.automationAllowed)
        assertFalse(view.activated)
        assertEquals(ActivationProblem.PAID_EXPIRED, view.problem)
        assertTrue(view.paidExpired)
        assertFalse(view.trialExpired)
        assertEquals(ActivationPlan.PAID, view.plan)
        assertEquals(expiryOf(), view.expiresAt)
        assertNotNull(view.deviceCode)
        assertEquals("nada é apagado", token, store.value)
    }

    @Test fun paidView_isCachedBeforeExpiry_butNeverStuckAfterIt() = runBlocking {
        val c = controller(PaidSharedStore())
        c.initialize()
        c.activate(paid())
        val first = c.view()
        now = now.plus(Duration.ofDays(10))
        assertSame("antes do vencimento a vista vem do cache", first, c.view())
        now = expiryOf().plusSeconds(1)
        val after = c.view()
        assertNotSame("depois do vencimento o cache não prende o plano válido", first, after)
        assertFalse(after.automationAllowed)
        assertEquals(ActivationProblem.PAID_EXPIRED, after.problem)
    }

    @Test fun storedPaidAlreadyExpiredAtStartup_isLockedButKeepsDeviceCodeAndExpiry() = runBlocking {
        val oldIssued = t0.minus(Duration.ofDays(40))
        val store = PaidSharedStore(paid(issuedAt = oldIssued, days = 30))
        val c = controller(store)
        c.initialize()
        val view = c.view()
        assertFalse(view.automationAllowed)
        assertEquals(ActivationProblem.PAID_EXPIRED, view.problem)
        assertTrue(view.paidExpired)
        assertEquals(oldIssued.plus(Duration.ofDays(30)), view.expiresAt)
        assertEquals(DeviceCode.format(device), view.deviceCode)
    }

    // ---- recusas ----

    @Test fun expiredPaidCode_isRefused_andNothingIsWritten() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        val expired = paid(issuedAt = t0.minus(Duration.ofDays(40)), days = 30)
        assertEquals(ActivationResult.PAID_EXPIRED, c.activate(expired))
        assertEquals(0, store.writes)
        assertNull(store.value)
        assertEquals("nem o relógio", 0, clockStore.writes)
        assertFalse(c.view().automationAllowed)
        assertNull(c.view().problem)
    }

    @Test fun expiredPaidCode_pastedWhileTrialOrPaidIsActive_keepsWhatWasActive() = runBlocking {
        val expired = paid(issuedAt = t0.minus(Duration.ofDays(40)), days = 30)

        val trialStore = PaidSharedStore()
        val cTrial = controller(trialStore)
        cTrial.initialize()
        val activeTrial = trial()
        cTrial.activate(activeTrial)
        assertEquals(ActivationResult.PAID_EXPIRED, cTrial.activate(expired))
        assertEquals(activeTrial, trialStore.value)
        assertTrue(cTrial.view().trialActive)

        val paidStore = PaidSharedStore()
        val cPaid = controller(paidStore)
        cPaid.initialize()
        val activePaid = paid()
        cPaid.activate(activePaid)
        assertEquals(ActivationResult.PAID_EXPIRED, cPaid.activate(expired))
        assertEquals(activePaid, paidStore.value)
        assertTrue(cPaid.view().paidActive)
    }

    @Test fun paidOfAnotherDevice_isWrongDevice_andNotStored() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, c.activate(paid(forDevice = otherDevice)))
        assertEquals(0, store.writes)
        assertNull(store.value)
        assertFalse(c.view().automationAllowed)
    }

    @Test fun storedPaidOfAnotherDevice_isLockedWithWrongDeviceProblem() = runBlocking {
        val c = controller(PaidSharedStore(paid(forDevice = otherDevice)))
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, c.view().problem)
    }

    @Test fun paidWithWrongStatusOrNoExpiry_isInvalid() = runBlocking {
        val future = t0.plus(Duration.ofDays(30))
        val tokens = listOf(
            keys.paidToken(device, t0, future, status = "past_due"),
            keys.paidToken(device, t0, future, status = "trialing"),
            keys.handSigned(keys.claims(device, "monthly", "active", null)),
        )
        for (token in tokens) {
            val store = PaidSharedStore()
            val c = controller(store)
            c.initialize()
            assertEquals(ActivationResult.INVALID_CODE, c.activate(token))
            assertEquals(0, store.writes)
            assertFalse(c.view().automationAllowed)
        }
    }

    // ---- tabela de quem substitui quem (item 3) ----

    @Test fun paidReplacesActiveAndExpiredTrial() = runBlocking {
        // Pago substitui teste ainda valendo.
        val store1 = PaidSharedStore()
        val c1 = controller(store1)
        c1.initialize()
        assertEquals(ActivationResult.ACTIVATED, c1.activate(trial(days = 7)))
        assertTrue(c1.view().trialActive)
        val paidCode = paid(days = 30)
        assertEquals(ActivationResult.ACTIVATED, c1.activate(paidCode))
        assertEquals(paidCode, store1.value)
        assertTrue(c1.view().paidActive)
        assertFalse(c1.view().trialActive)
        assertEquals(ActivationPlan.PAID, c1.view().plan)

        // Pago substitui teste já vencido.
        val store2 = PaidSharedStore()
        val c2 = controller(store2)
        c2.initialize()
        assertEquals(ActivationResult.ACTIVATED, c2.activate(trial(days = 7)))
        now = t0.plus(Duration.ofDays(10))
        assertTrue(c2.view().trialExpired)
        val paidAfter = paid(issuedAt = now, days = 30)
        assertEquals(ActivationResult.ACTIVATED, c2.activate(paidAfter))
        assertEquals(paidAfter, store2.value)
        assertTrue(c2.view().paidActive)
        assertNull(c2.view().problem)
    }

    @Test fun trialNeverReplacesPaid_whetherActiveOrExpired() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val paidCode = paid(days = 30)
        assertEquals(ActivationResult.ACTIVATED, c.activate(paidCode))
        val writes = store.writes

        // Teste válido por cima de pago ativo -> ALREADY_PAID.
        assertEquals(ActivationResult.ALREADY_PAID, c.activate(trial(days = 30)))
        // Nem teste vencido muda a resposta.
        assertEquals(
            ActivationResult.ALREADY_PAID,
            c.activate(trial(issuedAt = t0.minus(Duration.ofDays(10)), days = 7)),
        )
        assertEquals(writes, store.writes)
        assertEquals(paidCode, store.value)
        assertTrue(c.view().paidActive)

        // Agora o plano pago vence: teste continua recusado com ALREADY_PAID!
        now = expiryOf().plus(Duration.ofDays(2))
        assertTrue(c.view().paidExpired)
        assertEquals(ActivationResult.ALREADY_PAID, c.activate(trial(issuedAt = now, days = 7)))
        assertEquals(writes, store.writes)
        assertEquals(paidCode, store.value)
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.PAID_EXPIRED, c.view().problem)
    }

    @Test fun paidNeverReplacesPermanent_andPermanentReplacesPaid() = runBlocking {
        // Pago (válido ou vencido) por cima de permanente -> PAID_ALREADY_PERMANENT.
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val forever = permanent()
        assertEquals(ActivationResult.ACTIVATED, c.activate(forever))
        val writes = store.writes

        assertEquals(ActivationResult.PAID_ALREADY_PERMANENT, c.activate(paid()))
        assertEquals(
            ActivationResult.PAID_ALREADY_PERMANENT,
            c.activate(paid(issuedAt = t0.minus(Duration.ofDays(40)), days = 30)),
        )
        assertEquals(writes, store.writes)
        assertEquals(forever, store.value)
        assertTrue(c.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)

        // Permanente substitui pago ativo e pago vencido.
        val store2 = PaidSharedStore()
        val c2 = controller(store2)
        c2.initialize()
        c2.activate(paid(days = 30))
        assertEquals(ActivationResult.ACTIVATED, c2.activate(forever))
        assertEquals(forever, store2.value)
        assertEquals(ActivationPlan.LIFETIME, c2.view().plan)
        assertNull(c2.view().expiresAt)
        now = t0.plus(Duration.ofDays(500))
        assertTrue("permanente não depende do relógio", c2.view().automationAllowed)

        now = t0
        val store3 = PaidSharedStore()
        val c3 = controller(store3)
        c3.initialize()
        c3.activate(paid(days = 30))
        now = expiryOf().plus(Duration.ofDays(5))
        assertFalse(c3.view().automationAllowed)
        assertEquals(ActivationResult.ACTIVATED, c3.activate(forever))
        assertTrue(c3.view().automationAllowed)
        assertNull(c3.view().problem)
    }

    @Test fun paidOnTopOfPaid_acceptsOnlyLaterExpiry() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val first = paid(days = 30)
        assertEquals(ActivationResult.ACTIVATED, c.activate(first))

        val longer = paid(days = 90)
        assertEquals(ActivationResult.ACTIVATED, c.activate(longer))
        assertEquals(longer, store.value)
        assertEquals(expiryOf(days = 90), c.view().expiresAt)

        val writesAfterLonger = store.writes
        assertEquals("mais curto não substitui", ActivationResult.PAID_NOT_NEWER, c.activate(first))
        assertEquals("mesmo código não substitui", ActivationResult.PAID_NOT_NEWER, c.activate(longer))
        val sameExpiryOtherId = paid(days = 90)
        assertEquals("mesmo vencimento com outro licenseId não substitui", ActivationResult.PAID_NOT_NEWER, c.activate(sameExpiryOtherId))
        assertEquals(writesAfterLonger, store.writes)
        assertEquals(longer, store.value)
    }

    // ---- trava do relógio e teto (emendas 3, 4, 5, 6) ----

    @Test fun clockSetBack_doesNotGiveDaysBack_inMemoryOrAfterRestart() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        now = expiryOf().plus(Duration.ofHours(1))
        assertFalse(c.view().automationAllowed)
        c.checkpointClock()

        now = expiryOf().minus(Duration.ofDays(10))
        assertFalse("atrasar relógio em memória não devolve dias", c.view().automationAllowed)
        assertFalse(c.effectiveNow().isBefore(expiryOf()))

        val restarted = controller(store, clockStore)
        restarted.initialize()
        assertFalse("atrasar relógio após reinício não devolve dias", restarted.view().automationAllowed)
        assertEquals(ActivationProblem.PAID_EXPIRED, restarted.view().problem)
    }

    /** Como no aparelho: além da hora do celular, o tempo desde que ele ligou, que não muda quando a hora é ajustada. */
    private var uptimeMs = 0L

    private fun phone(store: ActivationStore, clockStore: ActivationClockStore) =
        ActivationController(store, keys.verifier, { device }, clockStore, clock = { now }, uptime = { uptimeMs })

    private fun pass(time: Duration) {
        now = now.plus(time)
        uptimeMs += time.toMillis()
    }

    @Test fun briefClockJump_pastPaidExpiry_comesBackWhenThePhoneClockIsFixed() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(paid(days = 180)))
        pass(Duration.ofHours(2))
        val real = now

        now = Instant.parse("2027-01-01T00:00:00Z")
        repeat(30) {
            assertFalse("com a data errada o plano aparece vencido", c.view().automationAllowed)
            pass(Duration.ofMinutes(10))
            c.checkpointClock()
        }
        now = real.plus(Duration.ofHours(5))
        assertTrue("data corrigida: o plano pago volta", c.view().automationAllowed)
        c.checkpointClock()
        assertEquals("a data errada não foi gravada", now, clockStore.value)

        // E continua valendo depois de o processo reiniciar, inclusive se foi ele que abriu com a data errada.
        now = Instant.parse("2027-01-01T00:00:00Z")
        val restarted = phone(store, clockStore)
        restarted.initialize()
        assertFalse(restarted.view().automationAllowed)
        now = real.plus(Duration.ofHours(6))
        assertTrue(restarted.view().automationAllowed)
    }

    @Test fun jumpThatStays_isAccepted_andSettingTheClockBackGivesNoDays() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        // Celular guardado por 31 dias: o plano venceu de verdade.
        pass(Duration.ofDays(31))
        repeat(37) {
            assertFalse(c.view().automationAllowed)
            c.checkpointClock()
            pass(Duration.ofMinutes(10))
        }
        c.checkpointClock()
        assertEquals(expiryOf(), clockStore.value)
        now = t0.plus(Duration.ofDays(5))
        assertFalse("atrasar o relógio não devolve dias", c.view().automationAllowed)
    }

    @Test fun dailyUse_recordsTheClockAtOnce_soSettingItBackAfterExpiryGivesNoDays() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        repeat(60) {
            pass(Duration.ofHours(12))
            c.checkpointClock()
        }
        assertEquals(expiryOf(), clockStore.value)
        now = t0.plus(Duration.ofDays(3))
        assertFalse(c.view().automationAllowed)
        val restarted = phone(store, clockStore)
        restarted.initialize()
        assertFalse(restarted.view().automationAllowed)
    }

    @Test fun savedClock_neverGoesPastActivePaidExpiry_soFutureJumpDoesNotPoisonRenewal() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        now = Instant.parse("2099-01-01T00:00:00Z")
        assertFalse(c.view().automationAllowed)
        c.checkpointClock()
        assertEquals("o teto é o vencimento do plano pago ativo", expiryOf(), clockStore.value)

        // Relógio volta ao normal e cliente renova por mais 30 dias além do teto: entra sem problema.
        now = expiryOf().plus(Duration.ofDays(1))
        val renewal = paid(issuedAt = now, days = 30)
        assertEquals(ActivationResult.ACTIVATED, c.activate(renewal))
        assertTrue(c.view().automationAllowed)
    }

    @Test fun maiorAgoraVisto2099_expiresPaid_butNeverTouchesPermanent() = runBlocking {
        val clockStore = PaidFakeClockStore(Instant.parse("2099-01-01T00:00:00Z"))
        val cPaid = controller(PaidSharedStore(), clockStore)
        cPaid.initialize()
        assertEquals(ActivationResult.PAID_EXPIRED, cPaid.activate(paid()))

        val cPerm = controller(PaidSharedStore(permanent()), clockStore)
        cPerm.initialize()
        assertTrue("permanente ignora relógio 2099", cPerm.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, cPerm.view().plan)
    }

    @Test fun permanentUnlocksWithPhoneClockIn2020_evenAfterAPaidPlanLeftItsClockMark() = runBlocking {
        // Regra dura do lote: o permanente nunca depende do relógio. Aqui o aparelho já viveu um plano pago (que
        // deixa o "maior instante visto" gravado) e o celular volta para 2020 (bateria tirada, relógio zerado).
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        now = expiryOf().plus(Duration.ofDays(3))
        c.checkpointClock()
        assertNotNull("o plano pago deixou o relógio gravado", clockStore.value)
        assertEquals(ActivationResult.ACTIVATED, c.activate(permanent()))

        now = Instant.parse("2020-01-01T00:00:00Z")
        val restarted = controller(store, clockStore)
        restarted.initialize()
        assertTrue("permanente libera com o relógio em 2020", restarted.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, restarted.view().plan)
        assertNull(restarted.view().problem)

        // E sem nenhum plano com prazo antes: mesmo resultado.
        val fresh = controller(PaidSharedStore(permanent()), PaidFakeClockStore())
        fresh.initialize()
        assertTrue(fresh.view().automationAllowed)
    }

    @Test fun view_neverTouchesDisk_andClockSurvivesDeactivate() = runBlocking {
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(paid(days = 30))
        val reads = store.reads
        val writes = store.writes
        val clockWrites = clockStore.writes
        repeat(2_000) {
            now = now.plusSeconds(60)
            c.view()
        }
        assertEquals(reads, store.reads)
        assertEquals(writes, store.writes)
        assertEquals("view nunca grava o relógio", clockWrites, clockStore.writes)

        c.checkpointClock()
        val saved = clockStore.value
        assertEquals(now, saved)
        c.deactivate()
        assertNull(store.value)
        assertEquals("deactivate não apaga o relógio", saved, clockStore.value)
    }

    // ---- E/S: relê o arquivo dentro do mutex (emenda 2) ----

    @Test fun readFailureOnPaste_refusesToWritePaid_andKeepsPermanentIntact() = runBlocking {
        val forever = permanent()
        val store = PaidSharedStore(forever)
        val c = controller(store)
        c.initialize()
        store.readFails = true
        assertEquals(ActivationResult.STORAGE, c.activate(paid()))
        store.readFails = false
        assertEquals(forever, store.value)
        assertEquals(0, store.writes)
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)
    }

    @Test fun staleState_paidLooksAtFileNotSnapshot() = runBlocking {
        val shared = PaidSharedStore()
        val first = controller(shared)
        first.initialize()
        val other = controller(shared)
        other.initialize()
        val forever = permanent()
        assertEquals(ActivationResult.ACTIVATED, other.activate(forever))
        assertEquals(ActivationResult.PAID_ALREADY_PERMANENT, first.activate(paid()))
        assertEquals(forever, shared.value)
    }

    @Test fun paidWriteFailure_isStorage_andKeepsPreviousPaidIntact() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val active = paid(days = 30)
        c.activate(active)
        store.writeFails = true
        assertEquals(ActivationResult.STORAGE, c.activate(paid(days = 90)))
        assertEquals(active, store.value)
        assertTrue(c.view().automationAllowed)
    }

    // ---- concorrência ----

    @Test fun paidAndPermanentRacing_permanentAlwaysWins() = runBlocking {
        repeat(25) {
            val store = PaidSharedStore()
            val c = controller(store)
            c.initialize()
            val forever = permanent()
            val paidCode = paid()
            val results = listOf(
                async(Dispatchers.Default) { c.activate(paidCode) },
                async(Dispatchers.Default) { c.activate(forever) },
            ).awaitAll()
            assertEquals(forever, store.value)
            assertEquals(ActivationPlan.LIFETIME, c.view().plan)
            assertEquals(ActivationResult.ACTIVATED, results[1])
            assertTrue(results[0] == ActivationResult.ACTIVATED || results[0] == ActivationResult.PAID_ALREADY_PERMANENT)
        }
    }

    @Test fun trialAndPaidRacing_paidAlwaysWins() = runBlocking {
        repeat(25) {
            val store = PaidSharedStore()
            val c = controller(store)
            c.initialize()
            val trialCode = trial()
            val paidCode = paid()
            val results = listOf(
                async(Dispatchers.Default) { c.activate(trialCode) },
                async(Dispatchers.Default) { c.activate(paidCode) },
            ).awaitAll()
            assertEquals(paidCode, store.value)
            assertEquals(ActivationPlan.PAID, c.view().plan)
            assertEquals(ActivationResult.ACTIVATED, results[1])
            assertTrue(results[0] == ActivationResult.ACTIVATED || results[0] == ActivationResult.ALREADY_PAID)
        }
    }

    @Test fun samePaidPastedConcurrently_activatesExactlyOnce() = runBlocking {
        val store = PaidSharedStore()
        val c = controller(store)
        c.initialize()
        val token = paid()
        val results = (0 until 20).map { async(Dispatchers.Default) { c.activate(token) } }.awaitAll()
        assertEquals(1, results.count { it == ActivationResult.ACTIVATED })
        assertEquals(19, results.count { it == ActivationResult.PAID_NOT_NEWER })
        assertEquals(1, store.writes)
        assertTrue(c.view().automationAllowed)
    }

    @Test fun unconfirmedFutureJumpWithinWindow_marksClockJumpPending_andClearsAfterConfirmOrCorrection() = runBlocking {
        uptimeMs = 0L
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(paid(days = 30)))
        val cachedActive = c.view()
        assertTrue(cachedActive.paidActive)
        assertFalse(cachedActive.clockJumpPending)

        // Salto de +26 dias entra na janela de 5 dias ainda antes do vencimento (cache hit).
        now = t0.plus(Duration.ofDays(26))
        val jumpedView = c.view()
        assertTrue(jumpedView.paidActive)
        assertTrue("salto futuro não confirmado deve sinalizar clockJumpPending no cache hit", jumpedView.clockJumpPending)
        assertNotSame(cachedActive, jumpedView)

        // Corrigindo o relógio antes da confirmação, volta ao retrato cacheado sem salto pendente.
        now = t0.plus(Duration.ofHours(1))
        val correctedView = c.view()
        assertFalse(correctedView.clockJumpPending)
        assertSame(cachedActive, correctedView)

        // Novo salto mantido por 6h de uptime confirma e limpa clockJumpPending.
        now = t0.plus(Duration.ofDays(26))
        assertTrue(c.view().clockJumpPending)
        pass(Duration.ofHours(6))
        val confirmedView = c.view()
        assertTrue(confirmedView.paidActive)
        assertFalse(confirmedView.clockJumpPending)
        c.checkpointClock()
        assertEquals(now, clockStore.value)

        // Sem cache (processo novo abrindo com salto futuro): também sinaliza clockJumpPending e limpa ao corrigir.
        val futureClockStore = PaidFakeClockStore(t0)
        now = t0.plus(Duration.ofDays(26))
        val restarted = phone(store, futureClockStore)
        restarted.initialize()
        assertTrue(restarted.view().clockJumpPending)
        now = t0.plus(Duration.ofHours(1))
        val restartedCorrected = restarted.view()
        assertFalse(restartedCorrected.clockJumpPending)
        assertSame(restartedCorrected, restarted.view())
    }

    @Test fun activatePaidBeforeInitialize_loadsClockAndRefusesExpiredPaid() = runBlocking {
        val expiredClock = t0.plus(Duration.ofDays(40))
        val store = PaidSharedStore()
        val clockStore = PaidFakeClockStore(expiredClock)
        val c = controller(store, clockStore)

        assertEquals(ActivationResult.PAID_EXPIRED, c.activate(paid(issuedAt = t0, days = 30)))
        assertEquals(0, store.writes)
        assertEquals(0, clockStore.writes)
        assertEquals(expiredClock, clockStore.value)
        assertNull(store.value)
    }

    private class JumpTrackingClockStore(
        @Volatile var value: Instant? = null,
        @Volatile var pendingJump: PendingClockJump? = null,
    ) : ActivationClockStore {
        @Volatile var writes = 0
        @Volatile var jumpWrites = 0

        @Synchronized override fun read(): Instant? = value

        @Synchronized override fun write(value: Instant) {
            writes++
            this.value = value
        }

        @Synchronized override fun readPendingJump(): PendingClockJump? = pendingJump

        @Synchronized override fun writePendingJump(jump: PendingClockJump?) {
            jumpWrites++
            pendingJump = jump
        }
    }

    @Test fun pendingJump_accumulatesUptimeAcrossProcessRestartsInSameBoot_andClearsAfterConfirmOrFix() = runBlocking {
        uptimeMs = 1_000L
        val store = PaidSharedStore()
        val clockStore = JumpTrackingClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(paid(days = 180)))
        pass(Duration.ofHours(1))
        val start = now
        c.checkpointClock()

        now = Instant.parse("2027-01-01T00:00:00Z")
        assertFalse(c.view().automationAllowed)
        assertTrue(c.view().clockJumpPending)
        assertEquals("view nunca persiste salto pendente", 0, clockStore.jumpWrites)

        c.checkpointClock()
        assertNotNull(clockStore.pendingJump)
        assertEquals(1, clockStore.jumpWrites)
        assertEquals(start, clockStore.value)

        pass(Duration.ofHours(3))
        c.checkpointClock()
        assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

        // Reinício no mesmo boot: mantém os 3h já acumulados e confirma após mais 3h.
        val restarted = phone(store, clockStore)
        restarted.initialize()
        assertFalse(restarted.view().automationAllowed)
        assertTrue(restarted.view().clockJumpPending)

        pass(Duration.ofHours(2))
        restarted.checkpointClock()
        assertTrue("5h ainda não confirma", restarted.view().clockJumpPending)
        assertEquals(start, clockStore.value)

        pass(Duration.ofHours(1))
        assertFalse("6h totais confirma o salto", restarted.view().clockJumpPending)
        restarted.checkpointClock()
        assertEquals(expiryOf(days = 180), clockStore.value)
        assertNull(clockStore.pendingJump)

        // Se o relógio for corrigido antes das 6h após reinício, o plano volta e limpa o salto salvo.
        now = t0
        uptimeMs = 10_000L
        val store2 = PaidSharedStore()
        val clockStore2 = JumpTrackingClockStore()
        val c2 = phone(store2, clockStore2)
        c2.initialize()
        assertEquals(ActivationResult.ACTIVATED, c2.activate(paid(days = 180)))
        pass(Duration.ofHours(1))
        val real = now
        now = Instant.parse("2027-01-01T00:00:00Z")
        c2.checkpointClock()
        pass(Duration.ofHours(3))
        c2.checkpointClock()
        assertNotNull(clockStore2.pendingJump)

        now = real.plus(Duration.ofHours(4))
        val fixed = phone(store2, clockStore2)
        fixed.initialize()
        assertTrue(fixed.view().automationAllowed)
        assertTrue(fixed.view().paidActive)
        assertFalse(fixed.view().clockJumpPending)
        assertNull(clockStore2.pendingJump)
    }

    @Test fun pendingJump_acrossReboot_reanchorsKeepingAccumulatedWhenClockStillAhead_andResetsWhenClockMovedBack() = runBlocking {
        uptimeMs = Duration.ofHours(10).toMillis()
        val store = PaidSharedStore()
        val clockStore = JumpTrackingClockStore()
        val c = phone(store, clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(paid(days = 180)))
        now = Instant.parse("2027-01-01T00:00:00Z")
        c.checkpointClock()
        pass(Duration.ofHours(3))
        c.checkpointClock()
        assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)

        // Reboot com relógio ainda adiantado: reancora preservando os 3h acumulados.
        uptimeMs = Duration.ofMinutes(1).toMillis()
        now = now.plus(Duration.ofMinutes(5))
        val afterReboot = phone(store, clockStore)
        afterReboot.initialize()
        assertTrue(afterReboot.view().clockJumpPending)
        assertEquals(Duration.ofHours(3).toMillis(), clockStore.pendingJump?.accumulatedUptimeMs)
        assertEquals(Duration.ofMinutes(1).toMillis(), clockStore.pendingJump?.uptimeMs)

        pass(Duration.ofHours(2))
        assertTrue("5h ainda não confirma", afterReboot.view().clockJumpPending)
        pass(Duration.ofHours(1))
        assertFalse("6h confirma após reboot", afterReboot.view().clockJumpPending)
        afterReboot.checkpointClock()
        assertEquals(expiryOf(days = 180), clockStore.value)
        assertNull(clockStore.pendingJump)

        // Reboot com relógio recuado em relação à âncora do salto (mas ainda > 24h à frente): zera o acumulado.
        now = t0
        uptimeMs = Duration.ofHours(10).toMillis()
        val store2 = PaidSharedStore()
        val clockStore2 = JumpTrackingClockStore()
        val c2 = phone(store2, clockStore2)
        c2.initialize()
        assertEquals(ActivationResult.ACTIVATED, c2.activate(paid(days = 180)))
        now = Instant.parse("2028-01-01T00:00:00Z")
        c2.checkpointClock()
        pass(Duration.ofHours(3))
        c2.checkpointClock()
        assertEquals(Duration.ofHours(3).toMillis(), clockStore2.pendingJump?.accumulatedUptimeMs)

        uptimeMs = Duration.ofMinutes(1).toMillis()
        now = Instant.parse("2027-01-01T00:00:00Z")
        val afterReboot2 = phone(store2, clockStore2)
        afterReboot2.initialize()
        assertEquals(0L, clockStore2.pendingJump?.accumulatedUptimeMs)
        pass(Duration.ofHours(4))
        assertTrue("acumulado foi zerado, então 4h não bastam", afterReboot2.view().clockJumpPending)
    }
}
