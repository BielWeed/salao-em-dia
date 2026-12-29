package com.barberflow.app.update

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Looper
import android.system.ErrnoException
import android.system.OsConstants
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RoboLigadoService
import com.barberflow.app.messaging.RobotAlertKind
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.RobotWatchdogReceiver
import com.barberflow.app.messaging.StoppedWithoutWarning
import com.barberflow.app.messaging.robotLicenseProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Testes de regressao e controle para os cinco defeitos de atualizacao e abertura:
 * 1) aviso de versao seguinte perdido apos troca de versao + Succeeded preservando oferta mais nova;
 * 2) MainActivity singleTop + FLAG_ACTIVITY_CLEAR_TOP nas tres notificacoes sem destino;
 * 3) ENOSPC na instalacao -> STORAGE_FULL preservando APK conferido e sem baixar de novo;
 * 4) confirmacao guardada vencida nao abre no onResume nem na acao secundaria;
 * 5) retomada unica apos permitir "instalar apps desconhecidos" mesmo se o Android 11+ encerrou o processo.
 */
class UpdateAndLaunchDefectsTest : CacaK4UpdateBase() {
    private val notifications: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val originalBootCount = StoppedWithoutWarning.bootCountProvider
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalServiceBackground = RoboLigadoService.background
    private val originalBlindWindowBackground = BlindWindowNotice.background

    private var clock = 1_800_000_000_000L
    private var installedVersion = 51

    @Before
    fun setUpDefects() {
        clock = nowMs
        installedVersion = 51
        abandoned.clear()
        notifications.cancelAll()
        shadowOf(notifications).setNotificationsEnabled(true)
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        BlindWindowNotice(app).clear()
        KeepAlive.resetPendingForTest()

        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
        UpdateRuntime.ensureStartupCleanup(app)

        RobotWatchdog.background = { it.run() }
        RoboLigadoService.background = { it.run() }
        BlindWindowNotice.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        AppStartup.listenerRebinder = { }
        MessagingSettings(app).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
    }

    @After
    fun tearDownDefects() {
        UpdateBackgroundCheck.cancelAlarm(app)
        RobotWatchdog.cancel(app)
        BlindWindowNotice(app).clear()
        notifications.cancelAll()
        StoppedWithoutWarning.bootCountProvider = originalBootCount
        RobotWatchdog.background = originalWatchdogBackground
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        robotLicenseProvider = originalLicense
        AppStartup.listenerRebinder = originalRebinder
        RoboLigadoService.background = originalServiceBackground
        BlindWindowNotice.background = originalBlindWindowBackground
        MessagingSettings(app).setListenerConnected(false)
    }

    private fun trayUpdateNotice(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    private fun awaitState(predicate: (UpdateCheckState) -> Boolean): UpdateCheckState {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!predicate(UpdateRuntime.state.value) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        return UpdateRuntime.state.value
    }

    private fun assertHasTaskSingleClearTop(label: String, intent: Intent) {
        assertEquals("$label deve abrir MainActivity", MainActivity::class.java.name, intent.component?.className)
        assertTrue("$label precisa de FLAG_ACTIVITY_NEW_TASK", intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue("$label precisa de FLAG_ACTIVITY_SINGLE_TOP", intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue("$label precisa de FLAG_ACTIVITY_CLEAR_TOP", intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
    }

    // ---------- Defeito 1: aviso da versao seguinte nao some para sempre + Succeeded preserva oferta mais nova ----------

    @Test(timeout = 30_000)
    fun `defect 1 - package replaced to older version forgets higher notified version so next watchdog notifies again`() {
        val v53 = update(53)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v53, 2_000L) }

        assertTrue("na 51, vigia avisa da 53", UpdateBackgroundCheck.runIfDue(app))
        assertEquals(53, store.readLastNotifiedVersionCode())
        assertNotNull(trayUpdateNotice())

        // Android conclui a instalacao da 52 e apaga todas as notificacoes do pacote.
        installedVersion = 52
        notifications.cancelAll()
        UpdateCheckReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertEquals("instalada 52 < avisada 53: esquece a marca", 0, store.readLastNotifiedVersionCode())
        assertEquals("marca d'agua K5 preservada", 2_000L, store.readMaxManifestIssuedAt())

        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        assertTrue("proximo vigia volta a avisar da 53", UpdateBackgroundCheck.runIfDue(app))
        assertNotNull(trayUpdateNotice())
        assertEquals(53, store.readLastNotifiedVersionCode())

        // Mesmo caminho via RobotWatchdogReceiver.
        notifications.cancelAll()
        RobotWatchdogReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(0, store.readLastNotifiedVersionCode())

        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        assertTrue("vigia apos RobotWatchdogReceiver volta a avisar da 53", UpdateBackgroundCheck.runIfDue(app))
        assertNotNull(trayUpdateNotice())
    }

    @Test(timeout = 30_000)
    fun `defect 1 - version change detected in StoppedWithoutWarning forgets higher notified version`() {
        StoppedWithoutWarning.bootCountProvider = { 7 }
        StoppedWithoutWarning.onAppCreate(app, 51, clock)

        val v53 = update(53)
        assertTrue(UpdateNotification(app).notifyIfNew(v53, installedVersionCode = 51, manifestIssuedAt = 2_000L))
        assertEquals(53, store.readLastNotifiedVersionCode())
        notifications.cancelAll()

        // Processo novo sobe na 52 (mesmo sem MY_PACKAGE_REPLACED entregue).
        StoppedWithoutWarning.onAppCreate(app, 52, clock + 5_000L)

        assertEquals("troca 51 -> 52 esquece marca da 53", 0, store.readLastNotifiedVersionCode())
        assertEquals("marca d'agua K5 preservada", 2_000L, store.readMaxManifestIssuedAt())
        assertTrue(
            "aviso da 53 pode ser entregue de novo na 52",
            UpdateNotification(app).notifyIfNew(v53, installedVersionCode = 52, manifestIssuedAt = 2_000L),
        )
        assertNotNull(trayUpdateNotice())
    }

    @Test(timeout = 30_000)
    fun `defect 1 control - notice never repeats on app reopen, dismiss or reboot without version change`() {
        var boot = 7
        StoppedWithoutWarning.bootCountProvider = { boot }
        StoppedWithoutWarning.onAppCreate(app, 51, clock)

        val v53 = update(53)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v53, 2_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(53, store.readLastNotifiedVersionCode())

        // Dono dispensa o aviso da bandeja sem trocar de versao.
        notifications.cancel(UpdateNotification.NOTIFICATION_ID)
        assertNull(trayUpdateNotice())

        // Reabertura na mesma versao nao esquece a marca nem repete.
        StoppedWithoutWarning.onAppCreate(app, 51, clock + 10_000L)
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(53, store.readLastNotifiedVersionCode())
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        assertFalse("mesma versao dispensada nao repete", UpdateBackgroundCheck.runIfDue(app))
        assertNull(trayUpdateNotice())

        // Reinicio do celular sem trocar de versao tambem nao repete o aviso ja dispensado.
        boot += 1
        StoppedWithoutWarning.onAppCreate(app, 51, clock + 10_000L)
        UpdateCheckReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdogReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(53, store.readLastNotifiedVersionCode())
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        assertFalse("reboot sem troca de versao nao repete aviso", UpdateBackgroundCheck.runIfDue(app))
        assertNull(trayUpdateNotice())
    }

    @Test(timeout = 30_000)
    fun `defect 1 - Succeeded preserves newer cached offer and notice, and control clears same or older`() {
        val v52 = update(52)
        val v53 = update(53)
        UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 52)

        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v53, 3_000L) }
        assertTrue("vigia grava e avisa a 53 enquanto a 52 instala", UpdateBackgroundCheck.runIfDue(app))
        assertEquals(v53, store.readCachedUpdate())
        assertNotNull(trayUpdateNotice())

        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(52))

        assertEquals(UpdateCheckState.Installed(v52), UpdateRuntime.state.value)
        assertEquals("Succeeded da 52 nao apaga cache da 53", v53, store.readCachedUpdate())
        assertNotNull("Succeeded da 52 nao apaga aviso da 53", trayUpdateNotice())
        assertFalse("Succeeded da 52 nao marca aviso da 53 como limpo", store.isNotificationCleared())
        assertEquals(53, store.readLastNotifiedVersionCode())

        // Controle: Succeeded da 52 limpa cache e aviso quando sao da propria 52 ou da 51 anterior.
        for (olderCode in listOf(52, 51)) {
            notifications.cancelAll()
            prefs.edit().clear().commit()
            installedVersion = 50
            val older = update(olderCode)
            store.writeCachedUpdate(older, 4_000L)
            assertTrue(UpdateNotification(app).notifyIfNew(older, installedVersionCode = 50, manifestIssuedAt = 4_000L))
            assertNotNull(trayUpdateNotice())

            UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 520 + olderCode)
            UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(520 + olderCode))

            assertNull("cache da $olderCode sai com Succeeded da 52", store.readCachedUpdate())
            assertNull("aviso da $olderCode sai da bandeja com Succeeded da 52", trayUpdateNotice())
            assertTrue("aviso da $olderCode marcado como limpo", store.isNotificationCleared())
        }
    }

    // ---------- Defeito 2: singleTop no manifesto e CLEAR_TOP nas tres notificacoes ----------

    @Test(timeout = 30_000)
    fun `defect 2 - MainActivity declares launchMode singleTop and not singleTask`() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertEquals(
            "MainActivity deve usar singleTop para nao empilhar duas copias sem derrubar o seletor de backup",
            ActivityInfo.LAUNCH_SINGLE_TOP,
            info.launchMode,
        )
    }

    @Test(timeout = 30_000)
    fun `defect 2 - RoboLigadoService, RobotAlerts fallback and BlindWindowNotice fallback carry CLEAR_TOP`() {
        // 1) RoboLigadoService
        val service = Robolectric.buildService(RoboLigadoService::class.java).create().get()
        service.onStartCommand(Intent(), 0, 1)
        val fgIntent = shadowOf(requireNotNull(requireNotNull(shadowOf(service).lastForegroundNotification).contentIntent)).savedIntent
        assertHasTaskSingleClearTop("RoboLigadoService", fgIntent)

        // 2) RobotAlerts (FALHAS e PAUSA_HORA)
        val alerts = RobotAlerts(app, now = { clock })
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        val falhasIntent = shadowOf(requireNotNull(requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)).contentIntent)).savedIntent
        assertHasTaskSingleClearTop("RobotAlerts FALHAS", falhasIntent)
        alerts.clear()

        assertTrue(alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * 60_000L))
        val pausaIntent = shadowOf(requireNotNull(requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)).contentIntent)).savedIntent
        assertHasTaskSingleClearTop("RobotAlerts PAUSA_HORA", pausaIntent)
        alerts.clear()

        // 3) BlindWindowNotice (fallback para MainActivity quando WhatsApp Business nao esta instalado)
        val blind = BlindWindowNotice(app)
        assertHasTaskSingleClearTop("BlindWindowNotice.openIntent", blind.openIntent())
        assertTrue(blind.record(clock, "wa:" + "c".repeat(64), "Carlos"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        val blindIntent = shadowOf(requireNotNull(requireNotNull(shadowOf(notifications).getNotification(BlindWindowNotice.NOTIFICATION_ID)).contentIntent)).savedIntent
        assertHasTaskSingleClearTop("BlindWindowNotice notification", blindIntent)
    }

    // ---------- Defeito 3: ENOSPC na instalacao -> STORAGE_FULL preserva APK e nao baixa de novo ----------

    @Test(timeout = 30_000)
    fun `defect 3 - ENOSPC during install session becomes STORAGE_FULL, preserves verified apk and retries without downloading`() {
        val (v52, cachedApk) = cachedOffer(52, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v52)

        val downloadCalls = AtomicInteger(0)
        val fetchCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            error("Tentar de novo apos STORAGE_FULL nao pode consultar o manifesto")
        }
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            downloadCalls.incrementAndGet()
            error("Tentar de novo apos STORAGE_FULL nao pode baixar o APK novamente")
        }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            val attempt = installCalls.incrementAndGet()
            if (attempt == 1) {
                throw IOException("write failed", IOException("nested", ErrnoException("write", OsConstants.ENOSPC)))
            }
            onCreated(71)
            71
        }

        UpdateRuntime.startUpdate(app, v52)
        val failed = awaitState { it is UpdateCheckState.InstallFailed }
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.STORAGE_FULL, v52), failed)
        assertTrue("APK conferido deve ser preservado em STORAGE_FULL", cachedApk.exists())
        assertEquals("cache da oferta preservado em STORAGE_FULL", v52, store.readCachedUpdate())
        assertEquals(0, downloadCalls.get())

        // "Tentar de novo" reutiliza o APK em disco sem baixar nem refazer manifesto.
        UpdateRuntime.onSecondaryAction(app)
        val awaiting = awaitState { it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.AwaitingConfirmation(v52), awaiting)
        assertEquals(0, downloadCalls.get())
        assertEquals(0, fetchCalls.get())
        assertEquals(2, installCalls.get())
    }

    @Test(timeout = 30_000)
    fun `defect 3 control - non-space install exception remains INSTALL_FAILED and deletes cached apk`() {
        val (v52, cachedApk) = cachedOffer(52, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v52)
        UpdateRuntime.apkInstaller = { _, _, _, _, _ ->
            throw IOException("pipe quebrado", ErrnoException("write", OsConstants.EPIPE))
        }

        UpdateRuntime.startUpdate(app, v52)
        val failed = awaitState { it is UpdateCheckState.InstallFailed }

        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v52), failed)
        assertFalse("erro que nao e de espaco continua apagando o APK em cache", cachedApk.exists())
        assertNull("erro que nao e de espaco continua limpando o cache", store.readCachedUpdate())

        // Recusa do Android ja ao criar a sessao: vem so no texto, sem ErrnoException.
        assertEquals(
            UpdateFailureReason.STORAGE_FULL,
            classifyInstallException(IOException("Requested internal only, but not enough space")),
        )
    }

    // ---------- Defeito 4: confirmacao guardada vencida abandona sessao e mostra EXPIRED ----------

    @Test(timeout = 30_000)
    fun `defect 4 - expired stored confirmation on resume abandons session and enters EXPIRED without launching`() {
        val v52 = update(52).copy(expiresAt = clock + 60_000L)
        store.writeCachedUpdate(v52, 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v52)
        UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 81)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = 81,
                confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL"),
                launchedFromReceiver = false,
            ),
        )

        clock = v52.expiresAt
        UpdateRuntime.onResumeInUpdatePanel(app)

        assertNull("oferta vencida nao pode abrir a tela de confirmacao no resume", shadowOf(app).nextStartedActivity)
        assertEquals(listOf(81), abandoned)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
    }

    @Test(timeout = 30_000)
    fun `defect 4 - expired stored confirmation on secondary action abandons session and enters EXPIRED without launching`() {
        val v52 = update(52).copy(expiresAt = clock + 60_000L)
        store.writeCachedUpdate(v52, 2_000L)
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 82)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = 82,
                confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL"),
                launchedFromReceiver = true,
            ),
        )

        clock = v52.expiresAt
        UpdateRuntime.onSecondaryAction(app)

        assertNull("oferta vencida nao pode abrir a confirmacao no botao", shadowOf(app).nextStartedActivity)
        assertEquals(listOf(82), abandoned)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(store.readCachedUpdate())
    }

    @Test(timeout = 30_000)
    fun `defect 4 control - unexpired stored confirmation still opens on resume and on secondary action`() {
        val v52 = update(52).copy(expiresAt = clock + 60_000L)
        UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 83)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = 83,
                confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL"),
                launchedFromReceiver = false,
            ),
        )

        clock = v52.expiresAt - 1_000L
        UpdateRuntime.onResumeInUpdatePanel(app)
        val resumed = shadowOf(app).nextStartedActivity
        assertNotNull("confirmacao dentro da validade abre no resume", resumed)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", resumed.action)
        assertTrue(abandoned.isEmpty())

        // Tambem abre pela acao secundaria dentro da validade.
        UpdateRuntime.setAwaitingInstallForTest(v52, sessionId = 84)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = 84,
                confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL"),
                launchedFromReceiver = true,
            ),
        )
        UpdateRuntime.onSecondaryAction(app)
        val byButton = shadowOf(app).nextStartedActivity
        assertNotNull("confirmacao dentro da validade abre no botao", byButton)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", byButton.action)
        assertTrue(abandoned.isEmpty())
    }

    // ---------- Defeito 5: retomada apos permitir fonte com morte do processo + controles ----------

    private fun simulateProcessDeath(
        newClockMs: Long,
        canInstall: Boolean,
        installCalls: AtomicInteger,
        downloadCalls: AtomicInteger,
        downloadPayload: ByteArray? = null,
        sessionId: Int = 91,
    ) {
        clock = newClockMs
        UpdateRuntime.resetForTest()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
        UpdateRuntime.canInstallChecker = { canInstall }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            downloadCalls.incrementAndGet()
            val bytes = downloadPayload ?: error("download nao esperado")
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(bytes) }
        }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(sessionId)
            sessionId
        }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
    }

    @Test(timeout = 30_000)
    fun `defect 5 - after granting unknown sources and process death, returning to UpdatePanel resumes once automatically`() {
        val (v52, cachedApk) = cachedOffer(52, issuedAt = 2_000L)
        val apkBytes = cachedApk.readBytes()
        cachedApk.delete()
        UpdateRuntime.setAvailableUpdateForTest(v52)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = { true }

        UpdateRuntime.startUpdate(app, v52)
        assertEquals(UpdateCheckState.NeedsPermission(v52), UpdateRuntime.state.value)
        UpdateRuntime.openPermissionSettings(app)
        assertEquals(PendingPermissionReturn(52, clock), store.readPendingPermissionReturn())

        // Android 11+ mata o processo quando a permissao muda; preferencias seguem no disco.
        val downloadCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)
        simulateProcessDeath(
            newClockMs = clock + 2 * 60_000L,
            canInstall = true,
            installCalls = installCalls,
            downloadCalls = downloadCalls,
            downloadPayload = apkBytes,
            sessionId = 91,
        )

        UpdateRuntime.onResumeInUpdatePanel(app)
        val awaiting = awaitState { it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.AwaitingConfirmation(v52), awaiting)
        assertEquals(1, downloadCalls.get())
        assertEquals(1, installCalls.get())
        assertNull("marca apagada ao usar", store.readPendingPermissionReturn())

        // Retomada so UMA vez: cancelar ou voltar de novo para a tela nao inicia outra instalacao.
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(91, UpdateFailureReason.INSTALL_CANCELLED))
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, v52), UpdateRuntime.state.value)
        UpdateRuntime.onResumeInUpdatePanel(app)
        simulateProcessDeath(
            newClockMs = clock + 60_000L,
            canInstall = true,
            installCalls = installCalls,
            downloadCalls = downloadCalls,
            downloadPayload = apkBytes,
            sessionId = 92,
        )
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals("nao retoma uma segunda vez", 1, installCalls.get())
        assertEquals(1, downloadCalls.get())
    }

    @Test(timeout = 30_000)
    fun `defect 5 control - denied permission, changed offer, stale mark, expired offer or never tapping never auto-start`() {
        val downloadCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)

        // 1) Dono nunca tocou em atualizar: abrir UpdatePanel com permissao ja liberada nunca baixa sozinho.
        val (v52, _) = cachedOffer(52, issuedAt = 2_000L)
        simulateProcessDeath(clock, canInstall = true, installCalls = installCalls, downloadCalls = downloadCalls)
        UpdateRuntime.ensureStartupCleanup(app)
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v52), UpdateRuntime.state.value)
        assertEquals(0, installCalls.get())
        assertEquals(0, downloadCalls.get())

        // Helper para deixar a marca gravada apos toque real em "Atualizar agora" -> "Permitir atualizacoes".
        fun requestPermissionFor(offer: VerifiedUpdate) {
            UpdateRuntime.canInstallChecker = { false }
            UpdateRuntime.permissionSettingsOpener = { true }
            UpdateRuntime.setAvailableUpdateForTest(offer)
            UpdateRuntime.startUpdate(app, offer)
            UpdateRuntime.openPermissionSettings(app)
            assertNotNull(store.readPendingPermissionReturn())
        }

        // 2) Permissao negada na volta apos morte do processo: orienta que ainda nao foi liberada, apaga a marca
        //    e preserva o aviso na rotacao sem auto-baixar (nem mesmo se o processo morrer de novo e depois liberar).
        requestPermissionFor(v52)
        simulateProcessDeath(clock + 2 * 60_000L, canInstall = false, installCalls = installCalls, downloadCalls = downloadCalls)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(v52, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )
        assertNull("permissao negada consome/apaga a marca", store.readPendingPermissionReturn())
        assertEquals(0, downloadCalls.get())
        assertEquals(0, installCalls.get())
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(
            UpdateCheckState.NeedsPermission(v52, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )
        assertEquals(0, downloadCalls.get())
        assertEquals(0, installCalls.get())
        simulateProcessDeath(clock + 60_000L, canInstall = true, installCalls = installCalls, downloadCalls = downloadCalls)
        UpdateRuntime.ensureStartupCleanup(app)
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v52), UpdateRuntime.state.value)
        assertEquals(0, downloadCalls.get())
        assertEquals(0, installCalls.get())

        // 3) Oferta trocada para v53 antes da volta: nao comeca nada e apaga a marca.
        requestPermissionFor(v52)
        val v53 = update(53)
        store.writeCachedUpdate(v53, 3_000L)
        simulateProcessDeath(clock + 2 * 60_000L, canInstall = true, installCalls = installCalls, downloadCalls = downloadCalls)
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v53), UpdateRuntime.state.value)
        assertNull("oferta trocada apaga a marca", store.readPendingPermissionReturn())
        assertEquals(0, installCalls.get())

        // 4) Marca velha (10 minutos ou mais): nao comeca nada e apaga a marca.
        store.writeCachedUpdate(v52, 4_000L)
        requestPermissionFor(v52)
        simulateProcessDeath(
            clock + UpdateRuntime.PERMISSION_RETURN_TIMEOUT_MS,
            canInstall = true,
            installCalls = installCalls,
            downloadCalls = downloadCalls,
        )
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v52), UpdateRuntime.state.value)
        assertNull("marca velha e apagada", store.readPendingPermissionReturn())
        assertEquals(0, installCalls.get())

        // 5) Oferta vencida mesmo dentro dos 10 minutos: nao comeca nada e apaga a marca.
        val expiring = update(52).copy(expiresAt = clock + 60_000L)
        store.writeCachedUpdate(expiring, 5_000L)
        requestPermissionFor(expiring)
        simulateProcessDeath(clock + 2 * 60_000L, canInstall = true, installCalls = installCalls, downloadCalls = downloadCalls)
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertNull("oferta vencida apaga a marca", store.readPendingPermissionReturn())
        assertNull("cache vencido tambem e apagado", store.readCachedUpdate())
        assertEquals(0, installCalls.get())

        // 6) Oferta trocada pelo vigia ou nova consulta manual ja apaga a marca na hora.
        val fresh52 = update(52).copy(expiresAt = clock + 86_400_000L)
        val fresh53 = update(53).copy(expiresAt = clock + 86_400_000L)
        store.writeCachedUpdate(fresh52, 6_000L)
        requestPermissionFor(fresh52)
        UpdateRuntime.publishBackgroundUpdate(app, fresh53, manifestIssuedAt = 7_000L)
        assertNull("vigia trazendo outra versao apaga a marca da anterior", store.readPendingPermissionReturn())

        requestPermissionFor(fresh53)
        UpdateRuntime.manifestReader = { ManifestReading(fresh53, 8_000L) }
        UpdateRuntime.checkForUpdates(app)
        awaitManualCheck()
        assertNull("nova consulta manual apaga a marca pendente", store.readPendingPermissionReturn())
    }

    @Test(timeout = 30_000)
    fun `defect 5 - monotonic window survives step-back, boot invalidates, legacy uses wall`() {
        val (v52, cachedApk) = cachedOffer(52, issuedAt = 2_000L)
        val apkBytes = cachedApk.readBytes()
        cachedApk.delete()
        val rawPrefs = app.getSharedPreferences(
            SharedPrefsUpdateCheckStore.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        val keyElapsed = SharedPrefsUpdateCheckStore.KEY_PENDING_PERMISSION_ELAPSED_MS
        val keyBoot = SharedPrefsUpdateCheckStore.KEY_PENDING_PERMISSION_BOOT_COUNT
        var elapsed = 500_000L
        StoppedWithoutWarning.bootCountProvider = { 5 }
        UpdateRuntime.elapsedClock = { elapsed }

        // 1) Mesmo boot (5) e recuo de parede (-1 h): janela monotonica segue valida.
        UpdateRuntime.setAvailableUpdateForTest(v52)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = { true }
        UpdateRuntime.startUpdate(app, v52)
        assertEquals(UpdateCheckState.NeedsPermission(v52), UpdateRuntime.state.value)
        UpdateRuntime.openPermissionSettings(app)
        assertEquals(PendingPermissionReturn(52, clock), store.readPendingPermissionReturn())
        val savedWindow = requireNotNull(store.readPendingPermissionReturnWindow())
        assertEquals(500_000L, savedWindow.requestedAtElapsedMs)
        assertEquals(5, savedWindow.bootCount)

        val dl1 = AtomicInteger(0)
        val in1 = AtomicInteger(0)
        elapsed += 2 * 60_000L
        simulateProcessDeath(
            newClockMs = clock - 60 * 60_000L,
            canInstall = true,
            installCalls = in1,
            downloadCalls = dl1,
            downloadPayload = apkBytes,
            sessionId = 93,
        )
        UpdateRuntime.elapsedClock = { elapsed }
        StoppedWithoutWarning.bootCountProvider = { 5 }

        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.AwaitingConfirmation(v52),
            awaitState { it is UpdateCheckState.AwaitingConfirmation },
        )
        assertEquals(1, dl1.get())
        assertEquals(1, in1.get())
        assertNull(store.readPendingPermissionReturn())
        assertFalse(rawPrefs.contains(keyElapsed))
        assertFalse(rawPrefs.contains(keyBoot))

        // 2) Mudanca de boot (5 -> 6) invalida a janela mesmo dentro de 10 min.
        val baseClock = nowMs
        elapsed = 500_000L
        val dl2 = AtomicInteger(0)
        val in2 = AtomicInteger(0)
        simulateProcessDeath(
            newClockMs = baseClock,
            canInstall = false,
            installCalls = in2,
            downloadCalls = dl2,
        )
        UpdateRuntime.permissionSettingsOpener = { true }
        UpdateRuntime.elapsedClock = { elapsed }
        StoppedWithoutWarning.bootCountProvider = { 5 }
        store.writeCachedUpdate(v52, 3_000L)
        UpdateRuntime.setAvailableUpdateForTest(v52)
        UpdateRuntime.startUpdate(app, v52)
        UpdateRuntime.openPermissionSettings(app)
        assertEquals(5, store.readPendingPermissionReturnWindow()?.bootCount)

        elapsed += 60_000L
        simulateProcessDeath(
            newClockMs = baseClock + 60_000L,
            canInstall = true,
            installCalls = in2,
            downloadCalls = dl2,
            downloadPayload = apkBytes,
            sessionId = 94,
        )
        UpdateRuntime.elapsedClock = { elapsed }
        StoppedWithoutWarning.bootCountProvider = { 6 }
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v52), UpdateRuntime.state.value)
        assertNull(store.readPendingPermissionReturn())
        assertFalse(rawPrefs.contains(keyElapsed))
        assertFalse(rawPrefs.contains(keyBoot))
        assertEquals(0, in2.get())
        assertEquals(0, dl2.get())

        // 3) Registro legado sem chaves extras faz fallback de parede e limpa extras antigos.
        store.writeCachedUpdate(v52, 4_000L)
        cachedApk.delete()
        store.writePendingPermissionReturn(
            versionCode = 52,
            requestedAtMs = baseClock,
            requestedAtElapsedMs = 1L,
            bootCount = 5,
        )
        store.writePendingPermissionReturn(52, baseClock)
        assertFalse(rawPrefs.contains(keyElapsed))
        assertFalse(rawPrefs.contains(keyBoot))
        val legacyWindow = requireNotNull(store.readPendingPermissionReturnWindow())
        assertNull(legacyWindow.requestedAtElapsedMs)
        assertNull(legacyWindow.bootCount)

        val dl3 = AtomicInteger(0)
        val in3 = AtomicInteger(0)
        simulateProcessDeath(
            newClockMs = baseClock + 2 * 60_000L,
            canInstall = true,
            installCalls = in3,
            downloadCalls = dl3,
            downloadPayload = apkBytes,
            sessionId = 95,
        )
        UpdateRuntime.elapsedClock = { 999_999_999L }
        StoppedWithoutWarning.bootCountProvider = { 6 }
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.AwaitingConfirmation(v52),
            awaitState { it is UpdateCheckState.AwaitingConfirmation },
        )
        assertEquals(1, dl3.get())
        assertEquals(1, in3.get())
        assertNull(store.readPendingPermissionReturn())

        // Controle do legado: recuo de parede invalida sem janela monotonica gravada.
        store.writeCachedUpdate(v52, 5_000L)
        store.writePendingPermissionReturn(52, baseClock)
        val dl4 = AtomicInteger(0)
        val in4 = AtomicInteger(0)
        simulateProcessDeath(
            newClockMs = baseClock - 60_000L,
            canInstall = true,
            installCalls = in4,
            downloadCalls = dl4,
        )
        UpdateRuntime.elapsedClock = { 100L }
        StoppedWithoutWarning.bootCountProvider = { 6 }
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v52), UpdateRuntime.state.value)
        assertNull(store.readPendingPermissionReturn())
        assertEquals(0, in4.get())
    }
}
