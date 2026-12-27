package com.barberflow.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RoboCardAvatar0591Test : ClientesHarness() {
    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    fun `confirmar desligar dialog stacks buttons and keeps Desligar whole at 320dp 1_4x and 1_5x`() {
        for (escala in listOf(1.4f, 1.5f)) {
            mostrar(fontScale = escala) {
                RoboGeralCard(
                    estado = RoboGeralEstado.Ligado(atendendoAgora = 2),
                    onLigar = {},
                    onDesligar = {},
                    onResolver = {},
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
            val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
            tocar(chave, "chave")
            mostra("Desligar o robô para todos?", "Cancelar", "Desligar")

            val cancelarTexto = textoSolto("Cancelar")
            val desligarTexto = textoSolto("Desligar")
            confereInteiro(cancelarTexto, "Cancelar 320dp ${escala}x")
            confereInteiro(desligarTexto, "Desligar 320dp ${escala}x")
            assertEquals("Desligar em 320dp ${escala}x deve ficar em 1 linha", 1, layoutMedido(desligarTexto).lineCount)
            assertEquals("Cancelar em 320dp ${escala}x deve ficar em 1 linha", 1, layoutMedido(cancelarTexto).lineCount)

            val cancelarBotao = clickableWithText("Cancelar")
            val desligarBotao = clickableWithText("Desligar")
            assertTrue(
                "em 320dp ${escala}x os botões devem empilhar: Desligar=${desligarBotao.boundsInRoot.top}, Cancelar=${cancelarBotao.boundsInRoot.bottom}",
                desligarBotao.boundsInRoot.top >= cancelarBotao.boundsInRoot.bottom - 1f,
            )
            fechaHarness()
        }
    }

    @Test
    fun `cliente linha avatar keeps MW whole inside 40dp at 2_0x`() {
        val clienteMw = ClienteLinhaModelo(
            chave = "c:mw",
            clientId = "c1",
            conversationIds = emptyList(),
            nome = "Marcos Wagner",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "MW",
            segundaLinha = "(34) 99911-0001",
            icone = null,
            terceiraLinha = null,
            data = null,
            dataDeHoje = false,
        )
        mostrar(fontScale = 2.0f) {
            Column(Modifier.padding(horizontal = 24.dp).fillMaxWidth()) {
                ClienteLinha(clienteMw, onClick = {})
            }
        }
        val mw = textoSolto("MW")
        confereInteiro(mw, "ClienteLinha Avatar MW 2.0x")
        val layout = layoutMedido(mw)
        val maiorLinha = layout.getLineRight(0) - layout.getLineLeft(0)
        assertEquals("MW no avatar deve ficar em 1 linha", 1, layout.lineCount)
        // didOverflowWidth é falso positivo em Text(String) no Compose 1.7.6 (vide BotoesInteirosTest:336).
        assertFalse("MW não pode ter reticências", layout.isLineEllipsized(0))
        assertEquals("MW inteiro na linha 0", 2, layout.getLineEnd(0))
        assertTrue(
            "MW não pode transbordar na largura desenhada: $maiorLinha",
            maiorLinha <= minOf(layout.size.width, mw.size.width) + 1f && maiorLinha <= 32f * density + 1f,
        )
        assertFalse("MW não pode transbordar na altura", layout.didOverflowHeight)
        assertTrue(
            "MW deve caber na largura útil do avatar de 40dp: ${layout.size.width}px",
            layout.size.width <= 32f * density + 1f,
        )
        assertTrue(
            "MW deve caber na altura do avatar de 40dp: ${layout.size.height}px",
            layout.size.height <= 40f * density + 1f,
        )
    }

    @Test
    fun `avatar initials helper keeps MW whole inside 36dp and 40dp circles at 2_0x`() {
        for (diametroDp in listOf(36, 40)) {
            val diametro = diametroDp.dp
            mostrar(fontScale = 2.0f) {
                val baseStyle = if (diametroDp == 36) {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                } else {
                    MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                val fittedStyle = rememberAvatarInitialsStyle(
                    iniciais = "MW",
                    estiloBase = baseStyle,
                    diametro = diametro,
                )
                Box(
                    modifier = Modifier
                        .size(diametro)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "MW",
                        style = fittedStyle,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            val mw = textoSolto("MW")
            confereInteiro(mw, "Avatar ${diametroDp}dp MW 2.0x")
            val layout = layoutMedido(mw)
            val maiorLinha = layout.getLineRight(0) - layout.getLineLeft(0)
            assertEquals("MW em ${diametroDp}dp deve ficar em 1 linha", 1, layout.lineCount)
            // didOverflowWidth é falso positivo em Text(String) no Compose 1.7.6 (vide BotoesInteirosTest:336).
            assertFalse("MW em ${diametroDp}dp não pode ter reticências", layout.isLineEllipsized(0))
            assertEquals("MW inteiro na linha 0 em ${diametroDp}dp", 2, layout.getLineEnd(0))
            assertTrue(
                "MW em ${diametroDp}dp não pode transbordar largura desenhada: $maiorLinha",
                maiorLinha <= minOf(layout.size.width, mw.size.width) + 1f && maiorLinha <= (diametroDp - 8) * density + 1f,
            )
            assertFalse("MW em ${diametroDp}dp não pode transbordar altura", layout.didOverflowHeight)
            assertTrue(
                "MW deve caber na largura útil de ${diametroDp}dp: ${layout.size.width}px",
                layout.size.width <= (diametroDp - 8) * density + 1f,
            )
            assertTrue(
                "MW deve caber na altura de ${diametroDp}dp: ${layout.size.height}px",
                layout.size.height <= diametroDp * density + 1f,
            )
            fechaHarness()
        }
    }
}
