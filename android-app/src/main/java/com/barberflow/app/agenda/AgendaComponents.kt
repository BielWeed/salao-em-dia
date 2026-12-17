package com.barberflow.app.agenda

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.theme.BarberColors
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/** Tons pontuais do desenho aprovado sem token direto no ColorScheme. */
internal val AgendaSegmentedTrackColor = Color(0xFFF2EAED)
internal val AgendaCancelledCardColor = Color(0xFFF3ECEF)
internal val AgendaFreeSlotBorderColor = Color(0xFF94858D)
internal val AgendaDragHandleColor = Color(0xFF9B8C94)
internal val AgendaMutedTextColor = Color(0xFF72636B)

@Composable
internal fun AgendaSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(AGENDA_LOCALE),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
internal fun SelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showCheckWhenSelected: Boolean = true,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.small,
        leadingIcon = if (selected && showCheckWhenSelected) {
            { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else {
            null
        },
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface,
            labelColor = MaterialTheme.colorScheme.onSurface,
            iconColor = MaterialTheme.colorScheme.onSurface,
            selectedContainerColor = BarberColors.ChipSelected,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondary,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondary,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            borderColor = MaterialTheme.colorScheme.outlineVariant,
            selectedBorderColor = BarberColors.ChipSelected,
            borderWidth = 1.dp,
            selectedBorderWidth = 1.dp,
        ),
    )
}

@Composable
internal fun BookingDaySelectorRow(
    days: List<BookingDayChip>,
    onSelectDate: (LocalDate) -> Unit,
    onOpenDatePicker: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 24.dp),
) {
    val listState = rememberLazyListState()
    val selectedIndex = days.indexOfFirst { it.isSelected }
    LaunchedEffect(selectedIndex) {
        if (selectedIndex >= 0) {
            listState.animateScrollToItem(selectedIndex)
        }
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = contentPadding,
    ) {
        items(days, key = { it.date.toString() }) { chip ->
            SelectableChip(
                label = chip.label,
                selected = chip.isSelected,
                enabled = enabled,
                showCheckWhenSelected = false,
                onClick = { onSelectDate(chip.date) },
            )
        }
        item(key = "outra-data") {
            Surface(
                onClick = onOpenDatePicker,
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CalendarMonth,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Outra data",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

internal fun timeSlotColumns(availableWidthDp: Float, fontScale: Float): Int {
    val safeScale = fontScale.coerceAtLeast(1f)
    val gapDp = 8f
    val minCellDp = 48f * safeScale + 12f
    val fit = ((availableWidthDp + gapDp) / (minCellDp + gapDp)).toInt()
    return fit.coerceIn(1, 4)
}

@Composable
internal fun TimeSlotGrid(
    slots: List<LocalTime>,
    selectedTime: LocalTime?,
    onSelectTime: (LocalTime) -> Unit,
    emptyMessage: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    hideEmptyState: Boolean = false,
) {
    if (slots.isEmpty()) {
        if (hideEmptyState) return
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Text(
                text = emptyMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val columns = timeSlotColumns(maxWidth.value, fontScale)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            slots.chunked(columns).forEach { rowSlots ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowSlots.forEach { slot ->
                        val isSelected = slot == selectedTime
                        Surface(
                            onClick = { onSelectTime(slot) },
                            enabled = enabled,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .semantics { selected = isSelected },
                            shape = MaterialTheme.shapes.small,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                            border = if (isSelected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = slot.format(TIME_FORMATTER),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 15.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                    repeat(columns - rowSlots.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppointmentCard(
    item: AgendaAppointmentItem,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (item.isCancelled) AgendaCancelledCardColor else MaterialTheme.colorScheme.surface
    val border = when {
        item.isCancelled -> null
        item.isNextUp -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    val timeColor = when {
        item.isCancelled -> AgendaMutedTextColor
        item.isNextUp -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val timeWeight = when {
        item.isCancelled -> FontWeight.Normal
        item.isNextUp -> FontWeight.Bold
        else -> FontWeight.Medium
    }

    val startLabel = item.startsAt.format(TIME_FORMATTER)
    val subtitle = buildString {
        append(item.serviceName)
        append(" · ")
        append(item.professionalName)
        if (item.isPast) append(" · já passou")
    }
    val clickableDescription = buildString {
        append(startLabel)
        append(", ")
        append(item.clientName)
        append(", ")
        append(subtitle)
        if (!item.isPast) {
            append(", ")
            append("${item.durationMinutes} min")
        }
    }

    val cardContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.clientName,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                    textDecoration = if (item.isCancelled) TextDecoration.LineThrough else TextDecoration.None,
                    color = when {
                        item.isCancelled -> AgendaMutedTextColor
                        item.isPast -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.isCancelled) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Text(
                        text = "Cancelado",
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            } else if (!item.isPast) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${item.durationMinutes} min",
                    style = MaterialTheme.typography.labelMedium.copy(
                        letterSpacing = 0.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = startLabel,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = timeWeight),
            color = timeColor,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .widthIn(min = 48.dp)
                .padding(top = 12.dp),
        )
        if (item.isCancelled) {
            Surface(
                modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.medium,
                color = containerColor,
                content = cardContent,
            )
        } else {
            Surface(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier
                    .weight(1f)
                    .semantics { contentDescription = clickableDescription },
                shape = MaterialTheme.shapes.medium,
                color = containerColor,
                border = border,
                content = cardContent,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private val ALL_SELECTABLE_DATES = object : SelectableDates {}

@OptIn(ExperimentalMaterial3Api::class)
internal fun minDateSelectableDates(minDate: LocalDate?): SelectableDates {
    if (minDate == null) return ALL_SELECTABLE_DATES
    val minDateUtcMillis = minDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    return object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long): Boolean =
            utcTimeMillis >= minDateUtcMillis

        override fun isSelectableYear(year: Int): Boolean =
            year >= minDate.year
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaDatePickerDialog(
    initialDate: LocalDate,
    onDismiss: () -> Unit,
    onSelect: (LocalDate) -> Unit,
    minDate: LocalDate? = null,
) {
    val configuration = Configuration(LocalConfiguration.current).apply { setLocale(AGENDA_LOCALE) }
    CompositionLocalProvider(LocalConfiguration provides configuration) {
        val selectableDates = remember(minDate) { minDateSelectableDates(minDate) }
        val effectiveInitialDate = if (minDate != null && initialDate.isBefore(minDate)) minDate else initialDate
        val state = rememberDatePickerState(
            initialSelectedDateMillis = effectiveInitialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = selectableDates,
        )
        val selectedDate = state.selectedDateMillis?.let { millis ->
            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
        }
        val canConfirm = selectedDate != null && (minDate == null || !selectedDate.isBefore(minDate))
        DatePickerDialog(
            onDismissRequest = onDismiss,
            confirmButton = {
                TextButton(
                    enabled = canConfirm,
                    onClick = {
                        if (selectedDate != null && (minDate == null || !selectedDate.isBefore(minDate))) {
                            onSelect(selectedDate)
                        }
                    },
                ) { Text("Selecionar") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
        ) {
            DatePicker(
                state = state,
                title = { Text("Selecione a data", Modifier.padding(16.dp)) },
                headline = {
                    Text(
                        text = selectedDate?.format(DATE_BR_FORMATTER) ?: "Escolha uma data",
                        modifier = Modifier.padding(16.dp),
                    )
                },
                showModeToggle = false,
            )
        }
    }
}

@Composable
internal fun EncaixeSlotControls(
    selectedEncaixe: LocalTime?,
    errorMessage: String?,
    enabled: Boolean,
    onOpenTimePicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (selectedEncaixe != null) {
            Surface(
                onClick = onOpenTimePicker,
                enabled = enabled,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics { selected = true },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.primary,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                    Text(
                        text = "${selectedEncaixe.format(TIME_FORMATTER)} · encaixe",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        TextButton(
            onClick = onOpenTimePicker,
            enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp),
            contentPadding = PaddingValues(start = 0.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
        ) {
            Icon(
                imageVector = Icons.Outlined.Schedule,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "Outro horário",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaTimePickerDialog(
    initialTime: LocalTime,
    onDismiss: () -> Unit,
    onSelect: (LocalTime) -> Unit,
) {
    val state = rememberTimePickerState(
        initialHour = initialTime.hour,
        initialMinute = initialTime.minute,
        is24Hour = true,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Outro horário") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TimePicker(state = state)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSelect(LocalTime.of(state.hour, state.minute)) },
            ) { Text("Selecionar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}
