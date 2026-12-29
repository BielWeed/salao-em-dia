package com.barberflow.app.agenda

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.barbearia.IndexedClientSearch
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.DicaDaBusca
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.first

internal const val CHANGE_CLIENT_SEARCH_THRESHOLD = 8

private val CHANGE_CLIENT_CARD_CORNER_RADIUS = 16.dp
private val CHANGE_CLIENT_CARD_SHAPE_SINGLE = RoundedCornerShape(CHANGE_CLIENT_CARD_CORNER_RADIUS)
private val CHANGE_CLIENT_CARD_SHAPE_TOP = RoundedCornerShape(
    topStart = CHANGE_CLIENT_CARD_CORNER_RADIUS,
    topEnd = CHANGE_CLIENT_CARD_CORNER_RADIUS,
)
private val CHANGE_CLIENT_CARD_SHAPE_BOTTOM = RoundedCornerShape(
    bottomStart = CHANGE_CLIENT_CARD_CORNER_RADIUS,
    bottomEnd = CHANGE_CLIENT_CARD_CORNER_RADIUS,
)

private val CHANGE_CLIENT_DAY_MONTH_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd/MM", AGENDA_LOCALE)
private val CHANGE_CLIENT_A11Y_DAY_MONTH_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("d 'de' MMMM", AGENDA_LOCALE)
private val CHANGE_CLIENT_A11Y_FULL_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", AGENDA_LOCALE)

internal fun shouldShowClientSearch(totalClients: Int): Boolean =
    totalClients > CHANGE_CLIENT_SEARCH_THRESHOLD

private fun formatChangeClientConfirmPrompt(
    startsAtEpochMs: Long,
    zone: ZoneId,
    currentClientName: String,
    newClientName: String,
    nowEpochMs: Long,
    sameYearFormatter: DateTimeFormatter,
    otherYearFormatter: DateTimeFormatter,
): String {
    val startZoned = Instant.ofEpochMilli(startsAtEpochMs).atZone(zone)
    val todayYear = Instant.ofEpochMilli(nowEpochMs).atZone(zone).year
    val dateFormatter = if (startZoned.year == todayYear) sameYearFormatter else otherYearFormatter
    val formattedDate = startZoned.toLocalDate().format(dateFormatter)
    val time = startZoned.toLocalTime().format(TIME_FORMATTER)
    return "Passar o horário de $formattedDate às $time de $currentClientName para $newClientName?"
}

internal fun formatChangeClientConfirmMessage(
    startsAtEpochMs: Long,
    zone: ZoneId,
    currentClientName: String,
    newClientName: String,
    nowEpochMs: Long = startsAtEpochMs,
): String = formatChangeClientConfirmPrompt(
    startsAtEpochMs = startsAtEpochMs,
    zone = zone,
    currentClientName = currentClientName,
    newClientName = newClientName,
    nowEpochMs = nowEpochMs,
    sameYearFormatter = CHANGE_CLIENT_DAY_MONTH_FORMATTER,
    otherYearFormatter = DATE_BR_FORMATTER,
)

internal fun formatChangeClientConfirmDescription(
    startsAtEpochMs: Long,
    zone: ZoneId,
    currentClientName: String,
    newClientName: String,
    nowEpochMs: Long = startsAtEpochMs,
): String = formatChangeClientConfirmPrompt(
    startsAtEpochMs = startsAtEpochMs,
    zone = zone,
    currentClientName = currentClientName,
    newClientName = newClientName,
    nowEpochMs = nowEpochMs,
    sameYearFormatter = CHANGE_CLIENT_A11Y_DAY_MONTH_FORMATTER,
    otherYearFormatter = CHANGE_CLIENT_A11Y_FULL_DATE_FORMATTER,
)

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
    clientsLoaded: Boolean = true,
) {
    val showSearch = shouldShowClientSearch(clients.size)
    val effectiveQuery = if (showSearch) searchQuery else ""
    val clientSearchIndex = remember(clients) { IndexedClientSearch.from(clients) }
    val filteredClients = remember(clientSearchIndex, effectiveQuery) {
        clientSearchIndex.filter(effectiveQuery)
    }

    val hasOtherClient = remember(clients, currentClientId) { clients.any { it.id != currentClientId } }
    val cardBackgroundColor = MaterialTheme.colorScheme.surface
    val cardBorderColor = MaterialTheme.colorScheme.outlineVariant
    val listState = rememberLazyListState()
    val errorItemIndex = if (showSearch) 5 else 4
    LaunchedEffect(errorMessage, errorItemIndex) {
        if (errorMessage.isNullOrBlank()) return@LaunchedEffect
        if (listState.firstVisibleItemIndex > errorItemIndex) {
            listState.scrollToItem(errorItemIndex)
            return@LaunchedEffect
        }
        val info = snapshotFlow { listState.layoutInfo }.first { layout ->
            if (layout.visibleItemsInfo.isEmpty()) return@first false
            val lastIndex = layout.visibleItemsInfo.last().index
            if (lastIndex < errorItemIndex) return@first true
            layout.visibleItemsInfo.any { it.key == "error" } ||
                layout.visibleItemsInfo.firstOrNull { it.index == errorItemIndex } == null
        }
        val errorItem = info.visibleItemsInfo.firstOrNull { it.key == "error" }
        val fullyVisible = errorItem != null &&
            errorItem.offset >= info.viewportStartOffset &&
            errorItem.offset + errorItem.size <= info.viewportEndOffset
        if (!fullyVisible) {
            listState.scrollToItem(errorItemIndex)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .ladosLivres()
            .navigationBarsPadding()
            .imePadding(),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(key = "header") {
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
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
            }
        }

        item(key = "subtitle") {
            Text(
                text = "$currentClientName · $serviceName · $professionalName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
            )
        }

        item(key = "divider") {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
            )
        }

        item(key = "section-label") {
            AgendaSectionLabel(
                text = "Escolha o cliente",
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
            )
        }

        if (showSearch) {
            item(key = "search") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { if (enabled && clientsLoaded) onSearchChange(it) },
                    enabled = enabled && clientsLoaded,
                    placeholder = {
                        DicaDaBusca(texto = "Buscar por nome", curta = "Buscar")
                    },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = { if (enabled && clientsLoaded) onSearchChange("") },
                                enabled = enabled && clientsLoaded,
                            ) {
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
                        .padding(start = 24.dp, end = 24.dp, top = 14.dp)
                        .semantics { contentDescription = "Buscar cliente por nome ou telefone" },
                )
            }
        }

        errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            item(key = "error") {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(start = 24.dp, end = 24.dp, top = 14.dp)
                        .semantics { liveRegion = LiveRegionMode.Assertive },
                )
            }
        }

        if (!clientsLoaded && filteredClients.isEmpty()) {
            item(key = "loading-clients") {
                ChangeClientEmptyHint(
                    text = "Carregando…",
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                    liveRegion = LiveRegionMode.Polite,
                )
            }
        } else if (filteredClients.isNotEmpty()) {
            if (!clientsLoaded) {
                item(key = "loading-clients") {
                    ChangeClientEmptyHint(
                        text = "Carregando…",
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                        liveRegion = LiveRegionMode.Polite,
                    )
                }
            }
            itemsIndexed(
                items = filteredClients,
                key = { _, candidate -> candidate.id },
                contentType = { _, _ -> "client" },
            ) { index, candidate ->
                val isFirst = index == 0
                val isLast = index == filteredClients.lastIndex
                val isCurrent = candidate.id == currentClientId
                val displayName = safeDisplayName(candidate.name, DEFAULT_CLIENT_NAME)
                val formattedPhone = remember(candidate.phone) { formatPhone(candidate.phone) }
                val initials = remember(displayName) { clientInitials(displayName) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 24.dp,
                            end = 24.dp,
                            top = if (isFirst) 14.dp else 0.dp,
                        )
                        .groupedChangeClientCardItem(
                            isFirst = isFirst,
                            isLast = isLast,
                            backgroundColor = cardBackgroundColor,
                            borderColor = cardBorderColor,
                        ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(
                                enabled = enabled && clientsLoaded && !isCurrent,
                                role = Role.Button,
                            ) {
                                if (enabled && clientsLoaded && !isCurrent) onSelectClient(candidate)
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
                            val initialsStyle = rememberAvatarInitialsStyle(
                                iniciais = initials,
                                estiloBase = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                diametro = 36.dp,
                            )
                            Text(
                                text = initials,
                                style = initialsStyle,
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        val allowFullClientName = LocalDensity.current.fontScale > 1f
                        AoLadoOuEmbaixo(
                            principal = {
                                Column {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = if (allowFullClientName) Int.MAX_VALUE else 3,
                                        overflow = if (allowFullClientName) TextOverflow.Clip else TextOverflow.Ellipsis,
                                    )
                                    if (formattedPhone.isNotEmpty()) {
                                        Text(
                                            text = formattedPhone,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.width(IntrinsicSize.Max),
                                        )
                                    }
                                }
                            },
                            lateral = {
                                if (isCurrent) {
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
                            },
                            modifier = Modifier.weight(1f),
                            vao = 8.dp,
                            vaoEmbaixo = 4.dp,
                        )
                    }
                    if (!isLast) {
                        HorizontalDivider(
                            color = cardBorderColor,
                            modifier = Modifier.padding(start = 64.dp),
                        )
                    }
                }
            }
            if (clientsLoaded && !hasOtherClient) {
                item(key = "only-current-hint") {
                    Text(
                        text = "Cadastre outro cliente na aba Clientes para poder trocar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                    )
                }
            }
        } else if (clients.isNotEmpty()) {
            item(key = "empty-search") {
                ChangeClientEmptyHint(
                    text = "Nenhum cliente encontrado para \"$effectiveQuery\".",
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                )
            }
        } else {
            item(key = "empty-catalog") {
                ChangeClientEmptyHint(
                    text = "Nenhum cliente cadastrado ainda.",
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                )
            }
        }
    }
}

private fun Modifier.groupedChangeClientCardItem(
    isFirst: Boolean,
    isLast: Boolean,
    backgroundColor: Color,
    borderColor: Color,
    borderWidth: Dp = 1.dp,
): Modifier {
    val shape = when {
        isFirst && isLast -> CHANGE_CLIENT_CARD_SHAPE_SINGLE
        isFirst -> CHANGE_CLIENT_CARD_SHAPE_TOP
        isLast -> CHANGE_CLIENT_CARD_SHAPE_BOTTOM
        else -> RectangleShape
    }
    return this
        .clip(shape)
        .background(backgroundColor, shape)
        .drawWithCache {
            val stroke = borderWidth.toPx()
            val half = stroke / 2f
            val w = size.width
            val h = size.height
            val maxR = minOf(CHANGE_CLIENT_CARD_CORNER_RADIUS.toPx(), w / 2f, h / 2f)
            val r = (maxR - half).coerceAtLeast(0f)
            val path = when {
                w <= stroke || h <= 0f -> null
                isFirst && isLast -> null
                isFirst -> Path().apply {
                    moveTo(half, h)
                    lineTo(half, half + r)
                    if (r > 0f) {
                        arcTo(
                            rect = Rect(half, half, half + 2f * r, half + 2f * r),
                            startAngleDegrees = 180f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                    }
                    lineTo(w - half - r, half)
                    if (r > 0f) {
                        arcTo(
                            rect = Rect(w - half - 2f * r, half, w - half, half + 2f * r),
                            startAngleDegrees = 270f,
                            sweepAngleDegrees = 90f,
                            forceMoveTo = false,
                        )
                    }
                    lineTo(w - half, h)
                }
                isLast -> Path().apply {
                    moveTo(half, 0f)
                    lineTo(half, h - half - r)
                    if (r > 0f) {
                        arcTo(
                            rect = Rect(half, h - half - 2f * r, half + 2f * r, h - half),
                            startAngleDegrees = 180f,
                            sweepAngleDegrees = -90f,
                            forceMoveTo = false,
                        )
                    }
                    lineTo(w - half - r, h - half)
                    if (r > 0f) {
                        arcTo(
                            rect = Rect(w - half - 2f * r, h - half - 2f * r, w - half, h - half),
                            startAngleDegrees = 90f,
                            sweepAngleDegrees = -90f,
                            forceMoveTo = false,
                        )
                    }
                    lineTo(w - half, 0f)
                }
                else -> null
            }
            val strokeStyle = Stroke(width = stroke)
            onDrawWithContent {
                drawContent()
                if (w <= stroke || h <= 0f) return@onDrawWithContent
                when {
                    isFirst && isLast -> {
                        drawRoundRect(
                            color = borderColor,
                            topLeft = Offset(half, half),
                            size = Size(w - stroke, (h - stroke).coerceAtLeast(0f)),
                            cornerRadius = CornerRadius(r, r),
                            style = strokeStyle,
                        )
                    }
                    path != null -> {
                        drawPath(path = path, color = borderColor, style = strokeStyle)
                    }
                    else -> {
                        drawLine(
                            color = borderColor,
                            start = Offset(half, 0f),
                            end = Offset(half, h),
                            strokeWidth = stroke,
                        )
                        drawLine(
                            color = borderColor,
                            start = Offset(w - half, 0f),
                            end = Offset(w - half, h),
                            strokeWidth = stroke,
                        )
                    }
                }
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
    nowEpochMs: Long = startsAtEpochMs,
    confirmEnabled: Boolean = enabled,
    dataLoaded: Boolean = true,
) {
    val loaded = dataLoaded && LocalStoreZoneLoaded.current
    val canConfirm = enabled && confirmEnabled && loaded
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { AgendaDialogTitleText("Trocar cliente?") },
        text = {
            if (!loaded) {
                Text(
                    text = "Carregando…",
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else {
                val confirmDescription = formatChangeClientConfirmDescription(
                    startsAtEpochMs = startsAtEpochMs,
                    zone = zone,
                    currentClientName = currentClientName,
                    newClientName = newClientName,
                    nowEpochMs = nowEpochMs,
                )
                Text(
                    text = formatChangeClientConfirmMessage(
                        startsAtEpochMs = startsAtEpochMs,
                        zone = zone,
                        currentClientName = currentClientName,
                        newClientName = newClientName,
                        nowEpochMs = nowEpochMs,
                    ),
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .semantics { contentDescription = confirmDescription },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = { if (canConfirm) onConfirm() },
            ) {
                AgendaDialogButtonText("Passar horário")
            }
        },
        dismissButton = {
            TextButton(
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = { if (enabled) onDismiss() },
            ) {
                AgendaDialogButtonText("Cancelar")
            }
        },
    )
}

@Composable
private fun ChangeClientEmptyHint(
    text: String,
    modifier: Modifier = Modifier,
    liveRegion: LiveRegionMode? = null,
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
            modifier = Modifier
                .padding(14.dp)
                .then(
                    if (liveRegion != null) {
                        Modifier.semantics { this.liveRegion = liveRegion }
                    } else {
                        Modifier
                    },
                ),
        )
    }
}
