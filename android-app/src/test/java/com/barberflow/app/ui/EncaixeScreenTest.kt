package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    private fun ShellTestActivity.awaitContentDescription(description: String) {
        fun present() = roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        }
        var tries = 0
        while (!present() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(
            "esperava descrição '$description' na tela; descrições: " +
                roots(this).flatMap { it.walk().toList() }
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() },
            present(),
        )
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        fun button() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        }
        var found = button()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = button()
        }
        val node = found ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun seedOneProfessionalAndService() = runBlocking {
        // 2031-02-03 é segunda-feira; com um só serviço e um só profissional ativos, a tela já os escolhe sozinha.
        db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
    }

    @Test(timeout = 30_000)
    fun `on a new device encaixe is allowed and Novo agendamento offers Outro horario`() {
        assertTrue("aparelho novo: o encaixe vem permitido", permitirEncaixe(context))
        seedOneProfessionalAndService()
        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows("Horários livres de Rafael", "Outro horário")
    }

    @Test(timeout = 30_000)
    fun `with encaixe switched off Novo agendamento does not offer Outro horario`() {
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
    @Test(timeout = 30_000)
    fun `Novo agendamento rejects confirming a slot that became past and shows error`() {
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
    @Test(timeout = 30_000)
    fun `Novo agendamento refreshes clock on resume and removes elapsed slots`() {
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
    @Test(timeout = 30_000)
    fun `Novo agendamento syncs initial date to saved non-Brasilia timezone near midnight`() {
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

    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    @Test(timeout = 30_000)
    fun `with encaixe switched off Agenda shows gap fitting longer active service and tapping opens valid booking time`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val wednesday = LocalDate.of(2031, 2, 5)
        fun epoch(hour: Int, minute: Int): Long =
            LocalDateTime.of(wednesday, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        val fakeNow = epoch(8, 0)
        agendaNowEpochMs = { fakeNow }
        salvarPermitirEncaixe(context, false)
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-busy", "Bruno", "34991112222"))
                db.dao().saveClient(ClientEntity("c-new", "Lucas", "34993334444"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s-barba", "Barba", 30, 2_500L))
                db.dao().saveService(ServiceEntity("s-corte", "Corte", 40, 4_000L))
                db.dao().saveService(ServiceEntity("s-completo", "Completo", 60, 6_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-barba")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-corte")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-completo"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", wednesday.dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-am", "c-busy", "p1", "s-corte", epoch(9, 0), epoch(9, 40), "CONFIRMED"),
                )
                db.dao().saveTimeBlock(
                    TimeBlockEntity("blk-pm", "p1", epoch(10, 20), epoch(12, 0), "Pausa"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("09:40")
            activity.showsInDescription("Bruno")
            activity.awaitContentDescription("09:40, livre até 10:20, agendar")

            activity.clickByContentDescription("09:40, livre até 10:20, agendar")
            activity.shows("Confirmar agendamento", "Barba · 30 min · R$ 25", "Corte · 40 min · R$ 40")

            // Ao escolher Corte (40 min), o horário pré-escolhido 09:40 continua válido sem erro.
            activity.click("Corte · 40 min · R$ 40")
            activity.shows("Horários livres de Rafael", "09:40", "09:40 às 10:20")

            // Barba (30 min) também começa quando o atendimento das 09:00 termina.
            activity.click("Barba · 30 min · R$ 25")
            activity.shows("Horários livres de Rafael", "09:40 às 10:10")

            // Ao trocar para Completo (60 min), que não cabe em nenhum espaço deste dia, limpa sem erro.
            activity.click("Completo · 60 min · R$ 60")
            activity.shows("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            activity.doesNotShow("09:40", "Horário indisponível. Confira expediente e conflitos.")

            // Volta para Corte, escolhe 09:40 e Lucas e confirma o agendamento.
            activity.click("Corte · 40 min · R$ 40")
            activity.shows("09:40")
            activity.click("09:40")
            activity.click("Lucas")
            activity.click("Confirmar agendamento")
            activity.shows("Agendamento salvo.")
            activity.showsInDescription("Lucas")

            val saved = runBlocking { db.dao().appointments().first() }.firstOrNull { it.clientId == "c-new" }
            assertEquals(epoch(9, 40), saved?.startsAtEpochMs)
            assertEquals(epoch(10, 20), saved?.endsAtEpochMs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
            limparPermitirEncaixe(context)
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h900dp")
    @Test(timeout = 30_000)
    fun `with encaixe switched off Agenda ignores a longer service that this professional does not do`() {
        // Só do Salão: agora são 09:31 e a escova (40 min) caberia às 09:40, mas é um serviço que ela não faz.
        // A manicure (30 min) só teria 10:00, que cruza a pausa das 10:20.
        val zone = ZoneId.of("America/Sao_Paulo")
        val wednesday = LocalDate.of(2031, 2, 5)
        fun epoch(hour: Int, minute: Int): Long =
            LocalDateTime.of(wednesday, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        val fakeNow = epoch(9, 31)
        agendaNowEpochMs = { fakeNow }
        salvarPermitirEncaixe(context, false)
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-busy", "Bruna", "34991112222"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafaela"))
                db.dao().saveService(ServiceEntity("s-mao", "Manicure", 30, 2_500L))
                db.dao().saveService(ServiceEntity("s-escova", "Escova", 40, 4_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-mao"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", wednesday.dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-am", "c-busy", "p1", "s-mao", epoch(9, 0), epoch(9, 30), "CONFIRMED"),
                )
                db.dao().saveTimeBlock(TimeBlockEntity("blk-pm", "p1", epoch(10, 20), epoch(11, 0), "Pausa"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Bruna")
            activity.awaitContentDescription("11:00, livre até 12:00, agendar")
            assertTrue(
                "não esperava descrição 'livre até 10:20' com encaixe desligado",
                roots(activity).flatMap { it.walk().toList() }
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                    .none { it.contains("livre até 10:20") },
            )
            assertFalse(
                "não esperava 'Livre até 10:20' na árvore sem mesclar",
                "Livre até 10:20" in unmergedTexts(activity),
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
            limparPermitirEncaixe(context)
        }
    }
}
