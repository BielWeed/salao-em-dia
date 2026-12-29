package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.conversas.RobotHeaderTone
import com.barberflow.app.conversas.robotHeaderStatus
import com.barberflow.app.instalacao.evaluateRobotSwitch
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.theme.BarberColors

/** Como o robô geral aparece no topo de Clientes (telas 01, 01b, 01c, 01d). */
internal sealed interface RoboGeralEstado {
    /** Ligado e respondendo. [atendendoAgora] é o "atendendo N agora" (zero: só "Robô ligado"). */
    data class Ligado(val atendendoAgora: Int) : RoboGeralEstado

    /** Desligado para todos, com tudo pronto: a chave liga de novo. */
    object Desligado : RoboGeralEstado

    /** Ainda lendo o estado: chave apagada. */
    object Conferindo : RoboGeralEstado

    /**
     * Falta um passo (ou um sinal caiu). [resolver] é para onde o botão Resolver leva (nulo: não há para onde, como no Android
     * sem suporte, e o botão some). [podeDesligar] mostra o link "Desligar o robô": o robô ainda está "ligado" para o app
     * mesmo sem poder responder.
     */
    data class FaltaPasso(val motivo: String, val resolver: Destination?, val podeDesligar: Boolean) : RoboGeralEstado
}

/**
 * O estado do robô geral sai do MESMO [RobotStatus] que Hoje e a Instalação leem; a frase do motivo é a de [robotHeaderStatus] e
 * o "pode desligar" é o de [evaluateRobotSwitch] (o mesmo da chave da Instalação). Nenhuma frase nova.
 */
internal fun roboGeralEstado(robot: RobotStatus?, atendendoAgora: Int): RoboGeralEstado {
    if (robot == null) return RoboGeralEstado.Conferindo
    if (robot.isActive) return RoboGeralEstado.Ligado(atendendoAgora)
    val cabecalho = robotHeaderStatus(
        consent = robot.operationalConsent,
        permission = robot.notificationPermission,
        licensed = robot.licensed,
        paused = robot.paused,
        serviceBound = robot.listenerConnected,
        whatsappBusinessInstalled = robot.whatsappBusinessInstalled,
        androidSupported = robot.androidSupported,
    )
    // Pausado de propósito e com tudo pronto: é só o robô desligado para todos.
    if (cabecalho.tone == RobotHeaderTone.PAUSED) return RoboGeralEstado.Desligado
    return RoboGeralEstado.FaltaPasso(
        motivo = cabecalho.statusText,
        resolver = if (cabecalho.showSetupButton) destinoDoMotivo(robot) else null,
        podeDesligar = evaluateRobotSwitch(robot).canForcePause,
    )
}

/** O que o robô geral faz AGORA com quem escreve: é o que a ficha da pessoa e a aba "Com você" vazia podem afirmar. */
internal enum class RoboAgora { RESPONDE, DESLIGADO, FALTA_PASSO, CONFERINDO }

internal fun RoboGeralEstado.agora(): RoboAgora = when (this) {
    is RoboGeralEstado.Ligado -> RoboAgora.RESPONDE
    RoboGeralEstado.Desligado -> RoboAgora.DESLIGADO
    is RoboGeralEstado.FaltaPasso -> RoboAgora.FALTA_PASSO
    RoboGeralEstado.Conferindo -> RoboAgora.CONFERINDO
}

/**
 * Para onde o Resolver leva: o MESMO lugar que a frase do motivo manda ir. A frase põe as notificações e o termo antes da
 * ativação (ordem de [robotHeaderStatus]); o destino segue essa mesma ordem, senão o botão levaria a um lugar e a frase
 * falaria de outro.
 */
private fun destinoDoMotivo(robot: RobotStatus): Destination =
    if (robot.operationalConsent && robot.notificationPermission && !robot.licensed) {
        Destination.InstalacaoItem(InstallItem.ATIVACAO)
    } else {
        Destination.RoboGuia
    }

private val CARTAO_CHAVE = RoundedCornerShape(28.dp)
private val CARTAO_ATENCAO = RoundedCornerShape(20.dp)

/**
 * O robô geral no topo de Clientes. Burro de propósito: recebe o estado pronto e devolve o toque. Desligar SEMPRE pergunta
 * antes (tela 05b), pela chave ou pelo link "Desligar o robô"; ligar não pergunta. [busy] trava a chave enquanto a escrita
 * (RobotToggle) acontece.
 */
@Composable
internal fun RoboGeralCard(
    estado: RoboGeralEstado,
    onLigar: () -> Unit,
    onDesligar: () -> Unit,
    onResolver: (Destination) -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    // Avisa a tela que a pergunta abriu ou fechou: ela some no primeiro toque e deixa a lista sob o dedo.
    onConfirmando: (Boolean) -> Unit = {},
    fecharConfirmacaoSeq: Int = 0,
) {
    val executionState = LocalOperationalExecutionState.current
    val currentExecutionState by rememberUpdatedState(executionState)
    val busyNow by rememberUpdatedState(busy)
    val busyEffective = busy || executionState?.busy == true
    fun isBusyNow(): Boolean = busyNow ||
        currentExecutionState?.busy == true ||
        currentExecutionState?.inFlight?.get() == true
    var confirmando by rememberSaveable { mutableStateOf(false) }
    var ultimoFecharSeq by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(fecharConfirmacaoSeq) {
        if (fecharConfirmacaoSeq > ultimoFecharSeq) {
            ultimoFecharSeq = fecharConfirmacaoSeq
            confirmando = false
        }
    }
    val podeDesligarAgora = when (estado) {
        is RoboGeralEstado.Ligado -> true
        is RoboGeralEstado.FaltaPasso -> estado.podeDesligar
        RoboGeralEstado.Desligado, RoboGeralEstado.Conferindo -> false
    }
    val currentPodeDesligarAgora by rememberUpdatedState(podeDesligarAgora)
    // Em rotação, rememberRobotStatus começa nulo (Conferindo) no 1º frame antes de re-emitir o estado real;
    // preserva o diálogo restaurado por rememberSaveable até receber o primeiro estado resolvido desta composição,
    // mas fecha normalmente se o estado transitar para Conferindo depois de já resolvido.
    val viuEstadoResolvido = remember { booleanArrayOf(false) }
    LaunchedEffect(estado, busyEffective) {
        if (estado !is RoboGeralEstado.Conferindo) {
            viuEstadoResolvido[0] = true
        }
        val fecharPorEstado = !podeDesligarAgora &&
            (estado !is RoboGeralEstado.Conferindo || viuEstadoResolvido[0])
        if (confirmando && (busyEffective || fecharPorEstado)) {
            confirmando = false
        }
    }
    SideEffect { onConfirmando(confirmando) }
    when (estado) {
        is RoboGeralEstado.FaltaPasso -> CartaoFaltaPasso(
            estado = estado,
            busy = busyEffective,
            onResolver = { destino -> if (!isBusyNow()) onResolver(destino) },
            onDesligar = { if (!isBusyNow() && currentPodeDesligarAgora) confirmando = true },
            modifier = modifier,
        )
        else -> CartaoDaChave(
            estado = estado,
            busy = busyEffective,
            onMudar = { ligar ->
                if (isBusyNow()) return@CartaoDaChave
                if (ligar) onLigar() else confirmando = true
            },
            modifier = modifier,
        )
    }
    if (confirmando) {
        ConfirmarDesligarDialogo(
            habilitado = !busyEffective && podeDesligarAgora,
            cancelarHabilitado = !busyEffective,
            onConfirmar = {
                if (!confirmando || isBusyNow() || !currentPodeDesligarAgora) {
                    return@ConfirmarDesligarDialogo
                }
                confirmando = false
                onDesligar()
            },
            onCancelar = { if (!isBusyNow()) confirmando = false },
        )
    }
}

@Composable
private fun CartaoDaChave(
    estado: RoboGeralEstado,
    busy: Boolean,
    onMudar: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val cores = MaterialTheme.colorScheme
    val texto: String
    val fundo: Color
    val borda: BorderStroke?
    val ponto: Color
    val corTexto: Color
    val ligada: Boolean
    var habilitada = !busy
    when (estado) {
        is RoboGeralEstado.Ligado -> {
            texto = ClientesTextos.roboLigadoAtendendo(estado.atendendoAgora)
            fundo = cores.surface; borda = BorderStroke(1.dp, cores.outlineVariant)
            ponto = BarberColors.Ok; corTexto = cores.onSurface; ligada = true
        }
        RoboGeralEstado.Desligado -> {
            texto = ClientesTextos.ROBO_DESLIGADO
            fundo = cores.primaryContainer; borda = null
            ponto = cores.primary; corTexto = cores.onSurface; ligada = false
        }
        else -> { // Conferindo: chave apagada, texto cinza
            texto = ClientesTextos.ROBO_CONFERINDO
            fundo = cores.surface; borda = BorderStroke(1.dp, cores.outlineVariant)
            ponto = cores.outline; corTexto = cores.onSurfaceVariant; ligada = false
            habilitada = false
        }
    }
    // O ponto fica alinhado com a 1ª linha do texto mesmo quando a letra cresce (tela 12): metade da linha menos o ponto.
    val alturaDaLinha = with(LocalDensity.current) { LINHA_TEXTO.toDp() }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = CARTAO_CHAVE,
        color = fundo,
        border = borda,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 56.dp).padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(modifier = Modifier.weight(1f).padding(vertical = 10.dp)) {
                Box(
                    Modifier
                        .padding(top = (alturaDaLinha / 2 - 4.dp).coerceAtLeast(0.dp))
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(ponto),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = texto,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, lineHeight = LINHA_TEXTO),
                    color = corTexto,
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (estado is RoboGeralEstado.Conferindo) {
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                            } else {
                                Modifier
                            },
                        ),
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 52.dp, minHeight = 48.dp)
                    .toggleable(value = ligada, enabled = habilitada, role = Role.Switch, onValueChange = onMudar)
                    .semantics { contentDescription = ClientesTextos.DESCRICAO_CHAVE },
                contentAlignment = Alignment.Center,
            ) {
                Switch(
                    checked = ligada,
                    onCheckedChange = null,
                    enabled = habilitada,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = cores.onPrimary,
                        checkedTrackColor = cores.primary,
                        checkedBorderColor = cores.primary,
                        uncheckedThumbColor = cores.onSurfaceVariant,
                        uncheckedTrackColor = cores.surface,
                        uncheckedBorderColor = cores.onSurfaceVariant,
                        disabledCheckedThumbColor = cores.onPrimary,
                        disabledCheckedTrackColor = cores.primary.copy(alpha = 0.5f),
                        disabledCheckedBorderColor = cores.primary.copy(alpha = 0.5f),
                        disabledUncheckedThumbColor = cores.outline,
                        disabledUncheckedTrackColor = cores.surfaceVariant,
                        disabledUncheckedBorderColor = cores.surfaceVariant,
                    ),
                )
            }
        }
    }
}

@Composable
private fun CartaoFaltaPasso(
    estado: RoboGeralEstado.FaltaPasso,
    busy: Boolean,
    onResolver: (Destination) -> Unit,
    onDesligar: () -> Unit,
    modifier: Modifier,
) {
    val cores = MaterialTheme.colorScheme
    val destino = estado.resolver
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = CARTAO_ATENCAO,
        color = BarberColors.WaitingCard,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val densidade = LocalDensity.current
                val medidor = rememberTextMeasurer()
                val folgaPontoPx = with(densidade) { 16.dp.roundToPx() }
                val larguraTextoPx = (constraints.maxWidth - folgaPontoPx).coerceAtLeast(0)
                val estiloBase = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = LINHA_MOTIVO,
                )
                val estiloMotivo = remember(estado.motivo, estiloBase, larguraTextoPx, densidade, medidor) {
                    estiloSemPartirPalavra(estado.motivo, estiloBase, larguraTextoPx, medidor)
                }
                val larguraMinima = remember(estado.motivo, estiloMotivo, folgaPontoPx, medidor) {
                    folgaPontoPx + maiorPalavraPx(estado.motivo, estiloMotivo, medidor)
                }
                val alturaDaLinha = with(densidade) {
                    (if (estiloMotivo.lineHeight.isSpecified) estiloMotivo.lineHeight else LINHA_MOTIVO).toDp()
                }
                AoLadoOuEmbaixo(
                    principal = {
                        Row(verticalAlignment = Alignment.Top) {
                            Box(
                                Modifier
                                    .padding(top = 4.dp + (alturaDaLinha / 2 - 4.dp).coerceAtLeast(0.dp))
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(BarberColors.WaitingDot),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = estado.motivo,
                                style = estiloMotivo,
                                color = cores.onSurface,
                                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                            )
                        }
                    },
                    lateral = {
                        if (destino != null) {
                            BotaoResolver(destino, busy, onResolver)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    larguraMinima = larguraMinima,
                    vaoEmbaixo = 4.dp,
                    vao = 12.dp,
                    recuoEmbaixo = 16.dp,
                    alinhamento = Alignment.Top,
                )
            }
            if (estado.podeDesligar) {
                Row(
                    modifier = Modifier
                        .padding(start = 14.dp)
                        .heightIn(min = 48.dp)
                        .clickable(enabled = !busy, role = Role.Button, onClick = onDesligar),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PowerSettingsNew,
                        contentDescription = null,
                        tint = cores.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = ClientesTextos.LINK_DESLIGAR_ROBO,
                        style = MaterialTheme.typography.labelLarge,
                        color = cores.primary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
            }
        }
    }
}

/** O Resolver: pílula de 40 dp desenhada, com área de toque de 48 dp. */
@Composable
private fun BotaoResolver(destino: Destination, busy: Boolean, onResolver: (Destination) -> Unit) {
    val cores = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(enabled = !busy, role = Role.Button) { onResolver(destino) },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.heightIn(min = 40.dp),
            shape = RoundedCornerShape(20.dp),
            color = cores.surface,
            border = BorderStroke(1.5.dp, BarberColors.WaitingBorder),
        ) {
            Box(Modifier.padding(horizontal = 24.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = ClientesTextos.BOTAO_RESOLVER,
                    style = MaterialTheme.typography.labelLarge,
                    color = BarberColors.WaitingText,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private val LINHA_TEXTO = 20.sp
private val LINHA_MOTIVO = 20.sp

/**
 * Tela 05b. Caixa de texto de 272 dp (cartão de 312 com 20 dp de cada lado), título 20 em negrito, texto 15, botões de 48 dp
 * lado a lado; se o rótulo não cabe na metade (letra grande), os botões ficam um sobre o outro com a largura toda.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfirmarDesligarDialogo(
    habilitado: Boolean,
    cancelarHabilitado: Boolean = true,
    onConfirmar: () -> Unit,
    onCancelar: () -> Unit,
) {
    val cores = MaterialTheme.colorScheme
    val medidor = rememberTextMeasurer()
    val densidade = LocalDensity.current
    val estiloBotao = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val empilhaPorLetra = densidade.fontScale >= ESCALA_BOTOES_EMPILHADOS
    BasicAlertDialog(
        onDismissRequest = onCancelar,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 560.dp).fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = cores.surface,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val larguraPx = constraints.maxWidth
                    val estiloBase = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        lineHeight = 26.sp,
                    )
                    val titulo = ClientesTextos.DESLIGAR_TITULO
                    val estiloTitulo = remember(titulo, estiloBase, larguraPx, densidade, medidor) {
                        estiloSemPartirPalavra(titulo, estiloBase, larguraPx, medidor)
                    }
                    Text(
                        text = titulo,
                        style = estiloTitulo,
                        color = cores.onSurface,
                        maxLines = Int.MAX_VALUE,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                Spacer(Modifier.size(12.dp))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val larguraPx = constraints.maxWidth
                    val estiloBase = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                    )
                    val mensagem = ClientesTextos.DESLIGAR_MENSAGEM
                    val estiloMensagem = remember(
                        mensagem,
                        estiloBase,
                        larguraPx,
                        densidade,
                        medidor,
                    ) {
                        estiloSemPartirPalavra(mensagem, estiloBase, larguraPx, medidor)
                    }
                    Text(
                        text = mensagem,
                        style = estiloMensagem,
                        color = cores.onSurfaceVariant,
                        maxLines = Int.MAX_VALUE,
                    )
                }
                Spacer(Modifier.size(24.dp))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val metade = (maxWidth - 12.dp) / 2
                    val maiorRotulo = listOf(ClientesTextos.CANCELAR, ClientesTextos.DESLIGAR_CONFIRMAR).maxOf {
                        with(LocalDensity.current) { medidor.measure(it, estiloBotao).size.width.toDp() }
                    }
                    // 32 dp desconta o respiro horizontal (16 dp de cada lado) dentro da pílula.
                    val empilha = empilhaPorLetra || maiorRotulo > metade - 32.dp
                    val cancelar: @Composable (Modifier) -> Unit = { m ->
                        BotaoPilula(
                            ClientesTextos.CANCELAR,
                            preenchido = false,
                            habilitado = cancelarHabilitado,
                            onClick = onCancelar,
                            modifier = m,
                        )
                    }
                    val confirmar: @Composable (Modifier) -> Unit = { m ->
                        BotaoPilula(
                            ClientesTextos.DESLIGAR_CONFIRMAR,
                            preenchido = true,
                            habilitado = habilitado,
                            onClick = onConfirmar,
                            modifier = m,
                        )
                    }
                    if (empilha) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            cancelar(Modifier.fillMaxWidth())
                            confirmar(Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            cancelar(Modifier.weight(1f))
                            confirmar(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BotaoPilula(
    rotulo: String,
    preenchido: Boolean,
    habilitado: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val cores = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = habilitado,
        modifier = modifier.heightIn(min = 48.dp).semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = if (preenchido) cores.primary else cores.surface,
        contentColor = if (preenchido) cores.onPrimary else cores.onSurface,
        border = if (preenchido) null else BorderStroke(1.dp, if (habilitado) cores.outline else cores.outlineVariant),
    ) {
        Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            BoxWithConstraints {
                val densidade = LocalDensity.current
                val medidor = rememberTextMeasurer()
                val larguraPx = constraints.maxWidth
                val estiloBase = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
                val estiloRotulo = remember(rotulo, estiloBase, larguraPx, densidade, medidor) {
                    estiloSemPartirPalavra(rotulo, estiloBase, larguraPx, medidor)
                }
                Text(
                    text = rotulo,
                    style = estiloRotulo,
                    textAlign = TextAlign.Center,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
    }
}
