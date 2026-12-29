package com.barberflow.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ScheduleInputException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal const val FEEDBACK_SUCCESS_DURATION_MS = 4_000L

internal enum class FeedbackKind { SUCCESS, WARNING, ERROR }

/**
 * O espaço que a tela aberta usa no pé (a faixa "Desfazer" da tela Clientes). O host sobe o aviso geral por esse tanto, para
 * os dois ficarem um em cima do outro em vez de o aviso cobrir a faixa. Nulo (sem host, como nos testes de uma tela só): nada sobe.
 */
internal val LocalFeedbackBottomReserve = staticCompositionLocalOf<MutableState<Dp>?> { null }

/**
 * Lançada por um bloco de `execute` para avisar falha, recusa ou ressalva sem derrubar a ação:
 * o host exibe a mensagem como [FeedbackKind.WARNING] e não a fecha sozinho.
 */
class FeedbackNotice(message: String) : Exception(message)

/** Quanto tempo a faixa fica visível antes de sumir sozinha; `null` = só fecha ao toque ou troca de tela. */
internal fun feedbackAutoDismissMs(kind: FeedbackKind): Long? = when (kind) {
    FeedbackKind.SUCCESS -> FEEDBACK_SUCCESS_DURATION_MS
    FeedbackKind.WARNING, FeedbackKind.ERROR -> null
}

internal fun feedbackLiveRegion(kind: FeedbackKind): LiveRegionMode = when (kind) {
    FeedbackKind.SUCCESS, FeedbackKind.WARNING -> LiveRegionMode.Polite
    FeedbackKind.ERROR -> LiveRegionMode.Assertive
}

internal fun parseFeedbackKind(name: String): FeedbackKind =
    FeedbackKind.entries.firstOrNull { it.name == name } ?: FeedbackKind.SUCCESS

internal fun feedbackErrorMessage(error: Exception): String = when (error) {
    is ScheduleInputException -> error.message ?: "Confira os horários selecionados."
    is com.barberflow.app.BackupValidationException -> error.userMessage
    is IllegalArgumentException -> "Confira os campos: valores ou intervalo inválidos."
    else -> "Não foi possível salvar. Seus dados anteriores foram preservados."
}

/**
 * Executa uma ação iniciada dentro de folha inferior ou diálogo: em caso de falha, entrega a mensagem
 * de erro para aparecer na própria folha ([onError], na thread principal) e devolve vazio para o aviso
 * geral não aparecer atrás da janela aberta. Se o giro ou a desmontagem descartou a folha antes de ela
 * receber o erro ([isActive] falso ou escopo cancelado), relança a exceção original para que o aviso
 * geral mostre que não salvou, uma vez só.
 */
internal suspend fun runInsideOverlay(
    onError: (String) -> Unit,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    isActive: () -> Boolean = { true },
    block: suspend () -> String,
): String = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (notice: FeedbackNotice) {
    deliverOverlayErrorOrRethrow(notice, notice.message.orEmpty(), onError, mainDispatcher, isActive)
} catch (error: Exception) {
    deliverOverlayErrorOrRethrow(error, feedbackErrorMessage(error), onError, mainDispatcher, isActive)
}

private suspend fun deliverOverlayErrorOrRethrow(
    failure: Exception,
    message: String,
    onError: (String) -> Unit,
    mainDispatcher: CoroutineDispatcher,
    isActive: () -> Boolean,
): String {
    var delivered = false
    val showInHost = try {
        withContext(mainDispatcher) {
            if (!isActive()) return@withContext true
            onError(message)
            delivered = true
            false
        }
    } catch (cancelled: CancellationException) {
        // Só devolve ao host se a folha foi descartada antes de receber; se já recebeu, preserva o cancelamento sem duplicar.
        if (delivered) throw cancelled
        true
    }
    if (showInHost) throw failure
    return ""
}

/**
 * Grava até o fim mesmo se a tela girar, e devolve o resultado. `withContext(NonCancellable)` sozinho não garante a segunda
 * parte: o `withTransaction` do Room deixa um filho encerrando por um instante e, nesse caso, a volta para a tela já descartada
 * troca o resultado pelo cancelamento. O dado ficava salvo e o aviso sumia, só às vezes. Por isso o resultado fica guardado aqui.
 */
internal suspend fun <T> finishDespiteRotation(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    try {
        withContext(NonCancellable) { outcome = runCatching { block() } }
    } catch (cancelled: CancellationException) {
        if (outcome == null) throw cancelled
    }
    return outcome!!.getOrThrow()
}

/**
 * Atualiza a tela depois que a gravação já terminou; se o giro cancelou o escopo ou a folha já foi desmontada
 * ([isActive] falso), ignora sem rodar [update] para o bloco seguir até devolver o texto de sucesso ou lançar a ressalva.
 */
internal suspend fun updateScreenAfterSave(
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    isActive: () -> Boolean = { true },
    update: () -> Unit,
): Boolean = try {
    withContext(mainDispatcher) {
        if (!isActive()) return@withContext false
        update()
        true
    }
} catch (_: CancellationException) {
    false
}

internal const val QUESTION_LOST_NOTICE = "A tela girou antes da confirmação e nada foi salvo. Toque de novo para continuar."

/**
 * Abre uma pergunta de confirmação antes de gravar. Se o giro descartou a tela antes de a pergunta aparecer, avisa que nada
 * foi salvo: sem isso o toque sumiria calado.
 */
internal suspend fun askOnScreen(mainDispatcher: CoroutineDispatcher = Dispatchers.Main, ask: () -> Unit) {
    var asked = false
    updateScreenAfterSave(mainDispatcher) {
        ask()
        asked = true
    }
    if (!asked) throw FeedbackNotice(QUESTION_LOST_NOTICE)
}

internal fun operationalExecute(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    onBusyChange: (Boolean) -> Unit,
    onFeedback: (String, FeedbackKind) -> Unit,
    inFlight: AtomicBoolean = AtomicBoolean(false),
): (suspend () -> String) -> Unit = execute@{ block ->
    if (!inFlight.compareAndSet(false, true)) return@execute
    onBusyChange(true)
    val job = try {
        scope.launch {
            var finished: String? = null
            try {
                onFeedback(withContext(dispatcher) { block().also { finished = it } }, FeedbackKind.SUCCESS)
            } catch (cancelled: CancellationException) {
                // Girar cancela a volta à thread principal mesmo com a ação já concluída: o aviso segue para a tela recriada.
                // Vazio não segue: é a falha que a folha já mostrou, e quem espera a gravação precisa saber que ela não houve.
                finished?.takeIf { it.isNotEmpty() }?.let { onFeedback(it, FeedbackKind.SUCCESS) }
                throw cancelled
            } catch (notice: FeedbackNotice) {
                onFeedback(notice.message.orEmpty(), FeedbackKind.WARNING)
            } catch (error: Exception) {
                onFeedback(feedbackErrorMessage(error), FeedbackKind.ERROR)
            } finally {
                if (inFlight.compareAndSet(true, false)) {
                    onBusyChange(false)
                }
            }
        }
    } catch (failure: Throwable) {
        if (inFlight.compareAndSet(true, false)) {
            onBusyChange(false)
        }
        throw failure
    }
    job.invokeOnCompletion {
        if (inFlight.compareAndSet(true, false)) {
            onBusyChange(false)
        }
    }
}

private const val FEEDBACK_BANNER_MAX_HEIGHT_FRACTION = 0.45f
private val FEEDBACK_BANNER_FALLBACK_MAX_HEIGHT = 240.dp

@Composable
internal fun FeedbackBanner(
    message: String,
    kind: FeedbackKind,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when (kind) {
        FeedbackKind.SUCCESS, FeedbackKind.WARNING -> MaterialTheme.colorScheme.inverseSurface
        FeedbackKind.ERROR -> MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = when (kind) {
        FeedbackKind.SUCCESS, FeedbackKind.WARNING -> MaterialTheme.colorScheme.inverseOnSurface
        FeedbackKind.ERROR -> MaterialTheme.colorScheme.onErrorContainer
    }
    val icon = when (kind) {
        FeedbackKind.SUCCESS -> null
        FeedbackKind.WARNING -> Icons.Outlined.Info
        FeedbackKind.ERROR -> Icons.Outlined.ErrorOutline
    }
    val regionMode = feedbackLiveRegion(kind)
    val scrollState = rememberScrollState()
    LaunchedEffect(message) {
        if (scrollState.value != 0) scrollState.scrollTo(0)
    }
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val screenMaxHeight = if (screenHeightDp > 0) {
        (screenHeightDp * FEEDBACK_BANNER_MAX_HEIGHT_FRACTION).dp.coerceAtLeast(48.dp)
    } else {
        FEEDBACK_BANNER_FALLBACK_MAX_HEIGHT
    }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(containerColor)
                .clickable(
                    onClickLabel = "Fechar aviso",
                    role = Role.Button,
                    onClick = onDismiss,
                )
                .semantics { liveRegion = regionMode },
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val contentMaxHeight = if (constraints.hasBoundedHeight) {
                    maxHeight.coerceAtMost(screenMaxHeight)
                } else {
                    screenMaxHeight
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = contentMaxHeight)
                        .padding(start = 16.dp, end = 12.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(scrollState)
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (icon != null) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                            color = contentColor,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier
                            .padding(top = 13.dp)
                            .size(18.dp),
                    )
                }
            }
        }
    }
}
