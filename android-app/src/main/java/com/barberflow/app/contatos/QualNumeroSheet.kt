package com.barberflow.app.contatos

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.ui.topoLivreDaFolha

/** `Phone.TYPE_MOBILE` e `Phone.TYPE_WORK_MOBILE`: o WhatsApp roda em número de celular, então ele vem escolhido de início. */
private val TIPOS_DE_CELULAR = setOf(2, 17)

/** A posição do número que vem escolhido: o primeiro de celular; sem nenhum, o primeiro. */
internal fun indiceInicialDoNumero(contato: ContatoCelular): Int =
    contato.numeros.indexOfFirst { it.tipo in TIPOS_DE_CELULAR }.takeIf { it >= 0 } ?: 0

/**
 * Tela 09g: "Qual número é o do WhatsApp?". Aparece ao marcar Cliente alguém com dois números; o app guarda só o escolhido.
 * [onUsar] recebe a posição do número em `contato.numeros`. Cancelar (ou fechar a folha) não escolhe nada.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QualNumeroSheet(
    contato: ContatoCelular,
    onUsar: (indice: Int) -> Unit,
    onCancelar: () -> Unit,
    indiceInicial: Int? = null,
    onIndiceMudou: (Int) -> Unit = {},
) {
    val cores = MaterialTheme.colorScheme
    var escolhido by rememberSaveable(contato.chave, contato.contactId) {
        mutableIntStateOf(indiceInicial?.takeIf { it in contato.numeros.indices } ?: indiceInicialDoNumero(contato))
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onCancelar,
        modifier = Modifier.topoLivreDaFolha(),
        sheetState = sheetState,
        containerColor = cores.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .ladosLivres()
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
        ) {
            Text(
                text = ContatosTextos.QUAL_NUMERO_TITULO,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
                color = cores.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = ContatosTextos.qualNumeroTexto(contato.nome, contato.numeros.size),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = cores.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 20.dp).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                contato.numeros.forEachIndexed { i, numero ->
                    OpcaoDeNumero(
                        numero = numero,
                        selecionada = i == escolhido,
                        onClick = {
                            escolhido = i
                            onIndiceMudou(i)
                        },
                    )
                }
            }
            ListaBotaoPrincipal(
                texto = ContatosTextos.USAR_ESTE_NUMERO,
                onClick = { onUsar(escolhido.coerceIn(0, contato.numeros.lastIndex)) },
                modifier = Modifier.padding(top = 24.dp),
            )
            ListaBotaoDeTexto(texto = ContatosTextos.CANCELAR, onClick = onCancelar, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

internal fun qualNumeroRadioBorderColor(cores: ColorScheme, selecionada: Boolean): Color =
    if (selecionada) BarberColors.ChipSelected else cores.outline

@Composable
private fun OpcaoDeNumero(numero: NumeroContato, selecionada: Boolean, onClick: () -> Unit) {
    val cores = MaterialTheme.colorScheme
    val tinta = BarberColors.ChipSelected
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selecionada, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = cores.surface,
        border = if (selecionada) BorderStroke(1.5.dp, tinta) else BorderStroke(1.dp, cores.outlineVariant),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(cores.surface, CircleShape)
                    .border(2.dp, qualNumeroRadioBorderColor(cores, selecionada), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selecionada) Box(Modifier.size(10.dp).clip(CircleShape).background(tinta))
            }
            Spacer(Modifier.width(16.dp))
            Column {
                Text(
                    text = numero.numero,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
                    color = cores.onSurface,
                )
                Text(
                    text = ContatosTextos.tipoDoNumero(numero.tipo, numero.rotulo),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
                    color = cores.onSurfaceVariant,
                )
            }
        }
    }
}
