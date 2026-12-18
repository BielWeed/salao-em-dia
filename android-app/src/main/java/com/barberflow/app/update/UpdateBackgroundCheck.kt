package com.barberflow.app.update

import android.app.Notification
import android.content.Context
import android.util.Log
import com.barberflow.app.BuildConfig
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/**
 * Checagem de nova versão em segundo plano pegando carona no alarme do vigia do robô (`RobotWatchdog`).
 *
 * Estratégia de tempo dentro do `goAsync()` do receptor do vigia (~10 s de orçamento no Android):
 * - Roda de forma síncrona na thread de fundo do vigia (mantendo o processo vivo durante o `goAsync()`,
 *   sem disparar alarme novo nem deixar thread solta sujeita ao congelamento do Android após `pending.finish()`).
 * - Usa [UpdateClient] com timeouts curtos (3 s conexão, 3 s leitura, 5 s teto HTTP) somados a um teto
 *   rígido de 6 s via executor daemon limitado ([networkExecutor] + `Future.get`), protegendo o orçamento
 *   de ~10 s do `goAsync()` mesmo se o DNS travar ignorando o `connectTimeout`.
 * - Frequência máxima de 1 vez a cada 1 h em carimbo próprio (`last_background_check_ms`); uma checagem
 *   recente ao abrir o app (`last_auto_check_ms`) também conta como checado sem misturar os dois carimbos.
 * - Canal não configurado, rede fora, 404 (ex.: repositório ainda sem canal), assinatura inválida ou
 *   timeout falham em silêncio: sem notificação, sem erro na tela e sem jamais quebrar o vigia.
 * - Nunca baixa nem instala sozinha.
 */
internal object UpdateBackgroundCheck {
    private const val TAG = "UpdateBackgroundCheck"

    const val INTERVAL_MS: Long = 1L * 60L * 60L * 1000L
    const val CONNECT_TIMEOUT_MS: Int = 3_000
    const val READ_TIMEOUT_MS: Int = 3_000
    const val HTTP_DEADLINE_NANOS: Long = 5_000_000_000L
    const val HARD_TIMEOUT_MS: Long = 6_000L

    private val inFlight = AtomicBoolean(false)

    private val networkExecutor = ThreadPoolExecutor(
        0,
        2,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { task ->
        Thread(task, "atualizacao-vigia").apply { isDaemon = true }
    }

    /** Costura de teste: abertura da conexão HTTPS usada pelo [UpdateClient]. */
    @Volatile
    internal var connectionOpener: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }

    /** Costura de teste opcional: substitui a chamada completa ao [UpdateClient] quando definida. */
    @Volatile
    internal var manifestFetcher: ((UpdateConfiguration, Int, () -> Long) -> VerifiedUpdate?)? = null

    /** Costura de teste: teto rígido de espera (ms) para a consulta de rede em segundo plano. */
    @Volatile
    internal var fetchTimeoutMs: Long = HARD_TIMEOUT_MS

    /** Costura de teste: substitui a entrega ao `NotificationManager` no [UpdateNotification]. */
    @Volatile
    internal var notificationNotifier: ((Int, Notification) -> Unit)? = null

    /**
     * Executa a limpeza de notificação já instalada e, se o canal estiver configurado e o intervalo de 1 h
     * tiver vencido, consulta o manifesto assinado e avisa no celular caso haja versão mais nova.
     *
     * Nunca lança e nunca adquire travas do robô. Devolve `true` apenas quando uma notificação foi postada.
     */
    fun runIfDue(context: Context): Boolean {
        return try {
            val appContext = context.applicationContext ?: context
            val installedVersion = UpdateRuntime.installedVersionCodeProvider()
            val notifications = UpdateNotification(appContext, notifier = notificationNotifier)
            // Mesmo dentro da janela de 1 h ou com canal desligado, limpa notificação de versão já instalada.
            notifications.clearIfInstalled(installedVersion)

            val activeConfig = UpdateRuntime.configProvider() ?: return false
            if (!inFlight.compareAndSet(false, true)) return false
            try {
                val clock = UpdateRuntime.clockMillis
                val store = SharedPrefsUpdateCheckStore(appContext)
                val backgroundStore = BackgroundCheckTimestampStore(store, clock)
                var fetchSucceeded = false
                val checker = UpdateAutoChecker(
                    manifestUrl = activeConfig.manifestUrl,
                    publicKey = activeConfig.publicKey,
                    store = backgroundStore,
                    now = clock,
                    intervalMs = INTERVAL_MS,
                    fetcher = { config ->
                        try {
                            fetchWithTimeout(config, installedVersion, clock).also {
                                fetchSucceeded = true
                            }
                        } catch (error: Exception) {
                            val code = diagnosticCodeFor(error)
                            Log.w(TAG, "checagem em segundo plano falhou ($code): ${error.javaClass.simpleName}")
                            runCatching { store.writeLastBackgroundDiagnostic(code) }
                            throw error
                        }
                    },
                )
                val candidate = checker.checkIfDue()
                if (!fetchSucceeded) return false

                val nowMs = clock()
                runCatching { store.writeLastBackgroundSuccessMs(nowMs) }
                val validCandidate = candidate?.takeIf {
                    it.versionCode > installedVersion && !isUpdateExpired(it, nowMs)
                }
                if (validCandidate != null) {
                    runCatching { store.writeLastBackgroundDiagnostic("available:${validCandidate.versionCode}") }
                    UpdateRuntime.publishBackgroundUpdate(appContext, validCandidate)
                    notifications.notifyIfNew(validCandidate, installedVersion)
                } else {
                    runCatching { store.writeLastBackgroundDiagnostic("up_to_date") }
                    runCatching { store.writeCachedUpdate(null) }
                    false
                }
            } finally {
                inFlight.set(false)
            }
        } catch (error: Exception) {
            Log.w(TAG, "checagem em segundo plano abortada: ${error.javaClass.simpleName}")
            false
        }
    }

    private fun fetchWithTimeout(
        config: UpdateConfiguration,
        installedVersion: Int,
        clock: () -> Long,
    ): VerifiedUpdate? {
        val custom = manifestFetcher
        val callable = Callable<VerifiedUpdate?> {
            if (custom != null) {
                custom(config, installedVersion, clock)
            } else {
                UpdateClient(
                    configuration = config,
                    connectTimeoutMs = CONNECT_TIMEOUT_MS,
                    readTimeoutMs = READ_TIMEOUT_MS,
                    deadlineNanos = HTTP_DEADLINE_NANOS,
                    open = connectionOpener,
                ).check(
                    packageName = BuildConfig.APPLICATION_ID,
                    currentVersion = installedVersion,
                    now = clock,
                )
            }
        }
        val future = networkExecutor.submit(callable)
        return try {
            future.get(fetchTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            throw timeout
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            // Só a falta de memória/pilha da própria máquina virtual sobe. Qualquer outro `Error` da rede (já houve
            // `AssertionError` saindo do HttpsURLConnection da plataforma) vira falha comum: a checagem de versão é um
            // extra pendurado no vigia e nunca pode derrubar o processo do robô.
            if (cause is VirtualMachineError) throw cause
            throw (cause as? Exception) ?: RuntimeException(cause)
        } catch (interrupted: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    private fun diagnosticCodeFor(error: Throwable): String = when {
        error is TimeoutException -> "timeout"
        else -> when (classifyUpdateError(error)) {
            UpdateErrorKind.SECURITY_REJECTED -> "security"
            UpdateErrorKind.OUT_OF_VALIDITY -> "validity"
            UpdateErrorKind.EXPIRED -> "expired"
            UpdateErrorKind.NETWORK -> "network"
        }
    }

    internal fun resetForTest() {
        connectionOpener = { it.openConnection() as HttpsURLConnection }
        manifestFetcher = null
        fetchTimeoutMs = HARD_TIMEOUT_MS
        notificationNotifier = null
    }
}

/**
 * Adaptador de carimbo para [UpdateAutoChecker] na abertura do app: lê a mais recente entre a última checagem da
 * abertura (ou manual) e a última checagem do vigia que deu CERTO (`last_background_success_ms`), ignorando carimbos
 * no futuro (relógio que voltou), e grava só o carimbo da abertura. Sem a leitura do vigia, abrir o app logo depois
 * de o vigia consultar repetia a rede à toa; usando só o carimbo de sucesso, uma falha do vigia não impede a abertura
 * de consultar.
 */
internal class StartupCheckTimestampStore(
    private val store: SharedPrefsUpdateCheckStore,
    private val now: () -> Long,
) : UpdateCheckTimestampStore {
    override fun readLastCheckMs(): Long {
        val currentNow = now()
        val lastOpen = store.readLastCheckMs().takeIf { it in 1L..currentNow } ?: 0L
        val lastBackground = store.readLastBackgroundSuccessMs().takeIf { it in 1L..currentNow } ?: 0L
        return maxOf(lastOpen, lastBackground)
    }

    override fun writeLastCheckMs(timestampMs: Long) {
        store.writeLastCheckMs(timestampMs)
    }
}

/**
 * Adaptador de carimbo para [UpdateAutoChecker] no modo segundo plano:
 * - leitura: considera tanto a última checagem em segundo plano quanto uma checagem recente ao abrir o app
 *   (ignorando carimbos no futuro caso o relógio do aparelho tenha voltado);
 * - escrita: grava apenas `last_background_check_ms`, preservando intacta a janela de 1 h da abertura.
 */
private class BackgroundCheckTimestampStore(
    private val store: SharedPrefsUpdateCheckStore,
    private val now: () -> Long,
) : UpdateCheckTimestampStore {
    override fun readLastCheckMs(): Long {
        val currentNow = now()
        val lastBackground = store.readLastBackgroundCheckMs().takeIf { it in 1L..currentNow } ?: 0L
        val lastOpen = store.readLastCheckMs().takeIf { it in 1L..currentNow } ?: 0L
        return maxOf(lastBackground, lastOpen)
    }

    override fun writeLastCheckMs(timestampMs: Long) {
        store.writeLastBackgroundCheckMs(timestampMs)
    }
}
