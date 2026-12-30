package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.security.keystore.BackendBusyException
import android.security.keystore.UserNotAuthenticatedException
import android.util.Log
import java.security.AlgorithmParameters
import java.security.Key
import java.security.ProviderException
import java.security.SecureRandom
import java.security.spec.AlgorithmParameterSpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BlindWindowTransient05116Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val blindPrefs: SharedPreferences
        get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val windowFrom = 1_760_000_000_000L
    private val chatAna = "wa:" + "1".repeat(64)
    private val chatBia = "wa:" + "2".repeat(64)
    private val originalBlindBackground = BlindWindowNotice.background

    @Before
    fun setUp() {
        resetState()
        BlindWindowNotice.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindBackground
        blindPrefs.edit().clear().commit()
        manager.cancelAll()
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        ShadowLog.clear()
    }

    // ---------- Helpers ----------

    private fun resetState() {
        ShadowLog.clear()
        BlindWindowNotice(context).clear()
        blindPrefs.edit().clear().commit()
        manager.cancelAll()
        ShadowLog.clear()
    }

    private fun blindNotice(): Notification? =
        shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)

    private fun flushNotice() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
    }

    private fun persistPending(entries: String) {
        // Simula processo reiniciado antes do retryPending() (sem scheduledPost em memória).
        resetState()
        assertTrue(
            blindPrefs.edit()
                .putLong(KEY_WINDOW_FROM, windowFrom)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, windowFrom)
                .putBoolean(KEY_POST_PENDING, true)
                .putString(KEY_ENTRIES, entries)
                .commit(),
        )
    }

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class InterceptingCipher(
        private val delegate: Cipher,
        private val onInit: (opmode: Int, key: Key) -> Unit = { _, _ -> },
    ) : Cipher(
        object : CipherSpi() {
            override fun engineSetMode(mode: String?) = Unit
            override fun engineSetPadding(padding: String?) = Unit
            override fun engineGetBlockSize(): Int = delegate.blockSize
            override fun engineGetOutputSize(inputLen: Int): Int = delegate.getOutputSize(inputLen)
            override fun engineGetIV(): ByteArray? = delegate.iv
            override fun engineGetParameters(): AlgorithmParameters? = delegate.parameters

            override fun engineInit(opmode: Int, key: Key?, random: SecureRandom?) {
                requireNotNull(key)
                onInit(opmode, key)
                if (random != null) {
                    delegate.init(opmode, key, random)
                } else {
                    delegate.init(opmode, key)
                }
            }

            override fun engineInit(
                opmode: Int,
                key: Key?,
                params: AlgorithmParameterSpec?,
                random: SecureRandom?,
            ) {
                requireNotNull(key)
                onInit(opmode, key)
                when {
                    params != null && random != null -> delegate.init(opmode, key, params, random)
                    params != null -> delegate.init(opmode, key, params)
                    random != null -> delegate.init(opmode, key, random)
                    else -> delegate.init(opmode, key)
                }
            }

            override fun engineInit(
                opmode: Int,
                key: Key?,
                params: AlgorithmParameters?,
                random: SecureRandom?,
            ) {
                requireNotNull(key)
                onInit(opmode, key)
                when {
                    params != null && random != null -> delegate.init(opmode, key, params, random)
                    params != null -> delegate.init(opmode, key, params)
                    random != null -> delegate.init(opmode, key, random)
                    else -> delegate.init(opmode, key)
                }
            }

            override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray? =
                delegate.update(input ?: ByteArray(0), inputOffset, inputLen)

            override fun engineUpdate(
                input: ByteArray?,
                inputOffset: Int,
                inputLen: Int,
                output: ByteArray?,
                outputOffset: Int,
            ): Int = delegate.update(input ?: ByteArray(0), inputOffset, inputLen, output ?: ByteArray(0), outputOffset)

            override fun engineUpdateAAD(src: ByteArray, offset: Int, len: Int) {
                delegate.updateAAD(src, offset, len)
            }

            override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray =
                delegate.doFinal(input ?: ByteArray(0), inputOffset, inputLen)

            override fun engineDoFinal(
                input: ByteArray?,
                inputOffset: Int,
                inputLen: Int,
                output: ByteArray?,
                outputOffset: Int,
            ): Int = delegate.doFinal(input ?: ByteArray(0), inputOffset, inputLen, output ?: ByteArray(0), outputOffset)
        },
        delegate.provider,
        delegate.algorithm,
    )

    private class FakeKeyStoreBridge(
        initialKey: Key? = null,
        initialContainsAlias: Boolean = initialKey != null,
    ) : AndroidKeyStoreBridge {
        var currentKey: Key? = initialKey
        var aliasPresent: Boolean = initialContainsAlias
        val encryptInitCalls = AtomicInteger(0)
        val decryptInitCalls = AtomicInteger(0)
        var onDecryptInit: ((Key) -> Unit)? = null

        override fun openKeyStore(): KeyStoreHandle = object : KeyStoreHandle {
            override fun getKey(alias: String): Key? = currentKey

            override fun containsAlias(alias: String): Boolean = aliasPresent

            override fun deleteEntry(alias: String) {
                currentKey = null
                aliasPresent = false
            }
        }

        override fun generateKey(alias: String): SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
                .also {
                    currentKey = it
                    aliasPresent = true
                }

        override fun createCipher(): Cipher {
            val delegate = Cipher.getInstance("AES/GCM/NoPadding")
            return InterceptingCipher(
                delegate = delegate,
                onInit = { opmode, key ->
                    if (opmode == Cipher.ENCRYPT_MODE) {
                        encryptInitCalls.incrementAndGet()
                    } else if (opmode == Cipher.DECRYPT_MODE) {
                        decryptInitCalls.incrementAndGet()
                        onDecryptInit?.invoke(key)
                    }
                },
            )
        }
    }

    private fun newSecretBox(bridge: AndroidKeyStoreBridge): AndroidKeyStoreSecretBox =
        AndroidKeyStoreSecretBox(
            keyAlias = TEST_ALIAS,
            aad = TEST_AAD,
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar aviso de clientes sem resposta",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar aviso de clientes sem resposta",
            prefix = BlindWindowNotice.ENCRYPTED_PREFIX,
            keyStoreBridge = bridge,
            useTestEphemeralFallback = false,
        )

    private fun newNotice(bridge: AndroidKeyStoreBridge): BlindWindowNotice =
        BlindWindowNotice(context, now = { windowFrom }, secretBox = newSecretBox(bridge))

    private fun flipFirstCiphertextByte(ciphertext: String): String {
        val body = ciphertext.removePrefix(BlindWindowNotice.ENCRYPTED_PREFIX)
        val separator = body.indexOf(':')
        assertTrue("ciphertext deve conter separador IV:dados", separator > 0)
        val iv = body.substring(0, separator)
        val bytes = Base64.getDecoder().decode(body.substring(separator + 1))
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        return "${BlindWindowNotice.ENCRYPTED_PREFIX}$iv:${Base64.getEncoder().encodeToString(bytes)}"
    }

    private fun instantiateApi33KeyStoreException(
        errorCode: Int,
        message: String = "segredo_keystore_bw_05116",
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

    private fun assertRecordPreservesOnTransientDecryptInit(
        failureFactory: () -> Exception,
        expectedErrorName: String,
        secretMarker: String,
    ) {
        resetState()
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val notice = newNotice(bridge)

        assertTrue(notice.record(windowFrom, chatAna, "Ana"))
        val rawAntes = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        val recordedAtAntes = blindPrefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L)
        assertTrue(rawAntes.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        // Com aspas: o texto cifrado (Base64) traz "Ana" por acaso cerca de 1 vez em 1.850 e derrubou o CI em 29/12/2026.
        assertFalse(rawAntes.contains("\"Ana\""))
        assertTrue(blindPrefs.getBoolean(KEY_POST_PENDING, false))

        val encryptBefore = bridge.encryptInitCalls.get()
        val decryptBefore = bridge.decryptInitCalls.get()
        bridge.onDecryptInit = { throw failureFactory() }
        ShadowLog.clear()

        assertFalse(notice.record(windowFrom, chatBia, "Bia"))
        assertEquals(decryptBefore + 1, bridge.decryptInitCalls.get())
        assertEquals(encryptBefore, bridge.encryptInitCalls.get())
        assertEquals(rawAntes, blindPrefs.getString(KEY_ENTRIES, null))
        assertTrue(blindPrefs.getBoolean(KEY_POST_PENDING, false))
        assertEquals(windowFrom, blindPrefs.getLong(KEY_WINDOW_FROM, 0L))
        assertEquals(recordedAtAntes, blindPrefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))

        val logs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: $expectedErrorName", logs.single().msg)
        assertFalse(logs.single().msg.orEmpty().contains("Ana"))
        assertFalse(logs.single().msg.orEmpty().contains("Bia"))
        assertFalse(logs.single().msg.orEmpty().contains(secretMarker))

        bridge.onDecryptInit = null
        assertTrue(notice.record(windowFrom, chatBia, "Bia"))
        assertEquals(listOf(chatAna to "Ana", chatBia to "Bia"), notice.readEntries())
        flushNotice()
        val posted = requireNotNull(blindNotice())
        assertEquals("2 clientes ficaram sem resposta", posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        val bigText = posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        assertTrue(bigText.contains("Ana"))
        assertTrue(bigText.contains("Bia"))
    }

    private fun assertRetryAndPostPreserveOnTransientFailure(
        failureFactory: () -> Exception,
        expectedErrorName: String,
        secretMarker: String,
    ) {
        resetState()
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val notice = newNotice(bridge)

        assertTrue(notice.record(windowFrom, chatAna, "Ana"))
        val rawAntes = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        val recordedAtAntes = blindPrefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L)
        assertTrue(blindPrefs.getBoolean(KEY_POST_PENDING, false))

        val decryptBefore = bridge.decryptInitCalls.get()
        bridge.onDecryptInit = { throw failureFactory() }
        ShadowLog.clear()

        // 1) Falha transitória durante o delay: postPending() deve preservar entries e post_pending = true.
        flushNotice()
        assertEquals(decryptBefore + 1, bridge.decryptInitCalls.get())
        assertEquals(rawAntes, blindPrefs.getString(KEY_ENTRIES, null))
        assertTrue(blindPrefs.getBoolean(KEY_POST_PENDING, false))
        assertEquals(windowFrom, blindPrefs.getLong(KEY_WINDOW_FROM, 0L))
        assertEquals(recordedAtAntes, blindPrefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))
        assertNull(blindNotice())

        // 2) Sem agendamento pendente em memória: retryPending() deve retornar false sem limpar blind_window_notice.
        assertFalse(notice.retryPending())
        assertEquals(decryptBefore + 2, bridge.decryptInitCalls.get())
        assertEquals(rawAntes, blindPrefs.getString(KEY_ENTRIES, null))
        assertTrue(blindPrefs.getBoolean(KEY_POST_PENDING, false))
        assertEquals(windowFrom, blindPrefs.getLong(KEY_WINDOW_FROM, 0L))
        assertEquals(recordedAtAntes, blindPrefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))
        assertNull(blindNotice())

        val logs = ShadowLog.getLogsForTag(TAG)
        assertEquals(2, logs.size)
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(logs.all { it.msg == "não consegui decifrar aviso de clientes sem resposta: $expectedErrorName" })
        assertTrue(logs.none { it.msg.orEmpty().contains("Ana") || it.msg.orEmpty().contains(secretMarker) })

        // Contrato público de readEntries() permanece emptyList() sob falha transitória.
        assertTrue(notice.readEntries().isEmpty())
        assertEquals(rawAntes, blindPrefs.getString(KEY_ENTRIES, null))

        // 3) Recuperação: após limpar falha, retryPending() reagenda e entrega notificação contendo "Ana".
        bridge.onDecryptInit = null
        assertTrue(notice.retryPending())
        flushNotice()
        val posted = requireNotNull(blindNotice())
        assertEquals("1 cliente ficou sem resposta", posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertTrue(posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().contains("Ana"))
        assertFalse(blindPrefs.getBoolean(KEY_POST_PENDING, false))
        assertEquals(rawAntes, blindPrefs.getString(KEY_ENTRIES, null))
        assertEquals(listOf(chatAna to "Ana"), notice.readEntries())
    }

    // ---------- 1) record() sob falha transitória apenas em onDecryptInit ----------

    @Test(timeout = 30_000)
    fun `api 28 record preserves encrypted entries on UserNotAuthenticatedException in onDecryptInit`() {
        val marker = "segredo-bw-auth-record"
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { UserNotAuthenticatedException(marker) },
            expectedErrorName = "UserNotAuthenticatedException",
            secretMarker = marker,
        )
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { ProviderException(marker, UserNotAuthenticatedException(marker)) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 record preserves encrypted entries on BackendBusyException in onDecryptInit`() {
        val marker = "segredo-bw-busy-record"
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { BackendBusyException(50L, marker) },
            expectedErrorName = "BackendBusyException",
            secretMarker = marker,
        )
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { ProviderException(marker, BackendBusyException(50L, marker)) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `api 33 record preserves encrypted entries on transient and auth KeyStoreException in onDecryptInit`() {
        val marker = "segredo_keystore_bw_05116"
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { transientEx },
            expectedErrorName = "KeyStoreException",
            secretMarker = marker,
        )
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { ProviderException(marker, transientEx) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )

        val authEx = findApi33KeyStoreException({ it.requiresUserAuthentication() }, "requiresUserAuthentication")
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { authEx },
            expectedErrorName = "KeyStoreException",
            secretMarker = marker,
        )
        assertRecordPreservesOnTransientDecryptInit(
            failureFactory = { ProviderException(marker, authEx) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    // ---------- 2) retryPending() e postPending() sob falha transitória ----------

    @Test(timeout = 30_000)
    fun `api 28 retryPending and postPending preserve entries on UserNotAuthenticatedException and deliver after recovery`() {
        val marker = "segredo-bw-auth-retry"
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { UserNotAuthenticatedException(marker) },
            expectedErrorName = "UserNotAuthenticatedException",
            secretMarker = marker,
        )
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { ProviderException(marker, UserNotAuthenticatedException(marker)) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [31])
    fun `api 31 retryPending and postPending preserve entries on BackendBusyException and deliver after recovery`() {
        val marker = "segredo-bw-busy-retry"
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { BackendBusyException(50L, marker) },
            expectedErrorName = "BackendBusyException",
            secretMarker = marker,
        )
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { ProviderException(marker, BackendBusyException(50L, marker)) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `api 33 retryPending and postPending preserve entries on transient and auth KeyStoreException and deliver after recovery`() {
        val marker = "segredo_keystore_bw_05116"
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { transientEx },
            expectedErrorName = "KeyStoreException",
            secretMarker = marker,
        )
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { ProviderException(marker, transientEx) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )

        val authEx = findApi33KeyStoreException({ it.requiresUserAuthentication() }, "requiresUserAuthentication")
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { authEx },
            expectedErrorName = "KeyStoreException",
            secretMarker = marker,
        )
        assertRetryAndPostPreserveOnTransientFailure(
            failureFactory = { ProviderException(marker, authEx) },
            expectedErrorName = "ProviderException",
            secretMarker = marker,
        )
    }

    // ---------- 3) Controle negativo (discriminação) ----------

    @Test(timeout = 30_000)
    fun `negative control clears entries and recovers on AEADBadTagException tampered ciphertext wrapped non-transient error and KeyUnavailableException`() {
        // Caso 1: AEADBadTagException (chave diferente).
        resetState()
        val oldNotice = newNotice(FakeKeyStoreBridge(initialKey = newAesKey()))
        val newNotice = newNotice(FakeKeyStoreBridge(initialKey = newAesKey()))
        assertTrue(oldNotice.record(windowFrom, chatAna, "Ana"))
        val oldCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        persistPending(oldCipher)
        assertFalse(newNotice.retryPending())
        assertTrue("AEADBadTagException deve continuar limpando blind_window_notice", blindPrefs.all.isEmpty())
        flushNotice()
        assertNull(blindNotice())
        val tagLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, tagLogs.size)
        assertEquals(Log.WARN, tagLogs.single().type)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: AEADBadTagException", tagLogs.single().msg)
        assertTrue(newNotice.record(windowFrom, chatBia, "Bia"))
        assertEquals(listOf(chatBia to "Bia"), newNotice.readEntries())

        // Caso 2: cifra adulterada em retryPending() limpa prefs e permite nova lista.
        resetState()
        val tamperedBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val tamperedNotice = newNotice(tamperedBridge)
        assertTrue(tamperedNotice.record(windowFrom, chatAna, "Ana"))
        val validCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        persistPending(flipFirstCiphertextByte(validCipher))
        assertFalse(tamperedNotice.retryPending())
        assertTrue("cifra adulterada deve continuar limpando blind_window_notice", blindPrefs.all.isEmpty())
        flushNotice()
        assertNull(blindNotice())
        val tamperedLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, tamperedLogs.size)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: AEADBadTagException", tamperedLogs.single().msg)
        assertTrue(tamperedNotice.record(windowFrom, chatBia, "Bia"))
        assertEquals(listOf(chatBia to "Bia"), tamperedNotice.readEntries())

        // Caso 3: cifra adulterada em record() direto inicia nova lista sem travar.
        resetState()
        val directNotice = newNotice(FakeKeyStoreBridge(initialKey = newAesKey()))
        assertTrue(directNotice.record(windowFrom, chatAna, "Ana"))
        val directCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        persistPending(flipFirstCiphertextByte(directCipher))
        assertTrue(directNotice.record(windowFrom, chatBia, "Bia"))
        assertEquals(listOf(chatBia to "Bia"), directNotice.readEntries())
        val directLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, directLogs.size)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: AEADBadTagException", directLogs.single().msg)

        // Caso 4: cifra adulterada durante o delay faz postPending() limpar prefs sem postar.
        resetState()
        val delayNotice = newNotice(FakeKeyStoreBridge(initialKey = newAesKey()))
        assertTrue(delayNotice.record(windowFrom, chatAna, "Ana"))
        val delayCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        assertTrue(blindPrefs.edit().putString(KEY_ENTRIES, flipFirstCiphertextByte(delayCipher)).commit())
        ShadowLog.clear()
        flushNotice()
        assertTrue("postPending com cifra adulterada deve limpar blind_window_notice", blindPrefs.all.isEmpty())
        assertNull(blindNotice())
        val delayLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, delayLogs.size)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: AEADBadTagException", delayLogs.single().msg)

        // Caso 5: ProviderException embrulhando AEADBadTagException (não transitória) continua limpando prefs.
        resetState()
        val wrappedBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val wrappedNotice = newNotice(wrappedBridge)
        assertTrue(wrappedNotice.record(windowFrom, chatAna, "Ana"))
        val wrappedCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        persistPending(wrappedCipher)
        wrappedBridge.onDecryptInit = { throw ProviderException("wrap-tag", AEADBadTagException("tag")) }
        assertFalse(wrappedNotice.retryPending())
        assertTrue(blindPrefs.all.isEmpty())
        val wrappedLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, wrappedLogs.size)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: ProviderException", wrappedLogs.single().msg)

        // Caso 6: KeyUnavailableException (alias órfão) não é transitória em BlindWindowNotice: limpa e deixa regravar.
        resetState()
        val orphanBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val orphanNotice = newNotice(orphanBridge)
        assertTrue(orphanNotice.record(windowFrom, chatAna, "Ana"))
        val orphanCipher = checkNotNull(blindPrefs.getString(KEY_ENTRIES, null))
        persistPending(orphanCipher)
        orphanBridge.currentKey = null
        orphanBridge.aliasPresent = true
        assertFalse(orphanNotice.retryPending())
        assertTrue(blindPrefs.all.isEmpty())
        val orphanLogs = ShadowLog.getLogsForTag(TAG)
        assertEquals(1, orphanLogs.size)
        assertEquals("não consegui decifrar aviso de clientes sem resposta: KeyUnavailableException", orphanLogs.single().msg)
        assertTrue(orphanNotice.record(windowFrom, chatBia, "Bia"))
        assertEquals(listOf(chatBia to "Bia"), orphanNotice.readEntries())
    }

    companion object {
        private const val TAG = "BlindWindowNotice"
        private const val KEY_WINDOW_FROM = "window_from"
        private const val KEY_ENTRIES = "entries"
        private const val KEY_POST_PENDING = "post_pending"
        private const val TEST_ALIAS = "salao_test_blind_window_05116"
        private const val TEST_AAD = "test_blind_window_aad_05116"
    }
}
