package com.barberflow.app.agenda

import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * Regressoes do lote 05117-datepicker-range:
 * - AGENDA_YEAR_RANGE cobre 1900..2100 e toda a faixa do pager semanal da Agenda (1970..2169).
 * - AgendaDatePickerDialog (padrao w360dp e compacto w320dp) abre sem IllegalArgumentException
 *   para a ultima pagina do pager (2169), datas em 2105 e datas fora da faixa (1899 e 2175).
 * - minDate nunca e violado mesmo quando excede AGENDA_MAX_DATE.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AgendaDatePickerRange05117Test : ClientesHarness() {
    private val refToday: LocalDate = LocalDate.of(2026, 12, 29)
    private val lastPageMonday: LocalDate = weekMondayForPage(AGENDA_WEEK_PAGE_COUNT - 1)

    @Test(timeout = 30_000)
    fun `AGENDA_YEAR_RANGE cobre 1900_2100 e pager e clampAgendaDate limita extremos`() {
        val firstMonday = weekMondayForPage(0)
        val lastSunday = lastPageMonday.plusDays(6)

        assertTrue(1900 in AGENDA_YEAR_RANGE)
        assertTrue(2100 in AGENDA_YEAR_RANGE)
        assertTrue(firstMonday.year in AGENDA_YEAR_RANGE)
        assertTrue(lastPageMonday.year in AGENDA_YEAR_RANGE)
        assertTrue(lastSunday.year in AGENDA_YEAR_RANGE)
        assertEquals(LocalDate.of(2169, 4, 24), lastPageMonday)
        assertEquals(AGENDA_MIN_DATE, clampAgendaDate(LocalDate.of(1899, 12, 31)))
        assertEquals(AGENDA_MAX_DATE, clampAgendaDate(LocalDate.of(2175, 6, 15)))
        assertEquals(LocalDate.of(2105, 1, 1), clampAgendaDate(LocalDate.of(2105, 1, 1)))
        assertEquals(lastPageMonday, clampAgendaDate(lastPageMonday))
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog aceita ultima pagina do pager 2169 e confirma`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = lastPageMonday,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", lastPageMonday.format(DATE_BR_FORMATTER), "Selecionar")
        clicar("Selecionar")
        assertEquals(lastPageMonday, picked)
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog aceita 2105-01-01 e confirma`() {
        val date2105 = LocalDate.of(2105, 1, 1)
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = date2105,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "01/01/2105", "Selecionar")
        clicar("Selecionar")
        assertEquals(date2105, picked)
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog limita 1899-12-31 para 1900-01-01 sem erro`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = LocalDate.of(1899, 12, 31),
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "01/01/1900", "Selecionar")
        clicar("Selecionar")
        assertEquals(AGENDA_MIN_DATE, picked)
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog avanca 1899-12-31 para minDate sem violar limite`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = LocalDate.of(1899, 12, 31),
                minDate = refToday,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "29/12/2026", "Selecionar")
        clicar("Selecionar")
        assertEquals(refToday, picked)
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog limita 2175-06-15 para 2169-12-31 com minDate nulo`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = LocalDate.of(2175, 6, 15),
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "31/12/2169", "Selecionar")
        clicar("Selecionar")
        assertEquals(AGENDA_MAX_DATE, picked)
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog bloqueia confirmacao se minDate ultrapassa 2169`() {
        val futureMin = LocalDate.of(2175, 6, 15)
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = futureMin,
                minDate = futureMin,
                today = futureMin,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "Escolha uma data", "Selecionar")
        assertFalse(nodeWithText("Selecionar").isEnabled())
        assertNull(picked)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog aceita 2169 da ultima pagina e confirma`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = lastPageMonday,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", lastPageMonday.format(DATE_BR_FORMATTER), "Selecionar")
        clicar("Selecionar")
        assertEquals(lastPageMonday, picked)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog aceita 2105-01-01 e confirma`() {
        val date2105 = LocalDate.of(2105, 1, 1)
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = date2105,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "01/01/2105", "Selecionar")
        clicar("Selecionar")
        assertEquals(date2105, picked)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog limita 1899-12-31 e trava mes anterior`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = LocalDate.of(1899, 12, 31),
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "01/01/1900", "Selecionar")
        assertFalse(nodeWithDescription("Mês anterior").isEnabled())
        clicar("Selecionar")
        assertEquals(AGENDA_MIN_DATE, picked)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog em 2169-12-31 trava proximo mes e confirma`() {
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = AGENDA_MAX_DATE,
                today = refToday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "31/12/2169", "Selecionar")
        assertFalse(nodeWithDescription("Próximo mês").isEnabled())
        clicar("Selecionar")
        assertEquals(AGENDA_MAX_DATE, picked)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog com minDate acima de 2169 bloqueia confirmar`() {
        val futureMin = LocalDate.of(2175, 6, 15)
        var picked: LocalDate? = null
        mostrar {
            AgendaDatePickerDialog(
                initialDate = futureMin,
                minDate = futureMin,
                today = futureMin,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }

        mostra("Selecione a data", "Escolha uma data", "Selecionar")
        assertFalse(nodeWithDescription("Próximo mês").isEnabled())
        assertFalse(nodeWithText("Selecionar").isEnabled())
        assertNull(picked)
    }
}
