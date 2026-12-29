package com.barberflow.app.messaging

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.DataMaintenanceLock
import java.util.concurrent.atomic.AtomicLong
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

    /** Costura de teste: relógio monotônico (não volta com ajuste de hora do celular). */
    @Volatile internal var clock: () -> Long = SystemClock::elapsedRealtime

    /** Trava externa só de [reconcile]: ordem fixa `reconcileLock -> (operationalLock | RobotAlerts.LOCK | startStopLock | alarmLock)`. */
    private val reconcileLock = Any()

    /** Pedir e parar sob a MESMA trava (folha): nunca adquire `operationalLock`, `BLIND_LOCK`, `RobotAlerts.LOCK` ou `reconcileLock`. */
    private val startStopLock = Any()

    /** Pedidos de início (token -> instante monotônico) que o serviço ainda não atendeu com `startForeground`. */
    private val pendingStartTokens = LinkedHashMap<Long, Long>()
    private val startSequence = AtomicLong(0L)
    @Volatile private var lastForegroundRefusedSequence = 0L

    /** O serviço em primeiro plano está ativo neste processo (só com a flag ligada)? */
    internal fun isRunning(): Boolean = enabled() && RoboLigadoService.isRunning

    private fun pruneExpiredPendingLocked(now: Long) {
        val iterator = pendingStartTokens.entries.iterator()
        while (iterator.hasNext()) {
            val age = now - iterator.next().value
            if (age !in 0 until PENDING_TTL_MS) {
                iterator.remove()
            }
        }
        while (pendingStartTokens.size > MAX_PENDING_TOKENS) {
            val oldest = pendingStartTokens.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    /**
     * Há um `startForegroundService` que ainda não chegou ao `startForeground`? Parar o serviço NESSA janela derruba o
     * processo no Android 10 e 11 ("did not then call Service.startForeground"). Cada pedido vence sozinho depois de
     * [PENDING_TTL_MS] (o processo pode ter morrido entre pedir e o serviço subir; nada fica preso para sempre).
     */
    internal fun isStartPending(): Boolean = synchronized(startStopLock) {
        pruneExpiredPendingLocked(clock())
        pendingStartTokens.isNotEmpty()
    }

    /** O serviço entrou em primeiro plano (ou desistiu): só remove o token válido de um pedido real (ignora `START_STICKY` sem extra). */
    internal fun startHandled(token: Long?) {
        if (token == null || token <= 0L) return
        synchronized(startStopLock) {
            pendingStartTokens.remove(token)
        }
    }

    /** Só para teste: esquece qualquer início pendente e o estado em execução de um teste anterior. */
    internal fun resetPendingForTest() {
        synchronized(startStopLock) {
            pendingStartTokens.clear()
            lastForegroundRefusedSequence = 0L
        }
        RoboLigadoService.setRunningForTest(false)
    }

    /**
     * Chamado por [RoboLigadoService] quando `enterForeground()` conclui com sucesso.
     * Só então limpa o diagnóstico anterior, eventual marca de recusa e trava de falha permanente.
     */
    internal fun recordForegroundSuccess(context: Context) {
        val app = context.applicationContext
        synchronized(startStopLock) {
            RobotWatchState(app).recordKeepAliveForegroundSuccess()
        }
    }

    /**
     * Chamado por [RoboLigadoService] quando `startForeground` falha depois que `startForegroundService` foi aceito.
     * Sob [startStopLock] para não correr contra a limpeza feita no retorno de [start].
     */
    internal fun recordForegroundRefusal(
        context: Context,
        reason: String,
        markRefused: Boolean,
        permanentFailure: Boolean = false,
    ) {
        val app = context.applicationContext
        synchronized(startStopLock) {
            if (markRefused) {
                lastForegroundRefusedSequence = startSequence.get()
            }
            val startRefused = if (!permanentFailure && markRefused) {
                val settings = MessagingSettings(app)
                // Lê o estado sem `operationalLock` para não aninhar `startStopLock -> operationalLock -> BLIND_LOCK`
                // nem disparar liberação horária com `.commit()` na thread principal; lê o limite da hora antes de
                // `pausedAsStored` para não perder uma expiração concorrente.
                val hourlyPause = settings.pausedOnlyForHourlyLimitAsStored
                enabled() && settings.operationalEnabled && (!settings.pausedAsStored || hourlyPause)
            } else {
                null
            }
            RobotWatchState(app).recordKeepAliveForegroundRefusal(
                reason = reason,
                permanentFailure = permanentFailure,
                startRefused = startRefused,
            )
        }
    }

    /**
     * Chamado por [RoboLigadoService] quando a licença expira após `startForeground`.
     * Quem chama calcula [unconfirmedClock] fora de [startStopLock] (pode usar `runBlocking`).
     */
    internal fun recordLicenseStopped(context: Context, unconfirmedClock: Boolean) {
        val app = context.applicationContext
        synchronized(startStopLock) {
            if (!MessagingSettings(app).operationalEnabled) return
            RobotWatchState(app).setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = unconfirmedClock,
            )
        }
    }

    /**
     * Pede o serviço e devolve `true` se o pedido foi aceito. Nunca lança: o Android recusa o início em segundo plano
     * (Android 12+) e isso é esperado. Barato de propósito (não lê a licença; quem confere é o próprio serviço, em
     * segundo plano, depois de cumprir o prazo do `startForeground`). Em falha grava o motivo e evita repetir o mesmo
     * registro a cada rodada.
     */
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        val attempt: Long
        var recordedFailureKind: String? = null
        val failure: Exception? = synchronized(startStopLock) {
            if (!enabled()) {
                RobotWatchState(app).clearKeepAliveRetryFlags()
                return false
            }
            if (!MessagingSettings(app).operationalEnabled) {
                RobotWatchState(app).keepAliveStartRefused = false
                return false
            }
            val now = clock()
            attempt = startSequence.incrementAndGet()
            pruneExpiredPendingLocked(now)
            while (pendingStartTokens.size >= MAX_PENDING_TOKENS) {
                val oldest = pendingStartTokens.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
            // Marca ANTES de pedir: um stop concorrente já enxerga o início a caminho.
            pendingStartTokens[attempt] = now
            val intent = Intent(app, RoboLigadoService::class.java).putExtra(EXTRA_START_TOKEN, attempt)
            try {
                starter(app, intent)
                null
            } catch (error: Exception) {
                pendingStartTokens.remove(attempt) // recusado: não vai haver `startForeground` para atender este pedido
                val settings = MessagingSettings(app)
                val watchState = RobotWatchState(app)
                val failureKind = error.javaClass.simpleName.ifBlank { "Exception" }
                // Lê sem `operationalLock` nem liberação horária com `.commit()` na thread principal; lê o limite da hora
                // antes de `pausedAsStored` para não perder uma expiração concorrente.
                val hourlyPause = settings.pausedOnlyForHourlyLimitAsStored
                val startRefused = settings.operationalEnabled && (!settings.pausedAsStored || hourlyPause)
                if (watchState.recordKeepAliveStartFailure(failureKind, startRefused)) {
                    recordedFailureKind = failureKind
                }
                error
            }
        }
        if (failure == null) {
            synchronized(startStopLock) {
                // Só apaga a marca de recusa: nunca mexe em keepAliveStoppedForLicense nem limpa keepAliveFailure /
                // keepAlivePermanentFailure antes de enterForeground() realmente dar certo no serviço.
                if (lastForegroundRefusedSequence < attempt) {
                    RobotWatchState(app).keepAliveStartRefused = false
                }
            }
            return true
        }
        recordedFailureKind?.let { Log.w(TAG, "modo robô ligado recusado: $it") }
        return false
    }

    /**
     * Para o serviço (robô desligado de vez ou licença acabou). Nunca lança.
     *
     * Com um início ainda pendente NÃO chama `stopService`: o serviço, assim que cumpre o `startForeground`, confere
     * sozinho se o robô ainda deve rodar e se desliga (por `stopSelfResult(startId)`). Todo chamador daqui só para
     * quando o robô NÃO deve rodar, então a conferência dele chega à mesma conclusão sem a corrida.
     */
    fun stop(context: Context) {
        if (!enabled()) return
        val app = context.applicationContext
        synchronized(startStopLock) {
            if (isStartPending()) {
                Log.i(TAG, "início do modo robô ligado pendente: o serviço se desliga sozinho depois do startForeground")
                return
            }
            try {
                app.stopService(Intent(app, RoboLigadoService::class.java))
            } catch (error: Exception) {
                Log.w(TAG, "não consegui parar o modo robô ligado: ${error.javaClass.simpleName}")
            }
        }
    }

    private data class InvalidLicenseOutcome(
        val status: RobotLicenseRead,
        val unconfirmedClock: Boolean,
    )

    /**
     * Trata `INVALID` fora de [startStopLock] e de `RobotAlerts.LOCK` (ordem fixa de travas):
     * roda rodada da licença e dispara `7101` (quando deve avisar) antes de cancelar os lembretes,
     * preservando-os se a licença se recuperar durante `licenseRound` ou `stillInvalid` (inclusive `UNREADABLE`).
     */
    private fun handleInvalidLicenseOutsideStartStopLock(
        app: Context,
        settings: MessagingSettings,
        shouldRunByPause: () -> Boolean,
    ): InvalidLicenseOutcome {
        var unconfirmedClock = RobotWatchdog.expiredByUnconfirmedClock(app)
        if (unconfirmedClock) {
            return InvalidLicenseOutcome(RobotLicenseRead.INVALID, unconfirmedClock = true)
        }
        val shouldAlert = shouldRunByPause() && RobotAlerts.canPost(app)
        val view = if (shouldAlert) RobotWatchdog.licenseRound(app) else null
        var effectiveStatus = if (shouldAlert) readRobotLicenseStatus(app) else RobotLicenseRead.INVALID
        if (effectiveStatus == RobotLicenseRead.INVALID) {
            unconfirmedClock = if (shouldAlert) RobotWatchdog.expiredByUnconfirmedClock(app) else false
        }
        if (effectiveStatus == RobotLicenseRead.INVALID && !unconfirmedClock && shouldAlert) {
            RobotWatchdog.raiseLicenseAlert(app, settings, view) {
                readRobotLicenseStatus(app) == RobotLicenseRead.INVALID
            }
            effectiveStatus = readRobotLicenseStatus(app)
            if (effectiveStatus == RobotLicenseRead.INVALID) {
                unconfirmedClock = RobotWatchdog.expiredByUnconfirmedClock(app)
            }
        }
        if (effectiveStatus == RobotLicenseRead.INVALID && !unconfirmedClock && settings.operationalEnabled) {
            RobotWatchdog.cancelExpiredPlanReminders(app)
        }
        return InvalidLicenseOutcome(effectiveStatus, unconfirmedClock)
    }

    /**
     * Liga se o robô deve rodar, para se não deve. Lê a licença: chamar só fora da thread principal.
     *
     * Duas fases sob [reconcileLock] (ordem `reconcileLock -> operationalLock | RobotAlerts.LOCK | startStopLock | alarmLock`):
     * - Fase 1 (fora de [startStopLock]): libera pausa da hora vencida, lê licença, trata `INVALID` (rodada/aviso/lembretes) e limpa alerta de ativação.
     * - Fase 2 (sob [startStopLock], folha): re-lê estado fresco sem trava operacional e atualiza marcas + `start`/`stop`.
     */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        val watchState = RobotWatchState(app)
        val settings = MessagingSettings(app)
        synchronized(reconcileLock) {
            if (!enabled()) {
                synchronized(startStopLock) {
                    watchState.clearKeepAliveRetryFlags()
                }
                if (!settings.operationalEnabled) return
                var licenseStatus = readRobotLicenseStatus(app)
                var unconfirmedClock = false
                if (licenseStatus == RobotLicenseRead.INVALID) {
                    val outcome = handleInvalidLicenseOutsideStartStopLock(app, settings) {
                        robotShouldRunForPause(settings)
                    }
                    licenseStatus = outcome.status
                    unconfirmedClock = outcome.unconfirmedClock
                }
                when (licenseStatus) {
                    RobotLicenseRead.VALID -> {
                        RobotAlerts(app).clearActivationAlert()
                        synchronized(startStopLock) {
                            if (!settings.operationalEnabled) return
                            watchState.setKeepAliveLicenseState(
                                stoppedForLicense = false,
                                stoppedForUnconfirmedClock = false,
                            )
                        }
                    }
                    RobotLicenseRead.INVALID -> {
                        var cancelWatchdog = false
                        synchronized(startStopLock) {
                            if (!settings.operationalEnabled) return
                            cancelWatchdog = !unconfirmedClock
                            watchState.setKeepAliveLicenseState(
                                stoppedForLicense = true,
                                stoppedForUnconfirmedClock = unconfirmedClock,
                            )
                        }
                        if (cancelWatchdog) RobotWatchdog.cancel(app)
                    }
                    RobotLicenseRead.UNREADABLE -> Unit
                }
                return
            }
            if (!settings.operationalEnabled) {
                synchronized(startStopLock) {
                    watchState.clearKeepAliveFlags(clearPermanentFailure = false)
                    stop(app)
                }
                return
            }
            // Fase 1: operações lentas/travas externas ficam fora de startStopLock.
            val shouldRunByPause = robotShouldRunForPause(settings)
            var licenseStatus = readRobotLicenseStatus(app)
            var unconfirmedClock = false
            when (licenseStatus) {
                RobotLicenseRead.VALID -> RobotAlerts(app).clearActivationAlert()
                RobotLicenseRead.INVALID -> {
                    val outcome = handleInvalidLicenseOutsideStartStopLock(app, settings) { shouldRunByPause }
                    licenseStatus = outcome.status
                    unconfirmedClock = outcome.unconfirmedClock
                    if (licenseStatus == RobotLicenseRead.VALID) {
                        RobotAlerts(app).clearActivationAlert()
                    }
                }
                RobotLicenseRead.UNREADABLE -> Unit
            }
            // Fase 2: decisão final e transição sob startStopLock (reentrante para start/stop na mesma thread).
            var cancelWatchdog = false
            synchronized(startStopLock) {
                if (!enabled()) {
                    watchState.clearKeepAliveRetryFlags()
                    return
                }
                if (!settings.operationalEnabled) {
                    watchState.clearKeepAliveFlags(clearPermanentFailure = false)
                    stop(app)
                    return
                }
                val hourlyPause = settings.pausedOnlyForHourlyLimitAsStored
                val shouldRun = !settings.pausedAsStored || hourlyPause
                val snapshot = watchState.keepAliveSnapshot()
                when (licenseStatus) {
                    RobotLicenseRead.VALID -> {
                        // Limpa ANTES de start(): se o serviço subir já sem licença e religar a marca (RoboLigadoService), não a apaga.
                        val willStart = shouldRun && !snapshot.permanentFailure
                        watchState.setKeepAliveLicenseState(
                            stoppedForLicense = false,
                            stoppedForUnconfirmedClock = false,
                            startRefused = if (!willStart) false else null,
                        )
                        if (willStart) {
                            start(app)
                        } else if (!shouldRun) {
                            stop(app)
                        }
                    }
                    RobotLicenseRead.UNREADABLE -> {
                        // Erro passageiro de leitura: não limpa keepAliveStoppedForLicense nem religa um serviço parado por licença.
                        if (snapshot.stoppedForLicense || !shouldRun || snapshot.permanentFailure) {
                            watchState.keepAliveStartRefused = false
                            if (!shouldRun) stop(app)
                        } else {
                            start(app)
                        }
                    }
                    RobotLicenseRead.INVALID -> {
                        cancelWatchdog = !unconfirmedClock
                        watchState.setKeepAliveLicenseState(
                            stoppedForLicense = true,
                            stoppedForUnconfirmedClock = unconfirmedClock,
                            startRefused = false,
                        )
                        stop(app)
                    }
                }
            }
            if (cancelWatchdog) RobotWatchdog.cancel(app)
        }
    }

    internal const val EXTRA_START_TOKEN = "com.salaoemdia.app.keep_alive_start_token"
    private const val MAX_PENDING_TOKENS = 64
    private const val TAG = "KeepAlive"
    private const val PENDING_TTL_MS = 10_000L
}

internal enum class RobotLicenseRead { VALID, INVALID, UNREADABLE }

private fun readActivationLicenseStatus(context: Context): RobotLicenseRead =
    try {
        runBlocking {
            val activation = ActivationRuntime.get(context)
            activation.initialize()
            val view = activation.view()
            when (view.problem) {
                ActivationProblem.STORAGE -> if (view.storageCorrupted) {
                    Log.w("KeepAlive", "ativação corrompida (${view.problem})")
                    RobotLicenseRead.INVALID
                } else {
                    Log.w("KeepAlive", "licença ilegível (${view.problem}), mantendo o vigia")
                    RobotLicenseRead.UNREADABLE
                }
                ActivationProblem.NO_DEVICE_ID -> {
                    Log.w("KeepAlive", "licença ilegível (${view.problem}), mantendo o vigia")
                    RobotLicenseRead.UNREADABLE
                }
                else -> if (view.automationAllowed) RobotLicenseRead.VALID else RobotLicenseRead.INVALID
            }
        }
    } catch (error: Exception) {
        Log.w("KeepAlive", "licença ilegível, mantendo o vigia: ${error.javaClass.simpleName}")
        RobotLicenseRead.UNREADABLE
    }

/**
 * Lê a licença do robô na ativação local (arquivo; sem rede). Separada da costura para o teste chamar o padrão.
 *
 * "Não consegui LER" conta como licença VÁLIDA para tudo que usa [robotShouldRun]: o vigia e o aviso, mas também o
 * [RoboLigadoService] e o [KeepAlive.reconcile]. `ActivationController` nunca lança: uma falha de disco ou a falta de
 * identificador do aparelho vira `ActivationView(problem = STORAGE | NO_DEVICE_ID)` com `automationAllowed = false`, e
 * tratar isso como "licença acabou" cancelaria o vigia e pararia o serviço para sempre por um erro passageiro. Exceção:
 * `ActivationProblem.STORAGE` com `view.storageCorrupted == true` (arquivo corrompido, não falha passageira de leitura)
 * devolve [RobotLicenseRead.INVALID], e não [RobotLicenseRead.UNREADABLE]. Só uma ativação que FOI lida e não vale
 * (nunca ativada, código inválido, de outro aparelho, ou armazenamento corrompido) desliga as coisas. A porta real do
 * robô (`automationAllowed` no processador de respostas) segue fechada se a licença de fato não vale.
 */
internal fun readLicenseFromActivation(context: Context): Boolean =
    readActivationLicenseStatus(context) != RobotLicenseRead.INVALID

/** Costura de teste: a licença do robô. */
@Volatile
internal var robotLicenseProvider: (Context) -> Boolean = ::readLicenseFromActivation

/** Separa licença válida, licença inválida e falha passageira de leitura sem ignorar [robotLicenseProvider]. */
internal fun readRobotLicenseStatus(context: Context): RobotLicenseRead {
    val provider = robotLicenseProvider
    if (provider == ::readLicenseFromActivation) {
        return readActivationLicenseStatus(context)
    }
    return try {
        if (provider(context)) RobotLicenseRead.VALID else RobotLicenseRead.INVALID
    } catch (error: Exception) {
        Log.w("KeepAlive", "licença ilegível, mantendo o vigia: ${error.javaClass.simpleName}")
        RobotLicenseRead.UNREADABLE
    }
}

/**
 * Apagar os dados locais ou restaurar uma cópia desliga o robô: o aviso de parada, o modo "robô ligado" e o vigia
 * não podem ficar na bandeja/rodando até o próximo alarme. Cada passo nunca lança. Chamar DEPOIS de `clearLocalData`,
 * por [clearLocalDataAndStopRobotExtras] (e nunca de dentro de uma trava de `MessagingSettings`).
 */
internal fun stopRobotExtras(context: Context) {
    val app = context.applicationContext
    try {
        RobotAlerts(app).clear()
        RobotWatchState(app).clearKeepAliveFlags(clearPermanentFailure = true)
    } catch (error: RuntimeException) {
        Log.w("KeepAlive", "não consegui limpar o aviso: ${error.javaClass.simpleName}")
    }
    // Avisos de cliente e de horário são dado de cliente: não ficam na bandeja depois de apagar ou restaurar.
    OwnerNoticeDelivery.cancelAll(app)
    BatteryReminder.reset(app)
    try {
        TrialReminder(app).cancel()
    } catch (error: RuntimeException) {
        Log.w("KeepAlive", "não consegui cancelar o lembrete do teste: ${error.javaClass.simpleName}")
    }
    try {
        PaidReminder(app).cancel()
    } catch (error: RuntimeException) {
        Log.w("KeepAlive", "não consegui cancelar o lembrete do plano: ${error.javaClass.simpleName}")
    }
    RobotWatchdog.cancel(app)
    KeepAlive.stop(app)
    FileDispatcherCacheStore.clear(app)
    DataMaintenanceLock.notifyMaintenanceReset()
}

/**
 * Apagar os dados ou restaurar uma cópia: limpa as preferências do robô e DEPOIS para os extras (aviso, vigia, modo
 * "robô ligado"). A ordem importa: [KeepAlive.stop] não para um serviço cujo início ainda está pendente (derrubaria o
 * processo no Android 10 e 11) e confia que o serviço, ao subir, confira [robotShouldRun] e se desligue. Com as
 * preferências ainda sujas essa conferência dava "deve rodar" e o aviso fixo "Robô ligado" ficava preso na barra de
 * status. O `finally` garante que os extras param mesmo que a limpeza falhe (o erro continua subindo).
 */
internal fun clearLocalDataAndStopRobotExtras(context: Context, clearLocalData: () -> Unit) {
    try {
        clearLocalData()
    } finally {
        stopRobotExtras(context)
    }
}

/**
 * Abrir o app ou voltar a ele (primeiro plano) é o momento certo para religar o modo "robô ligado" e garantir o alarme
 * do vigia. Lê a licença: chamar fora da thread principal. Nunca lança.
 */
internal fun reconcileRobotExtras(context: Context) {
    val app = context.applicationContext
    try {
        KeepAlive.reconcile(app)
    } catch (error: RuntimeException) {
        Log.w("KeepAlive", "não consegui conferir o modo robô ligado: ${error.javaClass.simpleName}")
    }
    RobotWatchdog.ensureArmed(app)
}

/** O robô deve estar rodando (sem olhar licença)? Não está pausado, ou está apenas na pausa da hora (que volta sozinha). */
internal fun robotShouldRunForPause(settings: MessagingSettings): Boolean =
    settings.underOperationalLock { !settings.paused || settings.pausedOnlyForHourlyLimit() }

/** O robô deve estar rodando? A dona ligou (consentimento), não está pausado (exceto pausa da hora) e a licença vale. */
internal fun robotShouldRun(context: Context): Boolean {
    val app = context.applicationContext
    val settings = MessagingSettings(app)
    return settings.operationalEnabled && robotShouldRunForPause(settings) && robotLicenseProvider(app)
}
