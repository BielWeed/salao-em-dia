package com.barberflow.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.BookingDaySelectorRow
import com.barberflow.app.agenda.TrocarClienteConfirmDialog
import com.barberflow.app.agenda.buildBookingDayStrip
import com.barberflow.app.agenda.formatBookingDayChipDescription
import com.barberflow.app.agenda.formatChangeClientConfirmDescription
import com.barberflow.app.agenda.formatChangeClientConfirmMessage
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.screens.ProfessionalRow
import com.barberflow.app.ui.shell.ScreenColumn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Regressões do lote 0.5.99-ui-polimento-2:
 * - BookingDayChip / BookingDaySelectorRow: ContentDescription por extenso preservando os rótulos visuais.
 * - AgendaDatePickerDialog (compacto w320dp e padrão w360dp): ContentDescription por extenso no headline.
 * - TrocarClienteConfirmDialog / formatChangeClientConfirmDescription: data por extenso na fala mantendo dd/MM visual.
 * - ProfessionalRow + NomeComEtiqueta: estiloSemPartirPalavra em w320dp @ 2.0x sem partir palavras.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class UiPolimento20599Test : ClientesSheetHarness() {

    private fun chipComTexto(rotulo: String): SemanticsNode =
        allNodes().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
        } ?: error("nenhum chip '$rotulo'; textos: ${texts()}")

    private fun rolarFaixaHorizontalAte(rotulo: String, direcao: Float): SemanticsNode {
        repeat(12) {
            allNodes().firstOrNull { no ->
                no.config.contains(SemanticsActions.OnClick) &&
                    no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
            }?.let { return it }
            val faixa = allNodes().firstOrNull {
                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    it.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val ok = faixa.config[SemanticsActions.ScrollBy].action?.invoke(direcao * 240f, 0f) == true
            if (!ok) return@repeat
            settle()
        }
        return chipComTexto(rotulo)
    }

    private fun rolarFaixaHorizontalAteDescricao(descricao: String, direcao: Float): SemanticsNode {
        repeat(12) {
            allNodes().firstOrNull { no ->
                no.config.contains(SemanticsActions.OnClick) &&
                    no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == descricao }
            }?.let { return it }
            val faixa = allNodes().firstOrNull {
                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    it.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val ok = faixa.config[SemanticsActions.ScrollBy].action?.invoke(direcao * 240f, 0f) == true
            if (!ok) return@repeat
            settle()
        }
        return allNodes().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == descricao }
        } ?: error("nenhum chip com descrição '$descricao'; descrições: ${descriptions()}")
    }

    @Test
    fun `formatBookingDayChipDescription omite hoje e amanha e detalha data por extenso no mesmo ano e em outro ano`() {
        val today = LocalDate.of(2026, 10, 16)
        assertNull(formatBookingDayChipDescription(today, today))
        assertNull(formatBookingDayChipDescription(today.plusDays(1), today))
        assertEquals(
            "segunda-feira, 19 de outubro",
            formatBookingDayChipDescription(LocalDate.of(2026, 10, 19), today),
        )
        assertEquals(
            "sexta-feira, 20 de novembro",
            formatBookingDayChipDescription(LocalDate.of(2026, 11, 20), today),
        )
        assertEquals(
            "segunda-feira, 3 de fevereiro de 2031",
            formatBookingDayChipDescription(LocalDate.of(2031, 2, 3), today),
        )

        val strip = buildBookingDayStrip(
            selectedDate = LocalDate.of(2031, 2, 3),
            today = today,
            daysCount = 4,
        )
        assertEquals(5, strip.size)
        assertEquals("Hoje", strip[0].label)
        assertNull(strip[0].contentDescription)
        assertEquals("Amanhã", strip[1].label)
        assertNull(strip[1].contentDescription)
        assertEquals("Dom, 18", strip[2].label)
        assertEquals("domingo, 18 de outubro", strip[2].contentDescription)
        assertEquals("03/02/2031", strip.last().label)
        assertEquals("segunda-feira, 3 de fevereiro de 2031", strip.last().contentDescription)
    }

    @Test
    fun `BookingDaySelectorRow expoe data por extenso na acessibilidade preservando os rotulos visuais`() {
        val today = LocalDate.of(2026, 10, 16)
        val distant = LocalDate.of(2031, 2, 3)
        val days = buildBookingDayStrip(selectedDate = distant, today = today, daysCount = 3)
        mostrar {
            BookingDaySelectorRow(
                days = days,
                onSelectDate = {},
                onOpenDatePicker = {},
            )
        }

        val chipDistante = rolarFaixaHorizontalAteDescricao("segunda-feira, 3 de fevereiro de 2031", 1f)
        assertEquals(
            listOf("segunda-feira, 3 de fevereiro de 2031"),
            chipDistante.config.getOrNull(SemanticsProperties.ContentDescription),
        )
        assertTrue(
            "chip distante não deve duplicar rótulo visual na árvore mesclada",
            chipDistante.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        textoSolto("03/02/2031")

        val chipHoje = rolarFaixaHorizontalAte("Hoje", -1f)
        assertTrue(chipHoje.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isEmpty())

        val chipAmanha = rolarFaixaHorizontalAte("Amanhã", -1f)
        assertTrue(chipAmanha.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isEmpty())

        val chipMesmoAno = rolarFaixaHorizontalAteDescricao("domingo, 18 de outubro", 1f)
        assertEquals(
            listOf("domingo, 18 de outubro"),
            chipMesmoAno.config.getOrNull(SemanticsProperties.ContentDescription),
        )
        assertTrue(
            "chip com descrição não deve duplicar rótulo visual na árvore mesclada",
            chipMesmoAno.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        textoSolto("Dom, 18")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `AgendaDatePickerDialog compacto em w320dp expoe data por extenso no headline sem mudar o texto visual`() {
        val data = LocalDate.of(2026, 10, 16)
        mostrar {
            AgendaDatePickerDialog(
                initialDate = data,
                onDismiss = {},
                onSelect = {},
            )
        }

        val headline = textoSolto("16/10/2026")
        assertEquals(
            listOf("sexta-feira, 16 de outubro de 2026"),
            headline.config.getOrNull(SemanticsProperties.ContentDescription),
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    fun `AgendaDatePickerDialog padrao em w360dp expoe data por extenso no headline sem mudar o texto visual`() {
        val data = LocalDate.of(2026, 10, 16)
        mostrar {
            AgendaDatePickerDialog(
                initialDate = data,
                onDismiss = {},
                onSelect = {},
            )
        }

        val headline = textoSolto("16/10/2026")
        assertEquals(
            listOf("sexta-feira, 16 de outubro de 2026"),
            headline.config.getOrNull(SemanticsProperties.ContentDescription),
        )
    }

    @Test
    fun `formatChangeClientConfirmDescription escreve mes por extenso no mesmo ano e ano completo em outro ano`() {
        val mesmoAnoAgora = LocalDateTime.of(2026, 3, 1, 8, 0).atZone(zone).toInstant().toEpochMilli()
        val dataMesmoAno = LocalDateTime.of(2026, 3, 5, 9, 5).atZone(zone).toInstant().toEpochMilli()
        val dataOutroAno = LocalDateTime.of(2027, 1, 5, 9, 5).atZone(zone).toInstant().toEpochMilli()

        assertEquals(
            "Passar o horário de 05/03 às 09:05 de Maria para João?",
            formatChangeClientConfirmMessage(dataMesmoAno, zone, "Maria", "João", mesmoAnoAgora),
        )
        assertEquals(
            "Passar o horário de 5 de março às 09:05 de Maria para João?",
            formatChangeClientConfirmDescription(dataMesmoAno, zone, "Maria", "João", mesmoAnoAgora),
        )
        assertEquals(
            "Passar o horário de 05/01/2027 às 09:05 de Maria para João?",
            formatChangeClientConfirmMessage(dataOutroAno, zone, "Maria", "João", mesmoAnoAgora),
        )
        assertEquals(
            "Passar o horário de 5 de janeiro de 2027 às 09:05 de Maria para João?",
            formatChangeClientConfirmDescription(dataOutroAno, zone, "Maria", "João", mesmoAnoAgora),
        )
    }

    @Test
    fun `TrocarClienteConfirmDialog expoe descricao por extenso mantendo data visual abreviada`() {
        val agoraMesmoAno = LocalDateTime.of(2026, 3, 1, 8, 0).atZone(zone).toInstant().toEpochMilli()
        val horario = LocalDateTime.of(2026, 3, 5, 9, 5).atZone(zone).toInstant().toEpochMilli()
        mostrar {
            TrocarClienteConfirmDialog(
                startsAtEpochMs = horario,
                zone = zone,
                currentClientName = "Maria",
                newClientName = "João",
                enabled = true,
                onConfirm = {},
                onDismiss = {},
                nowEpochMs = agoraMesmoAno,
            )
        }

        val corpo = textoSolto("Passar o horário de 05/03 às 09:05 de Maria para João?")
        assertEquals(
            listOf("Passar o horário de 5 de março às 09:05 de Maria para João?"),
            corpo.config.getOrNull(SemanticsProperties.ContentDescription),
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `ProfessionalRow em w320dp com fonte 2x mantem nome etiqueta horario e aviso sem partir palavras`() {
        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    ProfessionalRow(
                        professional = ProfessionalEntity("p1", "Maximiliano Albuquerque", active = false),
                        scheduleSummary = "Seg–Sex · 09:00–18:00",
                        hasNoServices = true,
                        onClick = {},
                    )
                }
            }
        }

        confereInteiro(textoSolto("Maximiliano Albuquerque"), "ProfessionalRow nome w320dp 2x")
        confereInteiro(textoSolto("Pausado"), "ProfessionalRow etiqueta w320dp 2x")
        confereInteiro(textoSolto("Seg–Sex · 09:00–18:00"), "ProfessionalRow horario w320dp 2x")
        confereInteiro(textoSolto("Não faz nenhum serviço ainda"), "ProfessionalRow aviso sem servicos w320dp 2x")
    }
}
