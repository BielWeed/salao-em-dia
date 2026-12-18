package com.barberflow.app.activation

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.proximaEtapa
import com.barberflow.app.instalacao.rotuloBotaoFinal
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.reconcileRobotExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texto mostrado depois de tentar ativar. Função pura: os textos são congelados em teste. */
internal fun activationMessage(result: ActivationResult): String = when (result) {
    ActivationResult.ACTIVATED -> "Pronto! Salão em Dia ativado neste aparelho."
    ActivationResult.INVALID_CODE -> "Código inválido. Confira se copiou o código inteiro."
    ActivationResult.WRONG_DEVICE -> "Este código é de outro aparelho. Mande o código deste aparelho para quem te vendeu."
    ActivationResult.NO_DEVICE_ID -> "Não foi possível ler o código deste aparelho."
    ActivationResult.STORAGE -> "Não foi possível salvar. Tente de novo."
}

/** Aviso quando o que já estava guardado no aparelho não vale (arquivo ilegível, corrompido, de outro aparelho). */
internal fun activationProblemMessage(problem: ActivationProblem): String = when (problem) {
    ActivationProblem.NO_DEVICE_ID -> activationMessage(ActivationResult.NO_DEVICE_ID)
    ActivationProblem.WRONG_DEVICE -> activationMessage(ActivationResult.WRONG_DEVICE)
    ActivationProblem.INVALID_CODE -> "O código guardado neste aparelho não vale. Cole o código de ativação de novo."
    ActivationProblem.STORAGE -> "Não foi possível ler o código guardado neste aparelho. Cole o código de ativação de novo."
}

/** Mensagem enviada pelo WhatsApp: só o código do aparelho (nunca o código de ativação). */
internal fun deviceShareText(deviceCode: String): String = "Código do meu aparelho (Salão em Dia): $deviceCode"

internal const val ACTIVATION_NO_DEVICE_CODE_HINT =
    "Sem o código deste aparelho, não dá para ativar agora. Feche e abra o app de novo ou reinicie o celular."

@Composable
fun ActivationPanel(
    etapasPendentes: List<EtapaInstalacao>? = emptyList(),
    onProximo: ((EtapaInstalacao) -> Unit)? = null,
    onVoltar: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var controller by remember { mutableStateOf<ActivationController?>(null) }
    var view by remember { mutableStateOf<ActivationView?>(null) }
    var input by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var feedbackIsError by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val active = withContext(Dispatchers.IO) { ActivationRuntime.get(context).also { it.initialize() } }
        controller = active
        while (true) { view = active.view(); delay(1000) }
    }

    // O título "Ativação" vem do cabeçalho da Instalação › item; repetir aqui mostrava a palavra duas vezes.
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val state = view
        if (state == null || !state.initialized) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Lendo a ativação deste aparelho…")
            return@Column
        }
        Text(if (state.activated) "Ativado neste aparelho ✓"
            else "Ainda não ativado: o robô do WhatsApp fica desligado até ativar")
        val deviceCode = state.deviceCode
        state.problem
            ?.takeUnless { it == ActivationProblem.NO_DEVICE_ID && deviceCode == null }
            ?.let {
                Text(
                    text = activationProblemMessage(it),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
            }

        Text("Código deste aparelho", style = MaterialTheme.typography.titleMedium)
        if (deviceCode == null) {
            Text(
                text = activationMessage(ActivationResult.NO_DEVICE_ID),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
            Text(ACTIVATION_NO_DEVICE_CODE_HINT)
        } else {
            Text(deviceCode, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    clipboard.setText(AnnotatedString(deviceCode))
                    feedback = "Código do aparelho copiado."
                    feedbackIsError = false
                }) { Text("Copiar") }
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, deviceShareText(deviceCode))
                    }
                    try { context.startActivity(Intent.createChooser(send, "Enviar pelo WhatsApp")) }
                    catch (_: ActivityNotFoundException) {
                        feedback = "Nenhum aplicativo disponível para enviar. Use o botão Copiar."
                        feedbackIsError = true
                    }
                }) { Text("Enviar pelo WhatsApp") }
            }
            Text("Mande este código para quem te vendeu o Salão em Dia. Você recebe de volta o código de ativação.")
        }

        if (!state.activated && deviceCode != null) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("Código de ativação") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Ascii,
                ),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = {
                    val pasted = clipboard.getText()?.text.orEmpty()
                    if (pasted.isBlank()) {
                        feedback = "Nada para colar. Copie o código de ativação primeiro."
                        feedbackIsError = true
                    } else {
                        input = pasted
                        feedback = ""
                        feedbackIsError = false
                    }
                }) { Text("Colar") }
                Button(enabled = !busy && input.isNotBlank(), onClick = {
                    val active = controller ?: return@Button
                    scope.launch {
                        busy = true
                        try {
                            // Normalizar o texto e conferir a assinatura (ECDSA) não pertencem à thread principal.
                            val result = withContext(Dispatchers.Default) { active.activate(input) }
                            feedback = activationMessage(result)
                            feedbackIsError = result != ActivationResult.ACTIVATED
                            if (result == ActivationResult.ACTIVATED) {
                                input = ""
                                withContext(Dispatchers.IO) {
                                    try {
                                        RobotAlerts(context).clearActivationAlert()
                                        reconcileRobotExtras(context)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Melhor esforço: a ativação já foi gravada e a próxima abertura reconcilia.
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            feedback = activationMessage(ActivationResult.STORAGE)
                            feedbackIsError = true
                        }
                        finally { view = active.view(); busy = false }
                    }
                }) { Text("Ativar") }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (feedback.isNotBlank()) {
            Text(
                text = feedback,
                modifier = Modifier.semantics {
                    liveRegion = if (feedbackIsError) LiveRegionMode.Assertive else LiveRegionMode.Polite
                },
            )
        }
        if (state.activated && etapasPendentes != null) {
            val proxima = if (onProximo != null) proximaEtapa(etapasPendentes, atual = EtapaInstalacao.ATIVACAO) else null
            val acaoFinal: (() -> Unit)? = when {
                proxima != null && onProximo != null -> ({ onProximo(proxima) })
                onVoltar != null -> onVoltar
                else -> null
            }
            if (acaoFinal != null) {
                GuiaPrimaryStepButton(
                    label = rotuloBotaoFinal(proxima),
                    onClick = acaoFinal,
                )
            }
        }

        Text("Instale o Salão em Dia no perfil principal do celular (fora de Apps Duplos ou Segundo Espaço).")
        Text("Guarde o código de ativação: se reinstalar o app neste celular, ele vale de novo.")
    }
}
