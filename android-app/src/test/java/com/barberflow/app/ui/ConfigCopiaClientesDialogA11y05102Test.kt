package com.barberflow.app.ui

import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.ConfirmacaoPilula
import com.barberflow.app.contatos.ConfirmacaoDialogo
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.instalacao.FuncionamentoPanel
import com.barberflow.app.instalacao.TimezoneChangeImpact
import com.barberflow.app.instalacao.timezoneChangeConfirmationMessage
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Acessibilidade e legibilidade em tela estreita (w320dp) com fonte 1,0x e 2,0x para os diálogos do lote
 * `05102-alertdialog-lote-b`:
 * - [ConfirmacaoPilula] (Clientes)
 * - [CopiaPanel] (Restaurar cópia e Apagar todos os dados)
 * - [FuncionamentoPanel] (Trocar o fuso?)
 * - [OperationsHistoryPanel] (Cancelar este lembrete? e BookingPickerDialog)
 * - [ConfirmacaoDialogo] (ContatosListaTela)
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class ConfigCopiaClientesDialogA11y05102Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null

    @After
    fun limpaBanco() {
        fechaHarness()
        escopo?.cancel()
        escopo = null
        db?.close()
        db = null
    }

    private fun abreBanco(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val aberto = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        aberto.openHelper.writableDatabase
        db = aberto
        escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return aberto
    }

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue; textos: ${texts()}", condicao())
    }

    private data class JanelaDialogo(
        val root: SemanticsNode,
        val unmergedRoot: SemanticsNode,
        val alturaJanela: Float,
        val larguraJanela: Float,
    )

    @OptIn(InternalComposeUiApi::class)
    private fun acharRaiz(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                acharRaiz(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun janelaDoDialogo(titulo: String): JanelaDialogo {
        val dialogos = ShadowDialog.getShownDialogs()
            .filter { it.isShowing }
            .asReversed()
        for (dialog in dialogos) {
            val decor = dialog.window?.decorView?.takeIf { it.isAttachedToWindow } ?: continue
            val rootForTest = acharRaiz(decor) ?: continue
            val root = rootForTest.semanticsOwner.rootSemanticsNode
            val temTitulo = root.walk().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == titulo }
            }
            if (temTitulo) {
                val metrics = activity.resources.displayMetrics
                val alturaJanela = minOf(root.size.height.toFloat(), metrics.heightPixels.toFloat())
                val larguraJanela = minOf(root.size.width.toFloat(), metrics.widthPixels.toFloat())
                return JanelaDialogo(
                    root = root,
                    unmergedRoot = rootForTest.semanticsOwner.unmergedRootSemanticsNode,
                    alturaJanela = alturaJanela,
                    larguraJanela = larguraJanela,
                )
            }
        }
        error("nenhum diálogo aberto com o título '$titulo'; textos: ${texts()}")
    }

    private fun rolavelVertical(raiz: SemanticsNode): SemanticsNode? =
        raiz.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.ScrollBy) &&
                no.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }

    private fun descendenteOuProprio(ancestral: SemanticsNode, alvo: SemanticsNode): Boolean {
        var atual: SemanticsNode? = alvo
        while (atual != null) {
            if (atual.id == ancestral.id) return true
            atual = atual.parent
        }
        return false
    }

    private fun layoutOuNulo(no: SemanticsNode): TextLayoutResult? {
        val resultados = mutableListOf<TextLayoutResult>()
        val ok = no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(resultados) == true
        return if (ok) resultados.firstOrNull() else null
    }

    private fun botaoDaJanela(janela: JanelaDialogo, rotulo: String): SemanticsNode =
        janela.root.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        } ?: error("nenhum botão '$rotulo' na janela do diálogo; textos: ${texts()}")

    private fun textoDaJanela(janela: JanelaDialogo, esperado: String): SemanticsNode =
        janela.unmergedRoot.walk().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == esperado
        } ?: error("nenhum texto '$esperado' na janela do diálogo; textos: ${texts()}")

    private fun textoDoBotao(janela: JanelaDialogo, botao: SemanticsNode, rotulo: String): SemanticsNode {
        val botaoUnmerged = janela.unmergedRoot.walk().firstOrNull { it.id == botao.id }
        val dentroDoBotao = botaoUnmerged?.walk()?.firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == rotulo
        }
        return dentroDoBotao ?: textoDaJanela(janela, rotulo)
    }

    private fun confereAlvo48dp(janela: JanelaDialogo, rotulo: String) {
        val botao = botaoDaJanela(janela, rotulo)
        assertEquals("botão '$rotulo' precisa expor Role.Button", Role.Button, botao.role())
        assertTrue(
            "botão '$rotulo' precisa ter altura >= 48dp; veio ${botao.heightDp()}dp",
            botao.heightDp() >= 47.5f,
        )
        assertTrue(
            "botão '$rotulo' precisa ter largura >= 48dp; veio ${botao.widthDp()}dp",
            botao.widthDp() >= 47.5f,
        )
    }

    private fun confereTextoSemPartirPalavra(no: SemanticsNode, onde: String) {
        confereInteiro(no, onde)
        val layout = layoutMedido(no)
        val texto = layout.layoutInput.text.text
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            val anterior = texto.getOrNull(fim - 1)
            val proximo = texto.getOrNull(fim)
            val partiuToken = anterior != null && proximo != null &&
                !anterior.isWhitespace() && !proximo.isWhitespace()
            assertTrue("$onde: quebrou token '$texto' na posição $fim", !partiuToken)
        }
    }

    private fun botaoInteiroAgora(janela: JanelaDialogo, rotulo: String): Boolean {
        val botao = botaoDaJanela(janela, rotulo)
        val rolavel = rolavelVertical(janela.root)
        val dentroDeRolavel = rolavel != null && descendenteOuProprio(rolavel, botao)
        val visivelTopo = if (dentroDeRolavel) maxOf(0f, rolavel!!.positionInRoot.y) else 0f
        val visivelBase = if (dentroDeRolavel) {
            minOf(janela.alturaJanela, rolavel!!.positionInRoot.y + rolavel.size.height)
        } else {
            janela.alturaJanela
        }

        val topo = botao.positionInRoot.y
        val base = topo + botao.size.height
        val esquerda = botao.positionInRoot.x
        val direita = esquerda + botao.size.width
        if (botao.size.width <= 0 || botao.size.height <= 0 || visivelBase <= visivelTopo) return false
        if (topo < visivelTopo - 1f || base > visivelBase + 1f) return false
        if (esquerda < -1f || direita > janela.larguraJanela + 1f) return false

        val textoNo = textoDoBotao(janela, botao, rotulo)
        val layout = layoutOuNulo(textoNo) ?: return false
        if (layout.lineCount <= 0 || layout.didOverflowHeight) return false
        val ultimaLinha = layout.lineCount - 1
        if (layout.getLineEnd(ultimaLinha) != rotulo.length) return false
        if ((0 until layout.lineCount).any { layout.isLineEllipsized(it) }) return false
        val topoTexto = textoNo.positionInRoot.y
        val baseTexto = topoTexto + layout.getLineBottom(ultimaLinha)
        return topoTexto >= visivelTopo - 1f && baseTexto <= visivelBase + 1f
    }

    private fun fimDoTextoVisivelAgora(janela: JanelaDialogo, textoCorpo: String): Boolean {
        val textoNo = textoDaJanela(janela, textoCorpo)
        val layout = layoutOuNulo(textoNo) ?: return false
        if (layout.lineCount <= 0 || layout.didOverflowHeight) return false
        val ultimaLinha = layout.lineCount - 1
        if (layout.getLineEnd(ultimaLinha) != textoCorpo.length) return false
        if ((0 until layout.lineCount).any { layout.isLineEllipsized(it) }) return false

        val topoLinha = layout.getLineTop(ultimaLinha)
        val baseLinha = layout.getLineBottom(ultimaLinha)
        val rolavel = rolavelVertical(janela.unmergedRoot)

        return when {
            rolavel != null && rolavel.id == textoNo.id -> {
                val viewportTopo = maxOf(0f, textoNo.positionInRoot.y)
                val viewportBase = minOf(janela.alturaJanela, textoNo.positionInRoot.y + textoNo.size.height)
                val scrollAtual = textoNo.config[SemanticsProperties.VerticalScrollAxisRange].value()
                val topoUltima = textoNo.positionInRoot.y + topoLinha - scrollAtual
                val baseUltima = textoNo.positionInRoot.y + baseLinha - scrollAtual
                textoNo.size.height > 0 &&
                    viewportBase > viewportTopo &&
                    topoUltima >= viewportTopo - 1f &&
                    baseUltima <= viewportBase + 1f
            }
            rolavel != null && descendenteOuProprio(rolavel, textoNo) -> {
                val viewportTopo = maxOf(0f, rolavel.positionInRoot.y)
                val viewportBase = minOf(janela.alturaJanela, rolavel.positionInRoot.y + rolavel.size.height)
                val topoUltima = textoNo.positionInRoot.y + topoLinha
                val baseUltima = textoNo.positionInRoot.y + baseLinha
                textoNo.size.height > 0 &&
                    baseLinha <= textoNo.size.height + 1f &&
                    viewportBase > viewportTopo &&
                    topoUltima >= viewportTopo - 1f &&
                    baseUltima <= viewportBase + 1f
            }
            else -> {
                val topoUltima = textoNo.positionInRoot.y + topoLinha
                val baseUltima = textoNo.positionInRoot.y + baseLinha
                textoNo.size.height > 0 &&
                    baseLinha <= textoNo.size.height + 1f &&
                    topoUltima >= -1f &&
                    baseUltima <= janela.alturaJanela + 1f
            }
        }
    }

    private fun confereDialogoCompleto2x(
        titulo: String,
        textoCorpo: String,
        botaoVoltar: String,
        botaoConfirmar: String,
    ) {
        val janelaInicial = janelaDoDialogo(titulo)
        assertNotNull("diálogo '$titulo' precisa expor rolagem vertical", rolavelVertical(janelaInicial.root))
        confereTextoSemPartirPalavra(textoDaJanela(janelaInicial, titulo), "$titulo titulo 320dp 2.0x")

        var fimDoTextoAlcancado = false
        var voltarAlcancado = false
        var confirmarAlcancado = false

        fun medirAgora() {
            val janela = janelaDoDialogo(titulo)
            assertTrue("altura da janela do diálogo '$titulo' precisa ser positiva", janela.alturaJanela > 0f)
            if (!fimDoTextoAlcancado && fimDoTextoVisivelAgora(janela, textoCorpo)) {
                fimDoTextoAlcancado = true
            }
            if (!voltarAlcancado && botaoInteiroAgora(janela, botaoVoltar)) {
                voltarAlcancado = true
            }
            if (!confirmarAlcancado && botaoInteiroAgora(janela, botaoConfirmar)) {
                confirmarAlcancado = true
            }
        }

        medirAgora()
        var passos = 0
        while (!(fimDoTextoAlcancado && voltarAlcancado && confirmarAlcancado) && passos++ < 30) {
            val janela = janelaDoDialogo(titulo)
            val rolavel = rolavelVertical(janela.root) ?: break
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 0.5f) break
            val passo = minOf(falta, maxOf(48f * density, rolavel.size.height * 0.5f))
            val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, passo) == true
            if (!rolou) break
            settle()
            medirAgora()
        }

        assertTrue("fim do texto de '$titulo' cortado ou inalcançável em 320dp 2.0x", fimDoTextoAlcancado)
        assertTrue("botão '$botaoVoltar' de '$titulo' cortado ou fora da janela", voltarAlcancado)
        assertTrue("botão '$botaoConfirmar' de '$titulo' cortado ou fora da janela", confirmarAlcancado)

        val janelaFinal = janelaDoDialogo(titulo)
        confereAlvo48dp(janelaFinal, botaoVoltar)
        confereAlvo48dp(janelaFinal, botaoConfirmar)
        confereTextoSemPartirPalavra(textoDoBotao(janelaFinal, botaoDaJanela(janelaFinal, botaoVoltar), botaoVoltar), "$titulo $botaoVoltar")
        confereTextoSemPartirPalavra(textoDoBotao(janelaFinal, botaoDaJanela(janelaFinal, botaoConfirmar), botaoConfirmar), "$titulo $botaoConfirmar")
    }

    private fun rolarTelaPrincipalAteClicavel(texto: String): SemanticsNode {
        val limiteBaixo = roots().first().boundsInRoot.bottom
        repeat(25) {
            val achado = roots().first().walk().firstOrNull { no ->
                no.config.contains(SemanticsActions.OnClick) &&
                    no.walk().any { filho ->
                        filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
                    }
            }
            if (achado != null && achado.boundsInRoot.height > 0f &&
                achado.boundsInRoot.top >= 0f && achado.boundsInRoot.bottom <= limiteBaixo + 1f
            ) {
                return achado
            }
            val rolavel = roots().first().walk().firstOrNull { no ->
                no.config.contains(SemanticsActions.ScrollBy) &&
                    no.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return checkNotNull(achado) { "botão '$texto' não encontrado e tela não rola" }
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return checkNotNull(achado) { "botão '$texto' não encontrado após rolar" }
            val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(180f * density, falta)) == true
            if (!rolou) return checkNotNull(achado) { "rolagem recusada procurando '$texto'" }
            settle()
        }
        return clickableWithText(texto)
    }

    // ---- 1) ConfirmacaoPilula.kt ------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `ConfirmacaoPilula desbloquear com nome longo em 320dp 2_0x nao parte palavra rola e mantem botoes 48dp`() {
        val titulo = ClientesTextos.desbloquearTitulo("Ana Carolina Vasconcelos de Albuquerque")
        mostrar(fontScale = ESCALA_MAXIMA) {
            ConfirmacaoPilula(
                titulo = titulo,
                mensagem = ClientesTextos.DESBLOQUEAR_AVISO,
                confirmar = ClientesTextos.BOTAO_DESBLOQUEAR,
                destrutiva = false,
                ocupado = false,
                onConfirmar = {},
                onCancelar = {},
            )
        }
        esperar("diálogo ConfirmacaoPilula abriu") { texts().any { it == titulo } }
        confereDialogoCompleto2x(
            titulo = titulo,
            textoCorpo = ClientesTextos.DESBLOQUEAR_AVISO,
            botaoVoltar = ClientesTextos.CANCELAR,
            botaoConfirmar = ClientesTextos.BOTAO_DESBLOQUEAR,
        )
    }

    // ---- 2) CopiaScreen.kt ------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `CopiaPanel dialogo restaurar em 320dp 1_0x garante botoes de no minimo 48dp`() {
        val uri = Uri.parse("content://salao.teste/copia-2031.json")
        mostrar(fontScale = 1.0f) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = uri,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }
        val janela = janelaDoDialogo("Restaurar substitui a agenda atual. Continuar?")
        assertNotNull(rolavelVertical(janela.root))
        confereAlvo48dp(janela, "Cancelar")
        confereAlvo48dp(janela, "Restaurar")
    }

    @Test(timeout = 30_000)
    fun `CopiaPanel dialogo restaurar em 320dp 2_0x nao parte palavra no titulo rola e mantem botoes 48dp`() {
        val uri = Uri.parse("content://salao.teste/copia-2031.json")
        mostrar(fontScale = ESCALA_MAXIMA) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = uri,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }
        confereDialogoCompleto2x(
            titulo = "Restaurar substitui a agenda atual. Continuar?",
            textoCorpo = "Os clientes, serviços, equipe e agendamentos deste celular serão substituídos pelo arquivo escolhido. Lembretes, histórico e conversas atuais serão apagados. O jeito de falar do robô e o pagamento vêm da cópia, e o robô fica pausado. O arquivo deve ser uma cópia do Salão em Dia de até 25 MB.",
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Restaurar",
        )
    }

    @Test(timeout = 30_000)
    fun `CopiaPanel dialogo apagar todos os dados em 320dp 1_0x garante botoes de no minimo 48dp`() {
        mostrar(fontScale = 1.0f) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = null,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }
        tocar(rolarTelaPrincipalAteClicavel("Apagar todos os dados"), "Apagar todos os dados")
        esperar("diálogo Apagar todos os dados abriu") { texts().any { it == "Apagar todos os dados?" } }
        val janela = janelaDoDialogo("Apagar todos os dados?")
        assertNotNull(rolavelVertical(janela.root))
        confereAlvo48dp(janela, "Cancelar")
        confereAlvo48dp(janela, "Apagar tudo")
    }

    @Test(timeout = 30_000)
    fun `CopiaPanel dialogo apagar todos os dados em 320dp 2_0x nao corta titulo texto nem botoes`() {
        mostrar(fontScale = ESCALA_MAXIMA) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = null,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }
        tocar(rolarTelaPrincipalAteClicavel("Apagar todos os dados"), "Apagar todos os dados")
        esperar("diálogo Apagar todos os dados abriu") { texts().any { it == "Apagar todos os dados?" } }
        confereDialogoCompleto2x(
            titulo = "Apagar todos os dados?",
            textoCorpo = "Clientes, serviços, equipe, horários e agendamentos serão apagados deste aparelho. Faça uma cópia antes se precisar guardar.",
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Apagar tudo",
        )
    }

    // ---- 3) FuncionamentoScreen.kt ----------------------------------------------------------------------------------

    private fun semearParaTrocaDeFuso(banco: AppDatabase) {
        val inicio = LocalDateTime.of(2031, 7, 10, 10, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            banco.dao().saveSettings(BotSettingsEntity(timezone = zone.id))
            banco.dao().saveClient(ClientEntity("c-tz", "Aline Tavares", "34991112233"))
            banco.dao().saveService(ServiceEntity("s-tz", "Corte", 30, 4_000L))
            banco.dao().saveProfessional(ProfessionalEntity("p-tz", "Rodrigo"))
            banco.dao().insertAppointment(
                AppointmentEntity("a-tz", "c-tz", "p-tz", "s-tz", inicio, inicio + 1_800_000L, "CONFIRMED"),
            )
        }
    }

    private fun abrirDialogoTrocaFuso(escala: Float) {
        val banco = abreBanco()
        semearParaTrocaDeFuso(banco)
        mostrar(fontScale = escala) {
            ScreenColumn {
                FuncionamentoPanel(
                    db = banco,
                    zone = zone,
                    busy = false,
                    execute = { bloco -> checkNotNull(escopo).launch { bloco() } },
                )
            }
        }
        esperar("cartão Horário da agenda carregou") { texts().any { it == "Acre" } }
        tocar(rolarTelaPrincipalAteClicavel("Acre"), "Acre")
        tocar(rolarTelaPrincipalAteClicavel("Salvar horário"), "Salvar horário")
        esperar("diálogo Trocar o fuso abriu") { texts().any { it == "Trocar o fuso?" } }
    }

    @Test(timeout = 30_000)
    fun `FuncionamentoPanel dialogo trocar o fuso em 320dp 1_0x garante botoes de no minimo 48dp`() {
        abrirDialogoTrocaFuso(1.0f)
        val janela = janelaDoDialogo("Trocar o fuso?")
        assertNotNull(rolavelVertical(janela.root))
        confereAlvo48dp(janela, "Voltar")
        confereAlvo48dp(janela, "Trocar")
    }

    @Test(timeout = 30_000)
    fun `FuncionamentoPanel dialogo trocar o fuso em 320dp 2_0x mantem titulo texto e botoes inteiros`() {
        abrirDialogoTrocaFuso(ESCALA_MAXIMA)
        val mensagem = timezoneChangeConfirmationMessage(TimezoneChangeImpact(affectedAppointments = 1, affectedPartialBlocks = 0))
        confereDialogoCompleto2x(
            titulo = "Trocar o fuso?",
            textoCorpo = mensagem,
            botaoVoltar = "Voltar",
            botaoConfirmar = "Trocar",
        )
    }

    // ---- 4) OperationsHistoryPanel.kt -------------------------------------------------------------------------------

    private fun semearLembretes(banco: AppDatabase, quantidadeHorarios: Int = 1) {
        assumeNotNearMidnight(zone)
        val baseDia = LocalDate.now(zone).plusDays(2)
        runBlocking {
            banco.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            banco.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            for (i in 1..quantidadeHorarios) {
                val clienteId = "c$i"
                val apptId = "a$i"
                val inicio = LocalDateTime.of(baseDia, LocalTime.of(9 + i, 0)).atZone(zone).toInstant().toEpochMilli()
                val nome = if (i == 1) "Ana Carolina Mendonça" else "Cliente Horário $i"
                banco.dao().saveClient(ClientEntity(clienteId, nome, "3499222000$i"))
                banco.dao().insertAppointment(
                    AppointmentEntity(apptId, clienteId, "p1", "s1", inicio, inicio + 1_800_000L, "CONFIRMED"),
                )
                if (i == 1) {
                    banco.dao().insertReminder(
                        ReminderEntity("r1", apptId, inicio - 1_800_000L, "PENDING", "req-05102-r1", inicio),
                    )
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel dialogo cancelar lembrete em 320dp 1_0x garante botoes de no minimo 48dp`() {
        val banco = abreBanco()
        semearLembretes(banco)
        mostrar(fontScale = 1.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("lembrete carregou") { texts().contains("Feito") && texts().contains("Cancelar") }
        tocar(rolarTelaPrincipalAteClicavel("Cancelar"), "Cancelar")
        esperar("diálogo cancelar lembrete abriu") { texts().contains("Cancelar este lembrete?") }
        val janela = janelaDoDialogo("Cancelar este lembrete?")
        assertNotNull(rolavelVertical(janela.root))
        confereAlvo48dp(janela, "Manter")
        confereAlvo48dp(janela, "Cancelar lembrete")
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel dialogo cancelar lembrete em 320dp 2_0x nao parte lembrete no titulo e mantem botoes`() {
        val banco = abreBanco()
        semearLembretes(banco)
        mostrar(fontScale = ESCALA_MAXIMA) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("lembrete carregou") { texts().contains("Feito") && texts().contains("Cancelar") }
        tocar(rolarTelaPrincipalAteClicavel("Cancelar"), "Cancelar")
        esperar("diálogo cancelar lembrete abriu") { texts().contains("Cancelar este lembrete?") }
        confereDialogoCompleto2x(
            titulo = "Cancelar este lembrete?",
            textoCorpo = "O horário do cliente continua marcado. Só o lembrete será cancelado.",
            botaoVoltar = "Manter",
            botaoConfirmar = "Cancelar lembrete",
        )
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel BookingPickerDialog em 320dp 1_0x garante Fechar de no minimo 48dp`() {
        val banco = abreBanco()
        semearLembretes(banco, quantidadeHorarios = 2)
        mostrar(fontScale = 1.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("painel histórico carregou") { texts().contains("Escolher horário") }
        tocar(rolarTelaPrincipalAteClicavel("Escolher horário"), "Escolher horário")
        esperar("BookingPickerDialog abriu") {
            ShadowDialog.getShownDialogs().any { it.isShowing } && texts().contains("Fechar")
        }
        val janela = janelaDoDialogo("Escolher horário")
        assertNotNull(rolavelVertical(janela.root))
        confereAlvo48dp(janela, "Fechar")
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel BookingPickerDialog em 320dp 2_0x mantem titulo Fechar de no minimo 48dp e rolagem`() {
        val banco = abreBanco()
        semearLembretes(banco, quantidadeHorarios = 6)
        mostrar(fontScale = ESCALA_MAXIMA) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("painel histórico carregou") { texts().contains("Escolher horário") }
        tocar(rolarTelaPrincipalAteClicavel("Escolher horário"), "Escolher horário")
        esperar("BookingPickerDialog abriu") {
            ShadowDialog.getShownDialogs().any { it.isShowing } && texts().contains("Fechar")
        }

        val janela = janelaDoDialogo("Escolher horário")
        val rolavel = rolavelVertical(janela.root)
        assertNotNull("BookingPickerDialog precisa ter lista rolável", rolavel)
        confereTextoSemPartirPalavra(textoDaJanela(janela, "Escolher horário"), "BookingPickerDialog titulo 320dp 2.0x")
        confereAlvo48dp(janela, "Fechar")
        assertTrue("botão 'Fechar' deve caber inteiro na janela", botaoInteiroAgora(janela, "Fechar"))
        confereTextoSemPartirPalavra(
            textoDoBotao(janela, botaoDaJanela(janela, "Fechar"), "Fechar"),
            "BookingPickerDialog Fechar 320dp 2.0x",
        )

        val eixo = rolavel!!.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("com 6 horários em 320dp 2.0x a lista precisa rolar (max=${eixo.maxValue()})", eixo.maxValue() > 0f)
    }

    // ---- 5) ContatosListaTela.kt (ConfirmacaoDialogo) ---------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `ConfirmacaoDialogo em 320dp 2_0x mantem rolagem botoes de no minimo 48dp e sem corte`() {
        val titulo = ContatosTextos.marcarTitulo(12)
        val textoExtra = ContatosTextos.marcarPulados(2)
        mostrar(fontScale = ESCALA_MAXIMA) {
            ConfirmacaoDialogo(
                titulo = titulo,
                texto = ContatosTextos.MARCAR_TEXTO,
                textoExtra = textoExtra,
                cancelar = ContatosTextos.CANCELAR,
                confirmar = ContatosTextos.MARCAR,
                perigoso = false,
                sempreEmpilhado = false,
                onCancelar = {},
                onConfirmar = {},
            )
        }
        esperar("ConfirmacaoDialogo abriu") { texts().any { it == titulo } }
        confereDialogoCompleto2x(
            titulo = titulo,
            textoCorpo = textoExtra,
            botaoVoltar = ContatosTextos.CANCELAR,
            botaoConfirmar = ContatosTextos.MARCAR,
        )
    }

    private companion object {
        const val ESCALA_MAXIMA = 2.0f
    }
}
