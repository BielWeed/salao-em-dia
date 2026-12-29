package com.barberflow.app.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.ui.theme.BarberTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Activity de teste das peças e da tela Clientes com conversas. Mostra o que o teste pedir, no tema do app, sobre o fundo
 * da tela (`background`), com a letra na escala pedida (1,3x e 2x são testadas nas telas 12 e 12b do desenho).
 * Base: `ClientesSheetBusyTestActivity` e `ShellTestActivity`; a diferença é que aqui entra só a peça, sem o app inteiro.
 */
class ClientesHarnessActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val scale = fontScale
        if (scale != null) {
            applyOverrideConfiguration(Configuration(newBase.resources.configuration).apply { fontScale = scale })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        val scale = fontScale
        setContent {
            BarberTheme {
                val density = LocalDensity.current
                val config = LocalConfiguration.current
                val moldura: @Composable () -> Unit = {
                    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(top = 16.dp)) { content() }
                }
                if (scale != null && density.fontScale != scale) {
                    CompositionLocalProvider(
                        LocalConfiguration provides Configuration(config).apply { fontScale = scale },
                        LocalDensity provides Density(density.density, scale),
                    ) { moldura() }
                } else {
                    moldura()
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
 * Lê a peça pela árvore de acessibilidade do Compose (sem biblioteca de teste nova, como o resto da suíte). Cada teste
 * chama [mostrar] com o conteúdo e a escala da letra; [clicar], [texts], [nodeWithText] e [nodeWithDescription] leem
 * e tocam o que o aparelho mostraria.
 */
abstract class ClientesHarness {
    protected lateinit var activity: ClientesHarnessActivity
    private var controller: ActivityController<ClientesHarnessActivity>? = null
    private var escalaAnimacaoAnterior: Float = 1f
    protected open val desabilitarAnimacoes: Boolean = true

    @Before
    fun abreHarness() {
        if (desabilitarAnimacoes) {
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            escalaAnimacaoAnterior = Settings.Global.getFloat(
                resolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
            // Sem animação contínua o indicador indeterminado (salvando = true) não estoura o heap do Recomposer no Robolectric.
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        }
        ClientesHarnessActivity.fontScale = null
        ClientesHarnessActivity.contentProvider = null
    }

    @After
    fun fechaHarness() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ClientesHarnessActivity.contentProvider = null
        ClientesHarnessActivity.fontScale = null
        if (desabilitarAnimacoes) {
            Settings.Global.putFloat(
                RuntimeEnvironment.getApplication().contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                escalaAnimacaoAnterior,
            )
        }
    }

    protected fun mostrar(fontScale: Float? = null, content: @Composable () -> Unit): ClientesHarnessActivity {
        ClientesHarnessActivity.fontScale = fontScale
        ClientesHarnessActivity.contentProvider = content
        val started = Robolectric.buildActivity(ClientesHarnessActivity::class.java)
        controller = started
        activity = started.get()
        started.setup()
        settle()
        return activity
    }

    /** Gira a tela: a activity é destruída e recriada com o estado salvo (`rememberSaveable`), como a rotação do aparelho. */
    protected fun recriar() {
        val aberto = checkNotNull(controller) { "nada aberto para recriar" }
        aberto.recreate()
        activity = aberto.get()
        settle()
    }

    /** Gira o aparelho: a Activity é destruída e recriada com o estado salvo (é o que `rememberSaveable` tem de guardar). */
    protected fun girar(): ClientesHarnessActivity {
        val atual = requireNotNull(controller) { "mostre a tela antes de girar" }
        atual.recreate()
        activity = atual.get()
        settle()
        return activity
    }

    protected val density: Float get() = activity.resources.displayMetrics.density

    /** Anda o relógio e esvazia a medida pendente do Compose (o Robolectric nunca desenha). Ver `ShellHarness.settle`. */
    protected fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        windows().mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    private fun windows(): List<View> =
        (listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView })
            .filter { it.isAttachedToWindow }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    /** A janela principal e cada diálogo aberto, na ordem em que abriram. */
    @OptIn(InternalComposeUiApi::class)
    protected fun roots(): List<SemanticsNode> =
        windows().mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }.also { check(it.isNotEmpty()) { "Compose não montou" } }

    protected fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence { yield(this@walk); children.forEach { yieldAll(it.walk()) } }

    protected fun allNodes(): List<SemanticsNode> = roots().flatMap { it.walk().toList() }

    /** A árvore SEM fundir os filhos: aqui cada texto é um nó próprio (com o layout, a caixa e as linhas dele). */
    @OptIn(InternalComposeUiApi::class)
    protected fun allUnmergedNodes(): List<SemanticsNode> =
        windows().mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }.flatMap { it.walk().toList() }

    /** O nó de texto próprio (árvore sem fundir) com este texto exato cuja caixa fica DENTRO de [dentro]. */
    protected fun unmergedTextInside(texto: String, dentro: androidx.compose.ui.geometry.Rect): SemanticsNode =
        allUnmergedNodes().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto &&
                no.boundsInRoot.center.let { it.x in dentro.left..dentro.right && it.y in dentro.top..dentro.bottom }
        } ?: error("nenhum texto '$texto' dentro de $dentro")

    protected fun texts(): List<String> =
        allNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    protected fun textosUnmerged(): List<String> =
        allUnmergedNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    protected fun descriptions(): List<String> =
        allNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    protected fun mostra(vararg esperados: String) {
        val on = texts()
        for (texto in esperados) assertTrue("esperava '$texto' na tela; tem: $on", on.any { it == texto })
    }

    protected fun naoMostra(vararg inesperados: String) {
        val on = texts()
        for (texto in inesperados) assertFalse("não esperava '$texto' na tela; tem: $on", on.any { it == texto })
    }

    protected fun mostraUnmerged(vararg esperados: String) {
        val on = textosUnmerged()
        for (texto in esperados) assertTrue("esperava '$texto' na árvore sem mesclar; tem: $on", on.any { it == texto })
    }

    protected fun naoMostraUnmerged(vararg inesperados: String) {
        val on = textosUnmerged()
        for (texto in inesperados) assertFalse("não esperava '$texto' na árvore sem mesclar; tem: $on", on.any { it == texto })
    }

    protected fun linhaWithNome(nome: String): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it == nome || it.startsWith("$nome, ")
                }
        } ?: error("nenhuma linha de cliente '$nome' na tela; descrições: ${descriptions()}")

    protected fun clicarLinha(nome: String) = tocar(linhaWithNome(nome), nome)

    /** O nó (já com os filhos fundidos) que tem este texto exato, de dentro dele ou dele mesmo. */
    protected fun nodeWithText(texto: String): SemanticsNode =
        nodeWithTextOrNull(texto) ?: error("nenhum nó com o texto '$texto'; textos: ${texts()}")

    protected fun nodeWithTextOrNull(texto: String): SemanticsNode? =
        allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == texto } }

    protected fun nodeWithDescription(descricao: String): SemanticsNode =
        nodeWithDescriptionOrNull(descricao) ?: error("nenhum nó com a descrição '$descricao'; descrições: ${descriptions()}")

    protected fun nodeWithDescriptionOrNull(descricao: String): SemanticsNode? =
        allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d == descricao } }

    protected fun SemanticsNode.role(): Role? = config.getOrNull(SemanticsProperties.Role)

    protected fun SemanticsNode.isEnabled(): Boolean = !config.contains(SemanticsProperties.Disabled)

    protected fun SemanticsNode.widthDp(): Float = size.width / density

    protected fun SemanticsNode.heightDp(): Float = size.height / density

    /** O primeiro nó tocável (com OnClick) que contém este texto, de cima para baixo na janela mais recente. */
    protected fun clickableWithText(texto: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } }
        } ?: error("nenhum botão '$texto' na tela; tem: ${texts()}")

    protected fun clicar(texto: String) = tocar(clickableWithText(texto), texto)

    /** O nó de filtro (aba com [Role.Tab]) cuja descrição é [nome] ou começa com "$nome, ", na janela mais recente. */
    protected fun filtroTab(nome: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.role() == Role.Tab &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { desc ->
                    desc == nome || desc.startsWith("$nome, ")
                }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")

    protected fun clicarFiltro(nome: String) = tocar(filtroTab(nome), nome)

    protected fun tocar(node: SemanticsNode, nome: String) {
        val acao = node.config.getOrNull(SemanticsActions.OnClick)?.action ?: error("'$nome' não é tocável")
        check(acao.invoke()) { "o botão '$nome' recusou o toque" }
        settle()
    }

    /**
     * Foto da tela atual, em PNG, para comparar com o desenho. Só tira quando a variável de ambiente `BF_CAPTURAS` aponta uma
     * pasta (em NATIVE, que desenha de verdade); sem ela não faz nada, então não pesa na suíte nem deixa arquivo no projeto.
     * Diálogos abertos entram por cima, centralizados, com o fundo escurecido como o aparelho faz.
     */
    protected fun capturar(nome: String) {
        val pasta = System.getenv("BF_CAPTURAS")?.takeIf { it.isNotBlank() } ?: return
        settle()
        val principal = activity.window.decorView
        val bitmap = Bitmap.createBitmap(principal.width, principal.height, Bitmap.Config.ARGB_8888)
        val tela = Canvas(bitmap)
        tela.drawColor(AndroidColor.WHITE)
        principal.draw(tela)
        for (janela in windows().drop(1)) {
            tela.drawColor(AndroidColor.argb(0x8C, 0x16, 0x18, 0x1B))
            tela.save()
            tela.translate(((principal.width - janela.width) / 2f), ((principal.height - janela.height) / 2f))
            janela.draw(tela)
            tela.restore()
        }
        val arquivo = java.io.File(pasta, "$nome.png")
        arquivo.parentFile?.mkdirs()
        arquivo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** O nó de texto próprio com este texto exato; o primeiro, se houver vários. */
    protected fun textoSolto(texto: String): SemanticsNode =
        allUnmergedNodes().firstOrNull { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto }
            ?: error("nenhum texto '$texto'; textos: ${texts()}")

    protected fun layoutMedido(no: SemanticsNode): TextLayoutResult {
        val resultados = mutableListOf<TextLayoutResult>()
        no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(resultados) ?: error("sem layout")
        return resultados.first()
    }

    /**
     * O texto aparece INTEIRO (gráficos NATIVOS): sem reticências, sem linha que não coube, sem letra para fora e sem palavra
     * partida no meio (quebrar entre palavras ou depois do hífen vale).
     */
    protected fun confereInteiro(no: SemanticsNode, onde: String) {
        val layout = layoutMedido(no)
        val texto = layout.layoutInput.text.text
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        assertTrue(
            "$onde: '$texto' cortado (caixa=${layout.size} linhas=${layout.lineCount})",
            !layout.didOverflowHeight && maiorLinha <= layout.size.width + 1f && linhas.none { layout.isLineEllipsized(it) } &&
                layout.getLineEnd(layout.lineCount - 1) == texto.length,
        )
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            assertFalse(
                "$onde: palavra partida em '$texto' na posição $fim",
                fim in 1 until texto.length && texto[fim - 1].isLetterOrDigit() && texto[fim].isLetterOrDigit(),
            )
        }
    }

    /** Arrasta a lista (o nó que rola de cima a baixo) [dy] pixels para o fim. */
    protected fun rolarLista(dy: Float) {
        val lista = allNodes().first {
            it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }
        lista.config[SemanticsActions.ScrollBy].action!!.invoke(0f, dy)
        settle()
    }

    /** Todo nó tocável da tela com a altura e a largura que o dedo alcança. */
    protected fun tocaveis(): List<SemanticsNode> =
        allNodes().filter { it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsProperties.ToggleableState) }

    /** Perto da meia-noite o 'hoje' do teste e o do app podem divergir: pula o teste nessa janela. */
    protected fun assumeNotNearMidnight(zone: ZoneId) {
        val now = ZonedDateTime.now(zone)
        val minutesToMidnight = Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMinutes()
        Assume.assumeTrue("perto da meia-noite o 'hoje' do teste e o do app podem divergir", minutesToMidnight > 20)
    }
}

/** AppData falso para as telas (T7): só o que o teste pedir, o resto vazio. Os nomes são do elenco inventado do desenho. */
internal fun fakeAppData(
    clients: List<ClientEntity> = emptyList(),
    bindings: List<MessagingBindingEntity> = emptyList(),
    zone: ZoneId = ZoneId.of("America/Sao_Paulo"),
): AppData = AppData(
    services = emptyList(),
    professionals = emptyList(),
    clients = clients,
    appointments = emptyList(),
    workingHours = emptyList(),
    timeBlocks = emptyList(),
    messagingBindings = bindings,
    botSettings = null,
    zone = zone,
)
