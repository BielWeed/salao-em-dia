package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.CLIENT_LINKED_ELSEWHERE_MESSAGE
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ClientesRotationFlowActivity : ComponentActivity() {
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
 * Testes de tela em Robolectric/Compose para os defeitos K1, K3, K4 e K5
 * em Clientes, Novo agendamento, Agenda e Remarcar.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ClientesAndBookingDefectsTest : ShellHarness() {

    private var flowController: ActivityController<ClientesRotationFlowActivity>? = null
    private var animacaoDesligadaParaTrava = false

    @After
    fun tearDownRotationFlow() {
        clientesNowEpochMs = System::currentTimeMillis
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        flowController = null
        ClientesRotationFlowActivity.contentProvider = null
        if (animacaoDesligadaParaTrava) {
            animacaoDesligadaParaTrava = false
            val context = ApplicationProvider.getApplicationContext<Context>()
            Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }
    }

    private fun iniciarTravaDeAnimacao(): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        animacaoDesligadaParaTrava = true
        return context
    }

    // Abrir e reabrir precisam passar por esta MESMA lambda: o Compose acha o que foi salvo pela posição no código, e
    // com duas lambdas iguais a tela renascida perderia tudo (no aparelho é sempre a mesma).
    private fun mostrarClientes(database: AppDatabase, flows: OperationalDataFlows) {
        val state = AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES))
        ClientesRotationFlowActivity.contentProvider = {
            OperationalApp(db = database, initialState = state, dataFlows = flows)
        }
    }

    private fun launchClientesFlow(
        database: AppDatabase,
        flows: OperationalDataFlows = OperationalDataFlows.from(database),
    ): ClientesRotationFlowActivity {
        mostrarClientes(database, flows)
        val started = Robolectric.buildActivity(ClientesRotationFlowActivity::class.java).setup()
        flowController = started
        flowSettle()
        return started.get()
    }

    private fun recreateFlowActivity(): ClientesRotationFlowActivity {
        val active = requireNotNull(flowController)
        active.recreate()
        flowSettle()
        return active.get()
    }

    private fun reopenKilledFlow(
        database: AppDatabase,
        savedState: Bundle,
        flows: OperationalDataFlows = OperationalDataFlows.from(database),
    ): ClientesRotationFlowActivity {
        mostrarClientes(database, flows)
        val reopened = Robolectric.buildActivity(ClientesRotationFlowActivity::class.java).setup(savedState)
        flowController = reopened
        flowSettle()
        return reopened.get()
    }

    private fun instalarTravaDeBindings(dbLocal: AppDatabase) {
        dbLocal.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_mb_ins_kill BEFORE INSERT ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'forced'); END",
        )
        dbLocal.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_mb_upd_kill BEFORE UPDATE ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'forced'); END",
        )
    }

    private fun removerTravaDeBindings(dbLocal: AppDatabase) {
        dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_mb_ins_kill")
        dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_mb_upd_kill")
    }

    private fun fluxosComConversasESessoesAtrasadas(
        dbLocal: AppDatabase,
        liberarConversas: CompletableDeferred<Unit>,
        liberarSessoes: CompletableDeferred<Unit>,
    ): OperationalDataFlows = OperationalDataFlows(
        services = { dbLocal.dao().services() },
        professionals = { dbLocal.dao().professionals() },
        clients = { dbLocal.dao().clients() },
        appointments = { dbLocal.dao().appointments() },
        workingHours = { dbLocal.dao().workingHours() },
        timeBlocks = { dbLocal.dao().timeBlocks() },
        messagingBindings = {
            flow {
                liberarConversas.await()
                emitAll(dbLocal.dao().messagingBindings())
            }
        },
        settings = { dbLocal.dao().settings() },
        conversations = {
            flow {
                liberarSessoes.await()
                emitAll(dbLocal.dao().conversations())
            }
        },
    )

    private fun subirFalhaSeqPeloCartaoEsperando(
        activity: ClientesRotationFlowActivity,
        dbLocal: AppDatabase,
        removerSessaoAuxiliarId: String? = null,
    ) {
        val erroPadrao = "Não foi possível salvar. Seus dados anteriores foram preservados."
        instalarTravaDeBindings(dbLocal)
        activity.flowShows("Esperando atendimento (1)")
        activity.flowShowsDescriptionPrefix("Devolver ao robô:")
        activity.flowClickDescriptionPrefix("Devolver ao robô:")
        activity.flowShows(erroPadrao)
        activity.flowClick(erroPadrao)
        activity.flowDoesNotShow(erroPadrao)
        if (removerSessaoAuxiliarId != null) {
            runBlocking { dbLocal.dao().deleteConversation(removerSessaoAuxiliarId) }
            awaitFlowCondition("cartão auxiliar precisa sumir antes de abrir a folha") {
                flowTexts(activity).none { it.startsWith("Esperando atendimento") }
            }
        }
    }

    private fun overlayTexts(activity: ClientesRotationFlowActivity): List<String> =
        flowRoots(activity).drop(1).flatMap { it.allTexts() }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flowSettle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val activity = flowController?.get() ?: return@repeat
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun flowRoots(activity: ClientesRotationFlowActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.allTexts(): List<String> =
        walk().toList().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun flowTexts(activity: ClientesRotationFlowActivity): List<String> =
        flowRoots(activity).flatMap { it.allTexts() }

    @OptIn(InternalComposeUiApi::class)
    private fun flowUnmergedTexts(activity: ClientesRotationFlowActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
            .flatMap { it.allTexts() }
    }

    private fun ClientesRotationFlowActivity.flowShows(vararg expected: String) {
        var on = flowTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowTexts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ClientesRotationFlowActivity.flowShowsUnmerged(vararg expected: String) {
        var on = flowUnmergedTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowUnmergedTexts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na árvore sem mesclar; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ClientesRotationFlowActivity.flowClickLinha(name: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it == name || it.startsWith("$name, ")
                }
        } ?: error("nenhuma linha de cliente '$name' na tela; descrições: ${flowDescriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "a linha '$name' recusou o toque" }
        flowSettle()
    }

    private fun ClientesRotationFlowActivity.flowDoesNotShow(vararg unexpected: String) {
        val on = flowTexts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun ClientesRotationFlowActivity.flowClick(label: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        flowSettle()
    }

    private fun flowDescriptions(activity: ClientesRotationFlowActivity): List<String> =
        flowRoots(activity).flatMap { root ->
            root.walk().toList().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        }

    private fun ClientesRotationFlowActivity.flowShowsDescription(expected: String) {
        var on = flowDescriptions(this)
        var tries = 0
        while (on.none { it == expected } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowDescriptions(this)
        }
        assertTrue("esperava descrição '$expected' na tela; tem: $on", on.any { it == expected })
    }

    private fun ClientesRotationFlowActivity.flowShowsDescriptionPrefix(prefix: String) {
        var on = flowDescriptions(this)
        var tries = 0
        while (on.none { it.startsWith(prefix) } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowDescriptions(this)
        }
        assertTrue("esperava descrição começando com '$prefix' na tela; tem: $on", on.any { it.startsWith(prefix) })
    }

    private fun ClientesRotationFlowActivity.flowClickDescription(description: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        } ?: error("nenhum botão com descrição '$description' na tela; descrições: ${flowDescriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        flowSettle()
    }

    private fun ClientesRotationFlowActivity.flowClickDescriptionPrefix(prefix: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(prefix) }
        } ?: error("nenhum botão com descrição '$prefix*' na tela; descrições: ${flowDescriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$prefix*' recusou o toque" }
        flowSettle()
    }

    private fun ClientesRotationFlowActivity.flowSetText(label: String, value: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        flowSettle()
    }

    private fun ClientesRotationFlowActivity.flowAssertShownOnlyInsideOverlay(expectedText: String) {
        flowShows(expectedText)
        var allRoots = flowRoots(this)
        var mainTexts = allRoots.first().allTexts()
        var overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        var tries = 0
        while (
            (allRoots.size < 2 || overlayTexts.none { it.contains(expectedText) } || mainTexts.any { it.contains(expectedText) }) &&
            tries++ < 40
        ) {
            Thread.sleep(25)
            flowSettle()
            allRoots = flowRoots(this)
            mainTexts = allRoots.first().allTexts()
            overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        }
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        assertTrue(
            "aviso '$expectedText' precisa aparecer dentro da folha/diálogo; overlay=$overlayTexts, main=$mainTexts",
            overlayTexts.any { it.contains(expectedText) },
        )
        assertFalse(
            "aviso '$expectedText' não pode aparecer atrás da folha/diálogo na janela principal; main=$mainTexts",
            mainTexts.any { it.contains(expectedText) },
        )
    }

    private fun flowCountText(activity: ClientesRotationFlowActivity, exactText: String): Int =
        flowRoots(activity).sumOf { root ->
            root.walk().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == exactText }
            }
        }

    private fun <T> awaitFlowDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun awaitFlowCondition(message: String, check: () -> Boolean) {
        var tries = 0
        while (!check() && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
        }
        assertTrue(message, check())
    }

    private fun encerrarFlowLocal(dbLocal: AppDatabase) {
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        flowController = null
        ClientesRotationFlowActivity.contentProvider = null
        dbLocal.close()
    }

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

    private fun ShellTestActivity.findTextField(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = findTextField(label)
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        fun SemanticsNode.isMatch() = config.contains(SemanticsActions.OnClick) &&
            walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        // O botão mais interno: o campo de busca também é clicável e contém o ícone de limpar.
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.isMatch() && node.walk().none { it !== node && it.isMatch() }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.scrollHorizontallyUntilShown(label: String) {
        var tries = 0
        while (texts(this).none { it == label } && tries++ < 20) {
            val row = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: break
            row.config[SemanticsActions.ScrollBy].action!!.invoke(600f, 0f)
            settle()
        }
    }

    private fun ShellTestActivity.awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        fun find(): SemanticsNode? {
            val dialogRoot = roots(this).lastOrNull() ?: return null
            return dialogRoot.walk().firstOrNull { node ->
                if (!node.config.contains(SemanticsProperties.Selected)) return@firstOrNull false
                val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                labels.any { label -> yearText in label && dayRegex.containsMatchIn(label) }
            }
        }
        var found = find()
        var tries = 0
        while (found == null && tries++ < 40) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error(
            "dia $dayOfMonth/$year não encontrado no DatePicker; nós selecionáveis: ${
                roots(this).lastOrNull()?.walk()?.filter { it.config.contains(SemanticsProperties.Selected) }?.map { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text } to
                        node.config.getOrNull(SemanticsProperties.ContentDescription)
                }?.toList()
            }",
        )
    }

    @OptIn(InternalComposeUiApi::class)
    private fun ShellTestActivity.assertTopWindowClientOrder(expectedNames: List<String>, unmerged: Boolean = false) {
        if (unmerged) showsUnmerged(*expectedNames.toTypedArray()) else shows(*expectedNames.toTypedArray())
        val topRoot = if (unmerged) {
            val windows = listOf(window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }.last()
        } else {
            roots(this).last()
        }
        val topTexts = topRoot.walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        val visible = topTexts.filter { it in expectedNames }
        assertEquals("esperava clientes em ordem alfabética pt-BR", expectedNames, visible)
    }

    @Test(timeout = 30_000)
    fun `duplicate phone in ClientesScreen warns without saving and supports Usar esse cliente and Salvar mesmo assim`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "(34) 99123-4567"))
            db.dao().saveClient(ClientEntity("c2", "Carlos", "(34) 98888-0000"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Maria", "Carlos")

        // 1) Novo cliente com o mesmo telefone (+55) não salva de primeira e mostra o aviso
        activity.click("Novo cliente")
        activity.shows("Adicionar cliente")
        activity.setText("Nome", "João")
        activity.setText("Telefone", "+55 34 99123-4567")
        activity.click("Adicionar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().clients().first() }.size)

        // 2) "Usar esse cliente" fecha o formulário e volta à lista com Maria visível
        activity.click("Usar esse cliente")
        activity.doesNotShow(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
            "Adicionar cliente",
        )
        activity.showsUnmerged("Maria", "(34) 99123-4567")
        assertEquals(2, runBlocking { db.dao().clients().first() }.size)
        activity.clickByContentDescription("Limpar busca")
        activity.showsUnmerged("Carlos", "Maria")

        // 3) "Salvar mesmo assim" permite dividir telefone (ex.: pai e filho)
        activity.click("Novo cliente")
        activity.setText("Nome", "João Filho")
        activity.setText("Telefone", "+5534991234567")
        activity.click("Adicionar cliente")
        activity.shows("Já existe um cliente com esse telefone: Maria.", "Salvar mesmo assim")
        activity.click("Salvar mesmo assim")
        activity.shows("Cliente salvo.")
        val afterSave = awaitDb({ db.dao().clients().first() }, { it.size == 3 })
        assertTrue(afterSave.any { it.name == "João Filho" })

        // 4) Editar cliente trocando o telefone para um já existente também avisa sem salvar
        activity.clickLinha("Carlos")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Telefone", "34991234567")
        activity.click("Salvar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: João Filho.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals("(34) 98888-0000", runBlocking { db.dao().client("c2")?.phone })
        activity.click("Cancelar")
        activity.doesNotShow("Editar cliente")
    }

    @Test(timeout = 30_000)
    fun `duplicate phone in NovoAgendamentoScreen warns without saving and supports Usar esse cliente and Salvar mesmo assim`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "(34) 99123-4567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows("Cadastrar novo cliente")

        // 1) Telefone duplicado com +55 avisa sem criar novo cliente
        activity.click("Cadastrar novo cliente")
        activity.shows("Salvar cliente")
        activity.setText("Nome do cliente", "João")
        activity.setText("Telefone", "+55 34 99123-4567")
        activity.click("Salvar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        // 2) "Usar esse cliente" seleciona a Maria existente sem gravar duplicata
        activity.click("Usar esse cliente")
        activity.doesNotShow("Já existe um cliente com esse telefone: Maria.", "Usar esse cliente")
        activity.shows("Maria", "Trocar")
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        // 3) "Salvar mesmo assim" grava o novo cliente e já o deixa selecionado
        activity.click("Trocar")
        activity.shows("Cadastrar novo cliente")
        activity.click("Cadastrar novo cliente")
        activity.setText("Nome do cliente", "João Filho")
        activity.setText("Telefone", "5534991234567")
        activity.click("Salvar cliente")
        activity.shows("Já existe um cliente com esse telefone: Maria.", "Salvar mesmo assim")
        activity.click("Salvar mesmo assim")
        activity.shows("Cliente salvo.", "João Filho", "Trocar")
        val clients = awaitDb({ db.dao().clients().first() }, { it.size == 2 })
        assertTrue(clients.any { it.name == "João Filho" })
    }

    @Test(timeout = 30_000)
    fun `rescheduling appointment with pending reminder notifies that the reminder was cancelled`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start17 = LocalDateTime.of(day, LocalTime.of(17, 0)).atZone(zone).toInstant().toEpochMilli()
        val start16 = LocalDateTime.of(day, LocalTime.of(16, 0)).atZone(zone).toInstant().toEpochMilli()
        val expected15 = LocalDateTime.of(day, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveClient(ClientEntity("c2", "Carlos", "34998887777"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start17, start17 + 1_800_000L, "CONFIRMED"))
                db.dao().insertReminder(ReminderEntity("r1", "a1", start17 - 1_800_000L, "PENDING", "req-remarcar-pending"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c2", "p1", "s1", start16, start16 + 1_800_000L, "CONFIRMED"))
                db.dao().insertReminder(ReminderEntity("r2", "a2", start16 - 1_800_000L, "DONE", "req-remarcar-done"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria", "Carlos")

            // 1) Com lembrete PENDING: avisa que o lembrete marcado foi cancelado
            val expectedWarning =
                "Agendamento atualizado. O lembrete que estava marcado foi cancelado; crie outro se quiser."
            activity.clickByDescriptionContaining("Maria")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "14:00")
            activity.click("14:00")
            activity.click("Confirmar novo horário")
            activity.shows(expectedWarning)
            val cancelledReminder = awaitDb({ db.dao().reminder("r1") }, { it?.status == "CANCELLED" })
            assertEquals("CANCELLED", cancelledReminder?.status)
            activity.click(expectedWarning)
            activity.doesNotShow(expectedWarning)

            // 2) Apenas com lembrete DONE (sem PENDING): mantém a mensagem padrão
            activity.clickByDescriptionContaining("Carlos")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "15:00")
            activity.click("15:00")
            activity.click("Confirmar novo horário")
            activity.shows("Agendamento atualizado.")
            activity.doesNotShow(expectedWarning)
            assertTrue(
                "esperava exatamente 'Agendamento atualizado.' sem aviso de lembrete; textos: ${texts(activity)}",
                texts(activity).any { it == "Agendamento atualizado." },
            )
            awaitDb({ db.dao().appointment("a2") }, { it?.startsAtEpochMs == expected15 })
            assertEquals("DONE", runBlocking { db.dao().reminder("r2")?.status })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamento opens on today instead of past date and DatePicker blocks past days only in NovoAgendamento and Remarcar`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2031, 2, 12) // quarta-feira; ontem = terça 11, amanhã = quinta 13
        var fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val appointmentStart = LocalDateTime.of(today, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-tue", "p1", today.minusDays(1).dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", today.dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", appointmentStart, appointmentStart + 1_800_000L, "CONFIRMED"),
                )
            }

            // 1) Agenda num dia passado -> Novo agendamento abre em Hoje (com horários livres)
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria")
            activity.clickByContentDescription("Ter, dia 11")
            activity.shows("Ir para hoje", "Nenhum agendamento neste dia.")
            activity.click("Novo agendamento")
            activity.shows("Confirmar agendamento", "Horários livres de Rafael", "09:30")
            activity.doesNotShow("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            assertTrue("chip Hoje deve iniciar selecionado", activity.isSelected("Hoje"))

            // 2) Seletor de data em Novo agendamento bloqueia ontem (11) e libera amanhã (13)
            activity.scrollHorizontallyUntilShown("Outra data")
            activity.click("Outra data")
            activity.shows("Selecione a data", "12/02/2031")
            val novoDay11 = activity.awaitDatePickerDay(11, 2031)
            val novoDay13 = activity.awaitDatePickerDay(13, 2031)
            assertTrue("dia passado (11) precisa ficar desabilitado em Novo agendamento", novoDay11.config.contains(SemanticsProperties.Disabled))
            assertFalse("dia futuro (13) precisa ficar habilitado em Novo agendamento", novoDay13.config.contains(SemanticsProperties.Disabled))
            activity.click("Cancelar")

            // 3) Mesmo abrindo NovoAgendamento direto com data passada e fuso salvo diferente de Brasília perto da meia-noite, abre no "hoje" salvo
            // 2031-02-12T02:30:00Z = quarta 12/02 00:30 em America/Noronha, ainda terça 11/02 23:30 em Brasília
            fakeNow = Instant.parse("2031-02-12T02:30:00Z").toEpochMilli()
            runBlocking { db.dao().saveSettings(BotSettingsEntity(timezone = "America/Noronha")) }
            val directPast = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-11")))
            directPast.shows("Horários livres de Rafael", "09:00")
            directPast.doesNotShow("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            assertTrue("chip Hoje (12/02 em Noronha) deve estar selecionado", directPast.isSelected("Hoje"))

            // 4) Volta para Brasília: aba Agenda mantém dia passado habilitado no DatePicker, enquanto Remarcar bloqueia
            fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
            runBlocking { db.dao().saveSettings(BotSettingsEntity(timezone = "America/Sao_Paulo")) }
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Maria")
            agenda.clickByContentDescription("Escolher outra data")
            agenda.shows("Selecione a data", "12/02/2031")
            val agendaDay11 = agenda.awaitDatePickerDay(11, 2031)
            assertFalse("na aba Agenda o dia passado (11) deve continuar habilitado", agendaDay11.config.contains(SemanticsProperties.Disabled))
            agenda.click("Cancelar")

            agenda.clickByDescriptionContaining("Maria")
            agenda.click("Remarcar horário")
            agenda.shows("Confirmar novo horário")
            agenda.scrollHorizontallyUntilShown("Outra data")
            agenda.click("Outra data")
            agenda.shows("Selecione a data", "12/02/2031")
            val remarcarDay11 = agenda.awaitDatePickerDay(11, 2031)
            val remarcarDay13 = agenda.awaitDatePickerDay(13, 2031)
            assertTrue("dia passado (11) precisa ficar desabilitado em Remarcar", remarcarDay11.config.contains(SemanticsProperties.Disabled))
            assertFalse("dia futuro (13) precisa ficar habilitado em Remarcar", remarcarDay13.config.contains(SemanticsProperties.Disabled))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Clientes, NovoAgendamento and TrocarCliente display clients in pt-BR alphabetical order`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start = LocalDateTime.of(today, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedOrder = listOf("ana", "Átila", "Carlos", "Érico", "Zélia")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Carlos", ""))
                db.dao().saveClient(ClientEntity("c2", "Zélia", ""))
                db.dao().saveClient(ClientEntity("c3", "ana", ""))
                db.dao().saveClient(ClientEntity("c4", "Átila", ""))
                db.dao().saveClient(ClientEntity("c5", "Érico", ""))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
            }

            // 1) Aba Clientes
            val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.assertTopWindowClientOrder(expectedOrder, unmerged = true)

            // 2) Novo agendamento
            val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = today.toString())))
            novo.assertTopWindowClientOrder(expectedOrder)

            // 3) Trocar cliente (dentro do RemarcarSheet)
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Carlos")
            agenda.clickByDescriptionContaining("Carlos")
            agenda.click("Trocar cliente")
            agenda.shows("ESCOLHA O CLIENTE")
            agenda.assertTopWindowClientOrder(expectedOrder)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `editing only phone of provisional WhatsApp client keeps nameConfirmed false and renaming confirms it`() {
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = false))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveClient(
                ClientEntity(
                    id = "wa-provisional",
                    name = "Caloteiro",
                    phone = "",
                    source = "whatsapp",
                    nameConfirmed = false,
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Caloteiro", "Cadastrado pelo robô")

        // 1) Editar somente o telefone preserva source="whatsapp" e nameConfirmed=false.
        activity.clickLinha("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Telefone", "(34) 99123-4567")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        activity.showsUnmerged("(34) 99123-4567")
        activity.doesNotShow("Editar cliente")
        val afterPhoneEdit = awaitDb({ db.dao().client("wa-provisional") }, { it?.phone == "(34) 99123-4567" })
        assertEquals("Caloteiro", afterPhoneEdit?.name)
        assertEquals("whatsapp", afterPhoneEdit?.source)
        assertFalse("editar só o telefone não pode marcar nameConfirmed=true", afterPhoneEdit?.nameConfirmed == true)

        // O robô continua perguntando o nome e não vaza o apelido interno na saudação.
        val botBeforeRename = runBlocking {
            PersistentConversationCoordinator(db).process("evt-k1-1", "chat-k1-1", "wa-provisional", "oi", now)
        }
        assertEquals(Step.ASK_NAME, botBeforeRename.session.step)
        assertTrue(
            "robô deve perguntar o nome do cliente provisório; veio: ${botBeforeRename.reply}",
            botBeforeRename.reply?.contains("qual é o seu *nome*?") == true,
        )
        assertFalse(
            "apelido interno não pode vazar na resposta do robô; veio: ${botBeforeRename.reply}",
            botBeforeRename.reply?.contains("Caloteiro") == true,
        )

        // 2) Salvar com espaços extras em volta do mesmo nome (trim igual) também preserva nameConfirmed=false.
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.clickLinha("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Nome", "  Caloteiro  ")
        activity.setText("Telefone", "(34) 99888-7777")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        activity.showsUnmerged("(34) 99888-7777")
        activity.doesNotShow("Editar cliente")
        val afterTrimSameName = awaitDb({ db.dao().client("wa-provisional") }, { it?.phone == "(34) 99888-7777" })
        assertEquals("Caloteiro", afterTrimSameName?.name)
        assertEquals("whatsapp", afterTrimSameName?.source)
        assertFalse("trim igual ao nome salvo não pode marcar nameConfirmed=true", afterTrimSameName?.nameConfirmed == true)

        // 3) Alterar o nome de fato confirma nameConfirmed=true mantendo source="whatsapp".
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.clickLinha("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Nome", "Carlos Silva")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        activity.showsUnmerged("Carlos Silva")
        activity.doesNotShow("Editar cliente")
        val afterRename = awaitDb({ db.dao().client("wa-provisional") }, { it?.name == "Carlos Silva" })
        assertEquals("whatsapp", afterRename?.source)
        assertTrue("alterar o nome deve marcar nameConfirmed=true", afterRename?.nameConfirmed == true)

        val botAfterRename = runBlocking {
            PersistentConversationCoordinator(db).process("evt-k1-2", "chat-k1-2", "wa-provisional", "oi", now)
        }
        assertEquals(Step.SERVICE, botAfterRename.session.step)
        assertFalse(
            "após nome confirmado o robô não deve perguntar o nome; veio: ${botAfterRename.reply}",
            botAfterRename.reply?.contains("qual é o seu *nome*?") == true,
        )
        assertTrue(
            "após nome confirmado o robô deve cumprimentar pelo novo nome; veio: ${botAfterRename.reply}",
            botAfterRename.reply?.contains("Olá, Carlos!") == true,
        )

        // 4) Novo cliente manual nasce com nameConfirmed=true e source=null.
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.click("Novo cliente")
        activity.shows("Adicionar cliente")
        activity.setText("Nome", "Maria")
        activity.click("Adicionar cliente")
        activity.shows("Cliente salvo.")
        activity.showsUnmerged("Maria")
        val created = awaitDb({ db.dao().clients().first() }, { list -> list.any { it.name == "Maria" } })
            .single { it.name == "Maria" }
        assertEquals(null, created.source)
        assertTrue("cliente novo manual deve nascer com nameConfirmed=true", created.nameConfirmed)
    }

    @Test(timeout = 30_000)
    fun `robot renaming client while ClientesScreen edit sheet is open survives when barber saves only phone`() {
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = false))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveClient(
                ClientEntity(
                    id = "wa-race",
                    name = "Contato Zap",
                    phone = "",
                    source = "whatsapp",
                    nameConfirmed = false,
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Contato Zap", "Cadastrado pelo robô")

        // Barbeiro abre a folha para preencher o telefone enquanto o cliente ainda tem nome provisório.
        activity.clickLinha("Contato Zap")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")

        // Enquanto a folha está aberta, o cliente informa o nome ao robô no WhatsApp.
        val coordinator = PersistentConversationCoordinator(db)
        val ask = runBlocking { coordinator.process("evt-race-1", "chat-race", "wa-race", "oi", now) }
        assertEquals(Step.ASK_NAME, ask.session.step)
        val named = runBlocking { coordinator.process("evt-race-2", "chat-race", "wa-race", "Carlos Silva", now + 1_000L) }
        assertEquals(Step.SERVICE, named.session.step)
        assertEquals("Carlos Silva", runBlocking { db.dao().client("wa-race")?.name })
        assertTrue(runBlocking { db.dao().client("wa-race")?.nameConfirmed == true })
        settle()

        // Barbeiro altera somente o telefone e salva sem tocar no campo de nome.
        activity.setText("Telefone", "(34) 99123-4567")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        activity.showsUnmerged("Carlos Silva", "(34) 99123-4567")
        activity.doesNotShow("Editar cliente")
        activity.doesNotShowUnmerged("Contato Zap")

        val saved = awaitDb({ db.dao().client("wa-race") }, { it?.phone == "(34) 99123-4567" })
        assertEquals("Carlos Silva", saved?.name)
        assertEquals("(34) 99123-4567", saved?.phone)
        assertEquals("whatsapp", saved?.source)
        assertTrue("nameConfirmed salvo pelo robô precisa sobreviver", saved?.nameConfirmed == true)
    }

    @Test(timeout = 30_000)
    fun `rotating while saving new client persists client closes sheet and shows Cliente salvo once`() {
        val context = iniciarTravaDeAnimacao()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("clients", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking { dbLocal.dao().saveClient(ClientEntity("c-base-giro", "Lucas Dias", "(34) 99000-1111")) }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShows("Novo cliente")
            activity.flowShowsUnmerged("Lucas Dias")
            activity.flowClick("Novo cliente")
            activity.flowShows("Adicionar cliente")
            activity.flowSetText("Nome", "Murilo Alves")
            activity.flowSetText("Telefone", "(34) 99611-2233")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Adicionar cliente")
                assertTrue("esperava a gravação do cliente entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val saved = awaitFlowDb(
                { dbLocal.dao().clients().first() },
                { list -> list.any { it.name == "Murilo Alves" && it.phone == "(34) 99611-2233" } },
            )
            assertTrue("cliente novo precisa terminar de gravar após o giro", saved.any { it.name == "Murilo Alves" })
            rotated.flowShows("Cliente salvo.")
            rotated.flowShowsUnmerged("Murilo Alves")
            awaitFlowCondition("folha de novo cliente precisa fechar sozinha após concluir a gravação") {
                flowRoots(rotated).size == 1 && flowTexts(rotated).none { it == "Adicionar cliente" }
            }
            assertEquals("o aviso de cliente salvo precisa aparecer uma vez só", 1, flowCountText(rotated, "Cliente salvo."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving client edit fails on database shows error only inside sheet`() {
        val context = iniciarTravaDeAnimacao()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("clients", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking { dbLocal.dao().saveClient(ClientEntity("c-err-giro", "Eduardo Cunha", "(34) 99555-1122")) }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Eduardo Cunha")
            activity.flowClickLinha("Eduardo Cunha")
            activity.flowClick("Editar")
            activity.flowShows("Editar cliente", "Salvar cliente")
            activity.flowSetText("Nome", "Eduardo Silva")

            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clients_ins_giro BEFORE INSERT ON clients BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clients_upd_giro BEFORE UPDATE ON clients BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Salvar cliente")
                assertTrue("esperava a edição do cliente entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Não foi possível salvar. Seus dados anteriores foram preservados."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Editar cliente", "Salvar cliente")
            assertEquals("Eduardo Cunha", runBlocking { dbLocal.dao().client("c-err-giro")?.name })
            assertEquals("o erro precisa aparecer uma vez só, dentro da folha", 1, flowCountText(rotated, expectedError))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while removing client does not delete before confirmation and completes removal once confirmed`() {
        val context = iniciarTravaDeAnimacao()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("DELETE", ignoreCase = true) &&
                        sql.contains("clients", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-rem-ok", "Lauro Teixeira", "(34) 99111-4455"))
                dbLocal.dao().saveClient(ClientEntity("c-rem-outro", "Pedro Nunes", "(34) 99111-9999"))
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Lauro Teixeira")
            activity.flowClickLinha("Lauro Teixeira")
            activity.flowClick("Editar")
            activity.flowShows("Editar cliente", "Remover cliente")
            activity.flowClick("Remover cliente")
            activity.flowShows("Remover Lauro Teixeira?", "Remover")

            // Girar antes de confirmar não pode remover o cliente.
            val beforeConfirm = recreateFlowActivity()
            beforeConfirm.flowShows("Remover Lauro Teixeira?", "Remover")
            assertNotNull("cliente não pode ser removido antes da confirmação", runBlocking { dbLocal.dao().client("c-rem-ok") })

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                beforeConfirm.flowClick("Remover")
                assertTrue("esperava a remoção entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertNull(awaitFlowDb({ dbLocal.dao().client("c-rem-ok") }, { it == null }))
            rotated.flowShows("Cliente removido.")
            awaitFlowCondition("folha de editar precisa fechar após remover o cliente com giro") {
                flowRoots(rotated).size == 1 && flowTexts(rotated).none { it == "Editar cliente" }
            }
            assertEquals("o aviso de cliente removido precisa aparecer uma vez só", 1, flowCountText(rotated, "Cliente removido."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while removing client refused by new appointment shows refusal only inside sheet`() {
        val context = iniciarTravaDeAnimacao()
        val zone = ZoneId.of("America/Sao_Paulo")
        val fakeNow = LocalDateTime.of(LocalDate.of(2031, 6, 10), LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(LocalDate.of(2031, 6, 15), LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-rem-rec", "Fábio Mendes", "(34) 99222-6677"))
                dbLocal.dao().saveService(ServiceEntity("s-rem-rec", "Corte", 30, 4_000L))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p-rem-rec", "Henrique"))
            }
            // Fluxo de horários congelado vazio: garante que a recusa na folha veio da transação via claimFailure.
            val flows = OperationalDataFlows(
                services = { dbLocal.dao().services() },
                professionals = { dbLocal.dao().professionals() },
                clients = { dbLocal.dao().clients() },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { dbLocal.dao().workingHours() },
                timeBlocks = { dbLocal.dao().timeBlocks() },
                messagingBindings = { dbLocal.dao().messagingBindings() },
                settings = { dbLocal.dao().settings() },
                conversations = { dbLocal.dao().conversations() },
            )
            val activity = launchClientesFlow(dbLocal, flows)
            activity.flowShowsUnmerged("Fábio Mendes")
            activity.flowClickLinha("Fábio Mendes")
            activity.flowClick("Editar")
            activity.flowShows("Editar cliente", "Remover cliente")
            activity.flowClick("Remover cliente")
            activity.flowShows("Remover Fábio Mendes?", "Remover")

            // Horário futuro entra no banco antes da confirmação.
            runBlocking {
                dbLocal.dao().insertAppointment(
                    AppointmentEntity("a-rem-rec", "c-rem-rec", "p-rem-rec", "s-rem-rec", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Remover")
                assertTrue("esperava a checagem de remoção entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedRefusal = "Tem horário em 15/06. Não dá para remover."
            rotated.flowAssertShownOnlyInsideOverlay(expectedRefusal)
            assertNotNull("cliente com horário futuro não pode ser removido", runBlocking { dbLocal.dao().client("c-rem-rec") })
            assertEquals("a recusa precisa aparecer uma vez só, dentro da folha", 1, flowCountText(rotated, expectedRefusal))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while blocking client does not block before confirmation and finishes without broken undo`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-bloq-giro", "Igor Nogueira", "(34) 99333-8899"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-bloq-giro", "Igor Nogueira", "c-bloq-giro", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Igor Nogueira")
            activity.flowClickLinha("Igor Nogueira")
            activity.flowShows("Bloquear")
            activity.flowClick("Bloquear")
            activity.flowShows("Bloquear Igor Nogueira?")

            // Girar antes de confirmar não pode bloquear.
            val beforeConfirm = recreateFlowActivity()
            beforeConfirm.flowShows("Bloquear Igor Nogueira?")
            assertFalse("não pode bloquear antes da confirmação", runBlocking { dbLocal.dao().messagingBinding("conv-bloq-giro")?.blocked == true })

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                beforeConfirm.flowClick("Bloquear")
                assertTrue("esperava o bloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedNotice = ClientesTextos.bloqueadoSemDesfazerAviso("Igor Nogueira")
            assertEquals(true, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-bloq-giro")?.blocked }, { it == true }))
            rotated.flowShows(expectedNotice)
            awaitFlowCondition("folha de detalhe precisa fechar após bloquear com giro") { flowRoots(rotated).size == 1 }
            rotated.flowDoesNotShow("Desfazer")
            assertEquals("o aviso de bloqueio precisa aparecer uma vez só", 1, flowCountText(rotated, expectedNotice))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while undoing block restores conversation and shows Bloqueio desfeito once`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-desf-giro", "Natan Rocha", "(34) 99444-7788"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-desf-giro", "Natan Rocha", "c-desf-giro", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Natan Rocha")
            activity.flowClickLinha("Natan Rocha")
            activity.flowClick("Bloquear")
            activity.flowShows("Bloquear Natan Rocha?")
            activity.flowClick("Bloquear")
            activity.flowShows("Natan Rocha bloqueado.", "Desfazer")
            assertEquals(true, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-desf-giro")?.blocked }, { it == true }))

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Desfazer")
                assertTrue("esperava o desfazer bloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(false, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-desf-giro")?.blocked }, { it == false }))
            rotated.flowShows("Bloqueio desfeito.")
            assertEquals("o aviso de bloqueio desfeito precisa aparecer uma vez só", 1, flowCountText(rotated, "Bloqueio desfeito."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while unblocking client completes unblock closes sheet and shows Conversa desbloqueada once`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-unbl-giro", "Breno Costa", "(34) 99555-3344"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-unbl-giro", "Breno Costa", "c-unbl-giro", paused = true, lastSeenAt = fakeNow, blocked = true),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Breno Costa")
            activity.flowClickLinha("Breno Costa")
            activity.flowShows("Desbloquear")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Desbloquear")
                assertTrue("esperava o desbloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(false, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-unbl-giro")?.blocked }, { it == false }))
            rotated.flowShows("Conversa desbloqueada.")
            awaitFlowCondition("folha de detalhe precisa fechar após desbloquear com giro") { flowRoots(rotated).size == 1 }
            assertEquals("o aviso de desbloqueio precisa aparecer uma vez só", 1, flowCountText(rotated, "Conversa desbloqueada."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while separating conversation completes separate closes sheet and shows Conversa separada once`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-sep-giro", "Danilo Farias", "(34) 99777-1122"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-sep-giro", "Dani Zap", "c-sep-giro", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Danilo Farias")
            activity.flowClickLinha("Danilo Farias")
            activity.flowShowsDescription("Corrigir conversa Dani Zap")
            activity.flowClickDescription("Corrigir conversa Dani Zap")
            activity.flowShows("Separar de Danilo Farias")
            activity.flowClick("Separar de Danilo Farias")
            activity.flowShows("Separar")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Separar")
                assertTrue("esperava a separação entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertNull(awaitFlowDb({ dbLocal.dao().messagingBinding("conv-sep-giro")?.clientId }, { it == null }))
            rotated.flowShows("Conversa separada do cliente.")
            awaitFlowCondition("folha de detalhe precisa fechar após separar com giro") { flowRoots(rotated).size == 1 }
            assertEquals("o aviso de separação precisa aparecer uma vez só", 1, flowCountText(rotated, "Conversa separada do cliente."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while returning to robot from waiting card and detail sheet finishes and warns once`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = AtomicReference(CountDownLatch(1))
        val soltar = AtomicReference(CountDownLatch(1))
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
                    ) {
                        gravando.get().countDown()
                        soltar.get().segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-wait-1", "Caio Ferraz", "(34) 99888-2211"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-wait-1", "Caio Ferraz", "c-wait-1", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-wait-1", "c-wait-1", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-conv-wait-1"),
                )
                dbLocal.dao().saveClient(ClientEntity("c-wait-2", "Vitor Sales", "(34) 99888-3322"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity(
                        "conv-wait-2",
                        "Vitor Sales",
                        "c-wait-2",
                        paused = true,
                        lastSeenAt = fakeNow - 60_000L,
                        blocked = false,
                        pausedAt = fakeNow - 60_000L,
                    ),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShows("Esperando atendimento (1)", "Caio Ferraz")
            activity.flowShowsDescription("Devolver ao robô: Caio Ferraz")

            // 1) Cartão "Esperando atendimento" em ClientesScreen.
            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClickDescription("Devolver ao robô: Caio Ferraz")
                assertTrue("esperava a devolução do cartão entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertNull(awaitFlowDb({ dbLocal.dao().conversation("conv-wait-1") }, { it == null }))
            rotated.flowShows("Conversa devolvida ao robô.")
            assertEquals("o aviso do cartão precisa aparecer uma vez só", 1, flowCountText(rotated, "Conversa devolvida ao robô."))
            rotated.flowClick("Conversa devolvida ao robô.")
            rotated.flowDoesNotShow("Conversa devolvida ao robô.")

            // 2) Folha ClienteDetalheSheet.
            rotated.flowShowsUnmerged("Vitor Sales")
            rotated.flowClickLinha("Vitor Sales")
            rotated.flowShows("Vitor Sales", "Devolver ao robô")
            gravando.set(CountDownLatch(1))
            soltar.set(CountDownLatch(1))
            val rotatedAgain: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                rotated.flowClick("Devolver ao robô")
                assertTrue("esperava a devolução da folha entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotatedAgain = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertEquals(false, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-wait-2")?.paused }, { it == false }))
            rotatedAgain.flowShows("Conversa devolvida ao robô.")
            awaitFlowCondition("folha de detalhe precisa fechar após devolver com giro") { flowRoots(rotatedAgain).size == 1 }
            assertEquals("o aviso da folha precisa aparecer uma vez só", 1, flowCountText(rotatedAgain, "Conversa devolvida ao robô."))
        } finally {
            soltar.get().countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while relinking conversation fails shows refusal only inside detail sheet`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-rel-a", "Mateus Pinto", "(34) 99100-0001"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-rel-a", "Mateus Zap", "c-rel-a", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
                dbLocal.dao().saveClient(ClientEntity("c-rel-b", "Rafael Souza", "(34) 99100-0002"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-rel-b", "Rafael Zap", "c-rel-b", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Mateus Pinto")
            activity.flowClickLinha("Mateus Pinto")
            activity.flowShowsDescription("Corrigir conversa Mateus Zap")
            activity.flowClickDescription("Corrigir conversa Mateus Zap")
            activity.flowShows("É outro cliente")
            activity.flowClick("É outro cliente")
            activity.flowShows("Rafael Souza", "Confirmar")
            activity.flowClick("Rafael Souza")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Confirmar")
                assertTrue("esperava a troca de cliente entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            rotated.flowAssertShownOnlyInsideOverlay(CLIENT_LINKED_ELSEWHERE_MESSAGE)
            assertEquals("c-rel-a", runBlocking { dbLocal.dao().messagingBinding("conv-rel-a")?.clientId })
            assertEquals("a recusa precisa aparecer uma vez só, dentro da folha", 1, flowCountText(rotated, CLIENT_LINKED_ELSEWHERE_MESSAGE))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death before blocking commits waits for conversations keeps sheet open and disarms mark`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val esperarConferencia = AtomicBoolean(false)
        val conferiuBanco = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.contains("messaging_bindings", ignoreCase = true)
                    ) {
                        if ((sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                            segurar.compareAndSet(true, false)
                        ) {
                            gravando.countDown()
                            soltar.segura()
                        } else if (sql.startsWith("SELECT", ignoreCase = true) &&
                            esperarConferencia.compareAndSet(true, false)
                        ) {
                            conferiuBanco.countDown()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-bump-bloq", "Arnaldo Melo", "(34) 99120-0001"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-bump-bloq", "Arnaldo Melo", "c-bump-bloq", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-bump-bloq", "c-bump-bloq", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-bump-bloq"),
                )
                dbLocal.dao().saveClient(ClientEntity("c-kill-bloq", "Heitor Prado", "(34) 99120-3301"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-bloq", "Heitor Prado", "c-kill-bloq", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            subirFalhaSeqPeloCartaoEsperando(activity, dbLocal, removerSessaoAuxiliarId = "conv-bump-bloq")

            activity.flowShowsUnmerged("Heitor Prado")
            activity.flowClickLinha("Heitor Prado")
            activity.flowShows("Bloquear")
            activity.flowClick("Bloquear")
            activity.flowShows("Bloquear Heitor Prado?")

            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Bloquear")
                assertTrue("esperava o bloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            runBlocking { dbLocal.withTransaction { } }
            shadowOf(Looper.getMainLooper()).idle()
            removerTravaDeBindings(dbLocal)
            assertEquals(false, runBlocking { dbLocal.dao().messagingBinding("conv-kill-bloq")?.blocked })

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            // Só clientes carregaram: a lista de conversas ainda está vazia e a folha não pode fechar calada.
            reopened.flowShowsUnmerged("Heitor Prado")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das conversas carregarem", flowRoots(reopened).size >= 2)

            esperarConferencia.set(true)
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha precisa mostrar Bloquear quando as conversas carregam") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Bloquear" }
            }

            liberarSessoes.complete(Unit)
            flowSettle()
            conferiuBanco.await(5, TimeUnit.SECONDS)
            runBlocking { dbLocal.withTransaction { } }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa continuar aberta porque o bloqueio não gravou", flowRoots(reopened).size >= 2)
            assertEquals(false, runBlocking { dbLocal.dao().messagingBinding("conv-kill-bloq")?.blocked })

            // Uma mudança posterior no banco não pode fechar a folha (a marca já foi desarmada).
            runBlocking {
                val atual = requireNotNull(dbLocal.dao().messagingBinding("conv-kill-bloq"))
                dbLocal.dao().saveMessagingBinding(atual.copy(blocked = true, paused = true))
            }
            awaitFlowCondition("folha precisa refletir o bloqueio externo sem fechar") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Desbloquear" }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar mais tarde por mudança externa", flowRoots(reopened).size >= 2)
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death before returning Pediu atendimento commits waits for sessions and disarms mark`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val esperarConferencia = AtomicBoolean(false)
        val conferiuBanco = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.contains("messaging_bindings", ignoreCase = true)
                    ) {
                        if ((sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                            segurar.compareAndSet(true, false)
                        ) {
                            gravando.countDown()
                            soltar.segura()
                        } else if (sql.startsWith("SELECT", ignoreCase = true) &&
                            esperarConferencia.compareAndSet(true, false)
                        ) {
                            conferiuBanco.countDown()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-kill-dev", "Sandro Peixoto", "(34) 99120-3302"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-dev", "Sandro Peixoto", "c-kill-dev", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-kill-dev", "c-kill-dev", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-kill-dev"),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            subirFalhaSeqPeloCartaoEsperando(activity, dbLocal)

            activity.flowClickLinha("Sandro Peixoto")
            awaitFlowCondition("folha precisa abrir com Devolver ao robô") {
                flowRoots(activity).size >= 2 && overlayTexts(activity).any { it == "Devolver ao robô" }
            }

            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Devolver ao robô")
                assertTrue("esperava a devolução entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            runBlocking { dbLocal.withTransaction { } }
            shadowOf(Looper.getMainLooper()).idle()
            removerTravaDeBindings(dbLocal)
            assertEquals("HUMAN", runBlocking { dbLocal.dao().conversation("conv-kill-dev")?.step })

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            reopened.flowShowsUnmerged("Sandro Peixoto")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das conversas carregarem", flowRoots(reopened).size >= 2)

            // Mesmo com clientes e conversas carregados, sem sessões "Pediu atendimento" parece devolvido e não pode fechar.
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha precisa continuar aberta enquanto sessões não carregam") {
                val overlay = overlayTexts(reopened)
                flowRoots(reopened).size >= 2 && overlay.any { it == "Bloquear" } && overlay.none { it == "Devolver ao robô" }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das sessões carregarem", flowRoots(reopened).size >= 2)

            esperarConferencia.set(true)
            liberarSessoes.complete(Unit)
            awaitFlowCondition("folha precisa mostrar Devolver ao robô quando sessões carregam") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Devolver ao robô" }
            }
            conferiuBanco.await(5, TimeUnit.SECONDS)
            runBlocking { dbLocal.withTransaction { } }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa continuar aberta porque a devolução não gravou", flowRoots(reopened).size >= 2)
            assertEquals("HUMAN", runBlocking { dbLocal.dao().conversation("conv-kill-dev")?.step })

            // Uma mudança posterior feita pelo robô não pode fechar a folha.
            runBlocking { dbLocal.dao().deleteConversation("conv-kill-dev") }
            awaitFlowCondition("folha precisa refletir o fim do pedido sem fechar") {
                val overlay = overlayTexts(reopened)
                flowRoots(reopened).size >= 2 && overlay.any { it == "Bloquear" } && overlay.none { it == "Devolver ao robô" }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar mais tarde por mudança do robô", flowRoots(reopened).size >= 2)
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death before unblocking commits waits for conversations keeps sheet open and disarms mark`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val esperarConferencia = AtomicBoolean(false)
        val conferiuBanco = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.contains("messaging_bindings", ignoreCase = true)
                    ) {
                        if ((sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                            segurar.compareAndSet(true, false)
                        ) {
                            gravando.countDown()
                            soltar.segura()
                        } else if (sql.startsWith("SELECT", ignoreCase = true) &&
                            esperarConferencia.compareAndSet(true, false)
                        ) {
                            conferiuBanco.countDown()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-bump-unbl", "Almir Pinto", "(34) 99120-0002"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-bump-unbl", "Almir Pinto", "c-bump-unbl", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-bump-unbl", "c-bump-unbl", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-bump-unbl"),
                )
                dbLocal.dao().saveClient(ClientEntity("c-kill-unbl", "César Tavares", "(34) 99120-3303"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-unbl", "César Tavares", "c-kill-unbl", paused = true, lastSeenAt = fakeNow, blocked = true),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            subirFalhaSeqPeloCartaoEsperando(activity, dbLocal, removerSessaoAuxiliarId = "conv-bump-unbl")

            activity.flowShowsUnmerged("César Tavares")
            activity.flowClickLinha("César Tavares")
            activity.flowShows("Desbloquear")

            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Desbloquear")
                assertTrue("esperava o desbloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            runBlocking { dbLocal.withTransaction { } }
            shadowOf(Looper.getMainLooper()).idle()
            removerTravaDeBindings(dbLocal)
            assertEquals(true, runBlocking { dbLocal.dao().messagingBinding("conv-kill-unbl")?.blocked })

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            reopened.flowShowsUnmerged("César Tavares")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das conversas carregarem", flowRoots(reopened).size >= 2)

            esperarConferencia.set(true)
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha precisa mostrar Desbloquear quando as conversas carregam") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Desbloquear" }
            }

            liberarSessoes.complete(Unit)
            flowSettle()
            conferiuBanco.await(5, TimeUnit.SECONDS)
            runBlocking { dbLocal.withTransaction { } }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa continuar aberta porque o desbloqueio não gravou", flowRoots(reopened).size >= 2)
            assertEquals(true, runBlocking { dbLocal.dao().messagingBinding("conv-kill-unbl")?.blocked })

            runBlocking {
                val atual = requireNotNull(dbLocal.dao().messagingBinding("conv-kill-unbl"))
                dbLocal.dao().saveMessagingBinding(atual.copy(blocked = false, paused = false))
            }
            awaitFlowCondition("folha precisa refletir o desbloqueio externo sem fechar") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Bloquear" }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar mais tarde por mudança externa", flowRoots(reopened).size >= 2)
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death before separating commits waits for conversations keeps sheet open and disarms mark`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val esperarConferencia = AtomicBoolean(false)
        val conferiuBanco = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.contains("messaging_bindings", ignoreCase = true)
                    ) {
                        if ((sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                            segurar.compareAndSet(true, false)
                        ) {
                            gravando.countDown()
                            soltar.segura()
                        } else if (sql.startsWith("SELECT", ignoreCase = true) &&
                            esperarConferencia.compareAndSet(true, false)
                        ) {
                            conferiuBanco.countDown()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-bump-sep", "Gilmar Neves", "(34) 99120-0003"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-bump-sep", "Gilmar Neves", "c-bump-sep", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-bump-sep", "c-bump-sep", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-bump-sep"),
                )
                dbLocal.dao().saveClient(ClientEntity("c-kill-sep", "Jonas Queiroz", "(34) 99120-3304"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-sep", "Jonas Zap", "c-kill-sep", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            subirFalhaSeqPeloCartaoEsperando(activity, dbLocal, removerSessaoAuxiliarId = "conv-bump-sep")

            activity.flowShowsUnmerged("Jonas Queiroz")
            activity.flowClickLinha("Jonas Queiroz")
            activity.flowShowsDescription("Corrigir conversa Jonas Zap")
            activity.flowClickDescription("Corrigir conversa Jonas Zap")
            activity.flowShows("Separar de Jonas Queiroz")
            activity.flowClick("Separar de Jonas Queiroz")
            activity.flowShows("Separar")

            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Separar")
                assertTrue("esperava a separação entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            runBlocking { dbLocal.withTransaction { } }
            shadowOf(Looper.getMainLooper()).idle()
            removerTravaDeBindings(dbLocal)
            assertEquals("c-kill-sep", runBlocking { dbLocal.dao().messagingBinding("conv-kill-sep")?.clientId })

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            reopened.flowShowsUnmerged("Jonas Queiroz")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das conversas carregarem", flowRoots(reopened).size >= 2)

            esperarConferencia.set(true)
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha precisa voltar para Corrigir conversa quando as conversas carregam") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == ClientesTextos.CORRIGIR_TITULO }
            }

            liberarSessoes.complete(Unit)
            flowSettle()
            conferiuBanco.await(5, TimeUnit.SECONDS)
            runBlocking { dbLocal.withTransaction { } }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa continuar aberta porque a separação não gravou", flowRoots(reopened).size >= 2)
            assertEquals("c-kill-sep", runBlocking { dbLocal.dao().messagingBinding("conv-kill-sep")?.clientId })

            runBlocking {
                val atual = requireNotNull(dbLocal.dao().messagingBinding("conv-kill-sep"))
                dbLocal.dao().saveMessagingBinding(atual.copy(clientId = null))
            }
            awaitFlowCondition("folha precisa refletir a separação externa sem fechar") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == ClientesTextos.STATUS_AINDA_NAO_TITULO }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar mais tarde por mudança externa", flowRoots(reopened).size >= 2)
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death before relinking commits waits for conversations and disarms mark without prior failure`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val esperarConferencia = AtomicBoolean(false)
        val conferiuBanco = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.contains("messaging_bindings", ignoreCase = true)
                    ) {
                        if ((sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                            segurar.compareAndSet(true, false)
                        ) {
                            gravando.countDown()
                            soltar.segura()
                        } else if (sql.startsWith("SELECT", ignoreCase = true) &&
                            esperarConferencia.compareAndSet(true, false)
                        ) {
                            conferiuBanco.countDown()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-kill-rel-a", "Lúcio Duarte", "(34) 99120-3305"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-rel-a", "Lúcio Zap", "c-kill-rel-a", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
                dbLocal.dao().saveClient(ClientEntity("c-kill-rel-b", "Elias Aguiar", "(34) 99120-3306"))
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Lúcio Duarte")
            activity.flowClickLinha("Lúcio Duarte")
            activity.flowShowsDescription("Corrigir conversa Lúcio Zap")
            activity.flowClickDescription("Corrigir conversa Lúcio Zap")
            activity.flowShows("É outro cliente")
            activity.flowClick("É outro cliente")
            activity.flowShows("Elias Aguiar", "Confirmar")
            activity.flowClick("Elias Aguiar")

            instalarTravaDeBindings(dbLocal)
            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Confirmar")
                assertTrue("esperava a troca de cliente entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            runBlocking { dbLocal.withTransaction { } }
            shadowOf(Looper.getMainLooper()).idle()
            removerTravaDeBindings(dbLocal)
            assertEquals("c-kill-rel-a", runBlocking { dbLocal.dao().messagingBinding("conv-kill-rel-a")?.clientId })

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            reopened.flowShowsUnmerged("Lúcio Duarte")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar antes das conversas carregarem", flowRoots(reopened).size >= 2)

            esperarConferencia.set(true)
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha precisa voltar para a escolha de cliente quando as conversas carregam") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == "Confirmar" }
            }

            liberarSessoes.complete(Unit)
            flowSettle()
            conferiuBanco.await(5, TimeUnit.SECONDS)
            runBlocking { dbLocal.withTransaction { } }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa continuar aberta porque a troca não gravou", flowRoots(reopened).size >= 2)
            assertEquals("c-kill-rel-a", runBlocking { dbLocal.dao().messagingBinding("conv-kill-rel-a")?.clientId })

            runBlocking {
                val atual = requireNotNull(dbLocal.dao().messagingBinding("conv-kill-rel-a"))
                dbLocal.dao().saveMessagingBinding(atual.copy(clientId = "c-kill-rel-b"))
            }
            awaitFlowCondition("folha precisa refletir a troca externa sem fechar mesmo sem falha anterior") {
                flowRoots(reopened).size >= 2 && overlayTexts(reopened).any { it == ClientesTextos.STATUS_AINDA_NAO_TITULO }
            }
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha não pode fechar mais tarde por mudança externa", flowRoots(reopened).size >= 2)
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `reopening after process death when blocking already committed closes sheet once data loads`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-bump-ok", "Valdir Braga", "(34) 99120-0004"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-bump-ok", "Valdir Braga", "c-bump-ok", paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
                dbLocal.dao().saveConversation(
                    ConversationSessionEntity("conv-bump-ok", "c-bump-ok", "HUMAN", null, null, null, null, false, fakeNow - 120_000L, "k-bump-ok"),
                )
                dbLocal.dao().saveClient(ClientEntity("c-kill-ok", "Flávio Cunha", "(34) 99120-3307"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-kill-ok", "Flávio Cunha", "c-kill-ok", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal)
            subirFalhaSeqPeloCartaoEsperando(activity, dbLocal, removerSessaoAuxiliarId = "conv-bump-ok")
            removerTravaDeBindings(dbLocal)

            activity.flowShowsUnmerged("Flávio Cunha")
            activity.flowClickLinha("Flávio Cunha")
            activity.flowShows("Bloquear")
            activity.flowClick("Bloquear")
            activity.flowShows("Bloquear Flávio Cunha?")

            val salvo = Bundle()
            try {
                segurar.set(true)
                activity.flowClick("Bloquear")
                assertTrue("esperava o bloqueio entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                requireNotNull(flowController).pause().stop().saveInstanceState(salvo).destroy()
                flowController = null
            } finally {
                soltar.countDown()
            }
            assertEquals(true, awaitFlowDb({ dbLocal.dao().messagingBinding("conv-kill-ok")?.blocked }, { it == true }))
            shadowOf(Looper.getMainLooper()).idle()

            val liberarConversas = CompletableDeferred<Unit>()
            val liberarSessoes = CompletableDeferred<Unit>()
            val reopened = reopenKilledFlow(
                dbLocal,
                salvo,
                fluxosComConversasESessoesAtrasadas(dbLocal, liberarConversas, liberarSessoes),
            )
            reopened.flowShowsUnmerged("Flávio Cunha")
            repeat(3) { Thread.sleep(25); flowSettle() }
            assertTrue("folha precisa esperar as conversas carregarem", flowRoots(reopened).size >= 2)

            // As sessões não carregam (cartão de erro da tela): bloquear não depende delas.
            liberarConversas.complete(Unit)
            awaitFlowCondition("folha não pode ficar presa aberta quando o bloqueio já gravou") {
                flowRoots(reopened).size == 1
            }
        } finally {
            soltar.countDown()
            removerTravaDeBindings(dbLocal)
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving client edit persists changes closes sheet and shows Cliente salvo once`() {
        val context = iniciarTravaDeAnimacao()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("clients", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking { dbLocal.dao().saveClient(ClientEntity("c-edit-ok-giro", "Tiago Barros", "(34) 99610-2030")) }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Tiago Barros")
            activity.flowClickLinha("Tiago Barros")
            activity.flowClick("Editar")
            activity.flowShows("Editar cliente", "Salvar cliente")
            activity.flowSetText("Nome", "Tiago Ferreira")
            activity.flowSetText("Telefone", "(34) 99610-4050")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Salvar cliente")
                assertTrue("esperava a edição do cliente entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val saved = awaitFlowDb(
                { dbLocal.dao().client("c-edit-ok-giro") },
                { it?.name == "Tiago Ferreira" && it.phone == "(34) 99610-4050" },
            )
            assertEquals("Tiago Ferreira", saved?.name)
            assertEquals("(34) 99610-4050", saved?.phone)
            rotated.flowShows("Cliente salvo.")
            rotated.flowShowsUnmerged("Tiago Ferreira")
            awaitFlowCondition("folha de editar precisa fechar sozinha após concluir a gravação com giro") {
                flowRoots(rotated).size == 1 && flowTexts(rotated).none { it == "Editar cliente" }
            }
            assertEquals("o aviso de cliente salvo precisa aparecer uma vez só", 1, flowCountText(rotated, "Cliente salvo."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while relinking conversation completes relink closes sheet and shows Cliente da conversa atualizado once`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-rel-ok-a", "Kleber Ramos", "(34) 99710-1001"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-rel-ok-a", "Kleber Zap", "c-rel-ok-a", paused = false, lastSeenAt = fakeNow, blocked = false),
                )
                dbLocal.dao().saveClient(ClientEntity("c-rel-ok-b", "Otávio Lima", "(34) 99710-1002"))
            }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Kleber Ramos")
            activity.flowClickLinha("Kleber Ramos")
            activity.flowShowsDescription("Corrigir conversa Kleber Zap")
            activity.flowClickDescription("Corrigir conversa Kleber Zap")
            activity.flowShows("É outro cliente")
            activity.flowClick("É outro cliente")
            activity.flowShows("Otávio Lima", "Confirmar")
            activity.flowClick("Otávio Lima")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Confirmar")
                assertTrue("esperava a troca de cliente entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals("c-rel-ok-b", awaitFlowDb({ dbLocal.dao().messagingBinding("conv-rel-ok-a")?.clientId }, { it == "c-rel-ok-b" }))
            rotated.flowShows("Cliente da conversa atualizado.")
            awaitFlowCondition("folha de detalhe precisa fechar após trocar cliente com giro") { flowRoots(rotated).size == 1 }
            assertEquals("o aviso de troca precisa aparecer uma vez só", 1, flowCountText(rotated, "Cliente da conversa atualizado."))
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while linking a stranger to a client does not close the next client sheet`() {
        val context = iniciarTravaDeAnimacao()
        val fakeNow = Instant.parse("2031-06-10T12:00:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val portaoDasConversas = AtomicReference<CompletableDeferred<Unit>?>(null)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("messaging_bindings", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        val estranho = "+55 34 99877-1203"
        val flows = OperationalDataFlows(
            services = { dbLocal.dao().services() },
            professionals = { dbLocal.dao().professionals() },
            clients = { dbLocal.dao().clients() },
            appointments = { dbLocal.dao().appointments() },
            workingHours = { dbLocal.dao().workingHours() },
            timeBlocks = { dbLocal.dao().timeBlocks() },
            messagingBindings = {
                flow {
                    portaoDasConversas.get()?.await()
                    emitAll(dbLocal.dao().messagingBindings())
                }
            },
            settings = { dbLocal.dao().settings() },
            conversations = { dbLocal.dao().conversations() },
        )
        val portao = CompletableDeferred<Unit>()
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c-lig", "Otávio Lima", "(34) 99710-1002"))
                dbLocal.dao().saveClient(ClientEntity("c-outra", "Renata Moura", "(34) 99710-1003"))
                dbLocal.dao().saveMessagingBinding(
                    MessagingBindingEntity("conv-lig", estranho, null, paused = false, lastSeenAt = fakeNow - 120_000L, blocked = false),
                )
            }
            val activity = launchClientesFlow(dbLocal, flows)
            activity.flowShows("Pessoas sem cadastro")
            activity.flowShowsUnmerged("Otávio Lima")
            activity.flowClick("Pessoas sem cadastro")
            repeat(2) { flowSettle() }
            activity.flowShowsUnmerged(estranho)
            activity.flowClickLinha(estranho)
            activity.flowShows("É um cliente que já tenho")
            activity.flowClick("É um cliente que já tenho")
            activity.flowShows("Confirmar")
            // A lista de trás também mostra o nome: escolhe o de dentro da folha.
            activity.flowClick("Otávio Lima")

            val rotated: ClientesRotationFlowActivity
            try {
                segurar.set(true)
                activity.flowClick("Confirmar")
                assertTrue("esperava o vínculo entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                portaoDasConversas.set(portao)
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }
            assertEquals("c-lig", awaitFlowDb({ dbLocal.dao().messagingBinding("conv-lig")?.clientId }, { it == "c-lig" }))
            repeat(3) { Thread.sleep(25); flowSettle() }
            // Só agora a tela nova lê as conversas, e quem a folha mostrava já não existe: o estado guardado dela sobra.
            portao.complete(Unit)
            rotated.flowShows("Cliente da conversa atualizado.")
            awaitFlowCondition("a folha de quem sumiu não pode ficar aberta") { flowRoots(rotated).size == 1 }
            // A página Pessoas sem cadastro continua aberta depois do giro, agora sem ninguém; voltar leva à lista de clientes.
            rotated.flowShows("Ninguém sem cadastro")
            rotated.onBackPressedDispatcher.onBackPressed()
            repeat(3) { flowSettle() }
            rotated.flowShowsUnmerged("Otávio Lima")

            // Outra pessoa, de propósito: a conversa ligada não é dela, e o estado herdado concluiria "já saiu daqui".
            rotated.flowClickLinha("Renata Moura")
            awaitFlowCondition("a ficha do cliente precisa abrir") { flowRoots(rotated).size == 2 }
            repeat(6) { Thread.sleep(25); flowSettle() }
            assertEquals("a ficha do cliente não pode fechar sozinha", 2, flowRoots(rotated).size)
        } finally {
            soltar.countDown()
            portao.complete(Unit)
            encerrarFlowLocal(dbLocal)
        }
    }

    // Procura por EditableText (e não SetText) porque campos readOnly podem omitir a ação SetText.
    private fun ClientesRotationFlowActivity.flowFindEditableField(label: String): SemanticsNode =
        flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")

    private fun ClientesRotationFlowActivity.flowEditableText(label: String): String =
        flowFindEditableField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun ClientesRotationFlowActivity.flowIsDisabled(label: String): Boolean {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    @Test(timeout = 30_000)
    fun `client edit sheet fields stay read-only while saving and accept edits again once finished`() {
        val context = iniciarTravaDeAnimacao()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("clients", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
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
            runBlocking { dbLocal.dao().saveClient(ClientEntity("c-trava-edit", "Vinícius Gomes", "(34) 99210-3040")) }
            val activity = launchClientesFlow(dbLocal)
            activity.flowShowsUnmerged("Vinícius Gomes")
            activity.flowClickLinha("Vinícius Gomes")
            activity.flowClick("Editar")
            activity.flowShows("Editar cliente", "Salvar cliente")
            activity.flowSetText("Nome", "Vinícius Prado")
            activity.flowSetText("Telefone", "(34) 99210-5060")

            // A falha simulada mantém a mesma folha aberta ao acabar a gravação, para provar que os campos voltam a aceitar texto.
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clients_ins_busy BEFORE INSERT ON clients BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_clients_upd_busy BEFORE UPDATE ON clients BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            try {
                segurar.set(true)
                activity.flowClick("Salvar cliente")
                assertTrue("esperava a edição do cliente entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                flowSettle()
                assertTrue("Salvar cliente precisa ficar desabilitado enquanto grava", activity.flowIsDisabled("Salvar cliente"))

                val aceitouNome = activity.flowFindEditableField("Nome").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("Vinícius Prado Extra")) == true
                flowSettle()
                assertFalse("campo Nome não pode aceitar texto novo enquanto grava", aceitouNome)
                assertEquals("Vinícius Prado", activity.flowEditableText("Nome"))

                val aceitouTelefone = activity.flowFindEditableField("Telefone").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("(34) 99999-0000")) == true
                flowSettle()
                assertFalse("campo Telefone não pode aceitar texto novo enquanto grava", aceitouTelefone)
                assertEquals("(34) 99210-5060", activity.flowEditableText("Telefone"))
            } finally {
                soltar.countDown()
            }

            activity.flowAssertShownOnlyInsideOverlay("Não foi possível salvar. Seus dados anteriores foram preservados.")
            awaitFlowCondition("Salvar cliente precisa voltar a habilitar depois de terminar") {
                !activity.flowIsDisabled("Salvar cliente")
            }

            activity.flowSetText("Nome", "Vinícius Rocha")
            activity.flowSetText("Telefone", "(34) 99210-7080")
            assertEquals("Vinícius Rocha", activity.flowEditableText("Nome"))
            assertEquals("(34) 99210-7080", activity.flowEditableText("Telefone"))

            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clients_ins_busy")
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_clients_upd_busy")
            activity.flowClick("Salvar cliente")
            val saved = awaitFlowDb(
                { dbLocal.dao().client("c-trava-edit") },
                { it?.name == "Vinícius Rocha" && it.phone == "(34) 99210-7080" },
            )
            assertEquals("Vinícius Rocha", saved?.name)
            assertEquals("(34) 99210-7080", saved?.phone)
            activity.flowShows("Cliente salvo.")
            activity.flowShowsUnmerged("Vinícius Rocha")
        } finally {
            soltar.countDown()
            encerrarFlowLocal(dbLocal)
        }
    }

    @Test(timeout = 30_000)
    fun `prefilled time is cleared once workingHoursLoaded becomes true with no working hours for the selected professional`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val releaseWorkingHours = CompletableDeferred<Unit>()
        val firstWorkingHoursDelivered = CompletableDeferred<Unit>()
        agendaNowEpochMs = { fakeNow }
        try {
            val onlyBrunoHours = WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60)
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 15, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1"))
                // Somente p2 tem jornada: p1 fica com 0 jornadas mesmo após workingHoursLoaded virar true.
                db.dao().saveWorkingHours(onlyBrunoHours)
            }
            val flows = OperationalDataFlows(
                services = { db.dao().services() },
                professionals = { db.dao().professionals() },
                clients = { db.dao().clients() },
                appointments = { db.dao().appointments() },
                workingHours = {
                    flow {
                        releaseWorkingHours.await()
                        emit(listOf(onlyBrunoHours))
                        firstWorkingHoursDelivered.complete(Unit)
                        emitAll(db.dao().workingHours())
                    }
                },
                timeBlocks = { db.dao().timeBlocks() },
                messagingBindings = { db.dao().messagingBindings() },
                settings = { db.dao().settings() },
                professionalServices = { db.dao().professionalServices() },
                conversations = { db.dao().conversations() },
            )
            val activity = launchWithFlows(
                AppNavigationState().navigate(
                    Destination.NovoAgendamento(date = monday.toString(), time = "14:45", professionalId = "p1"),
                ),
                flows,
            )

            // Enquanto workingHoursLoaded ainda é false, a reconciliação não limpa o horário pré-preenchido.
            activity.shows("Horários livres de Rafael", "Carregando…")
            Thread.sleep(300)
            settle()

            // Ao carregar workingHours sem nenhuma jornada para p1, awaitingPrefillHours desliga e limpa 14:45.
            releaseWorkingHours.complete(Unit)
            var tries = 0
            while (!firstWorkingHoursDelivered.isCompleted && tries++ < 80) {
                Thread.sleep(25)
                settle()
            }
            assertTrue("o fluxo de workingHours não entregou a primeira emissão", firstWorkingHoursDelivered.isCompleted)
            repeat(6) {
                Thread.sleep(50)
                settle()
            }

            // Quando a jornada de p1 chega depois, 14:45 aparece desmarcado e "14:45 às 15:00" não volta sozinho.
            runBlocking { db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60)) }
            activity.shows("14:45")
            assertFalse(
                "horário fantasma '14:45 às 15:00' deveria ter sido limpo; textos: ${texts(activity)}",
                texts(activity).any { "14:45 às 15:00" in it },
            )
            val selected1445 = roots(activity).first().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Selected) == true &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "14:45" }
            }
            assertNull("slot '14:45' não pode ficar selecionado após ter sido limpo", selected1445)
        } finally {
            releaseWorkingHours.complete(Unit)
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
