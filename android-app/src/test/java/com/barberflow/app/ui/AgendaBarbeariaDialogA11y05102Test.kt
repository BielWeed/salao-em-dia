package com.barberflow.app.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.TrocarClienteConfirmDialog
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.formatChangeClientConfirmMessage
import com.barberflow.app.barbearia.deactivateWithFutureAppointmentsMessage
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.ScreenColumn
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
 * Regressões de acessibilidade dos diálogos do lote 05102 em 320dp com fonte 2,0x (gráficos NATIVOS):
 * - BarbeariaScreen: Desativar profissional? e Sair sem salvar?.
 * - TeamSchedulePanel: Confirmar remoção de bloqueio.
 * - RemarcarSheet: Cancelar este agendamento?.
 * - TrocarCliente: Trocar cliente?.
 * - AgendaComponents: AgendaTimePickerDialog (título longo "Fechamento") e AgendaDatePickerDialog.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class AgendaBarbeariaDialogA11y05102Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val diaReferencia: LocalDate = LocalDate.of(2031, 2, 12)
    private val agora: Long = LocalDateTime.of(diaReferencia, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null

    @Before
    fun preparaAmbiente() {
        barbeariaNowEpochMs = { agora }
        agendaNowEpochMs = { agora }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        escopo?.cancel()
        escopo = null
        barbeariaNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
    }

    private fun abreBanco(): AppDatabase {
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
                return JanelaDialogo(
                    root = root,
                    unmergedRoot = rootForTest.semanticsOwner.unmergedRootSemanticsNode,
                    alturaJanela = minOf(root.size.height.toFloat(), metrics.heightPixels.toFloat()),
                    larguraJanela = minOf(root.size.width.toFloat(), metrics.widthPixels.toFloat()),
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

    private fun textoDaJanela(janela: JanelaDialogo, esperado: String): SemanticsNode =
        janela.unmergedRoot.walk().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == esperado
        } ?: error("nenhum texto '$esperado' no diálogo; textos: ${texts()}")

    private fun botaoDaJanela(janela: JanelaDialogo, rotulo: String): SemanticsNode =
        janela.root.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        } ?: error("nenhum botão '$rotulo' no diálogo; textos: ${texts()}")

    private fun textoDoBotao(janela: JanelaDialogo, botao: SemanticsNode, rotulo: String): SemanticsNode {
        val botaoUnmerged = janela.unmergedRoot.walk().firstOrNull { it.id == botao.id }
        val dentroDoBotao = botaoUnmerged?.walk()?.firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == rotulo
        }
        return dentroDoBotao ?: textoDaJanela(janela, rotulo)
    }

    private fun layoutOuNulo(no: SemanticsNode): TextLayoutResult? {
        val resultados = mutableListOf<TextLayoutResult>()
        val ok = no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(resultados) == true
        return if (ok) resultados.firstOrNull() else null
    }

    private fun confereTextoSemPartir(no: SemanticsNode, onde: String) {
        val layout = layoutOuNulo(no) ?: error("$onde: sem TextLayoutResult")
        val texto = layout.layoutInput.text.text
        assertTrue("$onde: '$texto' sem linhas", layout.lineCount > 0)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val larguraCaixa = minOf(layout.size.width, no.size.width)
        assertFalse(
            "$onde: '$texto' estourou largura (caixa=$larguraCaixa, maiorLinha=$maiorLinha)",
            maiorLinha > larguraCaixa + 1f,
        )
        assertFalse("$onde: '$texto' estourou altura", layout.didOverflowHeight)
        assertFalse(
            "$onde: '$texto' truncado ou com reticências",
            linhas.any { layout.isLineEllipsized(it) } || layout.getLineEnd(layout.lineCount - 1) != texto.length,
        )
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            if (fim in 1 until texto.length) {
                assertFalse(
                    "$onde: palavra partida em '$texto' na posição $fim (linhas=${layout.lineCount})",
                    texto[fim - 1].isLetterOrDigit() && texto[fim].isLetterOrDigit(),
                )
            }
        }
    }

    private fun rolarAteBotaoVisivelNoDialogo(titulo: String, rotulo: String): JanelaDialogo {
        for (passo in 0 until 25) {
            val janela = janelaDoDialogo(titulo)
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
            if (botao.size.height > 0 && topo >= visivelTopo - 1f && base <= visivelBase + 1f) {
                return janela
            }
            if (!dentroDeRolavel) return janela
            val eixo = rolavel!!.config[SemanticsProperties.VerticalScrollAxisRange]
            val delta = if (topo < visivelTopo - 1f) {
                if (eixo.value() <= 0.5f) return janela
                -maxOf(48f * density, visivelTopo - topo + 16f * density)
            } else {
                if (eixo.maxValue() - eixo.value() <= 0.5f) return janela
                maxOf(48f * density, base - visivelBase + 16f * density)
            }
            if (rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) != true) return janela
            settle()
        }
        return janelaDoDialogo(titulo)
    }

    private fun confereBotaoDialogo(janela: JanelaDialogo, rotulo: String, onde: String) {
        val botao = botaoDaJanela(janela, rotulo)
        val rolavel = rolavelVertical(janela.root)
        val dentroDeRolavel = rolavel != null && descendenteOuProprio(rolavel, botao)
        val visivelTopo = if (dentroDeRolavel) maxOf(0f, rolavel!!.positionInRoot.y) else 0f
        val visivelBase = if (dentroDeRolavel) {
            minOf(janela.alturaJanela, rolavel!!.positionInRoot.y + rolavel.size.height)
        } else {
            janela.alturaJanela
        }
        assertTrue(
            "$onde: botão '$rotulo' precisa ter altura >= 48dp (altura=${botao.size.height / density}dp)",
            botao.size.height >= 47.5f * density,
        )
        val esq = botao.positionInRoot.x
        val dir = esq + botao.size.width
        val topo = botao.positionInRoot.y
        val base = topo + botao.size.height
        assertTrue(
            "$onde: botão '$rotulo' fora da largura da janela (x=[${esq / density}..${dir / density}]dp, janelaW=${janela.larguraJanela / density}dp)",
            esq >= -1f && dir <= janela.larguraJanela + 1f,
        )
        assertTrue(
            "$onde: botão '$rotulo' fora da altura visível da janela (y=[${topo / density}..${base / density}]dp, visivel=[${visivelTopo / density}..${visivelBase / density}]dp)",
            topo >= visivelTopo - 1f && base <= visivelBase + 1f,
        )
        val textoNo = textoDoBotao(janela, botao, rotulo)
        confereTextoSemPartir(textoNo, "$onde (botão '$rotulo')")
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

    private fun confereAlertDialogSeguro(
        titulo: String,
        textoCorpo: String?,
        botoes: List<String>,
        onde: String,
    ) {
        val janelaInicial = janelaDoDialogo(titulo)
        val tituloNo = textoDaJanela(janelaInicial, titulo)
        confereTextoSemPartir(tituloNo, "$onde (título)")
        val tEsq = tituloNo.positionInRoot.x
        val tDir = tEsq + tituloNo.size.width
        assertTrue(
            "$onde: título '$titulo' saiu da largura da janela",
            tEsq >= -1f && tDir <= janelaInicial.larguraJanela + 1f,
        )

        if (textoCorpo != null) {
            var fimVisivel = fimDoTextoVisivelAgora(janelaInicial, textoCorpo)
            var passos = 0
            while (!fimVisivel && passos++ < 25) {
                val janela = janelaDoDialogo(titulo)
                val rolavel = rolavelVertical(janela.root) ?: break
                val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
                val falta = eixo.maxValue() - eixo.value()
                if (falta <= 0.5f) break
                val passo = minOf(falta, maxOf(48f * density, rolavel.size.height * 0.5f))
                if (rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, passo) != true) break
                settle()
                fimVisivel = fimDoTextoVisivelAgora(janelaDoDialogo(titulo), textoCorpo)
            }
            assertTrue("$onde: fim do corpo '$textoCorpo' não ficou visível nem rolando", fimVisivel)
        }

        botoes.forEach { rotulo ->
            val janelaBotao = rolarAteBotaoVisivelNoDialogo(titulo, rotulo)
            confereBotaoDialogo(janelaBotao, rotulo, onde)
        }
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen dialogos Desativar profissional e Sair sem salvar cabem sem partir palavra e com 48dp em 320dp 2_0x`() {
        val banco = abreBanco()
        val cliente = ClientEntity("c1", "Mariana Tavares", "34991112233")
        val servico = ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        val horarios = listOf(
            AppointmentEntity("a1", cliente.id, profissional.id, servico.id, agora + 3_600_000L, agora + 5_400_000L, "CONFIRMED"),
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
        mostrar(fontScale = 2.0f) {
            BarbeariaScreen(db = banco, data = dados, host = hostAgora(), section = BarbeariaSection.EQUIPE)
        }
        clicar("Rafael Nogueira")
        esperar("detalhe do profissional abriu") { texts().any { it == "Aceita novas reservas" } }
        clicar("Aceita novas reservas")
        esperar("diálogo Desativar profissional abriu") { texts().any { it == "Desativar profissional?" } }

        confereAlertDialogSeguro(
            titulo = "Desativar profissional?",
            textoCorpo = deactivateWithFutureAppointmentsMessage("Rafael Nogueira", futureCount = 1),
            botoes = listOf("Desativar", "Cancelar"),
            onde = "BarbeariaScreen Desativar profissional 320dp 2,0x",
        )

        clicar("Cancelar")
        esperar("diálogo fechou") { texts().none { it == "Desativar profissional?" } }

        val campoNome = allNodes().first { no ->
            no.config.contains(SemanticsActions.SetText) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Nome do profissional" }
                }
        }
        check(campoNome.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Rafael Editado")))
        settle()
        tocar(nodeWithDescription("Voltar"), "Voltar")
        esperar("diálogo Sair sem salvar abriu") { texts().any { it == "Sair sem salvar?" } }

        confereAlertDialogSeguro(
            titulo = "Sair sem salvar?",
            textoCorpo = "Você fez alterações que ainda não foram salvas. Se sair agora, elas serão perdidas.",
            botoes = listOf("Sair sem salvar", "Continuar editando"),
            onde = "BarbeariaScreen Sair sem salvar 320dp 2,0x",
        )
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel dialogo Confirmar remocao cabe sem partir palavra e com 48dp em 320dp 2_0x`() {
        val banco = abreBanco()
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        val inicio = diaReferencia.atStartOfDay(zone).toInstant().toEpochMilli()
        val fim = diaReferencia.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        runBlocking {
            banco.dao().saveProfessional(profissional)
            banco.dao().saveTimeBlock(TimeBlockEntity("b1", profissional.id, inicio, fim, "Folga — dia inteiro"))
        }
        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                TeamSchedulePanel(
                    db = banco,
                    professionals = listOf(profissional),
                    zone = zone,
                    busy = false,
                    execute = {},
                    initialProfessionalId = profissional.id,
                )
            }
        }
        esperar("seção Folgas e bloqueios apareceu") { texts().any { it == "Folgas e bloqueios" } }
        clicar("Folgas e bloqueios")
        val removerBloqueioDesc = "Remover bloqueio de 12/02/2031, Dia inteiro"
        esperar("botão Remover bloqueio apareceu") { nodeWithDescriptionOrNull(removerBloqueioDesc) != null }
        tocar(nodeWithDescription(removerBloqueioDesc), removerBloqueioDesc)
        esperar("diálogo Confirmar remoção abriu") { texts().any { it == "Confirmar remoção" } }

        confereAlertDialogSeguro(
            titulo = "Confirmar remoção",
            textoCorpo = "Este período ficará disponível conforme a jornada do profissional.",
            botoes = listOf("Remover", "Cancelar"),
            onde = "TeamSchedulePanel Confirmar remoção 320dp 2,0x",
        )
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet dialogo Cancelar este agendamento cabe sem partir palavra e com 48dp em 320dp 2_0x`() {
        val banco = abreBanco()
        val cliente = ClientEntity("c1", "Mariana Tavares", "34991112233")
        val servico = ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        val horario = AppointmentEntity("a1", cliente.id, profissional.id, servico.id, agora + 3_600_000L, agora + 5_400_000L, "CONFIRMED")
        val dados = AppData(
            services = listOf(servico),
            professionals = listOf(profissional),
            clients = listOf(cliente),
            appointments = listOf(horario),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(ProfessionalServiceEntity(profissional.id, servico.id)),
        )
        mostrar(fontScale = 2.0f) {
            RemarcarSheet(
                db = banco,
                data = dados,
                host = hostAgora(),
                appointmentId = horario.id,
                onDismiss = {},
            )
        }
        esperar("botão Cancelar agendamento apareceu") { texts().any { it == "Cancelar agendamento" } }
        clicar("Cancelar agendamento")
        esperar("diálogo Cancelar este agendamento abriu") { texts().any { it == "Cancelar este agendamento?" } }

        confereAlertDialogSeguro(
            titulo = "Cancelar este agendamento?",
            textoCorpo = "O horário será liberado na agenda.",
            botoes = listOf("Confirmar cancelamento", "Voltar"),
            onde = "RemarcarSheet Cancelar este agendamento 320dp 2,0x",
        )
    }

    @Test(timeout = 30_000)
    fun `TrocarClienteConfirmDialog cabe sem partir palavra e com 48dp em 320dp 2_0x`() {
        val inicio = LocalDateTime.of(diaReferencia, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        mostrar(fontScale = 2.0f) {
            TrocarClienteConfirmDialog(
                startsAtEpochMs = inicio,
                zone = zone,
                currentClientName = "Mariana Tavares",
                newClientName = "Sebastião Henrique Ferreira de Oliveira",
                enabled = true,
                onConfirm = {},
                onDismiss = {},
                nowEpochMs = agora,
            )
        }
        esperar("diálogo Trocar cliente abriu") { texts().any { it == "Trocar cliente?" } }

        confereAlertDialogSeguro(
            titulo = "Trocar cliente?",
            textoCorpo = formatChangeClientConfirmMessage(
                startsAtEpochMs = inicio,
                zone = zone,
                currentClientName = "Mariana Tavares",
                newClientName = "Sebastião Henrique Ferreira de Oliveira",
                nowEpochMs = agora,
            ),
            botoes = listOf("Passar horário", "Cancelar"),
            onde = "TrocarClienteConfirmDialog 320dp 2,0x",
        )
    }

    @Test(timeout = 30_000)
    fun `AgendaTimePickerDialog nao parte titulo longo nem botoes e mantem 48dp em 320dp 2_0x`() {
        mostrar(fontScale = 2.0f) {
            AgendaTimePickerDialog(
                initialTime = LocalTime.of(18, 0),
                title = "Fechamento",
                onDismiss = {},
                onSelect = {},
            )
        }
        esperar("seletor de hora abriu") { texts().any { it == "Fechamento" } }
        val janelaHora = janelaDoDialogo("Fechamento")
        assertTrue(
            "título 'Fechamento' precisa manter heading",
            textoDaJanela(janelaHora, "Fechamento").config.contains(SemanticsProperties.Heading),
        )
        confereAlertDialogSeguro(
            titulo = "Fechamento",
            textoCorpo = null,
            botoes = listOf("Cancelar", "Selecionar"),
            onde = "AgendaTimePickerDialog Fechamento 320dp 2,0x",
        )
    }

    @Test(timeout = 30_000)
    fun `AgendaDatePickerDialog nao parte titulo nem botoes e mantem 48dp em 320dp 2_0x`() {
        mostrar(fontScale = 2.0f) {
            AgendaDatePickerDialog(
                initialDate = diaReferencia,
                minDate = diaReferencia,
                today = diaReferencia,
                onDismiss = {},
                onSelect = {},
            )
        }
        esperar("seletor de data abriu") { texts().any { it == "Selecione a data" } }
        val janelaData = janelaDoDialogo("Selecione a data")
        assertTrue(
            "título 'Selecione a data' precisa manter heading",
            textoDaJanela(janelaData, "Selecione a data").config.contains(SemanticsProperties.Heading),
        )
        confereAlertDialogSeguro(
            titulo = "Selecione a data",
            textoCorpo = null,
            botoes = listOf("Cancelar", "Selecionar"),
            onde = "AgendaDatePickerDialog 320dp 2,0x",
        )
    }
}
