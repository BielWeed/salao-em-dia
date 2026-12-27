package com.barberflow.app.activation

import com.barberflow.licensing.DeviceCode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Memória no lugar do arquivo; cada falha é ligada por teste. */
private class FakeStore(var value: String? = null) : ActivationStore {
    var readFails = false
    var writeFails = false
    var clearFails = false
    var reads = 0
    var writes = 0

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

    @Synchronized override fun clear() {
        if (clearFails) throw ActivationStorageException()
        value = null
    }
}

// LicenseVerifier usa org.json, que no JVM de teste só existe sob Robolectric.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val otherDevice = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")

    @Before fun setUp() {
        keys = TestKeys(temporary.newFolder("vault"))
    }

    private fun controller(store: ActivationStore, id: () -> UUID? = { device }) =
        ActivationController(store, keys.verifier, id)

    private fun validToken(forDevice: UUID = device) = keys.issuer().issue(forDevice)

    // ---- caminho feliz e reinício ----

    @Test fun beforeInitialize_isNotInitializedAndLocked() {
        val view = controller(FakeStore(validToken())).view()
        assertFalse(view.initialized)
        assertFalse(view.automationAllowed)
    }

    @Test fun noCode_isLocked() = runBlocking {
        val c = controller(FakeStore())
        c.initialize()
        val view = c.view()
        assertTrue(view.initialized)
        assertFalse(view.activated)
        assertFalse(view.automationAllowed)
        assertNull(view.problem)
        assertEquals(DeviceCode.format(device), view.deviceCode)
    }

    @Test fun validLifetime_unlocks_andSurvivesNewController() = runBlocking {
        val store = FakeStore()
        val first = controller(store)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(validToken()))
        assertTrue(first.view().automationAllowed)
        // "reinício": controller novo, mesmo arquivo
        val second = controller(store)
        assertFalse(second.view().automationAllowed)
        second.initialize()
        assertTrue(second.view().automationAllowed)
        assertTrue(second.view().activated)
        assertNull(second.view().problem)
    }

    @Test fun crossTool_ownerFlowFromDeviceCodeIsAcceptedByRealVerifier() = runBlocking {
        // O que o barbeiro copia -> o que o dono digita na ferramenta -> o que volta pelo WhatsApp.
        val shown = controller(FakeStore()).also { it.initialize() }.view().deviceCode!!
        val parsedByTool = DeviceCode.parse(shown.lowercase().replace('-', ' '))!!
        val token = keys.issuer().issue(parsedByTool)
        val c = controller(FakeStore())
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate("Seu código:\n*$token*"))
        assertTrue(c.view().automationAllowed)
    }

    @Test fun relogioNaoImporta_tokenEmitidoNoFuturoDistanteEAceito() = runBlocking {
        val c = controller(FakeStore())
        c.initialize()
        val token = keys.issuer(issuedAt = Instant.parse("2030-06-01T00:00:00Z")).issue(device)
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))
        assertTrue(c.view().automationAllowed)
        // e o oposto: emitido muito antes também vale (não há "agora" para comparar)
        val c2 = controller(FakeStore())
        c2.initialize()
        assertEquals(ActivationResult.ACTIVATED,
            c2.activate(keys.issuer(issuedAt = Instant.parse("2020-01-01T00:00:00Z")).issue(device)))
    }

    // ---- recusas ----

    @Test fun otherDevice_isWrongDevice_andNotStored() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, c.activate(validToken(otherDevice)))
        assertNull(store.value)
        assertEquals(0, store.writes)
        assertFalse(c.view().automationAllowed)
    }

    @Test fun storedTokenOfAnotherDevice_isLockedWithWrongDeviceProblem() = runBlocking {
        // cópia de arquivo de outro celular: nunca libera
        val c = controller(FakeStore(validToken(otherDevice)))
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, c.view().problem)
    }

    @Test fun unknownKid_isInvalid() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.INVALID_CODE, c.activate(keys.issuer(kid = "kid-desconhecido").issue(device)))
        assertNull(store.value)
        assertFalse(c.view().automationAllowed)
    }

    @Test fun knownKidSignedByAnotherKey_isInvalid() = runBlocking {
        val impostor = TestKeys(temporary.newFolder("impostor"), kid = keys.kid)
        val c = controller(FakeStore())
        c.initialize()
        assertEquals(ActivationResult.INVALID_CODE, c.activate(impostor.issuer().issue(device)))
    }

    @Test fun monthlyWithWrongStatusOrNoExpiry_isInvalid() = runBlocking {
        // O plano pago com prazo (plan monthly, status active, expiresAt válido) é aceito: ver ActivationPaidTest.
        // Status diferentes de "active" ou sem vencimento continuam recusados (inclusive de outro aparelho).
        val future = "2099-01-01T00:00:00Z"
        val tokens = listOf(
            keys.handSigned(keys.claims(device, "monthly", "past_due", future)),
            keys.handSigned(keys.claims(device, "monthly", "trialing", future)),
            keys.handSigned(keys.claims(device, "monthly", "active", null)),
            keys.handSigned(keys.claims(otherDevice, "monthly", "past_due", future)),
        )
        for (token in tokens) {
            val store = FakeStore()
            val c = controller(store)
            c.initialize()
            assertEquals(ActivationResult.INVALID_CODE, c.activate(token))
            assertNull(store.value)
            assertFalse(c.view().automationAllowed)
        }
    }

    @Test fun storedTrialWithAForgedStatus_neverUnlocks() = runBlocking {
        // Teste de verdade é "trialing"; o mesmo plano com outro status não é um código que o gerador emita.
        val forged = keys.handSigned(keys.claims(device, "trial", "active", "2099-01-01T00:00:00Z"))
        val c = controller(FakeStore(forged))
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.INVALID_CODE, c.view().problem)
    }

    @Test fun emptyOrGarbageInput_isInvalid() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        for (input in listOf("", "   ", "\n\n", "\u200B", "isto não é um código", "a.b.c", "x".repeat(70_000))) {
            assertEquals(input.take(20), ActivationResult.INVALID_CODE, c.activate(input))
        }
        assertEquals(0, store.writes)
    }

    // ---- RF1: colagem do WhatsApp ----

    @Test fun pastedWithNoise_activates() = runBlocking {
        val token = validToken()
        val third = token.length / 3
        val noisy = mapOf(
            "rotulo e negrito" to "Seu código: *$token*",
            "tres linhas" to token.substring(0, third) + "\n" + token.substring(third, 2 * third) + "\n" + token.substring(2 * third),
            "crlf e espacos" to "  " + token.chunked(40).joinToString("\r\n") + "  ",
            "zwsp" to token.chunked(10).joinToString("\u200B"),
            "nbsp" to "\u00A0" + token.chunked(25).joinToString("\u00A0") + "\u00A0",
            "bom e word joiner" to "\uFEFF" + token + "\u2060",
            "aspas retas" to "\"$token\"",
            "aspas curvas" to "\u201C$token\u201D",
            "aspas simples" to "'$token'",
            "crases" to "```$token```",
            "til de riscado" to "~$token~",
            "tabulacao" to "\t$token\t",
            "separador de linha unicode" to token.take(50) + "\u2028" + token.drop(50),
            "rotulo colado no token" to "codigo$token",
            "texto depois do token" to "$token\nObrigado!",
            "texto depois, colado" to "$token\nObrigado",
            "rotulo e despedida" to "Seu código de ativação:\n\n*$token*\n\nQualquer dúvida me chama",
            // Frase terminada em ponto antes do código: o ponto não pode virar parte do token.
            "frase com ponto" to "Pronto, ta liberado. $token",
            "frase com ponto 2" to "Obrigado pela compra. $token",
            "falso eyJ antes" to "Hey Joao, $token",
            "falso eyJ colado" to "Hey Joao\n$token",
            "falso eyJ colado 2" to "Valeu Rey Jr\n$token",
            "ponto depois do token" to "$token. Obrigado",
            "frase e ponto colados" to "Pronto.\n$token.\nObrigado.",
        )
        for ((name, text) in noisy) {
            val store = FakeStore()
            val c = controller(store)
            c.initialize()
            assertEquals(name, ActivationResult.ACTIVATED, c.activate(text))
            assertEquals(name, token, store.value)
            assertTrue(name, c.view().automationAllowed)
        }
    }

    @Test fun pastedWithEditorSwappedDashes_activates() = runBlocking {
        // Emite um código válido que contenha '-' para garantir que cada substituição altere o texto colado.
        val token = (1..100).firstNotNullOf { validToken().takeIf { '-' in it } }
        val dashes = listOf(
            '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015',
            '\u2212', '\uFE58', '\uFE63', '\uFF0D',
        )
        for (dash in dashes) {
            val label = "U+%04X".format(dash.code)
            val swapped = token.replace('-', dash)
            assertFalse(label, swapped == token)
            val store = FakeStore()
            val c = controller(store)
            c.initialize()
            assertEquals(label, ActivationResult.ACTIVATED, c.activate(swapped))
            assertEquals(label, token, store.value)
            assertTrue(label, c.view().automationAllowed)
        }
    }

    @Test fun normalize_extractsTokenAndKeepsUnderscoreAndHyphen() {
        val token = "eyJhbGciOiJFUzI1NiIsAA-_.BBBBBBBBBB_-.${"C".repeat(40)}-_"
        assertEquals(token, normalizeActivationInput(token))
        assertEquals(token, normalizeActivationInput("Seu código: *$token*"))
        assertEquals(token, normalizeActivationInput(" \u200B$token\u00A0\n"))
        assertEquals("", normalizeActivationInput(""))
        assertEquals("", normalizeActivationInput("sem ponto nenhum aqui"))
        assertEquals("", normalizeActivationInput("curto.curto.curto"))
        assertEquals("", normalizeActivationInput("x".repeat(70_000)))
    }

    @Test fun normalize_phraseBeforeTokenIsNotPartOfIt() {
        val token = "eyJhbGciOiJFUzI1NiIsAA-_.BBBBBBBBBB_-.${"C".repeat(40)}-_"
        assertEquals(token, normalizeActivationInput("Pronto, ta liberado. $token"))
        assertEquals(token, normalizeActivationInput("Hey Joao, $token"))
        assertEquals(token, normalizeActivationInput("Hey Joao\n$token"))
        assertEquals(token, normalizeActivationInput("Valeu Rey Jr\n$token"))
        // Só falsos "eyJ", sem token completo: nada a extrair.
        assertEquals("", normalizeActivationInput("Hey Joao. Obrigado. Pronto."))
    }

    @Test fun normalize_hugeInputsWithoutTokenFinishQuickly() {
        val limit = 65_536
        val hostile = listOf(
            "sem ponto" to "a".repeat(limit),
            "so eyJ" to "eyJ".repeat(limit / 3),
            "so pontos" to ".".repeat(limit),
            "partes curtas" to "a.".repeat(limit / 2),
            "eyJ e ponto" to "eyJaaaaaaaaaa.".repeat(limit / 14),
        )
        for ((name, text) in hostile) {
            val started = System.nanoTime()
            val result = normalizeActivationInput(text)
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue("$name levou ${millis}ms", millis < 1_000)
            assertTrue("$name: resultado inesperado", result.length <= 400)
        }
        assertEquals("", normalizeActivationInput("a".repeat(limit + 1)))
    }

    // ---- RF3: armazenamento corrompido ----

    @Test fun corruptedStore_isLocked_andCanReactivate() = runBlocking {
        val cases = listOf<Pair<String, FakeStore.() -> Unit>>(
            "leitura lança" to { readFails = true },
            "lixo" to { value = "isto-não-é-um-token-\u0000\u0001" },
            "só espaços" to { value = "   \n  " },
            "vazio" to { value = "" },
            "gigante" to { value = "A".repeat(200_000) },
            "token truncado" to { value = validToken().dropLast(10) },
        )
        for ((name, corrupt) in cases) {
            val store = FakeStore().apply(corrupt)
            val c = controller(store)
            c.initialize()
            assertFalse(name, c.view().automationAllowed)
            assertTrue(name, c.view().problem in setOf(ActivationProblem.STORAGE, ActivationProblem.INVALID_CODE))
            // a aba Ativação continua utilizável: cola um código bom e libera
            store.readFails = false
            assertEquals(name, ActivationResult.ACTIVATED, c.activate(validToken()))
            assertTrue(name, c.view().automationAllowed)
            assertNull(name, c.view().problem)
            // e sobrevive ao reinício
            val again = controller(store)
            again.initialize()
            assertTrue(name, again.view().automationAllowed)
        }
    }

    @Test fun readFailure_marksStorage_andInitializeRetriesWhileStorageProblem() = runBlocking {
        val store = FakeStore(validToken()).apply { readFails = true }
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        assertFalse(c.view().automationAllowed)
        store.readFails = false
        c.initialize() // E8: tenta de novo enquanto problem == STORAGE
        assertTrue(c.view().automationAllowed)
        assertNull(c.view().problem)
    }

    @Test fun initialize_isIdempotentWhenHealthy() = runBlocking {
        val store = FakeStore(validToken())
        val c = controller(store)
        c.initialize()
        c.initialize()
        c.initialize()
        assertEquals(1, store.reads)
    }

    @Test fun writeFailure_isStorage_andStaysLocked() = runBlocking {
        val store = FakeStore().apply { writeFails = true }
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.STORAGE, c.activate(validToken()))
        assertFalse(c.view().automationAllowed)
        store.writeFails = false
        assertEquals(ActivationResult.ACTIVATED, c.activate(validToken()))
    }

    @Test fun failedWrite_keepsPreviousActivationIntact() = runBlocking {
        val store = FakeStore(validToken())
        val c = controller(store)
        c.initialize()
        store.writeFails = true
        // outro código válido, mas o disco falha: o que já valia continua valendo
        assertEquals(ActivationResult.STORAGE, c.activate(keys.issuer(issuedAt = Instant.parse("2027-01-01T00:00:00Z")).issue(device)))
        assertTrue(c.view().automationAllowed)
    }

    // ---- RF4: sem identificador do aparelho ----

    @Test fun noDeviceId_isLocked() = runBlocking {
        val store = FakeStore(validToken())
        val c = controller(store) { null }
        c.initialize()
        val view = c.view()
        assertFalse(view.automationAllowed)
        assertEquals(ActivationProblem.NO_DEVICE_ID, view.problem)
        assertNull(view.deviceCode)
        assertEquals(ActivationResult.NO_DEVICE_ID, c.activate(validToken()))
        assertEquals(0, store.writes)
    }

    @Test fun deviceIdLambdaThrows_isLockedNotCrash() = runBlocking {
        val c = controller(FakeStore(validToken())) { throw IllegalStateException("boom") }
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.NO_DEVICE_ID, c.view().problem)
        assertEquals(ActivationResult.NO_DEVICE_ID, c.activate(validToken()))
    }

    // ---- desativar ----

    @Test fun deactivate_locksAndForgets() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        c.activate(validToken())
        c.deactivate()
        assertFalse(c.view().automationAllowed)
        assertNull(store.value)
        val again = controller(store)
        again.initialize()
        assertFalse(again.view().automationAllowed)
    }

    @Test fun deactivate_whenClearFails_isLockedOnlyUntilNextInitialize() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        c.activate(validToken())
        store.clearFails = true
        c.deactivate()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        // O arquivo continua lá: a próxima initialize() (todo consumidor chama) relê e a ativação volta.
        c.initialize()
        assertTrue(c.view().automationAllowed)
    }

    // ---- view() barato ----

    @Test fun view_doesNoIoAndIsCached() = runBlocking {
        val store = FakeStore(validToken())
        val c = controller(store)
        c.initialize()
        val first = c.view()
        val readsAfterInit = store.reads
        repeat(2_000) { assertSame(first, c.view()) }
        assertEquals(readsAfterInit, store.reads)
        assertEquals(0, store.writes)
    }

    @Test fun view_followsDeviceIdChange() = runBlocking {
        var current: UUID? = device
        val c = controller(FakeStore(validToken())) { current }
        c.initialize()
        assertTrue(c.view().automationAllowed)
        current = otherDevice
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, c.view().problem)
        current = device
        assertTrue(c.view().automationAllowed)
    }

    // ---- concorrência ----

    @Test(timeout = 30_000) fun cancellingDuringWrite_stillPublishesActivation() = runBlocking {
        val writeStarted = java.util.concurrent.CountDownLatch(1)
        val releaseWrite = java.util.concurrent.CountDownLatch(1)
        val store = object : ActivationStore {
            @Volatile var value: String? = null
            override fun read(): String? = value
            override fun write(value: String) {
                writeStarted.countDown()
                check(releaseWrite.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    "tempo esgotado aguardando liberação de write"
                }
                this.value = value
            }
            override fun clear() { value = null }
        }
        val c = controller(store)
        c.initialize()
        val job = launch(Dispatchers.Default) { c.activate(validToken()) }
        try {
            assertTrue(writeStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel() // tela girou / barbeiro saiu enquanto o arquivo era gravado
        } finally {
            releaseWrite.countDown()
        }
        withTimeout(10_000L) { job.join() }
        assertTrue("o arquivo foi gravado: o processo tem de enxergar a ativação", c.view().automationAllowed)
    }

    @Test fun concurrentActivationsAndViews_neverBreakState() = runBlocking {
        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        val good = validToken()
        val wrong = validToken(otherDevice)
        val results = (0 until 40).map { i ->
            async(Dispatchers.Default) {
                val r = c.activate(if (i % 2 == 0) good else wrong)
                c.view() // nunca lança
                r
            }
        }.awaitAll()
        assertEquals(20, results.count { it == ActivationResult.ACTIVATED })
        assertEquals(20, results.count { it == ActivationResult.WRONG_DEVICE })
        assertEquals(good, store.value)
        assertTrue(c.view().automationAllowed)
    }

    // ---- código do revisor do Google Play ----

    private fun reviewController(
        store: ActivationStore,
        acceptReviewCode: Boolean,
        clockStore: ActivationClockStore = MemoryClockStore(),
        id: () -> UUID? = { device },
        now: () -> Instant,
    ) = ActivationController(store, keys.verifier, id, clockStore, acceptReviewCode = acceptReviewCode, clock = now)

    @Test fun play_reviewCodeActivatesAsPaidOnAnyDevice_survivesRestart_andExpiresAtExpiresAt() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val issued = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)

        for (targetDevice in listOf(device, otherDevice)) {
            var now = t0
            val store = FakeStore()
            val clockStore = MemoryClockStore()
            val first = reviewController(store, acceptReviewCode = true, clockStore = clockStore, id = { targetDevice }) { now }
            first.initialize()
            assertEquals(ActivationResult.ACTIVATED, first.activate(issued.token))
            val activeView = first.view()
            assertTrue(activeView.automationAllowed)
            assertTrue(activeView.paidActive)
            assertEquals(ActivationPlan.PAID, activeView.plan)
            assertEquals(issued.expiresAt, activeView.expiresAt)
            assertEquals(DeviceCode.format(targetDevice), activeView.deviceCode)
            assertNull(activeView.problem)

            // Reabrir o app (novo controller, mesmo store e clockStore): continua pago.
            val reopened = reviewController(store, acceptReviewCode = true, clockStore = clockStore, id = { targetDevice }) { now }
            assertFalse(reopened.view().automationAllowed)
            reopened.initialize()
            val reopenedView = reopened.view()
            assertTrue(reopenedView.automationAllowed)
            assertTrue(reopenedView.paidActive)
            assertEquals(ActivationPlan.PAID, reopenedView.plan)
            assertEquals(issued.expiresAt, reopenedView.expiresAt)

            // 1 segundo antes de vencer: ainda vale e continua servido do cache.
            now = issued.expiresAt.minusSeconds(1)
            assertSame(reopenedView, reopened.view())
            assertTrue(reopened.view().automationAllowed)

            // Exatamente no expiresAt: invalida o cache e vence igual ao pago comum.
            now = issued.expiresAt
            val expiredView = reopened.view()
            assertNotSame(reopenedView, expiredView)
            assertFalse(expiredView.automationAllowed)
            assertFalse(expiredView.activated)
            assertTrue(expiredView.paidExpired)
            assertEquals(ActivationProblem.PAID_EXPIRED, expiredView.problem)
            assertEquals(ActivationPlan.PAID, expiredView.plan)

            // Atrasar o relógio após gravar o checkpoint não devolve dias.
            reopened.checkpointClock()
            now = t0.plus(Duration.ofDays(1))
            val afterClockBack = reviewController(store, acceptReviewCode = true, clockStore = clockStore, id = { targetDevice }) { now }
            afterClockBack.initialize()
            assertFalse(afterClockBack.view().automationAllowed)
            assertEquals(ActivationProblem.PAID_EXPIRED, afterClockBack.view().problem)
        }
    }

    @Test fun apk_reviewCodeIsWrongDevice_andNeverActivates() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val issued = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)

        // Construtor padrão (acceptReviewCode = false) e construtor interno com false: ambos devolvem WRONG_DEVICE.
        for (c in listOf(
            controller(FakeStore()),
            reviewController(FakeStore(), acceptReviewCode = false) { t0 },
        )) {
            c.initialize()
            assertEquals(ActivationResult.WRONG_DEVICE, c.activate(issued.token))
            assertFalse(c.view().automationAllowed)
        }

        val store = FakeStore()
        val apk = reviewController(store, acceptReviewCode = false) { t0 }
        apk.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, apk.activate(issued.token))
        assertNull(store.value)
        assertEquals(0, store.writes)

        // Mesmo se o arquivo já vier com o código do revisor guardado, no APK continua travado como WRONG_DEVICE.
        val storedInApk = reviewController(FakeStore(issued.token), acceptReviewCode = false) { t0 }
        storedInApk.initialize()
        assertFalse(storedInApk.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, storedInApk.view().problem)
    }

    @Test fun play_reviewCodeRejectsTrialLifetimeAndOverMaxDays_andAcceptsExactMaxDays() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val maxDays = DeviceCode.REVIEW_MAX_DAYS.toLong()
        val rejectedAsWrongDevice = mapOf(
            "trial" to keys.trialToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(7))),
        )
        for ((name, token) in rejectedAsWrongDevice) {
            val store = FakeStore()
            val c = reviewController(store, acceptReviewCode = true) { t0 }
            c.initialize()
            assertEquals(name, ActivationResult.WRONG_DEVICE, c.activate(token))
            assertNull(name, store.value)
            assertEquals(name, 0, store.writes)
            assertFalse(name, c.view().automationAllowed)

            val stored = reviewController(FakeStore(token), acceptReviewCode = true) { t0 }
            stored.initialize()
            assertFalse(name, stored.view().automationAllowed)
            assertEquals(name, ActivationProblem.WRONG_DEVICE, stored.view().problem)
        }

        val rejectedAsInvalid = mapOf(
            "lifetime" to keys.issuer(issuedAt = t0).issue(DeviceCode.REVIEW_DEVICE_ID),
            "400d+1s" to keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(maxDays)).plusSeconds(1)),
            "401d" to keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(maxDays + 1))),
        )
        for ((name, token) in rejectedAsInvalid) {
            val store = FakeStore()
            val c = reviewController(store, acceptReviewCode = true) { t0 }
            c.initialize()
            assertEquals(name, ActivationResult.INVALID_CODE, c.activate(token))
            assertNull(name, store.value)
            assertEquals(name, 0, store.writes)
            assertFalse(name, c.view().automationAllowed)

            val stored = reviewController(FakeStore(token), acceptReviewCode = true) { t0 }
            stored.initialize()
            assertFalse(name, stored.view().automationAllowed)
            assertEquals(name, ActivationProblem.INVALID_CODE, stored.view().problem)
        }

        // Status forjado no código do revisor continua inválido.
        val pastDue = keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(30)), status = "past_due")
        val cPastDue = reviewController(FakeStore(), acceptReviewCode = true) { t0 }
        cPastDue.initialize()
        assertEquals(ActivationResult.INVALID_CODE, cPastDue.activate(pastDue))
        assertFalse(cPastDue.view().automationAllowed)

        // Exatamente REVIEW_MAX_DAYS (400 dias): aceito na fronteira.
        val exactLimit = keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(maxDays)))
        val cExact = reviewController(FakeStore(), acceptReviewCode = true) { t0 }
        cExact.initialize()
        assertEquals(ActivationResult.ACTIVATED, cExact.activate(exactLimit))
        assertTrue(cExact.view().paidActive)
    }

    @Test fun play_normalCodeOfAnotherDeviceStaysWrongDevice() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val otherDeviceTokens = mapOf(
            "lifetime" to keys.issuer(issuedAt = t0).issue(otherDevice),
            "trial" to keys.trialToken(otherDevice, t0, t0.plus(Duration.ofDays(7))),
            "paid" to keys.issuer(issuedAt = t0).issuePaid(otherDevice, 1).token,
        )
        for ((name, token) in otherDeviceTokens) {
            val store = FakeStore()
            val c = reviewController(store, acceptReviewCode = true) { t0 }
            c.initialize()
            assertEquals(name, ActivationResult.WRONG_DEVICE, c.activate(token))
            assertNull(name, store.value)
            assertEquals(name, 0, store.writes)
            assertFalse(name, c.view().automationAllowed)

            val stored = reviewController(FakeStore(token), acceptReviewCode = true) { t0 }
            stored.initialize()
            assertFalse(name, stored.view().automationAllowed)
            assertEquals(name, ActivationProblem.WRONG_DEVICE, stored.view().problem)
        }
    }

    @Test fun play_reviewCodeFollowsPaidPrecedenceRules() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val review = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        val store = FakeStore()
        val c = reviewController(store, acceptReviewCode = true) { t0 }
        c.initialize()

        assertEquals(ActivationResult.ACTIVATED, c.activate(review.token))
        assertEquals(ActivationResult.PAID_NOT_NEWER, c.activate(review.token))
        assertEquals(
            ActivationResult.ALREADY_PAID,
            c.activate(keys.trialToken(device, t0, t0.plus(Duration.ofDays(7)))),
        )

        // Permanente substitui código do revisor, e revisor não sobrescreve permanente.
        val forever = validToken(device)
        assertEquals(ActivationResult.ACTIVATED, c.activate(forever))
        assertEquals(ActivationPlan.LIFETIME, c.view().plan)
        assertEquals(ActivationResult.PAID_ALREADY_PERMANENT, c.activate(review.token))
        assertEquals(forever, store.value)
    }

    @Test fun play_reviewCodeWorksWhenDeviceIdIsNull_whileNormalTokensAndVendaKeepNoDeviceId() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val review = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        var now = t0
        val store = FakeStore()
        val clockStore = MemoryClockStore()

        val play = reviewController(store, acceptReviewCode = true, clockStore = clockStore, id = { null }) { now }
        play.initialize()
        assertEquals(ActivationProblem.NO_DEVICE_ID, play.view().problem)
        assertFalse(play.view().automationAllowed)

        // Tokens comuns, vazio e lixo continuam NO_DEVICE_ID mesmo no build Play.
        assertEquals(ActivationResult.NO_DEVICE_ID, play.activate(""))
        assertEquals(ActivationResult.NO_DEVICE_ID, play.activate("texto qualquer"))
        assertEquals(ActivationResult.NO_DEVICE_ID, play.activate(validToken(device)))
        assertEquals(ActivationResult.NO_DEVICE_ID, play.activate(keys.trialToken(device, t0, t0.plus(Duration.ofDays(7)))))
        assertEquals(ActivationResult.NO_DEVICE_ID, play.activate(keys.issuer(issuedAt = t0).issuePaid(device, 1).token))
        assertNull(store.value)

        // Código válido do revisor ativa mesmo com deviceId == null.
        assertEquals(ActivationResult.ACTIVATED, play.activate(review.token))
        val active = play.view()
        assertTrue(active.automationAllowed)
        assertTrue(active.paidActive)
        assertEquals(ActivationPlan.PAID, active.plan)
        assertNull(active.deviceCode)
        assertNull(active.problem)
        assertEquals(review.expiresAt, active.expiresAt)

        // Reaplicar o mesmo token do revisor respeita PAID_NOT_NEWER.
        assertEquals(ActivationResult.PAID_NOT_NEWER, play.activate(review.token))

        // Reabrir o app com deviceId == null mantém o código do revisor ativo.
        val reopened = reviewController(store, acceptReviewCode = true, clockStore = clockStore, id = { null }) { now }
        reopened.initialize()
        assertTrue(reopened.view().automationAllowed)
        assertTrue(reopened.view().paidActive)
        assertNull(reopened.view().deviceCode)

        // Ao vencer, vira PAID_EXPIRED mesmo sem deviceId.
        now = review.expiresAt
        val expired = reopened.view()
        assertFalse(expired.automationAllowed)
        assertTrue(expired.paidExpired)
        assertEquals(ActivationProblem.PAID_EXPIRED, expired.problem)
        assertNull(expired.deviceCode)

        // No build Play sem deviceId: trial segue WRONG_DEVICE; lifetime, acima do teto e assinatura falsa dão INVALID_CODE.
        val trialReview = keys.trialToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(7)))
        val lifetimeReview = keys.issuer(issuedAt = t0).issue(DeviceCode.REVIEW_DEVICE_ID)
        val overLimitReview = keys.paidToken(
            DeviceCode.REVIEW_DEVICE_ID,
            t0,
            t0.plus(Duration.ofDays(DeviceCode.REVIEW_MAX_DAYS.toLong())).plusSeconds(1),
        )
        val forgedReview = review.token.substringBeforeLast('.') + "." + "A".repeat(86)
        val freshPlay = reviewController(FakeStore(), acceptReviewCode = true, id = { null }) { t0 }
        freshPlay.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, freshPlay.activate(trialReview))
        assertEquals(ActivationResult.INVALID_CODE, freshPlay.activate(lifetimeReview))
        assertEquals(ActivationResult.INVALID_CODE, freshPlay.activate(overLimitReview))
        assertEquals(ActivationResult.INVALID_CODE, freshPlay.activate(forgedReview))

        // Na versão venda (acceptReviewCode = false) com deviceId == null, até o código do revisor continua NO_DEVICE_ID.
        val vendaStore = FakeStore()
        val venda = reviewController(vendaStore, acceptReviewCode = false, id = { null }) { t0 }
        venda.initialize()
        assertEquals(ActivationResult.NO_DEVICE_ID, venda.activate(review.token))
        assertNull(vendaStore.value)

        val vendaStored = reviewController(FakeStore(review.token), acceptReviewCode = false, id = { null }) { t0 }
        vendaStored.initialize()
        assertFalse(vendaStored.view().automationAllowed)
        assertEquals(ActivationProblem.NO_DEVICE_ID, vendaStored.view().problem)

        // Sem deviceId, não sobrescreve licença válida já gravada (LIFETIME ou PAID) com token de revisor.
        for (existing in listOf(validToken(device), keys.issuer(issuedAt = t0).issuePaid(device, 1).token)) {
            val protectedStore = FakeStore(existing)
            val protectedPlay = reviewController(protectedStore, acceptReviewCode = true, id = { null }) { t0 }
            protectedPlay.initialize()
            assertEquals(ActivationResult.NO_DEVICE_ID, protectedPlay.activate(review.token))
            assertEquals(existing, protectedStore.value)
            assertEquals(0, protectedStore.writes)
        }

        // Lixo inválido no disco continua podendo ser substituído pelo token válido do revisor.
        val garbageStore = FakeStore("lixo-invalido")
        val garbagePlay = reviewController(garbageStore, acceptReviewCode = true, id = { null }) { t0 }
        garbagePlay.initialize()
        assertEquals(ActivationResult.ACTIVATED, garbagePlay.activate(review.token))
        assertEquals(review.token, garbageStore.value)
    }

    @Test fun corruptedStorageException_setsStorageCorrupted_whileIoFailureDoesNot() = runBlocking {
        var failure: Exception? = CorruptedActivationStorageException()
        var value: String? = null
        val store = object : ActivationStore {
            override fun read(): String? {
                failure?.let { throw it }
                return value
            }
            override fun write(value: String) {
                failure = null
            }
            override fun clear() = Unit
        }
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        assertTrue(c.view().storageCorrupted)
        assertFalse(c.view().automationAllowed)

        // Falha transitória de I/O continua STORAGE, mas não marca corrupção permanente.
        failure = ActivationStorageException()
        c.initialize()
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        assertFalse(c.view().storageCorrupted)
        assertFalse(c.view().automationAllowed)

        // Quando volta a ler conteúdo válido, ambos os sinais somem.
        failure = null
        value = validToken()
        c.initialize()
        assertTrue(c.view().automationAllowed)
        assertNull(c.view().problem)
        assertFalse(c.view().storageCorrupted)
    }

    @Test fun normalize_prefersFullTokenAfterTruncatedToken() = runBlocking {
        val valid = validToken()
        val otherValid = keys.issuer(issuedAt = Instant.parse("2027-01-01T00:00:00Z")).issue(device)
        val parts = valid.split('.')
        val truncated30 = "${parts[0]}.${parts[1]}.${parts[2].take(30)}"
        val truncated76 = "${parts[0]}.${parts[1]}.${parts[2].take(76)}"
        val truncated10 = "${parts[0]}.${parts[1]}.${parts[2].take(10)}"

        assertEquals("mesmo bloco com ponto", otherValid, normalizeActivationInput("$truncated30.$otherValid"))
        assertEquals("quebra de linha após truncado de 30", otherValid, normalizeActivationInput("$truncated30\n$otherValid"))
        assertEquals("quebra de linha após truncado de 76", otherValid, normalizeActivationInput("$truncated76\n$otherValid"))
        assertEquals("quebra de linha após truncado de 10", otherValid, normalizeActivationInput("$truncated10\n$otherValid"))
        assertEquals("blocos separados", otherValid, normalizeActivationInput("antigo: $truncated30; novo: $otherValid"))
        assertEquals("dois completos mantêm o primeiro", valid, normalizeActivationInput("$valid\n$otherValid"))

        val store = FakeStore()
        val c = controller(store)
        c.initialize()
        assertEquals(ActivationResult.ACTIVATED, c.activate("antigo: $truncated76\n\nnovo: $otherValid"))
        assertEquals(otherValid, store.value)
        assertTrue(c.view().automationAllowed)
    }

    @Test fun normalize_keepsFirstTruncatedWhenNoFullTokenExists() {
        val header = "eyJhbGciOiJFUzI1NiIsAA"
        val payload = "BBBBBBBBBB"
        val truncated30 = "$header.$payload.${"C".repeat(30)}"
        val truncated50 = "$header.$payload.${"D".repeat(50)}"

        assertEquals(truncated30, normalizeActivationInput(truncated30))
        assertEquals(truncated30, normalizeActivationInput("a: $truncated30; b: $truncated50"))
        assertEquals(truncated30, normalizeActivationInput("$truncated30.$truncated50"))
        assertEquals("${truncated30}Obrigado", normalizeActivationInput("${truncated30}Obrigado"))
        assertEquals(truncated30, normalizeActivationInput("$truncated30${header}"))
    }

    // ---- CancellationException, revogação e corrida no salto de relógio (0.5.87-B) ----

    @Test fun initialize_andActivate_rethrowCancellationExceptionInsteadOfStorage() = runBlocking {
        val cancellingStore = object : ActivationStore {
            override fun read(): String? = throw CancellationException("cancelado na leitura")
            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        val cInit = controller(cancellingStore)
        var initCancelled = false
        try {
            cInit.initialize()
        } catch (_: CancellationException) {
            initCancelled = true
        }
        assertTrue("initialize deve relançar CancellationException", initCancelled)
        assertFalse("não deve marcar initialized quando leitura foi cancelada", cInit.view().initialized)
        assertNull(cInit.view().problem)

        val t0 = Instant.parse("2026-12-19T12:00:00Z")
        val cActivate = ActivationController(
            cancellingStore,
            keys.verifier,
            { device },
            MemoryActivationClockStore(),
        ) { t0 }
        val trialCode = keys.trialToken(device, t0, t0.plus(Duration.ofDays(7)))
        var activateCancelled = false
        try {
            cActivate.activate(trialCode)
        } catch (_: CancellationException) {
            activateCancelled = true
        }
        assertTrue("readStoredOnDisk em activate deve relançar CancellationException", activateCancelled)
    }

    @Test fun deactivate_revokesLicenseIdOnlyWhenClearSucceeds_andRejectsReuseEvenIfFileReturns() = runBlocking {
        val store = FakeStore()
        val revokedStore = MemoryRevokedLicenseStore()
        val c = ActivationController(
            store = store,
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            revokedStore = revokedStore,
        )
        c.initialize()
        val firstToken = validToken()
        assertEquals(ActivationResult.ACTIVATED, c.activate(firstToken))

        // Falha ao apagar o arquivo: não revoga e o próximo initialize volta a liberar.
        store.clearFails = true
        c.deactivate()
        assertTrue("clear falhou: licenseId não pode ser revogado", revokedStore.read().isEmpty())
        c.initialize()
        assertTrue(c.view().automationAllowed)

        // Limpeza concluída: revoga o licenseId e impede reativar ou restaurar o mesmo arquivo.
        store.clearFails = false
        c.deactivate()
        assertEquals(1, revokedStore.read().size)
        assertEquals(ActivationResult.INVALID_CODE, c.activate(firstToken))
        assertNull(store.value)

        store.value = firstToken
        val restarted = ActivationController(
            store = store,
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            revokedStore = revokedStore,
        )
        restarted.initialize()
        assertFalse(restarted.view().automationAllowed)
        assertEquals(ActivationProblem.INVALID_CODE, restarted.view().problem)

        // Uma nova licença (novo licenseId) substitui o arquivo revogado normalmente.
        val secondToken = keys.issuer(issuedAt = Instant.parse("2027-01-01T00:00:00Z")).issue(device)
        assertEquals(ActivationResult.ACTIVATED, restarted.activate(secondToken))
        assertTrue(restarted.view().automationAllowed)
    }

    @Test fun deactivate_revokesReviewCodeWithoutBreakingWrongDevice() = runBlocking {
        val t0 = Instant.parse("2026-12-19T15:00:00Z")
        val review = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        val store = FakeStore()
        val revokedStore = MemoryRevokedLicenseStore()
        val play = ActivationController(
            store = store,
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            acceptReviewCode = true,
            revokedStore = revokedStore,
        ) { t0 }
        play.initialize()
        assertEquals(ActivationResult.ACTIVATED, play.activate(review.token))

        play.deactivate()
        assertEquals(1, revokedStore.read().size)
        assertEquals(ActivationResult.INVALID_CODE, play.activate(review.token))
        assertEquals(ActivationResult.WRONG_DEVICE, play.activate(validToken(otherDevice)))

        val playWithoutDeviceId = ActivationController(
            store = FakeStore(),
            verifier = keys.verifier,
            deviceId = { null },
            clockStore = MemoryActivationClockStore(),
            acceptReviewCode = true,
            revokedStore = revokedStore,
        ) { t0 }
        playWithoutDeviceId.initialize()
        assertEquals(ActivationResult.INVALID_CODE, playWithoutDeviceId.activate(review.token))

        val apk = ActivationController(
            store = FakeStore(),
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            acceptReviewCode = false,
            revokedStore = revokedStore,
        ) { t0 }
        apk.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, apk.activate(review.token))
    }

    @Test fun concurrentObserveAndView_withClockJump_doesNotCorruptJumpState() = runBlocking {
        val t0 = Instant.parse("2026-12-19T12:00:00Z")
        val currentClock = java.util.concurrent.atomic.AtomicReference(t0)
        val uptimeMs = java.util.concurrent.atomic.AtomicLong(0L)
        val c = ActivationController(
            store = FakeStore(),
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            uptime = { uptimeMs.get() },
            clock = { currentClock.get() },
        )
        c.initialize()
        val token = keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))
        assertEquals(ActivationResult.ACTIVATED, c.activate(token))

        val jumped = t0.plus(Duration.ofDays(200))
        (0 until 8).map { worker ->
            async(Dispatchers.Default) {
                repeat(200) { step ->
                    currentClock.set(if ((worker + step) % 2 == 0) jumped else t0)
                    c.view()
                }
            }
        }.awaitAll()

        val corrected = t0.plus(Duration.ofHours(1))
        currentClock.set(corrected)
        val view = c.view()
        assertTrue(view.automationAllowed)
        assertTrue(view.paidActive)
        assertFalse(view.clockJumpPending)
        assertEquals(corrected, c.effectiveNow())
    }

    @Test fun revokedStoreReadFailure_failsClosedInInitializeAndActivate_andRecoversWhenReadable() = runBlocking {
        val token = validToken()
        val store = FakeStore(token)
        var readError: Exception? = ActivationStorageException()
        val backingRevoked = LinkedHashSet<UUID>()
        val flakyRevoked = object : RevokedLicenseStore {
            override fun read(): Set<UUID> {
                readError?.let { throw it }
                return backingRevoked.toSet()
            }

            override fun add(licenseId: UUID) {
                backingRevoked.add(licenseId)
            }
        }
        val c = ActivationController(
            store = store,
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryActivationClockStore(),
            revokedStore = flakyRevoked,
        )

        c.initialize()
        assertFalse("falha em revokedStore.read deve travar", c.view().automationAllowed)
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        assertFalse(c.view().storageCorrupted)
        assertEquals(ActivationResult.STORAGE, c.activate(token))

        readError = CancellationException("cancelado ao ler revogadas")
        var cancelled = false
        try {
            c.initialize()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException em revokedStore.read deve propagar", cancelled)

        // Quando a leitura volta, initialize() tenta de novo porque revokedLoaded continuou false.
        readError = null
        c.initialize()
        assertTrue(c.view().automationAllowed)
        assertNull(c.view().problem)
    }
}
