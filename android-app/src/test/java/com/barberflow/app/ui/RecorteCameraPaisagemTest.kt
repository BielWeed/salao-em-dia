package com.barberflow.app.ui

import android.content.Context
import android.content.res.Configuration
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.DadosDanificadosTela
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.RestoreCompletion
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.TrocarClienteStep
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.QualNumeroSheet
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.NovoAgendamentoFab
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.app.ui.shell.TabHeader
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

class RecorteCameraTestActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val scale = fontScale
        if (scale != null) {
            applyOverrideConfiguration(Configuration(newBase.resources.configuration).apply { fontScale = scale })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge como a MainActivity faz: os WindowInsets chegam até o Compose.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val content = requireNotNull(contentProvider)
        val scale = fontScale
        setContent {
            BarberTheme {
                val currentDensity = LocalDensity.current
                val currentConfig = LocalConfiguration.current
                if (scale != null && currentDensity.fontScale != scale) {
                    CompositionLocalProvider(
                        LocalConfiguration provides Configuration(currentConfig).apply { fontScale = scale },
                        LocalDensity provides Density(currentDensity.density, scale),
                    ) { content() }
                } else {
                    content()
                }
            }
        }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
        var fontScale: Float? = null
    }
}

/**
 * Regressões do Item 6 (recorte da câmera em paisagem): `AppShell` (`Scaffold` + `NavigationBar`),
 * `DadosDanificadosTela` e `DatabaseReadErrorScreen` respeitam `displayCutout` dos dois lados, sem dobrar
 * o respiro lateral quando há `ladosLivres()` ou barra de navegação lateral.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
class RecorteCameraPaisagemTest {
    private lateinit var activity: RecorteCameraTestActivity
    private var controller: ActivityController<RecorteCameraTestActivity>? = null
    private var db: AppDatabase? = null

    private val density: Float get() = activity.resources.displayMetrics.density

    @Before
    fun setUp() {
        RecorteCameraTestActivity.contentProvider = null
        RecorteCameraTestActivity.fontScale = null
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        RecorteCameraTestActivity.contentProvider = null
        RecorteCameraTestActivity.fontScale = null
        db?.close()
        db = null
    }

    private fun abrirBanco(): AppDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(),
        AppDatabase::class.java,
    ).build().also {
        it.openHelper.writableDatabase
        db = it
    }

    private fun montar(fontScale: Float? = null, content: @Composable () -> Unit) {
        RecorteCameraTestActivity.fontScale = fontScale
        RecorteCameraTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(RecorteCameraTestActivity::class.java).setup()
        controller = started
        activity = started.get()
        settle()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun allNodes(): List<SemanticsNode> = roots().flatMap { it.walk().toList() }

    private fun texts(): List<String> =
        allNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    private fun clickableWithText(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts()}")

    private fun nodeWithDescription(description: String): SemanticsNode =
        allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
            ?: error("nenhum nó com descrição '$description'")

    private fun tocar(node: SemanticsNode, nome: String) {
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "'$nome' recusou o toque" }
        settle()
    }

    private fun rolarAteOFim() {
        repeat(6) {
            val rolavel = allNodes().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, falta)
            settle()
        }
    }

    private fun aplicarInsets(
        cutoutEsquerdaDp: Int = 0,
        cutoutDireitaDp: Int = 0,
        navEsquerdaDp: Int = 0,
        navDireitaDp: Int = 0,
    ) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(
                WindowInsetsCompat.Type.displayCutout(),
                Insets.of((cutoutEsquerdaDp * density).toInt(), 0, (cutoutDireitaDp * density).toInt(), 0),
            )
            .setInsets(
                WindowInsetsCompat.Type.navigationBars(),
                Insets.of((navEsquerdaDp * density).toInt(), 0, (navDireitaDp * density).toInt(), 0),
            )
            .build()
        activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun esperar(mensagem: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 60) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(mensagem, condicao())
    }

    @Test
    fun `AppShell com abas, TabHeader e FAB respeita recorte da camera dos dois lados e cliques funcionam`() {
        var abriuAgendamento = 0
        var ultimoEstado: AppNavigationState? = null
        montar {
            AppShell(state = AppNavigationState(), onStateChange = { ultimoEstado = it }) {
                Box(Modifier.fillMaxSize()) {
                    ScreenColumn {
                        TabHeader(overline = "HOJE", title = "Bom dia", onOpenInstalacao = {})
                    }
                    NovoAgendamentoFab(
                        onClick = { abriuAgendamento++ },
                        modifier = Modifier.align(Alignment.BottomEnd),
                    )
                }
            }
        }

        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density

        // 1) Câmera à esquerda (40 dp) e barra de 3 botões à direita (48 dp).
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        for (rotulo in listOf("Instalação", "Novo agendamento") + MainTab.entries.map { it.label }) {
            val b = clickableWithText(rotulo).boundsInRoot
            assertTrue("'$rotulo' invadiu o recorte à esquerda: $b (livre >= $recortePx)", b.left >= recortePx - 0.5f)
            assertTrue("'$rotulo' invadiu a barra à direita: $b (livre <= ${tela.right - barraPx})", b.right <= tela.right - barraPx + 0.5f)
        }

        // 2) Celular virado: barra à esquerda (48 dp) e câmera à direita (40 dp).
        aplicarInsets(navEsquerdaDp = 48, cutoutDireitaDp = 40)
        for (rotulo in listOf("Instalação", "Novo agendamento") + MainTab.entries.map { it.label }) {
            val b = clickableWithText(rotulo).boundsInRoot
            assertTrue("'$rotulo' invadiu a barra à esquerda: $b (livre >= $barraPx)", b.left >= barraPx - 0.5f)
            assertTrue("'$rotulo' invadiu o recorte à direita: $b (livre <= ${tela.right - recortePx})", b.right <= tela.right - recortePx + 0.5f)
        }

        tocar(clickableWithText("Novo agendamento"), "Novo agendamento")
        assertEquals(1, abriuAgendamento)
        tocar(clickableWithText("Agenda"), "Agenda")
        assertEquals(Destination.Tab(MainTab.AGENDA), ultimoEstado?.destination)
    }

    @Test
    fun `AppShell com SubHeader protege seta de voltar do recorte e nao dobra respiro com ladosLivres`() {
        var voltou = 0
        montar {
            AppShell(state = AppNavigationState().navigate(Destination.Instalacao), onStateChange = {}) {
                SubHeader(title = "Instalação", onBack = { voltou++ })
                Box(Modifier.fillMaxWidth().ladosLivres()) {
                    Button(
                        onClick = {},
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Ação interna") }
                }
            }
        }

        val antesBotao = clickableWithText("Ação interna").boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)

        val seta = nodeWithDescription("Voltar")
        assertTrue(
            "seta de voltar precisa ficar fora do recorte da câmera: ${seta.boundsInRoot} (livre >= $recortePx)",
            seta.boundsInRoot.left >= recortePx - 0.5f,
        )
        val depoisBotao = clickableWithText("Ação interna").boundsInRoot
        assertEquals("ladosLivres dentro do AppShell não dobra o recorte da esquerda", antesBotao.left + recortePx, depoisBotao.left, 2f)
        assertEquals("ladosLivres dentro do AppShell não dobra a barra da direita", antesBotao.right - barraPx, depoisBotao.right, 2f)

        tocar(seta, "Voltar")
        assertEquals(1, voltou)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `AppShell no Android 15 com fonte 1_3x respeita recorte da camera em paisagem`() {
        var voltou = 0
        montar(fontScale = 1.3f) {
            AppShell(state = AppNavigationState().navigate(Destination.Instalacao), onStateChange = {}) {
                SubHeader(title = "Instalação", onBack = { voltou++ })
                ScreenColumn {
                    Button(
                        onClick = {},
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Conferir") }
                }
            }
        }

        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)

        val seta = nodeWithDescription("Voltar")
        val botao = clickableWithText("Conferir").boundsInRoot
        assertTrue("seta fora do recorte no Android 15: ${seta.boundsInRoot}", seta.boundsInRoot.left >= recortePx - 0.5f)
        assertTrue("botão fora do recorte e da barra: $botao", botao.left >= recortePx - 0.5f && botao.right <= tela.right - barraPx + 0.5f)
        tocar(seta, "Voltar")
        assertEquals(1, voltou)
    }

    @Test
    fun `DadosDanificadosTela respeita recorte da camera em paisagem sem dobrar barra lateral e clique funciona`() {
        val database = abrirBanco()
        montar {
            DadosDanificadosTela(
                db = database,
                dano = DanoNoBanco(hora = 1L, arquivo = "barber-flow.db.danificado-1"),
                restaurar = { _, _ -> RestoreCompletion.COMPLETE },
                zerar = { RestoreCompletion.COMPLETE },
            )
        }
        rolarAteOFim()
        val antesRestaurar = clickableWithText("Restaurar uma cópia").boundsInRoot
        val antesZerar = clickableWithText("Começar do zero").boundsInRoot

        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        rolarAteOFim()

        val restaurar = clickableWithText("Restaurar uma cópia").boundsInRoot
        val zerar = clickableWithText("Começar do zero")
        assertTrue("Restaurar fora do recorte e da barra: $restaurar", restaurar.left >= recortePx - 0.5f && restaurar.right <= tela.right - barraPx + 0.5f)
        assertTrue("Começar do zero fora do recorte e da barra: ${zerar.boundsInRoot}", zerar.boundsInRoot.left >= recortePx - 0.5f && zerar.boundsInRoot.right <= tela.right - barraPx + 0.5f)
        assertEquals("recorte da esquerda contado uma vez só", antesRestaurar.left + recortePx, restaurar.left, 2f)
        assertEquals("barra da direita contada uma vez só", antesZerar.right - barraPx, zerar.boundsInRoot.right, 2f)

        tocar(zerar, "Começar do zero")
        assertTrue("clique em Começar do zero abre a confirmação", texts().contains("Começar do zero?"))
    }

    @Test
    fun `DatabaseReadErrorScreen respeita recorte da camera em paisagem e clique tenta novamente`() {
        val database = abrirBanco()
        val attempts = AtomicInteger(0)
        val flows = OperationalDataFlows(
            services = {
                attempts.incrementAndGet()
                flow { throw SQLiteException("file is not a database") }
            },
            professionals = { database.dao().professionals() },
            clients = { database.dao().clients() },
            appointments = { database.dao().appointments() },
            workingHours = { database.dao().workingHours() },
            timeBlocks = { database.dao().timeBlocks() },
            messagingBindings = { database.dao().messagingBindings() },
            settings = { database.dao().settings() },
        )
        montar {
            OperationalApp(db = database, initialState = AppNavigationState(), dataFlows = flows)
        }
        esperar("tela de erro de leitura apareceu") { texts().contains("Tentar novamente") }
        rolarAteOFim()

        val antes = clickableWithText("Tentar novamente").boundsInRoot
        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        rolarAteOFim()

        val botao = clickableWithText("Tentar novamente")
        val b = botao.boundsInRoot
        assertTrue("Tentar novamente fora do recorte e da barra: $b", b.left >= recortePx - 0.5f && b.right <= tela.right - barraPx + 0.5f)
        assertEquals("recorte da esquerda contado uma vez só", antes.left + recortePx, b.left, 2f)
        assertEquals("barra da direita contada uma vez só", antes.right - barraPx, b.right, 2f)

        tocar(botao, "Tentar novamente")
        esperar("o clique em Tentar novamente refaz a leitura") { attempts.get() >= 2 }
    }

    private fun aplicarInsetsNaJanelaDeCima(
        cutoutEsquerdaDp: Int = 0,
        cutoutDireitaDp: Int = 0,
        navEsquerdaDp: Int = 0,
        navDireitaDp: Int = 0,
    ) {
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val insets = WindowInsetsCompat.Builder()
            .setInsets(
                WindowInsetsCompat.Type.displayCutout(),
                Insets.of((cutoutEsquerdaDp * density).toInt(), 0, (cutoutDireitaDp * density).toInt(), 0),
            )
            .setInsets(
                WindowInsetsCompat.Type.navigationBars(),
                Insets.of((navEsquerdaDp * density).toInt(), 0, (navDireitaDp * density).toInt(), 0),
            )
            .build()
        janela.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun noComTexto(texto: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
        } ?: error("nenhum nó com '$texto'; textos: ${texts()}")

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h533dp-xhdpi")
    fun `AgendaTimePickerDialog compacto em retrato configura SOFT_INPUT_ADJUST_RESIZE e heading no titulo`() {
        montar {
            AgendaTimePickerDialog(
                initialTime = LocalTime.of(14, 30),
                onDismiss = {},
                onSelect = {},
                title = "Outro horário",
            )
        }
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!
        @Suppress("DEPRECATION")
        val ajuste = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        assertEquals(
            "AgendaTimePickerDialog compacto deve configurar SOFT_INPUT_ADJUST_RESIZE mesmo fora do modo lado a lado",
            ajuste,
            janela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
        )
        assertTrue(
            "título do AgendaTimePickerDialog compacto precisa ter semântica heading()",
            noComTexto("Outro horário").config.contains(SemanticsProperties.Heading),
        )
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun `NovoAgendamentoScreen AlertDialog Novo cliente configura SOFT_INPUT_ADJUST_RESIZE`() {
        val database = abrirBanco()
        val zone = ZoneId.of("America/Sao_Paulo")
        val dados = AppData(
            services = listOf(ServiceEntity("s1", "Corte", 30, 5_000L)),
            professionals = listOf(ProfessionalEntity("p1", "Rafael")),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = (1..7).map { WorkingHoursEntity("w$it", "p1", it, 9 * 60, 18 * 60) },
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        montar {
            NovoAgendamentoScreen(
                db = database,
                data = dados,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                args = Destination.NovoAgendamento(),
                onBack = {},
            )
        }
        tocar(clickableWithText("Cadastrar novo cliente"), "Cadastrar novo cliente")
        assertTrue("diálogo Novo cliente deve abrir", texts().contains("Novo cliente"))
        assertTrue(
            "título 'Novo cliente' precisa ter semântica heading()",
            noComTexto("Novo cliente").config.contains(SemanticsProperties.Heading),
        )
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!
        @Suppress("DEPRECATION")
        val ajuste = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        assertEquals(
            "AlertDialog Novo cliente deve configurar SOFT_INPUT_ADJUST_RESIZE",
            ajuste,
            janela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
        )
    }

    @Test
    fun `TrocarClienteStep expoe heading e respeita recorte da camera em paisagem`() {
        montar {
            TrocarClienteStep(
                clients = listOf(
                    ClientEntity("c1", "Maria", "34991234567"),
                    ClientEntity("c2", "Carlos", "34998887766"),
                ),
                currentClientId = "c1",
                currentClientName = "Maria",
                serviceName = "Corte",
                professionalName = "Rafael",
                searchQuery = "",
                errorMessage = null,
                enabled = true,
                onSearchChange = {},
                onSelectClient = {},
                onBack = {},
            )
        }
        assertTrue(
            "'Trocar cliente' precisa ter semântica heading()",
            noComTexto("Trocar cliente").config.contains(SemanticsProperties.Heading),
        )
        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val voltar = nodeWithDescription("Voltar").boundsInRoot
        val item = clickableWithText("Carlos").boundsInRoot
        assertTrue("Voltar fora do recorte: $voltar", voltar.left >= recortePx - 0.5f)
        assertTrue(
            "item de cliente fora do recorte e da barra: $item",
            item.left >= recortePx - 0.5f && item.right <= tela.right - barraPx + 0.5f,
        )
    }

    @Test
    fun `EscolherClienteConteudo respeita recorte da camera em paisagem`() {
        montar {
            EscolherClienteConteudo(
                titulo = "Qual cliente?",
                candidatos = listOf(ClientEntity("c1", "Maria", "34991234567")),
                escolhido = "c1",
                ocupado = false,
                erro = null,
                onEscolher = {},
                onVoltar = {},
                onConfirmar = {},
            )
        }
        val tela = roots().first().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsets(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val voltar = nodeWithDescription("Voltar").boundsInRoot
        val confirmar = clickableWithText("Confirmar").boundsInRoot
        assertTrue("Voltar fora do recorte: $voltar", voltar.left >= recortePx - 0.5f)
        assertTrue(
            "Confirmar fora do recorte e da barra: $confirmar",
            confirmar.left >= recortePx - 0.5f && confirmar.right <= tela.right - barraPx + 0.5f,
        )
    }

    @Test
    fun `QualNumeroSheet respeita recorte da camera em paisagem`() {
        montar {
            QualNumeroSheet(
                contato = ContatoCelular(
                    contactId = 1L,
                    chave = "k-1",
                    nome = "Maria",
                    numeros = listOf(
                        NumeroContato("(34) 99123-4567", null, 2, null),
                        NumeroContato("(34) 3232-1100", null, 3, null),
                    ),
                ),
                onUsar = {},
                onCancelar = {},
            )
        }
        val folha = roots().last().boundsInRoot
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsetsNaJanelaDeCima(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val botao = clickableWithText("Usar este número").boundsInRoot
        assertTrue(
            "Usar este número fora do recorte e da barra: $botao (folha=$folha)",
            botao.left >= recortePx - 0.5f && botao.right <= folha.right - barraPx + 0.5f,
        )
    }

    @Test
    fun `RemarcarSheet expoe heading e respeita recorte da camera no resumo e ao remarcar`() {
        val database = abrirBanco()
        val zone = ZoneId.of("America/Sao_Paulo")
        val startMs = System.currentTimeMillis() + 2 * 86_400_000L
        val client = ClientEntity("c1", "Maria Silva", "34991234567")
        val professional = ProfessionalEntity("p1", "Rafael")
        val service = ServiceEntity("s1", "Corte", 30, 5_000L)
        val appointment = AppointmentEntity("a1", client.id, professional.id, service.id, startMs, startMs + 1_800_000L, "CONFIRMED")
        val dados = AppData(
            services = listOf(service),
            professionals = listOf(professional),
            clients = listOf(client),
            appointments = listOf(appointment),
            workingHours = (1..7).map { WorkingHoursEntity("w$it", professional.id, it, 9 * 60, 18 * 60) },
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        montar {
            RemarcarSheet(
                db = database,
                data = dados,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                appointmentId = appointment.id,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }
        assertTrue(
            "nome do cliente no resumo precisa ter semântica heading()",
            noComTexto("Maria Silva").config.contains(SemanticsProperties.Heading),
        )
        val recortePx = 40f * density
        val barraPx = 48f * density
        aplicarInsetsNaJanelaDeCima(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val folhaResumo = roots().last().boundsInRoot
        val botaoRemarcar = clickableWithText("Remarcar horário")
        assertTrue(
            "Remarcar horário fora do recorte e da barra: ${botaoRemarcar.boundsInRoot}",
            botaoRemarcar.boundsInRoot.left >= recortePx - 0.5f &&
                botaoRemarcar.boundsInRoot.right <= folhaResumo.right - barraPx + 0.5f,
        )

        tocar(botaoRemarcar, "Remarcar horário")
        assertTrue(
            "'Remarcar' precisa ter semântica heading()",
            noComTexto("Remarcar").config.contains(SemanticsProperties.Heading),
        )
        aplicarInsetsNaJanelaDeCima(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val folhaRemarcar = roots().last().boundsInRoot
        val voltar = nodeWithDescription("Voltar").boundsInRoot
        assertTrue("Voltar fora do recorte: $voltar", voltar.left >= recortePx - 0.5f)
        rolarAteOFim()
        val confirmar = clickableWithText("Confirmar novo horário").boundsInRoot
        assertTrue(
            "Confirmar novo horário fora do recorte e da barra: $confirmar",
            confirmar.width > 0f &&
                confirmar.left >= recortePx - 0.5f &&
                confirmar.right <= folhaRemarcar.right - barraPx + 0.5f,
        )
    }

    private fun rolavelDaFolha(): SemanticsNode? =
        roots().last().walk().firstOrNull {
            it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }

    private fun rolarFolhaPara(encontrar: () -> SemanticsNode) {
        rolavelDaFolha()?.let {
            val eixo = it.config[SemanticsProperties.VerticalScrollAxisRange]
            // Nunca passa excesso negativo ao nestedScroll do ModalBottomSheet (arrastaria a folha para baixo/Hidden).
            if (eixo.value() > 1f) {
                it.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -eixo.value())
                repeat(4) {
                    settle()
                    val resto = rolavelDaFolha()?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value() ?: 0f
                    if (resto <= 1f) return@let
                }
            }
        }
        repeat(12) {
            val folha = roots().last().boundsInRoot
            val b = encontrar().boundsInRoot
            if (b.width > 0f && b.height >= 47.5f * density && b.top >= folha.top - 0.5f && b.bottom <= folha.bottom + 0.5f) {
                return
            }
            val rolavel = rolavelDaFolha() ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(120f * density, falta))
            settle()
        }
    }

    @Test
    fun `ClienteDetalheSheet respeita recorte da camera em paisagem em DETALHE e CORRIGIR`() {
        val database = abrirBanco()
        val zone = ZoneId.of("America/Sao_Paulo")
        val now = System.currentTimeMillis()
        val client = ClientEntity("c1", "Bruno Lima", "34997023344")
        val b1 = MessagingBindingEntity(
            conversationId = "wa:1111",
            displayLabel = "Bruno Lima",
            clientId = client.id,
            paused = false,
            lastSeenAt = now - 600_000L,
            automationSince = now - 3_600_000L,
            blocked = false,
        )
        val b2 = MessagingBindingEntity(
            conversationId = "wa:2222",
            displayLabel = "Bruninho",
            clientId = client.id,
            paused = false,
            lastSeenAt = now - 300_000L,
            automationSince = now - 3_600_000L,
            blocked = false,
        )
        val bindingsList = listOf(b1, b2)
        val modelo = montarClientes(
            clients = listOf(client),
            bindings = bindingsList,
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
        )
        val detalhe = montarDetalhe(
            linha = modelo.linhas.first(),
            clients = listOf(client),
            bindings = bindingsList,
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            robo = RoboAgora.RESPONDE,
        )
        montar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = listOf(client),
                acoes = ClientesAcoes(database),
                bindings = ConversationBindings(database),
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        val recortePx = 40f * density
        val barraPx = 48f * density
        fun conferirDentro(
            etapa: String,
            esquerdaPx: Float,
            direitaLivrePx: Float,
            rotulo: String,
            encontrar: () -> SemanticsNode,
        ): SemanticsNode {
            rolarFolhaPara(encontrar)
            val folha = roots().last().boundsInRoot
            val no = encontrar()
            val b = no.boundsInRoot
            assertTrue(
                "[$etapa] '$rotulo' fora dos limites horizontais ($b em [$esquerdaPx, ${folha.right - direitaLivrePx}])",
                b.width > 0f &&
                    b.left >= esquerdaPx - 0.5f &&
                    b.right <= folha.right - direitaLivrePx + 0.5f,
            )
            assertTrue(
                "[$etapa] '$rotulo' precisa ficar visível verticalmente na folha ($b em $folha)",
                b.height >= 47.5f * density &&
                    b.top >= folha.top - 0.5f &&
                    b.bottom <= folha.bottom + 0.5f,
            )
            return no
        }

        // DETALHE — lado esquerdo com recorte (40 dp) e barra à direita (48 dp).
        aplicarInsetsNaJanelaDeCima(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        conferirDentro("DETALHE/esq", recortePx, barraPx, "Editar") { clickableWithText("Editar") }
        conferirDentro("DETALHE/esq", recortePx, barraPx, "Bloquear") { clickableWithText("Bloquear") }
        conferirDentro("DETALHE/esq", recortePx, barraPx, "Corrigir") { nodeWithDescription("Corrigir conversa Bruno Lima") }

        // DETALHE — celular virado: barra à esquerda (48 dp) e recorte à direita (40 dp).
        aplicarInsetsNaJanelaDeCima(navEsquerdaDp = 48, cutoutDireitaDp = 40)
        conferirDentro("DETALHE/dir", barraPx, recortePx, "Editar") { clickableWithText("Editar") }
        conferirDentro("DETALHE/dir", barraPx, recortePx, "Bloquear") { clickableWithText("Bloquear") }
        val botaoCorrigir = conferirDentro("DETALHE/dir", barraPx, recortePx, "Corrigir") { nodeWithDescription("Corrigir conversa Bruno Lima") }

        tocar(botaoCorrigir, "Corrigir conversa Bruno Lima")

        // CORRIGIR — câmera à esquerda (40 dp) e barra à direita (48 dp).
        aplicarInsetsNaJanelaDeCima(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        conferirDentro("CORRIGIR/esq", recortePx, barraPx, "Voltar") { nodeWithDescription("Voltar") }
        conferirDentro("CORRIGIR/esq", recortePx, barraPx, "É outro cliente") { clickableWithText("É outro cliente") }

        // CORRIGIR — celular virado: barra à esquerda (48 dp) e câmera à direita (40 dp).
        aplicarInsetsNaJanelaDeCima(navEsquerdaDp = 48, cutoutDireitaDp = 40)
        conferirDentro("CORRIGIR/dir", barraPx, recortePx, "Voltar") { nodeWithDescription("Voltar") }
        conferirDentro("CORRIGIR/dir", barraPx, recortePx, "É outro cliente") { clickableWithText("É outro cliente") }
    }
}
