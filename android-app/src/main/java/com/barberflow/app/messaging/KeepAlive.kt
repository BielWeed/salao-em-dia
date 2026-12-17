package com.barberflow.app.messaging

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationRuntime
import kotlinx.coroutines.runBlocking

/**
 * O modo "robô ligado" (spec B, 17/12/2026): um serviço em primeiro plano declarado e visível que mantém o
 * processo do robô vivo. REMOVÍVEL: este objeto é o ÚNICO ponto de chamada e o ÚNICO lugar que lê
 * `BuildConfig.KEEP_ALIVE_FGS`. Com a flag desligada (versão da Play Store) todas as funções viram no-op e o robô
 * funciona só com o ouvinte de notificações + o vigia ([RobotWatchdog]) + os avisos ([RobotAlerts]).
 * Nenhum outro código pode depender de [RoboLigadoService] existir (ver `ManifestContractTest`).
 */
object KeepAlive {
    /** Costura de teste/remoção: por padrão, a flag de compilação. */
    @Volatile internal var enabled: () -> Boolean = { BuildConfig.KEEP_ALIVE_FGS }

    /** Costura de teste: por padrão pede o serviço em primeiro plano de verdade. */
    @Volatile internal var starter: (Context, Intent) -> Unit = { context, intent ->
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Pede o serviço. Nunca lança: o Android recusa o início em segundo plano (Android 12+) e isso é esperado.
     * Barato de propósito (não lê a licença; quem confere é o próprio serviço, em segundo plano, depois de
     * cumprir o prazo do `startForeground`). Em falha grava o motivo e a próxima abertura do app tenta de novo.
     */
    fun start(context: Context) {
        if (!enabled()) return
        val app = context.applicationContext
        if (!MessagingSettings(app).operationalEnabled) return
        try {
            starter(app, Intent(app, RoboLigadoService::class.java))
            RobotWatchState(app).clearKeepAliveFailure()
        } catch (error: Exception) {
            Log.w(TAG, "modo robô ligado recusado: ${error.javaClass.simpleName}")
            RobotWatchState(app).recordKeepAliveFailure("${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        }
    }

    /** Para o serviço (robô desligado de vez ou licença acabou). Nunca lança. */
    fun stop(context: Context) {
        if (!enabled()) return
        val app = context.applicationContext
        try {
            app.stopService(Intent(app, RoboLigadoService::class.java))
        } catch (error: Exception) {
            Log.w(TAG, "não consegui parar o modo robô ligado: ${error.javaClass.simpleName}")
        }
    }

    /** Liga se o robô deve rodar, para se não deve. Lê a licença: chamar só fora da thread principal. */
    fun reconcile(context: Context) {
        if (!enabled()) return
        if (robotShouldRun(context)) start(context) else stop(context)
    }

    private const val TAG = "KeepAlive"
}

/** Costura de teste: a licença do robô. O padrão lê a ativação local (arquivo; sem rede). */
@Volatile
internal var robotLicenseProvider: (Context) -> Boolean = { context ->
    try {
        runBlocking {
            val activation = ActivationRuntime.get(context)
            activation.initialize()
            activation.view().automationAllowed
        }
    } catch (error: Exception) {
        // Não consegui LER a licença: não é motivo para desligar o vigia nem o aviso. A porta real do robô
        // (automationAllowed no processador de respostas) segue fechada se a licença de fato não vale.
        Log.w("KeepAlive", "licença ilegível, mantendo o vigia: ${error.javaClass.simpleName}")
        true
    }
}

/** O robô deve estar rodando? A dona ligou (consentimento) e a licença vale. Pausado NÃO desliga: o vigia segue. */
internal fun robotShouldRun(context: Context): Boolean {
    val app = context.applicationContext
    return MessagingSettings(app).operationalEnabled && robotLicenseProvider(app)
}
