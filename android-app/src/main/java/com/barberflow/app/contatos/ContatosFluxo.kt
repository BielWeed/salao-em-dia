package com.barberflow.app.contatos

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.TelaCheiaDialog
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.launch

/** Em que passo está o caminho "Trazer dos contatos" / "Bloquear dos contatos" (telas 07 a 10b). */
internal enum class EtapaContatos {
    /** Nada aberto: a tela Clientes está à vista. */
    FECHADO,

    /** 07/07b, 08, 08b: a permissão dos contatos. */
    PERMISSAO,

    /** 09: a lista "Contatos do celular". */
    LISTA,

    /** 10/10b: o que foi salvo, com o Desfazer. */
    RESULTADO,
}

/**
 * O que a tela Clientes lembra do caminho dos contatos enquanto a Activity vive: o passo, o recibo da importação e a gravação
 * em andamento. É um [ViewModel] DE PROPÓSITO, e por três motivos:
 *
 * - **O recibo sobrevive à rotação.** Ele carrega a foto de quem foi bloqueado e o que a importação criou: é o que o Desfazer
 *   precisa. Fica só na memória (nunca vai ao disco, como o [com.barberflow.app.clientesconversas.FotoBloqueio]); girar o
 *   celular não o perde, e fechar o app, sim, e isso é o certo.
 * - **A gravação não é cancelada pela rotação.** Ela roda no `viewModelScope`: girar a tela recria a composição mas não mata a
 *   gravação, e o resultado aparece na tela nova. O que a cancela é a Activity acabar de verdade (a dona fecha o app): o
 *   `viewModelScope` é cancelado, o Room desfaz a transação que não terminou e NADA fica gravado pela metade.
 * - **Uma importação por caminho**, com a trava do duplo toque ([ContatosImportacao] a guarda por instância).
 *
 * Sair da tela Clientes (trocar de aba) encerra o caminho e o Desfazer ([aoSairDaTela]), como a tela de resultado avisa:
 * "Dá para desfazer só até você sair desta tela". Girar NÃO é sair (quem chama separa as duas coisas).
 *
 * Tudo aqui roda na thread principal; a gravação e o desfazer vão para o IO por conta do [ContatosImportacao].
 */
internal class ContatosFluxo(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    /** Exigido por [ViewModelProvider.NewInstanceFactory] e pelo fallback sem Activity. */
    constructor() : this(SavedStateHandle())

    var etapa by mutableStateOf(EtapaContatos.FECHADO)
        private set
    var caminho by mutableStateOf(ContatosCaminho.TRAZER)
        private set
    var recibo by mutableStateOf<ReciboImportacao?>(null)
        private set

    /** A gravação está rodando: o "Salvar escolhas" e o voltar da lista ficam desligados. */
    var salvando by mutableStateOf(false)
        private set

    /** A última gravação falhou e NADA foi gravado: a lista continua aberta, com as escolhas, e oferece tentar de novo. */
    var falhouAoSalvar by mutableStateOf(false)
        private set

    /**
     * Qual abertura do caminho é esta. Os filtros e perguntas da lista moram no estado salvo da tela, que sobrevive ao Android matar
     * o app; este [ContatosFluxo] não. Sem a chave nova, "Bloquear dos contatos" abria depois com a aba e a busca de um "Trazer" antigo.
     */
    var abertura = ""
        private set

    /** As escolhas marcadas na lista: ficam no ViewModel para sobreviver à rotação sem entrar no Bundle (teto de 5000 contatos). */
    var marcasDaLista by mutableStateOf<Map<String, MarcaContato>>(emptyMap())
        private set

    private var ultimasEscolhas: ContatosEscolhas? = null

    /**
     * A dona SAIU da tela com a gravação rodando: o que a gravação gravar FICA gravado (cancelar depois do commit perderia o recibo
     * e deixaria a escrita), mas o resultado não chega à tela e o Desfazer não fica vivo para depois (F1). Zerado a cada gravação.
     */
    @Volatile private var descartarAoTerminar = false
    private var importacao: ContatosImportacao? = null
    private var importacaoDoBanco: AppDatabase? = null

    /** A importação deste caminho: uma só por banco (a trava do segundo toque é por instância, ver [ContatosImportacao]). */
    fun importacaoPara(db: AppDatabase, criar: () -> ContatosImportacao): ContatosImportacao {
        val atual = importacao
        if (atual != null && importacaoDoBanco === db) return atual
        return criar().also {
            importacao = it
            importacaoDoBanco = db
        }
    }

    /** Atualiza as marcas da lista. Bloqueado enquanto salva ou aguarda nova tentativa para manter consistência com [ultimasEscolhas]. */
    fun atualizarMarcas(novas: Map<String, MarcaContato>) {
        if (salvando || falhouAoSalvar) return
        marcasDaLista = novas
    }

    /** Limpa as marcas guardadas em memória (ao fechar ou sair da lista fora de uma rotação). */
    fun limparMarcas() {
        if (salvando) return
        marcasDaLista = emptyMap()
    }

    /** O toque em "Trazer dos contatos" ou "Bloquear dos contatos". Com a permissão já dada vai direto à lista (07 não se repete). */
    fun abrir(caminho: ContatosCaminho, jaTemPermissao: Boolean) {
        // Com uma gravação ainda rodando (a dona saiu e voltou) o caminho novo espera ela acabar.
        if (etapa != EtapaContatos.FECHADO || salvando) return
        this.caminho = caminho
        falhouAoSalvar = false
        ultimasEscolhas = null
        marcasDaLista = emptyMap()
        abertura = UUID.randomUUID().toString()
        etapa = if (jaTemPermissao) EtapaContatos.LISTA else EtapaContatos.PERMISSAO
        persistirEstado()
    }

    /** A permissão está dada: a lista abre. */
    fun permissaoLiberada() {
        if (etapa == EtapaContatos.PERMISSAO) {
            etapa = EtapaContatos.LISTA
            persistirEstado()
        }
    }

    /** "Agora não", a seta, o voltar, "Ver clientes": volta à lista de Clientes e solta o recibo (o Desfazer acaba aqui). */
    fun fechar() {
        // Durante a gravação nada fecha: o resultado ainda vai chegar e a dona precisa vê-lo.
        if (salvando) return
        etapa = EtapaContatos.FECHADO
        recibo = null
        falhouAoSalvar = false
        ultimasEscolhas = null
        marcasDaLista = emptyMap()
        persistirEstado()
    }

    /** Fecha o caminho quando uma notificação abre Clientes, descartando resultado visual de gravação em andamento. */
    fun fecharParaNotificacao() {
        encerrarTudo()
    }

    /**
     * Restaurar uma cópia ou apagar os dados TERMINOU: o recibo, as escolhas e a lista são de um banco que já não é este. O caminho
     * fecha e o Desfazer morre (F1b). O gancho roda na thread da manutenção; o estado da tela só muda na principal.
     */
    private val aoTerminarManutencao: () -> Unit = { viewModelScope.launch { encerrarTudo() } }

    init {
        val etapaSalva = (savedStateHandle.get<Any?>(KEY_ETAPA) as? String)
            ?.let { nome -> EtapaContatos.entries.firstOrNull { it.name == nome } }
        if (etapaSalva == EtapaContatos.PERMISSAO) {
            caminho = (savedStateHandle.get<Any?>(KEY_CAMINHO) as? String)
                ?.let { nome -> ContatosCaminho.entries.firstOrNull { it.name == nome } }
                ?: ContatosCaminho.TRAZER
            abertura = (savedStateHandle.get<Any?>(KEY_ABERTURA) as? String)
                ?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString()
            etapa = EtapaContatos.PERMISSAO
            persistirEstado()
        } else if (
            savedStateHandle.contains(KEY_ETAPA) ||
            savedStateHandle.contains(KEY_CAMINHO) ||
            savedStateHandle.contains(KEY_ABERTURA)
        ) {
            // LISTA, RESULTADO ou valor inválido nunca reabrem sem marcasDaLista/recibo em memória.
            etapa = EtapaContatos.FECHADO
            persistirEstado()
        }
        DataMaintenanceLock.addMaintenanceHook(aoTerminarManutencao)
    }

    override fun onCleared() {
        DataMaintenanceLock.removeMaintenanceHook(aoTerminarManutencao)
    }

    /** Os nomes dos contatos já foram relidos nesta volta à tela? Girar não zera; sair da tela, sim. */
    var nomesAprendidosNestaVolta = false
        private set

    fun nomesAprendidos() {
        nomesAprendidosNestaVolta = true
    }

    /** A dona saiu da tela Clientes (de verdade, não é rotação): a próxima volta relê os nomes de novo. */
    fun aoSairDaTela() {
        nomesAprendidosNestaVolta = false
        encerrarTudo()
    }

    /**
     * Fecha o caminho e solta o recibo, MESMO com a gravação rodando (é o que [fechar] não faz): quem chama aqui saiu da tela, e
     * nada do que a gravação trouxer pode aparecer depois (o recibo velho, com o Desfazer, reabriria a tela de resultado).
     */
    private fun encerrarTudo() {
        if (salvando) descartarAoTerminar = true
        etapa = EtapaContatos.FECHADO
        recibo = null
        falhouAoSalvar = false
        ultimasEscolhas = null
        marcasDaLista = emptyMap()
        persistirEstado()
    }

    private fun persistirEstado() {
        // Apenas etapa, caminho e abertura vão ao SavedStateHandle; marcasDaLista e recibo ficam só em memória.
        savedStateHandle[KEY_ETAPA] = etapa.name
        if (etapa == EtapaContatos.PERMISSAO) {
            savedStateHandle[KEY_CAMINHO] = caminho.name
            savedStateHandle[KEY_ABERTURA] = abertura
        } else {
            savedStateHandle.remove<Any?>(KEY_CAMINHO)
            savedStateHandle.remove<Any?>(KEY_ABERTURA)
        }
    }

    fun fecharAvisoDeFalha() {
        falhouAoSalvar = false
        if (!salvando) ultimasEscolhas = null
    }

    /** "Salvar escolhas". O segundo toque, enquanto grava, não faz nada. */
    fun salvar(escolhas: ContatosEscolhas, importacao: ContatosImportacao) {
        if (salvando || etapa != EtapaContatos.LISTA) return
        salvando = true
        descartarAoTerminar = false
        falhouAoSalvar = false
        ultimasEscolhas = escolhas
        viewModelScope.launch {
            try {
                val r = importacao.gravar(escolhas)
                // A dona saiu da tela no meio: o que foi gravado fica, e nada disso vai à tela (nem o recibo, nem o aviso de falha).
                if (!descartarAoTerminar) {
                    when (r) {
                        is ResultadoGravacao.Gravado -> {
                            recibo = r.recibo
                            ultimasEscolhas = null
                            marcasDaLista = emptyMap()
                            etapa = EtapaContatos.RESULTADO
                            persistirEstado()
                        }
                        // Uma gravação ou desfazer anterior ainda segura a trava: preserva ultimasEscolhas e avisa para tentar de novo.
                        ResultadoGravacao.EmAndamento -> {
                            falhouAoSalvar = true
                        }
                        // A permissão foi tirada no meio: nada foi lido nem gravado. Mantém as marcas para quando ela voltar;
                        // desistir/fechar na tela de permissão chama fechar() e descarta as escolhas.
                        ResultadoGravacao.SemPermissao -> {
                            ultimasEscolhas = null
                            etapa = EtapaContatos.PERMISSAO
                            persistirEstado()
                        }
                        ResultadoGravacao.Falhou -> falhouAoSalvar = true
                    }
                }
            } catch (cancelado: CancellationException) {
                throw cancelado
            } catch (_: Exception) {
                if (!descartarAoTerminar) falhouAoSalvar = true
            } finally {
                salvando = false
                descartarAoTerminar = false
            }
        }
    }

    /** "Tentar de novo" depois de uma falha: as mesmas escolhas, que a lista continua mostrando (e bloqueadas para edição). */
    fun tentarDeNovo(importacao: ContatosImportacao) {
        if (salvando || etapa != EtapaContatos.LISTA) return
        val escolhas = ultimasEscolhas ?: return fecharAvisoDeFalha()
        salvar(escolhas, importacao)
    }

    companion object {
        private const val KEY_ETAPA = "contatos_fluxo_etapa"
        private const val KEY_CAMINHO = "contatos_fluxo_caminho"
        private const val KEY_ABERTURA = "contatos_fluxo_abertura"
    }
}

private fun Context.componentActivityOuNulo(): ComponentActivity? {
    var atual: Context? = this
    while (atual is ContextWrapper) {
        if (atual is ComponentActivity) return atual
        atual = atual.baseContext
    }
    return null
}

/** A Activity está sendo recriada por uma mudança de configuração (rotação, letra, idioma)? Então a tela VOLTA logo em seguida. */
internal fun Context.activityEstaGirando(): Boolean = componentActivityOuNulo()?.isChangingConfigurations == true

/** O [ContatosFluxo] da Activity: sobrevive à rotação. Sem uma Activity de verdade (pré-visualização), vale só para esta composição. */
@Composable
internal fun rememberContatosFluxo(): ContatosFluxo {
    val activity = LocalContext.current.componentActivityOuNulo()
    return remember(activity) {
        if (activity != null) ViewModelProvider(activity)[ContatosFluxo::class.java] else ContatosFluxo()
    }
}

/** 07 a 08b numa tela cheia por cima do app (como a lista e o RoboGuia). */
@Composable
internal fun ContatosPermissaoDialogo(caminho: ContatosCaminho, onLiberada: () -> Unit, onFechar: () -> Unit) {
    TelaCheiaDialog(
        // O voltar é da tela (BackHandler): aqui nada fecha sozinho.
        onDismissRequest = {},
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            ContatosPermissaoFluxo(caminho = caminho, onLiberada = onLiberada, onFechar = onFechar)
        }
    }
}

/**
 * O caminho inteiro dos desenhos 07 a 10b, no passo em que o [fluxo] está: permissão, lista, resultado. Filtro, busca e flags
 * leves vivem em `rememberSaveable`; as marcas da lista e o recibo vivem no [fluxo] (sobrevivem à rotação sem entrar no Bundle).
 * [criarImportacao] monta o importador de verdade (agenda do celular e o aviso do celular de quem deixou de esperar); quem o guarda
 * é o [fluxo].
 */
@Composable
internal fun ContatosFluxoTela(
    fluxo: ContatosFluxo,
    db: AppDatabase,
    fonte: ContatosFonte,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
    criarImportacao: () -> ContatosImportacao,
    bancoCarregado: Boolean = true,
) {
    if (fluxo.etapa == EtapaContatos.FECHADO) return
    val importacao = remember(db, fluxo) { fluxo.importacaoPara(db, criarImportacao) }
    when (fluxo.etapa) {
        EtapaContatos.FECHADO -> Unit
        EtapaContatos.PERMISSAO -> key(fluxo.abertura) {
            ContatosPermissaoDialogo(
                caminho = fluxo.caminho,
                onLiberada = { fluxo.permissaoLiberada() },
                onFechar = { fluxo.fechar() },
            )
        }
        EtapaContatos.LISTA -> {
            key(fluxo.abertura) {
                ContatosListaDialogo(
                    fonte = fonte,
                    clientes = clientes,
                    conversas = conversas,
                    onSalvar = { fluxo.salvar(it, importacao) },
                    onFechar = { fluxo.fechar() },
                    salvando = fluxo.salvando,
                    bancoCarregado = bancoCarregado,
                    fluxo = fluxo,
                )
            }
            if (fluxo.falhouAoSalvar) {
                ConfirmacaoDialogo(
                    titulo = ContatosTextos.SALVAR_FALHOU_TITULO,
                    texto = ContatosTextos.SALVAR_FALHOU_TEXTO,
                    textoExtra = null,
                    cancelar = ContatosTextos.FECHAR,
                    confirmar = ContatosTextos.TENTAR_DE_NOVO,
                    perigoso = false,
                    sempreEmpilhado = false,
                    onCancelar = { fluxo.fecharAvisoDeFalha() },
                    onConfirmar = { fluxo.tentarDeNovo(importacao) },
                )
            }
        }
        EtapaContatos.RESULTADO -> {
            val recibo = fluxo.recibo
            if (recibo == null) {
                // Não deveria acontecer (a etapa e o recibo vivem no mesmo ViewModel): sem recibo não há o que mostrar nem desfazer.
                LaunchedEffect(Unit) { fluxo.fechar() }
            } else {
                ContatosResultadoDialogo(
                    recibo = recibo,
                    previsao = { importacao.preverDesfazer(recibo) },
                    desfazer = { importacao.desfazer(recibo) },
                    onVerClientes = { fluxo.fechar() },
                    onFechar = { fluxo.fechar() },
                )
            }
        }
    }
}
