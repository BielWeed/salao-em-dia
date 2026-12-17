package com.barberflow.app.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.withTransaction
import com.barberflow.app.barbearia.ClientStatusLabel
import com.barberflow.app.barbearia.EMPTY_CLIENT_STATUS
import com.barberflow.app.barbearia.buildClientStatuses
import com.barberflow.app.barbearia.buildClientVisitSummary
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatDuplicatePhoneWarning
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.shouldTintClientAvatar
import com.barberflow.app.barbearia.sortClientsForDisplay
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.shell.TabHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

private const val CLOCK_REFRESH_MS = 30_000L

@Volatile
internal var clientesNowEpochMs: () -> Long = System::currentTimeMillis

internal fun canDismissClientesSheet(busy: Boolean): Boolean = !busy

internal fun resolveSavedClientNameConfirmed(existing: ClientEntity?, submittedName: String): Boolean {
    if (existing == null) return true
    return if (submittedName.trim() == existing.name.trim()) existing.nameConfirmed else true
}

/** Clientes (tela 05): busca em pílula, cartão único com divisórias e estado curto à direita, e cadastro/edição em folha. Assinatura congelada. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClientesScreen(db: AppDatabase, data: AppData, host: ScreenHost) {
    val dao = db.dao()
    val clients = remember(data.clients) { sortClientsForDisplay(data.clients) }

    var query by rememberSaveable { mutableStateOf("") }
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    var editingClientId by rememberSaveable { mutableStateOf<String?>(null) }
    var formName by rememberSaveable { mutableStateOf("") }
    var formPhone by rememberSaveable { mutableStateOf("") }
    var nameError by rememberSaveable { mutableStateOf(false) }
    var phoneError by rememberSaveable { mutableStateOf(false) }
    var clientSaveError by rememberSaveable { mutableStateOf<String?>(null) }
    var duplicateClientId by rememberSaveable { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(clientesNowEpochMs()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = clientesNowEpochMs()
                delay(CLOCK_REFRESH_MS)
            }
        }
    }

    val statuses = remember(data.appointments, data.zone, nowEpochMs) {
        buildClientStatuses(data.appointments, nowEpochMs, data.zone)
    }
    val filteredClients = remember(clients, query) { filterClients(clients, query) }

    val editingStillExists = editingClientId == null || clients.any { it.id == editingClientId }
    LaunchedEffect(data.clientsLoaded, sheetOpen, editingStillExists) {
        if (data.clientsLoaded && sheetOpen && !editingStillExists) {
            sheetOpen = false
            editingClientId = null
            clientSaveError = null
            duplicateClientId = null
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                TabHeader(
                    overline = if (clients.size == 1) "1 cadastrado" else "${clients.size} cadastrados",
                    title = "Clientes",
                    onOpenInstalacao = host::openInstalacao,
                )
            }
            item(key = "search") {
                ClientSearchBar(
                    query = query,
                    onQueryChange = { query = it },
                )
            }

            if (clients.isEmpty()) {
                item(key = "empty-catalog") {
                    EmptyClientsCard(
                        title = "Nenhum cliente cadastrado ainda",
                        detail = "Toque em Novo cliente para cadastrar o primeiro.",
                    )
                }
            } else if (filteredClients.isEmpty()) {
                item(key = "empty-search") {
                    EmptyClientsCard(
                        title = "Nenhum cliente encontrado",
                        detail = "Tente buscar por outro nome ou número de telefone.",
                        actionLabel = "Limpar busca",
                        onAction = { query = "" },
                    )
                }
            } else {
                item(key = "clients-card") {
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            filteredClients.forEachIndexed { index, client ->
                                key(client.id) {
                                    if (index > 0) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(start = 16.dp),
                                            thickness = 1.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant,
                                        )
                                    }
                                    val status = statuses[client.id] ?: EMPTY_CLIENT_STATUS
                                    val formattedPhone = remember(client.phone) { formatPhone(client.phone) }
                                    ClientRow(
                                        client = client,
                                        formattedPhone = formattedPhone,
                                        status = status,
                                        onClick = {
                                            editingClientId = client.id
                                            formName = client.name
                                            formPhone = client.phone
                                            nameError = false
                                            phoneError = false
                                            clientSaveError = null
                                            duplicateClientId = null
                                            sheetOpen = true
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        LabeledFab(
            label = "Novo cliente",
            icon = Icons.Filled.Add,
            onClick = {
                editingClientId = null
                formName = ""
                formPhone = ""
                nameError = false
                phoneError = false
                clientSaveError = null
                duplicateClientId = null
                sheetOpen = true
            },
            modifier = Modifier.align(Alignment.BottomEnd),
        )
    }

    if (sheetOpen) {
        val busyNow by rememberUpdatedState(host.busy)
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { target -> target != SheetValue.Hidden || canDismissClientesSheet(busyNow) },
        )
        val editingSummary = remember(editingClientId, data.appointments, data.zone, nowEpochMs) {
            editingClientId?.let { buildClientVisitSummary(it, data.appointments, nowEpochMs, data.zone) }
        }
        val duplicateClient = duplicateClientId?.let { id -> clients.find { it.id == id } }
        fun saveFormClient() {
            val trimmedName = formName.trim()
            val trimmedPhone = formPhone.trim()
            val validName = trimmedName.isNotEmpty()
            val validPhone = isValidClientPhone(trimmedPhone)
            nameError = !validName
            phoneError = !validPhone
            clientSaveError = null
            if (!validName || !validPhone) return
            val existingId = editingClientId
            val targetId = existingId ?: UUID.randomUUID().toString()
            host.execute {
                runInsideOverlay(onError = { clientSaveError = it }) {
                    db.withTransaction {
                        val existing = existingId?.let { dao.client(it) }
                        val nameConfirmed = resolveSavedClientNameConfirmed(existing, trimmedName)
                        dao.saveClient(
                            ClientEntity(
                                id = targetId,
                                name = trimmedName,
                                phone = trimmedPhone,
                                source = existing?.source,
                                nameConfirmed = nameConfirmed,
                            ),
                        )
                    }
                    withContext(Dispatchers.Main) {
                        sheetOpen = false
                        editingClientId = null
                        formName = ""
                        formPhone = ""
                        nameError = false
                        phoneError = false
                        clientSaveError = null
                        duplicateClientId = null
                    }
                    "Cliente salvo."
                }
            }
        }
        ModalBottomSheet(
            onDismissRequest = {
                if (canDismissClientesSheet(busyNow)) {
                    sheetOpen = false
                    clientSaveError = null
                    duplicateClientId = null
                }
            },
            sheetState = sheetState,
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = canDismissClientesSheet(host.busy)),
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (editingClientId == null) "Novo cliente" else "Editar cliente",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (editingSummary != null) {
                        Text(
                            text = editingSummary.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (editingSummary.hasUpcoming) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = formName,
                    onValueChange = {
                        formName = it
                        if (nameError && it.isNotBlank()) nameError = false
                        clientSaveError = null
                    },
                    label = { Text("Nome do cliente") },
                    singleLine = true,
                    isError = nameError,
                    supportingText = if (nameError) {
                        { Text("Informe o nome do cliente.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = formPhone,
                    onValueChange = {
                        formPhone = it
                        duplicateClientId = null
                        if (phoneError && isValidClientPhone(it)) phoneError = false
                        clientSaveError = null
                    },
                    label = { Text("Telefone") },
                    placeholder = { Text("(34) 99999-9999") },
                    singleLine = true,
                    isError = phoneError,
                    supportingText = if (phoneError) {
                        { Text("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Phone,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                clientSaveError?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }

                if (duplicateClient != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = formatDuplicatePhoneWarning(duplicateClient.name),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Button(
                                enabled = !host.busy,
                                onClick = {
                                    query = duplicateClient.name
                                    sheetOpen = false
                                    editingClientId = null
                                    formName = ""
                                    formPhone = ""
                                    nameError = false
                                    phoneError = false
                                    clientSaveError = null
                                    duplicateClientId = null
                                },
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text("Usar esse cliente", style = MaterialTheme.typography.labelLarge)
                            }
                            OutlinedButton(
                                enabled = !host.busy,
                                onClick = { saveFormClient() },
                                shape = MaterialTheme.shapes.medium,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text("Salvar mesmo assim", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                } else {
                    Button(
                        enabled = !host.busy,
                        onClick = {
                            val trimmedName = formName.trim()
                            val trimmedPhone = formPhone.trim()
                            val validName = trimmedName.isNotEmpty()
                            val validPhone = isValidClientPhone(trimmedPhone)
                            nameError = !validName
                            phoneError = !validPhone
                            clientSaveError = null
                            if (validName && validPhone) {
                                val existingClient = editingClientId?.let { id -> clients.find { it.id == id } }
                                val duplicate = findDuplicateClientByPhone(
                                    phone = trimmedPhone,
                                    clients = clients,
                                    excludeClientId = editingClientId,
                                    originalPhone = existingClient?.phone,
                                )
                                if (duplicate != null) {
                                    duplicateClientId = duplicate.id
                                } else {
                                    saveFormClient()
                                }
                            }
                        },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) {
                        Text(
                            text = if (editingClientId == null) "Adicionar cliente" else "Salvar cliente",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }

                TextButton(
                    enabled = canDismissClientesSheet(host.busy),
                    onClick = {
                        if (canDismissClientesSheet(busyNow)) {
                            sheetOpen = false
                            clientSaveError = null
                            duplicateClientId = null
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun ClientSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        interactionSource = interactionSource,
        decorationBox = { innerTextField ->
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    1.dp,
                    if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(start = 16.dp, end = if (query.isNotEmpty()) 4.dp else 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Box(
                        modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Buscar por nome ou telefone",
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Limpar busca",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun ClientRow(
    client: ClientEntity,
    formattedPhone: String,
    status: ClientStatusLabel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val rowWidth = maxWidth
        val stackStatus = rowWidth.value / fontScale.coerceAtLeast(1f) < 200f
        val statusMaxWidth = (rowWidth * 0.38f).coerceAtLeast(72.dp)
        val statusColor = if (status.isToday) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        val statusStyle = MaterialTheme.typography.bodySmall.copy(
            fontSize = 13.sp,
            fontWeight = if (status.isToday) FontWeight.Medium else FontWeight.Normal,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val tintAvatar = shouldTintClientAvatar(status)
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(
                        if (tintAvatar) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = nameInitials(client.name),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (tintAvatar) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    softWrap = false,
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = client.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (stackStatus) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formattedPhone.ifEmpty { "Sem telefone" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (stackStatus) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (stackStatus && status.text.isNotEmpty()) {
                    Text(
                        text = status.text,
                        style = statusStyle,
                        color = statusColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!stackStatus && status.text.isNotEmpty()) {
                Text(
                    text = status.text,
                    style = statusStyle,
                    color = statusColor,
                    maxLines = 2,
                    textAlign = TextAlign.End,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = statusMaxWidth),
                )
            }
        }
    }
}

@Composable
private fun EmptyClientsCard(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (actionLabel != null && onAction != null) {
                TextButton(
                    onClick = onAction,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
