package com.barberflow.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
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
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.ui.FilePickerGuard
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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

class FilePickerGuardRotation05115TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

private class CapturingPickerRegistry : ActivityResultRegistry() {
    var pendingCreateRequestCode: Int? = null
    var pendingOpenRequestCode: Int? = null
    var createDocumentLaunches: Int = 0
    var openDocumentLaunches: Int = 0

    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        when (contract) {
            is ActivityResultContracts.CreateDocument -> {
                createDocumentLaunches++
                pendingCreateRequestCode = requestCode
            }
            is ActivityResultContracts.OpenDocument -> {
                openDocumentLaunches++
                pendingOpenRequestCode = requestCode
            }
        }
    }
}

private fun registryOwner(registry: ActivityResultRegistry): ActivityResultRegistryOwner =
    object : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry = registry
    }

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class FilePickerGuardRotation05115Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var previousAnimatorScale = 1f
    private var db: AppDatabase? = null
    private var controller: ActivityController<FilePickerGuardRotation05115TestActivity>? = null

    @Before
    fun setUp() {
        previousAnimatorScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("completed", true)
            .commit()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        FilePickerGuardRotation05115TestActivity.contentProvider = null
        db?.close()
        db = null
        RuntimeEnvironment.setQualifiers(PORTRAIT_QUALIFIERS)
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            previousAnimatorScale,
        )
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun seedMinimalData(target: AppDatabase, clientName: String = "Maria Clara") = runBlocking {
        target.dao().saveService(ServiceEntity("svc-1", "Corte", 30, 5_000L))
        target.dao().saveClient(ClientEntity("cli-1", clientName, "(11) 90000-0001"))
    }

    private fun makeOperationalContent(
        database: AppDatabase,
        owner: ActivityResultRegistryOwner,
        initialState: AppNavigationState?,
        openTabRequestProvider: () -> Int,
        openTabProvider: () -> MainTab?,
    ): @Composable () -> Unit = {
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
            OperationalApp(
                db = database,
                initialState = initialState,
                openTabRequest = openTabRequestProvider(),
                openTab = openTabProvider(),
            )
        }
    }

    private fun launchHost(content: @Composable () -> Unit): ActivityController<FilePickerGuardRotation05115TestActivity> {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        FilePickerGuardRotation05115TestActivity.contentProvider = content
        val started = Robolectric.buildActivity(FilePickerGuardRotation05115TestActivity::class.java).setup()
        controller = started
        settle(started.get())
        return started
    }

    private fun recreateHostFrame0(
        savedState: Bundle,
        content: @Composable () -> Unit,
    ): ActivityController<FilePickerGuardRotation05115TestActivity> {
        FilePickerGuardRotation05115TestActivity.contentProvider = content
        val recreated = Robolectric.buildActivity(FilePickerGuardRotation05115TestActivity::class.java)
            .create(savedState)
            .start()
            .visible()
        controller = recreated
        settle(recreated.get())
        return recreated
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
        while (tries++ < 120) {
            settle(activity)
            if (condition()) return
            Thread.sleep(20)
        }
        settle(activity)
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

    private fun findBackButton(activity: ComponentActivity): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")
                }
        } ?: error("nenhum botão 'Voltar' encontrado na tela; textos: ${texts(activity)}")

    private fun SemanticsNode.isEnabled(): Boolean = !config.contains(SemanticsProperties.Disabled)

    private fun registerExportStream(
        uri: Uri,
        opened: CountDownLatch,
        release: CountDownLatch,
        closed: CountDownLatch,
        bytesRef: AtomicReference<ByteArray?>,
    ) {
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            uri,
            Supplier<OutputStream> {
                opened.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "releaseExport expirou" }
                val buffer = ByteArrayOutputStream()
                object : OutputStream() {
                    override fun write(b: Int) {
                        buffer.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        buffer.write(b, off, len)
                    }

                    override fun flush() {
                        buffer.flush()
                    }

                    override fun close() {
                        bytesRef.set(buffer.toByteArray())
                        closed.countDown()
                    }
                }
            },
        )
    }

    @Test(timeout = 15_000)
    fun `FilePickerGuard honors initialInFlight true and notifies release once`() {
        val changes = mutableListOf<Boolean>()
        var reads = 0
        val guard = FilePickerGuard(
            onInFlightChange = { changes += it },
            onReadState = { reads++ },
            initialInFlight = true,
        )
        assertTrue(guard.isInFlight)
        assertEquals(1, reads)
        var calls = 0
        assertFalse(guard.launch { calls++ })
        assertEquals(0, calls)

        guard.release()
        guard.release()
        assertFalse(guard.isInFlight)
        assertEquals(listOf(false), changes)

        assertTrue(guard.launch { calls++ })
        assertEquals(1, calls)
        assertEquals(listOf(false, true), changes)
    }

    @Test(timeout = 30_000)
    fun `frame 0 post-rotation retains COPIA blocks back and CreateDocument dispatch before resume writes non-empty backup`() {
        val database = openInMemoryDb()
        seedMinimalData(database, "Maria Clara")
        val firstRegistry = CapturingPickerRegistry()
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val exportUri = Uri.parse("content://com.barberflow.test/rotation-export-05115.json")
        val exportOpened = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        val exportClosed = CountDownLatch(1)
        val exportedBytes = AtomicReference<ByteArray?>(null)
        registerExportStream(exportUri, exportOpened, releaseExport, exportClosed, exportedBytes)

        try {
            val firstController = launchHost(
                makeOperationalContent(
                    database = database,
                    owner = registryOwner(firstRegistry),
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequestProvider = { openTabRequest },
                    openTabProvider = { openTab },
                ),
            )
            val firstActivity = firstController.get()
            shows(firstActivity, "Fazer cópia agora")
            assertTrue(findBackButton(firstActivity).isEnabled())

            click(firstActivity, "Fazer cópia agora")
            assertEquals(1, firstRegistry.createDocumentLaunches)
            val requestCode = requireNotNull(firstRegistry.pendingCreateRequestCode)
            assertFalse(findBackButton(firstActivity).isEnabled())

            openTab = MainTab.HOJE
            openTabRequest = 1
            Snapshot.sendApplyNotifications()
            settle(firstActivity)
            shows(firstActivity, "Fazer cópia agora")
            doesNotShow(firstActivity, "Instalação", "Salão")

            val savedState = Bundle()
            val savedRegistryState = Bundle()
            firstController.pause().stop().saveInstanceState(savedState)
            firstRegistry.onSaveInstanceState(savedRegistryState)
            firstController.destroy()
            controller = null

            RuntimeEnvironment.setQualifiers(LANDSCAPE_QUALIFIERS)
            val secondRegistry = CapturingPickerRegistry().apply {
                onRestoreInstanceState(savedRegistryState)
            }
            val secondController = recreateHostFrame0(
                savedState = savedState,
                content = makeOperationalContent(
                    database = database,
                    owner = registryOwner(secondRegistry),
                    initialState = null,
                    openTabRequestProvider = { openTabRequest },
                    openTabProvider = { openTab },
                ),
            )
            val secondActivity = secondController.get()
            val secondExecState = ViewModelProvider(secondActivity)[OperationalExecutionViewModel::class.java].state
            assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)

            // Frame 0 pós-rotação (antes de ON_RESUME): COPIA permanece retida e Voltar bloqueado.
            shows(secondActivity, "Fazer cópia agora")
            doesNotShow(secondActivity, "Instalação", "Salão")
            assertFalse("seta Voltar deve seguir desabilitada no frame 0 pós-rotação", findBackButton(secondActivity).isEnabled())
            secondActivity.onBackPressedDispatcher.onBackPressed()
            settle(secondActivity)
            shows(secondActivity, "Fazer cópia agora")
            doesNotShow(secondActivity, "Para o robô funcionar", "Instalação", "Salão")
            assertFalse(secondActivity.isFinishing)

            // Resultado do CreateDocument entregue antes de resume() grava o backup sem zerar o arquivo.
            assertTrue(secondRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(exportUri)))
            assertTrue("exportação pós-rotação deve abrir destino", exportOpened.await(10, TimeUnit.SECONDS))
            settle(secondActivity)
            assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)
            assertTrue("busy deve segurar COPIA durante escrita", secondExecState.busy)
            shows(secondActivity, "Fazer cópia agora")
            doesNotShow(secondActivity, "Instalação", "Salão")
            assertFalse(findBackButton(secondActivity).isEnabled())

            releaseExport.countDown()
            assertTrue("exportação pós-rotação deve fechar stream", exportClosed.await(10, TimeUnit.SECONDS))
            awaitCondition(secondActivity, "esperava exportação concluir e notificação navegar para Hoje") {
                val on = texts(secondActivity)
                !secondExecState.busy && on.any { it == "Instalação" } && on.any { it == "Hoje" }
            }
            assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)
            doesNotShow(secondActivity, "Fazer cópia agora", EXPORT_ERROR_MESSAGE)

            val bytes = requireNotNull(exportedBytes.get())
            assertTrue("arquivo exportado não pode ter 0 byte", bytes.isNotEmpty())
            val exportedText = bytes.toString(Charsets.UTF_8)
            val tables = JSONObject(exportedText).getJSONObject("tables")
            assertTrue("JSON exportado deve conter lista clients", tables.has("clients"))
            assertTrue("JSON exportado deve conter cliente salvo", exportedText.contains("Maria Clara"))
        } finally {
            releaseExport.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `simulated process death case A with CreateDocument returning before resume exports backup and retains COPIA`() {
        val database = openInMemoryDb()
        seedMinimalData(database, "Ana Beatriz")
        val firstRegistry = CapturingPickerRegistry()
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val exportUri = Uri.parse("content://com.barberflow.test/procdeath-export-05115.json")
        val exportOpened = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        val exportClosed = CountDownLatch(1)
        val exportedBytes = AtomicReference<ByteArray?>(null)
        registerExportStream(exportUri, exportOpened, releaseExport, exportClosed, exportedBytes)

        try {
            val firstController = launchHost(
                makeOperationalContent(
                    database = database,
                    owner = registryOwner(firstRegistry),
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequestProvider = { openTabRequest },
                    openTabProvider = { openTab },
                ),
            )
            val firstActivity = firstController.get()
            val firstExecState = ViewModelProvider(firstActivity)[OperationalExecutionViewModel::class.java].state
            shows(firstActivity, "Fazer cópia agora")

            click(firstActivity, "Fazer cópia agora")
            assertEquals(1, firstRegistry.createDocumentLaunches)
            val requestCode = requireNotNull(firstRegistry.pendingCreateRequestCode)
            openTab = MainTab.HOJE
            openTabRequest = 1
            Snapshot.sendApplyNotifications()
            settle(firstActivity)
            shows(firstActivity, "Fazer cópia agora")
            doesNotShow(firstActivity, "Instalação", "Salão")

            val savedState = Bundle()
            val savedRegistryState = Bundle()
            firstController.pause().stop().saveInstanceState(savedState)
            firstRegistry.onSaveInstanceState(savedRegistryState)
            firstController.destroy()
            controller = null

            val secondRegistry = CapturingPickerRegistry().apply {
                onRestoreInstanceState(savedRegistryState)
            }
            val secondController = recreateHostFrame0(
                savedState = savedState,
                content = makeOperationalContent(
                    database = database,
                    owner = registryOwner(secondRegistry),
                    initialState = null,
                    openTabRequestProvider = { openTabRequest },
                    openTabProvider = { openTab },
                ),
            )
            val secondActivity = secondController.get()
            val secondExecState = ViewModelProvider(secondActivity)[OperationalExecutionViewModel::class.java].state
            assertTrue("morte de processo simulada deve criar novo ViewModel/OperationalExecutionState", secondExecState !== firstExecState)
            assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)

            shows(secondActivity, "Fazer cópia agora")
            doesNotShow(secondActivity, "PREVISTO NO DIA")
            assertFalse(findBackButton(secondActivity).isEnabled())

            assertTrue(secondRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(exportUri)))
            assertTrue("exportação deve abrir após morte de processo", exportOpened.await(10, TimeUnit.SECONDS))
            releaseExport.countDown()
            assertTrue("exportação deve concluir escrita após morte de processo", exportClosed.await(10, TimeUnit.SECONDS))

            awaitCondition(secondActivity, "esperava concluir exportação e navegar para Hoje") {
                !secondExecState.busy && texts(secondActivity).any { it.contains("PREVISTO NO DIA") }
            }
            assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)
            val bytes = requireNotNull(exportedBytes.get())
            assertTrue("arquivo exportado não pode ter 0 byte", bytes.isNotEmpty())
            val exportedText = bytes.toString(Charsets.UTF_8)
            assertTrue(JSONObject(exportedText).getJSONObject("tables").has("clients"))
            assertTrue(exportedText.contains("Ana Beatriz"))
        } finally {
            releaseExport.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `simulated process death case B without selector result holds COPIA on frame 0 and ON_RESUME releases it`() {
        val database = openInMemoryDb()
        val firstRegistry = CapturingPickerRegistry()
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)

        val firstController = launchHost(
            makeOperationalContent(
                database = database,
                owner = registryOwner(firstRegistry),
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                openTabRequestProvider = { openTabRequest },
                openTabProvider = { openTab },
            ),
        )
        val firstActivity = firstController.get()
        val firstExecState = ViewModelProvider(firstActivity)[OperationalExecutionViewModel::class.java].state
        shows(firstActivity, "Restaurar cópia")

        click(firstActivity, "Restaurar cópia")
        assertEquals(1, firstRegistry.openDocumentLaunches)
        assertFalse(findBackButton(firstActivity).isEnabled())

        openTab = MainTab.HOJE
        openTabRequest = 1
        Snapshot.sendApplyNotifications()
        settle(firstActivity)
        shows(firstActivity, "Restaurar cópia")
        doesNotShow(firstActivity, "PREVISTO NO DIA")

        val savedState = Bundle()
        val savedRegistryState = Bundle()
        firstController.pause().stop().saveInstanceState(savedState)
        firstRegistry.onSaveInstanceState(savedRegistryState)
        firstController.destroy()
        controller = null

        val secondRegistry = CapturingPickerRegistry().apply {
            onRestoreInstanceState(savedRegistryState)
        }
        val secondController = recreateHostFrame0(
            savedState = savedState,
            content = makeOperationalContent(
                database = database,
                owner = registryOwner(secondRegistry),
                initialState = null,
                openTabRequestProvider = { openTabRequest },
                openTabProvider = { openTab },
            ),
        )
        val secondActivity = secondController.get()
        val secondExecState = ViewModelProvider(secondActivity)[OperationalExecutionViewModel::class.java].state
        assertTrue("morte de processo simulada deve criar novo ViewModel/OperationalExecutionState", secondExecState !== firstExecState)
        assertEquals(Lifecycle.State.STARTED, secondActivity.lifecycle.currentState)

        // Frame 0 sem retorno do seletor: COPIA continua retida e Voltar segue bloqueado.
        shows(secondActivity, "Restaurar cópia")
        doesNotShow(secondActivity, "PREVISTO NO DIA")
        assertFalse(findBackButton(secondActivity).isEnabled())
        secondActivity.onBackPressedDispatcher.onBackPressed()
        settle(secondActivity)
        shows(secondActivity, "Restaurar cópia")
        doesNotShow(secondActivity, "Para o robô funcionar", "PREVISTO NO DIA")

        // Sem resultado do seletor, ON_RESUME libera a guarda (contrato anti-deadlock) e atende a navegação pendente.
        secondController.resume()
        settle(secondActivity)
        assertEquals(Lifecycle.State.RESUMED, secondActivity.lifecycle.currentState)
        shows(secondActivity, "PREVISTO NO DIA")
        doesNotShow(secondActivity, "Restaurar cópia")

        // Ao voltar para Cópia, o seletor não fica travado em deadlock.
        click(secondActivity, "Instalação")
        shows(secondActivity, "Para o robô funcionar")
        click(secondActivity, "Cópia de segurança")
        shows(secondActivity, "Restaurar cópia")
        assertTrue(findBackButton(secondActivity).isEnabled())
        click(secondActivity, "Restaurar cópia")
        assertEquals(1, secondRegistry.openDocumentLaunches)
        assertFalse(findBackButton(secondActivity).isEnabled())
    }

    @Test(timeout = 30_000)
    fun `pickBackup callback while busy or inFlight discards URI without opening restore dialog and releases guard`() {
        val database = openInMemoryDb()
        val registry = CapturingPickerRegistry()
        val restoreUri = Uri.parse("content://com.barberflow.test/busy-restore-05115.json")
        val activity = launchHost(
            makeOperationalContent(
                database = database,
                owner = registryOwner(registry),
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                openTabRequestProvider = { 0 },
                openTabProvider = { null },
            ),
        ).get()
        val execState = ViewModelProvider(activity)[OperationalExecutionViewModel::class.java].state
        shows(activity, "Restaurar cópia")

        // Caso A: executionState.busy = true, inFlight = false.
        click(activity, "Restaurar cópia")
        assertEquals(1, registry.openDocumentLaunches)
        val firstRequest = requireNotNull(registry.pendingOpenRequestCode)
        execState.onBusyChange(true)
        assertTrue(registry.dispatchResult(firstRequest, Activity.RESULT_OK, Intent().setData(restoreUri)))
        settle(activity)
        doesNotShow(activity, "Restaurar substitui a agenda atual. Continuar?")
        assertTrue("pickBackup não pode derrubar busy", execState.busy)

        execState.onBusyChange(false)
        settle(activity)
        doesNotShow(activity, "Restaurar substitui a agenda atual. Continuar?")
        assertTrue("guarda deve ter sido liberada no finally", findBackButton(activity).isEnabled())

        // Caso B: executionState.busy = false, inFlight = true.
        click(activity, "Restaurar cópia")
        assertEquals(2, registry.openDocumentLaunches)
        val secondRequest = requireNotNull(registry.pendingOpenRequestCode)
        execState.inFlight.set(true)
        try {
            assertTrue(registry.dispatchResult(secondRequest, Activity.RESULT_OK, Intent().setData(restoreUri)))
            settle(activity)
            doesNotShow(activity, "Restaurar substitui a agenda atual. Continuar?")
            assertTrue("pickBackup não pode alterar inFlight", execState.inFlight.get())
            assertTrue("guarda deve ter sido liberada mesmo com inFlight=true", findBackButton(activity).isEnabled())
        } finally {
            execState.inFlight.set(false)
        }

        // Controle positivo: livre (busy=false, inFlight=false) abre diálogo de restauração normalmente.
        click(activity, "Restaurar cópia")
        assertEquals(3, registry.openDocumentLaunches)
        val thirdRequest = requireNotNull(registry.pendingOpenRequestCode)
        assertTrue(registry.dispatchResult(thirdRequest, Activity.RESULT_OK, Intent().setData(restoreUri)))
        settle(activity)
        shows(activity, "Restaurar substitui a agenda atual. Continuar?")
    }

    @Test(timeout = 30_000)
    fun `export callback while busy shows error without opening OutputStream or dropping busy`() {
        val database = openInMemoryDb()
        seedMinimalData(database, "Clara Souza")
        val registry = CapturingPickerRegistry()
        val blockedUri = Uri.parse("content://com.barberflow.test/busy-export-blocked-05115.json")
        val allowedUri = Uri.parse("content://com.barberflow.test/busy-export-allowed-05115.json")
        val blockedStreamOpened = AtomicBoolean(false)
        val allowedStreamOpened = AtomicBoolean(false)
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            blockedUri,
            Supplier<OutputStream> {
                blockedStreamOpened.set(true)
                ByteArrayOutputStream()
            },
        )
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            allowedUri,
            Supplier<OutputStream> {
                allowedStreamOpened.set(true)
                ByteArrayOutputStream()
            },
        )

        val activity = launchHost(
            makeOperationalContent(
                database = database,
                owner = registryOwner(registry),
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                openTabRequestProvider = { 0 },
                openTabProvider = { null },
            ),
        ).get()
        val execState = ViewModelProvider(activity)[OperationalExecutionViewModel::class.java].state
        shows(activity, "Fazer cópia agora")

        click(activity, "Fazer cópia agora")
        assertEquals(1, registry.createDocumentLaunches)
        val blockedRequest = requireNotNull(registry.pendingCreateRequestCode)
        assertFalse(findBackButton(activity).isEnabled())

        // Janela crítica: busy = true enquanto inFlight = false (antes, launchExportBackup entraria e derrubaria busy no finally).
        execState.onBusyChange(true)
        assertTrue(registry.dispatchResult(blockedRequest, Activity.RESULT_OK, Intent().setData(blockedUri)))
        repeat(5) {
            settle(activity)
            Thread.sleep(20)
        }
        settle(activity)

        assertFalse("export com busy=true não pode abrir OutputStream", blockedStreamOpened.get())
        assertTrue("export com busy=true não pode derrubar busy", execState.busy)
        assertFalse("export com busy=true não pode adquirir inFlight", execState.inFlight.get())
        shows(activity, EXPORT_ERROR_MESSAGE)

        // Liberar busy confirma que filePickerGuard saiu no finally e que o controle positivo exporta normalmente.
        execState.onBusyChange(false)
        settle(activity)
        assertTrue("guarda deve ter sido liberada no finally", findBackButton(activity).isEnabled())

        click(activity, "Fazer cópia agora")
        assertEquals(2, registry.createDocumentLaunches)
        val allowedRequest = requireNotNull(registry.pendingCreateRequestCode)
        assertTrue(registry.dispatchResult(allowedRequest, Activity.RESULT_OK, Intent().setData(allowedUri)))
        awaitCondition(activity, "controle positivo deve abrir OutputStream e concluir exportação") {
            allowedStreamOpened.get() && texts(activity).any { it.contains("Dados exportados no arquivo escolhido.") }
        }
    }

    private companion object {
        const val PORTRAIT_QUALIFIERS = "w360dp-h900dp-xhdpi"
        const val LANDSCAPE_QUALIFIERS = "w900dp-h360dp-land-xhdpi"
    }
}
