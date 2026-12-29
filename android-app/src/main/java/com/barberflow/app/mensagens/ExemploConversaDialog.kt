package com.barberflow.app.mensagens

import androidx.compose.foundation.layout.IntrinsicSize
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.safeBottomBarPadding
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.instalacao.GuiaButtonShape
import com.barberflow.app.screens.textoParaTalkBackComDatas
import com.barberflow.app.ui.TelaCheiaDialog
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.regex.Pattern

private val WhatsAppHeaderGreen = Color(0xFF075E54)
// #0E7A6D: 5.22:1 sobre #FFFFFF (antes #128C7E: 4.14:1 sobre #FFFFFF), distinto do cabeçalho #075E54.
internal val WhatsAppAvatarBackground = Color(0xFF0E7A6D)
private val WhatsAppHeaderSubtitle = Color(0xFFD7EBE8)
private val WhatsAppChatWallpaper = Color(0xFFECE5DD)
internal val WhatsAppClientBubbleColor = Color.White
private val WhatsAppClientBubbleBorder = Color(0xFFE0D9CE)
internal val WhatsAppBotBubbleColor = Color(0xFFDCF8C6)
private val WhatsAppBotBubbleBorder = Color(0xFFC5E5AD)
private val WhatsAppBubbleTextColor = Color(0xFF111B21)
// #54656F: 5.27:1 sobre #DCF8C6 e 6.06:1 sobre #FFFFFF (antes #667781: 4.04:1 sobre #DCF8C6).
internal val WhatsAppBubbleTimeColor = Color(0xFF54656F)
// #006B9E: 5.08:1 sobre #DCF8C6 e 5.84:1 sobre #FFFFFF (antes #1FA2E3: 2.49:1 sobre #DCF8C6).
internal val WhatsAppReadCheckBlue = Color(0xFF006B9E)
private val WhatsAppNoticePillBackground = Color(0xFFFFF5C4)
private val WhatsAppNoticePillText = Color(0xFF54656F)

private val ClientBubbleShape = RoundedCornerShape(
    topStart = 4.dp,
    topEnd = 14.dp,
    bottomEnd = 14.dp,
    bottomStart = 14.dp,
)

private val BotBubbleShape = RoundedCornerShape(
    topStart = 14.dp,
    topEnd = 4.dp,
    bottomEnd = 14.dp,
    bottomStart = 14.dp,
)

private const val BUBBLE_REVEAL_DELAY_MS = 400L

/**
 * Tela cheia "Exemplo de conversa" no visual do WhatsApp, mostrando um agendamento de ponta a ponta
 * exatamente com os textos e menus numerados do estilo pronto escolhido.
 */
@Composable
internal fun ExemploConversaDialog(
    initialStylePresetId: String,
    busy: Boolean,
    onUseStyle: (StylePresetSelection) -> Unit,
    onDismiss: () -> Unit,
    businessName: String = "",
    pixKey: String = "",
    zone: ZoneId = ZoneId.systemDefault(),
    hoje: LocalDate = LocalDate.now(zone),
) {
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val styleOptions = remember { stylePresetOptions() }
    val normalizedInitial = remember(initialStylePresetId) {
        presetSelectionFor(initialStylePresetId).stylePresetId
    }
    var selectedPresetId by rememberSaveable { mutableStateOf(normalizedInitial) }

    val baloes = remember(storeZoneLoaded, selectedPresetId, hoje, businessName, pixKey, zone) {
        if (!storeZoneLoaded) {
            emptyList()
        } else {
            exemploConversa(
                estilo = selectedPresetId,
                hoje = hoje,
                nomeBarbearia = businessName,
                chavePix = pixKey,
                zone = zone,
            )
        }
    }

    var revealedCount by rememberSaveable { mutableIntStateOf(1) }
    var skippedAnimation by rememberSaveable { mutableStateOf(false) }
    var lastScrolledRevealedCount by rememberSaveable { mutableIntStateOf(0) }
    var laidOutCount by remember { mutableIntStateOf(0) }
    var laidOutPreset by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()
    val visibleBubbles = if (baloes.isEmpty()) {
        emptyList()
    } else {
        baloes.take(revealedCount.coerceIn(1, baloes.size))
    }
    val visibleCount = visibleBubbles.size

    LaunchedEffect(storeZoneLoaded, skippedAnimation, baloes.size) {
        if (!storeZoneLoaded) return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            if (skippedAnimation) {
                revealedCount = baloes.size
                return@withContext
            }
            if (baloes.isEmpty()) return@withContext
            if (revealedCount > baloes.size) {
                revealedCount = baloes.size
            }
            if (lastScrolledRevealedCount > baloes.size) {
                lastScrolledRevealedCount = baloes.size
            }
            while (revealedCount < baloes.size) {
                delay(BUBBLE_REVEAL_DELAY_MS)
                revealedCount += 1
            }
        }
    }

    // Só rola após o Column interno posicionar o novo total e estilo (ScrollNode já atualizou maxValue).
    // Chaves extras cancelam rolagens antigas em troca de estilo/"Mostrar tudo" e reavaliam após onPlaced/maxValue.
    LaunchedEffect(
        storeZoneLoaded,
        revealedCount,
        skippedAnimation,
        selectedPresetId,
        visibleCount,
        laidOutCount,
        laidOutPreset,
        scrollState.maxValue,
    ) {
        if (!storeZoneLoaded || skippedAnimation || visibleCount <= 1) return@LaunchedEffect
        if (visibleCount <= lastScrolledRevealedCount) return@LaunchedEffect
        if (laidOutCount != visibleCount || laidOutPreset != selectedPresetId) return@LaunchedEffect
        // Antes da primeira medida o ScrollState diz Int.MAX_VALUE: ainda não dá para saber até onde rolar.
        if (scrollState.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        scrollState.animateScrollTo(scrollState.maxValue)
        lastScrolledRevealedCount = visibleCount
    }

    val stillAnimating = storeZoneLoaded && !skippedAnimation && revealedCount < baloes.size
    val telaBaixa = LocalConfiguration.current.screenHeightDp < 480
    val painelInferior: @Composable () -> Unit = {
        // Painel inferior: troca de estilo ao vivo + ações
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .ladosLivres()
                    .then(if (telaBaixa) Modifier else Modifier.safeBottomBarPadding()),
            ) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        styleOptions.forEach { option ->
                            val selected = selectedPresetId == option.id
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    selectedPresetId = presetSelectionFor(option.id).stylePresetId
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                                label = {
                                    Text(
                                        text = option.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    labelColor = MaterialTheme.colorScheme.onSurface,
                                    selectedContainerColor = BarberColors.ChipSelected,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondary,
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = MaterialTheme.colorScheme.outline,
                                    selectedBorderColor = BarberColors.ChipSelected,
                                ),
                            )
                        }
                    }

                    val textMeasurer = rememberTextMeasurer()
                    val density = LocalDensity.current
                    val layoutDirection = LocalLayoutDirection.current
                    val buttonTextStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp)
                    val closeTextWidth = remember(buttonTextStyle, density, layoutDirection, textMeasurer) {
                        with(density) {
                            textMeasurer.measure("Fechar", style = buttonTextStyle, maxLines = 1, softWrap = false).size.width.toDp()
                        }
                    }
                    val useTextWidth = remember(buttonTextStyle, density, layoutDirection, textMeasurer) {
                        with(density) {
                            textMeasurer.measure("Usar este estilo", style = buttonTextStyle, maxLines = 1, softWrap = false).size.width.toDp()
                        }
                    }
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        // 24.dp de contentPadding + 3.dp de borda + 5.dp de folga evitam corte lado a lado.
                        val availableForButtons = (maxWidth - 10.dp).coerceAtLeast(0.dp)
                        val closeTextMax = (availableForButtons * 0.36f - 32.dp).coerceAtLeast(0.dp)
                        val useTextMax = (availableForButtons * 0.64f - 32.dp).coerceAtLeast(0.dp)
                        val stackActions = closeTextWidth > closeTextMax || useTextWidth > useTextMax
                        val closeButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = buttonModifier.heightIn(min = 52.dp),
                                shape = GuiaButtonShape,
                                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                            ) {
                                Text(
                                    text = "Fechar",
                                    style = buttonTextStyle,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        val useButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                            Button(
                                enabled = !busy,
                                onClick = { onUseStyle(presetSelectionFor(selectedPresetId)) },
                                modifier = buttonModifier.heightIn(min = 52.dp),
                                shape = GuiaButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                            ) {
                                Text(
                                    text = "Usar este estilo",
                                    style = buttonTextStyle,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        if (stackActions) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                useButton(Modifier.fillMaxWidth())
                                closeButton(Modifier.fillMaxWidth())
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                closeButton(Modifier.weight(0.36f))
                                useButton(Modifier.weight(0.64f))
                            }
                        }
                    }
                }
            }
        }
    }

    // O cabeçalho verde fica por trás da barra de status: ícones claros nela.
    TelaCheiaDialog(
        onDismissRequest = onDismiss,
        iconesEscurosNaBarraDeStatus = false,
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = WhatsAppChatWallpaper,
        ) {
            // safeBottomBarPadding fica na coluna externa quando o painel rola junto, evitando medir borda móvel.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (telaBaixa) Modifier.safeBottomBarPadding() else Modifier),
            ) {
                // Cabeçalho estilo WhatsApp
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = WhatsAppHeaderGreen,
                    shadowElevation = 2.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .ladosLivres()
                            .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Voltar",
                                tint = Color.White,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(WhatsAppAvatarBackground)
                                .clearAndSetSemantics {},
                            contentAlignment = Alignment.Center,
                        ) {
                            val initialsStyle = rememberAvatarInitialsStyle(
                                iniciais = "S",
                                estiloBase = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                                diametro = 40.dp,
                            )
                            Text(
                                text = "S",
                                modifier = Modifier.clearAndSetSemantics {},
                                style = initialsStyle,
                                color = Color.White,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        // Com letra grande "Mostrar tudo" desce em vez de cortar "Seu cliente".
                        AoLadoOuEmbaixo(
                            principal = {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = "Seu cliente",
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontSize = 16.sp,
                                            lineHeight = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = Color.White,
                                        modifier = Modifier.width(IntrinsicSize.Max),
                                    )
                                    Text(
                                        text = "online",
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                        ),
                                        color = WhatsAppHeaderSubtitle,
                                    )
                                }
                            },
                            lateral = {
                                if (stillAnimating) {
                                    TextButton(
                                        onClick = {
                                            skippedAnimation = true
                                            revealedCount = baloes.size
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(
                                            text = "Mostrar tudo",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = Color.White,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            recuoEmbaixo = (-10).dp,
                        )
                    }
                }

                // Conversa sobre o fundo bege clássico do WhatsApp
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(WhatsAppChatWallpaper)
                        .verticalScroll(scrollState),
                ) {
                    key(selectedPresetId) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .ladosLivres()
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                                .onPlaced {
                                    laidOutCount = visibleCount
                                    laidOutPreset = selectedPresetId
                                },
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = WhatsAppNoticePillBackground,
                                    shadowElevation = 0.5.dp,
                                ) {
                                    Text(
                                        text = "Exemplo de conversa",
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = WhatsAppNoticePillText,
                                        modifier = Modifier
                                            .semantics { heading() }
                                            .padding(horizontal = 12.dp, vertical = 5.dp),
                                    )
                                }
                            }

                            if (!storeZoneLoaded) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 24.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Carregando…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = WhatsAppNoticePillText,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                }
                            } else {
                                visibleBubbles.forEach { balao ->
                                    WhatsAppConversationBubble(balao = balao)
                                }
                            }
                        }
                    }
                    if (telaBaixa) {
                        painelInferior()
                    }
                }

                if (!telaBaixa) {
                    painelInferior()
                }
            }
        }
    }
}

private val EXEMPLO_WEEKDAY_ABBR_REGEX = Pattern.compile(
    """\b(seg|ter|qua|qui|sex|s[aá]b|dom)\.[\s\u00A0]+(?=(?:0?[1-9]|[12]\d|3[01])/(?:0?[1-9]|1[0-2])\b)""",
    Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE,
).toRegex()

private fun fullWeekdayPtBr(abbr: String): String? = when (abbr.lowercase(Locale.ROOT)) {
    "seg" -> "segunda-feira"
    "ter" -> "terça-feira"
    "qua" -> "quarta-feira"
    "qui" -> "quinta-feira"
    "sex" -> "sexta-feira"
    "sáb", "sab" -> "sábado"
    "dom" -> "domingo"
    else -> null
}

internal fun textoParaTalkBackExemploConversa(text: String): String {
    val withWeekdays = EXEMPLO_WEEKDAY_ABBR_REGEX.replace(text) { match ->
        val full = fullWeekdayPtBr(match.groupValues[1]) ?: return@replace match.value
        "$full, "
    }
    return textoParaTalkBackComDatas(withWeekdays)
}

@Composable
private fun WhatsAppConversationBubble(balao: BalaoExemplo) {
    val formatted = remember(balao.texto, balao.trechosLiterais) {
        parseWhatsAppMarkdown(balao.texto, balao.trechosLiterais)
    }
    val isBot = balao.doRobo
    val autor = if (isBot) "Robô" else "Cliente"
    val bubbleDescription = remember(autor, formatted.text, balao.hora) {
        "$autor: ${textoParaTalkBackExemploConversa(formatted.text)}, ${balao.hora}"
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (isBot) 44.dp else 0.dp,
                end = if (isBot) 0.dp else 44.dp,
            ),
        contentAlignment = if (isBot) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 76.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = bubbleDescription
                },
            shape = if (isBot) BotBubbleShape else ClientBubbleShape,
            color = if (isBot) WhatsAppBotBubbleColor else WhatsAppClientBubbleColor,
            border = BorderStroke(
                width = 0.5.dp,
                color = if (isBot) WhatsAppBotBubbleBorder else WhatsAppClientBubbleBorder,
            ),
            shadowElevation = 0.5.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                // Todo o conteúdo já está no contentDescription do Surface (com datas verbalizadas);
                // ocultar o texto aqui evita leitura duplicada no TalkBack.
                Text(
                    text = formatted,
                    modifier = Modifier.clearAndSetSemantics {},
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 20.sp,
                    ),
                    color = WhatsAppBubbleTextColor,
                )
                Row(
                    modifier = Modifier.align(Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = balao.hora,
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            lineHeight = 13.sp,
                            letterSpacing = 0.sp,
                        ),
                        color = WhatsAppBubbleTimeColor,
                    )
                    if (isBot) {
                        Text(
                            text = "✓✓",
                            modifier = Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-1).sp,
                            ),
                            color = WhatsAppReadCheckBlue,
                        )
                    }
                }
            }
        }
    }
}
