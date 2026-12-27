package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.isReminderHour
import com.barberflow.app.activation.isTrialEndingSoon
import com.barberflow.app.activation.trialReminderTitle
import java.time.Instant
import java.time.ZoneId

/**
 * O lembrete único "Seu teste grátis termina <dia>" (desenho 19/12/2026, emenda 9).
 *
 * - Disparado pela rodada do vigia ([RobotWatchdog]); a tela nunca o dispara.
 * - ID PRÓPRIO ([NOTIFICATION_ID]); o espaço do 7101 é do aviso de parada do robô e nunca é usado aqui. O canal é o
 *   que já toca para a dona ([RobotAlerts.CHANNEL_PARADO]).
 * - No máximo UM por teste: "já avisei" guardado por `licenseId`, em arquivo de preferências próprio. Um teste
 *   prorrogado é outra licença e tem o seu único lembrete.
 * - Só marca como avisado DEPOIS de entregar: sem permissão, canal desligado ou erro do sistema não gastam o aviso.
 * - Texto fixo, sem dado de cliente. Nunca lança.
 */
internal class TrialReminder(
    context: Context,
    /** Fuso do negócio, lido só quando o aviso vai mesmo sair. */
    private val zone: () -> ZoneId = { ZoneId.of("America/Sao_Paulo") },
    /** Costura de teste: troca a entrega ao sistema (para simular `SecurityException`). */
    private val notifier: ((Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context
    private val preferences = this.context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    /** `true` só quando o aviso foi entregue de verdade agora. */
    fun notifyIfDue(
        view: ActivationView,
        now: Instant,
        stillValid: () -> Boolean = { true },
    ): Boolean {
        return try {
            if (!view.trialActive) return false
            if (view.clockJumpPending) return false
            val endsAt = view.trialExpiresAt ?: return false
            val licenseId = view.trialLicenseId?.toString() ?: return false
            if (!isTrialEndingSoon(endsAt, now)) return false
            if (preferences.getString(KEY_NOTIFIED_LICENSE, null) == licenseId) return false
            if (!stillValid()) return false
            // Fuso resolvido fora de LOCK (pode abrir o Room e acionar BancoDanificado.guardar -> cancel()).
            val resolvedZone = zone()
            // O canal toca alto: de madrugada espera a próxima rodada depois das 9h (revisão Opus 19/12).
            if (!isReminderHour(now, resolvedZone)) return false
            if (!RobotAlerts.canPost(context)) return false
            synchronized(LOCK) {
                if (preferences.getString(KEY_NOTIFIED_LICENSE, null) == licenseId) return@synchronized false
                if (!RobotAlerts.canPost(context)) return@synchronized false
                RobotAlerts(context).ensureChannels()
                if (RobotAlerts.isChannelBlocked(context, RobotAlerts.CHANNEL_PARADO)) return@synchronized false
                // Revalida após consultar fuso e canais: a licença pode ter mudado sem esperar esta trava.
                if (!stillValid()) return@synchronized false
                deliver(build(endsAt, resolvedZone))
                // Só grava depois de entregar: uma falha do sistema não deixa o teste sem o seu único lembrete.
                preferences.edit().putString(KEY_NOTIFIED_LICENSE, licenseId).commit()
                true
            }
        } catch (error: Exception) {
            Log.w(TAG, "lembrete do fim do teste grátis não saiu: ${error.javaClass.simpleName}")
            false
        }
    }

    /** Tira o lembrete da bandeja (o aparelho foi ativado para sempre) e invalida entregas concorrentes em voo. Nunca lança. */
    fun cancel(): Unit = synchronized(LOCK) {
        invalidateLocked()
        cancelLocked()
    }

    /**
     * Tira da bandeja um lembrete gravado para uma licença anterior à ativa agora (ex.: processo morreu
     * entre gravar o teste prorrogado e limpar a bandeja). Não incrementa a geração para não suprimir
     * uma entrega legítima concorrente da licença atual; nunca lança.
     */
    internal fun cancelIfNotFor(activeLicenseId: () -> String?): Unit = synchronized(LOCK) {
        try {
            val notified = preferences.getString(KEY_NOTIFIED_LICENSE, null)
            if (notified != null) {
                val currentId = activeLicenseId()
                if (currentId != null && notified != currentId) {
                    cancelLocked()
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui reconciliar o lembrete do teste grátis: ${error.javaClass.simpleName}")
        }
    }

    private fun cancelLocked() {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar o lembrete do teste grátis: ${error.javaClass.simpleName}")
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

    private fun build(endsAt: Instant, resolvedZone: ZoneId): Notification {
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_ACTIVATION,
            MainActivity.openActivationIntent(context, source = "trial"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, RobotAlerts.CHANNEL_PARADO)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(trialReminderTitle(endsAt, resolvedZone))
            .setContentText(TEXT)
            .setStyle(NotificationCompat.BigTextStyle().bigText(TEXT))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .keepSoundOnAndroid16()
            .build()
    }

    companion object {
        private const val TAG = "TrialReminder"
        private val LOCK = Any()
        private var generation = 0L

        /**
         * Época monotônica em memória para detectar [cancel] concorrente entre a leitura da licença
         * e a postagem sob [LOCK], sem fazer E/S ou adquirir travas da ativação dentro de [LOCK].
         */
        internal fun currentGeneration(): Long = synchronized(LOCK) { generation }

        private fun invalidateLocked() {
            generation++
        }

        /** Livre: 7101 aviso de parada, 7102 robô ligado, 7104 atualização, 7105 pedido de atendimento, 7106 agenda do robô. */
        const val NOTIFICATION_ID = 7109
        private const val REQUEST_OPEN_ACTIVATION = 7109
        internal const val PREFS_FILE = "trial_reminder"
        private const val KEY_NOTIFIED_LICENSE = "notified_license_id"
        const val TEXT = "Para o robô continuar atendendo no WhatsApp, toque aqui e cole o código de ativação."
    }
}
