package com.barberflow.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.barberflow.app.messaging.WhatsAppNotificationService

/**
 * Post-boot and post-force-stop recovery, run once per app entry.
 * MIUI unbinds the notification listener silently; without a rebind the automation stays mute
 * with no visible reason. The activation code is local and offline: nothing here touches the network.
 */
internal object AppStartup {
    /** Remove-then-readd values: two distinct writes force the system to observe a change. */
    fun listenerToggleValues(current: String, component: String): Pair<String, String> {
        val others = current.split(':').filter { it.isNotBlank() && it != component }.distinct()
        return others.joinToString(":") to (others + component).joinToString(":")
    }

    /** O acesso às notificações é decisão do barbeiro: só alterna se o componente já está liberado. */
    fun shouldToggleListener(current: String, component: String): Boolean {
        val target = expandComponent(component)
        return current.split(':').any { it.isNotBlank() && expandComponent(it.trim()) == target }
    }

    /** "pacote/.Classe" e "pacote/pacote.Classe" são o mesmo componente. */
    private fun expandComponent(flat: String): String {
        val slash = flat.indexOf('/')
        if (slash <= 0) return flat
        val pkg = flat.substring(0, slash)
        val cls = flat.substring(slash + 1)
        return if (cls.startsWith(".")) "$pkg/$pkg$cls" else flat
    }

    fun rebindListener(context: Context) {
        val component = ComponentName(context, WhatsAppNotificationService::class.java).flattenToString()
        try {
            NotificationListenerService.requestRebind(ComponentName(context, WhatsAppNotificationService::class.java))
        } catch (_: RuntimeException) { }
        try {
            if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
                val resolver = context.contentResolver
                val current = Settings.Secure.getString(resolver, "enabled_notification_listeners") ?: ""
                // Só religa o que o barbeiro já liberou: se ele desligou (ou nunca ligou) o acesso, abrir o app não liga.
                if (shouldToggleListener(current, component)) {
                    val (without, withSelf) = listenerToggleValues(current, component)
                    Settings.Secure.putString(resolver, "enabled_notification_listeners", without)
                    Settings.Secure.putString(resolver, "enabled_notification_listeners", withSelf)
                }
            }
        } catch (_: RuntimeException) { }
    }

    /** Only rebinds the listener; whether the robot may run is decided by the activation gate. */
    fun recover(context: Context) {
        rebindListener(context)
    }
}
