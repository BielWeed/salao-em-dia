package com.barberflow.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.agenda.PAST_SLOT_ERROR_MESSAGE
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.update.UPDATE_NETWORK_ERROR_MESSAGE
import com.barberflow.app.update.UPDATE_UP_TO_DATE_MESSAGE
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Base64

/**
 * Testes de regressão em Robolectric/Compose para os achados de acessibilidade (TalkBack)
 * e o "Voltar" da barra superior de Instalação (caça 22: A8, A1, A2, A3, A4, A5, A6, A7).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class AccessibilityDefectsTest : ShellHarness() {

    private val searchContentDescription = "Buscar cliente por nome ou telefone"

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description)
                }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$label' recusou o toque" }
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
        check(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "o campo '$label' recusou o texto '$value'"
        }
        settle()
    }

    private fun ShellTestActivity.findClickableHeader(title: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == title }
        } ?: error("nenhum cabeçalho clicável '$title' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.assertNoArrowContentDescriptions(vararg forbidden: String) {
        val allDescriptions = (roots(this) + unmergedRoots(this))
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        for (text in forbidden) {
            assertFalse(
                "ícone de seta não deve expor contentDescription '$text'; descrições: $allDescriptions",
                text in allDescriptions,
            )
        }
    }

    private fun ShellTestActivity.findLabeledCheckbox(expectedLabel: String): SemanticsNode {
        val checkboxes = roots(this).asReversed().flatMap { it.walk().toList() }
            .filter { it.config.contains(SemanticsProperties.ToggleableState) }
        return checkboxes.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(expectedLabel) }
        } ?: error(
            "esperava Checkbox com Role.Checkbox e rótulo '$expectedLabel'; encontrados: ${
                checkboxes.map {
                    Triple(
                        it.config.getOrNull(SemanticsProperties.Role),
                        it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text },
                        it.config.getOrNull(SemanticsProperties.ToggleableState),
                    )
                }
            }",
        )
    }

    private fun ShellTestActivity.assertLiveRegion(expectedSubstring: String, expectedMode: LiveRegionMode) {
        shows(expectedSubstring)
        val matching = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == expectedMode &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(expectedSubstring) }
                }
        }
        assertNotNull(
            "esperava '$expectedSubstring' com liveRegion=$expectedMode",
            matching,
        )
    }

    private fun ShellTestActivity.findEditableByContentDescription(expectedDescription: String): SemanticsNode? =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(expectedDescription)
        }

    @Test
    fun `A8 top back arrow in Mensagens triggers unsaved changes dialog when Pix is edited and navigates back when clean`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Mensagens do robô", "Jeito de falar", "Pagamento")
        activity.doesNotShow("Alteração não salva", "Sair sem salvar?")

        // Sem alteração: seta do topo volta direto para Instalação sem abrir diálogo.
        activity.clickByContentDescription("Voltar")
        activity.shows("Para o robô funcionar", "Mensagens do robô")
        activity.doesNotShow("Sair sem salvar?")
        assertFalse(activity.isFinishing)

        // Reabre Mensagens do robô e altera Pix sem salvar.
        activity.click("Mensagens do robô")
        activity.shows("Pagamento", "Pix")
        activity.click("Pix")
        activity.shows("Sua chave Pix")
        activity.setText("Sua chave Pix", "barbearia@exemplo.com")
        activity.shows("Alteração não salva")

        // Tocar a seta do topo dispara o mesmo portão "Sair sem salvar?".
        activity.clickByContentDescription("Voltar")
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")

        // "Continuar editando" mantém a tela e as alterações.
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")
        activity.shows("Sua chave Pix", "Alteração não salva")

        // Tocar novamente a seta do topo e confirmar "Sair sem salvar" volta para Instalação.
        activity.clickByContentDescription("Voltar")
        activity.shows("Sair sem salvar?", "Sair sem salvar")
        activity.click("Sair sem salvar")
        activity.shows("Para o robô funcionar", "Mensagens do robô")
        activity.doesNotShow("Sair sem salvar?")
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `A1 expandable section headers expose stateDescription Expandido and Recolhido without arrow contentDescription`() {
        val blockedChatId = "wa:" + "1".repeat(56) + "feedface"
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(blockedChatId, "Spam Comercial", null, paused = true, lastSeenAt = 100, blocked = true),
            )
        }

        // 1) FuncionamentoScreen: "Ferramentas de suporte"
        val func = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        func.shows("Ferramentas de suporte")
        assertEquals("Recolhido", func.findClickableHeader("Ferramentas de suporte").config.getOrNull(SemanticsProperties.StateDescription))
        func.assertNoArrowContentDescriptions("Expandir", "Recolher")
        func.click("Ferramentas de suporte")
        func.shows("Saúde do sistema")
        val healthHeading = roots(func).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Saúde do sistema" }
        }
        assertNotNull("esperava o nó 'Saúde do sistema'", healthHeading)
        assertTrue(
            "'Saúde do sistema' precisa ter semântica heading()",
            healthHeading!!.config.contains(SemanticsProperties.Heading),
        )
        assertEquals("Expandido", func.findClickableHeader("Ferramentas de suporte").config.getOrNull(SemanticsProperties.StateDescription))
        func.assertNoArrowContentDescriptions("Expandir", "Recolher")

        // 2) MensagensComponents: "Mais opções"
        val msgs = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        msgs.shows("Mais opções")
        assertEquals("Recolhido", msgs.findClickableHeader("Mais opções").config.getOrNull(SemanticsProperties.StateDescription))
        msgs.assertNoArrowContentDescriptions("Expandir", "Recolher")
        msgs.click("Mais opções")
        msgs.shows("Tempo de espera da conversa")
        assertEquals("Expandido", msgs.findClickableHeader("Mais opções").config.getOrNull(SemanticsProperties.StateDescription))
        msgs.assertNoArrowContentDescriptions("Expandir", "Recolher")

        // 3) OperationsHistoryPanel: "Histórico"
        val hist = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        hist.shows("Histórico")
        assertEquals("Recolhido", hist.findClickableHeader("Histórico").config.getOrNull(SemanticsProperties.StateDescription))
        hist.assertNoArrowContentDescriptions("Abrir histórico", "Recolher histórico")
        hist.click("Histórico")
        assertEquals("Expandido", hist.findClickableHeader("Histórico").config.getOrNull(SemanticsProperties.StateDescription))
        hist.assertNoArrowContentDescriptions("Abrir histórico", "Recolher histórico")

        // 4) Filtros de Clientes: o chip escolhido expõe `selected` (o cabeçalho recolhível "Bloqueados" da Conversas saiu com o painel)
        val conv = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        fun filtroNode(nome: String): SemanticsNode? = roots(conv).asReversed().flatMap { it.walk().toList() }
            .firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it == nome || it.startsWith("$nome, ") }
            }
        var tentativasFiltro = 0
        while (filtroNode("Bloqueados") == null && tentativasFiltro++ < 200) {
            Thread.sleep(25)
            settle()
        }
        val bloqueadosNode = filtroNode("Bloqueados")
            ?: error("nenhum filtro 'Bloqueados' na tela; textos: ${texts(conv)}")
        fun chipEscolhido(nome: String): Boolean? = roots(conv).flatMap { it.walk().toList() }
            .filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(nome) } }
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }
        assertEquals(true, chipEscolhido("Todos"))
        assertEquals(false, chipEscolhido("Bloqueados"))
        check(bloqueadosNode.config[SemanticsActions.OnClick].action!!.invoke()) { "o filtro 'Bloqueados' recusou o toque" }
        settle()
        conv.showsUnmerged("Spam Comercial")
        assertEquals(true, chipEscolhido("Bloqueados"))
        assertEquals(false, chipEscolhido("Todos"))
        conv.assertNoArrowContentDescriptions("Expandir bloqueados", "Recolher bloqueados")

        // 5) TeamSchedulePanel: "Jornada semanal" e "Folgas e bloqueios"
        val barb = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barb.shows("Rafael")
        barb.click("Rafael")
        barb.shows("Jornada semanal", "Folgas e bloqueios")
        assertEquals("Expandido", barb.findClickableHeader("Jornada semanal").config.getOrNull(SemanticsProperties.StateDescription))
        assertEquals("Recolhido", barb.findClickableHeader("Folgas e bloqueios").config.getOrNull(SemanticsProperties.StateDescription))
        barb.assertNoArrowContentDescriptions("Expandir seção", "Recolher seção")
        barb.click("Folgas e bloqueios")
        assertEquals("Expandido", barb.findClickableHeader("Folgas e bloqueios").config.getOrNull(SemanticsProperties.StateDescription))
        barb.assertNoArrowContentDescriptions("Expandir seção", "Recolher seção")
    }

    @Test
    fun `A2 checkboxes in TeamSchedulePanel and SettingsPanel expose Role Checkbox, label and 48dp minimum height`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        }

        // 1) TeamSchedulePanel: "Tem intervalo?" e "Dia inteiro"
        val barb = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        val density = barb.resources.displayMetrics.density
        barb.shows("Rafael")
        barb.click("Rafael")
        barb.shows("Tem intervalo?", "Folgas e bloqueios")

        val lunchNode = barb.findLabeledCheckbox("Tem intervalo?")
        assertEquals(ToggleableState.Off, lunchNode.config[SemanticsProperties.ToggleableState])
        assertTrue(
            "checkbox 'Tem intervalo?' precisa ter altura >= 48dp; veio ${lunchNode.size.height / density}dp",
            lunchNode.size.height / density >= 48f,
        )
        check(lunchNode.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals(ToggleableState.On, barb.findLabeledCheckbox("Tem intervalo?").config[SemanticsProperties.ToggleableState])

        barb.click("Folgas e bloqueios")
        barb.shows("Dia inteiro")
        val allDayNode = barb.findLabeledCheckbox("Dia inteiro")
        assertEquals(ToggleableState.On, allDayNode.config[SemanticsProperties.ToggleableState])
        assertTrue(
            "checkbox 'Dia inteiro' precisa ter altura >= 48dp; veio ${allDayNode.size.height / density}dp",
            allDayNode.size.height / density >= 48f,
        )
        check(allDayNode.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals(ToggleableState.Off, barb.findLabeledCheckbox("Dia inteiro").config[SemanticsProperties.ToggleableState])

        // 2) SettingsPanel: autorização de contagens
        val msgs = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        val msgsDensity = msgs.resources.displayMetrics.density
        msgs.shows("Mais opções")
        msgs.click("Mais opções")
        msgs.shows("Autorizo guardar estas contagens neste aparelho.")
        val consentNode = msgs.findLabeledCheckbox("Autorizo guardar estas contagens neste aparelho.")
        assertEquals(ToggleableState.Off, consentNode.config[SemanticsProperties.ToggleableState])
        assertTrue(
            "checkbox de contagens precisa ter altura >= 48dp; veio ${consentNode.size.height / msgsDensity}dp",
            consentNode.size.height / msgsDensity >= 48f,
        )
    }

    @Test
    fun `A4 validation errors and panel feedback expose liveRegion Assertive for errors and Polite for success`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        try {
            // 1) ClientesScreen: supportingText de nome e telefone inválidos
            val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.click("Cadastrar à mão")
            clientes.shows("Adicionar cliente")
            clientes.click("Adicionar cliente")
            clientes.assertLiveRegion("Informe o nome do cliente.", LiveRegionMode.Assertive)

            clientes.setText("Nome", "João")
            clientes.setText("Telefone", "abc")
            clientes.click("Adicionar cliente")
            clientes.assertLiveRegion("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", LiveRegionMode.Assertive)

            // 2) BarbeariaScreen: supportingText de nome, duração e preço
            val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Serviços")
            barbearia.clickByContentDescription("Adicionar serviço")
            barbearia.shows("Novo serviço", "Adicionar serviço")
            barbearia.setText("Duração em minutos", "0")
            barbearia.setText("Preço em reais", "100000,00")
            barbearia.click("Adicionar serviço")
            barbearia.assertLiveRegion("Informe o nome do serviço.", LiveRegionMode.Assertive)
            barbearia.assertLiveRegion("Informe um valor entre 1 e 1440 minutos.", LiveRegionMode.Assertive)
            barbearia.assertLiveRegion("O preço máximo é R$ 99.999,99.", LiveRegionMode.Assertive)

            // 2b) NovoAgendamentoScreen: supportingText de telefone no cadastro rápido
            val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
            novo.shows("Cadastrar novo cliente")
            novo.click("Cadastrar novo cliente")
            novo.shows("Salvar cliente")
            novo.setText("Nome do cliente", "Pedro")
            novo.setText("Telefone", "abc")
            novo.click("Salvar cliente")
            novo.assertLiveRegion("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", LiveRegionMode.Assertive)

            // 3) SettingsPanel: erro de chave Pix e erro textual + Assertive em "Minutos sem resposta"
            val msgs = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
            msgs.shows("Pagamento", "Pix", "Mais opções")
            msgs.click("Pix")
            msgs.setText("Sua chave Pix", "123")
            msgs.clickLast("Salvar")
            msgs.assertLiveRegion("Chave Pix inválida", LiveRegionMode.Assertive)

            msgs.click("Mais opções")
            msgs.shows("Minutos sem resposta")
            msgs.setText("Minutos sem resposta", "0")
            msgs.assertLiveRegion("Valor inválido. Informe um número entre 1 e 120 minutos.", LiveRegionMode.Assertive)
            msgs.setText("Minutos sem resposta", "30")
            msgs.doesNotShow("Valor inválido. Informe um número entre 1 e 120 minutos.")

            // 4) HealthPanel: Polite ao atualizar localmente e Assertive em erro ao abrir bateria
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
            val func = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            func.click("Ferramentas de suporte")
            func.assertLiveRegion("Estado atualizado localmente.", LiveRegionMode.Polite)
            func.click("Conferir configurações de bateria")
            func.assertLiveRegion("Não foi possível abrir as configurações de bateria.", LiveRegionMode.Assertive)

            // 5) ActivationPanel: Assertive em recusa (colar vazio) e Polite em sucesso (copiar)
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            ActivationRuntime.resetForTest()
            val ativacao = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)))
            ativacao.shows("Código deste aparelho", "Colar", "Copiar")
            ativacao.click("Colar")
            ativacao.assertLiveRegion("Nada para colar. Copie o código de ativação primeiro.", LiveRegionMode.Assertive)
            ativacao.click("Copiar")
            ativacao.assertLiveRegion("Código do aparelho copiado.", LiveRegionMode.Polite)

            // 6) GuiaComponents e RoboGuiaScreen: Assertive em erros de abertura
            val messagingSettings = MessagingSettings(context)
            messagingSettings.operationalEnabled = true
            val guia = relaunch(AppNavigationState().navigate(Destination.RoboGuia))
            guia.shows("Passo 2 de 3", "Abrir informações do app", "Instalar WhatsApp Business")
            guia.click("Abrir informações do app")
            guia.assertLiveRegion("Não foi possível abrir as informações do app.", LiveRegionMode.Assertive)
            guia.click("Instalar WhatsApp Business")
            guia.assertLiveRegion("Abra a Play Store e procure “WhatsApp Business”.", LiveRegionMode.Assertive)

            // 7) UpdatePanel: Assertive em erro de rede e Polite em versão atualizada
            val keyPair = KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
            val testConfig = UpdateConfiguration(
                manifestUrl = "https://updates.example.test/manifest.json",
                publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
            )
            UpdateRuntime.resetForTest()
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.manifestFetcher = { throw IOException("sem rede") }
            val update = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATUALIZACOES)))
            UpdateRuntime.checkForUpdates(context)
            update.assertLiveRegion(UPDATE_NETWORK_ERROR_MESSAGE, LiveRegionMode.Assertive)

            UpdateRuntime.manifestFetcher = { null }
            update.click("Tentar de novo")
            update.assertLiveRegion(UPDATE_UP_TO_DATE_MESSAGE, LiveRegionMode.Polite)
        } finally {
            settingsActivityLauncher = previousLauncher
            ActivationRuntime.resetForTest()
            UpdateRuntime.resetForTest()
        }
    }

    @Test
    fun `A6 client search fields keep persistent contentDescription when empty and when filled`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                for (index in 1..9) {
                    val num = index.toString().padStart(2, '0')
                    db.dao().saveClient(ClientEntity("c$num", "Cliente $num", "349900000$num"))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c01", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"),
                )
            }

            // 1) ClientesScreen -> ClientSearchBar
            val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.showsUnmerged("Cliente 01")
            val clientesFieldEmpty = clientes.findEditableByContentDescription(searchContentDescription)
            assertNotNull("ClientSearchBar precisa expor contentDescription vazio", clientesFieldEmpty)
            check(clientesFieldEmpty!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Cliente 05")))
            settle()
            val clientesFieldFilled = clientes.findEditableByContentDescription(searchContentDescription)
            assertNotNull("ClientSearchBar precisa manter contentDescription preenchido", clientesFieldFilled)
            assertEquals("Cliente 05", clientesFieldFilled!!.config.getOrNull(SemanticsProperties.EditableText)?.text)

            // 2) NovoAgendamentoScreen -> ClientPickerSection
            val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = day.toString())))
            novo.shows("Cliente 01")
            val novoFieldEmpty = novo.findEditableByContentDescription(searchContentDescription)
            assertNotNull("ClientPickerSection precisa expor contentDescription vazio", novoFieldEmpty)
            check(novoFieldEmpty!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Cliente 05")))
            settle()
            val novoFieldFilled = novo.findEditableByContentDescription(searchContentDescription)
            assertNotNull("ClientPickerSection precisa manter contentDescription preenchido", novoFieldFilled)
            assertEquals("Cliente 05", novoFieldFilled!!.config.getOrNull(SemanticsProperties.EditableText)?.text)

            // 3) TrocarClienteStep (dentro de RemarcarSheet, > 8 clientes)
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Cliente 01")
            agenda.clickByDescriptionContaining("Cliente 01")
            agenda.click("Trocar cliente")
            agenda.shows("ESCOLHA O CLIENTE")
            assertTrue(
                "esperava dica 'Buscar por nome' na árvore sem mesclar",
                unmergedRoots(agenda).asReversed().flatMap { it.walk().toList() }.any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome" }
                },
            )
            val trocarFieldEmpty = agenda.findEditableByContentDescription(searchContentDescription)
            assertNotNull("TrocarClienteStep precisa expor contentDescription vazio", trocarFieldEmpty)
            check(trocarFieldEmpty!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Cliente 05")))
            settle()
            val trocarFieldFilled = agenda.findEditableByContentDescription(searchContentDescription)
            assertNotNull("TrocarClienteStep precisa manter contentDescription preenchido", trocarFieldFilled)
            assertEquals("Cliente 05", trocarFieldFilled!!.config.getOrNull(SemanticsProperties.EditableText)?.text)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `A3, A5 and A7 merge label-value pairs and announce day status and start times on Agenda`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val start10 = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val futureStart = fakeNow + 2L * 86_400_000L
        val activeChatId = "wa:" + "2".repeat(56) + "abcdef01"
        agendaNowEpochMs = { fakeNow }
        hojeNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567", source = "whatsapp", nameConfirmed = true))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start10, start10 + 1_800_000L, "CONFIRMED"),
                )
                db.dao().insertAppointment(
                    AppointmentEntity("a-future", "c1", "p1", "s1", futureStart, futureStart + 1_800_000L, "CONFIRMED"),
                )
                db.dao().insertReminder(
                    ReminderEntity("r1", "a-future", futureStart - 1_800_000L, "PENDING", "req-a3-1"),
                )
                db.dao().saveMessagingBinding(
                    MessagingBindingEntity(activeChatId, "Maria Zap", "c1", paused = false, lastSeenAt = 500),
                )
            }

            // A3 Hoje SummaryDarkCard: pares rótulo/valor mesclados no mesmo nó
            val hoje = launch(AppNavigationState())
            hoje.shows("ATENDIMENTOS", "PREVISTO NO DIA", "R$ 50")
            val hojeNodes = roots(hoje).first().walk().toList()
            assertTrue(
                "ATENDIMENTOS e contagem devem estar mesclados no mesmo nó",
                hojeNodes.any { node ->
                    val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                    "ATENDIMENTOS" in list && "1" in list
                },
            )
            assertTrue(
                "PREVISTO NO DIA e valor devem estar mesclados no mesmo nó",
                hojeNodes.any { node ->
                    val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                    "PREVISTO NO DIA" in list && list.any { it.contains("R$ 50") }
                },
            )

            // A3 OperationsHistoryPanel ReminderItemCard: colunas de horário e detalhes mescladas
            val hist = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
            hist.shows("Maria")
            val histNodes = roots(hist).first().walk().toList()
            val expectedTime = Instant.ofEpochMilli(futureStart - 1_800_000L).atZone(zone).toLocalTime()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            assertTrue(
                "coluna de horário do lembrete deve mesclar hora e dia no mesmo nó",
                histNodes.any { node ->
                    val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                    expectedTime in list && list.size >= 2
                },
            )
            assertTrue(
                "coluna de detalhes do lembrete deve mesclar cliente e status no mesmo nó",
                histNodes.any { node ->
                    val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                    "Maria" in list && list.size >= 2
                },
            )

            // A5 + A7 AgendaScreen e AgendaComponents
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.shows("09:00", "10:00")
            agenda.showsInDescription("Maria")

            val agendaNodes = roots(agenda).first().walk().toList()
            val todayChipDesc = agendaNodes
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .firstOrNull { it.startsWith("Seg, dia 3") }
            assertNotNull("chip de segunda-feira deve existir", todayChipDesc)
            assertTrue("chip de hoje precisa anunciar 'hoje'; veio: $todayChipDesc", todayChipDesc!!.contains("hoje"))
            assertTrue("chip com agendamento precisa anunciar 'com agendamentos'; veio: $todayChipDesc", todayChipDesc.contains("com agendamentos"))

            val emptyDayChipDesc = agendaNodes
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .firstOrNull { it.startsWith("Ter, dia 4") }
            assertNotNull("chip de terça-feira deve existir", emptyDayChipDesc)
            assertFalse("outro dia não deve anunciar 'hoje'; veio: $emptyDayChipDesc", emptyDayChipDesc!!.contains("hoje"))
            assertFalse("dia sem agendamento não deve anunciar 'com agendamentos'; veio: $emptyDayChipDesc", emptyDayChipDesc.contains("com agendamentos"))

            val freeSlotClickable = agendaNodes.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it == "09:00, livre até 10:00, agendar" }
            }
            assertNotNull("nó clicável de FreeSlotRow deve existir", freeSlotClickable)
            assertTrue(
                "nó clicável de FreeSlotRow não deve duplicar Text na árvore mesclada; textos=${freeSlotClickable!!.config.getOrNull(SemanticsProperties.Text)}",
                freeSlotClickable.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            val freeSlotUnmergedTexts = unmergedRoots(agenda).first().walk()
                .first { it.id == freeSlotClickable.id }
                .walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                .toList()
            assertTrue(
                "FreeSlotRow deve manter 'Livre até 10:00' na árvore sem mesclar; veio: $freeSlotUnmergedTexts",
                "Livre até 10:00" in freeSlotUnmergedTexts,
            )
            assertTrue(
                "FreeSlotRow deve manter '+ Agendar' na árvore sem mesclar; veio: $freeSlotUnmergedTexts",
                "+ Agendar" in freeSlotUnmergedTexts,
            )
            val freeSlotDesc = freeSlotClickable.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
            assertTrue("nó clicável de FreeSlotRow precisa anunciar horário de início 09:00; veio: $freeSlotDesc", "09:00" in freeSlotDesc)

            val appointmentClickable = agendaNodes.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { "Maria" in it }
            }
            assertNotNull("nó clicável de AppointmentCard deve existir", appointmentClickable)
            assertTrue(
                "AppointmentCard ativo não deve duplicar Text na árvore mesclada",
                appointmentClickable!!.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            val appointmentDesc = appointmentClickable.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
            assertTrue("nó clicável de AppointmentCard precisa anunciar horário de início 10:00; veio: $appointmentDesc", "10:00" in appointmentDesc)
            assertTrue("nó clicável de AppointmentCard precisa manter o nome do cliente; veio: $appointmentDesc", "Maria" in appointmentDesc)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
            hojeNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `TalkBack fixes announce lead-time and reserve errors assertively, read errors politely, clean onboarding link and hide pro initials`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
            }

            // 1) OperationsHistoryPanel: erro de antecedência personalizada com liveRegion Assertive
            val hist = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
            hist.shows("Outro")
            hist.click("Outro")
            hist.shows("Quantos minutos antes?")
            hist.setText("Quantos minutos antes?", "0")
            hist.assertLiveRegion(
                "Digite um número entre 1 e 10080 minutos (até 7 dias).",
                LiveRegionMode.Assertive,
            )
            hist.setText("Quantos minutos antes?", "60")
            hist.doesNotShow("Digite um número entre 1 e 10080 minutos (até 7 dias).")

            // 2) NovoAgendamentoScreen: erro de reserva/salvamento com liveRegion Assertive
            val novo = relaunch(
                AppNavigationState().navigate(
                    Destination.NovoAgendamento(date = monday.toString(), time = "09:00", professionalId = "p1"),
                ),
            )
            novo.shows("Maria", "09:00 às 09:30", "Confirmar agendamento")
            novo.click("Maria")
            novo.shows("Trocar")
            fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 30)).atZone(zone).toInstant().toEpochMilli()
            novo.click("Confirmar agendamento")
            novo.assertLiveRegion(PAST_SLOT_ERROR_MESSAGE, LiveRegionMode.Assertive)

            // 4) OnboardingPanel: "Ver como o robô responde" sem "›" e sem texto duplicado na semântica mesclada
            val ajuda = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
            ajuda.shows("Vamos preparar seu salão")
            val robotLink = roots(ajuda).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Ver como o robô responde")
            }
            assertNotNull("esperava botão 'Ver como o robô responde' no OnboardingPanel", robotLink)
            assertEquals(Role.Button, robotLink!!.config.getOrNull(SemanticsProperties.Role))
            assertTrue(
                "texto interno de 'Ver como o robô responde' não deve duplicar contentDescription; textos=${
                    robotLink.config.getOrNull(SemanticsProperties.Text)
                }",
                robotLink.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue("botão 'Ver como o robô responde ›' deve mesclar descendentes", robotLink.children.isEmpty())

            // 5) BarbeariaScreen ProfessionalRow: inicial decorativa oculta do TalkBack
            val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Rafael")
            val proRow = roots(barbearia).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Rafael" }
            }
            assertNotNull("esperava linha clicável do profissional Rafael", proRow)
            val proRowTexts = proRow!!.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            assertFalse("inicial decorativa 'R' não deve aparecer na linha de Rafael; textos=$proRowTexts", "R" in proRowTexts)
            assertEquals("Rafael", proRowTexts.first())

            // 3) Cartão de erro de leitura com liveRegion Polite (SettingsPanel). O da Conversas saiu com o painel.
            controller?.let { runCatching { it.pause().stop().destroy() } }
            controller = null
            settle()
            db.openHelper.writableDatabase.execSQL("DROP TABLE conversation_preferences")
            val msgsError = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
            msgsError.assertLiveRegion("Não foi possível carregar as opções das mensagens.", LiveRegionMode.Polite)

        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `OnboardingPanel compact FEITO and FUTURO cards drop redundant badge and status text while keeping Role Button`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
        }
        val ajuda = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
        ajuda.shows("1 de 5 pronto", "Cadastrar equipe")

        val doneRow = roots(ajuda).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Serviços, feito")
        }
        assertNotNull("esperava cartão compacto FEITO clicável para Serviços", doneRow)
        assertTrue("cartão compacto FEITO deve mesclar descendentes", doneRow!!.children.isEmpty())
        val doneTexts = doneRow.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue("título 'Serviços' e rótulo 'Feito' não devem duplicar contentDescription no nó mesclado; textos=$doneTexts", doneTexts.isEmpty())

        val futureRow = roots(ajuda).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Ativar o aparelho, pendente")
        }
        assertNotNull("esperava cartão compacto FUTURO clicável para Ativar o aparelho", futureRow)
        assertTrue("cartão compacto FUTURO deve mesclar descendentes", futureRow!!.children.isEmpty())
        val futureTexts = futureRow.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue("título 'Ativar o aparelho' e número '4' não devem duplicar contentDescription no nó mesclado; textos=$futureTexts", futureTexts.isEmpty())
    }

    @Test
    fun `client avatar initials are hidden from TalkBack in ClientPickerRow, SelectedClientCard and WaitingForBarberRow`() {
        val waitingChatId = "wa:" + "3".repeat(56) + "00a11y01"
        val now = System.currentTimeMillis()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria Silva", "34991234567"))
            db.dao().saveClient(ClientEntity("c2", "Joana Costa", "(34) 99765-4321"))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    waitingChatId,
                    "Joana Costa",
                    "c2",
                    paused = false,
                    lastSeenAt = now - 120_000L,
                    blocked = false,
                ),
            )
            db.dao().saveConversation(
                ConversationSessionEntity(
                    waitingChatId,
                    "c2",
                    "HUMAN",
                    null,
                    null,
                    null,
                    null,
                    false,
                    now - 120_000L,
                    "k-conv-wait-a11y",
                ),
            )
        }

        fun assertNoExactText(activity: ShellTestActivity, forbidden: String, where: String) {
            val allTexts = (roots(activity) + unmergedRoots(activity))
                .flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            assertFalse(
                "$where não deve expor iniciais decorativas '$forbidden' ao TalkBack; textos=$allTexts",
                forbidden in allTexts,
            )
        }

        // 1) ClientesScreen -> WaitingForBarberRow (verifica isolado do ClienteLinha abaixo do cartão)
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.shows("Esperando atendimento (1)", "Joana Costa")
        val waitingHeading = roots(clientes).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Esperando atendimento (1)" }
        }
        val returnButton = roots(clientes).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Devolver ao robô: Joana Costa" }
        }
        assertNotNull("esperava cabeçalho 'Esperando atendimento (1)'", waitingHeading)
        assertNotNull("esperava botão 'Devolver ao robô: Joana Costa'", returnButton)

        val standaloneWaitingInitials = roots(clientes).first().walk().filter { node ->
            !node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } == listOf("JC")
        }.toList()
        assertTrue(
            "WaitingForBarberRow não deve expor nó isolado 'JC' na árvore mesclada; encontrados=${standaloneWaitingInitials.size}",
            standaloneWaitingInitials.isEmpty(),
        )
        val cardTop = waitingHeading!!.boundsInRoot.top
        val cardBottom = returnButton!!.boundsInRoot.bottom
        val unmergedWaitingInitials = unmergedRoots(clientes).first().walk().filter { node ->
            val centerY = node.boundsInRoot.center.y
            centerY in cardTop..cardBottom &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "JC" }
        }.toList()
        assertTrue(
            "WaitingForBarberRow não deve expor 'JC' na árvore não mesclada; faixa=$cardTop..$cardBottom, encontrados=${unmergedWaitingInitials.size}",
            unmergedWaitingInitials.isEmpty(),
        )

        // 2) NovoAgendamentoScreen -> ClientPickerRow
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Maria Silva", "Joana Costa")
        assertNoExactText(novo, "MS", "ClientPickerRow")
        assertNoExactText(novo, "JC", "ClientPickerRow")

        // 3) NovoAgendamentoScreen -> SelectedClientCard
        novo.click("Maria Silva")
        novo.shows("Trocar", "Maria Silva")
        assertNoExactText(novo, "MS", "SelectedClientCard")
    }
}
