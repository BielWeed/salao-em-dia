package com.barberflow.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.ConversaIcone
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de deduplicação TalkBack do lote 05108-talkback-avatar-summary:
 * - Avatar em ClienteLinha remove iniciais decorativas da árvore mesclada em 1,0x e 2,0x preservando
 *   textoSolto na árvore sem mesclar e o contentDescription da linha.
 * - SummaryDarkCard no ramo empilhado (w320dp @ 2,0x) remove rótulos e "—" da árvore mesclada
 *   durante carregamento (sem duplicar o contentDescription) e restaura os textos mesclados ao carregar.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TalkBackAvatarSummaryDedup05108Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2026, 12, 26)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var openedDb: AppDatabase? = null

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        openedDb?.close()
        openedDb = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun hostIdle(): ScreenHost = ScreenHost(
        busy = false,
        execute = {},
        navigate = {},
        onOpenAppointment = {},
    )

    private fun appDataComAgendamento(
        appointmentsLoaded: Boolean,
        servicesLoaded: Boolean,
    ): AppData {
        val inicio = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val fim = inicio + 30 * 60_000L
        return AppData(
            services = listOf(ServiceEntity("s1", "Corte", 30, 5_000L)),
            professionals = listOf(ProfessionalEntity("p1", "Rafael")),
            clients = listOf(ClientEntity("c1", "Bruno Lima", "34991234567")),
            appointments = listOf(AppointmentEntity("a1", "c1", "p1", "s1", inicio, fim, "CONFIRMED")),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            appointmentsLoaded = appointmentsLoaded,
            servicesLoaded = servicesLoaded,
        )
    }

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

    @Test(timeout = 30_000)
    fun `cliente linha omite sigla BL da arvore mesclada em 1_0x e 2_0x preservando textoSolto e contentDescription`() {
        val bruno = ClienteLinhaModelo(
            chave = "c:bruno",
            clientId = "c1",
            conversationIds = emptyList(),
            nome = "Bruno Lima",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "BL",
            segundaLinha = "Com você · volta 09:58",
            icone = ConversaIcone.RELOGIO,
            terceiraLinha = null,
            data = "Veio 3 dez",
            dataDeHoje = false,
        )
        val expectedDesc = "Bruno Lima, Com você · volta 09:58, Veio 3 dez"

        for (escala in listOf(1.0f, 2.0f)) {
            mostrar(fontScale = escala) {
                Column(Modifier.padding(horizontal = 24.dp).fillMaxWidth()) {
                    ClienteLinha(linha = bruno, onClick = {})
                }
            }

            naoMostra("BL")
            assertTrue(
                "nenhum nó da árvore mesclada deve expor a sigla 'BL' em ${escala}x",
                allNodes().none { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "BL" }
                },
            )

            val blUnmerged = textoSolto("BL")
            confereInteiro(blUnmerged, "ClienteLinha Avatar BL ${escala}x")
            confereInteiro(textoSolto("Bruno Lima"), "ClienteLinha nome ${escala}x")
            confereInteiro(textoSolto("Com você · volta 09:58"), "ClienteLinha selo ${escala}x")
            confereInteiro(textoSolto("Veio 3 dez"), "ClienteLinha data ${escala}x")

            val row = nodeWithDescription(expectedDesc)
            val rowTexts = row.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            assertEquals(Role.Button, row.role())
            assertEquals(
                listOf(expectedDesc),
                row.config.getOrNull(SemanticsProperties.ContentDescription),
            )
            assertTrue(
                "linha mesclada não deve duplicar Text em ${escala}x; textos=$rowTexts",
                rowTexts.isEmpty(),
            )
            assertTrue(
                "linha mesclada não deve expor filhos em ${escala}x",
                row.children.isEmpty(),
            )
            assertTrue(
                "nenhum nó da árvore mesclada deve expor nome, selo ou data em ${escala}x",
                allNodes().none { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        it.text in setOf("Bruno Lima", "Com você · volta 09:58", "Veio 3 dez")
                    }
                },
            )
            assertTrue("linha deve continuar tocável em ${escala}x", row.config.contains(SemanticsActions.OnClick))

            fechaHarness()
        }
    }

    @Test(timeout = 30_000)
    fun `cliente linha sem iniciais mantem icone sem texto extra e preserva contentDescription em 1_0x e 2_0x`() {
        val estranho = ClienteLinhaModelo(
            chave = "c:estranho",
            clientId = null,
            conversationIds = emptyList(),
            nome = "+55 34 99877-1203",
            naoECliente = true,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = null,
            segundaLinha = "Escreveu há 5 min · não é cliente",
            icone = null,
            terceiraLinha = null,
            data = "09:05",
            dataDeHoje = false,
        )
        val expectedDesc = "+55 34 99877-1203, Escreveu há 5 min · não é cliente, 09:05"

        for (escala in listOf(1.0f, 2.0f)) {
            mostrar(fontScale = escala) {
                Column(Modifier.padding(horizontal = 24.dp).fillMaxWidth()) {
                    ClienteLinha(linha = estranho, onClick = {})
                }
            }

            val row = nodeWithDescription(expectedDesc)
            assertEquals(Role.Button, row.role())
            assertEquals(
                listOf(expectedDesc),
                row.config.getOrNull(SemanticsProperties.ContentDescription),
            )
            assertTrue(
                "linha sem iniciais não deve duplicar Text em ${escala}x",
                row.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue(
                "linha sem iniciais não deve expor filhos em ${escala}x",
                row.children.isEmpty(),
            )
            assertTrue("linha sem iniciais deve continuar tocável em ${escala}x", row.config.contains(SemanticsActions.OnClick))
            val caixa = row.boundsInRoot
            val unmergedTexts = allUnmergedNodes().filter { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().isNotEmpty() &&
                    node.boundsInRoot.center.let { it.x in caixa.left..caixa.right && it.y in caixa.top..caixa.bottom }
            }.flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
            assertEquals(
                setOf("+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "09:05"),
                unmergedTexts.toSet(),
            )

            fechaHarness()
        }
    }

    @Test(timeout = 30_000)
    fun `cliente linha com terceira linha deduplica talkback em 1_0x e 2_0x mantendo textos em allUnmergedNodes`() {
        val felipe = ClienteLinhaModelo(
            chave = "c:felipe",
            clientId = "c2",
            conversationIds = emptyList(),
            nome = "Felipe Ramos",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "FR",
            segundaLinha = "Pediu atendimento",
            icone = ConversaIcone.MAO,
            terceiraLinha = "Volta sozinho às 10:06",
            data = "09:06",
            dataDeHoje = false,
        )

        for (escala in listOf(1.0f, 2.0f)) {
            mostrar(fontScale = escala) {
                Column(Modifier.padding(horizontal = 24.dp).fillMaxWidth()) {
                    ClienteLinha(linha = felipe, onClick = {})
                }
            }

            val dataEsperada = if (escala >= 2.0f) "Última mensagem às 09:06" else "09:06"
            val expectedDesc = "Felipe Ramos, Pediu atendimento, Volta sozinho às 10:06, $dataEsperada"

            val row = nodeWithDescription(expectedDesc)
            assertEquals(Role.Button, row.role())
            assertEquals(
                listOf(expectedDesc),
                row.config.getOrNull(SemanticsProperties.ContentDescription),
            )
            assertTrue(
                "Row mesclado não deve expor Text em ${escala}x",
                row.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue(
                "Row mesclado não deve expor filhos em ${escala}x",
                row.children.isEmpty(),
            )
            assertTrue(
                "linha com terceira linha deve continuar tocável em ${escala}x",
                row.config.contains(SemanticsActions.OnClick),
            )

            naoMostra("FR", "Felipe Ramos", "Pediu atendimento", "Volta sozinho às 10:06", dataEsperada)
            for (texto in listOf("FR", "Felipe Ramos", "Pediu atendimento", "Volta sozinho às 10:06", dataEsperada)) {
                confereInteiro(textoSolto(texto), "ClienteLinha terceira linha '$texto' ${escala}x")
            }

            fechaHarness()
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `summary dark card empilhado em w320dp 2_0x nao duplica textos ao carregar e restaura ao carregar`() {
        val db = openInMemoryDb()
        var dataState by mutableStateOf(appDataComAgendamento(appointmentsLoaded = false, servicesLoaded = false))

        mostrar(fontScale = 2.0f) {
            HojeScreen(db = db, data = dataState, host = hostIdle())
        }

        rolarAteTextoVisivel("Carregando…")

        val atendimentosLoadingUnmerged = textoSolto("ATENDIMENTOS")
        val previstoLoadingUnmerged = textoSolto("PREVISTO NO DIA")
        assertTrue(
            "em w320dp 2.0x PREVISTO NO DIA deve empilhar abaixo de ATENDIMENTOS (ramo else): atendimentos=${atendimentosLoadingUnmerged.boundsInRoot}, previsto=${previstoLoadingUnmerged.boundsInRoot}",
            previstoLoadingUnmerged.boundsInRoot.top >= atendimentosLoadingUnmerged.boundsInRoot.bottom - 1f,
        )
        assertEquals(
            "os dois travessões '—' devem continuar na árvore sem mesclar durante o carregamento",
            2,
            allUnmergedNodes().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "—"
            },
        )

        mostra("Carregando…")
        naoMostra("ATENDIMENTOS", "PREVISTO NO DIA", "—")
        val loadingAtendimentos = nodeWithDescription("ATENDIMENTOS, Carregando")
        val loadingPrevisto = nodeWithDescription("PREVISTO NO DIA, Carregando")
        assertTrue(
            "ATENDIMENTOS empilhado em carregamento não deve duplicar Text na árvore mesclada; textos=${loadingAtendimentos.config.getOrNull(SemanticsProperties.Text)}",
            loadingAtendimentos.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "ATENDIMENTOS empilhado em carregamento não deve expor filhos na árvore mesclada",
            loadingAtendimentos.children.isEmpty(),
        )
        assertTrue(
            "PREVISTO NO DIA empilhado em carregamento não deve duplicar Text na árvore mesclada; textos=${loadingPrevisto.config.getOrNull(SemanticsProperties.Text)}",
            loadingPrevisto.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "PREVISTO NO DIA empilhado em carregamento não deve expor filhos na árvore mesclada",
            loadingPrevisto.children.isEmpty(),
        )

        // Fase parcial: agendamentos carregados, serviços ainda carregando.
        dataState = dataState.copy(appointmentsLoaded = true, servicesLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()
        rolarAteTextoVisivel("PREVISTO NO DIA")

        mostra("ATENDIMENTOS", "1")
        naoMostra("PREVISTO NO DIA", "—", "Carregando…")
        assertFalse(descriptions().any { it == "ATENDIMENTOS, Carregando" })
        val partialPrevisto = nodeWithDescription("PREVISTO NO DIA, Carregando")
        assertTrue(
            "PREVISTO NO DIA ainda carregando não deve duplicar Text na árvore mesclada",
            partialPrevisto.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertEquals(
            "apenas o placeholder '—' de PREVISTO NO DIA deve permanecer na árvore sem mesclar",
            1,
            allUnmergedNodes().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "—"
            },
        )

        // Fase carregada: ambos os blocos restauram rótulo e valor na árvore mesclada sem contentDescription de carregamento.
        dataState = dataState.copy(appointmentsLoaded = true, servicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        rolarAteTextoVisivel("PREVISTO NO DIA")

        mostra("ATENDIMENTOS", "1", "PREVISTO NO DIA", "R$ 50", "1 pela frente")
        naoMostra("—", "Carregando…")
        assertFalse(descriptions().any { it == "ATENDIMENTOS, Carregando" })
        assertFalse(descriptions().any { it == "PREVISTO NO DIA, Carregando" })
        assertTrue(
            "ATENDIMENTOS e contagem devem voltar mesclados no mesmo nó após carregar",
            allNodes().any { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                "ATENDIMENTOS" in list && "1" in list
            },
        )
        assertTrue(
            "PREVISTO NO DIA e valor devem voltar mesclados no mesmo nó após carregar",
            allNodes().any { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                "PREVISTO NO DIA" in list && "R$ 50" in list
            },
        )
        val atendimentosLoadedUnmerged = textoSolto("ATENDIMENTOS")
        val previstoLoadedUnmerged = textoSolto("PREVISTO NO DIA")
        assertTrue(
            "carregado em w320dp 2.0x PREVISTO NO DIA continua empilhado abaixo de ATENDIMENTOS: atendimentos=${atendimentosLoadedUnmerged.boundsInRoot}, previsto=${previstoLoadedUnmerged.boundsInRoot}",
            previstoLoadedUnmerged.boundsInRoot.top >= atendimentosLoadedUnmerged.boundsInRoot.bottom - 1f,
        )
    }
}
