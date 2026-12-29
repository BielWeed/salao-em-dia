package com.barberflow.app.activation

import com.barberflow.app.BuildConfig
import com.barberflow.app.LocalStoreZoneLoaded
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.proximaEtapa
import com.barberflow.app.instalacao.rotuloBotaoFinal
import com.barberflow.app.messaging.PaidReminder
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.TrialReminder
import com.barberflow.app.messaging.reconcileRobotExtras
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.tryAcquireTapWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Texto mostrado depois de tentar ativar. Função pura: os textos são congelados em teste. */
internal fun activationMessage(result: ActivationResult): String = when (result) {
    ActivationResult.ACTIVATED -> "Pronto! Salão em Dia ativado neste aparelho."
    ActivationResult.INVALID_CODE -> "Código inválido. Confira se copiou o código inteiro."
    ActivationResult.WRONG_DEVICE -> "Este código é de outro aparelho. Mande o código deste aparelho para quem te vendeu."
    ActivationResult.NO_DEVICE_ID -> "Não foi possível ler o código deste aparelho."
    ActivationResult.STORAGE -> "Não foi possível salvar. Tente de novo."
    ActivationResult.TRIAL_EXPIRED -> "Este código de teste já venceu. Peça um novo para quem te vendeu."
    ActivationResult.ALREADY_PERMANENT -> "Este aparelho já está ativado para sempre; o código de teste não é necessário."
    ActivationResult.TRIAL_NOT_NEWER -> "Este aparelho já tem um teste grátis que dura o mesmo tempo ou mais. Nada foi mudado."
    ActivationResult.PAID_EXPIRED -> "Este código já venceu. Peça um novo para quem te vendeu."
    ActivationResult.PAID_NOT_NEWER -> "Este aparelho já tem um plano pago que dura o mesmo tempo ou mais. Nada foi mudado."
    ActivationResult.ALREADY_PAID -> "Este aparelho já tem plano pago; o código de teste não é necessário."
    ActivationResult.PAID_ALREADY_PERMANENT -> "Este aparelho já está ativado para sempre; este código não é necessário."
}

/** Aviso quando o que já estava guardado no aparelho não vale (arquivo ilegível, corrompido, de outro aparelho ou vencido). */
internal fun activationProblemMessage(
    problem: ActivationProblem,
    expiresAt: Instant? = null,
    zone: ZoneId = DEFAULT_STORE_ZONE,
    storeZoneLoaded: Boolean = true,
): String = when (problem) {
    ActivationProblem.NO_DEVICE_ID -> activationMessage(ActivationResult.NO_DEVICE_ID)
    ActivationProblem.WRONG_DEVICE -> activationMessage(ActivationResult.WRONG_DEVICE)
    ActivationProblem.INVALID_CODE -> "O código guardado neste aparelho não vale. Cole o código de ativação de novo."
    ActivationProblem.STORAGE -> "Não foi possível ler o código guardado neste aparelho. Cole o código de ativação de novo."
    ActivationProblem.TRIAL_EXPIRED -> TRIAL_EXPIRED_MESSAGE
    ActivationProblem.PAID_EXPIRED -> paidExpiredMessage(if (storeZoneLoaded) expiresAt else null, zone)
}

/** Mensagem enviada pelo WhatsApp: só o código do aparelho (nunca o código de ativação). */
internal fun deviceShareText(deviceCode: String): String = "Código do meu aparelho (Salão em Dia): $deviceCode"

/** O que a tela diz depois de ativar: com plano com prazo, até quando vale (o dia no fuso do negócio). */
internal fun activationSuccessMessage(
    view: ActivationView,
    zone: ZoneId,
    storeZoneLoaded: Boolean = true,
): String {
    val endsAt = view.expiresAt
    return when {
        view.trialActive && endsAt != null && storeZoneLoaded ->
            "Pronto! Teste grátis ativado até ${formatTrialEndDay(endsAt, zone)}."
        view.paidActive && endsAt != null && storeZoneLoaded ->
            "Pronto! Plano pago ativado até ${formatTrialEndDay(endsAt, zone)}."
        view.trialActive && endsAt != null -> "Pronto! Teste grátis ativado."
        view.paidActive && endsAt != null -> "Pronto! Plano pago ativado."
        else -> activationMessage(ActivationResult.ACTIVATED)
    }
}

/** A linha de estado do topo da tela de Ativação (teste grátis, plano pago ou permanente). */
internal fun activationStatusLine(
    view: ActivationView,
    zone: ZoneId,
    storeZoneLoaded: Boolean = true,
): String {
    val endsAt = view.expiresAt
    return when {
        view.trialActive && endsAt != null ->
            if (storeZoneLoaded) trialStatusText(endsAt, zone) else "Teste grátis ativo — conferindo data…"
        view.paidActive && endsAt != null ->
            if (storeZoneLoaded) paidStatusText(endsAt, zone) else "Plano pago ativo — conferindo data…"
        view.activated -> "Ativado neste aparelho ✓"
        view.trialExpired -> TRIAL_OVER_STATUS
        view.paidExpired -> PAID_OVER_STATUS
        else -> "Ainda não ativado: o robô do WhatsApp fica desligado até ativar"
    }
}

private val shareDeviceCodeTapGuard = AtomicLong(-1L)

internal fun resetShareDeviceCodeTapGuardForTest() {
    shareDeviceCodeTapGuard.set(-1L)
}

/**
 * Abre o "Enviar pelo WhatsApp" com o código do aparelho. `false` se não há aplicativo para receber: quem chamou
 * mostra o caminho de reserva (o botão Copiar da tela de Ativação). Nunca lança.
 * Duplo-toque rápido dentro da janela de guarda é ignorado silenciosamente (retorna `true` sem disparar segundo chooser).
 */
internal fun shareDeviceCode(
    context: Context,
    deviceCode: String,
    nowMs: () -> Long = SystemClock::elapsedRealtime,
    tapGuard: AtomicLong = shareDeviceCodeTapGuard,
): Boolean {
    val now = nowMs()
    if (!tryAcquireTapWindow(tapGuard, now)) return true
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, deviceShareText(deviceCode))
    }
    return try {
        context.startActivity(Intent.createChooser(send, "Enviar pelo WhatsApp"))
        true
    } catch (_: ActivityNotFoundException) {
        tapGuard.compareAndSet(now, -1L)
        false
    } catch (_: RuntimeException) {
        tapGuard.compareAndSet(now, -1L)
        false
    }
}

/** Contato que o dono escolheu mostrar na versão Play (texto, sem link: regra do Google para app só de consumo). */
internal const val PLAY_CONTACT_WHATSAPP = "(34) 99958-8039"

internal const val APK_DEVICE_CODE_HINT =
    "Mande este código para quem te vendeu o Salão em Dia. Você recebe de volta o código de ativação."

internal const val PLAY_DEVICE_CODE_HINT =
    "Para receber o código de ativação, fale com o Salão em Dia pelo WhatsApp $PLAY_CONTACT_WHATSAPP e informe o código deste aparelho."

internal fun activationDeviceCodeHint(playDistribution: Boolean): String =
    if (playDistribution) PLAY_DEVICE_CODE_HINT else APK_DEVICE_CODE_HINT

internal const val ACTIVATION_NO_DEVICE_CODE_HINT =
    "Sem o código deste aparelho, não dá para ativar agora. Feche e abra o app de novo ou reinicie o celular."

internal const val DEVICE_CODE_UNAVAILABLE_ACTIVE = "Indisponível neste aparelho."

internal const val CLOCK_JUMP_EXPIRED_HINT =
    "A data do celular pulou para a frente. Confira se a data e a hora do aparelho estão certas; se estavam adiantadas, o atendimento automático volta assim que ajustar."

internal const val CLOCK_JUMP_ACTIVE_HINT =
    "A data do celular pulou para a frente. Confira se a data e a hora do aparelho estão certas."

internal fun clockJumpHintMessage(view: ActivationView): String? = when {
    !view.clockJumpPending -> null
    view.trialExpired || view.paidExpired -> CLOCK_JUMP_EXPIRED_HINT
    else -> CLOCK_JUMP_ACTIVE_HINT
}

internal fun hasVisibleActivationChars(text: String): Boolean =
    text.any { !(it.isWhitespace() || Character.isSpaceChar(it) || it.isISOControl() || it.category == CharCategory.FORMAT) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivationPanel(
    etapasPendentes: List<EtapaInstalacao>? = emptyList(),
    onProximo: ((EtapaInstalacao) -> Unit)? = null,
    onVoltar: (() -> Unit)? = null,
    /** Fuso do negócio (`bot_settings.timezone`): é o dia que a faixa do teste grátis mostra. */
    zone: ZoneId = DEFAULT_STORE_ZONE,
    /** Versão Google Play (`-Pdistribuicao=play`): sem o botão de enviar, com o texto de contato. */
    playDistribution: Boolean = BuildConfig.PLAY_DISTRIBUTION,
    onBusyChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val storeZoneLoaded = LocalStoreZoneLoaded.current
    val currentZone by rememberUpdatedState(zone)
    val currentStoreZoneLoaded by rememberUpdatedState(storeZoneLoaded)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var controller by remember { mutableStateOf<ActivationController?>(null) }
    var view by remember { mutableStateOf<ActivationView?>(null) }
    var input by rememberSaveable { mutableStateOf("") }
    var pendingAttemptId by rememberSaveable { mutableStateOf(0L) }
    var busy by remember { mutableStateOf(pendingAttemptId > 0L && ActivationUiAttemptState.hasAttempt(pendingAttemptId)) }
    val currentOnBusyChange by rememberUpdatedState(onBusyChange)
    BackHandler(enabled = busy) {}
    LaunchedEffect(busy) { currentOnBusyChange(busy) }
    DisposableEffect(Unit) { onDispose { currentOnBusyChange(false) } }
    var feedback by rememberSaveable { mutableStateOf("") }
    var feedbackIsError by rememberSaveable { mutableStateOf(false) }
    var activationBaselineReady by rememberSaveable { mutableStateOf(false) }
    var lastActiveLicenseKey by rememberSaveable { mutableStateOf<String?>(null) }
    var lastFeedbackZoneId by rememberSaveable { mutableStateOf(if (storeZoneLoaded) zone.id else null) }
    val whatsappTapGuard = remember { AtomicLong(-1L) }
    val finalButtonTapGuard = remember { AtomicLong(-1L) }

    fun applyCompletedAttempt(done: ActivationAttemptSnapshot, active: ActivationController) {
        val doneResult = done.result ?: ActivationResult.STORAGE
        val doneView = done.view ?: active.view()
        view = doneView
        feedback = if (doneResult == ActivationResult.ACTIVATED) {
            activationSuccessMessage(doneView, currentZone, currentStoreZoneLoaded)
        } else {
            activationMessage(doneResult)
        }
        feedbackIsError = doneResult != ActivationResult.ACTIVATED
        if (doneResult == ActivationResult.ACTIVATED) {
            lastActiveLicenseKey = doneView.activeLicenseKey()
            if (currentStoreZoneLoaded) {
                lastFeedbackZoneId = currentZone.id
            }
            activationBaselineReady = true
            input = ""
        }
        pendingAttemptId = 0L
        busy = false
    }

    LaunchedEffect(owner) {
        val active = withContext(Dispatchers.IO) { ActivationRuntime.get(context).also { it.initialize() } }
        controller = active
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val attemptId = pendingAttemptId
                if (attemptId > 0L) {
                    when (val polled = ActivationUiAttemptState.poll(attemptId)) {
                        is ActivationAttemptPollResult.Completed -> applyCompletedAttempt(polled.snapshot, active)
                        ActivationAttemptPollResult.InFlight -> {
                            busy = true
                            view = active.view()
                        }
                        ActivationAttemptPollResult.Missing -> {
                            busy = false
                            pendingAttemptId = 0L
                            view = active.view()
                        }
                    }
                } else {
                    view = active.view()
                }
                withContext(Dispatchers.Main.immediate) { delay(if (pendingAttemptId > 0L) 100 else 1000) }
            }
        }
    }

    // O título "Ativação" vem do cabeçalho da Instalação › item; repetir aqui mostrava a palavra duas vezes.
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val state = view
        if (state == null || !state.initialized) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                text = "Lendo a ativação deste aparelho…",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            return@Column
        }
        val activeLicenseKey = state.activeLicenseKey()
        LaunchedEffect(activeLicenseKey) {
            if (!activationBaselineReady) {
                lastActiveLicenseKey = activeLicenseKey
                activationBaselineReady = true
            } else if (activeLicenseKey != lastActiveLicenseKey) {
                lastActiveLicenseKey = activeLicenseKey
                if (!feedbackIsError) {
                    feedback = ""
                }
                if (activeLicenseKey != null) {
                    input = ""
                }
            }
        }
        LaunchedEffect(zone.id, storeZoneLoaded) {
            if (!storeZoneLoaded) return@LaunchedEffect
            val previousZoneId = lastFeedbackZoneId
            lastFeedbackZoneId = zone.id
            if (previousZoneId != null && zone.id != previousZoneId && !feedbackIsError) {
                feedback = ""
            }
        }
        Text(activationStatusLine(state, zone, storeZoneLoaded))
        val deviceCode = state.deviceCode
        val displayedProblem = state.problem
            ?.takeUnless { it == ActivationProblem.NO_DEVICE_ID && deviceCode == null }
        val problemMessage = displayedProblem?.let {
            activationProblemMessage(it, state.expiresAt, zone, storeZoneLoaded)
        }
        if (problemMessage != null && problemMessage != feedback) {
            Text(
                text = problemMessage,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }
        clockJumpHintMessage(state)?.let { hint ->
            Text(
                text = hint,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        Text(
            "Código deste aparelho",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        if (deviceCode == null) {
            if (state.activated) {
                Text(DEVICE_CODE_UNAVAILABLE_ACTIVE)
            } else {
                Text(
                    text = activationMessage(ActivationResult.NO_DEVICE_ID),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
                Text(ACTIVATION_NO_DEVICE_CODE_HINT)
            }
        } else {
            Text(deviceCode, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(deviceCode))
                        feedback = "Código do aparelho copiado."
                        feedbackIsError = false
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Copiar") }
                // Versão Play: sem botão que leva à compra fora da loja (regra do Google); fica só o Copiar + o texto.
                if (!playDistribution) {
                    OutlinedButton(
                        onClick = {
                            if (tryAcquireTapWindow(whatsappTapGuard, SystemClock.elapsedRealtime())) {
                                if (!shareDeviceCode(context, deviceCode)) {
                                    feedback = "Nenhum aplicativo disponível para enviar. Use o botão Copiar."
                                    feedbackIsError = true
                                }
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Enviar pelo WhatsApp") }
                }
            }
            Text(activationDeviceCodeHint(playDistribution))
        }

        // O campo de colar fica à vista também durante teste ou plano pago (ativo ou vencido): renovação ou permanente.
        // Na versão Play, permite colar o código de revisão mesmo quando o ANDROID_ID não está disponível.
        val permanent = state.activated && state.plan == ActivationPlan.LIFETIME
        if (!permanent && (deviceCode != null || playDistribution)) {
            OutlinedTextField(
                value = input,
                enabled = !busy,
                onValueChange = {
                    if (it != input) {
                        input = it
                        feedback = ""
                        feedbackIsError = false
                    }
                },
                label = { Text("Código de ativação") },
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                ),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val pasted = clipboard.getText()?.text.orEmpty()
                        if (!hasVisibleActivationChars(pasted)) {
                            feedback = "Nada para colar. Copie o código de ativação primeiro."
                            feedbackIsError = true
                        } else {
                            input = pasted
                            feedback = ""
                            feedbackIsError = false
                        }
                    },
                ) { Text("Colar") }
                Button(
                    enabled = !busy && hasVisibleActivationChars(input),
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = ativar@{
                    val active = controller ?: return@ativar
                    val candidate = input
                    if (busy || !hasVisibleActivationChars(candidate)) return@ativar
                    val attemptId = ActivationUiAttemptState.start()
                    pendingAttemptId = attemptId
                    busy = true
                    try {
                        launchActivationAttempt(
                            scope = scope,
                            attemptId = attemptId,
                            runAttempt = {
                                // Normalizar o texto e conferir a assinatura (ECDSA) não pertencem à thread principal.
                                val res = withContext(Dispatchers.Default) { active.activate(candidate) }
                                val after = active.view()
                                if (res == ActivationResult.ACTIVATED) {
                                    withContext(Dispatchers.IO) {
                                        try {
                                            RobotAlerts(appContext).clearActivationAlert()
                                            // Código novo (permanente, pago ou teste prorrogado): o lembrete da licença anterior,
                                            // com a data antiga, perdeu o sentido. O da licença nova volta sozinho quando chegar a hora.
                                            TrialReminder(appContext).cancel()
                                            PaidReminder(appContext).cancel()
                                            reconcileRobotExtras(appContext)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            // Melhor esforço: a ativação já foi gravada e a próxima abertura reconcilia.
                                            Log.w("ActivationPanel", "reconciliação pós-ativação falhou: ${error.javaClass.simpleName}")
                                        }
                                    }
                                }
                                res to after
                            },
                            fallbackView = { runCatching { active.view() }.getOrNull() },
                            onCompleted = { done -> applyCompletedAttempt(done, active) },
                            onUnhandledError = {
                                if (pendingAttemptId == attemptId) {
                                    feedback = activationMessage(ActivationResult.STORAGE)
                                    feedbackIsError = true
                                    pendingAttemptId = 0L
                                    busy = false
                                }
                            },
                            onFinally = {
                                if (pendingAttemptId == attemptId) {
                                    view = active.view()
                                    pendingAttemptId = 0L
                                    busy = false
                                }
                            },
                        )
                    } catch (failure: Throwable) {
                        ActivationUiAttemptState.clear(attemptId)
                        pendingAttemptId = 0L
                        busy = false
                        throw failure
                    }
                }) { Text("Ativar") }
            }
        }
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (feedback.isNotBlank()) {
            Text(
                text = feedback,
                color = if (feedbackIsError) {
                    MaterialTheme.colorScheme.error
                } else {
                    Color.Unspecified
                },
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
                    enabled = !busy,
                    onClick = {
                        if (!busy && tryAcquireTapWindow(finalButtonTapGuard, SystemClock.elapsedRealtime())) {
                            acaoFinal()
                        }
                    },
                )
            }
        }

        Text("Instale o Salão em Dia no perfil principal do celular (fora de Apps Duplos ou Segundo Espaço).")
        Text("Guarde o código de ativação: se reinstalar o app neste celular, ele vale de novo.")
    }
}

private fun ActivationView.activeLicenseKey(): String? =
    if (!activated) null else "${plan?.name}:$licenseId:${expiresAt?.toEpochMilli()}"

/**
 * Executa a tentativa de ativação sobrevivendo à rotação após entrar em `NonCancellable`.
 * Se a corrotina for cancelada (ou falhar) *antes* de entrar no trecho `NonCancellable`,
 * limpa [attemptId] para impedir deadlock permanente de `busy = true` na nova Activity.
 */
internal fun launchActivationAttempt(
    scope: CoroutineScope,
    attemptId: Long,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    runAttempt: suspend () -> Pair<ActivationResult, ActivationView?>,
    fallbackView: () -> ActivationView? = { null },
    onCompleted: (ActivationAttemptSnapshot) -> Unit = {},
    onUnhandledError: () -> Unit = {},
    onFinally: () -> Unit = {},
): Job {
    val enteredNonCancellable = AtomicBoolean(false)
    if (!scope.isActive) {
        ActivationUiAttemptState.clear(attemptId)
        return Job().apply { cancel() }
    }
    val job = try {
        scope.launch(start = start) {
            try {
                finishDespiteRotation {
                    enteredNonCancellable.set(true)
                    var recorded = false
                    try {
                        val (res, after) = runAttempt()
                        ActivationUiAttemptState.finish(attemptId, res, after)
                        recorded = true
                    } catch (cancelled: CancellationException) {
                        if (!recorded) ActivationUiAttemptState.clear(attemptId)
                        throw cancelled
                    } catch (_: Exception) {
                        if (!recorded) {
                            ActivationUiAttemptState.finish(attemptId, ActivationResult.STORAGE, fallbackView())
                            recorded = true
                        }
                    } finally {
                        if (!recorded) ActivationUiAttemptState.clear(attemptId)
                    }
                }
                // Só a Activity viva consome o resultado inline; se girou, a nova Activity lê em poll().
                if (isActive) {
                    ActivationUiAttemptState.consume(attemptId)?.let(onCompleted)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ActivationUiAttemptState.clear(attemptId)
                if (isActive) onUnhandledError()
            } finally {
                if (isActive) onFinally()
            }
        }
    } catch (failure: Throwable) {
        ActivationUiAttemptState.clear(attemptId)
        throw failure
    }
    job.invokeOnCompletion { cause ->
        if (cause != null && !enteredNonCancellable.get()) {
            ActivationUiAttemptState.clear(attemptId)
        }
    }
    if (job.isCancelled && job.isCompleted && !enteredNonCancellable.get()) {
        ActivationUiAttemptState.clear(attemptId)
    }
    return job
}

internal data class ActivationAttemptSnapshot(
    val id: Long,
    val inFlight: Boolean,
    val completed: Boolean = false,
    val result: ActivationResult? = null,
    val view: ActivationView? = null,
)

/**
 * Estado leve em memória (fora da Activity) da tentativa de ativação em progresso.
 * Se a tela girar durante `activate()`, a nova Activity consome o resultado real
 * uma única vez — uma falha nunca vira falso sucesso depois.
 */
internal object ActivationUiAttemptState {
    private var nextId: Long = 0L

    @Volatile
    private var current: ActivationAttemptSnapshot? = null

    private var inFlightState by mutableStateOf(false)

    val isInFlight: Boolean get() = inFlightState

    private fun setCurrent(next: ActivationAttemptSnapshot?) {
        current = next
        val nextInFlight = next?.inFlight == true
        if (inFlightState != nextInFlight) {
            inFlightState = nextInFlight
        }
    }

    @Synchronized
    fun hasAttempt(id: Long): Boolean = current?.id == id

    @Synchronized
    fun start(): Long {
        val id = ++nextId
        setCurrent(ActivationAttemptSnapshot(id = id, inFlight = true))
        return id
    }

    @Synchronized
    fun finish(id: Long, result: ActivationResult, view: ActivationView?) {
        if (current?.id == id) {
            setCurrent(
                ActivationAttemptSnapshot(
                    id = id,
                    inFlight = false,
                    completed = true,
                    result = result,
                    view = view,
                ),
            )
        }
    }

    @Synchronized
    fun poll(id: Long): ActivationAttemptPollResult {
        val snapshot = current ?: return ActivationAttemptPollResult.Missing
        if (snapshot.id != id) return ActivationAttemptPollResult.Missing
        if (snapshot.completed) {
            setCurrent(null)
            return ActivationAttemptPollResult.Completed(snapshot)
        }
        return if (snapshot.inFlight) ActivationAttemptPollResult.InFlight else ActivationAttemptPollResult.Missing
    }

    @Synchronized
    fun consume(id: Long): ActivationAttemptSnapshot? =
        (poll(id) as? ActivationAttemptPollResult.Completed)?.snapshot

    @Synchronized
    fun clear(id: Long) {
        if (current?.id == id) setCurrent(null)
    }

    @Synchronized
    fun resetForTest() {
        setCurrent(null)
        nextId = 0L
    }
}

internal sealed interface ActivationAttemptPollResult {
    data class Completed(val snapshot: ActivationAttemptSnapshot) : ActivationAttemptPollResult
    data object InFlight : ActivationAttemptPollResult
    data object Missing : ActivationAttemptPollResult
}
