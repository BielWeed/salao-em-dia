package com.barberflow.app.update

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.barberflow.app.BuildConfig
import com.barberflow.app.messaging.StoppedWithoutWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.coroutineContext

/**
 * Coordena no processo o ciclo completo de atualizações dentro do app:
 * faxina de arquivos antigos ao abrir, checagem automática silenciosa (máx. 1 vez / 1 h),
 * consulta manual, download com progresso, conferência do APK e instalação via `PackageInstaller`.
 */
object UpdateRuntime {
    private val scopeLock = Any()
    private val confirmLock = Any()
    @Volatile
    private var workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var startupJob: Job? = null

    private val startupCleanupDone = AtomicBoolean(false)
    private val downloadActive = AtomicBoolean(false)
    private val permissionSettingsLaunchInFlight = AtomicBoolean(false)

    /**
     * `issuedAt` do manifesto que trouxe cada oferta que este processo já viu, por `versionCode` (caça K4a). O cache guarda UMA versão
     * só: quando a 7 o sobrescreve, o carimbo da 6, que a tela ainda mostra (esperando o diálogo do sistema), não pode se perder, senão
     * uma leitura atrasada trata a 6 como oferta sem carimbo e a retira. Só cresce para a mesma versão. Sempre sob [scopeLock].
     */
    private val offerStamps = HashMap<Int, Long>()

    @Volatile
    private var lastAppContext: Context? = null

    @Volatile
    private var activeSessionId: Int = -1

    @Volatile
    private var activeInstallUpdate: VerifiedUpdate? = null

    private data class ConsumedConfirmation(
        val intent: Intent,
        val sessionId: Int,
        val handoff: CompletableDeferred<Unit>?,
        val fromReceiverPause: Boolean = false,
    )

    private var isPanelResumed: Boolean = false
    private var panelLifecycleEpoch: Long = 0L
    private var pendingConfirmIntent: Intent? = null
    private var pendingConfirmForResume: Boolean = false
    private var pendingConfirmFromReceiverPause: Boolean = false
    private var pendingReceiverLaunchEpoch: Long? = null
    private var confirmationLaunchInFlight: Boolean = false
    private var lastConfirmationLaunchSessionId: Int = -1
    private var lastConfirmationLaunchAtMs: Long = -1L
    private val pendingConfirmHandoffs = ArrayList<CompletableDeferred<Unit>>()
    private var awaitingPermissionSettingsReturn: Boolean = false

    /** Janela curta para bloquear duplo-toque em "Tentar de novo" sem abandonar a sessão ativa. */
    internal const val CONFIRM_LAUNCH_COOLDOWN_MS: Long = 1_000L

    /** Atraso curto ao retomar após pausa com diálogo do receiver para o broadcast `STATUS_FAILURE_ABORTED` chegar antes de reabrir. */
    internal const val CONFIRM_REOPEN_SETTLE_DELAY_MS: Long = 600L

    /** Costura de teste para ajustar o atraso de estabilização ao reabrir confirmação após pausa do receiver. */
    @Volatile
    internal var confirmResumeReopenDelayMs: Long = CONFIRM_REOPEN_SETTLE_DELAY_MS

    /** Tempo máximo após abrir Ajustes para continuar a atualização sozinho se o Android 11+ encerrou o processo. */
    internal const val PERMISSION_RETURN_TIMEOUT_MS: Long = 10L * 60L * 1_000L

    /** Costura de teste/distribuição: desligada na versão Play (`BuildConfig.SELF_UPDATE_ENABLED == false`). */
    @Volatile
    internal var selfUpdateEnabled: () -> Boolean = { BuildConfig.SELF_UPDATE_ENABLED }

    private val _state = MutableStateFlow(initialStateFromBuildConfig())
    val state: StateFlow<UpdateCheckState> = _state.asStateFlow()

    private val _availableBannerUpdate = MutableStateFlow<VerifiedUpdate?>(null)
    val availableBannerUpdate: StateFlow<VerifiedUpdate?> = _availableBannerUpdate.asStateFlow()

    /**
     * Falhas que não se resolvem repetindo o mesmo APK em cache ou a mesma URL do manifesto:
     * exigem apagar o APK em cache e consultar o manifesto novamente.
     */
    internal val refetchReasons: Set<UpdateFailureReason> = setOf(
        UpdateFailureReason.INTEGRITY_FAILED,
        UpdateFailureReason.INVALID_PACKAGE,
        UpdateFailureReason.DOWNLOAD_SECURITY,
        UpdateFailureReason.DOWNLOAD_TOO_LARGE,
        UpdateFailureReason.DOWNLOAD_UNAVAILABLE,
        UpdateFailureReason.INSTALL_INCOMPATIBLE,
        UpdateFailureReason.INSTALL_BLOCKED,
        UpdateFailureReason.INSTALL_FAILED,
    )

    @Volatile
    internal var configProvider: () -> UpdateConfiguration? = ::configuredOrNull

    /** Costura de teste: substitui a consulta ao canal, devolvendo só a versão nova (sem o carimbo `issuedAt` do manifesto). */
    @Volatile
    internal var manifestFetcher: ((UpdateConfiguration) -> VerifiedUpdate?)? = null

    /**
     * Costura de teste, como [manifestFetcher], mas devolve também o `issuedAt` do manifesto lido ([ManifestReading]): é o que a
     * consulta de verdade sempre tem, com ou sem versão nova. Vale antes de [manifestFetcher].
     */
    @Volatile
    internal var manifestReader: ((UpdateConfiguration) -> ManifestReading)? = null

    @Volatile
    internal var apkDownloader: (File, VerifiedUpdate, (DownloadProgress) -> Unit, () -> Boolean) -> File =
        ::defaultDownloadApk

    @Volatile
    internal var apkValidator: (Context, File, Int) -> ApkValidationResult = ::defaultValidateApk

    @Volatile
    internal var canInstallChecker: (Context) -> Boolean = UpdateInstaller::canRequestPackageInstalls

    @Volatile
    internal var permissionSettingsOpener: (Context) -> Boolean = UpdateInstaller::openUnknownSourcesSettings

    @Volatile
    internal var sessionAbandoner: (Context, Int) -> Unit = UpdateInstaller::abandonSession

    private val defaultSessionInfoChecker: (Context, Int) -> Boolean = { context, sessionId ->
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.packageManager.packageInstaller.getSessionInfo(sessionId) != null
        }.getOrDefault(true)
    }

    /** Costura de teste: verifica fora das travas se a sessão ainda existe no `PackageInstaller`. */
    @Volatile
    internal var sessionInfoChecker: (Context, Int) -> Boolean = defaultSessionInfoChecker

    @Volatile
    private var syntheticTestSessionId: Int = -1

    private val defaultApkInstaller: (Context, File, Int, Int, (Int) -> Unit) -> Int = ::defaultInstallApk

    @Volatile
    internal var apkInstaller: (Context, File, Int, Int, (Int) -> Unit) -> Int = defaultApkInstaller

    @Volatile
    internal var clockMillis: () -> Long = System::currentTimeMillis

    @Volatile
    internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    internal var installedVersionCodeProvider: () -> Int = { BuildConfig.VERSION_CODE }

    init {
        UpdateInstaller.setEventListener(::handleInstallEvent)
    }

    internal fun configuredOrNull(): UpdateConfiguration? {
        if (!selfUpdateEnabled()) return null
        if (BuildConfig.UPDATE_MANIFEST_URL.isBlank() || BuildConfig.UPDATE_PUBLIC_KEY.isBlank()) {
            return null
        }
        return runCatching {
            UpdateConfiguration(BuildConfig.UPDATE_MANIFEST_URL, BuildConfig.UPDATE_PUBLIC_KEY)
        }.getOrNull()
    }

    /** Uma consulta ao canal: a versão nova (se houver) e o `issuedAt` do manifesto lido. As costuras de teste, quando definidas, mandam. */
    private fun readManifest(config: UpdateConfiguration): ManifestReading {
        manifestReader?.let { return it(config) }
        manifestFetcher?.let { return ManifestReading.withoutStamp(it(config)) }
        return defaultReadManifest(config)
    }

    private fun defaultReadManifest(config: UpdateConfiguration): ManifestReading =
        UpdateClient(config).read(
            packageName = BuildConfig.APPLICATION_ID,
            currentVersion = BuildConfig.VERSION_CODE,
            now = clockMillis,
        )

    private fun defaultDownloadApk(
        updatesDir: File,
        update: VerifiedUpdate,
        onProgress: (DownloadProgress) -> Unit,
        isCancelled: () -> Boolean,
    ): File = UpdateDownloader(updatesDir).download(
        update = update,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    private fun defaultValidateApk(
        appContext: Context,
        apkFile: File,
        expectedVersionCode: Int,
    ): ApkValidationResult = UpdateApkValidator.validateAndDeleteOnFailure(
        apkFile = apkFile,
        expectedVersionCode = expectedVersionCode,
        inspector = AndroidApkInspector(appContext),
    )

    private fun defaultInstallApk(
        appContext: Context,
        apkFile: File,
        expectedVersionCode: Int,
        previousSessionId: Int,
        onSessionCreated: (Int) -> Unit,
    ): Int = UpdateInstaller.install(
        context = appContext,
        apkFile = apkFile,
        expectedVersionCode = expectedVersionCode,
        previousSessionId = previousSessionId,
        onSessionCreated = onSessionCreated,
    )

    internal fun initialStateFromBuildConfig(): UpdateCheckState =
        if (configuredOrNull() == null) UpdateCheckState.NotConfigured else UpdateCheckState.Idle

    private fun isBusyState(state: UpdateCheckState): Boolean =
        state is UpdateCheckState.Checking ||
            state is UpdateCheckState.Preparing ||
            state is UpdateCheckState.Downloading ||
            state is UpdateCheckState.Verifying

    private fun isOperationRunningLocked(): Boolean =
        activeJob?.isActive == true || downloadActive.get() || isBusyState(_state.value)

    /**
     * Executa faxina (1 vez por processo) e checagem automática (máx. 1 vez / 1 h, só se configurado),
     * sempre em [workScope] (independente da aba atual) e sem propagar erro de rede.
     */
    suspend fun runStartupTasks(context: Context) {
        val job = withContext(Dispatchers.IO) {
            ensureStartupTasksStarted(context)
        }
        job.join()
    }

    internal fun ensureStartupTasksStarted(context: Context): Job {
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        return synchronized(scopeLock) {
            val existing = startupJob
            if (existing != null && existing.isActive) {
                existing
            } else {
                val job = workScope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]
                    try {
                        executeStartupTasks(appContext)
                    } finally {
                        synchronized(scopeLock) {
                            if (startupJob === self) {
                                startupJob = null
                            }
                        }
                    }
                }
                startupJob = job
                job.start()
                job
            }
        }
    }

    private fun executeStartupTasks(appContext: Context) {
        ensureStartupCleanup(appContext)
        if (!selfUpdateEnabled()) {
            clearInheritedUpdaterIfDisabled(appContext)
            return
        }
        val activeConfig = configProvider() ?: return
        val store = SharedPrefsUpdateCheckStore(appContext)
        val startupStore = StartupCheckTimestampStore(store, clockMillis)
        var fetchSucceeded = false
        // O que esta consulta leu do canal (inclusive o carimbo do manifesto quando não há versão nova).
        var reading: ManifestReading? = null
        val checker = UpdateAutoChecker(
            manifestUrl = activeConfig.manifestUrl,
            publicKey = activeConfig.publicKey,
            // A janela de 1 h conta também a consulta que o vigia acabou de fazer em segundo plano.
            store = startupStore,
            now = clockMillis,
            fetcher = { config ->
                val read = readManifest(config)
                if (!admitReading(appContext, read.issuedAt)) throw StaleManifestReadingException()
                reading = read
                fetchSucceeded = true
                read.update
            },
        )
        val candidate = checker.checkIfDue()
        if (fetchSucceeded) {
            val readingStamp = reading?.issuedAt ?: ManifestReading.UNKNOWN_ISSUED_AT
            val nowMs = clockMillis()
            val validCandidate = candidate?.takeIf {
                it.versionCode > installedVersionCodeProvider() && !isUpdateExpired(it, nowMs)
            }
            if (validCandidate != null) {
                val result = synchronized(scopeLock) {
                    val accepted = acceptReadingOfferLocked(appContext, validCandidate, readingStamp)
                    if (accepted.accepted) {
                        startupStore.commitSuccess(nowMs)
                    }
                    accepted
                }
                abandonSessionsOutsideLock(result.abandonedSession)
            } else {
                // Só retira o que a leitura PROVA retirado (K3b): a abertura que leu o manifesto velho enquanto o vigia anunciava o novo
                // não apaga a oferta, o cache nem o APK dele.
                var shouldClearNotice = false
                var expectedNotice: NotifiedNoticeSnapshot? = null
                val abandoned = synchronized(scopeLock) {
                    if (admitReading(appContext, readingStamp)) {
                        shouldClearNotice = true
                        val session = applyNoUpdateAvailable(appContext, nowMs, readingStamp)
                        clearCachedOfferIfWithdrawn(appContext, readingStamp)
                        expectedNotice = readNotifiedSnapshotLocked(store)
                        startupStore.commitSuccess(nowMs)
                        session
                    } else {
                        null
                    }
                }
                abandonSessionsOutsideLock(abandoned)
                // A consulta deu certo e o canal não oferece versão válida: o aviso da versão retirada sai da bandeja, como no
                // vigia. Sem isto a consulta gravava `last_check`, o vigia pulava a rede e o aviso ficava até 1 h a mais.
                val noticeSnapshot = expectedNotice
                if (shouldClearNotice && noticeSnapshot != null) {
                    clearWithdrawnNotice(appContext, readingStamp, noticeSnapshot)
                }
            }
        } else {
            val abandoned = synchronized(scopeLock) {
                if (!isOperationRunningLocked()) {
                    expireOfferOnScreenIfNeededLocked(appContext, clockMillis())
                } else {
                    null
                }
            }
            abandonSessionsOutsideLock(abandoned)
        }
    }

    internal data class NotifiedNoticeSnapshot(
        val versionCode: Int,
        val issuedAt: Long,
    )

    internal data class BackgroundNoUpdateResult(
        val admitted: Boolean,
        val noticeSnapshot: NotifiedNoticeSnapshot? = null,
    )

    private fun readNotifiedSnapshotLocked(store: SharedPrefsUpdateCheckStore?): NotifiedNoticeSnapshot? =
        store?.readLastNotifiedState()?.let {
            NotifiedNoticeSnapshot(
                versionCode = it.versionCode,
                issuedAt = it.manifestIssuedAt,
            )
        }

    /**
     * Consulta que deu certo e não achou versão válida: tira da bandeja o aviso de uma versão MAIOR que a instalada que o canal
     * já não oferece (ver [UpdateNotification.clearIfWithdrawn]). Só depois de resposta do canal: sem resposta não se sabe. [readingIssuedAt]
     * é o carimbo do manifesto que a consulta leu: leitura mais velha que o manifesto do aviso (ou sem carimbo) não limpa.
     * [expectedNotice], capturado sob [scopeLock], evita cancelar aviso mais novo ou republicado após soltar a trava. Nunca lança.
     */
    private fun clearWithdrawnNotice(
        context: Context?,
        readingIssuedAt: Long,
        expectedNotice: NotifiedNoticeSnapshot,
    ) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            UpdateNotification(target).clearIfWithdrawn(
                installedVersionCode = installedVersionCodeProvider(),
                readingIssuedAt = readingIssuedAt,
                expectedNotifiedVersionCode = expectedNotice.versionCode,
                expectedNotifiedIssuedAt = expectedNotice.issuedAt,
            )
        }
    }

    /**
     * Consulta concluída sem versão nova (ou versão retirada): tira o aviso e a oferta da tela, sem atrapalhar operação em curso.
     *
     * Toda oferta que a tela ainda mostra e o canal já não tem é RETIRADA: some da tela, do cache e do disco (o APK conferido). Isso
     * inclui `InstallFailed` por um motivo que se resolve repetindo (fora de [refetchReasons]: instalação cancelada, sem rede no
     * download, memória cheia): o botão "Tentar de novo" instalava do disco o APK retirado, sem consultar o canal (caça K2c). As falhas
     * de [refetchReasons] seguem na tela com o erro (o botão delas já consulta o canal). E inclui `AwaitingConfirmation`, com o
     * diálogo do sistema aberto: a sessão é abandonada (como em [checkForUpdates]), então o diálogo não instala mais nada e o botão da
     * tela não reabre a confirmação. Só se chega aqui com uma consulta que DEU CERTO (falha de rede nunca chama isto), e uma operação
     * em curso (baixando, conferindo) não é interrompida: ela termina e a próxima consulta decide.
     */
    private fun applyNoUpdateAvailable(context: Context?, nowMs: Long, readingIssuedAt: Long): AbandonedSession? {
        var abandoned: AbandonedSession? = null
        synchronized(scopeLock) {
            if (!isOperationRunningLocked()) {
                val current = _state.value
                // K3b: uma leitura MAIS VELHA que o manifesto que trouxe a oferta (CDN atrasado, consulta que começou antes de o vigia
                // anunciar a versão) não prova que o canal a retirou: a oferta, o APK e a sessão do instalador ficam.
                val onScreen = offerOnScreen(current) ?: _availableBannerUpdate.value
                if (onScreen != null && !ManifestReading.provesWithdrawal(offerIssuedAtLocked(storeFor(context), onScreen), readingIssuedAt)) {
                    return@synchronized
                }
                _availableBannerUpdate.value = null
                when (current) {
                    is UpdateCheckState.Available -> {
                        awaitingPermissionSettingsReturn = false
                        clearPendingPermissionReturn(context)
                        discardWithdrawnOffer(context, current.update)
                        _state.value = UpdateCheckState.UpToDate
                    }
                    is UpdateCheckState.NeedsPermission -> {
                        awaitingPermissionSettingsReturn = false
                        clearPendingPermissionReturn(context)
                        discardWithdrawnOffer(context, current.update)
                        _state.value = if (isUpdateExpired(current.update, nowMs)) {
                            UpdateCheckState.Failed(UpdateErrorKind.EXPIRED)
                        } else {
                            UpdateCheckState.UpToDate
                        }
                    }
                    // Falha que o "Tentar de novo" resolve repetindo o MESMO APK ou a mesma URL (fora de [refetchReasons]). As de
                    // [refetchReasons] ficam na tela com o erro: o botão delas apaga o APK e consulta o canal, então não instala nada.
                    is UpdateCheckState.InstallFailed -> if (current.reason !in refetchReasons) {
                        clearPendingPermissionReturn(context)
                        discardWithdrawnOffer(context, current.update)
                        _state.value = UpdateCheckState.UpToDate
                    }
                    is UpdateCheckState.AwaitingConfirmation -> {
                        clearPendingPermissionReturn(context)
                        abandoned = abandonActiveSessionLocked(context ?: lastAppContext)
                        discardWithdrawnOffer(context, current.update)
                        _state.value = UpdateCheckState.UpToDate
                    }
                    else -> Unit
                }
            }
        }
        return abandoned
    }

    /** A oferta que o estado da tela carrega, se carrega uma. */
    private fun offerOnScreen(state: UpdateCheckState): VerifiedUpdate? = when (state) {
        is UpdateCheckState.Available -> state.update
        is UpdateCheckState.NeedsPermission -> state.update
        is UpdateCheckState.InstallFailed -> state.update
        is UpdateCheckState.AwaitingConfirmation -> state.update
        else -> null
    }

    /** O cache de atualização de [context] (ou do último contexto conhecido); `null` se ainda não há nenhum. */
    private fun storeFor(context: Context?): SharedPrefsUpdateCheckStore? {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return null
        return runCatching { SharedPrefsUpdateCheckStore(target) }.getOrNull()
    }

    /**
     * K5: a porta de entrada de TODA leitura do canal (abertura, vigia e "Procurar atualização"). `false` = o manifesto é mais velho que
     * o mais novo que este aparelho já leu (um CDN atrasado): nada pode mudar com ele. Sem isto, uma versão RETIRADA voltava: a
     * retirada apagava a oferta com o carimbo dela, e não sobrava com o que comparar.
     *
     * Quem lê a rede chama uma vez ao receber (para a leitura velha não gastar a janela de 1 h) e quem aplica chama DE NOVO já com
     * [scopeLock]: entre as duas, outra rota pode ter lido um manifesto mais novo. Repetir não faz mal: o mesmo carimbo entra.
     */
    internal fun admitReading(context: Context?, readingIssuedAt: Long): Boolean = synchronized(scopeLock) {
        storeFor(context)?.admitManifestIssuedAt(readingIssuedAt) ?: true
    }

    /** Memoriza o ApplicationContext quando o processo é recriado por um BroadcastReceiver antes da Activity abrir. */
    internal fun rememberAppContext(context: Context) {
        lastAppContext = context.applicationContext ?: context
    }

    /** Executa [block] sob [scopeLock] (ordem global de travas: `scopeLock -> UpdateNotification.LOCK`). */
    internal fun <T> withOfferStateLock(block: () -> T): T = synchronized(scopeLock) { block() }

    /**
     * Confere sob [scopeLock] se [update] (lida de manifesto com carimbo [manifestIssuedAt]) continua sendo a oferta
     * ativa e não retirada, impedindo notificação atrasada após retirada/substituição concorrente.
     */
    internal fun isActiveNonWithdrawnOfferLocked(
        context: Context,
        update: VerifiedUpdate,
        manifestIssuedAt: Long,
    ): Boolean {
        val nowMs = clockMillis()
        if (update.versionCode <= installedVersionCodeProvider() || isUpdateExpired(update, nowMs)) {
            return false
        }
        val store = storeFor(context) ?: return false
        if (manifestIssuedAt > ManifestReading.UNKNOWN_ISSUED_AT &&
            manifestIssuedAt < store.readMaxManifestIssuedAt()
        ) {
            return false
        }
        val cached = validCachedOfferLocked(store) ?: return false
        return cached.versionCode == update.versionCode
    }

    /**
     * A oferta que o app tem agora: a da tela, senão a do aviso em tela, senão a do cache; a primeira que ainda vale (maior que a
     * instalada e dentro da validade). Com [scopeLock] adquirido.
     */
    private fun currentOfferLocked(store: SharedPrefsUpdateCheckStore?): VerifiedUpdate? {
        val nowMs = clockMillis()
        val installedVersion = installedVersionCodeProvider()
        return listOfNotNull(
            offerOnScreen(_state.value),
            _availableBannerUpdate.value,
            store?.let { runCatching { it.readCachedUpdate() }.getOrNull() },
        ).firstOrNull { it.versionCode > installedVersion && !isUpdateExpired(it, nowMs) }
    }

    /** A oferta guardada no cache, se ainda vale (maior que a instalada e dentro da validade). Com [scopeLock] adquirido. */
    private fun validCachedOfferLocked(store: SharedPrefsUpdateCheckStore?): VerifiedUpdate? {
        val cached = store?.let { runCatching { it.readCachedUpdate() }.getOrNull() } ?: return null
        return cached.takeIf { it.versionCode > installedVersionCodeProvider() && !isUpdateExpired(it, clockMillis()) }
    }

    /**
     * Entre a oferta da tela e a do cache, a de MAIOR carimbo (no empate, a da tela): a que fica quando uma leitura que ENTROU não prova
     * a retirada delas. Com a consulta em voo o vigia só escreve no cache, e a do cache pode ser a mais nova. Para a leitura recusada pela
     * marca d'água, ver [offerAfterStaleReadingLocked]. Com [scopeLock] adquirido.
     */
    private fun newestKnownOfferLocked(store: SharedPrefsUpdateCheckStore?): VerifiedUpdate? =
        listOfNotNull(currentOfferLocked(store), validCachedOfferLocked(store)).maxByOrNull { offerIssuedAtLocked(store, it) }

    /**
     * A consulta manual foi recusada por ser mais velha que a marca d'água: que oferta volta à tela? Só a que o manifesto mais novo já lido
     * ainda oferece. Toda leitura aceita renova o carimbo da versão que oferece ou a retira; com a consulta em voo, porém, a retirada não
     * mexe na oferta da tela nem no APK. Então oferta conhecida com carimbo ABAIXO da marca já saiu do canal: sai do cache e do disco
     * aqui, senão "Atualizar agora" a instalaria do disco, sem rede. Com [scopeLock] adquirido.
     */
    private fun offerAfterStaleReadingLocked(context: Context?): VerifiedUpdate? {
        val store = storeFor(context)
        val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
        val (stillOffered, withdrawn) = listOfNotNull(currentOfferLocked(store), validCachedOfferLocked(store))
            .distinctBy { it.versionCode }
            .partition { offerIssuedAtLocked(store, it) >= watermark }
        withdrawn.forEach { discardWithdrawnOffer(context, it) }
        return stillOffered.firstOrNull()
    }

    /**
     * A leitura de carimbo [readingIssuedAt] que oferece [candidate] é atrasada demais para trocar as ofertas que o app já conhece? Alguma
     * oferta conhecida (a [current], da tela ou do aviso, e a do cache) é de OUTRA versão e a leitura não prova que o canal a retirou (K4d, K4j
     * e K4l): um CDN atrasado serve um manifesto mais velho que o da oferta, e ele não a troca nem no cache. A mesma versão nunca é atrasada.
     * Com [scopeLock] adquirido.
     */
    private fun isStaleAgainstKnownOffers(
        store: SharedPrefsUpdateCheckStore?,
        candidate: VerifiedUpdate,
        readingIssuedAt: Long,
        current: VerifiedUpdate?,
    ): Boolean = listOfNotNull(current, validCachedOfferLocked(store)).distinctBy { it.versionCode }.any {
        it.versionCode != candidate.versionCode && !ManifestReading.provesWithdrawal(offerIssuedAtLocked(store, it), readingIssuedAt)
    }

    /** Guarda o carimbo da oferta [versionCode] na memória do processo. Só cresce. Com [scopeLock] adquirido. */
    private fun rememberOfferStamp(versionCode: Int, issuedAt: Long) {
        if (issuedAt <= ManifestReading.UNKNOWN_ISSUED_AT) return
        offerStamps[versionCode] = maxOf(offerStamps[versionCode] ?: ManifestReading.UNKNOWN_ISSUED_AT, issuedAt)
    }

    /**
     * `issuedAt` do manifesto que trouxe [offer]; 0 quando não se sabe. É o maior entre o que o processo lembra por versão
     * ([offerStamps]) e o que o cache guarda para ESSA versão (ou, no cache sem carimbo da 0.5.32, o do aviso da mesma versão, K4g): o
     * cache só guarda uma versão, a memória guarda a que a tela mostra (K4a). Com [scopeLock] adquirido.
     */
    private fun offerIssuedAtLocked(store: SharedPrefsUpdateCheckStore?, offer: VerifiedUpdate): Long {
        val remembered = offerStamps[offer.versionCode] ?: ManifestReading.UNKNOWN_ISSUED_AT
        val stored = store?.let { runCatching { it.readOfferIssuedAtOrNotice(offer.versionCode) }.getOrNull() } ?: ManifestReading.UNKNOWN_ISSUED_AT
        return maxOf(remembered, stored)
    }

    /**
     * Uma leitura que DEU CERTO trouxe a versão [candidate] (maior que a instalada e dentro da validade), do manifesto de carimbo
     * [readingIssuedAt]: grava a oferta no cache e, sem operação em curso, a põe na tela. Cache, carimbo e tela mudam sob [scopeLock],
     * a mesma trava da retirada (K4b). Antes de o cache ser sobrescrito, o carimbo da oferta atual vai para a memória (K4a).
     *
     * K4d: uma leitura que oferece uma versão MENOR que a oferta atual só a troca se prova que o canal a retirou (carimbo igual ou
     * maior que o da oferta, ver [ManifestReading.provesWithdrawal]): é a volta do canal para a versão anterior, que é legítima. Um CDN
     * atrasado também oferece a versão anterior, com um manifesto MAIS VELHO, e então nada muda (nem o cache). Se a troca vale, o APK
     * da versão que saiu também sai do disco.
     *
     * K4j: o simétrico. O canal voltou da 7 para a 6 e um CDN atrasado ainda serve o manifesto da 7 (mais velho que o da 6): a 7 retirada
     * não toma o lugar da 6. Vale para toda versão diferente da oferta, menor ou maior: só com carimbo igual ou maior que o da oferta.
     * Uma oferta sem carimbo conhecido não tem como ser comparada e é trocada como antes.
     *
     * K4e e K4m: se a leitura prova que a versão da sessão aberta no diálogo do sistema (AwaitingConfirmation) foi retirada, a sessão é
     * abandonada e a tela passa a oferecer a versão anterior: sem isso a dona ainda instalaria a versão retirada. Só vale para versão
     * MENOR que a da sessão (a volta do canal) e com a prova do carimbo da sessão: uma versão igual ou maior, ou uma oferta de outra
     * versão que saiu do cache, não mexe no diálogo que a dona está prestes a confirmar. Deve ser chamado com [scopeLock] adquirido.
     *
     * Devolve `false` quando a leitura foi recusada por ser atrasada (nada mudou) e `true` quando a oferta foi aceita (K4o): o vigia só
     * avisa na bandeja de uma oferta aceita.
     */
    private fun acceptReadingOfferLocked(appContext: Context, candidate: VerifiedUpdate, readingIssuedAt: Long): AcceptOfferResult {
        if (!admitReading(appContext, readingIssuedAt)) return AcceptOfferResult(accepted = false)
        val store = storeFor(appContext)
        val current = currentOfferLocked(store)
        val currentStamp = current?.let { offerIssuedAtLocked(store, it) } ?: ManifestReading.UNKNOWN_ISSUED_AT
        val previousCachedCode = store?.readCachedVersionCode()?.takeIf { it > 0 }
        // K4j e K4l: qualquer versão DIFERENTE de uma oferta conhecida (a atual e a do cache) exige a prova do carimbo dela.
        if (isStaleAgainstKnownOffers(store, candidate, readingIssuedAt, current)) return AcceptOfferResult(accepted = false)
        // K4m: a sessão do diálogo do sistema é a da versão da TELA, não a da oferta que sai do cache: só cai com versão MENOR que a dela e a
        // prova do carimbo dela. Decidido antes de o cache ser sobrescrito (o carimbo dela pode estar só nele).
        val session = (_state.value as? UpdateCheckState.AwaitingConfirmation)?.update
        val abandonSession = session != null && candidate.versionCode < session.versionCode &&
            ManifestReading.provesWithdrawal(offerIssuedAtLocked(store, session), readingIssuedAt)
        val keptSessionVersion = session?.takeIf { !abandonSession }?.versionCode
        if (session != null) rememberOfferStamp(session.versionCode, offerIssuedAtLocked(store, session))
        if (current != null) rememberOfferStamp(current.versionCode, currentStamp)
        validCachedOfferLocked(store)?.let { rememberOfferStamp(it.versionCode, offerIssuedAtLocked(store, it)) }
        rememberOfferStamp(candidate.versionCode, readingIssuedAt)
        runCatching { store?.writeCachedUpdate(candidate, readingIssuedAt) }
        clearPendingPermissionReturnIfNotVersion(appContext, candidate.versionCode)
        if (isOperationRunningLocked()) return AcceptOfferResult(accepted = true)
        // Apaga APKs órfãos de qualquer versão substituída (maior OU menor que a nova), preservando a oferta aceita e sessão viva.
        val protectedInstallVersion = activeInstallUpdate?.versionCode
        for (replacedCode in listOfNotNull(current?.versionCode, previousCachedCode).distinct()) {
            if (replacedCode != candidate.versionCode &&
                replacedCode != keptSessionVersion &&
                replacedCode != protectedInstallVersion
            ) {
                clearPendingPermissionReturnIfVersion(appContext, replacedCode)
                deleteCachedApk(appContext, replacedCode)
                offerStamps.remove(replacedCode)
            }
        }
        var abandoned: AbandonedSession? = null
        if (abandonSession && session != null) {
            abandoned = abandonActiveSessionLocked(appContext)
            discardWithdrawnOffer(appContext, session)
        }
        when (val state = _state.value) {
            is UpdateCheckState.NotConfigured,
            is UpdateCheckState.Idle,
            is UpdateCheckState.UpToDate,
            is UpdateCheckState.Available,
            is UpdateCheckState.Failed,
            is UpdateCheckState.InstallFailed -> {
                _availableBannerUpdate.value = candidate
                _state.value = UpdateCheckState.Available(candidate)
            }
            is UpdateCheckState.NeedsPermission -> {
                _availableBannerUpdate.value = candidate
                if (candidate.versionCode != state.update.versionCode) {
                    // Só retoma sozinho para a versão pedida; outra versão volta para a oferta sem baixar sozinho.
                    awaitingPermissionSettingsReturn = false
                    clearPendingPermissionReturn(appContext)
                    _state.value = UpdateCheckState.Available(candidate)
                } else if (candidate != state.update) {
                    _state.value = state.copy(update = candidate)
                }
            }
            is UpdateCheckState.AwaitingConfirmation -> if (abandonSession) {
                _availableBannerUpdate.value = candidate
                _state.value = UpdateCheckState.Available(candidate)
            }
            else -> Unit
        }
        return AcceptOfferResult(accepted = true, abandonedSession = abandoned)
    }

    /**
     * Apaga a oferta do cache só se a leitura (que deu certo, sem versão válida) prova que o canal a retirou. Ler, decidir e gravar
     * rodam sob [scopeLock], a mesma trava de quem grava a oferta nova ([acceptReadingOfferLocked]): antes o vigia podia gravar a 7
     * entre a leitura e o `null`, e a 7 era apagada (K4b). O APK baixado da versão retirada sai junto (K4f: o vigia acordado com o app
     * fechado só apagava o cache), menos com uma operação em curso: baixar, conferir e instalar usam esse arquivo, e a consulta
     * seguinte decide. Nunca lança.
     */
    private fun clearCachedOfferIfWithdrawn(context: Context?, readingIssuedAt: Long) {
        synchronized(scopeLock) {
            runCatching {
                val store = storeFor(context) ?: return@runCatching
                val cached = store.readCachedUpdate()
                if (cached == null || ManifestReading.provesWithdrawal(offerIssuedAtLocked(store, cached), readingIssuedAt)) {
                    store.writeCachedUpdate(null)
                    if (cached != null) {
                        clearPendingPermissionReturnIfVersion(context, cached.versionCode)
                    }
                    if (cached != null && !isOperationRunningLocked()) {
                        deleteCachedApk(context, cached.versionCode)
                        offerStamps.remove(cached.versionCode)
                    }
                }
            }
        }
    }

    /**
     * O canal retirou [update]: apaga a oferta guardada e o APK dela (o arquivo conferido que o "Tentar de novo" instalaria). O cache
     * só é apagado se é DESTA versão: uma 7 que chegou depois e o sobrescreveu não sai com a retirada da 6 (K4a). Nunca lança.
     */
    private fun discardWithdrawnOffer(context: Context?, update: VerifiedUpdate) {
        clearCachedUpdateIfVersion(context, update.versionCode)
        clearPendingPermissionReturnIfVersion(context, update.versionCode)
        deleteCachedApk(context, update.versionCode)
        offerStamps.remove(update.versionCode)
    }

    /**
     * O vigia consultou em segundo plano e a versão que ele tinha anunciado não está mais no canal: a oferta some da tela
     * também. Sem isto o aviso ficava até 1 h (a abertura do app não repete a rede dentro da janela de 1 h do vigia).
     * Devolve `false` quando a leitura é velha demais para entrar ([admitReading]) e nada mudou.
     */
    internal fun publishBackgroundNoUpdateWithNoticeSnapshot(
        context: Context,
        readingIssuedAt: Long = ManifestReading.UNKNOWN_ISSUED_AT,
    ): BackgroundNoUpdateResult {
        if (!selfUpdateEnabled()) return BackgroundNoUpdateResult(admitted = false)
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        var admitted = true
        var noticeSnapshot: NotifiedNoticeSnapshot? = null
        val abandoned = synchronized(scopeLock) {
            if (!admitReading(appContext, readingIssuedAt)) {
                admitted = false
                return@synchronized null
            }
            val session = applyNoUpdateAvailable(appContext, clockMillis(), readingIssuedAt)
            clearCachedOfferIfWithdrawn(appContext, readingIssuedAt)
            noticeSnapshot = readNotifiedSnapshotLocked(storeFor(appContext))
            session
        }
        abandonSessionsOutsideLock(abandoned)
        return BackgroundNoUpdateResult(admitted = admitted, noticeSnapshot = noticeSnapshot)
    }

    internal fun publishBackgroundNoUpdate(context: Context, readingIssuedAt: Long = ManifestReading.UNKNOWN_ISSUED_AT): Boolean =
        publishBackgroundNoUpdateWithNoticeSnapshot(context, readingIssuedAt).admitted

    /**
     * Limpa banner e transiciona a tela para `UpToDate` quando [withdrawnUpdate] ainda está visível.
     * Falhas em [refetchReasons] ficam na tela para o usuário consultar o canal novamente. Chamar sob [scopeLock].
     */
    private fun clearWithdrawnOnScreenLocked(
        appContext: Context,
        withdrawnUpdate: VerifiedUpdate,
    ): AbandonedSession? {
        if (_availableBannerUpdate.value?.versionCode == withdrawnUpdate.versionCode) {
            _availableBannerUpdate.value = null
        }
        val current = _state.value
        if (offerOnScreen(current)?.versionCode != withdrawnUpdate.versionCode) {
            return null
        }
        return when (current) {
            is UpdateCheckState.Available -> {
                awaitingPermissionSettingsReturn = false
                clearPendingPermissionReturn(appContext)
                _state.value = UpdateCheckState.UpToDate
                null
            }
            is UpdateCheckState.NeedsPermission -> {
                awaitingPermissionSettingsReturn = false
                clearPendingPermissionReturn(appContext)
                _state.value = UpdateCheckState.UpToDate
                null
            }
            is UpdateCheckState.AwaitingConfirmation -> {
                clearPendingPermissionReturn(appContext)
                val session = abandonActiveSessionLocked(appContext)
                _state.value = UpdateCheckState.UpToDate
                session
            }
            is UpdateCheckState.InstallFailed -> {
                if (current.reason !in refetchReasons) {
                    clearPendingPermissionReturn(appContext)
                    _state.value = UpdateCheckState.UpToDate
                }
                null
            }
            else -> null
        }
    }

    /**
     * Decide sob [scopeLock] se a retirada detectada em [hydrateCachedUpdate] deve agendar
     * [clearWithdrawnNotice] fora da trava, preservando aviso de outra oferta ainda válida
     * (ou de versão válida em tela/banner com carimbo >= [watermark]). Zero IPC e zero
     * `UpdateNotification.LOCK`.
     */
    private fun shouldClearWithdrawnNoticeInHydrateLocked(
        store: SharedPrefsUpdateCheckStore,
        installedVersion: Int,
        nowMs: Long,
        watermark: Long,
    ): Boolean {
        if (watermark <= ManifestReading.UNKNOWN_ISSUED_AT) return false
        val noticeState = store.readLastNotifiedState()
        val notifiedVersion = noticeState.versionCode
        if (notifiedVersion <= 0 || notifiedVersion <= installedVersion) return false
        if (noticeState.cleared) return false
        val noticeIssuedAt = noticeState.manifestIssuedAt
        if (noticeIssuedAt <= ManifestReading.UNKNOWN_ISSUED_AT || noticeIssuedAt >= watermark) {
            return false
        }
        val hasValidOfferOnScreen = listOfNotNull(offerOnScreen(_state.value), _availableBannerUpdate.value)
            .any { candidate ->
                candidate.versionCode > installedVersion &&
                    !isUpdateExpired(candidate, nowMs) &&
                    offerIssuedAtLocked(store, candidate) >= watermark
            }
        return !hasValidOfferOnScreen
    }

    /**
     * Traz a oferta do cache para a tela. Ler, decidir e gravar rodam sob [scopeLock], a mesma trava de quem grava e retira a oferta (K4p):
     * antes a leitura ficava fora dela, e uma oferta retirada no meio voltava para a tela, ou o `null` de uma oferta vencida apagava a versão
     * válida que o vigia gravou no meio. O `null` só vale para a versão que foi lida.
     */
    private fun hydrateCachedUpdate(appContext: Context) {
        if (!selfUpdateEnabled() || configProvider() == null) return
        var withdrawnWatermark = ManifestReading.UNKNOWN_ISSUED_AT
        var expectedNotice: NotifiedNoticeSnapshot? = null
        var abandoned: AbandonedSession? = null
        synchronized(scopeLock) {
            val store = SharedPrefsUpdateCheckStore(appContext)
            val nowMs = clockMillis()
            val installedVersion = installedVersionCodeProvider()
            val cached = runCatching { store.readCachedUpdate() }.getOrNull()
            if (cached == null) {
                if (!isOperationRunningLocked()) {
                    abandoned = expireOfferOnScreenIfNeededLocked(appContext, nowMs)
                    if (abandoned == null) {
                        val onScreen = offerOnScreen(_state.value)
                        if (onScreen != null) {
                            val stamp = offerIssuedAtLocked(store, onScreen)
                            val watermark = store.readMaxManifestIssuedAt()
                            if (stamp > ManifestReading.UNKNOWN_ISSUED_AT && stamp < watermark) {
                                discardWithdrawnOffer(appContext, onScreen)
                                abandoned = clearWithdrawnOnScreenLocked(appContext, onScreen)
                                if (shouldClearWithdrawnNoticeInHydrateLocked(store, installedVersion, nowMs, watermark)) {
                                    withdrawnWatermark = watermark
                                    expectedNotice = readNotifiedSnapshotLocked(store)
                                }
                            }
                        }
                    }
                }
                return@synchronized
            }
            if (cached.versionCode <= installedVersion || isUpdateExpired(cached, nowMs)) {
                val wasAlreadyInstalled = cached.versionCode <= installedVersion
                val onScreen = offerOnScreen(_state.value)
                val banner = _availableBannerUpdate.value
                clearCachedUpdateIfVersion(appContext, cached.versionCode)
                clearPendingPermissionReturnIfVersion(appContext, cached.versionCode)
                if (banner == cached || banner?.versionCode == cached.versionCode) {
                    _availableBannerUpdate.value = null
                }
                if (!isOperationRunningLocked()) {
                    val sameOfferOnScreen = onScreen?.versionCode == cached.versionCode
                    if (sameOfferOnScreen && wasAlreadyInstalled) {
                        awaitingPermissionSettingsReturn = false
                        abandoned = abandonActiveSessionLocked(appContext)
                        clearPendingPermissionReturn(appContext)
                        deleteCachedApk(appContext, cached.versionCode)
                        offerStamps.remove(cached.versionCode)
                        _state.value = UpdateCheckState.UpToDate
                    } else if (sameOfferOnScreen) {
                        abandoned = expireUpdateLocked(appContext, onScreen!!)
                    } else {
                        if (activeInstallUpdate?.versionCode != cached.versionCode) {
                            deleteCachedApk(appContext, cached.versionCode)
                            offerStamps.remove(cached.versionCode)
                        }
                        abandoned = expireOfferOnScreenIfNeededLocked(appContext, nowMs)
                    }
                }
                return@synchronized
            }
            // K4n: o carimbo do disco entra na memória do processo novo junto com a oferta; sem ele, depois de o cache sair (a instalação
            // falhou) a K4a ficava sem como saber o carimbo da oferta que a tela ainda mostra.
            rememberOfferStamp(cached.versionCode, offerIssuedAtLocked(store, cached))
            if (isOperationRunningLocked()) return
            // O processo pode ter morrido entre gravar a marca d'água e retirar a oferta: a do disco, mais velha que a marca, já saiu do
            // canal, e "Atualizar agora" a instalaria do disco, sem rede. Se foi só reassinada, a próxima consulta a traz de volta.
            val stamp = offerIssuedAtLocked(store, cached)
            val watermark = store.readMaxManifestIssuedAt()
            if (stamp > ManifestReading.UNKNOWN_ISSUED_AT && stamp < watermark) {
                discardWithdrawnOffer(appContext, cached)
                abandoned = clearWithdrawnOnScreenLocked(appContext, cached)
                val onScreen = offerOnScreen(_state.value)
                if (abandoned == null && onScreen != null && onScreen.versionCode != cached.versionCode) {
                    if (isUpdateExpired(onScreen, nowMs)) {
                        abandoned = expireUpdateLocked(appContext, onScreen)
                    } else {
                        val onScreenStamp = offerIssuedAtLocked(store, onScreen)
                        if (onScreenStamp > ManifestReading.UNKNOWN_ISSUED_AT && onScreenStamp < watermark) {
                            discardWithdrawnOffer(appContext, onScreen)
                            abandoned = clearWithdrawnOnScreenLocked(appContext, onScreen)
                        }
                    }
                }
                if (shouldClearWithdrawnNoticeInHydrateLocked(store, installedVersion, nowMs, watermark)) {
                    withdrawnWatermark = watermark
                    expectedNotice = readNotifiedSnapshotLocked(store)
                }
                return@synchronized
            }
            when (val current = _state.value) {
                is UpdateCheckState.NotConfigured,
                is UpdateCheckState.Idle,
                is UpdateCheckState.Failed,
                is UpdateCheckState.InstallFailed -> {
                    _availableBannerUpdate.value = cached
                    _state.value = UpdateCheckState.Available(cached)
                }
                is UpdateCheckState.NeedsPermission -> {
                    if (cached.versionCode > current.update.versionCode || isUpdateExpired(current.update, nowMs)) {
                        _availableBannerUpdate.value = cached
                        if (cached.versionCode != current.update.versionCode) {
                            awaitingPermissionSettingsReturn = false
                            clearPendingPermissionReturn(appContext)
                            _state.value = UpdateCheckState.Available(cached)
                        } else {
                            _state.value = current.copy(update = cached)
                        }
                    }
                }
                else -> Unit
            }
        }
        // Sessão abandonada e aviso retirado rodam fora de [scopeLock], evitando IPC sob trava.
        abandonSessionsOutsideLock(abandoned)
        val noticeSnapshot = expectedNotice
        if (withdrawnWatermark > ManifestReading.UNKNOWN_ISSUED_AT && noticeSnapshot != null) {
            clearWithdrawnNotice(appContext, withdrawnWatermark, noticeSnapshot)
        }
    }

    private fun saveCachedUpdate(context: Context?, update: VerifiedUpdate, manifestIssuedAt: Long) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching { SharedPrefsUpdateCheckStore(target).writeCachedUpdate(update, manifestIssuedAt) }
    }

    private fun recordCheckDone(context: Context?) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            SharedPrefsUpdateCheckStore(target).commitCheckDone(clockMillis())
        }
    }

    private fun clearCachedUpdate(context: Context?) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching { SharedPrefsUpdateCheckStore(target).writeCachedUpdate(null) }
    }

    /**
     * Apaga o cache da oferta só se ele ainda é da versão [versionCode] (K4k): o vigia pode ter gravado uma versão mais nova por cima
     * enquanto esta baixava ou era conferida, e o cache da mais nova não sai com a falha da mais velha. Ler e apagar rodam sob
     * [scopeLock], a mesma trava de quem grava a oferta (K4b); ele é reentrante, então vale de dentro e de fora da trava. Nunca lança.
     */
    private fun clearCachedUpdateIfVersion(context: Context?, versionCode: Int) {
        synchronized(scopeLock) {
            runCatching {
                val store = storeFor(context)
                if (store != null && store.readCachedVersionCode() == versionCode) store.writeCachedUpdate(null)
            }
        }
    }

    /** Apaga o cache da oferta só se ele é da versão [maxVersionCode] ou anterior, preservando oferta mais nova. */
    private fun clearCachedUpdateIfAtMost(context: Context?, maxVersionCode: Int) {
        synchronized(scopeLock) {
            runCatching {
                val store = storeFor(context)
                val cachedVersion = store?.readCachedVersionCode() ?: -1
                if (store != null && cachedVersion in 1..maxVersionCode) store.writeCachedUpdate(null)
            }
        }
    }

    private fun savePendingPermissionReturn(
        context: Context?,
        versionCode: Int,
        requestedAtMs: Long,
        requestedAtElapsedMs: Long? = null,
        bootCount: Int? = null,
    ) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            SharedPrefsUpdateCheckStore(target).writePendingPermissionReturn(
                versionCode = versionCode,
                requestedAtMs = requestedAtMs,
                requestedAtElapsedMs = requestedAtElapsedMs,
                bootCount = bootCount,
            )
        }
    }

    private fun clearPendingPermissionReturn(context: Context?) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching { SharedPrefsUpdateCheckStore(target).clearPendingPermissionReturn() }
    }

    private fun clearPendingPermissionReturnIfVersion(context: Context?, versionCode: Int) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            val store = SharedPrefsUpdateCheckStore(target)
            if (store.readPendingPermissionReturn()?.versionCode == versionCode) {
                store.clearPendingPermissionReturn()
            }
        }
    }

    private fun clearPendingPermissionReturnIfNotVersion(context: Context?, versionCode: Int) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            val store = SharedPrefsUpdateCheckStore(target)
            val pending = store.readPendingPermissionReturn()
            if (pending != null && pending.versionCode != versionCode) {
                store.clearPendingPermissionReturn()
            }
        }
    }

    /** Expira a oferta em tela (Available, InstallFailed, AwaitingConfirmation ou NeedsPermission) se já venceu. Sob [scopeLock]. */
    private fun expireOfferOnScreenIfNeededLocked(appContext: Context, nowMs: Long): AbandonedSession? {
        val onScreen = offerOnScreen(_state.value)
        if (onScreen != null && isUpdateExpired(onScreen, nowMs)) {
            return expireUpdateLocked(appContext, onScreen)
        } else {
            val banner = _availableBannerUpdate.value
            if (banner != null && isUpdateExpired(banner, nowMs)) {
                _availableBannerUpdate.value = null
            }
        }
        return null
    }

    /** Abandona sessão/confirmação, apaga APK órfão e marca a oferta vencida como [UpdateErrorKind.EXPIRED]. Chamar sob [scopeLock]. */
    private fun expireUpdateLocked(appContext: Context, expiredUpdate: VerifiedUpdate): AbandonedSession {
        awaitingPermissionSettingsReturn = false
        val abandoned = abandonActiveSessionLocked(appContext)
        val banner = _availableBannerUpdate.value
        if (banner == expiredUpdate || (banner != null && isUpdateExpired(banner, clockMillis()))) {
            _availableBannerUpdate.value = null
        }
        clearCachedUpdateIfVersion(appContext, expiredUpdate.versionCode)
        clearPendingPermissionReturn(appContext)
        if (!isOperationRunningLocked()) {
            deleteCachedApk(appContext, expiredUpdate.versionCode)
            offerStamps.remove(expiredUpdate.versionCode)
        }
        _state.value = UpdateCheckState.Failed(UpdateErrorKind.EXPIRED)
        return abandoned
    }

    /**
     * Reconcilia na abertura do app uma sessão `PackageInstaller` persistida antes de o processo morrer:
     * abandona e limpa sessões instaladas/vencidas/retiradas ou órfãs sem `pendingConfirmIntent`; se ainda
     * válida e sem oferta válida em cache, reoferece como `Available` preservando o APK no disco.
     */
    private fun reconcilePersistedInstallSession(appContext: Context) {
        var abandoned: AbandonedSession? = null
        synchronized(scopeLock) {
            if (activeSessionId != -1) return@synchronized
            val persisted = runCatching { ActiveInstallSessionStore.read(appContext) }.getOrNull() ?: return@synchronized
            if (!selfUpdateEnabled() || configProvider() == null) {
                runCatching { ActiveInstallSessionStore.clear(appContext) }
                abandoned = AbandonedSession(target = appContext, previousId = persisted.sessionId, persistedId = -1)
                return@synchronized
            }
            val store = storeFor(appContext)
            val nowMs = clockMillis()
            val installedVersion = installedVersionCodeProvider()
            val stamp = offerIssuedAtLocked(store, persisted.update)
            val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
            val isWithdrawn = stamp > ManifestReading.UNKNOWN_ISSUED_AT && stamp < watermark
            val isInstalledOrExpired = persisted.update.versionCode <= installedVersion ||
                isUpdateExpired(persisted.update, nowMs)
            if (isInstalledOrExpired || isWithdrawn) {
                runCatching { ActiveInstallSessionStore.clear(appContext) }
                abandoned = AbandonedSession(target = appContext, previousId = persisted.sessionId, persistedId = -1)
                val stillValidInCache = validCachedOfferLocked(store)?.versionCode == persisted.update.versionCode
                if (!isOperationRunningLocked() &&
                    activeInstallUpdate?.versionCode != persisted.update.versionCode &&
                    (isWithdrawn || !stillValidInCache)
                ) {
                    deleteCachedApk(appContext, persisted.update.versionCode)
                    offerStamps.remove(persisted.update.versionCode)
                }
                return@synchronized
            }
            // Após morte do processo/reinício não há pendingConfirmIntent: limpa e abandona a sessão órfã
            // fora da trava, preservando o APK no disco e reoferecendo Available quando não há oferta válida
            // no cache (se houver, hydrateCachedUpdate promove o cache logo em seguida).
            runCatching { ActiveInstallSessionStore.clear(appContext) }
            abandoned = AbandonedSession(target = appContext, previousId = persisted.sessionId, persistedId = -1)
            if (!isOperationRunningLocked() &&
                validCachedOfferLocked(store) == null &&
                (_state.value is UpdateCheckState.NotConfigured || _state.value is UpdateCheckState.Idle)
            ) {
                rememberOfferStamp(persisted.update.versionCode, stamp)
                _availableBannerUpdate.value = persisted.update
                _state.value = UpdateCheckState.Available(persisted.update)
            }
        }
        abandonSessionsOutsideLock(abandoned)
    }

    internal fun publishBackgroundUpdate(
        context: Context,
        update: VerifiedUpdate,
        manifestIssuedAt: Long = ManifestReading.UNKNOWN_ISSUED_AT,
    ): Boolean {
        if (!selfUpdateEnabled()) return false
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        val nowMs = clockMillis()
        if (update.versionCode <= installedVersionCodeProvider() || isUpdateExpired(update, nowMs)) return false
        val result = synchronized(scopeLock) { acceptReadingOfferLocked(appContext, update, manifestIssuedAt) }
        abandonSessionsOutsideLock(result.abandonedSession)
        return result.accepted
    }

    /**
     * Versão Play instalada por cima do APK (mesma chave): apaga o alarme de ~4 h e o aviso de versão nova que o
     * atualizador antigo deixou; os dois nunca mais teriam quem os atendesse. Sem efeito onde o atualizador próprio vale.
     */
    fun clearInheritedUpdaterIfDisabled(context: Context) {
        if (selfUpdateEnabled()) return
        val appContext = context.applicationContext ?: context
        UpdateBackgroundCheck.cancelAlarm(appContext)
        clearPendingPermissionReturn(appContext)
        runCatching { UpdateNotification(appContext).clear() }
    }

    fun ensureStartupCleanup(context: Context) {
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        // K5: grava a semente (cache ou aviso de uma versão anterior do app) antes de a limpeza abaixo poder apagá-los.
        runCatching { storeFor(appContext)?.let { admitReading(appContext, it.readMaxManifestIssuedAt()) } }
        UpdateNotification.clearIfInstalled(appContext, installedVersionCodeProvider())
        reconcilePersistedInstallSession(appContext)
        hydrateCachedUpdate(appContext)
        synchronized(scopeLock) {
            if (!isOperationRunningLocked() && startupCleanupDone.compareAndSet(false, true)) {
                val installedVersion = installedVersionCodeProvider()
                val nowMs = clockMillis()
                val store = storeFor(appContext)
                val keepFutureVersionCodes = buildSet {
                    if (selfUpdateEnabled()) {
                        validCachedOfferLocked(store)?.let { add(it.versionCode) }
                        offerOnScreen(_state.value)
                            ?.takeIf { it.versionCode > installedVersion && !isUpdateExpired(it, nowMs) }
                            ?.let { add(it.versionCode) }
                        _availableBannerUpdate.value
                            ?.takeIf { it.versionCode > installedVersion && !isUpdateExpired(it, nowMs) }
                            ?.let { add(it.versionCode) }
                        activeInstallUpdate
                            ?.takeIf { it.versionCode > installedVersion }
                            ?.let { add(it.versionCode) }
                        runCatching { ActiveInstallSessionStore.read(appContext) }.getOrNull()?.update
                            ?.takeIf { it.versionCode > installedVersion && !isUpdateExpired(it, nowMs) }
                            ?.let { add(it.versionCode) }
                    }
                }
                runCatching {
                    UpdateCleanup.cleanOldUpdates(
                        updatesDir = UpdateCleanup.updatesDir(appContext),
                        installedVersionCode = installedVersion,
                        keepFutureVersionCodes = keepFutureVersionCodes,
                    )
                }
            }
        }
    }

    /**
     * Faxina de APKs antigos e arquivos `.part` após `ACTION_MY_PACKAGE_REPLACED`.
     * Roda sob [scopeLock] e não faz nada enquanto houver operação em andamento, evitando
     * apagar `.part` de um download ativo.
     */
    internal fun cleanOldUpdatesAfterPackageReplaced(context: Context): Int {
        val appContext = context.applicationContext ?: context
        return synchronized(scopeLock) {
            if (isOperationRunningLocked()) {
                0
            } else {
                runCatching {
                    UpdateCleanup.cleanOldUpdates(
                        updatesDir = UpdateCleanup.updatesDir(appContext),
                        installedVersionCode = installedVersionCodeProvider(),
                    )
                }.getOrDefault(0)
            }
        }
    }

    fun checkForUpdates(context: Context? = null) {
        if (!selfUpdateEnabled()) return
        val appContext = context?.let { it.applicationContext ?: it }
        if (appContext != null) {
            lastAppContext = appContext
        }
        if (configProvider() == null) return
        val abandoned = synchronized(scopeLock) { checkForUpdatesLocked(appContext) }
        abandonSessionsOutsideLock(abandoned)
    }

    private fun checkForUpdatesLocked(appContext: Context?): AbandonedSession? {
        val activeConfig = configProvider() ?: return null
        if (isOperationRunningLocked()) return null
        awaitingPermissionSettingsReturn = false
        clearPendingPermissionReturn(appContext)
        val abandoned = abandonActiveSessionLocked(appContext)
        val preCheckSnapshot = readOfferCacheSnapshot(storeFor(appContext))
        _state.value = UpdateCheckState.Checking
        val job = workScope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    val reading = readManifest(activeConfig)
                    val candidate = reading.update
                    coroutineContext.ensureActive()
                    var withdrawnContext: Context? = null
                    var withdrawn = false
                    var expectedNotice: NotifiedNoticeSnapshot? = null
                    synchronized(scopeLock) {
                        if (activeJob === self) {
                            activeJob = null
                            val targetContext = appContext ?: lastAppContext
                            if (!admitReading(targetContext, reading.issuedAt)) {
                                // K5: leitura velha não prova nada, nem que o app está em dia: fica a oferta que o canal ainda tem ou "tente mais tarde".
                                val offer = offerAfterStaleReadingLocked(targetContext)
                                _availableBannerUpdate.value = offer
                                _state.value = offer?.let { UpdateCheckState.Available(it) } ?: UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY)
                                return@synchronized
                            }
                            // Consulta manual que chegou ao fim: abrir o app e o vigia não repetem a rede dentro da hora.
                            // Só no sucesso: com falha de rede a próxima abertura ainda tenta.
                            recordCheckDone(targetContext)
                            if (candidate == null) {
                                // K4c: a mesma regra do carimbo das outras rotas. Um CDN atrasado também responde "sem versão nova", com
                                // um manifesto mais velho que o da oferta: isso não a retira. Quando a retirada é provada, sai tudo, o APK baixado junto.
                                val store = storeFor(targetContext)
                                val offer = currentOfferLocked(store)
                                if (offer == null || ManifestReading.provesWithdrawal(offerIssuedAtLocked(store, offer), reading.issuedAt)) {
                                    _availableBannerUpdate.value = null
                                    if (offer != null) discardWithdrawnOffer(targetContext, offer) else clearCachedUpdate(targetContext)
                                    _state.value = UpdateCheckState.UpToDate
                                    // A oferta que o cache guarda pode ser de OUTRA versão que a da tela: ela tem a prova dela.
                                    clearCachedOfferIfWithdrawn(targetContext, reading.issuedAt)
                                    val noticeSnapshot = readNotifiedSnapshotLocked(store)
                                    if (noticeSnapshot != null) {
                                        withdrawn = true
                                        withdrawnContext = targetContext
                                        expectedNotice = noticeSnapshot
                                    }
                                } else {
                                    val kept = newestKnownOfferLocked(store) ?: offer
                                    _availableBannerUpdate.value = kept
                                    _state.value = UpdateCheckState.Available(kept)
                                }
                            } else {
                                val store = storeFor(targetContext)
                                val current = currentOfferLocked(store)
                                val currentStamp = current?.let { offerIssuedAtLocked(store, it) } ?: ManifestReading.UNKNOWN_ISSUED_AT
                                val previousCachedCode = store?.readCachedVersionCode()?.takeIf { it > 0 }
                                if (current != null && isStaleAgainstKnownOffers(store, candidate, reading.issuedAt, current)) {
                                    // K4d, K4j e K4l: leitura atrasada que oferece outra versão (menor ou maior): a oferta conhecida mais nova fica, na tela e no cache.
                                    val kept = newestKnownOfferLocked(store) ?: current
                                    _availableBannerUpdate.value = kept
                                    _state.value = UpdateCheckState.Available(kept)
                                } else {
                                    if (current != null) rememberOfferStamp(current.versionCode, currentStamp)
                                    validCachedOfferLocked(store)?.let { rememberOfferStamp(it.versionCode, offerIssuedAtLocked(store, it)) }
                                    rememberOfferStamp(candidate.versionCode, reading.issuedAt)
                                    _availableBannerUpdate.value = candidate
                                    saveCachedUpdate(targetContext, candidate, reading.issuedAt)
                                    _state.value = UpdateCheckState.Available(candidate)
                                    val protectedInstallVersion = activeInstallUpdate?.versionCode
                                    for (replacedCode in listOfNotNull(current?.versionCode, previousCachedCode).distinct()) {
                                        if (replacedCode != candidate.versionCode && replacedCode != protectedInstallVersion) {
                                            clearPendingPermissionReturnIfVersion(targetContext, replacedCode)
                                            deleteCachedApk(targetContext, replacedCode)
                                            offerStamps.remove(replacedCode)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Fora da trava da tela: consulta manual que deu certo e não achou versão tira o aviso da versão retirada (como o vigia).
                    val noticeSnapshot = expectedNotice
                    if (withdrawn && noticeSnapshot != null) {
                        clearWithdrawnNotice(withdrawnContext, reading.issuedAt, noticeSnapshot)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!coroutineContext.isActive) {
                        throw CancellationException("Update check cancelled").apply { initCause(error) }
                    }
                    synchronized(scopeLock) {
                        if (activeJob === self) {
                            activeJob = null
                            val kind = classifyUpdateError(error)
                            if (kind == UpdateErrorKind.SECURITY_REJECTED || kind == UpdateErrorKind.OUT_OF_VALIDITY) {
                                val targetContext = appContext ?: lastAppContext
                                val store = storeFor(targetContext)
                                val currentSnapshot = readOfferCacheSnapshot(store)
                                if (currentSnapshot.hasNewerOfferThan(preCheckSnapshot)) {
                                    val preserved = nonWithdrawnCachedOfferLocked(
                                        store = store,
                                        excludedVersionCode = -1,
                                        watermark = currentSnapshot.watermark,
                                    )
                                    _availableBannerUpdate.value = preserved
                                    if (preserved == null) {
                                        clearCachedUpdate(targetContext)
                                    }
                                } else {
                                    _availableBannerUpdate.value = null
                                    clearCachedUpdate(targetContext)
                                }
                            }
                            _state.value = UpdateCheckState.Failed(kind)
                        }
                    }
                } finally {
                    synchronized(scopeLock) {
                        if (activeJob === self) {
                            activeJob = null
                            if (_state.value is UpdateCheckState.Checking) {
                                _state.value = UpdateCheckState.Idle
                            }
                        }
                    }
                }
            }
            activeJob = job
            job.start()
        return abandoned
    }

    /**
     * Despacha [startUpdateIfShown] no [workScope] do runtime para que girar ou sair da tela logo após o toque
     * em "Atualizar agora" não cancele o início da atualização, sem bloquear a main thread com [scopeLock]
     * nem reter o `Context` da `Activity`.
     */
    internal fun startUpdateIfShownFromUi(context: Context, shown: VerifiedUpdate): Job? {
        if (!selfUpdateEnabled()) return null
        val appContext = context.applicationContext ?: context
        return workScope.launch {
            startUpdateIfShown(appContext, shown)
        }
    }

    /**
     * O toque em "Atualizar agora" (K4q): o botão vem de um retrato da tela (Compose); entre o toque e a trava o vigia pode ter retirado
     * a versão ou trocado a oferta. Sob [scopeLock], só inicia se a tela AINDA mostra essa versão. É a mesma ideia do "Tentar de novo"
     * (`onSecondaryAction`), que decide sob a trava com o estado de agora.
     */
    fun startUpdateIfShown(context: Context, shown: VerifiedUpdate) {
        if (!selfUpdateEnabled()) return
        val abandoned = synchronized(scopeLock) {
            if ((_state.value as? UpdateCheckState.Available)?.update != shown) {
                null
            } else {
                startUpdateLocked(context, shown)
            }
        }
        abandonSessionsOutsideLock(abandoned)
    }

    /** Iniciado somente pelo toque explícito da dona do salão em "Atualizar agora" ou "Tentar de novo". */
    fun startUpdate(context: Context, update: VerifiedUpdate) {
        if (!selfUpdateEnabled()) return
        val abandoned = synchronized(scopeLock) { startUpdateLocked(context, update) }
        abandonSessionsOutsideLock(abandoned)
    }

    private fun startUpdateLocked(context: Context, update: VerifiedUpdate): AbandonedSession? {
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        if (isOperationRunningLocked()) return null
        awaitingPermissionSettingsReturn = false
        clearPendingPermissionReturn(appContext)
        if (isUpdateExpired(update, clockMillis())) {
            return expireUpdateLocked(appContext, update)
        }
        if (!canInstallChecker(appContext)) {
            val abandoned = abandonActiveSessionLocked(appContext)
            _state.value = UpdateCheckState.NeedsPermission(update)
            return abandoned
        }
        beginDownloadVerifyAndInstallLocked(appContext, update)
        return null
    }

    fun openPermissionSettings(context: Context) {
        if (!selfUpdateEnabled()) return
        if (!permissionSettingsLaunchInFlight.compareAndSet(false, true)) return
        try {
            val appContext = context.applicationContext ?: context
            lastAppContext = appContext
            val current = preparePermissionSettings(appContext) ?: return
            val opened = try {
                permissionSettingsOpener(context)
            } catch (error: Throwable) {
                rollbackPermissionSettings(appContext)
                throw error
            }
            if (!opened) {
                failPermissionSettingsUnavailable(appContext, current.update)
            }
        } finally {
            permissionSettingsLaunchInFlight.set(false)
        }
    }

    internal suspend fun openPermissionSettingsFromUi(context: Context) {
        if (!selfUpdateEnabled()) return
        if (!permissionSettingsLaunchInFlight.compareAndSet(false, true)) return
        try {
            val appContext = context.applicationContext ?: context
            val prepared = AtomicReference<UpdateCheckState.NeedsPermission?>(null)
            val openerInvoked = AtomicBoolean(false)
            try {
                withContext(Dispatchers.IO) {
                    lastAppContext = appContext
                    preparePermissionSettings(appContext)?.also { prepared.set(it) }
                }
                val current = prepared.get() ?: return
                val opened = withContext(Dispatchers.Main.immediate) {
                    openerInvoked.set(true)
                    permissionSettingsOpener(context)
                }
                if (!opened) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        failPermissionSettingsUnavailable(appContext, current.update)
                    }
                }
            } catch (cancelled: CancellationException) {
                if (prepared.get() != null && !openerInvoked.get()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        rollbackPermissionSettings(appContext)
                    }
                }
                throw cancelled
            } catch (error: Throwable) {
                if (prepared.get() != null) {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) {
                            rollbackPermissionSettings(appContext)
                        }
                    } catch (cancelled: CancellationException) {
                        if (error !== cancelled) error.addSuppressed(cancelled)
                    }
                }
                throw error
            }
        } finally {
            permissionSettingsLaunchInFlight.set(false)
        }
    }

    private fun preparePermissionSettings(appContext: Context): UpdateCheckState.NeedsPermission? =
        synchronized(scopeLock) {
            val state = _state.value as? UpdateCheckState.NeedsPermission ?: return@synchronized null
            awaitingPermissionSettingsReturn = true
            val boot = runCatching {
                StoppedWithoutWarning.bootCountProvider(appContext)
            }.getOrDefault(-1)
            val elapsed = if (boot >= 0) elapsedClock() else null
            savePendingPermissionReturn(
                context = appContext,
                versionCode = state.update.versionCode,
                requestedAtMs = clockMillis(),
                requestedAtElapsedMs = elapsed,
                bootCount = boot.takeIf { it >= 0 },
            )
            state
        }

    private fun rollbackPermissionSettings(appContext: Context) {
        synchronized(scopeLock) {
            awaitingPermissionSettingsReturn = false
            clearPendingPermissionReturn(appContext)
        }
    }

    private fun failPermissionSettingsUnavailable(appContext: Context, expectedUpdate: VerifiedUpdate) {
        synchronized(scopeLock) {
            awaitingPermissionSettingsReturn = false
            clearPendingPermissionReturn(appContext)
            // K4q: só vira falha se a tela ainda espera a permissão DESSA versão; uma retirada no meio fica "atualizado".
            if ((_state.value as? UpdateCheckState.NeedsPermission)?.update == expectedUpdate) {
                enterInstallFailedLocked(
                    context = appContext,
                    reason = UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE,
                    update = expectedUpdate,
                )
            }
        }
    }

    /** Marca sincronamente `ON_RESUME` sob [confirmLock] (sem I/O) e devolve o epoch desta retomada. */
    internal fun markPanelResumed(): Long = synchronized(confirmLock) {
        isPanelResumed = true
        ++panelLifecycleEpoch
    }

    /**
     * Diz ao [UpdateInstallReceiver] se é seguro tentar `startActivity` agora:
     * exige painel resumido e tela interativa (fora disso, Android 10–16 bloqueia BAL em silêncio).
     */
    internal fun canLaunchConfirmationFromReceiver(context: Context): Boolean =
        confirmationLaunchEpochIfAllowed(context) != null

    /** Devolve o epoch atual se o painel está em `ON_RESUME` e a tela está interativa; caso contrário `null`. */
    internal fun confirmationLaunchEpochIfAllowed(context: Context): Long? {
        val epoch = synchronized(confirmLock) {
            if (isPanelResumed) panelLifecycleEpoch else null
        } ?: return null
        return if (isDeviceInteractive(context)) epoch else null
    }

    /** Confirma se o painel permaneceu no mesmo epoch resumido e com tela interativa após `startActivity` do receiver. */
    internal fun isConfirmationLaunchEpochCurrent(context: Context, expectedEpoch: Long): Boolean {
        val stillSameEpoch = synchronized(confirmLock) {
            isPanelResumed && panelLifecycleEpoch == expectedEpoch
        }
        return stillSameEpoch && isDeviceInteractive(context)
    }

    private fun isDeviceInteractive(context: Context): Boolean = try {
        context.getSystemService(PowerManager::class.java)?.isInteractive != false
    } catch (_: Exception) {
        true
    }

    /**
     * Chamado no `ON_RESUME` do `UpdatePanel`:
     * - abre uma única vez o `confirmIntent` guardado se o diálogo de instalação se perdeu em segundo plano (só dentro da validade);
     * - confere de novo a permissão ao voltar dos Ajustes (inclusive após o Android 11+ recriar o processo).
     */
    fun onResumeInUpdatePanel(context: Context) {
        val pendingConfirm = onResumeInUpdatePanelInternal(
            context = context,
            expectedEpoch = null,
            registerHandoff = false,
        ) ?: return
        if (!isInstallSessionAlive(context, pendingConfirm.sessionId)) {
            cleanupDeadInstallSession(context, pendingConfirm.sessionId)
            return
        }
        launchStoredConfirmation(context, pendingConfirm.intent, pendingConfirm.sessionId)
    }

    internal suspend fun onResumeInUpdatePanelFromUi(context: Context, resumeEpoch: Long) {
        // Aguarda eventual restauração de uma corrotina anterior cancelada na rotação para não
        // ler pendingConfirmIntent == null e perder o diálogo até a próxima pausa/retomada.
        awaitPendingConfirmationHandoffs()
        val settleDelayMs = confirmResumeReopenDelayMs
        if (settleDelayMs > 0L && withContext(Dispatchers.IO) { shouldDelayConfirmationOnResume(resumeEpoch) }) {
            delay(settleDelayMs)
        }
        val consumed = AtomicReference<ConsumedConfirmation?>(null)
        val attempted = AtomicBoolean(false)
        try {
            val candidate = withContext(Dispatchers.IO) {
                val pending = onResumeInUpdatePanelInternal(
                    context = context,
                    expectedEpoch = resumeEpoch,
                    registerHandoff = true,
                ) ?: return@withContext null
                val alive = try {
                    isInstallSessionAlive(context, pending.sessionId)
                } catch (error: Throwable) {
                    completePendingConfirmationHandoff(pending.handoff)
                    throw error
                }
                if (!alive) {
                    try {
                        cleanupDeadInstallSession(context, pending.sessionId)
                    } finally {
                        completePendingConfirmationHandoff(pending.handoff)
                    }
                    return@withContext null
                }
                consumed.set(pending)
                pending
            } ?: return
            launchConfirmationFromUi(
                context = context,
                confirmIntent = candidate.intent,
                confirmSessionId = candidate.sessionId,
                expectedEpoch = resumeEpoch,
                attempted = attempted,
                handoff = candidate.handoff,
                fromReceiverPause = candidate.fromReceiverPause,
            )
        } catch (cancelled: CancellationException) {
            val pendingConfirm = consumed.get()
            if (pendingConfirm != null && !attempted.get()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    restorePendingConfirmationForResume(
                        pendingConfirm.intent,
                        pendingConfirm.sessionId,
                        pendingConfirm.handoff,
                        fromReceiverPause = pendingConfirm.fromReceiverPause,
                    )
                }
            }
            throw cancelled
        } finally {
            consumed.get()?.let { completePendingConfirmationHandoff(it.handoff) }
        }
    }

    private fun shouldDelayConfirmationOnResume(expectedEpoch: Long): Boolean = synchronized(scopeLock) {
        val awaiting = _state.value as? UpdateCheckState.AwaitingConfirmation ?: return@synchronized false
        if (activeSessionId == -1) return@synchronized false
        val pendingFromPause = synchronized(confirmLock) {
            isPanelResumed &&
                panelLifecycleEpoch == expectedEpoch &&
                pendingConfirmForResume &&
                pendingConfirmFromReceiverPause &&
                pendingConfirmIntent != null
        }
        pendingFromPause && !isUpdateExpired(awaiting.update, clockMillis())
    }

    private fun isInstallSessionAlive(context: Context, sessionId: Int): Boolean {
        if (sessionId < 0) return false
        val checker = sessionInfoChecker
        if (checker === defaultSessionInfoChecker && sessionId == syntheticTestSessionId) {
            return true
        }
        return checker(context, sessionId)
    }

    /**
     * Reconcilia uma sessão de instalação morta detectada fora de [scopeLock] no `ON_RESUME`.
     * Só limpa se [expectedSessionId] continuar sendo `activeSessionId`, sem operação em curso e
     * ainda em [UpdateCheckState.AwaitingConfirmation]. Abandona a sessão sob [scopeLock] e
     * executa IPC (`sessionAbandoner` e `clearWithdrawnNotice`) fora de [scopeLock].
     */
    private fun cleanupDeadInstallSession(context: Context, expectedSessionId: Int) {
        if (expectedSessionId < 0) return
        val appContext = context.applicationContext ?: context
        var withdrawnWatermark = ManifestReading.UNKNOWN_ISSUED_AT
        var expectedNotice: NotifiedNoticeSnapshot? = null
        val abandoned = synchronized(scopeLock) {
            if (activeSessionId != expectedSessionId || isOperationRunningLocked()) {
                return@synchronized null
            }
            val current = _state.value as? UpdateCheckState.AwaitingConfirmation
                ?: return@synchronized null
            val update = current.update
            val nowMs = clockMillis()
            val installedVersion = installedVersionCodeProvider()
            val store = storeFor(appContext)
            val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
            if (update.versionCode <= installedVersion) {
                awaitingPermissionSettingsReturn = false
                val otherCached = nonWithdrawnCachedOfferLocked(
                    store = store,
                    excludedVersionCode = update.versionCode,
                    watermark = watermark,
                )
                val session = abandonActiveSessionLocked(appContext)
                clearCachedUpdateIfAtMost(appContext, update.versionCode)
                clearPendingPermissionReturnIfVersion(appContext, update.versionCode)
                deleteCachedApk(appContext, update.versionCode)
                offerStamps.remove(update.versionCode)
                transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
                return@synchronized session
            }
            if (isUpdateExpired(update, nowMs)) {
                return@synchronized expireUpdateLocked(appContext, update)
            }
            val stamp = offerIssuedAtLocked(store, update)
            if (stamp > ManifestReading.UNKNOWN_ISSUED_AT && stamp < watermark) {
                val otherCached = nonWithdrawnCachedOfferLocked(
                    store = store,
                    excludedVersionCode = update.versionCode,
                    watermark = watermark,
                )
                val session = abandonActiveSessionLocked(appContext)
                discardWithdrawnOffer(appContext, update)
                transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
                if (otherCached == null) {
                    withdrawnWatermark = watermark
                    expectedNotice = readNotifiedSnapshotLocked(store)
                }
                return@synchronized session
            }
            val newerCached = nonWithdrawnCachedOfferLocked(
                store = store,
                excludedVersionCode = update.versionCode,
                watermark = watermark,
            )?.takeIf { it.versionCode > update.versionCode }
            if (newerCached != null) {
                val session = abandonActiveSessionLocked(appContext)
                discardWithdrawnOffer(appContext, update)
                rememberOfferStamp(newerCached.versionCode, offerIssuedAtLocked(store, newerCached))
                _availableBannerUpdate.value = newerCached
                _state.value = UpdateCheckState.Available(newerCached)
                return@synchronized session
            }
            rememberOfferStamp(update.versionCode, stamp)
            val session = abandonActiveSessionLocked(appContext)
            _availableBannerUpdate.value = update
            _state.value = UpdateCheckState.Available(update)
            session
        }
        abandonSessionsOutsideLock(abandoned)
        val noticeSnapshot = expectedNotice
        if (withdrawnWatermark > ManifestReading.UNKNOWN_ISSUED_AT && noticeSnapshot != null) {
            clearWithdrawnNotice(appContext, withdrawnWatermark, noticeSnapshot)
        }
    }

    private suspend fun awaitPendingConfirmationHandoffs() {
        while (true) {
            val pending = synchronized(confirmLock) {
                pendingConfirmHandoffs.toList()
            }
            if (pending.isEmpty()) return
            for (handoff in pending) {
                handoff.await()
            }
        }
    }

    private fun completePendingConfirmationHandoff(handoff: CompletableDeferred<Unit>?) {
        if (handoff == null) return
        synchronized(confirmLock) {
            pendingConfirmHandoffs.remove(handoff)
        }
        handoff.complete(Unit)
    }

    private fun onResumeInUpdatePanelInternal(
        context: Context,
        expectedEpoch: Long?,
        registerHandoff: Boolean,
    ): ConsumedConfirmation? {
        if (!selfUpdateEnabled()) return null
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        var confirmToLaunch: Intent? = null
        var confirmSessionId = -1
        var confirmHandoff: CompletableDeferred<Unit>? = null
        var confirmFromReceiverPause = false
        var expiredAwaiting = false
        // Ordem das travas sempre scopeLock -> confirmLock (igual a abandonActiveSession e onSecondaryAction).
        val abandonedOnResume = synchronized(scopeLock) {
            val awaiting = _state.value as? UpdateCheckState.AwaitingConfirmation
            val awaitingExpired = awaiting != null && isUpdateExpired(awaiting.update, clockMillis())
            synchronized(confirmLock) {
                val epochMatches = expectedEpoch == null || (isPanelResumed && panelLifecycleEpoch == expectedEpoch)
                if (expectedEpoch == null) {
                    isPanelResumed = true
                    panelLifecycleEpoch++
                }
                if (epochMatches && awaiting != null && !awaitingExpired && pendingConfirmForResume && pendingConfirmIntent != null) {
                    if (activeSessionId != -1) {
                        confirmToLaunch = pendingConfirmIntent
                        confirmSessionId = activeSessionId
                        confirmFromReceiverPause = pendingConfirmFromReceiverPause
                        if (registerHandoff) {
                            confirmHandoff = CompletableDeferred<Unit>().also { pendingConfirmHandoffs.add(it) }
                        }
                    }
                    pendingConfirmIntent = null
                    pendingConfirmForResume = false
                    pendingConfirmFromReceiverPause = false
                    pendingReceiverLaunchEpoch = null
                }
            }
            if (awaiting != null && awaitingExpired) {
                expiredAwaiting = true
                expireUpdateLocked(appContext, awaiting.update)
            } else if (confirmToLaunch == null && !isOperationRunningLocked()) {
                expireOfferOnScreenIfNeededLocked(appContext, clockMillis())
            } else {
                null
            }
        }
        abandonSessionsOutsideLock(abandonedOnResume)
        if (expiredAwaiting) return null
        if (confirmToLaunch != null) {
            return ConsumedConfirmation(
                intent = confirmToLaunch!!,
                sessionId = confirmSessionId,
                handoff = confirmHandoff,
                fromReceiverPause = confirmFromReceiverPause,
            )
        }
        if (expectedEpoch != null && synchronized(confirmLock) { !isPanelResumed || panelLifecycleEpoch != expectedEpoch }) {
            return null
        }
        // Processo recriado após mudar a permissão: o ON_RESUME pode chegar antes do startup hidratar o cache.
        val hasPendingPermission = runCatching {
            storeFor(appContext)?.readPendingPermissionReturn() != null
        }.getOrDefault(false)
        if (hasPendingPermission &&
            (_state.value is UpdateCheckState.NotConfigured || _state.value is UpdateCheckState.Idle)
        ) {
            hydrateCachedUpdate(appContext)
        }
        val abandonedAfterHydrate = synchronized(scopeLock) {
            if (isOperationRunningLocked()) return@synchronized null
            val latest = _state.value as? UpdateCheckState.NeedsPermission
            if (latest != null) {
                val returnedFromSettings = awaitingPermissionSettingsReturn
                awaitingPermissionSettingsReturn = false
                if (isUpdateExpired(latest.update, clockMillis())) {
                    return@synchronized expireUpdateLocked(appContext, latest.update)
                } else if (canInstallChecker(appContext)) {
                    clearPendingPermissionReturn(appContext)
                    beginDownloadVerifyAndInstallLocked(appContext, latest.update)
                } else if (returnedFromSettings) {
                    clearPendingPermissionReturn(appContext)
                    _state.value = latest.copy(permissionStillDenied = true)
                }
                return@synchronized null
            }
            val store = storeFor(appContext) ?: return@synchronized null
            val window = runCatching { store.readPendingPermissionReturnWindow() }.getOrNull()
                ?: return@synchronized null
            val pending = window.pending
            val nowMs = clockMillis()
            val available = (_state.value as? UpdateCheckState.Available)?.update
            val currentBoot = if (window.bootCount != null) {
                runCatching { StoppedWithoutWarning.bootCountProvider(appContext) }.getOrDefault(-1)
            } else {
                -1
            }
            val withinWindow = if (window.bootCount != null &&
                window.requestedAtElapsedMs != null &&
                currentBoot >= 0
            ) {
                if (currentBoot != window.bootCount) {
                    false
                } else {
                    val nowElapsed = elapsedClock()
                    nowElapsed >= window.requestedAtElapsedMs &&
                        (nowElapsed - window.requestedAtElapsedMs) < PERMISSION_RETURN_TIMEOUT_MS
                }
            } else {
                nowMs >= pending.requestedAtMs &&
                    (nowMs - pending.requestedAtMs) < PERMISSION_RETURN_TIMEOUT_MS
            }
            // Consome a marca uma única vez: usada, velha, permissão negada ou oferta trocada, nunca fica pendente.
            runCatching { store.clearPendingPermissionReturn() }
            if (!withinWindow || available == null || available.versionCode != pending.versionCode) {
                return@synchronized null
            }
            if (available.versionCode <= installedVersionCodeProvider()) {
                return@synchronized null
            }
            if (isUpdateExpired(available, nowMs)) {
                return@synchronized expireUpdateLocked(appContext, available)
            }
            if (canInstallChecker(appContext)) {
                beginDownloadVerifyAndInstallLocked(appContext, available)
            } else {
                _state.value = UpdateCheckState.NeedsPermission(available, permissionStillDenied = true)
            }
            null
        }
        abandonSessionsOutsideLock(abandonedAfterHydrate)
        return null
    }

    /** Chamado no `ON_PAUSE` / `onDispose` do `UpdatePanel` para saber quando o painel saiu de foco. */
    fun onPauseInUpdatePanel() {
        synchronized(confirmLock) {
            isPanelResumed = false
            panelLifecycleEpoch++
            // Decisão conservadora: sem Activity na assinatura não dá para distinguir rotação (isChangingConfigurations)
            // nem abertura real do diálogo oficial do PackageInstaller de um bloqueio silencioso de BAL no Android 10–16.
            // Se o usuário cancelar no diálogo, STATUS_FAILURE_ABORTED limpa pendingConfirm* e nada reabre; se ele apenas
            // saiu/apagou a tela ou sofreu BAL silencioso, reabre uma única vez no próximo ON_RESUME (sem loop e sem
            // quebrar UpdateInstallerTest:242, que testa ON_RESUME -> onReceive -> ON_RESUME sem ON_PAUSE).
            if (pendingConfirmIntent != null && pendingReceiverLaunchEpoch != null) {
                pendingConfirmForResume = true
                pendingConfirmFromReceiverPause = true
                pendingReceiverLaunchEpoch = null
            }
        }
    }

    /**
     * A decisão (ler o estado da tela) e a ação (consultar, baixar, instalar) rodam sob [scopeLock], a mesma trava da retirada de uma
     * oferta (K3c). Antes o estado era lido solto e só depois `startUpdate` pegava a trava: um toque velho em "Tentar de novo" que já
     * tinha lido `InstallFailed` baixava e instalava a versão que o canal retirou no meio. A trava é reentrante: `startUpdate` e
     * `checkForUpdates` seguem pegando a deles. A abertura da Activity de confirmação acontece fora de [scopeLock].
     */
    fun onSecondaryAction(context: Context) {
        if (!selfUpdateEnabled()) return
        val result = synchronized(scopeLock) {
            onSecondaryActionLocked(context, registerHandoff = false)
        }
        abandonSessionsOutsideLock(result.abandonedSession)
        val pendingConfirm = result.pendingConfirm
        if (pendingConfirm != null) {
            var launched = false
            try {
                launched = launchStoredConfirmation(context, pendingConfirm.intent, pendingConfirm.sessionId)
            } finally {
                finishConfirmationLaunch(pendingConfirm.sessionId, resetCooldown = !launched)
            }
        }
    }

    internal suspend fun onSecondaryActionFromUi(context: Context) {
        if (!selfUpdateEnabled()) return
        val consumed = AtomicReference<ConsumedConfirmation?>(null)
        val attempted = AtomicBoolean(false)
        val launchedOk = AtomicBoolean(false)
        val restoredBeforeAttempt = AtomicBoolean(false)
        try {
            withContext(Dispatchers.IO) {
                val result = synchronized(scopeLock) {
                    onSecondaryActionLocked(context, registerHandoff = true)
                }
                result.pendingConfirm?.also { consumed.set(it) }
                abandonSessionsOutsideLock(result.abandonedSession)
            }
            val pendingConfirm = consumed.get() ?: return
            launchedOk.set(
                launchConfirmationFromUi(
                    context = context,
                    confirmIntent = pendingConfirm.intent,
                    confirmSessionId = pendingConfirm.sessionId,
                    expectedEpoch = null,
                    attempted = attempted,
                    handoff = pendingConfirm.handoff,
                ),
            )
        } catch (cancelled: CancellationException) {
            val pendingConfirm = consumed.get()
            if (pendingConfirm != null && !attempted.get()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        restorePendingConfirmationForResume(
                            pendingConfirm.intent,
                            pendingConfirm.sessionId,
                            pendingConfirm.handoff,
                        )
                    } finally {
                        restoredBeforeAttempt.set(true)
                    }
                }
            }
            throw cancelled
        } finally {
            consumed.get()?.let { pendingConfirm ->
                completePendingConfirmationHandoff(pendingConfirm.handoff)
                if (!restoredBeforeAttempt.get()) {
                    finishConfirmationLaunch(pendingConfirm.sessionId, resetCooldown = !launchedOk.get())
                }
            }
        }
    }

    private fun isConfirmationLaunchProtectedLocked(sessionId: Int, nowElapsedMs: Long): Boolean {
        if (confirmationLaunchInFlight) return true
        if (sessionId == -1 || lastConfirmationLaunchSessionId != sessionId) return false
        val lastAt = lastConfirmationLaunchAtMs
        return lastAt >= 0L && nowElapsedMs >= lastAt && nowElapsedMs - lastAt < CONFIRM_LAUNCH_COOLDOWN_MS
    }

    private fun finishConfirmationLaunch(sessionId: Int, resetCooldown: Boolean) {
        synchronized(confirmLock) {
            if (lastConfirmationLaunchSessionId == sessionId) {
                confirmationLaunchInFlight = false
                if (resetCooldown) {
                    lastConfirmationLaunchSessionId = -1
                    lastConfirmationLaunchAtMs = -1L
                }
            }
        }
    }

    private fun onSecondaryActionLocked(context: Context, registerHandoff: Boolean): SecondaryActionResult {
        val appContext = context.applicationContext ?: context
        lastAppContext = appContext
        when (val current = _state.value) {
            is UpdateCheckState.Checking,
            is UpdateCheckState.Preparing,
            is UpdateCheckState.Downloading,
            is UpdateCheckState.Verifying -> return SecondaryActionResult()
            is UpdateCheckState.AwaitingConfirmation -> {
                if (isUpdateExpired(current.update, clockMillis())) {
                    return SecondaryActionResult(abandonedSession = expireUpdateLocked(appContext, current.update))
                }
                val confirmSessionId = activeSessionId
                val nowElapsedMs = elapsedClock()
                var skipStartUpdate = false
                var confirmHandoff: CompletableDeferred<Unit>? = null
                val confirmToLaunch = synchronized(confirmLock) {
                    if (confirmationLaunchInFlight) {
                        skipStartUpdate = true
                        null
                    } else {
                        val intent = pendingConfirmIntent
                        if (intent != null && confirmSessionId != -1) {
                            pendingConfirmIntent = null
                            pendingConfirmForResume = false
                            pendingConfirmFromReceiverPause = false
                            pendingReceiverLaunchEpoch = null
                            confirmationLaunchInFlight = true
                            lastConfirmationLaunchSessionId = confirmSessionId
                            lastConfirmationLaunchAtMs = nowElapsedMs
                            if (registerHandoff) {
                                confirmHandoff = CompletableDeferred<Unit>().also { pendingConfirmHandoffs.add(it) }
                            }
                            intent
                        } else if (confirmSessionId != -1 && isConfirmationLaunchProtectedLocked(confirmSessionId, nowElapsedMs)) {
                            skipStartUpdate = true
                            null
                        } else {
                            null
                        }
                    }
                }
                if (confirmToLaunch != null && confirmSessionId != -1) {
                    return SecondaryActionResult(
                        pendingConfirm = ConsumedConfirmation(confirmToLaunch, confirmSessionId, confirmHandoff),
                    )
                } else if (!skipStartUpdate) {
                    return SecondaryActionResult(abandonedSession = startUpdateLocked(context, current.update))
                }
            }
            is UpdateCheckState.InstallFailed -> {
                if (current.reason in refetchReasons || isUpdateExpired(current.update, clockMillis())) {
                    deleteCachedApk(appContext, current.update.versionCode)
                    if (_availableBannerUpdate.value == current.update) {
                        _availableBannerUpdate.value = null
                    }
                    clearCachedUpdateIfVersion(appContext, current.update.versionCode)
                    return SecondaryActionResult(abandonedSession = checkForUpdatesLocked(appContext))
                } else {
                    return SecondaryActionResult(abandonedSession = startUpdateLocked(context, current.update))
                }
            }
            else -> return SecondaryActionResult(abandonedSession = checkForUpdatesLocked(appContext))
        }
        return SecondaryActionResult()
    }

    private fun launchStoredConfirmation(
        context: Context,
        confirmIntent: Intent,
        expectedSessionId: Int,
    ): Boolean {
        if (expectedSessionId == -1) return false
        val stillCurrentBeforeLaunch = synchronized(scopeLock) {
            activeSessionId == expectedSessionId
        }
        if (!stillCurrentBeforeLaunch) return false
        val failure = UpdateInstaller.launchConfirmationIntent(context, confirmIntent)
        if (failure != null) {
            handleLaunchConfirmationFailure(context, expectedSessionId, failure)
            return false
        }
        return true
    }

    private suspend fun launchConfirmationFromUi(
        context: Context,
        confirmIntent: Intent,
        confirmSessionId: Int,
        expectedEpoch: Long?,
        attempted: AtomicBoolean,
        handoff: CompletableDeferred<Unit>?,
        fromReceiverPause: Boolean = false,
    ): Boolean {
        val failure = withContext(Dispatchers.Main.immediate) {
            val stillResumed = expectedEpoch == null || synchronized(confirmLock) {
                isPanelResumed && panelLifecycleEpoch == expectedEpoch
            }
            if (!stillResumed || activeSessionId != confirmSessionId) {
                null
            } else {
                attempted.set(true)
                completePendingConfirmationHandoff(handoff)
                UpdateInstaller.launchConfirmationIntent(context, confirmIntent)
            }
        }
        if (!attempted.get()) {
            if (expectedEpoch != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    restorePendingConfirmationForResume(
                        confirmIntent,
                        confirmSessionId,
                        handoff,
                        fromReceiverPause = fromReceiverPause,
                    )
                }
            } else {
                completePendingConfirmationHandoff(handoff)
            }
            return false
        }
        if (failure != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                handleLaunchConfirmationFailure(context, confirmSessionId, failure)
            }
            return false
        }
        return true
    }

    private fun restorePendingConfirmationForResume(
        confirmIntent: Intent,
        expectedSessionId: Int,
        handoff: CompletableDeferred<Unit>? = null,
        fromReceiverPause: Boolean = false,
    ) {
        try {
            synchronized(scopeLock) {
                if (activeSessionId != expectedSessionId || _state.value !is UpdateCheckState.AwaitingConfirmation) return
                synchronized(confirmLock) {
                    if (pendingConfirmIntent == null) {
                        pendingConfirmIntent = Intent(confirmIntent)
                        pendingConfirmForResume = true
                        pendingConfirmFromReceiverPause = fromReceiverPause
                        pendingReceiverLaunchEpoch = null
                    }
                    if (lastConfirmationLaunchSessionId == expectedSessionId) {
                        confirmationLaunchInFlight = false
                        lastConfirmationLaunchSessionId = -1
                        lastConfirmationLaunchAtMs = -1L
                    }
                }
            }
        } finally {
            completePendingConfirmationHandoff(handoff)
        }
    }

    private fun handleLaunchConfirmationFailure(
        context: Context,
        expectedSessionId: Int,
        failure: UpdateFailureReason,
    ) {
        val abandoned = synchronized(scopeLock) {
            if (activeSessionId != expectedSessionId) return@synchronized null
            val update = activeInstallUpdate
                ?: (_state.value as? UpdateCheckState.AwaitingConfirmation)?.update
            val session = abandonActiveSessionLocked(context)
            if (update != null) {
                enterInstallFailedLocked(context, failure, update)
            }
            session
        }
        abandonSessionsOutsideLock(abandoned)
    }

    private fun clearPendingConfirmation() {
        synchronized(confirmLock) {
            pendingConfirmIntent = null
            pendingConfirmForResume = false
            pendingConfirmFromReceiverPause = false
            pendingReceiverLaunchEpoch = null
            confirmationLaunchInFlight = false
            lastConfirmationLaunchSessionId = -1
            lastConfirmationLaunchAtMs = -1L
        }
    }

    private fun deleteCachedApk(context: Context?, versionCode: Int) {
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext ?: return
        runCatching {
            val updatesDir = UpdateCleanup.updatesDir(target)
            File(updatesDir, "$versionCode.apk").delete()
            File(updatesDir, "$versionCode.apk.part").delete()
        }
    }

    /** Chamar sob [scopeLock]. Para motivos fora de [refetchReasons], preserva APK e cache. */
    private fun enterInstallFailedLocked(context: Context?, reason: UpdateFailureReason, update: VerifiedUpdate) {
        if (reason in refetchReasons) {
            deleteCachedApk(context, update.versionCode)
            if (_availableBannerUpdate.value == update) {
                _availableBannerUpdate.value = null
            }
            clearCachedUpdateIfVersion(context, update.versionCode)
        }
        _state.value = UpdateCheckState.InstallFailed(reason, update)
    }

    private data class OfferCacheSnapshot(
        val watermark: Long,
        val cached: VerifiedUpdate?,
        val cachedStamp: Long,
    ) {
        fun hasNewerOfferThan(before: OfferCacheSnapshot): Boolean =
            cached != null && (
                watermark > before.watermark ||
                    cached != before.cached ||
                    cachedStamp > before.cachedStamp
                )
    }

    private fun readOfferCacheSnapshot(store: SharedPrefsUpdateCheckStore?): OfferCacheSnapshot {
        if (store == null) {
            return OfferCacheSnapshot(
                watermark = ManifestReading.UNKNOWN_ISSUED_AT,
                cached = null,
                cachedStamp = ManifestReading.UNKNOWN_ISSUED_AT,
            )
        }
        val cached = runCatching { store.readCachedUpdate() }.getOrNull()
        val cachedStamp = cached?.let {
            runCatching { store.readCachedOfferIssuedAt(it.versionCode) }.getOrNull()
        } ?: ManifestReading.UNKNOWN_ISSUED_AT
        val watermark = runCatching { store.readMaxManifestIssuedAt() }
            .getOrDefault(ManifestReading.UNKNOWN_ISSUED_AT)
        return OfferCacheSnapshot(watermark = watermark, cached = cached, cachedStamp = cachedStamp)
    }

    private data class ObsoleteInstallGuardResult(
        val handled: Boolean,
        val abandonedSession: AbandonedSession? = null,
    )

    private fun guardObsoleteInstallEventLocked(
        target: Context?,
        store: SharedPrefsUpdateCheckStore?,
        update: VerifiedUpdate,
        restoredFromDisk: Boolean,
        preserveLiveNewerOffer: Boolean,
    ): ObsoleteInstallGuardResult {
        val cached = validCachedOfferLocked(store)
        val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
        if (restoredFromDisk && update.versionCode <= installedVersionCodeProvider()) {
            val otherCached = nonWithdrawnCachedOfferLocked(store, update.versionCode, watermark)
            val abandoned = abandonActiveSessionLocked(target)
            clearCachedUpdateIfAtMost(target, update.versionCode)
            clearPendingPermissionReturnIfVersion(target, update.versionCode)
            deleteCachedApk(target, update.versionCode)
            offerStamps.remove(update.versionCode)
            transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
            return ObsoleteInstallGuardResult(handled = true, abandonedSession = abandoned)
        }
        if (target != null && isUpdateExpired(update, clockMillis())) {
            return ObsoleteInstallGuardResult(
                handled = true,
                abandonedSession = expireUpdateLocked(target, update),
            )
        }
        val stamp = offerIssuedAtLocked(store, update)
        val newerOfferInCache = cached != null && cached.versionCode > update.versionCode
        // K4e: só preserva sessão viva já em confirmação quando uma versão maior chegou ao cache;
        // se a oferta saiu/foi substituída antes de entrar em AwaitingConfirmation, aborta.
        val liveAwaitingConfirmation = preserveLiveNewerOffer &&
            !restoredFromDisk &&
            _state.value is UpdateCheckState.AwaitingConfirmation &&
            !isOperationRunningLocked()
        if (target != null &&
            stamp > ManifestReading.UNKNOWN_ISSUED_AT &&
            stamp < watermark &&
            !(liveAwaitingConfirmation && newerOfferInCache)
        ) {
            val otherCached = nonWithdrawnCachedOfferLocked(store, update.versionCode, watermark)
            val abandoned = abandonActiveSessionLocked(target)
            discardWithdrawnOffer(target, update)
            transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
            return ObsoleteInstallGuardResult(handled = true, abandonedSession = abandoned)
        }
        return ObsoleteInstallGuardResult(handled = false)
    }

    private data class AbandonedSession(
        val target: Context?,
        val previousId: Int,
        val persistedId: Int,
    )

    private data class AcceptOfferResult(
        val accepted: Boolean,
        val abandonedSession: AbandonedSession? = null,
    )

    private data class WithdrawalAbortResult(
        val aborted: Boolean,
        val abandonedSession: AbandonedSession? = null,
    )

    private data class SecondaryActionResult(
        val pendingConfirm: ConsumedConfirmation? = null,
        val abandonedSession: AbandonedSession? = null,
    )

    /** Ordem das travas sempre `scopeLock -> confirmLock`; IPC [sessionAbandoner] roda fora de `scopeLock`. */
    private fun abandonActiveSessionLocked(context: Context?): AbandonedSession {
        clearPendingConfirmation()
        val target = context?.let { it.applicationContext ?: it } ?: lastAppContext
        val persistedId = target?.let { runCatching { ActiveInstallSessionStore.read(it)?.sessionId }.getOrNull() } ?: -1
        val previousId = if (activeSessionId != -1) activeSessionId else persistedId
        activeSessionId = -1
        syntheticTestSessionId = -1
        activeInstallUpdate = null
        if (target != null) {
            runCatching { ActiveInstallSessionStore.clear(target) }
        }
        return AbandonedSession(target = target, previousId = previousId, persistedId = persistedId)
    }

    private fun abandonSessionsOutsideLock(abandoned: AbandonedSession?) {
        val target = abandoned?.target ?: return
        if (abandoned.previousId != -1) {
            sessionAbandoner(target, abandoned.previousId)
        }
        if (abandoned.persistedId != -1 && abandoned.persistedId != abandoned.previousId) {
            sessionAbandoner(target, abandoned.persistedId)
        }
    }

    private fun abandonActiveSession(context: Context?): Int {
        val abandoned = synchronized(scopeLock) { abandonActiveSessionLocked(context) }
        abandonSessionsOutsideLock(abandoned)
        return abandoned.previousId
    }

    private fun failOperationFromWorker(
        appContext: Context,
        self: Job?,
        reason: UpdateFailureReason,
        update: VerifiedUpdate,
        apkFile: File?,
        abandonActiveSession: Boolean,
    ) {
        val abandoned = synchronized(scopeLock) {
            if (activeJob !== self || self?.isActive == false) {
                return@synchronized null
            }
            if (isUpdateExpired(update, clockMillis())) {
                val session = expireUpdateLocked(appContext, update)
                deleteCachedApk(appContext, update.versionCode)
                apkFile?.delete()
                offerStamps.remove(update.versionCode)
                return@synchronized session
            }
            val targetApk = apkFile ?: File(UpdateCleanup.updatesDir(appContext), "${update.versionCode}.apk")
            val withdrawal = abortIfWithdrawnBeforeInstallLocked(appContext, storeFor(appContext), update, targetApk)
            if (withdrawal.aborted) {
                return@synchronized withdrawal.abandonedSession
            }
            val session = if (abandonActiveSession) abandonActiveSessionLocked(appContext) else null
            enterInstallFailedLocked(appContext, reason, update)
            if (reason in refetchReasons) {
                apkFile?.delete()
            }
            session
        }
        abandonSessionsOutsideLock(abandoned)
    }

    /** Deve ser chamado com [scopeLock] adquirido e nenhuma outra operação ativa. */
    private fun beginDownloadVerifyAndInstallLocked(appContext: Context, update: VerifiedUpdate) {
        if (!downloadActive.compareAndSet(false, true)) return
        // Preserva o carimbo do cache antes do download: se o canal retirar a oferta enquanto o arquivo baixa,
        // clearCachedOfferIfWithdrawn limpa o cache do disco, mas ainda precisamos comparar o carimbo antes de instalar.
        rememberOfferStamp(update.versionCode, offerIssuedAtLocked(storeFor(appContext), update))
        _state.value = UpdateCheckState.Preparing(update)
        val job = workScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val previousSessionId = abandonActiveSession(appContext)
                coroutineContext.ensureActive()
                val updatesDir = UpdateCleanup.updatesDir(appContext)
                val cachedApk = File(updatesDir, "${update.versionCode}.apk")
                val apkFile = if (cachedApk.isFile && verifyFileSha256(cachedApk, update.sha256)) {
                    cachedApk
                } else {
                    cachedApk.delete()
                    _state.value = UpdateCheckState.Downloading(update, bytesDownloaded = 0L, totalBytes = null)
                    var lastPublishedPercent = -1
                    var lastPublishedAtMs = 0L
                    val currentJob = coroutineContext[Job]
                    apkDownloader(
                        updatesDir,
                        update,
                        { progress ->
                            if (currentJob == null || currentJob.isActive) {
                                val nowMs = clockMillis()
                                val percent = progress.totalBytes?.takeIf { it > 0L }?.let { total ->
                                    ((progress.bytesDownloaded.coerceIn(0L, total) * 100L) / total).toInt()
                                }
                                val shouldEmit = when {
                                    percent != null -> percent != lastPublishedPercent
                                    else -> lastPublishedAtMs == 0L || (nowMs - lastPublishedAtMs) >= 200L
                                }
                                if (shouldEmit) {
                                    if (percent != null) lastPublishedPercent = percent
                                    lastPublishedAtMs = nowMs
                                    _state.value = UpdateCheckState.Downloading(
                                        update = update,
                                        bytesDownloaded = progress.bytesDownloaded,
                                        totalBytes = progress.totalBytes,
                                    )
                                }
                            }
                        },
                        { currentJob?.isActive == false },
                    )
                }

                coroutineContext.ensureActive()
                _state.value = UpdateCheckState.Verifying(update)
                if (!verifyFileSha256(apkFile, update.sha256)) {
                    failOperationFromWorker(
                        appContext = appContext,
                        self = self,
                        reason = UpdateFailureReason.INTEGRITY_FAILED,
                        update = update,
                        apkFile = apkFile,
                        abandonActiveSession = false,
                    )
                    return@launch
                }

                val validation = apkValidator(appContext, apkFile, update.versionCode)
                coroutineContext.ensureActive()
                if (validation is ApkValidationResult.Invalid) {
                    failOperationFromWorker(
                        appContext = appContext,
                        self = self,
                        reason = classifyApkValidationFailure(validation.reason),
                        update = update,
                        apkFile = apkFile,
                        abandonActiveSession = false,
                    )
                    return@launch
                }

                if (!canInstallChecker(appContext)) {
                    val abandoned = synchronized(scopeLock) {
                        if (activeJob !== self || self?.isActive == false) {
                            return@synchronized null
                        }
                        if (isUpdateExpired(update, clockMillis())) {
                            val session = expireUpdateLocked(appContext, update)
                            deleteCachedApk(appContext, update.versionCode)
                            apkFile.delete()
                            offerStamps.remove(update.versionCode)
                            return@synchronized session
                        }
                        val withdrawal = abortIfWithdrawnBeforeInstallLocked(appContext, storeFor(appContext), update, apkFile)
                        if (withdrawal.aborted) {
                            return@synchronized withdrawal.abandonedSession
                        }
                        awaitingPermissionSettingsReturn = false
                        val session = abandonActiveSessionLocked(appContext)
                        _state.value = UpdateCheckState.NeedsPermission(update)
                        session
                    }
                    abandonSessionsOutsideLock(abandoned)
                    return@launch
                }

                coroutineContext.ensureActive()
                var shouldAbortBeforeInstall = false
                val preInstallAbandoned = synchronized(scopeLock) {
                    if (activeJob !== self || self?.isActive == false) {
                        shouldAbortBeforeInstall = true
                        return@synchronized null
                    }
                    if (isUpdateExpired(update, clockMillis())) {
                        val session = expireUpdateLocked(appContext, update)
                        deleteCachedApk(appContext, update.versionCode)
                        apkFile.delete()
                        offerStamps.remove(update.versionCode)
                        shouldAbortBeforeInstall = true
                        return@synchronized session
                    }
                    val withdrawal = abortIfWithdrawnBeforeInstallLocked(appContext, storeFor(appContext), update, apkFile)
                    if (withdrawal.aborted) {
                        shouldAbortBeforeInstall = true
                        return@synchronized withdrawal.abandonedSession
                    }
                    activeInstallUpdate = update
                    null
                }
                abandonSessionsOutsideLock(preInstallAbandoned)
                if (shouldAbortBeforeInstall) return@launch
                val activeInstaller = apkInstaller
                val useRealInstaller = activeInstaller === defaultApkInstaller
                val registerSession: (Int) -> Boolean = { sessionId ->
                    prepareAndRegisterSession(
                        appContext = appContext,
                        self = self,
                        update = update,
                        apkFile = apkFile,
                        sessionId = sessionId,
                        abandonOnReject = !useRealInstaller,
                    )
                }
                if (useRealInstaller) {
                    UpdateInstaller.installWithCommitGate(
                        context = appContext,
                        apkFile = apkFile,
                        expectedVersionCode = update.versionCode,
                        previousSessionId = previousSessionId,
                        onBeforeCommit = registerSession,
                    )
                } else {
                    activeInstaller(
                        appContext,
                        apkFile,
                        update.versionCode,
                        previousSessionId,
                    ) { sessionId ->
                        registerSession(sessionId)
                    }
                }
                val postInstallAbandoned = synchronized(scopeLock) {
                    if (activeJob === self && activeSessionId != -1) {
                        if (isUpdateExpired(update, clockMillis())) {
                            val session = expireUpdateLocked(appContext, update)
                            deleteCachedApk(appContext, update.versionCode)
                            apkFile.delete()
                            offerStamps.remove(update.versionCode)
                            session
                        } else {
                            val withdrawal = abortIfWithdrawnBeforeInstallLocked(appContext, storeFor(appContext), update, apkFile)
                            if (withdrawal.aborted) {
                                withdrawal.abandonedSession
                            } else {
                                if (_state.value is UpdateCheckState.Verifying) {
                                    _state.value = UpdateCheckState.AwaitingConfirmation(update)
                                }
                                null
                            }
                        }
                    } else {
                        null
                    }
                }
                abandonSessionsOutsideLock(postInstallAbandoned)
            } catch (cancelled: CancellationException) {
                val abandoned = synchronized(scopeLock) {
                    if (activeJob === coroutineContext[Job]) {
                        clearPendingPermissionReturn(appContext)
                        abandonActiveSessionLocked(appContext)
                    } else {
                        null
                    }
                }
                abandonSessionsOutsideLock(abandoned)
                throw cancelled
            } catch (downloadError: UpdateDownloadException) {
                val isCancel = downloadError.failure == UpdateDownloadFailure.CANCELLED || !coroutineContext.isActive
                if (isCancel) {
                    val abandoned = synchronized(scopeLock) {
                        if (activeJob === coroutineContext[Job]) {
                            clearPendingPermissionReturn(appContext)
                            abandonActiveSessionLocked(appContext)
                        } else {
                            null
                        }
                    }
                    abandonSessionsOutsideLock(abandoned)
                    throw CancellationException("Download cancelled").apply { initCause(downloadError) }
                }
                failOperationFromWorker(
                    appContext = appContext,
                    self = self,
                    reason = classifyDownloadFailure(downloadError),
                    update = update,
                    apkFile = null,
                    abandonActiveSession = false,
                )
            } catch (error: Exception) {
                if (!coroutineContext.isActive) {
                    val abandoned = synchronized(scopeLock) {
                        if (activeJob === coroutineContext[Job]) {
                            abandonActiveSessionLocked(appContext)
                        } else {
                            null
                        }
                    }
                    abandonSessionsOutsideLock(abandoned)
                    throw CancellationException("Update cancelled").apply { initCause(error) }
                }
                failOperationFromWorker(
                    appContext = appContext,
                    self = self,
                    reason = classifyInstallException(error),
                    update = update,
                    apkFile = null,
                    abandonActiveSession = true,
                )
            } finally {
                synchronized(scopeLock) {
                    if (activeJob === self) {
                        downloadActive.set(false)
                        activeJob = null
                        if (activeSessionId == -1) {
                            activeInstallUpdate = null
                        }
                        if (isBusyState(_state.value)) {
                            _state.value = UpdateCheckState.Available(update)
                        }
                    }
                }
            }
        }
        activeJob = job
        job.start()
    }

    private fun nonWithdrawnCachedOfferLocked(
        store: SharedPrefsUpdateCheckStore?,
        excludedVersionCode: Int,
        watermark: Long,
    ): VerifiedUpdate? = validCachedOfferLocked(store)?.takeIf { candidate ->
        if (candidate.versionCode == excludedVersionCode) return@takeIf false
        val candidateStamp = offerIssuedAtLocked(store, candidate)
        !(candidateStamp > ManifestReading.UNKNOWN_ISSUED_AT && candidateStamp < watermark)
    }

    private fun transitionAfterWithdrawnOfferLocked(
        store: SharedPrefsUpdateCheckStore?,
        withdrawnVersionCode: Int,
        otherCached: VerifiedUpdate?,
    ) {
        if (otherCached != null) {
            rememberOfferStamp(otherCached.versionCode, offerIssuedAtLocked(store, otherCached))
            _availableBannerUpdate.value = otherCached
            _state.value = UpdateCheckState.Available(otherCached)
        } else {
            if (_availableBannerUpdate.value?.versionCode == withdrawnVersionCode) {
                _availableBannerUpdate.value = null
            }
            _state.value = UpdateCheckState.UpToDate
        }
    }

    private fun abortIfWithdrawnBeforeInstallLocked(
        appContext: Context,
        store: SharedPrefsUpdateCheckStore?,
        update: VerifiedUpdate,
        apkFile: File,
    ): WithdrawalAbortResult {
        val stamp = offerIssuedAtLocked(store, update)
        val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
        if (stamp <= ManifestReading.UNKNOWN_ISSUED_AT || stamp >= watermark) {
            return WithdrawalAbortResult(aborted = false)
        }
        val otherCached = nonWithdrawnCachedOfferLocked(store, excludedVersionCode = update.versionCode, watermark = watermark)
        val abandoned = abandonActiveSessionLocked(appContext)
        discardWithdrawnOffer(appContext, update)
        apkFile.delete()
        transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
        return WithdrawalAbortResult(aborted = true, abandonedSession = abandoned)
    }

    private fun prepareAndRegisterSession(
        appContext: Context,
        self: Job?,
        update: VerifiedUpdate,
        apkFile: File,
        sessionId: Int,
        abandonOnReject: Boolean,
    ): Boolean {
        var abandoned: AbandonedSession? = null
        val rejected = synchronized(scopeLock) {
            if (activeJob !== self || self?.isActive == false) {
                if (activeJob === self && activeSessionId == -1) {
                    activeInstallUpdate = null
                }
                return@synchronized true
            }
            if (isUpdateExpired(update, clockMillis())) {
                abandoned = expireUpdateLocked(appContext, update)
                deleteCachedApk(appContext, update.versionCode)
                apkFile.delete()
                offerStamps.remove(update.versionCode)
                return@synchronized true
            }
            val store = storeFor(appContext)
            val withdrawal = abortIfWithdrawnBeforeInstallLocked(appContext, store, update, apkFile)
            if (withdrawal.aborted) {
                abandoned = withdrawal.abandonedSession
                return@synchronized true
            }
            if (update.versionCode <= installedVersionCodeProvider()) {
                val watermark = store?.readMaxManifestIssuedAt() ?: ManifestReading.UNKNOWN_ISSUED_AT
                val otherCached = nonWithdrawnCachedOfferLocked(store, update.versionCode, watermark)
                abandoned = abandonActiveSessionLocked(appContext)
                discardWithdrawnOffer(appContext, update)
                apkFile.delete()
                transitionAfterWithdrawnOfferLocked(store, update.versionCode, otherCached)
                return@synchronized true
            }
            activeSessionId = sessionId
            syntheticTestSessionId = -1
            activeInstallUpdate = update
            runCatching {
                ActiveInstallSessionStore.save(appContext, sessionId, update, clockMillis())
            }
            false
        }
        abandonSessionsOutsideLock(abandoned)
        if (rejected && abandonOnReject && sessionId >= 0 &&
            abandoned?.previousId != sessionId &&
            abandoned?.persistedId != sessionId
        ) {
            sessionAbandoner(appContext, sessionId)
        }
        return !rejected
    }

    /**
     * Evento do instalador do sistema. Confere a sessão e escreve o estado sob [scopeLock] (K3c): a retirada de uma oferta abandona a
     * sessão e põe a tela em "atualizado" sob a mesma trava, e um evento atrasado que já tinha passado da conferência escrevia
     * `InstallFailed`/`AwaitingConfirmation` da versão retirada por cima. Com a trava, ou ele vê a sessão abandonada (`-1`) e some, ou
     * aplica antes da retirada e a retirada vem depois.
     */
    private fun handleInstallEvent(event: InstallCallbackEvent) {
        if (!selfUpdateEnabled()) return
        val sessionToAbandon = synchronized(scopeLock) { handleInstallEventLocked(event) }
        abandonSessionsOutsideLock(sessionToAbandon)
    }

    private fun handleInstallEventLocked(event: InstallCallbackEvent): AbandonedSession? {
        var restoredFromDisk = false
        if (activeSessionId == -1) {
            val target = lastAppContext ?: return null
            if (event.sessionId < 0) return null
            val persisted = runCatching { ActiveInstallSessionStore.read(target) }.getOrNull() ?: return null
            if (persisted.sessionId != event.sessionId) return null
            activeSessionId = persisted.sessionId
            syntheticTestSessionId = -1
            activeInstallUpdate = persisted.update
            restoredFromDisk = true
            val store = storeFor(target)
            rememberOfferStamp(persisted.update.versionCode, offerIssuedAtLocked(store, persisted.update))
        }
        val expectedSession = activeSessionId
        if (expectedSession == -1) {
            return null
        }
        if (event.sessionId != -1 && event.sessionId != expectedSession) {
            return null
        }
        val update = activeInstallUpdate
            ?: (_state.value as? UpdateCheckState.AwaitingConfirmation)?.update
            ?: return null

        return when (event) {
            is InstallCallbackEvent.PendingUserAction -> {
                val target = lastAppContext
                val store = storeFor(target)
                val guard = guardObsoleteInstallEventLocked(
                    target = target,
                    store = store,
                    update = update,
                    restoredFromDisk = restoredFromDisk,
                    preserveLiveNewerOffer = true,
                )
                if (guard.handled) {
                    return guard.abandonedSession
                }
                synchronized(confirmLock) {
                    pendingConfirmIntent = event.confirmIntent?.let { Intent(it) }
                    val keepForResume = event.confirmIntent != null &&
                        (!isPanelResumed || !event.launchedFromReceiver)
                    pendingConfirmForResume = keepForResume
                    pendingConfirmFromReceiverPause = keepForResume && event.attemptedReceiverLaunch
                    pendingReceiverLaunchEpoch = if (event.confirmIntent != null && !keepForResume) {
                        panelLifecycleEpoch
                    } else {
                        null
                    }
                    confirmationLaunchInFlight = false
                    lastConfirmationLaunchSessionId = -1
                    lastConfirmationLaunchAtMs = -1L
                }
                _state.value = UpdateCheckState.AwaitingConfirmation(update)
                null
            }
            is InstallCallbackEvent.Succeeded -> {
                clearPendingConfirmation()
                activeSessionId = -1
                syntheticTestSessionId = -1
                activeInstallUpdate = null
                lastAppContext?.let { runCatching { ActiveInstallSessionStore.clear(it) } }
                if ((_availableBannerUpdate.value?.versionCode ?: 0) <= update.versionCode) {
                    _availableBannerUpdate.value = null
                }
                clearCachedUpdateIfAtMost(lastAppContext, update.versionCode)
                clearPendingPermissionReturn(lastAppContext)
                lastAppContext?.let { UpdateNotification(it).clearIfInstalled(update.versionCode) }
                _state.value = UpdateCheckState.Installed(update)
                null
            }
            is InstallCallbackEvent.Failed -> {
                val target = lastAppContext
                val store = storeFor(target)
                val guard = guardObsoleteInstallEventLocked(
                    target = target,
                    store = store,
                    update = update,
                    restoredFromDisk = restoredFromDisk,
                    preserveLiveNewerOffer = false,
                )
                if (guard.handled) {
                    return guard.abandonedSession
                }
                clearPendingConfirmation()
                activeSessionId = -1
                syntheticTestSessionId = -1
                activeInstallUpdate = null
                target?.let { runCatching { ActiveInstallSessionStore.clear(it) } }
                clearPendingPermissionReturn(target)
                enterInstallFailedLocked(target, event.reason, update)
                if (target != null && event.reason == UpdateFailureReason.INSTALL_FAILED && expectedSession >= 0) {
                    AbandonedSession(target = target, previousId = expectedSession, persistedId = -1)
                } else {
                    null
                }
            }
        }
    }

    /** Costura de teste: segura a trava da tela, como a retirada de uma oferta em andamento. */
    internal fun <T> withScopeLockForTest(block: () -> T): T = synchronized(scopeLock) { block() }

    /** Costura de teste: informa se há `confirmIntent` guardado sob [confirmLock]. */
    internal fun hasPendingConfirmationForTest(): Boolean = synchronized(confirmLock) {
        pendingConfirmIntent != null
    }

    /** Costura de teste: informa se `downloadActive` está marcado como ativo. */
    internal fun isDownloadActiveForTest(): Boolean = downloadActive.get()

    /** Costura de teste: informa qual atualização está marcada como instalação ativa sob [scopeLock]. */
    internal fun activeInstallUpdateForTest(): VerifiedUpdate? = synchronized(scopeLock) {
        activeInstallUpdate
    }

    /** Costura de teste: cancela [activeJob] mantendo ponteiros, reproduzindo cancelamento antes do `finally`. */
    internal fun cancelActiveJobForTest() {
        synchronized(scopeLock) {
            activeJob?.cancel()
        }
    }

    /**
     * Costura de teste: aguarda até que todas as corrotinas em voo no [workScope] atual (inclusive
     * o que roda fora de [scopeLock], como [clearWithdrawnNotice]) e os ponteiros [activeJob],
     * [startupJob] e [downloadActive] fiquem ociosos. Chamar fora de [scopeLock]; nunca segura
     * [scopeLock] durante a espera.
     */
    internal fun awaitIdleForTest(timeoutMs: Long = 5_000L) {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        check(!Thread.holdsLock(scopeLock)) { "awaitIdleForTest must not be called while holding scopeLock" }
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val startedNanos = System.nanoTime()
        while (true) {
            val snapshot = synchronized(scopeLock) {
                val children = workScope.coroutineContext[Job]?.children?.toList().orEmpty()
                val tracked = listOfNotNull(activeJob, startupJob)
                IdleSnapshot(
                    pendingJobs = (children + tracked).distinct().filter { !it.isCompleted },
                    hasActiveJob = activeJob != null,
                    hasStartupJob = startupJob != null,
                    isDownloadActive = downloadActive.get(),
                    state = _state.value,
                )
            }
            if (snapshot.pendingJobs.isEmpty() && !snapshot.isBusy()) return
            val remainingNanos = timeoutNanos - (System.nanoTime() - startedNanos)
            if (remainingNanos <= 0L) {
                throw AssertionError(snapshot.timeoutMessage(timeoutMs))
            }
            if (snapshot.pendingJobs.isNotEmpty()) {
                val latch = CountDownLatch(snapshot.pendingJobs.size)
                val handles = ArrayList<DisposableHandle>(snapshot.pendingJobs.size)
                try {
                    for (job in snapshot.pendingJobs) {
                        handles.add(job.invokeOnCompletion { latch.countDown() })
                    }
                    val completed = latch.await(remainingNanos, TimeUnit.NANOSECONDS)
                    if (!completed) {
                        throw AssertionError(snapshot.timeoutMessage(timeoutMs))
                    }
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AssertionError("Espera por UpdateRuntime interrompida", interrupted)
                } finally {
                    handles.forEach { it.dispose() }
                }
            } else {
                // Caso raro: nenhum job pendente, mas ponteiro/flag ainda indica trabalho em voo.
                if (Thread.currentThread().isInterrupted) {
                    throw AssertionError("Espera por UpdateRuntime interrompida")
                }
                LockSupport.parkNanos(remainingNanos.coerceAtMost(1_000_000L))
            }
        }
    }

    private data class IdleSnapshot(
        val pendingJobs: List<Job>,
        val hasActiveJob: Boolean,
        val hasStartupJob: Boolean,
        val isDownloadActive: Boolean,
        val state: UpdateCheckState,
    ) {
        fun isBusy(): Boolean = hasActiveJob || hasStartupJob || isDownloadActive

        fun timeoutMessage(timeoutMs: Long): String =
            "UpdateRuntime ainda tinha trabalho em voo após $timeoutMs ms " +
                "(jobs=${pendingJobs.size}, active=$hasActiveJob, startup=$hasStartupJob, " +
                "download=$isDownloadActive, state=$state)"
    }

    internal fun resetForTest() {
        synchronized(scopeLock) {
            activeJob?.cancel()
            activeJob = null
            downloadActive.set(false)
            startupJob?.cancel()
            startupJob = null
            awaitingPermissionSettingsReturn = false
            offerStamps.clear()
            workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        val handoffsToRelease: List<CompletableDeferred<Unit>>
        synchronized(confirmLock) {
            isPanelResumed = false
            panelLifecycleEpoch = 0L
            pendingConfirmIntent = null
            pendingConfirmForResume = false
            pendingConfirmFromReceiverPause = false
            pendingReceiverLaunchEpoch = null
            confirmationLaunchInFlight = false
            lastConfirmationLaunchSessionId = -1
            lastConfirmationLaunchAtMs = -1L
            handoffsToRelease = pendingConfirmHandoffs.toList()
            pendingConfirmHandoffs.clear()
        }
        handoffsToRelease.forEach { it.complete(Unit) }
        startupCleanupDone.set(false)
        permissionSettingsLaunchInFlight.set(false)
        lastAppContext = null
        activeSessionId = -1
        syntheticTestSessionId = -1
        activeInstallUpdate = null
        confirmResumeReopenDelayMs = CONFIRM_REOPEN_SETTLE_DELAY_MS
        selfUpdateEnabled = { BuildConfig.SELF_UPDATE_ENABLED }
        configProvider = ::configuredOrNull
        manifestFetcher = null
        manifestReader = null
        apkDownloader = ::defaultDownloadApk
        apkValidator = ::defaultValidateApk
        canInstallChecker = UpdateInstaller::canRequestPackageInstalls
        permissionSettingsOpener = UpdateInstaller::openUnknownSourcesSettings
        sessionAbandoner = UpdateInstaller::abandonSession
        sessionInfoChecker = defaultSessionInfoChecker
        apkInstaller = defaultApkInstaller
        clockMillis = System::currentTimeMillis
        elapsedClock = SystemClock::elapsedRealtime
        installedVersionCodeProvider = { BuildConfig.VERSION_CODE }
        _availableBannerUpdate.value = null
        _state.value = initialStateFromBuildConfig()
        UpdateBackgroundCheck.resetForTest()
        UpdateInstaller.resetForTest()
        UpdateInstaller.setEventListener(::handleInstallEvent)
    }

    internal fun setAwaitingInstallForTest(update: VerifiedUpdate, sessionId: Int) {
        syntheticTestSessionId = if (sessionId >= 0) sessionId else -1
        activeInstallUpdate = update
        activeSessionId = sessionId
        _state.value = UpdateCheckState.AwaitingConfirmation(update)
    }

    internal fun setAvailableUpdateForTest(update: VerifiedUpdate?) {
        _availableBannerUpdate.value = update
        if (update != null) {
            _state.value = UpdateCheckState.Available(update)
        }
    }

    internal fun setInstallFailedForTest(reason: UpdateFailureReason, update: VerifiedUpdate) {
        _state.value = UpdateCheckState.InstallFailed(reason, update)
    }
}

/**
 * Roda faxina + checagem automática (1 h, silenciosa e só se configurado) ao entrar na tela inicial
 * e expõe a versão disponível para o aviso discreto "Nova versão disponível".
 */
@Composable
internal fun rememberAvailableUpdate(): State<VerifiedUpdate?> {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        try {
            UpdateRuntime.runStartupTasks(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Checagem automática nunca trava a tela nem exibe erro de rede.
            Log.w("UpdateRuntime", "checagem automática de atualização falhou: ${error.javaClass.simpleName}")
        }
    }
    val rawState = UpdateRuntime.availableBannerUpdate.collectAsState()
    return remember(rawState) {
        derivedStateOf {
            rawState.value?.takeUnless { isUpdateExpired(it, UpdateRuntime.clockMillis()) }
        }
    }
}
