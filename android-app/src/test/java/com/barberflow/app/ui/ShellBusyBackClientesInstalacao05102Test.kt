package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.OperationalApp
import com.barberflow.app.rememberOperationalExecutionState
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.activation.activationMessage
import com.barberflow.app.activation.resetShareDeviceCodeTapGuardForTest
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ShellBusyBack05102TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ShellBusyBackClientesInstalacao05102Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background
    private var previousAnimatorScale = 1f

    private var db: AppDatabase? = null
    private var controller: ActivityController<out ComponentActivity>? = null
    private var keysDir: File? = null

    @Before
    fun setUp() {
        previousAnimatorScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        AppStartup.listenerRebinder = { }
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        resetShareDeviceCodeTapGuardForTest()
        KeepAlive.resetPendingForTest()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().putBoolean("completed", true).commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ShellBusyBack05102TestActivity.contentProvider = null
        db?.close()
        db = null
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        KeepAlive.resetPendingForTest()
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.cancel(context)
        AppStartup.listenerRebinder = originalRebinder
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        resetShareDeviceCodeTapGuardForTest()
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            .edit().clear().commit()
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            previousAnimatorScale,
        )
        keysDir?.deleteRecursively()
        keysDir = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun installWhatsAppBusiness() {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    private fun prepareRobotReady(paused: Boolean): Pair<TestKeys, String> {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        installWhatsAppBusiness()
        val dir = File(context.cacheDir, "keys-05102-${System.nanoTime()}").apply { mkdirs() }
        keysDir = dir
        val keys = TestKeys(dir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val validToken = keys.issuer().issue(deviceId)
        val activation = ActivationController(
            MemoryActivationStore(),
            keys.verifier,
            { deviceId },
            MemoryClockStore(),
        )
        runBlocking {
            activation.initialize()
            activation.activate(validToken)
        }
        ActivationRuntime.setForTest(activation)
        MessagingSettings(context).apply {
            operationalEnabled = true
            this.paused = paused
            setListenerConnected(true)
        }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        RobotWatchdog.background = { it.run() }
        return keys to validToken
    }

    private fun launchHost(content: @Composable () -> Unit): ActivityController<ShellBusyBack05102TestActivity> {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        ShellBusyBack05102TestActivity.contentProvider = content
        val started = Robolectric.buildActivity(ShellBusyBack05102TestActivity::class.java).setup()
        controller = started
        settle(started.get())
        return started
    }

    private fun settle(activity: ComponentActivity) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout(activity)
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout(activity: ComponentActivity) {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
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
    private fun roots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: ComponentActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedTexts(activity: ComponentActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }

    private fun showsUnmerged(activity: ComponentActivity, vararg expected: String) {
        awaitCondition(activity, "esperava ${expected.toList()} na árvore sem mesclar") {
            val on = unmergedTexts(activity)
            expected.all { text -> on.any { it.contains(text) } }
        }
    }

    private fun clickLinha(activity: ComponentActivity, name: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it == name || it.startsWith("$name, ")
                }
        } ?: error("nenhuma linha de cliente '$name' na tela; tem: ${unmergedTexts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "linha '$name' recusou o toque" }
        settle(activity)
    }

    private fun awaitCondition(activity: ComponentActivity, description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle(activity)
        }
        assertTrue("$description; textos: ${texts(activity)}", condition())
    }

    private fun shows(activity: ComponentActivity, vararg expected: String) {
        awaitCondition(activity, "esperava ${expected.toList()} na tela") {
            val on = texts(activity)
            expected.all { text -> on.any { it.contains(text) } }
        }
    }

    private fun doesNotShow(activity: ComponentActivity, vararg unexpected: String) {
        awaitCondition(activity, "não esperava ${unexpected.toList()} na tela") {
            val on = texts(activity)
            unexpected.none { text -> on.any { it.contains(text) } }
        }
    }

    private fun click(activity: ComponentActivity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "botão '$label' recusou o toque" }
        settle(activity)
    }

    private fun clickByDescription(activity: ComponentActivity, description: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description)
                }
        } ?: error("nenhum controle '$description' na tela; tem: ${texts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "controle '$description' recusou o toque" }
        settle(activity)
    }

    private fun setText(activity: ComponentActivity, label: String, value: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; tem: ${texts(activity)}")
        check(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "campo '$label' recusou texto"
        }
        settle(activity)
    }

    private fun findBackButton(activity: ComponentActivity): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")
                }
        } ?: error("nenhum botão 'Voltar' encontrado na tela; textos: ${texts(activity)}")

    private fun SemanticsNode.isEnabled(): Boolean = !config.contains(SemanticsProperties.Disabled)

    @Test(timeout = 30_000)
    fun `ClientesScreen alternarRobo survives rotation during ligarRobo and delivers feedback`() {
        val database = openInMemoryDb()
        prepareRobotReady(paused = true)

        val starterEntered = CountDownLatch(1)
        val releaseStarter = CountDownLatch(1)
        var startedWithAppContext = false
        KeepAlive.starter = { startContext, _ ->
            startedWithAppContext = startContext === context.applicationContext
            starterEntered.countDown()
            check(releaseStarter.await(15, TimeUnit.SECONDS)) { "releaseStarter expirou" }
        }

        val hostController = launchHost {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)),
            )
        }
        shows(hostController.get(), ClientesTextos.ROBO_DESLIGADO)

        try {
            clickByDescription(hostController.get(), ClientesTextos.DESCRICAO_CHAVE)
            assertTrue("ligarRobo deve entrar em KeepAlive.starter", starterEntered.await(10, TimeUnit.SECONDS))

            // Gira a tela com ligarRobo em andamento: finishDespiteRotation + appContext preservam escrita e feedback.
            hostController.recreate()
            val recreated = hostController.get()
            settle(recreated)

            releaseStarter.countDown()

            shows(recreated, "Robô ligado.")
            assertTrue("ligarRobo deve rodar com applicationContext", startedWithAppContext)
            assertFalse(
                "ligarRobo deve concluir setPausedByOwner(false) mesmo após rotação",
                MessagingSettings(context).paused,
            )
        } finally {
            releaseStarter.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `ClientesTela alternarRobo survives rotation while suspended in activation initialize`() {
        val database = openInMemoryDb()
        val (keys, validToken) = prepareRobotReady(paused = true)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)

        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val blockingStore = object : ActivationStore {
            override fun read(): String? {
                readEntered.countDown()
                check(releaseRead.await(15, TimeUnit.SECONDS)) { "releaseRead expirou" }
                return validToken
            }

            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        ActivationRuntime.setForTest(
            ActivationController(blockingStore, keys.verifier, { deviceId }, MemoryClockStore()),
        )

        val deliveredFeedback = CopyOnWriteArrayList<String>()
        val hostController = launchHost {
            val scope = rememberCoroutineScope()
            val execState = rememberOperationalExecutionState()
            val execute = operationalExecute(
                scope = scope,
                onBusyChange = execState::onBusyChange,
                onFeedback = { message, _ -> deliveredFeedback += message },
                inFlight = execState.inFlight,
            )
            ClientesTela(
                db = database,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = execState.busy,
                    execute = execute,
                    navigate = {},
                    onOpenAppointment = {},
                ),
                robot = RobotStatus(
                    licensed = true,
                    notificationPermission = true,
                    listenerConnected = true,
                    operationalConsent = true,
                    paused = true,
                ),
            )
        }
        shows(hostController.get(), ClientesTextos.ROBO_DESLIGADO)

        try {
            clickByDescription(hostController.get(), ClientesTextos.DESCRICAO_CHAVE)
            assertTrue("ligarRobo deve suspender em activation.initialize()", readEntered.await(10, TimeUnit.SECONDS))

            // Rotação cancela o scope da composição anterior; finishDespiteRotation impede cancelamento do ligarRobo.
            hostController.recreate()
            val recreated = hostController.get()
            settle(recreated)

            releaseRead.countDown()

            awaitCondition(recreated, "feedback de ligarRobo deve ser entregue após rotação") {
                deliveredFeedback.contains("Robô ligado.")
            }
            assertFalse(
                "ligarRobo suspenso em initialize() deve concluir setPausedByOwner(false) após rotação",
                MessagingSettings(context).paused,
            )
        } finally {
            releaseRead.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `openTabIntent CLIENTES while on CLIENTES closes detail, edit, confirm dialog (reopen+rotate stays open) and contacts flow`() {
        prepareRobotReady(paused = false)
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()
        val mainDb = activity.database
        runBlocking {
            mainDb.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
        }
        try {
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            shows(activity, ClientesTextos.ROBO_LIGADO)
            showsUnmerged(activity, "Maria")

            // 1) ClienteDetalheSheet aberto já na aba CLIENTES fecha ao receber openTabIntent(CLIENTES).
            clickLinha(activity, "Maria")
            shows(activity, "Editar")
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            doesNotShow(activity, "Editar")

            // 2) ClienteEditarSheet aberto fecha ao receber openTabIntent(CLIENTES).
            clickLinha(activity, "Maria")
            shows(activity, "Editar")
            click(activity, "Editar")
            shows(activity, "Editar cliente", "Salvar cliente")
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            doesNotShow(activity, "Editar cliente", "Salvar cliente")

            // 3) ConfirmarDesligarDialogo do RoboGeralCard fecha ao receber openTabIntent(CLIENTES);
            //    reabrir o diálogo e girar a tela NÃO pode fechá-lo.
            clickByDescription(activity, ClientesTextos.DESCRICAO_CHAVE)
            shows(activity, ClientesTextos.DESLIGAR_TITULO)
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            doesNotShow(activity, ClientesTextos.DESLIGAR_TITULO)

            clickByDescription(activity, ClientesTextos.DESCRICAO_CHAVE)
            shows(activity, ClientesTextos.DESLIGAR_TITULO)
            started.recreate()
            val recreated = started.get()
            settle(recreated)
            shows(recreated, ClientesTextos.DESLIGAR_TITULO)
            click(recreated, ClientesTextos.CANCELAR)
            doesNotShow(recreated, ClientesTextos.DESLIGAR_TITULO)

            // 4) ContatosFluxo aberto fecha via fecharParaNotificacao() ao receber openTabIntent(CLIENTES).
            click(recreated, ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
            shows(recreated, ContatosTextos.TRAZER_TITULO)
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(recreated)
            doesNotShow(recreated, ContatosTextos.TRAZER_TITULO)
        } finally {
            runBlocking { mainDb.clientesDao().deleteClient("c1") }
        }
    }

    @Test(timeout = 30_000)
    fun `openTabIntent CLIENTES coming from HOJE closes saved Clientes overlays and keeps reopened dialog across rotation`() {
        prepareRobotReady(paused = false)
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()
        val mainDb = activity.database
        runBlocking {
            mainDb.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
        }
        try {
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            shows(activity, ClientesTextos.ROBO_LIGADO)
            showsUnmerged(activity, "Maria")

            // Abre o diálogo de confirmação e sai para HOJE deixando o estado salvo no SaveableStateProvider da aba.
            clickByDescription(activity, ClientesTextos.DESCRICAO_CHAVE)
            shows(activity, ClientesTextos.DESLIGAR_TITULO)

            started.newIntent(MainActivity.openTabIntent(context, MainTab.HOJE))
            settle(activity)
            shows(activity, "PREVISTO NO DIA")
            doesNotShow(activity, ClientesTextos.DESLIGAR_TITULO)

            // Voltar a CLIENTES via notificação precisa fechar o diálogo restaurado da aba.
            started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle(activity)
            shows(activity, ClientesTextos.ROBO_LIGADO)
            showsUnmerged(activity, "Maria")
            doesNotShow(activity, ClientesTextos.DESLIGAR_TITULO)

            // Reabrir o diálogo depois disso e girar a tela deve mantê-lo aberto.
            clickByDescription(activity, ClientesTextos.DESCRICAO_CHAVE)
            shows(activity, ClientesTextos.DESLIGAR_TITULO)
            started.recreate()
            val recreated = started.get()
            settle(recreated)
            shows(recreated, ClientesTextos.DESLIGAR_TITULO)
        } finally {
            runBlocking { mainDb.clientesDao().deleteClient("c1") }
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalApp on ATIVACAO disables SubHeader back and absorbs onBackPressed while busy, across rotation, and releases on finish`() {
        val database = openInMemoryDb()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val dir = File(context.cacheDir, "keys-ativ-05102-${System.nanoTime()}").apply { mkdirs() }
        keysDir = dir
        val keys = TestKeys(dir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val validToken = keys.issuer().issue(deviceId)

        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val blockingStore = object : ActivationStore {
            @Volatile
            private var stored: String? = null

            override fun read(): String? = stored

            override fun write(value: String) {
                writeEntered.countDown()
                check(releaseWrite.await(15, TimeUnit.SECONDS)) { "releaseWrite expirou" }
                stored = value
            }

            override fun clear() {
                stored = null
            }
        }
        ActivationRuntime.setForTest(
            ActivationController(blockingStore, keys.verifier, { deviceId }, MemoryClockStore()),
        )

        try {
            val hostController = launchHost {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)),
                )
            }
            val activity = hostController.get()
            shows(activity, "Código deste aparelho", "Ativar")
            assertTrue("seta Voltar deve começar habilitada", findBackButton(activity).isEnabled())

            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")

            assertTrue("ativação deve entrar em store.write", writeEntered.await(10, TimeUnit.SECONDS))
            settle(activity)

            // Enquanto ActivationPanel está ocupado: Voltar do SubHeader desabilitado e onBackPressed absorvido.
            val blockedBack = findBackButton(activity)
            assertFalse("seta Voltar do SubHeader deve desabilitar durante ativação", blockedBack.isEnabled())
            blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle(activity)
            shows(activity, "Código deste aparelho")
            doesNotShow(activity, "Para o robô funcionar")

            activity.onBackPressedDispatcher.onBackPressed()
            settle(activity)
            shows(activity, "Código deste aparelho")
            doesNotShow(activity, "Para o robô funcionar")
            assertFalse(activity.isFinishing)

            // Rotação com ativação ainda em voo (pendingAttemptId > 0L): 1º quadro já absorve Voltar sem janela desbloqueada.
            hostController.recreate()
            val recreated = hostController.get()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(recreated)

            recreated.onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(recreated)
            assertFalse("1º quadro pós-rotação não pode encerrar a Activity no Voltar", recreated.isFinishing)
            assertTrue(
                "1º quadro pós-rotação não pode navegar de volta para Instalação; textos: ${texts(recreated)}",
                texts(recreated).none { it.contains("Para o robô funcionar") },
            )

            settle(recreated)
            assertFalse(
                "seta Voltar deve seguir desabilitada pós-rotação enquanto pendingAttemptId > 0L",
                findBackButton(recreated).isEnabled(),
            )
            recreated.onBackPressedDispatcher.onBackPressed()
            settle(recreated)
            shows(recreated, "Código deste aparelho")
            doesNotShow(recreated, "Para o robô funcionar")

            // Conclui a ativação: Voltar reabilita e volta normalmente para Instalação.
            releaseWrite.countDown()
            shows(recreated, activationMessage(ActivationResult.ACTIVATED))
            awaitCondition(recreated, "seta Voltar deve reabilitar após concluir ativação") {
                findBackButton(recreated).isEnabled()
            }

            recreated.onBackPressedDispatcher.onBackPressed()
            settle(recreated)
            shows(recreated, "Para o robô funcionar")
            assertFalse(recreated.isFinishing)
        } finally {
            releaseWrite.countDown()
        }
    }
}
