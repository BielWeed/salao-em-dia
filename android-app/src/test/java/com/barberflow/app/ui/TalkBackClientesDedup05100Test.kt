package com.barberflow.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.screens.WAITING_RETURN_LABEL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressão da árvore mesclada (TalkBack) em Clientes (0.5.100): botões e campo de busca com `contentDescription`
 * própria não podem duplicar o `Text` filho na semântica mesclada.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TalkBackClientesDedup05100Test : ClientesTelaHarness() {
    @Test
    fun `cliente detalhe sheet corrigir nao duplica texto filho na arvore mesclada`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        semear(
            listOf(marcos),
            listOf(
                conversa("m1", "Marcos", marcos, paused = true),
                conversa("m2", "Marcos Silva", marcos, paused = true),
            ),
        )
        val detalhe = detalheDe("Marcos Silva")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        for (nomeWhatsApp in listOf("Marcos", "Marcos Silva")) {
            val botao = nodeWithDescription("Corrigir conversa $nomeWhatsApp")
            assertEquals(Role.Button, botao.role())
            assertTrue(botao.config.contains(SemanticsActions.OnClick))
            assertTrue(
                "botão 'Corrigir conversa $nomeWhatsApp' não deve duplicar Text na árvore mesclada",
                botao.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue(
                "botão 'Corrigir conversa $nomeWhatsApp' não deve expor filhos na árvore mesclada",
                botao.children.isEmpty(),
            )
        }
        assertTrue(
            "árvore mesclada não pode expor '${ClientesTextos.CORRIGIR}'",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == ClientesTextos.CORRIGIR }
            },
        )
    }

    @Test
    fun `clientes screen devolver ao robo no cartao esperando atendimento nao duplica texto filho na arvore mesclada`() {
        val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
        val conversaFelipe = conversa("f1", "Felipe Ramos", felipe, lastSeenAt = at("09:06"))
        val sessao = ConversationSessionEntity(
            conversaFelipe.conversationId,
            felipe.id,
            "HUMAN",
            null,
            null,
            null,
            null,
            false,
            at("09:06"),
            "k-f1",
        )
        semear(listOf(felipe), listOf(conversaFelipe), sessoes = listOf(sessao))
        abrirTela()

        val botao = nodeWithDescription("$WAITING_RETURN_LABEL: Felipe Ramos")
        assertEquals(Role.Button, botao.role())
        assertTrue(botao.config.contains(SemanticsActions.OnClick))
        assertTrue(
            "botão '$WAITING_RETURN_LABEL: Felipe Ramos' não deve duplicar Text na árvore mesclada",
            botao.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "botão '$WAITING_RETURN_LABEL: Felipe Ramos' não deve expor filhos na árvore mesclada",
            botao.children.isEmpty(),
        )
        assertTrue(
            "árvore mesclada não pode expor '$WAITING_RETURN_LABEL' solto",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == WAITING_RETURN_LABEL }
            },
        )
    }

    @Test
    fun `clientes screen campo de busca expoe contentDescription sem mesclar texto da dica`() {
        semearElenco()
        abrirTela()

        val campo = campoDeBusca()
        assertEquals(listOf(ClientesTextos.DESCRICAO_BUSCA), campo.config.getOrNull(SemanticsProperties.ContentDescription))
        assertTrue(
            "campo de busca não deve mesclar o texto da dica",
            campo.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "árvore mesclada não pode expor '${ClientesTextos.BUSCA_TODOS}' nem '${ClientesTextos.BUSCA_CURTA}'",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text == ClientesTextos.BUSCA_TODOS || it.text == ClientesTextos.BUSCA_CURTA
                }
            },
        )
        assertNotNull(textoSolto(ClientesTextos.BUSCA_TODOS))
    }

    @Test
    fun `dica da busca limpa semantica mesclada e preserva texto na arvore sem mesclar`() {
        mostrar(fontScale = 1.0f) {
            Box(Modifier.width(248.dp)) {
                DicaDaBusca(ClientesTextos.BUSCA_TODOS, curta = ClientesTextos.BUSCA_CURTA)
            }
        }
        assertTrue(
            "DicaDaBusca não deve expor texto na árvore mesclada",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text == ClientesTextos.BUSCA_TODOS || it.text == ClientesTextos.BUSCA_CURTA
                }
            },
        )
        assertNotNull(textoSolto(ClientesTextos.BUSCA_TODOS))
    }
}
