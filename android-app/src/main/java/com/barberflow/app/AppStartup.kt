package com.barberflow.app

import android.Manifest
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.WhatsAppNotificationService
import kotlinx.coroutines.CancellationException

/**
 * Post-boot and post-force-stop recovery, run once per app entry.
 * MIUI unbinds the notification listener silently; without a rebind the automation stays mute
 * with no visible reason. The activation code is local and offline: nothing here touches the network.
 */
internal object AppStartup {
    internal const val RESUME_REBIND_COOLDOWN_MS = 2_000L
    private val rebindLock = Any()

    @Volatile
    internal var listenerRebinder: (Context) -> Unit = ::performRebindListener

    /** Costura de teste para observar chamadas a `NotificationListenerService.requestRebind`. */
    @Volatile
    internal var requestRebindRequester: (ComponentName) -> Unit = { componentName ->
        NotificationListenerService.requestRebind(componentName)
    }

    /** Costura de teste para simular retornos e falhas de `Settings.Secure.putString`. */
    @Volatile
    internal var secureSettingWriter: (ContentResolver, String, String) -> Boolean = { resolver, name, value ->
        Settings.Secure.putString(resolver, name, value)
    }

    /** Costura de teste/distribuição: na versão Play `WRITE_SECURE_SETTINGS` é removida do manifesto. */
    @Volatile
    internal var playDistribution: () -> Boolean = { BuildConfig.PLAY_DISTRIBUTION }

    /** Costura de teste: relógio monotônico usado para coalescer religamentos de ON_RESUME. */
    @Volatile
    internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    private var lastResumeRebindElapsedMs: Long? = null

    internal fun resetForTest() {
        synchronized(rebindLock) {
            listenerRebinder = ::performRebindListener
            requestRebindRequester = { componentName ->
                NotificationListenerService.requestRebind(componentName)
            }
            secureSettingWriter = { resolver, name, value ->
                Settings.Secure.putString(resolver, name, value)
            }
            playDistribution = { BuildConfig.PLAY_DISTRIBUTION }
            elapsedClock = SystemClock::elapsedRealtime
            lastResumeRebindElapsedMs = null
        }
    }

    /** Remove-then-readd values: two distinct writes force the system to observe a change. */
    fun listenerToggleValues(current: String, component: String): Pair<String, String> {
        val trimmedComponent = component.trim()
        val target = expandComponent(trimmedComponent)
        val seen = LinkedHashSet<String>()
        val others = buildList {
            for (raw in current.split(':')) {
                val entry = raw.trim()
                if (entry.isEmpty()) continue
                val expanded = expandComponent(entry)
                if (expanded == target) continue
                if (seen.add(expanded)) add(entry)
            }
        }
        return others.joinToString(":") to (others + trimmedComponent).joinToString(":")
    }

    /** O acesso às notificações é decisão do barbeiro: só alterna se o componente já está liberado. */
    fun shouldToggleListener(current: String, component: String): Boolean {
        val target = expandComponent(component.trim())
        return current.split(':').any { it.isNotBlank() && expandComponent(it.trim()) == target }
    }

    /** "pacote/.Classe" e "pacote/pacote.Classe" são o mesmo componente. */
    private fun expandComponent(flat: String): String {
        val trimmed = flat.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0) return trimmed
        val pkg = trimmed.substring(0, slash)
        val cls = trimmed.substring(slash + 1)
        return if (cls.startsWith(".")) "$pkg/$pkg$cls" else trimmed
    }

    fun rebindListener(context: Context) {
        listenerRebinder(context)
    }

    internal fun performRebindListener(context: Context) {
        synchronized(rebindLock) {
            // O ouvinte pode ter reconectado em outra thread desde a checagem de quem chamou.
            if (MessagingSettings(context).listenerConnected) return
            val componentName = ComponentName(context, WhatsAppNotificationService::class.java)
            val component = componentName.flattenToString()
            try {
                requestRebindRequester(componentName)
            } catch (error: RuntimeException) {
                Log.w("AppStartup", "requestRebind falhou: ${error.javaClass.simpleName}")
            }
            if (!playDistribution()) {
                try {
                    if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
                        val resolver = context.contentResolver
                        val current = Settings.Secure.getString(resolver, "enabled_notification_listeners") ?: ""
                        // Só religa o que o barbeiro já liberou: se ele desligou (ou nunca ligou) o acesso, abrir o app não liga.
                        // E só se ele continua desconectado: o Android pode tê-lo religado durante o requestRebind acima, e
                        // alternar a configuração derrubaria uma conexão saudável (e o aviso de "permissão" sairia falso).
                        if (shouldToggleListener(current, component) && !MessagingSettings(context).listenerConnected) {
                            val (without, withSelf) = listenerToggleValues(current, component)
                            val removed = secureSettingWriter(resolver, "enabled_notification_listeners", without)
                            if (removed) {
                                var readded = false
                                var cancelledToRethrow: CancellationException? = null
                                try {
                                    readded = secureSettingWriter(resolver, "enabled_notification_listeners", withSelf)
                                } catch (cancelled: CancellationException) {
                                    cancelledToRethrow = cancelled
                                } catch (error: RuntimeException) {
                                    Log.w("AppStartup", "re-adição do listener falhou: ${error.javaClass.simpleName}")
                                }
                                if (!readded) {
                                    try {
                                        val rolledBack = secureSettingWriter(resolver, "enabled_notification_listeners", current)
                                        if (!rolledBack) {
                                            Log.w("AppStartup", "rollback do listener retornou false")
                                        }
                                    } catch (rollbackCancelled: CancellationException) {
                                        val previousCancelled = cancelledToRethrow
                                        if (previousCancelled != null) {
                                            if (previousCancelled !== rollbackCancelled) {
                                                previousCancelled.addSuppressed(rollbackCancelled)
                                            }
                                        } else {
                                            cancelledToRethrow = rollbackCancelled
                                        }
                                    } catch (rollbackError: RuntimeException) {
                                        Log.w("AppStartup", "rollback do listener falhou: ${rollbackError.javaClass.simpleName}")
                                    }
                                }
                                cancelledToRethrow?.let { throw it }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RuntimeException) {
                    Log.w("AppStartup", "toggle do listener falhou: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    fun shouldRebindOnResume(context: Context): Boolean {
        if (MessagingSettings(context).listenerConnected) return false
        return try {
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        } catch (_: RuntimeException) {
            false
        }
    }

    fun rebindListenerIfDisconnected(context: Context): Boolean = synchronized(rebindLock) {
        if (!shouldRebindOnResume(context)) return@synchronized false
        val nowElapsed = elapsedClock()
        val lastElapsed = lastResumeRebindElapsedMs
        if (lastElapsed != null && nowElapsed >= lastElapsed && nowElapsed - lastElapsed < RESUME_REBIND_COOLDOWN_MS) {
            return@synchronized false
        }
        rebindListener(context)
        lastResumeRebindElapsedMs = elapsedClock()
        true
    }

    /**
     * Only rebinds the listener when it is currently disconnected; rotating the screen with a
     * healthy listener must never toggle secure settings and drop the active connection.
     */
    fun recover(context: Context) {
        // A conferência e o religamento na mesma trava: dois "recover" ao mesmo tempo (vigia e abertura do app) não
        // religam duas vezes, e quem entra depois enxerga a conexão que o primeiro conseguiu.
        synchronized(rebindLock) {
            if (!MessagingSettings(context).listenerConnected) {
                rebindListener(context)
            }
        }
    }
}
