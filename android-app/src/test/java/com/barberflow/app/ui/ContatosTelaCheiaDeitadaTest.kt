package com.barberflow.app.ui

import androidx.compose.ui.geometry.Rect
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosCaminho
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosListaDialogo
import com.barberflow.app.contatos.ContatosPermissaoDialogo
import com.barberflow.app.contatos.ContatosResultadoDialogo
import com.barberflow.app.contatos.ConversaDoNovo
import com.barberflow.app.contatos.EfeitoDesfazer
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.LinhaImportacao
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.ReciboImportacao
import com.barberflow.app.contatos.ResultadoDesfazer
import com.barberflow.app.mensagens.ExemploConversaDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Celular deitado: a barra de 3 botões (48 dp, à direita) e o recorte da câmera (32 dp, à esquerda) não cobrem nenhum botão
 * das telas cheias. Sem inset lateral, nada sai do lugar. No 34 e no 35 (onde a janela do Dialog é preparada à mão).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class ContatosTelaCheiaDeitadaTest : ClientesHarness() {
    private class Fonte : ContatosFonte {
        override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
            listOf(ContatoCelular(1L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null)))),
            false,
        )
    }

    private fun lista() {
        mostrar { ContatosListaDialogo(Fonte(), emptyList(), emptyList(), onSalvar = {}, onFechar = {}) }
    }

    private fun permissao() {
        mostrar { ContatosPermissaoDialogo(ContatosCaminho.TRAZER, onLiberada = {}, onFechar = {}) }
        settle()
        // Em tela baixa o rodapé rola junto do conteúdo; rola até o fim para conferir Voltar, Continuar e Agora não juntos.
        rolarLista(2000f)
    }

    private fun resultado() {
        mostrar {
            ContatosResultadoDialogo(
                ReciboImportacao(listOf(LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU))),
                previsao = { EfeitoDesfazer(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()) },
                desfazer = { ResultadoDesfazer.Falhou },
                onVerClientes = {},
                onFechar = {},
            )
        }
        settle()
        // Em tela baixa (360 dp) o rodapé rola junto na LazyColumn; rola até o fim para compor e conferir "Ver clientes".
        rolarLista(2000f)
    }

    private fun exemplo() {
        mostrar { ExemploConversaDialog(initialStylePresetId = "", busy = false, onUseStyle = {}, onDismiss = {}) }
        settle()
        // Em tela baixa (360 dp) o painel inferior rola junto; revela tudo e rola até o fim antes de medir.
        clicar("Mostrar tudo")
        settle()
        rolarLista(10_000f)
    }

    private fun caixasDaLista() = listOf(
        nodeWithDescription("Voltar").boundsInRoot,
        nodeWithDescription("Cliente, Carlos Mendes").boundsInRoot,
        nodeWithDescription("Bloquear, Carlos Mendes").boundsInRoot,
        clickableWithText("Salvar escolhas").boundsInRoot,
    )

    private fun caixasDaPermissao() = listOf(
        nodeWithDescription("Voltar").boundsInRoot,
        clickableWithText("Continuar").boundsInRoot,
        clickableWithText("Agora não").boundsInRoot,
    )

    private fun caixasDoResultado(): List<Rect> {
        rolarLista(2000f)
        return listOf(
            nodeWithDescription("Fechar").boundsInRoot,
            clickableWithText("Ver clientes").boundsInRoot,
        )
    }

    private fun caixasDoExemplo(): List<Rect> {
        rolarLista(10_000f)
        return listOf(
            nodeWithDescription("Voltar").boundsInRoot,
            clickableWithText("Fechar").boundsInRoot,
            clickableWithText("Usar este estilo").boundsInRoot,
        )
    }

    private fun aplicar(esquerda: Int, direita: Int) {
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(esquerda, 0, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, direita, 0))
            .build()
        janela.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun confere(abrir: () -> Unit, caixas: () -> List<Rect>) {
        abrir()
        settle()
        val antes = caixas()
        aplicar(0, 0)
        assertEquals("sem inset lateral nada sai do lugar", antes, caixas())

        val esquerda = (32 * density).toInt()
        val direita = (48 * density).toInt()
        aplicar(esquerda, direita)
        val tela = roots().last().boundsInRoot
        val depois = caixas()
        for (caixa in depois) {
            assertTrue("o recorte cobre $caixa (livre a partir de $esquerda)", caixa.left >= esquerda - 0.5f)
            assertTrue("a barra lateral cobre $caixa (livre até ${tela.right - direita})", caixa.right <= tela.right - direita + 0.5f)
        }
        // Sem somar em dobro: o que encostava na margem direita anda exatamente a largura da barra.
        val maisADireita = antes.indices.maxBy { antes[it].right }
        assertEquals("o respiro da direita é contado uma vez só", antes[maisADireita].right - direita, depois[maisADireita].right, 2f)
    }

    @Test
    fun `list keeps clear of the side bars on android 14`() = confere(::lista, ::caixasDaLista)

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `list keeps clear of the side bars on android 15`() = confere(::lista, ::caixasDaLista)

    @Test
    fun `permission screen keeps clear of the side bars on android 14`() = confere(::permissao, ::caixasDaPermissao)

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `permission screen keeps clear of the side bars on android 15`() = confere(::permissao, ::caixasDaPermissao)

    @Test
    fun `result screen keeps clear of the side bars on android 14`() = confere(::resultado, ::caixasDoResultado)

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `result screen keeps clear of the side bars on android 15`() = confere(::resultado, ::caixasDoResultado)

    @Test
    fun `conversation example keeps clear of the side bars on android 14`() = confere(::exemplo, ::caixasDoExemplo)

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `conversation example keeps clear of the side bars on android 15`() = confere(::exemplo, ::caixasDoExemplo)
}
