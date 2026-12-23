package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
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
import java.util.TimeZone

/**
 * Testes de regressão em Robolectric/Compose para datas e horas nas bordas (caça 23: H3, H4 e H5):
 * - H3: HealthPanel formata avisos no fuso horário da barbearia (não no fuso do aparelho).
 * - H4: TeamSchedulePanel, NovoAgendamentoScreen e RemarcarSheet acompanham a virada da meia-noite.
 * - H5: NovoAgendamentoScreen e RemarcarSheet recusam encaixe em horário inexistente no horário de verão.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class DateTimeEdgeDefectsTest : ShellHarness() {

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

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

    private fun ShellTestActivity.topWindowTexts(): List<String> =
        roots(this).last().walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun ShellTestActivity.isSelectedInTopWindow(label: String): Boolean =
        roots(this).last().walk().any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    private fun ShellTestActivity.clickPrefix(prefix: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(prefix) }
                }
        } ?: error("nenhum botão começando com '$prefix' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$prefix' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        fun find(): SemanticsNode? {
            val dialogRoot = roots(this).lastOrNull() ?: return null
            return dialogRoot.walk().firstOrNull { node ->
                if (!node.config.contains(SemanticsProperties.Selected) || !node.config.contains(SemanticsActions.OnClick)) {
                    return@firstOrNull false
                }
                val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                labels.any { label -> yearText in label && dayRegex.containsMatchIn(label) }
            }
        }
        var found = find()
        var tries = 0
        while (found == null && tries++ < 40) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("dia $dayOfMonth/$year não encontrado no DatePicker; textos: ${texts(this)}")
    }

    @Test
    fun `H3 HealthPanel formats dismissed confirmation warning in business timezone instead of device timezone`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousTimeZone = TimeZone.getDefault()
        val warning =
            "A resposta para João já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        // 2020-06-15T02:30:00Z:
        // - no fuso do aparelho (UTC): 15/06 às 02:30
        // - em America/Rio_Branco (UTC-5): 14/06 às 21:30
        // - em America/Noronha (UTC-2): 15/06 às 00:30
        val recordedAt = Instant.parse("2020-06-15T02:30:00Z").toEpochMilli()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            settings.clearLocalData()
            settings.recordDismissedConfirmationWarning(warning, recordedAt)
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Rio_Branco"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows("Último aviso do robô", "Atual: Acre", warning, "14/06 às 21:30")
            activity.doesNotShow("15/06 às 02:30")

            activity.click("Ferramentas de suporte")
            activity.shows("Saúde do sistema", "Estado atualizado localmente.")
            awaitCondition("esperava '14/06 às 21:30' no cartão de Funcionamento e no HealthPanel") {
                texts(activity).count { it == "14/06 às 21:30" } == 2
            }
            activity.doesNotShow("15/06 às 02:30")

            // Trocar o fuso da barbearia para Fernando de Noronha deve atualizar ambos juntos.
            activity.click("Fernando de Noronha")
            activity.click("Salvar horário")
            activity.shows("Atual: Fernando de Noronha")
            awaitCondition("esperava '15/06 às 00:30' em ambos os cartões após trocar o fuso") {
                texts(activity).count { it == "15/06 às 00:30" } == 2
            }
            activity.doesNotShow("15/06 às 02:30", "14/06 às 21:30")
        } finally {
            settings.clearLocalData()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `H4 TeamSchedulePanel updates default block date across midnight on resume and keeps explicit future date`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = LocalDate.of(2031, 2, 4)
        val wednesday = LocalDate.of(2031, 2, 5)
        val thursday = LocalDate.of(2031, 2, 6)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Rafael")
            activity.click("Rafael")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031")

            // Retoma na manhã seguinte: sem data escolhida manualmente, acompanha hoje (04/02) e salva em hoje.
            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(tuesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("Data: 04/02/2031")
            activity.doesNotShow("Data: 03/02/2031")

            activity.click("Salvar bloqueio")
            activity.shows("Bloqueio salvo. Confira os agendamentos já marcados.")
            val savedBlocks = awaitDb({ db.dao().allTimeBlocks() }, { it.size == 1 })
            assertEquals(tuesday.atStartOfDay(zone).toInstant().toEpochMilli(), savedBlocks.single().startsAtEpochMs)
            assertEquals(wednesday.atStartOfDay(zone).toInstant().toEpochMilli(), savedBlocks.single().endsAtEpochMs)

            // Confirmar o próprio "hoje" (04/02) no seletor não trava a data em ontem na próxima meia-noite.
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.shows("Data: 04/02/2031")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(wednesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("Data: 05/02/2031")
            activity.doesNotShow("Data: 04/02/2031")

            // Escolher uma data futura (10/02) manualmente é preservado na virada da meia-noite.
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            val day10 = activity.awaitDatePickerDay(10, 2031)
            check(day10.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 10 recusou o toque" }
            settle()
            activity.click("Selecionar")
            activity.shows("Data: 10/02/2031")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(thursday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("Data: 10/02/2031")
            activity.doesNotShow("Data: 06/02/2031")

            // O dia escolhido chega e passa: a data volta a acompanhar hoje, em vez de ficar no passado.
            listOf(10, 11).forEach { day ->
                controller!!.pause(); settle()
                fakeNow = LocalDateTime.of(LocalDate.of(2031, 2, day), LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
                controller!!.resume(); settle()
                activity.shows("Data: $day/02/2031")
            }
            activity.doesNotShow("Data: 10/02/2031")

            // Pular o dia escolhido inteiro (celular guardado) também não deixa a data para trás.
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            check(activity.awaitDatePickerDay(13, 2031).config[SemanticsActions.OnClick].action!!.invoke()) { "dia 13 recusou o toque" }
            settle()
            activity.click("Selecionar")
            activity.shows("Data: 13/02/2031")
            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(LocalDate.of(2031, 2, 15), LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()
            activity.shows("Data: 15/02/2031")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `H4 NovoAgendamento tracks midnight after tapping Hoje and falls back to today when selected day becomes past`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = LocalDate.of(2031, 2, 4)
        val thursday = LocalDate.of(2031, 2, 6)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                for (dow in 1..4) {
                    db.dao().saveWorkingHours(WorkingHoursEntity("w-$dow", "p1", dow, 9 * 60, 12 * 60))
                }
            }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento()))
            activity.shows("Horários livres de Rafael", "Hoje", "Amanhã")

            // Tocar Amanhã e voltar para Hoje não pode travar a data em ontem ao passar da meia-noite.
            activity.click("Amanhã")
            activity.shows("09:00")
            assertTrue(activity.isSelectedInTopWindow("Amanhã"))

            activity.click("Hoje")
            activity.shows("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            assertTrue(activity.isSelectedInTopWindow("Hoje"))

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(tuesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("09:00")
            awaitCondition("chip Hoje deve estar selecionado após virar a meia-noite") {
                activity.isSelectedInTopWindow("Hoje")
            }
            activity.doesNotShow("Seg, 3")

            // Escolher Amanhã (quarta 05/02) e deixar virar até quinta 06/02: dia passado volta para Hoje.
            activity.click("Amanhã")
            assertTrue(activity.isSelectedInTopWindow("Amanhã"))

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(thursday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("09:00")
            awaitCondition("quando a data escolhida fica antes de hoje, deve voltar para Hoje") {
                activity.isSelectedInTopWindow("Hoje")
            }
            activity.doesNotShow("Qua, 5")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `H4 RemarcarSheet tracks midnight after tapping Hoje and falls back to today when selected day becomes past`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = LocalDate.of(2031, 2, 4)
        val thursday = LocalDate.of(2031, 2, 6)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        val mondayStart = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                for (dow in 1..4) {
                    db.dao().saveWorkingHours(WorkingHoursEntity("w-$dow", "p1", dow, 9 * 60, 12 * 60))
                }
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", mondayStart, mondayStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Maria")
            activity.click("Maria")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "Hoje", "Amanhã")

            activity.click("Amanhã")
            activity.shows("09:00")
            assertTrue(activity.isSelectedInTopWindow("Amanhã"))

            activity.click("Hoje")
            activity.shows("Sem horários livres neste dia. Escolha outra data.")
            assertTrue(activity.isSelectedInTopWindow("Hoje"))

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(tuesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            awaitCondition("RemarcarSheet deve atualizar os horários livres e acompanhar Hoje após a virada da meia-noite") {
                "09:00" in activity.topWindowTexts() && activity.isSelectedInTopWindow("Hoje")
            }
            assertTrue(
                "dia passado 'Seg, 3' não pode permanecer na faixa de RemarcarSheet; textos: ${activity.topWindowTexts()}",
                activity.topWindowTexts().none { it == "Seg, 3" },
            )

            // Escolher Amanhã (quarta 05/02) e deixar virar até quinta 06/02: volta para Hoje.
            activity.click("Amanhã")
            assertTrue(activity.isSelectedInTopWindow("Amanhã"))

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(thursday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            awaitCondition("RemarcarSheet deve voltar para Hoje quando a data escolhida fica no passado") {
                "09:00" in activity.topWindowTexts() && activity.isSelectedInTopWindow("Hoje")
            }
            assertTrue(
                "dia passado 'Qua, 5' não pode permanecer na faixa de RemarcarSheet; textos: ${activity.topWindowTexts()}",
                activity.topWindowTexts().none { it == "Qua, 5" },
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `H5 NovoAgendamento and RemarcarSheet reject nonexistent America_New_York 2026-03-08 02_30 DST encaixe`() {
        val ny = ZoneId.of("America/New_York")
        val dstDay = LocalDate.of(2026, 3, 8) // domingo: 02:00..02:59 não existem em America/New_York
        val fakeNow = LocalDateTime.of(dstDay, LocalTime.of(0, 30)).atZone(ny).toInstant().toEpochMilli()
        val start0330 = LocalDateTime.of(dstDay, LocalTime.of(3, 30)).atZone(ny).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            // 1) NovoAgendamentoScreen pré-preenchido com 02:30 (quando 03:30 está livre): recusa 02:30 e não habilita confirmação.
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/New_York"))
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-dst-1", "p1", dstDay.dayOfWeek.value, 1 * 60, 6 * 60))
            }

            val prefilled = launch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = "2026-03-08", time = "02:30")),
            )
            prefilled.shows("Horários livres de Rafael", "01:00", "03:00", "Outro horário")
            prefilled.click("Maria")
            prefilled.doesNotShow("02:30 · encaixe")
            assertTrue("horário inexistente 02:30 não pode habilitar confirmação", prefilled.isDisabled("Confirmar agendamento"))
            // Controle positivo: escolher 03:00 (existente) habilita a confirmação normalmente.
            prefilled.click("03:00")
            assertFalse("horário válido 03:00 deve habilitar confirmação", prefilled.isDisabled("Confirmar agendamento"))

            // 2) NovoAgendamentoScreen: confirmação manual via "Outro horário" (abre em 02:30) recusa com erro de encaixe.
            runBlocking {
                db.dao().deleteWorkingHours("w-dst-1")
                db.dao().saveWorkingHours(WorkingHoursEntity("w-dst-2", "p1", dstDay.dayOfWeek.value, 2 * 60 + 30, 4 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start0330, start0330 + 30 * 60_000L, "CONFIRMED"),
                )
            }

            val novoManual = relaunch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = "2026-03-08")),
            )
            novoManual.shows(
                "Maria",
                "Sem horários livres neste dia. Escolha outra data ou outro profissional.",
                "Outro horário",
            )
            novoManual.click("Maria")
            novoManual.click("Outro horário")
            novoManual.shows("Selecionar", "Cancelar")
            novoManual.click("Selecionar")
            novoManual.shows("Horário fora do expediente deste profissional.")
            novoManual.doesNotShow("Já existe outro agendamento nesse horário.", "02:30 · encaixe")
            assertTrue("horário inexistente 02:30 não pode habilitar confirmação manual", novoManual.isDisabled("Confirmar agendamento"))

            // 3) RemarcarSheet: confirmação manual via "Outro horário" (abre em 02:30) recusa com erro de encaixe
            // sem confundir 02:30 com o agendamento existente das 03:30.
            runBlocking {
                db.dao().deleteWorkingHours("w-dst-2")
                db.dao().saveService(ServiceEntity("s1", "Corte", 45, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-dst-3", "p1", dstDay.dayOfWeek.value, 2 * 60 + 30, 4 * 60 + 15))
                db.dao().updateAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start0330, start0330 + 45 * 60_000L, "CONFIRMED"),
                )
            }

            val remarcar = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            remarcar.shows("Maria", "03:30")
            remarcar.click("Maria")
            remarcar.click("Remarcar horário")
            remarcar.shows("Sem horários livres neste dia. Escolha outra data.", "Outro horário")
            remarcar.click("Outro horário")
            remarcar.shows("Selecionar", "Cancelar")
            remarcar.click("Selecionar")
            remarcar.shows("Horário fora do expediente deste profissional.")
            remarcar.doesNotShow("Este já é o horário atual.", "02:30 · encaixe")
            assertTrue("horário inexistente 02:30 não pode habilitar remarcação", remarcar.isDisabled("Confirmar novo horário"))
            assertEquals(start0330, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    private fun ShellTestActivity.scrollDayStripToOutraData() {
        val mainBounds = roots(this).first().boundsInRoot
        for (i in 0 until 20) {
            val outraData = roots(this).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Outra data" }
                    }
            }
            if (outraData != null) {
                val b = outraData.boundsInRoot
                if (b.width > 0f && b.left >= 0f && b.right <= mainBounds.right + 1f) break
            }
            val row = roots(this).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: break
            val axis = row.config[SemanticsProperties.HorizontalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) break
            val ok = row.config[SemanticsActions.ScrollBy].action!!.invoke(360f, 0f)
            if (!ok) break
            repeat(3) { settle() }
        }
    }

    @Test
    fun `AgendaDatePickerDialog advances past selection to new minDate across midnight and preserves future selection`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = LocalDate.of(2031, 2, 4)
        val wednesday = LocalDate.of(2031, 2, 5)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Caio"))
                db.dao().saveService(ServiceEntity("s1", "Barba", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                for (dow in 1..4) {
                    db.dao().saveWorkingHours(WorkingHoursEntity("w-$dow", "p1", dow, 9 * 60, 12 * 60))
                }
            }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento()))
            activity.shows("Horários livres de Caio", "Hoje", "Amanhã")

            activity.scrollDayStripToOutraData()
            activity.click("Outra data")
            activity.shows("Selecione a data", "03/02/2031", "Selecionar")
            assertFalse("antes da meia-noite Selecionar deve estar habilitado", activity.isDisabled("Selecionar"))

            // Passa da meia-noite com o calendário aberto: 03/02 vira passado, avança para 04/02 e desabilita 03/02.
            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(tuesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            awaitCondition("após a meia-noite a seleção deve avançar para 04/02/2031 com Selecionar habilitado") {
                "04/02/2031" in activity.topWindowTexts() && !activity.isDisabled("Selecionar")
            }
            assertTrue(
                "dia passado 03/02 deve ficar desabilitado no calendário após a virada",
                activity.awaitDatePickerDay(3, 2031).config.contains(SemanticsProperties.Disabled),
            )
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.shows("09:00")

            // Controle: uma data futura (10/02) escolhida antes da meia-noite continua selecionada após virar para 05/02.
            activity.scrollDayStripToOutraData()
            activity.click("Outra data")
            activity.shows("Selecione a data", "04/02/2031", "Selecionar")
            val day10 = activity.awaitDatePickerDay(10, 2031)
            check(day10.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 10 recusou o toque" }
            settle()
            activity.shows("10/02/2031")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(wednesday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            awaitCondition("dia passado 04/02 deve ficar desabilitado mantendo 10/02/2031 selecionada") {
                activity.awaitDatePickerDay(4, 2031).config.contains(SemanticsProperties.Disabled) &&
                    "10/02/2031" in activity.topWindowTexts() &&
                    !activity.isDisabled("Selecionar")
            }
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            awaitCondition("chip Seg, 10 deve estar selecionado após confirmar 10/02") {
                activity.isSelectedInTopWindow("Seg, 10")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
