package com.barberflow.app.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import java.util.concurrent.atomic.AtomicLong

internal const val ESPERA_MUDANCA_LUGAR_MS = 500L
internal const val DOUBLE_TAP_GUARD_MS = 800L

/**
 * Guarda leve contra duplo-toque rápido usando um relógio monotônico em ms.
 * O estado inicial `< 0L` garante que o primeiro toque sempre passe mesmo quando
 * o relógio começa em `0L` (ex.: Robolectric).
 */
internal fun tryAcquireTapWindow(
    lastTapMs: AtomicLong,
    nowMs: Long,
    windowMs: Long = DOUBLE_TAP_GUARD_MS,
): Boolean {
    while (true) {
        val prev = lastTapMs.get()
        if (prev >= 0L && nowMs >= prev && nowMs - prev < windowMs) return false
        if (lastTapMs.compareAndSet(prev, nowMs)) return true
    }
}

/**
 * Evita que o segundo toque de um toque duplo acerte a linha que acabou de subir para o lugar da anterior.
 * A primeira composição não bloqueia (abrir a tela e tocar na hora segue valendo); quando o índice da mesma
 * linha muda depois disso, toques ficam ignorados por [esperaMs] ms.
 *
 * Serve também para a janela que some e deixa a lista sob o dedo: 1 com a janela aberta, 0 sem ela.
 */
internal class LugarDaLinha(
    indiceInicial: Int,
    private val agoraMs: () -> Long = SystemClock::uptimeMillis,
    private val esperaMs: Long = ESPERA_MUDANCA_LUGAR_MS,
) {
    private var indiceAtual: Int = indiceInicial
    private var mudouEmMs: Long? = null

    fun atualizar(indice: Int) {
        if (indice != indiceAtual) {
            indiceAtual = indice
            mudouEmMs = agoraMs()
        }
    }

    fun podeTocar(): Boolean {
        val mudou = mudouEmMs ?: return true
        return agoraMs() - mudou >= esperaMs
    }

    fun aoTocar(acao: () -> Unit) {
        if (podeTocar()) acao()
    }
}

@Composable
internal fun rememberLugarDaLinha(
    indice: Int,
    chave: Any? = Unit,
    agoraMs: () -> Long = SystemClock::uptimeMillis,
): LugarDaLinha {
    val lugar = remember(chave) { LugarDaLinha(indice, agoraMs) }
    SideEffect { lugar.atualizar(indice) }
    return lugar
}
