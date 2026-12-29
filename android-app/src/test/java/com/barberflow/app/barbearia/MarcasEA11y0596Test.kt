package com.barberflow.app.barbearia

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões do lote 0.5.96-marcas-e-a11y:
 * - Alinhamento de `CATALOG_INVISIBLE_MARKS` ao conjunto canônico do repositório (`\u00AD`, `\u061C`, `\u2060`, `\u2063`).
 * - Remoção do texto, hora (`balao.hora`) e checkmark de `SemanticsProperties.Text` no balão de `ExemploConversaDialog`, mantendo `contentDescription` mesclado sem leitura duplicada no TalkBack.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class MarcasEA11y0596Test : ClientesHarness() {

    @Test
    fun `hasCatalogNameText rejeita marcas invisiveis canonicas isoladas e combinadas com espacos`() {
        val invisibleOnlyInputs = listOf(
            "\u00AD",
            "\u061C",
            "\u2060",
            "\u2063",
            "\u00AD\u061C\u2060\u2063",
            " \u00AD\u00A0\u061C\u200B\u2060\u2063\u202F ",
        )
        for (input in invisibleOnlyInputs) {
            assertEquals("deveria normalizar para vazio: ${input.map { it.code }}", "", normalizeCatalogName(input))
            assertFalse("deveria rejeitar nome invisível: ${input.map { it.code }}", hasCatalogNameText(input))
        }
    }

    @Test
    fun `normalizeCatalogName remove SHY ALM WJ e U2063 no meio do nome e detecta duplicidade`() {
        assertEquals("corte", normalizeCatalogName("Co\u00ADrte"))
        assertEquals("corte", normalizeCatalogName("\u061CCo\u2060rte\u2063"))
        assertEquals("joao silva", normalizeCatalogName("João\u00AD \u2060Silva\u2063"))

        val services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
        assertTrue(hasDuplicateServiceName("Co\u00ADrte", services))
        assertTrue(hasDuplicateServiceName("\u061CCorte\u2060\u2063", services))

        val professionals = listOf(ProfessionalEntity("p1", "João", active = true))
        assertTrue(hasDuplicateProfessionalName("Jo\u00ADão", professionals))
        assertTrue(hasDuplicateProfessionalName("\u2060João\u2063", professionals))
    }

    @Test
    fun `hasCatalogNameText preserva nomes legitimos com acentos hifen apostrofo emoji ZWJ CJK e arabe`() {
        val validNames = listOf(
            "Pézinho",
            "Corte à Máquina",
            "Corte-Tesoura",
            "Salão D'Ávila",
            "✂️",
            "👩\u200D💻",
            "Corte ✂️",
            "田中",
            "美容室",
            "أحمد",
            "قص شعر",
        )
        for (name in validNames) {
            assertTrue("nome legítimo deveria ser aceito: $name", hasCatalogNameText(name))
            assertTrue("normalização de nome legítimo não pode ficar vazia: $name", normalizeCatalogName(name).isNotEmpty())
        }
    }

    @Test
    fun `WhatsAppConversationBubble expoe contentDescription mesclado e oculta hora e checkmark de SemanticsProperties Text`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        if (texts().any { it == "Mostrar tudo" }) {
            clicar("Mostrar tudo")
        }

        val descricoes = descriptions()
        assertTrue(
            "balão do cliente deve anunciar autor, texto e hora no contentDescription; descrições=$descricoes",
            descricoes.any { it == "Cliente: Oi, 10:00" },
        )
        assertTrue(
            "balão do robô deve anunciar autor, texto e hora no contentDescription; descrições=$descricoes",
            descricoes.any { it.startsWith("Robô: ") && it.contains("10:00") },
        )

        val textosMesclados = texts()
        assertTrue(
            "conteúdo da mensagem não deve duplicar SemanticsProperties.Text na árvore mesclada; textos=$textosMesclados",
            textosMesclados.none { it == "Oi" },
        )
        assertTrue(
            "nó do balão do cliente deve ter SemanticsProperties.Text vazio na árvore mesclada",
            nodeWithDescription("Cliente: Oi, 10:00").config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        val horasDosBaloes = setOf("10:00", "10:01", "10:02", "10:03")
        assertTrue(
            "hora do balão não pode aparecer como item isolado em SemanticsProperties.Text (mesclado); textos=$textosMesclados",
            textosMesclados.none { it in horasDosBaloes || it.contains("✓✓") },
        )

        val nosSemMesclar = allUnmergedNodes()
        assertTrue(
            "texto, hora e checkmark não podem expor SemanticsProperties.Text nem ContentDescription indevidos na árvore sem mesclar",
            nosSemMesclar.none { no ->
                val txt = no.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                val desc = no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                txt.any { it == "Oi" || it in horasDosBaloes || it.contains("✓✓") } ||
                    desc.any { it in horasDosBaloes || it.contains("✓✓") }
            },
        )
    }
}
