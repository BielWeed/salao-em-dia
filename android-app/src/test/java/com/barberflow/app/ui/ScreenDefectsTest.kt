package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Testes de regressão em Robolectric/Compose para rotação, validação de telefone e acessibilidade.
 * Cada método usa [FreshSandboxRunner] porque lê dados do Room e realiza `recreate()`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ScreenDefectsTest : ShellHarness() {

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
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

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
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

    private fun ShellTestActivity.editableText(label: String): String =
        findTextField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.assertLabeledSwitch(expectedLabel: String) {
        val switches = roots(this).flatMap { it.walk().toList() }
            .filter { it.config.contains(SemanticsProperties.ToggleableState) }
        assertTrue("esperava ao menos um Switch na tela; textos: ${texts(this)}", switches.isNotEmpty())
        val matching = switches.firstOrNull { node ->
            val role = node.config.getOrNull(SemanticsProperties.Role)
            val nodeTexts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            role == Role.Switch && (
                nodeTexts.any { it.contains(expectedLabel) } ||
                    descriptions.any { it.contains(expectedLabel) }
                )
        }
        assertNotNull(
            "esperava Switch com Role.Switch e rótulo '$expectedLabel'; encontrados: ${
                switches.map {
                    Triple(
                        it.config.getOrNull(SemanticsProperties.Role),
                        it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text },
                        it.config.getOrNull(SemanticsProperties.ContentDescription),
                    )
                }
            }",
            matching,
        )
    }

    @Test
    fun `rotation keeps client edit, service edit, professional detail, conversation menu and time picker open`() {
        val chatId = "wa:" + "8".repeat(56) + "12345678"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatId, "Lucas Zap", "c1", paused = true, lastSeenAt = 500))
        }

        // 1) ClientesScreen: edição de cliente sobrevive à rotação
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.shows("Maria")
        clientes.click("Maria")
        clientes.shows("Editar cliente", "Salvar cliente")
        val clientesRotated = recreateActivity()
        clientesRotated.shows("Editar cliente", "Salvar cliente")

        // 2) BarbeariaScreen: edição de serviço e detalhe do profissional sobrevivem à rotação
        val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barbearia.shows("Corte", "Rafael")
        barbearia.click("Corte")
        barbearia.shows("Editar serviço", "Salvar serviço")
        val serviceRotated = recreateActivity()
        serviceRotated.shows("Editar serviço", "Salvar serviço")
        serviceRotated.click("Cancelar")
        serviceRotated.doesNotShow("Editar serviço")

        serviceRotated.click("Rafael")
        serviceRotated.shows("Salvar nome", "Aceita novas reservas")
        val proRotated = recreateActivity()
        proRotated.shows("Salvar nome", "Aceita novas reservas")

        // 3) OperationalConversationsPanel: menu ⋮ aberto sobrevive à rotação
        val conversas = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        conversas.shows("Maria")
        conversas.clickByContentDescription("Mais opções de Maria")
        conversas.shows("Trocar cliente", "Separar do cliente")
        val conversasRotated = recreateActivity()
        conversasRotated.shows("Trocar cliente", "Separar do cliente")

        // 4) NovoAgendamentoScreen: seletor de horário (encaixe) sobrevive à rotação
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Horários livres de Rafael", "Outro horário")
        novo.click("Outro horário")
        novo.shows("Selecionar", "Cancelar")
        val novoRotated = recreateActivity()
        novoRotated.shows("Selecionar", "Cancelar")
    }

    @Test
    fun `rotation preserves activation code, tone, timeout minutes, example dialog choice and open dialogs`() {
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val chatId = "wa:" + "9".repeat(56) + "87654321"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", futureStart, futureStart + 1_800_000L, "CONFIRMED"),
            )
            db.dao().insertReminder(
                ReminderEntity("r1", "a1", futureStart - 1_800_000L, "PENDING", "req-rotation-1"),
            )
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatId, "Maria Zap", "c1", paused = true, lastSeenAt = 500))
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    timeoutMinutes = 30,
                    metricsConsent = true,
                    stylePresetId = ConversationStyles.PADRAO,
                ),
            )
        }

        // 1) ActivationPanel: código colado sobrevive à rotação
        val ativacao = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)))
        ativacao.shows("Código de ativação")
        ativacao.setText("Código de ativação", "BF1-TESTE-ROTACAO")
        val ativacaoRotated = recreateActivity()
        ativacaoRotated.shows("Código de ativação")
        assertEquals("BF1-TESTE-ROTACAO", ativacaoRotated.editableText("Código de ativação"))

        // 2) SettingsPanel: tom escolhido, Minutos sem resposta e diálogo confirmRevoke sobrevivem à rotação
        val mensagens = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        mensagens.shows("Jeito de falar", "Formal", "Mais opções")
        mensagens.click("Formal")
        mensagens.click("Mais opções")
        mensagens.shows("Minutos sem resposta")
        mensagens.setText("Minutos sem resposta", "45")
        val mensagensRotated = recreateActivity()
        mensagensRotated.shows("Jeito de falar", "Minutos sem resposta")
        assertTrue("o tom Formal escolhido precisa sobreviver à rotação", mensagensRotated.isSelected("Formal"))
        assertEquals("45", mensagensRotated.editableText("Minutos sem resposta"))

        val consentCheckbox = roots(mensagensRotated).flatMap { it.walk().toList() }
            .first { it.config.contains(SemanticsProperties.ToggleableState) }
        consentCheckbox.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        mensagensRotated.shows("Desativar e apagar contagens?")
        val revokeRotated = recreateActivity()
        revokeRotated.shows("Desativar e apagar contagens?")
        revokeRotated.click("Manter contagens")
        revokeRotated.doesNotShow("Desativar e apagar contagens?")

        // 3) ExemploConversaDialog: escolha de estilo dentro do diálogo sobrevive à rotação
        revokeRotated.click("Ver exemplo")
        revokeRotated.shows("Exemplo de conversa", "Descontraído")
        if (texts(revokeRotated).any { it == "Mostrar tudo" }) {
            revokeRotated.click("Mostrar tudo")
        }
        revokeRotated.click("Descontraído")
        revokeRotated.shows("Fechou, Carlos! Horário reservado, te esperamos!")
        val exampleRotated = recreateActivity()
        exampleRotated.shows("Exemplo de conversa", "Fechou, Carlos! Horário reservado, te esperamos!")

        // 4) OperationalConversationsPanel: diálogo "Trocar cliente" sobrevive à rotação
        val conversas = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        conversas.shows("Maria")
        conversas.clickByContentDescription("Mais opções de Maria")
        conversas.click("Trocar cliente")
        conversas.shows("Escolha qual cliente cadastrado corresponde a esta conversa.", "Confirmar")
        val dialogRotated = recreateActivity()
        dialogRotated.shows("Escolha qual cliente cadastrado corresponde a esta conversa.", "Confirmar")

        // 5) OperationsHistoryPanel: diálogos de escolher horário e cancelar lembrete sobrevivem à rotação
        val historico = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        historico.shows("Escolher horário", "Cancelar")
        historico.click("Escolher horário")
        historico.shows("Fechar")
        val pickerRotated = recreateActivity()
        pickerRotated.shows("Fechar")
        pickerRotated.click("Fechar")
        pickerRotated.doesNotShow("Fechar")

        pickerRotated.click("Cancelar")
        pickerRotated.shows("Cancelar este lembrete?", "Cancelar lembrete")
        val cancelRotated = recreateActivity()
        cancelRotated.shows("Cancelar este lembrete?", "Cancelar lembrete")
    }

    @Test
    fun `client phone validation rejects invalid phones and accepts empty or valid ones in Clientes and NovoAgendamento`() {
        val phoneErrorText = "Informe de 8 a 15 dígitos, sem letras, ou deixe em branco."

        // 1) ClientesScreen
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.click("Novo cliente")
        clientes.shows("Adicionar cliente")
        clientes.setText("Nome do cliente", "João")

        for (invalid in listOf("abc", "1", "---")) {
            clientes.setText("Telefone", invalid)
            clientes.click("Adicionar cliente")
            clientes.shows(phoneErrorText)
            Thread.sleep(100)
            settle()
            assertTrue("telefone inválido '$invalid' não pode salvar cliente", runBlocking { db.dao().clients().first() }.isEmpty())
        }

        // Vazio continua permitido
        clientes.setText("Telefone", "")
        clientes.click("Adicionar cliente")
        clientes.shows("Cliente salvo.")
        val savedEmpty = awaitDb({ db.dao().clients().first() }, { it.size == 1 })
        assertEquals("João", savedEmpty.single().name)
        assertEquals("", savedEmpty.single().phone)

        // 2) Cadastro rápido em NovoAgendamentoScreen
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Cadastrar novo cliente")
        novo.click("Cadastrar novo cliente")
        novo.shows("Salvar cliente")
        novo.setText("Nome do cliente", "Pedro")
        novo.setText("Telefone", "123a")
        novo.click("Salvar cliente")
        novo.shows(phoneErrorText)
        Thread.sleep(100)
        settle()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        novo.setText("Telefone", "(34) 99123-4567")
        novo.click("Salvar cliente")
        novo.shows("Cliente salvo.")
        val allClients = awaitDb({ db.dao().clients().first() }, { it.size == 2 })
        val pedro = allClients.first { it.name == "Pedro" }
        assertEquals("(34) 99123-4567", pedro.phone)
    }

    @Test
    fun `accessibility enforces 48dp touch height on Dia Semana selector and TalkBack labels on all four switches`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        }

        // 1) Agenda: seletor Dia/Semana >= 48 dp de área tocável
        val agenda = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        agenda.shows("Dia", "Semana")
        val density = agenda.resources.displayMetrics.density
        for (label in listOf("Dia", "Semana")) {
            val tabNode = roots(agenda).flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            } ?: error("aba '$label' não encontrada na Agenda")
            val heightDp = tabNode.boundsInRoot.height / density
            assertTrue("seletor '$label' precisa de pelo menos 48 dp de altura; veio ${heightDp}dp", heightDp >= 48f)
        }

        // 2) Conversas: Switch "Robô respondendo" com rótulo TalkBack e Role.Switch
        val conversas = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        conversas.shows("Robô respondendo")
        conversas.assertLabeledSwitch("Robô respondendo")

        // 3) Instalação: Switch "Robô ligado" com rótulo TalkBack e Role.Switch
        val instalacao = relaunch(AppNavigationState().navigate(Destination.Instalacao))
        instalacao.shows("Robô ligado")
        instalacao.assertLabeledSwitch("Robô ligado")

        // 4) Barbearia: Switch "Serviço ativo" (edição de serviço) e "Aceita novas reservas" (detalhe do profissional)
        val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barbearia.shows("Corte", "Rafael")
        barbearia.click("Corte")
        barbearia.shows("Serviço ativo")
        barbearia.assertLabeledSwitch("Serviço ativo")
        barbearia.click("Cancelar")
        barbearia.doesNotShow("Editar serviço")

        barbearia.click("Rafael")
        barbearia.shows("Aceita novas reservas")
        barbearia.assertLabeledSwitch("Aceita novas reservas")
    }
}
