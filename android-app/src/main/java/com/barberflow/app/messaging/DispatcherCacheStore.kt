package com.barberflow.app.messaging

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
internal class FileDispatcherCacheStore(private val file: File) : DispatcherCacheStore {
    override fun currentClearEpoch(): Long = clearEpoch.get()

    override fun read(): DispatcherCacheSnapshot = synchronized(FILE_LOCK) {
        if (!file.isFile) return@synchronized DispatcherCacheSnapshot.EMPTY
        val length = file.length()
        if (length <= 0L || length > MAX_CACHE_BYTES) {
            runCatching { file.delete() }
            return@synchronized DispatcherCacheSnapshot.EMPTY
        }
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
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
        val bytes = encodeWithinLimit(snapshot) ?: return@synchronized false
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

    private fun encodeWithinLimit(snapshot: DispatcherCacheSnapshot): ByteArray? {
        var own = snapshot.ownConversations
        var dropped = 0
        while (true) {
            val candidate = if (dropped == 0) snapshot else snapshot.copy(ownConversations = own)
            val bytes = try {
                encode(candidate).toByteArray(Charsets.UTF_8)
            } catch (error: Exception) {
                Log.w(TAG, "falha ao codificar cache do dispatcher: ${error.javaClass.simpleName}")
                return null
            }
            if (bytes.size <= MAX_CACHE_BYTES) {
                if (dropped > 0) {
                    Log.w(TAG, "cache do dispatcher podado: $dropped conversa(s) removida(s) para caber no limite")
                }
                return bytes
            }
            if (own.isEmpty()) {
                Log.w(TAG, "cache do dispatcher acima do limite (${bytes.size} bytes); gravacao ignorada")
                return null
            }
            own = own.subList(1, own.size)
            dropped += 1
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
        private const val TAG = "DispatcherCacheStore"
        private const val TMP_SUFFIX = ".tmp"
        private const val VERSION = 1
        private const val MAX_OWN_BODY_CHARS = 4096
        private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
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
