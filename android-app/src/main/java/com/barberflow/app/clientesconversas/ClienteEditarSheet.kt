package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.room.withTransaction
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalPendingNotificationNavigation
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatDuplicatePhoneWarning
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.stripInvisibleFormatMarks
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.screens.CLIENT_DELETED_ERROR_MESSAGE
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.canDismissClientesSheet
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.screens.limitCatalogName
import com.barberflow.app.screens.mergeEditedClient
import com.barberflow.app.ui.FeedbackNotice
import com.barberflow.app.ui.FolhaSemVoltarProprio
import com.barberflow.app.ui.VoltarDaFolha
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberFechamentoDaFolha
import com.barberflow.app.ui.runInsideOverlay
import com.barberflow.app.ui.topoLivreDaFolha
import com.barberflow.app.ui.updateScreenAfterSave
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private val RECUSA_DIA_MES: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM")
private val RECUSA_DIA_MES_ANO: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
internal const val REMOVER_RECUSADO_FUTURO_SEM_DATA = "Tem horário marcado. Não dá para remover."

/** O que a folha de editar diz no lugar do link "Remover cliente" quando não dá para remover. Nulo: pode remover. */
internal fun textoRemocaoRecusada(
    motivo: PodeRemover,
    zone: ZoneId,
    nowEpochMs: Long,
    storeZoneLoaded: Boolean = true,
): String? = when (motivo) {
    PodeRemover.Pode -> null
    PodeRemover.TemHistorico -> ClientesTextos.REMOVER_RECUSADO_HISTORICO
    is PodeRemover.TemFuturo -> {
        if (!storeZoneLoaded) {
            REMOVER_RECUSADO_FUTURO_SEM_DATA
        } else {
            val dia = Instant.ofEpochMilli(motivo.startsAtEpochMs).atZone(zone).toLocalDate()
            val hoje = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
            val data = dia.format(if (dia.year == hoje.year) RECUSA_DIA_MES else RECUSA_DIA_MES_ANO)
            ClientesTextos.removerRecusadoFuturo(data)
        }
    }
    PodeRemover.NaoExiste -> CLIENT_DELETED_ERROR_MESSAGE
}

/**
 * Cadastrar ([cliente] nulo) ou editar um cliente (04g a 04i). É o formulário que morava na tela Clientes, agora numa folha
 * própria, com o "Remover cliente" no pé.
 *
 * [remocao] é a regra de remover lida dos horários que a tela já carregou ([podeRemoverDe]): serve só para mostrar o link
 * ou a recusa. Quem decide mesmo é o [acoes] dentro de uma transação, e a recusa de lá também chega aqui (um horário que
 * entrou depois de a folha abrir não deixa remover).
 * [nomeNoWhatsApp]: o nome que o WhatsApp mostra, para o aviso "No WhatsApp aparece como…"; nulo: sem aviso.
 * [onUsarCliente]: o dono viu que o telefone já era de outro cliente e quer ir para ele (a tela filtra a lista por esse nome).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClienteEditarSheet(
    cliente: ClientEntity?,
    clientes: List<ClientEntity>,
    nomeNoWhatsApp: String?,
    conversasDoCliente: List<MessagingBindingEntity>,
    remocao: PodeRemover,
    zone: ZoneId,
    db: AppDatabase,
    acoes: ClientesAcoes,
    host: ScreenHost,
    onFechar: () -> Unit,
    onUsarCliente: (String) -> Unit,
    nowEpochMs: Long = clientesNowEpochMs(),
    onErroMudou: (String?) -> Unit = {},
    clientsLoaded: Boolean = true,
    remocaoCarregada: Boolean = true,
) {
    val ocupadoAgora by rememberUpdatedState(host.busy)
    val clientsLoadedAgora by rememberUpdatedState(clientsLoaded)
    val remocaoCarregadaAgora by rememberUpdatedState(remocaoCarregada)
    val onErroMudouAgora by rememberUpdatedState(onErroMudou)
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val storeZoneLoadedAgora by rememberUpdatedState(storeZoneLoaded)
    val sheetMounted = remember { AtomicBoolean(true) }
    DisposableEffect(sheetMounted) {
        sheetMounted.set(true)
        onDispose { sheetMounted.set(false) }
    }
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val hostOrExecBusy = host.busy || executionState?.busy == true
    fun isBusyNow(): Boolean = ocupadoAgora || currentExecutionState?.busy == true || currentExecutionState?.inFlight?.get() == true
    val pendingNotificationNavigationNow by rememberUpdatedState(LocalPendingNotificationNavigation.current)
    val executionFailureSeq = executionState?.failureSeq ?: 0
    // O nome de quando a folha abriu: se o robô renomear o cliente enquanto a folha está aberta, salvar só o telefone não pode
    // desfazer o nome novo (mergeEditedClient compara o nome enviado com ESTE, não com o que o banco tem agora).
    val nomeInicial = rememberSaveable(cliente?.id) { cliente?.name.orEmpty() }
    var nome by rememberSaveable { mutableStateOf(nomeInicial) }
    val telefoneInicial = rememberSaveable(cliente?.id) { cliente?.phone.orEmpty() }
    var telefone by rememberSaveable { mutableStateOf(telefoneInicial) }
    var erroNome by rememberSaveable { mutableStateOf(false) }
    var erroTelefone by rememberSaveable { mutableStateOf(false) }
    var erro by rememberSaveable { mutableStateOf<String?>(null) }
    var duplicadoId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmandoRemocao by rememberSaveable { mutableStateOf(false) }
    // O id do cliente novo nasce junto com a folha: tocar duas vezes em Adicionar grava o MESMO cliente, não dois.
    val idNovo = rememberSaveable { UUID.randomUUID().toString() }
    val editando = cliente != null
    val duplicado = duplicadoId?.let { id -> clientes.firstOrNull { it.id == id } }
    val duplicadoAguardandoCarga = duplicadoId != null && !clientsLoaded
    // A recusa de agora (dentro da transação) vale mais que a que a folha calculou ao abrir.
    var recusaAgora by rememberSaveable { mutableStateOf<String?>(null) }
    val recusa = recusaAgora ?: textoRemocaoRecusada(remocao, zone, nowEpochMs, storeZoneLoaded = storeZoneLoaded)
    LaunchedEffect(cliente?.id, recusa) {
        if (confirmandoRemocao && (cliente == null || recusa != null)) {
            confirmandoRemocao = false
        }
    }
    // Ação iniciada por esta folha: após giro, fecha quando o banco refletir a gravação ou traz a falha/recusa para dentro dela.
    var salvandoAcao by rememberSaveable { mutableStateOf<String?>(null) }
    var salvandoAlvoId by rememberSaveable { mutableStateOf<String?>(null) }
    var salvandoNome by rememberSaveable { mutableStateOf("") }
    var salvandoTelefone by rememberSaveable { mutableStateOf("") }
    var salvandoSemMudanca by rememberSaveable { mutableStateOf(false) }
    var falhaSeqAoIniciar by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(
        host.busy,
        executionState?.busy,
        salvandoAcao,
        falhaSeqAoIniciar,
        executionFailureSeq,
    ) {
        val acao = salvandoAcao ?: return@LaunchedEffect
        val emExecucao = host.busy ||
            executionState?.busy == true ||
            executionState?.inFlight?.get() == true
        if (emExecucao) return@LaunchedEffect
        if (executionFailureSeq < falhaSeqAoIniciar) {
            // O Android matou o app e o contador recomeçou: ainda não se sabe se gravou, quem responde é o banco.
            falhaSeqAoIniciar = executionFailureSeq
        } else if (executionFailureSeq != falhaSeqAoIniciar) {
            salvandoAcao = null
            salvandoAlvoId = null
            if (!pendingNotificationNavigationNow) {
                executionState?.claimFailure()?.let { mensagem ->
                    // Recusa de remoção volta para a faixa própria na folha (não duplica em ErroDaFolha).
                    if (acao == "remover" &&
                        (mensagem == ClientesTextos.REMOVER_RECUSADO_HISTORICO ||
                            mensagem.startsWith("Tem horário em ") ||
                            mensagem == REMOVER_RECUSADO_FUTURO_SEM_DATA)
                    ) {
                        recusaAgora = mensagem
                        onErroMudouAgora(mensagem.takeIf { it == CLIENT_DELETED_ERROR_MESSAGE })
                    } else {
                        erro = mensagem
                        onErroMudouAgora(mensagem)
                    }
                }
            }
        }
    }
    LaunchedEffect(
        host.busy,
        executionState?.busy,
        clientsLoaded,
        salvandoAcao,
        salvandoAlvoId,
        clientes,
        cliente,
        falhaSeqAoIniciar,
        executionFailureSeq,
    ) {
        val acao = salvandoAcao ?: return@LaunchedEffect
        val alvoId = salvandoAlvoId ?: return@LaunchedEffect
        val emExecucao = host.busy ||
            executionState?.busy == true ||
            executionState?.inFlight?.get() == true
        if (emExecucao || !clientsLoaded || executionFailureSeq != falhaSeqAoIniciar) {
            return@LaunchedEffect
        }
        val concluida = when (acao) {
            "novo" -> clientes.any { it.id == alvoId }
            "editar" -> {
                val atual = cliente?.takeIf { it.id == alvoId } ?: clientes.firstOrNull { it.id == alvoId }
                atual != null && (
                    salvandoSemMudanca || (
                        (salvandoTelefone == telefoneInicial.trimUnicodeSpaces() || atual.phone == salvandoTelefone) &&
                            (salvandoNome == nomeInicial.trimUnicodeSpaces() || atual.name == salvandoNome)
                        )
                    )
            }
            "remover" -> clientes.none { it.id == alvoId }
            else -> false
        }
        if (concluida) {
            salvandoAcao = null
            salvandoAlvoId = null
            onFechar()
        }
    }

    fun validarEPrepararCampos(): Pair<String, String>? {
        val nomeInalterado = cliente != null && nome.trimUnicodeSpaces() == nomeInicial.trimUnicodeSpaces()
        val nomeLimpo = if (nomeInalterado) {
            nome.trimUnicodeSpaces()
        } else {
            limitCatalogName(stripInvisibleFormatMarks(nome, preserveZwj = true)).trimUnicodeSpaces()
        }
        val telefoneInalterado = cliente != null && telefone.trimUnicodeSpaces() == telefoneInicial.trimUnicodeSpaces()
        val telefoneLimpo = if (telefoneInalterado) telefone.trimUnicodeSpaces() else limitClientPhone(telefone).trimUnicodeSpaces()
        val nomeOk = hasCatalogNameText(nomeLimpo) ||
            (nomeInalterado && nomeLimpo.isNotEmpty())
        val telefoneOk = telefoneInalterado || isValidClientPhone(telefoneLimpo)
        erroNome = !nomeOk
        erroTelefone = !telefoneOk
        erro = null
        onErroMudouAgora(null)
        if (!nomeOk || !telefoneOk) return null
        return nomeLimpo to telefoneLimpo
    }

    fun salvar() {
        if (isBusyNow() || !clientsLoadedAgora) return
        val (nomeLimpo, telefoneLimpo) = validarEPrepararCampos() ?: return
        val existenteId = cliente?.id
        val alvoId = existenteId ?: idNovo
        falhaSeqAoIniciar = executionState?.failureSeq ?: 0
        salvandoAcao = if (existenteId == null) "novo" else "editar"
        salvandoAlvoId = alvoId
        salvandoNome = nomeLimpo
        salvandoTelefone = telefoneLimpo
        salvandoSemMudanca = cliente != null && cliente.name == nomeLimpo && cliente.phone == telefoneLimpo
        host.execute {
            runInsideOverlay(
                onError = {
                    salvandoAcao = null
                    salvandoAlvoId = null
                    erro = it
                    onErroMudouAgora(it)
                },
                isActive = sheetMounted::get,
            ) {
                finishDespiteRotation {
                    db.withTransaction {
                        val existente = existenteId?.let { db.dao().client(it) }
                        if (existenteId != null && existente == null) throw FeedbackNotice(CLIENT_DELETED_ERROR_MESSAGE)
                        db.dao().saveClient(
                            mergeEditedClient(
                                existing = existente,
                                initialName = nomeInicial,
                                submittedName = nomeLimpo,
                                submittedPhone = telefoneLimpo,
                                targetId = alvoId,
                                initialPhone = telefoneInicial,
                            ),
                        )
                    }
                }
                updateScreenAfterSave(isActive = sheetMounted::get) {
                    salvandoAcao = null
                    salvandoAlvoId = null
                    onErroMudouAgora(null)
                    onFechar()
                }
                ClientesTextos.CLIENTE_SALVO
            }
        }
    }

    fun salvarConferindoTelefone() {
        if (isBusyNow() || !clientsLoadedAgora) return
        val (_, telefoneLimpo) = validarEPrepararCampos() ?: return
        val outro = findDuplicateClientByPhone(
            phone = telefoneLimpo,
            clients = clientes,
            excludeClientId = cliente?.id,
            originalPhone = cliente?.phone,
        )
        if (outro != null) duplicadoId = outro.id else salvar()
    }

    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { alvo ->
            alvo != SheetValue.Hidden || canDismissClientesSheet(isBusyNow())
        },
    )
    val fechamento = rememberFechamentoDaFolha(
        sheetState = sheetState,
        podeFechar = canDismissClientesSheet(host.busy || currentExecutionState?.busy == true),
        onFechar = {
            if (canDismissClientesSheet(isBusyNow())) onFechar()
        },
        podeFecharAoVivo = {
            canDismissClientesSheet(isBusyNow())
        },
    )
    ModalBottomSheet(
        onDismissRequest = fechamento.aoDispensar,
        modifier = Modifier.topoLivreDaFolha(),
        sheetState = sheetState,
        properties = FolhaSemVoltarProprio,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        VoltarDaFolha(fechamento)
        val cores = MaterialTheme.colorScheme
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .ladosLivres()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = if (editando) ClientesTextos.EDITAR_TITULO else ClientesTextos.BOTAO_NOVO_CLIENTE,
                style = MaterialTheme.typography.headlineSmall,
                color = cores.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            // readOnly (e não enabled = false) trava edição durante a gravação sem tirar o foco nem piscar cor.
            OutlinedTextField(
                value = nome,
                onValueChange = {
                    if (isBusyNow()) return@OutlinedTextField
                    salvandoAcao = null
                    salvandoAlvoId = null
                    val sanitized = limitCatalogName(stripInvisibleFormatMarks(it, preserveZwj = true))
                    nome = sanitized
                    if (erroNome && hasCatalogNameText(sanitized)) erroNome = false
                    erro = null
                    onErroMudouAgora(null)
                },
                readOnly = hostOrExecBusy,
                label = { Text(ClientesTextos.CAMPO_NOME) },
                singleLine = true,
                isError = erroNome,
                supportingText = if (erroNome) {
                    { Text(ClientesTextos.INFORME_NOME, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = telefone,
                onValueChange = {
                    if (isBusyNow()) return@OutlinedTextField
                    salvandoAcao = null
                    salvandoAlvoId = null
                    val limitado = limitClientPhone(it)
                    telefone = limitado
                    duplicadoId = null
                    if (erroTelefone && isValidClientPhone(limitado)) erroTelefone = false
                    erro = null
                    onErroMudouAgora(null)
                },
                readOnly = hostOrExecBusy,
                label = { Text(ClientesTextos.CAMPO_TELEFONE) },
                // Na edição, telefone vazio mostra "Sem telefone" já no campo (04g). O texto vem de uma transformação visual, e
                // não de um placeholder, porque o placeholder só aparece com o campo em foco e com a etiqueta levantada.
                placeholder = if (editando) null else ({ Text(ClientesTextos.TELEFONE_EXEMPLO) }),
                visualTransformation = if (editando) SemTelefone(cores.onSurfaceVariant) else VisualTransformation.None,
                singleLine = true,
                isError = erroTelefone,
                supportingText = if (erroTelefone) {
                    { Text(clientPhoneErrorText(telefone), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
            if (editando && nomeNoWhatsApp != null) {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Outlined.Info, contentDescription = null, tint = cores.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = ClientesTextos.noWhatsAppApareceComo(nomeNoWhatsApp),
                        style = MaterialTheme.typography.bodySmall,
                        color = cores.onSurfaceVariant,
                    )
                }
            }
            ErroDaFolha(erro)

            if (duplicado != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    shape = MaterialTheme.shapes.medium,
                    color = cores.primaryContainer,
                    border = BorderStroke(1.dp, cores.primary),
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = formatDuplicatePhoneWarning(duplicado.name),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cores.onPrimaryContainer,
                        )
                        Button(
                            enabled = !hostOrExecBusy && clientsLoaded,
                            onClick = { if (!isBusyNow() && clientsLoadedAgora) onUsarCliente(duplicado.name) },
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(ClientesTextos.USAR_ESSE_CLIENTE, style = MaterialTheme.typography.labelLarge) }
                        OutlinedButton(
                            enabled = !hostOrExecBusy && clientsLoaded,
                            onClick = { salvar() },
                            shape = MaterialTheme.shapes.medium,
                            border = BorderStroke(1.dp, cores.primary),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cores.onPrimaryContainer),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(ClientesTextos.SALVAR_MESMO_ASSIM, style = MaterialTheme.typography.labelLarge) }
                    }
                }
            } else {
                if (duplicadoAguardandoCarga) {
                    Text(
                        text = "Carregando…",
                        style = MaterialTheme.typography.bodySmall,
                        color = cores.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Button(
                    enabled = !hostOrExecBusy && clientsLoaded && !duplicadoAguardandoCarga,
                    onClick = { salvarConferindoTelefone() },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(
                        text = if (editando) ClientesTextos.SALVAR_CLIENTE else ClientesTextos.ADICIONAR_CLIENTE,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            if (editando) {
                if (recusa == null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            enabled = !hostOrExecBusy && remocaoCarregada,
                            onClick = { if (!isBusyNow() && remocaoCarregadaAgora) confirmandoRemocao = true },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(ClientesTextos.REMOVER_CLIENTE, style = MaterialTheme.typography.labelLarge, color = cores.error)
                        }
                        Text(
                            text = if (remocaoCarregada) ClientesTextos.REMOVER_AVISO else "Carregando…",
                            style = MaterialTheme.typography.bodySmall,
                            color = cores.onSurfaceVariant,
                            modifier = if (!remocaoCarregada) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                        )
                    }
                } else {
                    // A recusa fica escrita na folha (não some em segundos como um aviso): é a razão de não haver o link.
                    Surface(
                        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                        shape = RoundedCornerShape(12.dp),
                        color = cores.secondary,
                        contentColor = cores.onSecondary,
                    ) {
                        Text(text = recusa, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
                    }
                }
            }

            TextButton(
                enabled = canDismissClientesSheet(hostOrExecBusy),
                onClick = { if (canDismissClientesSheet(isBusyNow())) onFechar() },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(ClientesTextos.CANCELAR, style = MaterialTheme.typography.labelLarge) }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmandoRemocao && cliente != null) {
        ConfirmacaoPilula(
            titulo = ClientesTextos.removerTitulo(cliente.name),
            mensagem = ClientesTextos.removerMensagem(
                temBloqueada = conversasDoCliente.any { it.blocked },
                temAtiva = conversasDoCliente.any { !it.blocked },
            ),
            confirmar = ClientesTextos.REMOVER_CONFIRMAR,
            destrutiva = true,
            ocupado = host.busy || currentExecutionState?.busy == true,
            onCancelar = { if (!isBusyNow()) confirmandoRemocao = false },
            onConfirmar = {
                if (isBusyNow() || !remocaoCarregadaAgora) return@ConfirmacaoPilula
                confirmandoRemocao = false
                erro = null
                onErroMudouAgora(null)
                falhaSeqAoIniciar = executionState?.failureSeq ?: 0
                salvandoAcao = "remover"
                salvandoAlvoId = cliente.id
                host.execute {
                    runInsideOverlay(
                        onError = {
                            salvandoAcao = null
                            salvandoAlvoId = null
                            erro = it
                            onErroMudouAgora(it)
                        },
                        isActive = sheetMounted::get,
                    ) {
                        val agora = clientesNowEpochMs()
                        when (val r = finishDespiteRotation { acoes.removerCliente(cliente.id, agora) }) {
                            ResultadoRemocao.Removido -> {
                                updateScreenAfterSave(isActive = sheetMounted::get) {
                                    salvandoAcao = null
                                    salvandoAlvoId = null
                                    onErroMudouAgora(null)
                                    onFechar()
                                }
                                ClientesTextos.CLIENTE_REMOVIDO
                            }
                            is ResultadoRemocao.Recusado -> {
                                val texto = textoRemocaoRecusada(
                                    r.motivo,
                                    zone,
                                    agora,
                                    storeZoneLoaded = storeZoneLoadedAgora,
                                )
                                val atualizou = updateScreenAfterSave(isActive = sheetMounted::get) {
                                    salvandoAcao = null
                                    salvandoAlvoId = null
                                    recusaAgora = texto
                                    onErroMudouAgora(texto?.takeIf { it == CLIENT_DELETED_ERROR_MESSAGE })
                                }
                                if (!atualizou && !texto.isNullOrBlank()) throw FeedbackNotice(texto)
                                ""
                            }
                        }
                    }
                }
            },
            confirmarHabilitado = !host.busy && currentExecutionState?.busy != true && remocaoCarregada,
        )
    }
}

/**
 * Mostra "Sem telefone" no campo vazio (04g) sem mudar o que o campo guarda. Com a etiqueta levantada pelo texto
 * "transformado" o campo parece preenchido, mas quem digita começa do zero: o mapa de posições manda o cursor para 0.
 */
private class SemTelefone(private val cor: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (text.isNotEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val aviso = AnnotatedString(ClientesTextos.SEM_TELEFONE, SpanStyle(color = cor))
        return TransformedText(
            aviso,
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int) = 0
                override fun transformedToOriginal(offset: Int) = 0
            },
        )
    }
}
