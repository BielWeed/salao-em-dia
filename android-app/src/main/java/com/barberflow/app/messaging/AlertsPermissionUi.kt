package com.barberflow.app.messaging

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.barberflow.app.ui.tryAcquireTapWindow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A Activity por trás do contexto do Compose (que pode vir embrulhado), ou `null`. */
private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * O que um toque da dona deve fazer agora para religar os avisos: abrir a janela de permissão, abrir a configuração
 * de notificações do app, ou nada. Lê o estado de verdade no momento do toque (a dona pode ter mexido nas configurações).
 */
internal fun currentAlertsAction(context: Context, alertsEnabled: Boolean): AlertsAction {
    val sdk = Build.VERSION.SDK_INT
    val granted = sdk < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val rationale = sdk >= Build.VERSION_CODES.TIRAMISU && !granted &&
        (context.findActivity()?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.POST_NOTIFICATIONS) } ?: false)
    return alertsActionFor(sdk, alertsEnabled, granted, RobotWatchState(context).permissionRequests, rationale)
}

/**
 * Abre a tela "Notificações" deste app nas configurações do celular, caindo para "Informações do app" se a tela direta
 * não existir ou for bloqueada. `false` se nenhuma das duas telas abrir.
 */
internal fun openAppNotificationSettings(context: Context): Boolean {
    val packageName = context.packageName
    val intents = listOf(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    for (intent in intents) {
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

/**
 * Pede a permissão de notificação pela janela do Android, contando o pedido (o Android só pergunta duas vezes).
 * O resultado ([onAnswered]) chega depois, seja qual for a resposta da dona.
 * Se o sistema falhar ao abrir o diálogo ([ActivityNotFoundException] ou [SecurityException]), não conta o pedido,
 * aciona [onLaunchFailed] e retorna `false`.
 */
@Composable
internal fun rememberAskAlertsPermission(
    onLaunchFailed: () -> Unit = {},
    onAnswered: () -> Unit = {},
): () -> Boolean {
    val context = LocalContext.current
    val currentOnAnswered by rememberUpdatedState(onAnswered)
    val currentOnLaunchFailed by rememberUpdatedState(onLaunchFailed)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { currentOnAnswered() }
    return remember(context, launcher) {
        {
            val launched = try {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (launched) {
                RobotWatchState(context).let { it.permissionRequests = it.permissionRequests + 1 }
                true
            } else {
                currentOnLaunchFailed()
                false
            }
        }
    }
}

/** Costura de teste para simular indisponibilidade da tela de notificações nos ajustes do aparelho. */
@Volatile
internal var notificationSettingsOpener: (Context) -> Boolean = ::openAppNotificationSettings

/** O botão "Ligar avisos": pergunta se o Android ainda deixa, senão abre a configuração do app. Nunca insiste sozinho. */
@Composable
internal fun rememberEnableAlerts(
    onOpenSettingsFailed: () -> Unit = {},
    onAnswered: () -> Unit = {},
    onTapAccepted: () -> Unit = {},
): () -> Unit {
    val context = LocalContext.current
    val currentOnAnswered by rememberUpdatedState(onAnswered)
    val currentOnOpenSettingsFailed by rememberUpdatedState(onOpenSettingsFailed)
    val currentOnTapAccepted by rememberUpdatedState(onTapAccepted)
    val tapGuard = remember { AtomicLong(-1L) }
    val askInFlight = remember { AtomicBoolean(false) }
    val ask = rememberAskAlertsPermission(
        onLaunchFailed = {
            askInFlight.set(false)
            if (!notificationSettingsOpener(context)) {
                currentOnOpenSettingsFailed()
            }
        },
        onAnswered = {
            askInFlight.set(false)
            currentOnAnswered()
        },
    )
    return remember(context, ask) {
        onTap@{
            if (askInFlight.get()) return@onTap
            if (!tryAcquireTapWindow(tapGuard, SystemClock.elapsedRealtime())) return@onTap
            currentOnTapAccepted()
            when (currentAlertsAction(context, alertsEnabled = false)) {
                AlertsAction.ASK -> {
                    askInFlight.set(true)
                    try {
                        ask()
                    } catch (t: Throwable) {
                        askInFlight.set(false)
                        throw t
                    }
                }
                AlertsAction.OPEN_SETTINGS -> if (!notificationSettingsOpener(context)) {
                    currentOnOpenSettingsFailed()
                }
                AlertsAction.NONE -> Unit
            }
        }
    }
}
