package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.novoAgendamentoBackTarget
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class NovoAgendamentoBusyTestActivity : ComponentActivity() {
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
 * Testes em Robolectric/Compose para NovoAgendamentoScreen e OperationalApp durante `host.busy`:
 * - X desabilitado e voltar bloqueado enquanto salva;
 * - onBack só navega enquanto o destino ainda é NovoAgendamento (não pula para Hoje);
 * - busy sempre volta a falso após exceção no banco, liberando saída e novo salvamento.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class NovoAgendamentoBusyBackTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<NovoAgendamentoBusyTestActivity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean("completed", true).commit()
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        NovoAgendamentoBusyTestActivity.contentProvider = null
        db.close()
    }

    private fun sampleData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = listOf(ClientEntity("c1", "Maria", "34991234567")),
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun launch(content: @Composable () -> Unit): NovoAgendamentoBusyTestActivity {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        NovoAgendamentoBusyTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(NovoAgendamentoBusyTestActivity::class.java).setup()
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
    private fun roots(activity: NovoAgendamentoBusyTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: NovoAgendamentoBusyTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun NovoAgendamentoBusyTestActivity.shows(vararg expected: String) {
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

    private fun NovoAgendamentoBusyTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun NovoAgendamentoBusyTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun findCloseButton(activity: NovoAgendamentoBusyTestActivity): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Fechar")
                }
        } ?: error("nenhum botão 'Fechar' encontrado na tela; tem: ${texts(activity)}")

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    @Test
    fun `NovoAgendamentoScreen disables close X, blocks system back while busy and guards duplicate onBack`() {
        val data = sampleData()
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(
            AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento()),
        )
        val guardedOnBack: () -> Unit = { novoAgendamentoBackTarget(nav)?.let { nav = it } }

        val activity = launch {
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (val dest = nav.destination) {
                    is Destination.NovoAgendamento -> NovoAgendamentoScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = {},
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                        args = dest,
                        onBack = guardedOnBack,
                    )
                    is Destination.Tab -> Text("Aba:${dest.tab.name}")
                    else -> Text(dest.toString())
                }
            }
        }

        activity.shows("Novo agendamento")
        assertFalse("botão Fechar deve começar habilitado", findCloseButton(activity).config.contains(SemanticsProperties.Disabled))

        // Durante host.busy: X desabilitado (inclusive via semântica) e voltar do sistema engolido.
        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        val disabledClose = findCloseButton(activity)
        assertTrue("botão Fechar precisa ficar desabilitado enquanto busy = true", disabledClose.config.contains(SemanticsProperties.Disabled))
        disabledClose.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        assertTrue("clicar em Fechar não pode sair enquanto busy = true", nav.destination is Destination.NovoAgendamento)

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("voltar do sistema não pode sair de NovoAgendamento enquanto busy = true", nav.destination is Destination.NovoAgendamento)
        activity.shows("Novo agendamento")

        // No sucesso do salvamento (ainda com busy = true), onBack volta para a Agenda; uma segunda chamada não pode jogar para Hoje.
        guardedOnBack()
        Snapshot.sendApplyNotifications()
        settle()
        assertEquals(Destination.Tab(MainTab.AGENDA), nav.destination)
        activity.shows("Aba:AGENDA")

        guardedOnBack()
        Snapshot.sendApplyNotifications()
        settle()
        assertEquals("segunda chamada de onBack não pode sair da Agenda para Hoje", Destination.Tab(MainTab.AGENDA), nav.destination)
        activity.shows("Aba:AGENDA")

        // Ao reabrir NovoAgendamento com busy = false, X e voltar voltam a funcionar normalmente.
        nav = nav.navigate(Destination.NovoAgendamento())
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        activity.shows("Novo agendamento")
        assertFalse("botão Fechar precisa reabilitar quando busy = false", findCloseButton(activity).config.contains(SemanticsProperties.Disabled))

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.AGENDA), nav.destination)
        activity.shows("Aba:AGENDA")
    }

    @Test
    fun `OperationalApp NovoAgendamento resets busy after database exception and returns to Agenda on success`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
        }
        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento())

        // 1) Exceção durante o salvamento: mostra erro, volta busy para falso e libera X e voltar (dono não fica preso).
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_appt_insert BEFORE INSERT ON appointments BEGIN SELECT RAISE(ABORT, 'forced'); END",
        )
        val failActivity = launch {
            OperationalApp(db = db, initialState = initialInBooking)
        }
        failActivity.shows("Novo agendamento", "Maria", "10:00", "Confirmar agendamento")
        failActivity.click("Maria")
        failActivity.click("10:00")
        failActivity.click("Confirmar agendamento")
        failActivity.shows("Não foi possível salvar. Seus dados anteriores foram preservados.", "Novo agendamento")
        settle()
        assertFalse(
            "botão Fechar não pode ficar preso desabilitado após exceção no salvamento",
            findCloseButton(failActivity).config.contains(SemanticsProperties.Disabled),
        )
        failActivity.onBackPressedDispatcher.onBackPressed()
        settle()
        failActivity.shows("Dia", "Semana")
        // "Novo agendamento" também é o botão flutuante da Agenda: a tela se reconhece pelo botão de confirmar.
        failActivity.doesNotShow("Confirmar agendamento")

        // 2) Sem falha: salvar devolve o dono para a Agenda (não para Hoje) com a faixa de sucesso.
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_appt_insert")
        val okActivity = launch {
            OperationalApp(db = db, initialState = initialInBooking)
        }
        okActivity.shows("Novo agendamento", "Maria", "10:00", "Confirmar agendamento")
        okActivity.click("Maria")
        okActivity.click("10:00")
        okActivity.click("Confirmar agendamento")
        okActivity.shows("Agendamento salvo.", "Dia", "Semana")
        okActivity.doesNotShow("Confirmar agendamento")
        val saved = awaitDb({ db.dao().appointments().first() }, { it.size == 1 })
        assertEquals(1, saved.size)
        assertEquals("c1", saved.single().clientId)
    }
}
