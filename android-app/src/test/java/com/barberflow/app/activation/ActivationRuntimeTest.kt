package com.barberflow.app.activation

import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.licensing.DeviceCode
import java.io.File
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ActivationRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var keys: TestKeys

    @Before fun setUp() {
        ActivationRuntime.resetForTest()
        keys = TestKeys(temporary.newFolder("vault"))
        setAndroidId("0123456789abcdef")
    }

    @After fun tearDown() {
        ActivationRuntime.resetForTest()
    }

    private fun setAndroidId(value: String?) {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, value)
    }

    private fun legacyFiles() = listOf("account.v1", "account.v1.bak", "account.v1.new")
        .map { File(context.noBackupFilesDir, it) }

    private fun writeLegacy() {
        for (f in legacyFiles()) f.writeBytes(byteArrayOf(1, 2, 3))
        context.getSharedPreferences("account_installation", Context.MODE_PRIVATE)
            .edit().putString("id", "instalacao-antiga").commit()
    }

    // ---- RF5: migração do APK antigo ----

    @Test fun migration_deletesLegacyAccountFile() = runBlocking {
        writeLegacy()
        assertTrue(legacyFiles().all { it.exists() })

        val controller = ActivationRuntime.get(context)

        assertTrue(legacyFiles().none { it.exists() })
        assertTrue(context.getSharedPreferences("account_installation", Context.MODE_PRIVATE).all.isEmpty())
        controller.initialize()
        assertFalse(controller.view().automationAllowed) // robô travado até ativar
        assertNull(controller.view().problem)
    }

    @Test fun migration_deletesKeystoreAlias_andOnceDoneDoesNotRepeat() {
        var calls = 0
        LegacyAccountMigration.cleanUp(context) { calls++ }
        assertEquals(1, calls)
        writeLegacy() // se aparecer de novo depois de limpo, a marca diz que já foi feito
        LegacyAccountMigration.cleanUp(context) { calls++ }
        assertEquals(1, calls)
    }

    @Test fun migration_failureInKeystore_neverCrashes_stillCleansFiles_andRetriesNextTime() {
        writeLegacy()
        var calls = 0
        LegacyAccountMigration.cleanUp(context) { calls++; error("keystore indisponível") }
        assertEquals(1, calls)
        assertTrue(legacyFiles().none { it.exists() })
        // sem a marca, a próxima abertura tenta de novo
        LegacyAccountMigration.cleanUp(context) { calls++ }
        assertEquals(2, calls)
    }

    @Test fun migration_withNothingToClean_isHarmless() {
        LegacyAccountMigration.cleanUp(context) { }
        assertTrue(legacyFiles().none { it.exists() })
    }

    @Test fun migration_undeletableLegacyFile_doesNotBreakGet() {
        // diretório com o nome do arquivo e conteúdo dentro: File.delete() falha
        val dir = File(context.noBackupFilesDir, "account.v1")
        dir.mkdirs()
        File(dir, "preso").writeText("x")
        val controller = ActivationRuntime.get(context) // não lança
        assertNotNull(controller)
        runBlocking { controller.initialize() }
        assertFalse(controller.view().automationAllowed)
    }

    // ---- o gate nunca lança (E8) ----

    @Test fun get_returnsSameInstance_andUsesRealDeviceCode() = runBlocking {
        val first = ActivationRuntime.get(context)
        assertTrue(first === ActivationRuntime.get(context))
        first.initialize()
        val expected = DeviceCode.format(DeviceCode.deviceIdFor("0123456789abcdef", context.packageName))
        assertEquals(expected, first.view().deviceCode)
    }

    @Test fun get_withBrokenAndroidId_isLockedWithNoDeviceId() = runBlocking {
        for (bad in listOf(null, "", "   ", "9774d56d682e549c", "0000000000000000")) {
            ActivationRuntime.resetForTest()
            setAndroidId(bad)
            val c = ActivationRuntime.get(context)
            c.initialize()
            assertEquals(bad.toString(), ActivationProblem.NO_DEVICE_ID, c.view().problem)
            assertNull(c.view().deviceCode)
            assertFalse(c.view().automationAllowed)
            assertEquals(ActivationResult.NO_DEVICE_ID, c.activate("qualquer coisa"))
        }
    }

    @Test fun get_whenStorageDirectoryThrows_returnsLockedController_andRecoversLater() = runBlocking {
        var broken = true
        val hostile = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File {
                if (broken) throw IllegalStateException("sem armazenamento")
                return super.getNoBackupFilesDir()
            }
        }
        val c = ActivationRuntime.get(hostile) // nunca lança
        c.initialize()
        assertFalse(c.view().automationAllowed)
        assertEquals(ActivationProblem.STORAGE, c.view().problem)
        broken = false
        c.initialize() // tenta de novo enquanto STORAGE
        assertNull(c.view().problem)
    }

    @Test fun get_usesBundledSaleKeys_notTestKeys() = runBlocking {
        // Token válido, mas de um kid que não está em licensing-keys.json: recusado.
        val c = ActivationRuntime.get(context)
        c.initialize()
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        assertEquals(ActivationResult.INVALID_CODE, c.activate(keys.issuer().issue(id)))
        assertFalse(c.view().automationAllowed)
        // e o APK carrega a chave de venda, nunca a de teste antiga
        assertTrue(BuildConfig.LICENSE_KEYS_JSON.contains("sed-venda-2026-12"))
        assertFalse(BuildConfig.LICENSE_KEYS_JSON.contains("bf-teste-2026-09-a"))
        assertFalse(BuildConfig.LICENSE_KEYS_JSON.contains("bf-dev"))
    }

    @Test fun publicKeys_carriesTheBundledSaleKeyAsP256() {
        // A chave de venda embutida no APK chega ao verificador como chave EC P-256 carregada.
        val loaded = ActivationRuntime.publicKeys()
        assertEquals(setOf("sed-venda-2026-12"), loaded.keys)
        val key = loaded.getValue("sed-venda-2026-12") as java.security.interfaces.ECPublicKey
        assertEquals(256, key.params.order.bitLength())
        assertEquals(256, key.params.curve.field.fieldSize)
    }

    @Test fun publicKeys_brokenInputIsEmptyNeverThrows() {
        assertTrue(ActivationRuntime.publicKeys("").isEmpty())
        assertTrue(ActivationRuntime.publicKeys("{}").isEmpty())
        assertTrue(ActivationRuntime.publicKeys("nao e json").isEmpty())
        assertTrue(ActivationRuntime.publicKeys("""{"kid":"AAAA"}""").isEmpty())
    }

    // ---- ponta a ponta com o arquivo real ----

    @Test fun fileBacked_activationSurvivesRestart() = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val first = ActivationRuntime.newController(context, keys.verifier)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.issuer().issue(id)))
        assertTrue(File(context.noBackupFilesDir, "activation.v1").isFile)

        val restarted = ActivationRuntime.newController(context, keys.verifier)
        restarted.initialize()
        assertTrue(restarted.view().automationAllowed)
    }

    @Test fun fileBacked_corruptedOrEmptyOrHugeFile_isLockedAndReactivable() = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val target = File(context.noBackupFilesDir, "activation.v1")
        val bad = listOf(
            "lixo" to "isto não é um código".toByteArray(),
            "vazio" to ByteArray(0),
            "17 KiB" to ByteArray(17 * 1024) { 'A'.code.toByte() },
            "binário" to byteArrayOf(0, -1, -2, 0x7f, 0xC3.toByte()),
        )
        for ((name, bytes) in bad) {
            target.parentFile!!.mkdirs()
            target.writeBytes(bytes)
            val c = ActivationRuntime.newController(context, keys.verifier)
            c.initialize() // não lança
            assertFalse(name, c.view().automationAllowed)
            assertTrue(name, c.view().problem != null)
            assertEquals(name, ActivationResult.ACTIVATED, c.activate(keys.issuer().issue(id)))
            assertTrue(name, c.view().automationAllowed)
            val restarted = ActivationRuntime.newController(context, keys.verifier)
            restarted.initialize()
            assertTrue(name, restarted.view().automationAllowed)
        }
    }

    @Test fun fileBacked_tokenOfAnotherDevice_neverStored() = runBlocking {
        val other = DeviceCode.deviceIdFor("fedcba9876543210", context.packageName)
        val c = ActivationRuntime.newController(context, keys.verifier)
        c.initialize()
        assertEquals(ActivationResult.WRONG_DEVICE, c.activate(keys.issuer().issue(other)))
        assertFalse(File(context.noBackupFilesDir, "activation.v1").exists())
    }

    @Test fun emptyVerifier_locksEverything() = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val c = ActivationRuntime.newController(context, LicenseVerifier(emptyMap()))
        c.initialize()
        assertEquals(ActivationResult.INVALID_CODE, c.activate(keys.issuer().issue(id)))
    }

    @Test fun deviceId_whenInitiallyNull_isRetriedLaterAndCachedOnceAvailable() = runBlocking {
        setAndroidId(null)
        val c = ActivationRuntime.newController(context, keys.verifier)
        c.initialize()
        assertEquals(ActivationProblem.NO_DEVICE_ID, c.view().problem)
        assertNull(c.view().deviceCode)
        assertEquals(ActivationResult.NO_DEVICE_ID, c.activate("qualquer coisa"))

        // Assim que ANDROID_ID fica disponível, a próxima leitura recupera sem guardar null para sempre.
        setAndroidId("0123456789abcdef")
        val expectedId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        assertNull(c.view().problem)
        assertEquals(DeviceCode.format(expectedId), c.view().deviceCode)
        assertEquals(ActivationResult.ACTIVATED, c.activate(keys.issuer().issue(expectedId)))
        assertTrue(c.view().automationAllowed)

        // Depois de lido com sucesso, o valor não-nulo continua em cache no processo.
        setAndroidId(null)
        assertEquals(DeviceCode.format(expectedId), c.view().deviceCode)
        assertTrue(c.view().automationAllowed)
    }

    // ---- teste grátis ponta a ponta com os arquivos reais (emenda 4) ----

    private val trialStart = java.time.Instant.parse("2026-12-19T12:00:00Z")

    @Test fun fileBacked_trial_savesClockInItsOwnFile_andSurvivesRestartAndDeactivate(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        var now = trialStart
        val first = ActivationRuntime.newController(context, keys.verifier) { now }
        first.initialize()
        val expires = trialStart.plus(java.time.Duration.ofDays(7))
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.trialToken(id, trialStart, expires)))
        val clockFile = File(context.noBackupFilesDir, "activation-clock.v1")
        assertTrue("o relógio do teste mora em arquivo próprio", clockFile.isFile)
        assertTrue(File(context.noBackupFilesDir, "activation.v1").isFile)

        now = expires.plus(java.time.Duration.ofHours(1))
        assertFalse(first.view().automationAllowed)
        // O salto só é gravado depois de o relógio andar junto com o tempo desde que o celular ligou.
        val wait = java.time.Duration.ofHours(7)
        now = now.plus(wait)
        ShadowSystemClock.advanceBy(wait)
        first.checkpointClock()
        now = trialStart.plus(java.time.Duration.ofDays(1)) // relógio atrasado + processo novo
        val restarted = ActivationRuntime.newController(context, keys.verifier) { now }
        restarted.initialize()
        assertFalse(restarted.view().automationAllowed)
        assertEquals(ActivationProblem.TRIAL_EXPIRED, restarted.view().problem)

        restarted.deactivate()
        assertFalse(File(context.noBackupFilesDir, "activation.v1").exists())
        assertTrue("apagar o código não apaga o relógio", clockFile.isFile)
    }

    @Test fun fileBacked_permanent_neverCreatesNorReadsTheClockFile(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val clockFile = File(context.noBackupFilesDir, "activation-clock.v1")
        clockFile.parentFile!!.mkdirs()
        clockFile.deleteRecursively()
        val first = ActivationRuntime.newController(context, keys.verifier)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.issuer().issue(id)))
        first.checkpointClock()
        assertFalse("permanente não grava relógio nenhum", clockFile.exists())

        // E um arquivo de relógio estragado ou absurdo não toca no permanente.
        val hostile = listOf(
            "lixo" to "isto não é um instante".toByteArray(),
            "2099" to "4070908800000".toByteArray(),
            "vazio" to ByteArray(0),
        )
        for ((name, bytes) in hostile) {
            clockFile.writeBytes(bytes)
            val restarted = ActivationRuntime.newController(context, keys.verifier)
            restarted.initialize()
            assertTrue(name, restarted.view().automationAllowed)
        }
        clockFile.delete()
        // pasta no lugar do arquivo do relógio
        clockFile.mkdirs()
        val restarted = ActivationRuntime.newController(context, keys.verifier)
        restarted.initialize()
        assertTrue("pasta no lugar do relógio", restarted.view().automationAllowed)
        clockFile.delete()
        Unit
    }

    @Test fun fileBacked_permanentOverTrial_replacesTheFile_andTheRobotComesBack(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        var now = trialStart
        val c = ActivationRuntime.newController(context, keys.verifier) { now }
        c.initialize()
        val expires = trialStart.plus(java.time.Duration.ofDays(7))
        val trialCode = keys.trialToken(id, trialStart, expires)
        assertEquals(ActivationResult.ACTIVATED, c.activate(trialCode))
        now = expires.plus(java.time.Duration.ofDays(3))
        assertFalse(c.view().automationAllowed)
        val forever = keys.issuer().issue(id)
        assertEquals(ActivationResult.ACTIVATED, c.activate(forever))
        assertEquals(forever, File(context.noBackupFilesDir, "activation.v1").readText())
        assertTrue(c.view().automationAllowed)
        Unit
    }

    @Test fun fileBacked_defaultRuntimeFollowsPlayDistributionFlagForReviewCode(): Unit = runBlocking {
        val now = trialStart
        val issued = keys.issuer(issuedAt = now).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        val c = ActivationRuntime.newController(context, keys.verifier) { now }
        c.initialize()
        val result = c.activate(issued.token)
        if (BuildConfig.PLAY_DISTRIBUTION) {
            assertEquals(ActivationResult.ACTIVATED, result)
            assertTrue(c.view().paidActive)
            assertTrue(File(context.noBackupFilesDir, "activation.v1").isFile)
        } else {
            assertEquals(ActivationResult.WRONG_DEVICE, result)
            assertFalse(c.view().automationAllowed)
            assertFalse(File(context.noBackupFilesDir, "activation.v1").exists())
        }
        Unit
    }

    @Test fun fileBacked_reviewCodeOnPlay_survivesRestart_expires_andIsRejectedByApk(): Unit = runBlocking {
        var now = trialStart
        val issued = keys.issuer(issuedAt = now).issuePaid(DeviceCode.REVIEW_DEVICE_ID, 12)
        val first = ActivationRuntime.newController(context, keys.verifier, acceptReviewCode = true) { now }
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(issued.token))
        assertTrue(File(context.noBackupFilesDir, "activation.v1").isFile)
        assertTrue(File(context.noBackupFilesDir, "activation-clock.v1").isFile)

        val reopenedPlay = ActivationRuntime.newController(context, keys.verifier, acceptReviewCode = true) { now }
        reopenedPlay.initialize()
        assertTrue(reopenedPlay.view().automationAllowed)
        assertTrue(reopenedPlay.view().paidActive)
        assertEquals(issued.expiresAt, reopenedPlay.view().expiresAt)

        val reopenedApk = ActivationRuntime.newController(context, keys.verifier, acceptReviewCode = false) { now }
        reopenedApk.initialize()
        assertFalse(reopenedApk.view().automationAllowed)
        assertEquals(ActivationProblem.WRONG_DEVICE, reopenedApk.view().problem)

        now = issued.expiresAt
        assertFalse(reopenedPlay.view().automationAllowed)
        assertEquals(ActivationProblem.PAID_EXPIRED, reopenedPlay.view().problem)
        Unit
    }

    @Test fun fileBacked_paidAndTrialOverCorruptedEmptyOrHugeFile_activateAndSurviveRestart(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val target = File(context.noBackupFilesDir, "activation.v1")
        val clockFile = File(context.noBackupFilesDir, "activation-clock.v1")
        val now = trialStart
        val bad = listOf(
            "vazio" to ByteArray(0),
            "17 KiB" to ByteArray(17 * 1024) { 'A'.code.toByte() },
            "binário" to byteArrayOf(0, -1, -2, 0x7f, 0xC3.toByte()),
        )
        for ((name, bytes) in bad) {
            target.parentFile!!.mkdirs()
            clockFile.delete()
            target.writeBytes(bytes)
            val paidController = ActivationRuntime.newController(context, keys.verifier) { now }
            paidController.initialize()
            assertFalse(name, paidController.view().automationAllowed)
            assertEquals(name, ActivationProblem.STORAGE, paidController.view().problem)
            assertTrue("$name (corrompido)", paidController.view().storageCorrupted)
            val paidCode = keys.paidToken(id, now, now.plus(java.time.Duration.ofDays(30)))
            assertEquals("$name (pago)", ActivationResult.ACTIVATED, paidController.activate(paidCode))
            assertTrue("$name (pago)", paidController.view().paidActive)
            assertNull("$name (pago)", paidController.view().problem)
            val paidRestarted = ActivationRuntime.newController(context, keys.verifier) { now }
            paidRestarted.initialize()
            assertTrue("$name (pago após reinício)", paidRestarted.view().paidActive)

            clockFile.delete()
            target.writeBytes(bytes)
            val trialController = ActivationRuntime.newController(context, keys.verifier) { now }
            trialController.initialize()
            assertFalse(name, trialController.view().automationAllowed)
            assertEquals(name, ActivationProblem.STORAGE, trialController.view().problem)
            assertTrue("$name (corrompido)", trialController.view().storageCorrupted)
            val trialCode = keys.trialToken(id, now, now.plus(java.time.Duration.ofDays(7)))
            assertEquals("$name (teste)", ActivationResult.ACTIVATED, trialController.activate(trialCode))
            assertTrue("$name (teste)", trialController.view().trialActive)
            assertNull("$name (teste)", trialController.view().problem)
            val trialRestarted = ActivationRuntime.newController(context, keys.verifier) { now }
            trialRestarted.initialize()
            assertTrue("$name (teste após reinício)", trialRestarted.view().trialActive)
        }
        Unit
    }

    @Test fun fileBacked_expiredPaidAndTrialOverCorruptedFile_remainRefusedWithoutOverwriting(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val target = File(context.noBackupFilesDir, "activation.v1")
        val clockFile = File(context.noBackupFilesDir, "activation-clock.v1")
        val now = trialStart
        val expiredPaid = keys.paidToken(
            id,
            now.minus(java.time.Duration.ofDays(40)),
            now.minus(java.time.Duration.ofDays(10)),
        )
        val expiredTrial = keys.trialToken(
            id,
            now.minus(java.time.Duration.ofDays(10)),
            now.minus(java.time.Duration.ofDays(3)),
        )
        val bad = listOf(
            "vazio" to ByteArray(0),
            "17 KiB" to ByteArray(17 * 1024) { 'A'.code.toByte() },
            "binário" to byteArrayOf(0, -1, -2, 0x7f, 0xC3.toByte()),
        )
        for ((name, bytes) in bad) {
            target.parentFile!!.mkdirs()
            clockFile.delete()
            target.writeBytes(bytes)
            val c = ActivationRuntime.newController(context, keys.verifier) { now }
            c.initialize()
            assertEquals(name, ActivationProblem.STORAGE, c.view().problem)
            assertEquals("$name (pago vencido)", ActivationResult.PAID_EXPIRED, c.activate(expiredPaid))
            assertTrue("$name (pago vencido não sobrescreve)", target.readBytes().contentEquals(bytes))
            assertEquals("$name (teste vencido)", ActivationResult.TRIAL_EXPIRED, c.activate(expiredTrial))
            assertTrue("$name (teste vencido não sobrescreve)", target.readBytes().contentEquals(bytes))
            assertFalse(name, c.view().automationAllowed)
            assertEquals(name, ActivationProblem.STORAGE, c.view().problem)
        }
        Unit
    }

    @Test fun realReadFailure_refusesPaidAndTrialWithStorageWithoutWriting(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val now = trialStart
        val paidCode = keys.paidToken(id, now, now.plus(java.time.Duration.ofDays(30)))
        val trialCode = keys.trialToken(id, now, now.plus(java.time.Duration.ofDays(7)))

        var writes = 0
        val failingStore = object : ActivationStore {
            override fun read(): String? = throw ActivationStorageException()
            override fun write(value: String) { writes++ }
            override fun clear() = Unit
        }
        val controller = ActivationController(
            store = failingStore,
            verifier = keys.verifier,
            deviceId = { id },
            clockStore = MemoryActivationClockStore(),
            clock = { now },
        )
        controller.initialize()
        assertEquals(ActivationProblem.STORAGE, controller.view().problem)
        assertFalse(controller.view().storageCorrupted)
        assertEquals(ActivationResult.STORAGE, controller.activate(paidCode))
        assertEquals(ActivationResult.STORAGE, controller.activate(trialCode))
        assertEquals(0, writes)
        assertFalse(controller.view().automationAllowed)

        // Também com FileActivationStore real quando o caminho falha na leitura (pasta no lugar do arquivo).
        val target = File(context.noBackupFilesDir, "activation.v1")
        try {
            target.deleteRecursively()
            target.mkdirs()
            val real = ActivationRuntime.newController(context, keys.verifier) { now }
            real.initialize()
            assertEquals(ActivationProblem.STORAGE, real.view().problem)
            assertFalse(real.view().storageCorrupted)
            assertEquals(ActivationResult.STORAGE, real.activate(paidCode))
            assertEquals(ActivationResult.STORAGE, real.activate(trialCode))
            assertTrue("falha real de leitura não pode sobrescrever o caminho", target.isDirectory)
        } finally {
            target.deleteRecursively()
        }
        Unit
    }

    @Test fun fileBacked_deactivate_writesRevokedFile_andBlocksReusingSameTokenAfterRestart(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activationFile = File(context.noBackupFilesDir, "activation.v1")
        val revokedFile = File(context.noBackupFilesDir, ActivationRuntime.REVOKED_FILE_NAME)
        val firstToken = keys.issuer(issuedAt = trialStart).issue(id)

        val first = ActivationRuntime.newController(context, keys.verifier)
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(firstToken))
        first.deactivate()
        assertFalse(activationFile.exists())
        assertTrue(revokedFile.isFile)

        val restarted = ActivationRuntime.newController(context, keys.verifier)
        restarted.initialize()
        assertEquals(ActivationResult.INVALID_CODE, restarted.activate(firstToken))

        // Restaurar o arquivo antigo não libera a licença já revogada.
        activationFile.writeText(firstToken)
        val restored = ActivationRuntime.newController(context, keys.verifier)
        restored.initialize()
        assertFalse(restored.view().automationAllowed)
        assertEquals(ActivationProblem.INVALID_CODE, restored.view().problem)

        val secondToken = keys.issuer(issuedAt = trialStart.plus(java.time.Duration.ofDays(1))).issue(id)
        assertEquals(ActivationResult.ACTIVATED, restored.activate(secondToken))
        assertTrue(restored.view().automationAllowed)
        Unit
    }

    @Test fun fileBacked_pendingJump_persistsInSiblingJumpFile_andSurvivesRestart(): Unit = runBlocking {
        val id = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val clockFile = File(context.noBackupFilesDir, ActivationRuntime.CLOCK_FILE_NAME)
        val jumpFile = File(context.noBackupFilesDir, "activation-clock-jump.v1")
        var now = trialStart
        val expires = trialStart.plus(java.time.Duration.ofDays(7))

        val first = ActivationRuntime.newController(context, keys.verifier) { now }
        first.initialize()
        assertEquals(ActivationResult.ACTIVATED, first.activate(keys.trialToken(id, trialStart, expires)))

        now = expires.plus(java.time.Duration.ofHours(1))
        assertFalse(first.view().automationAllowed)
        assertTrue(first.view().clockJumpPending)
        assertFalse("view() não cria o arquivo de salto", jumpFile.exists())

        first.checkpointClock()
        assertTrue("checkpointClock() cria activation-clock-jump.v1", jumpFile.isFile)

        val halfWait = java.time.Duration.ofHours(3)
        now = now.plus(halfWait)
        ShadowSystemClock.advanceBy(halfWait)
        first.checkpointClock()
        assertEquals(trialStart, FileActivationClockStore(clockFile).read())

        val second = ActivationRuntime.newController(context, keys.verifier) { now }
        second.initialize()
        assertFalse(second.view().automationAllowed)
        assertTrue(second.view().clockJumpPending)
        assertTrue(second.expiredByUnconfirmedClock())

        now = now.plus(halfWait)
        ShadowSystemClock.advanceBy(halfWait)
        second.checkpointClock()
        assertFalse("ao confirmar o salto, remove activation-clock-jump.v1", jumpFile.exists())
        assertFalse(second.expiredByUnconfirmedClock())
        assertEquals(expires, FileActivationClockStore(clockFile).read())
        Unit
    }
}
