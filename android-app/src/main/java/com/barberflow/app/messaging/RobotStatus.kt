package com.barberflow.app.messaging

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.isPaidEndingSoon
import com.barberflow.app.activation.isTrialEndingSoon
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.RobotStatusAttentionRow
import com.barberflow.app.data.resolveStoreTimeZone
import java.time.Instant
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"
const val UNSUPPORTED_ANDROID_ROBOT_MESSAGE =
    "O robô precisa do Android 9 ou mais novo para responder. A agenda funciona normalmente."

@Volatile
internal var robotSdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

internal fun isAndroidSupportedForRobot(sdkInt: Int = robotSdkIntProvider()): Boolean =
    sdkInt >= Build.VERSION_CODES.P

internal fun isWhatsAppBusinessInstalled(context: Context): Boolean = try {
    val pm = context.packageManager
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(WHATSAPP_BUSINESS_PACKAGE, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(WHATSAPP_BUSINESS_PACKAGE, 0)
    }
    // App desativado nas configurações do Android continua listado no PackageManager, mas com enabled = false.
    info.applicationInfo?.enabled ?: true
} catch (_: PackageManager.NameNotFoundException) {
    false
} catch (_: RuntimeException) {
    false
}

/**
 * O robô do WhatsApp está respondendo ou não? UMA resposta só, lida por Hoje e por Instalação, para as duas
 * telas nunca discordarem. O robô só está ativo quando TODOS os sinais estão a favor; basta um falhar para
 * a tela dizer "desligado".
 *
 * `paused` é o de [MessagingSettings] (o que o WhatsAppNotificationService obedece). O `paused` da tabela
 * `bot_settings` só vale para o simulador e não entra aqui.
 */
data class RobotStatus(
    /** Ativação válida neste aparelho (`ActivationView.automationAllowed`). */
    val licensed: Boolean,
    val notificationPermission: Boolean,
    val listenerConnected: Boolean,
    /** `MessagingSettings.operationalEnabled`: o consentimento do dono. */
    val operationalConsent: Boolean,
    val paused: Boolean,
    /** Mantido por compatibilidade; aguardando vínculo deixou de existir como alerta. */
    val awaitingLink: Int = 0,
    /** Conversas não bloqueadas que precisam da dona do salão (cadastro compartilhado, pausadas, atendimento humano ou corta-loop). */
    val pausedConversations: Int = 0,
    /** Conversas bloqueadas pela dona do salão (não geram alerta). */
    val blockedConversations: Int = 0,
    /** WhatsApp Business (`com.whatsapp.w4b`) instalado neste aparelho. */
    val whatsappBusinessInstalled: Boolean = true,
    /** Android 9 (API 28) ou mais novo, necessário para responder notificações do WhatsApp com segurança. */
    val androidSupported: Boolean = true,
    /** Avisos do robô (notificação no próprio celular) podem aparecer. Não entra em [isActive]: sem aviso o robô responde igual. */
    val alertsEnabled: Boolean = true,
    /** Fim do teste grátis ativo (`null` fora de teste ou com teste vencido). */
    val trialEndsAt: Instant? = null,
    /** Faltam 2 dias ou menos para o teste grátis ativo acabar. */
    val trialEndingSoon: Boolean = false,
    /** O teste grátis guardado neste aparelho já venceu (o robô parou, os dados continuam). */
    val trialExpired: Boolean = false,
    /** Código do aparelho já formatado (botão de enviar pelo WhatsApp na faixa de teste/plano vencido). */
    val deviceCode: String? = null,
    /** Fim do plano pago (ativo OU vencido, para a frase "Seu plano terminou em dd/MM"; `null` fora de plano pago). */
    val paidEndsAt: Instant? = null,
    /** Faltam 5 dias ou menos para o plano pago ativo acabar (só aí a faixa do painel aparece). */
    val paidEndingSoon: Boolean = false,
    /** O plano pago guardado neste aparelho já venceu (o robô parou, os dados continuam). */
    val paidExpired: Boolean = false,
    /** `false` quando a leitura das conversas falhou (diferencia falha de zero conversas de verdade). */
    val contagemConferida: Boolean = true,
    /** Detalhe de qual aviso está desligado (null em construções antigas cai em [alertsEnabled]). */
    val alertsState: RobotAlertsState? = null,
) {
    val isActive: Boolean get() =
        !paused &&
            operationalConsent &&
            notificationPermission &&
            listenerConnected &&
            licensed &&
            whatsappBusinessInstalled &&
            androidSupported
    val needsAttention: Boolean get() = pausedConversations > 0
    val unsupportedAndroidMessage: String? get() = if (androidSupported) null else UNSUPPORTED_ANDROID_ROBOT_MESSAGE
    val effectiveAlertsState: RobotAlertsState get() =
        alertsState ?: if (alertsEnabled) RobotAlertsState.Enabled else RobotAlertsState.StopAlertsOff
}

/** Estado exibido na tela Conversas para cada conversa observada. */
enum class ConversationDisplayState { ROBOT_ACTIVE, OWNER_TOOK_OVER, NEEDS_YOU, BLOCKED }

/** Clientes ligados a mais de uma conversa não bloqueada. */
fun sharedClientIds(bindings: List<MessagingBindingEntity>): Set<String> {
    val firstOwner = HashMap<String, String>()
    val duplicated = HashSet<String>()
    for (binding in bindings) {
        if (binding.blocked) continue
        val clientId = binding.clientId ?: continue
        val previous = firstOwner[clientId]
        if (previous == null) {
            firstOwner[clientId] = binding.conversationId
        } else if (previous != binding.conversationId) {
            duplicated.add(clientId)
        }
    }
    return duplicated
}

fun conversationDisplayState(
    binding: MessagingBindingEntity,
    session: ConversationSessionEntity?,
    sharedClients: Set<String> = emptySet(),
    now: Long = System.currentTimeMillis(),
): ConversationDisplayState {
    val expired = pauseExpired(binding, now, session)
    val effectivePaused = binding.paused && !expired
    val effectiveInvalidStreak = if (expired) 0 else binding.invalidStreak
    val waitingHuman = session?.step == "HUMAN" && !expired
    return when {
        binding.blocked -> ConversationDisplayState.BLOCKED
        binding.clientId != null && binding.clientId in sharedClients ->
            ConversationDisplayState.NEEDS_YOU
        effectiveInvalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT || waitingHuman ->
            ConversationDisplayState.NEEDS_YOU
        effectivePaused -> ConversationDisplayState.OWNER_TOOK_OVER
        else -> ConversationDisplayState.ROBOT_ACTIVE
    }
}

/** Contagens atuais: conversas que precisam da dona do salão e conversas bloqueadas. */
data class ConversationStatusCounts(
    val needsYou: Int = 0,
    val blocked: Int = 0,
)

internal data class StatusCountsWindow(
    val counts: ConversationStatusCounts,
    val validFromNow: Long? = null,
    val validUntilNow: Long? = null,
) {
    fun isValidFor(now: Long): Boolean =
        (validFromNow == null || now >= validFromNow) &&
            (validUntilNow == null || now < validUntilNow)
}

private data class CachedStatusEntry(
    val generation: Long,
    val schemaVersion: Long,
    val window: StatusCountsWindow,
    val cachedAtMonotonicMs: Long,
) {
    fun isFresh(monotonicNowMs: Long): Boolean =
        monotonicNowMs >= cachedAtMonotonicMs &&
            monotonicNowMs - cachedAtMonotonicMs < STATUS_COUNTS_CACHE_MAX_TTL_MS
}

private class StatusCountsCache {
    val generation = AtomicLong(0L)
    val observerRegistered = AtomicBoolean(false)
    val observerLock = Any()
    @Volatile var entry: CachedStatusEntry? = null
}

/**
 * Cache single-process para o singleton [AppDatabase] (sem `enableMultiInstanceInvalidation`).
 *
 * Usa `InvalidationTracker.Observer` + `PRAGMA schema_version` (global no cabeçalho do SQLite) + janela de
 * vencimento das pausas + TTL monotônico curto para autocura caso algo escreva fora dos DAOs do Room.
 * Não usa `pragma_data_version` nem `total_changes()` porque ambos são contadores por conexão e podem divergir
 * entre leitores/escritor do pool WAL do Android.
 */
internal const val STATUS_COUNTS_CACHE_MAX_TTL_MS = 5_000L
private const val STATUS_COUNTS_SCHEMA_VERSION_SQL = "PRAGMA schema_version"

private val statusCountsCaches = WeakHashMap<AppDatabase, StatusCountsCache>()

private fun statusCountsCacheFor(db: AppDatabase): StatusCountsCache =
    synchronized(statusCountsCaches) {
        statusCountsCaches.getOrPut(db) { StatusCountsCache() }
    }

internal fun invalidateStatusCountsCache() {
    synchronized(statusCountsCaches) {
        for (cache in statusCountsCaches.values) {
            cache.generation.incrementAndGet()
            cache.entry = null
        }
    }
}

private fun ensureObserverRegistered(db: AppDatabase, cache: StatusCountsCache) {
    if (cache.observerRegistered.get()) return
    synchronized(cache.observerLock) {
        if (cache.observerRegistered.get()) return
        val generation = cache.generation
        try {
            db.invalidationTracker.addObserver(
                object : InvalidationTracker.Observer(arrayOf("messaging_bindings", "conversation_sessions")) {
                    override fun onInvalidated(tables: Set<String>) {
                        generation.incrementAndGet()
                    }
                },
            )
            cache.observerRegistered.set(true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Sem observer ativo, readConversationStatusCounts evita gravar no cache e consulta o banco direto.
        }
    }
}

private fun readSchemaVersion(db: AppDatabase): Long? = try {
    val sqlite: SupportSQLiteDatabase = db.openHelper.readableDatabase
    sqlite.query(STATUS_COUNTS_SCHEMA_VERSION_SQL).use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun sharedClientIdsFromAttentionRows(rows: List<RobotStatusAttentionRow>): Set<String> {
    val seen = HashSet<String>()
    val duplicated = HashSet<String>()
    for (row in rows) {
        if (row.blocked) continue
        val clientId = row.clientId ?: continue
        if (!seen.add(clientId)) duplicated.add(clientId)
    }
    return duplicated
}

internal fun evaluateStatusAttentionRows(
    rows: List<RobotStatusAttentionRow>,
    now: Long,
): StatusCountsWindow {
    val sharedClients = sharedClientIdsFromAttentionRows(rows)
    var needsYou = 0
    var blocked = 0
    var validFromNow: Long? = null
    var validUntilNow: Long? = null
    for (row in rows) {
        if (row.blocked) {
            blocked += row.rowCount
            continue
        }
        val clientId = row.clientId
        if (clientId != null && clientId in sharedClients) {
            needsYou += row.rowCount
            continue
        }
        val isHuman = row.sessionStep == "HUMAN"
        val isLoopBreakerWait = !row.paused &&
            row.pausedAt > 0L &&
            row.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT &&
            isHuman
        val isUnansweredHumanLimit = row.paused &&
            isHuman &&
            row.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT
        // Espelha pauseExpired() de ConversationBindings.kt e guarda a menor janela [validFromNow, validUntilNow).
        val canExpire = row.pausedAt > 0L &&
            row.pausedAt <= Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS &&
            ((row.paused && !isUnansweredHumanLimit) || isLoopBreakerWait)
        val expired = if (canExpire) {
            val expiry = row.pausedAt + PAUSE_AUTO_RESUME_MS
            if (expiry <= now) {
                val previousFrom = validFromNow
                validFromNow = if (previousFrom == null) expiry else maxOf(previousFrom, expiry)
                true
            } else {
                val previousUntil = validUntilNow
                validUntilNow = if (previousUntil == null) expiry else minOf(previousUntil, expiry)
                false
            }
        } else {
            false
        }
        if (!expired && (row.paused || row.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT || isHuman)) {
            needsYou += row.rowCount
        }
    }
    return StatusCountsWindow(
        counts = ConversationStatusCounts(needsYou = needsYou, blocked = blocked),
        validFromNow = validFromNow,
        validUntilNow = validUntilNow,
    )
}

internal suspend fun readConversationStatusCounts(
    db: AppDatabase,
    now: Long,
    monotonicNowMs: Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
    fetchRows: suspend () -> List<RobotStatusAttentionRow> = {
        db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
    },
): ConversationStatusCounts {
    val cache = statusCountsCacheFor(db)
    val wasRegistered = cache.observerRegistered.get()
    val firstSchemaVersion = readSchemaVersion(db)
    val schemaVersionBefore = if (firstSchemaVersion == null) {
        null
    } else if (wasRegistered) {
        firstSchemaVersion
    } else {
        ensureObserverRegistered(db, cache)
        readSchemaVersion(db)
    }
    val generationBefore = cache.generation.get()
    if (schemaVersionBefore != null) {
        val cached = cache.entry
        if (cached != null &&
            cached.generation == generationBefore &&
            cached.schemaVersion == schemaVersionBefore &&
            cached.isFresh(monotonicNowMs) &&
            cached.window.isValidFor(now)
        ) {
            return cached.window.counts
        }
    }
    val rows = fetchRows()
    val window = evaluateStatusAttentionRows(rows, now)
    if (schemaVersionBefore != null && cache.observerRegistered.get()) {
        val schemaVersionAfter = readSchemaVersion(db)
        val generationAfter = cache.generation.get()
        if (generationAfter == generationBefore && schemaVersionAfter == schemaVersionBefore) {
            cache.entry = CachedStatusEntry(generationBefore, schemaVersionBefore, window, monotonicNowMs)
        }
    }
    return window.counts
}

fun conversationStatusCounts(
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    now: Long = System.currentTimeMillis(),
): ConversationStatusCounts {
    val sharedClients = sharedClientIds(bindings)
    val sessionsByConversation = sessions.associateBy { it.conversationId }
    var needsYou = 0
    var blocked = 0
    for (binding in bindings) {
        when (conversationDisplayState(binding, sessionsByConversation[binding.conversationId], sharedClients, now)) {
            ConversationDisplayState.BLOCKED -> blocked++
            ConversationDisplayState.OWNER_TOOK_OVER, ConversationDisplayState.NEEDS_YOU -> needsYou++
            ConversationDisplayState.ROBOT_ACTIVE -> Unit
        }
    }
    return ConversationStatusCounts(needsYou = needsYou, blocked = blocked)
}

/** Compatibilidade com `instalacao/InstalacaoLogic.kt`: retorna `(semVínculo, pausadasOuHumanas)` ignorando bloqueados. */
fun conversationAttention(
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    now: Long = System.currentTimeMillis(),
): Pair<Int, Int> {
    val awaiting = bindings.count { !it.blocked && it.clientId == null }
    // Conjunto antes do laço: esta conta roda a cada 1,5 s com a tela Hoje aberta o dia inteiro.
    val sharedClients = sharedClientIds(bindings)
    val sessionsByConversation = sessions.associateBy { it.conversationId }
    val stopped = bindings.count { binding ->
        !binding.blocked && binding.clientId != null &&
            conversationDisplayState(binding, sessionsByConversation[binding.conversationId], sharedClients, now) !=
            ConversationDisplayState.ROBOT_ACTIVE
    }
    return awaiting to stopped
}

/** Lê o estado de fora da thread principal (arquivo de ativação, preferências, permissão e banco). */
suspend fun readRobotStatus(
    context: Context,
    db: AppDatabase,
    sdkInt: Int = robotSdkIntProvider(),
    now: Long = System.currentTimeMillis(),
): RobotStatus = withContext(Dispatchers.IO) {
    val settings = MessagingSettings(context)
    val activation = ActivationRuntime.get(context).also { it.initialize() }
    val view = activation.view()
    val licensed = view.automationAllowed
    val effectiveNow = activation.effectiveNow()
    // Só um teste ATIVO tem data de término para a faixa; vencido mostra a frase de "teste acabou" (trialExpired).
    val trialEndsAt = if (view.trialActive) view.expiresAt else null
    // Plano pago guarda o vencimento tanto ativo (faixa dos últimos 5 dias) quanto vencido ("terminou em dd/MM").
    val paidEndsAt = if (view.paidActive || view.paidExpired) view.expiresAt else null
    // Esta leitura roda a cada 1,5 s com a tela aberta: entrega aqui o aviso que a trava deixou gravado (fora dela) e,
    // se o robô voltou, apaga o aviso. Nunca derruba a leitura.
    try {
        val signal = settings.takeAlertSignal()
        if (signal != null) {
            // Já consumido: resolve o fuso e entrega em NonCancellable para não perder o sinal se a tela fechar no meio.
            withContext(NonCancellable) {
                val alertZone = if (signal is AlertSignal.HourlyPause) {
                    try {
                        resolveStoreTimeZone(db)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        DEFAULT_STORE_ZONE
                    }
                } else {
                    DEFAULT_STORE_ZONE
                }
                RobotAlerts(context, zone = { alertZone }).deliverSignal(settings, signal)
            }
            // Mesmo `Dispatchers.IO`: `withContext(NonCancellable)` não faz dispatch na saída e não checa o pai cancelado.
            currentCoroutineContext().ensureActive()
        }
        RobotAlerts(context).also {
            if (licensed) it.clearActivationAlert()
            it.clearIfRunning(settings, licensed = licensed)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        // O aviso é um extra: nunca derruba a leitura do estado.
        Log.w("RobotStatus", "não consegui entregar aviso na leitura do estado do robô: ${error.javaClass.simpleName}")
    }
    val (counts, contagemConferida) = try {
        readConversationStatusCounts(db, now) to true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A contagem das conversas é acessória: falha só nela não pode travar o estado nem a chave do robô.
        synchronized(statusCountsCaches) {
            statusCountsCaches[db]?.let {
                it.generation.incrementAndGet()
                it.entry = null
            }
        }
        ConversationStatusCounts() to false
    }
    val alertsState = RobotAlerts.alertsState(context)
    RobotStatus(
        licensed = licensed,
        notificationPermission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
        listenerConnected = settings.listenerConnected,
        operationalConsent = settings.operationalEnabled,
        paused = settings.paused,
        awaitingLink = 0,
        pausedConversations = counts.needsYou,
        blockedConversations = counts.blocked,
        whatsappBusinessInstalled = isWhatsAppBusinessInstalled(context),
        androidSupported = isAndroidSupportedForRobot(sdkInt),
        alertsEnabled = alertsState == RobotAlertsState.Enabled,
        trialEndsAt = trialEndsAt,
        trialEndingSoon = trialEndsAt != null && isTrialEndingSoon(trialEndsAt, effectiveNow),
        trialExpired = view.trialExpired,
        deviceCode = view.deviceCode,
        paidEndsAt = paidEndsAt,
        paidEndingSoon = view.paidActive && paidEndsAt != null && isPaidEndingSoon(paidEndsAt, effectiveNow),
        paidExpired = view.paidExpired,
        contagemConferida = contagemConferida,
        alertsState = alertsState,
    )
}

internal data class RobotStatusSample(
    val pollTick: Long = 0L,
    val status: RobotStatus? = null,
)

internal class RobotStatusPollState(
    val sample: State<RobotStatusSample>,
    private val startedSeq: AtomicLong,
) {
    fun currentStartedSeq(): Long = startedSeq.get()
}

@Composable
internal fun rememberRobotStatusSamples(db: AppDatabase): RobotStatusPollState {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val sample = remember(db) { mutableStateOf(RobotStatusSample()) }
    val startedSeq = remember(db) { AtomicLong(0L) }
    val pollState = remember(db) { RobotStatusPollState(sample = sample, startedSeq = startedSeq) }
    LaunchedEffect(db, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val seq = startedSeq.incrementAndGet()
                val read = try {
                    readRobotStatus(context, db)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                sample.value = RobotStatusSample(pollTick = seq, status = read)
                withContext(Dispatchers.Main.immediate) { delay(1500) }
            }
        }
    }
    return pollState
}

/**
 * Estado do robô para a tela: relido assim que a tela volta ao primeiro plano (o dono pode ter mexido nas
 * permissões do Android) e a cada 1,5 s enquanto ela está aberta. `null` = ainda não sei ou não consegui ler;
 * nunca tratar `null` como "ligado".
 */
@Composable
fun rememberRobotStatus(db: AppDatabase): State<RobotStatus?> {
    val pollState = rememberRobotStatusSamples(db)
    return remember(pollState) {
        derivedStateOf { pollState.sample.value.status }
    }
}
