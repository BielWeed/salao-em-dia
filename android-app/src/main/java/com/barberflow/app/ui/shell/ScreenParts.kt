package com.barberflow.app.ui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.estiloSemPartirPalavra
import java.util.Locale

/** Margem lateral das telas do desenho. */
private val ScreenMargin = 24.dp
private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")

internal fun formatTabOverline(overline: String): String = overline.uppercase(LOCALE_PT_BR)

/** Pílula "Instalação" (engrenagem + texto): o único caminho para o que é técnico. */
@Composable
fun InstalacaoPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Instalação",
    icon: Boolean = true,
    enabled: Boolean = true,
) {
    Surface(
        onClick = { if (enabled) onClick() },
        enabled = enabled,
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon) {
                Icon(Icons.Outlined.Settings, contentDescription = null, Modifier.padding(end = 8.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/**
 * Cabeçalho das quatro abas: sobretítulo pequeno em caixa alta, título grande e a pílula Instalação
 * no canto direito. Toda tela de aba começa por ele. Com a letra tão grande que uma palavra do título não cabe ao lado da
 * pílula, ela desce para a linha de baixo.
 */
@Composable
fun TabHeader(
    overline: String,
    title: String,
    onOpenInstalacao: () -> Unit,
    modifier: Modifier = Modifier,
    instalacaoEnabled: Boolean = true,
) {
    AoLadoOuEmbaixo(
        principal = {
            Column(Modifier.padding(end = 12.dp)) {
                Text(formatTabOverline(overline), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
            }
        },
        lateral = { InstalacaoPill(onOpenInstalacao, enabled = instalacaoEnabled) },
        modifier = modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
        vaoEmbaixo = 8.dp,
    )
}

/** Cabeçalho da Instalação e dos seus itens: seta de voltar + título (+ ação opcional à direita). */
@Composable
fun SubHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    trailing: @Composable () -> Unit = {},
) {
    // start = 12.dp + 12.dp internos do IconButton (48.dp) alinha o ícone de 24.dp à margem de 24.dp do conteúdo.
    Row(
        modifier.fillMaxWidth().padding(start = 12.dp, end = ScreenMargin, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { if (backEnabled) onBack() }, enabled = backEnabled) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Voltar")
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val baseStyle = MaterialTheme.typography.headlineSmall
            val availablePx = constraints.maxWidth
            val style = remember(title, baseStyle, availablePx, density, measurer) {
                estiloSemPartirPalavra(title, baseStyle, availablePx, measurer)
            }
            AoLadoOuEmbaixo(
                principal = {
                    Text(
                        title,
                        style = style,
                        modifier = Modifier.semantics { heading() },
                    )
                },
                lateral = trailing,
                modifier = Modifier.fillMaxWidth(),
                vao = 8.dp,
                vaoEmbaixo = 8.dp,
            )
        }
    }
}

/**
 * Corpo rolável com a margem do desenho. Os painéis antigos não têm rolagem própria nem espaçamento
 * entre os blocos: é esta coluna que dá os dois. O host NÃO rola mais: cada tela rola por conta própria
 * (uma tela com lista preguiçosa não usa esta coluna).
 */
@Composable
fun ScreenColumn(modifier: Modifier = Modifier, scrollState: ScrollState = rememberScrollState(), content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxSize().imePadding().verticalScroll(scrollState).padding(horizontal = ScreenMargin, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}
