package com.barberflow.app

import android.content.Context
import android.util.Log
import com.barberflow.app.ui.theme.BarberTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.reconcileRobotExtras
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal inline fun runBootStep(name: String, block: () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Log.w("BarberFlow", "$name failed: ${e.javaClass.simpleName}")
    }
}

internal suspend fun runAppBootSteps(appContext: Context, db: AppDatabase? = null) {
    // Cada etapa roda isolada: uma falha registra só o nome/tipo do erro e nunca impede as demais.
    if (db != null) {
        runBootStep("reconciliarLimpezaPendenteCopia") {
            reconciliarLimpezaPendenteCopia(appContext, db)
        }
        runBootStep("devolverRoboDeManutencaoInterrompida") {
            devolverRoboDeManutencaoInterrompida(appContext, db)
        }
    }
    runBootStep("ActivationRuntime.initialize") {
        // Primeiro uso do processo: lê o código guardado e limpa restos da conta antiga.
        ActivationRuntime.get(appContext).initialize()
    }
    runBootStep("AppStartup.recover") {
        AppStartup.recover(appContext)
    }
    // Abrir o app é o momento certo (primeiro plano) para religar o modo "robô ligado", se a flag deixa e o
    // robô deve rodar, e para garantir o alarme do vigia. Os dois nunca lançam.
    runBootStep("reconcileRobotExtras") {
        reconcileRobotExtras(appContext)
    }
    // Reagenda aviso de clientes sem resposta que ficou pendente no disco (fora da thread principal).
    runBootStep("BlindWindowNotice.retryPending") {
        if (MessagingSettings(appContext).operationalEnabled) {
            BlindWindowNotice(appContext).retryPending()
        } else {
            BlindWindowNotice(appContext).clear()
        }
    }
    // Se o app abriu já na versão avisada (ou superior), limpa a notificação de atualização da bandeja.
    runBootStep("UpdateNotification.clearIfInstalled") {
        UpdateNotification.clearIfInstalled(appContext)
    }
    // Alarme inexato próprio de atualização (independe de robô/ativação).
    runBootStep("UpdateBackgroundCheck.ensureAlarmArmed") {
        UpdateBackgroundCheck.ensureAlarmArmed(appContext)
    }
    // Na versão Play, a sobra do atualizador do APK sai já na abertura: quem ainda está no "Vamos preparar
    // seu salão" não passa pela tela Hoje (medido no emulador: o alarme ficava até sair e voltar).
    runBootStep("UpdateRuntime.clearInheritedUpdaterIfDisabled") {
        UpdateRuntime.clearInheritedUpdaterIfDisabled(appContext)
    }
}

internal fun runAppResumeSteps(appContext: Context) {
    runBootStep("AppStartup.rebindListenerIfDisconnected") {
        AppStartup.rebindListenerIfDisconnected(appContext)
    }
    // O Android pode ter recusado o modo "robô ligado" em segundo plano ou apagado o alarme
    // do vigia enquanto o app ficou aberto na pilha: voltar a ele é o momento de refazer.
    runBootStep("reconcileRobotExtras") {
        reconcileRobotExtras(appContext)
    }
    runBootStep("BlindWindowNotice.retryPending") {
        if (MessagingSettings(appContext).operationalEnabled) {
            BlindWindowNotice(appContext).retryPending()
        } else {
            BlindWindowNotice(appContext).clear()
        }
    }
    runBootStep("UpdateBackgroundCheck.ensureAlarmArmed") {
        UpdateBackgroundCheck.ensureAlarmArmed(appContext)
    }
    runBootStep("UpdateRuntime.ensureStartupTasksStarted") {
        UpdateRuntime.ensureStartupTasksStarted(appContext)
    }
}

/**
 * Sem login: o app abre direto na área de trabalho. A ativação só liga ou desliga o robô do WhatsApp
 * (Instalação › Ativar o aparelho); agenda, clientes e exportação nunca dependem dela.
 */
@Composable
fun AppEntry(
    db: AppDatabase,
    initialDestination: Destination? = null,
    openUpdatesRequest: Int = 0,
    openActivationRequest: Int = 0,
    openTabRequest: Int = 0,
    openTab: MainTab? = null,
    openRoboGuiaRequest: Int = 0,
    openBateriaRequest: Int = 0,
    onInitialStateConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext ?: context
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(appContext, db) {
        withContext(Dispatchers.IO) {
            runAppBootSteps(appContext, db)
            runBootStep("initializeStoreTimezoneIfEmpty") {
                // Aparelho novo sem marca de dano: adota o fuso do celular se o banco ainda estiver vazio.
                if (BancoDanificado.observar(appContext).value == null) {
                    initializeStoreTimezoneIfEmpty(db)
                }
            }
        }
    }
    DisposableEffect(lifecycleOwner, appContext) {
        var pausedSinceAttach = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> pausedSinceAttach = true
                Lifecycle.Event.ON_RESUME -> {
                    if (pausedSinceAttach) {
                        pausedSinceAttach = false
                        scope.launch(Dispatchers.IO) {
                            runAppResumeSteps(appContext)
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val initialNavState = initialDestination?.let { AppNavigationState().navigate(it) }
    BarberTheme {
        OperationalApp(
            db = db,
            initialState = initialNavState,
            openUpdatesRequest = openUpdatesRequest,
            openActivationRequest = openActivationRequest,
            openTabRequest = openTabRequest,
            openTab = openTab,
            openRoboGuiaRequest = openRoboGuiaRequest,
            openBateriaRequest = openBateriaRequest,
            onInitialStateConsumed = onInitialStateConsumed,
        )
    }
}
