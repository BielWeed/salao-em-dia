package com.barberflow.app.contatos

import android.Manifest
import android.app.Application
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.ClientEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Aprender o nome novo do contato ao abrir Clientes (parte 1; continua em [ContatosRenomeSyncParte2Test]). Elenco
 * inventado do desenho (mudancas.md): nada aqui é gente de verdade. Os contatos vêm de uma fonte de mentira (só o que
 * o teste mandou) e o banco é o Room de verdade, em memória.
 *
 * O cliente trazido dos contatos só é renomeado pela CHAVE do contato (o hash dela vai em `clients.source`); o telefone
 * só serve para achar o contato de um marcador de bloqueio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class ContatosRenomeSyncTest : ContatosRenomeSyncTestBase() {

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
}
