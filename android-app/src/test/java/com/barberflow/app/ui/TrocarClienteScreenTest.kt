package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class TrocarClienteScreenTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val dayMonthFormatter = DateTimeFormatter.ofPattern("dd/MM", Locale.forLanguageTag("pt-BR"))

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    @Test fun `tapping Trocar cliente, picking another client and confirming moves the appointment in the database`() {
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val end = start + 1_800_000L
        val expectedDayMonth = today.format(dayMonthFormatter)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, end, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria")
        activity.shows("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")

        activity.click("Trocar cliente")
        activity.shows("ESCOLHA O CLIENTE", "Maria", "(11) 90000-0001", "atual", "João", "(11) 90000-0002")
        activity.doesNotShow("Buscar por nome")
        assertTrue("o cliente atual precisa aparecer desabilitado", activity.isDisabled("atual"))
        assertTrue("a linha de Maria (atual) precisa estar desabilitada", activity.isDisabled("Maria"))
        assertFalse("outro cliente precisa estar habilitado", activity.isDisabled("João"))

        activity.click("João")
        activity.shows(
            "Passar o horário de $expectedDayMonth às 12:00 de Maria para João?",
            "Cancelar",
            "Passar horário",
        )

        activity.click("Passar horário")
        activity.shows("Horário passado para João.", "João")
        val updated = awaitDb({ db.dao().appointment("a1") }, { it?.clientId == "c2" })
        assertEquals("c2", updated?.clientId)
        assertEquals(start, updated?.startsAtEpochMs)
        assertEquals(end, updated?.endsAtEpochMs)
        assertEquals("p1", updated?.professionalId)
        assertEquals("s1", updated?.serviceId)
        assertEquals("CONFIRMED", updated?.status)
        settle()
        activity.doesNotShow("Passar horário", "Cancelar agendamento")
    }

    @Test fun `tapping Cancelar in the confirmation dialog keeps the original client unchanged`() {
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val end = start + 1_800_000L
        val expectedDayMonth = today.format(dayMonthFormatter)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, end, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria")
        activity.click("Trocar cliente")
        activity.click("João")
        activity.shows(
            "Passar o horário de $expectedDayMonth às 12:00 de Maria para João?",
            "Cancelar",
            "Passar horário",
        )

        activity.click("Cancelar")
        settle()
        activity.doesNotShow("Passar horário")
        activity.shows("Trocar cliente", "atual")
        Thread.sleep(200)
        settle()
        val persisted = runBlocking { db.dao().appointment("a1") }
        assertEquals("c1", persisted?.clientId)
    }

    @Test fun `search box appears when there are more than 8 registered clients`() {
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            for (index in 2..9) {
                db.dao().saveClient(ClientEntity("c$index", "Cliente $index", ""))
            }
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria")
        activity.click("Trocar cliente")
        activity.shows("Buscar por nome", "Maria", "atual")
    }

    @Test fun `Remarcar rejects confirming a slot that became past and preserves original appointment`() {
        val today = LocalDate.now(zone)
        val originalStart = today.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        val originalEnd = originalStart + 1_800_000L
        var fakeNow = today.atTime(13, 59, 20).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", today.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", originalStart, originalEnd, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Maria")
            activity.click("Maria")
            activity.shows("Remarcar horário")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "14:00")
            activity.click("14:00")

            fakeNow = today.atTime(14, 0, 15).atZone(zone).toInstant().toEpochMilli()
            activity.click("Confirmar novo horário")
            activity.shows("Esse horário já passou. Escolha outro.")
            Thread.sleep(150); settle()

            val persisted = runBlocking { db.dao().appointment("a1") }
            assertEquals(originalStart, persisted?.startsAtEpochMs)
            assertEquals(originalEnd, persisted?.endsAtEpochMs)
            activity.doesNotShow("14:00", "Agendamento atualizado.")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test fun `Remarcar refreshes clock on resume and removes elapsed slots`() {
        val today = LocalDate.now(zone)
        val originalStart = today.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        var fakeNow = today.atTime(9, 0, 0).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", today.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", originalStart, originalStart + 1_800_000L, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Maria")
            activity.click("Maria")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "09:30", "11:30")

            controller!!.pause(); settle()
            fakeNow = today.atTime(11, 0, 0).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("11:30")
            activity.doesNotShow("09:30", "10:00", "10:30", "11:00")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
