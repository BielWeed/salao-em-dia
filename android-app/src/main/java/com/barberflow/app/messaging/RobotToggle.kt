package com.barberflow.app.messaging

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.MotivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.motivoNaoPodeLigarRobo
import com.barberflow.app.instalacao.podeLigarRobo

/**
 * O que a chave geral do robô respondeu. [mensagem] é o texto para o dono. [aviso] verdadeiro: a tela mostra como aviso
 * (não deu para ligar, ou ligou mas falta o serviço de notificações); falso: é a confirmação normal ("Robô ligado.").
 */
internal data class ResultadoRobo(val mensagem: String, val aviso: Boolean)

/**
 * A chave geral do robô num lugar só (Instalação e Clientes escrevem pela mesma porta). É exatamente o que a Instalação
 * fazia ao tocar na chave, com os mesmos textos: a mesma escrita em `paused` (que também zera as quedas e apaga o aviso de
 * parada), o vigia e o serviço em primeiro plano do APK. Nunca mexe no termo aceito (`operationalEnabled`) nem em
 * `bot_settings.paused`. Ao desligar, grava a pausa ANTES de chamar [KeepAlive.stop] para que um início ainda pendente
 * do serviço em primeiro plano se encerre sozinho após cumprir `startForeground`.
 *
 * Lê licença, permissão e preferências: chamar só FORA da thread principal (`host.execute` já roda em Dispatchers.IO).
 * [ligarRobo] é `suspend` porque a ativação se inicializa em corrotina.
 */
internal fun desligarRobo(context: Context): ResultadoRobo {
    val app = context.applicationContext ?: context
    MessagingSettings(app).setPausedByOwner(app, true)
    KeepAlive.stop(app)
    return ResultadoRobo("Automação pausada.", aviso = false)
}

internal const val LIGAR_ROBO_DESCONECTADO_MESSAGE =
    "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”."

/**
 * Liga o robô só se todos os pré-requisitos estão de pé (a mesma regra do guia "Ligar o robô"). Com o serviço de
 * notificações desconectado liga mesmo assim, mas avisa que o robô não responde até reconectar. Na distribuição da Play o
 * `KeepAlive` é um no-op: ligar nunca inicia o serviço em primeiro plano. Repetir é seguro: ligar duas vezes dá a mesma
 * resposta e o vigia só se arma se ainda não houver um.
 */
internal suspend fun ligarRobo(
    context: Context,
    db: AppDatabase? = AppDatabase.openInstanceOrNull(),
): ResultadoRobo {
    val settings = MessagingSettings(context)
    val activation = ActivationRuntime.get(context).also { it.initialize() }
    val permission = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    val licencaAtiva = activation.view().automationAllowed
    val whatsappBusinessInstalado = isWhatsAppBusinessInstalled(context)
    val androidSuportado = isAndroidSupportedForRobot()
    if (!podeLigarRobo(settings.operationalEnabled, permission, licencaAtiva, whatsappBusinessInstalado, androidSuportado)) {
        val motivo = motivoNaoPodeLigarRobo(
            termoAceito = settings.operationalEnabled,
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
        return ResultadoRobo(texto, aviso = true)
    }
    // Lido ANTES de religar, como a Instalação sempre fez: a decisão do texto não depende do que o religar grava.
    val servicoConectado = settings.listenerConnected
    settings.setPausedByOwner(context, false)
    CopiaLimpezaPendente.dispensarPendenciaRobo(db)
    RobotWatchdog.ensureArmed(context)
    KeepAlive.start(context)
    return if (servicoConectado) {
        ResultadoRobo("Robô ligado.", aviso = false)
    } else {
        ResultadoRobo(
            LIGAR_ROBO_DESCONECTADO_MESSAGE,
            aviso = true,
        )
    }
}
