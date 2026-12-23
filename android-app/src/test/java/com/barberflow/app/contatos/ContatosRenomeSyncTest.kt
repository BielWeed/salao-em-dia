package com.barberflow.app.contatos

import android.Manifest
import android.app.Application
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Aprender o nome novo do contato ao abrir Clientes. Elenco inventado do desenho (mudancas.md): nada aqui é gente de
 * verdade. Os contatos vêm de uma fonte de mentira (só o que o teste mandou) e o banco é o Room de verdade, em memória.
 *
 * O cliente trazido dos contatos só é renomeado pela CHAVE do contato (o hash dela vai em `clients.source`); o telefone
 * só serve para achar o contato de um marcador de bloqueio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosRenomeSyncTest {
    private lateinit var db: AppDatabase
    private lateinit var acoes: ClientesAcoes

    @Before fun setUp() {
        ContatosProviderFalso.zerar()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        acoes = ClientesAcoes(db)
    }

    @After fun tearDown() = db.close()

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    /** Fonte de mentira: devolve a leitura combinada e conta quantas vezes foi chamada. */
    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        var chamadas = 0
        override suspend fun ler(): LeituraContatos {
            chamadas++
            return leitura
        }
    }

    private fun lidos(vararg contatos: ContatoCelular, truncado: Boolean = false) = LeituraContatos.Lidos(contatos.toList(), truncado)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { NumeroContato(it, null, Phone.TYPE_MOBILE, null) })

    private fun sincronizar(leitura: LeituraContatos, temPermissao: Boolean = true): ResultadoRenomeSync = runBlocking {
        ContatosRenomeSync(db, FonteFalsa(leitura), { temPermissao }).sincronizar()
    }

    /** Cliente trazido dos contatos. [chave] é a LOOKUP_KEY do contato (o que a T13 grava); sem ela é o formato antigo. */
    private fun trazido(id: String, nome: String, telefone: String, nomeNoWhatsApp: String?, apelido: String? = null, chave: String? = null) =
        ClientEntity(id, nome, telefone, encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, chave?.let { preBlockId(it) })))

    private fun origemDe(clientId: String): OrigemCliente.Contatos =
        decodeOrigem(runBlocking { dao.client(clientId) }!!.source) as OrigemCliente.Contatos

    private fun marcador(id: String, rotulo: String, clientId: String? = null) = MessagingBindingEntity(
        conversationId = id, displayLabel = rotulo, clientId = clientId, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L,
    )

    private fun conversa(id: String, rotulo: String, clientId: String?, bloqueada: Boolean = false) = MessagingBindingEntity(
        conversationId = id, displayLabel = rotulo, clientId = clientId, paused = false, lastSeenAt = 5_000L, blocked = bloqueada,
    )

    private fun concluido(resultado: ResultadoRenomeSync) = resultado as ResultadoRenomeSync.Concluido

    private fun todasAsLinhas(): Pair<List<ClientEntity>, List<MessagingBindingEntity>> = runBlocking {
        val reais = listOf("wa:conversa-real", "wa:outra-conversa").mapNotNull { dao.messagingBinding(it) }
        val ids = listOf("c-carlos", "c-diego", "c-gustavo", "c-paulo", "c-mae", "c-rafael", "c-manual", "c-robo", "c-escreveu", "c-outro")
        ids.mapNotNull { dao.client(it) } to (clientes.contactPreBlocks() + reais).distinctBy { it.conversationId }.sortedBy { it.conversationId }
    }

    // ------------------------------------------------------------------ o caso feliz

    @Test
    fun `renamed contact updates pending name and keeps old as alias`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))

        // O contato mudou de nome (e de telefone): quem manda é a chave dele, o telefone não conta.
        val r = concluido(sincronizar(lidos(contato("k-carlos", "Carlos Mendes Filho", "(34) 90000-0000"))))

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        val origem = origemDe("c-carlos")
        assertEquals("Carlos Mendes Filho", origem.nomeNoWhatsApp)
        assertEquals("Carlos Mendes", origem.apelido)
        assertEquals(preBlockId("k-carlos"), origem.chaveHash)
        // O nome e o telefone que o dono vê no cliente não mudam: só o que o robô aprende.
        val carlos = requireNotNull(dao.client("c-carlos"))
        assertEquals("Carlos", carlos.name)
        assertEquals("(34) 99877-1203", carlos.phone)
    }

    @Test
    fun `renamed blocked contact keeps blocking under new name`() = runBlocking {
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-diego"))
        assertTrue(acoes.preBloquearCliente("c-diego", "Diego Costa"))
        val idDoMarcador = preBlockId("cliente:c-diego")

        val r = concluido(sincronizar(lidos(contato("k-diego", "Diego Costa Jr", "(34) 99811-2020"))))

        assertEquals(1, r.marcadoresAtualizados)
        val marcador = requireNotNull(dao.messagingBinding(idDoMarcador))
        assertEquals("Diego Costa Jr", marcador.displayLabel)
        assertTrue(marcador.blocked)
        assertEquals(0L, marcador.lastSeenAt)
        assertTrue(isContactPreBlock(marcador))
        assertEquals("c-diego", marcador.clientId)
        // O robô acha o bloqueio pelo nome que o WhatsApp mostra agora (a mesma chave que ele usa).
        assertEquals(contactNameKey("Diego Costa Jr"), contactNameKey(marcador.displayLabel))
        // E a lista de contatos continua mostrando "bloqueado" para este contato.
        val reconhecido = reconhecerContatos(
            listOf(contato("k-diego", "Diego Costa Jr", "(34) 99811-2020")),
            listOf(requireNotNull(dao.client("c-diego"))),
            listOf(marcador),
            truncado = false,
        ).single()
        assertEquals(idDoMarcador, reconhecido.marcadorId)
        // O cliente também aprendeu o nome novo e guardou o antigo como apelido.
        assertEquals("Diego Costa Jr", origemDe("c-diego").nomeNoWhatsApp)
        assertEquals("Diego Costa", origemDe("c-diego").apelido)
    }

    @Test
    fun `blocked contact without client is found by its lookup key and keeps its id`() = runBlocking {
        val id = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(id, "Distribuidora Gelo"))

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Gelo Distribuidora", "(34) 3232-1100"))))

        assertEquals(1, r.marcadoresAtualizados)
        val marcador = requireNotNull(dao.messagingBinding(id))
        assertEquals("Gelo Distribuidora", marcador.displayLabel)
        assertNull(marcador.clientId)
        assertTrue(isContactPreBlock(marcador))
        assertEquals(1, clientes.contactPreBlocks().size)
    }

    @Test
    fun `marker seeded by an old lookup key is recreated under the new key and stays the only one`() = runBlocking {
        dao.saveClient(trazido("c-rafael", "Rafael", "(34) 99444-5566", nomeNoWhatsApp = "Rafael Antigo", chave = "k-nova"))
        val idAntigo = preBlockId("k-velha")
        dao.saveMessagingBinding(marcador(idAntigo, "Rafael Antigo", "c-rafael"))

        sincronizar(lidos(contato("k-nova", "Rafael Novo", "(34) 99444-5566")))

        assertNull(dao.messagingBinding(idAntigo))
        val novo = requireNotNull(dao.messagingBinding(preBlockId("k-nova")))
        assertEquals("Rafael Novo", novo.displayLabel)
        assertEquals("c-rafael", novo.clientId)
        assertTrue(isContactPreBlock(novo))
        assertEquals(listOf(preBlockId("k-nova")), clientes.contactPreBlocks().map { it.conversationId })
    }

    // ------------------------------------------------------------------ permissão

    @Test
    fun `without permission does nothing`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Distribuidora Gelo"))
        val antes = todasAsLinhas()
        val fonte = FonteFalsa(lidos(contato("k-carlos", "Carlos Novo", "+55 34 99877-1203"), contato("k-gelo", "Gelo Novo", "(34) 3232-1100")))

        // O celular não deu a permissão: nem lê os contatos.
        val semPermissao = ContatosRenomeSync(db, fonte, { false }).sincronizar()
        assertEquals(ResultadoRenomeSync.SemPermissao, semPermissao)
        assertEquals(0, fonte.chamadas)
        assertEquals(antes, todasAsLinhas())

        // O celular negou na hora de ler (permissão tirada no meio).
        fonte.leitura = LeituraContatos.SemPermissao
        assertEquals(ResultadoRenomeSync.SemPermissao, ContatosRenomeSync(db, fonte, { true }).sincronizar())
        assertEquals(antes, todasAsLinhas())

        // Os contatos não responderam.
        fonte.leitura = LeituraContatos.Falhou
        assertEquals(ResultadoRenomeSync.Falhou, ContatosRenomeSync(db, fonte, { true }).sincronizar())
        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `nothing to learn does not even read the contacts`() = runBlocking {
        // Cliente cadastrado à mão, cliente que já escreveu e cliente de formato antigo (sem a chave do contato):
        // não há nome a aprender, porque ninguém é achado sem a chave.
        dao.saveClient(ClientEntity("c-manual", "Marcos Silva", "(34) 99555-1010", null))
        dao.saveClient(ClientEntity("c-escreveu", "Gustavo Reis", "(34) 99321-4455", encodeOrigem(OrigemCliente.Contatos(chaveHash = preBlockId("k-g")))))
        dao.saveClient(trazido("c-paulo", "Paulo", "(34) 99877-1203", nomeNoWhatsApp = "Paulo Freitas"))
        val fonte = FonteFalsa(lidos(contato("k-1", "Outro Nome", "(34) 99877-1203")))

        assertEquals(ResultadoRenomeSync.Concluido(0, 0), ContatosRenomeSync(db, fonte, { true }).sincronizar())
        assertEquals(0, fonte.chamadas)

        // Basta um marcador de bloqueio para valer a leitura.
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Distribuidora Gelo"))
        ContatosRenomeSync(db, fonte, { true }).sincronizar()
        assertEquals(1, fonte.chamadas)
    }

    @Test
    fun `entry point checks the real permission and never asks for it`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
        ContatosProviderFalso.linhas = listOf(
            mapOf(
                Phone.CONTACT_ID to 1L, Phone.LOOKUP_KEY to "k-carlos", Phone.DISPLAY_NAME_PRIMARY to "Carlos Mendes Filho",
                Phone.NUMBER to "(34) 99877-1203", Phone.NORMALIZED_NUMBER to "+5534998771203", Phone.TYPE to Phone.TYPE_MOBILE, Phone.LABEL to null,
            ),
        )
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))

        // Sem a permissão: nenhuma consulta aos contatos e nada muda.
        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS)
        assertEquals(ResultadoRenomeSync.SemPermissao, sincronizarNomesDosContatos(app, db))
        assertEquals(0, ContatosProviderFalso.consultas.size)
        assertEquals("Carlos Mendes", origemDe("c-carlos").nomeNoWhatsApp)

        // Com a permissão (que o dono já deu antes, em outra tela): uma consulta só de leitura, fora da thread principal.
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val r = concluido(sincronizarNomesDosContatos(app, db))
        assertEquals(1, r.clientesAtualizados)
        assertEquals("Carlos Mendes Filho", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals(1, ContatosProviderFalso.consultas.size)
        assertFalse(ContatosProviderFalso.consultas.single().naThreadPrincipal)
        assertEquals(0, ContatosProviderFalso.escritas.get())
    }

    // ------------------------------------------------------------------ quem nunca é tocado

    @Test
    fun `client that already wrote is never touched`() = runBlocking {
        // Já escreveu: o nome pendente foi limpo (a chave fica) ou o cliente tem conversa de verdade.
        dao.saveClient(ClientEntity("c-escreveu", "Gustavo Reis", "(34) 99321-4455", encodeOrigem(OrigemCliente.Contatos(chaveHash = preBlockId("k-escreveu")))))
        dao.saveClient(trazido("c-gustavo", "Gustavo", "(34) 99123-0000", nomeNoWhatsApp = "Gustavo Velho", chave = "k-gustavo"))
        dao.saveMessagingBinding(conversa("wa:conversa-real", "Gustavo Velho", "c-gustavo"))
        val antes = todasAsLinhas()

        val r = concluido(
            sincronizar(
                lidos(
                    contato("k-escreveu", "Gustavo Novo", "(34) 99321-4455"),
                    contato("k-gustavo", "Gustavo Outro", "(34) 99123-0000"),
                ),
            ),
        )

        assertEquals(0, r.clientesAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertEquals(OrigemCliente.Contatos(chaveHash = preBlockId("k-escreveu")), origemDe("c-escreveu"))
        assertEquals("Gustavo Velho", origemDe("c-gustavo").nomeNoWhatsApp)
    }

    @Test
    fun `manual and robot clients are never touched even when a renamed contact has their phone`() = runBlocking {
        dao.saveClient(ClientEntity("c-manual", "Marcos Silva", "(34) 99555-1010", null))
        dao.saveClient(ClientEntity("c-robo", "Renato Dias", "(34) 99555-2020", "whatsapp", nameConfirmed = false))
        val antes = todasAsLinhas()

        val r = concluido(sincronizar(lidos(contato("k-1", "Marcos Novo", "(34) 99555-1010"), contato("k-2", "Renato Novo", "(34) 99555-2020"))))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertNull(dao.client("c-manual")!!.source)
        assertEquals("whatsapp", dao.client("c-robo")!!.source)
    }

    @Test
    fun `a real blocked conversation is never treated as a marker`() = runBlocking {
        // Bloqueada de verdade (lastSeenAt > 0) com o nome que o contato tinha: o robô a atualiza sozinho, a sincronização não mexe.
        dao.saveMessagingBinding(conversa("wa:conversa-real", "Distribuidora Gelo", null, bloqueada = true))
        val antes = todasAsLinhas()

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Gelo Distribuidora", "(34) 3232-1100"))))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertEquals("Distribuidora Gelo", dao.messagingBinding("wa:conversa-real")!!.displayLabel)
    }

    @Test
    fun `client with a marker but no conversation still learns the name`() = runBlocking {
        // O marcador também liga ao cliente (bindingsOfClientAll o conta), mas não é conversa: não impede aprender.
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-diego"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-diego"), "Diego Costa", "c-diego"))

        val r = concluido(sincronizar(lidos(contato("k-diego", "Diego C. Costa", "(34) 99811-2020"))))

        assertEquals(1, r.clientesAtualizados)
        assertEquals("Diego C. Costa", origemDe("c-diego").nomeNoWhatsApp)
    }

    // ------------------------------------------------------------------ o cliente só se renomeia pela chave

    @Test
    fun `a deleted contact and another one with the same phone never renames the client`() = runBlocking {
        // A Mãe foi apagada da agenda; sobrou o Pai, que tem o mesmo telefone fixo de casa. Pelo telefone, o cliente
        // "Mãe" viraria "Pai": um estranho virando o cliente. Pela chave, a Mãe simplesmente não está mais lá.
        dao.saveClient(trazido("c-mae", "Mãe", "(34) 3232-1100", nomeNoWhatsApp = "Mãe", chave = "k-mae"))
        val antes = todasAsLinhas()

        val r = concluido(sincronizar(lidos(contato("k-pai", "Pai", "(34) 3232-1100"))))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertEquals("Mãe", origemDe("c-mae").nomeNoWhatsApp)
        assertNull(origemDe("c-mae").apelido)
    }

    @Test
    fun `a client from the old format without the contact key is never renamed`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes"))
        val antes = todasAsLinhas()

        // Telefone certo, único, com DDD, nome antigo sumido: no formato antigo isso não basta.
        val r = concluido(sincronizar(lidos(contato("k-novo", "Carlos Novo", "(34) 99877-1203"))))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertNull(origemDe("c-carlos").chaveHash)
    }

    @Test
    fun `client without phone is still found by the contact key`() = runBlocking {
        dao.saveClient(trazido("c-paulo", "Paulo", "", nomeNoWhatsApp = "Paulo Freitas", chave = "k-paulo"))

        val r = concluido(sincronizar(lidos(contato("k-paulo", "Paulo F.", "(34) 99877-1203"))))

        assertEquals(1, r.clientesAtualizados)
        assertEquals("Paulo F.", origemDe("c-paulo").nomeNoWhatsApp)
        assertEquals("", dao.client("c-paulo")!!.phone)
    }

    @Test
    fun `a new name shared with another contact never becomes a pending name`() = runBlocking {
        // Nome repetido: nenhuma ligação automática (o robô perguntaria quem é, e o dono usa "É um cliente que já tenho").
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        val antes = todasAsLinhas()

        sincronizar(lidos(contato("k-carlos", "Rafael", "(34) 99877-1203"), contato("k-2", "Rafael", "(34) 99000-0001")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `a new name that another client already uses never becomes a pending name`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(ClientEntity("c-manual", "Rafael", "(34) 99555-1010", null))
        val antes = todasAsLinhas()

        sincronizar(lidos(contato("k-carlos", "Rafael", "(34) 99877-1203")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `a new name that cannot identify anyone is not learned`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-diego"))
        dao.saveClient(trazido("c-paulo", "Paulo", "(34) 99444-5566", nomeNoWhatsApp = "Paulo Freitas", chave = "k-paulo"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-diego"), "Diego Costa", "c-diego"))
        val antes = todasAsLinhas()

        // O dono apagou o nome (o contato passa a se chamar pelo número), ou o nome começa com "~".
        sincronizar(
            lidos(
                contato("k-carlos", "+55 34 99877-1203", "(34) 99877-1203"),
                contato("k-diego", "(34) 99811-2020", "(34) 99811-2020"),
                contato("k-paulo", "~Paulo", "(34) 99444-5566"),
            ),
        )

        assertEquals(antes, todasAsLinhas())
    }

    // ------------------------------------------------------------------ o marcador por telefone: dúvida nunca renomeia

    @Test
    fun `two contacts with the client phone is a doubt and the marker stays`() = runBlocking {
        dao.saveClient(trazido("c-mae", "Mãe", "(34) 3232-1100", nomeNoWhatsApp = "Mãe", chave = "k-mae"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-mae"), "Mãe", "c-mae"))
        val antes = todasAsLinhas()

        val r = concluido(sincronizar(lidos(contato("k-a", "Dona Lúcia", "(34) 3232-1100"), contato("k-b", "Seu Hélio", "+55 34 3232-1100"))))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `the old name still in the contacts means nobody was renamed`() = runBlocking {
        // A Mãe continua nos contatos (com outro número); o Pai tem o mesmo telefone fixo de casa. É outra pessoa.
        dao.saveClient(trazido("c-mae", "Mãe", "(34) 3232-1100", nomeNoWhatsApp = "Mãe", chave = "k-mae"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-mae"), "Mãe", "c-mae"))
        val antes = todasAsLinhas()

        sincronizar(lidos(contato("k-mae", "Mãe", "(34) 99888-0000"), contato("k-pai", "Pai", "(34) 3232-1100")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `the old long name still in the contacts means nobody was renamed`() = runBlocking {
        // O nome guardado tem 120 caracteres e o da agenda tem mais: continua sendo o mesmo nome, e a pessoa continua lá.
        val longo = "Ana " + "b".repeat(130)
        val gravado = requireNotNull(nomeParaOrigem(longo))
        dao.saveClient(trazido("c-mae", "Mãe", "(34) 3232-1100", nomeNoWhatsApp = gravado, chave = "k-ana"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-mae"), gravado, "c-mae"))
        val antes = todasAsLinhas()

        sincronizar(lidos(contato("k-ana", longo, "(34) 99888-0000"), contato("k-pai", "Pai", "(34) 3232-1100")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `a number without area code never renames a marker of a client with area code`() = runBlocking {
        dao.saveClient(trazido("c-paulo", "Paulo", "(11) 99877-1203", nomeNoWhatsApp = "Paulo Freitas", chave = "k-paulo"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-paulo"), "Paulo Freitas", "c-paulo"))
        val antes = todasAsLinhas()

        // O contato guardou o número sem DDD: o app o acha parecido, mas trocar o nome de um bloqueio por isso é arriscado demais.
        sincronizar(lidos(contato("k-outro", "Dona Maria", "99877-1203")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `a client phone without area code never finds a contact for the marker`() = runBlocking {
        dao.saveClient(trazido("c-paulo", "Paulo", "99877-1203", nomeNoWhatsApp = "Paulo Freitas", chave = "k-paulo"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-paulo"), "Paulo Freitas", "c-paulo"))
        val antes = todasAsLinhas()

        sincronizar(lidos(contato("k-outro", "Paulo F.", "(34) 99877-1203")))

        assertEquals(antes, todasAsLinhas())
    }

    @Test
    fun `a marker whose label is not a name the client knows is left alone`() = runBlocking {
        // O marcador (de uma chave velha) está ligado ao Carlos, mas o rótulo dele não é nenhum nome que o Carlos conheça:
        // o telefone sozinho não basta para trocar o nome de um bloqueio. O cliente, esse sim, aprende o nome (pela chave).
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-nova"))
        val id = preBlockId("k-velha")
        dao.saveMessagingBinding(marcador(id, "Outro Nome", "c-carlos"))

        val r = concluido(sincronizar(lidos(contato("k-nova", "Carlos Novo", "(34) 99877-1203"))))

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Outro Nome", dao.messagingBinding(id)!!.displayLabel)
        assertEquals(listOf(id), clientes.contactPreBlocks().map { it.conversationId })
    }

    // ------------------------------------------------------------------ o marcador não acompanha um nome repetido

    @Test
    fun `a blocked contact renamed to a name another contact has keeps the old label`() = runBlocking {
        // Acompanhar viraria bloqueio do outro "Rafael" e liberaria a Gelo: o marcador fica com o rótulo antigo.
        val id = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(id, "Distribuidora Gelo"))

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Rafael", "(34) 3232-1100"), contato("k-rafael", "Rafael", "(34) 99000-0001"))))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Distribuidora Gelo", dao.messagingBinding(id)!!.displayLabel)
        assertTrue(dao.messagingBinding(id)!!.blocked)
    }

    @Test
    fun `a blocked contact renamed to the name of another client keeps the old label`() = runBlocking {
        val id = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(id, "Distribuidora Gelo"))
        dao.saveClient(ClientEntity("c-rafael", "Rafael", "(34) 99000-0001", null))

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Rafael", "(34) 3232-1100"))))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Distribuidora Gelo", dao.messagingBinding(id)!!.displayLabel)
    }

    @Test
    fun `a blocked contact renamed to the alias of another client keeps the old label`() = runBlocking {
        val id = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(id, "Distribuidora Gelo"))
        dao.saveClient(trazido("c-outro", "Outro", "(34) 99000-0002", nomeNoWhatsApp = "Rafa Silva", apelido = "Rafael"))

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Rafael", "(34) 3232-1100"))))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Distribuidora Gelo", dao.messagingBinding(id)!!.displayLabel)
    }

    @Test
    fun `a blocked contact renamed to the label of another conversation keeps the old label`() = runBlocking {
        val id = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(id, "Distribuidora Gelo"))
        dao.saveClient(ClientEntity("c-outro", "Outro", "(34) 99000-0002", "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(conversa("wa:outra-conversa", "Rafael", "c-outro"))

        val r = concluido(sincronizar(lidos(contato("k-gelo", "Rafael", "(34) 3232-1100"))))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Distribuidora Gelo", dao.messagingBinding(id)!!.displayLabel)
        // Nem por telefone: o cliente do marcador não vira dono do nome repetido.
        val idPorTelefone = preBlockId("cliente:c-rafael")
        dao.saveClient(trazido("c-rafael", "Rafa", "(34) 99444-5566", nomeNoWhatsApp = "Rafa Antigo", chave = "k-velho"))
        dao.saveMessagingBinding(marcador(idPorTelefone, "Rafa Antigo", "c-rafael"))
        sincronizar(lidos(contato("k-novo", "Rafael", "(34) 99444-5566")))
        assertEquals("Rafa Antigo", dao.messagingBinding(idPorTelefone)!!.displayLabel)
    }

    @Test
    fun `the own client and own conversations never make a name repeated`() = runBlocking {
        // O cliente da pessoa já se chama "Rafael": renomear o contato para "Rafael" é ela mesma, não é repetido.
        dao.saveClient(trazido("c-rafael", "Rafael", "(34) 99444-5566", nomeNoWhatsApp = "Rafa Antigo", chave = "k-rafa"))
        dao.saveMessagingBinding(conversa("wa:conversa-real", "Rafael", "c-rafael"))
        val id = preBlockId("cliente:c-rafael")
        dao.saveMessagingBinding(marcador(id, "Rafa Antigo", "c-rafael"))

        // (a conversa de verdade impede o cliente de aprender o nome; o marcador, não.)
        val r = concluido(sincronizar(lidos(contato("k-rafa", "Rafael", "(34) 99444-5566"))))

        assertEquals(1, r.marcadoresAtualizados)
        assertEquals("Rafael", dao.messagingBinding(id)!!.displayLabel)
        assertTrue(dao.messagingBinding(id)!!.blocked)
    }

    // ------------------------------------------------------------------ lista cortada

    @Test
    fun `a cut list still renames by key but never by phone`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-velho"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-diego"), "Diego Costa", "c-diego"))
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Distribuidora Gelo"))

        val r = concluido(
            sincronizar(
                lidos(
                    contato("k-carlos", "Carlos Novo", "(34) 99877-1203"),
                    contato("k-diego", "Diego Novo", "(34) 99811-2020"),
                    contato("k-gelo", "Gelo Distribuidora", "(34) 3232-1100"),
                    truncado = true,
                ),
            ),
        )

        // Pela chave sim (é a mesma pessoa). Pelo telefone não: o contato antigo pode estar no pedaço que não foi lido.
        assertEquals(1, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertEquals("Carlos Novo", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Diego Costa", origemDe("c-diego").nomeNoWhatsApp)
        assertEquals("Diego Costa", dao.messagingBinding(preBlockId("cliente:c-diego"))!!.displayLabel)
        assertEquals("Gelo Distribuidora", dao.messagingBinding(preBlockId("k-gelo"))!!.displayLabel)
    }

    // ------------------------------------------------------------------ repetir, falhar no meio, nunca escrever

    @Test
    fun `running twice changes nothing the second time`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-diego"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-diego"), "Diego Costa", "c-diego"))
        val leitura = lidos(contato("k-carlos", "Carlos Novo", "(34) 99877-1203"), contato("k-diego", "Diego Novo", "(34) 99811-2020"))

        val primeira = concluido(sincronizar(leitura))
        val depoisDaPrimeira = todasAsLinhas()
        val segunda = concluido(sincronizar(leitura))

        assertEquals(2, primeira.clientesAtualizados)
        assertEquals(1, primeira.marcadoresAtualizados)
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
        assertEquals(depoisDaPrimeira, todasAsLinhas())
        // O apelido continua sendo o nome de antes da PRIMEIRA troca: repetir não o sobrescreve.
        assertEquals("Carlos Mendes", origemDe("c-carlos").apelido)
    }

    @Test
    fun `a write that fails in the middle leaves nothing half done`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", nomeNoWhatsApp = "Diego Costa", chave = "k-diego"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-diego"), "Diego Costa", "c-diego"))
        // O banco recusa a gravação do marcador (a última da sincronização): o cliente já atualizado tem de voltar atrás.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER recusa_marcador BEFORE UPDATE ON messaging_bindings WHEN NEW.displayLabel = 'Diego Novo' " +
                "BEGIN SELECT RAISE(ABORT, 'falha de teste'); END",
        )
        val antes = todasAsLinhas()

        val r = sincronizar(lidos(contato("k-carlos", "Carlos Novo", "(34) 99877-1203"), contato("k-diego", "Diego Novo", "(34) 99811-2020")))

        assertEquals(ResultadoRenomeSync.Falhou, r)
        assertEquals(antes, todasAsLinhas())
        assertEquals("Carlos Mendes", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Diego Costa", origemDe("c-diego").nomeNoWhatsApp)
    }

    @Test
    fun `sync never touches the sessions and never changes name or phone of anyone`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", nomeNoWhatsApp = "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(ClientEntity("c-manual", "Marcos Silva", "(34) 99555-1010", null))
        val sessao = ConversationSessionEntity("wa:conversa-real", "c-manual", "SERVICE", null, null, null, null, false, 7L, "k")
        dao.saveMessagingBinding(conversa("wa:conversa-real", "Marcos Silva", "c-manual"))
        dao.saveConversation(sessao)

        sincronizar(lidos(contato("k-carlos", "Carlos Novo", "(34) 99877-1203"), contato("k-marcos", "Marcos Novo", "(34) 99555-1010")))

        assertEquals(sessao, dao.conversation("wa:conversa-real"))
        assertEquals("Marcos Silva", dao.messagingBinding("wa:conversa-real")!!.displayLabel)
        val carlos = requireNotNull(dao.client("c-carlos"))
        assertEquals("Carlos", carlos.name)
        assertEquals("(34) 99877-1203", carlos.phone)
        assertNotNull(dao.client("c-manual"))
    }

    // ------------------------------------------------------------------ nome com mais de 120 caracteres

    @Test
    fun `a name longer than 120 characters is cut the same way on both sides and never renamed again`() = runBlocking {
        val longo = "Ana " + "b".repeat(130)
        val gravado = requireNotNull(nomeParaOrigem(longo))
        // Cliente e marcador guardam o nome cortado em 120; a agenda tem o nome inteiro: é o mesmo nome.
        dao.saveClient(trazido("c-carlos", "Ana", "(34) 99877-1203", nomeNoWhatsApp = gravado, chave = "k-ana"))
        val outroLongo = "Bia " + "b".repeat(130)
        dao.saveMessagingBinding(marcador(preBlockId("k-ana2"), requireNotNull(nomeParaOrigem(outroLongo))))
        val antes = todasAsLinhas()

        val r = concluido(sincronizar(lidos(contato("k-ana", longo, "(34) 99877-1203"), contato("k-ana2", outroLongo, "(34) 99000-0001"))))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals(antes, todasAsLinhas())
        assertNull(origemDe("c-carlos").apelido)
    }

    @Test
    fun `renaming to a name longer than 120 characters stores the cut name once`() = runBlocking {
        val longo = "Ana " + "c".repeat(130)
        val gravado = requireNotNull(nomeParaOrigem(longo))
        dao.saveClient(trazido("c-carlos", "Ana", "(34) 99877-1203", nomeNoWhatsApp = "Ana Antiga", chave = "k-ana"))
        dao.saveMessagingBinding(marcador(preBlockId("k-ana2"), "Gelo Antigo"))
        val outroLongo = "Bia " + "d".repeat(130)
        val leitura = lidos(contato("k-ana", longo, "(34) 99877-1203"), contato("k-ana2", outroLongo, "(34) 99000-0001"))

        val primeira = concluido(sincronizar(leitura))
        val depois = todasAsLinhas()
        val segunda = concluido(sincronizar(leitura))

        assertEquals(1, primeira.clientesAtualizados)
        assertEquals(1, primeira.marcadoresAtualizados)
        assertEquals(gravado, origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Ana Antiga", origemDe("c-carlos").apelido)
        assertEquals(120, dao.messagingBinding(preBlockId("k-ana2"))!!.displayLabel.length)
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
        assertEquals(depois, todasAsLinhas())
    }

    // ------------------------------------------------------------------ mesma pessoa duas vezes na agenda

    @Test
    fun `renaming both duplicate contacts of the same person updates the block marker and the pending client`() = runBlocking {
        // Sem cliente: dois contatos "João" com o mesmo número e um marcador; os dois mudam para "João Silva".
        val idMarcador = preBlockId("k-joao-1")
        dao.saveMessagingBinding(marcador(idMarcador, "João"))

        val rMarcador = concluido(
            sincronizar(
                lidos(
                    contato("k-joao-1", "João Silva", "(34) 99000-1111"),
                    contato("k-joao-2", "João Silva", "+55 34 99000-1111"),
                ),
            ),
        )

        assertEquals(1, rMarcador.marcadoresAtualizados)
        assertEquals("João Silva", dao.messagingBinding(idMarcador)!!.displayLabel)
        assertTrue(dao.messagingBinding(idMarcador)!!.blocked)

        // Cliente com nome pendente e marcador do cliente: os dois contatos mudam para "Carlos Silva".
        val carlosAntes = contato("k-c1", "Carlos", "(34) 99877-1203")
        dao.saveClient(ClientEntity("c-carlos", "Carlos", "(34) 99877-1203", encodeOrigem(origemTrazidaDoContato(carlosAntes, "Carlos"))))
        val idCliente = preBlockId("cliente:c-carlos")
        dao.saveMessagingBinding(marcador(idCliente, "Carlos", "c-carlos"))

        val rCliente = concluido(
            sincronizar(
                lidos(
                    contato("k-c1", "Carlos Silva", "(34) 99877-1203"),
                    contato("k-c2", "Carlos Silva", "+55 34 99877-1203"),
                ),
            ),
        )

        assertEquals(1, rCliente.clientesAtualizados)
        assertEquals(1, rCliente.marcadoresAtualizados)
        assertEquals("Carlos Silva", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Carlos", origemDe("c-carlos").apelido)
        assertEquals("Carlos Silva", dao.messagingBinding(idCliente)!!.displayLabel)
        assertTrue(dao.messagingBinding(idCliente)!!.blocked)
    }

    @Test
    fun `renaming only one duplicate contact keeps the old marker label while the pending client keeps both names`() = runBlocking {
        // Marcador sem cliente: só o contato da chave mudou para "João Silva", o outro com o mesmo número ainda é "João".
        val idJoao = preBlockId("k-joao-1")
        dao.saveMessagingBinding(marcador(idJoao, "João"))

        val rJoao = concluido(
            sincronizar(
                lidos(
                    contato("k-joao-1", "João Silva", "(34) 99000-1111"),
                    contato("k-joao-2", "João", "+55 34 99000-1111"),
                ),
            ),
        )

        assertEquals(0, rJoao.marcadoresAtualizados)
        assertEquals("João", dao.messagingBinding(idJoao)!!.displayLabel)
        assertTrue(dao.messagingBinding(idJoao)!!.blocked)

        // Cliente com nome pendente + marcador do cliente: renomeia só um dos dois contatos.
        val carlosAntes = contato("k-c1", "Carlos", "(34) 99877-1203")
        dao.saveClient(ClientEntity("c-carlos", "Carlos", "(34) 99877-1203", encodeOrigem(origemTrazidaDoContato(carlosAntes, "Carlos"))))
        val idCarlos = preBlockId("cliente:c-carlos")
        dao.saveMessagingBinding(marcador(idCarlos, "Carlos", "c-carlos"))

        val rCarlos = concluido(
            sincronizar(
                lidos(
                    contato("k-c1", "Carlos Silva", "(34) 99877-1203"),
                    contato("k-c2", "Carlos", "+55 34 99877-1203"),
                ),
            ),
        )

        assertEquals("o cliente aprende o nome novo e guarda o antigo como apelido", 1, rCarlos.clientesAtualizados)
        assertEquals("Carlos Silva", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Carlos", origemDe("c-carlos").apelido)
        assertEquals("o marcador não larga o nome antigo enquanto o outro contato ainda o usa", 0, rCarlos.marcadoresAtualizados)
        assertEquals("Carlos", dao.messagingBinding(idCarlos)!!.displayLabel)

        // Outro contato com o nome antigo mas OUTRO número é outra pessoa: o marcador acompanha o contato renomeado.
        val idGelo = preBlockId("k-gelo")
        dao.saveMessagingBinding(marcador(idGelo, "Gelo"))

        val rOutro = concluido(
            sincronizar(
                lidos(
                    contato("k-gelo", "Gelo Novo", "(34) 3232-1100"),
                    contato("k-gelo-outro", "Gelo", "(34) 98888-2222"),
                ),
            ),
        )

        assertEquals(1, rOutro.marcadoresAtualizados)
        assertEquals("Gelo Novo", dao.messagingBinding(idGelo)!!.displayLabel)
    }

    @Test
    fun `renaming to a name shared with another area code via normalized number does not update marker or client`() = runBlocking {
        val joaoNorm34 = ContatoCelular(1L, "k-j1", "João Silva", listOf(NumeroContato("99000-1111", "+5534990001111", Phone.TYPE_MOBILE, null)))
        val joaoDdd11 = contato("k-j2", "João Silva", "(11) 99000-1111")
        val idJoao = preBlockId("k-j1")
        dao.saveMessagingBinding(marcador(idJoao, "João"))
        val pauloNorm34 = ContatoCelular(3L, "k-p1", "Paulo Silva", listOf(NumeroContato("99111-2222", "+5534991112222", Phone.TYPE_MOBILE, null)))
        val pauloDdd11 = contato("k-p2", "Paulo Silva", "(11) 99111-2222")
        dao.saveClient(ClientEntity("c-paulo", "Paulo", "(34) 99111-2222", encodeOrigem(origemTrazidaDoContato(pauloNorm34, "Paulo"))))

        val r = concluido(sincronizar(lidos(joaoNorm34, joaoDdd11, pauloNorm34, pauloDdd11)))

        assertEquals(0, r.marcadoresAtualizados)
        assertEquals(0, r.clientesAtualizados)
        assertEquals("João", dao.messagingBinding(idJoao)!!.displayLabel)
        assertEquals("Paulo", origemDe("c-paulo").nomeNoWhatsApp)
    }

    @Test
    fun `renaming a marker that changes its id migrates varios atomically and preserves it when merging markers`() = runBlocking {
        // Parte 1: troca de id para um destino novo (existente == null) e rollback em falha no meio.
        dao.saveClient(ClientEntity("c-carlos", "Carlos", "(34) 99877-1203"))
        val velhoId = preBlockId("k-carlos-velho")
        val novoId = preBlockId("k-carlos-novo")
        dao.saveMessagingBinding(marcador(velhoId, "Carlos", "c-carlos"))
        dao.insertEvent(InboundEventEntity(variosEventKey(velhoId), 100L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(velhoId), 150L))
        val conversaJunto = "wa:" + "9".repeat(64)
        dao.insertEvent(InboundEventEntity(juntoEventKey(velhoId, conversaJunto), 160L))
        val leituraCarlos = lidos(contato("k-carlos-novo", "Carlos Silva", "(34) 99877-1203", "(34) 98888-1111"))

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER bloqueia_insert_varios BEFORE INSERT ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val falhou = sincronizar(leituraCarlos)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER bloqueia_insert_varios")
        assertEquals(ResultadoRenomeSync.Falhou, falhou)
        assertNotNull("rollback mantém o marcador antigo", dao.messagingBinding(velhoId))
        assertNull(dao.messagingBinding(novoId))
        assertEquals("rollback mantém varios: no id antigo", 1, dao.inboundEventCount(variosEventKey(velhoId)))
        assertEquals(0, dao.inboundEventCount(variosEventKey(novoId)))

        val r1 = concluido(sincronizar(leituraCarlos))
        assertEquals(1, r1.marcadoresAtualizados)
        assertNull(dao.messagingBinding(velhoId))
        assertEquals("Carlos Silva", dao.messagingBinding(novoId)!!.displayLabel)
        assertEquals("varios: antigo é removido", 0, dao.inboundEventCount(variosEventKey(velhoId)))
        assertEquals("varios: acompanha o novo id do marcador", 1, dao.inboundEventCount(variosEventKey(novoId)))
        assertEquals("a hora do bloqueio também", 150L, dao.inboundEventAt(marcadoEventKey(novoId)))
        assertNull(dao.inboundEventAt(marcadoEventKey(velhoId)))
        assertEquals("a ligação com a conversa da mesma pessoa também", 160L, dao.inboundEventAt(juntoEventKey(novoId, conversaJunto)))
        assertNull(dao.inboundEventAt(juntoEventKey(velhoId, conversaJunto)))

        // Parte 2: fusão com marcador já existente no novo id preserva a marca varios:.
        dao.saveClient(ClientEntity("c-diego", "Diego", "(34) 99811-2020"))
        val velhoDiego = preBlockId("k-diego-velho")
        val novoDiego = preBlockId("k-diego-novo")
        dao.saveMessagingBinding(marcador(velhoDiego, "Diego", "c-diego"))
        dao.saveMessagingBinding(marcador(novoDiego, "Diego", null))
        dao.insertEvent(InboundEventEntity(variosEventKey(velhoDiego), 200L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(velhoDiego), 300L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(novoDiego), 250L))

        val r2 = concluido(sincronizar(lidos(contato("k-diego-novo", "Diego", "(34) 99811-2020", "(34) 97777-3333"))))
        assertEquals(1, r2.marcadoresAtualizados)
        assertNull(dao.messagingBinding(velhoDiego))
        assertEquals("c-diego", dao.messagingBinding(novoDiego)!!.clientId)
        assertEquals(0, dao.inboundEventCount(variosEventKey(velhoDiego)))
        assertEquals("varios: acompanha a fusão para o marcador sobrevivente", 1, dao.inboundEventCount(variosEventKey(novoDiego)))
        assertEquals("na fusão fica a hora mais nova", 300L, dao.inboundEventAt(marcadoEventKey(novoDiego)))
    }

    @Test
    fun `renaming a marker that changes its id migrates outra atomically and keeps the newer timestamp on merge`() = runBlocking {
        // Parte 1: troca de id para um destino novo leva outra: na mesma transação (e rollback preserva a antiga).
        dao.saveClient(ClientEntity("c-carlos", "Carlos", "(34) 99877-1203"))
        val velhoId = preBlockId("k-carlos-outra-velho")
        val novoId = preBlockId("k-carlos-outra-novo")
        val chatHomonimo = "wa:" + "8".repeat(64)
        dao.saveMessagingBinding(marcador(velhoId, "Carlos", "c-carlos"))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(velhoId), 150L))
        dao.insertEvent(InboundEventEntity(outraEventKey(velhoId, chatHomonimo), 150L))
        val leituraCarlos = lidos(contato("k-carlos-outra-novo", "Carlos Silva", "(34) 99877-1203"))

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER bloqueia_insert_outra BEFORE INSERT ON inbound_events WHEN NEW.eventKey LIKE 'outra:%' BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val falhou = sincronizar(leituraCarlos)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER bloqueia_insert_outra")
        assertEquals(ResultadoRenomeSync.Falhou, falhou)
        assertNotNull("rollback mantém o marcador antigo", dao.messagingBinding(velhoId))
        assertNull(dao.messagingBinding(novoId))
        assertEquals("rollback mantém outra: no id antigo", 150L, dao.inboundEventAt(outraEventKey(velhoId, chatHomonimo)))
        assertNull(dao.inboundEventAt(outraEventKey(novoId, chatHomonimo)))

        val r1 = concluido(sincronizar(leituraCarlos))
        assertEquals(1, r1.marcadoresAtualizados)
        assertNull(dao.messagingBinding(velhoId))
        assertEquals("Carlos Silva", dao.messagingBinding(novoId)!!.displayLabel)
        assertNull("outra: antiga é removida", dao.inboundEventAt(outraEventKey(velhoId, chatHomonimo)))
        assertEquals("outra: acompanha o novo id do marcador", 150L, dao.inboundEventAt(outraEventKey(novoId, chatHomonimo)))

        // Parte 2: fusão com marcador já existente preserva a hora mais nova de outra:, acompanhando o marcado: sobrevivente.
        dao.saveClient(ClientEntity("c-diego", "Diego", "(34) 99811-2020"))
        val velhoDiego = preBlockId("k-diego-outra-velho")
        val novoDiego = preBlockId("k-diego-outra-novo")
        val chatHomonimoDiego = "wa:" + "7".repeat(64)
        dao.saveMessagingBinding(marcador(velhoDiego, "Diego", "c-diego"))
        dao.saveMessagingBinding(marcador(novoDiego, "Diego", null))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(velhoDiego), 300L))
        dao.insertEvent(InboundEventEntity(outraEventKey(velhoDiego, chatHomonimoDiego), 300L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(novoDiego), 250L))
        dao.insertEvent(InboundEventEntity(outraEventKey(novoDiego, chatHomonimoDiego), 250L))

        val r2 = concluido(sincronizar(lidos(contato("k-diego-outra-novo", "Diego", "(34) 99811-2020"))))
        assertEquals(1, r2.marcadoresAtualizados)
        assertNull(dao.messagingBinding(velhoDiego))
        assertNull(dao.inboundEventAt(outraEventKey(velhoDiego, chatHomonimoDiego)))
        assertEquals(300L, dao.inboundEventAt(marcadoEventKey(novoDiego)))
        assertEquals("na fusão fica a hora mais nova de outra:", 300L, dao.inboundEventAt(outraEventKey(novoDiego, chatHomonimoDiego)))
    }
}
