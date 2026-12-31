package com.barberflow.app.clientesconversas

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.screens.CarregandoIndicador
import com.barberflow.app.screens.groupedClientsCardItem
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.rememberLugarDaLinha
import com.barberflow.app.ui.shell.SubHeader

// Pessoas sem cadastro (30/12/2026): quem escreveu no WhatsApp e não é cliente sai da lista de clientes e ganha um cartão, que abre
// esta página. Só mostra e devolve o toque: quem bloqueia, abre a ficha e guarda o que está aberto é a tela Clientes.

private val MARGEM = 24.dp
private val CANTO = RoundedCornerShape(16.dp)

/** Metade da altura, qualquer que seja: com letra grande o botão cresce e um canto fixo cortaria a borda. */
private val PILULA = RoundedCornerShape(percent = 50)

/** Menos que isto ao lado do botão e o nome viraria uma coluna fina: o Bloquear desce. */
private val LARGURA_MINIMA_DO_NOME = 132.dp

/**
 * O que o alto da página pode afirmar. O [robo] é o mesmo estado que a ficha da pessoa usa; com ele respondendo, quem está com você
 * (ou não pôde ser conferido) é exceção e a frase diz isso.
 */
internal fun textoPessoasSemCadastro(robo: RoboAgora, pessoas: List<ClienteLinhaModelo>): String = when (robo) {
    RoboAgora.DESLIGADO -> ClientesTextos.SEM_CADASTRO_DESLIGADO
    RoboAgora.FALTA_PASSO -> ClientesTextos.SEM_CADASTRO_PARADO
    RoboAgora.CONFERINDO -> ClientesTextos.SEM_CADASTRO_CONFERINDO
    RoboAgora.RESPONDE -> when {
        pessoas.any { it.estado == ConversaEstado.NaoConferido } -> ClientesTextos.SEM_CADASTRO_NAO_CONFERIDO
        pessoas.none { it.estado.estaComVoce } -> ClientesTextos.SEM_CADASTRO_RESPONDE
        pessoas.all { it.estado.estaComVoce } -> ClientesTextos.SEM_CADASTRO_TODAS_COM_VOCE
        else -> ClientesTextos.SEM_CADASTRO_RESPONDE_MENOS_COM_VOCE
    }
}

/** O cartão entre os filtros e a lista: "Pessoas sem cadastro" / "2 escreveram no WhatsApp". O toque abre a página. */
@Composable
internal fun CartaoPessoasSemCadastro(quantas: Int, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val cores = MaterialTheme.colorScheme
    Surface(modifier = modifier.fillMaxWidth(), shape = CANTO, color = cores.primaryContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() })
                .padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = ClientesTextos.SEM_CADASTRO_TITULO,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = cores.onPrimaryContainer,
                )
                Text(
                    text = ClientesTextos.escreveramNoWhatsApp(quantas),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cores.onSurfaceVariant,
                )
            }
            Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = cores.onPrimaryContainer, modifier = Modifier.size(20.dp))
        }
    }
}

/**
 * A página "Pessoas sem cadastro". [linhas] já vem da mais recente para a mais antiga. [erro] é o cartão de leitura falhada, quando
 * há. Com [carregando] (ao girar, os dados chegam um instante depois) ela não afirma que não há ninguém.
 */
@Composable
internal fun PessoasSemCadastroPagina(
    linhas: List<ClienteLinhaModelo>,
    robo: RoboAgora,
    carregando: Boolean,
    ocupado: Boolean,
    onVoltar: () -> Unit,
    onAbrir: (ClienteLinhaModelo) -> Unit,
    onBloquear: (ClienteLinhaModelo) -> Unit,
    espacoNoPe: PaddingValues,
    modifier: Modifier = Modifier,
    erro: (@Composable () -> Unit)? = null,
) {
    val cores = MaterialTheme.colorScheme
    // Quando alguém entra, sai ou volta, as linhas andam: um toque no mesmo instante não pode cair em outra pessoa. A trava é da
    // página, e não de cada linha, porque a linha que acaba de entrar também nasce debaixo do dedo.
    val lugar = rememberLugarDaLinha(remember(linhas, erro != null) { linhas.map { it.chave }.hashCode() * 2 + if (erro != null) 1 else 0 })
    BackHandler { if (!ocupado) onVoltar() }
    Column(modifier.fillMaxSize()) {
        SubHeader(title = ClientesTextos.SEM_CADASTRO_TITULO, onBack = onVoltar, backEnabled = !ocupado)
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = espacoNoPe) {
            if (erro != null) item(key = "erro") { Box(Modifier.padding(start = MARGEM, end = MARGEM, bottom = 12.dp)) { erro() } }
            if (linhas.isNotEmpty()) {
                item(key = "explicacao") {
                    Text(
                        text = textoPessoasSemCadastro(robo, linhas),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cores.onSurfaceVariant,
                        modifier = Modifier.padding(start = MARGEM, end = MARGEM, bottom = 16.dp),
                    )
                }
            } else if (carregando) {
                item(key = "carregando") { CarregandoIndicador(Modifier.padding(horizontal = MARGEM)) }
            } else {
                item(key = "vazio") {
                    Column(Modifier.padding(horizontal = MARGEM, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = ClientesTextos.SEM_CADASTRO_VAZIO_TITULO,
                            style = MaterialTheme.typography.titleMedium,
                            color = cores.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(ClientesTextos.SEM_CADASTRO_VAZIO_TEXTO, style = MaterialTheme.typography.bodyMedium, color = cores.onSurfaceVariant)
                    }
                }
            }
            itemsIndexed(items = linhas, key = { _, linha -> linha.chave }) { index, linha ->
                Box(
                    Modifier
                        .padding(horizontal = MARGEM)
                        .fillMaxWidth()
                        .groupedClientsCardItem(
                            isFirst = index == 0,
                            isLast = index == linhas.lastIndex,
                            backgroundColor = cores.surface,
                            borderColor = cores.outlineVariant,
                        ),
                ) {
                    PessoaSemCadastroLinha(linha, ocupado, onAbrir = { lugar.aoTocar { onAbrir(linha) } }, onBloquear = { lugar.aoTocar { onBloquear(linha) } })
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 1.dp, color = cores.surfaceVariant)
                }
            }
        }
    }
}

/** Nome e quando escreveu (e o estado, se ela está com você) abrem a ficha; o Bloquear ao lado desce quando a letra não deixa caber. */
@Composable
private fun PessoaSemCadastroLinha(linha: ClienteLinhaModelo, ocupado: Boolean, onAbrir: () -> Unit, onBloquear: () -> Unit) {
    val cores = MaterialTheme.colorScheme
    val estiloDoNome = MaterialTheme.typography.titleMedium.copy(lineHeight = 20.sp)
    val medidor = rememberTextMeasurer()
    // O telefone identifica a pessoa: ele não pode partir no meio do número (as margens da coluna somam 24 dp).
    val densidade = LocalDensity.current
    val minimo = remember(linha.nome, estiloDoNome, densidade, medidor) {
        with(densidade) { maxOf(LARGURA_MINIMA_DO_NOME.roundToPx(), maiorPalavraPx(linha.nome, estiloDoNome, medidor) + 24.dp.roundToPx()) }
    }
    AoLadoOuEmbaixo(
        principal = {
            val descricao = listOfNotNull(linha.nome, linha.segundaLinha, linha.terceiraLinha).joinToString(", ")
            Box(
                modifier = Modifier
                    .heightIn(min = 72.dp)
                    .clickable(enabled = !ocupado, role = Role.Button, onClick = onAbrir)
                    .semantics { contentDescription = descricao },
                contentAlignment = Alignment.CenterStart,
            ) {
                // O leitor de tela já ouve a descrição inteira: sem limpar, cada texto seria lido de novo.
                Column(
                    modifier = Modifier
                        .padding(start = 16.dp, end = 8.dp, top = 11.dp, bottom = 11.dp)
                        .clearAndSetSemantics {},
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(text = linha.nome, style = estiloDoNome, color = cores.onSurface)
                    linha.segundaLinha?.let { Selo(it, linha.icone, medidor, ajustaPalavra = false) }
                    linha.terceiraLinha?.let { Selo(it, null, medidor, ajustaPalavra = false) }
                }
            }
        },
        lateral = {
            val descricao = ClientesTextos.bloquearPessoa(linha.nome)
            Box(
                modifier = Modifier
                    .padding(end = 14.dp)
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(PILULA)
                    .clickable(enabled = !ocupado, role = Role.Button, onClick = onBloquear)
                    .semantics { contentDescription = descricao },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.clearAndSetSemantics {},
                    shape = PILULA,
                    color = cores.surface,
                    border = BorderStroke(1.dp, if (ocupado) cores.outlineVariant else cores.error),
                ) {
                    Box(Modifier.heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = ClientesTextos.BOTAO_BLOQUEAR,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (ocupado) cores.onSurfaceVariant else cores.error,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp, top = 4.dp),
        larguraMinima = minimo,
        recuoEmbaixo = 14.dp,
        vaoEmbaixo = 0.dp,
    )
}
