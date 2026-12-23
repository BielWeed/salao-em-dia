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
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private lateinit var db: AppDatabase
    private var controller: ActivityController<out ComponentActivity>? = null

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
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        NovoAgendamentoBusyTestActivity.contentProvider = null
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

    @Test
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

    @Test
    fun `rotating while saving a new appointment or quick client finishes saving without duplicates and reconciles the screen`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
        }
        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento(date = day.toString()))
        val activity = launch { OperationalApp(db = db, initialState = initialInBooking) }
        activity.shows("Novo agendamento", "Cadastrar novo cliente")

        // 1) Cliente rápido: girar no meio + tocar de novo salva UMA vez só (id estável), fecha o diálogo e seleciona o cliente.
        activity.click("Cadastrar novo cliente")
        activity.shows("Salvar cliente")
        activity.setText("Nome do cliente", "Henrique Prado")
        activity.setText("Telefone", "(34) 99412-8800")

        val rotatedAfterClient: NovoAgendamentoBusyTestActivity
        val holdClient = CountDownLatch(1)
        val holdingClient = CountDownLatch(1)
        val clientBlocker = thread { db.runInTransaction { holdingClient.countDown(); holdClient.segura() } }
        try {
            assertTrue(holdingClient.await(10, TimeUnit.SECONDS))
            activity.click("Salvar cliente")
            Thread.sleep(100)
            rotatedAfterClient = recreateActivity()
            rotatedAfterClient.click("Salvar cliente")
            Thread.sleep(50)
        } finally {
            holdClient.countDown()
            clientBlocker.join(10_000)
        }
        val savedClients = awaitDb({ db.dao().clients().first() }, { it.isNotEmpty() })
        Thread.sleep(150)
        settle()
        val finalClientsAfterFirst = runBlocking { db.dao().clients().first() }
        assertEquals("segundo toque após giro não pode criar outro cliente", 1, finalClientsAfterFirst.size)
        assertEquals("Henrique Prado", savedClients.single().name)
        rotatedAfterClient.shows("Henrique Prado", "Trocar")
        assertTrue("diálogo de novo cliente deve fechar após salvar", awaitCondition { texts(rotatedAfterClient).none { it == "Salvar cliente" } })

        // 2) Cliente rápido só com giro (sem segundo toque): grava no banco, fecha o diálogo e já seleciona o cliente.
        rotatedAfterClient.click("Trocar")
        rotatedAfterClient.click("Cadastrar novo cliente")
        rotatedAfterClient.shows("Salvar cliente")
        rotatedAfterClient.setText("Nome do cliente", "Mateus Braga")
        rotatedAfterClient.setText("Telefone", "(34) 99512-0001")

        val rotatedClientOnly: NovoAgendamentoBusyTestActivity
        val holdClient2 = CountDownLatch(1)
        val holdingClient2 = CountDownLatch(1)
        val clientBlocker2 = thread { db.runInTransaction { holdingClient2.countDown(); holdClient2.segura() } }
        try {
            assertTrue(holdingClient2.await(10, TimeUnit.SECONDS))
            rotatedAfterClient.click("Salvar cliente")
            Thread.sleep(100)
            rotatedClientOnly = recreateActivity()
        } finally {
            holdClient2.countDown()
            clientBlocker2.join(10_000)
        }
        val twoClients = awaitDb({ db.dao().clients().first() }, { it.size == 2 })
        assertTrue(twoClients.any { it.name == "Mateus Braga" })
        rotatedClientOnly.shows("Mateus Braga", "Trocar")
        assertTrue("diálogo de novo cliente deve fechar sozinho após girar", awaitCondition { texts(rotatedClientOnly).none { it == "Salvar cliente" } })

        // 3) Reservar agendamento só com giro: conclui no banco e fecha a tela voltando para a Agenda.
        rotatedClientOnly.shows("10:00", "Confirmar agendamento")
        rotatedClientOnly.click("10:00")

        val rotatedAfterBook: NovoAgendamentoBusyTestActivity
        val holdBook = CountDownLatch(1)
        val holdingBook = CountDownLatch(1)
        val bookBlocker = thread { db.runInTransaction { holdingBook.countDown(); holdBook.segura() } }
        try {
            assertTrue(holdingBook.await(10, TimeUnit.SECONDS))
            rotatedClientOnly.click("Confirmar agendamento")
            Thread.sleep(100)
            rotatedAfterBook = recreateActivity()
        } finally {
            holdBook.countDown()
            bookBlocker.join(10_000)
        }
        val firstAppts = awaitDb({ db.dao().appointments().first() }, { it.size == 1 })
        assertEquals("a gravação do agendamento tem de sobreviver ao giro", 1, firstAppts.size)
        rotatedAfterBook.shows("Dia", "Semana", "Mateus Braga")
        assertTrue(
            "NovoAgendamentoScreen deve fechar voltando para a Agenda após o agendamento chegar",
            awaitCondition { texts(rotatedAfterBook).none { it == "Confirmar agendamento" } },
        )

        // 4) Reservar com giro + segundo toque antes de o lock soltar: reutiliza o mesmo id em rememberSaveable, grava 1 e fecha sem erro.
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
            professionalServices = { MutableStateFlow(listOf(ProfessionalServiceEntity("p1", "s1"))) },
        )
        val secondTapActivity = launch { OperationalApp(db = db, initialState = initialInBooking, dataFlows = flows) }
        secondTapActivity.shows("Novo agendamento", "Henrique Prado", "11:00")
        secondTapActivity.click("Henrique Prado")
        secondTapActivity.click("11:00")

        val rotatedSecondTap: NovoAgendamentoBusyTestActivity
        val holdSecond = CountDownLatch(1)
        val holdingSecond = CountDownLatch(1)
        val secondBlocker = thread { db.runInTransaction { holdingSecond.countDown(); holdSecond.segura() } }
        try {
            assertTrue(holdingSecond.await(10, TimeUnit.SECONDS))
            secondTapActivity.click("Confirmar agendamento")
            Thread.sleep(100)
            rotatedSecondTap = recreateActivity()
            rotatedSecondTap.shows("Confirmar agendamento")
            rotatedSecondTap.click("Confirmar agendamento")
            Thread.sleep(50)
        } finally {
            holdSecond.countDown()
            secondBlocker.join(10_000)
        }
        val afterSecondTap = awaitDb({ db.dao().appointments().first() }, { it.size == 2 })
        Thread.sleep(150)
        settle()
        assertEquals("segundo toque após giro não pode criar agendamento duplicado", 2, runBlocking { db.dao().appointments().first() }.size)
        assertTrue(afterSecondTap.any { it.clientId == henrique.id })
        rotatedSecondTap.shows("Agendamento salvo.", "Dia", "Semana")
        rotatedSecondTap.doesNotShow("Horário indisponível. Confira expediente e conflitos.", "Confirmar agendamento")
    }

    @Test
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
        sheetActivity.shows("Maria")
        sheetActivity.click("Maria")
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
        sheetActivity.shows("1 CADASTRADO", "Maria")
    }

    @Test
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
            rotatedTab.shows("1 CADASTRADO", "Maria")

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
            rotatedTabAgain.shows("1 CADASTRADO", "Maria")
        } finally {
            controller?.let { runCatching { it.pause().stop().destroy() } }
            controller = null
            UpdateRuntime.resetForTest()
            AppStartup.listenerRebinder = originalRebinder
        }
    }

    @Test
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
}
