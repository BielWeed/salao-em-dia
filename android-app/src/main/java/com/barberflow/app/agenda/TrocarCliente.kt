package com.barberflow.app.agenda

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.sortClientsForDisplay
import com.barberflow.app.data.ClientEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val CHANGE_CLIENT_SEARCH_THRESHOLD = 8

private val CHANGE_CLIENT_DAY_MONTH_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd/MM", AGENDA_LOCALE)

internal fun shouldShowClientSearch(totalClients: Int): Boolean =
    totalClients > CHANGE_CLIENT_SEARCH_THRESHOLD

internal fun formatChangeClientConfirmMessage(
    startsAtEpochMs: Long,
    zone: ZoneId,
    currentClientName: String,
    newClientName: String,
): String {
    val startZoned = Instant.ofEpochMilli(startsAtEpochMs).atZone(zone)
    val dayMonth = startZoned.toLocalDate().format(CHANGE_CLIENT_DAY_MONTH_FORMATTER)
    val time = startZoned.toLocalTime().format(TIME_FORMATTER)
    return "Passar o horário de $dayMonth às $time de $currentClientName para $newClientName?"
}

internal fun formatChangeClientSuccessMessage(
    newClientName: String,
    previousClientName: String? = null,
    cancelledPendingReminder: Boolean = false,
): String = if (cancelledPendingReminder) {
    val oldName = safeDisplayName(previousClientName, DEFAULT_CLIENT_NAME)
    "Horário passado para $newClientName. O lembrete marcado para $oldName foi cancelado."
} else {
    "Horário passado para $newClientName."
}

internal fun formatChangeClientFailureMessage(currentClientName: String): String =
    "Não foi possível trocar o cliente. O horário continua com $currentClientName."

@Composable
internal fun TrocarClienteStep(
    clients: List<ClientEntity>,
    currentClientId: String,
    currentClientName: String,
    serviceName: String,
    professionalName: String,
    searchQuery: String,
    errorMessage: String?,
    enabled: Boolean,
    onSearchChange: (String) -> Unit,
    onSelectClient: (ClientEntity) -> Unit,
    onBack: () -> Unit,
) {
    val showSearch = shouldShowClientSearch(clients.size)
    val effectiveQuery = if (showSearch) searchQuery else ""
    val sortedClients = remember(clients) { sortClientsForDisplay(clients) }
    val filteredClients = remember(sortedClients, effectiveQuery) {
        filterClients(sortedClients, effectiveQuery)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .imePadding()
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                enabled = enabled,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "Voltar",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = "Trocar cliente",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            text = "$currentClientName · $serviceName · $professionalName",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 24.dp),
        )

        HorizontalDivider(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp),
        )

        AgendaSectionLabel(
            text = "Escolha o cliente",
            modifier = Modifier.padding(horizontal = 24.dp),
        )

        if (showSearch) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                enabled = enabled,
                placeholder = {
                    Text(
                        text = "Buscar por nome",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Limpar busca")
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            )
        }

        errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        if (filteredClients.isNotEmpty()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    filteredClients.forEachIndexed { index, candidate ->
                        key(candidate.id) {
                            val isCurrent = candidate.id == currentClientId
                            val displayName = safeDisplayName(candidate.name, DEFAULT_CLIENT_NAME)
                            val formattedPhone = formatPhone(candidate.phone)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .clickable(
                                        enabled = enabled && !isCurrent,
                                        role = Role.Button,
                                    ) {
                                        if (!isCurrent) onSelectClient(candidate)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isCurrent) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = clientInitials(displayName),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (formattedPhone.isNotEmpty()) {
                                        Text(
                                            text = formattedPhone,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (isCurrent) {
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                    ) {
                                        Text(
                                            text = "atual",
                                            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                            if (index < filteredClients.lastIndex) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.padding(start = 64.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (clients.none { it.id != currentClientId }) {
                Text(
                    text = "Cadastre outro cliente na aba Clientes para poder trocar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        } else if (clients.isNotEmpty()) {
            ChangeClientEmptyHint(
                text = "Nenhum cliente encontrado para \"$effectiveQuery\".",
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        } else {
            ChangeClientEmptyHint(
                text = "Nenhum cliente cadastrado ainda.",
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }
}

@Composable
internal fun TrocarClienteConfirmDialog(
    startsAtEpochMs: Long,
    zone: ZoneId,
    currentClientName: String,
    newClientName: String,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trocar cliente?") },
        text = {
            Text(
                formatChangeClientConfirmMessage(
                    startsAtEpochMs = startsAtEpochMs,
                    zone = zone,
                    currentClientName = currentClientName,
                    newClientName = newClientName,
                ),
            )
        },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = onConfirm,
            ) {
                Text("Passar horário")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar")
            }
        },
    )
}

@Composable
private fun ChangeClientEmptyHint(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(14.dp),
        )
    }
}
