package com.barberflow.app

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
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try {
            withContext(Dispatchers.IO) {
                // Primeiro uso do processo: lê o código guardado e limpa restos da conta antiga.
                ActivationRuntime.get(context).initialize()
                AppStartup.recover(context)
                // Abrir o app é o momento certo (primeiro plano) para religar o modo "robô ligado", se a flag deixa e o
                // robô deve rodar, e para garantir o alarme do vigia. Os dois nunca lançam.
                reconcileRobotExtras(context)
                // Reagenda aviso de clientes sem resposta que ficou pendente no disco (fora da thread principal).
                if (MessagingSettings(context).operationalEnabled) {
                    BlindWindowNotice(context).retryPending()
                }
                // Se o app abriu já na versão avisada (ou superior), limpa a notificação de atualização da bandeja.
                UpdateNotification.clearIfInstalled(context)
                // Alarme inexato próprio de atualização (independe de robô/ativação).
                UpdateBackgroundCheck.ensureAlarmArmed(context)
                // Na versão Play, a sobra do atualizador do APK sai já na abertura: quem ainda está no "Vamos preparar
                // seu salão" não passa pela tela Hoje (medido no emulador: o alarme ficava até sair e voltar).
                UpdateRuntime.clearInheritedUpdaterIfDisabled(context)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* a Instalação mostra o estado da ativação; o app continua abrindo */ }
    }
    LaunchedEffect(db) {
        try {
            withContext(Dispatchers.IO) {
                // Aparelho novo sem marca de dano: adota o fuso do celular se o banco ainda estiver vazio.
                if (BancoDanificado.observar(context.applicationContext ?: context).value == null) {
                    initializeStoreTimezoneIfEmpty(db)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Melhor esforço na partida: nunca atrasa nem derruba a abertura do app.
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        var pausedSinceAttach = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> pausedSinceAttach = true
                Lifecycle.Event.ON_RESUME -> {
                    if (pausedSinceAttach) {
                        pausedSinceAttach = false
                        scope.launch(Dispatchers.IO) {
                            try {
                                AppStartup.rebindListenerIfDisconnected(context)
                                // O Android pode ter recusado o modo "robô ligado" em segundo plano ou apagado o alarme
                                // do vigia enquanto o app ficou aberto na pilha: voltar a ele é o momento de refazer.
                                reconcileRobotExtras(context)
                                if (MessagingSettings(context).operationalEnabled) {
                                    BlindWindowNotice(context).retryPending()
                                }
                                UpdateBackgroundCheck.ensureAlarmArmed(context)
                                UpdateRuntime.ensureStartupTasksStarted(context)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // Melhor esforço ao voltar ao primeiro plano; nunca derruba o app.
                            }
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
        )
    }
}
