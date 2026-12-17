package com.barberflow.app.messaging

import android.os.Build

/** O que fazer quando a dona toca em "Ligar avisos" (ou em "Ligar o robô agora" sem a permissão de notificações). */
internal enum class AlertsAction {
    /** Os avisos já funcionam: nada a pedir. */
    NONE,

    /** O Android ainda mostra a janela de permissão: pedir por ela. */
    ASK,

    /** Só resta a configuração de notificações do app no celular. */
    OPEN_SETTINGS,
}

/**
 * Decide como religar os avisos sem insistir. Android 13+ só pergunta duas vezes: depois do segundo "não" a janela
 * nem aparece mais e pedir de novo seria um toque que não faz nada.
 *
 * @param previousRequests quantas vezes ESTE app já abriu a janela de permissão (guardado em preferências).
 * @param shouldShowRationale `shouldShowRequestPermissionRationale`: `true` depois de um "não" que ainda deixa perguntar de novo.
 */
internal fun alertsActionFor(
    sdkInt: Int,
    alertsEnabled: Boolean,
    permissionGranted: Boolean,
    previousRequests: Int,
    shouldShowRationale: Boolean,
): AlertsAction = when {
    alertsEnabled -> AlertsAction.NONE
    // Antes do Android 13 não existe janela de permissão: se os avisos estão desligados, foi nas configurações.
    sdkInt < Build.VERSION_CODES.TIRAMISU -> AlertsAction.OPEN_SETTINGS
    // Permissão dada mas notificações bloqueadas (app ou canal): a janela não ajuda.
    permissionGranted -> AlertsAction.OPEN_SETTINGS
    previousRequests <= 0 -> AlertsAction.ASK
    shouldShowRationale -> AlertsAction.ASK
    else -> AlertsAction.OPEN_SETTINGS
}
