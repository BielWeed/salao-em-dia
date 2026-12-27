package com.barberflow.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.Destination
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val TEST_BANNER_MESSAGE = "Aviso de teste"
private const val NOVO_AGENDAMENTO_EMPTY_SUMMARY = "Escolha cliente, serviço, profissional e horário"

/**
 * Reserva dinâmica do [FeedbackBanner] via [LocalFeedbackBottomReserve] (lote 0.5.100-feedback-banner):
 * - HojeScreen e AgendaScreen reservam (fabHeightDp - 16.dp) + 8.dp para o banner ficar 8.dp acima do topo do FAB.
 * - ClientesScreen reserva (alturaDoPeDp - 16.dp) + 8.dp com o FAB "Novo cliente", preserva alturaDoPeDp + 8.dp
 *   com a faixa "Desfazer", publica 0.dp quando a lista está vazia sem aviso e zera no onDispose.
 * - NovoAgendamentoScreen reserva (footerHeightDp - 8.dp) com rodapé fixo (!scrollFooter), publica 0.dp quando
 *   scrollFooter = true (paisagem baixa, fonte >= 1.5x em h <= 640, teclado IME aberto) e zera no onDispose.
 * - Todas as 4 telas toleram LocalFeedbackBottomReserve == null sem erro.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class FeedbackBannerReserve05100Test : ClientesScreenTestBase() {

    @Before
    fun preparaRelogios() {
        hojeNowEpochMs = { agora }
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogios() {
        hojeNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun settleReserve() {
        repeat(2) { settle() }
    }

    private fun mostrarComReserva(
        reserve: MutableState<Dp>,
        fontScale: Float? = null,
        showBanner: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        mostrar(fontScale = fontScale) {
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalFeedbackBottomReserve provides reserve) {
                    content()
                }
                if (showBanner) {
                    FeedbackBanner(
                        message = TEST_BANNER_MESSAGE,
                        kind = FeedbackKind.WARNING,
                        onDismiss = {},
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .imePadding()
                            .padding(start = 24.dp, end = 24.dp, bottom = 16.dp + reserve.value),
                    )
                }
            }
        }
        settleReserve()
    }

    private fun assertBannerAboveFab(reserve: MutableState<Dp>, fabLabel: String, screenName: String) {
        val fabNode = clickableWithText(fabLabel)
        val bannerNode = clickableWithText(TEST_BANNER_MESSAGE)
        val fabHeightDp = fabNode.heightDp()
        val expectedReserveDp = fabHeightDp + 8f
        assertTrue(
            "$screenName: reserve (${reserve.value}) deveria ser ${expectedReserveDp}dp (fabHeight=${fabHeightDp}dp + 8dp)",
            abs(reserve.value.value - expectedReserveDp) <= 1.5f,
        )
        assertTrue(
            "$screenName: banner (${bannerNode.boundsInRoot}) não pode cobrir o FAB (${fabNode.boundsInRoot})",
            bannerNode.boundsInRoot.bottom <= fabNode.boundsInRoot.top + 0.5f,
        )
        val gapDp = (fabNode.boundsInRoot.top - bannerNode.boundsInRoot.bottom) / density
        assertTrue(
            "$screenName: folga acima do FAB deveria ser 8dp (veio ${gapDp}dp)",
            abs(gapDp - 8f) <= 1.5f,
        )
    }

    private fun abrirClientesComReserva(reserve: MutableState<Dp>, fontScale: Float? = null) {
        dados = lerDados(carregado = true)
        mostrarComReserva(reserve = reserve, fontScale = fontScale) {
            val atuais = dados
            if (atuais != null && telaVisivel) {
                ClientesTela(
                    db = db,
                    data = atuais,
                    host = hostTela(),
                    robot = robo,
                    esperarAviso = { relogioDaFaixa(it) },
                    abrirComVoce = pedidoComVoce,
                    onComVoceAtendido = {
                        pedidosAtendidos.incrementAndGet()
                        pedidoComVoce = false
                    },
                    fonteDeContatos = fonteDeContatos,
                    onTentarDeNovo = { aoTentarDeNovo() },
                )
            }
        }
    }

    private fun abrirNovoAgendamentoComReserva(
        reserve: MutableState<Dp>,
        fontScale: Float? = null,
        showScreen: MutableState<Boolean> = mutableStateOf(true),
    ) {
        val data = lerDados(carregado = true)
        mostrarComReserva(reserve = reserve, fontScale = fontScale) {
            if (showScreen.value) {
                NovoAgendamentoScreen(
                    db = db,
                    data = data,
                    host = hostTela(),
                    args = Destination.NovoAgendamento(),
                    onBack = {},
                )
            }
        }
    }

    private fun assertBannerAboveFixedFooter(reserve: MutableState<Dp>, screenName: String) {
        val summaryNode = nodeWithText(NOVO_AGENDAMENTO_EMPTY_SUMMARY)
        val confirmBtn = clickableWithText("Confirmar agendamento")
        val bannerNode = clickableWithText(TEST_BANNER_MESSAGE)
        // confirmFooter = HorizontalDivider (1.dp) + Column(padding vertical = 16.dp) antes do texto de resumo.
        val footerTopPx = summaryNode.boundsInRoot.top - (16f + 1f) * density
        val rootBottomPx = roots().first().boundsInRoot.bottom
        val footerHeightDp = (rootBottomPx - footerTopPx) / density
        val expectedReserveDp = (footerHeightDp - 8f).coerceAtLeast(0f)
        assertTrue(
            "$screenName: reserve (${reserve.value}) deveria ser positiva",
            reserve.value.value > 0f,
        )
        assertTrue(
            "$screenName: reserve (${reserve.value}) deveria ser ${expectedReserveDp}dp (footerHeight=${footerHeightDp}dp - 8dp)",
            abs(reserve.value.value - expectedReserveDp) <= 2.5f,
        )
        assertTrue(
            "$screenName: banner (${bannerNode.boundsInRoot}) não pode cobrir o resumo (${summaryNode.boundsInRoot})",
            bannerNode.boundsInRoot.bottom <= summaryNode.boundsInRoot.top + 0.5f,
        )
        assertTrue(
            "$screenName: banner (${bannerNode.boundsInRoot}) não pode cobrir o botão (${confirmBtn.boundsInRoot})",
            bannerNode.boundsInRoot.bottom <= confirmBtn.boundsInRoot.top + 0.5f,
        )
        val gapDp = (footerTopPx - bannerNode.boundsInRoot.bottom) / density
        assertTrue(
            "$screenName: folga acima do rodapé deveria ser 8dp (veio ${gapDp}dp)",
            abs(gapDp - 8f) <= 2.5f,
        )
    }

    @Test(timeout = 30_000)
    fun `HojeScreen reserves space 8dp above FAB and resets on dispose`() {
        val reserve = mutableStateOf(0.dp)
        val showScreen = mutableStateOf(true)
        val data = lerDados(carregado = true)
        mostrarComReserva(reserve = reserve) {
            if (showScreen.value) {
                HojeScreen(db = db, data = data, host = hostTela())
            }
        }
        assertBannerAboveFab(reserve, "Novo agendamento", "HojeScreen")

        showScreen.value = false
        settleReserve()
        assertEquals("HojeScreen deve zerar a reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `HojeScreen tracks taller two-line FAB at w320dp fontScale 2x`() {
        val reserve = mutableStateOf(0.dp)
        val data = lerDados(carregado = true)
        mostrarComReserva(reserve = reserve, fontScale = 2.0f) {
            HojeScreen(db = db, data = data, host = hostTela())
        }
        val fabHeightDp = clickableWithText("Novo agendamento").heightDp()
        assertTrue("FAB em w320dp 2x deveria crescer acima de 60dp (veio ${fabHeightDp}dp)", fabHeightDp > 60f)
        assertBannerAboveFab(reserve, "Novo agendamento", "HojeScreen w320dp 2x")
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen reserves space 8dp above FAB and resets on dispose`() {
        val reserve = mutableStateOf(0.dp)
        val showScreen = mutableStateOf(true)
        val data = lerDados(carregado = true)
        mostrarComReserva(reserve = reserve) {
            if (showScreen.value) {
                AgendaScreen(db = db, data = data, host = hostTela())
            }
        }
        assertBannerAboveFab(reserve, "Novo agendamento", "AgendaScreen")

        showScreen.value = false
        settleReserve()
        assertEquals("AgendaScreen deve zerar a reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `ClientesScreen reserves space 8dp above Novo cliente FAB when list is non-empty`() {
        semearElenco()
        val reserve = mutableStateOf(0.dp)
        abrirClientesComReserva(reserve)
        assertBannerAboveFab(reserve, ClientesTextos.BOTAO_NOVO_CLIENTE, "ClientesScreen (FAB)")

        telaVisivel = false
        settleReserve()
        assertEquals("ClientesScreen deve zerar a reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `ClientesScreen publishes 0dp reserve when list is empty without undo strip`() {
        val reserve = mutableStateOf(0.dp)
        abrirClientesComReserva(reserve)
        mostra("Nenhum cliente ainda")
        naoMostra(ClientesTextos.BOTAO_NOVO_CLIENTE)
        assertEquals("ClientesScreen vazia sem aviso deve reservar 0dp", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `ClientesScreen keeps undo strip reserve as footerHeight plus 8dp and switches back to FAB and 0dp`() {
        semearElenco()
        val fecharAviso = CompletableDeferred<Unit>()
        relogioDaFaixa = { fecharAviso.await() }
        val reserve = mutableStateOf(0.dp)
        abrirClientesComReserva(reserve)
        assertBannerAboveFab(reserve, ClientesTextos.BOTAO_NOVO_CLIENTE, "ClientesScreen (antes do aviso)")

        bloquearBruno()
        settleReserve()

        val msgNode = textoSolto("Bruno Lima bloqueado.")
        val desfazerNode = clickableWithText("Desfazer")
        val bannerNode = clickableWithText(TEST_BANNER_MESSAGE)
        val avisoTopPx = minOf(msgNode.boundsInRoot.top - 16f * density, desfazerNode.boundsInRoot.top - 2f * density)
        val avisoBottomPx = maxOf(msgNode.boundsInRoot.bottom + 16f * density, desfazerNode.boundsInRoot.bottom + 2f * density)
        val avisoHeightDp = maxOf(52f, (avisoBottomPx - avisoTopPx) / density)
        val expectedAvisoReserveDp = avisoHeightDp + 8f
        assertTrue(
            "ClientesScreen (aviso): reserve (${reserve.value}) deveria preservar alturaDoPe (${avisoHeightDp}dp) + 8dp = ${expectedAvisoReserveDp}dp",
            abs(reserve.value.value - expectedAvisoReserveDp) <= 2f,
        )
        assertTrue(
            "ClientesScreen (aviso): banner (${bannerNode.boundsInRoot}) não pode cobrir a faixa (topo=${avisoTopPx})",
            bannerNode.boundsInRoot.bottom <= avisoTopPx + 1f,
        )
        val avisoGapDp = (avisoTopPx - bannerNode.boundsInRoot.bottom) / density
        assertTrue(
            "ClientesScreen (aviso): folga acima da faixa deveria ser 8dp (veio ${avisoGapDp}dp)",
            abs(avisoGapDp - 8f) <= 2f,
        )

        fecharAviso.complete(Unit)
        esperar("a faixa Desfazer sumiu") { !texts().contains("Desfazer") }
        settleReserve()
        assertBannerAboveFab(reserve, ClientesTextos.BOTAO_NOVO_CLIENTE, "ClientesScreen (após aviso)")

        telaVisivel = false
        settleReserve()
        assertEquals("ClientesScreen deve zerar a reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen reserves footerHeight minus 8dp above fixed confirmFooter and resets on dispose`() {
        val reserve = mutableStateOf(0.dp)
        val showScreen = mutableStateOf(true)
        abrirNovoAgendamentoComReserva(reserve = reserve, showScreen = showScreen)
        assertBannerAboveFixedFooter(reserve, "NovoAgendamentoScreen (1x)")

        showScreen.value = false
        settleReserve()
        assertEquals("NovoAgendamentoScreen deve zerar a reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w640dp-h320dp-xhdpi")
    fun `NovoAgendamentoScreen publishes 0dp reserve in compact landscape 640x320`() {
        val reserve = mutableStateOf(0.dp)
        abrirNovoAgendamentoComReserva(reserve = reserve)
        mostra("Novo agendamento")
        assertEquals("paisagem baixa (scrollFooter = true) deve reservar 0dp", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    fun `NovoAgendamentoScreen publishes 0dp reserve when fontScale is 1_5x at height 640dp`() {
        val reserve = mutableStateOf(0.dp)
        abrirNovoAgendamentoComReserva(reserve = reserve, fontScale = 1.5f)
        mostra("Novo agendamento")
        assertEquals("fontScale >= 1.5x com h <= 640 (scrollFooter = true) deve reservar 0dp", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen publishes 0dp reserve when IME keyboard is open`() {
        val reserve = mutableStateOf(0.dp)
        abrirNovoAgendamentoComReserva(reserve = reserve)
        assertBannerAboveFixedFooter(reserve, "NovoAgendamentoScreen (antes do IME)")

        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        settle()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (280f * density).toInt()))
            .build()
        activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settleReserve()

        assertEquals("com teclado IME aberto (scrollFooter = true) deve reservar 0dp", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen adapts reserve when fontScale expands fixed footer`() {
        val reserve = mutableStateOf(0.dp)
        val data = lerDados(carregado = true)
        var escala by mutableFloatStateOf(1.0f)
        mostrarComReserva(reserve = reserve) {
            val baseDensity = LocalDensity.current
            val baseConfig = LocalConfiguration.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, escala),
                LocalConfiguration provides Configuration(baseConfig).apply { fontScale = escala },
            ) {
                NovoAgendamentoScreen(
                    db = db,
                    data = data,
                    host = hostTela(),
                    args = Destination.NovoAgendamento(),
                    onBack = {},
                )
            }
        }
        assertBannerAboveFixedFooter(reserve, "NovoAgendamentoScreen (1x)")
        val value1x = reserve.value

        escala = 1.5f
        settleReserve()
        assertBannerAboveFixedFooter(reserve, "NovoAgendamentoScreen (1.5x)")
        assertTrue(
            "reserva com fonte 1.5x (${reserve.value}) deveria crescer acima da reserva 1x ($value1x)",
            reserve.value > value1x,
        )
    }

    @Test(timeout = 30_000)
    fun `all four screens handle null LocalFeedbackBottomReserve safely`() {
        semearElenco()
        val data = lerDados(carregado = true)
        var step by mutableIntStateOf(0)
        mostrar {
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalFeedbackBottomReserve provides null) {
                    when (step) {
                        0 -> HojeScreen(db = db, data = data, host = hostTela())
                        1 -> AgendaScreen(db = db, data = data, host = hostTela())
                        2 -> ClientesTela(db = db, data = data, host = hostTela(), robot = robo)
                        else -> NovoAgendamentoScreen(
                            db = db,
                            data = data,
                            host = hostTela(),
                            args = Destination.NovoAgendamento(),
                            onBack = {},
                        )
                    }
                }
            }
        }
        clickableWithText("Novo agendamento")

        step = 1
        settleReserve()
        mostra("Agenda")
        clickableWithText("Novo agendamento")

        step = 2
        settleReserve()
        clickableWithText(ClientesTextos.BOTAO_NOVO_CLIENTE)

        step = 3
        settleReserve()
        clickableWithText("Confirmar agendamento")
    }
}
