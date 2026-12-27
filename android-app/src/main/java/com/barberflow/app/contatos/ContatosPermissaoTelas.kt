package com.barberflow.app.contatos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import com.barberflow.app.ui.safeBottomBarPadding
import com.barberflow.app.ui.theme.BarberColors

/**
 * As telas da permissão dos contatos: 07/07b (explicação, antes de o Android perguntar), 08 (negou uma vez) e 08b (negou de
 * vez: passos numerados). Tipografia, cores e botões iguais aos da tela Clientes; textos em [ContatosTextos].
 *
 * Cada tela é só desenho: quem decide qual aparece e quando o Android é perguntado é o [ContatosPermissaoControle].
 */

/** O fluxo de verdade: o controle que pergunta ao Android e lembra no aparelho. [onLiberada]: a permissão está dada, abra a lista. */
@Composable
internal fun ContatosPermissaoFluxo(
    caminho: ContatosCaminho,
    onLiberada: () -> Unit,
    onFechar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ContatosPermissaoConteudo(rememberContatosPermissaoControle(), caminho, onLiberada, onFechar, modifier)
}

/**
 * Mostra a tela certa para o estado do [controle]. Quando a permissão está dada (ao chegar, ao responder, ou ao voltar das
 * configurações) chama [onLiberada] uma vez e não desenha nada: a lista abre. [onFechar] é "Agora não", a seta e o voltar do
 * celular: fecha sem perguntar nada.
 */
@Composable
internal fun ContatosPermissaoConteudo(
    controle: ContatosPermissaoControle,
    caminho: ContatosCaminho,
    onLiberada: () -> Unit,
    onFechar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onFechar)

    val dono = LocalLifecycleOwner.current
    DisposableEffect(dono, controle) {
        val observador = LifecycleEventObserver { _, evento ->
            if (evento == Lifecycle.Event.ON_RESUME) controle.aoVoltarAoApp()
        }
        dono.lifecycle.addObserver(observador)
        onDispose { dono.lifecycle.removeObserver(observador) }
    }

    val aoLiberar by rememberUpdatedState(onLiberada)
    val tela = controle.tela
    LaunchedEffect(tela) {
        if (tela == ContatosPermissaoTela.LIBERADA) aoLiberar()
    }

    when (tela) {
        ContatosPermissaoTela.EXPLICACAO -> ContatosExplicacaoTela(
            caminho = caminho,
            onContinuar = controle::aoContinuar,
            onAgoraNao = onFechar,
            onVoltar = onFechar,
            modifier = modifier,
        )
        ContatosPermissaoTela.NEGOU_UMA_VEZ -> ContatosNegouTela(
            onTentarDeNovo = controle::aoContinuar,
            onAgoraNao = onFechar,
            onVoltar = onFechar,
            modifier = modifier,
        )
        ContatosPermissaoTela.NEGOU_DE_VEZ -> ContatosNegouDeVezTela(
            onAbrirConfiguracoes = controle::aoAbrirConfiguracoes,
            configuracoesIndisponiveis = controle.configuracoesIndisponiveis,
            onAgoraNao = onFechar,
            onVoltar = onFechar,
            modifier = modifier,
        )
        ContatosPermissaoTela.LIBERADA -> Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
    }
}

/** 07 (trazer clientes) e 07b (bloquear): o aviso em destaque, antes de o Android perguntar. Só "Continuar" pergunta. */
@Composable
internal fun ContatosExplicacaoTela(
    caminho: ContatosCaminho,
    onContinuar: () -> Unit,
    onAgoraNao: () -> Unit,
    onVoltar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val trazer = caminho == ContatosCaminho.TRAZER
    val escolhe = Beneficio(Icons.Outlined.PersonAdd, ContatosTextos.ESCOLHE_TITULO, ContatosTextos.ESCOLHE_TEXTO)
    val bloqueia = Beneficio(Icons.Outlined.Block, ContatosTextos.BLOQUEIE_TITULO, ContatosTextos.BLOQUEIE_TEXTO)
    val guardado = Beneficio(Icons.Outlined.Lock, ContatosTextos.GUARDADO_TITULO, ContatosTextos.GUARDADO_TEXTO)
    // No caminho de bloquear a primeira linha é a do bloqueio; no de trazer, a da escolha.
    val beneficios = if (trazer) listOf(escolhe, bloqueia, guardado) else listOf(bloqueia, escolhe, guardado)
    MoldeDaTela(
        onVoltar = onVoltar,
        aviso = ContatosTextos.AVISO_ANDROID,
        botao = ContatosTextos.CONTINUAR,
        onBotao = onContinuar,
        onAgoraNao = onAgoraNao,
        modifier = modifier,
    ) {
        Titulo(if (trazer) ContatosTextos.TRAZER_TITULO else ContatosTextos.BLOQUEAR_TITULO)
        Subtitulo(if (trazer) ContatosTextos.TRAZER_SUBTITULO else ContatosTextos.BLOQUEAR_SUBTITULO, Modifier.padding(top = 14.dp))
        Column(Modifier.padding(top = 36.dp), verticalArrangement = Arrangement.spacedBy(31.dp)) {
            for (beneficio in beneficios) LinhaDeBeneficio(beneficio)
        }
        Text(
            text = ContatosTextos.DADOS_LIDOS,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 32.dp, bottom = 8.dp).fillMaxWidth(),
        )
    }
}

/** 08: negou uma vez. O Android ainda deixa perguntar: "Tentar de novo" pergunta. */
@Composable
internal fun ContatosNegouTela(
    onTentarDeNovo: () -> Unit,
    onAgoraNao: () -> Unit,
    onVoltar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MoldeDaTela(
        onVoltar = onVoltar,
        aviso = null,
        botao = ContatosTextos.TENTAR_DE_NOVO,
        onBotao = onTentarDeNovo,
        onAgoraNao = onAgoraNao,
        modifier = modifier,
    ) {
        Medalhao(Icons.Outlined.Contacts)
        Titulo(ContatosTextos.NEGOU_TITULO, Modifier.padding(top = 24.dp))
        Subtitulo(ContatosTextos.NEGOU_TEXTO, Modifier.padding(top = 14.dp))
        Subtitulo(ContatosTextos.NEGOU_ALTERNATIVA, Modifier.padding(top = 22.dp))
    }
}

/**
 * 08b: negou de vez. O Android não pergunta mais, então o caminho é pelas configurações do celular, em passos NUMERADOS
 * (a dona segue por números). Não há botão que pergunte: "Abrir configurações" só abre as configurações deste app.
 */
@Composable
internal fun ContatosNegouDeVezTela(
    onAbrirConfiguracoes: () -> Unit,
    onAgoraNao: () -> Unit,
    onVoltar: () -> Unit,
    modifier: Modifier = Modifier,
    configuracoesIndisponiveis: Boolean = false,
) {
    MoldeDaTela(
        onVoltar = onVoltar,
        aviso = null,
        botao = ContatosTextos.ABRIR_CONFIGURACOES,
        onBotao = onAbrirConfiguracoes,
        onAgoraNao = onAgoraNao,
        modifier = modifier,
    ) {
        Medalhao(Icons.Outlined.Settings)
        Titulo(ContatosTextos.DE_VEZ_TITULO, Modifier.padding(top = 24.dp))
        Subtitulo(ContatosTextos.DE_VEZ_INTRO, Modifier.padding(top = 14.dp))
        Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            for ((i, passo) in ContatosTextos.PASSOS.withIndex()) LinhaDePasso(numero = i + 1, texto = passo)
        }
        Surface(
            modifier = Modifier.padding(top = 24.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Check, contentDescription = null, tint = BarberColors.OkText, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(16.dp))
                Text(
                    text = ContatosTextos.DE_VEZ_AO_VOLTAR,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        if (configuracoesIndisponiveis) {
            Text(
                text = ContatosTextos.ERRO_ABRIR_CONFIGURACOES,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 16.dp).fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

private class Beneficio(val icone: ImageVector, val titulo: String, val texto: String)

/**
 * O molde das quatro telas: seta no topo, o conteúdo que rola (com letra grande o texto não cabe), e embaixo, fixos, o aviso,
 * o botão principal e "Agora não". Em tela baixa (< 480 dp, paisagem ou tela dividida) o rodapé rola junto do conteúdo para
 * não esmagar o texto nem cortar os botões.
 */
@Composable
private fun MoldeDaTela(
    onVoltar: () -> Unit,
    aviso: String?,
    botao: String,
    onBotao: () -> Unit,
    onAgoraNao: () -> Unit,
    modifier: Modifier = Modifier,
    conteudo: @Composable ColumnScope.() -> Unit,
) {
    val cores = MaterialTheme.colorScheme
    val telaBaixa = LocalConfiguration.current.screenHeightDp < 480
    val rodape: @Composable (Modifier) -> Unit = { m ->
        Column(m.fillMaxWidth()) {
            if (aviso != null) {
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 16.sp),
                    color = cores.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
            }
            BotaoPrincipal(botao, onBotao)
            BotaoDeTexto(ContatosTextos.AGORA_NAO, onAgoraNao, Modifier.padding(top = 10.dp))
        }
    }
    // safeBottomBarPadding fica na coluna externa (ancorada ao fundo da janela) para permanecer estável quando o rodapé rola junto.
    Column(modifier.fillMaxSize().background(cores.background).statusBarsPadding().ladosLivres().safeBottomBarPadding()) {
        IconButton(onClick = onVoltar, modifier = Modifier.padding(start = 12.dp, top = 12.dp).size(48.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = ContatosTextos.VOLTAR, tint = cores.onSurface)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 12.dp),
        ) {
            conteudo()
            if (telaBaixa) {
                rodape(Modifier.padding(top = 12.dp, bottom = 24.dp))
            }
        }
        if (!telaBaixa) {
            rodape(Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 24.dp))
        }
    }
}

@Composable
private fun Titulo(texto: String, modifier: Modifier = Modifier) {
    val estiloBase = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)
    val densidade = LocalDensity.current
    val medidor = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val larguraPx = constraints.maxWidth
        val estilo = remember(texto, estiloBase, larguraPx, densidade, medidor) {
            estiloSemPartirPalavra(texto, estiloBase, larguraPx, medidor)
        }
        Text(
            text = texto,
            style = estilo,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().semantics { heading() },
        )
    }
}

@Composable
private fun Subtitulo(texto: String, modifier: Modifier = Modifier) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth(),
    )
}

/** O círculo cinza-quente com o ícone, no alto de 08 e 08b. Só enfeita: o título já diz tudo. */
@Composable
private fun Medalhao(icone: ImageVector) {
    val cores = MaterialTheme.colorScheme
    Box(Modifier.size(56.dp).clip(CircleShape).background(cores.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(icone, contentDescription = null, tint = cores.onSurface.copy(alpha = 0.8f), modifier = Modifier.size(28.dp))
    }
}

@Composable
private fun LinhaDeBeneficio(beneficio: Beneficio) {
    val cores = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(cores.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(beneficio.icone, contentDescription = null, tint = cores.onPrimaryContainer, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f).padding(top = 2.dp)) {
            Text(
                text = beneficio.titulo,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium),
                color = cores.onSurface,
            )
            Text(
                text = beneficio.texto,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = cores.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** Um passo numerado do 08b. O número vem antes do texto, na ordem de leitura ("1", "Toque em Abrir configurações"). */
@Composable
private fun LinhaDePasso(numero: Int, texto: String) {
    val cores = MaterialTheme.colorScheme
    val rotulo = numero.toString()
    val estiloNumero = rememberAvatarInitialsStyle(
        iniciais = rotulo,
        estiloBase = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
        diametro = 32.dp,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(cores.primaryContainer), contentAlignment = Alignment.Center) {
            Text(
                text = rotulo,
                style = estiloNumero,
                color = cores.onPrimaryContainer,
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = texto,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
            color = cores.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

/** O botão cheio de cor do app (terracota), 56 dp, na largura toda. */
@Composable
private fun BotaoPrincipal(texto: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val cores = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(cores.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
            color = cores.onPrimary,
            textAlign = TextAlign.Center,
        )
    }
}

/** "Agora não": texto simples, 48 dp de altura, na largura toda. */
@Composable
private fun BotaoDeTexto(texto: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
    }
}
