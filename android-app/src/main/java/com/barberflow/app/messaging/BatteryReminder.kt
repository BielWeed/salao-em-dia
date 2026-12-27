package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R

/**
 * Lembrete discreto (sem som, no máximo 1x a cada 24 h) quando a otimização de bateria ainda não foi liberada.
 */
internal class BatteryReminder(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
    private val notifier: ((Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context

    fun check(ignoringOptimizations: Boolean?) = synchronized(LOCK) {
        try {
            when (ignoringOptimizations) {
                null -> return@synchronized
                true -> {
                    context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
                    return@synchronized
                }
                false -> Unit
            }
            val current = now()
            val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST_REMINDED_AT, Long.MIN_VALUE)
            if (last != Long.MIN_VALUE && current >= last && (current - last) in 0L until INTERVAL_MS) {
                return@synchronized
            }
            if (!RobotAlerts.canPost(context)) return@synchronized
            ensureChannel()
            if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) return@synchronized
            deliver(build())
            persist(prefs.edit().putLong(KEY_LAST_REMINDED_AT, current))
        } catch (error: Exception) {
            Log.w(TAG, "lembrete de bateria não saiu: ${error.javaClass.simpleName}")
        }
    }

    private fun deliver(notification: Notification) {
        val send = notifier
        if (send != null) {
            send(NOTIFICATION_ID, notification)
        } else {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("sem NotificationManager")
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                description = "Lembretes discretos para manter o robô funcionando."
            },
        )
    }

    private fun build(): Notification {
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_BATERIA,
            MainActivity.openBateriaIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(TITLE)
            .setContentText(TEXT)
            .setStyle(NotificationCompat.BigTextStyle().bigText(TEXT))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "BatteryReminder"
        private val LOCK = Any()

        private fun persist(editor: SharedPreferences.Editor) {
            if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else editor.commit()
        }

        /** Tira o lembrete da bandeja (robô desligado, licença acabou, dados apagados). Nunca lança. */
        fun cancel(context: Context) = synchronized(LOCK) {
            try {
                (context.applicationContext ?: context).getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            } catch (error: Exception) {
                Log.w(TAG, "não consegui cancelar o lembrete de bateria: ${error.javaClass.simpleName}")
            }
        }

        /** Tira o lembrete da bandeja e remove o carimbo do último envio (dados apagados ou restaurados). Nunca lança. */
        fun reset(context: Context) = synchronized(LOCK) {
            try {
                val app = context.applicationContext ?: context
                try {
                    app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
                } catch (error: Exception) {
                    Log.w(TAG, "não consegui cancelar o lembrete de bateria: ${error.javaClass.simpleName}")
                }
                persist(
                    app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
                        .edit()
                        .remove(KEY_LAST_REMINDED_AT),
                )
            } catch (error: Exception) {
                Log.w(TAG, "não consegui reiniciar o lembrete de bateria: ${error.javaClass.simpleName}")
            }
        }

        const val CHANNEL_ID = "robo_lembrete"
        const val CHANNEL_NAME = "Lembretes do robô"
        const val NOTIFICATION_ID = 7113
        internal const val REQUEST_OPEN_BATERIA = 7114
        internal const val PREFS_FILE = "battery_reminder"
        private const val KEY_LAST_REMINDED_AT = "last_reminded_at"
        const val INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val TITLE = "Bateria ainda pode parar o robô"
        const val TEXT = "Toque e libere a bateria para o robô não parar de responder."
    }
}
