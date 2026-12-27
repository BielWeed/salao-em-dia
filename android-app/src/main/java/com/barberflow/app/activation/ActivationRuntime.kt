package com.barberflow.app.activation

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.barberflow.app.BuildConfig
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

/**
 * Controller único do processo. Construí-lo nunca fala com a rede e `get()` nunca lança: qualquer
 * falha vira um controller travado com `problem` (E8), e a interface continua abrindo.
 */
object ActivationRuntime {
    private const val FILE_NAME = "activation.v1"

    /** Maior instante já visto, só para o teste grátis. Arquivo À PARTE do código: o permanente nunca o lê. */
    internal const val CLOCK_FILE_NAME = "activation-clock.v1"
    /** Lista local de `licenseId` revogados após `deactivate()`, à parte do arquivo de ativação. */
    internal const val REVOKED_FILE_NAME = "activation-revoked.v1"
    private var instance: ActivationController? = null

    @Synchronized fun get(context: Context): ActivationController {
        instance?.let { return it }
        return try {
            val app = context.applicationContext ?: context
            // Só na primeira criação do processo; melhor esforço, nunca lança.
            runCatching { LegacyAccountMigration.cleanUp(app) }
            newController(app, LicenseVerifier(publicKeys())).also { instance = it }
        } catch (_: Exception) {
            // Não guarda: a próxima chamada tenta construir de novo.
            lockedController()
        }
    }

    internal fun newController(
        app: Context,
        verifier: LicenseVerifier,
        acceptReviewCode: Boolean = BuildConfig.PLAY_DISTRIBUTION,
        clock: () -> Instant = Instant::now,
    ): ActivationController {
        // O identificador válido não muda durante o processo, mas null/falha nunca fica guardado.
        val deviceIdCache = NonNullDeviceIdCache { deviceIdOrNull(app) }
        return ActivationController(
            store = LazyActivationStore { FileActivationStore(File(app.noBackupFilesDir, FILE_NAME)) },
            verifier = verifier,
            deviceId = { deviceIdCache.get() },
            clockStore = LazyClockStore { FileActivationClockStore(File(app.noBackupFilesDir, CLOCK_FILE_NAME)) },
            acceptReviewCode = acceptReviewCode,
            uptime = SystemClock::elapsedRealtime,
            revokedStore = LazyRevokedLicenseStore { FileRevokedLicenseStore(File(app.noBackupFilesDir, REVOKED_FILE_NAME)) },
            clock = clock,
            bootCount = { bootCountOrUnavailable(app) },
        )
    }

    @Synchronized internal fun resetForTest() {
        instance = null
    }

    @Synchronized internal fun setForTest(controller: ActivationController) {
        instance = controller
    }

    private fun lockedController() = ActivationController(
        LazyActivationStore { throw ActivationStorageException() },
        LicenseVerifier(emptyMap()),
    ) { null }

    /** Contador de reinicializações (`-1` = indisponível), igual ao critério de `StoppedWithoutWarning`. */
    private fun bootCountOrUnavailable(app: Context): Int = try {
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: Exception) {
        -1
    }

    /** `null` para ANDROID_ID ausente/vazio/genérico (E5), ou qualquer falha ao lê-lo. */
    private fun deviceIdOrNull(app: Context): UUID? = try {
        val androidId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        if (androidId == null) null else DeviceCode.deviceIdFor(androidId, app.packageName)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: Exception) {
        null
    }

    /** Chaves públicas de venda embutidas no APK (`licensing-keys.json`); vazio se algo estiver errado (fail-closed). */
    internal fun publicKeys(raw: String = BuildConfig.LICENSE_KEYS_JSON): Map<String, PublicKey> = try {
        require(raw.length <= 16_384)
        val json = JSONObject(raw)
        require(json.length() in 1..16)
        json.keys().asSequence().associateWith { kid ->
            require(kid.length in 1..128)
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(json.getString(kid))))
        }
    } catch (_: Exception) {
        emptyMap()
    }
}

/** Monta o arquivo só quando usado e tenta de novo se a montagem falhar (nada de falha "grudada"). */
private class LazyActivationStore(private val create: () -> ActivationStore) : ActivationStore {
    @Volatile private var delegate: ActivationStore? = null

    private fun store(): ActivationStore = delegate ?: synchronized(this) {
        delegate ?: create().also { delegate = it }
    }

    override fun read(): String? = store().read()
    override fun write(value: String) = store().write(value)
    override fun clear() = store().clear()
}

/** Igual ao [LazyActivationStore], para o arquivo do relógio: monta só quando usado e tenta de novo se falhar. */
private class LazyClockStore(private val create: () -> ActivationClockStore) : ActivationClockStore {
    @Volatile private var delegate: ActivationClockStore? = null

    private fun store(): ActivationClockStore = delegate ?: synchronized(this) {
        delegate ?: create().also { delegate = it }
    }

    override fun read(): Instant? = store().read()
    override fun write(value: Instant) = store().write(value)
    override fun readPendingJump(): PendingClockJump? = store().readPendingJump()
    override fun writePendingJump(jump: PendingClockJump?) = store().writePendingJump(jump)
}

/** Igual ao [LazyActivationStore], para a lista de licenças revogadas: monta só quando usada e tenta de novo se falhar. */
private class LazyRevokedLicenseStore(private val create: () -> RevokedLicenseStore) : RevokedLicenseStore {
    @Volatile private var delegate: RevokedLicenseStore? = null

    private fun store(): RevokedLicenseStore = delegate ?: synchronized(this) {
        delegate ?: create().also { delegate = it }
    }

    override fun read(): Set<UUID> = store().read()
    override fun add(licenseId: UUID) = store().add(licenseId)
}

/** Guarda o identificador do aparelho só depois de lê-lo com sucesso; `null` é tentado de novo. */
private class NonNullDeviceIdCache(private val read: () -> UUID?) {
    @Volatile private var cached: UUID? = null

    fun get(): UUID? = cached ?: synchronized(this) {
        cached ?: read()?.also { cached = it }
    }
}
