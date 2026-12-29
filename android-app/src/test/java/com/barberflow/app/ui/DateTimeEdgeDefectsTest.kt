package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ERASE_COMPLETE_MESSAGE
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotDiary
import com.barberflow.app.saveBusinessTimezone
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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

    private fun ShellTestActivity.isSelectedByDescriptionInTopWindow(description: String): Boolean =
        roots(this).last().walk().any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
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
        // 4 dias atrás às 02:30 UTC (sempre dentro do TTL de 7 dias e sempre antes de "Ontem" nos 3 fusos):
        // - no fuso do aparelho (UTC): utcDay às 02:30
        // - em America/Rio_Branco (UTC-5): acreDay às 21:30
        // - em America/Noronha (UTC-2): utcDay às 00:30
        assumeNotNearMidnight(ZoneOffset.UTC)
        val utcDate = LocalDate.now(ZoneOffset.UTC).minusDays(4)
        val recordedAt = utcDate.atTime(2, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        val ddMm = DateTimeFormatter.ofPattern("dd/MM", Locale.ROOT)
        val utcDay = utcDate.format(ddMm)
        val acreDay = utcDate.minusDays(1).format(ddMm)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            settings.clearLocalData()
            context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
            settings.recordDismissedConfirmationWarning(warning, recordedAt)
            RobotDiary(context, now = { recordedAt }).recordDisconnected()
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Rio_Branco"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows("Último aviso do robô", "Atual: Acre", warning, "$acreDay às 21:30")
            activity.doesNotShow("$utcDay às 02:30")

            activity.click("Ferramentas de suporte")
            activity.shows("Saúde do sistema", "Estado atualizado localmente.")
            awaitCondition("esperava '$acreDay às 21:30' no cartão de Funcionamento e no HealthPanel") {
                texts(activity).count { it == "$acreDay às 21:30" } == 2
            }
            activity.shows("$acreDay 21:30:00 Android desligou o ouvinte")
            activity.doesNotShow("$utcDay às 02:30", "$utcDay 02:30:00 Android desligou o ouvinte")

            // Trocar o fuso da barbearia para Fernando de Noronha deve atualizar ambos juntos.
            activity.click("Fernando de Noronha")
            activity.click("Salvar horário")
            activity.shows("Atual: Fernando de Noronha")
            awaitCondition("esperava '$utcDay às 00:30' em ambos os cartões após trocar o fuso") {
                texts(activity).count { it == "$utcDay às 00:30" } == 2
            }
            awaitCondition("esperava o diário do robô atualizado para Fernando de Noronha") {
                texts(activity).any { it == "$utcDay 00:30:00 Android desligou o ouvinte" }
            }
            activity.doesNotShow("$utcDay às 02:30", "$acreDay às 21:30", "$acreDay 21:30:00 Android desligou o ouvinte")
        } finally {
            settings.clearLocalData()
            context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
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
            activity.showsInDescription("Maria")
            activity.clickByDescriptionContaining("Maria")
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
            val start0300 = LocalDateTime.of(dstDay, LocalTime.of(3, 0)).atZone(ny).toInstant().toEpochMilli()
            runBlocking {
                db.dao().deleteWorkingHours("w-dst-1")
                db.dao().saveWorkingHours(WorkingHoursEntity("w-dst-2", "p1", dstDay.dayOfWeek.value, 2 * 60 + 30, 4 * 60))
                // Bloqueia 03:00..03:30 (agora parte válida de 02:30..04:00 após o ajuste de gap DST) para manter a grade vazia
                // e abrir o seletor no fallback 02:30 (firstStartMinute).
                db.dao().saveTimeBlock(TimeBlockEntity("b-dst-0300", "p1", start0300, start0330, "Pausa"))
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
            remarcar.shows("03:30")
            remarcar.showsInDescription("Maria")
            remarcar.clickByDescriptionContaining("Maria")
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
                activity.isSelectedByDescriptionInTopWindow("segunda-feira, 10 de fevereiro")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    private fun prepareHealthyRobotForInstalacao(context: Context): Pair<MessagingSettings, File> {
        val settings = MessagingSettings(context)
        settings.clearLocalData()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "tz-keys-${System.nanoTime()}").apply { mkdirs() }
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(
                store = object : ActivationStore {
                    override fun read(): String? = token
                    override fun write(value: String) = Unit
                    override fun clear() = Unit
                },
                verifier = keys.verifier,
                deviceId = { deviceId },
            ),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(info)
        val powerManager = context.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        return settings to keysDir
    }

    @Test
    fun `InstalacaoScreen warns on Brazilian timezone mismatch without changing saved zone and clears once matched`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val (settings, keysDir) = prepareHealthyRobotForInstalacao(context)
        val warningText = "O celular e a agenda estão em horários diferentes. Toque aqui para conferir."
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
                db.dao().saveClient(ClientEntity("c1", "Henrique", ""))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.shows("Funcionamento", warningText, "Atenção")
            activity.doesNotShow("Diagnóstico e fuso horário", "Tudo certo")
            assertEquals("America/Sao_Paulo", runBlocking { db.dao().settingsValue()?.timezone })

            // Corrige o fuso na tela Funcionamento e volta para Instalação: o aviso deve sumir.
            activity.click("Funcionamento")
            activity.shows("Atual: Horário de Brasília")
            activity.click("Amazonas, Rondônia e Roraima")
            activity.click("Salvar horário")
            activity.shows("Atual: Amazonas, Rondônia e Roraima")
            assertEquals("America/Manaus", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Manaus" }))

            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Funcionamento", "Diagnóstico e fuso horário", "Tudo certo")
            activity.doesNotShow(warningText, "Atenção")

            // Outro fuso brasileiro com a mesma diferença de UTC (-04:00) continua sem aviso.
            controller!!.pause(); settle()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Campo_Grande"))
            controller!!.resume(); settle()
            activity.shows("Diagnóstico e fuso horário", "Tudo certo")
            activity.doesNotShow(warningText, "Atenção")

            // Voltar o celular para um fuso brasileiro diferente (-03:00) reacende o aviso no ON_RESUME.
            controller!!.pause(); settle()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            controller!!.resume(); settle()
            activity.shows(warningText, "Atenção")
            activity.doesNotShow("Diagnóstico e fuso horário", "Tudo certo")
        } finally {
            ActivationRuntime.resetForTest()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.clearLocalData()
            settings.setListenerConnected(false)
            keysDir.deleteRecursively()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `InstalacaoScreen hides timezone mismatch warning when device travels outside Brazil`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val (settings, keysDir) = prepareHealthyRobotForInstalacao(context)
        val warningText = "O celular e a agenda estão em horários diferentes. Toque aqui para conferir."
        try {
            // Primeiro confirma o aviso quando o celular está num fuso divergente dentro do Brasil.
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Manaus"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.shows("Funcionamento", warningText, "Atenção")
            activity.doesNotShow("Diagnóstico e fuso horário", "Tudo certo")

            // Viagem para fuso fora do Brasil com offset diferente (-03:00 vs -04:00): não mostra aviso.
            controller!!.pause(); settle()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Argentina/Buenos_Aires"))
            controller!!.resume(); settle()
            activity.shows("Diagnóstico e fuso horário", "Tudo certo")
            activity.doesNotShow(warningText, "Atenção")

            // Viagem para a Europa também não mostra aviso.
            controller!!.pause(); settle()
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Lisbon"))
            controller!!.resume(); settle()
            activity.shows("Diagnóstico e fuso horário", "Tudo certo")
            activity.doesNotShow(warningText, "Atenção")
        } finally {
            ActivationRuntime.resetForTest()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.clearLocalData()
            settings.setListenerConnected(false)
            keysDir.deleteRecursively()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    @Test
    fun `erasing all data in Copia adopts device Brazilian timezone before new client and preserves owner timezone chosen afterwards`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val settings = MessagingSettings(context)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
                db.dao().saveClient(ClientEntity("c-old", "Marcos Vieira", ""))
            }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
            activity.shows("Apagar todos os dados")
            activity.click("Apagar todos os dados")
            activity.shows("Apagar todos os dados?", "Apagar tudo")
            activity.click("Apagar tudo")
            activity.shows(ERASE_COMPLETE_MESSAGE)

            // Sem reabrir o app, cadastra um cliente: o fuso salvo precisa já ser o do celular.
            runBlocking {
                db.dao().saveClient(ClientEntity("c-new", "Renata Moura", "(92) 99123-4567"))
            }
            assertEquals("America/Manaus", runBlocking { db.dao().settingsValue()?.timezone })

            // Apagar de novo e escolher outro fuso com a agenda vazia: o fuso escolhido pelo dono não muda.
            activity.click(ERASE_COMPLETE_MESSAGE)
            activity.doesNotShow(ERASE_COMPLETE_MESSAGE)
            activity.click("Apagar todos os dados")
            activity.shows("Apagar todos os dados?", "Apagar tudo")
            activity.click("Apagar tudo")
            activity.shows(ERASE_COMPLETE_MESSAGE)
            assertTrue(awaitDb({ db.dao().clients().first() }, { it.isEmpty() }).isEmpty())
            assertEquals("America/Manaus", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Manaus" }))

            runBlocking { saveBusinessTimezone(db, ZoneId.of("America/Rio_Branco")) }
            assertNull(runBlocking { initializeStoreTimezoneIfEmpty(db) })
            assertEquals("America/Rio_Branco", runBlocking { db.dao().settingsValue()?.timezone })
        } finally {
            settings.clearLocalData()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `failing timezone adoption after erasing all data still shows erase success notice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val settings = MessagingSettings(context)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
                db.dao().saveClient(ClientEntity("c-fail", "Cláudio Pinto", ""))
            }
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_bot_settings_insert BEFORE INSERT ON bot_settings BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
            activity.click("Apagar todos os dados")
            activity.shows("Apagar todos os dados?", "Apagar tudo")
            activity.click("Apagar tudo")

            activity.shows(ERASE_COMPLETE_MESSAGE)
            activity.doesNotShow("Não foi possível salvar. Seus dados anteriores foram preservados.")
            assertTrue(runBlocking { db.dao().clients().first() }.isEmpty())
            assertNull("o gatilho precisou barrar a gravação do fuso", runBlocking { db.dao().settingsValue() })
        } finally {
            runCatching { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS reject_bot_settings_insert") }
            settings.clearLocalData()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while erasing all data still adopts device timezone and keeps erase success notice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val previousTimeZone = TimeZone.getDefault()
        val settings = MessagingSettings(context)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
                db.dao().saveClient(ClientEntity("c-rot", "Fábio Teixeira", ""))
            }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
            activity.click("Apagar todos os dados")
            activity.shows("Apagar todos os dados?", "Apagar tudo")

            val rotated: ShellTestActivity
            val hold = CountDownLatch(1)
            val holding = CountDownLatch(1)
            val blocker = thread { db.runInTransaction { holding.countDown(); hold.segura() } }
            try {
                assertTrue(holding.await(10, TimeUnit.SECONDS))
                activity.click("Apagar tudo")
                var tries = 0
                while (!DataMaintenanceLock.isMaintenanceActive && tries++ < 80) {
                    Thread.sleep(25)
                }
                assertTrue("apagar precisava estar em andamento antes do giro", DataMaintenanceLock.isMaintenanceActive)
                rotated = recreateActivity()
            } finally {
                hold.countDown()
                blocker.join(10_000)
            }

            rotated.shows(ERASE_COMPLETE_MESSAGE)
            assertEquals(
                "o fuso do celular precisa ser adotado mesmo quando a tela gira durante o apagar",
                "America/Manaus",
                runBlocking { db.dao().settingsValue()?.timezone },
            )
            assertTrue(runBlocking { db.dao().clients().first() }.isEmpty())
        } finally {
            settings.clearLocalData()
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `ScheduleDate in TeamSchedulePanel disables past days before today`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2031, 2, 10)
        val fakeNow = LocalDateTime.of(today, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Rafael")
            activity.click("Rafael")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 10/02/2031")
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "10/02/2031", "Selecionar")

            val dayRegex = Regex("(?<!\\d)9(?!\\d)")
            var day9: SemanticsNode? = null
            var tries = 0
            while (day9 == null && tries++ < 40) {
                day9 = roots(activity).lastOrNull()?.walk()?.firstOrNull { node ->
                    if (!node.config.contains(SemanticsProperties.Selected)) return@firstOrNull false
                    val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    labels.any { label -> "2031" in label && dayRegex.containsMatchIn(label) }
                }
                if (day9 == null) {
                    Thread.sleep(25)
                    settle()
                }
            }
            assertTrue("dia passado 09/02/2031 precisa aparecer no seletor", day9 != null)
            assertTrue("dia passado 09/02/2031 precisa estar desabilitado", day9!!.config.contains(SemanticsProperties.Disabled))
            // Mesmo forçando a ação semântica (contornando enabled=false), Selecionar precisa continuar desabilitado e bloquear a gravação.
            day9.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            val confirmar = roots(activity).last().walk().first {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == "Selecionar" }
            }
            assertTrue(
                "botão Selecionar precisa ficar desabilitado para data passada 09/02/2031",
                confirmar.config.contains(SemanticsProperties.Disabled),
            )
            confirmar.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertTrue("diálogo precisa continuar aberto após tentar confirmar data passada", activity.topWindowTexts().contains("Selecione a data"))
            activity.click("Cancelar")
            activity.shows("Data: 10/02/2031")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `RemarcarSheet formats appointment ending at next day midnight as 24_00 and keeps 00_30`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val eve = LocalDate.of(2026, 12, 31)
        val fakeNow = LocalDateTime.of(eve, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val start2330 = LocalDateTime.of(eve, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        val end2400 = start2330 + 30 * 60_000L
        val end0030 = start2330 + 60 * 60_000L
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-ny", "p1", eve.dayOfWeek.value, 23 * 60 + 30, 24 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start2330, end2400, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria")
            activity.clickByDescriptionContaining("Maria")
            activity.shows("Hoje, 31 de dez · 23:30 às 24:00")
            activity.doesNotShow("Hoje, 31 de dez · 23:30 às 00:00")
            assertTrue(
                "fim à meia-noite de 31/12/2026 não deve aparecer como 00:00; textos: ${activity.topWindowTexts()}",
                activity.topWindowTexts().none { "23:30 às 00:00" in it },
            )

            runBlocking {
                db.dao().updateAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start2330, end0030, "CONFIRMED"),
                )
            }
            val afterMidnight = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            afterMidnight.showsInDescription("Maria")
            afterMidnight.clickByDescriptionContaining("Maria")
            afterMidnight.shows("Hoje, 31 de dez · 23:30 às 00:30")
            afterMidnight.doesNotShow("Hoje, 31 de dez · 23:30 às 24:00")
            assertTrue(
                "fim em 00:30 do dia seguinte não deve aparecer como 24:00; textos: ${afterMidnight.topWindowTexts()}",
                afterMidnight.topWindowTexts().none { "24:00" in it },
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel preserves future block date across rotation when Rio Branco timezone loads after fallback`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 em Rio Branco (UTC-5), mas já 04/02 00:30 no fallback São Paulo (UTC-3).
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        val releaseRotatedSettings = CompletableDeferred<Unit>()
        var settingsCollectCount = 0
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Rio_Branco"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            }
            val flows = OperationalDataFlows(
                services = { db.dao().services() },
                professionals = { db.dao().professionals() },
                clients = { db.dao().clients() },
                appointments = { db.dao().appointments() },
                workingHours = { db.dao().workingHours() },
                timeBlocks = { db.dao().timeBlocks() },
                messagingBindings = { db.dao().messagingBindings() },
                settings = {
                    flow {
                        if (++settingsCollectCount >= 2) releaseRotatedSettings.await()
                        emitAll(db.dao().settings())
                    }
                },
                professionalServices = { db.dao().professionalServices() },
                conversations = { db.dao().humanConversationsFlow() },
            )

            val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)), flows)
            activity.shows("Rafael")
            activity.click("Rafael")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031")

            // Escolhe amanhã (04/02/2031) no fuso de Rio Branco.
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            val day4 = activity.awaitDatePickerDay(4, 2031)
            check(day4.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 4 recusou o toque" }
            settle()
            activity.click("Selecionar")
            activity.shows("Data: 04/02/2031")

            // Gira o aparelho: no primeiro quadro o fuso ainda não chegou (LocalStoreZoneLoaded == false, fallback São Paulo).
            val rotated = recreateActivity()
            settle()

            // Solta o fuso de Rio Branco após a rotação: a data futura 04/02/2031 não pode ser rebaixada para 03/02/2031.
            releaseRotatedSettings.complete(Unit)
            settle()
            rotated.shows("Data: 04/02/2031")
            rotated.doesNotShow("Data: 03/02/2031")
        } finally {
            releaseRotatedSettings.complete(Unit)
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel labels all-day block as Dia inteiro on midnight DST start in Asuncion and Havana`() {
        val asuncion = ZoneId.of("America/Asuncion")
        val asuncionDay = LocalDate.of(2026, 10, 4)
        val asuncionStart = asuncionDay.atStartOfDay(asuncion).toInstant().toEpochMilli()
        val asuncionEnd = asuncionDay.plusDays(1).atStartOfDay(asuncion).toInstant().toEpochMilli()
        val partialStart = LocalDateTime.of(asuncionDay, LocalTime.of(9, 0)).atZone(asuncion).toInstant().toEpochMilli()
        val partialEnd = LocalDateTime.of(asuncionDay, LocalTime.of(12, 0)).atZone(asuncion).toInstant().toEpochMilli()
        val havana = ZoneId.of("America/Havana")
        val havanaDay = LocalDate.of(2026, 3, 8)
        val havanaStart = havanaDay.atStartOfDay(havana).toInstant().toEpochMilli()
        val havanaEnd = havanaDay.plusDays(1).atStartOfDay(havana).toInstant().toEpochMilli()
        var fakeNow = LocalDateTime.of(asuncionDay, LocalTime.of(10, 0)).atZone(asuncion).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Asuncion"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveTimeBlock(TimeBlockEntity("b-asuncion-full", "p1", asuncionStart, asuncionEnd, "Folga — dia inteiro"))
                db.dao().saveTimeBlock(TimeBlockEntity("b-asuncion-part", "p1", partialStart, partialEnd, "Bloqueio manual"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Rafael")
            activity.click("Rafael")
            activity.click("Folgas e bloqueios")
            activity.shows("04/10/2026", "09:00 até 04/10/2026 12:00")
            awaitCondition("esperava 'Dia inteiro' no checkbox e no cartão do bloqueio de 04/10/2026 em Asuncion") {
                texts(activity).count { it == "Dia inteiro" } == 2
            }
            assertTrue(
                "bloqueio de dia inteiro em Asuncion não deve aparecer como intervalo até 05/10/2026; textos: ${texts(activity)}",
                texts(activity).none { "até 05/10/2026" in it },
            )

            // Também valida America/Havana em 08/03/2026 (spring-forward 00:00 -> 01:00 ativo em qualquer tzdata).
            runBlocking {
                db.dao().deleteTimeBlock("b-asuncion-full")
                db.dao().deleteTimeBlock("b-asuncion-part")
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Havana"))
                db.dao().saveTimeBlock(TimeBlockEntity("b-havana-full", "p1", havanaStart, havanaEnd, "Folga — dia inteiro"))
            }
            fakeNow = LocalDateTime.of(havanaDay, LocalTime.of(10, 0)).atZone(havana).toInstant().toEpochMilli()
            val havanaActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            havanaActivity.shows("Rafael")
            havanaActivity.click("Rafael")
            havanaActivity.click("Folgas e bloqueios")
            havanaActivity.shows("08/03/2026")
            awaitCondition("esperava 'Dia inteiro' no checkbox e no cartão do bloqueio DST de 08/03/2026 em Havana") {
                texts(havanaActivity).count { it == "Dia inteiro" } == 2
            }
            assertTrue(
                "bloqueio de dia inteiro no início do DST em Havana não deve aparecer como intervalo até 09/03/2026; textos: ${texts(havanaActivity)}",
                texts(havanaActivity).none { "até 09/03/2026" in it },
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
