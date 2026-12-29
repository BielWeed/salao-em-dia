package com.barberflow.app.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.agenda.AGENDA_LOCALE
import com.barberflow.app.agenda.AGENDA_WEEK_PAGE_COUNT
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AgendaDayChip
import com.barberflow.app.agenda.AgendaFreeSlotBorderColor
import com.barberflow.app.agenda.AgendaSectionLabel
import com.barberflow.app.agenda.AgendaSegmentedTrackColor
import com.barberflow.app.agenda.AgendaTimelineRow
import com.barberflow.app.agenda.AgendaViewMode
import com.barberflow.app.agenda.rememberPermitirEncaixe
import com.barberflow.app.agenda.AppointmentCard
import com.barberflow.app.agenda.SelectableChip
import com.barberflow.app.agenda.TIME_FORMATTER
import com.barberflow.app.agenda.activeServiceDurationsMs
import com.barberflow.app.agenda.agendaHeaderOverline
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.buildAgendaWeekStrip
import com.barberflow.app.agenda.buildDayTimeline
import com.barberflow.app.agenda.confirmedDatesInWeek
import com.barberflow.app.agenda.filterAgendaAppointments
import com.barberflow.app.agenda.formatEndTimeLabel
import com.barberflow.app.agenda.formatFriendlyDate
import com.barberflow.app.agenda.formatWeekRangeLabel
import com.barberflow.app.agenda.parseAgendaViewMode
import com.barberflow.app.agenda.parseIsoDateOrDefault
import com.barberflow.app.agenda.resolveEffectiveProfessionalFilter
import com.barberflow.app.agenda.resolveFocusedProfessionalId
import com.barberflow.app.agenda.weekMondayForPage
import com.barberflow.app.agenda.weekPageForDate
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.LocalFeedbackBottomReserve
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.TabHeader
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalTime
import java.util.Locale

private const val CLOCK_REFRESH_MS = 30_000L

/**
 * Agenda (tela 02 do desenho aprovado): visão Dia ou Semana, faixa de dias tocáveis + calendário,
 * filtro por profissional, cartões de agendamento e horários livres quando há um profissional em foco.
 * Assinatura congelada.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun AgendaScreen(db: AppDatabase, data: AppData, host: ScreenHost) {
    val zone = data.zone
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(host.busy)
    fun isBusyNow(): Boolean =
        busyNow ||
            currentExecutionState?.busy == true ||
            currentExecutionState?.inFlight?.get() == true
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowEpochMs by remember { mutableLongStateOf(agendaNowEpochMs()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowEpochMs = agendaNowEpochMs()
                withContext(Dispatchers.Main.immediate) { delay(CLOCK_REFRESH_MS) }
            }
        }
    }
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()

    var viewModeName by rememberSaveable { mutableStateOf(AgendaViewMode.DAY.name) }
    var userSelectedDate by rememberSaveable { mutableStateOf(false) }
    var selectedDateText by rememberSaveable { mutableStateOf(today.toString()) }
    LaunchedEffect(zone, today, storeZoneLoaded) {
        // Sem fuso salvo ainda, o fallback de São Paulo não pode descartar o dia escolhido nem mover selectedDateText.
        if (!storeZoneLoaded) return@LaunchedEffect
        // O dia escolhido virou hoje: volta a acompanhar o relógio, senão amanhã a tela fica presa em ontem.
        if (selectedDateText == today.toString()) userSelectedDate = false
        if (!userSelectedDate) {
            val todayText = today.toString()
            if (selectedDateText != todayText) {
                selectedDateText = todayText
            }
        }
    }
    var selectedProfessionalId by rememberSaveable { mutableStateOf("") }
    var showDatePicker by rememberSaveable { mutableStateOf(false) }

    val viewMode = parseAgendaViewMode(viewModeName)
    val selectedDate = parseIsoDateOrDefault(selectedDateText, today)
    val activeProfessionals = remember(data.professionals) { data.professionals.filter { it.active } }
    val effectiveFilterId = resolveEffectiveProfessionalFilter(activeProfessionals, selectedProfessionalId)
    val focusedProfessionalId = resolveFocusedProfessionalId(activeProfessionals, selectedProfessionalId)
    val activeDurationsMs = remember(
        data.services,
        focusedProfessionalId,
        data.professionalServices,
        data.professionalServicesLoaded,
    ) {
        if (focusedProfessionalId == null || !data.professionalServicesLoaded) {
            emptyList()
        } else {
            activeServiceDurationsMs(data.services, focusedProfessionalId, data.professionalServices)
        }
    }

    LaunchedEffect(data.professionalsLoaded, activeProfessionals, selectedProfessionalId) {
        if (data.professionalsLoaded && selectedProfessionalId.isNotEmpty() && effectiveFilterId == null) {
            selectedProfessionalId = ""
        }
    }

    val currentToday by rememberUpdatedState(today)
    val currentStoreZoneLoaded by rememberUpdatedState(storeZoneLoaded)
    val targetWeekPage = weekPageForDate(selectedDate)
    val weekPagerState = rememberPagerState(
        initialPage = targetWeekPage,
        pageCount = { AGENDA_WEEK_PAGE_COUNT },
    )
    LaunchedEffect(targetWeekPage, storeZoneLoaded) {
        if (!storeZoneLoaded) return@LaunchedEffect
        if (weekPagerState.currentPage != targetWeekPage) {
            weekPagerState.scrollToPage(targetWeekPage)
        }
    }
    LaunchedEffect(weekPagerState) {
        snapshotFlow { weekPagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { settledPage ->
                if (!currentStoreZoneLoaded) return@collect
                val currentSelected = parseIsoDateOrDefault(selectedDateText, currentToday)
                if (weekPageForDate(currentSelected) != settledPage) {
                    val newMonday = weekMondayForPage(settledPage)
                    val dayOffset = currentSelected.dayOfWeek.value - 1
                    val newDate = newMonday.plusDays(dayOffset.toLong())
                    userSelectedDate = newDate != currentToday
                    selectedDateText = newDate.toString()
                }
            }
    }

    val zoneAppointmentsLoaded = storeZoneLoaded && data.appointmentsLoaded
    val periodAppointments = remember(
        zoneAppointmentsLoaded,
        data.appointments,
        data.clients,
        data.professionals,
        data.services,
        selectedDate,
        viewMode,
        zone,
        nowEpochMs,
        effectiveFilterId,
    ) {
        if (!zoneAppointmentsLoaded) {
            emptyList()
        } else {
            filterAgendaAppointments(
                appointments = data.appointments,
                clients = data.clients,
                professionals = data.professionals,
                services = data.services,
                selectedDate = selectedDate,
                mode = viewMode,
                zone = zone,
                nowEpochMs = nowEpochMs,
                professionalFilterId = effectiveFilterId,
            )
        }
    }

    val permitirEncaixe by rememberPermitirEncaixe()
    val canShowFreeSlots = storeZoneLoaded &&
        data.workingHoursLoaded &&
        data.timeBlocksLoaded &&
        data.servicesLoaded &&
        data.professionalServicesLoaded
    val dayTimeline = remember(
        periodAppointments,
        viewMode,
        selectedDate,
        focusedProfessionalId,
        activeDurationsMs,
        nowEpochMs,
        zone,
        data.workingHours,
        data.timeBlocks,
        data.appointments,
        zoneAppointmentsLoaded,
        canShowFreeSlots,
        permitirEncaixe,
    ) {
        if (viewMode == AgendaViewMode.DAY && zoneAppointmentsLoaded) {
            buildDayTimeline(
                dayAppointments = periodAppointments,
                date = selectedDate,
                focusedProfessionalId = if (canShowFreeSlots) focusedProfessionalId else null,
                activeServiceDurationsMs = activeDurationsMs,
                nowEpochMs = nowEpochMs,
                zone = zone,
                workingHours = if (canShowFreeSlots) data.workingHours else emptyList(),
                blocks = if (canShowFreeSlots) data.timeBlocks else emptyList(),
                allAppointments = data.appointments,
                permitirEncaixe = permitirEncaixe,
            )
        } else {
            emptyList()
        }
    }

    val weekGroups = remember(periodAppointments, viewMode, zoneAppointmentsLoaded) {
        if (viewMode == AgendaViewMode.WEEK && zoneAppointmentsLoaded) {
            periodAppointments.groupBy { it.date }.entries.toList()
        } else {
            emptyList()
        }
    }

    val reservaDoPe = LocalFeedbackBottomReserve.current
    val densidade = LocalDensity.current
    var fabHeightPx by remember { mutableIntStateOf(0) }
    // Desconta o padding inferior de 16.dp do LabeledFab para o banner ficar 8.dp acima do topo visível.
    val reservaAgora = if (fabHeightPx > 0) {
        (with(densidade) { fabHeightPx.toDp() } - 16.dp).coerceAtLeast(0.dp) + 8.dp
    } else {
        0.dp
    }
    SideEffect { reservaDoPe?.value = reservaAgora }
    DisposableEffect(reservaDoPe) { onDispose { reservaDoPe?.value = 0.dp } }
    val listBottomPadding = if (densidade.fontScale >= 1.5f) 120.dp else 96.dp

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = listBottomPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header", contentType = "header") {
                TabHeader(
                    overline = if (storeZoneLoaded) agendaHeaderOverline(selectedDate) else "—",
                    title = "Agenda",
                    onOpenInstalacao = { if (!isBusyNow()) host.openInstalacao() },
                    instalacaoEnabled = !host.busy && currentExecutionState?.busy != true,
                )
            }

            item(key = "mode-selector", contentType = "mode-selector") {
                AgendaModeSelector(
                    selectedMode = viewMode,
                    onSelect = { viewModeName = it.name },
                )
            }

            item(key = "day-strip", contentType = "day-strip") {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    // Espaço útil por chip = largura real disponível (já sem insets nem padding lateral) menos botão (48dp) e gaps (6dp + 6*2dp).
                    val chipWidthDp = (maxWidth.value - 48f - 6f - 12f) / 7f
                    val scrollableStrip = LocalDensity.current.fontScale >= 1.3f ||
                        chipWidthDp < 48f
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalPager(
                            state = weekPagerState,
                            userScrollEnabled = storeZoneLoaded,
                            modifier = Modifier.weight(1f),
                        ) { page ->
                            val weekStart = weekMondayForPage(page)
                            val datesWithConfirmed = remember(
                                zoneAppointmentsLoaded,
                                weekStart,
                                data.appointments,
                                zone,
                                effectiveFilterId,
                            ) {
                                if (!zoneAppointmentsLoaded) {
                                    emptySet()
                                } else {
                                    confirmedDatesInWeek(
                                        weekStart = weekStart,
                                        appointments = data.appointments,
                                        zone = zone,
                                        professionalFilterId = effectiveFilterId,
                                    )
                                }
                            }
                            val weekChips = remember(
                                weekStart,
                                selectedDate,
                                today,
                                datesWithConfirmed,
                                storeZoneLoaded,
                            ) {
                                buildAgendaWeekStrip(
                                    weekStart = weekStart,
                                    selectedDate = selectedDate,
                                    today = today,
                                    datesWithConfirmed = datesWithConfirmed,
                                ).let { chips ->
                                    if (storeZoneLoaded) {
                                        chips
                                    } else {
                                        chips.map { it.copy(isSelected = false, isToday = false, isPast = false) }
                                    }
                                }
                            }
                            if (scrollableStrip) {
                                val dayScrollState = rememberScrollState()
                                val selectedChipIndex = weekChips.indexOfFirst { it.isSelected }
                                // Posição proporcional: o dia escolhido fica inteiro à vista e só a faixa se move, não a tela.
                                LaunchedEffect(selectedChipIndex, dayScrollState.maxValue) {
                                    if (selectedChipIndex >= 0 && dayScrollState.maxValue != Int.MAX_VALUE) {
                                        dayScrollState.scrollTo(dayScrollState.maxValue * selectedChipIndex / weekChips.lastIndex.coerceAtLeast(1))
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(dayScrollState),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    weekChips.forEach { chip ->
                                        AgendaDayChipCard(
                                            chip = chip,
                                            enabled = storeZoneLoaded,
                                            onClick = {
                                                if (storeZoneLoaded) {
                                                    userSelectedDate = chip.date != today
                                                    selectedDateText = chip.date.toString()
                                                }
                                            },
                                            modifier = Modifier.widthIn(min = 48.dp),
                                            horizontalPadding = 4.dp,
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    weekChips.forEach { chip ->
                                        AgendaDayChipCard(
                                            chip = chip,
                                            enabled = storeZoneLoaded,
                                            onClick = {
                                                if (storeZoneLoaded) {
                                                    userSelectedDate = chip.date != today
                                                    selectedDateText = chip.date.toString()
                                                }
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                        Surface(
                            onClick = { if (storeZoneLoaded) showDatePicker = true },
                            enabled = storeZoneLoaded,
                            modifier = Modifier
                                .width(48.dp)
                                .height(68.dp)
                                .semantics { role = Role.Button },
                            shape = MaterialTheme.shapes.small,
                            color = if (storeZoneLoaded) {
                                MaterialTheme.colorScheme.surface
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            border = BorderStroke(
                                1.dp,
                                if (storeZoneLoaded) {
                                    MaterialTheme.colorScheme.outline
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                            ),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.CalendarMonth,
                                    contentDescription = "Escolher outra data",
                                    tint = if (storeZoneLoaded) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (storeZoneLoaded && selectedDate != today) {
                item(key = "back-to-today", contentType = "back-to-today") {
                    AoLadoOuEmbaixo(
                        principal = {
                            Text(
                                text = if (viewMode == AgendaViewMode.DAY) {
                                    formatFriendlyDate(selectedDate, today)
                                } else {
                                    formatWeekRangeLabel(selectedDate)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(IntrinsicSize.Max),
                            )
                        },
                        lateral = {
                            TextButton(
                                onClick = {
                                    userSelectedDate = false
                                    selectedDateText = today.toString()
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = "Ir para hoje",
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        recuoEmbaixo = (-12).dp,
                    )
                }
            } else if (storeZoneLoaded && viewMode == AgendaViewMode.WEEK) {
                item(key = "week-range", contentType = "week-range") {
                    Text(
                        text = formatWeekRangeLabel(selectedDate),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (activeProfessionals.size >= 2) {
                item(key = "professional-filter", contentType = "professional-filter") {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item(key = "all-professionals") {
                            SelectableChip(
                                label = "Todos",
                                selected = effectiveFilterId == null,
                                showCheckWhenSelected = false,
                                onClick = { selectedProfessionalId = "" },
                            )
                        }
                        items(activeProfessionals, key = { it.id }) { professional ->
                            SelectableChip(
                                label = professional.name,
                                selected = effectiveFilterId == professional.id,
                                showCheckWhenSelected = false,
                                onClick = { selectedProfessionalId = professional.id },
                            )
                        }
                    }
                }
            }

            if (viewMode == AgendaViewMode.DAY) {
                if (!zoneAppointmentsLoaded || (dayTimeline.isEmpty() && !canShowFreeSlots)) {
                    item(key = "loading-day", contentType = "status-card") {
                        EmptyAgendaCard("Carregando…", liveRegion = LiveRegionMode.Polite)
                    }
                } else if (dayTimeline.isEmpty()) {
                    item(key = "empty-day", contentType = "status-card") {
                        EmptyAgendaCard("Nenhum agendamento neste dia.")
                    }
                } else {
                    items(
                        items = dayTimeline,
                        key = { row ->
                            when (row) {
                                is AgendaTimelineRow.Booked -> "booked-${row.item.id}"
                                is AgendaTimelineRow.FreeSlot -> "free-${row.date}-${row.time}-${row.sortEpochMs}-${row.professionalId}"
                            }
                        },
                        contentType = { row ->
                            if (row is AgendaTimelineRow.Booked) "booked" else "free-slot"
                        },
                    ) { row ->
                        when (row) {
                            is AgendaTimelineRow.Booked -> AppointmentCard(
                                item = row.item,
                                enabled = !host.busy && currentExecutionState?.busy != true,
                                onClick = { if (!isBusyNow()) host.onOpenAppointment(row.item.id) },
                            )
                            is AgendaTimelineRow.FreeSlot -> FreeSlotRow(
                                startTime = row.time,
                                endTime = row.endTime,
                                endsAtNextDayMidnight = row.endsAtNextDayMidnight,
                                onClick = {
                                    if (!isBusyNow()) {
                                        host.navigate(
                                            Destination.NovoAgendamento(
                                                date = row.date.toString(),
                                                time = row.bookingTime?.format(TIME_FORMATTER),
                                                professionalId = row.professionalId,
                                            ),
                                        )
                                    }
                                },
                                enabled = !host.busy && currentExecutionState?.busy != true,
                            )
                        }
                    }
                }
            } else {
                if (!zoneAppointmentsLoaded) {
                    item(key = "loading-week", contentType = "status-card") {
                        EmptyAgendaCard("Carregando…", liveRegion = LiveRegionMode.Polite)
                    }
                } else if (weekGroups.isEmpty()) {
                    item(key = "empty-week", contentType = "status-card") {
                        EmptyAgendaCard("Nenhum agendamento nesta semana.")
                    }
                } else {
                    weekGroups.forEach { (date, dayItems) ->
                        item(key = "week-day-$date", contentType = "week-day-header") {
                            AgendaSectionLabel(
                                text = formatFriendlyDate(date, today),
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        items(
                            items = dayItems,
                            key = { "week-booked-${it.id}" },
                            contentType = { "week-booked" },
                        ) { item ->
                            AppointmentCard(
                                item = item,
                                enabled = !host.busy && currentExecutionState?.busy != true,
                                onClick = { if (!isBusyNow()) host.onOpenAppointment(item.id) },
                            )
                        }
                    }
                }
            }
        }

        NovoAgendamentoFab(
            onClick = {
                if (!isBusyNow() && storeZoneLoaded) {
                    host.navigate(
                        Destination.NovoAgendamento(
                            date = maxOf(today, selectedDate).toString(),
                            professionalId = focusedProfessionalId,
                        ),
                    )
                }
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .onSizeChanged { fabHeightPx = it.height },
            enabled = !host.busy && currentExecutionState?.busy != true && storeZoneLoaded,
        )
    }

    if (showDatePicker && storeZoneLoaded) {
        AgendaDatePickerDialog(
            initialDate = selectedDate,
            today = today,
            onDismiss = { showDatePicker = false },
            onSelect = { picked ->
                if (!storeZoneLoaded) return@AgendaDatePickerDialog
                userSelectedDate = picked != today
                selectedDateText = picked.toString()
                showDatePicker = false
            },
        )
    }
}

@Composable
private fun AgendaModeSelector(
    selectedMode: AgendaViewMode,
    onSelect: (AgendaViewMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(AgendaViewMode.DAY to "Dia", AgendaViewMode.WEEK to "Semana")
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.labelLarge
        val tabTextMaxWidthPx = if (constraints.hasBoundedWidth) {
            with(density) { ((maxWidth - 8.dp) / options.size.toFloat() - 16.dp).coerceAtLeast(0.dp).roundToPx() }
        } else {
            Constraints.Infinity
        }
        val allLabels = remember(options) { options.joinToString(" ") { it.second } }
        val labelStyle = remember(allLabels, baseStyle, tabTextMaxWidthPx, density, textMeasurer) {
            estiloSemPartirPalavra(allLabels, baseStyle, tabTextMaxWidthPx, textMeasurer)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(28.dp))
                .background(AgendaSegmentedTrackColor)
                .selectableGroup()
                .padding(4.dp),
        ) {
            options.forEach { (mode, label) ->
                val isSelected = selectedMode == mode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent)
                        .clickable(role = Role.Tab) { onSelect(mode) }
                        .semantics { selected = isSelected }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = labelStyle,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AgendaDayChipCard(
    chip: AgendaDayChip,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 0.dp,
    enabled: Boolean = true,
) {
    val containerColor = when {
        chip.isSelected -> MaterialTheme.colorScheme.primary
        chip.isToday -> MaterialTheme.colorScheme.surface
        else -> Color.Transparent
    }
    val borderColor = if (!chip.isSelected && chip.isToday) {
        MaterialTheme.colorScheme.outline
    } else {
        null
    }
    val weekdayColor = when {
        chip.isSelected -> MaterialTheme.colorScheme.primaryContainer
        chip.isToday -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val numberColor = when {
        chip.isSelected -> MaterialTheme.colorScheme.onPrimary
        chip.isToday -> MaterialTheme.colorScheme.primary
        chip.isPast && !chip.hasAppointments -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val dotColor = when {
        !chip.hasAppointments -> Color.Transparent
        chip.isSelected -> MaterialTheme.colorScheme.onPrimary
        chip.isPast -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.primary
    }
    val shape = MaterialTheme.shapes.small
    val dayDescription = buildString {
        append("${chip.weekdayShort}, dia ${chip.dayOfMonth}")
        if (chip.isToday) append(", hoje")
        if (chip.hasAppointments) append(", com agendamentos")
    }

    Column(
        modifier = modifier
            .heightIn(min = 68.dp)
            .clip(shape)
            .background(containerColor)
            .then(
                if (borderColor != null) {
                    Modifier.border(1.dp, borderColor, shape)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, role = Role.Tab, onClick = onClick)
            .semantics {
                selected = chip.isSelected
                contentDescription = dayDescription
            }
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = chip.weekdayInitial,
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
            color = weekdayColor,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.clearAndSetSemantics {},
        )
        // O contêiner evita duplicar o número no TalkBack e mantém o Text acessível na árvore sem mesclar.
        Box(Modifier.clearAndSetSemantics {}) {
            Text(
                text = chip.dayOfMonth.toString(),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 17.sp,
                    fontWeight = if (chip.isSelected || chip.isToday) FontWeight.Bold else FontWeight.Medium,
                ),
                color = numberColor,
                maxLines = 1,
                softWrap = false,
            )
        }
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
    }
}

@Composable
private fun FreeSlotRow(
    startTime: LocalTime,
    endTime: LocalTime,
    endsAtNextDayMidnight: Boolean = endTime == LocalTime.MIDNIGHT,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val stackContent = fontScale >= 1.3f || LocalConfiguration.current.screenWidthDp < 360
    val startLabel = startTime.format(TIME_FORMATTER)
    val endLabel = formatEndTimeLabel(endTime, endsAtNextDayMidnight)
    val actionColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = startLabel,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .widthIn(min = 48.dp)
                .padding(top = 14.dp),
        )
        val shape = RoundedCornerShape(12.dp)
        val dashedBoxModifier = Modifier
            .weight(1f)
            .heightIn(min = 48.dp)
            .clip(shape)
            .drawBehind {
                val strokePx = 1.dp.toPx()
                val half = strokePx / 2f
                val dashPx = 6.dp.toPx()
                val gapPx = 4.dp.toPx()
                val radiusPx = 12.dp.toPx()
                drawRoundRect(
                    color = AgendaFreeSlotBorderColor,
                    topLeft = Offset(half, half),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(
                        width = strokePx,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, gapPx), 0f),
                    ),
                )
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() })
            .semantics {
                contentDescription = "$startLabel, livre até $endLabel, agendar"
            }
            .padding(horizontal = 16.dp, vertical = 12.dp)
        if (stackContent) {
            val textMeasurer = rememberTextMeasurer()
            val freeLabel = "Livre até $endLabel"
            val actionLabel = "+ Agendar"
            val freeStyleBase = MaterialTheme.typography.bodyMedium
            val actionStyleBase = MaterialTheme.typography.labelLarge
            BoxWithConstraints(modifier = dashedBoxModifier) {
                val maxWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
                val freeStyle = remember(freeLabel, freeStyleBase, maxWidthPx, density, textMeasurer) {
                    estiloSemPartirPalavra(freeLabel, freeStyleBase, maxWidthPx, textMeasurer)
                }
                val actionStyle = remember(actionLabel, actionStyleBase, maxWidthPx, density, textMeasurer) {
                    estiloSemPartirPalavra(actionLabel, actionStyleBase, maxWidthPx, textMeasurer)
                }
                Column(
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = freeLabel,
                        style = freeStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (fontScale > 1f) Int.MAX_VALUE else 2,
                        overflow = if (fontScale > 1f) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                    Text(
                        text = actionLabel,
                        style = actionStyle,
                        color = actionColor,
                    )
                }
            }
        } else {
            Row(
                modifier = dashedBoxModifier,
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {}) {
                    Text(
                        text = "Livre até $endLabel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(modifier = Modifier.clearAndSetSemantics {}) {
                    Text(
                        text = "+ Agendar",
                        style = MaterialTheme.typography.labelLarge,
                        color = actionColor,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyAgendaCard(
    message: String,
    modifier: Modifier = Modifier,
    liveRegion: LiveRegionMode? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(16.dp)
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

internal val PT_BR: Locale = AGENDA_LOCALE
