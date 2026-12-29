package com.barberflow.app.instalacao

import com.barberflow.app.ui.safeBottomBarPadding
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.barberflow.app.AppStartup
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.messaging.AlertsAction
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.currentAlertsAction
import com.barberflow.app.messaging.rememberAskAlertsPermission
import com.barberflow.app.messaging.setPausedByOwner
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.finishDespiteRotation
import com.barberflow.app.ui.tryAcquireTapWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private const val POLL_INTERVAL_MS = 1_500L

/** Texto aprovado (spec A): vem logo acima de "Ligar o robô agora" quando o celular vai perguntar sobre notificações. */
internal const val AVISO_PERGUNTA_NOTIFICACAO =
    "O celular vai perguntar se o Salão em Dia pode mostrar notificações. " +
        "Toque em Permitir: é assim que o app te avisa se o robô parar."

/** Texto aprovado (spec E): o cuidado que mantém o robô respondendo. */
internal const val GUIA_CUIDADOS_WHATSAPP =
    "Deixe as notificações do WhatsApp Business ligadas. Não silencie nem arquive conversa de cliente. " +
        "Conversa aberta na tela enquanto você digita, o robô não responde: é você atendendo."
private const val REBIND_WAIT_MS = 5_000L
private const val NOTIFICATION_SETTINGS_FALLBACK =
    "Abra as Configurações do celular e procure “Acesso a notificações”."
private const val APP_DETAILS_SETTINGS_FALLBACK =
    "Não foi possível abrir as informações do app. Abra Configurações › Apps › Salão em Dia."
internal const val WHATSAPP_BUSINESS_PACKAGE = com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
internal const val WHATSAPP_BUSINESS_MARKET_URI = "market://details?id=$WHATSAPP_BUSINESS_PACKAGE"
internal const val WHATSAPP_BUSINESS_PLAY_WEB_URI =
    "https://play.google.com/store/apps/details?id=$WHATSAPP_BUSINESS_PACKAGE"
private const val WHATSAPP_STORE_FALLBACK =
    "Abra a Play Store e procure “WhatsApp Business”."

/**
 * Lê `paused` fora da thread principal. O getter solta uma pausa por limite vencida: dois `commit()` síncronos (e a trava das pausas,
 * que o vigia e o processador também seguram). Na composição e no polling de 1,5 s isso é jank ou ANR (caça K3e).
 */
internal suspend fun lerPausadoForaDaThreadPrincipal(read: () -> Boolean): Boolean = withContext(Dispatchers.IO) { read() }

/**
 * Como [lerPausadoForaDaThreadPrincipal], para qualquer leitura de `SharedPreferences` que a tela repete (polling de 1,5 s, retomada,
 * recomposição): `operationalEnabled` e o pedido de permissão de avisos (`RobotWatchState.permissionRequests`). Caça K4i.
 */
internal suspend fun <T> lerForaDaThreadPrincipal(read: () -> T): T = withContext(Dispatchers.IO) { read() }

internal data class RoboGuiaEstadoSnapshot(
    val termoAceito: Boolean,
    val notificacoesLiberadas: Boolean,
    val servicoConectado: Boolean,
    val pausado: Boolean,
    val whatsappBusinessInstalado: Boolean,
    val avisosLigados: Boolean,
    val acaoAvisos: AlertsAction,
)

/**
 * Lê todo o estado da tela (SharedPreferences, NotificationManager, PackageManager e listener)
 * em uma única ida a [Dispatchers.IO], evitando Binder IPC na Main thread e preservando [CancellationException].
 */
internal suspend fun lerEstadoRoboGuia(
    context: Context,
    settings: MessagingSettings,
): RoboGuiaEstadoSnapshot = withContext(Dispatchers.IO) {
    val pausadoAgora = settings.paused
    val avisosAgora = RobotAlerts.areAlertsEnabled(context)
    val termoAgora = settings.operationalEnabled
    val acaoAgora = currentAlertsAction(context, avisosAgora)
    val notificacoesAgora = lerNotificacoesLiberadas(context)
    val servicoAgora = settings.listenerConnected
    val whatsappAgora = isWhatsAppBusinessInstalled(context)
    RoboGuiaEstadoSnapshot(
        termoAceito = termoAgora,
        notificacoesLiberadas = notificacoesAgora,
        servicoConectado = servicoAgora,
        pausado = pausadoAgora,
        whatsappBusinessInstalado = whatsappAgora,
        avisosLigados = avisosAgora,
        acaoAvisos = acaoAgora,
    )
}

/**
 * Gancho mínimo para testes simularem falha inesperada ao ligar o robô antes de gravar `paused = false`.
 * Em produção é um no-op.
 */
@Volatile
internal var roboGuiaAntesDeLigarHook: () -> Unit = {}

/**
 * Tela "Ligar o robô do WhatsApp": passo a passo de 3 etapas no mesmo modelo visual de [BateriaScreen]
 * (aceitar o termo, liberar acesso às notificações e confirmar a conexão do serviço).
 */
@Composable
fun RoboGuiaScreen(
    onBack: () -> Unit,
    etapasPendentes: List<EtapaInstalacao>? = emptyList(),
    onProximo: ((EtapaInstalacao) -> Unit)? = null,
    onOpenActivation: (() -> Unit)? = null,
    db: AppDatabase? = null,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val settings = remember(context) { MessagingSettings(appContext) }

    var termoAceito by remember(context) { mutableStateOf(settings.operationalEnabled) }
    var notificacoesLiberadas by remember(context) { mutableStateOf(lerNotificacoesLiberadas(context)) }
    var servicoConectado by remember(context) { mutableStateOf(settings.listenerConnected) }
    // Último valor gravado, sem o getter: `settings.paused` pode soltar uma pausa vencida (dois commit() síncronos), e aqui é a thread
    // principal. A leitura de verdade vem logo depois, fora dela, em `atualizarEstados` (caça K3e).
    var pausado by remember(context) { mutableStateOf(settings.pausedAsStored) }
    var licencaAtiva by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var licencaErro by rememberSaveable { mutableStateOf(false) }
    var tentativaLicenca by remember { mutableStateOf(0) }
    var whatsappBusinessInstalado by remember(context) { mutableStateOf(isWhatsAppBusinessInstalled(context)) }
    var avisosLigados by remember(context) { mutableStateOf(RobotAlerts.areAlertsEnabled(context)) }
    // O que um toque em "Ligar o robô agora" faz com os avisos. Lido uma vez no primeiro quadro (como está gravado) e depois só em
    // `atualizarEstados`, fora da thread principal: antes era recalculado a cada recomposição e lia o SharedPreferences toda vez (K4i).
    var acaoAvisos by remember(context) { mutableStateOf(currentAlertsAction(context, avisosLigados)) }
    val actionState = rememberRoboGuiaActionState()
    val backBlocked = actionState.salvandoTermo || actionState.ligandoRobo
    BackHandler { if (!backBlocked) onBack() }
    // Identifica esta visita à tela: sobrevive à rotação (mesmo id), muda ao sair com Voltar e reabrir.
    val visitId = rememberSaveable { UUID.randomUUID().toString() }
    var demorandoConectar by rememberSaveable { mutableStateOf(false) }
    // A instrução fica na tela ao girar o celular e ao voltar das configurações: só sai quando o passo muda ou o atalho abre.
    var erroPasso by rememberSaveable { mutableStateOf<String?>(null) }
    var passoDoErro by rememberSaveable { mutableStateOf<Int?>(null) }
    var erroLigar by rememberSaveable { mutableStateOf<String?>(null) }
    var erroLoja by rememberSaveable { mutableStateOf<String?>(null) }
    // Janela de avisos aberta por este botão: segura o segundo toque se a tela recriar sem passar por ON_RESUME (andResume = false).
    // Se voltar ou relançar passando por ON_RESUME (ou quando a janela responde), volta para false para o botão nunca nascer preso.
    var perguntandoAvisos by rememberSaveable { mutableStateOf(false) }

    val atualizarEstados: suspend () -> Unit = {
        val snapshot = lerEstadoRoboGuia(context, settings)
        termoAceito = snapshot.termoAceito
        notificacoesLiberadas = snapshot.notificacoesLiberadas
        servicoConectado = snapshot.servicoConectado
        pausado = snapshot.pausado
        whatsappBusinessInstalado = snapshot.whatsappBusinessInstalado
        avisosLigados = snapshot.avisosLigados
        acaoAvisos = snapshot.acaoAvisos
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // repeatOnLifecycle(RESUMED) abaixo já executa atualizarEstados() imediatamente ao entrar em RESUMED.
                perguntandoAvisos = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(lifecycleOwner, context, tentativaLicenca) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                atualizarEstados()
                val lida = lerLicencaAtiva(appContext)
                licencaAtiva = lida
                licencaErro = lida == null
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    val sdk = Build.VERSION.SDK_INT
    val androidSuportado = isAndroidSupportedForRobot()

    val progresso = calcularProgressoRoboGuia(
        EstadoRoboGuia(
            termo = termoAceito,
            notificacoes = notificacoesLiberadas,
            servico = servicoConectado,
            pausado = pausado,
            licencaAtiva = licencaAtiva,
            whatsappBusinessInstalado = whatsappBusinessInstalado,
            androidSuportado = androidSuportado,
        ),
    )

    LaunchedEffect(whatsappBusinessInstalado) {
        if (whatsappBusinessInstalado) erroLoja = null
    }

    LaunchedEffect(progresso.estadoFinal) {
        if (progresso.estadoFinal != EstadoFinalRoboGuia.PRONTO_PARA_LIGAR) {
            erroLigar = null
        }
    }

    LaunchedEffect(actionState.resultadoTermo, visitId) {
        val entrega = actionState.resultadoTermo ?: return@LaunchedEffect
        actionState.resultadoTermo = null
        if (entrega.visitId != visitId) return@LaunchedEffect
        termoAceito = entrega.value.first
        pausado = entrega.value.second
        erroPasso = null
    }

    LaunchedEffect(actionState.erroTermo, visitId) {
        val entrega = actionState.erroTermo ?: return@LaunchedEffect
        actionState.erroTermo = null
        if (entrega.visitId != visitId) return@LaunchedEffect
        if (progresso.passoAtual == entrega.value.second) {
            erroPasso = entrega.value.first
            passoDoErro = entrega.value.second
        }
    }

    LaunchedEffect(actionState.resultadoLigar, visitId) {
        val entrega = actionState.resultadoLigar ?: return@LaunchedEffect
        actionState.resultadoLigar = null
        if (entrega.visitId != visitId) return@LaunchedEffect
        val resultado = entrega.value
        termoAceito = resultado.termo
        notificacoesLiberadas = resultado.notificacoes
        servicoConectado = resultado.servico
        pausado = resultado.pausado
        licencaAtiva = resultado.licencaAtiva
        whatsappBusinessInstalado = resultado.whatsappBusinessInstalado
        erroLigar = resultado.erro
    }

    LaunchedEffect(actionState.erroLigar, visitId) {
        val entrega = actionState.erroLigar ?: return@LaunchedEffect
        actionState.erroLigar = null
        if (entrega.visitId != visitId) return@LaunchedEffect
        if (progresso.estadoFinal == EstadoFinalRoboGuia.PRONTO_PARA_LIGAR) {
            erroLigar = entrega.value
        }
    }

    LaunchedEffect(progresso.passoAtual, androidSuportado) {
        if (passoDoErro != progresso.passoAtual) erroPasso = null
        if (androidSuportado && progresso.passoAtual == 3) {
            if (!demorandoConectar) {
                withContext(Dispatchers.IO) { AppStartup.rebindListener(appContext) }
                delay(REBIND_WAIT_MS)
                demorandoConectar = true
            }
        } else {
            demorandoConectar = false
        }
    }

    val notificationSettingsTapGuard = remember { AtomicLong(-1L) }
    val appDetailsTapGuard = remember { AtomicLong(-1L) }
    val storeTapGuard = remember { AtomicLong(-1L) }

    val abrirAcessoNotificacoes = {
        if (tryAcquireTapWindow(notificationSettingsTapGuard, SystemClock.elapsedRealtime())) {
            val abriu = abrirConfiguracao(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            erroPasso = if (abriu) null else NOTIFICATION_SETTINGS_FALLBACK
            passoDoErro = progresso.passoAtual
        }
    }
    val abrirInformacoesApp = {
        if (tryAcquireTapWindow(appDetailsTapGuard, SystemClock.elapsedRealtime())) {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            )
            val abriu = abrirConfiguracao(context, intent)
            erroPasso = if (abriu) null else APP_DETAILS_SETTINGS_FALLBACK
            passoDoErro = progresso.passoAtual
        }
    }
    val abrirLojaBusiness = {
        if (tryAcquireTapWindow(storeTapGuard, SystemClock.elapsedRealtime())) {
            val abriu = abrirLojaWhatsAppBusiness(context)
            erroLoja = if (abriu) null else WHATSAPP_STORE_FALLBACK
        }
    }

    // Avisos no celular (spec A): na instalação nova a pergunta vem junto de "Ligar o robô agora", com a frase aprovada.
    var aguardandoAvisos by rememberSaveable { mutableStateOf(false) }
    // Liga o robô (depois da pergunta de avisos, se houve). Roda a partir do botão ou da resposta da janela de permissão.
    val ligarRobo: () -> Unit = ligar@{
        if (actionState.ligandoRobo) return@ligar
        val token = actionState.nextLigarToken()
        actionState.ligandoRobo = true
        actionState.resultadoLigar = null
        actionState.erroLigar = null
        erroLigar = null
        try {
            val job = scope.launch {
                try {
                    val resultado = finishDespiteRotation {
                        withContext(Dispatchers.IO) {
                            val activation = ActivationRuntime.get(appContext).also { it.initialize() }
                            val licenca = activation.view().automationAllowed
                            val permissao = lerNotificacoesLiberadas(appContext)
                            val termo = settings.operationalEnabled
                            val whatsappBusiness = isWhatsAppBusinessInstalled(appContext)
                            val suportado = isAndroidSupportedForRobot()
                            val motivo = motivoNaoPodeLigarRobo(
                                termoAceito = termo,
                                notificacoesLiberadas = permissao,
                                licencaAtiva = licenca,
                                whatsappBusinessInstalado = whatsappBusiness,
                                androidSuportado = suportado,
                            )
                            if (podeLigarRobo(termo, permissao, licenca, whatsappBusiness, suportado)) {
                                roboGuiaAntesDeLigarHook()
                                settings.setPausedByOwner(appContext, false)
                                CopiaLimpezaPendente.dispensarPendenciaRobo(db ?: AppDatabase.openInstanceOrNull())
                                RobotWatchdog.ensureArmed(appContext)
                                KeepAlive.start(appContext)
                                LigarRoboResultado(
                                    termo = termo,
                                    notificacoes = permissao,
                                    servico = settings.listenerConnected,
                                    pausado = settings.paused,
                                    licencaAtiva = licenca,
                                    whatsappBusinessInstalado = whatsappBusiness,
                                    erro = null,
                                )
                            } else {
                                val mensagem = when (motivo) {
                                    MotivoNaoPodeLigarRobo.ANDROID_NAO_SUPORTADO ->
                                        UNSUPPORTED_ANDROID_ROBOT_MESSAGE
                                    MotivoNaoPodeLigarRobo.FALTA_ATIVACAO ->
                                        "Ative o aparelho primeiro."
                                    MotivoNaoPodeLigarRobo.FALTA_WHATSAPP_BUSINESS ->
                                        "Instale o WhatsApp Business para o robô responder."
                                    MotivoNaoPodeLigarRobo.FALTA_PASSO_A_PASSO, null ->
                                        "Termine os passos acima antes de ligar o robô."
                                }
                                LigarRoboResultado(
                                    termo = termo,
                                    notificacoes = permissao,
                                    servico = settings.listenerConnected,
                                    pausado = settings.paused,
                                    licencaAtiva = licenca,
                                    whatsappBusinessInstalado = whatsappBusiness,
                                    erro = mensagem,
                                )
                            }
                        }
                    }
                    actionState.resultadoLigar = RoboGuiaVisitDelivery(visitId, resultado)
                    termoAceito = resultado.termo
                    notificacoesLiberadas = resultado.notificacoes
                    servicoConectado = resultado.servico
                    pausado = resultado.pausado
                    licencaAtiva = resultado.licencaAtiva
                    whatsappBusinessInstalado = resultado.whatsappBusinessInstalado
                    erroLigar = resultado.erro
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    val mensagem = "Não foi possível ligar agora. Tente de novo."
                    actionState.erroLigar = RoboGuiaVisitDelivery(visitId, mensagem)
                    erroLigar = mensagem
                } finally {
                    actionState.releaseLigar(token)
                }
            }
            job.invokeOnCompletion { actionState.releaseLigar(token) }
        } catch (failure: Throwable) {
            actionState.releaseLigar(token)
            throw failure
        }
    }

    val finalizarPerguntaAvisos: () -> Unit = {
        // Qualquer resposta (Permitir, Não permitir, fechar ou falha ao abrir a janela) liga o robô: o aviso é um extra, nunca uma exigência.
        perguntandoAvisos = false
        if (aguardandoAvisos) {
            aguardandoAvisos = false
            ligarRobo()
        }
    }
    val perguntarAvisos = rememberAskAlertsPermission(
        onLaunchFailed = finalizarPerguntaAvisos,
        onAnswered = finalizarPerguntaAvisos,
    )

    val passosPermissao = remember(sdk) {
        notificationAccessSteps(NotificationAccessProblem.PERMISSION_MISSING, sdk)
    }
    val passosDesconectado = remember(sdk) {
        notificationAccessSteps(NotificationAccessProblem.DISCONNECTED, sdk)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            GuiaBackRow(onBack = onBack, enabled = !backBlocked)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val titulo = "Ligar o robô do WhatsApp"
                    val density = LocalDensity.current
                    val measurer = rememberTextMeasurer()
                    val baseStyle = MaterialTheme.typography.headlineMedium
                    val availablePx = constraints.maxWidth
                    val titleStyle = remember(titulo, baseStyle, availablePx, density, measurer) {
                        estiloSemPartirPalavra(titulo, baseStyle, availablePx, measurer)
                    }
                    Text(
                        text = titulo,
                        style = titleStyle,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                if (!androidSuportado) {
                    Spacer(Modifier.height(16.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = GuiaCardShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                        shadowElevation = 0.dp,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Robô indisponível neste Android",
                                fontSize = 17.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Text(
                                text = UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onBack,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp),
                        shape = GuiaButtonShape,
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                    ) {
                        Text(
                            text = "Voltar",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(24.dp))
                    Spacer(Modifier.navigationBarsPadding())
                } else {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "3 passos rápidos. Leva 1 minuto.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(16.dp))
                GuiaProgressHeader(
                    states = progresso.estados,
                    currentStep = progresso.passoAtual,
                )

                Spacer(Modifier.height(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (progresso.estadoFinal == EstadoFinalRoboGuia.RESPONDENDO) {
                        GuiaAllDoneBannerCard(
                            title = "Pronto! O robô está respondendo seus clientes.",
                        )
                    }

                    NumeroBarbeariaCard(
                        mostrarBotaoInstalar = !whatsappBusinessInstalado &&
                            progresso.estadoFinal != EstadoFinalRoboGuia.PRECISA_WHATSAPP_BUSINESS,
                        erroLoja = erroLoja,
                        onInstalarWhatsAppBusiness = abrirLojaBusiness,
                    )

                    GuiaStepCard(
                        number = 1,
                        title = "Aceitar o termo do robô",
                        explanation = "Ao aceitar, o robô poderá ler as notificações do WhatsApp Business e responder quem escrever para marcar horário. Quem você bloquear em Clientes não recebe resposta. Você pode pausar quando quiser.",
                        state = progresso.passo1,
                        errorMessage = if (progresso.passoAtual == 1) erroPasso else null,
                        actionContent = {
                            GuiaPrimaryStepButton(
                                label = "Aceito",
                                enabled = !actionState.salvandoTermo,
                                onClick = aceito@{
                                    if (actionState.salvandoTermo) return@aceito
                                    val token = actionState.nextTermoToken()
                                    actionState.salvandoTermo = true
                                    actionState.resultadoTermo = null
                                    actionState.erroTermo = null
                                    try {
                                        val job = scope.launch {
                                            try {
                                                val (atualizado, pausadoAgora) = finishDespiteRotation {
                                                    withContext(Dispatchers.IO) {
                                                        settings.operationalEnabled = true
                                                        CopiaLimpezaPendente.dispensarPendenciaRobo(db ?: AppDatabase.openInstanceOrNull())
                                                        settings.operationalEnabled to settings.paused
                                                    }
                                                }
                                                actionState.resultadoTermo = RoboGuiaVisitDelivery(visitId, atualizado to pausadoAgora)
                                                termoAceito = atualizado
                                                pausado = pausadoAgora
                                                erroPasso = null
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                val mensagem = "Não foi possível salvar agora. Tente de novo."
                                                actionState.erroTermo = RoboGuiaVisitDelivery(visitId, mensagem to progresso.passoAtual)
                                                erroPasso = mensagem
                                                passoDoErro = progresso.passoAtual
                                            } finally {
                                                actionState.releaseTermo(token)
                                            }
                                        }
                                        job.invokeOnCompletion { actionState.releaseTermo(token) }
                                    } catch (failure: Throwable) {
                                        actionState.releaseTermo(token)
                                        throw failure
                                    }
                                },
                            )
                        },
                    )

                    GuiaStepCard(
                        number = 2,
                        title = "Liberar as notificações",
                        explanation = "Na lista que vai abrir, ligue o Salão em Dia e toque em Permitir. Assim o robô consegue ver as mensagens do WhatsApp.",
                        state = progresso.passo2,
                        errorMessage = if (progresso.passoAtual == 2) erroPasso else null,
                        actionContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                GuiaPrimaryStepButton(
                                    label = "Abrir acesso a notificações",
                                    onClick = abrirAcessoNotificacoes,
                                )
                                if (sdk >= 33) {
                                    AjudaDiscretaCard(
                                        titulo = "Apareceu “Acesso negado ao app”?",
                                        passos = passosPermissao,
                                    ) {
                                        TextButton(
                                            onClick = abrirInformacoesApp,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp),
                                        ) {
                                            Text(
                                                text = "Abrir informações do app",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )

                    GuiaStepCard(
                        number = 3,
                        title = "Conectar o serviço",
                        explanation = "Aguarde o celular conectar o robô às notificações do WhatsApp.",
                        state = progresso.passo3,
                        errorMessage = if (progresso.passoAtual == 3) erroPasso else null,
                        actionContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = "Conferindo a conexão…",
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                }
                                if (demorandoConectar) {
                                    AjudaDiscretaCard(
                                        titulo = notificationAccessTitle(NotificationAccessProblem.DISCONNECTED),
                                        passos = passosDesconectado,
                                    )
                                    GuiaPrimaryStepButton(
                                        label = "Abrir acesso a notificações",
                                        onClick = abrirAcessoNotificacoes,
                                    )
                                }
                            }
                        },
                    )
                    when (progresso.estadoFinal) {
                        EstadoFinalRoboGuia.CONFERINDO_ATIVACAO -> {
                            if (licencaErro) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = GuiaCardShape,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                                    shadowElevation = 0.dp,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Text(
                                            text = "Não foi possível conferir a ativação do aparelho.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        )
                                        OutlinedButton(
                                            onClick = {
                                                licencaErro = false
                                                tentativaLicenca++
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp),
                                            shape = GuiaButtonShape,
                                            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                containerColor = MaterialTheme.colorScheme.surface,
                                                contentColor = MaterialTheme.colorScheme.onSurface,
                                            ),
                                        ) {
                                            Text(
                                                text = "Tentar de novo",
                                                style = MaterialTheme.typography.titleMedium,
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                    }
                                }
                            } else {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = GuiaCardShape,
                                    color = GuiaCardDoneBackground,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    shadowElevation = 0.dp,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = "Conferindo a ativação do aparelho…",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        )
                                    }
                                }
                            }
                        }

                        EstadoFinalRoboGuia.PRECISA_ATIVACAO -> {
                            AcaoFinalRoboCard(
                                titulo = "Ative o aparelho primeiro",
                                explicacao = "Os 3 passos estão prontos, mas falta ativar este aparelho para o robô poder responder.",
                                erro = null,
                                rotuloBotao = "Ativar o aparelho",
                                botaoHabilitado = true,
                                onClick = {
                                    when {
                                        onOpenActivation != null -> onOpenActivation()
                                        onProximo != null -> onProximo(EtapaInstalacao.ATIVACAO)
                                        else -> onBack()
                                    }
                                },
                            )
                        }

                        EstadoFinalRoboGuia.PRECISA_WHATSAPP_BUSINESS -> {
                            AcaoFinalRoboCard(
                                titulo = "Instale o WhatsApp Business para o robô responder",
                                explicacao = "Os 3 passos estão prontos, mas o robô só funciona com o WhatsApp Business instalado neste celular.",
                                erro = erroLoja,
                                rotuloBotao = "Instalar WhatsApp Business",
                                botaoHabilitado = true,
                                onClick = abrirLojaBusiness,
                            )
                        }

                        EstadoFinalRoboGuia.PRONTO_PARA_LIGAR -> {
                            AcaoFinalRoboCard(
                                titulo = "Falta só ligar o robô.",
                                explicacao = "Os 3 passos estão prontos, mas o robô ainda está pausado. Toque abaixo para começar a responder quem escrever no WhatsApp Business.",
                                erro = erroLigar,
                                rotuloBotao = "Ligar o robô agora",
                                botaoHabilitado = !actionState.ligandoRobo && !perguntandoAvisos,
                                avisoAntesDoBotao = if (acaoAvisos == AlertsAction.ASK) AVISO_PERGUNTA_NOTIFICACAO else null,
                                onClick = {
                                    if (perguntandoAvisos) {
                                        // Segundo toque antes de a janela aparecer: a pergunta já foi feita.
                                    } else if (acaoAvisos == AlertsAction.ASK) {
                                        // O celular vai perguntar. Liga o robô qualquer que seja a resposta (veja `perguntarAvisos`).
                                        aguardandoAvisos = true
                                        perguntandoAvisos = true
                                        perguntarAvisos()
                                    } else {
                                        ligarRobo()
                                    }
                                },
                            )
                        }

                        EstadoFinalRoboGuia.EM_ANDAMENTO,
                        EstadoFinalRoboGuia.RESPONDENDO,
                        EstadoFinalRoboGuia.ANDROID_NAO_SUPORTADO,
                        -> Unit
                    }

                    CuidadosWhatsAppCard()
                }

                val mostrarBotaoFinal = progresso.tudoPronto && etapasPendentes != null
                if (!mostrarBotaoFinal) {
                    Spacer(Modifier.height(24.dp))
                    Spacer(Modifier.navigationBarsPadding())
                } else {
                    Spacer(Modifier.height(16.dp))
                }
                }
            }
        }

        if (progresso.tudoPronto && etapasPendentes != null) {
            val proxima = if (onProximo != null) proximaEtapa(etapasPendentes, atual = EtapaInstalacao.ROBO) else null
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .safeBottomBarPadding()
                    .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 24.dp),
            ) {
                GuiaPrimaryStepButton(
                    label = rotuloBotaoFinal(proxima),
                    onClick = {
                        if (proxima != null && onProximo != null) {
                            onProximo(proxima)
                        } else {
                            onBack()
                        }
                    },
                )
            }
        }
    }
}

internal data class LigarRoboResultado(
    val termo: Boolean,
    val notificacoes: Boolean,
    val servico: Boolean,
    val pausado: Boolean,
    val licencaAtiva: Boolean,
    val whatsappBusinessInstalado: Boolean,
    val erro: String?,
)

internal data class RoboGuiaVisitDelivery<T>(
    val visitId: String,
    val value: T,
)

/**
 * Estado em memória das ações assíncronas de [RoboGuiaScreen], mantido num [ViewModel] da [ComponentActivity].
 * Assim, girar durante `finishDespiteRotation` segura o botão enquanto a gravação corre, mas garante volta a `false`
 * e entrega do resultado/erro assim que ela termina — e nunca nasce preso após morte de processo.
 * As entregas carregam o `visitId` da tela para que Voltar + reabrir nunca exiba resultado ou erro da visita anterior.
 */
internal class RoboGuiaActionState {
    var salvandoTermo: Boolean by mutableStateOf(false)
    var ligandoRobo: Boolean by mutableStateOf(false)
    var resultadoTermo: RoboGuiaVisitDelivery<Pair<Boolean, Boolean>>? by mutableStateOf(null)
    var erroTermo: RoboGuiaVisitDelivery<Pair<String, Int?>>? by mutableStateOf(null)
    var resultadoLigar: RoboGuiaVisitDelivery<LigarRoboResultado>? by mutableStateOf(null)
    var erroLigar: RoboGuiaVisitDelivery<String>? by mutableStateOf(null)

    private val lock = Any()
    private var termoToken: Long = 0L
    private var ligarToken: Long = 0L
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun nextTermoToken(): Long = synchronized(lock) { ++termoToken }

    fun nextLigarToken(): Long = synchronized(lock) { ++ligarToken }

    fun releaseTermo(token: Long) {
        runOnMain {
            val matches = synchronized(lock) { termoToken == token }
            if (matches && salvandoTermo) salvandoTermo = false
        }
    }

    fun releaseLigar(token: Long) {
        runOnMain {
            val matches = synchronized(lock) { ligarToken == token }
            if (matches && ligandoRobo) ligandoRobo = false
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

internal class RoboGuiaActionViewModel : ViewModel() {
    val state: RoboGuiaActionState = RoboGuiaActionState()
}

private val roboGuiaActionViewModelFactory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass == RoboGuiaActionViewModel::class.java) {
            return RoboGuiaActionViewModel() as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: $modelClass")
    }
}

private fun Context.findRoboGuiaActivity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        val base = current.baseContext
        if (base === current) break
        current = base
    }
    return current as? ComponentActivity
}

@Composable
private fun rememberRoboGuiaActionState(): RoboGuiaActionState {
    val context = LocalContext.current
    val activity = remember(context) { context.findRoboGuiaActivity() }
    return remember(activity) {
        if (activity != null) {
            ViewModelProvider(activity, roboGuiaActionViewModelFactory)[RoboGuiaActionViewModel::class.java].state
        } else {
            RoboGuiaActionState()
        }
    }
}

/** O cuidado do dia a dia com o WhatsApp Business (spec E): a frase aprovada, sem acréscimo. */
@Composable
private fun CuidadosWhatsAppCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Text(
            text = GUIA_CUIDADOS_WHATSAPP,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        )
    }
}

@Composable
private fun AcaoFinalRoboCard(
    titulo: String,
    explicacao: String,
    erro: String?,
    rotuloBotao: String,
    botaoHabilitado: Boolean,
    onClick: () -> Unit,
    /** Frase logo acima do botão (ex.: a pergunta de avisos). `null` = nada. */
    avisoAntesDoBotao: String? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = titulo,
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = explicacao,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!erro.isNullOrBlank()) {
                Text(
                    text = erro,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
            }
            if (!avisoAntesDoBotao.isNullOrBlank()) {
                Text(
                    text = avisoAntesDoBotao,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            GuiaPrimaryStepButton(
                label = rotuloBotao,
                enabled = botaoHabilitado,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun AjudaDiscretaCard(
    titulo: String,
    passos: List<String>,
    rodape: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = GuiaCardFutureBackground,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = titulo,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            passos.forEachIndexed { index, passo ->
                Text(
                    text = "${index + 1}. $passo",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (rodape != null) {
                rodape()
            }
        }
    }
}

@Composable
private fun NumeroBarbeariaCard(
    mostrarBotaoInstalar: Boolean,
    erroLoja: String?,
    onInstalarWhatsAppBusiness: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Use um número só do salão",
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(
                text = "O robô responde todo mundo que escrever no WhatsApp Business deste celular. Use um chip só do salão, não o seu número pessoal, para a família e os amigos não receberem o menu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Para o WhatsApp confiar no número: use um chip que já tenha algum tempo de uso, preencha o perfil do salão no Business e nunca use este número para mandar propaganda em massa.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (mostrarBotaoInstalar) {
                Spacer(Modifier.height(2.dp))
                if (!erroLoja.isNullOrBlank()) {
                    Text(
                        text = erroLoja,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
                OutlinedButton(
                    onClick = onInstalarWhatsAppBusiness,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shape = GuiaButtonShape,
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Text(
                        text = "Instalar WhatsApp Business",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

private fun lerNotificacoesLiberadas(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

internal fun isWhatsAppBusinessInstalled(context: Context): Boolean =
    com.barberflow.app.messaging.isWhatsAppBusinessInstalled(context)

internal fun whatsAppBusinessStoreIntents(): List<Intent> = listOf(
    Intent(Intent.ACTION_VIEW, Uri.parse(WHATSAPP_BUSINESS_MARKET_URI)),
    Intent(Intent.ACTION_VIEW, Uri.parse(WHATSAPP_BUSINESS_PLAY_WEB_URI)),
)

internal fun abrirLojaWhatsAppBusiness(context: Context): Boolean {
    for (intent in whatsAppBusinessStoreIntents()) {
        if (abrirConfiguracao(context, intent)) return true
    }
    return false
}

private suspend fun lerLicencaAtiva(context: Context): Boolean? = withContext(Dispatchers.IO) {
    val appContext = context.applicationContext ?: context
    try {
        ActivationRuntime.get(appContext).also { it.initialize() }.view().automationAllowed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

private fun abrirConfiguracao(context: Context, intent: Intent): Boolean =
    startSettingsActivitySafely(context, intent)
