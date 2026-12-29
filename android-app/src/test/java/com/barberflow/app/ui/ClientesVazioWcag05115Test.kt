package com.barberflow.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClientesErro
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.ClientesVazioBloqueados
import com.barberflow.app.clientesconversas.ClientesVazioTodos
import com.barberflow.app.ui.theme.BarberColorScheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Regressao WCAG 1.4.11 de `BotaoContorno` em `ClientesVazio.kt` (`05115-clientesvazio-wcag`):
 * - Quando habilitado, a borda usa `BarberColorScheme.outline` (`>= 3.0:1` sobre `surface` e
 *   `background`).
 * - Quando desabilitado, preserva `BarberColorScheme.outlineVariant` (visual desabilitado intacto).
 *
 * Verificado nos pixels reais desenhados em Robolectric `NATIVE`, no mesmo padrao de
 * `WcagOutlinePixKey05108Test`.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesVazioWcag05115Test : ClientesHarness() {

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private data class RenderedWindow(
        val bitmap: Bitmap,
        val rootOffsetX: Int,
        val rootOffsetY: Int,
    )

    @OptIn(InternalComposeUiApi::class)
    private fun renderNodeWindow(node: SemanticsNode): RenderedWindow {
        settle()
        val candidateWindows = (
            listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            ).filter { it.isAttachedToWindow }
        val targetDecor = candidateWindows.lastOrNull { decor ->
            val rootNode = findRoot(decor)?.semanticsOwner?.rootSemanticsNode ?: return@lastOrNull false
            rootNode.walk().any { it.id == node.id }
        } ?: error("janela do nó id=${node.id} não encontrada")
        val composeView = checkNotNull(findRoot(targetDecor) as? View) { "RootForTest não é View" }
        assertTrue(
            "decorView sem dimensão: ${targetDecor.width}x${targetDecor.height}",
            targetDecor.width > 0 && targetDecor.height > 0,
        )
        val bitmap = Bitmap.createBitmap(targetDecor.width, targetDecor.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(AndroidColor.WHITE)
        targetDecor.draw(canvas)
        val decorLoc = IntArray(2)
        val composeLoc = IntArray(2)
        targetDecor.getLocationInWindow(decorLoc)
        composeView.getLocationInWindow(composeLoc)
        return RenderedWindow(
            bitmap = bitmap,
            rootOffsetX = composeLoc[0] - decorLoc[0],
            rootOffsetY = composeLoc[1] - decorLoc[1],
        )
    }

    private fun colorMatches(pixelArgb: Int, expectedArgb: Int, tolerance: Int = 6): Boolean =
        abs(AndroidColor.red(pixelArgb) - AndroidColor.red(expectedArgb)) <= tolerance &&
            abs(AndroidColor.green(pixelArgb) - AndroidColor.green(expectedArgb)) <= tolerance &&
            abs(AndroidColor.blue(pixelArgb) - AndroidColor.blue(expectedArgb)) <= tolerance

    /**
     * Procura uma linha horizontal continua da borda superior na faixa central reta (longe dos
     * cantos arredondados de 24dp e acima do padding vertical de 10dp = 20px em xhdpi, evitando
     * qualquer coincidencia com o texto desabilitado `onSurfaceVariant.copy(alpha = 0.8f)`).
     */
    private fun hasTopHorizontalBorder(
        rendered: RenderedWindow,
        boundsInRoot: Rect,
        color: Color,
    ): Boolean {
        val left = (boundsInRoot.left + rendered.rootOffsetX).roundToInt()
        val right = (boundsInRoot.right + rendered.rootOffsetX).roundToInt()
        val top = (boundsInRoot.top + rendered.rootOffsetY).roundToInt()
        val bottom = (boundsInRoot.bottom + rendered.rootOffsetY).roundToInt()
        val width = right - left
        val height = bottom - top
        if (width < 12 || height < 12) return false

        val centerX = (left + right) / 2
        val halfSpan = min(8, (width / 8).coerceAtLeast(3))
        val xStart = (centerX - halfSpan).coerceIn(0, rendered.bitmap.width - 1)
        val xEnd = (centerX + halfSpan).coerceIn(xStart, rendered.bitmap.width - 1)
        val yStart = top.coerceIn(0, rendered.bitmap.height - 1)
        val yEnd = (top + min(12, height / 4)).coerceIn(yStart, rendered.bitmap.height - 1)
        val targetArgb = color.toArgb()

        for (y in yStart..yEnd) {
            var allMatch = true
            for (x in xStart..xEnd) {
                if (!colorMatches(rendered.bitmap.getPixel(x, y), targetArgb)) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return true
        }
        return false
    }

    private fun assertTopBorderColor(
        node: SemanticsNode,
        expected: Color,
        forbidden: Color,
        label: String,
    ) {
        val rendered = renderNodeWindow(node)
        try {
            assertTrue(
                "$label: esperava borda superior com cor ${Integer.toHexString(expected.toArgb())} em ${node.boundsInRoot}",
                hasTopHorizontalBorder(rendered, node.boundsInRoot, expected),
            )
            assertFalse(
                "$label: não deveria desenhar borda com cor ${Integer.toHexString(forbidden.toArgb())} em ${node.boundsInRoot}",
                hasTopHorizontalBorder(rendered, node.boundsInRoot, forbidden),
            )
        } finally {
            rendered.bitmap.recycle()
        }
    }

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = luminance(foreground)
        val l2 = luminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun `ClientesVazioTodos BotaoContorno usa outline habilitado e outlineVariant desabilitado`() {
        var enabled by mutableStateOf(true)
        mostrar {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                ClientesVazioTodos(
                    onTrazerDosContatos = {},
                    onCadastrarAMao = {},
                    enabled = enabled,
                )
            }
        }

        val botaoAtivo = nodeWithText(ClientesTextos.BOTAO_CADASTRAR_A_MAO)
        assertTrue("Cadastrar à mão deve estar habilitado", botaoAtivo.isEnabled())
        assertTopBorderColor(
            node = botaoAtivo,
            expected = BarberColorScheme.outline,
            forbidden = BarberColorScheme.outlineVariant,
            label = "ClientesVazioTodos BotaoContorno habilitado",
        )

        enabled = false
        Snapshot.sendApplyNotifications()
        settle()

        val botaoDesabilitado = nodeWithText(ClientesTextos.BOTAO_CADASTRAR_A_MAO)
        assertFalse("Cadastrar à mão deve estar desabilitado", botaoDesabilitado.isEnabled())
        assertTopBorderColor(
            node = botaoDesabilitado,
            expected = BarberColorScheme.outlineVariant,
            forbidden = BarberColorScheme.outline,
            label = "ClientesVazioTodos BotaoContorno desabilitado",
        )
    }

    @Test
    fun `ClientesVazioBloqueados BotaoContorno usa outline habilitado e outlineVariant desabilitado`() {
        var enabled by mutableStateOf(true)
        mostrar {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                ClientesVazioBloqueados(
                    onBloquearDosContatos = {},
                    enabled = enabled,
                )
            }
        }

        val botaoAtivo = nodeWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertTrue("Bloquear dos contatos deve estar habilitado", botaoAtivo.isEnabled())
        assertTopBorderColor(
            node = botaoAtivo,
            expected = BarberColorScheme.outline,
            forbidden = BarberColorScheme.outlineVariant,
            label = "ClientesVazioBloqueados BotaoContorno habilitado",
        )

        enabled = false
        Snapshot.sendApplyNotifications()
        settle()

        val botaoDesabilitado = nodeWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertFalse("Bloquear dos contatos deve estar desabilitado", botaoDesabilitado.isEnabled())
        assertTopBorderColor(
            node = botaoDesabilitado,
            expected = BarberColorScheme.outlineVariant,
            forbidden = BarberColorScheme.outline,
            label = "ClientesVazioBloqueados BotaoContorno desabilitado",
        )
    }

    @Test
    fun `ClientesErro BotaoContorno usa outline habilitado e outlineVariant desabilitado`() {
        var tentando by mutableStateOf(false)
        mostrar {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                ClientesErro(
                    onTentarDeNovo = {},
                    tentando = tentando,
                )
            }
        }

        val botaoAtivo = nodeWithText(ClientesTextos.ERRO_TENTAR_DE_NOVO)
        assertTrue("Tentar de novo deve estar habilitado", botaoAtivo.isEnabled())
        assertTopBorderColor(
            node = botaoAtivo,
            expected = BarberColorScheme.outline,
            forbidden = BarberColorScheme.outlineVariant,
            label = "ClientesErro BotaoContorno habilitado",
        )

        tentando = true
        Snapshot.sendApplyNotifications()
        settle()

        val botaoDesabilitado = nodeWithText(ClientesTextos.ERRO_TENTANDO)
        assertFalse("Tentando… deve estar desabilitado", botaoDesabilitado.isEnabled())
        assertTopBorderColor(
            node = botaoDesabilitado,
            expected = BarberColorScheme.outlineVariant,
            forbidden = BarberColorScheme.outline,
            label = "ClientesErro BotaoContorno desabilitado",
        )
    }

    @Test
    fun `BarberColorScheme outline cumpre WCAG 1_4_11 sobre surface e background enquanto outlineVariant fica abaixo`() {
        val outlineOnSurface = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surface)
        val outlineOnBackground = contrastRatio(BarberColorScheme.outline, BarberColorScheme.background)
        val variantOnSurface = contrastRatio(BarberColorScheme.outlineVariant, BarberColorScheme.surface)
        val variantOnBackground = contrastRatio(BarberColorScheme.outlineVariant, BarberColorScheme.background)

        assertTrue("outline sobre surface deve ser >= 3.0:1; veio $outlineOnSurface", outlineOnSurface >= 3.0)
        assertTrue("outline sobre background deve ser >= 3.0:1; veio $outlineOnBackground", outlineOnBackground >= 3.0)
        assertTrue("outlineVariant sobre surface deve ser < 3.0:1 (desabilitado); veio $variantOnSurface", variantOnSurface < 3.0)
        assertTrue("outlineVariant sobre background deve ser < 3.0:1 (desabilitado); veio $variantOnBackground", variantOnBackground < 3.0)
    }
}
