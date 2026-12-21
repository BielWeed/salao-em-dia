package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.theme.BarberColors

/**
 * As telas sem lista do Clientes. Cada uma diz o que aconteceu e qual é o próximo passo, sem culpar a pessoa; todas
 * ficam no meio da área da lista (o topo e a chave do robô continuam acima, e a busca e os filtros também, menos na tela de
 * "Nenhum cliente ainda", onde somem; quem os monta é a tela).
 * Textos em [ClientesTextos]; os ícones só enfeitam (o texto já diz tudo), por isso não têm descrição.
 */

/** 01e: nenhum cliente ainda. Dois caminhos: trazer dos contatos (principal) ou cadastrar à mão. */
@Composable
internal fun ClientesVazioTodos(
    onTrazerDosContatos: () -> Unit,
    onCadastrarAMao: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(top = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier.size(64.dp).clip(CircleShape).background(cores.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Contacts, contentDescription = null, tint = cores.onPrimaryContainer, modifier = Modifier.size(32.dp))
        }
        Titulo(ClientesTextos.VAZIO_TODOS_TITULO, tamanho = 20.sp, modifier = Modifier.padding(top = 20.dp))
        Texto(ClientesTextos.VAZIO_TODOS_TEXTO, tamanho = 15.sp, linha = 22.sp, modifier = Modifier.padding(top = 10.dp, start = 16.dp, end = 16.dp))
        BotaoPrincipal(
            texto = ClientesTextos.LINK_TRAZER_DOS_CONTATOS,
            icone = Icons.Outlined.Contacts,
            onClick = onTrazerDosContatos,
            modifier = Modifier.padding(top = 32.dp),
        )
        BotaoContorno(
            texto = ClientesTextos.BOTAO_CADASTRAR_A_MAO,
            icone = Icons.Outlined.Add,
            onClick = onCadastrarAMao,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/**
 * 02c: Com você vazio. É notícia boa: o robô está dando conta, então não há botão. Só diz isso se o robô está de fato
 * respondendo ([roboCuidando]); desligado ou com um passo faltando, a frase é só o que se sabe: ninguém pediu a pessoa.
 */
@Composable
internal fun ClientesVazioComVoce(modifier: Modifier = Modifier, roboCuidando: Boolean = true) {
    Column(modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Check, contentDescription = null, tint = BarberColors.Ok, modifier = Modifier.size(48.dp))
        Titulo(ClientesTextos.VAZIO_COM_VOCE_TITULO, tamanho = 18.sp, modifier = Modifier.padding(top = 20.dp))
        Texto(
            if (roboCuidando) ClientesTextos.VAZIO_COM_VOCE_TEXTO else ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO,
            tamanho = 14.sp, linha = 20.sp, modifier = Modifier.padding(top = 10.dp, start = 24.dp, end = 24.dp),
        )
    }
}

/**
 * As conversas não puderam ser lidas, mas os clientes sim: um aviso curto e calmo acima da lista, anunciado sem interromper
 * (liveRegion Polite). Não é a tela de erro (02d): nada some e não há botão aqui. A leitura das conversas NÃO se refaz sozinha:
 * só volta quando o app relê tudo (`dbRetry`, o "Tentar de novo" da tela de erro de leitura) ou ao reabrir o app.
 */
@Composable
internal fun ClientesAvisoConversas(modifier: Modifier = Modifier) {
    val cores = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = cores.surface,
        border = BorderStroke(1.dp, cores.outlineVariant),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = BarberColors.WaitingText, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(
                text = ClientesTextos.CONVERSAS_NAO_CONFERIDAS,
                style = MaterialTheme.typography.bodyMedium,
                color = cores.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 03b: ninguém bloqueado. Explica para que serve bloquear e oferece escolher nos contatos. */
@Composable
internal fun ClientesVazioBloqueados(
    onBloquearDosContatos: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(top = 34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Block, contentDescription = null, tint = cores.outline, modifier = Modifier.size(48.dp))
        Titulo(ClientesTextos.VAZIO_BLOQUEADOS_TITULO, tamanho = 18.sp, modifier = Modifier.padding(top = 20.dp))
        Texto(ClientesTextos.VAZIO_BLOQUEADOS_TEXTO, tamanho = 14.sp, linha = 20.sp, modifier = Modifier.padding(top = 10.dp, start = 24.dp, end = 24.dp))
        BotaoContorno(
            texto = ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS,
            icone = Icons.Outlined.Contacts,
            onClick = onBloquearDosContatos,
            modifier = Modifier.padding(top = 32.dp),
            larguraTotal = false,
        )
    }
}

/**
 * 02d: não deu para carregar. A primeira coisa que a pessoa quer saber é se perdeu algo: "Nada foi apagado". O erro é
 * sempre de leitura, nunca de gravação, então a tentativa de novo não muda nada de ninguém.
 */
@Composable
internal fun ClientesErro(
    onTentarDeNovo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = cores.surface,
        border = BorderStroke(1.dp, cores.outlineVariant),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 24.dp)) {
            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = BarberColors.WaitingText, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = ClientesTextos.ERRO_TITULO,
                    style = MaterialTheme.typography.titleMedium.copy(lineHeight = 22.sp),
                    color = cores.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = ClientesTextos.ERRO_TEXTO,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = cores.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                BotaoContorno(
                    texto = ClientesTextos.ERRO_TENTAR_DE_NOVO,
                    icone = Icons.Outlined.Refresh,
                    onClick = onTentarDeNovo,
                    modifier = Modifier.padding(top = 20.dp),
                    larguraTotal = false,
                )
            }
        }
    }
}

@Composable
private fun Titulo(texto: String, tamanho: TextUnit, modifier: Modifier = Modifier) {
    Text(
        text = texto,
        style = MaterialTheme.typography.titleLarge.copy(fontSize = tamanho, fontWeight = FontWeight.Bold, lineHeight = tamanho * 1.25f),
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().semantics { heading() },
    )
}

@Composable
private fun Texto(
    texto: String,
    tamanho: TextUnit,
    linha: TextUnit,
    modifier: Modifier = Modifier,
) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = tamanho, lineHeight = linha),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth(),
    )
}

/** O botão cheio de cor do app (terracota), 56 dp, na largura toda. */
@Composable
private fun BotaoPrincipal(texto: String, icone: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val cores = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(cores.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icone, contentDescription = null, tint = cores.onPrimary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            text = texto,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
            color = cores.onPrimary,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

/** O botão de contorno (branco com borda), 48 dp no mínimo. [larguraTotal]=false o deixa do tamanho do texto. */
@Composable
private fun BotaoContorno(
    texto: String,
    icone: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    larguraTotal: Boolean = true,
) {
    val cores = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .then(if (larguraTotal) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cores.surface)
            .border(1.dp, cores.outlineVariant, RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icone, contentDescription = null, tint = cores.onSurface, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            text = texto,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
            color = cores.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}
