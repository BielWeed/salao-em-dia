package com.barberflow.app.messaging

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.BackendBusyException
import android.security.keystore.UserNotAuthenticatedException
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.security.Key
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeyStoreTransientPreservation05116Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val cacheFile: File
        get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)

    private val baseClock = 1_760_000_000_000L
    private val chat0 = "wa:" + "a".repeat(64)

    @Before
    fun setUp() {
        ShadowLog.clear()
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        ShadowLog.clear()
    }

    // ---------- Helpers ----------

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FakeKeyStoreBridge(
        initialKey: Key? = null,
        initialContainsAlias: Boolean = initialKey != null,
    ) : AndroidKeyStoreBridge {
        var currentKey: Key? = initialKey
        var aliasPresent: Boolean = initialContainsAlias
        val deleteCalls = AtomicInteger(0)
        val generateCalls = AtomicInteger(0)
        var onGetKey: ((String) -> Key?)? = null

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

    private class CountingSecretBox(
        private val delegate: SecretBox,
    ) : SecretBox {
        val encryptCalls = AtomicInteger(0)
        val decryptCalls = AtomicInteger(0)

        override fun encrypt(plaintext: String): String? {
            encryptCalls.incrementAndGet()
            return delegate.encrypt(plaintext)
        }

        override fun decrypt(ciphertext: String): String {
            decryptCalls.incrementAndGet()
            return delegate.decrypt(ciphertext)
        }
    }

    private fun newSecretBox(
        bridge: AndroidKeyStoreBridge,
        prefix: String = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX,
        alias: String = TEST_DISMISSED_ALIAS,
        aad: String = TEST_DISMISSED_AAD,
        tag: String = "MessagingSettings",
    ): AndroidKeyStoreSecretBox = AndroidKeyStoreSecretBox(
        keyAlias = alias,
        aad = aad,
        tag = tag,
        encryptFailureMessage = "falha ao cifrar",
        keyStoreUnavailableMessage = "keystore indisponível",
        prefix = prefix,
        keyStoreBridge = bridge,
        useTestEphemeralFallback = false,
    )

    private fun newDekBox(bridge: AndroidKeyStoreBridge): AndroidKeyStoreSecretBox = newSecretBox(
        bridge = bridge,
        prefix = FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX,
        alias = TEST_DEK_ALIAS,
        aad = TEST_DEK_AAD,
        tag = "DispatcherCacheStore",
    )

    private fun newLegacyV1Box(bridge: AndroidKeyStoreBridge): AndroidKeyStoreSecretBox = newSecretBox(
        bridge = bridge,
        prefix = FileDispatcherCacheStore.ENCRYPTED_V1_PREFIX,
        alias = TEST_LEGACY_ALIAS,
        aad = TEST_LEGACY_AAD,
        tag = "DispatcherCacheStore",
    )

    private fun sampleSnapshot(): DispatcherCacheSnapshot = DispatcherCacheSnapshot(
        firstSeenAt = linkedMapOf("ev-05116" to baseClock),
        ownConversations = listOf(
            PersistedOwnConversation(
                id = chat0,
                displayLabel = "Ana Teste",
                identitySource = OperationalIdentitySource.SHORTCUT,
                rememberedAt = baseClock,
                receivedAt = linkedMapOf("ev-05116" to baseClock),
                events = listOf(
                    OperationalEvent(
                        eventKey = "ev-05116",
                        body = "Horário confirmado para Ana Teste",
                        timestamp = baseClock - 1_000L,
                        own = true,
                    ),
                ),
            ),
        ),
    )

    private fun encodeSnapshotJson(snapshot: DispatcherCacheSnapshot): String {
        val firstSeenObj = JSONObject()
        for ((key, value) in snapshot.firstSeenAt) {
            firstSeenObj.put(key, value)
        }
        val ownArray = JSONArray()
        for (entry in snapshot.ownConversations) {
            val receivedObj = JSONObject()
            for ((key, value) in entry.receivedAt) {
                receivedObj.put(key, value)
            }
            val eventsArray = JSONArray()
            for (event in entry.events) {
                eventsArray.put(
                    JSONObject()
                        .put("k", event.eventKey)
                        .put("b", event.body)
                        .put("t", event.timestamp)
                        .put("m", event.media)
                        .put("mb", event.mediaFromBodyOnly),
                )
            }
            ownArray.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("label", entry.displayLabel)
                    .put("source", entry.identitySource.name)
                    .put("rememberedAt", entry.rememberedAt)
                    .put("receivedAt", receivedObj)
                    .put("events", eventsArray),
            )
        }
        return JSONObject()
            .put("v", 1)
            .put("firstSeen", firstSeenObj)
            .put("own", ownArray)
            .toString()
    }

    private fun encryptCustomJsonEnc2(dekBox: ByteSecretBox, json: String): String {
        val random = SecureRandom()
        val dek = ByteArray(32).also { random.nextBytes(it) }
        val wrappedDek = checkNotNull(dekBox.encryptBytes(dek))
        val encoder = Base64.getEncoder()
        val wrappedDekB64 = encoder.encodeToString(wrappedDek)
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("dispatcher_cache_v2_payload:$wrappedDekB64".toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        dek.fill(0)
        return "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrappedDekB64:${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
    }

    private fun flipFirstCiphertextByte(ciphertext: String): String {
        val parts = ciphertext.removePrefix(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX).split(':')
        assertEquals(3, parts.size)
        val bytes = Base64.getDecoder().decode(parts[2])
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        return "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}${parts[0]}:${parts[1]}:${Base64.getEncoder().encodeToString(bytes)}"
    }

    private fun buildDepthChain(depth: Int, leaf: Throwable, label: String): Throwable {
        var current: Throwable = leaf
        repeat(depth - 2) { idx ->
            current = RuntimeException("$label-$idx", current)
        }
        return ProviderException("$label-outer", current)
    }

    private fun instantiateApi33KeyStoreException(
        errorCode: Int,
        message: String = "segredo_keystore_05116",
    ): android.security.KeyStoreException {
        val cls = android.security.KeyStoreException::class.java
        val twoArg = cls.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == String::class.java
        }
        if (twoArg != null) {
            twoArg.isAccessible = true
            return twoArg.newInstance(errorCode, message) as android.security.KeyStoreException
        }
        val threeArg = cls.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == Int::class.javaPrimitiveType
        }
        checkNotNull(threeArg) { "Construtor de android.security.KeyStoreException não encontrado" }
        threeArg.isAccessible = true
        return threeArg.newInstance(errorCode, message, 0) as android.security.KeyStoreException
    }

    private fun findApi33KeyStoreException(
        predicate: (android.security.KeyStoreException) -> Boolean,
        description: String,
    ): android.security.KeyStoreException {
        val candidates = listOf(18, 2, 7, 4, 3, 6, 16, 17, 22, 23, 24, 25, 26, -26, -31, -41, -48, -1000) +
            (1..40).toList() +
            (-100..-1).toList()
        for (code in candidates) {
            val candidate = runCatching { instantiateApi33KeyStoreException(code) }.getOrNull() ?: continue
            if (predicate(candidate)) return candidate
        }
        error("Nenhum android.security.KeyStoreException encontrado para: $description")
    }

    private fun assertStorePreservesWarningOnTransientFailure(
        failure: Exception,
        expectedErrorName: String,
        secretMarker: String,
    ) {
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val countingBox = CountingSecretBox(newSecretBox(bridge))
        var clock = baseClock
        val settings = MessagingSettings(context, now = { clock }, secretBox = countingBox)
        val warningA = unsentConfirmationWarningMessage("Ana Teste")

        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Ana Teste", listOf("outbox-a"), baseClock))
        val rawBefore = checkNotNull(safetyPrefs.getString(KEY_DISMISSED, null))
        val idsBefore = checkNotNull(safetyPrefs.getString(KEY_WARNED_IDS, null))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertEquals(baseClock, settings.lastDiagnosticAt)

        countingBox.encryptCalls.set(0)
        clock = baseClock + 1_000L
        bridge.onGetKey = { throw failure }
        ShadowLog.clear()

        assertFalse(settings.recordUnsentConfirmationWarningIfNew("Beto Teste", listOf("outbox-b"), clock))
        assertFalse(settings.recordDismissedConfirmationWarning("Aviso Beto", clock + 1_000L, listOf("outbox-c")))
        assertEquals(0, countingBox.encryptCalls.get())
        assertEquals(rawBefore, safetyPrefs.getString(KEY_DISMISSED, null))
        assertEquals(idsBefore, safetyPrefs.getString(KEY_WARNED_IDS, null))
        assertFalse(settings.isConfirmationWarningRecorded("outbox-b"))
        assertFalse(settings.isConfirmationWarningRecorded("outbox-c"))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertEquals("o diagnóstico avisa a dona mesmo sem gravar o aviso", clock, settings.lastDiagnosticAt)
        val unnamed = DismissedConfirmationWarning(unsentConfirmationWarningMessage(null), clock)
        assertEquals(listOf(unnamed), settings.dismissedConfirmationWarnings)

        val logs = ShadowLog.getLogsForTag("MessagingSettings")
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(
            logs.any {
                val msg = it.msg.orEmpty()
                msg.contains("temporariamente indisponíveis") && msg.contains(expectedErrorName)
            },
        )
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("Ana Teste") || msg.contains("Beto Teste") ||
                    msg.contains("Aviso Beto") || msg.contains(secretMarker)
            },
        )

        bridge.onGetKey = null
        assertEquals(
            listOf(unnamed, DismissedConfirmationWarning(warningA, baseClock)),
            settings.dismissedConfirmationWarnings,
        )
        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Beto Teste", listOf("outbox-b"), clock))
        assertEquals(1, countingBox.encryptCalls.get())
        assertEquals(
            listOf(
                DismissedConfirmationWarning(unsentConfirmationWarningMessage("Beto Teste"), clock),
                DismissedConfirmationWarning(warningA, baseClock),
            ),
            settings.dismissedConfirmationWarnings,
        )
    }

    private fun assertClearPreservesWarningOnTransientFailure(
        failure: Exception,
        expectedErrorName: String,
        secretMarker: String,
    ) {
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val countingBox = CountingSecretBox(newSecretBox(bridge))
        var clock = baseClock
        val settings = MessagingSettings(context, now = { clock }, secretBox = countingBox)
        val warningA = unsentConfirmationWarningMessage("Ana Teste")

        // Caso 1: diagnostic genérico de confirmação não enviada.
        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Ana Teste", listOf("outbox-a"), baseClock))
        val rawBeforeGeneric = checkNotNull(safetyPrefs.getString(KEY_DISMISSED, null))
        bridge.onGetKey = { throw failure }
        ShadowLog.clear()
        assertEquals(0, settings.clearDismissedConfirmationWarnings())
        assertEquals(rawBeforeGeneric, safetyPrefs.getString(KEY_DISMISSED, null))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertEquals(baseClock, settings.lastDiagnosticAt)

        // Caso 2: diagnostic literal igual à mensagem de [A].
        bridge.onGetKey = null
        clock = baseClock + 500L
        settings.diagnostic(warningA)
        assertEquals(warningA, settings.lastDiagnostic)
        assertEquals(baseClock + 500L, settings.lastDiagnosticAt)
        bridge.onGetKey = { throw failure }
        ShadowLog.clear()
        assertEquals(0, settings.clearDismissedConfirmationWarnings())
        assertEquals(rawBeforeGeneric, safetyPrefs.getString(KEY_DISMISSED, null))
        assertEquals(warningA, settings.lastDiagnostic)
        assertEquals(baseClock + 500L, settings.lastDiagnosticAt)

        val logs = ShadowLog.getLogsForTag("MessagingSettings")
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(
            logs.any {
                val msg = it.msg.orEmpty()
                msg.contains("temporariamente indisponíveis") && msg.contains(expectedErrorName)
            },
        )
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("Ana Teste") || msg.contains(secretMarker)
            },
        )

        bridge.onGetKey = null
        assertEquals(
            listOf(DismissedConfirmationWarning(warningA, baseClock)),
            settings.dismissedConfirmationWarnings,
        )
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        assertFalse(safetyPrefs.contains(KEY_DISMISSED))
        assertEquals("Nenhum evento", settings.lastDiagnostic)
        assertEquals(0L, settings.lastDiagnosticAt)
    }

    private fun assertDispatcherPreservesEnc2AndEnc1(
        failureFactory: () -> Exception,
        expectedCauseName: String,
        secretMarker: String,
    ) {
        val snapshot = sampleSnapshot()

        // enc2:
        val dekBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val dekStore = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(dekBridge))
        assertTrue(dekStore.write(snapshot, dekStore.currentClearEpoch()))
        val enc2Bytes = cacheFile.readBytes()
        assertTrue(cacheFile.readText(Charsets.UTF_8).startsWith(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX))

        dekBridge.onGetKey = { throw failureFactory() }
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, dekStore.read())
        assertTrue("cache enc2 deve ser preservado para $expectedCauseName", cacheFile.exists())
        assertArrayEquals(enc2Bytes, cacheFile.readBytes())
        val enc2Logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, enc2Logs.size)
        assertEquals(Log.WARN, enc2Logs.single().type)
        assertTrue(enc2Logs.single().msg.orEmpty().contains("temporariamente indisponível; preservado: $expectedCauseName"))
        assertFalse(enc2Logs.single().msg.orEmpty().contains(secretMarker))
        assertFalse(enc2Logs.single().msg.orEmpty().contains("Ana Teste"))

        dekBridge.onGetKey = null
        assertEquals(snapshot, dekStore.read())

        // enc1:
        val legacyBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val legacyBox = newLegacyV1Box(legacyBridge)
        val enc1Raw = checkNotNull(legacyBox.encrypt(encodeSnapshotJson(snapshot)))
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(enc1Raw, Charsets.UTF_8)
        val enc1Bytes = cacheFile.readBytes()
        val legacyStore = FileDispatcherCacheStore(
            file = cacheFile,
            dekBox = newDekBox(FakeKeyStoreBridge(initialKey = newAesKey())),
            legacySecretBox = legacyBox,
        )

        legacyBridge.onGetKey = { throw failureFactory() }
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, legacyStore.read())
        assertTrue("cache enc1 deve ser preservado para $expectedCauseName", cacheFile.exists())
        assertArrayEquals(enc1Bytes, cacheFile.readBytes())
        val enc1Logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, enc1Logs.size)
        assertEquals(Log.WARN, enc1Logs.single().type)
        assertTrue(enc1Logs.single().msg.orEmpty().contains("temporariamente indisponível; preservado: $expectedCauseName"))
        assertFalse(enc1Logs.single().msg.orEmpty().contains(secretMarker))
        assertFalse(enc1Logs.single().msg.orEmpty().contains("Ana Teste"))

        legacyBridge.onGetKey = null
        assertEquals(snapshot, legacyStore.read())
    }

    // ---------- 1) MessagingSettings: store ----------

    @Test(timeout = 30_000)
    fun `api 28 messaging settings store preserves warning and skips encrypt on UserNotAuthenticatedException`() {
        val marker = "segredo-user-auth-store"
        assertStorePreservesWarningOnTransientFailure(
            failure = UserNotAuthenticatedException(marker),
            expectedErrorName = "UserNotAuthenticatedException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 messaging settings store preserves warning on BackendBusyException`() {
        val marker = "segredo-backend-busy-store"
        assertStorePreservesWarningOnTransientFailure(
            failure = BackendBusyException(50L, marker),
            expectedErrorName = "BackendBusyException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `api 33 messaging settings store preserves warning on transient KeyStoreException`() {
        val marker = "segredo-transient-ks-store"
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        assertStorePreservesWarningOnTransientFailure(
            failure = ProviderException(marker, transientEx),
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    // ---------- 2) MessagingSettings: clear ----------

    @Test(timeout = 30_000)
    fun `api 28 messaging settings clear preserves warning and literal diagnostic on UserNotAuthenticatedException`() {
        val marker = "segredo-user-auth-clear"
        assertClearPreservesWarningOnTransientFailure(
            failure = UserNotAuthenticatedException(marker),
            expectedErrorName = "UserNotAuthenticatedException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 messaging settings clear preserves warning and literal diagnostic on BackendBusyException`() {
        val marker = "segredo-backend-busy-clear"
        assertClearPreservesWarningOnTransientFailure(
            failure = BackendBusyException(50L, marker),
            expectedErrorName = "BackendBusyException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `api 33 messaging settings clear preserves warning and literal diagnostic on transient KeyStoreException`() {
        val marker = "segredo-transient-ks-clear"
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        assertClearPreservesWarningOnTransientFailure(
            failure = ProviderException(marker, transientEx),
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    // ---------- 3) MessagingSettings: regressões (Corrupted) e limites de cadeia ----------

    @Test(timeout = 30_000)
    fun `messaging settings store and clear still recover on KeyUnavailableException AEADBadTagException and corrupted data`() {
        // Caso 1: KeyUnavailableException (getKey == null com alias órfão) permite store regravar.
        val orphanStoreBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val orphanStoreBox = CountingSecretBox(newSecretBox(orphanStoreBridge))
        val orphanStoreSettings = MessagingSettings(context, now = { baseClock }, secretBox = orphanStoreBox)
        assertTrue(orphanStoreSettings.recordDismissedConfirmationWarning("Aviso Antigo", baseClock))
        orphanStoreBridge.currentKey = null
        orphanStoreBridge.aliasPresent = true
        orphanStoreBox.encryptCalls.set(0)
        assertTrue(orphanStoreSettings.recordDismissedConfirmationWarning("Aviso Novo", baseClock + 1_000L))
        assertEquals(1, orphanStoreBox.encryptCalls.get())
        assertEquals(1, orphanStoreBridge.deleteCalls.get())
        assertEquals(1, orphanStoreBridge.generateCalls.get())
        assertEquals(
            listOf(DismissedConfirmationWarning("Aviso Novo", baseClock + 1_000L)),
            orphanStoreSettings.dismissedConfirmationWarnings,
        )

        // Caso 2: KeyUnavailableException permite clear remover a entrada órfã e limpar diagnostic genérico.
        orphanStoreSettings.diagnostic(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC)
        orphanStoreBridge.currentKey = null
        orphanStoreBridge.aliasPresent = true
        assertEquals(0, orphanStoreSettings.clearDismissedConfirmationWarnings())
        assertFalse(safetyPrefs.contains(KEY_DISMISSED))
        assertEquals("Nenhum evento", orphanStoreSettings.lastDiagnostic)
        assertEquals(0L, orphanStoreSettings.lastDiagnosticAt)

        // Caso 3: AEADBadTagException (chave substituída) permite store regravar e clear remover (sem apagar diagnóstico distinto).
        val oldBox = newSecretBox(FakeKeyStoreBridge(initialKey = newAesKey()))
        val newBox = CountingSecretBox(newSecretBox(FakeKeyStoreBridge(initialKey = newAesKey())))
        val oldSettings = MessagingSettings(context, now = { baseClock }, secretBox = oldBox)
        val newSettings = MessagingSettings(context, now = { baseClock }, secretBox = newBox)
        assertTrue(oldSettings.recordDismissedConfirmationWarning("Aviso Chave Antiga", baseClock))
        newBox.encryptCalls.set(0)
        assertTrue(newSettings.recordDismissedConfirmationWarning("Aviso Chave Nova", baseClock + 2_000L))
        assertEquals(1, newBox.encryptCalls.get())
        assertEquals(
            listOf(DismissedConfirmationWarning("Aviso Chave Nova", baseClock + 2_000L)),
            newSettings.dismissedConfirmationWarnings,
        )
        assertTrue(oldSettings.recordDismissedConfirmationWarning("Aviso Outra Chave", baseClock + 3_000L))
        newSettings.diagnostic("Outro evento")
        assertEquals(0, newSettings.clearDismissedConfirmationWarnings())
        assertFalse(safetyPrefs.contains(KEY_DISMISSED))
        assertEquals("Outro evento", newSettings.lastDiagnostic)

        // Caso 4: enc1 truncado e JSON legado corrompido continuam permitindo clear e store.
        assertTrue(safetyPrefs.edit().putString(KEY_DISMISSED, "enc1:truncado").commit())
        assertEquals(0, newSettings.clearDismissedConfirmationWarnings())
        assertFalse(safetyPrefs.contains(KEY_DISMISSED))
        assertTrue(safetyPrefs.edit().putString(KEY_DISMISSED, "{quebrado").commit())
        assertTrue(newSettings.recordDismissedConfirmationWarning("Após JSON quebrado", baseClock + 4_000L))
        assertEquals(
            listOf(DismissedConfirmationWarning("Após JSON quebrado", baseClock + 4_000L)),
            newSettings.dismissedConfirmationWarnings,
        )
    }

    @Test(timeout = 30_000)
    fun `messaging settings handles wrapped transient chain within depth 8 and treats depth 9 as corrupted`() {
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val countingBox = CountingSecretBox(newSecretBox(bridge))
        val settings = MessagingSettings(context, now = { baseClock }, secretBox = countingBox)

        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Ana Teste", listOf("outbox-d"), baseClock))
        val rawBefore = checkNotNull(safetyPrefs.getString(KEY_DISMISSED, null))

        // Profundidade 8 (limite inclusivo): preserva.
        val depth8 = buildDepthChain(8, UserNotAuthenticatedException("d8-secret"), "d8")
        bridge.onGetKey = { throw depth8 }
        countingBox.encryptCalls.set(0)
        assertFalse(settings.recordDismissedConfirmationWarning("Aviso D8", baseClock + 1_000L))
        assertEquals(0, countingBox.encryptCalls.get())
        assertEquals(rawBefore, safetyPrefs.getString(KEY_DISMISSED, null))

        // Profundidade 9 (além do teto 8): trata como Corrupted e permite regravar.
        val depth9 = buildDepthChain(9, UserNotAuthenticatedException("d9-secret"), "d9")
        val failOnce = AtomicBoolean(true)
        bridge.onGetKey = {
            if (failOnce.compareAndSet(true, false)) throw depth9 else bridge.currentKey
        }
        assertTrue(settings.recordDismissedConfirmationWarning("Aviso D9", baseClock + 2_000L))
        assertEquals(1, countingBox.encryptCalls.get())
        assertEquals(
            listOf(DismissedConfirmationWarning("Aviso D9", baseClock + 2_000L)),
            settings.dismissedConfirmationWarnings,
        )
    }

    @Test(timeout = 30_000)
    fun `api 28 KeyUnavailableException extends IllegalStateException and is not transient for MessagingSettings`() {
        val error = AndroidKeyStoreSecretBox.KeyUnavailableException("Chave indisponível.")
        assertTrue(error is IllegalStateException)
        assertFalse(AndroidKeyStoreSecretBox.isTransientOrUserAuthFailure(error))
    }

    // ---------- 4) FileDispatcherCacheStore: preservação ----------

    @Test(timeout = 30_000)
    fun `api 28 dispatcher cache preserves enc2 and enc1 on UserNotAuthenticatedException and KeyUnavailableException`() {
        val marker = "segredo-cache-auth"
        assertDispatcherPreservesEnc2AndEnc1(
            failureFactory = { UserNotAuthenticatedException(marker) },
            expectedCauseName = "UserNotAuthenticatedException",
            secretMarker = marker,
        )

        // KeyUnavailableException real via getKey == null (alias órfão): também preserva em FileDispatcherCacheStore.
        val snapshot = sampleSnapshot()
        val oldDekKey = newAesKey()
        val dekBridge = FakeKeyStoreBridge(initialKey = oldDekKey)
        val dekStore = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(dekBridge))
        assertTrue(dekStore.write(snapshot, dekStore.currentClearEpoch()))
        val enc2Bytes = cacheFile.readBytes()
        dekBridge.currentKey = null
        dekBridge.aliasPresent = true
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, dekStore.read())
        assertTrue(cacheFile.exists())
        assertArrayEquals(enc2Bytes, cacheFile.readBytes())
        val enc2Logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, enc2Logs.size)
        assertTrue(enc2Logs.single().msg.orEmpty().contains("temporariamente indisponível; preservado: KeyUnavailableException"))
        dekBridge.currentKey = oldDekKey
        assertEquals(snapshot, dekStore.read())

        val oldLegacyKey = newAesKey()
        val legacyBridge = FakeKeyStoreBridge(initialKey = oldLegacyKey)
        val legacyBox = newLegacyV1Box(legacyBridge)
        cacheFile.writeText(checkNotNull(legacyBox.encrypt(encodeSnapshotJson(snapshot))), Charsets.UTF_8)
        val enc1Bytes = cacheFile.readBytes()
        val legacyStore = FileDispatcherCacheStore(
            file = cacheFile,
            dekBox = newDekBox(FakeKeyStoreBridge(initialKey = newAesKey())),
            legacySecretBox = legacyBox,
        )
        legacyBridge.currentKey = null
        legacyBridge.aliasPresent = true
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, legacyStore.read())
        assertTrue(cacheFile.exists())
        assertArrayEquals(enc1Bytes, cacheFile.readBytes())
        val enc1Logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, enc1Logs.size)
        assertTrue(enc1Logs.single().msg.orEmpty().contains("temporariamente indisponível; preservado: KeyUnavailableException"))
        legacyBridge.currentKey = oldLegacyKey
        assertEquals(snapshot, legacyStore.read())
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 dispatcher cache preserves enc2 and enc1 on BackendBusyException`() {
        val marker = "segredo-cache-busy"
        assertDispatcherPreservesEnc2AndEnc1(
            failureFactory = { BackendBusyException(50L, marker) },
            expectedCauseName = "BackendBusyException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `api 33 dispatcher cache preserves enc2 and enc1 on transient and auth KeyStoreException`() {
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        assertDispatcherPreservesEnc2AndEnc1(
            failureFactory = { transientEx },
            expectedCauseName = "KeyStoreException",
            secretMarker = "segredo_keystore_05116",
        )
        val authEx = findApi33KeyStoreException({ it.requiresUserAuthentication() }, "requiresUserAuthentication")
        assertDispatcherPreservesEnc2AndEnc1(
            failureFactory = { authEx },
            expectedCauseName = "KeyStoreException",
            secretMarker = "segredo_keystore_05116",
        )
    }

    // ---------- 5) FileDispatcherCacheStore: regressões (deve continuar apagando) ----------

    @Test(timeout = 30_000)
    fun `dispatcher cache still deletes file on AEADBadTagException tampered payload truncated base64 JSONException wrong version and anonymous error`() {
        val snapshot = sampleSnapshot()
        val dekBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val dekBox = newDekBox(dekBridge)
        val store = FileDispatcherCacheStore(cacheFile, dekBox = dekBox)

        // 1) AEADBadTagException na DEK (enc2: gravado com outra chave).
        val otherDekStore = FileDispatcherCacheStore(cacheFile, dekBox = newDekBox(FakeKeyStoreBridge(initialKey = newAesKey())))
        assertTrue(otherDekStore.write(snapshot, otherDekStore.currentClearEpoch()))
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("AEADBadTagException"))

        // 2) AEADBadTagException no enc1: legado.
        val otherLegacyBox = newLegacyV1Box(FakeKeyStoreBridge(initialKey = newAesKey()))
        val legacyStore = FileDispatcherCacheStore(
            file = cacheFile,
            dekBox = dekBox,
            legacySecretBox = newLegacyV1Box(FakeKeyStoreBridge(initialKey = newAesKey())),
        )
        cacheFile.writeText(checkNotNull(otherLegacyBox.encrypt(encodeSnapshotJson(snapshot))), Charsets.UTF_8)
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, legacyStore.read())
        assertFalse(cacheFile.exists())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("AEADBadTagException"))

        // 3) Payload enc2: adulterado (DEK válida, AES-GCM de software lança AEADBadTagException).
        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        val validEnc2 = cacheFile.readText(Charsets.UTF_8)
        cacheFile.writeText(flipFirstCiphertextByte(validEnc2), Charsets.UTF_8)
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("AEADBadTagException"))

        // 4) Base64 truncado / malformado.
        val parts = validEnc2.removePrefix(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX).split(':')
        for (corrupted in listOf(
            "enc2:${parts[0].take(16)}",
            "enc2:${parts[0]}:${parts[1]}:!!!invalido!!!",
            "enc2:${parts[0]}:${parts[1]}:${parts[2].take(4)}",
        )) {
            cacheFile.writeText(corrupted, Charsets.UTF_8)
            assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
            assertFalse("esperava apagar arquivo para payload truncado", cacheFile.exists())
        }

        // 5) JSONException em envelope enc2: válido.
        cacheFile.writeText(encryptCustomJsonEnc2(dekBox, "{quebrado-Ana"), Charsets.UTF_8)
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("JSONException"))

        // 6) Versão incompatível v=2 em envelope enc2: válido.
        cacheFile.writeText(encryptCustomJsonEnc2(dekBox, """{"v":2,"firstSeen":{},"own":[]}"""), Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 7) RuntimeException anônima em decryptBytes() e legacySecretBox.decrypt().
        val anonymousDekBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray =
                throw object : RuntimeException("pii-anon-dek-Maria") {}
        }
        cacheFile.writeText(validEnc2, Charsets.UTF_8)
        ShadowLog.clear()
        assertEquals(DispatcherCacheSnapshot.EMPTY, FileDispatcherCacheStore(cacheFile, dekBox = anonymousDekBox).read())
        assertFalse(cacheFile.exists())
        val anonDekLog = ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty()
        assertTrue(anonDekLog.endsWith(": Exception"))
        assertFalse(anonDekLog.contains("Maria"))

        val anonymousLegacyBox = object : SecretBox {
            override fun encrypt(plaintext: String): String? = null
            override fun decrypt(ciphertext: String): String =
                throw object : RuntimeException("pii-anon-v1-Carlos") {}
        }
        cacheFile.writeText("enc1:qualquer", Charsets.UTF_8)
        ShadowLog.clear()
        assertEquals(
            DispatcherCacheSnapshot.EMPTY,
            FileDispatcherCacheStore(cacheFile, dekBox = dekBox, legacySecretBox = anonymousLegacyBox).read(),
        )
        assertFalse(cacheFile.exists())
        val anonV1Log = ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty()
        assertTrue(anonV1Log.endsWith(": Exception"))
        assertFalse(anonV1Log.contains("Carlos"))
    }

    @Test(timeout = 30_000)
    fun `dispatcher cache still deletes file on oversized empty short dek and depth 9 wrapped transient cause`() {
        val snapshot = sampleSnapshot()
        val dekBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val dekBox = newDekBox(dekBridge)
        val store = FileDispatcherCacheStore(cacheFile, dekBox = dekBox, maxCacheBytes = 4096)

        // 1) Arquivo vazio (0 bytes).
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeBytes(ByteArray(0))
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 2) Arquivo acima do limite maxCacheBytes.
        cacheFile.writeBytes(ByteArray(4097) { 'a'.code.toByte() })
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 3) DEK com tamanho != 32 bytes (falha de validação em software).
        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        val validEnc2 = cacheFile.readText(Charsets.UTF_8)
        val shortDekBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(31)
        }
        assertEquals(DispatcherCacheSnapshot.EMPTY, FileDispatcherCacheStore(cacheFile, dekBox = shortDekBox).read())
        assertFalse(cacheFile.exists())

        // 4) ProviderException embrulhando AEADBadTagException (não transitória).
        cacheFile.writeText(validEnc2, Charsets.UTF_8)
        dekBridge.onGetKey = { throw ProviderException("wrap-tag", AEADBadTagException("tag")) }
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 5) Cadeia de profundidade 9 até UserNotAuthenticatedException (além do teto 8): apaga.
        cacheFile.writeText(validEnc2, Charsets.UTF_8)
        dekBridge.onGetKey = { throw buildDepthChain(9, UserNotAuthenticatedException("d9"), "cache-d9") }
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 6) Controle: cadeia de profundidade 8 preserva o arquivo.
        cacheFile.writeText(validEnc2, Charsets.UTF_8)
        dekBridge.onGetKey = { throw buildDepthChain(8, UserNotAuthenticatedException("d8"), "cache-d8") }
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertTrue(cacheFile.exists())
        dekBridge.onGetKey = null
        assertEquals(snapshot, store.read())
    }

    companion object {
        private const val KEY_DISMISSED = "op_dismissed_confirmations"
        private const val KEY_WARNED_IDS = "op_warned_confirmation_outbox_ids"
        private const val TEST_DISMISSED_ALIAS = "salao_test_dismissed_05116"
        private const val TEST_DISMISSED_AAD = "test_dismissed_aad_05116"
        private const val TEST_DEK_ALIAS = "salao_test_dek_05116"
        private const val TEST_DEK_AAD = "test_dek_aad_05116"
        private const val TEST_LEGACY_ALIAS = "salao_test_legacy_05116"
        private const val TEST_LEGACY_AAD = "test_legacy_aad_05116"
    }
}
