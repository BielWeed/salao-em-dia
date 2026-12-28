package com.barberflow.app.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Botão "Novo agendamento" de Hoje e da Agenda. */
@Composable
internal fun NovoAgendamentoFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) = LabeledFab(
    label = "Novo agendamento",
    icon = Icons.Rounded.Add,
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
)

/**
 * Botão flutuante com texto (Hoje, Agenda e Clientes). Usa Surface com o conteúdo à mão (e não o
 * ExtendedFloatingActionButton, cujo clearAndSetSemantics apaga o texto da árvore de acessibilidade),
 * mantendo [Role.Button], altura mínima de 56 dp e suporte a [enabled] = false durante host.busy.
 */
@Composable
internal fun LabeledFab(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = { if (enabled) onClick() },
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = if (enabled) colors.primary else colors.surfaceVariant,
        contentColor = if (enabled) colors.onPrimary else colors.onSurfaceVariant,
        border = if (enabled) null else BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = if (enabled) 6.dp else 0.dp,
        modifier = modifier
            .padding(end = 24.dp, bottom = 16.dp)
            .defaultMinSize(minWidth = 56.dp, minHeight = 56.dp)
            .semantics { role = Role.Button },
    ) {
        Box(
            modifier = Modifier.defaultMinSize(minWidth = 56.dp, minHeight = 56.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(icon, contentDescription = null)
                Text(label, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
