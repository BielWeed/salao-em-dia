package com.barberflow.app.ui

import android.content.Context
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.SettingsPanel
import com.barberflow.app.agenda.TrocarClienteConfirmDialog
import com.barberflow.app.agenda.formatChangeClientConfirmMessage
import com.barberflow.app.barbearia.deactivateWithFutureAppointmentsMessage
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.BarbeariaSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
 * Mede as 6 janelas graves de confirmação com a letra do celular no máximo (2,0x) em tela pequena (360 x 640 dp)
 * e celular deitado (640 x 360 dp), usando gráficos NATIVOS e `positionInRoot` + `size` contra a altura da janela.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class JanelasLetraGrandeTest : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val diaReferencia: LocalDate = LocalDate.of(2031, 2, 12)
    private val agora: Long = LocalDateTime.of(diaReferencia, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null
    private var escalaAnimacaoAnterior: Float = 1f

    @Before
    fun preparaAmbiente() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        escalaAnimacaoAnterior = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        barbeariaNowEpochMs = { agora }
    }

    @After
    fun limpaAmbiente() {
        // Destrói a Activity antes de fechar o banco em memória para encerrar coletas de Flow sem corrida.
        fechaHarness()
        escopo?.cancel()
        escopo = null
        barbeariaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            escalaAnimacaoAnterior,
        )
    }

    private fun abreBanco(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val aberto = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        aberto.openHelper.writableDatabase
        db = aberto
        escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return aberto
    }

    private fun hostAgora(): ScreenHost = ScreenHost(
        busy = false,
        execute = { bloco -> checkNotNull(escopo).launch { bloco() } },
        navigate = {},
        onOpenAppointment = {},
    )

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue; textos: ${texts()}", condicao())
    }

    // ---- Medição com positionInRoot + size (nunca boundsInRoot) ----------------------------------------------------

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

    private fun diagnosticoTexto(janela: JanelaDialogo, textoCorpo: String): String {
        val no = textoDaJanela(janela, textoCorpo)
        val layout = layoutOuNulo(no)
        val rolavel = rolavelVertical(janela.unmergedRoot)
        val eixo = rolavel?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        val ultimaLinha = layout?.let { (it.lineCount - 1).coerceAtLeast(0) } ?: 0
        val alturaUltimaLinhaDp = layout?.takeIf { it.lineCount > 0 }
            ?.let { (it.getLineBottom(ultimaLinha) - it.getLineTop(ultimaLinha)) / density }
        return "fim do texto cortado ou inalcançável: " +
            "posY=${no.positionInRoot.y / density}dp, " +
            "caixaH=${no.size.height / density}dp, " +
            "janelaH=${janela.alturaJanela / density}dp, " +
            "didOverflowHeight=${layout?.didOverflowHeight}, " +
            "textoRealH=${layout?.multiParagraph?.height?.div(density)}dp, " +
            "linhas=${layout?.lineCount}, " +
            "alturaUltimaLinha=${alturaUltimaLinhaDp}dp, " +
            "scrollMax=${eixo?.maxValue()?.div(density)}dp"
    }

    private fun diagnosticoBotao(janela: JanelaDialogo, rotulo: String): String {
        val botao = botaoDaJanela(janela, rotulo)
        val topoDp = botao.positionInRoot.y / density
        val baseDp = (botao.positionInRoot.y + botao.size.height) / density
        return "botão '$rotulo' cortado ou fora da janela: " +
            "topo=${topoDp}dp, base=${baseDp}dp, " +
            "largura=${botao.size.width / density}dp, altura=${botao.size.height / density}dp, " +
            "janela=${janela.larguraJanela / density}x${janela.alturaJanela / density}dp"
    }

    /**
     * Afirma que os dois botões estão inteiros dentro da janela (ou alcançáveis rolando)
     * e que o fim do texto está visível (ou alcançável rolando), sempre com `positionInRoot` + `size`.
     */
    private fun confereJanelaCabeInteira(
        titulo: String,
        textoCorpo: String,
        botaoVoltar: String,
        botaoConfirmar: String,
    ) {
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

        val janelaFinal = janelaDoDialogo(titulo)
        assertTrue(diagnosticoTexto(janelaFinal, textoCorpo), fimDoTextoAlcancado)
        assertTrue(diagnosticoBotao(janelaFinal, botaoVoltar), voltarAlcancado)
        assertTrue(diagnosticoBotao(janelaFinal, botaoConfirmar), confirmarAlcancado)
    }

    // ---- 1) CopiaScreen.kt:139 — Restaurar cópia --------------------------------------------------------------------

    private fun medeCopiaRestaurar() {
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
        confereJanelaCabeInteira(
            titulo = "Restaurar substitui a agenda atual. Continuar?",
            textoCorpo = "Os clientes, serviços, equipe e agendamentos deste celular serão substituídos pelo arquivo escolhido. Lembretes, histórico e conversas atuais serão apagados. O jeito de falar do robô e o pagamento vêm da cópia, e o robô fica pausado. O arquivo deve ser uma cópia do Salão em Dia de até 25 MB.",
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Restaurar",
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `copia restaurar em paisagem 640x360 com letra 2_0x mantem fim do texto e botoes alcancaveis`() =
        medeCopiaRestaurar()

    // ---- 2) CopiaScreen.kt:205 — Apagar todos os dados --------------------------------------------------------------

    private fun medeCopiaApagarTodosOsDados() {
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
        clicar("Apagar todos os dados")
        esperar("diálogo Apagar todos os dados abriu") { texts().any { it == "Apagar todos os dados?" } }
        confereJanelaCabeInteira(
            titulo = "Apagar todos os dados?",
            textoCorpo = "Clientes, serviços, equipe, horários e agendamentos serão apagados deste aparelho. Faça uma cópia antes se precisar guardar.",
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Apagar tudo",
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `copia apagar todos os dados em paisagem 640x360 com letra 2_0x mantem fim do texto e botoes alcancaveis`() =
        medeCopiaApagarTodosOsDados()

    // ---- 3) SettingsPanel.kt:997 — Desativar e apagar contagens -----------------------------------------------------

    private fun medeDesativarContagens() {
        val banco = abreBanco()
        runBlocking {
            banco.dao().saveConversationPreferences(ConversationPreferencesEntity(metricsConsent = true))
        }
        mostrar(fontScale = ESCALA_MAXIMA) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SettingsPanel(db = banco)
            }
        }
        esperar("painel Mensagens carregou") { texts().any { it == "Mais opções" } }
        clicar("Mais opções")
        esperar("seção Contagens abriu ativada") { texts().any { it == "Atendimentos no WhatsApp" } }
        val caixaAutorizacao = allNodes().first { no ->
            no.config.contains(SemanticsProperties.ToggleableState) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == "Autorizo guardar estas contagens neste aparelho." }
                }
        }
        tocar(caixaAutorizacao, "Autorizo guardar estas contagens neste aparelho.")
        esperar("diálogo Desativar e apagar contagens abriu") { texts().any { it == "Desativar e apagar contagens?" } }
        confereJanelaCabeInteira(
            titulo = "Desativar e apagar contagens?",
            textoCorpo = "Apaga as contagens de atendimentos e do simulador neste aparelho. Sua agenda, clientes e conversas continuam intactos.",
            botaoVoltar = "Manter contagens",
            botaoConfirmar = "Desativar e apagar",
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `mensagens desativar e apagar contagens em paisagem 640x360 com letra 2_0x mantem fim do texto e botoes alcancaveis`() =
        medeDesativarContagens()

    // ---- 4) agenda/TrocarCliente.kt:517 — Trocar cliente ------------------------------------------------------------

    private fun medeTrocarCliente(
        clienteAtual: String = "Francisco das Chagas Rodrigues de Albuquerque Vasconcelos Neto",
        clienteNovo: String = "Sebastião Henrique Ferreira de Oliveira Cavalcante Nascimento",
    ) {
        val inicio = LocalDateTime.of(diaReferencia, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val agoraAnoAnterior = LocalDateTime.of(2030, 11, 10, 9, 0).atZone(zone).toInstant().toEpochMilli()
        mostrar(fontScale = ESCALA_MAXIMA) {
            TrocarClienteConfirmDialog(
                startsAtEpochMs = inicio,
                zone = zone,
                currentClientName = clienteAtual,
                newClientName = clienteNovo,
                enabled = true,
                onConfirm = {},
                onDismiss = {},
                nowEpochMs = agoraAnoAnterior,
            )
        }
        confereJanelaCabeInteira(
            titulo = "Trocar cliente?",
            textoCorpo = formatChangeClientConfirmMessage(
                startsAtEpochMs = inicio,
                zone = zone,
                currentClientName = clienteAtual,
                newClientName = clienteNovo,
                nowEpochMs = agoraAnoAnterior,
            ),
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Passar horário",
        )
    }

    @Test
    fun `trocar cliente com nomes longos em 360x640 com letra 2_0x mantem fim do texto e botoes alcancaveis`() =
        medeTrocarCliente()

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `trocar cliente com dois nomes de 120 chars em 320x640 com letra 2_0x mantem fim do texto e botoes alcancaveis`() {
        val nome1 = "Ana Carolina Rodrigues de Albuquerque Vasconcelos Oliveira Nascimento Ferreira da Silva Mendonça Cavalcante Costa Junior"
        val nome2 = "Sebastião Henrique Ferreira de Oliveira Cavalcante Nascimento Rodrigues de Albuquerque Vasconcelos Mendes da Costa Filho"
        check(nome1.length == 120 && nome2.length == 120) { "nomes=${nome1.length},${nome2.length}" }
        medeTrocarCliente(clienteAtual = nome1, clienteNovo = nome2)
    }

    @Test
    fun `trocar cliente desabilitado desliga Confirmar e Cancelar`() {
        val inicio = LocalDateTime.of(diaReferencia, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        mostrar {
            TrocarClienteConfirmDialog(
                startsAtEpochMs = inicio,
                zone = zone,
                currentClientName = "Ana",
                newClientName = "Bia",
                enabled = false,
                onConfirm = {},
                onDismiss = {},
                nowEpochMs = inicio,
            )
        }
        val janela = janelaDoDialogo("Trocar cliente?")
        assertFalse(
            "Passar horário deve ficar desligado quando enabled == false",
            botaoDaJanela(janela, "Passar horário").isEnabled(),
        )
        assertFalse(
            "Cancelar deve ficar desligado quando enabled == false",
            botaoDaJanela(janela, "Cancelar").isEnabled(),
        )
    }

    // ---- 5) screens/BarbeariaScreen.kt:1568 — Desativar serviço -----------------------------------------------------

    private fun medeDesativarServico(
        nomeServico: String =
            "Corte degradê na navalha com barba modelada na toalha quente, hidratação profunda e acabamento completo",
    ) {
        val banco = abreBanco()
        val cliente = ClientEntity("c1", "Mariana Tavares", "34991112233")
        val servico = ServiceEntity("s1", nomeServico, 45, 7_500L, active = true)
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        val horarios = listOf(
            AppointmentEntity("a1", cliente.id, profissional.id, servico.id, agora + 3_600_000L, agora + 6_300_000L, "CONFIRMED"),
            AppointmentEntity("a2", cliente.id, profissional.id, servico.id, agora + 7_200_000L, agora + 9_900_000L, "CONFIRMED"),
        )
        runBlocking {
            banco.dao().saveClient(cliente)
            banco.dao().saveService(servico)
            banco.dao().saveProfessional(profissional)
            horarios.forEach { banco.dao().insertAppointment(it) }
        }
        val dados = AppData(
            services = listOf(servico),
            professionals = listOf(profissional),
            clients = listOf(cliente),
            appointments = horarios,
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        mostrar(fontScale = ESCALA_MAXIMA) {
            BarbeariaScreen(db = banco, data = dados, host = hostAgora())
        }
        clicar(nomeServico)
        esperar("folha Editar serviço abriu") { texts().any { it == "Serviço ativo" } }
        clicar("Serviço ativo")
        esperar("diálogo Desativar serviço abriu") { texts().any { it == "Desativar serviço?" } }
        confereJanelaCabeInteira(
            titulo = "Desativar serviço?",
            textoCorpo = deactivateWithFutureAppointmentsMessage(nomeServico, futureCount = 2),
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Desativar",
        )
    }

    @Test
    fun `barbearia desativar servico longo em 360x640 com letra 2_0x mantem fim do texto e botoes alcancaveis`() =
        medeDesativarServico()

    // ---- 6) screens/BarbeariaScreen.kt:1600 — Desativar profissional ------------------------------------------------

    private fun medeDesativarProfissional(
        nomeProfissional: String =
            "Guilherme Augusto Ferreira de Vasconcelos Albuquerque — Cabeleireiro Sênior e Especialista em Visagismo",
    ) {
        val banco = abreBanco()
        val cliente = ClientEntity("c1", "Mariana Tavares", "34991112233")
        val servico = ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)
        val profissional = ProfessionalEntity("p1", nomeProfissional, active = true)
        val horarios = listOf(
            AppointmentEntity("a1", cliente.id, profissional.id, servico.id, agora + 3_600_000L, agora + 5_400_000L, "CONFIRMED"),
            AppointmentEntity("a2", cliente.id, profissional.id, servico.id, agora + 7_200_000L, agora + 9_000_000L, "CONFIRMED"),
        )
        runBlocking {
            banco.dao().saveClient(cliente)
            banco.dao().saveService(servico)
            banco.dao().saveProfessional(profissional)
            horarios.forEach { banco.dao().insertAppointment(it) }
        }
        val dados = AppData(
            services = listOf(servico),
            professionals = listOf(profissional),
            clients = listOf(cliente),
            appointments = horarios,
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        mostrar(fontScale = ESCALA_MAXIMA) {
            BarbeariaScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                section = BarbeariaSection.EQUIPE,
            )
        }
        clicar(nomeProfissional)
        esperar("detalhe do profissional abriu") { texts().any { it == "Aceita novas reservas" } }
        clicar("Aceita novas reservas")
        esperar("diálogo Desativar profissional abriu") { texts().any { it == "Desativar profissional?" } }
        confereJanelaCabeInteira(
            titulo = "Desativar profissional?",
            textoCorpo = deactivateWithFutureAppointmentsMessage(nomeProfissional, futureCount = 2),
            botaoVoltar = "Cancelar",
            botaoConfirmar = "Desativar",
        )
    }

    // 560 dp de altura: um celular de 640 dp menos as barras do sistema, que o Robolectric não desenha.
    // ---- Uso comum: celular em pé, nomes normais --------------------------------------------------------------------

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x copia restaurar cabe`() = medeCopiaRestaurar()

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x copia apagar tudo cabe`() = medeCopiaApagarTodosOsDados()

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x desativar contagens cabe`() = medeDesativarContagens()

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x trocar cliente de nome comum cabe`() = medeTrocarCliente("Mariana Tavares", "Rafael Nogueira")

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x desativar servico de nome comum cabe`() = medeDesativarServico("Corte degradê e barba")

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xhdpi")
    fun `em pe com letra 2_0x desativar profissional de nome comum cabe`() = medeDesativarProfissional("Rafael Nogueira")

    private companion object {
        const val ESCALA_MAXIMA = 2.0f
    }
}
