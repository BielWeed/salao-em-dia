package com.barberflow.app.ui

import android.content.Context
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.ScreenColumn
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de deduplicação TalkBack do lote 05111-talkback-team-freeslot:
 * - TeamSchedulePanel jornada semanal ("Editar horário" / "Remover"): contentDescription exato, Role.Button,
 *   Text vazio na árvore mesclada e rótulos preservados com GetTextLayoutResult na árvore sem mesclar.
 * - TeamSchedulePanel bloqueios ("Remover bloqueio"): mesma deduplicação, mantendo Text de "Remover" e
 *   "Cancelar" no AlertDialog "Confirmar remoção".
 * - AgendaScreen FreeSlotRow lado a lado (360dp @ 1,0x) e empilhado (320dp @ 2,0x): contentDescription exato,
 *   Text/children vazios no nó mesclado, horário inicial visível e rótulos inteiros na árvore sem mesclar.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TalkBackTeamFreeSlotDedup05111Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 3, 24)
    private val fakeNow: Long = epoch(monday, 8, 0)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var openedDb: AppDatabase? = null

    @Before
    fun preparaAmbiente() {
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        agendaNowEpochMs = System::currentTimeMillis
        openedDb?.close()
        openedDb = null
    }

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue; textos=${texts()}; descrições=${descriptions()}", condicao())
    }

    private fun unmergedTextsInside(merged: SemanticsNode): List<String> =
        allUnmergedNodes().first { it.id == merged.id }
            .walk()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            .toList()

    private fun rolarAteTextoVisivel(expected: String): SemanticsNode {
        val maxBottom = roots().first().boundsInRoot.bottom
        for (i in 0 until 25) {
            val found = allUnmergedNodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = allNodes().firstOrNull { node ->
                node.config.contains(SemanticsActions.ScrollBy) &&
                    node.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            val ok = scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(180f, remaining)) == true
            if (!ok) break
            repeat(3) { settle() }
        }
        return textoSolto(expected)
    }

    private fun agendaComHorarioLivre(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 4_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Lucas", active = true)),
        clients = listOf(ClientEntity("c1", "João Marcelo", "34993330001")),
        appointments = listOf(
            AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10, 30), epoch(monday, 11, 0), "CONFIRMED"),
        ),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 11 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun assertFreeSlotDedup(
        onde: String,
        esperarEmpilhado: Boolean,
    ): SemanticsNode {
        rolarAteTextoVisivel("+ Agendar")
        val freeLabel = textoSolto("Livre até 10:30")
        val agendarLabel = textoSolto("+ Agendar")
        val expectedDesc = "09:00, livre até 10:30, agendar"

        val freeSlotNode = nodeWithDescription(expectedDesc)
        assertEquals("$onde deve expor Role.Button", Role.Button, freeSlotNode.role())
        assertTrue("$onde deve permanecer tocável", freeSlotNode.config.contains(SemanticsActions.OnClick))
        assertTrue(
            "$onde não deve duplicar Text na árvore mesclada; textos=${freeSlotNode.config.getOrNull(SemanticsProperties.Text)}",
            freeSlotNode.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "$onde não deve expor filhos na árvore mesclada",
            freeSlotNode.children.isEmpty(),
        )
        naoMostra("Livre até 10:30", "+ Agendar")
        mostra("09:00")
        assertTrue(
            "$onde: 'Livre até 10:30' e '+ Agendar' não podem aparecer em nenhum nó mesclado",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text == "Livre até 10:30" || it.text == "+ Agendar"
                }
            },
        )

        val unmergedTexts = unmergedTextsInside(freeSlotNode)
        assertTrue("$onde deve preservar 'Livre até 10:30' sem mesclar; veio=$unmergedTexts", "Livre até 10:30" in unmergedTexts)
        assertTrue("$onde deve preservar '+ Agendar' sem mesclar; veio=$unmergedTexts", "+ Agendar" in unmergedTexts)
        confereInteiro(freeLabel, "$onde Livre até 10:30")
        confereInteiro(agendarLabel, "$onde + Agendar")
        if (esperarEmpilhado) {
            assertTrue(
                "$onde deve empilhar '+ Agendar' abaixo de 'Livre até 10:30' (free=${freeLabel.boundsInRoot}, agendar=${agendarLabel.boundsInRoot})",
                agendarLabel.boundsInRoot.top >= freeLabel.boundsInRoot.bottom - 1f,
            )
        } else {
            assertTrue(
                "$onde deve manter '+ Agendar' ao lado de 'Livre até 10:30' (free=${freeLabel.boundsInRoot}, agendar=${agendarLabel.boundsInRoot})",
                agendarLabel.boundsInRoot.left >= freeLabel.boundsInRoot.right - 1f &&
                    agendarLabel.boundsInRoot.top < freeLabel.boundsInRoot.bottom &&
                    freeLabel.boundsInRoot.top < agendarLabel.boundsInRoot.bottom,
            )
        }
        return freeSlotNode
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel jornada semanal omite rotulos duplicados na arvore mesclada e preserva unmerged`() {
        val db = openInMemoryDb()
        val professional = ProfessionalEntity("p1", "Lucas", active = true)
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", professional.id, 1, 9 * 60, 12 * 60))
        }
        mostrar {
            ScreenColumn {
                TeamSchedulePanel(
                    db = db,
                    professionals = listOf(professional),
                    zone = zone,
                    busy = false,
                    execute = {},
                    initialProfessionalId = professional.id,
                )
            }
        }

        val editDesc = "Editar horário de Segunda-feira, 09:00–12:00"
        val removeDesc = "Remover horário de Segunda-feira, 09:00–12:00"
        esperar("botões da jornada carregaram") {
            nodeWithDescriptionOrNull(editDesc) != null && nodeWithDescriptionOrNull(removeDesc) != null
        }

        mostra("Segunda-feira", "09:00–12:00")
        naoMostra("Editar horário", "Remover")
        assertTrue(
            "nenhum nó da árvore mesclada deve duplicar 'Editar horário' ou 'Remover'",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text == "Editar horário" || it.text == "Remover"
                }
            },
        )

        val editButton = nodeWithDescription(editDesc)
        val removeButton = nodeWithDescription(removeDesc)
        assertEquals(Role.Button, editButton.role())
        assertEquals(Role.Button, removeButton.role())
        assertTrue(editButton.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        assertTrue(removeButton.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        assertTrue(editButton.children.isEmpty())
        assertTrue(removeButton.children.isEmpty())

        assertEquals(listOf("Editar horário"), unmergedTextsInside(editButton))
        assertEquals(listOf("Remover"), unmergedTextsInside(removeButton))
        confereInteiro(rolarAteTextoVisivel("Editar horário"), "TeamSchedulePanel Editar horário")
        confereInteiro(rolarAteTextoVisivel("Remover"), "TeamSchedulePanel Remover")
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel bloqueios omite Remover bloqueio na arvore mesclada mas preserva botoes do AlertDialog`() {
        val db = openInMemoryDb()
        val professional = ProfessionalEntity("p1", "Lucas", active = true)
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveTimeBlock(
                TimeBlockEntity("tb1", professional.id, epoch(monday, 0), epoch(monday.plusDays(1), 0), "Feriado"),
            )
        }
        mostrar {
            ScreenColumn {
                TeamSchedulePanel(
                    db = db,
                    professionals = listOf(professional),
                    zone = zone,
                    busy = false,
                    execute = {},
                    initialProfessionalId = professional.id,
                )
            }
        }

        esperar("seção Folgas e bloqueios apareceu") { texts().any { it == "Folgas e bloqueios" } }
        clicar("Folgas e bloqueios")
        val removeBlockDesc = "Remover bloqueio de 24/03/2031, Dia inteiro"
        esperar("botão Remover bloqueio apareceu") { nodeWithDescriptionOrNull(removeBlockDesc) != null }

        mostra("24/03/2031", "Dia inteiro")
        naoMostra("Remover bloqueio")
        assertTrue(
            "nenhum nó da árvore mesclada deve duplicar 'Remover bloqueio'",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Remover bloqueio" }
            },
        )

        val removeBlockButton = nodeWithDescription(removeBlockDesc)
        assertEquals(Role.Button, removeBlockButton.role())
        assertTrue(removeBlockButton.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        assertTrue(removeBlockButton.children.isEmpty())
        assertEquals(listOf("Remover bloqueio"), unmergedTextsInside(removeBlockButton))
        confereInteiro(rolarAteTextoVisivel("Remover bloqueio"), "TeamSchedulePanel Remover bloqueio")

        tocar(removeBlockButton, removeBlockDesc)
        esperar("diálogo Confirmar remoção abriu") { texts().any { it == "Confirmar remoção" } }

        val confirmButton = clickableWithText("Remover")
        val dismissButton = clickableWithText("Cancelar")
        assertEquals(
            listOf("Remover"),
            confirmButton.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text },
        )
        assertEquals(
            listOf("Cancelar"),
            dismissButton.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text },
        )
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen FreeSlotRow lado a lado em 360dp 1_0x deduplica arvore mesclada e mantem clique`() {
        val db = openInMemoryDb()
        val navigated = mutableListOf<Destination>()
        mostrar(fontScale = 1.0f) {
            AgendaScreen(
                db = db,
                data = agendaComHorarioLivre(),
                host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        val freeSlotNode = assertFreeSlotDedup(onde = "FreeSlotRow 360dp 1.0x", esperarEmpilhado = false)
        tocar(freeSlotNode, "09:00, livre até 10:30, agendar")
        assertEquals(
            listOf<Destination>(Destination.NovoAgendamento(date = monday.toString(), time = "09:00", professionalId = "p1")),
            navigated,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `AgendaScreen FreeSlotRow empilhado em 320dp 2_0x deduplica arvore mesclada e mantem textos inteiros`() {
        val db = openInMemoryDb()
        mostrar(fontScale = 2.0f) {
            AgendaScreen(
                db = db,
                data = agendaComHorarioLivre(),
                host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }

        assertFreeSlotDedup(onde = "FreeSlotRow 320dp 2.0x", esperarEmpilhado = true)
    }
}
