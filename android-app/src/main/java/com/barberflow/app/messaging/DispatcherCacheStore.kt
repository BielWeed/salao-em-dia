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
import java.util.concurrent.atomic.AtomicLong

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

/**
 * Persistência mínima e opcional do [OperationalEventDispatcher] (apenas `firstSeenAt` e memória de falas próprias).
 * Testes unitários puros passam `null` e não tocam o disco.
 */
internal interface DispatcherCacheStore {
    fun read(): DispatcherCacheSnapshot
    fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean
    fun clear()
    fun currentClearEpoch(): Long = 0L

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
 * Ordem de travas: [FILE_LOCK] é sempre folha (nunca adquire `dispatcher.lock`, `operationalLock` nem `BLIND_LOCK`).
 */
internal class FileDispatcherCacheStore internal constructor(
    private val file: File,
    private val secretBox: SecretBox = DEFAULT_SECRET_BOX,
) : DispatcherCacheStore {
    override fun currentClearEpoch(): Long = clearEpoch.get()

    override fun read(): DispatcherCacheSnapshot = synchronized(FILE_LOCK) {
        if (!file.isFile) return@synchronized DispatcherCacheSnapshot.EMPTY
        val length = file.length()
        if (length <= 0L || length > MAX_CACHE_BYTES) {
            runCatching { file.delete() }
            return@synchronized DispatcherCacheSnapshot.EMPTY
        }
        try {
            val raw = file.readText(Charsets.UTF_8)
            val jsonText = if (raw.startsWith(ENCRYPTED_PREFIX)) {
                secretBox.decrypt(raw)
            } else {
                // Legado em texto claro (<= 0.5.95): leitura transparente para migração; próximo write() regrava cifrado.
                raw
            }
            val root = JSONObject(jsonText)
            if (root.optInt("v", 0) != VERSION) {
                runCatching { file.delete() }
                return@synchronized DispatcherCacheSnapshot.EMPTY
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
            DispatcherCacheSnapshot(firstSeenAt = firstSeen, ownConversations = ownList)
        } catch (error: Exception) {
            Log.w(TAG, "cache do dispatcher ilegível; descartado: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            runCatching { file.delete() }
            DispatcherCacheSnapshot.EMPTY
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
            Log.w(TAG, "falha ao gravar cache do dispatcher: ${error.javaClass.simpleName}")
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private sealed interface EncodeResult {
        class Ready(val bytes: ByteArray) : EncodeResult
        data object EncryptFailed : EncodeResult
        data object Skipped : EncodeResult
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
            val plainBytesLength = json.toByteArray(Charsets.UTF_8).size
            if (plainBytesLength > MAX_PLAINTEXT_BYTES) {
                if (own.isEmpty()) {
                    Log.w(TAG, "cache do dispatcher acima do limite ($plainBytesLength bytes em claro); gravacao ignorada")
                    return EncodeResult.Skipped
                }
                own = own.subList(1, own.size)
                dropped += 1
                continue
            }
            val encrypted = try {
                secretBox.encrypt(json)
            } catch (error: Exception) {
                Log.w(TAG, "falha ao cifrar cache do dispatcher: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                return EncodeResult.EncryptFailed
            }
            if (encrypted == null || !encrypted.startsWith(ENCRYPTED_PREFIX) || encrypted.length <= ENCRYPTED_PREFIX.length) {
                Log.w(TAG, "cache do dispatcher não gravado: falha ao cifrar")
                return EncodeResult.EncryptFailed
            }
            val bytes = encrypted.toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_CACHE_BYTES) {
                if (dropped > 0) {
                    Log.w(TAG, "cache do dispatcher podado: $dropped conversa(s) removida(s) para caber no limite")
                }
                return EncodeResult.Ready(bytes)
            }
            if (own.isEmpty()) {
                Log.w(TAG, "cache do dispatcher acima do limite (${bytes.size} bytes); gravacao ignorada")
                return EncodeResult.Skipped
            }
            own = own.subList(1, own.size)
            dropped += 1
        }
    }

    private fun deleteIfLegacyPlaintext() {
        if (!file.isFile) return
        // Preserva o arquivo anterior quando já está cifrado; remove legado em texto claro em falha de cifra (fail-closed).
        if (hasEncryptedPrefix(file) == false) {
            runCatching { file.delete() }
        }
    }

    private fun hasEncryptedPrefix(target: File): Boolean? {
        val prefixBytes = ENCRYPTED_PREFIX.toByteArray(Charsets.UTF_8)
        return try {
            FileInputStream(target).use { stream ->
                val buffer = ByteArray(prefixBytes.size)
                var offset = 0
                while (offset < buffer.size) {
                    val read = stream.read(buffer, offset, buffer.size - offset)
                    if (read <= 0) return@use false
                    offset += read
                }
                buffer.contentEquals(prefixBytes)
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
                Log.w(TAG, "falha ao mover cache do dispatcher (fallback): ${error.javaClass.simpleName}")
                false
            }
        } catch (error: Exception) {
            Log.w(TAG, "falha ao mover cache do dispatcher: ${error.javaClass.simpleName}")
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
        internal const val ENCRYPTED_PREFIX = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX
        private const val TAG = "DispatcherCacheStore"
        private val DEFAULT_SECRET_BOX = AndroidKeyStoreSecretBox(
            keyAlias = "salao_dispatcher_cache_v1",
            aad = "dispatcher_cache_v1",
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar cache do dispatcher",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar cache do dispatcher",
            prefix = ENCRYPTED_PREFIX,
        )
        private const val TMP_SUFFIX = ".tmp"
        private const val VERSION = 1
        private const val MAX_OWN_BODY_CHARS = 4096
        private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
        // Margem para prefixo "enc1:", IV (12 B -> 16 B Base64), ":" e expansão 4/3 do Base64.
        private const val ENCRYPTED_OVERHEAD_MARGIN_BYTES = 64
        private const val GCM_TAG_BYTES = 16
        internal const val MAX_PLAINTEXT_BYTES =
            ((MAX_CACHE_BYTES - ENCRYPTED_OVERHEAD_MARGIN_BYTES) / 4) * 3 - GCM_TAG_BYTES
        private val FILE_LOCK = Any()
        private val clearEpoch = AtomicLong(0L)

        fun forContext(context: Context): FileDispatcherCacheStore {
            val app = context.applicationContext ?: context
            return FileDispatcherCacheStore(File(app.noBackupFilesDir, FILE_NAME))
        }

        fun clear(context: Context) {
            forContext(context).clear()
        }
    }
}
