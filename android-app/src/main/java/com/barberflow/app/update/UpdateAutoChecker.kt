package com.barberflow.app.update

import android.content.Context
import kotlinx.coroutines.CancellationException

/** Persistência simples do instante da última checagem automática e da última atualização válida. */
interface UpdateCheckTimestampStore {
    fun readLastCheckMs(): Long
    fun writeLastCheckMs(timestampMs: Long)
    fun readCachedUpdate(): VerifiedUpdate? = null
    fun writeCachedUpdate(update: VerifiedUpdate?) {}
}

class SharedPrefsUpdateCheckStore(context: Context) : UpdateCheckTimestampStore {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun readLastCheckMs(): Long = prefs.getLong(KEY_LAST_CHECK_MS, 0L)

    override fun writeLastCheckMs(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_CHECK_MS, timestampMs).apply()
    }

    override fun readCachedUpdate(): VerifiedUpdate? {
        val versionCode = prefs.getInt(KEY_CACHED_VERSION_CODE, -1)
        val versionName = prefs.getString(KEY_CACHED_VERSION_NAME, null) ?: return null
        val downloadUrl = prefs.getString(KEY_CACHED_DOWNLOAD_URL, null) ?: return null
        val sha256 = prefs.getString(KEY_CACHED_SHA256, null) ?: return null
        val expiresAt = prefs.getLong(KEY_CACHED_EXPIRES_AT, -1L)
        if (versionCode <= 0 || expiresAt <= 0L) return null
        if (!VERSION_NAME_REGEX.matches(versionName) || !SHA256_REGEX.matches(sha256)) return null
        if (runCatching { UpdateConfiguration.secureUri(downloadUrl) }.isFailure) return null
        return VerifiedUpdate(
            versionCode = versionCode,
            versionName = versionName,
            downloadUrl = downloadUrl,
            sha256 = sha256,
            expiresAt = expiresAt,
        )
    }

    override fun writeCachedUpdate(update: VerifiedUpdate?) {
        val editor = prefs.edit()
        if (update == null) {
            editor
                .remove(KEY_CACHED_VERSION_CODE)
                .remove(KEY_CACHED_VERSION_NAME)
                .remove(KEY_CACHED_DOWNLOAD_URL)
                .remove(KEY_CACHED_SHA256)
                .remove(KEY_CACHED_EXPIRES_AT)
        } else {
            editor
                .putInt(KEY_CACHED_VERSION_CODE, update.versionCode)
                .putString(KEY_CACHED_VERSION_NAME, update.versionName)
                .putString(KEY_CACHED_DOWNLOAD_URL, update.downloadUrl)
                .putString(KEY_CACHED_SHA256, update.sha256)
                .putLong(KEY_CACHED_EXPIRES_AT, update.expiresAt)
        }
        editor.apply()
    }

    companion object {
        internal const val PREFS_NAME: String = "barber_flow_update_prefs"
        internal const val KEY_LAST_CHECK_MS: String = "last_auto_check_ms"
        internal const val KEY_CACHED_VERSION_CODE: String = "cached_update_version_code"
        internal const val KEY_CACHED_VERSION_NAME: String = "cached_update_version_name"
        internal const val KEY_CACHED_DOWNLOAD_URL: String = "cached_update_download_url"
        internal const val KEY_CACHED_SHA256: String = "cached_update_sha256"
        internal const val KEY_CACHED_EXPIRES_AT: String = "cached_update_expires_at"
        private val VERSION_NAME_REGEX = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}")
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
    }
}

/**
 * Checagem automática silenciosa ao abrir o app:
 * - só roda se o canal estiver configurado (`manifestUrl` e `publicKey` válidos);
 * - roda no máximo 1 vez a cada 12 horas;
 * - nunca lança erro de rede nem inicia download/instalação sozinha.
 */
class UpdateAutoChecker(
    private val manifestUrl: String,
    private val publicKey: String,
    private val store: UpdateCheckTimestampStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val intervalMs: Long = INTERVAL_MS,
    private val fetcher: (UpdateConfiguration) -> VerifiedUpdate?,
) {
    private fun parseConfiguration(): UpdateConfiguration? {
        if (manifestUrl.isBlank() || publicKey.isBlank()) return null
        return runCatching { UpdateConfiguration(manifestUrl, publicKey) }.getOrNull()
    }

    fun isConfigured(): Boolean = parseConfiguration() != null

    fun shouldRun(nowMs: Long = now()): Boolean {
        if (!isConfigured()) return false
        val last = store.readLastCheckMs()
        if (last <= 0L) return true
        if (nowMs < last) return true
        return (nowMs - last) >= intervalMs
    }

    fun checkIfDue(): VerifiedUpdate? {
        val config = parseConfiguration() ?: return null
        val currentNow = now()
        if (!shouldRun(currentNow)) return null
        return try {
            val candidate = fetcher(config)
            store.writeLastCheckMs(currentNow)
            if (candidate != null && isUpdateExpired(candidate, currentNow)) null else candidate
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            store.writeLastCheckMs(currentNow)
            null
        }
    }

    companion object {
        const val INTERVAL_MS: Long = 12L * 60L * 60L * 1000L
    }
}
