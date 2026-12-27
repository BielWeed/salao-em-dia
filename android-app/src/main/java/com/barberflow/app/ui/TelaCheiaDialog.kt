package com.barberflow.app.ui

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/**
 * O respiro dos LADOS numa tela cheia, para o celular deitado: a barra de 3 botões (de um lado) e o recorte da câmera (do
 * outro) não cobrem nada. Vai depois do fundo, para a cor seguir até a borda. Em pé é zero. O que é descontado aqui não é
 * descontado de novo pelo `navigationBarsPadding`/`imePadding` de dentro.
 */
fun Modifier.ladosLivres(): Modifier = composed {
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
}

/**
 * Tela cheia por cima do app feita com `Dialog` (contatos, exemplo da conversa). UM lugar só para o que o Android 15 em diante
 * exige, para que nenhuma tela cheia nova precise lembrar disso.
 *
 * O defeito (dono, Xiaomi, 21/12/2026: "Agora não" e "Salvar escolhas" cortados sob a barrinha de gestos): com o Compose 1.7.x
 * (BOM 2024.12.01), no Android 15+ o sistema encaixa a janela do Dialog ENTRE a barra de status e a de navegação (o padrão de
 * `fitInsetsTypes` é "barras do sistema"), mas o Compose mede o conteúdo com a altura da tela toda. A janela desce a altura
 * da barra de status e o fundo do conteúdo passa da borda de baixo: tudo que está lá embaixo sai cortado, e os insets chegam
 * em zero (a janela não "encosta" nas barras), então `navigationBarsPadding()` não adianta. Em cima aparece uma faixa escura:
 * é o app de trás, escurecido. Corrigido pelo Compose em 1.8.0-beta03 (Change I7922f, b/246909281), que pede à janela a tela
 * inteira; [prepararTelaCheia] faz o mesmo aqui. Quando o BOM passar de 2025.04 isto vira redundante (e continua inofensivo).
 *
 * [iconesEscurosNaBarraDeStatus]: a janela agora cobre também a barra de status, então o que está por trás dela é o fundo da
 * própria tela. Fundo claro pede ícones escuros (o padrão do Dialog é claro: somem no creme). Tela com cabeçalho escuro
 * (o exemplo do WhatsApp, verde) passa `false`.
 */
@Composable
fun TelaCheiaDialog(
    onDismissRequest: () -> Unit,
    iconesEscurosNaBarraDeStatus: Boolean = true,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val janela = (LocalView.current.parent as? DialogWindowProvider)?.window
        if (janela != null) {
            DisposableEffect(janela, iconesEscurosNaBarraDeStatus) {
                janela.prepararTelaCheia(iconesEscurosNaBarraDeStatus)
                onDispose {}
            }
        }
        content()
    }
}

/**
 * Pede à janela do Dialog a tela inteira, sem se encaixar entre as barras do sistema, e acerta a cor dos ícones das barras.
 * A tela inteira é só do Android 15 em diante: antes disso o Dialog já ficava certo. Do Android 11 ao 14 acerta só o teclado.
 * Pode rodar várias vezes (a janela só é atualizada se faltar algo).
 */
internal fun Window.prepararTelaCheia(iconesEscurosNaBarraDeStatus: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        // Android 11 a 14: sem isto o sistema sobe a janela E o `imePadding` sobe o conteúdo, e a tela sobe duas vezes. O tipo
        // fica explícito porque, com ADJUST_RESIZE e nada definido, o sistema junta o teclado a ele: a janela encolhe, o Compose
        // continua medindo a tela toda e o teclado cobre o campo. Medido no Android 14 (22/12/2026). Do 10 para trás esse tipo
        // não existe e o próprio Compose já pede ADJUST_RESIZE: fica como estava, sem medição com teclado de verdade.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            attributes = attributes.apply { fitInsetsTypes = android.view.WindowInsets.Type.systemBars() }
        }
        return
    }
    @Suppress("DEPRECATION")
    val pedido = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
    val antes = attributes
    if (antes.flags and pedido != pedido || antes.fitInsetsTypes != 0 || antes.fitInsetsSides != 0) {
        addFlags(pedido)
        val atributos = attributes
        atributos.fitInsetsTypes = 0
        atributos.fitInsetsSides = 0
        attributes = atributos
    }
    // A janela deste Dialog é "flutuante" (tema do app), e o Android 15 só força o uso do recorte da câmera nas que não são:
    // deitado, ela desviaria do furo enquanto o Compose mede pela largura inteira, cortando o outro lado. Os respiros
    // laterais das telas ([ladosLivres]) tiram o conteúdo de baixo do furo.
    if (attributes.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
        attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
    }
    // O Compose 1.7.6 não diz à janela do Dialog como tratar o teclado (Android 12+); sem isto o `imePadding` pode não
    // receber o inset e o sistema empurra a janela para cima.
    @Suppress("DEPRECATION")
    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    val controle = WindowCompat.getInsetsController(this, decorView)
    controle.isAppearanceLightStatusBars = iconesEscurosNaBarraDeStatus
    controle.isAppearanceLightNavigationBars = true
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        isNavigationBarContrastEnforced = false
    }
}
