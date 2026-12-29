package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.DUPLICATE_PROFESSIONAL_NAME_MESSAGE
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.canDismissBarbeariaSheet
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class BarbeariaSheetBusyTestActivity : ComponentActivity() {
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
 * Testes em Robolectric/Compose para as folhas de serviço e novo profissional da Barbearia:
 * enquanto `host.busy` está ativo, voltar, dismiss da folha e "Cancelar" não podem esconder a folha.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaSheetBusyDismissTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<BarbeariaSheetBusyTestActivity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        barbeariaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        ShadowChoreographer.setPaused(false)
        barbeariaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        BarbeariaSheetBusyTestActivity.contentProvider = null
        db.close()
    }

    private fun sampleData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun launch(content: @Composable () -> Unit): BarbeariaSheetBusyTestActivity {
        BarbeariaSheetBusyTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(BarbeariaSheetBusyTestActivity::class.java).setup()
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
    private fun roots(activity: BarbeariaSheetBusyTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: BarbeariaSheetBusyTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun BarbeariaSheetBusyTestActivity.shows(vararg expected: String) {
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

    private fun BarbeariaSheetBusyTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun BarbeariaSheetBusyTestActivity.findButton(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")

    private fun BarbeariaSheetBusyTestActivity.isDisabled(label: String): Boolean =
        findButton(label).config.contains(SemanticsProperties.Disabled)

    private fun BarbeariaSheetBusyTestActivity.tap(label: String) {
        val node = findButton(label)
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
    }

    private fun BarbeariaSheetBusyTestActivity.tapOutsideSheet() {
        val scrim = roots(this).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
    }

    /** Sem isto o Robolectric roda a descida inteira num idle só, e não existe "enquanto a folha desce". */
    private fun umQuadroPorVez() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    private fun advance(millis: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
        flushPendingLayout()
    }

    private fun BarbeariaSheetBusyTestActivity.click(label: String) {
        tap(label)
        settle()
    }

    private fun BarbeariaSheetBusyTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        } ?: error("nenhum botão com descrição '$description' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun BarbeariaSheetBusyTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    /** Altura do botão na janela da folha: quem desliza a folha para fora (o defeito) muda este número, mesmo com o texto ainda montado. */
    private fun BarbeariaSheetBusyTestActivity.topOf(label: String): Float = findButton(label).boundsInWindow.top

    private fun BarbeariaSheetBusyTestActivity.assertStayedAt(top: Float, label: String, action: String) {
        repeat(5) { settle() }
        assertEquals("a folha não pode deslizar para fora no $action enquanto salva", top, topOf(label), 1f)
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen service sheet ignores back, sheet dismiss and Cancelar after becoming busy and closes when idle`() {
        val data = sampleData()
        var busy by mutableStateOf(false)

        val activity = launch {
            BarbeariaScreen(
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

        activity.shows("Serviços", "Corte", "Equipe", "Rafael")
        activity.click("Corte")
        activity.shows("Editar serviço", "Salvar serviço", "Cancelar")

        // Simula início do salvamento depois da folha já aberta (valida rememberUpdatedState(host.busy)).
        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("botão Salvar serviço precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Salvar serviço"))
        assertTrue("botão Cancelar precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Cancelar"))

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto enquanto busy = true", sheetDialog)
        repeat(5) { settle() }
        val topBeforeDismiss = activity.topOf("Salvar serviço")

        // Voltar não pode fechar enquanto busy = true.
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de serviço não pode fechar no voltar enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Editar serviço", "Salvar serviço")
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "voltar")

        // Dismiss da folha (arrastar/scrim) também precisa ser barrado pelo confirmValueChange enquanto busy = true.
        roots(activity).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue("folha de serviço não pode fechar no dismiss enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Editar serviço", "Salvar serviço")
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "arrastar")

        // Mesmo via ação direta de acessibilidade, Cancelar não pode fechar enquanto busy = true.
        activity.findButton("Cancelar").config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertTrue("Cancelar não pode fechar folha de serviço enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Editar serviço", "Salvar serviço")

        // Ao terminar o salvamento (busy = false), voltar volta a fechar a folha normalmente.
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("botão Cancelar precisa habilitar quando busy = false", activity.isDisabled("Cancelar"))

        // Salvar e voltar quase juntos: a gravação começa com a folha já deslizando, e ela tem de voltar para o lugar.
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        busy = true
        Snapshot.sendApplyNotifications()
        repeat(12) { settle() }
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "voltar junto com o salvar")
        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val activeDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet ainda aberto ao liberar busy", activeDialog)
        activeDialog!!.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar a folha de serviço quando busy = false") {
            texts(activity).none { it == "Editar serviço" }
        }
        activity.doesNotShow("Editar serviço", "Salvar serviço")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen new professional sheet ignores back, sheet dismiss and Cancelar after becoming busy and closes when idle`() {
        val data = sampleData()
        var busy by mutableStateOf(false)

        val activity = launch {
            BarbeariaScreen(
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

        activity.shows("Serviços", "Equipe", "Rafael")
        activity.clickByContentDescription("Adicionar profissional")
        activity.shows("Novo profissional", "Adicionar profissional", "Cancelar")

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("botão Adicionar profissional precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Adicionar profissional"))
        assertTrue("botão Cancelar precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Cancelar"))

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto enquanto busy = true", sheetDialog)
        repeat(5) { settle() }
        val topBeforeDismiss = activity.topOf("Adicionar profissional")

        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de novo profissional não pode fechar no voltar enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.assertStayedAt(topBeforeDismiss, "Adicionar profissional", "voltar")

        roots(activity).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue("folha de novo profissional não pode fechar no dismiss enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.assertStayedAt(topBeforeDismiss, "Adicionar profissional", "arrastar")

        activity.findButton("Cancelar").config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertTrue("Cancelar não pode fechar folha de novo profissional enquanto busy = true", sheetDialog.isShowing)
        activity.shows("Novo profissional", "Adicionar profissional")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("botão Cancelar precisa habilitar quando busy = false", activity.isDisabled("Cancelar"))
        activity.click("Cancelar")
        awaitCondition("Cancelar deve fechar a folha de novo profissional quando busy = false") {
            texts(activity).none { it == "Novo profissional" }
        }
        activity.doesNotShow("Novo profissional", "Adicionar profissional")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen service sheet returns to screen when tapping outside and saving while it slides down`() {
        val data = AppData(
            services = listOf(ServiceEntity("s-barba", "Barba completa", 30, 4_000L, active = true)),
            professionals = listOf(ProfessionalEntity("p-bruno", "Bruno", active = true)),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        var busy by mutableStateOf(false)
        val releaseSave = CompletableDeferred<Unit>()
        val expectedError = "Este serviço foi apagado. Feche e confira a lista."

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            BarbeariaScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = { block ->
                        runExecute {
                            releaseSave.await()
                            block()
                        }
                    },
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        activity.shows("Serviços", "Barba completa")
        activity.click("Barba completa")
        activity.shows("Editar serviço", "Salvar serviço", "Cancelar")

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava folha de serviço aberta", sheetDialog)
        repeat(5) { settle() }
        val topBeforeDismiss = activity.topOf("Salvar serviço")
        umQuadroPorVez()

        // Toca fora da folha e, enquanto ela desce, toca em Salvar serviço.
        activity.tapOutsideSheet()
        repeat(4) { advance(20) }
        assertTrue("esperava a folha já descendo antes do toque em Salvar", activity.topOf("Salvar serviço") > topBeforeDismiss)
        activity.tap("Salvar serviço")
        advance(20)
        assertTrue("salvar precisa marcar busy = true", busy)

        // Mesmo depois do tempo inteiro da descida, a folha tem de voltar para a tela em vez de ficar invisível.
        repeat(12) { settle() }
        assertTrue("folha não pode fechar enquanto grava", sheetDialog!!.isShowing)
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "tocar fora e salvar na descida")

        // A gravação falha (serviço não está no banco): o erro aparece com a folha no lugar.
        releaseSave.complete(Unit)
        awaitCondition("gravação precisa terminar") { !busy }
        activity.shows("Editar serviço", expectedError)
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "erro após tocar fora e salvar")

        // Com o app livre depois do erro, tocar fora volta a fechar normalmente.
        activity.tapOutsideSheet()
        awaitCondition("tocar fora deve fechar a folha depois do erro") {
            texts(activity).none { it == "Editar serviço" }
        }
        activity.doesNotShow("Editar serviço", "Salvar serviço")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen service sheet returns to screen when back and save race and save fails before hide finishes`() {
        val data = AppData(
            services = listOf(ServiceEntity("s-sobrancelha", "Sobrancelha", 20, 2_500L, active = true)),
            professionals = listOf(ProfessionalEntity("p-lucas", "Lucas", active = true)),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        var busy by mutableStateOf(false)
        val releaseSave = CompletableDeferred<Unit>()
        val expectedError = "Este serviço foi apagado. Feche e confira a lista."

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            BarbeariaScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = { block ->
                        runExecute {
                            releaseSave.await()
                            block()
                        }
                    },
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        activity.shows("Serviços", "Sobrancelha")
        activity.click("Sobrancelha")
        activity.shows("Editar serviço", "Salvar serviço", "Cancelar")

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava folha de serviço aberta", sheetDialog)
        repeat(5) { settle() }
        val topBeforeDismiss = activity.topOf("Salvar serviço")
        umQuadroPorVez()

        // Aperta Voltar e, com a folha descendo, toca em Salvar; a gravação falha ANTES de a descida acabar.
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        repeat(4) { advance(20) }
        assertTrue("esperava a folha já descendo antes do toque em Salvar", activity.topOf("Salvar serviço") > topBeforeDismiss)
        activity.tap("Salvar serviço")
        Snapshot.sendApplyNotifications()
        var waitBusyFrame = 0
        while (!activity.isDisabled("Salvar serviço") && waitBusyFrame++ < 5) {
            advance(20)
        }
        assertTrue("salvar precisa marcar busy = true durante a descida", busy)
        assertTrue("folha precisa recompor com busy = true durante a descida", activity.isDisabled("Salvar serviço"))
        assertTrue("folha ainda precisa estar aberta antes de liberar a gravação", sheetDialog.isShowing)

        // Libera a gravação para falhar sem avançar o relógio da animação: busy volta a false antes de hide() terminar.
        releaseSave.complete(Unit)
        var tries = 0
        while (busy && tries++ < 80) {
            Thread.sleep(25)
            shadowOf(Looper.getMainLooper()).idle()
            flushPendingLayout()
        }
        assertFalse("gravação precisa ter falhado antes de a descida acabar", busy)
        advance(20)

        // Deixa toda animação terminar: a folha tem de voltar ao lugar exibindo o erro, e não fechar.
        repeat(12) { settle() }
        assertTrue("folha precisa continuar aberta para mostrar o erro", sheetDialog.isShowing)
        activity.shows("Editar serviço", expectedError)
        activity.assertStayedAt(topBeforeDismiss, "Salvar serviço", "voltar com gravação que falha na descida")

        // Depois de ver o erro, apertar Voltar de novo fecha a folha normalmente.
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar a folha depois do erro") {
            texts(activity).none { it == "Editar serviço" }
        }
        activity.doesNotShow("Editar serviço", "Salvar serviço")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen new professional sheet returns to screen when back and save race and save fails before hide finishes`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s-corte-dup", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("p-dup", "Carlos", active = true))
        }
        val data = AppData(
            services = listOf(ServiceEntity("s-corte-dup", "Corte", 30, 3_500L, active = true)),
            professionals = listOf(ProfessionalEntity("p-lucas", "Lucas", active = true)),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        var busy by mutableStateOf(false)
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            BarbeariaScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = { block ->
                        runExecute {
                            releaseSave.await()
                            block()
                        }
                    },
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        activity.shows("Serviços", "Equipe", "Lucas")
        activity.clickByContentDescription("Adicionar profissional")
        activity.shows("Novo profissional", "Adicionar profissional", "Cancelar")

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava folha de novo profissional aberta", sheetDialog)
        repeat(5) { settle() }
        val topBeforeDismiss = activity.topOf("Adicionar profissional")
        umQuadroPorVez()

        // Com o nome ainda em branco, Voltar inicia hide(). Durante a descida, preenche um nome que só existe no banco
        // (recompondo BarbeariaScreenContent) e toca em Adicionar profissional para falhar dentro da folha antes de hide() acabar.
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        repeat(4) { advance(20) }
        assertTrue("esperava a folha já descendo antes de preencher e salvar", activity.topOf("Adicionar profissional") > topBeforeDismiss)
        val nameField = roots(activity).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText)
        } ?: error("esperava campo Nome do profissional")
        val setTextOk = nameField.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Carlos"))
        assertTrue("esperava conseguir digitar no campo Nome do profissional", setTextOk)
        Snapshot.sendApplyNotifications()
        advance(20)
        activity.tap("Adicionar profissional")
        Snapshot.sendApplyNotifications()
        var waitBusyFrame = 0
        while (!activity.isDisabled("Adicionar profissional") && waitBusyFrame++ < 5) {
            advance(20)
        }
        assertTrue("adicionar profissional precisa marcar busy = true durante a descida", busy)
        assertTrue("botão Adicionar profissional precisa desabilitar enquanto busy = true", activity.isDisabled("Adicionar profissional"))
        assertTrue("folha ainda precisa estar aberta antes de liberar a falha", sheetDialog.isShowing)

        // Libera a gravação para falhar com nome duplicado no banco sem avançar o relógio da animação: busy volta a false antes de hide() terminar.
        releaseSave.complete(Unit)
        var tries = 0
        while (busy && tries++ < 80) {
            Thread.sleep(25)
            shadowOf(Looper.getMainLooper()).idle()
            flushPendingLayout()
        }
        assertFalse("gravação precisa ter falhado antes de a descida acabar", busy)
        advance(20)

        // Deixa toda animação terminar: a folha tem de voltar ao lugar exibindo o erro, e não fechar.
        repeat(12) { settle() }
        assertTrue("folha precisa continuar aberta para mostrar o erro", sheetDialog.isShowing)
        activity.shows("Novo profissional", DUPLICATE_PROFESSIONAL_NAME_MESSAGE)
        activity.assertStayedAt(topBeforeDismiss, "Adicionar profissional", "voltar com falha ao adicionar profissional na descida")

        // Como há texto digitado, Voltar após o erro pede confirmação e "Sair sem salvar" fecha normalmente.
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        activity.click("Sair sem salvar")
        awaitCondition("sair sem salvar deve fechar a folha de novo profissional") {
            texts(activity).none { it == "Novo profissional" }
        }
        activity.doesNotShow("Novo profissional", "Adicionar profissional")
    }

    @Test(timeout = 30_000)
    fun `canDismissBarbeariaSheet blocks closing while busy and allows when idle`() {
        assertFalse(canDismissBarbeariaSheet(busy = true))
        assertTrue(canDismissBarbeariaSheet(busy = false))
    }

    @Test(timeout = 30_000)
    fun `ProfessionalDetailView blocks header and system back while busy inside AppShell and shows Desativar profissional dialog`() {
        val startsAt = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val futureAppointment = AppointmentEntity("a1", "c1", "p1", "s1", startsAt, startsAt + 1_800_000L, "CONFIRMED")
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().insertAppointment(futureAppointment)
        }
        val data = sampleData().copy(appointments = listOf(futureAppointment))
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        val releaseCheck = CompletableDeferred<Unit>()
        val expectedDialogMsg =
            "Rafael tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                runExecute {
                                    releaseCheck.await()
                                    block()
                                }
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                    else -> Text("Aba Hoje stub")
                }
            }
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")

        // Dispara checagem de conflito e mantém host.busy = true.
        activity.click("Aceita novas reservas")
        awaitCondition("esperava host.busy = true") { busy }

        val backButton = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Voltar" }
        }
        assertNotNull("esperava botão Voltar no cabeçalho do profissional", backButton)
        assertTrue("botão Voltar precisa ficar desabilitado enquanto host.busy", backButton!!.config.contains(SemanticsProperties.Disabled))
        backButton.config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Aceita novas reservas")
        activity.doesNotShow("Aba Hoje stub")

        // Voltar do sistema também é absorvido (não fecha o detalhe nem cai para AppShell/Hoje).
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Aceita novas reservas")
        activity.doesNotShow("Aba Hoje stub")

        releaseCheck.complete(Unit)
        activity.shows("Desativar profissional?", expectedDialogMsg, "Desativar", "Cancelar")
    }

    @Test(timeout = 30_000)
    fun `ProfessionalDetailView blocks back while saving services and preserves back during Salvar nome inside AppShell`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
        }
        val data = sampleData()
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var releaseSave = CompletableDeferred<Unit>()

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                val gate = releaseSave
                                runExecute {
                                    gate.await()
                                    block()
                                }
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                    else -> Text("Aba Hoje stub")
                }
            }
        }

        fun findBackButton(): SemanticsNode =
            roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Voltar" }
            } ?: error("esperava botão Voltar no cabeçalho do profissional")

        fun setProfessionalName(value: String) {
            val field = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.SetText)
            } ?: error("esperava campo Nome do profissional")
            field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value))
            settle()
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Nome do profissional", "Salvar nome", "Salvar serviços")

        // 1) Salvando serviços (com alteração pendente): Voltar do cabeçalho fica desabilitado e BackHandler absorve o voltar do sistema.
        activity.click("Corte")
        activity.click("Salvar serviços")
        awaitCondition("esperava host.busy = true ao salvar serviços") { busy }

        val backWhileSavingServices = findBackButton()
        assertTrue(
            "botão Voltar precisa ficar desabilitado enquanto host.busy ao salvar serviços",
            backWhileSavingServices.config.contains(SemanticsProperties.Disabled),
        )
        backWhileSavingServices.config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Salvar serviços")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Salvar serviços")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        val servicesGate = releaseSave
        releaseSave = CompletableDeferred()
        servicesGate.complete(Unit)
        awaitCondition("esperava host.busy = false após salvar serviços") { !busy }
        assertFalse(
            "botão Voltar precisa reabilitar após salvar serviços",
            findBackButton().config.contains(SemanticsProperties.Disabled),
        )

        // 2) Salvando nome (contrato c2a2a78de): Voltar e BackHandler seguem funcionando durante host.busy.
        setProfessionalName("Rafael Lima")
        activity.click("Salvar nome")
        awaitCondition("esperava host.busy = true ao salvar nome") { busy }
        assertFalse(
            "botão Voltar precisa seguir habilitado durante Salvar nome",
            findBackButton().config.contains(SemanticsProperties.Disabled),
        )

        setProfessionalName("Rafael Lima Jr")
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        setProfessionalName("Rafael Lima")
        activity.onBackPressedDispatcher.onBackPressed()
        awaitCondition("BackHandler deve fechar detalhe durante Salvar nome quando não há alteração extra") {
            texts(activity).any { it == "Equipe" }
        }
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Serviços", "Equipe")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir Salvar nome") { !busy }
        assertEquals("Rafael Lima", runBlocking { db.dao().professional("p1")?.name })
    }
}
