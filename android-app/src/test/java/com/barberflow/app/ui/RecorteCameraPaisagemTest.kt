package com.barberflow.app.ui

import android.content.Context
import android.content.res.Configuration
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.screens.NovoAgendamentoFab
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
}
