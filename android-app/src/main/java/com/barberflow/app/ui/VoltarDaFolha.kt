package com.barberflow.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch

/**
 * As folhas do app NÃO deixam o voltar com a biblioteca: quem trata é [VoltarDaFolha]. Trocar `shouldDismissOnBackPress` com a folha
 * aberta não funciona: o `equals` de [ModalBottomSheetProperties] (material3 1.3.1) ignora esse campo, o Compose acha que nada mudou e a
 * folha segue com o valor de quando abriu. Com o valor fixo em falso não há o que atualizar.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal val FolhaSemVoltarProprio = ModalBottomSheetProperties(shouldDismissOnBackPress = false)

/**
 * O voltar do celular numa folha aberta com [FolhaSemVoltarProprio]. Chamar DENTRO do conteúdo da folha: é a janela dela que recebe o
 * voltar, e um BackHandler do lado de fora nunca é chamado. Enquanto [podeFechar] é falso o voltar é engolido. Com [passoAnterior] a
 * folha só volta um passo; sem ele, desliza para fora e chama [onFechar].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoltarDaFolha(
    sheetState: SheetState,
    podeFechar: Boolean,
    onFechar: () -> Unit,
    passoAnterior: (() -> Unit)? = null,
) {
    val escopo = rememberCoroutineScope()
    val podeFecharAgora by rememberUpdatedState(podeFechar)
    val fecharAgora by rememberUpdatedState(onFechar)
    BackHandler {
        when {
            !podeFecharAgora -> Unit
            passoAnterior != null -> passoAnterior()
            else -> escopo.launch {
                sheetState.hide()
                // Salvar e voltar quase juntos: a gravação começou com a folha já deslizando. Ela volta, senão um erro ficaria escondido.
                if (!podeFecharAgora) sheetState.show()
            }.invokeOnCompletion { if (!sheetState.isVisible) fecharAgora() }
        }
    }
}
