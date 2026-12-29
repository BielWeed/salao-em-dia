package com.barberflow.app.messaging

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * O que o vigia, o aviso e o contador de "parou sem avisar" precisam lembrar entre execuções (o processo pode morrer
 * a qualquer hora). Fica num arquivo próprio, "robot_watch", separado do "messaging_safety": nada daqui entra na
 * trava de segurança do robô, e apagar os dados locais do robô não apaga o histórico de quedas.
 *
 * Tudo é gravado com apply(): são marcas informativas, algumas gravadas na thread principal, e um commit() bloqueante
 * aqui já travou a suíte inteira uma vez (16/12/2026). Leitura no mesmo processo enxerga o valor na hora. Exceções:
 * [markPauseReleasedAndAlive], [markOwnerResumed] e [recordOwnSpeechCutoff] (sempre `commit()` para garantir disco),
 * [setLastKnownConnected] (quando `commit = true`), e [connectHeartbeat]/[clearBlindWindow] (usam `apply()` na Main thread
 * e `commit()` fora dela).
 */
internal class RobotWatchState(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val preferences = (context.applicationContext ?: context).getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** O ouvinte estava conectado da última vez que alguém soube dele. Só `onListenerConnected` liga e só `onListenerDisconnected`/`onDestroy` desligam. */
    var lastKnownConnected: Boolean
        get() = synchronized(LAST_CONNECTED_LOCK) { preferences.getBoolean(KEY_LAST_CONNECTED, false) }
        set(value) {
            setLastKnownConnected(value, commit = false)
        }

    /** Grava [lastKnownConnected] sob [LAST_CONNECTED_LOCK], usando `commit()` quando solicitado (fora da Main thread ou em encerramento). */
    fun setLastKnownConnected(value: Boolean, commit: Boolean): Boolean {
        val saved = synchronized(LAST_CONNECTED_LOCK) {
            val editor = preferences.edit().putBoolean(KEY_LAST_CONNECTED, value)
            if (commit) {
                editor.commit()
            } else {
                editor.apply()
                true
            }
        }
        // Emite mesmo quando SharedPreferencesImpl da no-op (ex.: reconexao rapida antes do Runnable
        // persistir false). Fora de LAST_CONNECTED_LOCK, sem I/O e sem bloquear a Main thread.
        if (saved) listenerConnectedEvents.tryEmit(value)
        return saved
    }

    /** Quantas execuções seguidas do vigia encontraram o ouvinte desconectado (já com a permissão concedida). */
    var disconnectedStrikes: Int
        get() = synchronized(STRIKES_LOCK) { preferences.getInt(KEY_STRIKES, 0) }
        set(value) = synchronized(STRIKES_LOCK) {
            preferences.edit().putInt(KEY_STRIKES, value.coerceAtLeast(0)).apply()
        }

    /**
     * Leitura e atualização atômicas do contador de rodadas desconectadas. [stillDisconnected] só deve ler estado
     * em memória (`@Volatile connected`), mantendo [STRIKES_LOCK] como folha (sem deadlock).
     */
    fun recordDisconnectedStrike(countsAsRound: Boolean, stillDisconnected: () -> Boolean): Int =
        synchronized(STRIKES_LOCK) {
            if (!stillDisconnected()) {
                if (preferences.getInt(KEY_STRIKES, 0) != 0) {
                    preferences.edit().putInt(KEY_STRIKES, 0).apply()
                }
                return@synchronized 0
            }
            val current = preferences.getInt(KEY_STRIKES, 0)
            if (countsAsRound) {
                preferences.edit().putInt(KEY_STRIKES, current + 1).apply()
            }
            current
        }

    /** Grava [value] se [predicate] ainda valer (lido sob [STRIKES_LOCK], só memória); senão zera. */
    fun setDisconnectedStrikeIf(value: Int, predicate: () -> Boolean): Boolean =
        synchronized(STRIKES_LOCK) {
            if (predicate()) {
                preferences.edit().putInt(KEY_STRIKES, value.coerceAtLeast(0)).apply()
                true
            } else {
                if (preferences.getInt(KEY_STRIKES, 0) != 0) {
                    preferences.edit().putInt(KEY_STRIKES, 0).apply()
                }
                false
            }
        }

    /** Hora de relógio da próxima execução do vigia, para a abertura do app não empurrar o alarme para a frente toda vez. */
    var nextTickAt: Long
        get() = synchronized(NEXT_TICK_LOCK) { preferences.getLong(KEY_NEXT_TICK, 0L) }
        set(value) = synchronized(NEXT_TICK_LOCK) {
            preferences.edit().putLong(KEY_NEXT_TICK, value).apply()
        }

    /**
     * O mesmo instante de [nextTickAt] contado desde que o celular ligou, como o próprio alarme: serve para marcá-lo de novo na
     * mesma hora, sem que um acerto do relógio adiante ou atrase a rodada. Só vale enquanto [nextTickAt] não é zero.
     */
    val nextTickElapsed: Long
        get() = synchronized(NEXT_TICK_LOCK) { preferences.getLong(KEY_NEXT_TICK_ELAPSED, 0L) }

    /** Leitura coerente de [nextTickAt] e [nextTickElapsed] sob [NEXT_TICK_LOCK]. */
    fun nextTick(): NextTick = synchronized(NEXT_TICK_LOCK) {
        NextTick(
            at = preferences.getLong(KEY_NEXT_TICK, 0L),
            elapsed = preferences.getLong(KEY_NEXT_TICK_ELAPSED, 0L),
        )
    }

    /** Grava a próxima execução nas duas contagens de uma vez. */
    fun recordNextTick(at: Long, elapsed: Long) = synchronized(NEXT_TICK_LOCK) {
        preferences.edit().putLong(KEY_NEXT_TICK, at).putLong(KEY_NEXT_TICK_ELAPSED, elapsed).apply()
    }

    /** Quantas vezes o app já pediu a permissão de notificação (o Android para de perguntar depois de dois "não"). */
    var permissionRequests: Int
        get() = preferences.getInt(KEY_PERMISSION_REQUESTS, 0)
        set(value) = preferences.edit().putInt(KEY_PERMISSION_REQUESTS, value.coerceAtLeast(0)).apply()

    /** Qual aviso está na tela agora (para tocar uma vez só por parada). `null` = nenhum. */
    var activeAlertKind: String?
        get() = synchronized(ALERT_LOCK) { preferences.getString(KEY_ACTIVE_KIND, null) }
        set(value) = synchronized(ALERT_LOCK) {
            val editor = preferences.edit()
            if (value == null) editor.remove(KEY_ACTIVE_KIND) else editor.putString(KEY_ACTIVE_KIND, value)
            editor.apply()
        }

    /** Para a pausa da hora: a hora de volta que o aviso ativo anunciou (uma pausa nova com outra hora é outro aviso). */
    var activeAlertResumeAt: Long
        get() = synchronized(ALERT_LOCK) { preferences.getLong(KEY_ACTIVE_RESUME_AT, 0L) }
        set(value) = synchronized(ALERT_LOCK) {
            preferences.edit().putLong(KEY_ACTIVE_RESUME_AT, value).apply()
        }

    /** Quando foi o último aviso COM som (a guarda de 30 minutos). */
    var lastSoundAt: Long
        get() = synchronized(ALERT_LOCK) { preferences.getLong(KEY_LAST_SOUND_AT, 0L) }
        set(value) = synchronized(ALERT_LOCK) {
            preferences.edit().putLong(KEY_LAST_SOUND_AT, value).apply()
        }

    /** Leitura coerente do aviso ativo e da guarda de som sob [ALERT_LOCK]. */
    fun activeAlertSnapshot(): ActiveAlertSnapshot = synchronized(ALERT_LOCK) {
        ActiveAlertSnapshot(
            kind = preferences.getString(KEY_ACTIVE_KIND, null),
            resumeAt = preferences.getLong(KEY_ACTIVE_RESUME_AT, 0L),
            lastSoundAt = preferences.getLong(KEY_LAST_SOUND_AT, 0L),
        )
    }

    /** Grava o aviso ativo (e, se [soundAt] não for nulo, a guarda de som) em um único `edit().apply()` sob [ALERT_LOCK]. */
    fun recordActiveAlert(kind: String, resumeAt: Long, soundAt: Long? = null) = synchronized(ALERT_LOCK) {
        val editor = preferences.edit()
            .putString(KEY_ACTIVE_KIND, kind)
            .putLong(KEY_ACTIVE_RESUME_AT, resumeAt)
        if (soundAt != null) editor.putLong(KEY_LAST_SOUND_AT, soundAt)
        editor.apply()
    }

    /** Limpa o aviso ativo em um único `edit().apply()` sob [ALERT_LOCK], preservando [lastSoundAt]. */
    fun clearActiveAlert() = synchronized(ALERT_LOCK) {
        preferences.edit()
            .remove(KEY_ACTIVE_KIND)
            .putLong(KEY_ACTIVE_RESUME_AT, 0L)
            .apply()
    }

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
    val keepAliveFailure: String?
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getString(KEY_FGS_FAILURE, null) }

    val keepAliveFailureAt: Long
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getLong(KEY_FGS_FAILURE_AT, 0L) }

    /** Leitura coerente de todo o estado do modo "robô ligado" sob [KEEP_ALIVE_LOCK]. */
    fun keepAliveSnapshot(): KeepAliveSnapshot = synchronized(KEEP_ALIVE_LOCK) {
        KeepAliveSnapshot(
            failure = preferences.getString(KEY_FGS_FAILURE, null),
            failureAt = preferences.getLong(KEY_FGS_FAILURE_AT, 0L),
            stoppedForLicense = preferences.getBoolean(KEY_STOPPED_FOR_LICENSE, false),
            stoppedForUnconfirmedClock = preferences.getBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false),
            startRefused = preferences.getBoolean(KEY_START_REFUSED, false),
            permanentFailure = preferences.getBoolean(KEY_PERMANENT_FAILURE, false),
        )
    }

    /** Grava o motivo da recusa em uma única escrita; se o mesmo motivo já está gravado, evita escrita repetida. */
    fun recordKeepAliveFailure(reason: String): Boolean = synchronized(KEEP_ALIVE_LOCK) {
        val truncated = reason.take(MAX_REASON)
        if (preferences.getString(KEY_FGS_FAILURE, null) == truncated &&
            preferences.getLong(KEY_FGS_FAILURE_AT, 0L) > 0L
        ) {
            return@synchronized false
        }
        preferences.edit()
            .putString(KEY_FGS_FAILURE, truncated)
            .putLong(KEY_FGS_FAILURE_AT, now())
            .apply()
        true
    }

    fun clearKeepAliveFailure() = synchronized(KEEP_ALIVE_LOCK) {
        if (preferences.getString(KEY_FGS_FAILURE, null) == null &&
            preferences.getLong(KEY_FGS_FAILURE_AT, 0L) == 0L
        ) {
            return@synchronized
        }
        preferences.edit().remove(KEY_FGS_FAILURE).remove(KEY_FGS_FAILURE_AT).apply()
    }

    /** Sucesso real de `enterForeground()`: limpa diagnóstico anterior, recusa e falha permanente num único editor. */
    fun recordKeepAliveForegroundSuccess() {
        synchronized(KEEP_ALIVE_LOCK) {
            val editor = preferences.edit()
            var changed = false
            if (preferences.contains(KEY_FGS_FAILURE)) {
                editor.remove(KEY_FGS_FAILURE)
                changed = true
            }
            if (preferences.contains(KEY_FGS_FAILURE_AT)) {
                editor.remove(KEY_FGS_FAILURE_AT)
                changed = true
            }
            if (preferences.getBoolean(KEY_START_REFUSED, false)) {
                editor.putBoolean(KEY_START_REFUSED, false)
                changed = true
            }
            if (preferences.getBoolean(KEY_PERMANENT_FAILURE, false)) {
                editor.putBoolean(KEY_PERMANENT_FAILURE, false)
                changed = true
            }
            if (changed) editor.apply()
        }
    }

    /** Recusa de `startForeground` em um único editor; em falha permanente sempre limpa [keepAliveStartRefused]. */
    fun recordKeepAliveForegroundRefusal(
        reason: String,
        permanentFailure: Boolean = false,
        startRefused: Boolean? = null,
    ) {
        synchronized(KEEP_ALIVE_LOCK) {
            val editor = preferences.edit()
            var changed = false
            val truncated = reason.take(MAX_REASON)
            if (preferences.getString(KEY_FGS_FAILURE, null) != truncated ||
                preferences.getLong(KEY_FGS_FAILURE_AT, 0L) <= 0L
            ) {
                editor.putString(KEY_FGS_FAILURE, truncated).putLong(KEY_FGS_FAILURE_AT, now())
                changed = true
            }
            if (permanentFailure) {
                if (!preferences.getBoolean(KEY_PERMANENT_FAILURE, false)) {
                    editor.putBoolean(KEY_PERMANENT_FAILURE, true)
                    changed = true
                }
                if (preferences.getBoolean(KEY_START_REFUSED, false)) {
                    editor.putBoolean(KEY_START_REFUSED, false)
                    changed = true
                }
            } else if (startRefused != null && preferences.getBoolean(KEY_START_REFUSED, false) != startRefused) {
                editor.putBoolean(KEY_START_REFUSED, startRefused)
                changed = true
            }
            if (changed) editor.apply()
        }
    }

    /** Recusa ao iniciar o serviço em primeiro plano em um único editor; devolve `true` se gravou um motivo novo. */
    fun recordKeepAliveStartFailure(reason: String, startRefused: Boolean): Boolean = synchronized(KEEP_ALIVE_LOCK) {
        val editor = preferences.edit()
        var failureRecorded = false
        var changed = false
        val truncated = reason.take(MAX_REASON)
        if (preferences.getString(KEY_FGS_FAILURE, null) != truncated ||
            preferences.getLong(KEY_FGS_FAILURE_AT, 0L) <= 0L
        ) {
            editor.putString(KEY_FGS_FAILURE, truncated).putLong(KEY_FGS_FAILURE_AT, now())
            failureRecorded = true
            changed = true
        }
        if (preferences.getBoolean(KEY_START_REFUSED, false) != startRefused) {
            editor.putBoolean(KEY_START_REFUSED, startRefused)
            changed = true
        }
        if (changed) editor.apply()
        failureRecorded
    }

    /** Atualiza atomicamente as marcas de licença do modo "robô ligado" (e opcionalmente [keepAliveStartRefused]). */
    fun setKeepAliveLicenseState(
        stoppedForLicense: Boolean,
        stoppedForUnconfirmedClock: Boolean,
        startRefused: Boolean? = null,
    ) {
        synchronized(KEEP_ALIVE_LOCK) {
            val editor = preferences.edit()
            var changed = false
            if (preferences.getBoolean(KEY_STOPPED_FOR_LICENSE, false) != stoppedForLicense) {
                editor.putBoolean(KEY_STOPPED_FOR_LICENSE, stoppedForLicense)
                changed = true
            }
            if (preferences.getBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false) != stoppedForUnconfirmedClock) {
                editor.putBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, stoppedForUnconfirmedClock)
                changed = true
            }
            if (startRefused != null && preferences.getBoolean(KEY_START_REFUSED, false) != startRefused) {
                editor.putBoolean(KEY_START_REFUSED, startRefused)
                changed = true
            }
            if (changed) editor.apply()
        }
    }

    /** Limpa as marcas do modo "robô ligado" em um único editor (mantendo ou limpando [keepAlivePermanentFailure]). */
    fun clearKeepAliveFlags(clearPermanentFailure: Boolean = true) {
        synchronized(KEEP_ALIVE_LOCK) {
            val editor = preferences.edit()
            var changed = false
            if (preferences.getBoolean(KEY_STOPPED_FOR_LICENSE, false)) {
                editor.putBoolean(KEY_STOPPED_FOR_LICENSE, false)
                changed = true
            }
            if (preferences.getBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false)) {
                editor.putBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false)
                changed = true
            }
            if (preferences.getBoolean(KEY_START_REFUSED, false)) {
                editor.putBoolean(KEY_START_REFUSED, false)
                changed = true
            }
            if (clearPermanentFailure && preferences.getBoolean(KEY_PERMANENT_FAILURE, false)) {
                editor.putBoolean(KEY_PERMANENT_FAILURE, false)
                changed = true
            }
            if (changed) editor.apply()
        }
    }

    /** Limpa apenas [keepAliveStartRefused] e [keepAlivePermanentFailure] (quando `KeepAlive` está desativado). */
    fun clearKeepAliveRetryFlags() {
        synchronized(KEEP_ALIVE_LOCK) {
            val editor = preferences.edit()
            var changed = false
            if (preferences.getBoolean(KEY_START_REFUSED, false)) {
                editor.putBoolean(KEY_START_REFUSED, false)
                changed = true
            }
            if (preferences.getBoolean(KEY_PERMANENT_FAILURE, false)) {
                editor.putBoolean(KEY_PERMANENT_FAILURE, false)
                changed = true
            }
            if (changed) editor.apply()
        }
    }

    /** O modo "robô ligado" parou por falta de licença (só licença: permite rodar o vigia e religá-lo ao corrigir a data, mesmo sem aviso na bandeja). */
    var keepAliveStoppedForLicense: Boolean
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getBoolean(KEY_STOPPED_FOR_LICENSE, false) }
        set(value) = synchronized(KEEP_ALIVE_LOCK) {
            if (preferences.getBoolean(KEY_STOPPED_FOR_LICENSE, false) == value) return@synchronized
            preferences.edit().putBoolean(KEY_STOPPED_FOR_LICENSE, value).apply()
        }

    /** O vencimento que ligou [keepAliveStoppedForLicense] veio só de data do celular ainda não confirmada (o vigia segue armado sem ler a ativação sob `alarmLock`). */
    var keepAliveStoppedForUnconfirmedClock: Boolean
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false) }
        set(value) = synchronized(KEEP_ALIVE_LOCK) {
            if (preferences.getBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, false) == value) return@synchronized
            preferences.edit().putBoolean(KEY_STOPPED_FOR_UNCONFIRMED_CLOCK, value).apply()
        }

    /** O Android recusou ligar o modo "robô ligado" (ex.: segundo plano no reinício): o vigia e a mudança de hora tentam de novo até um início ser aceito. */
    var keepAliveStartRefused: Boolean
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getBoolean(KEY_START_REFUSED, false) }
        set(value) = synchronized(KEEP_ALIVE_LOCK) {
            if (preferences.getBoolean(KEY_START_REFUSED, false) == value) return@synchronized
            preferences.edit().putBoolean(KEY_START_REFUSED, value).apply()
        }

    /** Falha permanente em `startForeground` (`canRetry = false`): o vigia não reinicia em loop até atualização, desativação, limpeza ou sucesso real. */
    var keepAlivePermanentFailure: Boolean
        get() = synchronized(KEEP_ALIVE_LOCK) { preferences.getBoolean(KEY_PERMANENT_FAILURE, false) }
        set(value) = synchronized(KEEP_ALIVE_LOCK) {
            if (preferences.getBoolean(KEY_PERMANENT_FAILURE, false) == value) return@synchronized
            preferences.edit().putBoolean(KEY_PERMANENT_FAILURE, value).apply()
        }

    /** Último sinal de vida do ouvinte (gravado no máx. 1x/min, ou na conexão/desconexão). 0 = nunca gravado. */
    var lastAliveAt: Long
        get() = preferences.getLong(KEY_LAST_ALIVE_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_LAST_ALIVE_AT, value.coerceAtLeast(0L)).apply()

    /** Início da última janela de cegueira detectada na reconexão (`lastAliveAt` anterior). 0 = sem janela. */
    var blindFrom: Long
        get() = preferences.getLong(KEY_BLIND_FROM, 0L)
        set(value) = preferences.edit().putLong(KEY_BLIND_FROM, value.coerceAtLeast(0L)).apply()

    /** Fim da última janela de cegueira detectada na reconexão (hora em que o ouvinte voltou). 0 = sem janela. */
    var blindUntil: Long
        get() = preferences.getLong(KEY_BLIND_UNTIL, 0L)
        set(value) = preferences.edit().putLong(KEY_BLIND_UNTIL, value.coerceAtLeast(0L)).apply()

    /**
     * Primeira reconexão da janela de cegueira atual. Numa janela juntada (2ª queda antes de a 1ª vencer) `blindUntil` anda para
     * a última reconexão e esta fica na primeira: o robô enxergou nesse intervalo, e o que ele viu e não chegou a gravar ainda
     * nasceu no escuro. 0 = sem registro (janela de uma queda só, ou gravada por versão anterior): vale `blindUntil`.
     */
    var blindResumeAt: Long
        get() = preferences.getLong(KEY_BLIND_RESUME_AT, 0L)
        set(value) = preferences.edit().putLong(KEY_BLIND_RESUME_AT, value.coerceAtLeast(0L)).apply()

    /** Duração (ms) da última parada medida pela janela de cegueira. */
    val lastBlindDurationMs: Long
        get() = synchronized(BLIND_LOCK) { preferences.getLong(KEY_BLIND_LAST_DURATION_MS, 0L) }

    /** Quantas janelas de cegueira foram registradas neste aparelho. */
    val blindWindowCount: Int
        get() = synchronized(BLIND_LOCK) { preferences.getInt(KEY_BLIND_COUNT, 0) }

    /** Soma das durações (ms) das janelas de cegueira registradas neste aparelho. */
    val blindTotalDurationMs: Long
        get() = synchronized(BLIND_LOCK) { preferences.getLong(KEY_BLIND_TOTAL_MS, 0L) }

    /** Maior duração (ms) de uma janela de cegueira registrada neste aparelho. */
    val maxBlindDurationMs: Long
        get() = synchronized(BLIND_LOCK) { preferences.getLong(KEY_BLIND_MAX_MS, 0L) }

    /** Leitura coerente dos contadores de quedas do ouvinte sob [BLIND_LOCK]. */
    fun blindStatsSnapshot(): BlindStatsSnapshot = synchronized(BLIND_LOCK) {
        BlindStatsSnapshot(
            windowCount = preferences.getInt(KEY_BLIND_COUNT, 0),
            totalDurationMs = preferences.getLong(KEY_BLIND_TOTAL_MS, 0L),
            maxDurationMs = preferences.getLong(KEY_BLIND_MAX_MS, 0L),
            lastDurationMs = preferences.getLong(KEY_BLIND_LAST_DURATION_MS, 0L),
        )
    }

    /**
     * Grava o sinal de vida (`lastAliveAt`). Sem [force], grava no máximo 1x por minuto
     * ([OperationalEventAge.HEARTBEAT_MIN_INTERVAL_MS]). Devolve `true` se gravou agora.
     *
     * Sem [at], o relógio é lido DENTRO da trava, junto da gravação. Um horário lido antes e gravado depois (a thread do vigia perde a
     * vez) pode passar por cima da liberação de uma pausa que aconteceu no meio e puxar o sinal de vida de volta para dentro dela
     * (caça K2a). Quem tem um horário próprio e já decidido (teste, desconexão, transição da pausa) o passa em [at].
     */
    fun recordAlive(at: Long? = null, force: Boolean = false): Boolean = synchronized(BLIND_LOCK) {
        val stamp = at ?: now()
        if (stamp <= 0L) return@synchronized false
        val previous = lastAliveAt
        if (!force && previous > 0L && stamp >= previous && stamp - previous < OperationalEventAge.HEARTBEAT_MIN_INTERVAL_MS) {
            return@synchronized false
        }
        preferences.edit().putLong(KEY_LAST_ALIVE_AT, stamp).apply()
        true
    }

    /**
     * Chamado em `onListenerConnected` antes da varredura:
     * - Se havia janela expirada (`at - blindUntil > 60 min`), limpa.
     * - Se [openWindow] (robô ligado e sem pausa geral) e `lastAliveAt > 0 && at > lastAliveAt`, abre `blindFrom..blindUntil`
     *   e registra a duração da parada. Se `!openWindow`, não abre janela (e limpa qualquer janela aberta).
     * - Em seguida grava o sinal de vida (`lastAliveAt = at`), mesmo com o robô desligado/pausado.
     * Devolve `true` se abriu uma janela de cegueira agora.
     *
     * Sem [at], o relógio é lido DENTRO da trava, junto da gravação (caça K3a, como [recordAlive] na K2a): um horário lido antes e
     * gravado depois pode passar por cima da liberação de uma pausa que aconteceu no meio. Quem decide [openWindow] a partir de
     * `paused` usa [recordListenerConnected], que segura a trava da pausa nas duas coisas.
     */
    fun onListenerConnectedHeartbeat(at: Long? = null, openWindow: Boolean = true): Boolean =
        connectHeartbeat(at, openWindow).opened

    /** Como [onListenerConnectedHeartbeat], mas devolve também o horário gravado (o que a janela e o diário usam). */
    fun connectHeartbeat(at: Long? = null, openWindow: Boolean = true): ListenerHeartbeat = synchronized(BLIND_LOCK) {
        val at = at ?: now()
        if (at <= 0L) return@synchronized ListenerHeartbeat(opened = false, at = at)
        val previousAlive = lastAliveAt
        val existingUntil = blindUntil
        val editor = preferences.edit()
        var opened = false
        val existingExpired = isBlindWindowStale(existingUntil, at)
        if (existingExpired) {
            editor.putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L)
        }
        // Nova queda com a janela anterior ainda válida (ex.: o fabricante mata o processo de novo logo depois de voltar):
        // JUNTA as janelas em vez de substituir, para não perder quem escreveu na primeira parada. O trecho em que o robô
        // enxergava entre as duas não pesa: ali as mensagens já foram vistas, e "nasceu no escuro" exige nunca vista.
        val barrier = mergeBarrierAt
        val pauseBetween = existingUntil > 0L && existingUntil < barrier
        val existingFrom = if (existingUntil > 0L && !existingExpired && !pauseBetween) blindFrom else 0L
        if (!openWindow) {
            editor.putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L)
        } else if (previousAlive > 0L && at > previousAlive) {
            val durationMs = at - previousAlive
            val nextCount = preferences.getInt(KEY_BLIND_COUNT, 0) + 1
            val nextTotal = preferences.getLong(KEY_BLIND_TOTAL_MS, 0L) + durationMs
            val nextMax = maxOf(preferences.getLong(KEY_BLIND_MAX_MS, 0L), durationMs)
            // Janela juntada: a 1ª reconexão (a gravada, ou o fim da janela anterior se ela veio de versão sem o registro).
            val resumedAt = if (existingFrom > 0L) {
                blindResumeAt.takeIf { it in 1 until existingUntil } ?: existingUntil
            } else {
                at
            }
            val nextUntil = if (existingFrom > 0L) maxOf(existingUntil, at) else at
            // O inicio de uma queda que nao junta por causa da pausa e o ultimo sinal de vida, sem max com a barreira: com o relogio
            // certo a liberacao da pausa ja puxou o sinal de vida para o fim dela (MessagingSettings), e com o relogio errado nao ha como
            // separar o que chegou na pausa do cliente real (CacaJ3Test, caca K1).
            editor.putLong(KEY_BLIND_FROM, if (existingFrom > 0L) minOf(existingFrom, previousAlive) else previousAlive)
                .putLong(KEY_BLIND_UNTIL, nextUntil)
                .putLong(KEY_BLIND_RESUME_AT, resumedAt)
                .putLong(KEY_BLIND_LAST_DURATION_MS, durationMs)
                .putInt(KEY_BLIND_COUNT, nextCount)
                .putLong(KEY_BLIND_TOTAL_MS, nextTotal)
                .putLong(KEY_BLIND_MAX_MS, nextMax)
            opened = true
        }
        editor.putLong(KEY_LAST_ALIVE_AT, at)
        if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else editor.commit()
        ListenerHeartbeat(opened = opened, at = at)
    }

    // Sinal ou janela gravados com relógio adiantado além da tolerância ficam presos no futuro até o relógio alcançá-los.
    private fun isFutureBeyondTolerance(stamp: Long, at: Long): Boolean =
        stamp > 0L && at > 0L && stamp > at && stamp - at > FUTURE_GENERATION_TOLERANCE_MS

    // Janela gravada com relógio adiantado além da tolerância é limpa ao voltar o relógio, para não "acordar" horas depois.
    private fun isBlindWindowStale(until: Long, at: Long): Boolean =
        until > 0L && at > 0L && (
            at - until > OperationalEventAge.BLIND_ANSWER_LIMIT_MS ||
                until - at > FUTURE_GENERATION_TOLERANCE_MS
            )

    /**
     * Limpa a janela se já passou mais de 60 min desde `blindUntil` ou se o fim ficou no futuro além da tolerância, e
     * puxa `lastAliveAt` para o instante lido sob a trava se ficou no futuro além da tolerância (num único `apply()`).
     * Sem [at], o relógio é lido DENTRO da trava (como [recordAlive] na caça K2a). Devolve `true` se limpou a janela.
     */
    fun clearBlindWindowIfExpired(at: Long? = null): Boolean = synchronized(BLIND_LOCK) {
        val stamp = at ?: now()
        if (stamp <= 0L) return@synchronized false
        val until = blindUntil
        val staleWindow = isBlindWindowStale(until, stamp)
        val staleAlive = isFutureBeyondTolerance(lastAliveAt, stamp)
        if (!staleWindow && !staleAlive) return@synchronized false
        val editor = preferences.edit()
        if (staleWindow) {
            editor.putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L)
        }
        if (staleAlive) {
            editor.putLong(KEY_LAST_ALIVE_AT, stamp)
        }
        editor.apply()
        staleWindow
    }

    /** Devolve a janela `(blindFrom, blindUntil)` ativa em [at], limpando-a em disco se venceu ou ficou no futuro além da tolerância. */
    fun activeBlindWindow(at: Long = now()): Pair<Long, Long> = synchronized(BLIND_LOCK) {
        val from = blindFrom
        val until = blindUntil
        if (isBlindWindowStale(until, at)) {
            preferences.edit().putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L).apply()
            return@synchronized 0L to 0L
        }
        if (OperationalEventAge.blindWindowActive(from, until, at)) from to until else 0L to 0L
    }

    /** Primeira reconexão da janela ativa em [at] (ver [blindResumeAt]); `blindUntil` quando não há registro; 0 sem janela, limpando-a em disco se venceu ou ficou no futuro além da tolerância. */
    fun activeBlindResumeAt(at: Long = now()): Long = synchronized(BLIND_LOCK) {
        val from = blindFrom
        val until = blindUntil
        if (isBlindWindowStale(until, at)) {
            preferences.edit().putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L).apply()
            return@synchronized 0L
        }
        if (!OperationalEventAge.blindWindowActive(from, until, at)) return@synchronized 0L
        blindResumeAt.takeIf { it in from..until } ?: until
    }

    /** Leitura atômica da janela ativa `(blindFrom, blindUntil, resumedAt)` em [at] sob uma única aquisição de [BLIND_LOCK], limpando-a em disco se venceu ou ficou no futuro além da tolerância. */
    fun activeBlindWindowSnapshot(at: Long = now()): BlindWindowSnapshot = synchronized(BLIND_LOCK) {
        val from = blindFrom
        val until = blindUntil
        if (isBlindWindowStale(until, at)) {
            preferences.edit().putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L).apply()
            return@synchronized BlindWindowSnapshot.NONE
        }
        if (!OperationalEventAge.blindWindowActive(from, until, at)) return@synchronized BlindWindowSnapshot.NONE
        BlindWindowSnapshot(
            from = from,
            until = until,
            resumedAt = blindResumeAt.takeIf { it in from..until } ?: until,
        )
    }

    /**
     * Fim de uma pausa do robô que NÃO foi a da dona (a do limite por hora, que vence sozinha). Uma janela de cegueira que terminou
     * ANTES dele nunca mais se junta a uma queda nova: juntar faria o início voltar por cima do tempo pausado, e o que chegou nele
     * (e não foi gravado) nunca se responde. A janela anterior NÃO se apaga: se a queda dela ainda está sendo atendida (ouvinte
     * conectado, pausa curta), os chats dela seguem respondidos. A barreira só cresce; com o relógio adiantado ela recusa juntar até
     * o relógio real alcançá-la, o que é a direção segura. [clearBlindWindow] a zera.
     */
    fun markPauseReleased(at: Long) = synchronized(BLIND_LOCK) {
        if (at > mergeBarrierAt) preferences.edit().putLong(KEY_BLIND_MERGE_BARRIER_AT, at).apply()
    }

    /**
     * Fim de uma pausa do limite por hora, em UMA gravação: a barreira de junção ([markPauseReleased]) em [at] e o sinal de vida
     * (só se já havia um sinal de vida): avança para [at] quando está atrás dele, e só recua para [clockNow] quando ficou no futuro
     * além de [FUTURE_GENERATION_TOLERANCE_MS] em relação a [clockNow] (evitando recuar um sinal de vida real mais novo que [at]
     * quando a liberação roda atrasada). [at] é o fim da pausa (`resumeAt`, ou o relógio atual em `clockWentBack`) e [clockNow] é o
     * instante atual do relógio (por padrão igual a [at]). `commit()` e não `apply()`: quem chama grava `paused = false` DEPOIS desta
     * gravação, e só pode fazê-lo se ela chegou ao disco. Um processo que morre entre as duas deixa o robô pausado e a liberação roda
     * de novo; rodar duas vezes não muda nada (a barreira só cresce e o sinal de vida só recua quando além da tolerância). Devolve
     * `true` se gravou (ou se nada havia a mudar) e `false` se o disco recusou: nesse caso nada foi gravado e a pausa não deve ser
     * liberada.
     */
    fun markPauseReleasedAndAlive(at: Long, clockNow: Long = at): Boolean = synchronized(BLIND_LOCK) {
        if (at <= 0L) return@synchronized true
        val editor = preferences.edit()
        if (at > mergeBarrierAt) editor.putLong(KEY_BLIND_MERGE_BARRIER_AT, at)
        val alive = lastAliveAt
        val staleFuture = isFutureBeyondTolerance(alive, clockNow)
        if (alive > 0L && (at > alive || staleFuture)) {
            editor.putLong(KEY_LAST_ALIVE_AT, if (staleFuture) clockNow else at)
        }
        editor.commit()
    }

    /**
     * A dona religa o robô: esquece a janela de cegueira ([clearBlindWindow]) e traz o sinal de vida para [at] (só se já havia um), em UMA
     * gravação. `commit()` pela mesma razão de [markPauseReleasedAndAlive]: quem chama só grava `paused = false` se esta chegou ao disco.
     */
    fun markOwnerResumed(at: Long): Boolean = synchronized(BLIND_LOCK) {
        val editor = preferences.edit().putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L)
            .putLong(KEY_BLIND_MERGE_BARRIER_AT, 0L)
        if (at > 0L && lastAliveAt > 0L) editor.putLong(KEY_LAST_ALIVE_AT, at)
        editor.commit()
    }

    private val mergeBarrierAt: Long
        get() = preferences.getLong(KEY_BLIND_MERGE_BARRIER_AT, 0L)

    /** Limpa a janela de cegueira (e a barreira de junção) sem apagar `lastAliveAt` nem o histórico de paradas. */
    fun clearBlindWindow() {
        synchronized(BLIND_LOCK) {
            val editor = preferences.edit().putLong(KEY_BLIND_FROM, 0L).putLong(KEY_BLIND_UNTIL, 0L).putLong(KEY_BLIND_RESUME_AT, 0L)
                .putLong(KEY_BLIND_MERGE_BARRIER_AT, 0L)
            if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else editor.commit()
        }
    }

    /**
     * Hora da última restauração ou limpeza total que esvaziou `outbox`. Falas próprias anteriores não podem ser
     * distinguidas de ecos do robô em conversas novas (`automationSince = 0`). Usa `commit()` (fora da thread
     * principal) para sobreviver a fechar o app; fica em "robot_watch" para sobreviver à limpeza de "messaging_safety".
     */
    fun recordOwnSpeechCutoff(at: Long): Boolean = synchronized(CUTOFF_LOCK) {
        val stamp = at.coerceAtLeast(0L)
        if (stamp <= 0L) {
            preferences.edit().remove(KEY_OWN_SPEECH_CUTOFF_AT).commit()
        } else {
            preferences.edit().putLong(KEY_OWN_SPEECH_CUTOFF_AT, stamp).commit()
        }
    }

    /**
     * Corte de fala própria ativo em [at], ou 0 se não há corte, se venceu, ou se ficou no futuro além de
     * [FUTURE_GENERATION_TOLERANCE_MS] (relógio adiantado corrigido: remove do disco para não voltar a valer depois).
     */
    fun activeOwnSpeechCutoff(at: Long = now()): Long = synchronized(CUTOFF_LOCK) {
        val cutoff = preferences.getLong(KEY_OWN_SPEECH_CUTOFF_AT, 0L)
        if (cutoff <= 0L) return@synchronized 0L
        if (at > 0L && (at - cutoff > OWN_SPEECH_CUTOFF_MAX_AGE_MS || cutoff - at > FUTURE_GENERATION_TOLERANCE_MS)) {
            preferences.edit().remove(KEY_OWN_SPEECH_CUTOFF_AT).apply()
            return@synchronized 0L
        }
        cutoff
    }

    companion object {
        private val listenerConnectedEvents = MutableSharedFlow<Boolean>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        /** Emite cada gravacao bem-sucedida de [lastKnownConnected], mesmo quando o valor em disco nao muda. */
        val listenerConnectedChanges: SharedFlow<Boolean> = listenerConnectedEvents.asSharedFlow()
        val BLIND_LOCK = Any()
        val CUTOFF_LOCK = Any()
        val STRIKES_LOCK = Any()
        val KEEP_ALIVE_LOCK = Any()
        val NEXT_TICK_LOCK = Any()
        val ALERT_LOCK = Any()
        val LAST_CONNECTED_LOCK = Any()
        const val FILE = "robot_watch"
        const val OWN_SPEECH_CUTOFF_MAX_AGE_MS = OperationalEventAge.OWN_OBSERVABLE_MS + OperationalEventAge.BLIND_ANSWER_LIMIT_MS
        const val MAX_REASON = 300
        const val KEY_LAST_CONNECTED = "listener_last_known_connected"
        const val KEY_STRIKES = "watchdog_disconnected_strikes"
        const val KEY_NEXT_TICK = "watchdog_next_tick_at"
        const val KEY_NEXT_TICK_ELAPSED = "watchdog_next_tick_elapsed"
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
        const val KEY_STOPPED_FOR_LICENSE = "keepalive_stopped_for_license"
        const val KEY_STOPPED_FOR_UNCONFIRMED_CLOCK = "keepalive_stopped_for_unconfirmed_clock"
        const val KEY_START_REFUSED = "keepalive_start_refused"
        const val KEY_PERMANENT_FAILURE = "keepalive_permanent_failure"
        const val KEY_LAST_ALIVE_AT = "listener_last_alive_at"
        const val KEY_BLIND_FROM = "blind_window_from"
        const val KEY_BLIND_UNTIL = "blind_window_until"
        const val KEY_BLIND_RESUME_AT = "blind_window_resume_at"
        const val KEY_BLIND_MERGE_BARRIER_AT = "blind_window_merge_barrier_at"
        const val KEY_BLIND_LAST_DURATION_MS = "blind_last_duration_ms"
        const val KEY_BLIND_COUNT = "blind_window_count"
        const val KEY_BLIND_TOTAL_MS = "blind_total_duration_ms"
        const val KEY_BLIND_MAX_MS = "blind_max_duration_ms"
        const val KEY_OWN_SPEECH_CUTOFF_AT = "outbox_cleared_own_cutoff_at"
    }
}

/** Foto atômica do estado do modo "robô ligado" em `robot_watch`. */
internal data class KeepAliveSnapshot(
    val failure: String?,
    val failureAt: Long,
    val stoppedForLicense: Boolean,
    val stoppedForUnconfirmedClock: Boolean,
    val startRefused: Boolean,
    val permanentFailure: Boolean,
)

/** Foto atômica do próximo alarme do vigia (parede + monotônico) em `robot_watch`. */
internal data class NextTick(
    val at: Long,
    val elapsed: Long,
)

/** Foto atômica do aviso ativo e da guarda de som em `robot_watch`. */
internal data class ActiveAlertSnapshot(
    val kind: String?,
    val resumeAt: Long,
    val lastSoundAt: Long,
)

/** Foto atômica dos contadores de quedas do ouvinte em `robot_watch`. */
internal data class BlindStatsSnapshot(
    val windowCount: Int,
    val totalDurationMs: Long,
    val maxDurationMs: Long,
    val lastDurationMs: Long,
)

/** Foto atômica da janela de cegueira ativa e de sua 1ª reconexão em `robot_watch`. */
internal data class BlindWindowSnapshot(
    val from: Long,
    val until: Long,
    val resumedAt: Long,
) {
    val isActive: Boolean get() = from > 0L && until > from

    companion object {
        val NONE = BlindWindowSnapshot(from = 0L, until = 0L, resumedAt = 0L)
    }
}

/** O que a reconexão do ouvinte gravou: se abriu uma janela de cegueira e o horário (`lastAliveAt`) que ela usou. */
internal data class ListenerHeartbeat(val opened: Boolean, val at: Long)

/**
 * Reconexão do ouvinte: decide se abre a janela de cegueira (robô ligado e sem pausa geral) e grava o sinal de vida, tudo sob a
 * trava operacional, a MESMA que a pausa e a liberação da pausa seguram (caça K3a). Antes a decisão ficava solta: uma pausa por
 * limite liberada entre a leitura de `paused` e a gravação deixava o sinal de vida voltar para dentro dela, e uma pausa que começava
 * ali deixava a janela terminar depois do início da pausa. A ordem das travas é sempre operacional -> `BLIND_LOCK` (a liberação e o
 * setter de `paused` já a seguem), então não há espera circular. Ler `paused` primeiro libera uma pausa vencida (puxa o sinal de
 * vida e a barreira para o fim dela); o relógio é lido depois, dentro da trava do sinal de vida.
 */
internal fun recordListenerConnected(settings: MessagingSettings, state: RobotWatchState): ListenerHeartbeat =
    settings.underOperationalLock {
        val openWindow = settings.operationalEnabled && !settings.paused
        state.connectHeartbeat(openWindow = openWindow)
    }

/** "Parou sem avisar": quantas vezes o processo morreu com o robô conectado e ligado. */
internal data class StoppedWithoutWarningCounts(
    val total: Int = 0,
    val withKeepAlive: Int = 0,
    val withoutKeepAlive: Int = 0,
    val lastAt: Long = 0L,
)
