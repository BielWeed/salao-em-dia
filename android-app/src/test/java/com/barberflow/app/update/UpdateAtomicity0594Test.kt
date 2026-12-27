package com.barberflow.app.update

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateAtomicity0594Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    private data class CommitRecord(
        val puts: Set<String>,
        val removes: Set<String>,
        val viaCommit: Boolean,
    )

    private class RecordingSharedPreferences(
        private val delegate: SharedPreferences,
        private val onContains: ((String?) -> Unit)? = null,
        private val onEdit: (() -> Unit)? = null,
    ) : SharedPreferences by delegate {
        val commits: MutableList<CommitRecord> = Collections.synchronizedList(mutableListOf())

        fun clearRecords() {
            commits.clear()
        }

        override fun contains(key: String?): Boolean {
            onContains?.invoke(key)
            return delegate.contains(key)
        }

        override fun edit(): SharedPreferences.Editor {
            onEdit?.invoke()
            val inner = delegate.edit()
            val puts = LinkedHashSet<String>()
            val removes = LinkedHashSet<String>()
            return object : SharedPreferences.Editor by inner {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putString(key, value)
                    return this
                }

                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putStringSet(key, values)
                    return this
                }

                override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putInt(key, value)
                    return this
                }

                override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putLong(key, value)
                    return this
                }

                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putFloat(key, value)
                    return this
                }

                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putBoolean(key, value)
                    return this
                }

                override fun remove(key: String?): SharedPreferences.Editor {
                    if (key != null) removes += key
                    inner.remove(key)
                    return this
                }

                override fun clear(): SharedPreferences.Editor {
                    inner.clear()
                    return this
                }

                override fun commit(): Boolean {
                    val ok = inner.commit()
                    commits.add(CommitRecord(puts.toSet(), removes.toSet(), viaCommit = true))
                    return ok
                }

                override fun apply() {
                    inner.apply()
                    commits.add(CommitRecord(puts.toSet(), removes.toSet(), viaCommit = false))
                }
            }
        }
    }

    private class PrefsContextWrapper(
        base: Context,
        private val updatePrefs: SharedPreferences,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == SharedPrefsUpdateCheckStore.PREFS_NAME) updatePrefs else super.getSharedPreferences(name, mode)
    }

    @Before
    fun setUp() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        resetEnvironment()
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        rawPrefs().edit().clear().commit()
    }

    private fun rawPrefs(): SharedPreferences =
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)

    private fun resetEnvironment() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateCleanup.updatesDir(app).deleteRecursively()
        rawPrefs().edit().clear().commit()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
    }

    private fun apkBytes(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(
        versionCode: Int,
        sha256: String = sha256Hex(apkBytes(versionCode)),
        expiresAt: Long = nowMs + 86_400_000L,
    ): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sha256,
        expiresAt = expiresAt,
    )

    private fun writeCachedApk(versionCode: Int): Pair<File, VerifiedUpdate> {
        val bytes = apkBytes(versionCode)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(bytes) }
        return file to sampleUpdate(versionCode = versionCode, sha256 = sha256Hex(bytes))
    }

    private fun installScopeLockProbe(
        abandoned: MutableList<Int>,
        lockFreeFlags: MutableList<Boolean>,
        storeClearedFlags: MutableList<Boolean>,
    ) {
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandoned += id
            storeClearedFlags += (ActiveInstallSessionStore.read(app) == null)
            val probeFree = AtomicBoolean(false)
            val probeError = AtomicReference<Throwable?>(null)
            val probe = Thread {
                try {
                    UpdateRuntime.withScopeLockForTest { probeFree.set(true) }
                } catch (error: Throwable) {
                    probeError.set(error)
                }
            }.apply { isDaemon = true }
            probe.start()
            probe.join(5_000L)
            assertFalse("probe não pode ficar travado em scopeLock", probe.isAlive)
            assertNull(probeError.get())
            lockFreeFlags += probeFree.get()
        }
    }

    @Test(timeout = 30_000)
    fun `critical and multi-key store writes use commit instead of apply`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))
        val v6 = sampleUpdate(6)

        val operations = listOf(
            "writePendingPermissionReturn" to { store.writePendingPermissionReturn(6, nowMs) },
            "clearPendingPermissionReturn" to { store.clearPendingPermissionReturn() },
            "writeCachedUpdate(v6)" to { store.writeCachedUpdate(v6, 2_000L) },
            "writeCachedUpdate(null)" to { store.writeCachedUpdate(null) },
            "writeLastNotifiedVersionCode" to { store.writeLastNotifiedVersionCode(6, 2_000L) },
            "markNotificationCleared" to { store.markNotificationCleared() },
            "markNotificationWithdrawn" to { store.markNotificationWithdrawn(3_000L) },
            "admitManifestIssuedAt" to { assertTrue(store.admitManifestIssuedAt(4_000L)) },
        )

        for ((label, op) in operations) {
            recording.clearRecords()
            op()
            assertEquals("$label deve realizar exatamente 1 gravação", 1, recording.commits.size)
            assertTrue("$label deve usar commit() e nunca apply()", recording.commits[0].viaCommit)
        }

        // clearLastNotifiedVersionCode: apply() na Main thread (evita diskWrites em Application.onCreate)
        // e commit() em thread de fundo.
        recording.clearRecords()
        store.clearLastNotifiedVersionCode()
        assertEquals(1, recording.commits.size)
        assertFalse("clearLastNotifiedVersionCode na Main thread deve usar apply()", recording.commits[0].viaCommit)

        store.writeLastNotifiedVersionCode(6, 2_000L)
        recording.clearRecords()
        val bgError = AtomicReference<Throwable?>(null)
        val bgThread = Thread {
            runCatching { store.clearLastNotifiedVersionCode() }.onFailure { bgError.set(it) }
        }.apply { isDaemon = true }
        bgThread.start()
        bgThread.join(5_000L)
        assertFalse(bgThread.isAlive)
        assertNull(bgError.get())
        assertEquals(1, recording.commits.size)
        assertTrue("clearLastNotifiedVersionCode em background deve usar commit()", recording.commits[0].viaCommit)
    }

    @Test(timeout = 30_000)
    fun `commitBackgroundSuccess persists check success and failure clear in a single commit`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))

        // Caso 1: limpa falha prévia junto de check e success na mesma operação.
        store.writeLastBackgroundFailureMs(5_000L)
        recording.clearRecords()
        store.commitBackgroundSuccess(checkMs = 10_000L, successMs = 10_500L, clearFailure = true)
        assertEquals(1, recording.commits.size)
        val cleared = recording.commits[0]
        assertTrue(cleared.viaCommit)
        assertEquals(
            setOf(
                SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_CHECK_MS,
                SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_SUCCESS_MS,
            ),
            cleared.puts,
        )
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_FAILURE_MS), cleared.removes)
        assertEquals(10_000L, store.readLastBackgroundCheckMs())
        assertEquals(10_500L, store.readLastBackgroundSuccessMs())
        assertEquals(0L, store.readLastBackgroundFailureMs())

        // Caso 2: clearFailure = false preserva a falha existente na mesma operação atômica.
        store.writeLastBackgroundFailureMs(7_000L)
        recording.clearRecords()
        store.commitBackgroundSuccess(checkMs = 11_000L, successMs = 11_500L, clearFailure = false)
        assertEquals(1, recording.commits.size)
        val preserved = recording.commits[0]
        assertTrue(preserved.viaCommit)
        assertTrue(preserved.removes.isEmpty())
        assertEquals(11_000L, store.readLastBackgroundCheckMs())
        assertEquals(11_500L, store.readLastBackgroundSuccessMs())
        assertEquals(7_000L, store.readLastBackgroundFailureMs())

        // Métodos individuais continuam compatíveis.
        store.writeLastBackgroundCheckMs(12_000L)
        store.writeLastBackgroundSuccessMs(12_500L)
        store.writeLastBackgroundFailureMs(0L)
        assertEquals(12_000L, store.readLastBackgroundCheckMs())
        assertEquals(12_500L, store.readLastBackgroundSuccessMs())
        assertEquals(0L, store.readLastBackgroundFailureMs())
    }

    @Test(timeout = 30_000)
    fun `commitCheckDone persists lastCheckMs and removes lastFailureMs in a single commit`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))

        store.writeLastFailureMs(nowMs - 10_000L)
        assertEquals(nowMs - 10_000L, store.readLastFailureMs())
        recording.clearRecords()

        store.commitCheckDone(nowMs)

        assertEquals(1, recording.commits.size)
        val record = recording.commits[0]
        assertTrue(record.viaCommit)
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_CHECK_MS), record.puts)
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_FAILURE_MS), record.removes)
        assertEquals(nowMs, store.readLastCheckMs())
        assertEquals(0L, store.readLastFailureMs())
        assertFalse(rawPrefs().contains(SharedPrefsUpdateCheckStore.KEY_LAST_FAILURE_MS))
    }

    @Test(timeout = 30_000)
    fun `clearLastNotifiedVersionCode serialized against admitManifestIssuedAt never regresses watermark`() {
        val seedStore = SharedPrefsUpdateCheckStore(app)
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        assertFalse(rawPrefs().contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))

        val clearEntered = CountDownLatch(1)
        val releaseClear = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)
        val clearPrefs = RecordingSharedPreferences(
            delegate = rawPrefs(),
            onContains = { key ->
                if (key == SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT && pausedOnce.compareAndSet(false, true)) {
                    clearEntered.countDown()
                    releaseClear.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val storeA = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, clearPrefs))
        val storeB = SharedPrefsUpdateCheckStore(app)

        val admitDone = AtomicBoolean(false)
        val admitted = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)

        val clearThread = Thread({
            runCatching { storeA.clearLastNotifiedVersionCode() }.onFailure { error.compareAndSet(null, it) }
        }, "clear-watermark").apply { isDaemon = true }

        val admitThread = Thread({
            runCatching {
                admitted.set(storeB.admitManifestIssuedAt(3_000L))
                admitDone.set(true)
            }.onFailure { error.compareAndSet(null, it) }
        }, "admit-watermark").apply { isDaemon = true }

        try {
            clearThread.start()
            assertTrue("clearLastNotifiedVersionCode deve atingir contains(KEY_MAX_MANIFEST_ISSUED_AT)", clearEntered.await(5, TimeUnit.SECONDS))

            admitThread.start()
            Thread.sleep(100)
            assertFalse("admitManifestIssuedAt deve aguardar STORE_LOCK enquanto clear está em curso", admitDone.get())

            releaseClear.countDown()
            clearThread.join(5_000L)
            admitThread.join(5_000L)
            assertFalse(clearThread.isAlive)
            assertFalse(admitThread.isAlive)
            assertNull(error.get())
            assertTrue(admitted.get())
            assertEquals("marca d'água K5 não pode regredir de 3000 para 2000", 3_000L, seedStore.readMaxManifestIssuedAt())
            assertEquals(0, seedStore.readLastNotifiedVersionCode())
            assertFalse(seedStore.admitManifestIssuedAt(2_500L))
        } finally {
            releaseClear.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `writeCachedUpdate concurrent calls never regress issuedAt for the same version`() {
        val v6 = sampleUpdate(6)
        val seedStore = SharedPrefsUpdateCheckStore(app)
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)

        val oldPrefs = RecordingSharedPreferences(
            delegate = rawPrefs(),
            onEdit = {
                if (pausedOnce.compareAndSet(false, true)) {
                    oldEntered.countDown()
                    releaseOld.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val oldStore = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, oldPrefs))
        val newStore = SharedPrefsUpdateCheckStore(app)

        val newDone = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)

        val oldThread = Thread({
            runCatching { oldStore.writeCachedUpdate(v6, 2_000L) }.onFailure { error.compareAndSet(null, it) }
        }, "cache-old").apply { isDaemon = true }

        val newThread = Thread({
            runCatching {
                newStore.writeCachedUpdate(v6, 5_000L)
                newDone.set(true)
            }.onFailure { error.compareAndSet(null, it) }
        }, "cache-new").apply { isDaemon = true }

        try {
            oldThread.start()
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))

            newThread.start()
            Thread.sleep(100)
            assertFalse("segunda gravação deve aguardar STORE_LOCK", newDone.get())

            releaseOld.countDown()
            oldThread.join(5_000L)
            newThread.join(5_000L)
            assertFalse(oldThread.isAlive)
            assertFalse(newThread.isAlive)
            assertNull(error.get())
            assertEquals(5_000L, seedStore.readCachedOfferIssuedAt(6))
        } finally {
            releaseOld.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent store watermark notice and permission operations stay consistent without deadlock`() {
        val store = SharedPrefsUpdateCheckStore(app)
        val start = CountDownLatch(1)
        val done = CountDownLatch(6)
        val error = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(6)
        try {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 1..60) {
                        store.admitManifestIssuedAt(1_000L + i * 100L)
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 1..60) {
                        store.writeLastNotifiedVersionCode(6 + (i % 3), 1_000L + i * 50L)
                        store.clearLastNotifiedVersionCode()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    var lastWatermark = 0L
                    for (i in 1..120) {
                        val current = store.readMaxManifestIssuedAt()
                        assertTrue("marca d'água regrediu: $current < $lastWatermark", current >= lastWatermark)
                        lastWatermark = current
                        store.readOfferIssuedAtOrNotice(6)
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 1..60) {
                        val version = 6 + (i % 5)
                        store.writePendingPermissionReturn(version, nowMs + i)
                        store.clearPendingPermissionReturn()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 1..120) {
                        val pending = store.readPendingPermissionReturn()
                        if (pending != null) {
                            assertTrue(pending.versionCode in 6..10)
                            assertTrue(pending.requestedAtMs >= nowMs)
                        }
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 1..60) {
                        store.writeCachedUpdate(sampleUpdate(6), 1_000L + i * 20L)
                        store.commitCheckDone(nowMs + i)
                        store.commitBackgroundSuccess(nowMs + i, nowMs + i, clearFailure = i % 2 == 0)
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }

            start.countDown()
            assertTrue("operações concorrentes não podem causar deadlock", done.await(15, TimeUnit.SECONDS))
            assertNull("erro inesperado: ${error.get()}", error.get())
            assertTrue("marca d'água final deve refletir o maior carimbo admitido", store.readMaxManifestIssuedAt() >= 7_000L)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `UpdateNotification forgetPendingAfterPackageReplaced and UpdateRuntime admitReading never deadlock and preserve watermark`() {
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeLastNotifiedVersionCode(10, manifestIssuedAt = 2_000L)
        val notification = UpdateNotification(app)
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val error = AtomicReference<Throwable?>(null)

        val t1 = Thread({
            try {
                start.await(5, TimeUnit.SECONDS)
                for (i in 1..80) {
                    store.writeLastNotifiedVersionCode(10, manifestIssuedAt = 2_000L + i)
                    notification.forgetPendingAfterPackageReplaced(installedVersionCode = 5)
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "forget-notice").apply { isDaemon = true }

        val t2 = Thread({
            try {
                start.await(5, TimeUnit.SECONDS)
                for (i in 1..80) {
                    assertTrue(UpdateRuntime.admitReading(app, 3_000L + i * 10L))
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "admit-runtime").apply { isDaemon = true }

        t1.start()
        t2.start()
        start.countDown()
        assertTrue("não pode haver deadlock entre UpdateNotification.LOCK, scopeLock e STORE_LOCK", done.await(15, TimeUnit.SECONDS))
        assertNull("erro inesperado: ${error.get()}", error.get())
        assertEquals(3_800L, store.readMaxManifestIssuedAt())
        assertFalse(UpdateRuntime.admitReading(app, 3_799L))
    }

    @Test(timeout = 30_000)
    fun `abandonActiveSession clears ActiveInstallSessionStore under scopeLock and calls sessionAbandoner outside scopeLock`() {
        val (apk6, v6) = writeCachedApk(6)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        val lockFree = Collections.synchronizedList(mutableListOf<Boolean>())
        val storeCleared = Collections.synchronizedList(mutableListOf<Boolean>())
        installScopeLockProbe(abandoned, lockFree, storeCleared)

        // (a) startUpdate sem permissão
        ActiveInstallSessionStore.save(app, 81, v6, nowMs)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 81)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.startUpdate(app, v6)
        assertEquals(listOf(81), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (b) startUpdate caminho normal em beginDownloadVerifyAndInstallLocked
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        val (_, v6b) = writeCachedApk(6)
        ActiveInstallSessionStore.save(app, 82, v6b, nowMs)
        UpdateRuntime.setAwaitingInstallForTest(v6b, sessionId = 82)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> onCreated(83); 83 }
        UpdateRuntime.startUpdate(app, v6b)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(82), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (c) startUpdateIfShown sem permissão
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        ActiveInstallSessionStore.save(app, 84, v6, nowMs)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.startUpdateIfShown(app, v6)
        assertEquals(listOf(84), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (d) checkForUpdates com sessão prévia
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        ActiveInstallSessionStore.save(app, 85, v6, nowMs)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 85)
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.checkForUpdates(app)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(85), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (e) onSecondaryAction em AwaitingConfirmation expirado
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        ActiveInstallSessionStore.save(app, 86, v6, nowMs)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 86)
        UpdateRuntime.clockMillis = { v6.expiresAt }
        UpdateRuntime.onSecondaryAction(app)
        assertEquals(listOf(86), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (f) handleInstallEvent(PendingUserAction) retirado
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(v6, 2_000L)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        ActiveInstallSessionStore.save(app, 87, v6, nowMs)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 87)
        UpdateRuntime.rememberAppContext(app)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(87, Intent("test.confirm.87"), launchedFromReceiver = false),
        )
        assertEquals(listOf(87), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (g1) reconcilePersistedInstallSession com selfUpdateEnabled = false abandona fora de scopeLock
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        ActiveInstallSessionStore.save(app, 88, v6, nowMs)
        UpdateRuntime.selfUpdateEnabled = { false }
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(listOf(88), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)

        // (g2) reconcilePersistedInstallSession com sessão já instalada abandona fora de scopeLock
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        ActiveInstallSessionStore.save(app, 89, v6, nowMs)
        UpdateRuntime.installedVersionCodeProvider = { 6 }
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(listOf(89), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)
        assertTrue(apk6.parentFile != null)
    }

    @Test(timeout = 30_000)
    fun `abandonActiveSession in catch paths waits for scopeLock before clearing store and abandons outside lock`() {
        val (apk6, v6) = writeCachedApk(6)
        apk6.delete()
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        val lockFree = Collections.synchronizedList(mutableListOf<Boolean>())
        val storeCleared = Collections.synchronizedList(mutableListOf<Boolean>())
        installScopeLockProbe(abandoned, lockFree, storeCleared)

        // (a) catch (Exception): aguarda scopeLock para limpar ActiveInstallSessionStore e abandona fora do lock.
        val enteredDownloader = CountDownLatch(1)
        val throwNow = CountDownLatch(1)
        val holderAcquired = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            ActiveInstallSessionStore.save(app, 99, v6, nowMs)
            enteredDownloader.countDown()
            throwNow.await(5, TimeUnit.SECONDS)
            throw RuntimeException("boom")
        }
        val holder = Thread({
            UpdateRuntime.withScopeLockForTest {
                holderAcquired.countDown()
                releaseHolder.await(5, TimeUnit.SECONDS)
            }
        }, "scope-lock-holder").apply { isDaemon = true }

        try {
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.startUpdate(app, v6)
            assertTrue(enteredDownloader.await(5, TimeUnit.SECONDS))

            holder.start()
            assertTrue(holderAcquired.await(5, TimeUnit.SECONDS))
            throwNow.countDown()
            Thread.sleep(100)

            assertNotNull("ActiveInstallSessionStore não pode ser limpo sem scopeLock", ActiveInstallSessionStore.read(app))
            assertTrue("sessionAbandoner não pode rodar enquanto scopeLock impede a limpeza", abandoned.isEmpty())

            releaseHolder.countDown()
            holder.join(5_000L)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(listOf(99), abandoned)
            assertEquals(listOf(true), lockFree)
            assertEquals(listOf(true), storeCleared)
            assertNull(ActiveInstallSessionStore.read(app))
        } finally {
            throwNow.countDown()
            releaseHolder.countDown()
        }

        // (b) catch (CancellationException)
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            ActiveInstallSessionStore.save(app, 100, v6, nowMs)
            throw CancellationException("cancelled")
        }
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(100), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)
        assertNull(ActiveInstallSessionStore.read(app))

        // (c) catch (UpdateDownloadException CANCELLED)
        resetEnvironment()
        abandoned.clear(); lockFree.clear(); storeCleared.clear()
        installScopeLockProbe(abandoned, lockFree, storeCleared)
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            ActiveInstallSessionStore.save(app, 101, v6, nowMs)
            throw UpdateDownloadException(UpdateDownloadFailure.CANCELLED, "cancelled")
        }
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(101), abandoned)
        assertEquals(listOf(true), lockFree)
        assertEquals(listOf(true), storeCleared)
        assertNull(ActiveInstallSessionStore.read(app))
    }

    @Test(timeout = 30_000)
    fun `writePendingPermissionReturn invalidation and clearPendingPermissionReturn preserve durability under commit`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))

        // Sem marca persistida, clear não grava nada.
        store.clearPendingPermissionReturn()
        assertTrue(recording.commits.isEmpty())

        // Gravação válida usa commit().
        store.writePendingPermissionReturn(6, nowMs)
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertEquals(PendingPermissionReturn(6, nowMs), store.readPendingPermissionReturn())

        // Gravação inválida limpa a marca existente com commit().
        recording.clearRecords()
        store.writePendingPermissionReturn(0, nowMs)
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertEquals(
            setOf(
                SharedPrefsUpdateCheckStore.KEY_PENDING_PERMISSION_VERSION_CODE,
                SharedPrefsUpdateCheckStore.KEY_PENDING_PERMISSION_AT_MS,
            ),
            recording.commits[0].removes,
        )
        assertNull(store.readPendingPermissionReturn())
    }
}
