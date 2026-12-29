package com.barberflow.app.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** As quatro abas do dia a dia do salão, na ordem da barra inferior. */
enum class MainTab(val label: String) {
    HOJE("Hoje"), AGENDA("Agenda"), CLIENTES("Clientes"), BARBEARIA("Salão")
}

/** Tudo que é técnico mora em Instalação; cada item abre uma tela própria. */
enum class InstallItem(val label: String) {
    ATIVACAO("Ativação"),
    MENSAGENS("Mensagens do robô"),
    FUNCIONAMENTO("Funcionamento"),
    ATUALIZACOES("Atualizações"),
    COPIA("Cópia de segurança"),
    HISTORICO("Histórico e lembretes"),
    AJUDA("Ajuda"),
}

/** Seção da aba Salão que a orientação inicial quer mostrar. */
enum class BarbeariaSection { SERVICOS, EQUIPE }

/** Lugar nomeado do app. Substitui o antigo índice numérico de aba: nada navega por número. */
sealed interface Destination {
    data class Tab(val tab: MainTab) : Destination
    data object Instalacao : Destination
    data class InstalacaoItem(val item: InstallItem) : Destination
    /** Passo a passo "Deixar o robô sempre ligado"; abre pela linha da bateria no checklist da Instalação. */
    data object Bateria : Destination
    /** Passo a passo "Ligar o robô do WhatsApp"; abre pelas linhas de notificações, serviço e termo no checklist da Instalação. */
    data object RoboGuia : Destination
    /** Tela de novo agendamento; os três campos pré-preenchem o que o toque de origem já sabe (ex.: "+ Agendar" num horário livre). */
    data class NovoAgendamento(val date: String? = null, val time: String? = null, val professionalId: String? = null) : Destination
}

internal val LocalBottomBarBlocked = staticCompositionLocalOf<MutableState<Boolean>?> { null }

/**
 * Casca do app: barra inferior com as 4 abas (só quando o destino é uma aba) e o botão voltar do Android.
 * Cada tela de aba desenha o próprio cabeçalho com [TabHeader], que traz a pílula "Instalação".
 * Com [backBlocked] o voltar e a troca de aba são engolidos (ex.: exportando ou restaurando dados): sair no meio não ajudaria.
 * [bottomBarBlocked] (e [LocalBottomBarBlocked]) bloqueiam apenas a troca de aba pela barra inferior, sem mexer no [BackHandler].
 */
@Composable
fun AppShell(
    state: AppNavigationState,
    onStateChange: (AppNavigationState) -> Unit,
    backBlocked: Boolean = false,
    bottomBarBlocked: Boolean = backBlocked,
    content: @Composable ColumnScope.() -> Unit,
) {
    val back = state.onBack()
    BackHandler(enabled = backBlocked || back != null) { if (!backBlocked) back?.let(onStateChange) }
    val localBottomBarBlocked = remember { mutableStateOf(false) }
    val effectiveBottomBarBlocked = backBlocked || bottomBarBlocked || localBottomBarBlocked.value
    val destination = state.destination
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        // Inclui o recorte da câmera sem puxar o teclado (ime), que cada tela já trata sem levantar o FAB.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout),
        bottomBar = {
            if (destination is Destination.Tab) {
                val barWindowInsets = NavigationBarDefaults.windowInsets.union(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal),
                )
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val density = LocalDensity.current
                    val layoutDirection = LocalLayoutDirection.current
                    val horizontalInsetsDp = with(density) {
                        (barWindowInsets.getLeft(density, layoutDirection) +
                            barWindowInsets.getRight(density, layoutDirection)).toDp()
                    }
                    val usefulWidthDp = (maxWidth - horizontalInsetsDp).coerceAtLeast(0.dp)
                    // Teto pela largura útil interna (descontando recorte e barra lateral): com letra grande, "Clientes" não pode partir.
                    val tetoRotulo = (usefulWidthDp / 20f).coerceAtLeast(1.dp)
                    val tamanhoRotulo = with(density) { minOf(12.sp.toDp(), tetoRotulo).toSp() }
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        windowInsets = barWindowInsets,
                    ) {
                        MainTab.entries.forEach { tab ->
                            val selected = destination.tab == tab
                            NavigationBarItem(
                                selected = selected,
                                enabled = !effectiveBottomBarBlocked,
                                onClick = {
                                    if (!effectiveBottomBarBlocked && !localBottomBarBlocked.value) {
                                        onStateChange(state.navigate(Destination.Tab(tab)))
                                    }
                                },
                                icon = { Icon(tab.icon(), contentDescription = null) },
                                label = {
                                    Text(tab.label, style = MaterialTheme.typography.labelMedium.copy(
                                        letterSpacing = 0.sp, fontSize = tamanhoRotulo, lineHeight = tamanhoRotulo * 4 / 3,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium),
                                        maxLines = 1, softWrap = false)
                                },
                            )
                        }
                    }
                }
            }
        },
    ) { inner ->
        CompositionLocalProvider(LocalBottomBarBlocked provides localBottomBarBlocked) {
            Column(Modifier.padding(inner).consumeWindowInsets(inner).fillMaxSize(), content = content)
        }
    }
}

private fun MainTab.icon(): ImageVector = when (this) {
    MainTab.HOJE -> Icons.Outlined.Home
    MainTab.AGENDA -> Icons.Outlined.CalendarMonth
    MainTab.CLIENTES -> Icons.Outlined.Person
    MainTab.BARBEARIA -> Icons.Outlined.AutoAwesome
}
