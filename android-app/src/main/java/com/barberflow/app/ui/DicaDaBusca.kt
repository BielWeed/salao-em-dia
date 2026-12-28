package com.barberflow.app.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/**
 * A dica cinza dentro de um campo de busca vazio. Quando [texto] não cabe inteiro numa linha (letra grande do celular), mostra
 * [curta] em vez de cortar a palavra no meio. O leitor de tela não depende dela: o campo tem descrição própria.
 */
@Composable
internal fun DicaDaBusca(texto: String, curta: String) {
    val estilo = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp)
    val medidor = rememberTextMeasurer()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    BoxWithConstraints(modifier = Modifier.clearAndSetSemantics {}) {
        val maxWidthPx = constraints.maxWidth
        val cabe = remember(texto, estilo, maxWidthPx, density, layoutDirection, medidor) {
            medidor.measure(texto, estilo, softWrap = false, maxLines = 1).size.width <= maxWidthPx
        }
        Text(
            text = if (cabe) texto else curta,
            style = estilo,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
