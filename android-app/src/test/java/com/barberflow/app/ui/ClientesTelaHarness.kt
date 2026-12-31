package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Before
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * O que a tela Clientes inteira precisa para ser montada em teste (T7): o banco de verdade, os dados relidos depois de cada
 * gravação como o aplicativo faz, o elenco inventado do desenho e a hora fixa (09:10 de 20/12/2026 em São Paulo).
 */
abstract class ClientesTelaHarness : ClientesSheetHarness() {
    internal var dados by mutableStateOf<AppData?>(null)
    protected var robo by mutableStateOf<RobotStatus?>(robotLigado())
    protected val avisosDoTopo = CopyOnWriteArrayList<String>()
    protected val destinos = CopyOnWriteArrayList<Destination>()
    protected var escopoTela = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Liga o que o host de verdade faz quando já há outra gravação em andamento: o bloco é jogado fora em silêncio. */
    protected var descartaBlocos = false

    /** O pedido "abrir em Com você" que a Hoje faz (T15). A tela o atende UMA vez e avisa; o aplicativo então apaga o pedido, como aqui. */
    protected var pedidoComVoce by mutableStateOf(false)
    protected val pedidosAtendidos = AtomicInteger()

    /** Cada aviso do celular tocado soma um: a tela fecha o que estiver aberto por cima da lista. */
    protected var avisosTocados by mutableStateOf(0)

    /** A agenda do celular de mentira (T11 a T14). Nula: a tela usa a de verdade, que sem permissão nada lê. */
    internal var fonteDeContatos: ContatosFonte? = null
    internal var aoTentarDeNovo: () -> Unit = {}

    /** Tirar e pôr a tela de volta é o que a troca de aba faz: a tela sai da composição e entra de novo (uma "volta à tela"). */
    protected var telaVisivel by mutableStateOf(true)

    /** O relógio da faixa Desfazer: o `delay` de verdade não anda com o Looper do Robolectric, então o teste que precisa do tempo troca por um portão. */
    protected var relogioDaFaixa: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }

    @Before
    fun abreTela() {
        escopoTela = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        robo = robotLigado()
        dados = null
        descartaBlocos = false
        pedidoComVoce = false
        pedidosAtendidos.set(0)
        avisosTocados = 0
        fonteDeContatos = null
        aoTentarDeNovo = {}
        telaVisivel = true
        relogioDaFaixa = { kotlinx.coroutines.delay(it) }
    }

    @After
    fun fechaTela() {
        escopoTela.cancel()
    }

    protected fun robotLigado() = RobotStatus(
        licensed = true, notificationPermission = true, listenerConnected = true, operationalConsent = true, paused = false,
    )

    internal fun lerDados(carregado: Boolean = true) = runBlocking {
        AppData(
            services = emptyList(),
            professionals = emptyList(),
            clients = db.dao().clients().first(),
            appointments = db.dao().appointments().first(),
            workingHours = emptyList(),
            timeBlocks = emptyList(),
            messagingBindings = db.dao().messagingBindings().first(),
            botSettings = null,
            zone = zone,
            clientsLoaded = carregado,
            messagingBindingsLoaded = carregado,
            conversations = db.dao().conversations().first(),
        )
    }

    internal fun hostTela() = ScreenHost(
        busy = ocupado,
        execute = { bloco ->
            if (!descartaBlocos) escopoTela.launch {
                runCatching { bloco() }
                    .onSuccess { mensagens += it }
                    .onFailure { avisosDoTopo += it.message.orEmpty() }
                val novos = lerDados()
                withContext(Dispatchers.Main) { dados = novos }
            }
        },
        navigate = { destinos += it },
        onOpenAppointment = {},
    )

    protected fun abrirTela(escala: Float? = null, carregado: Boolean = true) {
        dados = lerDados(carregado)
        mostrar(fontScale = escala) {
            val atuais = dados
            if (atuais != null && telaVisivel) {
                ClientesTela(
                    db = db, data = atuais, host = hostTela(), robot = robo, esperarAviso = { relogioDaFaixa(it) },
                    abrirComVoce = pedidoComVoce, dismissOverlaysSeq = avisosTocados,
                    onComVoceAtendido = { pedidosAtendidos.incrementAndGet(); pedidoComVoce = false },
                    fonteDeContatos = fonteDeContatos,
                    onTentarDeNovo = { aoTentarDeNovo() },
                )
            }
        }
    }

    // ---- O elenco do desenho (tela 01), em escala menor ------------------------------------------------------------------

    protected val andre = cliente("André Souza", "(34) 99811-2020")
    protected val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    protected val renato = cliente("Renato Dias", "(34) 99671-4402")
    protected val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")

    protected val conversaAndre = conversa("a1", "André Souza", andre, lastSeenAt = at("09:00"))
    protected val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"), lastSeenAt = at("08:58"))
    protected val conversaRenato = conversa("r1", "Renato Dias", renato, paused = true, pausedAt = 0L, lastSeenAt = at("08:20"))
    protected val conversaRodrigo = conversa("g1", "Rodrigo Alves", rodrigo, paused = true, blocked = true, lastSeenAt = at("08:00"))
    protected val estranho = conversa("e1", "+55 34 99877-1203", null, lastSeenAt = at("09:05"))
    protected val estranhoDeOntem = conversa("e2", "+55 34 99102-7744", null, lastSeenAt = at("08:00", "2026-12-19"))
    protected val thiago = conversa("t1", "Thiago", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40"))
    protected val estranhoBloqueado = conversa("e3", "+55 34 98811-0022", null, paused = true, blocked = true, lastSeenAt = at("08:00", "2026-12-19"))

    protected fun semearElenco() = semear(
        clientes = listOf(andre, bruno, renato, rodrigo),
        conversas = listOf(conversaAndre, conversaBruno, conversaRenato, conversaRodrigo, estranho, estranhoDeOntem, thiago, estranhoBloqueado),
        horarios = listOf(
            horaDe(andre.id, "10:00", "2026-11-28"), horaDe(bruno.id, "10:00", "2026-12-03"), horaDe(rodrigo.id, "10:00", "2026-10-14"),
        ),
    )

    /** Toca no cartão e espera passar a trava contra o segundo toque de um toque duplo. */
    protected fun abrirSemCadastro() {
        clicar(ClientesTextos.SEM_CADASTRO_TITULO)
        settle()
        assertNotNull("a página abriu", nodeWithDescriptionOrNull("Voltar"))
    }

    protected fun topo(texto: String): Float = nodeWithText(texto).boundsInRoot.top

    protected fun topoDaLinha(nome: String): Float = linhaWithNome(nome).boundsInRoot.top

    protected fun topoDaDescricao(descricao: String): Float = nodeWithDescription(descricao).boundsInRoot.top

    protected fun campoDeBusca(): SemanticsNode = allNodes().first {
        it.config.contains(SemanticsActions.SetText) &&
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ClientesTextos.DESCRICAO_BUSCA)
    }

    protected fun buscar(valor: String) {
        check(campoDeBusca().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(valor))) { "a busca recusou o texto" }
        settle()
    }

    protected fun filtroSelecionado(descricao: String): Boolean? =
        nodeWithDescription(descricao).config.getOrNull(SemanticsProperties.Selected)

    protected fun marcadoresNoBanco() = runBlocking { db.clientesDao().contactPreBlocks() }
}
