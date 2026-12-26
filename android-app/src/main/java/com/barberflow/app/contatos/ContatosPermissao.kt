package com.barberflow.app.contatos

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * A permissão de LER os contatos do celular (nunca de gravar). O app só pergunta ao Android quando a dona toca em
 * "Continuar" ou em "Tentar de novo": abrir a tela, voltar ao app e abrir as configurações nunca perguntam.
 */

/** Por qual porta a dona chegou: trazer clientes (07) ou bloquear contatos (07b). O pedido é o mesmo; muda só o texto. */
internal enum class ContatosCaminho { TRAZER, BLOQUEAR }

internal enum class ContatosPermissaoTela {
    /** 07 / 07b: explica para que serve, ANTES de o Android perguntar. */
    EXPLICACAO,

    /** 08: o Android ainda deixa perguntar de novo. */
    NEGOU_UMA_VEZ,

    /** 08b: o Android não pergunta mais; só as configurações do app no celular resolvem. */
    NEGOU_DE_VEZ,

    /** A permissão está dada: a lista de contatos abre. */
    LIBERADA,
}

/**
 * Qual tela mostrar quando a dona ACABA de chegar. Já deu a permissão: a lista abre direto. Já pediu antes e o Android não
 * quer mais perguntar (negou de vez, ou deu e tirou nas configurações): direto aos passos das configurações. Qualquer outro
 * caso começa na explicação, mesmo quem negou uma vez antes: a explicação vem sempre antes de um novo pedido.
 */
internal fun telaAoEntrar(concedida: Boolean, pediuAntes: Boolean, podePerguntarDeNovo: Boolean): ContatosPermissaoTela = when {
    concedida -> ContatosPermissaoTela.LIBERADA
    pediuAntes && !podePerguntarDeNovo -> ContatosPermissaoTela.NEGOU_DE_VEZ
    else -> ContatosPermissaoTela.EXPLICACAO
}

/** Qual tela mostrar logo depois de o Android responder ao pedido. */
internal fun telaAposResposta(concedida: Boolean, podePerguntarDeNovo: Boolean): ContatosPermissaoTela = when {
    concedida -> ContatosPermissaoTela.LIBERADA
    podePerguntarDeNovo -> ContatosPermissaoTela.NEGOU_UMA_VEZ
    else -> ContatosPermissaoTela.NEGOU_DE_VEZ
}

/**
 * "A dona já NEGOU a permissão dos contatos alguma vez?". O Android não conta isso: antes do primeiro pedido e depois de
 * "negar de vez" ele responde igual (não deixa perguntar de novo), então sem esta marca os dois casos se confundem.
 */
internal interface PediuAntes {
    var pediuAntes: Boolean
}

/** [PediuAntes] guardado no aparelho, em arquivo próprio e só com este aviso: nada sobre os contatos fica gravado. */
internal class ContatosPermissaoPrefs(context: Context) : PediuAntes {
    private val preferencias = context.applicationContext.getSharedPreferences(ARQUIVO, Context.MODE_PRIVATE)

    // apply(), nunca commit(): gravar na thread principal sem bloquear (mesma regra das outras marcas do app).
    override var pediuAntes: Boolean
        get() = preferencias.getBoolean(CHAVE, false)
        set(value) = preferencias.edit().putBoolean(CHAVE, value).apply()

    companion object {
        const val ARQUIVO = "contatos_permissao"
        private const val CHAVE = "pediu_antes"
    }
}

/**
 * O que a dona vê e o que acontece a cada toque. Tudo que fala com o celular entra por função ([concedida], [pedir]...),
 * então a regra "só pede quando a dona toca" se prova sem celular.
 *
 * @param concedida a permissão está dada agora? Lida na hora (a dona pode ter mexido nas configurações).
 * @param podePerguntarDeNovo `shouldShowRequestPermissionRationale`: o Android ainda mostra a janela de permissão.
 * @param pedir abre a janela de permissão do Android. A resposta chega depois, em [aoResponder].
 * @param abrirConfiguracoes abre as configurações deste app no celular; `false` se o aparelho não tem essa tela.
 */
internal class ContatosPermissaoControle(
    /** O que uma tela recriada (giro com a janela do Android aberta) precisa saber do pedido anterior. */
    private val pedido: PedidoDePermissao = PedidoDePermissao(),
    private val concedida: () -> Boolean,
    private val podePerguntarDeNovo: () -> Boolean,
    private val memoria: PediuAntes,
    private val pedir: () -> Unit,
    private val abrirConfiguracoes: () -> Boolean,
) {
    var tela: ContatosPermissaoTela by mutableStateOf(
        telaAoEntrar(concedida(), memoria.pediuAntes, podePerguntarDeNovo())
            .let { if (it == ContatosPermissaoTela.EXPLICACAO && pedido.negouUmaVez) ContatosPermissaoTela.NEGOU_UMA_VEZ else it },
    )
        private set

    /** Há um pedido aberto esperando a resposta do Android: toques repetidos esperam, para não perguntar duas vezes. */
    private var pedindo = false

    /** "Continuar" (07) e "Tentar de novo" (08). Na tela das configurações não há o que pedir. */
    fun aoContinuar() {
        if (concedida()) {
            tela = ContatosPermissaoTela.LIBERADA
            return
        }
        if (tela != ContatosPermissaoTela.EXPLICACAO && tela != ContatosPermissaoTela.NEGOU_UMA_VEZ) return
        if (pedindo) return
        pedido.podiaPerguntarAntes = podePerguntarDeNovo()
        pedindo = true
        try {
            pedir()
        } catch (falha: Throwable) {
            pedindo = false
            throw falha
        }
        // "pediu_antes" NÃO se grava aqui: abrir a janela não diz nada. Só a resposta mostra se a dona negou (ver aoResponder).
    }

    /**
     * A resposta do Android ao pedido. "Negada" só vira negativa de verdade quando o Android deu algum sinal (antes ou depois
     * ainda deixava perguntar): aí se grava "pediu_antes". Negada sem sinal nenhum pode ser só a janela fechada por fora:
     * a primeira vez fica em "Tentar de novo", sem marcar nada; a segunda seguida vai aos passos das configurações.
     */
    fun aoResponder(concedida: Boolean) {
        pedindo = false
        responder(concedida)
        pedido.negouUmaVez = tela == ContatosPermissaoTela.NEGOU_UMA_VEZ
    }

    private fun responder(concedida: Boolean) {
        if (concedida) {
            pedido.ultimaNegativaSemSinal = false
            tela = ContatosPermissaoTela.LIBERADA
            return
        }
        val aindaPergunta = podePerguntarDeNovo()
        if (aindaPergunta || pedido.podiaPerguntarAntes) {
            pedido.ultimaNegativaSemSinal = false
            memoria.pediuAntes = true
            tela = telaAposResposta(concedida = false, podePerguntarDeNovo = aindaPergunta)
        } else if (pedido.ultimaNegativaSemSinal) {
            memoria.pediuAntes = true
            tela = ContatosPermissaoTela.NEGOU_DE_VEZ
        } else {
            pedido.ultimaNegativaSemSinal = true
            tela = ContatosPermissaoTela.NEGOU_UMA_VEZ
        }
    }

    /** O app voltou à frente (depois da janela do Android ou das configurações). Se agora tem a permissão, a lista abre. */
    fun aoVoltarAoApp() {
        if (concedida()) tela = ContatosPermissaoTela.LIBERADA
    }

    /** O celular não tem a tela de configurações do app (ou recusou abrir): a tela 08b escreve o caminho. */
    var configuracoesIndisponiveis: Boolean by mutableStateOf(pedido.configuracoesIndisponiveis)
        private set

    /** "Abrir configurações" (08b). Não muda de tela: o resultado aparece quando a dona volta ao app. */
    fun aoAbrirConfiguracoes() {
        val indisponiveis = !abrirConfiguracoes()
        configuracoesIndisponiveis = indisponiveis
        pedido.configuracoesIndisponiveis = indisponiveis
    }
}

/** O que se sabe do pedido de permissão entre abrir a janela do Android e a resposta. Girar recria a tela no meio disso: vai no estado salvo. */
internal class PedidoDePermissao(
    /** O Android ainda deixava perguntar no instante em que o pedido saiu (guardado antes de abrir a janela). */
    var podiaPerguntarAntes: Boolean = false,
    /**
     * A resposta anterior foi "negada" SEM sinal nenhum (nem antes nem depois deixava perguntar de novo). No Android 11 ou mais
     * é o que acontece quando a janela é fechada por fora ou pelo voltar: não é "negar de vez", o Android pergunta depois.
     */
    var ultimaNegativaSemSinal: Boolean = false,
    /** A tela mostrava "Sem acesso aos contatos" com "Tentar de novo". */
    var negouUmaVez: Boolean = false,
    /** O aviso "não foi possível abrir as configurações" estava visível (sobrevive ao giro do aparelho). */
    var configuracoesIndisponiveis: Boolean = false,
) {
    companion object {
        val Saver: Saver<PedidoDePermissao, Any> = listSaver(
            save = { listOf(it.podiaPerguntarAntes, it.ultimaNegativaSemSinal, it.negouUmaVez, it.configuracoesIndisponiveis) },
            restore = { PedidoDePermissao(it[0], it[1], it[2], it.getOrElse(3) { false }) },
        )
    }
}

/** A permissão do Android, só aqui: o resto do app (e dos testes) a conhece por este nome. */
internal const val PERMISSAO_CONTATOS = Manifest.permission.READ_CONTACTS

/** A Activity por trás do contexto do Compose (que pode vir embrulhado), ou `null`. */
private fun Context.activityOuNulo(): Activity? {
    var atual: Context? = this
    while (atual is ContextWrapper) {
        if (atual is Activity) return atual
        atual = atual.baseContext
    }
    return null
}

internal fun temPermissaoDeContatos(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, PERMISSAO_CONTATOS) == PackageManager.PERMISSION_GRANTED

internal fun androidAindaPergunta(context: Context): Boolean =
    context.activityOuNulo()?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, PERMISSAO_CONTATOS) } ?: false

/** Abre "Informações do app" deste app nas configurações do celular (de onde se chega a Permissões e Contatos). */
internal fun abrirConfiguracoesDoApp(context: Context): Boolean {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    if (context.activityOuNulo() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/** Quem recebe a resposta do Android: o controle nasce depois do lançador, então a ponte é montada antes e ligada em seguida. */
private class PonteDaResposta {
    var controle: ContatosPermissaoControle? = null
}

/** O controle de verdade: pergunta pela janela do Android, lembra em `contatos_permissao` e abre as configurações do app. */
@Composable
internal fun rememberContatosPermissaoControle(): ContatosPermissaoControle {
    val context = LocalContext.current
    val ponte = remember { PonteDaResposta() }
    val pedido = rememberSaveable(saver = PedidoDePermissao.Saver) { PedidoDePermissao() }
    val lancador = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { concedida ->
        ponte.controle?.aoResponder(concedida)
    }
    return remember(context, lancador) {
        ContatosPermissaoControle(
            pedido = pedido,
            concedida = { temPermissaoDeContatos(context) },
            podePerguntarDeNovo = { androidAindaPergunta(context) },
            memoria = ContatosPermissaoPrefs(context),
            pedir = { lancador.launch(PERMISSAO_CONTATOS) },
            abrirConfiguracoes = { abrirConfiguracoesDoApp(context) },
        ).also { ponte.controle = it }
    }
}
