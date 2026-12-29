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
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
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
import com.barberflow.app.update.UpdateRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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

    private class QueryGate(
        val match: (String) -> Boolean,
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1),
    )

    private class QueryHold {
        private val activeGate = AtomicReference<QueryGate?>(null)
        private val allGates = CopyOnWriteArrayList<QueryGate>()

        private fun arm(match: (String) -> Boolean): QueryGate {
            val gate = QueryGate(match)
            allGates.add(gate)
            activeGate.getAndSet(gate)?.release?.countDown()
            return gate
        }

        fun armWrite(table: String): QueryGate {
            val tableRegex = Regex("\\b${Regex.escape(table)}\\b", RegexOption.IGNORE_CASE)
            return arm { sql ->
                val normalized = sql.trimStart()
                (normalized.startsWith("INSERT", ignoreCase = true) ||
                    normalized.startsWith("UPDATE", ignoreCase = true)) &&
                    tableRegex.containsMatchIn(normalized)
            }
        }

        fun armInsert(table: String): QueryGate {
            val tableRegex = Regex("\\b${Regex.escape(table)}\\b", RegexOption.IGNORE_CASE)
            return arm { sql ->
                val normalized = sql.trimStart()
                normalized.startsWith("INSERT", ignoreCase = true) &&
                    tableRegex.containsMatchIn(normalized)
            }
        }

        fun onQuery(sql: String) {
            if (Looper.myLooper() == Looper.getMainLooper()) return
            val gate = activeGate.get() ?: return
            if (gate.match(sql) && activeGate.compareAndSet(gate, null)) {
                gate.entered.countDown()
                gate.release.segura()
            }
        }

        fun awaitEntered(gate: QueryGate, message: String) {
            assertTrue(message, gate.entered.await(10, TimeUnit.SECONDS))
        }

        fun release(gate: QueryGate) {
            activeGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeGate.set(null)
            allGates.forEach { it.release.countDown() }
        }
    }

    private lateinit var db: AppDatabase
    private var controller: ActivityController<out ComponentActivity>? = null
    private val activeHolds = CopyOnWriteArrayList<QueryHold>()
    private val openedLocalDbs = CopyOnWriteArrayList<AppDatabase>()

    private fun openQueryControlledDb(hold: QueryHold): AppDatabase {
        activeHolds.add(hold)
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ -> hold.onQuery(sql) },
                Executor { it.run() },
            )
            .build()
            .also {
                it.openHelper.writableDatabase
                openedLocalDbs.add(it)
            }
    }

    private fun closeQueryControlledDb(dbLocal: AppDatabase, hold: QueryHold) {
        hold.releaseAll()
        activeHolds.remove(hold)
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        NovoAgendamentoBusyTestActivity.contentProvider = null
        if (openedLocalDbs.remove(dbLocal)) {
            dbLocal.close()
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean("completed", true).commit()
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        activeHolds.forEach { it.releaseAll() }
        activeHolds.clear()
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        NovoAgendamentoBusyTestActivity.contentProvider = null
        val pending = openedLocalDbs.toList()
        openedLocalDbs.clear()
        pending.forEach { it.close() }
        db.close()
        confereTrava()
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

    private fun ComponentActivity.showsUnmerged(vararg expected: String) {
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

    private fun ComponentActivity.shows(vararg expected: String) {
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

    private fun ComponentActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun ComponentActivity.showsInDescription(vararg expected: String) {
        var descs = roots(this).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        var tries = 0
        while (expected.any { text -> descs.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            descs = roots(this).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        }
        for (text in expected) {
            assertTrue("esperava '$text' na descrição semântica; tem: $descs", descs.any { it.contains(text) })
        }
    }

    private fun ComponentActivity.clickByDescriptionContaining(fragment: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains(fragment) }
        } ?: error("nenhum botão com descrição contendo '$fragment' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$fragment' recusou o toque" }
        settle()
    }

    private fun ComponentActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun findCloseButton(activity: ComponentActivity): SemanticsNode =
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

    private fun recreateActivity(): NovoAgendamentoBusyTestActivity {
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get() as NovoAgendamentoBusyTestActivity
    }

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        return condition()
    }

    private fun findClickableByText(activity: NovoAgendamentoBusyTestActivity, label: String): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(activity)}")

    private fun findClickableByDescription(activity: NovoAgendamentoBusyTestActivity, description: String): SemanticsNode {
        fun SemanticsNode.isMatch() = config.contains(SemanticsActions.OnClick) &&
            walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        return roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.isMatch() && node.walk().none { it !== node && it.isMatch() }
        } ?: error("nenhum botão com descrição '$description' na tela; tem: ${texts(activity)}")
    }

    private fun NovoAgendamentoBusyTestActivity.setText(label: String, value: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.SetText) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; tem: ${texts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun NovoAgendamentoBusyTestActivity.findTextFieldByLabel(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            // Sem exigir SetText: quando desabilitado o campo perde SetText mas mantém EditableText e o rótulo.
            candidate.config.contains(SemanticsProperties.EditableText) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; tem: ${texts(this)}")

    private fun NovoAgendamentoBusyTestActivity.findSearchField(): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            // Sem exigir SetText: durante a gravação o campo fica desabilitado e perde essa ação.
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts(this)}")

    private fun NovoAgendamentoBusyTestActivity.setSearchQuery(value: String) {
        val ok = findSearchField().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo de busca recusou '$value'" }
        settle()
    }

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen hides provisional robot client with conversation from picker while keeping phone duplicate check`() {
        val realClient = ClientEntity("c-real", "Daniela Rocha", "(34) 99210-4400")
        val provisionalWithChat = ClientEntity(
            id = "c-prov",
            name = "Visitante Zap",
            phone = "(34) 99333-1122",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val provisionalBinding = MessagingBindingEntity(
            conversationId = "wa:prov",
            displayLabel = "Visitante Zap",
            clientId = "c-prov",
            paused = false,
            lastSeenAt = fakeNow,
        )
        val provisionalWithoutChat = ClientEntity(
            id = "c-prov-sem-conv",
            name = "Otávio Mendes",
            phone = "",
            source = "whatsapp",
            nameConfirmed = false,
        )
        runBlocking {
            db.dao().saveClient(realClient)
            db.dao().saveClient(provisionalWithChat)
            db.dao().saveClient(provisionalWithoutChat)
            db.dao().saveMessagingBinding(provisionalBinding)
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
        }

        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento(date = day.toString()))
        val activity = launch { OperationalApp(db = db, initialState = initialInBooking) }
        activity.shows("Novo agendamento", "Daniela Rocha", "Otávio Mendes")
        activity.doesNotShow("Visitante Zap")

        // Nem pela busca o cadastro provisório com conversa pode aparecer para escolha.
        activity.setSearchQuery("Visitante")
        activity.shows("Nenhum cliente encontrado para \"Visitante\".")
        activity.doesNotShow("Visitante Zap")

        // Ao criar cliente rápido, a checagem de telefone repetido continua olhando todos os cadastros, como na aba Clientes.
        check(findClickableByDescription(activity, "Limpar busca").config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        activity.click("Cadastrar novo cliente")
        activity.shows("Salvar cliente")
        activity.setText("Nome do cliente", "Caio Teles")
        activity.setText("Telefone", "(34) 99333-1122")
        activity.click("Salvar cliente")
        activity.shows("Já existe um cliente com esse telefone: Visitante Zap.", "Usar esse cliente", "Salvar mesmo assim")
        activity.click("Cancelar")

        // Quando só existe cadastro provisório com conversa, o seletor se comporta como catálogo vazio (sem busca).
        val onlyProvisional = sampleData().copy(
            clients = listOf(provisionalWithChat),
            messagingBindings = listOf(provisionalBinding),
        )
        val emptyPicker = launch {
            NovoAgendamentoScreen(
                db = db,
                data = onlyProvisional,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                args = Destination.NovoAgendamento(date = day.toString()),
                onBack = {},
            )
        }
        emptyPicker.shows("Nenhum cliente cadastrado ainda.", "Cadastrar novo cliente")
        emptyPicker.doesNotShow("Visitante Zap", "Buscar por nome ou telefone")
    }

    @Test(timeout = 30_000)
    fun `rotating while saving a new appointment or quick client finishes saving without duplicates and reconciles the screen`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(
                    WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60),
                )
            }
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInBooking) }
            activity.shows("Novo agendamento", "Cadastrar novo cliente")

            // 1) Cliente rápido: giro + novo toque salva UMA vez, fecha diálogo e seleciona.
            activity.click("Cadastrar novo cliente")
            activity.shows("Salvar cliente")
            activity.setText("Nome do cliente", "Henrique Prado")
            activity.setText("Telefone", "(34) 99412-8800")

            val rotatedAfterClient: NovoAgendamentoBusyTestActivity
            val clientGate = hold.armWrite("clients")
            try {
                activity.click("Salvar cliente")
                hold.awaitEntered(clientGate, "esperava a gravação do cliente entrar no banco")
                rotatedAfterClient = recreateActivity()
                rotatedAfterClient.click("Salvar cliente")
                settle()
            } finally {
                hold.release(clientGate)
            }
            val savedClients = awaitDb({ dbLocal.dao().clients().first() }, { it.isNotEmpty() })
            assertTrue(
                "diálogo de novo cliente deve fechar após salvar",
                awaitCondition { texts(rotatedAfterClient).none { it == "Salvar cliente" } },
            )
            settle()
            val finalClientsAfterFirst = runBlocking { dbLocal.dao().clients().first() }
            assertEquals(
                "segundo toque após giro não pode criar outro cliente",
                1,
                finalClientsAfterFirst.size,
            )
            assertEquals("Henrique Prado", savedClients.single().name)
            rotatedAfterClient.shows("Henrique Prado", "Trocar")

            // 2) Cliente rápido só com giro: grava no banco, fecha diálogo e seleciona o cliente.
            rotatedAfterClient.click("Trocar")
            rotatedAfterClient.click("Cadastrar novo cliente")
            rotatedAfterClient.shows("Salvar cliente")
            rotatedAfterClient.setText("Nome do cliente", "Mateus Braga")
            rotatedAfterClient.setText("Telefone", "(34) 99512-0001")

            val rotatedClientOnly: NovoAgendamentoBusyTestActivity
            val clientGate2 = hold.armWrite("clients")
            try {
                rotatedAfterClient.click("Salvar cliente")
                hold.awaitEntered(
                    clientGate2,
                    "esperava a gravação do segundo cliente entrar no banco",
                )
                rotatedClientOnly = recreateActivity()
            } finally {
                hold.release(clientGate2)
            }
            val twoClients = awaitDb({ dbLocal.dao().clients().first() }, { it.size == 2 })
            assertTrue(twoClients.any { it.name == "Mateus Braga" })
            rotatedClientOnly.shows("Mateus Braga", "Trocar")
            assertTrue(
                "diálogo de novo cliente deve fechar sozinho após girar",
                awaitCondition { texts(rotatedClientOnly).none { it == "Salvar cliente" } },
            )

            // 3) Reservar agendamento só com giro: conclui no banco e volta para a Agenda.
            rotatedClientOnly.shows("10:00", "Confirmar agendamento")
            rotatedClientOnly.click("10:00")

            val rotatedAfterBook: NovoAgendamentoBusyTestActivity
            val bookGate = hold.armInsert("appointments")
            try {
                rotatedClientOnly.click("Confirmar agendamento")
                hold.awaitEntered(bookGate, "esperava a gravação do agendamento entrar no banco")
                rotatedAfterBook = recreateActivity()
            } finally {
                hold.release(bookGate)
            }
            val firstAppts = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            assertEquals("a gravação do agendamento tem de sobreviver ao giro", 1, firstAppts.size)
            rotatedAfterBook.shows("Dia", "Semana")
            rotatedAfterBook.showsInDescription("Mateus Braga")
            assertTrue(
                "NovoAgendamentoScreen deve fechar voltando para a Agenda ao salvar",
                awaitCondition { texts(rotatedAfterBook).none { it == "Confirmar agendamento" } },
            )

            // 4) Reservar com giro + novo toque antes do Flow chegar: reutiliza id e grava só 1.
            val henrique = twoClients.first { it.name == "Henrique Prado" }
            val pro = ProfessionalEntity("p1", "Rafael", active = true)
            val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
            val wh = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val apptsFlow = MutableStateFlow(firstAppts)
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(henrique)) },
                appointments = { apptsFlow },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val secondTapActivity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            secondTapActivity.shows("Novo agendamento", "Henrique Prado", "11:00")
            secondTapActivity.click("Henrique Prado")
            secondTapActivity.click("11:00")

            val rotatedSecondTap: NovoAgendamentoBusyTestActivity
            val secondGate = hold.armInsert("appointments")
            try {
                secondTapActivity.click("Confirmar agendamento")
                hold.awaitEntered(
                    secondGate,
                    "esperava a gravação do segundo agendamento entrar no banco",
                )
                rotatedSecondTap = recreateActivity()
                rotatedSecondTap.shows("Confirmar agendamento")
                assertTrue(
                    "Confirmar precisa ficar desabilitado após giro enquanto grava",
                    findClickableByText(rotatedSecondTap, "Confirmar agendamento")
                        .config.contains(SemanticsProperties.Disabled),
                )
            } finally {
                hold.release(secondGate)
            }
            val afterSecondTap = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 2 })
            // Com apptsFlow congelado, simula toque após busy liberar mas antes do Flow chegar.
            assertTrue(
                "Confirmar precisa reabilitar quando a primeira gravação termina",
                awaitCondition {
                    !findClickableByText(rotatedSecondTap, "Confirmar agendamento")
                        .config.contains(SemanticsProperties.Disabled)
                },
            )
            rotatedSecondTap.click("Confirmar agendamento")
            rotatedSecondTap.shows("Agendamento salvo.", "Dia", "Semana")
            settle()
            assertEquals(
                "segundo toque após giro não pode criar agendamento duplicado",
                2,
                runBlocking { dbLocal.dao().appointments().first() }.size,
            )
            assertTrue(afterSecondTap.any { it.clientId == henrique.id })
            rotatedSecondTap.doesNotShow(
                "Horário indisponível. Confira expediente e conflitos.",
                "Confirmar agendamento",
            )
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalApp defers notification openRequests while busy without losing error or navigation`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
        }
        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento(date = day.toString()))

        // 1) Notificação durante gravação que falha: não desmonta a tela no meio; ao terminar, abre o destino sem apagar o erro.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_appt_insert BEFORE INSERT ON appointments BEGIN SELECT RAISE(ABORT, 'forced'); END",
        )
        var openUpdatesRequest by mutableIntStateOf(0)
        val failActivity = launch {
            OperationalApp(
                db = db,
                initialState = initialInBooking,
                openUpdatesRequest = openUpdatesRequest,
            )
        }
        failActivity.shows("Novo agendamento", "Maria", "10:00", "Confirmar agendamento")
        failActivity.click("Maria")
        failActivity.click("10:00")

        val holdFail = CountDownLatch(1)
        val holdingFail = CountDownLatch(1)
        val failBlocker = thread { db.runInTransaction { holdingFail.countDown(); holdFail.segura() } }
        try {
            assertTrue(holdingFail.await(10, TimeUnit.SECONDS))
            failActivity.click("Confirmar agendamento")
            assertTrue("precisa estar ocupado enquanto o banco segura a gravação", findCloseButton(failActivity).config.contains(SemanticsProperties.Disabled))

            openUpdatesRequest += 1
            Snapshot.sendApplyNotifications()
            settle()
            failActivity.shows("Novo agendamento", "Confirmar agendamento")
            failActivity.doesNotShow("Versão do app")
        } finally {
            holdFail.countDown()
            failBlocker.join(10_000)
        }
        failActivity.shows(
            "Atualizações",
            "Versão do app",
            "Não foi possível salvar. Seus dados anteriores foram preservados.",
        )
        failActivity.doesNotShow("Confirmar agendamento")

        // 2) Notificação de aba durante cancelamento em RemarcarSheet: espera terminar a gravação e então navega para Clientes.
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_appt_insert")
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
        }
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val sheetActivity = launch {
            OperationalApp(
                db = db,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)),
                openTabRequest = openTabRequest,
                openTab = openTab,
            )
        }
        sheetActivity.showsInDescription("Maria")
        sheetActivity.clickByDescriptionContaining("Maria")
        sheetActivity.shows("Confirmado", "Cancelar agendamento")
        sheetActivity.click("Cancelar agendamento")
        sheetActivity.shows("Confirmar cancelamento")

        val holdCancel = CountDownLatch(1)
        val holdingCancel = CountDownLatch(1)
        val cancelBlocker = thread { db.runInTransaction { holdingCancel.countDown(); holdCancel.segura() } }
        try {
            assertTrue(holdingCancel.await(10, TimeUnit.SECONDS))
            sheetActivity.click("Confirmar cancelamento")

            openTab = MainTab.CLIENTES
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle()
            sheetActivity.shows("Confirmado", "Cancelar agendamento")
            sheetActivity.doesNotShow("1 CADASTRADO")
        } finally {
            holdCancel.countDown()
            cancelBlocker.join(10_000)
        }
        assertEquals("CANCELLED", awaitDb({ db.dao().appointment("a1")?.status }, { it == "CANCELLED" }))
        sheetActivity.shows("1 CADASTRADO")
        sheetActivity.showsUnmerged("Maria")
    }

    @Test(timeout = 30_000)
    fun `MainActivity notification while busy survives rotation and navigates only once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val originalRebinder = AppStartup.listenerRebinder
        AppStartup.listenerRebinder = { }
        UpdateRuntime.resetForTest()
        val realDb = AppDatabase.open(context)
        try {
            runBlocking {
                realDb.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                realDb.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
                realDb.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                realDb.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                realDb.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            controller = mainController
            settle()
            val activity = mainController.get()
            activity.shows("PREVISTO NO DIA", "Novo agendamento")

            // 1) Aviso de Atualizações chega enquanto uma gravação segura o banco; gira antes de terminar.
            activity.click("Novo agendamento")
            activity.shows("Confirmar agendamento", "Maria", "10:00")
            activity.click("Maria")
            activity.click("10:00")

            val rotatedUpdates: MainActivity
            val holdUpdates = CountDownLatch(1)
            val holdingUpdates = CountDownLatch(1)
            val updatesBlocker = thread { realDb.runInTransaction { holdingUpdates.countDown(); holdUpdates.segura() } }
            try {
                assertTrue(holdingUpdates.await(10, TimeUnit.SECONDS))
                activity.click("Confirmar agendamento")
                assertTrue(
                    "precisa estar ocupado enquanto o banco segura a gravação",
                    findCloseButton(activity).config.contains(SemanticsProperties.Disabled),
                )

                mainController.newIntent(MainActivity.openUpdatesIntent(context))
                settle()
                assertFalse("extra já saiu do intent", MainActivity.wantsOpenUpdates(activity.intent))
                activity.shows("Confirmar agendamento")
                activity.doesNotShow("Versão do app")

                mainController.recreate()
                settle()
                rotatedUpdates = mainController.get()
            } finally {
                holdUpdates.countDown()
                updatesBlocker.join(10_000)
            }
            assertEquals(1, awaitDb({ realDb.dao().appointments().first().size }, { it == 1 }))
            rotatedUpdates.shows("Atualizações", "Versão do app")
            rotatedUpdates.doesNotShow("Confirmar agendamento")

            // Voltando para Instalação e girando de novo, o pedido já atendido não pode reabrir Atualizações.
            rotatedUpdates.onBackPressedDispatcher.onBackPressed()
            settle()
            rotatedUpdates.shows("Para o robô funcionar")
            rotatedUpdates.doesNotShow("Versão do app")
            mainController.recreate()
            settle()
            val rotatedUpdatesAgain = mainController.get()
            rotatedUpdatesAgain.shows("Para o robô funcionar")
            rotatedUpdatesAgain.doesNotShow("Versão do app")

            // 2) Mesmo fluxo para aviso de aba (Clientes) durante gravação + giro antes de terminar.
            rotatedUpdatesAgain.onBackPressedDispatcher.onBackPressed()
            settle()
            rotatedUpdatesAgain.shows("PREVISTO NO DIA", "Novo agendamento")
            rotatedUpdatesAgain.click("Novo agendamento")
            rotatedUpdatesAgain.shows("Confirmar agendamento", "Maria", "11:00")
            rotatedUpdatesAgain.click("Maria")
            rotatedUpdatesAgain.click("11:00")

            val rotatedTab: MainActivity
            val holdTab = CountDownLatch(1)
            val holdingTab = CountDownLatch(1)
            val tabBlocker = thread { realDb.runInTransaction { holdingTab.countDown(); holdTab.segura() } }
            try {
                assertTrue(holdingTab.await(10, TimeUnit.SECONDS))
                rotatedUpdatesAgain.click("Confirmar agendamento")
                assertTrue(
                    "precisa estar ocupado enquanto o banco segura a gravação",
                    findCloseButton(rotatedUpdatesAgain).config.contains(SemanticsProperties.Disabled),
                )

                mainController.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
                settle()
                assertNull("extra de aba já saiu do intent", MainActivity.requestedTab(rotatedUpdatesAgain.intent))
                rotatedUpdatesAgain.shows("Confirmar agendamento")
                rotatedUpdatesAgain.doesNotShow("1 CADASTRADO")

                mainController.recreate()
                settle()
                rotatedTab = mainController.get()
            } finally {
                holdTab.countDown()
                tabBlocker.join(10_000)
            }
            assertEquals(2, awaitDb({ realDb.dao().appointments().first().size }, { it == 2 }))
            rotatedTab.shows("1 CADASTRADO")
            rotatedTab.showsUnmerged("Maria")

            // Trocando para Hoje e girando de novo, o pedido de Clientes não pode disparar uma segunda vez.
            rotatedTab.click("Hoje")
            rotatedTab.shows("PREVISTO NO DIA")
            mainController.recreate()
            settle()
            val rotatedTabAgain = mainController.get()
            rotatedTabAgain.shows("PREVISTO NO DIA")
            rotatedTabAgain.doesNotShow("1 CADASTRADO")

            // Controle: um novo aviso depois do giro volta a abrir Clientes normalmente.
            mainController.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
            settle()
            rotatedTabAgain.shows("1 CADASTRADO")
            rotatedTabAgain.showsUnmerged("Maria")
        } finally {
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            realDb.close()
            UpdateRuntime.resetForTest()
            AppStartup.listenerRebinder = originalRebinder
        }
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen disables Trocar, Limpar busca and Ver todos while busy`() {
        val clients = listOf(
            ClientEntity("c1", "Ana Lima", "34991000001"),
            ClientEntity("c2", "Bruno Alves", "34991000002"),
            ClientEntity("c3", "Carlos Dias", "34991000003"),
            ClientEntity("c4", "Diego Melo", "34991000004"),
            ClientEntity("c5", "Eduardo Reis", "34991000005"),
            ClientEntity("c6", "Felipe Costa", "34991000006"),
            ClientEntity("c7", "Gustavo Prado", "34991000007"),
            ClientEntity("c8", "Maria Silva", "34991000008"),
        )
        val data = sampleData().copy(clients = clients)
        var busy by mutableStateOf(false)

        val activity = launch {
            NovoAgendamentoScreen(
                db = db,
                data = data,
                host = ScreenHost(busy = busy, execute = {}, navigate = {}, onOpenAppointment = {}),
                args = Destination.NovoAgendamento(date = day.toString()),
                onBack = {},
            )
        }
        activity.shows("Novo agendamento", "Ver todos (8)")
        assertFalse("Ver todos começa habilitado", findClickableByText(activity, "Ver todos (8)").config.contains(SemanticsProperties.Disabled))

        // 1) "Ver todos" fica desabilitado e recusa ação enquanto busy = true.
        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        val disabledShowAll = findClickableByText(activity, "Ver todos (8)")
        assertTrue("Ver todos precisa ficar desabilitado enquanto busy = true", disabledShowAll.config.contains(SemanticsProperties.Disabled))
        disabledShowAll.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        activity.shows("Ver todos (8)")

        // 2) "Limpar busca" fica desabilitado e não apaga o termo enquanto busy = true.
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        activity.setSearchQuery("Maria")
        activity.shows("Maria Silva")
        assertFalse("Limpar busca começa habilitado", findClickableByDescription(activity, "Limpar busca").config.contains(SemanticsProperties.Disabled))

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        val disabledClear = findClickableByDescription(activity, "Limpar busca")
        assertTrue("Limpar busca precisa ficar desabilitado enquanto busy = true", disabledClear.config.contains(SemanticsProperties.Disabled))
        disabledClear.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        assertEquals("Maria", activity.findSearchField().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertTrue("a busca precisa ficar desabilitada enquanto busy = true", activity.findSearchField().config.contains(SemanticsProperties.Disabled))

        // 3) "Trocar" do cliente escolhido fica desabilitado e não desmarca enquanto busy = true.
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        activity.click("Maria Silva")
        activity.shows("Maria Silva", "Trocar")
        assertFalse("Trocar começa habilitado", findClickableByText(activity, "Trocar").config.contains(SemanticsProperties.Disabled))

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        val disabledSwap = findClickableByText(activity, "Trocar")
        assertTrue("Trocar precisa ficar desabilitado enquanto busy = true", disabledSwap.config.contains(SemanticsProperties.Disabled))
        disabledSwap.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        activity.shows("Maria Silva", "Trocar")
        activity.doesNotShow("Cadastrar novo cliente")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("Trocar precisa reabilitar quando busy = false", findClickableByText(activity, "Trocar").config.contains(SemanticsProperties.Disabled))
        activity.click("Trocar")
        activity.shows("Cadastrar novo cliente")
    }

    @Test(timeout = 30_000)
    fun `rotating while saving a new appointment keeps Confirmar disabled, prevents changing slot and saves only one`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val client = ClientEntity("c1", "Renato Viana", "34991112233")
            val pro = ProfessionalEntity("p1", "Thiago", active = true)
            val service = ServiceEntity("s1", "Barba", 30, 3_500L, active = true)
            val wh = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(wh)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(emptyList()) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            activity.shows(
                "Novo agendamento",
                "Renato Viana",
                "10:00",
                "11:00",
                "Confirmar agendamento",
            )
            activity.click("Renato Viana")
            activity.click("10:00")

            val rotated: NovoAgendamentoBusyTestActivity
            val gate = hold.armInsert("appointments")
            try {
                activity.click("Confirmar agendamento")
                hold.awaitEntered(gate, "esperava a gravação do agendamento entrar no banco")
                rotated = recreateActivity()
                rotated.shows("Novo agendamento", "Confirmar agendamento", "11:00")

                assertTrue(
                    "Confirmar agendamento precisa continuar desabilitado após giro enquanto grava",
                    findClickableByText(rotated, "Confirmar agendamento")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertTrue(
                    "outro horário precisa ficar desabilitado após giro enquanto a gravação corre",
                    findClickableByText(rotated, "11:00")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertTrue(
                    "botão Fechar precisa continuar desabilitado após giro enquanto grava",
                    findCloseButton(rotated).config.contains(SemanticsProperties.Disabled),
                )

                // Tentar trocar horário e confirmar de novo durante a gravação não muda nem sai.
                findClickableByText(rotated, "11:00").config[SemanticsActions.OnClick]
                    .action!!.invoke()
                settle()
                findClickableByText(rotated, "Confirmar agendamento")
                    .config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                rotated.onBackPressedDispatcher.onBackPressed()
                settle()
                rotated.shows("Novo agendamento", "Confirmar agendamento")
            } finally {
                hold.release(gate)
            }

            val saved = awaitDb({ dbLocal.dao().appointments().first() }, { it.isNotEmpty() })
            rotated.shows("Dia", "Semana")
            rotated.showsInDescription("Renato Viana")
            assertTrue(
                "tela de novo agendamento precisa fechar voltando para a Agenda",
                awaitCondition { texts(rotated).none { it == "Confirmar agendamento" } },
            )
            settle()
            val finalAppts = runBlocking { dbLocal.dao().appointments().first() }
            assertEquals("só um horário pode ser gravado após girar no meio", 1, finalAppts.size)
            val expected10 = LocalDateTime.of(day, LocalTime.of(10, 0))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            assertEquals(
                "o horário original das 10:00 precisa ser o único gravado",
                expected10,
                saved.single().startsAtEpochMs,
            )
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving a new appointment that fails shows error once on recreated screen and releases busy`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val client = ClientEntity("c1", "Lúcio Peixoto", "34992223344")
            val pro = ProfessionalEntity("p1", "Igor", active = true)
            val service = ServiceEntity("s1", "Corte social", 30, 4_000L, active = true)
            val wh = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(wh)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(emptyList()) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_appt_rotate BEFORE INSERT ON appointments " +
                    "BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            activity.shows("Novo agendamento", "Lúcio Peixoto", "10:00", "Confirmar agendamento")
            activity.click("Lúcio Peixoto")
            activity.click("10:00")

            val rotated: NovoAgendamentoBusyTestActivity
            val gate = hold.armInsert("appointments")
            try {
                activity.click("Confirmar agendamento")
                hold.awaitEntered(gate, "esperava a gravação do agendamento entrar no banco")
                rotated = recreateActivity()
                rotated.shows("Novo agendamento", "Confirmar agendamento", "10:00")
                assertTrue(
                    "Confirmar precisa ficar desabilitado após giro enquanto grava",
                    findClickableByText(rotated, "Confirmar agendamento")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertTrue(
                    "botão Fechar precisa ficar desabilitado após giro enquanto grava",
                    findCloseButton(rotated).config.contains(SemanticsProperties.Disabled),
                )
            } finally {
                hold.release(gate)
            }

            val expectedError = "Não foi possível salvar. Seus dados anteriores foram preservados."
            rotated.shows(expectedError, "Novo agendamento", "Confirmar agendamento")
            assertTrue(
                "Confirmar precisa voltar a ficar habilitado após falha durante giro",
                awaitCondition {
                    !findClickableByText(rotated, "Confirmar agendamento")
                        .config.contains(SemanticsProperties.Disabled)
                },
            )
            assertFalse(
                "botão Fechar precisa reabilitar após falha durante giro",
                findCloseButton(rotated).config.contains(SemanticsProperties.Disabled),
            )
            assertTrue(
                "nenhum agendamento pode ter sido gravado",
                runBlocking { dbLocal.dao().appointments().first() }.isEmpty(),
            )

            // O aviso é entregue uma vez: após dispensar e girar de novo, não reaparece.
            rotated.click(expectedError)
            rotated.doesNotShow(expectedError)
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("Novo agendamento", "Confirmar agendamento")
            rotatedAgain.doesNotShow(expectedError)

            // Sem o gatilho de falha, tentar salvar de novo na tela recriada grava e fecha.
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_appt_rotate")
            rotatedAgain.click("Confirmar agendamento")
            val retried = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            assertEquals("c1", retried.single().clientId)
            rotatedAgain.shows("Dia", "Semana")
            rotatedAgain.showsInDescription("Lúcio Peixoto")
        } finally {
            hold.releaseAll()
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_appt_rotate")
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating near midnight in timezone behind Sao Paulo keeps savingAppointmentId and closes screen when save completes`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        val acreZone = ZoneId.of("America/Rio_Branco")
        // 2031-02-12T03:30:00Z = quarta 12/02 00:30 em São Paulo, ainda terça 11/02 22:30 no Acre.
        val acreInstant = Instant.parse("2031-02-12T03:30:00Z").toEpochMilli()
        val tuesday = LocalDate.of(2031, 2, 11)
        val client = ClientEntity("c1", "Fábio Neves", "68991234567")
        val pro = ProfessionalEntity("p1", "Mário", active = true)
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val whTue = WorkingHoursEntity("w-tue", "p1", tuesday.dayOfWeek.value, 20 * 60, 23 * 60 + 30)
        val whWed = WorkingHoursEntity("w-wed", "p1", tuesday.plusDays(1).dayOfWeek.value, 9 * 60, 18 * 60)
        agendaNowEpochMs = { acreInstant }
        try {
            runBlocking {
                dbLocal.dao().saveSettings(BotSettingsEntity(timezone = acreZone.id))
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(whTue)
                dbLocal.dao().saveWorkingHours(whWed)
            }
            // settings e appointments vêm do banco real: primeiro quadro do giro usa fallback SP.
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments() },
                workingHours = { MutableStateFlow(listOf(whTue, whWed)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { dbLocal.dao().settings() },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = tuesday.toString()))
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            activity.shows("Novo agendamento", "Fábio Neves", "23:00", "Confirmar agendamento")
            activity.click("Fábio Neves")
            activity.click("23:00")
            val resumo = "Hoje, 11 de fev · 23:00 às 23:30 · R$ 35"
            activity.shows(resumo)

            // Girar sem gravar nada: o fuso do Acre chega atrasado, dia e hora escolhidos ficam.
            val giradoParado: NovoAgendamentoBusyTestActivity
            val holdZone = CountDownLatch(1)
            val holdingZone = CountDownLatch(1)
            val zoneBlocker = thread {
                dbLocal.runInTransaction { holdingZone.countDown(); holdZone.segura() }
            }
            try {
                assertTrue(holdingZone.await(10, TimeUnit.SECONDS))
                giradoParado = recreateActivity()
                giradoParado.shows("Novo agendamento")
            } finally {
                holdZone.countDown()
                zoneBlocker.join(10_000)
            }
            giradoParado.shows(resumo)

            val rotated: NovoAgendamentoBusyTestActivity
            val gate = hold.armInsert("appointments")
            try {
                giradoParado.click("Confirmar agendamento")
                hold.awaitEntered(gate, "esperava a gravação do agendamento entrar no banco")
                rotated = recreateActivity()
                rotated.shows("Novo agendamento", "Confirmar agendamento")
                assertTrue(
                    "botão Fechar precisa seguir desabilitado após giro perto da meia-noite",
                    findCloseButton(rotated).config.contains(SemanticsProperties.Disabled),
                )
            } finally {
                hold.release(gate)
            }

            val saved = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            val expected23 = LocalDateTime.of(tuesday, LocalTime.of(23, 0))
                .atZone(acreZone)
                .toInstant()
                .toEpochMilli()
            assertEquals(
                "agendamento precisa ser gravado em 11/02 às 23:00 no fuso do Acre",
                expected23,
                saved.single().startsAtEpochMs,
            )
            rotated.shows("Dia", "Semana")
            rotated.showsInDescription("Fábio Neves")
            assertTrue(
                "tela precisa fechar após gravar mesmo com fuso atrás de São Paulo à meia-noite",
                awaitCondition { texts(rotated).none { it == "Confirmar agendamento" } },
            )
        } finally {
            agendaNowEpochMs = { fakeNow }
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `new client dialog keeps name and phone fields read-only while saving and after rotation`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(
                    WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60),
                )
            }
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInBooking) }
            activity.shows("Novo agendamento", "Cadastrar novo cliente")
            activity.click("Cadastrar novo cliente")
            activity.shows("Novo cliente", "Salvar cliente")
            activity.setText("Nome do cliente", "Gerson Teles")
            activity.setText("Telefone", "(34) 99600-1234")
            assertFalse(
                activity.findTextFieldByLabel("Nome do cliente")
                    .config.contains(SemanticsProperties.Disabled),
            )
            assertFalse(
                activity.findTextFieldByLabel("Telefone")
                    .config.contains(SemanticsProperties.Disabled),
            )

            val rotated: NovoAgendamentoBusyTestActivity
            val gate = hold.armWrite("clients")
            try {
                activity.click("Salvar cliente")
                hold.awaitEntered(gate, "esperava a gravação do cliente entrar no banco")

                assertFalse(
                    "campo Nome do cliente segue habilitado (readOnly) durante a gravação",
                    activity.findTextFieldByLabel("Nome do cliente")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertFalse(
                    "campo Telefone segue habilitado (readOnly) durante a gravação",
                    activity.findTextFieldByLabel("Telefone")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertFalse(
                    "campo Nome do cliente não pode aceitar SetText durante a gravação",
                    activity.findTextFieldByLabel("Nome do cliente")
                        .config.contains(SemanticsActions.SetText),
                )
                assertFalse(
                    "campo Telefone não pode aceitar SetText durante a gravação",
                    activity.findTextFieldByLabel("Telefone")
                        .config.contains(SemanticsActions.SetText),
                )

                rotated = recreateActivity()
                rotated.shows("Novo cliente", "Salvar cliente")
                assertFalse(
                    "campo Nome do cliente segue habilitado (readOnly) após giro ao gravar",
                    rotated.findTextFieldByLabel("Nome do cliente")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertFalse(
                    "campo Telefone segue habilitado (readOnly) após giro ao gravar",
                    rotated.findTextFieldByLabel("Telefone")
                        .config.contains(SemanticsProperties.Disabled),
                )
                assertFalse(
                    "campo Nome do cliente não pode aceitar SetText após giro ao gravar",
                    rotated.findTextFieldByLabel("Nome do cliente")
                        .config.contains(SemanticsActions.SetText),
                )
                assertFalse(
                    "campo Telefone não pode aceitar SetText após giro ao gravar",
                    rotated.findTextFieldByLabel("Telefone")
                        .config.contains(SemanticsActions.SetText),
                )
                assertTrue(
                    "botão Salvar cliente precisa seguir desabilitado após giro ao gravar",
                    findClickableByText(rotated, "Salvar cliente")
                        .config.contains(SemanticsProperties.Disabled),
                )
            } finally {
                hold.release(gate)
            }

            val saved = awaitDb({ dbLocal.dao().clients().first() }, { it.size == 1 })
            assertEquals("Gerson Teles", saved.single().name)
            rotated.shows("Gerson Teles", "Trocar")
            assertTrue(
                "diálogo de novo cliente precisa fechar sozinho após concluir a gravação",
                awaitCondition { texts(rotated).none { it == "Salvar cliente" } },
            )
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    /** Dados fixos menos os agendamentos, que vêm do banco: é o que muda nas gravações destes testes. */
    private fun fluxosComAgendaDoBanco(client: ClientEntity, pro: ProfessionalEntity, service: ServiceEntity, wh: WorkingHoursEntity) =
        OperationalDataFlows(
            services = { MutableStateFlow(listOf(service)) },
            professionals = { MutableStateFlow(listOf(pro)) },
            clients = { MutableStateFlow(listOf(client)) },
            appointments = { db.dao().appointments() },
            workingHours = { MutableStateFlow(listOf(wh)) },
            timeBlocks = { MutableStateFlow(emptyList()) },
            messagingBindings = { MutableStateFlow(emptyList()) },
            settings = { MutableStateFlow(null) },
            professionalServices = { MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1"))) },
        )

    private fun segurandoBanco(acao: () -> Unit) {
        val hold = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val blocker = thread { db.runInTransaction { holding.countDown(); hold.segura() } }
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            acao()
        } finally {
            hold.countDown()
            blocker.join(10_000)
        }
    }

    @Test(timeout = 30_000)
    fun `leaving the app while saving still confirms success and replaces the old error, and survives process death`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val client = ClientEntity("c1", "Lauro Pinheiro", "34992229988")
            val pro = ProfessionalEntity("p1", "Igor", active = true)
            val service = ServiceEntity("s1", "Corte social", 30, 4_000L, active = true)
            val wh = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(wh)
            }
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val erro = "Não foi possível salvar. Seus dados anteriores foram preservados."
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_appt_stop BEFORE INSERT ON appointments " +
                    "BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments() },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            activity.shows("Lauro Pinheiro", "10:00")
            activity.click("Lauro Pinheiro")
            activity.click("10:00")
            activity.click("Confirmar agendamento")
            activity.shows(erro)

            // Tenta de novo e sai antes de terminar: na volta, sucesso aparece e erro antigo some.
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_appt_stop")
            val ativo = requireNotNull(controller)
            val firstGate = hold.armInsert("appointments")
            try {
                activity.click("Confirmar agendamento")
                hold.awaitEntered(firstGate, "esperava a gravação do agendamento entrar no banco")
                ativo.pause().stop()
            } finally {
                hold.release(firstGate)
            }
            awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            settle()
            ativo.restart().resume()
            activity.shows("Agendamento salvo.", "Dia", "Semana")
            activity.doesNotShow(erro)

            // Contador já passou de zero; morte do processo zera ao voltar, e tela fecha ao chegar.
            val segunda = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            segunda.click("Lauro Pinheiro")
            segunda.click("11:00")
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_appt_stop BEFORE INSERT ON appointments " +
                    "BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            segunda.click("Confirmar agendamento")
            segunda.shows(erro)
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_appt_stop")
            val salvo = Bundle()
            val renascida: NovoAgendamentoBusyTestActivity
            val secondGate = hold.armInsert("appointments")
            try {
                segunda.click("Confirmar agendamento")
                hold.awaitEntered(
                    secondGate,
                    "esperava a gravação do segundo agendamento entrar no banco",
                )
                requireNotNull(controller).pause().stop().saveInstanceState(salvo).destroy()
                val novo = Robolectric.buildActivity(NovoAgendamentoBusyTestActivity::class.java)
                    .setup(salvo)
                controller = novo
                settle()
                renascida = novo.get()
                renascida.shows("Novo agendamento")
            } finally {
                hold.release(secondGate)
            }
            awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 2 })
            assertTrue(
                "a tela precisa fechar sozinha; tem: ${texts(renascida)}",
                awaitCondition { texts(renascida).none { it == "Confirmar agendamento" } },
            )
            renascida.shows("Dia", "Semana")
        } finally {
            hold.releaseAll()
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_appt_stop")
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `new client save that fails during rotation shows the error only inside the dialog`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveWorkingHours(
                    WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60),
                )
            }
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val erro = "Não foi possível salvar. Seus dados anteriores foram preservados."
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_client_rotate BEFORE INSERT ON clients " +
                    "BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInBooking) }
            activity.shows("Cadastrar novo cliente")
            activity.click("Cadastrar novo cliente")
            activity.setText("Nome do cliente", "Gerson Teles")
            activity.setText("Telefone", "(34) 99600-1234")
            val rotated: NovoAgendamentoBusyTestActivity
            val gate = hold.armWrite("clients")
            try {
                activity.click("Salvar cliente")
                hold.awaitEntered(gate, "esperava a gravação do cliente entrar no banco")
                rotated = recreateActivity()
            } finally {
                hold.release(gate)
            }
            rotated.shows(erro, "Salvar cliente")
            settle()
            val porJanela = roots(rotated).map { raiz ->
                raiz.walk().count { no ->
                    no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == erro }
                }
            }
            assertEquals(
                "o erro aparece no diálogo, uma vez; por janela, de trás p/ frente: $porJanela",
                1,
                porJanela.last(),
            )
            assertEquals("e não atrás dele; por janela: $porJanela", 1, porJanela.sum())

            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_client_rotate")
            rotated.click("Salvar cliente")
            awaitDb({ dbLocal.dao().clients().first() }, { it.size == 1 })
            rotated.shows("Gerson Teles", "Trocar")
        } finally {
            hold.releaseAll()
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_client_rotate")
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening NovoAgendamento the next day after process death before save resets date and time even with savingAppointmentId`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        val nextDay = day.plusDays(1)
        val nextDayStartMs = nextDay.atStartOfDay(zone).toInstant().toEpochMilli()
        val client = ClientEntity("c1", "Tiago Prado", "34997778899")
        val pro = ProfessionalEntity("p1", "Davi", active = true)
        val service = ServiceEntity("s1", "Corte máquina", 30, 3_500L, active = true)
        val whToday = WorkingHoursEntity("w-day1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        val whNext = WorkingHoursEntity("w-day2", "p1", nextDay.dayOfWeek.value, 9 * 60, 18 * 60)
        var currentNow = fakeNow
        agendaNowEpochMs = { currentNow }
        try {
            runBlocking {
                dbLocal.dao().saveSettings(BotSettingsEntity(timezone = zone.id))
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(whToday)
                dbLocal.dao().saveWorkingHours(whNext)
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments() },
                workingHours = { MutableStateFlow(listOf(whToday, whNext)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { dbLocal.dao().settings() },
                professionalServices = {
                    MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1")))
                },
            )
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows)
            }
            activity.shows("Novo agendamento", "Tiago Prado", "10:00", "Confirmar agendamento")
            activity.click("Tiago Prado")
            activity.click("10:00")
            activity.shows("Hoje, 12 de fev · 10:00 às 10:30 · R$ 35")

            // Impede gravação no dia anterior para simular morte do processo antes de salvar.
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER block_yesterday_insert BEFORE INSERT ON appointments " +
                    "WHEN NEW.startsAtEpochMs < $nextDayStartMs " +
                    "BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            val salvo = Bundle()
            val gate = hold.armInsert("appointments")
            try {
                activity.click("Confirmar agendamento")
                hold.awaitEntered(gate, "esperava a gravação do agendamento entrar no banco")
                requireNotNull(controller).pause().stop().saveInstanceState(salvo).destroy()
            } finally {
                hold.release(gate)
            }
            assertTrue(
                "nenhum agendamento de ontem pode ter sido gravado",
                runBlocking { dbLocal.dao().appointments().first() }.isEmpty(),
            )

            // No dia seguinte reabre com o estado salvo (inclusive o marcador de gravação).
            currentNow = LocalDateTime.of(nextDay, LocalTime.of(8, 0))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            val novo = Robolectric.buildActivity(NovoAgendamentoBusyTestActivity::class.java)
                .setup(salvo)
            controller = novo
            settle()
            val renascida = novo.get()

            renascida.shows("Novo agendamento", "Tiago Prado", "Falta escolher o horário", "10:00")
            renascida.doesNotShow(
                "Hoje, 13 de fev · 10:00 às 10:30 · R$ 35",
                "Hoje, 12 de fev · 10:00 às 10:30 · R$ 35",
            )
            assertTrue(
                "Confirmar agendamento precisa ficar desabilitado até escolher horário do novo dia",
                findClickableByText(renascida, "Confirmar agendamento")
                    .config.contains(SemanticsProperties.Disabled),
            )

            // Escolher um horário no novo dia libera a confirmação e grava na data certa.
            renascida.click("11:00")
            renascida.shows("Hoje, 13 de fev · 11:00 às 11:30 · R$ 35")
            assertFalse(
                findClickableByText(renascida, "Confirmar agendamento")
                    .config.contains(SemanticsProperties.Disabled),
            )
            renascida.click("Confirmar agendamento")
            val saved = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            val expectedNext11 = LocalDateTime.of(nextDay, LocalTime.of(11, 0))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            assertEquals(
                "agendamento novo precisa ser salvo no dia seguinte às 11:00",
                expectedNext11,
                saved.single().startsAtEpochMs,
            )
            renascida.shows("Agendamento salvo.", "Dia", "Semana")
        } finally {
            hold.releaseAll()
            dbLocal.openHelper.writableDatabase.execSQL(
                "DROP TRIGGER IF EXISTS block_yesterday_insert",
            )
            agendaNowEpochMs = { fakeNow }
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `screen that stays open with an error banner replaces it with success when retried and finished in background`() {
        val pro = ProfessionalEntity("p1", "Sandro", active = true)
        runBlocking {
            db.dao().saveProfessional(pro)
        }
        val erro = "Não foi possível salvar. Seus dados anteriores foram preservados."
        val initialInBarbearia = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA))
        try {
            val activity = launch { OperationalApp(db = db, initialState = initialInBarbearia) }
            activity.shows("Sandro")
            activity.click("Sandro")
            activity.shows("Salvar nome")
            activity.setText("Nome do profissional", "Sandro Lima")

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_pro_insert_stop BEFORE INSERT ON professionals BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_pro_update_stop BEFORE UPDATE ON professionals BEGIN SELECT RAISE(ABORT, 'forced'); END",
            )
            activity.click("Salvar nome")
            activity.shows(erro, "Salvar nome")

            // Segunda tentativa com a mesma tela aberta: app sai da tela antes de terminar e volta com o sucesso trocando o erro.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_pro_insert_stop")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_pro_update_stop")
            val ativo = requireNotNull(controller)
            segurandoBanco {
                activity.click("Salvar nome")
                ativo.pause().stop()
            }
            assertEquals("Sandro Lima", awaitDb({ db.dao().professional("p1")?.name }, { it == "Sandro Lima" }))
            settle()
            ativo.restart().resume()
            settle()
            activity.shows("Profissional salvo.", "Salvar nome", "Sandro Lima")
            activity.doesNotShow(erro)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_pro_insert_stop")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_pro_update_stop")
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while booking closes NovoAgendamento and shows Agendamento salvo once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarInsert = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.startsWith("INSERT", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurarInsert.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val client = ClientEntity("c-giro-aviso", "Heitor Fonseca", "34991112233")
            val pro = ProfessionalEntity("p-giro-aviso", "Caio", active = true)
            val service = ServiceEntity("s-giro-aviso", "Corte máquina", 30, 4_000L, active = true)
            val wh = WorkingHoursEntity("w-giro-aviso", "p-giro-aviso", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val vinculo = ProfessionalServiceEntity("p-giro-aviso", "s-giro-aviso") // Salão: profissional só atende o que está marcado.
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveProfessionalService(vinculo)
                dbLocal.dao().saveWorkingHours(wh)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(emptyList()) } },
                professionalServices = { MutableStateFlow(listOf(vinculo)) },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInBooking = AppNavigationState()
                .navigate(Destination.Tab(MainTab.AGENDA))
                .navigate(Destination.NovoAgendamento(date = day.toString()))
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInBooking, dataFlows = flows) }
            activity.shows("Novo agendamento", "Heitor Fonseca", "10:00", "Confirmar agendamento")
            activity.click("Heitor Fonseca")
            activity.click("10:00")

            val rotated: NovoAgendamentoBusyTestActivity
            try {
                segurarInsert.set(true)
                activity.click("Confirmar agendamento")
                assertTrue("esperava a gravação entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
                rotated.shows("Novo agendamento", "Confirmar agendamento")
                assertTrue(
                    "botão Fechar precisa continuar desabilitado enquanto grava após o giro",
                    findCloseButton(rotated).config.contains(SemanticsProperties.Disabled),
                )
            } finally {
                soltar.countDown()
            }

            val saved = awaitDb({ dbLocal.dao().appointments().first() }, { it.size == 1 })
            assertEquals("c-giro-aviso", saved.single().clientId)
            rotated.shows("Dia", "Semana", "Agendamento salvo.")
            rotated.showsInDescription("Heitor Fonseca")
            assertTrue(
                "NovoAgendamento precisa fechar sozinho após concluir a gravação",
                awaitCondition { texts(rotated).none { it == "Confirmar agendamento" } },
            )
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Agendamento salvo." }
                }
            }
            assertEquals("o aviso precisa aparecer uma vez só", 1, noticeCount)

            // Dispensar o aviso e girar de novo: não pode reaparecer.
            rotated.click("Agendamento salvo.")
            rotated.doesNotShow("Agendamento salvo.")
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("Dia", "Semana")
            rotatedAgain.showsInDescription("Heitor Fonseca")
            rotatedAgain.doesNotShow("Agendamento salvo.")
        } finally {
            soltar.countDown()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }
}
