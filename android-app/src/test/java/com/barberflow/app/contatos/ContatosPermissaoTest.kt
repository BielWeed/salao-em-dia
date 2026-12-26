package com.barberflow.app.contatos

import androidx.compose.runtime.saveable.SaverScope
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A permissão de ler os contatos (T11): o que cada resposta do Android leva a mostrar, e a garantia de que o app só pede
 * quando a dona toca em "Continuar" (ou em "Tentar de novo"), nunca ao abrir a tela. O pedido e a configuração do
 * celular são de mentira aqui: o teste só conta quantas vezes o app pediu.
 */
@RunWith(RobolectricTestRunner::class)
class ContatosPermissaoTest {
    /** O celular de mentira: o que o Android diria em cada momento e o que o app fez com ele. */
    private class Celular(
        var concedida: Boolean = false,
        var androidAindaPergunta: Boolean = false,
        pediuAntes: Boolean = false,
        var pedidoFalha: Boolean = false,
    ) : PediuAntes {
        var pedidos = 0
        var aberturasDeConfiguracao = 0
        var configuracaoAbre = true

        override var pediuAntes: Boolean = pediuAntes

        fun controle(pedido: PedidoDePermissao = PedidoDePermissao()) = ContatosPermissaoControle(
            pedido = pedido,
            concedida = { concedida },
            podePerguntarDeNovo = { androidAindaPergunta },
            memoria = this,
            pedir = {
                if (pedidoFalha) error("o celular não abriu a janela")
                pedidos++
            },
            abrirConfiguracoes = { aberturasDeConfiguracao++; configuracaoAbre },
        )
    }

    // ---- girar com a janela do Android aberta

    /** O que o giro faz com o pedido: passa pelo estado salvo da tela e volta num objeto novo. */
    private fun girado(pedido: PedidoDePermissao): PedidoDePermissao {
        val salvo = with(PedidoDePermissao.Saver) { SaverScope { true }.save(pedido) }!!
        return PedidoDePermissao.Saver.restore(salvo)!!
    }

    @Test fun `denying for good after turning with the system dialog open goes to the settings steps`() {
        val celular = Celular(androidAindaPergunta = true, pediuAntes = true)
        val pedido = PedidoDePermissao()
        celular.controle(pedido).aoContinuar()

        val depoisDoGiro = celular.controle(girado(pedido))
        celular.androidAindaPergunta = false
        depoisDoGiro.aoResponder(concedida = false)

        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, depoisDoGiro.tela)
    }

    @Test fun `turning on tentar de novo stays there and the second silent denial goes to the settings steps`() {
        val celular = Celular()
        val pedido = PedidoDePermissao()
        celular.controle(pedido).apply { aoContinuar(); aoResponder(concedida = false) }

        val depoisDoGiro = celular.controle(girado(pedido))
        assertEquals(ContatosPermissaoTela.NEGOU_UMA_VEZ, depoisDoGiro.tela)
        depoisDoGiro.aoContinuar()
        depoisDoGiro.aoResponder(concedida = false)
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, depoisDoGiro.tela)
    }

    // ---- a máquina de estado pura

    @Test fun `already granted opens the list without any explanation`() {
        assertEquals(
            ContatosPermissaoTela.LIBERADA,
            telaAoEntrar(concedida = true, pediuAntes = false, podePerguntarDeNovo = false),
        )
        assertEquals(
            ContatosPermissaoTela.LIBERADA,
            telaAoEntrar(concedida = true, pediuAntes = true, podePerguntarDeNovo = true),
        )
    }

    @Test fun `first time shows the explanation`() {
        assertEquals(
            ContatosPermissaoTela.EXPLICACAO,
            telaAoEntrar(concedida = false, pediuAntes = false, podePerguntarDeNovo = false),
        )
    }

    @Test fun `denied once before and the system still asks shows the explanation again, before any new request`() {
        assertEquals(
            ContatosPermissaoTela.EXPLICACAO,
            telaAoEntrar(concedida = false, pediuAntes = true, podePerguntarDeNovo = true),
        )
    }

    @Test fun `asked before and the system no longer asks goes straight to the settings steps`() {
        // Negou de vez, ou deu e tirou nas configurações: em os dois casos a janela do Android não aparece mais.
        assertEquals(
            ContatosPermissaoTela.NEGOU_DE_VEZ,
            telaAoEntrar(concedida = false, pediuAntes = true, podePerguntarDeNovo = false),
        )
    }

    @Test fun `answers map to the three screens`() {
        assertEquals(ContatosPermissaoTela.LIBERADA, telaAposResposta(concedida = true, podePerguntarDeNovo = false))
        assertEquals(ContatosPermissaoTela.LIBERADA, telaAposResposta(concedida = true, podePerguntarDeNovo = true))
        assertEquals(ContatosPermissaoTela.NEGOU_UMA_VEZ, telaAposResposta(concedida = false, podePerguntarDeNovo = true))
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, telaAposResposta(concedida = false, podePerguntarDeNovo = false))
    }

    // ---- o controle: só pede quando a dona toca

    @Test fun `never asks before continuar`() {
        val celular = Celular()
        val controle = celular.controle()
        assertEquals(ContatosPermissaoTela.EXPLICACAO, controle.tela)
        repeat(3) { controle.aoVoltarAoApp() }
        controle.aoAbrirConfiguracoes()
        assertEquals("abrir, voltar ao app e abrir a configuração não pedem nada", 0, celular.pedidos)
        assertFalse("nem guardam que pediu", celular.pediuAntes)

        controle.aoContinuar()
        assertEquals(1, celular.pedidos)
        assertFalse("abrir a janela não marca nada: só a resposta do Android diz se foi negado", celular.pediuAntes)
    }

    @Test fun `granted permission at entry never asks and never marks that it asked`() {
        val celular = Celular(concedida = true)
        val controle = celular.controle()
        assertEquals(ContatosPermissaoTela.LIBERADA, controle.tela)
        controle.aoContinuar()
        assertEquals(0, celular.pedidos)
        assertFalse(celular.pediuAntes)
    }

    @Test fun `granted while the explanation was open opens the list on continuar without asking again`() {
        val celular = Celular()
        val controle = celular.controle()
        celular.concedida = true
        controle.aoContinuar()
        assertEquals(ContatosPermissaoTela.LIBERADA, controle.tela)
        assertEquals(0, celular.pedidos)
    }

    @Test fun `denied once shows tentar de novo`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        celular.androidAindaPergunta = true
        controle.aoResponder(concedida = false)
        assertEquals(ContatosPermissaoTela.NEGOU_UMA_VEZ, controle.tela)

        controle.aoContinuar()
        assertEquals("Tentar de novo pergunta outra vez", 2, celular.pedidos)
    }

    @Test fun `denied for good shows the four steps and does not ask any more`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        celular.androidAindaPergunta = true
        controle.aoResponder(concedida = false)
        controle.aoContinuar()
        celular.androidAindaPergunta = false
        controle.aoResponder(concedida = false)
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)

        controle.aoContinuar()
        assertEquals("na tela das configurações não se pede mais", 2, celular.pedidos)
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)
    }

    @Test fun `returning with permission opens the list by itself`() {
        val celular = Celular(pediuAntes = true)
        val controle = celular.controle()
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)

        controle.aoAbrirConfiguracoes()
        assertEquals(1, celular.aberturasDeConfiguracao)
        controle.aoVoltarAoApp()
        assertEquals("voltou sem liberar: continua nos passos", ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)

        celular.concedida = true
        controle.aoVoltarAoApp()
        assertEquals(ContatosPermissaoTela.LIBERADA, controle.tela)
        assertEquals("liberar nas configurações não passa por pedido nenhum", 0, celular.pedidos)
    }

    @Test fun `coming back from the system dialog without an answer yet does not undo the screen`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoVoltarAoApp()
        assertEquals(ContatosPermissaoTela.EXPLICACAO, controle.tela)
    }

    @Test fun `two quick taps on continuar ask once`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoContinuar()
        controle.aoContinuar()
        assertEquals("o pedido já está aberto: os outros toques esperam", 1, celular.pedidos)

        celular.androidAindaPergunta = true
        controle.aoResponder(concedida = false)
        controle.aoContinuar()
        assertEquals("respondido o primeiro, um novo toque pede de novo", 2, celular.pedidos)
    }

    @Test fun `dismissing the system dialog is not denied for good`() {
        // Android 11+: tocar fora da janela ou apertar voltar devolve "negada" SEM sinal nenhum, e o Android pergunta de novo depois.
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        assertEquals(ContatosPermissaoTela.NEGOU_UMA_VEZ, controle.tela)
        assertFalse("fechar a janela não é negar: nada fica marcado", celular.pediuAntes)
        assertEquals(
            "voltar a esta funcionalidade começa na explicação, não nos passos das configurações",
            ContatosPermissaoTela.EXPLICACAO,
            celular.controle().tela,
        )
        controle.aoContinuar()
        assertEquals("Tentar de novo pergunta outra vez", 2, celular.pedidos)
    }

    @Test fun `a second dismissal in a row with no sign from the system goes to the settings steps`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        assertEquals("a janela nem aparece mais: girar em falso não ajuda", ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)
        assertTrue(celular.pediuAntes)
        controle.aoContinuar()
        assertEquals(2, celular.pedidos)
        assertEquals("nas configurações a janela não é pedida", ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)
    }

    @Test fun `two dismissals are only counted when they are in a row`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        assertEquals(ContatosPermissaoTela.NEGOU_UMA_VEZ, controle.tela)

        celular.androidAindaPergunta = true
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        assertEquals("negou de verdade, com o sinal do Android", ContatosPermissaoTela.NEGOU_UMA_VEZ, controle.tela)
        assertTrue(celular.pediuAntes)

        celular.androidAindaPergunta = false
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        assertEquals("o fechamento anterior foi desfeito pela negativa de verdade", ContatosPermissaoTela.NEGOU_UMA_VEZ, controle.tela)
    }

    @Test fun `a dismissal then a grant opens the list`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoContinuar()
        controle.aoResponder(concedida = false)
        celular.concedida = true
        controle.aoContinuar()
        assertEquals(ContatosPermissaoTela.LIBERADA, controle.tela)
        assertEquals(1, celular.pedidos)
    }

    @Test fun `if the phone cannot open the request it is not recorded as asked and the next tap tries again`() {
        val celular = Celular(pedidoFalha = true)
        val controle = celular.controle()
        assertThrows(IllegalStateException::class.java) { controle.aoContinuar() }
        assertFalse("não chegou a perguntar: não pode ir direto aos passos das configurações depois", celular.pediuAntes)
        assertEquals(ContatosPermissaoTela.EXPLICACAO, controle.tela)

        celular.pedidoFalha = false
        controle.aoContinuar()
        assertEquals(1, celular.pedidos)
    }

    @Test fun `a granted answer opens the list even if nothing was asked by this screen`() {
        val celular = Celular()
        val controle = celular.controle()
        controle.aoResponder(concedida = true)
        assertEquals(ContatosPermissaoTela.LIBERADA, controle.tela)
        assertEquals("responder não pede nada", 0, celular.pedidos)
    }

    @Test fun `opening the settings never changes the screen`() {
        val celular = Celular(pediuAntes = true)
        val controle = celular.controle()
        controle.aoAbrirConfiguracoes()
        assertEquals(1, celular.aberturasDeConfiguracao)
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)
        assertFalse(controle.configuracoesIndisponiveis)
    }

    @Test fun `a phone with no settings screen does not crash and the controller says so, until it works`() {
        val celular = Celular(pediuAntes = true)
        celular.configuracaoAbre = false
        val controle = celular.controle()
        controle.aoAbrirConfiguracoes()
        assertTrue("sem tela de configurações: a tela precisa avisar, senão o botão parece quebrado", controle.configuracoesIndisponiveis)
        assertEquals(ContatosPermissaoTela.NEGOU_DE_VEZ, controle.tela)

        celular.configuracaoAbre = true
        controle.aoAbrirConfiguracoes()
        assertFalse(controle.configuracoesIndisponiveis)
    }

    // ---- "pediu_antes" guardado no aparelho

    @Test fun `pediu antes survives a new instance, starts false and is idempotent`() {
        val contexto = ApplicationProvider.getApplicationContext<Context>()
        contexto.getSharedPreferences(ContatosPermissaoPrefs.ARQUIVO, Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(ContatosPermissaoPrefs(contexto).pediuAntes)

        ContatosPermissaoPrefs(contexto).pediuAntes = true
        ContatosPermissaoPrefs(contexto).pediuAntes = true
        assertTrue("outra instância lê o mesmo valor (como depois de o processo morrer)", ContatosPermissaoPrefs(contexto).pediuAntes)
    }

    @Test fun `pediu antes has its own file and keeps nothing about contacts`() {
        val contexto = ApplicationProvider.getApplicationContext<Context>()
        val arquivo = contexto.getSharedPreferences(ContatosPermissaoPrefs.ARQUIVO, Context.MODE_PRIVATE)
        arquivo.edit().clear().commit()
        ContatosPermissaoPrefs(contexto).pediuAntes = true
        assertEquals("guarda só o aviso de que já pediu", setOf("pediu_antes"), arquivo.all.keys)
    }

    @Test fun `configuracoesIndisponiveis survives rotation and clears when settings open again`() {
        val celular = Celular(pediuAntes = true)
        celular.configuracaoAbre = false
        val pedido = PedidoDePermissao()
        val antesDoGiro = celular.controle(pedido)
        antesDoGiro.aoAbrirConfiguracoes()
        assertTrue(antesDoGiro.configuracoesIndisponiveis)

        val pedidoGirado = girado(pedido)
        val depoisDoGiro = celular.controle(pedidoGirado)
        assertTrue("o aviso de configurações indisponíveis deve continuar após girar", depoisDoGiro.configuracoesIndisponiveis)

        celular.configuracaoAbre = true
        depoisDoGiro.aoAbrirConfiguracoes()
        assertFalse(depoisDoGiro.configuracoesIndisponiveis)
        assertFalse(celular.controle(girado(pedidoGirado)).configuracoesIndisponiveis)
    }

    @Test fun `legacy three-element saved PedidoDePermissao restores configuracoesIndisponiveis as false`() {
        val legado: Any = listOf(true, false, true)
        val restaurado = PedidoDePermissao.Saver.restore(legado)!!
        assertTrue(restaurado.podiaPerguntarAntes)
        assertFalse(restaurado.ultimaNegativaSemSinal)
        assertTrue(restaurado.negouUmaVez)
        assertFalse(restaurado.configuracoesIndisponiveis)
    }
}
