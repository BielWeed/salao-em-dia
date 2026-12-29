package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.security.AlgorithmParameters
import java.security.InvalidKeyException
import java.security.Key
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.security.spec.AlgorithmParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.ShortBufferException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class KeyStoreRecoveryAndPersistFlush05109Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before
    fun setUp() {
        ShadowLog.clear()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        MessagingSettings(context).setListenerConnected(false)
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        ShadowLog.clear()
    }

    // ---------- Helpers ----------

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private fun nonSecretKey(): Key = object : Key {
        override fun getAlgorithm(): String = "RSA"
        override fun getFormat(): String = "X.509"
        override fun getEncoded(): ByteArray = ByteArray(0)
    }

    private fun newSecretBox(
        bridge: AndroidKeyStoreBridge,
        useTestEphemeralFallback: Boolean = false,
        tag: String = TEST_TAG,
    ): AndroidKeyStoreSecretBox = AndroidKeyStoreSecretBox(
        keyAlias = TEST_ALIAS,
        aad = TEST_AAD,
        tag = tag,
        encryptFailureMessage = "falha ao cifrar",
        keyStoreUnavailableMessage = "keystore indisponivel",
        prefix = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX,
        keyStoreBridge = bridge,
        useTestEphemeralFallback = useTestEphemeralFallback,
    )

    private class InterceptingCipher(
        private val delegate: Cipher,
        private val onInit: (opmode: Int, key: Key) -> Unit = { _, _ -> },
        private val onDoFinal: () -> Unit = {},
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

            override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray {
                onDoFinal()
                return delegate.doFinal(input ?: ByteArray(0), inputOffset, inputLen)
            }

            override fun engineDoFinal(
                input: ByteArray?,
                inputOffset: Int,
                inputLen: Int,
                output: ByteArray?,
                outputOffset: Int,
            ): Int {
                onDoFinal()
                return delegate.doFinal(input ?: ByteArray(0), inputOffset, inputLen, output ?: ByteArray(0), outputOffset)
            }
        },
        delegate.provider,
        delegate.algorithm,
    )

    private class FakeKeyStoreBridge(
        initialKey: Key? = null,
        initialContainsAlias: Boolean = initialKey != null,
    ) : AndroidKeyStoreBridge {
        private val stateLock = Any()
        var currentKey: Key? = initialKey
        var aliasPresent: Boolean = initialContainsAlias
        val openCalls = AtomicInteger(0)
        val getKeyCalls = AtomicInteger(0)
        val containsAliasCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        val generateCalls = AtomicInteger(0)
        val encryptInitCalls = AtomicInteger(0)

        var onOpenKeyStore: (() -> Unit)? = null
        var onGetKey: ((String) -> Key?)? = null
        var onContainsAlias: ((String) -> Boolean)? = null
        var onDeleteEntry: ((String) -> Unit)? = null
        var onGenerateKey: ((String) -> SecretKey)? = null
        var onEncryptInit: ((Key) -> Unit)? = null
        var onEncryptDoFinal: (() -> Unit)? = null
        var onDecryptInit: ((Key) -> Unit)? = null

        override fun openKeyStore(): KeyStoreHandle {
            openCalls.incrementAndGet()
            onOpenKeyStore?.invoke()
            return object : KeyStoreHandle {
                override fun getKey(alias: String): Key? {
                    getKeyCalls.incrementAndGet()
                    onGetKey?.let { return it(alias) }
                    return synchronized(stateLock) { currentKey }
                }

                override fun containsAlias(alias: String): Boolean {
                    containsAliasCalls.incrementAndGet()
                    onContainsAlias?.let { return it(alias) }
                    return synchronized(stateLock) { aliasPresent }
                }

                override fun deleteEntry(alias: String) {
                    deleteCalls.incrementAndGet()
                    onDeleteEntry?.invoke(alias)
                    synchronized(stateLock) {
                        currentKey = null
                        aliasPresent = false
                    }
                }
            }
        }

        override fun generateKey(alias: String): SecretKey {
            generateCalls.incrementAndGet()
            val generated = onGenerateKey?.invoke(alias)
                ?: KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
            synchronized(stateLock) {
                currentKey = generated
                aliasPresent = true
            }
            return generated
        }

        override fun createCipher(): Cipher {
            val delegate = Cipher.getInstance("AES/GCM/NoPadding")
            return InterceptingCipher(
                delegate = delegate,
                onInit = { opmode, key ->
                    if (opmode == Cipher.ENCRYPT_MODE) {
                        encryptInitCalls.incrementAndGet()
                        onEncryptInit?.invoke(key)
                    } else if (opmode == Cipher.DECRYPT_MODE) {
                        onDecryptInit?.invoke(key)
                    }
                },
                onDoFinal = {
                    onEncryptDoFinal?.invoke()
                },
            )
        }
    }

    private fun instantiateApi33KeyStoreException(
        errorCode: Int,
        message: String = "segredo_keystore",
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

    private data class RecordedWrite(
        val snapshot: DispatcherCacheSnapshot,
        val capturedEpoch: Long,
        val accepted: Boolean,
        val threadName: String,
    )

    private class FakeDispatcherCacheStore : DispatcherCacheStore {
        private val clearEpoch = AtomicLong(0L)
        val writes = CopyOnWriteArrayList<RecordedWrite>()
        val blockNextWrite = AtomicBoolean(false)
        @Volatile var writeStarted = CountDownLatch(1)
        @Volatile var writeRelease = CountDownLatch(1)

        override fun read(): DispatcherCacheSnapshot = DispatcherCacheSnapshot.EMPTY

        override fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean {
            if (blockNextWrite.compareAndSet(true, false)) {
                writeStarted.countDown()
                writeRelease.await(5L, TimeUnit.SECONDS)
            }
            val accepted = clearEpoch.get() == capturedEpoch
            writes.add(
                RecordedWrite(
                    snapshot = snapshot,
                    capturedEpoch = capturedEpoch,
                    accepted = accepted,
                    threadName = Thread.currentThread().name,
                ),
            )
            return accepted
        }

        override fun clear() {
            clearEpoch.incrementAndGet()
        }

        override fun currentClearEpoch(): Long = clearEpoch.get()
    }

    private fun operationalBatch(
        chatId: String,
        eventKey: String,
        body: String = "oi",
        own: Boolean = false,
        at: Long = System.currentTimeMillis() - 1_000L,
    ) = OperationalBatch(
        identityHash = chatId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = "Cliente",
        events = listOf(OperationalEvent(eventKey, body, at, own = own)),
    )

    private fun ownerSbn(
        at: Long,
        shortcut: String,
        clientBody: String,
        ownerBody: String,
        id: Int,
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(clientBody, at - 1_000L, peer))
            .addMessage(Notification.MessagingStyle.Message(ownerBody, at, self))
        val notification = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            at,
        )
    }

    // ---------- 1) AndroidKeyStoreSecretBox: API < 33 ----------

    @Test(timeout = 15_000)
    fun `api 28 recovers from getKey and encrypt failures without calling api 33 inspector`() {
        val getKeyErrors = listOf(
            UnrecoverableKeyException("unrecoverable key"),
            UnrecoverableEntryException("unrecoverable entry"),
            java.security.KeyStoreException("keystore broken"),
            InvalidKeyException("invalid key"),
            ProviderException("provider broken"),
        )
        for (error in getKeyErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val failOnce = AtomicBoolean(true)
            bridge.onGetKey = {
                if (failOnce.compareAndSet(true, false)) throw error else bridge.currentKey
            }
            val box = newSecretBox(bridge)
            val encrypted = box.encrypt("valor-api28")
            assertNotNull("esperava recuperação para ${error.javaClass.simpleName}", encrypted)
            assertEquals("valor-api28", box.decrypt(encrypted!!))
            assertEquals("deleteEntry para ${error.javaClass.simpleName}", 1, bridge.deleteCalls.get())
            assertEquals("generateKey para ${error.javaClass.simpleName}", 1, bridge.generateCalls.get())
        }

        val staleKey = newAesKey()
        val bridge = FakeKeyStoreBridge(initialKey = staleKey)
        bridge.onEncryptInit = { key ->
            if (key === staleKey) throw KeyPermanentlyInvalidatedException("invalidated")
        }
        val box = newSecretBox(bridge)
        val encrypted = box.encrypt("apos-invalidacao")
        assertNotNull(encrypted)
        assertEquals("apos-invalidacao", box.decrypt(encrypted!!))
        assertEquals(1, bridge.deleteCalls.get())
        assertEquals(1, bridge.generateCalls.get())
        assertEquals(2, bridge.encryptInitCalls.get())
    }

    @Test(timeout = 15_000)
    fun `openKeyStore failure never deletes or generates key`() {
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
        bridge.onOpenKeyStore = { throw java.security.KeyStoreException("daemon down") }
        val box = newSecretBox(bridge)
        assertNull(box.encrypt("nao-cifrar"))
        assertEquals(0, bridge.deleteCalls.get())
        assertEquals(0, bridge.generateCalls.get())
    }

    @Test(timeout = 15_000)
    fun `getKey null or non-SecretKey handles delete only when alias exists`() {
        // Caso 1: null com containsAlias == false -> gera sem deletar
        val freshBridge = FakeKeyStoreBridge(initialKey = null, initialContainsAlias = false)
        val freshBox = newSecretBox(freshBridge)
        val freshEncrypted = freshBox.encrypt("novo")
        assertNotNull(freshEncrypted)
        assertEquals("novo", freshBox.decrypt(freshEncrypted!!))
        assertEquals(0, freshBridge.deleteCalls.get())
        assertEquals(1, freshBridge.generateCalls.get())

        // Caso 2: null com containsAlias == true -> deleta e gera
        val orphanBridge = FakeKeyStoreBridge(initialKey = null, initialContainsAlias = true)
        val orphanBox = newSecretBox(orphanBridge)
        val orphanEncrypted = orphanBox.encrypt("orfao")
        assertNotNull(orphanEncrypted)
        assertEquals("orfao", orphanBox.decrypt(orphanEncrypted!!))
        assertEquals(1, orphanBridge.deleteCalls.get())
        assertEquals(1, orphanBridge.generateCalls.get())

        // Caso 3: retorno não-SecretKey -> deleta e gera
        val wrongTypeBridge = FakeKeyStoreBridge(initialKey = nonSecretKey(), initialContainsAlias = true)
        val wrongTypeBox = newSecretBox(wrongTypeBridge)
        val wrongTypeEncrypted = wrongTypeBox.encrypt("tipo-errado")
        assertNotNull(wrongTypeEncrypted)
        assertEquals("tipo-errado", wrongTypeBox.decrypt(wrongTypeEncrypted!!))
        assertEquals(1, wrongTypeBridge.deleteCalls.get())
        assertEquals(1, wrongTypeBridge.generateCalls.get())
    }

    @Test(timeout = 15_000)
    fun `non-recoverable encrypt errors and freshly created or explicit-iv keys never loop or recreate`() {
        val nonRecoverableErrors = listOf(
            AEADBadTagException("tag"),
            IllegalStateException("state"),
            IllegalArgumentException("arg"),
            BadPaddingException("pad"),
            IllegalBlockSizeException("block"),
            ShortBufferException("short"),
        )
        for (error in nonRecoverableErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            bridge.onEncryptInit = { throw error }
            val box = newSecretBox(bridge)
            assertNull("não devia recuperar de ${error.javaClass.simpleName}", box.encrypt("texto"))
            assertEquals(0, bridge.deleteCalls.get())
            assertEquals(0, bridge.generateCalls.get())
            assertEquals(1, bridge.encryptInitCalls.get())
        }

        // Chave recém-criada que falha em encrypt: zero deleteEntry, apenas 1 generateKey, zero retentativa.
        val freshlyCreatedBridge = FakeKeyStoreBridge(initialKey = null, initialContainsAlias = false)
        freshlyCreatedBridge.onEncryptInit = { throw KeyPermanentlyInvalidatedException("new-key-failed") }
        assertNull(newSecretBox(freshlyCreatedBridge).encrypt("texto"))
        assertEquals(0, freshlyCreatedBridge.deleteCalls.get())
        assertEquals(1, freshlyCreatedBridge.generateCalls.get())
        assertEquals(1, freshlyCreatedBridge.encryptInitCalls.get())

        // Chave pré-existente falha e a retentativa também falha: exatamente 1 delete, 1 generate, 2 tentativas.
        val retryFailBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        retryFailBridge.onEncryptInit = { throw KeyPermanentlyInvalidatedException("always-fails") }
        assertNull(newSecretBox(retryFailBridge).encrypt("texto"))
        assertEquals(1, retryFailBridge.deleteCalls.get())
        assertEquals(1, retryFailBridge.generateCalls.get())
        assertEquals(2, retryFailBridge.encryptInitCalls.get())

        // useExplicitIv (fallback efêmero) falhando em encrypt: zero delete, zero generate.
        val explicitIvBridge = FakeKeyStoreBridge(initialKey = null, initialContainsAlias = false)
        explicitIvBridge.onOpenKeyStore = { throw java.security.KeyStoreException("no keystore") }
        explicitIvBridge.onEncryptInit = { throw InvalidKeyException("explicit-iv-fail") }
        assertNull(newSecretBox(explicitIvBridge, useTestEphemeralFallback = true).encrypt("texto"))
        assertEquals(0, explicitIvBridge.deleteCalls.get())
        assertEquals(0, explicitIvBridge.generateCalls.get())
        assertEquals(1, explicitIvBridge.encryptInitCalls.get())
    }

    @Test(timeout = 15_000)
    fun `decryptRaw never calls deleteEntry or generateKey under any failure`() {
        val validBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val boxForEncrypt = newSecretBox(validBridge)
        val ciphertext = checkNotNull(boxForEncrypt.encrypt("mensagem"))
        val wrapped = checkNotNull(boxForEncrypt.encryptBytes(byteArrayOf(1, 2, 3, 4)))

        // 1) openKeyStore falha
        val openFail = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onOpenKeyStore = { throw java.security.KeyStoreException("down") }
        }
        try {
            newSecretBox(openFail).decrypt(ciphertext)
            fail("esperava exceção")
        } catch (_: java.security.KeyStoreException) {
            assertEquals(0, openFail.deleteCalls.get())
            assertEquals(0, openFail.generateCalls.get())
        }

        // 2) getKey falha com UnrecoverableKeyException
        val getFail = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onGetKey = { throw UnrecoverableKeyException("lost") }
        }
        try {
            newSecretBox(getFail).decryptBytes(wrapped)
            fail("esperava exceção")
        } catch (_: UnrecoverableKeyException) {
            assertEquals(0, getFail.deleteCalls.get())
            assertEquals(0, getFail.generateCalls.get())
        }

        // 3) getKey retorna null
        val nullKey = FakeKeyStoreBridge(initialKey = null, initialContainsAlias = true)
        try {
            newSecretBox(nullKey).decrypt(ciphertext)
            fail("esperava exceção")
        } catch (_: IllegalStateException) {
            assertEquals(0, nullKey.deleteCalls.get())
            assertEquals(0, nullKey.generateCalls.get())
        }

        // 4) chave errada (AEADBadTagException)
        val wrongKey = FakeKeyStoreBridge(initialKey = newAesKey())
        try {
            newSecretBox(wrongKey).decrypt(ciphertext)
            fail("esperava exceção")
        } catch (_: AEADBadTagException) {
            assertEquals(0, wrongKey.deleteCalls.get())
            assertEquals(0, wrongKey.generateCalls.get())
        }

        // 5) IV / envelope inválido falha antes de tocar openKeyStore
        val neverOpen = FakeKeyStoreBridge(initialKey = newAesKey())
        try {
            newSecretBox(neverOpen).decryptBytes(byteArrayOf(1, 2, 3))
            fail("esperava IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            assertEquals(0, neverOpen.openCalls.get())
            assertEquals(0, neverOpen.deleteCalls.get())
            assertEquals(0, neverOpen.generateCalls.get())
        }
    }

    @Test(timeout = 15_000)
    fun `logs contain only error simpleName and never leak error message or pii`() {
        val nomeClienteTeste = "Maria Souza 11 98888-7777"
        val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onDeleteEntry = { throw java.security.KeyStoreException("delete:$nomeClienteTeste") }
            onEncryptInit = { throw KeyPermanentlyInvalidatedException("init:$nomeClienteTeste") }
        }
        ShadowLog.clear()
        assertNull(newSecretBox(bridge, tag = "KeyStorePiiTest").encrypt("conteudo:$nomeClienteTeste"))
        val logs = ShadowLog.getLogsForTag("KeyStorePiiTest").map { it.msg.orEmpty() }
        assertTrue("esperava ao menos 2 logs (delete + encrypt)", logs.size >= 2)
        assertTrue(logs.none { it.contains(nomeClienteTeste) })
        assertTrue(logs.any { it.contains("KeyStoreException") })
        assertTrue(logs.any { it.contains("KeyPermanentlyInvalidatedException") })
    }

    @Test(timeout = 15_000)
    fun `api 28 blocks deleteEntry and generateKey for UserNotAuthenticatedException in getKey and encryptInit`() {
        fun buildDepthChain(depth: Int, leaf: Throwable, label: String): Throwable {
            var current: Throwable = leaf
            repeat(depth - 2) { idx ->
                current = RuntimeException("$label-$idx", current)
            }
            return ProviderException("$label-outer", current)
        }

        // getKey: direta, embrulhada, profundidade 8 (bloqueia) e ciclo com auth (bloqueia).
        val cycleAuthGetA = ProviderException("get-cycle-auth-a")
        val cycleAuthGetB = UserNotAuthenticatedException("get-cycle-auth-b", cycleAuthGetA)
        cycleAuthGetA.initCause(cycleAuthGetB)
        val blockingGetErrors = listOf(
            "direta" to UserNotAuthenticatedException("get-direct-auth"),
            "embrulhada" to ProviderException("get-wrap-auth", UserNotAuthenticatedException("get-inner-auth")),
            "profundidade-8" to buildDepthChain(8, UserNotAuthenticatedException("get-d8-auth"), "get-d8"),
            "ciclo-com-auth" to cycleAuthGetA,
        )
        for ((label, error) in blockingGetErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onGetKey = { throw error }
            }
            assertNull("getKey $label devia retornar null", newSecretBox(bridge).encrypt("texto-$label"))
            assertEquals("getKey $label devia ter 0 deleteEntry", 0, bridge.deleteCalls.get())
            assertEquals("getKey $label devia ter 0 generateKey", 0, bridge.generateCalls.get())
        }

        // getKey: profundidade 9 (para no teto 8) e ciclo sem auth recuperam sem StackOverflowError.
        val cyclePlainGetA = ProviderException("get-cycle-plain-a")
        val cyclePlainGetB = RuntimeException("get-cycle-plain-b", cyclePlainGetA)
        cyclePlainGetA.initCause(cyclePlainGetB)
        val recoveringGetErrors = listOf(
            "profundidade-9" to buildDepthChain(9, UserNotAuthenticatedException("get-d9-auth"), "get-d9"),
            "ciclo-sem-auth" to cyclePlainGetA,
        )
        for ((label, error) in recoveringGetErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey())
            val failOnce = AtomicBoolean(true)
            bridge.onGetKey = {
                if (failOnce.compareAndSet(true, false)) throw error else bridge.currentKey
            }
            val box = newSecretBox(bridge)
            val encrypted = box.encrypt("recuperado-get-$label")
            assertNotNull("getKey $label devia recuperar", encrypted)
            assertEquals("recuperado-get-$label", box.decrypt(encrypted!!))
            assertEquals("getKey $label devia ter 1 deleteEntry", 1, bridge.deleteCalls.get())
            assertEquals("getKey $label devia ter 1 generateKey", 1, bridge.generateCalls.get())
        }

        // encryptInit: direta, embrulhada, profundidade 8 (bloqueia) e ciclo com auth (bloqueia).
        val cycleAuthEncA = ProviderException("enc-cycle-auth-a")
        val cycleAuthEncB = UserNotAuthenticatedException("enc-cycle-auth-b", cycleAuthEncA)
        cycleAuthEncA.initCause(cycleAuthEncB)
        val blockingEncErrors = listOf(
            "direta" to UserNotAuthenticatedException("enc-direct-auth"),
            "embrulhada" to ProviderException("enc-wrap-auth", UserNotAuthenticatedException("enc-inner-auth")),
            "profundidade-8" to buildDepthChain(8, UserNotAuthenticatedException("enc-d8-auth"), "enc-d8"),
            "ciclo-com-auth" to cycleAuthEncA,
        )
        for ((label, error) in blockingEncErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onEncryptInit = { throw error }
            }
            assertNull("encryptInit $label devia retornar null", newSecretBox(bridge).encrypt("texto-$label"))
            assertEquals("encryptInit $label devia ter 0 deleteEntry", 0, bridge.deleteCalls.get())
            assertEquals("encryptInit $label devia ter 0 generateKey", 0, bridge.generateCalls.get())
            assertEquals("encryptInit $label devia ter 1 tentativa", 1, bridge.encryptInitCalls.get())
        }

        // encryptInit: profundidade 9 (para no teto 8) e ciclo sem auth recuperam sem StackOverflowError.
        val cyclePlainEncA = ProviderException("enc-cycle-plain-a")
        val cyclePlainEncB = RuntimeException("enc-cycle-plain-b", cyclePlainEncA)
        cyclePlainEncA.initCause(cyclePlainEncB)
        val recoveringEncErrors = listOf(
            "profundidade-9" to buildDepthChain(9, UserNotAuthenticatedException("enc-d9-auth"), "enc-d9"),
            "ciclo-sem-auth" to cyclePlainEncA,
        )
        for ((label, error) in recoveringEncErrors) {
            val staleKey = newAesKey()
            val bridge = FakeKeyStoreBridge(initialKey = staleKey).apply {
                onEncryptInit = { key ->
                    if (key === staleKey) throw error
                }
            }
            val box = newSecretBox(bridge)
            val encrypted = box.encrypt("recuperado-enc-$label")
            assertNotNull("encryptInit $label devia recuperar", encrypted)
            assertEquals("recuperado-enc-$label", box.decrypt(encrypted!!))
            assertEquals("encryptInit $label devia ter 1 deleteEntry", 1, bridge.deleteCalls.get())
            assertEquals("encryptInit $label devia ter 1 generateKey", 1, bridge.generateCalls.get())
            assertEquals("encryptInit $label devia ter 2 tentativas", 2, bridge.encryptInitCalls.get())
        }
    }

    @Test(timeout = 15_000)
    fun `encryptRaw retry generateKey failure respects ephemeral fallback and logs safely`() {
        val nomeClienteTeste = "Joana Lima 11 97777-6666"

        // Caso 1: useTestEphemeralFallback = false -> retorna null e loga keyStoreUnavailableMessage sem PII.
        val staleNoFallback = newAesKey()
        val noFallbackBridge = FakeKeyStoreBridge(initialKey = staleNoFallback).apply {
            onEncryptInit = { key ->
                if (key === staleNoFallback) throw KeyPermanentlyInvalidatedException("init:$nomeClienteTeste")
            }
            onGenerateKey = { throw ProviderException("gen:$nomeClienteTeste") }
        }
        ShadowLog.clear()
        val noFallbackResult = newSecretBox(
            bridge = noFallbackBridge,
            useTestEphemeralFallback = false,
            tag = "KeyStoreRetryGenFail",
        ).encrypt("conteudo:$nomeClienteTeste")
        assertNull(noFallbackResult)
        assertEquals(1, noFallbackBridge.deleteCalls.get())
        assertEquals(1, noFallbackBridge.generateCalls.get())
        assertEquals(1, noFallbackBridge.encryptInitCalls.get())
        val noFallbackLogs = ShadowLog.getLogsForTag("KeyStoreRetryGenFail").map { it.msg.orEmpty() }
        assertTrue(
            "esperava keyStoreUnavailableMessage com nome simples do erro",
            noFallbackLogs.any { it.contains("keystore indisponivel") && it.contains("ProviderException") },
        )
        assertTrue("nao devia logar encryptFailureMessage", noFallbackLogs.none { it.contains("falha ao cifrar") })
        assertTrue("logs nao podem conter PII", noFallbackLogs.none { it.contains(nomeClienteTeste) })

        // Caso 2: falha de deleteEntry + falha de generateKey sem fallback mantem ambos os logs fora da trava.
        val staleBothFail = newAesKey()
        val bothFailBridge = FakeKeyStoreBridge(initialKey = staleBothFail).apply {
            onDeleteEntry = { throw java.security.KeyStoreException("del:$nomeClienteTeste") }
            onEncryptInit = { key ->
                if (key === staleBothFail) throw KeyPermanentlyInvalidatedException("init:$nomeClienteTeste")
            }
            onGenerateKey = { throw ProviderException("gen:$nomeClienteTeste") }
        }
        ShadowLog.clear()
        assertNull(
            newSecretBox(
                bridge = bothFailBridge,
                useTestEphemeralFallback = false,
                tag = "KeyStoreRetryBothFail",
            ).encrypt("conteudo:$nomeClienteTeste"),
        )
        assertEquals(1, bothFailBridge.deleteCalls.get())
        assertEquals(1, bothFailBridge.generateCalls.get())
        assertEquals(1, bothFailBridge.encryptInitCalls.get())
        val bothFailLogs = ShadowLog.getLogsForTag("KeyStoreRetryBothFail").map { it.msg.orEmpty() }
        assertTrue(
            bothFailLogs.any {
                it.contains("falha ao remover alias do AndroidKeyStore") && it.contains("KeyStoreException")
            },
        )
        assertTrue(bothFailLogs.any { it.contains("keystore indisponivel") && it.contains("ProviderException") })
        assertTrue(bothFailLogs.none { it.contains("falha ao cifrar") })
        assertTrue(bothFailLogs.none { it.contains(nomeClienteTeste) })

        // Caso 3: useTestEphemeralFallback = true -> aciona chave efemera e conclui encrypt() e decrypt().
        val staleFallback = newAesKey()
        val initKeys = ArrayList<Key>()
        val fallbackBridge = FakeKeyStoreBridge(initialKey = staleFallback).apply {
            onEncryptInit = { key ->
                initKeys.add(key)
                if (key === staleFallback) throw KeyPermanentlyInvalidatedException("stale")
            }
            onGenerateKey = { throw ProviderException("gen-failed") }
        }
        val fallbackBox = newSecretBox(
            bridge = fallbackBridge,
            useTestEphemeralFallback = true,
            tag = "KeyStoreRetryFallback",
        )
        ShadowLog.clear()
        val encrypted = fallbackBox.encrypt("valor-apos-fallback")
        assertNotNull(encrypted)
        assertEquals(1, fallbackBridge.deleteCalls.get())
        assertEquals(1, fallbackBridge.generateCalls.get())
        assertEquals(2, fallbackBridge.encryptInitCalls.get())
        assertEquals(2, initKeys.size)
        assertTrue(initKeys[0] === staleFallback)
        assertNotSame(staleFallback, initKeys[1])
        val fallbackLogs = ShadowLog.getLogsForTag("KeyStoreRetryFallback").map { it.msg.orEmpty() }
        assertTrue(fallbackLogs.none { it.contains("keystore indisponivel") })
        assertTrue(fallbackLogs.none { it.contains("falha ao cifrar") })

        fallbackBridge.onOpenKeyStore = { throw java.security.KeyStoreException("keystore-down") }
        assertEquals("valor-apos-fallback", fallbackBox.decrypt(encrypted!!))
        assertEquals(1, fallbackBridge.deleteCalls.get())
        assertEquals(1, fallbackBridge.generateCalls.get())
    }

    // ---------- 1b) API 31+: BackendBusyException ----------

    @Test(timeout = 15_000)
    @Config(sdk = [31])
    @RequiresApi(Build.VERSION_CODES.S)
    fun `api 31 blocks deleteEntry and generateKey for BackendBusyException in getKey and encryptInit`() {
        fun buildDepthChain(depth: Int, leaf: Throwable, label: String): Throwable {
            var current: Throwable = leaf
            repeat(depth - 2) { idx ->
                current = RuntimeException("$label-$idx", current)
            }
            return ProviderException("$label-outer", current)
        }

        // getKey: direta, embrulhada em ProviderException/InvalidKeyException, profundidade 8 e ciclo com busy.
        val cycleBusyGetA = ProviderException("get-cycle-busy-a")
        val cycleBusyGetB = BackendBusyException(50L, "busy", cycleBusyGetA)
        cycleBusyGetA.initCause(cycleBusyGetB)
        val blockingGetErrors = listOf(
            "direta" to BackendBusyException(50L, "busy"),
            "embrulhada-ProviderException" to ProviderException("get-wrap-busy", BackendBusyException(50L, "busy")),
            "embrulhada-InvalidKeyException" to InvalidKeyException("get-invalid-busy", BackendBusyException(50L, "busy")),
            "profundidade-8" to buildDepthChain(8, BackendBusyException(50L, "busy"), "get-busy-d8"),
            "ciclo-com-busy" to cycleBusyGetA,
        )
        for ((label, error) in blockingGetErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onGetKey = { throw error }
            }
            assertNull("getKey $label devia retornar null", newSecretBox(bridge).encrypt("texto-$label"))
            assertEquals("getKey $label devia ter 0 deleteEntry", 0, bridge.deleteCalls.get())
            assertEquals("getKey $label devia ter 0 generateKey", 0, bridge.generateCalls.get())
        }

        // getKey: profundidade 9 (para no teto 8) recupera sem StackOverflowError.
        val depth9GetBridge = FakeKeyStoreBridge(initialKey = newAesKey())
        val failOnce = AtomicBoolean(true)
        val depth9GetError = buildDepthChain(9, BackendBusyException(50L, "busy"), "get-busy-d9")
        depth9GetBridge.onGetKey = {
            if (failOnce.compareAndSet(true, false)) throw depth9GetError else depth9GetBridge.currentKey
        }
        val depth9GetBox = newSecretBox(depth9GetBridge)
        val depth9GetEncrypted = depth9GetBox.encrypt("recuperado-get-d9")
        assertNotNull("getKey profundidade-9 devia recuperar", depth9GetEncrypted)
        assertEquals("recuperado-get-d9", depth9GetBox.decrypt(depth9GetEncrypted!!))
        assertEquals(1, depth9GetBridge.deleteCalls.get())
        assertEquals(1, depth9GetBridge.generateCalls.get())

        // encryptInit: direta, embrulhada em ProviderException/InvalidKeyException, profundidade 8 e ciclo com busy.
        val cycleBusyEncA = ProviderException("enc-cycle-busy-a")
        val cycleBusyEncB = BackendBusyException(50L, "busy", cycleBusyEncA)
        cycleBusyEncA.initCause(cycleBusyEncB)
        val blockingEncErrors = listOf(
            "direta" to BackendBusyException(50L, "busy"),
            "embrulhada-ProviderException" to ProviderException("enc-wrap-busy", BackendBusyException(50L, "busy")),
            "embrulhada-InvalidKeyException" to InvalidKeyException("enc-invalid-busy", BackendBusyException(50L, "busy")),
            "profundidade-8" to buildDepthChain(8, BackendBusyException(50L, "busy"), "enc-busy-d8"),
            "ciclo-com-busy" to cycleBusyEncA,
        )
        for ((label, error) in blockingEncErrors) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onEncryptInit = { throw error }
            }
            assertNull("encryptInit $label devia retornar null", newSecretBox(bridge).encrypt("texto-$label"))
            assertEquals("encryptInit $label devia ter 0 deleteEntry", 0, bridge.deleteCalls.get())
            assertEquals("encryptInit $label devia ter 0 generateKey", 0, bridge.generateCalls.get())
            assertEquals("encryptInit $label devia ter 1 tentativa", 1, bridge.encryptInitCalls.get())
        }

        // encryptInit: profundidade 9 (para no teto 8) recupera sem StackOverflowError.
        val staleEncKey = newAesKey()
        val depth9EncError = buildDepthChain(9, BackendBusyException(50L, "busy"), "enc-busy-d9")
        val depth9EncBridge = FakeKeyStoreBridge(initialKey = staleEncKey).apply {
            onEncryptInit = { key ->
                if (key === staleEncKey) throw depth9EncError
            }
        }
        val depth9EncBox = newSecretBox(depth9EncBridge)
        val depth9EncEncrypted = depth9EncBox.encrypt("recuperado-enc-d9")
        assertNotNull("encryptInit profundidade-9 devia recuperar", depth9EncEncrypted)
        assertEquals("recuperado-enc-d9", depth9EncBox.decrypt(depth9EncEncrypted!!))
        assertEquals(1, depth9EncBridge.deleteCalls.get())
        assertEquals(1, depth9EncBridge.generateCalls.get())
        assertEquals(2, depth9EncBridge.encryptInitCalls.get())
    }

    // ---------- 2) API 33+: transitório, requiresUserAuthentication, profundidade e ciclo ----------

    @Test(timeout = 15_000)
    @Config(sdk = [33])
    fun `api 33 never deletes or regenerates on transient or user-auth failures and recovers on permanent failure`() {
        val transientEx = findApi33KeyStoreException({ it.isTransientFailure }, "isTransientFailure")
        val authEx = findApi33KeyStoreException({ it.requiresUserAuthentication() }, "requiresUserAuthentication")
        val permanentEx = findApi33KeyStoreException(
            { !it.isTransientFailure && !it.requiresUserAuthentication() },
            "permanent",
        )

        // getKey com transitória e auth na cadeia de causa
        for (wrapper in listOf(
            ProviderException("wrap-transient", transientEx),
            java.security.KeyStoreException("wrap-auth", authEx),
        )) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onGetKey = { throw wrapper }
            }
            assertNull(newSecretBox(bridge).encrypt("texto"))
            assertEquals(0, bridge.deleteCalls.get())
            assertEquals(0, bridge.generateCalls.get())
        }

        // encrypt com transitória e auth na cadeia de causa
        for (wrapper in listOf(
            ProviderException("enc-transient", transientEx),
            InvalidKeyException("enc-auth", authEx),
        )) {
            val bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
                onEncryptInit = { throw wrapper }
            }
            assertNull(newSecretBox(bridge).encrypt("texto"))
            assertEquals(0, bridge.deleteCalls.get())
            assertEquals(0, bridge.generateCalls.get())
        }

        // encrypt com KeyStoreException permanente (nem transitória nem auth) -> recupera
        val staleKey = newAesKey()
        val permBridge = FakeKeyStoreBridge(initialKey = staleKey).apply {
            onEncryptInit = { key ->
                if (key === staleKey) throw ProviderException("enc-permanent", permanentEx)
            }
        }
        val permBox = newSecretBox(permBridge)
        val enc = permBox.encrypt("recuperado-api33")
        assertNotNull(enc)
        assertEquals("recuperado-api33", permBox.decrypt(enc!!))
        assertEquals(1, permBridge.deleteCalls.get())
        assertEquals(1, permBridge.generateCalls.get())

        // Profundidade 8 nós (índice 7 = transitória) -> ainda bloqueia recuperação
        var chain8: Throwable = transientEx
        repeat(6) { chain8 = RuntimeException("c8-$it", chain8) }
        val outer8 = ProviderException("outer8", chain8)
        val depth8Bridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onEncryptInit = { throw outer8 }
        }
        assertNull(newSecretBox(depth8Bridge).encrypt("texto"))
        assertEquals(0, depth8Bridge.deleteCalls.get())
        assertEquals(0, depth8Bridge.generateCalls.get())

        // Profundidade 9 nós (índice 8 = transitória) -> para no teto de 8 e recupera
        var chain9: Throwable = transientEx
        repeat(7) { chain9 = RuntimeException("c9-$it", chain9) }
        val outer9 = ProviderException("outer9", chain9)
        val stale9 = newAesKey()
        val depth9Bridge = FakeKeyStoreBridge(initialKey = stale9).apply {
            onEncryptInit = { key ->
                if (key === stale9) throw outer9
            }
        }
        val depth9Enc = newSecretBox(depth9Bridge).encrypt("teto-8")
        assertNotNull(depth9Enc)
        assertEquals(1, depth9Bridge.deleteCalls.get())
        assertEquals(1, depth9Bridge.generateCalls.get())

        // Cadeia cíclica sem transitória -> termina sem StackOverflowError e recupera
        val cycleA = ProviderException("cycle-a")
        val cycleB = RuntimeException("cycle-b", cycleA)
        cycleA.initCause(cycleB)
        val cycleStale = newAesKey()
        val cycleBridge = FakeKeyStoreBridge(initialKey = cycleStale).apply {
            onEncryptInit = { key ->
                if (key === cycleStale) throw cycleA
            }
        }
        val cycleEnc = newSecretBox(cycleBridge).encrypt("apos-ciclo")
        assertNotNull("ciclo sem transitória deve terminar e recuperar", cycleEnc)
        assertEquals(1, cycleBridge.deleteCalls.get())
        assertEquals(1, cycleBridge.generateCalls.get())
    }

    @Test(timeout = 15_000)
    @Config(sdk = [33])
    fun `api 33 blocks deleteEntry and generateKey for direct UserNotAuthenticatedException`() {
        val directGetBridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onGetKey = { throw UserNotAuthenticatedException("api33-get-direct") }
        }
        assertNull(newSecretBox(directGetBridge).encrypt("texto-get"))
        assertEquals(0, directGetBridge.deleteCalls.get())
        assertEquals(0, directGetBridge.generateCalls.get())

        val directEncBridge = FakeKeyStoreBridge(initialKey = newAesKey()).apply {
            onEncryptInit = { throw UserNotAuthenticatedException("api33-enc-direct") }
        }
        assertNull(newSecretBox(directEncBridge).encrypt("texto-enc"))
        assertEquals(0, directEncBridge.deleteCalls.get())
        assertEquals(0, directEncBridge.generateCalls.get())
        assertEquals(1, directEncBridge.encryptInitCalls.get())
    }

    // ---------- 3) Concorrência sob keyLock ----------

    @Test(timeout = 20_000)
    fun `concurrent encrypt across 6 threads performs exactly one deleteEntry and one generateKey`() {
        val staleKey = newAesKey()
        val bridge = FakeKeyStoreBridge(initialKey = staleKey)
        bridge.onEncryptInit = { key ->
            if (key === staleKey) throw KeyPermanentlyInvalidatedException("stale")
        }
        bridge.onGenerateKey = {
            Thread.sleep(30L)
            newAesKey()
        }
        val box = newSecretBox(bridge)
        val threads = 6
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { idx ->
                pool.submit<String?> {
                    barrier.await(5L, TimeUnit.SECONDS)
                    box.encrypt("cliente-$idx")
                }
            }
            val ciphertexts = futures.map { it.get(10L, TimeUnit.SECONDS) }
            ciphertexts.forEachIndexed { idx, value ->
                assertNotNull("thread $idx devia cifrar", value)
                assertEquals("cliente-$idx", box.decrypt(value!!))
            }
            assertEquals(1, bridge.deleteCalls.get())
            assertEquals(1, bridge.generateCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 20_000)
    fun `concurrent decrypt waits on keyLock and never observes half-recovered keystore state`() {
        val oldKey = newAesKey()
        val bridge = FakeKeyStoreBridge(initialKey = oldKey)
        val oldEncrypted = checkNotNull(newSecretBox(bridge).encrypt("dados-antigos"))
        val enteredRecovery = CountDownLatch(1)
        val recovering = AtomicBoolean(false)
        val observedHalfState = AtomicBoolean(false)

        bridge.onEncryptInit = { key ->
            if (key === oldKey) throw KeyPermanentlyInvalidatedException("stale")
        }
        bridge.onDeleteEntry = {
            recovering.set(true)
            enteredRecovery.countDown()
        }
        bridge.onGenerateKey = {
            Thread.sleep(50L)
            val created = newAesKey()
            recovering.set(false)
            created
        }
        bridge.onOpenKeyStore = {
            if (recovering.get()) observedHalfState.set(true)
        }

        val box = newSecretBox(bridge)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer = pool.submit<String?> { box.encrypt("dados-novos") }
            val reader = pool.submit<Boolean> {
                assertTrue(enteredRecovery.await(5L, TimeUnit.SECONDS))
                try {
                    box.decrypt(oldEncrypted)
                    false
                } catch (_: Exception) {
                    true
                }
            }
            val newCipher = writer.get(10L, TimeUnit.SECONDS)
            assertNotNull(newCipher)
            assertTrue(reader.get(10L, TimeUnit.SECONDS))
            assertFalse("decrypt nunca deve ver estado intermediário de recuperação", observedHalfState.get())
            assertEquals(1, bridge.deleteCalls.get())
            assertEquals(1, bridge.generateCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(timeout = 15_000)
    fun `hasMaintenancePauseMarker reflects maintenance pause lifecycle without lock`() {
        val settings = MessagingSettings(context).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        assertFalse(settings.hasMaintenancePauseMarker)
        val undo = settings.pauseForMaintenance()
        assertTrue(settings.hasMaintenancePauseMarker)
        undo()
        assertFalse(settings.hasMaintenancePauseMarker)
        val undo2 = settings.pauseForMaintenance()
        assertTrue(settings.hasMaintenancePauseMarker)
        settings.paused = false
        assertFalse(settings.hasMaintenancePauseMarker)
        undo2()
        assertFalse(settings.hasMaintenancePauseMarker)
    }

    // ---------- 4) OperationalEventDispatcher: UNDISPATCHED + snapshotClearEpoch + stopAndJoin ----------

    @Test(timeout = 20_000)
    fun `undispatched persistJob flushes snapshot even when close and scope cancel happen immediately`() = runBlocking {
        repeat(20) { round ->
            val store = FakeDispatcherCacheStore()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { 1_700_000_000_000L },
                cacheStore = store,
                processAttempt = { null },
            )
            val chatId = "wa:" + round.toString(16).padStart(64, '0')
            assertTrue(dispatcher.enqueue(operationalBatch(chatId, "ev-undisp-$round", at = 1_699_999_999_000L), "k-$round"))
            dispatcher.close()
            scope.cancel()
            withTimeout(5_000L) {
                checkNotNull(dispatcher.currentPersistJobForTest()).join()
            }
            assertEquals("rodada $round devia gravar exatamente 1 vez", 1, store.writes.size)
            assertTrue(store.writes.single().accepted)
            assertTrue(store.writes.single().snapshot.firstSeenAt.containsKey("ev-undisp-$round"))
        }
    }

    @Test(timeout = 20_000)
    fun `snapshotClearEpoch prevents PII resurrection after clear in both normal and full-queue enqueue paths`() = runBlocking {
        val baseTime = 1_700_000_000_000L
        // Ramo A: fila normal
        run {
            val store = FakeDispatcherCacheStore().apply {
                blockNextWrite.set(true)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseTime },
                cacheStore = store,
                processAttempt = { null },
            )
            try {
                assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "1".repeat(64), "ev-1", "oi", own = true, at = baseTime - 500L), "k-1"))
                assertTrue(store.writeStarted.await(5L, TimeUnit.SECONDS))
                // Segundo enqueue no epoch 0 enquanto write #1 está bloqueado.
                assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "2".repeat(64), "ev-pii", "segredo", own = true, at = baseTime - 400L), "k-2"))
                // clear() avança epoch para 1 antes do flush #2 rodar.
                store.clear()
                store.writeRelease.countDown()
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
            assertTrue("esperava ao menos 2 tentativas de escrita no ramo A", store.writes.size >= 2)
            assertTrue(
                "nenhuma escrita com epoch 0 após clear pode ser aceita",
                store.writes.all { it.capturedEpoch == 0L && !it.accepted },
            )
            assertTrue(store.writes.last().snapshot.ownConversations.any { it.events.any { ev -> ev.eventKey == "ev-pii" } })
        }

        // Ramo B: fila cheia (capacity = 1, primeiro ponto de incremento de snapshotGeneration)
        run {
            val store = FakeDispatcherCacheStore()
            val consumerStarted = CompletableDeferred<Unit>()
            val releaseConsumer = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseTime },
                capacity = 1,
                cacheStore = store,
                processAttempt = {
                    consumerStarted.complete(Unit)
                    releaseConsumer.await()
                    null
                },
            )
            try {
                // chat-0 entra em inFlight e segura o consumer; aguardamos sua escrita no epoch 0 terminar.
                assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "0".repeat(64), "ev-cap-0", "base", own = true, at = baseTime - 600L), "k-c0"))
                withTimeout(5_000L) { consumerStarted.await() }
                val deadline = System.currentTimeMillis() + 5_000L
                while (store.writes.isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L)
                }
                assertEquals(1, store.writes.size)
                assertTrue(store.writes[0].accepted)

                // Agora bloqueia a próxima escrita (chat-1 ocupa a única vaga de waiting).
                store.blockNextWrite.set(true)
                assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "a".repeat(64), "ev-cap-1", "oi", own = true, at = baseTime - 500L), "k-c1"))
                assertTrue(store.writeStarted.await(5L, TimeUnit.SECONDS))

                // chat-2 é recusado por fila cheia (receiptAdded = true -> 1º ponto de snapshotGeneration += 1L).
                assertFalse(dispatcher.enqueue(operationalBatch("wa:" + "b".repeat(64), "ev-cap-2", "segredo-cheia", own = false, at = baseTime - 400L), "k-c2"))
                store.clear()
                store.writeRelease.countDown()
            } finally {
                releaseConsumer.complete(Unit)
                dispatcher.stopAndJoin()
                scope.cancel()
            }
            assertTrue("esperava ao menos 3 tentativas de escrita no ramo B", store.writes.size >= 3)
            assertEquals(0L, store.writes[0].capturedEpoch)
            assertTrue(store.writes[0].accepted)
            assertTrue(
                "nenhuma escrita pós-clear do ramo fila cheia pode usar epoch 1 ou ser aceita",
                store.writes.drop(1).all { it.capturedEpoch == 0L && !it.accepted },
            )
            assertTrue(store.writes.last().snapshot.firstSeenAt.containsKey("ev-cap-2"))
        }

        // Novo enqueue após clear() usa epoch 1 e volta a persistir normalmente.
        run {
            val store = FakeDispatcherCacheStore()
            store.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseTime },
                cacheStore = store,
                processAttempt = { null },
            )
            try {
                assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "e".repeat(64), "ev-after-clear", "ok", own = true, at = baseTime - 300L), "k-ac"))
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
            assertEquals(1, store.writes.size)
            assertEquals(1L, store.writes[0].capturedEpoch)
            assertTrue(store.writes[0].accepted)
        }
    }

    @Test(timeout = 20_000)
    fun `stopAndJoin does not perform duplicate write when snapshot is already flushed or flushed on close`() = runBlocking {
        val baseTime = 1_700_000_000_000L
        // Caso 1: já gravado antes de stopAndJoin
        run {
            val store = FakeDispatcherCacheStore()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseTime },
                cacheStore = store,
                processAttempt = { null },
            )
            assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "c".repeat(64), "ev-dup-1", at = baseTime - 500L), "k-d1"))
            val deadline = System.currentTimeMillis() + 5_000L
            while (store.writes.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, store.writes.size)
            dispatcher.stopAndJoin()
            scope.cancel()
            assertEquals(1, store.writes.size)
        }

        // Caso 2: enqueue + stopAndJoin imediato
        run {
            val store = FakeDispatcherCacheStore()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { baseTime },
                cacheStore = store,
                processAttempt = { null },
            )
            assertTrue(dispatcher.enqueue(operationalBatch("wa:" + "d".repeat(64), "ev-dup-2", at = baseTime - 500L), "k-d2"))
            dispatcher.stopAndJoin()
            scope.cancel()
            assertEquals(1, store.writes.size)
        }
    }

    // ---------- 5) WhatsAppNotificationService.onDestroy() não bloqueante ----------

    @Test(timeout = 20_000)
    fun `onDestroy does not block main thread and final snapshot flush finishes on Dispatchers IO`() = runBlocking {
        MessagingSettings(context).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val store = FakeDispatcherCacheStore().apply {
            blockNextWrite.set(true)
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java)
        val service = controller.get()
        service.cacheStoreProvider = { store }
        service.profileSerialProvider = { 7L }
        service.activeNotificationsProvider = { emptyArray() }
        controller.create()

        val now = System.currentTimeMillis()
        val sbn1 = ownerSbn(at = now - 2_000L, shortcut = "chat-destroy-1", clientBody = "oi 1", ownerBody = "resp 1", id = 1)
        val sbn2 = ownerSbn(at = now - 1_000L, shortcut = "chat-destroy-2", clientBody = "oi 2", ownerBody = "resp 2", id = 2)
        val chat2Id = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn2.notification)).identityHash
        val persistJob = checkNotNull(service.currentPersistJobForTest())
        val callerThreadName = Thread.currentThread().name

        service.onNotificationPosted(sbn1)
        assertTrue("primeira escrita devia iniciar em IO", store.writeStarted.await(5L, TimeUnit.SECONDS))
        service.onNotificationPosted(sbn2)

        // onDestroy() precisa retornar imediatamente sem esperar writeRelease.
        controller.destroy()
        assertFalse("onDestroy não pode bloquear aguardando o flush em IO", persistJob.isCompleted)

        store.writeRelease.countDown()
        withTimeout(5_000L) { persistJob.join() }

        assertEquals(2, store.writes.size)
        assertTrue(store.writes.all { it.accepted })
        assertTrue(store.writes.all { it.threadName != callerThreadName })
        assertNotEquals(callerThreadName, store.writes.last().threadName)
        assertTrue(
            "flush final em IO deve incluir a segunda conversa",
            store.writes.last().snapshot.ownConversations.any { it.id == chat2Id },
        )
    }

    @Test(timeout = 20_000)
    fun `onDestroy flushes pending snapshot in NonCancellable IO even when store write is unblocked`() = runBlocking {
        MessagingSettings(context).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val store = FakeDispatcherCacheStore()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java)
        val service = controller.get()
        service.cacheStoreProvider = { store }
        service.profileSerialProvider = { 7L }
        service.activeNotificationsProvider = { emptyArray() }
        controller.create()

        val now = System.currentTimeMillis()
        val sbn = ownerSbn(at = now - 1_000L, shortcut = "chat-destroy-fast", clientBody = "oi", ownerBody = "ja vou", id = 10)
        val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification)).identityHash
        val persistJob = checkNotNull(service.currentPersistJobForTest())
        val callerThreadName = Thread.currentThread().name

        service.onNotificationPosted(sbn)
        controller.destroy()
        withTimeout(5_000L) { persistJob.join() }

        assertEquals(1, store.writes.size)
        assertTrue(store.writes.single().accepted)
        assertNotEquals(callerThreadName, store.writes.single().threadName)
        assertTrue(store.writes.single().snapshot.ownConversations.any { it.id == chatId })
    }

    companion object {
        private const val TEST_ALIAS = "salao_test_keystore_05109"
        private const val TEST_AAD = "test_aad_05109"
        private const val TEST_TAG = "KeyStoreTest05109"
    }
}
