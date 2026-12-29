package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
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
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Garante que listas longas de clientes (800 registros) virtualizam os itens em vez de compor
 * todos de uma vez, e continuam alcançando o último cliente ao rolar.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp")
class LongListsVirtualizationTest : ShellHarness() {

    private val clientNameRegex = Regex("^Cliente \\d{3}$")
    private val clientNameContainsRegex = Regex("Cliente \\d{3}")

    private fun SemanticsNode.allTexts(): List<String> =
        walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }.toList()

    private fun ShellTestActivity.scrollLazyColumnToIndex(index: Int, root: SemanticsNode = roots(this).first()) {
        val lazyList = root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollToIndex)
        } ?: error("nenhum LazyColumn vertical encontrado; textos: ${root.allTexts()}")
        val ok = lazyList.config[SemanticsActions.ScrollToIndex].action!!.invoke(index)
        check(ok) { "ScrollToIndex($index) recusado" }
        repeat(4) { settle() }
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

    private fun seedClients(count: Int) {
        runBlocking {
            db.withTransaction {
                for (index in 1..count) {
                    val num = index.toString().padStart(3, '0')
                    db.dao().saveClient(ClientEntity("c$num", "Cliente $num", "34990000$num"))
                }
            }
        }
    }

    @Test
    fun `ClientesScreen virtualizes 800 clients and scrolling reaches the last client`() {
        val totalClients = 800
        seedClients(totalClients)

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("800 CADASTRADOS")
        activity.showsUnmerged("Cliente 001")

        val initialComposedNames = unmergedTexts(activity).filter { clientNameRegex.matches(it) }
        assertTrue(
            "esperava apenas uma fração dos $totalClients clientes composta inicialmente; compostos=${initialComposedNames.size}",
            initialComposedNames.isNotEmpty() && initialComposedNames.size < totalClients,
        )
        assertTrue(
            "virtualização não deveria compor centenas de clientes fora da tela; compostos=${initialComposedNames.size}",
            initialComposedNames.size < 50,
        )
        assertFalse("Cliente 800 não deveria estar composto antes de rolar", "Cliente 800" in initialComposedNames)

        // Índices do LazyColumn: 0 = header, 1 = search, 2..801 = 800 clientes.
        activity.scrollLazyColumnToIndex(totalClients + 1)
        activity.showsUnmerged("Cliente 800")

        val afterScrollComposedNames = unmergedTexts(activity).filter { clientNameRegex.matches(it) }
        assertTrue(
            "mesmo após rolar até o fim, apenas a janela visível deve estar composta; compostos=${afterScrollComposedNames.size}",
            afterScrollComposedNames.isNotEmpty() && afterScrollComposedNames.size < 50,
        )
        assertTrue("Cliente 800 precisa estar presente após rolar até o fim", "Cliente 800" in afterScrollComposedNames)

        activity.clickLinha("Cliente 800")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
    }

    @Test
    fun `TrocarCliente, NovoAgendamento and Corrigir outro cliente picker virtualize 800 clients`() {
        val totalClients = 800
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(monday, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        val chatId = "wa:" + "a".repeat(56) + "00000001"
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.withTransaction {
                    for (index in 1..totalClients) {
                        val num = index.toString().padStart(3, '0')
                        db.dao().saveClient(
                            ClientEntity(
                                id = "c$num",
                                name = "Cliente $num",
                                phone = "34990000$num",
                                source = if (index == 1) "whatsapp" else null,
                                nameConfirmed = true,
                            ),
                        )
                    }
                    db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                    db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                    db.dao().insertAppointment(
                        AppointmentEntity("a1", "c001", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"),
                    )
                    db.dao().saveMessagingBinding(
                        MessagingBindingEntity(chatId, "Cliente 001 Zap", "c001", paused = true, lastSeenAt = 500),
                    )
                }
            }

            // 1) TrocarClienteStep (dentro do RemarcarSheet)
            val agenda = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            agenda.showsInDescription("Cliente 001")
            agenda.clickByDescriptionContaining("Cliente 001")
            agenda.click("Trocar cliente")
            agenda.shows("ESCOLHA O CLIENTE", "Cliente 001", "atual")
            @OptIn(InternalComposeUiApi::class)
            val temBusca = (listOf(agenda.window.decorView) + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView })
                .mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
                .flatMap { it.walk().toList() }
                .any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome" } }
            assertTrue("dica 'Buscar por nome' precisa aparecer na árvore sem mesclar", temBusca)

            val sheetRoot = roots(agenda).last()
            val sheetInitialNames = sheetRoot.allTexts().filter { clientNameRegex.matches(it) }
            assertTrue(
                "TrocarCliente deve virtualizar 800 clientes; compostos=${sheetInitialNames.size}",
                sheetInitialNames.isNotEmpty() && sheetInitialNames.size < 50,
            )
            assertFalse("Cliente 800" in sheetInitialNames)

            // Índices do LazyColumn em TrocarClienteStep: 0=header, 1=subtitle, 2=divider, 3=label, 4=search, 5..804=clientes.
            agenda.scrollLazyColumnToIndex(totalClients + 4, root = sheetRoot)
            agenda.shows("Cliente 800")

            // 2) NovoAgendamentoScreen (após "Ver todos (800)")
            val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            novo.shows("Cliente 001", "Ver todos ($totalClients)")
            assertEquals(
                "antes de Ver todos, NovoAgendamento deve compor apenas os 6 clientes iniciais",
                6,
                texts(novo).count { clientNameRegex.matches(it) },
            )
            novo.click("Ver todos ($totalClients)")
            novo.doesNotShow("Ver todos ($totalClients)")

            val novoExpandedNames = texts(novo).filter { clientNameRegex.matches(it) }
            assertTrue(
                "após Ver todos, NovoAgendamento deve virtualizar os 800 clientes; compostos=${novoExpandedNames.size}",
                novoExpandedNames.isNotEmpty() && novoExpandedNames.size < 50,
            )
            assertFalse("Cliente 800" in novoExpandedNames)

            novo.scrollLazyColumnToIndex(totalClients - 1)
            novo.shows("Cliente 800")

            // 3) Seletor "É outro cliente" de Corrigir, na folha de uma pessoa de Clientes (era o diálogo Trocar cliente da Conversas)
            val clientes = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            clientes.showsUnmerged("Cliente 001")
            clientes.clickLinha("Cliente 001")
            clientes.shows("Aparece como")
            val corrigir = roots(clientes).asReversed().flatMap { it.walk().toList() }.first { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Cliente 001 Zap")
            }
            check(corrigir.config[SemanticsActions.OnClick].action!!.invoke()) { "Corrigir recusou o toque" }
            settle()
            clientes.click("É outro cliente")
            clientes.shows("Confirmar", "Cliente 002")

            val pickerRoot = roots(clientes).last()
            val pickerInitialEntries = pickerRoot.allTexts().filter { clientNameContainsRegex.containsMatchIn(it) }
            assertTrue(
                "o seletor de É outro cliente deve virtualizar os clientes; compostos=${pickerInitialEntries.size}",
                pickerInitialEntries.isNotEmpty() && pickerInitialEntries.size < 50,
            )
            assertFalse(pickerInitialEntries.any { "Cliente 800" in it })

            // O seletor lista os outros 799 clientes (o atual não entra): o último está no índice 798.
            clientes.scrollLazyColumnToIndex(totalClients - 2, root = pickerRoot)
            clientes.shows("Cliente 800")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `TimeSlotGrid virtualizes 1440 slots inside NovoAgendamentoScreen and scrolling reaches 23_59`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday.minusDays(1), LocalTime.of(23, 59)).atZone(zone).toInstant().toEpochMilli()
        val slotRegex = Regex("^\\d{2}:\\d{2}$")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.withTransaction {
                    db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                    db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                    db.dao().saveService(ServiceEntity("s1", "Ajuste", 1, 1_000L))
                    db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                    db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 0, 24 * 60))
                }
            }

            val novo = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            novo.shows("Horários livres de Rafael", "00:00")

            val lazyList = roots(novo).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollToIndex)
            } ?: error("nenhum LazyColumn de horários encontrado; textos: ${texts(novo)}")

            val initialSlots = lazyList.allTexts().filter { slotRegex.matches(it) }
            assertTrue(
                "TimeSlotGrid deve virtualizar 1440 slots em vez de compor todos; compostos=${initialSlots.size}",
                initialSlots.isNotEmpty() && initialSlots.size < 100,
            )
            assertTrue("00:00 precisa estar visível inicialmente", "00:00" in initialSlots)
            assertFalse("23:59 não deveria estar composto antes de rolar", "23:59" in initialSlots)

            val rowCount = lazyList.config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount ?: -1
            val lastRowIndex = if (rowCount > 0) rowCount - 1 else (1440 / 4 - 1)
            novo.scrollLazyColumnToIndex(lastRowIndex)
            novo.shows("23:59")

            val scrolledLazyList = roots(novo).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollToIndex)
            } ?: error("LazyColumn de horários sumiu após rolar")
            val afterScrollSlots = scrolledLazyList.allTexts().filter { slotRegex.matches(it) }
            assertTrue(
                "mesmo após rolar até o fim, apenas a janela visível deve estar composta; compostos=${afterScrollSlots.size}",
                afterScrollSlots.isNotEmpty() && afterScrollSlots.size < 100,
            )
            assertTrue("23:59 precisa estar composto após rolar até o fim", "23:59" in afterScrollSlots)
            assertFalse("00:00 não deveria continuar composto no fim da lista", "00:00" in afterScrollSlots)

            novo.click("23:59")
            val selected2359 = roots(novo).first().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Selected) == true &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "23:59" }
            }
            assertTrue("slot 23:59 precisa ficar selecionado após o toque", selected2359 != null)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
