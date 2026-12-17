package com.barberflow.app.instalacao

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private val IllustrationStripBackground = Color(0xFFECE8E2)
private val IllustrationSideBackground = Color(0xFFE6E1D9)
private val IllustrationSideBorder = Color(0xFFD5CFC5)
private val IllustrationLineMuted = Color(0xFFD0C9BE)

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

    val manufacturer = remember { Build.MANUFACTURER.orEmpty() }
    val marca = remember(manufacturer) { marcaDe(manufacturer) }
    val nomeMarca = remember(manufacturer) { nomeDaMarca(manufacturer) }
    val (tituloPasso2, explicacaoPasso2) = remember(marca) { textosDoPasso2(marca) }

    var bateriaLivre by remember { mutableStateOf(lerBateriaLivre(context)) }
    var passo2Feito by remember { mutableStateOf(prefs.getBoolean(KEY_PASSO2_FEITO, false)) }
    var passo3Feito by remember { mutableStateOf(prefs.getBoolean(KEY_PASSO3_FEITO, false)) }
    var aguardandoVoltaPasso2 by rememberSaveable { mutableStateOf(false) }
    var voltouDoAjustePasso2 by rememberSaveable { mutableStateOf(false) }
    var erroAbrirAjuste by rememberSaveable { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val livre = lerBateriaLivre(context)
                bateriaLivre = livre
                if (livre == true && !aguardandoVoltaPasso2) {
                    erroAbrirAjuste = null
                }
                if (aguardandoVoltaPasso2) {
                    voltouDoAjustePasso2 = true
                    aguardandoVoltaPasso2 = false
                    erroAbrirAjuste = null
                }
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
                        explanation = "Toque e responda Permitir.",
                        state = estadoPasso1,
                        errorMessage = if (atual == 1) erroAbrirAjuste else null,
                        actionContent = {
                            GuiaPrimaryStepButton(
                                label = "Liberar",
                                onClick = {
                                    val abriu = abrirLiberacaoBateria(context)
                                    erroAbrirAjuste = if (abriu) {
                                        null
                                    } else {
                                        "Não foi possível abrir o ajuste. Abra Configurações › Apps › Salão em Dia."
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
                        errorMessage = if (atual == 2) erroAbrirAjuste else null,
                        actionContent = {
                            if (voltouDoAjustePasso2) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    GuiaPrimaryStepButton(
                                        label = "Já fiz",
                                        onClick = {
                                            prefs.edit().putBoolean(KEY_PASSO2_FEITO, true).apply()
                                            passo2Feito = true
                                            erroAbrirAjuste = null
                                        },
                                    )
                                    TextButton(
                                        onClick = {
                                            val abriu = abrirAjustePasso2(context, marca)
                                            erroAbrirAjuste = if (abriu) {
                                                null
                                            } else {
                                                "Não foi possível abrir o ajuste. Abra Configurações › Apps › Salão em Dia."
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
                                        val abriu = abrirAjustePasso2(context, marca)
                                        aguardandoVoltaPasso2 = abriu
                                        erroAbrirAjuste = if (abriu) {
                                            null
                                        } else {
                                            "Não foi possível abrir o ajuste. Abra Configurações › Apps › Salão em Dia."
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
                                    erroAbrirAjuste = null
                                },
                            )
                        },
                    )
                }

                val mostrarBotaoFinal = tudoFeito && etapasPendentes != null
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
                    .navigationBarsPadding()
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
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

@SuppressLint("BatteryLife")
private fun abrirLiberacaoBateria(context: Context): Boolean {
    val packageUri = Uri.parse("package:${context.packageName}")
    return tryStartAny(
        context = context,
        intents = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        ),
    )
}

private fun abrirAjustePasso2(context: Context, marca: Marca): Boolean {
    val appDetails = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )
    val intents = when (marca) {
        Marca.XIAOMI -> listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            ),
            appDetails,
        )
        Marca.SAMSUNG, Marca.OUTRA -> listOf(appDetails)
    }
    return tryStartAny(context = context, intents = intents)
}

private fun tryStartAny(context: Context, intents: List<Intent>): Boolean {
    val needsNewTask = context.findActivity() == null
    for (intent in intents) {
        if (needsNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // tenta o próximo
        } catch (_: SecurityException) {
            // tenta o próximo
        }
    }
    return false
}
