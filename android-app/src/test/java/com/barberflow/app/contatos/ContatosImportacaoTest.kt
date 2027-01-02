package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.recordUnsentConfirmationWarning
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
import java.time.ZoneId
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
    private fun daTela(contatos: List<ContatoCelular>, vararg marcas: Pair<ContatoCelular, MarcaContato>, truncado: Boolean = false): ContatosEscolhas = runBlocking {
        val lista = reconhecerContatos(contatos, clientes.allClients(), clientes.allMessagingBindings(), truncado)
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

        // O Gelo já tinha conversa: a conversa de verdade fica bloqueada. Como o telefone do cadastro dela é outro, ela pode ser de
        // outra pessoa com o mesmo nome: o contato escolhido também ganha o próprio marcador.
        val geloBloqueado = requireNotNull(runBlocking { dao.messagingBinding("wa:gelo") })
        assertTrue(geloBloqueado.blocked)
        assertTrue(isContactPreBlock(requireNotNull(runBlocking { dao.messagingBinding(preBlockId("k-gelo")) })))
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
            "a tela não diz que ele ainda não escreveu e conta de quem era a conversa",
            listOf(LinhaImportacao.ClienteNovo("Amigo João", "c-prov", ConversaDoNovo.LIGADA, conversaNoWhatsApp = "João")),
            recibo.linhas,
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
    fun `bloquear on the contact that has the provisional client refuses confirming it and blocks him in either order`() {
        for (agenda in listOf(listOf(joao, amigoJoao), listOf(amigoJoao, joao))) {
            val ordem = agenda.joinToString { it.nome }
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                val antes = cliente("c-prov", "João", "", source = "whatsapp", confirmado = false)
                runBlocking {
                    outroBanco.dao().saveClient(antes)
                    outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João", "c-prov"))
                    outroBanco.dao().saveConversation(sessao("wa:joao", "c-prov"))
                }
                val avisosLocais = mutableListOf<String>()
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "a1-${++sequencia}" }, onLeftWaiting = { avisosLocais += it })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(joao.chave to MarcaContato(TipoEscolha.BLOQUEAR), amigoJoao.chave to MarcaContato(TipoEscolha.CLIENTE)),
                    ),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(ordem, 1, recibo.clientesNovos)
                assertEquals(ordem, 1, recibo.bloqueados)
                assertEquals(ordem, 0, recibo.pulados)
                assertEquals("o provisório do João continua intacto ($ordem)", antes, runBlocking { outroBanco.dao().client("c-prov") })
                assertTrue("a conversa do João foi bloqueada ($ordem)", runBlocking { outroBanco.dao().messagingBinding("wa:joao") }!!.blocked)
                assertEquals(ordem, listOf("wa:joao"), avisosLocais)
                val amigo = runBlocking { outroBanco.clientesDao().allClients().single { it.id != "c-prov" } }
                assertEquals(ordem, "Amigo João", amigo.name)
                assertEquals(ordem, "(34) 99000-1111", amigo.phone)
                assertTrue(ordem, amigo.nameConfirmed)
                assertEquals(
                    ordem,
                    listOf(
                        LinhaImportacao.ClienteNovo("Amigo João", amigo.id, ConversaDoNovo.NAO_ESCREVEU),
                        LinhaImportacao.Bloqueado("João", jaEstava = false),
                    ),
                    recibo.linhas,
                )

                val previsao = runBlocking { imp.preverDesfazer(recibo) }
                val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
                assertEquals(ordem, previsao, efeito)
                assertEquals(ordem, listOf("Amigo João"), efeito.saem)
                assertEquals(ordem, listOf("João"), efeito.desbloqueados)
                assertEquals(ordem, listOf(antes), runBlocking { outroBanco.clientesDao().allClients() })
                assertFalse(ordem, runBlocking { outroBanco.dao().messagingBinding("wa:joao") }!!.blocked)
            } finally {
                outroBanco.close()
            }
        }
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
    fun `undo after a new appointment restores all four fields of the provisional client and keeps the appointment`() {
        semearJoaoProvisorio()
        val antes = cliente("c-prov", "João", "34990001111", source = "whatsapp", confirmado = false)
        runBlocking { dao.saveClient(antes) }
        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        runBlocking { dao.insertAppointment(horario("h-depois", "c-prov")) }
        assertEquals("(34) 99000-1111", runBlocking { dao.client("c-prov") }!!.phone)

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("João"), previsao.deixamDeSerClienteComHorario)
        assertTrue(previsao.ficamComoEstao.isEmpty())
        assertTrue(previsao.continuamSemTelefone.isEmpty())
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)

        assertEquals("todos os quatro campos voltam juntos, inclusive o telefone anterior", antes, runBlocking { dao.client("c-prov") })
        assertEquals("o horário novo fica", 1, runBlocking { clientes.appointmentRowCount("c-prov") })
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
            val sem = reconhecerContatos(listOf(andre, outro), emptyList(), emptyList(), truncado = false)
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
    fun `blocking a contact whose name belongs to a client with another phone also blocks the chosen person before writing`() {
        runBlocking {
            dao.saveClient(cliente("c-marcos", "Marcos Silva", "(34) 99555-1010"))
            dao.saveMessagingBinding(conversa("wa:marcos", "Marcos Silva", "c-marcos"))
        }
        val marcos = contato("k-marcos", "Marcos Silva", "(34) 98888-7777")
        val id = preBlockId("k-marcos")
        fonte.leitura = lidos(listOf(marcos))

        val primeiro = recibo(gravar(daTela(listOf(marcos), cliqueBloquear(marcos))))

        // O telefone do cadastro pode estar velho: a conversa continua bloqueada, como sempre.
        assertTrue(runBlocking { dao.messagingBinding("wa:marcos") }!!.blocked)
        // E a pessoa escolhida, que pode ser outra, tem o próprio bloqueio.
        assertTrue(runBlocking { dao.messagingBinding(id) }!!.blocked)
        assertEquals("um número só", 0, runBlocking { dao.inboundEventCount(variosEventKey(id)) })
        assertEquals("nada prova que são a mesma pessoa", 0, runBlocking { dao.inboundEventCount(juntoEventKey(id, "wa:marcos")) })
        assertEquals(listOf(LinhaImportacao.Bloqueado("Marcos Silva", jaEstava = false)), primeiro.linhas)

        desfazer(primeiro)
        assertFalse(runBlocking { dao.messagingBinding("wa:marcos") }!!.blocked)
        assertNull(runBlocking { dao.messagingBinding(id) })

        // Desbloquear à mão a conversa que já existia não solta a pessoa escolhida nos contatos.
        gravar(daTela(listOf(marcos), cliqueBloquear(marcos)))
        runBlocking { ClientesAcoes(db).desbloquear(listOf("wa:marcos", id), agora + 1L) }
        assertFalse(runBlocking { dao.messagingBinding("wa:marcos") }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(id) }!!.blocked)
    }

    @Test
    fun `blocking by name leaves no extra marker when the client phone is the contact one or is unknown`() {
        for ((sufixo, telefone, doContato) in listOf(
            Triple("igual", "34988887777", "(34) 98888-7777"),
            Triple("vazio", "", "(34) 98888-6666"),
        )) {
            runBlocking {
                dao.saveClient(cliente("c-$sufixo", "Marcos $sufixo", telefone, source = "whatsapp", confirmado = false))
                dao.saveMessagingBinding(conversa("wa:$sufixo", "Marcos $sufixo", "c-$sufixo"))
            }
            val marcos = contato("k-$sufixo", "Marcos $sufixo", doContato)
            fonte.leitura = lidos(listOf(marcos))

            gravar(daTela(listOf(marcos), cliqueBloquear(marcos)))

            assertTrue(sufixo, runBlocking { dao.messagingBinding("wa:$sufixo") }!!.blocked)
            assertNull(sufixo, runBlocking { dao.messagingBinding(preBlockId("k-$sufixo")) })
        }
    }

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
        val lista = runBlocking { reconhecerContatos(listOf(r1, r2, numerico), emptyList(), emptyList(), truncado = false) }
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
        // Monta a escolha antes do marcador existir (sem depender de reconhecerContatos ignorar marcadorPorNome quando !repetido)
        // para garantir que gravar() barra pelo nome mesmo quando a escolha chega da tela.
        val listaSemMarcador = reconhecerContatos(listOf(mae), emptyList(), emptyList(), truncado = false)
        val escolhas = ContatosEscolhas(
            escolhas = escolhasValidas(listaSemMarcador, mapOf(mae.chave to MarcaContato(TipoEscolha.CLIENTE))),
            completarTelefone = emptyList(),
        )
        assertEquals(1, escolhas.escolhas.size)
        runBlocking { dao.saveMessagingBinding(marcador(preBlockId("cliente:c-removido"), "Mãe")) }
        fonte.leitura = lidos(listOf(mae))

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
    fun `a save that went through with the screen closing still takes the warning out of the phone`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:gelo-1", "Distribuidora Gelo"))
        val escolhas = daTela(listOf(carlos, gelo), cliqueCliente(carlos), cliqueBloquear(gelo))
        fonte.leitura = lidos(listOf(carlos, gelo))
        lateinit var tarefa: Deferred<ResultadoGravacao>
        // O id da cliente é pedido dentro da transação, antes do bloqueio: a tela fecha ali.
        val fechando = ContatosImportacao(db, fonte, agora = { agora }, novoId = { tarefa.cancel(); "novo" }, onLeftWaiting = { avisos += it })
        tarefa = async(start = CoroutineStart.LAZY) { fechando.gravar(escolhas) }
        tarefa.join()
        assertTrue(tarefa.isCancelled)
        // Espera a transação solta (sem o conserto ela pode terminar depois): esta entra na fila do banco atrás dela.
        db.withTransaction { }
        assertTrue("o bloqueio foi gravado", dao.messagingBinding("wa:gelo-1")!!.blocked)
        assertEquals("o aviso da conversa bloqueada sai do celular", listOf("wa:gelo-1"), avisos.toList())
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

    // ------------------------------------------------------------------ aviso de bloqueio com conversa em outro contato

    @Test
    fun `blocking amigo joao warns when joao has an open conversation and leaves joao untouched`() {
        semearJoaoProvisorio()
        val conversaAntes = runBlocking { dao.messagingBinding("wa:joao") }
        val sessaoAntes = runBlocking { dao.conversation("wa:joao") }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(1, recibo.bloqueados)
        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            recibo.linhas,
        )
        val marcadorAmigo = requireNotNull(runBlocking { dao.messagingBinding(preBlockId("k-amigo")) })
        assertTrue(isContactPreBlock(marcadorAmigo))
        assertEquals("Amigo João", marcadorAmigo.displayLabel)
        assertEquals("a conversa do João continua intacta", conversaAntes, runBlocking { dao.messagingBinding("wa:joao") })
        assertFalse(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
        assertEquals("a sessão do João continua intacta", sessaoAntes, runBlocking { dao.conversation("wa:joao") })
        assertTrue(avisos.isEmpty())
    }

    @Test
    fun `blocking warns when the other contact with an open conversation has two numbers and shares one`() {
        semearJoaoProvisorio()
        val joaoDoisNumeros = contato("k-joao", "João", "(34) 3232-5000", "(34) 99000-1111")
        val agenda = listOf(amigoJoao, joaoDoisNumeros)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            recibo.linhas,
        )
        assertFalse(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
    }

    @Test
    fun `blocking gives no warning when the other contact conversation is already blocked`() {
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João", bloqueada = true)) }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            recibo.linhas,
        )
        assertNotNull(runBlocking { dao.messagingBinding(preBlockId("k-amigo")) })
    }

    @Test
    fun `blocking both amigo joao and joao in the same import gives no warning in either order`() {
        for (agenda in listOf(listOf(amigoJoao, joao), listOf(joao, amigoJoao))) {
            val ordem = agenda.joinToString { it.nome }
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João")) }
                val fonteLocal = FonteFalsa(lidos(agenda))
                val outraImportacao = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "ord-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(amigoJoao.chave to MarcaContato(TipoEscolha.BLOQUEAR), joao.chave to MarcaContato(TipoEscolha.BLOQUEAR)),
                    ),
                    completarTelefone = emptyList(),
                )

                val r = (runBlocking { outraImportacao.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(ordem, 2, r.bloqueados)
                val bloqueios = r.linhas.filterIsInstance<LinhaImportacao.Bloqueado>()
                assertEquals(ordem, 2, bloqueios.size)
                assertTrue("sem aviso quando o outro também foi bloqueado ($ordem): $bloqueios", bloqueios.all { it.outrosQueEscreveram.isEmpty() })
                assertTrue(ordem, runBlocking { outroBanco.dao().messagingBinding("wa:joao") }!!.blocked)
                assertTrue(ordem, isContactPreBlock(requireNotNull(runBlocking { outroBanco.dao().messagingBinding(preBlockId("k-amigo")) })))
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `blocking gives no warning when the other contact with the same number never wrote`() {
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            recibo.linhas,
        )
        assertNotNull(runBlocking { dao.messagingBinding(preBlockId("k-amigo")) })
    }

    @Test
    fun `blocking warns when the shared phone is written in different formats with plus 55`() {
        semearJoaoProvisorio()
        val amigoMais55 = contato("k-amigo", "Amigo João", "+55 34 99000-1111")
        val agenda = listOf(amigoMais55, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoMais55)), agenda))

        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            recibo.linhas,
        )
    }

    @Test
    fun `undo after blocking with a shared-number warning removes the marker and leaves joao conversation untouched`() {
        semearJoaoProvisorio()
        val conversaAntes = runBlocking { dao.messagingBinding("wa:joao") }
        val sessaoAntes = runBlocking { dao.conversation("wa:joao") }
        val agenda = listOf(amigoJoao, joao)
        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))
        assertEquals(listOf("João"), (recibo.linhas.single() as LinhaImportacao.Bloqueado).outrosQueEscreveram)

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertEquals(listOf("Amigo João"), efeito.desbloqueados)
        assertNull("o marcador foi apagado", runBlocking { dao.messagingBinding(preBlockId("k-amigo")) })
        assertEquals("a conversa do João não foi tocada", conversaAntes, runBlocking { dao.messagingBinding("wa:joao") })
        assertEquals("a sessão do João não foi tocada", sessaoAntes, runBlocking { dao.conversation("wa:joao") })
    }

    // ------------------------------------------------------------------ mesma pessoa duas vezes com mesmo nome e mesmo número

    @Test
    fun `same person twice with same name and same phone confirms the provisional client when picking one or both and undo gives it back`() {
        val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
        val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
        val agenda = listOf(joaoChip, joaoGoogle)
        val selecoes = listOf(
            "um só" to listOf(cliqueCliente(joaoChip)),
            "os dois" to listOf(cliqueCliente(joaoChip), cliqueCliente(joaoGoogle)),
        )
        for ((caso, marcas) in selecoes) {
            semearJoaoProvisorio()
            runBlocking { dao.insertAppointment(horario("h-prov", "c-prov")) }
            val antes = runBlocking { dao.client("c-prov") }

            val recibo = recibo(gravar(daTela(agenda, *marcas.toTypedArray()), agenda))

            val unico = runBlocking { clientes.allClients() }.singleOrNull()
            assertEquals("um cadastro só, o provisório ($caso)", "c-prov", unico?.id)
            assertTrue(caso, unico!!.nameConfirmed)
            assertEquals(caso, "(34) 99000-1111", unico.phone)
            assertEquals(caso, 1, runBlocking { clientes.appointmentRowCount("c-prov") })
            assertEquals(caso, "c-prov", runBlocking { dao.messagingBinding("wa:joao") }!!.clientId)
            assertEquals(caso, 1, recibo.clientesNovos)

            assertEquals(caso, listOf("João"), desfazer(recibo).deixamDeSerCliente)
            assertEquals("o provisório volta intacto ($caso)", listOf(antes), runBlocking { clientes.allClients() })
            db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
        }
    }

    @Test
    fun `same person twice with same name and same phone who never wrote creates one client with pending name`() {
        val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
        val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
        val agenda = listOf(joaoChip, joaoGoogle)

        val reciboDois = recibo(gravar(daTela(agenda, cliqueCliente(joaoChip), cliqueCliente(joaoGoogle)), agenda))
        assertEquals(1, reciboDois.clientesNovos)
        val unico = runBlocking { clientes.allClients() }.single()
        assertEquals("João", unico.name)
        assertEquals("nome pendente guardado", "João", origemDe(unico).nomeNoWhatsApp)
        desfazer(reciboDois)
        assertTrue(runBlocking { clientes.allClients() }.isEmpty())

        val reciboUm = recibo(gravar(daTela(agenda, cliqueCliente(joaoChip)), agenda))
        assertEquals(1, reciboUm.clientesNovos)
        assertEquals(0, reciboUm.pulados)
        assertEquals("João", origemDe(runBlocking { clientes.allClients() }.single()).nomeNoWhatsApp)
    }

    @Test
    fun `same person twice with same name and same phone both marked bloquear blocks once without homonym skip`() {
        val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
        val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
        val agenda = listOf(joaoChip, joaoGoogle)

        // Sem conversa: cria um único marcador e não recusa como homônimo.
        val reciboMarcador = recibo(gravar(daTela(agenda, cliqueBloquear(joaoChip), cliqueBloquear(joaoGoogle)), agenda))
        assertEquals(1, reciboMarcador.bloqueados)
        assertEquals(0, reciboMarcador.pulados)
        assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), reciboMarcador.linhas)
        assertEquals(1, runBlocking { clientes.contactPreBlocks() }.size)
        assertEquals(listOf("João"), desfazer(reciboMarcador).desbloqueados)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())

        // Com conversa real: bloqueia uma vez só e o desfazer desbloqueia.
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João")) }
        val reciboConversa = recibo(gravar(daTela(agenda, cliqueBloquear(joaoChip), cliqueBloquear(joaoGoogle)), agenda))
        assertEquals(1, reciboConversa.bloqueados)
        assertEquals(0, reciboConversa.pulados)
        assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), reciboConversa.linhas)
        assertTrue(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(listOf("João"), desfazer(reciboConversa).desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
    }

    /** As duas conversas não podem ser ligadas (qual delas?), mas são do cliente que acabou de nascer: o robô não pode ficar calado com ele. */
    @Test
    fun `cliente on one contact wins over bloquear on the other contact of the same person even with two open conversations`() {
        val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
        val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
        runBlocking {
            dao.saveMessagingBinding(conversa("wa:joao-1", "João"))
            dao.saveMessagingBinding(conversa("wa:joao-2", "João"))
        }
        val agenda = listOf(joaoGoogle, joaoChip)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(joaoGoogle), cliqueCliente(joaoChip)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(0, recibo.bloqueados)
        assertEquals(listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
        assertFalse(runBlocking { dao.messagingBinding("wa:joao-1") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:joao-2") }!!.blocked)
    }

    @Test
    fun `same name with different numbers or a contact with two numbers keeps homonym behavior`() {
        // Números diferentes: continua homônimo (não confirma provisório, sem nome pendente, Bloquear recusado).
        semearJoaoProvisorio()
        val diferentes = listOf(contato("k-j1", "João", "(34) 99000-1111"), contato("k-j2", "João", "(34) 99000-2222"))
        val recDif = runBlocking { reconhecerContatos(diferentes, clientes.allClients(), clientes.allMessagingBindings(), truncado = false) }
        assertTrue(recDif.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })
        val bloqueioDif = recibo(gravar(ContatosEscolhas(listOf(EscolhaContato(recDif[0], TipoEscolha.BLOQUEAR, null)), emptyList()), diferentes))
        assertEquals(listOf(MotivoPulo.NOME_REPETIDO), pulados(bloqueioDif).map { it.motivo })
        assertFalse(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)

        // Um deles com dois números: continua homônimo (sem nome pendente, Bloquear recusado).
        val comDoisNumeros = listOf(
            contato("k-p1", "Pedro", "(34) 99111-0001"),
            contato("k-p2", "Pedro", "(34) 99111-0001", "(34) 3232-5000"),
        )
        val recDois = runBlocking { reconhecerContatos(comDoisNumeros, clientes.allClients(), clientes.allMessagingBindings(), truncado = false) }
        assertTrue(recDois.all { it.nomeRepetido && !it.bloquearLiberado })
        val bloqueioDois = recibo(gravar(ContatosEscolhas(listOf(EscolhaContato(recDois[0], TipoEscolha.BLOQUEAR, null)), emptyList()), comDoisNumeros))
        assertEquals(listOf(MotivoPulo.NOME_REPETIDO), pulados(bloqueioDois).map { it.motivo })
        gravar(daTela(comDoisNumeros, cliqueCliente(comDoisNumeros[0])), comDoisNumeros)
        assertNull("homônimo não guarda nome pendente", origemDe(requireNotNull(clientePorNome("Pedro"))).nomeNoWhatsApp)
    }

    @Test
    fun `contact or provisional client without area code against two different area codes stays homonym`() {
        // Contato sem DDD junto com dois contatos do mesmo nome em DDDs diferentes: continua homônimo.
        semearJoaoProvisorio()
        val tresDdds = listOf(
            contato("k-j0", "João", "99000-1111"),
            contato("k-j1", "João", "(34) 99000-1111"),
            contato("k-j2", "João", "(11) 99000-1111"),
        )
        val recTres = runBlocking { reconhecerContatos(tresDdds, clientes.allClients(), clientes.allMessagingBindings(), truncado = false) }
        assertTrue(recTres.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })
        val bloqTres = recibo(gravar(ContatosEscolhas(listOf(EscolhaContato(recTres[0], TipoEscolha.BLOQUEAR, null)), emptyList()), tresDdds))
        assertEquals(listOf(MotivoPulo.NOME_REPETIDO), pulados(bloqTres).map { it.motivo })

        // Cliente provisório sem DDD contra dois contatos do mesmo nome com DDDs diferentes: continua homônimo.
        runBlocking {
            dao.saveClient(cliente("c-pedro-prov", "Pedro", "99222-3333", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa("wa:pedro", "Pedro", "c-pedro-prov"))
        }
        val doisDdds = listOf(
            contato("k-p1", "Pedro", "(34) 99222-3333"),
            contato("k-p2", "Pedro", "(11) 99222-3333"),
        )
        val recPedro = runBlocking { reconhecerContatos(doisDdds, clientes.allClients(), clientes.allMessagingBindings(), truncado = false) }
        assertTrue(recPedro.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })
    }

    // ------------------------------------------------------------------ cantos do provisório pelo número, vez, desfazer e resultado

    @Test
    fun `provisorio by phone is refused when only one of the two numbers has an area code`() {
        val amigoSemDdd = contato("k-amigo", "Amigo João", "99000-1111")
        val joaoSemDdd = contato("k-joao", "João", "99000-1111")
        val casos = listOf(
            "escolhido sem DDD" to (listOf(amigoSemDdd, joao) to amigoSemDdd),
            "provisório sem DDD" to (listOf(amigoJoao, joaoSemDdd) to amigoJoao),
        )
        for ((caso, par) in casos) {
            val (agenda, escolhido) = par
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                val antes = cliente("c-prov", "João", "", source = "whatsapp", confirmado = false)
                runBlocking {
                    outroBanco.dao().saveClient(antes)
                    outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João", "c-prov"))
                    outroBanco.dao().saveConversation(sessao("wa:joao", "c-prov"))
                }
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "ddd-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(lista, mapOf(escolhido.chave to MarcaContato(TipoEscolha.CLIENTE))),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso, 1, recibo.clientesNovos)
                assertEquals("provisório intocado ($caso)", antes, runBlocking { outroBanco.dao().client("c-prov") })
                val novo = runBlocking { outroBanco.clientesDao().allClients().single { it.id != "c-prov" } }
                assertEquals(caso, "Amigo João", novo.name)
                assertEquals(
                    caso,
                    listOf(LinhaImportacao.ClienteNovo("Amigo João", novo.id, ConversaDoNovo.NAO_ESCREVEU)),
                    recibo.linhas,
                )
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `provisorio by phone is refused when another contact with a real conversation has the same number even with null provisorioId`() {
        // Caso 1: homônimo na agenda com conversa de verdade (provisorioId dele é nulo).
        val marcos1 = contato("k-m1", "Marcos", "(34) 99000-1111")
        val marcos2 = contato("k-m2", "Marcos", "(34) 98888-2222")
        // Caso 2: contato com duas conversas de verdade com o mesmo nome (provisorioId dele é nulo).
        val pedro = contato("k-pedro", "Pedro", "(34) 99000-1111")

        val cenarios = listOf(
            "homônimo com conversa" to Pair(
                listOf(amigoJoao, joao, marcos1, marcos2),
                listOf(conversa("wa:marcos", "Marcos")),
            ),
            "duas conversas com o nome" to Pair(
                listOf(amigoJoao, joao, pedro),
                listOf(conversa("wa:pedro-1", "Pedro"), conversa("wa:pedro-2", "Pedro")),
            ),
        )
        for ((caso, setup) in cenarios) {
            val (agenda, extras) = setup
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                val antes = cliente("c-prov", "João", "", source = "whatsapp", confirmado = false)
                runBlocking {
                    outroBanco.dao().saveClient(antes)
                    outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João", "c-prov"))
                    outroBanco.dao().saveConversation(sessao("wa:joao", "c-prov"))
                    for (b in extras) outroBanco.dao().saveMessagingBinding(b)
                }
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "a3-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(lista, mapOf(amigoJoao.chave to MarcaContato(TipoEscolha.CLIENTE))),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso, 1, recibo.clientesNovos)
                assertEquals("com outro contato com conversa no número, o provisório não muda ($caso)", antes, runBlocking { outroBanco.dao().client("c-prov") })
                val novo = runBlocking { outroBanco.clientesDao().allClients().single { it.id != "c-prov" } }
                assertEquals(caso, "Amigo João", novo.name)
                assertEquals(
                    caso,
                    listOf(LinhaImportacao.ClienteNovo("Amigo João", novo.id, ConversaDoNovo.NAO_ESCREVEU)),
                    recibo.linhas,
                )
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `provisorio by phone is refused when the contacts list is truncated but the rest of the import still runs`() {
        semearJoaoProvisorio()
        val antes = runBlocking { dao.client("c-prov") }!!
        val agenda = listOf(amigoJoao, joao, carlos)
        val escolhas = daTela(agenda, cliqueCliente(amigoJoao), cliqueCliente(carlos))
        fonte.leitura = lidos(agenda, truncado = true)

        val recibo = recibo(gravar(escolhas))

        assertEquals(2, recibo.clientesNovos)
        assertEquals("o provisório do João não é confirmado pelo número quando a agenda veio cortada", antes, runBlocking { dao.client("c-prov") })
        val amigo = requireNotNull(clientePorNome("Amigo João"))
        assertTrue(amigo.id != "c-prov")
        assertNotNull("o resto da importação continua", clientePorNome("Carlos Mendes"))
        assertEquals(
            listOf(
                LinhaImportacao.ClienteNovo("Amigo João", amigo.id, ConversaDoNovo.NAO_ESCREVEU),
                LinhaImportacao.ClienteNovo("Carlos Mendes", clientePorNome("Carlos Mendes")!!.id, ConversaDoNovo.NAO_ESCREVEU),
            ),
            recibo.linhas,
        )

        // Confirmar o próprio contato do provisório continua funcionando mesmo com a agenda cortada.
        desfazer(recibo)
        val escolhasProprio = daTela(agenda, cliqueCliente(joao))
        fonte.leitura = lidos(agenda, truncado = true)
        val reciboProprio = recibo(gravar(escolhasProprio))
        assertEquals(1, reciboProprio.clientesNovos)
        assertEquals(true, runBlocking { dao.client("c-prov") }!!.nameConfirmed)
        assertEquals(listOf(LinhaImportacao.ClienteNovo("João", "c-prov", ConversaDoNovo.LIGADA)), reciboProprio.linhas)
    }

    @Test
    fun `vez gives conversation priority only when the conversation can actually be linked`() {
        val rafael1 = contato("k-r1", "Rafael", "(34) 99000-1111")
        val rafael2 = contato("k-r2", "Rafael", "(34) 98888-2222")
        val pedro = contato("k-pedro", "Pedro", "(34) 99000-1111")
        val lucas = contato("k-lucas", "Lucas", "(34) 99000-1111")

        val cenarios = listOf(
            "nome repetido na agenda" to Triple(
                listOf(rafael1, amigoJoao, rafael2),
                rafael1,
                { banco: AppDatabase ->
                    runBlocking {
                        banco.dao().saveMessagingBinding(conversa("wa:rafael", "Rafael"))
                        banco.dao().saveMessagingBinding(conversa("wa:amigo", "Amigo João"))
                    }
                },
            ),
            "duas conversas com o mesmo nome" to Triple(
                listOf(pedro, amigoJoao),
                pedro,
                { banco: AppDatabase ->
                    runBlocking {
                        banco.dao().saveMessagingBinding(conversa("wa:pedro-1", "Pedro"))
                        banco.dao().saveMessagingBinding(conversa("wa:pedro-2", "Pedro"))
                        banco.dao().saveMessagingBinding(conversa("wa:amigo", "Amigo João"))
                    }
                },
            ),
            "conversa já ligada a outro cliente" to Triple(
                listOf(lucas, amigoJoao),
                lucas,
                { banco: AppDatabase ->
                    runBlocking {
                        banco.dao().saveClient(cliente("c-lucas-real", "Lucas Antigo", "(34) 97777-0000"))
                        banco.dao().saveMessagingBinding(conversa("wa:lucas", "Lucas", "c-lucas-real"))
                        banco.dao().saveMessagingBinding(conversa("wa:amigo", "Amigo João"))
                    }
                },
            ),
        )

        for ((caso, setup) in cenarios) {
            val (agenda, naoLigavel, semear) = setup
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                semear(outroBanco)
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "vez-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(naoLigavel.chave to MarcaContato(TipoEscolha.CLIENTE), amigoJoao.chave to MarcaContato(TipoEscolha.CLIENTE)),
                    ),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso, 1, recibo.clientesNovos)
                val criado = runBlocking { outroBanco.clientesDao().allClients().single { it.name == "Amigo João" } }
                assertEquals("quem tem conversa ligável vence mesmo vindo depois ($caso)", criado.id, runBlocking { outroBanco.dao().messagingBinding("wa:amigo") }!!.clientId)
                assertEquals(
                    caso,
                    listOf(naoLigavel.nome to MotivoPulo.JA_E_CLIENTE),
                    pulados(recibo).map { it.nome to it.motivo },
                )
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `undo after a new appointment gives the provisional client back whole, or leaves him as a client when the owner edited him`() {
        // Caso 1: nada editado pela dona -> voltam juntos os quatro campos, horário novo fica, e os textos dizem a verdade.
        semearJoaoProvisorio()
        val antes = runBlocking { dao.client("c-prov") }!!
        val agenda = listOf(amigoJoao, joao)
        val recibo1 = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))
        runBlocking { dao.insertAppointment(horario("h-novo-1", "c-prov")) }

        val previsao1 = runBlocking { importacao.preverDesfazer(recibo1) }
        assertEquals(listOf("Amigo João"), previsao1.deixamDeSerClienteComHorario)
        assertEquals(
            "Sai 1 cliente. Amigo João deixa de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfazerTexto(previsao1),
        )
        val efeito1 = desfazer(recibo1)
        assertEquals(previsao1, efeito1)
        assertEquals(
            "Amigo João deixou de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfeitoTexto(efeito1),
        )
        assertEquals("voltam nome, telefone, origem e confirmação juntos", antes, runBlocking { dao.client("c-prov") })
        assertEquals("o horário novo fica", 1, runBlocking { clientes.appointmentRowCount("c-prov") })

        // Caso 2: a dona mudou o telefone depois da importação -> o cadastro é dela: fica como está.
        val recibo2 = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))
        runBlocking {
            dao.insertAppointment(horario("h-novo-2", "c-prov"))
            clientes.updateClientPhone("c-prov", "(34) 98888-7777")
        }
        val comoADonaDeixou2 = runBlocking { dao.client("c-prov") }
        val efeito2 = desfazer(recibo2)
        assertTrue(efeito2.deixamDeSerClienteComHorario.isEmpty())
        assertEquals(comoADonaDeixou2, runBlocking { dao.client("c-prov") })
        assertEquals(2, runBlocking { clientes.appointmentRowCount("c-prov") })

        // Caso 3: a dona mudou o nome depois da importação -> só o telefone sai; o robô não pode perguntar o nome de novo.
        runBlocking { dao.saveClient(antes) }
        val recibo3 = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))
        runBlocking {
            dao.insertAppointment(horario("h-novo-3", "c-prov"))
            dao.saveClient(dao.client("c-prov")!!.copy(name = "João Pedro"))
        }
        val comoADonaDeixou3 = runBlocking { dao.client("c-prov") }!!
        val efeito3 = desfazer(recibo3)
        assertEquals(listOf("João Pedro"), efeito3.continuamSemTelefone)
        assertTrue(comoADonaDeixou3.nameConfirmed)
        assertEquals(comoADonaDeixou3.copy(phone = ""), runBlocking { dao.client("c-prov") })
        assertEquals(3, runBlocking { clientes.appointmentRowCount("c-prov") })
    }

    @Test
    fun `result line names who wrote on WhatsApp only when the confirmed provisional belonged to another contact`() {
        semearJoaoProvisorio()
        val agenda = listOf(amigoJoao, joao)

        val reciboOutro = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))
        assertEquals(
            listOf(LinhaImportacao.ClienteNovo("Amigo João", "c-prov", ConversaDoNovo.LIGADA, conversaNoWhatsApp = "João")),
            reciboOutro.linhas,
        )

        desfazer(reciboOutro)
        val reciboProprio = recibo(gravar(daTela(agenda, cliqueCliente(joao)), agenda))
        assertEquals(
            "no próprio contato fica como hoje (sem outro nome)",
            listOf(LinhaImportacao.ClienteNovo("João", "c-prov", ConversaDoNovo.LIGADA, conversaNoWhatsApp = null)),
            reciboProprio.linhas,
        )
    }

    @Test
    fun `amigo joao with his own unlinked conversation and only him chosen leaves joao provisional untouched`() {
        semearJoaoProvisorio()
        val provAntes = runBlocking { dao.client("c-prov") }!!
        val conversaJoaoAntes = runBlocking { dao.messagingBinding("wa:joao") }!!
        val sessaoJoaoAntes = runBlocking { dao.conversation("wa:joao") }!!
        runBlocking { dao.saveMessagingBinding(conversa("wa:amigo", "Amigo João")) }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(amigoJoao)), agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals("o provisório do João não muda", provAntes, runBlocking { dao.client("c-prov") })
        assertEquals("a conversa do João não muda", conversaJoaoAntes, runBlocking { dao.messagingBinding("wa:joao") })
        assertEquals("a sessão do João não muda", sessaoJoaoAntes, runBlocking { dao.conversation("wa:joao") })
        val amigo = requireNotNull(clientePorNome("Amigo João"))
        assertTrue(amigo.id != "c-prov")
        assertEquals("a própria conversa do Amigo João foi ligada a ele", amigo.id, runBlocking { dao.messagingBinding("wa:amigo") }!!.clientId)
        assertEquals(
            listOf(LinhaImportacao.ClienteNovo("Amigo João", amigo.id, ConversaDoNovo.LIGADA, conversaNoWhatsApp = null)),
            recibo.linhas,
        )
    }

    @Test
    fun `contacts without repeated phone numbers behave identically to before`() {
        semearElenco()
        semearJoaoProvisorio()
        val paulo = contato("k-paulo", "Paulo Freitas", "(34) 99876-1122")
        runBlocking { dao.saveMessagingBinding(conversa("wa:paulo", "Paulo Freitas")) }
        val agendaSemRepetidos = listOf(carlos, diego, gelo, gustavo, joao, mae, paulo)
        val joaoAntes = runBlocking { dao.client("c-prov") }!!

        val recibo = recibo(
            gravar(
                daTela(
                    agendaSemRepetidos,
                    cliqueCliente(carlos),
                    cliqueCliente(joao),
                    cliqueCliente(paulo),
                    cliqueBloquear(gelo),
                    cliqueBloquear(mae),
                ),
                agendaSemRepetidos,
            ),
        )

        assertEquals(3, recibo.clientesNovos)
        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(2, recibo.bloqueados)
        assertEquals(0, recibo.pulados)
        val linhasClientes = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>()
        assertTrue("nenhum contato sem número repetido traz conversa de outro nome", linhasClientes.all { it.conversaNoWhatsApp == null })
        assertEquals(
            listOf(
                LinhaImportacao.ClienteNovo("João", "c-prov", ConversaDoNovo.LIGADA),
                LinhaImportacao.ClienteNovo("Paulo Freitas", clientePorNome("Paulo Freitas")!!.id, ConversaDoNovo.LIGADA),
                LinhaImportacao.ClienteNovo("Carlos Mendes", clientePorNome("Carlos Mendes")!!.id, ConversaDoNovo.NAO_ESCREVEU),
            ),
            linhasClientes,
        )
        assertEquals(
            listOf(LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177")),
            recibo.linhas.filterIsInstance<LinhaImportacao.TelefoneCompletado>(),
        )
        assertEquals(
            listOf(
                LinhaImportacao.Bloqueado("Distribuidora Gelo", jaEstava = false),
                LinhaImportacao.Bloqueado("Mãe", jaEstava = false),
            ),
            recibo.linhas.filterIsInstance<LinhaImportacao.Bloqueado>(),
        )

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)
        assertEquals(listOf("Carlos Mendes"), efeito.saem)
        assertEquals(listOf("João"), efeito.deixamDeSerCliente)
        assertTrue(efeito.deixamDeSerClienteComHorario.isEmpty())
        assertEquals(listOf("Paulo Freitas", "Gustavo Reis"), efeito.continuamSemTelefone)
        assertEquals(listOf("Distribuidora Gelo", "Mãe"), efeito.desbloqueados)
        assertEquals(joaoAntes, runBlocking { dao.client("c-prov") })
        assertNull(clientePorNome("Carlos Mendes"))
        assertEquals("", runBlocking { dao.client("c-gustavo") }!!.phone)
    }

    // ------------------------------------------------------------------ acertos da revisão

    @Test
    fun `blocking does not warn about another contact whose name is repeated across different people`() {
        runBlocking { dao.saveMessagingBinding(conversa("wa:joao", "João")) }
        val joaoOutro = contato("k-joao-2", "João", "(34) 98888-2222")
        val agenda = listOf(amigoJoao, joao, joaoOutro)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(
            "homônimo de verdade: não se sabe qual João escreveu, então não avisa por ele",
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            recibo.linhas,
        )

        // Mas se os dois "João" são a mesma pessoa (mesmo número), não é homônimo e o aviso continua valendo.
        desfazer(recibo)
        val joaoMesmo = contato("k-joao-2", "João", "+55 34 99000-1111")
        val agendaMesmaPessoa = listOf(amigoJoao, joao, joaoMesmo)
        val reciboMesmaPessoa = recibo(gravar(daTela(agendaMesmaPessoa, cliqueBloquear(amigoJoao)), agendaMesmaPessoa))
        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            reciboMesmaPessoa.linhas,
        )
    }

    @Test
    fun `blocking a contact with its own open unlinked conversation still blocks when another contact with the same phone becomes a client`() {
        for (agenda in listOf(listOf(amigoJoao, joao), listOf(joao, amigoJoao))) {
            val ordem = agenda.joinToString { it.nome }
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João")) }
                val avisosLocais = mutableListOf<String>()
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "conv-${++sequencia}" }, onLeftWaiting = { avisosLocais += it })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(amigoJoao.chave to MarcaContato(TipoEscolha.CLIENTE), joao.chave to MarcaContato(TipoEscolha.BLOQUEAR)),
                    ),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(ordem, 1, recibo.clientesNovos)
                assertEquals(ordem, 1, recibo.bloqueados)
                assertEquals(ordem, 0, recibo.pulados)
                assertTrue("a conversa própria do João foi bloqueada ($ordem)", runBlocking { outroBanco.dao().messagingBinding("wa:joao") }!!.blocked)
                assertEquals(ordem, listOf("wa:joao"), avisosLocais)
                val amigo = runBlocking { outroBanco.clientesDao().allClients() }.single()
                assertEquals(ordem, "Amigo João", amigo.name)
                assertEquals(ordem, "(34) 99000-1111", amigo.phone)
                assertEquals(
                    ordem,
                    listOf(
                        LinhaImportacao.ClienteNovo("Amigo João", amigo.id, ConversaDoNovo.NAO_ESCREVEU),
                        LinhaImportacao.Bloqueado("João", jaEstava = false),
                    ),
                    recibo.linhas,
                )

                val previsao = runBlocking { imp.preverDesfazer(recibo) }
                val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
                assertEquals(ordem, previsao, efeito)
                assertEquals(ordem, listOf("Amigo João"), efeito.saem)
                assertEquals(ordem, listOf("João"), efeito.desbloqueados)
                assertTrue(ordem, runBlocking { outroBanco.clientesDao().allClients() }.isEmpty())
                assertFalse(ordem, runBlocking { outroBanco.dao().messagingBinding("wa:joao") }!!.blocked)
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `blocking exception does not apply when the conversation belongs to a confirmed client or was linked in this import`() {
        // Caso 1: a conversa do João pertence a um cliente confirmado (outro telefone).
        runBlocking {
            dao.saveClient(cliente("c-confirmado", "João Confirmado", "(34) 98888-7777"))
            dao.saveMessagingBinding(conversa("wa:joao", "João", "c-confirmado"))
        }
        val agendaConfirmado = listOf(amigoJoao, joao)
        val reciboConfirmado = recibo(gravar(daTela(agendaConfirmado, cliqueCliente(amigoJoao), cliqueBloquear(joao)), agendaConfirmado))
        assertEquals(1, reciboConfirmado.clientesNovos)
        assertEquals(0, reciboConfirmado.bloqueados)
        assertEquals(listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(reciboConfirmado).map { it.nome to it.motivo })
        assertFalse("conversa de cliente confirmado não é bloqueada", runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)

        // Caso 2: a conversa do João (sem cliente) foi ligada ao cliente criado NESTA importação (dois contatos da mesma pessoa).
        val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
        val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
        for (agenda in listOf(listOf(joaoChip, joaoGoogle), listOf(joaoGoogle, joaoChip))) {
            val ordem = agenda.joinToString { it.chave }
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { outroBanco.dao().saveMessagingBinding(conversa("wa:joao", "João")) }
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "lig-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(joaoChip.chave to MarcaContato(TipoEscolha.CLIENTE), joaoGoogle.chave to MarcaContato(TipoEscolha.BLOQUEAR)),
                    ),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(ordem, 1, recibo.clientesNovos)
                assertEquals(ordem, 0, recibo.bloqueados)
                assertEquals(ordem, listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(recibo).map { it.nome to it.motivo })
                val conversaDepois = requireNotNull(runBlocking { outroBanco.dao().messagingBinding("wa:joao") })
                assertFalse("conversa ligada nesta importação não é bloqueada ($ordem)", conversaDepois.blocked)
                assertEquals(ordem, runBlocking { outroBanco.clientesDao().allClients() }.single().id, conversaDepois.clientId)
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `undo says only the conversation stays when the only new appointment was cancelled and still protects cancelled history`() {
        // Caso 1: provisório cujo único horário novo foi cancelado -> deixa de ser cliente sem dizer que o horário continua.
        semearJoaoProvisorio()
        val reciboCancelado = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        runBlocking { dao.insertAppointment(horario("h-canc", "c-prov").copy(status = "CANCELLED")) }

        val previsaoCancelado = runBlocking { importacao.preverDesfazer(reciboCancelado) }
        assertEquals(listOf("João"), previsaoCancelado.deixamDeSerCliente)
        assertTrue("horário cancelado não anuncia que o horário continua", previsaoCancelado.deixamDeSerClienteComHorario.isEmpty())
        assertEquals(previsaoCancelado, desfazer(reciboCancelado))

        // Caso 2: o horário que já existia foi cancelado, mas um NOVO horário confirmado entrou depois -> o horário continua.
        runBlocking { dao.insertAppointment(horario("h-antes", "c-prov")) }
        val reciboTroca = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        runBlocking {
            dao.updateAppointment(horario("h-antes", "c-prov").copy(status = "CANCELLED"))
            dao.insertAppointment(horario("h-novo", "c-prov"))
        }

        val previsaoTroca = runBlocking { importacao.preverDesfazer(reciboTroca) }
        assertEquals(listOf("João"), previsaoTroca.deixamDeSerClienteComHorario)
        assertTrue(previsaoTroca.deixamDeSerCliente.isEmpty())
        assertEquals(previsaoTroca, desfazer(reciboTroca))

        // Caso 3: cliente novo (não provisório) com horário cancelado ainda é protegido de ser apagado (histórico).
        val reciboNovo = recibo(gravar(daTela(listOf(carlos), cliqueCliente(carlos)), listOf(carlos)))
        val carlosId = requireNotNull(clientePorNome("Carlos Mendes")).id
        runBlocking { dao.insertAppointment(horario("h-carlos-canc", carlosId).copy(status = "CANCELLED")) }

        val previsaoNovo = runBlocking { importacao.preverDesfazer(reciboNovo) }
        assertTrue("cliente com histórico cancelado não sai do banco", previsaoNovo.saem.isEmpty())
        assertEquals(listOf("Carlos Mendes"), previsaoNovo.continuamSemTelefone)
        assertEquals(previsaoNovo, desfazer(reciboNovo))
        val carlosDepois = requireNotNull(runBlocking { dao.client(carlosId) })
        assertEquals("", carlosDepois.phone)
    }

    @Test
    fun `undo restores the previous phone when the owner edited a confirmed provisional client that already had one`() {
        semearJoaoProvisorio()
        val antes = cliente("c-prov", "João", "34990001111", source = "whatsapp", confirmado = false)
        runBlocking { dao.saveClient(antes) }
        val recibo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao)), listOf(joao)))
        assertEquals("(34) 99000-1111", runBlocking { dao.client("c-prov") }!!.phone)

        // A dona editou o nome do cliente depois da importação, mas deixou o telefone trazido dos contatos.
        runBlocking { dao.saveClient(dao.client("c-prov")!!.copy(name = "João Pedro")) }

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("João Pedro"), previsao.ficamComoEstao)
        assertTrue(previsao.continuamSemTelefone.isEmpty())
        assertTrue(previsao.deixamDeSerCliente.isEmpty())
        assertTrue(previsao.deixamDeSerClienteComHorario.isEmpty())
        assertEquals("só olhar não muda o telefone", "(34) 99000-1111", runBlocking { dao.client("c-prov") }!!.phone)

        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        val depois = requireNotNull(runBlocking { dao.client("c-prov") })
        assertEquals("volta o telefone que o provisório já tinha, nunca o vazio", "34990001111", depois.phone)
        assertEquals("João Pedro", depois.name)
        assertTrue(depois.nameConfirmed)
    }

    @Test
    fun `duplicate contacts of the same person completing a whatsapp client phone produce no skipped row`() {
        runBlocking {
            dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
        }
        val g1 = contato("k-g1", "Gustavo Reis", "(34) 99402-1177")
        val g2 = contato("k-g2", "gustavo  REIS", "+55 34 99402-1177")
        val agenda = listOf(g1, g2)

        val recibo = recibo(gravar(daTela(agenda), agenda))

        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, recibo.pulados)
        assertTrue("contato duplicado da mesma pessoa não gera linha de pulado", pulados(recibo).isEmpty())
        assertEquals(
            listOf(LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177")),
            recibo.linhas,
        )
        assertEquals("(34) 99402-1177", runBlocking { dao.client("c-gustavo") }!!.phone)
    }

    // ------------------------------------------------------------------ DDD diferente, ramal e aviso no ramo da conversa

    @Test
    fun `import does not skip a contact from another area code when typed without area code and normalized with its own`() {
        val mariaSp = contato("k-maria-sp", "Maria SP", "(11) 99877-1203")
        val mariaMg = ContatoCelular(2L, "k-maria-mg", "Maria MG", listOf(NumeroContato("99877-1203", "+5534998771203", Phone.TYPE_MOBILE, null)))

        for (agenda in listOf(listOf(mariaSp, mariaMg), listOf(mariaMg, mariaSp))) {
            val ordem = agenda.joinToString { it.nome }
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                val fonteLocal = FonteFalsa(lidos(agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "ddd-imp-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(
                        lista,
                        mapOf(mariaSp.chave to MarcaContato(TipoEscolha.CLIENTE), mariaMg.chave to MarcaContato(TipoEscolha.CLIENTE)),
                    ),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals("os dois DDDs viram clientes ($ordem)", 2, recibo.clientesNovos)
                assertEquals(ordem, 0, recibo.pulados)
                assertEquals(ordem, setOf("Maria SP", "Maria MG"), runBlocking { outroBanco.clientesDao().allClients() }.map { it.name }.toSet())
            } finally {
                outroBanco.close()
            }
        }

        // Mesmo DDD (um pelo normalizado) continua pulando o segundo como JA_E_CLIENTE.
        val mariaMgExplicit = contato("k-maria-mg-2", "Maria MG 2", "(34) 99877-1203")
        val agendaMesmoDdd = listOf(mariaMgExplicit, mariaMg)
        val reciboMesmoDdd = recibo(gravar(daTela(agendaMesmoDdd, cliqueCliente(mariaMgExplicit), cliqueCliente(mariaMg)), agendaMesmoDdd))
        assertEquals(1, reciboMesmoDdd.clientesNovos)
        assertEquals(listOf("Maria MG" to MotivoPulo.JA_E_CLIENTE), pulados(reciboMesmoDdd).map { it.nome to it.motivo })

        // Ramal após vírgula: deduplica na importação mas grava o texto original com ramal sem cortar.
        val escRamal = contato("k-esc-1", "Escritório Ramal", "011 3245-6789,12")
        val escSemRamal = contato("k-esc-2", "Escritório Direto", "(11) 3245-6789")
        val agendaRamal = listOf(escRamal, escSemRamal)
        val reciboRamal = recibo(gravar(daTela(agendaRamal, cliqueCliente(escRamal), cliqueCliente(escSemRamal)), agendaRamal))
        assertEquals(1, reciboRamal.clientesNovos)
        assertEquals(listOf("Escritório Direto" to MotivoPulo.JA_E_CLIENTE), pulados(reciboRamal).map { it.nome to it.motivo })
        assertEquals("011 3245-6789,12", requireNotNull(clientePorNome("Escritório Ramal")).phone)
    }

    @Test
    fun `blocking a contact with its own open conversation warns when another contact with the same phone already wrote`() {
        runBlocking {
            dao.saveMessagingBinding(conversa("wa:amigo", "Amigo João"))
            dao.saveMessagingBinding(conversa("wa:joao", "João"))
        }
        val agenda = listOf(amigoJoao, joao)

        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(amigoJoao)), agenda))

        assertEquals(1, recibo.bloqueados)
        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            recibo.linhas,
        )
        assertTrue("a conversa própria foi bloqueada", runBlocking { dao.messagingBinding("wa:amigo") }!!.blocked)
        assertFalse("a conversa do outro contato continua aberta", runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
        assertTrue("ramo da conversa não cria marcador", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(listOf("wa:amigo"), avisos)

        val efeito = desfazer(recibo)
        assertEquals(listOf("Amigo João"), efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding("wa:amigo") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:joao") }!!.blocked)
    }

    @Test
    fun `blocking a contact with its own conversation does not warn about itself, blocked, homonym, already-blocked or another area code`() {
        val amigoNorm34 = ContatoCelular(1L, "k-amigo", "Amigo João", listOf(NumeroContato("99000-1111", "+5534990001111", Phone.TYPE_MOBILE, null)))
        val joaoDdd11 = contato("k-joao", "João", "(11) 99000-1111")
        val joaoHomonimo = contato("k-joao-2", "João", "(34) 98888-2222")

        class CasoNegativo(
            val nome: String,
            val agenda: List<ContatoCelular>,
            val conversasIniciais: List<MessagingBindingEntity>,
            val keysParaBloquear: Set<String>,
            val esperado: List<LinhaImportacao.Bloqueado>,
        )

        val casos = listOf(
            CasoNegativo(
                nome = "a própria conversa bloqueada não conta como outro",
                agenda = listOf(amigoJoao, joao),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João")),
                keysParaBloquear = setOf(amigoJoao.chave),
                esperado = listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            ),
            CasoNegativo(
                nome = "outro contato já bloqueado não avisa",
                agenda = listOf(amigoJoao, joao),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João"), conversa("wa:joao", "João", bloqueada = true)),
                keysParaBloquear = setOf(amigoJoao.chave),
                esperado = listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            ),
            CasoNegativo(
                nome = "outro contato homônimo não avisa",
                agenda = listOf(amigoJoao, joao, joaoHomonimo),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João"), conversa("wa:joao", "João")),
                keysParaBloquear = setOf(amigoJoao.chave),
                esperado = listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            ),
            CasoNegativo(
                nome = "ambos bloqueados na mesma importação não avisam",
                agenda = listOf(amigoJoao, joao),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João"), conversa("wa:joao", "João")),
                keysParaBloquear = setOf(amigoJoao.chave, joao.chave),
                esperado = listOf(
                    LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList()),
                    LinhaImportacao.Bloqueado("João", jaEstava = false, outrosQueEscreveram = emptyList()),
                ),
            ),
            CasoNegativo(
                nome = "conversa própria já bloqueada não avisa",
                agenda = listOf(amigoJoao, joao),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João", bloqueada = true), conversa("wa:joao", "João")),
                keysParaBloquear = setOf(amigoJoao.chave),
                esperado = listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = true, outrosQueEscreveram = emptyList())),
            ),
            CasoNegativo(
                nome = "outro contato de DDD diferente via normalizado não avisa",
                agenda = listOf(amigoNorm34, joaoDdd11),
                conversasIniciais = listOf(conversa("wa:amigo", "Amigo João"), conversa("wa:joao", "João")),
                keysParaBloquear = setOf(amigoNorm34.chave),
                esperado = listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = emptyList())),
            ),
        )

        for (caso in casos) {
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { caso.conversasIniciais.forEach { outroBanco.dao().saveMessagingBinding(it) } }
                val fonteLocal = FonteFalsa(lidos(caso.agenda))
                val imp = ContatosImportacao(outroBanco, fonteLocal, agora = { agora }, novoId = { "neg-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(caso.agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(
                    escolhas = escolhasValidas(lista, caso.keysParaBloquear.associateWith { MarcaContato(TipoEscolha.BLOQUEAR) }),
                    completarTelefone = emptyList(),
                )

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso.nome, caso.esperado, recibo.linhas)
                assertTrue(caso.nome, runBlocking { outroBanco.clientesDao().contactPreBlocks() }.isEmpty())
            } finally {
                outroBanco.close()
            }
        }
    }

    // ------------------------------------------------------------------ bloqueio de quem escreveu antes de ser salvo nos contatos

    @Test
    fun `unsaved number writes, is saved and blocked on import, robot stays silent and undo restores`() {
        configurarRobo()
        val chat = "wa:" + "a".repeat(64)
        val mensagens = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagens, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "tel-${++sequencia}" }, onLeftWaiting = { avisos += it })

        // 1. Número não salvo escreve: conversa nasce com o telefone como rótulo e cliente provisório.
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "+55 34 99877-1203", listOf(OperationalEvent("e1", "Oi", relogio, false))),
                )
            },
        )
        assertEquals(1, mensagens.sent.size)
        val antes = requireNotNull(runBlocking { dao.messagingBinding(chat) })
        assertEquals("+55 34 99877-1203", antes.displayLabel)
        assertFalse(antes.blocked)
        val sessaoAntes = requireNotNull(runBlocking { dao.conversation(chat) })

        // 2. Dona salva nos contatos como "João" e bloqueia na importação: a conversa é bloqueada na hora, sem marcador.
        val joaoSalvo = contato("k-joao-salvo", "João", "(34) 99877-1203")
        relogio += 5_000L
        fonte.leitura = lidos(listOf(joaoSalvo))
        val recibo = (runBlocking { imp.gravar(daTela(listOf(joaoSalvo), cliqueBloquear(joaoSalvo))) } as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.bloqueados)
        assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), recibo.linhas)
        assertTrue("conversa real bloqueada na importação", runBlocking { dao.messagingBinding(chat) }!!.blocked)
        assertTrue("nenhum marcador criado", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertNull("sessão limpa ao bloquear", runBlocking { dao.conversation(chat) })
        assertEquals(listOf(chat), avisos)

        // 3. João escreve de novo (agora salvo como "João"): robô não responde.
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(
                    OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "João", listOf(OperationalEvent("e2", "Tem horário?", relogio, false))),
                )
            },
        )
        assertEquals("robô continua calado", 1, mensagens.sent.size)
        assertTrue(runBlocking { dao.messagingBinding(chat) }!!.blocked)

        // 4. Desfazer devolve a conversa e a prévia diz o mesmo que o efeito.
        relogio += 5_000L
        val previsao = runBlocking { imp.preverDesfazer(recibo) }
        val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(previsao, efeito)
        assertEquals(listOf("João"), efeito.desbloqueados)
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding(chat) }!!.blocked)
        assertEquals(sessaoAntes, runBlocking { dao.conversation(chat) })

        // Depois de desfazer, uma nova mensagem volta a receber resposta.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "João", listOf(OperationalEvent("e3", "Carlos", relogio, false))),
                )
            },
        )
        assertEquals(2, mensagens.sent.size)
    }

    @Test
    fun `blocking by phone handles WhatsApp invisible marks and normalized contact area code`() {
        val chat = "wa:" + "b".repeat(64)
        runBlocking { dao.saveMessagingBinding(conversa(chat, "\u202A+55\u00A034\u00A099877-1203\u202C")) }
        val joaoNorm = ContatoCelular(1L, "k-joao-norm", "João", listOf(NumeroContato("99877-1203", "+5534998771203", Phone.TYPE_MOBILE, null)))
        fonte.leitura = lidos(listOf(joaoNorm))

        val recibo = recibo(gravar(daTela(listOf(joaoNorm), cliqueBloquear(joaoNorm))))

        assertEquals(1, recibo.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding(chat) }!!.blocked)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(listOf(chat), avisos)
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)
        assertEquals(listOf("João"), efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chat) }!!.blocked)
    }

    @Test
    fun `blocking a contact with two numbers by phone label also marks the name for the other number and undo gives both back`() {
        val chat = "wa:" + "f".repeat(64)
        val doisNumeros = contato("k-dois", "João", "(34) 99877-1203", "(34) 98811-4455")
        for (jaBloqueada in listOf(false, true)) {
            val banco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { banco.dao().saveMessagingBinding(conversa(chat, "+55 34 99877-1203", bloqueada = jaBloqueada)) }
                val imp = ContatosImportacao(banco, FonteFalsa(lidos(listOf(doisNumeros))), agora = { agora }, novoId = { "dois-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(listOf(doisNumeros), banco.clientesDao().allClients(), banco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(escolhasValidas(lista, mapOf(doisNumeros.chave to MarcaContato(TipoEscolha.BLOQUEAR))), emptyList())

                val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), r.linhas)
                assertTrue(runBlocking { banco.dao().messagingBinding(chat) }!!.blocked)
                assertEquals("quem escrever do outro número também fica calado", listOf(preBlockId(doisNumeros.chave)),
                    runBlocking { banco.clientesDao().contactPreBlocks() }.map { it.conversationId })

                val previsao = runBlocking { imp.preverDesfazer(r) }
                val efeito = (runBlocking { imp.desfazer(r) } as ResultadoDesfazer.Desfeito).efeito
                assertEquals(previsao, efeito)
                assertEquals(if (jaBloqueada) emptyList() else listOf("João"), efeito.desbloqueados)
                assertEquals(if (jaBloqueada) listOf("João") else emptyList(), efeito.desbloqueadosEmParte)
                assertTrue(efeito.seguemBloqueados.isEmpty())
                assertTrue(runBlocking { banco.clientesDao().contactPreBlocks() }.isEmpty())
                assertEquals("só volta o que esta importação bloqueou", jaBloqueada, runBlocking { banco.dao().messagingBinding(chat) }!!.blocked)
            } finally {
                banco.close()
            }
        }
    }

    @Test
    fun `blocking by phone accepts the special hyphens some phones put in the number`() {
        for ((i, hifen) in listOf("\u2010", "\u2011").withIndex()) {
            val chat = "wa:" + "$i".repeat(64)
            val alvo = contato("k-hifen-$i", "Pessoa $i", "(34) 99877-120$i")
            runBlocking { dao.saveMessagingBinding(conversa(chat, "+55 34 99877${hifen}120$i")) }

            assertEquals(1, recibo(gravar(daTela(listOf(alvo), cliqueBloquear(alvo)), listOf(alvo))).bloqueados)

            assertTrue(runBlocking { dao.messagingBinding(chat) }!!.blocked)
            assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
        }
    }

    @Test
    fun `different or missing area code in phone label never blocks the conversation and creates a marker`() {
        val casos = listOf(
            "DDD diferente explícito" to Pair(
                "+55 11 99877-1203",
                contato("k-joao", "João", "(34) 99877-1203"),
            ),
            "DDD diferente via normalizado" to Pair(
                "+55 11 99877-1203",
                ContatoCelular(1L, "k-joao", "João", listOf(NumeroContato("99877-1203", "+5534998771203", Phone.TYPE_MOBILE, null))),
            ),
            "rótulo sem DDD" to Pair(
                "99877-1203",
                contato("k-joao", "João", "(34) 99877-1203"),
            ),
            "contato sem DDD" to Pair(
                "+55 34 99877-1203",
                contato("k-joao", "João", "99877-1203"),
            ),
            "nenhum dos dois com DDD" to Pair(
                "99877-1203",
                contato("k-joao", "João", "99877-1203"),
            ),
        )

        for ((caso, par) in casos) {
            val (rotulo, alvo) = par
            val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                val chat = "wa:" + "c".repeat(64)
                runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chat, rotulo)) }
                val avisosLocais = mutableListOf<String>()
                val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(listOf(alvo))), agora = { agora }, novoId = { "ddd-${++sequencia}" }, onLeftWaiting = { avisosLocais += it })
                val lista = runBlocking {
                    reconhecerContatos(listOf(alvo), outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(escolhasValidas(lista, mapOf(alvo.chave to MarcaContato(TipoEscolha.BLOQUEAR))), emptyList())

                val recibo = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso, 1, recibo.bloqueados)
                assertFalse("conversa não é bloqueada ($caso)", runBlocking { outroBanco.dao().messagingBinding(chat) }!!.blocked)
                val marcador = requireNotNull(runBlocking { outroBanco.dao().messagingBinding(preBlockId(alvo.chave)) })
                assertTrue("cria marcador ($caso)", isContactPreBlock(marcador))
                assertEquals(caso, "João", marcador.displayLabel)
                assertTrue(caso, avisosLocais.isEmpty())

                val previsao = runBlocking { imp.preverDesfazer(recibo) }
                val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
                assertEquals(caso, previsao, efeito)
                assertEquals(caso, listOf("João"), efeito.desbloqueados)
                assertNull(caso, runBlocking { outroBanco.dao().messagingBinding(preBlockId(alvo.chave)) })
                assertFalse(caso, runBlocking { outroBanco.dao().messagingBinding(chat) }!!.blocked)
            } finally {
                outroBanco.close()
            }
        }
    }

    @Test
    fun `two marked contacts sharing a phone do not use the phone unless they are the same person`() {
        val chat = "wa:" + "d".repeat(64)

        // Caso 1: Amigo João (Cliente) + João (Bloquear) com o mesmo número -> não são a mesma pessoa: não usa o telefone, Cliente vence.
        runBlocking { dao.saveMessagingBinding(conversa(chat, "+55 34 99000-1111")) }
        val agendaDiferentes = listOf(amigoJoao, joao)
        val reciboClienteVence = recibo(gravar(daTela(agendaDiferentes, cliqueCliente(amigoJoao), cliqueBloquear(joao)), agendaDiferentes))
        assertEquals(1, reciboClienteVence.clientesNovos)
        assertEquals(0, reciboClienteVence.bloqueados)
        assertEquals(listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(reciboClienteVence).map { it.nome to it.motivo })
        assertFalse("conversa do telefone não é bloqueada quando outro marcado virou cliente", runBlocking { dao.messagingBinding(chat) }!!.blocked)

        // Caso 2: Amigo João (Bloquear) + João (Bloquear) com o mesmo número -> todos são Bloquear: bloqueia a conversa uma vez e o desfazer avisa sobre os dois.
        val bancoDoisBloquear = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            runBlocking { bancoDoisBloquear.dao().saveMessagingBinding(conversa(chat, "+55 34 99000-1111")) }
            val avisosLocais = mutableListOf<String>()
            val imp = ContatosImportacao(
                bancoDoisBloquear, FonteFalsa(lidos(agendaDiferentes)), agora = { agora }, novoId = { "conf-${++sequencia}" },
                onLeftWaiting = { avisosLocais += it },
            )
            val lista = runBlocking {
                reconhecerContatos(agendaDiferentes, bancoDoisBloquear.clientesDao().allClients(), bancoDoisBloquear.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(
                escolhasValidas(lista, mapOf(amigoJoao.chave to MarcaContato(TipoEscolha.BLOQUEAR), joao.chave to MarcaContato(TipoEscolha.BLOQUEAR))),
                emptyList(),
            )
            val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            assertEquals(2, r.bloqueados)
            assertEquals(
                listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false), LinhaImportacao.Bloqueado("João", jaEstava = false)),
                r.linhas,
            )
            assertTrue("todos os marcados no número são Bloquear: bloqueia a conversa", runBlocking { bancoDoisBloquear.dao().messagingBinding(chat) }!!.blocked)
            assertTrue(runBlocking { bancoDoisBloquear.clientesDao().contactPreBlocks() }.isEmpty())
            assertEquals("avisa a conversa bloqueada uma vez só", listOf(chat), avisosLocais)

            val previsao = runBlocking { imp.preverDesfazer(r) }
            val efeito = (runBlocking { imp.desfazer(r) } as ResultadoDesfazer.Desfeito).efeito
            assertEquals(previsao, efeito)
            assertEquals(listOf("Amigo João", "João"), efeito.desbloqueados)
            assertTrue(efeito.seguemBloqueados.isEmpty())
            assertTrue(efeito.desbloqueadosEmParte.isEmpty())
            val solta = requireNotNull(runBlocking { bancoDoisBloquear.dao().messagingBinding(chat) })
            assertFalse(solta.blocked)
            assertEquals("solta a conversa uma vez só", agora, solta.automationSince)
        } finally {
            bancoDoisBloquear.close()
        }

        // Caso 3: Mesma pessoa salva duas vezes (mesmo nome e mesmo número único), ambos marcados Bloquear -> usa o telefone uma vez.
        val bancoMesmaPessoa = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val joaoChip = contato("k-joao-chip", "João", "(34) 99000-1111")
            val joaoGoogle = contato("k-joao-google", "João", "+55 34 99000-1111")
            val agendaMesma = listOf(joaoChip, joaoGoogle)
            runBlocking { bancoMesmaPessoa.dao().saveMessagingBinding(conversa(chat, "+55 34 99000-1111")) }
            val imp = ContatosImportacao(bancoMesmaPessoa, FonteFalsa(lidos(agendaMesma)), agora = { agora }, novoId = { "same-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(agendaMesma, bancoMesmaPessoa.clientesDao().allClients(), bancoMesmaPessoa.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(
                escolhasValidas(lista, mapOf(joaoChip.chave to MarcaContato(TipoEscolha.BLOQUEAR), joaoGoogle.chave to MarcaContato(TipoEscolha.BLOQUEAR))),
                emptyList(),
            )
            val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            assertEquals(1, r.bloqueados)
            assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), r.linhas)
            assertTrue(runBlocking { bancoMesmaPessoa.dao().messagingBinding(chat) }!!.blocked)
            assertTrue(runBlocking { bancoMesmaPessoa.clientesDao().contactPreBlocks() }.isEmpty())
            val previsao = runBlocking { imp.preverDesfazer(r) }
            val efeito = (runBlocking { imp.desfazer(r) } as ResultadoDesfazer.Desfeito).efeito
            assertEquals(previsao, efeito)
            assertEquals(listOf("João"), efeito.desbloqueados)
            assertFalse(runBlocking { bancoMesmaPessoa.dao().messagingBinding(chat) }!!.blocked)
        } finally {
            bancoMesmaPessoa.close()
        }
    }

    @Test
    fun `temConversaPropriaAberta uses the phone label when only the blocked contact is marked and rejects confirmed client conversations`() {
        val chatTel = "wa:" + "e".repeat(64)
        val gustavoMesmoTel = contato("k-gustavo", "Gustavo Reis", "(34) 99000-1111")
        val agenda = listOf(gustavoMesmoTel, joao)

        // Caso 1: Gustavo (não marcado, entra via completarTelefone) grava o telefone no cliente dele;
        // João (único marcado) tem conversa própria aberta pelo rótulo de telefone (sem cliente) -> ainda bloqueia.
        runBlocking {
            dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
            dao.saveMessagingBinding(conversa(chatTel, "+55 34 99000-1111"))
        }
        val reciboAberta = recibo(gravar(daTela(agenda, cliqueBloquear(joao)), agenda))
        assertEquals(1, reciboAberta.telefonesCompletados)
        assertEquals(1, reciboAberta.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding(chatTel) }!!.blocked)

        // Caso 2: a conversa com rótulo de telefone pertence a um cliente confirmado -> temConversaPropriaAberta recusa e pula como JA_E_CLIENTE.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            runBlocking {
                outroBanco.dao().saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
                outroBanco.dao().saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
                outroBanco.dao().saveClient(cliente("c-conf", "Outro Confirmado", "(34) 98888-7777"))
                outroBanco.dao().saveMessagingBinding(conversa(chatTel, "+55 34 99000-1111", "c-conf"))
            }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(agenda)), agora = { agora }, novoId = { "prop-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(agenda, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(
                escolhas = escolhasValidas(lista, mapOf(joao.chave to MarcaContato(TipoEscolha.BLOQUEAR))),
                completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
            )
            val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            assertEquals(1, r.telefonesCompletados)
            assertEquals(0, r.bloqueados)
            assertEquals(listOf("João" to MotivoPulo.JA_E_CLIENTE), pulados(r).map { it.nome to it.motivo })
            assertFalse(runBlocking { outroBanco.dao().messagingBinding(chatTel) }!!.blocked)
        } finally {
            outroBanco.close()
        }
    }

    @Test
    fun `undo of a materialized marker never unblocks a conversation that was already blocked before the import`() {
        val chatX = "wa:" + "1".repeat(64)
        val chatY = "wa:" + "2".repeat(64)
        val joaoDois = contato("k-joao-dois", "João", "(34) 99877-1203", "(34) 98811-4455")
        runBlocking { dao.saveMessagingBinding(conversa(chatX, "+55 34 99877-1203", bloqueada = true)) }

        // Bloqueia João (números X e Y): X já estava bloqueada, nasce o marcador para Y.
        val recibo = recibo(gravar(daTela(listOf(joaoDois), cliqueBloquear(joaoDois)), listOf(joaoDois)))
        assertEquals(listOf(preBlockId(joaoDois.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        val bindings = ConversationBindings(db)
        runBlocking {
            // X escreve e o rótulo vira "João" (segue bloqueada); Y escreve, consome o marcador e nasce bloqueada.
            bindings.observe(chatX, "João", agora + 10_000L)
            bindings.observe(chatY, "João", agora + 20_000L)
            assertEquals("João", dao.messagingBinding(chatX)!!.displayLabel)
            assertTrue(dao.messagingBinding(chatX)!!.blocked)
            assertTrue(dao.messagingBinding(chatY)!!.blocked)
            assertTrue(clientes.contactPreBlocks().isEmpty())
            // A dona desbloqueia Y à mão antes de tocar em Desfazer.
            assertTrue(bindings.unblock(chatY, agora + 30_000L))
        }

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertTrue("conversa que já estava bloqueada antes da importação nunca é solta", runBlocking { dao.messagingBinding(chatX) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chatY) }!!.blocked)
        assertTrue(efeito.desbloqueados.isEmpty())
        assertTrue(efeito.seguemBloqueados.isEmpty())
    }

    @Test
    fun `undo never puts the same name in both desbloqueados and seguemBloqueados when only part stays blocked`() {
        val chatX = "wa:" + "6".repeat(64)
        val joaoDois = contato("k-joao-dois", "João", "(34) 99877-1203", "(34) 98811-4455")
        runBlocking { dao.saveMessagingBinding(conversa(chatX, "+55 34 99877-1203", bloqueada = false)) }

        // Bloqueia chatX (gera foto) e cria o marcador para o segundo número.
        val recibo = recibo(gravar(daTela(listOf(joaoDois), cliqueBloquear(joaoDois)), listOf(joaoDois)))
        assertEquals(1, recibo.bloqueios.size)
        assertEquals(1, runBlocking { clientes.contactPreBlocks() }.size)

        // A dona desbloqueia e bloqueia chatX de novo: a foto de chatX não pode voltar, mas o marcador ainda é apagado.
        runBlocking {
            ConversationBindings(db).unblock(chatX, 20_000L)
            ConversationBindings(db).block(chatX)
        }

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertTrue("se parte segue bloqueada, o nome não pode aparecer em desbloqueados", efeito.desbloqueados.isEmpty())
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertEquals(listOf("João"), efeito.desbloqueadosEmParte)
        assertTrue("o marcador ainda é apagado", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertTrue("a conversa alterada continua bloqueada", runBlocking { dao.messagingBinding(chatX) }!!.blocked)
        assertEquals(
            "1 contato é desbloqueado em parte. João volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(previsao),
        )
        assertEquals(
            "João volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(efeito),
        )
    }

    @Test
    fun `blocking a contact with two numbers creates no marker when every number already has a reached phone-label conversation`() {
        val chat1 = "wa:" + "3".repeat(64)
        val chat2 = "wa:" + "4".repeat(64)
        val joaoDois = contato("k-joao-dois", "João", "(34) 99877-1203", "(34) 98811-4455")
        runBlocking {
            dao.saveMessagingBinding(conversa(chat1, "+55 34 99877-1203"))
            dao.saveMessagingBinding(conversa(chat2, "+55 34 98811-4455"))
        }

        val recibo = recibo(gravar(daTela(listOf(joaoDois), cliqueBloquear(joaoDois)), listOf(joaoDois)))

        assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), recibo.linhas)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertTrue("todos os números já têm conversa alcançada: nenhum marcador sobra", runBlocking { clientes.contactPreBlocks() }.isEmpty())

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)
        assertEquals(listOf("João"), efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chat2) }!!.blocked)

        // Com um terceiro número ainda sem conversa, o marcador continua sendo criado.
        val joaoTres = contato("k-joao-tres", "João", "(34) 99877-1203", "(34) 98811-4455", "(34) 97700-9988")
        val reciboTres = recibo(gravar(daTela(listOf(joaoTres), cliqueBloquear(joaoTres)), listOf(joaoTres)))
        assertEquals(listOf(LinhaImportacao.Bloqueado("João", jaEstava = false)), reciboTres.linhas)
        assertEquals(listOf(preBlockId(joaoTres.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })
    }

    @Test
    fun `many marked contacts block only the conversation of the matching phone and a shared phone blocks none`() {
        val chatTel = "wa:" + "5".repeat(64)
        val alvo = contato("k-alvo", "João Alvo", "(34) 99877-1203", "(34) 98811-4455")
        val outros = (1..9).map { i -> contato("k-outro-$i", "Contato $i", "(34) 99100-000$i") }
        val agenda = listOf(alvo) + outros
        runBlocking { dao.saveMessagingBinding(conversa(chatTel, "+55 34 99877-1203")) }

        val marcas = agenda.map { cliqueBloquear(it) }.toTypedArray()
        val recibo = recibo(gravar(daTela(agenda, *marcas), agenda))

        assertEquals(10, recibo.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding(chatTel) }!!.blocked)

        // Com outro marcado como Cliente no mesmo número da conversa, o conflito continua sendo detectado.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val conflitante = contato("k-conf", "Outro Nome", "(34) 99877-1203")
            val agendaConflito = agenda + conflitante
            runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chatTel, "+55 34 99877-1203")) }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(agendaConflito)), agora = { agora }, novoId = { "custo-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(agendaConflito, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val marcasConflito = agenda.associate { it.chave to MarcaContato(TipoEscolha.BLOQUEAR) } +
                (conflitante.chave to MarcaContato(TipoEscolha.CLIENTE))
            val escolhas = ContatosEscolhas(
                escolhasValidas(lista, marcasConflito),
                emptyList(),
            )

            val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

            assertEquals(1, r.clientesNovos)
            assertEquals(9, r.bloqueados)
            assertEquals(listOf("João Alvo" to MotivoPulo.JA_E_CLIENTE), pulados(r).map { it.nome to it.motivo })
            assertFalse("conflito com Cliente nos marcados continua impedindo bloquear pelo telefone", runBlocking { outroBanco.dao().messagingBinding(chatTel) }!!.blocked)
        } finally {
            outroBanco.close()
        }
    }

    @Test
    fun `undo of a materialized marker never unblocks a pre-blocked conversation when the contact was saved without area code`() {
        val chatX = "wa:" + "7".repeat(64)
        val chatY = "wa:" + "8".repeat(64)
        val brunoSemDdd = contato("k-bruno-sem-ddd", "Bruno", "99412-3301", "98722-5510")

        // Caso 1: a dona desbloqueia Y à mão antes de desfazer -> X (já bloqueada antes, não alcançada sem DDD) nunca é solta.
        // Como o contato sem DDD tem dois números sem conversa alcançada, o marcador carrega varios: e sobrevive a Y até o desfazer.
        runBlocking { dao.saveMessagingBinding(conversa(chatX, "+55 34 99412-3301", bloqueada = true)) }
        val recibo1 = recibo(gravar(daTela(listOf(brunoSemDdd), cliqueBloquear(brunoSemDdd)), listOf(brunoSemDdd)))
        val idMarcadorBruno = preBlockId(brunoSemDdd.chave)
        assertEquals(listOf(idMarcadorBruno), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(idMarcadorBruno)) })
        val bindings = ConversationBindings(db)
        runBlocking {
            bindings.observe(chatX, "Bruno", agora + 10_000L)
            bindings.observe(chatY, "Bruno", agora + 20_000L)
            assertTrue(dao.messagingBinding(chatX)!!.blocked)
            assertTrue(dao.messagingBinding(chatY)!!.blocked)
            assertEquals(listOf(idMarcadorBruno), clientes.contactPreBlocks().map { it.conversationId })
            assertTrue(bindings.unblock(chatY, agora + 30_000L))
        }
        val previsao1 = runBlocking { importacao.preverDesfazer(recibo1) }
        val efeito1 = desfazer(recibo1)
        assertEquals(previsao1, efeito1)
        assertTrue("conversa já bloqueada antes da importação nunca é solta", runBlocking { dao.messagingBinding(chatX) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chatY) }!!.blocked)
        assertTrue("o marcador sobrevivente é apagado pelo desfazer", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(idMarcadorBruno)) })
        assertTrue(efeito1.desbloqueados.isEmpty())
        assertEquals(listOf("Bruno"), efeito1.desbloqueadosEmParte)
        assertTrue(efeito1.seguemBloqueados.isEmpty())

        // Caso 2: Y segue bloqueada -> desfazer solta só Y, apaga o marcador e varios:, mantém X bloqueada e anuncia desbloqueio parcial.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chatX, "+55 34 99412-3301", bloqueada = true)) }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(listOf(brunoSemDdd))), agora = { agora }, novoId = { "sddd-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(listOf(brunoSemDdd), outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(escolhasValidas(lista, mapOf(brunoSemDdd.chave to MarcaContato(TipoEscolha.BLOQUEAR))), emptyList())
            val recibo2 = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            val bindings2 = ConversationBindings(outroBanco)
            runBlocking {
                bindings2.observe(chatX, "Bruno", agora + 10_000L)
                bindings2.observe(chatY, "Bruno", agora + 20_000L)
            }

            val previsao2 = runBlocking { imp.preverDesfazer(recibo2) }
            val efeito2 = (runBlocking { imp.desfazer(recibo2) } as ResultadoDesfazer.Desfeito).efeito
            assertEquals(previsao2, efeito2)
            assertTrue(runBlocking { outroBanco.dao().messagingBinding(chatX) }!!.blocked)
            assertFalse("só a conversa nascida do marcador volta", runBlocking { outroBanco.dao().messagingBinding(chatY) }!!.blocked)
            assertTrue(runBlocking { outroBanco.clientesDao().contactPreBlocks() }.isEmpty())
            assertEquals(0, runBlocking { outroBanco.dao().inboundEventCount(variosEventKey(idMarcadorBruno)) })
            assertTrue(efeito2.desbloqueados.isEmpty())
            assertTrue(efeito2.seguemBloqueados.isEmpty())
            assertEquals(listOf("Bruno"), efeito2.desbloqueadosEmParte)
        } finally {
            outroBanco.close()
        }
    }

    @Test
    fun `undo after blocking a single-number contact without area code never says the person returns when a pre-blocked conversation got his name`() {
        val chatX = "wa:" + "9".repeat(64)
        val renatoSemDdd = contato("k-renato-sem-ddd", "Renato", "99601-4422")
        runBlocking { dao.saveMessagingBinding(conversa(chatX, "+55 34 99601-4422", bloqueada = true)) }

        val recibo = recibo(gravar(daTela(listOf(renatoSemDdd), cliqueBloquear(renatoSemDdd)), listOf(renatoSemDdd)))
        assertEquals(listOf(preBlockId(renatoSemDdd.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        // A conversa já bloqueada escreve com o nome do contato: segue bloqueada e o marcador continua lá.
        runBlocking { ConversationBindings(db).observe(chatX, "Renato", agora + 10_000L) }
        assertEquals("Renato", runBlocking { dao.messagingBinding(chatX) }!!.displayLabel)
        assertTrue(runBlocking { dao.messagingBinding(chatX) }!!.blocked)

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertTrue("não pode dizer que a pessoa volta a ser atendida", efeito.desbloqueados.isEmpty())
        assertTrue("um número só: não existe outro número que volta", efeito.desbloqueadosEmParte.isEmpty())
        assertEquals(listOf("Renato"), efeito.seguemBloqueados)
        assertTrue("o marcador gravado é apagado", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertTrue("a conversa já bloqueada continua bloqueada", runBlocking { dao.messagingBinding(chatX) }!!.blocked)
        assertFalse(ContatosTextos.desfazerTexto(previsao).contains("volta a receber resposta"))
        assertFalse(ContatosTextos.desfeitoTexto(efeito).contains("volta a receber resposta"))
        assertTrue(ContatosTextos.desfazerTexto(previsao).contains("continua bloqueado"))
        assertTrue(ContatosTextos.desfeitoTexto(efeito).contains("continua bloqueado"))
    }

    @Test
    fun `undo reports partial unblock when one conversation returns and another stays blocked`() {
        val chat1 = "wa:" + "a".repeat(63) + "1"
        val chat2 = "wa:" + "a".repeat(63) + "2"
        val diegoDois = contato("k-diego-dois", "Diego", "(34) 99510-2001", "(34) 99510-2002")
        runBlocking {
            dao.saveMessagingBinding(conversa(chat1, "+55 34 99510-2001", bloqueada = false))
            dao.saveMessagingBinding(conversa(chat2, "+55 34 99510-2002", bloqueada = true))
        }

        val recibo = recibo(gravar(daTela(listOf(diegoDois), cliqueBloquear(diegoDois)), listOf(diegoDois)))
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chat2) }!!.blocked)

        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertFalse("a conversa bloqueada nesta importação volta", runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue("a conversa que já estava bloqueada continua bloqueada", runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertTrue(efeito.desbloqueados.isEmpty())
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertEquals(listOf("Diego"), efeito.desbloqueadosEmParte)
        assertEquals(
            "1 contato é desbloqueado em parte. Diego volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(previsao),
        )
        assertEquals(
            "Diego volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(efeito),
        )
    }

    @Test
    fun `two different contacts marked bloquear sharing a phone unblock once with a client and report accurately when changed`() {
        val chat = "wa:" + "b".repeat(63) + "1"
        val amigoLucas = contato("k-amigo-lucas", "Amigo Lucas", "(34) 99333-1122")
        val lucas = contato("k-lucas", "Lucas", "(34) 99333-1122")

        // Caso 1: conversa ligada a um cliente provisório (mesmo clientId no grupo) -> solta uma vez só e avisa sobre os dois.
        runBlocking {
            dao.saveClient(cliente("c-lucas-prov", "Contato", "", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa(chat, "+55 34 99333-1122", "c-lucas-prov"))
        }
        val agenda1 = listOf(amigoLucas, lucas)
        val recibo1 = recibo(gravar(daTela(agenda1, cliqueBloquear(amigoLucas), cliqueBloquear(lucas)), agenda1))
        assertEquals(listOf(chat), avisos)
        assertEquals(
            listOf(LinhaImportacao.Bloqueado("Amigo Lucas", jaEstava = false), LinhaImportacao.Bloqueado("Lucas", jaEstava = false)),
            recibo1.linhas,
        )
        val previsao1 = runBlocking { importacao.preverDesfazer(recibo1) }
        val efeito1 = desfazer(recibo1)
        assertEquals(previsao1, efeito1)
        assertEquals(listOf("Amigo Lucas", "Lucas"), efeito1.desbloqueados)
        assertTrue(efeito1.seguemBloqueados.isEmpty())
        val depois1 = requireNotNull(runBlocking { dao.messagingBinding(chat) })
        assertFalse(depois1.blocked)
        assertEquals("a foto duplicada não bloqueia nem restaura duas vezes", agora, depois1.automationSince)

        // Caso 2: um deles tem segundo número (gera marcador) e a conversa compartilhada foi alterada -> parcial para um, segue para o outro.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val amigoLucasDois = contato("k-amigo-lucas-2", "Amigo Lucas", "(34) 99333-1122", "(34) 98222-3344")
            val agenda2 = listOf(amigoLucasDois, lucas)
            runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chat, "+55 34 99333-1122")) }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(agenda2)), agora = { agora }, novoId = { "comp-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(agenda2, outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(
                escolhasValidas(lista, mapOf(amigoLucasDois.chave to MarcaContato(TipoEscolha.BLOQUEAR), lucas.chave to MarcaContato(TipoEscolha.BLOQUEAR))),
                emptyList(),
            )
            val recibo2 = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            assertEquals(listOf(preBlockId(amigoLucasDois.chave)), runBlocking { outroBanco.clientesDao().contactPreBlocks() }.map { it.conversationId })
            runBlocking {
                ConversationBindings(outroBanco).unblock(chat, 20_000L)
                ConversationBindings(outroBanco).block(chat)
            }

            val previsao2 = runBlocking { imp.preverDesfazer(recibo2) }
            val efeito2 = (runBlocking { imp.desfazer(recibo2) } as ResultadoDesfazer.Desfeito).efeito
            assertEquals(previsao2, efeito2)
            assertTrue(efeito2.desbloqueados.isEmpty())
            assertEquals(listOf("Amigo Lucas"), efeito2.desbloqueadosEmParte)
            assertEquals(listOf("Lucas"), efeito2.seguemBloqueados)
            assertTrue("o marcador do segundo número ainda é apagado", runBlocking { outroBanco.clientesDao().contactPreBlocks() }.isEmpty())
            assertTrue("a conversa alterada continua bloqueada", runBlocking { outroBanco.dao().messagingBinding(chat) }!!.blocked)
        } finally {
            outroBanco.close()
        }
    }

    // ------------------------------------------------------------------ bloqueio de contato com dois números e conversa pelo nome

    @Test
    fun `blocking a two-number contact with a name-labeled conversation also blocks the second number and robot stays silent`() {
        configurarRobo()
        val chat1 = "wa:" + "c".repeat(63) + "1"
        val chat2 = "wa:" + "c".repeat(63) + "2"
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "hn-${++sequencia}" }, onLeftWaiting = { avisos += it })
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001", "(34) 99210-2002")
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "Henrique")) }

        // 1. Bloqueia Henrique na importação: C1 bloqueia E nasce marcador para o segundo número.
        fonte.leitura = lidos(listOf(henrique))
        val recibo = (runBlocking { imp.gravar(daTela(listOf(henrique), cliqueBloquear(henrique))) } as ResultadoGravacao.Gravado).recibo
        assertEquals(listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = false)), recibo.linhas)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        val marcador = requireNotNull(runBlocking { dao.messagingBinding(preBlockId(henrique.chave)) })
        assertTrue(isContactPreBlock(marcador))
        assertEquals("Henrique", marcador.displayLabel)

        // 2. O segundo número escreve: chega como conversa nova "Henrique", nasce bloqueada e o robô fica calado.
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(
                    OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Henrique", listOf(OperationalEvent("ev-h2", "Oi, tem horário?", relogio, false))),
                )
            },
        )
        assertTrue("robô não pode responder quem o dono bloqueou", mensagensLocais.sent.isEmpty())
        val nascida = requireNotNull(runBlocking { dao.messagingBinding(chat2) })
        assertTrue(nascida.blocked)
        assertFalse(isContactPreBlock(nascida))
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())

        // 3. Desfazer devolve C1 e desbloqueia a conversa nascida do marcador.
        relogio += 5_000L
        val previsao = runBlocking { imp.preverDesfazer(recibo) }
        val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(previsao, efeito)
        assertEquals(listOf("Henrique"), efeito.desbloqueados)
        assertTrue(efeito.desbloqueadosEmParte.isEmpty())
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
    }

    @Test
    fun `blocking with name conversations creates a marker only when distinct numbers exceed reached conversations`() {
        val chat1 = "wa:" + "d".repeat(63) + "1"
        val chat2 = "wa:" + "d".repeat(63) + "2"

        class Caso(
            val descricao: String,
            val contato: ContatoCelular,
            val conversasIniciais: List<MessagingBindingEntity>,
            val esperaMarcador: Boolean,
        )

        val casos = listOf(
            Caso(
                descricao = "2 números distintos cobertos por 2 conversas pelo nome: sem marcador",
                contato = contato("k-h-2nome", "Henrique", "(34) 99210-1001", "(34) 99210-2002"),
                conversasIniciais = listOf(conversa(chat1, "Henrique"), conversa(chat2, "Henrique")),
                esperaMarcador = false,
            ),
            Caso(
                descricao = "2 números distintos cobertos por 1 conversa pelo nome e 1 pelo telefone: sem marcador",
                contato = contato("k-h-misto2", "Henrique", "(34) 99210-1001", "(34) 99210-2002"),
                conversasIniciais = listOf(conversa(chat1, "Henrique"), conversa(chat2, "+55 34 99210-2002")),
                esperaMarcador = false,
            ),
            Caso(
                descricao = "3 números distintos com 1 conversa pelo nome e 1 pelo telefone: cria marcador para o 3º",
                contato = contato("k-h-misto3", "Henrique", "(34) 99210-1001", "(34) 99210-2002", "(34) 99210-3003"),
                conversasIniciais = listOf(conversa(chat1, "Henrique"), conversa(chat2, "+55 34 99210-2002")),
                esperaMarcador = true,
            ),
            Caso(
                descricao = "mesmo número escrito de 2 jeitos e 1 conversa pelo nome: 1 número distinto, sem marcador",
                contato = contato("k-h-mesmo", "Henrique", "(34) 99210-1001", "+55 34 99210-1001"),
                conversasIniciais = listOf(conversa(chat1, "Henrique")),
                esperaMarcador = false,
            ),
        )

        for (caso in casos) {
            val banco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
            try {
                runBlocking { caso.conversasIniciais.forEach { banco.dao().saveMessagingBinding(it) } }
                val imp = ContatosImportacao(banco, FonteFalsa(lidos(listOf(caso.contato))), agora = { agora }, novoId = { "cob-${++sequencia}" })
                val lista = runBlocking {
                    reconhecerContatos(listOf(caso.contato), banco.clientesDao().allClients(), banco.clientesDao().allMessagingBindings(), truncado = false)
                }
                val escolhas = ContatosEscolhas(escolhasValidas(lista, mapOf(caso.contato.chave to MarcaContato(TipoEscolha.BLOQUEAR))), emptyList())

                val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo

                assertEquals(caso.descricao, listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = false)), r.linhas)
                for (c in caso.conversasIniciais) {
                    assertTrue(caso.descricao, runBlocking { banco.dao().messagingBinding(c.conversationId) }!!.blocked)
                }
                val marcadores = runBlocking { banco.clientesDao().contactPreBlocks() }.map { it.conversationId }
                val esperado = if (caso.esperaMarcador) listOf(preBlockId(caso.contato.chave)) else emptyList()
                assertEquals(caso.descricao, esperado, marcadores)
            } finally {
                banco.close()
            }
        }
    }

    @Test
    fun `blocking a two-number contact with a name conversation repeats cleanly as already blocked and undoes full or partial`() {
        val chat1 = "wa:" + "e".repeat(63) + "1"
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001", "(34) 99210-2002")

        // Caso 1: C1 aberta -> bloquear -> repetir diz "já estava bloqueado" -> desfazer -> importar de novo dá o mesmo resultado.
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "Henrique")) }
        val escolhas = daTela(listOf(henrique), cliqueBloquear(henrique))
        val r1 = recibo(gravar(escolhas, listOf(henrique)))
        assertEquals(listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = false)), r1.linhas)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals(listOf(preBlockId(henrique.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        // Na lista de contatos já aparece como bloqueado (marcadorId preenchido).
        val reconhecido = runBlocking { reconhecerContatos(listOf(henrique), clientes.allClients(), clientes.allMessagingBindings(), truncado = false) }.single()
        assertEquals(preBlockId(henrique.chave), reconhecido.marcadorId)

        // Segunda importação com as mesmas escolhas: diz "já estava bloqueado" sem erro nem pulo.
        val rRepetido = (runBlocking { novaImportacao().gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
        assertEquals(1, rRepetido.bloqueados)
        assertEquals(0, rRepetido.pulados)
        assertEquals(listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = true)), rRepetido.linhas)
        assertEquals(1, runBlocking { clientes.contactPreBlocks() }.size)

        val previsao1 = runBlocking { importacao.preverDesfazer(r1) }
        val efeito1 = desfazer(r1)
        assertEquals(previsao1, efeito1)
        assertEquals(listOf("Henrique"), efeito1.desbloqueados)
        assertTrue(efeito1.desbloqueadosEmParte.isEmpty())
        assertTrue(efeito1.seguemBloqueados.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())

        // Importar de novo depois de desfazer produz o mesmo resultado.
        val rDeNovo = recibo(gravar(daTela(listOf(henrique), cliqueBloquear(henrique)), listOf(henrique)))
        assertEquals(listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = false)), rDeNovo.linhas)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals(listOf(preBlockId(henrique.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        // Caso 2: C1 já estava bloqueada antes -> grava marcador -> desfazer apaga marcador, mantém C1 bloqueada e avisa parcial.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chat1, "Henrique", bloqueada = true)) }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(listOf(henrique))), agora = { agora }, novoId = { "par-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(listOf(henrique), outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val esc = ContatosEscolhas(escolhasValidas(lista, mapOf(henrique.chave to MarcaContato(TipoEscolha.BLOQUEAR))), emptyList())
            val r2 = (runBlocking { imp.gravar(esc) } as ResultadoGravacao.Gravado).recibo
            assertEquals(listOf(LinhaImportacao.Bloqueado("Henrique", jaEstava = false)), r2.linhas)
            assertEquals(listOf(preBlockId(henrique.chave)), runBlocking { outroBanco.clientesDao().contactPreBlocks() }.map { it.conversationId })

            val previsao2 = runBlocking { imp.preverDesfazer(r2) }
            val efeito2 = (runBlocking { imp.desfazer(r2) } as ResultadoDesfazer.Desfeito).efeito
            assertEquals(previsao2, efeito2)
            assertTrue(efeito2.desbloqueados.isEmpty())
            assertTrue(efeito2.seguemBloqueados.isEmpty())
            assertEquals(listOf("Henrique"), efeito2.desbloqueadosEmParte)
            assertTrue(runBlocking { outroBanco.clientesDao().contactPreBlocks() }.isEmpty())
            assertTrue(runBlocking { outroBanco.dao().messagingBinding(chat1) }!!.blocked)
        } finally {
            outroBanco.close()
        }
    }

    @Test
    fun `after the owner unblocks a two-number contact manually both numbers receive replies and are not blocked again`() {
        configurarRobo()
        val chat1 = "wa:" + "f".repeat(63) + "1"
        val chat2 = "wa:" + "f".repeat(63) + "2"
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val zona = ZoneId.of("America/Sao_Paulo")
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "unb-${++sequencia}" })
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001", "(34) 99210-2002")
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "Henrique")) }

        // 1. Bloqueia Henrique na importação (C1 bloqueada + marcador para N2).
        fonte.leitura = lidos(listOf(henrique))
        recibo(runBlocking { imp.gravar(daTela(listOf(henrique), cliqueBloquear(henrique))) })

        // 2. Na lista de Clientes, aparece como uma linha só e o detalhe entrega os dois ids para desbloquear.
        val modelo = runBlocking {
            montarClientes(
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                filtro = FiltroClientes.BLOQUEADOS,
            )
        }
        assertEquals(1, modelo.bloqueados)
        val linha = modelo.linhas.single()
        assertEquals("Henrique", linha.nome)
        val detalhe = runBlocking {
            montarDetalhe(
                linha = linha,
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                robo = RoboAgora.RESPONDE,
            )
        }

        // 3. Dono desbloqueia à mão: solta C1 e apaga o marcador.
        relogio += 5_000L
        assertEquals(2, runBlocking { ClientesAcoes(db).desbloquear(detalhe.desbloquearConversaIds, relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())

        // 4. Henrique escreve por N1 e por N2: ambos recebem resposta e nenhum é bloqueado de novo.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Henrique", listOf(OperationalEvent("ev-n1", "Oi", relogio, false))),
                )
            },
        )
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)

        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Henrique", listOf(OperationalEvent("ev-n2", "Oi pelo outro número", relogio, false))),
                )
            },
        )
        assertFalse(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertEquals(2, mensagensLocais.sent.size)
    }

    // ------------------------------------------------------------------ desbloqueio à mão vs marcador e marcador para vários números

    @Test
    fun `manually unblocking a phone-labeled conversation keeps it open on label change, preserves the marker for the second number and re-import clears solta`() {
        configurarRobo()
        val chat1 = "wa:" + "1".repeat(63) + "a"
        val chat2 = "wa:" + "2".repeat(63) + "a"
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "d1-${++sequencia}" })
        val joaoDois = contato("k-joao-d1", "João", "(34) 99877-1203", "(34) 98811-4455")
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "+55 34 99877-1203").copy(lastSeenAt = relogio - 10_000L)) }

        // 1. Importação bloqueia chat1 pelo telefone e grava o marcador "João" para o 2º número (sem varios:, só falta 1).
        fonte.leitura = lidos(listOf(joaoDois))
        recibo(runBlocking { imp.gravar(daTela(listOf(joaoDois), cliqueBloquear(joaoDois))) })
        val idMarcador = preBlockId(joaoDois.chave)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals(listOf(idMarcador), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(idMarcador)) })

        // 2. Dono desbloqueia à mão só a conversa do telefone.
        relogio += 5_000L
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(listOf(chat1), relogio) })
        assertEquals(1, runBlocking { dao.inboundEventCount(soltaEventKey(chat1)) })

        // 3. João escreve em chat1, o rótulo muda para "João": não bloqueia de novo, robô responde e marcador fica para N2.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "João", listOf(OperationalEvent("ev-d1-1", "Oi", relogio, false))),
                )
            },
        )
        assertFalse("escolha mais recente do dono prevalece", runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals("João", runBlocking { dao.messagingBinding(chat1) }!!.displayLabel)
        assertEquals("marcador segue intacto para o outro número", listOf(idMarcador), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        // 4. O 2º número escreve como "João": nasce bloqueado e gasta o marcador.
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(
                    OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "João", listOf(OperationalEvent("ev-d1-2", "Oi pelo 2º", relogio, false))),
                )
            },
        )
        assertTrue(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(1, mensagensLocais.sent.size)

        // 5. Bloquear de novo por nova importação apaga a marca solta:<chat1>.
        relogio += 5_000L
        val imp2 = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "d1b-${++sequencia}" })
        recibo(runBlocking { imp2.gravar(daTela(listOf(joaoDois), cliqueBloquear(joaoDois))) })
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals("nova importação apagou solta:", 0, runBlocking { dao.inboundEventCount(soltaEventKey(chat1)) })
    }

    @Test
    fun `undo of import does not record solta marker for restored conversations or materialized markers`() {
        val chatFoto = "wa:" + "3".repeat(63) + "a"
        val chatMarcador = "wa:" + "4".repeat(63) + "a"
        val paulo = contato("k-paulo-undo", "Paulo", "(34) 99123-0001")
        val andre = contato("k-andre-undo", "André", "(34) 99123-0002")
        runBlocking { dao.saveMessagingBinding(conversa(chatFoto, "+55 34 99123-0001")) }

        val agenda = listOf(paulo, andre)
        val recibo = recibo(gravar(daTela(agenda, cliqueBloquear(paulo), cliqueBloquear(andre)), agenda))
        assertTrue(runBlocking { dao.messagingBinding(chatFoto) }!!.blocked)
        assertEquals(listOf(preBlockId(andre.chave)), runBlocking { clientes.contactPreBlocks() }.map { it.conversationId })

        // André escreve e consome o marcador.
        runBlocking { ConversationBindings(db).observe(chatMarcador, "André", agora + 5_000L) }
        assertTrue(runBlocking { dao.messagingBinding(chatMarcador) }!!.blocked)

        val efeito = desfazer(recibo)
        assertEquals(listOf("Paulo", "André"), efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chatFoto) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chatMarcador) }!!.blocked)
        assertEquals("restaurar foto não grava solta:", 0, runBlocking { dao.inboundEventCount(soltaEventKey(chatFoto)) })
        assertEquals("desfazer conversa nascida do marcador não grava solta:", 0, runBlocking { dao.inboundEventCount(soltaEventKey(chatMarcador)) })
    }

    @Test
    fun `blocking a multi-number contact keeps the marker alive for every remaining number until the owner unblocks the person`() {
        configurarRobo()
        val chat1 = "wa:" + "5".repeat(63) + "1"
        val chat2 = "wa:" + "5".repeat(63) + "2"
        val chat3 = "wa:" + "5".repeat(63) + "3"
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val zona = ZoneId.of("America/Sao_Paulo")
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "d2-${++sequencia}" })

        // Parte 1: 2 números e NENHUMA conversa -> grava marcador com varios:, bloqueia N1 e N2.
        val marcos = contato("k-marcos-2", "Marcos", "(34) 99210-1001", "(34) 99210-2002")
        val luan = contato("k-luan-1", "Luan", "(34) 99210-4004")
        fonte.leitura = lidos(listOf(marcos, luan))
        recibo(runBlocking { imp.gravar(daTela(listOf(marcos, luan), cliqueBloquear(marcos), cliqueBloquear(luan))) })
        val mMarcos = preBlockId(marcos.chave)
        val mLuan = preBlockId(luan.chave)
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mMarcos)) })
        assertEquals("contato de 1 número não grava varios:", 0, runBlocking { dao.inboundEventCount(variosEventKey(mLuan)) })

        relogio += 5_000L
        assertNull(runBlocking { proc.process(OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Marcos", listOf(OperationalEvent("ev-m1", "Oi", relogio, false)))) })
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertNotNull("marcador sobrevive ao 1º número", runBlocking { dao.messagingBinding(mMarcos) })

        relogio += 5_000L
        assertNull(runBlocking { proc.process(OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Marcos", listOf(OperationalEvent("ev-m2", "Oi do 2º", relogio, false)))) })
        assertTrue("2º número também nasce bloqueado", runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mMarcos) })
        assertTrue(mensagensLocais.sent.isEmpty())

        // Na lista de Clientes (Bloqueados): 2 linhas de Marcos (sem 3ª linha de marcador) e Luan (1 marcador) = 3 bloqueados.
        val modeloAntes = runBlocking {
            montarClientes(
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                filtro = FiltroClientes.BLOQUEADOS,
            )
        }
        val linhasMarcos = modeloAntes.linhas.filter { it.nome == "Marcos" }
        assertEquals("sem linha extra do marcador", 2, linhasMarcos.size)
        assertTrue(linhasMarcos.none { it.marcador })
        assertTrue(linhasMarcos.all { mMarcos in it.conversationIds })

        // Desbloquear a 1ª linha solta chat1 e protege o marcador enquanto chat2 continua bloqueada.
        relogio += 5_000L
        val detalhe1 = runBlocking {
            montarDetalhe(linhasMarcos[0], clientes.allClients(), clientes.allMessagingBindings(), emptyList(), emptyList(), relogio, zona, RoboAgora.RESPONDE)
        }
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(detalhe1.desbloquearConversaIds, relogio) })
        assertNotNull(runBlocking { dao.messagingBinding(mMarcos) })
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mMarcos)) })

        // Desbloquear a 2ª linha solta chat2; o marcador fica (só o nome casou) até o dono desbloquear o que sobrou.
        relogio += 5_000L
        val detalhe2 = runBlocking {
            montarDetalhe(linhasMarcos[1], clientes.allClients(), clientes.allMessagingBindings(), emptyList(), emptyList(), relogio, zona, RoboAgora.RESPONDE)
        }
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(detalhe2.desbloquearConversaIds, relogio) })
        assertTrue(runBlocking { ClientesAcoes(db).marcadorQueFicou(detalhe2.desbloquearConversaIds) })
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(listOf(mMarcos), relogio) })
        assertNull(runBlocking { dao.messagingBinding(mMarcos) })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(mMarcos)) })

        // Depois de desbloquear a pessoa, nenhum número (N1, N2 nem um N3 novo) volta a ser bloqueado.
        relogio += 5_000L
        assertEquals(SendResult.Sent, runBlocking { proc.process(OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Marcos", listOf(OperationalEvent("ev-m3", "Oi", relogio, false)))) })
        relogio += 5_000L
        assertEquals(SendResult.Sent, runBlocking { proc.process(OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Marcos", listOf(OperationalEvent("ev-m4", "Oi", relogio, false)))) })
        relogio += 5_000L
        assertEquals(SendResult.Sent, runBlocking { proc.process(OperationalBatch(chat3, OperationalIdentitySource.SHORTCUT, "Marcos", listOf(OperationalEvent("ev-m5", "Oi", relogio, false)))) })
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chat3) }!!.blocked)

        // Controle: 1 número só (Luan) continua gastando o marcador na primeira conversa.
        val chatLuan = "wa:" + "6".repeat(63) + "1"
        relogio += 5_000L
        assertNull(runBlocking { proc.process(OperationalBatch(chatLuan, OperationalIdentitySource.SHORTCUT, "Luan", listOf(OperationalEvent("ev-l1", "Oi", relogio, false)))) })
        assertTrue(runBlocking { dao.messagingBinding(chatLuan) }!!.blocked)
        assertNull(runBlocking { dao.messagingBinding(mLuan) })

        // Parte 2: contato com 3 números onde já existe conversa de 1 deles -> grava marcador com varios:, bloqueia 2º e 3º.
        val chatR1 = "wa:" + "7".repeat(63) + "1"
        val chatR2 = "wa:" + "7".repeat(63) + "2"
        val chatR3 = "wa:" + "7".repeat(63) + "3"
        val rafael = contato("k-rafael-3", "Rafael", "(34) 99310-1001", "(34) 99310-2002", "(34) 99310-3003")
        runBlocking { dao.saveMessagingBinding(conversa(chatR1, "Rafael").copy(lastSeenAt = relogio - 10_000L)) }
        fonte.leitura = lidos(listOf(rafael))
        val impR = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "d2r-${++sequencia}" })
        recibo(runBlocking { impR.gravar(daTela(listOf(rafael), cliqueBloquear(rafael))) })
        val mRafael = preBlockId(rafael.chave)
        assertTrue(runBlocking { dao.messagingBinding(chatR1) }!!.blocked)
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mRafael)) })

        val enviadasAntesRafael = mensagensLocais.sent.size
        relogio += 5_000L
        assertNull(runBlocking { proc.process(OperationalBatch(chatR2, OperationalIdentitySource.SHORTCUT, "Rafael", listOf(OperationalEvent("ev-r2", "Oi 2", relogio, false)))) })
        relogio += 5_000L
        assertNull(runBlocking { proc.process(OperationalBatch(chatR3, OperationalIdentitySource.SHORTCUT, "Rafael", listOf(OperationalEvent("ev-r3", "Oi 3", relogio, false)))) })
        assertTrue(runBlocking { dao.messagingBinding(chatR2) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chatR3) }!!.blocked)
        assertEquals("robô não respondeu nem o 2º nem o 3º número", enviadasAntesRafael, mensagensLocais.sent.size)
    }

    @Test
    fun `undo of a multi-number marker releases a single materialized conversation and with two materialized clears the marker while reporting honestly`() {
        // Caso 1: 1 conversa nascida enquanto o marcador com varios: ainda está no banco -> desfazer solta a conversa e apaga marcador + varios:.
        val chat1 = "wa:" + "8".repeat(63) + "1"
        val vitor = contato("k-vitor-2", "Vitor", "(34) 99410-1001", "(34) 99410-2002")
        val recibo1 = recibo(gravar(daTela(listOf(vitor), cliqueBloquear(vitor)), listOf(vitor)))
        val mVitor = preBlockId(vitor.chave)
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mVitor)) })

        runBlocking { ConversationBindings(db).observe(chat1, "Vitor", agora + 5_000L) }
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mVitor) })

        val previsao1 = runBlocking { importacao.preverDesfazer(recibo1) }
        val efeito1 = desfazer(recibo1)
        assertEquals(previsao1, efeito1)
        assertEquals(listOf("Vitor"), efeito1.desbloqueados)
        assertTrue(efeito1.seguemBloqueados.isEmpty())
        assertTrue(efeito1.desbloqueadosEmParte.isEmpty())
        assertFalse("a conversa nascida do marcador foi solta", runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertNull("o marcador foi apagado", runBlocking { dao.messagingBinding(mVitor) })
        assertEquals("a marca varios: foi apagada", 0, runBlocking { dao.inboundEventCount(variosEventKey(mVitor)) })
        assertEquals("desfazer não grava solta:", 0, runBlocking { dao.inboundEventCount(soltaEventKey(chat1)) })

        // Caso 2: 2 conversas nascidas -> com segurança nenhuma é solta, mas o marcador + varios: são apagados e o aviso diz a verdade.
        val chatA = "wa:" + "9".repeat(63) + "1"
        val chatB = "wa:" + "9".repeat(63) + "2"
        val tiago = contato("k-tiago-2", "Tiago", "(34) 99510-1001", "(34) 99510-2002")
        val recibo2 = recibo(gravar(daTela(listOf(tiago), cliqueBloquear(tiago)), listOf(tiago)))
        val mTiago = preBlockId(tiago.chave)
        runBlocking {
            val bindings = ConversationBindings(db)
            bindings.observe(chatA, "Tiago", agora + 10_000L)
            bindings.observe(chatB, "Tiago", agora + 11_000L)
        }
        assertTrue(runBlocking { dao.messagingBinding(chatA) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chatB) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mTiago) })

        val previsao2 = runBlocking { importacao.preverDesfazer(recibo2) }
        val efeito2 = desfazer(recibo2)
        assertEquals(previsao2, efeito2)
        assertTrue(efeito2.desbloqueados.isEmpty())
        assertTrue(efeito2.desbloqueadosEmParte.isEmpty())
        assertEquals(listOf("Tiago"), efeito2.seguemBloqueados)
        assertNull("marcador apagado mesmo sem soltar as duas conversas", runBlocking { dao.messagingBinding(mTiago) })
        assertEquals("varios: apagado junto do marcador", 0, runBlocking { dao.inboundEventCount(variosEventKey(mTiago)) })
        assertTrue(runBlocking { dao.messagingBinding(chatA) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chatB) }!!.blocked)
        assertEquals("Tiago continua bloqueado. Desbloqueie em Clientes.", ContatosTextos.desfeitoTexto(efeito2))
    }

    // ------------------------------------------------------------------ vence a escolha mais nova do dono

    @Test
    fun `blocking again after an old manual unblock wins even when the conversation was pruned`() {
        configurarRobo()
        val chat1 = "wa:" + "a1".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "nova-${++sequencia}" })
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001")
        fonte.leitura = lidos(listOf(henrique))
        fun escreve(chave: String) = runBlocking {
            proc.process(OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Henrique", listOf(OperationalEvent(chave, "Oi", relogio, false))))
        }

        // Bloqueia antes de escrever; ele escreve, nasce bloqueado; o dono solta à mão e ele é atendido.
        recibo(runBlocking { imp.gravar(daTela(listOf(henrique), cliqueBloquear(henrique))) })
        relogio += 1_000L
        assertNull(escreve("n1"))
        relogio += 1_000L
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(listOf(chat1), relogio) })
        relogio += 1_000L
        assertEquals("controle: solto, o robô responde", SendResult.Sent, escreve("n2"))
        runBlocking { dao.saveMessagingBinding(dao.messagingBinding(chat1)!!.copy(clientId = null)) }

        // Oito dias depois a conversa saiu da lista, e o dono bloqueia de novo pelos contatos.
        relogio += 8 * 86_400_000L
        runBlocking { ConversationBindings(db).observe("wa:" + "b1".repeat(32), "Outro", relogio) }
        assertNull("a conversa foi podada", runBlocking { dao.messagingBinding(chat1) })
        recibo(runBlocking { imp.gravar(daTela(listOf(henrique), cliqueBloquear(henrique))) })
        val enviadasAntes = mensagensLocais.sent.size
        relogio += 1_000L
        assertNull(escreve("n3"))
        assertTrue("o bloqueio é a escolha mais nova", runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertEquals("o robô fica calado", enviadasAntes, mensagensLocais.sent.size)

        // E o contrário: soltar outra vez volta a valer, inclusive contra um marcador pedido antes.
        runBlocking { dao.saveMessagingBinding(marcador(preBlockId("k-outro-henrique"), "Henrique")) }
        relogio += 1_000L
        assertTrue(runBlocking { ConversationBindings(db).unblock(chat1, relogio) })
        relogio += 8 * 86_400_000L
        runBlocking { ConversationBindings(db).observe("wa:" + "c1".repeat(32), "Mais um", relogio) }
        assertNull(runBlocking { dao.messagingBinding(chat1) })
        assertEquals("a hora do desbloqueio é a nova", SendResult.Sent, escreve("n4"))
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
    }

    @Test
    fun `blocking a contact saved after a manual unblock wins when the unsaved label becomes the name`() {
        configurarRobo()
        val chat1 = "wa:" + "d1".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "salvo-${++sequencia}" })
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "~Rick", bloqueada = true)) }
        assertTrue(runBlocking { ConversationBindings(db).unblock(chat1, relogio) })

        // Um mês depois ele é salvo como Henrique e bloqueado pelos contatos: a conversa "~Rick" não é alcançada, só nasce o marcador.
        relogio += 60_000L
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001")
        fonte.leitura = lidos(listOf(henrique))
        recibo(runBlocking { imp.gravar(daTela(listOf(henrique), cliqueBloquear(henrique))) })
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)

        relogio += 1_000L
        assertNull(
            runBlocking {
                proc.process(OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Henrique", listOf(OperationalEvent("s1", "Oi", relogio, false))))
            },
        )
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertTrue("o robô fica calado", mensagensLocais.sent.isEmpty())
        assertEquals("a marca vencida sai", 0, runBlocking { dao.inboundEventCount(soltaEventKey(chat1)) })
    }

    @Test
    fun `asking to block again renews the hour of a marker that already existed`() {
        var relogio = 1_000_000L
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "renova-${++sequencia}" })
        val henrique = contato("k-henrique", "Henrique", "(34) 99210-1001")
        fonte.leitura = lidos(listOf(henrique))
        val escolhas = daTela(listOf(henrique), cliqueBloquear(henrique))
        recibo(runBlocking { imp.gravar(escolhas) })
        val hora = marcadoEventKey(preBlockId(henrique.chave))
        assertEquals(1_000_000L, runBlocking { dao.inboundEventAt(hora) })

        relogio = 2_000_000L
        val segundo = recibo(runBlocking { imp.gravar(escolhas) })
        assertEquals(listOf(LinhaImportacao.Pulado("Henrique", MotivoPulo.TEM_MARCADOR)), segundo.linhas)
        assertEquals("vale a hora do pedido mais novo", 2_000_000L, runBlocking { dao.inboundEventAt(hora) })
    }

    @Test
    fun `undo of import restores the old hour of a renewed marker or removes it when there was none, only if unchanged`() {
        configurarRobo()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val mensagensLocais = FakeMessagingAdapter()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "desf-ren-${++sequencia}" })

        // Caso 1: marcador tinha hora antiga < solta:; nova importação renova marcado:; Desfazer devolve os dois e mudar o rótulo não bloqueia de novo.
        val chatRui = "wa:" + "e1".repeat(32)
        val rui = contato("k-rui-desf", "Rui", "(34) 99710-1001", "(34) 99710-2002")
        val mRui = preBlockId(rui.chave)
        runBlocking { dao.saveMessagingBinding(conversa(chatRui, "+55 34 99710-1001").copy(lastSeenAt = relogio - 10_000L)) }
        fonte.leitura = lidos(listOf(rui))
        val escolhasRui = daTela(listOf(rui), cliqueBloquear(rui))
        recibo(runBlocking { imp.gravar(escolhasRui) })
        val horaAntes = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mRui)) })

        relogio += 5_000L
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(listOf(chatRui), relogio) })
        val soltaAntes = requireNotNull(runBlocking { dao.inboundEventAt(soltaEventKey(chatRui)) })
        assertTrue(soltaAntes > horaAntes)

        relogio += 5_000L
        val reciboRui2 = recibo(runBlocking { imp.gravar(escolhasRui) })
        assertEquals(listOf(LinhaImportacao.Bloqueado("Rui", jaEstava = false)), reciboRui2.linhas)
        val horaNova = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mRui)) })
        assertTrue("nova importação renovou o marcador para depois do solta:", horaNova > soltaAntes)

        relogio += 5_000L
        val efeitoRui = (runBlocking { imp.desfazer(reciboRui2) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(listOf("Rui"), efeitoRui.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chatRui) }!!.blocked)
        assertEquals(soltaAntes, runBlocking { dao.inboundEventAt(soltaEventKey(chatRui)) })
        assertEquals("Desfazer devolveu a hora antiga do marcador renovado", horaAntes, runBlocking { dao.inboundEventAt(marcadoEventKey(mRui)) })

        relogio += 5_000L
        assertEquals(
            "mudar o rótulo da conversa solta para o nome do marcador não pode bloqueá-la de novo após o Desfazer",
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chatRui, OperationalIdentitySource.SHORTCUT, "Rui", listOf(OperationalEvent("ev-rui-1", "Oi", relogio, false))),
                )
            },
        )
        assertFalse(runBlocking { dao.messagingBinding(chatRui) }!!.blocked)
        assertNotNull("o marcador segue guardado para o outro número", runBlocking { dao.messagingBinding(mRui) })

        // Caso 2: marcador legado sem marcado: -> importação grava marcado: -> Desfazer apaga marcado:.
        val chatFabio = "wa:" + "e2".repeat(32)
        val fabio = contato("k-fabio-legado", "Fábio", "(34) 99720-1001", "(34) 99720-2002")
        val mFabio = preBlockId(fabio.chave)
        runBlocking { dao.saveMessagingBinding(conversa(chatFabio, "+55 34 99720-1001").copy(lastSeenAt = relogio - 10_000L)) }
        fonte.leitura = lidos(listOf(fabio))
        val escolhasFabio = daTela(listOf(fabio), cliqueBloquear(fabio))
        runBlocking { dao.saveMessagingBinding(marcador(mFabio, "Fábio")) }
        assertNull("marcador legado não tem marcado:", runBlocking { dao.inboundEventAt(marcadoEventKey(mFabio)) })

        relogio += 5_000L
        val reciboFabio = recibo(runBlocking { imp.gravar(escolhasFabio) })
        assertNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mFabio)) })

        relogio += 5_000L
        runBlocking { imp.desfazer(reciboFabio) } as ResultadoDesfazer.Desfeito
        assertNull("Desfazer apagou marcado: porque não havia antes", runBlocking { dao.inboundEventAt(marcadoEventKey(mFabio)) })
        assertNotNull("o marcador em si continua existindo", runBlocking { dao.messagingBinding(mFabio) })

        // Caso 3: outra importação renovou marcado: depois -> Desfazer da 1ª não sobrescreve a hora mais nova.
        val chatCaio = "wa:" + "e3".repeat(32)
        val caio = contato("k-caio-outro", "Caio", "(34) 99730-1001", "(34) 99730-2002")
        val mCaio = preBlockId(caio.chave)
        runBlocking { dao.saveMessagingBinding(conversa(chatCaio, "+55 34 99730-1001").copy(lastSeenAt = relogio - 10_000L)) }
        fonte.leitura = lidos(listOf(caio))
        val escolhasCaio = daTela(listOf(caio), cliqueBloquear(caio))
        val horaOriginalCaio = relogio
        runBlocking {
            dao.saveMessagingBinding(marcador(mCaio, "Caio"))
            gravarMarcaComHora(dao, marcadoEventKey(mCaio), horaOriginalCaio)
        }

        relogio += 5_000L
        val reciboCaio1 = recibo(runBlocking { imp.gravar(escolhasCaio) })
        val horaDaPrimeira = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mCaio)) })
        assertTrue(horaDaPrimeira > horaOriginalCaio)

        relogio += 5_000L
        val impOutro = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "desf-ren2-${++sequencia}" })
        recibo(runBlocking { impOutro.gravar(escolhasCaio) })
        val horaDaSegunda = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mCaio)) })
        assertTrue(horaDaSegunda > horaDaPrimeira)

        relogio += 5_000L
        runBlocking { imp.desfazer(reciboCaio1) } as ResultadoDesfazer.Desfeito
        assertEquals(
            "hora do marcador já mudou depois desta importação: não pode voltar atrás",
            horaDaSegunda,
            runBlocking { dao.inboundEventAt(marcadoEventKey(mCaio)) },
        )

        // Controle: recibo construído sem o campo novo opcional continua funcionando.
        assertTrue(ReciboImportacao(emptyList()).marcadoresRenovados.isEmpty())
    }

    @Test
    fun `re-importing a block when the marker already existed records junto and manually unblocking releases both numbers`() {
        configurarRobo()
        val chat1 = "wa:" + "e4".repeat(32)
        val chat2 = "wa:" + "e5".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val zona = ZoneId.of("America/Sao_Paulo")
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "junto-ren-${++sequencia}" })

        // 1. Primeira importação com 1 número e sem conversa: cria marcador SEM varios: e SEM junto:.
        val brunoUm = contato("k-bruno-junto", "Bruno", "(34) 99810-1001")
        val mBruno = preBlockId(brunoUm.chave)
        fonte.leitura = lidos(listOf(brunoUm))
        val escolhas = daTela(listOf(brunoUm), cliqueBloquear(brunoUm))
        recibo(runBlocking { imp.gravar(escolhas) })
        assertNotNull(runBlocking { dao.messagingBinding(mBruno) })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(mBruno)) })

        // 2. Conversa real de Bruno é desbloqueada à mão; o marcador continua intacto, sem varios: e sem junto:.
        relogio += 5_000L
        runBlocking { dao.saveMessagingBinding(conversa(chat1, "Bruno", bloqueada = true).copy(lastSeenAt = relogio - 1_000L)) }
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(listOf(chat1), relogio) })
        assertNotNull(runBlocking { dao.messagingBinding(mBruno) })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(mBruno)) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mBruno, chat1)) })

        // 3. Reimportar o bloqueio (agora com 2 números) entra no ramo renovarMarcadores e grava junto:<marcador>:<conversa>.
        relogio += 5_000L
        val brunoDois = contato("k-bruno-junto", "Bruno", "(34) 99810-1001", "(34) 99810-2002")
        fonte.leitura = lidos(listOf(brunoDois))
        val reimportado = recibo(runBlocking { imp.gravar(escolhas) })
        assertEquals(listOf(LinhaImportacao.Bloqueado("Bruno", jaEstava = false)), reimportado.linhas)
        assertTrue(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mBruno) })
        assertEquals("continua sem varios:", 0, runBlocking { dao.inboundEventCount(variosEventKey(mBruno)) })
        assertEquals("ramo renovarMarcadores gravou junto:", 1, runBlocking { dao.inboundEventCount(juntoEventKey(mBruno, chat1)) })

        // 4. Desbloquear à mão pela tela Clientes solta a conversa E apaga o marcador do outro número.
        val modelo = runBlocking {
            montarClientes(
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                filtro = FiltroClientes.BLOQUEADOS,
            )
        }
        assertEquals(1, modelo.bloqueados)
        val linha = modelo.linhas.single()
        val detalhe = runBlocking {
            montarDetalhe(linha, clientes.allClients(), clientes.allMessagingBindings(), emptyList(), emptyList(), relogio, zona, RoboAgora.RESPONDE)
        }
        relogio += 5_000L
        assertEquals(2, runBlocking { ClientesAcoes(db).desbloquear(detalhe.desbloquearConversaIds, relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertNull("marcador apagado porque junto: liga os dois números", runBlocking { dao.messagingBinding(mBruno) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mBruno, chat1)) })

        // 5. Os dois números recebem resposta do robô e nenhum é bloqueado de novo.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(OperationalBatch(chat1, OperationalIdentitySource.SHORTCUT, "Bruno", listOf(OperationalEvent("ev-br1", "Oi", relogio, false))))
            },
        )
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Bruno", listOf(OperationalEvent("ev-br2", "Oi pelo 2º número", relogio, false))),
                )
            },
        )
        assertFalse(runBlocking { dao.messagingBinding(chat1) }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
        assertEquals(2, mensagensLocais.sent.size)
    }

    @Test
    fun `delayed device clock still records marker hour ahead of a future solta across gravarMarcador, renovarMarcadores and preBloquearCliente`() {
        val relogioAtrasado = 1_000_000L
        val chatSolto = "wa:" + "e6".repeat(32)
        val imp = ContatosImportacao(db, fonte, agora = { relogioAtrasado }, novoId = { "atraso-${++sequencia}" })
        val cesar = contato("k-cesar-atraso", "César", "(34) 99610-1001")
        val mCesar = preBlockId(cesar.chave)
        fonte.leitura = lidos(listOf(cesar))
        val escolhasCesar = daTela(listOf(cesar), cliqueBloquear(cesar))

        // 1. gravarMarcador com solta: no futuro (relógio do celular atrasado).
        val soltaFuturo1 = relogioAtrasado + 86_400_000L
        runBlocking { gravarMarcaComHora(dao, soltaEventKey(chatSolto), soltaFuturo1) }
        recibo(runBlocking { imp.gravar(escolhasCesar) })
        val horaGravada = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mCesar)) })
        assertTrue("gravarMarcador deve superar solta: futuro ($horaGravada > $soltaFuturo1)", horaGravada > soltaFuturo1)

        // 2. renovarMarcadores com um solta: ainda mais futuro e o relógio ainda atrasado.
        val soltaFuturo2 = horaGravada + 86_400_000L
        runBlocking { gravarMarcaComHora(dao, soltaEventKey(chatSolto), soltaFuturo2) }
        recibo(runBlocking { imp.gravar(escolhasCesar) })
        val horaRenovada = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mCesar)) })
        assertTrue("renovarMarcadores deve superar solta: futuro ($horaRenovada > $soltaFuturo2)", horaRenovada > soltaFuturo2)

        // 3. preBloquearCliente com um solta: ainda mais futuro e o relógio ainda atrasado.
        val soltaFuturo3 = horaRenovada + 86_400_000L
        runBlocking {
            dao.saveClient(cliente("cli-davi-atraso", "Davi", "(34) 99610-2002"))
            dao.saveMessagingBinding(conversa(chatSolto, "~Visitante"))
            gravarMarcaComHora(dao, soltaEventKey(chatSolto), soltaFuturo3)
            assertTrue(ClientesAcoes(db).preBloquearCliente("cli-davi-atraso", "Davi", now = relogioAtrasado))
        }
        val mDavi = preBlockId("cliente:cli-davi-atraso")
        val horaPreBloqueio = requireNotNull(runBlocking { dao.inboundEventAt(marcadoEventKey(mDavi)) })
        assertTrue("preBloquearCliente deve superar solta: futuro ($horaPreBloqueio > $soltaFuturo3)", horaPreBloqueio > soltaFuturo3)

        // Prova prática: o marcador de preBloquearCliente vence o solta: futuro quando o rótulo muda para o nome do cliente.
        runBlocking { ConversationBindings(db).observe(chatSolto, "Davi", relogioAtrasado) }
        assertTrue("bloqueio com relógio atrasado venceu o solta: futuro", runBlocking { dao.messagingBinding(chatSolto) }!!.blocked)
    }

    @Test
    fun `unblocking a manually blocked homonym keeps a multi-number contact pre-block while unblocking a number blocked by it releases both`() {
        configurarRobo()
        val chatAnaB = "wa:" + "f1".repeat(32)
        val chatAnaA1 = "wa:" + "f2".repeat(32)
        val chatAnaA2 = "wa:" + "f3".repeat(32)
        val chatBeto1 = "wa:" + "f4".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val zona = ZoneId.of("America/Sao_Paulo")
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "hom-var-${++sequencia}" })
        val acoes = ClientesAcoes(db)

        // 1. Ana A (dois números, nunca escreveu) é bloqueada pelos contatos -> marcador com varios: e sem junto:.
        val anaA = contato("k-ana-a", "Ana", "(34) 99100-0001", "(34) 99100-0002")
        val mAnaA = preBlockId(anaA.chave)
        fonte.leitura = lidos(listOf(anaA))
        recibo(runBlocking { imp.gravar(daTela(listOf(anaA), cliqueBloquear(anaA))) })
        assertNotNull(runBlocking { dao.messagingBinding(mAnaA) })
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mAnaA)) })

        // Ana B (outra pessoa) tem conversa bloqueada à mão com o mesmo nome e aparece na mesma linha da tela.
        relogio += 5_000L
        runBlocking { dao.saveMessagingBinding(conversa(chatAnaB, "Ana", bloqueada = true).copy(lastSeenAt = relogio - 1_000L)) }
        val modeloAna = runBlocking {
            montarClientes(
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                filtro = FiltroClientes.BLOQUEADOS,
            )
        }
        assertEquals(1, modeloAna.bloqueados)
        val detalheAnaB = runBlocking {
            montarDetalhe(modeloAna.linhas.single(), clientes.allClients(), clientes.allMessagingBindings(), emptyList(), emptyList(), relogio, zona, RoboAgora.RESPONDE)
        }

        // 2. Desbloquear Ana B solta apenas Ana B e mantém o marcador da Ana A com aviso.
        relogio += 5_000L
        assertEquals(1, runBlocking { acoes.desbloquear(detalheAnaB.desbloquearConversaIds, relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chatAnaB) }!!.blocked)
        assertNotNull("o bloqueio pelos contatos da Ana A tem de ficar", runBlocking { dao.messagingBinding(mAnaA) })
        assertEquals(1, runBlocking { dao.inboundEventCount(variosEventKey(mAnaA)) })
        assertTrue(runBlocking { acoes.marcadorQueFicou(detalheAnaB.desbloquearConversaIds) })

        // 3. Ana A escreve pelo 1º número: nasce bloqueada pelo marcador com varios:, sem junto: (só o nome casou).
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(OperationalBatch(chatAnaA1, OperationalIdentitySource.SHORTCUT, "Ana", listOf(OperationalEvent("ev-ana-a1", "Oi", relogio, false))))
            },
        )
        assertTrue(runBlocking { dao.messagingBinding(chatAnaA1) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mAnaA) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mAnaA, chatAnaA1)) })
        assertTrue("robô ficou calado para Ana A bloqueada", mensagensLocais.sent.isEmpty())

        // 4. Quem escreveu pode ser outra Ana: desbloquear solta só essa conversa, o bloqueio dos contatos fica e a tela avisa.
        relogio += 5_000L
        assertEquals(1, runBlocking { acoes.desbloquear(listOf(chatAnaA1, mAnaA), relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chatAnaA1) }!!.blocked)
        assertNotNull("a Ana bloqueada pelos contatos não pode ser solta", runBlocking { dao.messagingBinding(mAnaA) })
        assertTrue(runBlocking { acoes.marcadorQueFicou(listOf(chatAnaA1, mAnaA)) })

        // Era a mesma pessoa: um segundo toque em Desbloquear solta o que ficou.
        relogio += 5_000L
        assertEquals(1, runBlocking { acoes.desbloquear(listOf(chatAnaA1, mAnaA), relogio) })
        assertNull(runBlocking { dao.messagingBinding(mAnaA) })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(mAnaA)) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mAnaA, chatAnaA1)) })

        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(OperationalBatch(chatAnaA2, OperationalIdentitySource.SHORTCUT, "Ana", listOf(OperationalEvent("ev-ana-a2", "Oi 2º número", relogio, false))))
            },
        )
        assertFalse("o 2º número também foi liberado", runBlocking { dao.messagingBinding(chatAnaA2) }!!.blocked)
        assertEquals(1, mensagensLocais.sent.size)

        // 5. Desfazer da importação também solta a conversa quando o marcador com varios: já bloqueou um número.
        relogio += 5_000L
        val beto = contato("k-beto-desfazer", "Beto", "(34) 99200-0001", "(34) 99200-0002")
        val mBeto = preBlockId(beto.chave)
        fonte.leitura = lidos(listOf(beto))
        val reciboBeto = recibo(runBlocking { imp.gravar(daTela(listOf(beto), cliqueBloquear(beto))) })
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(OperationalBatch(chatBeto1, OperationalIdentitySource.SHORTCUT, "Beto", listOf(OperationalEvent("ev-beto-1", "Oi", relogio, false))))
            },
        )
        val efeitoBeto = (runBlocking { imp.desfazer(reciboBeto) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(listOf("Beto"), efeitoBeto.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chatBeto1) }!!.blocked)
        assertNull(runBlocking { dao.messagingBinding(mBeto) })
        assertEquals(0, runBlocking { dao.inboundEventCount(variosEventKey(mBeto)) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mBeto, chatBeto1)) })
    }
    @Test
    fun `blocking records junto only for the conversation that has no sign of being someone else`() {
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "junto-seg-${++sequencia}" })
        val acoes = ClientesAcoes(db)

        // 1. Homônimo que já tinha conversa e cadastro com outro telefone + contato de 2 números: bloqueia ambos, mas NÃO grava junto:.
        // Desbloquear o homônimo solta só ele, mantém o marcador do contato bloqueado e avisa.
        val chatOtavioHom = "wa:" + "c1".repeat(32)
        val otavioDois = contato("k-otavio-2", "Otávio", "(34) 99140-1001", "(34) 99140-2002")
        val mOtavio = preBlockId(otavioDois.chave)
        runBlocking {
            dao.saveClient(cliente("cli-otavio-outro", "Otávio", "(34) 99140-9999"))
            dao.saveMessagingBinding(conversa(chatOtavioHom, "Otávio", clientId = "cli-otavio-outro"))
        }
        fonte.leitura = lidos(listOf(otavioDois))
        recibo(runBlocking { imp.gravar(daTela(listOf(otavioDois), cliqueBloquear(otavioDois))) })
        assertTrue("quem é bloqueado não muda", runBlocking { dao.messagingBinding(chatOtavioHom) }!!.blocked)
        assertNotNull("marcador do 2º número foi criado", runBlocking { dao.messagingBinding(mOtavio) })
        assertEquals("o telefone do cadastro é de outra pessoa: sem junto:", 0, runBlocking { dao.inboundEventCount(juntoEventKey(mOtavio, chatOtavioHom)) })

        relogio += 5_000L
        assertEquals(1, runBlocking { acoes.desbloquear(listOf(chatOtavioHom, mOtavio), relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chatOtavioHom) }!!.blocked)
        assertNotNull("o contato bloqueado que ainda não escreveu continua bloqueado", runBlocking { dao.messagingBinding(mOtavio) })
        assertTrue(runBlocking { acoes.marcadorQueFicou(listOf(chatOtavioHom, mOtavio)) })

        // 2. Conversa casada pelo telefone + homônimo casado só pelo nome: grava junto: só para a do telefone.
        relogio += 5_000L
        val chatDaniloTel = "wa:" + "c2".repeat(32)
        val chatDaniloHom = "wa:" + "c3".repeat(32)
        val daniloTres = contato("k-danilo-3", "Danilo", "(34) 99150-1001", "(34) 99150-2002", "(34) 99150-3003")
        val mDanilo = preBlockId(daniloTres.chave)
        runBlocking {
            dao.saveMessagingBinding(conversa(chatDaniloTel, "+55 34 99150-1001"))
            dao.saveMessagingBinding(conversa(chatDaniloHom, "Danilo"))
        }
        fonte.leitura = lidos(listOf(daniloTres))
        recibo(runBlocking { imp.gravar(daTela(listOf(daniloTres), cliqueBloquear(daniloTres))) })
        assertTrue(runBlocking { dao.messagingBinding(chatDaniloTel) }!!.blocked)
        assertTrue(runBlocking { dao.messagingBinding(chatDaniloHom) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(mDanilo) })
        assertEquals("conversa casada pelo telefone recebe junto:", 1, runBlocking { dao.inboundEventCount(juntoEventKey(mDanilo, chatDaniloTel)) })
        assertEquals("homônimo casado só pelo nome não recebe junto:", 0, runBlocking { dao.inboundEventCount(juntoEventKey(mDanilo, chatDaniloHom)) })

        // 3. Caso que tem de continuar igual: 1 número só, marcador antigo e a única conversa com aquele nome na barbearia.
        // A escolha é feita antes de o marcador existir: a tela não oferece Bloquear a quem já tem um.
        relogio += 5_000L
        val chatSergio = "wa:" + "c4".repeat(32)
        val sergioUm = contato("k-sergio-1", "Sérgio", "(34) 99160-1001")
        val mSergio = preBlockId(sergioUm.chave)
        val escolhaSergio = daTela(listOf(sergioUm), cliqueBloquear(sergioUm))
        runBlocking {
            dao.saveMessagingBinding(marcador(mSergio, "Sérgio"))
            dao.saveMessagingBinding(conversa(chatSergio, "Sérgio"))
        }
        fonte.leitura = lidos(listOf(sergioUm))
        recibo(runBlocking { imp.gravar(escolhaSergio) })
        assertEquals("1 número só sem dúvida continua gravando junto:", 1, runBlocking { dao.inboundEventCount(juntoEventKey(mSergio, chatSergio)) })
        relogio += 5_000L
        assertEquals(2, runBlocking { acoes.desbloquear(listOf(chatSergio, mSergio), relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chatSergio) }!!.blocked)
        assertNull(runBlocking { dao.messagingBinding(mSergio) })

        // 4. Duas conversas com o mesmo nome: não dá para saber qual é a dele, não grava junto:.
        relogio += 5_000L
        val chatRenan1 = "wa:" + "c5".repeat(32)
        val chatRenan2 = "wa:" + "c6".repeat(32)
        val renanUm = contato("k-renan-1", "Renan", "(34) 99170-1001")
        val mRenan = preBlockId(renanUm.chave)
        val escolhaRenan = daTela(listOf(renanUm), cliqueBloquear(renanUm))
        runBlocking {
            dao.saveMessagingBinding(marcador(mRenan, "Renan"))
            dao.saveMessagingBinding(conversa(chatRenan1, "Renan", bloqueada = true))
            dao.saveMessagingBinding(conversa(chatRenan2, "Renan"))
        }
        fonte.leitura = lidos(listOf(renanUm))
        recibo(runBlocking { imp.gravar(escolhaRenan) })
        assertTrue(runBlocking { dao.messagingBinding(chatRenan2) }!!.blocked)
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mRenan, chatRenan1)) })
        assertEquals(0, runBlocking { dao.inboundEventCount(juntoEventKey(mRenan, chatRenan2)) })
    }

    @Test
    fun `importing a contact whose robot client appears by phone number completes the phone without duplicating and undo restores it`() {
        val antesLucas = cliente("c-lucas", "Lucas Prado", "", source = "whatsapp", confirmado = true)
        val chatLucas = conversa("wa:lucas", "+55 34 99610-3344", "c-lucas")
        val sessaoLucas = sessao("wa:lucas", "c-lucas")
        runBlocking {
            dao.saveClient(antesLucas)
            dao.saveMessagingBinding(chatLucas)
            dao.saveConversation(sessaoLucas)
            dao.insertAppointment(horario("h-lucas", "c-lucas"))
        }
        val lucasAgenda = contato("k-lucas", "Lucas Vizinho", "(34) 99610-3344")
        val agenda = listOf(carlos, lucasAgenda)
        fonte.leitura = lidos(agenda)

        // A lista reconhece Lucas pelo número do rótulo e o põe em completarTelefone (não entra como escolha de cliente novo).
        val escolhas = daTela(agenda, cliqueCliente(carlos), cliqueCliente(lucasAgenda))
        assertEquals(listOf("Carlos Mendes"), escolhas.escolhas.map { it.contato.contato.nome })
        assertEquals(listOf("Lucas Vizinho"), escolhas.completarTelefone.map { it.contato.nome })

        val recibo = recibo(gravar(escolhas, agenda))

        assertEquals(1, recibo.clientesNovos)
        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, recibo.pulados)
        assertEquals(
            listOf(LinhaImportacao.TelefoneCompletado("Lucas Vizinho", "c-lucas", "(34) 99610-3344", nomeCliente = "Lucas Prado")),
            recibo.linhas.filterIsInstance<LinhaImportacao.TelefoneCompletado>(),
        )
        assertEquals("não cria segundo cadastro para Lucas", 2, runBlocking { clientes.allClients().size })
        assertEquals("só o telefone é completado no cliente existente", antesLucas.copy(phone = "(34) 99610-3344"), runBlocking { dao.client("c-lucas") })
        assertEquals(chatLucas, runBlocking { dao.messagingBinding("wa:lucas") })
        assertEquals(sessaoLucas, runBlocking { dao.conversation("wa:lucas") })
        assertEquals(1, runBlocking { clientes.appointmentRowCount("c-lucas") })

        // Desfazer: prévia e execução batem, Carlos sai e Lucas volta exatamente ao estado anterior (sem telefone).
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        assertEquals(listOf("Carlos Mendes"), previsao.saem)
        assertEquals(listOf("Lucas Prado"), previsao.continuamSemTelefone)
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)

        assertEquals(listOf(antesLucas), runBlocking { clientes.allClients() })
        assertEquals(chatLucas, runBlocking { dao.messagingBinding("wa:lucas") })
        assertEquals(sessaoLucas, runBlocking { dao.conversation("wa:lucas") })
        assertEquals(1, runBlocking { clientes.appointmentRowCount("c-lucas") })

        // Mesmo com escolha vinda de lista velha (antes da conversa existir), gravar reconhece de novo e não cria duplicata.
        val listaVelha = reconhecerContatos(listOf(lucasAgenda), emptyList(), emptyList(), truncado = false)
        val escolhaVelha = ContatosEscolhas(
            escolhas = escolhasValidas(listaVelha, mapOf(lucasAgenda.chave to MarcaContato(TipoEscolha.CLIENTE))),
            completarTelefone = emptyList(),
        )
        val reciboVelho = recibo(gravar(escolhaVelha, listOf(lucasAgenda)))
        assertEquals(0, reciboVelho.clientesNovos)
        assertEquals(
            listOf(LinhaImportacao.Pulado("Lucas Vizinho", MotivoPulo.JA_E_CLIENTE, nomeCliente = "Lucas Prado")),
            pulados(reciboVelho),
        )
        assertEquals(listOf(antesLucas), runBlocking { clientes.allClients() })
    }

    @Test
    fun `phone completion and skip reasons carry the client name only when it differs by contactNameKey`() {
        runBlocking {
            // 1. Nome diferente (Bruno -> Ana Souza), nome igual ignorando caixa/espaço (ana  souza -> Ana Souza),
            // e nome com acento diferente (Andre -> André).
            dao.saveClient(cliente("c-ana", "Ana Souza", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:ana", "+55 34 99610-1001", "c-ana"))
            dao.saveClient(cliente("c-bia", "Bia Lima", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:bia", "+55 34 99610-1002", "c-bia"))
            dao.saveClient(cliente("c-andre", "André Souza", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:andre", "+55 34 99610-1003", "c-andre"))

            // 2. Pulos em completarTelefones com nome diferente: DOIS_NUMEROS, MESMO_CLIENTE e TELEFONE_INVALIDO.
            dao.saveClient(cliente("c-carla", "Carla Dias", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:carla-1", "+55 34 99610-2001", "c-carla"))
            dao.saveMessagingBinding(conversa("wa:carla-2", "+55 34 3232-2002", "c-carla"))

            dao.saveClient(cliente("c-duda", "Duda Rocha", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:duda-1", "+55 34 99610-3001", "c-duda"))
            dao.saveMessagingBinding(conversa("wa:duda-2", "+55 34 99610-3002", "c-duda"))

            dao.saveClient(cliente("c-eva", "Eva Melo", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:eva", "+55 34 99610-4001", "c-eva"))

            // 3. Pulo DOIS_NUMEROS com nome igual (pelo nome): não repete o nome do cliente.
            dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
        }

        val bruno = contato("k-bruno", "Bruno", "(34) 99610-1001")
        val biaIgual = contato("k-bia", "bia  lima", "(34) 99610-1002")
        val andreSemAcento = contato("k-andre", "Andre Souza", "(34) 99610-1003")
        val doisDaCarla = contato("k-carla-dois", "Oficina Sul", "(34) 99610-2001", "(34) 3232-2002")
        val dudaA = contato("k-duda-a", "Duda Casa", "(34) 99610-3001")
        val dudaB = contato("k-duda-b", "Duda Trabalho", "(34) 99610-3002")
        val evaInvalido = ContatoCelular(
            contactId = 9001L,
            chave = "k-eva",
            nome = "Salão Eva",
            numeros = listOf(NumeroContato("(34) 99610-4001 ramal", "+5534996104001", Phone.TYPE_MOBILE, null)),
        )
        val gustavoDois = contato("k-gustavo-dois", "Gustavo Reis", "(34) 99610-5001", "(34) 3232-5002")
        val agenda = listOf(carlos, bruno, biaIgual, andreSemAcento, doisDaCarla, dudaA, dudaB, evaInvalido, gustavoDois)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(carlos)), agenda))

        val completados = recibo.linhas.filterIsInstance<LinhaImportacao.TelefoneCompletado>()
        assertEquals(
            setOf(
                LinhaImportacao.TelefoneCompletado("Bruno", "c-ana", "(34) 99610-1001", nomeCliente = "Ana Souza"),
                LinhaImportacao.TelefoneCompletado("bia  lima", "c-bia", "(34) 99610-1002", nomeCliente = null),
                LinhaImportacao.TelefoneCompletado("Andre Souza", "c-andre", "(34) 99610-1003", nomeCliente = "André Souza"),
                LinhaImportacao.TelefoneCompletado("Duda Casa", "c-duda", "(34) 99610-3001", nomeCliente = "Duda Rocha"),
            ),
            completados.toSet(),
        )
        assertEquals(
            setOf(
                LinhaImportacao.Pulado("Oficina Sul", MotivoPulo.DOIS_NUMEROS, nomeCliente = "Carla Dias"),
                LinhaImportacao.Pulado("Duda Trabalho", MotivoPulo.MESMO_CLIENTE, nomeCliente = "Duda Rocha"),
                LinhaImportacao.Pulado("Salão Eva", MotivoPulo.TELEFONE_INVALIDO, nomeCliente = "Eva Melo"),
                LinhaImportacao.Pulado("Gustavo Reis", MotivoPulo.DOIS_NUMEROS, nomeCliente = null),
            ),
            pulados(recibo).toSet(),
        )

        // Escolha de lista velha (Cliente e Bloquear) sobre quem já é cliente com outro nome também diz o nome do cadastro.
        val listaVelha = reconhecerContatos(listOf(bruno, biaIgual), emptyList(), emptyList(), truncado = false)
        val escolhaVelha = ContatosEscolhas(
            escolhas = escolhasValidas(
                listaVelha,
                mapOf(bruno.chave to MarcaContato(TipoEscolha.BLOQUEAR), biaIgual.chave to MarcaContato(TipoEscolha.CLIENTE)),
            ),
            completarTelefone = emptyList(),
        )
        val reciboVelho = recibo(gravar(escolhaVelha, listOf(bruno, biaIgual)))
        assertEquals(
            setOf(
                LinhaImportacao.Pulado("Bruno", MotivoPulo.JA_E_CLIENTE, nomeCliente = "Ana Souza"),
                LinhaImportacao.Pulado("bia  lima", MotivoPulo.JA_E_CLIENTE, nomeCliente = null),
            ),
            pulados(reciboVelho).toSet(),
        )
    }

    @Test
    fun `two-number contact only takes the provisional client when the chosen number is the one of the chat`() {
        val provisorio = cliente("c-maria", "+55 34 99711-1111", "", source = "whatsapp", confirmado = false)
        runBlocking {
            dao.saveClient(provisorio)
            dao.saveMessagingBinding(conversa("wa:maria", "+55 34 99711-1111", "c-maria"))
            dao.insertAppointment(horario("h-maria", "c-maria"))
        }
        val joao = contato("k-joao", "João Vizinho", "(34) 99822-2222", "(34) 99711-1111")
        fonte.leitura = lidos(listOf(joao))

        // Escolheu o número que não é o da conversa: ela é de outra pessoa, e o cadastro com o horário fica com ela.
        val outro = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao, 0))))
        val novo = outro.linhas.single() as LinhaImportacao.ClienteNovo
        assertTrue("nasce outro cadastro", novo.clientId != "c-maria")
        assertEquals(ConversaDoNovo.NAO_ESCREVEU, novo.conversa)
        assertEquals("(34) 99822-2222", runBlocking { dao.client(novo.clientId) }!!.phone)
        assertEquals(provisorio, runBlocking { dao.client("c-maria") })
        assertEquals("c-maria", runBlocking { dao.messagingBinding("wa:maria") }!!.clientId)
        assertEquals(setOf("h-maria"), runBlocking { clientes.appointmentIds("c-maria") }.toSet())
        desfazer(outro)
        assertEquals(provisorio, runBlocking { dao.client("c-maria") })

        // Escolheu o número da conversa: é a mesma pessoa, e o cadastro com o horário é aproveitado.
        val mesmo = recibo(gravar(daTela(listOf(joao), cliqueCliente(joao, 1))))
        assertEquals(listOf(LinhaImportacao.ClienteNovo("João Vizinho", "c-maria", ConversaDoNovo.LIGADA)), mesmo.linhas)
        assertEquals("(34) 99711-1111", runBlocking { dao.client("c-maria") }!!.phone)
        assertEquals(1, runBlocking { clientes.allClients().size })
    }

    @Test
    fun `provisional client by phone-label chat is reused on Cliente, keeps same client after label changes, and undo restores provisional`() {
        configurarRobo()
        val chatHeitor = "wa:" + "d1".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "prov-tel-${++sequencia}" })

        // 1. Desconhecido escreve mostrando só o número: nasce cadastro provisório esperando o nome.
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(
                        chatHeitor,
                        OperationalIdentitySource.SHORTCUT,
                        "+55 34 99610-3344",
                        listOf(OperationalEvent("ev-heitor-1", "Oi", relogio, false)),
                    ),
                )
            },
        )
        val provId = requireNotNull(runBlocking { dao.messagingBinding(chatHeitor)?.clientId })
        val antesProv = requireNotNull(runBlocking { dao.client(provId) })
        assertFalse(antesProv.nameConfirmed)
        assertEquals(Step.ASK_NAME.name, runBlocking { dao.conversation(chatHeitor) }!!.step)

        // 2. Dono salva na agenda e marca Cliente: entra como escolha (D3), não em completarTelefone, e aproveita o provisório.
        val heitor = contato("k-heitor", "Heitor Vizinho", "(34) 99610-3344")
        val agenda = listOf(heitor)
        fonte.leitura = lidos(agenda)
        val escolhas = daTela(agenda, cliqueCliente(heitor))
        assertEquals(listOf("Heitor Vizinho"), escolhas.escolhas.map { it.contato.contato.nome })
        assertTrue(escolhas.completarTelefone.isEmpty())

        relogio += 5_000L
        val recibo = recibo(runBlocking { imp.gravar(escolhas) })
        assertEquals(1, recibo.clientesNovos)
        assertEquals(0, recibo.pulados)
        assertEquals(
            listOf(LinhaImportacao.ClienteNovo("Heitor Vizinho", provId, ConversaDoNovo.LIGADA)),
            recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>(),
        )
        assertEquals("não duplica o cadastro provisório", 1, runBlocking { clientes.allClients().size })
        val confirmado = requireNotNull(runBlocking { dao.client(provId) })
        assertEquals("Heitor Vizinho", confirmado.name)
        assertEquals("(34) 99610-3344", confirmado.phone)
        assertTrue(confirmado.nameConfirmed)

        // 3. Próxima mensagem chega com o rótulo já trocado para o nome do contato: continua no mesmo cliente sem pedir nome.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(
                        chatHeitor,
                        OperationalIdentitySource.SHORTCUT,
                        "Heitor Vizinho",
                        listOf(OperationalEvent("ev-heitor-2", "Quero agendar", relogio, false)),
                    ),
                )
            },
        )
        val bindingDepois = requireNotNull(runBlocking { dao.messagingBinding(chatHeitor) })
        assertEquals("Heitor Vizinho", bindingDepois.displayLabel)
        assertEquals(provId, bindingDepois.clientId)
        assertEquals(Step.SERVICE.name, runBlocking { dao.conversation(chatHeitor) }!!.step)
        assertEquals(1, runBlocking { clientes.allClients().size })

        // 4. Desfazer devolve exatamente o cadastro provisório anterior (prévia == execução).
        val previsao = runBlocking { imp.preverDesfazer(recibo) }
        assertEquals(listOf("Heitor Vizinho"), previsao.deixamDeSerCliente)
        val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(previsao, efeito)
        assertEquals(antesProv, runBlocking { dao.client(provId) })
        assertEquals(provId, runBlocking { dao.messagingBinding(chatHeitor) }!!.clientId)
    }

    @Test
    fun `provisional client by phone-label chat blocks the real chat, undoes cleanly, and respects blocked, marker and doubt guards`() {
        val prov = cliente("c-tomas", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val chatTomas = conversa("wa:tomas", "+55 34 99610-7788", "c-tomas")
        runBlocking {
            dao.saveClient(prov)
            dao.saveMessagingBinding(chatTomas)
        }
        val tomas = contato("k-tomas", "Tomás Silva", "(34) 99610-7788")

        // 1. Marcar Bloquear bloqueia a conversa real (sem criar marcador) e Desfazer volta ao estado anterior.
        val reciboBloqueio = recibo(gravar(daTela(listOf(tomas), cliqueBloquear(tomas)), listOf(tomas)))
        assertEquals(listOf(LinhaImportacao.Bloqueado("Tomás Silva", jaEstava = false)), reciboBloqueio.linhas)
        assertTrue(runBlocking { dao.messagingBinding("wa:tomas") }!!.blocked)
        assertNull(runBlocking { dao.messagingBinding(preBlockId(tomas.chave)) })

        val prevBloq = runBlocking { importacao.preverDesfazer(reciboBloqueio) }
        assertEquals(listOf("Tomás Silva"), prevBloq.desbloqueados)
        assertEquals(prevBloq, desfazer(reciboBloqueio))
        assertFalse(runBlocking { dao.messagingBinding("wa:tomas") }!!.blocked)
        assertFalse(runBlocking { dao.messagingBinding("wa:tomas") }!!.paused)

        // 2. Conversa provisória já bloqueada: marcar Cliente pula com CONVERSA_BLOQUEADA e não confirma nem duplica.
        runBlocking { dao.saveMessagingBinding(chatTomas.copy(blocked = true, paused = true)) }
        val reciboBloqueada = recibo(gravar(daTela(listOf(tomas), cliqueCliente(tomas)), listOf(tomas)))
        assertEquals(0, reciboBloqueada.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Tomás Silva", MotivoPulo.CONVERSA_BLOQUEADA)), pulados(reciboBloqueada))
        assertEquals(listOf(prov), runBlocking { clientes.allClients() })

        // 3. Conversa provisória com marcador no cliente: a tela não oferece seletor, e escolha velha pula com TEM_MARCADOR.
        runBlocking {
            dao.saveMessagingBinding(chatTomas)
            dao.saveMessagingBinding(marcador(preBlockId("cliente:c-tomas"), "Cliente WhatsApp").copy(clientId = "c-tomas"))
        }
        assertTrue(daTela(listOf(tomas), cliqueCliente(tomas)).escolhas.isEmpty())
        val listaVelha = reconhecerContatos(listOf(tomas), emptyList(), emptyList(), truncado = false)
        val escolhaVelha = ContatosEscolhas(
            escolhas = escolhasValidas(listaVelha, mapOf(tomas.chave to MarcaContato(TipoEscolha.CLIENTE))),
            completarTelefone = emptyList(),
        )
        val reciboMarcador = recibo(gravar(escolhaVelha, listOf(tomas)))
        assertEquals(0, reciboMarcador.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Tomás Silva", MotivoPulo.TEM_MARCADOR)), pulados(reciboMarcador))
        assertEquals(listOf(prov), runBlocking { clientes.allClients() })

        // 4. Dúvida (outro contato tem o mesmo número): não aproveita o provisório ao marcar Cliente.
        runBlocking { clientes.deleteMessagingBinding(preBlockId("cliente:c-tomas")) }
        val tomasTrabalho = contato("k-tomas-trab", "Tomás Trabalho", "(34) 99610-7788")
        val agendaComDuvida = listOf(tomas, tomasTrabalho)
        val reciboDuvida = recibo(gravar(daTela(agendaComDuvida, cliqueCliente(tomas)), agendaComDuvida))
        assertEquals(1, reciboDuvida.clientesNovos)
        assertEquals(prov, runBlocking { dao.client("c-tomas") })
        assertEquals(2, runBlocking { clientes.allClients().size })
    }

    @Test
    fun `two-number contact recognized by phone label completes the matching number, keeps same client after label changes, undoes, and skips ambiguous or name matches`() {
        configurarRobo()
        val chatAna = "wa:" + "d2".repeat(32)
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "dois-num-${++sequencia}" })

        // 1. Ana Souza conversa pelo número e confirma o nome no robô (fica cliente confirmada sem telefone).
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(
                        chatAna,
                        OperationalIdentitySource.SHORTCUT,
                        "+55 34 99610-3344",
                        listOf(OperationalEvent("ev-ana-1", "Oi", relogio, false)),
                    ),
                )
            },
        )
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(
                        chatAna,
                        OperationalIdentitySource.SHORTCUT,
                        "+55 34 99610-3344",
                        listOf(OperationalEvent("ev-ana-2", "Ana Souza", relogio, false)),
                    ),
                )
            },
        )
        val anaId = requireNotNull(runBlocking { dao.messagingBinding(chatAna)?.clientId })
        assertEquals("Ana Souza", runBlocking { dao.client(anaId) }!!.name)
        assertEquals("", runBlocking { dao.client(anaId) }!!.phone)

        // 2. Contato Bruno tem fixo (1º) e celular (2º) que casou com o rótulo: completa com o celular, não pula.
        val brunoDois = ContatoCelular(
            contactId = 777L,
            chave = "k-bruno-dois",
            nome = "Bruno",
            numeros = listOf(num("(34) 3232-1100", Phone.TYPE_HOME), num("(34) 99610-3344", Phone.TYPE_MOBILE)),
        )
        val agenda = listOf(carlos, brunoDois)
        fonte.leitura = lidos(agenda)
        relogio += 5_000L
        val recibo = recibo(runBlocking { imp.gravar(daTela(agenda, cliqueCliente(carlos))) })
        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, recibo.pulados)
        assertEquals(
            listOf(LinhaImportacao.TelefoneCompletado("Bruno", anaId, "(34) 99610-3344", nomeCliente = "Ana Souza")),
            recibo.linhas.filterIsInstance<LinhaImportacao.TelefoneCompletado>(),
        )
        assertEquals("(34) 99610-3344", runBlocking { dao.client(anaId) }!!.phone)

        // 3. Mensagem seguinte chega com o rótulo já trocado para "Bruno": continua no mesmo cliente Ana Souza.
        relogio += 5_000L
        assertEquals(
            SendResult.Sent,
            runBlocking {
                proc.process(
                    OperationalBatch(
                        chatAna,
                        OperationalIdentitySource.SHORTCUT,
                        "Bruno",
                        listOf(OperationalEvent("ev-ana-3", "1", relogio, false)),
                    ),
                )
            },
        )
        val bindingAna = requireNotNull(runBlocking { dao.messagingBinding(chatAna) })
        assertEquals("Bruno", bindingAna.displayLabel)
        assertEquals(anaId, bindingAna.clientId)
        assertEquals(2, runBlocking { clientes.allClients().size })

        // 4. Desfazer remove Carlos e limpa só o telefone completado de Ana Souza.
        val previsao = runBlocking { imp.preverDesfazer(recibo) }
        assertEquals(listOf("Carlos Mendes"), previsao.saem)
        assertEquals(listOf("Ana Souza"), previsao.continuamSemTelefone)
        val efeito = (runBlocking { imp.desfazer(recibo) } as ResultadoDesfazer.Desfeito).efeito
        assertEquals(previsao, efeito)
        assertEquals("", runBlocking { dao.client(anaId) }!!.phone)
        assertEquals(listOf(anaId), runBlocking { clientes.allClients().map { it.id } })

        // 5. Quando os dois números casam com rótulos do mesmo cliente (prova não é única), volta a pular com DOIS_NUMEROS.
        runBlocking {
            dao.saveMessagingBinding(bindingAna.copy(displayLabel = "+55 34 99610-3344"))
            dao.saveMessagingBinding(conversa("wa:ana-fixo", "+55 34 3232-1100", anaId))
            dao.saveClient(cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"))
            dao.saveMessagingBinding(conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"))
        }
        val gustavoDois = contato("k-gustavo-2", "Gustavo Reis", "(34) 3232-9900", "(34) 99402-1177")
        val agendaPulo = listOf(carlos, brunoDois, gustavoDois)
        fonte.leitura = lidos(agendaPulo)
        val reciboPulo = recibo(runBlocking { imp.gravar(daTela(agendaPulo, cliqueCliente(carlos))) })
        assertEquals(0, reciboPulo.telefonesCompletados)
        assertEquals(
            setOf(
                LinhaImportacao.Pulado("Bruno", MotivoPulo.DOIS_NUMEROS, nomeCliente = "Ana Souza"),
                LinhaImportacao.Pulado("Gustavo Reis", MotivoPulo.DOIS_NUMEROS, nomeCliente = null),
            ),
            pulados(reciboPulo).toSet(),
        )
        assertEquals("", runBlocking { dao.client(anaId) }!!.phone)
        assertEquals("", runBlocking { dao.client("c-gustavo") }!!.phone)
    }

    @Test
    fun `truncated agenda ignores phone-label provisional and completion during import while keeping name recognition`() {
        val provTel = cliente("c-prov-tel", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val confTel = cliente("c-conf-tel", "Lúcia", "", source = "whatsapp")
        val provNome = cliente("c-prov-nome", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val confNome = cliente("c-conf-nome", "Clara Lima", "", source = "whatsapp")
        runBlocking {
            dao.saveClient(provTel)
            dao.saveClient(confTel)
            dao.saveClient(provNome)
            dao.saveClient(confNome)
            dao.saveMessagingBinding(conversa("wa:tel-prov", "+55 34 99610-3344", "c-prov-tel"))
            dao.saveMessagingBinding(conversa("wa:tel-conf", "+55 34 99710-4455", "c-conf-tel"))
            dao.saveMessagingBinding(conversa("wa:nome-prov", "Mateus Oficina", "c-prov-nome"))
            dao.saveMessagingBinding(conversa("wa:nome-conf", "Clara Lima", "c-conf-nome"))
        }
        val heitor = contato("k-heitor", "Heitor Vizinho", "(34) 99610-3344")
        val lucia = contato("k-lucia", "Lúcia Trabalho", "(34) 99710-4455")
        val mateus = contato("k-mateus", "Mateus Oficina", "(34) 99820-5566")
        val clara = contato("k-clara", "Clara Lima", "(34) 99930-6677")
        val agenda = listOf(heitor, lucia, mateus, clara)

        // Mesmo que as escolhas tenham vindo de uma tela antes do corte, gravar com agenda cortada recusa a prova pelo rótulo de telefone.
        val escolhas = daTela(agenda, cliqueCliente(heitor), cliqueCliente(mateus))
        fonte.leitura = lidos(agenda, truncado = true)

        val recibo = recibo(gravar(escolhas))

        // Pelo rótulo de telefone: não aproveita provisório nem completa telefone.
        assertEquals("provisório do rótulo de telefone fica intocado com agenda cortada", provTel, runBlocking { dao.client("c-prov-tel") })
        val heitorNovo = requireNotNull(clientePorNome("Heitor Vizinho"))
        assertTrue(heitorNovo.id != "c-prov-tel")
        assertEquals("telefone de cliente confirmado não é completado só pelo rótulo de telefone", "", runBlocking { dao.client("c-conf-tel") }!!.phone)

        // Pelo NOME: continua aproveitando provisório e completando telefone normalmente.
        val mateusConfirmado = requireNotNull(runBlocking { dao.client("c-prov-nome") })
        assertTrue(mateusConfirmado.nameConfirmed)
        assertEquals("(34) 99820-5566", mateusConfirmado.phone)
        assertEquals("(34) 99930-6677", runBlocking { dao.client("c-conf-nome") }!!.phone)
        assertEquals(2, recibo.clientesNovos)
        assertEquals(1, recibo.telefonesCompletados)
    }

    @Test
    fun `undo removes only junto marks created by this import and preserves pre-existing ones with their timestamp`() {
        configurarRobo()
        val mensagensLocais = FakeMessagingAdapter()
        var relogio = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val zona = ZoneId.of("America/Sao_Paulo")
        val proc = OperationalMessageProcessor(db, mensagensLocais, { true }, now = { relogio })
        val imp = ContatosImportacao(db, fonte, agora = { relogio }, novoId = { "junto-desf-${++sequencia}" })

        // Caso 1: marcador pré-existente (legado sem marcado: e sem junto:) + conversa aberta com o mesmo nome.
        val chatCelso1 = "wa:" + "a1".repeat(32)
        val chatCelso2 = "wa:" + "a2".repeat(32)
        val celso = contato("k-celso-junto", "Celso", "(34) 99511-2233", "(34) 99511-4455")
        val mCelso = preBlockId(celso.chave)
        runBlocking { dao.saveMessagingBinding(conversa(chatCelso1, "Celso").copy(lastSeenAt = relogio - 10_000L)) }
        fonte.leitura = lidos(listOf(celso))
        val escolhasCelso = daTela(listOf(celso), cliqueBloquear(celso))
        runBlocking { dao.saveMessagingBinding(marcador(mCelso, "Celso")) }
        assertNull(runBlocking { dao.inboundEventAt(juntoEventKey(mCelso, chatCelso1)) })

        relogio += 5_000L
        val horaImportacaoCelso = relogio
        val reciboCelso = recibo(runBlocking { imp.gravar(escolhasCelso) })
        assertEquals(horaImportacaoCelso, runBlocking { dao.inboundEventAt(juntoEventKey(mCelso, chatCelso1)) })

        // Prévia não pode apagar junto:.
        runBlocking { imp.preverDesfazer(reciboCelso) }
        assertEquals(horaImportacaoCelso, runBlocking { dao.inboundEventAt(juntoEventKey(mCelso, chatCelso1)) })

        // Desfazer remove o junto: que esta importação criou e mantém o marcador pré-existente.
        relogio += 5_000L
        runBlocking { imp.desfazer(reciboCelso) } as ResultadoDesfazer.Desfeito
        assertFalse(runBlocking { dao.messagingBinding(chatCelso1) }!!.blocked)
        assertNotNull("marcador pré-existente continua no banco", runBlocking { dao.messagingBinding(mCelso) })
        assertNull("Desfazer apaga o junto: criado nesta importação", runBlocking { dao.inboundEventAt(juntoEventKey(mCelso, chatCelso1)) })

        // Bloquear e depois desbloquear à mão essa conversa em Clientes NÃO apaga o marcador do contato: o robô segue calado para o outro número.
        runBlocking { assertTrue(ConversationBindings(db).block(chatCelso1)) }
        val modeloCelso = runBlocking {
            montarClientes(
                clients = clientes.allClients(),
                bindings = clientes.allMessagingBindings(),
                sessions = emptyList(),
                appointments = emptyList(),
                now = relogio,
                zone = zona,
                filtro = FiltroClientes.BLOQUEADOS,
            )
        }
        val detalheCelso = runBlocking {
            montarDetalhe(modeloCelso.linhas.single(), clientes.allClients(), clientes.allMessagingBindings(), emptyList(), emptyList(), relogio, zona, RoboAgora.RESPONDE)
        }
        relogio += 5_000L
        assertEquals(1, runBlocking { ClientesAcoes(db).desbloquear(detalheCelso.desbloquearConversaIds, relogio) })
        assertFalse(runBlocking { dao.messagingBinding(chatCelso1) }!!.blocked)
        assertNotNull("marcador do contato sobrevive ao desbloqueio à mão da conversa", runBlocking { dao.messagingBinding(mCelso) })
        relogio += 5_000L
        assertNull(
            runBlocking {
                proc.process(OperationalBatch(chatCelso2, OperationalIdentitySource.SHORTCUT, "Celso", listOf(OperationalEvent("ev-celso-2", "Oi", relogio, false))))
            },
        )
        assertTrue("o outro número do contato bloqueado continua bloqueado", runBlocking { dao.messagingBinding(chatCelso2) }!!.blocked)
        assertTrue("robô não responde a quem o dono bloqueou", mensagensLocais.sent.isEmpty())

        // Caso 2: junto: pré-existente (com hora antiga) fica intacto com a hora dele; só o novo é removido no Desfazer.
        val chatRenan1 = "wa:" + "b1".repeat(32)
        val chatRenan2 = "wa:" + "b2".repeat(32)
        val renan = contato("k-renan-junto", "Renan", "(34) 99622-1100", "(34) 99622-2200")
        val mRenan = preBlockId(renan.chave)
        val horaAntiga = relogio - 60_000L
        runBlocking {
            dao.saveMessagingBinding(conversa(chatRenan1, "+55 34 99622-1100", bloqueada = true))
            dao.saveMessagingBinding(conversa(chatRenan2, "+55 34 99622-2200", bloqueada = false))
        }
        fonte.leitura = lidos(listOf(renan))
        val escolhasRenan = daTela(listOf(renan), cliqueBloquear(renan))
        runBlocking {
            dao.saveMessagingBinding(marcador(mRenan, "Renan"))
            gravarMarcaComHora(dao, marcadoEventKey(mRenan), horaAntiga)
            dao.insertEvent(InboundEventEntity(juntoEventKey(mRenan, chatRenan1), horaAntiga))
        }

        relogio += 5_000L
        val horaImportacaoRenan = relogio
        val reciboRenan = recibo(runBlocking { imp.gravar(escolhasRenan) })
        assertEquals("junto: pré-existente manteve a hora antiga", horaAntiga, runBlocking { dao.inboundEventAt(juntoEventKey(mRenan, chatRenan1)) })
        assertEquals("junto: novo recebeu a hora desta importação", horaImportacaoRenan, runBlocking { dao.inboundEventAt(juntoEventKey(mRenan, chatRenan2)) })

        relogio += 5_000L
        runBlocking { imp.desfazer(reciboRenan) } as ResultadoDesfazer.Desfeito
        assertEquals("junto: pré-existente sobrevive ao Desfazer com a mesma hora", horaAntiga, runBlocking { dao.inboundEventAt(juntoEventKey(mRenan, chatRenan1)) })
        assertNull("junto: criado nesta importação foi apagado no Desfazer", runBlocking { dao.inboundEventAt(juntoEventKey(mRenan, chatRenan2)) })
        assertEquals(horaAntiga, runBlocking { dao.inboundEventAt(marcadoEventKey(mRenan)) })

        // Caso 3: junto: criado nesta importação, mas substituído por outra hora depois, não é apagado pelo Desfazer antigo.
        val chatSandro = "wa:" + "c1".repeat(32)
        val sandro = contato("k-sandro-junto", "Sandro", "(34) 99633-1100", "(34) 99633-2200")
        val mSandro = preBlockId(sandro.chave)
        runBlocking { dao.saveMessagingBinding(conversa(chatSandro, "+55 34 99633-1100")) }
        fonte.leitura = lidos(listOf(sandro))
        val escolhasSandro = daTela(listOf(sandro), cliqueBloquear(sandro))
        runBlocking { dao.saveMessagingBinding(marcador(mSandro, "Sandro")) }

        relogio += 5_000L
        val reciboSandro = recibo(runBlocking { imp.gravar(escolhasSandro) })
        val horaMaisNova = relogio + 30_000L
        runBlocking { gravarMarcaComHora(dao, juntoEventKey(mSandro, chatSandro), horaMaisNova) }

        relogio += 40_000L
        runBlocking { imp.desfazer(reciboSandro) } as ResultadoDesfazer.Desfeito
        assertEquals("junto: recriado com hora mais nova não é apagado por Desfazer antigo", horaMaisNova, runBlocking { dao.inboundEventAt(juntoEventKey(mSandro, chatSandro)) })
    }

    @Test
    fun `turning into client skips with conversa bloqueada when an unlinked blocked conversation has the contact phone label`() {
        val chatBloq = "wa:" + "d9".repeat(32)
        val fabio = contato("k-fabio-bloq", "Fábio Ferreira", "(34) 99610-3344")
        runBlocking { dao.saveMessagingBinding(conversa(chatBloq, "+55 34 99610-3344", clientId = null, bloqueada = true)) }

        val recibo = recibo(gravar(daTela(listOf(fabio), cliqueCliente(fabio)), listOf(fabio)))

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Fábio Ferreira", MotivoPulo.CONVERSA_BLOQUEADA)), pulados(recibo))
        assertTrue("não cria cadastro para telefone de conversa bloqueada sem cliente", runBlocking { clientes.allClients() }.isEmpty())
        val conversaDepois = requireNotNull(runBlocking { dao.messagingBinding(chatBloq) })
        assertTrue("conversa continua bloqueada", conversaDepois.blocked)
        assertNull("conversa continua sem cliente", conversaDepois.clientId)

        // Contato com 2 números: escolher o outro número (livre) continua virando cliente e não desbloqueia a conversa do 1º.
        val fabioDois = contato("k-fabio-dois", "Fábio Casa", "(34) 99610-3344", "(34) 3232-8899")
        val reciboOutroNumero = recibo(gravar(daTela(listOf(fabioDois), cliqueCliente(fabioDois, indice = 1)), listOf(fabioDois)))
        assertEquals(1, reciboOutroNumero.clientesNovos)
        assertTrue(pulados(reciboOutroNumero).isEmpty())
        assertTrue("conversa bloqueada do 1º número segue intacta", runBlocking { dao.messagingBinding(chatBloq) }!!.blocked)

        // DDD diferente não barra o cadastro.
        val fabioSp = contato("k-fabio-sp", "Fábio SP", "(11) 99610-3344")
        val reciboOutroDdd = recibo(gravar(daTela(listOf(fabioSp), cliqueCliente(fabioSp)), listOf(fabioSp)))
        assertEquals(1, reciboOutroDdd.clientesNovos)
        assertTrue(pulados(reciboOutroDdd).isEmpty())
    }

    @Test
    fun `blocking a contact with a pending confirmation records the warning only after the import commits`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = MessagingSettings(context)
        val callbackInTx = mutableListOf<Boolean>()
        val imp = ContatosImportacao(
            db,
            fonte,
            agora = { agora },
            novoId = { "novo-${++sequencia}" },
            onLeftWaiting = { avisos += it },
            onCancelledConfirmations = { clientId, confirmations ->
                callbackInTx += db.inTransaction()
                recordUnsentConfirmationWarning(db, settings, clientId, confirmations)
            },
        )
        val chat = "wa:" + "e5".repeat(32)
        val provId = "prov-imp-bloq"
        val otavio = contato("k-otavio-bloq", "Otávio Neves", "(34) 99622-5566")
        val sergio = contato("k-sergio-bloq", "Sérgio Braga", "(34) 99622-7788")
        val marcadorSergio = preBlockId(sergio.chave)
        runBlocking {
            dao.saveClient(cliente(provId, "Otávio Neves", "", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa(chat, "Otávio Neves", clientId = provId))
            dao.enqueue(OutboxEntity("reply:ev-imp-bloq", chat, "Horário confirmado", "confirm:ev-imp-bloq|a:apt-imp-1"))
        }
        val agenda = listOf(otavio, sergio)
        fonte.leitura = lidos(agenda)
        val escolhas = daTela(agenda, cliqueBloquear(otavio), cliqueBloquear(sergio))

        // Falha no 2º contato (depois de bloquear Otávio na mesma transação): rollback mantém confirmação PENDING e sem aviso.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_imp_second BEFORE INSERT ON messaging_bindings WHEN NEW.conversationId = '$marcadorSergio' " +
                "BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val falhou = try {
            runBlocking { imp.gravar(escolhas) }
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_imp_second")
        }
        assertEquals(ResultadoGravacao.Falhou, falhou)
        assertEquals("PENDING", runBlocking { dao.outboxMessage("reply:ev-imp-bloq")?.state })
        assertTrue(callbackInTx.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Sem falha: grava, cancela confirmação e registra aviso fora da transação.
        val gravado = recibo(runBlocking { imp.gravar(escolhas) })
        assertEquals(2, gravado.bloqueados)
        assertEquals("CANCELLED", runBlocking { dao.outboxMessage("reply:ev-imp-bloq")?.state })
        assertEquals(listOf(false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-imp-bloq"))
        assertEquals(
            listOf("A resposta para Otávio Neves já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."),
            settings.dismissedConfirmationWarnings.map { it.message },
        )
    }

    @Test
    fun `long contact name with emoji at position 120 does not split surrogate pair in client or block marker`() {
        val nomeClienteEmoji = "A".repeat(119) + "\uD83D\uDE0E"
        val nomeBloqueioEmoji = "B".repeat(119) + "\uD83D\uDE0E"
        val cli = contato("k-emoji-cli", nomeClienteEmoji, "(34) 99111-2233")
        val bloq = contato("k-emoji-bloq", nomeBloqueioEmoji, "(34) 99111-2244")
        val agenda = listOf(cli, bloq)
        fonte.leitura = lidos(agenda)

        val recibo = recibo(gravar(daTela(agenda, cliqueCliente(cli), cliqueBloquear(bloq)), agenda))

        val salvo = runBlocking { clientes.allClients() }.single()
        assertEquals("A".repeat(119), salvo.name)
        assertFalse(salvo.name.last().isHighSurrogate())
        assertEquals("A".repeat(119), origemDe(salvo).nomeNoWhatsApp)
        val marcador = requireNotNull(runBlocking { dao.messagingBinding(preBlockId(bloq.chave)) })
        assertEquals("B".repeat(119), marcador.displayLabel)
        assertFalse(marcador.displayLabel.last().isHighSurrogate())

        val efeito = desfazer(recibo)
        assertEquals(listOf("A".repeat(119)), efeito.saem)
        assertEquals(listOf(nomeBloqueioEmoji), efeito.desbloqueados)
        assertNull(runBlocking { dao.messagingBinding(preBlockId(bloq.chave)) })
    }

    @Test
    fun `blocking unnamed contact matched by phone blocks the real conversation without creating a marker and undo restores it`() {
        val chatUnico = "wa:" + "a1".repeat(32)
        val semNome = contato("k-sem-nome-1", "(34) 99877-1203", "(34) 99877-1203")
        runBlocking { dao.saveMessagingBinding(conversa(chatUnico, "+55 34 99877-1203")) }
        fonte.leitura = lidos(listOf(semNome))

        val recibo = recibo(gravar(daTela(listOf(semNome), cliqueBloquear(semNome)), listOf(semNome)))

        assertEquals(1, recibo.bloqueados)
        assertTrue(pulados(recibo).isEmpty())
        assertTrue(runBlocking { dao.messagingBinding(chatUnico) }!!.blocked)
        assertTrue("não grava marcador com rótulo de telefone", runBlocking { clientes.contactPreBlocks() }.isEmpty())
        assertEquals(listOf(chatUnico), avisos)
        val previsao = runBlocking { importacao.preverDesfazer(recibo) }
        val efeito = desfazer(recibo)
        assertEquals(previsao, efeito)
        assertEquals(listOf("(34) 99877-1203"), efeito.desbloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chatUnico) }!!.blocked)

        // Sem nome e com dois números (só um tem conversa real): bloqueia a conversa alcançada e não cria marcador inválido.
        val outroBanco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val chatDois = "wa:" + "a2".repeat(32)
            val semNomeDois = contato("k-sem-nome-2", "(34) 99877-1204", "(34) 99877-1204", "(34) 98811-4455")
            val semConversa = contato("k-sem-nome-3", "(34) 99777-0000", "(34) 99777-0000")
            runBlocking { outroBanco.dao().saveMessagingBinding(conversa(chatDois, "+55 34 99877-1204")) }
            val imp = ContatosImportacao(outroBanco, FonteFalsa(lidos(listOf(semNomeDois, semConversa))), agora = { agora }, novoId = { "sn-${++sequencia}" })
            val lista = runBlocking {
                reconhecerContatos(listOf(semNomeDois, semConversa), outroBanco.clientesDao().allClients(), outroBanco.clientesDao().allMessagingBindings(), truncado = false)
            }
            val escolhas = ContatosEscolhas(
                escolhasValidas(lista, mapOf(semNomeDois.chave to MarcaContato(TipoEscolha.BLOQUEAR), semConversa.chave to MarcaContato(TipoEscolha.BLOQUEAR))),
                emptyList(),
            )
            val r = (runBlocking { imp.gravar(escolhas) } as ResultadoGravacao.Gravado).recibo
            assertEquals(1, r.bloqueados)
            assertTrue(runBlocking { outroBanco.dao().messagingBinding(chatDois) }!!.blocked)
            assertTrue(runBlocking { outroBanco.clientesDao().contactPreBlocks() }.isEmpty())
            assertEquals(listOf("(34) 99777-0000" to MotivoPulo.NOME_NAO_SERVE), pulados(r).map { it.nome to it.motivo })
        } finally {
            outroBanco.close()
        }
    }

    @Test
    fun `two contacts whose names differ only after character 120 do not receive the same pending nomeNoWhatsApp in one import`() {
        val prefixo = "A".repeat(120)
        val primeiro = contato("k-longo-1", "$prefixo Um", "(34) 99200-0001")
        val segundo = contato("k-longo-2", "$prefixo Dois", "(34) 99200-0002")
        val emojiA = contato("k-emoji-1", "C".repeat(119) + "\uD83D\uDE0E1", "(34) 99200-0003")
        val emojiB = contato("k-emoji-2", "C".repeat(119) + "\uD83D\uDE0E2", "(34) 99200-0004")
        val agenda = listOf(primeiro, segundo, emojiA, emojiB)
        fonte.leitura = lidos(agenda)

        val recibo = recibo(
            gravar(daTela(agenda, cliqueCliente(primeiro), cliqueCliente(segundo), cliqueCliente(emojiA), cliqueCliente(emojiB)), agenda),
        )

        assertEquals(4, recibo.clientesNovos)
        val salvos = runBlocking { clientes.allClients() }
        val longos = salvos.filter { it.name == prefixo }
        assertEquals(2, longos.size)
        // Com contactNameKey120, os dois colidem no rótulo de 120 chars do WhatsApp (nomeRepetido = true) e nenhum recebe nome pendente.
        assertEquals(0, longos.count { origemDe(it).nomeNoWhatsApp == prefixo })
        assertEquals(2, longos.count { origemDe(it).nomeNoWhatsApp == null })

        val comEmoji = salvos.filter { it.name == "C".repeat(119) }
        assertEquals(2, comEmoji.size)
        assertEquals(0, comEmoji.count { origemDe(it).nomeNoWhatsApp == "C".repeat(119) })
        assertEquals(2, comEmoji.count { origemDe(it).nomeNoWhatsApp == null })
        assertTrue(comEmoji.none { it.name.last().isHighSurrogate() })
    }
}
