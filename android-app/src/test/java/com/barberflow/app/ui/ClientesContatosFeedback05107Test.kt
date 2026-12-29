package com.barberflow.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.ERASE_PREFERENCES_CLEANUP_NOTICE
import com.barberflow.app.RESTORE_PREFERENCES_CLEANUP_NOTICE
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.FabOuAvisoDesfazer
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões do lote 05107 (Clientes + FeedbackBanner):
 * - AvisoDesfazer + ClientesScreen: após o tempo de 10 s vencer, um toque imediato na janela antes da recomposição
 *   não dispara desfazer nem exibe o aviso falso [ClientesTextos.DESFAZER_RECUSADO].
 * - FeedbackBanner: em tela estreita/baixa (320dp, fonte 2,0x ou teclado aberto), textos longos como
 *   [RESTORE_PREFERENCES_CLEANUP_NOTICE] respeitam a altura disponível sem cortar o topo, expõem rolagem vertical
 *   e mantêm o toque para fechar e a semântica intactos.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesContatosFeedback05107Test : ClientesScreenTestBase() {

    private fun verticalScrollableOrNull(): SemanticsNode? =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    @Test(timeout = 30_000)
    fun `AvisoDesfazer blocks stale undo tap after timeout and stays disabled across reabilitarDesfazer until new notice`() {
        var aviso by mutableStateOf<String?>("Bruno Lima bloqueado.")
        var avisoId by mutableIntStateOf(0)
        var reabilitarDesfazer by mutableIntStateOf(0)
        var desfez = 0
        var sumiu = 0
        val portoes = mutableListOf<CompletableDeferred<Unit>>()

        mostrar {
            FabOuAvisoDesfazer(
                aviso = aviso,
                avisoId = avisoId,
                reabilitarDesfazer = reabilitarDesfazer,
                onDesfazer = { desfez++ },
                // Não limpa aviso aqui para exercitar diretamente a faixa após sumir() ter sido chamado.
                onSumir = { sumiu++ },
                fab = { Text("Novo cliente") },
                modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                esperar = {
                    val portao = CompletableDeferred<Unit>().also { portoes += it }
                    portao.await()
                },
            )
        }

        val botaoAntes = clickableWithText(ClientesTextos.DESFAZER)
        assertTrue("Desfazer começa habilitado antes do vencimento", botaoAntes.isEnabled())
        val onClickAntes = requireNotNull(botaoAntes.config.getOrNull(SemanticsActions.OnClick)?.action)

        // Tempo vence: expirado = true e sumir() chamado.
        portoes[0].complete(Unit)
        settle()
        assertEquals("sumir precisa rodar uma vez ao vencer o tempo", 1, sumiu)

        // Simula o clique na janela de 1 quadro usando a ação capturada antes da recomposição.
        onClickAntes.invoke()
        settle()
        assertEquals("toque na janela pós-vencimento não pode chamar onDesfazer", 0, desfez)

        // Após recompor, o botão também fica desabilitado e recusa acionamento direto do leitor de tela.
        val botaoDepois = clickableWithText(ClientesTextos.DESFAZER)
        assertFalse("Desfazer precisa ficar desabilitado após vencer o tempo", botaoDepois.isEnabled())
        botaoDepois.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals("acionamento direto após recomposição não pode chamar onDesfazer", 0, desfez)

        // Incrementar reabilitarDesfazer após expiração não pode reativar uma faixa já vencida.
        reabilitarDesfazer += 1
        settle()
        assertFalse("reabilitarDesfazer não pode reabilitar aviso já expirado", clickableWithText(ClientesTextos.DESFAZER).isEnabled())
        onClickAntes.invoke()
        settle()
        assertEquals(0, desfez)

        // Um aviso novo reinicia a flag expirado e volta a aceitar o toque normalmente.
        aviso = "Renato Dias bloqueado."
        avisoId += 1
        settle()
        assertTrue("aviso novo precisa reabilitar Desfazer", clickableWithText(ClientesTextos.DESFAZER).isEnabled())
        clicar(ClientesTextos.DESFAZER)
        assertEquals("aviso novo deve disparar onDesfazer uma vez", 1, desfez)
    }

    @Test(timeout = 30_000)
    fun `ClientesScreen ignores stale undo tap after timeout and does not show DESFAZER_RECUSADO`() {
        semearElenco()
        val portao = CompletableDeferred<Unit>()
        relogioDaFaixa = { portao.await() }
        abrirTela()
        bloquearBruno()

        val mensagensAntes = mensagens.size
        val onClickAntes = requireNotNull(
            clickableWithText(ClientesTextos.DESFAZER).config.getOrNull(SemanticsActions.OnClick)?.action,
        )

        portao.complete(Unit)
        esperar("a faixa Desfazer sumiu ao vencer o tempo") { !texts().contains(ClientesTextos.DESFAZER) }

        // Simula clique tardio na referência anterior da faixa depois que onSumir zerou aviso e fotos.
        onClickAntes.invoke()
        settle()
        Thread.sleep(100)
        settle()

        assertTrue(
            "toque após vencimento não pode exibir DESFAZER_RECUSADO; avisos=$avisosDoTopo",
            avisosDoTopo.isEmpty(),
        )
        assertEquals(
            "toque vencido não pode concluir nova ação no host; mensagens=$mensagens",
            mensagensAntes,
            mensagens.size,
        )
        assertTrue("Bruno continua bloqueado", binding(conversaBruno.conversationId)?.blocked == true)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `FeedbackBanner caps height, scrolls vertically and dismisses on tap for long notice at 320dp 2x`() {
        var dismissals = 0
        var containerHeightPx = 0
        val tag = "feedback-banner-05107"

        mostrar(fontScale = 2.0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { containerHeightPx = it.height },
            ) {
                FeedbackBanner(
                    message = RESTORE_PREFERENCES_CLEANUP_NOTICE,
                    kind = FeedbackKind.WARNING,
                    onDismiss = { dismissals++ },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .imePadding()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp)
                        .semantics { testTag = tag },
                )
            }
        }

        val rootBounds = roots().first().boundsInRoot
        val banner = allNodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag
        } ?: error("FeedbackBanner com testTag '$tag' não encontrado")

        assertEquals("FeedbackBanner deve preservar Role.Button", Role.Button, banner.role())
        assertEquals(
            "FeedbackBanner WARNING deve preservar LiveRegionMode.Polite",
            LiveRegionMode.Polite,
            banner.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue("container precisa ter altura medida", containerHeightPx > 0)
        assertTrue(
            "altura do banner (${banner.size.height}px) não pode passar da área disponível (${containerHeightPx}px)",
            banner.size.height <= containerHeightPx,
        )
        assertTrue(
            "altura do banner (${banner.heightDp()}dp) precisa respeitar o teto seguro na tela 640dp",
            banner.heightDp() <= 640f * 0.45f + 1f,
        )
        assertTrue(
            "topo e base do banner precisam ficar dentro da tela (${banner.boundsInRoot} em $rootBounds)",
            banner.boundsInRoot.top >= rootBounds.top - 0.5f && banner.boundsInRoot.bottom <= rootBounds.bottom + 0.5f,
        )

        val textLayout = layoutMedido(textoSolto(RESTORE_PREFERENCES_CLEANUP_NOTICE))
        assertFalse("texto dentro do banner rolável não pode truncar verticalmente", textLayout.didOverflowHeight)
        assertEquals(
            "todo o aviso longo precisa estar medido para leitura com rolagem",
            RESTORE_PREFERENCES_CLEANUP_NOTICE.length,
            textLayout.getLineEnd(textLayout.lineCount - 1),
        )

        val scrollable = requireNotNull(verticalScrollableOrNull()) {
            "FeedbackBanner longo em 320dp 2x precisa expor rolagem vertical"
        }
        val axisBefore = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(
            "aviso longo em 320dp 2x precisa ter folga de rolagem (maxValue=${axisBefore.maxValue()})",
            axisBefore.maxValue() > 0f,
        )
        assertEquals("rolagem deve iniciar no topo", 0f, axisBefore.value(), 0.5f)

        val scrollStep = minOf(120f, axisBefore.maxValue())
        assertTrue(
            "ScrollBy no FeedbackBanner precisa ser aceito",
            scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, scrollStep) == true,
        )
        repeat(3) { settle() }
        val valueAfter = requireNotNull(verticalScrollableOrNull())
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertTrue("posição de rolagem deveria avançar (veio $valueAfter)", valueAfter > 0f)

        tocar(clickableWithText(RESTORE_PREFERENCES_CLEANUP_NOTICE), "FeedbackBanner longo")
        assertEquals("toque no banner precisa continuar chamando onDismiss", 1, dismissals)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `FeedbackBanner respects tight space above open IME keyboard and resets scroll on new message`() {
        var message by mutableStateOf(RESTORE_PREFERENCES_CLEANUP_NOTICE)
        var dismissals = 0

        mostrar(fontScale = 2.0f) {
            Box(Modifier.fillMaxSize()) {
                FeedbackBanner(
                    message = message,
                    kind = FeedbackKind.ERROR,
                    onDismiss = { dismissals++ },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .imePadding()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp + 120.dp),
                )
            }
        }

        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        settle()
        val imePx = (280f * density).toInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
            .build()
        activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()

        val rootBounds = roots().first().boundsInRoot
        val topoDoTeclado = rootBounds.bottom - imePx
        val banner = clickableWithText(RESTORE_PREFERENCES_CLEANUP_NOTICE)
        assertEquals(
            "FeedbackBanner ERROR deve preservar LiveRegionMode.Assertive",
            LiveRegionMode.Assertive,
            banner.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue(
            "banner precisa caber acima do teclado (${banner.boundsInRoot}, teclado=$topoDoTeclado)",
            banner.boundsInRoot.bottom <= topoDoTeclado + 1f,
        )
        assertTrue(
            "topo do banner não pode estourar acima da janela (${banner.boundsInRoot} em $rootBounds)",
            banner.boundsInRoot.top >= rootBounds.top - 0.5f,
        )
        assertTrue(
            "banner precisa se limitar ao espaço disponível acima do teclado e reserva (veio ${banner.heightDp()}dp)",
            banner.heightDp() <= 210f,
        )

        val scrollable = requireNotNull(verticalScrollableOrNull())
        val axisBefore = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("com teclado aberto o aviso longo precisa rolar (maxValue=${axisBefore.maxValue()})", axisBefore.maxValue() > 0f)
        assertTrue(
            scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(120f, axisBefore.maxValue())) == true,
        )
        repeat(3) { settle() }
        assertTrue(
            "rolagem deveria avançar com teclado aberto",
            requireNotNull(verticalScrollableOrNull()).config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f,
        )

        // Trocar para outro aviso longo reinicia a rolagem no topo (LaunchedEffect(message)).
        message = ERASE_PREFERENCES_CLEANUP_NOTICE
        settle()
        val axisNextLong = requireNotNull(verticalScrollableOrNull()).config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(
            "segundo aviso longo também precisa ter folga de rolagem (maxValue=${axisNextLong.maxValue()})",
            axisNextLong.maxValue() > 0f,
        )
        assertEquals("troca para novo aviso longo deve resetar a rolagem para o topo", 0f, axisNextLong.value(), 0.5f)

        // Trocar para um aviso curto mantém altura normal sem encolher nem inflar e sem folga de rolagem.
        message = "Salvo."
        settle()
        val shortBanner = clickableWithText("Salvo.")
        assertTrue(
            "aviso curto mantém altura natural >= 48dp e compacta; veio ${shortBanner.heightDp()}dp",
            shortBanner.heightDp() >= 47.5f && shortBanner.heightDp() <= 100f,
        )
        val axisShort = requireNotNull(verticalScrollableOrNull()).config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals("aviso curto deve ficar no topo", 0f, axisShort.value(), 0.5f)
        assertEquals("aviso curto não precisa rolar", 0f, axisShort.maxValue(), 0.5f)

        tocar(shortBanner, "FeedbackBanner curto")
        assertEquals(1, dismissals)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `FeedbackBanner inside unbounded verticalScroll parent does not crash and caps height`() {
        var dismissals = 0

        mostrar(fontScale = 2.0f) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                FeedbackBanner(
                    message = RESTORE_PREFERENCES_CLEANUP_NOTICE,
                    kind = FeedbackKind.WARNING,
                    onDismiss = { dismissals++ },
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }

        val banner = clickableWithText(RESTORE_PREFERENCES_CLEANUP_NOTICE)
        assertTrue(
            "banner em pai sem limite vertical precisa respeitar o teto da tela; veio ${banner.heightDp()}dp",
            banner.heightDp() <= 640f * 0.45f + 1f,
        )
        tocar(banner, "FeedbackBanner sem limite vertical")
        assertEquals(1, dismissals)
    }
}
