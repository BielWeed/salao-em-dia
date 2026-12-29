package com.barberflow.app.messaging

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.BackendBusyException
import android.security.keystore.UserNotAuthenticatedException
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.Key
import java.security.SecureRandom
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [28])
class DispatcherCacheReadResultDump05116Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val diaryPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE)
    private val bancoPrefs: SharedPreferences
        get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val cacheFile: File
        get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)
    private val originalListenerBackground = WhatsAppNotificationService.background

    private val baseClock = 1_760_000_000_000L
    private val chat0 = "wa:" + "a".repeat(64)
    private val chat1 = "wa:" + "b".repeat(64)

    @Before
    fun setUp() {
        ShadowLog.clear()
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        bancoPrefs.edit().clear().commit()
        WhatsAppNotificationService.activeInstance = null
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        WhatsAppNotificationService.activeInstance = null
        MessagingSettings(context).setListenerConnected(false)
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        bancoPrefs.edit().clear().commit()
        ShadowLog.clear()
    }

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FakeKeyStoreBridge(
        initialKey: Key? = null,
        initialContainsAlias: Boolean = initialKey != null,
    ) : AndroidKeyStoreBridge {
        @Volatile var currentKey: Key? = initialKey
        @Volatile var aliasPresent: Boolean = initialContainsAlias
        @Volatile var onGetKey: ((String) -> Key?)? = null
        val deleteCalls = AtomicInteger(0)
        val generateCalls = AtomicInteger(0)

        override fun openKeyStore(): KeyStoreHandle = object : KeyStoreHandle {
            override fun getKey(alias: String): Key? {
                onGetKey?.let { return it(alias) }
                return currentKey
            }

            override fun containsAlias(alias: String): Boolean = aliasPresent

            override fun deleteEntry(alias: String) {
                deleteCalls.incrementAndGet()
                currentKey = null
                aliasPresent = false
            }
        }

        override fun generateKey(alias: String): SecretKey {
            generateCalls.incrementAndGet()
            return KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
                .also {
                    currentKey = it
                    aliasPresent = true
                }
        }

        override fun createCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    }

    private fun newDekBox(bridge: AndroidKeyStoreBridge): AndroidKeyStoreSecretBox =
        AndroidKeyStoreSecretBox(
            keyAlias = TEST_DEK_ALIAS,
            aad = TEST_DEK_AAD,
            tag = "DispatcherCacheStore",
            encryptFailureMessage = "falha ao cifrar",
            keyStoreUnavailableMessage = "keystore indisponível",
            prefix = FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX,
            keyStoreBridge = bridge,
            useTestEphemeralFallback = false,
        )

    private fun initialSnapshot(): DispatcherCacheSnapshot = DispatcherCacheSnapshot(
        firstSeenAt = linkedMapOf(
            "ev-shared" to baseClock - 20_000L,
            "ev-own-init" to baseClock - 15_000L,
            "ev-own-dup" to baseClock - 14_000L,
            "ev-chat1-init" to baseClock - 12_000L,
            "ev-init" to baseClock - 10_000L,
        ),
        ownConversations = listOf(
            PersistedOwnConversation(
                id = chat0,
                displayLabel = "Ana Inicial",
                identitySource = OperationalIdentitySource.SHORTCUT,
                rememberedAt = baseClock - 5_000L,
                receivedAt = linkedMapOf(
                    "ev-own-init" to baseClock - 15_000L,
                    "ev-own-dup" to baseClock - 14_000L,
                ),
                events = listOf(
                    OperationalEvent(
                        eventKey = "ev-own-init",
                        body = "Resposta inicial Ana",
                        timestamp = baseClock - 15_000L,
                        own = true,
                    ),
                    OperationalEvent(
                        eventKey = "ev-own-dup",
                        body = "Resposta repetida Ana",
                        timestamp = baseClock - 14_000L,
                        own = true,
                    ),
                ),
            ),
            PersistedOwnConversation(
                id = chat1,
                displayLabel = "Beto Inicial",
                identitySource = OperationalIdentitySource.SHORTCUT,
                rememberedAt = baseClock - 4_000L,
                receivedAt = linkedMapOf("ev-chat1-init" to baseClock - 12_000L),
                events = listOf(
                    OperationalEvent(
                        eventKey = "ev-chat1-init",
                        body = "Resposta inicial Beto",
                        timestamp = baseClock - 12_000L,
                        own = true,
                    ),
                ),
            ),
        ),
    )

    private fun ownBatch(
        chatId: String,
        eventKey: String,
        body: String,
        label: String,
        at: Long,
        extraInboundKey: String? = null,
        extraOwnEvent: OperationalEvent? = null,
    ): OperationalBatch {
        val events = ArrayList<OperationalEvent>()
        if (extraInboundKey != null) {
            events.add(
                OperationalEvent(
                    eventKey = extraInboundKey,
                    body = "oi",
                    timestamp = at - 1_000L,
                    own = false,
                ),
            )
        }
        if (extraOwnEvent != null) {
            events.add(extraOwnEvent)
        }
        events.add(
            OperationalEvent(
                eventKey = eventKey,
                body = body,
                timestamp = at,
                own = true,
            ),
        )
        return OperationalBatch(
            identityHash = chatId,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = label,
            events = events,
        )
    }

    private fun captureDump(service: WhatsAppNotificationService): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        service.dumpForTest(null, pw, null)
        pw.flush()
        return sw.toString()
    }

    private fun assertPreservesAndMergesAfterTransientFailure(
        failureFactory: () -> Exception,
    ) = runBlocking {
        val snapshotInicial = initialSnapshot()
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
        assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))
        val bytesAntes = cacheFile.readBytes()
        assertEquals(DispatcherCacheReadResult.Loaded(snapshotInicial), store.readResult())

        val failedReads = AtomicInteger(0)
        val flushReadSeen = CountDownLatch(2)
        bridge.onGetKey = {
            failedReads.incrementAndGet()
            flushReadSeen.countDown()
            throw failureFactory()
        }

        val processed = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { baseClock },
            cacheStore = store,
            processAttempt = {
                processed.countDown()
                null
            },
        )
        try {
            assertTrue(
                dispatcher.enqueue(
                    ownBatch(
                        chatId = chat0,
                        eventKey = "ev-novo",
                        body = "Resposta nova Ana",
                        label = "Ana Nova",
                        at = baseClock - 1_000L,
                        extraInboundKey = "ev-shared",
                        extraOwnEvent = OperationalEvent(
                            eventKey = "ev-own-dup",
                            body = "Resposta repetida Ana",
                            timestamp = baseClock - 14_000L,
                            own = true,
                        ),
                    ),
                    "k-novo",
                ),
            )
            assertTrue(processed.await(5L, TimeUnit.SECONDS))
            assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))
            assertTrue(cacheFile.exists())
            assertArrayEquals(bytesAntes, cacheFile.readBytes())
            assertEquals(DispatcherCacheReadResult.TemporarilyUnavailable, store.readResult())
            assertTrue(cacheFile.exists())
            assertArrayEquals(bytesAntes, cacheFile.readBytes())
            assertTrue(failedReads.get() >= 2)

            bridge.onGetKey = null
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }

        val afterResult = store.readResult()
        assertTrue(afterResult is DispatcherCacheReadResult.Loaded)
        val after = (afterResult as DispatcherCacheReadResult.Loaded).snapshot
        assertEquals(baseClock - 10_000L, after.firstSeenAt["ev-init"])
        assertEquals(baseClock - 20_000L, after.firstSeenAt["ev-shared"])
        assertEquals(baseClock - 15_000L, after.firstSeenAt["ev-own-init"])
        assertEquals(baseClock - 14_000L, after.firstSeenAt["ev-own-dup"])
        assertEquals(baseClock - 12_000L, after.firstSeenAt["ev-chat1-init"])
        assertEquals(baseClock, after.firstSeenAt["ev-novo"])

        val mergedChat0 = after.ownConversations.firstOrNull { it.id == chat0 }
        assertNotNull(mergedChat0)
        assertEquals(
            listOf("ev-own-init", "ev-own-dup", "ev-novo"),
            mergedChat0!!.events.map { it.eventKey },
        )
        assertEquals(baseClock - 15_000L, mergedChat0.receivedAt["ev-own-init"])
        assertEquals(baseClock - 14_000L, mergedChat0.receivedAt["ev-own-dup"])
        assertEquals(baseClock, mergedChat0.receivedAt["ev-novo"])
        assertEquals(baseClock, mergedChat0.rememberedAt)

        val keptChat1 = after.ownConversations.firstOrNull { it.id == chat1 }
        assertNotNull(keptChat1)
        assertEquals(listOf("ev-chat1-init"), keptChat1!!.events.map { it.eventKey })
    }

    @Test(timeout = 30_000)
    fun `api 28 dispatcher preserves and merges cache after UserNotAuthenticatedException`() {
        assertPreservesAndMergesAfterTransientFailure {
            UserNotAuthenticatedException("segredo-user-auth")
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 dispatcher preserves and merges cache after BackendBusyException`() {
        assertPreservesAndMergesAfterTransientFailure {
            BackendBusyException(50L, "segredo-backend-busy")
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher reloads via takeRestoredOwnToFlush and trackedReceipts`() = runBlocking {
        val snapshotInicial = initialSnapshot()
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
        assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))

        val flushReadSeen = CountDownLatch(2)
        bridge.onGetKey = {
            flushReadSeen.countDown()
            throw UserNotAuthenticatedException("segredo-reload")
        }

        val processed = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { baseClock },
            cacheStore = store,
            processAttempt = {
                processed.countDown()
                null
            },
        )
        try {
            assertTrue(
                dispatcher.enqueue(
                    ownBatch(chat0, "ev-novo", "Nova Ana", "Ana Nova", baseClock - 1_000L),
                    "k-reload",
                ),
            )
            assertTrue(processed.await(5L, TimeUnit.SECONDS))
            assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))

            bridge.onGetKey = null
            val restored = dispatcher.takeRestoredOwnToFlush(emptySet())
            assertEquals(listOf(chat1, chat0), restored.map { it.batch.identityHash })
            val restoredChat0 = restored.first { it.batch.identityHash == chat0 }
            assertEquals(
                listOf("ev-own-init", "ev-own-dup", "ev-novo"),
                restoredChat0.carriedOwnEvents.map { it.eventKey },
            )
            assertTrue(dispatcher.takeRestoredOwnToFlush(emptySet()).isEmpty())
            assertEquals(6, dispatcher.trackedReceipts)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }

        val after = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
        val mergedChat0 = checkNotNull(after.ownConversations.firstOrNull { it.id == chat0 })
        assertEquals(
            listOf("ev-own-init", "ev-own-dup", "ev-novo"),
            mergedChat0.events.map { it.eventKey },
        )
    }

    @Test(timeout = 30_000)
    fun `dispatcher avoids lockout after key swap file delete and resetState`() = runBlocking {
        val snapshotInicial = initialSnapshot()

        // 1) Troca de chave (AEADBadTagException) após falha transitória inicial.
        run {
            val oldBridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val oldStore = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(oldBridge))
            assertTrue(oldStore.write(snapshotInicial, oldStore.currentClearEpoch()))
            val bytesAntes = cacheFile.readBytes()

            val newBridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val flushReadSeen = CountDownLatch(2)
            newBridge.onGetKey = {
                flushReadSeen.countDown()
                throw UserNotAuthenticatedException("segredo-swap")
            }
            val newStore = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(newBridge))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseClock },
                cacheStore = newStore,
                processAttempt = { null },
            )
            try {
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(chat0, "ev-swap", "Swap", "Ana", baseClock - 1_000L),
                        "k-swap",
                    ),
                )
                assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))
                assertArrayEquals(bytesAntes, cacheFile.readBytes())
                newBridge.onGetKey = null
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }

            val loaded = (newStore.readResult() as DispatcherCacheReadResult.Loaded).snapshot
            assertTrue(loaded.firstSeenAt.containsKey("ev-swap"))
            assertFalse(loaded.firstSeenAt.containsKey("ev-init"))
        }

        FileDispatcherCacheStore.clear(context)

        // 2) Arquivo removido externamente após falha transitória inicial.
        run {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
            assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))
            val bytesAntes = cacheFile.readBytes()
            val flushReadSeen = CountDownLatch(2)
            bridge.onGetKey = {
                flushReadSeen.countDown()
                throw UserNotAuthenticatedException("segredo-delete")
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseClock },
                cacheStore = store,
                processAttempt = { null },
            )
            try {
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(chat0, "ev-del", "Del", "Ana", baseClock - 1_000L),
                        "k-del",
                    ),
                )
                assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))
                assertTrue(cacheFile.exists())
                assertArrayEquals(bytesAntes, cacheFile.readBytes())
                assertTrue(cacheFile.delete())
                bridge.onGetKey = null
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }

            val loaded = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
            assertTrue(loaded.firstSeenAt.containsKey("ev-del"))
            assertFalse(loaded.firstSeenAt.containsKey("ev-init"))
        }

        FileDispatcherCacheStore.clear(context)

        // 3) resetState() após falha transitória inicial.
        run {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
            assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))
            val bytesAntes = cacheFile.readBytes()
            val flushReadSeen = CountDownLatch(2)
            bridge.onGetKey = {
                flushReadSeen.countDown()
                throw UserNotAuthenticatedException("segredo-reset")
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseClock },
                cacheStore = store,
                processAttempt = { null },
            )
            try {
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(chat0, "ev-before-reset", "Antes", "Ana", baseClock - 1_000L),
                        "k-before-reset",
                    ),
                )
                assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))
                assertArrayEquals(bytesAntes, cacheFile.readBytes())

                dispatcher.resetState()
                bridge.onGetKey = null
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(chat0, "ev-after-reset", "Depois", "Ana", baseClock - 500L),
                        "k-after-reset",
                    ),
                )
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }

            val loaded = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
            assertTrue(loaded.firstSeenAt.containsKey("ev-after-reset"))
            assertFalse(loaded.firstSeenAt.containsKey("ev-before-reset"))
            assertFalse(loaded.firstSeenAt.containsKey("ev-init"))
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher avoids lockout on KeyUnavailableException while read preserves file`() =
        runBlocking {
            val snapshotInicial = initialSnapshot()
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
            assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))
            val bytesAntes = cacheFile.readBytes()

            bridge.currentKey = null
            bridge.aliasPresent = true
            assertEquals(DispatcherCacheReadResult.KeyUnavailable, store.readResult())
            assertTrue(cacheFile.exists())
            assertArrayEquals(bytesAntes, cacheFile.readBytes())

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseClock },
                cacheStore = store,
                processAttempt = { null },
            )
            try {
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(chat0, "ev-orphan", "Orfao", "Ana", baseClock - 1_000L),
                        "k-orphan",
                    ),
                )
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }

            assertTrue(bridge.deleteCalls.get() >= 1)
            assertTrue(bridge.generateCalls.get() >= 1)
            val loaded = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
            assertTrue(loaded.firstSeenAt.containsKey("ev-orphan"))
        }

    @Test(timeout = 30_000)
    fun `rememberOwn preserves disk restored own event after reload while waiting`() =
        runBlocking {
            val baseSnapshot = initialSnapshot()
            val snapshotInicial = baseSnapshot.copy(
                ownConversations = baseSnapshot.ownConversations.map { conv ->
                    if (conv.id == chat0) {
                        val stale = "ev-stale-disk" to (baseClock - 16_000L)
                        conv.copy(receivedAt = conv.receivedAt + stale)
                    } else {
                        conv
                    }
                },
            )
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
            assertTrue(store.write(snapshotInicial, store.currentClearEpoch()))
            val bytesAntes = cacheFile.readBytes()

            bridge.onGetKey = { throw UserNotAuthenticatedException("segredo-race") }
            val blocker = "wa:" + "c".repeat(64)
            val blockerEntered = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val chat0Processed = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseClock },
                cacheStore = store,
                processAttempt = { work ->
                    if (work.batch.identityHash == blocker) {
                        blockerEntered.countDown()
                        releaseBlocker.await(5L, TimeUnit.SECONDS)
                    } else if (work.batch.identityHash == chat0) {
                        chat0Processed.countDown()
                    }
                    null
                },
            )
            try {
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(blocker, "ev-blk", "Blk", "Blk", baseClock - 2_000L),
                        "k-blk",
                    ),
                )
                assertTrue(blockerEntered.await(5L, TimeUnit.SECONDS))
                assertTrue(
                    dispatcher.enqueue(
                        ownBatch(
                            chat0,
                            "ev-novo",
                            "Nova Ana",
                            "Ana Nova",
                            baseClock - 1_000L,
                            extraInboundKey = "ev-in-novo",
                        ),
                        "k-chat0",
                    ),
                )
                assertEquals(DispatcherCacheReadResult.TemporarilyUnavailable, store.readResult())
                assertArrayEquals(bytesAntes, cacheFile.readBytes())

                // Recarrega enquanto chat0 segue em waiting (ownMemory[chat0].restoredFromDisk).
                bridge.onGetKey = null
                assertEquals(8, dispatcher.trackedReceipts)

                releaseBlocker.countDown()
                assertTrue(chat0Processed.await(5L, TimeUnit.SECONDS))

                val restored = dispatcher.takeRestoredOwnToFlush(setOf(chat1))
                assertEquals(listOf(chat0), restored.map { it.batch.identityHash })
                val restoredChat0 = restored.single()
                assertEquals(
                    listOf("ev-own-init", "ev-own-dup", "ev-novo"),
                    restoredChat0.carriedOwnEvents.map { it.eventKey },
                )
                assertEquals(baseClock - 15_000L, restoredChat0.receivedAt["ev-own-init"])
                assertEquals(baseClock - 14_000L, restoredChat0.receivedAt["ev-own-dup"])
                assertEquals(baseClock, restoredChat0.receivedAt["ev-in-novo"])
                assertEquals(baseClock, restoredChat0.receivedAt["ev-novo"])
                assertFalse(restoredChat0.receivedAt.containsKey("ev-stale-disk"))
                assertTrue(dispatcher.takeRestoredOwnToFlush(setOf(chat1)).isEmpty())
            } finally {
                releaseBlocker.countDown()
                dispatcher.stopAndJoin()
                scope.cancel()
            }

            val loaded = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
            val mergedChat0 = checkNotNull(loaded.ownConversations.firstOrNull { it.id == chat0 })
            assertEquals(
                listOf("ev-own-init", "ev-own-dup", "ev-novo"),
                mergedChat0.events.map { it.eventKey },
            )
            assertEquals(baseClock - 15_000L, mergedChat0.receivedAt["ev-own-init"])
            assertEquals(baseClock - 14_000L, mergedChat0.receivedAt["ev-own-dup"])
            assertEquals(baseClock, mergedChat0.receivedAt["ev-novo"])
        }

    @Test(timeout = 30_000)
    fun `reload keeps newest receipts and conversations at cache capacity`() = runBlocking {
        val receipts = LinkedHashMap<String, Long>()
        for (i in 0 until DispatcherCacheStore.MAX_PERSISTED_RECEIPTS) {
            val key = "old-r-${i.toString().padStart(3, '0')}"
            receipts[key] = baseClock - 600_000L + i * 1_000L
        }
        val conversations = ArrayList<PersistedOwnConversation>()
        for (i in 0 until DispatcherCacheStore.MAX_PERSISTED_CONVERSATIONS) {
            val id = "wa:" + i.toString(16).padStart(64, '0')
            val ts = baseClock - 300_000L + i * 1_000L
            conversations.add(
                PersistedOwnConversation(
                    id = id,
                    displayLabel = "Old $i",
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    rememberedAt = ts,
                    receivedAt = linkedMapOf("old-own-$i" to ts),
                    events = listOf(
                        OperationalEvent(
                            eventKey = "old-own-$i",
                            body = "Oi $i",
                            timestamp = ts,
                            own = true,
                        ),
                    ),
                ),
            )
        }
        val fullSnapshot = DispatcherCacheSnapshot(receipts, conversations)
        val oldestConvId = conversations.first().id
        val newestConvId = "wa:" + "f".repeat(64)

        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val store = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(bridge))
        assertTrue(store.write(fullSnapshot, store.currentClearEpoch()))
        val bytesAntes = cacheFile.readBytes()

        val flushReadSeen = CountDownLatch(2)
        bridge.onGetKey = {
            flushReadSeen.countDown()
            throw UserNotAuthenticatedException("segredo-cap")
        }
        val processed = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { baseClock },
            cacheStore = store,
            processAttempt = {
                processed.countDown()
                null
            },
        )
        try {
            assertTrue(
                dispatcher.enqueue(
                    ownBatch(newestConvId, "ev-cap-new", "Nova", "Nova", baseClock - 500L),
                    "k-cap",
                ),
            )
            assertTrue(processed.await(5L, TimeUnit.SECONDS))
            assertTrue(flushReadSeen.await(5L, TimeUnit.SECONDS))
            assertArrayEquals(bytesAntes, cacheFile.readBytes())
            bridge.onGetKey = null
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }

        val loaded = (store.readResult() as DispatcherCacheReadResult.Loaded).snapshot
        assertEquals(DispatcherCacheStore.MAX_PERSISTED_RECEIPTS, loaded.firstSeenAt.size)
        assertTrue(loaded.firstSeenAt.containsKey("ev-cap-new"))
        assertFalse(loaded.firstSeenAt.containsKey("old-r-000"))

        assertEquals(
            DispatcherCacheStore.MAX_PERSISTED_CONVERSATIONS,
            loaded.ownConversations.size,
        )
        assertTrue(loaded.ownConversations.any { it.id == newestConvId })
        assertFalse(loaded.ownConversations.any { it.id == oldestConvId })
    }

    @Test(timeout = 30_000)
    fun `dump uses DEFAULT_STORE_ZONE without touching db during maintenance`() = runBlocking {
        val recordedAt = 3_600_000L
        val dbCalls = AtomicInteger(0)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            RobotDiary(context, now = { recordedAt }).recordDisconnected()
            val service = controller.get()
            service.databaseProvider = {
                dbCalls.incrementAndGet()
                error("db não deveria ser acessado durante manutenção")
            }

            val output = DataMaintenanceLock.withMaintenance {
                DataMaintenanceLock.markDatabaseUntouched()
                captureDump(service)
            }

            assertEquals(0, dbCalls.get())
            assertTrue(output, output.contains("31/12 22:00:00 Android desligou o ouvinte"))
            assertFalse(output, output.contains("01/01 01:00:00 Android desligou o ouvinte"))
        } finally {
            controller.destroy()
            TimeZone.setDefault(prevTz)
        }
    }

    @Test(timeout = 30_000)
    fun `dump uses DEFAULT_STORE_ZONE without touching db when database is damaged`() {
        val recordedAt = 3_600_000L
        val dbCalls = AtomicInteger(0)
        val vista = DanoNoBanco(baseClock, "barber-flow.db.danificado-$baseClock")
        bancoPrefs.edit()
            .putLong("hora", vista.hora)
            .putString("arquivo", vista.arquivo)
            .commit()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            assertEquals(vista, BancoDanificado.observar(context).value)
            RobotDiary(context, now = { recordedAt }).recordDisconnected()
            val service = controller.get()
            service.databaseProvider = {
                dbCalls.incrementAndGet()
                error("db não deveria ser acessado com banco danificado")
            }

            val output = captureDump(service)

            assertEquals(0, dbCalls.get())
            assertTrue(output, output.contains("31/12 22:00:00 Android desligou o ouvinte"))
            assertFalse(output, output.contains("01/01 01:00:00 Android desligou o ouvinte"))
        } finally {
            controller.destroy()
            BancoDanificado.tirar(context, vista)
            TimeZone.setDefault(prevTz)
        }
    }

    companion object {
        private const val TEST_DEK_ALIAS = "salao_test_dek_05116_cd"
        private const val TEST_DEK_AAD = "test_dek_aad_05116_cd"
    }
}
