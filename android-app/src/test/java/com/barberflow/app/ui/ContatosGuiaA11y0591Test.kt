package com.barberflow.app.ui

import androidx.compose.ui.graphics.Color
import com.barberflow.app.contatos.ConfirmacaoDialogo
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.GuiaCardDoneBackground
import com.barberflow.app.instalacao.GuiaCardFutureBackground
import com.barberflow.app.instalacao.GuiaStepCard
import com.barberflow.app.mensagens.MensagensRadioCard
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class ContatosGuiaA11y0591Test : ClientesHarness() {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) + 0.7152 * linearize(color.green) + 0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun `ConfirmacaoDialogo stacks buttons in 320dp at 1_4x without splitting labels`() {
        mostrar(fontScale = 1.4f) {
            ConfirmacaoDialogo(
                titulo = "Marcar 3 como cliente?",
                texto = "Os 3 contatos escolhidos vão virar clientes.",
                textoExtra = null,
                cancelar = "Cancelar",
                confirmar = "Marcar",
                perigoso = false,
                sempreEmpilhado = false,
                onCancelar = {},
                onConfirmar = {},
            )
        }
        val cancelar = clickableWithText("Cancelar")
        val marcar = clickableWithText("Marcar")
        assertTrue(
            "botões devem empilhar em 320dp @ 1.4x: cancelar=${cancelar.boundsInRoot} marcar=${marcar.boundsInRoot}",
            cancelar.boundsInRoot.bottom <= marcar.boundsInRoot.top + 1f,
        )
        confereInteiro(unmergedTextInside("Cancelar", cancelar.boundsInRoot), "ConfirmacaoDialogo Cancelar 1.4x")
        confereInteiro(unmergedTextInside("Marcar", marcar.boundsInRoot), "ConfirmacaoDialogo Marcar 1.4x")
    }

    @Test
    fun `outline border color meets 3 to 1 contrast across white, cream, done and future card surfaces`() {
        val surfaces = listOf(
            "surface #FFFFFF" to BarberColorScheme.surface,
            "background #FAF6F4" to BarberColorScheme.background,
            "GuiaCardDoneBackground #FCFAFA" to GuiaCardDoneBackground,
            "GuiaCardFutureBackground #F5EEF0" to GuiaCardFutureBackground,
        )
        for ((label, bg) in surfaces) {
            val ratio = contrastRatio(BarberColorScheme.outline, bg)
            assertTrue("outline sobre $label deveria ser >= 3.0:1; veio $ratio", ratio >= 3.0)
        }
    }

    @Test
    fun `GuiaStepCard badges and MensagensRadioCard title do not clip or split at 320dp 2_0x`() {
        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                GuiaStepCard(1, "Aceitar o termo", "Leia antes de ligar.", EstadoPasso.ATUAL, null) {}
                GuiaStepCard(2, "Liberar notificações", "Ligue na lista.", EstadoPasso.FUTURO, null, showFutureExplanation = true) {}
                GuiaStepCard(3, "Conectar", "Aguarde.", EstadoPasso.FUTURO, null, showFutureExplanation = false) {}
                MensagensRadioCard("Descontraído", "Oi! Tudo bem?", selected = false, enabled = true, onSelect = {})
            }
        }
        for (numero in listOf("1", "2", "3")) {
            val selo = textoSolto(numero)
            confereInteiro(selo, "GuiaStepCard selo $numero em 2.0x")
            val layout = layoutMedido(selo)
            assertTrue(
                "selo $numero cortado verticalmente em 2.0x: linhaBottom=${layout.getLineBottom(0)} no=${selo.size}",
                layout.getLineBottom(0) <= selo.size.height + 1f && selo.boundsInRoot.height > 0f,
            )
        }
        val titulo = textoSolto("Descontraído")
        confereInteiro(titulo, "MensagensRadioCard Descontraído 320dp 2.0x")
        assertEquals(1, layoutMedido(titulo).lineCount)
    }
}
