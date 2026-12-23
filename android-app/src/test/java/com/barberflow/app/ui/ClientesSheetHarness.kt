package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClienteDetalheModelo
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.clientesNowEpochMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Base das folhas da tela Clientes (T6): um banco de verdade em memória, o relógio fixo (09:10 de 20/12/2026 em São Paulo) e
 * um "host" que roda cada gravação como o aplicativo roda (fora da tela, devolvendo o texto do aviso). Os testes escrevem
 * no banco pelas MESMAS funções da tela e conferem o que ficou lá, não só o que apareceu.
 */
abstract class ClientesSheetHarness : ClientesHarness() {
    protected val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    protected fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    protected val agora: Long = at("09:10")

    protected lateinit var db: AppDatabase
    protected lateinit var acoes: ClientesAcoes
    protected lateinit var bindings: ConversationBindings
    protected val saiuDaEspera = CopyOnWriteArrayList<String>()
    protected val mensagens = CopyOnWriteArrayList<String>()
    private var escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Liga o "gravando": os botões que gravam ficam desligados e a folha não fecha por arrasto. */
    protected var ocupado by mutableStateOf(false)

    // O que o banco tem (as mesmas listas que a tela leria), para montar o detalhe sem repetir a consulta.
    protected val clientesNoBanco = mutableListOf<ClientEntity>()
    protected val conversasNoBanco = mutableListOf<MessagingBindingEntity>()
    protected val sessoesNoBanco = mutableListOf<ConversationSessionEntity>()
    protected val horariosNoBanco = mutableListOf<AppointmentEntity>()

    @Before
    fun abreBanco() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        acoes = ClientesAcoes(db, onLeftWaiting = { saiuDaEspera += it })
        bindings = ConversationBindings(db, onLeftWaiting = { saiuDaEspera += it })
        clientesNowEpochMs = { agora }
        escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ocupado = false
    }

    @After
    fun fechaBanco() {
        escopo.cancel()
        clientesNowEpochMs = System::currentTimeMillis
        db.close()
    }

    internal fun hostAgora(): ScreenHost = ScreenHost(
        busy = ocupado,
        execute = { bloco -> escopo.launch { mensagens += bloco() } },
        navigate = {},
        onOpenAppointment = {},
    )

    // ---- Elenco inventado ---------------------------------------------------------------------------------------

    protected fun cliente(nome: String, telefone: String = "", source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id = "c-" + nome.lowercase().replace(' ', '-'), name = nome, phone = telefone, source = source, nameConfirmed = confirmado)

    protected fun conversa(
        id: String,
        rotulo: String,
        cliente: ClientEntity?,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
        lastSeenAt: Long = at("09:00"),
    ) = MessagingBindingEntity(
        conversationId = "wa:" + id.padEnd(64, '0'),
        displayLabel = rotulo,
        clientId = cliente?.id,
        paused = paused,
        lastSeenAt = lastSeenAt,
        automationSince = at("08:00"),
        blocked = blocked,
        invalidStreak = invalidStreak,
        pausedAt = pausedAt,
    )

    protected fun horaDe(clientId: String, hhmm: String, day: String, status: String = "CONFIRMED") =
        AppointmentEntity("a-$clientId-$day", clientId, "p", "s", at(hhmm, day), at(hhmm, day) + 1_800_000L, status)

    /** Grava tudo no banco e guarda as listas para [detalheDe]. */
    protected fun semear(
        clientes: List<ClientEntity> = emptyList(),
        conversas: List<MessagingBindingEntity> = emptyList(),
        sessoes: List<ConversationSessionEntity> = emptyList(),
        horarios: List<AppointmentEntity> = emptyList(),
    ) {
        runBlocking {
            clientes.forEach { db.dao().saveClient(it) }
            conversas.forEach { db.dao().saveMessagingBinding(it) }
            sessoes.forEach { db.dao().saveConversation(it) }
            horarios.forEach { db.dao().insertAppointment(it) }
        }
        clientesNoBanco += clientes
        conversasNoBanco += conversas
        sessoesNoBanco += sessoes
        horariosNoBanco += horarios
    }

    internal fun linhaDe(nome: String): ClienteLinhaModelo {
        for (filtro in FiltroClientes.entries) {
            val modelo = montarClientes(clientesNoBanco, conversasNoBanco, sessoesNoBanco, horariosNoBanco, agora, zone, filtro)
            (modelo.linhas + modelo.queEscreveram).firstOrNull { it.nome == nome }?.let { return it }
        }
        error("sem linha para $nome")
    }

    internal fun detalheDe(nome: String, roboLigado: Boolean = true): ClienteDetalheModelo =
        montarDetalhe(linhaDe(nome), clientesNoBanco, conversasNoBanco, sessoesNoBanco, horariosNoBanco, agora, zone, if (roboLigado) RoboAgora.RESPONDE else RoboAgora.DESLIGADO)

    // ---- Esperar o que roda fora da tela --------------------------------------------------------------------------

    protected fun esperar(mensagem: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(mensagem, condicao())
    }

    protected fun clientesDoBanco(): List<ClientEntity> = runBlocking { db.dao().clients().first() }

    protected fun conversasDoBanco(): List<MessagingBindingEntity> = runBlocking { db.dao().messagingBindings().first() }

    /** Relê as conversas do banco (depois de algo que gravou por fora das listas semeadas, como o marcador). */
    protected fun recarregarConversas() {
        conversasNoBanco.clear()
        conversasNoBanco += conversasDoBanco()
    }

    protected fun binding(id: String): MessagingBindingEntity? = runBlocking { db.dao().messagingBinding(id) }

    protected fun clienteNoBanco(id: String): ClientEntity? = runBlocking { db.dao().client(id) }

    // ---- Campos de texto e botões desligados ----------------------------------------------------------------------

    private fun campo(rotulo: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.contains(SemanticsActions.SetText) &&
                no.walk().any { filho -> filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
        } ?: error("nenhum campo '$rotulo' na tela; tem: ${texts()}")

    protected fun digitar(rotulo: String, valor: String) {
        check(campo(rotulo).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(valor))) { "o campo '$rotulo' recusou o texto" }
        settle()
    }

    /** O texto que o campo DESENHA (com a transformação visual): "Sem telefone" no campo vazio não está no valor, está no desenho. */
    protected fun textoDesenhadoDoCampo(rotulo: String): String {
        val resultados = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val acao = campo(rotulo).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: error("sem layout do campo '$rotulo'")
        acao.invoke(resultados)
        return resultados.first().layoutInput.text.text
    }

    protected fun valorDoCampo(rotulo: String): String = campo(rotulo).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    protected fun desligado(texto: String): Boolean = !clickableWithText(texto).isEnabled()
}
