package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * A chave "permitir encaixe" decide se o barbeiro vê o botão "Outro horário" na tela de Novo agendamento. Cada teste
 * roda num Robolectric novo ([FreshSandboxRunner]) porque a tela lê o Room, que chega de outra thread.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class EncaixeScreenTest : ShellHarness() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun seedOneProfessionalAndService() = runBlocking {
        // 2031-02-03 é segunda-feira; com um só serviço e um só profissional ativos, a tela já os escolhe sozinha.
        db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
    }

    @Test fun `on a new device encaixe is allowed and Novo agendamento offers Outro horario`() {
        assertTrue("aparelho novo: o encaixe vem permitido", permitirEncaixe(context))
        seedOneProfessionalAndService()
        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows("Horários livres de Rafael", "Outro horário")
    }

    @Test fun `with encaixe switched off Novo agendamento does not offer Outro horario`() {
        salvarPermitirEncaixe(context, false)
        assertFalse(permitirEncaixe(context))
        seedOneProfessionalAndService()
        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        // a tela chegou até a grade de horários (controle positivo) e mesmo assim o botão do encaixe não existe
        activity.shows("Horários livres de Rafael")
        Thread.sleep(300); settle() // dá tempo de a tela inteira compor antes de afirmar que algo NÃO está lá
        assertTrue("o botão do encaixe apareceu com a chave desligada; tem: ${texts(activity)}", texts(activity).none { it.contains("Outro horário") })
    }

    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    @Test fun `Novo agendamento rejects confirming a slot that became past and shows error`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(13, 59, 20)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            seedOneProfessionalAndService()
            runBlocking { db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567")) }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
            activity.shows("Maria", "Horários livres de Rafael", "14:00")
            activity.click("Maria")
            activity.click("14:00")
            activity.shows("14:00 às 14:30")

            fakeNow = LocalDateTime.of(monday, LocalTime.of(14, 0, 15)).atZone(zone).toInstant().toEpochMilli()
            activity.click("Confirmar agendamento")
            activity.shows("Esse horário já passou. Escolha outro.")
            Thread.sleep(150); settle()

            assertTrue(
                "horário passado não pode ser gravado no banco",
                runBlocking { db.dao().appointments().first() }.isEmpty(),
            )
            activity.doesNotShow("14:00", "Agendamento salvo.")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    @Test fun `Novo agendamento refreshes clock on resume and removes elapsed slots`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            seedOneProfessionalAndService()
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
            activity.shows("Horários livres de Rafael", "09:30", "11:30")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(monday, LocalTime.of(11, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("11:30")
            activity.doesNotShow("09:30", "10:00", "10:30", "11:00")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    @Test fun `Novo agendamento syncs initial date to saved non-Brasilia timezone near midnight`() {
        // 2031-02-03T02:30:00Z é segunda 00:30 em America/Noronha (UTC-2), mas ainda domingo 23:30 em Brasília (UTC-3).
        val noronhaInstant = Instant.parse("2031-02-03T02:30:00Z").toEpochMilli()
        agendaNowEpochMs = { noronhaInstant }
        try {
            runBlocking { db.dao().saveSettings(BotSettingsEntity(timezone = "America/Noronha")) }
            seedOneProfessionalAndService()

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento()))
            activity.shows("Horários livres de Rafael", "Hoje", "09:00")
            activity.doesNotShow("Dom, 2")
            val hojeSelected = roots(activity).flatMap { it.walk().toList() }.any { node ->
                node.config.getOrNull(SemanticsProperties.Selected) == true &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Hoje" }
                    }
            }
            assertTrue("o chip 'Hoje' deveria estar selecionado no fuso America/Noronha", hojeSelected)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
