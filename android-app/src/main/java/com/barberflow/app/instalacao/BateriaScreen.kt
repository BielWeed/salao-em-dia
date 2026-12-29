package com.barberflow.app.instalacao

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.barberflow.app.BuildConfig
import com.barberflow.app.messaging.BatteryReminder
import com.barberflow.app.ui.LocalFeedbackBottomReserve
import com.barberflow.app.ui.safeBottomBarPadding
import com.barberflow.app.ui.tryAcquireTapWindow
import java.util.concurrent.atomic.AtomicLong

private val IllustrationStripBackground = Color(0xFFEFE6EA)
private val IllustrationSideBackground = Color(0xFFE8DCE1)
private val IllustrationSideBorder = Color(0xFFD4C5CB)
private val IllustrationLineMuted = Color(0xFFCFC0C6)

/** Gancho mínimo para testes simularem o fabricante do aparelho sem alterar `Build.MANUFACTURER`. */
@Volatile
internal var bateriaManufacturerProvider: () -> String = { Build.MANUFACTURER.orEmpty() }

/** Gancho mínimo para testes simularem a ausência de pedido direto de isenção de bateria (distribuição Play). */
@Volatile
internal var directBatteryExemptionEnabled: () -> Boolean = { BuildConfig.DIRECT_BATTERY_EXEMPTION }

/**
 * Tela "Deixar o robô sempre ligado" (desenhos 08 e 08b aprovados):
 * passo a passo de 3 etapas para evitar que o Android pare o robô com a tela apagada.
 */
@Composable
fun BateriaScreen(
    onBack: () -> Unit,
    etapasPendentes: List<EtapaInstalacao>? = emptyList(),
    onProximo: ((EtapaInstalacao) -> Unit)? = null,
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = remember(context) {
        (context.applicationContext ?: context).getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE)
    }

    val manufacturer = remember { bateriaManufacturerProvider() }
    val marca = remember(manufacturer) { marcaDe(manufacturer) }
    val nomeMarca = remember(manufacturer) { nomeDaMarca(manufacturer) }

    var bateriaLivre by remember { mutableStateOf(lerBateriaLivre(context)) }
    var passo2Feito by remember { mutableStateOf(prefs.getBoolean(KEY_PASSO2_FEITO, false)) }
    var passo3Feito by remember { mutableStateOf(prefs.getBoolean(KEY_PASSO3_FEITO, false)) }
    var aguardandoVoltaPasso2 by rememberSaveable { mutableStateOf(false) }
    var podeConfirmarPasso2 by rememberSaveable { mutableStateOf(false) }
    var telaAbertaPasso2Name by rememberSaveable { mutableStateOf<String?>(null) }
    var erroPasso1 by rememberSaveable { mutableStateOf<String?>(null) }
    var erroPasso2 by rememberSaveable { mutableStateOf<String?>(null) }
    val liberarTapGuard = remember { AtomicLong(-1L) }
    val abrirAjusteTapGuard = remember { AtomicLong(-1L) }
    val abrirDeNovoTapGuard = remember { AtomicLong(-1L) }

    val telaAbertaPasso2 = telaAbertaPasso2Name?.let { name ->
        runCatching { TelaAjustePasso2.valueOf(name) }.getOrNull()
    }
    val (tituloPasso2, explicacaoPasso2) = remember(marca, telaAbertaPasso2) {
        textosDoPasso2(marca, telaAbertaPasso2)
    }

    fun lerEstadoPasso2(): EstadoPasso2 = EstadoPasso2(
        aguardandoVolta = aguardandoVoltaPasso2,
        podeConfirmar = podeConfirmarPasso2,
        telaAberta = telaAbertaPasso2Name?.let { name ->
            runCatching { TelaAjustePasso2.valueOf(name) }.getOrNull()
        },
        erro = erroPasso2,
    )

    fun aplicarEstadoPasso2(novo: EstadoPasso2) {
        aguardandoVoltaPasso2 = novo.aguardandoVolta
        podeConfirmarPasso2 = novo.podeConfirmar
        telaAbertaPasso2Name = novo.telaAberta?.name
        erroPasso2 = novo.erro
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val livre = lerBateriaLivre(context)
                bateriaLivre = livre
                if (livre == true) {
                    erroPasso1 = null
                    BatteryReminder.cancel(context)
                }
                aplicarEstadoPasso2(aoVoltarNoPasso2(lerEstadoPasso2()))
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val estado = EstadoGuia(
        bateriaLivre = bateriaLivre,
        passo2 = passo2Feito,
        passo3 = passo3Feito,
    )
    val atual = passoAtual(estado)
    val tudoFeito = atual == null
    val mostrarBotaoFinal = tudoFeito && etapasPendentes != null
    val density = LocalDensity.current
    val reservaDoPe = LocalFeedbackBottomReserve.current
    var footerHeightPx by remember { mutableIntStateOf(0) }
    // Com rodapé fixo, desconta 8.dp porque o host já soma 16.dp em bottom: o banner fica 8.dp acima do topo.
    val reservaAgora = if (mostrarBotaoFinal && footerHeightPx > 0) {
        (with(density) { footerHeightPx.toDp() } - 8.dp).coerceAtLeast(0.dp)
    } else {
        0.dp
    }
    SideEffect { reservaDoPe?.value = reservaAgora }
    DisposableEffect(reservaDoPe) { onDispose { reservaDoPe?.value = 0.dp } }
    val estadoPasso1 = visualStateOf(step = 1, done = estado.bateriaLivre == true, current = atual)
    val estadoPasso2 = visualStateOf(step = 2, done = estado.passo2, current = atual)
    val estadoPasso3 = visualStateOf(step = 3, done = estado.passo3, current = atual)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            GuiaBackRow(onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            ) {
                Text(
                    text = "Deixar o robô\nsempre ligado",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "3 passos rápidos. Leva 1 minuto.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(16.dp))
                GuiaProgressHeader(
                    states = listOf(estadoPasso1, estadoPasso2, estadoPasso3),
                    currentStep = atual,
                )

                Spacer(Modifier.height(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (tudoFeito) {
                        GuiaAllDoneBannerCard(
                            title = "Tudo certo.",
                            body = "O robô fica ligado mesmo\ncom a tela apagada.",
                        )
                    }

                    GuiaStepCard(
                        number = 1,
                        title = "Liberar a bateria",
                        explanation = bateriaPasso1Explicacao(),
                        state = estadoPasso1,
                        errorMessage = if (atual == 1) erroPasso1 else null,
                        actionContent = {
                            GuiaPrimaryStepButton(
                                label = "Liberar",
                                onClick = {
                                    if (tryAcquireTapWindow(liberarTapGuard, SystemClock.elapsedRealtime())) {
                                        val abriu = abrirLiberacaoBateria(context)
                                        erroPasso1 = if (abriu) null else ERRO_ABRIR_AJUSTE_BATERIA
                                    }
                                },
                            )
                        },
                    )

                    GuiaStepCard(
                        number = 2,
                        title = tituloPasso2,
                        explanation = explicacaoPasso2,
                        state = estadoPasso2,
                        errorMessage = if (atual == 2) erroPasso2 else null,
                        actionContent = {
                            if (podeConfirmarPasso2) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    GuiaPrimaryStepButton(
                                        label = "Já fiz",
                                        onClick = {
                                            prefs.edit().putBoolean(KEY_PASSO2_FEITO, true).apply()
                                            passo2Feito = true
                                            erroPasso2 = null
                                        },
                                    )
                                    TextButton(
                                        onClick = {
                                            if (tryAcquireTapWindow(abrirDeNovoTapGuard, SystemClock.elapsedRealtime())) {
                                                val resultado = abrirAjustePasso2(context, marca)
                                                aplicarEstadoPasso2(aoTentarAbrirPasso2(lerEstadoPasso2(), resultado))
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text(
                                            text = "Abrir de novo",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            } else {
                                GuiaPrimaryStepButton(
                                    label = "Abrir ajuste",
                                    onClick = {
                                        if (tryAcquireTapWindow(abrirAjusteTapGuard, SystemClock.elapsedRealtime())) {
                                            val resultado = abrirAjustePasso2(context, marca)
                                            aplicarEstadoPasso2(aoTentarAbrirPasso2(lerEstadoPasso2(), resultado))
                                        }
                                    },
                                )
                            }
                        },
                    )

                    GuiaStepCard(
                        number = 3,
                        title = "Travar na tela de recentes",
                        explanation = "Abra os apps recentes, segure o Salão em Dia e toque no cadeado.",
                        state = estadoPasso3,
                        errorMessage = null,
                        illustration = { highlighted ->
                            RecentesLockIllustration(highlighted = highlighted)
                        },
                        actionContent = {
                            GuiaPrimaryStepButton(
                                label = "Já fiz",
                                onClick = {
                                    prefs.edit().putBoolean(KEY_PASSO3_FEITO, true).apply()
                                    passo3Feito = true
                                    erroPasso2 = null
                                },
                            )
                        },
                    )
                }

                if (!mostrarBotaoFinal) {
                    Spacer(Modifier.height(24.dp))
                    if (!tudoFeito) {
                        DeviceBrandChip(brandName = nomeMarca)
                        Spacer(Modifier.height(24.dp))
                    }
                    Spacer(Modifier.navigationBarsPadding())
                } else {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }

        if (tudoFeito && etapasPendentes != null) {
            val proxima = if (onProximo != null) proximaEtapa(etapasPendentes, atual = EtapaInstalacao.BATERIA) else null
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { footerHeightPx = it.height }
                    .safeBottomBarPadding()
                    .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 24.dp),
            ) {
                GuiaPrimaryStepButton(
                    label = rotuloBotaoFinal(proxima),
                    onClick = {
                        if (proxima != null && onProximo != null) {
                            onProximo(proxima)
                        } else {
                            onBack()
                        }
                    },
                )
            }
        }
    }
}

/** Mini-ilustração da tela de apps recentes com o selo de cadeado no canto superior direito do cartão central. */
@Composable
private fun RecentesLockIllustration(highlighted: Boolean) {
    val centerBorderColor = if (highlighted) MaterialTheme.colorScheme.primary else GuiaFutureCircleBorder
    val centerBorderWidth = if (highlighted) 1.5.dp else 1.dp
    val centerBackground = if (highlighted) MaterialTheme.colorScheme.surface else GuiaCardFutureBackground
    val circleBorderColor = if (highlighted) MaterialTheme.colorScheme.primary else GuiaFutureCircleBorder
    val sealIconTint = if (highlighted) MaterialTheme.colorScheme.primary else GuiaFutureTitleColor

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(80.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(IllustrationStripBackground),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SideRecentCard()

            Box(contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .size(width = 52.dp, height = 58.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(centerBackground)
                        .border(centerBorderWidth, centerBorderColor, RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 9.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .border(1.2.dp, circleBorderColor, CircleShape),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(IllustrationLineMuted),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.78f)
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(IllustrationLineMuted),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.56f)
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(IllustrationLineMuted),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 8.dp, y = (-7).dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(centerBackground)
                        .border(centerBorderWidth, centerBorderColor, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = sealIconTint,
                    )
                }
            }

            SideRecentCard()
        }
    }
}

@Composable
private fun SideRecentCard() {
    Box(
        modifier = Modifier
            .size(width = 44.dp, height = 42.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(IllustrationSideBackground)
            .border(1.dp, IllustrationSideBorder, RoundedCornerShape(8.dp)),
    )
}

@Composable
private fun DeviceBrandChip(brandName: String) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhoneAndroid,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Seu celular: $brandName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun lerBateriaLivre(context: Context): Boolean? = try {
    context.getSystemService(PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(context.packageName)
} catch (_: Exception) {
    null
}

/** Passo 1: com o pedido direto o Android pergunta "Permitir"; sem ele (versão Play) abre a lista geral. */
internal fun bateriaPasso1Explicacao(directExemption: Boolean = directBatteryExemptionEnabled()): String =
    if (directExemption) "Toque e responda Permitir." else "Na lista, escolha Salão em Dia e marque Não otimizar."

@SuppressLint("BatteryLife")
internal fun intentsLiberacaoBateria(
    packageName: String,
    directExemption: Boolean = directBatteryExemptionEnabled(),
): List<Intent> {
    val packageUri = Uri.parse("package:$packageName")
    return buildList(3) {
        if (directExemption) {
            add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri))
        }
        add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
    }
}

private fun abrirLiberacaoBateria(context: Context): Boolean =
    tryStartAny(
        context = context,
        intents = intentsLiberacaoBateria(context.packageName),
    )

private fun tryStartAny(context: Context, intents: List<Intent>): Boolean =
    intents.any { startSettingsActivitySafely(context, it) }
