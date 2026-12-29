package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Testes de regressão em Robolectric/Compose para visibilidade de avisos:
 * - F1: avisos de ações dentro de folhas (ModalBottomSheet) e diálogos (AlertDialog) aparecem na própria janela,
 *   nunca escondidos na janela principal por baixo; o sucesso só aparece no aviso geral depois que a folha fecha.
 * - F2: avisos em telas com lista longa rolada permanecem fixos e visíveis dentro da tela.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp")
class FeedbackVisibilityTest : ShellHarness() {

    private val saveErrorMessage = "Não foi possível salvar. Seus dados anteriores foram preservados."

    private fun SemanticsNode.allTexts(): List<String> =
        walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()

    private fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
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

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na janela principal; textos: ${texts(this)}")

    private fun ShellTestActivity.verticalScrollValue(): Float =
        findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun ShellTestActivity.awaitVerticalScroll(predicate: (Float) -> Boolean): Float {
        var value = verticalScrollValue()
        var tries = 0
        while (!predicate(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = verticalScrollValue()
        }
        return value
    }

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float) {
        val node = findVerticalScrollable()
        val ok = node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.assertShownOnlyInsideOverlay(expectedText: String) {
        shows(expectedText)
        val allRoots = roots(this)
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        val mainTexts = allRoots.first().allTexts()
        val overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        assertTrue(
            "aviso '$expectedText' precisa aparecer dentro da folha/diálogo; overlay=$overlayTexts, main=$mainTexts",
            overlayTexts.any { it.contains(expectedText) },
        )
        assertFalse(
            "aviso '$expectedText' não pode aparecer atrás da folha/diálogo na janela principal; main=$mainTexts",
            mainTexts.any { it.contains(expectedText) },
        )
    }

    private fun ShellTestActivity.assertBannerFixedAndVisible(expectedText: String) {
        shows(expectedText)
        val root = roots(this).first()
        val scrollable = findVerticalScrollable()
        val bannerNode = root.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(expectedText) }
        } ?: error("aviso '$expectedText' não encontrado na janela principal; textos: ${root.allTexts()}")

        assertTrue(
            "o aviso '$expectedText' não pode ficar dentro da lista rolável",
            scrollable.walk().none { it.id == bannerNode.id },
        )
        val bounds = bannerNode.boundsInRoot
        val rootBounds = root.boundsInRoot
        assertTrue(
            "o aviso '$expectedText' precisa ter altura visível na tela; bounds=$bounds",
            bounds.height > 0f,
        )
        assertTrue(
            "o aviso '$expectedText' precisa estar dentro da área visível ($rootBounds); bounds=$bounds",
            bounds.top >= 0f && bounds.bottom <= rootBounds.bottom,
        )
    }

    private fun blockTableWrites(table: String) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.execSQL("CREATE TRIGGER fail_${table}_insert BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
        sqlDb.execSQL("CREATE TRIGGER fail_${table}_update BEFORE UPDATE ON $table BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
    }

    private fun unblockTableWrites(table: String) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_${table}_insert")
        sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_${table}_update")
    }

    @Test
    fun `F1 service sheet shows active switch notice and save error inside sheet and host success only after closing`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte")
        activity.click("Corte")
        activity.shows("Editar serviço", "Serviço ativo", "Salvar serviço")

        // 1) Switch "Serviço ativo" mantém a folha aberta: o aviso precisa aparecer DENTRO da folha, não atrás dela.
        activity.click("Serviço ativo")
        activity.assertShownOnlyInsideOverlay("Serviço atualizado. Agendamentos existentes foram preservados.")

        // 2) Erro ao salvar mantém a folha aberta: o erro precisa aparecer DENTRO da folha, não atrás dela.
        blockTableWrites("services")
        activity.click("Salvar serviço")
        activity.assertShownOnlyInsideOverlay(saveErrorMessage)

        // 3) Sucesso ao salvar fecha a folha primeiro e mostra o aviso geral na tela principal.
        unblockTableWrites("services")
        activity.click("Salvar serviço")
        activity.shows("Serviço salvo.")
        settle()
        activity.doesNotShow("Editar serviço", "Salvar serviço")
        assertEquals("a folha precisa ter fechado antes do aviso geral", 1, roots(activity).size)
        assertTrue(roots(activity).first().allTexts().any { it.contains("Serviço salvo.") })
    }

    @Test
    fun `F1 client sheet and new client dialog show save error inside overlay instead of behind it`() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
        }
        blockTableWrites("clients")

        // 1) ClientesScreen: ModalBottomSheet de editar cliente mantém erro dentro da folha
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.showsUnmerged("Maria")
        clientes.clickLinha("Maria")
        clientes.click("Editar")
        clientes.shows("Editar cliente", "Salvar cliente")
        clientes.click("Salvar cliente")
        clientes.assertShownOnlyInsideOverlay(saveErrorMessage)

        // 2) NovoAgendamentoScreen: AlertDialog "Novo cliente" mantém erro dentro do diálogo
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Maria", "Cadastrar novo cliente")
        novo.click("Cadastrar novo cliente")
        novo.shows("Novo cliente", "Salvar cliente")
        novo.setText("Nome do cliente", "Pedro")
        novo.click("Salvar cliente")
        novo.assertShownOnlyInsideOverlay(saveErrorMessage)
    }

    @Test
    fun `F1 new professional sheet and remarcar sheet show database errors inside sheet instead of behind it`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(monday, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }

            // 1) BarbeariaScreen: ModalBottomSheet "Novo profissional"
            val barbearia = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Serviços", "Equipe")
            barbearia.clickByContentDescription("Adicionar profissional")
            barbearia.shows("Novo profissional", "Adicionar profissional")
            barbearia.setText("Nome do profissional", "Lucas")
            blockTableWrites("professionals")
            barbearia.click("Adicionar profissional")
            barbearia.assertShownOnlyInsideOverlay(saveErrorMessage)
            unblockTableWrites("professionals")

            // 2) RemarcarSheet: erro ao cancelar, remarcar ou trocar cliente aparece dentro da própria folha
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Maria")
            agenda.clickByDescriptionContaining("Maria")
            agenda.shows("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")

            blockTableWrites("appointments")

            // 2a) Cancelar agendamento com erro de banco
            agenda.click("Cancelar agendamento")
            agenda.shows("Cancelar este agendamento?", "Confirmar cancelamento")
            agenda.click("Confirmar cancelamento")
            agenda.assertShownOnlyInsideOverlay(saveErrorMessage)

            // 2b) Remarcar horário com erro de banco
            agenda.click("Remarcar horário")
            agenda.shows("Confirmar novo horário", "14:00")
            agenda.click("14:00")
            agenda.click("Confirmar novo horário")
            agenda.assertShownOnlyInsideOverlay(saveErrorMessage)

            // 2c) Trocar cliente com erro de banco
            agenda.clickByContentDescription("Voltar")
            agenda.shows("Trocar cliente")
            agenda.click("Trocar cliente")
            agenda.shows("João")
            agenda.click("João")
            agenda.shows("Passar horário")
            agenda.click("Passar horário")
            agenda.assertShownOnlyInsideOverlay(saveErrorMessage)
        } finally {
            unblockTableWrites("professionals")
            unblockTableWrites("appointments")
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `F2 scrolled Clientes, Agenda and Barbearia lists keep host feedback banner visible on screen`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(7, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 8 * 60, 20 * 60))
                for (index in 1..18) {
                    val num = index.toString().padStart(2, '0')
                    db.dao().saveService(ServiceEntity("s$num", "Serviço $num", 30, 3_500L))
                }
                for (index in 1..20) {
                    val num = index.toString().padStart(2, '0')
                    db.dao().saveClient(ClientEntity("c$num", "Cliente $num", "349900000$num"))
                }
                for (index in 1..14) {
                    val num = index.toString().padStart(2, '0')
                    val start = LocalDateTime.of(monday, LocalTime.of(8, 0).plusMinutes((index - 1) * 30L))
                        .atZone(zone).toInstant().toEpochMilli()
                    db.dao().insertAppointment(
                        AppointmentEntity("a$num", "c$num", "p1", "s01", start, start + 1_800_000L, "CONFIRMED"),
                    )
                }
            }

            // 1) Clientes: lista longa rolada até o último cliente
            val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.showsUnmerged("Cliente 01")
            clientes.scrollVerticallyBy(2_000f)
            val clientesScroll = clientes.awaitVerticalScroll { it > 0f }
            assertTrue("Clientes precisa estar rolada; scroll=$clientesScroll", clientesScroll > 0f)
            clientes.showsUnmerged("Cliente 20")
            clientes.clickLinha("Cliente 20")
            clientes.click("Editar")
            clientes.shows("Salvar cliente")
            clientes.click("Salvar cliente")
            clientes.assertBannerFixedAndVisible("Cliente salvo.")

            // 2) Barbearia / Serviços: lista longa rolada até o último serviço
            val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Serviço 01")
            barbearia.scrollVerticallyBy(2_000f)
            val barbeariaScroll = barbearia.awaitVerticalScroll { it > 0f }
            assertTrue("Barbearia precisa estar rolada; scroll=$barbeariaScroll", barbeariaScroll > 0f)
            barbearia.shows("Serviço 18")
            barbearia.click("Serviço 18")
            barbearia.shows("Salvar serviço")
            barbearia.click("Salvar serviço")
            barbearia.assertBannerFixedAndVisible("Serviço salvo.")

            // 3) Agenda: lista longa (LazyColumn) rolada até o último agendamento do dia
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Cliente 01")
            agenda.scrollVerticallyBy(2_000f)
            val agendaScroll = agenda.awaitVerticalScroll { it > 0f }
            assertTrue("Agenda precisa estar rolada; scroll=$agendaScroll", agendaScroll > 0f)
            agenda.showsInDescription("Cliente 14")
            agenda.clickByDescriptionContaining("Cliente 14")
            agenda.shows("Cancelar agendamento")
            agenda.click("Cancelar agendamento")
            agenda.shows("Confirmar cancelamento")
            agenda.click("Confirmar cancelamento")
            agenda.assertBannerFixedAndVisible("Agendamento cancelado.")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
