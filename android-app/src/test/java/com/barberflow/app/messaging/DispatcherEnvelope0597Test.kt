package com.barberflow.app.messaging

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ui.FreshSandboxRunner
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Testes do lote 0.5.97-dispatcher-envelope:
 * 1) Envelope enc2:<wrappedDekB64>:<ivB64>:<ciphertextB64> com DEK AES-256 aleatória cifrada via AndroidKeyStore;
 * 2) Payload > 1 MiB (acima do limite Binder) mantendo apenas 32 bytes passando pelo `dekBox`;
 * 3) Retrocompatibilidade transparente com JSON legado (<= 0.5.95) e `enc1:` (0.5.96) com migração para `enc2:`;
 * 4) Adulteração de wrappedDek/iv/ciphertext, transplante de wrappedDek (mesmo sob mesma DEK), formato inválido,
 *    DEK != 32 B e versão incompatível;
 * 5) Fail-closed preservando `enc2:` e `enc1:` existentes e apagando legado em claro;
 * 6) Poda pré-DEK (`maxPlaintextBytes`) e pós-cifra (`maxCacheBytes`), mais fórmula exata de `MAX_PLAINTEXT_BYTES`;
 * 7) Zeroize de `dekBytes` em `write()` e `read()` (inclusive em exceção) e contrato direto de `ByteSecretBox`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class DispatcherEnvelope0597Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val cacheFile: File get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)
    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val blindPrefs get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val baseClock = Instant.parse("2026-10-01T14:00:00Z").toEpochMilli()
    private val chat0 = "wa:" + "a".repeat(64)
    private val chat1 = "wa:" + "b".repeat(64)

    @Before
    fun setup() {
        ShadowLog.clear()
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        blindPrefs.edit().clear().commit()
        BlindWindowNotice(context).clear()
    }

    @After
    fun teardown() {
        BlindWindowNotice(context).clear()
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        blindPrefs.edit().clear().commit()
        ShadowLog.clear()
    }

    private fun sampleSnapshot(
        id: String = chat0,
        label: String = "Cliente Teste (11) 90000-0001",
        eventKey: String = "ev-env-1",
        body: String = "Corte + Barba. Chave: {{pix}}",
        timestamp: Long = baseClock - 1_000L,
    ): DispatcherCacheSnapshot = DispatcherCacheSnapshot(
        firstSeenAt = linkedMapOf(eventKey to baseClock),
        ownConversations = listOf(
            PersistedOwnConversation(
                id = id,
                displayLabel = label,
                identitySource = OperationalIdentitySource.SHORTCUT,
                rememberedAt = baseClock,
                receivedAt = linkedMapOf(eventKey to baseClock),
                events = listOf(
                    OperationalEvent(
                        eventKey = eventKey,
                        body = body,
                        timestamp = timestamp,
                        own = true,
                    ),
                ),
            ),
        ),
    )

    private fun legacyPlaintextJson(snapshot: DispatcherCacheSnapshot): String {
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

    private fun newTestDekBox(aad: String = "dispatcher_cache_v2_dek_test"): AndroidKeyStoreSecretBox =
        AndroidKeyStoreSecretBox(
            keyAlias = "salao_dispatcher_cache_v2_test",
            aad = aad,
            tag = "DispatcherCacheStore",
            encryptFailureMessage = "não consegui cifrar chave de teste",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível no teste",
            prefix = FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX,
        )

    private fun splitEnc2(ciphertext: String): Triple<String, String, String> {
        assertTrue(ciphertext.startsWith(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX))
        val parts = ciphertext.removePrefix(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX).split(':')
        assertEquals(3, parts.size)
        return Triple(parts[0], parts[1], parts[2])
    }

    private fun flipFirstByteBase64(value: String): String {
        val bytes = Base64.getDecoder().decode(value)
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun encryptCustomJsonEnc2(dekBox: ByteSecretBox, json: String): String {
        val random = SecureRandom()
        val dek = ByteArray(32).also { random.nextBytes(it) }
        val wrappedDek = requireNotNull(dekBox.encryptBytes(dek))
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

    @Test
    fun `enc2 envelope write format has 80-char wrappedDek 16-char iv fresh values and exact round-trip`() {
        val store = FileDispatcherCacheStore.forContext(context)
        val snapshot = sampleSnapshot()

        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        val firstRaw = cacheFile.readText(Charsets.UTF_8)
        val (wrapped1, iv1, cipher1) = splitEnc2(firstRaw)
        assertEquals(80, wrapped1.length)
        assertEquals(16, iv1.length)
        assertTrue(cipher1.isNotEmpty())
        assertFalse(firstRaw.contains("Cliente Teste"))
        assertFalse(firstRaw.contains("90000-0001"))
        assertFalse(firstRaw.contains("{{pix}}"))
        assertFalse(firstRaw.contains(chat0))
        assertEquals(snapshot, store.read())

        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        val secondRaw = cacheFile.readText(Charsets.UTF_8)
        val (wrapped2, iv2, cipher2) = splitEnc2(secondRaw)
        assertNotEquals(wrapped1, wrapped2)
        assertNotEquals(iv1, iv2)
        assertNotEquals(cipher1, cipher2)
        assertEquals(snapshot, store.read())
    }

    @Test
    fun `enc2 envelope handles payload larger than 1 MiB Binder limit while wrapping only 32-byte DEK`() {
        val realBox = newTestDekBox()
        val seenEncryptSizes = ArrayList<Int>()
        val seenDecryptSizes = ArrayList<Int>()
        val countingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                seenEncryptSizes.add(plaintext.size)
                return realBox.encryptBytes(plaintext)
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray {
                seenDecryptSizes.add(wrapped.size)
                return realBox.decryptBytes(wrapped)
            }
        }
        val own = (0 until 180).map { c ->
            val id = "wa:" + c.toString(16).padStart(64, '0')
            val events = (0 until 2).map { e ->
                OperationalEvent(
                    eventKey = "ev-$c-$e",
                    body = "msg-$c-$e-" + "x".repeat(3480),
                    timestamp = baseClock - 1_000L + e,
                    own = true,
                )
            }
            PersistedOwnConversation(
                id = id,
                displayLabel = "Chat $c",
                identitySource = OperationalIdentitySource.SHORTCUT,
                rememberedAt = baseClock,
                receivedAt = events.associateTo(LinkedHashMap()) { it.eventKey to baseClock },
                events = events,
            )
        }
        val largeSnapshot = DispatcherCacheSnapshot(
            firstSeenAt = linkedMapOf("ev-large" to baseClock),
            ownConversations = own,
        )
        val store = FileDispatcherCacheStore(cacheFile, dekBox = countingBox)

        assertTrue(store.write(largeSnapshot, store.currentClearEpoch()))
        assertTrue("arquivo cifrado deve passar de 1 MiB (atual: ${cacheFile.length()})", cacheFile.length() > 1_500_000L)
        assertEquals(listOf(32), seenEncryptSizes)
        assertEquals(largeSnapshot, store.read())
        assertEquals(listOf(60), seenDecryptSizes)
    }

    @Test
    fun `enc1 valid payload from 0_5_96 reads transparently and migrates to enc2 on next write`() {
        val v1Snapshot = sampleSnapshot(id = chat0, eventKey = "ev-v1", body = "Legado v1 {{pix}}")
        val v1Cipher = requireNotNull(
            FileDispatcherCacheStore.LEGACY_V1_SECRET_BOX.encrypt(legacyPlaintextJson(v1Snapshot)),
        )
        assertTrue(v1Cipher.startsWith(FileDispatcherCacheStore.ENCRYPTED_V1_PREFIX))
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(v1Cipher, Charsets.UTF_8)

        val store = FileDispatcherCacheStore.forContext(context)
        assertEquals(v1Snapshot, store.read())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").isEmpty())

        val v2Snapshot = sampleSnapshot(id = chat1, eventKey = "ev-v2", body = "Migrado v2 {{pix}}")
        assertTrue(store.write(v2Snapshot, store.currentClearEpoch()))
        val migratedRaw = cacheFile.readText(Charsets.UTF_8)
        assertTrue(migratedRaw.startsWith(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX))
        assertFalse(migratedRaw.contains("{{pix}}"))
        assertFalse(migratedRaw.contains("Migrado v2"))
        assertEquals(v2Snapshot, store.read())
    }

    @Test
    fun `enc2 tampering rejects bit flips in wrappedDek iv and ciphertext and rejects wrappedDek swap`() {
        val realBox = newTestDekBox()
        var lastDek: ByteArray? = null
        val trackingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                lastDek = plaintext.copyOf()
                return realBox.encryptBytes(plaintext)
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = realBox.decryptBytes(wrapped)
        }
        val store = FileDispatcherCacheStore(cacheFile, dekBox = trackingBox)

        assertTrue(store.write(sampleSnapshot(id = chat0, body = "Segredo A {{pix}}"), store.currentClearEpoch()))
        val rawA = cacheFile.readText(Charsets.UTF_8)
        val dekA = requireNotNull(lastDek)
        val (wrappedA, ivA, cipherA) = splitEnc2(rawA)

        assertTrue(store.write(sampleSnapshot(id = chat1, body = "Segredo B {{pix}}"), store.currentClearEpoch()))
        val (wrappedB, _, _) = splitEnc2(cacheFile.readText(Charsets.UTF_8))

        // Cabeçalho diferente embrulhando a MESMA dekA (valida que wrappedDekB64 está na AAD do payload).
        val rewrappedSameDek = Base64.getEncoder().encodeToString(requireNotNull(realBox.encryptBytes(dekA)))
        dekA.fill(0)
        assertNotEquals(wrappedA, rewrappedSameDek)

        val tamperedCases = listOf(
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}${flipFirstByteBase64(wrappedA)}:$ivA:$cipherA",
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrappedA:${flipFirstByteBase64(ivA)}:$cipherA",
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrappedA:$ivA:${flipFirstByteBase64(cipherA)}",
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrappedB:$ivA:$cipherA",
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$rewrappedSameDek:$ivA:$cipherA",
        )
        for (tampered in tamperedCases) {
            ShadowLog.clear()
            cacheFile.writeText(tampered, Charsets.UTF_8)
            assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
            assertFalse("arquivo adulterado deve ser apagado", cacheFile.exists())
            val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
            assertEquals(1, logs.size)
            assertEquals(Log.WARN, logs.single().type)
            assertTrue(logs.single().msg.orEmpty().contains("AEADBadTagException"))
            assertFalse(logs.single().msg.orEmpty().contains("Segredo"))
            assertFalse(logs.single().msg.orEmpty().contains("{{pix}}"))
        }
    }

    @Test
    fun `enc2 rejects malformed colon layouts wrong DEK size and version mismatch`() {
        val realBox = newTestDekBox()
        val store = FileDispatcherCacheStore(cacheFile, dekBox = realBox)
        val encoder = Base64.getEncoder()
        val b64Iv = encoder.encodeToString(ByteArray(12))
        val b64Cipher = encoder.encodeToString(ByteArray(16))
        val b64ShortWrap = encoder.encodeToString(ByteArray(44))
        cacheFile.parentFile?.mkdirs()

        val malformed = listOf(
            "enc2:",
            "enc2:abc",
            "enc2:a:b",
            "enc2::b:c",
            "enc2:a::c",
            "enc2:a:b:",
            "enc2:a:b:c:d",
            "enc2:!!!:$b64Iv:$b64Cipher",
            "enc2:$b64ShortWrap:$b64Iv:$b64Cipher",
        )
        for (bad in malformed) {
            ShadowLog.clear()
            cacheFile.writeText(bad, Charsets.UTF_8)
            assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
            assertFalse(cacheFile.exists())
            val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
            assertEquals(1, logs.size)
            assertEquals(Log.WARN, logs.single().type)
            assertTrue(logs.single().msg.orEmpty().contains("IllegalArgumentException"))
        }

        // DEK decifrada com 16 bytes (diferente de 32).
        val shortDekReturnedBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(16)
        }
        val validShape = "enc2:${encoder.encodeToString(ByteArray(60))}:$b64Iv:$b64Cipher"
        ShadowLog.clear()
        cacheFile.writeText(validShape, Charsets.UTF_8)
        assertEquals(
            DispatcherCacheSnapshot.EMPTY,
            FileDispatcherCacheStore(cacheFile, dekBox = shortDekReturnedBox).read(),
        )
        assertFalse(cacheFile.exists())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("IllegalArgumentException"))

        // Envelope enc2: criptograficamente válido contendo {"v":2,...}.
        ShadowLog.clear()
        cacheFile.writeText(encryptCustomJsonEnc2(realBox, """{"v":2,"firstSeen":{},"own":[]}"""), Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `enc2 write failure preserves both enc2 and enc1 files and deletes legacy plaintext`() {
        val defaultStore = FileDispatcherCacheStore.forContext(context)
        val snapshot = sampleSnapshot()
        val failingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray = throw IllegalStateException("indisponível")
        }
        val failingStore = FileDispatcherCacheStore(cacheFile, dekBox = failingBox)

        // enc2: preservado.
        assertTrue(defaultStore.write(snapshot, defaultStore.currentClearEpoch()))
        val enc2Bytes = cacheFile.readBytes()
        assertFalse(failingStore.write(sampleSnapshot(body = "Novo {{pix}}"), failingStore.currentClearEpoch()))
        assertArrayEquals(enc2Bytes, cacheFile.readBytes())
        assertEquals(snapshot, defaultStore.read())

        // enc1: preservado (upgrade 0.5.96 -> 0.5.97 sob falha transitória de KeyStore).
        val enc1Cipher = requireNotNull(
            FileDispatcherCacheStore.LEGACY_V1_SECRET_BOX.encrypt(legacyPlaintextJson(snapshot)),
        )
        cacheFile.writeText(enc1Cipher, Charsets.UTF_8)
        val enc1Bytes = cacheFile.readBytes()
        assertFalse(failingStore.write(sampleSnapshot(body = "Outro {{pix}}"), failingStore.currentClearEpoch()))
        assertArrayEquals(enc1Bytes, cacheFile.readBytes())
        assertEquals(snapshot, defaultStore.read())

        // Legado JSON em claro removido (fail-closed).
        cacheFile.writeText(legacyPlaintextJson(snapshot), Charsets.UTF_8)
        assertFalse(failingStore.write(snapshot, failingStore.currentClearEpoch()))
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `enc2 prunes via maxPlaintextBytes before touching dekBox and prunes via maxCacheBytes post-encrypt`() {
        val conv0 = sampleSnapshot(id = chat0, eventKey = "ev-0", body = "Primeira " + "a".repeat(300)).ownConversations.single()
        val conv1 = sampleSnapshot(id = chat1, eventKey = "ev-1", body = "Segunda " + "b".repeat(300)).ownConversations.single()
        val twoConvs = DispatcherCacheSnapshot(
            firstSeenAt = linkedMapOf("ev-0" to baseClock, "ev-1" to baseClock),
            ownConversations = listOf(conv0, conv1),
        )
        val oneConv = twoConvs.copy(ownConversations = listOf(conv1))
        val sizeOne = legacyPlaintextJson(oneConv).toByteArray(Charsets.UTF_8).size
        val sizeTwo = legacyPlaintextJson(twoConvs).toByteArray(Charsets.UTF_8).size
        val targetPlain = sizeOne + 32
        val tightMaxBytes = 256 + (((targetPlain + 16 + 2) / 3) * 4)
        val limitPlain = FileDispatcherCacheStore.computeMaxPlaintextBytes(tightMaxBytes)
        assertTrue(sizeOne <= limitPlain && limitPlain < sizeTwo)

        // (a) Pré-DEK: só deve tocar dekBox depois de podar para 1 conversa.
        val realBox = newTestDekBox()
        var encryptCalls = 0
        val countingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                encryptCalls += 1
                return realBox.encryptBytes(plaintext)
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = realBox.decryptBytes(wrapped)
        }
        val preStore = FileDispatcherCacheStore(cacheFile, dekBox = countingBox, maxCacheBytes = tightMaxBytes)
        assertTrue(preStore.write(twoConvs, preStore.currentClearEpoch()))
        assertEquals(1, encryptCalls)
        assertEquals(oneConv, preStore.read())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("podado: 1 conversa(s)"))

        // (b) Pós-cifra: 1a chamada retorna wrappedDek grande que estoura maxCacheBytes; 2a retorna 60 B.
        ShadowLog.clear()
        val postLimit = 4096
        assertTrue(sizeTwo <= FileDispatcherCacheStore.computeMaxPlaintextBytes(postLimit))
        var postCalls = 0
        val postBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                postCalls += 1
                return if (postCalls == 1) ByteArray(postLimit) else realBox.encryptBytes(plaintext)
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = realBox.decryptBytes(wrapped)
        }
        val postStore = FileDispatcherCacheStore(cacheFile, dekBox = postBox, maxCacheBytes = postLimit)
        assertTrue(postStore.write(twoConvs, postStore.currentClearEpoch()))
        assertEquals(2, postCalls)
        assertEquals(oneConv, postStore.read())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty().contains("podado: 1 conversa(s)"))
    }

    @Test
    fun `enc2 zeroizes DEK byte buffer after write and read including on exceptions`() {
        val realBox = newTestDekBox()
        val snapshot = sampleSnapshot()

        // (a) write() com sucesso.
        var writeDekRef: ByteArray? = null
        var writeDekHadNonZero = false
        val writeSuccessBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                writeDekRef = plaintext
                writeDekHadNonZero = plaintext.any { it != 0.toByte() }
                return realBox.encryptBytes(plaintext)
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = realBox.decryptBytes(wrapped)
        }
        val writeStore = FileDispatcherCacheStore(cacheFile, dekBox = writeSuccessBox)
        assertTrue(writeStore.write(snapshot, writeStore.currentClearEpoch()))
        assertTrue(writeDekHadNonZero)
        assertTrue(requireNotNull(writeDekRef).all { it == 0.toByte() })

        // (b) write() com exceção anônima após receber DEK.
        ShadowLog.clear()
        var failingDekRef: ByteArray? = null
        val writeThrowBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                failingDekRef = plaintext
                throw object : RuntimeException("segredo-zeroize-pii") {}
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(0)
        }
        assertFalse(FileDispatcherCacheStore(cacheFile, dekBox = writeThrowBox).write(snapshot, writeStore.currentClearEpoch()))
        assertTrue(requireNotNull(failingDekRef).all { it == 0.toByte() })
        val writeLog = ShadowLog.getLogsForTag("DispatcherCacheStore").single().msg.orEmpty()
        assertTrue(writeLog.endsWith(": Exception"))
        assertFalse(writeLog.contains("segredo-zeroize"))

        // (c) read() com sucesso.
        val validCipher = cacheFile.readText(Charsets.UTF_8)
        var readOkDekRef: ByteArray? = null
        val readOkBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray {
                return realBox.decryptBytes(wrapped).also { readOkDekRef = it }
            }
        }
        assertEquals(snapshot, FileDispatcherCacheStore(cacheFile, dekBox = readOkBox).read())
        assertTrue(requireNotNull(readOkDekRef).all { it == 0.toByte() })

        // (d) read() com ciphertext adulterado (AEADBadTagException).
        val (wrapped, iv, payload) = splitEnc2(validCipher)
        cacheFile.writeText(
            "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrapped:$iv:${flipFirstByteBase64(payload)}",
            Charsets.UTF_8,
        )
        var readTamperedDekRef: ByteArray? = null
        val readTamperedBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray {
                return realBox.decryptBytes(wrapped).also { readTamperedDekRef = it }
            }
        }
        assertEquals(DispatcherCacheSnapshot.EMPTY, FileDispatcherCacheStore(cacheFile, dekBox = readTamperedBox).read())
        assertTrue(requireNotNull(readTamperedDekRef).all { it == 0.toByte() })

        // (e) read() com DEK de tamanho inválido (16 B).
        cacheFile.writeText(validCipher, Charsets.UTF_8)
        val shortDekRef = ByteArray(16) { 0x5A }
        val readShortDekBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray = shortDekRef
        }
        assertEquals(DispatcherCacheSnapshot.EMPTY, FileDispatcherCacheStore(cacheFile, dekBox = readShortDekBox).read())
        assertTrue(shortDekRef.all { it == 0.toByte() })
    }

    @Test
    fun `ByteSecretBox encryptBytes and decryptBytes round-trip and reject truncated or wrong-AAD input`() {
        val boxA = newTestDekBox(aad = "aad_a")
        val boxB = newTestDekBox(aad = "aad_b")
        val dek = ByteArray(32) { (it + 1).toByte() }

        val wrappedA = requireNotNull(boxA.encryptBytes(dek))
        assertEquals(60, wrappedA.size)
        assertArrayEquals(dek, boxA.decryptBytes(wrappedA))

        // Garante chave inicializada em boxB para validar falha real de AAD (AEADBadTagException).
        checkNotNull(boxB.encryptBytes(ByteArray(32)))
        assertThrows(AEADBadTagException::class.java) { boxB.decryptBytes(wrappedA) }

        val flipped = wrappedA.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertThrows(AEADBadTagException::class.java) { boxA.decryptBytes(flipped) }
        assertThrows(IllegalArgumentException::class.java) { boxA.decryptBytes(ByteArray(27)) }
    }

    @Test
    fun `enc2 MAX_PLAINTEXT_BYTES exact formula leaves positive headroom under 16 MiB`() {
        val maxCacheBytes = 16 * 1024 * 1024
        val gcmTagBytes = 16
        val overhead = FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX.length + 80 + 1 + 16 + 1
        assertEquals(103, overhead)
        val cipherBase64Bytes = ((FileDispatcherCacheStore.MAX_PLAINTEXT_BYTES + gcmTagBytes + 2) / 3) * 4
        val worstCaseTotalBytes = overhead + cipherBase64Bytes
        assertEquals(FileDispatcherCacheStore.MAX_PLAINTEXT_BYTES, FileDispatcherCacheStore.computeMaxPlaintextBytes(maxCacheBytes))
        assertEquals(12_582_704, FileDispatcherCacheStore.MAX_PLAINTEXT_BYTES)
        assertTrue(
            "pior caso enc2 ($worstCaseTotalBytes) deve caber com folga em $maxCacheBytes",
            worstCaseTotalBytes <= maxCacheBytes,
        )
    }
}
