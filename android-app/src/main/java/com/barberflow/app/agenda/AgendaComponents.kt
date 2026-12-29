package com.barberflow.app.agenda

import android.content.res.Configuration
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerState
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.theme.BarberColors
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale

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
        modifier = modifier.semantics { heading() },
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
    maxLines: Int = 1,
    contentDescription: String? = null,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .heightIn(min = 48.dp)
            .let { base ->
                if (contentDescription != null) {
                    base.semantics { this.contentDescription = contentDescription }
                } else {
                    base
                }
            },
        shape = MaterialTheme.shapes.small,
        leadingIcon = if (selected && showCheckWhenSelected) {
            { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else {
            null
        },
        label = {
            val labelText: @Composable () -> Unit = {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = maxLines,
                    overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
                    modifier = if (maxLines > 1) Modifier.padding(vertical = 8.dp) else Modifier,
                )
            }
            if (contentDescription != null) {
                // O contêiner remove o rótulo curto da árvore mesclada sem apagá-lo da árvore sem mesclar.
                Box(Modifier.clearAndSetSemantics {}) {
                    labelText()
                }
            } else {
                labelText()
            }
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
            borderColor = MaterialTheme.colorScheme.outline,
            selectedBorderColor = BarberColors.ChipSelected,
            disabledBorderColor = MaterialTheme.colorScheme.outlineVariant,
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
                contentDescription = chip.contentDescription,
                enabled = enabled,
                showCheckWhenSelected = false,
                onClick = { onSelectDate(chip.date) },
            )
        }
        item(key = "outra-data") {
            Surface(
                onClick = onOpenDatePicker,
                enabled = enabled,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics { role = Role.Button },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    1.dp,
                    if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant,
                ),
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

private const val TIME_SLOT_GRID_VIRTUALIZATION_THRESHOLD = 48
private val TIME_SLOT_GRID_MAX_HEIGHT = 360.dp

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
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val columns = timeSlotColumns(maxWidth.value, fontScale)
        val rows = remember(slots, columns) { slots.chunked(columns) }
        if (slots.size > TIME_SLOT_GRID_VIRTUALIZATION_THRESHOLD) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = TIME_SLOT_GRID_MAX_HEIGHT),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(
                    items = rows,
                    key = { row -> row.first().toSecondOfDay() },
                    contentType = { "time-slot-row" },
                ) { rowSlots ->
                    TimeSlotGridRow(
                        rowSlots = rowSlots,
                        columns = columns,
                        selectedTime = selectedTime,
                        enabled = enabled,
                        onSelectTime = onSelectTime,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEach { rowSlots ->
                    TimeSlotGridRow(
                        rowSlots = rowSlots,
                        columns = columns,
                        selectedTime = selectedTime,
                        enabled = enabled,
                        onSelectTime = onSelectTime,
                    )
                }
            }
        }
    }
}

@Composable
private fun TimeSlotGridRow(
    rowSlots: List<LocalTime>,
    columns: Int,
    selectedTime: LocalTime?,
    enabled: Boolean,
    onSelectTime: (LocalTime) -> Unit,
) {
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
                    .semantics {
                        role = Role.Button
                        selected = isSelected
                    },
                shape = MaterialTheme.shapes.small,
                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                border = if (isSelected) null else BorderStroke(
                    1.dp,
                    if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant,
                ),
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

    val stackTrailing = LocalDensity.current.fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    val allowFullClientName = LocalDensity.current.fontScale > 1f
    val trailingBadge: (@Composable () -> Unit)? = when {
        item.isCancelled -> {
            {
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
            }
        }
        !item.isPast -> {
            {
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
        else -> null
    }

    val cardContent: @Composable (clearSemantics: Boolean) -> Unit = { clearSemantics ->
        val contentSemantics = if (clearSemantics) Modifier.clearAndSetSemantics {} else Modifier
        if (stackTrailing) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .then(contentSemantics),
                verticalArrangement = Arrangement.spacedBy(4.dp),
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
                    maxLines = if (allowFullClientName) Int.MAX_VALUE else 3,
                    overflow = if (allowFullClientName) TextOverflow.Clip else TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                trailingBadge?.invoke()
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .then(contentSemantics),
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
                        maxLines = if (allowFullClientName) Int.MAX_VALUE else 3,
                        overflow = if (allowFullClientName) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (trailingBadge != null) {
                    Spacer(Modifier.width(8.dp))
                    trailingBadge()
                }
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
                content = { cardContent(false) },
            )
        } else {
            Surface(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        role = Role.Button
                        contentDescription = clickableDescription
                    },
                shape = MaterialTheme.shapes.medium,
                color = containerColor,
                border = border,
                content = { cardContent(true) },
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

private val COMPACT_MONTH_YEAR_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMMM 'de' yyyy", AGENDA_LOCALE)
private val COMPACT_DAY_A11Y_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEEE, d 'de' MMMM 'de' yyyy", AGENDA_LOCALE)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaDatePickerDialog(
    initialDate: LocalDate,
    onDismiss: () -> Unit,
    onSelect: (LocalDate) -> Unit,
    minDate: LocalDate? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = Instant.ofEpochMilli(agendaNowEpochMs()).atZone(zone).toLocalDate(),
    confirmEnabled: Boolean = true,
) {
    val configuration = Configuration(LocalConfiguration.current).apply { setLocale(AGENDA_LOCALE) }
    val useCompactDialog = configuration.screenWidthDp < 360 ||
        maxOf(configuration.fontScale, LocalDensity.current.fontScale) >= 1.3f
    CompositionLocalProvider(LocalConfiguration provides configuration) {
        // Guarda a data escolhida fora do state para preservá-la (ou avançá-la para hoje) se minDate virar na meia-noite.
        var currentDateIso by rememberSaveable { mutableStateOf<String?>(initialDate.toString()) }
        val seedDate = parseIsoDateOrNull(currentDateIso)?.let { picked ->
            if (minDate != null && picked.isBefore(minDate)) minDate else picked
        }
        val clampedSeedDate = seedDate
            ?.let(::clampAgendaDate)
            ?.takeIf { minDate == null || !it.isBefore(minDate) }
        val initialDisplayDate = clampedSeedDate ?: clampAgendaDate(minDate ?: today)
        val selectableDates = remember(minDate) { minDateSelectableDates(minDate) }
        // key(minDate) renova o estado e as células do DatePicker na virada do dia (Material3 guarda enabled por dia em cache).
        val state = key(minDate) {
            rememberDatePickerState(
                initialSelectedDateMillis = clampedSeedDate
                    ?.atStartOfDay(ZoneOffset.UTC)
                    ?.toInstant()
                    ?.toEpochMilli(),
                initialDisplayedMonthMillis = initialDisplayDate
                    .atStartOfDay(ZoneOffset.UTC)
                    .toInstant()
                    .toEpochMilli(),
                yearRange = AGENDA_YEAR_RANGE,
                selectableDates = selectableDates,
            )
        }
        val selectedDate = state.selectedDateMillis?.let { millis ->
            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
        }
        SideEffect {
            val next = selectedDate?.toString()
            if (currentDateIso != next) currentDateIso = next
        }
        val canConfirm = confirmEnabled &&
            selectedDate != null &&
            (minDate == null || !selectedDate.isBefore(minDate))
        val onConfirm = {
            if (canConfirm && selectedDate != null) {
                onSelect(selectedDate)
            }
        }
        if (useCompactDialog) {
            // No Material3 1.3.1, DatePickerDialog fixa requiredWidth(360.dp) e o DatePicker exige 12 + 7*48 + 12 = 360.dp.
            CompactDatePickerDialog(
                state = state,
                selectedDate = selectedDate,
                selectableDates = selectableDates,
                canConfirm = canConfirm,
                today = today,
                onDismiss = onDismiss,
                onConfirm = onConfirm,
            )
        } else {
            DatePickerDialog(
                onDismissRequest = onDismiss,
                confirmButton = {
                    TextButton(
                        enabled = canConfirm,
                        onClick = onConfirm,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { AgendaDialogButtonText("Selecionar") }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { AgendaDialogButtonText("Cancelar") }
                },
            ) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    key(minDate) {
                        DatePicker(
                            state = state,
                            title = { Text("Selecione a data", Modifier.padding(16.dp).semantics { heading() }) },
                            headline = {
                                Text(
                                    text = selectedDate?.format(DATE_BR_FORMATTER) ?: "Escolha uma data",
                                    modifier = Modifier
                                        .padding(16.dp)
                                        .let { base ->
                                            if (selectedDate != null) {
                                                base.semantics {
                                                    contentDescription = selectedDate.format(COMPACT_DAY_A11Y_FORMATTER)
                                                }
                                            } else {
                                                base
                                            }
                                        },
                                )
                            },
                            showModeToggle = false,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CompactDatePickerDialog(
    state: DatePickerState,
    selectedDate: LocalDate?,
    selectableDates: SelectableDates,
    canConfirm: Boolean,
    today: LocalDate,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val pickerColors: DatePickerColors = DatePickerDefaults.colors()
    val safeScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val baseTypography = MaterialTheme.typography
    val headlineFontSize = (32f / safeScale).coerceAtMost(baseTypography.headlineSmall.fontSize.value).sp
    val monthFontSize = (20f / safeScale).coerceAtMost(baseTypography.titleSmall.fontSize.value).sp
    val weekdayFontSize = (18f / safeScale).coerceAtMost(baseTypography.bodySmall.fontSize.value).sp
    val dayFontSize = (22f / safeScale).coerceAtMost(baseTypography.bodyMedium.fontSize.value).sp
    val displayedMonth = remember(state.displayedMonthMillis) {
        Instant.ofEpochMilli(state.displayedMonthMillis).atZone(ZoneOffset.UTC).toLocalDate().let {
            YearMonth.of(it.year, it.month)
        }
    }
    val prevMonth = displayedMonth.minusMonths(1)
    val nextMonth = displayedMonth.plusMonths(1)
    val canGoPrev = prevMonth.year in state.yearRange
    val canGoNext = nextMonth.year in state.yearRange
    val monthLabel = remember(displayedMonth) {
        displayedMonth.atDay(1).format(COMPACT_MONTH_YEAR_FORMATTER).replaceFirstChar { it.titlecase(AGENDA_LOCALE) }
    }
    val firstDayOfWeek = remember { WeekFields.of(AGENDA_LOCALE).firstDayOfWeek }
    val weekdayLabels = remember(firstDayOfWeek) {
        List(7) { offset ->
            val dayOfWeek = firstDayOfWeek.plus(offset.toLong())
            dayOfWeek.getDisplayName(java.time.format.TextStyle.NARROW, AGENDA_LOCALE).uppercase(AGENDA_LOCALE) to
                dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL_STANDALONE, AGENDA_LOCALE)
        }
    }
    val weeks = remember(displayedMonth, firstDayOfWeek) {
        val leadingEmpty = (displayedMonth.atDay(1).dayOfWeek.value - firstDayOfWeek.value + 7) % 7
        val cells = List<Int?>(leadingEmpty) { null } + (1..displayedMonth.lengthOfMonth()).toList()
        cells.chunked(7).map { row ->
            if (row.size == 7) row else row + List(7 - row.size) { null }
        }
    }
    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 4.dp, vertical = 8.dp)
                .widthIn(max = 360.dp)
                .heightIn(max = 568.dp)
                .fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = pickerColors.containerColor,
            tonalElevation = DatePickerDefaults.TonalElevation,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    AgendaDialogTitleText(
                        text = "Selecione a data",
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 4.dp),
                        style = baseTypography.labelLarge,
                        color = pickerColors.titleContentColor,
                        maxLines = if (safeScale > 1f) Int.MAX_VALUE else 2,
                        textModifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = selectedDate?.format(DATE_BR_FORMATTER) ?: "Escolha uma data",
                        style = baseTypography.headlineSmall.copy(
                            fontSize = headlineFontSize,
                            lineHeight = (headlineFontSize.value * 1.2f).sp,
                        ),
                        color = pickerColors.headlineContentColor,
                        maxLines = 2,
                        modifier = Modifier
                            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                            .let { base ->
                                if (selectedDate != null) {
                                    base.semantics {
                                        contentDescription = selectedDate.format(COMPACT_DAY_A11Y_FORMATTER)
                                    }
                                } else {
                                    base
                                }
                            },
                    )
                    HorizontalDivider(color = pickerColors.dividerColor)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = {
                                if (canGoPrev) {
                                    state.displayedMonthMillis = prevMonth.atDay(1)
                                        .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                                }
                            },
                            enabled = canGoPrev,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                contentDescription = "Mês anterior",
                                tint = if (canGoPrev) {
                                    pickerColors.navigationContentColor
                                } else {
                                    pickerColors.navigationContentColor.copy(alpha = 0.38f)
                                },
                            )
                        }
                        Text(
                            text = monthLabel,
                            style = baseTypography.titleSmall.copy(
                                fontSize = monthFontSize,
                                lineHeight = (monthFontSize.value * 1.2f).sp,
                            ),
                            color = pickerColors.navigationContentColor,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = {
                                if (canGoNext) {
                                    state.displayedMonthMillis = nextMonth.atDay(1)
                                        .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                                }
                            },
                            enabled = canGoNext,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "Próximo mês",
                                tint = if (canGoNext) {
                                    pickerColors.navigationContentColor
                                } else {
                                    pickerColors.navigationContentColor.copy(alpha = 0.38f)
                                },
                            )
                        }
                    }
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                    ) {
                        val circleSize = minOf(40.dp, ((maxWidth / 7f) - 2.dp).coerceAtLeast(0.dp))
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                weekdayLabels.forEach { (shortLabel, fullName) ->
                                    Text(
                                        text = shortLabel,
                                        style = baseTypography.bodySmall.copy(
                                            fontSize = weekdayFontSize,
                                            lineHeight = (weekdayFontSize.value * 1.2f).sp,
                                            letterSpacing = 0.sp,
                                        ),
                                        color = pickerColors.weekdayContentColor,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .weight(1f)
                                            .semantics { contentDescription = fullName },
                                    )
                                }
                            }
                            weeks.forEach { week ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    week.forEach { dayNumber ->
                                        if (dayNumber == null) {
                                            Spacer(modifier = Modifier.weight(1f).heightIn(min = 48.dp))
                                        } else {
                                            val dayDate = displayedMonth.atDay(dayNumber)
                                            val dayUtcMillis = dayDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                                            val isSelected = selectedDate == dayDate
                                            val isToday = dayDate == today
                                            val isEnabled = selectableDates.isSelectableYear(dayDate.year) &&
                                                selectableDates.isSelectableDate(dayUtcMillis)
                                            val dayLabel = dayDate.format(COMPACT_DAY_A11Y_FORMATTER)
                                            val circleColor = when {
                                                isSelected && isEnabled -> pickerColors.selectedDayContainerColor
                                                isSelected && !isEnabled -> pickerColors.disabledSelectedDayContainerColor
                                                else -> Color.Transparent
                                            }
                                            val textColor = when {
                                                isSelected && isEnabled -> pickerColors.selectedDayContentColor
                                                isSelected && !isEnabled -> pickerColors.disabledSelectedDayContentColor
                                                !isEnabled -> pickerColors.disabledDayContentColor
                                                isToday -> pickerColors.todayContentColor
                                                else -> pickerColors.dayContentColor
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 48.dp)
                                                    .semantics {
                                                        selected = isSelected
                                                        contentDescription = if (isToday) "Hoje, $dayLabel" else dayLabel
                                                    }
                                                    .clickable(
                                                        enabled = isEnabled,
                                                        role = Role.Button,
                                                        onClick = {
                                                            if (isEnabled) state.selectedDateMillis = dayUtcMillis
                                                        },
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(circleSize)
                                                        .clip(CircleShape)
                                                        .background(circleColor)
                                                        .then(
                                                            if (isToday && !isSelected) {
                                                                Modifier.border(1.dp, pickerColors.todayDateBorderColor, CircleShape)
                                                            } else {
                                                                Modifier
                                                            },
                                                        )
                                                        .clearAndSetSemantics {},
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text(
                                                        text = dayNumber.toString(),
                                                        style = baseTypography.bodyMedium.copy(
                                                            fontSize = dayFontSize,
                                                            lineHeight = (dayFontSize.value * 1.15f).sp,
                                                            letterSpacing = 0.sp,
                                                        ),
                                                        color = textColor,
                                                        textAlign = TextAlign.Center,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    val density = LocalDensity.current
                    val buttonMaxTextPx = if (constraints.hasBoundedWidth) {
                        (constraints.maxWidth - with(density) { 24.dp.roundToPx() }).coerceAtLeast(1)
                    } else {
                        null
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                        ) { AgendaDialogButtonText("Cancelar", maxWidthPx = buttonMaxTextPx) }
                        TextButton(
                            enabled = canConfirm,
                            onClick = onConfirm,
                            modifier = Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                        ) { AgendaDialogButtonText("Selecionar", maxWidthPx = buttonMaxTextPx) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EncaixeSlotControls(
    selectedEncaixe: LocalTime?,
    errorMessage: String?,
    enabled: Boolean,
    onOpenTimePicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // O motivo da recusa nasce embaixo do botão, quase sempre atrás do rodapé: a tela rola até ele. [aberturas] faz
    // valer também para a mesma recusa repetida, que não muda o texto.
    val motivoNaTela = remember { BringIntoViewRequester() }
    var aberturas by remember { mutableIntStateOf(0) }
    // Motivo que já estava na tela antes de girar: a pessoa pode ter rolado para outra parte, e a tela não pula de volta.
    val herdado = remember { errorMessage }
    val abrirRelogio = {
        aberturas++
        onOpenTimePicker()
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (selectedEncaixe != null) {
            Surface(
                onClick = abrirRelogio,
                enabled = enabled,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics {
                        role = Role.Button
                        selected = true
                    },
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
                    )
                }
            }
        }
        TextButton(
            onClick = abrirRelogio,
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
            // Pedir a rolagem antes de o texto ter lugar na tela não faz nada.
            var temLugar by remember { mutableStateOf(false) }
            LaunchedEffect(errorMessage, aberturas, temLugar) {
                if (temLugar && (aberturas > 0 || errorMessage != herdado)) motivoNaTela.bringIntoView()
            }
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .bringIntoViewRequester(motivoNaTela)
                    .onPlaced { temLugar = true }
                    .semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private class BoundedTimeInputState(
    private val delegate: TimePickerState,
) : TimePickerState by delegate {
    override var hour: Int
        get() = delegate.hour.coerceIn(0, 23)
        set(value) {
            // O TimeInput do Material3 1.3.1 só confere <= max e aceita "-9"; rejeitar aqui faz ele ignorar a entrada.
            require(value in 0..23)
            delegate.hour = value
        }

    override var minute: Int
        get() = delegate.minute.coerceIn(0, 59)
        set(value) {
            require(value in 0..59)
            delegate.minute = value
        }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AgendaTimePickerDialog(
    initialTime: LocalTime,
    onDismiss: () -> Unit,
    onSelect: (LocalTime) -> Unit,
    title: String = "Outro horário",
    resultLabel: (LocalTime) -> String = { "%02d:%02d".format(Locale.ROOT, it.hour, it.minute) },
    confirmEnabled: Boolean = true,
) {
    val state = rememberTimePickerState(
        initialHour = initialTime.hour,
        initialMinute = initialTime.minute,
        is24Hour = true,
    )
    val inputState = remember(state) { BoundedTimeInputState(state) }
    val config = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    // Mostrador de 256 dp corta em 320 dp e caixas fixas de 96×80 dp cortam displayLarge em letra grande.
    val useCompactInput = config.screenWidthDp < 360 || config.screenHeightDp < 480 || fontScale >= 1.3f
    if (useCompactInput) {
        val baseTypography = MaterialTheme.typography
        val safeScale = fontScale.coerceAtLeast(1f)
        val fittedTypography = if (safeScale > 1f) {
            val largeSp = (36f / safeScale).coerceAtMost(baseTypography.displayLarge.fontSize.value)
            val mediumSp = (32f / safeScale).coerceAtMost(baseTypography.displayMedium.fontSize.value)
            baseTypography.copy(
                displayLarge = baseTypography.displayLarge.copy(
                    fontSize = largeSp.sp,
                    lineHeight = (largeSp * 1.15f).sp,
                ),
                displayMedium = baseTypography.displayMedium.copy(
                    fontSize = mediumSp.sp,
                    lineHeight = (mediumSp * 1.18f).sp,
                ),
            )
        } else {
            baseTypography
        }
        // O campo vazio conta como zero.
        val typed = LocalTime.of(state.hour.coerceIn(0, 23), state.minute.coerceIn(0, 59))
        // Deitado, o teclado toma metade da altura: lado a lado, os campos e os botões cabem na metade que sobra.
        val ladoALado = config.screenHeightDp < 480 && config.screenWidthDp >= 480
        val campos: @Composable () -> Unit = {
            MaterialTheme(typography = fittedTypography) {
                TimeInput(state = inputState)
            }
        }
        val tituloDaHora: @Composable () -> Unit = {
            AgendaDialogTitleText(
                text = title,
                style = if (ladoALado) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textModifier = Modifier.semantics { heading() },
            )
        }
        val resultadoEBotoes: @Composable () -> Unit = {
            // Sem isto, apagar a hora e tocar em Selecionar viraria meia-noite sem ninguém ver.
            val formattedResult = resultLabel(typed)
            if (formattedResult.isNotBlank()) {
                Text(
                    text = "Vai ficar $formattedResult",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val buttonMaxTextPx = if (constraints.hasBoundedWidth) {
                    (constraints.maxWidth - with(density) { 24.dp.roundToPx() }).coerceAtLeast(1)
                } else {
                    null
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { AgendaDialogButtonText("Cancelar", maxWidthPx = buttonMaxTextPx) }
                    TextButton(
                        enabled = confirmEnabled,
                        onClick = { if (confirmEnabled) onSelect(typed) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { AgendaDialogButtonText("Selecionar", maxWidthPx = buttonMaxTextPx) }
                }
            }
        }
        BasicAlertDialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            // A janela tem o tamanho do conteúdo: com isto o Android a põe inteira acima do teclado.
            val janela = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect {
                @Suppress("DEPRECATION")
                janela?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            // Sem .imePadding(): com decorFitsSystemWindows padrão + ADJUST_RESIZE, o sistema já sobe a janela e ele dobraria.
            Surface(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = if (ladoALado) 4.dp else 16.dp)
                    .widthIn(max = if (ladoALado) 560.dp else 360.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
            ) {
                if (ladoALado) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        campos()
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            tituloDaHora()
                            resultadoEBotoes()
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        tituloDaHora()
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            campos()
                        }
                        resultadoEBotoes()
                    }
                }
            }
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { AgendaDialogTitleText(title, textModifier = Modifier.semantics { heading() }) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TimePicker(state = state)
                    val picked = LocalTime.of(state.hour.coerceIn(0, 23), state.minute.coerceIn(0, 59))
                    val formattedResult = resultLabel(picked)
                    if (formattedResult.isNotBlank()) {
                        Text(
                            text = "Vai ficar $formattedResult",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = confirmEnabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (confirmEnabled) {
                            val picked = LocalTime.of(
                                state.hour.coerceIn(0, 23),
                                state.minute.coerceIn(0, 59),
                            )
                            onSelect(picked)
                        }
                    },
                ) { AgendaDialogButtonText("Selecionar") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = onDismiss,
                ) { AgendaDialogButtonText("Cancelar") }
            },
        )
    }
}

@Composable
internal fun AgendaDialogTitleText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    textModifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val availablePx = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val fittedStyle = remember(text, style, availablePx, density, measurer) {
            estiloSemPartirPalavra(text, style, availablePx, measurer)
        }
        Text(
            text = text,
            style = fittedStyle,
            color = color,
            maxLines = maxLines,
            modifier = textModifier,
        )
    }
}

@Composable
internal fun AgendaDialogButtonText(
    text: String,
    maxWidthPx: Int? = null,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val baseStyle = LocalTextStyle.current
    val fallbackMaxWidthDp = (LocalConfiguration.current.screenWidthDp.dp - 112.dp).coerceIn(160.dp, 488.dp)
    val availablePx = maxWidthPx ?: with(density) { fallbackMaxWidthDp.roundToPx() }
    val fittedStyle = remember(text, baseStyle, availablePx, density, measurer) {
        estiloSemPartirPalavra(text, baseStyle, availablePx, measurer)
    }
    Text(
        text = text,
        style = fittedStyle,
    )
}
