package com.barberflow.app

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationAttemptPollResult
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.activation.resetShareDeviceCodeTapGuardForTest
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.RoboGuiaActionViewModel
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.roboGuiaAntesDeLigarHook
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

class OperationalNotifBusy05114TestActivity : ComponentActivity() {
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
class OperationalNotificationBusyGuards05114Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
    private var previousAnimatorScale = 1f

    private var db: AppDatabase? = null
    private var controller: ActivityController<OperationalNotifBusy05114TestActivity>? = null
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
        OperationalNotifBusy05114TestActivity.contentProvider = null
        db?.close()
        db = null
        roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        KeepAlive.resetPendingForTest()
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.cancel(context)
        AppStartup.listenerRebinder = originalRebinder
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

    private fun prepareRobotReady(paused: Boolean): MessagingSettings {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        installWhatsAppBusiness()
        val dir = File(context.cacheDir, "keys-05114-${System.nanoTime()}").apply { mkdirs() }
        keysDir = dir
        val keys = TestKeys(dir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val validToken = keys.issuer().issue(deviceId)
        val activation = ActivationController(
            MemoryActivationStore(validToken),
            keys.verifier,
            { deviceId },
            MemoryClockStore(),
        )
        runBlocking { activation.initialize() }
        ActivationRuntime.setForTest(activation)
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            this.paused = paused
            setListenerConnected(true)
        }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        RobotWatchdog.background = { it.run() }
        return settings
    }

    private fun launchHost(content: @Composable () -> Unit): ActivityController<OperationalNotifBusy05114TestActivity> {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        OperationalNotifBusy05114TestActivity.contentProvider = content
        val started = Robolectric.buildActivity(OperationalNotifBusy05114TestActivity::class.java).setup()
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

    @Test(timeout = 15_000)
    fun `isBackBlocked supports roboGuiaBusy while preserving two-arg default`() {
        assertTrue(isBackBlocked(busy = false, destination = Destination.RoboGuia, roboGuiaBusy = true))
        assertFalse(isBackBlocked(busy = true, destination = Destination.RoboGuia, roboGuiaBusy = false))
        assertFalse(isBackBlocked(busy = true, destination = Destination.RoboGuia))
        assertFalse(isBackBlocked(busy = false, destination = Destination.Tab(MainTab.HOJE), roboGuiaBusy = true))
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest on ATIVACAO while activationBusy until finish`() {
        val database = openInMemoryDb()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val dir = File(context.cacheDir, "keys-ativ-notif-05114-${System.nanoTime()}").apply { mkdirs() }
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

        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        try {
            val activity = launchHost {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }.get()
            shows(activity, "Código deste aparelho", "Ativar")
            assertTrue(findBackButton(activity).isEnabled())

            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")
            assertTrue("ativação deve entrar em store.write", writeEntered.await(10, TimeUnit.SECONDS))
            settle(activity)
            assertFalse(findBackButton(activity).isEnabled())

            openTab = MainTab.HOJE
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle(activity)

            shows(activity, "Código deste aparelho")
            doesNotShow(activity, "PREVISTO NO DIA")
            assertFalse(findBackButton(activity).isEnabled())

            releaseWrite.countDown()
            awaitCondition(activity, "esperava ativação gravada e navegação para Hoje") {
                blockingStore.read() == validToken && texts(activity).any { it.contains("PREVISTO NO DIA") }
            }
            doesNotShow(activity, "Código deste aparelho")
        } finally {
            releaseWrite.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest on COPIA while OpenDocument picker is active`() {
        val database = openInMemoryDb()
        var pendingPickRequestCode: Int? = null
        var openDocumentLaunches = 0
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.OpenDocument) {
                    openDocumentLaunches++
                    pendingPickRequestCode = requestCode
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        val activity = launchHost {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }
        }.get()
        shows(activity, "Restaurar cópia")
        assertTrue(findBackButton(activity).isEnabled())

        click(activity, "Restaurar cópia")
        assertEquals(1, openDocumentLaunches)
        val requestCode = requireNotNull(pendingPickRequestCode)
        assertFalse(findBackButton(activity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest += 1
        Snapshot.sendApplyNotifications()
        settle(activity)

        shows(activity, "Restaurar cópia")
        doesNotShow(activity, "PREVISTO NO DIA")
        assertFalse(findBackButton(activity).isEnabled())

        registry.dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
        settle(activity)
        shows(activity, "PREVISTO NO DIA")
        doesNotShow(activity, "Restaurar cópia")
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest on COPIA during CreateDocument picker and export flight`() {
        val database = openInMemoryDb()
        var pendingCreateRequestCode: Int? = null
        var createDocumentLaunches = 0
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.CreateDocument) {
                    createDocumentLaunches++
                    pendingCreateRequestCode = requestCode
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val exportUri = Uri.parse("content://com.barberflow.test/export-in-copia.json")
        val exportOpened = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        val exported = AtomicBoolean(false)
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            exportUri,
            Supplier<OutputStream> {
                exported.set(true)
                exportOpened.countDown()
                check(releaseExport.await(15, TimeUnit.SECONDS)) { "releaseExport expirou" }
                ByteArrayOutputStream()
            },
        )

        try {
            val activity = launchHost {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    OperationalApp(
                        db = database,
                        initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                        openTabRequest = openTabRequest,
                        openTab = openTab,
                    )
                }
            }.get()
            shows(activity, "Fazer cópia agora")

            click(activity, "Fazer cópia agora")
            assertEquals(1, createDocumentLaunches)
            val requestCode = requireNotNull(pendingCreateRequestCode)
            assertFalse(findBackButton(activity).isEnabled())

            openTab = MainTab.HOJE
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle(activity)

            shows(activity, "Fazer cópia agora")
            doesNotShow(activity, "PREVISTO NO DIA")

            // Ao devolver a URI na tela Cópia, filePickerGuard libera mas busy continua segurando a notificação.
            registry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(exportUri))
            assertTrue("exportação deve abrir destino", exportOpened.await(10, TimeUnit.SECONDS))
            settle(activity)

            shows(activity, "Fazer cópia agora")
            doesNotShow(activity, "PREVISTO NO DIA")
            assertFalse(findBackButton(activity).isEnabled())

            releaseExport.countDown()
            awaitCondition(activity, "esperava exportação concluída e navegação para Hoje") {
                exported.get() && texts(activity).any { it.contains("PREVISTO NO DIA") }
            }
            doesNotShow(activity, "Fazer cópia agora")
        } finally {
            releaseExport.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalApp ignores CreateDocument export result outside COPIA but exports inside COPIA`() {
        val database = openInMemoryDb()
        var pendingCreateRequestCode: Int? = null
        var createDocumentLaunches = 0
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.CreateDocument) {
                    createDocumentLaunches++
                    pendingCreateRequestCode = requestCode
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val outsideUri = Uri.parse("content://com.barberflow.test/export-outside-copia.json")
        val insideUri = Uri.parse("content://com.barberflow.test/export-inside-copia.json")
        val exportedOutside = AtomicBoolean(false)
        val exportedInside = AtomicBoolean(false)
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            outsideUri,
            Supplier<OutputStream> {
                exportedOutside.set(true)
                ByteArrayOutputStream()
            },
        )
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            insideUri,
            Supplier<OutputStream> {
                exportedInside.set(true)
                ByteArrayOutputStream()
            },
        )

        val hostController = launchHost {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }
        }
        val activity = hostController.get()
        val execState = ViewModelProvider(activity)[OperationalExecutionViewModel::class.java].state
        shows(activity, "Fazer cópia agora")

        click(activity, "Fazer cópia agora")
        assertEquals(1, createDocumentLaunches)
        val outsideRequest = requireNotNull(pendingCreateRequestCode)
        assertFalse(findBackButton(activity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest += 1
        Snapshot.sendApplyNotifications()
        settle(activity)
        shows(activity, "Fazer cópia agora")
        doesNotShow(activity, "PREVISTO NO DIA")

        // ON_RESUME libera filePickerGuard antes do resultado tardio (como retorno/recriação sem callback).
        hostController.pause().resume()
        settle(activity)
        shows(activity, "PREVISTO NO DIA")

        registry.dispatchResult(outsideRequest, Activity.RESULT_OK, Intent().setData(outsideUri))
        settle(activity)
        Thread.sleep(100)
        settle(activity)

        assertFalse("export fora de COPIA não pode abrir destino", exportedOutside.get())
        assertFalse("export fora de COPIA não pode ligar busy", execState.busy)
        doesNotShow(activity, "Dados exportados no arquivo escolhido.", EXPORT_ERROR_MESSAGE, EXPORT_LIMIT_WARNING_MESSAGE)

        // Controle positivo: dentro de COPIA, o mesmo fluxo exporta normalmente.
        click(activity, "Instalação")
        shows(activity, "Para o robô funcionar")
        click(activity, "Cópia de segurança")
        shows(activity, "Fazer cópia agora")
        click(activity, "Fazer cópia agora")
        assertEquals(2, createDocumentLaunches)
        val insideRequest = requireNotNull(pendingCreateRequestCode)
        registry.dispatchResult(insideRequest, Activity.RESULT_OK, Intent().setData(insideUri))
        awaitCondition(activity, "export dentro de COPIA deve gravar e mostrar sucesso") {
            exportedInside.get() && texts(activity).any { it.contains("Dados exportados no arquivo escolhido.") }
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalApp discards late OpenDocument pickBackup URI after ON_RESUME leaves COPIA`() {
        val database = openInMemoryDb()
        var pendingPickRequestCode: Int? = null
        var openDocumentLaunches = 0
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.OpenDocument) {
                    openDocumentLaunches++
                    pendingPickRequestCode = requestCode
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val lateUri = Uri.parse("content://com.barberflow.test/late-copia.json")

        val hostController = launchHost {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }
        }
        val activity = hostController.get()
        shows(activity, "Restaurar cópia")

        click(activity, "Restaurar cópia")
        assertEquals(1, openDocumentLaunches)
        val lateRequest = requireNotNull(pendingPickRequestCode)
        assertFalse(findBackButton(activity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest += 1
        Snapshot.sendApplyNotifications()
        settle(activity)
        shows(activity, "Restaurar cópia")
        doesNotShow(activity, "PREVISTO NO DIA")

        // ON_RESUME libera filePickerGuard antes do resultado tardio, permitindo navegar para HOJE.
        hostController.pause().resume()
        settle(activity)
        shows(activity, "PREVISTO NO DIA")

        registry.dispatchResult(lateRequest, Activity.RESULT_OK, Intent().setData(lateUri))
        settle(activity)
        doesNotShow(activity, "Restaurar substitui a agenda atual. Continuar?")

        // Ao voltar para Cópia, nenhum diálogo fantasma abre; escolhendo dentro de Cópia, abre normalmente.
        click(activity, "Instalação")
        shows(activity, "Para o robô funcionar")
        click(activity, "Cópia de segurança")
        shows(activity, "Restaurar cópia")
        doesNotShow(activity, "Restaurar substitui a agenda atual. Continuar?")

        click(activity, "Restaurar cópia")
        assertEquals(2, openDocumentLaunches)
        val insideRequest = requireNotNull(pendingPickRequestCode)
        registry.dispatchResult(insideRequest, Activity.RESULT_OK, Intent().setData(lateUri))
        settle(activity)
        shows(activity, "Restaurar substitui a agenda atual. Continuar?")
    }

    @Test(timeout = 30_000)
    fun `RoboGuiaScreen emits onBusyChange for salvandoTermo ligandoRobo and clears on dispose`() {
        val busyEvents = mutableListOf<Boolean>()
        var show by mutableStateOf(true)
        val activity = launchHost {
            if (show) {
                RoboGuiaScreen(
                    onBack = {},
                    onBusyChange = { busyEvents += it },
                )
            }
        }.get()
        assertEquals(listOf(false), busyEvents)

        val actionState = ViewModelProvider(activity)[RoboGuiaActionViewModel::class.java].state
        actionState.salvandoTermo = true
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertEquals(listOf(false, true), busyEvents)

        actionState.salvandoTermo = false
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertEquals(listOf(false, true, false), busyEvents)

        actionState.ligandoRobo = true
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertEquals(listOf(false, true, false, true), busyEvents)

        show = false
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertEquals(listOf(false, true, false, true, false), busyEvents)
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest and blocks back on RoboGuia while salvandoTermo is true`() {
        val database = openInMemoryDb()
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val activity = launchHost {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.RoboGuia),
                openTabRequest = openTabRequest,
                openTab = openTab,
            )
        }.get()
        shows(activity, "Ligar o robô do WhatsApp")
        assertTrue(findBackButton(activity).isEnabled())

        val execState = ViewModelProvider(activity)[OperationalExecutionViewModel::class.java].state
        execState.onBusyChange(true)
        settle(activity)
        assertTrue("host.busy isolado não deve bloquear RoboGuia sem roboGuiaBusy", findBackButton(activity).isEnabled())
        execState.onBusyChange(false)
        settle(activity)

        val actionState = ViewModelProvider(activity)[RoboGuiaActionViewModel::class.java].state
        actionState.salvandoTermo = true
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertFalse(findBackButton(activity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest += 1
        Snapshot.sendApplyNotifications()
        settle(activity)

        shows(activity, "Ligar o robô do WhatsApp")
        doesNotShow(activity, "PREVISTO NO DIA")
        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Ligar o robô do WhatsApp")
        doesNotShow(activity, "Para o robô funcionar", "PREVISTO NO DIA")
        assertFalse(activity.isFinishing)

        actionState.salvandoTermo = false
        Snapshot.sendApplyNotifications()
        settle(activity)
        shows(activity, "PREVISTO NO DIA")
        doesNotShow(activity, "Ligar o robô do WhatsApp")
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest on RoboGuia during real ligandoRobo flight and navigates after completion`() {
        val database = openInMemoryDb()
        val settings = prepareRobotReady(paused = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        try {
            val activity = launchHost {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.RoboGuia),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }.get()
            shows(activity, "Ligar o robô do WhatsApp", "Ligar o robô agora")
            assertTrue(findBackButton(activity).isEnabled())

            roboGuiaAntesDeLigarHook = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "trava do teste venceu antes de liberar" }
            }
            click(activity, "Ligar o robô agora")
            assertTrue("esperava entrar no gancho de ligar o robô", entered.await(10, TimeUnit.SECONDS))
            settle(activity)
            assertFalse(findBackButton(activity).isEnabled())

            openTab = MainTab.HOJE
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle(activity)

            shows(activity, "Ligar o robô do WhatsApp")
            doesNotShow(activity, "PREVISTO NO DIA")
            activity.onBackPressedDispatcher.onBackPressed()
            settle(activity)
            shows(activity, "Ligar o robô do WhatsApp")
            doesNotShow(activity, "Para o robô funcionar", "PREVISTO NO DIA")
            assertFalse(activity.isFinishing)

            release.countDown()
            awaitCondition(activity, "esperava robô despausado e navegação para Hoje") {
                !settings.paused && texts(activity).any { it.contains("PREVISTO NO DIA") }
            }
            doesNotShow(activity, "Ligar o robô do WhatsApp")
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 15_000)
    fun `ActivationUiAttemptState tracks isInFlight and hasAttempt across transitions and ignores stale ids`() {
        assertFalse(ActivationUiAttemptState.isInFlight)
        assertFalse(ActivationUiAttemptState.hasAttempt(1L))

        val id1 = ActivationUiAttemptState.start()
        assertTrue(ActivationUiAttemptState.isInFlight)
        assertTrue(ActivationUiAttemptState.hasAttempt(id1))
        assertFalse(ActivationUiAttemptState.hasAttempt(id1 + 1L))

        ActivationUiAttemptState.finish(id1 + 99L, ActivationResult.INVALID_CODE, null)
        ActivationUiAttemptState.clear(id1 + 99L)
        assertTrue(ActivationUiAttemptState.isInFlight)
        assertTrue(ActivationUiAttemptState.hasAttempt(id1))

        ActivationUiAttemptState.finish(id1, ActivationResult.INVALID_CODE, null)
        assertFalse("tentativa concluída não está mais em voo", ActivationUiAttemptState.isInFlight)
        assertTrue("resultado concluído ainda aguarda poll()", ActivationUiAttemptState.hasAttempt(id1))

        val polled = ActivationUiAttemptState.poll(id1) as? ActivationAttemptPollResult.Completed
        assertEquals(ActivationResult.INVALID_CODE, polled?.snapshot?.result)
        assertFalse(ActivationUiAttemptState.isInFlight)
        assertFalse(ActivationUiAttemptState.hasAttempt(id1))

        val id2 = ActivationUiAttemptState.start()
        assertTrue(ActivationUiAttemptState.isInFlight)
        assertTrue(ActivationUiAttemptState.hasAttempt(id2))
        val id3 = ActivationUiAttemptState.start()
        ActivationUiAttemptState.clear(id2)
        assertTrue("clear de id antigo não pode derrubar tentativa nova", ActivationUiAttemptState.isInFlight)
        assertFalse(ActivationUiAttemptState.hasAttempt(id2))
        assertTrue(ActivationUiAttemptState.hasAttempt(id3))

        ActivationUiAttemptState.clear(id3)
        assertFalse(ActivationUiAttemptState.isInFlight)
        assertFalse(ActivationUiAttemptState.hasAttempt(id3))

        val id4 = ActivationUiAttemptState.start()
        assertTrue(ActivationUiAttemptState.isInFlight)
        ActivationUiAttemptState.resetForTest()
        assertFalse(ActivationUiAttemptState.isInFlight)
        assertFalse(ActivationUiAttemptState.hasAttempt(id4))
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest and blocks back on frame 0 after recreate in RoboGuia`() {
        val database = openInMemoryDb()
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val hostController = launchHost {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.RoboGuia),
                openTabRequest = openTabRequest,
                openTab = openTab,
            )
        }
        val activity = hostController.get()
        shows(activity, "Ligar o robô do WhatsApp")
        assertTrue(findBackButton(activity).isEnabled())

        val actionState = ViewModelProvider(activity)[RoboGuiaActionViewModel::class.java].state
        actionState.salvandoTermo = true
        Snapshot.sendApplyNotifications()
        settle(activity)
        assertFalse(findBackButton(activity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest += 1
        Snapshot.sendApplyNotifications()
        settle(activity)
        shows(activity, "Ligar o robô do WhatsApp")
        doesNotShow(activity, "PREVISTO NO DIA")

        hostController.recreate()
        val recreated = hostController.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
        flushPendingLayout(recreated)

        val firstFrameTexts = texts(recreated)
        assertTrue(
            "1º quadro pós-rotação em RoboGuia deve manter a tela; textos: $firstFrameTexts",
            firstFrameTexts.any { it.contains("Ligar o robô do WhatsApp") },
        )
        assertFalse(
            "1º quadro pós-rotação em RoboGuia não pode navegar para Hoje; textos: $firstFrameTexts",
            firstFrameTexts.any { it.contains("PREVISTO NO DIA") },
        )
        assertFalse(
            "1º quadro pós-rotação em RoboGuia deve nascer com Voltar desabilitado",
            findBackButton(recreated).isEnabled(),
        )

        recreated.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
        flushPendingLayout(recreated)
        assertFalse("1º quadro pós-rotação não pode encerrar Activity no Voltar", recreated.isFinishing)
        val afterBackTexts = texts(recreated)
        assertTrue(afterBackTexts.any { it.contains("Ligar o robô do WhatsApp") })
        assertFalse(afterBackTexts.any { it.contains("PREVISTO NO DIA") })
        assertFalse(afterBackTexts.any { it.contains("Para o robô funcionar") })

        actionState.salvandoTermo = false
        Snapshot.sendApplyNotifications()
        settle(recreated)
        shows(recreated, "PREVISTO NO DIA")
        doesNotShow(recreated, "Ligar o robô do WhatsApp")
    }

    @Test(timeout = 30_000)
    fun `OperationalApp retains openTabRequest and blocks back on frame 0 after recreate in ATIVACAO`() {
        val database = openInMemoryDb()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val dir = File(context.cacheDir, "keys-frame0-ativ-05115-${System.nanoTime()}").apply { mkdirs() }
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

        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        try {
            val hostController = launchHost {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }
            val activity = hostController.get()
            shows(activity, "Código deste aparelho", "Ativar")
            assertTrue(findBackButton(activity).isEnabled())

            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")
            assertTrue("ativação deve entrar em store.write", writeEntered.await(10, TimeUnit.SECONDS))
            settle(activity)
            assertTrue(ActivationUiAttemptState.isInFlight)
            assertFalse(findBackButton(activity).isEnabled())

            openTab = MainTab.HOJE
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle(activity)
            shows(activity, "Código deste aparelho")
            doesNotShow(activity, "PREVISTO NO DIA")

            hostController.recreate()
            val recreated = hostController.get()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(recreated)

            assertTrue(ActivationUiAttemptState.isInFlight)
            assertFalse(
                "1º quadro pós-rotação em ATIVACAO deve nascer com Voltar desabilitado",
                findBackButton(recreated).isEnabled(),
            )
            val firstFrameTexts = texts(recreated)
            assertFalse(
                "1º quadro pós-rotação em ATIVACAO não pode navegar para Hoje; textos: $firstFrameTexts",
                firstFrameTexts.any { it.contains("PREVISTO NO DIA") },
            )
            assertFalse(
                "1º quadro pós-rotação em ATIVACAO não pode voltar para Instalação; textos: $firstFrameTexts",
                firstFrameTexts.any { it.contains("Para o robô funcionar") },
            )

            recreated.onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(recreated)
            assertFalse("1º quadro pós-rotação não pode encerrar Activity no Voltar", recreated.isFinishing)
            val afterBackTexts = texts(recreated)
            assertFalse(afterBackTexts.any { it.contains("PREVISTO NO DIA") })
            assertFalse(afterBackTexts.any { it.contains("Para o robô funcionar") })

            releaseWrite.countDown()
            awaitCondition(recreated, "esperava ativação gravada e navegação para Hoje") {
                blockingStore.read() == validToken && texts(recreated).any { it.contains("PREVISTO NO DIA") }
            }
            assertFalse(ActivationUiAttemptState.isInFlight)
            doesNotShow(recreated, "Código deste aparelho")
        } finally {
            releaseWrite.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `ActivationPanel starts idle on frame 0 after simulated process death with orphan pendingAttemptId`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val dir = File(context.cacheDir, "keys-sigkill-ativ-05115-${System.nanoTime()}").apply { mkdirs() }
        keysDir = dir
        val keys = TestKeys(dir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val validToken = keys.issuer().issue(deviceId)

        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val writeExited = CountDownLatch(1)
        val initEntered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val blockingStore = object : ActivationStore {
            @Volatile
            private var stored: String? = null

            override fun read(): String? = stored

            override fun write(value: String) {
                writeEntered.countDown()
                try {
                    check(releaseWrite.await(15, TimeUnit.SECONDS)) { "releaseWrite expirou" }
                    stored = value
                } finally {
                    writeExited.countDown()
                }
            }

            override fun clear() {
                stored = null
            }
        }
        val delayedInitStore = object : ActivationStore {
            override fun read(): String? {
                initEntered.countDown()
                check(releaseInit.await(15, TimeUnit.SECONDS)) { "releaseInit expirou" }
                return null
            }

            override fun write(value: String) = Unit

            override fun clear() = Unit
        }
        ActivationRuntime.setForTest(
            ActivationController(blockingStore, keys.verifier, { deviceId }, MemoryClockStore()),
        )

        var backCalls = 0
        val busyEvents = mutableListOf<Boolean>()
        val content: @Composable () -> Unit = {
            BackHandler { backCalls++ }
            ActivationPanel(onBusyChange = { busyEvents += it })
        }
        try {
            val firstController = launchHost(content)
            val activity = firstController.get()
            shows(activity, "Código deste aparelho", "Ativar")
            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")
            assertTrue("ativação deve entrar em store.write", writeEntered.await(10, TimeUnit.SECONDS))
            settle(activity)
            assertTrue(ActivationUiAttemptState.isInFlight)
            assertTrue("esperava onBusyChange(true) antes de salvar Bundle", busyEvents.contains(true))

            val saved = Bundle()
            firstController.pause().stop().saveInstanceState(saved).destroy()
            controller = null
            // Sanity check de que o onSaveInstanceState populou o Bundle (o pendingAttemptId > 0L
            // é garantido por isInFlight == true e busyEvents.contains(true) imediatamente acima).
            assertFalse("saved Bundle não deveria estar vazio após saveInstanceState", saved.isEmpty)

            releaseWrite.countDown()
            assertTrue("escrita antiga deve encerrar antes de resetar memória", writeExited.await(10, TimeUnit.SECONDS))
            val finishDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (ActivationUiAttemptState.isInFlight && System.nanoTime() < finishDeadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
                Thread.sleep(10)
            }
            assertFalse("tentativa antiga deve finalizar antes de simular morte de processo", ActivationUiAttemptState.isInFlight)

            // Simula morte de processo: memória estática limpa e novo ActivationController com initialize() bloqueado.
            ActivationUiAttemptState.resetForTest()
            ActivationRuntime.resetForTest()
            ActivationRuntime.setForTest(
                ActivationController(delayedInitStore, keys.verifier, { deviceId }, MemoryClockStore()),
            )
            busyEvents.clear()
            backCalls = 0

            OperationalNotifBusy05114TestActivity.contentProvider = content
            val restarted = Robolectric.buildActivity(OperationalNotifBusy05114TestActivity::class.java).setup(saved)
            controller = restarted
            val newActivity = restarted.get()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(newActivity)

            assertTrue("initialize deve estar preso em store.read para provar frame 0", initEntered.await(10, TimeUnit.SECONDS))
            assertEquals("initialize não deve ter concluído", 1L, releaseInit.count)
            assertFalse(ActivationUiAttemptState.isInFlight)
            assertFalse(
                "onBusyChange não pode emitir true com pendingAttemptId órfão; eventos: $busyEvents",
                busyEvents.contains(true),
            )

            newActivity.onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout(newActivity)
            assertEquals(
                "Voltar não pode ficar preso por pendingAttemptId órfão no frame 0",
                1,
                backCalls,
            )

            releaseInit.countDown()
            shows(newActivity, "Código deste aparelho", "Ativar")
            assertFalse(
                "onBusyChange nunca deve emitir true após morte de processo; eventos: $busyEvents",
                busyEvents.contains(true),
            )
        } finally {
            releaseWrite.countDown()
            releaseInit.countDown()
        }
    }
}
