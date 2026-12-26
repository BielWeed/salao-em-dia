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
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Resultado assíncrono entregue pelo Android ao [UpdateInstallReceiver] após o commit da sessão. */
sealed interface InstallCallbackEvent {
    val sessionId: Int

    data class PendingUserAction(
        override val sessionId: Int,
        val confirmIntent: Intent? = null,
        val launchedFromReceiver: Boolean = false,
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
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        fun finishPending() {
            if (finished.compareAndSet(false, true)) {
                pending?.finish()
            }
        }
        try {
            UpdateInstaller.receiverBackground {
                try {
                    handleReceive(appContext, intent)
                } finally {
                    finishPending()
                }
            }
        } catch (error: Throwable) {
            finishPending()
            throw error
        }
    }

    private fun handleReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = extractConfirmationIntent(intent)
                if (confirmIntent == null) {
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.Failed(sessionId, UpdateFailureReason.INSTALL_FAILED),
                    )
                    return
                }
                val storedIntent = Intent(confirmIntent)
                if (!UpdateRuntime.canLaunchConfirmationFromReceiver(context)) {
                    // Em segundo plano ou com tela apagada, Android 10–16 bloqueia BAL em silêncio (sem SecurityException);
                    // guardamos o confirmIntent no UpdateRuntime para abrir via Activity no ON_RESUME do painel.
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.PendingUserAction(
                            sessionId = sessionId,
                            confirmIntent = storedIntent,
                            launchedFromReceiver = false,
                        ),
                    )
                    return
                }
                val launchIntent = Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(launchIntent)
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.PendingUserAction(
                            sessionId = sessionId,
                            confirmIntent = storedIntent,
                            launchedFromReceiver = true,
                        ),
                    )
                } catch (_: ActivityNotFoundException) {
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.Failed(sessionId, UpdateFailureReason.INSTALL_FAILED),
                    )
                } catch (_: SecurityException) {
                    UpdateInstaller.dispatchInstallEvent(
                        InstallCallbackEvent.PendingUserAction(
                            sessionId = sessionId,
                            confirmIntent = storedIntent,
                            launchedFromReceiver = false,
                        ),
                    )
                }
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

/** Reconhece falta de espaço ao criar ou escrever a sessão do PackageInstaller (ErrnoException ENOSPC em qualquer nível da causa). */
internal fun isOutOfSpaceError(error: Throwable): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && visited.add(current)) {
        if (current is ErrnoException && current.errno == OsConstants.ENOSPC) {
            return true
        }
        val message = current.message
        if (current is IOException && message != null && (
                message.contains("ENOSPC", ignoreCase = true) ||
                    message.contains("no space left on device", ignoreCase = true) ||
                    message.contains("not enough space", ignoreCase = true)
                )
        ) {
            return true
        }
        current = current.cause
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
                onSessionCreated(sessionId)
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
