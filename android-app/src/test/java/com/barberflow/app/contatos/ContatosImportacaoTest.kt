package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.coroutines.CoroutineContext

/**
 * Salvar as escolhas da lista "Contatos do celular" e desfazer (T13). Elenco inventado do desenho (mudancas.md): nada aqui é
 * gente de verdade, nem os telefones. O banco é o Room de verdade, em memória; a agenda do celular é uma fonte de mentira.
 *
 * As escolhas entram como a TELA as monta (`escolhasValidas` + os "pelo WhatsApp"), de modo que o teste do estado velho é
 * simples: monta as escolhas, muda o banco (ou a agenda), e só então grava.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosImportacaoTest {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private val avisos = mutableListOf<String>()
    private var sequencia = 0

    private val agora = 1_000_000L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        fonte = FonteFalsa(lidos(emptyList()))
        importacao = novaImportacao()
    }

    @After fun tearDown() = db.close()

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    /** Fonte de mentira: devolve a leitura combinada, conta as chamadas e pode segurar a resposta num portão. */
    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        var chamadas = 0
        var entrou = CompletableDeferred<Unit>()
        var portao: CompletableDeferred<Unit>? = null

        /** O que acontece enquanto a agenda é lida (depois do toque em Salvar, antes da escrita). */
        var aoLer: (() -> Unit)? = null
        override suspend fun ler(): LeituraContatos {
            chamadas++
            entrou.complete(Unit)
            aoLer?.invoke()
            portao?.await()
            return leitura
        }
    }

    private fun novaImportacao() = ContatosImportacao(
        db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" }, onLeftWaiting = { avisos += it },
    )

    private fun lidos(contatos: List<ContatoCelular>, truncado: Boolean = false) = LeituraContatos.Lidos(contatos, truncado)

    private fun num(texto: String, tipo: Int = Phone.TYPE_MOBILE) = NumeroContato(texto, null, tipo, null)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { num(it) })

    private fun cliente(id: String, nome: String, telefone: String, source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id, nome, telefone, source, confirmado)

    private fun conversa(id: String, rotulo: String, clientId: String? = null, bloqueada: Boolean = false, pausada: Boolean = false) =
        MessagingBindingEntity(
            conversationId = id, displayLabel = rotulo, clientId = clientId, paused = pausada || bloqueada, lastSeenAt = 5_000L,
            automationSince = 7L, blocked = bloqueada,
        )

    private fun marcador(id: String, rotulo: String) = MessagingBindingEntity(
        conversationId = id, displayLabel = rotulo, clientId = null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L,
    )

    private fun sessao(conversationId: String, clientId: String) =
        ConversationSessionEntity(conversationId, clientId, "SERVICE", null, null, null, null, false, 7L, "k")

    private fun horario(id: String, clientId: String) = AppointmentEntity(id, clientId, "barber", "cut", 2_000_000L, 2_000_000L + 1_800_000L, "CONFIRMED")

    private fun cliqueCliente(c: ContatoCelular, indice: Int = 0) = c to MarcaContato(TipoEscolha.CLIENTE, indice)
    private fun cliqueBloquear(c: ContatoCelular) = c to MarcaContato(TipoEscolha.BLOQUEAR)

    /** O que a tela entrega ao salvar: as escolhas válidas de agora e todos os "pelo WhatsApp" da leitura. */
    private fun daTela(contatos: List<ContatoCelular>, vararg marcas: Pair<ContatoCelular, MarcaContato>): ContatosEscolhas = runBlocking {
        val lista = reconhecerContatos(contatos, clientes.allClients(), clientes.allMessagingBindings())
        ContatosEscolhas(
            escolhas = escolhasValidas(lista, marcas.associate { it.first.chave to it.second }),
            completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }

    /** Põe a agenda de agora (o que a leitura da hora de gravar vai achar) e grava. */
    private fun gravar(escolhas: ContatosEscolhas, agenda: List<ContatoCelular>? = null): ResultadoGravacao = runBlocking {
        if (agenda != null) fonte.leitura = lidos(agenda)
        importacao.gravar(escolhas)
    }

    private fun recibo(r: ResultadoGravacao): ReciboImportacao = (r as ResultadoGravacao.Gravado).recibo

    /** Segura o que mandam rodar até [soltar]: a Activity some (giro) com o Desfazer já pedido. */
    private class FilaPresa : CoroutineDispatcher() {
        private val fila = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { fila += block }
        fun soltar() { while (true) (fila.poll() ?: return).run() }
    }

    @Test fun `an undo already confirmed ends and is told to the receipt even when the screen that asked for it is gone`() {
        val carlos = contato("k-carlos", "Carlos Mendes", "(34) 99321-4455")
        val r = recibo(gravar(daTela(listOf(carlos), cliqueCliente(carlos)), listOf(carlos)))
        runBlocking { desfazerComATelaIndoEmbora(r) }
    }

    private suspend fun desfazerComATelaIndoEmbora(r: ReciboImportacao) = coroutineScope {
        assertEquals(1, clientes.allClients().size)

        val io = FilaPresa()
        val outra = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "x" }, onLeftWaiting = {}, io = io)
        val tela = launch(start = CoroutineStart.UNDISPATCHED) { outra.desfazer(r) }
        tela.cancel()
        withTimeout(20_000) {
            while (r.desfeito == null) {
                io.soltar()
                delay(5)
            }
        }
        tela.join()

        assertEquals(listOf("Carlos Mendes"), r.desfeito?.efeito?.saem)
        assertEquals("o cliente trazido saiu do banco", 0, clientes.allClients().size)
    }

    private fun desfazer(recibo: ReciboImportacao): EfeitoDesfazer =
        (runBlocking { importacao.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito

    private fun clientePorNome(nome: String): ClientEntity? = runBlocking { clientes.allClients().singleOrNull { it.name == nome } }

    private fun origemDe(c: ClientEntity): OrigemCliente.Contatos = decodeOrigem(c.source) as OrigemCliente.Contatos

    private fun pulados(r: ReciboImportacao) = r.linhas.filterIsInstance<LinhaImportacao.Pulado>()

    // O elenco do desenho 10. O Gustavo já é cliente do robô (sem telefone), o Gelo já conversou e a Mãe nunca escreveu.
    private val carlos = contato("k-carlos", "Carlos Mendes", "(34) 99321-4455")
    private val diego = contato("k-diego", "Diego Costa", "(34) 99811-2020")
    private val gustavo = contato("k-gustavo", "Gustavo Reis", "(34) 99402-1177")
    private val gelo = contato("k-gelo", "Distribuidora Gelo", "(34) 3232-1100")
    private val mae = contato("k-mae", "Mãe", "(34) 99700-0001")
    private val elenco = listOf(carlos, diego, gelo, gustavo, mae)

    private fun semearElenco() = runBlocking {
        dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
        dao.saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
        dao.saveConversation(sessao("wa:gustavo", "c-gustavo"))
        // O Gelo é um cliente do dono com conversa ativa, aberta no passo SERVICE.
        dao.saveClient(cliente("c-gelo", "Gelo do Zé", "(34) 3000-0000"))
        dao.saveMessagingBinding(conversa("wa:gelo", "Distribuidora Gelo", "c-gelo", pausada = false))
        dao.saveConversation(sessao("wa:gelo", "c-gelo"))
        fonte.leitura = lidos(elenco)
    }

    private fun importarElenco(): ReciboImportacao {
        semearElenco()
        return recibo(
            gravar(daTela(elenco, cliqueCliente(carlos), cliqueCliente(diego), cliqueBloquear(gelo), cliqueBloquear(mae))),
        )
    }

    // ------------------------------------------------------------------ o caso do desenho

    @Test
    fun `elenco import gives 2 new 1 completed 2 blocked`() {
        val recibo = importarElenco()

        assertEquals(2, recibo.clientesNovos)
        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(2, recibo.bloqueados)
        assertEquals(0, recibo.pulados)
        // A ordem do desenho 10: clientes novos, telefone completado, bloqueados.
        assertEquals(listOf("Carlos Mendes", "Diego Costa", "Gustavo Reis", "Distribuidora Gelo", "Mãe"), recibo.linhas.map { it.nome })

        val c = requireNotNull(clientePorNome("Carlos Mendes"))
        assertEquals("(34) 99321-4455", c.phone)
        assertTrue("o cliente dos contatos já tem o nome confirmado: o robô não pergunta de novo", c.nameConfirmed)
        val origem = origemDe(c)
        assertEquals("o nome que o WhatsApp mostra fica pendente (nome único)", "Carlos Mendes", origem.nomeNoWhatsApp)
        assertEquals("a chave do contato vai junto: é só por ela que a T14 o acha", preBlockId("k-carlos"), origem.chaveHash)
        assertNotNull(clientePorNome("Diego Costa"))

        // O Gelo já tinha conversa: a conversa de verdade é que fica bloqueada, e não nasce marcador.
        val geloBloqueado = requireNotNull(runBlocking { dao.messagingBinding("wa:gelo") })
        assertTrue(geloBloqueado.blocked)
        assertNull(runBlocking { dao.messagingBinding(preBlockId("k-gelo")) })
        // A Mãe nunca escreveu: nasce o marcador "bloquear antes de escrever" (semente = a chave do contato).
        val marcadorMae = requireNotNull(runBlocking { dao.messagingBinding(preBlockId("k-mae")) })
        assertTrue(isContactPreBlock(marcadorMae))
        assertEquals("Mãe", marcadorMae.displayLabel)
        assertNull(marcadorMae.clientId)
        // O aviso do celular de quem foi bloqueado sai DEPOIS de gravar.
        assertEquals(listOf("wa:gelo"), avisos)
    }

    @Test
    fun `gustavo keeps his conversation and only gets the phone`() {
        semearElenco()
        val antesGustavo = runBlocking { dao.client("c-gustavo") }!!
        val antesConversa = runBlocking { dao.messagingBinding("wa:gustavo") }
        val antesSessao = runBlocking { dao.conversation("wa:gustavo") }
        val totalAntes = runBlocking { clientes.allClients().size }

        val recibo = recibo(gravar(daTela(elenco)))

        val gustavoDepois = runBlocking { dao.client("c-gustavo") }!!
        assertEquals("só o telefone muda", antesGustavo.copy(phone = "(34) 99402-1177"), gustavoDepois)
        assertEquals("continua cadastrado pelo robô", "whatsapp", gustavoDepois.source)
        assertEquals(antesConversa, runBlocking { dao.messagingBinding("wa:gustavo") })
        assertEquals(antesSessao, runBlocking { dao.conversation("wa:gustavo") })
        assertEquals("não cria outro cliente para ele", totalAntes, runBlocking { clientes.allClients().size })
        assertEquals(
            listOf(LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177")),
            recibo.linhas,
        )
    }

    /** Quem só mandou a primeira mensagem: cadastro provisório do robô, "não é cliente" na tela Clientes. */
    private fun semearJoaoProvisorio() = runBlocking {
        dao.saveClient(cliente("c-prov", "João", "", source = "whatsapp", confirmado = false))
        dao.saveMessagingBinding(conversa("wa:joao", "João", "c-prov"))
        dao.saveConversation(sessao("wa:joao", "c-prov"))
    }

    private val joao = contato("k-joao", "João", "(34) 99000-1111")

    @Test
    fun `saving someone else never writes the phone of a provisional client`() {
        semearJoaoProvisorio()
        val agenda = listOf(joao, carlos)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(carlos)), agenda))

        assertEquals(listOf("Carlos Mendes"), recibo.linhas.map { it.nome })
        assertEquals("ninguém escolheu o João: nada dele muda", "", runBlocking { dao.client("c-prov") }!!.phone)
        assertNotNull(runBlocking { dao.conversation("wa:joao") })
    }

    @Test
    fun `choosing cliente for a provisional client confirms that same client and touches nothing else`() {
        semearJoaoProvisorio()
        val pedido = sessao("wa:joao", "c-prov").copy(step = "HUMAN")
        runBlocking {
            dao.insertAppointment(horario("h-prov", "c-prov"))
            dao.saveConversation(pedido)
        }
        val conversaAntes = runBlocking { dao.messagingBinding("wa:joao") }

        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))

        assertEquals(1, recibo.clientesNovos)
        val unico = runBlocking { clientes.allClients() }.single()
        assertEquals("o mesmo cadastro, nunca um segundo João", "c-prov", unico.id)
        assertEquals("João", unico.name)
        assertEquals("(34) 99000-1111", unico.phone)
        assertTrue("a dona o escolheu: o robô não pergunta o nome", unico.nameConfirmed)
        assertEquals("o horário continua dele", 1, runBlocking { clientes.appointmentRowCount("c-prov") })
        assertEquals("quem pediu o barbeiro continua esperando", pedido, runBlocking { dao.conversation("wa:joao") })
        assertEquals(conversaAntes, runBlocking { dao.messagingBinding("wa:joao") })
    }

    /** A mesma pessoa salva duas vezes nos contatos, com o mesmo número: só "João" é o nome de quem escreveu. */
    private val amigoJoao = contato("k-amigo", "Amigo João", "(34) 99000-1111")

    @Test
    fun `the same person saved twice stays in the provisional client in either list order and undo gives it back`() {
        for (agenda in listOf(listOf(amigoJoao, joao), listOf(joao, amigoJoao))) {
            val ordem = agenda.joinToString { it.nome }
            semearJoaoProvisorio()
            runBlocking { dao.insertAppointment(horario("h-prov", "c-prov")) }
            val antes = runBlocking { dao.client("c-prov") }

            val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao), cliqueCliente(joao)), agenda))

            val unico = runBlocking { clientes.allClients() }.singleOrNull()
            assertEquals("um cadastro só, o que tem a conversa e o horário ($ordem)", "c-prov", unico?.id)
            assertTrue(ordem, unico!!.nameConfirmed)
            assertEquals(ordem, "(34) 99000-1111", unico.phone)
            assertEquals(ordem, 1, runBlocking { clientes.appointmentRowCount("c-prov") })
            assertEquals(ordem, "c-prov", runBlocking { dao.messagingBinding("wa:joao") }!!.clientId)
            assertEquals(ordem, listOf("Amigo João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })

            assertEquals(ordem, listOf("João"), desfazer(recibo).deixamDeSerCliente)
            assertEquals("o provisório volta e não sobra cadastro ($ordem)", listOf(antes), runBlocking { clientes.allClients() })
            db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
        }
    }

    @Test
    fun `choosing only the other contact of the same person confirms the provisional client and undo gives it back`() {
        semearJoaoProvisorio()
        runBlocking { dao.insertAppointment(horario("h-prov", "c-prov")) }
        val antes = runBlocking { dao.client("c-prov") }
        val conversaAntes = runBlocking { dao.messagingBinding("wa:joao") }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))

        val unico = runBlocking { clientes.allClients() }.singleOrNull()
        assertEquals("nunca um segundo cadastro da mesma pessoa", "c-prov", unico?.id)
        assertEquals("o nome que a dona escolheu", "Amigo João", unico!!.name)
        assertEquals("(34) 99000-1111", unico.phone)
        assertTrue(unico.nameConfirmed)
        assertEquals(1, runBlocking { clientes.appointmentRowCount("c-prov") })
        assertEquals(conversaAntes, runBlocking { dao.messagingBinding("wa:joao") })
        assertEquals(
            "a tela não diz que ele ainda não escreveu",
            listOf(LinhaImportacao.ClienteNovo("Amigo João", "c-prov", ConversaDoNovo.LIGADA)), recibo.linhas,
        )

        assertEquals(listOf("Amigo João"), desfazer(recibo).deixamDeSerCliente)
        assertEquals(listOf(antes), runBlocking { clientes.allClients() })
    }

    @Test
    fun `two provisional clients with the number of the chosen contact are a doubt and none is confirmed`() {
        semearJoaoProvisorio()
        runBlocking {
            dao.saveClient(cliente("c-prov2", "Joãozinho", "", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa("wa:joaozinho", "Joãozinho", "c-prov2"))
        }
        val agenda = listOf(amigoJoao, joao, contato("k-joaozinho", "Joãozinho", "(34) 99000-1111"))

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(false, runBlocking { dao.client("c-prov") }!!.nameConfirmed)
        assertEquals(false, runBlocking { dao.client("c-prov2") }!!.nameConfirmed)
    }

    @Test
    fun `choosing only the other contact never confirms a provisional client whose conversation is blocked`() {
        semearJoaoProvisorio()
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João", "c-prov", bloqueada = true)) }
        val antes = runBlocking { dao.client("c-prov") }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals("quem está bloqueado continua como estava", antes, runBlocking { dao.client("c-prov") })
    }

    @Test
    fun `a shared number never gives the provisional client to another person when his contact has two numbers`() {
        semearJoaoProvisorio()
        runBlocking { dao.insertAppointment(horario("h-prov", "c-prov")) }
        val antes = runBlocking { dao.client("c-prov") }
        val joaoComFixo = contato("k-joao", "João", "(34) 99000-1111", "(34) 3232-5000")
        val maeDoJoao = contato("k-mae-joao", "Mãe do João", "(34) 3232-5000")
        val agenda = listOf(joaoComFixo, maeDoJoao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(maeDoJoao)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals("nada do João muda", antes, runBlocking { dao.client("c-prov") })
        assertEquals("o horário continua do João", 1, runBlocking { clientes.appointmentRowCount("c-prov") })
        assertEquals("(34) 3232-5000", clientePorNome("Mãe do João")!!.phone)
    }

    @Test
    fun `choosing only the other contact never confirms a provisional client with a block marker`() {
        semearJoaoProvisorio()
        runBlocking { dao.saveMessagingBinding(conversa(preBlockId("cliente:antigo"), "João", bloqueada = true).copy(lastSeenAt = 0L)) }
        val antes = runBlocking { dao.client("c-prov") }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(antes, runBlocking { dao.client("c-prov") })
    }

    @Test
    fun `the contact of the provisional client is already a client in the next import`() {
        semearJoaoProvisorio()
        val agenda = listOf(amigoJoao, joao)
        val primeira = daTela(agenda, cliqueCliente(joao))
        gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda)

        assertTrue("a lista nova nem oferece o João", daTela(agenda, cliqueCliente(joao)).escolhas.isEmpty())
        val recibo = recibo(gravar(primeira, agenda))

        assertEquals("nem com a escolha feita na lista velha", listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
        assertEquals("c-prov", runBlocking { clientes.allClients() }.single().id)
    }

    @Test
    fun `cliente on one contact wins over bloquear on the contact that has the provisional client`() {
        semearJoaoProvisorio()
        val agenda = listOf(joao, amigoJoao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(joao), cliqueCliente(amigoJoao)), agenda))

        assertEquals(listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
        val unico = runBlocking { clientes.allClients() }.single()
        assertEquals("c-prov", unico.id)
        assertTrue(unico.nameConfirmed)
        assertEquals(false, runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
    }

    /** O João já conversou, mas a conversa dele não tem cliente (a dona a separou, ou escreveu primeiro). */
    private fun conferirConversaSemCliente(agenda: List<ContatoCelular>) {
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João")) }

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao), cliqueCliente(joao)), agenda))

        val unico = runBlocking { clientes.allClients() }.single()
        assertEquals("quem fica é o contato que tem a conversa", "João", unico.name)
        assertEquals(unico.id, runBlocking { dao.messagingBinding("wa:joao") }!!.clientId)
        assertEquals(listOf("Amigo João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
    }

    @Test
    fun `the contact with a conversation wins over the same person without one when it comes last`() =
        conferirConversaSemCliente(listOf(amigoJoao, joao))

    @Test
    fun `the contact with a conversation wins over the same person without one when it comes first`() =
        conferirConversaSemCliente(listOf(joao, amigoJoao))

    @Test
    fun `a provisional client skipped for a bad phone does not stop the other contact of the same person`() {
        semearJoaoProvisorio()
        val joaoCurto = contato("k-joao", "João", "12345", "(34) 99000-1111")
        val agenda = listOf(amigoJoao, joaoCurto)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao), cliqueCliente(joaoCurto, 0)), agenda))

        assertEquals(listOf("João" to MotivoPulo.TELEFONE_INVALIDO), pulados(recibo).map { it.nome to it.motivo })
        assertEquals(1, recibo.clientesNovos)
        assertEquals(setOf("Amigo João", "João"), runBlocking { clientes.allClients() }.map { it.name }.toSet())
        assertEquals("o provisório fica como estava", false, runBlocking { dao.client("c-prov") }!!.nameConfirmed)
    }

    @Test
    fun `a provisional client skipped for a blocked conversation does not stop the other contact of the same person`() {
        semearJoaoProvisorio()
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João", "c-prov", bloqueada = true)) }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao), cliqueCliente(joao)), agenda))

        assertEquals(listOf("João" to MotivoPulo.CONVERSA_BLOQUEADA), pulados(recibo).map { it.nome to it.motivo })
        assertEquals(1, recibo.clientesNovos)
        assertEquals("o provisório fica como estava", false, runBlocking { dao.client("c-prov") }!!.nameConfirmed)
    }

    @Test
    fun `the other contact of the same person marked bloquear is skipped as a client`() {
        semearJoaoProvisorio()
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao), cliqueCliente(joao)), agenda))

        assertEquals(listOf("Amigo João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
        assertEquals("c-prov", runBlocking { clientes.allClients() }.single().id)
    }

    @Test
    fun `undo gives the provisional client back and the next import does not write his phone`() {
        semearJoaoProvisorio()
        runBlocking { dao.insertAppointment(horario("h-antes", "c-prov")) }
        val antes = runBlocking { dao.client("c-prov") }
        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("João"), previsao.deixamDeSerCliente)
        assertEquals("só olhar não muda nada", "(34) 99000-1111", runBlocking { dao.client("c-prov") }!!.phone)
        assertEquals(previsao, desfazer(recibo))

        assertEquals(antes, runBlocking { dao.client("c-prov") })
        assertNotNull(runBlocking { dao.conversation("wa:joao") })
        val agenda = listOf(joao, carlos)
        gravar(daTela(agenda, cliqueCliente(carlos)), agenda)
        assertEquals(antes, runBlocking { dao.client("c-prov") })
    }

    @Test
    fun `undo after a new appointment keeps the client and gives back the phone he already had`() {
        semearJoaoProvisorio()
        runBlocking { dao.saveClient(cliente("c-prov", "João", "34990001111", source = "whatsapp", confirmado = false)) }
        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        runBlocking { dao.insertAppointment(horario("h-depois", "c-prov")) }
        assertEquals("(34) 99000-1111", runBlocking { dao.client("c-prov") }!!.phone)

        assertEquals(listOf("João"), desfazer(recibo).ficamComoEstao)

        assertEquals("o telefone que já estava lá nunca é apagado", "34990001111", runBlocking { dao.client("c-prov") }!!.phone)
    }

    @Test
    fun `undo never deletes a client that existed before the import`() {
        semearJoaoProvisorio()
        val antes = cliente("c-prov", "João", "34990001111", source = "whatsapp", confirmado = false)
        runBlocking { dao.saveClient(antes) }
        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        runBlocking {
            dao.deleteConversation("wa:joao")
            dao.saveMessagingBinding(dao.messagingBinding("wa:joao")!!.copy(clientId = null))
        }

        desfazer(recibo)

        assertEquals("a conversa foi separada dele, mas o cadastro já existia", antes, runBlocking { dao.client("c-prov") })
    }

    @Test
    fun `a provisional client with another phone keeps his conversation`() {
        semearJoaoProvisorio()
        runBlocking { dao.saveClient(cliente("c-prov", "João", "(34) 98888-7777", source = "whatsapp", confirmado = false)) }

        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))

        assertEquals(ConversaDoNovo.NAO_LIGADA, recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single().conversa)
        assertEquals("(34) 98888-7777", runBlocking { dao.client("c-prov") }!!.phone)
        assertEquals("c-prov", runBlocking { dao.messagingBinding("wa:joao") }!!.clientId)
        assertNotNull("a conversa segue como estava", runBlocking { dao.conversation("wa:joao") })
    }

    @Test
    fun `undo removes carlos and diego, unblocks gelo and mae, gustavo loses only the phone`() {
        val recibo = importarElenco()
        val gelo0 = runBlocking { dao.messagingBinding("wa:gelo") }!!
        assertTrue(gelo0.blocked)

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("Carlos Mendes", "Diego Costa"), previsao.saem)
        assertEquals(listOf("Distribuidora Gelo", "Mãe"), previsao.desbloqueados)
        assertEquals(listOf("Gustavo Reis"), previsao.continuamSemTelefone)
        assertTrue("só olhar não muda nada", runBlocking { dao.messagingBinding("wa:gelo") }!!.blocked)

        val efeito = desfazer(recibo)

        assertEquals("a prévia inteira é o efeito", previsao, efeito)
        assertNull(clientePorNome("Carlos Mendes"))
        assertNull(clientePorNome("Diego Costa"))
        val gelo = runBlocking { dao.messagingBinding("wa:gelo") }!!
        assertFalse("o Gelo volta a receber resposta do robô", gelo.blocked)
        assertFalse(gelo.paused)
        assertEquals("a conversa dele volta como estava (a sessão também)", sessao("wa:gelo", "c-gelo"), runBlocking { dao.conversation("wa:gelo") })
        assertNull("o marcador da Mãe some", runBlocking { dao.messagingBinding(preBlockId("k-mae")) })
        val gustavo = runBlocking { dao.client("c-gustavo") }!!
        assertEquals("o Gustavo continua cliente", "Gustavo Reis", gustavo.name)
        assertEquals("só perde o telefone trazido", "", gustavo.phone)
        assertEquals("whatsapp", gustavo.source)
        assertNotNull(runBlocking { dao.messagingBinding("wa:gustavo") })
        assertNotNull(runBlocking { dao.conversation("wa:gustavo") })
    }

    @Test
    fun `undo keeps a client who booked meanwhile`() {
        val recibo = importarElenco()
        val carlosId = clientePorNome("Carlos Mendes")!!.id
        runBlocking { dao.insertAppointment(horario("h-1", carlosId)) }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Diego Costa"), efeito.saem)
        assertEquals("quem tem horário fica e só perde o telefone trazido", listOf("Carlos Mendes", "Gustavo Reis"), efeito.continuamSemTelefone)
        val carlosDepois = requireNotNull(clientePorNome("Carlos Mendes"))
        assertEquals("", carlosDepois.phone)
        assertEquals(1, runBlocking { clientes.appointmentRowCount(carlosId) })
        assertNull(clientePorNome("Diego Costa"))
    }

    @Test
    fun `undo keeps a client whose conversation appeared meanwhile`() {
        val recibo = importarElenco()
        val diegoId = clientePorNome("Diego Costa")!!.id
        // O robô reconheceu o Diego na primeira mensagem: a conversa já está ligada a ele.
        runBlocking { dao.saveMessagingBinding(conversa("wa:diego", "Diego Costa", diegoId)) }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Carlos Mendes"), efeito.saem)
        assertTrue("Diego Costa" in efeito.continuamSemTelefone)
        assertNotNull(clientePorNome("Diego Costa"))
        assertEquals("a conversa dele nunca é tocada", diegoId, runBlocking { dao.messagingBinding("wa:diego") }!!.clientId)
    }

    @Test
    fun `undo of a materialized pre-block unblocks the real conversation`() {
        val recibo = importarElenco()
        // O robô recebeu a primeira mensagem da Mãe: o marcador virou uma conversa de verdade, já bloqueada (T8).
        runBlocking {
            clientes.deleteMessagingBinding(preBlockId("k-mae"))
            dao.saveMessagingBinding(conversa("wa:mae-real", "Mãe", bloqueada = true))
            // Outra pessoa bloqueada com outro nome nunca é tocada.
            dao.saveMessagingBinding(conversa("wa:mae-do-paulo", "Mãe do Paulo", bloqueada = true))
        }

        val efeito = desfazer(recibo)

        assertTrue("Mãe" in efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding("wa:mae-real") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding("wa:mae-do-paulo") }!!.blocked)
    }

    @Test
    fun `import never creates a client for a contact already a client`() {
        runBlocking { dao.saveClient(cliente("c-andre-antigo", "Fulano", "(34) 99811-2020")) }
        val andre = contato("k-andre", "André Souza", "(34) 99811-2020")
        val outro = contato("k-outro", "Outra Pessoa", "(34) 90000-0001")
        fonte.leitura = lidos(listOf(andre, outro))
        // A lista foi montada ANTES de o cliente existir (o contato era "livre"): monta as escolhas sem ele e cadastra depois.
        val semCliente = runBlocking {
            val sem = reconhecerContatos(listOf(andre, outro), emptyList(), emptyList())
            ContatosEscolhas(escolhasValidas(sem, mapOf("k-andre" to MarcaContato(TipoEscolha.CLIENTE), "k-outro" to MarcaContato(TipoEscolha.CLIENTE))), emptyList())
        }
        assertEquals(2, semCliente.escolhas.size)

        val recibo = recibo(gravar(semCliente))

        assertEquals("só a Outra Pessoa virou cliente", 1, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
        assertNull(clientePorNome("André Souza"))
        assertEquals(2, runBlocking { clientes.allClients().size })
    }

    // ------------------------------------------------------------------ regra 1 e 2: o marcador

    @Test
    fun `a contact blocked before writing never becomes a client`() {
        fonte.leitura = lidos(listOf(mae))
        val escolhas = daTela(listOf(mae), cliqueCliente(mae))
        assertEquals(1, escolhas.escolhas.size)
        // Entre a lista e o Salvar o contato ganhou um marcador de bloqueio (outra tela).
        runBlocking { dao.saveMessagingBinding(marcador(preBlockId("k-mae"), "Mãe")) }
        val antes = runBlocking { clientes.allMessagingBindings() }

        val recibo = recibo(gravar(escolhas))

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.TEM_MARCADOR), pulados(recibo).map { it.motivo })
        assertEquals("o marcador fica exatamente como estava", antes, runBlocking { clientes.allMessagingBindings() })
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
    }

    @Test
    fun `undo leaves a marker alone when its name is not the contact's name`() {
        val recibo = importarElenco()
        // O marcador passou a ser de outra pessoa (nome diferente do contato que o criou).
        runBlocking { dao.saveMessagingBinding(runBlocking { dao.messagingBinding(preBlockId("k-mae")) }!!.copy(displayLabel = "Outra Pessoa")) }

        val efeito = desfazer(recibo)

        assertFalse("Mãe" in efeito.desbloqueados)
        assertEquals(listOf("Mãe"), efeito.seguemBloqueados)
        val marcadorDepois = requireNotNull(runBlocking { dao.messagingBinding(preBlockId("k-mae")) })
        assertTrue(isContactPreBlock(marcadorDepois))
        assertEquals("Outra Pessoa", marcadorDepois.displayLabel)
    }

    // ------------------------------------------------------------------ regra 3: dois contatos, um cliente

    @Test
    fun `two contacts with different names for the same client get one phone, always the same`() {
        runBlocking {
            dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:g1", "Gustavo Reis", "c-gustavo"))
            dao.saveMessagingBinding(conversa("wa:g2", "Gu Reis", "c-gustavo"))
        }
        val a = contato("k-a", "Gustavo Reis", "(34) 99402-1177")
        val b = contato("k-b", "Gu Reis", "(34) 99111-2222")

        fun rodar(ordem: List<ContatoCelular>): String {
            fonte.leitura = lidos(ordem)
            val recibo = recibo(gravar(daTela(ordem)))
            assertEquals(1, recibo.telefonesCompletados)
            assertEquals(listOf(MotivoPulo.MESMO_CLIENTE), pulados(recibo).map { it.motivo })
            return runBlocking { dao.client("c-gustavo") }!!.phone
        }

        val primeira = rodar(listOf(a, b))
        runBlocking { clientes.updateClientPhone("c-gustavo", "") }
        val segunda = rodar(listOf(b, a))

        assertEquals("a escolha não depende da ordem da lista", primeira, segunda)
        assertEquals("pelo nome (ordem alfabética) e depois pela chave", "(34) 99111-2222", primeira)
    }

    // ------------------------------------------------------------------ regra 4: o que o revisor da T12 pediu

    @Test
    fun `completing the phone of a contact with two numbers does nothing`() {
        semearElenco()
        val doisNumeros = contato("k-gustavo", "Gustavo Reis", "(34) 99402-1177", "(34) 3214-5566")
        fonte.leitura = lidos(listOf(doisNumeros))

        val recibo = recibo(gravar(daTela(listOf(doisNumeros))))

        assertEquals(0, recibo.telefonesCompletados)
        assertEquals(listOf(MotivoPulo.DOIS_NUMEROS), pulados(recibo).map { it.motivo })
        assertEquals("com dúvida, nunca liga", "", runBlocking { dao.client("c-gustavo") }!!.phone)
    }

    @Test
    fun `client for a contact whose real conversation is blocked is skipped and the conversation stays blocked`() {
        runBlocking { dao.saveMessagingBinding(conversa("wa:paulo", "Paulo Freitas", bloqueada = true)) }
        val paulo = contato("k-paulo", "Paulo Freitas", "(34) 99876-1122")
        fonte.leitura = lidos(listOf(paulo))
        val antes = runBlocking { dao.messagingBinding("wa:paulo") }

        val recibo = recibo(gravar(daTela(listOf(paulo), cliqueCliente(paulo))))

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.CONVERSA_BLOQUEADA), pulados(recibo).map { it.motivo })
        assertEquals("o robô calado de propósito continua calado", antes, runBlocking { dao.messagingBinding("wa:paulo") })
        assertNull(clientePorNome("Paulo Freitas"))
    }

    @Test
    fun `a number the contact no longer has is never saved, and the text decides, not the position`() {
        val paulo = contato("k-paulo", "Paulo Freitas", "(34) 99876-1122", "(34) 3214-5566")
        // O dono escolheu o SEGUNDO número (a posição 1) na pergunta 09g.
        val escolhas = daTela(listOf(paulo), cliqueCliente(paulo, indice = 1))
        assertEquals("(34) 3214-5566", escolhas.escolhas.single().numero!!.numero)

        // Os contatos mudaram a ordem dos números: o texto escolhido agora é o primeiro. Vale o texto.
        val trocado = contato("k-paulo", "Paulo Freitas", "(34) 3214-5566", "(34) 99876-1122")
        val gravado = recibo(gravar(escolhas, agenda = listOf(trocado)))
        assertEquals(1, gravado.clientesNovos)
        assertEquals("(34) 3214-5566", requireNotNull(clientePorNome("Paulo Freitas")).phone)

        // Outro contato: o número escolhido sumiu dos contatos. Nada é gravado.
        runBlocking { clientes.deleteClient(clientePorNome("Paulo Freitas")!!.id) }
        val semOEscolhido = contato("k-paulo", "Paulo Freitas", "(34) 99876-1122", "(34) 90000-9999")
        val recusado = recibo(gravar(escolhas, agenda = listOf(semOEscolhido)))
        assertEquals(0, recusado.clientesNovos)
        assertEquals(listOf(MotivoPulo.MUDOU), pulados(recusado).map { it.motivo })
        assertNull(clientePorNome("Paulo Freitas"))
    }

    @Test
    fun `a contact that vanished or was renamed since the list was read is skipped`() {
        val escolhas = daTela(listOf(carlos, diego), cliqueCliente(carlos), cliqueCliente(diego))

        val recibo = recibo(gravar(escolhas, agenda = listOf(contato("k-carlos", "Carlos Outro Nome", "(34) 99321-4455"))))

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.MUDOU, MotivoPulo.MUDOU), pulados(recibo).map { it.motivo })
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
    }

    // ------------------------------------------------------------------ Já conversou + Cliente

    private fun configurarRobo() = runBlocking {
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 540, 1080))
    }

    @Test
    fun `a contact who already talked becomes a client and the robot greets without asking the name`() {
        configurarRobo()
        runBlocking { dao.saveMessagingBinding(conversa("wa:paulo", "Paulo Freitas")) }
        val paulo = contato("k-paulo", "Paulo Freitas", "(34) 99876-1122")
        fonte.leitura = lidos(listOf(paulo))

        val recibo = recibo(gravar(daTela(listOf(paulo), cliqueCliente(paulo))))

        val novo = requireNotNull(clientePorNome("Paulo Freitas"))
        assertEquals(listOf(LinhaImportacao.ClienteNovo("Paulo Freitas", novo.id, ConversaDoNovo.LIGADA)), recibo.linhas)
        val ligada = requireNotNull(runBlocking { dao.messagingBinding("wa:paulo") })
        assertEquals("a conversa que já existia agora é dele", novo.id, ligada.clientId)
        assertFalse(ligada.blocked)
        assertNull("já ligado: não sobra nome pendente", origemDe(novo).nomeNoWhatsApp)
        assertEquals(preBlockId("k-paulo"), origemDe(novo).chaveHash)
        assertTrue(novo.nameConfirmed)
        assertTrue("o aviso do celular dessa conversa é tirado depois de gravar", "wa:paulo" in avisos)

        // Na primeira mensagem depois da importação o robô já o trata pelo nome: nada de "qual é o seu nome?".
        val resposta = runBlocking { PersistentConversationCoordinator(db).process("imp-1", "wa:paulo", novo.id, "oi", Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()) }
        assertEquals(Step.SERVICE, resposta.session.step)
        assertFalse(resposta.reply!!.contains("qual é o seu *nome*?"))
    }

    @Test
    fun `a repeated name still makes a client but never links the conversation`() {
        // Dois "Rafael" nos contatos: nenhuma ligação automática, mas o cliente nasce (com a chave, sem nome pendente).
        runBlocking { dao.saveMessagingBinding(conversa("wa:rafael", "Rafael")) }
        val r1 = contato("k-r1", "Rafael", "(34) 99771-0045")
        val r2 = contato("k-r2", "Rafael", "(34) 99602-3318")
        fonte.leitura = lidos(listOf(r1, r2))

        val recibo = recibo(gravar(daTela(listOf(r1, r2), cliqueCliente(r1))))

        assertEquals(1, recibo.clientesNovos)
        val novo = requireNotNull(clientePorNome("Rafael"))
        assertNull("nome repetido: nada de nome pendente", origemDe(novo).nomeNoWhatsApp)
        assertEquals("mas a chave do contato vai gravada", preBlockId("k-r1"), origemDe(novo).chaveHash)
        assertNull("com dúvida, a conversa não é ligada", runBlocking { dao.messagingBinding("wa:rafael") }!!.clientId)
        assertEquals(ConversaDoNovo.NAO_LIGADA, (recibo.linhas.single() as LinhaImportacao.ClienteNovo).conversa)
    }

    @Test
    fun `a conversation that belongs to a real client is never taken from him`() {
        runBlocking {
            dao.saveClient(cliente("c-marcos", "Marcos Silva", "(34) 99555-1010"))
            dao.saveMessagingBinding(conversa("wa:marcos", "Marcos Silva", "c-marcos"))
        }
        val marcos = contato("k-marcos", "Marcos Silva", "(34) 98888-7777")
        fonte.leitura = lidos(listOf(marcos))

        val recibo = recibo(gravar(daTela(listOf(marcos), cliqueCliente(marcos))))

        assertEquals(ConversaDoNovo.NAO_LIGADA, (recibo.linhas.single() as LinhaImportacao.ClienteNovo).conversa)
        assertEquals("c-marcos", runBlocking { dao.messagingBinding("wa:marcos") }!!.clientId)
        assertEquals(2, runBlocking { clientes.allClients().size })
    }

    @Test
    fun `a client made by a contact with a repeated name or no name for the robot has the key but no pending name`() {
        val r1 = contato("k-r1", "Rafael", "(34) 99771-0045")
        val r2 = contato("k-r2", "Rafael", "(34) 99602-3318")
        val numerico = contato("k-num", "+55 34 99900-1234", "(34) 99900-1234")
        fonte.leitura = lidos(listOf(r1, r2, numerico))

        gravar(daTela(listOf(r1, r2, numerico), cliqueCliente(r1), cliqueCliente(numerico)))

        val rafael = requireNotNull(clientePorNome("Rafael"))
        assertNull(origemDe(rafael).nomeNoWhatsApp)
        assertEquals(preBlockId("k-r1"), origemDe(rafael).chaveHash)
        val semNome = requireNotNull(clientePorNome("+55 34 99900-1234"))
        assertNull("nome com cara de telefone nunca serve para reconhecer ninguém", origemDe(semNome).nomeNoWhatsApp)
    }

    @Test
    fun `a pending name already held by another imported client is never repeated`() {
        runBlocking {
            dao.saveClient(
                cliente("c-ana", "Ana", "(34) 99001-0001", source = encodeOrigem(origemTrazidaDoContato(contato("k-ana0", "Ana Lima", "(34) 99001-0001"), "Ana Lima"))),
            )
        }
        val ana = contato("k-ana", "Ana Lima", "(34) 99002-0002")
        fonte.leitura = lidos(listOf(ana))

        gravar(daTela(listOf(ana), cliqueCliente(ana)))

        val nova = runBlocking { clientes.allClients().single { it.id != "c-ana" } }
        assertNull(origemDe(nova).nomeNoWhatsApp)
        assertEquals(preBlockId("k-ana"), origemDe(nova).chaveHash)
    }

    // ------------------------------------------------------------------ a chave faz a T14 achar o cliente

    @Test
    fun `T14 renames the imported client by the key stored at import`() {
        importarElenco()
        val renomeado = contato("k-carlos", "Carlos Mendes Filho", "(34) 90000-0000")
        val sync = ContatosRenomeSync(db, FonteFalsa(lidos(listOf(renomeado))), { true })

        val r = runBlocking { sync.sincronizar() } as ResultadoRenomeSync.Concluido

        assertEquals(1, r.clientesAtualizados)
        val origem = origemDe(requireNotNull(clientePorNome("Carlos Mendes")))
        assertEquals("Carlos Mendes Filho", origem.nomeNoWhatsApp)
        assertEquals("Carlos Mendes", origem.apelido)
    }

    // ------------------------------------------------------------------ Bloquear

    @Test
    fun `block closes every conversation that has the name, each with its photo`() {
        runBlocking {
            dao.saveMessagingBinding(conversa("wa:gelo-1", "Distribuidora Gelo"))
            dao.saveMessagingBinding(conversa("wa:gelo-2", "Distribuidora  GELO"))
        }
        fonte.leitura = lidos(listOf(gelo))

        val recibo = recibo(gravar(daTela(listOf(gelo), cliqueBloquear(gelo))))

        assertTrue(runBlocking { dao.messagingBinding("wa:gelo-1") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding("wa:gelo-2") }!!.blocked)
        assertEquals(2, recibo.bloqueios.size)
        assertEquals(1, recibo.bloqueados)
        desfazer(recibo)
        assertFalse(runBlocking { dao.messagingBinding("wa:gelo-1") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:gelo-2") }!!.blocked)
    }

    @Test
    fun `a conversation already blocked counts as blocked but undo does not unblock it`() {
        runBlocking { dao.saveMessagingBinding(conversa("wa:gelo", "Distribuidora Gelo", bloqueada = true)) }
        fonte.leitura = lidos(listOf(gelo))

        val recibo = recibo(gravar(daTela(listOf(gelo), cliqueBloquear(gelo))))

        assertEquals(listOf(LinhaImportacao.Bloqueado("Distribuidora Gelo", jaEstava = true)), recibo.linhas)
        assertEquals(1, recibo.bloqueados)
        assertTrue(avisos.isEmpty())
        val efeito = desfazer(recibo)
        assertTrue(efeito.desbloqueados.isEmpty())
        assertTrue("já estava bloqueado antes da importação: continua", runBlocking { dao.messagingBinding("wa:gelo") }!!.blocked)
    }

    @Test
    fun `undo refuses to touch a blocked conversation that changed since the import`() {
        val recibo = importarElenco()
        // O dono desbloqueou e bloqueou de novo o Gelo (a geração da automação mudou): o desfazer não sabe mais o que ele quer.
        runBlocking {
            ConversationBindings(db).unblock("wa:gelo", 20_000L)
            ConversationBindings(db).block("wa:gelo")
        }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Distribuidora Gelo"), efeito.seguemBloqueados)
        assertTrue(runBlocking { dao.messagingBinding("wa:gelo") }!!.blocked)
        assertEquals("a Mãe, que não mudou, volta", listOf("Mãe"), efeito.desbloqueados)
    }

    @Test
    fun `block refuses a repeated name and a name that cannot identify anyone`() {
        val r1 = contato("k-r1", "Rafael", "(34) 99771-0045")
        val r2 = contato("k-r2", "Rafael", "(34) 99602-3318")
        val numerico = contato("k-num", "(34) 99900-1234", "(34) 99900-1234")
        fonte.leitura = lidos(listOf(r1, r2, numerico))
        val lista = runBlocking { reconhecerContatos(listOf(r1, r2, numerico), emptyList(), emptyList()) }
        // A tela já barra o repetido; aqui as escolhas chegam à força, como se o banco ou a agenda tivessem mudado.
        val escolhas = ContatosEscolhas(
            listOf(
                EscolhaContato(lista[0], TipoEscolha.BLOQUEAR, null),
                EscolhaContato(lista[2], TipoEscolha.BLOQUEAR, null),
            ),
            emptyList(),
        )

        val recibo = recibo(gravar(escolhas))

        assertEquals(listOf(MotivoPulo.NOME_REPETIDO, MotivoPulo.NOME_NAO_SERVE), pulados(recibo).map { it.motivo })
        assertTrue(runBlocking { clientes.allMessagingBindings() }.isEmpty())
    }

    // ------------------------------------------------------------------ telefone

    @Test
    fun `the same phone on two chosen contacts creates one client`() {
        val a = contato("k-a", "Maria Souza", "(34) 99123-4567")
        val b = contato("k-b", "Maria do Trabalho", "(34) 99123-4567")
        fonte.leitura = lidos(listOf(a, b))

        val recibo = recibo(gravar(daTela(listOf(a, b), cliqueCliente(a), cliqueCliente(b))))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
        assertEquals(1, runBlocking { clientes.allClients().size })
    }

    @Test
    fun `a phone the client form would refuse is not saved`() {
        val curto = contato("k-curto", "Fulano Curto", "12345")
        fonte.leitura = lidos(listOf(curto))

        val recibo = recibo(gravar(daTela(listOf(curto), cliqueCliente(curto))))

        assertEquals(listOf(MotivoPulo.TELEFONE_INVALIDO), pulados(recibo).map { it.motivo })
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
    }

    @Test
    fun `a phone completed now never duplicates a client chosen in the same import`() {
        semearElenco()
        // Outro contato, com outro nome, traz o MESMO telefone que o Gustavo vai receber.
        val parecido = contato("k-parecido", "Gustavo Outro", "(34) 99402-1177")
        val lista = listOf(gustavo, parecido)
        fonte.leitura = lidos(lista)

        val recibo = recibo(gravar(daTela(lista, cliqueCliente(parecido))))

        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
    }

    // ------------------------------------------------------------------ vazio, repetir, concorrência

    @Test
    fun `nothing chosen and nothing to complete writes nothing and does not read the contacts`() {
        val recibo = recibo(gravar(ContatosEscolhas(emptyList(), emptyList())))

        assertTrue(recibo.linhas.isEmpty())
        assertEquals(0, fonte.chamadas)
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
    }

    @Test
    fun `the contacts that cannot be read stop the save and nothing is written`() {
        val escolhas = daTela(listOf(carlos), cliqueCliente(carlos))
        fonte.leitura = LeituraContatos.Falhou
        assertSame(ResultadoGravacao.Falhou, gravar(escolhas))
        fonte.leitura = LeituraContatos.SemPermissao
        assertSame(ResultadoGravacao.SemPermissao, gravar(escolhas))
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
    }

    @Test
    fun `a double tap on Salvar while saving runs once and the repeat after it creates nothing`() = runBlocking {
        val escolhas = daTela(listOf(carlos, mae), cliqueCliente(carlos), cliqueBloquear(mae))
        fonte.leitura = lidos(listOf(carlos, mae))
        fonte.portao = CompletableDeferred()

        val primeira = async { importacao.gravar(escolhas) }
        withTimeout(10_000) { fonte.entrou.await() }
        // O segundo toque chega com a primeira gravação ainda em andamento.
        assertSame(ResultadoGravacao.EmAndamento, importacao.gravar(escolhas))
        fonte.portao!!.complete(Unit)
        val feito = (primeira.await() as ResultadoGravacao.Gravado).recibo
        assertEquals(1, feito.clientesNovos)
        assertEquals(1, clientes.allClients().size)

        // Um segundo Salvar com as MESMAS escolhas depois (outra instância, outro toque): o banco já tem tudo, nada se repete.
        fonte.portao = null
        val repetido = (novaImportacao().gravar(escolhas) as ResultadoGravacao.Gravado).recibo
        assertEquals(0, repetido.clientesNovos)
        assertEquals(0, repetido.bloqueados)
        assertEquals(1, clientes.allClients().size)
        assertEquals(1, clientes.contactPreBlocks().size)
    }

    @Test
    fun `a failure in the middle leaves nothing half written`() {
        semearElenco()
        val escolhas = daTela(elenco, cliqueCliente(carlos), cliqueCliente(diego), cliqueBloquear(gelo), cliqueBloquear(mae))
        // O banco recusa a ÚLTIMA gravação (o marcador da Mãe): tudo o que veio antes tem de voltar atrás.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER recusa_marcador BEFORE INSERT ON messaging_bindings WHEN NEW.displayLabel = 'Mãe' " +
                "BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val clientesAntes = runBlocking { clientes.allClients() }.sortedBy { it.id }
        val conversasAntes = runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId }
        val sessaoAntes = runBlocking { dao.conversation("wa:gelo") }

        val r = gravar(escolhas)

        assertSame(ResultadoGravacao.Falhou, r)
        assertEquals(clientesAntes, runBlocking { clientes.allClients() }.sortedBy { it.id })
        assertEquals(conversasAntes, runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId })
        assertEquals("a sessão do Gelo, apagada ao bloquear, volta junto", sessaoAntes, runBlocking { dao.conversation("wa:gelo") })
        assertEquals("", runBlocking { dao.client("c-gustavo") }!!.phone)
        assertTrue("nenhum aviso sai de uma gravação que não valeu", avisos.isEmpty())
    }

    @Test
    fun `cancelling while saving is rethrown, writes nothing and frees the lock`() = runBlocking {
        val escolhas = daTela(listOf(carlos), cliqueCliente(carlos))
        fonte.leitura = lidos(listOf(carlos))
        fonte.portao = CompletableDeferred()

        val tarefa = async { importacao.gravar(escolhas) }
        withTimeout(10_000) { fonte.entrou.await() }
        tarefa.cancelAndJoin()

        assertTrue(tarefa.isCancelled)
        assertTrue(clientes.allClients().isEmpty())
        fonte.portao = null
        assertEquals("a trava foi solta: o próximo Salvar funciona", 1, (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo.clientesNovos)
    }

    // ------------------------------------------------------------------ desfazer, repetir e o que o dono mexeu

    @Test
    fun `undo twice changes nothing the second time`() {
        val recibo = importarElenco()
        val primeiro = desfazer(recibo)
        val depois = runBlocking { clientes.allClients() }.sortedBy { it.id } to runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId }

        val segundo = desfazer(recibo)

        assertEquals(primeiro, segundo)
        assertEquals(depois, runBlocking { clientes.allClients() }.sortedBy { it.id } to runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId })
        // E se o carimbo de "já desfeito" se perdesse, o banco sozinho também não deixa desfazer de novo.
        recibo.desfeito = null
        val aSeco = desfazer(recibo)
        assertEquals(depois, runBlocking { clientes.allClients() }.sortedBy { it.id } to runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId })
        assertEquals(EfeitoDesfazer(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), aSeco)
    }

    @Test
    fun `undo leaves a client the owner edited after the import`() {
        val recibo = importarElenco()
        val carlosId = clientePorNome("Carlos Mendes")!!.id
        // O dono corrigiu o telefone do Carlos na tela de clientes: esse cliente já é dele.
        runBlocking { clientes.updateClientPhone(carlosId, "(34) 90000-1234") }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Diego Costa"), efeito.saem)
        assertEquals(listOf("Carlos Mendes"), efeito.ficamComoEstao)
        assertEquals("(34) 90000-1234", runBlocking { dao.client(carlosId) }!!.phone)
    }

    @Test
    fun `undo keeps the phone the owner typed for a client completed by the import`() {
        val recibo = importarElenco()
        runBlocking { clientes.updateClientPhone("c-gustavo", "(34) 90000-5555") }

        val efeito = desfazer(recibo)

        assertTrue("Gustavo Reis" in efeito.ficamComoEstao)
        assertEquals("(34) 90000-5555", runBlocking { dao.client("c-gustavo") }!!.phone)
    }

    @Test
    fun `undo that fails in the middle leaves everything as it was and can be tried again`() {
        val recibo = importarElenco()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER recusa_apagar_marcador BEFORE DELETE ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val antes = runBlocking { clientes.allClients() }.sortedBy { it.id } to runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId }

        val r = runBlocking { importacao.desfazer(recibo) }

        assertSame(ResultadoDesfazer.Falhou, r)
        assertEquals(antes, runBlocking { clientes.allClients() }.sortedBy { it.id } to runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId })
        assertNull("falhou: o carimbo de desfeito não vale", recibo.desfeito)
        assertTrue("o recibo conta a falha para a tela que nascer depois", recibo.desfazerFalhou)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER recusa_apagar_marcador")
        assertTrue(runBlocking { importacao.desfazer(recibo) } is ResultadoDesfazer.Desfeito)
        assertFalse("deu certo: a falha de antes não vale mais", recibo.desfazerFalhou)
        assertNull(clientePorNome("Carlos Mendes"))
    }

    // ------------------------------------------------------------------ integração: consertos das revisões (H1 a H8)

    /** O robô de verdade (o processador da T8) sobre o mesmo banco: só o que a primeira mensagem de alguém precisa. */
    private fun robo(): OperationalMessageProcessor {
        runBlocking {
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dao.saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        }
        return OperationalMessageProcessor(db, mensagens, { true }, now = { Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() })
    }

    private val mensagens = FakeMessagingAdapter()

    @Test
    fun `H6 a contact whose name is already held by a marker without client never becomes a client`() {
        // O cliente foi bloqueado antes de escrever e depois removido: sobra o marcador do NOME (semente "cliente:<id>"), sem cliente.
        // marcadorId só conhece preBlockId(chave do contato) e "cliente:<id> do cliente achado pelo telefone": aqui não vê nada.
        runBlocking { dao.saveMessagingBinding(marcador(preBlockId("cliente:c-removido"), "Mãe")) }
        fonte.leitura = lidos(listOf(mae))
        val escolhas = daTela(listOf(mae), cliqueCliente(mae))
        assertEquals("a tela ainda oferece Cliente: só o nome liga este contato ao marcador", 1, escolhas.escolhas.size)

        val recibo = recibo(gravar(escolhas))

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.TEM_MARCADOR), pulados(recibo).map { it.motivo })
        assertTrue("nenhum cliente nasceu", runBlocking { clientes.allClients() }.isEmpty())
        // A primeira mensagem dele, pelo robô de verdade: nasce bloqueada e o robô fica calado (sem cliente para ficar mudo à toa).
        runBlocking {
            robo().process(
                OperationalBatch("wa:" + "a".repeat(64), OperationalIdentitySource.SHORTCUT, "Mãe", listOf(OperationalEvent("e1", "oi", Instant.parse("2026-09-16T12:00:00Z").toEpochMilli(), false))),
            )
        }
        assertTrue(runBlocking { dao.messagingBinding("wa:" + "a".repeat(64)) }!!.blocked)
        assertTrue("robô calado", mensagens.sent.isEmpty())
        assertTrue("e ainda nenhum cliente", runBlocking { clientes.allClients() }.isEmpty())
    }

    @Test
    fun `H1 undo of a marker that became a conversation leaves alone a second blocked person with the same name`() {
        val recibo = importarElenco()
        runBlocking {
            clientes.deleteMessagingBinding(preBlockId("k-mae"))
            dao.saveMessagingBinding(conversa("wa:mae-real", "Mãe", bloqueada = true))
            // Outra pessoa que se chama igual e que a dona bloqueou depois: não dá para saber qual é a da importação.
            dao.saveMessagingBinding(conversa("wa:mae-outra", "Mãe", bloqueada = true))
        }

        val efeito = desfazer(recibo)

        assertFalse("Mãe" in efeito.desbloqueados)
        assertEquals(listOf("Mãe"), efeito.seguemBloqueados)
        assertTrue(runBlocking { dao.messagingBinding("wa:mae-real") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding("wa:mae-outra") }!!.blocked)
    }

    @Test
    fun `H1 a conversation already blocked with the contact name is never unblocked by the undo (real save)`() {
        val jaBloqueada = conversa("wa:mae-antiga", "Mãe", bloqueada = true)
        runBlocking { dao.saveMessagingBinding(jaBloqueada) }
        fonte.leitura = lidos(listOf(mae))

        // Pelo gravar() de verdade: com a conversa já bloqueada o marcador nem nasce, e a linha diz que JÁ estava bloqueado.
        val recibo = recibo(gravar(daTela(listOf(mae), cliqueBloquear(mae))))

        assertTrue("nenhum marcador nasce: a conversa já existe", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(listOf(LinhaImportacao.Bloqueado("Mãe", jaEstava = true)), recibo.linhas.filterIsInstance<LinhaImportacao.Bloqueado>())
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }

        val efeito = desfazer(recibo)

        assertTrue(efeito.desbloqueados.isEmpty())
        assertEquals(jaBloqueada, runBlocking { dao.messagingBinding("wa:mae-antiga") })
        assertEquals(previsao, efeito)
    }

    @Test
    fun `H3 a contact blocked in the same import as another with the same phone is not blocked`() {
        val carlosTrabalho = contato("k-carlos-trabalho", "Carlos Trabalho", "(34) 99321-4455")
        val lista = listOf(carlos, carlosTrabalho)
        fonte.leitura = lidos(lista)

        val recibo = recibo(gravar(daTela(lista, cliqueCliente(carlos), cliqueBloquear(carlosTrabalho))))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
        assertTrue("nenhum marcador: o telefone dele agora é de um cliente", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(0, recibo.bloqueados)
    }

    @Test
    fun `H4 a failing phone warning after the commit never turns the save into a failure`() {
        runBlocking {
            dao.saveMessagingBinding(conversa("wa:gelo-1", "Distribuidora Gelo"))
            dao.saveMessagingBinding(conversa("wa:pedra-1", "Distribuidora Pedra"))
        }
        val pedra = contato("k-pedra", "Distribuidora Pedra", "(34) 3232-2200")
        val lista = listOf(gelo, pedra)
        fonte.leitura = lidos(lista)
        val tentados = mutableListOf<String>()
        val comAvisoQueFalha = ContatosImportacao(
            db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" },
            onLeftWaiting = { tentados += it; if (tentados.size == 1) throw IllegalStateException("o celular recusou o aviso") },
        )
        val escolhas = daTela(lista, cliqueBloquear(gelo), cliqueBloquear(pedra))

        val r = runBlocking { comAvisoQueFalha.gravar(escolhas) }

        val gravado = r as? ResultadoGravacao.Gravado ?: error("a gravação valeu no banco: não pode virar $r")
        assertEquals(2, gravado.recibo.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding("wa:gelo-1") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding("wa:pedra-1") }!!.blocked)
        assertEquals("o segundo aviso é tentado mesmo com o primeiro falhando", 2, tentados.size)
    }

    @Test
    fun `H5 undo restores every conversation of a person together and the preview says the same`() {
        runBlocking {
            dao.saveClient(cliente("c-gelo", "Gelo do Zé", "(34) 3000-0000"))
            dao.saveMessagingBinding(conversa("wa:gelo-a", "Distribuidora Gelo", "c-gelo"))
            dao.saveMessagingBinding(conversa("wa:gelo-b", "Distribuidora Gelo", "c-gelo"))
        }
        fonte.leitura = lidos(listOf(gelo))
        val recibo = recibo(gravar(daTela(listOf(gelo), cliqueBloquear(gelo))))
        assertEquals(2, recibo.bloqueios.size)
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Distribuidora Gelo"), efeito.desbloqueados)
        assertTrue("nada fica pela metade", efeito.seguemBloqueados.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding("wa:gelo-a") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:gelo-b") }!!.blocked)
        assertEquals(efeito, previsao)
    }

    @Test
    fun `H5 the preview does not announce what the undo will refuse`() {
        val recibo = importarElenco()
        runBlocking {
            ConversationBindings(db).unblock("wa:gelo", 20_000L)
            ConversationBindings(db).block("wa:gelo")
        }

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(listOf("Distribuidora Gelo"), previsao.seguemBloqueados)
        assertEquals(listOf("Mãe"), previsao.desbloqueados)
        assertEquals(efeito, previsao)
    }

    @Test
    fun `H8 the same phone written two ways on two chosen contacts creates one client`() {
        val a = contato("k-a", "Maria Souza", "(34) 99123-4567")
        // O contato do trabalho guarda "015" (operadora) na frente; o celular sabe o número internacional dele.
        val b = ContatoCelular(2L, "k-b", "Maria do Trabalho", listOf(NumeroContato("015 34 99123-4567", "+5534991234567", Phone.TYPE_MOBILE, null)))
        val lista = listOf(a, b)
        fonte.leitura = lidos(lista)

        val recibo = recibo(gravar(daTela(lista, cliqueCliente(a), cliqueCliente(b))))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
        assertEquals(1, runBlocking { clientes.allClients().size })
    }

    @Test
    fun `H8 a phone completed now is compared by every form of the other chosen number`() {
        semearElenco()
        val parecido = ContatoCelular(3L, "k-parecido", "Gustavo Outro", listOf(NumeroContato("015 34 99402-1177", "+5534994021177", Phone.TYPE_MOBILE, null)))
        val lista = listOf(gustavo, parecido)
        fonte.leitura = lidos(lista)

        val recibo = recibo(gravar(daTela(lista, cliqueCliente(parecido))))

        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.motivo })
    }

    @Test
    fun `H2 undo keeps a client without bookings whose name the owner changed and only that`() {
        val recibo = importarElenco()
        val carlosId = clientePorNome("Carlos Mendes")!!.id
        // A dona só corrigiu o NOME do Carlos (telefone, origem e confirmação intactos): ele já é dela.
        runBlocking { dao.saveClient(dao.client(carlosId)!!.copy(name = "Carlos Mendes Junior")) }

        val efeito = desfazer(recibo)

        assertEquals(listOf("Diego Costa"), efeito.saem)
        assertEquals(listOf("Carlos Mendes Junior"), efeito.ficamComoEstao)
        val carlosDepois = requireNotNull(runBlocking { dao.client(carlosId) })
        assertEquals("(34) 99321-4455", carlosDepois.phone)
        assertEquals("Carlos Mendes Junior", carlosDepois.name)
    }

    @Test
    fun `H7 a marker for a name longer than 120 characters is undone, and the preview says so`() {
        val nomeLongo = "Bom Preco Atacado Distribuidor ".repeat(5).trim()
        assertTrue("o nome do teste passa de 120", nomeLongo.length > 120)
        val longo = contato("k-longo", nomeLongo, "(34) 3232-9900")
        val lista = listOf(longo)
        fonte.leitura = lidos(lista)
        val recibo = recibo(gravar(daTela(lista, cliqueBloquear(longo))))
        val marcador = requireNotNull(runBlocking { dao.messagingBinding(preBlockId("k-longo")) })
        assertEquals("o rótulo fica gravado cortado em 120", 120, marcador.displayLabel.length)
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }

        val efeito = desfazer(recibo)

        assertEquals(listOf(nomeLongo), efeito.desbloqueados)
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertNull("o marcador some", runBlocking { dao.messagingBinding(preBlockId("k-longo")) })
        assertEquals(previsao, efeito)
    }

    private fun resumoDaLinha(linha: LinhaImportacao): String = when (linha) {
        is LinhaImportacao.ClienteNovo -> "novo ${linha.nome}"
        is LinhaImportacao.TelefoneCompletado -> "telefone ${linha.nome}"
        is LinhaImportacao.Bloqueado -> "bloqueado ${linha.nome} jaEstava=${linha.jaEstava}"
        is LinhaImportacao.Pulado -> "pulado ${linha.nome} ${linha.motivo}"
    }

    /** O que sobra no banco e na tela de resultado, sem o que varia entre duas execuções (os ids sorteados). */
    private fun retrato(banco: AppDatabase, recibo: ReciboImportacao): List<String> = runBlocking {
        val clientesDoBanco = banco.clientesDao().allClients().map { "cliente ${it.name} ${it.phone}" }.sorted()
        val marcadores = banco.clientesDao().contactPreBlocks().map { "marcador ${it.displayLabel}" }.sorted()
        clientesDoBanco + marcadores + recibo.linhas.map(::resumoDaLinha)
    }

    @Test
    fun `F3 a Bloquear and a Cliente with the same phone give the same result in either list order`() {
        val anaTrabalho = contato("k-ana-trabalho", "Ana Trabalho", "(34) 99321-4455")
        val lista = listOf(anaTrabalho, carlos)
        fonte.leitura = lidos(lista)
        val escolhas = daTela(lista, cliqueBloquear(anaTrabalho), cliqueCliente(carlos))
        assertEquals("a tela oferece as duas escolhas", 2, escolhas.escolhas.size)
        val invertidas = escolhas.copy(escolhas = escolhas.escolhas.reversed())
        assertTrue("as duas ordens são diferentes de verdade", escolhas.escolhas.map { it.tipo } != invertidas.escolhas.map { it.tipo })

        val primeira = recibo(gravar(escolhas))
        val retratoPrimeira = retrato(db, primeira)
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val outra = ContatosImportacao(outroBanco, fonte, agora = { agora }, novoId = { "outro-${++sequencia}" })
            val segunda = (runBlocking { outra.gravar(invertidas) } as ResultadoGravacao.Gravado).recibo

            assertEquals("a ordem da lista não muda o resultado", retratoPrimeira, retrato(outroBanco, segunda))
        } finally {
            outroBanco.close()
        }
        assertEquals(
            listOf("cliente Carlos Mendes (34) 99321-4455", "novo Carlos Mendes", "pulado Ana Trabalho JA_E_CLIENTE"),
            retratoPrimeira,
        )
    }

    /** A Marcos Souza escreve de dois números: duas conversas do MESMO cliente, cada uma com o nome de um contato. */
    private fun semearMarcos() = runBlocking {
        dao.saveClient(cliente("c-marcos", "Marcos Souza", "(34) 3000-1111"))
        dao.saveMessagingBinding(conversa("wa:m1", "Marcos Pereira", "c-marcos"))
        dao.saveMessagingBinding(conversa("wa:m2", "Marcos Trabalho", "c-marcos"))
    }

    private val marcosPereira = contato("k-m1", "Marcos Pereira", "(34) 99111-0001")
    private val marcosTrabalho = contato("k-m2", "Marcos Trabalho", "(34) 99111-0002")

    @Test
    fun `F2 two contacts blocked on the same client come back together and the preview is the effect`() {
        semearMarcos()
        val lista = listOf(marcosPereira, marcosTrabalho)
        fonte.leitura = lidos(lista)
        val recibo = recibo(gravar(daTela(lista, cliqueBloquear(marcosPereira), cliqueBloquear(marcosTrabalho))))
        assertEquals(2, recibo.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding("wa:m1") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding("wa:m2") }!!.blocked)
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("Marcos Pereira", "Marcos Trabalho"), previsao.desbloqueados)

        val efeito = desfazer(recibo)

        assertEquals("a prévia é o que o desfazer faz", previsao, efeito)
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding("wa:m1") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:m2") }!!.blocked)
    }

    @Test
    fun `F2 when the owner already unblocked one conversation of the client the preview still says what the undo does`() {
        semearMarcos()
        val lista = listOf(marcosPereira, marcosTrabalho)
        fonte.leitura = lidos(lista)
        val recibo = recibo(gravar(daTela(lista, cliqueBloquear(marcosPereira), cliqueBloquear(marcosTrabalho))))
        runBlocking { dao.saveMessagingBinding(dao.messagingBinding("wa:m2")!!.copy(blocked = false, paused = false)) }
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }

        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertEquals("a outra conversa do cliente já voltou: com dúvida, a que sobrou continua bloqueada", listOf("Marcos Pereira"), efeito.seguemBloqueados)
        assertTrue(runBlocking { dao.messagingBinding("wa:m1") }!!.blocked)
    }

    @Test
    fun `cancelling INSIDE the transaction is rethrown, never leaves half a save and frees the lock`() = runBlocking {
        val escolhas = daTela(listOf(carlos, diego), cliqueCliente(carlos), cliqueCliente(diego))
        fonte.leitura = lidos(listOf(carlos, diego))
        lateinit var tarefa: Deferred<ResultadoGravacao>
        var ids = 0
        var devolveu: ResultadoGravacao? = null
        // O id do SEGUNDO cliente é pedido dentro da transação, com o primeiro já escrito: é aí que a gravação é cancelada.
        val cancelaNoMeio = ContatosImportacao(
            db, fonte, agora = { agora },
            novoId = {
                if (++ids == 2) tarefa.cancel()
                "no-meio-$ids"
            },
            onLeftWaiting = { avisos += it },
        )

        tarefa = async { cancelaNoMeio.gravar(escolhas).also { devolveu = it } }
        tarefa.join()

        assertTrue(tarefa.isCancelled)
        assertNull("o cancelamento é relançado: gravar não devolve nada (não vira Falhou)", devolveu)
        assertEquals("o segundo id foi mesmo pedido dentro da transação", 2, ids)
        // O contrato é "nada fica pela metade": ou os dois clientes foram gravados ou nenhum. QUAL dos dois é detalhe do Room (as
        // consultas dentro de uma transação não suspendem, então o cancelamento só é visto quando ela acaba e a transação vale inteira).
        val gravados = clientes.allClients().size
        assertTrue("nunca pela metade: os dois clientes ou nenhum (ficaram $gravados)", gravados == 0 || gravados == 2)
        assertTrue("o aviso do celular não sai de uma gravação cancelada", avisos.isEmpty())
        // A trava foi solta: repetir grava o que faltou e não duplica quem já estava.
        val repetida = cancelaNoMeio.gravar(escolhas) as ResultadoGravacao.Gravado
        assertEquals("repetir só cria quem não tinha sido gravado", 2 - gravados, repetida.recibo.clientesNovos)
        assertEquals(2, clientes.allClients().size)
    }

    @Test
    fun `F1b a maintenance that ended between the tap on Salvar and the write aborts the save and writes nothing`() {
        val escolhas = daTela(listOf(carlos), cliqueCliente(carlos))
        fonte.leitura = lidos(listOf(carlos))
        // A cópia de segurança termina de ser restaurada depois do toque (a agenda é lida depois dele) e antes da escrita.
        fonte.aoLer = { DataMaintenanceLock.notifyMaintenanceReset() }

        val r = runBlocking { importacao.gravar(escolhas) }

        assertSame("as escolhas eram do banco de antes", ResultadoGravacao.Falhou, r)
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
        assertTrue(avisos.isEmpty())
        fonte.aoLer = null
        assertEquals("o toque seguinte, já depois da manutenção, grava", 1, recibo(gravar(escolhas)).clientesNovos)
    }

    @Test
    fun `F1b a save during a maintenance writes nothing`() {
        val escolhas = daTela(listOf(carlos), cliqueCliente(carlos))
        fonte.leitura = lidos(listOf(carlos))

        val r = runBlocking { DataMaintenanceLock.withMaintenance { importacao.gravar(escolhas) } }

        assertSame(ResultadoGravacao.Falhou, r)
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())
        assertEquals("depois da manutenção o Salvar funciona", 1, recibo(gravar(escolhas)).clientesNovos)
    }

    @Test
    fun `F1b while it writes the save holds the processing lock, so no maintenance starts in the middle`() {
        var travado: Boolean? = null
        val observando = ContatosImportacao(
            db, fonte, agora = { agora },
            novoId = { travado = DataMaintenanceLock.processingMutex.isLocked; "id-observado" },
        )
        val escolhas = daTela(listOf(carlos), cliqueCliente(carlos))
        fonte.leitura = lidos(listOf(carlos))

        runBlocking { observando.gravar(escolhas) }

        assertEquals("a trava do robô estava segurada durante a escrita", true, travado)
        assertFalse("e foi solta no fim", DataMaintenanceLock.processingMutex.isLocked)
    }

    @Test
    fun `F1b an undo after a maintenance finished refuses and changes nothing`() {
        val recibo = importarElenco()
        val clientesAntes = runBlocking { clientes.allClients() }.sortedBy { it.id }
        val conversasAntes = runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId }
        // O recibo é de um banco que a cópia restaurada trocou (ou que "apagar dados" esvaziou).
        DataMaintenanceLock.notifyMaintenanceReset()

        val r = runBlocking { importacao.desfazer(recibo) }

        assertSame(ResultadoDesfazer.Falhou, r)
        assertNull("não vira 'desfeito'", recibo.desfeito)
        assertEquals(clientesAntes, runBlocking { clientes.allClients() }.sortedBy { it.id })
        assertEquals(conversasAntes, runBlocking { clientes.allMessagingBindings() }.sortedBy { it.conversationId })
    }

    @Test
    fun `F1b an undo run during a maintenance refuses and changes nothing`() {
        val recibo = importarElenco()
        val clientesAntes = runBlocking { clientes.allClients() }.sortedBy { it.id }

        val r = runBlocking { DataMaintenanceLock.withMaintenance { importacao.desfazer(recibo) } }

        assertSame(ResultadoDesfazer.Falhou, r)
        assertEquals(clientesAntes, runBlocking { clientes.allClients() }.sortedBy { it.id })
        assertNull(recibo.desfeito)
    }
}
