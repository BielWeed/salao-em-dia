package com.barberflow.app.contatos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.IdentityHashMap
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.AoLadoOuEmbaixo
import com.barberflow.app.ui.DicaDaBusca
import com.barberflow.app.ui.TelaCheiaDialog
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.maiorPalavraPx
import com.barberflow.app.ui.rememberLugarDaLinha
import com.barberflow.app.ui.safeBottomBarPadding
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A lista "Contatos do celular" (telas 09 a 09g). T12 monta a TELA e as ESCOLHAS; salvar é da T13.
 *
 * CONTRATO com a T13 (`onSalvar`): recebe um [ContatosEscolhas] e nada mais. O que a tela garante:
 * - [ContatosEscolhas.escolhas]: só contatos que existem na leitura e aceitam a escolha de hoje (Cliente: sem marcador de
 *   bloqueio; Bloquear: nome não repetido). Na ordem da lista (nome). Nunca traz quem já é cliente, quem é "pelo WhatsApp" ou
 *   quem já tem marcador de bloqueio: esses não têm seletor.
 * - [EscolhaContato.numero]: no Cliente, o telefone que o app guarda. Contato com dois números só entra depois da pergunta
 *   09g, e só com o número escolhido. No Bloquear é `null` (o bloqueio é pelo nome, nunca pelo número).
 * - [ContatosEscolhas.completarTelefone]: os "Já é cliente (pelo WhatsApp)" da leitura toda (D7): a T13 completa o telefone
 *   deles ao salvar, sem o dono marcar a linha.
 * - Salvar só liga com pelo menos uma escolha; a T13 deve reconferir tudo na hora de gravar (o banco pode ter mudado).
 */
internal enum class TipoEscolha { CLIENTE, BLOQUEAR }

internal data class EscolhaContato(
    val contato: ContatoReconhecido,
    val tipo: TipoEscolha,
    val numero: NumeroContato?,
)

internal data class ContatosEscolhas(
    val escolhas: List<EscolhaContato>,
    val completarTelefone: List<ContatoReconhecido>,
)

internal enum class FiltroContatos { TODOS, JA_CONVERSARAM, ESCOLHIDOS }

/** A marca de um contato na tela: o tipo e, no Cliente com dois números, qual deles (posição em `contato.numeros`). */
internal data class MarcaContato(val tipo: TipoEscolha, val indiceNumero: Int = 0)

/** Cliente ou Bloquear só se oferecem a quem é "livre" ou "já conversou" e ainda não tem marcador de bloqueio. */
internal fun ContatoReconhecido.temSeletor(): Boolean =
    (reconhecimento is Reconhecimento.Livre || reconhecimento is Reconhecimento.JaConversou) && marcadorId == null

internal fun ContatoReconhecido.aceita(tipo: TipoEscolha): Boolean =
    temSeletor() && (tipo == TipoEscolha.CLIENTE || bloquearLiberado)

/** Marcar Cliente neste contato exige a pergunta 09g (qual número é o do WhatsApp). */
internal fun ContatoReconhecido.perguntaNumero(): Boolean = doisNumeros && contato.numeros.size > 1

/** Chaves (`LOOKUP_KEY`) que aparecem em mais de um contato da lista. */
internal fun chavesColididas(lista: List<ContatoReconhecido>): Set<String> =
    lista.groupingBy { it.chave }.eachCount().filterValues { it > 1 }.keys

/** Chave única de UI por item: escapa `%`/`#` em [ContatoReconhecido.chave] e anexa `#contactId` em colisão. */
internal fun ContatoReconhecido.chaveUi(colididas: Set<String>): String {
    val base = chave.replace("%", "%25").replace("#", "%23")
    return if (chave in colididas) "$base#${contato.contactId}" else base
}

/**
 * As marcas que ainda valem para a [lista] de agora, na ordem dela. Marca de contato que sumiu, que deixou de aceitar a
 * escolha (o nome ficou repetido, ganhou marcador) ou cujo número escolhido não existe mais é descartada.
 */
internal fun escolhasValidas(lista: List<ContatoReconhecido>, marcas: Map<String, MarcaContato>): List<EscolhaContato> {
    if (marcas.isEmpty()) return emptyList()
    val colididas = chavesColididas(lista)
    return escolhasValidasComChaves(lista, marcas) { it.chaveUi(colididas) }
}

private inline fun escolhasValidasComChaves(
    lista: List<ContatoReconhecido>,
    marcas: Map<String, MarcaContato>,
    chaveDe: (ContatoReconhecido) -> String,
): List<EscolhaContato> {
    if (marcas.isEmpty()) return emptyList()
    val valendo = ArrayList<EscolhaContato>(marcas.size)
    for (item in lista) {
        val marca = marcas[chaveDe(item)] ?: continue
        if (!item.aceita(marca.tipo)) continue
        val numero = if (marca.tipo == TipoEscolha.CLIENTE) item.contato.numeros.getOrNull(marca.indiceNumero) ?: continue else null
        valendo += EscolhaContato(item, marca.tipo, numero)
    }
    return valendo
}

/** O que a tela lembra: filtros/busca/perguntas ficam no estado salvo; as marcas vivem em [ContatosFluxo] (sem entrar no Bundle). */
@Stable
internal class ContatosListaEstado(
    filtro: FiltroContatos = FiltroContatos.TODOS,
    busca: String = "",
    marcas: Map<String, MarcaContato> = emptyMap(),
    confirmarMarcar: Boolean = false,
    confirmarSair: Boolean = false,
    perguntarChave: String? = null,
    perguntarIndice: Int? = null,
) {
    var filtro by mutableStateOf(filtro)
    var busca by mutableStateOf(busca)
    private var marcasLocais by mutableStateOf(marcas)
    private var fluxoVinculado: ContatosFluxo? = null
    var marcas: Map<String, MarcaContato>
        get() = fluxoVinculado?.marcasDaLista ?: marcasLocais
        set(value) {
            val fluxo = fluxoVinculado
            if (fluxo != null) fluxo.atualizarMarcas(value) else marcasLocais = value
        }
    var confirmarMarcar by mutableStateOf(confirmarMarcar)
    var confirmarSair by mutableStateOf(confirmarSair)
    var perguntarChave by mutableStateOf(perguntarChave)
    var perguntarIndice by mutableStateOf(perguntarIndice)

    fun marcar(chave: String, marca: MarcaContato?) {
        val atuais = marcas
        marcas = if (marca == null) atuais - chave else atuais + (chave to marca)
    }

    internal fun vincularFluxo(fluxo: ContatosFluxo) {
        fluxoVinculado = fluxo
    }

    companion object {
        val Saver: Saver<ContatosListaEstado, Any> = listSaver(
            save = { e ->
                // As marcas ficam no ContatosFluxo (ViewModel) para não estourar o limite do Bundle com milhares de contatos.
                listOf<Any>(
                    e.filtro.name,
                    e.busca,
                    e.confirmarMarcar,
                    e.confirmarSair,
                    e.perguntarChave.orEmpty(),
                    e.perguntarIndice ?: -1,
                )
            },
            restore = { l ->
                runCatching {
                    ContatosListaEstado(
                        filtro = FiltroContatos.valueOf(l[0] as String),
                        busca = l[1] as String,
                        confirmarMarcar = l[2] as Boolean,
                        confirmarSair = l[3] as Boolean,
                        perguntarChave = (l[4] as String).ifEmpty { null },
                        // Ignora ArrayList legado gravado na 6ª posição por versões antigas.
                        perguntarIndice = (l.getOrNull(5) as? Int)?.takeIf { it >= 0 },
                    )
                }.getOrNull()
            },
        )
    }
}

@Composable
internal fun rememberContatosListaEstado(fluxo: ContatosFluxo = rememberContatosFluxo()): ContatosListaEstado {
    val context = LocalContext.current
    val estado = rememberSaveable(saver = ContatosListaEstado.Saver) { ContatosListaEstado() }
    estado.vincularFluxo(fluxo)
    DisposableEffect(fluxo) {
        onDispose {
            if (!context.activityEstaGirando() && fluxo.etapa == EtapaContatos.FECHADO) {
                fluxo.limparMarcas()
            }
        }
    }
    return estado
}

/**
 * Listas pequenas fecham em < 1 ms na thread principal e evitam piscar o esqueleto ou perder a posição de rolagem em
 * recomposições imediatas; acima disso o reconhecimento e o índice de busca rodam fora da thread principal ([Dispatchers.Default]).
 */
private const val LIMIAR_CALCULO_NA_MAIN = 64

/** Subtítulo e anúncio de acessibilidade quando a agenda já foi lida e o app ainda confere clientes e conversas. */
internal const val LISTA_CONFERINDO = "Conferindo os contatos…"

private val INDICE_BUSCA_VAZIO = IndiceBuscaContatos(emptyList())
private val CHAVES_POR_ITEM_VAZIO = IdentityHashMap<ContatoReconhecido, String>(0)

private class ChaveCalculoLista(
    val lidos: LeituraContatos.Lidos,
    val clientes: List<ClientEntity>,
    val conversas: List<MessagingBindingEntity>,
)

private class ListaContatosPreparada(
    val lista: List<ContatoReconhecido>,
    val clientesPorId: Map<String, ClientEntity>,
    val tamanhoDosGrupos: Map<String, Int>,
    val colididas: Set<String>,
    val chavesPorItem: IdentityHashMap<ContatoReconhecido, String>,
    val chavesUnicas: Boolean,
    val indiceBusca: IndiceBuscaContatos,
    val jaConversaramAoTodo: Int,
)

private class PreparacaoAsync(
    val chave: ChaveCalculoLista,
    val dados: ListaContatosPreparada,
)

private fun prepararListaContatos(
    lidos: LeituraContatos.Lidos,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
): ListaContatosPreparada {
    val lista = reconhecerContatos(lidos.contatos, clientes, conversas, lidos.truncado)
    val clientesPorId = clientes.associateBy { it.id }
    val tamanhoDosGrupos = lista.groupingBy { contactNameKey120(it.contato.nome) }.eachCount()
    val colididas = chavesColididas(lista)
    val chavesPorItem = IdentityHashMap<ContatoReconhecido, String>(lista.size).apply {
        for (item in lista) put(item, item.chaveUi(colididas))
    }
    val chavesUnicas = chavesPorItem.values.toHashSet().size == lista.size
    val indiceBusca = IndiceBuscaContatos(lista)
    val jaConversaramAoTodo = lista.count { it.conversaId != null }
    return ListaContatosPreparada(
        lista = lista,
        clientesPorId = clientesPorId,
        tamanhoDosGrupos = tamanhoDosGrupos,
        colididas = colididas,
        chavesPorItem = chavesPorItem,
        chavesUnicas = chavesUnicas,
        indiceBusca = indiceBusca,
        jaConversaramAoTodo = jaConversaramAoTodo,
    )
}

/** [leitura] nula = lendo (09d). O que a dona escolhe fica em [estado] (sobrevive à rotação). */
@Composable
internal fun ContatosListaTela(
    estado: ContatosListaEstado,
    leitura: LeituraContatos?,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
    onSalvar: (ContatosEscolhas) -> Unit,
    onFechar: () -> Unit,
    modifier: Modifier = Modifier,
    onTentarDeNovo: () -> Unit = {},
    salvando: Boolean = false,
    bancoCarregado: Boolean = true,
    calculoDispatcher: CoroutineDispatcher = Dispatchers.Default,
    limiarCalculoNaMain: Int = LIMIAR_CALCULO_NA_MAIN,
) {
    val cores = MaterialTheme.colorScheme
    val lidos = leitura as? LeituraContatos.Lidos
    val chaveCalculo = remember(lidos, clientes, conversas, bancoCarregado) {
        if (lidos != null && bancoCarregado) ChaveCalculoLista(lidos, clientes, conversas) else null
    }
    val preparadaSync = remember(chaveCalculo, limiarCalculoNaMain) {
        if (chaveCalculo != null &&
            chaveCalculo.lidos.contatos.size + chaveCalculo.clientes.size + chaveCalculo.conversas.size <= limiarCalculoNaMain
        ) {
            prepararListaContatos(chaveCalculo.lidos, chaveCalculo.clientes, chaveCalculo.conversas)
        } else {
            null
        }
    }
    var preparadaAsync by remember { mutableStateOf<PreparacaoAsync?>(null) }
    LaunchedEffect(chaveCalculo, preparadaSync, calculoDispatcher) {
        if (chaveCalculo == null || preparadaSync != null) {
            preparadaAsync = null
            return@LaunchedEffect
        }
        if (preparadaAsync?.chave?.lidos !== chaveCalculo.lidos) {
            preparadaAsync = null
        }
        val dados = withContext(calculoDispatcher) {
            prepararListaContatos(chaveCalculo.lidos, chaveCalculo.clientes, chaveCalculo.conversas)
        }
        preparadaAsync = PreparacaoAsync(chaveCalculo, dados)
    }
    val preparada = preparadaSync ?: preparadaAsync?.takeIf { chaveCalculo != null && it.chave.lidos === chaveCalculo.lidos }?.dados
    val listaPronta = lidos != null && bancoCarregado && preparada != null
    val lista = preparada?.lista.orEmpty()
    val clientesPorId = preparada?.clientesPorId.orEmpty()
    val tamanhoDosGrupos = preparada?.tamanhoDosGrupos.orEmpty()
    val colididas = preparada?.colididas.orEmpty()
    val chavesPorItem = preparada?.chavesPorItem ?: CHAVES_POR_ITEM_VAZIO
    fun chaveUiMemorizada(item: ContatoReconhecido): String = chavesPorItem[item] ?: item.chaveUi(colididas)
    val chavesUnicas = preparada?.chavesUnicas ?: true
    val marcas = estado.marcas
    val validas = remember(lista, marcas, chavesPorItem) { escolhasValidasComChaves(lista, marcas) { chaveUiMemorizada(it) } }
    val chavesEscolhidas = remember(validas, chavesPorItem) { validas.mapTo(HashSet(validas.size)) { chaveUiMemorizada(it.contato) } }
    val busca = estado.busca
    val buscaNormalizada = remember(busca) { normalizeSearchText(busca) }
    val buscaAtiva = buscaNormalizada.isNotEmpty()
    val filtro = estado.filtro
    val indiceBusca = preparada?.indiceBusca ?: INDICE_BUSCA_VAZIO
    val buscados = remember(indiceBusca, busca) { indiceBusca.buscar(busca) }
    val jaConversaramBuscados = remember(buscados) { buscados.filter { it.conversaId != null } }
    val totalEscolhidosNaLista = remember(lista, chavesEscolhidas, chavesPorItem) {
        if (chavesEscolhidas.isEmpty()) 0 else lista.count { chaveUiMemorizada(it) in chavesEscolhidas }
    }
    val contagens = remember(buscados, jaConversaramBuscados, totalEscolhidosNaLista) {
        ContatosContagens(
            todos = buscados.size,
            jaConversaram = jaConversaramBuscados.size,
            escolhidos = totalEscolhidosNaLista,
        )
    }
    // O subtítulo fala da agenda inteira, como em "Todos": com uma busca sem resultado, "Nenhum contato conversou com você" seria falso.
    val jaConversaramAoTodo = preparada?.jaConversaramAoTodo ?: 0
    val visiveis = remember(buscados, jaConversaramBuscados, filtro, chavesEscolhidas, chavesPorItem) {
        when (filtro) {
            FiltroContatos.TODOS -> buscados
            FiltroContatos.JA_CONVERSARAM -> jaConversaramBuscados
            FiltroContatos.ESCOLHIDOS -> if (chavesEscolhidas.isEmpty()) emptyList() else buscados.filter { chaveUiMemorizada(it) in chavesEscolhidas }
        }
    }
    // O cartão "Marcar os N" e a pergunta dele valem SÓ para quem já conversou: a frase da pergunta afirma isso de todos.
    val podeMarcarTodos = remember(listaPronta, filtro, visiveis, marcas, chavesPorItem, colididas) {
        listaPronta && filtro == FiltroContatos.JA_CONVERSARAM && visiveis.size >= 2 &&
            // Quem tem dois números só entra pela pergunta da própria linha: sozinho, ele deixaria um cartão que não marca ninguém.
            visiveis.any { it.aceita(TipoEscolha.CLIENTE) && chaveUiMemorizada(it) !in marcas && !it.perguntaNumero() }
    }
    // Com a lista ainda sem ler, sem banco carregado ou que falhou só se sabe o que as marcas guardadas dizem.
    val escolhasDeClientes = remember(listaPronta, validas, marcas) {
        if (listaPronta) validas.count { it.tipo == TipoEscolha.CLIENTE } else marcas.values.count { it.tipo == TipoEscolha.CLIENTE }
    }
    val escolhasDeBloqueados = remember(listaPronta, validas, marcas) {
        if (listaPronta) validas.count { it.tipo == TipoEscolha.BLOQUEAR } else marcas.values.count { it.tipo == TipoEscolha.BLOQUEAR }
    }
    val totalEscolhido = escolhasDeClientes + escolhasDeBloqueados
    val grupoDoCartao = remember(visiveis, buscaAtiva) { if (!buscaAtiva) null else grupoRepetidoUnico(visiveis) }

    // Depois de girar, uma pergunta aberta espera a releitura com a tela à mostra: quem mexe em outra coisa desistiu dela.
    fun desistirDaPergunta() {
        estado.confirmarMarcar = false
        estado.perguntarChave = null
        estado.perguntarIndice = null
    }

    fun aoVoltar() {
        if (salvando) return
        desistirDaPergunta()
        if (totalEscolhido > 0 && leitura !is LeituraContatos.SemPermissao) estado.confirmarSair = true else onFechar()
    }

    // Outra busca é outra lista: a pergunta "Marcar os N" que um giro deixou esperando a leitura não volta com outro N.
    fun aoBuscar(texto: String) {
        if (salvando) return
        if (texto != estado.busca) desistirDaPergunta()
        estado.busca = texto
    }

    fun aoTocar(item: ContatoReconhecido, tipo: TipoEscolha) {
        if (salvando || !item.aceita(tipo)) return
        val chaveUi = chaveUiMemorizada(item)
        when {
            estado.marcas[chaveUi]?.tipo == tipo -> estado.marcar(chaveUi, null)
            tipo == TipoEscolha.CLIENTE && item.perguntaNumero() -> {
                estado.perguntarChave = chaveUi
                estado.perguntarIndice = null
            }
            else -> estado.marcar(chaveUi, MarcaContato(tipo))
        }
    }

    // Lambda, nunca `::aoVoltar`: duas referências a função local são IGUAIS, e o Compose guardaria a primeira (com as escolhas de antes).
    BackHandler { aoVoltar() }

    Box(
        modifier
            .fillMaxSize()
            .background(cores.background)
            .statusBarsPadding()
            .imePadding(),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Altura útil após barras e teclado: o cromo completo + 1 linha (72 dp) pede ~385 dp, então 420 dp garante
            // compacto/só-busca em 360x640 com teclado (300 dp + statusBar 24-36 dp -> 304-316 dp) e preserva título,
            // filtros e rodapé em 360x800 com teclado (300 dp + statusBar 24-48 dp -> 452-476 dp >= 420 dp).
            val telaBaixa = maxHeight < 420.dp
            val soBusca = telaBaixa && WindowInsets.ime.getBottom(LocalDensity.current) > 0

            Column(
                Modifier
                    .fillMaxSize()
                    .semantics { if (telaBaixa) paneTitle = ContatosTextos.LISTA_TITULO },
            ) {
                Column(Modifier.weight(1f).fillMaxWidth().ladosLivres()) {
                    val subtituloTexto = when {
                        leitura == null -> ContatosTextos.LISTA_LENDO
                        lidos == null -> ""
                        !listaPronta -> LISTA_CONFERINDO
                        filtro == FiltroContatos.JA_CONVERSARAM -> ContatosTextos.listaSubtituloJaConversaram(jaConversaramAoTodo)
                        filtro == FiltroContatos.ESCOLHIDOS -> ContatosTextos.listaSubtituloEscolhidos(validas.size)
                        else -> ContatosTextos.listaSubtitulo(lista.size)
                    }
                    TopoContatos(
                        telaBaixa = telaBaixa,
                        subtituloTexto = subtituloTexto,
                        busca = busca,
                        onBuscar = { aoBuscar(it) },
                        onVoltar = { aoVoltar() },
                        habilitado = !salvando,
                    )
                    if (!soBusca) {
                        FiltrosContatos(
                            filtro = filtro,
                            contagens = if (listaPronta) contagens else null,
                            onFiltro = {
                                if (salvando) return@FiltrosContatos
                                desistirDaPergunta()
                                estado.filtro = it
                            },
                            modifier = Modifier.padding(top = if (telaBaixa) 0.dp else 4.dp),
                            habilitado = !salvando,
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when {
                            leitura == null -> EsqueletoDaLista(anunciarLeitura = telaBaixa)
                            leitura is LeituraContatos.SemPermissao -> EstadoVazio(
                                icone = Icons.Outlined.Lock,
                                titulo = ContatosTextos.SEM_ACESSO_TITULO,
                                texto = ContatosTextos.SEM_ACESSO_TEXTO,
                                botao = ContatosTextos.FECHAR,
                                onBotao = onFechar,
                                liveRegion = LiveRegionMode.Polite,
                            )
                            leitura is LeituraContatos.Falhou -> EstadoVazio(
                                icone = Icons.Outlined.WarningAmber,
                                titulo = ContatosTextos.ERRO_LEITURA_TITULO,
                                texto = ContatosTextos.ERRO_LEITURA_TEXTO,
                                botao = ContatosTextos.ERRO_LEITURA_TENTAR,
                                onBotao = onTentarDeNovo,
                                liveRegion = LiveRegionMode.Assertive,
                            )
                            !listaPronta -> EsqueletoDaLista(anunciarLeitura = telaBaixa, textoLeitura = LISTA_CONFERINDO)
                            visiveis.isEmpty() -> when {
                                buscaAtiva -> EstadoVazio(
                                    icone = Icons.Outlined.Search,
                                    titulo = ContatosTextos.nenhumContatoCom(busca.trim()),
                                    texto = ContatosTextos.CONFIRA_O_NOME,
                                    botao = ContatosTextos.LIMPAR_BUSCA,
                                    onBotao = { aoBuscar("") },
                                )
                                filtro == FiltroContatos.ESCOLHIDOS -> EstadoVazio(
                                    icone = Icons.Outlined.Contacts,
                                    titulo = ContatosTextos.VAZIO_ESCOLHIDOS_TITULO,
                                    texto = ContatosTextos.VAZIO_ESCOLHIDOS_TEXTO,
                                )
                                filtro == FiltroContatos.JA_CONVERSARAM -> EstadoVazio(
                                    icone = Icons.Outlined.Contacts,
                                    titulo = ContatosTextos.VAZIO_JA_CONVERSARAM_TITULO,
                                    texto = ContatosTextos.VAZIO_JA_CONVERSARAM_TEXTO,
                                )
                                else -> EstadoVazio(
                                    icone = Icons.Outlined.Contacts,
                                    titulo = ContatosTextos.VAZIO_TODOS_TITULO,
                                    texto = ContatosTextos.VAZIO_TODOS_TEXTO,
                                )
                            }
                            else -> {
                                // Outra aba ou outra busca começa do topo: senão a lista segurava a posição e "Marcar os N" ficava acima
                                // da vista. A mesma aba depois de girar o aparelho continua onde estava.
                                val rolagem = key(filtro, busca) { rememberLazyListState() }
                                LazyColumn(
                                    state = rolagem,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 24.dp),
                                ) {
                                    if (lidos != null && lidos.truncado) {
                                        item(key = "aviso-truncado") {
                                            CartaoDeAviso(
                                                titulo = ContatosTextos.truncadoTitulo(TETO_CONTATOS),
                                                texto = ContatosTextos.TRUNCADO_TEXTO,
                                                modifier = Modifier.padding(bottom = 12.dp),
                                            )
                                        }
                                    }
                                    if (podeMarcarTodos) {
                                        item(key = "marcar-todos") {
                                            CartaoMarcarTodos(
                                                quantos = visiveis.size,
                                                onClick = { if (!salvando) estado.confirmarMarcar = true },
                                                modifier = Modifier.padding(bottom = 12.dp),
                                                habilitado = !salvando,
                                            )
                                        }
                                    }
                                    if (grupoDoCartao != null) {
                                        item(key = "aviso-nome-repetido") {
                                            val nome = visiveis.first { contactNameKey120(it.contato.nome) == grupoDoCartao }.contato.nome
                                            val quantos = tamanhoDosGrupos[grupoDoCartao] ?: 2
                                            CartaoDeAviso(
                                                titulo = ContatosTextos.repetidoTitulo(quantos),
                                                texto = ContatosTextos.repetidoTexto(nome, quantos),
                                                modifier = Modifier.padding(bottom = 12.dp),
                                            )
                                        }
                                    }
                                    itemsIndexed(visiveis, key = if (chavesUnicas) ({ _: Int, item: ContatoReconhecido -> chaveUiMemorizada(item) }) else null) { i, item ->
                                        val chaveDoNome = contactNameKey120(item.contato.nome)
                                        val clienteDoWhatsApp = (item.reconhecimento as? Reconhecimento.JaEClientePeloWhatsApp)
                                            ?.let { clientesPorId[it.clientId]?.name?.trim() }
                                            ?.takeIf { it.isNotEmpty() && contactNameKey120(it) != chaveDoNome }
                                        val lugar = if (filtro == FiltroContatos.ESCOLHIDOS) rememberLugarDaLinha(i, busca) else null
                                        ContatoLinha(
                                            item = item,
                                            marca = marcas[chaveUiMemorizada(item)],
                                            tamanhoDoGrupo = tamanhoDosGrupos[chaveDoNome] ?: 1,
                                            explicadoPeloCartao = grupoDoCartao != null && chaveDoNome == grupoDoCartao,
                                            clienteDoWhatsApp = clienteDoWhatsApp,
                                            primeiro = i == 0,
                                            ultimo = i == visiveis.lastIndex,
                                            onTocar = { tipo -> if (lugar == null || lugar.podeTocar()) aoTocar(item, tipo) },
                                        )
                                    }
                                    if (grupoDoCartao != null) {
                                        item(key = "nota-cliente-liberado") {
                                            Text(
                                                text = ContatosTextos.REPETIDO_CLIENTE_LIBERADO,
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                                color = cores.onSurfaceVariant,
                                                modifier = Modifier.padding(top = 12.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!soBusca) {
                    Rodape(
                        resumo = ContatosTextos.resumoEscolhas(escolhasDeClientes, escolhasDeBloqueados),
                        vazio = totalEscolhido == 0,
                        ligado = listaPronta && validas.isNotEmpty() && !salvando,
                        onSalvar = {
                            // O botão desligado não deixa tocar; este teste cobre o caminho dos leitores de tela, que chamam a ação direto.
                            if (listaPronta && validas.isNotEmpty() && !salvando) {
                                desistirDaPergunta()
                                onSalvar(ContatosEscolhas(escolhas = validas, completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp }))
                            }
                        },
                        compacto = telaBaixa,
                        salvando = salvando,
                    )
                }
            }
        }
    }

    if (estado.confirmarMarcar && listaPronta && !salvando) {
        if (!podeMarcarTodos) {
            // Os contatos, os clientes e os vínculos já chegaram e o cartão não existe mais (outra aba, ou ninguém sobrou para marcar):
            // a pergunta dele fecha junto, sem piscar "Marcar os 0".
            LaunchedEffect(Unit) { estado.confirmarMarcar = false }
        } else {
            val pulados = visiveis.count { it.aceita(TipoEscolha.CLIENTE) && chaveUiMemorizada(it) !in marcas && it.perguntaNumero() }
            ConfirmacaoDialogo(
                titulo = ContatosTextos.marcarTitulo(visiveis.size),
                texto = ContatosTextos.MARCAR_TEXTO,
                textoExtra = if (pulados > 0) ContatosTextos.marcarPulados(pulados) else null,
                cancelar = ContatosTextos.CANCELAR,
                confirmar = ContatosTextos.MARCAR,
                perigoso = false,
                sempreEmpilhado = false,
                onCancelar = { estado.confirmarMarcar = false },
                onConfirmar = {
                    if (salvando) return@ConfirmacaoDialogo
                    val novas = estado.marcas.toMutableMap()
                    // Só quem ainda não tem escolha: uma escolha do dono (um Bloquear, um Cliente já com número) nunca é trocada.
                    for (item in visiveis) {
                        val chaveUi = chaveUiMemorizada(item)
                        if (item.aceita(TipoEscolha.CLIENTE) && chaveUi !in novas && !item.perguntaNumero()) novas[chaveUi] = MarcaContato(TipoEscolha.CLIENTE)
                    }
                    estado.marcas = novas
                    estado.confirmarMarcar = false
                },
            )
        }
    }

    if (estado.confirmarSair && !salvando && totalEscolhido == 0) {
        // As escolhas deixaram de valer com a pergunta aberta (viraram clientes, saíram da agenda): não há o que perder.
        LaunchedEffect(Unit) { estado.confirmarSair = false }
    } else if (estado.confirmarSair && !salvando) {
        ConfirmacaoDialogo(
            titulo = ContatosTextos.SAIR_TITULO,
            texto = ContatosTextos.sairTexto(totalEscolhido),
            textoExtra = null,
            cancelar = ContatosTextos.CONTINUAR_ESCOLHENDO,
            confirmar = ContatosTextos.SAIR_SEM_SALVAR,
            perigoso = true,
            sempreEmpilhado = true,
            onCancelar = { estado.confirmarSair = false },
            onConfirmar = {
                estado.confirmarSair = false
                onFechar()
            },
        )
    }

    val perguntando = estado.perguntarChave
    if (perguntando != null && listaPronta && !salvando) {
        val alvo = lista.firstOrNull { chaveUiMemorizada(it) == perguntando }
        when {
            alvo != null && alvo.aceita(TipoEscolha.CLIENTE) && alvo.perguntaNumero() -> QualNumeroSheet(
                contato = alvo.contato,
                indiceInicial = estado.perguntarIndice?.takeIf { it in alvo.contato.numeros.indices },
                onIndiceMudou = { estado.perguntarIndice = it },
                onUsar = { indice ->
                    if (salvando) return@QualNumeroSheet
                    estado.marcar(chaveUiMemorizada(alvo), MarcaContato(TipoEscolha.CLIENTE, indice))
                    estado.perguntarChave = null
                    estado.perguntarIndice = null
                },
                onCancelar = {
                    estado.perguntarChave = null
                    estado.perguntarIndice = null
                },
            )
            else -> {
                // O contato saiu da leitura, já virou cliente ou ficou com um número só: não há mais o que perguntar.
                LaunchedEffect(perguntando) {
                    estado.perguntarChave = null
                    estado.perguntarIndice = null
                }
            }
        }
    }
}

/**
 * Só uma tela cheia por cima do app: [TelaCheiaDialog] (Dialog com a largura toda, que entrega os insets ao Compose e fica
 * inteiro dentro da tela no Android 15+; a tela aplica `statusBarsPadding`, `navigationBarsPadding` e `imePadding` por conta
 * própria). Lê os contatos pela [fonte] (fora da thread
 * principal) ao abrir e a cada "Tentar de novo". As escolhas vivem fora do Dialog: sobrevivem à rotação.
 */
@Composable
internal fun ContatosListaDialogo(
    fonte: ContatosFonte,
    clientes: List<ClientEntity>,
    conversas: List<MessagingBindingEntity>,
    onSalvar: (ContatosEscolhas) -> Unit,
    onFechar: () -> Unit,
    salvando: Boolean = false,
    bancoCarregado: Boolean = true,
    fluxo: ContatosFluxo = rememberContatosFluxo(),
) {
    val context = LocalContext.current
    val estado = rememberContatosListaEstado(fluxo)
    var tentativa by rememberSaveable { mutableIntStateOf(0) }
    var leitura by remember { mutableStateOf<LeituraContatos?>(null) }
    val leituraAtual by rememberUpdatedState(leitura)
    val salvandoAtual by rememberUpdatedState(salvando)
    val dono = LocalLifecycleOwner.current
    DisposableEffect(dono, context) {
        val observador = LifecycleEventObserver { _, evento ->
            if (evento == Lifecycle.Event.ON_RESUME && !salvandoAtual) {
                when {
                    leituraAtual is LeituraContatos.SemPermissao -> tentativa++
                    leituraAtual is LeituraContatos.Lidos && !temPermissaoDeContatos(context) -> {
                        leitura = LeituraContatos.SemPermissao
                    }
                }
            }
        }
        dono.lifecycle.addObserver(observador)
        onDispose { dono.lifecycle.removeObserver(observador) }
    }
    LaunchedEffect(fonte, tentativa) {
        leitura = null
        leitura = fonte.ler()
    }
    TelaCheiaDialog(
        // O voltar é da tela (BackHandler): ela pergunta "Sair sem salvar?" antes de fechar. Aqui nada fecha sozinho.
        onDismissRequest = {},
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            ContatosListaTela(
                estado = estado,
                leitura = leitura,
                clientes = clientes,
                conversas = conversas,
                onSalvar = onSalvar,
                onFechar = onFechar,
                onTentarDeNovo = { tentativa++ },
                salvando = salvando,
                bancoCarregado = bancoCarregado,
            )
        }
    }
}

/**
 * O nome repetido que a tela explica com o cartão (09f): quando a busca deixa passar duas ou mais pessoas de UM só nome
 * repetido. Com mais de um nome repetido na busca não há cartão (cada linha continua com a própria dica).
 */
private fun grupoRepetidoUnico(visiveis: List<ContatoReconhecido>): String? {
    val grupos = visiveis.filter { it.nomeRepetido }.groupBy { contactNameKey120(it.contato.nome) }.filterValues { it.size >= 2 }
    return grupos.keys.singleOrNull()
}

// ---------------------------------------------------------------------------------------------------------------------
// Peças
// ---------------------------------------------------------------------------------------------------------------------

/** Fundo do seletor desligado (#F1EDE6; o texto usa `onSurfaceVariant` com alpha 0.8 para manter contraste >= 3:1). */
private val CinzaDoFundoDesligado = Color(0xFFF1EDE6)

/** Acima desta escala de letra o seletor desce para baixo do nome: lado a lado não sobra largura para o nome. */
private const val ESCALA_SELETOR_EMBAIXO = 1.5f

/**
 * Topo da lista de contatos em um único [Layout] para manter Voltar e [BuscaContatos] como filhos permanentes do mesmo pai
 * quando [telaBaixa] muda (ex.: teclado em 360x640), evitando `detach()` e perda de foco no Compose 1.7.6.
 */
@Composable
private fun TopoContatos(
    telaBaixa: Boolean,
    subtituloTexto: String,
    busca: String,
    onBuscar: (String) -> Unit,
    onVoltar: () -> Unit,
    habilitado: Boolean,
    modifier: Modifier = Modifier,
) {
    val cores = MaterialTheme.colorScheme
    Layout(
        contents = listOf(
            {
                IconButton(onClick = onVoltar, enabled = habilitado, modifier = Modifier.size(48.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = ContatosTextos.VOLTAR,
                        tint = if (habilitado) cores.onSurface else cores.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
            },
            {
                BuscaContatos(
                    valor = busca,
                    onValor = onBuscar,
                    habilitado = habilitado,
                )
            },
            {
                if (!telaBaixa) {
                    Text(
                        text = ContatosTextos.LISTA_TITULO,
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
                        color = cores.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                }
            },
            {
                if (!telaBaixa) {
                    Text(
                        text = subtituloTexto,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = cores.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            },
        ),
        modifier = modifier.fillMaxWidth(),
    ) { (voltares, buscas, titulos, subtitulos), limites ->
        val startVoltarPx = 12.dp.roundToPx()
        val startTextoPx = 24.dp.roundToPx()
        val endPx = 24.dp.roundToPx()
        val gapVoltarPx = 4.dp.roundToPx()
        val topPx = (if (telaBaixa) 8.dp else 12.dp).roundToPx()
        val topSubtituloPx = 4.dp.roundToPx()
        val topBuscaAltoPx = 8.dp.roundToPx()

        val larguraLinha1Livre = if (limites.hasBoundedWidth) {
            (limites.maxWidth - startVoltarPx - endPx).coerceAtLeast(0)
        } else {
            Constraints.Infinity
        }
        val alturaTopoLivre = if (limites.hasBoundedHeight) {
            (limites.maxHeight - topPx).coerceAtLeast(0)
        } else {
            Constraints.Infinity
        }

        val voltar = voltares.first().measure(
            Constraints(minWidth = 0, maxWidth = larguraLinha1Livre, minHeight = 0, maxHeight = alturaTopoLivre),
        )
        val buscaNode = buscas.first()

        fun faixaLimites(largura: Int, maxAlt: Int): Constraints = if (limites.hasBoundedWidth) {
            val w = largura.coerceAtLeast(0)
            Constraints(minWidth = w, maxWidth = w, minHeight = 0, maxHeight = maxAlt)
        } else {
            Constraints(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0, maxHeight = maxAlt)
        }

        if (telaBaixa) {
            val buscaPlaceable = buscaNode.measure(
                faixaLimites(
                    largura = limites.maxWidth - startVoltarPx - voltar.width - gapVoltarPx - endPx,
                    maxAlt = alturaTopoLivre,
                ),
            )
            val alturaLinha = maxOf(voltar.height, buscaPlaceable.height)
            val larguraNatural = startVoltarPx + voltar.width + gapVoltarPx + buscaPlaceable.width + endPx
            val largura = if (limites.hasBoundedWidth) limites.maxWidth.coerceAtLeast(0) else larguraNatural.coerceAtLeast(limites.minWidth)
            val alturaBruta = topPx + alturaLinha
            val altura = if (limites.hasBoundedHeight) {
                alturaBruta.coerceIn(limites.minHeight, limites.maxHeight)
            } else {
                alturaBruta.coerceAtLeast(limites.minHeight)
            }
            layout(largura, altura) {
                voltar.placeRelative(startVoltarPx, topPx + Alignment.CenterVertically.align(voltar.height, alturaLinha))
                buscaPlaceable.placeRelative(
                    startVoltarPx + voltar.width + gapVoltarPx,
                    topPx + Alignment.CenterVertically.align(buscaPlaceable.height, alturaLinha),
                )
            }
        } else {
            val titulo = titulos.firstOrNull()?.measure(
                faixaLimites(
                    largura = limites.maxWidth - startVoltarPx - voltar.width - gapVoltarPx - endPx,
                    maxAlt = alturaTopoLivre,
                ),
            )
            val alturaLinha1 = maxOf(voltar.height, titulo?.height ?: 0)

            val ySubtitulo = topPx + alturaLinha1 + topSubtituloPx
            val alturaSubtituloLivre = if (limites.hasBoundedHeight) {
                (limites.maxHeight - ySubtitulo).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val larguraConteudo = limites.maxWidth - startTextoPx - endPx
            val subtitulo = subtitulos.firstOrNull()?.measure(faixaLimites(larguraConteudo, alturaSubtituloLivre))

            val yBusca = ySubtitulo + (subtitulo?.height ?: 0) + topBuscaAltoPx
            val alturaBuscaLivre = if (limites.hasBoundedHeight) {
                (limites.maxHeight - yBusca).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val buscaPlaceable = buscaNode.measure(faixaLimites(larguraConteudo, alturaBuscaLivre))

            val larguraLinha1 = startVoltarPx + voltar.width + gapVoltarPx + (titulo?.width ?: 0) + endPx
            val larguraLinha2 = startTextoPx + (subtitulo?.width ?: 0) + endPx
            val larguraLinha3 = startTextoPx + buscaPlaceable.width + endPx
            val larguraNatural = maxOf(larguraLinha1, larguraLinha2, larguraLinha3)
            val largura = if (limites.hasBoundedWidth) limites.maxWidth.coerceAtLeast(0) else larguraNatural.coerceAtLeast(limites.minWidth)
            val alturaBruta = yBusca + buscaPlaceable.height
            val altura = if (limites.hasBoundedHeight) {
                alturaBruta.coerceIn(limites.minHeight, limites.maxHeight)
            } else {
                alturaBruta.coerceAtLeast(limites.minHeight)
            }
            layout(largura, altura) {
                voltar.placeRelative(startVoltarPx, topPx + Alignment.CenterVertically.align(voltar.height, alturaLinha1))
                titulo?.placeRelative(
                    startVoltarPx + voltar.width + gapVoltarPx,
                    topPx + Alignment.CenterVertically.align(titulo.height, alturaLinha1),
                )
                subtitulo?.placeRelative(startTextoPx, ySubtitulo)
                buscaPlaceable.placeRelative(startTextoPx, yBusca)
            }
        }
    }
}

@Composable
private fun BuscaContatos(valor: String, onValor: (String) -> Unit, modifier: Modifier = Modifier, habilitado: Boolean = true) {
    val cores = MaterialTheme.colorScheme
    val interacao = remember { MutableInteractionSource() }
    val focado by interacao.collectIsFocusedAsState()
    BasicTextField(
        value = valor,
        onValueChange = { if (habilitado) onValor(it) },
        modifier = modifier.fillMaxWidth().semantics { contentDescription = ContatosTextos.BUSCA_CONTATOS },
        enabled = habilitado,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(
            fontSize = 15.sp,
            color = if (habilitado) cores.onSurface else cores.onSurfaceVariant.copy(alpha = 0.8f),
        ),
        cursorBrush = SolidColor(cores.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        interactionSource = interacao,
        decorationBox = { campo ->
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(24.dp),
                color = cores.surface,
                border = BorderStroke(1.dp, if (!habilitado) cores.outlineVariant else if (focado) cores.primary else cores.outline),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = if (valor.isNotEmpty()) 4.dp else 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Search, contentDescription = null, tint = cores.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.weight(1f).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                        if (valor.isEmpty()) {
                            DicaDaBusca(ContatosTextos.BUSCA_CONTATOS, curta = ContatosTextos.BUSCA_CURTA)
                        }
                        campo()
                    }
                    if (valor.isNotEmpty()) {
                        IconButton(onClick = { onValor("") }, enabled = habilitado) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = ContatosTextos.LIMPAR_BUSCA,
                                tint = if (habilitado) cores.onSurfaceVariant else cores.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                        }
                    }
                }
            }
        },
    )
}

/**
 * Todos / Já conversaram / Escolhidos (09 a 09g). A fileira ROLA de lado (com letra grande passa da borda); o escolhido
 * sempre aparece inteiro. Sem número enquanto lê ([contagens] nulo); zero aparece como 0 (09b). Desenhado em 32 dp, 48 dp de toque.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FiltrosContatos(
    filtro: FiltroContatos,
    contagens: ContatosContagens?,
    onFiltro: (FiltroContatos) -> Unit,
    modifier: Modifier = Modifier,
    habilitado: Boolean = true,
) {
    val rolagem = rememberScrollState()
    val meioNaTela = remember { BringIntoViewRequester() }
    var primeiraVez by remember { mutableStateOf(true) }
    LaunchedEffect(filtro, rolagem.maxValue) {
        // Antes da primeira medida o ScrollState diz Int.MAX_VALUE: ainda não dá para saber até onde rolar.
        if (rolagem.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val animar = !primeiraVez
        when (filtro) {
            FiltroContatos.TODOS -> if (animar) rolagem.animateScrollTo(0) else rolagem.scrollTo(0)
            FiltroContatos.ESCOLHIDOS -> if (animar) rolagem.animateScrollTo(rolagem.maxValue) else rolagem.scrollTo(rolagem.maxValue)
            FiltroContatos.JA_CONVERSARAM -> meioNaTela.bringIntoView()
        }
        primeiraVez = false
    }
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rolagem).selectableGroup().padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FiltroDeContatos(
            ContatosTextos.FILTRO_TODOS, contagens?.todos, filtro == FiltroContatos.TODOS,
            { onFiltro(FiltroContatos.TODOS) }, habilitado = habilitado,
        )
        FiltroDeContatos(
            ContatosTextos.FILTRO_JA_CONVERSARAM, contagens?.jaConversaram, filtro == FiltroContatos.JA_CONVERSARAM,
            { onFiltro(FiltroContatos.JA_CONVERSARAM) }, Modifier.bringIntoViewRequester(meioNaTela), habilitado = habilitado,
        )
        FiltroDeContatos(
            ContatosTextos.FILTRO_ESCOLHIDOS, contagens?.escolhidos, filtro == FiltroContatos.ESCOLHIDOS,
            { onFiltro(FiltroContatos.ESCOLHIDOS) }, habilitado = habilitado,
        )
    }
}

@Composable
private fun FiltroDeContatos(
    nome: String,
    quantos: Int?,
    selecionado: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    habilitado: Boolean = true,
) {
    val cores = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .selectable(selected = selecionado, enabled = habilitado, role = Role.Tab, onClick = onClick)
            .semantics { contentDescription = ContatosTextos.filtroDescricao(nome, quantos) },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .clearAndSetSemantics {},
            shape = RoundedCornerShape(50),
            color = if (selecionado) BarberColors.ChipSelected else cores.surface,
            border = if (selecionado) null else BorderStroke(1.dp, if (habilitado) cores.outline else cores.outlineVariant),
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val estilo = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium)
                val corNome = when {
                    selecionado -> cores.onSecondary
                    habilitado -> cores.onSurface
                    else -> cores.onSurfaceVariant.copy(alpha = 0.8f)
                }
                Text(
                    text = nome,
                    style = estilo,
                    color = corNome,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
                if (quantos != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = quantos.toString(),
                        style = estilo,
                        color = when {
                            selecionado -> BarberColors.DarkCardLabel
                            habilitado -> cores.onSurfaceVariant
                            else -> cores.onSurfaceVariant.copy(alpha = 0.8f)
                        },
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

private val CARTAO_LINHA_RAIO = 16.dp
private val CARTAO_LINHA_FORMA_UNICA = RoundedCornerShape(CARTAO_LINHA_RAIO)
private val CARTAO_LINHA_FORMA_TOPO = RoundedCornerShape(topStart = CARTAO_LINHA_RAIO, topEnd = CARTAO_LINHA_RAIO)
private val CARTAO_LINHA_FORMA_BASE = RoundedCornerShape(bottomStart = CARTAO_LINHA_RAIO, bottomEnd = CARTAO_LINHA_RAIO)

/** O cartão com as linhas: cada linha desenha a sua parte da borda, então a lista pode ser preguiçosa (até 5000 contatos). */
internal fun Modifier.cartaoDaLinha(primeiro: Boolean, ultimo: Boolean, fundo: Color, borda: Color): Modifier {
    val forma = when {
        primeiro && ultimo -> CARTAO_LINHA_FORMA_UNICA
        primeiro -> CARTAO_LINHA_FORMA_TOPO
        ultimo -> CARTAO_LINHA_FORMA_BASE
        else -> RectangleShape
    }
    return this
        .clip(forma)
        .background(fundo)
        .drawWithCache {
            val traco = 1.dp.toPx()
            val metade = traco / 2f
            val raioPx = CARTAO_LINHA_RAIO.toPx()
            val r = raioPx - metade
            val extra = raioPx * 2f
            val largura = size.width
            val altura = size.height
            val estilo = Stroke(traco)
            val canto = CornerRadius(r)
            onDrawWithContent {
                drawContent()
                clipRect {
                    when {
                        primeiro && ultimo -> drawRoundRect(borda, Offset(metade, metade), Size(largura - traco, altura - traco), canto, estilo)
                        primeiro -> drawRoundRect(borda, Offset(metade, metade), Size(largura - traco, altura + extra), canto, estilo)
                        ultimo -> drawRoundRect(borda, Offset(metade, -extra), Size(largura - traco, altura + extra - metade), canto, estilo)
                        else -> {
                            drawLine(borda, Offset(metade, 0f), Offset(metade, altura), traco)
                            drawLine(borda, Offset(largura - metade, 0f), Offset(largura - metade, altura), traco)
                        }
                    }
                    if (!primeiro) drawLine(borda, Offset(0f, metade), Offset(largura, metade), traco)
                }
            }
        }
}

/**
 * A linha de um contato: 72 dp. Quem já é cliente, ou já está bloqueado antes de escrever, não tem seletor (só se escolhe quem
 * ainda não é nada). O Bloquear fica desligado quando o nome se repete: o robô só vê o nome do WhatsApp e bloquearia os dois.
 */
@Composable
private fun ContatoLinha(
    item: ContatoReconhecido,
    marca: MarcaContato?,
    tamanhoDoGrupo: Int,
    explicadoPeloCartao: Boolean,
    clienteDoWhatsApp: String?,
    primeiro: Boolean,
    ultimo: Boolean,
    onTocar: (TipoEscolha) -> Unit,
) {
    val cores = MaterialTheme.colorScheme
    val contato = item.contato
    val seletor = item.temSeletor()
    val escala = LocalDensity.current.fontScale
    val letraGrande = escala >= ESCALA_SELETOR_EMBAIXO
    val numero = contato.numeros.firstOrNull()?.numero.orEmpty()
    val textoSecundario: String
    val ehSelo: Boolean
    when {
        item.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp -> {
            textoSecundario = ContatosTextos.jaEClientePeloWhatsApp(clienteDoWhatsApp)
            ehSelo = true
        }
        item.reconhecimento is Reconhecimento.JaECliente -> {
            textoSecundario = numero
            ehSelo = false
        }
        item.marcadorId != null -> {
            textoSecundario = ContatosTextos.JA_BLOQUEADO
            ehSelo = true
        }
        item.nomeRepetido && !explicadoPeloCartao -> {
            textoSecundario = ContatosTextos.comEsteNome(tamanhoDoGrupo)
            ehSelo = true
        }
        item.perguntaNumero() && !item.nomeRepetido -> {
            textoSecundario = ContatosTextos.DOIS_NUMEROS
            ehSelo = false
        }
        else -> {
            textoSecundario = numero
            ehSelo = false
        }
    }
    val linha: @Composable () -> Unit = {
        Column(Modifier.padding(end = 8.dp)) {
            Text(
                text = contato.nome,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
                color = if (seletor) cores.onSurface else cores.onSurfaceVariant,
                maxLines = if (escala > 1f) Int.MAX_VALUE else 2,
                overflow = if (escala > 1f) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
            when {
                item.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp ->
                    SeloDaLinha(Icons.Outlined.Check, BarberColors.Ok, BarberColors.OkText, textoSecundario)
                item.reconhecimento is Reconhecimento.JaECliente -> TextoDaLinha(textoSecundario)
                item.marcadorId != null -> SeloDaLinha(Icons.Outlined.Block, cores.onSurfaceVariant, cores.onSurfaceVariant, textoSecundario)
                item.nomeRepetido && !explicadoPeloCartao ->
                    SeloDaLinha(Icons.Outlined.WarningAmber, BarberColors.WaitingDot, BarberColors.WaitingText, textoSecundario)
                else -> TextoDaLinha(textoSecundario)
            }
        }
    }
    val descricaoDoNumero = if (item.nomeRepetido) contato.numeros.firstOrNull()?.numero else null
    Box(Modifier.fillMaxWidth().heightIn(min = 72.dp).cartaoDaLinha(primeiro, ultimo, cores.surface, cores.outlineVariant)) {
        when {
            // "Já é cliente" desce para baixo quando, ao lado, o texto da segunda linha não caberia inteiro numa linha.
            !seletor -> {
                val estiloSecundario = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = if (ehSelo) FontWeight.Medium else FontWeight.Normal,
                )
                val medidor = rememberTextMeasurer()
                val densidade = LocalDensity.current
                val layoutDirection = LocalLayoutDirection.current
                val extra = if (ehSelo) 28.dp else 8.dp
                val larguraSecundaria = remember(textoSecundario, estiloSecundario, extra, densidade, layoutDirection, medidor) {
                    with(densidade) { medidor.measure(textoSecundario, estiloSecundario).size.width + extra.roundToPx() }
                }
                AoLadoOuEmbaixo(
                    principal = { Box { linha() } },
                    lateral = {
                        if (item.reconhecimento is Reconhecimento.JaECliente) {
                            Text(
                                text = ContatosTextos.JA_E_CLIENTE,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
                                color = cores.onSurfaceVariant,
                                textAlign = TextAlign.End,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).semantics(mergeDescendants = true) {},
                    larguraMinima = larguraSecundaria,
                    sempreAoLado = escala <= 1f,
                    vaoEmbaixo = 4.dp,
                )
            }
            letraGrande -> Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)) {
                linha()
                Seletor(item, marca, descricaoDoNumero, onTocar, Modifier.fillMaxWidth().padding(top = 4.dp), larguraTotal = true)
            }
            // Letra pouco maior: fica ao lado enquanto o nome não precisar partir uma palavra; senão desce, inteiro.
            else -> {
                // Ao lado, o texto que aparece na segunda linha também tem de caber inteiro: senão o seletor desce.
                val estiloSecundario = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = if (ehSelo) FontWeight.Medium else FontWeight.Normal,
                )
                val medidor = rememberTextMeasurer()
                val densidade = LocalDensity.current
                val layoutDirection = LocalLayoutDirection.current
                val extra = if (ehSelo) 28.dp else 8.dp
                val larguraSecundaria = remember(textoSecundario, estiloSecundario, extra, densidade, layoutDirection, medidor) {
                    with(densidade) { medidor.measure(textoSecundario, estiloSecundario).size.width + extra.roundToPx() }
                }
                AoLadoOuEmbaixo(
                    principal = { Box(Modifier.padding(vertical = 6.dp)) { linha() } },
                    lateral = { Seletor(item, marca, descricaoDoNumero, onTocar, Modifier, larguraTotal = false) },
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    larguraMinima = larguraSecundaria,
                    sempreAoLado = escala <= 1f,
                )
            }
        }
    }
}

@Composable
private fun TextoDaLinha(texto: String) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun SeloDaLinha(icone: ImageVector, corDoIcone: Color, corDoTexto: Color, texto: String) {
    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.Top) {
        Icon(icone, contentDescription = null, tint = corDoIcone, modifier = Modifier.padding(top = 1.dp).size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = texto,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
            color = corDoTexto,
        )
    }
}

/** O seletor Cliente | Bloquear. Desenhado em 36 dp, 48 dp de toque; um só marcado por vez, e tocar no marcado desmarca. */
@Composable
private fun Seletor(
    item: ContatoReconhecido,
    marca: MarcaContato?,
    numeroSeRepetido: String?,
    onTocar: (TipoEscolha) -> Unit,
    modifier: Modifier,
    larguraTotal: Boolean,
) {
    val nome = item.contato.nome
    val estiloRotulo = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
    val cliente: @Composable (Modifier, Boolean) -> Unit = { m, empilhado ->
        SegmentoDoSeletor(
            rotulo = ContatosTextos.SELETOR_CLIENTE,
            descricao = ContatosTextos.seletorDescricao(ContatosTextos.SELETOR_CLIENTE, nome, numeroSeRepetido),
            tipo = TipoEscolha.CLIENTE,
            selecionado = marca?.tipo == TipoEscolha.CLIENTE,
            habilitado = true,
            onTocar = onTocar,
            larguraTotal = larguraTotal,
            empilhado = empilhado,
            estiloRotulo = estiloRotulo,
            modifier = m,
        )
    }
    val bloquear: @Composable (Modifier, Boolean) -> Unit = { m, empilhado ->
        SegmentoDoSeletor(
            rotulo = ContatosTextos.SELETOR_BLOQUEAR,
            descricao = ContatosTextos.seletorDescricao(ContatosTextos.SELETOR_BLOQUEAR, nome, numeroSeRepetido),
            tipo = TipoEscolha.BLOQUEAR,
            selecionado = marca?.tipo == TipoEscolha.BLOQUEAR,
            habilitado = item.bloquearLiberado,
            onTocar = onTocar,
            larguraTotal = larguraTotal,
            empilhado = empilhado,
            estiloRotulo = estiloRotulo,
            modifier = m,
        )
    }
    if (larguraTotal) {
        val medidor = rememberTextMeasurer()
        val densidade = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val maiorRotulo = remember(estiloRotulo, densidade, layoutDirection, medidor) {
            maxOf(
                with(densidade) {
                    medidor.measure(ContatosTextos.SELETOR_CLIENTE, estiloRotulo, softWrap = false, maxLines = 1).size.width.toDp()
                },
                with(densidade) {
                    medidor.measure(ContatosTextos.SELETOR_BLOQUEAR, estiloRotulo, softWrap = false, maxLines = 1).size.width.toDp()
                },
            )
        }
        BoxWithConstraints(modifier.selectableGroup()) {
            val metade = maxWidth / 2
            // 12 dp desconta borda (até 1,5 dp de cada lado) e padding horizontal (4 dp de cada lado) de SegmentoDoSeletor, com 1 dp de folga.
            val empilhar = maiorRotulo > metade - 12.dp
            if (empilhar) {
                Column(Modifier.fillMaxWidth()) {
                    cliente(Modifier.fillMaxWidth(), true)
                    bloquear(Modifier.fillMaxWidth(), true)
                }
            } else {
                Row(Modifier.fillMaxWidth()) {
                    cliente(Modifier.weight(1f), false)
                    bloquear(Modifier.weight(1f), false)
                }
            }
        }
    } else {
        Row(modifier.selectableGroup()) {
            cliente(Modifier, false)
            bloquear(Modifier, false)
        }
    }
}

@Composable
private fun SegmentoDoSeletor(
    rotulo: String,
    descricao: String,
    tipo: TipoEscolha,
    selecionado: Boolean,
    habilitado: Boolean,
    onTocar: (TipoEscolha) -> Unit,
    larguraTotal: Boolean,
    empilhado: Boolean,
    estiloRotulo: TextStyle,
    modifier: Modifier,
) {
    val cores = MaterialTheme.colorScheme
    val esquerda = tipo == TipoEscolha.CLIENTE
    val forma = if (empilhado) {
        RoundedCornerShape(
            topStart = if (esquerda) 18.dp else 0.dp, topEnd = if (esquerda) 18.dp else 0.dp,
            bottomStart = if (esquerda) 0.dp else 18.dp, bottomEnd = if (esquerda) 0.dp else 18.dp,
        )
    } else {
        RoundedCornerShape(
            topStart = if (esquerda) 18.dp else 0.dp, bottomStart = if (esquerda) 18.dp else 0.dp,
            topEnd = if (esquerda) 0.dp else 18.dp, bottomEnd = if (esquerda) 0.dp else 18.dp,
        )
    }
    val bloquearMarcado = selecionado && tipo == TipoEscolha.BLOQUEAR
    val fundo: Color
    val traco: Color
    val tinta: Color
    when {
        !habilitado -> { fundo = CinzaDoFundoDesligado; traco = cores.outlineVariant; tinta = cores.onSurfaceVariant.copy(alpha = 0.8f) }
        selecionado && tipo == TipoEscolha.CLIENTE -> { fundo = BarberColors.ChipSelected; traco = BarberColors.ChipSelected; tinta = cores.onSecondary }
        bloquearMarcado -> { fundo = cores.errorContainer; traco = cores.error; tinta = cores.error }
        // Contorno sólido do tema (outline >= 3:1 sobre surface para WCAG 1.4.11 de controle ativo).
        else -> { fundo = cores.surface; traco = cores.outline; tinta = cores.onSurfaceVariant }
    }
    Box(
        modifier = modifier
            .sizeIn(minWidth = 68.dp, minHeight = 48.dp)
            .selectable(selected = selecionado, enabled = habilitado, role = Role.RadioButton, onClick = { onTocar(tipo) })
            .semantics { contentDescription = descricao },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            // 68 dp por segmento, como no desenho (o nome ganha o resto da linha); cresce se a letra grande pedir, para o rótulo
            // nunca sair cortado, e preenche quando o seletor ocupa a linha toda.
            modifier = (if (larguraTotal) Modifier.fillMaxWidth() else Modifier.widthIn(min = 68.dp))
                .heightIn(min = 36.dp)
                .clip(forma)
                .background(fundo)
                .border(if (bloquearMarcado) 1.5.dp else 1.dp, traco, forma)
                .padding(horizontal = 4.dp, vertical = 8.dp)
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = rotulo,
                style = estiloRotulo,
                color = tinta,
                textAlign = TextAlign.Center,
                maxLines = if (empilhado) Int.MAX_VALUE else 1,
                softWrap = empilhado,
            )
        }
    }
}

/** 09f e o aviso do teto de 5000: cartão âmbar do tema com ícone de alerta. */
@Composable
private fun CartaoDeAviso(titulo: String, texto: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = BarberColors.WaitingCard,
        border = BorderStroke(1.2.dp, BarberColors.WaitingBorder),
    ) {
        Row(Modifier.padding(16.dp)) {
            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = BarberColors.WaitingDot, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = titulo,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold),
                    color = BarberColors.WaitingText,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = texto,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                    color = BarberColors.WaitingHelp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** 09c: o botão "Marcar os N como cliente" no alto de Já conversaram (a confirmação vem antes de marcar). */
@Composable
private fun CartaoMarcarTodos(quantos: Int, onClick: () -> Unit, modifier: Modifier = Modifier, habilitado: Boolean = true) {
    val cores = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = cores.surface,
        border = BorderStroke(1.dp, cores.outlineVariant),
    ) {
        Box(Modifier.padding(12.dp)) {
            ListaBotaoContorno(texto = ContatosTextos.marcarOsN(quantos), onClick = onClick, icone = Icons.Outlined.Check, habilitado = habilitado)
        }
    }
}

/** O meio da tela quando não há lista: ícone, título, texto e (se houver) um botão. */
@Composable
private fun EstadoVazio(
    icone: ImageVector,
    titulo: String,
    texto: String,
    botao: String? = null,
    onBotao: () -> Unit = {},
    liveRegion: LiveRegionMode? = null,
) {
    val cores = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icone, contentDescription = null, tint = cores.outline, modifier = Modifier.size(48.dp))
        Text(
            text = titulo,
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold),
            color = cores.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 20.dp)
                .semantics {
                    heading()
                    if (liveRegion != null) this.liveRegion = liveRegion
                },
        )
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = cores.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        if (botao != null) ListaBotaoContorno(texto = botao, onClick = onBotao, modifier = Modifier.padding(top = 24.dp), larguraTotal = false)
    }
}

/**
 * 09d: cinco linhas em esqueleto enquanto os contatos são lidos. Em pé é só enfeite (o subtítulo acima já anuncia
 * "Lendo os contatos do celular…"); em [anunciarLeitura] (tela baixa, sem subtítulo) o próprio esqueleto anuncia a
 * leitura para o leitor de tela.
 */
@Composable
private fun EsqueletoDaLista(
    anunciarLeitura: Boolean = false,
    textoLeitura: String = ContatosTextos.LISTA_LENDO,
) {
    val cores = MaterialTheme.colorScheme
    val larguras = listOf(112.dp, 92.dp, 124.dp, 80.dp, 104.dp)
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 4.dp)
            .clearAndSetSemantics {
                if (anunciarLeitura) {
                    contentDescription = textoLeitura
                    liveRegion = LiveRegionMode.Polite
                }
            },
    ) {
        for ((i, largura) in larguras.withIndex()) {
            Row(
                modifier = Modifier.fillMaxWidth().height(72.dp).cartaoDaLinha(i == 0, i == larguras.lastIndex, cores.surface, cores.outlineVariant)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Box(Modifier.width(largura).height(14.dp).clip(RoundedCornerShape(7.dp)).background(cores.surfaceVariant))
                    Box(Modifier.padding(top = 10.dp).width(92.dp).height(10.dp).clip(RoundedCornerShape(5.dp)).background(CinzaDoFundoDesligado))
                }
                Box(Modifier.width(136.dp).height(36.dp).clip(RoundedCornerShape(18.dp)).background(CinzaDoFundoDesligado))
            }
        }
    }
}

/** O rodapé: o resumo das escolhas e o botão principal. "Salvar escolhas" só liga com alguma escolha (09d desligado). */
@Composable
private fun Rodape(
    resumo: String,
    vazio: Boolean,
    ligado: Boolean,
    onSalvar: () -> Unit,
    compacto: Boolean = false,
    salvando: Boolean = false,
) {
    val cores = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(cores.surface)) {
        HorizontalDivider(color = cores.outlineVariant)
        if (compacto) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .ladosLivres()
                    .safeBottomBarPadding()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                val densidade = LocalDensity.current
                val medidor = rememberTextMeasurer()
                val larguraDisponivelPx = constraints.maxWidth
                val estiloResumoBase = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                )
                val estiloResumo = remember(resumo, estiloResumoBase, larguraDisponivelPx, densidade, medidor) {
                    estiloSemPartirPalavra(resumo, estiloResumoBase, larguraDisponivelPx, medidor)
                }
                val larguraMinimaResumo = remember(resumo, estiloResumo, densidade, medidor) {
                    maiorPalavraPx(resumo, estiloResumo, medidor)
                }
                val estiloBotao = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium)
                val empilhar = remember(
                    larguraDisponivelPx,
                    larguraMinimaResumo,
                    estiloBotao,
                    salvando,
                    densidade,
                    medidor,
                ) {
                    val extrasBotao = 32.dp + if (salvando) 26.dp else 0.dp
                    val larguraBotaoPx = medidor.measure(
                        ContatosTextos.SALVAR_ESCOLHAS,
                        estiloBotao,
                        softWrap = false,
                        maxLines = 1,
                    ).size.width + with(densidade) { extrasBotao.roundToPx() }
                    val vaoPx = with(densidade) { 16.dp.roundToPx() }
                    val sobraPx = (larguraDisponivelPx - larguraBotaoPx - vaoPx).coerceAtLeast(0)
                    larguraBotaoPx > larguraDisponivelPx || larguraMinimaResumo > sobraPx
                }
                if (empilhar) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = resumo,
                            style = estiloResumo,
                            color = if (vazio) cores.onSurfaceVariant else cores.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        ListaBotaoPrincipal(
                            texto = ContatosTextos.SALVAR_ESCOLHAS,
                            onClick = onSalvar,
                            habilitado = ligado,
                            larguraTotal = true,
                            alturaMinima = 48.dp,
                            carregando = salvando,
                        )
                    }
                } else {
                    AoLadoOuEmbaixo(
                        principal = {
                            Text(
                                text = resumo,
                                style = estiloResumo,
                                color = if (vazio) cores.onSurfaceVariant else cores.onSurface,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        },
                        lateral = {
                            ListaBotaoPrincipal(
                                texto = ContatosTextos.SALVAR_ESCOLHAS,
                                onClick = onSalvar,
                                habilitado = ligado,
                                larguraTotal = false,
                                alturaMinima = 48.dp,
                                carregando = salvando,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        larguraMinima = larguraMinimaResumo,
                        vao = 16.dp,
                        vaoEmbaixo = 8.dp,
                    )
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().ladosLivres().safeBottomBarPadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 16.dp)) {
                Text(
                    text = resumo,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
                    color = if (vazio) cores.onSurfaceVariant else cores.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
                ListaBotaoPrincipal(texto = ContatosTextos.SALVAR_ESCOLHAS, onClick = onSalvar, habilitado = ligado, carregando = salvando)
            }
        }
    }
}

/** O botão cheio de cor do app (terracota), 56 dp, na largura toda. Desligado: o cinza-quente do tema. */
@Composable
internal fun ListaBotaoPrincipal(
    texto: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    habilitado: Boolean = true,
    larguraTotal: Boolean = true,
    alturaMinima: Dp = 56.dp,
    carregando: Boolean = false,
) {
    val cores = MaterialTheme.colorScheme
    val tinta = if (habilitado) cores.onPrimary else cores.onSurfaceVariant.copy(alpha = 0.8f)
    Box(
        modifier = modifier
            .then(if (larguraTotal) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = alturaMinima)
            .clip(RoundedCornerShape(16.dp))
            .background(if (habilitado) cores.primary else cores.surfaceVariant)
            .clickable(enabled = habilitado, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (carregando) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = tinta,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = texto,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                    color = tinta,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            Text(
                text = texto,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                color = tinta,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Texto simples, 48 dp de altura, na largura toda ("Cancelar" da folha 09g e "Desfazer esta importação" do 10). */
@Composable
internal fun ListaBotaoDeTexto(texto: String, onClick: () -> Unit, modifier: Modifier = Modifier, habilitado: Boolean = true) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(enabled = habilitado, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
            color = if (habilitado) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
        )
    }
}

/** Pílula de contorno, 48 dp. [larguraTotal]: ocupa a largura toda (dentro do cartão de Marcar os N). */
@Composable
private fun ListaBotaoContorno(
    texto: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icone: ImageVector? = null,
    larguraTotal: Boolean = true,
    habilitado: Boolean = true,
) {
    val cores = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = habilitado,
        modifier = modifier
            .then(if (larguraTotal) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = 48.dp)
            .semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = if (habilitado) cores.surface else cores.surfaceVariant,
        contentColor = if (habilitado) cores.onSurface else cores.onSurfaceVariant.copy(alpha = 0.8f),
        border = BorderStroke(1.dp, cores.outline),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 24.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icone != null) {
                Icon(icone, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = texto,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** A partir daqui os dois botões vão um embaixo do outro, alinhado a `ConfirmacaoPilula`. */
private const val ESCALA_BOTOES_EMPILHADOS = 1.3f

/**
 * Caixa de confirmação (09c e 09e): título 20 em negrito, texto 15, botões de 48 dp. Lado a lado quando os dois rótulos cabem
 * na metade; senão um sobre o outro, com a largura toda (09e). Em [perigoso] o botão de confirmar é vermelho.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfirmacaoDialogo(
    titulo: String,
    texto: String,
    textoExtra: String?,
    cancelar: String,
    confirmar: String,
    perigoso: Boolean,
    sempreEmpilhado: Boolean,
    onCancelar: () -> Unit,
    onConfirmar: () -> Unit,
) {
    val cores = MaterialTheme.colorScheme
    val medidor = rememberTextMeasurer()
    val densidade = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val estiloBotao = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val empilhaPorLetra = densidade.fontScale >= ESCALA_BOTOES_EMPILHADOS
    BasicAlertDialog(onDismissRequest = onCancelar, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 560.dp).fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = cores.surface,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp)) {
                Text(
                    text = titulo,
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = cores.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = texto,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = cores.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                if (textoExtra != null) {
                    Text(
                        text = textoExtra,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
                        color = cores.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 24.dp)) {
                    val metade = (maxWidth - 12.dp) / 2
                    val maiorRotulo = remember(cancelar, confirmar, estiloBotao, densidade, layoutDirection, medidor) {
                        maxOf(
                            with(densidade) { medidor.measure(cancelar, estiloBotao).size.width.toDp() },
                            with(densidade) { medidor.measure(confirmar, estiloBotao).size.width.toDp() },
                        )
                    }
                    // 32 dp desconta o respiro horizontal (16 dp de cada lado) dentro da pílula.
                    val empilha = sempreEmpilhado || empilhaPorLetra || maiorRotulo > metade - 32.dp
                    val botaoCancelar: @Composable (Modifier) -> Unit = { m -> BotaoDaCaixa(cancelar, preenchido = false, perigoso = false, onClick = onCancelar, modifier = m) }
                    val botaoConfirmar: @Composable (Modifier) -> Unit = { m -> BotaoDaCaixa(confirmar, preenchido = true, perigoso = perigoso, onClick = onConfirmar, modifier = m) }
                    if (empilha) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            botaoCancelar(Modifier.fillMaxWidth())
                            botaoConfirmar(Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            botaoCancelar(Modifier.weight(1f))
                            botaoConfirmar(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BotaoDaCaixa(rotulo: String, preenchido: Boolean, perigoso: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val cores = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = when {
            !preenchido -> cores.surface
            perigoso -> cores.error
            else -> cores.primary
        },
        contentColor = when {
            !preenchido -> cores.onSurface
            perigoso -> cores.onError
            else -> cores.onPrimary
        },
        border = if (preenchido) null else BorderStroke(1.dp, cores.outline),
    ) {
        Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            Text(
                text = rotulo,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                textAlign = TextAlign.Center,
            )
        }
    }
}
