package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.HEALTH_FEEDBACK_ERROR_TAG
import com.barberflow.app.HealthPanel
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.notificationSettingsOpener
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.update.UPDATE_ALERTS_ACTION_LABEL
import com.barberflow.app.update.UPDATE_BANNER_TITLE
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val BATTERY_SETTINGS_ERROR_05107 =
    "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."

/**
 * Regressões de guardas de estado ocupado (`busy` / `executionState.busy` / `loading`) do lote
 * `05107-barbearia-hoje-health-busy`:
 * - Folhas `BarbeariaServiceEditorSheet` e `BarbeariaNewProfessionalSheet` na janela de 1 quadro.
 * - Os 4 banners clicáveis da `HojeScreen` (`RobotStatusBanner`, `TrialBanner`,
 *   `UpdateAvailableBanner`, `ConversationsAttentionCard`).
 * - Botão `"Conferir configurações de bateria"` no `HealthPanel` sob `hostBusy` e `loading`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class UiBusyGuards05107Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long =
        LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val notifications: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)
    private val originalNotificationSettingsOpener = notificationSettingsOpener
    private val originalSettingsActivityLauncher = settingsActivityLauncher

    private val queueLock = Any()
    private var pauseQueries = false
    private val pendingQueries = ConcurrentLinkedQueue<Runnable>()
    private var extraExecutor: ExecutorService? = null
    private var extraDb: AppDatabase? = null
    private var panelMounted by mutableStateOf(true)

    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        synchronized(queueLock) {
            pauseQueries = false
            pendingQueries.clear()
        }
        panelMounted = true
        hojeNowEpochMs = { fakeNow }
        barbeariaNowEpochMs = { fakeNow }
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun limpaAmbiente() {
        panelMounted = false
        if (extraDb != null) {
            runCatching { settle() }
        }
        drainPendingQueries(extraExecutor)
        fechaHarness()
        notificationSettingsOpener = originalNotificationSettingsOpener
        settingsActivityLauncher = originalSettingsActivityLauncher
        hojeNowEpochMs = System::currentTimeMillis
        barbeariaNowEpochMs = System::currentTimeMillis
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
        notifications.cancelAll()
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
        db?.let { runCatching { it.close() } }
        db = null
        extraDb?.let { runCatching { it.close() } }
        extraDb = null
        extraExecutor?.let { runCatching { it.shutdownNow() } }
        extraExecutor = null
    }

    private fun drainPendingQueries(executor: ExecutorService?) {
        val drained = synchronized(queueLock) {
            pauseQueries = false
            buildList {
                while (true) {
                    add(pendingQueries.poll() ?: break)
                }
            }
        }
        if (executor != null && !executor.isShutdown) {
            drained.forEach { task -> runCatching { executor.execute(task) } }
        }
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun newTestKeys(): TestKeys {
        val dir = File(context.cacheDir, "ui-busy-05107-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += dir
        return TestKeys(dir)
    }

    private fun readyAppData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos: ${texts()}")

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        val ok = node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        assertTrue("campo '$label' recusou texto '$value'", ok)
        settle()
    }

    private fun activeSheetDialog(): ComponentDialog {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", dialog)
        return dialog!!
    }

    private fun topOf(label: String): Float = clickableWithText(label).boundsInWindow.top

    private fun dismissSheetViaSemantics() {
        roots().last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
    }

    private fun tapOutsideSheet() {
        val scrim = roots().last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
        settle()
    }

    private fun blockChannel(channelId: String, name: String) {
        notifications.deleteNotificationChannel(channelId)
        notifications.createNotificationChannel(
            NotificationChannel(channelId, name, NotificationManager.IMPORTANCE_NONE),
        )
    }

    private fun installWhatsAppBusiness() {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply {
                    packageName = WHATSAPP_BUSINESS_PACKAGE
                    enabled = true
                }
            },
        )
    }

    private fun enableNotificationListener() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
    }

    private fun activateFullLicense() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationController(MemoryActivationStore(), keys.verifier) { deviceId }
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(controller)
    }

    private fun activateActiveTrialLicense() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val now = Instant.parse("2026-12-26T15:00:00Z")
        val expiresAt = Instant.parse("2026-12-27T02:59:59Z")
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { now },
        )
        runBlocking {
            controller.initialize()
            assertEquals(
                ActivationResult.ACTIVATED,
                controller.activate(keys.trialToken(deviceId, now.minusSeconds(3600), expiresAt)),
            )
        }
        ActivationRuntime.setForTest(controller)
    }

    private fun prepareExpiredTrial() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val trialStart = Instant.parse("2031-02-01T12:00:00Z")
        val trialEnd = trialStart.plus(Duration.ofDays(7))
        var clockNow = trialStart
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { clockNow },
        )
        runBlocking {
            controller.initialize()
            assertEquals(
                ActivationResult.ACTIVATED,
                controller.activate(keys.trialToken(deviceId, trialStart, trialEnd)),
            )
        }
        clockNow = trialEnd.plusSeconds(5)
        ActivationRuntime.setForTest(controller)
        MessagingSettings(context).apply {
            operationalEnabled = false
            setListenerConnected(false)
            paused = true
        }
    }

    private fun seedPausedConversations(database: AppDatabase, count: Int) {
        val recentSeenAt = System.currentTimeMillis() - 60_000L
        runBlocking {
            database.withTransaction {
                for (i in 1..count) {
                    val clientId = "c-05107-$i"
                    val conversationId = "wa:" + i.toString().padStart(64, '0')
                    database.dao().saveClient(
                        ClientEntity(clientId, "Cliente $i", "", source = "whatsapp", nameConfirmed = true),
                    )
                    database.dao().saveMessagingBinding(
                        MessagingBindingEntity(
                            conversationId = conversationId,
                            displayLabel = "Cliente $i",
                            clientId = clientId,
                            paused = true,
                            lastSeenAt = recentSeenAt,
                            invalidStreak = 3,
                        ),
                    )
                }
            }
        }
    }

    private fun isHealthPanelLoaded(): Boolean =
        texts().any { it.contains("Banco v") } &&
            allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }

    private fun awaitHealthLoaded() {
        awaitCondition("esperava diagnóstico carregado; textos: ${texts()}") {
            isHealthPanelLoaded()
        }
        settle()
    }

    private fun hasAnyHealthErrorTag(): Boolean =
        allNodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG }

    // ---- 1. BarbeariaScreen: janela de 1 quadro (executionState.busy = true, host.busy = false) ----

    @Test(timeout = 30_000)
    fun `BarbeariaServiceEditorSheet blocks Cancelar and confirmValueChange during 1-frame executionState busy window`() {
        val database = openInMemoryDb()
        val data = readyAppData()
        val executionState = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Corte", "Equipe", "Rafael")
        clicar("Corte")
        mostra("Editar serviço", "Salvar serviço", "Cancelar")

        // Sem alterações não salvas: janela de 1 quadro (executionState.busy=true, host.busy=false).
        val sheetDialog = activeSheetDialog()
        repeat(3) { settle() }
        val topBefore = topOf("Salvar serviço")

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar não pode fechar folha de serviço com executionState.busy=true", sheetDialog.isShowing)
        mostra("Editar serviço", "Salvar serviço")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals("folha de serviço não pode deslizar no Cancelar", topBefore, topOf("Salvar serviço"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode fechar folha de serviço com executionState.busy=true", sheetDialog.isShowing)
        mostra("Editar serviço", "Salvar serviço")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals("folha de serviço não pode deslizar no dismiss", topBefore, topOf("Salvar serviço"), 1f)

        // Com alterações não salvas (recompõe BarbeariaScreenContent com novo ctx): não pode abrir "Sair sem salvar?".
        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        setTextField("Nome do serviço", "Corte degradê")
        val topAfterEdit = topOf("Salvar serviço")

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar não pode fechar folha editada com executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Editar serviço", "Salvar serviço")
        assertEquals(topAfterEdit, topOf("Salvar serviço"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode abrir Sair sem salvar com executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Editar serviço", "Salvar serviço")
        assertEquals(topAfterEdit, topOf("Salvar serviço"), 1f)

        // Controle: quando executionState.busy volta a false, Cancelar e dismiss abrem "Sair sem salvar?" e fecham.
        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        clicar("Cancelar")
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")

        tapOutsideSheet()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Sair sem salvar")
        awaitCondition("Sair sem salvar deve fechar folha de serviço quando executionState.busy=false") {
            texts().none { it == "Editar serviço" }
        }
        naoMostra("Editar serviço", "Salvar serviço")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaNewProfessionalSheet blocks Cancelar and confirmValueChange during 1-frame executionState busy window`() {
        val database = openInMemoryDb()
        val data = readyAppData()
        val executionState = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Equipe", "Rafael")
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Adicionar profissional", "Cancelar")

        // Sem alterações não salvas: janela de 1 quadro (executionState.busy=true, host.busy=false).
        val sheetDialog = activeSheetDialog()
        repeat(3) { settle() }
        val topBefore = topOf("Adicionar profissional")

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar não pode fechar folha de novo profissional com executionState.busy=true", sheetDialog.isShowing)
        mostra("Novo profissional", "Adicionar profissional")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals("folha de novo profissional não pode deslizar no Cancelar", topBefore, topOf("Adicionar profissional"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode fechar folha de novo profissional com executionState.busy=true", sheetDialog.isShowing)
        mostra("Novo profissional", "Adicionar profissional")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals("folha de novo profissional não pode deslizar no dismiss", topBefore, topOf("Adicionar profissional"), 1f)

        // Com alterações não salvas (recompõe BarbeariaScreenContent com novo ctx): não pode abrir "Sair sem salvar?".
        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        setTextField("Nome do profissional", "Lucas Souza")
        val topAfterEdit = topOf("Adicionar profissional")

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar não pode fechar folha editada com executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Novo profissional", "Adicionar profissional")
        assertEquals(topAfterEdit, topOf("Adicionar profissional"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode abrir Sair sem salvar com executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Novo profissional", "Adicionar profissional")
        assertEquals(topAfterEdit, topOf("Adicionar profissional"), 1f)

        // Controle: quando executionState.busy volta a false, Cancelar e dismiss abrem "Sair sem salvar?" e fecham.
        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        clicar("Cancelar")
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")

        tapOutsideSheet()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Sair sem salvar")
        awaitCondition("Sair sem salvar deve fechar folha de novo profissional quando executionState.busy=false") {
            texts().none { it == "Novo profissional" }
        }
        naoMostra("Novo profissional", "Adicionar profissional")
    }

    // ---- 2. HojeScreen: os 4 banners sob host.busy ----

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner alerts, TrialBanner, UpdateAvailableBanner and ConversationsAttentionCard while busy`() {
        activateActiveTrialLicense()
        enableNotificationListener()
        installWhatsAppBusiness()
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = false
        }
        RobotWatchState(context).permissionRequests = 2
        blockChannel(RobotAlerts.CHANNEL_PARADO, RobotAlerts.CHANNEL_PARADO)

        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { null }
        UpdateRuntime.clockMillis = { fakeNow }
        UpdateRuntime.setAvailableUpdateForTest(
            VerifiedUpdate(
                versionCode = BuildConfig.VERSION_CODE + 1,
                versionName = "9.9.9",
                downloadUrl = "https://example.invalid/salao.apk",
                sha256 = "0".repeat(64),
                expiresAt = fakeNow + 86_400_000L,
            ),
        )

        val database = openInMemoryDb()
        seedPausedConversations(database, count = 2)
        val data = readyAppData()

        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()
        var openClientesComVoceCalls = 0
        var alertsOpenerCalls = 0
        notificationSettingsOpener = {
            alertsOpenerCalls += 1
            true
        }

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                    openClientesComVoce = { openClientesComVoceCalls += 1 },
                ),
            )
        }

        val trialDescription = "Teste grátis: termina sábado, 26 de dezembro, Ver"
        awaitCondition("esperava os 4 banners da HojeScreen renderizados; textos=${texts()} descricoes=${descriptions()}") {
            val current = texts()
            UPDATE_ALERTS_ACTION_LABEL in current &&
                trialDescription in descriptions() &&
                UPDATE_BANNER_TITLE in current &&
                "Conversas esperando você" in current
        }

        val alertsBtnBusy = clickableWithText(UPDATE_ALERTS_ACTION_LABEL)
        val trialBusy = nodeWithDescription(trialDescription)
        val updateBusy = clickableWithText(UPDATE_BANNER_TITLE)
        val attentionBusy = clickableWithText("Conversas esperando você")

        assertFalse("RobotStatusBanner Ligar avisos deve ficar desabilitado com host.busy=true", alertsBtnBusy.isEnabled())
        assertFalse("TrialBanner deve ficar desabilitado com host.busy=true", trialBusy.isEnabled())
        assertFalse("UpdateAvailableBanner deve ficar desabilitado com host.busy=true", updateBusy.isEnabled())
        assertFalse("ConversationsAttentionCard deve ficar desabilitado com host.busy=true", attentionBusy.isEnabled())

        invokeOnClickDirectly(alertsBtnBusy)
        invokeOnClickDirectly(trialBusy)
        invokeOnClickDirectly(updateBusy)
        invokeOnClickDirectly(attentionBusy)

        assertTrue("banners com host.busy=true não podem navegar; veio: $navigated", navigated.isEmpty())
        assertEquals("ConversationsAttentionCard com host.busy=true não pode abrir Com você", 0, openClientesComVoceCalls)
        assertEquals("Ligar avisos com host.busy=true não pode abrir ajustes", 0, alertsOpenerCalls)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val alertsBtnIdle = clickableWithText(UPDATE_ALERTS_ACTION_LABEL)
        val trialIdle = nodeWithDescription(trialDescription)
        val updateIdle = clickableWithText(UPDATE_BANNER_TITLE)
        val attentionIdle = clickableWithText("Conversas esperando você")

        assertTrue("RobotStatusBanner Ligar avisos deve reabilitar com host.busy=false", alertsBtnIdle.isEnabled())
        assertTrue("TrialBanner deve reabilitar com host.busy=false", trialIdle.isEnabled())
        assertTrue("UpdateAvailableBanner deve reabilitar com host.busy=false", updateIdle.isEnabled())
        assertTrue("ConversationsAttentionCard deve reabilitar com host.busy=false", attentionIdle.isEnabled())

        tocar(alertsBtnIdle, UPDATE_ALERTS_ACTION_LABEL)
        tocar(nodeWithDescription(trialDescription), trialDescription)
        tocar(clickableWithText(UPDATE_BANNER_TITLE), UPDATE_BANNER_TITLE)
        tocar(clickableWithText("Conversas esperando você"), "Conversas esperando você")

        assertEquals(1, alertsOpenerCalls)
        assertEquals(1, openClientesComVoceCalls)
        assertEquals(
            listOf<Destination>(
                Destination.InstalacaoItem(InstallItem.ATIVACAO),
                Destination.InstalacaoItem(InstallItem.ATUALIZACOES),
            ),
            navigated,
        )
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner MISSING_BOOKING_SETUP and alerts action while busy`() {
        activateFullLicense()
        enableNotificationListener()
        installWhatsAppBusiness()
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = false
        }
        RobotWatchState(context).permissionRequests = 2
        blockChannel(RobotAlerts.CHANNEL_PARADO, RobotAlerts.CHANNEL_PARADO)

        val database = openInMemoryDb()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()
        var alertsOpenerCalls = 0
        notificationSettingsOpener = {
            alertsOpenerCalls += 1
            true
        }

        mostrar {
            HojeScreen(
                db = database,
                data = fakeAppData(zone = zone),
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        awaitCondition("esperava banner MISSING_BOOKING_SETUP com Arrumar e Ligar avisos; textos=${texts()}") {
            val current = texts()
            "Arrumar" in current && UPDATE_ALERTS_ACTION_LABEL in current
        }

        val arrumarBusy = clickableWithText("Arrumar")
        val avisosBusy = clickableWithText(UPDATE_ALERTS_ACTION_LABEL)
        assertFalse("Arrumar deve ficar desabilitado com host.busy=true", arrumarBusy.isEnabled())
        assertFalse("Ligar avisos deve ficar desabilitado com host.busy=true", avisosBusy.isEnabled())

        invokeOnClickDirectly(arrumarBusy)
        invokeOnClickDirectly(avisosBusy)
        assertTrue("Arrumar com host.busy=true não pode navegar; veio: $navigated", navigated.isEmpty())
        assertEquals("Ligar avisos com host.busy=true não pode abrir ajustes", 0, alertsOpenerCalls)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val arrumarIdle = clickableWithText("Arrumar")
        val avisosIdle = clickableWithText(UPDATE_ALERTS_ACTION_LABEL)
        assertTrue(arrumarIdle.isEnabled())
        assertTrue(avisosIdle.isEnabled())

        tocar(arrumarIdle, "Arrumar")
        tocar(clickableWithText(UPDATE_ALERTS_ACTION_LABEL), UPDATE_ALERTS_ACTION_LABEL)
        assertEquals(listOf<Destination>(Destination.Tab(MainTab.BARBEARIA)), navigated)
        assertEquals(1, alertsOpenerCalls)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner MISSING_ACTIVATION and blocks shareDeviceCode while busy`() {
        prepareExpiredTrial()
        val database = openInMemoryDb()
        val data = readyAppData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        awaitCondition("esperava banner MISSING_ACTIVATION; textos=${texts()}") {
            TRIAL_EXPIRED_MESSAGE in texts()
        }

        val bannerBusy = clickableWithText(TRIAL_EXPIRED_MESSAGE)
        assertFalse("MISSING_ACTIVATION deve ficar desabilitado com host.busy=true", bannerBusy.isEnabled())
        invokeOnClickDirectly(bannerBusy)
        assertNull("MISSING_ACTIVATION com host.busy=true não pode disparar shareDeviceCode", shadowOf(activity).nextStartedActivity)
        assertTrue("MISSING_ACTIVATION com host.busy=true não pode navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val bannerIdle = clickableWithText(TRIAL_EXPIRED_MESSAGE)
        assertTrue("MISSING_ACTIVATION deve reabilitar com host.busy=false", bannerIdle.isEnabled())
        tocar(bannerIdle, TRIAL_EXPIRED_MESSAGE)

        if (!BuildConfig.PLAY_DISTRIBUTION) {
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull("toque com host.busy=false deve abrir chooser de compartilhamento", started)
            assertEquals(Intent.ACTION_CHOOSER, started.action)
        } else {
            assertEquals(listOf<Destination>(Destination.InstalacaoItem(InstallItem.ATIVACAO)), navigated)
        }
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner OFF while busy and navigates when idle`() {
        activateFullLicense()
        enableNotificationListener()
        installWhatsAppBusiness()
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = true
        }
        val database = openInMemoryDb()
        val data = readyAppData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        awaitCondition("esperava banner OFF; textos=${texts()}") {
            "Robô desligado no WhatsApp" in texts()
        }

        val bannerBusy = clickableWithText("Robô desligado no WhatsApp")
        assertFalse("banner OFF deve ficar desabilitado com host.busy=true", bannerBusy.isEnabled())
        invokeOnClickDirectly(bannerBusy)
        assertTrue("banner OFF com host.busy=true não pode navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val bannerIdle = clickableWithText("Robô desligado no WhatsApp")
        assertTrue(bannerIdle.isEnabled())
        tocar(bannerIdle, "Robô desligado no WhatsApp")
        assertEquals(listOf<Destination>(Destination.Tab(MainTab.CLIENTES)), navigated)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner MISSING_ROBOT_SETUP while busy and navigates when idle`() {
        activateFullLicense()
        MessagingSettings(context).apply {
            operationalEnabled = false
            setListenerConnected(false)
            paused = false
        }
        val database = openInMemoryDb()
        val data = readyAppData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        awaitCondition("esperava banner MISSING_ROBOT_SETUP; textos=${texts()}") {
            ClientesTextos.BOTAO_RESOLVER in texts()
        }

        val bannerBusy = clickableWithText(ClientesTextos.BOTAO_RESOLVER)
        assertFalse("MISSING_ROBOT_SETUP deve ficar desabilitado com host.busy=true", bannerBusy.isEnabled())
        invokeOnClickDirectly(bannerBusy)
        assertTrue("MISSING_ROBOT_SETUP com host.busy=true não pode navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val bannerIdle = clickableWithText(ClientesTextos.BOTAO_RESOLVER)
        assertTrue(bannerIdle.isEnabled())
        tocar(bannerIdle, ClientesTextos.BOTAO_RESOLVER)
        assertEquals(listOf<Destination>(Destination.RoboGuia), navigated)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables RobotStatusBanner MISSING_WHATSAPP_BUSINESS while busy and navigates when idle`() {
        activateFullLicense()
        enableNotificationListener()
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = false
        }
        val database = openInMemoryDb()
        val data = readyAppData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        val expectedText = "Instale o WhatsApp Business para o robô responder"
        awaitCondition("esperava banner MISSING_WHATSAPP_BUSINESS; textos=${texts()}") {
            expectedText in texts()
        }

        val bannerBusy = clickableWithText(expectedText)
        assertFalse("MISSING_WHATSAPP_BUSINESS deve ficar desabilitado com host.busy=true", bannerBusy.isEnabled())
        invokeOnClickDirectly(bannerBusy)
        assertTrue("MISSING_WHATSAPP_BUSINESS com host.busy=true não pode navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val bannerIdle = clickableWithText(expectedText)
        assertTrue(bannerIdle.isEnabled())
        tocar(bannerIdle, expectedText)
        assertEquals(listOf<Destination>(Destination.RoboGuia), navigated)
    }

    // ---- 3. HealthPanel: "Conferir configurações de bateria" sob hostBusy e loading ----

    @Test(timeout = 30_000)
    fun `HealthPanel disables battery settings button during hostBusy without clearing feedback or opening settings`() {
        val database = openInMemoryDb()
        val launcherCalls = AtomicInteger(0)
        settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
        var hostBusy by mutableStateOf(false)

        mostrar {
            ScreenColumn {
                HealthPanel(db = database, hostBusy = hostBusy)
            }
        }
        awaitHealthLoaded()
        mostra("Estado atualizado localmente.")

        // Provoca feedback de erro visível antes de ativar hostBusy.
        clicar("Conferir configurações de bateria")
        mostra(BATTERY_SETTINGS_ERROR_05107)
        assertTrue("erro de bateria deve aparecer no banner de erro", hasAnyHealthErrorTag())

        // Avança além do duplo-toque (800 ms) para garantir que apenas hostBusy bloqueie o toque seguinte.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
        settingsActivityLauncher = { _, _ -> launcherCalls.incrementAndGet() }

        hostBusy = true
        Snapshot.sendApplyNotifications()
        settle()

        val buttonBusy = clickableWithText("Conferir configurações de bateria")
        assertFalse("botão de bateria deve ficar desabilitado enquanto hostBusy=true", buttonBusy.isEnabled())
        invokeOnClickDirectly(buttonBusy)

        assertEquals("clique com hostBusy=true não pode abrir ajustes de bateria", 0, launcherCalls.get())
        mostra(BATTERY_SETTINGS_ERROR_05107)
        assertTrue("clique com hostBusy=true não pode limpar feedback de erro", hasAnyHealthErrorTag())

        // Ao sair de hostBusy, HealthPanel recarrega o snapshot preservando o erro e reabilita o botão.
        hostBusy = false
        Snapshot.sendApplyNotifications()
        settle()
        awaitHealthLoaded()

        mostra(BATTERY_SETTINGS_ERROR_05107)
        val buttonIdle = clickableWithText("Conferir configurações de bateria")
        assertTrue("botão de bateria deve reabilitar quando hostBusy=false", buttonIdle.isEnabled())
        tocar(buttonIdle, "Conferir configurações de bateria")

        assertEquals("clique após hostBusy=false deve abrir ajustes de bateria", 1, launcherCalls.get())
        naoMostra(BATTERY_SETTINGS_ERROR_05107)
        assertFalse("abrir ajustes com sucesso deve limpar o feedback anterior", hasAnyHealthErrorTag())
    }

    @Test(timeout = 30_000)
    fun `HealthPanel disables battery settings button during loading without clearing feedback or opening settings`() {
        val backingExecutor = Executors.newSingleThreadExecutor().also { extraExecutor = it }
        val pausableExecutor = Executor { command ->
            val queued = synchronized(queueLock) {
                if (pauseQueries) {
                    pendingQueries.add(command)
                    true
                } else {
                    false
                }
            }
            if (!queued) {
                backingExecutor.execute(command)
            }
        }
        val openedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(pausableExecutor)
            .setTransactionExecutor(pausableExecutor)
            .build()
        extraDb = openedDb
        openedDb.openHelper.writableDatabase

        val launcherCalls = AtomicInteger(0)
        settingsActivityLauncher = { _, _ -> launcherCalls.incrementAndGet() }

        try {
            mostrar {
                if (panelMounted) {
                    ScreenColumn {
                        HealthPanel(db = openedDb, hostBusy = false)
                    }
                }
            }
            awaitHealthLoaded()
            mostra("Estado atualizado localmente.")

            synchronized(queueLock) { pauseQueries = true }
            clicar("Atualizar diagnóstico")
            awaitCondition("esperava LinearProgressIndicator visível durante recarga (loading=true)") {
                allNodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
            }
            mostra("Estado atualizado localmente.")

            val buttonLoading = clickableWithText("Conferir configurações de bateria")
            assertFalse("botão de bateria deve ficar desabilitado enquanto loading=true", buttonLoading.isEnabled())
            invokeOnClickDirectly(buttonLoading)

            assertEquals("clique com loading=true não pode abrir ajustes de bateria", 0, launcherCalls.get())
            mostra("Estado atualizado localmente.")

            drainPendingQueries(backingExecutor)
            awaitHealthLoaded()

            val buttonIdle = clickableWithText("Conferir configurações de bateria")
            assertTrue("botão de bateria deve reabilitar quando loading=false", buttonIdle.isEnabled())
            tocar(buttonIdle, "Conferir configurações de bateria")

            assertEquals("clique após loading=false deve abrir ajustes de bateria", 1, launcherCalls.get())
            naoMostra("Estado atualizado localmente.")
        } finally {
            drainPendingQueries(backingExecutor)
        }
    }
}
