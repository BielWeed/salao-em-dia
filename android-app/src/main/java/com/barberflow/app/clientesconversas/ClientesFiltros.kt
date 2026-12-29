package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.theme.BarberColors

/**
 * Os três filtros de Clientes: Todos, Com você, Bloqueados (telas 01 a 03, 12 e 12b). A fileira ROLA de lado (o número de
 * dois dígitos com letra grande passa da borda, e tudo bem); o filtro escolhido sempre aparece inteiro. O número some quando
 * [comVoce] e [bloqueados] são nulos (o modelo os anula com erro de leitura, 02d) e quando é zero (02c, 03b). Desenhado em 32 dp, com 48 dp de toque.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClientesFiltros(
    filtro: FiltroClientes,
    comVoce: Int?,
    bloqueados: Int?,
    onFiltro: (FiltroClientes) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 24.dp),
) {
    val rolagem = rememberScrollState()
    val comVoceNaTela = remember { BringIntoViewRequester() }
    var primeiraVez by remember { mutableStateOf(true) }
    // O escolhido aparece inteiro: o primeiro e o último vão até a ponta (com a folga do contentPadding), o do meio é trazido
    // para a vista. Roda de novo quando a largura rolável muda (nasce depois da medida). A 1ª vez é sem animação.
    LaunchedEffect(filtro, rolagem.maxValue) {
        // Antes da primeira medida o ScrollState diz Int.MAX_VALUE: ainda não dá para saber até onde rolar.
        if (rolagem.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val animar = !primeiraVez
        when (filtro) {
            FiltroClientes.TODOS -> if (animar) rolagem.animateScrollTo(0) else rolagem.scrollTo(0)
            FiltroClientes.BLOQUEADOS -> if (animar) rolagem.animateScrollTo(rolagem.maxValue) else rolagem.scrollTo(rolagem.maxValue)
            FiltroClientes.COM_VOCE -> comVoceNaTela.bringIntoView()
        }
        primeiraVez = false
    }
    Row(
        modifier = modifier.horizontalScroll(rolagem).selectableGroup().padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Filtro(ClientesTextos.FILTRO_TODOS, null, filtro == FiltroClientes.TODOS, { onFiltro(FiltroClientes.TODOS) })
        Filtro(
            ClientesTextos.FILTRO_COM_VOCE, comVoce, filtro == FiltroClientes.COM_VOCE, { onFiltro(FiltroClientes.COM_VOCE) },
            Modifier.bringIntoViewRequester(comVoceNaTela),
        )
        Filtro(ClientesTextos.FILTRO_BLOQUEADOS, bloqueados, filtro == FiltroClientes.BLOQUEADOS, { onFiltro(FiltroClientes.BLOQUEADOS) })
    }
}

@Composable
private fun Filtro(
    nome: String,
    quantos: Int?,
    selecionado: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    // Zero e "não sei" (erro de leitura) não têm número: a tela vazia já diz que não há ninguém.
    val numero = quantos?.takeIf { it > 0 }
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .selectable(selected = selecionado, role = Role.Tab, onClick = onClick)
            .semantics { contentDescription = ClientesTextos.filtroDescricao(nome, numero) },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.heightIn(min = 32.dp).clearAndSetSemantics {},
            shape = RoundedCornerShape(50),
            color = if (selecionado) BarberColors.ChipSelected else cores.surface,
            border = if (selecionado) null else BorderStroke(1.dp, cores.outline),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val estilo = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = nome,
                    style = estilo,
                    color = if (selecionado) cores.onSecondary else cores.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
                if (numero != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = numero.toString(),
                        style = estilo,
                        color = if (selecionado) BarberColors.DarkCardLabel else cores.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
