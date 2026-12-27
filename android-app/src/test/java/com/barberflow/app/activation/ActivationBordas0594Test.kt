package com.barberflow.app.activation

import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateErrorKind
import com.barberflow.app.update.UpdateManifestValidityException
import com.barberflow.app.update.UpdateVerifier
import com.barberflow.app.update.classifyUpdateError
import com.barberflow.licensing.DeviceCode
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationBordas0594Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var keys: TestKeys
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val otherDevice = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")

    private val updateKeys = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()
    private val updateConfig
        get() = UpdateConfiguration(
            "https://updates.example.test/manifest.json",
            Base64.getEncoder().encodeToString(updateKeys.public.encoded),
        )

    @Before
    fun setUp() {
        keys = TestKeys(temporary.newFolder())
    }

    private class CountingStore(var value: String? = null, var readFailure: Exception? = null) : ActivationStore {
        var writes = 0

        @Synchronized override fun read(): String? {
            readFailure?.let { throw it }
            return value
        }

        @Synchronized override fun write(value: String) {
            writes++
            this.value = value
        }

        @Synchronized override fun clear() {
            value = null
        }
    }

    private fun manifestPayload(): JSONObject = JSONObject()
        .put("packageName", "com.barberflow.app")
        .put("versionCode", 2)
        .put("versionName", "0.5.94")
        .put("issuedAt", 1_000L)
        .put("expiresAt", 2_000L)
        .put("downloadUrl", "https://updates.example.test/download/2")
        .put("sha256", "a".repeat(64))

    private fun signManifest(value: JSONObject): String {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(updateKeys.private)
            update(bytes)
        }.sign()
        return JSONObject()
            .put("payload", Base64.getEncoder().encodeToString(bytes))
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .toString()
    }

    private fun assertOutOfValidity(block: () -> Unit) {
        try {
            block()
            fail("Esperava UpdateManifestValidityException")
        } catch (error: UpdateManifestValidityException) {
            assertEquals(UpdateErrorKind.OUT_OF_VALIDITY, classifyUpdateError(error))
        }
    }

    private fun assertSecurityRejected(block: () -> Unit) {
        try {
            block()
            fail("Esperava rejeição de segurança")
        } catch (error: IllegalArgumentException) {
            assertFalse("Não deveria virar erro de validade", error is UpdateManifestValidityException)
            assertEquals("Update manifest rejected", error.message)
            assertEquals(UpdateErrorKind.SECURITY_REJECTED, classifyUpdateError(error))
        }
    }

    @Test(timeout = 30_000)
    fun updateVerifier_negativeClockRefusesValidManifestAsOutOfValidity() {
        val verifier = UpdateVerifier(updateConfig)
        val envelope = signManifest(manifestPayload())

        for (negativeNow in listOf(-1L, -86_400_000L, Long.MIN_VALUE)) {
            assertOutOfValidity {
                verifier.verifyReading(envelope, "com.barberflow.app", 1, negativeNow)
            }
            assertOutOfValidity {
                verifier.verify(envelope, "com.barberflow.app", 1, negativeNow)
            }
        }

        // Fronteira válida: relógio em 0 (antes de issuedAt = 1000) também é OUT_OF_VALIDITY.
        assertOutOfValidity {
            verifier.verifyReading(envelope, "com.barberflow.app", 1, 0L)
        }

        // Controle positivo: dentro da janela de validade continua aceitando.
        assertEquals(2, verifier.verify(envelope, "com.barberflow.app", 1, 1_000L)?.versionCode)
        assertEquals(2, verifier.verify(envelope, "com.barberflow.app", 1, 1_500L)?.versionCode)
    }

    @Test(timeout = 30_000)
    fun updateVerifier_negativeClockStillRejectsInvalidManifestAsSecurityRejected() {
        val verifier = UpdateVerifier(updateConfig)
        val validEnvelope = signManifest(manifestPayload())
        val tampered = JSONObject(validEnvelope)
            .put("signature", Base64.getEncoder().encodeToString(ByteArray(70)))
            .toString()
        val wrongPackage = signManifest(manifestPayload().put("packageName", "other.app"))
        val negativeIssued = signManifest(manifestPayload().put("issuedAt", -1L))
        val overMaxWindow = signManifest(
            manifestPayload().put("expiresAt", 1_000L + UpdateVerifier.MAX_VALIDITY_MS + 1L),
        )

        for (negativeNow in listOf(-1L, Long.MIN_VALUE)) {
            assertSecurityRejected { verifier.verifyReading(tampered, "com.barberflow.app", 1, negativeNow) }
            assertSecurityRejected { verifier.verifyReading(wrongPackage, "com.barberflow.app", 1, negativeNow) }
            assertSecurityRejected { verifier.verifyReading(negativeIssued, "com.barberflow.app", 1, negativeNow) }
            assertSecurityRejected { verifier.verifyReading(overMaxWindow, "com.barberflow.app", 1, negativeNow) }
            assertSecurityRejected { verifier.verifyReading(validEnvelope, "com.barberflow.app", 0, negativeNow) }
            assertSecurityRejected {
                verifier.verifyReading("x".repeat(UpdateVerifier.MAX_BYTES + 1), "com.barberflow.app", 1, negativeNow)
            }
        }

        // Controle positivo: assinatura íntegra com relógio válido segue passando.
        assertEquals(2, verifier.verifyReading(validEnvelope, "com.barberflow.app", 1, 1_500L).update?.versionCode)
    }

    @Test(timeout = 30_000)
    fun initialize_loadsClockAndPendingJumpBeforePublishingInitializedView() {
        runBlocking {
            val t0 = Instant.parse("2026-12-20T12:00:00Z")
            val expiresAt = t0.plus(Duration.ofDays(7))
            val token = keys.paidToken(device, t0, expiresAt)
            val viewDuringRead = AtomicReference<ActivationView?>()
            val viewDuringJumpRead = AtomicReference<ActivationView?>()
            val controllerRef = AtomicReference<ActivationController>()

            val clockStore = object : ActivationClockStore {
                override fun read(): Instant? {
                    viewDuringRead.set(controllerRef.get().view())
                    return expiresAt
                }

                override fun write(value: Instant) {}

                override fun readPendingJump(): PendingClockJump? {
                    viewDuringJumpRead.set(controllerRef.get().view())
                    return PendingClockJump(t0.plus(Duration.ofDays(10)).toEpochMilli(), 1_000L, 0L)
                }
            }
            val controller = ActivationController(
                store = CountingStore(token),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = clockStore,
                clock = { t0.plus(Duration.ofDays(1)) },
            )
            controllerRef.set(controller)

            controller.initialize()

            val readSnapshot = viewDuringRead.get()
            assertNotNull(readSnapshot)
            assertFalse("initialized não pode ficar true durante clockStore.read()", readSnapshot!!.initialized)
            assertFalse(readSnapshot.automationAllowed)
            assertNull(readSnapshot.problem)

            val jumpSnapshot = viewDuringJumpRead.get()
            assertNotNull(jumpSnapshot)
            assertFalse("initialized não pode ficar true durante clockStore.readPendingJump()", jumpSnapshot!!.initialized)
            assertFalse(jumpSnapshot.automationAllowed)
            assertNull(jumpSnapshot.problem)

            val finalView = controller.view()
            assertTrue(finalView.initialized)
            assertFalse(finalView.automationAllowed)
            assertTrue(finalView.paidExpired)
            assertEquals(ActivationProblem.PAID_EXPIRED, finalView.problem)
            assertEquals(expiresAt, controller.effectiveNow())
        }
    }

    @Test(timeout = 30_000)
    fun initialize_concurrentViewDuringSlowClockLoadNeverSeesInitializedWithZeroSeen() {
        runBlocking {
            val t0 = Instant.parse("2026-12-20T12:00:00Z")
            val expiresAt = t0.plus(Duration.ofDays(7))
            val token = keys.paidToken(device, t0, expiresAt)
            val inRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)

            val clockStore = object : ActivationClockStore {
                override fun read(): Instant? {
                    inRead.countDown()
                    assertTrue("esperava liberação da leitura do relógio", releaseRead.await(5, TimeUnit.SECONDS))
                    return expiresAt
                }

                override fun write(value: Instant) {}
            }
            val controller = ActivationController(
                store = CountingStore(token),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = clockStore,
                clock = { t0.plus(Duration.ofDays(1)) },
            )

            val initJob = launch(Dispatchers.Default) {
                controller.initialize()
            }
            try {
                assertTrue("initialize não entrou em clockStore.read()", inRead.await(5, TimeUnit.SECONDS))
                repeat(50) {
                    val snapshot = controller.view()
                    assertFalse("view() não pode enxergar initialized antes de loadClock()", snapshot.initialized)
                    assertFalse("view() não pode liberar com seen == 0L", snapshot.automationAllowed)
                }
            } finally {
                releaseRead.countDown()
            }
            initJob.join()

            val after = controller.view()
            assertTrue(after.initialized)
            assertFalse(after.automationAllowed)
            assertEquals(ActivationProblem.PAID_EXPIRED, after.problem)
        }
    }

    @Test(timeout = 30_000)
    fun initialize_cancelledInLoadClockLeavesStateUninitializedAndRetrySucceeds() {
        runBlocking {
            val t0 = Instant.parse("2026-12-20T12:00:00Z")
            val expiresAt = t0.plus(Duration.ofDays(7))
            val expiredToken = keys.paidToken(device, t0, expiresAt)
            val attempts = AtomicInteger(0)

            val flakyClock = object : ActivationClockStore {
                override fun read(): Instant? {
                    if (attempts.incrementAndGet() == 1) throw CancellationException("cancel-clock")
                    return expiresAt
                }

                override fun write(value: Instant) {}
            }
            val controller = ActivationController(
                store = CountingStore(expiredToken),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = flakyClock,
                clock = { t0.plus(Duration.ofDays(1)) },
            )

            var cancelled = false
            try {
                controller.initialize()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("CancellationException precisa propagar", cancelled)
            assertFalse(controller.view().initialized)
            assertFalse(controller.view().automationAllowed)
            assertNull(controller.view().problem)

            controller.initialize()
            assertTrue(controller.view().initialized)
            assertFalse(controller.view().automationAllowed)
            assertEquals(ActivationProblem.PAID_EXPIRED, controller.view().problem)

            // Controle positivo: licença ainda dentro do prazo fica ativa com seen carregado antes de publicar.
            val seenMid = t0.plus(Duration.ofDays(2))
            val healthyViewDuringRead = AtomicReference<ActivationView?>()
            val healthyRef = AtomicReference<ActivationController>()
            val healthy = ActivationController(
                store = CountingStore(expiredToken),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = object : ActivationClockStore {
                    override fun read(): Instant? {
                        healthyViewDuringRead.set(healthyRef.get().view())
                        return seenMid
                    }

                    override fun write(value: Instant) {}
                },
                clock = { t0.plus(Duration.ofDays(1)) },
            )
            healthyRef.set(healthy)
            healthy.initialize()
            assertFalse(healthyViewDuringRead.get()!!.initialized)
            assertTrue(healthy.view().initialized)
            assertTrue(healthy.view().paidActive)
            assertTrue(healthy.view().automationAllowed)
            assertEquals(seenMid, healthy.effectiveNow())
        }
    }

    @Test(timeout = 30_000)
    fun initialize_storageProblemAndRevokedFailureAlsoWaitForLoadClockBeforeInitialized() {
        runBlocking {
            val t0 = Instant.parse("2026-12-20T12:00:00Z")
            val token = keys.paidToken(device, t0, t0.plus(Duration.ofDays(7)))

            val storeViewDuringRead = AtomicReference<ActivationView?>()
            val storageRef = AtomicReference<ActivationController>()
            val storageFailing = ActivationController(
                store = CountingStore(token, readFailure = ActivationStorageException()),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = object : ActivationClockStore {
                    override fun read(): Instant? {
                        storeViewDuringRead.set(storageRef.get().view())
                        return null
                    }

                    override fun write(value: Instant) {}
                },
                clock = { t0 },
            )
            storageRef.set(storageFailing)
            storageFailing.initialize()
            assertFalse(storeViewDuringRead.get()!!.initialized)
            assertTrue(storageFailing.view().initialized)
            assertEquals(ActivationProblem.STORAGE, storageFailing.view().problem)
            assertFalse(storageFailing.view().automationAllowed)

            val revokedViewDuringRead = AtomicReference<ActivationView?>()
            val revokedRef = AtomicReference<ActivationController>()
            val revokedFailing = ActivationController(
                store = CountingStore(token),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = object : ActivationClockStore {
                    override fun read(): Instant? {
                        revokedViewDuringRead.set(revokedRef.get().view())
                        return null
                    }

                    override fun write(value: Instant) {}
                },
                revokedStore = object : RevokedLicenseStore {
                    override fun read(): Set<UUID> = throw ActivationStorageException()
                    override fun add(licenseId: UUID) {}
                },
                clock = { t0 },
            )
            revokedRef.set(revokedFailing)
            revokedFailing.initialize()
            assertFalse(revokedViewDuringRead.get()!!.initialized)
            assertTrue(revokedFailing.view().initialized)
            assertEquals(ActivationProblem.STORAGE, revokedFailing.view().problem)
            assertFalse(revokedFailing.view().automationAllowed)
        }
    }

    @Test(timeout = 30_000)
    fun play_reviewCodeLifetimeAndOverMaxDaysReturnInvalidCode_notWrongDevice() {
        runBlocking {
            val t0 = Instant.parse("2026-12-19T15:00:00Z")
            val maxDays = DeviceCode.REVIEW_MAX_DAYS.toLong()
            val validReview = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
            val invalidReviewTokens = mapOf(
                "lifetime" to keys.issuer(issuedAt = t0).issue(DeviceCode.REVIEW_DEVICE_ID),
                "400d+1s" to keys.paidToken(
                    DeviceCode.REVIEW_DEVICE_ID,
                    t0,
                    t0.plus(Duration.ofDays(maxDays)).plusSeconds(1),
                ),
                "401d" to keys.paidToken(
                    DeviceCode.REVIEW_DEVICE_ID,
                    t0,
                    t0.plus(Duration.ofDays(maxDays + 1)),
                ),
                "past_due" to keys.paidToken(
                    DeviceCode.REVIEW_DEVICE_ID,
                    t0,
                    t0.plus(Duration.ofDays(30)),
                    status = "past_due",
                ),
                "forged" to validReview.token.substringBeforeLast('.') + "." + "A".repeat(86),
            )

            for (deviceProvider in listOf<() -> UUID?>({ device }, { null })) {
                val label = if (deviceProvider() == null) "sem-device" else "com-device"
                for ((name, token) in invalidReviewTokens) {
                    val store = CountingStore()
                    val controller = ActivationController(
                        store = store,
                        verifier = keys.verifier,
                        deviceId = deviceProvider,
                        clockStore = MemoryActivationClockStore(),
                        acceptReviewCode = true,
                        clock = { t0 },
                    )
                    controller.initialize()
                    assertEquals("$label/$name", ActivationResult.INVALID_CODE, controller.activate(token))
                    assertNull("$label/$name", store.value)
                    assertEquals("$label/$name", 0, store.writes)
                    assertFalse("$label/$name", controller.view().automationAllowed)

                    val stored = ActivationController(
                        store = CountingStore(token),
                        verifier = keys.verifier,
                        deviceId = deviceProvider,
                        clockStore = MemoryActivationClockStore(),
                        acceptReviewCode = true,
                        clock = { t0 },
                    )
                    stored.initialize()
                    assertFalse("$label/$name", stored.view().automationAllowed)
                    assertEquals("$label/$name", ActivationProblem.INVALID_CODE, stored.view().problem)
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun play_reviewCodePositiveAndNegativeControls_keepValidAcceptedAndWrongDeviceUnchanged() {
        runBlocking {
            val t0 = Instant.parse("2026-12-19T15:00:00Z")
            val maxDays = DeviceCode.REVIEW_MAX_DAYS.toLong()
            val valid12m = keys.issuer(issuedAt = t0).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
            val exactMax = keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(maxDays)))
            val lifetimeReview = keys.issuer(issuedAt = t0).issue(DeviceCode.REVIEW_DEVICE_ID)
            val overMaxReview = keys.paidToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(maxDays + 1)))
            val trialReview = keys.trialToken(DeviceCode.REVIEW_DEVICE_ID, t0, t0.plus(Duration.ofDays(7)))

            // Controles positivos: review code válido <= 400 dias segue aceito (com e sem deviceId).
            val positiveCases: List<Triple<String, String, () -> UUID?>> = listOf(
                Triple("12m/com-device", valid12m.token) { device },
                Triple("400d/com-device", exactMax) { device },
                Triple("12m/sem-device", valid12m.token) { null },
            )
            for ((name, token, idProvider) in positiveCases) {
                val controller = ActivationController(
                    store = CountingStore(),
                    verifier = keys.verifier,
                    deviceId = idProvider,
                    clockStore = MemoryActivationClockStore(),
                    acceptReviewCode = true,
                    clock = { t0 },
                )
                controller.initialize()
                assertEquals(name, ActivationResult.ACTIVATED, controller.activate(token))
                assertTrue(name, controller.view().paidActive)
                assertTrue(name, controller.view().automationAllowed)
                if (idProvider() == null) assertNull(name, controller.view().deviceCode)
            }

            // Controle negativo: token de outro aparelho real continua WRONG_DEVICE com acceptReviewCode = true.
            for ((name, token) in mapOf(
                "other-lifetime" to keys.issuer(issuedAt = t0).issue(otherDevice),
                "other-trial" to keys.trialToken(otherDevice, t0, t0.plus(Duration.ofDays(7))),
                "other-paid" to keys.issuer(issuedAt = t0).issuePaid(otherDevice, 1).token,
                "review-trial" to trialReview,
            )) {
                val controller = ActivationController(
                    store = CountingStore(),
                    verifier = keys.verifier,
                    deviceId = { device },
                    clockStore = MemoryActivationClockStore(),
                    acceptReviewCode = true,
                    clock = { t0 },
                )
                controller.initialize()
                assertEquals(name, ActivationResult.WRONG_DEVICE, controller.activate(token))
                assertFalse(name, controller.view().automationAllowed)

                val stored = ActivationController(
                    store = CountingStore(token),
                    verifier = keys.verifier,
                    deviceId = { device },
                    clockStore = MemoryActivationClockStore(),
                    acceptReviewCode = true,
                    clock = { t0 },
                )
                stored.initialize()
                assertEquals(name, ActivationProblem.WRONG_DEVICE, stored.view().problem)
            }

            // Controle negativo: APK direto (acceptReviewCode = false) continua recusando review tokens como WRONG_DEVICE.
            for ((name, token) in mapOf(
                "apk-12m" to valid12m.token,
                "apk-lifetime" to lifetimeReview,
                "apk-401d" to overMaxReview,
            )) {
                val apk = ActivationController(
                    store = CountingStore(),
                    verifier = keys.verifier,
                    deviceId = { device },
                    clockStore = MemoryActivationClockStore(),
                    acceptReviewCode = false,
                    clock = { t0 },
                )
                apk.initialize()
                assertEquals(name, ActivationResult.WRONG_DEVICE, apk.activate(token))
                assertFalse(name, apk.view().automationAllowed)

                val storedApk = ActivationController(
                    store = CountingStore(token),
                    verifier = keys.verifier,
                    deviceId = { device },
                    clockStore = MemoryActivationClockStore(),
                    acceptReviewCode = false,
                    clock = { t0 },
                )
                storedApk.initialize()
                assertEquals(name, ActivationProblem.WRONG_DEVICE, storedApk.view().problem)
            }

            // Controle negativo: review code válido, mas revogado, continua INVALID_CODE.
            val revokedLicenseId = UUID.randomUUID()
            val revokedReviewToken = keys.paidToken(
                DeviceCode.REVIEW_DEVICE_ID,
                t0,
                t0.plus(Duration.ofDays(30)),
                licenseId = revokedLicenseId,
            )
            val revoked = MemoryRevokedLicenseStore().apply { add(revokedLicenseId) }
            val withRevoked = ActivationController(
                store = CountingStore(),
                verifier = keys.verifier,
                deviceId = { device },
                clockStore = MemoryActivationClockStore(),
                acceptReviewCode = true,
                revokedStore = revoked,
                clock = { t0 },
            )
            withRevoked.initialize()
            assertEquals(ActivationResult.INVALID_CODE, withRevoked.activate(revokedReviewToken))
            assertFalse(withRevoked.view().automationAllowed)
        }
    }
}
