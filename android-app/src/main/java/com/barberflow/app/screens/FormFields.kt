package com.barberflow.app.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Como as telas rodam uma ação que grava: devolve o texto de resultado que o app mostra no topo.
 * É o `execute` do OperationalApp (fica ocupado, captura erro, nunca deixa a tela quebrar).
 */
internal typealias Execute = (suspend () -> String) -> Unit

/**
 * Leva a tela até o campo que recusou o envio, quando ele e a mensagem de erro não estão inteiros à vista. Rola até um ponto
 * calculado: `bringIntoView` para cima, dentro de uma folha, repassa a sobra da rolagem à folha, que sai da tela.
 */
internal class RolagemDeErro(private val scroll: ScrollState) {
    private var area: LayoutCoordinates? = null
    private val campos = mutableMapOf<String, LayoutCoordinates>()

    /** Topo e fim de cada campo DENTRO do conteúdo: rolar não muda, só muda quando o desenho muda. */
    private val lugares = mutableStateMapOf<String, IntRange>()
    internal var pedido by mutableStateOf<Pair<String, Int>?>(null)
        private set

    /** Atende a cada toque, mesmo com o erro já aceso. */
    fun mostrar(campo: String) {
        pedido = campo to (pedido?.second ?: 0) + 1
    }

    internal fun areaNoLugar(coordenadas: LayoutCoordinates) {
        area = coordenadas
        campos.keys.forEach(::medir)
    }

    internal fun campoNoLugar(campo: String, coordenadas: LayoutCoordinates) {
        campos[campo] = coordenadas
        medir(campo)
    }

    private fun medir(campo: String) {
        val doCampo = campos[campo]?.takeIf { it.isAttached } ?: return
        val daArea = area?.takeIf { it.isAttached } ?: return
        val topo = (daArea.localPositionOf(doCampo, Offset.Zero).y + scroll.value).roundToInt()
        val lugar = topo..topo + doCampo.size.height
        if (lugares[campo] != lugar) lugares[campo] = lugar
    }

    internal suspend fun rolarAte(campo: String) {
        var lugar = lugares[campo] ?: return
        while (true) {
            val altura = scroll.viewportSize
            if (lugar.first < scroll.value || lugar.last > scroll.value + altura) {
                // Campo mais alto que a tela: mostra o fim dele, onde fica a mensagem.
                val alvo = if (lugar.last - lugar.first > altura) lugar.last - altura else lugar.first
                scroll.animateScrollTo(alvo.coerceIn(0, scroll.maxValue))
            }
            // A mensagem de erro aumenta o campo um instante depois do toque: espera o desenho novo e confere de novo.
            val anterior = lugar
            lugar = withTimeoutOrNull(1_000) {
                snapshotFlow { lugares[campo] }.filterNotNull().first { it != anterior }
            } ?: return
        }
    }
}

@Composable
internal fun rememberRolagemDeErro(scroll: ScrollState): RolagemDeErro {
    val rolagem = remember(scroll) { RolagemDeErro(scroll) }
    val pedido = rolagem.pedido
    LaunchedEffect(rolagem, pedido) { pedido?.let { rolagem.rolarAte(it.first) } }
    return rolagem
}

/** Na coluna que rola, ANTES do `verticalScroll`. */
internal fun Modifier.areaDeErro(rolagem: RolagemDeErro): Modifier = onGloballyPositioned(rolagem::areaNoLugar)

internal fun Modifier.campoDeErro(rolagem: RolagemDeErro, campo: String): Modifier =
    onGloballyPositioned { rolagem.campoNoLugar(campo, it) }

@Composable internal fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = change, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable internal fun Choice(label: String, items: List<Pair<String, String>>, selected: String, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = items.isNotEmpty()) { Text("$label: ${items.find { it.first == selected }?.second ?: "selecione"}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item -> DropdownMenuItem(text = { Text(item.second) }, onClick = { change(item.first); open = false }) }
        }
    }
}
