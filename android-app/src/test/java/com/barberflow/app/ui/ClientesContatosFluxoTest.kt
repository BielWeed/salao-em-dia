package com.barberflow.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.contatos.ContatosCaminho
import com.barberflow.app.contatos.ContatosFluxo
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.EtapaContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.MarcaContato
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.messaging.BarberRequestThrottle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Trazer dos contatos" e "Bloquear dos contatos" ligados à tela Clientes (integração da T7 com T11, T12 e T13): o caminho
 * inteiro dos desenhos 07 a 10b com o banco de verdade e uma agenda de mentira (só o elenco inventado). A tela de resultado
 * guarda o recibo fora da composição, então ele sobrevive à rotação.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesContatosFluxoTest : ClientesTelaHarness() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    /** A agenda do celular: conta as leituras e pode segurar a resposta num portão. */
    private class AgendaFalsa(@Volatile var leitura: LeituraContatos) : ContatosFonte {
        val leituras = AtomicInteger()

        @Volatile var portao: CompletableDeferred<Unit>? = null

        override suspend fun ler(): LeituraContatos {
            leituras.incrementAndGet()
            portao?.await()
            return leitura
        }
    }

    private fun celular(chave: String, nome: String, numero: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, listOf(NumeroContato(numero, null, 2, null)))

    private val carlos = celular("k-carlos", "Carlos Mendes", "(34) 99321-4455")
    private val diego = celular("k-diego", "Diego Costa", "(34) 99811-3030")
    private val contatoThiago = celular("k-thiago", "Thiago", "(34) 90000-1111")
    private lateinit var agenda: AgendaFalsa

    @Before
    fun preparaAgenda() {
        agenda = AgendaFalsa(LeituraContatos.Lidos(listOf(carlos, diego, contatoThiago), truncado = false))
        fonteDeContatos = agenda
    }

    private fun darPermissao() = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_CONTACTS)

    private fun seletor(rotulo: String, nome: String): SemanticsNode {
        val descricao = "$rotulo, $nome"
        return allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d == descricao } }
            ?: error("nenhum seletor '$descricao'; tem: ${descriptions()}")
    }

    private fun marcar(rotulo: String, nome: String) = tocar(seletor(rotulo, nome), "$rotulo $nome")

    private fun abrirListaDeContatos() {
        darPermissao()
        semearElenco()
        abrirTela()
        clicar("Trazer dos contatos")
        esperar("a lista dos contatos abriu") { texts().contains("Contatos do celular") && texts().contains("Carlos Mendes") }
    }

    private fun salvarCarlos() {
        marcar("Cliente", "Carlos Mendes")
        clicar("Salvar escolhas")
        esperar("o resultado apareceu") { texts().contains("Ver clientes") }
    }

    // ---- 07 a 08: a permissão ------------------------------------------------------------------------------------------

    @Test
    fun `with the permission the link opens the list and the contacts are read only then`() {
        darPermissao()
        semearElenco()
        abrirTela()
        assertEquals("abrir Clientes não lê os contatos", 0, agenda.leituras.get())

        clicar("Trazer dos contatos")
        esperar("a lista abriu") { texts().contains("Contatos do celular") }

        mostra("Contatos do celular", "Carlos Mendes", "Diego Costa", "Salvar escolhas")
        assertEquals(1, agenda.leituras.get())
    }

    @Test
    fun `without the permission the explanation comes first and nothing is read`() {
        semearElenco()
        abrirTela()

        clicar("Trazer dos contatos")

        mostra(ContatosTextos.TRAZER_TITULO, "Continuar", "Agora não")
        naoMostra("Carlos Mendes", "Salvar escolhas")
        assertEquals("sem permissão nada é lido", 0, agenda.leituras.get())
        assertNull("o Android só pergunta no toque em Continuar", shadowOf(activity).lastRequestedPermission)

        clicar("Agora não")
        naoMostra(ContatosTextos.TRAZER_TITULO, "Continuar")
        mostra("Clientes", "Trazer dos contatos")
        assertEquals(0, agenda.leituras.get())
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test
    fun `bloquear dos contatos asks with the blocking wording`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")

        clicar("Bloquear dos contatos")

        mostra(ContatosTextos.BLOQUEAR_TITULO, "Continuar")
        naoMostra(ContatosTextos.TRAZER_TITULO)
        assertEquals(0, agenda.leituras.get())
    }

    @Test
    fun `the empty screen offers trazer dos contatos too`() {
        darPermissao()
        abrirTela()
        mostra("Nenhum cliente ainda")

        clicar("Trazer dos contatos")

        esperar("a lista abriu") { texts().contains("Contatos do celular") }
        mostra("Carlos Mendes")
    }

    // ---- 09 a 10: salvar e o resultado --------------------------------------------------------------------------------

    @Test
    fun `saving a chosen contact shows the result and Ver clientes goes back to the list with the new client`() {
        abrirListaDeContatos()

        salvarCarlos()

        mostra("Pronto", "1 cliente novo.", "Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO)
        val novo = clientesDoBanco().single { it.name == "Carlos Mendes" }
        assertEquals("(34) 99321-4455", novo.phone)
        assertTrue("o robô não pergunta o nome de quem veio dos contatos", novo.nameConfirmed)
        val origem = decodeOrigem(novo.source) as OrigemCliente.Contatos
        assertEquals("a chave do contato vai junto: é por ela que o nome novo é aprendido", preBlockId("k-carlos"), origem.chaveHash)

        clicar("Ver clientes")
        naoMostra("Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO)
        dados = lerDados() // o aplicativo relê o banco sozinho depois de gravar
        esperar("a lista mostra o cliente novo") { textosUnmerged().contains("Carlos Mendes") }
        mostra("Clientes", "Trazer dos contatos")
    }

    @Test
    fun `saving a block of a contact with a pedido do barbeiro takes the alert off the phone`() {
        darPermissao()
        semearElenco()
        // O robô avisou o dono por este Thiago: o aviso e a janela de 30 minutos ficam guardados até o dono devolver ou bloquear.
        val throttle = BarberRequestThrottle(RuntimeEnvironment.getApplication())
        throttle.record(thiago.conversationId, 1_000L)
        assertFalse(throttle.allows(thiago.conversationId, 1_000L))
        abrirTela()
        clicar("Trazer dos contatos")
        esperar("a lista abriu") { texts().contains("Thiago") }

        marcar("Bloquear", "Thiago")
        clicar("Salvar escolhas")
        esperar("o resultado apareceu") { texts().contains("Ver clientes") }

        assertTrue(binding(thiago.conversationId)!!.blocked)
        assertTrue("o aviso do celular saiu pelo mesmo caminho da tela Clientes (alerts.ownerReturned)", throttle.allows(thiago.conversationId, 1_000L))
    }

    @Test
    fun `the receipt survives rotation and Desfazer still works after it`() {
        abrirListaDeContatos()
        salvarCarlos()

        recriar()

        mostra("Pronto", "1 cliente novo.", "Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO)
        clicar(ContatosTextos.DESFAZER_IMPORTACAO)
        esperar("a pergunta do desfazer apareceu") { texts().contains(ContatosTextos.DESFAZER_TITULO) }
        clicar(ContatosTextos.DESFAZER)
        esperar("o desfazer valeu") { clientesDoBanco().none { it.name == "Carlos Mendes" } }
        esperar("a tela mostra o desfeito") { texts().contains(ContatosTextos.DESFEITO_TITULO) }
    }

    @Test
    fun `a rotation while saving neither cancels the save nor loses its result`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        val portao = CompletableDeferred<Unit>()
        agenda.portao = portao
        clicar("Salvar escolhas")
        esperar("a gravação chegou à agenda") { agenda.leituras.get() >= 2 }
        assertTrue("nada foi gravado enquanto a agenda não responde", clientesDoBanco().none { it.name == "Carlos Mendes" })

        recriar()
        portao.complete(Unit)

        esperar("o resultado apareceu depois de girar") { texts().contains("Ver clientes") }
        assertEquals("a gravação rodou uma vez só", 1, clientesDoBanco().count { it.name == "Carlos Mendes" })
        mostra("1 cliente novo.")
    }

    @Test
    fun `leaving the screen ends the undo and coming back shows the list`() {
        abrirListaDeContatos()
        salvarCarlos()

        telaVisivel = false
        settle()
        telaVisivel = true
        settle()

        naoMostra("Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO)
        mostra("Clientes")
        assertNotNull("o que foi gravado continua", clientesDoBanco().singleOrNull { it.name == "Carlos Mendes" })
    }

    @Test
    fun `a failing save keeps the choices and offers to try again`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        // O banco recusa a gravação do cliente: nada pode ficar pela metade.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER recusa_cliente BEFORE INSERT ON clients WHEN NEW.name = 'Carlos Mendes' BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )

        clicar("Salvar escolhas")
        esperar("o aviso de falha apareceu") { texts().contains(ContatosTextos.SALVAR_FALHOU_TITULO) }

        mostra(ContatosTextos.SALVAR_FALHOU_TEXTO, "Tentar de novo", "Salvar escolhas")
        assertTrue(clientesDoBanco().none { it.name == "Carlos Mendes" })
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER recusa_cliente")
        clicar("Tentar de novo")
        esperar("o resultado apareceu") { texts().contains("Ver clientes") }
        assertEquals(1, clientesDoBanco().count { it.name == "Carlos Mendes" })
    }

    /** O caminho dos contatos da Activity (o mesmo que a tela usa): só para esperar a gravação acabar, sem depender do relógio. */
    private fun fluxoDaTela() = ViewModelProvider(activity)[ContatosFluxo::class.java]

    @Test
    fun `leaving the screen while saving keeps what was saved but brings back no result and no undo`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        val portao = CompletableDeferred<Unit>()
        agenda.portao = portao
        clicar("Salvar escolhas")
        esperar("a gravação chegou à agenda") { agenda.leituras.get() >= 2 }
        assertTrue(fluxoDaTela().salvando)

        // A dona toca numa notificação e a tela Clientes sai de cena no meio da gravação.
        telaVisivel = false
        settle()
        portao.complete(Unit)
        esperar("a gravação terminou") { !fluxoDaTela().salvando }
        telaVisivel = true
        settle()

        naoMostra("Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO, "Contatos do celular", "Salvar escolhas")
        mostra("Clientes")
        assertEquals("o que foi gravado FICA gravado", 1, clientesDoBanco().count { it.name == "Carlos Mendes" })
        assertNull("sem recibo: o Desfazer não sobrevive à saída", fluxoDaTela().recibo)

        // E o caminho abre de novo normalmente, sem herdar nada.
        clicar("Trazer dos contatos")
        esperar("a lista abriu de novo") { texts().contains("Contatos do celular") }
        naoMostra("Ver clientes")
    }

    @Test
    fun `a restore or erase finishing while the result is open closes the result and the undo`() {
        abrirListaDeContatos()
        salvarCarlos()
        mostra("Ver clientes", ContatosTextos.DESFAZER_IMPORTACAO)

        // O fim de "restaurar cópia" ou "apagar dados": o recibo é de um banco que já não existe.
        DataMaintenanceLock.notifyMaintenanceReset()
        esperar("o resultado fechou") { !texts().contains("Ver clientes") }

        naoMostra(ContatosTextos.DESFAZER_IMPORTACAO, "Contatos do celular")
        mostra("Clientes")
        assertNull(fluxoDaTela().recibo)
    }

    @Test
    fun `a restore finishing while saving writes nothing and shows neither result nor failure`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        val portao = CompletableDeferred<Unit>()
        agenda.portao = portao
        clicar("Salvar escolhas")
        esperar("a gravação chegou à agenda") { agenda.leituras.get() >= 2 }

        DataMaintenanceLock.notifyMaintenanceReset()
        portao.complete(Unit)
        esperar("a gravação terminou") { !fluxoDaTela().salvando }
        settle()

        assertTrue("nada foi gravado: as escolhas eram do banco de antes", clientesDoBanco().none { it.name == "Carlos Mendes" })
        naoMostra("Ver clientes", ContatosTextos.SALVAR_FALHOU_TITULO, "Contatos do celular", "Salvar escolhas")
        mostra("Clientes")
    }

    @Test
    fun `rotation in Clientes passes messagingBindingsLoaded so marcar os N waits for bindings without flashing zero`() {
        val contatoBruno = celular("k-bruno", "Bruno Lima", "(34) 99702-3344")
        agenda.leitura = LeituraContatos.Lidos(listOf(contatoBruno, contatoThiago, carlos), truncado = false)
        abrirListaDeContatos()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 2 como cliente")
        mostra("Marcar os 2 como cliente?")

        // Simula rotação com contatos prontos antes de AppData.messagingBindingsLoaded virar true.
        dados = lerDados(carregado = false).copy(messagingBindings = emptyList())
        girar()
        esperar("os contatos foram relidos após girar") { agenda.leituras.get() >= 2 }
        settle()
        naoMostra("Marcar os 0 como cliente?", "Marcar os 2 como cliente?")

        // Os vínculos chegam antes dos clientes: a conta ainda incluiria quem já é cliente, então continua esperando.
        dados = lerDados(carregado = true).copy(clients = emptyList(), clientsLoaded = false)
        settle()
        assertTrue("sem os clientes não há pergunta: ${texts()}", texts().none { it.startsWith("Marcar os ") && it.endsWith("?") })

        dados = lerDados(carregado = true)
        settle()
        mostra("Marcar os 2 como cliente?")
        naoMostra("Marcar os 0 como cliente?")
    }

    /** O Android matou o app com a lista aberta: o que a tela salvou volta, o [ContatosFluxo] (ViewModel) não. */
    @Test
    fun `after the system kills the app the next opening starts without the old choices`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        clicarFiltro("Escolhidos")
        mostra("1 cliente")

        activity.viewModelStore.clear()
        recriar()
        naoMostra("Salvar escolhas")

        clicarFiltro("Bloqueados")
        clicar("Bloquear dos contatos")
        esperar("a lista abriu de novo") { texts().contains("Carlos Mendes") }
        mostra("Nada escolhido ainda", "Diego Costa")
        naoMostra("1 cliente")
    }

    /** Girar na tela "Sem acesso aos contatos" não volta à explicação: o app lembra que acabou de ouvir um não. */
    @Test
    fun `turning after a denial keeps tentar de novo on screen`() {
        semearElenco()
        abrirTela()
        clicar("Trazer dos contatos")
        clicar("Continuar")
        val pedido = checkNotNull(shadowOf(activity).lastRequestedPermission) { "o Android foi perguntado" }
        activity.onRequestPermissionsResult(pedido.requestCode, pedido.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        settle()
        mostra(ContatosTextos.NEGOU_TITULO, ContatosTextos.TENTAR_DE_NOVO)

        recriar()

        mostra(ContatosTextos.NEGOU_TITULO, ContatosTextos.TENTAR_DE_NOVO)
        naoMostra(ContatosTextos.TRAZER_TITULO)
    }

    private fun voltarAoApp() {
        val ciclo = activity.lifecycle as LifecycleRegistry
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        settle()
    }

    @Test
    fun `revoking permission while saving preserves marks and resumes saving after permission is granted again`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_CONTACTS)
        agenda.leitura = LeituraContatos.SemPermissao

        clicar("Salvar escolhas")
        esperar("a tela de permissão voltou") { fluxoDaTela().etapa == EtapaContatos.PERMISSAO }

        assertEquals(mapOf("k-carlos" to MarcaContato(TipoEscolha.CLIENTE)), fluxoDaTela().marcasDaLista)
        darPermissao()
        agenda.leitura = LeituraContatos.Lidos(listOf(carlos, diego, contatoThiago), truncado = false)
        voltarAoApp()
        esperar("a lista voltou com a escolha preservada") {
            fluxoDaTela().etapa == EtapaContatos.LISTA && texts().contains("Carlos Mendes") && texts().contains("1 cliente")
        }

        clicar("Salvar escolhas")
        esperar("o resultado apareceu") { texts().contains("Ver clientes") }
        assertEquals(1, clientesDoBanco().count { it.name == "Carlos Mendes" })
        assertTrue(fluxoDaTela().marcasDaLista.isEmpty())
    }

    @Test
    fun `canceling on permission screen after SemPermissao discards preserved marks`() {
        abrirListaDeContatos()
        marcar("Cliente", "Carlos Mendes")
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_CONTACTS)
        agenda.leitura = LeituraContatos.SemPermissao

        clicar("Salvar escolhas")
        esperar("a tela de permissão apareceu") { fluxoDaTela().etapa == EtapaContatos.PERMISSAO && texts().contains("Agora não") }
        assertEquals(1, fluxoDaTela().marcasDaLista.size)

        clicar("Agora não")
        assertEquals(EtapaContatos.FECHADO, fluxoDaTela().etapa)
        assertTrue(fluxoDaTela().marcasDaLista.isEmpty())
    }

    @Test
    fun `lista dialogo reloads on ON_RESUME only when showing SemPermissao and preserves marks`() {
        darPermissao()
        agenda.leitura = LeituraContatos.SemPermissao
        semearElenco()
        abrirTela()
        clicar("Trazer dos contatos")
        esperar("a lista mostrou sem acesso") { texts().contains(ContatosTextos.SEM_ACESSO_TITULO) }
        assertEquals(1, agenda.leituras.get())

        fluxoDaTela().atualizarMarcas(mapOf("k-carlos" to MarcaContato(TipoEscolha.CLIENTE)))
        agenda.leitura = LeituraContatos.Lidos(listOf(carlos, diego, contatoThiago), truncado = false)
        voltarAoApp()
        esperar("ON_RESUME releu a lista sem perder marcas") { texts().contains("Carlos Mendes") && texts().contains("1 cliente") }
        assertEquals(2, agenda.leituras.get())

        voltarAoApp()
        assertEquals("com lista lida ON_RESUME não relê", 2, agenda.leituras.get())
    }

    @Test
    fun `process death on BLOQUEAR explanation preserves caminho and opens list on ON_RESUME after granting permission`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")
        clicar("Bloquear dos contatos")
        mostra(ContatosTextos.BLOQUEAR_TITULO, "Continuar")
        naoMostra(ContatosTextos.TRAZER_TITULO)
        val aberturaAntes = fluxoDaTela().abertura
        assertEquals(EtapaContatos.PERMISSAO, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)

        // Simula morte do processo: o ViewModel morre, mas o SavedStateHandle preserva PERMISSAO/caminho/abertura.
        activity.viewModelStore.clear()
        recriar()
        assertEquals(EtapaContatos.PERMISSAO, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)
        assertEquals(aberturaAntes, fluxoDaTela().abertura)
        mostra(ContatosTextos.BLOQUEAR_TITULO, "Continuar")
        naoMostra(ContatosTextos.TRAZER_TITULO, "Contatos do celular")
        assertEquals("sem permissão nada é lido", 0, agenda.leituras.get())

        darPermissao()
        voltarAoApp()
        esperar("a lista abriu automaticamente após conceder a permissão") {
            texts().contains("Contatos do celular") && texts().contains("Carlos Mendes")
        }
        assertEquals(EtapaContatos.LISTA, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)
        assertEquals(aberturaAntes, fluxoDaTela().abertura)
        mostra("Contatos do celular", "Carlos Mendes")
    }

    @Test
    fun `process death after NEGOU_DE_VEZ preserves caminho and opens list automatically on ON_RESUME`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")
        clicar("Bloquear dos contatos")
        mostra(ContatosTextos.BLOQUEAR_TITULO, "Continuar")

        // Duas negativas sem sinal (shouldShowRequestPermissionRationale = false) levam a NEGOU_DE_VEZ e gravam pediuAntes.
        clicar("Continuar")
        val primeiroPedido = checkNotNull(shadowOf(activity).lastRequestedPermission) { "o Android foi perguntado na 1a vez" }
        activity.onRequestPermissionsResult(primeiroPedido.requestCode, primeiroPedido.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        settle()
        mostra(ContatosTextos.NEGOU_TITULO, ContatosTextos.TENTAR_DE_NOVO)

        clicar(ContatosTextos.TENTAR_DE_NOVO)
        val segundoPedido = checkNotNull(shadowOf(activity).lastRequestedPermission) { "o Android foi perguntado na 2a vez" }
        activity.onRequestPermissionsResult(segundoPedido.requestCode, segundoPedido.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        settle()
        mostra(ContatosTextos.DE_VEZ_TITULO, ContatosTextos.ABRIR_CONFIGURACOES)
        val aberturaAntes = fluxoDaTela().abertura
        assertEquals(EtapaContatos.PERMISSAO, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)

        // Simula morte do processo: o ViewModel morre, mas o SavedStateHandle preserva PERMISSAO/caminho/abertura.
        activity.viewModelStore.clear()
        recriar()
        assertEquals(EtapaContatos.PERMISSAO, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)
        assertEquals(aberturaAntes, fluxoDaTela().abertura)
        mostra(ContatosTextos.DE_VEZ_TITULO, ContatosTextos.ABRIR_CONFIGURACOES)
        naoMostra("Contatos do celular")
        assertEquals("sem permissão nada é lido", 0, agenda.leituras.get())

        darPermissao()
        voltarAoApp()
        esperar("a lista abriu automaticamente após conceder a permissão") {
            texts().contains("Contatos do celular") && texts().contains("Carlos Mendes")
        }
        assertEquals(EtapaContatos.LISTA, fluxoDaTela().etapa)
        assertEquals(ContatosCaminho.BLOQUEAR, fluxoDaTela().caminho)
        assertEquals(aberturaAntes, fluxoDaTela().abertura)
        mostra("Contatos do celular", "Carlos Mendes")
    }
}
