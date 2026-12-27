package com.barberflow.app.ui

import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.QualNumeroSheet
import com.barberflow.app.contatos.qualNumeroRadioBorderColor
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.screens.UPCOMING_CARD_DISABLED_TEXT_ALPHA
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class SheetsA11y0590Test : ClientesHarness() {

    private val clientes = listOf(
        ClientEntity("c1", "Adriano Costa", "(34) 99101-1101"),
        ClientEntity("c2", "Bruno Lima", "(34) 99102-1102"),
        ClientEntity("c3", "Carlos Mendes", "(34) 99103-1103"),
        ClientEntity("c4", "Diego Rocha", "(34) 99104-1104"),
        ClientEntity("c5", "Eduardo Alves", "(34) 99105-1105"),
        ClientEntity("c6", "Fábio Neves", "(34) 99106-1106"),
        ClientEntity("c7", "Gustavo Reis", "(34) 99107-1107"),
        ClientEntity("c8", "Henrique Dias", "(34) 99108-1108"),
    )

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

    private fun janelaDeCima(): SemanticsNode = roots().last()

    private fun rolarFolhaAteOFim() {
        repeat(6) {
            val rolavel = janelaDeCima().walk().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, falta)
            settle()
        }
    }

    private fun confereBotaoVisivelSemCorte(rotulo: String) {
        val janela = janelaDeCima().boundsInRoot
        val botao = clickableWithText(rotulo)
        val b = botao.boundsInRoot
        assertTrue(
            "'$rotulo' deve ter ao menos 48 dp de altura visível (veio ${b.height / density} dp; bounds=$b em $janela)",
            b.height >= 47.5f * density && b.width > 0f,
        )
        assertTrue(
            "'$rotulo' deve ficar inteiro dentro da janela ($janela); bounds=$b",
            b.top >= janela.top - 0.5f &&
                b.bottom <= janela.bottom + 0.5f &&
                b.left >= janela.left - 0.5f &&
                b.right <= janela.right + 0.5f,
        )
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `CorrigirConversaSheet em paisagem com erro a 1_0x mantem lista visivel e botoes alcancaveis sem corte`() {
        mostrar(fontScale = 1.0f) {
            EscolherClienteConteudo(
                titulo = "É outro cliente",
                candidatos = clientes,
                escolhido = "c1",
                ocupado = false,
                erro = "Não foi possível trocar o cliente.",
                onEscolher = {},
                onVoltar = {},
                onConfirmar = {},
            )
        }

        val primeiroCliente = nodeWithText("Adriano Costa").boundsInRoot
        assertTrue(
            "LazyColumn não pode ficar esmagada a 0dp (Adriano Costa=$primeiroCliente)",
            primeiroCliente.height > 0f,
        )
        val rolaveis = janelaDeCima().walk().filter {
            it.config.contains(SemanticsActions.ScrollBy) &&
                it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }.toList()
        assertTrue("em paisagem a folha inteira também deve rolar (roláveis=${rolaveis.size})", rolaveis.size >= 2)

        rolarFolhaAteOFim()
        mostra("Não foi possível trocar o cliente.")
        confereBotaoVisivelSemCorte("Confirmar")
        confereBotaoVisivelSemCorte("Voltar")
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `CorrigirConversaSheet em paisagem a 1_3x sem erro mantem lista visivel e botoes alcancaveis sem corte`() {
        mostrar(fontScale = 1.3f) {
            EscolherClienteConteudo(
                titulo = "É outro cliente",
                candidatos = clientes,
                escolhido = "c1",
                ocupado = false,
                erro = null,
                onEscolher = {},
                onVoltar = {},
                onConfirmar = {},
            )
        }

        val primeiroCliente = nodeWithText("Adriano Costa").boundsInRoot
        assertTrue(
            "LazyColumn não pode ficar esmagada a 0dp (Adriano Costa=$primeiroCliente)",
            primeiroCliente.height > 0f,
        )
        val rolaveis = janelaDeCima().walk().filter {
            it.config.contains(SemanticsActions.ScrollBy) &&
                it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }.toList()
        assertTrue("em paisagem a 1.3x a folha inteira deve rolar (roláveis=${rolaveis.size})", rolaveis.size >= 2)

        rolarFolhaAteOFim()
        confereBotaoVisivelSemCorte("Confirmar")
        confereBotaoVisivelSemCorte("Voltar")
    }

    @Test
    fun `ExemploConversaDialog anuncia autor Cliente e Robo no balao e esconde checkmark da arvore semantica`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        mostra("Exemplo de conversa")
        if (texts().any { it == "Mostrar tudo" }) {
            clicar("Mostrar tudo")
        }

        val descricoes = descriptions()
        assertTrue(
            "balão do cliente deve anunciar autor 'Cliente', texto e hora; descrições=$descricoes",
            descricoes.any { it.startsWith("Cliente: ") && it.contains("10:00") },
        )
        assertTrue(
            "balão do robô deve anunciar autor 'Robô', texto e hora; descrições=$descricoes",
            descricoes.any { it.startsWith("Robô: ") && it.contains("10:00") },
        )
        assertTrue(
            "checkmark '✓✓' não pode aparecer nos textos da árvore mesclada",
            texts().none { it.contains("✓✓") },
        )
        assertTrue(
            "checkmark '✓✓' não pode aparecer nas descrições da árvore mesclada",
            descricoes.none { it.contains("✓✓") },
        )
        assertTrue(
            "checkmark '✓✓' não pode aparecer na árvore semântica sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("✓✓") } ||
                    no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains("✓✓") }
            },
        )
    }

    @Test
    fun `QualNumeroSheet usa outline com contraste maior ou igual a 3 para 1 no seletor nao selecionado`() {
        val corNaoSelecionada = qualNumeroRadioBorderColor(BarberColorScheme, selecionada = false)
        assertEquals(BarberColorScheme.outline, corNaoSelecionada)
        assertEquals(BarberColors.ChipSelected, qualNumeroRadioBorderColor(BarberColorScheme, selecionada = true))

        val contraste = contrastRatio(corNaoSelecionada, BarberColorScheme.surface)
        assertTrue("contorno do rádio não selecionado precisa ser >= 3:1 sobre surface; veio $contraste", contraste >= 3.0)

        mostrar {
            QualNumeroSheet(
                contato = ContatoCelular(
                    contactId = 1L,
                    chave = "k-1",
                    nome = "Maria",
                    numeros = listOf(
                        NumeroContato("(34) 99123-4567", null, Phone.TYPE_MOBILE, null),
                        NumeroContato("(34) 3232-1100", null, Phone.TYPE_WORK, null),
                    ),
                ),
                onUsar = {},
                onCancelar = {},
            )
        }
        val radios = allNodes().filter { it.role() == Role.RadioButton }
        assertNotNull(radios.firstOrNull())
        assertEquals(2, radios.size)
    }

    @Test
    fun `UpcomingAppointmentCard desabilitado preserva contraste AA de texto sobre surfaceVariant`() {
        val disabledPrimary = compositeOver(
            BarberColorScheme.onSurface.copy(alpha = UPCOMING_CARD_DISABLED_TEXT_ALPHA),
            BarberColorScheme.surfaceVariant,
        )
        val primaryContrast = contrastRatio(disabledPrimary, BarberColorScheme.surfaceVariant)
        val secondaryContrast = contrastRatio(BarberColorScheme.onSurfaceVariant, BarberColorScheme.surfaceVariant)

        assertTrue("texto principal desabilitado deve ser >= 4.5:1 sobre surfaceVariant; veio $primaryContrast", primaryContrast >= 4.5)
        assertTrue("texto secundário desabilitado deve ser >= 4.5:1 sobre surfaceVariant; veio $secondaryContrast", secondaryContrast >= 4.5)
    }
}
