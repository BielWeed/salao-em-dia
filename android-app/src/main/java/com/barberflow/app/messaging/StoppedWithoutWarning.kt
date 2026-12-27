package com.barberflow.app.messaging

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.barberflow.app.update.UpdateNotification

/**
 * Contador "parou sem avisar" (spec D): quantas vezes o processo do robô morreu com o ouvinte conectado e o robô
 * ligado, sem passar por `onListenerDisconnected`/`onDestroy` (matado pelo celular, bateria, limpeza de memória).
 * É o número que diz, depois de uns dias, se o modo "robô ligado" faz diferença, e o que a tela Funcionamento mostra.
 *
 * Não conta: atualização do app (o sistema mata o processo de propósito) e reinício do celular. Este segundo é
 * um acréscimo meu à spec: sem ele, toda vez que a dona reinicia o aparelho viraria uma "parada sem aviso".
 */
internal object StoppedWithoutWarning {
    /** Costura de teste: quantas vezes o celular foi ligado (muda a cada reinício). `-1` = não consegui ler. */
    @Volatile internal var bootCountProvider: (Context) -> Int = { context ->
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Exception) {
            -1
        }
    }

    /**
     * Chamado uma vez por processo, em `Application.onCreate`. Nunca lança.
     *
     * @param keepAliveOn se o modo "robô ligado" estava ativo (para comparar os dois cenários depois).
     */
    fun onAppCreate(
        context: Context,
        versionCode: Int,
        now: Long = System.currentTimeMillis(),
        keepAliveOn: Boolean = KeepAlive.enabled(),
    ) {
        try {
            val app = context.applicationContext
            val state = RobotWatchState(app)
            val wasConnected = state.lastKnownConnected
            val bootCount = bootCountProvider(app)
            val updated = state.lastVersionCode != versionCode
            val rebooted = bootCount >= 0 && state.lastBootCount != bootCount
            state.lastVersionCode = versionCode
            if (bootCount >= 0) state.lastBootCount = bootCount
            // Celular reiniciado (mesmo que o aviso de boot nunca tenha chegado, como em alguns MIUI e Samsung) ou app
            // atualizado (idem): a bandeja foi esvaziada pelo Android, então o "já avisei" gravado antes não vale mais.
            if (rebooted || updated) RobotAlerts(app).forgetAfterReboot()
            // Na troca de versão o Android apaga as notificações do pacote; em simples reinício não repetimos aviso já dispensado.
            // Também limpa a trava de falha permanente do serviço em primeiro plano mesmo se o OEM suprimir MY_PACKAGE_REPLACED.
            if (updated) {
                UpdateNotification.forgetPendingAfterPackageReplaced(app, versionCode)
                state.keepAlivePermanentFailure = false
            }
            if (!wasConnected) return
            // A marca é sempre limpa: este processo começa do zero e só `onListenerConnected` a liga de novo.
            state.lastKnownConnected = false
            if (updated || rebooted) return
            val settings = MessagingSettings(app)
            // Na abertura do app (thread principal), lê sem `operationalLock` nem liberação horária com `.commit()`;
            // uma pausa da hora já vencida é liberada depois em background (vigia / leitura de status).
            if (settings.operationalEnabled && !settings.pausedAsStored) state.recordStoppedWithoutWarning(now, keepAliveOn)
        } catch (error: Exception) {
            Log.w("StoppedWithoutWarning", "contador falhou: ${error.javaClass.simpleName}")
        }
    }

    fun read(context: Context): StoppedWithoutWarningCounts = RobotWatchState(context).stoppedWithoutWarning
}
