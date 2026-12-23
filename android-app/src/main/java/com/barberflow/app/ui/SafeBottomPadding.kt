package com.barberflow.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.onConsumedWindowInsetsChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/**
 * Bottom padding for a bar that sits at the very bottom of its window, so its buttons never end up
 * under the phone's navigation/gesture bar.
 *
 * `navigationBarsPadding()` alone is not enough inside a full-screen `Dialog`: on some phones the dialog
 * window reaches the bottom of the screen but receives a navigation-bar inset of 0, so the buttons were
 * drawn under the gesture bar (seen on the owner's phone on 16/12/2026, not on the emulator). Here the
 * padding is the larger of the window's own inset and how far the bar's bottom edge really goes past the
 * activity's safe area, measured on screen. The bar's bottom edge does not move when the padding grows
 * (it is anchored to the window bottom), so the measurement is stable.
 */
fun Modifier.safeBottomBarPadding(): Modifier = composed {
    val density = LocalDensity.current
    // Desconta o que o pai já consumiu (ex.: imePadding ou Scaffold) para não somar respiro dobrado acima do teclado.
    var consumedInsets by remember { mutableStateOf(WindowInsets(0, 0, 0, 0)) }
    val ownInset = WindowInsets.navigationBars.exclude(consumedInsets).getBottom(density)
    val activity = LocalContext.current.hostActivity()
    var overlap by remember { mutableIntStateOf(0) }
    this
        .onConsumedWindowInsetsChanged { consumedInsets = it }
        .onGloballyPositioned { coordinates ->
            val decor = activity?.window?.decorView ?: return@onGloballyPositioned
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return@onGloballyPositioned
            val hostNav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val decorTop = IntArray(2).also(decor::getLocationOnScreen)[1]
            val measured = bottomOverlapPx(
                barBottomOnScreen = coordinates.localToScreen(Offset(0f, coordinates.size.height.toFloat())).y.roundToInt(),
                hostBottomOnScreen = decorTop + decor.height,
                hostNavigationInset = hostNav,
            )
            if (measured != overlap) overlap = measured
        }
        .padding(bottom = with(density) { maxOf(ownInset, overlap).toDp() })
}

/** How many pixels of the bar's bottom edge fall inside the host's navigation bar area (never negative). */
internal fun bottomOverlapPx(barBottomOnScreen: Int, hostBottomOnScreen: Int, hostNavigationInset: Int): Int =
    (barBottomOnScreen - (hostBottomOnScreen - hostNavigationInset)).coerceIn(0, hostNavigationInset.coerceAtLeast(0))

private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}
