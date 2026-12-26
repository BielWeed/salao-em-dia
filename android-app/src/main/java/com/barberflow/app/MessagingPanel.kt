package com.barberflow.app

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts

@Composable
fun MessagingPanel() {
    val context = LocalContext.current
    val settings = remember { MessagingSettings(context) }
    var paused by remember { mutableStateOf(settings.paused) }
    var consent by remember { mutableStateOf(settings.testRepliesEnabled) }
    var connected by remember { mutableStateOf(settings.listenerConnected) }
    var diagnostic by remember { mutableStateOf(settings.lastDiagnostic) }
    var dismissedWarnings by remember { mutableStateOf(settings.dismissedConfirmationWarnings) }
    var observation by remember { mutableStateOf(settings.lastNotificationObservation) }
    var observedAt by remember { mutableStateOf(settings.lastNotificationObservedAt) }
    var permission by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            paused = settings.paused
            consent = settings.testRepliesEnabled
            connected = settings.listenerConnected
            diagnostic = settings.lastDiagnostic
            dismissedWarnings = settings.dismissedConfirmationWarnings
            observation = settings.lastNotificationObservation
            observedAt = settings.lastNotificationObservedAt
            permission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
            kotlinx.coroutines.delay(1500)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Teste de mensagens", style = MaterialTheme.typography.titleLarge)
            Text(if (paused) "Pausado" else "Teste ativado")
            Text("Permissão: ${if (permission) "concedida" else "pendente"} • Serviço: ${if (connected) "conectado" else "desconectado"}")
            Text("Este teste responde somente à mensagem exata “teste salão em dia” (ou “teste salao em dia”). Para vincular clientes e configurar agendamentos pelo WhatsApp, use Clientes. Os modos são separados.")
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(
                    checked = consent,
                    onCheckedChange = {
                        consent = it
                        settings.testRepliesEnabled = it
                        if (it) RobotAlerts(context).clear()
                        if (!it) { settings.paused = true; paused = true }
                    },
                )
                Text("Autorizo a resposta automática de teste.", Modifier.weight(1f))
            }
            Button(enabled = paused.not() || (consent && permission), onClick = { paused = !paused; settings.paused = paused }) { Text(if (paused) "Ativar teste" else "Pausar agora") }
            OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) { Text("Configurar permissão") }
            dismissedWarnings.forEach { warning ->
                Text(warning.message)
                if (warning.recordedAt > 0) {
                    Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(warning.recordedAt)))
                }
            }
            Text(diagnostic)
            if (observedAt > 0) Text("Notificação avaliada em ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(observedAt))}")
            Text(observation)
            Text("Validação física pendente. Nenhum dado de conversa sai deste aparelho.")
        }
    }
}
