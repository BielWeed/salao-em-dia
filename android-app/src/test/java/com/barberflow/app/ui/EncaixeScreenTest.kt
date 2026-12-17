package com.barberflow.app.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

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
}
