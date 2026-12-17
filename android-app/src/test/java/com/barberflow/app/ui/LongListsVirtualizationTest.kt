package com.barberflow.app.ui

import android.content.Context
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
import com.barberflow.app.data.ServiceEntity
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
        activity.shows("800 CADASTRADOS", "Cliente 001")

        val initialComposedNames = texts(activity).filter { clientNameRegex.matches(it) }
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
        activity.shows("Cliente 800")

        val afterScrollComposedNames = texts(activity).filter { clientNameRegex.matches(it) }
        assertTrue(
            "mesmo após rolar até o fim, apenas a janela visível deve estar composta; compostos=${afterScrollComposedNames.size}",
            afterScrollComposedNames.isNotEmpty() && afterScrollComposedNames.size < 50,
        )
        assertTrue("Cliente 800 precisa estar presente após rolar até o fim", "Cliente 800" in afterScrollComposedNames)

        activity.click("Cliente 800")
        activity.shows("Editar cliente", "Salvar cliente")
    }

    @Test
    fun `TrocarCliente, NovoAgendamento and Conversas Trocar cliente dialog virtualize 800 clients`() {
        val totalClients = 800
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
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
            agenda.shows("Cliente 001")
            agenda.click("Cliente 001")
            agenda.click("Trocar cliente")
            agenda.shows("ESCOLHA O CLIENTE", "Buscar por nome", "Cliente 001", "atual")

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

            // 3) Diálogo "Trocar cliente" em OperationalConversationsPanel
            val conversas = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            conversas.shows("Cliente 001")
            conversas.clickByContentDescription("Mais opções de Cliente 001")
            conversas.click("Trocar cliente")
            conversas.shows("Escolha qual cliente cadastrado corresponde a esta conversa.", "✓ Cliente 001")

            val dialogRoot = roots(conversas).last()
            val dialogInitialEntries = dialogRoot.allTexts().filter { clientNameContainsRegex.containsMatchIn(it) }
            assertTrue(
                "diálogo Trocar cliente em Conversas deve virtualizar os 800 clientes; compostos=${dialogInitialEntries.size}",
                dialogInitialEntries.isNotEmpty() && dialogInitialEntries.size < 50,
            )
            assertFalse(dialogInitialEntries.any { "Cliente 800" in it })

            // Índices do LazyColumn do diálogo: 0 = intro, 1..800 = clientes.
            conversas.scrollLazyColumnToIndex(totalClients, root = dialogRoot)
            conversas.shows("Cliente 800")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
