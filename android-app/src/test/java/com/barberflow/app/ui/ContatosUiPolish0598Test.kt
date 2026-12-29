package com.barberflow.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.FabOuAvisoDesfazer
import com.barberflow.app.contatos.ContatosNegouDeVezTela
import com.barberflow.app.contatos.ContatosResultadoDialogo
import com.barberflow.app.contatos.ContatosResultadoTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.ConversaDoNovo
import com.barberflow.app.contatos.EfeitoDesfazer
import com.barberflow.app.contatos.LinhaImportacao
import com.barberflow.app.contatos.ReciboImportacao
import com.barberflow.app.contatos.ResultadoDesfazer
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate

/**
 * Polimento de UI de Contatos, AvisoDesfazer e Novo cliente (lote 0.5.98-contatos-ui-polish):
 * - ContatosResultadoTela: LinearProgressIndicator + liveRegion Polite ("Conferindo…" em previsao() e
 *   "Desfazendo…" em desfazer()), e rodapé rolável em screenHeightDp < 480 (paisagem 640x360).
 * - AvisoDesfazer + ClientesScreen: estiloSemPartirPalavra em w320dp @ 2.0x, .imePadding() e folga inferior dinâmica.
 * - ContatosNegouDeVezTela: estiloSemPartirPalavra no título "Libere nas configurações" em w320dp @ 2.0x.
 * - NovoAgendamentoScreen: readOnly = host.busy em newClientName e newClientPhone preservando o foco.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosUiPolish0598Test : ClientesScreenTestBase() {
    private val reciboExemplo = ReciboImportacao(
        listOf(
            LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU),
            LinhaImportacao.Bloqueado("Distribuidora Gelo", jaEstava = false),
        ),
    )

    private val efeitoExemplo = EfeitoDesfazer(
        saem = listOf("Carlos Mendes"),
        desbloqueados = listOf("Distribuidora Gelo"),
        continuamSemTelefone = emptyList(),
        ficamComoEstao = emptyList(),
        seguemBloqueados = emptyList(),
    )

    private fun aplicarInsetsNoDialogo(statusTopoDp: Int = 0, navBaseDp: Int = 0) {
        val decor = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, (statusTopoDp * density).toInt(), 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (navBaseDp * density).toInt()))
            .build()
        decor.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun campoPorRotulo(rotulo: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.contains(SemanticsProperties.EditableText) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        } ?: error("nenhum campo '$rotulo'; textos: ${texts()}")

    private fun rolarAteOFimNaJanelaDeCima() {
        repeat(20) {
            val rolavel = roots().last().walk().first {
                it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            }
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            // LazyColumn estima maxValue como value + 100f enquanto canScrollForward == true; usar falta trava em 50dp/passo.
            val passo = maxOf(128f * density, rolavel.size.height.toFloat())
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, passo)
            settle()
        }
    }

    private fun rolarAteBruno() {
        repeat(20) {
            val brunoVisivel = roots().asReversed().flatMap { it.walk().toList() }.any { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                        it == "Bruno Lima" || it.startsWith("Bruno Lima, ")
                    }
            }
            if (brunoVisivel) return
            val rolavel = roots().last().walk().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            val passo = maxOf(64f * density, rolavel.size.height * 0.6f)
            rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, passo)
            settle()
        }
    }

    @Test(timeout = 60_000)
    fun `ContatosResultadoTela shows LinearProgressIndicator with polite Conferindo and Desfazendo liveRegions`() {
        val portaoPrevisao = CompletableDeferred<Unit>()
        val portaoDesfazer = CompletableDeferred<Unit>()
        mostrar {
            ContatosResultadoTela(
                recibo = reciboExemplo,
                previsao = {
                    portaoPrevisao.await()
                    efeitoExemplo
                },
                desfazer = {
                    portaoDesfazer.await()
                    ResultadoDesfazer.Desfeito(efeitoExemplo)
                },
                onVerClientes = {},
                onFechar = {},
            )
        }

        assertNull(nodeWithDescriptionOrNull(ContatosTextos.CONFERINDO_DESFAZER))
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.DESFAZENDO))

        clicar(ContatosTextos.DESFAZER_IMPORTACAO)
        val barraPrevisao = nodeWithDescription(ContatosTextos.CONFERINDO_DESFAZER)
        assertNotNull(barraPrevisao.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals(LiveRegionMode.Polite, barraPrevisao.config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.DESFAZENDO))

        portaoPrevisao.complete(Unit)
        settle()
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.CONFERINDO_DESFAZER))
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.DESFAZENDO))
        mostra(ContatosTextos.DESFAZER_TITULO)

        clicar(ContatosTextos.DESFAZER)
        val barraDesfazer = nodeWithDescription(ContatosTextos.DESFAZENDO)
        assertNotNull(barraDesfazer.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals(LiveRegionMode.Polite, barraDesfazer.config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.CONFERINDO_DESFAZER))

        portaoDesfazer.complete(Unit)
        settle()
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.CONFERINDO_DESFAZER))
        assertNull(nodeWithDescriptionOrNull(ContatosTextos.DESFAZENDO))
        mostra(ContatosTextos.DESFEITO_TITULO)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `ContatosResultadoDialogo in landscape 640x360 at 2_0x scrolls footer without crushing LazyColumn`() {
        var viuClientes = 0
        mostrar(fontScale = 2.0f) {
            ContatosResultadoDialogo(
                recibo = reciboExemplo,
                previsao = { efeitoExemplo },
                desfazer = { ResultadoDesfazer.Desfeito(efeitoExemplo) },
                onVerClientes = { viuClientes++ },
                onFechar = {},
            )
        }
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48)

        val janela = roots().last().boundsInRoot
        val areaRolavel = roots().last().walk().first {
            it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }.boundsInRoot
        assertTrue(
            "LazyColumn não pode ser esmagada pelo rodapé em paisagem 2x (veio ${areaRolavel.height / density} dp)",
            areaRolavel.height / density >= 180f,
        )
        mostra(ContatosTextos.RESULTADO_TITULO)

        rolarAteOFimNaJanelaDeCima()
        val baseUtil = janela.bottom - 48f * density
        val verClientes = clickableWithText(ContatosTextos.VER_CLIENTES)
        val desfazer = clickableWithText(ContatosTextos.DESFAZER_IMPORTACAO)
        assertTrue("Ver clientes precisa caber acima da barra: ${verClientes.boundsInRoot}", verClientes.boundsInRoot.bottom <= baseUtil + 0.5f)
        assertTrue("Desfazer esta importação precisa caber acima da barra: ${desfazer.boundsInRoot}", desfazer.boundsInRoot.bottom <= baseUtil + 0.5f)
        assertTrue(verClientes.heightDp() >= 47.5f)
        assertTrue(desfazer.heightDp() >= 47.5f)

        tocar(verClientes, ContatosTextos.VER_CLIENTES)
        assertEquals(1, viuClientes)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `AvisoDesfazer in w320dp at 2_0x keeps bloqueado whole on one line without splitting word`() {
        mostrar(fontScale = 2.0f) {
            FabOuAvisoDesfazer(
                aviso = "Bruno Lima bloqueado.",
                onDesfazer = {},
                onSumir = {},
                fab = {},
                modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                esperar = {},
            )
        }
        val msgNo = textoSolto("Bruno Lima bloqueado.")
        confereInteiro(msgNo, "AvisoDesfazer 320dp 2x")

        val botao = clickableWithText("Desfazer")
        val tela = roots().first().boundsInRoot
        assertTrue("Desfazer cabe na tela: ${botao.boundsInRoot} em $tela", botao.boundsInRoot.right <= tela.right + 0.5f)
        assertTrue(botao.heightDp() >= 48f && botao.widthDp() >= 48f)
        assertTrue(
            "mensagem não invade o botão Desfazer: ${msgNo.boundsInRoot} x ${botao.boundsInRoot}",
            msgNo.boundsInRoot.right <= botao.boundsInRoot.left + 1f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `ClientesScreen moves FabOuAvisoDesfazer above keyboard with imePadding`() {
        semearElenco()
        abrirTela(escala = 2.0f)
        rolarAteBruno()
        bloquearBruno()

        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        settle()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (280f * density).toInt()))
            .build()
        activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()

        val janela = roots().first().boundsInRoot
        val topoDoTeclado = janela.bottom - 280f * density
        val botaoDesfazer = clickableWithText("Desfazer").boundsInRoot
        assertTrue(
            "faixa Desfazer precisa subir acima do teclado: $botaoDesfazer (teclado em $topoDoTeclado)",
            botaoDesfazer.bottom <= topoDoTeclado + 0.5f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `ClientesScreen scrolls last client completely above tall AvisoDesfazer in w320dp at 2_0x`() {
        semearElenco()
        val extras = listOf("Clara Mendes", "Daniel Souza", "Eduardo Rocha", "Fernanda Lima", "Zulmira Costa")
            .map { cliente(it, "(34) 99111-0000") }
        semear(clientes = extras)
        abrirTela(escala = 2.0f)
        rolarAteBruno()
        bloquearBruno()

        rolarAteOFimNaJanelaDeCima()
        val ultimoCard = linhaWithNome("Zulmira Costa").boundsInRoot
        val topoDoSurface = nodeWithText("Bruno Lima bloqueado.").boundsInRoot.top - 16f * density
        assertTrue(
            "último cliente ($ultimoCard) não pode ficar coberto pela faixa Desfazer (topo=$topoDoSurface)",
            ultimoCard.bottom <= topoDoSurface + 1f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `ContatosNegouDeVezTela in w320dp at 2_0x keeps Libere nas configuracoes without splitting word`() {
        mostrar(fontScale = 2.0f) {
            ContatosNegouDeVezTela(
                onAbrirConfiguracoes = {},
                onAgoraNao = {},
                onVoltar = {},
            )
        }
        confereInteiro(textoSolto(ContatosTextos.DE_VEZ_TITULO), "ContatosNegouDeVezTela 320dp 2x")
        assertNotNull(nodeWithText(ContatosTextos.DE_VEZ_TITULO).config.getOrNull(SemanticsProperties.Heading))
    }

    @Test
    fun `NovoAgendamentoScreen newClientName and newClientPhone use readOnly during host busy and keep focus`() {
        val dia = LocalDate.of(2026, 12, 20)
        agendaNowEpochMs = { agora }
        try {
            val pro = ProfessionalEntity("p1", "Rafael", active = true)
            val svc = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
            val link = ProfessionalServiceEntity("p1", "s1")
            val hora = WorkingHoursEntity("w1", "p1", dia.dayOfWeek.value, 9 * 60, 18 * 60)
            runBlocking {
                db.dao().saveProfessional(pro)
                db.dao().saveService(svc)
                db.dao().saveProfessionalService(link)
                db.dao().saveWorkingHours(hora)
            }
            val data = fakeAppData(zone = zone).copy(
                professionals = listOf(pro),
                services = listOf(svc),
                professionalServices = listOf(link),
                workingHours = listOf(hora),
                professionalServicesLoaded = true,
            )
            mostrar {
                NovoAgendamentoScreen(
                    db = db,
                    data = data,
                    host = hostAgora(),
                    args = Destination.NovoAgendamento(date = dia.toString()),
                    onBack = {},
                )
            }
            esperar("botão Cadastrar novo cliente visível") { texts().contains("Cadastrar novo cliente") }
            clicar("Cadastrar novo cliente")
            esperar("diálogo Novo cliente abriu") { texts().contains("Nome do cliente") }

            val nomeAntes = campoPorRotulo("Nome do cliente")
            val foco = nomeAntes.config.getOrNull(SemanticsActions.RequestFocus)?.action
                ?: nomeAntes.config.getOrNull(SemanticsActions.OnClick)?.action
                ?: error("campo Nome do cliente sem foco")
            check(foco.invoke()) { "campo Nome do cliente recusou o foco" }
            settle()
            check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Carla")))
            check(campoPorRotulo("Telefone").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("(34) 99123-4567")))
            settle()
            assertEquals(true, campoPorRotulo("Nome do cliente").config.getOrNull(SemanticsProperties.Focused))

            ocupado = true
            settle()
            val nomeOcupado = campoPorRotulo("Nome do cliente")
            val telOcupado = campoPorRotulo("Telefone")
            assertFalse("Nome do cliente não pode ficar Disabled", nomeOcupado.config.contains(SemanticsProperties.Disabled))
            assertFalse("Telefone não pode ficar Disabled", telOcupado.config.contains(SemanticsProperties.Disabled))
            assertFalse("Nome do cliente não aceita SetText enquanto ocupado", nomeOcupado.config.contains(SemanticsActions.SetText))
            assertFalse("Telefone não aceita SetText enquanto ocupado", telOcupado.config.contains(SemanticsActions.SetText))
            assertEquals(true, nomeOcupado.config.getOrNull(SemanticsProperties.Focused))

            ocupado = false
            settle()
            assertEquals("foco preservado após falha/fim de busy", true, campoPorRotulo("Nome do cliente").config.getOrNull(SemanticsProperties.Focused))
            assertTrue(campoPorRotulo("Nome do cliente").config.contains(SemanticsActions.SetText))
            assertTrue(campoPorRotulo("Telefone").config.contains(SemanticsActions.SetText))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
