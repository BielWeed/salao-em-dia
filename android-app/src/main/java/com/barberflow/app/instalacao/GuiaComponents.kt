package com.barberflow.app.instalacao

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.theme.BarberColors

internal val GuiaProgressFutureColor = Color(0xFFDDD0D5)
internal val GuiaCardDoneBackground = Color(0xFFFCFAFA)
internal val GuiaCardFutureBackground = Color(0xFFF5EEF0)
internal val GuiaFutureCircleBorder = Color(0xFF8F8088)
internal val GuiaFutureTitleColor = Color(0xFF63555C)
internal val GuiaFutureBodyColor = Color(0xFF72636B)
internal val GuiaAllDoneBannerBackground = Color(0xFFE8F3EC)
internal val GuiaAllDoneBannerBorder = Color(0xFFCFE6D8)
internal val GuiaAllDoneBannerBody = Color(0xFF2D4A3A)

internal val GuiaCardShape = RoundedCornerShape(16.dp)
internal val GuiaButtonShape = RoundedCornerShape(16.dp)

internal fun visualStateOf(step: Int, done: Boolean, current: Int?): EstadoPasso = when {
    done -> EstadoPasso.FEITO
    current == step -> EstadoPasso.ATUAL
    else -> EstadoPasso.FUTURO
}

@Composable
internal fun GuiaBackRow(onBack: () -> Unit) {
    // Mesmo offset do SubHeader (ui/shell/ScreenParts.kt): start = 12.dp + 12.dp internos do IconButton (48.dp) = 24.dp.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 24.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Voltar",
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun GuiaProgressHeader(
    states: List<EstadoPasso>,
    currentStep: Int?,
) {
    val total = states.size
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            states.forEach { state ->
                val dashColor = when (state) {
                    EstadoPasso.FEITO -> BarberColors.Ok
                    EstadoPasso.ATUAL -> MaterialTheme.colorScheme.primary
                    EstadoPasso.FUTURO -> GuiaProgressFutureColor
                }
                Box(
                    modifier = Modifier
                        .size(width = 28.dp, height = 4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(dashColor),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = if (currentStep == null) "$total de $total feitos" else "Passo $currentStep de $total",
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = if (currentStep == null) BarberColors.OkText else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun GuiaAllDoneBannerCard(
    title: String,
    body: String? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = GuiaAllDoneBannerBackground,
        border = BorderStroke(1.dp, GuiaAllDoneBannerBorder),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = if (body != null) Alignment.Top else Alignment.CenterVertically,
        ) {
            GuiaDoneCheckBadge()
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = BarberColors.OkText,
                )
                if (body != null) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = GuiaAllDoneBannerBody,
                    )
                }
            }
        }
    }
}

@Composable
internal fun GuiaStepCard(
    number: Int,
    title: String,
    explanation: String,
    state: EstadoPasso,
    errorMessage: String?,
    illustration: (@Composable (highlighted: Boolean) -> Unit)? = null,
    actionContent: @Composable () -> Unit,
) {
    when (state) {
        EstadoPasso.FEITO -> {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = "Feito" },
                shape = GuiaCardShape,
                color = GuiaCardDoneBackground,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GuiaDoneCheckBadge()
                    Spacer(Modifier.width(12.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = title,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "Feito",
                            style = MaterialTheme.typography.bodySmall,
                            color = BarberColors.OkText,
                        )
                    }
                }
            }
        }

        EstadoPasso.ATUAL -> {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = "Passo atual" },
                shape = GuiaCardShape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = number.toString(),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(top = 3.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = title,
                                fontSize = 17.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = explanation,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (illustration != null) {
                        illustration(true)
                    }
                    if (!errorMessage.isNullOrBlank()) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    actionContent()
                }
            }
        }

        EstadoPasso.FUTURO -> {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { stateDescription = "Próximo passo" },
                shape = GuiaCardShape,
                color = GuiaCardFutureBackground,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .border(1.5.dp, GuiaFutureCircleBorder, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = number.toString(),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = GuiaFutureTitleColor,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(top = 3.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = title,
                                fontSize = 16.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.Medium,
                                color = GuiaFutureTitleColor,
                            )
                            Text(
                                text = explanation,
                                style = MaterialTheme.typography.bodyMedium,
                                color = GuiaFutureBodyColor,
                            )
                        }
                    }
                    if (illustration != null) {
                        illustration(false)
                    }
                }
            }
        }
    }
}

@Composable
internal fun GuiaDoneCheckBadge() {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(BarberColors.Ok),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onTertiary,
        )
    }
}

@Composable
internal fun GuiaPrimaryStepButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        shape = GuiaButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
    }
}

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
