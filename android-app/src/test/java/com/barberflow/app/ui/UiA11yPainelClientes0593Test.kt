package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.ConfirmacaoPilula
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Lote 0.5.93-ui-a11y-painel-clientes:
 * - Papéis semânticos Role.Button / Role.RadioButton e selectableGroup no painel de histórico e nas folhas de Clientes.
 * - HistoryFeedbackCard com altura mínima de 48 dp, Polite em sucesso e Assertive em erro.
 * - WaitingForBarberRow, ReminderItemCard, BookingPickerButton e BookingPickerDialog sem truncamento em 360dp @ 2.0x.
 * - ClienteLinha preserva corte em 1 linha com reticências em 1.0x e quebra sem limite acima de 1.0x quando a data desce.
 * - ExemploConversaDialog mantém avatar "S" ajustado e oculto do TalkBack.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class UiA11yPainelClientes0593Test : ClientesTelaHarness() {

    private val nomeLongo = "Ana Carolina Mendonça de Oliveira Albuquerque e Silva"

    private fun semearLembrete(clientName: String, inserirLembrete: Boolean): Pair<Long, Long> {
        assumeNotNearMidnight(zone)
        val inicio = LocalDateTime.of(LocalDate.now(zone).plusDays(2), LocalTime.of(15, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val vencimento = inicio - 1_800_000L
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            db.dao().saveClient(ClientEntity("c1", clientName, "34992220001"))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", inicio, inicio + 1_800_000L, "CONFIRMED"),
            )
            if (inserirLembrete) {
                db.dao().insertReminder(
                    ReminderEntity("r1", "a1", vencimento, "PENDING", "req-0593-r1", inicio),
                )
            }
        }
        return inicio to vencimento
    }

    private fun rolarParaOTopo() {
        val rolavel = roots().first().walk().firstOrNull {
            it.config.contains(SemanticsActions.ScrollBy) &&
                it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        } ?: return
        val atual = rolavel.config[SemanticsProperties.VerticalScrollAxisRange].value()
        if (atual > 1f) {
            rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, -atual)
            settle()
        }
    }

    private fun rolarAteVisivel(encontrar: () -> SemanticsNode?): SemanticsNode {
        val limiteBaixo = roots().first().boundsInRoot.bottom
        repeat(25) {
            val achado = encontrar()
            if (achado != null && achado.boundsInRoot.height > 0f &&
                achado.boundsInRoot.top >= 0f && achado.boundsInRoot.bottom <= limiteBaixo + 1f
            ) {
                return achado
            }
            val rolavel = roots().first().walk().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return checkNotNull(achado) { "item não encontrado e tela não rola" }
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return checkNotNull(achado) { "item não encontrado após rolar até o fim" }
            val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(180f * density, falta)) == true
            if (!rolou) return checkNotNull(achado) { "rolagem recusada" }
            settle()
        }
        return checkNotNull(encontrar()) { "item não encontrado após 25 rolagens" }
    }

    private fun clickableContaining(texto: String): SemanticsNode? =
        roots().first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
                }
        }

    private fun unmergedExact(texto: String): SemanticsNode? =
        allUnmergedNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto
        }

    private fun temGrupoDeChipsCom(label: String): Boolean =
        allNodes().any { node ->
            node.config.contains(SemanticsProperties.SelectableGroup) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    @Test
    fun `OperationsHistoryPanel exposes Role_Button Role_RadioButton selectableGroup and Polite feedback`() {
        semearLembrete("Ana Carolina Mendonça", inserirLembrete = true)
        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = db)
            }
        }
        esperar("Histórico carregou") { texts().contains("Feito") }

        tocar(rolarAteVisivel { clickableContaining("Feito") }, "Feito")
        esperar("feedback de sucesso apareceu") { texts().contains("Lembrete marcado como feito.") }
        rolarParaOTopo()

        val feedbackSucesso = clickableWithText("Lembrete marcado como feito.")
        assertEquals(Role.Button, feedbackSucesso.role())
        assertTrue("HistoryFeedbackCard sucesso precisa ter >= 48dp (${feedbackSucesso.heightDp()})", feedbackSucesso.heightDp() >= 47.5f)
        assertEquals(LiveRegionMode.Polite, feedbackSucesso.config.getOrNull(SemanticsProperties.LiveRegion))

        val picker = rolarAteVisivel { clickableContaining("Escolher horário") }
        assertEquals(Role.Button, picker.role())

        assertTrue("LeadTimeChipGrid (Column) precisa ter selectableGroup()", temGrupoDeChipsCom("30 min antes"))
        for (chip in listOf("15 min antes", "30 min antes", "1 hora antes", "1 dia antes", "Outro")) {
            val node = rolarAteVisivel { clickableContaining(chip) }
            assertEquals("chip '$chip' precisa expor Role.RadioButton", Role.RadioButton, node.role())
        }

        tocar(rolarAteVisivel { clickableContaining("Escolher horário") }, "Escolher horário")
        esperar("diálogo Escolher horário abriu") { texts().any { it.contains("às 15:00") } }
        assertTrue(
            "BookingPickerDialog precisa ter selectableGroup() na Column pai",
            roots().last().walk().any { node ->
                node.config.contains(SemanticsProperties.SelectableGroup) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("às 15:00") }
                    }
            },
        )
        val opcao = roots().last().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("às 15:00") }
                }
        }
        assertEquals(Role.RadioButton, opcao.role())
        assertTrue(opcao.config.contains(SemanticsProperties.Selected))
        clicar("Fechar")
    }

    @Test
    fun `LeadTimeChip preserves Role_RadioButton Selected and Disabled when hostBusy is true`() {
        semearLembrete("Ana Carolina Mendonça", inserirLembrete = true)
        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = db, hostBusy = true)
            }
        }
        esperar("Histórico carregou com hostBusy") { texts().contains("30 min antes") }
        val chip = rolarAteVisivel { clickableContaining("30 min antes") }
        assertEquals(Role.RadioButton, chip.role())
        assertFalse("chip deve ficar desabilitado quando hostBusy = true", chip.isEnabled())
        assertTrue("chip deve expor SemanticsProperties.Selected", chip.config.contains(SemanticsProperties.Selected))
    }

    @Test
    fun `HistoryFeedbackCard error exposes Role_Button minimum 48dp and Assertive liveRegion`() {
        val (inicio, vencimento) = semearLembrete("Ana Carolina Mendonça", inserirLembrete = false)
        val stale = ReminderEntity("r-stale", "a1", vencimento, "PENDING", "req-stale-0593", inicio)
        val displayRemindersFlow = MutableStateFlow(listOf(stale))
        val flows = HistoryDataFlows(
            appointments = { db.dao().appointments() },
            displayReminders = { displayRemindersFlow },
            auditEvents = { db.dao().auditEvents() },
            clients = { db.dao().clients() },
            settings = { db.dao().settings() },
        )

        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = db, dataFlows = flows)
            }
        }
        esperar("Histórico carregou com lembrete obsoleto") { texts().contains("Feito") }
        tocar(rolarAteVisivel { clickableContaining("Feito") }, "Feito")
        esperar("feedback de erro apareceu") { texts().contains("Esse lembrete já mudou de estado.") }
        rolarParaOTopo()

        val feedbackErro = clickableWithText("Esse lembrete já mudou de estado.")
        assertEquals(Role.Button, feedbackErro.role())
        assertTrue("HistoryFeedbackCard erro precisa ter >= 48dp (${feedbackErro.heightDp()})", feedbackErro.heightDp() >= 47.5f)
        assertEquals(LiveRegionMode.Assertive, feedbackErro.config.getOrNull(SemanticsProperties.LiveRegion))

        tocar(feedbackErro, "fechar erro")
        naoMostra("Esse lembrete já mudou de estado.")
    }

    @Test
    fun `ReminderItemCard BookingPickerDialog and BookingPickerButton do not truncate at 360dp 2_0x`() {
        semearLembrete(nomeLongo, inserirLembrete = true)
        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = db)
            }
        }
        esperar("Histórico carregou") { texts().contains(nomeLongo) }

        val nomeNoCartao = rolarAteVisivel { unmergedExact(nomeLongo) }
        confereInteiro(nomeNoCartao, "ReminderItemCard clientName 360dp 2.0x")
        assertTrue(
            "ReminderItemCard clientName deve quebrar em 3+ linhas sem limite (linhas=${layoutMedido(nomeNoCartao).lineCount})",
            layoutMedido(nomeNoCartao).lineCount >= 3,
        )

        rolarAteVisivel { clickableContaining("30 min antes") }
        assertTrue("LeadTimeChipGrid (FlowRow) precisa ter selectableGroup()", temGrupoDeChipsCom("30 min antes"))

        tocar(rolarAteVisivel { clickableContaining("Escolher horário") }, "Escolher horário")
        esperar("diálogo Escolher horário abriu") { texts().any { it.contains("às 15:00") } }

        assertEquals("esperava janela do diálogo aberta", 2, roots().size)
        val opcao = roots().last().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("às 15:00") }
                }
        }
        assertEquals(Role.RadioButton, opcao.role())
        assertEquals(false, opcao.config.getOrNull(SemanticsProperties.Selected))
        val nomeNoDialogo = allUnmergedNodes().last { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == nomeLongo &&
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
        }
        confereInteiro(nomeNoDialogo, "BookingPickerDialog clientName 360dp 2.0x")
        assertTrue(
            "BookingPickerDialog clientName deve quebrar em 3+ linhas (linhas=${layoutMedido(nomeNoDialogo).lineCount})",
            layoutMedido(nomeNoDialogo).lineCount >= 3,
        )

        tocar(opcao, "selecionar horário")
        esperar("horário escolhido exibido") { texts().contains("Horário escolhido") }
        val picker = rolarAteVisivel {
            roots().first().walk().firstOrNull { node ->
                node.role() == Role.Button &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Horário escolhido" }
                    }
            }
        }
        val resumo = allUnmergedNodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text?.contains(nomeLongo) == true &&
                node.boundsInRoot.center.let {
                    it.x in picker.boundsInRoot.left..picker.boundsInRoot.right &&
                        it.y in picker.boundsInRoot.top..picker.boundsInRoot.bottom
                }
        }
        confereInteiro(resumo, "BookingPickerButton summaryLabel 360dp 2.0x")
    }

    @Test
    fun `WaitingForBarberRow wraps name and askedAgo without truncation at 360dp 2_0x`() {
        val pessoa = cliente(nomeLongo, "(34) 99111-2222")
        val conv = conversa("w1", nomeLongo, pessoa, paused = false, pausedAt = 0L, lastSeenAt = at("09:00"))
        val sessao = ConversationSessionEntity(conv.conversationId, pessoa.id, "HUMAN", null, null, null, null, false, 0L, "k")
        semear(clientes = listOf(pessoa), conversas = listOf(conv), sessoes = listOf(sessao))

        abrirTela(escala = 2.0f)
        val askedAgoTexto = "Pediu para falar com alguém do salão"
        val noAskedAgo = rolarAteVisivel { unmergedExact(askedAgoTexto) }
        val noNome = allUnmergedNodes().filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == nomeLongo &&
                node.boundsInRoot.bottom <= noAskedAgo.boundsInRoot.top + 4f
        }.maxByOrNull { it.boundsInRoot.bottom }
        assertNotNull("esperava encontrar nome acima de '$askedAgoTexto' em WaitingForBarberRow", noNome)

        confereInteiro(noNome!!, "WaitingForBarberRow name 360dp 2.0x")
        assertTrue(
            "WaitingForBarberRow name deve quebrar em 3+ linhas (linhas=${layoutMedido(noNome).lineCount})",
            layoutMedido(noNome).lineCount >= 3,
        )
        confereInteiro(noAskedAgo, "WaitingForBarberRow askedAgo 360dp 2.0x")
    }

    @Test
    fun `ClienteDetalheSheet BotaoDetalhe exposes Role_Button`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno), horarios = listOf(horaDe(bruno.id, "10:00", "2026-12-03")))
        mostrar {
            ClienteDetalheSheet(
                detalhe = detalheDe("Bruno Lima"),
                candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco),
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }
        assertEquals(Role.Button, clickableWithText(ClientesTextos.BOTAO_DEVOLVER).role())
        assertEquals(Role.Button, clickableWithText(ClientesTextos.BOTAO_BLOQUEAR).role())
    }

    @Test
    fun `ConfirmacaoPilula Pilula buttons expose Role_Button`() {
        mostrar {
            ConfirmacaoPilula(
                titulo = "Bloquear Bruno?",
                mensagem = "O robô vai parar.",
                confirmar = ClientesTextos.BOTAO_BLOQUEAR,
                destrutiva = true,
                ocupado = false,
                onConfirmar = {},
                onCancelar = {},
            )
        }
        assertEquals(Role.Button, clickableWithText(ClientesTextos.CANCELAR).role())
        assertEquals(Role.Button, clickableWithText(ClientesTextos.BOTAO_BLOQUEAR).role())
    }

    @Test
    fun `RoboGeralCard ConfirmarDesligarDialogo BotaoPilula buttons expose Role_Button`() {
        mostrar {
            RoboGeralCard(
                estado = RoboGeralEstado.Ligado(atendendoAgora = 2),
                onLigar = {},
                onDesligar = {},
                onResolver = {},
            )
        }
        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        tocar(chave, "chave")
        mostra(ClientesTextos.DESLIGAR_TITULO, ClientesTextos.CANCELAR, ClientesTextos.DESLIGAR_CONFIRMAR)
        assertEquals(Role.Button, clickableWithText(ClientesTextos.CANCELAR).role())
        assertEquals(Role.Button, clickableWithText(ClientesTextos.DESLIGAR_CONFIRMAR).role())
    }

    @Test
    fun `EscolherClienteConteudo Confirmar button exposes Role_Button disabled and enabled`() {
        var escolhido by mutableStateOf<String?>(null)
        mostrar {
            EscolherClienteConteudo(
                titulo = "Escolher cliente",
                candidatos = listOf(bruno),
                escolhido = escolhido,
                ocupado = false,
                erro = null,
                onEscolher = { escolhido = it },
                onVoltar = {},
                onConfirmar = {},
            )
        }
        val confirmarAntes = clickableWithText(ClientesTextos.CONFIRMAR)
        assertEquals(Role.Button, confirmarAntes.role())
        assertFalse(confirmarAntes.isEnabled())

        val opcao = clickableWithText(bruno.name)
        assertEquals(Role.RadioButton, opcao.role())
        tocar(opcao, bruno.name)

        val confirmarDepois = clickableWithText(ClientesTextos.CONFIRMAR)
        assertEquals(Role.Button, confirmarDepois.role())
        assertTrue(confirmarDepois.isEnabled())
    }

    @Test
    fun `ClienteLinha keeps single line ellipsis at 1_0x when date fits beside name`() {
        val longo = ClienteLinhaModelo(
            chave = "c:longo",
            clientId = null,
            conversationIds = emptyList(),
            nome = "Distribuidora de Gelo e Bebidas do Triângulo Mineiro Ltda",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "DL",
            segundaLinha = "(34) 99258-6610",
            icone = null,
            terceiraLinha = null,
            data = "Veio 14 out",
            dataDeHoje = false,
        )
        mostrar(fontScale = 1.0f) { ClienteLinha(longo, onClick = {}) }
        val nome = unmergedTextInside(longo.nome, clickableWithText(longo.nome).boundsInRoot)
        val layout = layoutMedido(nome)
        assertEquals(1, layout.lineCount)
        assertTrue("em 1.0x com data ao lado mantém reticências", layout.isLineEllipsized(0))
    }

    @Test
    fun `ClienteLinha wraps long name without ellipsis at 2_0x when date drops below`() {
        val longo = ClienteLinhaModelo(
            chave = "c:longo",
            clientId = null,
            conversationIds = emptyList(),
            nome = "Distribuidora de Gelo e Bebidas do Triângulo Mineiro Ltda",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.RoboResponde,
            iniciais = "DL",
            segundaLinha = "(34) 99258-6610",
            icone = null,
            terceiraLinha = null,
            data = "Veio 14 out",
            dataDeHoje = false,
        )
        mostrar(fontScale = 2.0f) { ClienteLinha(longo, onClick = {}) }
        val nome = unmergedTextInside(longo.nome, clickableWithText(longo.nome).boundsInRoot)
        val layout = layoutMedido(nome)
        assertTrue("em 2.0x com data embaixo deve quebrar em 3+ linhas (linhas=${layout.lineCount})", layout.lineCount >= 3)
        assertFalse(layout.didOverflowHeight)
        assertTrue("em 2.0x não deve exibir reticências", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
        assertEquals(longo.nome.length, layout.getLineEnd(layout.lineCount - 1))
    }

    @Test
    fun `ExemploConversaDialog keeps avatar S hidden from TalkBack at 360dp 2_0x`() {
        mostrar(fontScale = 2.0f) {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        esperar("Exemplo de conversa abriu") { texts().any { it == "Exemplo de conversa" } }
        assertTrue("avatar decorativo 'S' não pode aparecer na árvore mesclada", texts().none { it == "S" })
        assertTrue(
            "avatar decorativo 'S' não pode aparecer na árvore sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "S" } ||
                    no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "S" }
            },
        )
        mostra("Seu cliente", "online")
    }

    @Test
    fun `ExemploConversaDialog style chips keep minimum 48dp touch height at 1_0x`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        esperar("Exemplo de conversa abriu") { texts().any { it == "Exemplo de conversa" } }
        // O modifier heightIn(min = 48.dp) alinha o contorno visual do FilterChip ao alvo mínimo de 48 dp.
        for (titulo in listOf("Padrão", "Formal", "Descontraído", "Curto e direto")) {
            val chip = clickableWithText(titulo)
            assertTrue("chip '$titulo' precisa ter altura >= 48dp (${chip.heightDp()})", chip.heightDp() >= 47.5f)
        }
    }
}
