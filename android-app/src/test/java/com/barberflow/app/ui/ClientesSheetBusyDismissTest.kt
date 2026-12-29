package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ClientesScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals

class ClientesSheetBusyTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Testes em Robolectric/Compose para K2:
 * a folha de cliente em ClientesScreen não pode ser fechada (voltar, dismiss da folha ou botão "Cancelar")
 * enquanto `host.busy` está ativo, e volta a fechar normalmente ao liberar.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ClientesSheetBusyDismissTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<ClientesSheetBusyTestActivity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        clientesNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        clientesNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ClientesSheetBusyTestActivity.contentProvider = null
        db.close()
    }

    private fun sampleData(): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = listOf(ClientEntity("c1", "Maria", "34991234567")),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun launch(content: @Composable () -> Unit): ClientesSheetBusyTestActivity {
        ClientesSheetBusyTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(ClientesSheetBusyTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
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
    private fun roots(activity: ClientesSheetBusyTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: ClientesSheetBusyTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedTexts(activity: ClientesSheetBusyTestActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }

    private fun ClientesSheetBusyTestActivity.showsUnmerged(vararg expected: String) {
        var on = unmergedTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = unmergedTexts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na árvore sem mesclar; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ClientesSheetBusyTestActivity.clickLinha(name: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it == name || it.startsWith("$name, ")
                }
        } ?: error("nenhuma linha de cliente '$name' na tela; tem: ${unmergedTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "a linha '$name' recusou o toque" }
        settle()
    }

    private fun ClientesSheetBusyTestActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ClientesSheetBusyTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun ClientesSheetBusyTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    private fun ClientesSheetBusyTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    /** Altura do botão na janela da folha: a folha que desliza para fora (o defeito) muda este número, mesmo com o texto ainda montado. */
    private fun ClientesSheetBusyTestActivity.topOf(label: String): Float =
        roots(this).asReversed().flatMap { it.walk().toList() }
            .first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } }
            .boundsInWindow.top

    @Test
    fun `K2 ClientesScreen edit sheet ignores back and sheet dismiss after becoming busy and closes when idle`() {
        val data = sampleData()
        var busy by mutableStateOf(false)

        val activity = launch {
            ClientesScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        activity.shows("Novo cliente")
        activity.showsUnmerged("Maria")
        activity.clickLinha("Maria")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente", "Cancelar")

        // Simula início do salvamento depois da folha já aberta (valida rememberUpdatedState(host.busy)).
        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("botão Salvar cliente precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Salvar cliente"))
        assertTrue("botão Cancelar precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Cancelar"))

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto enquanto busy = true", sheetDialog)

        // Voltar não pode fechar enquanto busy = true.
        repeat(5) { settle() }
        val topBeforeBack = activity.topOf("Salvar cliente")
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals("a folha não pode deslizar para fora no voltar enquanto salva", topBeforeBack, activity.topOf("Salvar cliente"), 1f)
        assertTrue("folha não pode fechar no voltar enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Editar cliente", "Salvar cliente")

        // Dismiss da folha (arrastar/scrim) também precisa ser barrado pelo confirmValueChange enquanto busy = true.
        roots(activity).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue("folha não pode fechar no dismiss enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Editar cliente", "Salvar cliente")

        // Ao terminar o salvamento (busy = false), voltar volta a fechar a folha normalmente.
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("botão Cancelar precisa habilitar quando busy = false", activity.isDisabled("Cancelar"))
        val activeDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet ainda aberto ao liberar busy", activeDialog)
        activeDialog!!.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar a folha quando busy = false") {
            texts(activity).none { it == "Editar cliente" }
        }
        activity.doesNotShow("Editar cliente", "Salvar cliente")
    }

    @Test
    fun `K2 ClientesScreen new client sheet blocks dismiss while busy and closes via Cancelar when idle`() {
        val data = sampleData()
        var busy by mutableStateOf(false)

        val activity = launch {
            ClientesScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        activity.shows("Novo cliente")
        activity.showsUnmerged("Maria")
        activity.click("Novo cliente")
        activity.shows("Adicionar cliente", "Cancelar")

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("botão Adicionar cliente precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Adicionar cliente"))
        assertTrue("botão Cancelar precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Cancelar"))

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto enquanto busy = true", sheetDialog)

        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(sheetDialog.isShowing)
        activity.shows("Adicionar cliente", "Cancelar")

        roots(activity).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue(sheetDialog.isShowing)
        activity.shows("Adicionar cliente", "Cancelar")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("botão Cancelar precisa habilitar quando busy = false", activity.isDisabled("Cancelar"))
        activity.click("Cancelar")
        awaitCondition("Cancelar deve fechar a folha quando busy = false") {
            texts(activity).none { it == "Adicionar cliente" }
        }
        activity.doesNotShow("Adicionar cliente", "Cancelar")
    }

    @Test
    fun `ClientesScreen refuses saving deleted client without resurrecting it and shows assertive error`() {
        val data = sampleData()
        val expectedError = "Este cliente foi apagado. Feche e confira a lista."
        var busy by mutableStateOf(false)

        val activity = launch {
            val scope = rememberCoroutineScope()
            val execute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            ClientesScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = execute,
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        // O cliente aparece na lista carregada, mas já não existe no banco de dados.
        activity.showsUnmerged("Maria")
        activity.clickLinha("Maria")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")

        activity.click("Salvar cliente")
        activity.shows(expectedError)
        val errorNode = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(expectedError) }
                }
        }
        assertNotNull("esperava erro com liveRegion=Assertive", errorNode)
        assertNull("cliente apagado não pode ser ressuscitado no banco", runBlocking { db.dao().client("c1") })
    }
}
