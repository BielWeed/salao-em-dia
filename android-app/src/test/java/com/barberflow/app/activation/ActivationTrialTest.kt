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
private class SharedStore(var value: String? = null) : ActivationStore {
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
private class FakeClockStore(@Volatile var value: Instant? = null) : ActivationClockStore {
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

/** Teste grátis no controller (desenho 19/12/2026, emendas 1 a 7): tudo com relógio e disco falsos, nada de espera real. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationTrialTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val otherDevice = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")

    private val t0 = Instant.parse("2026-12-19T12:00:00Z")
    private var now = t0

    @Before fun setUp() {
        keys = TestKeys(temporary.newFolder("vault"))
        now = t0
    }

    private fun controller(
        store: ActivationStore,
        clockStore: ActivationClockStore = FakeClockStore(),
        id: () -> UUID? = { device },
    ) = ActivationController(store, keys.verifier, id, clockStore) { now }

    private fun permanent(forDevice: UUID = device) = keys.issuer().issue(forDevice)

    private fun trial(
        issuedAt: Instant = now,
        days: Long = 7,
        forDevice: UUID = device,
        licenseId: UUID = UUID.randomUUID(),
    ) = keys.trialToken(forDevice, issuedAt, issuedAt.plus(Duration.ofDays(days)), licenseId)

    private fun expiryOf(issuedAt: Instant = t0, days: Long = 7): Instant = issuedAt.plus(Duration.ofDays(days))

    // ---- caminho feliz ----

    @Test fun validTrial_unlocks_exposesPlanAndExpiry_andSurvivesRestart() = runBlocking {
        val store = SharedStore()
        val licenseId = UUID.randomUUID()
        val c = controller(store)
        c.initialize()
        val token = trial(licenseId = licenseId)
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))
        val view = c.view()
        assertTrue(view.automationAllowed)
        assertTrue(view.activated)
        assertTrue(view.trialActive)
        assertFalse(view.trialExpired)
        assertEquals(ActivationPlan.TRIAL, view.plan)
        assertEquals(expiryOf(), view.trialExpiresAt)
        assertEquals(licenseId, view.trialLicenseId)
        assertNull(view.problem)
        assertEquals(token, store.value)

        val restarted = controller(store)
        assertFalse(restarted.view().automationAllowed)
        restarted.initialize()
        assertTrue(restarted.view().automationAllowed)
        assertEquals(ActivationPlan.TRIAL, restarted.view().plan)
    }

    @Test fun permanentView_keepsPlanLifetime_andNoTrialFields() = runBlocking {
        val c = controller(SharedStore())
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(permanent()))
        val view = c.view()
        assertTrue(view.automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, view.plan)
        assertFalse(view.trialActive)
        assertNull(view.trialExpiresAt)
        assertNull(view.trialLicenseId)
    }

    // ---- o teste vence COM o processo vivo (emenda 3) ----

    @Test fun trialExpiringWhileProcessKeepsRunning_dropsAutomationWithoutRestart() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val token = trial()
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))
        now = expiryOf().minusSeconds(1)
        assertTrue("faltando 1 s ainda libera", c.view().automationAllowed)

        now = expiryOf()
        val view = c.view()
        assertFalse("no instante do vencimento o robô para", view.automationAllowed)
        assertFalse(view.activated)
        assertEquals(ActivationProblem.TRIAL_EXPIRED, view.problem)
        assertTrue(view.trialExpired)
        assertEquals(ActivationPlan.TRIAL, view.plan)
        assertEquals(expiryOf(), view.trialExpiresAt)
        assertNotNull(view.deviceCode)
        assertEquals("nada é apagado", token, store.value)
    }

    @Test fun trialView_isCachedBeforeExpiry_butNeverStuckAfterIt() = runBlocking {
        val c = controller(SharedStore())
        c.initialize()
        c.activate(trial())
        val first = c.view()
        now = now.plus(Duration.ofDays(3))
        assertSame("antes do vencimento a vista vem do cache", first, c.view())
        now = expiryOf().plusSeconds(1)
        val after = c.view()
        assertNotSame("depois do vencimento o cache não prende o teste válido", first, after)
        assertFalse(after.automationAllowed)
    }

    @Test fun storedTrialAlreadyExpiredAtStartup_isLockedButKeepsDeviceCode() = runBlocking {
        val store = SharedStore(trial(issuedAt = t0.minus(Duration.ofDays(10))))
        val c = controller(store)
        c.initialize()
        val view = c.view()
        assertFalse(view.automationAllowed)
        assertEquals(ActivationProblem.TRIAL_EXPIRED, view.problem)
        assertEquals(DeviceCode.format(device), view.deviceCode)
    }

    // ---- relógio: atrasar não devolve dias (emendas 3, 4, 6) ----

    @Test fun clockSetBack_doesNotGiveDaysBack() = runBlocking {
        val c = controller(SharedStore())
        c.initialize()
        c.activate(trial())
        now = expiryOf().plus(Duration.ofHours(1))
        assertFalse(c.view().automationAllowed)
        now = expiryOf().minus(Duration.ofDays(3)) // o celular atrasou o relógio
        assertFalse("atrasar o relógio não ressuscita o teste", c.view().automationAllowed)
        assertFalse(c.effectiveNow().isBefore(expiryOf()))
    }

    @Test fun clockSetBack_afterRestart_isRememberedByTheClockFile() = runBlocking {
        val store = SharedStore()
        val clockStore = FakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(trial())
        now = expiryOf().plus(Duration.ofHours(1))
        assertFalse(c.view().automationAllowed)
        c.checkpointClock() // a rodada do vigia grava

        now = expiryOf().minus(Duration.ofDays(3))
        val restarted = controller(store, clockStore)
        restarted.initialize()
        assertFalse("processo novo, relógio atrasado: continua vencido", restarted.view().automationAllowed)
    }

    @Test fun withoutTheClockFile_theLimitIsThePhoneClock_documentedAndAccepted() = runBlocking {
        // O código do app é público: apagar o arquivo do relógio (só com acesso ao armazenamento do app) volta ao
        // relógio do celular. É o limite aceito pelo desenho ("não fazer mais que isso"); este teste o torna explícito.
        val store = SharedStore()
        val c = controller(store, FakeClockStore())
        c.initialize()
        c.activate(trial())
        now = expiryOf().plus(Duration.ofHours(1))
        assertFalse(c.view().automationAllowed)
        now = expiryOf().minus(Duration.ofDays(3))
        val restartedWithoutFile = controller(store, FakeClockStore())
        restartedWithoutFile.initialize()
        assertTrue(restartedWithoutFile.view().automationAllowed)
    }

    @Test fun issuedAtAFewHoursAhead_pcWithClockAhead_isAccepted() = runBlocking {
        val c = controller(SharedStore())
        c.initialize()
        val ahead = t0.plus(Duration.ofHours(6))
        assertEquals(ActivationResult.ACTIVATED, c.activate(trial(issuedAt = ahead)))
        assertTrue(c.view().automationAllowed)
        assertEquals(expiryOf(ahead), c.view().trialExpiresAt)
    }

    // ---- recusas ----

    @Test fun trialOfAnotherDevice_isWrongDevice_andNotStored() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, c.activate(trial(forDevice = otherDevice)))
        assertEquals(0, store.writes)
        assertNull(store.value)
        assertFalse(c.view().automationAllowed)
    }

    @Test fun storedTrialOfAnotherDevice_isLockedWithWrongDeviceProblem() = runBlocking {
        val c = controller(SharedStore(trial(forDevice = otherDevice)))
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, c.view().problem)
    }

    @Test fun expiredTrialCode_isRefused_andNothingIsWritten() = runBlocking {
        val store = SharedStore()
        val clockStore = FakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        val expired = trial(issuedAt = t0.minus(Duration.ofDays(8)))
        assertEquals(ActivationResult.TRIAL_EXPIRED, c.activate(expired))
        assertEquals(0, store.writes)
        assertNull(store.value)
        assertEquals("nem o relógio", 0, clockStore.writes)
        assertFalse(c.view().automationAllowed)
        assertNull(c.view().problem)
    }

    @Test fun expiredTrialCode_pastedWhileTrialIsActive_keepsTheActiveOne() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val active = trial()
        c.activate(active)
        assertEquals(ActivationResult.TRIAL_EXPIRED, c.activate(trial(issuedAt = t0.minus(Duration.ofDays(9)))))
        assertEquals(active, store.value)
        assertTrue(c.view().automationAllowed)
    }

    @Test fun trialWithWrongStatusOrNoExpiry_isInvalid() = runBlocking {
        val future = t0.plus(Duration.ofDays(30))
        val tokens = listOf(
            keys.trialToken(device, t0, future, status = "active"),
            keys.trialToken(device, t0, future, status = "past_due"),
            keys.handSigned(keys.claims(device, "trial", "trialing", null)),
        )
        for (token in tokens) {
            val store = SharedStore()
            val c = controller(store)
            c.initialize()
            assertEquals(ActivationResult.INVALID_CODE, c.activate(token))
            assertEquals(0, store.writes)
            assertFalse(c.view().automationAllowed)
        }
    }

    // ---- teste x teste ----

    @Test fun trialOnTopOfTrial_acceptsOnlyAnExtension() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val first = trial()
        assertEquals(ActivationResult.ACTIVATED, c.activate(first))

        now = t0.plus(Duration.ofDays(1))
        val longer = trial(issuedAt = now) // vence um dia depois do primeiro
        assertEquals(ActivationResult.ACTIVATED, c.activate(longer))
        assertEquals(longer, store.value)
        assertEquals(expiryOf(now), c.view().trialExpiresAt)

        val writesAfterExtension = store.writes
        assertEquals("o primeiro, que vence antes, não volta", ActivationResult.TRIAL_NOT_NEWER, c.activate(first))
        assertEquals("o mesmo código de novo é só recusado", ActivationResult.TRIAL_NOT_NEWER, c.activate(longer))
        val sameExpiryOtherId = trial(issuedAt = now) // mesmo vencimento, outra licença
        assertEquals(ActivationResult.TRIAL_NOT_NEWER, c.activate(sameExpiryOtherId))
        assertEquals(writesAfterExtension, store.writes)
        assertEquals(longer, store.value)
    }

    // ---- teste x permanente (o bem maior) ----

    @Test fun trialNeverReplacesAnActivePermanent() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val forever = permanent()
        assertEquals(ActivationResult.ACTIVATED, c.activate(forever))
        val writes = store.writes

        assertEquals(ActivationResult.ALREADY_PERMANENT, c.activate(trial()))
        assertEquals("nem um teste vencido substitui nem muda a resposta", ActivationResult.ALREADY_PERMANENT,
            c.activate(trial(issuedAt = t0.minus(Duration.ofDays(9)))))
        assertEquals(forever, store.value)
        assertEquals(writes, store.writes)
        assertTrue(c.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)
    }

    @Test fun trialAfterRestart_alsoNeverReplacesAPermanentOnDisk() = runBlocking {
        val store = SharedStore(permanent())
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.ALREADY_PERMANENT, c.activate(trial()))
        assertEquals(0, store.writes)
    }

    @Test fun permanentReplacesAnActiveTrial() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        c.activate(trial())
        val forever = permanent()
        assertEquals(ActivationResult.ACTIVATED, c.activate(forever))
        assertEquals(forever, store.value)
        val view = c.view()
        assertEquals(ActivationPlan.LIFETIME, view.plan)
        assertNull(view.trialExpiresAt)
        assertTrue(view.automationAllowed)
        now = t0.plus(Duration.ofDays(400))
        assertTrue("o permanente não depende do relógio", c.view().automationAllowed)
    }

    @Test fun permanentReplacesAnExpiredTrial_dataAndRobotComeBack() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        c.activate(trial())
        now = expiryOf().plus(Duration.ofDays(2))
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationResult.ACTIVATED, c.activate(permanent()))
        assertTrue(c.view().automationAllowed)
        assertNull(c.view().problem)
    }

    // ---- E/S: o arquivo é relido dentro do mutex (emenda 2) ----

    @Test fun readFailureOnPaste_refusesToWriteTrial_andThePermanentStaysIntact() = runBlocking {
        val forever = permanent()
        val store = SharedStore(forever)
        val c = controller(store)
        c.initialize()
        store.readFails = true // o disco falha só agora, na hora de colar
        assertEquals(ActivationResult.STORAGE, c.activate(trial()))
        store.readFails = false
        assertEquals(forever, store.value)
        assertEquals(0, store.writes)
        assertTrue(c.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)
    }

    @Test fun readFailureAtStartup_thenPastingTrial_neverOverwritesWhatIsOnDisk() = runBlocking {
        val forever = permanent()
        val store = SharedStore(forever).apply { readFails = true }
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        // O app acha que não há nada guardado, mas há um permanente que não deu para ler: o teste NÃO o cobre.
        assertEquals(ActivationResult.STORAGE, c.activate(trial()))
        store.readFails = false
        assertEquals(forever, store.value)
        assertEquals(0, store.writes)
        // e o permanente, que não precisa da leitura, ainda pode ser colado
        assertEquals(ActivationResult.ACTIVATED, c.activate(permanent()))
    }

    @Test fun staleState_theTrialLooksAtTheFileNotAtTheSnapshot() = runBlocking {
        val shared = SharedStore()
        val first = controller(shared)
        first.initialize() // enxerga "nada guardado"
        val other = controller(shared)
        other.initialize()
        val forever = permanent()
        assertEquals(ActivationResult.ACTIVATED, other.activate(forever)) // o arquivo muda por baixo do primeiro
        assertEquals(ActivationResult.ALREADY_PERMANENT, first.activate(trial()))
        assertEquals(forever, shared.value)
    }

    @Test fun trialWriteFailure_isStorage_andKeepsWhatWasThere() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val active = trial()
        c.activate(active)
        store.writeFails = true
        now = t0.plus(Duration.ofDays(1))
        assertEquals(ActivationResult.STORAGE, c.activate(trial(issuedAt = now)))
        assertEquals(active, store.value)
        assertTrue(c.view().automationAllowed)
    }

    // ---- o arquivo do relógio (emendas 3, 4, 5) ----

    @Test fun maiorAgoraVisto2099_permanentStillUnlocks_andNothingReadsItForThePermanent() = runBlocking {
        val clockStore = FakeClockStore(Instant.parse("2099-01-01T00:00:00Z"))
        val c = controller(SharedStore(permanent()), clockStore)
        c.initialize()
        assertTrue("o permanente ignora o relógio guardado", c.view().automationAllowed)
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)

        // E um permanente colado com o relógio guardado em 2099 também libera.
        val fresh = controller(SharedStore(), clockStore)
        fresh.initialize()
        assertEquals(ActivationResult.ACTIVATED, fresh.activate(permanent()))
        assertTrue(fresh.view().automationAllowed)
    }

    @Test fun realGeneratorTrialToken_activatesAndEndsAtTheGeneratorExpiry() = runBlocking {
        // Contrato com o gerador do PC (license-tool `issueTrial`), não só com o token montado no teste.
        val issued = keys.issuer(issuedAt = now).issueTrial(device, 7)
        val c = controller(SharedStore(), FakeClockStore())
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(issued.token))
        assertEquals(ActivationPlan.TRIAL, c.view().plan)
        assertEquals(issued.expiresAt, c.view().trialExpiresAt)
        now = issued.expiresAt.minusSeconds(1)
        assertTrue(c.view().automationAllowed)
        now = issued.expiresAt
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.TRIAL_EXPIRED, c.view().problem)
    }

    @Test fun phoneClockBeforeThePermanentWasIssued_permanentStillUnlocks() = runBlocking {
        // Celular com a data em 2020 (bateria tirada, relógio zerado): o permanente usa o relógio fixo e libera.
        val issued = permanent()
        now = Instant.parse("2020-01-01T00:00:00Z")
        val c = controller(SharedStore(issued), FakeClockStore())
        c.initialize()
        assertTrue(c.view().automationAllowed)
        val fresh = controller(SharedStore(), FakeClockStore())
        fresh.initialize()
        assertEquals(ActivationResult.ACTIVATED, fresh.activate(issued))
        assertTrue(fresh.view().automationAllowed)
    }

    @Test fun maiorAgoraVisto2099_makesAnyTrialExpired_butNeverTouchesAPermanent() = runBlocking {
        val clockStore = FakeClockStore(Instant.parse("2099-01-01T00:00:00Z"))
        val c = controller(SharedStore(), clockStore)
        c.initialize()
        assertEquals(ActivationResult.TRIAL_EXPIRED, c.activate(trial()))
    }

    @Test fun savedClock_neverGoesPastTheActiveTrialExpiry() = runBlocking {
        val clockStore = FakeClockStore()
        val c = controller(SharedStore(), clockStore)
        c.initialize()
        c.activate(trial())
        now = Instant.parse("2099-01-01T00:00:00Z") // o relógio do celular pulou para o futuro
        assertFalse(c.view().automationAllowed)
        c.checkpointClock()
        assertEquals("o teto é o vencimento do teste", expiryOf(), clockStore.value)
    }

    @Test fun view_neverTouchesTheDisk_noReadNoWriteNoClockWrite() = runBlocking {
        val store = SharedStore()
        val clockStore = FakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(trial())
        val reads = store.reads
        val writes = store.writes
        val clockWrites = clockStore.writes
        repeat(5_000) {
            now = now.plusSeconds(60)
            c.view()
        }
        assertEquals(reads, store.reads)
        assertEquals(writes, store.writes)
        assertEquals("a vista não grava o relógio: quem grava é o vigia", clockWrites, clockStore.writes)
    }

    @Test fun checkpointClock_writesOnlyWhenTheValueChanged() = runBlocking {
        val clockStore = FakeClockStore()
        val c = controller(SharedStore(), clockStore)
        c.initialize()
        c.activate(trial())
        assertEquals("ativar grava o relógio uma vez", t0, clockStore.value)
        val afterActivation = clockStore.writes

        c.checkpointClock()
        assertEquals("nada mudou", afterActivation, clockStore.writes)

        now = now.plus(Duration.ofMinutes(10))
        c.view()
        c.checkpointClock()
        assertEquals(afterActivation + 1, clockStore.writes)
        assertEquals(now, clockStore.value)
        c.checkpointClock()
        assertEquals(afterActivation + 1, clockStore.writes)
    }

    @Test fun checkpointClock_withNoTrialStored_writesNothing() = runBlocking {
        val clockStore = FakeClockStore()
        val c = controller(SharedStore(permanent()), clockStore)
        c.initialize()
        now = now.plus(Duration.ofDays(1))
        c.view()
        c.checkpointClock()
        assertEquals(0, clockStore.writes)
        assertNull(clockStore.value)
    }

    @Test fun clockFile_survivesDeactivate() = runBlocking {
        val store = SharedStore()
        val clockStore = FakeClockStore()
        val c = controller(store, clockStore)
        c.initialize()
        c.activate(trial())
        now = now.plus(Duration.ofHours(5))
        c.view()
        c.checkpointClock()
        val saved = clockStore.value
        assertEquals(now, saved)
        c.deactivate()
        assertNull(store.value)
        assertEquals("sair/apagar o código não apaga o relógio", saved, clockStore.value)
    }

    @Test fun unreadableOrUnwritableClockFile_neverBreaksActivation() = runBlocking {
        val clockStore = FakeClockStore().apply { readFails = true; writeFails = true }
        val c = controller(SharedStore(), clockStore)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate(trial()))
        assertTrue(c.view().automationAllowed)
        c.checkpointClock() // nunca lança
        assertTrue(c.view().automationAllowed)
    }

    // ---- concorrência ----

    @Test fun trialAndPermanentRacing_theFinalStateIsAlwaysThePermanent() = runBlocking {
        repeat(25) {
            val store = SharedStore()
            val c = controller(store)
            c.initialize()
            val forever = permanent()
            val trialCode = trial()
            val results = listOf(
                async(Dispatchers.Default) { c.activate(trialCode) },
                async(Dispatchers.Default) { c.activate(forever) },
            ).awaitAll()
            assertEquals(forever, store.value)
            assertTrue(c.view().automationAllowed)
            assertEquals(ActivationPlan.LIFETIME, c.view().plan)
            assertEquals(ActivationResult.ACTIVATED, results[1])
            assertTrue(results[0] == ActivationResult.ACTIVATED || results[0] == ActivationResult.ALREADY_PERMANENT)
        }
    }

    @Test fun theSameTrialPastedConcurrently_activatesExactlyOnce() = runBlocking {
        val store = SharedStore()
        val c = controller(store)
        c.initialize()
        val token = trial()
        val results = (0 until 20).map { async(Dispatchers.Default) { c.activate(token) } }.awaitAll()
        assertEquals(1, results.count { it == ActivationResult.ACTIVATED })
        assertEquals(19, results.count { it == ActivationResult.TRIAL_NOT_NEWER })
        assertEquals(1, store.writes)
        assertTrue(c.view().automationAllowed)
    }

    @Test fun activateBeforeInitialize_loadsClockBeforeValidatingAndNeverErasesClockFile() = runBlocking {
        // 1) Relógio atrasado antes de initialize(): teste já vencido pelo arquivo do relógio é recusado.
        val futureClock = t0.plus(Duration.ofDays(10))
        val expiredStore = SharedStore()
        val expiredClockStore = FakeClockStore(futureClock)
        val cExpired = controller(expiredStore, expiredClockStore)
        assertEquals(ActivationResult.TRIAL_EXPIRED, cExpired.activate(trial(issuedAt = t0, days = 7)))
        assertEquals(0, expiredStore.writes)
        assertEquals(0, expiredClockStore.writes)
        assertEquals(futureClock, expiredClockStore.value)

        // 2) Teste ainda válido com relógio atrasado: ativa sem retroceder seen nem sobrescrever o arquivo do relógio.
        val seenBefore = t0.plus(Duration.ofDays(2))
        val activeStore = SharedStore()
        val activeClockStore = FakeClockStore(seenBefore)
        val cActive = controller(activeStore, activeClockStore)
        assertEquals(ActivationResult.ACTIVATED, cActive.activate(trial(issuedAt = t0, days = 7)))
        assertEquals(seenBefore, cActive.effectiveNow())
        assertEquals(0, activeClockStore.writes)
        assertEquals(seenBefore, activeClockStore.value)
        cActive.initialize() // já inicializado: não perde o seen carregado
        assertEquals(seenBefore, cActive.effectiveNow())

        // 3) Permanente ativado antes de initialize() também carrega o relógio antes de marcar initialized = true.
        val permStore = SharedStore()
        val permClockStore = FakeClockStore(futureClock)
        val cPerm = controller(permStore, permClockStore)
        assertEquals(ActivationResult.ACTIVATED, cPerm.activate(permanent()))
        cPerm.deactivate()
        assertEquals(ActivationResult.TRIAL_EXPIRED, cPerm.activate(trial(issuedAt = t0, days = 7)))
        assertEquals(futureClock, permClockStore.value)
    }

    @Test fun activateAfterTransientClockReadFailure_reloadsClockAndRefusesExpiredTrial() = runBlocking {
        val futureClock = t0.plus(Duration.ofDays(10))

        // 1) initialize() saudável para store, mas clockStore.read() falhou transitoriamente (persistedSeen == 0L).
        val store1 = SharedStore()
        val clockStore1 = FakeClockStore(futureClock).apply { readFails = true }
        val c1 = controller(store1, clockStore1)
        c1.initialize()
        clockStore1.readFails = false
        assertEquals(ActivationResult.TRIAL_EXPIRED, c1.activate(trial(issuedAt = t0, days = 7)))
        assertEquals(0, store1.writes)
        assertEquals(0, clockStore1.writes)
        assertEquals(futureClock, clockStore1.value)

        // 2) initialize() com falha transitória em store.read() (storageProblem == true) e clockStore.read().
        val store2 = SharedStore().apply { readFails = true }
        val clockStore2 = FakeClockStore(futureClock).apply { readFails = true }
        val c2 = controller(store2, clockStore2)
        c2.initialize()
        assertEquals(ActivationProblem.STORAGE, c2.view().problem)
        store2.readFails = false
        clockStore2.readFails = false
        assertEquals(ActivationResult.TRIAL_EXPIRED, c2.activate(trial(issuedAt = t0, days = 7)))
        assertEquals(0, store2.writes)
        assertEquals(0, clockStore2.writes)
        assertEquals(futureClock, clockStore2.value)
    }
}
