package com.barberflow.app.ui

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.ConversaIcone
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Regressões de layout em tela estreita (320dp) com fonte 2,0x e restrições de altura do lote 05101-ui-2x-320dp:
 * - AoLadoOuEmbaixo respeita minHeight e maxHeight quando empilha o lateral embaixo (com e sem recuo).
 * - ClienteLinha Selo exibe "2 conversas neste cliente" inteiro sem truncar em 320dp @ 2,0x.
 * - UpcomingSectionHeader em HojeScreen empilha "Ver agenda" sem partir "agenda", preservando heading e 48dp.
 * - AgendaModeSelector e FreeSlotRow em AgendaScreen não truncam nem partem palavras em 320dp @ 2,0x.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
class Ui2x320dp05101Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 3, 24)
    private val fakeNow: Long = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var openedDb: AppDatabase? = null

    @Before
    fun preparaEstado() {
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { fakeNow }
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaEstado() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        openedDb?.close()
        openedDb = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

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
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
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

    @Test(timeout = 30_000)
    fun `AoLadoOuEmbaixo respeita minHeight quando empilha embaixo sem e com recuo`() {
        var medidoSemRecuo = -1
        var sizeSemRecuo = -1
        var lateralTopSemRecuo = -1f

        var medidoComRecuo = -1
        var sizeComRecuo = -1
        var lateralTopComRecuo = -1f

        mostrar {
            val localDensity = LocalDensity.current.density
            val larguraPx = (100f * localDensity).roundToInt()
            val minPx = (64f * localDensity).roundToInt()

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 14.dp)) },
                        lateral = {
                            Box(
                                Modifier
                                    .size(50.dp, 12.dp)
                                    .onGloballyPositioned { lateralTopSemRecuo = it.positionInParent().y },
                            )
                        },
                        modifier = Modifier.onSizeChanged { sizeSemRecuo = it.height },
                        recuoEmbaixo = 0.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = Constraints.Infinity),
                )
                medidoSemRecuo = p.measuredHeight
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 14.dp)) },
                        lateral = {
                            Box(
                                Modifier
                                    .size(50.dp, 12.dp)
                                    .onGloballyPositioned { lateralTopComRecuo = it.positionInParent().y },
                            )
                        },
                        modifier = Modifier.onSizeChanged { sizeComRecuo = it.height },
                        recuoEmbaixo = 16.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = Constraints.Infinity),
                )
                medidoComRecuo = p.measuredHeight
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }
        }

        val minEsperadoPx = (64f * density).roundToInt()
        val principalAlturaPx = (14f * density).roundToInt()
        assertTrue("lateral sem recuo precisa empilhar embaixo (top=$lateralTopSemRecuo)", lateralTopSemRecuo >= principalAlturaPx - 1f)
        assertTrue("lateral com recuo precisa empilhar embaixo (top=$lateralTopComRecuo)", lateralTopComRecuo >= principalAlturaPx - 1f)
        assertEquals(minEsperadoPx, medidoSemRecuo)
        assertEquals(minEsperadoPx, sizeSemRecuo)
        assertEquals(minEsperadoPx, medidoComRecuo)
        assertEquals(minEsperadoPx, sizeComRecuo)
    }

    @Test(timeout = 30_000)
    fun `AoLadoOuEmbaixo respeita maxHeight quando empilha embaixo sem e com recuo`() {
        var medidoSemRecuo = -1
        var sizeSemRecuo = -1
        var lateralTopSemRecuo = -1f

        var medidoComRecuo = -1
        var sizeComRecuo = -1
        var lateralTopComRecuo = -1f

        mostrar {
            val localDensity = LocalDensity.current.density
            val larguraPx = (100f * localDensity).roundToInt()
            val minPx = (20f * localDensity).roundToInt()
            val maxPx = (48f * localDensity).roundToInt()

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 40.dp)) },
                        lateral = {
                            Box(
                                Modifier
                                    .size(50.dp, 40.dp)
                                    .onGloballyPositioned { lateralTopSemRecuo = it.positionInParent().y },
                            )
                        },
                        modifier = Modifier.onSizeChanged { sizeSemRecuo = it.height },
                        recuoEmbaixo = 0.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = maxPx),
                )
                medidoSemRecuo = p.measuredHeight
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 40.dp)) },
                        lateral = {
                            Box(
                                Modifier
                                    .size(50.dp, 40.dp)
                                    .onGloballyPositioned { lateralTopComRecuo = it.positionInParent().y },
                            )
                        },
                        modifier = Modifier.onSizeChanged { sizeComRecuo = it.height },
                        recuoEmbaixo = 16.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = maxPx),
                )
                medidoComRecuo = p.measuredHeight
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }
        }

        val maxEsperadoPx = (48f * density).roundToInt()
        val principalAlturaPx = (40f * density).roundToInt()
        assertTrue("lateral sem recuo precisa empilhar embaixo (top=$lateralTopSemRecuo)", lateralTopSemRecuo >= principalAlturaPx - 1f)
        assertTrue("lateral com recuo precisa empilhar embaixo (top=$lateralTopComRecuo)", lateralTopComRecuo >= principalAlturaPx - 1f)
        assertEquals(maxEsperadoPx, medidoSemRecuo)
        assertEquals(maxEsperadoPx, sizeSemRecuo)
        assertEquals(maxEsperadoPx, medidoComRecuo)
        assertEquals(maxEsperadoPx, sizeComRecuo)
    }

    @Test(timeout = 30_000)
    fun `ClienteLinha Selo exibe 2 conversas neste cliente sem truncar em 320dp fontScale 2_0f`() {
        val marcos = ClienteLinhaModelo(
            chave = "c:marcos",
            clientId = null,
            conversationIds = emptyList(),
            nome = "Marcos Silva",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "MS",
            segundaLinha = "2 conversas neste cliente",
            icone = ConversaIcone.BALOES,
            terceiraLinha = "Resolva em Corrigir",
            data = "Ontem",
            dataDeHoje = false,
        )

        mostrar(fontScale = 2.0f) {
            Surface(
                modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column {
                    ClienteLinha(linha = marcos, onClick = {})
                }
            }
        }

        val caixa = clickableWithText("Marcos Silva").boundsInRoot
        val selo = unmergedTextInside("2 conversas neste cliente", caixa)
        confereInteiro(selo, "ClienteLinha Selo 320dp 2.0x")
        val seloBounds = selo.boundsInRoot
        assertTrue(
            "selo precisa ficar inteiro dentro da linha: selo=$seloBounds, caixa=$caixa",
            seloBounds.left >= caixa.left &&
                seloBounds.right <= caixa.right &&
                seloBounds.top >= caixa.top &&
                seloBounds.bottom <= caixa.bottom,
        )
    }

    @Test(timeout = 30_000)
    fun `UpcomingSectionHeader em HojeScreen nao parte agenda e preserva heading e 48dp em 320dp fontScale 2_0f`() {
        val db = openInMemoryDb()
        val destinos = mutableListOf<Destination>()
        val host = ScreenHost(
            busy = false,
            execute = {},
            navigate = { destinos += it },
            onOpenAppointment = {},
        )

        mostrar(fontScale = 2.0f) {
            HojeScreen(db = db, data = fakeAppData(zone = zone), host = host)
        }

        rolarAteTextoVisivel("Ver agenda")
        val proximos = textoSolto("Próximos")
        val verAgendaTexto = textoSolto("Ver agenda")
        val verAgendaBotao = clickableWithText("Ver agenda")

        assertTrue(
            "'Próximos' precisa manter SemanticsProperties.Heading",
            proximos.config.contains(SemanticsProperties.Heading),
        )
        confereInteiro(proximos, "UpcomingSectionHeader Próximos 320dp 2.0x")
        confereInteiro(verAgendaTexto, "UpcomingSectionHeader Ver agenda 320dp 2.0x")
        assertEquals(Role.Button, verAgendaBotao.role())
        assertTrue("botão 'Ver agenda' precisa ter altura >= 48dp", verAgendaBotao.heightDp() >= 47.5f)
        assertTrue("botão 'Ver agenda' precisa ter largura >= 48dp", verAgendaBotao.widthDp() >= 47.5f)
        assertTrue(
            "em 320dp 2.0x 'Ver agenda' deve empilhar abaixo de 'Próximos' (proximos=${proximos.boundsInRoot}, btn=${verAgendaBotao.boundsInRoot})",
            verAgendaBotao.boundsInRoot.top >= proximos.boundsInRoot.bottom - 1f,
        )

        tocar(verAgendaBotao, "Ver agenda")
        assertTrue("clicar 'Ver agenda' precisa abrir aba Agenda; destinos=$destinos", Destination.Tab(MainTab.AGENDA) in destinos)
    }

    @Test(timeout = 30_000)
    fun `AgendaModeSelector e FreeSlotRow nao truncam nem partem palavras em 320dp fontScale 2_0f`() {
        val db = openInMemoryDb()
        val agendaData = AppData(
            services = listOf(ServiceEntity("s1", "Corte", 30, 4_500L)),
            professionals = listOf(ProfessionalEntity("p1", "Lucas")),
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
        val host = ScreenHost(
            busy = false,
            execute = {},
            navigate = {},
            onOpenAppointment = {},
        )

        mostrar(fontScale = 2.0f) {
            AgendaScreen(db = db, data = agendaData, host = host)
        }

        val dia = textoSolto("Dia")
        val semana = textoSolto("Semana")
        confereInteiro(dia, "AgendaModeSelector Dia 320dp 2.0x")
        confereInteiro(semana, "AgendaModeSelector Semana 320dp 2.0x")
        assertEquals(1, layoutMedido(dia).lineCount)
        assertEquals(1, layoutMedido(semana).lineCount)

        rolarAteTextoVisivel("+ Agendar")
        val freeLabel = textoSolto("Livre até 10:30")
        val agendarLabel = textoSolto("+ Agendar")
        confereInteiro(freeLabel, "FreeSlotRow Livre ate 10:30 320dp 2.0x")
        confereInteiro(agendarLabel, "FreeSlotRow + Agendar 320dp 2.0x")
        assertTrue(
            "em 320dp 2.0x '+ Agendar' deve empilhar abaixo de 'Livre até 10:30' (free=${freeLabel.boundsInRoot}, agendar=${agendarLabel.boundsInRoot})",
            agendarLabel.boundsInRoot.top >= freeLabel.boundsInRoot.bottom - 1f,
        )
    }
}
