package com.barberflow.app.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.rememberPermitirEncaixeControl
import com.barberflow.app.barbearia.formatDuration
import com.barberflow.app.barbearia.formatPriceInput
import com.barberflow.app.barbearia.formatPriceReais
import com.barberflow.app.barbearia.formatWorkingHoursSummary
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.parseDurationMinutes
import com.barberflow.app.barbearia.parsePriceCents
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.shell.SubHeader
import com.barberflow.app.ui.shell.TabHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Salão (tela 06): serviços e equipe, com edição em folha e detalhe do profissional abrindo o
 * [TeamSchedulePanel] já selecionado nele. Assinatura congelada; [section] escolhe onde rolar ao abrir.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BarbeariaScreen(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    section: BarbeariaSection = BarbeariaSection.SERVICOS,
) {
    val dao = db.dao()
    val services = data.services
    val professionals = data.professionals
    val (permitirEncaixe, setPermitirEncaixe) = rememberPermitirEncaixeControl()

    var serviceSheetOpen by rememberSaveable { mutableStateOf(false) }
    var editingServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var serviceName by rememberSaveable { mutableStateOf("") }
    var serviceDuration by rememberSaveable { mutableStateOf("30") }
    var servicePrice by rememberSaveable { mutableStateOf("30,00") }
    var serviceNameError by rememberSaveable { mutableStateOf(false) }
    var serviceDurationError by rememberSaveable { mutableStateOf(false) }
    var servicePriceError by rememberSaveable { mutableStateOf(false) }

    var newProSheetOpen by rememberSaveable { mutableStateOf(false) }
    var newProName by rememberSaveable { mutableStateOf("") }
    var newProNameError by rememberSaveable { mutableStateOf(false) }

    var selectedProfessionalId by rememberSaveable { mutableStateOf<String?>(null) }
    var editProName by rememberSaveable { mutableStateOf("") }
    var editProNameError by rememberSaveable { mutableStateOf(false) }

    val selectedProfessional = selectedProfessionalId?.let { id -> professionals.find { it.id == id } }
    LaunchedEffect(data.professionalsLoaded, selectedProfessionalId, selectedProfessional) {
        if (data.professionalsLoaded && selectedProfessionalId != null && selectedProfessional == null) {
            selectedProfessionalId = null
        }
    }

    val editingService = editingServiceId?.let { id -> services.find { it.id == id } }
    LaunchedEffect(data.servicesLoaded, serviceSheetOpen, editingServiceId, editingService) {
        if (data.servicesLoaded && serviceSheetOpen && editingServiceId != null && editingService == null) {
            serviceSheetOpen = false
            editingServiceId = null
        }
    }

    BackHandler(enabled = selectedProfessional != null) {
        selectedProfessionalId = null
    }

    val scroll = rememberScrollState()
    var equipeTop by remember { mutableIntStateOf(-1) }
    var scrolledToInitialSection by rememberSaveable(section.name) { mutableStateOf(false) }
    LaunchedEffect(section, equipeTop, scrolledToInitialSection, selectedProfessional) {
        if (selectedProfessional == null && section == BarbeariaSection.EQUIPE && !scrolledToInitialSection && equipeTop >= 0) {
            scroll.scrollTo(equipeTop)
            scrolledToInitialSection = true
        }
    }

    if (selectedProfessional != null) {
        ProfessionalDetailView(
            db = db,
            data = data,
            host = host,
            professional = selectedProfessional,
            editName = editProName,
            nameError = editProNameError,
            onNameChange = {
                editProName = it
                if (editProNameError && it.isNotBlank()) editProNameError = false
            },
            onSaveName = {
                val trimmed = editProName.trim()
                if (trimmed.isEmpty()) {
                    editProNameError = true
                } else {
                    val targetId = selectedProfessional.id
                    host.execute {
                        val latest = dao.professional(targetId) ?: selectedProfessional
                        dao.saveProfessional(latest.copy(name = trimmed))
                        "Profissional salvo."
                    }
                }
            },
            onToggleActive = { active ->
                val targetId = selectedProfessional.id
                host.execute {
                    val latest = dao.professional(targetId) ?: selectedProfessional
                    dao.saveProfessional(latest.copy(active = active))
                    "Profissional atualizado. Agendamentos existentes foram preservados."
                }
            },
            onBack = { selectedProfessionalId = null },
        )
    } else if (selectedProfessionalId != null && !data.professionalsLoaded) {
        Box(Modifier.fillMaxSize())
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(scroll)
                .padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            TabHeader(
                overline = "Serviços e equipe",
                title = "Salão",
                onOpenInstalacao = host::openInstalacao,
            )

            // TabHeader tem bottom = 8.dp e SectionHeader tem top = 16.dp (total 24.dp) e bottom = 8.dp até o cartão.
            SectionHeader(
                title = "Serviços",
                actionLabel = "+ Adicionar",
                onAction = {
                    editingServiceId = null
                    serviceName = ""
                    serviceDuration = "30"
                    servicePrice = "30,00"
                    serviceNameError = false
                    serviceDurationError = false
                    servicePriceError = false
                    serviceSheetOpen = true
                },
            )

            if (services.isEmpty()) {
                EmptySectionCard(
                    message = "Nenhum serviço cadastrado ainda. Toque em + Adicionar para começar.",
                )
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        services.forEachIndexed { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            ServiceRow(
                                service = item,
                                onClick = {
                                    editingServiceId = item.id
                                    serviceName = item.name
                                    serviceDuration = item.durationMinutes.toString()
                                    servicePrice = formatPriceInput(item.priceCents)
                                    serviceNameError = false
                                    serviceDurationError = false
                                    servicePriceError = false
                                    serviceSheetOpen = true
                                },
                            )
                        }
                    }
                }
            }

            // 8.dp + 16.dp de top interno do SectionHeader = 24.dp entre seções.
            Spacer(Modifier.height(8.dp))

            SectionHeader(
                title = "Equipe",
                actionLabel = "+ Adicionar",
                onAction = {
                    newProName = ""
                    newProNameError = false
                    newProSheetOpen = true
                },
                modifier = Modifier.onGloballyPositioned { equipeTop = it.positionInParent().y.toInt() },
            )

            if (professionals.isEmpty()) {
                EmptySectionCard(
                    message = "Nenhum profissional cadastrado ainda. Toque em + Adicionar para começar.",
                )
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        professionals.forEachIndexed { index, person ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                )
                            }
                            val scheduleSummary = remember(person.id, data.workingHours) {
                                formatWorkingHoursSummary(person.id, data.workingHours)
                            }
                            ProfessionalRow(
                                professional = person,
                                scheduleSummary = scheduleSummary,
                                onClick = {
                                    selectedProfessionalId = person.id
                                    editProName = person.name
                                    editProNameError = false
                                },
                            )
                        }
                    }
                }
            }

            // 24.dp entre o cartão Equipe e a caixa de dica (telas-medidas.md: 584 - 560).
            Spacer(Modifier.height(24.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = "Toque em um profissional para mudar os dias, os horários e as folgas dele.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }

            Spacer(Modifier.height(24.dp))

            Text(
                text = "Agenda",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() },
            )

            Spacer(Modifier.height(8.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .toggleable(
                            value = permitirEncaixe,
                            role = Role.Switch,
                            onValueChange = setPermitirEncaixe,
                        )
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Permitir encaixe",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Deixa marcar em qualquer horário livre, fora da grade do robô.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = permitirEncaixe,
                        onCheckedChange = null,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    if (serviceSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { if (!host.busy) serviceSheetOpen = false },
            sheetState = sheetState,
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
                Text(
                    text = if (editingServiceId == null) "Novo serviço" else "Editar serviço",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                OutlinedTextField(
                    value = serviceName,
                    onValueChange = {
                        serviceName = it
                        if (serviceNameError && it.isNotBlank()) serviceNameError = false
                    },
                    label = { Text("Nome do serviço") },
                    singleLine = true,
                    isError = serviceNameError,
                    supportingText = if (serviceNameError) {
                        { Text("Informe o nome do serviço.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = serviceDuration,
                    onValueChange = {
                        serviceDuration = it
                        if (serviceDurationError && parseDurationMinutes(it) != null) serviceDurationError = false
                    },
                    label = { Text("Duração em minutos") },
                    singleLine = true,
                    isError = serviceDurationError,
                    supportingText = if (serviceDurationError) {
                        { Text("Informe um valor entre 1 e 1440 minutos.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = servicePrice,
                    onValueChange = {
                        servicePrice = it
                        if (servicePriceError && parsePriceCents(it) != null) servicePriceError = false
                    },
                    label = { Text("Preço em reais") },
                    prefix = { Text("R$ ") },
                    singleLine = true,
                    isError = servicePriceError,
                    supportingText = if (servicePriceError) {
                        { Text("Informe um preço válido (ex.: 35,00).") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (editingService != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .toggleable(
                                value = editingService.active,
                                enabled = !host.busy,
                                role = Role.Switch,
                                onValueChange = { active ->
                                    val targetId = editingService.id
                                    host.execute {
                                        val latest = dao.service(targetId) ?: editingService
                                        dao.saveService(latest.copy(active = active))
                                        "Serviço atualizado. Agendamentos existentes foram preservados."
                                    }
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Serviço ativo",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (editingService.active) {
                                    "Aparece para novos agendamentos."
                                } else {
                                    "Desativado para novos agendamentos. Os já marcados continuam valendo."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = editingService.active,
                            enabled = !host.busy,
                            onCheckedChange = null,
                        )
                    }
                }

                Button(
                    enabled = !host.busy,
                    onClick = {
                        val trimmedName = serviceName.trim()
                        val parsedDuration = parseDurationMinutes(serviceDuration)
                        val parsedCents = parsePriceCents(servicePrice)
                        serviceNameError = trimmedName.isEmpty()
                        serviceDurationError = parsedDuration == null
                        servicePriceError = parsedCents == null
                        if (trimmedName.isNotEmpty() && parsedDuration != null && parsedCents != null) {
                            val existingId = editingServiceId
                            val targetId = existingId ?: UUID.randomUUID().toString()
                            host.execute {
                                // Editar não pode reativar um serviço que o dono desativou: preserva o `active` do banco.
                                val active = existingId?.let { dao.service(it)?.active } ?: true
                                dao.saveService(ServiceEntity(targetId, trimmedName, parsedDuration, parsedCents, active))
                                withContext(Dispatchers.Main) {
                                    serviceSheetOpen = false
                                    editingServiceId = null
                                    serviceName = ""
                                    serviceDuration = "30"
                                    servicePrice = "30,00"
                                    serviceNameError = false
                                    serviceDurationError = false
                                    servicePriceError = false
                                }
                                "Serviço salvo."
                            }
                        }
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(
                        text = if (editingServiceId == null) "Adicionar serviço" else "Salvar serviço",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                TextButton(
                    enabled = !host.busy,
                    onClick = { serviceSheetOpen = false },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (newProSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { if (!host.busy) newProSheetOpen = false },
            sheetState = sheetState,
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
                Text(
                    text = "Novo profissional",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                OutlinedTextField(
                    value = newProName,
                    onValueChange = {
                        newProName = it
                        if (newProNameError && it.isNotBlank()) newProNameError = false
                    },
                    label = { Text("Nome do profissional") },
                    singleLine = true,
                    isError = newProNameError,
                    supportingText = if (newProNameError) {
                        { Text("Informe o nome do profissional.") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    enabled = !host.busy,
                    onClick = {
                        val trimmed = newProName.trim()
                        if (trimmed.isEmpty()) {
                            newProNameError = true
                        } else {
                            host.execute {
                                dao.saveProfessional(ProfessionalEntity(UUID.randomUUID().toString(), trimmed, active = true))
                                withContext(Dispatchers.Main) {
                                    newProSheetOpen = false
                                    newProName = ""
                                    newProNameError = false
                                }
                                "Profissional salvo. Toque nele para configurar o expediente."
                            }
                        }
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text("Adicionar profissional", style = MaterialTheme.typography.titleMedium)
                }

                TextButton(
                    enabled = !host.busy,
                    onClick = { newProSheetOpen = false },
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
private fun ProfessionalDetailView(
    db: AppDatabase,
    data: AppData,
    host: ScreenHost,
    professional: ProfessionalEntity,
    editName: String,
    nameError: Boolean,
    onNameChange: (String) -> Unit,
    onSaveName: () -> Unit,
    onToggleActive: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SubHeader(title = professional.name, onBack = onBack)
        ScreenColumn {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = onNameChange,
                        label = { Text("Nome do profissional") },
                        singleLine = true,
                        isError = nameError,
                        supportingText = if (nameError) {
                            { Text("Informe o nome do profissional.") }
                        } else null,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Button(
                        enabled = !host.busy,
                        onClick = onSaveName,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("Salvar nome", style = MaterialTheme.typography.labelLarge)
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .toggleable(
                                value = professional.active,
                                enabled = !host.busy,
                                role = Role.Switch,
                                onValueChange = onToggleActive,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Aceita novas reservas",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (professional.active) {
                                    "Disponível para novos agendamentos."
                                } else {
                                    "Pausado para novos agendamentos. Os já marcados continuam valendo."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = professional.active,
                            enabled = !host.busy,
                            onCheckedChange = null,
                        )
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            key(professional.id) {
                TeamSchedulePanel(
                    db = db,
                    professionals = data.professionals,
                    zone = data.zone,
                    busy = host.busy,
                    execute = host.execute,
                    initialProfessionalId = professional.id,
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 16.dp acima + 24.dp do texto + 8.dp abaixo = 48.dp de alvo de toque, deixando exatamente 8.dp até o cartão.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .padding(top = 16.dp, bottom = 8.dp)
                .semantics { heading() },
        )
        TextButton(
            onClick = onAction,
            modifier = Modifier.heightIn(min = 48.dp),
            contentPadding = PaddingValues(start = 12.dp, top = 16.dp, end = 0.dp, bottom = 8.dp),
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ServiceRow(
    service: ServiceEntity,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = service.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (service.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!service.active) {
                    StatusBadge("Inativo")
                }
            }
            Text(
                text = formatDuration(service.durationMinutes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text(
            text = formatPriceReais(service.priceCents),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = if (service.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ProfessionalRow(
    professional: ProfessionalEntity,
    scheduleSummary: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = if (professional.active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = nameInitials(professional.name, maxChars = 1),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = if (professional.active) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = professional.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (professional.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!professional.active) {
                    StatusBadge("Pausado")
                }
            }
            Text(
                text = scheduleSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusBadge(label: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun EmptySectionCard(message: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(20.dp),
        )
    }
}
