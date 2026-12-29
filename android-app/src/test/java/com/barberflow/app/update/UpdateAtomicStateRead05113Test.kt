package com.barberflow.app.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Item 2 de `0.5.113`: leitura atomica das quatro chaves do ultimo aviso sob `STORE_LOCK`,
 * protegendo `readLastNotifiedState()`, os quatro getters publicos individuais e os callers
 * multi-chave em [UpdateNotification] e [UpdateRuntime] contra estado rasgado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateAtomicStateRead05113Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val notifications: NotificationManager
        get() = app.getSystemService(NotificationManager::class.java)

    private lateinit var testConfig: UpdateConfiguration
    private val baseNowMs = 1_800_000_000_000L

    private data class GetterCase(
        val label: String,
        val write: (SharedPrefsUpdateCheckStore) -> Unit,
        val read: (SharedPrefsUpdateCheckStore) -> Any,
        val expected: Any,
    )

    private class SpySharedPreferences(
        private val delegate: SharedPreferences,
        private val onAfterRead: ((String?) -> Unit)? = null,
        private val onEdit: (() -> Unit)? = null,
    ) : SharedPreferences by delegate {
        val noticeReadKeys: MutableList<String> = Collections.synchronizedList(mutableListOf())

        private fun recordIfNoticeKey(key: String?) {
            if (key != null && key in NOTICE_KEYS) {
                noticeReadKeys.add(key)
            }
        }

        override fun getInt(key: String?, defValue: Int): Int {
            val value = delegate.getInt(key, defValue)
            recordIfNoticeKey(key)
            onAfterRead?.invoke(key)
            return value
        }

        override fun getLong(key: String?, defValue: Long): Long {
            val value = delegate.getLong(key, defValue)
            recordIfNoticeKey(key)
            onAfterRead?.invoke(key)
            return value
        }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            val value = delegate.getBoolean(key, defValue)
            recordIfNoticeKey(key)
            onAfterRead?.invoke(key)
            return value
        }

        override fun edit(): SharedPreferences.Editor {
            onEdit?.invoke()
            return delegate.edit()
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
        rawPrefs().edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
    }

    private fun rawPrefs(): SharedPreferences =
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)

    private fun resetEnvironment() {
        UpdateRuntime.resetForTest()
        rawPrefs().edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        shadowOf(notifications).setNotificationsEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { baseNowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
    }

    private fun sampleUpdate(versionCode: Int): VerifiedUpdate {
        val bytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, versionCode.toByte())
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()
        return VerifiedUpdate(
            versionCode = versionCode,
            versionName = "0.5.$versionCode",
            downloadUrl = "https://updates.example.test/v$versionCode.apk",
            sha256 = sha256,
            expiresAt = baseNowMs + 86_400_000L,
        )
    }

    private fun countSublist(list: List<String>, sub: List<String>): Int {
        var count = 0
        var i = 0
        while (i <= list.size - sub.size) {
            if (list.subList(i, i + sub.size) == sub) {
                count++
                i += sub.size
            } else {
                i++
            }
        }
        return count
    }

    private fun runWithBlockedWriterOnVersionRead(
        triggerOnReadNumber: Int = 1,
        writerAction: (SharedPrefsUpdateCheckStore) -> Unit,
        readerAction: (SpySharedPreferences) -> Unit,
    ): Pair<Boolean, SpySharedPreferences> {
        val writerStore = SharedPrefsUpdateCheckStore(app)
        val versionReads = AtomicInteger(0)
        val writerStarted = AtomicBoolean(false)
        val writerFinishedInsideRead = AtomicBoolean(false)
        val writerError = AtomicReference<Throwable?>(null)
        val writerRef = AtomicReference<Thread?>(null)
        val spy = SpySharedPreferences(
            delegate = rawPrefs(),
            onAfterRead = { key ->
                if (key == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE &&
                    versionReads.incrementAndGet() == triggerOnReadNumber
                ) {
                    writerStarted.set(true)
                    val writer = Thread({
                        runCatching { writerAction(writerStore) }
                            .onFailure { writerError.compareAndSet(null, it) }
                    }, "atomic-read-writer").apply { isDaemon = true }
                    writerRef.set(writer)
                    writer.start()
                    writer.join(150L)
                    writerFinishedInsideRead.set(!writer.isAlive)
                }
            },
        )
        try {
            readerAction(spy)
        } finally {
            writerRef.get()?.join(5_000L)
        }
        assertNull("erro inesperado na thread writer: ${writerError.get()}", writerError.get())
        assertTrue("hook de leitura deve ter disparado a thread writer", writerStarted.get())
        assertFalse("thread writer deve ter terminado apos liberacao de STORE_LOCK", writerRef.get()?.isAlive == true)
        return writerFinishedInsideRead.get() to spy
    }

    @Test(timeout = 30_000)
    fun `readLastNotifiedState returns consistent snapshot and blocks concurrent write withdrawal and clear`() {
        val writerStore = SharedPrefsUpdateCheckStore(app)

        // (a) Escritor tenta gravar nova versao enquanto readLastNotifiedState le as quatro chaves.
        writerStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        var snapshotA: LastNotifiedState? = null
        val (finishedDuringA, spyA) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.writeLastNotifiedVersionCode(7, manifestIssuedAt = 4_000L) },
            readerAction = { spy ->
                snapshotA = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, spy)).readLastNotifiedState()
            },
        )
        assertFalse("writeLastNotifiedVersionCode deve aguardar STORE_LOCK durante readLastNotifiedState", finishedDuringA)
        assertEquals(LastNotifiedState(6, 2_000L, 0L, false), snapshotA)
        assertEquals(NOTICE_KEYS_ORDER, spyA.noticeReadKeys.toList())
        assertEquals(LastNotifiedState(7, 4_000L, 0L, false), writerStore.readLastNotifiedState())

        // (b) Escritor tenta marcar retirada enquanto readLastNotifiedState le as quatro chaves.
        var snapshotB: LastNotifiedState? = null
        val (finishedDuringB, spyB) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.markNotificationWithdrawn(5_000L) },
            readerAction = { spy ->
                snapshotB = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, spy)).readLastNotifiedState()
            },
        )
        assertFalse("markNotificationWithdrawn deve aguardar STORE_LOCK durante readLastNotifiedState", finishedDuringB)
        assertEquals(LastNotifiedState(7, 4_000L, 0L, false), snapshotB)
        assertEquals(NOTICE_KEYS_ORDER, spyB.noticeReadKeys.toList())
        assertEquals(LastNotifiedState(7, 4_000L, 5_000L, true), writerStore.readLastNotifiedState())

        // (c) Escritor tenta limpar o aviso enquanto readLastNotifiedState le as quatro chaves.
        var snapshotC: LastNotifiedState? = null
        val (finishedDuringC, spyC) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.clearLastNotifiedVersionCode() },
            readerAction = { spy ->
                snapshotC = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, spy)).readLastNotifiedState()
            },
        )
        assertFalse("clearLastNotifiedVersionCode deve aguardar STORE_LOCK durante readLastNotifiedState", finishedDuringC)
        assertEquals(LastNotifiedState(7, 4_000L, 5_000L, true), snapshotC)
        assertEquals(NOTICE_KEYS_ORDER, spyC.noticeReadKeys.toList())
        assertEquals(LastNotifiedState(0, 0L, 0L, false), writerStore.readLastNotifiedState())
    }

    @Test(timeout = 30_000)
    fun `individual public notice getters acquire STORE_LOCK and wait for active writer`() {
        val cases = listOf(
            GetterCase(
                label = "readLastNotifiedVersionCode",
                write = { it.writeLastNotifiedVersionCode(7, manifestIssuedAt = 4_000L) },
                read = { it.readLastNotifiedVersionCode() },
                expected = 7,
            ),
            GetterCase(
                label = "readLastNotifiedManifestIssuedAt",
                write = { it.writeLastNotifiedVersionCode(7, manifestIssuedAt = 4_000L) },
                read = { it.readLastNotifiedManifestIssuedAt() },
                expected = 4_000L,
            ),
            GetterCase(
                label = "readLastNotifiedWithdrawnIssuedAt",
                write = { it.markNotificationWithdrawn(5_000L) },
                read = { it.readLastNotifiedWithdrawnIssuedAt() },
                expected = 5_000L,
            ),
            GetterCase(
                label = "isNotificationCleared",
                write = { it.markNotificationCleared() },
                read = { it.isNotificationCleared() },
                expected = true,
            ),
        )

        for (case in cases) {
            resetEnvironment()
            SharedPrefsUpdateCheckStore(app).writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
            val writerEntered = CountDownLatch(1)
            val releaseWriter = CountDownLatch(1)
            val pausedOnce = AtomicBoolean(false)
            val writerPrefs = SpySharedPreferences(
                delegate = rawPrefs(),
                onEdit = {
                    if (pausedOnce.compareAndSet(false, true)) {
                        writerEntered.countDown()
                        releaseWriter.await(5, TimeUnit.SECONDS)
                    }
                },
            )
            val writerStore = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, writerPrefs))
            val readerStore = SharedPrefsUpdateCheckStore(app)
            val readerDone = CountDownLatch(1)
            val readerValue = AtomicReference<Any?>(null)
            val error = AtomicReference<Throwable?>(null)

            val writerThread = Thread({
                runCatching { case.write(writerStore) }.onFailure { error.compareAndSet(null, it) }
            }, "writer-${case.label}").apply { isDaemon = true }

            val readerThread = Thread({
                runCatching {
                    readerValue.set(case.read(readerStore))
                    readerDone.countDown()
                }.onFailure { error.compareAndSet(null, it) }
            }, "reader-${case.label}").apply { isDaemon = true }

            try {
                writerThread.start()
                assertTrue("${case.label}: writer deve entrar em edit() sob STORE_LOCK", writerEntered.await(5, TimeUnit.SECONDS))

                readerThread.start()
                assertFalse(
                    "${case.label} deve aguardar STORE_LOCK enquanto writer esta em curso",
                    readerDone.await(150L, TimeUnit.MILLISECONDS),
                )

                releaseWriter.countDown()
                writerThread.join(5_000L)
                readerThread.join(5_000L)
                assertFalse(writerThread.isAlive)
                assertFalse(readerThread.isAlive)
                assertNull("${case.label}: erro inesperado ${error.get()}", error.get())
                assertEquals("${case.label} deve observar o valor gravado apos liberar STORE_LOCK", case.expected, readerValue.get())
            } finally {
                releaseWriter.countDown()
                writerThread.join(5_000L)
                readerThread.join(5_000L)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent writer and reader never observe torn LastNotifiedState`() {
        val store = SharedPrefsUpdateCheckStore(app)
        val validStates = setOf(
            LastNotifiedState(0, 0L, 0L, false),
            LastNotifiedState(10, 1_000L, 0L, false),
            LastNotifiedState(10, 1_000L, 1_500L, true),
            LastNotifiedState(11, 2_000L, 0L, false),
            LastNotifiedState(11, 2_000L, 0L, true),
        )
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val writerDone = AtomicBoolean(false)
        val readCount = AtomicInteger(0)
        val error = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(100) {
                        store.writeLastNotifiedVersionCode(10, manifestIssuedAt = 1_000L)
                        store.markNotificationWithdrawn(1_500L)
                        store.writeLastNotifiedVersionCode(11, manifestIssuedAt = 2_000L)
                        store.markNotificationCleared()
                        store.clearLastNotifiedVersionCode()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    writerDone.set(true)
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    while (!writerDone.get() || readCount.get() < 200) {
                        val state = store.readLastNotifiedState()
                        assertTrue("estado rasgado observado: $state", state in validStates)
                        readCount.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue("concorrencia entre writer e reader nao pode travar", done.await(15, TimeUnit.SECONDS))
            assertNull("erro inesperado: ${error.get()}", error.get())
            assertTrue("reader deve executar ao menos 200 leituras", readCount.get() >= 200)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `UpdateNotification multi-key paths read notice state atomically in one batch`() {
        val v6 = sampleUpdate(6)
        val seedStore = SharedPrefsUpdateCheckStore(app)

        // (a) notifyIfNew: retirada concorrente nao pode rasgar (versionCode, manifestIssuedAt, withdrawnIssuedAt).
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        var posted = true
        val (notifyFinishedDuring, notifySpy) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.markNotificationWithdrawn(2_500L) },
            readerAction = { spy ->
                posted = UpdateNotification(PrefsContextWrapper(app, spy)).notifyIfNew(
                    update = v6,
                    installedVersionCode = 5,
                    manifestIssuedAt = 3_000L,
                )
            },
        )
        assertFalse("notifyIfNew deve bloquear writer em STORE_LOCK durante leitura do estado", notifyFinishedDuring)
        assertFalse("notifyIfNew nao deve republicar v6 com snapshot rasgado", posted)
        assertEquals(1, notifySpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE })
        assertEquals(1, notifySpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_WITHDRAWN_ISSUED_AT })
        assertEquals(1, notifySpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED })
        assertEquals(1, countSublist(notifySpy.noticeReadKeys, NOTICE_KEYS_ORDER))

        // (b) clearIfInstalled: markNotificationCleared concorrente nao pode rasgar (versionCode, cleared).
        resetEnvironment()
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        var clearedInstalled = false
        val (installedFinishedDuring, installedSpy) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.markNotificationCleared() },
            readerAction = { spy ->
                clearedInstalled = UpdateNotification(PrefsContextWrapper(app, spy))
                    .clearIfInstalled(installedVersionCode = 6)
            },
        )
        assertFalse("clearIfInstalled deve bloquear writer em STORE_LOCK durante leitura do estado", installedFinishedDuring)
        assertTrue("clearIfInstalled deve decidir com snapshot consistente (cleared=false)", clearedInstalled)
        assertEquals(NOTICE_KEYS_ORDER, installedSpy.noticeReadKeys.toList())

        // (c) clearIfWithdrawn: writeLastNotifiedVersionCode concorrente nao pode rasgar (versionCode, cleared, manifestIssuedAt).
        resetEnvironment()
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        assertTrue(seedStore.admitManifestIssuedAt(3_000L))
        var clearedWithdrawn = false
        val (withdrawnFinishedDuring, withdrawnSpy) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.writeLastNotifiedVersionCode(7, manifestIssuedAt = 4_000L) },
            readerAction = { spy ->
                clearedWithdrawn = UpdateNotification(PrefsContextWrapper(app, spy)).clearIfWithdrawn(
                    installedVersionCode = 5,
                    readingIssuedAt = 3_000L,
                    expectedNotifiedVersionCode = 6,
                    expectedNotifiedIssuedAt = 2_000L,
                )
            },
        )
        assertFalse("clearIfWithdrawn deve bloquear writer em STORE_LOCK durante leitura do estado", withdrawnFinishedDuring)
        assertTrue("clearIfWithdrawn deve decidir com snapshot consistente (6, 2_000L, false)", clearedWithdrawn)
        assertEquals(1, withdrawnSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE })
        assertEquals(1, withdrawnSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_WITHDRAWN_ISSUED_AT })
        assertEquals(1, withdrawnSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED })
        assertEquals(1, countSublist(withdrawnSpy.noticeReadKeys, NOTICE_KEYS_ORDER))
    }

    @Test(timeout = 30_000)
    fun `UpdateRuntime readNotifiedSnapshotLocked and hydrate check read notice state atomically`() {
        val v6 = sampleUpdate(6)
        val seedStore = SharedPrefsUpdateCheckStore(app)

        // (a) readNotifiedSnapshotLocked via publishBackgroundNoUpdateWithNoticeSnapshot.
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        var bgResult: UpdateRuntime.BackgroundNoUpdateResult? = null
        val (bgFinishedDuring, bgSpy) = runWithBlockedWriterOnVersionRead(
            writerAction = { it.writeLastNotifiedVersionCode(7, manifestIssuedAt = 4_000L) },
            readerAction = { spy ->
                bgResult = UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot(
                    context = PrefsContextWrapper(app, spy),
                    readingIssuedAt = 3_000L,
                )
            },
        )
        assertFalse("readNotifiedSnapshotLocked deve bloquear writer em STORE_LOCK", bgFinishedDuring)
        assertTrue(bgResult?.admitted == true)
        assertEquals(UpdateRuntime.NotifiedNoticeSnapshot(6, 2_000L), bgResult?.noticeSnapshot)
        assertEquals(1, bgSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE })
        assertEquals(1, bgSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_WITHDRAWN_ISSUED_AT })
        assertEquals(1, bgSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED })
        assertEquals(1, countSublist(bgSpy.noticeReadKeys, NOTICE_KEYS_ORDER))

        // (b) shouldClearWithdrawnNoticeInHydrateLocked (2a leitura apos clearIfInstalled em ensureStartupCleanup).
        resetEnvironment()
        seedStore.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        seedStore.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        assertTrue(seedStore.admitManifestIssuedAt(3_000L))
        val (hydrateFinishedDuring, hydrateSpy) = runWithBlockedWriterOnVersionRead(
            triggerOnReadNumber = 2,
            writerAction = { it.writeLastNotifiedVersionCode(6, manifestIssuedAt = 4_000L) },
            readerAction = { spy ->
                UpdateRuntime.ensureStartupCleanup(PrefsContextWrapper(app, spy))
            },
        )
        assertFalse("shouldClearWithdrawnNoticeInHydrateLocked deve bloquear writer em STORE_LOCK", hydrateFinishedDuring)
        assertEquals(4, hydrateSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE })
        assertEquals(4, hydrateSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_WITHDRAWN_ISSUED_AT })
        assertEquals(4, hydrateSpy.noticeReadKeys.count { it == SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED })
        assertEquals(4, countSublist(hydrateSpy.noticeReadKeys, NOTICE_KEYS_ORDER))
    }

    companion object {
        private val NOTICE_KEYS_ORDER = listOf(
            SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE,
            SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_MANIFEST_ISSUED_AT,
            SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_WITHDRAWN_ISSUED_AT,
            SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED,
        )
        private val NOTICE_KEYS = NOTICE_KEYS_ORDER.toSet()
    }
}
