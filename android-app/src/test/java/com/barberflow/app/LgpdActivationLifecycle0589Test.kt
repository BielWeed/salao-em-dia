package com.barberflow.app

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.Text
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationClockStore
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.PendingClockJump
import com.barberflow.app.activation.hasVisibleActivationChars
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.ClientesHarnessActivity
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.update.UpdateRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class LgpdActivationLifecycle0589Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalRequestRebind = AppStartup.requestRebindRequester
    private val originalPlayDistribution = AppStartup.playDistribution
    private val originalReabrirApp = BancoDanificado.reabrirApp
    private var previousAnimatorScale: Float = 1f
    private var activityController: ActivityController<out Activity>? = null

    @Before
    fun setUp() {
        previousAnimatorScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        AppStartup.listenerRebinder = { }
        BancoDanificado.reabrirApp = { }
        UpdateRuntime.resetForTest()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        activityController?.let { runCatching { it.pause().stop().destroy() } }
        activityController = null
        BlindWindowNotice(context).clear()
        AppStartup.listenerRebinder = originalRebinder
        AppStartup.requestRebindRequester = originalRequestRebind
        AppStartup.playDistribution = originalPlayDistribution
        BancoDanificado.reabrirApp = originalReabrirApp
        UpdateRuntime.resetForTest()
        ClientesHarnessActivity.contentProvider = null
        ClientesHarnessActivity.fontScale = null
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE).edit().clear().commit()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, previousAnimatorScale)
        ShadowLog.clear()
    }

    @Test
    fun `hasVisibleActivationChars rejects whitespace, NBSP, format and control chars and accepts real tokens`() {
        assertFalse(hasVisibleActivationChars(""))
        assertFalse(hasVisibleActivationChars("   \t\r\n"))
        assertFalse(hasVisibleActivationChars("\u00A0"))
        assertFalse(hasVisibleActivationChars("\u200B"))
        assertFalse(hasVisibleActivationChars("\uFEFF"))
        assertFalse(hasVisibleActivationChars("\u2060"))
        assertFalse(hasVisibleActivationChars("\u202F"))
        assertFalse(hasVisibleActivationChars("\u0000\u0007\u001B"))
        assertFalse(hasVisibleActivationChars("\u00A0\u200B\uFEFF\u2060\u202F \t\n"))
        assertTrue(hasVisibleActivationChars("eyJhbGciOiJFUzI1NiIs.payload.sig"))
        assertTrue(hasVisibleActivationChars("\uFEFF\u200BABC\u00A0"))
    }

    @Test
    fun `runAppBootSteps and runAppResumeSteps clear BlindWindowNotice when operationalEnabled is false`() {
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        val nowMs = System.currentTimeMillis()
        fun seedPending() {
            prefs.edit()
                .putLong("window_from", nowMs - 60_000L)
                .putString("entries", """[{"id":"wa:1","name":"Cliente Teste"}]""")
                .putBoolean("post_pending", true)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, nowMs)
                .commit()
        }

        // Boot com robô desligado: limpa pendência/nomes do disco.
        seedPending()
        settings.operationalEnabled = false
        runBlocking { runAppBootSteps(context) }
        assertTrue("boot com robô desligado deve limpar BlindWindowNotice", prefs.all.isEmpty())

        // ON_RESUME com robô desligado: também limpa pendência/nomes do disco.
        seedPending()
        settings.operationalEnabled = false
        runAppResumeSteps(context)
        assertTrue("resume com robô desligado deve limpar BlindWindowNotice", prefs.all.isEmpty())

        // Limite: com robô ligado, resume mantém a pendência para retryPending().
        seedPending()
        settings.operationalEnabled = true
        runAppResumeSteps(context)
        assertTrue("resume com robô ligado deve preservar entries pendentes", prefs.contains("entries"))
        BlindWindowNotice(context).clear()
    }

    @Test
    fun `notification intent factories emit distinct tokens while keeping filterEquals`() {
        val updates1 = MainActivity.openUpdatesIntent(context)
        val updates2 = MainActivity.openUpdatesIntent(context)
        val bateria1 = MainActivity.openBateriaIntent(context)
        val bateria2 = MainActivity.openBateriaIntent(context)
        val act1 = MainActivity.openActivationIntent(context, source = "trial")
        val act2 = MainActivity.openActivationIntent(context, source = "trial")
        val guia1 = MainActivity.openRoboGuiaIntent(context, source = "robot/desconectado")
        val guia2 = MainActivity.openRoboGuiaIntent(context, source = "robot/desconectado")
        val tab1 = MainActivity.openTabIntent(context, MainTab.CLIENTES)
        val tab2 = MainActivity.openTabIntent(context, MainTab.CLIENTES)

        for ((name, pair) in listOf(
            "updates" to (updates1 to updates2),
            "bateria" to (bateria1 to bateria2),
            "activation" to (act1 to act2),
            "roboGuia" to (guia1 to guia2),
            "tab" to (tab1 to tab2),
        )) {
            val firstToken = pair.first.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN)
            val secondToken = pair.second.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN)
            assertFalse("$name deve gerar token não vazio", firstToken.isNullOrBlank())
            assertFalse("$name deve gerar token não vazio", secondToken.isNullOrBlank())
            assertNotEquals("$name deve gerar tokens distintos por emissão", firstToken, secondToken)
            assertTrue("$name deve manter filterEquals igual para a mesma URI", pair.first.filterEquals(pair.second))
        }
    }

    @Test(timeout = 30_000)
    fun `process death opens new notification with same static URI and deduplicates replay of same intent`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val firstEmission = MainActivity.openUpdatesIntent(context)
        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(firstEmission)).setup()
        activityController = started
        val firstActivity = started.get()

        shows(firstActivity, "Atualizações", "Versão do app")
        assertNull(
            "token deve ser removido após consumir a notificação",
            firstActivity.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN),
        )

        firstActivity.onBackPressedDispatcher.onBackPressed()
        settle(firstActivity)
        shows(firstActivity, "Para o robô funcionar")

        val afterFirst = Bundle()
        started.pause().stop().saveInstanceState(afterFirst).destroy()
        activityController = null

        // Replay exato do mesmo Intent (mesmo token): permanece deduplicado.
        val replayController = Robolectric.buildActivity(MainActivity::class.java, Intent(firstEmission)).setup(afterFirst)
        activityController = replayController
        val replayActivity = replayController.get()
        shows(replayActivity, "Para o robô funcionar")
        assertTrue("replay do mesmo token não pode reabrir Atualizações", texts(replayActivity).none { it.contains("Versão do app") })
        assertNull(replayActivity.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))

        val afterReplay = Bundle()
        replayController.pause().stop().saveInstanceState(afterReplay).destroy()
        activityController = null

        // Nova notificação com mesma URI estática (salao://notif/update) e token diferente: deve abrir o destino.
        val secondEmission = MainActivity.openUpdatesIntent(context)
        assertNotEquals(
            firstEmission.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN),
            secondEmission.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN),
        )
        val secondController = Robolectric.buildActivity(MainActivity::class.java, Intent(secondEmission)).setup(afterReplay)
        activityController = secondController
        val secondActivity = secondController.get()
        shows(secondActivity, "Atualizações", "Versão do app")
        assertNull(secondActivity.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
    }

    @Test(timeout = 30_000)
    fun `initial notification destination survives rotation over DadosDanificadosTela and clears once nav mounts`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val dbFile: File = context.getDatabasePath("barber-flow.db")
        dbFile.parentFile?.mkdirs()
        runBlocking {
            val seedDb = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
            seedDb.dao().saveClient(ClientEntity("antigo", "Cliente Antigo", "(11) 90000-1001"))
            seedDb.close()
        }
        val bytes = dbFile.readBytes()
        val garbage = "DANO-NA-ABERTURA-0589 ".toByteArray()
        for (i in 0 until minOf(100, bytes.size)) bytes[i] = garbage[i % garbage.size]
        dbFile.writeBytes(bytes)

        val tapIntent = MainActivity.openUpdatesIntent(context)
        val firstController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapIntent)).setup()
        activityController = firstController
        val firstActivity = firstController.get()
        shows(firstActivity, "Os dados deste celular se danificaram")

        // Gira a tela ainda sobre DadosDanificadosTela.
        val savedState = Bundle()
        firstController.pause().stop().saveInstanceState(savedState).destroy()
        activityController = null

        val rotatedController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapIntent)).setup(savedState)
        activityController = rotatedController
        val rotatedActivity = rotatedController.get()
        shows(rotatedActivity, "Os dados deste celular se danificaram")

        // Sai da tela de dano: o destino inicial pendente precisa abrir Atualizações.
        click(rotatedActivity, "Começar do zero")
        shows(rotatedActivity, "Começar do zero?")
        click(rotatedActivity, "Sim, começar do zero")
        shows(rotatedActivity, "Atualizações", "Versão do app")

        // Voltando para Instalação e girando de novo, não pode reabrir Atualizações.
        rotatedActivity.onBackPressedDispatcher.onBackPressed()
        settle(rotatedActivity)
        shows(rotatedActivity, "Para o robô funcionar")

        rotatedController.recreate()
        val afterNavController = rotatedController.get()
        settle(afterNavController)
        shows(afterNavController, "Para o robô funcionar")
        assertTrue(
            "destino inicial já consumido não pode reabrir após voltar e girar",
            texts(afterNavController).none { it.contains("Versão do app") },
        )
    }

    @Test(timeout = 30_000)
    fun `onInitialStateConsumed waits until all mandatory database flows answer healthy without dbReadFailed`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val testDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val servicesFlow = MutableStateFlow<List<ServiceEntity>?>(null)
            val professionalsFlow = MutableStateFlow<List<ProfessionalEntity>?>(null)
            val professionalServicesFlow = MutableStateFlow<List<ProfessionalServiceEntity>?>(null)
            val clientsFlow = MutableStateFlow<List<ClientEntity>?>(null)
            val appointmentsFlow = MutableStateFlow<List<AppointmentEntity>?>(null)
            val workingHoursFlow = MutableStateFlow<List<WorkingHoursEntity>?>(null)
            val timeBlocksFlow = MutableStateFlow<List<TimeBlockEntity>?>(null)
            val messagingBindingsFlow = MutableStateFlow<List<MessagingBindingEntity>?>(null)
            val settingsFlow = MutableStateFlow<Pair<Boolean, BotSettingsEntity?>>(false to null)
            val clientsGate = CompletableDeferred<Unit>()
            val failClients = AtomicBoolean(true)
            val consumed = AtomicInteger(0)
            val flows = OperationalDataFlows(
                services = { servicesFlow.filterNotNull() },
                professionals = { professionalsFlow.filterNotNull() },
                clients = {
                    flow {
                        clientsGate.await()
                        if (failClients.get()) {
                            throw SQLiteException("partial-corrupt")
                        }
                        emitAll(clientsFlow.filterNotNull())
                    }
                },
                appointments = { appointmentsFlow.filterNotNull() },
                workingHours = { workingHoursFlow.filterNotNull() },
                timeBlocks = { timeBlocksFlow.filterNotNull() },
                messagingBindings = { messagingBindingsFlow.filterNotNull() },
                settings = { settingsFlow.filter { it.first }.map { it.second } },
                professionalServices = { professionalServicesFlow.filterNotNull() },
            )
            ClientesHarnessActivity.contentProvider = {
                OperationalApp(
                    db = testDb,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATUALIZACOES)),
                    dataFlows = flows,
                    onInitialStateConsumed = { consumed.incrementAndGet() },
                )
            }
            val started = Robolectric.buildActivity(ClientesHarnessActivity::class.java).setup()
            activityController = started
            val activity = started.get()

            // 1) Primeira composição sem resposta do banco: não pode consumir ainda.
            settle(activity)
            assertEquals("não deve consumir antes de o banco responder", 0, consumed.get())

            // 2) Resposta parcial (services + settings emitidos, mas demais tabelas obrigatórias pendentes): não consome.
            servicesFlow.value = emptyList()
            settingsFlow.value = true to null
            settle(activity)
            assertEquals("não deve consumir com leitura parcial antes das demais tabelas obrigatórias", 0, consumed.get())

            // 3) Falha de leitura em outra tabela obrigatória (dbReadFailed = true): continua preservando o destino inicial.
            clientsGate.complete(Unit)
            shows(activity, "Não deu para abrir seus dados", "Tentar novamente")
            assertEquals("dbReadFailed deve preservar onInitialStateConsumed", 0, consumed.get())

            // 4) Mesmo com todas as outras tabelas respondendo enquanto dbReadFailed == true, continua sem consumir.
            professionalsFlow.value = emptyList()
            professionalServicesFlow.value = emptyList()
            appointmentsFlow.value = emptyList()
            workingHoursFlow.value = emptyList()
            timeBlocksFlow.value = emptyList()
            messagingBindingsFlow.value = emptyList()
            settle(activity)
            assertEquals("não deve consumir enquanto dbReadFailed estiver ativo", 0, consumed.get())

            // 5) Retry com banco vazio saudável: todas as leituras obrigatórias respondem sem erro e o callback dispara 1 vez.
            failClients.set(false)
            clientsFlow.value = emptyList()
            click(activity, "Tentar novamente")
            shows(activity, "Atualizações", "Versão do app")
            var tries = 0
            while (consumed.get() == 0 && tries++ < 120) {
                Thread.sleep(25)
                settle(activity)
            }
            assertEquals("deve consumir exatamente uma vez após leitura saudável", 1, consumed.get())
            settle(activity)
            assertEquals("callback não deve disparar novamente em settle subsequente", 1, consumed.get())
        } finally {
            activityController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            activityController = null
            ClientesHarnessActivity.contentProvider = null
            testDb.close()
        }
    }

    @Test(timeout = 30_000)
    fun `AppShell disables NavigationBarItem and ignores clicks when backBlocked is true`() {
        var nav = AppNavigationState(destination = Destination.Tab(MainTab.CLIENTES))
        var changes = 0
        ClientesHarnessActivity.contentProvider = {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = true,
            ) {
                Text("Clientes bloqueado")
            }
        }
        val started = Robolectric.buildActivity(ClientesHarnessActivity::class.java).setup()
        activityController = started
        val activity = started.get()
        settle(activity)

        for (tab in MainTab.entries) {
            val item = roots(activity).flatMap { it.walk().toList() }.first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tab.label }
            }
            assertTrue("aba '${tab.label}' deve estar desabilitada com backBlocked=true", item.config.contains(SemanticsProperties.Disabled))
            item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle(activity)
            assertEquals(Destination.Tab(MainTab.CLIENTES), nav.destination)
            assertEquals(0, changes)
        }
    }

    @Test
    fun `ActivationController loadClock rethrows CancellationException and logs non-PII warning on Exception`() {
        val deviceId = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val verifier = LicenseVerifier(emptyMap())

        val cancelRead = ActivationController(
            store = MemoryActivationStore(),
            verifier = verifier,
            deviceId = { deviceId },
            clockStore = object : ActivationClockStore {
                override fun read(): Instant? = throw CancellationException("cancel-read")
                override fun write(value: Instant) {}
            },
        )
        assertTrue(
            "CancellationException em clockStore.read() precisa subir",
            runCatching { runBlocking { cancelRead.initialize() } }.exceptionOrNull() is CancellationException,
        )

        val cancelJump = ActivationController(
            store = MemoryActivationStore(),
            verifier = verifier,
            deviceId = { deviceId },
            clockStore = object : ActivationClockStore {
                override fun read(): Instant? = null
                override fun write(value: Instant) {}
                override fun readPendingJump(): PendingClockJump? = throw CancellationException("cancel-jump")
            },
        )
        assertTrue(
            "CancellationException em clockStore.readPendingJump() precisa subir",
            runCatching { runBlocking { cancelJump.initialize() } }.exceptionOrNull() is CancellationException,
        )

        ShadowLog.clear()
        val failingRead = ActivationController(
            store = MemoryActivationStore(),
            verifier = verifier,
            deviceId = { deviceId },
            clockStore = object : ActivationClockStore {
                override fun read(): Instant? = throw IllegalStateException("secret-clock-pii")
                override fun write(value: Instant) {}
                override fun readPendingJump(): PendingClockJump? = throw IllegalArgumentException("secret-jump-pii")
            },
        )
        runBlocking { failingRead.initialize() }
        val warnings = ShadowLog.getLogsForTag("ActivationController")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava log de falha de leitura de relógio; logs=$warnings", warnings.contains("falha ao ler relógio: IllegalStateException"))
        assertTrue("esperava log de falha de leitura de salto; logs=$warnings", warnings.contains("falha ao ler salto de relógio: IllegalArgumentException"))
        assertTrue("log não pode vazar mensagem da exceção", warnings.none { it.contains("secret-clock-pii") || it.contains("secret-jump-pii") })
    }

    @Test
    fun `eraseAllLocalData logs afterErase Exception without PII and rethrows CancellationException`() {
        ShadowLog.clear()
        val completion = runBlocking {
            eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { RestoreCompletion.COMPLETE },
                clearPreferences = {},
                afterErase = { throw IllegalStateException("secret-after-pii") },
            )
        }
        assertEquals(RestoreCompletion.COMPLETE, completion)
        val warnings = ShadowLog.getLogsForTag("OperationalApp")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava Log.w em OperationalApp; logs=$warnings", warnings.contains("afterErase falhou: IllegalStateException"))
        assertTrue("log não pode vazar PII", warnings.none { it.contains("secret-after-pii") })

        val cancelled = runCatching {
            runBlocking {
                eraseAllLocalData(
                    pauseBeforeWrite = {},
                    erase = { RestoreCompletion.COMPLETE },
                    clearPreferences = {},
                    afterErase = { throw CancellationException("cancel-after") },
                )
            }
        }.exceptionOrNull()
        assertTrue("CancellationException em afterErase precisa subir", cancelled is CancellationException)
    }

    @Test
    fun `AppStartup performRebindListener logs requestRebind and toggle failures without PII`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        val settings = MessagingSettings(context)
        settings.setListenerConnected(false)
        AppStartup.playDistribution = { false }
        AppStartup.requestRebindRequester = { throw IllegalStateException("secret-rebind-pii") }
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = context
            override fun getContentResolver(): ContentResolver = throw SecurityException("secret-toggle-pii")
        }

        ShadowLog.clear()
        AppStartup.performRebindListener(wrapped)
        val warnings = ShadowLog.getLogsForTag("AppStartup")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava log de requestRebind; logs=$warnings", warnings.contains("requestRebind falhou: IllegalStateException"))
        assertTrue("esperava log de toggle; logs=$warnings", warnings.contains("toggle do listener falhou: SecurityException"))
        assertTrue("log não pode vazar PII", warnings.none { it.contains("secret-rebind-pii") || it.contains("secret-toggle-pii") })
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun settle(activity: Activity) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: Activity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: Activity): List<String> =
        roots(activity).flatMap { it.walk().toList() }.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun click(activity: Activity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' encontrado; tem: ${texts(activity)}")
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle(activity)
    }

    private fun shows(activity: Activity, vararg expected: String) {
        settle(activity)
        var on = texts(activity)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 120) {
            Thread.sleep(25)
            settle(activity)
            on = texts(activity)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }
}
