package com.barberflow.app.messaging

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.MotivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.motivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.podeLigarRobo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * O que a chave geral do robô respondeu. [mensagem] é o texto para o dono. [aviso] verdadeiro: a tela mostra como aviso
 * (não deu para ligar, ou ligou mas falta o serviço de notificações); falso: é a confirmação normal ("Robô ligado.").
 */
internal data class ResultadoRobo(val mensagem: String, val aviso: Boolean)

/**
 * Serializa ligar e desligar pela chave geral. Hierarquia estrita: [robotToggleMutex] é sempre a trava mais externa
 * (nunca adquirida dentro de `operationalLock`, `alarmLock`, `KEEP_ALIVE_LOCK` ou [KeepAlive.startStopLock]).
 */
private val robotToggleMutex = Mutex()

/**
 * A chave geral do robô num lugar só (Instalação e Clientes escrevem pela mesma porta). É exatamente o que a Instalação
 * fazia ao tocar na chave, com os mesmos textos: a mesma escrita em `paused` (que também zera as quedas e apaga o aviso de
 * parada), o vigia e o serviço em primeiro plano do APK. Nunca mexe no termo aceito (`operationalEnabled`) nem em
 * `bot_settings.paused`. Ao desligar, grava a pausa ANTES de chamar [KeepAlive.stop] para que um início ainda pendente
 * do serviço em primeiro plano se encerre sozinho após cumprir `startForeground`.
 *
 * Lê licença, permissão e preferências: chamar só FORA da thread principal (`host.execute` já roda em Dispatchers.IO).
 * Serializada com [ligarRobo] por [robotToggleMutex].
 */
internal suspend fun desligarRobo(context: Context): ResultadoRobo = robotToggleMutex.withLock {
    val app = context.applicationContext ?: context
    MessagingSettings(app).setPausedByOwner(app, true)
    KeepAlive.stop(app)
    ResultadoRobo("Automação pausada.", aviso = false)
}

internal const val LIGAR_ROBO_DESCONECTADO_MESSAGE =
    "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”."

/**
 * Retrato detalhado da tentativa de ligar o robô via [ligarRoboDetalhado], permitindo que o guia "Ligar o robô"
 * reutilize exatamente a mesma porta de [ligarRobo] sem duplicar validações ou tratamento de flags do [KeepAlive].
 */
internal data class LigarRoboExecucao(
    val resultado: ResultadoRobo,
    val ligou: Boolean,
    val termo: Boolean,
    val notificacoes: Boolean,
    val servico: Boolean,
    val pausado: Boolean,
    val licencaAtiva: Boolean,
    val whatsappBusinessInstalado: Boolean,
)

/**
 * Liga o robô só se todos os pré-requisitos estão de pé (a mesma regra do guia "Ligar o robô"). Com o serviço de
 * notificações desconectado liga mesmo assim, mas avisa que o robô não responde até reconectar. Na distribuição da Play o
 * `KeepAlive` é um no-op: ligar nunca inicia o serviço em primeiro plano. Repetir é seguro: ligar duas vezes dá a mesma
 * resposta e o vigia só se arma se ainda não houver um.
 *
 * Serializada com [desligarRobo] por [robotToggleMutex]. Após validar os pré-requisitos (com `activation.initialize()`
 * ainda cancelável), [beforeEnable] e a gravação rodam em [NonCancellable]. [beforeEnable] só executa quando
 * [podeLigarRobo] devolve `true`, imediatamente antes de `settings.setPausedByOwner(app, false)`. As marcas de licença
 * do KeepAlive são limpas antes de [RobotWatchdog.ensureArmed] e [KeepAlive.start] para não sobrescrever uma parada por
 * licença gravada durante `start()`; em falha permanente do modo "robô ligado" com [KeepAlive] ativo, arma o vigia sem
 * reiniciar em loop.
 */
internal suspend fun ligarRoboDetalhado(
    context: Context,
    db: AppDatabase? = AppDatabase.openInstanceOrNull(),
    beforeEnable: () -> Unit = {},
): LigarRoboExecucao = robotToggleMutex.withLock {
    val app = context.applicationContext ?: context
    val settings = MessagingSettings(app)
    val activation = ActivationRuntime.get(app).also { it.initialize() }
    val permission = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
    val termo = settings.operationalEnabled
    val licencaAtiva = activation.view().automationAllowed
    val whatsappBusinessInstalado = isWhatsAppBusinessInstalled(app)
    val androidSuportado = isAndroidSupportedForRobot()
    if (!podeLigarRobo(termo, permission, licencaAtiva, whatsappBusinessInstalado, androidSuportado)) {
        val motivo = motivoNaoPodeLigarRobo(
            termoAceito = termo,
            notificacoesLiberadas = permission,
            licencaAtiva = licencaAtiva,
            whatsappBusinessInstalado = whatsappBusinessInstalado,
            androidSuportado = androidSuportado,
        )
        val texto = when (motivo) {
            MotivoNaoPodeLigarRobo.ANDROID_NAO_SUPORTADO -> UNSUPPORTED_ANDROID_ROBOT_MESSAGE
            MotivoNaoPodeLigarRobo.FALTA_ATIVACAO -> "Ative o aparelho primeiro."
            MotivoNaoPodeLigarRobo.FALTA_WHATSAPP_BUSINESS -> "Instale o WhatsApp Business para o robô responder."
            MotivoNaoPodeLigarRobo.FALTA_PASSO_A_PASSO, null -> "Termine o passo a passo “Ligar o robô”."
        }
        return@withLock LigarRoboExecucao(
            resultado = ResultadoRobo(texto, aviso = true),
            ligou = false,
            termo = termo,
            notificacoes = permission,
            servico = settings.listenerConnected,
            pausado = settings.paused,
            licencaAtiva = licencaAtiva,
            whatsappBusinessInstalado = whatsappBusinessInstalado,
        )
    }
    // Lido ANTES de religar, como a Instalação sempre fez: a decisão do texto não depende do que o religar grava.
    val servicoConectado = settings.listenerConnected
    val habilitou = withContext(NonCancellable) {
        val shouldStartKeepAlive: Boolean? = CopiaLimpezaPendente.dispensarPendenciaRoboApos<Boolean?>(
            db = db,
            deveDispensar = { it != null },
        ) {
            if (!settings.operationalEnabled) return@dispensarPendenciaRoboApos null
            beforeEnable()
            settings.setPausedByOwner(app, false)
            val keepAliveEnabled = KeepAlive.enabled()
            val watchState = RobotWatchState(app)
            if (!keepAliveEnabled) {
                watchState.clearKeepAliveRetryFlags()
            }
            val permanentFailure = if (keepAliveEnabled) watchState.keepAliveSnapshot().permanentFailure else false
            val willStart = keepAliveEnabled && !permanentFailure
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = false,
                stoppedForUnconfirmedClock = false,
                startRefused = if (!willStart) false else null,
            )
            willStart
        }
        if (shouldStartKeepAlive == null) return@withContext false
        RobotWatchdog.ensureArmed(app)
        if (shouldStartKeepAlive) {
            KeepAlive.start(app)
        }
        true
    }
    if (!habilitou) {
        return@withLock LigarRoboExecucao(
            resultado = ResultadoRobo("Termine o passo a passo “Ligar o robô”.", aviso = true),
            ligou = false,
            termo = false,
            notificacoes = permission,
            servico = servicoConectado,
            pausado = settings.paused,
            licencaAtiva = licencaAtiva,
            whatsappBusinessInstalado = whatsappBusinessInstalado,
        )
    }
    val pausadoAgora = settings.paused
    val resultado = if (servicoConectado) {
        ResultadoRobo("Robô ligado.", aviso = false)
    } else {
        ResultadoRobo(
            LIGAR_ROBO_DESCONECTADO_MESSAGE,
            aviso = true,
        )
    }
    LigarRoboExecucao(
        resultado = resultado,
        ligou = true,
        termo = termo,
        notificacoes = permission,
        servico = servicoConectado,
        pausado = pausadoAgora,
        licencaAtiva = licencaAtiva,
        whatsappBusinessInstalado = whatsappBusinessInstalado,
    )
}

/**
 * Mesma operação de [ligarRoboDetalhado], devolvendo apenas a mensagem/aviso exibidos pelas chaves gerais de
 * Instalação e Clientes.
 */
internal suspend fun ligarRobo(
    context: Context,
    db: AppDatabase? = AppDatabase.openInstanceOrNull(),
): ResultadoRobo = ligarRoboDetalhado(context, db).resultado
