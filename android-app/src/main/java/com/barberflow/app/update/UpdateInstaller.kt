package com.barberflow.app.update

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/** Estado mínimo persistido da sessão ativa do `PackageInstaller` para sobreviver à morte do processo. */
internal data class PendingInstallSession(
    val sessionId: Int,
    val update: VerifiedUpdate,
    val createdAtMs: Long,
)

/**
 * Persiste `activeSessionId`, os metadados da atualização ativa e o instante de criação no mesmo arquivo
 * de preferências do atualizador. Usa `commit()` para garantir gravação antes de `session.commit()`.
 */
internal object ActiveInstallSessionStore {
    internal const val KEY_SESSION_ID: String = "active_install_session_id"
    internal const val KEY_VERSION_CODE: String = "active_install_version_code"
    internal const val KEY_VERSION_NAME: String = "active_install_version_name"
    internal const val KEY_DOWNLOAD_URL: String = "active_install_download_url"
    internal const val KEY_SHA256: String = "active_install_sha256"
    internal const val KEY_EXPIRES_AT: String = "active_install_expires_at"
    internal const val KEY_CREATED_AT_MS: String = "active_install_created_at_ms"

    private val VERSION_NAME_REGEX = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}")
    private val SHA256_REGEX = Regex("[a-f0-9]{64}")

    private fun prefs(context: Context) =
        (context.applicationContext ?: context)
            .getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)

    fun save(context: Context, sessionId: Int, update: VerifiedUpdate, createdAtMs: Long) {
        if (sessionId < 0 ||
            update.versionCode <= 0 ||
            update.expiresAt <= 0L ||
            createdAtMs <= 0L ||
            !VERSION_NAME_REGEX.matches(update.versionName) ||
            !SHA256_REGEX.matches(update.sha256) ||
            runCatching { UpdateConfiguration.secureUri(update.downloadUrl) }.isFailure
        ) {
            clear(context)
            return
        }
        prefs(context).edit()
            .putInt(KEY_SESSION_ID, sessionId)
            .putInt(KEY_VERSION_CODE, update.versionCode)
            .putString(KEY_VERSION_NAME, update.versionName)
            .putString(KEY_DOWNLOAD_URL, update.downloadUrl)
            .putString(KEY_SHA256, update.sha256)
            .putLong(KEY_EXPIRES_AT, update.expiresAt)
            .putLong(KEY_CREATED_AT_MS, createdAtMs)
            .commit()
    }

    fun read(context: Context): PendingInstallSession? {
        val p = prefs(context)
        val sessionId = p.getInt(KEY_SESSION_ID, -1)
        val versionCode = p.getInt(KEY_VERSION_CODE, -1)
        val versionName = p.getString(KEY_VERSION_NAME, null) ?: return null
        val downloadUrl = p.getString(KEY_DOWNLOAD_URL, null) ?: return null
        val sha256 = p.getString(KEY_SHA256, null) ?: return null
        val expiresAt = p.getLong(KEY_EXPIRES_AT, -1L)
        val createdAtMs = p.getLong(KEY_CREATED_AT_MS, 0L)
        if (sessionId < 0 || versionCode <= 0 || expiresAt <= 0L || createdAtMs <= 0L) return null
        if (!VERSION_NAME_REGEX.matches(versionName) || !SHA256_REGEX.matches(sha256)) return null
        if (runCatching { UpdateConfiguration.secureUri(downloadUrl) }.isFailure) return null
        return PendingInstallSession(
            sessionId = sessionId,
            update = VerifiedUpdate(
                versionCode = versionCode,
                versionName = versionName,
                downloadUrl = downloadUrl,
                sha256 = sha256,
                expiresAt = expiresAt,
            ),
            createdAtMs = createdAtMs,
        )
    }

    fun clear(context: Context) {
        val p = prefs(context)
        if (!p.contains(KEY_SESSION_ID) &&
            !p.contains(KEY_VERSION_CODE) &&
            !p.contains(KEY_VERSION_NAME) &&
            !p.contains(KEY_DOWNLOAD_URL) &&
            !p.contains(KEY_SHA256) &&
            !p.contains(KEY_EXPIRES_AT) &&
            !p.contains(KEY_CREATED_AT_MS)
        ) {
            return
        }
        p.edit()
            .remove(KEY_SESSION_ID)
            .remove(KEY_VERSION_CODE)
            .remove(KEY_VERSION_NAME)
            .remove(KEY_DOWNLOAD_URL)
            .remove(KEY_SHA256)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_CREATED_AT_MS)
            .commit()
    }
}

/** Resultado assíncrono entregue pelo Android ao [UpdateInstallReceiver] após o commit da sessão. */
sealed interface InstallCallbackEvent {
    val sessionId: Int

    data class PendingUserAction(
        override val sessionId: Int,
        val confirmIntent: Intent? = null,
        val launchedFromReceiver: Boolean = false,
        val attemptedReceiverLaunch: Boolean = launchedFromReceiver,
    ) : InstallCallbackEvent

    data class Succeeded(override val sessionId: Int) : InstallCallbackEvent
    data class Failed(override val sessionId: Int, val reason: UpdateFailureReason) : InstallCallbackEvent
}

/**
 * Receiver NÃO exportado (`android:exported="false"` no manifesto) que recebe o resultado do `PackageInstaller`:
 * - `STATUS_PENDING_USER_ACTION`: só tenta abrir o diálogo oficial do Android quando o painel está em primeiro
 *   plano com tela ligada (evita bloqueio BAL silencioso no Android 10–16); caso contrário guarda para o `ON_RESUME`;
 * - sucesso ou falha: entrega o estado para a UI via [UpdateInstaller];
 * - executa fora da main thread via `goAsync()` + [UpdateInstaller.receiverBackground].
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!UpdateRuntime.selfUpdateEnabled()) return
        if (intent == null || intent.action != UpdateInstaller.ACTION_INSTALL_RESULT) return
        val appContext = context.applicationContext ?: context
        val finished = AtomicBoolean(false)
        var pending: PendingResult? = null
        var dispatched = false
        try {
            pending = try {
                goAsync()
            } catch (error: RuntimeException) {
                Log.w("BarberFlow", "update install receiver: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                null
            }
            val pendingResult = pending
            fun finishPending() {
                if (finished.compareAndSet(false, true)) {
                    pendingResult?.finish()
                }
            }
            UpdateInstaller.receiverBackground {
                try {
                    handleReceive(appContext, intent)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("BarberFlow", "update install receiver: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                } finally {
                    finishPending()
                }
            }
            dispatched = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("BarberFlow", "update install receiver: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
        } finally {
            if (!dispatched && finished.compareAndSet(false, true)) {
                pending?.finish()
            }
        }
    }

    private fun handleReceive(context: Context, intent: Intent) {
        UpdateRuntime.rememberAppContext(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = extractConfirmationIntent(intent)
                if (confirmIntent == null) {
                    UpdateInstaller.abandonSession(context, sessionId)
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.Failed(sessionId, UpdateFailureReason.INSTALL_FAILED),
                    )
                    return
                }
                val storedIntent = Intent(confirmIntent)
                val launchEpoch = UpdateRuntime.confirmationLaunchEpochIfAllowed(context)
                if (launchEpoch == null) {
                    // Em segundo plano ou com tela apagada, Android 10–16 bloqueia BAL em silêncio (sem SecurityException);
                    // guardamos o confirmIntent no UpdateRuntime para abrir via Activity no ON_RESUME do painel.
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.PendingUserAction(
                            sessionId = sessionId,
                            confirmIntent = storedIntent,
                            launchedFromReceiver = false,
                            attemptedReceiverLaunch = false,
                        ),
                    )
                    return
                }
                val launchIntent = Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                var missingActivity = false
                var launchSucceeded = false
                try {
                    context.startActivity(launchIntent)
                    launchSucceeded = true
                } catch (_: ActivityNotFoundException) {
                    missingActivity = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                    // Cobre SecurityException (BAL) e RuntimeException de binder (ex.: IllegalStateException /
                    // AndroidRuntimeException) antes do finishPending() no finally de receiverBackground; preserva
                    // confirmIntent para abrir no ON_RESUME.
                }
                val event = when {
                    missingActivity -> {
                        UpdateInstaller.abandonSession(context, sessionId)
                        InstallCallbackEvent.Failed(sessionId, UpdateFailureReason.INSTALL_FAILED)
                    }
                    launchSucceeded -> {
                        // Se o usuário saiu ou apagou a tela entre o check e o retorno de startActivity, o Android
                        // 10–16 pode ter bloqueado BAL em silêncio sem SecurityException; marca para o ON_RESUME.
                        val stillForeground = UpdateRuntime.isConfirmationLaunchEpochCurrent(context, launchEpoch)
                        InstallCallbackEvent.PendingUserAction(
                            sessionId = sessionId,
                            confirmIntent = storedIntent,
                            launchedFromReceiver = stillForeground,
                            attemptedReceiverLaunch = true,
                        )
                    }
                    else -> InstallCallbackEvent.PendingUserAction(
                        sessionId = sessionId,
                        confirmIntent = storedIntent,
                        launchedFromReceiver = false,
                        attemptedReceiverLaunch = false,
                    )
                }
                UpdateInstaller.dispatchInstallEvent(event)
            }

            PackageInstaller.STATUS_SUCCESS -> {
                UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(sessionId))
            }

            else -> {
                UpdateInstaller.dispatchInstallEvent(
                    InstallCallbackEvent.Failed(sessionId, mapPackageInstallerStatusToFailure(status)),
                )
            }
        }
    }

    private fun extractConfirmationIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
}

internal fun mapPackageInstallerStatusToFailure(status: Int): UpdateFailureReason = when {
    status == PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateFailureReason.INSTALL_CANCELLED
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
        status == PackageInstaller.STATUS_FAILURE_TIMEOUT -> UpdateFailureReason.INSTALL_CANCELLED
    status == PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateFailureReason.STORAGE_FULL
    status == PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateFailureReason.INVALID_PACKAGE
    status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> UpdateFailureReason.INSTALL_INCOMPATIBLE
    status == PackageInstaller.STATUS_FAILURE_INVALID -> UpdateFailureReason.INTEGRITY_FAILED
    status == PackageInstaller.STATUS_FAILURE_BLOCKED -> UpdateFailureReason.INSTALL_BLOCKED
    else -> UpdateFailureReason.INSTALL_FAILED
}

private val ALLOCATE_BYTES_OUT_OF_SPACE_REGEX =
    Regex("""\bfailed to allocate -?\d+ because only -?\d+ allocatable\b""", RegexOption.IGNORE_CASE)

/**
 * Reconhece falta de espaço ao criar ou escrever a sessão do PackageInstaller percorrendo o grafo
 * completo `cause` + `suppressed` sem recursão e imune a ciclos. Padrões inequívocos (como
 * `ErrnoException(ENOSPC)`, `Failed to allocate <n> because only <m> allocatable` e
 * `INSTALL_FAILED_INSUFFICIENT_STORAGE`) valem em qualquer `Throwable`; padrões POSIX/genéricos
 * permanecem restritos a `IOException` para evitar falsos positivos.
 */
internal fun isOutOfSpaceError(error: Throwable): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val queue = ArrayDeque<Throwable>()
    visited.add(error)
    queue.addLast(error)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (current is ErrnoException && current.errno == OsConstants.ENOSPC) {
            return true
        }
        val message = current.message
        if (message != null) {
            if (ALLOCATE_BYTES_OUT_OF_SPACE_REGEX.containsMatchIn(message) ||
                message.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE", ignoreCase = true)
            ) {
                return true
            }
            if (current is IOException && (
                    message.contains("ENOSPC", ignoreCase = true) ||
                        message.contains("no space left on device", ignoreCase = true) ||
                        message.contains("not enough space", ignoreCase = true)
                    )
            ) {
                return true
            }
        }
        val cause = current.cause
        if (cause != null && visited.add(cause)) {
            queue.addLast(cause)
        }
        for (suppressed in current.suppressed) {
            if (visited.add(suppressed)) {
                queue.addLast(suppressed)
            }
        }
    }
    return false
}

internal fun classifyInstallException(error: Throwable): UpdateFailureReason =
    if (isOutOfSpaceError(error)) UpdateFailureReason.STORAGE_FULL else UpdateFailureReason.INSTALL_FAILED

/**
 * Instala um APK já conferido usando `PackageInstaller` (`MODE_FULL_INSTALL`),
 * sempre exigindo a tela de confirmação do Android.
 */
object UpdateInstaller {
    internal const val ACTION_INSTALL_RESULT: String = "com.barberflow.app.update.ACTION_INSTALL_RESULT"
    internal const val EXTRA_EXPECTED_VERSION_CODE: String = "com.barberflow.app.update.EXTRA_EXPECTED_VERSION_CODE"

    private const val STREAM_BUFFER_SIZE: Int = 16 * 1024

    private val receiverWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "atualizacao-instalador").apply { isDaemon = true }
    }

    /** Costura de teste: roda na hora. Por padrão, thread daemon própria fora da thread principal. */
    @Volatile
    internal var receiverBackground: (() -> Unit) -> Unit = { task -> receiverWorker.execute(task) }

    @Volatile
    private var eventListener: ((InstallCallbackEvent) -> Unit)? = null

    internal fun setEventListener(listener: ((InstallCallbackEvent) -> Unit)?) {
        eventListener = listener
    }

    internal fun resetForTest() {
        receiverBackground = { task -> receiverWorker.execute(task) }
    }

    internal fun dispatchInstallEvent(event: InstallCallbackEvent) {
        eventListener?.invoke(event)
    }

    fun canRequestPackageInstalls(context: Context): Boolean = try {
        context.packageManager.canRequestPackageInstalls()
    } catch (_: Exception) {
        false
    }

    fun openUnknownSourcesSettings(context: Context): Boolean {
        val packageUri = Uri.parse("package:${context.packageName}")
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        )
        val needsNewTask = !hasActivityContext(context)
        for (intent in intents) {
            if (needsNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // tenta o próximo
            } catch (_: SecurityException) {
                // tenta o próximo
            }
        }
        return false
    }

    internal fun pendingIntentFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    internal fun createCommitIntent(context: Context, expectedVersionCode: Int): Intent {
        val appContext = context.applicationContext ?: context
        return Intent(appContext, UpdateInstallReceiver::class.java).apply {
            action = ACTION_INSTALL_RESULT
            putExtra(EXTRA_EXPECTED_VERSION_CODE, expectedVersionCode)
        }
    }

    internal fun createCommitPendingIntent(
        context: Context,
        sessionId: Int,
        expectedVersionCode: Int,
    ): PendingIntent {
        val appContext = context.applicationContext ?: context
        val intent = Intent(appContext, UpdateInstallReceiver::class.java).apply {
            action = ACTION_INSTALL_RESULT
            putExtra(EXTRA_EXPECTED_VERSION_CODE, expectedVersionCode)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(
            appContext,
            sessionId,
            intent,
            flags,
        )
    }

    fun abandonSession(context: Context, sessionId: Int) {
        if (sessionId < 0) return
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.packageManager.packageInstaller.abandonSession(sessionId)
        }
    }

    internal fun launchConfirmationIntent(context: Context, confirmIntent: Intent): UpdateFailureReason? {
        val intent = Intent(confirmIntent)
        if (!hasActivityContext(context)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            null
        } catch (_: ActivityNotFoundException) {
            UpdateFailureReason.INSTALL_FAILED
        } catch (_: SecurityException) {
            UpdateFailureReason.INSTALL_BLOCKED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            UpdateFailureReason.INSTALL_FAILED
        }
    }

    /**
     * Cria sessão `MODE_FULL_INSTALL`, escreve o APK, sincroniza em disco e faz commit
     * com `PendingIntent` explícito para [UpdateInstallReceiver].
     * Abandona qualquer sessão pendente anterior antes de criar outra.
     */
    @Throws(IOException::class)
    fun install(
        context: Context,
        apkFile: File,
        expectedVersionCode: Int,
        previousSessionId: Int = -1,
        onSessionCreated: (Int) -> Unit = {},
    ): Int = installWithCommitGate(
        context = context,
        apkFile = apkFile,
        expectedVersionCode = expectedVersionCode,
        previousSessionId = previousSessionId,
    ) { sessionId ->
        onSessionCreated(sessionId)
        true
    }

    /**
     * Variante interna de [install] que revalida e registra a sessão atomicamente via [onBeforeCommit]
     * imediatamente antes de `session.commit(...)`. Se [onBeforeCommit] devolver `false`, o commit não
     * é chamado e a sessão staged é abandonada no `finally`.
     */
    @Throws(IOException::class)
    internal fun installWithCommitGate(
        context: Context,
        apkFile: File,
        expectedVersionCode: Int,
        previousSessionId: Int = -1,
        onBeforeCommit: (Int) -> Boolean,
    ): Int {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            throw IOException("APK file missing or empty")
        }
        val appContext = context.applicationContext ?: context
        val packageInstaller = appContext.packageManager.packageInstaller
        abandonPendingSessions(packageInstaller, previousSessionId)
        val sizeBytes = apkFile.length()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(sizeBytes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }

        val sessionId = packageInstaller.createSession(params)
        var committed = false
        try {
            packageInstaller.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite("barberflow-update-$expectedVersionCode.apk", 0L, sizeBytes).use { output ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                        }
                        session.fsync(output)
                    }
                }
                val pendingIntent = createCommitPendingIntent(appContext, sessionId, expectedVersionCode)
                if (!onBeforeCommit(sessionId)) {
                    return -1
                }
                session.commit(pendingIntent.intentSender)
                committed = true
            }
            return sessionId
        } finally {
            if (!committed) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
    }

    private fun abandonPendingSessions(packageInstaller: PackageInstaller, previousSessionId: Int) {
        if (previousSessionId >= 0) {
            runCatching { packageInstaller.abandonSession(previousSessionId) }
        }
        runCatching {
            for (existing in packageInstaller.mySessions) {
                if (existing.sessionId != previousSessionId) {
                    runCatching { packageInstaller.abandonSession(existing.sessionId) }
                }
            }
        }
    }

    private fun hasActivityContext(context: Context): Boolean {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return true
            current = current.baseContext
        }
        return current is Activity
    }
}
