package com.barberflow.app.ui

import android.content.res.Configuration
import android.os.Build
import android.view.Window
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import kotlin.math.roundToInt

/**
 * Regressão do lote 0.5.100-tela-cheia-a11y:
 * - [TelaCheiaDialog] / [prepararTelaCheia] em API 35 com tema escuro do sistema (`UI_MODE_NIGHT_YES`) desativa
 *   `isNavigationBarContrastEnforced` além de manter `isAppearanceLightNavigationBars = true` e
 *   `isAppearanceLightStatusBars = iconesEscurosNaBarraDeStatus`.
 * - [AoLadoOuEmbaixo] limita o `x` do lateral ao descer quando `largura < recuoEmbaixo` e respeita
 *   `limites.minHeight..limites.maxHeight` ao calcular a altura nos três ramos lado a lado.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-night-xhdpi")
class TelaCheiaNavBars05100Test : ClientesHarness() {

    private fun janelaAberta(): Window =
        ShadowDialog.getShownDialogs().last { it.isShowing }.window!!

    private fun conferirTemaEscuroAtivo() {
        assertEquals(
            "teste precisa rodar com tema escuro do sistema ativo (UI_MODE_NIGHT_YES)",
            Configuration.UI_MODE_NIGHT_YES,
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
        )
    }

    private fun conferirBarrasTelaCheia(
        janela: Window,
        iconesStatusEscurosEsperados: Boolean,
        rotulo: String,
    ) {
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        assertEquals(
            "[$rotulo] isAppearanceLightStatusBars deve seguir iconesEscurosNaBarraDeStatus",
            iconesStatusEscurosEsperados,
            controle.isAppearanceLightStatusBars,
        )
        assertTrue(
            "[$rotulo] barra de navegação deve manter ícones escuros sobre tela cheia",
            controle.isAppearanceLightNavigationBars,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertFalse(
                "[$rotulo] barra de navegação não deve aplicar contraste escuro forçado em tema escuro",
                janela.isNavigationBarContrastEnforced,
            )
        }
    }

    @Test(timeout = 30_000L)
    fun `TelaCheiaDialog API 35 tema escuro desativa contraste forcado na nav`() {
        mostrar {
            TelaCheiaDialog(onDismissRequest = {}, iconesEscurosNaBarraDeStatus = true) {
                Box(Modifier.fillMaxSize()) { Text("tela") }
            }
        }

        conferirTemaEscuroAtivo()
        conferirBarrasTelaCheia(janelaAberta(), iconesStatusEscurosEsperados = true, rotulo = "TelaCheia claro")
    }

    @Test(timeout = 30_000L)
    fun `TelaCheiaDialog API 35 cabecalho escuro mantem status claro e nav clara`() {
        mostrar {
            TelaCheiaDialog(onDismissRequest = {}, iconesEscurosNaBarraDeStatus = false) {
                Box(Modifier.fillMaxSize()) { Text("tela") }
            }
        }

        conferirTemaEscuroAtivo()
        conferirBarrasTelaCheia(janelaAberta(), iconesStatusEscurosEsperados = false, rotulo = "TelaCheia cabecalho escuro")
    }

    @Test(timeout = 30_000L)
    fun `TelaCheiaDialog API 35 apos rotacao mantem barras claras sem contraste`() {
        mostrar {
            TelaCheiaDialog(onDismissRequest = {}, iconesEscurosNaBarraDeStatus = true) {
                Box(Modifier.fillMaxSize()) { Text("tela") }
            }
        }

        conferirTemaEscuroAtivo()
        conferirBarrasTelaCheia(janelaAberta(), iconesStatusEscurosEsperados = true, rotulo = "antes da rotacao")
        recriar()
        conferirTemaEscuroAtivo()
        conferirBarrasTelaCheia(janelaAberta(), iconesStatusEscurosEsperados = true, rotulo = "apos rotacao")
    }

    @Test(timeout = 30_000L)
    fun `prepararTelaCheia API 35 desativa isNavigationBarContrastEnforced quando ativo`() {
        mostrar {
            Dialog(
                onDismissRequest = {},
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            ) {
                Box(Modifier.fillMaxSize()) { Text("controle") }
            }
        }

        conferirTemaEscuroAtivo()
        val janela = janelaAberta()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            janela.isNavigationBarContrastEnforced = true
            assertTrue("pré-condição: contraste forçado ligado na janela", janela.isNavigationBarContrastEnforced)
        }

        janela.prepararTelaCheia(iconesEscurosNaBarraDeStatus = true)

        conferirBarrasTelaCheia(janela, iconesStatusEscurosEsperados = true, rotulo = "apos prepararTelaCheia")
    }

    @Test(timeout = 30_000L)
    fun `AoLadoOuEmbaixo largura menor que recuoEmbaixo limita x ao pai`() {
        var containerLargura = -1
        var lateralX = -1f
        var lateralTop = -1f
        mostrar {
            Box(Modifier.width(24.dp)) {
                AoLadoOuEmbaixo(
                    principal = { Box(Modifier.size(20.dp, 16.dp)) },
                    lateral = {
                        Box(
                            Modifier
                                .size(16.dp)
                                .onGloballyPositioned { coords ->
                                    lateralX = coords.positionInParent().x
                                    lateralTop = coords.positionInParent().y
                                },
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { containerLargura = it.width },
                    recuoEmbaixo = 48.dp,
                )
            }
        }

        val esperadoLarguraPx = (24f * density).roundToInt()
        val esperadoPrincipalAlturaPx = (16f * density).roundToInt()
        assertEquals(esperadoLarguraPx, containerLargura)
        assertTrue("lateral deveria ter descido abaixo do principal (top=$lateralTop)", lateralTop >= esperadoPrincipalAlturaPx - 1f)
        assertTrue(
            "lateral não pode vazar à direita do pai (x=$lateralX, largura=$containerLargura)",
            lateralX in 0f..containerLargura.toFloat(),
        )
    }

    @Test(timeout = 30_000L)
    fun `AoLadoOuEmbaixo largura maior que recuoEmbaixo preserva recuo normal`() {
        var lateralX = -1f
        mostrar {
            Box(Modifier.width(120.dp)) {
                AoLadoOuEmbaixo(
                    principal = { Box(Modifier.size(110.dp, 16.dp)) },
                    lateral = {
                        Box(
                            Modifier
                                .size(24.dp)
                                .onGloballyPositioned { coords -> lateralX = coords.positionInParent().x },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    recuoEmbaixo = 36.dp,
                )
            }
        }

        val esperadoRecuoPx = (36f * density).roundToInt().toFloat()
        assertEquals(esperadoRecuoPx, lateralX, 0.5f)
    }

    @Test(timeout = 30_000L)
    fun `AoLadoOuEmbaixo heightIn min 48dp com CenterVertically centraliza nos 3 ramos`() {
        var altSemLimiteLargura = -1
        var yPrincipalSemLimite = -1f
        var yLateralSemLimite = -1f

        var altSemRecuo = -1
        var yPrincipalSemRecuo = -1f
        var yLateralSemRecuo = -1f

        var altComRecuo = -1
        var yPrincipalComRecuo = -1f
        var yLateralComRecuo = -1f

        mostrar {
            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = {
                            Box(
                                Modifier
                                    .size(40.dp, 16.dp)
                                    .onGloballyPositioned { yPrincipalSemLimite = it.positionInParent().y },
                            )
                        },
                        lateral = {
                            Box(
                                Modifier
                                    .size(20.dp, 12.dp)
                                    .onGloballyPositioned { yLateralSemLimite = it.positionInParent().y },
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .onSizeChanged { altSemLimiteLargura = it.height },
                        alinhamento = Alignment.CenterVertically,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(Constraints(maxWidth = Constraints.Infinity))
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }

            Box(Modifier.width(200.dp)) {
                AoLadoOuEmbaixo(
                    principal = {
                        Box(
                            Modifier
                                .size(40.dp, 16.dp)
                                .onGloballyPositioned { yPrincipalSemRecuo = it.positionInParent().y },
                        )
                    },
                    lateral = {
                        Box(
                            Modifier
                                .size(20.dp, 12.dp)
                                .onGloballyPositioned { yLateralSemRecuo = it.positionInParent().y },
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .onSizeChanged { altSemRecuo = it.height },
                    recuoEmbaixo = 0.dp,
                    alinhamento = Alignment.CenterVertically,
                )
            }

            Box(Modifier.width(200.dp)) {
                AoLadoOuEmbaixo(
                    principal = {
                        Box(
                            Modifier
                                .size(40.dp, 16.dp)
                                .onGloballyPositioned { yPrincipalComRecuo = it.positionInParent().y },
                        )
                    },
                    lateral = {
                        Box(
                            Modifier
                                .size(20.dp, 12.dp)
                                .onGloballyPositioned { yLateralComRecuo = it.positionInParent().y },
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .onSizeChanged { altComRecuo = it.height },
                    recuoEmbaixo = 16.dp,
                    alinhamento = Alignment.CenterVertically,
                )
            }
        }

        val min48Px = (48f * density).roundToInt()
        val principal16Px = (16f * density).roundToInt()
        val lateral12Px = (12f * density).roundToInt()
        val esperadoPrincipalY = Alignment.CenterVertically.align(principal16Px, min48Px).toFloat()
        val esperadoLateralY = Alignment.CenterVertically.align(lateral12Px, min48Px).toFloat()

        assertEquals(min48Px, altSemLimiteLargura)
        assertEquals(esperadoPrincipalY, yPrincipalSemLimite, 0.5f)
        assertEquals(esperadoLateralY, yLateralSemLimite, 0.5f)

        assertEquals(min48Px, altSemRecuo)
        assertEquals(esperadoPrincipalY, yPrincipalSemRecuo, 0.5f)
        assertEquals(esperadoLateralY, yLateralSemRecuo, 0.5f)

        assertEquals(min48Px, altComRecuo)
        assertEquals(esperadoPrincipalY, yPrincipalComRecuo, 0.5f)
        assertEquals(esperadoLateralY, yLateralComRecuo, 0.5f)
    }

    @Test(timeout = 30_000L)
    fun `AoLadoOuEmbaixo respeita maxHeight limitado nos ramos ao lado`() {
        var altSemLimiteLargura = -1
        var altSemRecuo = -1
        var altComRecuo = -1

        mostrar {
            val localDensity = LocalDensity.current.density
            val minPx = (24f * localDensity).roundToInt()
            val maxPx = (32f * localDensity).roundToInt()
            val larguraPx = (200f * localDensity).roundToInt()

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Layout(content = { Box(Modifier) }) { _, _ -> layout(40, 200) {} } },
                        lateral = { Box(Modifier.size(20.dp, 12.dp)) },
                        modifier = Modifier.onSizeChanged { altSemLimiteLargura = it.height },
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minHeight = minPx, maxHeight = maxPx, maxWidth = Constraints.Infinity),
                )
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Layout(content = { Box(Modifier) }) { _, _ -> layout(40, 200) {} } },
                        lateral = { Box(Modifier.size(20.dp, 12.dp)) },
                        modifier = Modifier.onSizeChanged { altSemRecuo = it.height },
                        recuoEmbaixo = 0.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = maxPx),
                )
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }

            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Layout(content = { Box(Modifier) }) { _, _ -> layout(40, 200) {} } },
                        lateral = { Box(Modifier.size(20.dp, 12.dp)) },
                        modifier = Modifier.onSizeChanged { altComRecuo = it.height },
                        recuoEmbaixo = 16.dp,
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = larguraPx, maxWidth = larguraPx, minHeight = minPx, maxHeight = maxPx),
                )
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }
        }

        val maxEsperadoPx = (32f * density).roundToInt()
        assertEquals(maxEsperadoPx, altSemLimiteLargura)
        assertEquals(maxEsperadoPx, altSemRecuo)
        assertEquals(maxEsperadoPx, altComRecuo)
    }
}
