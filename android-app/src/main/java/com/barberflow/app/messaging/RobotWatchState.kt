package com.barberflow.app.messaging

import android.content.Context

/**
 * O que o vigia, o aviso e o contador de "parou sem avisar" precisam lembrar entre execuções (o processo pode morrer
 * a qualquer hora). Fica num arquivo próprio, "robot_watch", separado do "messaging_safety": nada daqui entra na
 * trava de segurança do robô, e apagar os dados locais do robô não apaga o histórico de quedas.
 *
 * Tudo é gravado com apply(): são marcas informativas, algumas gravadas na thread principal, e um commit() bloqueante
 * aqui já travou a suíte inteira uma vez (16/12/2026). Leitura no mesmo processo enxerga o valor na hora.
 */
internal class RobotWatchState(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** O ouvinte estava conectado da última vez que alguém soube dele. Só `onListenerConnected` liga e só `onListenerDisconnected`/`onDestroy` desligam. */
    var lastKnownConnected: Boolean
        get() = preferences.getBoolean(KEY_LAST_CONNECTED, false)
        set(value) = preferences.edit().putBoolean(KEY_LAST_CONNECTED, value).apply()

    /** Quantas execuções seguidas do vigia encontraram o ouvinte desconectado (já com a permissão concedida). */
    var disconnectedStrikes: Int
        get() = preferences.getInt(KEY_STRIKES, 0)
        set(value) = preferences.edit().putInt(KEY_STRIKES, value.coerceAtLeast(0)).apply()

    /** Hora de relógio da próxima execução do vigia, para a abertura do app não empurrar o alarme para a frente toda vez. */
    var nextTickAt: Long
        get() = preferences.getLong(KEY_NEXT_TICK, 0L)
        set(value) = preferences.edit().putLong(KEY_NEXT_TICK, value).apply()

    /** Quantas vezes o app já pediu a permissão de notificação (o Android para de perguntar depois de dois "não"). */
    var permissionRequests: Int
        get() = preferences.getInt(KEY_PERMISSION_REQUESTS, 0)
        set(value) = preferences.edit().putInt(KEY_PERMISSION_REQUESTS, value.coerceAtLeast(0)).apply()

    /** Qual aviso está na tela agora (para tocar uma vez só por parada). `null` = nenhum. */
    var activeAlertKind: String?
        get() = preferences.getString(KEY_ACTIVE_KIND, null)
        set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_ACTIVE_KIND) else editor.putString(KEY_ACTIVE_KIND, value)
            editor.apply()
        }

    /** Para a pausa da hora: a hora de volta que o aviso ativo anunciou (uma pausa nova com outra hora é outro aviso). */
    var activeAlertResumeAt: Long
        get() = preferences.getLong(KEY_ACTIVE_RESUME_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_ACTIVE_RESUME_AT, value).apply()

    /** Quando foi o último aviso COM som (a guarda de 30 minutos). */
    var lastSoundAt: Long
        get() = preferences.getLong(KEY_LAST_SOUND_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_LAST_SOUND_AT, value).apply()

    var lastVersionCode: Int
        get() = preferences.getInt(KEY_VERSION_CODE, -1)
        set(value) = preferences.edit().putInt(KEY_VERSION_CODE, value).apply()

    var lastBootCount: Int
        get() = preferences.getInt(KEY_BOOT_COUNT, -1)
        set(value) = preferences.edit().putInt(KEY_BOOT_COUNT, value).apply()

    val stoppedWithoutWarning: StoppedWithoutWarningCounts
        get() = StoppedWithoutWarningCounts(
            total = preferences.getInt(KEY_STOPPED_TOTAL, 0),
            withKeepAlive = preferences.getInt(KEY_STOPPED_WITH_FGS, 0),
            withoutKeepAlive = preferences.getInt(KEY_STOPPED_WITHOUT_FGS, 0),
            lastAt = preferences.getLong(KEY_STOPPED_LAST_AT, 0L),
        )

    fun recordStoppedWithoutWarning(at: Long, keepAliveOn: Boolean) {
        val current = stoppedWithoutWarning
        preferences.edit()
            .putInt(KEY_STOPPED_TOTAL, current.total + 1)
            .putInt(KEY_STOPPED_WITH_FGS, current.withKeepAlive + if (keepAliveOn) 1 else 0)
            .putInt(KEY_STOPPED_WITHOUT_FGS, current.withoutKeepAlive + if (keepAliveOn) 0 else 1)
            .putLong(KEY_STOPPED_LAST_AT, at)
            .apply()
    }

    /** Por que o Android recusou o modo "robô ligado" da última vez (a próxima abertura do app tenta de novo). */
    var keepAliveFailure: String?
        get() = preferences.getString(KEY_FGS_FAILURE, null)
        private set(value) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_FGS_FAILURE) else editor.putString(KEY_FGS_FAILURE, value)
            editor.apply()
        }

    val keepAliveFailureAt: Long get() = preferences.getLong(KEY_FGS_FAILURE_AT, 0L)

    fun recordKeepAliveFailure(reason: String) {
        keepAliveFailure = reason.take(MAX_REASON)
        preferences.edit().putLong(KEY_FGS_FAILURE_AT, now()).apply()
    }

    fun clearKeepAliveFailure() {
        preferences.edit().remove(KEY_FGS_FAILURE).remove(KEY_FGS_FAILURE_AT).apply()
    }

    private companion object {
        const val FILE = "robot_watch"
        const val MAX_REASON = 300
        const val KEY_LAST_CONNECTED = "listener_last_known_connected"
        const val KEY_STRIKES = "watchdog_disconnected_strikes"
        const val KEY_NEXT_TICK = "watchdog_next_tick_at"
        const val KEY_PERMISSION_REQUESTS = "alerts_permission_requests"
        const val KEY_ACTIVE_KIND = "alert_active_kind"
        const val KEY_ACTIVE_RESUME_AT = "alert_active_resume_at"
        const val KEY_LAST_SOUND_AT = "alert_last_sound_at"
        const val KEY_VERSION_CODE = "last_version_code"
        const val KEY_BOOT_COUNT = "last_boot_count"
        const val KEY_STOPPED_TOTAL = "parada_sem_aviso"
        const val KEY_STOPPED_WITH_FGS = "parada_sem_aviso_com_modo_ligado"
        const val KEY_STOPPED_WITHOUT_FGS = "parada_sem_aviso_sem_modo_ligado"
        const val KEY_STOPPED_LAST_AT = "parada_sem_aviso_ultima"
        const val KEY_FGS_FAILURE = "keepalive_failure"
        const val KEY_FGS_FAILURE_AT = "keepalive_failure_at"
    }
}

/** "Parou sem avisar": quantas vezes o processo morreu com o robô conectado e ligado. */
internal data class StoppedWithoutWarningCounts(
    val total: Int = 0,
    val withKeepAlive: Int = 0,
    val withoutKeepAlive: Int = 0,
    val lastAt: Long = 0L,
)
