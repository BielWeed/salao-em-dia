package com.barberflow.app.instalacao

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.ui.estiloSemPartirPalavra

/**
 * Tela Cópia de segurança no visual aprovado da Bateria:
 * preserva todas as ações e confirmações de [CopiaActions], com frases simples e sem jargão.
 */
@Composable
internal fun CopiaPanel(busy: Boolean, actions: CopiaActions) {
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(busy)
    val busyEffective = busy || executionState?.busy == true
    fun isBusyNow(): Boolean = busyNow ||
        currentExecutionState?.busy == true ||
        currentExecutionState?.inFlight?.get() == true
    val restoreUri = actions.restoreUri
    var eraseDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(restoreUri) {
        if (restoreUri != null && eraseDialog) {
            eraseDialog = false
        }
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Guardar uma cópia",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "Guarde uma cópia da agenda e dos clientes fora do celular. Se trocar de aparelho, é só restaurar. No outro celular, o robô precisa de um código novo, então é bom pedir antes a quem vendeu o app.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "O arquivo guarda os dados dos seus clientes. Escolha um local seguro.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            GuiaPrimaryStepButton(
                label = "Fazer cópia agora",
                enabled = !busyEffective,
                onClick = {
                    if (!isBusyNow() && restoreUri == null && !eraseDialog) {
                        actions.onExport()
                    }
                },
            )
        }
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Restaurar uma cópia",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "Restaurar substitui a agenda e os clientes atuais deste celular. Faça uma cópia antes se precisar guardar o que já existe.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            OutlinedButton(
                enabled = !busyEffective,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
                shape = GuiaButtonShape,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                onClick = {
                    if (!isBusyNow() && restoreUri == null && !eraseDialog) {
                        actions.onPickBackup()
                    }
                },
            ) {
                Text(
                    text = "Restaurar cópia",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }

    if (restoreUri != null) {
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) actions.onRestoreDismiss() },
            title = { CopiaDialogTitle("Restaurar substitui a agenda atual. Continuar?") },
            text = {
                Text(
                    text = "Os clientes, serviços, equipe e agendamentos deste celular serão substituídos pelo arquivo escolhido. Lembretes, histórico e conversas atuais serão apagados. O jeito de falar do robô e o pagamento vêm da cópia, e o robô fica pausado. O arquivo deve ser uma cópia do Salão em Dia de até 25 MB.",
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) actions.onRestoreConfirm(restoreUri) },
                ) {
                    Text("Restaurar")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) actions.onRestoreDismiss() },
                ) {
                    Text("Cancelar")
                }
            },
        )
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Apagar dados deste celular",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "Apaga clientes, serviços, equipe, horários e agendamentos deste aparelho. Faça uma cópia antes se precisar guardar.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                enabled = !busyEffective,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = {
                    if (!isBusyNow() && restoreUri == null && !actions.isFilePickerInFlight()) {
                        eraseDialog = true
                    }
                },
            ) {
                Text(
                    text = "Apagar todos os dados",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }

    if (eraseDialog && restoreUri == null) {
        AlertDialog(
            onDismissRequest = { if (!isBusyNow()) eraseDialog = false },
            title = { CopiaDialogTitle("Apagar todos os dados?") },
            text = {
                Text(
                    text = "Clientes, serviços, equipe, horários e agendamentos serão apagados deste aparelho. Faça uma cópia antes se precisar guardar.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        if (!eraseDialog || isBusyNow()) return@TextButton
                        eraseDialog = false
                        actions.onEraseConfirmed()
                    },
                ) { Text("Apagar tudo") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busyEffective,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!isBusyNow()) eraseDialog = false },
                ) {
                    Text("Cancelar")
                }
            },
        )
    }

    Spacer(Modifier.height(16.dp))
}

@Composable
private fun CopiaDialogTitle(text: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = LocalTextStyle.current
        val availablePx = constraints.maxWidth
        val fittedStyle = remember(text, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
        }
        Text(
            text = text,
            style = fittedStyle,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.semantics { heading() },
        )
    }
}
