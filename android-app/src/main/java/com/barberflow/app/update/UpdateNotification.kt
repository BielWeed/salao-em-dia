package com.barberflow.app.update

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.keepSoundOnAndroid16

/**
 * Notificação no celular quando sai uma nova versão verificada do app.
 *
 * Regras:
 * - Canal próprio (`versao_nova`, "Atualizações do app", IMPORTANCE_DEFAULT) e ID próprio (7104).
 * - Aparece UMA vez por `versionCode`: não repete nas rodadas seguintes; só volta a avisar se sair versão maior.
 * - O toque abre a [MainActivity] direto na tela de Atualizações (`UpdatePanel`), sem baixar nem instalar sozinha.
 * - Limpa sozinha quando a versão instalada atinge ou passa a versão avisada.
 * - Sem permissão `POST_NOTIFICATIONS`, notificações desligadas ou `SecurityException`: não posta nada e nunca quebra.
 * - Sem nenhum dado de cliente; texto fixo com `VISIBILITY_PUBLIC`.
 */
internal class UpdateNotification(
    context: Context,
    /** Costura de teste: substitui a entrega ao `NotificationManager` (ex.: para simular `SecurityException`). */
    private val notifier: ((Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context
    private val store = SharedPrefsUpdateCheckStore(this.context)

    fun canPost(): Boolean = canPost(context)

    /**
     * Posta a notificação se [update] for mais nova que [installedVersionCode] e que a última versão avisada
     * (ou se o canal fez rollback para uma versão menor ainda maior que a instalada, com carimbo igual ou mais novo
     * que o do aviso anterior, ou se a mesma versão foi retirada por [clearIfWithdrawn] e republicada com carimbo
     * estritamente mais novo que o da retirada e do aviso anterior).
     * [manifestIssuedAt] é o `issuedAt` do manifesto de onde [update] saiu: fica guardado com o aviso para [clearIfWithdrawn] saber
     * se uma leitura posterior do canal é mais nova ou mais velha que ele.
     * Devolve `true` apenas quando a notificação foi efetivamente entregue ao sistema. Nunca lança.
     */
    fun notifyIfNew(
        update: VerifiedUpdate,
        installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
        manifestIssuedAt: Long = ManifestReading.UNKNOWN_ISSUED_AT,
        requireActiveOffer: Boolean = false,
    ): Boolean = UpdateRuntime.withOfferStateLock {
        synchronized(LOCK) {
            try {
                if (update.versionCode <= installedVersionCode) return@synchronized false
                val watermark = store.readMaxManifestIssuedAt()
                if (manifestIssuedAt > ManifestReading.UNKNOWN_ISSUED_AT && manifestIssuedAt < watermark) {
                    return@synchronized false
                }
                if (requireActiveOffer &&
                    !UpdateRuntime.isActiveNonWithdrawnOfferLocked(context, update, manifestIssuedAt)
                ) {
                    return@synchronized false
                }
                if (!canPost()) return@synchronized false
                val noticeState = store.readLastNotifiedState()
                val lastNotified = noticeState.versionCode
                val lastNotifiedIssuedAt = noticeState.manifestIssuedAt
                val lastWithdrawnIssuedAt = noticeState.withdrawnIssuedAt
                val isNewerThanWithdrawn = lastWithdrawnIssuedAt <= ManifestReading.UNKNOWN_ISSUED_AT ||
                    manifestIssuedAt > lastWithdrawnIssuedAt
                val isChannelRollback = update.versionCode < lastNotified &&
                    lastNotifiedIssuedAt > ManifestReading.UNKNOWN_ISSUED_AT &&
                    manifestIssuedAt >= lastNotifiedIssuedAt &&
                    isNewerThanWithdrawn
                val isRepublishedAfterWithdrawal = update.versionCode == lastNotified &&
                    lastNotifiedIssuedAt > ManifestReading.UNKNOWN_ISSUED_AT &&
                    lastWithdrawnIssuedAt > ManifestReading.UNKNOWN_ISSUED_AT &&
                    manifestIssuedAt > lastWithdrawnIssuedAt &&
                    manifestIssuedAt > lastNotifiedIssuedAt
                if (update.versionCode <= lastNotified && !isChannelRollback && !isRepublishedAfterWithdrawal) {
                    return@synchronized false
                }
                ensureChannel()
                // Canal desligado pelo dono: o Android descarta o aviso sem erro. Não marca a versão como avisada, para ela ser
                // avisada se ele religar o canal.
                if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) return@synchronized false
                val notification = buildNotification()
                deliver(notification)
                // Só grava depois de entregar: falha de permissão ou do sistema não queima o aviso da versão.
                store.writeLastNotifiedVersionCode(update.versionCode, manifestIssuedAt)
                true
            } catch (error: Exception) {
                Log.w(TAG, "aviso de nova versão não saiu: ${error.javaClass.simpleName}")
                false
            }
        }
    }

    /** Limpa a notificação quando a versão já instalada é maior ou igual à versão avisada. Nunca lança. */
    fun clearIfInstalled(
        installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
    ): Boolean = synchronized(LOCK) {
        try {
            val noticeState = store.readLastNotifiedState()
            val lastNotified = noticeState.versionCode
            if (lastNotified <= 0 || installedVersionCode < lastNotified) {
                return@synchronized false
            }
            if (noticeState.cleared) {
                return@synchronized false
            }
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            store.markNotificationCleared()
            true
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar o aviso de nova versão: ${error.javaClass.simpleName}")
            false
        }
    }

    /**
     * Ao atualizar o app, o Android apaga todas as notificações do pacote (mesmo com `EXTRA_REPLACING`).
     * Se a versão instalada agora ainda é menor que a última avisada, esquece a marca para o próximo vigia avisar de novo.
     * Nunca lança.
     */
    fun forgetPendingAfterPackageReplaced(
        installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
    ): Boolean = synchronized(LOCK) {
        try {
            val lastNotified = store.readLastNotifiedVersionCode()
            if (lastNotified <= 0 || installedVersionCode >= lastNotified) {
                return@synchronized false
            }
            store.clearLastNotifiedVersionCode()
            true
        } catch (error: Exception) {
            Log.w(TAG, "não consegui esquecer o aviso após troca de versão: ${error.javaClass.simpleName}")
            false
        }
    }

    /**
     * O canal já não oferece a versão (foi retirada: o manifesto lido é de versão igual ou menor que a instalada) mas o aviso dela,
     * de uma versão MAIOR que a instalada, segue na bandeja convidando a atualizar para nada: [clearIfInstalled] não age porque a
     * instalada é menor que a avisada. Manifesto VENCIDO ou inválido não chega aqui: o verificador o recusa como falha (sem leitura),
     * e falha nunca limpa o aviso. (Só a corrida de milissegundos em que o verificador aceita o manifesto e, logo depois, o relógio
     * passa do vencimento da versão cai neste caminho, e ainda assim só com a prova de carimbo abaixo.)
     *
     * Só limpa com PROVA de que a leitura é do manifesto do aviso ou de um posterior e não está abaixo da marca d'água K5:
     * [readingIssuedAt] (o `issuedAt` do manifesto que a consulta leu, que deu certo) >= o `issuedAt` guardado com o aviso e
     * >= `max_manifest_issued_at`. "Nenhuma versão nova" também é o que lê uma consulta que
     * correu com o vigia, ou um CDN que ainda serve o manifesto ANTIGO por alguns minutos; apagar o aviso por isso o queimaria para
     * sempre (`notifyIfNew` recusa versão <= a avisada). Sem carimbo (leitura ou aviso de versão anterior a ele) não há prova e o aviso
     * fica. Preserva versão e carimbo do aviso (usados pelos fallbacks K4g/K5) e grava [readingIssuedAt] como carimbo de retirada,
     * para que a mesma versão só volte a avisar se for republicada depois com `issuedAt` mais novo. Quando informados,
     * [expectedNotifiedVersionCode] e [expectedNotifiedIssuedAt] aplicam CAS sob [LOCK], evitando cancelar um aviso
     * mais novo ou republicado entre a leitura sob `scopeLock` e a entrada em [LOCK]. Repetir é seguro. Nunca lança.
     */
    fun clearIfWithdrawn(
        installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
        readingIssuedAt: Long,
        expectedNotifiedVersionCode: Int? = null,
        expectedNotifiedIssuedAt: Long? = null,
    ): Boolean = synchronized(LOCK) {
        try {
            val noticeState = store.readLastNotifiedState()
            val lastNotified = noticeState.versionCode
            if (expectedNotifiedVersionCode != null && lastNotified != expectedNotifiedVersionCode) {
                return@synchronized false
            }
            if (lastNotified <= installedVersionCode) {
                return@synchronized false
            }
            if (noticeState.cleared) {
                return@synchronized false
            }
            val noticeIssuedAt = noticeState.manifestIssuedAt
            if (expectedNotifiedIssuedAt != null && noticeIssuedAt != expectedNotifiedIssuedAt) {
                return@synchronized false
            }
            if (noticeIssuedAt <= ManifestReading.UNKNOWN_ISSUED_AT || readingIssuedAt < noticeIssuedAt) {
                return@synchronized false
            }
            if (readingIssuedAt < store.readMaxManifestIssuedAt()) {
                return@synchronized false
            }
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            store.markNotificationWithdrawn(readingIssuedAt)
            true
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar o aviso de versão retirada: ${error.javaClass.simpleName}")
            false
        }
    }

    /** Limpa o aviso atual na bandeja (ex.: após instalação concluída dentro do app). Nunca lança. */
    fun clear() = synchronized(LOCK) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar o aviso de nova versão: ${error.javaClass.simpleName}")
        }
        store.markNotificationCleared()
    }

    private fun deliver(notification: Notification) {
        val send = notifier
        if (send != null) {
            send(NOTIFICATION_ID, notification)
        } else {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("NotificationManager unavailable")
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
                description = "Avisa quando sair uma nova versão do $APP_NAME."
            },
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_UPDATE,
            MainActivity.openUpdatesIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(TITLE)
            .setContentText(TEXT)
            .setStyle(NotificationCompat.BigTextStyle().bigText(TEXT))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .keepSoundOnAndroid16()
            .build()
    }

    companion object {
        private const val TAG = "UpdateNotification"
        private val LOCK = Any()

        /** Ponto único do nome do app neste aviso (para facilitar portar para outros apps da família). */
        const val APP_NAME: String = "Salão em Dia"

        const val CHANNEL_ID: String = "versao_nova"
        const val CHANNEL_NAME: String = "Atualizações do app"
        const val NOTIFICATION_ID: Int = 7104
        private const val REQUEST_OPEN_UPDATE: Int = 7104

        const val TITLE: String = "Nova versão do $APP_NAME"
        const val TEXT: String = "Toque para atualizar o app. Leva menos de um minuto."

        fun canPost(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return try {
                context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: false
            } catch (_: Exception) {
                false
            }
        }

        /** Os avisos de nova versão vão chegar de verdade (permissão, notificações ligadas e canal não bloqueado)? */
        fun areAlertsEnabled(context: Context): Boolean {
            val app = context.applicationContext ?: context
            return canPost(app) && !RobotAlerts.isChannelBlocked(app, CHANNEL_ID)
        }

        fun clearIfInstalled(
            context: Context,
            installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
        ): Boolean = UpdateNotification(context).clearIfInstalled(installedVersionCode)

        fun forgetPendingAfterPackageReplaced(
            context: Context,
            installedVersionCode: Int = UpdateRuntime.installedVersionCodeProvider(),
        ): Boolean = UpdateNotification(context).forgetPendingAfterPackageReplaced(installedVersionCode)
    }
}
