package com.barberflow.app.instalacao

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

internal const val SAMSUNG_DEVICE_CARE_PACKAGE = "com.samsung.android.lool"
internal const val SAMSUNG_NEVER_SLEEPING_ACTION = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY"
internal const val SAMSUNG_EXTRA_ACTIVITY_TYPE = "activity_type"
internal const val SAMSUNG_ACTIVITY_TYPE_NEVER_SLEEPING = 2

internal const val XIAOMI_SECURITY_CENTER_PACKAGE = "com.miui.securitycenter"
internal const val XIAOMI_AUTOSTART_ACTIVITY = "com.miui.permcenter.autostart.AutoStartManagementActivity"

/** Monta o [Intent] correspondente à tela candidata do passo 2. */
internal fun intentParaTelaPasso2(packageName: String, tela: TelaAjustePasso2): Intent = when (tela) {
    TelaAjustePasso2.AUTOSTART -> Intent().setComponent(
        ComponentName(XIAOMI_SECURITY_CENTER_PACKAGE, XIAOMI_AUTOSTART_ACTIVITY),
    )
    TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER -> Intent(SAMSUNG_NEVER_SLEEPING_ACTION)
        .setPackage(SAMSUNG_DEVICE_CARE_PACKAGE)
        .putExtra(SAMSUNG_EXTRA_ACTIVITY_TYPE, SAMSUNG_ACTIVITY_TYPE_NEVER_SLEEPING)
    TelaAjustePasso2.INFORMACOES_APP, TelaAjustePasso2.NENHUMA -> Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:$packageName"),
    )
}

/**
 * Tenta abrir o melhor ajuste do passo 2 para a [marca] do celular. Não consulta o PackageManager antes: no Android 11+
 * a tela de outro app é invisível sem `<queries>`, e a consulta diria "não existe" mesmo existindo. Abrir direto é
 * permitido; se a tela não existir ou o sistema recusar, [startSettingsActivitySafely] devolve false e cai no plano B
 * (`ACTION_APPLICATION_DETAILS_SETTINGS`).
 */
internal fun abrirAjustePasso2(
    context: Context,
    marca: Marca,
    launcher: (Context, Intent) -> Unit = settingsActivityLauncher,
): TelaAjustePasso2 = escolherTelaPasso2(marca) { tela ->
    startSettingsActivitySafely(context, intentParaTelaPasso2(context.packageName, tela), launcher)
}
