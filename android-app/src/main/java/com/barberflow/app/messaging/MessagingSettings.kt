package com.barberflow.app.messaging

import android.content.Context
import android.os.Build
import android.os.Looper
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.Log
import androidx.annotation.RequiresApi
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.isReadableDisplayName
import com.barberflow.app.contatos.stripIgnoredNameProbeCodePoints
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.InvalidKeyException
import java.security.Key
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.text.Normalizer
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.ShortBufferException
import javax.crypto.spec.GCMParameterSpec

/**
 * Cifra valores sensíveis curtos em repouso (ex.: avisos de confirmação com nome de cliente e chaves DEK).
 * Em aparelhos Android reais usa AES-256-GCM com chave não-exportável no `AndroidKeyStore`.
 */
internal interface SecretBox {
    /** Devolve o texto cifrado prefixado com `enc1:`, ou `null` quando a cifra não está disponível. */
    fun encrypt(plaintext: String): String?

    /** Decifra um texto produzido por [encrypt]; lança exceção em formato inválido, adulteração ou chave ausente. */
    fun decrypt(ciphertext: String): String
}

/**
 * Cifra blocos binários curtos em repouso (ex.: DEK de 32 bytes para envelope encryption).
 * Em aparelhos Android reais usa AES-256-GCM com chave não-exportável no `AndroidKeyStore`.
 */
internal interface ByteSecretBox {
    /** Devolve `iv (12 B) || ciphertext+tag`, ou `null` quando a cifra não está disponível. */
    fun encryptBytes(plaintext: ByteArray): ByteArray?

    /** Decifra um bloco produzido por [encryptBytes]; lança exceção em formato inválido, adulteração ou chave ausente. */
    fun decryptBytes(wrapped: ByteArray): ByteArray
}

internal interface KeyStoreHandle {
    fun getKey(alias: String): Key?
    fun containsAlias(alias: String): Boolean
    fun deleteEntry(alias: String)
}

internal interface AndroidKeyStoreBridge {
    fun openKeyStore(): KeyStoreHandle
    fun generateKey(alias: String): SecretKey
    fun createCipher(): Cipher
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31KeyStoreFailureInspector {
    fun isNodeBackendBusy(error: Throwable): Boolean = error is BackendBusyException
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33KeyStoreFailureInspector {
    fun isNodeTransientOrUserAuth(error: Throwable): Boolean =
        error is android.security.KeyStoreException &&
            (error.isTransientFailure || error.requiresUserAuthentication())
}

internal class AndroidKeyStoreSecretBox(
    private val keyAlias: String,
    aad: String,
    private val tag: String,
    private val encryptFailureMessage: String,
    private val keyStoreUnavailableMessage: String,
    private val prefix: String = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX,
    private val keyStoreBridge: AndroidKeyStoreBridge = SystemAndroidKeyStoreBridge,
    private val useTestEphemeralFallback: Boolean = isRobolectricTestRuntime,
) : SecretBox, ByteSecretBox {
    private val aadBytes = aad.toByteArray(Charsets.UTF_8)
    @Volatile private var testOnlyEphemeralKey: SecretKey? = null

    private data class ResolvedEncryptKey(
        val keyStore: KeyStoreHandle?,
        val key: SecretKey,
        val useExplicitIv: Boolean,
        val freshlyCreated: Boolean,
    )

    override fun encrypt(plaintext: String): String? {
        return try {
            val (iv, encrypted) = encryptRaw(plaintext.toByteArray(Charsets.UTF_8)) ?: return null
            val encoder = Base64.getEncoder()
            "${prefix}${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
        } catch (error: Exception) {
            Log.w(tag, "$encryptFailureMessage: ${safeErrorName(error)}")
            null
        }
    }

    override fun decrypt(ciphertext: String): String {
        require(ciphertext.startsWith(prefix)) { "Prefixo inválido." }
        val body = ciphertext.removePrefix(prefix)
        val separator = body.indexOf(':')
        require(separator > 0 && separator < body.lastIndex && body.indexOf(':', separator + 1) == -1) {
            "Formato inválido."
        }
        val decoder = Base64.getDecoder()
        val iv = decoder.decode(body.substring(0, separator))
        require(iv.size == GCM_IV_BYTES) { "IV inválido." }
        val encrypted = decoder.decode(body.substring(separator + 1))
        require(encrypted.size >= GCM_TAG_BYTES) { "Dados cifrados inválidos." }
        return String(decryptRaw(iv, encrypted), Charsets.UTF_8)
    }

    override fun encryptBytes(plaintext: ByteArray): ByteArray? {
        return try {
            val (iv, encrypted) = encryptRaw(plaintext) ?: return null
            val wrapped = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, wrapped, 0, iv.size)
            System.arraycopy(encrypted, 0, wrapped, iv.size, encrypted.size)
            wrapped
        } catch (error: Exception) {
            Log.w(tag, "$encryptFailureMessage: ${safeErrorName(error)}")
            null
        }
    }

    override fun decryptBytes(wrapped: ByteArray): ByteArray {
        require(wrapped.size >= GCM_IV_BYTES + GCM_TAG_BYTES) { "Envelope inválido." }
        val iv = wrapped.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = wrapped.copyOfRange(GCM_IV_BYTES, wrapped.size)
        return decryptRaw(iv, encrypted)
    }

    private fun encryptRaw(plaintext: ByteArray): Pair<ByteArray, ByteArray>? {
        var unavailableError: Throwable? = null
        val deleteErrors = ArrayList<Throwable>(2)
        val result = try {
            synchronized(keyLock) {
                val resolved = resolveKeyForEncryptLocked(
                    deleteErrors = deleteErrors,
                    onUnavailable = { unavailableError = it },
                ) ?: return@synchronized null
                try {
                    performEncrypt(resolved.key, resolved.useExplicitIv, plaintext)
                } catch (error: Exception) {
                    if (resolved.useExplicitIv ||
                        resolved.freshlyCreated ||
                        resolved.keyStore == null ||
                        !isRecoverableEncryptKeyFailure(error)
                    ) {
                        throw error
                    }
                    deleteAliasQuietly(resolved.keyStore, deleteErrors)
                    val regenerated = try {
                        ResolvedEncryptKey(
                            keyStore = resolved.keyStore,
                            key = keyStoreBridge.generateKey(keyAlias),
                            useExplicitIv = false,
                            freshlyCreated = true,
                        )
                    } catch (generateError: Exception) {
                        fallbackOrUnavailable(generateError) { unavailableError = it } ?: return@synchronized null
                    }
                    performEncrypt(regenerated.key, regenerated.useExplicitIv, plaintext)
                }
            }
        } finally {
            deleteErrors.forEach { error ->
                Log.w(tag, "falha ao remover alias do AndroidKeyStore: ${safeErrorName(error)}")
            }
        }
        unavailableError?.let { error ->
            Log.w(tag, "$keyStoreUnavailableMessage: ${safeErrorName(error)}")
        }
        return result
    }

    private fun performEncrypt(
        key: SecretKey,
        useExplicitIv: Boolean,
        plaintext: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val cipher = keyStoreBridge.createCipher()
        if (useExplicitIv) {
            val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, key)
        }
        cipher.updateAAD(aadBytes)
        val iv = cipher.iv
        check(iv != null && iv.size == GCM_IV_BYTES)
        val encrypted = cipher.doFinal(plaintext)
        return iv to encrypted
    }

    private fun decryptRaw(iv: ByteArray, encrypted: ByteArray): ByteArray {
        require(iv.size == GCM_IV_BYTES) { "IV inválido." }
        require(encrypted.size >= GCM_TAG_BYTES) { "Dados cifrados inválidos." }
        return synchronized(keyLock) {
            val key = resolveKeyForDecryptLocked() ?: throw KeyUnavailableException("Chave indisponível.")
            val cipher = keyStoreBridge.createCipher()
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aadBytes)
            cipher.doFinal(encrypted)
        }
    }

    private fun resolveKeyForEncryptLocked(
        deleteErrors: MutableList<Throwable>,
        onUnavailable: (Throwable) -> Unit,
    ): ResolvedEncryptKey? {
        val keyStore = try {
            keyStoreBridge.openKeyStore()
        } catch (error: Exception) {
            return fallbackOrUnavailable(error, onUnavailable)
        }
        val needsDeleteBeforeCreate = try {
            val existing = keyStore.getKey(keyAlias)
            when {
                existing is SecretKey -> return ResolvedEncryptKey(
                    keyStore = keyStore,
                    key = existing,
                    useExplicitIv = false,
                    freshlyCreated = false,
                )
                existing == null -> keyStore.containsAlias(keyAlias)
                else -> true
            }
        } catch (error: Exception) {
            if (!isRecoverableGetKeyFailure(error)) {
                return fallbackOrUnavailable(error, onUnavailable)
            }
            true
        }
        if (needsDeleteBeforeCreate) {
            deleteAliasQuietly(keyStore, deleteErrors)
        }
        val created = try {
            keyStoreBridge.generateKey(keyAlias)
        } catch (error: Exception) {
            return fallbackOrUnavailable(error, onUnavailable)
        }
        return ResolvedEncryptKey(
            keyStore = keyStore,
            key = created,
            useExplicitIv = false,
            freshlyCreated = true,
        )
    }

    private fun fallbackOrUnavailable(
        error: Throwable,
        onUnavailable: (Throwable) -> Unit,
    ): ResolvedEncryptKey? {
        if (useTestEphemeralFallback) {
            return ResolvedEncryptKey(
                keyStore = null,
                key = getOrCreateTestOnlyKey(),
                useExplicitIv = true,
                freshlyCreated = true,
            )
        }
        onUnavailable(error)
        return null
    }

    private fun resolveKeyForDecryptLocked(): SecretKey? = try {
        val keyStore = keyStoreBridge.openKeyStore()
        keyStore.getKey(keyAlias) as? SecretKey
    } catch (error: Exception) {
        if (useTestEphemeralFallback) {
            testOnlyEphemeralKey
        } else {
            throw error
        }
    }

    private fun deleteAliasQuietly(
        keyStore: KeyStoreHandle,
        deleteErrors: MutableList<Throwable>,
    ) {
        try {
            keyStore.deleteEntry(keyAlias)
        } catch (error: Exception) {
            deleteErrors.add(error)
        }
    }

    private fun isRecoverableGetKeyFailure(error: Throwable): Boolean {
        if (isTransientOrUserAuthFailure(error)) return false
        return error is UnrecoverableKeyException ||
            error is UnrecoverableEntryException ||
            error is java.security.KeyStoreException ||
            error is InvalidKeyException ||
            error is ProviderException
    }

    private fun isRecoverableEncryptKeyFailure(error: Throwable): Boolean {
        if (error is AEADBadTagException ||
            error is IllegalStateException ||
            error is IllegalArgumentException ||
            error is BadPaddingException ||
            error is IllegalBlockSizeException ||
            error is ShortBufferException
        ) {
            return false
        }
        if (isTransientOrUserAuthFailure(error)) return false
        return error is KeyPermanentlyInvalidatedException ||
            error is InvalidKeyException ||
            error is UnrecoverableKeyException ||
            error is UnrecoverableEntryException ||
            error is ProviderException ||
            error is java.security.KeyStoreException
    }

    private fun getOrCreateTestOnlyKey(): SecretKey {
        testOnlyEphemeralKey?.let { return it }
        return KeyGenerator.getInstance("AES").apply { init(256, secureRandom) }.generateKey()
            .also { testOnlyEphemeralKey = it }
    }

    private object SystemAndroidKeyStoreBridge : AndroidKeyStoreBridge {
        override fun openKeyStore(): KeyStoreHandle {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            return object : KeyStoreHandle {
                override fun getKey(alias: String): Key? = keyStore.getKey(alias, null)
                override fun containsAlias(alias: String): Boolean = keyStore.containsAlias(alias)
                override fun deleteEntry(alias: String) {
                    keyStore.deleteEntry(alias)
                }
            }
        }

        override fun generateKey(alias: String): SecretKey {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            return generator.generateKey()
        }

        override fun createCipher(): Cipher = Cipher.getInstance(TRANSFORMATION)
    }

    internal class KeyUnavailableException(message: String) : IllegalStateException(message)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val GCM_IV_BYTES = 12
        private const val MAX_CAUSE_CHAIN_DEPTH = 8
        private val keyLock = Any()
        private val secureRandom = SecureRandom()

        internal fun isTransientOrUserAuthFailure(error: Throwable): Boolean {
            var current: Throwable? = error
            var depth = 0
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            while (current != null && depth < MAX_CAUSE_CHAIN_DEPTH && visited.add(current)) {
                if (current is UserNotAuthenticatedException) return true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    Api31KeyStoreFailureInspector.isNodeBackendBusy(current)
                ) {
                    return true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    Api33KeyStoreFailureInspector.isNodeTransientOrUserAuth(current)
                ) {
                    return true
                }
                current = current.cause
                depth += 1
            }
            return false
        }

        private fun safeErrorName(error: Throwable): String =
            error.javaClass.simpleName.ifBlank { "Exception" }

        // Robolectric 4.14 não inclui provedor AndroidKeyStore (chegou no 4.19); em testes JVM usa chave AES-256-GCM
        // efêmera em memória (nunca texto claro em disco). Em APK de produção a classe RuntimeEnvironment não existe.
        private val isRobolectricTestRuntime: Boolean by lazy {
            Build.FINGERPRINT == "robolectric" && try {
                Class.forName("org.robolectric.RuntimeEnvironment")
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}

data class DismissedConfirmationWarning(
    val message: String,
    val recordedAt: Long,
)

/** Sinal gravado dentro da trava de segurança e entregue FORA dela (ver [RobotAlerts.drain]). */
internal sealed interface AlertSignal {
    data object Clear : AlertSignal
    data object Failures : AlertSignal
    data class HourlyPause(val resumeAt: Long) : AlertSignal
}

internal enum class OperationalQuotaResult {
    ALLOWED,
    CONVERSATION_MINUTE_LIMIT,
    CONVERSATION_HOURLY_LIMIT,
    GLOBAL_HOURLY_LIMIT,
    REJECTED,
}

class MessagingSettings internal constructor(
    context: Context,
    private val now: () -> Long,
    private val secretBox: SecretBox,
) {
    constructor(
        context: Context,
        now: () -> Long = System::currentTimeMillis,
    ) : this(context, now, DEFAULT_SECRET_BOX)
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    var paused: Boolean
        get() = synchronized(operationalLock) {
            releaseExpiredHourlyLimitPauseLocked()
            preferences.getBoolean("paused", true)
        }
        set(value) = writePaused(value, safetyStop = false)

    /** [safetyStop]: grava junto com a pausa a marca de que foi o robô que parou, e não a dona (ver [stoppedForSafety]). */
    private fun writePaused(value: Boolean, safetyStop: Boolean) {
        synchronized(operationalLock) {
            val wasPaused = preferences.getBoolean("paused", true)
            val editor = preferences.edit()
                .putBoolean("paused", value)
                .putBoolean(KEY_SAFETY_STOPPED, safetyStop)
                .putBoolean(KEY_HOURLY_LIMIT_PAUSED, false)
                .remove(KEY_HOURLY_LIMIT_RESUME_AT)
                // O setter puro nunca GRAVA sinal de aviso; so descarta o que ficou velho (quem pausou ou religou decidiu).
                .remove(KEY_ALERT_SIGNAL)
                // Quem pausa ou religa (a dona, uma parada de seguranca) assume o estado: a pausa da manutencao deixa de valer.
                .remove(KEY_MAINTENANCE_PAUSE)
            // Religar ou desligar manualmente e um recomeco: sem zerar, a 1a falha depois de religar ja pausava de novo
            // (3 + 1 -> 3), e desligar logo apos 3 falhas deixava KEY_FAILURE_PAUSED/op_failures para o vigia ressuscitar FALHAS.
            if (!value || !safetyStop) editor.remove(KEY_FAILURE_PAUSED).putInt("op_failures", 0)
            // Transição pausado -> ligado: grava sinal de vida (se já houve algum) para que uma reconexão posterior
            // nunca abra janela de cegueira cobrindo o período em que o robô estava pausado. A janela de uma queda
            // ANTERIOR à pausa também some: se ficasse, a próxima reconexão (dentro de 60 min dela) a juntaria com a nova e
            // o início voltaria por cima da pausa, respondendo o que chegou enquanto a dona tinha o robô parado.
            // (O desfazer da pausa de manutenção NÃO entra aqui: ver restoreAfterFailedMaintenance.)
            // Vai ANTES de `paused = false`, como na liberação do limite por hora: o processo que morre entre as duas deixa o robô
            // pausado. Sem gravar isto não se liga o robô: falha como falha a gravação de `paused`.
            if (wasPaused && !value && preferences.getBoolean("operational", false)) {
                check(RobotWatchState(appContext, now = now).markOwnerResumed(now()))
            }
            check(editor.commit())
        }
    }

    /**
     * `paused` como está gravado, SEM soltar uma pausa por limite vencida e sem a trava: não grava nada, então serve para o primeiro
     * quadro de uma tela na thread principal (a leitura de verdade, `paused`, vem depois fora dela). Pode estar atrasado no máximo até
     * a próxima leitura de `paused`.
     */
    internal val pausedAsStored: Boolean get() = preferences.getBoolean("paused", true)

    /**
     * `paused` lido sob [operationalLock], SEM soltar pausa por limite vencida e SEM gravar em SharedPreferences.
     * Seguro dentro de transações SQLite (`db.withTransaction -> operationalLock`, nunca o inverso).
     */
    internal fun isPausedAsStored(): Boolean = synchronized(operationalLock) {
        preferences.getBoolean("paused", true)
    }

    /**
     * `pausedOnlyForHourlyLimit()` como está gravado, SEM pegar `operationalLock` e sem gravar nada:
     * evita aninhar `startStopLock -> operationalLock` e liberar pausa vencida com `.commit()` na thread principal.
     */
    internal val pausedOnlyForHourlyLimitAsStored: Boolean get() = isPausedForGlobalHourlyLimit()

    /** Indica se há pausa de manutenção gravada no disco, sem pegar [operationalLock] nem gravar nada. */
    internal val hasMaintenancePauseMarker: Boolean get() = preferences.getBoolean(KEY_MAINTENANCE_PAUSE, false)

    var testRepliesEnabled: Boolean
        get() = preferences.getBoolean("test_replies", false)
        set(value) = synchronized(operationalLock) {
            val editor = preferences.edit().putBoolean("test_replies", value)
            if (value) {
                if (preferences.getBoolean("operational", false)) {
                    editor.putBoolean("paused", true)
                        .remove(KEY_SAFETY_STOPPED)
                        .remove(KEY_MAINTENANCE_PAUSE)
                        .putBoolean(KEY_HOURLY_LIMIT_PAUSED, false)
                        .remove(KEY_HOURLY_LIMIT_RESUME_AT)
                }
                editor.remove(KEY_ALERT_SIGNAL)
                    .remove(KEY_FAILURE_PAUSED)
                    .putInt("op_failures", 0)
                    .putBoolean("operational", false)
            }
            check(editor.commit())
        }
    var operationalEnabled: Boolean
        get() = preferences.getBoolean("operational", false)
        set(value) = synchronized(operationalLock) {
            val wasOperational = preferences.getBoolean("operational", false)
            val editor = preferences.edit()
                .putBoolean("operational", value)
                .putBoolean("paused", true)
                .remove(KEY_SAFETY_STOPPED)
                .remove(KEY_MAINTENANCE_PAUSE)
                .putBoolean(KEY_HOURLY_LIMIT_PAUSED, false)
                .remove(KEY_HOURLY_LIMIT_RESUME_AT)
                .remove(KEY_ALERT_SIGNAL)
            // Não zera falhas em voo num `operationalEnabled = true` repetido.
            if (!wasOperational || !value) {
                editor.remove(KEY_FAILURE_PAUSED).putInt("op_failures", 0)
            }
            if (value) editor.putBoolean("test_replies", false)
            check(editor.commit())
        }
    val listenerConnected: Boolean get() = connected
    val lastDiagnostic: String
        get() = synchronized(operationalLock) {
            preferences.getString("diagnostic", "Nenhum evento") ?: "Nenhum evento"
        }
    val lastDiagnosticAt: Long
        get() = synchronized(operationalLock) {
            preferences.getLong("diagnostic_at", 0)
        }
    val dismissedConfirmationWarnings: List<DismissedConfirmationWarning>
        get() = synchronized(operationalLock) { readDismissedConfirmationWarnings() }
    val lastNotificationObservation: String get() = preferences.getString("notification_observation", "Nenhuma notificação individual observada nesta versão.") ?: ""
    val lastNotificationObservedAt: Long get() = preferences.getLong("notification_observed_at", 0)

    internal fun recordNotificationObservation(value: String) {
        check(preferences.edit().putString("notification_observation", value)
            .putLong("notification_observed_at", now()).commit())
    }

    internal fun setListenerConnected(value: Boolean, persistLastKnown: Boolean = true) {
        connected = value
        if (!persistLastKnown) return
        // A marca "estava conectado" sobrevive a processo morto: e o que o contador "parou sem avisar" le na proxima abertura.
        RobotWatchState(appContext).setLastKnownConnected(
            value,
            commit = Looper.myLooper() != Looper.getMainLooper(),
        )
    }

    internal fun activeOwnSpeechCutoff(at: Long): Long =
        RobotWatchState(appContext, now = now).activeOwnSpeechCutoff(at)

    private fun decodeAlertSignal(raw: String): AlertSignal? {
        val paused = preferences.getBoolean("paused", true)
        return when {
            raw == SIGNAL_CLEAR -> AlertSignal.Clear
            raw == SIGNAL_FAILURES ->
                if (paused && isPausedForFailures()) AlertSignal.Failures else null
            raw.startsWith(SIGNAL_HOURLY_PREFIX) -> {
                val resumeAt = raw.removePrefix(SIGNAL_HOURLY_PREFIX).toLongOrNull() ?: return null
                val stillThatPause = paused && preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false) &&
                    preferences.getLong(KEY_HOURLY_LIMIT_RESUME_AT, -1L) == resumeAt
                if (stillThatPause && resumeAt > now()) AlertSignal.HourlyPause(resumeAt) else null
            }
            else -> null
        }
    }

    /** Indica se há sinal de aviso gravado no disco, sem pegar a trava operacional nem gravar nada. */
    internal val hasAlertSignalStored: Boolean get() = preferences.contains(KEY_ALERT_SIGNAL)

    /** Lê o sinal pendente sem consumi-lo (usado para não perder pausa da hora em corrida com onDestroy). */
    internal fun peekAlertSignal(): AlertSignal? = synchronized(operationalLock) {
        val raw = preferences.getString(KEY_ALERT_SIGNAL, null) ?: return@synchronized null
        decodeAlertSignal(raw)
    }

    /** Consome apenas sinais sem I/O de banco (`Clear`/`Failures`) ou lixo; deixa `HourlyPause` intacto no disco. */
    internal fun takeNonHourlyAlertSignal(): AlertSignal? = synchronized(operationalLock) {
        val raw = preferences.getString(KEY_ALERT_SIGNAL, null) ?: return@synchronized null
        val decoded = decodeAlertSignal(raw)
        if (decoded is AlertSignal.HourlyPause) return@synchronized null
        check(preferences.edit().remove(KEY_ALERT_SIGNAL).commit())
        decoded
    }

    /**
     * Entrega UMA vez o sinal de aviso que a trava gravou junto com a pausa (falhas, pausa da hora) ou com o fim dela.
     * Devolve `null` se nao ha sinal ou se ele ja ficou velho (a dona religou, a hora de voltar passou). Quem chama
     * posta/limpa a notificacao FORA da trava ([RobotAlerts.drain]); a trava so registra, nunca fala com o sistema.
     */
    internal fun takeAlertSignal(): AlertSignal? = synchronized(operationalLock) {
        val raw = preferences.getString(KEY_ALERT_SIGNAL, null) ?: return@synchronized null
        check(preferences.edit().remove(KEY_ALERT_SIGNAL).commit())
        decodeAlertSignal(raw)
    }

    /**
     * The last status line shown on the setup screen. Written with apply(): it is informational, may be
     * called on the main thread, and a blocking commit() here held the processing lock while waiting on
     * disk (it hung the whole test JVM on CI twice on 16/12/2026). Safety state (claims, pause) still commits.
     */
    internal fun diagnostic(value: String) {
        synchronized(operationalLock) {
            if (isPausedForGlobalHourlyLimit() || isPausedForFailures()) return@synchronized
            preferences.edit().putString("diagnostic", value).putLong("diagnostic_at", now()).apply()
        }
    }

    internal fun recordDismissedConfirmationWarning(
        message: String,
        atEpochMs: Long = now(),
        warnedOutboxIds: Collection<String> = emptyList(),
    ): Boolean = synchronized(operationalLock) {
        storeDismissedConfirmationWarningLocked(message, atEpochMs, warnedOutboxIds)
    }

    private sealed interface DismissedReadResult {
        data class Loaded(val items: List<DismissedConfirmationWarning>) : DismissedReadResult
        data object Corrupted : DismissedReadResult
        data object TemporarilyUnavailable : DismissedReadResult
    }

    private fun storeDismissedConfirmationWarningLocked(
        message: String,
        atEpochMs: Long,
        warnedOutboxIds: Collection<String>,
    ): Boolean {
        val clean = message.trim()
        if (clean.isEmpty()) return false
        val timestamp = if (atEpochMs > 0L) atEpochMs else now()
        val existing = when (val readResult = readDismissedConfirmationWarningsResult()) {
            is DismissedReadResult.Loaded -> readResult.items
            DismissedReadResult.Corrupted -> emptyList()
            DismissedReadResult.TemporarilyUnavailable -> {
                Log.w(TAG, "aviso de confirmação não gravado: avisos anteriores temporariamente indisponíveis")
                return false
            }
        }.filterNot { it.message == clean }
        val updated = (listOf(DismissedConfirmationWarning(clean, timestamp)) + existing)
            .take(MAX_DISMISSED_CONFIRMATION_WARNINGS)
        val array = JSONArray()
        for (item in updated) {
            array.put(
                JSONObject()
                    .put("message", item.message)
                    .put("recordedAt", item.recordedAt),
            )
        }
        val encrypted = secretBox.encrypt(array.toString())
        if (encrypted == null) {
            Log.w(TAG, "aviso de confirmação não gravado: falha ao cifrar")
            return false
        }
        val editor = preferences.edit().putString(KEY_DISMISSED_CONFIRMATIONS, encrypted)
        val newIds = warnedOutboxIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (newIds.isNotEmpty()) {
            val previousIds = readWarnedConfirmationOutboxIds().filterNot { it in newIds }
            val mergedIds = (newIds + previousIds).take(MAX_WARNED_CONFIRMATION_OUTBOX_IDS)
            val idsArray = JSONArray()
            for (id in mergedIds) idsArray.put(id)
            editor.putString(KEY_WARNED_CONFIRMATION_OUTBOX_IDS, idsArray.toString())
        }
        check(editor.commit())
        return true
    }

    internal fun isConfirmationWarningRecorded(outboxId: String): Boolean = synchronized(operationalLock) {
        val clean = outboxId.trim()
        clean.isNotEmpty() && clean in readWarnedConfirmationOutboxIds()
    }

    /** Registra o aviso de confirmação não enviada se ao menos um `outboxId` ainda não foi avisado (checagem e gravação sob a mesma trava). */
    internal fun recordUnsentConfirmationWarningIfNew(
        clientName: String?,
        warnedOutboxIds: Collection<String>,
        atEpochMs: Long = now(),
    ): Boolean = synchronized(operationalLock) {
        val cleanIds = warnedOutboxIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (cleanIds.isEmpty()) return@synchronized false
        val recorded = readWarnedConfirmationOutboxIds().toHashSet()
        val unwarned = cleanIds.filter { it !in recorded }
        if (unwarned.isEmpty()) return@synchronized false
        val message = unsentConfirmationWarningMessage(clientName)
        val stored = storeDismissedConfirmationWarningLocked(message, atEpochMs, unwarned)
        // Sem conseguir gravar o aviso (cofre do aparelho ocupado), a dona ainda precisa saber: a confirmação já saiu da fila.
        // Guarda só os ids, sem nome de cliente: a lista mostra um aviso genérico até ela limpar ou o aviso com nome entrar.
        val pending = preferences.getStringSet(KEY_UNNAMED_WARNING_IDS, null).orEmpty()
        if (!stored) {
            check(
                preferences.edit()
                    .putStringSet(KEY_UNNAMED_WARNING_IDS, (unwarned + pending).take(MAX_WARNED_CONFIRMATION_OUTBOX_IDS).toSet())
                    .putLong(KEY_UNNAMED_WARNING_AT, atEpochMs)
                    .commit(),
            )
        } else if (pending.isNotEmpty()) {
            check(preferences.edit().putStringSet(KEY_UNNAMED_WARNING_IDS, pending - unwarned.toSet()).commit())
        }
        diagnostic(UNSENT_CONFIRMATION_DIAGNOSTIC)
        stored
    }

    fun clearDismissedConfirmationWarnings(): Int = synchronized(operationalLock) {
        val existing = when (val readResult = readDismissedConfirmationWarningsResult()) {
            is DismissedReadResult.Loaded -> readResult.items
            DismissedReadResult.Corrupted -> emptyList()
            DismissedReadResult.TemporarilyUnavailable -> {
                // Cofre ocupado: a lista com nomes fica guardada; sai só o aviso sem nome, o único que a tela mostrou.
                if (unnamedConfirmationWarning() == null) return@synchronized 0
                check(preferences.edit().remove(KEY_UNNAMED_WARNING_IDS).remove(KEY_UNNAMED_WARNING_AT).commit())
                return@synchronized 1
            }
        }
        val unnamed = unnamedConfirmationWarning()
        if (existing.isEmpty() && unnamed == null && !preferences.contains(KEY_DISMISSED_CONFIRMATIONS)) {
            return@synchronized 0
        }
        val editor = preferences.edit().remove(KEY_DISMISSED_CONFIRMATIONS)
            .remove(KEY_UNNAMED_WARNING_IDS).remove(KEY_UNNAMED_WARNING_AT)
        val currentDiagnostic = preferences.getString("diagnostic", null)?.trim()
        if (
            currentDiagnostic != null && (
                currentDiagnostic == UNSENT_CONFIRMATION_DIAGNOSTIC ||
                    existing.any { it.message == currentDiagnostic }
                )
        ) {
            editor.remove("diagnostic").remove("diagnostic_at")
        }
        check(editor.commit())
        existing.size + if (unnamed != null) 1 else 0
    }

    /** Claim before dispatch. An uncertain send is never retried: RemoteInput has no delivery receipt. */
    internal fun claim(message: IncomingMessage, now: Long): Boolean = synchronized(operationalLock) {
        val eventKey = "event_${NotificationParser.digest(message.eventKey)}"
        if (preferences.contains(eventKey)) return@synchronized false
        val chatKey = "chat_${NotificationParser.digest(message.conversationId)}"
        val previous = preferences.getLong(chatKey, Long.MIN_VALUE)
        val inCooldown = previous != Long.MIN_VALUE &&
            (if (now >= previous) now - previous < 60_000 else previous - now <= CLOCK_BACK_SLACK_MS)
        if (inCooldown) return@synchronized false
        val entries = preferences.all.filterKeys { it.startsWith("event_") || it.startsWith("chat_") }
        val retained = entries.filterValues {
            it is Long && (if (now >= it) now - it <= 600_000 else it - now <= CLOCK_BACK_SLACK_MS)
        }
        if (retained.size >= 2048) return@synchronized false
        val editor = preferences.edit()
        (entries.keys - retained.keys).forEach { editor.remove(it) }
        editor.putLong(eventKey, now).putLong(chatKey, now).commit()
    }

    internal fun recordResult(result: SendResult) {
        synchronized(operationalLock) {
            val failures = if (result == SendResult.Sent) 0 else preferences.getInt("failures", 0) + 1
            val editor = preferences.edit().putInt("failures", failures)
            if (failures >= 3) editor.putBoolean("paused", true).remove(KEY_MAINTENANCE_PAUSE)
            check(editor.commit())
            diagnostic(when {
                failures >= 3 -> "Pausado após três falhas; confira permissões e notificações."
                result == SendResult.Sent -> "Resposta de teste entregue à ação Android; recebimento não confirmado."
                result is SendResult.Unavailable -> "Evento sem ação de resposta disponível."
                else -> "Falha ao acionar resposta; não será repetida automaticamente."
            })
        }
    }

    fun clearLocalData() = synchronized(operationalLock) { check(preferences.edit().clear().commit()) }

    fun conversationPauseReason(conversationId: String): String? = synchronized(operationalLock) {
        preferences.getString("$KEY_CHAT_PAUSE_REASON_PREFIX${NotificationParser.digest(conversationId)}", null)
    }

    /** Pure quota check used before mutating conversation or booking state. */
    internal fun checkOperationalQuota(
        conversationId: String,
        now: Long,
        generation: Long? = null,
    ): OperationalQuotaResult = synchronized(operationalLock) {
        evaluateOperationalQuota(conversationId, now, generation).result
    }

    internal fun claimOperationalReply(
        conversationId: String,
        now: Long,
        generation: Long? = null,
    ): Boolean = claimOperationalReplyOutcome(conversationId, now, generation) == OperationalQuotaResult.ALLOWED

    internal fun claimOperationalReplyOutcome(
        conversationId: String,
        now: Long,
        generation: Long? = null,
    ): OperationalQuotaResult = synchronized(operationalLock) {
        checkNotNull(claimOperationalReplyOutcomeLocked(conversationId, now, generation, requireActive = false))
    }

    /**
     * Como [claimOperationalReplyOutcome], mas confere `operational`, `paused` (gravado, sem liberar pausa horária)
     * e `connected` sob [operationalLock] antes de avaliar ou commitar cota. Devolve `null` sem `.commit()` se inativo.
     */
    internal fun claimOperationalReplyOutcomeIfActive(
        conversationId: String,
        now: Long,
        generation: Long? = null,
    ): OperationalQuotaResult? = synchronized(operationalLock) {
        claimOperationalReplyOutcomeLocked(conversationId, now, generation, requireActive = true)
    }

    private fun claimOperationalReplyOutcomeLocked(
        conversationId: String,
        now: Long,
        generation: Long?,
        requireActive: Boolean,
    ): OperationalQuotaResult? {
        if (requireActive && (!preferences.getBoolean("operational", false) || preferences.getBoolean("paused", true) || !connected)) {
            return null
        }
        val evaluated = evaluateOperationalQuota(conversationId, now, generation)
        when (evaluated.result) {
            OperationalQuotaResult.GLOBAL_HOURLY_LIMIT -> {
                if (isPausedByOtherReason()) return OperationalQuotaResult.GLOBAL_HOURLY_LIMIT
                val currentTime = this.now()
                val resumeAt = computeHourlyLimitResumeAt(clockNow = currentTime, claimNow = now)
                check(
                    preferences.edit()
                        .putBoolean("paused", true)
                        .remove(KEY_MAINTENANCE_PAUSE)
                        .putBoolean(KEY_HOURLY_LIMIT_PAUSED, true)
                        .putLong(KEY_HOURLY_LIMIT_RESUME_AT, resumeAt)
                        .putString("diagnostic", HOURLY_LIMIT_DIAGNOSTIC)
                        .putLong("diagnostic_at", currentTime)
                        .putString(KEY_ALERT_SIGNAL, "$SIGNAL_HOURLY_PREFIX$resumeAt")
                        .commit(),
                )
                return OperationalQuotaResult.GLOBAL_HOURLY_LIMIT
            }
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT,
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> {
                writeConversationPauseReason(conversationId, evaluated.result, generation)
                return evaluated.result
            }
            OperationalQuotaResult.REJECTED -> return OperationalQuotaResult.REJECTED
            OperationalQuotaResult.ALLOWED -> Unit
        }
        val editor = preferences.edit()
        val all = preferences.all
        val minuteWindows = all.filterKeys { it.startsWith(KEY_CHAT_MIN_WINDOW_PREFIX) }
        val expiredMinute = minuteWindows.filterValues { it is Long && now >= it && now - it >= 600_000L }.keys
        expiredMinute.forEach {
            editor.remove(it).remove(it.replace(KEY_CHAT_MIN_WINDOW_PREFIX, KEY_CHAT_MIN_COUNT_PREFIX))
        }
        if (!preferences.contains(evaluated.minKey) && minuteWindows.size - expiredMinute.size >= 2048) {
            return OperationalQuotaResult.REJECTED
        }
        val chatHourWindows = all.filterKeys { it.startsWith(KEY_CHAT_HOUR_WINDOW_PREFIX) }
        val expiredChatHour = chatHourWindows.filterValues { it is Long && now >= it && now - it >= HOUR_WINDOW_MS }.keys
        expiredChatHour.forEach { key ->
            val digest = key.removePrefix(KEY_CHAT_HOUR_WINDOW_PREFIX)
            editor.remove(key).remove("$KEY_CHAT_HOUR_COUNT_PREFIX$digest").remove("$KEY_CHAT_GEN_PREFIX$digest")
        }
        if (!preferences.contains(evaluated.chatHourKey) && chatHourWindows.size - expiredChatHour.size >= 2048) {
            return OperationalQuotaResult.REJECTED
        }
        val activeChatDigests = buildSet {
            for (key in minuteWindows.keys) {
                if (key !in expiredMinute) add(key.removePrefix(KEY_CHAT_MIN_WINDOW_PREFIX))
            }
            for (key in chatHourWindows.keys) {
                if (key !in expiredChatHour) add(key.removePrefix(KEY_CHAT_HOUR_WINDOW_PREFIX))
            }
        }
        for (key in all.keys) {
            if (key.startsWith(KEY_CHAT_PAUSE_REASON_PREFIX) &&
                key.removePrefix(KEY_CHAT_PAUSE_REASON_PREFIX) !in activeChatDigests
            ) {
                editor.remove(key)
            }
        }
        editor.putLong(evaluated.minKey, if (evaluated.inMinWindow) evaluated.minStart else now)
            .putInt(evaluated.minCountKey, evaluated.minCount + 1)
            .putLong(evaluated.chatHourKey, if (evaluated.inChatHourWindow) evaluated.chatHourStart else now)
            .putInt(evaluated.chatHourCountKey, evaluated.chatHourCount + 1)
            .putLong(KEY_HOUR_WINDOW, if (evaluated.inGlobalHourWindow) evaluated.globalHourStart else now)
            .putInt(KEY_HOUR_COUNT, evaluated.globalHourCount + 1)
            .remove(evaluated.pauseReasonKey)
        if (generation != null) editor.putLong(evaluated.genKey, generation)
        check(editor.commit())
        return OperationalQuotaResult.ALLOWED
    }

    /**
     * O aviso `kind` ainda faz sentido AGORA? É conferido por quem vai postar, já dentro da trava do aviso
     * ([RobotAlerts]) e logo antes de falar com o sistema: entre gravar o sinal e entregá-lo a dona pode ter pausado,
     * religado ou apagado tudo, e um aviso velho tocando com o robô já em outro estado é pior que nenhum.
     * Só lê; ordem de travas fixa: a do aviso, depois esta (nada aqui dentro chama [RobotAlerts]).
     */
    internal fun alertStillApplies(kind: RobotAlertKind, resumeAt: Long? = null): Boolean = synchronized(operationalLock) {
        if (!preferences.getBoolean("operational", false)) return@synchronized false
        when (kind) {
            // Parada por segurança (falhas, erro fatal, fila indisponível): só vale se continua parado por segurança.
            RobotAlertKind.FALHAS -> stoppedForSafety()
            RobotAlertKind.PAUSA_HORA -> {
                val expected = resumeAt ?: return@synchronized false
                preferences.getBoolean("paused", true) &&
                    preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false) &&
                    preferences.getLong(KEY_HOURLY_LIMIT_RESUME_AT, -1L) == expected &&
                    expected > now()
            }
            // Robô ligado que perdeu a conexão ou a permissão: só vale se ele ainda está ligado (não pausado, ou na pausa da
            // hora, que volta sozinha) E o ouvinte continua desconectado: quem decidiu avisar pode ter perdido a corrida
            // para `onListenerConnected`.
            RobotAlertKind.DESCONECTADO, RobotAlertKind.PERMISSAO ->
                (!paused || isPausedForGlobalHourlyLimit()) && !listenerConnected
            RobotAlertKind.ATIVACAO, RobotAlertKind.TESTE_VENCIDO, RobotAlertKind.PLANO_VENCIDO -> true
        }
    }

    /**
     * Pausa de segurança que a dona não pediu. Devolve `true` se o robô "estava rodando" para efeito de aviso: ligado,
     * OU em pausa da hora (que volta sozinha; trocá-la por uma pausa permanente é novidade que a dona precisa saber).
     * Lê e grava na mesma trava, para não haver janela entre uma coisa e outra.
     */
    internal fun pauseForSafety(): Boolean = synchronized(operationalLock) {
        val wasRunning = !paused || isPausedForGlobalHourlyLimit()
        val alreadySafetyStopped = preferences.getBoolean(KEY_SAFETY_STOPPED, false) || isPausedForFailures()
        // Pausa que a dona já tinha feito continua sendo dela: sem marca, o vigia não avisa.
        // Se já estava parado por 3 falhas, mantém safetyStop = true para preservar KEY_FAILURE_PAUSED/op_failures.
        writePaused(true, safetyStop = wasRunning || alreadySafetyStopped)
        wasRunning
    }

    /**
     * Pausa o robô enquanto a cópia é restaurada ou os dados são apagados e devolve o "desfazer": se a troca falhar ANTES
     * de gravar (o banco volta atrás e a tela diz "Nada foi alterado"), quem chamou desfaz e o robô fica como estava:
     * ligado, ou na pausa da hora que volta sozinha (com a marca de volta e o aviso), ou pausado pelo dono.
     * Só vale dentro da trava de manutenção, que impede o robô de mexer nestas chaves enquanto isso.
     */
    internal fun pauseForMaintenance(): () -> Unit = synchronized(operationalLock) {
        val wasRunning = !preferences.getBoolean("paused", true) || isPausedForGlobalHourlyLimit()
        // Lê as chaves cruas: o getter de `paused` pode soltar uma pausa da hora vencida e mexer no que se quer guardar.
        val before = MaintenanceSnapshot(
            paused = preferences.getBoolean("paused", true),
            // Ausente é diferente de falso: instalação anterior à 0.5.2 só tem o texto do diagnóstico (ver isPausedForGlobalHourlyLimit).
            hourlyPaused = if (preferences.contains(KEY_HOURLY_LIMIT_PAUSED)) preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false) else null,
            hourlyResumeAt = if (preferences.contains(KEY_HOURLY_LIMIT_RESUME_AT)) preferences.getLong(KEY_HOURLY_LIMIT_RESUME_AT, -1L) else null,
            alertSignal = preferences.getString(KEY_ALERT_SIGNAL, null),
            failurePaused = preferences.getBoolean(KEY_FAILURE_PAUSED, false),
            failures = preferences.getInt("op_failures", 0),
            safetyStopped = preferences.getBoolean(KEY_SAFETY_STOPPED, false),
        )
        try {
            paused = true
            // Depois do setter (que apaga a marca): a pausa agora e a da manutencao e so ela pode ser desfeita.
            check(
                preferences.edit()
                    .putBoolean(KEY_MAINTENANCE_PAUSE, true)
                    .putBoolean(KEY_MAINTENANCE_WAS_RUNNING, wasRunning)
                    .commit(),
            )
        } catch (failure: Throwable) {
            // A pausa falhou no MEIO (o robo ja pode estar pausado, sem a marca): ninguem recebe o "desfazer", entao devolve aqui,
            // sem depender da marca. Estamos dentro da trava de manutencao, ninguem mais mexe nestas chaves.
            try {
                applyMaintenanceSnapshot(before)
            } catch (undoFailure: Throwable) {
                failure.addSuppressed(undoFailure)
            }
            throw failure
        }
        return@synchronized { synchronized(operationalLock) { restoreAfterFailedMaintenance(before) } }
    }

    /**
     * O processo morreu no meio de restaurar/apagar e a foto de [pauseForMaintenance] foi junto: religa o robô se era a
     * manutenção (e não a dona nem uma parada de segurança) que o mantinha pausado. Quem chama já provou que o banco não mudou.
     */
    internal fun releaseInterruptedMaintenancePause(): Boolean = synchronized(operationalLock) {
        if (!preferences.getBoolean(KEY_MAINTENANCE_PAUSE, false)) return@synchronized false
        if (!preferences.getBoolean(KEY_MAINTENANCE_WAS_RUNNING, false)) return@synchronized false
        writePaused(false, safetyStop = false)
        true
    }

    private class MaintenanceSnapshot(
        val paused: Boolean,
        val hourlyPaused: Boolean?,
        val hourlyResumeAt: Long?,
        val alertSignal: String?,
        val failurePaused: Boolean,
        val failures: Int,
        val safetyStopped: Boolean,
    )

    private fun restoreAfterFailedMaintenance(before: MaintenanceSnapshot) {
        // A foto foi tirada ANTES da manutencao. Se a dona pausou/religou, ou uma parada de seguranca agiu, no meio do
        // caminho, a marca sumiu e o estado de agora vale mais que a foto: nada a devolver. Nao se compara o valor de
        // `paused`: a pausa da dona tambem grava `true`.
        if (!preferences.getBoolean(KEY_MAINTENANCE_PAUSE, false)) return
        applyMaintenanceSnapshot(before)
    }

    /** Devolve as chaves da pausa ao que a foto guardou, sem olhar a marca (quem chama decide se ainda vale devolver). */
    private fun applyMaintenanceSnapshot(before: MaintenanceSnapshot) {
        val editor = preferences.edit()
            .remove(KEY_MAINTENANCE_PAUSE)
            .putBoolean("paused", before.paused)
            .putInt("op_failures", before.failures)
            .putBoolean(KEY_SAFETY_STOPPED, before.safetyStopped)
        if (before.hourlyPaused != null) editor.putBoolean(KEY_HOURLY_LIMIT_PAUSED, before.hourlyPaused) else editor.remove(KEY_HOURLY_LIMIT_PAUSED)
        if (before.hourlyResumeAt != null) editor.putLong(KEY_HOURLY_LIMIT_RESUME_AT, before.hourlyResumeAt) else editor.remove(KEY_HOURLY_LIMIT_RESUME_AT)
        if (before.alertSignal != null) editor.putString(KEY_ALERT_SIGNAL, before.alertSignal) else editor.remove(KEY_ALERT_SIGNAL)
        if (before.failurePaused) editor.putBoolean(KEY_FAILURE_PAUSED, true) else editor.remove(KEY_FAILURE_PAUSED)
        check(editor.commit())
        // Mesma regra do despausar manual para o sinal de vida: a janela de cegueira nunca cobre o tempo em que o robô ficou
        // pausado aqui. A janela de uma queda anterior NÃO se zera: a manutenção durou segundos, segurou a trava de
        // processamento (nada foi consumido) e falhou antes de gravar, então a memória do robô segue valendo
        // (ver DataMaintenanceLock.markDatabaseUntouched). Zerar a janela da dona (setter de `paused`) é outro caso.
        if (!before.paused && preferences.getBoolean("operational", false)) {
            try {
                val watch = RobotWatchState(appContext, now = now)
                if (watch.lastAliveAt > 0L) watch.recordAlive(now(), force = true)
            } catch (error: RuntimeException) {
                Log.w(TAG, "não consegui renovar sinal de vida após manutenção: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            }
        }
    }

    /** Segura a trava das pausas (reentrante): o que decide a partir de `paused` e grava junto não é interrompido por uma pausa nem por uma liberação. */
    internal fun <T> underOperationalLock(block: () -> T): T = synchronized(operationalLock) { block() }

    /** Em pausa só pelo limite da hora, que volta sozinha: para efeito de aviso, o robô conta como ligado. */
    internal fun pausedOnlyForHourlyLimit(): Boolean = synchronized(operationalLock) { isPausedForGlobalHourlyLimit() }

    /**
     * Instante de volta da pausa global por limite da hora enquanto ela ainda vale (libera pausa vencida antes de ler).
     * Devolve `null` fora da pausa da hora, se já venceu, se o relógio recuou muito ou se há parada por falhas.
     */
    internal fun hourlyLimitResumeAt(): Long? = synchronized(operationalLock) {
        releaseExpiredHourlyLimitPauseLocked()
        if (!isPausedForGlobalHourlyLimit() || isPausedForFailures()) return@synchronized null
        val resumeAt = preferences.getLong(KEY_HOURLY_LIMIT_RESUME_AT, -1L)
        val currentTime = now()
        val clockWentBack = currentTime >= 0L && resumeAt - currentTime > HOUR_WINDOW_MS + CLOCK_BACK_SLACK_MS
        if (resumeAt > currentTime && !clockWentBack) resumeAt else null
    }

    /** O robô parou por segurança (3 falhas de envio, erro grave ou fila indisponível) e ninguém o religou? */
    internal fun stoppedForSafety(): Boolean = synchronized(operationalLock) {
        isPausedForFailures() || (preferences.getBoolean("paused", false) && preferences.getBoolean(KEY_SAFETY_STOPPED, false))
    }

    internal fun pauseForGlobalHourlyLimit() = synchronized(operationalLock) {
        if (isPausedByOtherReason()) return@synchronized
        val currentTime = now()
        val resumeAt = computeHourlyLimitResumeAt(clockNow = currentTime)
        val editor = preferences.edit()
            .putBoolean("paused", true)
            .remove(KEY_MAINTENANCE_PAUSE)
            .putBoolean(KEY_HOURLY_LIMIT_PAUSED, true)
            .putLong(KEY_HOURLY_LIMIT_RESUME_AT, resumeAt)
            .putString("diagnostic", HOURLY_LIMIT_DIAGNOSTIC)
            .putLong("diagnostic_at", currentTime)
            .putString(KEY_ALERT_SIGNAL, "$SIGNAL_HOURLY_PREFIX$resumeAt")
        if (preferences.getLong(KEY_HOUR_WINDOW, -1L) < 0L) {
            editor.putLong(KEY_HOUR_WINDOW, currentTime)
        }
        check(editor.commit())
    }

    internal fun recordConversationQuotaPause(
        conversationId: String,
        reason: OperationalQuotaResult,
        generation: Long? = null,
    ) = synchronized(operationalLock) {
        writeConversationPauseReason(conversationId, reason, generation)
    }

    internal fun recordOperationalResult(result: SendResult) = synchronized(operationalLock) {
        if (result is SendResult.Unavailable && (isPausedForGlobalHourlyLimit() || isPausedForFailures())) {
            return@synchronized
        }
        // Per-conversation or global rate-limit refusals are safety throttles, never device failures.
        if (isQuotaUnavailable(result)) {
            return@synchronized
        }
        // Normal notification races (dismissed, replaced, updated, expired, binding/pause changed)
        // never count toward the global failure circuit breaker or reset an existing failure streak.
        if (isRaceUnavailable(result)) {
            diagnostic("Resposta não concluída; confira a conversa. Nenhum reenvio incerto será feito.")
            return@synchronized
        }
        val failures = if (result == SendResult.Sent) 0 else (preferences.getInt("op_failures", 0) + 1).coerceAtMost(3)
        val editor = preferences.edit().putInt("op_failures", failures)
        if (failures >= 3) {
            // So avisa a dona se o robo estava LIGADO: se ela ja o tinha pausado (ou ja estava parado), nao ha novidade.
            // A pausa da hora conta como "ligado": a 3a falha a troca por uma pausa que NAO volta sozinha, e o aviso
            // quieto "volta sozinho as HH:mm" ficaria na bandeja mentindo. Le a marca da hora ANTES de apaga-la abaixo.
            val wasRunningOrHourly = !preferences.getBoolean("paused", true) || isPausedForGlobalHourlyLimit()
            if (wasRunningOrHourly) editor.putString(KEY_ALERT_SIGNAL, SIGNAL_FAILURES)
            editor.putBoolean("paused", true)
            editor.remove(KEY_MAINTENANCE_PAUSE)
            editor.putBoolean(KEY_FAILURE_PAUSED, true)
            editor.putBoolean(KEY_HOURLY_LIMIT_PAUSED, false)
            editor.remove(KEY_HOURLY_LIMIT_RESUME_AT)
        } else if (result == SendResult.Sent) {
            editor.remove(KEY_FAILURE_PAUSED)
        }
        check(editor.putString("diagnostic", when {
            failures >= 3 -> FAILURE_PAUSE_DIAGNOSTIC
            result == SendResult.Sent -> "Resposta encaminhada à ação Android; entrega não confirmada."
            else -> "Resposta não concluída; confira a conversa. Nenhum reenvio incerto será feito."
        }).putLong("diagnostic_at", now()).commit())
    }

    private data class QuotaEvaluation(
        val result: OperationalQuotaResult,
        val minKey: String = "",
        val minCountKey: String = "",
        val minStart: Long = -1L,
        val inMinWindow: Boolean = false,
        val minCount: Int = 0,
        val chatHourKey: String = "",
        val chatHourCountKey: String = "",
        val chatHourStart: Long = -1L,
        val inChatHourWindow: Boolean = false,
        val chatHourCount: Int = 0,
        val globalHourStart: Long = -1L,
        val inGlobalHourWindow: Boolean = false,
        val globalHourCount: Int = 0,
        val genKey: String = "",
        val pauseReasonKey: String = "",
    )

    private fun evaluateOperationalQuota(
        conversationId: String,
        now: Long,
        generation: Long?,
    ): QuotaEvaluation {
        if (now < 0) return QuotaEvaluation(OperationalQuotaResult.REJECTED)
        val digest = NotificationParser.digest(conversationId)
        val minKey = "$KEY_CHAT_MIN_WINDOW_PREFIX$digest"
        val minCountKey = "$KEY_CHAT_MIN_COUNT_PREFIX$digest"
        val chatHourKey = "$KEY_CHAT_HOUR_WINDOW_PREFIX$digest"
        val chatHourCountKey = "$KEY_CHAT_HOUR_COUNT_PREFIX$digest"
        val genKey = "$KEY_CHAT_GEN_PREFIX$digest"
        val pauseReasonKey = "$KEY_CHAT_PAUSE_REASON_PREFIX$digest"

        val storedGen = preferences.getLong(genKey, -1L)
        // Explicit operator resume/relink/unblock changes automationSince and clears per-conversation quota.
        val resetForGeneration = generation != null && storedGen >= 0L && generation != storedGen

        val minStart = if (resetForGeneration) -1L else preferences.getLong(minKey, -1L)
        if (!resetForGeneration && minStart >= 0 && now < minStart && minStart - now <= FUTURE_GENERATION_TOLERANCE_MS) {
            return QuotaEvaluation(OperationalQuotaResult.REJECTED)
        }
        val inMinWindow = !resetForGeneration && minStart >= 0 && now >= minStart && now - minStart < MINUTE_WINDOW_MS
        val minCount = if (inMinWindow) preferences.getInt(minCountKey, 0) else 0
        if (minCount >= MAX_CONVERSATION_MINUTE_REPLIES) {
            return QuotaEvaluation(OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT)
        }

        val chatHourStart = if (resetForGeneration) -1L else preferences.getLong(chatHourKey, -1L)
        val inChatHourWindow = !resetForGeneration && chatHourStart >= 0 && now >= chatHourStart && now - chatHourStart < HOUR_WINDOW_MS
        val chatHourCount = if (inChatHourWindow) preferences.getInt(chatHourCountKey, 0) else 0
        if (chatHourCount >= MAX_CONVERSATION_HOURLY_REPLIES) {
            return QuotaEvaluation(OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT)
        }

        val globalHourStart = preferences.getLong(KEY_HOUR_WINDOW, -1L)
        val inGlobalHourWindow = globalHourStart >= 0 && now >= globalHourStart && now - globalHourStart < HOUR_WINDOW_MS
        val globalHourCount = if (inGlobalHourWindow) preferences.getInt(KEY_HOUR_COUNT, 0) else 0
        if (globalHourCount >= MAX_HOURLY_REPLIES) {
            return QuotaEvaluation(OperationalQuotaResult.GLOBAL_HOURLY_LIMIT)
        }

        return QuotaEvaluation(
            result = OperationalQuotaResult.ALLOWED,
            minKey = minKey,
            minCountKey = minCountKey,
            minStart = minStart,
            inMinWindow = inMinWindow,
            minCount = minCount,
            chatHourKey = chatHourKey,
            chatHourCountKey = chatHourCountKey,
            chatHourStart = chatHourStart,
            inChatHourWindow = inChatHourWindow,
            chatHourCount = chatHourCount,
            globalHourStart = globalHourStart,
            inGlobalHourWindow = inGlobalHourWindow,
            globalHourCount = globalHourCount,
            genKey = genKey,
            pauseReasonKey = pauseReasonKey,
        )
    }

    private fun writeConversationPauseReason(
        conversationId: String,
        reason: OperationalQuotaResult,
        generation: Long?,
    ) {
        val text = when (reason) {
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT -> CONVERSATION_MINUTE_PAUSE_REASON
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> CONVERSATION_HOURLY_PAUSE_REASON
            else -> return
        }
        val digest = NotificationParser.digest(conversationId)
        val editor = preferences.edit().putString("$KEY_CHAT_PAUSE_REASON_PREFIX$digest", text)
        if (generation != null) editor.putLong("$KEY_CHAT_GEN_PREFIX$digest", generation)
        if (!isPausedForGlobalHourlyLimit() && !isPausedForFailures()) {
            editor.putString("diagnostic", text).putLong("diagnostic_at", now())
        }
        check(editor.commit())
    }

    private fun isDismissedWarningExpired(recordedAt: Long, currentTime: Long): Boolean =
        recordedAt <= 0L || (currentTime > recordedAt && currentTime - recordedAt > DISMISSED_WARNING_TTL_MS)

    private fun readDismissedConfirmationWarnings(): List<DismissedConfirmationWarning> =
        listOfNotNull(unnamedConfirmationWarning()) + when (val result = readDismissedConfirmationWarningsResult()) {
            is DismissedReadResult.Loaded -> result.items
            DismissedReadResult.Corrupted,
            DismissedReadResult.TemporarilyUnavailable -> emptyList()
        }

    /** Aviso sem nome das confirmações cujo aviso completo não pôde ser cifrado (ver [recordUnsentConfirmationWarningIfNew]). */
    private fun unnamedConfirmationWarning(): DismissedConfirmationWarning? {
        if (preferences.getStringSet(KEY_UNNAMED_WARNING_IDS, null).isNullOrEmpty()) return null
        val at = preferences.getLong(KEY_UNNAMED_WARNING_AT, 0L)
        if (isDismissedWarningExpired(at, now())) return null
        return DismissedConfirmationWarning(unsentConfirmationWarningMessage(null), at)
    }

    /** `true` quando há avisos gravados, mas o cofre do aparelho está ocupado agora (ver [waitWhileSecretStoreBusy]). */
    internal fun dismissedWarningsTemporarilyUnavailable(): Boolean = synchronized(operationalLock) {
        readDismissedConfirmationWarningsResult() == DismissedReadResult.TemporarilyUnavailable
    }

    private fun readDismissedConfirmationWarningsResult(): DismissedReadResult {
        val raw = preferences.getString(KEY_DISMISSED_CONFIRMATIONS, null)
            ?: return DismissedReadResult.Loaded(emptyList())
        if (raw.isBlank()) return DismissedReadResult.Loaded(emptyList())
        val jsonText = if (raw.startsWith(DISMISSED_ENCRYPTED_PREFIX)) {
            try {
                secretBox.decrypt(raw)
            } catch (error: Exception) {
                val errorName = error.javaClass.simpleName.ifBlank { "Exception" }
                if (AndroidKeyStoreSecretBox.isTransientOrUserAuthFailure(error)) {
                    Log.w(TAG, "avisos de confirmação temporariamente indisponíveis: $errorName")
                    return DismissedReadResult.TemporarilyUnavailable
                }
                Log.w(TAG, "não consegui decifrar avisos de confirmação: $errorName")
                return DismissedReadResult.Corrupted
            }
        } else {
            // Legado em texto claro: leitura transparente para migração; a próxima escrita regrava cifrado.
            raw
        }
        return try {
            val array = JSONArray(jsonText)
            val currentTime = now()
            val items = buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val message = obj.optString("message", "").trim()
                    val recordedAt = obj.optLong("recordedAt", 0L)
                    if (message.isNotEmpty() && !isDismissedWarningExpired(recordedAt, currentTime)) {
                        add(DismissedConfirmationWarning(message = message, recordedAt = recordedAt))
                    }
                }
            }
            DismissedReadResult.Loaded(items)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui ler avisos de confirmação: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            DismissedReadResult.Corrupted
        }
    }

    private fun readWarnedConfirmationOutboxIds(): List<String> {
        val raw = preferences.getString(KEY_WARNED_CONFIRMATION_OUTBOX_IDS, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val id = array.optString(i, "").trim()
                    if (id.isNotEmpty()) add(id)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui ler ids de avisos de confirmação: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            emptyList()
        }
    }

    // A pause the owner (or a safety stop) already set must never be turned into one that resumes by itself:
    // `paused` is read outside this lock before the claim, so the 301st claim can land right after "Pausar".
    private fun isPausedByOtherReason(): Boolean =
        preferences.getBoolean("paused", false) && !preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false)

    /**
     * Libera, se já vencida, a pausa global por limite da hora sob [operationalLock].
     * Chame apenas FORA de transações SQLite (faz `.commit()` em `robot_watch` e `messaging_safety`).
     */
    internal fun releaseExpiredHourlyLimitPauseIfNeeded() {
        synchronized(operationalLock) {
            releaseExpiredHourlyLimitPauseLocked()
        }
    }

    private fun releaseExpiredHourlyLimitPauseLocked() {
        // Only a pause this version marked as hourly-limit is released by itself. A 0.5.x install paused with
        // just the diagnostic text may be a manual or safety pause the owner made afterwards (Opus review 17/12).
        if (!preferences.getBoolean("paused", false) || !preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false)) return
        if (isPausedForFailures()) return
        val currentTime = now()
        val storedResumeAt = preferences.getLong(KEY_HOURLY_LIMIT_RESUME_AT, -1L)
        val windowStart = preferences.getLong(KEY_HOUR_WINDOW, -1L)
        val resumeAt = when {
            storedResumeAt >= 0L -> storedResumeAt
            windowStart >= 0L -> addClamped(windowStart, HOUR_WINDOW_MS)
            else -> return
        }
        // Relógio que andou para trás (data adiantada acertada pela rede): uma pausa que foi marcada com o relógio
        // adiantado ficaria presa pelo tamanho inteiro do recuo, horas ou dias, depois de o aviso já ter sumido. Nunca
        // se marca "volta em" mais longe que a janela de 1 h; mais que isso (com folga para ajuste pequeno) só vem de recuo.
        val clockWentBack = resumeAt - currentTime > HOUR_WINDOW_MS + CLOCK_BACK_SLACK_MS
        if (currentTime < resumeAt && !clockWentBack) return
        // A janela de cegueira nunca cobre o tempo em que o limite por hora pausava. Sem a barreira, a próxima reconexão (dentro de
        // 60 min da queda anterior) juntaria a janela velha com a nova e o início voltaria por cima da pausa, respondendo o que
        // chegou enquanto o limite tinha o robô parado. (Esta liberação grava as preferências direto, sem passar pelo setter de
        // `paused`, que é quem limpa a janela quando a dona despausa.)
        // A barreira e o sinal de vida vão ANTES de `paused = false`, num commit só (caça K2b): um processo que morre entre as duas
        // gravações deixa o robô pausado e a liberação roda de novo, sem mudar nada que já gravou. Na ordem inversa o `paused = false`
        // chegava ao disco sozinho e o processo novo nunca mais liberava: a janela abria do sinal de vida antigo, DENTRO da pausa.
        // Sem gravar a barreira não se solta o robô (o disco que recusa aqui recusaria `paused` também): tenta de novo na próxima leitura.
        // Com o relógio recuado, resumeAt está no futuro distante: gravar isso como "vivo até lá" cobriria dias de cegueira.
        val releasedAt = if (clockWentBack) currentTime else resumeAt
        // A janela de uma queda ANTERIOR à pausa não se apaga (ela pode estar sendo atendida, com o ouvinte conectado: uma pausa
        // curta não pode recusar por idade os chats dela). O que se impede é uma queda nova juntar-se a ela por cima da pausa.
        val watchSaved = try {
            RobotWatchState(appContext, now = now).markPauseReleasedAndAlive(releasedAt, clockNow = currentTime)
        } catch (_: RuntimeException) {
            false
        }
        if (!watchSaved) return
        check(
            preferences.edit()
                .putBoolean("paused", false)
                .remove(KEY_HOURLY_LIMIT_PAUSED)
                .remove(KEY_HOURLY_LIMIT_RESUME_AT)
                .remove(KEY_HOUR_COUNT)
                .remove(KEY_HOUR_WINDOW)
                .putString("diagnostic", HOURLY_LIMIT_RECOVERED_DIAGNOSTIC)
                .putLong("diagnostic_at", currentTime)
                .putString(KEY_ALERT_SIGNAL, SIGNAL_CLEAR)
                .commit(),
        )
    }

    private fun computeHourlyLimitResumeAt(clockNow: Long, claimNow: Long? = null): Long {
        val windowStart = preferences.getLong(KEY_HOUR_WINDOW, -1L)
        if (windowStart >= 0L && clockNow >= windowStart && clockNow - windowStart < HOUR_WINDOW_MS) {
            return addClamped(windowStart, HOUR_WINDOW_MS)
        }
        if (claimNow != null && windowStart >= 0L && claimNow >= windowStart && claimNow - windowStart < HOUR_WINDOW_MS) {
            val remainingMs = HOUR_WINDOW_MS - (claimNow - windowStart)
            return addClamped(clockNow, remainingMs)
        }
        return addClamped(clockNow, HOUR_WINDOW_MS)
    }

    private fun addClamped(base: Long, delta: Long): Long =
        if (base > Long.MAX_VALUE - delta) Long.MAX_VALUE else base + delta

    private fun isPausedForGlobalHourlyLimit(): Boolean =
        preferences.getBoolean("paused", false) &&
            (preferences.getBoolean(KEY_HOURLY_LIMIT_PAUSED, false) ||
                // Installs paused by the hourly limit before 0.5.2 have only the diagnostic text.
                (!preferences.contains(KEY_HOURLY_LIMIT_PAUSED) &&
                    preferences.getString("diagnostic", null) == HOURLY_LIMIT_DIAGNOSTIC))

    private fun isPausedForFailures(): Boolean =
        preferences.getBoolean("paused", false) &&
            (preferences.getBoolean(KEY_FAILURE_PAUSED, false) ||
                preferences.getInt("op_failures", 0) >= 3)

    companion object {
        @Volatile private var connected = false
        private val operationalLock = Any()
        private const val KEY_HOURLY_LIMIT_PAUSED = "op_hourly_limit_paused"
        private const val KEY_HOURLY_LIMIT_RESUME_AT = "op_hourly_limit_resume_at"
        private const val KEY_FAILURE_PAUSED = "op_failure_paused"
        private const val KEY_ALERT_SIGNAL = "op_alert_signal"
        /** Pausa de [pauseForSafety]. Separada de [KEY_FAILURE_PAUSED], que também segura o texto do diagnóstico das 3 falhas. */
        private const val KEY_SAFETY_STOPPED = "op_safety_stopped"
        /** Marca "esta pausa e a da manutencao" (restaurar/apagar): qualquer outra escrita de `paused` a apaga. */
        private const val KEY_MAINTENANCE_PAUSE = "op_maintenance_pause"
        private const val KEY_MAINTENANCE_WAS_RUNNING = "op_maintenance_was_running"
        private const val SIGNAL_CLEAR = "clear"
        private const val SIGNAL_FAILURES = "failures"
        private const val SIGNAL_HOURLY_PREFIX = "hourly:"
        private const val TAG = "MessagingSettings"
        private const val KEY_DISMISSED_CONFIRMATIONS = "op_dismissed_confirmations"
        internal const val DISMISSED_ENCRYPTED_PREFIX = "enc1:"
        private val DEFAULT_SECRET_BOX = AndroidKeyStoreSecretBox(
            keyAlias = "salao_dismissed_confirmations_v1",
            aad = "op_dismissed_confirmations",
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar avisos de confirmação",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar avisos",
        )
        private const val KEY_UNNAMED_WARNING_IDS = "op_unnamed_warning_ids"
        private const val KEY_UNNAMED_WARNING_AT = "op_unnamed_warning_at"
        private const val KEY_WARNED_CONFIRMATION_OUTBOX_IDS = "op_warned_confirmation_outbox_ids"
        internal const val MAX_DISMISSED_CONFIRMATION_WARNINGS = 5
        internal const val DISMISSED_WARNING_TTL_MS = 7L * 86_400_000L
        private const val MAX_WARNED_CONFIRMATION_OUTBOX_IDS = 64
        internal const val FAILURE_PAUSE_DIAGNOSTIC =
            "Automação pausada após três falhas. Confira notificações e conversas."
        internal const val UNSENT_CONFIRMATION_DIAGNOSTIC =
            "Há confirmação que não pôde ser enviada; confira os avisos do robô"
        private const val KEY_HOUR_WINDOW = "op_hour_window"
        private const val KEY_HOUR_COUNT = "op_hour_count"
        private const val KEY_CHAT_MIN_WINDOW_PREFIX = "op_window_"
        private const val KEY_CHAT_MIN_COUNT_PREFIX = "op_count_"
        private const val KEY_CHAT_HOUR_WINDOW_PREFIX = "op_chat_hour_window_"
        private const val KEY_CHAT_HOUR_COUNT_PREFIX = "op_chat_hour_count_"
        private const val KEY_CHAT_GEN_PREFIX = "op_chat_gen_"
        private const val KEY_CHAT_PAUSE_REASON_PREFIX = "op_chat_pause_reason_"
        internal const val MAX_HOURLY_REPLIES = 300
        internal const val MAX_CONVERSATION_MINUTE_REPLIES = 12
        /**
         * Marcar gasta 8 respostas, remarcar 7, e cada "Ver mais" ou "Voltar" mais uma: quem marca dois horários e remarca passa de 30.
         * Não pode ir a 60: numa hora cheia (30 clientes marcando) um robô de ausência levaria o total a [MAX_HOURLY_REPLIES], que para todos.
         */
        internal const val MAX_CONVERSATION_HOURLY_REPLIES = 45
        internal const val MINUTE_WINDOW_MS = 60_000L
        internal const val HOUR_WINDOW_MS = 3_600_000L
        /** Folga para ajuste pequeno do relógio (rede) antes de tratar o recuo como "data errada acertada". */
        private const val CLOCK_BACK_SLACK_MS = 10 * 60_000L
        internal const val HOURLY_LIMIT_DIAGNOSTIC = "Muitas respostas em pouco tempo; robô pausado por segurança."
        internal const val HOURLY_LIMIT_RECOVERED_DIAGNOSTIC = "Limite da hora terminou; robô voltou a responder."
        internal const val CONVERSATION_MINUTE_PAUSE_REASON =
            "Conversa pausada por excesso de mensagens em 1 minuto; demais clientes seguem normalmente."
        internal const val CONVERSATION_HOURLY_PAUSE_REASON =
            "Conversa pausada por excesso de respostas na última hora; demais clientes seguem normalmente."
        internal const val RATE_LIMIT_UNAVAILABLE_REASON = "Limite de envio atingido nesta conversa."

        internal fun isQuotaUnavailable(result: SendResult): Boolean =
            result is SendResult.Unavailable && result.reason in QUOTA_UNAVAILABLE_REASONS

        internal fun isRaceUnavailable(result: SendResult): Boolean =
            result is SendResult.Unavailable && result.reason in RACE_UNAVAILABLE_REASONS

        private val QUOTA_UNAVAILABLE_REASONS = setOf(
            HOURLY_LIMIT_DIAGNOSTIC,
            CONVERSATION_MINUTE_PAUSE_REASON,
            CONVERSATION_HOURLY_PAUSE_REASON,
            RATE_LIMIT_UNAVAILABLE_REASON,
        )

        private val RACE_UNAVAILABLE_REASONS = setOf(
            "Notificação substituída",
            "Notificação atualizada",
            "Notificação indisponível",
            "Evento fora do prazo",
            "Evento indisponível",
            "Automação pausada",
            "Vínculo ou autorização alterados",
            "Conversa não vinculada",
        )
    }
}

class TestReplyProcessor(
    private val settings: MessagingSettings,
    private val adapter: MessagingAdapter,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun process(message: IncomingMessage) {
        onBeforeLockForTest?.invoke()
        processing.withLock {
            if (settings.paused || !settings.testRepliesEnabled) {
                settings.diagnostic("Evento observado; respostas de teste desativadas.")
                return@withLock
            }
            val currentTime = now()
            if (currentTime < message.timestamp || currentTime - message.timestamp > 300_000) {
                settings.diagnostic("Evento antigo ou data inválida; resposta ignorada.")
                return@withLock
            }
            if (!isTestCommand(message.body)) {
                settings.diagnostic("Evento observado; não é o comando de teste.")
                return@withLock
            }
            if (!settings.claim(message, currentTime)) {
                settings.diagnostic("Evento duplicado ou limitado; nenhuma resposta enviada.")
                return@withLock
            }
            if (settings.paused || !settings.testRepliesEnabled) return@withLock
            settings.recordResult(adapter.send(message.conversationId, REPLY))
        }
    }
    companion object {
        private val processing = Mutex()
        /** Costura de teste: executada imediatamente antes de adquirir [processing]. */
        @Volatile internal var onBeforeLockForTest: (() -> Unit)? = null
        private val TEST_COMMANDS = setOf("teste salão em dia", "teste salao em dia")
        private val TEST_COMMAND_SPACES = Regex("[\\s\\u00A0\\u2007\\u202F]+")
        private const val TEST_COMMAND_EDGE_TRIM = "*_~`!?., "
        internal fun isTestCommand(value: CharSequence?): Boolean {
            if (value == null) return false
            val normalized = Normalizer.normalize(
                stripIgnoredNameProbeCodePoints(value.toString()),
                Normalizer.Form.NFC,
            )
                .replace(TEST_COMMAND_SPACES, " ")
                .trim { it in TEST_COMMAND_EDGE_TRIM }
                .lowercase(Locale.ROOT)
            return normalized in TEST_COMMANDS
        }
        const val REPLY = "Salão em Dia: resposta de teste recebida. Nenhum agendamento foi criado."
    }
}

private const val MAX_OWNER_DISPLAY_NAME_CHARS = 120

/**
 * Sanitiza um nome de cliente para exibição ao dono (notificações e painel de saúde): remove marcas
 * invisíveis/bidi e controles C0/DEL/C1, normaliza espaços/quebras de linha (inclusive `\u0085`),
 * valida via [isReadableDisplayName] (rejeita vazios, textos sem conteúdo visível como ZWJ, seletores
 * de variação ou fillers invisíveis e códigos técnicos `wa:...`, inclusive mascarados) e limita a
 * 120 chars sem partir emoji.
 */
internal fun sanitizeClientDisplayNameOrNull(raw: String?): String? {
    if (raw == null) return null
    val cleaned = contactDisplayName(raw)
    if (!isReadableDisplayName(cleaned)) return null
    val truncated = safeTake(cleaned, MAX_OWNER_DISPLAY_NAME_CHARS)
        .trimEnd { it.isWhitespace() || Character.isSpaceChar(it) }
    return truncated.takeIf(::isReadableDisplayName)
}

internal fun unsentConfirmationWarningMessage(clientName: String?): String {
    val resolved = sanitizeClientDisplayNameOrNull(clientName) ?: "cliente"
    return "A resposta para $resolved já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
}

private val SECRET_STORE_BUSY_WAITS_MS = longArrayOf(100L, 300L, 800L)

/** Espera curta (até 1,2 s), fora das travas das preferências, enquanto o cofre do aparelho responde "ocupado". Desiste depois de 3 esperas. */
internal suspend fun waitWhileSecretStoreBusy(isBusy: () -> Boolean) {
    for (waitMs in SECRET_STORE_BUSY_WAITS_MS) {
        if (!isBusy()) return
        delay(waitMs)
    }
}

internal suspend fun recordUnsentConfirmationWarning(
    db: AppDatabase,
    settings: MessagingSettings,
    clientId: String?,
    confirmations: List<OutboxEntity>,
) {
    if (confirmations.isEmpty()) return
    withContext(NonCancellable) {
        try {
            val ids = confirmations.map { it.id }.distinct()
            if (ids.all { settings.isConfirmationWarningRecorded(it) }) return@withContext
            val clientName = clientId?.takeIf { it.isNotBlank() }?.let { db.dao().client(it)?.name }
            waitWhileSecretStoreBusy { settings.dismissedWarningsTemporarilyUnavailable() }
            settings.recordUnsentConfirmationWarningIfNew(clientName, ids)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A gravação no banco já valeu; falha ao registrar o aviso não pode fazer a ação parecer falhada.
            Log.w("MessagingSettings", "não consegui registrar aviso de confirmação não enviada: ${error.javaClass.simpleName}")
        }
    }
}
