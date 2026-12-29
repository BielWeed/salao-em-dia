package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.AgendaAppointmentItem
import com.barberflow.app.agenda.AppointmentCard
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.salonServiceSuggestions
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.ConfirmacaoPilula
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.app.mensagens.MensagensRadioCard
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstalacaoPill
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Mede com fonte real (gráficos NATIVOS) botões, horários e avisos que apertam em tela estreita ou letra grande,
 * usando sempre `positionInRoot` + `size` e `TextLayoutResult`.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class BotoesInteirosTest : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val diaReferencia: LocalDate = LocalDate.of(2031, 2, 12)
    private val agoraAgenda: Long = LocalDateTime.of(diaReferencia, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val agoraHoje: Long = LocalDateTime.of(diaReferencia, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null
    private var escalaAnimacaoAnterior: Float = 1f
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        escalaAnimacaoAnterior = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        ActivationRuntime.resetForTest()
        agendaNowEpochMs = { agoraAgenda }
        hojeNowEpochMs = { agoraHoje }
    }

    @After
    fun limpaAmbiente() {
        // Destrói a Activity antes de fechar o banco para encerrar coletas de Flow sem corrida.
        fechaHarness()
        escopo?.cancel()
        escopo = null
        agendaNowEpochMs = System::currentTimeMillis
        hojeNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
        db?.close()
        db = null
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            escalaAnimacaoAnterior,
        )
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

    // ---- Medição com positionInRoot + size e TextLayoutResult -------------------------------------------------------

    private data class JanelaMedida(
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
    private fun janelaPrincipal(): JanelaMedida {
        val rootForTest = acharRaiz(activity.window.decorView) ?: error("Compose não montou na janela principal")
        val root = rootForTest.semanticsOwner.rootSemanticsNode
        val metrics = activity.resources.displayMetrics
        return JanelaMedida(
            root = root,
            unmergedRoot = rootForTest.semanticsOwner.unmergedRootSemanticsNode,
            alturaJanela = minOf(root.size.height.toFloat(), metrics.heightPixels.toFloat()),
            larguraJanela = minOf(root.size.width.toFloat(), metrics.widthPixels.toFloat()),
        )
    }

    @OptIn(InternalComposeUiApi::class)
    private fun janelaDoDialogo(titulo: String): JanelaMedida {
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
                return JanelaMedida(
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

    private fun botaoDaJanelaOuNulo(janela: JanelaMedida, rotulo: String): SemanticsNode? =
        janela.root.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        }

    private fun botaoDaJanela(janela: JanelaMedida, rotulo: String): SemanticsNode =
        botaoDaJanelaOuNulo(janela, rotulo) ?: error("nenhum botão '$rotulo' na janela; textos: ${texts()}")

    private fun botaoDaJanelaPorDescricaoOuNulo(janela: JanelaMedida, descricao: String): SemanticsNode? =
        janela.root.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == descricao }
        }

    private fun botaoDaJanelaPorDescricao(janela: JanelaMedida, descricao: String): SemanticsNode =
        botaoDaJanelaPorDescricaoOuNulo(janela, descricao)
            ?: error("nenhum botão com descrição '$descricao' na janela; descrições: ${descriptions()}")

    private fun textoDaJanelaOuNulo(janela: JanelaMedida, esperado: String): SemanticsNode? =
        janela.unmergedRoot.walk().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == esperado
        }

    private fun textoDaJanela(janela: JanelaMedida, esperado: String): SemanticsNode =
        textoDaJanelaOuNulo(janela, esperado) ?: error("nenhum texto '$esperado' na janela; textos: ${texts()}")

    private fun textoDoBotao(janela: JanelaMedida, botao: SemanticsNode, rotulo: String): SemanticsNode {
        val botaoUnmerged = janela.unmergedRoot.walk().firstOrNull { it.id == botao.id }
        val dentroDoBotao = botaoUnmerged?.walk()?.firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == rotulo
        }
        return dentroDoBotao ?: textoDaJanela(janela, rotulo)
    }

    private fun rolarAteNoVisivel(
        obterJanela: () -> JanelaMedida,
        achar: (JanelaMedida) -> SemanticsNode?,
    ): JanelaMedida {
        for (passo in 0 until 30) {
            val janela = obterJanela()
            val rolavel = rolavelVertical(janela.root)
            val alvo = achar(janela)
            if (alvo != null) {
                val dentroDeRolavel = rolavel != null && descendenteOuProprio(rolavel, alvo)
                val visivelTopo = if (dentroDeRolavel) maxOf(0f, rolavel!!.positionInRoot.y) else 0f
                val visivelBase = if (dentroDeRolavel) {
                    minOf(janela.alturaJanela, rolavel!!.positionInRoot.y + rolavel.size.height)
                } else {
                    janela.alturaJanela
                }
                val topo = alvo.positionInRoot.y
                val base = topo + alvo.size.height
                if (alvo.size.height > 0 && topo >= visivelTopo - 1f && base <= visivelBase + 1f) {
                    return janela
                }
                if (!dentroDeRolavel) break
                val eixo = rolavel!!.config[SemanticsProperties.VerticalScrollAxisRange]
                val delta = if (topo < visivelTopo - 1f) {
                    if (eixo.value() <= 0.01f) break
                    -maxOf(64f * density, visivelTopo - topo + 24f * density)
                } else {
                    if (eixo.maxValue() - eixo.value() <= 0.01f) break
                    maxOf(64f * density, base - visivelBase + 24f * density)
                }
                val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) == true
                if (!rolou) break
                settle()
            } else {
                if (rolavel == null) break
                val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
                if (eixo.maxValue() - eixo.value() <= 0.01f) break
                val avanco = maxOf(64f * density, rolavel.size.height * 0.5f)
                val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, avanco) == true
                if (!rolou) break
                settle()
            }
        }
        return obterJanela()
    }

    private fun confereTextoInteiro(no: SemanticsNode, onde: String): TextLayoutResult {
        val layout = layoutMedido(no)
        val texto = layout.layoutInput.text.text
        assertTrue("$onde: '$texto' sem linhas medidas", layout.lineCount > 0)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val reticencias = linhas.any { layout.isLineEllipsized(it) }
        val fimUltima = layout.getLineEnd(layout.lineCount - 1)
        // didOverflowWidth não serve de régua aqui: vem verdadeiro até em texto que cabe ("09:00" de 90 px em caixa de 96).
        val larguraCaixa = minOf(layout.size.width, no.size.width)
        assertFalse(
            "$onde: '$texto' estourou largura (caixa=$larguraCaixa, maiorLinha=$maiorLinha)",
            maiorLinha > larguraCaixa + 1f,
        )
        assertFalse(
            "$onde: '$texto' estourou altura (didOverflowHeight=${layout.didOverflowHeight}, caixa=${layout.size}, linhas=${layout.lineCount})",
            layout.didOverflowHeight,
        )
        assertFalse(
            "$onde: '$texto' com reticências ou truncado (reticencias=$reticencias, fimUltima=$fimUltima/${texto.length})",
            reticencias || fimUltima != texto.length,
        )
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            if (fim in 1 until texto.length) {
                val antes = texto[fim - 1]
                val depois = texto[fim]
                val partiuPalavra = antes.isLetterOrDigit() && depois.isLetterOrDigit()
                val partiuHora = (antes == ':' && depois.isDigit()) || (antes.isDigit() && depois == ':')
                assertFalse(
                    "$onde: palavra ou hora partida em '$texto' na posição $fim (linhas=${layout.lineCount})",
                    partiuPalavra || partiuHora,
                )
            }
        }
        return layout
    }

    private fun confereDentroDaTela(janela: JanelaMedida, no: SemanticsNode, onde: String) {
        val rolavel = rolavelVertical(janela.root)
        val dentroDeRolavel = rolavel != null && descendenteOuProprio(rolavel, no)
        val visivelTopo = if (dentroDeRolavel) maxOf(0f, rolavel!!.positionInRoot.y) else 0f
        val visivelBase = if (dentroDeRolavel) {
            minOf(janela.alturaJanela, rolavel!!.positionInRoot.y + rolavel.size.height)
        } else {
            janela.alturaJanela
        }
        val esq = no.positionInRoot.x
        val topo = no.positionInRoot.y
        val dir = esq + no.size.width
        val base = topo + no.size.height
        assertTrue(
            "$onde: elemento fora ou cortado na tela " +
                "(pos=[${esq / density}..${dir / density}, ${topo / density}..${base / density}]dp, " +
                "visivelY=[${visivelTopo / density}..${visivelBase / density}]dp, " +
                "janela=${janela.larguraJanela / density}x${janela.alturaJanela / density}dp)",
            no.size.width > 0 &&
                no.size.height > 0 &&
                esq >= -1f &&
                dir <= janela.larguraJanela + 1f &&
                topo >= visivelTopo - 1f &&
                base <= visivelBase + 1f,
        )
    }

    private fun confereDentroDoBotao(botao: SemanticsNode, textoNo: SemanticsNode, onde: String) {
        val bEsq = botao.positionInRoot.x
        val bTopo = botao.positionInRoot.y
        val bDir = bEsq + botao.size.width
        val bBase = bTopo + botao.size.height
        val tEsq = textoNo.positionInRoot.x
        val tTopo = textoNo.positionInRoot.y
        val tDir = tEsq + textoNo.size.width
        val tBase = tTopo + textoNo.size.height
        assertTrue(
            "$onde: texto saiu da caixa do botão " +
                "(texto=[${tEsq / density}..${tDir / density}, ${tTopo / density}..${tBase / density}]dp, " +
                "botão=[${bEsq / density}..${bDir / density}, ${bTopo / density}..${bBase / density}]dp)",
            textoNo.size.width > 0 &&
                textoNo.size.height > 0 &&
                tEsq >= bEsq - 1f &&
                tDir <= bDir + 1f &&
                tTopo >= bTopo - 1f &&
                tBase <= bBase + 1f,
        )
    }

    private fun confereBotaoInteiro(
        obterJanela: () -> JanelaMedida,
        rotulo: String,
        onde: String,
        rotulosExtras: List<String> = emptyList(),
        descricao: String? = null,
    ): List<TextLayoutResult> {
        val janela = rolarAteNoVisivel(obterJanela) {
            if (descricao != null) botaoDaJanelaPorDescricaoOuNulo(it, descricao) else botaoDaJanelaOuNulo(it, rotulo)
        }
        val botao = if (descricao != null) botaoDaJanelaPorDescricao(janela, descricao) else botaoDaJanela(janela, rotulo)
        confereDentroDaTela(janela, botao, "$onde (botão '$rotulo')")
        return (listOf(rotulo) + rotulosExtras).map { texto ->
            val textoNo = textoDoBotao(janela, botao, texto)
            val layout = confereTextoInteiro(textoNo, "$onde ('$texto')")
            confereDentroDoBotao(botao, textoNo, "$onde ('$texto')")
            layout
        }
    }

    private fun confereTextoNaTela(
        obterJanela: () -> JanelaMedida,
        esperado: String,
        onde: String,
    ): TextLayoutResult {
        val janela = rolarAteNoVisivel(obterJanela) { textoDaJanelaOuNulo(it, esperado) }
        val no = textoDaJanela(janela, esperado)
        confereDentroDaTela(janela, no, "$onde ('$esperado')")
        return confereTextoInteiro(no, "$onde ('$esperado')")
    }

    private fun confereAoLado(esquerda: SemanticsNode, direita: SemanticsNode, onde: String) {
        val esqX = esquerda.positionInRoot.x
        val esqY = esquerda.positionInRoot.y
        val esqDir = esqX + esquerda.size.width
        val esqBase = esqY + esquerda.size.height
        val dirX = direita.positionInRoot.x
        val dirY = direita.positionInRoot.y
        val dirBase = dirY + direita.size.height
        assertTrue(
            "$onde: esperava lado a lado " +
                "(esq=[${esqX / density}..${esqDir / density}, ${esqY / density}..${esqBase / density}]dp, " +
                "dir=[${dirX / density}.., ${dirY / density}..${dirBase / density}]dp)",
            dirX >= esqDir - 1f && dirY < esqBase && esqY < dirBase,
        )
    }

    // ---- Preparos de dados inventados -------------------------------------------------------------------------------

    private fun preparaChaves(): TestKeys {
        val dir = File(context.cacheDir, "botoes-inteiros-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += dir
        return TestKeys(dir)
    }

    private fun preparaAtivacaoSemLicenca() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(), LicenseVerifier(emptyMap())) { deviceId },
        )
    }

    private fun preparaRoboTesteVencido() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = preparaChaves()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val inicioTeste = Instant.parse("2031-02-01T12:00:00Z")
        val fimTeste = inicioTeste.plus(Duration.ofDays(7))
        var agoraRelogio = inicioTeste
        val activation = ActivationController(
            MemoryActivationStore(),
            keys.verifier,
            { deviceId },
            MemoryClockStore(),
        ) { agoraRelogio }
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.trialToken(deviceId, inicioTeste, fimTeste)))
        }
        agoraRelogio = fimTeste.plusSeconds(5)
        ActivationRuntime.setForTest(activation)
        MessagingSettings(context).apply {
            operationalEnabled = false
            setListenerConnected(false)
            paused = true
        }
    }

    private fun preparaRoboAtivo(pausado: Boolean, comWhatsAppBusiness: Boolean) {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = preparaChaves()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationController(MemoryActivationStore(), keys.verifier) { deviceId }
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(activation)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        if (comWhatsAppBusiness) {
            shadowOf(context.packageManager).installPackage(
                PackageInfo().apply {
                    packageName = WHATSAPP_BUSINESS_PACKAGE
                    applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
                },
            )
        }
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = pausado
        }
    }

    private fun dadosProntos(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael Nogueira", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", diaReferencia.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun dadosSemProfissionalAtivo(): AppData = dadosProntos().copy(
        professionals = listOf(ProfessionalEntity("p1", "Rafael Nogueira", active = false)),
    )

    // ---- 1) AgendaScreen.kt — FreeSlotRow ("Livre até HH:mm") -------------------------------------------------------

    private fun medeAgendaHorarioLivre(escala: Float, onde: String) {
        val banco = abreBanco()
        mostrar(fontScale = escala) {
            AgendaScreen(db = banco, data = dadosProntos(), host = hostAgora())
        }
        esperar("horário livre apareceu") { descriptions().any { it == "09:00, livre até 18:00, agendar" } }
        confereTextoNaTela(::janelaPrincipal, "09:00", "$onde (hora inicial)")
        confereBotaoInteiro(
            ::janelaPrincipal,
            "Livre até 18:00",
            onde,
            rotulosExtras = listOf("+ Agendar"),
            descricao = "09:00, livre até 18:00, agendar",
        )
    }

    @Test
    fun `agenda horario livre em 360dp com letra 1_3x nao corta a hora`() =
        medeAgendaHorarioLivre(1.3f, "FreeSlotRow 360dp 1,3x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `agenda horario livre em 320dp com letra 1_3x nao corta a hora`() =
        medeAgendaHorarioLivre(1.3f, "FreeSlotRow 320dp 1,3x")

    // ---- 2) TeamSchedulePanel.kt — "Editar horário" e "Remover" -----------------------------------------------------

    private fun medeJornadaEditarERemover(escala: Float, onde: String) {
        val banco = abreBanco()
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        runBlocking {
            banco.dao().saveProfessional(profissional)
            banco.dao().saveWorkingHours(WorkingHoursEntity("w1", profissional.id, 1, 9 * 60, 18 * 60))
        }
        mostrar(fontScale = escala) {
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
        val editDesc = "Editar horário de Segunda-feira, 09:00–18:00"
        val removeDesc = "Remover horário de Segunda-feira, 09:00–18:00"
        esperar("expediente carregou") { descriptions().any { it == editDesc } && descriptions().any { it == removeDesc } }
        confereTextoNaTela(::janelaPrincipal, "09:00–18:00", "$onde (intervalo)")
        confereBotaoInteiro(::janelaPrincipal, "Editar horário", onde, descricao = editDesc)
        confereBotaoInteiro(::janelaPrincipal, "Remover", onde, descricao = removeDesc)
    }

    @Test
    fun `jornada editar horario e remover em 360dp com letra 2_0x ficam inteiros`() =
        medeJornadaEditarERemover(2.0f, "TeamSchedulePanel 360dp 2,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `jornada editar horario e remover em 320dp com letra 1_3x ficam inteiros`() =
        medeJornadaEditarERemover(1.3f, "TeamSchedulePanel 320dp 1,3x")

    // ---- 3) ActivationPanel.kt — Copiar / Enviar pelo WhatsApp e Colar / Ativar -------------------------------------

    private fun medeAtivacaoBotoes(escala: Float, onde: String) {
        preparaAtivacaoSemLicenca()
        mostrar(fontScale = escala) {
            ScreenColumn {
                ActivationPanel(playDistribution = false)
            }
        }
        esperar("painel de ativação carregou") {
            texts().any { it == "Enviar pelo WhatsApp" } && texts().any { it == "Ativar" }
        }
        confereBotaoInteiro(::janelaPrincipal, "Copiar", onde)
        confereBotaoInteiro(::janelaPrincipal, "Enviar pelo WhatsApp", onde)
        confereBotaoInteiro(::janelaPrincipal, "Colar", onde)
        confereBotaoInteiro(::janelaPrincipal, "Ativar", onde)
    }

    @Test
    fun `ativacao botoes em 360dp com letra 2_0x ficam inteiros na tela`() =
        medeAtivacaoBotoes(2.0f, "ActivationPanel 360dp 2,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `ativacao botoes em 320dp com letra 2_0x ficam inteiros na tela`() =
        medeAtivacaoBotoes(2.0f, "ActivationPanel 320dp 2,0x")

    // ---- 4) ConfirmacaoPilula.kt — "Cancelar" e "Desbloquear" -------------------------------------------------------

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `confirmacao pilula desbloquear em 320dp com letra 1_0x nao parte palavra`() {
        val titulo = ClientesTextos.desbloquearTitulo("Bruno Lima")
        mostrar(fontScale = 1.0f) {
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
        esperar("diálogo de confirmação abriu") { texts().any { it == titulo } }
        confereBotaoInteiro({ janelaDoDialogo(titulo) }, ClientesTextos.CANCELAR, "ConfirmacaoPilula 320dp 1,0x")
        confereBotaoInteiro({ janelaDoDialogo(titulo) }, ClientesTextos.BOTAO_DESBLOQUEAR, "ConfirmacaoPilula 320dp 1,0x")
    }

    // ---- 5) HojeScreen.kt — os quatro avisos de RobotStatusBanner ---------------------------------------------------

    private fun medeAvisoHoje(
        escala: Float,
        dados: AppData,
        textoAviso: String,
        rotuloAcao: String,
        onde: String,
    ) {
        val banco = abreBanco()
        mostrar(fontScale = escala) {
            HojeScreen(db = banco, data = dados, host = hostAgora())
        }
        esperar("aviso '$textoAviso' apareceu") {
            texts().any { it == textoAviso } && texts().any { it == rotuloAcao }
        }
        confereBotaoInteiro(::janelaPrincipal, textoAviso, onde, rotulosExtras = listOf(rotuloAcao))
    }

    @Test
    fun `hoje aviso ativacao vencida em 360dp com letra 1_3x nao parte palavra`() {
        assumeFalse("versão Play não mostra Enviar meu código", BuildConfig.PLAY_DISTRIBUTION)
        preparaRoboTesteVencido()
        medeAvisoHoje(
            escala = 1.3f,
            dados = dadosProntos(),
            textoAviso = TRIAL_EXPIRED_MESSAGE,
            rotuloAcao = "Enviar meu código",
            onde = "RobotStatusBanner ativação vencida 360dp 1,3x",
        )
    }

    @Test
    fun `hoje aviso ativacao vencida em 360dp com letra 2_0x nao parte palavra`() {
        assumeFalse("versão Play não mostra Enviar meu código", BuildConfig.PLAY_DISTRIBUTION)
        preparaRoboTesteVencido()
        medeAvisoHoje(
            escala = 2.0f,
            dados = dadosProntos(),
            textoAviso = TRIAL_EXPIRED_MESSAGE,
            rotuloAcao = "Enviar meu código",
            onde = "RobotStatusBanner ativação vencida 360dp 2,0x",
        )
    }

    @Test
    fun `hoje aviso falta cadastro em 360dp com letra 2_0x nao parte palavra`() {
        preparaRoboAtivo(pausado = false, comWhatsAppBusiness = true)
        medeAvisoHoje(
            escala = 2.0f,
            dados = dadosSemProfissionalAtivo(),
            textoAviso = "Sem nenhum profissional ativo, o robô não consegue marcar horário.",
            rotuloAcao = "Arrumar",
            onde = "RobotStatusBanner falta cadastro 360dp 2,0x",
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `hoje aviso instalar whatsapp business em 320dp com letra 2_0x nao parte palavra`() {
        preparaRoboAtivo(pausado = false, comWhatsAppBusiness = false)
        medeAvisoHoje(
            escala = 2.0f,
            dados = dadosProntos(),
            textoAviso = "Instale o WhatsApp Business para o robô responder",
            rotuloAcao = "Instalar",
            onde = "RobotStatusBanner instalar WhatsApp Business 320dp 2,0x",
        )
    }

    // ---- 6) OperationsHistoryPanel.kt — BookingPickerButton ---------------------------------------------------------

    private fun semeiaHorarioFuturo(banco: AppDatabase, nomeCliente: String): String {
        assumeNotNearMidnight(zone)
        val inicio = LocalDateTime.of(LocalDate.now(zone).plusDays(1), LocalTime.of(14, 30))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        runBlocking {
            banco.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            banco.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            banco.dao().saveClient(ClientEntity("c1", nomeCliente, "34992220001"))
            banco.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", inicio, inicio + 1_800_000L, "CONFIRMED"),
            )
        }
        return "Amanhã 14:30 · $nomeCliente"
    }

    @Test
    fun `historico escolher horario vazio em 360dp com letra 2_0x nao vira reticencias`() {
        val banco = abreBanco()
        semeiaHorarioFuturo(banco, "Caio")
        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("Histórico carregou") { texts().any { it == "Escolher horário" } }
        confereBotaoInteiro(::janelaPrincipal, "Escolher horário", "BookingPickerButton vazio 360dp 2,0x")
    }

    private fun medeHistoricoHorarioEscolhido(escala: Float, onde: String) {
        val banco = abreBanco()
        val resumo = semeiaHorarioFuturo(banco, "Caio")
        mostrar(fontScale = escala) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("Histórico carregou") { texts().any { it == "Escolher horário" } }
        val janelaAntes = rolarAteNoVisivel(::janelaPrincipal) { botaoDaJanelaOuNulo(it, "Escolher horário") }
        tocar(botaoDaJanela(janelaAntes, "Escolher horário"), "Escolher horário")
        esperar("seletor de horário abriu") { texts().any { it == "Amanhã às 14:30" } }
        clicar("Caio")
        esperar("horário escolhido apareceu") {
            texts().any { it == "Horário escolhido" } && texts().any { it == resumo }
        }
        confereBotaoInteiro(::janelaPrincipal, "Horário escolhido", onde, rotulosExtras = listOf(resumo))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `historico horario escolhido em 320dp com letra 1_0x mostra resumo inteiro`() =
        medeHistoricoHorarioEscolhido(1.0f, "BookingPickerButton escolhido 320dp 1,0x")

    @Test
    fun `historico horario escolhido em 360dp com letra 1_3x mostra resumo inteiro`() =
        medeHistoricoHorarioEscolhido(1.3f, "BookingPickerButton escolhido 360dp 1,3x")

    @Test
    fun `historico horario escolhido em 360dp com letra 2_0x mostra rotulo e resumo inteiros`() =
        medeHistoricoHorarioEscolhido(2.0f, "BookingPickerButton escolhido 360dp 2,0x")

    // ---- 7) AppShell.kt — barra de baixo ----------------------------------------------------------------------------

    private fun medeBarraInferior(escala: Float, onde: String): List<Float> {
        mostrar(fontScale = escala) {
            AppShell(
                state = AppNavigationState(destination = Destination.Tab(MainTab.BARBEARIA)),
                onStateChange = {},
            ) {
                Box(Modifier.fillMaxSize())
            }
        }
        val tamanhos = MainTab.entries.map { aba ->
            val layout = confereBotaoInteiro(::janelaPrincipal, aba.label, "$onde (${aba.label})").single()
            assertEquals("$onde: aba '${aba.label}' precisa caber em 1 linha", 1, layout.lineCount)
            layout.layoutInput.style.fontSize.value
        }
        assertEquals("$onde: as quatro abas devem usar o mesmo tamanho de letra ($tamanhos)", 1, tamanhos.toSet().size)
        return tamanhos
    }

    @Test
    fun `barra inferior em 360dp com letra 2_0x cabe em uma linha com mesmo tamanho`() {
        medeBarraInferior(2.0f, "AppShell barra inferior 360dp 2,0x")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `barra inferior em 320dp com letra 2_0x cabe em uma linha com mesmo tamanho`() {
        medeBarraInferior(2.0f, "AppShell barra inferior 320dp 2,0x")
    }

    // ---- 8) Nomes que sumiam atrás de reticências -------------------------------------------------------------------

    private fun medeListaDoSalao(escala: Float, nome: String, etiqueta: String?, secao: BarbeariaSection, onde: String) {
        val banco = abreBanco()
        val dados = dadosProntos().copy(
            services = listOf(ServiceEntity("s1", if (secao == BarbeariaSection.SERVICOS) nome else "Corte", 30, 12_000L, active = secao == BarbeariaSection.EQUIPE || etiqueta == null)),
            professionals = listOf(ProfessionalEntity("p1", if (secao == BarbeariaSection.EQUIPE) nome else "Juliana", active = secao == BarbeariaSection.SERVICOS || etiqueta == null)),
            professionalServicesLoaded = true,
        )
        mostrar(fontScale = escala) {
            BarbeariaScreen(db = banco, data = dados, host = hostAgora(), section = secao)
        }
        esperar("'$nome' apareceu") { texts().any { it == nome } }
        confereBotaoInteiro(::janelaPrincipal, nome, onde, rotulosExtras = listOfNotNull(etiqueta))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `servico ativo em 320dp com letra 1_0x mostra o nome inteiro`() =
        medeListaDoSalao(1.0f, "Depilação perna inteira", null, BarbeariaSection.SERVICOS, "ServiceRow ativo 320dp 1,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `servico inativo em 320dp com letra 1_0x mostra o nome inteiro`() =
        medeListaDoSalao(1.0f, "Corte masculino", "Inativo", BarbeariaSection.SERVICOS, "ServiceRow inativo 320dp 1,0x")

    @Test
    fun `servico ativo em 360dp com letra 1_3x mostra o nome inteiro`() =
        medeListaDoSalao(1.3f, "Depilação perna inteira", null, BarbeariaSection.SERVICOS, "ServiceRow ativo 360dp 1,3x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `profissional pausado em 320dp com letra 1_0x mostra o nome inteiro`() =
        medeListaDoSalao(1.0f, "Camila Silva", "Pausado", BarbeariaSection.EQUIPE, "ProfessionalRow pausado 320dp 1,0x")

    @Test
    fun `profissional pausado em 360dp com letra 1_3x mostra o nome inteiro`() =
        medeListaDoSalao(1.3f, "Camila Silva", "Pausado", BarbeariaSection.EQUIPE, "ProfessionalRow pausado 360dp 1,3x")

    private fun medeNovoAgendamento(escala: Float, onde: String) {
        val banco = abreBanco()
        val cliente = "Maria Clara Oliveira"
        val profissional = "Fernanda Oliveira"
        val dados = dadosProntos().copy(
            clients = listOf(ClientEntity("c1", cliente, "34992220001")),
            professionals = listOf(ProfessionalEntity("p1", profissional, active = true)),
            professionalServicesLoaded = true,
        )
        mostrar(fontScale = escala) {
            NovoAgendamentoScreen(db = banco, data = dados, host = hostAgora(), args = Destination.NovoAgendamento(), onBack = {})
        }
        esperar("cliente na lista") { texts().any { it == cliente } }
        confereBotaoInteiro(::janelaPrincipal, cliente, "$onde (na lista)", rotulosExtras = listOf(formatPhone("34992220001")))
        confereBotaoInteiro(::janelaPrincipal, profissional, "$onde (com quem)")
        rolarAteNoVisivel(::janelaPrincipal) { botaoDaJanelaOuNulo(it, cliente) }
        clicar(cliente)
        esperar("cliente escolhido") { texts().any { it == "Trocar" } }
        confereTextoNaTela(::janelaPrincipal, cliente, "$onde (escolhido)")
    }

    private fun rolavelHorizontal(raiz: SemanticsNode): SemanticsNode? =
        raiz.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.ScrollBy) &&
                no.config.contains(SemanticsProperties.HorizontalScrollAxisRange)
        }

    private fun chipDaJanelaOuNulo(janela: JanelaMedida, rotulo: String): SemanticsNode? =
        janela.root.walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.contains(SemanticsProperties.Selected) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        }

    private fun rolarHorizontalAteChipVisivel(
        obterJanela: () -> JanelaMedida,
        rotulo: String,
    ): JanelaMedida {
        for (passo in 0 until 20) {
            val janela = obterJanela()
            val chip = chipDaJanelaOuNulo(janela, rotulo) ?: break
            val rolavel = rolavelHorizontal(janela.root)
            val dentroDeRolavel = rolavel != null && descendenteOuProprio(rolavel, chip)
            val visivelEsq = if (dentroDeRolavel) maxOf(0f, rolavel!!.positionInRoot.x) else 0f
            val visivelDir = if (dentroDeRolavel) {
                minOf(janela.larguraJanela, rolavel!!.positionInRoot.x + rolavel.size.width)
            } else {
                janela.larguraJanela
            }
            val esq = chip.positionInRoot.x
            val dir = esq + chip.size.width
            if (chip.size.width > 0 && esq >= visivelEsq - 1f && dir <= visivelDir + 1f) {
                return janela
            }
            if (!dentroDeRolavel) break
            val eixo = rolavel!!.config[SemanticsProperties.HorizontalScrollAxisRange]
            val delta = if (esq < visivelEsq - 1f) {
                if (eixo.value() <= 0.01f) break
                -maxOf(64f * density, visivelEsq - esq + 16f * density)
            } else {
                if (eixo.maxValue() - eixo.value() <= 0.01f) break
                maxOf(64f * density, dir - visivelDir + 16f * density)
            }
            val rolou = rolavel.config[SemanticsActions.ScrollBy].action?.invoke(delta, 0f) == true
            if (!rolou) break
            settle()
        }
        return obterJanela()
    }

    private fun confereChipSugestaoInteiro(nome: String, momento: String) {
        val obterJanela = { janelaDoDialogo("Novo serviço") }
        rolarAteNoVisivel(obterJanela) { chipDaJanelaOuNulo(it, nome) }
        val janela = rolarHorizontalAteChipVisivel(obterJanela, nome)
        val chip = chipDaJanelaOuNulo(janela, nome)
            ?: error("nenhum chip '$nome' na folha Novo serviço ($momento); textos: ${texts()}")
        confereDentroDaTela(janela, chip, "ServiceSuggestionsStrip $momento (chip '$nome')")
        assertTrue(
            "ServiceSuggestionsStrip $momento: chip '$nome' precisa ter altura >= 48dp (altura=${chip.size.height / density}dp)",
            chip.size.height >= 47.5f * density,
        )
        val textoNo = textoDoBotao(janela, chip, nome)
        confereTextoInteiro(textoNo, "ServiceSuggestionsStrip $momento ('$nome')")
        confereDentroDoBotao(chip, textoNo, "ServiceSuggestionsStrip $momento ('$nome')")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `sugestoes de servico em 320dp com letra 2_0x ficam inteiras antes e depois de selecionar`() {
        val banco = abreBanco()
        val alvos = setOf("Sobrancelha com henna", "Depilação perna inteira")
        val jaCadastrados = salonServiceSuggestions()
            .filter { it.name !in alvos }
            .mapIndexed { idx, sug -> ServiceEntity("s-pre-$idx", sug.name, sug.durationMinutes, 5_000L, active = true) }
        val dados = dadosProntos().copy(
            services = jaCadastrados,
            professionalServicesLoaded = true,
        )
        mostrar(fontScale = 2.0f) {
            BarbeariaScreen(db = banco, data = dados, host = hostAgora(), section = BarbeariaSection.SERVICOS)
        }
        esperar("botão Adicionar serviço apareceu") { descriptions().any { it == "Adicionar serviço" } }
        tocar(botaoDaJanelaPorDescricao(janelaPrincipal(), "Adicionar serviço"), "Adicionar serviço")
        esperar("folha Novo serviço abriu") {
            texts().any { it == "Novo serviço" } && texts().any { it == "Sobrancelha com henna" }
        }

        listOf("Sobrancelha com henna", "Depilação perna inteira").forEach { sugestao ->
            confereChipSugestaoInteiro(sugestao, "antes de selecionar")
            val janelaAntes = rolarHorizontalAteChipVisivel({ janelaDoDialogo("Novo serviço") }, sugestao)
            val chipAntes = checkNotNull(chipDaJanelaOuNulo(janelaAntes, sugestao))
            tocar(chipAntes, sugestao)
            val janelaDepois = rolarHorizontalAteChipVisivel({ janelaDoDialogo("Novo serviço") }, sugestao)
            val chipDepois = checkNotNull(chipDaJanelaOuNulo(janelaDepois, sugestao))
            assertEquals(
                "chip '$sugestao' precisa ficar selecionado após o toque",
                true,
                chipDepois.config.getOrNull(SemanticsProperties.Selected),
            )
            confereChipSugestaoInteiro(sugestao, "depois de selecionar")
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `novo agendamento horarios livres de profissional longa em 320dp com letra 2_0x aparece inteiro`() {
        val banco = abreBanco()
        val profissional = "Maria Clara de Oliveira Albuquerque"
        val dados = dadosProntos().copy(
            professionals = listOf(ProfessionalEntity("p1", profissional, active = true)),
            professionalServicesLoaded = true,
        )
        mostrar(fontScale = 2.0f) {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(professionalId = "p1"),
                onBack = {},
            )
        }
        val esperado = "Horários livres de $profissional"
        esperar("cabeçalho de horários livres apareceu") { texts().any { it == esperado } }
        confereTextoNaTela(::janelaPrincipal, esperado, "NovoAgendamento horários livres 320dp 2,0x")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `novo agendamento em 320dp com letra 1_0x mostra o nome do cliente inteiro`() =
        medeNovoAgendamento(1.0f, "NovoAgendamento 320dp 1,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `novo agendamento em 320dp com letra 2_0x mostra nome e telefone inteiros`() =
        medeNovoAgendamento(2.0f, "NovoAgendamento 320dp 2,0x")

    private fun medeCartaoCancelado(escala: Float, onde: String) {
        val inicio = agoraAgenda + 3_600_000L
        val item = AgendaAppointmentItem(
            id = "a1",
            date = diaReferencia,
            startsAt = LocalTime.of(9, 0),
            endsAt = LocalTime.of(9, 30),
            startsAtEpochMs = inicio,
            endsAtEpochMs = inicio + 1_800_000L,
            durationMinutes = 30,
            clientName = "Maria Clara Oliveira",
            serviceName = "Design de sobrancelha",
            professionalName = "Fernanda",
            priceCents = 4_500L,
            isCancelled = true,
            isPast = true,
            isNextUp = false,
        )
        mostrar(fontScale = escala) {
            ScreenColumn { AppointmentCard(item = item, enabled = true, onClick = {}) }
        }
        listOf("Maria Clara Oliveira", "Design de sobrancelha · Fernanda · já passou", "Cancelado").forEach {
            confereTextoNaTela(::janelaPrincipal, it, onde)
        }
    }

    @Test
    fun `agenda cancelado em 360dp com letra 1_0x mostra o nome inteiro`() =
        medeCartaoCancelado(1.0f, "AppointmentCard 360dp 1,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `agenda cancelado em 320dp com letra 2_0x mostra o texto inteiro`() =
        medeCartaoCancelado(2.0f, "AppointmentCard 320dp 2,0x")

    private fun medeTituloInstalacao(escala: Float, onde: String) {
        mostrar(fontScale = escala) {
            SubHeader("Instalação", onBack = {}) {
                OutlinedButton(onClick = {}, contentPadding = PaddingValues(horizontal = 16.dp)) { Text("Ajuda") }
            }
        }
        confereTextoNaTela(::janelaPrincipal, "Instalação", onde)
        confereBotaoInteiro(::janelaPrincipal, "Ajuda", onde)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `titulo Instalacao em 320dp com letra 1_3x nao parte a palavra`() =
        medeTituloInstalacao(1.3f, "SubHeader 320dp 1,3x")

    @Test
    fun `titulo Instalacao em 360dp com letra 2_0x nao parte a palavra`() =
        medeTituloInstalacao(2.0f, "SubHeader 360dp 2,0x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `SubHeader com acao que desce em 320dp com letra 2_0x deixa vao de 8dp abaixo do titulo`() {
        mostrar(fontScale = 2.0f) {
            SubHeader("Instalação", onBack = {}) {
                OutlinedButton(onClick = {}, contentPadding = PaddingValues(horizontal = 16.dp)) { Text("Ver orientações") }
            }
        }
        val janela = janelaPrincipal()
        val titulo = textoDaJanela(janela, "Instalação")
        val botao = botaoDaJanela(janela, "Ver orientações")
        val densidade = activity.resources.displayMetrics.density
        assertTrue(
            "quando a ação desce no SubHeader, deve manter vão de 8dp: titulo=${titulo.boundsInRoot} botao=${botao.boundsInRoot}",
            botao.boundsInRoot.top >= titulo.boundsInRoot.bottom + 8f * densidade - 1f,
        )
    }

    @Test
    fun `InstalacaoPill com varias linhas em largura estreita mantem respiro vertical de 4dp`() {
        mostrar(fontScale = 2.0f) {
            Box(Modifier.width(160.dp)) {
                InstalacaoPill(onClick = {}, label = "Abrir ajustes agora")
            }
        }
        val janela = janelaPrincipal()
        val pilula = botaoDaJanela(janela, "Abrir ajustes agora")
        val texto = textoDaJanela(janela, "Abrir ajustes agora")
        val densidade = activity.resources.displayMetrics.density
        assertTrue(
            "a pílula deveria quebrar linha e passar de 48dp: ${pilula.boundsInRoot}",
            pilula.boundsInRoot.height > 48f * densidade,
        )
        assertTrue(
            "respiro superior da pílula menor que 4dp: pilula=${pilula.boundsInRoot} texto=${texto.boundsInRoot}",
            texto.boundsInRoot.top >= pilula.boundsInRoot.top + 4f * densidade - 1f,
        )
        assertTrue(
            "respiro inferior da pílula menor que 4dp: pilula=${pilula.boundsInRoot} texto=${texto.boundsInRoot}",
            pilula.boundsInRoot.bottom >= texto.boundsInRoot.bottom + 4f * densidade - 1f,
        )
    }

    @Test
    fun `exemplo de mensagem em 360dp com letra 2_0x aparece inteiro`() {
        val exemplo = "Olá! Que bom ter você no nosso salão."
        mostrar(fontScale = 2.0f) {
            ScreenColumn { MensagensRadioCard("Mais formal", exemplo, selected = false, enabled = true, onSelect = {}) }
        }
        confereTextoNaTela(::janelaPrincipal, exemplo, "MensagensRadioCard 360dp 2,0x")
    }

    // ---- Controle a 411 dp com letra 1,0: itens 2, 4 e 5 continuam lado a lado -------------------------------------

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h800dp-xhdpi")
    fun `em 411dp com letra 1_0x itens 2 4 e 5 continuam lado a lado`() {
        val banco = abreBanco()
        val profissional = ProfessionalEntity("p1", "Rafael Nogueira", active = true)
        runBlocking {
            banco.dao().saveProfessional(profissional)
            banco.dao().saveWorkingHours(WorkingHoursEntity("w1", profissional.id, 1, 9 * 60, 18 * 60))
        }
        val tituloPilula = ClientesTextos.desbloquearTitulo("Bruno Lima")
        var cena by mutableIntStateOf(0)

        mostrar(fontScale = 1.0f) {
            when (cena) {
                0 -> ScreenColumn {
                    TeamSchedulePanel(
                        db = banco,
                        professionals = listOf(profissional),
                        zone = zone,
                        busy = false,
                        execute = {},
                        initialProfessionalId = profissional.id,
                    )
                }
                1 -> ConfirmacaoPilula(
                    titulo = tituloPilula,
                    mensagem = ClientesTextos.DESBLOQUEAR_AVISO,
                    confirmar = ClientesTextos.BOTAO_DESBLOQUEAR,
                    destrutiva = false,
                    ocupado = false,
                    onConfirmar = {},
                    onCancelar = {},
                )
                2 -> key("aviso-ativacao") { HojeScreen(db = banco, data = dadosProntos(), host = hostAgora()) }
                3 -> key("aviso-whatsapp") { HojeScreen(db = banco, data = dadosProntos(), host = hostAgora()) }
                4 -> key("aviso-cadastro") { HojeScreen(db = banco, data = dadosSemProfissionalAtivo(), host = hostAgora()) }
                else -> key("aviso-desligado") { HojeScreen(db = banco, data = dadosProntos(), host = hostAgora()) }
            }
        }

        // Item 2: "Editar horário" e "Remover" lado a lado.
        val editDesc = "Editar horário de Segunda-feira, 09:00–18:00"
        val removeDesc = "Remover horário de Segunda-feira, 09:00–18:00"
        esperar("expediente em 411dp carregou") { descriptions().any { it == editDesc } && descriptions().any { it == removeDesc } }
        val janelaJornada = rolarAteNoVisivel(::janelaPrincipal) { botaoDaJanelaPorDescricaoOuNulo(it, editDesc) }
        confereAoLado(
            botaoDaJanelaPorDescricao(janelaJornada, editDesc),
            botaoDaJanelaPorDescricao(janelaJornada, removeDesc),
            "item 2 em 411dp 1,0x",
        )

        // Item 4: "Cancelar" e "Desbloquear" lado a lado.
        cena = 1
        settle()
        esperar("diálogo da pílula abriu em 411dp") { texts().any { it == tituloPilula } }
        val dialogo = janelaDoDialogo(tituloPilula)
        confereAoLado(
            botaoDaJanela(dialogo, ClientesTextos.CANCELAR),
            botaoDaJanela(dialogo, ClientesTextos.BOTAO_DESBLOQUEAR),
            "item 4 em 411dp 1,0x",
        )

        // Item 5: os quatro avisos de RobotStatusBanner com texto e ação lado a lado.
        preparaRoboTesteVencido()
        cena = 2
        settle()
        val acaoAtivacao = if (BuildConfig.PLAY_DISTRIBUTION) "Ativar" else "Enviar meu código"
        esperar("aviso ativação vencida em 411dp") { texts().any { it == TRIAL_EXPIRED_MESSAGE } && texts().any { it == acaoAtivacao } }
        val janelaAtivacao = janelaPrincipal()
        confereAoLado(
            textoDaJanela(janelaAtivacao, TRIAL_EXPIRED_MESSAGE),
            textoDaJanela(janelaAtivacao, acaoAtivacao),
            "item 5 ativação vencida em 411dp 1,0x",
        )

        // Testa antes de instalar o WhatsApp Business no PackageManager do sandbox.
        preparaRoboAtivo(pausado = false, comWhatsAppBusiness = false)
        cena = 3
        settle()
        val avisoWhatsapp = "Instale o WhatsApp Business para o robô responder"
        esperar("aviso WhatsApp Business em 411dp") { texts().any { it == avisoWhatsapp } && texts().any { it == "Instalar" } }
        val janelaWhatsapp = janelaPrincipal()
        confereAoLado(
            textoDaJanela(janelaWhatsapp, avisoWhatsapp),
            textoDaJanela(janelaWhatsapp, "Instalar"),
            "item 5 WhatsApp Business em 411dp 1,0x",
        )

        preparaRoboAtivo(pausado = false, comWhatsAppBusiness = true)
        cena = 4
        settle()
        val avisoCadastro = "Sem nenhum profissional ativo, o robô não consegue marcar horário."
        esperar("aviso falta cadastro em 411dp") { texts().any { it == avisoCadastro } && texts().any { it == "Arrumar" } }
        val janelaCadastro = janelaPrincipal()
        confereAoLado(
            textoDaJanela(janelaCadastro, avisoCadastro),
            textoDaJanela(janelaCadastro, "Arrumar"),
            "item 5 falta cadastro em 411dp 1,0x",
        )

        preparaRoboAtivo(pausado = true, comWhatsAppBusiness = true)
        cena = 5
        settle()
        val avisoDesligado = "Robô desligado no WhatsApp"
        esperar("aviso desligado em 411dp") { texts().any { it == avisoDesligado } && texts().any { it == "Ligar" } }
        val janelaDesligado = janelaPrincipal()
        confereAoLado(
            textoDaJanela(janelaDesligado, avisoDesligado),
            textoDaJanela(janelaDesligado, "Ligar"),
            "item 5 robô desligado em 411dp 1,0x",
        )
    }
}
