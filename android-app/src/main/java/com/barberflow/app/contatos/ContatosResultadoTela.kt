package com.barberflow.app.contatos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.TelaCheiaDialog
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.safeBottomBarPadding
import com.barberflow.app.ui.theme.BarberColors
import java.util.concurrent.CancellationException
import kotlinx.coroutines.launch

/** Há o que desfazer? Só quem criou, completou ou bloqueou agora (o que já estava bloqueado ou ficou de fora não conta). */
internal val ReciboImportacao.temOQueDesfazer: Boolean
    get() = linhas.any { it is LinhaImportacao.ClienteNovo || it is LinhaImportacao.TelefoneCompletado || (it is LinhaImportacao.Bloqueado && !it.jaEstava) }

/**
 * O resultado da importação (tela 10) e o pedido de confirmação do Desfazer (10b). A tela não grava nada: quem a monta passa
 * [previsao] (o que o Desfazer faria agora, sem mudar nada) e [desfazer] (faz de verdade). Só dá para desfazer enquanto ela
 * está aberta: sair dela (X, voltar) encerra o Desfazer.
 *
 * Enquanto desfaz tudo fica desligado (X, voltar, Ver clientes e o próprio Desfazer): o segundo toque não roda de novo. Se o
 * [recibo] já foi desfeito (a tela girou), ela abre mostrando o que foi desfeito.
 */
@Composable
internal fun ContatosResultadoTela(
    recibo: ReciboImportacao,
    previsao: suspend () -> EfeitoDesfazer,
    desfazer: suspend () -> ResultadoDesfazer,
    onVerClientes: () -> Unit,
    onFechar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    val escopo = rememberCoroutineScope()
    val escopoDesfazer = rememberContatosFluxo().viewModelScope
    var carregandoPrevisao by remember { mutableStateOf(false) }
    var pergunta by remember { mutableStateOf<EfeitoDesfazer?>(null) }

    fun estaOcupado(): Boolean = carregandoPrevisao || recibo.desfazendo

    fun sair() {
        if (!estaOcupado()) onFechar()
    }

    fun perguntar() {
        if (estaOcupado() || recibo.desfeito != null) return
        carregandoPrevisao = true
        recibo.desfazerFalhou = false
        // Marca antes de suspender: se girar durante previsao(), o LaunchedEffect reabre a pergunta na tela nova.
        recibo.perguntaAberta = true
        escopo.launch {
            try {
                pergunta = previsao()
            } catch (cancelado: CancellationException) {
                throw cancelado
            } catch (_: RuntimeException) {
                // No recibo também: a tela que nascer de um giro conta a mesma falha.
                recibo.perguntaAberta = false
                recibo.desfazerFalhou = true
            } finally {
                carregandoPrevisao = false
            }
        }
    }

    fun fecharPergunta() {
        pergunta = null
        recibo.perguntaAberta = false
    }

    fun confirmar() {
        if (estaOcupado() || recibo.desfeito != null) return
        fecharPergunta()
        recibo.desfazerFalhou = false
        recibo.desfazendo = true
        // Roda no viewModelScope (sobrevive à rotação) e grava o estado no recibo para a tela recriada continuar travada e mostrar o fim.
        escopoDesfazer.launch {
            try {
                when (val r = desfazer()) {
                    is ResultadoDesfazer.Desfeito -> {
                        recibo.desfeito = r
                        recibo.desfazerFalhou = false
                    }
                    ResultadoDesfazer.Falhou -> recibo.desfazerFalhou = true
                    ResultadoDesfazer.EmAndamento -> Unit
                }
            } catch (cancelado: CancellationException) {
                throw cancelado
            } catch (_: RuntimeException) {
                recibo.desfazerFalhou = true
            } finally {
                recibo.desfazendo = false
            }
        }.invokeOnCompletion { recibo.desfazendo = false }
    }

    // Girar não fecha a pergunta: o recibo lembra que ela estava aberta, e a previsão é lida de novo (o banco pode ter mudado).
    LaunchedEffect(recibo) { if (recibo.perguntaAberta && recibo.desfeito == null && !recibo.desfazendo) perguntar() }

    // Lambda, nunca `::sair`: o Compose guardaria a primeira referência (ver ContatosListaTela).
    BackHandler { sair() }

    // O Desfazer que um giro deixou rodando pode acabar com a pergunta aberta de novo: não há mais o que perguntar.
    val ocupado = estaOcupado()
    val feito = recibo.desfeito
    val telaBaixa = LocalConfiguration.current.screenHeightDp < 480
    val rodapeBotoes: @Composable () -> Unit = {
        ListaBotaoPrincipal(texto = ContatosTextos.VER_CLIENTES, onClick = { if (!estaOcupado()) onVerClientes() }, habilitado = !ocupado)
        if (feito == null && recibo.temOQueDesfazer) {
            ListaBotaoDeTexto(texto = ContatosTextos.DESFAZER_IMPORTACAO, onClick = { perguntar() }, habilitado = !ocupado)
        }
    }
    Column(
        modifier
            .fillMaxSize()
            .background(cores.background)
            .statusBarsPadding()
            .then(if (telaBaixa) Modifier.safeBottomBarPadding() else Modifier),
    ) {
        Row(Modifier.fillMaxWidth().ladosLivres().padding(start = 12.dp, end = 24.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { sair() }, enabled = !ocupado, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.Close, contentDescription = ContatosTextos.FECHAR, tint = cores.onSurface)
            }
        }
        if (ocupado) {
            val anuncio = if (recibo.desfazendo) ContatosTextos.DESFAZENDO else ContatosTextos.CONFERINDO_DESFAZER
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = anuncio
                    },
            )
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().ladosLivres(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
        ) {
            item(key = "cabecalho") {
                Cabecalho(recibo = recibo, feito = feito, falhou = feito == null && recibo.desfazerFalhou)
            }
            if (feito == null) {
                itemsIndexed(
                    items = recibo.linhas,
                    key = { index, linha ->
                        val tipo = when (linha) {
                            is LinhaImportacao.ClienteNovo -> "ClienteNovo"
                            is LinhaImportacao.TelefoneCompletado -> "TelefoneCompletado"
                            is LinhaImportacao.Bloqueado -> "Bloqueado"
                            is LinhaImportacao.Pulado -> "Pulado"
                        }
                        "$index:$tipo"
                    },
                ) { i, linha ->
                    LinhaDoResultado(linha, primeiro = i == 0, ultimo = i == recibo.linhas.lastIndex)
                }
                item(key = "avisos") {
                    Avisos(recibo.temOQueDesfazer)
                }
            }
            if (telaBaixa) {
                item(key = "rodape") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        HorizontalDivider(
                            color = cores.outlineVariant,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        rodapeBotoes()
                    }
                }
            }
        }
        if (!telaBaixa) {
            HorizontalDivider(color = cores.outlineVariant)
            Column(
                Modifier.fillMaxWidth().background(cores.surface).ladosLivres().safeBottomBarPadding().padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                rodapeBotoes()
            }
        }
    }

    val efeito = pergunta
    if (efeito != null && feito == null && !recibo.desfazendo) {
        ConfirmacaoDialogo(
            titulo = ContatosTextos.DESFAZER_TITULO,
            texto = ContatosTextos.desfazerTexto(efeito),
            textoExtra = null,
            cancelar = ContatosTextos.CANCELAR,
            confirmar = ContatosTextos.DESFAZER,
            perigoso = false,
            sempreEmpilhado = false,
            onCancelar = { fecharPergunta() },
            onConfirmar = { confirmar() },
        )
    }
}

/** Em tela cheia, por cima do app, como a lista de contatos. */
@Composable
internal fun ContatosResultadoDialogo(
    recibo: ReciboImportacao,
    previsao: suspend () -> EfeitoDesfazer,
    desfazer: suspend () -> ResultadoDesfazer,
    onVerClientes: () -> Unit,
    onFechar: () -> Unit,
) {
    TelaCheiaDialog(
        // O voltar é da tela (BackHandler): aqui nada fecha sozinho.
        onDismissRequest = {},
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            ContatosResultadoTela(recibo, previsao, desfazer, onVerClientes, onFechar)
        }
    }
}

@Composable
private fun Cabecalho(recibo: ReciboImportacao, feito: ResultadoDesfazer.Desfeito?, falhou: Boolean) {
    val cores = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(BarberColors.Ok.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Check, contentDescription = null, tint = BarberColors.OkText, modifier = Modifier.size(24.dp))
        }
        Text(
            text = if (feito == null) ContatosTextos.RESULTADO_TITULO else ContatosTextos.DESFEITO_TITULO,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 34.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold),
            color = cores.onSurface,
            modifier = Modifier.padding(top = 12.dp).semantics { heading() },
        )
        Text(
            text = if (feito == null) {
                ContatosTextos.resumoImportacao(recibo.clientesNovos, recibo.telefonesCompletados, recibo.bloqueados)
            } else {
                ContatosTextos.desfeitoTexto(feito.efeito)
            },
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 26.sp),
            color = cores.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (feito == null && recibo.pulados > 0) {
            Text(
                text = ContatosTextos.deixouDeFora(recibo.pulados),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
                color = BarberColors.WaitingText,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (falhou) {
            Text(
                text = ContatosTextos.DESFAZER_FALHOU,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
                color = cores.error,
                modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
    }
}

@Composable
private fun LinhaDoResultado(linha: LinhaImportacao, primeiro: Boolean, ultimo: Boolean) {
    val cores = MaterialTheme.colorScheme
    val densidade = LocalDensity.current
    val medidor = rememberTextMeasurer()
    val estiloNome = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium)
    val estiloDetalhe = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp)
    val statusADireita = when {
        linha !is LinhaImportacao.ClienteNovo -> null
        linha.conversa == ConversaDoNovo.NAO_LIGADA -> null
        linha.conversa == ConversaDoNovo.LIGADA && linha.conversaNoWhatsApp != null -> null
        linha.conversa == ConversaDoNovo.LIGADA -> ContatosTextos.CONVERSA_LIGADA
        else -> ContatosTextos.AINDA_NAO_ESCREVEU
    }
    val principal: @Composable () -> Unit = {
        Column {
            Text(
                text = linha.nome,
                style = estiloNome,
                color = cores.onSurface,
            )
            when (linha) {
                is LinhaImportacao.ClienteNovo -> {
                    Detalhe(ContatosTextos.CLIENTE_NOVO, cores.onSurfaceVariant)
                    when {
                        linha.conversa == ConversaDoNovo.NAO_LIGADA ->
                            Detalhe(ContatosTextos.CONVERSA_NAO_LIGADA, BarberColors.WaitingText)
                        linha.conversa == ConversaDoNovo.LIGADA && linha.conversaNoWhatsApp != null ->
                            Detalhe(ContatosTextos.conversaLigadaDeOutro(linha.conversaNoWhatsApp), cores.onSurfaceVariant)
                    }
                }
                is LinhaImportacao.TelefoneCompletado ->
                    DetalheComIcone(
                        Icons.Outlined.Check,
                        BarberColors.Ok,
                        ContatosTextos.telefoneCompletado(linha.nomeCliente),
                        BarberColors.OkText,
                    )
                is LinhaImportacao.Bloqueado -> {
                    val temAviso = !linha.jaEstava && linha.outrosQueEscreveram.isNotEmpty()
                    DetalheComIcone(
                        icone = if (temAviso) Icons.Outlined.WarningAmber else Icons.Outlined.Block,
                        corDoIcone = if (temAviso) BarberColors.WaitingDot else cores.onSurfaceVariant,
                        texto = ContatosTextos.bloqueadoDetalhe(linha.jaEstava, linha.outrosQueEscreveram),
                        corDoTexto = if (temAviso) BarberColors.WaitingText else cores.onSurfaceVariant,
                    )
                }
                is LinhaImportacao.Pulado ->
                    DetalheComIcone(
                        Icons.Outlined.WarningAmber,
                        BarberColors.WaitingDot,
                        ContatosTextos.motivoDoPulo(linha.motivo, linha.nomeCliente),
                        BarberColors.WaitingText,
                    )
            }
        }
    }
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .cartaoDaLinha(primeiro, ultimo, cores.surface, cores.outlineVariant)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
        contentAlignment = Alignment.CenterStart,
    ) {
        if (statusADireita == null) {
            principal()
        } else {
            val larguraDisponivelPx = constraints.maxWidth
            val larguraMinimaPrincipal = remember(linha.nome, estiloNome, estiloDetalhe, densidade, medidor) {
                maxOf(
                    medidor.measure(ContatosTextos.CLIENTE_NOVO, estiloDetalhe, softWrap = false, maxLines = 1).size.width,
                    maiorPalavraPx(linha.nome, estiloNome, medidor),
                )
            }
            val empilharStatus = remember(statusADireita, larguraDisponivelPx, larguraMinimaPrincipal, estiloDetalhe, densidade, medidor) {
                if (densidade.fontScale >= 1.5f) {
                    true
                } else if (larguraDisponivelPx <= 0) {
                    false
                } else {
                    val vaoPx = with(densidade) { 8.dp.roundToPx() }
                    val larguraStatusMaxPx = with(densidade) { 132.dp.roundToPx() }
                    val statusCabeSemPartir = maiorPalavraPx(statusADireita, estiloDetalhe, medidor) <= larguraStatusMaxPx
                    val larguraStatusPx = medidor.measure(
                        statusADireita,
                        estiloDetalhe,
                        constraints = Constraints(maxWidth = larguraStatusMaxPx.coerceAtMost(larguraDisponivelPx)),
                    ).size.width
                    !statusCabeSemPartir || larguraMinimaPrincipal > (larguraDisponivelPx - larguraStatusPx - vaoPx).coerceAtLeast(0)
                }
            }
            if (empilharStatus) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    principal()
                    Text(
                        text = statusADireita,
                        style = estiloDetalhe,
                        color = cores.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            } else {
                AoLadoOuEmbaixo(
                    principal = principal,
                    lateral = {
                        Text(
                            text = statusADireita,
                            style = estiloDetalhe,
                            color = cores.onSurfaceVariant,
                            textAlign = TextAlign.End,
                            modifier = Modifier.widthIn(max = 132.dp),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    larguraMinima = larguraMinimaPrincipal,
                    vao = 8.dp,
                    vaoEmbaixo = 4.dp,
                )
            }
        }
    }
}

@Composable
private fun Detalhe(texto: String, cor: Color) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp),
        color = cor,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun DetalheComIcone(icone: ImageVector, corDoIcone: Color, texto: String, corDoTexto: Color) {
    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.Top) {
        Icon(icone, contentDescription = null, tint = corDoIcone, modifier = Modifier.padding(top = 2.dp).size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
            color = corDoTexto,
        )
    }
}

@Composable
private fun Avisos(temOQueDesfazer: Boolean) {
    val cores = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.Info, contentDescription = null, tint = cores.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(22.dp))
            Spacer(Modifier.width(12.dp))
            Text(
                text = ContatosTextos.RESULTADO_AVISO_RENOMEAR,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                color = cores.onSurfaceVariant,
            )
        }
        if (temOQueDesfazer) {
            Text(
                text = ContatosTextos.RESULTADO_AVISO_DESFAZER,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                color = cores.onSurfaceVariant,
                modifier = Modifier.padding(start = 34.dp, top = 12.dp),
            )
        }
    }
}
