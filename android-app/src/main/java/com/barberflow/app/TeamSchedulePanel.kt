package com.barberflow.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.room.withTransaction
import com.barberflow.app.data.*
import com.barberflow.app.ui.FeedbackNotice
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

private val dayNames = listOf("Segunda-feira", "Terça-feira", "Quarta-feira", "Quinta-feira", "Sexta-feira", "Sábado", "Domingo")
private fun clockLabel(minute: Int) = String.format(Locale.forLanguageTag("pt-BR"), "%02d:%02d", minute / 60, minute % 60)
private val brazilDate = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.forLanguageTag("pt-BR"))

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeamSchedulePanel(db: AppDatabase, professionals: List<ProfessionalEntity>, zone: ZoneId, busy: Boolean, execute: (suspend () -> String) -> Unit, initialProfessionalId: String? = null) {
    val readRetryState = remember(db) { mutableIntStateOf(0) }
    var readFailedAttempt by remember(db) { mutableIntStateOf(-1) }
    val readRetry = readRetryState.intValue
    val readError = readFailedAttempt == readRetry
    val recordReadError: (Int) -> Unit = { attempt ->
        if (readRetryState.intValue == attempt) {
            readFailedAttempt = attempt
        }
    }
    val (hours, blocks) = key(db, readRetry) {
        val attempt = readRetry
        val onError = { recordReadError(attempt) }
        val hoursState by remember { safeDatabaseFlow({ db.dao().workingHours() }, onError) }.collectAsState(emptyList())
        val blocksState by remember { safeDatabaseFlow({ db.dao().timeBlocks() }, onError) }.collectAsState(emptyList())
        hoursState to blocksState
    }
    var selected by rememberSaveable(initialProfessionalId) { mutableStateOf(initialProfessionalId.orEmpty()) }
    var chooser by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var dayMask by rememberSaveable { mutableIntStateOf(0) }
    var start by rememberSaveable { mutableIntStateOf(540) }
    var end by rememberSaveable { mutableIntStateOf(1080) }
    var lunch by rememberSaveable { mutableStateOf(false) }
    var lunchStart by rememberSaveable { mutableIntStateOf(720) }
    var lunchEnd by rememberSaveable { mutableIntStateOf(780) }
    var workingExpanded by rememberSaveable { mutableStateOf(true) }
    var dateValue by rememberSaveable { mutableStateOf(scheduleToday(zone).toString()) }
    // Enquanto o barbeiro nao escolheu outra data, acompanha o "hoje" do fuso salvo: o fuso
    // real chega do banco depois da 1a composicao (antes vale o de Brasilia).
    var datePicked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(zone) { if (!datePicked) dateValue = scheduleToday(zone).toString() }
    var allDay by rememberSaveable { mutableStateOf(true) }
    var blockStart by rememberSaveable { mutableIntStateOf(540) }
    var blockEnd by rememberSaveable { mutableIntStateOf(1080) }
    var dateDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(professionals.map { it.id }, initialProfessionalId) {
        if (professionals.none { it.id == selected }) {
            selected = initialProfessionalId?.takeIf { id -> professionals.any { it.id == id } }
                ?: professionals.firstOrNull()?.id.orEmpty()
        }
    }
    Text("Horários de atendimento", style = MaterialTheme.typography.titleLarge)
    if (readError) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Não foi possível ler os horários agora. Nada foi apagado.")
                OutlinedButton(
                    enabled = !busy,
                    onClick = { readRetryState.intValue += 1 },
                ) { Text("Tentar novamente") }
            }
        }
    }
    // Dentro do detalhe de um profissional o painel fica preso a ele: um seletor ali deixaria
    // editar os horários de outra pessoa com o nome errado no topo da tela.
    if (initialProfessionalId == null) Text("Escolha o profissional para organizar a jornada e as folgas.")
    if (initialProfessionalId == null) Box {
        OutlinedButton(enabled = !busy && professionals.isNotEmpty(), onClick = { chooser = true }, modifier = Modifier.fillMaxWidth()) {
            Text(professionals.find { it.id == selected }?.name ?: "Cadastre um profissional acima")
        }
        DropdownMenu(expanded = chooser, onDismissRequest = { chooser = false }) {
            professionals.forEach { person -> DropdownMenuItem(text = { Text(person.name) }, onClick = {
                selected = person.id; editing = null; dayMask = 0; chooser = false
            }) }
        }
    }
    ScheduleSection("Jornada semanal", "Marque os dias e selecione os horários", workingExpanded, { workingExpanded = !workingExpanded }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dayNames.forEachIndexed { index, day ->
                FilterChip(selected = dayMask and (1 shl index) != 0, enabled = !busy, modifier = Modifier.semantics { contentDescription = day },
                    onClick = { dayMask = dayMask xor (1 shl index) }, label = { Text(day.substringBefore('-').take(3)) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Abertura", start, !busy, Modifier.weight(1f)) { start = it }
            ScheduleTime("Fechamento", end, !busy, Modifier.weight(1f), allowEndOfDay = true) { end = it }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = lunch,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { lunch = it },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = lunch, enabled = !busy, onCheckedChange = null)
            Text("Tem intervalo?")
        }
        if (lunch) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Início do intervalo", lunchStart, !busy, Modifier.weight(1f)) { lunchStart = it }
            ScheduleTime("Fim do intervalo", lunchEnd, !busy, Modifier.weight(1f)) { lunchEnd = it }
        }
        Button(enabled = !busy && selected.isNotEmpty() && dayMask != 0, onClick = {
            val person = selected
            val replace = editing
            val draft = ScheduleDraft((1..7).filter { dayMask and (1 shl (it-1)) != 0 }.toSet(),start,end,
                if (lunch) lunchStart else null, if (lunch) lunchEnd else null)
            execute {
                saveScheduleDraft(db,person,draft,replace)
                editing = null; dayMask = 0
                "Jornada salva. Agendamentos existentes foram preservados."
            }
        }) { Text(if (editing == null) "Salvar jornada" else "Salvar alteração") }
        if (editing != null) TextButton(enabled = !busy, onClick = { editing = null; dayMask = 0; lunch = false }) { Text("Cancelar edição") }
        val ownHours = hours.filter { it.professionalId == selected }
        if (!readError && ownHours.isEmpty()) Text("Nenhum expediente cadastrado para este profissional.")
        ownHours.groupBy { it.dayOfWeek }.forEach { (day, rows) ->
            key(day) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(dayNames[day-1], style = MaterialTheme.typography.titleSmall)
                        rows.forEach { row ->
                            key(row.id) {
                                Text("${clockLabel(row.startMinute)}–${clockLabel(row.endMinute)}")
                                Row {
                                    TextButton(enabled = !busy, onClick = {
                                        editing = row.id; dayMask = 1 shl (day-1); start = row.startMinute; end = row.endMinute; lunch = false; workingExpanded = true
                                    }) { Text("Editar horário") }
                                    ScheduleRemove("Remover", "Remover este horário? Os agendamentos existentes serão mantidos.", !busy) {
                                        execute { db.dao().deleteWorkingHours(row.id); if (editing == row.id) editing = null; "Horário removido." }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    var blocksExpanded by rememberSaveable { mutableStateOf(false) }
    ScheduleSection("Folgas e bloqueios", "Dia inteiro ou apenas um período", blocksExpanded, { blocksExpanded = !blocksExpanded }) {
        OutlinedButton(enabled = !busy, onClick = { dateDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Data: ${LocalDate.parse(dateValue).format(brazilDate)}") }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = allDay,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { allDay = it },
                ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = allDay, enabled = !busy, onCheckedChange = null)
            Text("Dia inteiro")
        }
        if (!allDay) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleTime("Início", blockStart, !busy, Modifier.weight(1f)) { blockStart = it }
            ScheduleTime("Fim", blockEnd, !busy, Modifier.weight(1f), allowEndOfDay = true) { blockEnd = it }
        }
        Text("Agendamentos já marcados não são cancelados. Confira a agenda ao criar uma folga.")
        Button(enabled = !busy && selected.isNotEmpty(), onClick = {
            val person = selected; val date = LocalDate.parse(dateValue); val full = allDay; val from = blockStart; val to = blockEnd
            execute {
                val range = scheduleBlockRange(date,zone,full,from,to)
                db.withTransaction {
                    val dao = db.dao()
                    requireSchedule(dao.professional(person) != null) { "Profissional não encontrado." }
                    requireSchedule(dao.blocked(person,range.first,range.second) == 0) { "Já existe um bloqueio nesse período." }
                    dao.saveTimeBlock(TimeBlockEntity(UUID.randomUUID().toString(),person,range.first,range.second,if(full) "Folga — dia inteiro" else "Bloqueio manual"))
                }
                throw FeedbackNotice("Bloqueio salvo. Confira os agendamentos já marcados.")
            }
        }) { Text("Salvar bloqueio") }
        val ownBlocks = blocks.filter { it.professionalId == selected }
        if (!readError && ownBlocks.isEmpty()) Text("Nenhuma folga ou bloqueio cadastrado.")
        ownBlocks.forEach { block ->
            key(block.id) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        val from = Instant.ofEpochMilli(block.startsAtEpochMs).atZone(zone)
                        val to = Instant.ofEpochMilli(block.endsAtEpochMs).atZone(zone)
                        Text(from.format(brazilDate), style = MaterialTheme.typography.titleSmall)
                        Text(if (from.toLocalTime() == LocalTime.MIDNIGHT && to.toLocalTime() == LocalTime.MIDNIGHT && to.toLocalDate() == from.toLocalDate().plusDays(1)) "Dia inteiro" else "${from.format(DateTimeFormatter.ofPattern("HH:mm"))} até ${to.format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))}")
                        ScheduleRemove("Remover bloqueio", "Este período ficará disponível conforme a jornada do profissional.", !busy) { execute { db.dao().deleteTimeBlock(block.id); "Bloqueio removido." } }
                    }
                }
            }
        }
    }
    if (dateDialog) ScheduleDate(LocalDate.parse(dateValue), { dateDialog = false }) { dateValue = it.toString(); datePicked = true; dateDialog = false }
}

@Composable private fun ScheduleSection(title: String, subtitle: String, expanded: Boolean, toggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(
                onClick = toggle,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = if (expanded) "Expandido" else "Recolhido" },
            ) {
                Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(subtitle, style = MaterialTheme.typography.bodySmall) }
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            }
            if (expanded) content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ScheduleTime(label: String, value: Int, enabled: Boolean, modifier: Modifier = Modifier, allowEndOfDay: Boolean = false, change: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(enabled = enabled, onClick = { open = true }, modifier = modifier) {
        Column { Text(label, style = MaterialTheme.typography.labelMedium); Text(clockLabel(value)) }
    }
    if (open) {
        val state = rememberTimePickerState(initialHour = (value / 60) % 24, initialMinute = value % 60, is24Hour = true)
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { TimePicker(state = state) } },
            confirmButton = { TextButton(onClick = { val minutes = state.hour*60+state.minute; change(if (allowEndOfDay && minutes == 0) 1440 else minutes); open = false }) { Text("Selecionar") } },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancelar") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ScheduleDate(value: LocalDate, dismiss: () -> Unit, select: (LocalDate) -> Unit) {
    val configuration = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag("pt-BR")) }
    CompositionLocalProvider(LocalConfiguration provides configuration) {
    val state = rememberDatePickerState(initialSelectedDateMillis = value.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(onDismissRequest = dismiss,
        confirmButton = { TextButton(enabled = state.selectedDateMillis != null, onClick = { state.selectedDateMillis?.let { select(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } }) { Text("Selecionar") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancelar") } }) {
        DatePicker(state = state, title = { Text("Selecione a data", Modifier.padding(16.dp)) },
            headline = { Text(state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().format(brazilDate) } ?: "Escolha uma data", Modifier.padding(16.dp)) }, showModeToggle = false)
    }
    }
}

@Composable private fun ScheduleRemove(label: String, detail: String, enabled: Boolean, remove: () -> Unit) {
    var ask by rememberSaveable { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { ask = true }) { Text(label) }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("Confirmar remoção") }, text = { Text(detail) },
        confirmButton = { TextButton(enabled = enabled, onClick = { ask = false; remove() }) { Text("Remover") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancelar") } })
}

/** "Hoje" no fuso da barbearia, pelo mesmo relogio injetavel da Agenda (testes fixam a hora). */
private fun scheduleToday(zone: java.time.ZoneId): LocalDate =
    Instant.ofEpochMilli(com.barberflow.app.agenda.agendaNowEpochMs()).atZone(zone).toLocalDate()
