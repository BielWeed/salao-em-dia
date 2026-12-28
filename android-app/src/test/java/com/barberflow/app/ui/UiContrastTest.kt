package com.barberflow.app.ui

import androidx.compose.ui.graphics.Color
import com.barberflow.app.clientesconversas.AVISO_DESFAZER_OCUPADO_ALPHA
import com.barberflow.app.mensagens.WhatsAppAvatarBackground
import com.barberflow.app.mensagens.WhatsAppBotBubbleColor
import com.barberflow.app.mensagens.WhatsAppBubbleTimeColor
import com.barberflow.app.mensagens.WhatsAppClientBubbleColor
import com.barberflow.app.mensagens.WhatsAppReadCheckBlue
import com.barberflow.app.ui.theme.BarberColorScheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiContrastTest {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    private fun compositeOver(foreground: Color, background: Color): Color {
        val alpha = foreground.alpha
        val inv = 1f - alpha
        return Color(
            red = foreground.red * alpha + background.red * inv,
            green = foreground.green * alpha + background.green * inv,
            blue = foreground.blue * alpha + background.blue * inv,
            alpha = 1f,
        )
    }

    @Test
    fun `AgendaScreen past empty day chip uses onSurfaceVariant with WCAG AA contrast`() {
        val onCream = contrastRatio(BarberColorScheme.onSurfaceVariant, BarberColorScheme.background)
        val onWhite = contrastRatio(BarberColorScheme.onSurfaceVariant, BarberColorScheme.surface)
        assertTrue("onSurfaceVariant sobre background deveria ser >= 4.5:1; veio $onCream", onCream >= 4.5)
        assertTrue("onSurfaceVariant sobre surface deveria ser >= 4.5:1; veio $onWhite", onWhite >= 4.5)
    }

    @Test
    fun `ExemploConversaDialog time and read checks meet WCAG AA contrast on WhatsApp bubbles`() {
        val timeOnBot = contrastRatio(WhatsAppBubbleTimeColor, WhatsAppBotBubbleColor)
        val timeOnClient = contrastRatio(WhatsAppBubbleTimeColor, WhatsAppClientBubbleColor)
        val checkOnBot = contrastRatio(WhatsAppReadCheckBlue, WhatsAppBotBubbleColor)
        val checkOnClient = contrastRatio(WhatsAppReadCheckBlue, WhatsAppClientBubbleColor)

        assertTrue("WhatsAppBubbleTimeColor sobre #DCF8C6 deveria ser >= 4.5:1; veio $timeOnBot", timeOnBot >= 4.5)
        assertTrue("WhatsAppBubbleTimeColor sobre #FFFFFF deveria ser >= 4.5:1; veio $timeOnClient", timeOnClient >= 4.5)
        assertTrue("WhatsAppReadCheckBlue sobre #DCF8C6 deveria ser >= 4.5:1; veio $checkOnBot", checkOnBot >= 4.5)
        assertTrue("WhatsAppReadCheckBlue sobre #FFFFFF deveria ser >= 4.5:1; veio $checkOnClient", checkOnClient >= 4.5)
    }

    @Test
    fun `AvisoDesfazer disabled undo label meets WCAG AA contrast on secondary surface`() {
        val disabledFg = compositeOver(
            BarberColorScheme.primaryContainer.copy(alpha = AVISO_DESFAZER_OCUPADO_ALPHA),
            BarberColorScheme.secondary,
        )
        val disabledContrast = contrastRatio(disabledFg, BarberColorScheme.secondary)
        val enabledContrast = contrastRatio(BarberColorScheme.primaryContainer, BarberColorScheme.secondary)

        assertTrue(
            "AvisoDesfazer ocupado (alpha=$AVISO_DESFAZER_OCUPADO_ALPHA) sobre secondary deveria ser >= 4.5:1; veio $disabledContrast",
            disabledContrast >= 4.5,
        )
        assertTrue(
            "AvisoDesfazer habilitado sobre secondary deveria ser >= 4.5:1; veio $enabledContrast",
            enabledContrast >= 4.5,
        )
        assertTrue(
            "Estado ocupado deve seguir visualmente mais suave que habilitado",
            AVISO_DESFAZER_OCUPADO_ALPHA < 1f,
        )
    }

    @Test
    fun `ExemploConversaDialog avatar S meets WCAG AA contrast on white text`() {
        val ratio = contrastRatio(Color.White, WhatsAppAvatarBackground)
        assertTrue(
            "Color.White sobre WhatsAppAvatarBackground deveria ser >= 4.5:1; veio $ratio",
            ratio >= 4.5,
        )
    }

    @Test
    fun `ContatosListaTela SegmentoDoSeletor outline meets WCAG 1_4_11 contrast on surface`() {
        val ratio = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surface)
        assertTrue(
            "BarberColorScheme.outline sobre BarberColorScheme.surface deveria ser >= 3.0:1; veio $ratio",
            ratio >= 3.0,
        )
    }
}
