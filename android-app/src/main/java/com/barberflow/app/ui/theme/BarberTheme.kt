package com.barberflow.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Tons do desenho aprovado (Salão em Dia) que o `ColorScheme` do Material não tem lugar para guardar.
 * Os demais tons (fundo, cartão, texto, destaque...) moram em [BarberColorScheme].
 */
object BarberColors {
    /** Cartão escuro do resumo do dia. */
    val DarkCard = Color(0xFF2A1E26)
    /** Rótulos pequenos sobre o cartão escuro. */
    val DarkCardLabel = Color(0xFFC9B8C1)
    /** Barra de progresso sobre o cartão escuro. */
    val DarkCardBar = Color(0xFFE07A9A)
    /** "Ok" / confirmado: ícone e fundo. */
    val Ok = Color(0xFF2E8B57)
    /** "Ok" quando é texto (contraste maior). */
    val OkText = Color(0xFF1E6B47)
    /** Chip selecionado: fundo (texto branco). */
    val ChipSelected = Color(0xFF2A1E26)
    /** "Esperando atendimento": fundo do cartão (âmbar claro, do desenho aprovado 18/12). */
    val WaitingCard = Color(0xFFFFF4E5)
    /** "Esperando atendimento": borda do cartão. */
    val WaitingBorder = Color(0xFFBD770D)
    /** "Esperando atendimento": título (marrom do tema). */
    val WaitingTitle = Color(0xFF7A3416)
    /** "Esperando atendimento": texto de ajuda sobre o fundo âmbar (contraste ~8:1). */
    val WaitingHelp = Color(0xFF5A4A3A)
    /** "Esperando atendimento": fundo do avatar. */
    val WaitingAvatar = Color(0xFFFFE2B8)
    /** "Robô parado — esperando atendimento": bolinha da lista. */
    val WaitingDot = Color(0xFFB26A00)
    /** Mesma cor quando é texto sobre branco (contraste ~5:1; o do desenho, #B26A00, dá ~4,2:1). */
    val WaitingText = Color(0xFFA35F00)
}

internal val BarberColorScheme = lightColorScheme(
    primary = Color(0xFFA23B5F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF8E6EC),
    onPrimaryContainer = Color(0xFF6E2440),
    secondary = Color(0xFF2A1E26),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF8E6EC),
    onSecondaryContainer = Color(0xFF6E2440),
    tertiary = BarberColors.OkText,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDFF0E6),
    onTertiaryContainer = BarberColors.OkText,
    background = Color(0xFFFAF6F4),
    onBackground = Color(0xFF1E1A1C),
    surface = Color.White,
    onSurface = Color(0xFF1E1A1C),
    surfaceVariant = Color(0xFFF2EAED),
    onSurfaceVariant = Color(0xFF6E6168),
    surfaceTint = Color(0xFFA23B5F),
    // outline = contorno de campo/botão (precisa de contraste ≥3:1); outlineVariant = borda de cartão do desenho.
    outline = Color(0xFF8F8088),
    outlineVariant = Color(0xFFEDE4E7),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    // Sem isto os cartões, a barra inferior, menus e diálogos saem no lilás padrão do Material.
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color.White,
)

private val Base = Typography()

/** Roboto (padrão do aparelho). Título 28, seção 18, nome 16, secundário 13, rótulo 11-12 em caixa alta. */
internal val BarberTypography = Typography(
    displayLarge = Base.displayLarge.copy(fontSize = 56.sp, lineHeight = 60.sp, fontWeight = FontWeight.Bold),
    displayMedium = Base.displayMedium.copy(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold),
    headlineMedium = Base.headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold),
    headlineSmall = Base.headlineSmall.copy(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold),
    titleLarge = Base.titleLarge.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold),
    titleMedium = Base.titleMedium.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    bodyLarge = Base.bodyLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = Base.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = Base.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
    labelLarge = Base.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    labelMedium = Base.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.2.sp),
    labelSmall = Base.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.2.sp),
)

/** Cantos 16 (cartão), 12 (horário), pílula total fica por conta de cada componente. */
internal val BarberShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun BarberTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = BarberColorScheme, typography = BarberTypography, shapes = BarberShapes, content = content)
}
