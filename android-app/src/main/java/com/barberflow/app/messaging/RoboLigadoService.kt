package com.barberflow.app.messaging

import android.app.BackgroundServiceStartNotAllowedException
import android.app.ForegroundServiceStartNotAllowedException
import android.app.ForegroundServiceTypeException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Serviço em primeiro plano do modo "robô ligado" (spec B). Mesmo processo do ouvinte de notificações: manter
 * ESTE processo vivo é o objetivo. Só [KeepAlive] sabe que ele existe.
 *
 * O RISCO que dita a ordem do código: depois de `startForegroundService` o Android dá poucos segundos para o
 * serviço chamar `startForeground`, senão ele MATA O PROCESSO INTEIRO (e o robô junto). Por isso `startForeground`
 * é a PRIMEIRA coisa de `onStartCommand`, antes de ler preferência ou licença, mesmo quando o serviço vai se
 * desligar logo em seguida.
 */
class RoboLigadoService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startToken = intent
            ?.takeIf { it.hasExtra(KeepAlive.EXTRA_START_TOKEN) }
            ?.getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L)
            ?.takeIf { it > 0L }
        val foregroundFailure = enterForeground()
        if (foregroundFailure == null) {
            activeInstance.set(this)
            KeepAlive.recordForegroundSuccess(applicationContext)
        }
        // O prazo do `startForeground` foi tratado (deu certo ou foi recusado): remove apenas o token deste pedido
        // real (ignora `intent == null` de `START_STICKY` para não consumir um pedido novo na fila).
        KeepAlive.startHandled(startToken)
        if (foregroundFailure != null) {
            // O Android recusou (ex.: início em segundo plano no Android 12+). Com o `startId`: um início mais novo já
            // na fila não pode ser derrubado nem ter `keepAliveStartRefused` religada por cima dele.
            val wasLatest = stopper(this, startId)
            if (wasLatest) {
                activeInstance.compareAndSet(this, null)
            }
            KeepAlive.recordForegroundRefusal(
                context = applicationContext,
                reason = foregroundFailure.error.javaClass.simpleName.ifBlank { "Exception" },
                markRefused = wasLatest && foregroundFailure.canRetry,
                permanentFailure = wasLatest && !foregroundFailure.canRetry,
            )
            return START_NOT_STICKY
        }
        // Só DEPOIS do prazo cumprido: o robô ainda deve rodar? (lê a licença, então fora da thread principal).
        background(
            Runnable {
                try {
                    val settings = MessagingSettings(applicationContext)
                    val operational = settings.operationalEnabled
                    val allowedByPause = operational && robotShouldRunForPause(settings)
                    if (!allowedByPause) {
                        // `stopSelfResult(startId)` só para se ESTE início ainda é o último. Se um início mais novo
                        // chegou enquanto a conferência rodava, devolve `false` e o serviço segue intacto.
                        // Pausa manual/de segurança ou robô desligado NÃO marcam parada por licença.
                        if (stopper(this, startId)) {
                            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            activeInstance.compareAndSet(this, null)
                        }
                    } else if (!robotLicenseProvider(applicationContext)) {
                        // `stopSelfResult(startId)` só para se ESTE início ainda é o último. Se um início mais novo
                        // chegou enquanto a licença era lida (a dona ativou e ligou o robô), devolve `false` e o
                        // serviço segue, com o primeiro plano do início novo intacto: `stopSelf()` cego o derrubava.
                        if (stopper(this, startId)) {
                            if (settings.operationalEnabled) {
                                val unconfirmedClock = RobotWatchdog.expiredByUnconfirmedClock(applicationContext)
                                KeepAlive.recordLicenseStopped(applicationContext, unconfirmedClock)
                            }
                            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            activeInstance.compareAndSet(this, null)
                        }
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "não consegui conferir o robô: ${error.javaClass.simpleName}")
                }
            },
        )
        return START_STICKY
    }

    override fun onDestroy() {
        activeInstance.compareAndSet(this, null)
        super.onDestroy()
    }

    /**
     * [canRetry]: o Android só dá o `startForeground` por cumprido depois de aceitar a notificação e o tipo. Falhar antes
     * disso e parar encerra o processo ("did not then call startForeground"): repetir a cada rodada do vigia derrubaria o
     * ouvinte junto. A recusa por segundo plano vem depois, e pode ser tentada de novo.
     */
    private class ForegroundFailure(val error: Exception, val canRetry: Boolean)

    private fun enterForeground(): ForegroundFailure? {
        val notification = try {
            buildNotification()
        } catch (error: Exception) {
            return failed(error, canRetry = false)
        }
        try {
            foregroundStarter(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            return null
        } catch (first: Exception) {
            if (shouldSkipManifestFallback(first)) {
                return failed(first, canRetry = !isPermanent(first))
            }
            // Tipo recusado (aparelho 10 a 13 que não conhece "specialUse"): tenta uma vez com o tipo do manifesto.
            try {
                foregroundStarter(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
                return null
            } catch (second: Exception) {
                return failed(first, canRetry = !isPermanent(second))
            }
        }
    }

    private fun shouldSkipManifestFallback(error: Exception): Boolean =
        error is SecurityException ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (error is ForegroundServiceStartNotAllowedException ||
                    error is BackgroundServiceStartNotAllowedException))

    // Tipo inválido ou permissão negada não muda sozinho. Na dúvida, é passageira: continua tentando.
    private fun isPermanent(error: Exception): Boolean =
        error is IllegalArgumentException || error is SecurityException ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && error is ForegroundServiceTypeException)

    private fun failed(error: Exception, canRetry: Boolean): ForegroundFailure {
        Log.w(TAG, "startForeground recusado: ${error.javaClass.simpleName}")
        return ForegroundFailure(error, canRetry)
    }

    /** Fixa, silenciosa, sem nome de cliente e SEM depender da permissão POST_NOTIFICATIONS (serviço em primeiro plano não precisa dela). */
    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                description = TEXT
            },
        )
        val open = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle("Salão em Dia")
            .setContentText(TEXT)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val TAG = "RoboLigadoService"
        const val CHANNEL_ID = "robo_ligado"
        private const val CHANNEL_NAME = "Robô ligado"
        const val NOTIFICATION_ID = 7102
        private const val REQUEST_OPEN_APP = 7102
        const val TEXT = "Mantém o robô do WhatsApp pronto para responder."

        private val activeInstance = AtomicReference<RoboLigadoService?>(null)
        @Volatile private var runningOverrideForTest = false

        /** Verdadeiro enquanto uma instância do serviço está ativa em primeiro plano neste processo. */
        internal val isRunning: Boolean
            get() = runningOverrideForTest || activeInstance.get() != null

        /** Só para teste: simula o serviço ativo ou inativo sem subir uma instância real do Android. */
        internal fun setRunningForTest(running: Boolean) {
            if (!running) {
                activeInstance.set(null)
            }
            runningOverrideForTest = running
        }

        /** Costura de teste: o `startForeground` de verdade (via ServiceCompat, que cuida das versões do Android). */
        @Volatile internal var foregroundStarter: (Service, Int, Notification, Int) -> Unit =
            { service, id, notification, type -> ServiceCompat.startForeground(service, id, notification, type) }

        /** Costura de teste: `stopSelfResult(startId)` (usada ao se desligar depois da conferência e quando o `startForeground` é recusado). */
        @Volatile internal var stopper: (Service, Int) -> Boolean = { service, startId -> service.stopSelfResult(startId) }

        private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "robo-ligado").apply { isDaemon = true } }

        /** Costura de teste: roda o trabalho de fundo na hora. Por padrão, uma thread própria (lê a licença do disco). */
        @Volatile internal var background: (Runnable) -> Unit = { task -> worker.execute(task) }
    }
}
