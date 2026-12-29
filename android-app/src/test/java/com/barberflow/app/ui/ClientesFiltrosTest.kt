package com.barberflow.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.barberflow.app.clientesconversas.ClientesFiltros
import com.barberflow.app.clientesconversas.FiltroClientes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Os três filtros de Clientes (Todos, Com você, Bloqueados): a fileira rola de lado, o número nunca vaza do filtro (tela 12),
 * some quando a leitura deu erro (02d) ou quando é zero (02c, 03b) e cada filtro tem 48 dp de toque.
 */
// Gráficos NATIVOS: a medida do texto tem de ser a de verdade para provar que nada vaza (ver RoboGeralCardTest).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesFiltrosTest : ClientesHarness() {
    private val escolhidos = mutableListOf<FiltroClientes>()

    private fun filtros(
        escolhido: FiltroClientes = FiltroClientes.TODOS,
        comVoce: Int? = 6,
        bloqueados: Int? = 3,
        escala: Float? = null,
    ) = mostrar(fontScale = escala) {
        ClientesFiltros(
            filtro = escolhido,
            comVoce = comVoce,
            bloqueados = bloqueados,
            onFiltro = { escolhidos += it },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    private val nomes = listOf("Todos", "Com você", "Bloqueados")

    /** O nó tocável do filtro: o que tem o papel de aba e a descrição do filtro ("Todos", "Com você, 6"...). */
    private fun chip(nome: String): SemanticsNode =
        tocaveis().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("o filtro '$nome' não está na tela; descrições: ${descriptions()}")

    private fun mostraSemMesclar(vararg esperados: String) {
        val on = allUnmergedNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        for (texto in esperados) assertTrue("esperava '$texto' na árvore sem mesclar; tem: $on", on.any { it == texto })
    }

    private fun layoutDoTexto(no: SemanticsNode): TextLayoutResult {
        val resultados = mutableListOf<TextLayoutResult>()
        no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(resultados) ?: error("sem layout")
        return resultados.first()
    }

    @Test
    fun `shows the three filters with counts and the chosen one selected`() {
        filtros(escolhido = FiltroClientes.COM_VOCE)
        naoMostra("Todos", "Com você", "6", "Bloqueados", "3")
        mostraSemMesclar("Todos", "Com você", "6", "Bloqueados", "3")
        assertEquals(true, chip("Com você").config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, chip("Todos").config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, chip("Bloqueados").config.getOrNull(SemanticsProperties.Selected))
        capturar("t5b-02-filtros-com-voce")
    }

    @Test
    fun `descriptions read the name and the count like com voce 6`() {
        filtros()
        assertTrue("Com você, 6" in descriptions())
        assertTrue("Bloqueados, 3" in descriptions())
        assertTrue("Todos" in descriptions())
    }

    @Test
    fun `touching a filter reports that filter`() {
        filtros()
        tocar(chip("Bloqueados"), "Bloqueados")
        tocar(chip("Com você"), "Com você")
        assertEquals(listOf(FiltroClientes.BLOQUEADOS, FiltroClientes.COM_VOCE), escolhidos)
    }

    @Test
    fun `error hides counts`() {
        filtros(comVoce = null, bloqueados = null)
        naoMostra("Todos", "Com você", "Bloqueados", "6", "3", "0")
        mostraSemMesclar("Todos", "Com você", "Bloqueados")
        assertTrue("Com você" in descriptions())
        assertTrue("Bloqueados" in descriptions())
        assertTrue("sem número com erro, nem na descrição: ${descriptions()}", descriptions().none { it.any(Char::isDigit) })
        capturar("t5b-02d-filtros-erro")
    }

    @Test
    fun `zero shows no number like the empty screens 02c and 03b`() {
        filtros(escolhido = FiltroClientes.COM_VOCE, comVoce = 0, bloqueados = 3)
        naoMostra("Com você", "3", "0")
        mostraSemMesclar("Com você", "3")
        assertTrue("Com você" in descriptions())
        capturar("t5b-02c-filtros-zero")
    }

    @Test
    fun `every filter keeps 48dp touch`() {
        filtros()
        for (nome in nomes) {
            val no = chip(nome)
            assertTrue("$nome precisa de 48dp de altura; veio ${no.heightDp()}", no.heightDp() >= 48f)
            assertTrue("$nome precisa de 48dp de largura; veio ${no.widthDp()}", no.widthDp() >= 48f)
        }
    }

    @Test
    fun `two digit counts at 1_3x never overflow a chip`() {
        filtros(escolhido = FiltroClientes.BLOQUEADOS, comVoce = 12, bloqueados = 25, escala = 1.3f)
        for ((nome, numero) in listOf("Com você" to "12", "Bloqueados" to "25")) {
            val caixa = chip(nome).boundsInRoot
            for (texto in listOf(nome, numero)) {
                val no = unmergedTextInside(texto, caixa)
                val layout = layoutDoTexto(no)
                assertEquals("'$texto' não pode quebrar de linha", 1, layout.lineCount)
                assertTrue(
                    "'$texto' vaza do filtro '$nome': texto ${no.boundsInRoot}, filtro $caixa",
                    no.boundsInRoot.left >= caixa.left && no.boundsInRoot.right <= caixa.right,
                )
            }
        }
        capturar("t5b-12-filtros-1_3x")
    }

    @Test
    fun `the row scrolls sideways when the letter is big and the chosen filter comes into view`() {
        filtros(escolhido = FiltroClientes.BLOQUEADOS, comVoce = 12, bloqueados = 25, escala = 2f)
        val rolagem = allNodes().firstOrNull { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
            ?: error("a fileira de filtros não rola de lado")
        val faixa = rolagem.config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("com letra 2x a fileira passa da tela e precisa rolar (máx ${faixa.maxValue()})", faixa.maxValue() > 0f)
        assertTrue("o filtro escolhido (Bloqueados) tem de aparecer: rolagem ${faixa.value()}", faixa.value() > 0f)
        val bloqueados = chip("Bloqueados").boundsInRoot
        val tela = roots().first().boundsInRoot
        assertTrue("Bloqueados tem de caber inteiro na tela: $bloqueados em $tela", bloqueados.right <= tela.right && bloqueados.left >= tela.left)
        capturar("t5b-12b-filtros-2x")
    }

    @Test
    fun `at normal letter size the row does not need to scroll`() {
        filtros()
        val rolagem = allNodes().first { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
        assertEquals(0f, rolagem.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue(), 0.5f)
    }

    @Test
    fun `sample of the test screen 12 with the row at four sizes`() {
        mostrar { filtros4() }
        naoMostra("4", "12", "25")
        mostraSemMesclar("4", "12", "25")
        capturar("t5b-12-amostra")
    }

    @androidx.compose.runtime.Composable
    private fun filtros4() {
        val d = LocalDensity.current
        Column {
            ClientesFiltros(FiltroClientes.TODOS, 4, 3, {}, Modifier.fillMaxWidth())
            ClientesFiltros(FiltroClientes.COM_VOCE, 12, 25, {}, Modifier.fillMaxWidth())
            CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * 1.3f)) {
                ClientesFiltros(FiltroClientes.BLOQUEADOS, 12, 25, {}, Modifier.fillMaxWidth())
            }
        }
    }
}
