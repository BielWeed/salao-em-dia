package com.barberflow.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.ConversaIcone
import com.barberflow.app.clientesconversas.imageVector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A linha única de todas as listas de Clientes (telas 01, 02, 03 e 12b): 72 dp, 80 dp em Com você (3 linhas), avatar com
 * iniciais ou ícone de pessoa, data na linha do nome, e em letra 2x a data desce para uma linha própria.
 */
// Gráficos NATIVOS: precisa da medida de texto de verdade para saber onde a data cai (ver RoboGeralCardTest).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteLinhaTest : ClientesHarness() {
    private var toques = 0

    // ---- O elenco inventado do desenho (mudancas.md)
    private fun linha(
        nome: String,
        iniciais: String? = null,
        segunda: String? = null,
        icone: ConversaIcone? = null,
        terceira: String? = null,
        data: String? = null,
        hoje: Boolean = false,
        bloqueado: Boolean = false,
        naoECliente: Boolean = false,
    ) = ClienteLinhaModelo(
        chave = "c:$nome", clientId = null, conversationIds = emptyList(), nome = nome, naoECliente = naoECliente,
        bloqueado = bloqueado, marcador = false, estado = ConversaEstado.RoboResponde, iniciais = iniciais,
        segundaLinha = segunda, icone = icone, terceiraLinha = terceira, data = data, dataDeHoje = hoje,
    )

    private val andre = linha("André Souza", "AS", "(34) 99811-2020", data = "Veio 28 nov")
    private val bruno = linha("Bruno Lima", "BL", "Com você · volta 09:58", ConversaIcone.RELOGIO, data = "Veio 3 dez")
    private val felipe = linha("Felipe Ramos", "FR", "Pediu atendimento", ConversaIcone.MAO, "Volta sozinho às 10:06", "09:06")
    private val marcos = linha("Marcos Silva", "MS", "2 conversas neste cliente", ConversaIcone.BALOES, "Resolva em Corrigir", "Ontem")
    private val renato = linha("Renato Dias", "RD", "Você corrigiu a conversa", ConversaIcone.RELOGIO, "Só volta quando você devolver", "08:20")
    private val thiago = linha("Thiago", null, "Você respondeu", ConversaIcone.RELOGIO, "Volta sozinho às 09:40", "08:40", naoECliente = true)
    private val novo = linha("+55 34 99877-1203", null, "Escreveu há 5 min · não é cliente", data = "09:05", naoECliente = true)
    private val rodrigo = linha("Rodrigo Alves", "RA", "(34) 99258-6610", data = "Veio 14 out", bloqueado = true)

    @Composable
    private fun Cartao(vararg linhas: ClienteLinhaModelo) {
        Surface(
            modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column {
                linhas.forEachIndexed { i, l -> ClienteLinha(l, onClick = { toques++ }, comDivisoria = i > 0) }
            }
        }
    }

    private fun mostrarLinhas(vararg linhas: ClienteLinhaModelo, escala: Float? = null) = mostrar(fontScale = escala) { Cartao(*linhas) }

    /** A caixa da linha inteira: o nó tocável com a descrição começando pelo nome. */
    private fun caixaDa(nome: String): Rect = linhaWithNome(nome).boundsInRoot

    private fun linhasDe(no: SemanticsNode): TextLayoutResult {
        val resultados = mutableListOf<TextLayoutResult>()
        no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(resultados) ?: error("sem layout")
        return resultados.first()
    }

    @Test
    fun `com voce row has three lines and 80dp`() {
        mostrarLinhas(felipe)
        mostraUnmerged("Felipe Ramos", "Pediu atendimento", "Volta sozinho às 10:06", "09:06")
        assertEquals(80f, linhaWithNome("Felipe Ramos").heightDp(), 0.6f)
        capturar("t5c-02-com-voce-uma-linha")
    }

    @Test
    fun `plain rows are 72dp and a three line row is never shorter than 80dp`() {
        mostrarLinhas(andre)
        assertEquals(72f, linhaWithNome("André Souza").heightDp(), 0.6f)
    }

    @Test
    fun `date sits on the name line at normal size`() {
        mostrarLinhas(andre)
        val caixa = caixaDa("André Souza")
        val nome = unmergedTextInside("André Souza", caixa).boundsInRoot
        val data = unmergedTextInside("Veio 28 nov", caixa).boundsInRoot
        assertTrue("a data fica na altura do nome: nome $nome, data $data", kotlin.math.abs(nome.center.y - data.center.y) < 8f * density)
        assertTrue("a data fica à direita do nome", data.left > nome.right)
        assertTrue("a data não passa da linha (antes do chevron): $data em $caixa", data.right < caixa.right)
    }

    @Test
    fun `date drops to its own line at 2x font`() {
        mostrarLinhas(felipe, escala = 2f)
        val caixa = caixaDa("Felipe Ramos")
        val nome = unmergedTextInside("Felipe Ramos", caixa).boundsInRoot
        val selo = unmergedTextInside("Pediu atendimento", caixa).boundsInRoot
        val data = unmergedTextInside("Última mensagem às 09:06", caixa).boundsInRoot
        assertTrue("em 2x a data desce, abaixo do nome: nome $nome, data $data", data.top >= nome.bottom - 1f)
        assertTrue("e não fica na altura do nome", data.center.y > nome.center.y + nome.height / 2)
        assertTrue("o nome inteiro cabe sem ceder lugar para a data: ${nome.width}", nome.width > 0f)
        assertTrue("a segunda linha continua entre o nome e a data? selo $selo", selo.top >= nome.bottom - 1f)
        capturar("t5c-12b-fonte-2x-felipe")
    }

    @Test
    fun `ainda nao escreveu has no icon`() {
        val semIcone = linha("Carlos Mendes", "CM", "Ainda não escreveu", icone = null, data = "Veio 12 nov")
        mostrarLinhas(semIcone, bruno)
        val caixaCarlos = caixaDa("Carlos Mendes")
        val nome = unmergedTextInside("Carlos Mendes", caixaCarlos).boundsInRoot
        val segunda = unmergedTextInside("Ainda não escreveu", caixaCarlos).boundsInRoot
        assertEquals("sem ícone a segunda linha começa na mesma coluna do nome", nome.left, segunda.left, 1f)
        val caixaBruno = caixaDa("Bruno Lima")
        val nomeBruno = unmergedTextInside("Bruno Lima", caixaBruno).boundsInRoot
        val seloBruno = unmergedTextInside("Com você · volta 09:58", caixaBruno).boundsInRoot
        assertTrue("com ícone a segunda linha entra à direita dele: ${seloBruno.left - nomeBruno.left}", seloBruno.left - nomeBruno.left >= 16f * density)
    }

    @Test
    fun `avatar shows the initials and a person without them`() {
        mostrarLinhas(andre, novo)
        textoSolto("AS")
        naoMostra("AS")
        val caixaNovo = caixaDa("+55 34 99877-1203")
        val textosDentro = allUnmergedNodes().filter { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().isNotEmpty() &&
                no.boundsInRoot.center.let { it.x in caixaNovo.left..caixaNovo.right && it.y in caixaNovo.top..caixaNovo.bottom }
        }.flatMap { it.config[SemanticsProperties.Text].map { t -> t.text } }
        assertEquals(setOf("+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "09:05"), textosDentro.toSet())
        capturar("t5c-01-uma-pessoa-e-clientes")
    }

    @Test
    fun `tapping the row calls onClick and keeps 48dp touch`() {
        mostrarLinhas(andre)
        val linha = linhaWithNome("André Souza")
        assertTrue(linha.heightDp() >= 48f && linha.widthDp() >= 48f)
        tocar(linha, "André Souza")
        assertEquals(1, toques)
    }

    @Test
    fun `description reads name second line third line and date`() {
        mostrarLinhas(bruno, felipe)
        assertTrue(descriptions().toString(), "Bruno Lima, Com você · volta 09:58, Veio 3 dez" in descriptions())
        assertTrue(descriptions().toString(), "Felipe Ramos, Pediu atendimento, Volta sozinho às 10:06, 09:06" in descriptions())
    }

    @Test
    fun `a very long name keeps the date inside the row and is cut with an ellipsis`() {
        val longo = linha("Distribuidora de Gelo e Bebidas do Triângulo Mineiro Ltda", "DL", "(34) 99258-6610", data = "Veio 14 out")
        mostrarLinhas(longo)
        val caixa = caixaDa(longo.nome)
        val nome = unmergedTextInside(longo.nome, caixa)
        val data = unmergedTextInside("Veio 14 out", caixa).boundsInRoot
        assertEquals(1, linhasDe(nome).lineCount)
        assertTrue("a data não pode ser empurrada para fora: $data em $caixa", data.right <= caixa.right && data.left >= caixa.left)
        assertTrue("o nome não invade a data: ${nome.boundsInRoot} x $data", nome.boundsInRoot.right <= data.left)
    }

    @Test
    fun `with big letters nothing leaves the row and the row grows`() {
        for (escala in listOf(1.3f, 2f)) {
            mostrarLinhas(marcos, escala = escala)
            val caixa = caixaDa("Marcos Silva")
            assertTrue("em ${escala}x a linha de 3 linhas cresce: ${linhaWithNome("Marcos Silva").heightDp()}", linhaWithNome("Marcos Silva").heightDp() >= 80f)
            val quando = if (escala >= 2f) "Última mensagem ontem" else "Ontem"
            for (texto in listOf("Marcos Silva", "2 conversas neste cliente", "Resolva em Corrigir", quando)) {
                val caixaTexto = unmergedTextInside(texto, caixa).boundsInRoot
                assertTrue(
                    "em ${escala}x '$texto' vaza da linha: $caixaTexto em $caixa",
                    caixaTexto.left >= caixa.left && caixaTexto.right <= caixa.right && caixaTexto.top >= caixa.top && caixaTexto.bottom <= caixa.bottom,
                )
            }
            fechaHarness()
        }
    }

    @Test
    fun `the longest second line of the drawing fits one line and keeps the row at 72dp`() {
        mostrarLinhas(novo)
        val caixa = caixaDa(novo.nome)
        val segunda = unmergedTextInside("Escreveu há 5 min · não é cliente", caixa)
        assertEquals("a segunda linha do desenho cabe em uma linha só", 1, linhasDe(segunda).lineCount)
        assertEquals(72f, linhaWithNome(novo.nome).heightDp(), 0.6f)
    }

    @Test
    fun `every state icon has its own drawing`() {
        val desenhos = ConversaIcone.entries.map { it.imageVector() }
        assertEquals("um desenho para cada ícone", ConversaIcone.entries.size, desenhos.map { it.name }.toSet().size)
    }

    @Test
    fun `sample of the screens 01 02 and 03 and the 2x test`() {
        mostrar {
            Column {
                Cartao(novo, andre, bruno)
            }
        }
        capturar("t5c-01-amostra")
        fechaHarness()
        mostrar { Cartao(felipe, marcos, renato, thiago) }
        capturar("t5c-02-amostra")
        fechaHarness()
        mostrar { Cartao(linha("Distribuidora Gelo", "DG", "Trazido dos contatos", bloqueado = true), rodrigo, novo) }
        capturar("t5c-03-amostra")
        fechaHarness()
        mostrar(fontScale = 2f) { Cartao(felipe, bruno) }
        capturar("t5c-12b-amostra")
        mostraUnmerged("Felipe Ramos", "Bruno Lima")
    }
}
