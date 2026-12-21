package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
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
 * Testes de tela em Robolectric/Compose para os defeitos K1, K3, K4 e K5
 * em Clientes, Novo agendamento, Agenda e Remarcar.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ClientesAndBookingDefectsTest : ShellHarness() {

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

    private fun ShellTestActivity.findTextField(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = findTextField(label)
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        fun SemanticsNode.isMatch() = config.contains(SemanticsActions.OnClick) &&
            walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        // O botão mais interno: o campo de busca também é clicável e contém o ícone de limpar.
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.isMatch() && node.walk().none { it !== node && it.isMatch() }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.scrollHorizontallyUntilShown(label: String) {
        var tries = 0
        while (texts(this).none { it == label } && tries++ < 20) {
            val row = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: break
            row.config[SemanticsActions.ScrollBy].action!!.invoke(600f, 0f)
            settle()
        }
    }

    private fun ShellTestActivity.awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        fun find(): SemanticsNode? {
            val dialogRoot = roots(this).lastOrNull() ?: return null
            return dialogRoot.walk().firstOrNull { node ->
                if (!node.config.contains(SemanticsProperties.Selected)) return@firstOrNull false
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
        return found ?: error(
            "dia $dayOfMonth/$year não encontrado no DatePicker; nós selecionáveis: ${
                roots(this).lastOrNull()?.walk()?.filter { it.config.contains(SemanticsProperties.Selected) }?.map { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text } to
                        node.config.getOrNull(SemanticsProperties.ContentDescription)
                }?.toList()
            }",
        )
    }

    private fun ShellTestActivity.assertTopWindowClientOrder(expectedNames: List<String>) {
        shows(*expectedNames.toTypedArray())
        val topTexts = roots(this).last().walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        val visible = topTexts.filter { it in expectedNames }
        assertEquals("esperava clientes em ordem alfabética pt-BR", expectedNames, visible)
    }

    @Test
    fun `duplicate phone in ClientesScreen warns without saving and supports Usar esse cliente and Salvar mesmo assim`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "(34) 99123-4567"))
            db.dao().saveClient(ClientEntity("c2", "Carlos", "(34) 98888-0000"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Maria", "Carlos")

        // 1) Novo cliente com o mesmo telefone (+55) não salva de primeira e mostra o aviso
        activity.click("Novo cliente")
        activity.shows("Adicionar cliente")
        activity.setText("Nome", "João")
        activity.setText("Telefone", "+55 34 99123-4567")
        activity.click("Adicionar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().clients().first() }.size)

        // 2) "Usar esse cliente" fecha o formulário e volta à lista com Maria visível
        activity.click("Usar esse cliente")
        activity.doesNotShow(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
            "Adicionar cliente",
        )
        activity.shows("Maria", "(34) 99123-4567")
        assertEquals(2, runBlocking { db.dao().clients().first() }.size)
        activity.clickByContentDescription("Limpar busca")
        activity.shows("Carlos", "Maria")

        // 3) "Salvar mesmo assim" permite dividir telefone (ex.: pai e filho)
        activity.click("Novo cliente")
        activity.setText("Nome", "João Filho")
        activity.setText("Telefone", "+5534991234567")
        activity.click("Adicionar cliente")
        activity.shows("Já existe um cliente com esse telefone: Maria.", "Salvar mesmo assim")
        activity.click("Salvar mesmo assim")
        activity.shows("Cliente salvo.")
        val afterSave = awaitDb({ db.dao().clients().first() }, { it.size == 3 })
        assertTrue(afterSave.any { it.name == "João Filho" })

        // 4) Editar cliente trocando o telefone para um já existente também avisa sem salvar
        activity.click("Carlos")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Telefone", "34991234567")
        activity.click("Salvar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: João Filho.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals("(34) 98888-0000", runBlocking { db.dao().client("c2")?.phone })
        activity.click("Cancelar")
        activity.doesNotShow("Editar cliente")
    }

    @Test
    fun `duplicate phone in NovoAgendamentoScreen warns without saving and supports Usar esse cliente and Salvar mesmo assim`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "(34) 99123-4567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows("Cadastrar novo cliente")

        // 1) Telefone duplicado com +55 avisa sem criar novo cliente
        activity.click("Cadastrar novo cliente")
        activity.shows("Salvar cliente")
        activity.setText("Nome do cliente", "João")
        activity.setText("Telefone", "+55 34 99123-4567")
        activity.click("Salvar cliente")
        activity.shows(
            "Já existe um cliente com esse telefone: Maria.",
            "Usar esse cliente",
            "Salvar mesmo assim",
        )
        Thread.sleep(100)
        settle()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        // 2) "Usar esse cliente" seleciona a Maria existente sem gravar duplicata
        activity.click("Usar esse cliente")
        activity.doesNotShow("Já existe um cliente com esse telefone: Maria.", "Usar esse cliente")
        activity.shows("Maria", "Trocar")
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        // 3) "Salvar mesmo assim" grava o novo cliente e já o deixa selecionado
        activity.click("Trocar")
        activity.shows("Cadastrar novo cliente")
        activity.click("Cadastrar novo cliente")
        activity.setText("Nome do cliente", "João Filho")
        activity.setText("Telefone", "5534991234567")
        activity.click("Salvar cliente")
        activity.shows("Já existe um cliente com esse telefone: Maria.", "Salvar mesmo assim")
        activity.click("Salvar mesmo assim")
        activity.shows("Cliente salvo.", "João Filho", "Trocar")
        val clients = awaitDb({ db.dao().clients().first() }, { it.size == 2 })
        assertTrue(clients.any { it.name == "João Filho" })
    }

    @Test
    fun `rescheduling appointment with pending reminder notifies that the reminder was cancelled`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start17 = LocalDateTime.of(day, LocalTime.of(17, 0)).atZone(zone).toInstant().toEpochMilli()
        val start16 = LocalDateTime.of(day, LocalTime.of(16, 0)).atZone(zone).toInstant().toEpochMilli()
        val expected15 = LocalDateTime.of(day, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveClient(ClientEntity("c2", "Carlos", "34998887777"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start17, start17 + 1_800_000L, "CONFIRMED"))
                db.dao().insertReminder(ReminderEntity("r1", "a1", start17 - 1_800_000L, "PENDING", "req-remarcar-pending"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c2", "p1", "s1", start16, start16 + 1_800_000L, "CONFIRMED"))
                db.dao().insertReminder(ReminderEntity("r2", "a2", start16 - 1_800_000L, "DONE", "req-remarcar-done"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Maria", "Carlos")

            // 1) Com lembrete PENDING: avisa que o lembrete marcado foi cancelado
            val expectedWarning =
                "Agendamento atualizado. O lembrete que estava marcado foi cancelado; crie outro se quiser."
            activity.click("Maria")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "14:00")
            activity.click("14:00")
            activity.click("Confirmar novo horário")
            activity.shows(expectedWarning)
            val cancelledReminder = awaitDb({ db.dao().reminder("r1") }, { it?.status == "CANCELLED" })
            assertEquals("CANCELLED", cancelledReminder?.status)
            activity.click(expectedWarning)
            activity.doesNotShow(expectedWarning)

            // 2) Apenas com lembrete DONE (sem PENDING): mantém a mensagem padrão
            activity.click("Carlos")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "15:00")
            activity.click("15:00")
            activity.click("Confirmar novo horário")
            activity.shows("Agendamento atualizado.")
            activity.doesNotShow(expectedWarning)
            assertTrue(
                "esperava exatamente 'Agendamento atualizado.' sem aviso de lembrete; textos: ${texts(activity)}",
                texts(activity).any { it == "Agendamento atualizado." },
            )
            awaitDb({ db.dao().appointment("a2") }, { it?.startsAtEpochMs == expected15 })
            assertEquals("DONE", runBlocking { db.dao().reminder("r2")?.status })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `NovoAgendamento opens on today instead of past date and DatePicker blocks past days only in NovoAgendamento and Remarcar`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2031, 2, 12) // quarta-feira; ontem = terça 11, amanhã = quinta 13
        var fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val appointmentStart = LocalDateTime.of(today, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-tue", "p1", today.minusDays(1).dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", today.dayOfWeek.value, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", appointmentStart, appointmentStart + 1_800_000L, "CONFIRMED"),
                )
            }

            // 1) Agenda num dia passado -> Novo agendamento abre em Hoje (com horários livres)
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Maria")
            activity.clickByContentDescription("Ter, dia 11")
            activity.shows("Ir para hoje", "Nenhum agendamento neste dia.")
            activity.click("Novo agendamento")
            activity.shows("Confirmar agendamento", "Horários livres de Rafael", "09:30")
            activity.doesNotShow("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            assertTrue("chip Hoje deve iniciar selecionado", activity.isSelected("Hoje"))

            // 2) Seletor de data em Novo agendamento bloqueia ontem (11) e libera amanhã (13)
            activity.scrollHorizontallyUntilShown("Outra data")
            activity.click("Outra data")
            activity.shows("Selecione a data", "12/02/2031")
            val novoDay11 = activity.awaitDatePickerDay(11, 2031)
            val novoDay13 = activity.awaitDatePickerDay(13, 2031)
            assertTrue("dia passado (11) precisa ficar desabilitado em Novo agendamento", novoDay11.config.contains(SemanticsProperties.Disabled))
            assertFalse("dia futuro (13) precisa ficar habilitado em Novo agendamento", novoDay13.config.contains(SemanticsProperties.Disabled))
            activity.click("Cancelar")

            // 3) Mesmo abrindo NovoAgendamento direto com data passada e fuso salvo diferente de Brasília perto da meia-noite, abre no "hoje" salvo
            // 2031-02-12T02:30:00Z = quarta 12/02 00:30 em America/Noronha, ainda terça 11/02 23:30 em Brasília
            fakeNow = Instant.parse("2031-02-12T02:30:00Z").toEpochMilli()
            runBlocking { db.dao().saveSettings(BotSettingsEntity(timezone = "America/Noronha")) }
            val directPast = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-11")))
            directPast.shows("Horários livres de Rafael", "09:00")
            directPast.doesNotShow("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
            assertTrue("chip Hoje (12/02 em Noronha) deve estar selecionado", directPast.isSelected("Hoje"))

            // 4) Volta para Brasília: aba Agenda mantém dia passado habilitado no DatePicker, enquanto Remarcar bloqueia
            fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
            runBlocking { db.dao().saveSettings(BotSettingsEntity(timezone = "America/Sao_Paulo")) }
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.shows("Maria")
            agenda.clickByContentDescription("Escolher outra data")
            agenda.shows("Selecione a data", "12/02/2031")
            val agendaDay11 = agenda.awaitDatePickerDay(11, 2031)
            assertFalse("na aba Agenda o dia passado (11) deve continuar habilitado", agendaDay11.config.contains(SemanticsProperties.Disabled))
            agenda.click("Cancelar")

            agenda.click("Maria")
            agenda.click("Remarcar horário")
            agenda.shows("Confirmar novo horário")
            agenda.scrollHorizontallyUntilShown("Outra data")
            agenda.click("Outra data")
            agenda.shows("Selecione a data", "12/02/2031")
            val remarcarDay11 = agenda.awaitDatePickerDay(11, 2031)
            val remarcarDay13 = agenda.awaitDatePickerDay(13, 2031)
            assertTrue("dia passado (11) precisa ficar desabilitado em Remarcar", remarcarDay11.config.contains(SemanticsProperties.Disabled))
            assertFalse("dia futuro (13) precisa ficar habilitado em Remarcar", remarcarDay13.config.contains(SemanticsProperties.Disabled))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `Clientes, NovoAgendamento and TrocarCliente display clients in pt-BR alphabetical order`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start = LocalDateTime.of(today, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedOrder = listOf("ana", "Átila", "Carlos", "Érico", "Zélia")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Carlos", ""))
                db.dao().saveClient(ClientEntity("c2", "Zélia", ""))
                db.dao().saveClient(ClientEntity("c3", "ana", ""))
                db.dao().saveClient(ClientEntity("c4", "Átila", ""))
                db.dao().saveClient(ClientEntity("c5", "Érico", ""))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
            }

            // 1) Aba Clientes
            val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.assertTopWindowClientOrder(expectedOrder)

            // 2) Novo agendamento
            val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = today.toString())))
            novo.assertTopWindowClientOrder(expectedOrder)

            // 3) Trocar cliente (dentro do RemarcarSheet)
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.shows("Carlos")
            agenda.click("Carlos")
            agenda.click("Trocar cliente")
            agenda.shows("ESCOLHA O CLIENTE")
            agenda.assertTopWindowClientOrder(expectedOrder)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `editing only phone of provisional WhatsApp client keeps nameConfirmed false and renaming confirms it`() {
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = false))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveClient(
                ClientEntity(
                    id = "wa-provisional",
                    name = "Caloteiro",
                    phone = "",
                    source = "whatsapp",
                    nameConfirmed = false,
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Caloteiro", "Cadastrado pelo robô")

        // 1) Editar somente o telefone preserva source="whatsapp" e nameConfirmed=false.
        activity.click("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Telefone", "(34) 99123-4567")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.", "(34) 99123-4567")
        activity.doesNotShow("Editar cliente")
        val afterPhoneEdit = awaitDb({ db.dao().client("wa-provisional") }, { it?.phone == "(34) 99123-4567" })
        assertEquals("Caloteiro", afterPhoneEdit?.name)
        assertEquals("whatsapp", afterPhoneEdit?.source)
        assertFalse("editar só o telefone não pode marcar nameConfirmed=true", afterPhoneEdit?.nameConfirmed == true)

        // O robô continua perguntando o nome e não vaza o apelido interno na saudação.
        val botBeforeRename = runBlocking {
            PersistentConversationCoordinator(db).process("evt-k1-1", "chat-k1-1", "wa-provisional", "oi", now)
        }
        assertEquals(Step.ASK_NAME, botBeforeRename.session.step)
        assertTrue(
            "robô deve perguntar o nome do cliente provisório; veio: ${botBeforeRename.reply}",
            botBeforeRename.reply?.contains("qual é o seu *nome*?") == true,
        )
        assertFalse(
            "apelido interno não pode vazar na resposta do robô; veio: ${botBeforeRename.reply}",
            botBeforeRename.reply?.contains("Caloteiro") == true,
        )

        // 2) Salvar com espaços extras em volta do mesmo nome (trim igual) também preserva nameConfirmed=false.
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.click("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Nome", "  Caloteiro  ")
        activity.setText("Telefone", "(34) 99888-7777")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.", "(34) 99888-7777")
        activity.doesNotShow("Editar cliente")
        val afterTrimSameName = awaitDb({ db.dao().client("wa-provisional") }, { it?.phone == "(34) 99888-7777" })
        assertEquals("Caloteiro", afterTrimSameName?.name)
        assertEquals("whatsapp", afterTrimSameName?.source)
        assertFalse("trim igual ao nome salvo não pode marcar nameConfirmed=true", afterTrimSameName?.nameConfirmed == true)

        // 3) Alterar o nome de fato confirma nameConfirmed=true mantendo source="whatsapp".
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.click("Caloteiro")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.setText("Nome", "Carlos Silva")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.", "Carlos Silva")
        activity.doesNotShow("Editar cliente")
        val afterRename = awaitDb({ db.dao().client("wa-provisional") }, { it?.name == "Carlos Silva" })
        assertEquals("whatsapp", afterRename?.source)
        assertTrue("alterar o nome deve marcar nameConfirmed=true", afterRename?.nameConfirmed == true)

        val botAfterRename = runBlocking {
            PersistentConversationCoordinator(db).process("evt-k1-2", "chat-k1-2", "wa-provisional", "oi", now)
        }
        assertEquals(Step.SERVICE, botAfterRename.session.step)
        assertFalse(
            "após nome confirmado o robô não deve perguntar o nome; veio: ${botAfterRename.reply}",
            botAfterRename.reply?.contains("qual é o seu *nome*?") == true,
        )
        assertTrue(
            "após nome confirmado o robô deve cumprimentar pelo novo nome; veio: ${botAfterRename.reply}",
            botAfterRename.reply?.contains("Olá, Carlos!") == true,
        )

        // 4) Novo cliente manual nasce com nameConfirmed=true e source=null.
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
        activity.click("Novo cliente")
        activity.shows("Adicionar cliente")
        activity.setText("Nome", "Maria")
        activity.click("Adicionar cliente")
        activity.shows("Cliente salvo.", "Maria")
        val created = awaitDb({ db.dao().clients().first() }, { list -> list.any { it.name == "Maria" } })
            .single { it.name == "Maria" }
        assertEquals(null, created.source)
        assertTrue("cliente novo manual deve nascer com nameConfirmed=true", created.nameConfirmed)
    }

    @Test
    fun `robot renaming client while ClientesScreen edit sheet is open survives when barber saves only phone`() {
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = false))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveClient(
                ClientEntity(
                    id = "wa-race",
                    name = "Contato Zap",
                    phone = "",
                    source = "whatsapp",
                    nameConfirmed = false,
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Contato Zap", "Cadastrado pelo robô")

        // Barbeiro abre a folha para preencher o telefone enquanto o cliente ainda tem nome provisório.
        activity.click("Contato Zap")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")

        // Enquanto a folha está aberta, o cliente informa o nome ao robô no WhatsApp.
        val coordinator = PersistentConversationCoordinator(db)
        val ask = runBlocking { coordinator.process("evt-race-1", "chat-race", "wa-race", "oi", now) }
        assertEquals(Step.ASK_NAME, ask.session.step)
        val named = runBlocking { coordinator.process("evt-race-2", "chat-race", "wa-race", "Carlos Silva", now + 1_000L) }
        assertEquals(Step.SERVICE, named.session.step)
        assertEquals("Carlos Silva", runBlocking { db.dao().client("wa-race")?.name })
        assertTrue(runBlocking { db.dao().client("wa-race")?.nameConfirmed == true })
        settle()

        // Barbeiro altera somente o telefone e salva sem tocar no campo de nome.
        activity.setText("Telefone", "(34) 99123-4567")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.", "Carlos Silva", "(34) 99123-4567")
        activity.doesNotShow("Editar cliente", "Contato Zap")

        val saved = awaitDb({ db.dao().client("wa-race") }, { it?.phone == "(34) 99123-4567" })
        assertEquals("Carlos Silva", saved?.name)
        assertEquals("(34) 99123-4567", saved?.phone)
        assertEquals("whatsapp", saved?.source)
        assertTrue("nameConfirmed salvo pelo robô precisa sobreviver", saved?.nameConfirmed == true)
    }
}
