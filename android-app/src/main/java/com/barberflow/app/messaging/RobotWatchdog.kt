package com.barberflow.app.messaging

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.data.resolveStoreTimeZone
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateRuntime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/**
 * O vigia do robô (spec C): um alarme a cada ~10 minutos que funciona COM ou SEM o modo "robô ligado".
 *
 * - Ouvinte desconectado e com permissão: pede ao Android para religar ([AppStartup.recover], que nunca mexe em
 *   ouvinte conectado). Se na rodada seguinte ainda está desconectado, avisa a dona ([RobotAlertKind.DESCONECTADO]).
 * - Ouvinte conectado: não faz nada além de rearmar o próximo alarme.
 * - Sem a permissão de ler notificações, com o robô ligado (não pausado): avisa a dona na hora
 *   ([RobotAlertKind.PERMISSAO]), porque o Android não religa nada sem a permissão e, com o processo morto, ninguém
 *   chamaria `onListenerDisconnected`. Não é "no meio da configuração": todo caminho que liga o robô (guia, Instalação,
 *   painel de Conversas) exige a permissão, e durante a configuração o robô está pausado. Pausado ou nunca ligado: nada.
 *   Não consegui LER a lista de permissões (erro do sistema): nada, nem avisa nem tenta religar.
 * - Robô nunca ligado, ou licença acabou: para o modo "robô ligado" e cancela o alarme — exceto quando o vencimento vem
 *   de data do celular ainda não confirmada, caso em que o alarme continua para confirmar o vencimento ou, corrigida a
 *   data, tirar o aviso e religar o modo "robô ligado". Se o que acabou foi o teste grátis
 *   ([RobotAlertKind.TESTE_VENCIDO]) ou o plano pago ([RobotAlertKind.PLANO_VENCIDO]), o aviso diz isso em vez de
 *   "não está ativado".
 * - Planos com prazo (teste grátis e plano pago): a cada rodada grava o maior instante já visto (o relógio atrasado não
 *   devolve dias) e entrega o lembrete único quando entra na janela (2 dias para teste [TrialReminder]; 5 dias para
 *   plano pago [PaidReminder]).
 *
 * Sem WorkManager nem dependência nova: `setAndAllowWhileIdle` é inexato (no modo soneca o Android pode atrasar uns
 * 10 a 15 minutos) e isso basta para "avisar em até algumas dezenas de minutos".
 */
internal object RobotWatchdog {
    const val ACTION_TICK = "com.salaoemdia.app.ROBOT_WATCHDOG_TICK"
    const val INTERVAL_MS = 10 * 60_000L
    /** Um carimbo do próximo alarme mais distante que isto só pode vir de um relógio que andou para trás. */
    private const val MAX_AHEAD_MS = 2 * INTERVAL_MS
    /** Alarme apagado cuja hora já passou: espera o ouvinte acabar de se religar, em vez de contar uma queda que não houve. */
    private const val LATE_TICK_DELAY_MS = 60_000L
    private const val REQUEST_CODE = 7103
    /** Teto seguro (ms) dentro do orçamento de ~10 s do `goAsync()` do receptor do vigia. */
    private const val SAFE_RECEIVER_BUDGET_MS = 7_500L
    /** Margem mínima restante (ms) para executar trabalho local opcional (rodada da licença/banco) no vigia. */
    private const val MIN_LOCAL_OPTIONAL_BUDGET_MS = 500L
    /** Margem mínima restante (ms) necessária para disparar a checagem de atualização em segundo plano. */
    private const val MIN_UPDATE_CHECK_REMAINING_MS = 3_000L
    private const val TAG = "RobotWatchdog"

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "robo-vigia").apply { isDaemon = true } }

    /** Costura de teste: roda na hora. Por padrão, thread própria (lê a licença do disco e fala com o sistema). */
    @Volatile internal var background: (Runnable) -> Unit = { task -> worker.execute(task) }

    /** Costura de teste: relógio usado pelo vigia (sinal de vida e expiração da janela de cegueira). */
    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    /** Costura de teste: relógio monotônico usado para respeitar o orçamento de tempo de [run]. */
    @Volatile internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime

    /** Costura de teste: rodada da licença (grava maior instante já visto e dispara lembretes). */
    @Volatile internal var licenseRoundRunner: (Context) -> ActivationView? = ::runLicenseRound

    private fun pendingIntent(context: Context, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, RobotWatchdogReceiver::class.java).setAction(ACTION_TICK),
            flags or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * Alarme e carimbo mudam juntos: sem isto, [ensureArmed] poderia repor uma hora velha por cima da que a rodada acabou de
     * marcar, ou deixar um alarme para trás de um [cancel] simultâneo. Ninguém pega outra trava com esta na mão.
     */
    private val alarmLock = Any()

    /** Marca o próximo alarme para daqui a ~10 minutos, substituindo qualquer um que já existisse (nunca ficam dois). */
    fun arm(context: Context) {
        val app = context.applicationContext
        try {
            val alarms = app.getSystemService(AlarmManager::class.java) ?: return
            synchronized(alarmLock) {
                if (!MessagingSettings(app).operationalEnabled) return
                val pending = pendingIntent(app, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
                val elapsed = elapsedClock() + INTERVAL_MS
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsed, pending)
                RobotWatchState(app).recordNextTick(at = clock() + INTERVAL_MS, elapsed = elapsed)
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui armar o vigia: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Garante que há um alarme marcado, sem empurrá-lo para depois a cada abertura do app: marca de novo NA MESMA HORA que
     * já estava guardada (marcar por cima troca o alarme, nunca deixa dois). Não dá para perguntar ao Android se o alarme
     * existe: até o 14, "forçar parada" apaga o alarme e deixa vivo o PendingIntent, e quem confiava nele ficava sem vigia
     * (medido no 11, 13 e 14). Sem hora guardada que preste (nunca marcado, perdido há muito), começa outra contagem.
     */
    fun ensureArmed(context: Context) {
        val app = context.applicationContext
        try {
            synchronized(alarmLock) {
                if (!MessagingSettings(app).operationalEnabled) return
                val state = RobotWatchState(app)
                val keepAlive = state.keepAliveSnapshot()
                if (keepAlive.stoppedForLicense && !keepAlive.stoppedForUnconfirmedClock) return
                val now = clock()
                val elapsedNow = elapsedClock()
                val nextTick = state.nextTick()
                val next = nextTick.at
                val planned = nextTick.elapsed
                // Carimbo zerado (alarme já disparou ou nunca foi gravado), atrasado há muito (alarme perdido) OU marcado
                // para muito longe no futuro (relógio andou para trás): esperar o relógio alcançar deixaria o robô sem vigia.
                // Sem a contagem desde que o celular ligou, ou com a de antes de ele reiniciar, também.
                if (next <= 0L || now > next + INTERVAL_MS || next - now > MAX_AHEAD_MS ||
                    planned <= 0L || planned > elapsedNow + INTERVAL_MS
                ) {
                    arm(app)
                    return
                }
                val alarms = app.getSystemService(AlarmManager::class.java) ?: return
                val pending = pendingIntent(app, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
                val trigger = if (planned > elapsedNow) planned else elapsedNow + LATE_TICK_DELAY_MS
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui conferir o vigia: ${error.javaClass.simpleName}")
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        try {
            synchronized(alarmLock) {
                val pending = pendingIntent(app, PendingIntent.FLAG_NO_CREATE)
                if (pending != null) {
                    app.getSystemService(AlarmManager::class.java)?.cancel(pending)
                    pending.cancel()
                }
                RobotWatchState(app).recordNextTick(at = 0L, elapsed = 0L)
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui cancelar o vigia: ${error.javaClass.simpleName}")
        }
    }

    /** Lê e zera atomicamente os carimbos do próximo alarme sob [alarmLock], evitando apagar um `arm()` concorrente. */
    internal fun consumePendingTick(context: Context): Pair<Long, Long> {
        val app = context.applicationContext ?: context
        return synchronized(alarmLock) {
            val state = RobotWatchState(app)
            val tick = state.nextTick()
            if (tick.at != 0L || tick.elapsed != 0L) {
                state.recordNextTick(at = 0L, elapsed = 0L)
            }
            tick.at to tick.elapsed
        }
    }

    /**
     * Uma rodada do vigia. Roda FORA da thread principal. Nunca lança.
     * [countsAsRound] = false: chamada fora do alarme, que não prova 10 minutos de queda e por isso não conta nem avisa.
     */
    fun run(
        context: Context,
        expectedTickAt: Long? = null,
        countsAsRound: Boolean = true,
        expectedTickElapsed: Long? = null,
        goAsyncStartedElapsed: Long? = null,
    ) {
        val startedElapsed = elapsedClock()
        val budgetStartElapsed = goAsyncStartedElapsed ?: startedElapsed
        val app = context.applicationContext
        var robotActive = false
        var firstLicenseRoundView: ActivationView? = null
        try {
            val currentTime = clock()
            val watchState = RobotWatchState(app, now = clock)
            // O recebedor do alarme já consumiu os carimbos sob alarmLock e os passa aqui; chamada direta consome agora.
            val (expectedAt, expectedElapsed) = if (expectedTickAt == null) {
                val (consumedAt, consumedElapsed) = consumePendingTick(app)
                consumedAt to (expectedTickElapsed ?: consumedElapsed)
            } else {
                expectedTickAt to (expectedTickElapsed ?: 0L)
            }
            // Sinal de vida: só se a instância viva do serviço NESTE processo está conectada (marca em memória, nunca disco).
            // Continua gravando mesmo com o robô desligado ou pausado.
            val listenerUp = WhatsAppNotificationService.isLiveListenerConnected()
            if (listenerUp) {
                // Sem horário: o relógio é lido dentro da trava do sinal de vida (a liberação de uma pausa no meio da rodada não é desfeita).
                watchState.recordAlive()
            }
            val lateMs = when {
                expectedElapsed > 0L -> if (startedElapsed >= expectedElapsed) startedElapsed - expectedElapsed else -1L
                expectedAt > 0L -> (currentTime - expectedAt).coerceAtLeast(0L)
                else -> -1L
            }
            RobotDiary(app, now = clock).recordTick(
                lateMs = lateMs,
                bucket = RobotDiary.readBucket(app),
                batteryFree = RobotDiary.readBatteryFree(app),
                listenerUp = listenerUp,
            )
            // Sem horário: o relógio é lido dentro da trava (como recordAlive), sem regredir a liberação de uma pausa.
            watchState.clearBlindWindowIfExpired()
            val settings = MessagingSettings(app, now = { clock() })
            if (!settings.operationalEnabled) {
                cancel(app)
                KeepAlive.stop(app)
                watchState.clearKeepAliveFlags(clearPermanentFailure = false)
                // Robô desligado de vez (ou dados apagados): um aviso de parada que sobrou na bandeja perdeu o sentido.
                RobotAlerts(app, now = { clock() }).clear()
                BatteryReminder.cancel(app)
                return
            }
            // Rearma ANTES da leitura de licença e do trabalho pesado: se travar, lançar ou o processo morrer no meio,
            // o próximo alarme já está garantido (se não houver licença, cancela logo abaixo).
            arm(app)
            if (!robotLicenseProvider(app)) {
                // Perdeu a ativação com o robô ligado: avisa UMA vez antes de desligar o vigia e o modo ligado.
                // Com o robô já pausado pela dona, apenas desliga o vigia e o modo ligado sem levantar alarme. A pausa
                // do limite da hora volta sozinha: ali o robô ficaria calado sem licença e sem aviso, então avisa.
                // Teste grátis ou plano pago que acabou tem aviso próprio: "não está ativado" seria mentira.
                val shouldAlert = robotShouldRunForPause(settings)
                val view = if (shouldAlert) {
                    licenseRound(app).also { firstLicenseRoundView = it }
                } else {
                    null
                }
                // A dona pode ter ativado o aparelho durante licenseRound: confere de novo antes de avisar e desligar.
                if (!robotLicenseProvider(app)) {
                    if (shouldAlert) {
                        raiseLicenseAlert(app, settings, view) { !robotLicenseProvider(app) }
                    }
                    if (!robotLicenseProvider(app)) {
                        // Data do celular ainda em dúvida: o alarme fica. É ele que confirma o vencimento ou, corrigida a data,
                        // tira o aviso e volta a vigiar sem ninguém abrir o app.
                        val unconfirmedClock = expiredByUnconfirmedClock(app)
                        if (!unconfirmedClock) cancel(app)
                        watchState.setKeepAliveLicenseState(
                            stoppedForLicense = true,
                            stoppedForUnconfirmedClock = unconfirmedClock,
                            startRefused = false,
                        )
                        KeepAlive.stop(app)
                        // Sem licença o robô não roda: os lembretes de bateria, teste e plano perderam o sentido.
                        // Com data em dúvida, preserva os lembretes caso o relógio volte ao normal.
                        if (!unconfirmedClock) cancelExpiredPlanReminders(app)
                        return
                    }
                }
            }
            val licensed = licenseConfirmed(app)
            val shouldStartKeepAlive = shouldStartKeepAlive(settings)
            var triedKeepAlive = false
            if (licensed) {
                // Licença confirmada válida (não erro transitório de leitura): limpa eventual aviso de licença vencida
                // mesmo com ouvinte caído ou na pausa da hora, e religa o modo "robô ligado" se o dono não pausou.
                val snapshot = watchState.keepAliveSnapshot()
                val stoppedForLicense = snapshot.stoppedForLicense ||
                    snapshot.stoppedForUnconfirmedClock ||
                    RobotAlerts.isActivationKind(watchState.activeAlertSnapshot().kind)
                RobotAlerts(app).clearActivationAlert()
                if (stoppedForLicense) {
                    val willStart = shouldStartKeepAlive && !snapshot.permanentFailure
                    // Limpa ANTES de start(): se o serviço subir já sem licença e religar a marca, não a apaga.
                    watchState.setKeepAliveLicenseState(
                        stoppedForLicense = false,
                        stoppedForUnconfirmedClock = false,
                        startRefused = if (!willStart) false else null,
                    )
                    if (willStart) {
                        triedKeepAlive = true
                        // Recusado pelo Android: KeepAlive.start já transfere para keepAliveStartRefused.
                        KeepAlive.start(app)
                    }
                }
            }
            if (!KeepAlive.enabled()) {
                watchState.clearKeepAliveRetryFlags()
            } else if (!shouldStartKeepAlive) {
                watchState.keepAliveStartRefused = false
                KeepAlive.stop(app)
            } else {
                val latest = watchState.keepAliveSnapshot()
                if (!triedKeepAlive &&
                    !latest.stoppedForLicense &&
                    !RobotAlerts.isActivationKind(watchState.activeAlertSnapshot().kind) &&
                    !latest.permanentFailure &&
                    (latest.startRefused || (licensed && !KeepAlive.isRunning() && !KeepAlive.isStartPending()))
                ) {
                    KeepAlive.start(app)
                }
            }
            robotActive = true
            runRobotChecks(app, licensed, countsAsRound)
        } catch (error: Exception) {
            Log.w(TAG, "rodada do vigia falhou: ${error.javaClass.simpleName}")
        }
        if (robotActive) {
            if (firstLicenseRoundView == null) {
                val remainingBeforeLicenseMs = (SAFE_RECEIVER_BUDGET_MS - (elapsedClock() - budgetStartElapsed).coerceAtLeast(0L)).coerceAtLeast(0L)
                if (remainingBeforeLicenseMs < MIN_LOCAL_OPTIONAL_BUDGET_MS) {
                    Log.w(TAG, "rodada da licença pulada: orçamento restante ${remainingBeforeLicenseMs}ms")
                } else {
                    licenseRound(app)
                }
            }
            // Fora de qualquer trava e isolado em try/catch: uma falha de atualização nunca derruba o vigia.
            val elapsedMs = (elapsedClock() - budgetStartElapsed).coerceAtLeast(0L)
            val remainingBudgetMs = (SAFE_RECEIVER_BUDGET_MS - elapsedMs).coerceAtLeast(0L)
            if (remainingBudgetMs <= MIN_UPDATE_CHECK_REMAINING_MS) {
                Log.w(TAG, "checagem de atualização pulada: vigia consumiu ${elapsedMs}ms")
            } else {
                try {
                    UpdateBackgroundCheck.runIfDue(
                        app,
                        maxTimeoutMs = remainingBudgetMs.coerceAtMost(UpdateBackgroundCheck.HARD_TIMEOUT_MS),
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "checagem de atualização no vigia falhou: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    internal fun expiredByUnconfirmedClock(app: Context): Boolean = try {
        ActivationRuntime.get(app).expiredByUnconfirmedClock()
    } catch (error: Exception) {
        Log.w(TAG, "não consegui checar vencimento por relógio não confirmado: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
        false
    }

    /** Confirma que a ativação está válida de verdade (separa licença ativa de erro transitório de leitura). */
    internal fun licenseConfirmed(app: Context): Boolean = try {
        runBlocking {
            val activation = ActivationRuntime.get(app)
            activation.initialize()
            activation.view().automationAllowed
        }
    } catch (error: Exception) {
        Log.w(TAG, "não consegui confirmar a licença no vigia: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
        false
    }

    /**
     * Rodada dos planos com prazo, fora de qualquer trava do robô: grava o maior instante já visto e entrega o
     * lembrete único (teste grátis a 2 dias ou plano pago a 5 dias). Devolve a vista da ativação (para o chamador
     * saber se o teste ou plano acabou) ou `null` se não deu para ler. Nunca lança.
     */
    internal fun licenseRound(app: Context): ActivationView? = licenseRoundRunner(app)?.also { view ->
        reconcilePlanReminders(app, view)
    }

    /** Cancela os lembretes de bateria, teste e plano pago de forma isolada, sem segurar `startStopLock` nem `RobotAlerts.LOCK`. */
    internal fun cancelExpiredPlanReminders(app: Context) {
        try {
            BatteryReminder.cancel(app)
        } catch (error: RuntimeException) {
            Log.w(TAG, "não consegui cancelar o lembrete de bateria: ${error.javaClass.simpleName}")
        }
        try {
            TrialReminder(app).cancel()
        } catch (error: RuntimeException) {
            Log.w(TAG, "não consegui cancelar o lembrete do teste: ${error.javaClass.simpleName}")
        }
        try {
            PaidReminder(app).cancel()
        } catch (error: RuntimeException) {
            Log.w(TAG, "não consegui cancelar o lembrete do plano: ${error.javaClass.simpleName}")
        }
    }

    private fun isTransientReadError(view: ActivationView): Boolean =
        view.problem == ActivationProblem.NO_DEVICE_ID ||
            (view.problem == ActivationProblem.STORAGE && !view.storageCorrupted)

    private fun isSameActiveTrial(current: ActivationView, expectedLicenseId: UUID?): Boolean =
        expectedLicenseId != null &&
            current.initialized &&
            current.trialActive &&
            !current.clockJumpPending &&
            current.trialLicenseId == expectedLicenseId

    private fun isSameActivePaid(current: ActivationView, expectedLicenseId: UUID?): Boolean =
        expectedLicenseId != null &&
            current.initialized &&
            current.paidActive &&
            !current.clockJumpPending &&
            current.licenseId == expectedLicenseId

    /**
     * Tira da bandeja o lembrete de plano inativo ou vencido (sem apagar em falha transitória de leitura
     * ou vencimento por relógio ainda não confirmado, para não perder o aviso único já marcado enquanto
     * o disco se recupera ou a data é corrigida). Em renovação (`PAID -> PAID` ou `TRIAL -> TRIAL`),
     * remove também eventual aviso deixado pela licença anterior conferindo a vista viva sob trava
     * para não apagar um aviso recém-entregue da licença atual.
     */
    private fun reconcilePlanReminders(app: Context, view: ActivationView) {
        if (!view.initialized || isTransientReadError(view)) return
        if (expiredByUnconfirmedClock(app)) return
        val activation = if (view.trialActive || view.paidActive) ActivationRuntime.get(app) else null
        if (!view.trialActive) {
            try {
                TrialReminder(app).cancel()
            } catch (error: RuntimeException) {
                Log.w(TAG, "não consegui cancelar lembrete do teste no vigia: ${error.javaClass.simpleName}")
            }
        } else if (activation != null) {
            try {
                TrialReminder(app).cancelIfNotFor {
                    val current = activation.view()
                    if (current.initialized && !isTransientReadError(current) && current.trialActive) {
                        current.trialLicenseId?.toString()
                    } else {
                        null
                    }
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "não consegui reconciliar lembrete do teste no vigia: ${error.javaClass.simpleName}")
            }
        }
        if (!view.paidActive) {
            try {
                PaidReminder(app).cancel()
            } catch (error: RuntimeException) {
                Log.w(TAG, "não consegui cancelar lembrete do plano pago no vigia: ${error.javaClass.simpleName}")
            }
        } else if (activation != null) {
            try {
                PaidReminder(app).cancelIfNotFor {
                    val current = activation.view()
                    if (current.initialized && !isTransientReadError(current) && current.paidActive) {
                        current.licenseId?.toString()
                    } else {
                        null
                    }
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "não consegui reconciliar lembrete do plano pago no vigia: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun runLicenseRound(app: Context): ActivationView? = try {
        runBlocking {
            val activation = ActivationRuntime.get(app)
            activation.initialize()
            activation.checkpointClock()
            // Captura as gerações antes do retrato da licença: qualquer cancel() concorrente invalida a entrega.
            val trialGeneration = TrialReminder.currentGeneration()
            val paidGeneration = PaidReminder.currentGeneration()
            val view = activation.view()
            val effectiveNow = activation.effectiveNow()
            val storeZone = { businessZone(app) }
            TrialReminder(app, zone = storeZone).notifyIfDue(view, effectiveNow) {
                TrialReminder.currentGeneration() == trialGeneration &&
                    isSameActiveTrial(activation.view(), view.trialLicenseId)
            }
            PaidReminder(app, zone = storeZone).notifyIfDue(view, effectiveNow) {
                PaidReminder.currentGeneration() == paidGeneration &&
                    isSameActivePaid(activation.view(), view.licenseId)
            }
            view
        }
    } catch (error: Exception) {
        Log.w(TAG, "rodada da licença falhou: ${error.javaClass.simpleName}")
        null
    }

    /** Fuso do negócio para o dia no lembrete; qualquer falha cai no padrão de São Paulo. */
    internal fun businessZone(app: Context): ZoneId = try {
        runBlocking { resolveStoreTimeZone(AppDatabase.open(app)) }
    } catch (error: Exception) {
        Log.w(TAG, "não consegui ler fuso da loja para lembrete: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
        DEFAULT_STORE_ZONE
    }

    /** Fuso do negócio para o aviso de pausa da hora; falha ao ler o banco cai no padrão de São Paulo. */
    internal fun alertZone(app: Context): ZoneId = try {
        runBlocking { resolveStoreTimeZone(AppDatabase.open(app)) }
    } catch (error: Exception) {
        Log.w(TAG, "não consegui ler fuso da loja para aviso: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
        DEFAULT_STORE_ZONE
    }

    private fun runRobotChecks(app: Context, licensed: Boolean, countsAsRound: Boolean) {
        val settings = MessagingSettings(app, now = { clock() })
        // Lê `paused` antes do drain: na variante Play `shouldStartKeepAlive()` faz curto-circuito em
        // `KeepAlive.enabled()`, então uma pausa da hora vencida só é liberada (gravando `SIGNAL_CLEAR`) aqui.
        settings.paused
        val state = RobotWatchState(app)
        val batteryFree = RobotDiary.readBatteryFree(app)
        // Bateria liberada: o lembrete sai da bandeja mesmo com o robô pausado ou o ouvinte desconectado.
        if (batteryFree == true) BatteryReminder.cancel(app)
        // Algum aviso que ficou gravado sem ninguém entregar (o processo morreu entre a pausa e o aviso).
        RobotAlerts(app, now = { clock() }, zone = { alertZone(app) }).drain(settings)
        // Aviso de clientes sem resposta que ficou pendente no disco (processo morto no atraso de 1 s ou falha na entrega).
        BlindWindowNotice(app, now = clock).retryPending()
        // Parado por segurança: o sinal do aviso é consumido uma vez só e a bandeja some no reinício do celular, então um
        // aviso que não saiu (permissão ou canal bloqueados na hora) ou que se perdeu fica sem ninguém para refazê-lo.
        // `raise` não reposta o aviso que já está ativo, então isto só age quando ele de fato falta.
        val stoppedForSafety = settings.stoppedForSafety()
        if (stoppedForSafety) {
            RobotAlerts(app, now = { clock() }).raise(RobotAlertKind.FALHAS) {
                settings.alertStillApplies(RobotAlertKind.FALHAS)
            }
        }
        if (settings.listenerConnected) {
            state.disconnectedStrikes = 0
            // O robô responde: um aviso de queda ou de permissão que ficou na bandeja (postado numa corrida com a
            // reconexão) perdeu o sentido. Pausado: o aviso continua valendo, `clearIfRunning` confere.
            RobotAlerts(app, now = { clock() }).clearIfRunning(settings, licensed = licensed)
        }
        if (!stoppedForSafety) {
            // Mesmo princípio de FALHAS: PAUSA_HORA sobrevive a reinício e a falha de entrega enquanto a pausa valer.
            // `raise` não reposta o mesmo `hourlyResumeAt` (inclusive se a dona dispensou) nem sobrescreve aviso maior.
            val hourlyResumeAt = settings.hourlyLimitResumeAt()
            if (hourlyResumeAt != null) {
                // RobotAlerts.raise pré-verifica e resolve o fuso fora de LOCK; nunca acessa o banco segurando a trava do aviso.
                RobotAlerts(app, now = { clock() }, zone = { alertZone(app) })
                    .raise(RobotAlertKind.PAUSA_HORA, hourlyResumeAt) {
                        settings.alertStillApplies(RobotAlertKind.PAUSA_HORA, hourlyResumeAt)
                    }
            }
        }
        if (settings.listenerConnected) {
            // Versão simples sem "robô ligado": bateria com otimização é o que mais mata o robô (Xiaomi). Nunca lança.
            if (!settings.paused && batteryFree != true) BatteryReminder(app).check(batteryFree)
            return
        }
        when (listenerAccess(app)) {
            null -> return // o sistema falhou ao responder: sem prova de que a permissão sumiu
            false -> {
                // Robô ligado e sem permissão: parado para sempre até a dona liberar. Pausado: ela já sabe. A pausa da hora
                // volta sozinha (ela espera o robô às HH:mm), então sem permissão o robô voltaria calado: avisa.
                if (robotShouldRunForPause(settings)) {
                    RobotAlerts(app).raise(RobotAlertKind.PERMISSAO) { settings.alertStillApplies(RobotAlertKind.PERMISSAO) }
                }
                return
            }
            true -> Unit
        }
        val strikes = state.recordDisconnectedStrike(
            countsAsRound = countsAsRound,
            stillDisconnected = { !settings.listenerConnected },
        )
        // Tenta religar ANTES de levantar aviso: uma falha ao pedir o religar nunca impede o aviso abaixo.
        try {
            AppStartup.recover(app)
        } catch (error: Exception) {
            Log.w(TAG, "pedido de religar no vigia falhou: ${error.javaClass.simpleName}")
        }
        if (settings.listenerConnected) {
            state.disconnectedStrikes = 0
            RobotAlerts(app).clearIfRunning(settings, licensed = licensed)
            return
        }
        // Pausada pela dona ou por segurança: ela já sabe, e não é queda. Só religa, em silêncio. A pausa da hora volta
        // sozinha: o ouvinte caído a deixaria voltar calada, então avisa.
        if (countsAsRound && strikes >= 1 && robotShouldRunForPause(settings)) {
            RobotAlerts(app).raise(RobotAlertKind.DESCONECTADO) { settings.alertStillApplies(RobotAlertKind.DESCONECTADO) }
        }
    }

    /**
     * A hora do celular mudou — um dos poucos momentos em que o Android deixa ligar o modo "robô ligado" com o app
     * fechado. Se o robô parou por licença vencida (ou há aviso de ativação na bandeja), ou se uma pausa da hora acabou
     * de vencer/recuar, roda o vigia inteiro (sem contar rodada nem mexer em `disconnectedStrikes`) para confirmar a
     * licença, limpar `PAUSA_HORA` e reconciliar o serviço. Se só houve recusa anterior ao ligar o modo "robô ligado",
     * tenta [KeepAlive.start] com licença válida ou roda o fluxo padrão de licença expirada se ela caiu.
     */
    fun onClockChanged(context: Context, goAsyncStartedElapsed: Long? = null) {
        val app = context.applicationContext
        try {
            val state = RobotWatchState(app)
            val keepAlive = state.keepAliveSnapshot()
            val activeAlert = state.activeAlertSnapshot()
            if (keepAlive.stoppedForLicense || RobotAlerts.isActivationKind(activeAlert.kind)) {
                run(app, countsAsRound = false, goAsyncStartedElapsed = goAsyncStartedElapsed)
                return
            }
            val settings = MessagingSettings(app)
            val wasHourlyPauseStored = settings.operationalEnabled && settings.pausedOnlyForHourlyLimitAsStored
            val hadHourlyAlert = activeAlert.kind == RobotAlertKind.PAUSA_HORA.name
            val hourlyPauseReleased = if (wasHourlyPauseStored) !settings.paused else false
            if (hourlyPauseReleased) {
                run(app, countsAsRound = false, goAsyncStartedElapsed = goAsyncStartedElapsed)
                return
            }
            if (settings.operationalEnabled && (wasHourlyPauseStored || hadHourlyAlert)) {
                if (settings.hasAlertSignalStored) {
                    RobotAlerts(app, zone = { alertZone(app) }).drain(settings)
                }
                if (!settings.pausedAsStored) {
                    RobotAlerts(app).clearIfRunning(settings)
                }
            }
            if (keepAlive.startRefused) {
                if (!settings.operationalEnabled || !shouldStartKeepAlive(settings)) {
                    state.keepAliveStartRefused = false
                    return
                }
                if (robotLicenseProvider(app)) {
                    if (state.keepAlivePermanentFailure) {
                        state.keepAliveStartRefused = false
                    } else {
                        KeepAlive.start(app)
                    }
                } else {
                    run(app, countsAsRound = false, goAsyncStartedElapsed = goAsyncStartedElapsed)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "mudança de hora no vigia falhou: ${error.javaClass.simpleName}")
        }
    }

    private fun shouldStartKeepAlive(settings: MessagingSettings): Boolean =
        KeepAlive.enabled() && robotShouldRunForPause(settings)

    internal fun raiseLicenseAlert(
        app: Context,
        settings: MessagingSettings,
        view: ActivationView?,
        stillInvalid: () -> Boolean,
    ) {
        if (!RobotAlerts.canPost(app)) return
        val kind = when {
            view?.trialExpired == true -> RobotAlertKind.TESTE_VENCIDO
            view?.paidExpired == true -> RobotAlertKind.PLANO_VENCIDO
            else -> RobotAlertKind.ATIVACAO
        }
        RobotAlerts(app).raise(kind) {
            settings.alertStillApplies(kind) &&
                robotShouldRunForPause(settings) &&
                stillInvalid()
        }
    }

    /**
     * Celular reiniciado ou app atualizado: rearma o vigia, liga o modo "robô ligado" e já tenta religar o ouvinte se
     * ele ainda está desconectado com permissão ([AppStartup.recover]). Se a dona já tinha dado a permissão, o primeiro
     * alarme (daqui a ~10 minutos) já conta como segunda rodada: se 10 minutos depois ele ainda não voltou, tenta
     * religar de novo e avisa.
     *
     * [trayCleared]: a bandeja foi esvaziada pelo Android. É sempre verdade: no reinício ela nasce vazia e, na atualização
     * do app, o sistema cancela as notificações do pacote (REASON_PACKAGE_CHANGED), mesmo com EXTRA_REPLACING. Então o
     * "já avisei" gravado não vale mais e o vigia precisa poder avisar de novo.
     */
    fun onBootOrUpdate(context: Context, trayCleared: Boolean = true, packageReplaced: Boolean = false) {
        val app = context.applicationContext
        try {
            UpdateNotification.clearIfInstalled(app)
            if (packageReplaced) {
                UpdateNotification.forgetPendingAfterPackageReplaced(app)
                RobotWatchState(app).keepAlivePermanentFailure = false
            }
        } catch (error: Exception) {
            Log.w(TAG, "limpeza de aviso de atualização no boot falhou: ${error.javaClass.simpleName}")
        }
        try {
            if (!UpdateRuntime.selfUpdateEnabled()) {
                UpdateRuntime.clearInheritedUpdaterIfDisabled(app)
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "limpeza do atualizador herdado no boot falhou: ${error.javaClass.simpleName}")
        }
        if (trayCleared) {
            try {
                RobotAlerts(app).forgetAfterRebootOnce()
            } catch (error: Exception) {
                Log.w(TAG, "não consegui esquecer o aviso de antes do boot: ${error.javaClass.simpleName}")
            }
        }
        try {
            val settings = MessagingSettings(app)
            if (!settings.operationalEnabled) {
                synchronized(alarmLock) {
                    RobotWatchState(app).apply {
                        keepAliveStartRefused = false
                        recordNextTick(at = 0L, elapsed = 0L)
                    }
                }
                return
            }
            val state = RobotWatchState(app)
            // Limpa carimbos de tick anteriores ao boot/atualização e rearma sob alarmLock, sem janela para ensureArmed.
            synchronized(alarmLock) {
                state.recordNextTick(at = 0L, elapsed = 0L)
                arm(app)
            }
            if (!KeepAlive.enabled()) {
                state.keepAlivePermanentFailure = false
            }
            val shouldStartKeepAlive = shouldStartKeepAlive(settings)
            // No reinício com data errada o serviço morreria logo em seguida; marcar aqui garante que onClockChanged o religue.
            when (readRobotLicenseStatus(app)) {
                RobotLicenseRead.VALID -> {
                    val willStart = shouldStartKeepAlive && !state.keepAlivePermanentFailure
                    // Limpa ANTES de start(): se o serviço subir já sem licença e religar a marca, não a apaga.
                    state.setKeepAliveLicenseState(
                        stoppedForLicense = false,
                        stoppedForUnconfirmedClock = false,
                        startRefused = if (!willStart) false else null,
                    )
                    if (willStart) {
                        // Mesma regra de run(): só sobe sem pausa da dona (ou na pausa da hora, que volta sozinha).
                        // Se recusado pelo Android, KeepAlive.start liga keepAliveStartRefused para o vigia e a mudança de hora tentarem de novo.
                        KeepAlive.start(app)
                    }
                }
                RobotLicenseRead.UNREADABLE -> {
                    // Erro passageiro de leitura no boot: nunca apaga keepAliveStoppedForLicense nem religa um serviço
                    // parado por licença (nem com alerta de ativação ativo), para que a mudança de hora e a próxima rodada
                    // ainda saibam recuperá-lo.
                    val snapshot = state.keepAliveSnapshot()
                    if (snapshot.stoppedForLicense ||
                        RobotAlerts.isActivationKind(state.activeAlertSnapshot().kind) ||
                        !shouldStartKeepAlive ||
                        snapshot.permanentFailure
                    ) {
                        state.keepAliveStartRefused = false
                    } else {
                        KeepAlive.start(app)
                    }
                }
                RobotLicenseRead.INVALID -> {
                    val unconfirmedClock = expiredByUnconfirmedClock(app)
                    if (unconfirmedClock) {
                        state.setKeepAliveLicenseState(
                            stoppedForLicense = true,
                            stoppedForUnconfirmedClock = true,
                            startRefused = false,
                        )
                        return
                    } else {
                        // Não usa shouldStartKeepAlive: no modo Play e na pausa horária o robô ainda precisa avisar.
                        val shouldAlert = robotShouldRunForPause(settings) && RobotAlerts.canPost(app)
                        val view = if (shouldAlert) licenseRound(app) else null
                        var postRoundStatus = if (shouldAlert) readRobotLicenseStatus(app) else RobotLicenseRead.INVALID
                        var postRoundUnconfirmed = if (postRoundStatus == RobotLicenseRead.INVALID && shouldAlert) {
                            expiredByUnconfirmedClock(app)
                        } else {
                            false
                        }
                        if (postRoundStatus == RobotLicenseRead.INVALID && !postRoundUnconfirmed && shouldAlert) {
                            raiseLicenseAlert(app, settings, view) {
                                readRobotLicenseStatus(app) == RobotLicenseRead.INVALID
                            }
                            postRoundStatus = readRobotLicenseStatus(app)
                            if (postRoundStatus == RobotLicenseRead.INVALID) {
                                postRoundUnconfirmed = expiredByUnconfirmedClock(app)
                            }
                        }
                        if (postRoundStatus == RobotLicenseRead.INVALID) {
                            if (!postRoundUnconfirmed) cancel(app)
                            state.setKeepAliveLicenseState(
                                stoppedForLicense = true,
                                stoppedForUnconfirmedClock = postRoundUnconfirmed,
                                startRefused = false,
                            )
                            if (!postRoundUnconfirmed) cancelExpiredPlanReminders(app)
                            return
                        }
                        if (postRoundStatus != RobotLicenseRead.INVALID) {
                            if (!settings.operationalEnabled) {
                                cancel(app)
                                KeepAlive.stop(app)
                                state.clearKeepAliveFlags(clearPermanentFailure = false)
                                RobotAlerts(app).clear()
                                BatteryReminder.cancel(app)
                                return
                            }
                            val canStartKeepAlive = shouldStartKeepAlive(settings)
                            when (postRoundStatus) {
                                RobotLicenseRead.VALID -> {
                                    RobotAlerts(app).clearActivationAlert()
                                    val willStart = canStartKeepAlive && !state.keepAlivePermanentFailure
                                    // Limpa ANTES de start(): se o serviço subir já sem licença e religar a marca, não a apaga.
                                    state.setKeepAliveLicenseState(
                                        stoppedForLicense = false,
                                        stoppedForUnconfirmedClock = false,
                                        startRefused = if (!willStart) false else null,
                                    )
                                    if (willStart) {
                                        KeepAlive.start(app)
                                    }
                                }
                                RobotLicenseRead.UNREADABLE -> {
                                    val snapshot = state.keepAliveSnapshot()
                                    if (snapshot.stoppedForLicense ||
                                        RobotAlerts.isActivationKind(state.activeAlertSnapshot().kind) ||
                                        !canStartKeepAlive ||
                                        snapshot.permanentFailure
                                    ) {
                                        state.keepAliveStartRefused = false
                                    } else {
                                        KeepAlive.start(app)
                                    }
                                }
                                RobotLicenseRead.INVALID -> Unit
                            }
                        }
                    }
                }
            }
            // Só conta a primeira "queda" se o ouvinte realmente não voltou: o Android costuma religá-lo ANTES de o
            // aviso de boot/atualização chegar aqui, e contar 1 com ele já conectado tiraria a tolerância de duas rodadas.
            val disconnectedWithAccess = if (listenerAccess(app) == true) {
                state.setDisconnectedStrikeIf(1) { !settings.listenerConnected }
            } else {
                state.disconnectedStrikes = 0
                false
            }
            if (disconnectedWithAccess) {
                AppStartup.recover(app)
                if (settings.listenerConnected) {
                    state.disconnectedStrikes = 0
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "boot do vigia falhou: ${error.javaClass.simpleName}")
        }
    }

    /** `true`/`false` = o sistema respondeu; `null` = ele falhou e não sei (nunca tratar como "permissão tirada"). */
    private fun listenerAccess(context: Context): Boolean? = try {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    } catch (_: RuntimeException) {
        null
    }
}

/** Recebe o alarme do vigia e o aviso de "celular ligou" / "app atualizado" / "hora mudou". Explícito, não exportado. */
class RobotWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isTick = action == RobotWatchdog.ACTION_TICK
        if (isTick && !tickInFlight.compareAndSet(false, true)) return
        var dispatched = false
        var pending: PendingResult? = null
        val finished = AtomicBoolean(false)
        try {
            // Hora prevista deste alarme (monotônica e de parede), consumida atomicamente sob alarmLock antes da fila de
            // fundo: ensureArmed sabe que não há mais alarme armado e nenhum arm() concorrente é apagado.
            val (expectedAt, expectedElapsed) = if (isTick) {
                try {
                    RobotWatchdog.consumePendingTick(context)
                } catch (error: Exception) {
                    Log.w("RobotWatchdog", "não consegui zerar carimbo do próximo vigia: ${error.javaClass.simpleName}")
                    0L to 0L
                }
            } else {
                0L to 0L
            }
            val work: (Long) -> Unit = when (action) {
                RobotWatchdog.ACTION_TICK -> { goAsyncStartedElapsed ->
                    RobotWatchdog.run(
                        context,
                        expectedAt,
                        expectedTickElapsed = expectedElapsed,
                        goAsyncStartedElapsed = goAsyncStartedElapsed,
                    )
                }
                Intent.ACTION_BOOT_COMPLETED -> { _ -> RobotWatchdog.onBootOrUpdate(context) }
                Intent.ACTION_MY_PACKAGE_REPLACED -> { _ -> RobotWatchdog.onBootOrUpdate(context, packageReplaced = true) }
                Intent.ACTION_TIME_CHANGED -> { goAsyncStartedElapsed ->
                    RobotWatchdog.onClockChanged(context, goAsyncStartedElapsed = goAsyncStartedElapsed)
                }
                else -> return
            }
            // goAsync mantém o receptor vivo enquanto a thread de fundo termina; fora de uma entrega real do Android
            // (chamada direta nos testes) ele devolve null.
            pending = goAsync()
            val goAsyncStartedElapsed = RobotWatchdog.elapsedClock()
            val pendingResult = pending
            RobotWatchdog.background(
                Runnable {
                    try {
                        work(goAsyncStartedElapsed)
                    } finally {
                        if (isTick) tickInFlight.set(false)
                        if (finished.compareAndSet(false, true)) pendingResult?.finish()
                    }
                },
            )
            dispatched = true
        } finally {
            if (!dispatched) {
                if (isTick) tickInFlight.set(false)
                if (finished.compareAndSet(false, true)) pending?.finish()
            }
        }
    }

    companion object {
        private val tickInFlight = AtomicBoolean(false)

        internal fun resetTickInFlightForTest() {
            tickInFlight.set(false)
        }
    }
}
