package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.manualReserveFailureMessage
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.KEY_PASSO3_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Toque, botão voltar do Android e rotação, com o app inteiro. Cada teste roda num Robolectric novo
 * ([FreshSandboxRunner]): o Compose guarda o Looper do primeiro teste num estado estático e, nos testes
 * seguintes, a tela deixaria de recompor depois do primeiro toque.
 */
// Testes de tela próprios do Salão em Dia, separados de ShellAgendaEInstalacaoInteractionTest e
// ShellFluxosERotacaoInteractionTest: o Robolectric guarda no
// máximo (SDKs suportados × 3) sandboxes e o FreshSandboxRunner cria um por teste; acima disso o
// sandbox da classe é descartado antes do fim e o fechamento da classe falha (RejectedExecutionException).
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class SalaoInteractionTest : ShellHarness() {
    // --- o botão voltar do Android (Foco 4) ---

    // --- novo agendamento e remarcar/cancelar (contrato para as Tasks 3-5) ---

    /** O botão com este texto está desligado (a semântica do Compose marca `disabled`)? */
    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    // --- Hoje ---

    // --- Instalação: o robô nunca aparece ligado sem prova ---

    // --- Clientes e Barbearia ---

    /** Espera o Room (outra thread) gravar: devolve o primeiro valor que satisfaz [ok], ou o último lido. */
    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) { Thread.sleep(25); settle(); value = runBlocking { read() } }
        return value
    }

    // --- rotação ---

    // --- orientação inicial (Foco 5) ---

    @Test fun `Barbearia warns on unlinked services and professionals and saves edited professional services`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows(
            "Manicure",
            "Coloração",
            "Ninguém faz este serviço — o robô não oferece",
            "Ana",
            "Bia",
            "Não faz nenhum serviço ainda",
        )

        // Abre detalhe de Bia, marca Coloração e salva.
        activity.click("Bia")
        activity.shows("Serviços que faz", "Não faz nenhum serviço ainda", "Salvar serviços")
        activity.click("Coloração")
        activity.click("Salvar serviços")
        activity.shows("Serviços do profissional salvos.")
        val savedLinks = awaitDb({ db.dao().professionalServicesForProfessional("p2") }, { it.size == 1 })
        assertEquals(listOf(ProfessionalServiceEntity("p2", "s2")), savedLinks)
    }

    @Test fun `Barbearia new service sheet starts with every active professional checked and none inactive`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p3", "Carla", active = false))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Ana", "Bia", "Carla", "Pausado")

        // Primeiro "+ Adicionar" abre a folha de novo serviço.
        activity.clickAddButton(index = 0)
        activity.shows("Novo serviço", "Quem faz este serviço", "Adicionar serviço")

        val sheetRoot = activity.sheetRootWithText("Novo serviço")
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Ana"))
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Bia"))
        assertEquals(ToggleableState.Off, sheetRoot.checkboxState("Carla"))

        activity.setText("Nome do serviço", "Escova")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.")

        val savedServices = awaitDb({ db.dao().allServices() }, { it.any { s -> s.name == "Escova" } })
        val created = savedServices.single { it.name == "Escova" }
        val savedLinks = runBlocking { db.dao().professionalServicesForService(created.id) }
        assertEquals(
            "novo serviço deve nascer vinculado apenas às profissionais ativas",
            setOf("p1", "p2"),
            savedLinks.map { it.professionalId }.toSet(),
        )
    }

    @Test fun `Barbearia new professional sheet starts with every active service checked`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L, active = true))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L, active = true))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe", "Manicure", "Coloração")

        // Segundo "+ Adicionar" abre a folha de novo profissional.
        activity.clickAddButton(index = 1)
        activity.shows("Novo profissional", "Serviços que faz", "Adicionar profissional")

        val sheetRoot = activity.sheetRootWithText("Novo profissional")
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Manicure"))
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Coloração"))

        activity.setText("Nome do profissional", "Carla")
        activity.click("Adicionar profissional")
        activity.shows("Cadastro salvo. Toque no nome para configurar o expediente.")

        val savedPros = awaitDb({ db.dao().allProfessionals() }, { it.any { p -> p.name == "Carla" } })
        val created = savedPros.single { it.name == "Carla" }
        val savedLinks = runBlocking { db.dao().professionalServicesForProfessional(created.id) }
        assertEquals(
            "nova profissional deve nascer vinculada a todos os serviços ativos",
            setOf("s1", "s2"),
            savedLinks.map { it.serviceId }.toSet(),
        )
    }

    @Test fun `Barbearia editing existing service replaces who does it and a refused save keeps the links`() {
        seedTwoSpecialistsCatalog()
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Manicure", "Coloração", "Pedicure", "Ana", "Bia")

        activity.click("Manicure")
        activity.shows("Editar serviço", "Quem faz este serviço", "Salvar serviço")
        val sheetRoot = activity.sheetRootWithText("Editar serviço")
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Ana"))
        assertEquals(ToggleableState.Off, sheetRoot.checkboxState("Bia"))

        // Nome repetido com quem faz já trocado na folha: a gravação é recusada inteira.
        activity.click("Ana")
        activity.click("Bia")
        runBlocking { db.dao().saveService(ServiceEntity("s2", "Escova", 90, 15_000L)) }
        activity.shows("Escova")
        activity.setText("Nome do serviço", "Escova")
        activity.click("Salvar serviço")
        activity.shows("Editar serviço", "Já existe um serviço com esse nome.")
        assertEquals("Manicure", runBlocking { db.dao().service("s1")?.name })
        assertEquals(listOf("p1"), linkedProfessionals("s1"))

        // Nome livre: serviço e vínculos mudam juntos, e só os deste serviço.
        activity.setText("Nome do serviço", "Manicure completa")
        activity.setText("Preço em reais", "55,00")
        activity.click("Salvar serviço")
        activity.shows("Serviço salvo.")
        val saved = awaitDb({ db.dao().service("s1") }, { it?.name == "Manicure completa" })
        assertEquals(5_500L, saved?.priceCents)
        assertEquals(listOf("p2"), linkedProfessionals("s1"))
        assertEquals(listOf("p2"), linkedProfessionals("s2"))
    }

    @Test fun `Barbearia turning a service off and renaming or pausing a professional keep the links`() {
        seedTwoSpecialistsCatalog()
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Manicure", "Ana", "Bia")

        activity.click("Manicure")
        activity.shows("Editar serviço", "Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s1")?.active }, { it == false }))
        assertEquals(listOf("p1"), linkedProfessionals("s1"))
        activity.shows("Desativado para novos agendamentos. Os já marcados continuam valendo.")
        activity.click("Cancelar")
        settle()

        activity.click("Ana")
        activity.shows("Salvar nome", "Aceita novas reservas")
        activity.setText("Nome do profissional", "Ana Paula")
        activity.click("Salvar nome")
        assertEquals("Ana Paula", awaitDb({ db.dao().professional("p1")?.name }, { it == "Ana Paula" }))
        activity.shows("Profissional salvo.")
        activity.click("Aceita novas reservas")
        assertEquals(false, awaitDb({ db.dao().professional("p1")?.active }, { it == false }))
        assertEquals("Ana Paula", runBlocking { db.dao().professional("p1")?.name })
        assertEquals(listOf("p1"), linkedProfessionals("s1"))
        assertEquals(listOf("p2"), linkedProfessionals("s2"))
    }

    @Test fun `Novo agendamento filters professionals by service shows specific empty hint and respects preselected professional`() {
        seedTwoSpecialistsCatalog()

        // 1) Abertura normal: escolher Manicure mostra só Ana; trocar para Pedicure (sem ninguém) exibe aviso específico.
        val normal = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        normal.shows("Manicure · 45 min · R$ 45", "Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")
        normal.click("Manicure · 45 min · R$ 45")
        normal.shows("Horários livres de Ana")
        normal.doesNotShow("Bia")

        normal.click("Pedicure · 30 min · R$ 50")
        normal.shows("Ninguém da equipe faz este serviço. Ajuste em Salão › Serviços.")
        normal.doesNotShow("Horários livres de Ana")

        // 2) Vindo da Agenda com Ana pré-escolhida: chips de serviço mostram só os que Ana faz (Manicure).
        val fromAgenda = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03", professionalId = "p1")))
        fromAgenda.shows("Manicure · 45 min · R$ 45", "Horários livres de Ana")
        fromAgenda.doesNotShow("Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")
    }

    @Test fun `Novo agendamento without preselection filters services after tapping professional and allows switching professional`() {
        seedTwoSpecialistsCatalog()

        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows(
            "Manicure · 45 min · R$ 45",
            "Coloração · 90 min · R$ 150",
            "Pedicure · 30 min · R$ 50",
            "Ana",
            "Bia",
        )

        // Sem pré-escolha: tocar Bia esconde serviços que Bia não faz e mantém Ana acessível para troca.
        activity.click("Bia")
        activity.shows("Coloração · 90 min · R$ 150", "Horários livres de Bia", "Ana")
        activity.doesNotShow("Manicure · 45 min · R$ 45", "Pedicure · 30 min · R$ 50")

        // Trocar para Ana limpa Coloração e filtra os serviços para os que Ana faz (Manicure).
        activity.click("Ana")
        activity.shows("Manicure · 45 min · R$ 45", "Horários livres de Ana", "Bia")
        activity.doesNotShow("Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")

        // Tocar novamente na profissional já fixada desmarca e volta a mostrar todos os serviços ativos.
        activity.click("Ana")
        activity.shows(
            "Manicure · 45 min · R$ 45",
            "Coloração · 90 min · R$ 150",
            "Pedicure · 30 min · R$ 50",
        )
        activity.doesNotShow("Horários livres de Ana", "Horários livres de Bia")
    }

    @Test fun `manual reserve failure distinguishes unlinked professional from schedule conflict`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L, active = true))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L, active = true))
            db.dao().saveService(ServiceEntity("s3", "Inativo", 30, 3_000L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", active = false))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))

            assertEquals(
                "Esse profissional não faz esse serviço. Escolha outro.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s2"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s1"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p2", serviceId = "s2"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s3"),
            )
        }
    }

    @Test fun `Barbearia service suggestions fill name and duration leave price empty and hide saved services`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows(
            "Serviços",
            "Nenhum serviço ainda. Toque em + Adicionar e escolha um dos mais comuns.",
        )

        // Abre o formulário de novo serviço (primeiro "+ Adicionar" pertence à seção Serviços).
        activity.clickAddButton(index = 0)
        activity.shows("Novo serviço", "SUGESTÕES PARA SALÃO", "Corte feminino", "Manicure")

        // Tocar em "Manicure" seleciona o chip, preenche nome e 40 min e deixa o preço vazio.
        activity.click("Manicure")
        assertEquals("Manicure", activity.editableText("Nome do serviço"))
        assertEquals("40", activity.editableText("Duração em minutos"))
        assertEquals("", activity.editableText("Preço em reais"))
        assertTrue("o chip Manicure deve ficar selecionado após o toque", activity.isSelected("Manicure"))

        // Preço continua obrigatório: tentar salvar sem preço exibe erro e não grava no banco.
        activity.click("Adicionar serviço")
        activity.shows("Informe um preço válido (ex.: 35,00).")
        Thread.sleep(100); settle()
        assertTrue("sem preço o serviço não pode ser salvo", runBlocking { db.dao().services().first() }.isEmpty())

        // Editar o nome à mão desmarca o chip selecionado.
        activity.setText("Nome do serviço", "Manicure simples")
        assertFalse("editar o nome à mão deve desmarcar o chip", activity.isSelected("Manicure"))

        // Seleciona Manicure novamente, informa o preço e salva.
        activity.click("Manicure")
        assertEquals("Manicure", activity.editableText("Nome do serviço"))
        assertEquals("40", activity.editableText("Duração em minutos"))
        assertEquals("", activity.editableText("Preço em reais"))
        assertTrue("o chip Manicure deve voltar a ficar selecionado", activity.isSelected("Manicure"))
        activity.setText("Preço em reais", "45,00")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.")
        val saved = awaitDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals("Manicure", saved.single().name)
        assertEquals(40, saved.single().durationMinutes)
        assertEquals(4_500L, saved.single().priceCents)
        settle()
        activity.doesNotShow("Novo serviço")

        // Ao reabrir Novo serviço, Manicure não aparece mais nas sugestões da folha.
        activity.clickAddButton(index = 0)
        activity.shows("Novo serviço", "SUGESTÕES PARA SALÃO", "Pedicure")
        val sheetRoot = roots(activity).last { root ->
            root.walk().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "SUGESTÕES PARA SALÃO" }
            }
        }
        val sheetTexts = sheetRoot.walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        assertFalse(
            "Manicure já cadastrada não deve reaparecer nas sugestões; folha tem: $sheetTexts",
            "Manicure" in sheetTexts,
        )
        activity.click("Cancelar")
        settle()
        activity.doesNotShow("Novo serviço")

        // Na edição de serviço existente, sugestões não aparecem.
        activity.click("Manicure")
        activity.shows("Editar serviço", "Salvar serviço")
        activity.doesNotShow("SUGESTÕES PARA SALÃO")
    }

    private fun linkedProfessionals(serviceId: String): List<String> =
        runBlocking { db.dao().professionalServicesForService(serviceId).map { it.professionalId } }

    private fun seedTwoSpecialistsCatalog() = runBlocking {
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L))
        db.dao().saveService(ServiceEntity("s3", "Pedicure", 30, 5_000L))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s2"))
        db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60))
    }

    private fun ShellTestActivity.clickAddButton(index: Int) {
        val descriptions = listOf("Adicionar serviço", "Adicionar profissional")
        val addButtons = descriptions.mapNotNull { expected ->
            roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == expected }
            }
        }
        assertEquals("esperava os dois botões + Adicionar (Serviços e Equipe)", 2, addButtons.size)
        val ok = addButtons[index].config[SemanticsActions.OnClick].action!!.invoke()
        check(ok) { "o botão '${descriptions[index]}' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.sheetRootWithText(marker: String): SemanticsNode =
        roots(this).lastOrNull { root ->
            root.walk().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == marker }
            }
        } ?: error("nenhuma folha contendo '$marker'; textos: ${texts(this)}")

    private fun SemanticsNode.checkboxState(label: String): ToggleableState {
        val node = walk().firstOrNull { candidate ->
            candidate.config.contains(SemanticsProperties.ToggleableState) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhuma caixa de seleção '$label' na folha")
        return node.config[SemanticsProperties.ToggleableState]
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

    private fun ShellTestActivity.selectedBarTab(): String? = roots(this).flatMap { it.walk().toList() }
        .filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
        .flatMap { node -> node.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        .firstOrNull { it in barLabels }
}
