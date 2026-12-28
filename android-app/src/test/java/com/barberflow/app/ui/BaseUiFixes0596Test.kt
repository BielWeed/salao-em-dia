package com.barberflow.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class BaseUiFixes0596Test : ClientesHarness() {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) + 0.7152 * linearize(color.green) + 0.0722 * linearize(color.blue)

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test(timeout = 30_000)
    fun `AoLadoOuEmbaixo com largura infinita e lateral nao falha e mede largura finita`() {
        var larguraMedida = -1
        var larguraScroll = -1
        var larguraMinimaRespeitada = -1
        val minForcadoPx = 240
        mostrar {
            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 20.dp)) },
                        lateral = { Box(Modifier.size(40.dp, 20.dp)) },
                        vao = 8.dp,
                        modifier = Modifier.onSizeChanged { larguraMedida = it.width },
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(Constraints(maxWidth = Constraints.Infinity))
                layout(p.width, p.height) {
                    p.placeRelative(0, 0)
                }
            }
            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(20.dp, 16.dp)) },
                        lateral = { Box(Modifier.size(20.dp, 16.dp)) },
                        vao = 4.dp,
                        modifier = Modifier.onSizeChanged { larguraMinimaRespeitada = it.width },
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(
                    Constraints(minWidth = minForcadoPx, maxWidth = Constraints.Infinity),
                )
                layout(p.width, p.height) {
                    p.placeRelative(0, 0)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                AoLadoOuEmbaixo(
                    principal = { Text("Principal") },
                    lateral = { Text("Lateral") },
                    vao = 8.dp,
                    modifier = Modifier.onSizeChanged { larguraScroll = it.width },
                )
            }
        }
        val esperadoPx = (80 * density).roundToInt() + (40 * density).roundToInt() + (8 * density).roundToInt()
        assertTrue("largura medida deve ser finita e > 0; veio $larguraMedida", larguraMedida in 1 until Constraints.Infinity)
        assertEquals(esperadoPx, larguraMedida)
        assertEquals(minForcadoPx, larguraMinimaRespeitada)
        assertTrue("largura em horizontalScroll deve ser finita e > 0; veio $larguraScroll", larguraScroll in 1 until Constraints.Infinity)
    }

    @Test(timeout = 30_000)
    fun `AoLadoOuEmbaixo com largura infinita sem lateral nao falha e mede largura finita`() {
        var larguraMedida = -1
        mostrar {
            Layout(
                content = {
                    AoLadoOuEmbaixo(
                        principal = { Box(Modifier.size(80.dp, 20.dp)) },
                        lateral = {},
                        vao = 8.dp,
                        modifier = Modifier.onSizeChanged { larguraMedida = it.width },
                    )
                },
            ) { measurables, _ ->
                val p = measurables.single().measure(Constraints(maxWidth = Constraints.Infinity))
                layout(p.width, p.height) {
                    p.placeRelative(0, 0)
                }
            }
        }
        val esperadoPx = (80 * density).roundToInt()
        assertTrue("largura medida sem lateral deve ser finita e > 0; veio $larguraMedida", larguraMedida in 1 until Constraints.Infinity)
        assertEquals(esperadoPx, larguraMedida)
    }

    @Test(timeout = 30_000)
    fun `BarberColorScheme tertiary e onTertiary atingem contraste WCAG AA`() {
        val ratio = contrastRatio(BarberColorScheme.tertiary, BarberColorScheme.onTertiary)
        assertEquals(BarberColors.OkText, BarberColorScheme.tertiary)
        assertTrue("contraste entre tertiary e onTertiary deve ser >= 4.5:1; veio $ratio", ratio >= 4.5)
    }

    @Test(timeout = 30_000)
    fun `runInsideOverlay relanca CancellationException quando cancela apos delivered true`() = runBlocking {
        val job = Job()
        val overlayErrors = Collections.synchronizedList(mutableListOf<String>())
        val caught = AtomicReference<Throwable?>(null)
        val runner = CoroutineScope(coroutineContext + job + Dispatchers.IO).launch {
            try {
                runInsideOverlay(
                    onError = { message ->
                        overlayErrors += message
                        job.cancel()
                    },
                    mainDispatcher = Dispatchers.Default,
                ) {
                    throw FeedbackNotice("Erro entregue na folha.")
                }
            } catch (t: Throwable) {
                caught.set(t)
                if (t is CancellationException) throw t
            }
        }
        runner.join()
        assertEquals(listOf("Erro entregue na folha."), overlayErrors)
        assertTrue("Esperava CancellationException; veio ${caught.get()}", caught.get() is CancellationException)
    }

    @Test(timeout = 30_000)
    fun `runInsideOverlay mantem relancamento da falha original quando cancela com delivered false`() = runBlocking {
        val job = Job()
        val overlayErrors = Collections.synchronizedList(mutableListOf<String>())
        val caught = AtomicReference<Throwable?>(null)
        val runner = CoroutineScope(coroutineContext + job + Dispatchers.IO).launch {
            try {
                runInsideOverlay(
                    onError = { message -> overlayErrors += message },
                    mainDispatcher = Dispatchers.Default,
                ) {
                    job.cancel()
                    throw FeedbackNotice("Erro antes da entrega.")
                }
            } catch (t: Throwable) {
                caught.set(t)
                if (t is CancellationException) throw t
            }
        }
        runner.join()
        assertTrue("folha cancelada antes da entrega não deve receber erro", overlayErrors.isEmpty())
        assertTrue("Esperava FeedbackNotice; veio ${caught.get()}", caught.get() is FeedbackNotice)
        assertEquals("Erro antes da entrega.", caught.get()?.message)
    }
}
