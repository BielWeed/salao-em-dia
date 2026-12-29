package com.barberflow.app.messaging

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class PersistedOwnConversation(
    val id: String,
    val displayLabel: String,
    val identitySource: OperationalIdentitySource,
    val rememberedAt: Long,
    val receivedAt: Map<String, Long>,
    val events: List<OperationalEvent>,
)

internal data class DispatcherCacheSnapshot(
    val firstSeenAt: Map<String, Long> = emptyMap(),
    val ownConversations: List<PersistedOwnConversation> = emptyList(),
) {
    companion object {
        val EMPTY = DispatcherCacheSnapshot()
    }
}

internal sealed interface DispatcherCacheReadResult {
    data class Loaded(val snapshot: DispatcherCacheSnapshot) : DispatcherCacheReadResult
    data object Empty : DispatcherCacheReadResult
    data object TemporarilyUnavailable : DispatcherCacheReadResult
    data object KeyUnavailable : DispatcherCacheReadResult
}

/**
 * Persistência mínima e opcional do [OperationalEventDispatcher] (apenas `firstSeenAt` e memória de falas próprias).
 * Testes unitários puros passam `null` e não tocam o disco.
 */
internal interface DispatcherCacheStore {
    fun read(): DispatcherCacheSnapshot
    fun readResult(): DispatcherCacheReadResult = DispatcherCacheReadResult.Loaded(read())
    fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean
    fun clear()
    fun currentClearEpoch(): Long = 0L

    /**
     * Chave lógica usada para coordenar o flush de encerramento da instância anterior antes de outra instância ler
     * ou gravar o mesmo destino.
     */
    fun handoffKey(): Any = this

    companion object {
        const val MAX_PERSISTED_RECEIPTS = 512
        const val MAX_PERSISTED_CONVERSATIONS = 256
        const val MAX_PERSISTED_OWN_EVENTS = 25
    }
}

/**
 * Guarda `dispatcher_cache.v1` em `noBackupFilesDir`, fora de backup na nuvem e sem usar `SharedPreferences.apply()`
 * na thread principal. Escrita atômica via arquivo temporário + `fd.sync()` + `renameTo` (com fallback `Files.move`
 * para sobrescrever em JVM/Windows durante testes Robolectric).
 *
 * Ordem de travas: `OperationalEventDispatcher.lock` -> [FILE_LOCK] -> `AndroidKeyStoreSecretBox.keyLock`.
 * [FILE_LOCK] é folha em relação ao despachante (nunca adquire `dispatcher.lock`, `operationalLock`, `BLIND_LOCK`
 * nem `handoffLock`); apenas `keyLock` pode ser adquirido abaixo dele.
 */
internal class FileDispatcherCacheStore internal constructor(
    private val file: File,
    private val dekBox: ByteSecretBox = DEFAULT_DEK_SECRET_BOX,
    private val legacySecretBox: SecretBox = LEGACY_V1_SECRET_BOX,
    private val maxCacheBytes: Int = MAX_CACHE_BYTES,
) : DispatcherCacheStore {
    private val maxPlaintextBytes: Int = computeMaxPlaintextBytes(maxCacheBytes)
    private val logicalKey: String = runCatching {
        file.toPath().toAbsolutePath().normalize().toString()
    }.getOrElse { file.absolutePath }

    override fun currentClearEpoch(): Long = clearEpoch.get()

    override fun handoffKey(): Any = logicalKey

    override fun read(): DispatcherCacheSnapshot = when (val result = readResult()) {
        is DispatcherCacheReadResult.Loaded -> result.snapshot
        DispatcherCacheReadResult.Empty,
        DispatcherCacheReadResult.TemporarilyUnavailable,
        DispatcherCacheReadResult.KeyUnavailable,
        -> DispatcherCacheSnapshot.EMPTY
    }

    override fun readResult(): DispatcherCacheReadResult = synchronized(FILE_LOCK) {
        if (!file.isFile) return@synchronized DispatcherCacheReadResult.Empty
        val length = file.length()
        if (length <= 0L || length > maxCacheBytes) {
            runCatching { file.delete() }
            return@synchronized DispatcherCacheReadResult.Empty
        }
        try {
            val raw = file.readText(Charsets.UTF_8)
            val jsonText = when {
                raw.startsWith(ENCRYPTED_V2_PREFIX) -> decryptEnvelopeV2(raw)
                raw.startsWith(ENCRYPTED_V1_PREFIX) -> try {
                    legacySecretBox.decrypt(raw)
                } catch (error: Exception) {
                    wrapIfPreservableReadFailure(error)
                }
                else -> {
                    // Legado em texto claro (<= 0.5.95): leitura transparente para migração; próximo write() regrava em enc2:.
                    raw
                }
            }
            val root = JSONObject(jsonText)
            if (root.optInt("v", 0) != VERSION) {
                runCatching { file.delete() }
                return@synchronized DispatcherCacheReadResult.Empty
            }
            val firstSeen = LinkedHashMap<String, Long>()
            root.optJSONObject("firstSeen")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext() && firstSeen.size < DispatcherCacheStore.MAX_PERSISTED_RECEIPTS) {
                    val key = keys.next()
                    if (key.isBlank()) continue
                    val value = obj.optLong(key, 0L)
                    if (value > 0L) firstSeen[key] = value
                }
            }
            val ownList = ArrayList<PersistedOwnConversation>()
            root.optJSONArray("own")?.let { array ->
                for (i in 0 until array.length()) {
                    if (ownList.size >= DispatcherCacheStore.MAX_PERSISTED_CONVERSATIONS) break
                    val item = array.optJSONObject(i) ?: continue
                    parseOwnConversation(item)?.let { ownList.add(it) }
                }
            }
            DispatcherCacheReadResult.Loaded(
                DispatcherCacheSnapshot(firstSeenAt = firstSeen, ownConversations = ownList),
            )
        } catch (error: KeyStoreTemporarilyUnavailableException) {
            val cause = error.cause ?: error
            val causeName = cause.javaClass.simpleName.ifBlank { "Exception" }
            Log.w(TAG, "cache do dispatcher temporariamente indisponível; preservado: $causeName")
            if (error.keyUnavailable) {
                DispatcherCacheReadResult.KeyUnavailable
            } else {
                DispatcherCacheReadResult.TemporarilyUnavailable
            }
        } catch (error: Exception) {
            Log.w(TAG, "cache do dispatcher ilegível; descartado: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            runCatching { file.delete() }
            DispatcherCacheReadResult.Empty
        }
    }

    override fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean = synchronized(FILE_LOCK) {
        if (clearEpoch.get() != capturedEpoch) return@synchronized false
        val bytes = when (val encoded = encodeWithinLimit(snapshot)) {
            is EncodeResult.Ready -> encoded.bytes
            EncodeResult.EncryptFailed -> {
                deleteIfLegacyPlaintext()
                return@synchronized false
            }
            EncodeResult.Skipped -> return@synchronized false
        }
        val tmp = File(file.path + TMP_SUFFIX)
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(tmp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            if (clearEpoch.get() != capturedEpoch) {
                tmp.delete()
                return@synchronized false
            }
            moveReplacing(tmp, file)
        } catch (error: Exception) {
            Log.w(TAG, "falha ao gravar cache do dispatcher: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private class KeyStoreTemporarilyUnavailableException(
        cause: Throwable,
        val keyUnavailable: Boolean,
    ) : RuntimeException(cause)

    private fun wrapIfPreservableReadFailure(error: Exception): Nothing {
        if (AndroidKeyStoreSecretBox.isTransientOrUserAuthFailure(error)) {
            throw KeyStoreTemporarilyUnavailableException(error, keyUnavailable = false)
        }
        if (error is AndroidKeyStoreSecretBox.KeyUnavailableException) {
            throw KeyStoreTemporarilyUnavailableException(error, keyUnavailable = true)
        }
        throw error
    }

    private sealed interface EncodeResult {
        class Ready(val bytes: ByteArray) : EncodeResult
        data object EncryptFailed : EncodeResult
        data object Skipped : EncodeResult
    }

    private sealed interface EnvelopeResult {
        class Success(val value: String) : EnvelopeResult
        data object Failed : EnvelopeResult
    }

    private fun encodeWithinLimit(snapshot: DispatcherCacheSnapshot): EncodeResult {
        var own = snapshot.ownConversations
        var dropped = 0
        while (true) {
            val candidate = if (dropped == 0) snapshot else snapshot.copy(ownConversations = own)
            val json = try {
                encode(candidate)
            } catch (error: Exception) {
                Log.w(TAG, "falha ao codificar cache do dispatcher: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                return EncodeResult.Skipped
            }
            val plainBytes = json.toByteArray(Charsets.UTF_8)
            val encoded = try {
                if (plainBytes.size > maxPlaintextBytes) {
                    if (own.isEmpty()) {
                        Log.w(TAG, "cache do dispatcher acima do limite (${plainBytes.size} bytes em claro); gravacao ignorada")
                        return EncodeResult.Skipped
                    }
                    own = own.subList(1, own.size)
                    dropped += 1
                    continue
                }
                encryptEnvelopeV2(plainBytes)
            } finally {
                plainBytes.fill(0)
            }
            val encodedString = when (encoded) {
                is EnvelopeResult.Success -> encoded.value
                EnvelopeResult.Failed -> return EncodeResult.EncryptFailed
            }
            if (encodedString.length <= maxCacheBytes) {
                if (dropped > 0) {
                    Log.w(TAG, "cache do dispatcher podado: $dropped conversa(s) removida(s) para caber no limite")
                }
                return EncodeResult.Ready(encodedString.toByteArray(Charsets.US_ASCII))
            }
            if (own.isEmpty()) {
                Log.w(TAG, "cache do dispatcher acima do limite (${encodedString.length} bytes); gravacao ignorada")
                return EncodeResult.Skipped
            }
            own = own.subList(1, own.size)
            dropped += 1
        }
    }

    private fun encryptEnvelopeV2(plainBytes: ByteArray): EnvelopeResult {
        val dekBytes = ByteArray(DEK_BYTES)
        var dekKey: SecretKeySpec? = null
        return try {
            secureRandom.nextBytes(dekBytes)
            val wrappedDek = dekBox.encryptBytes(dekBytes)
            if (wrappedDek == null || wrappedDek.size < MIN_WRAPPED_DEK_BYTES) {
                Log.w(TAG, "cache do dispatcher não gravado: falha ao cifrar")
                return EnvelopeResult.Failed
            }
            val encoder = Base64.getEncoder()
            val wrappedDekB64 = encoder.encodeToString(wrappedDek)
            val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            val key = SecretKeySpec(dekBytes, "AES").also { dekKey = it }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD("$PAYLOAD_AAD_PREFIX$wrappedDekB64".toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(plainBytes)
            EnvelopeResult.Success(
                "${ENCRYPTED_V2_PREFIX}${wrappedDekB64}:${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}",
            )
        } catch (error: Exception) {
            Log.w(TAG, "falha ao cifrar cache do dispatcher: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            EnvelopeResult.Failed
        } finally {
            dekBytes.fill(0)
            dekKey?.let { key -> runCatching { key.destroy() } }
        }
    }

    private fun decryptEnvelopeV2(ciphertext: String): String {
        require(ciphertext.startsWith(ENCRYPTED_V2_PREFIX)) { "Prefixo inválido." }
        val body = ciphertext.removePrefix(ENCRYPTED_V2_PREFIX)
        val firstSep = body.indexOf(':')
        require(firstSep > 0 && firstSep < body.lastIndex) { "Formato inválido." }
        val secondSep = body.indexOf(':', firstSep + 1)
        require(secondSep > firstSep + 1 && secondSep < body.lastIndex && body.indexOf(':', secondSep + 1) == -1) {
            "Formato inválido."
        }
        val wrappedDekB64 = body.substring(0, firstSep)
        val ivB64 = body.substring(firstSep + 1, secondSep)
        val cipherB64 = body.substring(secondSep + 1)
        val decoder = Base64.getDecoder()
        val wrappedDek = decoder.decode(wrappedDekB64)
        require(wrappedDek.size >= MIN_WRAPPED_DEK_BYTES) { "DEK inválida." }
        val iv = decoder.decode(ivB64)
        require(iv.size == GCM_IV_BYTES) { "IV inválido." }
        val encrypted = decoder.decode(cipherB64)
        require(encrypted.size >= GCM_TAG_BYTES) { "Dados cifrados inválidos." }
        val dekBytes = try {
            dekBox.decryptBytes(wrappedDek)
        } catch (error: Exception) {
            wrapIfPreservableReadFailure(error)
        }
        var dekKey: SecretKeySpec? = null
        return try {
            require(dekBytes.size == DEK_BYTES) { "DEK inválida." }
            val key = SecretKeySpec(dekBytes, "AES").also { dekKey = it }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD("$PAYLOAD_AAD_PREFIX$wrappedDekB64".toByteArray(Charsets.UTF_8))
            val plainBytes = cipher.doFinal(encrypted)
            try {
                String(plainBytes, Charsets.UTF_8)
            } finally {
                plainBytes.fill(0)
            }
        } finally {
            dekBytes.fill(0)
            dekKey?.let { key -> runCatching { key.destroy() } }
        }
    }

    private fun deleteIfLegacyPlaintext() {
        if (!file.isFile) return
        // Preserva o arquivo anterior quando já está cifrado (enc1: ou enc2:); remove legado em texto claro em falha de cifra (fail-closed).
        if (hasEncryptedPrefix(file) == false) {
            runCatching { file.delete() }
        }
    }

    private fun hasEncryptedPrefix(target: File): Boolean? {
        val maxPrefixLength = ENCRYPTED_PREFIXES.maxOf { it.size }
        return try {
            FileInputStream(target).use { stream ->
                val buffer = ByteArray(maxPrefixLength)
                var offset = 0
                while (offset < buffer.size) {
                    val read = stream.read(buffer, offset, buffer.size - offset)
                    if (read <= 0) return@use false
                    offset += read
                }
                ENCRYPTED_PREFIXES.any { prefix ->
                    prefix.size <= offset && prefix.indices.all { index -> buffer[index] == prefix[index] }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun clear() {
        synchronized(FILE_LOCK) {
            clearEpoch.incrementAndGet()
            runCatching { File(file.path + TMP_SUFFIX).delete() }
            runCatching { file.delete() }
        }
    }

    private fun moveReplacing(tmp: File, target: File): Boolean {
        if (tmp.renameTo(target)) return true
        return try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (error: Exception) {
                Log.w(TAG, "falha ao mover cache do dispatcher (fallback): ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                false
            }
        } catch (error: Exception) {
            Log.w(TAG, "falha ao mover cache do dispatcher: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            false
        }
    }

    private fun encode(snapshot: DispatcherCacheSnapshot): String {
        val root = JSONObject().put("v", VERSION)
        val firstSeenObj = JSONObject()
        for ((key, value) in snapshot.firstSeenAt) {
            if (key.isNotBlank() && value > 0L) {
                firstSeenObj.put(key, value)
            }
        }
        root.put("firstSeen", firstSeenObj)
        val ownArray = JSONArray()
        for (entry in snapshot.ownConversations) {
            val receivedObj = JSONObject()
            for ((key, value) in entry.receivedAt) {
                if (key.isNotBlank() && value > 0L) receivedObj.put(key, value)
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
        root.put("own", ownArray)
        return root.toString()
    }

    private fun parseOwnConversation(obj: JSONObject): PersistedOwnConversation? {
        val id = obj.optString("id", "")
        val rememberedAt = obj.optLong("rememberedAt", 0L)
        if (id.isBlank() || rememberedAt <= 0L) return null
        val rawSource = obj.optString("source", OperationalIdentitySource.SHORTCUT.name)
        val source = OperationalIdentitySource.entries.firstOrNull { it.name == rawSource }
            ?: OperationalIdentitySource.SHORTCUT
        val received = LinkedHashMap<String, Long>()
        obj.optJSONObject("receivedAt")?.let { mapObj ->
            val keys = mapObj.keys()
            while (keys.hasNext() && received.size < DispatcherCacheStore.MAX_PERSISTED_OWN_EVENTS) {
                val key = keys.next()
                val value = mapObj.optLong(key, 0L)
                if (key.isNotBlank() && value > 0L) received[key] = value
            }
        }
        val events = ArrayList<OperationalEvent>()
        obj.optJSONArray("events")?.let { array ->
            for (i in 0 until array.length()) {
                if (events.size >= DispatcherCacheStore.MAX_PERSISTED_OWN_EVENTS) break
                val eventObj = array.optJSONObject(i) ?: continue
                val key = eventObj.optString("k", "")
                val body = eventObj.optString("b", "")
                val timestamp = eventObj.optLong("t", 0L)
                val media = eventObj.optBoolean("m", false)
                val mediaFromBodyOnly = eventObj.optBoolean("mb", false)
                if (key.isBlank() || body.isBlank() || body.length > MAX_OWN_BODY_CHARS || timestamp <= 0L) continue
                if (mediaFromBodyOnly && !media) continue
                events.add(
                    OperationalEvent(
                        eventKey = key,
                        body = body,
                        timestamp = timestamp,
                        own = true,
                        media = media,
                        mediaFromBodyOnly = mediaFromBodyOnly,
                    ),
                )
            }
        }
        if (events.isEmpty()) return null
        return PersistedOwnConversation(
            id = id,
            displayLabel = obj.optString("label", ""),
            identitySource = source,
            rememberedAt = rememberedAt,
            receivedAt = received,
            events = events,
        )
    }

    companion object {
        const val FILE_NAME = "dispatcher_cache.v1"
        internal const val ENCRYPTED_V1_PREFIX = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX
        internal const val ENCRYPTED_V2_PREFIX = "enc2:"
        internal const val ENCRYPTED_PREFIX = ENCRYPTED_V2_PREFIX
        private const val TAG = "DispatcherCacheStore"
        private const val DEK_BYTES = 32
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val MIN_WRAPPED_DEK_BYTES = GCM_IV_BYTES + DEK_BYTES + GCM_TAG_BYTES
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PAYLOAD_AAD_PREFIX = "dispatcher_cache_v2_payload:"
        internal val LEGACY_V1_SECRET_BOX = AndroidKeyStoreSecretBox(
            keyAlias = "salao_dispatcher_cache_v1",
            aad = "dispatcher_cache_v1",
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar cache do dispatcher",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar cache do dispatcher",
            prefix = ENCRYPTED_V1_PREFIX,
        )
        private val DEFAULT_DEK_SECRET_BOX = AndroidKeyStoreSecretBox(
            keyAlias = "salao_dispatcher_cache_v2",
            aad = "dispatcher_cache_v2_dek",
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar chave do cache do dispatcher",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar chave do cache do dispatcher",
            prefix = ENCRYPTED_V2_PREFIX,
        )
        private val ENCRYPTED_PREFIXES = listOf(
            ENCRYPTED_V2_PREFIX.toByteArray(Charsets.US_ASCII),
            ENCRYPTED_V1_PREFIX.toByteArray(Charsets.US_ASCII),
        )
        private val secureRandom = SecureRandom()
        private const val TMP_SUFFIX = ".tmp"
        private const val VERSION = 1
        private const val MAX_OWN_BODY_CHARS = 4096
        private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
        // Overhead exato de "enc2:<80-char-b64>:<16-char-b64>:": 5 + 80 + 1 + 16 + 1 = 103 bytes.
        // Margem de 256 bytes acomoda o cabeçalho enc2: e a expansão 4/3 do Base64 com folga de 153 bytes.
        private const val ENCRYPTED_OVERHEAD_MARGIN_BYTES = 256
        internal const val MAX_PLAINTEXT_BYTES =
            ((MAX_CACHE_BYTES - ENCRYPTED_OVERHEAD_MARGIN_BYTES) / 4) * 3 - GCM_TAG_BYTES
        private val FILE_LOCK = Any()
        private val clearEpoch = AtomicLong(0L)

        internal fun computeMaxPlaintextBytes(maxCacheBytes: Int): Int =
            ((((maxCacheBytes - ENCRYPTED_OVERHEAD_MARGIN_BYTES).coerceAtLeast(0)) / 4) * 3 - GCM_TAG_BYTES)
                .coerceAtLeast(0)

        fun forContext(context: Context): FileDispatcherCacheStore {
            val app = context.applicationContext ?: context
            return FileDispatcherCacheStore(File(app.noBackupFilesDir, FILE_NAME))
        }

        fun clear(context: Context) {
            forContext(context).clear()
        }
    }
}
