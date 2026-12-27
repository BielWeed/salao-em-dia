package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateAutoChecker
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateRuntime
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.RejectedExecutionException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Testes do lote 0.5.96-dispatcher-lgpd (atualizados para o envelope enc2: de 0.5.97):
 * 1) FileDispatcherCacheStore cifra `dispatcher_cache.v1` em repouso (envelope AES-256-GCM com DEK cifrada via
 *    AndroidKeyStoreSecretBox), alias/AAD isolados, DEK/IV novos por escrita e sem PII em texto claro;
 * 2) Lê cache legado em texto claro (<= 0.5.95) na atualização e regrava em enc2: no próximo write();
 * 3) Falha fechado quando `encryptBytes()` falha (sem texto claro em disco, preserva enc1:/enc2:, remove legado);
 * 4) Descarta payload enc2:/enc1: adulterado/ilegível, arquivo vazio ou acima de 16 MiB sem crashar nem vazar PII;
 * 5) Poda conversas próprias considerando o overhead do envelope enc2: (`MAX_PLAINTEXT_BYTES` e pós-cifra);
 * 6) UpdateBackgroundCheck não registra `error.message` bruto em `RejectedExecutionException`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class DispatcherLgpd0596Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val cacheFile: File get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)
    private val tmpFile: File get() = File(cacheFile.path + ".tmp")
    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val blindPrefs get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val updatePrefs get() = context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
    private val baseClock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chat0 = "wa:" + "0".repeat(64)
    private val chat1 = "wa:" + "1".repeat(64)

    @Before
    fun setup() {
        ShadowLog.clear()
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        blindPrefs.edit().clear().commit()
        updatePrefs.edit().clear().commit()
        BlindWindowNotice(context).clear()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
    }

    @After
    fun teardown() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        BlindWindowNotice(context).clear()
        context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        blindPrefs.edit().clear().commit()
        updatePrefs.edit().clear().commit()
        ShadowLog.clear()
    }

    private fun sampleSnapshot(
        id: String = chat0,
        label: String = "Maria Silva (11) 98765-4321",
        eventKey: String = "ev-pix-1",
        body: String = "Corte + Barba R$ 80,00. Chave: {{pix}}",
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

    private fun extractEnvelopeParts(ciphertext: String): Triple<String, String, String> {
        assertTrue(ciphertext.startsWith(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX))
        val parts = ciphertext.removePrefix(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX).split(':')
        assertEquals("envelope enc2 deve ter exatamente 3 segmentos", 3, parts.size)
        return Triple(parts[0], parts[1], parts[2])
    }

    private fun flipFirstCiphertextByte(ciphertext: String): String {
        val (wrappedDek, iv, payload) = extractEnvelopeParts(ciphertext)
        val bytes = Base64.getDecoder().decode(payload)
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        return "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}$wrappedDek:$iv:${Base64.getEncoder().encodeToString(bytes)}"
    }

    private fun syntheticValidEnc2(): String {
        val encoder = Base64.getEncoder()
        return "${FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX}${encoder.encodeToString(ByteArray(60))}:" +
            "${encoder.encodeToString(ByteArray(12))}:${encoder.encodeToString(ByteArray(16))}"
    }

    private fun failingByteBox(): ByteSecretBox = object : ByteSecretBox {
        override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
        override fun decryptBytes(wrapped: ByteArray): ByteArray = throw IllegalStateException("indisponível")
    }

    private fun testUpdateConfiguration(): UpdateConfiguration {
        val keys = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        return UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keys.public.encoded),
        )
    }

    @Test
    fun `dispatcher cache write encrypts with enc2 prefix fresh dek and IV no plaintext PII and read restores exactly`() {
        val store = FileDispatcherCacheStore.forContext(context)
        val snapshot = sampleSnapshot()

        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        assertTrue(cacheFile.isFile)
        val storedFirst = cacheFile.readText(Charsets.UTF_8)
        assertTrue("arquivo deve começar com enc2:", storedFirst.startsWith(FileDispatcherCacheStore.ENCRYPTED_PREFIX))
        val (wrappedFirst, ivFirst, _) = extractEnvelopeParts(storedFirst)
        assertEquals(80, wrappedFirst.length)
        assertEquals(16, ivFirst.length)
        assertFalse("{{pix}} não pode aparecer em texto claro", storedFirst.contains("{{pix}}"))
        assertFalse("nome não pode aparecer em texto claro", storedFirst.contains("Maria Silva"))
        assertFalse("telefone não pode aparecer em texto claro", storedFirst.contains("98765-4321"))
        assertFalse("preço não pode aparecer em texto claro", storedFirst.contains("R$ 80,00"))
        assertFalse("chatId não pode aparecer em texto claro", storedFirst.contains(chat0))
        assertFalse("eventKey não pode aparecer em texto claro", storedFirst.contains("ev-pix-1"))
        assertEquals(snapshot, store.read())

        // Mesmo snapshot regravado precisa gerar DEK cifrada e IV aleatórios novos.
        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        val storedSecond = cacheFile.readText(Charsets.UTF_8)
        assertTrue(storedSecond.startsWith(FileDispatcherCacheStore.ENCRYPTED_PREFIX))
        val (wrappedSecond, ivSecond, _) = extractEnvelopeParts(storedSecond)
        assertNotEquals("nova escrita deve gerar ciphertext diferente", storedFirst, storedSecond)
        assertNotEquals("nova escrita deve gerar wrappedDek diferente", wrappedFirst, wrappedSecond)
        assertNotEquals("nova escrita deve gerar IV diferente", ivFirst, ivSecond)
        assertEquals(snapshot, store.read())
    }

    @Test
    fun `dispatcher cache secret box is cryptographically isolated from messaging settings and blind window`() {
        val secretName = "Helena Isolamento"
        // Garante chave efêmera v1 presente no sandbox para exercitar falha real de tag GCM (AEADBadTagException).
        checkNotNull(FileDispatcherCacheStore.LEGACY_V1_SECRET_BOX.encrypt("""{"v":1}"""))
        val settings = MessagingSettings(context, now = { baseClock })
        assertTrue(settings.recordDismissedConfirmationWarning("Aviso para $secretName", baseClock))
        val settingsCipher = requireNotNull(safetyPrefs.getString("op_dismissed_confirmations", null))

        val notice = BlindWindowNotice(context, now = { baseClock })
        assertTrue(notice.record(baseClock, chat0, secretName))
        val blindCipher = requireNotNull(blindPrefs.getString("entries", null))

        val store = FileDispatcherCacheStore.forContext(context)
        cacheFile.parentFile?.mkdirs()

        // Ciphertext do MessagingSettings no dispatcher_cache.v1 precisa falhar na tag GCM.
        ShadowLog.clear()
        cacheFile.writeText(settingsCipher, Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
        val logsFromSettings = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logsFromSettings.size)
        assertEquals(Log.WARN, logsFromSettings.single().type)
        assertTrue(logsFromSettings.single().msg.orEmpty().contains("AEADBadTagException"))
        assertFalse(logsFromSettings.single().msg.orEmpty().contains(secretName))

        // Ciphertext do BlindWindowNotice no dispatcher_cache.v1 precisa falhar na tag GCM.
        ShadowLog.clear()
        cacheFile.writeText(blindCipher, Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
        val logsFromBlind = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logsFromBlind.size)
        assertEquals(Log.WARN, logsFromBlind.single().type)
        assertTrue(logsFromBlind.single().msg.orEmpty().contains("AEADBadTagException"))
        assertFalse(logsFromBlind.single().msg.orEmpty().contains(secretName))
    }

    @Test
    fun `dispatcher cache reads legacy plaintext JSON without losing echoes and re-encrypts on next write`() {
        val legacySnapshot = sampleSnapshot(
            id = chat0,
            label = "Ana Legada (11) 91111-2222",
            eventKey = "ev-legado-1",
            body = "Escova R$ 70. Pague em {{pix}}",
        )
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(legacyPlaintextJson(legacySnapshot), Charsets.UTF_8)

        val store = FileDispatcherCacheStore.forContext(context)
        assertEquals(legacySnapshot, store.read())
        assertTrue(ShadowLog.getLogsForTag("DispatcherCacheStore").isEmpty())

        val updatedSnapshot = DispatcherCacheSnapshot(
            firstSeenAt = legacySnapshot.firstSeenAt + ("ev-novo-2" to (baseClock + 1_000L)),
            ownConversations = legacySnapshot.ownConversations + sampleSnapshot(
                id = chat1,
                label = "Bia Nova (11) 93333-4444",
                eventKey = "ev-novo-2",
                body = "Manicure R$ 45. {{pix}}",
                timestamp = baseClock,
            ).ownConversations,
        )
        assertTrue(store.write(updatedSnapshot, store.currentClearEpoch()))
        val migratedRaw = cacheFile.readText(Charsets.UTF_8)
        assertTrue(migratedRaw.startsWith(FileDispatcherCacheStore.ENCRYPTED_PREFIX))
        assertFalse(migratedRaw.contains("{{pix}}"))
        assertFalse(migratedRaw.contains("Ana Legada"))
        assertFalse(migratedRaw.contains("91111-2222"))
        assertFalse(migratedRaw.contains("Bia Nova"))
        assertFalse(migratedRaw.contains("93333-4444"))
        assertEquals(updatedSnapshot, store.read())
    }

    @Test
    fun `dispatcher cache encrypt returning null fails closed without writing plaintext`() {
        val snapshot = sampleSnapshot()
        val failingStore = FileDispatcherCacheStore(cacheFile, dekBox = failingByteBox())

        assertFalse(failingStore.write(snapshot, failingStore.currentClearEpoch()))
        assertFalse("não pode criar arquivo em texto claro", cacheFile.exists())
        assertFalse("não pode sobrar arquivo temporário", tmpFile.exists())
        val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("falha ao cifrar"))
        assertFalse(logs.single().msg.orEmpty().contains("{{pix}}"))
        assertFalse(logs.single().msg.orEmpty().contains("Maria Silva"))
        assertFalse(logs.single().msg.orEmpty().contains("98765-4321"))
    }

    @Test
    fun `dispatcher cache encrypt returning null preserves encrypted file and deletes legacy plaintext file`() {
        val defaultStore = FileDispatcherCacheStore.forContext(context)
        val snapshot = sampleSnapshot()
        val failingStore = FileDispatcherCacheStore(cacheFile, dekBox = failingByteBox())

        // Caso A: arquivo anterior já estava cifrado em enc2: -> deve permanecer intacto byte a byte.
        assertTrue(defaultStore.write(snapshot, defaultStore.currentClearEpoch()))
        val encryptedBytes = cacheFile.readBytes()
        ShadowLog.clear()
        assertFalse(failingStore.write(sampleSnapshot(body = "Novo {{pix}} segredo"), failingStore.currentClearEpoch()))
        assertTrue(cacheFile.isFile)
        assertArrayEquals(encryptedBytes, cacheFile.readBytes())
        assertEquals(snapshot, defaultStore.read())
        assertEquals(1, ShadowLog.getLogsForTag("DispatcherCacheStore").size)

        // Caso B: arquivo anterior já estava cifrado em enc1: (0.5.96) -> deve permanecer intacto byte a byte.
        val legacyV1Cipher = requireNotNull(
            FileDispatcherCacheStore.LEGACY_V1_SECRET_BOX.encrypt(legacyPlaintextJson(snapshot)),
        )
        cacheFile.writeText(legacyV1Cipher, Charsets.UTF_8)
        val legacyV1Bytes = cacheFile.readBytes()
        ShadowLog.clear()
        assertFalse(failingStore.write(sampleSnapshot(body = "Outro {{pix}} segredo"), failingStore.currentClearEpoch()))
        assertTrue(cacheFile.isFile)
        assertArrayEquals(legacyV1Bytes, cacheFile.readBytes())
        assertEquals(snapshot, defaultStore.read())
        assertEquals(1, ShadowLog.getLogsForTag("DispatcherCacheStore").size)

        // Caso C: arquivo anterior era legado em texto claro -> removido em falha de cifra (fail-closed).
        cacheFile.writeText(legacyPlaintextJson(snapshot), Charsets.UTF_8)
        ShadowLog.clear()
        assertFalse(failingStore.write(snapshot, failingStore.currentClearEpoch()))
        assertFalse("legado em texto claro deve ser removido quando encryptBytes() falha", cacheFile.exists())
        assertFalse(tmpFile.exists())
        val legacyLogs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, legacyLogs.size)
        assertEquals(Log.WARN, legacyLogs.single().type)
        assertFalse(legacyLogs.single().msg.orEmpty().contains("{{pix}}"))
        assertFalse(legacyLogs.single().msg.orEmpty().contains("Maria Silva"))
    }

    @Test
    fun `dispatcher cache encrypt returning short empty dek or throwing exception fails closed without PII leak`() {
        val snapshot = sampleSnapshot()
        val epoch = FileDispatcherCacheStore.forContext(context).currentClearEpoch()

        // 1) Retorno com DEK crua sem IV/tag (32 B < 60 B).
        val shortDekBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = plaintext.copyOf()
            override fun decryptBytes(wrapped: ByteArray): ByteArray = wrapped
        }
        assertFalse(FileDispatcherCacheStore(cacheFile, dekBox = shortDekBox).write(snapshot, epoch))
        assertFalse(cacheFile.exists())

        // 2) Retorno vazio.
        val emptyDekBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = ByteArray(0)
            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(0)
        }
        assertFalse(FileDispatcherCacheStore(cacheFile, dekBox = emptyDekBox).write(snapshot, epoch))
        assertFalse(cacheFile.exists())

        // 3) Exceção anônima com PII na mensagem.
        ShadowLog.clear()
        val throwingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? =
                throw object : RuntimeException("segredo-encrypt-Maria-98765-{{pix}}") {}
            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(0)
        }
        val throwingStore = FileDispatcherCacheStore(cacheFile, dekBox = throwingBox)
        assertFalse(throwingStore.write(snapshot, throwingStore.currentClearEpoch()))
        assertFalse(cacheFile.exists())
        assertFalse(tmpFile.exists())
        val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().endsWith(": Exception"))
        assertFalse(logs.single().msg.orEmpty().contains("Maria"))
        assertFalse(logs.single().msg.orEmpty().contains("98765"))
        assertFalse(logs.single().msg.orEmpty().contains("{{pix}}"))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-encrypt"))
    }

    @Test
    fun `dispatcher cache read discards corrupted enc2 tampered GCM wrong version and anonymous decrypt error`() {
        val store = FileDispatcherCacheStore.forContext(context)
        cacheFile.parentFile?.mkdirs()

        // 1) Payload enc2: malformado com suposta PII.
        cacheFile.writeText("enc2:adulterado-Joao-11999999999", Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 2) Ciphertext enc2: válido com byte adulterado (tag GCM inválida).
        assertTrue(store.write(sampleSnapshot(), store.currentClearEpoch()))
        val validCipher = cacheFile.readText(Charsets.UTF_8)
        cacheFile.writeText(flipFirstCiphertextByte(validCipher), Charsets.UTF_8)
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // 3) Payload enc1: legado contendo versão incompatível.
        val wrongVersionBox = object : SecretBox {
            override fun encrypt(plaintext: String): String? = "enc1:v2"
            override fun decrypt(ciphertext: String): String = """{"v":2,"firstSeen":{},"own":[]}"""
        }
        cacheFile.writeText("enc1:v2", Charsets.UTF_8)
        assertEquals(
            DispatcherCacheSnapshot.EMPTY,
            FileDispatcherCacheStore(cacheFile, legacySecretBox = wrongVersionBox).read(),
        )
        assertFalse(cacheFile.exists())

        // 4) Exceção anônima no decryptBytes() usa fallback "Exception" sem vazar mensagem.
        val anonymousDecryptBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? = null
            override fun decryptBytes(wrapped: ByteArray): ByteArray =
                throw object : RuntimeException("pii-decrypt-Carlos-11888888888") {}
        }
        cacheFile.writeText(syntheticValidEnc2(), Charsets.UTF_8)
        assertEquals(
            DispatcherCacheSnapshot.EMPTY,
            FileDispatcherCacheStore(cacheFile, dekBox = anonymousDecryptBox).read(),
        )
        assertFalse(cacheFile.exists())

        val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(3, logs.size)
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(logs.any { it.msg.orEmpty().contains("IllegalArgumentException") })
        assertTrue(logs.any { it.msg.orEmpty().contains("AEADBadTagException") })
        assertTrue(logs.any { it.msg.orEmpty().endsWith(": Exception") })
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("Joao") || msg.contains("11999999999") || msg.contains("adulterado") ||
                    msg.contains("Carlos") || msg.contains("11888888888") || msg.contains("pii-decrypt")
            },
        )
    }

    @Test
    fun `dispatcher cache read discards empty and oversized files without crashing`() {
        val store = FileDispatcherCacheStore.forContext(context)
        cacheFile.parentFile?.mkdirs()

        // Arquivo vazio (0 bytes).
        cacheFile.writeBytes(ByteArray(0))
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())

        // Arquivo acima de 16 MiB (alocado esparso via RandomAccessFile).
        RandomAccessFile(cacheFile, "rw").use { raf ->
            raf.setLength(16L * 1024L * 1024L + 1L)
        }
        assertEquals(DispatcherCacheSnapshot.EMPTY, store.read())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `dispatcher cache prunes oldest own conversation when payload exceeds maxCacheBytes`() {
        val conv0 = sampleSnapshot(id = chat0, eventKey = "ev-0", body = "Primeira {{pix}} " + "a".repeat(300)).ownConversations.single()
        val conv1 = sampleSnapshot(id = chat1, eventKey = "ev-1", body = "Segunda {{pix}} " + "b".repeat(300)).ownConversations.single()
        val snapshot = DispatcherCacheSnapshot(
            firstSeenAt = linkedMapOf("ev-0" to baseClock, "ev-1" to baseClock),
            ownConversations = listOf(conv0, conv1),
        )
        val oneConvOnly = snapshot.copy(ownConversations = listOf(conv1))
        val sizeOne = legacyPlaintextJson(oneConvOnly).toByteArray(Charsets.UTF_8).size
        val sizeTwo = legacyPlaintextJson(snapshot).toByteArray(Charsets.UTF_8).size
        val targetPlain = sizeOne + 32
        val maxCacheBytes = 256 + (((targetPlain + 16 + 2) / 3) * 4)
        val limitPlain = FileDispatcherCacheStore.computeMaxPlaintextBytes(maxCacheBytes)
        assertTrue("limite ($limitPlain) deve caber 1 conversa ($sizeOne) e rejeitar 2 ($sizeTwo)", sizeOne <= limitPlain && limitPlain < sizeTwo)

        val store = FileDispatcherCacheStore(cacheFile, maxCacheBytes = maxCacheBytes)

        assertTrue(store.write(snapshot, store.currentClearEpoch()))
        assertTrue(cacheFile.readText(Charsets.UTF_8).startsWith(FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX))
        assertEquals(oneConvOnly, store.read())
        val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("podado: 1 conversa(s)"))
        assertFalse(logs.single().msg.orEmpty().contains("{{pix}}"))
        assertFalse(logs.single().msg.orEmpty().contains(chat0))
    }

    @Test
    fun `dispatcher cache MAX_PLAINTEXT_BYTES fits enc2 envelope and Base64 within 16 MiB`() {
        val maxCacheBytes = 16 * 1024 * 1024
        val gcmTagBytes = 16
        val wrappedDekBase64Bytes = ((12 + 32 + gcmTagBytes + 2) / 3) * 4
        val ivBase64Bytes = ((12 + 2) / 3) * 4
        val cipherBase64Bytes = ((FileDispatcherCacheStore.MAX_PLAINTEXT_BYTES + gcmTagBytes + 2) / 3) * 4
        val worstCaseTotalBytes = FileDispatcherCacheStore.ENCRYPTED_V2_PREFIX.length +
            wrappedDekBase64Bytes + 1 + ivBase64Bytes + 1 + cipherBase64Bytes
        assertEquals(80, wrappedDekBase64Bytes)
        assertEquals(16, ivBase64Bytes)
        assertTrue(
            "payload cifrado ($worstCaseTotalBytes) deve caber em $maxCacheBytes bytes",
            worstCaseTotalBytes <= maxCacheBytes,
        )
    }

    @Test
    fun `dispatcher cache preserves legacy file when write is skipped due to oversized payload`() {
        val snapshot = DispatcherCacheSnapshot(
            firstSeenAt = linkedMapOf("ev-grande" to baseClock),
            ownConversations = emptyList(),
        )
        val legacyText = legacyPlaintextJson(snapshot)
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(legacyText, Charsets.UTF_8)

        val store = FileDispatcherCacheStore(cacheFile, maxCacheBytes = 256)

        assertFalse(store.write(snapshot, store.currentClearEpoch()))
        assertTrue("falha por limite não deve apagar arquivo legado", cacheFile.isFile)
        assertEquals(legacyText, cacheFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `dispatcher cache write respects stale clearEpoch without calling encryptBytes`() {
        var encryptCalls = 0
        val countingBox = object : ByteSecretBox {
            override fun encryptBytes(plaintext: ByteArray): ByteArray? {
                encryptCalls += 1
                return null
            }

            override fun decryptBytes(wrapped: ByteArray): ByteArray = ByteArray(0)
        }
        val store = FileDispatcherCacheStore(cacheFile, dekBox = countingBox)
        val staleEpoch = store.currentClearEpoch()
        store.clear()

        assertFalse(store.write(sampleSnapshot(), staleEpoch))
        assertEquals(0, encryptCalls)
        assertFalse(cacheFile.exists())
        assertFalse(tmpFile.exists())
    }

    @Test
    fun `update background check does not log raw RejectedExecutionException message`() {
        var clock = 1_800_000_000_000L
        val store = SharedPrefsUpdateCheckStore(context)
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testUpdateConfiguration() }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { BuildConfig.VERSION_CODE }

        // 1) RejectedExecutionException nomeada com PII na mensagem.
        UpdateBackgroundCheck.manifestFetcher = { _, _, _ ->
            throw RejectedExecutionException("segredo-11999999999-maria")
        }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertEquals("busy", store.readLastBackgroundDiagnostic())

        // 2) Subclasse anônima de RejectedExecutionException com PII na mensagem.
        clock += UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
        UpdateBackgroundCheck.manifestFetcher = { _, _, _ ->
            throw object : RejectedExecutionException("segredo-anonimo-joao") {}
        }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertEquals("busy", store.readLastBackgroundDiagnostic())

        val logs = ShadowLog.getLogsForTag("UpdateBackgroundCheck")
        assertEquals(2, logs.size)
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(logs[0].msg.orEmpty().contains("RejectedExecutionException - executor de rede saturado"))
        assertTrue(logs[1].msg.orEmpty().contains(": Exception - executor de rede saturado"))
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("segredo") || msg.contains("11999999999") ||
                    msg.contains("maria") || msg.contains("anonimo") || msg.contains("joao")
            },
        )
    }
}
